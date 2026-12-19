package ch.nokillswit

import ch.nokillswit.infra.fetch.SourceProvider
import ch.nokillswit.infra.fetch.SourceToken
import ch.nokillswit.infra.fetch.UrlFetcher
import ch.nokillswit.infra.fetch.ValidatedFetchTarget
import ch.nokillswit.infra.fetch.tokenBinding
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

/**
 * A local TLS stand-in for GitHub's and GitLab's public API and raw hosts (2.64.0): tests NEVER call a real provider. One
 * `HttpsServer` on 127.0.0.1 whose certificate names `api.github.com`, `gitlab.com` and `raw.githubusercontent.com`; [fetcher]
 * returns a [UrlFetcher] whose target resolver rewrites ONLY the port of the logical URL to this server's (the host stays the
 * provider's, so SNI, the certificate check and the `Host` header are the real ones) and which trusts that one certificate — the
 * `UrlFetchTest` resolver seam, with the guard chain after it unchanged. Every request is recorded; the [handler] answers it.
 */
class SourceProviderFixture : AutoCloseable {
    /**
     * One request as the server saw it: the logical `Host`, the raw request path and the raw query, and (2.66.0) the credential and
     * `Accept` headers a token-bound request carries.
     */
    data class Seen(
        val host: String,
        val rawPath: String,
        val rawQuery: String?,
        val authorization: String? = null,
        val privateToken: String? = null,
        val accept: String? = null,
    )

    /** What to answer: [status], a JSON [body], extra [headers] and an artificial [delayMillis] before answering. */
    data class Reply(
        val status: Int = 200,
        val body: String = "[]",
        val headers: Map<String, String> = emptyMap(),
        val delayMillis: Long = 0,
    )

    val requests = CopyOnWriteArrayList<Seen>()
    private val inFlight = AtomicInteger()
    private val peak = AtomicInteger()

    /** The most requests that were being answered at the same moment since the last [resetPeak]. */
    val maxInFlight: Int get() = peak.get()

    @Volatile
    var handler: (Seen) -> Reply = { Reply() }

    private val certificate = HeldCertificate.Builder()
        .commonName("api.github.com")
        .addSubjectAlternativeName("api.github.com")
        .addSubjectAlternativeName("gitlab.com")
        .addSubjectAlternativeName("raw.githubusercontent.com")
        .build()
    private val serverCertificates = HandshakeCertificates.Builder().heldCertificate(certificate).build()
    private val clientCertificates = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
    private val executor = Executors.newCachedThreadPool()
    private val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        httpsConfigurator = HttpsConfigurator(serverCertificates.sslContext())
        executor = this@SourceProviderFixture.executor
        createContext("/") { exchange -> answer(exchange) }
        start()
    }
    val port: Int get() = server.address.port

    fun resetPeak() = peak.set(inFlight.get())

    private fun answer(exchange: HttpExchange) {
        val now = inFlight.incrementAndGet()
        peak.accumulateAndGet(now, ::maxOf)
        try {
            val headers = exchange.requestHeaders
            val seen = Seen(
                headers.getFirst("Host").orEmpty(),
                exchange.requestURI.rawPath,
                exchange.requestURI.rawQuery,
                authorization = headers.getFirst("Authorization"),
                privateToken = headers.getFirst("PRIVATE-TOKEN"),
                accept = headers.getFirst("Accept"),
            )
            requests += seen
            val reply = handler(seen)
            if (reply.delayMillis > 0) Thread.sleep(reply.delayMillis)
            val bytes = reply.body.toByteArray()
            reply.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            exchange.sendResponseHeaders(reply.status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        } finally {
            inFlight.decrementAndGet()
        }
    }

    /**
     * A guarded [UrlFetcher] whose every request lands on this fixture (the host stays the logical one). [extra] is applied to the
     * client after the trust setup — a token-bound fetcher passes the production binding here (`tokenBinding`).
     */
    fun fetcher(timeout: Duration = Duration.ofSeconds(10), extra: (OkHttpClient.Builder) -> Unit = {}) = UrlFetcher(
        targetResolver = ::target,
        timeout = timeout,
        customizeClient = { builder ->
            builder.sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
            extra(builder)
        },
    )

    /** A token-bound fetcher exactly as production builds one (`tokenBinding`), except that its origin port is this fixture's. */
    fun tokenFetcher(provider: SourceProvider, token: SourceToken, timeout: Duration = Duration.ofSeconds(5)) =
        fetcher(timeout, tokenBinding(provider, token, port))

    private fun target(raw: String): ValidatedFetchTarget {
        val logical = raw.toHttpUrl()
        return ValidatedFetchTarget(
            uri = URI(raw),
            url = logical.newBuilder().port(port).build(),
            addresses = listOf(InetAddress.getByName("127.0.0.1")),
        )
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }
}
