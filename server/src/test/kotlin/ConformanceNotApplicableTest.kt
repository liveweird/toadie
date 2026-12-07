package ch.nokillswit

import ch.nokillswit.entities.EntityGraph
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The `NOT_APPLICABLE` verdict and status (contract change request A-CR-1, 2.52.0) over HTTP against the real server with the
 * feature clock pinned: a runner reports it, the record's status becomes `NOT_APPLICABLE` (a decisive result: grace period included,
 * stale after the freshness window like any result, never a violation), and every read that enumerates statuses carries it. The
 * fixtures are the contract's, sent verbatim. Query texts spell the dollar as `#`.
 */
class ConformanceNotApplicableTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun q(text: String) = text.replace('#', '$')

    private val hour = 3_600_000L
    private val day = 24 * hour

    private suspend fun HttpClient.create(blueprint: String, identifier: String): UInt =
        postJson("/api/v1/entities", runnerEntity(blueprint, identifier)).also { assertEquals(HttpStatusCode.Created, it.status) }
            .body<EntityResponse>().id

    private suspend fun HttpClient.page(rulesKey: String, rule: String, query: String = ""): JsonObject =
        get("/integration/conformance/v1/rules/$rule/records?pageSize=100$query") { header(HttpHeaders.Authorization, "Bearer $rulesKey") }
            .jsonObject()

    private fun JsonObject.rows(): List<JsonObject> = getValue("items").jsonArray.map { it.jsonObject }

    private fun JsonObject.identifier(): String = getValue("entity").jsonObject.text("identifier")

    private suspend fun HttpClient.shown(query: String): Set<String> =
        get("/api/v1/entities/graph?query=${URLEncoder.encode(q(query), "UTF-8").replace("+", "%20")}").body<EntityGraph>()
            .nodes.map { it.identifier }.toSet()

    private suspend fun HttpClient.putRule(key: String, apiKey: String, body: String) =
        put("/integration/conformance/v1/rules/$key") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $apiKey")
            setBody(body)
        }

    @Test
    fun `the not-applicable fixtures are accepted verbatim and answered in the fixtures' shape`() = testApplication {
        runner.start(this)
        val request = conformanceFixture("results-request-not-applicable")
        val fixtureRow = request.getValue("results").jsonArray.single().jsonObject
        val checkedAt = fixtureRow.getValue("checkedAt").jsonPrimitive.content.toLong()
        runner.now.set(checkedAt + hour)
        TestConformance.purge("ADR-0042")
        val admin = seededClient("cf-na-fixture", UserRole.ADMIN)
        val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT, name = "anubis")
        val client = jsonClient()
        val bp = unique("bp-cf-na-fixture")
        val name = unique("ent-cf-na-fixture")
        val repository = fixtureRow.getValue("entity").jsonObject.getValue("repository").jsonPrimitive.content
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.postJson("/api/v1/entities", runnerEntity(bp, name, repository))
            // rule.json, its scope the only substitution: its complyBy (2027-03-31) is still ahead, so a FAIL here would read ADOPTING
            // and the NOT_APPLICABLE below must hold regardless.
            val rule = conformanceFixture("rule")
            val scoped = JsonObject(rule + ("scope" to buildJsonObject { put("query", "MATCH (s:`$bp`) RETURN s") }))
            assertEquals(HttpStatusCode.OK, client.putRule("ADR-0042", rulesKey, scoped.toString()).status)
            runner.cycle("ADR-0042")

            // results-request-not-applicable.json, verbatim, answered ACCEPTED in results-response.json's shape.
            val response = client.postResults(reportKey, request.toString())
            assertEquals(HttpStatusCode.OK, response.status)
            val answer = response.answers().single()
            assertEquals(conformanceFixture("results-response").getValue("results").jsonArray.single().jsonObject.keys, answer.keys)
            assertEquals("ACCEPTED", answer.statusOf())

            // The records row has records-page-not-applicable.json's shape and values (identity members aside).
            val expected = conformanceFixture("records-page-not-applicable").getValue("items").jsonArray.single().jsonObject
            val page = client.page(rulesKey, "ADR-0042")
            assertEquals(conformanceFixture("records-page-not-applicable").keys, page.keys)
            val row = page.rows().single()
            assertEquals(expected.keys, row.keys)
            assertEquals(JsonPrimitive("NOT_APPLICABLE"), row["status"])
            assertEquals(expected["status"], row["status"])
            assertEquals(expected["mode"], row["mode"])
            assertEquals(expected["latest"], row["latest"], "verdict NOT_APPLICABLE, no evidence link, the key's name as the reporter")
            assertEquals(JsonNull, row.getValue("latest").jsonObject["evidenceUrl"])
            assertEquals(expected["freshUntil"], row["freshUntil"])
            assertEquals(JsonNull, row["dueOn"])
            assertEquals(JsonNull, row["waiver"])

            // 6.6: all seven keys in the fixture's order, adding up to the total.
            val summary = client.get("/integration/conformance/v1/rules/ADR-0042/summary") {
                header(HttpHeaders.Authorization, "Bearer $rulesKey")
            }.jsonObject()
            assertEquals(conformanceFixture("summary").keys, summary.keys)
            val byStatus = summary.getValue("byStatus").jsonObject
            assertEquals(conformanceFixture("summary").getValue("byStatus").jsonObject.keys.toList(), byStatus.keys.toList())
            assertEquals(1, byStatus.getValue("NOT_APPLICABLE").jsonPrimitive.int)
            assertEquals(summary.getValue("total").jsonPrimitive.int, byStatus.values.sumOf { it.jsonPrimitive.int })

            // 6.8: a fresh NOT_APPLICABLE is not due; eight days later it is, as STALE.
            val fresh = client.getDue(reportKey, "?checkId=archunit-constructor-injection&limit=100").jsonObject()
            assertEquals(emptyList(), fresh.getValue("items").jsonArray.toList())
            runner.now.addAndGet(8 * day)
            val due = client.getDue(reportKey, "?checkId=archunit-constructor-injection&limit=100").jsonObject()
            val item = due.getValue("items").jsonArray.single().jsonObject
            assertEquals("STALE", item.text("reason"))
            assertEquals(name, item.getValue("entity").jsonObject.text("identifier"))
            assertEquals("STALE", client.page(rulesKey, "ADR-0042").rows().single().statusOf())
        } finally {
            TestConformance.purge("ADR-0042")
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(rulesId)
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    @Test
    fun `NOT_APPLICABLE sorts, filters, is no violation, is not due while fresh, and an ERROR never hides it`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-na-admin", UserRole.ADMIN)
            val reader = seededClient("cf-na-reader", UserRole.USER)
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
            val client = jsonClient()
            val bp = unique("bp-cf-na")
            val names = List(5) { unique("ent-cf-na$it") }
            val key = uniqueRuleKey()
            val check = unique("check")
            val by = TestUsers.seed(uniqueEmail("cf-na-by"), "pw")
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val ids = names.map { admin.create(bp, it) }
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), by)
                runner.cycle(key)
                val now = runner.now.get()
                suspend fun record(index: Int) = TestConformance.openRecordId(key, ids[index])

                // 0 FAIL, 1 NOT_APPLICABLE, 2 PASS, 3 nothing, 4 NOT_APPLICABLE then a NEWER ERROR (the ERROR never hides it).
                TestConformance.runnerResult(record(0), by, "FAIL", now - hour, check)
                TestConformance.runnerResult(record(1), by, "NOT_APPLICABLE", now - hour, check, message = "no web module")
                TestConformance.runnerResult(record(2), by, "PASS", now - hour, check)
                TestConformance.runnerResult(record(4), by, "NOT_APPLICABLE", now - 2 * hour, check)
                TestConformance.runnerResult(record(4), by, "ERROR", now - hour, check, message = "boom")

                // Worst first: NON_COMPLIANT, UNKNOWN, the two NOT_APPLICABLE (by identifier), COMPLIANT.
                val page = client.page(rulesKey, key)
                val rows = page.rows()
                assertEquals(
                    listOf("NON_COMPLIANT", "UNKNOWN", "NOT_APPLICABLE", "NOT_APPLICABLE", "COMPLIANT"),
                    rows.map { it.statusOf() },
                )
                assertEquals(listOf(names[0], names[3], names[1], names[4], names[2]), rows.map { it.identifier() })
                val latestOfErrored = rows.single { it.identifier() == names[4] }.getValue("latest").jsonObject
                assertEquals(JsonPrimitive("NOT_APPLICABLE"), latestOfErrored["verdict"], "the older decisive result is the head")
                assertEquals(JsonPrimitive(now - 2 * hour), latestOfErrored["checkedAt"])
                assertEquals(JsonPrimitive(now - 2 * hour + 7 * day), rows.single { it.identifier() == names[4] }["freshUntil"])
                assertEquals(
                    JsonPrimitive("no web module"),
                    reader.get("/api/v1/entities/${ids[1]}/conformance").jsonObject().getValue("items").jsonArray.single()
                        .jsonObject["message"],
                )

                // 6.6 and the status filter, on both twins.
                val summary = client.get("/integration/conformance/v1/rules/$key/summary") {
                    header(HttpHeaders.Authorization, "Bearer $rulesKey")
                }.jsonObject()
                val byStatus = summary.getValue("byStatus").jsonObject
                assertEquals(
                    listOf("COMPLIANT", "NON_COMPLIANT", "ADOPTING", "EXEMPT", "NOT_APPLICABLE", "UNKNOWN", "STALE"),
                    byStatus.keys.toList(),
                )
                assertEquals(
                    mapOf(
                        "COMPLIANT" to 1, "NON_COMPLIANT" to 1, "ADOPTING" to 0, "EXEMPT" to 0, "NOT_APPLICABLE" to 2, "UNKNOWN" to 1,
                        "STALE" to 0,
                    ),
                    byStatus.mapValues { it.value.jsonPrimitive.int },
                )
                assertEquals(5, summary.getValue("total").jsonPrimitive.int)
                assertEquals(
                    setOf(names[1], names[4]),
                    client.page(rulesKey, key, "&status=NOT_APPLICABLE").rows().map { it.identifier() }.toSet(),
                )
                assertEquals(
                    client.page(rulesKey, key, "&status=NOT_APPLICABLE").getValue("total"),
                    reader.get("/api/v1/conformance/rules/$key/records?status=NOT_APPLICABLE").jsonObject().getValue("total"),
                )
                assertEquals(HttpStatusCode.BadRequest, client.get("/integration/conformance/v1/rules/$key/records?status=NOPE") {
                    header(HttpHeaders.Authorization, "Bearer $rulesKey")
                }.status)

                // A fresh NOT_APPLICABLE is in $rules and never in $violations.
                assertEquals(names.toSet(), admin.shown("MATCH (s:`$bp`) WHERE '$key' IN s.#rules RETURN s"))
                assertEquals(setOf(names[0]), admin.shown("MATCH (s:`$bp`) WHERE '$key' IN s.#violations RETURN s"))

                // 6.8: only the record nothing has judged is due; the fresh NOT_APPLICABLE, PASS and FAIL are not.
                val dueNames = client.getDue(reportKey, "?checkId=$check&limit=100").jsonObject().getValue("items").jsonArray
                    .map { it.jsonObject.getValue("entity").jsonObject.text("identifier") }
                assertEquals(listOf(names[3]), dueNames)

                // Past the window every decisive result is STALE, the NOT_APPLICABLE ones included: due again and now a violation.
                runner.now.addAndGet(8 * day)
                assertEquals(
                    listOf("STALE", "STALE", "STALE", "STALE", "UNKNOWN").sorted(),
                    client.page(rulesKey, key).rows().map { it.statusOf() }.sorted(),
                )
                val dueLater = client.getDue(reportKey, "?checkId=$check&limit=100").jsonObject().getValue("items").jsonArray
                    .associate { it.jsonObject.getValue("entity").jsonObject.text("identifier") to it.jsonObject.text("reason") }
                assertEquals(names.associateWith { "STALE" } + (names[3] to "UNKNOWN"), dueLater)
                assertEquals(
                    setOf(names[0], names[1], names[2], names[4]),
                    admin.shown("MATCH (s:`$bp`) WHERE '$key' IN s.#violations RETURN s"),
                )
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(rulesId)
                TestIntegrationClients.service.revoke(reportId)
            }
        }

    @Test
    fun `grace keeps a NOT_APPLICABLE, and only a decisive NOT_APPLICABLE answers a re-check request`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-na-grace", UserRole.ADMIN)
            val user = seededClient("cf-na-grace-user", UserRole.USER)
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
            val client = jsonClient()
            val bp = unique("bp-cf-na-grace")
            val names = List(2) { unique("ent-cf-nag$it") }
            val key = uniqueRuleKey()
            val check = unique("check")
            val by = TestUsers.seed(uniqueEmail("cf-na-grace-by"), "pw")
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val ids = names.map { admin.create(bp, it) }
                val rule = conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check, complyBy = "2027-03-31")
                TestConformance.service().pushRule(key, rule, by)
                runner.cycle(key)
                val now = runner.now.get()
                TestConformance.runnerResult(TestConformance.openRecordId(key, ids[0]), by, "FAIL", now - hour, check)
                TestConformance.runnerResult(TestConformance.openRecordId(key, ids[1]), by, "NOT_APPLICABLE", now - hour, check)
                assertEquals(
                    mapOf(names[0] to "ADOPTING", names[1] to "NOT_APPLICABLE"),
                    client.page(rulesKey, key).rows().associate { it.identifier() to it.statusOf() },
                )
                // STALE beats grace for it, like any result.
                runner.now.addAndGet(8 * day)
                assertEquals(
                    mapOf(names[0] to "STALE", names[1] to "STALE"),
                    client.page(rulesKey, key).rows().associate { it.identifier() to it.statusOf() },
                )

                // A re-check request is answered by a decisive NOT_APPLICABLE checked at or after it, and by nothing less.
                val requested = user.post("/api/v1/entities/${ids[1]}/conformance/$key/recheck")
                assertEquals(HttpStatusCode.OK, requested.status)
                val requestedAt = requested.jsonObject().getValue("recheckRequestedAt").jsonPrimitive.content.toLong()
                suspend fun pending() = user.get("/api/v1/entities/${ids[1]}/conformance").jsonObject().getValue("items").jsonArray
                    .single().jsonObject["recheckRequestedAt"]
                assertEquals(JsonPrimitive(requestedAt), pending())
                val error = resultRow(key, check, requestedAt, verdict = "ERROR", blueprint = bp, identifier = names[1])
                assertEquals("ACCEPTED", client.postResults(reportKey, resultsBody(unique("run"), error)).answers().single().statusOf())
                assertEquals(JsonPrimitive(requestedAt), pending(), "an ERROR never clears it")
                val na = resultRow(
                    key, check, requestedAt, verdict = "NOT_APPLICABLE", blueprint = bp, identifier = names[1], message = "no web module",
                )
                assertEquals("ACCEPTED", client.postResults(reportKey, resultsBody(unique("run"), na)).answers().single().statusOf())
                assertEquals(JsonNull, pending(), "a decisive NOT_APPLICABLE clears it")
                val row = client.page(rulesKey, key).rows().single { it.identifier() == names[1] }
                assertEquals("NOT_APPLICABLE", row.statusOf())
                assertEquals(JsonPrimitive("NOT_APPLICABLE"), row.getValue("latest").jsonObject["verdict"])

                // The runner result history serves the verdict.
                val history = user.get("/api/v1/entities/${ids[1]}/conformance/$key/results").jsonObject()
                assertTrue(
                    history.getValue("items").jsonArray.map { it.jsonObject }
                        .any { it.text("verdict") == "NOT_APPLICABLE" && it.text("message") == "no web module" },
                    history.toString(),
                )
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(rulesId)
                TestIntegrationClients.service.revoke(reportId)
            }
        }
}
