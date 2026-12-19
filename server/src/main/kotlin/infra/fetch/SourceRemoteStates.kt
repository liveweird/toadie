package ch.nokillswit.infra.fetch

import ch.nokillswit.infra.concurrency.BoundedTtlStore
import ch.nokillswit.infra.concurrency.BoundedTtlStore.Admission
import ch.nokillswit.infra.concurrency.WhenFull
import io.ktor.util.AttributeKey
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/** What a source address's repository file is, remotely (2.64.0). Derived by [SourceRemoteStates]; the OpenAPI enum of the same name. */
@Serializable
enum class SourceRemoteStatus { OK, PINNED, NOT_A_FILE, UNSUPPORTED_HOST, NOT_FOUND, FORBIDDEN, RATE_LIMITED, UNAVAILABLE, DISABLED }

/**
 * One answer. [revision] and [committedAt] are the last commit that touched the file — of THIS check when [status] is
 * [SourceRemoteStatus.OK], else of the last good one this process still remembers (shown with its age: [checkedAt] is when
 * those two were read). [retryAt] only for a rate limit. [calls] is how many outbound provider calls producing it made THIS time
 * (0 for a cache hit or an address that needs none) — the audit's "an actual outbound call only". [path] is the file's repository
 * path, known only with [SourceRemoteStatus.OK]; it stays inside the server.
 */
data class SourceRemoteState(
    val status: SourceRemoteStatus,
    val revision: String?,
    val committedAt: Long?,
    val checkedAt: Long,
    val retryAt: Long?,
    val calls: Int,
    val path: String? = null,
    /**
     * True when the call that gave this answer carried a configured token (2.66.0; the audit's `authenticated`; never in a response).
     */
    val authenticated: Boolean = false,
)

/**
 * The remote-state policy (2.64.0) over [GitHostClient] and one [BoundedTtlStore] (`.claude/docs/security.md` "Instance-local TTL
 * stores"): which address needs a call at all, how long an answer is believed, how often a user may force a fresh one.
 *
 * - **No call:** an address that is not a repository file (a repository or tree page, another host) and a file pinned to a commit
 *   id — answered from the text alone, never cached.
 * - **Switched off** ([checksEnabled] false, `SOURCE_CHECKS_ENABLED=false`, 2.67.0): the operator turned provider checks off, e.g. where
 *   outbound access is restricted. An address that WOULD have needed a call (an unpinned repository file) answers [SourceRemoteStatus.DISABLED]
 *   (no commit, never cached, `calls` 0 — so no audit and no per-user budget spent) and [lookupForFetch] reads no commit either, whatever
 *   tokens are set. The no-call answers above keep their own statuses: they are true and cost nothing.
 * - **Cache:** keyed by provider + project + ref-and-path (two spellings of one file share an entry), capacity [CAPACITY], oldest
 *   evicted. Freshness: an `OK` answer [OK_TTL_MILLIS] (30 minutes keeps about thirty files inside the unauthenticated hourly
 *   limit) — or, for an answer the configured token itself gave (2.66.0), [OK_TTL_AUTHENTICATED_MILLIS] (5 minutes: the token's
 *   allowance is far larger) — `NOT_FOUND`/`FORBIDDEN` an hour (one such file costs up to four calls; a `FORBIDDEN` given only because
 *   the token is rejected lasts the rejection window, [SourceTokens.REJECTED_WINDOW_MILLIS]; a negative answer read WITHOUT a token
 *   that is in use — its allowance or the caller's budget was spent — only 1 minute, since a private file looks missing without it),
 *   `UNAVAILABLE` 1 minute, `RATE_LIMITED`
 *   until the provider's reset (at most an hour). A good answer is RETAINED longer than it is fresh ([RETAIN_MILLIS]) so a failure can
 *   still show the last good commit with its age. An answer that needed no call (the provider is blocked) is never stored, so it
 *   cannot push a good one out.
 * - **Refresh:** `refresh` bypasses freshness at most once per [REFRESH_SPACING_MILLIS] per FILE, however its address is spelled; a
 *   refused refresh is simply answered from the cache (never an error).
 * - **Per-user budget** ([SourceCallBudgets]): the provider's allowance is ONE pool for the whole instance (60 an hour on GitHub
 *   without a token), and a fetch-time lookup always reads fresh, so each user's unauthenticated lookups stop at
 *   [FETCH_CALLS_PER_USER] calls per [FETCH_WINDOW_MILLIS]; token-bearing calls have their own 300 an hour; past either the fetch goes
 *   on without the credential that is spent (and without a commit when neither is left). A page check is charged for its
 *   token-bearing calls in a budget of its own ([GitHostClient.pageBudgets], the same 300), each as it leaves; past it an answer that is
 *   still fresh is shown, and anything else is `UNAVAILABLE` with the last good commit and when it was read — without a call, and never
 *   an answer read without the token. Its unauthenticated calls are not charged to a user: the cache, the refresh spacing and the
 *   provider's block bound the allowance, and a token-bearing download never waits for them.
 * - **One read per file at a time:** identical checks queue on a striped lock and share the answer the first one got, so five people
 *   opening the page spend one call per file, and a slow read can never overwrite a newer one. The whole wait is bounded by
 *   [CHECK_BUDGET_MILLIS]; past it the caller gets `UNAVAILABLE` (with the last good commit), which is not cached.
 *
 * Instance-local like every TTL store (BACKLOG "Remove instance-local state before allowing multiple app replicas").
 */
class SourceRemoteStates(
    private val client: GitHostClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val checksEnabled: Boolean = true,
) {
    private class Entry(val state: SourceRemoteState, val freshUntil: Long, val retainUntil: Long, val lastGood: SourceRemoteState?)

    private val cache = BoundedTtlStore<String, Entry>(CAPACITY, WhenFull.EVICT_OLDEST, clock) { it.retainUntil }

    // The value is the instant the next forced refresh of that file is allowed; a live entry means "too soon".
    private val forced = BoundedTtlStore<String, Long>(CAPACITY, WhenFull.EVICT_OLDEST, clock) { it }

    // Striped by cache key: two files sharing a stripe merely queue behind each other.
    private val reads = Array(READ_STRIPES) { Mutex() }

    /**
     * The state of [reference]; [refresh] asks the provider again, within the per-file spacing. Token-bearing calls are charged to
     * [userId] ([SourceCallBudgets]).
     */
    suspend fun check(reference: SourceReference, refresh: Boolean, userId: Long): SourceRemoteState {
        val file = when (reference) {
            is SourceReference.Other -> return local(SourceRemoteStatus.UNSUPPORTED_HOST)
            is SourceReference.NotAFile -> return local(SourceRemoteStatus.NOT_A_FILE)
            is SourceReference.RepositoryFile -> reference
        }
        if (file.pinnedCommit || !checksEnabled) {
            return local(if (file.pinnedCommit) SourceRemoteStatus.PINNED else SourceRemoteStatus.DISABLED)
        }
        val key = cacheKey(file)
        val now = clock()
        val cached = peek(key)
        val spent = client.tokenInUse(file.provider) && !pageTokenLeft(userId)
        if (cached != null && now < cached.freshUntil) {
            // A refresh is honoured at most once per spacing per file; a refused one is answered from the cache. A caller whose budget is
            // spent does not take the file's slot from the others.
            val mayForce = refresh && !spent && forced.admit(key, now + REFRESH_SPACING_MILLIS) == Admission.ADMITTED
            if (!mayForce) return cached.state.copy(calls = 0)
        }
        val calls = AtomicInteger()
        val tokenCalls = AtomicInteger()
        val charge = {
            tokenCalls.incrementAndGet()
            client.pageBudgets.spend(userId, token = true, calls = 1)
        }
        // A budget that runs out meanwhile ends the check; the plain read stays for a rejected or rate-limited token.
        val allowed = { token: Boolean -> pageTokenLeft(userId) || (!token && !client.tokenInUse(file.provider)) }
        val read = if (spent) null else withTimeoutOrNull(CHECK_BUDGET_MILLIS) { fetch(file, key, cached, calls, charge, allowed) }
        return read ?: failure(SourceRemoteStatus.UNAVAILABLE, goodOf(cached), clock(), null, calls.get(), UNAVAILABLE_TTL_MILLIS).state
            .copy(authenticated = tokenCalls.get() > 0)
    }

    private fun pageTokenLeft(userId: Long) = client.pageBudgets.spent(userId, token = true) < SourceCallBudgets.TOKEN_CALLS_PER_USER

    /**
     * The fetch-time lookup of `POST /entities/fetch`: ALWAYS a fresh read (the revision recorded with an import must be the
     * one at download time, not one believed for half an hour), bounded to [budgetMillis] including the wait for a provider
     * permit, never throwing. Null for an address that is not an unpinned repository file — the route then omits `source`. When
     * the file's commit could not be read the answer still names the location, with no [FetchLookup.contentUrl]: an import of it
     * must be recordable, or an older recorded revision would keep saying "changed" after a good re-import.
     */
    // Generic-catch boundary: this lookup is advisory; whatever goes wrong it must never fail the content fetch it precedes.
    // Cancellation is rethrown first, unchanged.
    @Suppress("TooGenericExceptionCaught")
    suspend fun lookupForFetch(rawUrl: String, userId: Long, budgetMillis: Long = FETCH_LOOKUP_BUDGET_MILLIS): FetchLookup? {
        if (rawUrl.length > MAX_FETCH_URL_LENGTH) return null
        val trimmed = rawUrl.trim()
        val file = parseSourceReference(trimmed) as? SourceReference.RepositoryFile ?: return null
        if (file.pinnedCommit) return null
        val locationKey = sourceLocationKey(trimmed)
        // Switched off: name the location with no commit and make no call (the shape of an exhausted budget).
        if (!checksEnabled) return FetchLookup(locationKey, file, null, null, 0)
        val budgets = client.budgets
        // The lookup goes on while either credential still has budget: the token's (when one is in use) or the unauthenticated one.
        val tokenLeft = { budgets.spent(userId, token = true) < SourceCallBudgets.TOKEN_CALLS_PER_USER }
        val plainLeft = budgets.spent(userId, token = false) < SourceCallBudgets.UNAUTHENTICATED_CALLS_PER_USER
        if (!plainLeft && !(tokenLeft() && client.tokenInUse(file.provider))) return FetchLookup(locationKey, file, null, null, 0)
        val calls = AtomicInteger()
        val tokenCalls = AtomicInteger()
        val state = try {
            withTimeoutOrNull(budgetMillis) {
                val charge = {
                    tokenCalls.incrementAndGet()
                    budgets.spend(userId, token = true, calls = 1)
                }
                fetch(file, cacheKey(file), peek(cacheKey(file)), calls, charge) { token -> if (token) tokenLeft() else plainLeft }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            null
        } finally {
            budgets.spend(userId, token = false, calls = calls.get() - tokenCalls.get())
        }
        val contentUrl = state?.takeIf { it.status == SourceRemoteStatus.OK }?.let { read ->
            if (read.revision == null || read.path == null) null else runCatching { GitHostClient.contentUrl(file, read.path,
                read.revision) }.getOrNull()
        }
        val resolved = state?.takeIf { it.status == SourceRemoteStatus.OK }?.let { read ->
            if (read.revision == null || read.path == null) null else ResolvedSourceFile(read.path, read.revision)
        }
        return FetchLookup(locationKey, file, state, contentUrl, calls.get(), resolved, state?.authenticated ?: (tokenCalls.get() > 0))
    }

    /**
     * A fetch-time lookup of a repository file: the location [key], the parsed [file], the [state] read (null when it ran out of
     * time or the user's budget is spent), — only when the last commit was read — the [contentUrl] that serves the file at exactly that
     * commit, and how many provider [calls] were made, counted even when the wait for them was given up.
     */
    class FetchLookup(
        val key: String,
        val file: SourceReference.RepositoryFile,
        val state: SourceRemoteState?,
        val contentUrl: String?,
        val calls: Int,
        val resolved: ResolvedSourceFile? = null,
        val authenticated: Boolean = false,
    )

    private fun local(status: SourceRemoteStatus) = SourceRemoteState(status, null, null, clock(), null, 0)

    // Hashed: an address may be 2,048 characters long. The parser refuses control characters, so the separator cannot occur inside.
    private fun cacheKey(file: SourceReference.RepositoryFile) =
        sourceLocationKey("${file.provider}\n${file.project}\n${file.segments.joinToString("/")}")

    private fun peek(key: String): Entry? = cache.update(key) { current -> current to current }

    private fun goodOf(entry: Entry?) = entry?.lastGood ?: entry?.state?.takeIf { it.status == SourceRemoteStatus.OK }

    /** One provider read per file at a time: a caller that waited takes the entry stored meanwhile (anything but [seen]). */
    private suspend fun fetch(
        file: SourceReference.RepositoryFile,
        key: String,
        seen: Entry?,
        calls: AtomicInteger,
        onTokenCall: () -> Unit,
        allowed: (Boolean) -> Boolean,
    ): SourceRemoteState =
        reads[Math.floorMod(key.hashCode(), READ_STRIPES)].withLock {
            val current = peek(key)
            val answered = current != null && current !== seen
            if (answered) current.state.copy(calls = 0) else read(file, key, current, calls, onTokenCall, allowed)
        }

    private suspend fun read(
        file: SourceReference.RepositoryFile,
        key: String,
        previous: Entry?,
        calls: AtomicInteger,
        onTokenCall: () -> Unit,
        allowed: (Boolean) -> Boolean,
    ): SourceRemoteState {
        val outcome = client.latestCommit(
            file,
            onCall = { calls.incrementAndGet() },
            onTokenCall = onTokenCall,
            allowed = allowed,
        )
        val now = clock()
        val lookup = outcome.lookup
        val good = goodOf(previous)
        val missingTtl = if (outcome.tokenSkipped) UNAVAILABLE_TTL_MILLIS else NOT_FOUND_TTL_MILLIS
        val entry = when (lookup) {
            is CommitLookup.Found -> {
                val read = state(SourceRemoteStatus.OK, lookup.revision, lookup.committedAt, now, null, outcome.calls)
                    .copy(path = outcome.path)
                entry(read, if (outcome.authenticated) OK_TTL_AUTHENTICATED_MILLIS else OK_TTL_MILLIS, null)
            }
            CommitLookup.NotFound -> failure(SourceRemoteStatus.NOT_FOUND, good, now, null, outcome.calls, missingTtl)
            // Given only because the token is rejected: believed no longer than the rejection window.
            CommitLookup.Forbidden -> failure(
                SourceRemoteStatus.FORBIDDEN, good, now, null, outcome.calls,
                if (outcome.forbiddenByRejectedToken) SourceTokens.REJECTED_WINDOW_MILLIS else missingTtl,
            )
            is CommitLookup.RateLimited ->
                failure(SourceRemoteStatus.RATE_LIMITED, good, now, lookup.retryAt, outcome.calls, (lookup.retryAt - now).coerceAtLeast(1))
            CommitLookup.Unavailable -> failure(SourceRemoteStatus.UNAVAILABLE, good, now, null, outcome.calls, UNAVAILABLE_TTL_MILLIS)
        }
        // An answer that needed no call (the provider is blocked) is never stored; one that did carries whether the token gave it.
        val marked = Entry(entry.state.copy(authenticated = outcome.authenticated), entry.freshUntil, entry.retainUntil, entry.lastGood)
        if (outcome.calls > 0) store(key, marked)
        return marked.state
    }

    private fun state(status: SourceRemoteStatus, revision: String?, committedAt: Long?, checkedAt: Long, retryAt: Long?, calls: Int) =
        SourceRemoteState(status, revision, committedAt, checkedAt, retryAt, calls)

    private fun entry(state: SourceRemoteState, ttl: Long, lastGood: SourceRemoteState?): Entry {
        val now = clock()
        val good = lastGood ?: state.takeIf { it.status == SourceRemoteStatus.OK }
        val retain = maxOf(now + ttl, good?.let { it.checkedAt + RETAIN_MILLIS } ?: 0)
        return Entry(state, now + ttl, retain, lastGood)
    }

    /** A failure keeps the last good commit (revision, date, and when it was read) beside its own status. */
    private fun failure(status: SourceRemoteStatus, good: SourceRemoteState?, now: Long, retryAt: Long?, calls: Int, ttl: Long): Entry {
        val shown = state(status, good?.revision, good?.committedAt, good?.checkedAt ?: now, retryAt, calls)
        return entry(shown, ttl, good)
    }

    private fun store(key: String, entry: Entry) {
        // admit() refuses a live duplicate and update() cannot insert: try the insert, replace on a duplicate, and once more if the
        // old entry expired between the two (the second admit then finds the key free).
        repeat(2) {
            if (cache.admit(key, entry) == Admission.ADMITTED) return
            if (cache.update(key) { current -> if (current == null) null to false else entry to true }) return
        }
    }

    companion object {
        const val CAPACITY = 2_000
        const val OK_TTL_MILLIS = 30 * 60_000L
        const val OK_TTL_AUTHENTICATED_MILLIS = 5 * 60_000L
        const val NOT_FOUND_TTL_MILLIS = 60 * 60_000L
        const val UNAVAILABLE_TTL_MILLIS = 60_000L
        const val RETAIN_MILLIS = 24 * 3_600_000L
        const val REFRESH_SPACING_MILLIS = 30_000L
        const val FETCH_LOOKUP_BUDGET_MILLIS = 3_000L
        const val CHECK_BUDGET_MILLIS = 20_000L
        const val FETCH_CALLS_PER_USER = SourceCallBudgets.UNAUTHENTICATED_CALLS_PER_USER
        const val FETCH_WINDOW_MILLIS = SourceCallBudgets.WINDOW_MILLIS
        private const val READ_STRIPES = 256
    }
}

val SourceRemoteStatesKey = AttributeKey<SourceRemoteStates>("SourceRemoteStates")
