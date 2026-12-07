package ch.nokillswit.conformance

import ch.nokillswit.infra.db.lockingTransaction
import kotlinx.coroutines.flow.single
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.update

/**
 * A person's re-check request (`POST /api/v1/entities/{id}/conformance/{key}/recheck`, section 6.10; `.claude/docs/conformance.md`
 * "Re-check"): flags an AUTOMATED record as due so the runner's next `/due` poll lists it (reason `RECHECK`). The flag is
 * `conformance_records.recheck_requested_at`, cleared when a decisive result (PASS, FAIL or NOT_APPLICABLE) checked at or after it is
 * accepted (an `ERROR` never clears it). It stores no result.
 */

/** The answer: the instant the pending request was made (the existing one's, when it was already pending). */
@Serializable
data class ConformanceRecheckResponse(val recheckRequestedAt: Long)

/** [requestedAt] is the pending request's instant; [changed] is false when the record was already flagged (nothing was written). */
internal class RecheckRequest(val requestedAt: Long, val changed: Boolean)

/**
 * Flags the entity's open record of the rule for a re-check, in one `lockingTransaction(LOCK_CONFORMANCE_RULES)` (the record is
 * resolved under the lock, so the three `409` verdicts are exact against a concurrent push or reconciler close). The rule must be
 * AUTOMATED (`MODE_MISMATCH` otherwise). Idempotent: while a request is pending a repeat writes nothing and answers the original
 * instant with [RecheckRequest.changed] false (the route audits only a change).
 */
internal suspend fun ConformanceService.requestRecheck(entityId: UInt, key: String): RecordOutcome<RecheckRequest> {
    requireRuleKey(key, "path key")
    return lockingTransaction(database, LOCK_CONFORMANCE_RULES) {
        when (val resolved = resolveRecord(entityId, key)) {
            is RecordResolution.Refused -> RecordOutcome.Refused(resolved.reason)
            is RecordResolution.Found -> if (resolved.mode != ConformanceMode.AUTOMATED) {
                RecordOutcome.Refused(RecordRefusal.MODE_MISMATCH)
            } else {
                val records = ConformanceService.Records
                val pending = records.select(records.recheckRequestedAt).where { records.id eq resolved.recordId }
                    .single()[records.recheckRequestedAt]
                if (pending != null) {
                    RecordOutcome.Done(RecheckRequest(pending, changed = false))
                } else {
                    val now = clock()
                    records.update({ records.id eq resolved.recordId }) { it[recheckRequestedAt] = now }
                    RecordOutcome.Done(RecheckRequest(now, changed = true))
                }
            }
        }
    }
}
