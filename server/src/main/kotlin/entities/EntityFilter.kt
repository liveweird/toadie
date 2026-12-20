package ch.nokillswit.entities

import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.infra.db.containsNormalized
import ch.nokillswit.infra.db.currentOntologyRevision
import ch.nokillswit.infra.db.jsonStringOrArrayContainsFolded
import ch.nokillswit.infra.db.ontologyRevisionExpression
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.applyPaging
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.LowerCase
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.alias
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.stringParam
import org.jetbrains.exposed.v1.r2dbc.select

// The entity list/graph filter set, shared by `EntityService.list`/`EntityService.graph` — the
// `catalog/CatalogFileFilter.kt` shape, one level down: SQL predicates (this file) and the
// service methods that fold them into ONE shared `predicate` live side by side by convention,
// so a filter added to one endpoint and not the other is a bug. EXCEPTION: `identifier` (2.44.0)
// and `sourceKey` (2.63.0) are list-only; the graph, the errors report and the export do not take them.

/**
 * `team`: single value, case-insensitive, blank = absent (`infra/paging/QueryParams.kt`'s `optionalString` idiom); repetition is a 400.
 * `identifier` (2.44.0): the exact, case-insensitive entity identifier, same single-value rules.
 * `sourceKey` (2.63.0): the entities linked to ONE source location — the 64-hex SHA-256 of the exact stored `sourceUrl`
 * (`entities/EntitySource.kt`), never the URL; the route has already refused a value of any other shape.
 * `review` (2.72.0): the review statuses to keep, already resolved against the policy by the route ([ReviewScope]); list-only for now.
 */
data class EntityFilter(
    val blueprint: String?,
    val q: String?,
    val team: String? = null,
    val identifier: String? = null,
    val sourceKey: String? = null,
    val review: ReviewScope? = null,
)

/**
 * `GET …/entities/graph`'s filter: `blueprints` is the repeated any-of param (IN semantics).
 * [review] (2.73.0) is the `reviewStatus` filter the graph and Errors ROUTES resolved against the policy ([ReviewScope]); the conversion
 * export's route never sets it. It narrows the shown rows by the review columns in SQL — never by anything a cached read holds
 * (`.claude/docs/persistence.md` "V65: entity review"), so a filtered graph is neither served from nor written to the kept body.
 * [query] (phase 7, 2.0.0 — `.claude/docs/entity-query-language.md`) is the optional entity
 * query text; `null` = no query, never evaluated. The route rejects a query longer than
 * [ch.nokillswit.entityquery.MAX_QUERY_LENGTH] before this filter is even built.
 */
data class EntityGraphFilter(
    val blueprints: List<String>,
    val q: String?,
    val team: String? = null,
    val query: String? = null,
    val review: ReviewScope? = null,
)

private typealias ActiveBlueprint = EntityService.ActiveBlueprint
private typealias Entities = EntityService.Entities
private typealias RawEntity = EntityService.RawEntity

/** Case-folded blueprint-identifier lookup — identifiers are unique case-insensitively, the ONE folded map [list]/[graph] build. */
internal fun foldedByIdentifier(blueprints: List<ActiveBlueprint>): Map<String, ActiveBlueprint> =
    blueprints.associateBy { it.identifier.lowercase() }

/** The list endpoint's `blueprint` equality filter: `null` when unset, or when it resolves to nothing (an unknown-blueprint filter). */
internal fun resolveBlueprintFilter(blueprint: String?, folded: Map<String, ActiveBlueprint>): ActiveBlueprint? =
    blueprint?.let { folded[it.lowercase()] }

/** The graph endpoint's `blueprints` any-of/IN filter: case-insensitive, unknown identifiers ignored rather than rejected. */
internal fun resolveBlueprintsFilter(blueprints: List<String>, folded: Map<String, ActiveBlueprint>): List<ActiveBlueprint> =
    blueprints.mapNotNull { folded[it.lowercase()] }.distinct()

/** `q` substring-matches `identifier` OR `title`, case- and accent-insensitively (the list/graph endpoints' shared free-text filter). */
internal fun qPredicate(q: String): Op<Boolean> =
    Entities.identifier.containsNormalized(q) or Entities.title.containsNormalized(q)

/**
 * `identifier` (2.44.0): exact, BOTH sides folded by PostgreSQL `lower()` (the V28 unique index's own
 * expression), never Kotlin `lowercase()`.
 */
internal fun identifierPredicate(identifier: String): Op<Boolean> =
    LowerCase(Entities.identifier) eq LowerCase(stringParam(identifier))

/** The list's row-local filters (`q`, `identifier`, `sourceKey`, `review`) as one optional predicate. */
internal fun EntityFilter.rowPredicate(): Op<Boolean>? =
    listOfNotNull(q?.let(::qPredicate), identifier?.let(::identifierPredicate), sourceKey?.let(::sourceKeyPredicate), review?.predicate())
        .reduceOrNull { a, b -> a and b }

/**
 * `_team` self-match: `Entities.blueprintId eq <the _team blueprint>` AND
 * `LOWER(identifier) = LOWER(value)`, BOTH sides folded by PostgreSQL (`.claude/docs/persistence.md` "Identity folding")
 * — so a team-filtered graph keeps the team node.
 */
private fun teamSelfMatch(value: String, blueprintsByIdentifierFolded: Map<String, ActiveBlueprint>): Op<Boolean>? =
    blueprintsByIdentifierFolded[SYSTEM_TEAM_BLUEPRINT.lowercase()]?.let { teamBlueprint ->
        (Entities.blueprintId eq teamBlueprint.id) and
            (LowerCase(Entities.identifier) eq LowerCase(stringParam(value)))
    }

/**
 * ONE SQL predicate covering all three ways a row matches `team`: the STORED `Entities.team` column (Direct/absent ownership), the
 * `_team` self-match, and — v1.30.0 — the EFFECTIVE team of the rows of an Inherited blueprint among [candidates]
 * ([inheritedTeamMatch]; an Inherited blueprint stores no `team`, so the first half can never see them). Since 2.76.0 the whole filter is
 * this predicate: no row is read into memory to answer it, so it costs a read no ledger room and every reader — the list, the graph and
 * the Errors report on both their paths, the conversion export — matches the same rows by the same PostgreSQL `lower()`.
 */
internal fun teamPredicate(
    team: String,
    candidates: List<ActiveBlueprint>,
    blueprintsByIdentifier: Map<String, ActiveBlueprint>,
    blueprintsByIdentifierFolded: Map<String, ActiveBlueprint>,
): Op<Boolean> {
    val definitionsByIdentifier = blueprintsByIdentifier.mapValues { it.value.definition }
    val inherited = candidates.mapNotNull { candidate ->
        ownershipHops(candidate.definition, definitionsByIdentifier)
            ?.let { hops -> inheritedTeamMatch(team, candidate, hops, blueprintsByIdentifier) }
    }
    val selfMatch = teamSelfMatch(team, blueprintsByIdentifierFolded)
    return (listOfNotNull(Entities.team.jsonStringOrArrayContainsFolded(team), selfMatch) + inherited).reduce { a, b -> a or b }
}

/**
 * The rows of the Inherited blueprint [candidate] whose effective team ([effectiveTeam]) contains [team]: [inheritedTeam]'s walk over
 * [hops] run backwards in SQL, as nested uncorrelated subqueries PostgreSQL evaluates once each. The innermost selects the active rows
 * of the last hop's blueprint whose STORED team contains [team]; every level above it, the rows whose relation value is the identifier
 * of one of those. The comparison is `jsonb` against `jsonb`, so it is exact in value and type, as the walk's: only a single JSON STRING
 * equal byte for byte to an active row's identifier resolves.
 */
private fun inheritedTeamMatch(
    team: String,
    candidate: ActiveBlueprint,
    hops: List<OwnershipHop>,
    blueprintsByIdentifier: Map<String, ActiveBlueprint>,
): Op<Boolean> {
    fun ownedThrough(depth: Int, document: Expression<String>): Op<Boolean> {
        val hop = hops[depth]
        val owner = Entities.alias("owner_$depth")
        val matches = if (depth == hops.lastIndex) {
            owner[Entities.team].jsonStringOrArrayContainsFolded(team)
        } else {
            ownedThrough(depth + 1, owner[Entities.document])
        }
        val owners = owner.select(ToJsonb(owner[Entities.identifier])).where {
            (owner[Entities.blueprintId] eq blueprintsByIdentifier.getValue(hop.target).id) and
                (owner[Entities.markedAsDeleted] eq false) and matches
        }
        return RelationValue(document, hop.relation) inSubQuery owners
    }
    return (Entities.blueprintId eq candidate.id) and ownedThrough(0, Entities.document)
}

/**
 * [EntityService.list]'s row+revision read, extracted purely to keep `EntityService.kt` under
 * detekt's `LargeClass` threshold (the `entities/EntityWorkspaceRead.kt` idiom, one file up).
 * [ontologyRevisionExpression] rides the SAME row-select statement as the page rows
 * (`.claude/docs/persistence.md` "V39"). [EntityService.list] also wraps this call and its
 * preceding/following materialization queries in one REPEATABLE READ snapshot, so the direct
 * [currentOntologyRevision] fallback for an unknown blueprint or empty page stays consistent
 * with the definitions, total, and target rows read by that list operation.
 */
internal suspend fun EntityService.entityPageRowsWithRevision(
    predicate: Op<Boolean>,
    unknownBlueprint: Boolean,
    paging: PageRequest,
    budget: OntologyReadBudget?,
): Pair<List<RawEntity>, Long> {
    if (unknownBlueprint) return emptyList<RawEntity>() to currentOntologyRevision()
    val revisionColumn = ontologyRevisionExpression()
    val selected = joined().select(joined().columns + revisionColumn).where { predicate }
        .applyPaging(paging, SORTABLE_COLUMNS)
        .toList()
    val rows = selected.map { it.toRawEntity(budget) }
    val revision = selected.firstOrNull()?.get(revisionColumn) ?: currentOntologyRevision()
    return rows to revision
}
