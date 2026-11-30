package ch.nokillswit

import ch.nokillswit.conformance.ConformanceEntityRef
import ch.nokillswit.conformance.ConformanceWaiverEntry
import ch.nokillswit.conformance.ConformanceWaiverSet
import ch.nokillswit.conformance.sanitizeWaiverSet
import ch.nokillswit.conformance.waiverBytes
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** One case per `conformance/v1` waiver-set bound (section 6.5, CR-C); pure, no database. */
class ConformanceWaiverValidationTest {
    private val key = "ADR-0042"

    private fun waiver(
        waiverId: Long = 5,
        blueprint: String = "service",
        identifier: String = "legacy-billing",
        until: String = "2027-06-30",
        reason: String = "Replaced by billing-v2 in Q2",
        approvedBy: String = "Ada Lovelace",
        url: String = "https://hammurabi.example.com/adrs/42/waivers/5",
    ) = ConformanceWaiverEntry(waiverId, ConformanceEntityRef(blueprint, identifier), until, reason, approvedBy, url)

    private fun set(vararg waivers: ConformanceWaiverEntry, revision: Long = 12) = ConformanceWaiverSet(revision, waivers.toList())

    private fun assertRejected(input: ConformanceWaiverSet, fragment: String, pathKey: String = key) {
        val failure = assertFailsWith<BadRequestException> { sanitizeWaiverSet(pathKey, input) }
        assertTrue(fragment in failure.message.orEmpty(), "expected '$fragment' in: ${failure.message}")
    }

    @Test
    fun `the contract's own waiver set passes unchanged, and so do an empty set and revision 0`() {
        val fixture = Json.decodeFromJsonElement<ConformanceWaiverSet>(conformanceFixture("waivers"))
        assertEquals(fixture, sanitizeWaiverSet(key, fixture))
        assertEquals(set(revision = 0), sanitizeWaiverSet(key, set(revision = 0)))
    }

    @Test
    fun `the path key and the revision are bounded`() {
        assertRejected(set(waiver()), "path key", pathKey = "ADR-1")
        assertRejected(set(waiver()), "path key", pathKey = "adr-0042")
        assertRejected(set(waiver(), revision = -1), "revision")
    }

    @Test
    fun `at most 1000 waivers - the edge passes, one more is refused`() {
        val many = { n: Int -> ConformanceWaiverSet(1, (1..n).map { waiver(waiverId = it.toLong(), identifier = "e$it") }) }
        assertEquals(1000, sanitizeWaiverSet(key, many(1000)).waivers.size)
        assertRejected(many(1001), "at most 1000")
    }

    @Test
    fun `waiverId is 1 to 2 to the 31 minus 1`() {
        assertEquals(1L, sanitizeWaiverSet(key, set(waiver(waiverId = 1))).waivers.single().waiverId)
        val largest = Int.MAX_VALUE.toLong()
        assertEquals(largest, sanitizeWaiverSet(key, set(waiver(waiverId = largest))).waivers.single().waiverId)
        listOf(0L, -1L, Int.MAX_VALUE + 1L).forEach { assertRejected(set(waiver(waiverId = it)), "waiverId") }
    }

    @Test
    fun `the entity follows the 6_2 grammar`() {
        assertRejected(set(waiver(blueprint = "")), "entity.blueprint")
        assertRejected(set(waiver(blueprint = "has space")), "entity.blueprint")
        assertRejected(set(waiver(blueprint = "b".repeat(101))), "entity.blueprint")
        assertRejected(set(waiver(identifier = "")), "entity.identifier")
        assertRejected(set(waiver(identifier = "..")), "entity.identifier")
        assertRejected(set(waiver(identifier = "a".repeat(201))), "entity.identifier")
        assertEquals("a".repeat(200), sanitizeWaiverSet(key, set(waiver(identifier = "a".repeat(200)))).waivers.single().entity.identifier)
    }

    @Test
    fun `an unknown member, among them a repository on the entity, is the decoder's refusal`() {
        val withRepository = """{"revision":1,"waivers":[{"waiverId":1,"entity":{"blueprint":"b","identifier":"i","repository":"r"},
            |"until":"2027-06-30","reason":"x","approvedBy":"y","url":"https://h.example/"}]}""".trimMargin()
        assertFailsWith<SerializationException> { Json.decodeFromString<ConformanceWaiverSet>(withRepository) }
        assertFailsWith<SerializationException> { Json.decodeFromString<ConformanceWaiverSet>("""{"revision":1,"waivers":[],"extra":1}""") }
        assertFailsWith<SerializationException> { Json.decodeFromString<ConformanceWaiverSet>("""{"waivers":[]}""") }
        assertFailsWith<SerializationException> { Json.decodeFromString<ConformanceWaiverSet>("""{"revision":1}""") }
    }

    @Test
    fun `until is a real calendar date - a past one is accepted`() {
        listOf("2027-02-30", "2027-13-01", "2027-6-30", "20270630", "2027-06-30T00:00:00Z", " 2027-06-30", "2027-06-30 ", "", "tomorrow")
            .forEach { assertRejected(set(waiver(until = it)), "until") }
        listOf("2027-06-30", "2028-02-29", "2020-01-01", "1999-12-31").forEach {
            assertEquals(it, sanitizeWaiverSet(key, set(waiver(until = it))).waivers.single().until)
        }
        assertRejected(set(waiver(until = "2027-02-29")), "until")
    }

    @Test
    fun `reason is 1 to 2000 units on one line, trimmed, with no control or bidirectional character`() {
        assertEquals("kept", sanitizeWaiverSet(key, set(waiver(reason = "  kept \t "))).waivers.single().reason)
        assertEquals("x", sanitizeWaiverSet(key, set(waiver(reason = "x"))).waivers.single().reason)
        assertEquals(2000, sanitizeWaiverSet(key, set(waiver(reason = "r".repeat(2000)))).waivers.single().reason.length)
        assertRejected(set(waiver(reason = "")), "reason")
        assertRejected(set(waiver(reason = "   ")), "reason")
        assertRejected(set(waiver(reason = "r".repeat(2001))), "reason")
        assertRejected(set(waiver(reason = "r".repeat(2001))), "1-2000")
        // The bound is on the TRIMMED text.
        assertEquals(2000, sanitizeWaiverSet(key, set(waiver(reason = " " + "r".repeat(2000) + " "))).waivers.single().reason.length)
        assertRejected(set(waiver(reason = "two\nlines")), "control")
        assertRejected(set(waiver(reason = "tab\there")), "control")
        assertRejected(set(waiver(reason = "nul\u0000")), "control")
        listOf('\u202E', '\u200E', '\u2066', '\u061C', '\u2028').forEach {
            assertRejected(set(waiver(reason = "a${it}b")), "bidirectional")
        }
    }

    @Test
    fun `approvedBy is 1 to 50 units on one line, trimmed, with no control or bidirectional character`() {
        assertEquals("Ada", sanitizeWaiverSet(key, set(waiver(approvedBy = " Ada "))).waivers.single().approvedBy)
        assertEquals(50, sanitizeWaiverSet(key, set(waiver(approvedBy = "a".repeat(50)))).waivers.single().approvedBy.length)
        assertRejected(set(waiver(approvedBy = "")), "approvedBy")
        assertRejected(set(waiver(approvedBy = "a".repeat(51))), "approvedBy")
        assertRejected(set(waiver(approvedBy = "Ada\nLovelace")), "control")
        assertRejected(set(waiver(approvedBy = "Ada\u202ELovelace")), "bidirectional")
    }

    @Test
    fun `url is an absolute http(s) address with a host and no userinfo, at most 2000 characters`() {
        listOf("https://h.example/x", "http://h.example/x", "HTTPS://H.EXAMPLE/x").forEach {
            assertEquals(it, sanitizeWaiverSet(key, set(waiver(url = it))).waivers.single().url)
        }
        val prefix = "https://h.example/"
        assertEquals(2000, sanitizeWaiverSet(key, set(waiver(url = prefix + "a".repeat(2000 - prefix.length)))).waivers.single().url.length)
        assertRejected(set(waiver(url = prefix + "a".repeat(2001 - prefix.length))), "url")
        listOf(
            "", "ftp://h.example/x", "javascript:alert(1)", "/relative/path", "h.example/x", "https:///nohost", "https://user@h.example/x",
            "https://:pw@h.example/x", "https://h.example/a b", "https://h.example/\u202E",
        ).forEach { assertRejected(set(waiver(url = it)), "url") }
    }

    @Test
    fun `url refuses the odd parses of the evidence matrix and accepts non-ASCII path characters`() {
        listOf(
            "https://@h.example/", // an empty userinfo
            "https://:@h.example/", // an empty user and password
            "https:h.example/x", // a scheme without slashes
            "https:/h.example/x", // one slash
            "https:\\\\h.example\\x", // backslash forms
            "https://h.example\\@evil.example/",
            "https://evil.example\\.h.example/",
            "https://a%40b/", // a percent-encoded @ in the host
            "https://h.example%2F@evil.example/",
            "https://m\u00FCnchen.example/", // an IDN host written as Unicode
            "https://\u202Eh.example/",
            "https:///h.example/", // an empty authority
            " ", "https://", "https://h.example/a\u0000b",
        ).forEach { assertRejected(set(waiver(url = it)), "url") }
        // Non-ASCII characters in the PATH or query are accepted (a waiver url is not ASCII-only): what is refused is a bidirectional
        // control, the one that can reorder how the address reads.
        listOf("https://h.example/p\u00E2th/\u00FC", "https://h.example/a?q=\u00E9\u4E2D", "https://h.example/a\u200Bb").forEach {
            assertEquals(it, sanitizeWaiverSet(key, set(waiver(url = it))).waivers.single().url)
        }
    }

    @Test
    fun `duplicates are not judged here - the database's lower() judges them`() {
        // One waiver per entity is matched by PostgreSQL's lower(...), the folding every identity key is stored by, so this pure pass
        // keeps two spellings; `ConformanceWaiversTest` proves the 400 against the database.
        val twice = set(waiver(identifier = "Legacy"), waiver(waiverId = 6, identifier = "legacy"))
        assertEquals(2, sanitizeWaiverSet(key, twice).waivers.size)
    }

    @Test
    fun `the byte measure is the UTF-8 length of the six stored text members`() {
        val plain = waiver(blueprint = "bp", identifier = "id", until = "2027-06-30", reason = "why", approvedBy = "me", url = "https://a/")
        assertEquals(2L + 2 + 10 + 3 + 2 + 10, waiverBytes(plain))
        // A two-byte character counts two, a four-byte (surrogate pair) four: octets, not characters or UTF-16 units.
        assertEquals(waiverBytes(plain) + 1, waiverBytes(plain.copy(reason = "wh\u00FF")))
        assertEquals(waiverBytes(plain) - 3 + 4, waiverBytes(plain.copy(reason = "\uD83D\uDE00")))
    }
}
