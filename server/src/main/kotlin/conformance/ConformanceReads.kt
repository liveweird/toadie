package ch.nokillswit.conformance

import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.entities.EntityService
import ch.nokillswit.infra.db.ontologyReadTransaction
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.paging.applyPaging
import ch.nokillswit.infra.paging.inMemoryPage
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.infra.db.quantizedForInList
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import java.time.LocalDate

/**
 * The SPA-only reads of the conformance feature (`.claude/docs/conformance.md` "The people reads", section 6.10): the rule list and an
 * entity's records across rules. The per-rule reads (6.4, 6.6, 6.7) are the integration surface's own service calls, shared as they are.
 */

/** One row of `GET /api/v1/conformance/rules`: the rule's head plus how many records are CURRENT for it (open, live entities). */
@Serializable
data class ConformanceRuleListItem(
    val key: String,
    val name: String,
    val status: String,
    val url: String,
    val supersededBy: String?,
    val scopeHealth: String?,
    val lastReconciledAt: Long?,
    val recordCount: Int,
)

/**
 * One row of `GET /api/v1/entities/{id}/conformance`: a rule the entity is currently in scope of, with the entity's derived status
 * against it. `mode` is the mode in force for THIS entity (the rule's, or the entity's override's) and `overridden` says it is the
 * override's (Toadie's own member; 6.7's row has none). `latest` is the newest result of that mode (an attestation, or the runner's; null
 * until one exists), `dueOn` the next review's `YYYY-MM-DD` UTC date for a MANUAL record (null otherwise), `freshUntil` the instant an
 * AUTOMATED row's newest decisive result stops being fresh (null until one exists), `message` the runner's message of `latest` (an
 * AUTOMATED row only; Toadie's own member,
 * 6.7's `latest` has none) and `recheckRequestedAt` the instant of a pending re-check request (an AUTOMATED row only; null unless pending).
 * `waiver` is the waiver in force (6.7's, T-CR-6): non-null exactly when `status` is `EXEMPT`, which has no `dueOn` and no `freshUntil`.
 */
@Serializable
data class EntityConformanceRow(
    val key: String,
    val name: String,
    val url: String,
    val status: String,
    val mode: String,
    val overridden: Boolean,
    val latest: ConformanceLatest?,
    val dueOn: String?,
    val freshUntil: Long?,
    val message: String?,
    val recheckRequestedAt: Long?,
    val waiver: ConformanceWaiver?,
    /**
     * `true` on an AUTOMATED row whose newest decisive runner result came from a DISCOUNTED key (V59) and is ignored; otherwise null.
     * Present-only-when-true (the `deleted` of [ConformanceRuleBrief]'s idiom), so the MCP tool's rows keep their shape.
     */
    val discounted: Boolean? = null,
)

/**
 * A rule's head as the MCP `rule_summary` tool shows it beside 6.6's counts (`deleted` only when true), read by [summaryWithRule] in the
 * SAME snapshot as the counts. Scalar columns only: never `document` (it can be megabytes), so this is not a content read and takes no
 * ledger reservation. The rule's own `mode`; a record's can differ (an override).
 */
@Serializable
data class ConformanceRuleBrief(
    val name: String,
    val url: String,
    val status: String,
    val mode: String,
    val complyBy: String?,
    val supersededBy: String?,
    val deleted: Boolean?,
)

private val RULE_SORTABLE_COLUMNS: Map<String, Column<*>> = mapOf(
    "id" to ConformanceService.Rules.id,
    "key" to ConformanceService.Rules.key,
    "name" to ConformanceService.Rules.name,
    "status" to ConformanceService.Rules.status,
    "lastReconciledAt" to ConformanceService.Rules.lastReconciledAt,
)

/** The rule list's sortable whitelist, the one `parsePaging` validates against (default `key` ascending, `id` the tiebreaker). */
val CONFORMANCE_RULE_SORT_FIELDS: Set<String> = RULE_SORTABLE_COLUMNS.keys

/**
 * `GET /api/v1/conformance/rules`: the standard paged list over the mirror, deleted rules excluded. One repeatable-read snapshot holds
 * the page's count, its rows and the per-rule record counts. No row selects `document` (it can be megabytes and a list never needs it),
 * and the record count is one grouped read over identity columns for the page's rule ids only.
 */
suspend fun ConformanceService.listRules(paging: PageRequest): PageResponse<ConformanceRuleListItem> {
    val rules = ConformanceService.Rules
    val live = rules.deleted eq false
    return ontologyReadTransaction(database) {
        val total = rules.selectAll().where { live }.count()
        val rows = rules.select(
            rules.id, rules.key, rules.name, rules.status, rules.url, rules.supersededBy, rules.scopeHealth, rules.lastReconciledAt,
        ).where { live }.applyPaging(paging, RULE_SORTABLE_COLUMNS).toList()
        val counts = currentRecordCounts(rows.map { it[rules.id].value })
        paging.toPage(
            rows.map {
                ConformanceRuleListItem(
                    key = it[rules.key],
                    name = it[rules.name],
                    status = it[rules.status],
                    url = it[rules.url],
                    supersededBy = it[rules.supersededBy],
                    scopeHealth = it[rules.scopeHealth],
                    lastReconciledAt = it[rules.lastReconciledAt],
                    recordCount = counts[it[rules.id].value] ?: 0,
                )
            },
            total,
        )
    }
}

/** The CURRENT records (open, of live entities) of each of [ruleIds], zero counts absent. Runs inside the caller's transaction. */
private suspend fun currentRecordCounts(ruleIds: List<UInt>): Map<UInt, Int> {
    if (ruleIds.isEmpty()) return emptyMap()
    val stored = ConformanceService.Records
    val entities = EntityService.Entities
    val blueprints = BlueprintService.Blueprints
    val perRule = stored.id.count()
    return (stored innerJoin entities innerJoin blueprints)
        .select(stored.ruleId, perRule)
        .where {
            (stored.ruleId inList ruleIds.quantizedForInList()) and stored.leftAt.isNull() and
                (entities.markedAsDeleted eq false) and (blueprints.markedAsDeleted eq false)
        }
        .groupBy(stored.ruleId)
        .toList()
        .associate { it[stored.ruleId].value to it[perRule].toInt() }
}

/** One of an entity's open records, before its status is derived. */
private class EntityRecordRow(
    val recordId: UInt,
    val ruleId: UInt,
    /** The waiver naming this entity under the rule — its row id, and its last day (in force or not) — when one was ever pushed. */
    val waiver: Pair<Long, LocalDate>?,
    val enteredAt: Long,
    val rule: RuleFacts,
    val overridden: Boolean,
    val key: String,
    val name: String,
    val url: String,
    val recheckRequestedAt: Long?,
)

/**
 * `GET /api/v1/entities/{id}/conformance`: the rules the entity is CURRENTLY in scope of, worst status first and then by rule key, in
 * the standard page envelope (every rule at most once, bounded by `conformance.maxRules`, so the page is cut in memory). The status is
 * derived per row exactly as the rule's own records list derives it ([conformanceStatus]); a row's newest result of its mode in force (an
 * attestation, or the runner's) is read in the same snapshot (heads for every ACTIVE record, evidence URL, reporter and runner message
 * for the page's rows only). Null = the entity does not
 * exist or is soft-deleted (a `404`). Reads scalar columns only and takes no ledger reservation, like [records].
 */
suspend fun ConformanceService.entityRecords(entityId: UInt, paging: PageRequest): PageResponse<EntityConformanceRow>? {
    val now = clock()
    val stored = ConformanceService.Records
    val rules = ConformanceService.Rules
    val entities = EntityService.Entities
    val blueprints = BlueprintService.Blueprints
    return ontologyReadTransaction(database) {
        (entities innerJoin blueprints).select(entities.id)
            .where { (entities.id eq entityId) and (entities.markedAsDeleted eq false) and (blueprints.markedAsDeleted eq false) }
            .singleOrNull() ?: return@ontologyReadTransaction null
        val waiversByRule = waiversOfEntity(entityId)
        val open = (stored innerJoin rules)
            .select(
                stored.id, rules.id, stored.enteredAt, stored.recheckRequestedAt, stored.mode, stored.cadenceDays, stored.freshnessDays,
                stored.overridden, rules.key, rules.name, rules.url, rules.status, rules.complyBy,
            )
            .where { (stored.entityId eq entityId) and stored.leftAt.isNull() and (rules.deleted eq false) }
            .map {
                EntityRecordRow(
                    recordId = it[stored.id].value,
                    ruleId = it[rules.id].value,
                    waiver = waiversByRule[it[rules.id].value],
                    enteredAt = it[stored.enteredAt],
                    // The enforcement IN FORCE for this entity: the record's own columns (the rule's, or its override's), never the rule's.
                    rule = RuleFacts(
                        status = it[rules.status],
                        mode = ConformanceMode.valueOf(checkNotNull(it[stored.mode])),
                        complyBy = it[rules.complyBy]?.let(LocalDate::parse),
                        cadenceDays = it[stored.cadenceDays],
                        freshnessDays = it[stored.freshnessDays],
                    ),
                    overridden = it[stored.overridden],
                    key = it[rules.key],
                    name = it[rules.name],
                    url = it[rules.url],
                    recheckRequestedAt = it[stored.recheckRequestedAt],
                )
            }
            .toList()
        val active = open.filter { it.rule.status == ACTIVE_STATUS }
        fun recordIdsOf(mode: ConformanceMode) = active.filter { it.rule.mode == mode }.map { it.recordId }
        // The people's view reads the runner heads WITH the discount marker (a head of a discounted key's result is never there).
        val runner = markedRunnerHeadsOf(recordIdsOf(ConformanceMode.AUTOMATED))
        val heads = latestHeadsOf(recordIdsOf(ConformanceMode.MANUAL)) + runner.heads
        val derived = open
            .map { row ->
                val head = heads[row.recordId]
                val facts = RecordFacts(leftAt = null, enteredAt = row.enteredAt, exemptUntil = row.waiver?.second)
                row to conformanceStatus(facts, row.rule, head?.toLatestVerdict(), now)
            }
            .filter { (_, standing) -> standing.status != ConformanceStatus.CLOSED }
            .sortedWith(compareBy({ it.second.status.ordinal }, { it.first.key }))
        val (pageRows, total) = inMemoryPage(derived, paging.page, paging.pageSize)
        val details = latestDetails(pageRows.mapNotNull { heads[it.first.recordId] })
        val automatedHeads = pageRows.filter { it.first.rule.mode == ConformanceMode.AUTOMATED }.mapNotNull { heads[it.first.recordId] }
        val messages = runnerMessages(automatedHeads.map { it.resultId })
        val waivers = waiverDetails(pageRows.filter { it.second.status == ConformanceStatus.EXEMPT }.mapNotNull { it.first.waiver?.first })
        paging.toPage(
            pageRows.map { (row, standing) ->
                val automated = row.rule.mode == ConformanceMode.AUTOMATED
                EntityConformanceRow(
                    key = row.key,
                    name = row.name,
                    url = row.url,
                    status = standing.status.name,
                    mode = row.rule.mode.name,
                    overridden = row.overridden,
                    latest = details[row.recordId],
                    dueOn = standing.dueOn?.toString(),
                    freshUntil = standing.freshUntil,
                    message = if (automated) heads[row.recordId]?.let { messages[it.resultId] } else null,
                    recheckRequestedAt = if (automated) row.recheckRequestedAt else null,
                    waiver = if (standing.status == ConformanceStatus.EXEMPT) row.waiver?.first?.let(waivers::get) else null,
                    discounted = if (automated && row.recordId in runner.discounted) true else null,
                )
            },
            total,
        )
    }
}
