package ch.nokillswit.conformance

import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.entities.ConformanceFacts
import ch.nokillswit.entities.ConformanceFactsSource
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entityquery.QueryConformanceReads
import ch.nokillswit.entityquery.EntityQueryInvalidException
import ch.nokillswit.entityquery.QueryDiagnostic
import ch.nokillswit.entityquery.QueryDiagnosticCodes
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.db.quantizedForInList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.Join
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import java.time.LocalDate

/**
 * What the entity query metas `$rules` and `$violations` read from conformance (`.claude/docs/entity-query-language.md` "Conformance
 * metas", `.claude/docs/conformance.md` "Query metas"). `entities/` only knows [ConformanceFactsSource]; this is the one implementation,
 * handed to `EntityService` by the composition root while conformance is enabled.
 *
 * It runs in the CALLER's read transaction (the graph's or the conversion export's), after that read took its `entity-query` permit and
 * loaded the workspace, and charges the caller's ledger reservation BEFORE each fact is kept ([FACT_ENTITY_BYTES] for an entity's first
 * key in a map, [FACT_KEY_BYTES] for every key). Every statement text is constant: bound values only, never a list sized by the input
 * (a statement text is cached per pooled connection and never evicted).
 *
 *  - `$rules`: the current records (open, of live entities) of every ACTIVE, not deleted rule, as (entity id, rule key). EXEMPT ones count.
 *  - `$violations`: the same records with the enforcement in force and the waiver naming the entity, judged by the ONE [conformanceStatus]
 *    function with the facts built exactly as the records page builds them ([currentView]'s); a record NON_COMPLIANT or STALE is a
 *    violation, an EXEMPT or NOT_APPLICABLE one never is. ONE statement ([conformanceQueryFactsSql]) streams one row per record,
 *    its newest result beside it, and nothing but the verdict's key is kept: no workspace-wide record list, no head map.
 *
 * A query that NAMES its rules (`'ADR-0042' IN s.$rules`, [QueryConformanceReads.ruleKeys] / [QueryConformanceReads.violationKeys]) reads
 * only those rules' records: `rule_id IN (…)`, the list padded to a power of two ([quantizedForInList]) so at most `log2(rules) + 1`
 * texts exist per statement. `$violations` takes the status pass over its selection and `$rules` rides it only when its selection is the
 * SAME one; otherwise `$rules` has its own membership pass. The cap counts the records of ONE pass.
 *
 * More than [maxRecords] current records in a pass is refused with a query-shaped `WORKSPACE_TOO_LARGE` `400` carrying its own message
 * (D4): the statements are bounded by the 30-second statement timeout, and the work is typically about one second at the cap.
 */
internal class ConformanceQueryFacts(
    /** The feature clock (`conformanceClock`): the SAME `today` and `now` the records pages derive their statuses with. */
    private val clock: () -> Long,
    /** The record cap, resolved on every read — a test seam beside [ch.nokillswit.entityquery.MAX_QUERY_CONFORMANCE_RECORDS]. */
    private val maxRecords: () -> Int,
) : ConformanceFactsSource {

    /** An ACTIVE rule's key and grace date: the two facts of a rule a record's status needs besides its own columns. */
    private class ActiveRule(val key: String, val complyBy: LocalDate?)

    /** One current record as [conformanceQueryFactsSql] returns it: the record, its waiver and the newest result its mode reads. */
    private class StatusRow(
        val entityId: UInt,
        val ruleId: UInt,
        val enteredAt: Long,
        val mode: ConformanceMode,
        val cadenceDays: Int?,
        val freshnessDays: Int?,
        val exemptUntil: LocalDate?,
        val latest: LatestVerdict?,
    )

    override suspend fun load(reads: QueryConformanceReads, reservation: ReadLedger.Reservation): ConformanceFacts {
        val rules = activeRules()
        val ruleSelection = if (reads.rules) select(rules, reads.ruleKeys) else NO_RULES
        val violationSelection = if (reads.violations) select(rules, reads.violationKeys) else NO_RULES
        // `$rules` rides the status pass only when it asks for exactly the records that pass reads.
        val rulesRideStatus = reads.rules && violationSelection != NO_RULES && ruleSelection == violationSelection
        var rulesByEntity: Map<UInt, List<String>> = emptyMap()
        var violationsByEntity: Map<UInt, List<String>> = emptyMap()
        if (violationSelection != NO_RULES) {
            val judged = withStatus(rules, violationSelection, collectRules = rulesRideStatus, reservation)
            violationsByEntity = judged.violationsByEntity
            if (rulesRideStatus) rulesByEntity = judged.rulesByEntity
        }
        if (reads.rules && !rulesRideStatus && ruleSelection != NO_RULES) rulesByEntity = membership(rules, ruleSelection, reservation)
        return ConformanceFacts(rulesByEntity, violationsByEntity)
    }

    /**
     * The ids of the ACTIVE rules a meta reads: every one (null) when the query could tell any key apart, else the ones whose key is
     * EXACTLY one of [keys] (a key naming no active rule selects nothing, and a meta that selects nothing runs no statement).
     */
    private fun select(rules: Map<UInt, ActiveRule>, keys: Set<String>?): Set<UInt>? =
        if (keys == null) null else rules.filterValues { it.key in keys }.keys

    private suspend fun activeRules(): Map<UInt, ActiveRule> {
        val rules = ConformanceService.Rules
        return rules.select(rules.id, rules.key, rules.complyBy)
            .where { (rules.status eq ACTIVE_STATUS) and (rules.deleted eq false) }
            .map { it[rules.id].value to ActiveRule(it[rules.key], it[rules.complyBy]?.let(LocalDate::parse)) }
            .toList().toMap()
    }

    /** The records [currentRecords] selects over: record, rule, live entity, live blueprint. */
    private fun currentJoin(): Join {
        val stored = ConformanceService.Records
        return stored.innerJoin(ConformanceService.Rules).innerJoin(EntityService.Entities).innerJoin(BlueprintService.Blueprints)
    }

    /**
     * OPEN records of ACTIVE, not deleted rules whose entity and blueprint are live: what `currentView` and the rule list count, of the
     * [selection]'s rules only (null = every rule). The id list is padded ([quantizedForInList]): the statement text follows its bucket.
     */
    private fun currentRecords(selection: Set<UInt>?): Op<Boolean> {
        val stored = ConformanceService.Records
        val rules = ConformanceService.Rules
        val current = stored.leftAt.isNull() and (rules.status eq ACTIVE_STATUS) and (rules.deleted eq false) and
            (EntityService.Entities.markedAsDeleted eq false) and (BlueprintService.Blueprints.markedAsDeleted eq false)
        return if (selection == null) current else current and (stored.ruleId inList selection.quantizedForInList())
    }

    /** `$rules` alone: (entity id, rule id) of at most [maxRecords] current records of the [selection]'s rules (null = all). */
    private suspend fun membership(
        rules: Map<UInt, ActiveRule>,
        selection: Set<UInt>?,
        reservation: ReadLedger.Reservation,
    ): Map<UInt, List<String>> {
        val stored = ConformanceService.Records
        val cap = maxRecords()
        val byEntity = HashMap<UInt, MutableList<String>>()
        var count = 0
        currentJoin().select(stored.entityId, stored.ruleId).where { currentRecords(selection) }.limit(cap + 1).collect { row ->
            admit(++count, cap, selection)
            val rule = rules[row[stored.ruleId].value] ?: return@collect
            byEntity.keep(row[stored.entityId].value, rule.key, reservation)
        }
        return byEntity
    }

    /**
     * `$violations` (and `$rules` when asked): ONE statement streams the current records with their enforcement, waiver and newest
     * result, and each row is judged and folded as it arrives. The cheap refusal comes first: the bounded count of the same records
     * (no result probe) refuses an over-cap workspace without the statement ever running; the running count of the stream stays the
     * authority.
     */
    private suspend fun withStatus(
        rules: Map<UInt, ActiveRule>,
        selection: Set<UInt>?,
        collectRules: Boolean,
        reservation: ReadLedger.Reservation,
    ): ConformanceFacts {
        val stored = ConformanceService.Records
        val cap = maxRecords()
        if (currentJoin().select(stored.id).where { currentRecords(selection) }.limit(cap + 1).count() > cap) admit(cap + 1, cap, selection)
        val now = clock()
        val rulesByEntity = HashMap<UInt, MutableList<String>>()
        val violationsByEntity = HashMap<UInt, MutableList<String>>()
        var count = 0
        statusRows(cap, selection).collect { record ->
            admit(++count, cap, selection)
            val rule = rules[record.ruleId] ?: return@collect
            if (collectRules) rulesByEntity.keep(record.entityId, rule.key, reservation)
            val standing = conformanceStatus(
                RecordFacts(leftAt = null, enteredAt = record.enteredAt, exemptUntil = record.exemptUntil),
                RuleFacts(ACTIVE_STATUS, record.mode, rule.complyBy, record.cadenceDays, record.freshnessDays),
                record.latest, now,
            )
            if (standing.status in VIOLATING_STATUSES) violationsByEntity.keep(record.entityId, rule.key, reservation)
        }
        return ConformanceFacts(rulesByEntity, violationsByEntity)
    }

    /**
     * The rows of [conformanceQueryFactsSql], at most [cap] + 1, as a stream (the mapper runs per row as the collector pulls it; nothing
     * is listed). The head is chosen HERE by the record's mode, exactly as the due read does: a MANUAL record's is its newest
     * attestation, an AUTOMATED record's its newest decisive runner result, or with none its newest `ERROR`.
     */
    private suspend fun statusRows(cap: Int, selection: Set<UInt>?): Flow<StatusRow> {
        val ruleIds = selection?.quantizedForInList().orEmpty()
        val args: List<Pair<IColumnType<*>, Any?>> =
            ruleIds.map { IntegerColumnType() to it.toInt() } + (IntegerColumnType() to cap + 1)
        val rows = TransactionManager.current().exec(conformanceQueryFactsSql(ruleIds.size), args, StatementType.SELECT) { row ->
            val mode = ConformanceMode.valueOf(checkNotNull(row.get(3, String::class.java)))
            StatusRow(
                entityId = checkNotNull(row.get(0, Int::class.javaObjectType)).toUInt(),
                ruleId = checkNotNull(row.get(1, Int::class.javaObjectType)).toUInt(),
                enteredAt = checkNotNull(row.get(2, Long::class.javaObjectType)),
                mode = mode,
                cadenceDays = row.get(4, Int::class.javaObjectType),
                freshnessDays = row.get(5, Int::class.javaObjectType),
                // The waiver naming this entity under the rule (a LEFT join); an ended one is inert in the status function.
                exemptUntil = row.get(6, String::class.java)?.let(LocalDate::parse),
                latest = when (mode) {
                    ConformanceMode.MANUAL -> latestOf(row.get(7, String::class.java), row.get(8, Long::class.javaObjectType))
                    ConformanceMode.AUTOMATED ->
                        latestOf(row.get(9, String::class.java), row.get(10, Long::class.javaObjectType))
                            ?: row.get(11, Long::class.javaObjectType)?.let { LatestVerdict(ConformanceVerdict.ERROR, it) }
                },
            )
        }
        return rows?.filterNotNull() ?: emptyFlow()
    }

    private fun latestOf(verdict: String?, checkedAt: Long?): LatestVerdict? =
        if (verdict != null && checkedAt != null) LatestVerdict(ConformanceVerdict.valueOf(verdict), checkedAt) else null

    /** Books [key] under [entity] on the read's reservation BEFORE it is kept: an entity's first key also pays its map entry. */
    private fun MutableMap<UInt, MutableList<String>>.keep(entity: UInt, key: String, reservation: ReadLedger.Reservation) {
        val keys = get(entity)
        reservation.reserve(if (keys == null) FACT_ENTITY_BYTES + FACT_KEY_BYTES else FACT_KEY_BYTES)
        (keys ?: ArrayList<String>(1).also { put(entity, it) }) += key
    }

    /** Refuses the [count]th record of a pass over the [selection]'s rules (null = all) when it is past [cap]. */
    private fun admit(count: Int, cap: Int, selection: Set<UInt>?) {
        if (count > cap) {
            val across = if (selection == null) "the active rules" else "the rules the query names"
            throw EntityQueryInvalidException(
                listOf(
                    QueryDiagnostic(
                        code = QueryDiagnosticCodes.WORKSPACE_TOO_LARGE,
                        message = "More than $cap conformance records are current across $across — " +
                            "\$rules and \$violations cannot be read; a query that reads neither is unaffected, " +
                            "and a query that names its rules ('ADR-0042' IN n.\$rules) reads only their conformance records",
                    ),
                ),
            )
        }
    }

    private companion object {
        /**
         * The estimated heap of ONE rule key kept under an entity, in one map: its slot in the by-entity-id list (4-8 bytes) and in the
         * re-keyed `JsonArray`'s list (4-8; `EntityConformanceFacts.kt`), rounded up with headroom to 16. The key String itself is the
         * rule's own, shared by every record of the rule, and its `JsonPrimitive` is one per distinct key: neither is per record.
         */
        const val FACT_KEY_BYTES = 16L

        /**
         * The estimated heap of ONE entity's entry in one map: the by-id `HashMap` node (32), the boxed id (16) and the list (24) with its
         * first array (24) is about 96, and the re-keyed copy `EntityConformanceFacts.kt` builds from it is a node (32), the
         * `(blueprint, identifier)` pair (24), the `JsonArray` (16), its list (24) and array (24), about 120: 216, rounded up to 256.
         * The identity Strings are the workspace rows' own, not copied.
         */
        const val FACT_ENTITY_BYTES = 256L

        /** A selection of no rule at all: the meta reads nothing and runs no statement (null is the other extreme, every rule). */
        val NO_RULES: Set<UInt> = emptySet()

        val VIOLATING_STATUSES = setOf(ConformanceStatus.NON_COMPLIANT, ConformanceStatus.STALE)
    }
}

/**
 * The SQL text of the `$violations` read (`?` placeholders for the row limit and, when [ruleSlots] is above 0, that many rule ids ahead
 * of it: a read that names its rules takes `AND r.rule_id IN (…)`, driven by `uq_conformance_records_open`): internal so a plan test
 * can EXPLAIN exactly the shipped statement. Built like [dueSql]: raw SQL because the DSL has no `LATERAL`, and its literals
 * (`'ATTESTATION'`, `'RUNNER'`, `'ERROR'`, the verdict lists) are LITERALS, never parameters (a generic plan cannot prove a partial
 * index's predicate from one).
 *
 * One row per CURRENT record (open, of an ACTIVE, not deleted rule, of a live entity and blueprint), the waiver naming the entity under
 * the rule (the unique index `uq_conformance_waivers_entity`) and three index-ordered top-1 probes, each guarded by the record's own mode
 * so only the one its mode reads is ever run (a one-time filter on the outer column, like [newestRunnerHeadSql]'s `d.id IS NULL`):
 *
 *  - `a`: the newest attestation, `idx_conformance_results_record` ([newestAttestationSql]'s probe);
 *  - `d`: the newest decisive runner result of the record's own check id, `idx_conformance_results_runner_decisive`;
 *  - `x`: the newest runner `ERROR`, only when there is no `d`, `idx_conformance_results_runner_error` ([newestRunnerHeadSql]'s probes).
 *
 * Both runner probes skip the rows of a DISCOUNTED reporter ([DISCOUNTED_REPORTERS_SQL]), exactly as the head does. The status is NOT
 * computed here: [conformanceStatus] is the one status function. Columns: entity id, rule id, entered at, mode, cadence days, freshness
 * days, waiver until, attestation verdict and time, decisive verdict and time, error time.
 */
internal fun conformanceQueryFactsSql(ruleSlots: Int = 0): String {
    val decisive = decisiveVerdictSqlList()
    val attested = ATTESTATION_VERDICTS.joinToString(", ") { "'$it'" }
    val error = ConformanceVerdict.ERROR.name
    val manual = ConformanceMode.MANUAL.name
    val automated = ConformanceMode.AUTOMATED.name
    val counted = "AND y.reporter_id NOT IN ($DISCOUNTED_REPORTERS_SQL)"
    // A narrowed read: the rules' ids, one `?` per slot (a power-of-two bucket, the padding a repeat of a value the list holds).
    val named = if (ruleSlots > 0) "AND r.rule_id IN (${List(ruleSlots) { "?" }.joinToString(", ")})" else ""
    return """
        SELECT r.entity_id, r.rule_id, r.entered_at, r.mode, r.cadence_days, r.freshness_days, w.until,
               a.verdict, a.checked_at, d.verdict, d.checked_at, x.checked_at
        FROM conformance_records r
        JOIN conformance_rules u ON u.id = r.rule_id AND u.status = '$ACTIVE_STATUS' AND u.deleted = false
        JOIN entities e ON e.id = r.entity_id AND e.marked_as_deleted = false
        JOIN blueprints b ON b.id = e.blueprint_id AND b.marked_as_deleted = false
        LEFT JOIN conformance_waivers w
               ON w.rule_id = r.rule_id AND w.blueprint_key = lower(b.identifier) AND w.identifier_key = lower(e.identifier)
        LEFT JOIN LATERAL (
            SELECT y.verdict, y.checked_at
            FROM conformance_results y
            WHERE r.mode = '$manual' AND y.record_id = r.id AND y.source = '$SOURCE_ATTESTATION' AND y.verdict IN ($attested)
            ORDER BY y.checked_at DESC, y.id DESC
            LIMIT 1
        ) a ON TRUE
        LEFT JOIN LATERAL (
            SELECT y.id, y.verdict, y.checked_at
            FROM conformance_results y
            WHERE r.mode = '$automated' AND y.record_id = r.id AND y.check_id = r.check_id AND y.source = '$SOURCE_RUNNER'
              AND y.verdict IN ($decisive) $counted
            ORDER BY y.checked_at DESC, y.id DESC
            LIMIT 1
        ) d ON TRUE
        LEFT JOIN LATERAL (
            SELECT y.checked_at
            FROM conformance_results y
            WHERE r.mode = '$automated' AND d.id IS NULL AND y.record_id = r.id AND y.check_id = r.check_id
              AND y.source = '$SOURCE_RUNNER' AND y.verdict = '$error' $counted
            ORDER BY y.checked_at DESC, y.id DESC
            LIMIT 1
        ) x ON TRUE
        WHERE r.left_at IS NULL $named
        LIMIT ?
    """.trimIndent()
}
