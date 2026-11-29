package ch.nokillswit

import ch.nokillswit.conformance.ConformanceEntityRef
import ch.nokillswit.conformance.ConformanceMode
import ch.nokillswit.conformance.ConformanceOverride
import ch.nokillswit.conformance.ConformanceService
import ch.nokillswit.conformance.ManualEnforcement
import io.ktor.server.testing.testApplication
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * V53's cadence backfill, run VERBATIM from the classpath over rows whose `cadence_days` was knocked to a wrong sentinel: it must
 * restore a MANUAL rule's own cadence out of its stored document (never an override's), leave an AUTOMATED rule NULL, and the named
 * CHECK must refuse a MANUAL rule without one. Real databases hold P1 rows whose column did not exist yet; this is their upgrade.
 */
class ConformanceCadenceBackfillTest {
    /** The migration's own `UPDATE conformance_rules … ;` statement, cut out of the file the database was built from. */
    private fun backfillStatement(): String {
        val resource = checkNotNull(javaClass.getResource("/db/migration/V53__conformance_results.sql")) { "V53 is not on the classpath" }
        val sql = resource.readText()
        val start = sql.indexOf("UPDATE conformance_rules")
        assertTrue(start >= 0, "V53 has the backfill statement")
        return sql.substring(start, sql.indexOf(';', start) + 1)
    }

    private fun manualOverride(cadence: Int) = ConformanceOverride(
        ConformanceEntityRef("service", "legacy-billing"),
        ConformanceMode.MANUAL,
        manual = ManualEnforcement(cadenceDays = cadence, instructions = "by hand"),
    )

    @Test
    fun `the backfill restores a MANUAL rule's own cadence from its document and leaves AUTOMATED rules NULL`() = testApplication {
        usePostgresTestcontainer()
        val by = TestUsers.seed(uniqueEmail("cf-backfill"), "pw")
        val service = TestConformance.service()
        val manualKey = uniqueRuleKey()
        val withOverrideKey = uniqueRuleKey()
        val automatedKey = uniqueRuleKey()
        val automatedWithOverrideKey = uniqueRuleKey()
        try {
            service.pushRule(manualKey, conformanceRule(manualKey, manualCadence = 45), by)
            service.pushRule(
                withOverrideKey,
                conformanceRule(withOverrideKey, manualCadence = 120).copy(overrides = listOf(manualOverride(15))),
                by,
            )
            service.pushRule(automatedKey, conformanceRule(automatedKey), by)
            service.pushRule(
                automatedWithOverrideKey,
                conformanceRule(automatedWithOverrideKey).copy(overrides = listOf(manualOverride(60))),
                by,
            )

            // A P1 row: the column exists now but holds nothing meaningful.
            suspendTransaction(sharedDatabaseForTests()) {
                val t = ConformanceService.Rules
                t.update({ t.key inList listOf(manualKey, withOverrideKey) }) { it[cadenceDays] = 1 }
            }

            suspendTransaction(sharedDatabaseForTests()) { TransactionManager.current().exec(backfillStatement()) }

            assertEquals(45, TestConformance.cadenceDays(manualKey))
            assertEquals(120, TestConformance.cadenceDays(withOverrideKey), "the rule's own cadence, never an override's")
            assertNull(TestConformance.cadenceDays(automatedKey))
            assertNull(TestConformance.cadenceDays(automatedWithOverrideKey), "a manual override does not give an AUTOMATED rule a cadence")
        } finally {
            TestConformance.purge(manualKey, withOverrideKey, automatedKey, automatedWithOverrideKey)
        }
    }

    @Test
    fun `the database refuses a MANUAL rule without a cadence but allows an AUTOMATED one without`() = testApplication {
        usePostgresTestcontainer()
        val by = TestUsers.seed(uniqueEmail("cf-check"), "pw")
        val service = TestConformance.service()
        val manualKey = uniqueRuleKey()
        val automatedKey = uniqueRuleKey()
        try {
            service.pushRule(manualKey, conformanceRule(manualKey, manualCadence = 30), by)
            service.pushRule(automatedKey, conformanceRule(automatedKey), by)
            assertFails {
                suspendTransaction(sharedDatabaseForTests()) {
                    val t = ConformanceService.Rules
                    t.update({ t.key eq manualKey }) { it[cadenceDays] = null }
                }
            }
            assertEquals(30, TestConformance.cadenceDays(manualKey), "the refused update changed nothing")
            assertNull(TestConformance.cadenceDays(automatedKey))
        } finally {
            TestConformance.purge(manualKey, automatedKey)
        }
    }
}
