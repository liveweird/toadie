package ch.nokillswit

import ch.nokillswit.plugins.MAX_REQUEST_BODY_BYTES
import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.integration.IntegrationScope
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The global body ceiling counts DECODED bytes (2.42.2): `Compression` decodes `Content-Encoding` request bodies, and a
 * gzip body of a few KiB can inflate far past `RequestBodyLimit`'s 10 MiB. `plugins/Http.kt` bounds the decoded size with
 * Compression's own `maxDecodedContentLength`; these tests pin it on a public route and an authenticated one, with
 * bodies that are tiny on the wire.
 */
class RequestDecompressionTest {

    @Test
    fun `a gzip body that inflates past the ceiling is a 413 on the public login route`() = testApplication {
        usePostgresTestcontainer()
        val client = createClient { }
        val compressed = gzipOfInflatedJson(MAX_REQUEST_BODY_BYTES + 1)
        assertTrue(compressed.size < 64 * 1024, "the fixture must be tiny on the wire (was ${compressed.size})")
        val response = client.postGzip("/api/v1/login", compressed)
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status, response.bodyAsText())
        assertContains(response.bodyAsText(), "size limit")
    }

    @Test
    fun `a gzip body that inflates past the ceiling is a 413 on an authenticated JSON route`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("gzipcap")
        TestUsers.seed(email = email, password = "pw")
        val token = jsonClient().login(email, "pw").body<LoginResponse>().token
        val raw = createClient { }
        val compressed = gzipOfInflatedJson(MAX_REQUEST_BODY_BYTES + 1)
        val response = raw.postGzip(CATALOG_FILES_PATH, compressed, token)
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status, response.bodyAsText())
        assertContains(response.bodyAsText(), "size limit")
    }

    @Test
    fun `a gzip body within the ceiling is still decoded and reaches the route`() = testApplication {
        usePostgresTestcontainer()
        val raw = createClient { }
        // A real login body padded with 1 MiB of JSON whitespace: decoded and parsed (an unknown account is the route's
        // uniform 401), so the cap changed no behaviour below the ceiling.
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gzip ->
            gzip.write("""{"email":"${uniqueEmail("nobody")}","password":"pw"}""".toByteArray())
            gzip.write(ByteArray(1024 * 1024) { ' '.code.toByte() })
        }
        assertEquals(HttpStatusCode.Unauthorized, raw.postGzip("/api/v1/login", out.toByteArray()).status)
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private val loginBody = """{"email":"nobody@test","password":"pw"}""".toByteArray()

    @Test
    fun `a chained Content-Encoding is refused, so the inner stage cannot inflate unbounded`() = testApplication {
        usePostgresTestcontainer()
        val client = createClient { }
        val twice = gzip(gzip(loginBody))
        val response = client.postGzip("/api/v1/login", twice, encoding = "gzip, gzip")
        assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
    }

    @Test
    fun `a deflate body is capped at the same ceiling`() = testApplication {
        usePostgresTestcontainer()
        val client = createClient { }
        val out = ByteArrayOutputStream()
        // Raw deflate (what Ktor's `deflate` decoder reads); the zlib wrapper is tried below if the decoder rejects this form.
        java.util.zip.DeflaterOutputStream(out, java.util.zip.Deflater(java.util.zip.Deflater.DEFAULT_COMPRESSION, true)).use { deflate ->
            deflate.write("""{"x":"""".toByteArray())
            repeat(11 * 16) { deflate.write(ByteArray(64 * 1024) { ' '.code.toByte() }) }
            deflate.write("\"}".toByteArray())
        }
        val response = client.postGzip("/api/v1/login", out.toByteArray(), encoding = "deflate")
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status, response.bodyAsText())
    }

    @Test
    fun `a truncated or invalid Content-Encoding stream is the fixed 400, never a 500 or a class name`() = testApplication {
        usePostgresTestcontainer()
        val client = createClient { }
        val whole = gzip(loginBody)
        val truncated = whole.copyOf(whole.size - 12)
        val notGzip = "this is not a gzip stream at all".toByteArray()
        val email = uniqueEmail("badenc")
        TestUsers.seed(email = email, password = "pw")
        val token = jsonClient().login(email, "pw").body<LoginResponse>().token
        for ((label, body) in listOf("truncated" to truncated, "not gzip" to notGzip, "empty" to ByteArray(0))) {
            for (path in listOf("/api/v1/login", "/api/v1/entities", CATALOG_FILES_PATH)) {
                val response = client.postGzip(path, body, token = if (path == "/api/v1/login") null else token)
                val text = response.bodyAsText()
                assertEquals(HttpStatusCode.BadRequest, response.status, "$label $path: $text")
                assertTrue(!text.contains("ch.nokillswit"), "$label $path leaks a class name: $text")
            }
        }
    }

    @Test
    fun `a gzip integration body is refused so the scanned bytes are the parsed bytes`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        TestRefTargets.ensure()
        val owner = TestUsers.seed(uniqueEmail("int-gzip"), "pw")
        val (_, key) = TestIntegrationClients.service.create("Gzip probe", owner)
        val client = createClient { }
        val mcp = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""".toByteArray()
        suspend fun call(path: String, body: ByteArray, encoding: String?) = client.post(path) {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            header(HttpHeaders.Authorization, "Bearer $key")
            encoding?.let { header(HttpHeaders.ContentEncoding, it) }
            setBody(body)
        }
        assertEquals(HttpStatusCode.BadRequest, call("/integration/mcp", gzip(mcp), "gzip").status)
        val graphql = gzip("""{"query":"{ __typename }"}""".toByteArray())
        assertEquals(HttpStatusCode.BadRequest, call("/integration/graphql", graphql, "gzip").status)
        // Authentication still comes first, and an uncompressed (or explicit identity) body is untouched.
        assertEquals(HttpStatusCode.OK, call("/integration/mcp", mcp, null).status)
        assertEquals(HttpStatusCode.OK, call("/integration/mcp", mcp, "identity").status)
    }

    @Test
    fun `a wrong-scope key with a gzip body still gets the 403 and its audit event, before the encoding 400`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        TestRefTargets.ensure()
        val owner = TestUsers.seed(uniqueEmail("int-gzip-scope"), "pw")
        val (_, reportKey) = TestIntegrationClients.service.create("Wrong scope probe", owner, IntegrationScope.REPORT, listOf("probe"))
        val client = createClient { }
        withAuditCapture { capture ->
            for (path in listOf("/integration/mcp", "/integration/graphql")) {
                val response = client.post(path) {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Accept, "application/json, text/event-stream")
                    header(HttpHeaders.Authorization, "Bearer $reportKey")
                    header(HttpHeaders.ContentEncoding, "gzip")
                    setBody(gzip("""{"query":"{ __typename }"}""".toByteArray()))
                }
                assertEquals(HttpStatusCode.Forbidden, response.status, "$path ${response.bodyAsText()}")
            }
            assertNotNull(capture.awaitEvent { it.message == "integration.scope_denied" })
        }
    }

    private suspend fun HttpClient.postGzip(
        path: String,
        compressed: ByteArray,
        token: String? = null,
        encoding: String = "gzip",
    ): HttpResponse =
        post(path) {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.ContentEncoding, encoding)
            if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
            setBody(compressed)
        }

    /** A syntactically valid JSON object `{"x":"<spaces>"}` whose UTF-8 length is [inflatedBytes], gzipped. */
    private fun gzipOfInflatedJson(inflatedBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gzip ->
            gzip.write("""{"x":"""".toByteArray())
            val chunk = ByteArray(64 * 1024) { ' '.code.toByte() }
            var remaining = inflatedBytes - 8
            while (remaining > 0) {
                val n = minOf(remaining, chunk.size.toLong()).toInt()
                gzip.write(chunk, 0, n)
                remaining -= n
            }
            gzip.write("\"}".toByteArray())
        }
        return out.toByteArray()
    }
}
