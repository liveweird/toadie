package ch.nokillswit

import ch.nokillswit.auth.sso.SsoExchangeRequest
import io.ktor.client.HttpClient
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.netty.EngineMain
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.net.Socket
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A malformed percent-escape a client sends in a query string or a cookie is the client's doing (2.43.0): a fixed-text `400` or the
 * route's own refusal, never a `500` and never an ERROR line carrying the raw input. Ktor decodes both lazily, wherever a handler first
 * reads them, so the mapping is one `URLDecodeException` handler in `plugins/ErrorHandling.kt`; the SSO attempt cookie is read RAW
 * (`auth/sso/SsoRoutes.kt`, reported by Hammurabi's audit of its port).
 */
class MalformedEscapeTest {
    // Netty's own start-up noise (the macOS native DNS resolver it cannot load) is not a request's ERROR line.
    private fun errorLines(capture: LogCapture) =
        capture.events
            .filter { it.level.isGreaterOrEqual(ch.qos.logback.classic.Level.ERROR) && !it.loggerName.startsWith("io.netty") }
            .map { it.formattedMessage }

    /**
     * A client WITHOUT the OpenAPI conformance plugin: the plugin's request validator reads the cookies itself. (A malformed QUERY
     * cannot go through any Ktor client: building the request decodes its parameters and throws before anything is sent — hence the
     * raw-socket test below.)
     */
    private fun ApplicationTestBuilder.rawClient(): HttpClient = createClient {
        followRedirects = false
        install(ContentNegotiation) { json() }
    }

    @Test
    fun `a malformed SSO attempt cookie is refused like any foreign one, never a 500`() = testApplication {
        StubIdp().use { stub ->
            ssoApp(stub)
            val browser = rawClient()
            val capture = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            try {
                for (cookie in listOf("%", "%zz", "abc%2")) {
                    val callback = browser.get("$CALLBACK?code=c&state=s") { header(HttpHeaders.Cookie, "$COOKIE=$cookie") }
                    assertEquals(HttpStatusCode.Found, callback.status, "callback, cookie $cookie")
                    assertTrue(callback.headers[HttpHeaders.Location].orEmpty().startsWith("/login#sso_error="))
                    val exchange = browser.post(EXCHANGE) {
                        contentType(ContentType.Application.Json)
                        setBody(SsoExchangeRequest("x".repeat(8)))
                        header(HttpHeaders.Cookie, "$COOKIE=$cookie")
                    }
                    assertEquals(HttpStatusCode.Unauthorized, exchange.status, "exchange, cookie $cookie")
                }
                assertEquals(emptyList(), errorLines(capture))
            } finally {
                capture.detach()
            }
        }
    }

    @Test
    fun `a malformed escape in a query string is a fixed 400, signed in or out, never a 500 or an ERROR line`() {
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
            val email = uniqueEmail("esc-query")
            runBlocking { TestUsers.seed(email = email, password = "pw") }
            val token = login(port, email)
            val targets = listOf(
                "/api/v1/entities?q=%zz",
                "/api/v1/entities?q=%",
                "/api/v1/entities?q=a%2",
                "/api/v1/entities/graph?query=%zz",
                "/api/v1/files?name=%zz",
                "/api/v1/users?page=%zz",
            )
            for (target in targets) {
                val anonymous = rawGet(port, target, bearer = null)
                assertTrue(anonymous.first < 500, "anonymous $target: ${anonymous.first}")
                val signedIn = rawGet(port, target, bearer = token)
                assertTrue(signedIn.first < 500, "signed in $target: ${signedIn.first}")
                assertTrue("%zz" !in signedIn.second, "no raw input echoed: $target")
            }
            // Ktor decodes the query when the route first reads it and answers its own fixed-text 400 for a malformed one; the
            // URLDecodeException mapping in ErrorHandling is the net for any other lazy decode. Either way: no input echoed.
            val list = rawGet(port, "/api/v1/entities?q=%zz", bearer = token)
            assertEquals(HttpStatusCode.BadRequest.value, list.first)
            assertTrue("%zz" !in list.second, list.second)
            assertEquals(emptyList(), errorLines(capture))
        } finally {
            capture.detach()
            server.stop(100, 1000)
        }
    }

    private fun login(port: Int, email: String): String {
        val response = java.net.http.HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""{"email":"$email","password":"pw"}"""))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(200, response.statusCode(), response.body())
        return Regex("\"token\"\\s*:\\s*\"([^\"]+)\"").find(response.body())!!.groupValues[1]
    }

    /** The status and body of a GET whose request line is written by hand: no client would send a lone `%`. */
    private fun rawGet(port: Int, target: String, bearer: String?): Pair<Int, String> =
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 10_000
            val auth = bearer?.let { "Authorization: Bearer $it\r\n" }.orEmpty()
            socket.getOutputStream().write(
                "GET $target HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n${auth}Connection: close\r\n\r\n".toByteArray(Charsets.US_ASCII),
            )
            socket.getOutputStream().flush()
            val text = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            text.lineSequence().first().split(" ")[1].toInt() to text.substringAfter("\r\n\r\n")
        }
}
