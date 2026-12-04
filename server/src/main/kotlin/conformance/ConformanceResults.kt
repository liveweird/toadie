package ch.nokillswit.conformance

import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.entities.EntityService
import ch.nokillswit.infra.db.lockingTransaction
import ch.nokillswit.infra.db.ontologyReadTransaction
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.paging.applyPaging
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.users.UserService
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll

/**
 * The reads over a record's results (`.claude/docs/conformance.md` "Summary and records", V53, V54). Two sources: the attestation of a
 * person (a MANUAL record's) and the runner's result (an AUTOMATED record's). Both reads run inside the caller's transaction (the summary,
 * records and entity reads hold ONE repeatable-read snapshot) and never select `note` or any rule `document`, except [runnerMessages].
 */

/** The `source` of a result a person wrote. The Kotlin constant is the whitelist: the column has no CHECK. */
internal const val SOURCE_ATTESTATION = "ATTESTATION"

/** The `source` of a result a runner reported (V54). The partial indexes of V54 carry this literal in their predicate. */
internal const val SOURCE_RUNNER = "RUNNER"

/**
 * `latest` of a record row (6.7): the newest result with its reporter. `verdict` is `PASS`/`FAIL`, or `ERROR` on an AUTOMATED row whose
 * only results are errors. `evidenceUrl` is optional and `reporter` is the display name of the attesting person, or the runner's client
 * name, as it was when the result was written. Logic-free wire DTO, no defaults (the explicit-null idiom).
 */
@Serializable
data class ConformanceLatest(val verdict: String, val checkedAt: Long, val evidenceUrl: String?, val reporter: String)

/**
 * The verdict names an attestation can carry, pinned to PASS and FAIL: [ConformanceVerdict] also has `ERROR` (a runner's), which an
 * attestation never is, so deriving this list from the enum would let a stray `ERROR` attestation row decide a MANUAL record. Any other
 * stored value is ignored by [newestAttestationSql].
 */
internal val ATTESTATION_VERDICTS: List<String> = listOf(ConformanceVerdict.PASS.name, ConformanceVerdict.FAIL.name)

/**
 * The head of a record's newest result: the small tuple the status derivation and the detail load need (never a URL or a note). For an
 * AUTOMATED record it is the newest PASS/FAIL of the record's check id in force (the rule's, or its override's), or, with none, the
 * newest `ERROR`.
 */
internal class ResultHead(val recordId: UInt, val resultId: UInt, val verdict: ConformanceVerdict, val checkedAt: Long) {
    fun toLatestVerdict() = LatestVerdict(verdict, checkedAt)
}

/**
 * The record predicates of the two open-records head reads, one `?` (the rule id) each: the OPEN records of a rule whose enforcement in
 * force (V55) is MANUAL / AUTOMATED. Internal so a plan test EXPLAINs exactly the shipped statements.
 */
internal val OPEN_MANUAL_RECORDS = "r.rule_id = ? AND r.left_at IS NULL AND r.mode = '${ConformanceMode.MANUAL.name}'"
internal val OPEN_AUTOMATED_RECORDS = "r.rule_id = ? AND r.left_at IS NULL AND r.mode = '${ConformanceMode.AUTOMATED.name}'"

/**
 * The record predicates of the two WORKSPACE-WIDE head reads behind `$violations` (`ConformanceQueryFacts.kt`), no parameter at all: every
 * OPEN record, of a live entity, of an ACTIVE rule whose enforcement in force is MANUAL / AUTOMATED. A constant text, so the statements
 * are cached once per pooled connection whatever the workspace holds.
 */
private const val CURRENT_RECORD_OF_ACTIVE_RULE =
    "r.left_at IS NULL " +
        "AND EXISTS (SELECT 1 FROM conformance_rules u WHERE u.id = r.rule_id AND u.status = '$ACTIVE_STATUS' AND u.deleted = false) " +
        "AND EXISTS (SELECT 1 FROM entities e JOIN blueprints b ON b.id = e.blueprint_id " +
        "WHERE e.id = r.entity_id AND e.marked_as_deleted = false AND b.marked_as_deleted = false)"
internal val CURRENT_MANUAL_RECORDS = "$CURRENT_RECORD_OF_ACTIVE_RULE AND r.mode = '${ConformanceMode.MANUAL.name}'"
internal val CURRENT_AUTOMATED_RECORDS = "$CURRENT_RECORD_OF_ACTIVE_RULE AND r.mode = '${ConformanceMode.AUTOMATED.name}'"

/** The newest attestation of every current MANUAL record of every ACTIVE rule, by record id (`$violations`; [newestAttestationHeads]). */
internal suspend fun latestHeadsOfCurrentRecords(): Map<UInt, ResultHead> =
    newestAttestationHeads(CURRENT_MANUAL_RECORDS, emptyList())

/** The newest runner result of every current AUTOMATED record of every ACTIVE rule, by record id (`$violations`; [newestRunnerHeadSql]). */
internal suspend fun latestRunnerHeadsOfCurrentRecords(): Map<UInt, ResultHead> =
    headsOf(newestRunnerHeadSql(CURRENT_AUTOMATED_RECORDS), emptyList())

/**
 * The newest attestation of every OPEN record of [ruleId] whose enforcement in force is MANUAL, keyed by record id (the summary and
 * records reads). See [newestAttestationHeads] for the selection and its cost.
 */
internal suspend fun latestHeadsOfOpenRecords(ruleId: UInt): Map<UInt, ResultHead> =
    newestAttestationHeads(OPEN_MANUAL_RECORDS, listOf(IntegerColumnType() to ruleId.toInt()))

/** The newest attestation of each record in [recordIds] (an entity's MANUAL records), keyed by record id. */
internal suspend fun latestHeadsOf(recordIds: Collection<UInt>): Map<UInt, ResultHead> {
    if (recordIds.isEmpty()) return emptyMap()
    return newestAttestationHeads(
        "r.id IN (${recordIds.joinToString(", ") { "?" }})",
        recordIds.map { IntegerColumnType() to it.toInt() },
    )
}

/**
 * The newest-attestation selection, in ONE place (the runner's own is [newestRunnerHeadSql]). Newest = greatest `checked_at`, the greater
 * id breaking a tie.
 *
 * It is an index-ordered top-1 PER RECORD (`LATERAL … ORDER BY checked_at DESC, id DESC LIMIT 1` over the
 * `(record_id, source, checked_at DESC, id DESC)` index of V53), so its cost is O(records), never O(results): a record with a million
 * attestations costs one index probe, and nobody can slow a rule's summary, records and entity reads by writing results. (`DISTINCT ON`
 * would read every result row of every record.) Selects `record_id, id, verdict, checked_at` only; the evidence URL and the reporter
 * are loaded by [latestDetails] for the rows a page actually shows. Runs inside the caller's transaction.
 *
 * A row whose verdict this build does not know is excluded IN the lateral's predicate, so the top-1 cannot pick it: an older valid
 * result decides, and the row reads like no result at all rather than failing the whole read.
 *
 * Raw SQL because the DSL has no `LATERAL`. Every value is a bound parameter; the only text built is the `?` list of [recordPredicate]
 * (a constant fragment of this file, never input).
 */
private suspend fun newestAttestationHeads(recordPredicate: String, recordArgs: List<Pair<IColumnType<*>, Any?>>): Map<UInt, ResultHead> {
    val sql = newestAttestationSql(recordPredicate)
    val args: List<Pair<IColumnType<*>, Any?>> =
        listOf(VarCharColumnType(SOURCE_COLUMN_LENGTH) to SOURCE_ATTESTATION) +
            ATTESTATION_VERDICTS.map { VarCharColumnType(VERDICT_COLUMN_LENGTH) to it } + recordArgs
    return headsOf(sql, args)
}

/** Runs one of the head statements ([newestAttestationSql], [newestRunnerHeadSql]): both select `record, result, verdict, checked_at`. */
private suspend fun headsOf(sql: String, args: List<Pair<IColumnType<*>, Any?>>): Map<UInt, ResultHead> {
    val heads = TransactionManager.current().exec(sql, args, StatementType.SELECT) { row ->
        val verdict = ConformanceVerdict.valueOf(checkNotNull(row.get(2, String::class.java)))
        ResultHead(
            recordId = checkNotNull(row.get(0, Int::class.javaObjectType)).toUInt(),
            resultId = checkNotNull(row.get(1, Int::class.javaObjectType)).toUInt(),
            verdict = verdict,
            checkedAt = checkNotNull(row.get(3, Long::class.javaObjectType)),
        )
    }?.toList().orEmpty().filterNotNull()
    return heads.associateBy { it.recordId }
}

/** The SQL text of the newest-attestation read (`?` placeholders only): internal so a test can EXPLAIN exactly the shipped statement. */
internal fun newestAttestationSql(recordPredicate: String): String {
    val verdictMarks = ATTESTATION_VERDICTS.joinToString(", ") { "?" }
    return """
        SELECT r.id, h.id, h.verdict, h.checked_at
        FROM conformance_records r
        CROSS JOIN LATERAL (
            SELECT x.id, x.verdict, x.checked_at
            FROM conformance_results x
            WHERE x.record_id = r.id AND x.source = ? AND x.verdict IN ($verdictMarks)
            ORDER BY x.checked_at DESC, x.id DESC
            LIMIT 1
        ) h
        WHERE $recordPredicate
    """.trimIndent()
}

/**
 * The newest runner result of every OPEN record of [ruleId] whose enforcement in force is AUTOMATED, keyed by record id (the summary and
 * records reads): for each record the newest PASS/FAIL of the RECORD'S CURRENT `check_id` (the rule's, or its override's) or, with none,
 * the newest `ERROR` of it. See [newestRunnerHeadSql].
 */
internal suspend fun latestRunnerHeadsOfOpenRecords(ruleId: UInt): Map<UInt, ResultHead> =
    headsOf(newestRunnerHeadSql(OPEN_AUTOMATED_RECORDS), listOf(IntegerColumnType() to ruleId.toInt()))

/** The newest runner result of each record in [recordIds] (an entity's AUTOMATED records), keyed by record id. */
internal suspend fun latestRunnerHeadsOf(recordIds: Collection<UInt>): Map<UInt, ResultHead> {
    if (recordIds.isEmpty()) return emptyMap()
    return headsOf(
        newestRunnerHeadSql("r.id IN (${recordIds.joinToString(", ") { "?" }})"),
        recordIds.map { IntegerColumnType() to it.toInt() },
    )
}

/**
 * The reporters whose runner rows no head counts (V59): the service accounts of the DISCOUNTED `report` keys, as a constant, uncorrelated
 * subquery (a handful of rows at most, planned once as a hashed set, `NULL`-free by its own predicate so `NOT IN` is safe). Shared by
 * [newestRunnerHeadSql] and the due read (`dueSql`).
 */
internal const val DISCOUNTED_REPORTERS_SQL =
    "SELECT c.service_user_id FROM integration_clients c WHERE c.results_discounted_at IS NOT NULL AND c.service_user_id IS NOT NULL"

/**
 * The re-check requests a key's PASS/FAIL cleared, requested again (V59, [discount][ch.nokillswit.integration.IntegrationClientService]):
 * ONE set-based `UPDATE` stamping `recheck_requested_at = [now]` on every OPEN AUTOMATED record whose request is clear and whose newest
 * PASS/FAIL runner result of the record's check id in force, IGNORING the discount (the probe of the marker shape of
 * [newestRunnerHeadSql]), came from [reporterId]: that result stops counting, so the request it answered is pending again (the
 * stamp is [now]: a cleared request keeps no time, and a record that never had one cannot be told apart, so it reads as due again too,
 * which it is, being its newest counted result gone). A record whose newest result is another key's is not touched. Must
 * run in the caller's `LOCK_CONFORMANCE_RULES` transaction, the one a result batch judges and stores under.
 */
internal suspend fun restampRechecksClearedBy(reporterId: UInt, now: Long) {
    val sql = """
        UPDATE conformance_records r SET recheck_requested_at = ?
        WHERE r.left_at IS NULL AND r.mode = '${ConformanceMode.AUTOMATED.name}' AND r.recheck_requested_at IS NULL
          AND ($NEWEST_DECISIVE_REPORTER_SQL) = ?
    """.trimIndent()
    TransactionManager.current().exec(sql, listOf(LongColumnType() to now, IntegerColumnType() to reporterId.toInt()))
}

/**
 * Counting a key again (V59) withdraws exactly the requests [restampRechecksClearedBy] stamped when it was discounted: an OPEN
 * AUTOMATED record whose request still carries the discount's instant [stampedAt] and whose newest PASS/FAIL runner result is still
 * [reporterId]'s. Its PASS/FAIL counts again, and it had answered that request. A person's request made after the discount carries
 * a later instant and stays, and so does every record another key has answered since. Same lock as the stamp.
 */
internal suspend fun withdrawRechecksStampedBy(reporterId: UInt, stampedAt: Long) {
    val sql = """
        UPDATE conformance_records r SET recheck_requested_at = NULL
        WHERE r.left_at IS NULL AND r.mode = '${ConformanceMode.AUTOMATED.name}' AND r.recheck_requested_at = ?
          AND ($NEWEST_DECISIVE_REPORTER_SQL) = ?
    """.trimIndent()
    TransactionManager.current().exec(sql, listOf(LongColumnType() to stampedAt, IntegerColumnType() to reporterId.toInt()))
}

/** The reporter of a record `r`'s newest PASS/FAIL runner result of its check id in force, ignoring any discount. */
private const val NEWEST_DECISIVE_REPORTER_SQL = """
            SELECT y.reporter_id FROM conformance_results y
            WHERE y.record_id = r.id AND y.check_id = r.check_id AND y.source = '$SOURCE_RUNNER'
              AND y.verdict IN ('PASS', 'FAIL')
            ORDER BY y.checked_at DESC, y.id DESC
            LIMIT 1"""

/**
 * The runner heads of a people's view (V59): the same [heads] the plain read gives, plus the ids of the records whose newest PASS/FAIL
 * runner result came from a DISCOUNTED key ([discounted], ignored by the heads; such a record may have no head at all).
 */
internal class MarkedRunnerHeads(val heads: Map<UInt, ResultHead>, val discounted: Set<UInt>)

/** [latestRunnerHeadsOfOpenRecords] with the discount marker (a rule's records page). */
internal suspend fun markedRunnerHeadsOfOpenRecords(ruleId: UInt): MarkedRunnerHeads =
    markedHeadsOf(newestRunnerHeadSql(OPEN_AUTOMATED_RECORDS, withDiscountMarker = true), listOf(IntegerColumnType() to ruleId.toInt()))

/** [latestRunnerHeadsOf] with the discount marker (an entity's Rules section). */
internal suspend fun markedRunnerHeadsOf(recordIds: Collection<UInt>): MarkedRunnerHeads {
    if (recordIds.isEmpty()) return MarkedRunnerHeads(emptyMap(), emptySet())
    return markedHeadsOf(
        newestRunnerHeadSql("r.id IN (${recordIds.joinToString(", ") { "?" }})", withDiscountMarker = true),
        recordIds.map { IntegerColumnType() to it.toInt() },
    )
}

private suspend fun markedHeadsOf(sql: String, args: List<Pair<IColumnType<*>, Any?>>): MarkedRunnerHeads {
    val rows = TransactionManager.current().exec(sql, args, StatementType.SELECT) { row ->
        val recordId = checkNotNull(row.get(0, Int::class.javaObjectType)).toUInt()
        val resultId = row.get(1, Int::class.javaObjectType)
        val head = if (resultId == null) {
            null
        } else {
            ResultHead(
                recordId = recordId,
                resultId = resultId.toUInt(),
                verdict = ConformanceVerdict.valueOf(checkNotNull(row.get(2, String::class.java))),
                checkedAt = checkNotNull(row.get(3, Long::class.javaObjectType)),
            )
        }
        Triple(recordId, head, row.get(4, Boolean::class.javaObjectType) == true)
    }?.toList().orEmpty().filterNotNull()
    return MarkedRunnerHeads(
        heads = rows.mapNotNull { it.second }.associateBy { it.recordId },
        discounted = rows.filter { it.third }.mapTo(HashSet()) { it.first },
    )
}

/**
 * The SQL text of the newest-runner-result read (`?` placeholders for the record predicate only): internal so a test can EXPLAIN
 * exactly the shipped statement. The runner's phase of [newestAttestationSql], and like it an index-ordered top-1 PER RECORD, so
 * O(records) whatever the number of results.
 *
 * It takes TWO probes per record, each over its own partial index of V54: the newest PASS/FAIL (`idx_conformance_results_runner_decisive`),
 * and, only when there is none (`d.id IS NULL`, a one-time filter), the newest `ERROR` (`idx_conformance_results_runner_error`). A single
 * probe ordered by time could not rank an `ERROR` behind an older PASS/FAIL without walking every `ERROR` since it, and a `report` key (the
 * least trusted credential) can write those at will. The result of another check id is ignored: the probe's `y.check_id = r.check_id` is
 * on the RECORD's check id in force (the rule's current one, or its override's; V55), so an amendment of the check id resets the status
 * while the old results are kept, and no join to the rule is needed.
 *
 * Both probes skip the rows of a DISCOUNTED reporter (`y.reporter_id NOT IN (`[DISCOUNTED_REPORTERS_SQL]`)`, V59): the filter rides the
 * same index scan, so the top-1 stays index-ordered and under a limit, and its only cost is walking the discounted key's NEWER rows (none
 * for a key nobody discounted) until an honest result arrives.
 *
 * With [withDiscountMarker] (the people's views: a rule's records page and an entity's Rules section) a third probe `u` takes the newest
 * PASS/FAIL IGNORING the discount, the statement gains a boolean fifth column (`u`'s reporter is discounted: the record's newest PASS/FAIL
 * came from a discounted key and was ignored), and a record whose only PASS/FAIL is discounted is kept with null head columns. The
 * summary, `$violations`, the MCP tools and the machine records use the plain statement: they never learn of a discount.
 *
 * `'RUNNER'`, `'ERROR'`, `'PASS'` and `'FAIL'` are LITERALS in the text (from the constants below), never bound parameters: a generic plan
 * cannot prove a partial index's predicate from a parameter. The verdict list excludes any other stored value, like the attestation read.
 */
internal fun newestRunnerHeadSql(recordPredicate: String, withDiscountMarker: Boolean = false): String {
    val error = ConformanceVerdict.ERROR.name
    val decisive = "'${ConformanceVerdict.PASS.name}', '${ConformanceVerdict.FAIL.name}'"
    val counted = "AND y.reporter_id NOT IN ($DISCOUNTED_REPORTERS_SQL)"
    val marker = if (withDiscountMarker) ", COALESCE(u.reporter_id IN ($DISCOUNTED_REPORTERS_SQL), FALSE)" else ""
    val markerProbe = if (withDiscountMarker) {
        """
        LEFT JOIN LATERAL (
            SELECT y.reporter_id
            FROM conformance_results y
            WHERE y.record_id = r.id AND y.check_id = r.check_id AND y.source = '$SOURCE_RUNNER'
              AND y.verdict IN ($decisive)
            ORDER BY y.checked_at DESC, y.id DESC
            LIMIT 1
        ) u ON TRUE"""
    } else {
        ""
    }
    val kept = if (withDiscountMarker) {
        "(d.id IS NOT NULL OR x.id IS NOT NULL OR u.reporter_id IS NOT NULL)"
    } else {
        "(d.id IS NOT NULL OR x.id IS NOT NULL)"
    }
    return """
        SELECT r.id, COALESCE(d.id, x.id), COALESCE(d.verdict, x.verdict), COALESCE(d.checked_at, x.checked_at)$marker
        FROM conformance_records r
        LEFT JOIN LATERAL (
            SELECT y.id, y.verdict, y.checked_at
            FROM conformance_results y
            WHERE y.record_id = r.id AND y.check_id = r.check_id AND y.source = '$SOURCE_RUNNER'
              AND y.verdict IN ($decisive) $counted
            ORDER BY y.checked_at DESC, y.id DESC
            LIMIT 1
        ) d ON TRUE
        LEFT JOIN LATERAL (
            SELECT y.id, y.verdict, y.checked_at
            FROM conformance_results y
            WHERE d.id IS NULL AND y.record_id = r.id AND y.check_id = r.check_id AND y.source = '$SOURCE_RUNNER'
              AND y.verdict = '$error' $counted
            ORDER BY y.checked_at DESC, y.id DESC
            LIMIT 1
        ) x ON TRUE$markerProbe
        WHERE $recordPredicate AND $kept
    """.trimIndent()
}

private const val SOURCE_COLUMN_LENGTH = 12
private const val VERDICT_COLUMN_LENGTH = 10

/**
 * The wire `latest` of each head in [heads], keyed by record id: the evidence URL and the reporter's name snapshot, read by result id
 * (an immutable row, so the read cannot disagree with the head). Called for a page's rows only, never for a whole scope: URLs are up to
 * 2000 characters. Runs inside the caller's transaction.
 */
internal suspend fun latestDetails(heads: Collection<ResultHead>): Map<UInt, ConformanceLatest> {
    if (heads.isEmpty()) return emptyMap()
    val results = ConformanceService.Results
    val byResult = heads.associateBy { it.resultId }
    return results.select(results.id, results.evidenceUrl, results.reporterName)
        .where { results.id inList byResult.keys }
        .map { row ->
            val head = byResult.getValue(row[results.id].value)
            head.recordId to ConformanceLatest(head.verdict.name, head.checkedAt, row[results.evidenceUrl], row[results.reporterName])
        }
        .toList()
        .toMap()
}

/**
 * The runner's message (`note`, at most 500 characters) of each result in [resultIds], keyed by result id; a result without one is absent.
 * Read for ONE page's rows of the entity's Rules section only, never for a whole scope (the status reads never select `note`). Runs inside
 * the caller's transaction.
 */
internal suspend fun runnerMessages(resultIds: Collection<UInt>): Map<UInt, String> {
    if (resultIds.isEmpty()) return emptyMap()
    val results = ConformanceService.Results
    return results.select(results.id, results.note)
        .where { (results.id inList resultIds) and (results.resultSource eq SOURCE_RUNNER) }
        .toList()
        .mapNotNull { row -> row[results.note]?.let { row[results.id].value to it } }
        .toMap()
}

/** Why an attestation request (or its history read) cannot reach a record. The first two are `404`s, the others `409`s. */
internal enum class RecordRefusal { UNKNOWN_ENTITY, UNKNOWN_RULE, RULE_NOT_ACTIVE, NOT_IN_SCOPE, MODE_MISMATCH }

/**
 * What [resolveRecord] found. `MODE_MISMATCH` is never produced here: the record is found, and the caller judges its [Found.mode]
 * against the work it came to do (an attestation needs MANUAL; a runner's result report needs AUTOMATED).
 */
internal sealed interface RecordResolution {
    /** The entity's OPEN record of the rule and its mode in force: the rule's own, or the entity's override's. */
    class Found(val recordId: UInt, val mode: ConformanceMode) : RecordResolution

    class Refused(val reason: RecordRefusal) : RecordResolution
}

/** A write's or read's answer: the value, or the refusal that decides its status. */
internal sealed interface RecordOutcome<out T> {
    class Done<T>(val value: T) : RecordOutcome<T>

    class Refused(val reason: RecordRefusal) : RecordOutcome<Nothing>
}

/**
 * Resolves `(entity, rule key)` to the entity's OPEN record, in the order the answers are given: an unknown or soft-deleted entity
 * (its blueprint included), a never-pushed rule, a rule that is not `ACTIVE`, an entity that is not in the rule's scope (no open record).
 * Scalar reads only, inside the caller's transaction: the entity liveness is the direct join of [entityRecords], never
 * `EntityService.exists` (a second transaction).
 */
internal suspend fun resolveRecord(entityId: UInt, key: String): RecordResolution {
    val entities = EntityService.Entities
    val blueprints = BlueprintService.Blueprints
    val rules = ConformanceService.Rules
    val stored = ConformanceService.Records
    (entities innerJoin blueprints).select(entities.id)
        .where { (entities.id eq entityId) and (entities.markedAsDeleted eq false) and (blueprints.markedAsDeleted eq false) }
        .singleOrNull() ?: return RecordResolution.Refused(RecordRefusal.UNKNOWN_ENTITY)
    val rule = rules.select(rules.id, rules.status).where { rules.key eq key }.singleOrNull()
        ?: return RecordResolution.Refused(RecordRefusal.UNKNOWN_RULE)
    if (rule[rules.status] != ACTIVE_STATUS) return RecordResolution.Refused(RecordRefusal.RULE_NOT_ACTIVE)
    val record = stored.select(stored.id, stored.mode)
        .where { (stored.ruleId eq rule[rules.id].value) and (stored.entityId eq entityId) and stored.leftAt.isNull() }
        .singleOrNull() ?: return RecordResolution.Refused(RecordRefusal.NOT_IN_SCOPE)
    // An open record always has its mode (V55's CHECK).
    return RecordResolution.Found(record[stored.id].value, ConformanceMode.valueOf(checkNotNull(record[stored.mode])))
}

/**
 * Stores a person's attestation of the entity against the rule (`POST …/attestations`). The body is sanitized BEFORE the lock (an
 * invalid one never takes it). Everything else runs in one `lockingTransaction(LOCK_CONFORMANCE_RULES)`, the package's one writer
 * protocol and always the first lock a conformance writer takes: the record is resolved, the rule must be MANUAL, the reporter's
 * name is read in THIS transaction (a snapshot — a later rename never rewrites history) and the row is inserted, so the three
 * `409` verdicts are exact against a concurrent push or reconciler close. `checkedAt` is the service clock. No second transaction.
 */
internal suspend fun ConformanceService.attest(
    entityId: UInt,
    key: String,
    request: AttestationRequest,
    reporter: UInt,
): RecordOutcome<ConformanceAttestation> {
    requireRuleKey(key, "path key")
    val body = sanitizeAttestation(request)
    return lockingTransaction(database, LOCK_CONFORMANCE_RULES) {
        when (val resolved = resolveRecord(entityId, key)) {
            is RecordResolution.Refused -> RecordOutcome.Refused(resolved.reason)
            is RecordResolution.Found -> if (resolved.mode != ConformanceMode.MANUAL) {
                RecordOutcome.Refused(RecordRefusal.MODE_MISMATCH)
            } else {
                val users = UserService.Users
                val name = users.select(users.name).where { users.id eq reporter }.single()[users.name]
                val now = clock()
                val results = ConformanceService.Results
                val id = results.insert {
                    it[recordId] = resolved.recordId
                    it[resultSource] = SOURCE_ATTESTATION
                    it[verdict] = body.verdict
                    it[checkedAt] = now
                    it[evidenceUrl] = body.evidenceUrl
                    it[note] = body.note
                    it[reporterId] = reporter
                    it[reporterName] = name
                    it[createdAt] = now
                }[results.id].value
                RecordOutcome.Done(ConformanceAttestation(id.toLong(), body.verdict, now, body.note, body.evidenceUrl, name))
            }
        }
    }
}

private val ATTESTATION_SORTABLE_COLUMNS: Map<String, Column<*>> = mapOf(
    "id" to ConformanceService.Results.id,
    "checkedAt" to ConformanceService.Results.checkedAt,
)

/** The attestation history's sortable whitelist, the one `parsePaging` validates against. */
val CONFORMANCE_ATTESTATION_SORT_FIELDS: Set<String> = ATTESTATION_SORTABLE_COLUMNS.keys

/**
 * `GET …/attestations`: the attestations of the entity's CURRENT record of the rule (an earlier, closed record's are history of
 * another membership and stay unreachable), SQL-paged, in one repeatable-read snapshot with the resolution. An unknown entity or a
 * never-pushed rule is the refusal (a `404`); a rule that is not ACTIVE, or an entity out of scope, simply has no current record and
 * answers an empty page. Selects the note (this is the one read that returns it).
 */
internal suspend fun ConformanceService.attestations(
    entityId: UInt,
    key: String,
    paging: PageRequest,
): RecordOutcome<PageResponse<ConformanceAttestation>> {
    requireRuleKey(key, "path key")
    return ontologyReadTransaction(database) {
        when (val resolved = resolveRecord(entityId, key)) {
            is RecordResolution.Refused ->
                if (resolved.reason == RecordRefusal.UNKNOWN_ENTITY || resolved.reason == RecordRefusal.UNKNOWN_RULE) {
                    RecordOutcome.Refused(resolved.reason)
                } else {
                    RecordOutcome.Done(paging.toPage(emptyList(), 0))
                }
            is RecordResolution.Found -> {
                val results = ConformanceService.Results
                val mine = (results.recordId eq resolved.recordId) and (results.resultSource eq SOURCE_ATTESTATION)
                val total = results.selectAll().where { mine }.count()
                val rows = results.selectAll().where { mine }.applyPaging(paging, ATTESTATION_SORTABLE_COLUMNS)
                    .map {
                        ConformanceAttestation(
                            id = it[results.id].value.toLong(),
                            verdict = it[results.verdict],
                            checkedAt = it[results.checkedAt],
                            note = it[results.note].orEmpty(),
                            evidenceUrl = it[results.evidenceUrl],
                            reporter = it[results.reporterName],
                        )
                    }
                    .toList()
                RecordOutcome.Done(paging.toPage(rows, total))
            }
        }
    }
}
