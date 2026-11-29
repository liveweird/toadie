package ch.nokillswit.conformance

import java.time.LocalDate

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

/**
 * The ONE status function (section 5.4), derived at read time and never stored. Phase 1 has no results, waivers or overrides, so
 * only the branches that need none of them exist: a closed record (left scope, or its rule no longer ACTIVE) is [ConformanceStatus.CLOSED];
 * otherwise nothing has been reported, which is [ConformanceStatus.ADOPTING] until `complyBy` (inclusive) passes and
 * [ConformanceStatus.UNKNOWN] after. Later phases insert their branches in section 5.4's order (the waiver before the mode, the
 * results after).
 */
internal fun conformanceStatus(leftAt: Long?, ruleStatus: String, complyBy: LocalDate?, today: LocalDate): ConformanceStatus = when {
    leftAt != null || ruleStatus != ACTIVE_STATUS -> ConformanceStatus.CLOSED
    complyBy != null && today <= complyBy -> ConformanceStatus.ADOPTING
    else -> ConformanceStatus.UNKNOWN
}
