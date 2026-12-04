package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.conformance.ConformanceOverrides
import ch.nokillswit.conformance.ConformanceOverridesKey
import ch.nokillswit.conformance.ConformanceReconcilerKey
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * The MANUAL status over real data (2.40.0): attestation rows are written straight into `conformance_results` and the application's
 * clock is moved through `ConformanceOverrides` — the ONE clock the reconciler (`entered_at`) AND the reads (`today`) share — so the
 * summary, the rule's records and an entity's rows are checked at the due day, the day after, and after a re-attestation. The
 * `/api/v1` twins are compared byte for byte with the integration answers, and the row's key sets are the contract fixtures'.
 */
class ConformanceManualStatusTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private lateinit var app: Application
    private val now = AtomicLong(at("2026-12-01T12:00:00Z"))

    private fun at(instant: String): Long = Instant.parse(instant).toEpochMilli()

    private suspend fun ApplicationTestBuilder.enabledApp() {
        configureApp("integration.enabled" to "true", "conformance.enabled" to "true")
        application {
            app = this
            attributes.put(ConformanceOverridesKey, ConformanceOverrides(clock = now::get, firstCycleDelayMillis = 3_600_000L))
        }
        startApplication()
        TestRefTargets.ensure()
    }

    private fun blueprint(id: String) = BlueprintRequest(
        identifier = id,
        title = "T",
        schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "string"))),
        ownership = OwnershipDefinition(type = "Direct"),
    )

    private fun entity(bp: String, id: String) = EntityRequest(
        blueprint = bp,
        identifier = id,
        title = "Title $id",
        properties = buildJsonObject { put("tier", "x") },
    )

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpClient.integration(path: String, apiKey: String): HttpResponse =
        get("/integration/conformance/v1/rules/$path") { header(HttpHeaders.Authorization, "Bearer $apiKey") }

    private fun rowsByIdentifier(page: JsonObject): Map<String, JsonObject> = page.getValue("items").jsonArray.map { it.jsonObject }
        .associateBy { it.getValue("entity").jsonObject.getValue("identifier").jsonPrimitive.content }

    private fun JsonObject.str(member: String): String = getValue(member).jsonPrimitive.content

    @Test
    fun `a MANUAL rule goes UNKNOWN, then judged, then STALE after its due day, and the twins agree`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-man-admin", UserRole.ADMIN)
        val reader = seededClient("cf-man-reader", UserRole.USER)
        val owner = TestUsers.seed(uniqueEmail("cf-man-key"), "pw")
        val created = TestIntegrationClients.service.create("cf-man-${UUID.randomUUID()}", owner, IntegrationScope.RULES)
        val reporter = TestUsers.seed(uniqueEmail("cf-man-reporter"), "pw")
        val client = jsonClient()
        val bp = unique("bp-cf-man")
        val names = List(4) { unique("ent-cf-m$it") }
        val key = uniqueRuleKey()
        val query = "MATCH (s:`$bp`) RETURN s"
        val service = TestConformance.service()
        try {
            admin.postJson("/api/v1/blueprints", blueprint(bp))
            val ids = names.map { admin.postJson("/api/v1/entities", entity(bp, it)).body<EntityResponse>().id }
            val (alpha, bravo, charlie) = ids
            val delta = ids[3]
            service.pushRule(key, conformanceRule(key, query = query, manualCadence = 30), owner)
            app.attributes[ConformanceReconcilerKey].runCycle(setOf(key))

            // Nothing attested: UNKNOWN, due its cadence after the entity entered scope (the injected clock's day + 30).
            val fresh = rowsByIdentifier(client.integration("$key/records", created.apiKey).json())
            assertEquals(4, fresh.size)
            fresh.values.forEach {
                assertEquals("UNKNOWN", it.str("status"))
                assertEquals("MANUAL", it.str("mode"))
                assertEquals("2026-12-31", it.str("dueOn"))
                assertEquals(JsonNull, it["latest"])
                assertEquals(JsonNull, it["freshUntil"])
            }

            // Alpha: PASS now. Bravo: FAIL now, plus an OLDER PASS stored later (higher id): newest checked_at wins, not newest id.
            // Charlie: two results in the same millisecond, FAIL first then PASS: the greater id wins. Delta: a newer RUNNER row only.
            val t0 = now.get()
            val day = 86_400_000L
            TestConformance.result(TestConformance.openRecordId(key, alpha), reporter, "PASS", t0, reporterName = "Alex Reviewer")
            TestConformance.result(
                TestConformance.openRecordId(key, bravo), reporter, "FAIL", t0, evidenceUrl = "https://ci.example.com/runs/1",
                reporterName = "Blake Reviewer",
            )
            TestConformance.result(TestConformance.openRecordId(key, bravo), reporter, "PASS", t0 - day)
            TestConformance.result(TestConformance.openRecordId(key, charlie), reporter, "FAIL", t0)
            TestConformance.result(TestConformance.openRecordId(key, charlie), reporter, "PASS", t0, reporterName = "Casey Reviewer")
            TestConformance.result(TestConformance.openRecordId(key, delta), reporter, "PASS", t0 + day, source = "RUNNER")

            val page = client.integration("$key/records", created.apiKey).json()
            val rows = rowsByIdentifier(page)
            assertEquals(
                mapOf(names[0] to "COMPLIANT", names[1] to "NON_COMPLIANT", names[2] to "COMPLIANT", names[3] to "UNKNOWN"),
                rows.mapValues { it.value.str("status") },
            )
            val first = page.getValue("items").jsonArray.first().jsonObject
            assertEquals(names[1], first.getValue("entity").jsonObject.str("identifier"), "worst first")
            assertEquals(JsonNull, rows.getValue(names[3])["latest"], "a runner result is not an attestation")
            val bravoLatest = rows.getValue(names[1]).getValue("latest").jsonObject
            assertEquals(JsonPrimitive("FAIL"), bravoLatest["verdict"])
            assertEquals(JsonPrimitive("https://ci.example.com/runs/1"), bravoLatest["evidenceUrl"])
            assertEquals(JsonPrimitive("Blake Reviewer"), bravoLatest["reporter"])
            assertEquals(JsonPrimitive(t0), bravoLatest["checkedAt"])
            assertEquals(JsonNull, rows.getValue(names[0]).getValue("latest").jsonObject["evidenceUrl"])
            assertEquals(JsonPrimitive("Casey Reviewer"), rows.getValue(names[2]).getValue("latest").jsonObject["reporter"])
            // The next review counts from the attestation's day, not from the entry.
            assertEquals("2026-12-31", rows.getValue(names[0]).str("dueOn"))

            // The summary and the /api/v1 twins.
            val summary = client.integration("$key/summary", created.apiKey).json().getValue("byStatus").jsonObject
            assertEquals(2, summary.getValue("COMPLIANT").jsonPrimitive.int)
            assertEquals(1, summary.getValue("NON_COMPLIANT").jsonPrimitive.int)
            assertEquals(1, summary.getValue("UNKNOWN").jsonPrimitive.int)
            assertEquals(
                client.integration("$key/records", created.apiKey).bodyAsText(),
                // The people's rows add Toadie's own `discounted` marker (2.45.0), an explicit null while no discounted key reported.
                reader.get("/api/v1/conformance/rules/$key/records").bodyAsText().replace(",\"discounted\":null", ""),
                "the people twin answers exactly what the integration read answers, less `discounted`",
            )
            assertEquals(
                client.integration("$key/summary", created.apiKey).bodyAsText(),
                reader.get("/api/v1/conformance/rules/$key/summary").bodyAsText(),
            )

            // The entity read: the same standing, with latest and dueOn.
            val own = reader.get("/api/v1/entities/$bravo/conformance").json().getValue("items").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("NON_COMPLIANT"), own["status"])
            assertEquals(JsonPrimitive("MANUAL"), own["mode"])
            assertEquals(JsonPrimitive("2026-12-31"), own["dueOn"])
            assertEquals(bravoLatest, own["latest"])
            val bare = reader.get("/api/v1/entities/$delta/conformance").json().getValue("items").jsonArray.single().jsonObject
            assertEquals(JsonNull, bare["latest"])
            assertEquals(JsonPrimitive("UNKNOWN"), bare["status"])

            // The due day is still on time; at 00:00 UTC the next day every row is STALE.
            now.set(at("2026-12-31T23:59:59Z"))
            val onTime = client.integration("$key/summary", created.apiKey).json().getValue("byStatus").jsonObject
            assertEquals(2, onTime.getValue("COMPLIANT").jsonPrimitive.int)
            now.set(at("2027-01-01T00:00:00Z"))
            val stale = client.integration("$key/summary", created.apiKey).json().getValue("byStatus").jsonObject
            assertEquals(4, stale.getValue("STALE").jsonPrimitive.int)
            assertEquals(0, stale.getValue("COMPLIANT").jsonPrimitive.int)
            assertEquals(JsonPrimitive("STALE"), reader.get("/api/v1/entities/$alpha/conformance").json()
                .getValue("items").jsonArray.single().jsonObject["status"])

            // A new attestation restarts the clock from its own day.
            TestConformance.result(TestConformance.openRecordId(key, alpha), reporter, "PASS", now.get(), reporterName = "Alex Reviewer")
            val renewed = rowsByIdentifier(client.integration("$key/records", created.apiKey).json()).getValue(names[0])
            assertEquals("COMPLIANT", renewed.str("status"))
            assertEquals("2027-01-31", renewed.str("dueOn"))

            // The rule amended to AUTOMATED: no due date, no attestation read, the cadence column cleared.
            service.pushRule(key, conformanceRule(key, 2, query = query), owner)
            val automated = rowsByIdentifier(client.integration("$key/records", created.apiKey).json())
            automated.values.forEach {
                assertEquals("AUTOMATED", it.str("mode"))
                assertEquals(JsonNull, it["dueOn"])
                assertEquals(JsonNull, it["latest"])
                assertNotEquals("COMPLIANT", it.str("status"))
            }
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(created.id)
        }
    }

    @Test
    fun `a real MANUAL records page has exactly the fixture's row, latest and envelope key sets`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-man-fx", UserRole.ADMIN)
        val owner = TestUsers.seed(uniqueEmail("cf-man-fxkey"), "pw")
        val created = TestIntegrationClients.service.create("cf-man-fx-${UUID.randomUUID()}", owner, IntegrationScope.RULES)
        val reporter = TestUsers.seed(uniqueEmail("cf-man-fxrep"), "pw")
        val client = jsonClient()
        val bp = unique("bp-cf-manfx")
        val name = unique("ent-cf-fx")
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", blueprint(bp))
            val id = admin.postJson("/api/v1/entities", entity(bp, name)).body<EntityResponse>().id
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", manualCadence = 90), owner)
            app.attributes[ConformanceReconcilerKey].runCycle(setOf(key))
            TestConformance.result(TestConformance.openRecordId(key, id), reporter, "PASS", now.get())

            val fixture = conformanceFixture("records-page-manual")
            val fixtureRow = fixture.getValue("items").jsonArray.single().jsonObject
            val page = client.integration("$key/records", created.apiKey).also { assertEquals(HttpStatusCode.OK, it.status) }.json()
            assertEquals(fixture.keys, page.keys)
            val row = page.getValue("items").jsonArray.single().jsonObject
            assertEquals(fixtureRow.keys, row.keys)
            assertEquals(fixtureRow.getValue("entity").jsonObject.keys, row.getValue("entity").jsonObject.keys)
            assertEquals(fixtureRow.getValue("latest").jsonObject.keys, row.getValue("latest").jsonObject.keys)
            assertEquals(fixtureRow.getValue("mode"), row["mode"])
            assertEquals(JsonNull, row["freshUntil"])
            assertEquals("2027-03-01", row.str("dueOn"), "90 days after the attestation's UTC day, 2026-12-01")
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(created.id)
        }
    }

    @Test
    fun `a stored verdict this build does not know is ignored and an older valid result still decides`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-man-bad", UserRole.ADMIN)
        val reader = seededClient("cf-man-bad-rd", UserRole.USER)
        val owner = TestUsers.seed(uniqueEmail("cf-man-badkey"), "pw")
        val created = TestIntegrationClients.service.create("cf-man-bad-${UUID.randomUUID()}", owner, IntegrationScope.RULES)
        val reporter = TestUsers.seed(uniqueEmail("cf-man-badrep"), "pw")
        val client = jsonClient()
        val bp = unique("bp-cf-manbad")
        val name = unique("ent-cf-bad")
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", blueprint(bp))
            val id = admin.postJson("/api/v1/entities", entity(bp, name)).body<EntityResponse>().id
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", manualCadence = 90), owner)
            app.attributes[ConformanceReconcilerKey].runCycle(setOf(key))
            val recordId = TestConformance.openRecordId(key, id)
            val t0 = now.get()
            TestConformance.result(recordId, reporter, "PASS", t0, reporterName = "Alex Reviewer")
            // Newer by time and by id, but the verdict is not one this build knows (a row written by another version).
            TestConformance.result(recordId, reporter, "GARBAGE", t0 + 1_000)

            val row = client.integration("$key/records", created.apiKey).json().getValue("items").jsonArray.single().jsonObject
            assertEquals("COMPLIANT", row.str("status"))
            assertEquals(JsonPrimitive("PASS"), row.getValue("latest").jsonObject["verdict"])
            assertEquals(JsonPrimitive("Alex Reviewer"), row.getValue("latest").jsonObject["reporter"])
            val summary = client.integration("$key/summary", created.apiKey).json().getValue("byStatus").jsonObject
            assertEquals(1, summary.getValue("COMPLIANT").jsonPrimitive.int)
            val own = reader.get("/api/v1/entities/$id/conformance").json().getValue("items").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("COMPLIANT"), own["status"])
            assertEquals(JsonPrimitive("PASS"), own.getValue("latest").jsonObject["verdict"])
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(created.id)
        }
    }
}
