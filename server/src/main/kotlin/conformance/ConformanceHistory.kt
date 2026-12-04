package ch.nokillswit.conformance

import ch.nokillswit.infra.db.ontologyReadTransaction
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.paging.applyPaging
import ch.nokillswit.infra.paging.toPage
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager

/**
 * The two history reads of an entity against a rule (`.claude/docs/conformance.md` "The attestation write" and "The result history"):
 * the people's attestations and the runner's results, over EVERY record of the pair, closed ones included, and over the records of
 * soft-deleted entities that held the same identity. One shared resolution ([historyRecords]) serves both, so they can never
 * disagree on which records belong to an entity. Scalar columns only, SQL-paged by the caller's [PageRequest], one repeatable-read
 * snapshot with the resolution; a page is at most the page-size ceiling of rows, so the reads need no ledger reservation.
 */

/**
 * One record the history covers: [closedAt] is its `left_at` (null while it is open), [entityDeleted] whether it belongs to a
 * soft-deleted entity of the same identity rather than to the live entity.
 */
internal class HistoryRecord(val recordId: UInt, val closedAt: Long?, val entityDeleted: Boolean)

/**
 * The soft-deleted entities of one identity: the blueprint row and PostgreSQL's own `lower(identifier)` on both sides (never Kotlin's
 * `lowercase()`, the V28 unique index's comparison). The predicate is the text of V61's partial index (`WHERE marked_as_deleted`), so the
 * lookup is an index probe whatever the history of deleted entities; internal so a plan test EXPLAINs exactly the shipped statement.
 * `?` placeholders only: the blueprint id, then the identifier.
 */
internal const val HISTORY_TWIN_ENTITIES_SQL =
    "SELECT e.id FROM entities e WHERE e.blueprint_id = ? AND e.marked_as_deleted AND lower(e.identifier) = lower(?)"

/**
 * The records an entity's history of a rule covers, restricted to those that hold at least one result of [source] (an evidence-free
 * record has nothing to list, and the filter keeps the id list the page predicate carries as short as the evidence is):
 *
 * - the live entity's own records of the rule, open or closed (a re-entry into the scope is a new record);
 * - the records of SOFT-DELETED entities with the same blueprint row and `lower(identifier)` (decision D1, "follow the identity"),
 *   flagged [HistoryRecord.entityDeleted]. The twins are found through V61's partial index, the comparison is PostgreSQL's own
 *   `lower()` on both sides (never Kotlin's `lowercase()`), the one the V28 unique index enforces.
 *
 * The first two rungs are [resolveEntityRule]'s (an unknown entity, a never-pushed rule: both `404`). A rule that is not ACTIVE, or an
 * entity out of scope, is NOT a refusal here: its closed records are still history. Runs inside the caller's transaction.
 */
internal suspend fun historyRecords(entityId: UInt, key: String, source: String): RecordOutcome<List<HistoryRecord>> {
    val head = when (val resolved = resolveEntityRule(entityId, key)) {
        is RecordOutcome.Refused -> return RecordOutcome.Refused(resolved.reason)
        is RecordOutcome.Done -> resolved.value
    }
    val stored = ConformanceService.Records
    val results = ConformanceService.Results
    val twins = TransactionManager.current().exec(
        HISTORY_TWIN_ENTITIES_SQL,
        listOf(IntegerColumnType() to head.blueprintId.toInt(), TextColumnType() to head.identifier),
        StatementType.SELECT,
    ) { row -> checkNotNull(row.get(0, Int::class.javaObjectType)).toUInt() }?.toList().orEmpty().filterNotNull()
    val records = stored.select(stored.id, stored.leftAt, stored.entityId)
        .where {
            (stored.ruleId eq head.ruleId) and (stored.entityId inList (twins + entityId)) and
                exists(results.select(results.id).where { (results.recordId eq stored.id) and (results.resultSource eq source) })
        }
        .map { HistoryRecord(it[stored.id].value, it[stored.leftAt], entityDeleted = it[stored.entityId].value != entityId) }
        .toList()
    return RecordOutcome.Done(records)
}

private val HISTORY_SORTABLE_COLUMNS: Map<String, Column<*>> = mapOf(
    "id" to ConformanceService.Results.id,
    "checkedAt" to ConformanceService.Results.checkedAt,
)

/** The attestation history's sortable whitelist, the one `parsePaging` validates against. */
val CONFORMANCE_ATTESTATION_SORT_FIELDS: Set<String> = HISTORY_SORTABLE_COLUMNS.keys

/** The runner result history's sortable whitelist (the same two fields). */
val CONFORMANCE_RESULT_SORT_FIELDS: Set<String> = HISTORY_SORTABLE_COLUMNS.keys

/**
 * `GET …/attestations`: the attestations of EVERY record of the entity's identity and the rule ([historyRecords]), the open record's and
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
        when (val resolved = historyRecords(entityId, key, SOURCE_ATTESTATION)) {
            is RecordOutcome.Refused -> RecordOutcome.Refused(resolved.reason)
            is RecordOutcome.Done -> {
                val byRecord = resolved.value.associateBy { it.recordId }
                val results = ConformanceService.Results
                val (total, rows) = historyPage(byRecord.keys, SOURCE_ATTESTATION, paging)
                RecordOutcome.Done(
                    paging.toPage(
                        rows.map {
                            val record = byRecord.getValue(it[results.recordId].value)
                            ConformanceAttestation(
                                id = it[results.id].value.toLong(),
                                verdict = it[results.verdict],
                                checkedAt = it[results.checkedAt],
                                note = it[results.note].orEmpty(),
                                evidenceUrl = it[results.evidenceUrl],
                                reporter = it[results.reporterName],
                                recordClosedAt = record.closedAt,
                                entityDeleted = record.entityDeleted,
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
 * `GET …/results`: the runner's result rows of EVERY record of the entity's identity and the rule ([historyRecords] with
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
        when (val resolved = historyRecords(entityId, key, SOURCE_RUNNER)) {
            is RecordOutcome.Refused -> RecordOutcome.Refused(resolved.reason)
            is RecordOutcome.Done -> {
                val byRecord = resolved.value.associateBy { it.recordId }
                val results = ConformanceService.Results
                val (total, rows) = historyPage(byRecord.keys, SOURCE_RUNNER, paging)
                val discounted = if (rows.isEmpty()) emptySet() else discountedReporters()
                RecordOutcome.Done(
                    paging.toPage(
                        rows.map {
                            val record = byRecord.getValue(it[results.recordId].value)
                            ConformanceRunnerResult(
                                id = it[results.id].value.toLong(),
                                verdict = it[results.verdict],
                                checkedAt = it[results.checkedAt],
                                receivedAt = it[results.createdAt],
                                checkId = it[results.checkId],
                                runId = it[results.runId],
                                message = it[results.note],
                                evidenceUrl = it[results.evidenceUrl],
                                reporter = it[results.reporterName],
                                discounted = it[results.reporterId].value in discounted,
                                recordClosedAt = record.closedAt,
                                entityDeleted = record.entityDeleted,
                            )
                        },
                        total,
                    ),
                )
            }
        }
    }
}

/** The count and one page of the [source] rows of [recordIds] in the shared sort whitelist (no records: an empty page, no statement). */
private suspend fun historyPage(recordIds: Set<UInt>, source: String, paging: PageRequest): Pair<Long, List<ResultRow>> {
    if (recordIds.isEmpty()) return 0L to emptyList()
    val results = ConformanceService.Results
    val mine = (results.recordId inList recordIds) and (results.resultSource eq source)
    val total = results.selectAll().where { mine }.count()
    val rows = results.selectAll().where { mine }.applyPaging(paging, HISTORY_SORTABLE_COLUMNS).toList()
    return total to rows
}

/** The service accounts of the DISCOUNTED `report` keys (V59), read through the one shared subquery, [DISCOUNTED_REPORTERS_SQL]. */
private suspend fun discountedReporters(): Set<UInt> =
    TransactionManager.current().exec(DISCOUNTED_REPORTERS_SQL, emptyList(), StatementType.SELECT) { row ->
        checkNotNull(row.get(0, Int::class.javaObjectType)).toUInt()
    }?.toList().orEmpty().filterNotNull().toSet()
