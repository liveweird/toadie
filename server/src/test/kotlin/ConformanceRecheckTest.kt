package ch.nokillswit

import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A person's re-check request (`POST /api/v1/entities/{id}/conformance/{key}/recheck`, 2.41.0, section 6.10): the refusal ladder in its
 * order, idempotence (a repeat writes and audits nothing), the audit event, the flag on the entity's own read and on `/due`, the bucket it
 * shares with the attestation write, and the disabled `404`.
 */
class ConformanceRecheckTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun pusher(): UInt = TestUsers.seed(uniqueEmail("cf-rc-by"), "pw")

    private suspend fun HttpClient.recheck(entityId: Any, key: String): HttpResponse =
        post("/api/v1/entities/$entityId/conformance/$key/recheck")

    private suspend fun attest(client: HttpClient, path: String, json: String): HttpResponse =
        client.post(path) {
            contentType(ContentType.Application.Json)
            setBody(json)
        }

    private suspend fun HttpResponse.problem(): ProblemDetail = body()

    @Test
    fun `the refusal ladder answers 401, 400, 404 and 409 in that order and writes nothing`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-rc-ladder", UserRole.ADMIN)
        val user = seededClient("cf-rc-ladder-u", UserRole.USER)
        val bp = unique("bp-cf-rc")
        val otherBp = unique("bp-cf-rc2")
        val inName = unique("ent-in")
        val outName = unique("ent-out")
        val doomedName = unique("ent-doomed")
        val automatedKey = uniqueRuleKey()
        val manualKey = uniqueRuleKey()
        val withdrawnKey = uniqueRuleKey()
        val neverPushed = uniqueRuleKey()
        val service = TestConformance.service()
        val by = pusher()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.postJson("/api/v1/blueprints", runnerBlueprint(otherBp))
            val inId = admin.postJson("/api/v1/entities", runnerEntity(bp, inName)).body<EntityResponse>().id
            val outId = admin.postJson("/api/v1/entities", runnerEntity(otherBp, outName)).body<EntityResponse>().id
            val doomedId = admin.postJson("/api/v1/entities", runnerEntity(bp, doomedName)).body<EntityResponse>().id
            val query = "MATCH (s:`$bp`) RETURN s"
            service.pushRule(automatedKey, conformanceRule(automatedKey, query = query), by)
            service.pushRule(manualKey, conformanceRule(manualKey, query = query, manualCadence = 30), by)
            service.pushRule(withdrawnKey, conformanceRule(withdrawnKey, query = query), by)
            listOf(automatedKey, manualKey, withdrawnKey).forEach { runner.cycle(it) }
            service.pushRule(withdrawnKey, conformanceRule(withdrawnKey, 2, query = query, status = "WITHDRAWN"), by)
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entities/$doomedId").status)

            // 401: signed out, whatever the path.
            assertEquals(HttpStatusCode.Unauthorized, jsonClient().recheck(inId, automatedKey).status)
            // 400 wins over every 404/409: the path key, even for an unknown entity.
            listOf("ADR-1", "adr-0042", "ADR-12ab", "X$automatedKey").forEach {
                assertEquals(HttpStatusCode.BadRequest, user.recheck(inId, it).status, it)
                assertEquals(HttpStatusCode.BadRequest, user.recheck(2_000_000_000, it).status, it)
            }
            // 404: the entity first (unknown, then soft-deleted), then the rule.
            assertEquals("Entity not found", user.recheck(2_000_000_000, neverPushed).problem().detail)
            assertEquals(HttpStatusCode.NotFound, user.recheck(doomedId, automatedKey).status)
            assertEquals("Rule not found", user.recheck(inId, neverPushed).problem().detail)
            // 409: not ACTIVE, then not in scope, then the wrong mode (a MANUAL rule is attested, not re-checked).
            assertEquals("The rule is not active", user.recheck(inId, withdrawnKey).problem().detail)
            assertEquals("The rule is not active", user.recheck(outId, withdrawnKey).problem().detail)
            assertEquals("The entity is not in the rule's scope", user.recheck(outId, automatedKey).problem().detail)
            assertEquals("The entity is not in the rule's scope", user.recheck(outId, manualKey).problem().detail)
            val manual = user.recheck(inId, manualKey)
            assertEquals(HttpStatusCode.Conflict, manual.status)
            assertTrue("not automated" in manual.problem().detail.orEmpty())

            // Not one refusal flagged a record.
            val before = user.get("/api/v1/entities/$inId/conformance").jsonObject().getValue("items").jsonArray
            before.forEach { assertEquals(JsonNull, it.jsonObject["recheckRequestedAt"]) }
            // The same request, valid, now succeeds: the refusals were the request's, not the rule's.
            assertEquals(HttpStatusCode.OK, user.recheck(inId, automatedKey).status)
        } finally {
            TestConformance.purge(automatedKey, manualKey, withdrawnKey)
            TestEntities.remove(inName, outName, doomedName)
            TestBlueprints.remove(bp, otherBp)
        }
    }

    @Test
    fun `a request flags the record once, a repeat writes and audits nothing, and the runner sees it on due`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-rc-flag", UserRole.ADMIN)
        val other = seededClient("cf-rc-flag-other", UserRole.USER)
        val client = jsonClient()
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
        val reporter = TestUsers.seed(uniqueEmail("cf-rc-rep"), "pw")
        val bp = unique("bp-cf-rcf")
        val check = unique("check")
        val name = unique("ent-flag")
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val id = admin.postJson("/api/v1/entities", runnerEntity(bp, name)).body<EntityResponse>().id
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), pusher())
            runner.cycle(key)
            val recordId = TestConformance.openRecordId(key, id)
            // A fresh PASS: the record is not due, so only the flag can list it.
            TestConformance.runnerResult(recordId, reporter, "PASS", runner.now.get() - 1000, check)
            suspend fun due() = client.getDue(reportKey, "?checkId=$check").jsonObject().getValue("items").jsonArray.map { it.jsonObject }
            assertEquals(emptyList(), due())

            withAuditCapture { capture ->
                val first = other.recheck(id, key)
                assertEquals(HttpStatusCode.OK, first.status)
                val requestedAt = first.jsonObject().getValue("recheckRequestedAt").let { (it as JsonPrimitive).long }
                assertEquals(runner.now.get(), requestedAt, "the instant is the feature clock's")
                assertEquals(setOf("recheckRequestedAt"), first.jsonObject().keys)

                // The runner polls: the record is listed with the reason RECHECK.
                assertEquals(listOf("RECHECK"), due().map { it.text("reason") })
                // The entity's own read carries the pending instant.
                val row = admin.get("/api/v1/entities/$id/conformance").jsonObject().getValue("items").jsonArray.single().jsonObject
                assertEquals(JsonPrimitive(requestedAt), row["recheckRequestedAt"])

                // A repeat, even a day later and by someone else, answers the ORIGINAL instant and writes and audits nothing.
                runner.now.addAndGet(86_400_000L)
                val repeat = admin.recheck(id, key)
                assertEquals(HttpStatusCode.OK, repeat.status)
                assertEquals(JsonPrimitive(requestedAt), repeat.jsonObject()["recheckRequestedAt"])
                val audited = capture.events.count { it.message == "conformance.recheck_requested" }
                assertEquals(1, audited, "audited only when the flag was set")
                val event = capture.events.single { it.message == "conformance.recheck_requested" }
                assertEquals(setOf("byUserId", "key", "entityId"), event.keyValuePairs.map { it.key }.toSet())
                assertTrue(event.hasKeyValue("key", key))
                assertTrue(event.hasKeyValue("entityId", id.toLong()))
            }
            // Clearing is the report route's (an accepted PASS/FAIL at or after the request); the ladder never clears it.
            assertEquals(1, due().size)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    @Test
    fun `a push that changes the rule's mode drops a pending request, so a round trip never revives it`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-rc-mode", UserRole.ADMIN)
        val user = seededClient("cf-rc-mode-u", UserRole.USER)
        val bp = unique("bp-cf-rcm")
        val name = unique("ent-mode")
        val key = uniqueRuleKey()
        val query = "MATCH (s:`$bp`) RETURN s"
        val service = TestConformance.service()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val id = admin.postJson("/api/v1/entities", runnerEntity(bp, name)).body<EntityResponse>().id
            service.pushRule(key, conformanceRule(key, query = query), pusher())
            runner.cycle(key)
            suspend fun pending() =
                admin.get("/api/v1/entities/$id/conformance").jsonObject().getValue("items").jsonArray.single().jsonObject
                    .getValue("recheckRequestedAt")
            assertEquals(HttpStatusCode.OK, user.recheck(id, key).status)
            assertTrue(pending() is JsonPrimitive && pending() != JsonNull)
            // A push that keeps the mode (a newer revision of the same AUTOMATED rule) keeps the request.
            service.pushRule(key, conformanceRule(key, 2, query = query), pusher())
            assertTrue(pending() != JsonNull, "the same mode keeps the request")
            // AUTOMATED -> MANUAL drops it, and MANUAL -> AUTOMATED does not bring it back.
            service.pushRule(key, conformanceRule(key, 3, query = query, manualCadence = 30), pusher())
            service.pushRule(key, conformanceRule(key, 4, query = query), pusher())
            assertEquals(JsonNull, pending())
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the re-check shares the per-user bucket with the attestation write`() = testApplication {
        runner.start(this, "conformance.attestationsPerMinute" to "2")
        val user = seededClient("cf-rc-rl", UserRole.USER)
        val unknown = "/api/v1/entities/2000000000/conformance/${uniqueRuleKey()}"
        // One attestation and one re-check spend the user's two tokens; every POST counts, a refused one included.
        assertEquals(
            HttpStatusCode.NotFound,
            attest(user, "$unknown/attestations", """{"verdict":"PASS","note":"n"}""").status,
        )
        assertEquals(HttpStatusCode.NotFound, user.post("$unknown/recheck").status)
        val limited = user.post("$unknown/recheck")
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        assertTrue(assertNotNull(limited.headers[HttpHeaders.RetryAfter]).toInt() in 1..60)
        assertEquals(
            HttpStatusCode.TooManyRequests,
            attest(user, "$unknown/attestations", "{").status,
        )
    }

    @Test
    fun `while conformance is disabled the route is a typed 404 for a signed-in caller and still 401 signed out`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        val user = seededClient("cf-rc-off", UserRole.USER)
        val response = user.recheck(1, uniqueRuleKey())
        assertEquals(HttpStatusCode.NotFound, response.status)
        assertEquals("Conformance is not enabled", response.problem().detail)
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().recheck(1, uniqueRuleKey()).status)
    }
}
