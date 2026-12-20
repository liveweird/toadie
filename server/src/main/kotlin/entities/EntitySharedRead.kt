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
import kotlinx.coroutines.flow.toSet
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/*
 * The readers of the shared workspace (2.49.0, `.claude/docs/security.md` "A shared read holds only its own working set, beside the
 * generation it leased"): the Entity graph, the REST Errors report and the conformance scope reads take the ontology revision as the
 * first statement of their own short snapshot (T1, closed before anything else), lease the generation of that revision, and compute
 * over it inside a reservation opened BESIDE its hold, admitted at their kind's figure
 * (`SharedGeneration.scanRoom`/`graphRoom`/`queryRoom`) and charged with it at once ([occupy]), so whatever is charged later —
 * findings, decoded `properties`, the ids a `q`, `team` or review filter matches — is the read's overflow, never a draw on room booked
 * for something else. Both paths feed the same pure builders ([graphSources], [materializeEntityErrorSubjects], [entityErrorsReport],
 * [evaluateOnQueryPool]) with rows in id order. A read the generation leaves no room for falls back to its 2.48.0 path; contention is
 * never a fallback.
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
    override val findings: List<EntityFinding>? = null,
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
    override val documentLength: Int get() = row.documentLength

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

/** The candidate blueprints of [filter] (every active one without a `blueprint` filter); null when it names only unknown blueprints. */
internal fun SharedGeneration.candidates(filter: EntityGraphFilter): List<EntityService.ActiveBlueprint>? =
    if (filter.blueprints.isEmpty()) {
        blueprints
    } else {
        resolveBlueprintsFilter(filter.blueprints, blueprintsByIdentifierFolded).ifEmpty { null }
    }

/**
 * The rows [filter] shows, id ASC: those of its candidate blueprints ([candidates], folded like the unshared `shownScope`) that the
 * `q`, `team` and review filters matched ([matchIds], null = none of them). Null when the filter names only unknown blueprints (an
 * empty graph and report).
 */
internal fun SharedGeneration.shownRows(filter: EntityGraphFilter, matchIds: Set<UInt>?): List<SharedRow>? {
    val candidates = candidates(filter) ?: return null
    val blueprintIds = if (filter.blueprints.isEmpty()) null else candidates.mapTo(HashSet()) { it.id }
    if (blueprintIds == null && matchIds == null) return rows
    return rows.filter { (blueprintIds == null || it.blueprintId in blueprintIds) && (matchIds == null || it.id in matchIds) }
}

/**
 * [shownRows] of a shared read: the ids the `q`, `team` and review filters match are read by [sharedMatches] inside [reservation] and
 * dropped when this returns — only the rows are kept.
 */
internal suspend fun EntityService.sharedShownRows(
    generation: SharedGeneration,
    filter: EntityGraphFilter,
    reservation: ReadLedger.Reservation,
): List<SharedRow>? {
    if (generation.candidates(filter) == null) return null
    return generation.shownRows(filter, sharedMatches(generation, filter, reservation))
}

/**
 * The ids the `q`, `team` (2.76.0) and review filters match (null when the filter has none of them; 2.73.0: the review status is read
 * here, from the database, and never from the generation — a mark bumps no revision), read AFTER the lease, inside the read's
 * [reservation], in their own short transaction (T3), by the unshared read's own SQL predicate ([shownScope] over the generation's
 * blueprints: the `blueprint` narrowing, [qPredicate] and [teamPredicate], whose PostgreSQL `unaccent` and `lower()` fold Kotlin cannot
 * reproduce) — every id charged [SHARED_MATCH_ID_BYTES] as it arrives, so the set is never held outside the ledger, and never across a
 * wait. Read-committed against the generation: a write committed after the generation's revision may move a row in or out of the match,
 * the tolerance the conformance facts have (`.claude/docs/persistence.md` "Ontology revision (V39)").
 */
private suspend fun EntityService.sharedMatches(
    generation: SharedGeneration,
    filter: EntityGraphFilter,
    reservation: ReadLedger.Reservation,
): Set<UInt>? {
    if (filter.q == null && filter.team == null && filter.review == null) return null
    val scope = shownScope(filter, generation.blueprints) ?: return emptySet()
    val entities = EntityService.Entities
    return suspendTransaction(database) {
        entities.select(entities.id).where { scope.predicate }
            .map { row ->
                reservation.charge(SHARED_MATCH_ID_BYTES)
                row[entities.id].value
            }
            .toSet(HashSet())
    }
}

/**
 * Admits [room] and accounts for it at once: what the room stands for (the read's own wrappers, sources, subjects or evaluator rows and
 * the row decoded in passing) is never left in the prepaid pool for a later [ReadLedger.Reservation.charge] to draw on, so what is
 * charged after it is overflow on top.
 */
private fun ReadLedger.Reservation.occupy(room: Long) {
    reserve(room)
    charge(room)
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

/** [shown] wrapped for one read, each row with the findings the generation keeps for it when it has them ([SharedFindings.of]). */
private suspend fun EntityService.judgedRows(
    generation: SharedGeneration,
    shown: List<SharedRow>,
    reservation: ReadLedger.Reservation,
    wait: ReadWait,
): List<LeasedRow> {
    val findings = generation.findings.of(shown, readLedger, wait)
    return shown.mapIndexed { index, row -> LeasedRow(row, shown = true, reservation, findings?.get(index)) }
}

/**
 * The Entity graph over [generation] — the same nodes and edges, in the same order, as the unshared read. Without a query: the shown rows
 * ([sharedShownRows]), then [SharedGeneration.graphRoom] of them admitted and occupied, then [graphSources] and [buildEntityGraph]. With
 * one: [SharedGeneration.queryRoom] over every row admitted and its per-row part occupied (decoded `properties` draw only on the
 * property prepay, then overflow), the conformance facts read in their own short transaction (T3), the query evaluated, its wrappers
 * dropped and the room recycled, then [SharedGeneration.graphRoom] of the rows shown AND returned charged and the graph built for them.
 * Returns only the DTO.
 */
internal suspend fun EntityService.sharedGraph(
    generation: SharedGeneration,
    filter: EntityGraphFilter,
    parsed: ParsedQuery?,
    reservation: ReadLedger.Reservation,
    wait: ReadWait,
): EntityGraph {
    val shown = sharedShownRows(generation, filter, reservation) ?: return EntityGraph(emptyList(), emptyList())
    val graphed = if (parsed == null) {
        reservation.occupy(generation.graphRoom(shown))
        shown
    } else {
        val matched = sharedQueryMatches(generation, parsed, reservation)
        // The `q` ids, the evaluation's wrappers, decoded properties and query graph are out of scope: its room is reused below.
        reservation.recycle()
        val returned = shown.filter { (it.blueprint to it.identifier) in matched }
        reservation.charge(generation.graphRoom(returned))
        returned
    }
    val (sources, findingsByRowId) = graphSources(
        judgedRows(generation, graphed, reservation, wait), generation, generation.blueprintsById, generation.definitionsByIdentifier,
    )
    return buildEntityGraph(sources, generation.graphBlueprintsById) { source -> findingsByRowId[source.id] ?: 0 }
}

/**
 * Evaluates [parsed] over EVERY row of [generation] (each a fresh [LeasedRow]) and returns only the `RETURN`ed identities. The room's
 * per-row part ([SHARED_QUERY_ROW_BYTES] a row: the evaluator's own rows and index entries) is charged at once, so the `properties` the
 * rows decode draw only on the (8 - 3) x octets prepaid for the blueprints the query reads, and overflow past it.
 */
private suspend fun EntityService.sharedQueryMatches(
    generation: SharedGeneration,
    parsed: ParsedQuery,
    reservation: ReadLedger.Reservation,
): Set<Pair<String, String>> {
    reservation.reserve(generation.queryRoom(parsed.propertyReads.resolve(generation.blueprintsByIdentifier.keys), peek = false))
    reservation.charge(generation.rows.size * SHARED_QUERY_ROW_BYTES)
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

/**
 * The REST Errors report over [generation] — the same rows as the unshared read: the shown rows ([sharedShownRows]), their
 * [SharedGeneration.scanRoom] admitted and occupied (so findings the generation does not keep, charged as each subject is built, are
 * overflow), subjects built with
 * [LeasedRow]s and the generation's lookups, [inputs] read in T1, the generation's query schema, then the unchanged [entityErrorsReport].
 * Returns only the DTO.
 */
internal suspend fun EntityService.sharedErrorReport(
    generation: SharedGeneration,
    filter: EntityGraphFilter,
    inputs: ErrorInputs,
    checks: List<ErrorCheck>,
    checkOutcomes: Map<UInt, ErrorCheckOutcome>,
    reservation: ReadLedger.Reservation,
    wait: ReadWait,
): EntityErrorsReport {
    val candidates = generation.candidates(filter)
    val (entities, blueprintCandidates) = if (candidates == null) {
        emptyList<EntityErrorEntitySubject>() to emptyList()
    } else {
        val shown = checkNotNull(sharedShownRows(generation, filter, reservation))
        reservation.occupy(generation.scanRoom(shown))
        // After the occupation, so the shared-address groups and their findings are overflow, never a draw on its room.
        inputs.charge(reservation)
        materializeEntityErrorSubjects(
            judgedRows(generation, shown, reservation, wait), generation, candidates, generation.blueprintsById,
            generation.definitionsByIdentifier, budget = null, reservation = reservation,
        )
    }
    val subjects = inputs.subjects(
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
 * waits; a user's may wait within [wait]) admitted at [SharedGeneration.scopeRoom] (every row, the largest decoded in passing) and
 * occupied at once, every row a [LeasedRow] whose property reads are therefore charged as overflow and memoized for the workspace's
 * lifetime. No fallback once [block] has started.
 */
internal suspend fun <T> EntityService.sharedScopeRead(
    generation: SharedGeneration,
    background: Boolean,
    wait: ReadWait,
    block: suspend (ScopeWorkspace) -> T,
): T {
    if (background) {
        return readLedger.open(countRefusals = false, background = true, beside = generation.hold).use { reservation ->
            reservation.occupy(generation.scopeRoom)
            block(ScopeWorkspace(generation.rows.map { LeasedRow(it, shown = false, reservation) }, generation.schema))
        }
    }
    return readLedger.withWaitingReservation(wait, beside = generation.hold) { reservation ->
        reservation.occupy(generation.scopeRoom)
        block(ScopeWorkspace(generation.rows.map { LeasedRow(it, shown = false, reservation) }, generation.schema))
    }
}
