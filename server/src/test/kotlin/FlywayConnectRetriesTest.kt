package ch.nokillswit

import ch.nokillswit.infra.db.CONNECT_RETRY_MAX_INTERVAL_SECONDS
import ch.nokillswit.infra.db.buildFlyway
import ch.nokillswit.infra.db.readFlywayConnectRetries
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.TimeoutCancellationException
import org.flywaydb.core.api.FlywayException

/**
 * Cold-start resilience (`infra/db/Flyway.kt`, `.claude/docs/persistence.md` "Cold start: Flyway waits for
 * PostgreSQL"): Flyway retries its boot connection instead of failing at once, so a pod that starts before
 * PostgreSQL accepts connections waits rather than crash-looping (ported from Flow's test of the same name).
 * The key is read and bounds-validated, the retry setting is provably wired to Flyway, and a REAL boot through
 * the module chain waits for a database that is down at its first attempt, which only works because of the raised
 * `ktor.application.startupTimeoutMillis` (the shipped value is pinned against the worst-case wait; the timing path
 * runs scaled down, with a control that shortens the key). The k8s startupProbe invariant is pinned in
 * `web/src/test/infrastructure.test.js`.
 */
class FlywayConnectRetriesTest {

    /** The longest Flyway sleeps between attempts with [retries] retries (1, 2, 4, 8, 8, … s), in seconds. */
    private fun worstCaseConnectWaitSeconds(retries: Int): Int =
        (0 until retries).sumOf { attempt -> minOf(1 shl minOf(attempt, 30), CONNECT_RETRY_MAX_INTERVAL_SECONDS) }

    private fun config(value: String) = MapApplicationConfig("postgres.connectRetries" to value)

    @Test
    fun `connectRetries is read and bounds-validated with the key in the message`() {
        assertEquals(0, readFlywayConnectRetries(config("0")))
        assertEquals(10, readFlywayConnectRetries(config("10")))
        assertEquals(15, readFlywayConnectRetries(config("15")))
        listOf("-1", "16").forEach { bad ->
            val failure = assertFailsWith<IllegalArgumentException>("value \"$bad\"") { readFlywayConnectRetries(config(bad)) }
            assertTrue("postgres.connectRetries" in failure.message.orEmpty(), failure.message)
        }
        listOf("abc", "").forEach { bad ->
            val failure = assertFailsWith<NumberFormatException>("value \"$bad\"") { readFlywayConnectRetries(config(bad)) }
            assertEquals("postgres.connectRetries must be a whole number", failure.message)
        }
    }

    @Test
    fun `an out-of-range POSTGRES_CONNECT_RETRIES fails startup before any database contact`() = testApplication {
        configureApp("postgres.connectRetries" to "16")
        assertStartupFails("postgres.connectRetries must be between 0 and 15") { startApplication() }
    }

    @Test
    fun `the shipped default is ten retries and the built Flyway carries the configured retries`() = testApplication {
        configureApp()
        startApplication()
        assertEquals(10, readFlywayConnectRetries(application.environment.config))
        val flyway = buildFlyway(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password, 7)
        assertEquals(7, flyway.configuration.connectRetries)
        assertEquals(CONNECT_RETRY_MAX_INTERVAL_SECONDS, flyway.configuration.connectRetriesInterval)
    }

    @Test
    fun `the configured connectRetries reaches the Flyway that configureFlyway builds`() = testApplication {
        configureApp("postgres.connectRetries" to "3")
        // The Flyway module logs on Application.log (a test-engine-chosen name): capture the ROOT logger, as FlywayLogTest does.
        val appLog = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            startApplication()
            val event = appLog.events.firstOrNull { it.formattedMessage.startsWith("Running Flyway migrations") }
            assertNotNull(event, "expected the Flyway startup log line")
            assertTrue("(connect retries: 3)" in event.formattedMessage, event.formattedMessage)
        } finally {
            appLog.detach()
        }
    }

    @Test
    fun `Ktor's startup timeout outlasts the longest Flyway wait`() = testApplication {
        configureApp()
        startApplication()
        assertEquals(63, worstCaseConnectWaitSeconds(10))
        val longestWaitMillis = worstCaseConnectWaitSeconds(15) * 1_000L // the 0..15 bound's maximum: 103 s
        val timeout = application.environment.config.property("ktor.application.startupTimeoutMillis").getString().toLong()
        // Boot besides Flyway (JVM, migrations, seed hashing) needs headroom. That the timeout stays INSIDE the k8s
        // startupProbe is pinned in web/src/test/infrastructure.test.js, where the probe is parsed.
        assertTrue(timeout >= longestWaitMillis + 20_000, "startupTimeoutMillis $timeout cuts the Flyway retry wait short")
    }

    @Test
    fun `Flyway waits and retries on an unreachable database, and fails fast at zero retries`() {
        val url = "jdbc:postgresql://127.0.0.1:1/toadie"
        fun elapsedMsOfFailure(retries: Int): Long {
            val started = System.nanoTime()
            assertFailsWith<FlywayException> { buildFlyway(url, "u", "p", retries).migrate() }
            return (System.nanoTime() - started) / 1_000_000
        }
        elapsedMsOfFailure(0)
        val oneRetry = elapsedMsOfFailure(1)
        assertTrue(oneRetry >= 1_000, "one retry waits the 1 s first back-off, took $oneRetry ms")
    }

    @Test
    fun `a wrong password still fails, only after the retries are spent`() {
        // Flyway 13.11.1's openConnection retries every SQLException from getConnection (the
        // specific-exception short-circuit covers SQL Server / untrusted-certificate cases only), so
        // a rejected login is retried too and fails with the original error once the retries run out.
        val started = System.nanoTime()
        assertFailsWith<FlywayException> {
            buildFlyway(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, "not-the-password", 1).migrate()
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs >= 1_000, "a rejected login is retried once after the 1 s back-off, took $elapsedMs ms")
    }

    /** What [bootWithDatabaseDownForTheFirstAttempt] observed: the boot's outcome and the connection attempts the dead database saw. */
    private class LateDatabaseBoot(val outcome: Result<Unit>, val droppedAttempts: Int, val elapsedMillis: Long)

    /**
     * Boots the whole application (the shipped `application.yaml` module chain, plus [overrides]) with its JDBC URL pointing at a
     * port where PostgreSQL is "not up yet": the first connection attempt Flyway makes is accepted and dropped without a
     * handshake (the driver fails with an `SQLException`, like a server still starting), after which the relay to the
     * Testcontainer takes the port over, so Flyway's SECOND attempt, one back-off later (1 s), succeeds. The takeover is
     * triggered by observing the first attempt, not by a wall-clock delay: the retry is guaranteed to have happened however long
     * the boot took to reach Flyway, and the wait it costs is the first back-off only. The R2DBC URL stays on the real container.
     */
    private fun bootWithDatabaseDownForTheFirstAttempt(vararg overrides: Pair<String, String>): LateDatabaseBoot {
        val listener = ServerSocket(0)
        val port = listener.localPort
        val url = PostgresTestSupport.jdbcUrl.replace(Regex("//[^/]+/"), "//127.0.0.1:$port/")
        val (host, targetPort) = Regex("//([^:/]+):(\\d+)/").find(PostgresTestSupport.jdbcUrl)!!.destructured
        val relay = AtomicReference<FreezableRelay?>()
        val dropped = AtomicInteger()
        val starter = thread(isDaemon = true, name = "late-database") {
            val attempted = runCatching { listener.accept().close() }.isSuccess
            if (attempted) {
                dropped.incrementAndGet()
                listener.close()
                relay.set(FreezableRelay(host, targetPort.toInt(), listenPort = port))
            }
        }
        val startedAt = System.nanoTime()
        try {
            val outcome = runCatching {
                testApplication {
                    configureApp("postgres.jdbcUrl" to url, *overrides)
                    startApplication()
                }
            }
            return LateDatabaseBoot(outcome, dropped.get(), (System.nanoTime() - startedAt) / 1_000_000)
        } finally {
            listener.close() // unblocks the starter if Flyway never connected
            starter.join()
            relay.get()?.close()
        }
    }

    // Scaled down from a boot that waited 15 s for a database that came up after 8 s. That boot proved two things: Flyway keeps
    // retrying through refused attempts so the boot completes, and the SHIPPED `ktor.application.startupTimeoutMillis` outlasts
    // the wait (Ktor's withTimeout cannot interrupt Flyway's blocking sleep; it fires at the next suspension point AFTER migrate()
    // returned: measured 2026-10-25, a 10 s timeout failed that boot with TimeoutCancellationException at ~16.8 s). Now the first
    // half runs on the shipped configuration with one dropped attempt (~1 s of back-off); the second half is the pair below
    // (the key is effective) plus `Ktor's startup timeout outlasts the longest Flyway wait`, which pins the shipped value
    // against the worst case Flyway wait (103 s) instead of living through a wait that long.
    @Test
    fun `a boot with the shipped configuration waits for a database that is not up at the first attempt`() {
        val boot = bootWithDatabaseDownForTheFirstAttempt()
        assertEquals(1, boot.droppedAttempts, "the first connection attempt must have found the database down")
        assertTrue(boot.outcome.isSuccess, "the boot must wait for the database: ${boot.outcome.exceptionOrNull()}")
        // Flyway's own retry, not a driver-level reconnect: the second attempt comes one 1 s back-off later.
        assertTrue(boot.elapsedMillis >= 900, "the boot must have waited out Flyway's 1 s back-off (took ${boot.elapsedMillis} ms)")
    }

    @Test
    fun `the startup timeout bounds a boot whose Flyway wait outlasts it`() {
        // The control of the test above: with the same late database but a startup timeout shorter than the 1 s back-off, the boot
        // fails with Ktor's timeout, so `ktor.application.startupTimeoutMillis` is the key that bounds the boot. On a slow runner the
        // timeout may fire before Flyway even connects, so the dropped attempt is deliberately not asserted here.
        val boot = bootWithDatabaseDownForTheFirstAttempt("ktor.application.startupTimeoutMillis" to "500")
        val failure = boot.outcome.exceptionOrNull()
        assertNotNull(failure, "a 500 ms startup timeout cannot outlast a 1 s Flyway back-off")
        assertTrue(
            generateSequence(failure) { it.cause }.any { it is TimeoutCancellationException },
            "expected Ktor's startup timeout, got $failure",
        )
    }
}
