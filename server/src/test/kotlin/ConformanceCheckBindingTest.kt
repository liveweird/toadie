package ch.nokillswit

import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.integration.IntegrationPressureKey
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A BOUND `report` key (2.45.0, V58) on the two runner routes: a check id outside its list is a `403` BEFORE the parameter and body
 * validation, the row allowance, the runner slot and any database work, audited as `integration.check_denied` with a count and never a
 * value; an unbound key (one created before V58) is unchanged. `/due`: `401, per-key 429, 403 scope, 403 check id, 400, 429, 408, 200`;
 * `/results`: `…, admission 429, body 408/413/400, 403 check id, 400, row-budget 429, 408, 200`.
 */
class ConformanceCheckBindingTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    @Test
    fun `a bound key's due names only its own check ids, an unbound one is refused before the 400s with a count and no value`() =
        testApplication {
            runner.start(this)
            val client = jsonClient()
            val mine = unique("mine")
            val (boundId, boundKey, boundName) = mintScopedKey(IntegrationScope.REPORT, checkIds = listOf(mine, "another-bound"))
            val (legacyId, legacyKey, _) = mintScopedKey(IntegrationScope.REPORT)
            try {
                assertEquals(HttpStatusCode.OK, client.getDue(boundKey, "?checkId=$mine").status)
                assertEquals(HttpStatusCode.OK, client.getDue(boundKey, "?checkId=another-bound&limit=5").status)
                withAuditCapture { capture ->
                    val queries = listOf(
                        "?checkId=elsewhere",
                        "?checkId=UPPER",
                        "?checkId=",
                        "?checkId=$mine&checkId=elsewhere",
                        "?checkId=elsewhere&limit=0",
                    )
                    for (query in queries) {
                        assertEquals(HttpStatusCode.Forbidden, client.getDue(boundKey, query).status, "$query is 403, never the 400")
                    }
                    val denied = capture.events.filter { it.message == "integration.check_denied" }
                    assertEquals(5, denied.size)
                    denied.forEach {
                        assertTrue(it.hasKeyValue("clientId", boundId.toLong()))
                        assertTrue(it.hasKeyValue("clientName", boundName))
                        assertTrue(it.hasKeyValue("route", "due"))
                        assertFalse(it.keyValuePairs.orEmpty().any { pair -> pair.value.toString().contains("elsewhere") }, "never a value")
                    }
                    assertTrue(denied.last().hasKeyValue("denied", 1))
                }
                // With no checkId at all the key is not refused as unbound: the ordinary 400 stays.
                assertEquals(HttpStatusCode.BadRequest, client.getDue(boundKey, "").status)
                assertEquals(HttpStatusCode.BadRequest, client.getDue(boundKey, "?limit=5").status)
                assertEquals(HttpStatusCode.BadRequest, client.getDue(boundKey, "?checkId=$mine&limit=0").status)
                // A key created before V58 is unrestricted: any well-formed check id, and the usual 400 for a malformed one.
                assertEquals(HttpStatusCode.OK, client.getDue(legacyKey, "?checkId=elsewhere").status)
                assertEquals(HttpStatusCode.BadRequest, client.getDue(legacyKey, "?checkId=UPPER").status)
            } finally {
                TestIntegrationClients.service.revoke(boundId)
                TestIntegrationClients.service.revoke(legacyId)
            }
        }

    @Test
    fun `a batch with one unbound check id is refused whole before the request 400, the row budget and any row, a bound batch is stored`() =
        testApplication {
            runner.start(this, "conformance.resultRowsPerMinute" to "200")
            val admin = seededClient("cf-bind-admin", UserRole.ADMIN)
            val client = jsonClient()
            val bp = unique("bp-cf-bind")
            val name = unique("ent-bind")
            val check = unique("check")
            val key = uniqueRuleKey()
            val (boundId, boundKey, boundName) = mintScopedKey(IntegrationScope.REPORT, checkIds = listOf(check))
            val (legacyId, legacyKey, _) = mintScopedKey(IntegrationScope.REPORT)
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                admin.postJson("/api/v1/entities", runnerEntity(bp, name)).body<EntityResponse>()
                TestConformance.service().pushRule(
                    key,
                    conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check),
                    TestUsers.seed(uniqueEmail("cf-bind-by"), "pw"),
                )
                runner.cycle(key)
                val at = runner.now.get() - 1_000
                fun row(checkId: String) = resultRow(key, checkId, at, "PASS", blueprint = bp, identifier = name)

                withAuditCapture { capture ->
                    // One unbound row among bound ones: 403, nothing stored, and the audit counts the rows without naming them.
                    val mixed = client.postResults(boundKey, resultsBody("r1", row(check), row("elsewhere"), row("also-elsewhere")))
                    assertEquals(HttpStatusCode.Forbidden, mixed.status)
                    assertEquals(0, TestConformance.resultRows(key).size)
                    val event = assertNotNull(capture.events.singleOrNull { it.message == "integration.check_denied" })
                    assertTrue(event.hasKeyValue("route", "results"))
                    assertTrue(event.hasKeyValue("clientId", boundId.toLong()))
                    assertTrue(event.hasKeyValue("clientName", boundName))
                    assertTrue(event.hasKeyValue("denied", 2))
                    assertFalse(event.keyValuePairs.orEmpty().any { it.value.toString().contains("elsewhere") }, "never a value")
                }
                // 201 rows with one unbound is the 403, not the request-level 400 for the row count.
                val tooMany = List(200) { row(check) } + row("elsewhere")
                assertEquals(HttpStatusCode.Forbidden, client.postResults(boundKey, resultsBody("r2", *tooMany.toTypedArray())).status)
                // A malformed body is still a 400 (nothing to check), and a row without a string checkId is that row's INVALID.
                assertEquals(HttpStatusCode.BadRequest, client.postResults(boundKey, "not json").status)
                val shapes = listOf(
                    JsonObject(emptyMap()),
                    buildJsonObject { put("checkId", 5) },
                    JsonPrimitive("text"),
                    JsonArray(emptyList()),
                )
                val answered = client.postResults(boundKey, resultsBody("r3", *shapes.toTypedArray()))
                assertEquals(HttpStatusCode.OK, answered.status)
                assertEquals(List(4) { "INVALID" }, answered.answers().map { it.statusOf() })
                // The refusals spent NO row budget (200 a minute here; the 4-row batch above spent 4): 190 more rows are still served.
                val full = client.postResults(boundKey, resultsBody("r4", *List(190) { row(check) }.toTypedArray()))
                assertEquals(HttpStatusCode.OK, full.status, "a 403 never spends the row allowance")
                assertEquals("ACCEPTED", full.answers().first().statusOf())
                assertEquals(
                    1,
                    TestConformance.resultRows(key).size,
                    "only the first of the identical rows was accepted: the rest duplicate",
                )
                // An unbound key may report any check id: the old behaviour, a per-row MODE_MISMATCH here.
                val legacy = client.postResults(legacyKey, resultsBody("r5", row("elsewhere")))
                assertEquals(HttpStatusCode.OK, legacy.status)
                assertEquals("MODE_MISMATCH", legacy.answers().single().statusOf())
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(boundId)
                TestIntegrationClients.service.revoke(legacyId)
            }
        }

    @Test
    fun `a refused due takes no runner slot, so a key with a results call in flight still gets the 403, not the 429`() = testApplication {
        runner.start(this)
        val client = jsonClient()
        val (id, apiKey, _) = mintScopedKey(IntegrationScope.REPORT, checkIds = listOf("mine"))
        try {
            coroutineScope {
                val stalled = async {
                    client.post("/integration/conformance/v1/results") {
                        header(HttpHeaders.Authorization, "Bearer $apiKey")
                        setBody(object : OutgoingContent.WriteChannelContent() {
                            override val contentType = ContentType.Application.Json
                            override suspend fun writeTo(channel: ByteWriteChannel) {
                                channel.writeStringUtf8("{\"runId\":")
                                channel.flush()
                                delay(10_000)
                            }
                        })
                    }
                }
                val pressure = runner.app.attributes[IntegrationPressureKey]
                withContext(Dispatchers.Default) { withTimeout(30_000) { while (pressure().inUse < 1) delay(20) } }
                // The slot is held: an admissible poll is the runner-concurrency 429, an unbound one is refused BEFORE the slot is
                // asked for.
                assertEquals(HttpStatusCode.TooManyRequests, client.getDue(apiKey, "?checkId=mine").status)
                assertEquals(HttpStatusCode.Forbidden, client.getDue(apiKey, "?checkId=elsewhere").status)
                withContext(Dispatchers.Default) { withTimeout(15_000) { stalled.await() } }
            }
        } finally {
            TestIntegrationClients.service.revoke(id)
        }
    }
}
