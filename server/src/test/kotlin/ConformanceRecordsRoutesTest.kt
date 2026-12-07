package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.conformance.ConformanceOverrides
import ch.nokillswit.conformance.ConformanceOverridesKey
import ch.nokillswit.conformance.ConformanceReconcilerKey
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * `GET /integration/conformance/v1/rules/{key}/summary` (6.6) and `/records` (6.7) over HTTP with a `rules` key: the answers carry
 * the contract fixtures' key sets (the widened OpenAPI validator checks every response too), derive ADOPTING/UNKNOWN from `complyBy`,
 * bucket by PRIMARY team, page, filter and refuse what they must. The application's own reconciler is driven by hand: its loop is held
 * in its first-cycle delay for the whole test, so the only cycles are the ones the test calls.
 */
class ConformanceRecordsRoutesTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private lateinit var app: Application

    private suspend fun ApplicationTestBuilder.enabledApp(firstCycleDelayMillis: Long = 3_600_000L) {
        configureApp("integration.enabled" to "true", "conformance.enabled" to "true")
        application {
            app = this
            attributes.put(ConformanceOverridesKey, ConformanceOverrides(firstCycleDelayMillis = firstCycleDelayMillis))
        }
        startApplication()
        TestRefTargets.ensure()
    }

    private suspend fun mintKey(scope: IntegrationScope): Pair<UInt, String> {
        val (id, apiKey) = mintScopedKey(scope, "cf-rec-${scope.name.lowercase()}-${UUID.randomUUID()}")
        return id to apiKey
    }

    private suspend fun HttpClient.putRule(
        key: String,
        apiKey: String,
        query: String,
        revision: Long,
        complyBy: String? = null,
        status: String = "ACTIVE",
    ) =
        put("/integration/conformance/v1/rules/$key") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $apiKey")
            setBody(
                Json.encodeToString(
                    ch.nokillswit.conformance.ConformanceRulePush.serializer(),
                    conformanceRule(key, revision, query, status, complyBy = complyBy),
                ),
            )
        }

    private suspend fun HttpClient.read(path: String, apiKey: String?): HttpResponse = get("/integration/conformance/v1/rules/$path") {
        apiKey?.let { header(HttpHeaders.Authorization, "Bearer $it") }
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun cycle(key: String) = app.attributes[ConformanceReconcilerKey].runCycle(setOf(key))

    private fun blueprint(id: String) = BlueprintRequest(
        identifier = id,
        title = "T",
        schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "string"))),
        ownership = OwnershipDefinition(type = "Direct"),
    )

    private fun entity(bp: String, id: String, tier: String?, team: Any? = null) = EntityRequest(
        blueprint = bp,
        identifier = id,
        title = "Title $id",
        team = when (team) {
            null -> null
            is String -> JsonPrimitive(team)
            else -> JsonArray((team as List<*>).map { JsonPrimitive(it as String) })
        },
        properties = buildJsonObject { if (tier != null) put("tier", tier) },
    )

    @Test
    fun `the records team filter folds like PostgreSQL, so a medial and a final sigma stay two teams`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-rec-sigma", UserRole.ADMIN)
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val client = jsonClient()
        val bp = unique("bp-cf-sig")
        val stem = unique("team-cf-sig")
        val medial = "$stem-οσ"
        val final = "$stem-ος"
        val names = List(2) { unique("ent-cf-sig$it") }
        val key = uniqueRuleKey()
        try {
            // Kotlin's ignore-case equality folds σ and ς together; PostgreSQL's lower() (the V28 index) keeps them apart.
            assertTrue(medial.equals(final, ignoreCase = true), "the Kotlin fold this test guards against")
            assertNotEquals(TestConformance.dbLower(medial), TestConformance.dbLower(final), "the database keeps the two apart")
            admin.postJson("/api/v1/blueprints", blueprint(bp))
            admin.postJson("/api/v1/entities", EntityRequest(SYSTEM_TEAM_BLUEPRINT, medial, medial))
            admin.postJson("/api/v1/entities", EntityRequest(SYSTEM_TEAM_BLUEPRINT, final, final))
            admin.postJson("/api/v1/entities", entity(bp, names[0], "x", team = medial))
            admin.postJson("/api/v1/entities", entity(bp, names[1], "x", team = final))
            assertEquals(HttpStatusCode.OK, client.putRule(key, apiKey, "MATCH (s:`$bp`) RETURN s", 1, complyBy = "2999-12-31").status)
            cycle(key)
            suspend fun identifiers(team: String) = client.read("$key/records?team=${team.encodeURLParameter()}", apiKey).json()
                .getValue("items").jsonArray
                .map { it.jsonObject.getValue("entity").jsonObject.getValue("identifier").jsonPrimitive.content }
            assertEquals(listOf(names[1]), identifiers(final))
            assertEquals(listOf(names[0]), identifiers(medial))
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray(), medial, final)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `the summary and the records answer in the fixtures' shape over reconciled data`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-rec-data", UserRole.ADMIN)
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val client = jsonClient()
        val bp = unique("bp-cf-rec")
        val teamA = unique("team-cf-ra")
        val teamB = unique("team-cf-rb")
        val names = List(5) { unique("ent-cf-r$it") }
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", blueprint(bp))
            admin.postJson("/api/v1/entities", EntityRequest(SYSTEM_TEAM_BLUEPRINT, teamA, teamA))
            admin.postJson("/api/v1/entities", EntityRequest(SYSTEM_TEAM_BLUEPRINT, teamB, teamB))
            // Primary teams: A, A (owned by [A, B]: its primary is A), B, and two unowned. The last has no tier: undetermined.
            admin.postJson("/api/v1/entities", entity(bp, names[0], "x", team = teamA))
            admin.postJson("/api/v1/entities", entity(bp, names[1], "x", team = listOf(teamA, teamB)))
            admin.postJson("/api/v1/entities", entity(bp, names[2], "x", team = teamB))
            admin.postJson("/api/v1/entities", entity(bp, names[3], "x"))
            admin.postJson("/api/v1/entities", entity(bp, names[4], null))
            val query = "MATCH (s:`$bp`) WHERE s.tier = 'x' RETURN s"
            assertEquals(HttpStatusCode.OK, client.putRule(key, apiKey, query, 1, complyBy = "2999-12-31").status)

            // Before any cycle: nothing reconciled, no records.
            val before = client.read("$key/summary", apiKey)
            assertEquals(HttpStatusCode.OK, before.status)
            val empty = before.json()
            assertEquals(JsonNull, empty["lastReconciledAt"])
            assertEquals(0, empty.getValue("total").jsonPrimitive.int)

            cycle(key)
            val summary = client.read("$key/summary", apiKey).json()
            assertEquals(conformanceFixture("summary").keys, summary.keys)
            assertEquals(JsonPrimitive(key), summary["key"])
            assertEquals(JsonNull, summary["scopeHealth"])
            assertTrue(summary.getValue("lastReconciledAt").jsonPrimitive.content.toLong() > 0)
            assertEquals(4, summary.getValue("total").jsonPrimitive.int)
            assertEquals(1, summary.getValue("undetermined").jsonPrimitive.int)
            val byStatus = summary.getValue("byStatus").jsonObject
            val expectedOrder = conformanceFixture("summary").getValue("byStatus").jsonObject.keys.toList()
            assertEquals(expectedOrder, byStatus.keys.toList(), "all seven, in the contract's order")
            assertEquals(4, byStatus.getValue("ADOPTING").jsonPrimitive.int, "complyBy is in the future")
            assertEquals(0, byStatus.getValue("UNKNOWN").jsonPrimitive.int)
            val byTeam = summary.getValue("byTeam").jsonArray.map { it.jsonObject }
            byTeam.forEach { assertEquals(conformanceFixture("summary").getValue("byTeam").jsonArray.first().jsonObject.keys, it.keys) }
            assertEquals(
                listOf<Pair<String?, Int>>(teamA to 2, teamB to 1, null to 1),
                byTeam.map { it["team"]?.jsonPrimitive?.contentOrNull() to it.getValue("total").jsonPrimitive.int },
                "the biggest team first, the unowned bucket last on a tie",
            )
            assertEquals(setOf("ADOPTING"), byTeam.first().getValue("byStatus").jsonObject.keys, "zero counts are omitted per team")

            val page = client.read("$key/records", apiKey).json()
            assertEquals(conformanceFixture("records-page").keys, page.keys)
            assertEquals(4, page.getValue("total").jsonPrimitive.int)
            assertEquals(1, page.getValue("page").jsonPrimitive.int)
            assertEquals(20, page.getValue("pageSize").jsonPrimitive.int)
            val rows = page.getValue("items").jsonArray.map { it.jsonObject }
            val fixtureRow = conformanceFixture("records-page").getValue("items").jsonArray.first().jsonObject
            rows.forEach {
                assertEquals(fixtureRow.keys, it.keys)
                assertEquals(fixtureRow.getValue("entity").jsonObject.keys, it.getValue("entity").jsonObject.keys)
                assertEquals(JsonPrimitive("ADOPTING"), it["status"])
                assertEquals(JsonPrimitive("AUTOMATED"), it["mode"])
                listOf("latest", "freshUntil", "dueOn", "waiver").forEach { member -> assertEquals(JsonNull, it[member], member) }
            }
            assertEquals(names.take(4).sorted(), rows.map { it.getValue("entity").jsonObject.getValue("identifier").jsonPrimitive.content })
            val primary = rows.associate {
                val entity = it.getValue("entity").jsonObject
                entity.getValue("identifier").jsonPrimitive.content to entity["team"]?.jsonPrimitive?.contentOrNull()
            }
            assertEquals(teamA, primary[names[1]], "a multi-team entity shows its first team")

            // Filters: the primary team only (B owns names[2], and names[1] has B only second), a status, both.
            fun identifiers(response: JsonObject) = response.getValue("items").jsonArray
                .map { it.jsonObject.getValue("entity").jsonObject.getValue("identifier").jsonPrimitive.content }
            assertEquals(listOf(names[2]), identifiers(client.read("$key/records?team=$teamB", apiKey).json()))
            val upper = client.read("$key/records?team=${teamA.uppercase()}", apiKey).json()
            assertEquals(listOf(names[0], names[1]).sorted(), identifiers(upper))
            assertEquals(4, client.read("$key/records?status=ADOPTING", apiKey).json().getValue("total").jsonPrimitive.int)
            assertEquals(0, client.read("$key/records?status=NON_COMPLIANT", apiKey).json().getValue("total").jsonPrimitive.int)
            assertEquals(0, client.read("$key/records?status=ADOPTING&team=nobody-here", apiKey).json().getValue("total").jsonPrimitive.int)

            // Paging: the envelope, the count after filters, a page past the end.
            val second = client.read("$key/records?pageSize=3&page=2", apiKey).json()
            assertEquals(1, second.getValue("items").jsonArray.size)
            assertEquals(4, second.getValue("total").jsonPrimitive.int)
            assertEquals(3, second.getValue("pageSize").jsonPrimitive.int)
            assertEquals(0, client.read("$key/records?page=9", apiKey).json().getValue("items").jsonArray.size)

            // The grace period over: UNKNOWN, with no cycle in between (status is derived at read time).
            assertEquals(HttpStatusCode.OK, client.putRule(key, apiKey, query, 2, complyBy = "2000-01-01").status)
            assertTrue(
                client.read(key, apiKey).json().getValue("lastReconciledAt") != JsonNull,
                "a push that leaves the query alone keeps the reconciliation",
            )
            cycle(key)
            val unknown = client.read("$key/summary", apiKey).json().getValue("byStatus").jsonObject
            assertEquals(4, unknown.getValue("UNKNOWN").jsonPrimitive.int)
            assertEquals(0, unknown.getValue("ADOPTING").jsonPrimitive.int)
            assertEquals(4, client.read("$key/records?status=UNKNOWN", apiKey).json().getValue("total").jsonPrimitive.int)

            // A rule that stops being ACTIVE has no current records, in either view.
            assertEquals(HttpStatusCode.OK, client.putRule(key, apiKey, query, 3, status = "EXPIRED").status)
            val closed = client.read("$key/summary", apiKey).json()
            assertEquals(0, closed.getValue("total").jsonPrimitive.int)
            assertTrue(closed.getValue("byStatus").jsonObject.values.all { it.jsonPrimitive.int == 0 })
            assertTrue(closed.getValue("byTeam").jsonArray.isEmpty())
            assertEquals(0, client.read("$key/records", apiKey).json().getValue("total").jsonPrimitive.int)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray(), teamA, teamB)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `a bad request is a 400, an unknown rule a 404, and 403 precedes both`() = testApplication {
        enabledApp()
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val client = jsonClient()
        val key = uniqueRuleKey()
        val keys = IntegrationScope.entries.filter { it != IntegrationScope.RULES }.associateWith { mintKey(it) }
        try {
            assertEquals(HttpStatusCode.OK, client.putRule(key, apiKey, "MATCH (s) RETURN s", 1).status)
            listOf("status=CLOSED", "status=nope", "pageSize=101", "pageSize=0", "page=0", "sort=identifier", "team=a&team=b").forEach {
                val response = client.read("$key/records?$it", apiKey)
                assertEquals(HttpStatusCode.BadRequest, response.status, it)
                assertNotNull(response.body<ProblemDetail>().detail, it)
            }
            assertEquals(HttpStatusCode.NotFound, client.read("${uniqueRuleKey()}/summary", apiKey).status)
            assertEquals(HttpStatusCode.NotFound, client.read("${uniqueRuleKey()}/records", apiKey).status)
            assertEquals(HttpStatusCode.BadRequest, client.read("nope/summary", apiKey).status)
            assertEquals(HttpStatusCode.BadRequest, client.read("nope/records", apiKey).status)

            keys.forEach { (scope, minted) ->
                assertEquals(HttpStatusCode.Forbidden, client.read("$key/summary", minted.second).status, "$scope summary")
                val denied = client.read("$key/records?status=nope", minted.second)
                assertEquals(HttpStatusCode.Forbidden, denied.status, "$scope records, 403 before 400")
            }
            assertEquals(HttpStatusCode.Unauthorized, client.read("$key/summary", null).status)
            assertEquals(HttpStatusCode.Unauthorized, client.read("$key/records", null).status)
        } finally {
            TestConformance.purge(key)
            TestIntegrationClients.service.revoke(clientId)
            keys.values.forEach { TestIntegrationClients.service.revoke(it.first) }
        }
    }

    @Test
    fun `an applied push requests a reconcile of that rule and a stale resend requests nothing`() = testApplication {
        // The loop stays parked in its first-cycle delay, so what a push requested is still pending and observable.
        enabledApp()
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val client = jsonClient()
        val key = uniqueRuleKey()
        val query = "MATCH (s) RETURN s"
        try {
            val reconciler = app.attributes[ConformanceReconcilerKey]
            reconciler.takePending()
            assertEquals(HttpStatusCode.OK, client.putRule(key, apiKey, query, 1).status)
            assertEquals(setOf(key), reconciler.takePending(), "an applied push requests its own rule")

            val resent = client.putRule(key, apiKey, query, 1)
            assertEquals(false, resent.json()["applied"]?.jsonPrimitive?.boolean, resent.bodyAsText())
            assertEquals(emptySet(), reconciler.takePending(), "a push that changed nothing wakes nothing")

            assertEquals(HttpStatusCode.OK, client.putRule(key, apiKey, query, 2, status = "EXPIRED").status)
            assertEquals(setOf(key), reconciler.takePending(), "an applied push of any kind requests, a status change included")
        } finally {
            TestConformance.purge(key)
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `an entity soft-deleted since the last cycle is excluded from both reads`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-rec-del", UserRole.ADMIN)
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val client = jsonClient()
        val bp = unique("bp-cf-del")
        val names = List(2) { unique("ent-cf-d$it") }
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", blueprint(bp))
            names.forEach { admin.postJson("/api/v1/entities", entity(bp, it, "x")) }
            assertEquals(HttpStatusCode.OK, client.putRule(key, apiKey, "MATCH (s:`$bp`) RETURN s", 1).status)
            cycle(key)
            assertEquals(2, client.read("$key/summary", apiKey).json().getValue("total").jsonPrimitive.int)

            // Deleted with no cycle in between: the record is still open, but the reads must not show its entity.
            TestEntities.remove(names[0])
            assertEquals(2, TestConformance.openRecordCount(key), "both records are still open before the next cycle")
            val summary = client.read("$key/summary", apiKey).json()
            assertEquals(1, summary.getValue("total").jsonPrimitive.int)
            assertEquals(1, summary.getValue("byStatus").jsonObject.getValue("UNKNOWN").jsonPrimitive.int)
            val page = client.read("$key/records", apiKey).json()
            assertEquals(1, page.getValue("total").jsonPrimitive.int)
            val shown = page.getValue("items").jsonArray.single().jsonObject.getValue("entity").jsonObject
            assertEquals(JsonPrimitive(names[1]), shown["identifier"])
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `the routes do not exist while conformance is disabled`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        TestRefTargets.ensure()
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        try {
            val key = uniqueRuleKey()
            assertEquals(HttpStatusCode.NotFound, jsonClient().read("$key/summary", apiKey).status)
            assertEquals(HttpStatusCode.NotFound, jsonClient().read("$key/records", apiKey).status)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    private fun JsonPrimitive.contentOrNull(): String? = if (this is JsonNull) null else content
}
