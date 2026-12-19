package ch.nokillswit

import ch.nokillswit.authz.BadGatewayException
import ch.nokillswit.infra.fetch.BlockedUrlException
import ch.nokillswit.infra.fetch.UrlFetcher
import ch.nokillswit.infra.fetch.UrlFetcherKey
import ch.nokillswit.infra.fetch.FetchUrlResponse
import ch.nokillswit.infra.fetch.FetchUrlRequest
import ch.nokillswit.infra.fetch.FETCH_QUEUE_CAPACITY
import ch.nokillswit.infra.fetch.FETCH_URL_INVALID_DETAIL
import ch.nokillswit.infra.fetch.FETCH_WORKERS
import ch.nokillswit.infra.fetch.MAX_FETCH_BYTES
import ch.nokillswit.infra.fetch.ValidatedFetchTarget
import ch.nokillswit.infra.fetch.isBlockedAddress
import ch.nokillswit.infra.fetch.parseFetchUrl
import ch.nokillswit.infra.fetch.requirePublicHost
import ch.nokillswit.infra.fetch.resolveFetchTarget
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsExchange
import com.sun.net.httpserver.HttpsServer
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.SNIHostName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

/**
 * The URL fetch's SSRF posture and response handling. The guards are tested for real; the
 * response-handling logic runs against a plain-HTTP 127.0.0.1 fixture server through the
 * test-only lenient validator (production wiring — the default constructor — keeps the full
 * guard chain, pinned by the route tests below).
 */
/** How long a fixture handler keeps writing to observe the peer's disconnect — see [UrlFetchTest.writeUntilDisconnected]. */
private const val DISCONNECT_OBSERVATION_MILLIS = 10_000L

class UrlFetchTest {

    // ---- static guard rules -------------------------------------------------------------

    @Test
    fun `parseFetchUrl rejects everything but a clean absolute https URL`() {
        assertFailsWith<BlockedUrlException> { parseFetchUrl("") }
        assertFailsWith<BlockedUrlException> { parseFetchUrl("   ") }
        assertFailsWith<BlockedUrlException> { parseFetchUrl("https://x.example/" + "a".repeat(2100)) }
        assertFailsWith<BlockedUrlException> { parseFetchUrl("not a url ::") }
        assertFailsWith<BlockedUrlException> { parseFetchUrl("http://example.com/catalog-info.yaml") }
        assertFailsWith<BlockedUrlException> { parseFetchUrl("ftp://example.com/catalog-info.yaml") }
        assertFailsWith<BlockedUrlException> { parseFetchUrl("example.com/catalog-info.yaml") }
        assertFailsWith<BlockedUrlException> { parseFetchUrl("https://user:pass@example.com/x.yaml") }
        assertFailsWith<BlockedUrlException> { parseFetchUrl("https:///catalog-info.yaml") }

        val uri = parseFetchUrl("  https://example.com:8443/catalog-info.yaml  ")
        assertEquals("example.com", uri.host)
        assertEquals(8443, uri.port)
    }

    @Test
    fun `isBlockedAddress covers every private and special range, and only those`() {
        val blocked = listOf(
            "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.1.1",
            "0.0.0.0", "224.0.0.1", "::1", "::", "fe80::1", "fc00::1", "fd12:3456::1", "ff02::1",
            // The JDK-predicate gaps: CGNAT, IETF protocol assignments, benchmarking, and
            // NAT64 embedding a private IPv4 (a NAT64 gateway would connect to 10.0.0.1).
            "100.64.0.1", "100.127.255.254", "192.0.0.170", "198.18.0.1", "198.19.255.1",
            "64:ff9b::10.0.0.1", "64:ff9b::7f00:1",
        )
        for (literal in blocked) {
            assertTrue(InetAddress.getByName(literal).isBlockedAddress(), "expected blocked: $literal")
        }
        // 64:ff9b:: embedding a PUBLIC IPv4 stays allowed — IPv6-only networks reach the
        // public internet through NAT64, and the embedded target is judged like a native one.
        val public = listOf("1.1.1.1", "140.82.121.3", "2606:4700::1111", "100.128.0.1", "198.20.0.1", "64:ff9b::101:101")
        for (literal in public) {
            assertTrue(!InetAddress.getByName(literal).isBlockedAddress(), "expected public: $literal")
        }
    }

    @Test
    fun `an unfolded IPv4-mapped IPv6 address is judged by the IPv4 it embeds`() {
        // Inet6Address.getByAddress(null, bytes, -1), NOT getByName: getByName folds ::ffff:a.b.c.d into an Inet4Address
        // before the guard ever sees it, which is why the raw 16-byte form (a custom resolver, getByAddress(host, bytes, scope))
        // used to read as public.
        fun unfolded(ipv4: String): InetAddress {
            val bytes = ByteArray(16)
            bytes[10] = 0xFF.toByte()
            bytes[11] = 0xFF.toByte()
            InetAddress.getByName(ipv4).address.copyInto(bytes, 12)
            return Inet6Address.getByAddress(null, bytes, -1)
        }
        for (literal in listOf("127.0.0.1", "10.0.0.1", "169.254.169.254", "192.168.1.1", "100.64.0.1", "0.0.0.0")) {
            val address = unfolded(literal)
            assertTrue(address is Inet6Address && address.address.size == 16, "the fixture must stay a raw IPv6 address")
            assertTrue(address.isBlockedAddress(), "expected blocked: ::ffff:$literal")
        }
        assertTrue(!unfolded("1.1.1.1").isBlockedAddress(), "a public mapped IPv4 stays allowed")
        assertTrue(!unfolded("140.82.121.3").isBlockedAddress(), "a public mapped IPv4 stays allowed")
    }

    @Test
    fun `6to4 and Teredo addresses are blocked because they embed an IPv4 target`() {
        val blocked = listOf(
            "2002:a9fe:a9fe::1", // 6to4 -> 169.254.169.254
            "2002:0101:0101::1", // 6to4 even toward a public IPv4: the tunnel interface is the concern
            "2001:0:4136:e378:8000:63bf:3fff:fdd2", // Teredo
            "2001:0:0:0:0:0:0:1",
        )
        for (literal in blocked) {
            assertTrue(InetAddress.getByName(literal).isBlockedAddress(), "expected blocked: $literal")
        }
        // Neighbours of the two prefixes stay public: 2001:db8::/32 is documentation (not routed here), 2001:4860:: is Google,
        // 2003:: sits next to 2002::/16.
        for (literal in listOf("2001:4860:4860::8888", "2003::1", "2001:1::1", "2606:4700::1111")) {
            assertTrue(!InetAddress.getByName(literal).isBlockedAddress(), "expected public: $literal")
        }
    }

    @Test
    fun `IPv4-compatible, SIIT, local-use NAT64 and the reserved IPv4 blocks are refused`() {
        val blocked = listOf(
            // IPv4-compatible ::a.b.c.d (the deprecated ::/96): refused even toward a public embedded address.
            "::127.0.0.1", "::10.0.0.1", "::169.254.169.254", "::8.8.8.8", "::1.2.3.4",
            // 64:ff9b:1::/48, the local-use NAT64 prefix (64:ff9b::/96 with a PUBLIC target stays allowed, below).
            "64:ff9b:1::1", "64:ff9b:1:ffff::1", "64:ff9b:1::808:808",
            // SIIT ::ffff:0:0:0/96.
            "::ffff:0:1.2.3.4", "::ffff:0:808:808", "::ffff:0:7f00:1",
            // 0.0.0.0/8 (not just the unspecified address) and 240.0.0.0/4.
            "0.0.0.0", "0.1.2.3", "0.255.255.255", "240.0.0.1", "247.1.1.1", "254.254.254.254", "255.255.255.255",
        )
        for (literal in blocked) {
            val address = InetAddress.getByName(literal)
            assertTrue(address.isBlockedAddress(), "expected blocked: $literal ($address)")
        }
        // A mapped address toward a reserved IPv4 is judged by that IPv4, built UNFOLDED like the other mapped cases.
        for (ipv4 in listOf("0.1.2.3", "240.0.0.1", "255.255.255.255")) {
            val bytes = ByteArray(16)
            bytes[10] = 0xFF.toByte()
            bytes[11] = 0xFF.toByte()
            InetAddress.getByName(ipv4).address.copyInto(bytes, 12)
            assertTrue(Inet6Address.getByAddress(null, bytes, -1).isBlockedAddress(), "expected blocked: ::ffff:$ipv4")
        }
        // Public v4 and v6 stay allowed, including the neighbours of every blocked range.
        val public = listOf(
            "1.1.1.1", "1.0.0.1", "126.0.0.1", "223.255.255.254", "223.5.5.5",
            "2606:4700::1111", "2a00:1450:4001::200e", "64:ff9b::101:101", "64:ff9b:2::1",
        )
        for (literal in public) {
            assertTrue(!InetAddress.getByName(literal).isBlockedAddress(), "expected public: $literal")
        }
    }

    @Test
    fun `requirePublicHost rejects private literals and unresolvable hosts`() {
        assertFailsWith<BlockedUrlException> { requirePublicHost("127.0.0.1") }
        assertFailsWith<BlockedUrlException> { requirePublicHost("localhost") }
        // .invalid is reserved (RFC 2606) and guaranteed not to resolve.
        assertFailsWith<BlockedUrlException> { requirePublicHost("no-such-host.invalid") }
        val blocked = assertFailsWith<BlockedUrlException> { requirePublicHost("192.168.0.10") }
        assertEquals("192.168.0.10", blocked.host)
    }

    @Test
    fun `target resolution rejects empty and mixed answers and captures one canonical lookup`() {
        val public = InetAddress.getByName("1.1.1.1")
        val private = InetAddress.getByName("127.0.0.1")
        assertFailsWith<BlockedUrlException> {
            resolveFetchTarget("https://empty.example/x") { emptyList() }
        }
        assertFailsWith<BlockedUrlException> {
            resolveFetchTarget("https://mixed.example/x") { listOf(public, private) }
        }

        val lookups = AtomicInteger()
        val resolvedHost = AtomicReference<String>()
        val target = resolveFetchTarget("HTTPS://Pin.Example:8443/x") { host ->
            resolvedHost.set(host)
            if (lookups.getAndIncrement() == 0) listOf(public) else listOf(private)
        }
        assertEquals(1, lookups.get())
        assertEquals("pin.example", resolvedHost.get())
        assertEquals("pin.example", target.url.host)
        assertEquals(listOf(public), target.addresses)

        val literalLookups = AtomicInteger()
        val literal = resolveFetchTarget("https://[2606:4700:4700::1111]/x") { host ->
            literalLookups.incrementAndGet()
            assertEquals("2606:4700:4700::1111", host)
            listOf(InetAddress.getByName(host))
        }
        assertEquals(1, literalLookups.get())
        assertEquals("2606:4700:4700::1111", literal.url.host)
    }

    // ---- response handling against the 127.0.0.1 fixture server ------------------------

    private fun fixtureFetcher(timeout: Duration = Duration.ofSeconds(10)) =
        UrlFetcher(targetResolver = ::fixtureTarget, timeout = timeout)

    private fun fixtureTarget(raw: String) = ValidatedFetchTarget(
        uri = URI(raw),
        url = raw.toHttpUrl(),
        addresses = listOf(InetAddress.getByName("127.0.0.1")),
    )

    private fun withFixtureServer(
        configure: (HttpServer) -> Unit,
        block: (base: String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        configure(server)
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun HttpServer.respond(path: String, status: Int, body: ByteArray, location: String? = null) {
        createContext(path) { exchange ->
            location?.let { exchange.responseHeaders.add("Location", it) }
            exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
    }

    private suspend fun CountDownLatch.awaitOrFail() {
        assertTrue(withContext(Dispatchers.IO) { await(2, TimeUnit.SECONDS) })
    }

    /**
     * Keeps writing until the peer's disconnect surfaces as an [IOException] — or until
     * [DISCONNECT_OBSERVATION_MILLIS] pass. A FIXED byte count is not enough: on a Linux runner
     * the kernel's autotuned send/receive buffers can swallow a couple of megabytes before the
     * cancelled client's RST is processed, so a finite loop may finish without ever throwing
     * (the CI flake pinned by "caller cancellation propagates while waiting for headers and body";
     * `.claude/docs/testing.md` names the same buffer effect for early status rejection). Writing
     * until the deadline instead makes the observation depend on the disconnect, not on buffer
     * sizes; the deadline only bounds a genuinely stuck fixture.
     */
    private fun writeUntilDisconnected(
        output: java.io.OutputStream,
        disconnected: CompletableDeferred<Unit>,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DISCONNECT_OBSERVATION_MILLIS)
        try {
            while (System.nanoTime() < deadline) {
                output.write(ByteArray(8_192))
                output.flush()
            }
        } catch (_: IOException) {
            disconnected.complete(Unit)
        }
    }

    @Test
    fun `a 200 returns the body text`() = withFixtureServer(
        configure = { it.respond("/ok", 200, "kind: Component\nmetadata:\n  name: fetched\n".toByteArray()) },
    ) { base ->
        val fetched = runBlocking { fixtureFetcher().fetch("$base/ok") }
        assertTrue(fetched.content.contains("name: fetched"))
    }

    @Test
    fun `each fetch uses an isolated connection`() {
        val remotePorts = mutableSetOf<Int>()
        withFixtureServer(
            configure = { server ->
                server.createContext("/connection") { exchange ->
                    synchronized(remotePorts) { remotePorts += exchange.remoteAddress.port }
                    exchange.sendResponseHeaders(200, 2)
                    exchange.responseBody.use { it.write("ok".toByteArray()) }
                }
            },
        ) { base ->
            val fetcher = fixtureFetcher()
            runBlocking {
                assertEquals("ok", fetcher.fetch("$base/connection").content)
                assertEquals("ok", fetcher.fetch("$base/connection").content)
            }
        }
        assertEquals(2, remotePorts.size)
    }

    @Test
    fun `fetch bypasses the process proxy selector`() {
        val selections = AtomicInteger()
        val previous = ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> {
                selections.incrementAndGet()
                return listOf(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 1)))
            }

            override fun connectFailed(_uri: URI, _socketAddress: SocketAddress, _failure: IOException) = Unit
        })
        try {
            withFixtureServer(
                configure = { it.respond("/direct", 200, "ok".toByteArray()) },
            ) { base ->
                assertEquals("ok", runBlocking { fixtureFetcher().fetch("$base/direct").content })
            }
            assertEquals(0, selections.get())
        } finally {
            ProxySelector.setDefault(previous)
        }
    }

    @Test
    fun `pinned TLS transport preserves logical hostname SNI and Host and enforces trust`() {
        val logicalHost = "catalog.test"
        val certificate = HeldCertificate.Builder()
            .commonName(logicalHost)
            .addSubjectAlternativeName(logicalHost)
            .build()
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientCertificates = HandshakeCertificates.Builder()
            .addTrustedCertificate(certificate.certificate)
            .build()
        val seenHost = AtomicReference<String>()
        val seenSni = AtomicReference<String>()
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.httpsConfigurator = HttpsConfigurator(serverCertificates.sslContext())
        server.createContext("/tls") { exchange ->
            seenHost.set(exchange.requestHeaders.getFirst("Host"))
            val session = (exchange as HttpsExchange).sslSession as ExtendedSSLSession
            seenSni.set((session.requestedServerNames.single() as SNIHostName).asciiName)
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("ok".toByteArray()) }
        }
        server.start()
        try {
            val url = "https://$logicalHost:${server.address.port}/tls"
            val target = ValidatedFetchTarget(
                uri = URI(url),
                url = url.toHttpUrl(),
                addresses = listOf(InetAddress.getByName("127.0.0.1")),
            )
            val trustedLookups = AtomicInteger()
            val trusted = UrlFetcher(
                targetResolver = {
                    trustedLookups.incrementAndGet()
                    target
                },
                customizeClient = { builder ->
                    builder.sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
                },
            )
            assertEquals("ok", runBlocking { trusted.fetch(url).content })
            assertEquals("$logicalHost:${server.address.port}", seenHost.get())
            assertEquals(logicalHost, seenSni.get())
            assertEquals(1, trustedLookups.get())

            val wrongHostUrl = "https://wrong.test:${server.address.port}/tls"
            val wrongHost = target.copy(uri = URI(wrongHostUrl), url = wrongHostUrl.toHttpUrl())
            assertFailsWith<BadGatewayException> {
                runBlocking {
                    UrlFetcher(
                        targetResolver = { wrongHost },
                        customizeClient = { builder ->
                            builder.sslSocketFactory(
                                clientCertificates.sslSocketFactory(),
                                clientCertificates.trustManager,
                            )
                        },
                    ).fetch(wrongHostUrl)
                }
            }
            assertFailsWith<BadGatewayException> {
                runBlocking { UrlFetcher(targetResolver = { target }).fetch(url) }
            }
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun `validation is inside the fetch deadline and cancellation never starts the request`() {
        val networkCalls = AtomicInteger()
        withFixtureServer(
            configure = { server ->
                server.createContext("/should-not-start") { exchange ->
                    networkCalls.incrementAndGet()
                    exchange.sendResponseHeaders(200, 10)
                    exchange.responseBody.use { it.write("unexpected".toByteArray()) }
                }
            },
        ) { base ->
            val validationStarted = CountDownLatch(2)
            val releaseValidation = CountDownLatch(1)
            val validationFinished = CountDownLatch(2)
            val fetcher = UrlFetcher(
                targetResolver = { raw ->
                    validationStarted.countDown()
                    // Model native DNS that ignores Thread.interrupt().
                    while (releaseValidation.count > 0) {
                        try {
                            releaseValidation.await(20, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            // Native resolvers may remain blocked despite interruption.
                        }
                    }
                    fixtureTarget(raw).also { validationFinished.countDown() }
                },
                timeout = Duration.ofMillis(300),
            )

            try {
                val timeout = assertFailsWith<BadGatewayException> {
                    runBlocking { fetcher.fetch("$base/should-not-start") }
                }
                assertEquals("The URL could not be fetched", timeout.message)

                runBlocking {
                    val cancelled = async { fetcher.fetch("$base/should-not-start") }
                    validationStarted.awaitOrFail()
                    cancelled.cancelAndJoin()
                }
            } finally {
                releaseValidation.countDown()
            }
            assertTrue(validationFinished.await(2, TimeUnit.SECONDS))
            assertEquals(0, networkCalls.get())
        }
    }

    @Test
    fun `a parent coroutine timeout remains cancellation`() {
        val validationStarted = CountDownLatch(1)
        val releaseValidation = CountDownLatch(1)
        val fetcher = UrlFetcher(
            targetResolver = { raw ->
                validationStarted.countDown()
                while (releaseValidation.count > 0) {
                    try {
                        releaseValidation.await(20, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        // Deliberately model an uninterruptible native resolver.
                    }
                }
                fixtureTarget(raw)
            },
            timeout = Duration.ofSeconds(5),
        )

        try {
            assertFailsWith<TimeoutCancellationException> {
                runBlocking {
                    withTimeout(100) { fetcher.fetch("http://127.0.0.1/never") }
                }
            }
            assertTrue(validationStarted.await(2, TimeUnit.SECONDS))
        } finally {
            releaseValidation.countDown()
        }
    }

    @Test
    fun `validation saturation is a 502 and cancelling queued work removes it`() {
        val releaseValidation = CountDownLatch(1)
        val validationStarted = CountDownLatch(1)
        val executor = ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(1),
        )
        val fetcher = UrlFetcher(
            targetResolver = { raw ->
                validationStarted.countDown()
                while (releaseValidation.count > 0) {
                    try {
                        releaseValidation.await(20, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        // Model native DNS that remains in the sole worker after cancellation.
                    }
                }
                fixtureTarget(raw)
            },
            timeout = Duration.ofSeconds(5),
            fetchExecutor = executor,
        )

        try {
            runBlocking {
                val running = async { fetcher.fetch("http://127.0.0.1/running") }
                validationStarted.awaitOrFail()
                val queued = async { fetcher.fetch("http://127.0.0.1/queued-secret") }
                withContext(Dispatchers.IO) {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (executor.queue.size != 1 && System.nanoTime() < deadline) Thread.onSpinWait()
                    assertEquals(1, executor.queue.size)
                }

                val saturated = assertFailsWith<BadGatewayException> {
                    fetcher.fetch("http://127.0.0.1/rejected")
                }
                assertEquals("The URL could not be fetched", saturated.message)

                queued.cancelAndJoin()
                assertTrue(executor.queue.isEmpty())
                running.cancelAndJoin()
            }
        } finally {
            releaseValidation.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `cancellation removes a task queued during submission`() {
        val releaseWorker = CountDownLatch(1)
        val submitted = CountDownLatch(1)
        val allowSubmitReturn = CountDownLatch(1)
        val gate = AtomicBoolean(false)
        val executor = object : ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1),
        ) {
            fun occupyWorker() {
                super.execute { releaseWorker.await() }
            }

            override fun execute(command: Runnable) {
                if (gate.get()) {
                    submitted.countDown()
                    allowSubmitReturn.await()
                }
                super.execute(command)
            }
        }
        executor.occupyWorker()
        gate.set(true)
        val fetcher = UrlFetcher(targetResolver = ::fixtureTarget, fetchExecutor = executor)
        try {
            runBlocking {
                val queued = async(Dispatchers.Default) { fetcher.fetch("http://127.0.0.1/queued") }
                submitted.awaitOrFail()
                queued.cancel()
                assertTrue(executor.queue.isEmpty())
                allowSubmitReturn.countDown()
                queued.cancelAndJoin()
                assertTrue(executor.queue.isEmpty())
            }
        } finally {
            allowSubmitReturn.countDown()
            releaseWorker.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `body work occupies bounded fetch capacity and overload is a 502`() {
        val bodyStarted = CountDownLatch(1)
        val releaseBody = CountDownLatch(1)
        val rejectedCalls = AtomicInteger()
        val executor = ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1),
        )
        withFixtureServer(
            configure = { server ->
                server.createContext("/held") { exchange ->
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { output ->
                        output.write('x'.code)
                        output.flush()
                        bodyStarted.countDown()
                        releaseBody.await()
                    }
                }
                server.respond("/queued", 200, "ok".toByteArray())
                server.createContext("/rejected") { exchange ->
                    rejectedCalls.incrementAndGet()
                    exchange.sendResponseHeaders(200, 2)
                    exchange.responseBody.use { it.write("ok".toByteArray()) }
                }
            },
        ) { base ->
            val fetcher = UrlFetcher(
                targetResolver = ::fixtureTarget,
                timeout = Duration.ofSeconds(5),
                fetchExecutor = executor,
            )
            try {
                runBlocking {
                    val running = async { fetcher.fetch("$base/held") }
                    bodyStarted.awaitOrFail()
                    val queued = async { fetcher.fetch("$base/queued") }
                    withContext(Dispatchers.IO) {
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                        while (executor.queue.size != 1 && System.nanoTime() < deadline) Thread.onSpinWait()
                        assertEquals(1, executor.queue.size)
                    }
                    val failure = assertFailsWith<BadGatewayException> {
                        fetcher.fetch("$base/rejected")
                    }
                    assertEquals("The URL could not be fetched", failure.message)
                    assertEquals(0, rejectedCalls.get())
                    queued.cancelAndJoin()
                    running.cancelAndJoin()
                }
            } finally {
                releaseBody.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `TLS handshake timeout closes the socket`() {
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val handshakeStarted = CountDownLatch(1)
        val socketClosed = CountDownLatch(1)
        val acceptedSocket = AtomicReference<java.net.Socket>()
        val cleanupRequested = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            val accepted = listener.accept()
            acceptedSocket.set(accepted)
            if (cleanupRequested.get()) acceptedSocket.getAndSet(null)?.close()
            accepted.use { socket ->
                val input = socket.getInputStream()
                input.read(ByteArray(1))
                handshakeStarted.countDown()
                try {
                    while (input.read() != -1) {
                        // Wait for cancellation to close the TLS socket.
                    }
                } catch (_: IOException) {
                    // A connection reset is also proof that cancellation closed the exchange.
                } finally {
                    socketClosed.countDown()
                    acceptedSocket.compareAndSet(accepted, null)
                }
            }
        }
        val url = "https://catalog.test:${listener.localPort}/tls-stall"
        val target = ValidatedFetchTarget(
            uri = URI(url),
            url = url.toHttpUrl(),
            addresses = listOf(InetAddress.getByName("127.0.0.1")),
        )
        try {
            val failure = assertFailsWith<BadGatewayException> {
                runBlocking {
                    UrlFetcher(
                        targetResolver = { target },
                        timeout = Duration.ofMillis(300),
                    ).fetch(url)
                }
            }
            assertEquals("The URL could not be fetched", failure.message)
            assertTrue(handshakeStarted.await(2, TimeUnit.SECONDS))
            assertTrue(socketClosed.await(2, TimeUnit.SECONDS))
        } finally {
            cleanupRequested.set(true)
            acceptedSocket.getAndSet(null)?.close()
            listener.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `non-200, redirect, oversize, and unreachable all become 502-grade failures`() =
        withFixtureServer(
            configure = { server ->
                server.respond("/missing", 404, "not here".toByteArray())
                server.respond("/moved", 302, ByteArray(0), location = "https://example.com/final")
                server.respond("/huge", 200, ByteArray(MAX_FETCH_BYTES + 1))
            },
        ) { base ->
            runBlocking {
                assertFailsWith<BadGatewayException> { fixtureFetcher().fetch("$base/missing") }
                val redirect = assertFailsWith<BadGatewayException> { fixtureFetcher().fetch("$base/moved") }
                assertTrue(redirect.message!!.contains("redirects"))
                val oversize = assertFailsWith<BadGatewayException> { fixtureFetcher().fetch("$base/huge") }
                assertTrue(oversize.message!!.contains("1 MB"))
                // A connection-refused IOException (nothing listens on the reserved port 1).
                assertFailsWith<BadGatewayException> { fixtureFetcher().fetch("http://127.0.0.1:1/x") }
            }
        }

    @Test
    fun `a retryable 503 is refused before OkHttp can follow up`() {
        val calls = AtomicInteger()
        withFixtureServer(
            configure = { server ->
                server.createContext("/retryable") { exchange ->
                    val attempt = calls.incrementAndGet()
                    if (attempt == 1) exchange.responseHeaders.add("Retry-After", "0")
                    val status = if (attempt == 1) 503 else 200
                    exchange.sendResponseHeaders(status, 2)
                    exchange.responseBody.use { it.write("ok".toByteArray()) }
                }
            },
        ) { base ->
            val failure = assertFailsWith<BadGatewayException> {
                runBlocking { fixtureFetcher().fetch("$base/retryable") }
            }
            assertEquals("The URL could not be fetched (HTTP 503)", failure.message)
        }
        assertEquals(1, calls.get())
    }

    @Test
    fun `a non-200 response aborts its stalled body`() {
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val responseStarted = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val acceptedSocket = AtomicReference<java.net.Socket>()
        val cleanupRequested = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            val accepted = listener.accept()
            acceptedSocket.set(accepted)
            if (cleanupRequested.get()) acceptedSocket.getAndSet(null)?.close()
            accepted.use { socket ->
                val input = socket.getInputStream()
                var headerTail = 0
                while (headerTail != 0x0D0A0D0A) {
                    val next = input.read()
                    if (next == -1) return@use
                    headerTail = (headerTail shl 8) or next
                }
                socket.getOutputStream().apply {
                    write(
                        ("HTTP/1.1 404 Not Found\r\n" +
                            "Transfer-Encoding: chunked\r\n" +
                            "Connection: keep-alive\r\n\r\n" +
                            "1000\r\nx").toByteArray(),
                    )
                    flush()
                }
                responseStarted.countDown()
                try {
                    while (input.read() != -1) {
                        // The response chunk remains incomplete until the client closes the call.
                    }
                } catch (_: IOException) {
                    // A reset and an orderly EOF both prove the client closed the exchange.
                } finally {
                    disconnected.countDown()
                    acceptedSocket.compareAndSet(accepted, null)
                }
            }
        }
        try {
            runBlocking {
                val failure = assertFailsWith<BadGatewayException> {
                    fixtureFetcher().fetch("http://127.0.0.1:${listener.localPort}/failed-stream")
                }
                assertEquals("The URL could not be fetched (HTTP 404)", failure.message)
                responseStarted.awaitOrFail()
                disconnected.awaitOrFail()
            }
        } finally {
            cleanupRequested.set(true)
            acceptedSocket.getAndSet(null)?.close()
            listener.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `the body cap accepts the exact limit and rejects the next byte`() =
        withFixtureServer(
            configure = { server ->
                server.respond("/exact", 200, ByteArray(MAX_FETCH_BYTES) { 'x'.code.toByte() })
                server.respond("/over", 200, ByteArray(MAX_FETCH_BYTES + 1) { 'x'.code.toByte() })
            },
        ) { base ->
            runBlocking {
                assertEquals(MAX_FETCH_BYTES, fixtureFetcher().fetch("$base/exact").content.length)
                val failure = assertFailsWith<BadGatewayException> { fixtureFetcher().fetch("$base/over") }
                assertEquals("The file is larger than the 1 MB fetch limit", failure.message)
            }
        }

    @Test
    fun `pre-header and stalled-body timeouts release the caller and the fetcher remains reusable`() {
        val headersStarted = CompletableDeferred<Unit>()
        val releaseHeaders = CountDownLatch(1)
        val headersDisconnected = CompletableDeferred<Unit>()
        val bodyStarted = CompletableDeferred<Unit>()
        val releaseBody = CountDownLatch(1)
        val bodyDisconnected = CompletableDeferred<Unit>()
        withFixtureServer(
            configure = { server ->
                server.createContext("/headers") { exchange ->
                    headersStarted.complete(Unit)
                    releaseHeaders.await()
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { writeUntilDisconnected(it, headersDisconnected) }
                }
                server.createContext("/body") { exchange ->
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { output ->
                        output.write("partial".toByteArray())
                        output.flush()
                        bodyStarted.complete(Unit)
                        releaseBody.await()
                        writeUntilDisconnected(output, bodyDisconnected)
                    }
                }
                server.respond("/ok-after-failure", 200, "ok".toByteArray())
            },
        ) { base ->
            val fetcher = fixtureFetcher(Duration.ofMillis(500))
            try {
                runBlocking {
                    // Two disconnect observations ride writeUntilDisconnected's own deadline each.
                    withTimeout(2 * DISCONNECT_OBSERVATION_MILLIS + 5_000) {
                        supervisorScope {
                            val headers = async { fetcher.fetch("$base/headers") }
                            headersStarted.await()
                            assertFailsWith<BadGatewayException> { headers.await() }
                            releaseHeaders.countDown()
                            headersDisconnected.await()

                            val body = async { fetcher.fetch("$base/body") }
                            bodyStarted.await()
                            assertFailsWith<BadGatewayException> { body.await() }
                            releaseBody.countDown()
                            bodyDisconnected.await()
                            assertEquals("ok", fetcher.fetch("$base/ok-after-failure").content)
                        }
                    }
                }
            } finally {
                releaseHeaders.countDown()
                releaseBody.countDown()
            }
        }
    }

    @Test
    fun `caller cancellation propagates while waiting for headers and body`() {
        val headersStarted = CompletableDeferred<Unit>()
        val releaseHeaders = CountDownLatch(1)
        val headersDisconnected = CompletableDeferred<Unit>()
        val bodyStarted = CompletableDeferred<Unit>()
        val releaseBody = CountDownLatch(1)
        val bodyDisconnected = CompletableDeferred<Unit>()
        withFixtureServer(
            configure = { server ->
                server.createContext("/held-headers") { exchange ->
                    headersStarted.complete(Unit)
                    releaseHeaders.await()
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { writeUntilDisconnected(it, headersDisconnected) }
                }
                server.createContext("/held-body") { exchange ->
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { output ->
                        output.write('x'.code)
                        output.flush()
                        bodyStarted.complete(Unit)
                        releaseBody.await()
                        writeUntilDisconnected(output, bodyDisconnected)
                    }
                }
            },
        ) { base ->
            try {
                runBlocking {
                    val fetcher = fixtureFetcher()
                    val headers = async { fetcher.fetch("$base/held-headers") }
                    withTimeout(2_000) { headersStarted.await() }
                    headers.cancel()
                    assertFailsWith<CancellationException> { headers.await() }
                    releaseHeaders.countDown()
                    // The disconnect is observed by the fixture's write loop (writeUntilDisconnected), so the
                    // bound here is that loop's own deadline plus slack — generous by design, never a sleep.
                    withTimeout(DISCONNECT_OBSERVATION_MILLIS + 2_000) { headersDisconnected.await() }

                    val body = async { fetcher.fetch("$base/held-body") }
                    withTimeout(2_000) { bodyStarted.await() }
                    body.cancel()
                    assertFailsWith<CancellationException> { body.await() }
                    releaseBody.countDown()
                    withTimeout(DISCONNECT_OBSERVATION_MILLIS + 2_000) { bodyDisconnected.await() }
                }
            } finally {
                releaseHeaders.countDown()
                releaseBody.countDown()
            }
        }
    }

    @Test
    fun `a truncated response body is a 502-grade failure`() =
        withFixtureServer(
            configure = { server ->
                server.createContext("/truncated") { exchange ->
                    exchange.sendResponseHeaders(200, 12)
                    exchange.responseBody.use { it.write("short".toByteArray()) }
                }
            },
        ) { base ->
            val failure = assertFailsWith<BadGatewayException> {
                runBlocking { fixtureFetcher().fetch("$base/truncated") }
            }
            assertEquals("The URL could not be fetched", failure.message)
        }

    // ---- the route, with the REAL guard chain -------------------------------------------

    @Test
    fun `the fetch route answers a uniform 400 for blocked URLs and audits the attempt`() =
        testApplication {
            usePostgresTestcontainer()
            withAuditCapture { capture ->
                val email = uniqueEmail("urlfetch")
                TestUsers.seed(email = email, password = "pw", role = UserRole.USER)
                val client = authedClient(email, "pw")

                for (url in listOf("http://example.com/x.yaml", "https://127.0.0.1/x.yaml")) {
                    val response = client.postJson("$CATALOG_FILES_PATH/fetch", FetchUrlRequest(url = url))
                    assertEquals(HttpStatusCode.BadRequest, response.status)
                    assertEquals(FETCH_URL_INVALID_DETAIL, response.body<ProblemDetail>().detail)
                }

                val event = capture.awaitEvent {
                    it.message == "catalog_file.fetch_blocked" && it.hasKeyValue("host", "127.0.0.1")
                }
                assertNotNull(event)
            }
        }

    @Test
    fun `the fetch route requires authentication`() = testApplication {
        usePostgresTestcontainer()
        val response = jsonClient().postJson("$CATALOG_FILES_PATH/fetch", FetchUrlRequest(url = "https://example.com/catalog-info.yaml"))
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `the fetch route returns the fetched text and maps upstream failures and timeout to 502`() {
        val slowStarted = CountDownLatch(1)
        val releaseSlow = CountDownLatch(1)
        withFixtureServer(
            configure = { server ->
                server.respond("/ok", 200, "kind: Component\nmetadata:\n  name: fetched\n".toByteArray())
                server.respond("/missing", 404, "not here".toByteArray())
                server.createContext("/slow") { exchange ->
                    slowStarted.countDown()
                    releaseSlow.await()
                    exchange.close()
                }
            },
        ) { base ->
            try {
                testApplication {
                    configureApp()
                    // The test seam: a lenient-validator fetcher so the ROUTE can reach the
                    // 127.0.0.1 fixture; production wiring never sets this attribute.
                    application {
                        attributes.put(UrlFetcherKey, fixtureFetcher(Duration.ofMillis(500)))
                    }
                    startApplication()
                    val client = seededClient("fetchroute")

                    withAuditCapture { capture ->
                        val ok = client.postJson("$CATALOG_FILES_PATH/fetch", FetchUrlRequest(url = "$base/ok"))
                        assertEquals(HttpStatusCode.OK, ok.status)
                        assertTrue(ok.body<FetchUrlResponse>().content.contains("name: fetched"))
                        // A successful outbound fetch leaves its own trail — scheme/host only,
                        // never the full URL (it may embed query-string tokens).
                        val fetched = capture.events.firstOrNull { it.message == "catalog_file.fetched" }
                        assertNotNull(fetched)
                        assertTrue(fetched.hasKeyValue("host", "127.0.0.1"))
                    }

                    withAuditCapture { capture ->
                        val bad = client.postJson("$CATALOG_FILES_PATH/fetch", FetchUrlRequest(url = "$base/missing"))
                        assertEquals(HttpStatusCode.BadGateway, bad.status)
                        assertTrue(bad.body<ProblemDetail>().detail!!.contains("HTTP 404"))
                        val failed = assertNotNull(capture.events.singleOrNull { it.message == "catalog_file.fetch_failed" })
                        assertTrue(failed.hasKeyValue("scheme", "http") && failed.hasKeyValue("host", "127.0.0.1"))
                        assertTrue(
                            failed.keyValuePairs.none { "missing" in "${it.value}" },
                            "never the address: ${failed.keyValuePairs}",
                        )
                    }

                    val timedOut = client.postJson("$CATALOG_FILES_PATH/fetch", FetchUrlRequest(url = "$base/slow"))
                    assertTrue(slowStarted.await(2, TimeUnit.SECONDS))
                    assertEquals(HttpStatusCode.BadGateway, timedOut.status)
                    assertEquals("The URL could not be fetched", timedOut.body<ProblemDetail>().detail)
                }
            } finally {
                releaseSlow.countDown()
            }
        }
    }

    // ---- the entity twin, POST /api/v1/entities/fetch (2.9.0) --------------------------------

    @Test
    fun `the entity fetch route returns the fetched text and audits it, and maps a missing upstream to 502`() =
        withFixtureServer(
            configure = { server ->
                server.respond("/ok", 200, "{\"blueprint\":\"bp\",\"identifier\":\"e1\",\"title\":\"T\"}".toByteArray())
                server.respond("/missing", 404, "not here".toByteArray())
            },
        ) { base ->
            testApplication {
                configureApp()
                // The test seam: a lenient-validator fetcher so the ROUTE can reach the
                // 127.0.0.1 fixture; production wiring never sets this attribute.
                application {
                    attributes.put(UrlFetcherKey, fixtureFetcher(Duration.ofMillis(500)))
                }
                startApplication()
                val client = seededClient("entityfetchroute")

                withAuditCapture { capture ->
                    val ok = client.postJson("/api/v1/entities/fetch", FetchUrlRequest(url = "$base/ok"))
                    assertEquals(HttpStatusCode.OK, ok.status)
                    assertTrue(ok.body<FetchUrlResponse>().content.contains("\"identifier\":\"e1\""))
                    // A successful outbound fetch leaves its own trail — scheme/host only, never
                    // the full URL (it may embed query-string tokens).
                    val fetched = capture.events.firstOrNull { it.message == "entity.fetched" }
                    assertNotNull(fetched)
                    assertTrue(fetched.hasKeyValue("host", "127.0.0.1"))
                }

                withAuditCapture { capture ->
                    val bad = client.postJson("/api/v1/entities/fetch", FetchUrlRequest(url = "$base/missing"))
                    assertEquals(HttpStatusCode.BadGateway, bad.status)
                    assertTrue(bad.body<ProblemDetail>().detail!!.contains("HTTP 404"))
                    val failed = assertNotNull(capture.events.singleOrNull { it.message == "entity.fetch_failed" })
                    assertTrue(failed.hasKeyValue("scheme", "http") && failed.hasKeyValue("host", "127.0.0.1"))
                    assertTrue(failed.keyValuePairs.none { "missing" in "${it.value}" }, "never the address: ${failed.keyValuePairs}")
                }
            }
        }

    @Test
    fun `the entity fetch route answers a uniform 400 for a blocked URL and audits the attempt`() = testApplication {
        usePostgresTestcontainer()
        withAuditCapture { capture ->
            val email = uniqueEmail("entityurlfetch")
            TestUsers.seed(email = email, password = "pw", role = UserRole.USER)
            val client = authedClient(email, "pw")

            val response = client.postJson("/api/v1/entities/fetch", FetchUrlRequest(url = "https://127.0.0.1/x.yaml"))
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(FETCH_URL_INVALID_DETAIL, response.body<ProblemDetail>().detail)

            val event = capture.awaitEvent { it.message == "entity.fetch_blocked" && it.hasKeyValue("host", "127.0.0.1") }
            assertNotNull(event)
        }
    }

    // ---- the blueprint twin, POST /api/v1/blueprints/fetch (2.10.0) --------------------------

    @Test
    fun `the blueprint fetch route returns the fetched text and audits it, and maps a missing upstream to 502`() =
        withFixtureServer(
            configure = { server ->
                server.respond("/ok", 200, "{\"identifier\":\"bp1\",\"title\":\"T\"}".toByteArray())
                server.respond("/missing", 404, "not here".toByteArray())
            },
        ) { base ->
            testApplication {
                configureApp()
                // The test seam: a lenient-validator fetcher so the ROUTE can reach the
                // 127.0.0.1 fixture; production wiring never sets this attribute.
                application {
                    attributes.put(UrlFetcherKey, fixtureFetcher(Duration.ofMillis(500)))
                }
                startApplication()
                val client = seededClient("blueprintfetchroute", UserRole.ADMIN)

                withAuditCapture { capture ->
                    val ok = client.postJson("/api/v1/blueprints/fetch", FetchUrlRequest(url = "$base/ok"))
                    assertEquals(HttpStatusCode.OK, ok.status)
                    assertTrue(ok.body<FetchUrlResponse>().content.contains("\"identifier\":\"bp1\""))
                    // A successful outbound fetch leaves its own trail — scheme/host only, never
                    // the full URL (it may embed query-string tokens).
                    val fetched = capture.events.firstOrNull { it.message == "blueprint.fetched" }
                    assertNotNull(fetched)
                    assertTrue(fetched.hasKeyValue("host", "127.0.0.1"))
                }

                withAuditCapture { capture ->
                    val bad = client.postJson("/api/v1/blueprints/fetch", FetchUrlRequest(url = "$base/missing"))
                    assertEquals(HttpStatusCode.BadGateway, bad.status)
                    assertTrue(bad.body<ProblemDetail>().detail!!.contains("HTTP 404"))
                    val failed = assertNotNull(capture.events.singleOrNull { it.message == "blueprint.fetch_failed" })
                    assertTrue(failed.hasKeyValue("scheme", "http") && failed.hasKeyValue("host", "127.0.0.1"))
                    assertTrue(failed.keyValuePairs.none { "missing" in "${it.value}" }, "never the address: ${failed.keyValuePairs}")
                }
            }
        }

    @Test
    fun `the blueprint fetch route answers a uniform 400 for a blocked URL and audits the attempt`() = testApplication {
        usePostgresTestcontainer()
        withAuditCapture { capture ->
            val client = seededClient("blueprinturlfetch", UserRole.ADMIN)

            val response = client.postJson("/api/v1/blueprints/fetch", FetchUrlRequest(url = "https://127.0.0.1/x.json"))
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(FETCH_URL_INVALID_DETAIL, response.body<ProblemDetail>().detail)

            val event = capture.awaitEvent { it.message == "blueprint.fetch_blocked" && it.hasKeyValue("host", "127.0.0.1") }
            assertNotNull(event)
        }
    }

    @Test
    fun `the blueprint fetch route is ADMIN-only, guarded before any fetch`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("blueprintfetchuser")
        TestUsers.seed(email = email, password = "pw", role = UserRole.USER)
        val client = authedClient(email, "pw")

        // A URL that would otherwise succeed if the fetch ever ran (loopback is always
        // blocked anyway, but the point is 403 wins BEFORE the fetcher is ever consulted).
        val response = client.postJson("/api/v1/blueprints/fetch", FetchUrlRequest(url = "https://example.com/bp.json"))
        assertEquals(HttpStatusCode.Forbidden, response.status)
    }

    @Test
    fun `poolStats reports the fetch pool's busy workers, queued fetches and fixed bounds`() {
        val release = CountDownLatch(1)
        val busy = CountDownLatch(1)
        val executor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(3))
        val fetcher = UrlFetcher(fetchExecutor = executor)
        try {
            val idle = fetcher.poolStats()
            assertEquals(listOf(0, 0, 1, 3), listOf(idle.active, idle.queued, idle.workers, idle.queueCapacity))
            executor.execute {
                busy.countDown()
                release.await()
            }
            assertTrue(busy.await(2, TimeUnit.SECONDS))
            executor.execute { }
            val loaded = fetcher.poolStats()
            assertEquals(listOf(1, 1, 1, 3), listOf(loaded.active, loaded.queued, loaded.workers, loaded.queueCapacity))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `the default fetcher reads the production url-fetch pool`() {
        val stats = UrlFetcher().poolStats()
        assertEquals(FETCH_WORKERS, stats.workers)
        assertEquals(FETCH_QUEUE_CAPACITY, stats.queueCapacity)
    }
}
