package ch.nokillswit

import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** The statements one plan test runs between its seed and its rollback. */
internal class PlanSession(val tx: R2dbcTransaction) {
    /** The `EXPLAIN` text of [sql] (a statement whose placeholders are already bound to literals), one plan line per row. */
    suspend fun explain(sql: String): String =
        tx.exec("EXPLAIN $sql", explicitStatementType = StatementType.SELECT) { it.get(0, String::class.java).orEmpty() }
            ?.toList().orEmpty().filterNotNull().joinToString("\n")

    /**
     * Tells the planner these tables are fully VACUUMed (every page all-visible), as autovacuum keeps a live table: the plan test's
     * container has no autovacuum and `ANALYZE` does not set the visibility map, so without this an index-only scan is costed as if every
     * entry needed a heap fetch. Rolled back with the rest of the plan transaction. It gives the BEST case (index-only scans, no sort); a
     * plan test that also wants the realistic floor EXPLAINs once more without it.
     */
    suspend fun markVacuumed(vararg tables: String) = tables.forEach {
        tx.exec("UPDATE pg_class SET relallvisible = relpages WHERE oid = '$it'::regclass")
    }

    /** A single integer cell, for ids the seed created. */
    suspend fun int(sql: String): Int =
        tx.exec(sql, explicitStatementType = StatementType.SELECT) { it.get(0, Int::class.javaObjectType) }
            ?.toList().orEmpty().filterNotNull().single()
}

/**
 * The class-level fixture of a `*SqlPlanTest` (call it from a `@BeforeClass`): the class's PostgreSQL container starts, Flyway migrates it
 * and the seed admin and reference targets exist. That is about ten seconds of work every class pays once (`planTest` forks one JVM and one
 * container per class), so it must not be charged to whichever testcase JUnit happens to run first. Each test's own `testApplication`
 * then boots against the already-migrated database in a fraction of a second.
 */
internal fun startPlanTestFixture() = testApplication { usePostgresTestcontainer() }

private class RollBackAfterPlan : RuntimeException()

/**
 * The one way a PostgreSQL plan-shape test reads a plan (`*SqlPlanTest` only: no other test file contains an `EXPLAIN`). The suite
 * shares ONE database, so a plan read over whatever other tests left in it, or over statistics a differently-timed autovacuum or an
 * `ANALYZE` in a SEPARATE transaction happened to leave, is a flaky plan. Everything therefore happens in ONE transaction that is
 * rolled back at the end:
 *
 * 1. [seed] writes the skewed data the plan is about, from rows the test created itself (never `SELECT ... FROM entities LIMIT n`), with
 *    foreign-key triggers off (`session_replication_role = replica`: bulk seeds are consistent by construction, the checks only cost time);
 * 2. `SET LOCAL default_statistics_target = 10000`, so every `ANALYZE` samples the tables completely and three runs over the same data
 *    produce identical statistics (the default target samples at random and gives a different plan input per run);
 * 3. `ANALYZE` of each of [analyze] (every table the statement reads, named by the caller);
 * 4. [explain] runs its `EXPLAIN`s (and any `SET LOCAL` the test needs for its shape pin) and returns what the assertions read.
 *
 * [seed]'s result is handed to [explain] (the ids it created). Nothing is committed; the transaction is thrown away after [explain].
 */
internal suspend fun <S, R> explainOverSeededData(
    analyze: List<String>,
    seed: suspend R2dbcTransaction.() -> S,
    explain: suspend PlanSession.(S) -> R,
): R {
    var result: Result<R>? = null
    try {
        suspendTransaction(sharedDatabaseForTests()) {
            val tx = TransactionManager.current()
            result = runCatching {
                // The seed is generated consistent, and its foreign-key triggers are most of what a 100,000-row `INSERT` costs: skipped
                // for the seed only (the container's role is its superuser); the plan, indexes and statistics do not depend on them.
                tx.exec("SET LOCAL session_replication_role = replica")
                val seeded = tx.seed()
                tx.exec("SET LOCAL session_replication_role = DEFAULT")
                tx.exec("SET LOCAL default_statistics_target = 10000")
                analyze.forEach { tx.exec("ANALYZE $it") }
                PlanSession(tx).explain(seeded)
            }
            throw RollBackAfterPlan()
        }
    } catch (_: RollBackAfterPlan) {
        // Expected: the plan is read, the data goes.
    }
    return checkNotNull(result) { "the plan transaction never ran" }.getOrThrow()
}

/** [sql] with each `?` replaced, in order, by one of [literals]; fails when the counts differ, so a changed statement is noticed. */
internal fun bindPlanLiterals(sql: String, vararg literals: String): String {
    val rest = ArrayDeque(literals.toList())
    val bound = sql.map { if (it == '?') rest.removeFirstOrNull() ?: error("more placeholders than literals in: $sql") else it.toString() }
        .joinToString("")
    check(rest.isEmpty()) { "unused literals: $rest" }
    return bound
}
