package ch.nokillswit

import ch.nokillswit.auth.integrationRateLimit
import ch.nokillswit.infra.db.readFlywayConnectRetries
import ch.nokillswit.infra.validation.intProperty
import ch.nokillswit.infra.validation.intPropertyOrNull
import ch.nokillswit.infra.validation.longProperty
import ch.nokillswit.infra.validation.longPropertyOrNull
import ch.nokillswit.infra.validation.wholeInt
import ch.nokillswit.infra.validation.wholeLong
import io.ktor.server.config.MapApplicationConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * `infra/validation/ConfigNumbers.kt`: a malformed numeric `application.yaml` value refuses the boot naming the key ("must be a
 * whole number") and never echoing the value, so the readers can sit next to secrets.
 */
class ConfigNumbersTest {

    private val key = "postgres.pool.maxSize"

    private fun config(value: String) = MapApplicationConfig(key to value)

    @Test
    fun `whole numbers parse as before`() {
        assertEquals(10, config("10").intProperty(key))
        assertEquals(-3, config("-3").intProperty(key))
        assertEquals(10_000_000_000L, config("10000000000").longProperty(key))
        assertEquals(7, wholeInt(key, "7"))
        assertEquals(7L, wholeLong(key, "7"))
    }

    @Test
    fun `a malformed value names the key and says whole number`() {
        listOf("abc", "", " 5", "5.5", "99999999999").forEach { bad ->
            val failure = assertFailsWith<NumberFormatException>("int \"$bad\"") { config(bad).intProperty(key) }
            assertEquals("$key must be a whole number", failure.message)
        }
        listOf("abc", "", "5.5", "9223372036854775808").forEach { bad ->
            val failure = assertFailsWith<NumberFormatException>("long \"$bad\"") { config(bad).longProperty(key) }
            assertEquals("$key must be a whole number", failure.message)
        }
    }

    @Test
    fun `the value is never echoed into the message`() {
        val secretLooking = "hunter2-not-a-number"
        val failures = listOf(
            assertFailsWith<NumberFormatException> { config(secretLooking).intProperty(key) },
            assertFailsWith<NumberFormatException> { config(secretLooking).longProperty(key) },
            assertFailsWith<NumberFormatException> { config(secretLooking).intPropertyOrNull(key) },
            assertFailsWith<NumberFormatException> { config(secretLooking).longPropertyOrNull(key) },
            assertFailsWith<NumberFormatException> { wholeInt(key, secretLooking) },
        )
        failures.forEach { assertFalse(secretLooking in it.message.orEmpty(), it.message) }
    }

    @Test
    fun `an optional key is null when absent and a blank one is null only when asked`() {
        val empty = MapApplicationConfig()
        assertNull(empty.intPropertyOrNull(key))
        assertNull(empty.longPropertyOrNull(key))
        assertNull(config("").intPropertyOrNull(key, blankIsAbsent = true))
        assertEquals(4, config("4").intPropertyOrNull(key, blankIsAbsent = true))
        assertEquals(4L, config("4").longPropertyOrNull(key))
        assertFailsWith<NumberFormatException> { config("").intPropertyOrNull(key) }
        assertFailsWith<NumberFormatException> { config("x").intPropertyOrNull(key, blankIsAbsent = true) }
    }

    @Test
    fun `the boot readers built on it name their key`() {
        val retries = assertFailsWith<NumberFormatException> {
            readFlywayConnectRetries(MapApplicationConfig("postgres.connectRetries" to "ten"))
        }
        assertEquals("postgres.connectRetries must be a whole number", retries.message)
        val bucket = assertFailsWith<NumberFormatException> { integrationRateLimit("many", developmentMode = false) }
        assertEquals("security.rateLimit.integrationPerMinute must be a whole number", bucket.message)
    }
}
