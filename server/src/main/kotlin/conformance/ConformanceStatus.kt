package ch.nokillswit.conformance

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * A record's derived status (`.claude/docs/conformance.md` "Status", section 5.4). [CLOSED] is history only and never a
 * current view's value; the six others are what `byStatus`, the `status` filter and a record row carry. Declared in the severity
 * order the records list sorts by (worst first).
 */
enum class ConformanceStatus { NON_COMPLIANT, STALE, UNKNOWN, ADOPTING, EXEMPT, COMPLIANT, CLOSED }

/** The six statuses a current view can show, in severity order. */
internal val CURRENT_STATUSES: List<ConformanceStatus> = ConformanceStatus.entries - ConformanceStatus.CLOSED

/** The order the summary's `byStatus` object is written in (the contract fixture's), all six keys always. */
internal val SUMMARY_STATUS_ORDER: List<ConformanceStatus> = listOf(
    ConformanceStatus.COMPLIANT, ConformanceStatus.NON_COMPLIANT, ConformanceStatus.ADOPTING,
    ConformanceStatus.EXEMPT, ConformanceStatus.UNKNOWN, ConformanceStatus.STALE,
)

/** A result's verdict. A later phase adds `ERROR`; the compiler then flags every `when` over it. */
internal enum class ConformanceVerdict { PASS, FAIL }

/** The newest result of a record from the source its mode reads (an attestation for MANUAL): what the status derivation needs of it. */
internal class LatestVerdict(val verdict: ConformanceVerdict, val checkedAt: Long)

/** What the status derivation needs of the record itself. */
internal class RecordFacts(val leftAt: Long?, val enteredAt: Long)

/**
 * The enforcement that applies to ONE record. Until per-entity overrides are honoured (a later phase substitutes them here) it is the
 * rule's own: [mode] is the rule's mode and [cadenceDays] the rule's stored cadence (null for an AUTOMATED rule).
 */
internal class RuleFacts(val status: String, val mode: ConformanceMode, val complyBy: LocalDate?, val cadenceDays: Int?)

/** A derived status with the date a MANUAL record's next review is due (null for any other mode and for a closed record). */
internal class ConformanceStanding(val status: ConformanceStatus, val dueOn: LocalDate?)

/** The UTC calendar date of an epoch-millis instant: every conformance date (`today`, `dueOn`, `complyBy`) is a UTC date. */
internal fun utcDate(epochMillis: Long): LocalDate = Instant.ofEpochMilli(epochMillis).atZone(ZoneOffset.UTC).toLocalDate()

/**
 * The ONE status function (section 5.4), derived at read time and never stored. Phase 2 has no waivers, overrides or runner results, so:
 * a closed record (left scope, or its rule no longer ACTIVE) is [ConformanceStatus.CLOSED]; an AUTOMATED record has nothing to judge it
 * by yet ([ConformanceStatus.ADOPTING] until `complyBy` (inclusive) passes, [ConformanceStatus.UNKNOWN] after) and never reads
 * [latest]; a MANUAL record is judged by its newest attestation and its review clock.
 *
 * The review clock is in UTC calendar days. `dueOn` is `max(complyBy, enteredAt + cadence)` until the first review (just
 * `enteredAt + cadence` without a `complyBy`) and `checkedAt + cadence` after it; a record is overdue ([ConformanceStatus.STALE]) when
 * `today > dueOn`, so the due day itself is still on time and STALE starts at 00:00 UTC the day after. Later phases insert their
 * branches in section 5.4's order (the waiver before the mode).
 */
internal fun conformanceStatus(record: RecordFacts, rule: RuleFacts, latest: LatestVerdict?, today: LocalDate): ConformanceStanding {
    if (record.leftAt != null || rule.status != ACTIVE_STATUS) return ConformanceStanding(ConformanceStatus.CLOSED, null)
    val grace = rule.complyBy != null && today <= rule.complyBy
    return when (rule.mode) {
        ConformanceMode.AUTOMATED -> ConformanceStanding(if (grace) ConformanceStatus.ADOPTING else ConformanceStatus.UNKNOWN, null)
        ConformanceMode.MANUAL -> manualStanding(record, rule, latest, today, grace)
    }
}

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
    val status = when {
        today > dueOn -> ConformanceStatus.STALE
        latest == null -> if (grace) ConformanceStatus.ADOPTING else ConformanceStatus.UNKNOWN
        latest.verdict == ConformanceVerdict.PASS -> ConformanceStatus.COMPLIANT
        else -> if (grace) ConformanceStatus.ADOPTING else ConformanceStatus.NON_COMPLIANT
    }
    return ConformanceStanding(status, dueOn)
}
