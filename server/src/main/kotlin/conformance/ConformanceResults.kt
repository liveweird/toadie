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
 * The reads over a record's results (`.claude/docs/conformance.md` "Summary and records", V53). Phase 2 has one source, the
 * attestation of a person; a later phase adds the runner's. Both reads run inside the caller's transaction (the summary, records and
 * entity reads hold ONE repeatable-read snapshot) and never select `note` or any rule `document`.
 */

/** The `source` of a result a person wrote. The Kotlin constant is the whitelist: the column has no CHECK. */
internal const val SOURCE_ATTESTATION = "ATTESTATION"

/**
 * `latest` of a record row (6.7): the newest result with its reporter. `evidenceUrl` is optional on an attestation and `reporter` is the
 * attesting person's display name as it was at attest time. Logic-free wire DTO, no defaults (the explicit-null idiom).
 */
@Serializable
data class ConformanceLatest(val verdict: String, val checkedAt: Long, val evidenceUrl: String?, val reporter: String)

/** The verdict names the status derivation understands; any other stored value is ignored by [newestAttestationSql]. */
private val KNOWN_VERDICTS: List<String> = ConformanceVerdict.entries.map { it.name }

/** The head of a record's newest result: the small tuple the status derivation and the detail load need (never a URL or a note). */
internal class ResultHead(val recordId: UInt, val resultId: UInt, val verdict: ConformanceVerdict, val checkedAt: Long) {
    fun toLatestVerdict() = LatestVerdict(verdict, checkedAt)
}

/**
 * The newest attestation of every OPEN record of [ruleId], keyed by record id (a MANUAL rule's summary and records reads).
 * See [newestAttestationHeads] for the selection and its cost.
 */
internal suspend fun latestHeadsOfOpenRecords(ruleId: UInt): Map<UInt, ResultHead> =
    newestAttestationHeads("r.rule_id = ? AND r.left_at IS NULL", listOf(IntegerColumnType() to ruleId.toInt()))

/** The newest attestation of each record in [recordIds] (an entity's MANUAL records), keyed by record id. */
internal suspend fun latestHeadsOf(recordIds: Collection<UInt>): Map<UInt, ResultHead> {
    if (recordIds.isEmpty()) return emptyMap()
    return newestAttestationHeads(
        "r.id IN (${recordIds.joinToString(", ") { "?" }})",
        recordIds.map { IntegerColumnType() to it.toInt() },
    )
}

/**
 * The newest-attestation selection, in ONE place: a later phase changes only its source predicate and ordering (the runner's result for
 * the effective check, an `ERROR` ranking behind an older PASS/FAIL). Newest = greatest `checked_at`, the greater id breaking a tie.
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
            KNOWN_VERDICTS.map { VarCharColumnType(VERDICT_COLUMN_LENGTH) to it } + recordArgs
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
    val verdictMarks = KNOWN_VERDICTS.joinToString(", ") { "?" }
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

/** Why an attestation request (or its history read) cannot reach a record. The first two are `404`s, the others `409`s. */
internal enum class RecordRefusal { UNKNOWN_ENTITY, UNKNOWN_RULE, RULE_NOT_ACTIVE, NOT_IN_SCOPE, MODE_MISMATCH }

/**
 * What [resolveRecord] found. `MODE_MISMATCH` is never produced here: the record is found, and the caller judges its [Found.mode]
 * against the work it came to do (an attestation needs MANUAL; a later phase's result report needs AUTOMATED).
 */
internal sealed interface RecordResolution {
    /** The entity's OPEN record of the rule and the rule's mode (the effective mode until per-entity overrides are honoured). */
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
    val rule = rules.select(rules.id, rules.status, rules.mode).where { rules.key eq key }.singleOrNull()
        ?: return RecordResolution.Refused(RecordRefusal.UNKNOWN_RULE)
    if (rule[rules.status] != ACTIVE_STATUS) return RecordResolution.Refused(RecordRefusal.RULE_NOT_ACTIVE)
    val record = stored.select(stored.id)
        .where { (stored.ruleId eq rule[rules.id].value) and (stored.entityId eq entityId) and stored.leftAt.isNull() }
        .singleOrNull() ?: return RecordResolution.Refused(RecordRefusal.NOT_IN_SCOPE)
    return RecordResolution.Found(record[stored.id].value, ConformanceMode.valueOf(rule[rules.mode]))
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
