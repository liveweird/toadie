package ch.nokillswit.entities

import ch.nokillswit.blueprints.AggregationPropertyDefinition
import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.CalculationPropertyDefinition
import ch.nokillswit.blueprints.MirrorPropertyDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.catalog.CatalogRegistryReader
import ch.nokillswit.catalog.RegistrySnapshot
import ch.nokillswit.conformance.RuleErrorRow
import ch.nokillswit.conformance.SharedRepositories
import ch.nokillswit.conformance.SHARED_REPOSITORY_REF_BYTES
import ch.nokillswit.conformance.SharedRepositoryGroup
import ch.nokillswit.conformance.loadSharedRepositories
import ch.nokillswit.conformance.loadStoredRuleHealth
import ch.nokillswit.conversion.MappingErrorRow
import ch.nokillswit.conversion.StoredMapping
import ch.nokillswit.conversion.loadStoredMappings
import ch.nokillswit.conversion.mappingErrorRows
import ch.nokillswit.entityquery.QUERY_META_PROPERTIES
import ch.nokillswit.entityquery.QueryDiagnostic
import ch.nokillswit.entityquery.QueryException
import ch.nokillswit.entityquery.QuerySchema
import ch.nokillswit.entityquery.SavedEntityQueryService
import ch.nokillswit.entityquery.SavedEntityQueryVisibility
import ch.nokillswit.entityquery.parseEntityQuery
import ch.nokillswit.entityquery.savedQueriesVisibleTo
import ch.nokillswit.entityquery.validateEntityQuery
import ch.nokillswit.infra.concurrency.ChargedJsonBody
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.throwReadBudgetHttp
import ch.nokillswit.infra.concurrency.withWaitingReservation
import ch.nokillswit.infra.db.currentOntologyRevision
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * The Port-world Errors report (2.5.0, `GET /api/v1/entities/errors`) — the `catalog/Errors.kt`
 * template one level over: pure checkers over a snapshot the service already loaded, no audit
 * event (the `/check`/`/errors`/export rule), any authenticated user.
 *
 * Nine finding classes, one report:
 *
 * 1. **Stale entities** — the 19 existing [entityFindings] codes (`EntityValidation.kt`),
 *    unchanged and HARD on the entity's next save. Reported here purely so a workspace-wide
 *    sweep does not require opening every entity.
 * 2. **Ownership** — [OWNERSHIP_UNRESOLVED] (an Inherited entity whose effective team resolved
 *    to nothing) and [OWNERSHIP_PATH_STALE] (a blueprint's `ownership.path` itself can never
 *    resolve, given the CURRENT blueprint graph). A blueprint carrying the latter suppresses
 *    every one of its entities' [OWNERSHIP_UNRESOLVED] rows — the path is the root cause, not
 *    each individual entity.
 * 3. **Computed-property health** — [MIRROR_PATH_STALE], [AGGREGATION_PATH_STALE],
 *    [AGGREGATION_PROPERTY_STALE], [CALCULATION_COMPILE_FAILED], [CALCULATION_QUARANTINED].
 *    **Confirmed fact**: a blueprint definition itself can never go structurally invalid after
 *    the fact — every write re-validates the whole request, relation/aggregation `target`s must
 *    exist under the V27 lock, an identifier rename cascades, and a targeted/system blueprint
 *    cannot be deleted (`.claude/docs/persistence.md`). What CAN drift is exactly what no
 *    cascade covers: a mirror path's hop 2+, an aggregation `pathFilter` chain or
 *    `calculationSpec.property`/`measureTimeBy`, and an ownership path's hop 2+ — none of these
 *    are tracked as rename/delete targets, since they live inside open JSON
 *    (`pathFilter`/`calculationSpec`) or a dot-path string, so a LATER edit to the blueprint at
 *    the far end of the chain can silently break them. [CALCULATION_QUARANTINED] is
 *    INSTANCE-LOCAL: it reflects THIS server process's quarantine set
 *    (`entities/JqCalculation.kt`), cleared by a restart or the admin editing the text — a
 *    multi-instance deployment (not a documented posture today) could show it inconsistently
 *    across instances.
 * 4. **Saved queries** — every saved entity query the caller may see (own + everyone's PUBLIC,
 *    the `entityquery/SavedEntityQueryService.kt` rule), re-parsed/re-validated against the
 *    CURRENT blueprints/hierarchies. Query EVALUATION diagnostics are OUT of scope for an ordinary
 *    saved query — those are per-request and already inline on the query bar; the one exception is
 *    an ADMIN-marked CHECK (class 8), whose evaluation refusals ride its own row.
 * 5. **Source references** (2.9.1; blueprint rows since 2.10.0) — [SOURCE_MISSING] (field
 *    `source`) flags an entity OR blueprint with no `sourceUrl` reference — the
 *    `catalog/Errors.kt` `SOURCE_MISSING` twin, one level over: the OPPOSITE kind of report-only
 *    finding from classes 2-3 above, since the reference is OPTIONAL on writes and this never
 *    blocks a save, just a standing report entry. Emitted on `_team`/`_user` too when
 *    source-less — no special case. Never emitted on saved-query rows.
 *
 * 6. **Conversion mappings** — every stored Backstage <-> Port mapping (`conversion/`) that
 *    carries blocking findings (the mapping went stale after a blueprint/registry edit) and/or
 *    report-only drift, recomputed by the same pure validator the registry's reads use. Workspace-wide,
 *    never narrowed by the filters, REST report only (the ontology-only shape omits them).
 *
 * 7. **Conformance rule scope health** (2.39.0, `conformance/ConformanceErrors.kt`) — one row per non-deleted ADR rule whose
 *    scope carries a health code (`SCOPE_INVALID`, `SCOPE_EMPTY`, `SCOPE_TOO_LARGE`, `SCOPE_DROPPED`, `SCOPE_EVALUATION_FAILED`),
 *    report-only like [SOURCE_MISSING]. Workspace-wide, never narrowed by the filters, REST report only, and read ONLY while
 *    `conformance.enabled` (the route passes the flag), so a stale code left by a later-disabled feature is never reported.
 *    Non-compliance is not a row (decision D4).
 *
 * 8. **Checks** (2.46.0, `EntityErrorChecks.kt`) — every entity returned by an ADMIN-marked PUBLIC saved query
 *    (at most `MAX_ERROR_CHECKS`) carries a report-only [CHECK_MATCHED] finding (field = the check's name) on
 *    its row, subject to the `blueprint`/`q`/`team` filters like any other entity finding. The checks are
 *    evaluated BEFORE this read ([errors]) on their own permit and reservation and never fail the report: a
 *    refused or unevaluated check is a diagnostic (`UNSUPPORTED`, `DEADLINE_EXCEEDED`, `BINDING_LIMIT`,
 *    `WORKSPACE_TOO_LARGE`, `CHECK_NOT_EVALUATED`, `CHECK_TOO_BROAD`) on the check's own saved-query row. The
 *    ontology-only shape ([ontologyErrors], GraphQL and MCP) carries none of it.
 *
 * 9. **Shared repository address** (2.68.0, `conformance/ConformanceSharedRepositories.kt`) — [REPOSITORY_SHARED] (field
 *    `properties.<conformance.repositoryProperty>`) on EVERY active entity whose canonical repository address
 *    (`conformance_repositories`, `conformance/ConformanceRepository.kt`) is held by another active entity: the rows a runner reporting by
 *    repository answers `AMBIGUOUS_ENTITY`. Report-only, never part of [entityFindings] or a list/read `findings`. It follows the
 *    INDEX (what a runner is resolved against), so it lags an entity edit until the next reconcile; sharing is judged workspace-wide and
 *    the `blueprint`/`q`/`team` filters only choose the rows SHOWN. Read ONLY while conformance is enabled (the route passes
 *    [ErrorConformance]), the ontology-only shape carries none of it.
 *
 * Blueprint rows exist because classes 2 and 3 are properties of the BLUEPRINT's definition, not
 * of any one entity — one broken mirror path affects every entity of that blueprint alike, so
 * reporting it once (on the blueprint) rather than once per entity is both cheaper and more
 * honest about where the fix belongs.
 */

const val OWNERSHIP_UNRESOLVED = "OWNERSHIP_UNRESOLVED"
const val OWNERSHIP_PATH_STALE = "OWNERSHIP_PATH_STALE"
const val MIRROR_PATH_STALE = "MIRROR_PATH_STALE"
const val AGGREGATION_PATH_STALE = "AGGREGATION_PATH_STALE"
const val AGGREGATION_PROPERTY_STALE = "AGGREGATION_PROPERTY_STALE"
const val CALCULATION_COMPILE_FAILED = "CALCULATION_COMPILE_FAILED"
const val CALCULATION_QUARANTINED = "CALCULATION_QUARANTINED"
const val SOURCE_MISSING = "SOURCE_MISSING"

/** An entity returned by an ADMIN-marked check query (2.46.0, `EntityErrorChecks.kt`); field = the check's name; report-only. */
const val CHECK_MATCHED = "CHECK_MATCHED"

/**
 * An entity whose canonical repository address another active entity also holds (2.68.0); field = `properties.<repositoryProperty>`;
 * report-only.
 */
const val REPOSITORY_SHARED = "REPOSITORY_SHARED"

/**
 * What the Errors report needs of the conformance feature while it is ON (the route passes null while it is off, the rule scope-health
 * rows' gate): the entity property that holds an entity's repository address (`conformance.repositoryProperty`).
 */
class ErrorConformance(val repositoryProperty: String)

@Serializable
data class EntityErrorRow(
    val id: UInt,
    val blueprintId: UInt,
    val blueprint: String,
    val blueprintTitle: String,
    val identifier: String,
    val title: String,
    /** The EFFECTIVE team ([teamValues] of [effectiveTeam]) — empty means none, never a finding on its own. */
    val team: List<String> = emptyList(),
    val findings: List<EntityFinding>,
    /**
     * The structured form of this row's [REPOSITORY_SHARED] finding (2.68.0), for a client that shows the other holders as links without
     * parsing the finding's English message: absent when the entity shares no address (or conformance is off). REST only — the GraphQL
     * and MCP shapes list the findings alone.
     */
    val sharedRepository: SharedRepositoryRef? = null,
)

/** One entity holding a shared repository address: its id and identity (`blueprint` identifier + `identifier`), enough for a link. */
@Serializable
data class SharedRepositoryHolder(val id: UInt, val blueprint: String, val identifier: String)

/**
 * A row's shared address (2.68.0): the canonical [repository], up to three OTHER holders (sorted by `blueprint/identifier`) and how many
 * more there are beyond them.
 */
@Serializable
data class SharedRepositoryRef(val repository: String, val others: List<SharedRepositoryHolder>, val more: Int)

/** A row's [REPOSITORY_SHARED] finding with its structured [ref]; one instance serves every holder outside a group's named four. */
internal class SharedRepositoryEntry(val finding: EntityFinding, val ref: SharedRepositoryRef)

@Serializable
data class BlueprintErrorRow(
    val id: UInt,
    val identifier: String,
    val title: String,
    val findings: List<EntityFinding>,
)

@Serializable
data class SavedQueryErrorRow(
    val id: UInt,
    val name: String,
    val visibility: SavedEntityQueryVisibility,
    val createdBy: UInt,
    val query: String,
    /** True when an ADMIN marked this query as a check (2.46.0): `diagnostics` may then carry its evaluation refusals. */
    val check: Boolean = false,
    val diagnostics: List<QueryDiagnostic>,
)

/**
 * Rows with zero findings/diagnostics are omitted from every list — a clean workspace answers
 * five empty arrays. [mappings] are the stored conversion mappings carrying blocking
 * findings and/or drift, workspace-wide: like saved queries they are never narrowed by the
 * `blueprint`/`q`/`team` filters. [rules] are the conformance rules whose scope carries a health code
 * (2.39.0), workspace-wide too, present only while conformance is enabled.
 */
@Serializable
data class EntityErrorsReport(
    val entities: List<EntityErrorRow> = emptyList(),
    val blueprints: List<BlueprintErrorRow> = emptyList(),
    val savedQueries: List<SavedQueryErrorRow> = emptyList(),
    val mappings: List<MappingErrorRow> = emptyList(),
    val rules: List<RuleErrorRow> = emptyList(),
    val checkedEntities: Int,
    val checkedBlueprints: Int,
    val checkedSavedQueries: Int,
    val checkedMappings: Int = 0,
    val checkedRules: Int = 0,
    /** The ADMIN-marked check queries the report considered (at most `MAX_ERROR_CHECKS`), evaluated or not. */
    val checkedChecks: Int = 0,
)

// ---------------------------------------------------------------------------------------------
// Effectful reads — run inside the caller's (EntityService.errors) transaction.
// ---------------------------------------------------------------------------------------------

private typealias ErrorsActiveBlueprint = EntityService.ActiveBlueprint

/** One entity row materialized for the report — everything [entityErrorsReport] needs, decoded once. */
internal data class EntityErrorEntitySubject(
    val id: UInt,
    val blueprintId: UInt,
    val blueprint: String,
    val blueprintTitle: String,
    val identifier: String,
    val title: String,
    val team: List<String>,
    val findings: List<EntityFinding>,
    /** The entity's `sourceUrl` — threaded through so [entityErrorsReport] (pure) can decide [SOURCE_MISSING]. */
    val sourceUrl: String?,
)

/** One blueprint checked/reported for the report (the SHOWN — filter-narrowed — candidate set). */
internal data class EntityErrorBlueprintCandidate(
    val id: UInt,
    val identifier: String,
    val title: String,
    val definition: BlueprintDefinition,
    /** The blueprint's `sourceUrl` — threaded through so [entityErrorsReport] (pure) can decide [SOURCE_MISSING]. */
    val sourceUrl: String?,
)

/** One saved query visible to the caller — the minimal projection the report needs (no creator display fields). */
internal data class SavedQueryCandidate(
    val id: UInt,
    val name: String,
    val visibility: SavedEntityQueryVisibility,
    val query: String,
    val createdBy: UInt,
    val check: Boolean = false,
)

/** Everything [entityErrorsReport] needs, gathered inside [EntityService.errors]'s one transaction. */
internal data class EntityErrorSubjects(
    val entities: List<EntityErrorEntitySubject>,
    val blueprintCandidates: List<EntityErrorBlueprintCandidate>,
    /** EVERY active blueprint's definition (never narrowed by the `blueprint` filter) — resolution stays workspace-wide. */
    val definitionsByIdentifier: Map<String, BlueprintDefinition>,
    val savedQueries: List<SavedQueryCandidate>,
    val querySchema: QuerySchema?,
    /** The stored conversion mappings and the registry snapshot they are judged against (empty/null for the ontology-only report). */
    val mappings: List<StoredMapping> = emptyList(),
    val registry: RegistrySnapshot? = null,
    /** The conformance rules whose scope is unhealthy (empty while conformance is off or for the ontology-only report). */
    val rules: List<RuleErrorRow> = emptyList(),
    /** Every non-deleted conformance rule considered, healthy or not. */
    val checkedRules: Int = 0,
    /** The ADMIN-marked check queries (2.46.0) evaluated BEFORE the report's own read, and what each came to. */
    val checks: List<ErrorCheck> = emptyList(),
    val checkOutcomes: Map<UInt, ErrorCheckOutcome> = emptyMap(),
    /** The repository-address property and the addresses more than one entity holds (2.68.0; none while conformance is off). */
    val repositoryProperty: String? = null,
    val sharedRepositories: SharedRepositories = SharedRepositories.NONE,
)

/**
 * Builds the entity-row subjects (every SHOWN row of [rows], resolved through [lookups] — a [ReadSet]'s snapshot or, since 2.49.0,
 * the shared generation — in the order given: relations/team from [WorkspaceRow.skeleton], properties decoded in
 * passing by [WorkspaceRow.peekFull] for the findings and never retained)
 * and the blueprint-row candidates (the filter-narrowed set [EntityService.errors] already
 * resolved) — the `entities/EntityWorkspaceRead.kt` idiom: a plain function taking its inputs as
 * parameters, no ambient `EntityService` receiver. Not `suspend`: [WorkspaceRow.peekFull] and
 * [entityFindings] never touch the database themselves, but the caller runs this inside its own
 * transaction anyway (the `materializeGraph` posture) since the rows it decodes were loaded there.
 */
internal fun materializeEntityErrorSubjects(
    rows: List<WorkspaceRow>,
    lookups: WorkspaceLookups,
    candidates: List<ErrorsActiveBlueprint>,
    blueprintsById: Map<UInt, ErrorsActiveBlueprint>,
    definitionsByIdentifier: Map<String, BlueprintDefinition>,
    budget: OntologyReadBudget? = null,
    reservation: ReadLedger.Reservation? = null,
): Pair<List<EntityErrorEntitySubject>, List<EntityErrorBlueprintCandidate>> {
    val entities = rows.filter { it.shown }.map { row ->
        val blueprint = blueprintsById.getValue(row.blueprintId)
        val skeleton = row.skeleton()
        val effective =
            effectiveTeam(skeleton.team, skeleton.document, blueprint.definition, definitionsByIdentifier, lookups.rowLookup)
        EntityErrorEntitySubject(
            id = row.id,
            blueprintId = row.blueprintId,
            blueprint = blueprint.identifier,
            blueprintTitle = blueprint.title,
            identifier = row.identifier,
            title = row.title,
            team = teamValues(effective),
            findings = entityFindings(row.peekFull().document, blueprint.definition, lookups.targetExists, skeleton.team)
                .also {
                    budget?.retainFindings(it)
                    // The findings are what the report RETAINS per subject, so the ledger is charged as each one is built — an entity
                    // type with hundreds of required properties and thousands of entities missing them is refused here, not after the
                    // whole list is on the heap. (The per-request document budget above is a separate, per-page cap.)
                    reservation?.charge(estimatedFindingsBytes(it))
                },
            sourceUrl = row.sourceUrl,
        )
    }
    val blueprintCandidates = candidates.map { EntityErrorBlueprintCandidate(it.id, it.identifier, it.title, it.definition, it.sourceUrl) }
    return entities to blueprintCandidates
}

/**
 * Every saved entity query the caller may see (own + everyone's PUBLIC — [savedQueriesVisibleTo],
 * extracted from `entityquery/SavedEntityQueryService.kt`'s `list`), a sanctioned cross-feature
 * table read of [SavedEntityQueryService.EntityQueries] (`.claude/docs/persistence.md`): only the
 * five columns the report needs — no join against `users`, since [SavedQueryErrorRow] carries no
 * creator display fields.
 */
internal suspend fun loadVisibleSavedQueries(callerId: UInt): List<SavedQueryCandidate> {
    val queries = SavedEntityQueryService.EntityQueries
    return queries.selectAll()
        .where { savedQueriesVisibleTo(callerId) }
        .map {
            SavedQueryCandidate(
                id = it[queries.id].value,
                name = it[queries.name],
                visibility = SavedEntityQueryVisibility.valueOf(it[queries.visibility]),
                query = it[queries.query],
                createdBy = it[queries.createdBy].value,
                check = it[queries.isCheck],
            )
        }
        .toList()
}

/**
 * `materializeGraph` (`EntityGraphRead.kt`)/[EntityService.errors]'s shared shown-scope resolution — the
 * `catalog/CatalogFileFilter.kt` one-filter-parser rule.
 */
internal data class ShownScope(val predicate: Op<Boolean>, val candidates: List<ErrorsActiveBlueprint>)

/**
 * [EntityGraphFilter.blueprints]/[EntityGraphFilter.q]/[EntityGraphFilter.team]/[EntityGraphFilter.review] resolved against
 * [activeBlueprints] into ONE SQL predicate plus the candidate blueprint set the filter narrowed
 * to — shared by `materializeGraph` (`EntityGraphRead.kt`) and [errors]. `null` only when
 * [EntityGraphFilter.blueprints] names EXCLUSIVELY unknown identifiers (an empty graph/report,
 * never "no predicate"). An EXTENSION on [EntityService] (the `entities/EntityFilter.kt`
 * `inheritedTeamMatches` idiom) so it can reach [EntityService.active] and chain into that same
 * extension — defined here, not as a member, purely to keep `EntityService.kt` under detekt's
 * `LargeClass` threshold (the `EntityWorkspaceRead.kt` idiom, one file up).
 */
internal suspend fun EntityService.shownScope(
    filter: EntityGraphFilter,
    activeBlueprints: List<ErrorsActiveBlueprint>,
    reservation: ReadLedger.Reservation? = null,
): ShownScope? {
    val blueprintsByIdentifier = activeBlueprints.associateBy { it.identifier }
    val blueprintsByIdentifierFolded = foldedByIdentifier(activeBlueprints)

    var predicate: Op<Boolean> = active()
    val candidates: List<ErrorsActiveBlueprint>
    if (filter.blueprints.isNotEmpty()) {
        val resolved = resolveBlueprintsFilter(filter.blueprints, blueprintsByIdentifierFolded)
        if (resolved.isEmpty()) return null
        predicate = predicate and (EntityService.Entities.blueprintId inList resolved.map { it.id })
        candidates = resolved
    } else {
        candidates = activeBlueprints
    }
    filter.q?.let { q -> predicate = predicate and qPredicate(q) }
    filter.review?.predicate()?.let { predicate = predicate and it }
    filter.team?.let { team ->
        val inheritedIds = inheritedTeamMatches(team, candidates, blueprintsByIdentifier, reservation)
        predicate = predicate and teamPredicate(team, blueprintsByIdentifierFolded, inheritedIds)
    }
    return ShownScope(predicate, candidates)
}

/**
 * `GET …/entities/errors` (2.5.0): the Port-world twin of `catalog/Errors.kt`'s workspace report,
 * any authenticated user, no audit. An EXTENSION on [EntityService] (needs its read ledger/jq/
 * active-blueprint machinery), defined here rather than as a member for the same `LargeClass`
 * reason as [shownScope]. ONE plain read transaction through [loadReadSet] under
 * [EntityService.readLedger] (`computed` false — a report never evaluates mirror/calculation/
 * aggregation VALUES, only checks their STATIC health), reusing [shownScope] exactly as
 * `materializeGraph` does; the pure [entityErrorsReport] runs OUTSIDE it (the `checkQuery`/
 * phase-5 posture), with [JqEvaluator.calculationVerdict] as `check` — never
 * [JqEvaluator.evaluateBounded], so this endpoint never touches the jq worker pool.
 */
suspend fun EntityService.errors(
    filter: EntityGraphFilter,
    callerId: UInt,
    conformance: ErrorConformance? = null,
    wait: ReadWait = ReadWait.NONE,
): EntityErrorsReport {
    val (checks, checkOutcomes) = errorCheckOutcomes(wait)
    return readErrorReport(filter, callerId, null, conformance, checks, checkOutcomes, wait).first
}

/**
 * The ADMIN-marked check queries (2.46.0) are evaluated FIRST and on their own permit/reservation — never inside the report's
 * read — and never fail the report (`EntityErrorChecks.kt`). No checks marked: one tiny read, no permit, no ledger.
 */
private suspend fun EntityService.errorCheckOutcomes(wait: ReadWait): Pair<List<ErrorCheck>, Map<UInt, ErrorCheckOutcome>> {
    val checkSet = loadErrorChecks()
    val checks = checkSet.checks
    // Shared between requests (SA-M2): one evaluation per (the checks' text versions, the ontology revision), single-flight. The
    // request's [wait] covers only a shared-workspace build in flight (2.49.0); the evaluation's own room never waits. Over the shared
    // workspace the cache's lock is taken within that same [wait] too — its holder may be waiting for a build — and a request that does
    // not get it reports its checks as not evaluated; switched off, the 2.48.0 unbounded single-flight.
    val lockWait = if (sharedWorkspace != null) wait else null
    return checks to errorChecksCache.outcomes(checkSet, lockWait) { evaluateErrorChecks(checks, wait = wait) }
}

/**
 * [errors]'s ROUTE form (2.47.0): the JSON the response carries, built and ENCODED inside the report's one reservation
 * (`.claude/docs/security.md` "The response of a whole-workspace read is built inside its reservation"). [buildErrorReport] returns
 * only the DTO, so the decoded subjects are out of scope when [ReadLedger.Reservation.recycle] declares what was charged for them
 * unreachable; the DTO's estimate and the encoded chunks are then charged against that same room, and a response that outweighs it
 * is refused as any other overrun (`400` alone, `429` beside a sibling). [errors] stays the in-process seam returning the DTO.
 */
suspend fun EntityService.errorsBody(
    filter: EntityGraphFilter,
    callerId: UInt,
    conformance: ErrorConformance? = null,
    wait: ReadWait = ReadWait.NONE,
): ChargedJsonBody {
    val (checks, checkOutcomes) = errorCheckOutcomes(wait)
    // Accounting, stated once: every subject's findings were charged as it was built (peak = decoded rows + findings, so an
    // oversized list is refused before it exists), and recycle() then frees that whole room because the rows are gone. What
    // stays alive is the DTO — findings included — so its estimate below charges them again, deliberately: the two charges are
    // never live together (the room is reused), and the reservation's high-water mark is the larger of the two phases.
    val encode = { reservation: ReadLedger.Reservation, report: EntityErrorsReport ->
        reservation.recycle()
        reservation.charge(errorsResponseEstimate(report))
        ChargedJsonBody.encode(reservation, blueprintJson, EntityErrorsReport.serializer(), report)
    }
    try {
        return errorsRead(
            filter, callerId, conformance, wait,
            shared = { generation, inputs, reservation ->
                encode(reservation, sharedErrorReport(generation, filter, inputs, checks, checkOutcomes, reservation))
            },
            unshared = { reservation ->
                val (report, _) = buildErrorReport(reservation, filter, callerId, null, conformance, checks, checkOutcomes)
                encode(reservation, report)
            },
        )
    } catch (cause: ReadBudgetExceeded) {
        throwReadBudgetHttp(cause, "entity")
    }
}

/**
 * The REST Errors report's read entry (2.49.0): over the shared workspace ([sharedOrUnshared]; T1 reads the [ErrorInputs] the revision
 * does not cover, the ids `q` matches are read inside the shared read's reservation) unless the filter names a `team`, whose Inherited
 * prologue stays on the 2.48.0 path.
 */
private suspend fun <T> EntityService.errorsRead(
    filter: EntityGraphFilter,
    callerId: UInt,
    conformance: ErrorConformance?,
    wait: ReadWait,
    shared: suspend (SharedGeneration, ErrorInputs, ReadLedger.Reservation) -> T,
    unshared: suspend (ReadLedger.Reservation) -> T,
): T =
    if (filter.team != null) {
        readLedger.withWaitingReservation(wait, read = unshared)
    } else {
        sharedOrUnshared(wait, { loadErrorInputs(callerId, conformance) }, shared, unshared)
    }

/** The Errors report scans every shown row, keeping relations/team and counting findings over properties decoded in passing. */
private val ERRORS_ADMISSION = ReadAdmission(shownRatio = ENTITY_SKELETON_ROW_RATIO, peeks = PeekedRows.SHOWN)

private const val ERROR_ROW_RESPONSE_BYTES = 256L

/**
 * The estimated heap of the built [EntityErrorsReport] DTO: a fixed figure per row, the strings the rows own at two bytes per char (the
 * identifier/title/team of an entity row, the identifier/title of a blueprint row, the name and query text of a saved-query row — a
 * non-Latin-1 string is UTF-16 on the heap), plus the findings' own (`estimatedFindingsBytes`).
 */
internal fun errorsResponseEstimate(report: EntityErrorsReport): Long {
    val rows = report.entities.size + report.blueprints.size + report.savedQueries.size + report.mappings.size + report.rules.size
    val chars = report.entities.sumOf { it.identifier.length + it.title.length + it.team.sumOf(String::length) } +
        report.blueprints.sumOf { it.identifier.length + it.title.length } +
        report.savedQueries.sumOf { it.name.length + it.query.length }
    return rows * ERROR_ROW_RESPONSE_BYTES + UTF16_BYTES_PER_CHAR * chars +
        report.entities.sumOf { estimatedFindingsBytes(it.findings) + estimatedSharedRepositoryBytes(it.sharedRepository) } +
        report.blueprints.sumOf { estimatedFindingsBytes(it.findings) }
}

/**
 * Ontology-only findings: machine clients never read or validate users' saved queries.
 * [revision] is the V39 ontology counter read as the FIRST statement inside the report's one
 * transaction (`.claude/docs/persistence.md` "V39") — unlike the paged reads, this report issues
 * several statements to gather its subjects, so there is no single row-select to ride the
 * revision alongside; reading it first pins the EARLIEST possible snapshot the rest of the report
 * could have seen; nothing here should be interpreted as a guarantee it also matches the LAST
 * statement, only that no ontology write committed before this one started.
 */
@Serializable
data class OntologyErrorsReport(
    val entities: List<EntityErrorRow>,
    val blueprints: List<BlueprintErrorRow>,
    val checkedEntities: Int,
    val checkedBlueprints: Int,
    val revision: Long,
)

suspend fun EntityService.ontologyErrors(
    filter: EntityGraphFilter,
    budget: OntologyReadBudget? = null,
    wait: ReadWait = ReadWait.NONE,
): OntologyErrorsReport {
    val (report, revision) = readErrorReport(filter, callerId = null, budget, wait = wait)
    return OntologyErrorsReport(report.entities, report.blueprints, report.checkedEntities, report.checkedBlueprints, revision)
}

/**
 * [Pair.first] is the REST-shaped [EntityErrorsReport] `errors()` returns unchanged (no `revision`
 * field — GraphQL-only, per `.claude/docs/integration-api.md` "Ontology revision");
 * [Pair.second] is the V39 counter [ontologyErrors] alone threads onto [OntologyErrorsReport].
 */
private suspend fun EntityService.readErrorReport(
    filter: EntityGraphFilter,
    callerId: UInt?,
    budget: OntologyReadBudget? = null,
    conformance: ErrorConformance? = null,
    checks: List<ErrorCheck> = emptyList(),
    checkOutcomes: Map<UInt, ErrorCheckOutcome> = emptyMap(),
    wait: ReadWait = ReadWait.NONE,
): Pair<EntityErrorsReport, Long> =
    try {
        val unshared: suspend (ReadLedger.Reservation) -> Pair<EntityErrorsReport, Long> = { reservation ->
            buildErrorReport(reservation, filter, callerId, budget.forAttempt(), conformance, checks, checkOutcomes)
        }
        // GraphQL and MCP (a per-request ontology budget, no caller) stay on the 2.48.0 path; the REST seam may share.
        if (budget != null || callerId == null) {
            readLedger.withWaitingReservation(wait, read = unshared)
        } else {
            errorsRead(filter, callerId, conformance, wait, { generation, inputs, reservation ->
                sharedErrorReport(generation, filter, inputs, checks, checkOutcomes, reservation) to generation.revision
            }, unshared)
        }
    } catch (cause: ReadBudgetExceeded) {
        throwReadBudgetHttp(cause, "entity")
    }

/** The whole report read minus its reservation: loads the subjects and builds the DTO — and returns ONLY that (and the revision). */
private suspend fun EntityService.buildErrorReport(
    reservation: ReadLedger.Reservation,
    filter: EntityGraphFilter,
    callerId: UInt?,
    budget: OntologyReadBudget?,
    conformance: ErrorConformance?,
    checks: List<ErrorCheck>,
    checkOutcomes: Map<UInt, ErrorCheckOutcome>,
): Pair<EntityErrorsReport, Long> {
    val (subjects, revision) = suspendTransaction(database) {
        // FIRST statement in this transaction, on purpose (see [OntologyErrorsReport] KDoc).
        val revision = currentOntologyRevision()
        val activeBlueprints = loadActiveBlueprints(budget)
        val blueprintsById = activeBlueprints.associateBy { it.id }
        val blueprintsByIdentifier = activeBlueprints.associateBy { it.identifier }
        val definitionsByIdentifier = activeBlueprints.associate { it.identifier to it.definition }
        val scope = shownScope(filter, activeBlueprints, reservation)
        val (entitySubjects, blueprintCandidates) = if (scope != null) {
            val targets = narrowTargets(scope.candidates.map { it.definition }, definitionsByIdentifier, computed = false)
            val readSet = loadReadSet(scope.predicate, targets, blueprintsByIdentifier, reservation, ERRORS_ADMISSION)
            materializeEntityErrorSubjects(
                readSet.rows, readSet.snapshot, scope.candidates, blueprintsById, definitionsByIdentifier, budget, reservation,
            )
        } else {
            emptyList<EntityErrorEntitySubject>() to emptyList()
        }
        val querySchema = if (callerId == null) null else QuerySchema(
            activeBlueprints.associate {
                it.identifier to GraphBlueprint(it.identifier, it.title, it.definition, it.hierarchyRelations, it.tiers)
            },
            loadActiveHierarchies(),
        )
        val inputs = loadErrorInputs(callerId, conformance).also { it.charge(reservation) }
        inputs.subjects(entitySubjects, blueprintCandidates, definitionsByIdentifier, querySchema, checks, checkOutcomes) to revision
    }
    return entityErrorsReport(subjects, budget, jq::calculationVerdict) to revision
}

/**
 * The parts of the REST Errors report the V39 ontology revision does NOT cover (2.49.0: the shared workspace never holds them), read
 * per request: the caller's visible saved queries, the stored conversion mappings with the registry snapshot they are judged against,
 * and — only while conformance is enabled — the rule scope health. All empty for the ontology-only report ([callerId] null). Plain
 * suspend reads, callable inside any transaction.
 */
internal class ErrorInputs(
    val savedQueries: List<SavedQueryCandidate> = emptyList(),
    val mappings: List<StoredMapping> = emptyList(),
    val registry: RegistrySnapshot? = null,
    val rules: List<RuleErrorRow> = emptyList(),
    val checkedRules: Int = 0,
    /** The repository-address property and the addresses more than one entity holds (2.68.0): only while conformance is on. */
    val repositoryProperty: String? = null,
    val sharedRepositories: SharedRepositories = SharedRepositories.NONE,
) {
    /**
     * Books what these inputs hold (the shared-address groups) AND the findings the report is about to build from them against
     * [reservation], BEFORE any of those messages exists (`SharedRepositories.estimatedBytes`): a workspace whose shared addresses
     * cannot fit is refused here, not after its strings are on the heap. Nothing to book while conformance is off.
     */
    fun charge(reservation: ReadLedger.Reservation) {
        val property = repositoryProperty ?: return
        if (sharedRepositories.groupByEntity.isNotEmpty()) reservation.charge(sharedRepositories.estimatedBytes(property))
    }

    /** These inputs with the entity and blueprint subjects one read built: what [entityErrorsReport] takes. */
    fun subjects(
        entities: List<EntityErrorEntitySubject>,
        blueprintCandidates: List<EntityErrorBlueprintCandidate>,
        definitionsByIdentifier: Map<String, BlueprintDefinition>,
        querySchema: QuerySchema?,
        checks: List<ErrorCheck>,
        checkOutcomes: Map<UInt, ErrorCheckOutcome>,
    ): EntityErrorSubjects = EntityErrorSubjects(
        entities, blueprintCandidates, definitionsByIdentifier, savedQueries, querySchema, mappings, registry, rules, checkedRules,
        checks, checkOutcomes, repositoryProperty, sharedRepositories,
    )
}

/** Reads [ErrorInputs] inside the caller's transaction (see there). */
internal suspend fun EntityService.loadErrorInputs(callerId: UInt?, conformance: ErrorConformance?): ErrorInputs {
    if (callerId == null) return ErrorInputs()
    val savedQueries = loadVisibleSavedQueries(callerId)
    // Conversion mappings ride the REST report only: machine clients get the ontology-only shape.
    val mappings = loadStoredMappings()
    val registry = CatalogRegistryReader(Json).loadSnapshot()
    // Conformance rule health: REST only, and only while the feature is on (a stale code from a disabled one stays unreported).
    val ruleHealth = if (conformance != null) loadStoredRuleHealth() else null
    // Shared repository addresses (2.68.0): the same gate, one bounded read of the index (`conformance/ConformanceSharedRepositories.kt`).
    val shared = if (conformance != null) loadSharedRepositories() else SharedRepositories.NONE
    return ErrorInputs(
        savedQueries, mappings, registry, ruleHealth?.rows.orEmpty(), ruleHealth?.checked ?: 0, conformance?.repositoryProperty, shared,
    )
}

// ---------------------------------------------------------------------------------------------
// Pure checkers — one small function per rule (the `PropertyValidation.kt` shape).
// ---------------------------------------------------------------------------------------------

/**
 * One mirror property's static path walk — the same split as [mirrorValue]'s runtime walk, minus
 * a document/[EntityIndex] (nothing here reads an entity row): a 1-segment path walks NO hop and
 * reads its terminal off the entity's OWN blueprint (`mirrorValue` drops only the last segment, so a
 * relation and a same-named property make a working self-mirror), an unknown hop relation or inactive
 * hop target blueprint stops the walk, and the terminal must be one of the seven known meta names
 * ([QUERY_META_PROPERTIES]) or a genuine (non-computed) property of the LANDED blueprint — a
 * terminal naming a computed id or an unknown key would resolve to absent for EVERY entity, never
 * just some.
 */
internal fun mirrorPathFindings(
    ownIdentifier: String,
    id: String,
    mirror: MirrorPropertyDefinition,
    ownDefinition: BlueprintDefinition,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): EntityFinding? {
    val field = "mirrorProperties.$id"
    val segments = mirror.path.split('.').map { it.trim() }.filter { it.isNotEmpty() }
    if (segments.isEmpty()) return EntityFinding(MIRROR_PATH_STALE, field, "path '${mirror.path}' is blank")
    val hops = segments.dropLast(1)
    val terminal = segments.last()
    var currentIdentifier = ownIdentifier
    var currentDefinition = ownDefinition
    for ((index, segment) in hops.withIndex()) {
        val relation = currentDefinition.relations[segment]
            ?: return EntityFinding(MIRROR_PATH_STALE, field, "hop ${index + 1} '$segment' is not a relation of '$currentIdentifier'")
        val target = blueprintsByIdentifier[relation.target]
            ?: return EntityFinding(MIRROR_PATH_STALE, field, "hop ${index + 1} '$segment' targets inactive blueprint '${relation.target}'")
        currentIdentifier = relation.target
        currentDefinition = target
    }
    return mirrorTerminalFinding(field, terminal, currentIdentifier, currentDefinition)
}

/** [mirrorPathFindings]'s terminal check, split out purely to keep its own [ReturnCount] under the gate. */
private fun mirrorTerminalFinding(
    field: String,
    terminal: String,
    landedIdentifier: String,
    landedDefinition: BlueprintDefinition,
): EntityFinding? {
    if (terminal.startsWith("$")) {
        return if (terminal in QUERY_META_PROPERTIES) {
            null
        } else {
            EntityFinding(MIRROR_PATH_STALE, field, "terminal '$terminal' is not a supported meta-property")
        }
    }
    if (terminal in computedPropertyIds(landedDefinition)) {
        return EntityFinding(
            MIRROR_PATH_STALE, field, "terminal '$terminal' is a computed property of '$landedIdentifier' and never resolves",
        )
    }
    if (terminal !in landedDefinition.schema.properties) {
        return EntityFinding(MIRROR_PATH_STALE, field, "terminal '$terminal' is not a property of '$landedIdentifier'")
    }
    return null
}

/**
 * One `pathFilter` entry's static walk — mirrors [relatedEntities]'s `pathFilterCandidates` split
 * without a document: `fromBlueprint`/`path` must be present, `from` must name either this
 * blueprint or [target], and the walk itself (forward from THIS blueprint, or reverse starting at
 * [target] and ending back at this blueprint) must never break. [target]'s own existence is
 * V27-guaranteed (an aggregation target can never be deleted while referenced) and never checked
 * here.
 */
internal fun aggregationPathFindings(
    field: String,
    ownIdentifier: String,
    ownDefinition: BlueprintDefinition,
    agg: AggregationPropertyDefinition,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): List<EntityFinding> =
    agg.pathFilter.orEmpty().mapNotNull { entry ->
        aggregationPathEntryFinding(field, ownIdentifier, ownDefinition, agg.target, entry, blueprintsByIdentifier)
    }

private fun aggregationPathEntryFinding(
    field: String,
    ownIdentifier: String,
    ownDefinition: BlueprintDefinition,
    target: String,
    entry: JsonObject,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): EntityFinding? {
    val from = (entry["fromBlueprint"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return EntityFinding(AGGREGATION_PATH_STALE, field, "pathFilter entry is missing 'fromBlueprint'")
    val path = (entry["path"] as? JsonArray)?.filterIsInstance<JsonPrimitive>()?.filter { it.isString }?.map { it.content }.orEmpty()
    if (path.isEmpty()) {
        return EntityFinding(AGGREGATION_PATH_STALE, field, "pathFilter entry for '$from' has an empty path")
    }
    if (path.size > MAX_COMPUTED_HOPS) {
        return EntityFinding(AGGREGATION_PATH_STALE, field, "pathFilter entry for '$from' exceeds $MAX_COMPUTED_HOPS hops")
    }
    return when (from) {
        ownIdentifier -> forwardPathFinding(field, ownIdentifier, ownDefinition, path, target, blueprintsByIdentifier)
        target -> reversePathFinding(field, ownIdentifier, target, path, blueprintsByIdentifier)
        else -> EntityFinding(AGGREGATION_PATH_STALE, field, "pathFilter fromBlueprint '$from' must be '$ownIdentifier' or '$target'")
    }
}

/** [AGGREGATION_PATH_STALE] on [field] with [message] — shortens every call site below under the line-length gate. */
private fun aggPathFinding(field: String, message: String) = EntityFinding(AGGREGATION_PATH_STALE, field, message)

private fun forwardPathFinding(
    field: String,
    ownIdentifier: String,
    ownDefinition: BlueprintDefinition,
    path: List<String>,
    target: String,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): EntityFinding? {
    var currentIdentifier = ownIdentifier
    var currentDefinition = ownDefinition
    path.forEachIndexed { index, relationId ->
        val relation = currentDefinition.relations[relationId]
            ?: return aggPathFinding(field, "forward hop ${index + 1} '$relationId' is not a relation of '$currentIdentifier'")
        val targetDefinition = blueprintsByIdentifier[relation.target]
            ?: return aggPathFinding(field, "forward hop ${index + 1} targets inactive blueprint '${relation.target}'")
        if (index == path.lastIndex && relation.target != target) {
            return aggPathFinding(field, "forward path ends at '${relation.target}', not the aggregation target '$target'")
        }
        currentIdentifier = relation.target
        currentDefinition = targetDefinition
    }
    return null
}

private fun reversePathFinding(
    field: String,
    ownIdentifier: String,
    target: String,
    path: List<String>,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): EntityFinding? {
    var currentIdentifier = target
    // target's own existence is V27-guaranteed; a defensive absent-map lookup never fires in practice.
    var currentDefinition = blueprintsByIdentifier[target] ?: return null
    path.forEachIndexed { index, relationId ->
        val relation = currentDefinition.relations[relationId]
            ?: return aggPathFinding(field, "reverse hop ${index + 1} '$relationId' is not a relation of '$currentIdentifier'")
        val targetDefinition = blueprintsByIdentifier[relation.target]
            ?: return aggPathFinding(field, "reverse hop ${index + 1} targets inactive blueprint '${relation.target}'")
        currentIdentifier = relation.target
        currentDefinition = targetDefinition
    }
    return if (currentIdentifier != ownIdentifier) {
        aggPathFinding(field, "reverse path ends at '$currentIdentifier', not this blueprint '$ownIdentifier'")
    } else {
        null
    }
}

/**
 * [AggregationCalculationSpec]'s two blueprint-dependent fields — never checked by
 * [EntityAggregation.kt] itself (it just skips a non-numeric/unparsable value at runtime): a
 * `calculationBy: "property"` spec's `property` must be a `type: number` property of [target],
 * and a non-meta `measureTimeBy` must be a property of [target] (any type — [measuredTimeMillis]
 * only requires it be a parseable date-time STRING, which this static check cannot verify, so a
 * present-but-wrong-shape property is a runtime absence, not a report finding).
 */
internal fun aggregationPropertyFindings(
    field: String,
    agg: AggregationPropertyDefinition,
    targetDefinition: BlueprintDefinition?,
): List<EntityFinding> {
    val findings = mutableListOf<EntityFinding>()
    val spec = agg.calculationSpec
    if (spec.calculationBy == "property") {
        val propertyId = spec.property
        val propertyDefinition = propertyId?.let { targetDefinition?.schema?.properties?.get(it) }
        if (propertyDefinition == null || propertyDefinition.type != "number") {
            findings += EntityFinding(
                AGGREGATION_PROPERTY_STALE, field,
                "calculationSpec.property '$propertyId' is not a number property of '${agg.target}'",
            )
        }
    }
    val measureTimeBy = spec.measureTimeBy
    if (measureTimeBy != null && measureTimeBy !in setOf("\$createdAt", "\$updatedAt")) {
        if (targetDefinition?.schema?.properties?.containsKey(measureTimeBy) != true) {
            findings += EntityFinding(
                AGGREGATION_PROPERTY_STALE, field,
                "calculationSpec.measureTimeBy '$measureTimeBy' is not a property of '${agg.target}'",
            )
        }
    }
    return findings
}

/** One aggregation property's combined path + property findings. */
internal fun aggregationFindings(
    ownIdentifier: String,
    ownDefinition: BlueprintDefinition,
    id: String,
    agg: AggregationPropertyDefinition,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): List<EntityFinding> {
    val field = "aggregationProperties.$id"
    val pathFindings = aggregationPathFindings(field, ownIdentifier, ownDefinition, agg, blueprintsByIdentifier)
    val targetDefinition = blueprintsByIdentifier[agg.target]
    return pathFindings + aggregationPropertyFindings(field, agg, targetDefinition)
}

/**
 * One calculation property's compile verdict, via [check] ([JqEvaluator.calculationVerdict] in
 * production) — never evaluates the expression, so a hostile `calculationProperties` entry costs
 * nothing extra to report beyond what its OWN entity reads already pay.
 */
internal fun calculationFindings(
    id: String,
    blueprintIdentifier: String,
    def: CalculationPropertyDefinition,
    check: (String, String) -> CalculationVerdict,
): EntityFinding? {
    val field = "calculationProperties.$id"
    return when (val verdict = check(def.calculation, "$blueprintIdentifier.$id")) {
        CalculationVerdict.Ok -> null
        CalculationVerdict.Quarantined -> EntityFinding(
            CALCULATION_QUARANTINED, field,
            "This server instance quarantined the calculation after it exceeded its deadline — restart or edit it to retry",
        )
        is CalculationVerdict.CompileFailed -> EntityFinding(CALCULATION_COMPILE_FAILED, field, verdict.message)
    }
}

/**
 * One blueprint's `ownership.path` static walk — the same give-up rules as [ownershipHop]'s
 * runtime walk, minus a document/[RowLookup]. Critically, [inheritedTeam]'s runtime walk STOPS
 * at the FIRST hop that lands on a Direct/absent blueprint, never even looking at later path
 * segments — so this static walk must do the same: a hop's relation gone, `many`, or its target
 * blueprint inactive is stale ONLY for a hop that is actually reached (hop 1 always resolves —
 * write-time guarantees `path.first()` names a relation of THIS blueprint,
 * `BlueprintValidation.kt`'s `requirePathSegments` — so only a REACHED hop 2+ can drift); the
 * walk is stale only if it consumes the WHOLE path while every landed blueprint stayed Inherited.
 */
internal fun ownershipPathFindings(
    identifier: String,
    definition: BlueprintDefinition,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): EntityFinding? {
    if (!isInherited(definition)) return null
    val path = definition.ownership?.path?.split('.')?.filter { it.isNotBlank() }.orEmpty()
    if (path.isEmpty()) return null // write-time guarantees non-blank when Inherited; defensive only
    return walkOwnershipPath(identifier, definition, path, blueprintsByIdentifier)
}

/** [ownershipPathFindings]'s hop-by-hop walk, split out purely to keep its own [ReturnCount] under the gate. */
private fun walkOwnershipPath(
    identifier: String,
    definition: BlueprintDefinition,
    path: List<String>,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): EntityFinding? {
    val field = "ownership.path"
    var currentIdentifier = identifier
    var currentDefinition = definition
    for ((index, segment) in path.withIndex()) {
        val relation = currentDefinition.relations[segment]
            ?: return EntityFinding(OWNERSHIP_PATH_STALE, field, "hop ${index + 1} '$segment' is not a relation of '$currentIdentifier'")
        if (relation.many) {
            return EntityFinding(OWNERSHIP_PATH_STALE, field, "hop ${index + 1} '$segment' is a many relation and cannot be walked")
        }
        val target = blueprintsByIdentifier[relation.target]
            ?: return EntityFinding(
                OWNERSHIP_PATH_STALE, field, "hop ${index + 1} '$segment' targets inactive blueprint '${relation.target}'",
            )
        currentIdentifier = relation.target
        currentDefinition = target
        // Landing on a Direct/absent blueprint is where the RUNTIME walk stops too, ignoring any
        // remaining path segments — so this static walk must never flag those as unreachable.
        if (!isInherited(currentDefinition)) return null
    }
    return EntityFinding(OWNERSHIP_PATH_STALE, field, "path is exhausted at '$currentIdentifier', which is still Inherited")
}

/** One blueprint's every static finding, in class order: mirror -> calculation -> aggregation -> ownership. */
internal fun blueprintFindings(
    identifier: String,
    definition: BlueprintDefinition,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
    check: (String, String) -> CalculationVerdict,
): List<EntityFinding> {
    val findings = mutableListOf<EntityFinding>()
    definition.mirrorProperties.forEach { (id, mirror) ->
        mirrorPathFindings(identifier, id, mirror, definition, blueprintsByIdentifier)?.let { findings += it }
    }
    definition.calculationProperties.forEach { (id, calc) ->
        calculationFindings(id, identifier, calc, check)?.let { findings += it }
    }
    definition.aggregationProperties.forEach { (id, agg) ->
        findings += aggregationFindings(identifier, definition, id, agg, blueprintsByIdentifier)
    }
    ownershipPathFindings(identifier, definition, blueprintsByIdentifier)?.let { findings += it }
    return findings
}

/**
 * One entity's ownership finding: [OWNERSHIP_UNRESOLVED] when its blueprint is Inherited, its
 * effective [team] is empty, and its blueprint does NOT already carry [OWNERSHIP_PATH_STALE]
 * ([pathStale]) — the suppression rule (the path is the root cause, not each individual entity).
 * A Direct/absent blueprint, or one with a non-empty effective team, never trips (the documented
 * non-goal: an unowned Direct/absent entity is unremarkable and never reported).
 */
internal fun ownershipFinding(definition: BlueprintDefinition, team: List<String>, pathStale: Boolean): EntityFinding? {
    if (!isInherited(definition) || pathStale || team.isNotEmpty()) return null
    return EntityFinding(OWNERSHIP_UNRESOLVED, "team", "This entity's Inherited ownership path did not resolve to a team")
}

/**
 * [SOURCE_MISSING] — the `catalog/Errors.kt` twin, one level over: the opposite kind of
 * report-only finding (the reference is OPTIONAL on writes, never a save blocker), entity AND
 * (2.10.0) blueprint rows alike. `null`/blank [sourceUrl] both mean "no reference" — the write
 * path already folds a blank submission to `null` (`sanitizedSourceUrl`), but a defensive blank
 * check costs nothing here. [subject] names the row kind in the message ("entity"/"blueprint").
 */
internal fun sourceMissingFinding(sourceUrl: String?, subject: String): EntityFinding? =
    if (sourceUrl.isNullOrBlank()) EntityFinding(SOURCE_MISSING, "source", "This $subject has no source reference") else null

/** How many OTHER holders of a shared address a [REPOSITORY_SHARED] message names before "and N more". */
private const val NAMED_OTHER_HOLDERS = 3

/**
 * [REPOSITORY_SHARED] for entity [entityId] (2.68.0): its canonical repository address is held by at least one other active entity.
 * The message names the address and up to three OTHER holders as `blueprint/identifier` (sorted, the group's order), then "and N more",
 * and states the consequence in one sentence; a monorepo can share an address on purpose, so it never calls the sharing a mistake.
 * `null` when [entityId] is not in [shared] or [repositoryProperty] is null (conformance off).
 */
internal fun repositorySharedFinding(entityId: UInt, repositoryProperty: String?, shared: SharedRepositories): EntityFinding? =
    repositoryShared(entityId, repositoryProperty, shared)?.finding

/** [repositorySharedFinding] with the structured member the REST row carries beside it ([SharedRepositoryRef]). */
internal fun repositoryShared(entityId: UInt, repositoryProperty: String?, shared: SharedRepositories): SharedRepositoryEntry? {
    val group = shared.groupByEntity[entityId] ?: return null
    if (repositoryProperty == null) return null
    // A holder outside the group's named four is told the first three: the same text for all of them, built ONCE per group.
    if (group.named.none { it.id == entityId }) {
        group.outsider?.takeIf { group.outsiderProperty == repositoryProperty }?.let { return it }
        return sharedEntry(group, entityId, repositoryProperty).also {
            group.outsider = it
            group.outsiderProperty = repositoryProperty
        }
    }
    return sharedEntry(group, entityId, repositoryProperty)
}

private fun sharedEntry(group: SharedRepositoryGroup, entityId: UInt, repositoryProperty: String): SharedRepositoryEntry {
    val others = group.named.filter { it.id != entityId }.take(NAMED_OTHER_HOLDERS)
    val more = group.holders - 1 - others.size
    val names = others.joinToString(", ") { "${it.blueprint}/${it.identifier}" } + if (more > 0) " and $more more" else ""
    val finding = EntityFinding(
        REPOSITORY_SHARED,
        "properties.$repositoryProperty",
        "The repository address ${group.repository} is also held by $names. " +
            "A conformance runner that reports by repository address cannot tell them apart; it can name the entity by identifier instead.",
    )
    return SharedRepositoryEntry(finding, SharedRepositoryRef(group.repository, others, more))
}

/** The estimated heap of one row's `sharedRepository` member: [SHARED_REPOSITORY_REF_BYTES] plus its characters at two bytes each. */
private fun estimatedSharedRepositoryBytes(ref: SharedRepositoryRef?): Long =
    if (ref == null) {
        0L
    } else {
        val chars = ref.repository.length + ref.others.sumOf { it.blueprint.length + it.identifier.length + 1 }
        SHARED_REPOSITORY_REF_BYTES + UTF16_BYTES_PER_CHAR * chars
    }

/** [text]'s parse+validate diagnostics against [schema] — [checkQuery]'s posture, never evaluated. */
internal fun savedQueryDiagnostics(text: String, schema: QuerySchema): List<QueryDiagnostic> = try {
    validateEntityQuery(parseEntityQuery(text), schema)
} catch (e: QueryException) {
    e.diagnostics
}

/**
 * The whole report, built OUTSIDE any transaction (the `checkQuery`/phase-5 posture): blueprint
 * rows over [EntityErrorSubjects.blueprintCandidates] (sorted by identifier), entity rows over
 * [EntityErrorSubjects.entities] (kept in read-set order, each entity's OWN [entityFindings] plus
 * its ownership verdict), saved-query rows over [EntityErrorSubjects.savedQueries] (sorted by
 * name, case-insensitively) — every row with zero findings/diagnostics omitted.
 */
internal fun entityErrorsReport(
    subjects: EntityErrorSubjects,
    budget: OntologyReadBudget? = null,
    check: (String, String) -> CalculationVerdict,
): EntityErrorsReport {
    val blueprintFindingsById = subjects.blueprintCandidates.associate { candidate ->
        candidate.identifier to blueprintFindings(candidate.identifier, candidate.definition, subjects.definitionsByIdentifier, check)
            .also { budget?.retainFindings(it) }
    }
    val staleOwnershipBlueprints = blueprintFindingsById.filterValues { findings -> findings.any { it.code == OWNERSHIP_PATH_STALE } }.keys

    val blueprintRows = subjects.blueprintCandidates
        .sortedBy { it.identifier.lowercase() }
        .mapNotNull { candidate ->
            val sourceMissing = sourceMissingFinding(candidate.sourceUrl, "blueprint")
            if (sourceMissing != null) budget?.retainFindings(listOf(sourceMissing))
            val findings = blueprintFindingsById.getValue(candidate.identifier) + listOfNotNull(sourceMissing)
            if (findings.isEmpty()) null else BlueprintErrorRow(candidate.id, candidate.identifier, candidate.title, findings)
        }

    val checkFindings = checkFindingsByEntity(subjects.checks, subjects.checkOutcomes)
    val entityRows = subjects.entities.mapNotNull { subject ->
        val definition = subjects.definitionsByIdentifier[subject.blueprint]
        val ownership = definition?.let { ownershipFinding(it, subject.team, subject.blueprint in staleOwnershipBlueprints) }
        if (ownership != null) budget?.retainFindings(listOf(ownership))
        val sourceMissing = sourceMissingFinding(subject.sourceUrl, "entity")
        if (sourceMissing != null) budget?.retainFindings(listOf(sourceMissing))
        val repositoryShared = repositoryShared(subject.id, subjects.repositoryProperty, subjects.sharedRepositories)
        val own = listOfNotNull(ownership, sourceMissing, repositoryShared?.finding)
        val findings = subject.findings + own + checkFindings[subject.id].orEmpty()
        if (findings.isEmpty()) {
            null
        } else {
            EntityErrorRow(
                subject.id, subject.blueprintId, subject.blueprint, subject.blueprintTitle,
                subject.identifier, subject.title, subject.team, findings, repositoryShared?.ref,
            )
        }
    }

    val savedQueryRows = subjects.savedQueries
        .sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
        .mapNotNull { saved ->
            // A check's evaluation refusals ride its own row after its parse/validate diagnostics
            // (`savedQueryDiagnostics` stays parse-only).
            val outcome = if (saved.check) subjects.checkOutcomes[saved.id] else null
            val refusal = (outcome as? ErrorCheckOutcome.Refused)?.diagnostics.orEmpty()
            val diagnostics = savedQueryDiagnostics(saved.query, checkNotNull(subjects.querySchema)) + refusal
            if (diagnostics.isEmpty()) {
                null
            } else {
                SavedQueryErrorRow(saved.id, saved.name, saved.visibility, saved.createdBy, saved.query, saved.check, diagnostics)
            }
        }

    val mappingRows = subjects.registry?.let { mappingErrorRows(subjects.mappings, subjects.definitionsByIdentifier, it) }.orEmpty()

    return EntityErrorsReport(
        entities = entityRows,
        blueprints = blueprintRows,
        savedQueries = savedQueryRows,
        mappings = mappingRows,
        rules = subjects.rules,
        checkedEntities = subjects.entities.size,
        checkedBlueprints = subjects.blueprintCandidates.size,
        checkedSavedQueries = subjects.savedQueries.size,
        checkedMappings = subjects.mappings.size,
        checkedRules = subjects.checkedRules,
        checkedChecks = subjects.checks.size,
    )
}
