package ch.nokillswit

import ch.nokillswit.auth.LoginRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.http.encodedPath
import io.ktor.http.contentType
import io.ktor.server.netty.EngineMain
import io.ktor.server.testing.testApplication
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Ktor's router drops empty segments and percent-decodes each segment, so `//api/v1/x` and `/api/v1/%78` ARE `/api/v1/x`; any
 * decision keyed on the RAW path string (`plugins/RequestPath.kt` `normalizedPath` is the one fix) was skipped for them. One test per
 * site that keyed on a path: the negative-id 400, the two `no-store` interceptors (the SSO callback's rate-limit answer shares the helper
 * and is not pinned separately) and the CSP.
 */
class NormalizedPathTest {

    private suspend fun HttpClient.fetch(encodedPath: String): HttpResponse =
        get {
            url { protocol = URLProtocol.HTTP; host = "localhost"; this.encodedPath = encodedPath }
        }

    private suspend fun HttpClient.send(
        method: io.ktor.http.HttpMethod,
        encodedPath: String,
        body: String? = null,
    ): HttpResponse = request {
        this.method = method
        url { protocol = URLProtocol.HTTP; host = "localhost"; this.encodedPath = encodedPath }
        if (body != null) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
    }

    @Test
    fun `the negative-id 400 covers a double-slash and a percent-encoded path`() = testApplication {
        usePostgresTestcontainer()
        val client = createClient { }
        for (path in listOf(
            "/api/v1/users/-1/password",
            "//api/v1/users/-1/password",
            "/api//v1/users/-1/password",
            "/api/v1/users/%2D1/password",
            "/%61pi/v1/users/-1/password",
        )) {
            val response = client.send(io.ktor.http.HttpMethod.Put, path, """{"password":"whatever-works"}""")
            assertEquals(HttpStatusCode.BadRequest, response.status, path)
            assertContains(response.bodyAsText(), "non-negative", message = path)
        }
    }

    @Test
    fun `a malformed escape in the path is never a 500 and never an ERROR log line, signed out`() {
        // The ktor client refuses to BUILD a request with a lone `%`, so the request line is written by hand against the real
        // Netty engine (the RawForwardedForLinesTest technique).
        val server = EngineMain.createServer(
            arrayOf(
                "-port=0",
                "-P:ktor.development=true",
                "-P:postgres.jdbcUrl=${PostgresTestSupport.jdbcUrl}",
                "-P:postgres.r2dbcUrl=${PostgresTestSupport.r2dbcUrl}",
                "-P:postgres.user=${PostgresTestSupport.user}",
                "-P:postgres.password=${PostgresTestSupport.password}",
                "-P:security.csrf.enabled=false",
            ),
        )
        val capture = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            server.start(wait = false)
            val port = runBlocking { server.engine.resolvedConnectors().first().port }
            for (target in listOf(
                "/api/v1/entities/%25",
                "/api/v1/entities/%",
                "/api/v1/entities/%zz",
                "/api/v1/users/%25/password",
                "//api/v1/entities/%25%25",
                "/api/v1/entities/%2",
            )) {
                val status = Socket("127.0.0.1", port).use { socket ->
                    socket.soTimeout = 10_000
                    socket.getOutputStream().write(
                        "GET $target HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII),
                    )
                    socket.getOutputStream().flush()
                    BufferedReader(InputStreamReader(socket.getInputStream())).readLine()?.split(" ")?.get(1)?.toInt()
                }
                assertTrue(status != null && status < 500, "$target: $status")
            }
            val errors = capture.events.filter { it.level.isGreaterOrEqual(ch.qos.logback.classic.Level.ERROR) }
            assertTrue(errors.isEmpty(), "ERROR lines: ${errors.map { it.formattedMessage }}")
        } finally {
            capture.detach()
            server.stop(100, 1000)
        }
    }

    @Test
    fun `password reset and the SSO sign-in options are never cached on a non-canonical path`() = testApplication {
        usePostgresTestcontainer()
        val client = createClient { }
        val resetPaths = listOf(
            "/api/v1/password-reset",
            "//api/v1/password-reset",
            "/api/v1/%70assword-reset",
            "/api/v1/password-reset/confirm",
            "//api/v1/password-reset//confirm",
        )
        for (path in resetPaths) {
            val response = client.send(io.ktor.http.HttpMethod.Post, path, """{"email":"nobody@test"}""")
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl], path)
        }
        for (path in listOf("/api/v1/login/options", "//api/v1/login/options", "/api/v1/login/%6Fptions", "/api/v1//login/options")) {
            val response = client.fetch(path)
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl], path)
        }
    }

    @Test
    fun `the answers that can carry session tokens are never cached, refusals included`() = testApplication {
        usePostgresTestcontainer()
        val client = createClient { }
        for (path in listOf("/api/v1/login", "//api/v1/login", "/api/v1/login/mfa", "/api/v1/refresh", "/api/v1/%72efresh")) {
            val response = client.send(io.ktor.http.HttpMethod.Post, path, "{}")
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl], path)
        }
        val email = uniqueEmail("nostore")
        TestUsers.seed(email = email, password = "pw")
        val signedIn = jsonClient().postJson("/api/v1/login", LoginRequest(email, "pw"))
        assertEquals(HttpStatusCode.OK, signedIn.status)
        assertEquals("no-store", signedIn.headers[HttpHeaders.CacheControl])
    }

    @Test
    fun `the strict CSP covers every path but the exact Swagger ones`() = testApplication {
        usePostgresTestcontainer() // development mode: Swagger is served
        val client = createClient { }
        // The SPA's catch-all answers these with the app shell, so they carry the strict policy.
        for (path in listOf("/openapi-x", "/openapix", "//openapi-x", "/%6Fpenapix", "/openapi%2Dx", "/openapi/x", "/openapi%2Fx")) {
            assertNotNull(client.fetch(path).headers["Content-Security-Policy"], path)
        }
        // The exact Swagger paths stay exempt (the UI bootstraps with inline script/style), in canonical or odd spellings.
        for (path in listOf("/openapi", "//openapi", "/%6Fpenapi", "/openapi/documentation.yaml")) {
            assertNull(client.fetch(path).headers["Content-Security-Policy"], path)
        }
    }

    @Test
    fun `with Swagger off nothing is exempt from the CSP`() = testApplication {
        configureApp("http.exposeOpenApi" to "false")
        startApplication()
        val client = createClient { }
        for (path in listOf("/openapi", "/openapi/documentation.yaml", "//openapi/x")) {
            assertNotNull(client.fetch(path).headers["Content-Security-Policy"], path)
        }
    }
}
