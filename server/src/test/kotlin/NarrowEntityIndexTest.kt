package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintTiers
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.ENTITY_IDENTITY_PROBE_SQL
import ch.nokillswit.entities.ENTITY_INBOUND_PROBE_SQL
import ch.nokillswit.entities.InboundKey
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
import ch.nokillswit.entities.inboundProbeStatement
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

    private fun loaded(id: UInt, blueprint: EntityService.ActiveBlueprint, identifier: String, relations: String = "{}") = LoadedRow(
        RawEntityColumns(
            id, blueprint.id, blueprint.identifier, identifier, identifier, null, null,
            """{"properties":{},"relations":$relations}""", 1, 2, null,
        ),
        shown = false, reservation = null,
    )

    /** `allowed` = service, _team, dependency (never `outside`); inbound questions may be asked about `service`. */
    private fun index(limits: NarrowReadLimits = NarrowReadLimits()) =
        NarrowEntityIndex(byIdentifier, setOf("service", "_team", "dependency"), setOf("service"), limits)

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
    fun `a blueprint outside the allowed set has no rows and records nothing`() {
        val index = index()
        index.beginPass()
        assertFalse(index.targetExists("outside", "o1"))
        assertNull(index.row("outside", "o1"))
        assertNull(index.row("no-such-blueprint", "x"))
        assertTrue(index.settled)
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
    fun `an inbound question abandons about a blueprint that is no source, and unfiltered`() {
        val index = index()
        assertEquals("INBOUND_SOURCE", abandonReason { index.inboundFrom("_team", "t1", "dependency") })
        assertEquals("INBOUND_SOURCE", abandonReason { index.inboundFrom("_team", "t1", "outside") })
        assertEquals("INBOUND_SOURCE", abandonReason { index.inbound("_team", "t1") })
    }

    @Test
    fun `an inbound question is a demand once, then answered exactly from the loaded rows in id order`() {
        val index = index()
        val key = InboundKey(2u, "t1")
        index.beginPass()
        assertTrue(index.inboundFrom("_team", "t1", "service").isEmpty())
        assertEquals(setOf(key), index.pendingInbound())
        assertFalse(index.settled)
        // The probe answers a superset, in any order: s3 names the identifier in another case, s2 another team.
        index.addLoaded(
            listOf(
                loaded(43u, service, "s4", """{"owner":"t1"}"""), loaded(42u, service, "s3", """{"owner":"T1"}"""),
                loaded(41u, service, "s2", """{"owner":"t2"}"""), loaded(40u, service, "s1", """{"owner":"t1"}"""),
            ),
        )
        index.recordInbound(setOf(key))
        index.beginPass()
        assertEquals(listOf("s1", "s4"), index.inboundFrom("_team", "t1", "service", "owner").map { it.source.identifier })
        assertTrue(index.inboundFrom("_team", "t1", "service", "other").isEmpty())
        assertTrue(index.inboundFrom("dependency", "t1", "service").isEmpty(), "no relation of service targets a dependency")
        assertTrue(index.settled)
        assertNotNull(index.row("service", "s1"), "a row loaded for an inbound question answers by identity too")
        assertTrue(index.targetExists("service", "s2"))
        assertTrue(index.settled)
        index.inboundFrom("_team", "t2", "service")
        assertEquals(setOf(InboundKey(2u, "t2")), index.pendingInbound(), "s2 is loaded, but whether it is the only one was never asked")
        index.seal()
        assertEquals(2, index.inboundFrom("_team", "t1", "service").size)
        assertEquals("UNDEMANDED_LOOKUP", abandonReason { index.inboundFrom("_team", "t2", "service") })
    }

    @Test
    fun `an inbound question about an identifier no entity can have is answered at once`() {
        val index = index()
        index.beginPass()
        assertTrue(index.inboundFrom("_team", "", "service").isEmpty())
        assertTrue(index.inboundFrom("_team", "\ud800", "service").isEmpty())
        assertTrue(index.settled)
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
        val inbound = index(NarrowReadLimits(maxIdentities = 2))
        assertEquals(
            "IDENTITIES",
            abandonReason { inbound.meterProbes(three.take(1), setOf(InboundKey(2u, "t1"), InboundKey(2u, "t2"))) },
            "the inbound questions count as identities",
        )
        // Every answer counts, each inbound candidate included: discovery runs inside the read transaction.
        val fan = index(NarrowReadLimits(maxLookups = 3))
        fan.addLoaded(listOf(loaded(40u, service, "s1", """{"owner":"t1"}"""), loaded(41u, service, "s2", """{"owner":"t1"}""")))
        fan.recordInbound(setOf(InboundKey(2u, "t1")))
        fan.beginPass()
        assertEquals(2, fan.inboundFrom("_team", "t1", "service", "owner").size, "a question and its two candidates are three lookups")
        assertEquals("LOOKUPS", abandonReason { fan.row("service", "s1") })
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
    fun `the inbound probe statement text never depends on the questions`() {
        val one = inboundProbeStatement(setOf(InboundKey(1u, "a")))
        val many = inboundProbeStatement((1..200).map { InboundKey((it % 3).toUInt(), "quote\" $it") }.toSet())
        assertEquals(one.first, many.first)
        assertEquals(2, ENTITY_INBOUND_PROBE_SQL.count { it == '?' })
        assertEquals(listOf<Any?>("""["a"]""", "[1]"), one.second.map { it.second })
        assertEquals("[1,2,0]", many.second.last().second)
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
