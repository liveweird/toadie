package ch.nokillswit

import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The per-user attestation bucket (2.40.0, `conformance.attestationsPerMinute`): the (N+1)th POST in a minute is a `429` with
 * `Retry-After`,
 * another user is not affected, the history read is never limited, and a `401` still beats a `429`. The bucket is a route interceptor
 * after `authenticate`, so it answers BEFORE the disabled `404` and the `400`s and counts every POST of the caller. Limit 2 here.
 */
class ConformanceAttestationRateLimitTest {
    private suspend fun ApplicationTestBuilder.limitedApp(perMinute: Int = 2) {
        configureApp(
            "integration.enabled" to "true",
            "conformance.enabled" to "true",
            "conformance.attestationsPerMinute" to perMinute.toString(),
        )
        startApplication()
    }

    private val body = buildJsonObject {
        put("verdict", "PASS")
        put("note", "Reviewed")
    }.toString()

    private suspend fun io.ktor.client.HttpClient.attest(path: String, json: String = body): HttpResponse = post(path) {
        contentType(ContentType.Application.Json)
        setBody(json)
    }

    @Test
    fun `the third POST in a minute is a 429 with Retry-After, another user is unaffected, the GET never is, and a 401 beats it`() =
        testApplication {
            limitedApp()
            val alice = seededClient("cf-rl-alice", UserRole.USER)
            val bob = seededClient("cf-rl-bob", UserRole.USER)
            // The entity does not exist: every answer is a 404, which is exactly the point — refused requests count too.
            val path = "/api/v1/entities/2000000000/conformance/${uniqueRuleKey()}/attestations"

            assertEquals(HttpStatusCode.NotFound, alice.attest(path).status)
            assertEquals(HttpStatusCode.NotFound, alice.attest(path).status)
            val limited = alice.attest(path)
            assertEquals(HttpStatusCode.TooManyRequests, limited.status)
            val seconds = assertNotNull(limited.headers[HttpHeaders.RetryAfter], "Retry-After").toInt()
            assertTrue(seconds in 1..60, "Retry-After was $seconds")
            assertEquals("Rate limit exceeded — retry later", limited.body<ProblemDetail>().detail)

            // The bucket runs before the 400s: a malformed body is counted and, over the limit, still a 429.
            assertEquals(HttpStatusCode.TooManyRequests, alice.attest(path, "{").status)

            // Another user has their own bucket.
            assertEquals(HttpStatusCode.NotFound, bob.attest(path).status)
            assertEquals(HttpStatusCode.NotFound, bob.attest(path).status)
            assertEquals(HttpStatusCode.TooManyRequests, bob.attest(path).status)

            // The history read is never limited, for the user whose write bucket is empty.
            repeat(6) { assertEquals(HttpStatusCode.NotFound, alice.get(path).status) }

            // Signed out: 401 every time, never a 429, however often it is tried.
            repeat(5) { assertEquals(HttpStatusCode.Unauthorized, jsonClient().attest(path).status) }
        }

    @Test
    fun `a limit of 30 per minute never throttles a handful of attestations`() = testApplication {
        limitedApp(perMinute = 30)
        val user = seededClient("cf-rl-ok", UserRole.USER)
        val path = "/api/v1/entities/2000000000/conformance/${uniqueRuleKey()}/attestations"
        repeat(10) { assertEquals(HttpStatusCode.NotFound, user.attest(path).status) }
    }
}
