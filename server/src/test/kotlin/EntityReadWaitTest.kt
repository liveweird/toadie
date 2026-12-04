package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.entities.EntityFilter
import ch.nokillswit.entities.EntityGraphFilter
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.errors
import ch.nokillswit.entities.graph
import ch.nokillswit.infra.concurrency.READ_BUDGET_BYTES
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadLedgerKey
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.users.UserRole
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * 2.48.0 "Heavy reads wait briefly before a 429" (`.claude/docs/security.md`): a user's whole-workspace read refused for want of
 * ledger room or of a query permit waits, queued, and answers 200 once the room or the permit frees; a wait that runs out answers the
 * same 429 as before, now with `Retry-After: 1`. The suite's default wait is 0 (`TestEnvironment.configureApp`); these tests opt in.
 */
class EntityReadWaitTest {

    private lateinit var app: Application

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun entityRequest(blueprint: String, identifier: String) =
        EntityRequest(blueprint = blueprint, identifier = identifier, title = "Title $identifier")

    private suspend fun ApplicationTestBuilder.appWithWait(waitMillis: Long) {
        configureApp("entityRead.waitMillis" to waitMillis.toString())
        application { app = this }
        startApplication()
        TestRefTargets.ensure()
    }

    /** Polls (no fixed sleep) until [condition] holds: a waiter has queued. */
    private suspend fun until(condition: () -> Boolean) {
        withTimeout(10_000) { while (!condition()) delay(5) }
    }

    @Test
    fun `graph and Errors wait for the room another read holds and answer once it frees`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("ent-wait-room", UserRole.ADMIN)
        val bp = unique("bp-wait-room")
        val id = unique("ent-wait-room")
        try {
            client.postJson("/api/v1/blueprints", BlueprintRequest(identifier = bp, title = "T", schema = BlueprintSchema()))
            client.postJson("/api/v1/entities", entityRequest(bp, id))
            val capacity = 8L * 1024 * 1024
            val ledger = ReadLedger(capacity = capacity)
            val service = TestEntities.tunedService(readLedger = ledger)
            val holder = ledger.open().apply { reserve(capacity - 1) }
            coroutineScope {
                val graph = async(Dispatchers.IO) { service.graph(EntityGraphFilter(listOf(bp), q = null), ReadWait(10_000)) }
                until { ledger.waited >= 1 }
                assertTrue(ledger.hasWaiters)
                // A list whose page widens to no target rows books nothing, so it never needs room: it answers beside the waiter.
                val list = service.list(EntityFilter(blueprint = bp, q = null), PageRequest(1, 20, emptyList()), wait = ReadWait(10_000))
                assertEquals(1L, list.total)
                holder.close()
                assertEquals(listOf(id), graph.await().nodes.map { it.identifier })
            }
            // The Errors report's DTO seam waits too (its route form shares the same reservation path).
            val again = ledger.open().apply { reserve(capacity - 1) }
            coroutineScope {
                // The caller only scopes the saved-query rows; a caller with none is any id.
                val report = async(Dispatchers.IO) {
                    service.errors(EntityGraphFilter(listOf(bp), q = null), callerId = 0u, wait = ReadWait(10_000))
                }
                until { ledger.waited >= 2 }
                again.close()
                assertEquals(1, report.await().checkedEntities)
            }
            assertEquals(0L, ledger.refusals, "a read that waited and then answered is not a refusal")
            assertEquals(0L, ledger.inFlightBytes)
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a query waits for a permit and answers once the held evaluation ends`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("ent-wait-permit", UserRole.ADMIN)
        val bp = unique("bp-wait-permit")
        val id = unique("ent-wait-permit")
        try {
            client.postJson("/api/v1/blueprints", BlueprintRequest(identifier = bp, title = "T", schema = BlueprintSchema()))
            client.postJson("/api/v1/entities", entityRequest(bp, id))
            val started = CountDownLatch(1)
            val hold = CountDownLatch(1)
            val first = AtomicBoolean(true)
            val service = TestEntities.queryService(
                queryClock = {
                    if (first.getAndSet(false)) {
                        started.countDown()
                        hold.await()
                    }
                    System.nanoTime()
                },
                queryPermits = 1,
            )
            val filter = EntityGraphFilter(listOf(bp), q = null, query = "MATCH (a:`$bp`) RETURN a")
            coroutineScope {
                val held = async(Dispatchers.IO) { service.graph(filter) }
                withContext(Dispatchers.IO) { assertTrue(started.await(10, TimeUnit.SECONDS), "the held evaluation never started") }
                val waiting = async(Dispatchers.IO) { service.graph(filter, ReadWait(10_000)) }
                until { service.queryWaiters.get() == 1 }
                hold.countDown()
                held.await()
                assertEquals(listOf(id), waiting.await().nodes.map { it.identifier })
            }
            assertEquals(0L, service.pressure().queryRefusals, "the permit came within the wait: no refusal")
            assertEquals(0, service.queryWaiters.get())
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the graph route waits for room and answers 200 once a sibling read releases it`() = testApplication {
        appWithWait(10_000)
        val client = seededClient("ent-wait-route", UserRole.ADMIN)
        val bp = unique("bp-wait-route")
        val id = unique("ent-wait-route")
        try {
            client.postJson("/api/v1/blueprints", BlueprintRequest(identifier = bp, title = "T", schema = BlueprintSchema()))
            client.postJson("/api/v1/entities", entityRequest(bp, id))
            val ledger = checkNotNull(app.attributes[ReadLedgerKey])
            val waitedBefore = ledger.waited
            val holder = ledger.open().apply { reserve(READ_BUDGET_BYTES - 1) }
            coroutineScope {
                val graph = async { client.get("/api/v1/entities/graph?blueprint=$bp") }
                until { ledger.waited > waitedBefore }
                holder.close()
                assertEquals(HttpStatusCode.OK, graph.await().status)
            }
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a wait that runs out answers 429 with Retry-After of one second`() = testApplication {
        appWithWait(1)
        val client = seededClient("ent-wait-429", UserRole.ADMIN)
        val bp = unique("bp-wait-429")
        try {
            client.postJson("/api/v1/blueprints", BlueprintRequest(identifier = bp, title = "T", schema = BlueprintSchema()))
            val ledger = checkNotNull(app.attributes[ReadLedgerKey])
            val holder = ledger.open().apply { reserve(READ_BUDGET_BYTES - 1) }
            try {
                for (path in listOf("/api/v1/entities/graph?blueprint=$bp", "/api/v1/entities/errors?blueprint=$bp")) {
                    val response = client.get(path)
                    assertEquals(HttpStatusCode.TooManyRequests, response.status, path)
                    assertEquals("1", response.headers[HttpHeaders.RetryAfter], path)
                }
            } finally {
                holder.close()
            }
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/entities/graph?blueprint=$bp").status)
        } finally {
            TestBlueprints.remove(bp)
        }
    }
}
