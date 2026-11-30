package ch.nokillswit

import ch.nokillswit.conformance.ConformanceEntityRef
import ch.nokillswit.conformance.ConformanceWaiverEntry
import ch.nokillswit.conformance.ConformanceWaiverSet
import ch.nokillswit.integration.IntegrationScope
import io.ktor.client.HttpClient
import io.ktor.client.request.put
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The waiver push takes `LOCK_CONFORMANCE_RULES` (the package's one writer protocol) after a lock-free head read: with the table held by
 * another connection a newer push is observed WAITING (`pg_locks`, no sleeps), the lock queue's FIFO order makes two overlapping pushes
 * deterministic (the lower revision, parked behind the higher one, is found stale under the lock and answers the newer revision),
 * and a push
 * already known stale never waits.
 */
class ConformanceWaiverConcurrencyTest {
    private val runner = RunnerApp()

    private fun waiver(identifier: String) = ConformanceWaiverEntry(
        waiverId = 1,
        entity = ConformanceEntityRef("service", identifier),
        until = "2027-06-30",
        reason = "Replaced",
        approvedBy = "Ada",
        url = "https://hammurabi.example.com/adrs/42/waivers/1",
    )

    private fun body(revision: Long, identifier: String): String =
        Json.encodeToString(ConformanceWaiverSet.serializer(), ConformanceWaiverSet(revision, listOf(waiver(identifier))))

    private suspend fun HttpResponse.answer(): Map<String, String> =
        jsonObject().filterKeys { it != "key" }.mapValues { it.value.jsonPrimitive.content }

    private suspend fun HttpClient.putWaivers(rule: String, apiKey: String, body: String): HttpResponse =
        put("/integration/conformance/v1/rules/$rule/waivers") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $apiKey")
            setBody(body)
        }

    @Test
    fun `a stale push never waits, and one found stale UNDER the rule lock loses to the newer revision`() =
        testApplication {
            runner.start(this)
            val client = jsonClient()
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val key = uniqueRuleKey()
            try {
                TestConformance.service().pushRule(key, conformanceRule(key), TestUsers.seed(uniqueEmail("cf-wvc-by"), "pw"))
                assertEquals(HttpStatusCode.OK, client.putWaivers(key, rulesKey, body(5, "seed")).status)

                coroutineScope {
                    val barrier = ConformanceRulesWriteBarrier.acquire()
                    try {
                        // A stale push is answered from the lock-free head read: it neither waits nor stores anything.
                        val stale = withTimeout(5_000) { client.putWaivers(key, rulesKey, body(5, "stale")) }
                        assertEquals(HttpStatusCode.OK, stale.status)

                        // The queue of a table lock is FIFO, so ordering the two requests makes the interleaving deterministic: the HIGHER
                        // revision requests the lock first, wins it, and the lower one — which read the head BEFORE it, saw revision 5 and
                        // parked behind the barrier — re-reads the head under the lock and finds itself stale.
                        val newer = async { client.putWaivers(key, rulesKey, body(7, "seven")) }
                        barrier.awaitWriters(1)
                        val older = async { client.putWaivers(key, rulesKey, body(6, "six")) }
                        barrier.awaitWriters(2)
                        assertEquals(listOf("seed"), TestConformance.waiverRows(key).map { it.identifier }, "both parked, nothing written")
                        barrier.release()
                        withTimeout(15_000) {
                            val won = newer.await()
                            val lost = older.await()
                            assertEquals(HttpStatusCode.OK, won.status)
                            assertEquals(HttpStatusCode.OK, lost.status)
                            assertEquals(mapOf("revision" to "7", "applied" to "true"), won.answer())
                            // Exactly one is stale, and it carries the NEWER revision: the stale-under-lock branch.
                            assertEquals(mapOf("revision" to "7", "applied" to "false"), lost.answer())
                        }
                    } finally {
                        barrier.release()
                    }
                }
                // Last-writer-wins on the revision: the higher set is what is stored.
                assertEquals(7L, TestConformance.waiverSetHead(key).revision)
                assertEquals(listOf("seven"), TestConformance.waiverRows(key).map { it.identifier })
            } finally {
                TestConformance.purge(key)
                TestIntegrationClients.service.revoke(rulesId)
            }
        }
}
