package ch.nokillswit.infra.db

import io.r2dbc.spi.IsolationLevel
import kotlinx.coroutines.CancellationException
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * Runs [block] inside a READ COMMITTED transaction after executing every one of
 * [lockStatements], in the order given — the cooperating-writer table-lock protocol shared by
 * `BlueprintService` (V27), `TagCategoryService` (V11), and `EntityService` (V28); see
 * `.claude/docs/persistence.md`. READ COMMITTED is explicit so a writer that waited on a lock
 * sees the prior writer's committed rows before deciding.
 *
 * **Order matters.** When a caller passes more than one lock statement it MUST list them in the
 * fixed global order its own deadlock-free protocol requires — e.g. `blueprints` before
 * `entities` (V27 before V28, "Entity targets under concurrency (V28)" in
 * `.claude/docs/persistence.md`). This helper only executes the statements in the order it
 * receives them; it does not choose, validate, or reorder that order itself.
 */
suspend fun <T> lockingTransaction(
    database: R2dbcDatabase,
    vararg lockStatements: String,
    block: suspend R2dbcTransaction.() -> T,
): T = suspendTransaction(database, transactionIsolation = IsolationLevel.READ_COMMITTED) {
    lockStatements.forEach { exec(it) }
    block()
}

/**
 * Runs [transaction] (a [lockingTransaction]) and then calls [wake], the "a write committed" hook (the conformance reconciler's
 * wake, null while the feature is off: then this is just [transaction]). It runs AFTER the transaction, never inside it, and is never
 * awaited. A refusal (a domain exception) rolled back and wakes nothing; a result for which [wroteNothing] holds (a 404 answered as
 * `affected = 0`) wakes nothing; a [CancellationException] wakes too, because the cancellation can arrive after the commit (the caller
 * went away, the row is written) and a spurious wake is harmless. [wake] must not throw or block.
 */
suspend fun <T> wakeAfterCommit(wake: (() -> Unit)?, wroteNothing: (T) -> Boolean, transaction: suspend () -> T): T {
    if (wake == null) return transaction()
    val result = try {
        transaction()
    } catch (e: CancellationException) {
        wake()
        throw e
    }
    if (!wroteNothing(result)) wake()
    return result
}
