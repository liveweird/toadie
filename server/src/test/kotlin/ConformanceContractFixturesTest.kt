package ch.nokillswit

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The `conformance/v1` contract fixtures: `CONTRACT.md` section 6.11's examples copied verbatim, with two
 * approved change requests — T-CR-2 wraps `records-page` in the standard page envelope, and H-CR-1 adds
 * `rule-deleted` (`rule` as the soft-delete push: WITHDRAWN, `deleted: true`, revision 8).
 */
internal val CONFORMANCE_FIXTURES = listOf(
    "preview-request", "preview-response", "rule", "rule-deleted", "rule-response", "waivers", "waivers-response",
    "summary", "records-page", "records-page-manual", "records-page-exempt", "due", "results-request", "results-response",
)

/** One contract fixture as a JSON object; the later conformance tests send and compare these. */
internal fun conformanceFixture(name: String): JsonObject {
    val resource = assertNotNull(
        object {}.javaClass.getResource("/conformance-contract/v1/$name.json"),
        "missing contract fixture $name.json",
    )
    return Json.parseToJsonElement(resource.readText()).jsonObject
}

/**
 * Pins the fixture set itself: every file the contract names exists and parses, no stray file joins
 * the directory unnoticed, and the fixtures agree with each other where they share a value. A fixture
 * change is a contract change and goes to the user first.
 */
class ConformanceContractFixturesTest {
    @Test
    fun `every contract fixture exists and is a JSON object`() {
        CONFORMANCE_FIXTURES.forEach { conformanceFixture(it) }
    }

    @Test
    fun `the fixture directory holds exactly the contract's files`() {
        val dir = File(assertNotNull(object {}.javaClass.getResource("/conformance-contract/v1")).toURI())
        val present = dir.listFiles().orEmpty().map { it.name }.sorted()
        // CONTRACT.md is the contract itself, kept byte-identical with Hammurabi's copy (its "Changing the contract").
        assertEquals((CONFORMANCE_FIXTURES.map { "$it.json" } + "CONTRACT.md").sorted(), present)
    }

    @Test
    fun `the rule push and its answer name the same key and revision`() {
        val rule = conformanceFixture("rule")
        val answer = conformanceFixture("rule-response")
        assertEquals(rule.getValue("key").jsonPrimitive.content, answer.getValue("key").jsonPrimitive.content)
        assertEquals(rule.getValue("revision").jsonPrimitive.content, answer.getValue("revision").jsonPrimitive.content)
    }

    @Test
    fun `the soft-delete push is the rule document withdrawn, flagged deleted and one revision later`() {
        val rule = conformanceFixture("rule")
        val deleted = conformanceFixture("rule-deleted")
        assertNull(rule["deleted"], "rule.json stays without deleted (H-CR-1)")
        assertEquals("WITHDRAWN", deleted.getValue("status").jsonPrimitive.content)
        assertEquals(true, deleted.getValue("deleted").jsonPrimitive.boolean)
        assertEquals(rule.getValue("revision").jsonPrimitive.int + 1, deleted.getValue("revision").jsonPrimitive.int)
        val unchanged = setOf("revision", "status", "deleted")
        assertEquals(rule.filterKeys { it !in unchanged }, deleted.filterKeys { it !in unchanged })
    }

    @Test
    fun `the records fixture is the standard page envelope around one row`() {
        val page = conformanceFixture("records-page")
        assertEquals(setOf("items", "page", "pageSize", "total"), page.keys)
        assertEquals(page.getValue("total").jsonPrimitive.int, page.getValue("items").jsonArray.size)
    }

    @Test
    fun `the manual records fixture is the automated page envelope with a manual row of the same key set`() {
        val automated = conformanceFixture("records-page")
        val manual = conformanceFixture("records-page-manual")
        assertEquals(automated.keys, manual.keys)
        assertEquals(1, manual.getValue("items").jsonArray.size)
        val autoRow = automated.getValue("items").jsonArray.single().jsonObject
        val row = manual.getValue("items").jsonArray.single().jsonObject
        assertEquals(autoRow.keys, row.keys)
        assertEquals("MANUAL", row.getValue("mode").jsonPrimitive.content)
        val latest = row.getValue("latest").jsonObject
        assertEquals(autoRow.getValue("latest").jsonObject.keys, latest.keys)
        assertEquals(JsonNull, latest.getValue("evidenceUrl"))
        assertEquals(JsonNull, row.getValue("freshUntil"))
        val checkedAt = latest.getValue("checkedAt").jsonPrimitive.content.toLong()
        val expectedDue = Instant.ofEpochMilli(checkedAt).atZone(ZoneOffset.UTC).toLocalDate().plusDays(90).toString()
        assertEquals(expectedDue, row.getValue("dueOn").jsonPrimitive.content)
    }

    @Test
    fun `the waiver answer names the pushed set's revision and the same key as the rule`() {
        val set = conformanceFixture("waivers")
        val answer = conformanceFixture("waivers-response")
        assertEquals(setOf("key", "revision", "applied"), answer.keys)
        assertEquals(set.getValue("revision").jsonPrimitive.content, answer.getValue("revision").jsonPrimitive.content)
        assertEquals(conformanceFixture("rule").getValue("key").jsonPrimitive.content, answer.getValue("key").jsonPrimitive.content)
        assertEquals(true, answer.getValue("applied").jsonPrimitive.boolean)
    }

    @Test
    fun `the exempt records fixture is the records envelope around the waived row of the rule's override entity`() {
        val automated = conformanceFixture("records-page")
        val exempt = conformanceFixture("records-page-exempt")
        assertEquals(automated.keys, exempt.keys)
        assertEquals(1, exempt.getValue("items").jsonArray.size)
        val row = exempt.getValue("items").jsonArray.single().jsonObject
        assertEquals(automated.getValue("items").jsonArray.single().jsonObject.keys, row.keys)
        assertEquals("EXEMPT", row.getValue("status").jsonPrimitive.content)
        assertEquals("MANUAL", row.getValue("mode").jsonPrimitive.content)
        listOf("latest", "freshUntil", "dueOn").forEach { assertEquals(JsonNull, row.getValue(it), it) }
        val waiver = conformanceFixture("waivers").getValue("waivers").jsonArray.single().jsonObject
        assertEquals(waiver.filterKeys { it != "entity" }, row.getValue("waiver").jsonObject, "the 6.5 waiver without its entity")
        val identity = row.getValue("entity").jsonObject
        assertEquals(waiver.getValue("entity").jsonObject.getValue("identifier"), identity.getValue("identifier"))
        val override = conformanceFixture("rule").getValue("overrides").jsonArray.single().jsonObject
        assertEquals(override.getValue("entity").jsonObject.getValue("identifier"), identity.getValue("identifier"))
        assertEquals(override.getValue("mode"), row.getValue("mode"))
    }
}
