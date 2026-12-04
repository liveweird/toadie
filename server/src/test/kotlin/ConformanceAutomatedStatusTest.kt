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

/**
 * The AUTOMATED status over real data (2.41.0): runner results are written straight into `conformance_results` and the application's clock
 * is moved through `ConformanceOverrides` (the ONE clock the reconciler and the reads share), so the summary, the rule's records and an
 * entity's rows are checked fresh, exactly at `freshUntil`, one millisecond after it, after a new result, after the check id is amended,
 * and across MANUAL -> AUTOMATED -> MANUAL. The `/api/v1` twins are compared byte for byte with the integration answers, and the row key
 * sets are the contract fixtures'.
 */
class ConformanceAutomatedStatusTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private lateinit var app: Application
    private val now = AtomicLong(at("2026-12-01T12:00:00Z"))
    private val day = 86_400_000L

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

    private fun entity(bp: String, id: String) =
        EntityRequest(blueprint = bp, identifier = id, title = "Title $id", properties = buildJsonObject { put("tier", "x") })

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpClient.integration(path: String, apiKey: String): HttpResponse =
        get("/integration/conformance/v1/rules/$path") { header(HttpHeaders.Authorization, "Bearer $apiKey") }

    private fun rowsByIdentifier(page: JsonObject): Map<String, JsonObject> = page.getValue("items").jsonArray.map { it.jsonObject }
        .associateBy { it.getValue("entity").jsonObject.getValue("identifier").jsonPrimitive.content }

    private fun JsonObject.str(member: String): String = getValue(member).jsonPrimitive.content

    private fun statuses(page: JsonObject): Map<String, String> = rowsByIdentifier(page).mapValues { it.value.str("status") }

    @Test
    fun `an AUTOMATED rule goes UNKNOWN, then judged and fresh, then STALE one millisecond after freshUntil, and the twins agree`() =
        testApplication {
            enabledApp()
            val admin = seededClient("cf-auto-admin", UserRole.ADMIN)
            val reader = seededClient("cf-auto-reader", UserRole.USER)
            val owner = TestUsers.seed(uniqueEmail("cf-auto-key"), "pw")
            val created = TestIntegrationClients.service.create("cf-auto-${UUID.randomUUID()}", owner, IntegrationScope.RULES)
            val reporter = TestUsers.seed(uniqueEmail("cf-auto-reporter"), "pw")
            val client = jsonClient()
            val bp = unique("bp-cf-auto")
            val names = List(5) { unique("ent-cf-a$it") }
            val key = uniqueRuleKey()
            val check = unique("check")
            val query = "MATCH (s:`$bp`) RETURN s"
            val service = TestConformance.service()
            try {
                admin.postJson("/api/v1/blueprints", blueprint(bp))
                val ids = names.map { admin.postJson("/api/v1/entities", entity(bp, it)).body<EntityResponse>().id }
                val alpha = ids[0]
                val bravo = ids[1]
                val charlie = ids[2]
                val delta = ids[3]
                val echo = ids[4]
                service.pushRule(key, conformanceRule(key, query = query, checkId = check, freshnessDays = 7), owner)
                app.attributes[ConformanceReconcilerKey].runCycle(setOf(key))

                // Nothing reported: UNKNOWN, no dates, mode AUTOMATED.
                val fresh = rowsByIdentifier(client.integration("$key/records", created.apiKey).json())
                assertEquals(5, fresh.size)
                fresh.values.forEach {
                    assertEquals("UNKNOWN", it.str("status"))
                    assertEquals("AUTOMATED", it.str("mode"))
                    assertEquals(JsonNull, it["latest"])
                    assertEquals(JsonNull, it["freshUntil"])
                    assertEquals(JsonNull, it["dueOn"])
                }

                // alpha: PASS now. bravo: FAIL now. charlie: ERROR only. delta: a PASS under ANOTHER check id and an attestation, which
                // nothing here reads. echo: a runner row with no runner members (not a result of any check).
                val t0 = now.get()
                val alphaPass = TestConformance.runnerResult(
                    TestConformance.openRecordId(key, alpha), reporter, "PASS", t0, check, message = "all green",
                )
                TestConformance.runnerResult(
                    TestConformance.openRecordId(key, bravo), reporter, "FAIL", t0, check, message = "3 violations",
                )
                TestConformance.runnerResult(TestConformance.openRecordId(key, charlie), reporter, "ERROR", t0, check, message = "boom")
                TestConformance.runnerResult(TestConformance.openRecordId(key, delta), reporter, "PASS", t0, "another-$check")
                TestConformance.result(TestConformance.openRecordId(key, delta), reporter, "PASS", t0)
                TestConformance.result(TestConformance.openRecordId(key, echo), reporter, "PASS", t0, source = "RUNNER")

                val freshUntil = t0 + 7 * day
                val page = client.integration("$key/records", created.apiKey).json()
                assertEquals(
                    mapOf(
                        names[0] to "COMPLIANT", names[1] to "NON_COMPLIANT", names[2] to "UNKNOWN", names[3] to "UNKNOWN",
                        names[4] to "UNKNOWN",
                    ),
                    statuses(page),
                )
                val rows = rowsByIdentifier(page)
                assertEquals(names[1], page.getValue("items").jsonArray.first().jsonObject.getValue("entity").jsonObject.str("identifier"))
                assertEquals(JsonPrimitive(freshUntil), rows.getValue(names[0])["freshUntil"])
                assertEquals(JsonPrimitive(freshUntil), rows.getValue(names[1])["freshUntil"])
                assertEquals(JsonNull, rows.getValue(names[2])["freshUntil"], "an ERROR is not a verdict: no freshness")
                assertEquals(JsonNull, rows.getValue(names[3])["freshUntil"])
                rows.values.forEach { assertEquals(JsonNull, it["dueOn"]) }
                val alphaLatest = rows.getValue(names[0]).getValue("latest").jsonObject
                assertEquals(JsonPrimitive("PASS"), alphaLatest["verdict"])
                assertEquals(JsonPrimitive("ci-archunit"), alphaLatest["reporter"])
                assertEquals(JsonPrimitive(t0), alphaLatest["checkedAt"])
                assertEquals(JsonPrimitive("ERROR"), rows.getValue(names[2]).getValue("latest").jsonObject["verdict"])
                assertEquals(JsonNull, rows.getValue(names[3])["latest"], "another check's result and an attestation are not this rule's")

                // The summary and the /api/v1 twins.
                val summary = client.integration("$key/summary", created.apiKey).json().getValue("byStatus").jsonObject
                assertEquals(1, summary.getValue("COMPLIANT").jsonPrimitive.int)
                assertEquals(1, summary.getValue("NON_COMPLIANT").jsonPrimitive.int)
                assertEquals(3, summary.getValue("UNKNOWN").jsonPrimitive.int)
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

                // The entity read: the same standing, with freshUntil, the runner's message and no re-check pending.
                val own = reader.get("/api/v1/entities/$alpha/conformance").json().getValue("items").jsonArray.single().jsonObject
                assertEquals(JsonPrimitive("COMPLIANT"), own["status"])
                assertEquals(JsonPrimitive("AUTOMATED"), own["mode"])
                assertEquals(JsonPrimitive(freshUntil), own["freshUntil"])
                assertEquals(JsonPrimitive("all green"), own["message"])
                assertEquals(JsonNull, own["recheckRequestedAt"])
                assertEquals(JsonNull, own["dueOn"])
                assertEquals(alphaLatest, own["latest"])
                val errored = reader.get("/api/v1/entities/$charlie/conformance").json().getValue("items").jsonArray.single().jsonObject
                assertEquals(JsonPrimitive("UNKNOWN"), errored["status"])
                assertEquals(JsonPrimitive("boom"), errored["message"])
                assertEquals(JsonNull, errored["freshUntil"])
                val bare = reader.get("/api/v1/entities/$delta/conformance").json().getValue("items").jsonArray.single().jsonObject
                assertEquals(JsonNull, bare["latest"])
                assertEquals(JsonNull, bare["message"])

                // A pending re-check shows on the row, for an AUTOMATED rule only.
                TestConformance.setRecheck(TestConformance.openRecordId(key, alpha), t0 + 1)
                val pending = reader.get("/api/v1/entities/$alpha/conformance").json().getValue("items").jsonArray.single().jsonObject
                assertEquals(JsonPrimitive(t0 + 1), pending["recheckRequestedAt"])

                // freshUntil is an instant: still fresh exactly at it, STALE one millisecond later, ERROR-only rows unaffected.
                now.set(freshUntil)
                assertEquals(
                    mapOf(names[0] to "COMPLIANT", names[1] to "NON_COMPLIANT", names[2] to "UNKNOWN"),
                    statuses(client.integration("$key/records", created.apiKey).json()).filterKeys { it in names.take(3) },
                )
                now.set(freshUntil + 1)
                assertEquals(
                    mapOf(names[0] to "STALE", names[1] to "STALE", names[2] to "UNKNOWN"),
                    statuses(client.integration("$key/records", created.apiKey).json()).filterKeys { it in names.take(3) },
                )
                assertEquals(
                    JsonPrimitive("STALE"),
                    reader.get("/api/v1/entities/$alpha/conformance").json().getValue("items").jsonArray.single().jsonObject["status"],
                )
                assertEquals(
                    client.integration("$key/records", created.apiKey).bodyAsText(),
                    reader.get("/api/v1/conformance/rules/$key/records").bodyAsText().replace(",\"discounted\":null", ""),
                )

                // A new result restarts the window from its own checkedAt, and the newest of two in one millisecond is the greater id.
                TestConformance.runnerResult(TestConformance.openRecordId(key, alpha), reporter, "FAIL", now.get(), check)
                TestConformance.runnerResult(TestConformance.openRecordId(key, alpha), reporter, "PASS", now.get(), check)
                val renewed = rowsByIdentifier(client.integration("$key/records", created.apiKey).json()).getValue(names[0])
                assertEquals("COMPLIANT", renewed.str("status"))
                assertEquals(JsonPrimitive(now.get() + 7 * day), renewed["freshUntil"])

                // The check id amended: every record starts again, and the old results are kept (not deleted).
                val before = TestConformance.resultRows(key).size
                service.pushRule(key, conformanceRule(key, 2, query = query, checkId = "amended-$check", freshnessDays = 7), owner)
                val amended = rowsByIdentifier(client.integration("$key/records", created.apiKey).json())
                amended.values.forEach {
                    assertEquals("UNKNOWN", it.str("status"))
                    assertEquals(JsonNull, it["latest"])
                    assertEquals(JsonNull, it["freshUntil"])
                }
                assertEquals(before, TestConformance.resultRows(key).size)
                assertEquals("amended-$check" to 7, TestConformance.automatedColumns(key))
                assertEquals(alphaPass, TestConformance.resultRows(key).first { it.checkId == check }.id)

                // ... and amended back, the earlier results decide again.
                service.pushRule(key, conformanceRule(key, 3, query = query, checkId = check, freshnessDays = 7), owner)
                val restored = rowsByIdentifier(client.integration("$key/records", created.apiKey).json()).getValue(names[0])
                assertEquals("COMPLIANT", restored.str("status"))
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(created.id)
            }
        }

    @Test
    fun `the freshness window is the rule's current one, and a MANUAL to AUTOMATED to MANUAL rule keeps both kinds of results`() =
        testApplication {
            enabledApp()
            val admin = seededClient("cf-auto-flip", UserRole.ADMIN)
            val reader = seededClient("cf-auto-flip-rd", UserRole.USER)
            val owner = TestUsers.seed(uniqueEmail("cf-auto-flipkey"), "pw")
            val created = TestIntegrationClients.service.create("cf-auto-flip-${UUID.randomUUID()}", owner, IntegrationScope.RULES)
            val reporter = TestUsers.seed(uniqueEmail("cf-auto-fliprep"), "pw")
            val client = jsonClient()
            val bp = unique("bp-cf-flip")
            val name = unique("ent-cf-flip")
            val key = uniqueRuleKey()
            val check = unique("check")
            val query = "MATCH (s:`$bp`) RETURN s"
            val service = TestConformance.service()
            try {
                admin.postJson("/api/v1/blueprints", blueprint(bp))
                val id = admin.postJson("/api/v1/entities", entity(bp, name)).body<EntityResponse>().id
                service.pushRule(key, conformanceRule(key, query = query, checkId = check, freshnessDays = 7), owner)
                app.attributes[ConformanceReconcilerKey].runCycle(setOf(key))
                val record = TestConformance.openRecordId(key, id)
                val t0 = now.get()
                TestConformance.runnerResult(record, reporter, "PASS", t0, check)

                suspend fun row(): JsonObject = rowsByIdentifier(client.integration("$key/records", created.apiKey).json()).getValue(name)
                assertEquals("COMPLIANT", row().str("status"))
                assertEquals(JsonPrimitive(t0 + 7 * day), row()["freshUntil"])

                // A wider window moves freshUntil: it is derived from the CURRENT freshnessDays, never stored.
                service.pushRule(key, conformanceRule(key, 2, query = query, checkId = check, freshnessDays = 30), owner)
                assertEquals(JsonPrimitive(t0 + 30 * day), row()["freshUntil"])
                assertEquals(check to 30, TestConformance.automatedColumns(key))

                // MANUAL: the runner's PASS is ignored, the columns are cleared, an attestation decides.
                service.pushRule(key, conformanceRule(key, 3, query = query, manualCadence = 30), owner)
                assertEquals(null to null, TestConformance.automatedColumns(key))
                assertEquals("UNKNOWN", row().str("status"))
                assertEquals(JsonNull, row()["freshUntil"])
                TestConformance.result(record, reporter, "FAIL", t0, reporterName = "Alex Reviewer")
                assertEquals("NON_COMPLIANT", row().str("status"))
                assertEquals("2026-12-31", row().str("dueOn"))

                // AUTOMATED again with the same check: the runner's PASS decides, the attestation is kept and ignored.
                service.pushRule(key, conformanceRule(key, 4, query = query, checkId = check, freshnessDays = 7), owner)
                assertEquals("COMPLIANT", row().str("status"))
                assertEquals(JsonNull, row()["dueOn"])
                assertEquals(JsonPrimitive("ci-archunit"), row().getValue("latest").jsonObject["reporter"])
                // A pending re-check shows on the AUTOMATED row ...
                TestConformance.setRecheck(record, t0 + 1)
                suspend fun entityRow() = reader.get("/api/v1/entities/$id/conformance")
                assertEquals(
                    JsonPrimitive(t0 + 1),
                    entityRow().json().getValue("items").jsonArray.single().jsonObject["recheckRequestedAt"],
                )

                // MANUAL once more: the earlier attestation revives.
                service.pushRule(key, conformanceRule(key, 5, query = query, manualCadence = 30), owner)
                assertEquals("NON_COMPLIANT", row().str("status"))
                assertEquals(JsonPrimitive("Alex Reviewer"), row().getValue("latest").jsonObject["reporter"])
                assertEquals(setOf("ATTESTATION", "RUNNER"), TestConformance.resultRows(key).map { it.source }.toSet())

                val own = entityRow()
                assertEquals(HttpStatusCode.OK, own.status)
                val manualRow = own.json().getValue("items").jsonArray.single().jsonObject
                assertEquals(JsonNull, manualRow["message"], "no message on a MANUAL row")
                // ... and is gated off a MANUAL row even though the flag is still set on the record.
                assertEquals(JsonNull, manualRow["recheckRequestedAt"], "a MANUAL row never shows a re-check request")
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(created.id)
            }
        }

    @Test
    fun `a real AUTOMATED records page has exactly the fixture's key sets and the fixture's freshUntil arithmetic`() =
        testApplication {
            enabledApp()
            val admin = seededClient("cf-auto-fx", UserRole.ADMIN)
            val owner = TestUsers.seed(uniqueEmail("cf-auto-fxkey"), "pw")
            val created = TestIntegrationClients.service.create("cf-auto-fx-${UUID.randomUUID()}", owner, IntegrationScope.RULES)
            val reporter = TestUsers.seed(uniqueEmail("cf-auto-fxrep"), "pw")
            val client = jsonClient()
            val bp = unique("bp-cf-autofx")
            val name = unique("ent-cf-autofx")
            val key = uniqueRuleKey()
            val check = unique("check")
            try {
                admin.postJson("/api/v1/blueprints", blueprint(bp))
                val id = admin.postJson("/api/v1/entities", entity(bp, name)).body<EntityResponse>().id
                TestConformance.service().pushRule(
                    key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check, freshnessDays = 7), owner,
                )
                app.attributes[ConformanceReconcilerKey].runCycle(setOf(key))
                // The fixture's own pair: a FAIL checked at 1795900000000 is fresh until 1796504800000 (7 days later).
                val fixtureCheckedAt = 1_795_900_000_000L
                now.set(fixtureCheckedAt + 3_600_000L)
                TestConformance.runnerResult(
                    TestConformance.openRecordId(key, id), reporter, "FAIL", fixtureCheckedAt, check, reporterName = "ci-archunit",
                )

                val fixture = conformanceFixture("records-page")
                val fixtureRow = fixture.getValue("items").jsonArray.single().jsonObject
                val page = client.integration("$key/records", created.apiKey).also { assertEquals(HttpStatusCode.OK, it.status) }.json()
                assertEquals(fixture.keys, page.keys)
                val row = page.getValue("items").jsonArray.single().jsonObject
                assertEquals(fixtureRow.keys, row.keys)
                assertEquals(fixtureRow.getValue("entity").jsonObject.keys, row.getValue("entity").jsonObject.keys)
                assertEquals(fixtureRow.getValue("latest").jsonObject.keys, row.getValue("latest").jsonObject.keys)
                assertEquals(fixtureRow.getValue("mode"), row["mode"])
                assertEquals(fixtureRow["freshUntil"], row["freshUntil"], "checkedAt plus 7 days")
                assertEquals(fixtureRow.getValue("latest").jsonObject["verdict"], row.getValue("latest").jsonObject["verdict"])
                assertEquals(fixtureRow.getValue("latest").jsonObject["reporter"], row.getValue("latest").jsonObject["reporter"])
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(created.id)
            }
        }
}
