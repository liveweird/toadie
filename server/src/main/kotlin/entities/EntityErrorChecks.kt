package ch.nokillswit.entities

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.entityquery.EntityQueryInvalidException
import ch.nokillswit.entityquery.MAX_ERROR_CHECKS
import ch.nokillswit.entityquery.Query
import ch.nokillswit.entityquery.QueryBudgetExceeded
import ch.nokillswit.entityquery.QueryDiagnostic
import ch.nokillswit.entityquery.QueryDiagnosticCodes
import ch.nokillswit.entityquery.SavedEntityQueryService
import ch.nokillswit.entityquery.VariableSlots
import ch.nokillswit.entityquery.conformanceReads
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.db.currentOntologyRevision
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex

/**
 * Check queries on the Port Errors report (2.46.0 — `.claude/docs/port-data-model.md` "Check queries",
 * the flag's own rules in `.claude/docs/entity-query-language.md` "Check queries"): an ADMIN-marked PUBLIC
 * saved entity query is EVALUATED, and every entity it returns becomes a [CHECK_MATCHED] finding (field =
 * the check's name) on that entity's row. A port of the conformance scope reads, not a new mechanism:
 * [withScopeWorkspace] (one `entity-query` permit, one ledger reservation, one snapshot), a fresh
 * [evaluateScope] budget per check, and the reconciler's wall-clock loop (the first check always runs; once
 * [ERROR_CHECKS_PHASE_BUDGET_MILLIS] have passed no further check is started).
 *
 * The evaluation NEVER fails the report: every refusal is a diagnostic on the check's own saved-query row,
 * and a check whose text no longer parses or validates adds nothing here (the saved-query pass already
 * reports it). It runs BEFORE the report's own read, never inside that read's reservation, so the two
 * ledger reservations are never held together by one request.
 */
internal const val ERROR_CHECKS_PHASE_BUDGET_MILLIS = 5_000L

/** A check returning more entities than this is "too broad": its row says so and no entity row is added. */
internal const val MAX_CHECK_ENTITIES = 1_000

/** One active check — the saved query's id, name and text, and the `updatedAt` its text version is known by (the cache key). */
internal class ErrorCheck(val id: UInt, val name: String, val query: String, val updatedAt: Long = 0)

/** [loadErrorChecks]'s answer: the active [checks] and the V39 ontology [revision] read BEFORE evaluating them (0 with no checks). */
internal class ErrorCheckSet(val checks: List<ErrorCheck>, val revision: Long)

/** What evaluating one check came to. */
internal sealed interface ErrorCheckOutcome {
    /** The check ran: these active entity ids are its result (never more than [MAX_CHECK_ENTITIES]). */
    class Matched(val entityIds: Set<UInt>) : ErrorCheckOutcome

    /** The check was refused or not evaluated: these diagnostics ride its own saved-query row. */
    class Refused(val diagnostics: List<QueryDiagnostic>) : ErrorCheckOutcome

    /** Its text no longer parses or validates: nothing is added here, the saved-query pass reports it. */
    data object Skipped : ErrorCheckOutcome
}

/**
 * The active checks, `ORDER BY id LIMIT` [MAX_ERROR_CHECKS] — the report never evaluates more, whatever the table holds — with the
 * ontology revision read in the same transaction and strictly BEFORE any evaluation, so a result computed from a newer snapshot is
 * only ever filed under an older revision (a later request then re-evaluates: conservative, never stale).
 */
internal suspend fun EntityService.loadErrorChecks(): ErrorCheckSet = suspendTransaction(database) {
    val queries = SavedEntityQueryService.EntityQueries
    val checks = queries.selectAll()
        .where { (queries.isCheck eq true) and (queries.markedAsDeleted eq false) }
        .orderBy(queries.id to SortOrder.ASC)
        .limit(MAX_ERROR_CHECKS)
        .map { ErrorCheck(it[queries.id].value, it[queries.name], it[queries.query], it[queries.updatedAt]) }
        .toList()
    ErrorCheckSet(checks, if (checks.isEmpty()) 0 else currentOntologyRevision())
}

/**
 * The Errors report's check results, shared between requests (SA-M2). Evaluating a check set loads the whole workspace under a
 * permit and a ledger reservation, so every Errors request re-doing it was an uncached whole-workspace read per request. The
 * outcomes are a pure function of (the checks' ids and `updatedAt`, the workspace), and the V39 ontology revision bumps on EVERY
 * committed entity, blueprint and HIERARCHY-dictionary write — the one signal that covers every input of a query — so the
 * key is exactly that pair. [ttlNanos] is an additional ceiling on how long an entry is served at all (the staleness bound for
 * anything the counter does not see); a result holding a [QueryDiagnosticCodes.CHECK_NOT_EVALUATED] refusal (permit, ledger
 * contention, the phase budget — transient by nature) is never stored. ONE evaluation runs at a time: concurrent callers queue on
 * [lock] and, once it is their turn, find the result the first one stored (single-flight). A cancelled evaluation stores nothing.
 * Since 2.49.0 a caller may bound its place in that queue by its request's [ReadWait] (over the shared workspace an evaluation can wait
 * for a build, so an unbounded queue would outlast every request's deadline): one that does not get the lock in time answers
 * [QueryDiagnosticCodes.CHECK_NOT_EVALUATED] for every check, evaluates nothing and stores nothing.
 */
internal class ErrorChecksCache(private val clock: () -> Long, private val ttlNanos: Long = ERROR_CHECKS_CACHE_TTL_NANOS) {
    private class Entry(val key: String, val storedAt: Long, val outcomes: Map<UInt, ErrorCheckOutcome>)

    private val lock = Mutex()
    private var entry: Entry? = null

    /** How many evaluations this cache ran (a test seam: N concurrent reports share one). */
    internal val evaluations = AtomicLong(0)

    /** The outcomes of [set]: the stored ones, or [evaluate]'s. [lockWait] null queues without a deadline (the 2.48.0 single-flight). */
    suspend fun outcomes(
        set: ErrorCheckSet,
        lockWait: ReadWait? = null,
        evaluate: suspend () -> Map<UInt, ErrorCheckOutcome>,
    ): Map<UInt, ErrorCheckOutcome> {
        val key = "${set.revision}|" + set.checks.joinToString(",") { "${it.id}:${it.updatedAt}" }
        if (!acquire(lockWait)) {
            return set.checks.associate { it.id to notEvaluated("another Errors report was evaluating the checks") }
        }
        return try {
            entry?.takeIf { it.key == key && clock() - it.storedAt < ttlNanos }?.outcomes ?: run {
                evaluations.incrementAndGet()
                val outcomes = evaluate()
                entry = if (outcomes.values.any(::isTransient)) null else Entry(key, clock(), outcomes)
                outcomes
            }
        } finally {
            lock.unlock()
        }
    }

    /** Takes [lock] at once or within what is left of [wait] (the acquired-flag idiom, [lockWithin]); with no [wait], whenever it comes. */
    private suspend fun acquire(wait: ReadWait?): Boolean {
        if (wait == null) {
            lock.lock()
            return true
        }
        if (lock.tryLock()) return true
        val remaining = wait.remainingMillis
        return remaining > 0 && lock.lockWithin(remaining)
    }

    private fun isTransient(outcome: ErrorCheckOutcome) =
        outcome is ErrorCheckOutcome.Refused && outcome.diagnostics.any { it.code == QueryDiagnosticCodes.CHECK_NOT_EVALUATED }
}

/** How long a stored check result is served at most (30 s): see [ErrorChecksCache]. */
internal const val ERROR_CHECKS_CACHE_TTL_NANOS = 30_000_000_000L

private val log = LoggerFactory.getLogger("ch.nokillswit.entities.EntityErrorChecks")

private class RunnableCheck(val check: ErrorCheck, val query: Query, val slots: VariableSlots)

private fun notEvaluated(reason: String) =
    ErrorCheckOutcome.Refused(listOf(QueryDiagnostic(QueryDiagnosticCodes.CHECK_NOT_EVALUATED, "This check was not evaluated: $reason")))

/**
 * Evaluates [checks] (already capped by [loadErrorChecks]) and answers one outcome per check. No checks: nothing is read and no
 * permit is taken, and neither is one when every check turns out unrunnable. Contention (no free permit, ledger contention, the
 * phase budget) is [QueryDiagnosticCodes.CHECK_NOT_EVALUATED] on each affected check; a workspace too large on its own is
 * `WORKSPACE_TOO_LARGE`; cancellation propagates unchanged. [wait] is the Errors request's: it bounds only the wait for a
 * shared-workspace build another reader has in flight (2.49.0).
 */
internal suspend fun EntityService.evaluateErrorChecks(
    checks: List<ErrorCheck>,
    maxEntities: Int = MAX_CHECK_ENTITIES,
    wait: ReadWait = ReadWait.NONE,
): Map<UInt, ErrorCheckOutcome> {
    if (checks.isEmpty()) return emptyMap()
    val outcomes = LinkedHashMap<UInt, ErrorCheckOutcome>()
    val runnable = prepareChecks(checks, outcomes)
    if (runnable.isEmpty()) return outcomes
    catchingFailures(
        {
            try {
                // The reservation never waits (ReadWait.NONE): runChecks fills [outcomes] as it goes, so this read must never be retried.
                // [wait] covers only a shared-workspace build in flight (2.49.0): the checks then read the generation it publishes.
                withScopeWorkspace(leaseWait = wait) { workspace -> runChecks(workspace, runnable, outcomes, maxEntities) }
            } catch (_: TooManyRequestsException) {
                runnable.forEach { outcomes.putIfAbsent(it.check.id, notEvaluated("no entity-query permit was free")) }
            } catch (cause: ReadBudgetExceeded) {
                runnable.forEach { outcomes.putIfAbsent(it.check.id, readRefusal(cause)) }
            }
        },
        { cause ->
            // The workspace read itself failed: the report still answers (class names only — a message could carry document text).
            log.warn("the Errors report's check phase failed ({})", cause.javaClass.name)
            runnable.forEach { outcomes.putIfAbsent(it.check.id, notEvaluated("the workspace could not be read")) }
        },
    )
    return outcomes
}

/** Parses and validates every check against the CURRENT schema; the unrunnable ones get their outcome now. */
private suspend fun EntityService.prepareChecks(
    checks: List<ErrorCheck>,
    outcomes: MutableMap<UInt, ErrorCheckOutcome>,
): List<RunnableCheck> {
    val schema = suspendTransaction(database) { loadQuerySchema() }
    val runnable = mutableListOf<RunnableCheck>()
    for (check in checks) {
        val prepared = catchingFailures(
            {
                try {
                    requireValidEntityQuery(check.query, schema)
                } catch (_: EntityQueryInvalidException) {
                    null
                }
            },
            { cause ->
                log.warn("check {} could not be prepared ({})", check.id, cause.javaClass.name)
                outcomes[check.id] = notEvaluated("it could not be prepared")
                continue
            },
        )
        if (prepared == null) {
            outcomes[check.id] = ErrorCheckOutcome.Skipped
            continue
        }
        val (query, slots) = prepared
        if (query.conformanceReads().isEmpty) {
            runnable += RunnableCheck(check, query, slots)
        } else {
            // A scope is evaluated without conformance facts (`evaluateScope` refuses them), so a check reading one is refused up front.
            outcomes[check.id] = ErrorCheckOutcome.Refused(
                listOf(
                    QueryDiagnostic(
                        QueryDiagnosticCodes.UNSUPPORTED,
                        "A check cannot read \$rules or \$violations",
                    ),
                ),
            )
        }
    }
    return runnable
}

private suspend fun EntityService.runChecks(
    workspace: ScopeWorkspace,
    runnable: List<RunnableCheck>,
    outcomes: MutableMap<UInt, ErrorCheckOutcome>,
    maxEntities: Int,
) {
    val startedAt = queryClock()
    val budgetNanos = ERROR_CHECKS_PHASE_BUDGET_MILLIS * NANOS_PER_MILLI
    workspace.keep(runnable.map { it.query })
    for ((index, prepared) in runnable.withIndex()) {
        // The first check always runs; after the phase budget no further one is started.
        outcomes[prepared.check.id] = if (index > 0 && queryClock() - startedAt >= budgetNanos) {
            notEvaluated("the Errors report's check budget of ${ERROR_CHECKS_PHASE_BUDGET_MILLIS / MILLIS_PER_SECOND} s was spent")
        } else {
            runCheck(workspace, prepared, maxEntities)
        }
    }
}

/**
 * One check's evaluation, whatever happens in it: any non-cancellation failure is [QueryDiagnosticCodes.CHECK_NOT_EVALUATED] on
 * THIS check alone (the exception's class is logged, never its message) — the others still run and the report still answers.
 */
private suspend fun EntityService.runCheck(workspace: ScopeWorkspace, prepared: RunnableCheck, maxEntities: Int): ErrorCheckOutcome =
    catchingFailures({ evaluateCheck(workspace, prepared, maxEntities) }) { cause ->
        log.warn("check {} was not evaluated ({})", prepared.check.id, cause.javaClass.name)
        notEvaluated("it failed unexpectedly")
    }

private suspend fun EntityService.evaluateCheck(
    workspace: ScopeWorkspace,
    prepared: RunnableCheck,
    maxEntities: Int,
): ErrorCheckOutcome = try {
    val members = evaluateScope(workspace, prepared.query, prepared.slots, reads = null).members
    if (members.size > maxEntities) {
        ErrorCheckOutcome.Refused(
            listOf(
                QueryDiagnostic(
                    QueryDiagnosticCodes.CHECK_TOO_BROAD,
                    "This check returned ${members.size} entities (more than $maxEntities); narrow its query",
                ),
            ),
        )
    } else {
        ErrorCheckOutcome.Matched(members.mapTo(HashSet()) { it.id })
    }
} catch (cause: QueryBudgetExceeded) {
    ErrorCheckOutcome.Refused(listOf(budgetDiagnostic(cause.code)))
} catch (cause: ReadBudgetExceeded) {
    readRefusal(cause)
}

private fun readRefusal(cause: ReadBudgetExceeded): ErrorCheckOutcome.Refused =
    if (cause.ownRequest) {
        ErrorCheckOutcome.Refused(listOf(workspaceTooLargeDiagnostic()))
    } else {
        notEvaluated("other entity reads held the read budget")
    }

private const val NANOS_PER_MILLI = 1_000_000L
private const val MILLIS_PER_SECOND = 1_000L

/** The [CHECK_MATCHED] findings of [outcomes], by entity id, in check order (`id`). */
internal fun checkFindingsByEntity(
    checks: List<ErrorCheck>,
    outcomes: Map<UInt, ErrorCheckOutcome>,
): Map<UInt, List<EntityFinding>> {
    val byEntity = HashMap<UInt, MutableList<EntityFinding>>()
    for (check in checks) {
        val matched = outcomes[check.id] as? ErrorCheckOutcome.Matched ?: continue
        val finding = EntityFinding(CHECK_MATCHED, check.name, "Matched by the check '${check.name}'")
        matched.entityIds.forEach { byEntity.getOrPut(it) { mutableListOf() } += finding }
    }
    return byEntity
}
