package ch.nokillswit

import ch.nokillswit.auth.heavyReadRateLimit
import ch.nokillswit.auth.integrationRateLimit
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The per-IP login rate limit (Ktor RateLimit in auth/RateLimits.kt): exhausting the bucket
 * answers 429 — and StatusPages dresses the plugin's bodiless rejection in the same RFC 7807
 * problem body every other error carries.
 */
class RateLimitResponseTest {

    @Test
    fun `exhausting the login bucket answers a 429 problem body`() = testApplication {
        configureApp("security.rateLimit.loginPerMinute" to "3")
        startApplication()
        val client = jsonClient()

        repeat(3) {
            client.login(uniqueEmail("bucket"), "whatever")
        }
        val throttled = client.login(uniqueEmail("bucket"), "whatever")

        assertEquals(HttpStatusCode.TooManyRequests, throttled.status)
        assertTrue(
            throttled.headers["Content-Type"]?.startsWith("application/problem+json") == true,
            "the RateLimit plugin's bodiless 429 must be dressed as problem+json",
        )
        assertContains(throttled.bodyAsText(), "Rate limit exceeded")
        assertEquals("no-store", throttled.headers["Cache-Control"], "a refusal before the handler is covered too")
    }

    @Test
    fun `exhausting the integration bucket answers a 429 problem body before authentication`() = testApplication {
        configureApp("integration.enabled" to "true", "security.rateLimit.integrationPerMinute" to "3")
        startApplication()
        val client = jsonClient()

        repeat(3) {
            assertEquals(HttpStatusCode.Unauthorized, client.post("/integration/graphql").status)
        }
        val throttled = client.post("/integration/graphql")

        assertEquals(HttpStatusCode.TooManyRequests, throttled.status)
        assertTrue(
            throttled.headers["Content-Type"]?.startsWith("application/problem+json") == true,
            "the RateLimit plugin's bodiless 429 must be dressed as problem+json",
        )
        assertContains(throttled.bodyAsText(), "Rate limit exceeded")
    }

    @Test
    fun `exhausting the per-user telemetry bucket answers a 429 problem body`() = testApplication {
        configureApp()
        startApplication()
        val admin = seededClient("telemetry-429", ch.nokillswit.users.UserRole.ADMIN)

        repeat(30) {
            assertEquals(HttpStatusCode.OK, admin.get("/api/v1/telemetry/current").status)
        }
        val throttled = admin.get("/api/v1/telemetry/current")

        assertEquals(HttpStatusCode.TooManyRequests, throttled.status)
        assertTrue(
            throttled.headers["Content-Type"]?.startsWith("application/problem+json") == true,
            "the RateLimit plugin's bodiless 429 must be dressed as problem+json",
        )
        assertContains(throttled.bodyAsText(), "Rate limit exceeded")
    }

    @Test
    fun `the whole-workspace reads share one bucket per user, and the other reads stay off it`() = testApplication {
        configureApp("security.rateLimit.heavyReadsPerMinute" to "6")
        startApplication()
        val reader = seededClient("heavy-429")
        val other = seededClient("heavy-other")
        val heavy = listOf(
            "/api/v1/entities/graph", "/api/v1/entities/errors", "/api/v1/files/graph", "/api/v1/files/errors", "/api/v1/files/export",
            "/api/v1/conversion-mappings/999999/catalog-documents",
        )

        heavy.dropLast(1).forEach { assertEquals(HttpStatusCode.OK, reader.get(it).status, it) }
        assertEquals(HttpStatusCode.NotFound, reader.get(heavy.last()).status, "a refused read spends the bucket too")
        heavy.forEach { path ->
            val throttled = reader.get(path)
            assertEquals(HttpStatusCode.TooManyRequests, throttled.status, path)
            assertTrue(throttled.headers["Content-Type"]?.startsWith("application/problem+json") == true, path)
        }

        assertEquals(HttpStatusCode.OK, other.get(heavy.first()).status, "another user from the same address has their own bucket")
        assertEquals(HttpStatusCode.OK, reader.get("/api/v1/entities").status, "a page is no whole-workspace read")
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().get(heavy.first()).status, "no session, no bucket")
    }

    @Test
    fun `a blank heavy-read limit follows the mode, a number pins it, and zero refuses to start`() {
        assertEquals(120, heavyReadRateLimit(null, developmentMode = false))
        assertEquals(120, heavyReadRateLimit("", developmentMode = false))
        assertEquals(100_000, heavyReadRateLimit("", developmentMode = true))
        assertEquals(7, heavyReadRateLimit("7", developmentMode = false))
        assertFailsWith<IllegalArgumentException> { heavyReadRateLimit("0", developmentMode = false) }
    }

    @Test
    fun `a blank integration limit follows the mode and a number pins it`() {
        assertEquals(300, integrationRateLimit(null, developmentMode = false))
        assertEquals(300, integrationRateLimit("", developmentMode = false))
        assertEquals(3000, integrationRateLimit("", developmentMode = true))
        assertEquals(3000, integrationRateLimit(null, developmentMode = true))
        assertEquals(7, integrationRateLimit("7", developmentMode = true))
        assertEquals(7, integrationRateLimit("7", developmentMode = false))
    }
}
