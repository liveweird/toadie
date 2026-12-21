package ch.nokillswit

import ch.nokillswit.conformance.readConformanceConfig
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.config.mergeWith
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `conformance.*` (`application.yaml`, `conformance/ConformanceConfig.kt`): shipped defaults, the inclusive range edges, and a
 * boot refused for any value outside them — validated even while conformance is off, the `telemetry.*` idiom.
 */
class ConformanceConfigTest {
    private fun parsed(vararg overrides: Pair<String, String>) =
        readConformanceConfig(ApplicationConfig("application.yaml").mergeWith(MapApplicationConfig(*overrides)))

    @Test
    fun `the shipped defaults are off, every 15 minutes, 5000 entities`() {
        val config = parsed()
        assertFalse(config.enabled)
        assertEquals(900, config.reconcileIntervalSeconds)
        assertEquals(5000, config.maxScope)
        assertEquals(1000, config.maxRules)
        assertEquals(30, config.attestationsPerMinute)
        assertEquals("repository", config.repositoryProperty)
        assertEquals(1200, config.resultRowsPerMinute)
        assertEquals(20_000, config.resultRowsPerDay)
        assertEquals(50, config.resultsKept)
    }

    @Test
    fun `the range edges and any letter case of the flag are accepted`() {
        assertEquals(60, parsed("conformance.reconcileIntervalSeconds" to "60").reconcileIntervalSeconds)
        assertEquals(86_400, parsed("conformance.reconcileIntervalSeconds" to "86400").reconcileIntervalSeconds)
        assertEquals(1, parsed("conformance.maxScope" to "1").maxScope)
        assertEquals(10_000, parsed("conformance.maxScope" to "10000").maxScope)
        assertEquals(1, parsed("conformance.maxRules" to "1").maxRules)
        assertEquals(10_000, parsed("conformance.maxRules" to "10000").maxRules)
        assertEquals(1, parsed("conformance.attestationsPerMinute" to "1").attestationsPerMinute)
        assertEquals(600, parsed("conformance.attestationsPerMinute" to "600").attestationsPerMinute)
        assertEquals(200, parsed("conformance.resultRowsPerMinute" to "200").resultRowsPerMinute)
        val maximal = parsed("conformance.resultRowsPerMinute" to "24000", "conformance.resultRowsPerDay" to "24000")
        assertEquals(24_000, maximal.resultRowsPerMinute)
        assertEquals(1_000_000, parsed("conformance.resultRowsPerDay" to "1000000").resultRowsPerDay)
        // The day cap may equal the minute cap but never sit below it.
        assertEquals(1_000, parsed("conformance.resultRowsPerDay" to "1000", "conformance.resultRowsPerMinute" to "1000").resultRowsPerDay)
        assertEquals(10, parsed("conformance.resultsKept" to "10").resultsKept)
        assertEquals(1_000, parsed("conformance.resultsKept" to "1000").resultsKept)
        for (property in listOf("a", "repo_url", "Repo9", "x".repeat(100))) {
            assertEquals(property, parsed("conformance.repositoryProperty" to property).repositoryProperty)
        }
        for (spelling in listOf("true", "TRUE", "True")) assertTrue(parsed("conformance.enabled" to spelling).enabled, spelling)
    }

    @Test
    fun `values outside the bounds are refused naming the key`() {
        val bad = mapOf(
            "conformance.reconcileIntervalSeconds" to listOf("59", "86401", "0", "-1", "abc", ""),
            "conformance.maxScope" to listOf("0", "10001", "-5", "abc", ""),
            "conformance.maxRules" to listOf("0", "10001", "-5", "abc", ""),
            "conformance.attestationsPerMinute" to listOf("0", "601", "-5", "abc", ""),
            "conformance.resultRowsPerMinute" to listOf("0", "199", "24001", "-5", "abc", ""),
            "conformance.resultRowsPerDay" to listOf("0", "999", "1000001", "-5", "abc", ""),
            "conformance.resultsKept" to listOf("0", "9", "1001", "-5", "abc", ""),
            "conformance.enabled" to listOf("yes", "1", "", "TRUE "),
            // The `jsonTextAt` path-segment guard: letters, digits and `_`, 1..100.
            "conformance.repositoryProperty" to listOf("", "repo-url", "repo.url", "repo url", "x".repeat(101), "a'b", "ünïcode"),
        )
        for ((key, values) in bad) {
            for (value in values) {
                val failure = assertFailsWith<IllegalArgumentException>("$key=$value") { parsed(key to value) }
                assertTrue(key in failure.message.orEmpty(), failure.message)
            }
        }
    }

    @Test
    fun `a bad value refuses the boot, also while conformance is off`() {
        listOf(
            "conformance.reconcileIntervalSeconds" to "10",
            "conformance.maxScope" to "0",
            "conformance.maxRules" to "0",
            "conformance.attestationsPerMinute" to "0",
            "conformance.repositoryProperty" to "repo-url",
            "conformance.resultRowsPerMinute" to "199",
            "conformance.resultRowsPerDay" to "999",
            "conformance.enabled" to "maybe",
        ).forEach { (key, value) ->
            testApplication {
                configureApp(key to value)
                assertStartupFails(key) { startApplication() }
            }
        }
    }

    @Test
    fun `a day cap below the minute cap refuses the boot naming both keys`() {
        val failure = assertFailsWith<IllegalArgumentException> {
            parsed("conformance.resultRowsPerMinute" to "2000", "conformance.resultRowsPerDay" to "1999")
        }
        val message = failure.message.orEmpty()
        assertTrue("conformance.resultRowsPerDay" in message && "conformance.resultRowsPerMinute" in message, message)
        // The shipped minute default (1200) is above the lowest day cap (1000): that pair is refused too.
        assertFailsWith<IllegalArgumentException> { parsed("conformance.resultRowsPerDay" to "1000") }
        testApplication {
            configureApp("conformance.resultRowsPerMinute" to "2000", "conformance.resultRowsPerDay" to "1500")
            assertStartupFails("conformance.resultRowsPerDay") { startApplication() }
        }
    }
}
