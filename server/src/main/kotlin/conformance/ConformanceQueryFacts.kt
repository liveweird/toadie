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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Join
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.r2dbc.select
import java.time.LocalDate

/**
 * What the entity query metas `$rules` and `$violations` read from conformance (`.claude/docs/entity-query-language.md` "Conformance
 * metas", `.claude/docs/conformance.md` "Query metas"). `entities/` only knows [ConformanceFactsSource]; this is the one implementation,
 * handed to `EntityService` by the composition root while conformance is enabled.
 *
 * It runs in the CALLER's read transaction (the graph's or the conversion export's), after that read took its `entity-query` permit and
 * loaded the workspace, and charges the caller's ledger reservation BEFORE each record is kept ([RULES_RECORD_BYTES], or
 * [VIOLATIONS_RECORD_BYTES] when `$violations` is read). Every statement text is constant: bound values only, never a list sized by the
 * input (a statement text is cached per pooled connection and never evicted).
 *
 *  - `$rules`: the current records (open, of live entities) of every ACTIVE, not deleted rule, as (entity id, rule key). EXEMPT ones count.
 *  - `$violations`: the same records with the enforcement in force and the waiver naming the entity, judged by the ONE [conformanceStatus]
 *    function with the facts built exactly as the records page builds them ([currentView]'s), against the two workspace-wide head reads;
 *    a record NON_COMPLIANT or STALE is a violation, an EXEMPT or NOT_APPLICABLE one never is.
 *
 * More than [maxRecords] current records is refused with a query-shaped `WORKSPACE_TOO_LARGE` `400` carrying its own message (D4): the
 * statements are bounded by the 30-second statement timeout, and the work is typically about one second at the cap.
 */
internal class ConformanceQueryFacts(
    /** The feature clock (`conformanceClock`): the SAME `today` and `now` the records pages derive their statuses with. */
    private val clock: () -> Long,
    /** The record cap, resolved on every read — a test seam beside [ch.nokillswit.entityquery.MAX_QUERY_CONFORMANCE_RECORDS]. */
    private val maxRecords: () -> Int,
) : ConformanceFactsSource {

    /** An ACTIVE rule's key and grace date: the two facts of a rule a record's status needs besides its own columns. */
    private class ActiveRule(val key: String, val complyBy: LocalDate?)

    /** One current record before its status is derived (`$violations` only). */
    private class Pending(
        val recordId: UInt,
        val ruleId: UInt,
        val entityId: UInt,
        val enteredAt: Long,
        val mode: ConformanceMode,
        val cadenceDays: Int?,
        val freshnessDays: Int?,
        val exemptUntil: LocalDate?,
    )

    override suspend fun load(reads: QueryConformanceReads, reservation: ReadLedger.Reservation): ConformanceFacts {
        val rules = activeRules()
        return if (reads.violations) withStatus(reads, rules, reservation) else membership(rules, reservation)
    }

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

    /** OPEN records of ACTIVE, not deleted rules whose entity and blueprint are live: what `currentView` and the rule list count. */
    private fun currentRecords(): Op<Boolean> {
        val stored = ConformanceService.Records
        val rules = ConformanceService.Rules
        return stored.leftAt.isNull() and (rules.status eq ACTIVE_STATUS) and (rules.deleted eq false) and
            (EntityService.Entities.markedAsDeleted eq false) and (BlueprintService.Blueprints.markedAsDeleted eq false)
    }

    /** `$rules` alone: (entity id, rule id) of at most [maxRecords] current records. */
    private suspend fun membership(rules: Map<UInt, ActiveRule>, reservation: ReadLedger.Reservation): ConformanceFacts {
        val stored = ConformanceService.Records
        val cap = maxRecords()
        val byEntity = HashMap<UInt, MutableList<String>>()
        var count = 0
        currentJoin().select(stored.entityId, stored.ruleId).where { currentRecords() }.limit(cap + 1).collect { row ->
            admit(++count, cap, reservation, RULES_RECORD_BYTES)
            val rule = rules[row[stored.ruleId].value] ?: return@collect
            byEntity.getOrPut(row[stored.entityId].value) { ArrayList(1) } += rule.key
        }
        return ConformanceFacts(rulesByEntity = byEntity, violationsByEntity = emptyMap())
    }

    /** `$violations` (and `$rules` when asked): the records with their enforcement and waiver, then both head reads, then the status. */
    private suspend fun withStatus(
        reads: QueryConformanceReads,
        rules: Map<UInt, ActiveRule>,
        reservation: ReadLedger.Reservation,
    ): ConformanceFacts {
        val pending = pendingRecords(maxRecords(), reservation)
        val modes = pending.mapTo(HashSet()) { it.mode }
        // One head read per mode present, each an index-ordered top-1 per record (see `newestAttestationSql`/`newestRunnerHeadSql`).
        val heads = (if (ConformanceMode.MANUAL in modes) latestHeadsOfCurrentRecords() else emptyMap()) +
            (if (ConformanceMode.AUTOMATED in modes) latestRunnerHeadsOfCurrentRecords() else emptyMap())
        val now = clock()
        val rulesByEntity = HashMap<UInt, MutableList<String>>()
        val violationsByEntity = HashMap<UInt, MutableList<String>>()
        pending.forEach { record ->
            val rule = rules[record.ruleId] ?: return@forEach
            if (reads.rules) rulesByEntity.getOrPut(record.entityId) { ArrayList(1) } += rule.key
            val facts = RuleFacts(ACTIVE_STATUS, record.mode, rule.complyBy, record.cadenceDays, record.freshnessDays)
            val standing = conformanceStatus(
                RecordFacts(leftAt = null, enteredAt = record.enteredAt, exemptUntil = record.exemptUntil),
                facts, heads[record.recordId]?.toLatestVerdict(), now,
            )
            if (standing.status in VIOLATING_STATUSES) violationsByEntity.getOrPut(record.entityId) { ArrayList(1) } += rule.key
        }
        return ConformanceFacts(rulesByEntity, violationsByEntity)
    }

    private suspend fun pendingRecords(cap: Int, reservation: ReadLedger.Reservation): List<Pending> {
        val stored = ConformanceService.Records
        val waivers = ConformanceService.Waivers
        val records = ArrayList<Pending>()
        currentJoin().leftJoinWaivers()
            .select(
                stored.id, stored.ruleId, stored.entityId, stored.enteredAt, stored.mode, stored.cadenceDays, stored.freshnessDays,
                waivers.until,
            )
            .where { currentRecords() }
            .limit(cap + 1)
            .collect { row ->
                admit(records.size + 1, cap, reservation, VIOLATIONS_RECORD_BYTES)
                records += Pending(
                    recordId = row[stored.id].value,
                    ruleId = row[stored.ruleId].value,
                    entityId = row[stored.entityId].value,
                    enteredAt = row[stored.enteredAt],
                    mode = ConformanceMode.valueOf(checkNotNull(row[stored.mode])),
                    cadenceDays = row[stored.cadenceDays],
                    freshnessDays = row[stored.freshnessDays],
                    // The waiver naming this entity under the rule (a LEFT join); an ended one is inert in the status function.
                    exemptUntil = row.getOrNull(waivers.until)?.let(LocalDate::parse),
                )
            }
        return records
    }

    /** Refuses the [count]th record when it is past [cap], else books its bytes on the read's reservation BEFORE the record is kept. */
    private fun admit(count: Int, cap: Int, reservation: ReadLedger.Reservation, bytes: Long) {
        if (count > cap) {
            throw EntityQueryInvalidException(
                listOf(
                    QueryDiagnostic(
                        code = QueryDiagnosticCodes.WORKSPACE_TOO_LARGE,
                        message = "More than $cap conformance records are current across the active rules — " +
                            "\$rules and \$violations cannot be read; a query that reads neither is unaffected",
                    ),
                ),
            )
        }
        reservation.reserve(bytes)
    }

    private companion object {
        /**
         * The estimated heap of one kept `$rules` record: its entry in the by-entity-id map and list (64) plus the share of the re-keyed
         * `(blueprint, identifier)` copy `EntityConformanceFacts.kt` builds from it (64), which is charged here rather than separately.
         */
        const val RULES_RECORD_BYTES = 128L

        /**
         * The estimated heap of one kept `$violations` record: its enforcement and waiver facts, its head and its list slots (about
         * 256), plus the same re-key share (64, up to twice: once per map) and headroom — charged here, the re-key not separately.
         */
        const val VIOLATIONS_RECORD_BYTES = 512L

        val VIOLATING_STATUSES = setOf(ConformanceStatus.NON_COMPLIANT, ConformanceStatus.STALE)
    }
}
