package ch.nokillswit.infra.fetch

import ch.nokillswit.authz.BadGatewayException
import io.ktor.util.AttributeKey
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl

/** What a provider said about the last commit that touched one repository file (2.64.0). */
sealed interface CommitLookup {
    /** [revision] is the lowercase commit id, [committedAt] its committer date in epoch millis (the zone offset already applied). */
    data class Found(val revision: String, val committedAt: Long) : CommitLookup

    /** No ref/path split holds the file — or the project is missing or private (a public API cannot tell them apart). */
    data object NotFound : CommitLookup

    /** 401 or 403 with no rate-limit signal. */
    data object Forbidden : CommitLookup

    /** The provider's allowance is spent; no call is made to it before [retryAt] (epoch millis). */
    data class RateLimited(val retryAt: Long) : CommitLookup

    /** A timeout, a 5xx, a redirect, a busy pool, an unreadable answer: nothing is known. */
    data object Unavailable : CommitLookup
}

/**
 * The remote state of ONE repository file, read from GitHub's or GitLab's public REST API (2.64.0,
 * `.claude/docs/port-data-model.md` "Source locations"): the last commit that touched the path at the ref — its id and its
 * committer date in one call. Never the file's content.
 *
 * OUTBOUND, so everything goes through the one guarded [UrlFetcher] (the SSRF rule, the single 10-second deadline, the bounded
 * `url-fetch` pool, no redirects, no proxy, no retries): this class builds a URL from the parsed [SourceReference.RepositoryFile]
 * and a FIXED provider origin with [HttpUrl.Builder] (never string concatenation, never the user's own URL), and the guard's
 * address rule is neither widened nor bypassed. Two more bounds sit on top, because a page of rows asks for many files at once:
 * [maxConcurrentCalls] lookups at a time plus one token-bearing download with a permit of its own (suspending semaphores — together
 * below the pool's four workers, so a slow provider can never starve a user's content fetch, nor a page of checks a download), and a
 * per-provider "blocked until" instant set from the rate-limit headers that stops calls to a provider whose allowance is spent.
 *
 * A URL does not say where a branch name ends, so up to [MAX_REF_CANDIDATES] ref/path splits are tried in turn, shortest ref
 * first: on both providers an unknown ref or path answers an empty list or a 404, which means "try the next split"; only after the
 * last candidate is the file [CommitLookup.NotFound]. No hidden retries: each call is made once.
 */
class GitHostClient(
    private val fetcher: () -> UrlFetcher,
    private val clock: () -> Long = System::currentTimeMillis,
    maxConcurrentCalls: Int = MAX_CONCURRENT_CALLS,
    private val callBudgetMillis: Long = CALL_BUDGET_MILLIS,
    // 2.66.0: the source-host tokens, resolved per call (the `UrlFetcherKey` idiom). With none, every call below is the unchanged
    // unauthenticated one.
    private val tokens: () -> SourceTokens = { SourceTokens.NONE },
) {
    private val permits = Semaphore(maxConcurrentCalls)

    // 2.67.0: page checks (which are not bounded per user without a token) must not hold up a private file's download.
    private val downloadPermit = Semaphore(1)

    /**
     * What each user has spent of the two per-user hourly budgets of a FETCH (unauthenticated lookups, token-bearing calls); shared
     * with the policy.
     */
    val budgets = SourceCallBudgets(clock)

    /** The token-bearing calls each user's PAGE checks made (2.67.0): counted apart, so browsing never spends what a fetch needs. */
    val pageBudgets = SourceCallBudgets(clock)

    // The allowance of a provider is spent PER CREDENTIAL: a token's allowance and the shared unauthenticated one are separate pools,
    // so an exhausted one never blocks the other.
    private val blocked = listOf(SourceProvider.GITHUB, SourceProvider.GITLAB).flatMap { provider ->
        listOf(false, true).map { authenticated -> (provider to authenticated) to AtomicLong(0) }
    }.toMap()

    /**
     * The outcome of one lookup and how many outbound calls it made (the audit and the cache read the latter).
     *
     * - [path]: the repository path of the ref/path split that named the file, set only with [CommitLookup.Found].
     * - [authenticated]: the LAST call, the one that gave the answer, carried a token.
     * - [tokenSkipped]: a token is in use but some split was read without trying it (its allowance or the caller's budget is spent), so
     *   "not found" may only mean "private".
     * - [forbiddenByRejectedToken]: [CommitLookup.Forbidden] was given only because the token is rejected (not believed longer than the
     *   rejection window).
     */
    data class Outcome(
        val lookup: CommitLookup,
        val calls: Int,
        val path: String? = null,
        val authenticated: Boolean = false,
        val forbiddenByRejectedToken: Boolean = false,
        val tokenSkipped: Boolean = false,
    )

    /** True when a token is configured for [provider] and not rejected right now: its calls would carry it. */
    fun tokenInUse(provider: SourceProvider): Boolean = tokens().inUse(provider)

    /**
     * When the provider's allowance is spent until (epoch millis), or null. A blocked provider is answered without a call.
     * [authenticated] selects the pool: calls that carry the token and calls that do not are limited separately.
     */
    fun blockedUntil(provider: SourceProvider, authenticated: Boolean = false): Long? =
        blocked[provider to authenticated]?.get()?.takeIf { it > clock() }

    /**
     * [onCall] runs right before each provider call leaves, so a caller that stops waiting still knows how many were made;
     * [onTokenCall] additionally runs for a call that carries the token. [allowed] tells whether the caller's per-user budget still
     * covers a call with (true) or without (false) the token: a spent token budget makes the lookup go on without the token, a spent
     * unauthenticated one stops it. Asked inside the permit, so a budget spent while this lookup waited counts.
     */
    suspend fun latestCommit(
        file: SourceReference.RepositoryFile,
        onCall: () -> Unit = {},
        onTokenCall: () -> Unit = {},
        allowed: (authenticated: Boolean) -> Boolean = { true },
    ): Outcome {
        var calls = 0
        var authenticated = false
        var tokenSkipped = false
        val plainCounted = { calls += 1; authenticated = false; onCall() }
        // A token the provider rejected (now, or within the last window) means a private file cannot be told from a missing one:
        // such a lookup that finds nothing says FORBIDDEN — the status the page already shows — instead of NOT_FOUND.
        var tokenRejected = tokens().rejected(file.provider)
        for (split in refSplits(file)) {
            // Re-checked per call, inside the permit: another lookup may have spent the allowance while this one waited.
            val step = permits.withPermit {
                val bound = tokens().fetcher(file.provider)?.takeIf { allowed(true) && blockedUntil(file.provider, true) == null }
                val first = if (bound != null) {
                    calls += 1
                    authenticated = true
                    onCall()
                    onTokenCall()
                    call(file, split, bound, true)
                } else {
                    if (tokens().inUse(file.provider)) tokenSkipped = true
                    plainCall(file, split, allowed, plainCounted)
                }
                if (first is Step.TokenFailed) {
                    // 401: the token is bad. 403 without a rate-limit signal: it may lack the scope, or be one repository's doing — it
                    // is NOT marked rejected for everyone. Either way this split is read once more without the token.
                    if (first.rejected) {
                        tokens().noteRejected(file.provider)
                        tokenRejected = true
                    } else {
                        tokens().noteForbidden(file.provider)
                    }
                    plainCall(file, split, allowed, plainCounted)
                } else {
                    first
                }
            }
            if (step is Step.Stop) {
                val found = step.lookup is CommitLookup.Found
                return Outcome(step.lookup, calls, split.path.takeIf { found }, authenticated, tokenSkipped = tokenSkipped)
            }
        }
        val forbidden = tokenRejected
        return Outcome(
            if (forbidden) CommitLookup.Forbidden else CommitLookup.NotFound,
            calls,
            authenticated = authenticated,
            forbiddenByRejectedToken = forbidden,
            tokenSkipped = tokenSkipped,
        )
    }

    /** One call WITHOUT the token: refused with no call when the unauthenticated budget or allowance is spent. */
    private suspend fun plainCall(
        file: SourceReference.RepositoryFile,
        split: Split,
        allowed: (Boolean) -> Boolean,
        counted: () -> Unit,
    ): Step {
        val until = blockedUntil(file.provider, false)
        return when {
            until != null -> Step.Stop(CommitLookup.RateLimited(until))
            !allowed(false) -> Step.Stop(CommitLookup.Unavailable)
            else -> {
                counted()
                call(file, split, fetcher(), false)
            }
        }
    }

    private sealed interface Step {
        data class Stop(val lookup: CommitLookup) : Step

        data object Next : Step

        /** The token was refused: 401 ([rejected]) or a 403 that is not a rate limit. */
        data class TokenFailed(val rejected: Boolean) : Step
    }

    /** What a token-bearing content download came to. */
    sealed interface Download {
        /**
         * The file, read through the provider's API; [atRevision] when the ref was a resolved commit (the content is that commit's own).
         */
        class Content(val fetched: FetchedContent, val atRevision: Boolean) : Download

        /** Nothing token-bearing was attempted (no token in use, a spent budget or allowance, nothing to read): no audit. */
        data object Skipped : Download

        /** Token-bearing calls were made and did not produce the file; [status] is a fixed label, [calls] how many left. */
        class Failed(val status: String, val calls: Int) : Download
    }

    /**
     * The content of [file] through its provider's API with the configured token (2.66.0), within the caller's per-user token budget
     * ([userId]) and the token's own allowance, and through a permit of its own (one at a time). It never throws but for caller
     * cancellation: any failure — a refusal, a redirect, a timeout, a busy pool, a blocked answer from DNS, a body that is not the raw
     * file — is a [Download.Failed], and the caller then runs exactly what it runs without a token. The ref and path are the [resolved]
     * commit and path when the fetch-time lookup read them (then that one candidate only), the commit id for a pinned address, else
     * each ref/path split in turn ([refSplits]); each is ONE fixed GET template ([contentApiUrl]). The whole download is bounded by
     * [DOWNLOAD_BUDGET_MILLIS] (waiting for a permit included) and the 1 MiB cap.
     */
    // Generic-catch boundary: a token-bearing read is an optimisation of the plain fetch that follows it and must never be the one
    // that fails; only cancellation (rethrown first, unchanged) may leave.
    @Suppress("TooGenericExceptionCaught")
    suspend fun download(file: SourceReference.RepositoryFile, resolved: ResolvedSourceFile?, userId: Long?): Download {
        if (!tokenInUse(file.provider)) return Download.Skipped
        if (userId != null && budgets.spent(userId, token = true) >= SourceCallBudgets.TOKEN_CALLS_PER_USER) return Download.Skipped
        if (blockedUntil(file.provider, true) != null) return Download.Skipped
        val candidates = when {
            resolved != null -> listOf(Split(resolved.revision, resolved.path))
            file.pinnedCommit -> listOf(Split(file.segments.first(), file.segments.drop(1).joinToString("/")))
            else -> refSplits(file)
        }
        if (candidates.isEmpty()) return Download.Skipped
        var calls = 0
        return try {
            withTimeoutOrNull(DOWNLOAD_BUDGET_MILLIS) {
                downloadFrom(file, candidates, resolved != null, userId) { calls += 1 }
            } ?: Download.Failed(STATUS_TIMEOUT, calls)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: BlockedUrlException) {
            Download.Failed(STATUS_BLOCKED, calls)
        } catch (failure: BadGatewayException) {
            Download.Failed(statusOf(failure), calls)
        } catch (_: RuntimeException) {
            Download.Failed(STATUS_UNAVAILABLE, calls)
        }
    }

    private fun statusOf(failure: BadGatewayException): String = when {
        failure.message.orEmpty().contains("redirects") -> STATUS_REDIRECT
        failure.message.orEmpty().contains("larger") -> STATUS_TOO_LARGE
        else -> STATUS_UNAVAILABLE
    }

    private suspend fun downloadFrom(
        file: SourceReference.RepositoryFile,
        candidates: List<Split>,
        atRevision: Boolean,
        userId: Long?,
        counted: () -> Unit,
    ): Download {
        val accept = if (file.provider == SourceProvider.GITLAB) null else GITHUB_RAW_ACCEPT
        var last = STATUS_NOT_FOUND
        var calls = 0
        for (split in candidates) {
            val step = downloadPermit.withPermit {
                // Re-read inside the permit: while this download waited, another may have spent the allowance or the budget, or had
                // the token rejected.
                val bound = tokens().fetcher(file.provider)
                val spent = userId != null && budgets.spent(userId, token = true) >= SourceCallBudgets.TOKEN_CALLS_PER_USER
                if (bound == null || spent || blockedUntil(file.provider, true) != null) {
                    return@withPermit if (calls == 0) Download.Skipped else Download.Failed(STATUS_BLOCKED, calls)
                }
                calls += 1
                counted()
                if (userId != null) budgets.spend(userId, token = true, calls = 1)
                readCandidate(bound, file, split, accept, atRevision)
            }
            if (step is Download.Failed && step.status == STATUS_NOT_FOUND) continue
            if (step is Download.Failed && step.status == STATUS_NOT_A_FILE) {
                last = STATUS_NOT_A_FILE
                continue
            }
            return if (step is Download.Failed) Download.Failed(step.status, calls) else step
        }
        return Download.Failed(last, calls)
    }

    /** One token-bearing read; a 404 and a body that is not the raw file are `Failed` with their own label (the next split may hold it). */
    private suspend fun readCandidate(
        bound: UrlFetcher,
        file: SourceReference.RepositoryFile,
        split: Split,
        accept: String?,
        atRevision: Boolean,
    ): Download = when (val reply = bound.exchange(contentApiUrl(file, split.ref, split.path), accept)) {
        is FetchReply.Ok -> {
            noteAllowance(file.provider, reply.content.rateLimit, authenticated = true)
            // GitHub answers a FILE (a symlink to one too) with the raw media type; a directory or a submodule is `application/json`.
            // Nothing about the body is parsed: the media type decides.
            if (file.provider == SourceProvider.GITHUB && !isRawMediaType(reply.content.contentType)) {
                Download.Failed(STATUS_NOT_A_FILE, 0)
            } else {
                Download.Content(reply.content, atRevision)
            }
        }
        is FetchReply.Refused -> {
            val status = reply.failure.status
            val facts = reply.failure.rateLimit
            val spent = facts.retryAfterSeconds != null || facts.remaining == 0L
            when {
                status == HTTP_NOT_FOUND -> Download.Failed(STATUS_NOT_FOUND, 0)
                status == HTTP_UNAUTHORIZED -> {
                    tokens().noteRejected(file.provider)
                    Download.Failed("HTTP_$status", 0)
                }
                status == HTTP_FORBIDDEN && !spent -> {
                    tokens().noteForbidden(file.provider)
                    Download.Failed("HTTP_$status", 0)
                }
                else -> {
                    if (status == HTTP_TOO_MANY_REQUESTS || status == HTTP_FORBIDDEN) blockProvider(file.provider, facts, true)
                    Download.Failed("HTTP_$status", 0)
                }
            }
        }
    }

    private fun isRawMediaType(contentType: String?): Boolean =
        contentType?.substringBefore(';')?.trim().equals(GITHUB_RAW_ACCEPT, ignoreCase = true)

    private class Split(val ref: String, val path: String)

    /** The ref/path splits to try: the shortest ref first (one segment, or the three of `refs/heads/<b>`), then longer ones. */
    private fun refSplits(file: SourceReference.RepositoryFile): List<Split> {
        val longest = minOf(file.segments.size - 1, file.minRefSegments + MAX_REF_CANDIDATES - 1)
        return (file.minRefSegments..longest).map { refLength ->
            Split(file.segments.take(refLength).joinToString("/"), file.segments.drop(refLength).joinToString("/"))
        }
    }

    /**
     * `GET <provider API>/…/commits?<ref>&path=<path>&per_page=1`: the project, ref and path are encoded as path segments or query
     * values on a FIXED origin, never spliced into text. GitLab takes the project as ONE segment, its slashes encoded.
     */
    private fun commitsUrl(file: SourceReference.RepositoryFile, split: Split): String {
        val builder = HttpUrl.Builder().scheme("https")
        when (file.provider) {
            SourceProvider.GITLAB -> builder.host(GITLAB_API_HOST).addPathSegments("api/v4/projects").addSegment(file.project)
                .addPathSegments("repository/commits").addQueryParameter("ref_name", split.ref)
            else -> builder.host(GITHUB_API_HOST).addPathSegment("repos").addSegments(file.project)
                .addPathSegment("commits").addQueryParameter("sha", split.ref)
        }
        return builder.addQueryParameter("path", split.path).addQueryParameter("per_page", "1").finished()
    }

    // Generic-catch boundary: a provider call is best-effort metadata. Every failure of the guarded fetcher — a blocked
    // address, a busy pool, a transport error, however it is spelled — is just "unavailable"; only cancellation (rethrown
    // first, unchanged) may leave, and nothing about the failure reaches the caller.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun call(file: SourceReference.RepositoryFile, split: Split, via: UrlFetcher, authenticated: Boolean): Step {
        val reply = try {
            withTimeoutOrNull(callBudgetMillis) { via.exchange(commitsUrl(file, split)) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            null
        } ?: return Step.Stop(CommitLookup.Unavailable)
        return when (reply) {
            is FetchReply.Ok -> {
                noteAllowance(file.provider, reply.content.rateLimit, authenticated)
                parseCommit(file.provider, reply.content.content)
            }
            is FetchReply.Refused -> refused(file.provider, reply.failure, authenticated)
        }
    }

    private fun parseCommit(provider: SourceProvider, body: String): Step {
        val found = try {
            when (provider) {
                SourceProvider.GITLAB -> lookupJson.decodeFromString<List<GitLabCommit>>(body).firstOrNull()
                    ?.let { commitOf(it.id, it.committedDate) }
                else -> lookupJson.decodeFromString<List<GitHubCommit>>(body).firstOrNull()
                    ?.let { commitOf(it.sha, it.commit.committer?.date ?: it.commit.author?.date) }
            }
        } catch (_: SerializationException) {
            CommitLookup.Unavailable
        }
        // An empty list: this ref/path split names nothing on this provider — the next split may.
        return if (found == null) Step.Next else Step.Stop(found)
    }

    private fun commitOf(id: String, date: String?): CommitLookup {
        val revision = id.trim().lowercase()
        val committedAt = try {
            OffsetDateTime.parse(date ?: return CommitLookup.Unavailable).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            return CommitLookup.Unavailable
        } catch (_: ArithmeticException) {
            // A year outside epoch millis parses, but has no instant we can hold.
            return CommitLookup.Unavailable
        }
        return if (COMMIT_ID.matches(revision)) CommitLookup.Found(revision, committedAt) else CommitLookup.Unavailable
    }

    private fun refused(provider: SourceProvider, failure: FetchHttpStatusException, authenticated: Boolean): Step {
        val facts = failure.rateLimit
        val denied = failure.status == HTTP_FORBIDDEN || failure.status == HTTP_UNAUTHORIZED
        val signalled = facts.retryAfterSeconds != null || facts.remaining == 0L
        return when {
            // An unknown ref answers 404 on GitHub; a missing or private project answers 404 on GitLab: try the next split.
            failure.status == HTTP_NOT_FOUND -> Step.Next
            failure.status == HTTP_TOO_MANY_REQUESTS || denied && signalled ->
                Step.Stop(CommitLookup.RateLimited(blockProvider(provider, facts, authenticated)))
            // A token that gets a plain refusal is read once more without it (and a 401 marks it rejected).
            authenticated && denied -> Step.TokenFailed(rejected = failure.status == HTTP_UNAUTHORIZED)
            denied -> Step.Stop(CommitLookup.Forbidden)
            else -> Step.Stop(CommitLookup.Unavailable)
        }
    }

    /** A spent allowance (`remaining` 0 on ANY answer, a 200 included) blocks that credential's pool until its window resets. */
    private fun noteAllowance(provider: SourceProvider, facts: RateLimitFacts, authenticated: Boolean) {
        if (facts.remaining == 0L && facts.resetEpochSeconds != null) blockProvider(provider, facts, authenticated)
    }

    /**
     * Blocks [provider]'s pool for [authenticated] until `Retry-After` elapses or the window resets (1 s – 1 h from now); returns the
     * instant.
     */
    private fun blockProvider(provider: SourceProvider, facts: RateLimitFacts, authenticated: Boolean): Long {
        val now = clock()
        val requested = when {
            facts.retryAfterSeconds != null -> now + facts.retryAfterSeconds * MILLIS
            facts.resetEpochSeconds != null -> facts.resetEpochSeconds * MILLIS
            else -> now + DEFAULT_BLOCK_MILLIS
        }
        val until = requested.coerceIn(now + MIN_BLOCK_MILLIS, now + MAX_BLOCK_MILLIS)
        return blocked.getValue(provider to authenticated).accumulateAndGet(until, ::maxOf)
    }

    @Serializable
    private class GitHubCommit(val sha: String, val commit: GitHubCommitBody)

    @Serializable
    private class GitHubCommitBody(val committer: GitHubStamp? = null, val author: GitHubStamp? = null)

    @Serializable
    private class GitHubStamp(val date: String? = null)

    @Serializable
    private class GitLabCommit(val id: String, @SerialName("committed_date") val committedDate: String? = null)

    companion object {
        const val MAX_CONCURRENT_CALLS = 2
        const val MAX_REF_CANDIDATES = 4
        const val CALL_BUDGET_MILLIS = 5_000L
        const val GITHUB_API_HOST = "api.github.com"
        const val GITLAB_API_HOST = "gitlab.com"
        const val GITHUB_CONTENT_HOST = "raw.githubusercontent.com"
        const val DOWNLOAD_BUDGET_MILLIS = 10_000L
        const val GITHUB_RAW_ACCEPT = "application/vnd.github.raw+json"

        // Fixed labels of a failed token-bearing download (audit `status`): never an address, a ref, a path or a token.
        const val STATUS_NOT_FOUND = "HTTP_404"
        const val STATUS_NOT_A_FILE = "NOT_A_FILE"
        const val STATUS_TIMEOUT = "TIMEOUT"
        const val STATUS_BLOCKED = "BLOCKED"
        const val STATUS_REDIRECT = "REDIRECT"
        const val STATUS_TOO_LARGE = "TOO_LARGE"
        const val STATUS_UNAVAILABLE = "UNAVAILABLE"

        /**
         * `GET <provider API>/…/contents/<path>?ref=<ref>` (GitHub) or `…/repository/files/<path>/raw?ref=<ref>` (GitLab): the project,
         * path and ref are encoded as path segments or a query value on a FIXED origin — the only resource a token-bound download
         * reaches. GitLab takes the project and the file path as ONE segment each, their slashes encoded. A `.` or `..` segment is
         * refused (`IllegalArgumentException`); `[` and `]` are percent-encoded ([finished]).
         */
        internal fun contentApiUrl(file: SourceReference.RepositoryFile, ref: String, path: String): String {
            val builder = HttpUrl.Builder().scheme("https")
            when (file.provider) {
                SourceProvider.GITLAB -> builder.host(GITLAB_API_HOST).addPathSegments("api/v4/projects").addSegment(file.project)
                    .addPathSegments("repository/files").addSegment(path).addPathSegment("raw")
                else -> builder.host(GITHUB_API_HOST).addPathSegment("repos").addSegments(file.project)
                    .addPathSegment("contents").addSegments(path)
            }
            return builder.addQueryParameter("ref", ref).finished()
        }

        /**
         * The address of [file]'s content AT the commit [revision]. A branch address is served from a provider cache (GitHub's raw
         * host answers `max-age=300`), so right after a push it can still hold the previous content while the API already names the
         * new commit; a commit address is immutable, so the content read from it is the revision's own. Built on a fixed host, like
         * [commitsUrl].
         */
        internal fun contentUrl(file: SourceReference.RepositoryFile, path: String, revision: String): String {
            val builder = HttpUrl.Builder().scheme("https")
            when (file.provider) {
                SourceProvider.GITLAB -> builder.host(GITLAB_API_HOST).addSegments(file.project).addPathSegments("-/raw")
                else -> builder.host(GITHUB_CONTENT_HOST).addSegments(file.project)
            }
            return builder.addPathSegment(revision).addSegments(path).finished()
        }

        /** Every `/`-separated part of [value] as its own segment; an empty, `.` or `..` part is refused. */
        private fun HttpUrl.Builder.addSegments(value: String) = apply { value.split('/').forEach { addPathSegment(requireSegment(it)) } }

        /** [value] as ONE segment whatever it holds (its slashes are encoded); a `.` or `..` part is refused. */
        private fun HttpUrl.Builder.addSegment(value: String) = apply {
            value.split('/').forEach { requireSegment(it) }
            addPathSegment(value)
        }

        private fun requireSegment(part: String): String {
            require(part.isNotEmpty() && part != "." && part != "..") { "a path segment may not be empty, . or .." }
            return part
        }

        /**
         * The built address with `[` and `]` percent-encoded: OkHttp leaves them raw in a path, and `java.net.URI` (the guard's first
         * parse, [parseFetchUrl]) refuses them, which would read as the USER's blocked address for one the server built.
         */
        private fun HttpUrl.Builder.finished(): String = build().toString().replace("[", "%5B").replace("]", "%5D")

        private const val MILLIS = 1_000L
        private const val MIN_BLOCK_MILLIS = 1_000L
        private const val DEFAULT_BLOCK_MILLIS = 60_000L
        private const val MAX_BLOCK_MILLIS = 3_600_000L
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private val COMMIT_ID = Regex("^(?:[0-9a-f]{40}|[0-9a-f]{64})$")
        private val lookupJson = Json { ignoreUnknownKeys = true }
    }
}

/**
 * The shared [GitHostClient] (2.66.0): the fetch routes' token-bound download goes through the same instance as the remote-state checks.
 */
val GitHostClientKey = AttributeKey<GitHostClient>("GitHostClient")
