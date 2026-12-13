package ch.nokillswit

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.catalog.CatalogFileListFilter
import ch.nokillswit.infra.concurrency.READ_BUDGET_BYTES
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadLedgerKey
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

/**
 * 2.59.0: the catalog's `graph` and `errors` reads wait like the entity reads of 2.48.0 (`EntityReadWaitTest`; `.claude/docs/security.md`
 * "Heavy reads wait briefly before a 429"): a read refused for want of ledger room waits, queued, and answers once the room frees; a wait
 * that runs out answers the same `429` with `Retry-After: 1`; a wait of 0 refuses at once. The `export` NEVER waits (its response is
 * re-encoded after the reservation closes — `CatalogFileService.export`). The suite's default wait is 0
 * (`TestEnvironment.configureApp`); these tests opt in.
 */
class CatalogReadWaitTest {

    private lateinit var app: Application

    private val everything = CatalogFileListFilter()

    private suspend fun ApplicationTestBuilder.appWithWait(waitMillis: Long) {
        configureApp("catalogRead.waitMillis" to waitMillis.toString())
        application { app = this }
        startApplication()
        TestRefTargets.ensure()
    }

    /** Polls (no fixed sleep) until [condition] holds: a waiter has queued. */
    private suspend fun until(condition: () -> Boolean) {
        withTimeout(10_000) { while (!condition()) delay(5) }
    }

    @Test
    fun `graph and errors wait for the room a sibling read holds and answer once it frees`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cat-wait-room")
        val ns = uniqueNamespace("waitns")
        client.createCatalogFile(componentFile(uniqueEntityName("wait-room"), namespace = ns))
        // All but one byte already held by ANOTHER reservation: the read's own estimate would fit an empty ledger, so the refusal is
        // contention, which waits instead of answering at once.
        val capacity = 8L * 1024 * 1024
        val ledger = ReadLedger(capacity = capacity)
        val tuned = TestCatalogFiles.tunedService(readLedger = ledger, readWaitMillis = 10_000)
        var expectedWaits = 0L
        for (read in listOf<suspend () -> Any?>({ tuned.graph(everything) }, { tuned.errors(everything) })) {
            val holder = ledger.open().apply { reserve(capacity - 1) }
            coroutineScope {
                val waiting = async(Dispatchers.IO) { read() }
                expectedWaits++
                until { ledger.waited >= expectedWaits }
                holder.close()
                assertNotNull(waiting.await())
            }
        }
        assertEquals(0L, ledger.refusals, "a read that waited and then answered is not a refusal")
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `the export never waits, whatever the wait configured, and a refused one never queues`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cat-wait-export")
        val ns = uniqueNamespace("waitns")
        client.createCatalogFile(componentFile(uniqueEntityName("wait-export"), namespace = ns))
        val capacity = 8L * 1024 * 1024
        val ledger = ReadLedger(capacity = capacity)
        val tuned = TestCatalogFiles.tunedService(readLedger = ledger, readWaitMillis = 10_000)
        val holder = ledger.open().apply { reserve(capacity - 1) }
        try {
            // A ten-second wait is configured: the answer must still be immediate (a wait would trip the five-second timeout).
            val refused = assertFailsWith<TooManyRequestsException> { withTimeout(5_000) { tuned.export(ns) } }
            assertEquals(1, refused.retryAfterSeconds)
            assertEquals(0L, ledger.waited, "the export never queues")
            assertEquals(1L, ledger.refusals)
        } finally {
            holder.close()
        }
        assertEquals(1, tuned.export(ns).files.size)
    }

    @Test
    fun `a cancelled queued read leaves nothing booked and no waiter`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cat-wait-cancel")
        client.createCatalogFile(componentFile(uniqueEntityName("wait-cancel"), namespace = uniqueNamespace("waitns")))
        val capacity = 8L * 1024 * 1024
        val ledger = ReadLedger(capacity = capacity)
        val tuned = TestCatalogFiles.tunedService(readLedger = ledger, readWaitMillis = 10_000)
        val holder = ledger.open().apply { reserve(capacity - 1) }
        try {
            coroutineScope {
                val waiting = async(Dispatchers.IO) { tuned.graph(everything) }
                until { ledger.waited >= 1 && ledger.hasWaiters }
                waiting.cancelAndJoin()
                assertTrue(waiting.isCancelled)
            }
            assertFalse(ledger.hasWaiters, "the cancelled reader left the queue")
            assertEquals(capacity - 1, ledger.inFlightBytes, "only the holder's bytes remain booked")
        } finally {
            holder.close()
        }
        assertEquals(0L, ledger.inFlightBytes)
        assertEquals(0L, ledger.refusals, "a cancelled wait is not a refusal")
    }

    @Test
    fun `a wait of zero refuses at once with the 429 and Retry-After of one second`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cat-wait-zero")
        client.createCatalogFile(componentFile(uniqueEntityName("wait-zero"), namespace = uniqueNamespace("waitns")))
        val capacity = 8L * 1024 * 1024
        val ledger = ReadLedger(capacity = capacity)
        val tuned = TestCatalogFiles.tunedService(readLedger = ledger, readWaitMillis = 0)
        val holder = ledger.open().apply { reserve(capacity - 1) }
        try {
            val refused = assertFailsWith<TooManyRequestsException> { tuned.graph(everything) }
            assertEquals(1, refused.retryAfterSeconds)
            assertEquals(0L, ledger.waited, "wait 0 never queues")
            assertEquals(1L, ledger.refusals)
        } finally {
            holder.close()
        }
    }

    @Test
    fun `the catalog routes wait for room and answer 200 once a sibling read releases it`() = testApplication {
        appWithWait(10_000)
        val client = seededClient("cat-wait-route")
        client.createCatalogFile(componentFile(uniqueEntityName("wait-route"), namespace = uniqueNamespace("waitns")))
        val ledger = checkNotNull(app.attributes[ReadLedgerKey])
        for (path in listOf("/api/v1/files/graph", "/api/v1/files/errors")) {
            val waitedBefore = ledger.waited
            val holder = ledger.open().apply { reserve(READ_BUDGET_BYTES - 1) }
            coroutineScope {
                val response = async { client.get(path) }
                until { ledger.waited > waitedBefore }
                holder.close()
                assertEquals(HttpStatusCode.OK, response.await().status, path)
            }
        }
    }

    @Test
    fun `a wait that runs out answers 429 with Retry-After of one second`() = testApplication {
        appWithWait(1)
        val client = seededClient("cat-wait-429")
        client.createCatalogFile(componentFile(uniqueEntityName("wait-429"), namespace = uniqueNamespace("waitns")))
        val ledger = checkNotNull(app.attributes[ReadLedgerKey])
        val holder = ledger.open().apply { reserve(READ_BUDGET_BYTES - 1) }
        try {
            for (path in listOf("/api/v1/files/graph", "/api/v1/files/errors")) {
                val response = client.get(path)
                assertEquals(HttpStatusCode.TooManyRequests, response.status, path)
                assertEquals("1", response.headers[HttpHeaders.RetryAfter], path)
            }
        } finally {
            holder.close()
        }
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/files/graph").status)
    }

    @Test
    fun `the export route answers 429 at once even with a long wait configured`() = testApplication {
        appWithWait(10_000)
        val client = seededClient("cat-wait-export-route")
        client.createCatalogFile(componentFile(uniqueEntityName("wait-exp-route"), namespace = uniqueNamespace("waitns")))
        val ledger = checkNotNull(app.attributes[ReadLedgerKey])
        val waitedBefore = ledger.waited
        val holder = ledger.open().apply { reserve(READ_BUDGET_BYTES - 1) }
        try {
            val response = withTimeout(5_000) { client.get("/api/v1/files/export") }
            assertEquals(HttpStatusCode.TooManyRequests, response.status)
            assertEquals("1", response.headers[HttpHeaders.RetryAfter])
            assertEquals(waitedBefore, ledger.waited, "the export never queues")
        } finally {
            holder.close()
        }
    }

    @Test
    fun `an out-of-range setting refuses to start the application`() {
        for (bad in listOf("10001", "-1")) {
            testApplication {
                configureApp("catalogRead.waitMillis" to bad)
                assertStartupFails("catalogRead.waitMillis") { startApplication() }
            }
        }
        testApplication {
            configureApp("catalogRead.waitMillis" to "10000")
            startApplication()
        }
    }

    @Test
    fun `the wait is boot-checked between 0 and ten seconds`() {
        for (bad in listOf(-1L, 10_001L)) {
            assertFailsWith<IllegalArgumentException>("$bad") { TestCatalogFiles.tunedService(readWaitMillis = bad) }
        }
        TestCatalogFiles.tunedService(readWaitMillis = 10_000)
    }
}
