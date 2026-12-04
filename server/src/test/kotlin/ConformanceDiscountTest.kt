package ch.nokillswit

import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A DISCOUNTED `report` key (2.45.0, V59) over the real routes: its rows are stored and answered `ACCEPTED` like any other, but no record
 * head counts them (the status, the people's `discounted` marker, the due work list) and one never clears a re-check request; counting the
 * key again restores everything, because no result row is ever updated or deleted.
 */
class ConformanceDiscountTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun HttpResponse.items(): List<JsonObject> = jsonObject().getValue("items").jsonArray.map { it.jsonObject }

    @Test
    fun `a discounted key's results are stored but leave the record unknown and due, flagged for people, never clearing a re-check`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-disc-admin", UserRole.ADMIN)
            val client = jsonClient()
            val (discountedId, discountedKey, _) = mintScopedKey(IntegrationScope.REPORT, "ci-discounted-" + UUID.randomUUID())
            val (honestId, honestKey, _) = mintScopedKey(IntegrationScope.REPORT, "ci-honest-" + UUID.randomUUID())
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val bp = unique("bp-cf-disc")
            val name = unique("ent-disc")
            val check = unique("check")
            val key = uniqueRuleKey()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val id = admin.postJson("/api/v1/entities", runnerEntity(bp, name)).body<EntityResponse>().id
                val by = TestUsers.seed(uniqueEmail("cf-disc-by"), "pw")
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), by)
                runner.cycle(key)
                val record = TestConformance.openRecordId(key, id)
                val now = runner.now.get()
                TestConformance.setRecheck(record, now - 5_000)

                suspend fun due() = client.getDue(honestKey, "?checkId=$check").items()
                suspend fun machineRow() = client.get("/integration/conformance/v1/rules/$key/records") {
                    header(HttpHeaders.Authorization, "Bearer $rulesKey")
                }.items().single()
                suspend fun peopleRow() = admin.get("/api/v1/conformance/rules/$key/records").items().single()
                suspend fun entityRow() = admin.get("/api/v1/entities/$id/conformance").items().single()

                // The key is discounted BEFORE it reports: an administrator's call, through the registry endpoint.
                assertEquals(
                    HttpStatusCode.OK,
                    admin.put("/api/v1/integration-clients/$discountedId/results-discount") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"discounted":true}""")
                    }.status,
                )
                val reported = client.postResults(
                    discountedKey,
                    resultsBody("run-d", resultRow(key, check, now - 1_000, "PASS", blueprint = bp, identifier = name)),
                )
                assertEquals(listOf("ACCEPTED"), reported.answers().map { it.statusOf() }, "a discounted key is answered like any other")
                assertEquals(1, TestConformance.resultRows(key).size, "and its row is stored")

                // Nothing counts it: the record reads as if no result existed, and the re-check request is still pending.
                assertTrue(machineRow().text("status") in setOf("UNKNOWN", "ADOPTING"), machineRow().toString())
                assertEquals(JsonNull, machineRow()["latest"])
                assertFalse("discounted" in machineRow(), "the machine row is 6.7's, with no discount member")
                assertEquals(JsonPrimitive(true), peopleRow()["discounted"], "people are told a discounted result is ignored")
                assertEquals(JsonNull, peopleRow()["latest"])
                assertEquals(JsonPrimitive(true), entityRow()["discounted"])
                assertTrue(entityRow().getValue("recheckRequestedAt") != JsonNull, "a discounted PASS never clears a re-check request")
                val listed = due()
                assertEquals(listOf(name), listed.map { it.getValue("entity").jsonObject.text("identifier") }, "the record is due again")

                // An honest key's newer PASS counts: COMPLIANT, the request cleared, nothing due, and no marker (the newest PASS is
                // honest).
                val honest = client.postResults(
                    honestKey,
                    resultsBody("run-h", resultRow(key, check, now - 500, "PASS", blueprint = bp, identifier = name)),
                )
                assertEquals(listOf("ACCEPTED"), honest.answers().map { it.statusOf() })
                assertEquals("COMPLIANT", machineRow().text("status"))
                assertEquals(JsonNull, peopleRow()["discounted"])
                assertEquals(JsonNull, entityRow()["discounted"])
                assertEquals(JsonNull, entityRow()["recheckRequestedAt"])
                assertEquals(emptyList(), due())

                // A discounted key's NEWER PASS is ignored beside it, and flagged: the honest one stays the head.
                runner.now.addAndGet(1_000)
                client.postResults(
                    discountedKey,
                    resultsBody("run-d2", resultRow(key, check, runner.now.get() - 100, "FAIL", blueprint = bp, identifier = name)),
                )
                assertEquals("COMPLIANT", machineRow().text("status"), "the discounted FAIL is ignored")
                assertEquals(JsonPrimitive(true), peopleRow()["discounted"])

                // Counting the key again restores its rows: the newer FAIL is now the head.
                assertEquals(
                    HttpStatusCode.OK,
                    admin.put("/api/v1/integration-clients/$discountedId/results-discount") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"discounted":false}""")
                    }.status,
                )
                assertEquals("NON_COMPLIANT", machineRow().text("status"))
                assertEquals(JsonNull, peopleRow()["discounted"])
                assertEquals(3, TestConformance.resultRows(key).size, "no row was ever deleted")
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
                listOf(discountedId, honestId, rulesId).forEach { TestIntegrationClients.service.revoke(it) }
            }
        }
}
