package ch.nokillswit

import ch.nokillswit.entityquery.MAX_ERROR_CHECKS
import ch.nokillswit.entityquery.SavedEntityQuery
import ch.nokillswit.entityquery.SavedEntityQueryCheckRequest
import ch.nokillswit.entityquery.SavedEntityQueryList
import ch.nokillswit.entityquery.SavedEntityQueryRequest
import ch.nokillswit.entityquery.SavedEntityQueryVisibility
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The ADMIN check flag on saved entity queries (V60, 2.46.0 — `PUT /api/v1/entity-queries/{id}/check`):
 * the guard order (403 before 400 before 404 before 409), idempotence without an audit, an ADMIN
 * marking a FOREIGN public row, the 10-check cap and its concurrent boundary. The clear-on-write
 * rules of the creator's PUT/DELETE live in [SavedEntityQueryTest]; the Errors report that
 * evaluates checks in `EntityErrorsQueryChecksTest`. Fixtures are unique `eqc-<uuid8>` rows
 * soft-deleted in `finally` (which also clears their flag), and no assertion depends on other
 * suites' registry state.
 */
class EntityQueryCheckFlagTest {

    private fun eqName() = "eqc-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun HttpClient.create(
        visibility: SavedEntityQueryVisibility = SavedEntityQueryVisibility.PUBLIC,
        query: String = "MATCH (a) RETURN a",
    ): SavedEntityQuery = postJson(
        "/api/v1/entity-queries",
        SavedEntityQueryRequest(name = eqName(), visibility = visibility, query = query),
    ).body()

    /** A mark carries the `updatedAt` the admin reviewed — here the row's current one (0 when it is not visible, so the 404 rules show). */
    private suspend fun HttpClient.setCheck(id: UInt, check: Boolean): HttpResponse =
        setCheck(id, check, if (check) read(id)?.updatedAt ?: 0L else null)

    private suspend fun HttpClient.setCheck(id: UInt, check: Boolean, expectedUpdatedAt: Long?): HttpResponse =
        putJson("/api/v1/entity-queries/$id/check", SavedEntityQueryCheckRequest(check, expectedUpdatedAt))

    private suspend fun HttpClient.read(id: UInt): SavedEntityQuery? =
        get("/api/v1/entity-queries").body<SavedEntityQueryList>().items.firstOrNull { it.id == id }

    private suspend fun activeCheckCount() = TestSavedEntityQueries.rawRows().count { it.isCheck && !it.markedAsDeleted }

    @Test
    fun `unauthenticated requests are 401`() = testApplication {
        usePostgresTestcontainer()
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().put("/api/v1/entity-queries/1/check").status)
    }

    @Test
    fun `a non-admin is 403 before the body or the id is looked at`() = testApplication {
        usePostgresTestcontainer()
        val user = seededClient("eqcuser")
        val ids = mutableListOf<UInt>()
        try {
            val own = user.create().also { ids += it.id }
            // Unknown id, own PUBLIC row, malformed body, and a private row: all the same 403.
            assertEquals(HttpStatusCode.Forbidden, user.setCheck(999_999_999u, true).status)
            assertEquals(HttpStatusCode.Forbidden, user.setCheck(own.id, true).status)
            val malformed = user.put("/api/v1/entity-queries/${own.id}/check") {
                contentType(ContentType.Application.Json)
                setBody("{\"check\": \"maybe\"}")
            }
            assertEquals(HttpStatusCode.Forbidden, malformed.status)
            assertFalse(user.read(own.id)!!.check)
        } finally {
            TestSavedEntityQueries.remove(*ids.toUIntArray())
        }
    }

    @Test
    fun `an admin gets 400 for a malformed body, 404 for unknown, deleted and foreign private rows, 409 for a private row`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("eqcadmin", UserRole.ADMIN)
            val other = seededClient("eqcother")
            val ids = mutableListOf<UInt>()
            try {
                val someone = other.create().also { ids += it.id }
                val foreignPrivate = other.create(SavedEntityQueryVisibility.PRIVATE).also { ids += it.id }
                val deleted = other.create().also { ids += it.id }
                assertEquals(HttpStatusCode.NoContent, other.delete("/api/v1/entity-queries/${deleted.id}").status)
                val own = admin.create(SavedEntityQueryVisibility.PRIVATE).also { ids += it.id }

                val malformed = admin.put("/api/v1/entity-queries/${someone.id}/check") {
                    contentType(ContentType.Application.Json)
                    setBody("{\"check\": \"maybe\"}")
                }
                assertEquals(HttpStatusCode.BadRequest, malformed.status)
                val missing = admin.put("/api/v1/entity-queries/${someone.id}/check") {
                    contentType(ContentType.Application.Json)
                    setBody("{}")
                }
                assertEquals(HttpStatusCode.BadRequest, missing.status)
                // A mark without the `expectedUpdatedAt` it reviewed is a 400 before the id is even looked up (SA-M1).
                val unbound = admin.setCheck(someone.id, true, expectedUpdatedAt = null)
                assertEquals(HttpStatusCode.BadRequest, unbound.status)
                assertTrue(unbound.body<ProblemDetail>().detail!!.contains("expectedUpdatedAt"))
                assertEquals(HttpStatusCode.BadRequest, admin.setCheck(999_999_999u, true, expectedUpdatedAt = null).status)
                assertFalse(admin.read(someone.id)!!.check)

                assertEquals(HttpStatusCode.NotFound, admin.setCheck(999_999_999u, true).status)
                assertEquals(HttpStatusCode.NotFound, admin.setCheck(deleted.id, true).status)
                // Another user's PRIVATE row is invisible to an admin too: 404, not 409.
                assertEquals(HttpStatusCode.NotFound, admin.setCheck(foreignPrivate.id, true).status)

                assertEquals(HttpStatusCode.Conflict, admin.setCheck(own.id, true).status)
                // Clearing a flag a PRIVATE row can never carry is a no-op, not a refusal.
                assertEquals(HttpStatusCode.NoContent, admin.setCheck(own.id, false).status)
                assertFalse(admin.read(own.id)!!.check)
            } finally {
                TestSavedEntityQueries.remove(*ids.toUIntArray())
            }
        }

    @Test
    fun `an admin marks a foreign public row, a repeat is idempotent without an audit, and unmarking audits`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("eqcmark", UserRole.ADMIN)
            val owner = seededClient("eqcowner")
            val ids = mutableListOf<UInt>()
            try {
                withAuditCapture { capture ->
                    val row = owner.create().also { ids += it.id }
                    assertFalse(row.check)

                    assertEquals(HttpStatusCode.NoContent, admin.setCheck(row.id, true).status)
                    // The flag shows in every reader's list, the creator's included.
                    assertTrue(owner.read(row.id)!!.check)
                    val marked = capture.awaitEvent { it.message == "entity_query.check_changed" }
                    assertNotNull(marked, "a real change must audit")
                    assertTrue(marked.hasKeyValue("entityQueryId", row.id.toLong()))
                    assertTrue(marked.hasKeyValue("check", true))
                    assertTrue(marked.hasKeyValue("updatedAt", row.updatedAt), "the audit line names the text version that was marked")
                    assertTrue(marked.keyValuePairs?.any { it.key == "byUserId" } == true)

                    assertEquals(HttpStatusCode.NoContent, admin.setCheck(row.id, true).status)
                    assertEquals(
                        1,
                        capture.events.count {
                            it.message == "entity_query.check_changed" && it.hasKeyValue("entityQueryId", row.id.toLong())
                        },
                        "an idempotent repeat must not audit",
                    )

                    assertEquals(HttpStatusCode.NoContent, admin.setCheck(row.id, false).status)
                    assertFalse(owner.read(row.id)!!.check)
                    assertNotNull(capture.awaitEvent { it.message == "entity_query.check_changed" && it.hasKeyValue("check", false) })

                    val before = capture.events.count { it.message == "entity_query.check_changed" }
                    assertEquals(HttpStatusCode.NoContent, admin.setCheck(row.id, false).status)
                    assertEquals(before, capture.events.count { it.message == "entity_query.check_changed" })
                }
            } finally {
                TestSavedEntityQueries.remove(*ids.toUIntArray())
            }
        }

    @Test
    fun `the registry is capped, a repeat at the cap is still idempotent, and unmarking frees a slot`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("eqccap", UserRole.ADMIN)
        val ids = mutableListOf<UInt>()
        try {
            // Fill only the free slots with this test's own rows (a leftover mark elsewhere just means fewer).
            repeat(MAX_ERROR_CHECKS - activeCheckCount()) {
                val row = admin.create().also { ids += it.id }
                assertEquals(HttpStatusCode.NoContent, admin.setCheck(row.id, true).status)
            }
            assertEquals(MAX_ERROR_CHECKS, activeCheckCount())
            val over = admin.create().also { ids += it.id }
            val refused = admin.setCheck(over.id, true)
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertTrue(refused.body<ProblemDetail>().detail!!.contains("registry is full"))
            assertFalse(admin.read(over.id)!!.check)

            // Re-marking a row that already is a check never trips the cap.
            val alreadyMarked = ids.first { id -> admin.read(id)!!.check }
            assertEquals(HttpStatusCode.NoContent, admin.setCheck(alreadyMarked, true).status)

            assertEquals(HttpStatusCode.NoContent, admin.setCheck(alreadyMarked, false).status)
            assertEquals(HttpStatusCode.NoContent, admin.setCheck(over.id, true).status)
            assertTrue(admin.read(over.id)!!.check)
        } finally {
            TestSavedEntityQueries.remove(*ids.toUIntArray())
        }
    }

    @Test
    fun `a mark of a row edited after the admin reviewed it is a typed 409 and leaves the flag alone`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("eqcstale", UserRole.ADMIN)
        val owner = seededClient("eqcstaleo")
        val ids = mutableListOf<UInt>()
        try {
            val row = owner.create().also { ids += it.id }
            // The creator swaps the text after the admin read the row.
            assertEquals(
                HttpStatusCode.NoContent,
                owner.putJson(
                    "/api/v1/entity-queries/${row.id}",
                    SavedEntityQueryRequest(row.name, SavedEntityQueryVisibility.PUBLIC, "MATCH (b) RETURN b"),
                ).status,
            )
            val stale = admin.setCheck(row.id, true, expectedUpdatedAt = row.updatedAt)
            assertEquals(HttpStatusCode.Conflict, stale.status)
            assertEquals("urn:toadie:entity-query-changed", stale.body<ProblemDetail>().type)
            assertFalse(admin.read(row.id)!!.check)

            // Re-reading and marking the version now stored goes through; two edits in one millisecond still differ.
            val current = admin.read(row.id)!!
            assertTrue(current.updatedAt > row.updatedAt, "an edit always advances updatedAt")
            assertEquals(HttpStatusCode.NoContent, admin.setCheck(row.id, true, expectedUpdatedAt = current.updatedAt).status)
            assertTrue(admin.read(row.id)!!.check)
            // An idempotent repeat is never refused for a stale expectation; clearing needs none.
            assertEquals(HttpStatusCode.NoContent, admin.setCheck(row.id, true, expectedUpdatedAt = 1L).status)
            assertEquals(HttpStatusCode.NoContent, admin.setCheck(row.id, false, expectedUpdatedAt = null).status)
        } finally {
            TestSavedEntityQueries.remove(*ids.toUIntArray())
        }
    }

    /** Holds `LOCK TABLE entity_queries IN SHARE MODE` so both contenders queue behind one barrier (the `LabelConcurrencyTest` idiom). */
    private class WriteBarrier private constructor(private val holder: Connection, private val observer: Connection) {
        private var released = false

        suspend fun awaitWriters(count: Int) {
            withTimeout(15_000) { while (waitingWriters() != count) delay(25) }
        }

        private suspend fun waitingWriters(): Int = withContext(Dispatchers.IO) {
            observer.prepareStatement(
                "SELECT COUNT(*) FROM pg_locks WHERE relation = 'entity_queries'::regclass " +
                    "AND mode IN ('ShareRowExclusiveLock', 'RowExclusiveLock') AND NOT granted",
            ).use { statement ->
                statement.executeQuery().use { rows ->
                    check(rows.next())
                    rows.getInt(1)
                }
            }
        }

        suspend fun release() {
            if (released) return
            released = true
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    holder.commit()
                } finally {
                    holder.close()
                    observer.close()
                }
            }
        }

        companion object {
            suspend fun acquire(): WriteBarrier = withContext(NonCancellable + Dispatchers.IO) {
                fun open(): Connection =
                    DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password)
                val holder = open().apply { autoCommit = false }
                holder.createStatement().use { it.execute("LOCK TABLE entity_queries IN SHARE MODE") }
                WriteBarrier(holder, open())
            }
        }
    }

    @Test
    fun `two concurrent marks at one slot below the cap mark exactly one`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("eqcrace", UserRole.ADMIN)
        val ids = mutableListOf<UInt>()
        try {
            check(activeCheckCount() < MAX_ERROR_CHECKS - 1) { "check fixtures leaked into the shared registry" }
            repeat(MAX_ERROR_CHECKS - 1 - activeCheckCount()) {
                val row = admin.create().also { ids += it.id }
                assertEquals(HttpStatusCode.NoContent, admin.setCheck(row.id, true).status)
            }
            val first = admin.create().also { ids += it.id }
            val second = admin.create().also { ids += it.id }
            val responses = coroutineScope {
                val barrier = WriteBarrier.acquire()
                val a = async { admin.setCheck(first.id, true) }
                val b = async { admin.setCheck(second.id, true) }
                try {
                    barrier.awaitWriters(2)
                } finally {
                    barrier.release()
                }
                withTimeout(15_000) { listOf(a.await(), b.await()) }
            }
            assertEquals(
                listOf(HttpStatusCode.NoContent, HttpStatusCode.BadRequest),
                responses.map { it.status }.sortedBy { it.value },
            )
            assertEquals(MAX_ERROR_CHECKS, activeCheckCount())
        } finally {
            TestSavedEntityQueries.remove(*ids.toUIntArray())
        }
    }

    /**
     * Races the ADMIN mark against [creatorWrite] on one row, mark first in the lock queue behind one barrier. Under the old order (the
     * creator's row lock, then its UPDATE against the mark's table lock) this exact interleaving was a `40P01` deadlock and a `500`.
     */
    private suspend fun raceMarkAgainst(
        admin: HttpClient,
        row: SavedEntityQuery,
        creatorWrite: suspend () -> HttpResponse,
    ): Pair<HttpResponse, HttpResponse> = coroutineScope {
        val barrier = WriteBarrier.acquire()
        val mark = async { admin.setCheck(row.id, true, expectedUpdatedAt = row.updatedAt) }
        val write = async(start = CoroutineStart.LAZY) { creatorWrite() }
        try {
            barrier.awaitWriters(1)
            write.start()
            barrier.awaitWriters(2)
        } finally {
            barrier.release()
        }
        withTimeout(15_000) { mark.await() to write.await() }
    }

    @Test
    fun `a mark racing the creator's PUT on one row deadlocks neither side`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("eqcracep", UserRole.ADMIN)
        val owner = seededClient("eqcraceo")
        val ids = mutableListOf<UInt>()
        try {
            val row = owner.create().also { ids += it.id }
            val (mark, put) = raceMarkAgainst(admin, row) {
                // Same name and text: the flag survives it.
                owner.putJson(
                    "/api/v1/entity-queries/${row.id}",
                    SavedEntityQueryRequest(row.name, SavedEntityQueryVisibility.PUBLIC, row.query),
                )
            }
            assertEquals(HttpStatusCode.NoContent, mark.status)
            assertEquals(HttpStatusCode.NoContent, put.status)
            assertTrue(admin.read(row.id)!!.check)
        } finally {
            TestSavedEntityQueries.remove(*ids.toUIntArray())
        }
    }

    @Test
    fun `a mark racing the creator's DELETE on one row deadlocks neither side`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("eqcraced", UserRole.ADMIN)
        val owner = seededClient("eqcraceq")
        val ids = mutableListOf<UInt>()
        try {
            val row = owner.create().also { ids += it.id }
            val (mark, delete) = raceMarkAgainst(admin, row) { owner.delete("/api/v1/entity-queries/${row.id}") }
            assertEquals(HttpStatusCode.NoContent, mark.status)
            assertEquals(HttpStatusCode.NoContent, delete.status)
            val raw = TestSavedEntityQueries.rawRows().single { it.id == row.id }
            assertTrue(raw.markedAsDeleted)
            assertFalse(raw.isCheck, "a deleted row never keeps its flag")
        } finally {
            TestSavedEntityQueries.remove(*ids.toUIntArray())
        }
    }
}
