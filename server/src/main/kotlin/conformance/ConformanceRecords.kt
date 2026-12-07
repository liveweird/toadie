package ch.nokillswit.conformance

import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.entities.EntityService
import ch.nokillswit.infra.db.lowerByDatabase
import ch.nokillswit.infra.db.ontologyReadTransaction
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.paging.inMemoryPage
import io.ktor.server.plugins.BadRequestException
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.r2dbc.select
import java.time.LocalDate

/**
 * The read side of a rule's records (`.claude/docs/conformance.md` "Summary and records", sections 6.6 and 6.7): the rule summary and
 * the paged record list. Logic-free wire DTOs; the derivation lives in the functions below and in [conformanceStatus].
 */

/** The entity a record row names; `team` is its PRIMARY team (the first effective value), `null` when unowned. */
@Serializable
data class ConformanceRecordEntity(val id: Long, val blueprint: String, val identifier: String, val title: String, val team: String?)

/**
 * One row of `GET …/rules/{key}/records` (6.7). `mode` is the record's mode in force (the rule's, or its entity's override's). `latest`,
 * `freshUntil`, `dueOn` and `waiver` are always present: `latest` is the newest result of the record's mode (an attestation for MANUAL,
 * the runner's for AUTOMATED; null until one exists), `dueOn` a `YYYY-MM-DD` UTC date for a MANUAL row, `freshUntil` the instant an
 * AUTOMATED row's newest decisive result stops being fresh (null until one exists), and `waiver` the waiver in force, non-null exactly
 * when `status` is `EXEMPT` (T-CR-6; an EXEMPT row has no `dueOn` and no `freshUntil`, while `mode` and `latest` stay the underlying
 * ones).
 */
@Serializable
data class ConformanceRecordRow(
    val entity: ConformanceRecordEntity,
    val status: String,
    val mode: String,
    val enteredAt: Long,
    val latest: ConformanceLatest?,
    val freshUntil: Long?,
    val dueOn: String?,
    val waiver: ConformanceWaiver?,
)

/**
 * One row of `GET /api/v1/conformance/rules/{key}/records` (the PEOPLE's route, 2.45.0): [ConformanceRecordRow] plus Toadie's own
 * `discounted` — `true` when the record's newest decisive runner result came from a DISCOUNTED `report` key (V59) and is ignored by the
 * status, otherwise null. The machine route (6.7) keeps [ConformanceRecordRow]: a discount is never part of Hammurabi's contract.
 */
@Serializable
data class ConformanceRuleRecordRow(
    val entity: ConformanceRecordEntity,
    val status: String,
    val mode: String,
    val enteredAt: Long,
    val latest: ConformanceLatest?,
    val freshUntil: Long?,
    val dueOn: String?,
    val waiver: ConformanceWaiver?,
    val discounted: Boolean?,
)

/** One team's line of the summary: the records it owns by status, zero counts omitted. */
@Serializable
data class ConformanceTeamSummary(val team: String?, val total: Int, val byStatus: Map<String, Int>)

/** `GET …/rules/{key}/summary` (6.6): `byStatus` always carries all seven statuses, `byTeam` omits zero counts. */
@Serializable
data class ConformanceSummaryResponse(
    val key: String,
    val revision: Long,
    val scopeHealth: String?,
    val lastReconciledAt: Long?,
    val total: Int,
    val byStatus: Map<String, Int>,
    val byTeam: List<ConformanceTeamSummary>,
    val undetermined: Int,
)

/** A rule's current records (empty unless it is ACTIVE) with the facts the status derivation and the answers need. */
private class RuleView(
    val key: String,
    val revision: Long,
    val scopeHealth: String?,
    val lastReconciledAt: Long?,
    val undetermined: Int,
    /** The rule's head, read in the same snapshot as [records] (the MCP `rule_summary`'s `rule`). */
    val brief: ConformanceRuleBrief,
    val records: List<CurrentRecord>,
    /** [records] narrowed to the `teamFilter` [currentView] was given (all of them without one), folded by PostgreSQL `lower()`. */
    val teamRecords: List<CurrentRecord>,
    /** The wire `latest` of the records the caller's `detailsFor` selector picked, by record id (empty without a selector). */
    val details: Map<UInt, ConformanceLatest>,
    /** The wire waiver of the picked records that are EXEMPT, by waiver row id (empty without a selector). */
    val waivers: Map<Long, ConformanceWaiver>,
)

internal class CurrentRecord(
    val recordId: UInt,
    val entityId: Long,
    val blueprint: String,
    val identifier: String,
    val title: String,
    val enteredAt: Long,
    val team: List<String>,
    /** The mode in force for this record: the rule's, or its entity's override's. */
    val mode: ConformanceMode,
    /** The derived status with its review date and freshness instant. */
    val standing: ConformanceStanding,
    val latest: ResultHead?,
    /** The row id of the waiver naming this entity, when one was ever pushed (in force or not: only an EXEMPT [status] serves it). */
    val waiverRowId: Long? = null,
) {
    /** The newest decisive runner result of an AUTOMATED record came from a DISCOUNTED key (V59; set only by the marker shape). */
    var discounted: Boolean = false
        internal set

    val primaryTeam: String? get() = team.firstOrNull()
    val status: ConformanceStatus get() = standing.status
    val dueOn: LocalDate? get() = standing.dueOn
    val freshUntil: Long? get() = standing.freshUntil
}

/** Worst status first ([ConformanceStatus] is declared in severity order), then identifier; blueprint and id make the order total. */
internal val SEVERITY_THEN_IDENTIFIER: Comparator<CurrentRecord> =
    compareBy({ it.status.ordinal }, { it.identifier.lowercase() }, { it.identifier }, { it.blueprint }, { it.entityId })

private val teamSerializer = ListSerializer(String.serializer())

/** The `status` query parameter's value: one of the seven current statuses; anything else (`CLOSED` included) is a `400`. */
fun parseStatusFilter(raw: String?): ConformanceStatus? {
    if (raw.isNullOrBlank()) return null
    return CURRENT_STATUSES.firstOrNull { it.name == raw }
        ?: throw BadRequestException("Unknown status: $raw (allowed: ${CURRENT_STATUSES.joinToString { it.name }})")
}

/**
 * Reads the rule and, when it is ACTIVE, its OPEN records of live entities in ONE repeatable-read, read-only transaction (the rule row and
 * its records come from the same snapshot, so a reconciler write in between can never pair a new `lastReconciledAt` with old records).
 * Neither read touches a content column: the rule read selects its scalar columns (never `document`, which can be megabytes) and the
 * join selects identity columns (and the waiver's row id and last day) only, so it is not a content read and takes no ledger
 * reservation; the rows are bounded by `conformance.maxScope`. Null = the key was never pushed. A rule that is not ACTIVE has no
 * current records (every one is closed).
 *
 * A rule's records also carry the head of their newest result of the record's own mode in force (an attestation for MANUAL, the
 * runner's for AUTOMATED:
 * one index-ordered top-1 per record, small tuples only, in the same snapshot). [detailsFor] picks the records whose evidence URL and
 * reporter the caller will show (a page), and their details are loaded in this same transaction.
 */
private suspend fun ConformanceService.currentView(
    key: String,
    withDiscountMarker: Boolean = false,
    teamFilter: String? = null,
    detailsFor: ((List<CurrentRecord>) -> List<CurrentRecord>)? = null,
): RuleView? {
    requireRuleKey(key, "path key")
    val now = clock()
    return ontologyReadTransaction(database) {
        val rules = ConformanceService.Rules
        val rule = rules.select(
            rules.id, rules.key, rules.revision, rules.status, rules.complyBy, rules.scopeHealth, rules.lastReconciledAt,
            rules.undeterminedCount, rules.name, rules.url, rules.mode, rules.supersededBy, rules.deleted,
        ).where { rules.key eq key }.singleOrNull() ?: return@ontologyReadTransaction null
        val ruleStatus = rule[rules.status]
        val complyBy = rule[rules.complyBy]?.let(LocalDate::parse)
        val ruleId = rule[rules.id].value
        val records = if (ruleStatus == ACTIVE_STATUS) {
            val stored = ConformanceService.Records
            val entities = EntityService.Entities
            val blueprints = BlueprintService.Blueprints
            val waivers = ConformanceService.Waivers
            val rows = (stored innerJoin entities innerJoin blueprints).leftJoinWaivers()
                .select(
                    stored.id, entities.id, blueprints.identifier, entities.identifier, entities.title, stored.enteredAt, stored.team,
                    stored.mode, stored.cadenceDays, stored.freshnessDays, waivers.id, waivers.until,
                )
                .where {
                    (stored.ruleId eq ruleId) and stored.leftAt.isNull() and
                        (entities.markedAsDeleted eq false) and (blueprints.markedAsDeleted eq false)
                }
                .toList()
            // Each record is judged by ITS mode in force (V55), so a rule can hold both kinds: one head read per mode that is present.
            val modes = rows.mapTo(HashSet()) { ConformanceMode.valueOf(checkNotNull(it[stored.mode])) }
            // The people's records page reads the runner heads WITH the discount marker (V59); no other reader learns of a discount.
            val automated = ConformanceMode.AUTOMATED in modes
            val marked = if (automated && withDiscountMarker) markedRunnerHeadsOfOpenRecords(ruleId) else null
            val runnerHeads = marked?.heads ?: if (automated) latestRunnerHeadsOfOpenRecords(ruleId) else emptyMap()
            val heads = (if (ConformanceMode.MANUAL in modes) latestHeadsOfOpenRecords(ruleId) else emptyMap()) + runnerHeads
            rows.map {
                val head = heads[it[stored.id].value]
                val mode = ConformanceMode.valueOf(checkNotNull(it[stored.mode]))
                val recordRule = RuleFacts(
                    ruleStatus, mode, complyBy, cadenceDays = it[stored.cadenceDays], freshnessDays = it[stored.freshnessDays],
                )
                // The waiver naming this entity (a LEFT join: most records have none); an ended one is inert in the status function.
                val waiverUntil = it.getOrNull(waivers.until)?.let(LocalDate::parse)
                val standing = conformanceStatus(
                    RecordFacts(leftAt = null, enteredAt = it[stored.enteredAt], exemptUntil = waiverUntil),
                    recordRule, head?.toLatestVerdict(), now,
                )
                CurrentRecord(
                    recordId = it[stored.id].value,
                    entityId = it[entities.id].value.toLong(),
                    blueprint = it[blueprints.identifier],
                    identifier = it[entities.identifier],
                    title = it[entities.title],
                    enteredAt = it[stored.enteredAt],
                    team = Json.decodeFromString(teamSerializer, it[stored.team]),
                    mode = mode,
                    standing = standing,
                    latest = head,
                    waiverRowId = it.getOrNull(waivers.id)?.value,
                ).also { record ->
                    record.discounted = mode == ConformanceMode.AUTOMATED && marked != null && record.recordId in marked.discounted
                }
            }
        } else {
            emptyList()
        }
        val teamRecords = narrowToTeam(records, teamFilter)
        val picked = detailsFor?.invoke(teamRecords).orEmpty()
        RuleView(
            key = rule[rules.key],
            revision = rule[rules.revision],
            scopeHealth = rule[rules.scopeHealth],
            lastReconciledAt = rule[rules.lastReconciledAt],
            undetermined = rule[rules.undeterminedCount],
            brief = briefOf(rule),
            records = records,
            teamRecords = teamRecords,
            details = latestDetails(picked.mapNotNull { it.latest }),
            waivers = waiverDetails(picked.filter { it.status == ConformanceStatus.EXEMPT }.mapNotNull { it.waiverRowId }),
        )
    }
}

/** The head columns [currentView] selects, as the wire brief (`deleted` only when true). */
private fun briefOf(rule: ResultRow): ConformanceRuleBrief {
    val rules = ConformanceService.Rules
    return ConformanceRuleBrief(
        name = rule[rules.name],
        url = rule[rules.url],
        status = rule[rules.status],
        mode = rule[rules.mode],
        complyBy = rule[rules.complyBy],
        supersededBy = rule[rules.supersededBy],
        deleted = rule[rules.deleted].takeIf { deleted -> deleted },
    )
}

/** Section 6.6: the rule's current records counted by status and by primary team. Null = never pushed. */
suspend fun ConformanceService.summary(key: String): ConformanceSummaryResponse? = currentView(key)?.toSummary()

/** [summary] with the rule's head from the SAME snapshot (the MCP `rule_summary`: counts and `rule.status` can never disagree). */
suspend fun ConformanceService.summaryWithRule(key: String): Pair<ConformanceSummaryResponse, ConformanceRuleBrief>? =
    currentView(key)?.let { it.toSummary() to it.brief }

private fun RuleView.toSummary(): ConformanceSummaryResponse {
    return ConformanceSummaryResponse(
        key = key,
        revision = revision,
        scopeHealth = scopeHealth,
        lastReconciledAt = lastReconciledAt,
        total = records.size,
        byStatus = statusCounts(records, keepZeros = true),
        byTeam = records.groupBy { it.primaryTeam }
            .map { (team, rows) -> ConformanceTeamSummary(team, rows.size, statusCounts(rows, keepZeros = false)) }
            .sortedWith(compareByDescending<ConformanceTeamSummary> { it.total }.thenBy(nullsLast()) { it.team }),
        undetermined = undetermined,
    )
}

private fun statusCounts(rows: List<CurrentRecord>, keepZeros: Boolean): Map<String, Int> {
    val counts = rows.groupingBy { it.status }.eachCount()
    return SUMMARY_STATUS_ORDER.filter { keepZeros || it in counts }.associate { it.name to (counts[it] ?: 0) }
}

/**
 * The filter, order and page cut shared by [records] and [recordsForPeople]: the records of [status] (all when null), worst status first
 * then by identifier, cut to [paging]'s page. Returns the page's rows and the total of the matching ones.
 */
private fun recordsPager(status: ConformanceStatus?, paging: PageRequest): (List<CurrentRecord>) -> Pair<List<CurrentRecord>, Long> =
    { records ->
        inMemoryPage(
            records.filter { status == null || it.status == status }.sortedWith(SEVERITY_THEN_IDENTIFIER),
            paging.page,
            paging.pageSize,
        )
    }

/**
 * Section 6.7: one page of the rule's current records, worst status first then by identifier (blueprint and id break ties), optionally
 * narrowed to one [status] and one primary [team] (case-insensitive, like the entity list's `team` filter). `mode` is the record's mode
 * in force (the rule's, or its entity's override's). The page's `latest` (evidence URL, reporter) is loaded in the snapshot that
 * derived the statuses. Null = never pushed.
 */
suspend fun ConformanceService.records(
    key: String,
    status: ConformanceStatus?,
    team: String?,
    paging: PageRequest,
): PageResponse<ConformanceRecordRow>? {
    val pageOf = recordsPager(status, paging)
    val view = currentView(key, teamFilter = team, detailsFor = { pageOf(it).first }) ?: return null
    val (items, total) = pageOf(view.teamRecords)
    return PageResponse(
        items = items.map {
            ConformanceRecordRow(
                entity = ConformanceRecordEntity(it.entityId, it.blueprint, it.identifier, it.title, it.primaryTeam),
                status = it.status.name,
                mode = it.mode.name,
                enteredAt = it.enteredAt,
                latest = view.details[it.recordId],
                freshUntil = it.freshUntil,
                dueOn = it.dueOn?.toString(),
                waiver = if (it.status == ConformanceStatus.EXEMPT) it.waiverRowId?.let(view.waivers::get) else null,
            )
        },
        page = paging.page,
        pageSize = paging.pageSize,
        total = total,
    )
}

/**
 * [records] for the PEOPLE's route (`GET /api/v1/conformance/rules/{key}/records`): the same rows, statuses and order, read with the
 * discount marker (V59), so a record whose newest runner decisive result came from a discounted key says so
 * ([ConformanceRuleRecordRow.discounted]).
 */
suspend fun ConformanceService.recordsForPeople(
    key: String,
    status: ConformanceStatus?,
    team: String?,
    paging: PageRequest,
): PageResponse<ConformanceRuleRecordRow>? {
    val pageOf = recordsPager(status, paging)
    val view = currentView(key, withDiscountMarker = true, teamFilter = team) { pageOf(it).first } ?: return null
    val (items, total) = pageOf(view.teamRecords)
    return PageResponse(
        items = items.map {
            ConformanceRuleRecordRow(
                entity = ConformanceRecordEntity(it.entityId, it.blueprint, it.identifier, it.title, it.primaryTeam),
                status = it.status.name,
                mode = it.mode.name,
                enteredAt = it.enteredAt,
                latest = view.details[it.recordId],
                freshUntil = it.freshUntil,
                dueOn = it.dueOn?.toString(),
                waiver = if (it.status == ConformanceStatus.EXEMPT) it.waiverRowId?.let(view.waivers::get) else null,
                discounted = if (it.discounted) true else null,
            )
        },
        page = paging.page,
        pageSize = paging.pageSize,
        total = total,
    )
}

/**
 * The primary teams of [records] that equal [filter] under PostgreSQL `lower()` — the entity list's `team` filter fold
 * (persistence.md "Identity folding"): one constant statement over the filter and the distinct team values, in the caller's
 * transaction. A value or filter holding U+0000 matches nothing and is never sent.
 */
private suspend fun narrowToTeam(records: List<CurrentRecord>, filter: String?): List<CurrentRecord> {
    if (filter == null) return records
    val teams = teamsFolding(filter, records)
    return records.filter { it.primaryTeam in teams }
}

private suspend fun teamsFolding(filter: String, records: List<CurrentRecord>): Set<String> {
    if ('\u0000' in filter) return emptySet()
    val teams = records.mapNotNullTo(LinkedHashSet()) { it.primaryTeam }.filterNot { '\u0000' in it }
    if (teams.isEmpty()) return emptySet()
    val folded = lowerByDatabase(listOf(filter) + teams)
    val wanted = folded.first()
    return teams.filterIndexedTo(HashSet()) { index, _ -> folded[index + 1] == wanted }
}
