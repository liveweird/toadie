package ch.nokillswit.entities

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entityquery.QueryConformanceReads
import ch.nokillswit.entityquery.EntityQueryInvalidException
import ch.nokillswit.entityquery.InMemoryQueryExecutor
import ch.nokillswit.entityquery.InMemoryQueryGraph
import ch.nokillswit.entityquery.MAX_CONCURRENT_ENTITY_QUERIES
import ch.nokillswit.entityquery.MAX_QUERY_BINDINGS
import ch.nokillswit.entityquery.Query
import ch.nokillswit.entityquery.QueryBudget
import ch.nokillswit.entityquery.QueryBudgetExceeded
import ch.nokillswit.entityquery.QueryConformance
import ch.nokillswit.entityquery.QueryDiagnostic
import ch.nokillswit.entityquery.QueryDiagnosticCodes
import ch.nokillswit.entityquery.QueryException
import ch.nokillswit.entityquery.QueryGraph
import ch.nokillswit.entityquery.QueryResult
import ch.nokillswit.entityquery.QuerySchema
import ch.nokillswit.entityquery.QueryUse
import ch.nokillswit.entityquery.VariableSlots
import ch.nokillswit.entityquery.PropertyReads
import ch.nokillswit.entityquery.conformanceReads
import ch.nokillswit.entityquery.propertyKeys
import ch.nokillswit.entityquery.propertyReads
import ch.nokillswit.entityquery.resolve
import ch.nokillswit.entityquery.parseEntityQuery
import ch.nokillswit.entityquery.validateAndBind
import ch.nokillswit.entityquery.validateEntityQuery
import ch.nokillswit.infra.concurrency.ChargedJsonBody
import ch.nokillswit.infra.concurrency.MAX_READ_WAITERS
import ch.nokillswit.infra.concurrency.READ_BUDGET_BYTES
import ch.nokillswit.infra.concurrency.READ_RETRY_AFTER_SECONDS
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.acquireWithin
import ch.nokillswit.infra.concurrency.throwReadBudgetHttp
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

/**
 * The Entity graph read and the entity-query orchestration (phase 7, 2.0.0) — `graph` and
 * `checkQuery`, the query parse/validate/evaluate helpers, and the read-budget HTTP mapping.
 * Declared as `EntityService` EXTENSION functions (the `blueprints/BlueprintSync.kt` /
 * `entities/EntityWorkspaceRead.kt` idiom) purely to keep `EntityService.kt` under the repo's
 * `LargeClass` threshold (`config/detekt/detekt.yml`): a pure move, no behaviour change.
 * `queryDeadlineMillis`/`queryClock`/`querySlots`/`loadQuerySchema` widened to `internal` so this
 * file can reach them.
 */

/** Entity-query evaluation logs (budget misses only — never the query text) on this logger, the `entities/JqCalculation.kt` idiom. */
private val queryLog = LoggerFactory.getLogger("ch.nokillswit.entityquery")

/**
 * The dedicated `entity-query` pool every query evaluation runs on (phase 7, 2.0.0 —
 * `.claude/docs/security.md` "Entity query evaluation"): exactly [MAX_CONCURRENT_ENTITY_QUERIES]
 * daemon threads, the same count as the permits [EntityService] hands out, so an evaluation
 * never queues and — unlike `Dispatchers.Default` — a slow query can never starve bcrypt or the
 * request pipeline. Process-lifetime, like `JQ_EXECUTOR` in `JqCalculation.kt`.
 */
private val QUERY_DISPATCHER = Executors.newFixedThreadPool(
    MAX_CONCURRENT_ENTITY_QUERIES,
    ThreadFactory { runnable -> Thread(runnable, "entity-query").apply { isDaemon = true } },
).asCoroutineDispatcher()

/** [graph]'s parse/validate result — produced OUTSIDE any transaction, before the workspace rows are loaded. */
internal data class ParsedQuery(
    val query: Query,
    val slots: VariableSlots,
    val hierarchies: Set<String>,
    val textLength: Int,
    /** Which conformance metas the query reads (a pure AST walk): decides whether any conformance fact is loaded. */
    val conformanceReads: QueryConformanceReads,
    /** Whose `properties` the query decodes, and which of them it keeps (pure AST walks): decides what the read admits for them. */
    val propertyReads: PropertyReads,
    val propertyKeys: Set<String>,
) {
    /** What the query keeps of the rows of the active blueprints [identifiers]. */
    fun keeps(identifiers: Set<String>) = KeptProperties(propertyReads.resolve(identifiers), propertyKeys.size)
}

/** [graph]'s query orchestration payload — non-null only when [EntityGraphFilter.query] is present. */
internal data class GraphQueryPlan(
    val query: Query,
    val slots: VariableSlots,
    /** Undecoded on purpose — [WorkspaceRow.skeleton] decodes/charges on the query pool by [evaluateEntityQuery]. */
    val workspaceRows: List<WorkspaceRow>,
    val blueprintsByIdentifier: Map<String, GraphBlueprint>,
    val hierarchies: Set<String>,
    val textLength: Int,
    /** The `$rules`/`$violations` facts, loaded in the read transaction; [QueryConformance.NONE] unless the query reads one. */
    val conformance: QueryConformance = QueryConformance.NONE,
)

private data class GraphMaterialized(
    val sources: List<EntityGraphSource>,
    val graphBlueprintsById: Map<UInt, GraphBlueprint>,
    val findings: (EntityGraphSource) -> Int,
    val queryPlan: GraphQueryPlan?,
)

/**
 * `GET …/entities/graph`: a plain read (no write-lock — reads never wait behind the
 * blueprints/entities writer lock). `blueprints` folds case-insensitively against the
 * active blueprint identifiers (the list filter's own idiom); if the filter names at
 * least one blueprint and NONE resolve, the graph is empty rather than "no predicate"
 * (an empty resolved-id set must narrow to nothing, not widen to everything). Loads ONLY
 * the rows the filter shows — an edge needs both ends shown, so a hidden row can never
 * contribute a node or an edge (`catalog/Graph.kt`'s rule, one level down) — with no
 * users join (the graph never needs creator display fields). Ownership edges follow the
 * SAME both-ends rule via [EntityGraphSource.team], the EFFECTIVE team. `team` matches that
 * SAME effective value (v1.30.0) through the ONE SQL predicate [EntityService.list] uses
 * ([teamPredicate]), over the candidate blueprints the `blueprints` filter already narrowed to.
 *
 * Phase 7 (2.0.0 — `.claude/docs/entity-query-language.md`): when [EntityGraphFilter.query]
 * is set, the query is parsed/validated OUTSIDE any transaction against one committed read
 * of the blueprints and hierarchies (a refused query never reads an entity row, and the
 * suggestion scan never holds a pooled connection), then one of
 * [MAX_CONCURRENT_ENTITY_QUERIES] permits is taken (none free → `429`, before the workspace
 * is loaded — each in-flight evaluation holds a decoded workspace, or since 2.49.0 its own working
 * set beside the shared generation it leased (`.claude/docs/security.md` "A shared read holds only its
 * own working set, beside the generation it leased"); a refused query costs no
 * permit), and only then is the workspace loaded and the query EVALUATED on the dedicated
 * `entity-query` pool after that transaction closed (the phase-5
 * computed-property rule: a pathological query pins a pool thread, never a pooled connection
 * or the entity write lock). A traversal runs over the FULL active workspace (an entity the
 * other filters hide may still be a hop along the way), and only the `RETURN`ed entities
 * narrow the shown rows.
 */
suspend fun EntityService.graph(filter: EntityGraphFilter, wait: ReadWait = ReadWait.NONE): EntityGraph =
    withParsedQuery(filter.query, wait) { parsed -> graphWithPlan(filter, parsed, wait) }

/**
 * The query prologue every `query`-bearing entity read shares ([graph], the conversion export): with no
 * [query] text, [block] runs with `null`; otherwise the text is parsed/validated OUTSIDE any transaction
 * (a refused query never reads an entity row), one `entity-query` permit is taken (none free -> `429`,
 * before any workspace is loaded) and released when [block] ends. Since 2.48.0 a caller with a [wait] budget first waits for a
 * permit within it ([acquireQuerySlot]); the same budget then covers [block]'s wait for ledger room.
 */
internal suspend fun <T> EntityService.withParsedQuery(
    query: String?,
    wait: ReadWait = ReadWait.NONE,
    block: suspend (ParsedQuery?) -> T,
): T {
    val parsed = parseQuery(query)
    return withQueryPermit(parsed, wait) { block(parsed) }
}

/** The first half of [withParsedQuery]: [query] parsed and validated outside any transaction, before any permit; null for none. */
internal suspend fun EntityService.parseQuery(query: String?): ParsedQuery? {
    val text = query ?: return null
    val schema = suspendTransaction(database) { loadQuerySchema() }
    val (parsed, slots) = requireValidEntityQuery(text, schema)
    return ParsedQuery(
        parsed, slots, schema.hierarchies, text.length, parsed.conformanceReads(), parsed.propertyReads(), parsed.propertyKeys(),
    )
}

/** The second half: runs [block] under one `entity-query` permit, waited for within [wait] (`429` without one); no [parsed], no permit. */
internal suspend fun <T> EntityService.withQueryPermit(parsed: ParsedQuery?, wait: ReadWait, block: suspend () -> T): T {
    if (parsed == null) return block()
    if (!acquireQuerySlot(wait)) {
        queryRefusals.incrementAndGet()
        throw TooManyRequestsException("Too many entity queries are being evaluated — retry shortly", READ_RETRY_AFTER_SECONDS)
    }
    try {
        return block()
    } finally {
        querySlots.release()
    }
}

/**
 * Takes one query permit at once, or (2.48.0) waits for one within what is left of [wait] — at most [MAX_READ_WAITERS] readers wait
 * at once, the next is refused at once. False when none came: the caller answers its `429`.
 */
internal suspend fun EntityService.acquireQuerySlot(wait: ReadWait): Boolean = querySlots.acquireWithin(wait, queryWaiters)

private suspend fun EntityService.graphWithPlan(filter: EntityGraphFilter, parsed: ParsedQuery?, wait: ReadWait): EntityGraph =
    try {
        graphRead(
            wait,
            shared = { generation, reservation -> sharedGraph(generation, filter, parsed, reservation, wait) },
            unshared = { reservation -> buildGraph(filter, parsed, reservation) },
        )
    } catch (cause: ReadBudgetExceeded) {
        throwReadBudgetQuery(cause)
    }

/**
 * The graph's read entry (2.49.0): over the shared workspace ([sharedOrUnshared]; T1 reads only the revision, the ids the `q`, `team` and
 * review filters match are read inside the shared read's reservation).
 */
private suspend fun <T> EntityService.graphRead(
    wait: ReadWait,
    shared: suspend (SharedGeneration, ReadLedger.Reservation) -> T,
    unshared: suspend (ReadLedger.Reservation) -> T,
): T = sharedOrUnshared(wait, {}, { generation, _, reservation -> shared(generation, reservation) }, unshared)

/**
 * [graph]'s ROUTE form (2.47.0): the JSON the response carries, built and ENCODED inside the one reservation
 * (`.claude/docs/security.md` "The response of a whole-workspace read is built inside its reservation"). [buildGraph] returns only
 * the DTO, so the decoded rows and sources are out of scope when [ReadLedger.Reservation.recycle] declares what was charged for
 * them unreachable; the DTO's estimate and the encoded chunks are then charged against that same room, and a response that
 * outweighs it is refused as any other overrun (`400` alone, `429` beside a sibling). The reservation closes once the body is
 * complete. [graph] stays the in-process seam returning the DTO.
 */
suspend fun EntityService.graphBody(filter: EntityGraphFilter, wait: ReadWait = ReadWait.NONE, gzip: Boolean = false): ChargedJsonBody =
    withParsedQuery(filter.query, wait) { parsed ->
        try {
            graphRead(
                wait,
                shared = { generation, reservation -> sharedGraphBody(generation, filter, parsed, reservation, wait, gzip) },
                unshared = { reservation ->
                    val graph = buildGraph(filter, parsed, reservation)
                    reservation.recycle()
                    reservation.charge(graphResponseEstimate(graph))
                    ChargedJsonBody.encode(reservation, blueprintJson, EntityGraph.serializer(), graph)
                },
            )
        } catch (cause: ReadBudgetExceeded) {
            throwReadBudgetQuery(cause)
        }
    }

/**
 * [graphBody]'s shared response (2.49.0): [sharedGraph] returns only the DTO, so the wrappers and sources are out of scope when the room
 * is recycled; the DTO is charged at [sharedGraphResponseEstimate] and encoded inside the same reservation. An UNFILTERED graph
 * ([isUnfiltered]) is encoded once per generation and kept with it ([SharedGeneration.unfilteredGraphBody], waiting within [wait] for a
 * reader encoding it now); every other filter builds its own.
 */
private suspend fun EntityService.sharedGraphBody(
    generation: SharedGeneration,
    filter: EntityGraphFilter,
    parsed: ParsedQuery?,
    reservation: ReadLedger.Reservation,
    wait: ReadWait,
    gzip: Boolean,
): ChargedJsonBody {
    val encode: suspend () -> ChargedJsonBody = {
        val graph = sharedGraph(generation, filter, parsed, reservation, wait)
        reservation.recycle()
        reservation.charge(sharedGraphResponseEstimate(graph))
        ChargedJsonBody.encode(reservation, blueprintJson, EntityGraph.serializer(), graph)
    }
    return if (filter.isUnfiltered) generation.unfilteredGraphBody(readLedger, wait, reservation, gzip, encode) else encode()
}

/**
 * The graph whose body the shared workspace keeps: exactly no `blueprint`, no `q`, no `team`, no `query` and no review filter (blank
 * parameters are dropped by the route already). A `blueprint` filter naming every blueprint is not it: it is answered, and encoded,
 * per read.
 */
private val EntityGraphFilter.isUnfiltered: Boolean
    get() = blueprints.isEmpty() && q == null && team == null && query == null && review == null

// A node keeps its object, five or six String objects with their arrays and a list slot (~256 B before content); an edge its object, two
// or three Strings and the hierarchies list (~160 B). The CONTENT is the strings' actual length at two bytes per char: a title or an
// identifier outside Latin-1 makes its String UTF-16, and counting every string that way is the cheap conservative reading.
private const val GRAPH_NODE_BASE_BYTES = 256L
private const val GRAPH_EDGE_BASE_BYTES = 160L

/** The estimated heap of the built [EntityGraph] DTO (what stays alive while it is encoded): fixed objects plus the strings' own length. */
internal fun graphResponseEstimate(graph: EntityGraph): Long {
    val nodes = graph.nodes.sumOf { node ->
        GRAPH_NODE_BASE_BYTES + UTF16_BYTES_PER_CHAR *
            (node.id.length + node.identifier.length + node.title.length + (node.icon?.length ?: 0) + node.blueprint.length)
    }
    val edges = graph.edges.sumOf { edge ->
        GRAPH_EDGE_BASE_BYTES + UTF16_BYTES_PER_CHAR *
            (edge.sourceId.length + edge.targetId.length + edge.relation.length + edge.hierarchies.sumOf { it.length })
    }
    return nodes + edges
}

/** The whole graph read minus its reservation: loads, narrows by the query and builds the DTO — and returns ONLY that. */
private suspend fun EntityService.buildGraph(
    filter: EntityGraphFilter,
    parsed: ParsedQuery?,
    reservation: ReadLedger.Reservation,
): EntityGraph {
    val materialized = suspendTransaction(database) { materializeGraph(filter, parsed, reservation) }
        ?: return EntityGraph(emptyList(), emptyList())
    val sources = materialized.queryPlan?.let { plan ->
        narrowByQuery(materialized.sources, materialized.graphBlueprintsById, plan)
    } ?: materialized.sources
    return buildEntityGraph(sources, materialized.graphBlueprintsById, materialized.findings)
}

/**
 * Loads the node/edge SHOWN set (`.claude/docs/persistence.md` "Entity read memory budget"):
 * ONE [loadReadSet] call whose `shownPredicate` is the ordinary `blueprint`/`q`/`team` filter
 * — the graph's own SELECT, replacing the former separate raw-row read — and whose targets
 * are EITHER the whole active workspace (a `query` may traverse through a hidden entity) OR
 * the narrower relation/ownership lookup targets of the shown blueprints (no `query`, since a
 * plain graph never evaluates computed properties). Each SHOWN row's `relations`/`team` are
 * decoded ONCE via [WorkspaceRow.skeleton] (retained, charged: the graph source and the effective team) and its
 * `properties` once more IN PASSING via [WorkspaceRow.peekFull] — for the findings COUNT only, never retained
 * (the findings list is dropped at once, only `.size` is kept); nothing else in this file reads them.
 */
private suspend fun EntityService.materializeGraph(
    filter: EntityGraphFilter,
    parsedQuery: ParsedQuery?,
    reservation: ReadLedger.Reservation,
): GraphMaterialized? {
    val activeBlueprints = loadActiveBlueprints()
    val blueprintsById = activeBlueprints.associateBy { it.id }
    val blueprintsByIdentifier = activeBlueprints.associateBy { it.identifier }
    val definitionsByIdentifier = activeBlueprints.associate { it.identifier to it.definition }
    val graphBlueprintsByIdentifier = activeBlueprints.associate {
        it.identifier to GraphBlueprint(it.identifier, it.title, it.definition, it.hierarchyRelations, it.tiers)
    }

    val scope = shownScope(filter, activeBlueprints) ?: return null

    val targets = if (parsedQuery != null) {
        blueprintsByIdentifier.keys
    } else {
        narrowTargets(scope.candidates.map { it.definition }, definitionsByIdentifier, computed = false)
    }
    // A query evaluation decodes EVERY row's relations and team (the skeleton ratio, targets included) and keeps `properties` only of
    // the rows whose blueprints it reads; the full ratio is prepaid for those alone.
    val graphAdmission = ReadAdmission(shownRatio = ENTITY_SKELETON_ROW_RATIO, peeks = PeekedRows.SHOWN)
    val admission = parsedQuery?.let {
        graphAdmission.copy(
            targetRatio = ENTITY_SKELETON_ROW_RATIO,
            keeps = it.keeps(blueprintsByIdentifier.keys),
        )
    } ?: graphAdmission
    val readSet = loadReadSet(scope.predicate, targets, blueprintsByIdentifier, reservation, admission)
    val shownRows = readSet.rows.filter { it.shown }

    val (sources, findingsByRowId) = graphSources(shownRows, readSet.snapshot, blueprintsById, definitionsByIdentifier)

    val graphBlueprintsById = blueprintsById.mapValues {
        GraphBlueprint(it.value.identifier, it.value.title, it.value.definition, it.value.hierarchyRelations, it.value.tiers)
    }
    return GraphMaterialized(
        sources = sources,
        graphBlueprintsById = graphBlueprintsById,
        findings = { source -> findingsByRowId[source.id] ?: 0 },
        queryPlan = parsedQuery?.let {
            val conformance = loadQueryConformance(it.conformanceReads, readSet.rows, reservation)
            GraphQueryPlan(it.query, it.slots, readSet.rows, graphBlueprintsByIdentifier, it.hierarchies, it.textLength, conformance)
        },
    )
}

/**
 * The graph sources of [rows] (each SHOWN row, in the order given) and each one's findings count, by row id — the ONE per-row pass both
 * the read-set path and the shared workspace (2.49.0) run, so the two answer the same graph by construction. The skeleton (relations +
 * stored team) supplies the source and the effective team — a relations-only document is all the ownership walk reads — while the
 * properties are decoded in passing ([WorkspaceRow.peekFull]), only to count the findings, and dropped — not at all for a row whose
 * findings the shared generation keeps ([WorkspaceRow.findings]).
 */
internal fun graphSources(
    rows: List<WorkspaceRow>,
    lookups: WorkspaceLookups,
    blueprintsById: Map<UInt, EntityService.ActiveBlueprint>,
    definitionsByIdentifier: Map<String, BlueprintDefinition>,
): Pair<List<EntityGraphSource>, Map<UInt, Int>> {
    val findingsByRowId = HashMap<UInt, Int>(rows.size)
    val sources = rows.map { workspaceRow ->
        val definition = blueprintsById.getValue(workspaceRow.blueprintId).definition
        val skeleton = workspaceRow.skeleton()
        val findings = workspaceRow.findings
            ?: entityFindings(workspaceRow.peekFull().document, definition, lookups.targetExists, skeleton.team)
        findingsByRowId[workspaceRow.id] = findings.size
        EntityGraphSource(
            id = workspaceRow.id,
            blueprintId = workspaceRow.blueprintId,
            identifier = workspaceRow.identifier,
            title = workspaceRow.title,
            icon = workspaceRow.icon,
            relations = skeleton.document.relations,
            team = teamValues(effectiveTeam(skeleton.team, skeleton.document, definition, definitionsByIdentifier, lookups.rowLookup)),
        )
    }
    return sources to findingsByRowId
}

/**
 * Evaluates [plan] over the workspace ([InMemoryQueryGraph]) OUTSIDE the caller's
 * transaction, then narrows [sources] to the `RETURN`ed `(blueprint, identifier)` keys —
 * the both-ends rule stays with [buildEntityGraph], unaffected by this narrowing.
 */
private suspend fun EntityService.narrowByQuery(
    sources: List<EntityGraphSource>,
    graphBlueprintsById: Map<UInt, GraphBlueprint>,
    plan: GraphQueryPlan,
): List<EntityGraphSource> {
    val result = evaluateEntityQuery(plan)
    val matched = result.rows.map { it.key }.toSet()
    return sources.filter { source -> (graphBlueprintsById.getValue(source.blueprintId).identifier to source.identifier) in matched }
}

/**
 * Compiles/validates [text] against [schema] — a `QueryException` (the parser's first
 * syntax error) or non-empty validator diagnostics both become [EntityQueryInvalidException],
 * the ONE findings-bearing `400` this endpoint throws for a refused query.
 */
internal fun requireValidEntityQuery(text: String, schema: QuerySchema, use: QueryUse = QueryUse.READ): Pair<Query, VariableSlots> {
    val query = try {
        parseEntityQuery(text)
    } catch (cause: QueryException) {
        throw EntityQueryInvalidException(cause.diagnostics).apply { initCause(cause) }
    }
    val (diagnostics, slots) = validateAndBind(query, schema, use)
    if (diagnostics.isNotEmpty()) throw EntityQueryInvalidException(diagnostics)
    return query to slots
}

/**
 * Decodes the workspace, builds [InMemoryQueryGraph] and runs [InMemoryQueryExecutor] on the
 * dedicated `entity-query` pool ([QUERY_DISPATCHER]) under the cooperative [QueryBudget]:
 * every checkpoint observes caller cancellation and [queryClock], and per-candidate work is
 * capped (`MAX_STRING_OPERAND_CHARS`), so a deadline is honoured within one candidate's work
 * — nothing preempts a running candidate, which is why there is no outer `withTimeout`
 * (it could only cancel at the same checkpoint). A miss is [EntityQueryInvalidException]
 * with ONE [QueryDiagnostic] naming the budget code; [kotlinx.coroutines.CancellationException]
 * propagates unchanged.
 */
internal suspend fun EntityService.evaluateEntityQuery(plan: GraphQueryPlan): QueryResult {
    val budget = QueryBudget(queryDeadlineMillis, nanoTime = queryClock)
    try {
        return evaluateOnQueryPool(
            plan.workspaceRows, plan.blueprintsByIdentifier, plan.hierarchies, plan.query, plan.slots, budget, plan.conformance,
            plan.query.propertyKeys(),
        ) { it }
    } catch (cause: QueryBudgetExceeded) {
        logQueryBudgetMiss(cause.code, plan.textLength)
        throw EntityQueryInvalidException(listOf(budgetDiagnostic(cause.code))).apply { initCause(cause) }
    }
    // ReadBudgetExceeded from row.skeleton() propagates unhandled — mapped by graphWithPlan's
    // catch (`throwReadBudgetQuery`), never confused with a QueryBudgetExceeded miss.
}

/**
 * The one evaluation body [evaluateEntityQuery] and the conformance scope reads (`EntityScopeRead.kt`)
 * share: on [QUERY_DISPATCHER], decode/charge relations+team for EVERY workspace row UNDER [budget] before
 * [InMemoryQueryGraph]'s own (unbudgeted) index-building loops touch them — `properties` stays untouched
 * (and uncharged) unless a WHERE actually reads one, and then the row keeps the values of [propertyKeys] alone (`QueryRow.property`,
 * `.claude/docs/persistence.md`) — then runs the executor and hands its result to [collect], still on the
 * pool, so a caller's per-row follow-up work (effective teams, undetermined counts) never leaves it.
 * A [QueryBudgetExceeded] from the executor or from [collect] is the caller's to map.
 */
internal suspend fun <R> evaluateOnQueryPool(
    rows: List<WorkspaceRow>,
    blueprintsByIdentifier: Map<String, GraphBlueprint>,
    hierarchies: Set<String>,
    query: Query,
    slots: VariableSlots,
    budget: QueryBudget,
    conformance: QueryConformance,
    propertyKeys: Set<String>,
    collect: suspend (QueryResult) -> R,
): R = withContext(QUERY_DISPATCHER) {
    for (row in rows) {
        budget.checkpoint()
        row.skeleton()
    }
    val graph: QueryGraph = InMemoryQueryGraph(rows.map { it.view }, blueprintsByIdentifier, hierarchies, conformance, propertyKeys)
    collect(InMemoryQueryExecutor().execute(query, slots, graph, budget))
}

/** The diagnostic a [QueryBudgetExceeded] with [code] is reported as (the graph's `400` body and the conformance preview's `200`). */
internal fun EntityService.budgetDiagnostic(code: String): QueryDiagnostic =
    if (code == QueryDiagnosticCodes.BINDING_LIMIT) {
        QueryDiagnostic(code, "The query produced more than $MAX_QUERY_BINDINGS intermediate bindings")
    } else {
        deadlineDiagnostic()
    }

private fun EntityService.deadlineDiagnostic(): QueryDiagnostic =
    QueryDiagnostic(QueryDiagnosticCodes.DEADLINE_EXCEEDED, "The query exceeded its $queryDeadlineMillis ms evaluation budget")

private fun logQueryBudgetMiss(code: String, textLength: Int) {
    queryLog.debug("entity query budget miss ({}): queryLength={}", code, textLength)
}

/** The diagnostic an own-request [ReadBudgetExceeded] is reported as — one wording for every query-shaped read. */
internal fun workspaceTooLargeDiagnostic(): QueryDiagnostic = QueryDiagnostic(
    code = QueryDiagnosticCodes.WORKSPACE_TOO_LARGE,
    message = "The entity workspace exceeds the $READ_BUDGET_BYTES-byte read budget — " +
        "narrow the blueprint filter or reduce stored documents",
)

/** [graph]'s query-shaped twin of `throwReadBudgetHttp` — an own-request miss is a query-shaped `400` (with or without a `query`). */
private fun throwReadBudgetQuery(cause: ReadBudgetExceeded): Nothing {
    if (cause.ownRequest) throw EntityQueryInvalidException(listOf(workspaceTooLargeDiagnostic()))
    throwReadBudgetHttp(cause, "entity")
}

/**
 * `POST …/entities/query/check`: parses/validates [text] against the CURRENT active
 * blueprints/`hierarchies` — never evaluates it, never throws (a [QueryException] simply
 * RETURNS its diagnostics, the parser's own failure shape). Blank text has no diagnostics.
 */
suspend fun EntityService.checkQuery(text: String, use: QueryUse = QueryUse.READ): List<QueryDiagnostic> {
    if (text.isBlank()) return emptyList()
    val schema = suspendTransaction(database) { loadQuerySchema() }
    // Outside the transaction: the suggestion scan is CPU work, never on a pooled connection.
    return try {
        validateEntityQuery(parseEntityQuery(text), schema, use)
    } catch (e: QueryException) {
        e.diagnostics
    }
}
