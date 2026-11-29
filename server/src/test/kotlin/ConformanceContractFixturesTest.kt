package ch.nokillswit

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The `conformance/v1` contract fixtures: the shared design's section 6.11 examples copied verbatim, with two
 * approved change requests — T-CR-2 wraps `records-page` in the standard page envelope, and H-CR-1 adds
 * `rule-deleted` (`rule` as the soft-delete push: WITHDRAWN, `deleted: true`, revision 8).
 */
internal val CONFORMANCE_FIXTURES = listOf(
    "preview-request", "preview-response", "rule", "rule-deleted", "rule-response", "waivers",
    "summary", "records-page", "due", "results-request", "results-response",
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
        assertEquals(CONFORMANCE_FIXTURES.map { "$it.json" }.sorted(), present)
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
}
