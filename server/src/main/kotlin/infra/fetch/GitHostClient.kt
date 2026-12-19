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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
 * [maxConcurrentCalls] provider calls at a time (a suspending semaphore — below the pool's four workers, so a slow provider
 * can never starve a user's content fetch), and a per-provider "blocked until" instant set from the rate-limit headers that
 * stops calls to a provider whose allowance is spent.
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
    private val blocked = mapOf(SourceProvider.GITHUB to AtomicLong(0), SourceProvider.GITLAB to AtomicLong(0))

    /**
     * The outcome of one lookup and how many outbound calls it made (the audit and the cache read the latter). [path] is the
     * repository path of the ref/path split that named the file, set only with [CommitLookup.Found].
     */
    data class Outcome(val lookup: CommitLookup, val calls: Int, val path: String? = null, val authenticated: Boolean = false)

    /** When the provider's allowance is spent until (epoch millis), or null. A blocked provider is answered without a call. */
    fun blockedUntil(provider: SourceProvider): Long? = blocked[provider]?.get()?.takeIf { it > clock() }

    suspend fun latestCommit(file: SourceReference.RepositoryFile): Outcome {
        var calls = 0
        var authenticated = false
        // A token the provider rejected (now, or within the last window) means a private file cannot be told from a missing one:
        // such a lookup that finds nothing says FORBIDDEN — the status the page already shows — instead of NOT_FOUND.
        var tokenRejected = tokens().rejected(file.provider)
        for (split in refSplits(file)) {
            // Re-checked per call, inside the permit: another lookup may have spent the allowance while this one waited.
            val step = permits.withPermit {
                val until = blockedUntil(file.provider)
                if (until != null) {
                    Step.Stop(CommitLookup.RateLimited(until))
                } else {
                    val bound = tokens().fetcher(file.provider)
                    calls += 1
                    authenticated = authenticated || bound != null
                    val first = call(file, split, bound ?: fetcher(), bound != null)
                    if (first is Step.Rejected) {
                        // 401: the token is bad, not the file. Note it once and read the same split without it.
                        tokens().noteRejected(file.provider)
                        tokenRejected = true
                        calls += 1
                        call(file, split, fetcher(), false)
                    } else {
                        first
                    }
                }
            }
            if (step is Step.Stop) {
                return Outcome(step.lookup, calls, split.path.takeIf { step.lookup is CommitLookup.Found }, authenticated)
            }
        }
        return Outcome(if (tokenRejected) CommitLookup.Forbidden else CommitLookup.NotFound, calls, authenticated = authenticated)
    }

    private sealed interface Step {
        data class Stop(val lookup: CommitLookup) : Step

        data object Next : Step

        /** 401 to an authenticated call. */
        data object Rejected : Step
    }

    /** What an authenticated content download answered. */
    sealed interface Download {
        /**
         * The file, read through the provider's API; [atRevision] when the ref was a resolved commit (the content is that commit's own).
         */
        class Content(val fetched: FetchedContent, val atRevision: Boolean) : Download

        /** The provider answered 401 to the token (already noted): the caller takes the unauthenticated path. */
        data object Rejected : Download
    }

    /**
     * The content of [file] through its provider's API with the configured token (2.66.0), or null when the provider has none in use
     * (none configured, or rejected recently) — the caller then takes the unchanged unauthenticated path. The ref and path are the
     * [resolved] commit and path when the fetch-time lookup read them, the commit id for a pinned address, else each ref/path split
     * in turn ([refSplits]); each is ONE fixed GET template ([contentApiUrl]) through the token-bound guarded fetcher. The whole
     * download is bounded by the one 10-second fetch deadline and the 1 MiB cap; any failure but a 401 is the same 502 the plain
     * fetch gives (`The URL could not be fetched (HTTP <status>)`, never the address, the path or the token).
     */
    suspend fun download(file: SourceReference.RepositoryFile, resolved: ResolvedSourceFile?): Download? {
        val bound = tokens().fetcher(file.provider) ?: return null
        val candidates = when {
            resolved != null -> listOf(Split(resolved.revision, resolved.path))
            file.pinnedCommit -> listOf(Split(file.segments.first(), file.segments.drop(1).joinToString("/")))
            else -> refSplits(file)
        }
        return withTimeoutOrNull(DOWNLOAD_BUDGET_MILLIS) { downloadFrom(bound, file, candidates, resolved != null) }
            ?: throw BadGatewayException("The URL could not be fetched")
    }

    private suspend fun downloadFrom(
        bound: UrlFetcher,
        file: SourceReference.RepositoryFile,
        candidates: List<Split>,
        atRevision: Boolean,
    ): Download {
        val accept = if (file.provider == SourceProvider.GITLAB) null else GITHUB_RAW_ACCEPT
        for (split in candidates) {
            when (val reply = bound.exchange(contentApiUrl(file, split.ref, split.path), accept)) {
                is FetchReply.Ok -> {
                    noteAllowance(file.provider, reply.content.rateLimit)
                    // A directory answers 200 with its listing: that is not the file (no directory listing is ever served).
                    val directory = file.provider == SourceProvider.GITHUB && looksLikeDirectoryListing(reply.content.content)
                    if (!directory) return Download.Content(reply.content, atRevision)
                }
                is FetchReply.Refused -> {
                    if (reply.failure.status == HTTP_UNAUTHORIZED) {
                        tokens().noteRejected(file.provider)
                        return Download.Rejected
                    }
                    if (reply.failure.status != HTTP_NOT_FOUND) throw refusedDownload(file.provider, reply.failure)
                }
            }
            // A 404 or a directory: the next ref/path split may hold the file.
        }
        throw BadGatewayException("The URL could not be fetched (HTTP $HTTP_NOT_FOUND)")
    }

    /** The plain 502 of a refused download; a spent allowance (429, or 403 with a rate-limit signal) also blocks the provider. */
    private fun refusedDownload(provider: SourceProvider, failure: FetchHttpStatusException): BadGatewayException {
        val facts = failure.rateLimit
        val spent = facts.retryAfterSeconds != null || facts.remaining == 0L
        if (failure.status == HTTP_TOO_MANY_REQUESTS || failure.status == HTTP_FORBIDDEN && spent) blockProvider(provider, facts)
        return BadGatewayException("The URL could not be fetched (HTTP ${failure.status})")
    }

    /** GitHub's contents API answers a DIRECTORY with a JSON array of entries that carry `type`, `sha`, `path` and `git_url`. */
    private fun looksLikeDirectoryListing(body: String): Boolean {
        if (!body.trimStart().startsWith("[")) return false
        val parsed = try {
            lookupJson.parseToJsonElement(body)
        } catch (_: SerializationException) {
            return false
        }
        return parsed is JsonArray && parsed.isNotEmpty() &&
            parsed.all { it is JsonObject && DIRECTORY_ENTRY_KEYS.all { key -> key in it } }
    }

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
            SourceProvider.GITLAB -> builder.host(GITLAB_API_HOST).addPathSegments("api/v4/projects").addPathSegment(file.project)
                .addPathSegments("repository/commits").addQueryParameter("ref_name", split.ref)
            else -> builder.host(GITHUB_API_HOST).addPathSegment("repos").apply { file.project.split('/').forEach { addPathSegment(it) } }
                .addPathSegment("commits").addQueryParameter("sha", split.ref)
        }
        return builder.addQueryParameter("path", split.path).addQueryParameter("per_page", "1").build().toString()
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
                noteAllowance(file.provider, reply.content.rateLimit)
                parseCommit(file.provider, reply.content.content)
            }
            is FetchReply.Refused ->
                if (authenticated && reply.failure.status == HTTP_UNAUTHORIZED) Step.Rejected else refused(file.provider, reply.failure)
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
        }
        return if (COMMIT_ID.matches(revision)) CommitLookup.Found(revision, committedAt) else CommitLookup.Unavailable
    }

    private fun refused(provider: SourceProvider, failure: FetchHttpStatusException): Step {
        val facts = failure.rateLimit
        val denied = failure.status == HTTP_FORBIDDEN || failure.status == HTTP_UNAUTHORIZED
        val signalled = facts.retryAfterSeconds != null || facts.remaining == 0L
        return when {
            // An unknown ref answers 404 on GitHub; a missing or private project answers 404 on GitLab: try the next split.
            failure.status == HTTP_NOT_FOUND -> Step.Next
            failure.status == HTTP_TOO_MANY_REQUESTS || denied && signalled ->
                Step.Stop(CommitLookup.RateLimited(blockProvider(provider, facts)))
            denied -> Step.Stop(CommitLookup.Forbidden)
            else -> Step.Stop(CommitLookup.Unavailable)
        }
    }

    /** A spent allowance (`remaining` 0 on ANY answer, a 200 included) blocks the provider until its window resets. */
    private fun noteAllowance(provider: SourceProvider, facts: RateLimitFacts) {
        if (facts.remaining == 0L && facts.resetEpochSeconds != null) blockProvider(provider, facts)
    }

    /** Blocks [provider] until `Retry-After` elapses or the window resets (one second to one hour from now); returns the instant. */
    private fun blockProvider(provider: SourceProvider, facts: RateLimitFacts): Long {
        val now = clock()
        val requested = when {
            facts.retryAfterSeconds != null -> now + facts.retryAfterSeconds * MILLIS
            facts.resetEpochSeconds != null -> facts.resetEpochSeconds * MILLIS
            else -> now + DEFAULT_BLOCK_MILLIS
        }
        val until = requested.coerceIn(now + MIN_BLOCK_MILLIS, now + MAX_BLOCK_MILLIS)
        return blocked.getValue(provider).accumulateAndGet(until, ::maxOf)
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
        private const val GITHUB_RAW_ACCEPT = "application/vnd.github.raw+json"
        private val DIRECTORY_ENTRY_KEYS = listOf("type", "sha", "path", "git_url")

        /**
         * `GET <provider API>/…/contents/<path>?ref=<ref>` (GitHub) or `…/repository/files/<path>/raw?ref=<ref>` (GitLab): the project,
         * path and ref are encoded as path segments or a query value on a FIXED origin — the only resource a token-bound download
         * reaches. GitLab takes the project and the file path as ONE segment each, their slashes encoded.
         */
        internal fun contentApiUrl(file: SourceReference.RepositoryFile, ref: String, path: String): String {
            val builder = HttpUrl.Builder().scheme("https")
            when (file.provider) {
                SourceProvider.GITLAB -> builder.host(GITLAB_API_HOST).addPathSegments("api/v4/projects").addPathSegment(file.project)
                    .addPathSegments("repository/files").addPathSegment(path).addPathSegment("raw")
                else -> builder.host(GITHUB_API_HOST).addPathSegment("repos").addSegments(file.project)
                    .addPathSegment("contents").addSegments(path)
            }
            return builder.addQueryParameter("ref", ref).build().toString()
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
            return builder.addPathSegment(revision).addSegments(path).build().toString()
        }

        private fun HttpUrl.Builder.addSegments(value: String) = apply { value.split('/').forEach { addPathSegment(it) } }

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
