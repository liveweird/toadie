package ch.nokillswit.conformance

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * A record's derived status (`.claude/docs/conformance.md` "Status", section 5.4). [CLOSED] is history only and never a current view's
 * value; the seven others are what `byStatus`, the `status` filter and a record row carry. Declared in the severity order the records
 * list sorts by (worst first). [NOT_APPLICABLE] (A-CR-1) is a runner's finding that its check does not apply to the asset: not a waiver,
 * so it goes STALE after the freshness window like any result.
 */
enum class ConformanceStatus { NON_COMPLIANT, STALE, UNKNOWN, ADOPTING, EXEMPT, NOT_APPLICABLE, COMPLIANT, CLOSED }

/** The seven statuses a current view can show, in severity order. */
internal val CURRENT_STATUSES: List<ConformanceStatus> = ConformanceStatus.entries - ConformanceStatus.CLOSED

/** The order the summary's `byStatus` object is written in (the contract fixture's), all seven keys always. */
internal val SUMMARY_STATUS_ORDER: List<ConformanceStatus> = listOf(
    ConformanceStatus.COMPLIANT, ConformanceStatus.NON_COMPLIANT, ConformanceStatus.ADOPTING,
    ConformanceStatus.EXEMPT, ConformanceStatus.NOT_APPLICABLE, ConformanceStatus.UNKNOWN, ConformanceStatus.STALE,
)

/**
 * A result's verdict. An attestation is only ever [PASS] or [FAIL]; a runner may also report [NOT_APPLICABLE] (A-CR-1: the check does
 * not apply to the asset) or [ERROR] (the check itself could not run). [PASS], [FAIL] and [NOT_APPLICABLE] are DECISIVE
 * ([DECISIVE_VERDICTS]) and judge a record; only an `ERROR` never does, so a record with only `ERROR` results is UNKNOWN. Every `when`
 * over it is exhaustive on purpose (no `else`), so a new value is a compile error where it matters, never a silent FAIL.
 */
internal enum class ConformanceVerdict { PASS, FAIL, NOT_APPLICABLE, ERROR }

/**
 * The DECISIVE verdicts (contract 5.4): every verdict but [ConformanceVerdict.ERROR]. A record's runner head is its newest decisive
 * result; an `ERROR` only stands in when none exists. The SQL literal lists ([decisiveVerdictSqlList]) derive from this one set, and
 * V62's partial index predicate must name the same members (`ConformanceLatestHeadTest`).
 */
internal val DECISIVE_VERDICTS: List<ConformanceVerdict> = ConformanceVerdict.entries - ConformanceVerdict.ERROR

/**
 * [DECISIVE_VERDICTS] as the SQL literal list `'PASS', 'FAIL', 'NOT_APPLICABLE'`: literals, never parameters (a generic plan cannot prove
 * a partial index's predicate).
 */
internal fun decisiveVerdictSqlList(): String = DECISIVE_VERDICTS.joinToString(", ") { "'${it.name}'" }

/** The newest result of a record from the source its mode reads (an attestation, or the runner's): what the status derivation needs. */
internal class LatestVerdict(val verdict: ConformanceVerdict, val checkedAt: Long)

/**
 * What the status derivation needs of the record itself. [exemptUntil] is the last exempt day (UTC) of the waiver pushed for the record's
 * entity, or null when there is none: a waiver whose day has passed is inert, so a caller may hand over whatever it stores.
 */
internal class RecordFacts(val leftAt: Long?, val enteredAt: Long, val exemptUntil: LocalDate? = null)

/** The length of a UTC day: the unit of `freshnessDays` and `cadenceDays`. */
internal const val MILLIS_PER_DAY = 86_400_000L

/**
 * The enforcement that applies to ONE record, built per record (V55 stores the enforcement in force on the open record): [mode] is the
 * record's mode (the rule's own, or its entity's override's), [cadenceDays] its review cadence (a MANUAL record's, null otherwise) and
 * [freshnessDays] its freshness window (an AUTOMATED record's, null otherwise). [status] and [complyBy] are always the RULE's: an
 * override never changes the rule's own status or its grace period.
 */
internal class RuleFacts(
    val status: String,
    val mode: ConformanceMode,
    val complyBy: LocalDate?,
    val cadenceDays: Int?,
    val freshnessDays: Int?,
)

/**
 * A derived status with the date a MANUAL record's next review is due ([dueOn], null for any other mode and for a closed record) and the
 * instant an AUTOMATED record's newest decisive result stops being fresh ([freshUntil], null until one exists and for any other mode).
 */
internal class ConformanceStanding(val status: ConformanceStatus, val dueOn: LocalDate?, val freshUntil: Long?)

/** The UTC calendar date of an epoch-millis instant: every conformance date (`today`, `dueOn`, `complyBy`) is a UTC date. */
internal fun utcDate(epochMillis: Long): LocalDate = Instant.ofEpochMilli(epochMillis).atZone(ZoneOffset.UTC).toLocalDate()

/**
 * The ONE status function (section 5.4), derived at read time and never stored; [now] is the feature clock's instant. Overrides arrive
 * through [rule] (built per record, from the enforcement in force) and a waiver through [RecordFacts.exemptUntil], so: a closed record
 * (left scope, or its rule no longer ACTIVE) is [ConformanceStatus.CLOSED]; a record with a waiver in force (`exemptUntil` today or
 * later, the day itself included) is [ConformanceStatus.EXEMPT] whatever its results say, with no `dueOn` and no `freshUntil` (the waiver
 * ends at 00:00 UTC the day after, with no push needed); an AUTOMATED record is judged by its newest decisive result (PASS, FAIL or
 * NOT_APPLICABLE) of the record's current check and its freshness window (see [automatedStanding]); a MANUAL record is judged by its
 * newest attestation and its review clock (see [manualStanding]).
 *
 * [latest] is the head the caller read for the rule's mode: for AUTOMATED the newest runner decisive result, or, when there is none, the
 * newest runner `ERROR`; for MANUAL the newest attestation.
 */
internal fun conformanceStatus(record: RecordFacts, rule: RuleFacts, latest: LatestVerdict?, now: Long): ConformanceStanding {
    if (record.leftAt != null || rule.status != ACTIVE_STATUS) return ConformanceStanding(ConformanceStatus.CLOSED, null, null)
    val today = utcDate(now)
    if (record.exemptUntil != null && record.exemptUntil >= today) return ConformanceStanding(ConformanceStatus.EXEMPT, null, null)
    val grace = rule.complyBy != null && today <= rule.complyBy
    return when (rule.mode) {
        ConformanceMode.AUTOMATED -> automatedStanding(rule, latest, now, grace)
        ConformanceMode.MANUAL -> manualStanding(record, rule, latest, today, grace)
    }
}

/** The status of a record nothing has judged: inside the grace period it is still being adopted, otherwise it is unknown. */
private fun unjudged(grace: Boolean) = if (grace) ConformanceStatus.ADOPTING else ConformanceStatus.UNKNOWN

/**
 * An AUTOMATED record. No result at all is [ConformanceStatus.ADOPTING] inside the grace period (`today <= complyBy`, the day itself
 * included) and [ConformanceStatus.UNKNOWN] outside it; a record with only `ERROR` results is UNKNOWN, the grace period included (the
 * check never produced a verdict). Otherwise the newest decisive result's `freshUntil` is `checkedAt + freshnessDays` days, an INSTANT
 * (not a UTC date): the record is [ConformanceStatus.STALE] once `freshUntil < now` (exactly at it is still fresh, one millisecond later
 * is not), even inside the grace period; a fresh PASS is COMPLIANT, a fresh FAIL is ADOPTING inside the grace period and NON_COMPLIANT
 * outside it, and a fresh NOT_APPLICABLE is [ConformanceStatus.NOT_APPLICABLE], grace period included (A-CR-1). A rule without a
 * freshness window is a programming error (V54's CHECK keeps the column filled).
 */
private fun automatedStanding(rule: RuleFacts, latest: LatestVerdict?, now: Long, grace: Boolean): ConformanceStanding {
    val window = checkNotNull(rule.freshnessDays) { "an AUTOMATED rule always has a freshness window" } * MILLIS_PER_DAY
    if (latest == null) return ConformanceStanding(unjudged(grace), null, null)
    return when (latest.verdict) {
        ConformanceVerdict.ERROR -> ConformanceStanding(ConformanceStatus.UNKNOWN, null, null)
        ConformanceVerdict.PASS, ConformanceVerdict.FAIL, ConformanceVerdict.NOT_APPLICABLE -> {
            val freshUntil = latest.checkedAt + window
            val status = when {
                freshUntil < now -> ConformanceStatus.STALE
                latest.verdict == ConformanceVerdict.PASS -> ConformanceStatus.COMPLIANT
                latest.verdict == ConformanceVerdict.NOT_APPLICABLE -> ConformanceStatus.NOT_APPLICABLE
                grace -> ConformanceStatus.ADOPTING
                else -> ConformanceStatus.NON_COMPLIANT
            }
            ConformanceStanding(status, null, freshUntil)
        }
    }
}

/** A MANUAL record's standing: its newest attestation's verdict; an `ERROR` or `NOT_APPLICABLE` is never one (a programming error). */
private fun reviewed(verdict: ConformanceVerdict, grace: Boolean) = when (verdict) {
    ConformanceVerdict.PASS -> ConformanceStatus.COMPLIANT
    ConformanceVerdict.FAIL -> if (grace) ConformanceStatus.ADOPTING else ConformanceStatus.NON_COMPLIANT
    ConformanceVerdict.ERROR, ConformanceVerdict.NOT_APPLICABLE -> error("an attestation is never an ERROR or NOT_APPLICABLE")
}

/**
 * A MANUAL record, judged by its newest attestation and a review clock in UTC calendar days. `dueOn` is `max(complyBy, enteredAt +
 * cadence)` until the first review (just `enteredAt + cadence` without a `complyBy`) and `checkedAt + cadence` after it; a record is
 * overdue ([ConformanceStatus.STALE]) when `today > dueOn`, so the due day itself is still on time and STALE starts at 00:00 UTC the day
 * after. A MANUAL rule without a cadence is a programming error (V53's CHECK keeps the column filled).
 */
private fun manualStanding(
    record: RecordFacts,
    rule: RuleFacts,
    latest: LatestVerdict?,
    today: LocalDate,
    grace: Boolean,
): ConformanceStanding {
    val cadence = checkNotNull(rule.cadenceDays) { "a MANUAL rule always has a review cadence" }.toLong()
    val dueOn = when {
        latest != null -> utcDate(latest.checkedAt).plusDays(cadence)
        rule.complyBy != null -> maxOf(rule.complyBy, utcDate(record.enteredAt).plusDays(cadence))
        else -> utcDate(record.enteredAt).plusDays(cadence)
    }
    // Evaluated before the clock is consulted, so an ERROR attestation fails even on an overdue record.
    val judgement = latest?.let { reviewed(it.verdict, grace) }
    val status = when {
        today > dueOn -> ConformanceStatus.STALE
        judgement == null -> unjudged(grace)
        else -> judgement
    }
    return ConformanceStanding(status, dueOn, null)
}
