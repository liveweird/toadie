package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.conformance.AutomatedEnforcement
import ch.nokillswit.conformance.ConformanceEntityRef
import ch.nokillswit.conformance.ConformanceMode
import ch.nokillswit.conformance.ConformanceOverride
import ch.nokillswit.conformance.ConformanceService
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/**
 * V54's rule backfill, run VERBATIM from the classpath over rows whose `check_id`/`freshness_days` were knocked to wrong sentinels: it must
 * restore an AUTOMATED rule's own check and window out of its stored document (never an override's) and leave a MANUAL rule NULL, and the
 * named CHECKs and the unique index of V54 must hold. Real databases hold rules pushed before the columns existed; this is their upgrade.
 */
class ConformanceRunnerBackfillTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    /** The migration's own `UPDATE conformance_rules … ;` statement, cut out of the file the database was built from. */
    private fun backfillStatement(): String {
        val resource = checkNotNull(javaClass.getResource("/db/migration/V54__conformance_runner.sql")) { "V54 is not on the classpath" }
        val sql = resource.readText()
        val start = sql.indexOf("UPDATE conformance_rules")
        assertTrue(start >= 0, "V54 has the backfill statement")
        return sql.substring(start, sql.indexOf(';', start) + 1)
    }

    private fun automatedOverride(checkId: String) = ConformanceOverride(
        ConformanceEntityRef("service", "legacy-billing"),
        ConformanceMode.AUTOMATED,
        automated = AutomatedEnforcement(checkId = checkId, freshnessDays = 99),
    )

    @Test
    fun `the backfill restores an AUTOMATED rule's own check and window and leaves MANUAL rules NULL`() = testApplication {
        usePostgresTestcontainer()
        val by = TestUsers.seed(uniqueEmail("cf-rbackfill"), "pw")
        val service = TestConformance.service()
        val automatedKey = uniqueRuleKey()
        val withOverrideKey = uniqueRuleKey()
        val manualKey = uniqueRuleKey()
        val manualWithOverrideKey = uniqueRuleKey()
        try {
            service.pushRule(automatedKey, conformanceRule(automatedKey, checkId = "own.check-1", freshnessDays = 11), by)
            service.pushRule(
                withOverrideKey,
                conformanceRule(withOverrideKey, checkId = "own-check-2", freshnessDays = 365)
                    .copy(overrides = listOf(automatedOverride("other"))),
                by,
            )
            service.pushRule(manualKey, conformanceRule(manualKey, manualCadence = 45), by)
            service.pushRule(
                manualWithOverrideKey,
                conformanceRule(manualWithOverrideKey, manualCadence = 45).copy(overrides = listOf(automatedOverride("overridden"))),
                by,
            )
            assertEquals("own.check-1" to 11, TestConformance.automatedColumns(automatedKey))

            // A rule pushed before V54: the columns exist now but hold nothing meaningful.
            suspendTransaction(sharedDatabaseForTests()) {
                val t = ConformanceService.Rules
                t.update({ t.key inList listOf(automatedKey, withOverrideKey) }) {
                    it[checkId] = "wrong"
                    it[freshnessDays] = 1
                }
            }
            suspendTransaction(sharedDatabaseForTests()) { TransactionManager.current().exec(backfillStatement()) }

            assertEquals("own.check-1" to 11, TestConformance.automatedColumns(automatedKey))
            assertEquals("own-check-2" to 365, TestConformance.automatedColumns(withOverrideKey), "the rule's own, never an override's")
            assertEquals(null to null, TestConformance.automatedColumns(manualKey))
            val overridden = TestConformance.automatedColumns(manualWithOverrideKey)
            assertEquals(null to null, overridden, "an automated override does not give a MANUAL rule a check")
        } finally {
            TestConformance.purge(automatedKey, withOverrideKey, manualKey, manualWithOverrideKey)
        }
    }

    @Test
    fun `the database refuses an AUTOMATED rule without its check and window but allows a MANUAL one without`() = testApplication {
        usePostgresTestcontainer()
        val by = TestUsers.seed(uniqueEmail("cf-rcheck"), "pw")
        val service = TestConformance.service()
        val automatedKey = uniqueRuleKey()
        val manualKey = uniqueRuleKey()
        try {
            service.pushRule(automatedKey, conformanceRule(automatedKey, checkId = "kept", freshnessDays = 3), by)
            service.pushRule(manualKey, conformanceRule(manualKey, manualCadence = 30), by)
            val t = ConformanceService.Rules
            assertFails { suspendTransaction(sharedDatabaseForTests()) { t.update({ t.key eq automatedKey }) { it[checkId] = null } } }
            assertFails {
                suspendTransaction(sharedDatabaseForTests()) { t.update({ t.key eq automatedKey }) { it[freshnessDays] = null } }
            }
            assertEquals("kept" to 3, TestConformance.automatedColumns(automatedKey), "the refused updates changed nothing")
            assertEquals(null to null, TestConformance.automatedColumns(manualKey))
        } finally {
            TestConformance.purge(automatedKey, manualKey)
        }
    }

    @Test
    fun `a result carries its check id and run id together, and one reporter's run stores one row per record`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cf-rmembers", UserRole.ADMIN)
        val first = TestUsers.seed(uniqueEmail("cf-rmembers-a"), "pw")
        val second = TestUsers.seed(uniqueEmail("cf-rmembers-b"), "pw")
        val bp = unique("bp-cf-rmem")
        val names = List(2) { unique("ent-cf-rm$it") }
        val key = uniqueRuleKey()
        try {
            admin.postJson(
                "/api/v1/blueprints",
                BlueprintRequest(
                    identifier = bp,
                    title = "T",
                    schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "string"))),
                    ownership = OwnershipDefinition(type = "Direct"),
                ),
            )
            val ids = names.map {
                admin.postJson(
                    "/api/v1/entities",
                    EntityRequest(blueprint = bp, identifier = it, title = "T", properties = buildJsonObject { put("tier", "x") }),
                ).body<EntityResponse>().id
            }
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s"), first)
            ids.forEach { TestConformance.openRecord(key, it) }
            val (one, two) = ids.map { TestConformance.openRecordId(key, it) }

            // Both members or neither (V54's CHECK).
            assertFails { TestConformance.result(one, first, "PASS", 1_000, source = "RUNNER", checkId = "c", runId = null) }
            assertFails { TestConformance.result(one, first, "PASS", 1_000, source = "RUNNER", checkId = null, runId = "r") }
            TestConformance.result(one, first, "PASS", 1_000, source = "RUNNER", checkId = "c", runId = "run-1")

            // The same run id by the same reporter for the same record is stored once; anything else is a different row.
            assertFails { TestConformance.result(one, first, "FAIL", 2_000, source = "RUNNER", checkId = "c", runId = "run-1") }
            TestConformance.result(one, second, "PASS", 3_000, source = "RUNNER", checkId = "c", runId = "run-1")
            TestConformance.result(two, first, "PASS", 4_000, source = "RUNNER", checkId = "c", runId = "run-1")
            TestConformance.result(one, first, "PASS", 5_000, source = "RUNNER", checkId = "c", runId = "run-2")
            // Attestations carry no run id and are never deduplicated.
            TestConformance.result(one, first, "PASS", 6_000)
            TestConformance.result(one, first, "PASS", 6_000)
            assertEquals(6, TestConformance.resultRows(key).size)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }
}
