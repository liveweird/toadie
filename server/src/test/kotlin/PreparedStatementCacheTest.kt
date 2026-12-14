package ch.nokillswit

import ch.nokillswit.infra.db.DatabaseKey
import ch.nokillswit.infra.db.MAX_PREPARED_STATEMENT_CACHE_QUERIES
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The driver's per-connection prepared-statement cache is bounded (`postgres.preparedStatementCacheQueries`, `infra/db/Database.kt`,
 * `.claude/docs/persistence.md` "Prepared statements"): r2dbc-postgresql's own default is UNBOUNDED, so every request-shaped SQL text
 * would stay a named server-side prepared statement for the whole life of the pooled connection. Every case runs on a ONE-connection
 * pool, so `pg_prepared_statements` (per session) is the whole picture.
 */
class PreparedStatementCacheTest {
    /** [n] distinct parametrised texts (`SELECT ? + <i>`): each its own named statement in the driver's cache. */
    private suspend fun runDistinct(db: R2dbcDatabase, n: Int) = suspendTransaction(db) {
        repeat(n) { i ->
            TransactionManager.current().exec(
                "SELECT ? + $i /* distinct-$i */",
                listOf(IntegerColumnType() to i),
                StatementType.SELECT,
            ) { row -> row.get(0, Int::class.javaObjectType) }?.toList()
        }
    }

    /** Named prepared statements of the (single) pooled backend, read on the SAME connection the texts ran on. */
    private suspend fun prepared(db: R2dbcDatabase): List<String> = suspendTransaction(db) {
        TransactionManager.current().exec(
            "SELECT statement FROM pg_prepared_statements",
            emptyList(),
            StatementType.SELECT,
        ) { row -> checkNotNull(row.get(0, String::class.java)) }?.toList().orEmpty().filterNotNull()
    }

    private suspend fun ApplicationTestBuilder.startOnOneConnection(vararg overrides: Pair<String, String>) {
        configureApp(
            "postgres.pool.maxSize" to "1",
            "postgres.pool.initialSize" to "0",
            "postgres.pool.applicationName" to "pscache-${UUID.randomUUID()}",
            *overrides,
        )
        startApplication()
    }

    @Test
    fun `the cache holds at most the configured number of statements and evicts the eldest`() = testApplication {
        startOnOneConnection("postgres.preparedStatementCacheQueries" to "8")
        val db = application.attributes[DatabaseKey]
        runDistinct(db, 40)
        val held = prepared(db)
        assertTrue(held.size <= 8, "expected at most 8 named statements on the connection, found ${held.size}")
        assertTrue(held.size >= 7, "the cache is full, not empty: ${held.size}")
        // LRU: the newest texts survive, the eldest were closed.
        assertTrue(held.any { "distinct-39 " in it }, "the newest statement is cached")
        assertTrue(held.none { "distinct-0 " in it }, "the eldest statement was evicted")
    }

    @Test
    fun `a statement evicted from the cache is prepared again when it is re-executed`() = testApplication {
        startOnOneConnection("postgres.preparedStatementCacheQueries" to "2")
        val db = application.attributes[DatabaseKey]
        runDistinct(db, 6)
        assertTrue(prepared(db).none { "distinct-0 " in it }, "text 0 was evicted by the later ones")
        // Re-running text 0 (and the five after it) must succeed, and text 0 is cached again, being the newest but one.
        runDistinct(db, 6)
        val held = prepared(db)
        assertTrue(held.size <= 2, "still bounded: ${held.size}")
        assertTrue(held.any { "distinct-5 " in it }, "the newest text is cached again after the second pass")
        runDistinct(db, 1)
        assertTrue(prepared(db).any { "distinct-0 " in it }, "an evicted text is prepared again by its re-execution")
    }

    @Test
    fun `zero turns the cache off and nothing stays prepared`() = testApplication {
        startOnOneConnection("postgres.preparedStatementCacheQueries" to "0")
        val db = application.attributes[DatabaseKey]
        runDistinct(db, 10)
        assertEquals(emptyList(), prepared(db))
    }

    @Test
    fun `the shipped default is 1024 and a cache below it keeps every distinct text`() = testApplication {
        val shipped = ApplicationConfig("application.yaml").property("postgres.preparedStatementCacheQueries").getString()
        assertEquals("1024", shipped)
        startOnOneConnection()
        val db = application.attributes[DatabaseKey]
        runDistinct(db, 100)
        assertEquals(100, prepared(db).count { "distinct-" in it }, "100 texts fit under the default bound: none is evicted")
    }

    @Test
    fun `an out-of-range preparedStatementCacheQueries fails startup`() {
        for (bad in listOf("-1", "${MAX_PREPARED_STATEMENT_CACHE_QUERIES + 1}")) {
            testApplication {
                configureApp("postgres.preparedStatementCacheQueries" to bad)
                assertStartupFails("postgres.preparedStatementCacheQueries") { startApplication() }
            }
        }
    }
}
