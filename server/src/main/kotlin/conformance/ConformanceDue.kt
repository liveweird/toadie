package ch.nokillswit.conformance

import ch.nokillswit.infra.db.ontologyReadTransaction
import io.ktor.server.plugins.BadRequestException
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import java.time.LocalDate

/**
 * The runner's work list (`GET /integration/conformance/v1/due`, section 6.8; `.claude/docs/conformance.md` "Due work"). Polling it is
 * the ONLY way Toadie "triggers" a check: Toadie never calls out to a runner.
 */

/** `limit` bounds: at most 200 items, 100 unless asked (the contract's cap; a larger value is a `400`, never clamped). */
internal const val DEFAULT_DUE_LIMIT = 100
internal const val MAX_DUE_LIMIT = 200

/** The entity of a due item: `repository` is the normalised index address, or an explicit `null` when the entity has none. */
@Serializable
data class ConformanceDueEntity(val id: Long, val blueprint: String, val identifier: String, val repository: String?)

/** One record to check: the rule's key, the entity and why it is due (`UNKNOWN`, `ADOPTING`, `STALE`, or `RECHECK`). */
@Serializable
data class ConformanceDueItem(val rule: String, val entity: ConformanceDueEntity, val reason: String)

@Serializable
data class ConformanceDueResponse(val items: List<ConformanceDueItem>)

/** The `reason` of a record due only because a person asked for a re-check (it has a fresh result). */
internal const val DUE_REASON_RECHECK = "RECHECK"

/**
 * The `limit` query parameter: absent or blank = [DEFAULT_DUE_LIMIT], otherwise a whole number in `1..200`; anything else is a `400`.
 */
internal fun parseDueLimit(raw: String?): Int {
    if (raw.isNullOrBlank()) return DEFAULT_DUE_LIMIT
    // ASCII digits only: `+5`, ` 5 `, `5.0` and a full-width digit are refused, never coerced.
    val limit = raw.takeIf { it.length <= 3 && it.all { c -> c in '0'..'9' } }?.toInt()
    if (limit == null || limit !in 1..MAX_DUE_LIMIT) throw BadRequestException("limit must be a whole number from 1 to $MAX_DUE_LIMIT")
    return limit
}

/** The `checkId` query parameter: required, the push grammar (`^[a-z0-9][a-z0-9._-]{0,63}$`); a missing or malformed one is a `400`. */
internal fun requireDueCheckId(raw: String?): String {
    if (raw == null) throw BadRequestException("checkId is required")
    requireCheckId(raw, "checkId")
    return raw
}

/** One due candidate as the SQL returns it, before its status is derived. */
private class DueRow(
    val rule: String,
    val entityId: Long,
    val blueprint: String,
    val identifier: String,
    val repository: String?,
    val decisive: LatestVerdict?,
    val erroredAt: Long?,
    val enteredAt: Long,
    val complyBy: LocalDate?,
    val freshnessDays: Int,
    /** The last exempt day of the waiver pushed for this entity, in force or not (null = none). */
    val waiverUntil: LocalDate?,
)

/**
 * `GET …/due` (6.8): the OPEN records of ACTIVE rules whose enforcement IN FORCE (the rule's, or the entity's override's, stored on the
 * record since V55) is AUTOMATED with the check id [checkId] that have no decisive result of that check, or whose newest one is no longer
 * fresh, or that a person flagged for a re-check (`recheck_requested_at`); at most [limit], the one whose newest attempt of any verdict
 * is OLDEST first (never-attempted first, the record id breaking a tie), so a record that keeps erroring rotates to the back instead of
 * starving the rest (6.8 has no cursor). An unknown check id is an empty list. `reason` is the record's status (`UNKNOWN`, `ADOPTING`,
 * `STALE`) when it is due by status, else `RECHECK`.
 *
 * A record whose entity has a waiver in force (`conformance_waivers.until` today or later, UTC; the status function's EXEMPT) is NOT due by
 * status: the predicate leaves it out unless a person flagged it, and then its reason is `RECHECK`. The predicate is the SQL twin of the
 * waiver's branch in [conformanceStatus] (`ConformanceWaiversTest` proves the two agree), and it sits in the WHERE so an exempt record can
 * never eat `limit` and starve real work (6.8 has no cursor). The waiver is joined by the unique index `uq_conformance_waivers_entity`.
 *
 * One read-only repeatable-read snapshot, small tuples only and never `entities.document` (the repository is the index's value, so this
 * is not a content read and takes no ledger reservation). Cost: the records are found by ONE partial index of V55
 * (`idx_conformance_records_due`, the check id), then two index-ordered top-1 probes per such record (the runner head's two partial
 * indexes, V54), then a top-N sort: a `report` key cannot lengthen it by writing results (a DISCOUNTED key's newer rows are walked per
 * record until an honest result arrives, bounded by that key's row budgets). The SQL predicate "no decisive result, or `checked_at +
 * freshness_days` days before now" is the status function's STALE test and is the same instant arithmetic ([MILLIS_PER_DAY]); the reason
 * is derived through [conformanceStatus], the one status function.
 */
suspend fun ConformanceService.due(checkId: String, limit: Int): ConformanceDueResponse {
    requireDueCheckId(checkId)
    require(limit in 1..MAX_DUE_LIMIT) { "limit must be 1..$MAX_DUE_LIMIT" }
    val now = clock()
    val rows = ontologyReadTransaction(database) { dueRows(checkId, limit, now) }
    return ConformanceDueResponse(
        rows.map { row ->
            val standing = conformanceStatus(
                RecordFacts(leftAt = null, enteredAt = row.enteredAt, exemptUntil = row.waiverUntil),
                RuleFacts(ACTIVE_STATUS, ConformanceMode.AUTOMATED, row.complyBy, cadenceDays = null, freshnessDays = row.freshnessDays),
                row.decisive ?: row.erroredAt?.let { LatestVerdict(ConformanceVerdict.ERROR, it) },
                now,
            )
            val dueByStatus = row.decisive == null || row.decisive.checkedAt + row.freshnessDays * MILLIS_PER_DAY < now
            ConformanceDueItem(
                rule = row.rule,
                entity = ConformanceDueEntity(row.entityId, row.blueprint, row.identifier, row.repository),
                // An EXEMPT record is listed only because a person flagged it (the SQL predicate), whatever its results say.
                reason = if (dueByStatus && standing.status != ConformanceStatus.EXEMPT) standing.status.name else DUE_REASON_RECHECK,
            )
        },
    )
}

/**
 * The due SQL text (`?` placeholders for the check id, today's UTC date, `now` and the limit only): internal so a test can EXPLAIN
 * exactly the shipped statement. `'RUNNER'`, `'ERROR'` and the decisive verdicts ([DECISIVE_VERDICTS]) are LITERALS (a generic plan
 * cannot prove a partial index's predicate from a parameter), exactly as [newestRunnerHeadSql] has them. The two laterals are the runner
 * head's: the newest decisive result, and the newest ERROR (probed whatever the decisive result, since the ordering ranks by the newest
 * attempt of any verdict). Both skip the rows of a DISCOUNTED reporter ([DISCOUNTED_REPORTERS_SQL], V59), exactly as the head does: a
 * record whose only PASS is discounted is due again.
 */
internal fun dueSql(): String {
    val decisive = decisiveVerdictSqlList()
    val error = ConformanceVerdict.ERROR.name
    val counted = "AND y.reporter_id NOT IN ($DISCOUNTED_REPORTERS_SQL)"
    return """
        SELECT u.key, e.id, b.identifier, e.identifier, p.repository,
               d.verdict, d.checked_at, x.checked_at, r.entered_at, u.comply_by, r.freshness_days, w.until
        FROM conformance_records r
        JOIN conformance_rules u ON u.id = r.rule_id AND u.status = '$ACTIVE_STATUS' AND u.deleted = false
        JOIN entities e ON e.id = r.entity_id AND e.marked_as_deleted = false
        JOIN blueprints b ON b.id = e.blueprint_id AND b.marked_as_deleted = false
        LEFT JOIN conformance_repositories p ON p.entity_id = e.id
        LEFT JOIN conformance_waivers w
               ON w.rule_id = r.rule_id AND w.blueprint_key = lower(b.identifier) AND w.identifier_key = lower(e.identifier)
        LEFT JOIN LATERAL (
            SELECT y.verdict, y.checked_at
            FROM conformance_results y
            WHERE y.record_id = r.id AND y.check_id = r.check_id AND y.source = '$SOURCE_RUNNER' AND y.verdict IN ($decisive)
              $counted
            ORDER BY y.checked_at DESC, y.id DESC
            LIMIT 1
        ) d ON TRUE
        LEFT JOIN LATERAL (
            SELECT y.checked_at
            FROM conformance_results y
            WHERE y.record_id = r.id AND y.check_id = r.check_id AND y.source = '$SOURCE_RUNNER' AND y.verdict = '$error'
              $counted
            ORDER BY y.checked_at DESC, y.id DESC
            LIMIT 1
        ) x ON TRUE
        WHERE r.check_id = ? AND r.mode = '${ConformanceMode.AUTOMATED.name}' AND r.left_at IS NULL
          AND (r.recheck_requested_at IS NOT NULL
               OR ((w.until IS NULL OR w.until < ?)
                   AND (d.checked_at IS NULL OR d.checked_at + r.freshness_days * ${MILLIS_PER_DAY}::bigint < ?)))
        ORDER BY GREATEST(d.checked_at, x.checked_at) ASC NULLS FIRST, r.id ASC
        LIMIT ?
    """.trimIndent()
}

private suspend fun dueRows(checkId: String, limit: Int, now: Long): List<DueRow> {
    val args: List<Pair<IColumnType<*>, Any?>> = listOf(
        VarCharColumnType(CHECK_ID_COLUMN_LENGTH) to checkId,
        VarCharColumnType(DATE_COLUMN_LENGTH) to utcDate(now).toString(),
        LongColumnType() to now,
        IntegerColumnType() to limit,
    )
    return TransactionManager.current().exec(dueSql(), args, StatementType.SELECT) { row ->
        val verdict = row.get(5, String::class.java)
        val decidedAt = row.get(6, Long::class.javaObjectType)
        DueRow(
            rule = checkNotNull(row.get(0, String::class.java)),
            entityId = checkNotNull(row.get(1, Int::class.javaObjectType)).toLong(),
            blueprint = checkNotNull(row.get(2, String::class.java)),
            identifier = checkNotNull(row.get(3, String::class.java)),
            repository = row.get(4, String::class.java),
            decisive = if (verdict != null && decidedAt != null) LatestVerdict(ConformanceVerdict.valueOf(verdict), decidedAt) else null,
            erroredAt = row.get(7, Long::class.javaObjectType),
            enteredAt = checkNotNull(row.get(8, Long::class.javaObjectType)),
            complyBy = row.get(9, String::class.java)?.let(LocalDate::parse),
            freshnessDays = checkNotNull(row.get(10, Int::class.javaObjectType)),
            waiverUntil = row.get(11, String::class.java)?.let(LocalDate::parse),
        )
    }?.toList().orEmpty().filterNotNull()
}

/** The width of a canonical `YYYY-MM-DD` date column (`conformance_waivers.until`, V55): today's UTC date is bound at this width. */
private const val DATE_COLUMN_LENGTH = 10

/** The width of `conformance_rules.check_id` / `conformance_results.check_id` (V54). */
private const val CHECK_ID_COLUMN_LENGTH = 64
