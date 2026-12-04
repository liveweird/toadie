package ch.nokillswit

import ch.nokillswit.conformance.AutomatedEnforcement
import ch.nokillswit.conformance.ConformanceEntityRef
import ch.nokillswit.conformance.ConformanceEnforcement
import ch.nokillswit.conformance.ConformanceMode
import ch.nokillswit.conformance.ConformanceOverride
import ch.nokillswit.conformance.ConformanceRulePush
import ch.nokillswit.conformance.ConformanceScope
import ch.nokillswit.conformance.ManualEnforcement
import ch.nokillswit.conformance.ScopePreviewRequest
import ch.nokillswit.conformance.requirePreviewRequest
import ch.nokillswit.conformance.sanitizeRulePush
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** One case per `conformance/v1` push bound (section 6.4 and the agreed bounds); pure, no database. */
class ConformanceRuleValidationTest {
    private val key = "ADR-0042"

    private fun valid(): ConformanceRulePush = conformanceRule(key)

    private fun manual(cadenceDays: Int = 90, instructions: String = "Check by hand") =
        ManualEnforcement(cadenceDays, instructions)

    private fun automated(checkId: String = "archunit-di", freshnessDays: Int = 7) = AutomatedEnforcement(checkId, freshnessDays)

    private fun enforcement(
        mode: ConformanceMode = ConformanceMode.AUTOMATED,
        automated: AutomatedEnforcement? = automated(),
        manual: ManualEnforcement? = null,
        complyBy: String? = null,
    ) = ConformanceEnforcement(mode, automated, manual, complyBy)

    private fun override(blueprint: String = "service", identifier: String = "legacy") = ConformanceOverride(
        entity = ConformanceEntityRef(blueprint, identifier),
        mode = ConformanceMode.MANUAL,
        manual = manual(),
    )

    private fun assertRejected(push: ConformanceRulePush, pathKey: String = key, fragment: String? = null) {
        val failure = assertFailsWith<BadRequestException> { sanitizeRulePush(pathKey, push) }
        if (fragment != null) assertTrue(fragment in failure.message.orEmpty(), "expected '$fragment' in: ${failure.message}")
    }

    @Test
    fun `a valid rule passes, and so do the contract's own rule documents`() {
        assertEquals(valid(), sanitizeRulePush(key, valid()))
        listOf("rule", "rule-deleted").forEach {
            val push = Json.decodeFromJsonElement<ConformanceRulePush>(conformanceFixture(it))
            assertEquals(push.key, sanitizeRulePush(key, push).key)
        }
    }

    @Test
    fun `the key grammar and the path-body match`() {
        listOf("ADR-1", "adr-0042", "ADR-00x2", "ADR-" + "1".repeat(37), "XYZ-0042", "ADR-0042 ").forEach {
            assertRejected(valid().copy(key = it), pathKey = it)
        }
        assertRejected(valid(), pathKey = "ADR-0043", fragment = "equal the path key")
        sanitizeRulePush("ADR-" + "1".repeat(36), valid().copy(key = "ADR-" + "1".repeat(36)))
    }

    @Test
    fun `adrId and revision bounds`() {
        assertRejected(valid().copy(adrId = 0))
        assertRejected(valid().copy(revision = -1))
        sanitizeRulePush(key, valid().copy(revision = 0))
    }

    @Test
    fun `name is a single line of 1 to 300 characters`() {
        assertRejected(valid().copy(name = ""))
        assertRejected(valid().copy(name = "   "))
        assertRejected(valid().copy(name = "a".repeat(301)))
        assertRejected(valid().copy(name = "two\nlines"))
        assertEquals("trimmed", sanitizeRulePush(key, valid().copy(name = "  trimmed ")).name)
        sanitizeRulePush(key, valid().copy(name = "a".repeat(300)))
    }

    @Test
    fun `status is a token and deleted needs WITHDRAWN`() {
        listOf("active", "1ACTIVE", "", "A".repeat(33), "ACT IVE", "ACTIVE-X").forEach { assertRejected(valid().copy(status = it)) }
        listOf("ACTIVE", "EXPIRED", "SUPERSEDED", "WITHDRAWN", "SOMETHING_NEW", "A".repeat(32)).forEach {
            sanitizeRulePush(key, valid().copy(status = it))
        }
        assertRejected(valid().copy(deleted = true), fragment = "WITHDRAWN")
        assertRejected(valid().copy(deleted = true, status = "EXPIRED"), fragment = "WITHDRAWN")
        sanitizeRulePush(key, valid().copy(deleted = true, status = "WITHDRAWN"))
    }

    @Test
    fun `url is an absolute http or https URL without credentials of at most 2048 characters`() {
        listOf(
            "", "hammurabi.example.com/adrs/1", "/adrs/1", "ftp://example.com/x", "javascript:alert(1)", "https://",
            "https://user:pw@example.com/x", "https://user@example.com/x", "https://exa mple.com",
            "https://example.com/" + "a".repeat(2040),
        ).forEach { assertRejected(valid().copy(url = it), fragment = "url") }
        sanitizeRulePush(key, valid().copy(url = "http://example.com/x"))
        sanitizeRulePush(key, valid().copy(url = "https://example.com/" + "a".repeat(2000)))
        // The evidence link's port bound does not reach the rule url: conformance/v1 accepts what P1 accepted.
        sanitizeRulePush(key, valid().copy(url = "https://example.com:70000/x"))
    }

    @Test
    fun `supersededBy is null or another valid key`() {
        sanitizeRulePush(key, valid().copy(supersededBy = "ADR-0043"))
        assertRejected(valid().copy(supersededBy = key), fragment = "itself")
        assertRejected(valid().copy(supersededBy = "ADR-1"))
        assertRejected(valid().copy(supersededBy = ""))
    }

    @Test
    fun `the scope query is 1 to 2000 characters`() {
        assertRejected(valid().copy(scope = ConformanceScope("")))
        assertRejected(valid().copy(scope = ConformanceScope("   ")))
        assertRejected(valid().copy(scope = ConformanceScope("a".repeat(2001))))
        sanitizeRulePush(key, valid().copy(scope = ConformanceScope("a".repeat(2000))))
    }

    @Test
    fun `mode decides which of automated and manual is non-null`() {
        assertRejected(valid().copy(enforcement = enforcement(automated = null)))
        assertRejected(valid().copy(enforcement = enforcement(manual = manual())))
        assertRejected(valid().copy(enforcement = enforcement(ConformanceMode.MANUAL, automated = null, manual = null)))
        assertRejected(valid().copy(enforcement = enforcement(ConformanceMode.MANUAL, automated = automated(), manual = manual())))
        assertRejected(valid().copy(enforcement = enforcement(ConformanceMode.MANUAL, automated = automated(), manual = null)))
        sanitizeRulePush(key, valid().copy(enforcement = enforcement(ConformanceMode.MANUAL, automated = null, manual = manual())))
    }

    @Test
    fun `checkId and freshnessDays bounds`() {
        listOf("", "-a", "A", "a b", "a".repeat(65), "_a").forEach {
            assertRejected(valid().copy(enforcement = enforcement(automated = automated(checkId = it))), fragment = "checkId")
        }
        listOf("a", "0a", "a.b_c-d", "a".repeat(64)).forEach {
            sanitizeRulePush(key, valid().copy(enforcement = enforcement(automated = automated(checkId = it))))
        }
        listOf(0, 366, -1).forEach {
            assertRejected(valid().copy(enforcement = enforcement(automated = automated(freshnessDays = it))), fragment = "freshnessDays")
        }
        listOf(1, 365).forEach { sanitizeRulePush(key, valid().copy(enforcement = enforcement(automated = automated(freshnessDays = it)))) }
    }

    @Test
    fun `cadenceDays and instructions bounds, blank instructions accepted`() {
        fun manualRule(m: ManualEnforcement) = valid().copy(enforcement = enforcement(ConformanceMode.MANUAL, null, m))
        listOf(6, 731, 0).forEach { assertRejected(manualRule(manual(cadenceDays = it)), fragment = "cadenceDays") }
        listOf(7, 730).forEach { sanitizeRulePush(key, manualRule(manual(cadenceDays = it))) }
        assertRejected(manualRule(manual(instructions = "x".repeat(4001))), fragment = "instructions")
        sanitizeRulePush(key, manualRule(manual(instructions = "x".repeat(4000))))
        sanitizeRulePush(key, manualRule(manual(instructions = "")))
        sanitizeRulePush(key, manualRule(manual(instructions = "   ")))
        sanitizeRulePush(key, manualRule(manual(instructions = "line one\n\nline two")))
        assertRejected(manualRule(manual(instructions = "bell\u0007")), fragment = "instructions")
    }

    @Test
    fun `complyBy is a strict calendar date or null`() {
        sanitizeRulePush(key, valid().copy(enforcement = enforcement(complyBy = "2027-03-31")))
        sanitizeRulePush(key, valid().copy(enforcement = enforcement(complyBy = null)))
        listOf("2027-3-31", "2027-02-30", "31-03-2027", "2027-03-31T00:00:00Z", "20270331", " 2027-03-31", "2027-13-01", "").forEach {
            assertRejected(valid().copy(enforcement = enforcement(complyBy = it)), fragment = "complyBy")
        }
    }

    @Test
    fun `overrides are at most 200, unique by entity and name a blueprint and an identifier`() {
        sanitizeRulePush(key, valid().copy(overrides = (1..200).map { override(identifier = "svc-$it") }))
        assertRejected(valid().copy(overrides = (1..201).map { override(identifier = "svc-$it") }), fragment = "at most 200")
        // "Twice" is NOT judged by this pure pass: entities are matched by PostgreSQL's lower(), so the push service judges it
        // (`ConformanceOverridesTest`, the ASCII and the Greek spellings).
        sanitizeRulePush(key, valid().copy(overrides = listOf(override("service", "Legacy"), override("SERVICE", "legacy"))))
        sanitizeRulePush(key, valid().copy(overrides = listOf(override("service", "a"), override("library", "a"))))
        assertRejected(valid().copy(overrides = listOf(override(blueprint = ""))))
        assertRejected(valid().copy(overrides = listOf(override(identifier = ""))))
        assertRejected(valid().copy(overrides = listOf(override(identifier = "a b"))))
        // An override carries the same mode/body rule as the enforcement block.
        val bad = ConformanceOverride(ConformanceEntityRef("service", "a"), ConformanceMode.AUTOMATED, manual = manual())
        assertRejected(valid().copy(overrides = listOf(bad)))
    }

    /** The Unicode `Bidi_Control` set plus the line and paragraph separators: the code points an attestation's note already refuses. */
    private val bidiControls: List<Char> =
        listOf('\u061C', '\u200E', '\u200F', '\u2028', '\u2029') + ('\u202A'..'\u202E') + ('\u2066'..'\u2069')

    @Test
    fun `a rule's name, url and every instructions block refuse bidirectional controls`() {
        fun manualRule(instructions: String) =
            valid().copy(enforcement = enforcement(ConformanceMode.MANUAL, null, manual(instructions = instructions)))
        val message = "must not contain bidirectional control characters"
        assertEquals(14, bidiControls.size)
        bidiControls.forEach { c ->
            assertRejected(valid().copy(name = "a${c}b"), fragment = "name $message")
            // The URL parser refuses some of them first (a separator is not a legal URI character): still a 400 naming the field.
            assertRejected(valid().copy(url = "https://example.com/a${c}b"), fragment = "url")
            assertRejected(manualRule("check${c}by hand"), fragment = "enforcement.manual.instructions $message")
            val overridden = valid().copy(
                overrides = listOf(
                    ConformanceOverride(
                        ConformanceEntityRef("service", "legacy"), ConformanceMode.MANUAL, manual = manual(instructions = "by${c}hand"),
                    ),
                ),
            )
            assertRejected(overridden, fragment = "overrides[0].manual.instructions $message")
        }
        // The same text without the controls, and ordinary non-ASCII, still passes.
        sanitizeRulePush(key, valid().copy(name = "Règle — zażółć gęślą jaźń"))
        sanitizeRulePush(key, manualRule("line one\nline two"))
    }

    @Test
    fun `preview sampleSize is 0 to 50`() {
        listOf(0, 20, 50).forEach { requirePreviewRequest(ScopePreviewRequest("MATCH (s) RETURN s", it)) }
        listOf(-1, 51).forEach { assertFailsWith<BadRequestException> { requirePreviewRequest(ScopePreviewRequest("x", it)) } }
    }
}
