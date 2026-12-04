package ch.nokillswit.conformance

import ch.nokillswit.infra.db.ontologyReadTransaction
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.paging.toPage
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager

/**
 * The two history reads of an entity against a rule (`.claude/docs/conformance.md` "The attestation write" and "The result history"):
 * the people's attestations and the runner's results, over EVERY record of the pair, closed ones included, and over the records of
 * soft-deleted entities that held the same identity. One shared statement pair ([HISTORY_FROM_SQL], the count and the rows) serves
 * both, so they can never disagree on which records belong to an entity: the record resolution and the twins are subqueries of the
 * statements themselves (no id list is read into Kotlin or bound back). Scalar columns only, SQL-paged by the caller's [PageRequest],
 * one repeatable-read snapshot; a page is at most the page-size ceiling of rows, so the reads need no ledger reservation.
 */

/**
 * The soft-deleted entities of one identity: the blueprint row and PostgreSQL's own `lower(identifier)` on both sides (never Kotlin's
 * `lowercase()`, the V28 unique index's comparison). The predicate is the text of V61's partial index (`WHERE marked_as_deleted`), so the
 * lookup is an index probe whatever the history of deleted entities. It is a SUBQUERY of [HISTORY_FROM_SQL], never a list read into
 * Kotlin; internal so a plan test EXPLAINs exactly the shipped statement. `?` placeholders only: the blueprint id, then the identifier.
 */
internal const val HISTORY_TWIN_ENTITIES_SQL =
    "SELECT e.id FROM entities e WHERE e.blueprint_id = ? AND e.marked_as_deleted AND lower(e.identifier) = lower(?)"

/**
 * What every history statement reads from: the results of ONE source over every record of the rule that belongs to the live entity,
 * open or closed (a re-entry into the scope is a new record), or to a SOFT-DELETED twin of its identity ([HISTORY_TWIN_ENTITIES_SQL],
 * decision D1, "follow the identity"). The record resolution and the twins are subqueries, so no id list is ever bound (a record that
 * holds no result of the source contributes no row, which is the "holds evidence" filter of the earlier shape, for free). The live
 * entity rides as a one-row `SELECT` unioned with the twins so the planner sees ONE semijoin set. Placeholders in order: the source,
 * the rule id, the live entity id, the blueprint id, the identifier.
 *
 * The `left_at IS NULL OR left_at IS NOT NULL` pair is a tautology on purpose: every index of `conformance_records` over
 * `(rule_id, entity_id)` is PARTIAL (`uq_conformance_records_open` for the open rows, `idx_conformance_records_closed`, V56, for the
 * closed ones), and PostgreSQL proves a partial index usable only from a predicate that implies its own. Each arm of the OR does,
 * so the planner can BitmapOr the two indexes instead of scanning the table; with no `left_at` condition at all it scans every
 * record of every rule. No migration needed.
 */
internal const val HISTORY_FROM_SQL = """
    FROM conformance_results y JOIN conformance_records r ON r.id = y.record_id
    WHERE y.source = ? AND r.rule_id = ?
      AND (r.left_at IS NULL OR r.left_at IS NOT NULL)
      AND r.entity_id IN (SELECT CAST(? AS integer) UNION ALL $HISTORY_TWIN_ENTITIES_SQL)
"""

/** The page's count: the placeholders of [HISTORY_FROM_SQL]. */
internal const val HISTORY_COUNT_SQL = "SELECT count(*) $HISTORY_FROM_SQL"

/** The columns of [historyRowsSql], in the order [historyPage] reads them; `left_at` and `entity_id` come through the join, page only. */
private const val HISTORY_ROW_COLUMNS =
    "y.id, y.verdict, y.checked_at, y.note, y.evidence_url, y.reporter_name, y.created_at, y.check_id, y.run_id, y.reporter_id, " +
        "r.left_at, r.entity_id"

private val HISTORY_SORT_SQL = mapOf("id" to "y.id", "checkedAt" to "y.checked_at")

/**
 * One page of [HISTORY_FROM_SQL] in the whitelisted sort ([HISTORY_SORT_SQL]; the names come from `parsePaging`, which validated them
 * against the same two keys), the placeholders of the count then the limit and the offset. Internal so a plan test EXPLAINs the text.
 */
internal fun historyRowsSql(paging: PageRequest): String {
    val order = paging.sort.joinToString(", ") {
        val column = HISTORY_SORT_SQL[it.name] ?: error("Sort field '${it.name}' has no mapped column (paging helper invariant violated)")
        if (it.descending) "$column DESC" else column
    }
    return "SELECT $HISTORY_ROW_COLUMNS $HISTORY_FROM_SQL ORDER BY $order LIMIT ? OFFSET ?"
}

/** What only the runner's rows read: receipt time, check id, run id and the reporting account (an attestation's are unread). */
private class RunnerFacts(val createdAt: Long, val checkId: String?, val runId: String?, val reporterId: UInt)

/** One stored history row with its record's `left_at` and whether the record is a deleted twin's: the union of what the two reads list. */
private class HistoryRow(
    val id: UInt,
    val verdict: String,
    val checkedAt: Long,
    val note: String?,
    val evidenceUrl: String?,
    val reporterName: String,
    val runner: RunnerFacts,
    val recordClosedAt: Long?,
    val entityDeleted: Boolean,
)

/**
 * The count and ONE page of the [source] results of the entity's identity and the rule ([HISTORY_FROM_SQL]), after the first two rungs
 * of the resolution ([resolveEntityRule]: an unknown or soft-deleted entity, then a never-pushed rule: both `404`). A rule that is not
 * ACTIVE, or an entity out of scope, is NOT a refusal here: its closed records are still history. Runs inside the caller's transaction
 * (one repeatable-read snapshot for the count and the rows); a page is at most the page-size ceiling of scalar rows.
 */
private suspend fun historyPage(
    entityId: UInt,
    key: String,
    source: String,
    paging: PageRequest,
): RecordOutcome<Pair<Long, List<HistoryRow>>> {
    val head = when (val resolved = resolveEntityRule(entityId, key)) {
        is RecordOutcome.Refused -> return RecordOutcome.Refused(resolved.reason)
        is RecordOutcome.Done -> resolved.value
    }
    val tx = TransactionManager.current()
    val filter = listOf(
        TextColumnType() to source,
        IntegerColumnType() to head.ruleId.toInt(),
        IntegerColumnType() to entityId.toInt(),
        IntegerColumnType() to head.blueprintId.toInt(),
        TextColumnType() to head.identifier,
    )
    val total = tx.exec(HISTORY_COUNT_SQL, filter, StatementType.SELECT) { row -> checkNotNull(row.get(0, Long::class.javaObjectType)) }
        ?.toList().orEmpty().filterNotNull().single()
    if (total == 0L) return RecordOutcome.Done(0L to emptyList())
    val rows = tx.exec(
        historyRowsSql(paging),
        filter + listOf(IntegerColumnType() to paging.pageSize, LongColumnType() to (paging.page - 1).toLong() * paging.pageSize),
        StatementType.SELECT,
    ) { row ->
        HistoryRow(
            id = checkNotNull(row.get(0, Int::class.javaObjectType)).toUInt(),
            verdict = checkNotNull(row.get(1, String::class.java)),
            checkedAt = checkNotNull(row.get(2, Long::class.javaObjectType)),
            note = row.get(3, String::class.java),
            evidenceUrl = row.get(4, String::class.java),
            reporterName = checkNotNull(row.get(5, String::class.java)),
            runner = RunnerFacts(
                createdAt = checkNotNull(row.get(6, Long::class.javaObjectType)),
                checkId = row.get(7, String::class.java),
                runId = row.get(8, String::class.java),
                reporterId = checkNotNull(row.get(9, Int::class.javaObjectType)).toUInt(),
            ),
            recordClosedAt = row.get(10, Long::class.javaObjectType),
            entityDeleted = checkNotNull(row.get(11, Int::class.javaObjectType)).toUInt() != entityId,
        )
    }?.toList().orEmpty().filterNotNull()
    return RecordOutcome.Done(total to rows)
}

/** The attestation history's sortable whitelist, the one `parsePaging` validates against. */
val CONFORMANCE_ATTESTATION_SORT_FIELDS: Set<String> = HISTORY_SORT_SQL.keys

/** The runner result history's sortable whitelist (the same two fields). */
val CONFORMANCE_RESULT_SORT_FIELDS: Set<String> = HISTORY_SORT_SQL.keys

/**
 * `GET …/attestations`: the attestations of EVERY record of the entity's identity and the rule ([historyPage]), the open record's and
 * the closed ones', SQL-paged. An unknown entity or a never-pushed rule is the refusal (a `404`); a rule that is not ACTIVE, or an
 * entity out of scope, answers its closed records' rows (an empty page when it has none). Selects the note (this is the one read that
 * returns it for a person's results).
 */
internal suspend fun ConformanceService.attestations(
    entityId: UInt,
    key: String,
    paging: PageRequest,
): RecordOutcome<PageResponse<ConformanceAttestation>> {
    requireRuleKey(key, "path key")
    return ontologyReadTransaction(database) {
        when (val resolved = historyPage(entityId, key, SOURCE_ATTESTATION, paging)) {
            is RecordOutcome.Refused -> RecordOutcome.Refused(resolved.reason)
            is RecordOutcome.Done -> {
                val (total, rows) = resolved.value
                RecordOutcome.Done(
                    paging.toPage(
                        rows.map {
                            ConformanceAttestation(
                                id = it.id.toLong(),
                                verdict = it.verdict,
                                checkedAt = it.checkedAt,
                                note = it.note.orEmpty(),
                                evidenceUrl = it.evidenceUrl,
                                reporter = it.reporterName,
                                recordClosedAt = it.recordClosedAt,
                                entityDeleted = it.entityDeleted,
                            )
                        },
                        total,
                    ),
                )
            }
        }
    }
}

/** One runner result as listed by `GET …/results` (newest first), 2.46.0. Logic-free wire DTO, no defaults (the explicit-null idiom). */
@Serializable
data class ConformanceRunnerResult(
    val id: Long,
    val verdict: String,
    val checkedAt: Long,
    val receivedAt: Long,
    val checkId: String?,
    val runId: String?,
    val message: String?,
    val evidenceUrl: String?,
    val reporter: String,
    val discounted: Boolean,
    val recordClosedAt: Long?,
    val entityDeleted: Boolean,
)

/**
 * `GET …/results`: the runner's result rows of EVERY record of the entity's identity and the rule ([historyPage] with
 * [SOURCE_RUNNER]), every verdict (an `ERROR` included) and every check id (a result of an earlier check id is kept data), SQL-paged.
 * `discounted` says the row's reporter is a DISCOUNTED `report` key: the row is listed and flagged, never hidden, while the status reads
 * ignore it ([DISCOUNTED_REPORTERS_SQL] is the ONE spelling of that predicate). Same refusals as [attestations].
 */
internal suspend fun ConformanceService.runnerResults(
    entityId: UInt,
    key: String,
    paging: PageRequest,
): RecordOutcome<PageResponse<ConformanceRunnerResult>> {
    requireRuleKey(key, "path key")
    return ontologyReadTransaction(database) {
        when (val resolved = historyPage(entityId, key, SOURCE_RUNNER, paging)) {
            is RecordOutcome.Refused -> RecordOutcome.Refused(resolved.reason)
            is RecordOutcome.Done -> {
                val (total, rows) = resolved.value
                val discounted = if (rows.isEmpty()) emptySet() else discountedReporters()
                RecordOutcome.Done(
                    paging.toPage(
                        rows.map {
                            ConformanceRunnerResult(
                                id = it.id.toLong(),
                                verdict = it.verdict,
                                checkedAt = it.checkedAt,
                                receivedAt = it.runner.createdAt,
                                checkId = it.runner.checkId,
                                runId = it.runner.runId,
                                message = it.note,
                                evidenceUrl = it.evidenceUrl,
                                reporter = it.reporterName,
                                discounted = it.runner.reporterId in discounted,
                                recordClosedAt = it.recordClosedAt,
                                entityDeleted = it.entityDeleted,
                            )
                        },
                        total,
                    ),
                )
            }
        }
    }
}

/** The service accounts of the DISCOUNTED `report` keys (V59), read through the one shared subquery, [DISCOUNTED_REPORTERS_SQL]. */
private suspend fun discountedReporters(): Set<UInt> =
    TransactionManager.current().exec(DISCOUNTED_REPORTERS_SQL, emptyList(), StatementType.SELECT) { row ->
        checkNotNull(row.get(0, Int::class.javaObjectType)).toUInt()
    }?.toList().orEmpty().filterNotNull().toSet()
