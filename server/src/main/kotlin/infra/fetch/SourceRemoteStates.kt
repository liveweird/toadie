package ch.nokillswit.infra.fetch

import ch.nokillswit.infra.concurrency.BoundedTtlStore
import ch.nokillswit.infra.concurrency.BoundedTtlStore.Admission
import ch.nokillswit.infra.concurrency.WhenFull
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/** What a source address's repository file is, remotely (2.64.0). Derived by [SourceRemoteStates]; the OpenAPI enum of the same name. */
@Serializable
enum class SourceRemoteStatus { OK, PINNED, NOT_A_FILE, UNSUPPORTED_HOST, NOT_FOUND, FORBIDDEN, RATE_LIMITED, UNAVAILABLE }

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
     * True when a provider call making this state carried a configured token (2.66.0; the audit's `authenticated`; never in a response).
     */
    val authenticated: Boolean = false,
)

/**
 * The remote-state policy (2.64.0) over [GitHostClient] and one [BoundedTtlStore] (`.claude/docs/security.md` "Instance-local TTL
 * stores"): which address needs a call at all, how long an answer is believed, how often a user may force a fresh one.
 *
 * - **No call:** an address that is not a repository file (a repository or tree page, another host) and a file pinned to a commit
 *   id — answered from the text alone, never cached.
 * - **Cache:** keyed by provider + project + ref-and-path (two spellings of one file share an entry), capacity [CAPACITY], oldest
 *   evicted. Freshness: an `OK` answer [OK_TTL_MILLIS] (30 minutes keeps about thirty files inside the unauthenticated hourly
 *   limit) — or, for a provider whose token is in use ([okTtlMillis], 2.66.0), [OK_TTL_AUTHENTICATED_MILLIS] (5 minutes: the token's
 *   allowance is far larger, so an answer may be believed for less time) — `NOT_FOUND`/`FORBIDDEN` 10 minutes, `UNAVAILABLE` 1 minute,
 *   `RATE_LIMITED` until the provider's reset (at most an hour). An answer is RETAINED
 *   longer than it is fresh ([RETAIN_MILLIS]) so a failure can still show the last good commit with its age.
 * - **Refresh:** `refresh` bypasses freshness at most once per [REFRESH_SPACING_MILLIS] per LOCATION key; a refused refresh is
 *   simply answered from the cache (never an error).
 *
 * - **One read per file at a time:** identical checks queue on a striped lock and share the answer the first one got, so five people
 *   opening the page spend one call per file, and a slow read can never overwrite a newer one. The whole wait is bounded by
 *   [CHECK_BUDGET_MILLIS]; past it the caller gets `UNAVAILABLE` (with the last good commit), which is not cached.
 *
 * Instance-local like every TTL store (BACKLOG "Remove instance-local state before allowing multiple app replicas").
 */
class SourceRemoteStates(
    private val client: GitHostClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val okTtlMillis: (SourceProvider) -> Long = { OK_TTL_MILLIS },
) {
    private class Entry(val state: SourceRemoteState, val freshUntil: Long, val retainUntil: Long, val lastGood: SourceRemoteState?)

    private val cache = BoundedTtlStore<String, Entry>(CAPACITY, WhenFull.EVICT_OLDEST, clock) { it.retainUntil }

    // The value is the instant the next forced refresh of that location is allowed; a live entry means "too soon".
    private val forced = BoundedTtlStore<String, Long>(CAPACITY, WhenFull.EVICT_OLDEST, clock) { it }

    // Striped by cache key: two files sharing a stripe merely queue behind each other.
    private val reads = Array(READ_STRIPES) { Mutex() }

    /** The state of [reference]; [locationKey] and [refresh] drive the per-location refresh spacing (null key = never refreshed). */
    suspend fun check(reference: SourceReference, locationKey: String?, refresh: Boolean): SourceRemoteState {
        val file = when (reference) {
            is SourceReference.Other -> return local(SourceRemoteStatus.UNSUPPORTED_HOST)
            is SourceReference.NotAFile -> return local(SourceRemoteStatus.NOT_A_FILE)
            is SourceReference.RepositoryFile -> reference
        }
        if (file.pinnedCommit) return local(SourceRemoteStatus.PINNED)
        val key = cacheKey(file)
        val now = clock()
        val cached = peek(key)
        if (cached != null && now < cached.freshUntil) {
            // A refresh is honoured at most once per spacing per location; a refused one is answered from the cache.
            val mayForce = refresh && locationKey != null && forced.admit(locationKey, now + REFRESH_SPACING_MILLIS) == Admission.ADMITTED
            if (!mayForce) return cached.state.copy(calls = 0)
        }
        return withTimeoutOrNull(CHECK_BUDGET_MILLIS) { fetch(file, key, cached) }
            ?: failure(SourceRemoteStatus.UNAVAILABLE, goodOf(cached), clock(), null, 0, UNAVAILABLE_TTL_MILLIS).state
    }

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
    suspend fun lookupForFetch(rawUrl: String, budgetMillis: Long = FETCH_LOOKUP_BUDGET_MILLIS): FetchLookup? {
        if (rawUrl.length > MAX_FETCH_URL_LENGTH) return null
        val trimmed = rawUrl.trim()
        val file = parseSourceReference(trimmed) as? SourceReference.RepositoryFile ?: return null
        if (file.pinnedCommit) return null
        val state = try {
            withTimeoutOrNull(budgetMillis) { fetch(file, cacheKey(file), peek(cacheKey(file))) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            null
        }
        val contentUrl = state?.takeIf { it.status == SourceRemoteStatus.OK }?.let { read ->
            if (read.revision == null || read.path == null) null else GitHostClient.contentUrl(file, read.path, read.revision)
        }
        val resolved = state?.takeIf { it.status == SourceRemoteStatus.OK }?.let { read ->
            if (read.revision == null || read.path == null) null else ResolvedSourceFile(read.path, read.revision)
        }
        return FetchLookup(sourceLocationKey(trimmed), file, state, contentUrl, resolved)
    }

    /**
     * A fetch-time lookup of a repository file: the location [key], the parsed [file], the [state] read (null when it ran out of
     * time), and — only when the last commit was read — the [contentUrl] that serves the file at exactly that commit.
     */
    class FetchLookup(
        val key: String,
        val file: SourceReference.RepositoryFile,
        val state: SourceRemoteState?,
        val contentUrl: String?,
        val resolved: ResolvedSourceFile? = null,
    )

    private fun local(status: SourceRemoteStatus) = SourceRemoteState(status, null, null, clock(), null, 0)

    private fun cacheKey(file: SourceReference.RepositoryFile) = "${file.provider}|${file.project}|${file.segments.joinToString("/")}"

    private fun peek(key: String): Entry? = cache.update(key) { current -> current to current }

    private fun goodOf(entry: Entry?) = entry?.lastGood ?: entry?.state?.takeIf { it.status == SourceRemoteStatus.OK }

    /** One provider read per file at a time: a caller that waited takes the entry stored meanwhile (anything but [seen]). */
    private suspend fun fetch(file: SourceReference.RepositoryFile, key: String, seen: Entry?): SourceRemoteState =
        reads[Math.floorMod(key.hashCode(), READ_STRIPES)].withLock {
            val current = peek(key)
            if (current != null && current !== seen) current.state.copy(calls = 0) else read(file, key, current)
        }

    private suspend fun read(file: SourceReference.RepositoryFile, key: String, previous: Entry?): SourceRemoteState {
        val outcome = client.latestCommit(file)
        val now = clock()
        val lookup = outcome.lookup
        val good = goodOf(previous)
        val entry = when (lookup) {
            is CommitLookup.Found -> {
                val read = state(SourceRemoteStatus.OK, lookup.revision, lookup.committedAt, now, null, outcome.calls)
                    .copy(path = outcome.path)
                entry(read, okTtlMillis(file.provider), null)
            }
            CommitLookup.NotFound -> failure(SourceRemoteStatus.NOT_FOUND, good, now, null, outcome.calls, NOT_FOUND_TTL_MILLIS)
            CommitLookup.Forbidden -> failure(SourceRemoteStatus.FORBIDDEN, good, now, null, outcome.calls, NOT_FOUND_TTL_MILLIS)
            is CommitLookup.RateLimited ->
                failure(SourceRemoteStatus.RATE_LIMITED, good, now, lookup.retryAt, outcome.calls, (lookup.retryAt - now).coerceAtLeast(1))
            CommitLookup.Unavailable -> failure(SourceRemoteStatus.UNAVAILABLE, good, now, null, outcome.calls, UNAVAILABLE_TTL_MILLIS)
        }
        val marked = Entry(entry.state.copy(authenticated = outcome.authenticated), entry.freshUntil, entry.retainUntil, entry.lastGood)
        store(key, marked)
        return marked.state
    }

    private fun state(status: SourceRemoteStatus, revision: String?, committedAt: Long?, checkedAt: Long, retryAt: Long?, calls: Int) =
        SourceRemoteState(status, revision, committedAt, checkedAt, retryAt, calls)

    private fun entry(state: SourceRemoteState, ttl: Long, lastGood: SourceRemoteState?): Entry {
        val now = clock()
        val retain = maxOf(now + ttl, (lastGood?.checkedAt ?: now) + RETAIN_MILLIS)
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
        const val NOT_FOUND_TTL_MILLIS = 10 * 60_000L
        const val UNAVAILABLE_TTL_MILLIS = 60_000L
        const val RETAIN_MILLIS = 24 * 3_600_000L
        const val REFRESH_SPACING_MILLIS = 30_000L
        const val FETCH_LOOKUP_BUDGET_MILLIS = 3_000L
        const val CHECK_BUDGET_MILLIS = 20_000L
        private const val READ_STRIPES = 256
    }
}

val SourceRemoteStatesKey = AttributeKey<SourceRemoteStates>("SourceRemoteStates")
