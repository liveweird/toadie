package ch.nokillswit

import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The runner's result history (2.46.0): `GET /api/v1/entities/{id}/conformance/{key}/results` over the real routes: every verdict
 * newest first with the runner's run id, check id, message and reporter, the attestations never listed (and the runner's never in the
 * attestation history), a DISCOUNTED key's rows listed and flagged (never hidden), the closed records and the soft-deleted twins read
 * like the attestation history, the refusal ladder, paging and sorting.
 */
class ConformanceResultHistoryTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun HttpClient.results(entityId: Any, key: String, query: String = ""): HttpResponse =
        get("/api/v1/entities/$entityId/conformance/$key/results$query")

    private suspend fun HttpResponse.items(): List<JsonObject> = jsonObject().getValue("items").jsonArray.map { it.jsonObject }

    private fun List<JsonObject>.ids(): List<Long> = map { it.getValue("id").jsonPrimitive.long }

    @Test
    fun `three verdicts read back newest first with their runner members, the attestations excluded and a discounted key's rows flagged`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-res-hist", UserRole.ADMIN)
            val client = jsonClient()
            val (_, honestKey, _) = mintScopedKey(IntegrationScope.REPORT, "ci-honest-" + UUID.randomUUID())
            val (discountedId, discountedKey, _) = mintScopedKey(IntegrationScope.REPORT, "ci-discounted-" + UUID.randomUUID())
            val bp = unique("bp-cf-rh")
            val name = unique("ent-rh")
            val check = unique("check")
            val key = uniqueRuleKey()
            val by = TestUsers.seed(uniqueEmail("cf-res-hist-by"), "pw")
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val id = admin.postJson("/api/v1/entities", runnerEntity(bp, name)).body<EntityResponse>().id
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), by)
                runner.cycle(key)
                val record = TestConformance.openRecordId(key, id)

                assertEquals(0, admin.results(id, key).jsonObject().getValue("total").jsonPrimitive.int, "nothing reported: an empty page")

                val start = runner.now.get()
                runner.now.set(start + 10_000)
                val evidence = "https://ci.example.com/runs/1"
                client.postResults(
                    honestKey,
                    resultsBody(
                        "run-1",
                        resultRow(
                            key, check, start + 1_000, "PASS",
                            blueprint = bp, identifier = name, evidenceUrl = evidence, message = "all green",
                        ),
                    ),
                )
                runner.now.set(start + 20_000)
                client.postResults(
                    honestKey,
                    resultsBody(
                        "run-2",
                        resultRow(key, check, start + 2_000, "FAIL", blueprint = bp, identifier = name, message = "two violations"),
                    ),
                )
                runner.now.set(start + 30_000)
                client.postResults(
                    honestKey,
                    resultsBody("run-3", resultRow(key, check, start + 3_000, "ERROR", blueprint = bp, identifier = name)),
                )
                // An attestation on the same record is not a runner result.
                TestConformance.result(record, by, "PASS", start + 4_000, note = "a person's review")

                val listed = admin.results(id, key).items()
                assertEquals(listOf("ERROR", "FAIL", "PASS"), listed.map { it.getValue("verdict").jsonPrimitive.content }, "newest first")
                assertEquals(listOf("run-3", "run-2", "run-1"), listed.map { it.getValue("runId").jsonPrimitive.content })
                assertEquals(setOf(check), listed.map { it.getValue("checkId").jsonPrimitive.content }.toSet())
                assertEquals(
                    setOf(
                        "id", "verdict", "checkedAt", "receivedAt", "checkId", "runId", "message", "evidenceUrl", "reporter", "discounted",
                        "recordClosedAt", "entityDeleted",
                    ),
                    listed.first().keys,
                )
                val pass = listed.last()
                assertEquals(JsonPrimitive("all green"), pass["message"])
                assertEquals(JsonPrimitive(evidence), pass["evidenceUrl"])
                assertEquals(JsonPrimitive(start + 1_000), pass["checkedAt"])
                assertEquals(JsonPrimitive(start + 10_000), pass["receivedAt"], "receivedAt is the server's clock at the write")
                assertEquals(JsonNull, listed.first()["message"])
                assertEquals(listOf(false, false, false), listed.map { it.getValue("discounted").jsonPrimitive.content.toBoolean() })
                assertEquals(JsonNull, pass["recordClosedAt"])
                assertEquals(JsonPrimitive(false), pass["entityDeleted"])
                assertEquals(
                    listOf("a person's review"),
                    admin.get("/api/v1/entities/$id/conformance/$key/attestations").items().map { it.text("note") },
                    "the attestation history lists only the person's row, never the runner's",
                )

                // A key an administrator DISCOUNTS: its row is stored, listed and flagged; counting it again clears the flag.
                runner.now.set(start + 40_000)
                client.postResults(
                    discountedKey,
                    resultsBody("run-d", resultRow(key, check, start + 3_500, "PASS", blueprint = bp, identifier = name)),
                )
                TestIntegrationClients.service.setResultsDiscount(discountedId, true)
                val flagged = admin.results(id, key).items()
                assertEquals(4, flagged.size, "a discounted key's row is listed, never hidden")
                assertEquals(
                    listOf("run-d" to true, "run-3" to false, "run-2" to false, "run-1" to false),
                    flagged.map { it.text("runId") to it.text("discounted").toBoolean() },
                )
                TestIntegrationClients.service.setResultsDiscount(discountedId, false)
                assertEquals(false, admin.results(id, key).items().any { it.getValue("discounted").jsonPrimitive.content.toBoolean() })

                // Paging and sorting.
                val ids = admin.results(id, key).items().ids()
                assertEquals(ids.reversed(), admin.results(id, key, "?sort=id").items().ids())
                val page2 = admin.results(id, key, "?pageSize=3&page=2")
                assertEquals(listOf(ids.last()), page2.items().ids())
                assertEquals(4, page2.jsonObject().getValue("total").jsonPrimitive.int)
                listOf("?sort=note", "?sort=reporter", "?page=0", "?pageSize=101").forEach {
                    assertEquals(HttpStatusCode.BadRequest, admin.results(id, key, it).status, it)
                }

                // The refusal ladder: 401, 400 (key grammar), 404 (entity, then rule).
                assertEquals(HttpStatusCode.Unauthorized, client.results(id, key).status)
                assertEquals(HttpStatusCode.BadRequest, admin.results(id, "ADR-1").status)
                assertEquals(HttpStatusCode.NotFound, admin.results(2_000_000_000, uniqueRuleKey()).status)
                assertEquals(HttpStatusCode.NotFound, admin.results(id, uniqueRuleKey()).status)
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `the result history follows closed records and soft-deleted twins like the attestation history`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-res-hist-id", UserRole.ADMIN)
        val bp = unique("bp-cf-rhi")
        val ident = unique("ent-rhi")
        val recreated = ident.replaceFirstChar { it.uppercase() }
        val check = unique("check")
        val key = uniqueRuleKey()
        val by = TestUsers.seed(uniqueEmail("cf-res-hist-id-by"), "pw")
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val first = admin.postJson("/api/v1/entities", runnerEntity(bp, ident)).body<EntityResponse>().id
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), by)
            runner.cycle(key)
            val base = runner.now.get()
            val firstRecord = TestConformance.openRecordId(key, first)
            val r1 = TestConformance.runnerResult(firstRecord, by, "PASS", base + 1_000, checkId = check, runId = "r1")
            // The entity leaves the scope and re-enters: a new record with a result of its own.
            TestConformance.closeRecord(key, first, leftAt = base + 2_000)
            TestConformance.openRecord(key, first, enteredAt = base + 2_000)
            val reopenedRecord = TestConformance.openRecordId(key, first)
            val r2 = TestConformance.runnerResult(reopenedRecord, by, "FAIL", base + 3_000, checkId = check, runId = "r2")
            val own = admin.results(first, key).items()
            assertEquals(listOf(r2.toLong(), r1.toLong()), own.ids())
            assertEquals(listOf(JsonNull, JsonPrimitive(base + 2_000)), own.map { it["recordClosedAt"] })

            // Deleted and re-created under another case: the new entity's history still lists both, as the deleted entity's.
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entities/$first").status)
            runner.cycle(key)
            val second = admin.postJson("/api/v1/entities", runnerEntity(bp, recreated)).body<EntityResponse>().id
            runner.cycle(key)
            val secondRecord = TestConformance.openRecordId(key, second)
            val r3 = TestConformance.runnerResult(secondRecord, by, "PASS", base + 4_000, checkId = check, runId = "r3")
            val items = admin.results(second, key).items()
            assertEquals(listOf(r3.toLong(), r2.toLong(), r1.toLong()), items.ids())
            assertEquals(listOf(false, true, true), items.map { it.getValue("entityDeleted").jsonPrimitive.content.toBoolean() })
            assertEquals(JsonNull, items.first()["recordClosedAt"])
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(ident, recreated)
            TestBlueprints.remove(bp)
        }
    }
}
