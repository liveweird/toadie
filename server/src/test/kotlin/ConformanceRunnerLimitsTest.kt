package ch.nokillswit

import ch.nokillswit.integration.IntegrationPressureKey
import ch.nokillswit.integration.IntegrationScope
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
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The runner routes' own limits (2.41.0): the structural scan that runs over the raw `results` body BEFORE any tree exists (a flat flood
 * of values or a deep nesting is a `400`, never a heap blow-up or a `500`), the ONE in-flight runner request per `report` key (a stalled
 * body can hold at most one of the four shared admission permits), the audit of a body that missed its deadline, and the audit of a
 * batch whose service deadline fired.
 */
class ConformanceRunnerLimitsTest {
    private val runner = RunnerApp()

    private fun body(vararg parts: String) = parts.joinToString("")

    @Test
    fun `a flat flood of values and a deep nesting are a 400 before any tree is built, never a 500`() = testApplication {
        runner.start(this)
        val client = jsonClient()
        val (id, key, _) = mintScopedKey(IntegrationScope.REPORT)
        try {
            // About 1,000,000 values in 2 MB: the shape that would build a ~77 MiB tree.
            val flat = body("""{"runId":"r","results":[""", "0,".repeat(999_999), "0]}")
            assertTrue(flat.length < 2 * 1024 * 1024)
            assertEquals(HttpStatusCode.BadRequest, client.postResults(key, flat).status, "a flat flood")
            // A deep nesting: far past the depth cap and past what a recursive decoder survives.
            val deep = body("""{"runId":"r","results":""", "[".repeat(200_000), "]".repeat(200_000), "}")
            assertEquals(HttpStatusCode.BadRequest, client.postResults(key, deep).status, "deep nesting")
            val deepObject = body("""{"runId":"r","results":[""", """{"a":""".repeat(50_000), "1", "}".repeat(50_000), "]}")
            assertEquals(HttpStatusCode.BadRequest, client.postResults(key, deepObject).status, "deep nested objects")
            // The edges: nine levels inside a row is over, a row's own four levels are fine.
            val nine = """{"runId":"r","results":[{"x":[[[[[[1]]]]]]}]}"""
            assertEquals(HttpStatusCode.BadRequest, client.postResults(key, nine).status, "depth 9")
            val eight = """{"runId":"r","results":[{"x":[[[[[1]]]]]}]}"""
            val ok = client.postResults(key, eight)
            assertEquals(HttpStatusCode.OK, ok.status, "depth 8 is the cap itself")
            assertEquals("INVALID", ok.answers().single().statusOf())
            // 200 rows of unknown-member junk: 11 values a row under the cap, 56 over it.
            fun junkRows(extra: Int) = body(
                """{"runId":"r","results":[""",
                List(200) { """{"junk":[${"0,".repeat(extra - 1)}0]}""" }.joinToString(","),
                "]}",
            )
            assertEquals(HttpStatusCode.OK, client.postResults(key, junkRows(40)).status, "about 8,400 values")
            assertEquals(HttpStatusCode.BadRequest, client.postResults(key, junkRows(60)).status, "about 12,400 values")
        } finally {
            TestIntegrationClients.service.revoke(id)
        }
    }

    @Test
    fun `a report key may have one runner request in flight, a stalled body holds one permit, and the 408 leaves the client id`() =
        testApplication {
            runner.start(this)
            val client = jsonClient()
            val (stallId, stallKey, stallName) = mintScopedKey(IntegrationScope.REPORT)
            val (otherId, otherKey, _) = mintScopedKey(IntegrationScope.REPORT)
            try {
                withAuditCapture { capture ->
                    coroutineScope {
                        val stalled = async {
                            client.post("/integration/conformance/v1/results") {
                                header(HttpHeaders.Authorization, "Bearer $stallKey")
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
                        // Observed, not timed: the stalled request is admitted (it holds the key's slot AND one admission permit, taken
                        // before its body is read) once the app reports a permit in use; the second request must then be refused at once.
                        val pressure = runner.app.attributes[IntegrationPressureKey]
                        withContext(Dispatchers.Default) {
                            withTimeout(30_000) { while (pressure().inUse < 1) delay(20) }
                        }
                        val refused = client.getDue(stallKey, "?checkId=x")
                        assertEquals(HttpStatusCode.TooManyRequests, refused.status)
                        assertEquals(5, assertNotNull(refused.headers[HttpHeaders.RetryAfter]).toInt())
                        assertNotNull(
                            capture.awaitEvent {
                                it.message == "integration.rate_limited" && it.hasKeyValue("budget", "runner_concurrency") &&
                                    it.hasKeyValue("clientId", stallId.toLong())
                            },
                        )
                        // Another key is unaffected, on both runner routes, while the first is stalled.
                        assertEquals(HttpStatusCode.OK, client.getDue(otherKey, "?checkId=x").status)
                        assertEquals(HttpStatusCode.OK, client.postResults(otherKey, resultsBody("r", JsonObject(emptyMap()))).status)
                        // The stalled body misses its five-second deadline: 408, and the event names the client.
                        val timedOut = withContext(Dispatchers.Default) { withTimeout(15_000) { stalled.await() } }
                        assertEquals(HttpStatusCode.RequestTimeout, timedOut.status)
                        val event = assertNotNull(capture.awaitEvent { it.message == "integration.request_timed_out" })
                        assertTrue(event.hasKeyValue("clientId", stallId.toLong()))
                        assertTrue(event.hasKeyValue("clientName", stallName))
                        assertTrue(event.hasKeyValue("phase", "body"))
                    }
                }
                // The slot came back: the key is served again.
                assertEquals(HttpStatusCode.OK, client.getDue(stallKey, "?checkId=x").status)
            } finally {
                TestIntegrationClients.service.revoke(stallId)
                TestIntegrationClients.service.revoke(otherId)
            }
        }

    @Test
    fun `a batch whose service deadline fires is still audited, as not completed and without counts`() = testApplication {
        runner.start(this, "conformance.requestTimeoutMillis" to "0")
        val client = jsonClient()
        val (id, key, _) = mintScopedKey(IntegrationScope.REPORT)
        try {
            withAuditCapture { capture ->
                val response = client.postResults(key, resultsBody("r", JsonObject(emptyMap()), JsonObject(emptyMap())))
                assertEquals(HttpStatusCode.RequestTimeout, response.status)
                val event = assertNotNull(capture.awaitEvent { it.message == "conformance.results_reported" })
                assertTrue(event.hasKeyValue("completed", false))
                assertTrue(event.hasKeyValue("rows", 2))
                assertTrue(event.hasKeyValue("accepted", null))
                assertTrue(event.hasKeyValue("skipped", null))
            }
        } finally {
            TestIntegrationClients.service.revoke(id)
        }
    }
}
