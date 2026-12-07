package ch.nokillswit

import ch.nokillswit.conformance.ConformanceResultsRequest
import ch.nokillswit.conformance.ConformanceVerdict
import ch.nokillswit.conformance.EntityTarget
import ch.nokillswit.conformance.MAX_RESULT_AGE_MILLIS
import ch.nokillswit.conformance.MAX_RESULT_SKEW_MILLIS
import ch.nokillswit.conformance.ResultDetail
import ch.nokillswit.conformance.RowCheck
import ch.nokillswit.conformance.parseDueLimit
import ch.nokillswit.conformance.requireDueCheckId
import ch.nokillswit.conformance.requireResultsRequest
import ch.nokillswit.conformance.sanitizeResultRow
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The pure bounds of a result row and of a results request (`conformance/ConformanceReport.kt`): every bound's edge, the first broken bound
 * naming its fixed sentence, the entity forms and their mixtures, and the evidence-URL matrix. No database.
 */
class ConformanceReportValidationTest {
    private val now = 1_800_000_000_000L

    private fun row(
        rule: String = "ADR-0042",
        checkId: String = "archunit-di",
        entity: JsonElement = buildJsonObject { put("blueprint", "service"); put("identifier", "payments-api") },
        verdict: String = "PASS",
        checkedAt: Long = now,
        extra: Map<String, JsonElement> = emptyMap(),
    ): JsonObject = JsonObject(
        mapOf(
            "rule" to JsonPrimitive(rule),
            "checkId" to JsonPrimitive(checkId),
            "entity" to entity,
            "verdict" to JsonPrimitive(verdict),
            "checkedAt" to JsonPrimitive(checkedAt),
        ) + extra,
    )

    private fun detailOf(element: JsonElement): String? = (sanitizeResultRow(element, now) as? RowCheck.Invalid)?.detail

    private fun valid(element: JsonElement) = assertIs<RowCheck.Valid>(sanitizeResultRow(element, now)).row

    private fun repository(value: String): JsonElement = buildJsonObject { put("repository", value) }

    @Test
    fun `a minimal row is valid, by identity as written and with the optional members absent`() {
        val parsed = valid(row())
        assertEquals("ADR-0042", parsed.rule)
        assertEquals(EntityTarget.Identity("service", "payments-api"), parsed.target)
        assertEquals(ConformanceVerdict.PASS, parsed.verdict)
        assertNull(parsed.evidenceUrl)
        assertNull(parsed.message)
    }

    @Test
    fun `each member's first broken bound answers its own fixed sentence, in the contract's order`() {
        assertEquals(ResultDetail.RULE, detailOf(row(rule = "adr-0042")))
        assertEquals(ResultDetail.RULE, detailOf(row(rule = "ADR-1")))
        assertEquals(ResultDetail.RULE, detailOf(row(rule = "ADR-" + "1".repeat(40))))
        assertEquals(ResultDetail.CHECK_ID, detailOf(row(checkId = "Upper")))
        assertEquals(ResultDetail.CHECK_ID, detailOf(row(checkId = "a".repeat(65))))
        assertEquals(ResultDetail.VERDICT, detailOf(row(verdict = "pass")))
        assertEquals(ResultDetail.VERDICT, detailOf(row(verdict = "MAYBE")))
        // Two faults: the earlier member wins.
        assertEquals(ResultDetail.RULE, detailOf(row(rule = "x", checkId = "Y", verdict = "?")))
        assertEquals(ResultDetail.CHECK_ID, detailOf(row(checkId = "Y", verdict = "?")))
        assertEquals(ResultDetail.VERDICT, detailOf(row(verdict = "?", checkedAt = 0)))
        assertEquals(ResultDetail.CHECKED_AT, detailOf(row(checkedAt = 0, extra = mapOf("message" to JsonPrimitive("a\nb")))))
    }

    @Test
    fun `every verdict of the contract is accepted, and only those`() {
        listOf("PASS", "FAIL", "NOT_APPLICABLE", "ERROR").forEach {
            assertEquals(ConformanceVerdict.valueOf(it), valid(row(verdict = it)).verdict)
        }
        listOf("", "Pass", " PASS", "SKIPPED", "not_applicable", "NOT APPLICABLE", "NA").forEach {
            assertEquals(ResultDetail.VERDICT, detailOf(row(verdict = it)), it)
        }
    }

    @Test
    fun `checkedAt is accepted from thirty days ago to five minutes ahead, inclusive, and refused one millisecond outside`() {
        valid(row(checkedAt = now - MAX_RESULT_AGE_MILLIS))
        valid(row(checkedAt = now + MAX_RESULT_SKEW_MILLIS))
        assertEquals(ResultDetail.CHECKED_AT, detailOf(row(checkedAt = now - MAX_RESULT_AGE_MILLIS - 1)))
        assertEquals(ResultDetail.CHECKED_AT, detailOf(row(checkedAt = now + MAX_RESULT_SKEW_MILLIS + 1)))
        assertEquals(ResultDetail.CHECKED_AT, detailOf(row(checkedAt = Long.MIN_VALUE)))
        assertEquals(ResultDetail.CHECKED_AT, detailOf(row(checkedAt = Long.MAX_VALUE)))
    }

    @Test
    fun `the entity is exactly one form, by identity, by repository or by id`() {
        val identity = buildJsonObject { put("blueprint", "svc"); put("identifier", "a") }
        assertEquals(EntityTarget.Identity("svc", "a"), valid(row(entity = identity)).target)
        val written = repository("https://GitHub.com/acme/a.git")
        assertEquals(EntityTarget.Repository("https://github.com/acme/a"), valid(row(entity = written)).target)

        val forms = mapOf(
            "empty object" to buildJsonObject { },
            "blueprint alone" to buildJsonObject { put("blueprint", "svc") },
            "identifier alone" to buildJsonObject { put("identifier", "a") },
            "identity and repository" to buildJsonObject {
                put("blueprint", "svc")
                put("identifier", "a")
                put("repository", "https://h/a")
            },
            "blueprint and repository" to buildJsonObject { put("blueprint", "svc"); put("repository", "https://h/a") },
            "explicit nulls" to buildJsonObject { put("blueprint", JsonNull); put("identifier", JsonNull); put("repository", JsonNull) },
        )
        forms.forEach { (label, entity) -> assertEquals(ResultDetail.ENTITY_FORM, detailOf(row(entity = entity)), label) }
    }

    @Test
    fun `an entity id is a JSON integer of one to ten digits up to 2147483647, and exactly one entity form`() {
        fun byId(value: JsonElement) = buildJsonObject { put("id", value) }
        valid(row(entity = byId(JsonPrimitive(1)))).let { assertEquals(EntityTarget.Id(1u), it.target) }
        assertEquals(EntityTarget.Id(2_147_483_647u), valid(row(entity = byId(JsonPrimitive(2_147_483_647L)))).target)
        assertEquals(EntityTarget.Id(1234567890u), valid(row(entity = byId(JsonPrimitive(1_234_567_890L)))).target)
        val refused = mapOf(
            "zero" to JsonPrimitive(0),
            "negative" to JsonPrimitive(-1),
            "one past the bound" to JsonPrimitive(2_147_483_648L),
            "eleven digits" to JsonPrimitive(12_345_678_901L),
            "a string of digits" to JsonPrimitive("5"),
            "a fraction" to JsonPrimitive(1.5),
            "a whole fraction" to Json.parseToJsonElement("1.0"),
            "an exponent" to Json.parseToJsonElement("1e2"),
            "a leading zero" to Json.parseToJsonElement("007"),
            "a plus sign" to Json.parseToJsonElement("+5"),
            "a boolean" to JsonPrimitive(true),
            "an object" to buildJsonObject { put("n", 1) },
            "an array" to JsonArray(listOf(JsonPrimitive(1))),
            "an empty string" to JsonPrimitive(""),
        )
        refused.forEach { (label, value) -> assertEquals(ResultDetail.ENTITY_ID, detailOf(row(entity = byId(value))), label) }
        assertEquals("entity.id must be an integer from 1 to 2147483647.", ResultDetail.ENTITY_ID)
        assertEquals("entity must be exactly one of {blueprint, identifier}, {repository} or {id}.", ResultDetail.ENTITY_FORM)

        // An explicit null id is absent: the other forms still work, and an id of null alone is no form.
        assertEquals(
            EntityTarget.Identity("svc", "a"),
            valid(row(entity = buildJsonObject { put("blueprint", "svc"); put("identifier", "a"); put("id", JsonNull) })).target,
        )
        assertEquals(ResultDetail.ENTITY_FORM, detailOf(row(entity = byId(JsonNull))))

        // Exactly one form: an id beside any other member is the form sentence, never an id check.
        val mixed = mapOf(
            "id and identity" to buildJsonObject { put("id", 1); put("blueprint", "svc"); put("identifier", "a") },
            "id and repository" to buildJsonObject { put("id", 1); put("repository", "https://h/a") },
            "id and blueprint" to buildJsonObject { put("id", 1); put("blueprint", "svc") },
            "all three" to buildJsonObject {
                put("id", 1)
                put("blueprint", "svc")
                put("identifier", "a")
                put("repository", "https://h/a")
            },
            "a bad id beside a repository" to buildJsonObject { put("id", 0); put("repository", "https://h/a") },
        )
        mixed.forEach { (label, entity) -> assertEquals(ResultDetail.ENTITY_FORM, detailOf(row(entity = entity)), label) }
    }

    @Test
    fun `identity members follow the entity write grammar`() {
        fun by(blueprint: String, identifier: String) = buildJsonObject { put("blueprint", blueprint); put("identifier", identifier) }
        assertEquals(ResultDetail.BLUEPRINT, detailOf(row(entity = by("", "a"))))
        assertEquals(ResultDetail.BLUEPRINT, detailOf(row(entity = by("a b", "a"))))
        assertEquals(ResultDetail.BLUEPRINT, detailOf(row(entity = by("x".repeat(101), "a"))))
        assertEquals(ResultDetail.BLUEPRINT, detailOf(row(entity = by("é", "a"))))
        valid(row(entity = by("x".repeat(100), "a")))
        assertEquals(ResultDetail.IDENTIFIER, detailOf(row(entity = by("svc", ""))))
        assertEquals(ResultDetail.IDENTIFIER, detailOf(row(entity = by("svc", "."))))
        assertEquals(ResultDetail.IDENTIFIER, detailOf(row(entity = by("svc", ".."))))
        assertEquals(ResultDetail.IDENTIFIER, detailOf(row(entity = by("svc", "a b"))))
        assertEquals(ResultDetail.IDENTIFIER, detailOf(row(entity = by("svc", "a".repeat(201)))))
        valid(row(entity = by("svc", "a".repeat(200))))
        valid(row(entity = by("Svc", "Zażółć-gęślą.1")))
    }

    @Test
    fun `a repository is bounded as written, normalised, and refused when it carries credentials or cannot be read`() {
        assertEquals(ResultDetail.REPOSITORY, detailOf(row(entity = repository(""))))
        assertEquals(ResultDetail.REPOSITORY, detailOf(row(entity = repository("   "))))
        assertEquals(ResultDetail.REPOSITORY, detailOf(row(entity = repository("https://h/" + "a".repeat(491)))))
        // The bound applies BEFORE the trim, like the index's own: 500 characters of address plus a space is over.
        val exactly500 = "https://h/" + "a".repeat(490)
        valid(row(entity = repository(exactly500)))
        assertEquals(ResultDetail.REPOSITORY, detailOf(row(entity = repository("$exactly500 "))))
        assertEquals(ResultDetail.REPOSITORY, detailOf(row(entity = repository("https:///x"))))
        assertEquals(ResultDetail.REPOSITORY, detailOf(row(entity = repository("https://ci:pa/ss@github.com/x"))))
        // Credentials are dropped, never kept, and never echoed.
        val parsed = valid(row(entity = repository("https://user:secret@GitHub.com/Acme/App.git/")))
        assertEquals(EntityTarget.Repository("https://github.com/Acme/App"), parsed.target)
    }

    @Test
    fun `a repository with a control character, whitespace, credentials or a leading dash is INVALID, never sent to the database`() {
        listOf(
            "https://h/\u0000x", "https://h/a\u0001", "acme/a\u0000b", "https://h/a b", "https://h/a\tb", "-acme/app", "ci:pw@acme",
            "https://h/\u202Ex", "https://h/caf\u00e9",
        ).forEach { assertEquals(ResultDetail.REPOSITORY, detailOf(row(entity = repository(it))), it.replace(Regex("\\p{Cntrl}"), "?")) }
        // The query and the fragment never reach the index or the lookup.
        assertEquals(EntityTarget.Repository("https://h/x"), valid(row(entity = repository("https://H/x?token=abc#frag"))).target)
        // The ssh and scp forms fold to the one https address (2.45.0).
        listOf("git@github.com:acme/app.git", "ssh://git@github.com:22/acme/app", "http://GitHub.com/acme/app/").forEach {
            assertEquals(EntityTarget.Repository("https://github.com/acme/app"), valid(row(entity = repository(it))).target, it)
        }
    }

    @Test
    fun `the evidence URL is an absolute ASCII https URL without credentials of at most 2000 characters`() {
        fun url(value: String) = row(extra = mapOf("evidenceUrl" to JsonPrimitive(value)))
        assertEquals("https://ci.example.com/runs/1", valid(url("  https://ci.example.com/runs/1 ")).evidenceUrl)
        valid(url("https://ci.example.com/" + "a".repeat(1977)))
        val refused = listOf(
            "http://ci.example.com/1", "ftp://ci.example.com/1", "//ci.example.com/1", "ci.example.com/1", "https://", "https:///x",
            "https://user@ci.example.com/1", "https://user:pw@ci.example.com/1", "https://@ci.example.com/1",
            "https://ci.example.com/é", "https://ci.example.com/a b", "https://ci.example.com/‮", "https://ci.example.com:99999/1",
            "https://ci.example.com/" + "a".repeat(1978), "", "   ",
        )
        refused.forEach { assertEquals(ResultDetail.EVIDENCE_URL, detailOf(url(it)), it) }
        // An explicit null is the same as absent.
        assertNull(valid(row(extra = mapOf("evidenceUrl" to JsonNull))).evidenceUrl)
    }

    @Test
    fun `the message is one line of at most 500 characters, blank means none`() {
        fun message(value: String) = row(extra = mapOf("message" to JsonPrimitive(value)))
        assertEquals("3 classes use field injection", valid(message("  3 classes use field injection  ")).message)
        assertNull(valid(message("")).message)
        assertNull(valid(message("   ")).message)
        assertEquals(500, valid(message("m".repeat(500))).message!!.length)
        listOf("m".repeat(501), "two\nlines", "a\rb", "tab\there", "bell\u0007", "nul\u0000", "rtl‮text", "iso⁦x").forEach {
            assertEquals(ResultDetail.MESSAGE, detailOf(message(it)), it.take(12))
        }
    }

    @Test
    fun `a malformed row is the shape sentence, never an exception and never an echo`() {
        val shapes: List<JsonElement> = listOf(
            JsonPrimitive("a string"), JsonNull, JsonArray(emptyList()), buildJsonObject { },
            row().let { JsonObject(it - "rule") }, row().let { JsonObject(it - "entity") }, row().let { JsonObject(it - "checkedAt") },
            row(extra = mapOf("surprise" to JsonPrimitive(1))),
            JsonObject(row() + ("checkedAt" to JsonPrimitive("soon"))),
            JsonObject(row() + ("checkedAt" to JsonPrimitive(1.5))),
            JsonObject(row() + ("rule" to JsonPrimitive(42))),
            JsonObject(row() + ("entity" to JsonPrimitive("service/payments-api"))),
            JsonObject(row() + ("entity" to JsonNull)),
            JsonObject(row() + ("evidenceUrl" to JsonPrimitive(5))),
        )
        shapes.forEach { assertEquals(ResultDetail.SHAPE, detailOf(it), it.toString()) }
    }

    @Test
    fun `no sentence echoes a submitted value`() {
        val canary = "canary-9f3a"
        val hostile: List<JsonElement> = listOf(
            row(rule = canary), row(checkId = canary.uppercase()), row(verdict = canary),
            row(entity = buildJsonObject { put("blueprint", "a b $canary"); put("identifier", "x") }),
            row(entity = buildJsonObject { put("blueprint", "svc"); put("identifier", "a b $canary") }),
            row(entity = repository("https://u:$canary@/")),
            row(extra = mapOf("evidenceUrl" to JsonPrimitive("http://$canary"))),
            row(extra = mapOf("message" to JsonPrimitive("$canary\n"))),
        )
        hostile.forEach { assertTrue(canary !in detailOf(it).orEmpty(), it.toString()) }
    }

    @Test
    fun `the request needs a printable-ASCII run id of 1-128 characters and 1-200 rows`() {
        fun request(runId: String = "gha-991", rows: Int = 1) = ConformanceResultsRequest(runId, List(rows) { JsonObject(emptyMap()) })
        requireResultsRequest(request())
        requireResultsRequest(request(runId = "r".repeat(128), rows = 200))
        requireResultsRequest(request(runId = "!~"))
        listOf("", "r".repeat(129), "has space", "tab\t", "new\nline", "café", "\u007f", "a b").forEach {
            assertFailsWith<BadRequestException>(it.take(8)) { requireResultsRequest(request(runId = it)) }
        }
        assertFailsWith<BadRequestException> { requireResultsRequest(request(rows = 0)) }
        assertFailsWith<BadRequestException> { requireResultsRequest(request(rows = 201)) }
    }

    @Test
    fun `the due parameters`() {
        assertEquals(100, parseDueLimit(null))
        assertEquals(100, parseDueLimit(""))
        assertEquals(100, parseDueLimit("  "))
        assertEquals(1, parseDueLimit("1"))
        assertEquals(200, parseDueLimit("200"))
        listOf("0", "-1", "201", "abc", "1.5", "99999999999", "+5", " 5 ", "5 ", "0005", "\u0665", "1e1", "0x5")
            .forEach { assertFailsWith<BadRequestException>(it) { parseDueLimit(it) } }
        assertEquals("archunit-di", requireDueCheckId("archunit-di"))
        listOf(null, "", "Upper", "a b", "-lead", "a".repeat(65)).forEach {
            assertFailsWith<BadRequestException>(it.orEmpty()) { requireDueCheckId(it) }
        }
    }

    @Test
    fun `the request decodes strictly and keeps rows raw`() {
        val decoded = Json.decodeFromString(ConformanceResultsRequest.serializer(), """{"runId":"r","results":[1,"x",{"a":1}]}""")
        assertEquals(3, decoded.results.size)
        assertFailsWith<kotlinx.serialization.SerializationException> {
            Json.decodeFromString(ConformanceResultsRequest.serializer(), """{"runId":"r","results":[],"extra":1}""")
        }
    }
}
