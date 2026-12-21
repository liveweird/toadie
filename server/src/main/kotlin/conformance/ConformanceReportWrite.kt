package ch.nokillswit.conformance

import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.entities.EntityService
import ch.nokillswit.infra.db.insertRows
import ch.nokillswit.infra.db.lockingTransaction
import ch.nokillswit.infra.db.quantizedForInList
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LowerCase
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.update

/**
 * The write half of the runner's result report (`.claude/docs/conformance.md` "Reporting results"). One batch = ONE
 * `lockingTransaction(LOCK_CONFORMANCE_RULES)`, the package's writer protocol (a rule pushed meanwhile waits behind it, or the batch
 * behind the push, and every row is judged against the state the batch saw), opened only when at least one row passed its own bounds, and
 * never a second transaction inside it. The statement count is bounded by a CONSTANT whatever the batch size (never one per row), all
 * set-based: six reads, seven when a row names an id (the rules by key, the identity targets folded by PostgreSQL's `lower()` in one
 * constant statement, the entities by identity and by repository — at most two per address, two being enough to call it ambiguous —
 * the entities by id, only when a row names one, the open records of the exact (rule, entity) pairs, the stored results of this key's
 * run id; for a BOUND key one more, the reach lookup of [checkIdsInReach], skipped when every row names its rule's own check id, and then
 * only the rows within reach are resolved), the multi-row insert
 * of the accepted rows (`insertRows`: the binary decomposition of at most 200 rows, so at most seven statements, and no `ON CONFLICT`),
 * and the discount flag read, the re-check flag read and the clear (three). Every `IN` list is chunked at [IN_CHUNK], the
 * reconciler's size, and padded to a power-of-two bucket ([quantizedForInList]): at most eleven statement texts per list, whatever
 * the batch.
 */

/** Ids per `IN (...)` list: the reconciler's chunk size. A batch holds at most 200 rows, so no list reaches it today. */
private const val IN_CHUNK = 1000

/** Entities one repository address resolves to: two are enough to call it ambiguous, so a third is never read. */
private const val MAX_ENTITIES_PER_ADDRESS = 2

/** One row's verdict: its status, the entity it echoes (an id row's only when ACCEPTED or DUPLICATE), the fixed refusal sentence. */
private class Judgement(val status: ResultRowStatus, val entity: LiveEntity?, val detail: String?, val recordId: UInt?)

private class LiveEntity(val id: UInt, val blueprint: String, val identifier: String) {
    fun toWire() = ConformanceReportedEntity(id.toLong(), blueprint, identifier)
}

private class StoredRule(val id: UInt, val status: String, val checkId: String?)

/** An OPEN record with the enforcement in force for its entity (V55): the rule's own, or the entity's override's. */
private class OpenRecord(val id: UInt, val mode: ConformanceMode, val checkId: String?)

/** What a batch's judging reads, loaded once (see the statement list above). */
private class BatchFacts(
    val rules: Map<String, StoredRule>,
    /** Keyed by the DATABASE's `lower()`-folded `(blueprint, identifier)`, the spelling `findByIdentity` compares. */
    val byIdentity: Map<Pair<String, String>, LiveEntity>,
    /**
     * Each identity target of the batch with its key folded by the DATABASE's `lower()`
     * ([foldIdentities]), never Kotlin's `lowercase()`.
     */
    val folded: Map<EntityTarget.Identity, Pair<String, String>>,
    val byRepository: Map<String, List<LiveEntity>>,
    /** The live entities the batch names by id (a missing key is no match: an unknown id and a soft-deleted entity or blueprint alike). */
    val byId: Map<UInt, LiveEntity>,
    /** The OPEN record of each `(rule id, entity id)` pair, with its mode and check id in force. */
    val records: Map<Pair<UInt, UInt>, OpenRecord>,
    /** The records that already hold a result of this reporting key's run id. */
    val stored: Set<UInt>,
    /**
     * A BOUND key's reach (T-CR-13): the `(rule id, check id)` pairs of the batch that an override or a closed record of the rule names,
     * beyond the rule's own check id. Null for an UNBOUND key, which is judged as before, `UNKNOWN_RULE` included.
     */
    val reach: Set<Pair<UInt, String>>? = null,
) {
    /** Whether a bound key's row names a check id its rule uses: its own, an override's, or a record's (open or closed). True unbound. */
    fun inReach(row: ValidRow): Boolean = reach == null || rowInReach(row, rules, reach)

    fun matching(target: EntityTarget): List<LiveEntity> = when (target) {
        is EntityTarget.Identity -> listOfNotNull(folded[target]?.let { byIdentity[it] })
        is EntityTarget.Repository -> byRepository[target.address].orEmpty()
        is EntityTarget.Id -> listOfNotNull(byId[target.id])
    }
}

/**
 * `POST …/results` (6.9): judges every row of [request] in request order and stores the accepted ones. The request-level bounds
 * ([requireResultsRequest]) and every row's own bounds ([sanitizeResultRow]) are checked BEFORE the lock, so a batch of invalid rows never
 * takes it. The reporter is the key's service account ([reporterId]) and [reporterName] the client's name, snapshotted into each row.
 * [bound] says the key is BOUND to check ids (T-CR-13): a valid row whose rule is outside its reach is answered `MODE_MISMATCH` with no
 * entity, right after INVALID and before everything below, whether or not the rule or the entity exists ([BatchFacts.inReach]).
 * Status precedence (the contract's table): INVALID, UNKNOWN_RULE, RULE_NOT_ACTIVE, UNKNOWN_ENTITY, AMBIGUOUS_ENTITY, NOT_IN_SCOPE,
 * MODE_MISMATCH, DUPLICATE, ACCEPTED. DUPLICATE is per `(reporter, runId, record)` (T-CR-5, the unique index of V54); two rows of one batch
 * naming one record: the first that would be accepted is, the later is a DUPLICATE. A DISCOUNTED reporter (V59) is judged and stored
 * exactly like any other (the same statements, the same `ACCEPTED`): only the clearing of a re-check request is skipped, because the
 * record heads ignore its rows. The flag is read UNDER the write lock ([isDiscountedReporter]), never taken from the authentication that
 * preceded the lock: an administrator's discount takes the same lock, so a batch either committed before it (and the discount re-stamps
 * the requests the batch cleared) or sees the flag.
 */
suspend fun ConformanceService.reportResults(
    request: ConformanceResultsRequest,
    reporterId: UInt,
    reporterName: String,
    bound: Boolean,
): ConformanceResultsResponse {
    requireResultsRequest(request)
    val now = clock()
    val checks = request.results.map { sanitizeResultRow(it, now) }
    val valid = checks.mapIndexedNotNull { index, check -> (check as? RowCheck.Valid)?.let { index to it.row } }
    val judged: Map<Int, Judgement> = if (valid.isEmpty()) {
        emptyMap()
    } else {
        lockingTransaction(database, LOCK_CONFORMANCE_RULES) {
            judgeAndStore(valid, request.runId, reporterId, reporterName, clock(), resultsKept, bound)
        }
    }
    return ConformanceResultsResponse(
        checks.mapIndexed { index, check ->
            when (check) {
                is RowCheck.Invalid -> ConformanceResultAnswer(index, ResultRowStatus.INVALID.name, null, check.detail)
                is RowCheck.Valid -> judged.getValue(index).let {
                    ConformanceResultAnswer(index, it.status.name, it.entity?.toWire(), it.detail)
                }
            }
        },
    )
}

private suspend fun judgeAndStore(
    rows: List<Pair<Int, ValidRow>>,
    runId: String,
    reporterId: UInt,
    reporterName: String,
    createdAt: Long,
    resultsKept: Int,
    bound: Boolean,
): Map<Int, Judgement> {
    val facts = loadFacts(rows.map { it.second }, reporterId, runId, bound)
    val claimed = HashSet<UInt>()
    val judgements = rows.associate { (index, row) -> index to judge(row, facts, claimed) }
    val accepted = rows.filter { judgements.getValue(it.first).status == ResultRowStatus.ACCEPTED }
        .map { (index, row) -> row to checkNotNull(judgements.getValue(index).recordId) }
    store(accepted, runId, reporterId, reporterName, createdAt, resultsKept)
    return judgements
}

/** The precedence ladder, over what the batch loaded: the first refusal that applies, else ACCEPTED (and the record is claimed). */
private fun judge(row: ValidRow, facts: BatchFacts, claimed: MutableSet<UInt>): Judgement {
    // T-CR-13: for a bound key a rule outside its reach answers ONE way, whether or not the rule or the entity exists: no entity echoed.
    if (!facts.inReach(row)) return Judgement(ResultRowStatus.MODE_MISMATCH, null, ResultDetail.OUT_OF_REACH, null)
    val matches = facts.matching(row.target)
    val entity = matches.singleOrNull()
    val rule = facts.rules[row.rule]
    val record = if (rule != null && entity != null) facts.records[rule.id to entity.id] else null
    val refusal: Pair<ResultRowStatus, String>? = when {
        rule == null -> ResultRowStatus.UNKNOWN_RULE to ResultDetail.UNKNOWN_RULE
        rule.status != ACTIVE_STATUS -> ResultRowStatus.RULE_NOT_ACTIVE to ResultDetail.RULE_NOT_ACTIVE
        matches.isEmpty() -> ResultRowStatus.UNKNOWN_ENTITY to ResultDetail.UNKNOWN_ENTITY
        matches.size > 1 -> ResultRowStatus.AMBIGUOUS_ENTITY to ResultDetail.AMBIGUOUS_ENTITY
        record == null -> ResultRowStatus.NOT_IN_SCOPE to ResultDetail.NOT_IN_SCOPE
        record.mode != ConformanceMode.AUTOMATED -> ResultRowStatus.MODE_MISMATCH to ResultDetail.MODE_MANUAL
        row.checkId != record.checkId -> ResultRowStatus.MODE_MISMATCH to ResultDetail.CHECK_ID_DIFFERS
        record.id in facts.stored -> ResultRowStatus.DUPLICATE to ResultDetail.DUPLICATE_STORED
        !claimed.add(record.id) -> ResultRowStatus.DUPLICATE to ResultDetail.DUPLICATE_IN_BATCH
        else -> null
    }
    return if (refusal == null) {
        Judgement(ResultRowStatus.ACCEPTED, entity, null, record?.id)
    } else {
        // An id names nothing the key already knows, and ids are sequential: a refused id row echoes no
        // entity, so the key cannot page the directory (CONTRACT.md 6.2, T-CR-10). DUPLICATE is a row it
        // could report on, so it keeps the echo like ACCEPTED.
        val echoed = entity.takeUnless { row.target is EntityTarget.Id && refusal.first != ResultRowStatus.DUPLICATE }
        Judgement(refusal.first, echoed, refusal.second, null)
    }
}

private suspend fun loadFacts(allRows: List<ValidRow>, reporterId: UInt, runId: String, bound: Boolean): BatchFacts {
    val rules = storedRules(allRows.map { it.rule }.toSet())
    val reach = if (bound) reachOf(allRows, rules) else null
    // A bound key's rows outside its reach are answered without resolving anything: their entities are never read.
    val rows = if (reach == null) allRows else allRows.filter { rowInReach(it, rules, reach) }
    val targets = rows.map { it.target }
    val identities = targets.filterIsInstance<EntityTarget.Identity>().distinct()
    val folded = identities.zip(foldIdentities(identities.map { ConformanceEntityRef(it.blueprint, it.identifier) })).toMap()
    val byIdentity = if (folded.isEmpty()) emptyMap() else entitiesByIdentity(folded.values.toSet())
    val byRepository = targets.filterIsInstance<EntityTarget.Repository>().map { it.address }.toSet()
        .let { if (it.isEmpty()) emptyMap() else entitiesByRepository(it) }
    val byId = targets.filterIsInstance<EntityTarget.Id>().map { it.id }.toSet()
        .let { if (it.isEmpty()) emptyMap() else entitiesById(it) }
    val resolved = BatchFacts(rules, byIdentity, folded, byRepository, byId, emptyMap(), emptySet(), reach)
    // Only the (rule, entity) pairs the batch names AND that resolved to one rule and one entity: exact, never a cross product.
    val pairs = rows.mapNotNull { row ->
        val rule = rules[row.rule]
        val entity = resolved.matching(row.target).singleOrNull()
        if (rule != null && entity != null) rule.id to entity.id else null
    }.toSet()
    val records = if (pairs.isEmpty()) emptyMap() else openRecords(pairs)
    val stored = if (records.isEmpty()) emptySet() else recordsWithRun(reporterId, runId, records.values.mapTo(HashSet()) { it.id })
    return BatchFacts(rules, byIdentity, folded, byRepository, byId, records, stored, reach)
}

private fun rowInReach(row: ValidRow, rules: Map<String, StoredRule>, reach: Set<Pair<UInt, String>>): Boolean {
    val rule = rules[row.rule] ?: return false
    return rule.checkId == row.checkId || (rule.id to row.checkId) in reach
}

/**
 * T-CR-13: the `(rule id, check id)` pairs of a BOUND key's rows that an override or a record (closed ones included) of the rule names.
 * A row whose check id is its rule's own is settled in memory and is not asked for; every other row is, in ONE statement
 * ([checkIdsInReach]) that is skipped only when there is none. A row of a rule that was never pushed is asked for as well, under rule id
 * [NO_RULE] (which no rule has, so it never hits): it runs the same statements as a row of an existing rule outside the reach. Rows are
 * deduplicated by the KEY they name, never by the rule id, so a batch of unknown keys asks as many questions as one of existing rules.
 */
private suspend fun reachOf(rows: List<ValidRow>, rules: Map<String, StoredRule>): Set<Pair<UInt, String>> {
    val unsettled = rows.map { it.rule to it.checkId }.distinct().mapNotNull { (key, checkId) ->
        val rule = rules[key]
        when {
            rule == null -> NO_RULE to checkId
            rule.checkId != checkId -> rule.id to checkId
            else -> null
        }
    }
    return if (unsettled.isEmpty()) emptySet() else checkIdsInReach(unsettled)
}

/** The rule id a never-pushed rule is asked for under ([reachOf]): sequence ids start at 1, so nothing is stored under it. */
private const val NO_RULE = 0u

private suspend fun storedRules(keys: Set<String>): Map<String, StoredRule> {
    val rules = ConformanceService.Rules
    return keys.chunked(IN_CHUNK).flatMap { chunk ->
        rules.select(rules.id, rules.key, rules.status, rules.checkId)
            .where { rules.key inList chunk.quantizedForInList(IN_CHUNK) }
            .map { it[rules.key] to StoredRule(it[rules.id].value, it[rules.status], it[rules.checkId]) }
            .toList()
    }.toMap()
}

/**
 * The live entities of the identities, in ONE query over the exact `(lower(blueprint), lower(identifier))` pairs (a row-value `IN`, never a
 * cross product of two lists). BOTH sides are the DATABASE's `lower(...)`: [wanted] was folded by [foldIdentities] (never Kotlin's
 * `lowercase()`, which differs for a Greek final sigma or a dotted capital I) and the stored side is selected, not recomputed, exactly what
 * `findByIdentity` compares, so both resolve one identity alike. Never `EntityService.findByIdentity` per row (200 transactions).
 */
private suspend fun entitiesByIdentity(wanted: Set<Pair<String, String>>): Map<Pair<String, String>, LiveEntity> {
    val entities = EntityService.Entities
    val blueprints = BlueprintService.Blueprints
    val lowerBlueprint = LowerCase(blueprints.identifier)
    val lowerIdentifier = LowerCase(entities.identifier)
    return wanted.chunked(IN_CHUNK).flatMap { chunk ->
        (entities innerJoin blueprints)
            .select(entities.id, blueprints.identifier, entities.identifier, lowerBlueprint, lowerIdentifier)
            .where {
                ((lowerBlueprint to lowerIdentifier) inList chunk.quantizedForInList(IN_CHUNK)) and
                    (entities.markedAsDeleted eq false) and (blueprints.markedAsDeleted eq false)
            }
            .map {
                (it[lowerBlueprint] to it[lowerIdentifier]) to
                    LiveEntity(it[entities.id].value, it[blueprints.identifier], it[entities.identifier])
            }
            .toList()
    }.toMap()
}

/** The live entities of these ids (active entity, active blueprint: the identity read's predicate), three scalar columns, one `IN` list. */
private suspend fun entitiesById(ids: Set<UInt>): Map<UInt, LiveEntity> {
    val entities = EntityService.Entities
    val blueprints = BlueprintService.Blueprints
    return ids.chunked(IN_CHUNK).flatMap { chunk ->
        val wanted = chunk.quantizedForInList(IN_CHUNK).map { EntityID(it, entities) }
        (entities innerJoin blueprints)
            .select(entities.id, blueprints.identifier, entities.identifier)
            .where { (entities.id inList wanted) and (entities.markedAsDeleted eq false) and (blueprints.markedAsDeleted eq false) }
            .map { it[entities.id].value to LiveEntity(it[entities.id].value, it[blueprints.identifier], it[entities.identifier]) }
            .toList()
    }.toMap()
}

/**
 * The live entities whose INDEXED (normalised) repository address is one of [addresses], grouped by address, AT MOST
 * [MAX_ENTITIES_PER_ADDRESS] per address (a window function over the address, lowest entity id first): two are enough to answer
 * `AMBIGUOUS_ENTITY`, and a hostile address held by thousands of entities never reads more than two rows. Raw SQL (the DSL has no window
 * functions); every value is a bound parameter, the only text built is the `?` list.
 */
private suspend fun entitiesByRepository(addresses: Set<String>): Map<String, List<LiveEntity>> =
    addresses.chunked(IN_CHUNK).flatMap { chunk ->
        val padded = chunk.quantizedForInList(IN_CHUNK)
        val marks = padded.joinToString(", ") { "?" }
        val sql = """
            SELECT x.repository, x.id, x.blueprint, x.identifier
            FROM (
                SELECT p.repository, e.id, b.identifier AS blueprint, e.identifier,
                       row_number() OVER (PARTITION BY p.repository ORDER BY e.id) AS n
                FROM conformance_repositories p
                JOIN entities e ON e.id = p.entity_id AND e.marked_as_deleted = false
                JOIN blueprints b ON b.id = e.blueprint_id AND b.marked_as_deleted = false
                WHERE p.repository IN ($marks)
            ) x
            WHERE x.n <= $MAX_ENTITIES_PER_ADDRESS
        """.trimIndent()
        val args: List<Pair<IColumnType<*>, Any?>> = padded.map { VarCharColumnType(MAX_REPOSITORY_LENGTH) to it }
        TransactionManager.current().exec(sql, args, StatementType.SELECT) { row ->
            checkNotNull(row.get(0, String::class.java)) to LiveEntity(
                checkNotNull(row.get(1, Int::class.javaObjectType)).toUInt(),
                checkNotNull(row.get(2, String::class.java)),
                checkNotNull(row.get(3, String::class.java)),
            )
        }?.toList().orEmpty().filterNotNull()
    }.groupBy({ it.first }, { it.second })

/** The OPEN records of exactly these `(rule id, entity id)` pairs (a row-value `IN`), by pair, with their mode and check id in force. */
private suspend fun openRecords(pairs: Set<Pair<UInt, UInt>>): Map<Pair<UInt, UInt>, OpenRecord> {
    val records = ConformanceService.Records
    return pairs.chunked(IN_CHUNK).flatMap { chunk ->
        val wanted = chunk.quantizedForInList(IN_CHUNK)
            .map { (rule, entity) -> EntityID(rule, ConformanceService.Rules) to EntityID(entity, EntityService.Entities) }
        records.select(records.id, records.ruleId, records.entityId, records.mode, records.checkId)
            .where { ((records.ruleId to records.entityId) inList wanted) and records.leftAt.isNull() }
            .map {
                (it[records.ruleId].value to it[records.entityId].value) to
                    OpenRecord(it[records.id].value, ConformanceMode.valueOf(checkNotNull(it[records.mode])), it[records.checkId])
            }
            .toList()
    }.toMap()
}

private suspend fun recordsWithRun(reporterId: UInt, runId: String, recordIds: Set<UInt>): Set<UInt> {
    val results = ConformanceService.Results
    return recordIds.chunked(IN_CHUNK).flatMap { chunk ->
        results.select(results.recordId)
            .where {
                (results.reporterId eq reporterId) and (results.runId eq runId) and
                    (results.recordId inList chunk.quantizedForInList(IN_CHUNK))
            }
            .map { it[results.recordId].value }
            .toList()
    }.toSet()
}

/**
 * Inserts the accepted rows as multi-row statements (`insertRows`, never `ON CONFLICT DO NOTHING`: under the lock a conflict cannot
 * happen, and if one did it must fail loudly rather than report ACCEPTED for a row that was not stored), then clears the pending re-check
 * flag of every record that got a decisive result (PASS, FAIL or NOT_APPLICABLE) checked at or after it (an `ERROR` never clears it, and
 * neither does any row of a discounted key: V59, read here, under the lock, by [isDiscountedReporter]).
 */
private suspend fun store(
    accepted: List<Pair<ValidRow, UInt>>,
    runId: String,
    reporterId: UInt,
    reporterName: String,
    createdAt: Long,
    resultsKept: Int,
) {
    if (accepted.isEmpty()) return
    val results = ConformanceService.Results
    results.insertRows(accepted) { (row, recordId) ->
        this[results.recordId] = recordId
        this[results.resultSource] = SOURCE_RUNNER
        this[results.verdict] = row.verdict.name
        this[results.checkedAt] = row.checkedAt
        this[results.evidenceUrl] = row.evidenceUrl
        this[results.note] = row.message
        this[results.reporterId] = reporterId
        this[results.reporterName] = reporterName
        this[results.createdAt] = createdAt
        this[results.checkId] = row.checkId
        this[results.runId] = runId
    }
    // Retention (2.88.0): in the same transaction, over the batch's distinct records (every row of it is a RUNNER row). The batch's own
    // rows stay whatever their checked_at, so ACCEPTED and a retry's DUPLICATE hold for the batch itself.
    trimResultsInTransaction(accepted.map { it.second to SOURCE_RUNNER }, resultsKept, ownRun = reporterId to runId)
    // A DISCOUNTED key's rows are stored (the record heads skip them) but never answer a person's re-check request: that stays pending.
    val decisive = accepted.filter { it.first.verdict != ConformanceVerdict.ERROR }
    if (decisive.isNotEmpty() && !isDiscountedReporter(reporterId)) clearRechecks(decisive)
}

/** Whether the key paired with the service account [reporterId] is discounted NOW: one constant statement, under the write lock. */
private suspend fun isDiscountedReporter(reporterId: UInt): Boolean = TransactionManager.current().exec(
    "SELECT EXISTS (SELECT 1 FROM integration_clients c WHERE c.service_user_id = ? AND c.results_discounted_at IS NOT NULL)",
    listOf(IntegerColumnType() to reporterId.toInt()),
    StatementType.SELECT,
) { row -> row.get(0, Boolean::class.javaObjectType) == true }?.toList()?.single() == true

private suspend fun clearRechecks(decisive: List<Pair<ValidRow, UInt>>) {
    if (decisive.isEmpty()) return
    val records = ConformanceService.Records
    val checkedAt = decisive.associate { (row, recordId) -> recordId to row.checkedAt }
    val cleared = records.select(records.id, records.recheckRequestedAt)
        .where { (records.id inList checkedAt.keys.quantizedForInList()) and records.recheckRequestedAt.isNotNull() }
        .map { it[records.id].value to checkNotNull(it[records.recheckRequestedAt]) }
        .toList()
        .filter { (recordId, requestedAt) -> checkedAt.getValue(recordId) >= requestedAt }
        .map { it.first }
    if (cleared.isNotEmpty()) records.update({ records.id inList cleared.quantizedForInList() }) { it[recheckRequestedAt] = null }
}
