package ch.nokillswit.entities

import ch.nokillswit.entityquery.QueryConformance
import ch.nokillswit.entityquery.resolve
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.withWaitingReservation
import ch.nokillswit.infra.db.currentOntologyRevision
import ch.nokillswit.infra.db.ontologyReadTransaction
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/*
 * The readers of the shared workspace (2.49.0, `.claude/docs/security.md` "A shared read holds only its own working set, beside the
 * generation it leased"): the Entity graph (unless `team`-filtered), the REST Errors report (unless `team`-filtered) and the
 * conformance scope reads take the ontology revision as the first statement of their own short snapshot (T1, closed before anything
 * else), lease the generation of that revision, and compute over it inside a reservation opened BESIDE its hold, admitted at their
 * kind's figure (`SharedGeneration.scanRoom`/`graphRoom`/`queryRoom`). Both paths feed the same pure builders ([graphSources],
 * [materializeEntityErrorSubjects], [entityErrorsReport], [evaluateOnQueryPool]) with rows in id order. A read the generation leaves no
 * room for falls back to its 2.48.0 path; contention is never a fallback.
 */

/**
 * A read's own view of one [SharedRow] (2.49.0): the same [WorkspaceRow] surface as a [LoadedRow]. [skeleton] is the generation's (free:
 * the hold pays for it); [full] decodes `properties`, charges them to THIS read's [reservation] and memoizes them on this wrapper — never
 * on the shared row; [peekFull] is a fresh, uncharged decode. The wrapper lives only as long as the read that made it, inside its lease.
 */
internal class LeasedRow(
    private val row: SharedRow,
    override val shown: Boolean,
    private val reservation: ReadLedger.Reservation?,
) : WorkspaceRow {
    override val id: UInt get() = row.id
    override val blueprintId: UInt get() = row.blueprintId
    override val blueprint: String get() = row.blueprint
    override val identifier: String get() = row.identifier
    override val title: String get() = row.title
    override val icon: String? get() = row.icon
    override val createdAt: Long get() = row.createdAt
    override val updatedAt: Long get() = row.updatedAt
    override val sourceUrl: String? get() = row.sourceUrl

    private var fullRow: IndexedRow? = null

    override fun skeleton(): IndexedRow = row.skeleton

    override fun full(): IndexedRow {
        fullRow?.let { return it }
        val properties = row.decodeProperties()
        reservation?.charge(estimatedHeapBytes(properties))
        val base = row.skeleton
        val full = base.copy(document = EntityDocument(properties, base.document.relations))
        fullRow = full
        return full
    }

    override fun peekFull(): IndexedRow {
        fullRow?.let { return it }
        val base = row.skeleton
        return base.copy(document = EntityDocument(row.decodeProperties(), base.document.relations))
    }

    override val view: EntityRowView = WorkspaceRowView(this)
}

/**
 * Runs a read over [lease]'s generation, or (no lease) the 2.48.0 [unshared] read. The shared read's reservation is opened beside the
 * hold and may wait for room within [wait]; an OWN-REQUEST refusal (it can never fit beside the generation) is caught OUTSIDE
 * [SharedLease.use] — the lease is released first, so the idle generation can make way — and answered by [unshared], whose own verdict
 * is the one counted. Contention is rethrown.
 */
internal suspend fun <T> leasedOrUnshared(
    ledger: ReadLedger,
    lease: SharedLease?,
    wait: ReadWait,
    shared: suspend (SharedGeneration, ReadLedger.Reservation) -> T,
    unshared: suspend (ReadLedger.Reservation) -> T,
): T {
    if (lease != null) {
        try {
            return lease.use { held ->
                ledger.withWaitingReservation(wait, beside = held.generation.hold, countOwnRequest = false) { shared(held.generation, it) }
            }
        } catch (cause: ReadBudgetExceeded) {
            if (!cause.ownRequest) throw cause
        }
    }
    return ledger.withWaitingReservation(wait, read = unshared)
}

/**
 * The shared-or-unshared entry of a whole-workspace read (2.49.0). Switch off: [unshared] inside a waiting reservation, byte for byte the
 * 2.48.0 call. On: a ticket, then T1 — the ontology revision as the FIRST statement of one short REPEATABLE READ snapshot, with [probe]
 * reading the per-request parts the revision does not cover at the same snapshot — closed before the generation is leased (a build may
 * wait within [wait]; a contention refusal of the lease is the caller's `429`), then [leasedOrUnshared].
 */
internal suspend fun <P, T> EntityService.sharedOrUnshared(
    wait: ReadWait,
    probe: suspend () -> P,
    shared: suspend (SharedGeneration, P, ReadLedger.Reservation) -> T,
    unshared: suspend (ReadLedger.Reservation) -> T,
): T {
    val workspace = sharedWorkspace ?: return readLedger.withWaitingReservation(wait, read = unshared)
    val ticket = workspace.ticket()
    val (revision, probed) = ontologyReadTransaction(database) { currentOntologyRevision() to probe() }
    val lease = workspace.lease(revision, ticket, wait)
    return leasedOrUnshared(readLedger, lease, wait, { generation, reservation -> shared(generation, probed, reservation) }, unshared)
}

/**
 * The ids the `q` filter matches (null when the filter has none), read inside T1 by the database's own accent- and case-insensitive
 * predicate — the same [qPredicate] the unshared read folds into its SQL.
 */
internal suspend fun EntityService.qMatchIds(q: String?): Set<UInt>? {
    if (q == null) return null
    val entities = EntityService.Entities
    return entities.select(entities.id).where { active() and qPredicate(q) }.map { it[entities.id].value }.toList().toSet()
}

/** The candidate blueprints of [filter] (every active one without a `blueprint` filter); null when it names only unknown blueprints. */
internal fun SharedGeneration.candidates(filter: EntityGraphFilter): List<EntityService.ActiveBlueprint>? =
    if (filter.blueprints.isEmpty()) {
        blueprints
    } else {
        resolveBlueprintsFilter(filter.blueprints, blueprintsByIdentifierFolded).ifEmpty { null }
    }

/**
 * The rows [filter] shows, id ASC: those of its candidate blueprints ([candidates], folded like the unshared `shownScope`) that the `q`
 * filter matched ([matchIds], null = no `q`). Null when the filter names only unknown blueprints (an empty graph and report).
 */
internal fun SharedGeneration.shownRows(filter: EntityGraphFilter, matchIds: Set<UInt>?): List<SharedRow>? {
    val candidates = candidates(filter) ?: return null
    val blueprintIds = if (filter.blueprints.isEmpty()) null else candidates.mapTo(HashSet()) { it.id }
    if (blueprintIds == null && matchIds == null) return rows
    return rows.filter { (blueprintIds == null || it.blueprintId in blueprintIds) && (matchIds == null || it.id in matchIds) }
}

// A node's object, its five or six String fields and a list slot (the strings are the generation's: only the id is new) and an edge's
// object with its list (its strings are the generation's relation keys and the node ids).
private const val SHARED_GRAPH_NODE_BYTES = 96L
private const val SHARED_GRAPH_EDGE_BYTES_DTO = 96L

/**
 * The estimated heap of an [EntityGraph] built over the generation: nodes x (96 + 2 x id length) + edges x 96 — the DTO's strings are the
 * generation's, only the node ids are new. The 2.48.0 [graphResponseEstimate] stays for the unshared path.
 */
internal fun sharedGraphResponseEstimate(graph: EntityGraph): Long =
    graph.nodes.sumOf { SHARED_GRAPH_NODE_BYTES + UTF16_BYTES_PER_CHAR * it.id.length } + graph.edges.size * SHARED_GRAPH_EDGE_BYTES_DTO

/**
 * The Entity graph over [generation] — the same nodes and edges, in the same order, as the unshared read. Without a query: admitted at
 * [SharedGeneration.graphRoom] of the shown rows, then [graphSources] and [buildEntityGraph]. With one: admitted at
 * [SharedGeneration.queryRoom] over every row, the conformance facts read in their own short transaction (T3), the query evaluated, its
 * wrappers dropped and the room recycled, then the graph built for the rows shown AND returned. Returns only the DTO.
 */
internal suspend fun EntityService.sharedGraph(
    generation: SharedGeneration,
    filter: EntityGraphFilter,
    matchIds: Set<UInt>?,
    parsed: ParsedQuery?,
    reservation: ReadLedger.Reservation,
): EntityGraph {
    val shown = generation.shownRows(filter, matchIds) ?: return EntityGraph(emptyList(), emptyList())
    val graphed = if (parsed == null) {
        reservation.reserve(generation.graphRoom(shown, matchIds?.size ?: 0))
        shown
    } else {
        val matched = sharedQueryMatches(generation, parsed, reservation)
        // The evaluation's wrappers, decoded properties and query graph are out of scope: its room is reused for the graph below.
        reservation.recycle()
        val returned = shown.filter { (it.blueprint to it.identifier) in matched }
        reservation.charge(generation.graphRoom(returned, matchIds?.size ?: 0))
        returned
    }
    val (sources, findingsByRowId) = graphSources(
        graphed.map { LeasedRow(it, shown = true, reservation) }, generation, generation.blueprintsById, generation.definitionsByIdentifier,
    )
    return buildEntityGraph(sources, generation.graphBlueprintsById) { source -> findingsByRowId[source.id] ?: 0 }
}

/** Evaluates [parsed] over EVERY row of [generation] (each a fresh [LeasedRow]) and returns only the `RETURN`ed identities. */
private suspend fun EntityService.sharedQueryMatches(
    generation: SharedGeneration,
    parsed: ParsedQuery,
    reservation: ReadLedger.Reservation,
): Set<Pair<String, String>> {
    reservation.reserve(generation.queryRoom(parsed.propertyReads.resolve(generation.blueprintsByIdentifier.keys), peek = false))
    val rows = generation.rows.map { LeasedRow(it, shown = false, reservation) }
    // T3: read-committed against the workspace, the tolerance `.claude/docs/entity-query-language.md` documents for the facts.
    val conformance = if (parsed.conformanceReads.isEmpty || conformanceFacts == null) {
        QueryConformance.NONE
    } else {
        suspendTransaction(database) { loadQueryConformance(parsed.conformanceReads, rows, reservation) }
    }
    val plan = GraphQueryPlan(
        parsed.query, parsed.slots, rows, generation.graphBlueprintsByIdentifier, parsed.hierarchies, parsed.textLength, conformance,
    )
    return evaluateEntityQuery(plan).rows.mapTo(HashSet()) { it.key }
}

/** What an Errors read reads in T1 beside the revision: the ids its `q` matched and the parts the revision does not cover. */
internal class ErrorsProbe(val matchIds: Set<UInt>?, val inputs: ErrorInputs)

/**
 * The REST Errors report over [generation] — the same rows as the unshared read: admitted at [SharedGeneration.scanRoom] of the shown
 * rows, subjects built with [LeasedRow]s and the generation's lookups (findings charged as built), [ErrorsProbe.inputs] read in T1, the
 * generation's query schema, then the unchanged [entityErrorsReport]. Returns only the DTO.
 */
internal fun EntityService.sharedErrorReport(
    generation: SharedGeneration,
    filter: EntityGraphFilter,
    probe: ErrorsProbe,
    checks: List<ErrorCheck>,
    checkOutcomes: Map<UInt, ErrorCheckOutcome>,
    reservation: ReadLedger.Reservation,
): EntityErrorsReport {
    val candidates = generation.candidates(filter)
    val (entities, blueprintCandidates) = if (candidates == null) {
        emptyList<EntityErrorEntitySubject>() to emptyList()
    } else {
        val shown = checkNotNull(generation.shownRows(filter, probe.matchIds))
        reservation.reserve(generation.scanRoom(shown))
        materializeEntityErrorSubjects(
            shown.map { LeasedRow(it, shown = true, reservation) }, generation, candidates, generation.blueprintsById,
            generation.definitionsByIdentifier, budget = null, reservation = reservation,
        )
    }
    val subjects = probe.inputs.subjects(
        entities, blueprintCandidates, generation.definitionsByIdentifier, generation.schema, checks, checkOutcomes,
    )
    return entityErrorsReport(subjects, budget = null, check = jq::calculationVerdict)
}

/**
 * A scope read's lease (2.49.0): a ticket, the revision in its own short snapshot (closed at once), then the generation of that
 * revision — a [background] caller (the reconciler) never waits for a build and builds as a background reservation.
 */
internal suspend fun EntityService.scopeLease(workspace: SharedWorkspace, background: Boolean, wait: ReadWait): SharedLease? {
    val ticket = workspace.ticket()
    val revision = ontologyReadTransaction(database) { currentOntologyRevision() }
    return workspace.lease(revision, ticket, if (background) ReadWait.NONE else wait, background)
}

/**
 * Runs [block] over [generation] as a [ScopeWorkspace]: a reservation beside the hold (the reconciler's a background one that never
 * waits; a user's may wait within [wait]) admitted at [SharedGeneration.queryRoom] (every row, the largest decoded in passing), every
 * row a [LeasedRow] whose property reads are charged as overflow and memoized for the workspace's lifetime. No fallback once [block]
 * has started.
 */
internal suspend fun <T> EntityService.sharedScopeRead(
    generation: SharedGeneration,
    background: Boolean,
    wait: ReadWait,
    block: suspend (ScopeWorkspace) -> T,
): T {
    val room = generation.queryRoom(emptySet(), peek = true)
    if (background) {
        return readLedger.open(countRefusals = false, background = true, beside = generation.hold).use { reservation ->
            reservation.reserve(room)
            block(ScopeWorkspace(generation.rows.map { LeasedRow(it, shown = false, reservation) }, generation.schema))
        }
    }
    return readLedger.withWaitingReservation(wait, beside = generation.hold) { reservation ->
        reservation.reserve(room)
        block(ScopeWorkspace(generation.rows.map { LeasedRow(it, shown = false, reservation) }, generation.schema))
    }
}
