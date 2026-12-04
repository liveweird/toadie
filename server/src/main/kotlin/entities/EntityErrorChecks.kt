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
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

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

/** One active check — the saved query's id, name and text. */
internal class ErrorCheck(val id: UInt, val name: String, val query: String)

/** What evaluating one check came to. */
internal sealed interface ErrorCheckOutcome {
    /** The check ran: these active entity ids are its result (never more than [MAX_CHECK_ENTITIES]). */
    class Matched(val entityIds: Set<UInt>) : ErrorCheckOutcome

    /** The check was refused or not evaluated: these diagnostics ride its own saved-query row. */
    class Refused(val diagnostics: List<QueryDiagnostic>) : ErrorCheckOutcome

    /** Its text no longer parses or validates: nothing is added here, the saved-query pass reports it. */
    data object Skipped : ErrorCheckOutcome
}

/** The active checks, `ORDER BY id LIMIT` [MAX_ERROR_CHECKS] — the report never evaluates more, whatever the table holds. */
internal suspend fun EntityService.loadErrorChecks(): List<ErrorCheck> = suspendTransaction(database) {
    val queries = SavedEntityQueryService.EntityQueries
    queries.selectAll()
        .where { (queries.isCheck eq true) and (queries.markedAsDeleted eq false) }
        .orderBy(queries.id to SortOrder.ASC)
        .limit(MAX_ERROR_CHECKS)
        .map { ErrorCheck(it[queries.id].value, it[queries.name], it[queries.query]) }
        .toList()
}

private class RunnableCheck(val check: ErrorCheck, val query: Query, val slots: VariableSlots)

private fun notEvaluated(reason: String) =
    ErrorCheckOutcome.Refused(listOf(QueryDiagnostic(QueryDiagnosticCodes.CHECK_NOT_EVALUATED, "This check was not evaluated: $reason")))

/**
 * Evaluates [checks] (already capped by [loadErrorChecks]) and answers one outcome per check. No checks: nothing is read and no
 * permit is taken, and neither is one when every check turns out unrunnable. Contention (no free permit, ledger contention, the
 * phase budget) is [QueryDiagnosticCodes.CHECK_NOT_EVALUATED] on each affected check; a workspace too large on its own is
 * `WORKSPACE_TOO_LARGE`; cancellation propagates unchanged.
 */
internal suspend fun EntityService.evaluateErrorChecks(
    checks: List<ErrorCheck>,
    maxEntities: Int = MAX_CHECK_ENTITIES,
): Map<UInt, ErrorCheckOutcome> {
    if (checks.isEmpty()) return emptyMap()
    val outcomes = LinkedHashMap<UInt, ErrorCheckOutcome>()
    val runnable = prepareChecks(checks, outcomes)
    if (runnable.isEmpty()) return outcomes
    try {
        withScopeWorkspace { workspace -> runChecks(workspace, runnable, outcomes, maxEntities) }
    } catch (_: TooManyRequestsException) {
        runnable.forEach { outcomes.putIfAbsent(it.check.id, notEvaluated("no entity-query permit was free")) }
    } catch (cause: ReadBudgetExceeded) {
        runnable.forEach { outcomes.putIfAbsent(it.check.id, readRefusal(cause)) }
    }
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
        val prepared = try {
            requireValidEntityQuery(check.query, schema)
        } catch (_: EntityQueryInvalidException) {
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
    for ((index, prepared) in runnable.withIndex()) {
        // The first check always runs; after the phase budget no further one is started.
        outcomes[prepared.check.id] = if (index > 0 && queryClock() - startedAt >= budgetNanos) {
            notEvaluated("the Errors report's check budget of ${ERROR_CHECKS_PHASE_BUDGET_MILLIS / MILLIS_PER_SECOND} s was spent")
        } else {
            runCheck(workspace, prepared, maxEntities)
        }
    }
}

private suspend fun EntityService.runCheck(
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
