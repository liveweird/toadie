package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintTiers
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.EntitySnapshot
import ch.nokillswit.entities.ENTITY_IDENTITY_PROBE_SQL
import ch.nokillswit.entities.LoadedRow
import ch.nokillswit.entities.MAX_ENTITY_IDENTIFIER_LENGTH
import ch.nokillswit.entities.NarrowAbandon
import ch.nokillswit.entities.NarrowEntityIndex
import ch.nokillswit.entities.NarrowKey
import ch.nokillswit.entities.NarrowReadLimits
import ch.nokillswit.entities.NarrowReads
import ch.nokillswit.entities.Probed
import ch.nokillswit.entities.RawEntityColumns
import ch.nokillswit.entities.RowLength
import ch.nokillswit.entities.identityProbeStatement
import ch.nokillswit.entities.storable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure coverage of the recording index behind the narrowed list/read (`entities/EntityNarrowRead.kt`, 2.60.0): what a lookup records
 * and answers while the index is recording, what a probe settles, and what a sealed index refuses. No database; the rows are
 * [LoadedRow]s over raw columns, exactly what the loader builds.
 */
class NarrowEntityIndexTest {

    private fun blueprint(id: UInt, identifier: String, definition: BlueprintDefinition = BlueprintDefinition()) =
        EntityService.ActiveBlueprint(id, identifier, identifier, definition, emptyMap(), BlueprintTiers(), null)

    private val team = blueprint(1u, "_team")
    private val service = blueprint(
        2u, "service",
        BlueprintDefinition(relations = mapOf("owner" to RelationDefinition("O", target = "_team", required = false, many = false))),
    )
    private val dependency = blueprint(3u, "dependency")
    private val outside = blueprint(4u, "outside")
    private val all = listOf(team, service, dependency, outside)
    private val byIdentifier = all.associateBy { it.identifier }
    private val byId = all.associateBy { it.id }

    private fun loaded(id: UInt, blueprint: EntityService.ActiveBlueprint, identifier: String, relations: String = "{}") = LoadedRow(
        RawEntityColumns(
            id, blueprint.id, blueprint.identifier, identifier, identifier, null, null,
            """{"properties":{},"relations":$relations}""", 1, 2, null,
        ),
        shown = false, reservation = null,
    )

    /** `allowed` = service, _team, dependency (never `outside`); `dependency` whole, holding `d1`. */
    private fun index(limits: NarrowReadLimits = NarrowReadLimits()): NarrowEntityIndex {
        val wholeRows = EntitySnapshot(listOf(loaded(30u, dependency, "d1")), byIdentifier, byId)
        return NarrowEntityIndex(byIdentifier, setOf("service", "_team", "dependency"), setOf("dependency"), wholeRows, limits)
    }

    private fun abandonReason(block: () -> Unit): String = assertFailsWith<RuntimeException> { block() }.message.orEmpty()

    @Test
    fun `an unknown key is answered absent and recorded as a demand, existence apart from content`() {
        val index = index()
        index.beginPass()
        assertFalse(index.targetExists("_team", "t1"))
        assertNull(index.row("service", "s1"))
        assertNull(index.rowLookup("_team", "t2"))
        val demands = index.pendingDemands()
        assertEquals(listOf(false, true, true), demands.values.toList())
        assertEquals(listOf("t1", "s1", "t2"), demands.keys.map { it.identifier })
    }

    @Test
    fun `a demand for content wins over an existence demand for the same key`() {
        val index = index()
        index.beginPass()
        index.targetExists("_team", "t1")
        index.row("_team", "t1")
        assertEquals(mapOf(NarrowKey(1u, "t1") to true), index.pendingDemands())
    }

    @Test
    fun `a probed absence is known and demands nothing, a probed presence demands its content once`() {
        val index = index()
        index.recordProbe(NarrowKey(1u, "gone"), Probed(null, null))
        index.recordProbe(NarrowKey(1u, "here"), Probed(7u, RowLength(7u, 1u, 40, 40)))
        index.beginPass()
        assertFalse(index.targetExists("_team", "gone"))
        assertNull(index.row("_team", "gone"))
        assertTrue(index.targetExists("_team", "here"))
        assertTrue(index.pendingDemands().isEmpty(), "existence is settled by the probe")
        assertNull(index.row("_team", "here"))
        assertEquals(mapOf(NarrowKey(1u, "here") to true), index.pendingDemands(), "content is not loaded yet")
        index.addLoaded(listOf(loaded(7u, team, "here")))
        index.beginPass()
        assertNotNull(index.row("_team", "here"))
        assertTrue(index.pendingDemands().isEmpty())
    }

    @Test
    fun `a probe is needed again only when content is wanted of a row probed for existence alone`() {
        val index = index()
        val key = NarrowKey(1u, "t1")
        assertTrue(index.needsProbe(key, content = false))
        index.recordProbe(key, Probed(5u, null))
        assertFalse(index.needsProbe(key, content = false))
        assertTrue(index.needsProbe(key, content = true))
        index.recordProbe(key, Probed(5u, RowLength(5u, 1u, 10, 10)))
        assertFalse(index.needsProbe(key, content = true))
    }

    @Test
    fun `a whole blueprint answers from its rows and a blueprint outside the allowed set has none, neither records anything`() {
        val index = index()
        index.beginPass()
        assertTrue(index.targetExists("dependency", "d1"))
        assertFalse(index.targetExists("dependency", "D1"), "byte-exact")
        assertNotNull(index.row("dependency", "d1"))
        assertNull(index.row("dependency", "d2"))
        assertFalse(index.targetExists("outside", "o1"))
        assertNull(index.row("outside", "o1"))
        assertNull(index.row("no-such-blueprint", "x"))
        assertTrue(index.pendingDemands().isEmpty())
    }

    @Test
    fun `an unstorable identifier is answered absent at once and never becomes a demand`() {
        val index = index()
        index.beginPass()
        assertFalse(index.targetExists("_team", "bad\u0000nul"))
        assertNull(index.row("_team", "x".repeat(MAX_ENTITY_IDENTIFIER_LENGTH + 1)))
        assertNull(index.row("_team", "\ud800"))
        assertNull(index.row("_team", ""))
        assertTrue(index.pendingDemands().isEmpty())
    }

    @Test
    fun `a sealed index answers what was asked and abandons on a key nobody asked`() {
        val index = index()
        index.recordProbe(NarrowKey(1u, "gone"), Probed(null, null))
        index.beginPass()
        index.targetExists("_team", "gone")
        index.seal()
        assertFalse(index.targetExists("_team", "gone"))
        assertEquals("UNDEMANDED_LOOKUP", abandonReason { index.targetExists("_team", "never-asked") })
        assertEquals("UNDEMANDED_LOOKUP", abandonReason { index.row("service", "never-asked") })
    }

    @Test
    fun `an inbound question abandons unless its source blueprint was loaded whole`() {
        val index = index()
        assertTrue(index.inboundFrom("service", "s1", "dependency").isEmpty())
        assertEquals("INBOUND_SOURCE", abandonReason { index.inboundFrom("service", "s1", "outside") })
        assertEquals("INBOUND_SOURCE", abandonReason { index.inbound("service", "s1") })
    }

    @Test
    fun `an inbound question about a non-whole target blueprint is answered from the whole source rows only`() {
        val withReference = NarrowEntityIndex(
            byIdentifier, setOf("service", "_team", "dependency"), setOf("service"),
            EntitySnapshot(
                listOf(loaded(40u, service, "s1", """{"owner":"t1"}"""), loaded(41u, service, "s2", """{"owner":"t2"}""")),
                byIdentifier, byId,
            ),
            NarrowReadLimits(),
        )
        assertEquals(listOf("s1"), withReference.inboundFrom("_team", "t1", "service", "owner").map { it.source.identifier })
        assertTrue(withReference.inboundFrom("_team", "t1", "service", "other").isEmpty())
    }

    @Test
    fun `the caps abandon before the statement is sent`() {
        val identities = index(NarrowReadLimits(maxIdentities = 2))
        val three = (1..3).map { NarrowKey(1u, "t$it") to false }
        assertEquals("IDENTITIES", abandonReason { identities.meterProbes(three) })
        val chars = index(NarrowReadLimits(maxIdentifierChars = 5))
        assertEquals("IDENTIFIER_CHARS", abandonReason { chars.meterProbes(listOf(NarrowKey(1u, "abcdef") to true)) })
        val lookups = index(NarrowReadLimits(maxLookups = 2))
        lookups.beginPass()
        lookups.targetExists("_team", "a")
        lookups.targetExists("_team", "b")
        assertEquals("LOOKUPS", abandonReason { lookups.targetExists("_team", "c") })
        // Every answer counts, a whole blueprint's and each inbound candidate included: discovery runs inside the read transaction.
        val whole = NarrowEntityIndex(
            byIdentifier, setOf("service", "_team", "dependency"), setOf("service"),
            EntitySnapshot(
                listOf(loaded(40u, service, "s1", """{"owner":"t1"}"""), loaded(41u, service, "s2", """{"owner":"t1"}""")),
                byIdentifier, byId,
            ),
            NarrowReadLimits(maxLookups = 3),
        )
        whole.beginPass()
        assertEquals(2, whole.inboundFrom("_team", "t1", "service", "owner").size, "a question and its two candidates are three lookups")
        assertEquals("LOOKUPS", abandonReason { whole.row("service", "s1") })
        val wholeExists = NarrowEntityIndex(
            byIdentifier, setOf("service"), setOf("service"),
            EntitySnapshot(emptyList(), byIdentifier, byId),
            NarrowReadLimits(maxLookups = 1),
        )
        wholeExists.targetExists("service", "s1")
        assertEquals("LOOKUPS", abandonReason { wholeExists.targetExists("service", "s2") })
        assertEquals("ROUNDS", abandonReason { index().exhaustedRounds() })
    }

    @Test
    fun `an abandon logs at most once a minute per reason but counts every one`() {
        var now = 1_000L
        val reads = NarrowReads(true, NarrowReadLimits(), clock = { now })
        assertTrue(reads.logDue(NarrowAbandon.LOOKUPS))
        assertFalse(reads.logDue(NarrowAbandon.LOOKUPS))
        assertTrue(reads.logDue(NarrowAbandon.ROUNDS), "another reason has its own minute")
        now += NarrowReads.LOG_INTERVAL_MILLIS - 1
        assertFalse(reads.logDue(NarrowAbandon.LOOKUPS))
        now += 1
        assertTrue(reads.logDue(NarrowAbandon.LOOKUPS))
    }

    @Test
    fun `storable names exactly the identifiers a stored entity can have`() {
        assertTrue(storable("payments-api"))
        assertTrue(storable("Ünï"))
        assertTrue(storable("😀"), "a paired surrogate is one code point")
        assertTrue(storable("x".repeat(MAX_ENTITY_IDENTIFIER_LENGTH)))
        assertFalse(storable("x".repeat(MAX_ENTITY_IDENTIFIER_LENGTH + 1)))
        assertFalse(storable(""))
        assertFalse(storable("a\u0000b"))
        assertFalse(storable("a\ud800b"))
        assertFalse(storable("a\udc00b"))
        assertFalse(storable("a\ud800"))
    }

    @Test
    fun `the probe statement text never depends on the number of identities`() {
        val one = identityProbeStatement(listOf(NarrowKey(1u, "a") to false))
        val many = identityProbeStatement((1..200).map { NarrowKey(1u, "identifier-$it") to (it % 2 == 0) })
        assertEquals(one.first, many.first)
        assertEquals(1, many.second.size)
        assertTrue(one.first.contains("jsonb_array_elements"))
        assertEquals(1, ENTITY_IDENTITY_PROBE_SQL.count { it == '?' }, "one bound parameter")
        assertTrue((many.second.single().second as String).length > (one.second.single().second as String).length)
    }
}
