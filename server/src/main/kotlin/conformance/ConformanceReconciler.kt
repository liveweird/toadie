package ch.nokillswit.conformance

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.ScopeMember
import ch.nokillswit.entities.ScopeWorkspace
import ch.nokillswit.entities.evaluateScope
import ch.nokillswit.entities.requireValidEntityQuery
import ch.nokillswit.entities.withScopeWorkspace
import ch.nokillswit.entityquery.EntityQueryInvalidException
import ch.nokillswit.entityquery.QueryBudgetExceeded
import ch.nokillswit.entityquery.QueryUse
import ch.nokillswit.entityquery.parseEntityQuery
import ch.nokillswit.entityquery.subjectReads
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.db.insertRowsIgnoringConflicts
import ch.nokillswit.infra.db.lockingTransaction
import ch.nokillswit.plugins.safeForLog
import ch.nokillswit.infra.db.quantizedForInList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import org.slf4j.LoggerFactory
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** The scope-health codes the reconciler writes (`SCOPE_INVALID` is also the push's, see `ConformanceService.kt`). */
internal const val SCOPE_EMPTY = "SCOPE_EMPTY"
internal const val SCOPE_TOO_LARGE = "SCOPE_TOO_LARGE"
internal const val SCOPE_DROPPED = "SCOPE_DROPPED"
internal const val SCOPE_EVALUATION_FAILED = "SCOPE_EVALUATION_FAILED"

/** The first cycle waits this long after start, so boot's own work does not compete with a workspace read. */
internal const val DEFAULT_FIRST_CYCLE_DELAY_MILLIS = 10_000L

private const val DEFAULT_INTERVAL_MILLIS = 900_000L

/** The first retry waits this long; each further attempt doubles it up to [MAX_RETRY_BACKOFF_MILLIS]. */
internal const val DEFAULT_RETRY_BASE_MILLIS = 5_000L

/**
 * The least gap between the END of one cycle and the START of a cycle woken by an entity write
 * ([ConformanceReconciler.requestReconcileAll]).
 * A cycle reads the whole workspace (one entity-query permit, one ledger reservation) and the repository index, so a stream of single
 * edits must not turn the loop into back-to-back workspace reads: at most one wake cycle per this gap plus the cycle's own duration. Five
 * seconds is the retry base (a refused cycle waits as long), long enough to conflate a UI save burst or an import's tail yet far below
 * the 900 s interval a repository edit used to wait for.
 */
internal const val DEFAULT_WAKE_SPACING_MILLIS = 5_000L

/**
 * The ceiling of one cycle's wall-clock budget ([cycleBudgetFor]). The cycle holds its workspace snapshot, an entity-query permit and a
 * ledger reservation until its last rule is evaluated, and each rule may take the 2 s query deadline: 30 s is fifteen worst-case
 * evaluations per cycle (typical rules take milliseconds), after which the rest of the rules wait for the next cycle, reached first.
 */
internal const val CYCLE_BUDGET_CEILING_MILLIS = 30_000L

/** A cycle's wall-clock budget: half the interval (a cut cycle's continuation must fit before the next full one), at most the ceiling. */
internal fun cycleBudgetFor(intervalMillis: Long): Long = minOf(intervalMillis / 2, CYCLE_BUDGET_CEILING_MILLIS)

/** Ids per `IN (...)` list of a membership write: well under the bind-parameter limit whatever `maxScope` is. */
private const val ID_CHUNK = 1000

/** Column lengths of `conformance_records.mode` / `check_id` (V55), for the reopen statement's typed parameters. */
private const val MODE_COLUMN_LENGTH = 10
private const val CHECK_ID_COLUMN_LENGTH = 64

/**
 * The reopen statement (`?`: the joiners as jsonb `[{e: entity id, t: team JSON text}]`, the rule id, the time, then the rule's own mode,
 * check id, freshness days and cadence days). `DISTINCT ON … ORDER BY r.id DESC` picks the newest evidence-free closed record per entity.
 * Constant text, whatever the number of joiners.
 */
internal const val REOPEN_RECORDS_SQL = """
    WITH j AS (
        SELECT CAST(t.e ->> 'e' AS integer) AS entity_id, t.e ->> 't' AS team
          FROM jsonb_array_elements(CAST(? AS jsonb)) AS t(e)
    ), cand AS (
        SELECT DISTINCT ON (r.entity_id) r.id, r.entity_id, j.team
          FROM conformance_records r
          JOIN j ON j.entity_id = r.entity_id
         WHERE r.rule_id = ? AND r.left_at IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM conformance_results x WHERE x.record_id = r.id)
         ORDER BY r.entity_id, r.id DESC
    )
    UPDATE conformance_records r
       SET left_at = NULL, entered_at = ?, team = cand.team, mode = ?, check_id = ?, freshness_days = ?, cadence_days = ?,
           overridden = FALSE, recheck_requested_at = NULL
      FROM cand
     WHERE r.id = cand.id
    RETURNING r.entity_id
"""

/**
 * The team refresh of the stayers (`?`: the changed members as jsonb `[{e: entity id, t: team JSON text}]`, then the rule id): ONE
 * constant-text statement whatever the number of members, the shape of [REOPEN_RECORDS_SQL]. The team is stored verbatim (the JSON text
 * the evaluation produced), so it is compared as text and never case-folded — the PostgreSQL `lower()` rule of `FOLD_IDENTITIES_SQL`
 * concerns identity keys only. `IS DISTINCT FROM` leaves an unchanged record untouched.
 */
internal const val REFRESH_TEAMS_SQL = """
    UPDATE conformance_records r
       SET team = j.team
      FROM (SELECT CAST(t.e ->> 'e' AS integer) AS entity_id, t.e ->> 't' AS team
              FROM jsonb_array_elements(CAST(? AS jsonb)) AS t(e)) j
     WHERE r.rule_id = ? AND r.left_at IS NULL AND r.entity_id = j.entity_id AND r.team IS DISTINCT FROM j.team
    RETURNING r.entity_id
"""

// Operational only (never audited): rule keys and counts, never a query text or an entity identifier.
private val log = LoggerFactory.getLogger("ch.nokillswit.conformance.ConformanceReconciler")

private val teamSerializer = ListSerializer(String.serializer())

private fun teamJson(team: List<String>): String = Json.encodeToString(teamSerializer, team)

/** One ACTIVE rule's head as a cycle read it — never the `document`, which can be megabytes. */
/**
 * A rule as a cycle read it. [revision] and [updatedAt] together say "unchanged since": since the 2.45.0 revision reset a push may
 * re-use a revision number, so the revision alone no longer proves the stored rule is the one that was evaluated.
 */
private class RuleHead(val id: UInt, val key: String, val revision: Long, val updatedAt: Long, val scopeQuery: String)

/** The rule's own enforcement as the reconciler's write read it under the lock: what a joiner's record opens with. */
private class RuleEnforcement(val mode: String, val checkId: String?, val freshnessDays: Int?, val cadenceDays: Int?)

/** A rule stuck on `SCOPE_EVALUATION_FAILED`: the revision it failed at, how often in a row, and when it may be evaluated again. */
private class EvaluationBackoff(val revision: Long, val failures: Int, val retryAt: Long)

/** What evaluating one rule's scope produced; only [Members] may change a rule's membership. */
private sealed interface ScopeOutcome {
    class Members(val members: List<ScopeMember>, val undetermined: Int) : ScopeOutcome

    /** The query no longer parses or validates against the current blueprints. */
    data object Invalid : ScopeOutcome

    /** The evaluation budget or the read ledger refused it. */
    data object Failed : ScopeOutcome
}

/** How a [ConformanceReconciler.runCycle] ended: [COMPLETED], or it must be retried ([SKIPPED]: contention, [FAILED]: an error). */
enum class CycleResult { COMPLETED, SKIPPED, FAILED }

/** The cap of the retry backoff (the base doubles per attempt up to it). */
internal const val MAX_RETRY_BACKOFF_MILLIS = 60_000L

/** Attempts a skipped or failed keyed cycle is retried before its keys are left to the next full cycle. */
internal const val MAX_RETRY_ATTEMPTS = 5

/**
 * The conformance reconciler (`.claude/docs/conformance.md` "Reconciliation", section 5.3): keeps one open record per entity in an
 * ACTIVE rule's scope. A cycle ([runCycle]) reads the workspace ONCE through [withScopeWorkspace] — one `entity-query` permit and one
 * ledger reservation for however many rules — evaluates every ACTIVE rule's query over that snapshot OUTSIDE any transaction, and
 * writes each rule's membership in its own short [lockingTransaction] on `conformance_rules`, which re-reads the rule and SKIPS when
 * its revision or status changed since the cycle read it (a newer push owns the rule).
 *
 * A failed or invalid evaluation never empties a scope: it changes the rule's health and nothing else. A scope beyond [maxScope] is
 * `SCOPE_TOO_LARGE` with its membership untouched. No free permit, or other reads holding the ledger while the workspace loads,
 * skips the cycle without touching any state; a workspace too large for the ledger on its own fails every rule's evaluation.
 *
 * The loop ([start]) turns ([turn]) whenever a push wakes it ([requestReconcile], a pending-key set behind a conflated wake-up channel)
 * or a deadline passes. A turn runs the FULL cycle (every rule) when the full-cycle deadline `nextFullAt` has passed — however it was
 * woken, so key-only turns arriving faster than [intervalMillis] cannot starve it; the deadline only advances after a full cycle
 * COMPLETED — and otherwise a keyed cycle over the named rules. A skipped or failed keyed cycle puts its keys back and retries them
 * after a bounded backoff ([retryBaseMillis] doubling per attempt, capped at [MAX_RETRY_BACKOFF_MILLIS], at most [MAX_RETRY_ATTEMPTS]
 * attempts, then the next full cycle covers them); a skipped or failed full cycle is retried the same way. A committed ENTITY or
 * BLUEPRINT write wakes the loop too ([requestReconcileAll], conflated into one flag): the next turn runs a full cycle, but never
 * sooner than [wakeSpacingMillis] after the previous cycle ended, so a stream of single edits is at most one cycle per gap.
 * One [Mutex] serializes
 * cycles. A turn that ends in a JVM `Error` is a FAILED cycle like any other (retried after the backoff) — the loop never dies of one
 * ([guardedCycle]). State is instance-local, like the other background work (`BACKLOG.md`'s scaling item).
 *
 * A cycle has a wall-clock budget ([cycleBudgetMillis]): once it is spent the rules not yet reached are CARRIED OVER — the next cycle
 * evaluates them first, and the loop schedules that continuation as a keyed cycle after [retryBaseMillis] — so a slow rule cannot starve
 * the rest and one cycle's workspace snapshot is held for a bounded time (at least one rule is always evaluated, so a cycle progresses).
 * A rule that failed (`SCOPE_EVALUATION_FAILED`) is not evaluated again until its backoff has passed (doubling from [retryBaseMillis] up to
 * the interval), unless a push changes it; its stored health stays as it was.
 */
class ConformanceReconciler(
    private val database: R2dbcDatabase,
    private val entities: EntityService,
    private val maxScope: Int,
    private val clock: () -> Long = System::currentTimeMillis,
    private val intervalMillis: Long = DEFAULT_INTERVAL_MILLIS,
    private val firstCycleDelayMillis: Long = DEFAULT_FIRST_CYCLE_DELAY_MILLIS,
    private val retryBaseMillis: Long = DEFAULT_RETRY_BASE_MILLIS,
    /** The entity property that holds an entity's repository address (`conformance.repositoryProperty`), see [refreshRepositoryIndex]. */
    private val repositoryProperty: String = DEFAULT_REPOSITORY_PROPERTY,
    /** The least gap between the end of a cycle and a cycle woken by an entity write ([DEFAULT_WAKE_SPACING_MILLIS]). */
    private val wakeSpacingMillis: Long = DEFAULT_WAKE_SPACING_MILLIS,
    /** The wall-clock budget of one cycle's rule evaluations; derived from the interval, see [cycleBudgetFor]. */
    private val cycleBudgetMillis: Long = cycleBudgetFor(intervalMillis),
) {
    private val cycleLock = Mutex()
    private val pending: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Set by [requestReconcileAll] (any thread), cleared by the turn that takes it BEFORE its cycle: a write meanwhile re-arms it. */
    private val entityWrites = AtomicBoolean(false)

    /**
     * Rules a budget-cut cycle did not reach and no later cycle has, in the order they were first carried: evaluated first next time, in
     * that order (a round robin: a never-stamped rule, which the database order always puts first, cannot hog the front), see
     * [reconcileWithinBudget]. Insertion-ordered, so every access goes through the synchronized wrapper.
     */
    private val carriedOver: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())

    /** Rule key -> its failure backoff; touched by the cycle (under [cycleLock]) and by [requestReconcile] (a push resets it). */
    private val backoff = ConcurrentHashMap<String, EvaluationBackoff>()

    // The loop's own state: touched only by the loop coroutine (and a test calling [turn] by hand), never concurrently.
    private var nextFullAt = 0L
    private val retrying = HashSet<String>()
    private var retryAt: Long? = null
    private var attempts = 0
    private var lastCycleEndAt: Long? = null

    /** Full cycles that completed since start — the lifecycle test's "the first cycle is over" seam. */
    @Volatile
    var fullCycleCount: Int = 0
        private set

    /**
     * True from a FAILED or SKIPPED full cycle until a full cycle completes: the full retry's backoff (or the give-up to the next
     * interval) governs, so an entity-write wake must not run a full cycle early (that would defeat the backoff and its attempt cap).
     */
    private var fullRetryBlocked = false

    /** The running loop (null before [start]) — the lifecycle test's "still active / completed" seam. */
    @Volatile
    var loop: Job? = null
        private set

    /** Asks the loop for a cycle over [key]'s rule soon; coalesces with every other pending request. Never blocks. */
    fun requestReconcile(key: String) {
        // A push is a reason to look at the rule again whatever its failure backoff says (an applied push; a stale one is never requested).
        backoff.remove(key)
        pending += key
        wake.trySend(Unit)
    }

    /**
     * Asks the loop for a FULL cycle soon, because an entity or blueprint write committed and may have changed a scope, a team or a
     * repository address. Called AFTER the write's transaction, by the service that wrote (never inside it, never awaited). Conflated:
     * a thousand writes set one flag and leave at most one wake token. Allocation-free.
     */
    fun requestReconcileAll() {
        entityWrites.set(true)
        wake.trySend(Unit)
    }

    /** A test seam: runs at the start of every cycle [turn] makes, inside its failure boundary (a test makes it throw an `Error`). */
    @Volatile
    internal var cycleFault: (() -> Unit)? = null

    /**
     * A test seam like [cycleFault], but inside the workspace block (the permit and the ledger reservation are held, the cycle mutex
     * is taken): a test makes it throw an `Error` and proves the next turn gets the mutex and the permit again.
     */
    @Volatile
    internal var workspaceFault: (() -> Unit)? = null

    /** A test seam: runs before each rule a cycle attempts, with its key (a test advances the clock here to spend the cycle budget). */
    @Volatile
    internal var beforeRule: ((String) -> Unit)? = null

    /** The keys requested and not yet taken by a turn — a test seam (the route test asserts what a push requested). */
    internal fun takePending(): Set<String> = drainPending()

    /** Starts the loop in [scope] (cancelled with it): a first full cycle, then one turn per wake-up or deadline. */
    fun start(scope: CoroutineScope): Job {
        val job = scope.launch {
            delay(firstCycleDelayMillis)
            while (true) {
                turn()
                withTimeoutOrNull(waitMillis()) { wake.receive() }
            }
        }
        loop = job
        return job
    }

    /** How long the loop may sleep before a turn is due: until the next full cycle or the next retry, whichever is first. */
    internal fun waitMillis(): Long {
        val wakeAt = if (entityWrites.get() && !fullRetryBlocked) (lastCycleEndAt ?: 0L) + wakeSpacingMillis else Long.MAX_VALUE
        val due = minOf(nextFullAt, retryAt ?: Long.MAX_VALUE, wakeAt)
        return (due - clock()).coerceAtLeast(0)
    }

    /**
     * True when an entity write is waiting, no failed full cycle is backing off ([fullRetryBlocked]) and the previous cycle ended at
     * least [wakeSpacingMillis] ago.
     */
    private fun wakeDue(now: Long): Boolean =
        entityWrites.get() && !fullRetryBlocked && lastCycleEndAt.let { it == null || now - it >= wakeSpacingMillis }

    /**
     * One turn of the loop, driven by the injected clock: the full cycle when its deadline has passed, else a keyed cycle over what
     * pushes requested plus the retried keys that are due; nothing when neither applies. Called by [start] and, in tests, by hand.
     */
    internal suspend fun turn() {
        val now = clock()
        val fresh = drainPending()
        val wakeDue = wakeDue(now)
        val full = now >= nextFullAt || wakeDue
        val retryDue = retryAt?.let { now >= it } == true
        val keys = if (retryDue) fresh + retrying else fresh
        if (!full && keys.isEmpty()) return
        // Taken BEFORE the cycle (by ANY full cycle: it reads every rule): a write committing meanwhile may not be in the workspace the
        // cycle reads, and re-arms the flag.
        if (full) entityWrites.set(false)
        val result = guardedCycle(if (full) null else keys)
        lastCycleEndAt = clock()
        if (result == CycleResult.COMPLETED) {
            if (full) {
                fullRetryBlocked = false
                nextFullAt = clock() + intervalMillis
                fullCycleCount++
                retrying.clear()
                retryAt = null
                attempts = 0
            } else if (retryDue) {
                retrying.clear()
                retryAt = null
                attempts = 0
            }
        } else {
            retryLater(full, keys, now)
        }
        // Only a COMPLETED cycle continues: a failed or skipped one is governed by the backoff retryLater just set.
        if (result == CycleResult.COMPLETED) continueCarriedOver()
    }

    /**
     * A budget-cut cycle left rules unreached: a keyed cycle over them follows after the retry base (the workspace is re-read). It never
     * lowers a retry already scheduled (the carried keys ride it), and an empty carry-over schedules nothing.
     */
    private fun continueCarriedOver() {
        if (carriedOver.isEmpty()) return
        retrying += carriedOver.toList()
        if (retryAt == null) retryAt = clock() + retryBaseMillis
    }

    private fun retryLater(full: Boolean, keys: Set<String>, now: Long) {
        attempts++
        if (attempts > MAX_RETRY_ATTEMPTS) {
            // The next full cycle covers every rule: stop retrying these keys.
            log.debug("conformance reconcile retries exhausted; leaving the keys to the next full cycle")
            attempts = 0
            retrying.clear()
            retryAt = null
            if (full) {
                nextFullAt = now + intervalMillis
                fullRetryBlocked = true
            }
            return
        }
        val backoff = minOf(retryBaseMillis shl (attempts - 1).coerceAtMost(20), MAX_RETRY_BACKOFF_MILLIS)
        if (full) {
            nextFullAt = now + backoff
            fullRetryBlocked = true
        } else {
            retrying += keys
            retryAt = now + backoff
        }
    }

    private fun drainPending(): Set<String> {
        val keys = HashSet<String>()
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            keys += iterator.next()
            iterator.remove()
        }
        return keys
    }

    /**
     * One cycle that ends [CycleResult.FAILED] (and so retried after the backoff) however it fails. A JVM `Error` (an `OutOfMemoryError`
     * while the workspace loads, a `StackOverflowError`) is NOT an [Exception], so [catchingFailures] lets it through and it would end the
     * loop coroutine for the life of the process: it is caught here too, logged by CLASS NAME only (an `Error`'s message can carry sizes
     * and, never wanted in a log, content), and the loop carries on with its next wake-up. Cancellation is always rethrown.
     */
    // The one Throwable boundary of the loop (see the KDoc above): cancellation is rethrown first, everything else is logged and retried.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun guardedCycle(only: Set<String>?): CycleResult =
        try {
            catchingFailures(
                { cycleFault?.invoke(); runCycle(only) },
                { log.warn("conformance reconcile cycle failed: {}", it.safeForLog()); CycleResult.FAILED },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.error("conformance reconcile cycle ended by a fatal error ({}); the loop continues", e.javaClass.name)
            CycleResult.FAILED
        }

    /**
     * One reconciliation cycle over the ACTIVE rules (only those whose key is in [only] when given), the least recently reconciled first.
     * Cycles never overlap. Every cycle that has an ACTIVE rule and is admitted (it got its permit and its ledger room) refreshes the
     * repository index (V54) after the rules are reconciled, so a skipped cycle does no whole-workspace projection on its retry.
     * [CycleResult.SKIPPED] = contention (no permit, or ledger contention at load), nothing changed; [CycleResult.FAILED] = at least one
     * rule could not be written, or the index could not be refreshed.
     */
    suspend fun runCycle(only: Set<String>? = null): CycleResult {
        if (only != null && only.isEmpty()) return CycleResult.COMPLETED
        return cycleLock.withLock {
            val heads = readActiveHeads(only)
            forgetVanished(only, heads)
            if (heads.isEmpty()) return@withLock CycleResult.COMPLETED
            // Rules in a failure backoff are not evaluated (their stored health stays); the carried-over ones go first (stable sort).
            val now = clock()
            val (skipped, ready) = heads.partition { backedOff(it, now) }
            // The backoff governs a skipped rule now: leaving it carried would schedule a keyed cycle for it every retry base.
            skipped.forEach { carriedOver -= it.key }
            val carriedOrder = carriedOver.toList().withIndex().associate { it.value to it.index }
            val due = ready.sortedBy { carriedOrder[it.key] ?: Int.MAX_VALUE }
            try {
                // `background`: this refusal is retried by the loop and is not user traffic (the telemetry pressure figures leave it out).
                // With every rule backed off no workspace is read, but the repository index below still refreshes.
                val ok = due.isEmpty() || entities.withScopeWorkspace(background = true) { workspace ->
                    workspaceFault?.invoke()
                    reconcileWithinBudget(workspace, due)
                }
                // Admitted and reconciled; the permit and the ledger room are released. The refresh runs in its own short transactions:
                // a failure ends the cycle FAILED (retried) after the rules were reconciled.
                val indexed = refreshIndex()
                if (ok && indexed) CycleResult.COMPLETED else CycleResult.FAILED
            } catch (_: TooManyRequestsException) {
                log.debug("conformance reconcile skipped: no free entity-query permit")
                CycleResult.SKIPPED
            } catch (cause: ReadBudgetExceeded) {
                // Only the workspace load can reach here (a mid-cycle refusal is each rule's own, handled in evaluate).
                if (cause.ownRequest) {
                    if (due.map { failRule(it) }.all { it }) CycleResult.COMPLETED else CycleResult.FAILED
                } else {
                    log.debug("conformance reconcile skipped: read ledger contention")
                    CycleResult.SKIPPED
                }
            }
        }
    }

    /**
     * Reconciles [due] in order, stopping once [cycleBudgetMillis] of wall-clock time has passed since the first rule started (the rule
     * in hand always finishes; the first rule always runs, so a cycle makes progress whatever the budget), or once a user's read waits
     * for ledger room (2.48.0, [ch.nokillswit.infra.concurrency.ReadLedger.hasWaiters]). The rules not reached are [carriedOver]: the
     * next cycle evaluates them first. False when a rule could not be written.
     */
    private suspend fun reconcileWithinBudget(workspace: ScopeWorkspace, due: List<RuleHead>): Boolean {
        val startedAt = clock()
        var ok = true
        // A text that no longer parses names nothing here; its own evaluation reports it.
        workspace.keep(due.mapNotNull { head -> runCatching { parseEntityQuery(head.scopeQuery) }.getOrNull() })
        for ((index, head) in due.withIndex()) {
            if (index > 0 && clock() - startedAt >= cycleBudgetMillis) {
                due.drop(index).forEach { carriedOver += it.key }
                log.debug("conformance reconcile cycle budget spent; {} rules carried over", due.size - index)
                break
            }
            // A user's read is queued for room this cycle's workspace holds, or for the permit it holds (2.48.0): stop here, release
            // both, carry the rest over.
            if (index > 0 && (entities.readLedger.hasWaiters || entities.queryWaiters.get() > 0)) {
                due.drop(index).forEach { carriedOver += it.key }
                log.debug("conformance reconcile yields to a waiting read; {} rules carried over", due.size - index)
                break
            }
            beforeRule?.invoke(head.key)
            ok = reconcileRule(workspace, head) && ok
            carriedOver -= head.key
        }
        return ok
    }

    /** Drops the carry-over and backoff entries of rules the cycle's read no longer finds ACTIVE (withdrawn, deleted). */
    private fun forgetVanished(only: Set<String>?, heads: List<RuleHead>) {
        val live = heads.mapTo(HashSet()) { it.key }
        if (only == null) {
            carriedOver.retainAll(live)
            backoff.keys.retainAll(live)
        } else {
            (only - live).forEach { carriedOver -= it; backoff -= it }
        }
    }

    private fun backedOff(head: RuleHead, now: Long): Boolean {
        val state = backoff[head.key] ?: return false
        return state.revision == head.revision && now < state.retryAt
    }

    /**
     * Records the evaluation's outcome for the backoff: a failure doubles the wait before the next evaluation ([retryBaseMillis], up to
     * [intervalMillis]); any other outcome (members, or an invalid query, which is cheap and deterministic) clears it.
     */
    private fun noteOutcome(head: RuleHead, outcome: ScopeOutcome) {
        if (outcome != ScopeOutcome.Failed) {
            backoff -= head.key
            return
        }
        val previous = backoff[head.key]?.takeIf { it.revision == head.revision }
        val failures = (previous?.failures ?: 0) + 1
        val wait = minOf(intervalMillis, retryBaseMillis shl (failures - 1).coerceAtMost(20))
        backoff[head.key] = EvaluationBackoff(head.revision, failures, clock() + wait)
    }

    /** False when the repository index could not be refreshed (logged; the rules are still reconciled). */
    private suspend fun refreshIndex(): Boolean =
        catchingFailures(
            { refreshRepositoryIndex(database, entities, repositoryProperty); true },
            { log.warn("conformance repository index was not refreshed: {}", it.safeForLog()); false },
        )

    private suspend fun readActiveHeads(only: Set<String>?): List<RuleHead> = suspendTransaction(database) {
        val rules = ConformanceService.Rules
        rules.select(rules.id, rules.key, rules.revision, rules.updatedAt, rules.scopeQuery)
            .where {
                val active = (rules.status eq ACTIVE_STATUS) and (rules.deleted eq false)
                if (only == null) active else active and (rules.key inList only.quantizedForInList())
            }
            .orderBy(rules.lastReconciledAt to SortOrder.ASC_NULLS_FIRST, rules.key to SortOrder.ASC)
            .map { RuleHead(it[rules.id].value, it[rules.key], it[rules.revision], it[rules.updatedAt], it[rules.scopeQuery]) }
            .toList()
    }

    /** False when the rule could not be written (a skipped write — a newer push owns the rule — is not a failure). */
    private suspend fun reconcileRule(workspace: ScopeWorkspace, head: RuleHead): Boolean =
        catchingFailures(
            { write(head, evaluate(workspace, head).also { noteOutcome(head, it) }); true },
            { log.warn("conformance rule {} was not reconciled: {}", head.key, it.safeForLog()); false },
        )

    private suspend fun evaluate(workspace: ScopeWorkspace, head: RuleHead): ScopeOutcome {
        val (query, slots) = try {
            requireValidEntityQuery(head.scopeQuery, workspace.schema, QueryUse.SCOPE)
        } catch (_: EntityQueryInvalidException) {
            return ScopeOutcome.Invalid
        }
        return try {
            val evaluation = entities.evaluateScope(workspace, query, slots, query.subjectReads())
            ScopeOutcome.Members(evaluation.members, evaluation.undetermined)
        } catch (_: QueryBudgetExceeded) {
            ScopeOutcome.Failed
        } catch (_: ReadBudgetExceeded) {
            ScopeOutcome.Failed
        }
    }

    private suspend fun failRule(head: RuleHead): Boolean =
        catchingFailures(
            { noteOutcome(head, ScopeOutcome.Failed); carriedOver -= head.key; write(head, ScopeOutcome.Failed); true },
            { log.warn("conformance rule {} was not marked failed: {}", head.key, it.safeForLog()); false },
        )

    /** One rule's write: skipped (false) when a newer push changed the rule since [head] was read. */
    private suspend fun write(head: RuleHead, outcome: ScopeOutcome): Boolean = lockingTransaction(database, LOCK_CONFORMANCE_RULES) {
        val rules = ConformanceService.Rules
        val current = rules.select(
            rules.revision, rules.updatedAt, rules.status, rules.mode, rules.checkId, rules.freshnessDays, rules.cadenceDays,
        ).where { rules.id eq head.id }.singleOrNull()
        if (
            current == null || current[rules.revision] != head.revision || current[rules.updatedAt] != head.updatedAt ||
            current[rules.status] != ACTIVE_STATUS
        ) {
            return@lockingTransaction false
        }
        when (outcome) {
            ScopeOutcome.Invalid -> setHealth(head.id, SCOPE_INVALID)
            ScopeOutcome.Failed -> setHealth(head.id, SCOPE_EVALUATION_FAILED)
            is ScopeOutcome.Members ->
                if (outcome.members.size > maxScope) {
                    setHealth(head.id, SCOPE_TOO_LARGE)
                } else {
                    // The rule's OWN enforcement: a joiner opens with it, and the sync below swaps in an override's where one names it.
                    val own = RuleEnforcement(
                        mode = current[rules.mode],
                        checkId = current[rules.checkId],
                        freshnessDays = current[rules.freshnessDays],
                        cadenceDays = current[rules.cadenceDays],
                    )
                    applyMembership(head.id, outcome, own, clock())
                }
        }
        // EVERY outcome syncs, not only a membership write: a scope that is invalid, too large or failed keeps its open records, and an
        // entity renamed onto (or off) an override's identity meanwhile takes it at this reconciliation all the same.
        if (hasOverrides(head.id)) syncRecordEnforcement(head.id)
        true
    }

    /** True when the rule has at least one override row: only then can a record's enforcement differ from the rule's own. */
    private suspend fun hasOverrides(ruleId: UInt): Boolean {
        val overrides = ConformanceService.Overrides
        return overrides.select(overrides.ruleId).where { overrides.ruleId eq ruleId }.limit(1).toList().isNotEmpty()
    }

    private suspend fun setHealth(ruleId: UInt, health: String) {
        val rules = ConformanceService.Rules
        rules.update({ rules.id eq ruleId }) { it[scopeHealth] = health }
    }

    /**
     * Closes the records of entities that left, opens one for each that entered, refreshes the stored team list of those that stayed,
     * and stamps the rule: the reconciliation time, the undetermined count and the health (`SCOPE_EMPTY` when nothing is in scope, else
     * `SCOPE_DROPPED` when the scope more than halved, else none).
     *
     * A joiner whose `(rule, entity)` pair has a CLOSED record that holds no `conformance_results` row REOPENS the newest such record
     * ([reopenEvidenceFreeRecords]) instead of getting a new one: a rule flipping ACTIVE/WITHDRAWN, or an entity flipping a scope property,
     * would otherwise mint one empty row per flip for ever (records are never deleted). A record WITH a result stays closed history, and
     * the joiner gets a NEW record, as before. A reopened record is exactly what a new one would be: opened now, with the entity's
     * current team, the rule's own enforcement ([own]), not overridden, no pending re-check. The caller's [syncRecordEnforcement]
     * (every outcome, when the rule has overrides) then gives every open record the enforcement in force, so an entity that entered
     * the scope takes its override.
     */
    private suspend fun applyMembership(ruleId: UInt, outcome: ScopeOutcome.Members, own: RuleEnforcement, now: Long) {
        val records = ConformanceService.Records
        val rules = ConformanceService.Rules
        val open = records.select(records.entityId, records.team)
            .where { (records.ruleId eq ruleId) and records.leftAt.isNull() }
            .map { it[records.entityId].value to it[records.team] }
            .toList()
            .toMap()
        val memberIds = outcome.members.mapTo(HashSet()) { it.id }

        open.keys.filter { it !in memberIds }.chunked(ID_CHUNK).forEach { ids ->
            val padded = ids.quantizedForInList(ID_CHUNK)
            records.update({ (records.ruleId eq ruleId) and records.leftAt.isNull() and (records.entityId inList padded) }) {
                it[leftAt] = now
            }
        }
        val joiners = outcome.members.filter { it.id !in open }
        val reopened = reopenEvidenceFreeRecords(ruleId, joiners, own, now)
        records.insertRowsIgnoringConflicts(joiners.filter { it.id !in reopened }) { joiner ->
            this[records.ruleId] = ruleId
            this[records.entityId] = joiner.id
            this[records.enteredAt] = now
            this[records.team] = teamJson(joiner.team)
            this[records.mode] = own.mode
            this[records.checkId] = own.checkId
            this[records.freshnessDays] = own.freshnessDays
            this[records.cadenceDays] = own.cadenceDays
        }
        refreshStayerTeams(
            ruleId,
            outcome.members.filter { member -> open[member.id]?.let { it != teamJson(member.team) } == true },
        )

        val health = when {
            outcome.members.isEmpty() -> SCOPE_EMPTY
            outcome.members.size * 2 < open.size -> SCOPE_DROPPED
            else -> null
        }
        rules.update({ rules.id eq ruleId }) {
            it[scopeHealth] = health
            it[lastReconciledAt] = now
            it[undeterminedCount] = outcome.undetermined
        }
    }

    /**
     * Rewrites the stored team of the [stayers] whose team changed (a `_team` rename or a reassignment touches many), answering how many
     * records it updated. ONE constant-text statement ([REFRESH_TEAMS_SQL]) whatever the number of stayers, inside the rule's locked write,
     * instead of one `UPDATE` per member under the table lock.
     */
    internal suspend fun refreshStayerTeams(ruleId: UInt, stayers: List<ScopeMember>): Int {
        if (stayers.isEmpty()) return 0
        val json = JsonArray(
            stayers.map { member -> buildJsonObject { put("e", member.id.toInt()); put("t", teamJson(member.team)) } },
        ).toString()
        val args: List<Pair<IColumnType<*>, Any?>> = listOf(TextColumnType() to json, IntegerColumnType() to ruleId.toInt())
        return TransactionManager.current().exec(REFRESH_TEAMS_SQL.trimIndent(), args, StatementType.SELECT) { row ->
            checkNotNull(row.get(0, Int::class.javaObjectType))
        }?.toList().orEmpty().size
    }

    /**
     * Reopens, for each of [joiners], the NEWEST closed record of `(ruleId, joiner)` that holds no `conformance_results` row, and answers
     * the entity ids it reopened. ONE constant-text statement whatever the number of joiners (they travel as one jsonb array
     * parameter, like [FOLD_IDENTITIES_SQL]): r2dbc-postgresql caches every distinct statement text for the life of the connection. It
     * runs inside the rule's locked write, so no other writer opens a record meanwhile and `uq_conformance_records_open` cannot be hit:
     * a joiner has no open record, by construction. Every per-record column is reset to what a fresh insert gets.
     */
    private suspend fun reopenEvidenceFreeRecords(ruleId: UInt, joiners: List<ScopeMember>, own: RuleEnforcement, now: Long): Set<UInt> {
        if (joiners.isEmpty()) return emptySet()
        val json = JsonArray(
            joiners.map { joiner -> buildJsonObject { put("e", joiner.id.toInt()); put("t", teamJson(joiner.team)) } },
        ).toString()
        val args: List<Pair<IColumnType<*>, Any?>> = listOf(
            TextColumnType() to json,
            IntegerColumnType() to ruleId.toInt(),
            LongColumnType() to now,
            VarCharColumnType(MODE_COLUMN_LENGTH) to own.mode,
            VarCharColumnType(CHECK_ID_COLUMN_LENGTH) to own.checkId,
            IntegerColumnType() to own.freshnessDays,
            IntegerColumnType() to own.cadenceDays,
        )
        return TransactionManager.current().exec(REOPEN_RECORDS_SQL.trimIndent(), args, StatementType.SELECT) { row ->
            checkNotNull(row.get(0, Int::class.javaObjectType)).toUInt()
        }?.toList().orEmpty().filterNotNull().toSet()
    }
}
