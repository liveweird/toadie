package ch.nokillswit.infra.fetch

import io.ktor.util.AttributeKey
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.slf4j.LoggerFactory

/**
 * The runtime of the source-host tokens (2.66.0, `.claude/docs/security.md` "Source host tokens"): for each provider that has a
 * configured token, ONE guarded [UrlFetcher] whose client carries an interceptor bound to that provider's fixed API origin, and the
 * memory of a rejected token.
 *
 * Every such fetcher is the ordinary guarded one — the unchanged public-address rule, one 10-second deadline, the bounded `url-fetch`
 * pool, no redirects, no proxy, no retries — plus [tokenBinding]: the token is added to a request ONLY when it is an https request
 * to the provider's own API host and its fixed path prefix, and any other target is refused before a byte is sent. The token is
 * never sent to `raw.githubusercontent.com`, to a user-supplied address as given, or to any other host.
 *
 * A token the provider answers with 401 is REJECTED: [noteRejected] logs one clear line (never the token) and, for
 * [REJECTED_WINDOW_MILLIS], [fetcher] answers null so every caller falls back to the unauthenticated path — public files stay
 * readable. After the window the token is tried again (one more 401 and one more line).
 */
class SourceTokens(
    private val config: SourceHostsConfig,
    private val clock: () -> Long = System::currentTimeMillis,
    private val warn: (String) -> Unit = { LOG.warn(it) },
    factory: (SourceProvider, SourceToken) -> UrlFetcher = ::tokenFetcher,
) {
    private val fetchers: Map<SourceProvider, UrlFetcher> = listOf(SourceProvider.GITHUB, SourceProvider.GITLAB)
        .mapNotNull { provider -> config.tokenOf(provider)?.let { provider to factory(provider, it) } }
        .toMap()
    private val rejectedUntil = mapOf(SourceProvider.GITHUB to AtomicLong(0), SourceProvider.GITLAB to AtomicLong(0))
    private val forbiddenLoggedUntil = mapOf(SourceProvider.GITHUB to AtomicLong(0), SourceProvider.GITLAB to AtomicLong(0))

    /** True when [provider] has a configured token, rejected or not. */
    fun configured(provider: SourceProvider): Boolean = provider in fetchers

    /** True when [provider]'s token is configured and not inside the window of a rejection: calls to it carry the token. */
    fun inUse(provider: SourceProvider): Boolean = fetcherFor(provider) != null

    /** True when [provider] has a token that its API rejected within the last [REJECTED_WINDOW_MILLIS]. */
    fun rejected(provider: SourceProvider): Boolean = configured(provider) && clock() < (rejectedUntil[provider]?.get() ?: 0L)

    /** The token-bound fetcher of [provider], or null (no token, or a rejected one: the caller takes the unauthenticated path). */
    fun fetcher(provider: SourceProvider): UrlFetcher? = fetcherFor(provider)

    private fun fetcherFor(provider: SourceProvider): UrlFetcher? = fetchers[provider]?.takeUnless { rejected(provider) }

    /** [provider] answered 401 to its token. Logs ONE line per window; the window is not extended by late answers. */
    fun noteRejected(provider: SourceProvider) {
        val cell = rejectedUntil[provider] ?: return
        val now = clock()
        while (true) {
            val previous = cell.get()
            if (previous > now) return
            if (cell.compareAndSet(previous, now + REJECTED_WINDOW_MILLIS)) {
                warn(
                    "${hostOf(provider)} rejected the configured source token (HTTP 401). Files readable without a token stay readable; " +
                        "private ones read as forbidden until the token (${variableOf(provider)}) is replaced or removed. " +
                        "Reported at most once per ${REJECTED_WINDOW_MILLIS / MILLIS_PER_MINUTE} minutes.",
                )
                return
            }
        }
    }

    /**
     * [provider] answered a token-bearing call 403 without a rate-limit signal: the token may lack the scope this repository needs
     * (or be one repository's doing). It is NOT marked rejected — that would hide the token from every other repository — but ONE
     * spaced WARN names the variable so the operator can check its scope.
     */
    fun noteForbidden(provider: SourceProvider) {
        val cell = forbiddenLoggedUntil[provider] ?: return
        val now = clock()
        while (true) {
            val previous = cell.get()
            if (previous > now) return
            if (cell.compareAndSet(previous, now + REJECTED_WINDOW_MILLIS)) {
                warn(
                    "${hostOf(provider)} answered a request carrying the configured source token with HTTP 403: " +
                        "the token (${variableOf(provider)}) " +
                        "may lack the scope that repository needs. The request is repeated without the token. " +
                        "Reported at most once per ${REJECTED_WINDOW_MILLIS / MILLIS_PER_MINUTE} minutes.",
                )
                return
            }
        }
    }

    private fun hostOf(provider: SourceProvider) = if (provider == SourceProvider.GITLAB) "gitlab.com" else "github.com"

    private fun variableOf(provider: SourceProvider) =
        if (provider == SourceProvider.GITLAB) "SOURCE_GITLAB_TOKENS" else "SOURCE_GITHUB_TOKEN"

    companion object {
        /** How long a rejected token is left alone (and the minimum spacing of its log line). */
        const val REJECTED_WINDOW_MILLIS = 10 * 60_000L
        private const val MILLIS_PER_MINUTE = 60_000L
        private val LOG = LoggerFactory.getLogger(SourceTokens::class.java)

        /** No tokens: every provider call and download is the unauthenticated one. */
        val NONE = SourceTokens(SourceHostsConfig.NONE)
    }
}

/** The production fetcher of one token: the ordinary guarded [UrlFetcher] (default resolver, pool and deadline) plus the binding. */
internal fun tokenFetcher(provider: SourceProvider, token: SourceToken): UrlFetcher =
    UrlFetcher(customizeClient = tokenBinding(provider, token))

/**
 * Adds [token] to a request when, and only when, it is EXACTLY one of the four fetch templates on [provider]'s API origin: a `GET`
 * over https to the provider's API host on [port] (443; a test fixture passes its own), whose path and query have the exact shape of
 * `GitHostClient`'s commit lookup or content download (GitHub `/repos/{owner}/{repo}/commits?sha&path&per_page` and
 * `/repos/{owner}/{repo}/contents/{path…}?ref`; GitLab `/api/v4/projects/{project}/repository/commits?ref_name&path&per_page` and
 * `/api/v4/projects/{project}/repository/files/{file}/raw?ref`), with no empty, `.` or `..` segment, no fragment and no userinfo.
 * Any other request is refused with an [IOException] that names nothing. Both providers take `Authorization: Bearer` (GitLab documents
 * it for personal, project and group tokens; OkHttp redacts and strips that header on a redirect). Redirects are off in the client, so
 * this sees only the one request the fetch builds; the check is the second lock behind the URL builders, not the first.
 */
internal fun tokenBinding(provider: SourceProvider, token: SourceToken, port: Int = HTTPS_PORT): (OkHttpClient.Builder) -> Unit {
    val host = if (provider == SourceProvider.GITLAB) GitHostClient.GITLAB_API_HOST else GitHostClient.GITHUB_API_HOST
    return { builder ->
        builder.addInterceptor { chain ->
            val request = chain.request()
            val url = request.url
            val bound = request.method == "GET" && url.isHttps && url.host == host && url.port == port &&
                url.username.isEmpty() && url.password.isEmpty() && url.fragment == null && isTemplate(provider, url)
            if (!bound) throw IOException("the token is bound to one origin")
            chain.proceed(request.newBuilder().header("Authorization", "Bearer ${token.reveal()}").build())
        }
    }
}

private const val HTTPS_PORT = 443

/** True when [url]'s path and query have the exact shape of one of [provider]'s two templates. */
internal fun isTemplate(provider: SourceProvider, url: HttpUrl): Boolean {
    val segments = url.pathSegments
    if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false
    val names = url.queryParameterNames
    return when (provider) {
        SourceProvider.GITHUB -> segments.size >= GITHUB_MIN_SEGMENTS && segments[0] == "repos" && when (segments[3]) {
            "commits" -> segments.size == GITHUB_COMMITS_SEGMENTS && names == setOf("sha", "path", "per_page")
            "contents" -> segments.size > GITHUB_COMMITS_SEGMENTS && names == setOf("ref")
            else -> false
        }
        SourceProvider.GITLAB -> segments.size >= GITLAB_COMMITS_SEGMENTS && segments.take(GITLAB_PREFIX) == listOf("api", "v4",
            "projects") &&
            segments[GITLAB_PROJECT + 1] == "repository" && when (segments[GITLAB_PROJECT + 2]) {
            "commits" -> segments.size == GITLAB_COMMITS_SEGMENTS && names == setOf("ref_name", "path", "per_page")
            "files" -> segments.size == GITLAB_FILES_SEGMENTS && segments[GITLAB_FILES_SEGMENTS - 1] == "raw" && names == setOf("ref")
            else -> false
        }
        SourceProvider.OTHER -> false
    }
}

private const val GITHUB_MIN_SEGMENTS = 4
private const val GITHUB_COMMITS_SEGMENTS = 4
private const val GITLAB_PREFIX = 3
private const val GITLAB_PROJECT = 3
private const val GITLAB_COMMITS_SEGMENTS = 6
private const val GITLAB_FILES_SEGMENTS = 8

val SourceTokensKey = AttributeKey<SourceTokens>("SourceTokens")
