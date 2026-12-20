package ch.nokillswit.entities

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.entityquery.EntityQueryInvalidException
import ch.nokillswit.entityquery.QueryBudgetExceeded
import ch.nokillswit.entityquery.QueryConformance
import ch.nokillswit.entityquery.QueryDiagnostic
import ch.nokillswit.entityquery.conformanceReads
import ch.nokillswit.entityquery.propertyKeys
import ch.nokillswit.entityquery.subjectReads
import ch.nokillswit.infra.concurrency.READ_RETRY_AFTER_SECONDS
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.throwReadBudgetHttp
import ch.nokillswit.infra.concurrency.withWaitingReservation
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import ch.nokillswit.entityquery.Query
import ch.nokillswit.entityquery.QueryBudget
import ch.nokillswit.entityquery.QuerySchema
import ch.nokillswit.entityquery.QueryUse
import ch.nokillswit.entityquery.SubjectReads
import ch.nokillswit.entityquery.VariableSlots
import ch.nokillswit.entityquery.isNull
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.db.ontologyReadTransaction
import org.jetbrains.exposed.v1.core.Op

/**
 * The whole-workspace read the conformance scope queries share (`.claude/docs/conformance.md`): one
 * `entity-query` permit, one [ReadLedger] reservation and the active blueprints, hierarchies and every
 * active entity row, handed to a caller who evaluates any number of scope queries over it ([evaluateScope])
 * OUTSIDE any transaction, on the `entity-query` pool — the `graph` read's discipline (`EntityGraphRead.kt`)
 * with the workspace as the only shown set. Unshared (the 2.48.0 path) the rows are ONE repeatable-read
 * snapshot decoded into this read's reservation; over the shared workspace (2.49.0) they are the leased
 * generation's, wrapped per read (`.claude/docs/security.md` "A shared read holds only its own working set,
 * beside the generation it leased"). The preview evaluates one query over it, the reconciler every active rule's.
 */
internal class ScopeWorkspace(val rows: List<WorkspaceRow>, val schema: QuerySchema) {
    /** Rows by the evaluator's own identity — (blueprint identifier, entity identifier), byte-exact. */
    val rowsByKey: Map<Pair<String, String>, WorkspaceRow> by lazy { rows.associateBy { it.blueprint to it.identifier } }

    private var sharedKeys: Set<String> = emptySet()

    /**
     * Names the properties the queries about to run over this workspace read (2.81.0), so a row several of them read is decoded once and
     * keeps the values they all need. Optional: a query reads its own keys either way ([keysOf]).
     */
    fun keep(queries: List<Query>) {
        sharedKeys = queries.flatMapTo(HashSet()) { it.propertyKeys() }
    }

    /** What a row read by [query] keeps. */
    fun keysOf(query: Query): Set<String> = query.propertyKeys().let { own -> if (sharedKeys.containsAll(own)) sharedKeys else own }
}

/**
 * One entity in a scope, as plain values (never the row, so the read's rows — and the lease on a shared generation — can go once the
 * read ends): its id and identity and its EFFECTIVE team values (the primary team first).
 */
internal class ScopeMember(val id: UInt, val blueprint: String, val identifier: String, val title: String, val team: List<String>)

/** [evaluateScope]'s answer: the entities in scope and how many same-blueprint entities are undetermined. */
internal class ScopeEvaluation(val members: List<ScopeMember>, val undetermined: Int)

/**
 * Runs [block] over the workspace snapshot while the permit and the ledger reservation are still held —
 * both released when it ends. No free permit is a `429` before anything is read. A [background] caller's refusals are not counted in the
 * telemetry pressure figures (they are not user-facing; the caller retries on its own schedule). A
 * [ch.nokillswit.infra.concurrency.ReadBudgetExceeded] from the read or from the decode charges inside
 * [block] propagates to the caller, which maps an own-request miss and contention differently — as does a contention refusal of the
 * shared workspace's lease (2.49.0). [leaseWait] (default [wait]) bounds only the wait for a shared-workspace build in flight.
 */
internal suspend fun <T> EntityService.withScopeWorkspace(
    background: Boolean = false,
    wait: ReadWait = ReadWait.NONE,
    leaseWait: ReadWait = wait,
    block: suspend (ScopeWorkspace) -> T,
): T {
    // Only a caller with a [wait] budget waits (2.48.0: the scope preview, T-CR-12); the background reconciler never does.
    if (!(if (background) querySlots.tryAcquire() else acquireQuerySlot(wait))) {
        // A background caller (the conformance reconciler) retries on its own schedule: its refusals are not user traffic, so they
        // stay out of the pressure figures the telemetry panel shows (`queryRefusals` here, the ledger's `refusals` below).
        if (!background) queryRefusals.incrementAndGet()
        throw TooManyRequestsException("Too many entity queries are being evaluated — retry shortly", READ_RETRY_AFTER_SECONDS)
    }
    try {
        // 2.49.0: the shared generation of the current revision when it leaves room for this read beside it (a build in flight is
        // waited for within [leaseWait]; a background caller never waits for one); otherwise the 2.48.0 read below.
        sharedWorkspace?.let { workspace -> sharedScope(workspace, background, wait, leaseWait, block) }?.let { return it.value }
        if (background) {
            return readLedger.open(countRefusals = false, background = true).use { reservation ->
                block(ontologyReadTransaction(database) { loadScopeWorkspace(reservation) })
            }
        }
        // The workspace is loaded inside the waiting reservation; [block] runs after it, on the room the load was granted.
        return readLedger.withWaitingReservation(wait) { reservation ->
            val workspace = ontologyReadTransaction(database) { loadScopeWorkspace(reservation) }
            block(workspace)
        }
    } finally {
        querySlots.release()
    }
}

/** A value [sharedScope] computed (a holder, so a block answering `null` is still an answer). */
private class SharedScopeAnswer<T>(val value: T)

/**
 * [block] over the shared generation of the current revision, or null — the caller then reads unshared: no lease (the revision is
 * unshareable, or the build read an earlier one), or a generation that leaves no room for a scope read beside it, which is given up
 * ([SharedWorkspace.giveWay]) once the lease is released, so the unshared read — the reconciler's background one included, which never
 * evicts — is not kept out by it.
 */
private suspend fun <T> EntityService.sharedScope(
    workspace: SharedWorkspace,
    background: Boolean,
    wait: ReadWait,
    leaseWait: ReadWait,
    block: suspend (ScopeWorkspace) -> T,
): SharedScopeAnswer<T>? {
    val lease = scopeLease(workspace, background, leaseWait) ?: return null
    val generation = lease.generation
    lease.use {
        if (readLedger.fitsBeside(generation.hold, generation.scopeRoom)) {
            return SharedScopeAnswer(sharedScopeRead(generation, background, wait, block))
        }
    }
    workspace.giveWay(generation)
    return null
}

private suspend fun EntityService.loadScopeWorkspace(reservation: ReadLedger.Reservation): ScopeWorkspace {
    val active = loadActiveBlueprints()
    val blueprintsByIdentifier = active.associateBy { it.identifier }
    val graphBlueprints = active.associate {
        it.identifier to GraphBlueprint(it.identifier, it.title, it.definition, it.hierarchyRelations, it.tiers)
    }
    val schema = QuerySchema(graphBlueprints, loadActiveHierarchies())
    // Every row is decoded by a scope evaluation (the skeletons always, the properties of what a WHERE or the undetermined count reads),
    // so each is admitted at the decoded-row ratio, not the lookup-target one: the estimate must stay conservative.
    val admission = ReadAdmission(
        shownRatio = ENTITY_SKELETON_ROW_RATIO, targetRatio = ENTITY_SKELETON_ROW_RATIO, peeks = PeekedRows.ALL,
    )
    val readSet = loadReadSet(Op.FALSE, blueprintsByIdentifier.keys, blueprintsByIdentifier, reservation, admission)
    return ScopeWorkspace(readSet.rows, schema)
}

/**
 * Evaluates one already validated scope query over [workspace] under a FRESH [QueryBudget] (a rule's
 * budget is its own, never what the previous rule left), on the `entity-query` pool. A budget miss is a
 * [ch.nokillswit.entityquery.QueryBudgetExceeded] for the caller to map ([budgetDiagnostic]). [reads]
 * (null = none) additionally drives the undetermined count: rows of the blueprints [SubjectReads.labels]
 * names that are NOT in scope and leave unset at least one property the query reads that their blueprint
 * declares — unset is absent or JSON `null`.
 */
internal suspend fun EntityService.evaluateScope(
    workspace: ScopeWorkspace,
    query: Query,
    slots: VariableSlots,
    reads: SubjectReads?,
): ScopeEvaluation {
    // Third and last layer of the scope refusal (the validator's `QueryUse.SCOPE` and the three call sites are the first two): a scope is
    // evaluated WITHOUT conformance facts, so a query that reads one must never get here and silently see `[]`.
    require(query.conformanceReads().isEmpty) { "a scope query must not read \$rules or \$violations" }
    val budget = QueryBudget(queryDeadlineMillis, nanoTime = queryClock)
    val graphBlueprints = workspace.schema.blueprints
    return evaluateOnQueryPool(
        workspace.rows, graphBlueprints, workspace.schema.hierarchies, query, slots, budget, QueryConformance.NONE,
        workspace.keysOf(query),
    ) { result ->
        val members = result.rows.map { matched ->
            budget.checkpoint()
            val row = workspace.rowsByKey.getValue(matched.key)
            ScopeMember(row.id, row.blueprint, row.identifier, row.title, matched.team)
        }
        val inScope = members.mapTo(HashSet()) { it.blueprint to it.identifier }
        ScopeEvaluation(members, reads?.let { countUndetermined(workspace, it, inScope, budget) } ?: 0)
    }
}

private suspend fun countUndetermined(
    workspace: ScopeWorkspace,
    reads: SubjectReads,
    inScope: Set<Pair<String, String>>,
    budget: QueryBudget,
): Int {
    val labels = reads.labels.mapTo(HashSet()) { it.lowercase() }
    val readableByBlueprint = workspace.schema.blueprints.mapValues { (_, blueprint) ->
        reads.keys.filterTo(HashSet()) { it in blueprint.definition.schema.properties }
    }
    var undetermined = 0
    for (row in workspace.rows) {
        if (row.blueprint.lowercase() !in labels || (row.blueprint to row.identifier) in inScope) continue
        budget.checkpoint()
        val readable = readableByBlueprint[row.blueprint].orEmpty()
        if (readable.isEmpty()) continue
        val properties = row.peekNamed(readable)
        if (readable.any { isNull(properties[it]) }) undetermined++
    }
    return undetermined
}

/** [evaluateScopeText]'s outcome: the evaluated scope, or the diagnostics that refused the query. */
internal sealed interface ScopeAttempt {
    class Evaluated(val evaluation: ScopeEvaluation) : ScopeAttempt

    class Refused(val diagnostics: List<QueryDiagnostic>) : ScopeAttempt
}

/**
 * The scope PREVIEW's whole read: parse and validate [text] against the current blueprints OUTSIDE any
 * transaction and before any permit (a refused query costs none — `withParsedQuery`'s rule), then
 * [withScopeWorkspace] and [evaluateScope]. A query that fails validation, misses its evaluation budget
 * (`DEADLINE_EXCEEDED`, `BINDING_LIMIT`) or is a workspace too large for the read budget on its own is
 * [ScopeAttempt.Refused] with ONE diagnostic each; contention (no free permit, or other reads holding the
 * ledger) is the `429` of every query-shaped read, and cancellation propagates unchanged.
 */
internal suspend fun EntityService.evaluateScopeText(text: String, wait: ReadWait = ReadWait.NONE): ScopeAttempt {
    val schema = suspendTransaction(database) { loadQuerySchema() }
    val (query, slots) = try {
        requireValidEntityQuery(text, schema, QueryUse.SCOPE)
    } catch (invalid: EntityQueryInvalidException) {
        return ScopeAttempt.Refused(invalid.diagnostics)
    }
    return try {
        ScopeAttempt.Evaluated(withScopeWorkspace(wait = wait) { evaluateScope(it, query, slots, query.subjectReads()) })
    } catch (cause: QueryBudgetExceeded) {
        ScopeAttempt.Refused(listOf(budgetDiagnostic(cause.code)))
    } catch (cause: ReadBudgetExceeded) {
        if (cause.ownRequest) ScopeAttempt.Refused(listOf(workspaceTooLargeDiagnostic())) else throwReadBudgetHttp(cause, "entity")
    }
}
