package ch.nokillswit.infra.fetch

import ch.nokillswit.audit.AuditEvent
import ch.nokillswit.audit.audit
import ch.nokillswit.authz.BadGatewayException
import ch.nokillswit.infra.concurrency.ExecutorStats
import ch.nokillswit.infra.concurrency.awaitBounded
import ch.nokillswit.infra.concurrency.stats
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.util.AttributeKey
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The server side of "import from a URL". DNS validation and the complete HTTP exchange run
 * as one bounded operation. The one approved DNS snapshot is also the only address set the
 * transport can use, closing the resolve-check-connect gap without changing TLS hostname/SNI.
 */
const val MAX_FETCH_URL_LENGTH = 2048
const val MAX_FETCH_BYTES = 1_048_576
private const val FETCH_TIMEOUT_SECONDS = 10L
internal const val FETCH_WORKERS = 4
internal const val FETCH_QUEUE_CAPACITY = 16
private val DEFAULT_FETCH_TIMEOUT = Duration.ofSeconds(FETCH_TIMEOUT_SECONDS)
/** One deadline over a whole fetch request: the lookup, a token-bearing read and the plain fetch (2.66.0). */
const val FETCH_REQUEST_DEADLINE_MILLIS = 20_000L
private const val DEFAULT_ACCEPT = "text/yaml, text/plain, */*"

/**
 * Native DNS may ignore interruption. A cancelled lookup can strand one of these daemon workers,
 * but it cannot proceed to HTTP, and the fixed worker/queue bounds contain that native behavior.
 */
private val URL_FETCH_EXECUTOR: Executor = ThreadPoolExecutor(
    FETCH_WORKERS,
    FETCH_WORKERS,
    0L,
    TimeUnit.MILLISECONDS,
    ArrayBlockingQueue(FETCH_QUEUE_CAPACITY),
    ThreadFactory { runnable -> Thread(runnable, "url-fetch").apply { isDaemon = true } },
    ThreadPoolExecutor.AbortPolicy(),
)

const val FETCH_URL_INVALID_DETAIL =
    "The URL must be a public https address (no credentials, resolvable, not a private or local host)"

@Serializable
data class FetchUrlRequest(val url: String)

@Serializable
data class FetchUrlResponse(val content: String)

/**
 * What the entity fetch route knows about the repository file it fetched (2.64.0, `POST /api/v1/entities/fetch`): the
 * location's [key] (the SHA-256 of the exact URL — what `PUT /entity-sources/{key}/review` takes), the [provider], and the
 * [revision] and [committedAt] of the last commit that touched the file, the one the content was read at. Both are absent when the
 * content could not be tied to a commit; the route never fails because of the lookup.
 */
@Serializable
data class FetchSourceResponse(
    val key: String,
    val provider: SourceProvider,
    val revision: String? = null,
    val committedAt: Long? = null,
)

/** [FetchUrlResponse] plus the optional [source] — the entity route's answer, a member absent when there is nothing to say. */
@Serializable
data class FetchUrlWithSourceResponse(val content: String, val source: FetchSourceResponse? = null)

/**
 * What a fetch-time lookup hands back: the [response] member, the address of the file AT the commit it names, if it names one, and
 * (2.66.0) the same commit as the [resolved] repository path and revision a token-bound download reads through the provider's API.
 */
class FetchSource(val response: FetchSourceResponse, val contentUrl: String?, val resolved: ResolvedSourceFile? = null)

/** The repository [path] (the ref/path split that named the file) and the commit [revision] a fetch-time lookup resolved (2.66.0). */
class ResolvedSourceFile(val path: String, val revision: String)

/**
 * The content at a commit address, or null when it cannot be read for ANY reason — a refusal, a timeout, a blocked answer from
 * DNS: the caller then fetches the address the user gave, whose own failure is the one reported. Cancellation propagates.
 */
// Generic-catch boundary: this read is an optimisation of the fetch that follows it and must never be the one that fails.
@Suppress("TooGenericExceptionCaught")
private suspend fun UrlFetcher.readAtCommit(contentUrl: String): FetchedContent? = try {
    (exchange(contentUrl) as? FetchReply.Ok)?.content
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: RuntimeException) {
    null
}

private val fetchSourceJson = Json { encodeDefaults = false }

/** Safe audit fields only; the complete URL may contain query-string credentials. */
class BlockedUrlException(val scheme: String?, val host: String?) : RuntimeException("Blocked URL")

/**
 * [rateLimit] is what the response HEADERS said about the upstream's rate limit (2.64.0, `GitHostClient`): a fixed list of
 * numeric headers, never the body. Empty for an upstream that sends none.
 */
data class FetchedContent(
    val uri: URI,
    val content: String,
    val rateLimit: RateLimitFacts = RateLimitFacts.NONE,
    /** The response's `Content-Type` header (2.66.0): GitHub's contents API tells a file from a directory or a submodule by it. */
    val contentType: String? = null,
)

/**
 * The rate-limit facts one response carried (2.64.0): `Retry-After` in seconds, the remaining allowance and the epoch SECONDS
 * the window resets at — GitHub's `x-ratelimit-*` and GitLab's `ratelimit-*` spellings read alike. Parsed from a FIXED header
 * list (numbers only; an HTTP-date `Retry-After` is ignored), never from a body.
 */
data class RateLimitFacts(val retryAfterSeconds: Long?, val remaining: Long?, val resetEpochSeconds: Long?) {
    companion object {
        val NONE = RateLimitFacts(null, null, null)
    }
}

private fun rateLimitFacts(response: Response): RateLimitFacts {
    fun number(vararg names: String): Long? =
        names.firstNotNullOfOrNull { name -> response.header(name)?.trim()?.toLongOrNull()?.takeIf { it >= 0 } }
    return RateLimitFacts(
        retryAfterSeconds = number("Retry-After"),
        remaining = number("X-RateLimit-Remaining", "RateLimit-Remaining"),
        resetEpochSeconds = number("X-RateLimit-Reset", "RateLimit-Reset"),
    )
}

/** An exchange's outcome with the upstream's own status kept (2.64.0): `200`, or any refusal that is not a redirect. */
internal sealed interface FetchReply {
    data class Ok(val content: FetchedContent) : FetchReply

    data class Refused(val failure: FetchHttpStatusException) : FetchReply
}

/**
 * The original URI is retained for auditing. [url] is OkHttp's canonical representation, so the
 * exact hostname passed to [Dns] is also the hostname resolved and approved here.
 */
internal data class ValidatedFetchTarget(
    val uri: URI,
    val url: HttpUrl,
    val addresses: List<InetAddress>,
)

fun parseFetchUrl(raw: String): URI {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.length > MAX_FETCH_URL_LENGTH) throw BlockedUrlException(null, null)
    val uri = try {
        URI(trimmed)
    } catch (_: URISyntaxException) {
        throw BlockedUrlException(null, null)
    }
    if (!uri.isAbsolute || !"https".equals(uri.scheme, ignoreCase = true)) {
        throw BlockedUrlException(uri.scheme, uri.host)
    }
    if (uri.userInfo != null || uri.host.isNullOrBlank()) throw BlockedUrlException(uri.scheme, uri.host)
    return uri
}

/** Test seam: production validates the pinned connect-time address snapshot via [requirePublicAddresses] instead. */
internal fun requirePublicHost(host: String) {
    requirePublicAddresses(host, resolveAddresses(host))
}

private fun resolveAddresses(host: String): List<InetAddress> = try {
    InetAddress.getAllByName(host).toList()
} catch (_: UnknownHostException) {
    throw BlockedUrlException("https", host)
}

private fun requirePublicAddresses(host: String, addresses: List<InetAddress>) {
    if (addresses.isEmpty() || addresses.any { it.isBlockedAddress() }) {
        throw BlockedUrlException("https", host)
    }
}

internal fun InetAddress.isBlockedAddress(): Boolean =
    isLoopbackAddress || isSiteLocalAddress || isLinkLocalAddress || isAnyLocalAddress ||
        isMulticastAddress || isUniqueLocalIpv6() || isSpecialIpv4() || isNat64() ||
        isTunnelEmbeddingIpv4() || isUnfoldedMappedIpv4Blocked() || isIpv4CompatibleOrSiit() || isLocalUseNat64()

/**
 * An UNFOLDED IPv4-mapped IPv6 address (`::ffff:a.b.c.d` as a raw 16-byte [java.net.Inet6Address], from
 * `Inet6Address.getByAddress(host, bytes, scope)` or a custom resolver; `InetAddress.getByName` folds it to an
 * `Inet4Address` first): the JDK's own predicates judge it as IPv6, so `::ffff:127.0.0.1` and `::ffff:169.254.169.254`
 * would read as public. Bytes 12-15 are judged as the IPv4 address they embed.
 */
private fun InetAddress.isUnfoldedMappedIpv4Blocked(): Boolean {
    val bytes = address
    if (bytes.size != 16) return false
    val mapped = (0..9).all { bytes[it].toInt() == 0 } && bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
    return mapped && InetAddress.getByAddress(bytes.copyOfRange(12, 16)).isBlockedAddress()
}

/**
 * IPv4-compatible `::a.b.c.d` (the deprecated `::/96` other than `::` and `::1`, which the JDK predicates already catch) and the
 * SIIT translation prefix `::ffff:0:0:0/96` (RFC 2765) both embed an IPv4 address a translator or an old stack would connect to:
 * refused outright rather than judged by what they embed (neither has a legitimate public use as a fetch target).
 */
private fun InetAddress.isIpv4CompatibleOrSiit(): Boolean {
    val bytes = address
    if (bytes.size != 16) return false
    val head8Zero = (0..7).all { bytes[it].toInt() == 0 }
    val compatible = head8Zero && (8..11).all { bytes[it].toInt() == 0 }
    val siit = head8Zero && bytes[8] == 0xFF.toByte() && bytes[9] == 0xFF.toByte() && bytes[10].toInt() == 0 && bytes[11].toInt() == 0
    return compatible || siit
}

/** The local-use NAT64 prefix `64:ff9b:1::/48` (RFC 8215): operator-defined translation, never a public destination. */
private fun InetAddress.isLocalUseNat64(): Boolean {
    val bytes = address
    if (bytes.size != 16) return false
    val prefix = intArrayOf(0x00, 0x64, 0xFF, 0x9B, 0x00, 0x01)
    return prefix.indices.all { bytes[it].toInt() and 0xFF == prefix[it] }
}

/** 6to4 `2002::/16` and Teredo `2001:0000::/32` embed an IPv4 target a tunnel interface would reach; refused outright. */
private fun InetAddress.isTunnelEmbeddingIpv4(): Boolean {
    val bytes = address
    if (bytes.size != 16) return false
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    val sixToFour = b0 == 0x20 && b1 == 0x02
    val teredo = b0 == 0x20 && b1 == 0x01 && bytes[2].toInt() == 0 && bytes[3].toInt() == 0
    return sixToFour || teredo
}

private fun InetAddress.isUniqueLocalIpv6(): Boolean {
    val bytes = address
    return bytes.size == 16 && (bytes[0].toInt() and 0xFE) == 0xFC
}

private fun InetAddress.isSpecialIpv4(): Boolean {
    val bytes = address
    if (bytes.size != 4) return false
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    // 0.0.0.0/8 ("this network", not only the unspecified address) and 240.0.0.0/4 (reserved; 255.255.255.255 included).
    return b0 == 0 || b0 >= 240 || (b0 == 100 && b1 in 64..127) ||
        (b0 == 192 && b1 == 0 && (bytes[2].toInt() and 0xFF) == 0) ||
        (b0 == 198 && (b1 == 18 || b1 == 19))
}

private fun InetAddress.isNat64(): Boolean {
    val bytes = address
    if (bytes.size != 16) return false
    val prefix = byteArrayOf(0x00, 0x64, 0xFF.toByte(), 0x9B.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)
    return bytes.copyOfRange(0, 12).contentEquals(prefix) &&
        InetAddress.getByAddress(bytes.copyOfRange(12, 16)).isBlockedAddress()
}

internal fun resolveFetchTarget(
    raw: String,
    resolver: (String) -> List<InetAddress> = ::resolveAddresses,
): ValidatedFetchTarget {
    val uri = parseFetchUrl(raw)
    val url = raw.trim().toHttpUrlOrNull() ?: throw BlockedUrlException(uri.scheme, uri.host)
    if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty()) {
        throw BlockedUrlException(uri.scheme, uri.host)
    }
    val addresses = try {
        resolver(url.host)
    } catch (_: UnknownHostException) {
        throw BlockedUrlException(uri.scheme, uri.host)
    }
    requirePublicAddresses(uri.host, addresses)
    val snapshot = addresses.map { InetAddress.getByAddress(it.address) }.toList()
    return ValidatedFetchTarget(uri = uri, url = url, addresses = snapshot)
}

const val SOURCE_URL_INVALID_DETAIL =
    "sourceUrl must be an absolute https URL without credentials (at most $MAX_FETCH_URL_LENGTH characters)"

fun sanitizedSourceUrl(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    try {
        parseFetchUrl(trimmed)
    } catch (_: BlockedUrlException) {
        throw BadRequestException(SOURCE_URL_INVALID_DETAIL)
    }
    return trimmed
}

/** The audit events of one fetch route: refused by the address rule, fetched, or tried without bringing anything back. */
class FetchAuditEvents(val blocked: AuditEvent, val fetched: AuditEvent, val failed: AuditEvent)

/** The address of a fetch that failed, read for its scheme and host only; null when it is no URI at all. */
private fun fetchTargetOrNull(raw: String): URI? = try {
    URI(raw.trim())
} catch (_: URISyntaxException) {
    null
}

/**
 * The shared body of the three fetch routes (`catalog/CatalogFileRoutes.kt`,
 * `entities/EntityRoutes.kt`, `blueprints/BlueprintRoutes.kt`) AFTER their own guard (`call.
 * caller()`; blueprints additionally `requireAdmin` BEFORE receive — the guard-before-receive
 * rule, left in each route): receive [FetchUrlRequest], fetch through [fetcher], and audit the
 * caller's [FetchAuditEvents] with scheme+host only — never the full URL, which may carry
 * query-string credentials. The event names arrive as [AuditEvent] LITERALS from each route
 * (`AuditEvent("catalog_file.fetched")`, …), never as an interpolated prefix, so
 * `AuditCatalogTest`'s doc/code sweep still sees every name where it is emitted.
 */
suspend fun ApplicationCall.fetchForCaller(
    fetcher: UrlFetcher,
    events: FetchAuditEvents,
    byUserId: UInt,
    lookupSource: (suspend (rawUrl: String) -> FetchSource?)? = null,
) {
    val request = receive<FetchUrlRequest>()
    // An over-long address is refused FIRST, before anything parses it (a ten-megabyte body would exhaust the heap in a parser): the same
    // 400 and the same audit as ever, with nothing of the address in it.
    if (request.url.length > MAX_FETCH_URL_LENGTH) {
        audit(events.blocked, "byUserId" to byUserId.toLong(), "scheme" to null, "host" to null)
        throw BadRequestException(FETCH_URL_INVALID_DETAIL)
    }
    // Parsed ONCE: the token dispatch and the audit both read it. The audit record stays bounded (provider and project only).
    val reference = parseSourceReference(request.url)
    // ONE overall deadline over the whole request (the lookup, a token-bearing read and the plain fetch behind it); each step keeps
    // its own, shorter bound.
    val done = try {
        withTimeoutOrNull(FETCH_REQUEST_DEADLINE_MILLIS) {
            fetchBestWay(fetcher, request.url, reference, byUserId, lookupSource)
        } ?: throw BadGatewayException("The URL could not be fetched")
    } catch (refusal: BlockedUrlException) {
        // A blocked fetch attempt is a probe signal worth keeping; the response
        // itself stays uniform so nothing about the internal network leaks. (A refusal of an address the SERVER built never gets
        // here: the token-bearing read and the commit read turn it into a failed step.)
        audit(
            events.blocked,
            "byUserId" to byUserId.toLong(),
            "scheme" to refusal.scheme,
            "host" to refusal.host,
            *providerAuditFields(reference, authenticated = null),
        )
        throw BadRequestException(FETCH_URL_INVALID_DETAIL)
    } catch (failure: BadGatewayException) {
        // The address passed the rule (or, with the fetch pool full, was never judged) and nothing came back: that leaves a trace
        // too, since the server may have reached out on the caller's command.
        val target = fetchTargetOrNull(request.url)
        audit(
            events.failed,
            "byUserId" to byUserId.toLong(),
            "scheme" to target?.scheme,
            "host" to target?.host,
            *providerAuditFields(reference, authenticated = null),
        )
        throw failure
    }
    val result = done.content
    val source = if (done.tied) done.lookup?.response else done.lookup?.response?.copy(revision = null, committedAt = null)
    // The success trail: the server pulled a body from a public host on user
    // command — record who and from where (scheme/host ONLY, never the full URL).
    audit(
        events.fetched,
        "byUserId" to byUserId.toLong(),
        "scheme" to result.uri.scheme,
        "host" to result.uri.host,
        *providerAuditFields(reference, done.authenticated),
    )
    if (lookupSource == null) {
        respond(HttpStatusCode.OK, FetchUrlResponse(content = result.content))
    } else {
        respond(
            TextContent(
                fetchSourceJson.encodeToString(FetchUrlWithSourceResponse(result.content, source)),
                ContentType.Application.Json.withCharset(Charsets.UTF_8),
                HttpStatusCode.OK,
            ),
        )
    }
}

/** What [fetchBestWay] hands back: the content, whether it is tied to the lookup's commit, and whether the token carried it. */
private class BestFetch(val content: FetchedContent, val tied: Boolean, val authenticated: Boolean, val lookup: FetchSource?)

/**
 * The content of [rawUrl], the best way available (2.66.0). With a token in use for the address's provider the file is read through
 * that provider's API ([GitHostClient.download]) within the caller's token budget; ANY failure of that — except caller cancellation —
 * runs exactly what runs without a token (the commit-pinned read the lookup made possible, then the address the user gave), and if
 * that fails too its error is the answer, as it always was. A failed token-bearing read is audited once, with provider, project, a fixed
 * status label and the call count — never an address, ref, path or token.
 */
private suspend fun ApplicationCall.fetchBestWay(
    fetcher: UrlFetcher,
    rawUrl: String,
    reference: SourceReference,
    byUserId: UInt,
    lookupSource: (suspend (rawUrl: String) -> FetchSource?)?,
): BestFetch {
    // 2.64.0 (entities only): the hook names the file's last commit and the body is then read AT that commit, so `source` always
    // describes the returned content — a branch address may still serve the previous version from the provider's cache. The hook
    // is bounded and never throws; when the commit is unknown or its address cannot be read, the given URL is fetched as before
    // and `source` names the location without a commit.
    val lookup = lookupSource?.invoke(rawUrl)
    val client = application.attributes.getOrNull(GitHostClientKey)
    val file = reference as? SourceReference.RepositoryFile
    val download = if (client != null && file != null) {
        client.download(file, lookup?.resolved, byUserId.toLong())
    } else {
        GitHostClient.Download.Skipped
    }
    if (download is GitHostClient.Download.Content) return BestFetch(download.fetched, download.atRevision, true, lookup)
    if (download is GitHostClient.Download.Failed) {
        audit(
            AuditEvent("source.token_download_failed"),
            "byUserId" to byUserId.toLong(),
            *providerAuditFields(reference, authenticated = null),
            "status" to download.status,
            "calls" to download.calls,
        )
    }
    val pinned = lookup?.contentUrl?.let { fetcher.readAtCommit(it) }
    return BestFetch(pinned ?: fetcher.fetch(rawUrl), pinned != null, false, lookup)
}

/**
 * The provider facts of a fetch event (2.66.0): the provider, the project and, when known, whether a configured token carried the
 * request. Never the
 * address, a ref or a path — the project is the one part of the address that is not credentials-shaped and says whose repository.
 */
private fun providerAuditFields(reference: SourceReference, authenticated: Boolean?): Array<Pair<String, Any?>> {
    val fields = mutableListOf<Pair<String, Any?>>(
        "provider" to reference.provider.name,
        "project" to (reference as? SourceReference.RepositoryFile)?.project,
    )
    if (authenticated != null) fields += "authenticated" to authenticated
    return fields.toTypedArray()
}

val UrlFetcherKey = AttributeKey<UrlFetcher>("UrlFetcher")

/** Internal constructor parameters are test seams; production always uses the guarded defaults. */
class UrlFetcher internal constructor(
    private val targetResolver: (String) -> ValidatedFetchTarget = ::resolveFetchTarget,
    private val timeout: Duration = DEFAULT_FETCH_TIMEOUT,
    private val fetchExecutor: Executor = URL_FETCH_EXECUTOR,
    private val customizeClient: (OkHttpClient.Builder) -> Unit = {},
) {
    constructor() : this(::resolveFetchTarget, DEFAULT_FETCH_TIMEOUT, URL_FETCH_EXECUTOR, {})

    /**
     * The telemetry sampler's reading of the bounded fetch pool (`url-fetch`, shared by every default-constructed fetcher):
     * busy workers, queued fetches and the fixed bounds. Changes nothing.
     */
    fun poolStats(): ExecutorStats = fetchExecutor.stats()

    suspend fun fetch(rawUrl: String): FetchedContent = when (val reply = exchange(rawUrl)) {
        is FetchReply.Ok -> reply.content
        is FetchReply.Refused -> throw BadGatewayException("The URL could not be fetched (HTTP ${reply.failure.status})").apply {
            initCause(reply.failure)
        }
    }

    /**
     * [fetch] with the upstream's own refusal handed back as data instead of the 502 (2.64.0, the provider metadata calls of
     * `GitHostClient`, which must tell a 404 from a rate limit): the SAME bounded exchange, deadline, address rule and failure
     * mapping — only a non-200, non-redirect status becomes [FetchReply.Refused] (carrying its rate-limit header facts, never a
     * body); every other failure is the same [BadGatewayException], a blocked address the same [BlockedUrlException],
     * and caller cancellation still propagates unchanged.
     */
    internal suspend fun exchange(rawUrl: String, accept: String? = null): FetchReply {
        try {
            return withTimeoutOrNull(timeout.toMillis()) { FetchReply.Ok(executeBounded(rawUrl, accept)) }
                ?: throw BadGatewayException("The URL could not be fetched")
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: FetchUnavailableException) {
            throw BadGatewayException("The URL could not be fetched")
        } catch (_: FetchTooLargeException) {
            throw BadGatewayException("The file is larger than the 1 MB fetch limit")
        } catch (cause: FetchRedirectException) {
            throw BadGatewayException("The URL redirects — use the final URL").apply { initCause(cause) }
        } catch (cause: FetchHttpStatusException) {
            return FetchReply.Refused(cause)
        } catch (_: IOException) {
            throw BadGatewayException("The URL could not be fetched")
        }
    }

    /** The cancellation/rejection bridge itself lives in [ch.nokillswit.infra.concurrency.awaitBounded]. */
    private suspend fun executeBounded(rawUrl: String, accept: String?): FetchedContent {
        val operation = FetchOperation(rawUrl, targetResolver, timeout, customizeClient, accept ?: DEFAULT_ACCEPT)
        return try {
            fetchExecutor.awaitBounded(onCancel = operation::cancel) { operation.execute() }
        } catch (_: RejectedExecutionException) {
            throw FetchUnavailableException()
        } catch (_: InterruptedException) {
            throw FetchUnavailableException()
        }
    }
}

private class FetchOperation(
    private val rawUrl: String,
    private val targetResolver: (String) -> ValidatedFetchTarget,
    private val timeout: Duration,
    private val customizeClient: (OkHttpClient.Builder) -> Unit,
    private val accept: String,
) {
    private val cancelled = AtomicBoolean(false)
    private val call = AtomicReference<Call?>()

    fun cancel() {
        cancelled.set(true)
        call.get()?.cancel()
    }

    // Generic-catch boundary: this catch only cancels the in-flight call before rethrowing unchanged;
    // the caller classifies every transport failure into a safe 502 and lets cancellation through.
    @Suppress("TooGenericExceptionCaught")
    fun execute(): FetchedContent {
        val target = targetResolver(rawUrl)
        failIfCancelled()
        val pool = ConnectionPool(0, 1, TimeUnit.NANOSECONDS)
        val client = buildClient(target, pool)
        try {
            val request = Request.Builder().url(target.url)
                .header("Accept", accept)
                // Keep the byte cap on the upstream representation; never transparently inflate it.
                .header("Accept-Encoding", "identity")
                .get().build()
            val newCall = client.newCall(request)
            if (!call.compareAndSet(null, newCall) || cancelled.get()) {
                newCall.cancel()
                throw InterruptedIOException("fetch cancelled")
            }
            val response = newCall.execute()
            try {
                return FetchedContent(target.uri, readResponse(response), rateLimitFacts(response), response.header("Content-Type"))
            } catch (cause: Throwable) {
                // Closing an unread/partially-read body may try to drain it. Abort the socket first.
                newCall.cancel()
                throw cause
            } finally {
                response.close()
            }
        } finally {
            call.getAndSet(null)?.cancel()
            pool.evictAll()
        }
    }

    private fun buildClient(target: ValidatedFetchTarget, pool: ConnectionPool): OkHttpClient {
        val pinnedDns = Dns { hostname ->
            if (hostname != target.url.host) throw UnknownHostException("unexpected fetch hostname")
            target.addresses
        }
        val builder = OkHttpClient.Builder()
            .dns(pinnedDns)
            .proxy(Proxy.NO_PROXY)
            // Socket() itself consults the JVM SOCKS selector; force a direct physical socket too.
            .socketFactory(DirectSocketFactory)
            .connectionPool(pool)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .fastFallback(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .callTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
            .connectTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
            .readTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
            .writeTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                rejectNonSuccess(response) { chain.call().cancel() }
            }
        customizeClient(builder)
        return builder.build()
    }

    private fun failIfCancelled() {
        if (cancelled.get() || Thread.currentThread().isInterrupted) {
            throw InterruptedIOException("fetch cancelled")
        }
    }
}

private fun rejectNonSuccess(response: Response, cancel: () -> Unit): Response {
    if (response.code == 200) return response
    val code = response.code
    val facts = rateLimitFacts(response)
    cancel()
    response.close()
    if (code in 300..399) throw FetchRedirectException()
    throw FetchHttpStatusException(code, facts)
}

private fun readResponse(response: Response): String =
    readCappedBody(response, ::FetchTooLargeException, ::FetchUnavailableException)

private class FetchUnavailableException : IOException()
private class FetchTooLargeException : IOException()
private class FetchRedirectException : IOException()
internal class FetchHttpStatusException(val status: Int, val rateLimit: RateLimitFacts = RateLimitFacts.NONE) : IOException()

internal object DirectSocketFactory : SocketFactory() {
    override fun createSocket(): Socket = Socket(Proxy.NO_PROXY)

    override fun createSocket(host: String, port: Int): Socket = unsupported()

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()

    override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()

    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()

    private fun unsupported(): Socket = throw SocketException("connected socket creation is disabled")
}
