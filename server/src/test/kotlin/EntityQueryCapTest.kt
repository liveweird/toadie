package ch.nokillswit

import ch.nokillswit.entityquery.MAX_SAVED_ENTITY_QUERIES_PER_USER
import ch.nokillswit.entityquery.SavedEntityQuery
import ch.nokillswit.entityquery.SavedEntityQueryList
import ch.nokillswit.entityquery.SavedEntityQueryRequest
import ch.nokillswit.entityquery.SavedEntityQueryVisibility
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * The per-user cap on ACTIVE saved entity queries (2.67.0, `MAX_SAVED_ENTITY_QUERIES_PER_USER` = 100): the 101st create is a plain `400`
 * naming the limit, a soft delete frees a place, another user is unaffected, a user already above the cap keeps (and may edit and delete)
 * their queries, and two parallel creates at 99 give exactly one `201` and one `400` — the count and the insert are one atomic step under
 * the table lock (`persistence.md` "V60"). Each test seeds its own user and rows (raw inserts past the API where it needs 99), so no
 * assertion depends on other suites' state; every row is soft-deleted in `finally`.
 */
class EntityQueryCapTest {
    private val cap = MAX_SAVED_ENTITY_QUERIES_PER_USER

    private fun eqName() = "eqcap-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun HttpClient.create(name: String = eqName()): HttpResponse =
        postJson(
            "/api/v1/entity-queries",
            SavedEntityQueryRequest(name = name, visibility = SavedEntityQueryVisibility.PRIVATE, query = "MATCH (a) RETURN a"),
        )

    private suspend fun HttpClient.mine(): List<SavedEntityQuery> = get("/api/v1/entity-queries").body<SavedEntityQueryList>().items

    /** A user and their logged-in client; the rows [insertFor] adds belong to [userId]. */
    private class Caller(val userId: UInt, val client: HttpClient)

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.caller(prefix: String): Caller {
        val email = uniqueEmail(prefix)
        val id = TestUsers.seed(email = email, password = "pw", role = UserRole.USER)
        return Caller(id, authedClient(email, "pw"))
    }

    @Test
    fun `the 101st active saved query is a 400 naming the limit, a delete frees a place, another user is unaffected`() = testApplication {
        usePostgresTestcontainer()
        val owner = caller("eqcap")
        val other = caller("eqcapother")
        val ids = mutableListOf<UInt>()
        try {
            ids += TestSavedEntityQueries.insertFor(owner.userId, cap - 1, eqName())
            val last = owner.client.create()
            assertEquals(HttpStatusCode.Created, last.status, "the 100th is still allowed")
            ids += last.body<SavedEntityQuery>().id

            val refused = owner.client.create()
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            val problem = refused.body<ProblemDetail>()
            assertTrue("$cap" in problem.detail.orEmpty(), "the message names the limit")
            assertEquals("urn:toadie:saved-query-limit", problem.type, "the cap has its own problem type")
            assertEquals(cap, owner.client.mine().count { it.createdBy == owner.userId }, "the refused create stored nothing")

            // Another user has their own allowance.
            val theirs = other.client.create()
            assertEquals(HttpStatusCode.Created, theirs.status)
            ids += theirs.body<SavedEntityQuery>().id

            // A soft delete frees one place, and only one.
            assertEquals(HttpStatusCode.NoContent, owner.client.delete("/api/v1/entity-queries/${ids.first()}").status)
            val again = owner.client.create()
            assertEquals(HttpStatusCode.Created, again.status)
            ids += again.body<SavedEntityQuery>().id
            assertEquals(HttpStatusCode.BadRequest, owner.client.create().status)
        } finally {
            TestSavedEntityQueries.remove(*ids.toUIntArray())
        }
    }

    @Test
    fun `at the cap a duplicate name is still a 409, and any other plain 400 keeps the default type`() = testApplication {
        usePostgresTestcontainer()
        val owner = caller("eqcapdup")
        val ids = mutableListOf<UInt>()
        try {
            val prefix = eqName()
            ids += TestSavedEntityQueries.insertFor(owner.userId, cap, prefix)
            // The caller's own active name, in another letter case: the 409 wins over the cap.
            val clash = owner.client.create("${prefix.uppercase()}-0")
            assertEquals(HttpStatusCode.Conflict, clash.status)
            // A fresh name at the cap is the typed limit refusal.
            assertEquals("urn:toadie:saved-query-limit", owner.client.create().body<ProblemDetail>().type)
            // Another user's name does not count as the caller's own: still the limit.
            val other = caller("eqcapdupother")
            val theirs = other.client.create("${prefix}-0")
            assertEquals(HttpStatusCode.Created, theirs.status)
            ids += theirs.body<SavedEntityQuery>().id
            // A request that is malformed for another reason is a plain 400, whatever the count.
            val blank = owner.client.postJson(
                "/api/v1/entity-queries",
                SavedEntityQueryRequest(name = eqName(), visibility = SavedEntityQueryVisibility.PRIVATE, query = "   "),
            )
            assertEquals(HttpStatusCode.BadRequest, blank.status)
            assertEquals("about:blank", blank.body<ProblemDetail>().type)
        } finally {
            TestSavedEntityQueries.remove(*ids.toUIntArray())
        }
    }

    @Test
    fun `a user already above the cap keeps every query and can still edit and delete them, but not create`() = testApplication {
        usePostgresTestcontainer()
        val owner = caller("eqcapover")
        val ids = mutableListOf<UInt>()
        try {
            ids += TestSavedEntityQueries.insertFor(owner.userId, cap + 5, eqName())
            assertEquals(cap + 5, owner.client.mine().count { it.createdBy == owner.userId }, "nothing was trimmed")
            assertEquals(HttpStatusCode.BadRequest, owner.client.create().status)

            val edited = SavedEntityQueryRequest(
                name = eqName(),
                visibility = SavedEntityQueryVisibility.PUBLIC,
                query = "MATCH (b) RETURN b",
            )
            assertEquals(HttpStatusCode.NoContent, owner.client.putJson("/api/v1/entity-queries/${ids[0]}", edited).status)
            assertEquals(HttpStatusCode.NoContent, owner.client.delete("/api/v1/entity-queries/${ids[1]}").status)
            // Still above the cap after one delete: still refused; below it after enough deletes: allowed again.
            assertEquals(HttpStatusCode.BadRequest, owner.client.create().status)
            for (id in ids.drop(2).take(5)) {
                assertEquals(HttpStatusCode.NoContent, owner.client.delete("/api/v1/entity-queries/$id").status)
            }
            val allowed = owner.client.create()
            assertEquals(HttpStatusCode.Created, allowed.status)
            ids += allowed.body<SavedEntityQuery>().id
        } finally {
            TestSavedEntityQueries.remove(*ids.toUIntArray())
        }
    }

    @Test
    fun `two parallel creates at 99 give exactly one success and one refusal`() = testApplication {
        usePostgresTestcontainer()
        val owner = caller("eqcaprace")
        val ids = mutableListOf<UInt>()
        try {
            ids += TestSavedEntityQueries.insertFor(owner.userId, cap - 1, eqName())
            val responses = coroutineScope {
                // Both contenders queue behind the barrier's table lock, then are released together: without the lock around the count
                // both would read 99 and both insert.
                val barrier = WriteBarrier.acquire()
                val a = async { owner.client.create() }
                val b = async { owner.client.create() }
                try {
                    barrier.awaitWriters(2)
                } finally {
                    barrier.release()
                }
                withTimeout(15_000) { listOf(a.await(), b.await()) }
            }
            assertEquals(
                listOf(HttpStatusCode.Created, HttpStatusCode.BadRequest),
                responses.map { it.status }.sortedBy { it.value },
            )
            ids += responses.single { it.status == HttpStatusCode.Created }.body<SavedEntityQuery>().id
            assertEquals(cap, owner.client.mine().count { it.createdBy == owner.userId })
        } finally {
            TestSavedEntityQueries.remove(*ids.toUIntArray())
        }
    }

    /** Holds `LOCK TABLE entity_queries IN SHARE MODE` so both contenders queue behind one barrier (`EntityQueryCheckFlagTest`'s idiom). */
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
}
