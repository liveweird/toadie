package ch.nokillswit

import ch.nokillswit.conformance.ATTESTATION_VERDICTS
import ch.nokillswit.conformance.OPEN_AUTOMATED_RECORDS
import ch.nokillswit.conformance.OPEN_MANUAL_RECORDS
import ch.nokillswit.conformance.newestAttestationSql
import ch.nokillswit.conformance.newestRunnerHeadSql
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.BeforeClass

/**
 * The plans of the shipped newest-result statements (`newestAttestationSql(OPEN_MANUAL_RECORDS)`,
 * `newestRunnerHeadSql(OPEN_AUTOMATED_RECORDS)` with and without the discount marker; the behaviour lives in
 * `ConformanceLatestHeadTest`): a `Limit` over an index scan under the lateral, never a scan or a sort of every result. Sequential
 * scans are disabled for the probe, so the pin is about the plan SHAPE the query allows, never the planner's cost mood on a small test
 * table. Each test creates its own rule, entities and a record carrying 20000 results, then seeds, ANALYZEs at full statistics and
 * EXPLAINs in ONE rolled-back transaction (`explainOverSeededData`).
 */
class ConformanceLatestHeadSqlPlanTest {
    companion object {
        /** The container, Flyway and app-boot cost is the class's, not the first testcase's (`startPlanTestFixture`). */
        @BeforeClass
        @JvmStatic
        fun startFixture() = startPlanTestFixture()
    }

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    @Test
    fun `the shipped statement plans a Limit over an index scan under the lateral, never a scan of every result`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cf-head-plan", UserRole.ADMIN)
        val reporter = TestUsers.seed(uniqueEmail("cf-head-plan-rep"), "pw")
        val bp = unique("bp-cf-hplan")
        val names = List(2) { unique("ent-cf-hp$it") }
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val ids = names.map { admin.postJson("/api/v1/entities", runnerEntity(bp, it)).body<EntityResponse>().id }
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", manualCadence = 30), reporter)
            ids.forEach { TestConformance.openRecord(key, it) }
            val busy = TestConformance.openRecordId(key, ids[0])
            val ruleId = TestConformance.ruleId(key)!!
            val plan = explainOverSeededData(
                analyze = listOf("conformance_results", "conformance_records"),
                seed = {
                    exec(
                        """
                        INSERT INTO conformance_results (record_id, source, verdict, checked_at, note, reporter_id, reporter_name, created_at)
                        SELECT $busy, 'ATTESTATION', CASE WHEN g % 2 = 0 THEN 'PASS' ELSE 'FAIL' END, 1000 + g, 'x', $reporter, 'r', 1000 + g
                        FROM generate_series(1, 20000) AS g
                        """.trimIndent(),
                    )
                },
                explain = {
                    // The statement's own placeholders (source, the verdicts, the rule id), bound to literals for EXPLAIN (the values do
                    // not change the plan's shape).
                    val literals = listOf("'ATTESTATION'") + ATTESTATION_VERDICTS.map { "'$it'" } + "$ruleId"
                    tx.exec("SET LOCAL enable_seqscan = off")
                    explain(bindPlanLiterals(newestAttestationSql(OPEN_MANUAL_RECORDS), *literals.toTypedArray()))
                },
            )
            assertTrue("Limit" in plan, plan)
            assertTrue("Index Scan using idx_conformance_results_record on conformance_results" in plan, plan)
            assertFalse(Regex("Seq Scan on conformance_results").containsMatchIn(plan), plan)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the runner head's plan probes both partial indexes under the laterals, with no sort and no scan of every result`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("cf-rplan", UserRole.ADMIN)
            val reporter = TestUsers.seed(uniqueEmail("cf-rplan-rep"), "pw")
            val bp = unique("bp-cf-rplan")
            val names = List(2) { unique("ent-cf-rp$it") }
            val key = uniqueRuleKey()
            val check = "check-" + UUID.randomUUID().toString().substring(0, 8)
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val ids = names.map { admin.postJson("/api/v1/entities", runnerEntity(bp, it)).body<EntityResponse>().id }
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), reporter)
                ids.forEach { TestConformance.openRecord(key, it) }
                val busy = TestConformance.openRecordId(key, ids[0])
                val ruleId = TestConformance.ruleId(key)!!
                val plan = explainOverSeededData(
                    analyze = listOf("conformance_results", "conformance_records"),
                    // Skewed data: one record holding 20000 runner results, 96% of them of a PREVIOUS check id (an amended rule keeps
                    // its old results), and a few PASS and ERROR results of the current one. Both probes are for a RARE kind of row, so
                    // each must reach it through its own partial index and never walk the record's results. (A flood of current-check
                    // ERRORs makes the planner fairly prefer the plain record index for the ERROR probe, whose first row is then the
                    // answer; the current-check flood is pinned by the `under a flood of current-check ERRORs` tests below.)
                    seed = {
                        exec(
                            """
                            INSERT INTO conformance_results
                                (record_id, source, verdict, checked_at, note, reporter_id, reporter_name, created_at, check_id, run_id)
                            SELECT $busy, 'RUNNER',
                                   CASE WHEN g % 100 = 0 THEN 'PASS' WHEN g % 100 = 50 THEN 'NOT_APPLICABLE' ELSE 'ERROR' END, 1000 + g, 'x', $reporter, 'ci',
                                   1000 + g, CASE WHEN g % 50 < 2 THEN '$check' ELSE 'old-$check' END, 'plan-' || g
                            FROM generate_series(1, 20000) AS g
                            """.trimIndent(),
                        )
                    },
                    explain = {
                        // The SHIPPED open-records predicate (its one placeholder is the rule id): the plan pinned is the statement the
                        // reads run.
                        tx.exec("SET LOCAL enable_seqscan = off")
                        explain(bindPlanLiterals(newestRunnerHeadSql(OPEN_AUTOMATED_RECORDS), "$ruleId"))
                    },
                )
                assertTrue("Index Scan using idx_conformance_results_runner_decisive on conformance_results" in plan, plan)
                assertTrue("Index Scan using idx_conformance_results_runner_error on conformance_results" in plan, plan)
                assertFalse(Regex("Seq Scan on conformance_results").containsMatchIn(plan), plan)
                assertFalse(Regex("\\bSort\\b").containsMatchIn(plan), plan)
                // V55: the probes compare with the RECORD's own check id (`y.check_id = r.check_id`), not with a joined rule's.
                assertTrue(Regex("check_id\\)::text = \\(r\\.check_id\\)::text").containsMatchIn(plan), plan)
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `the discount filter and the marker shape keep the runner head's plan index-ordered under a limit`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cf-dplan", UserRole.ADMIN)
        val honest = TestUsers.seed(uniqueEmail("cf-dplan-rep"), "pw")
        val (discountedId, _, discounted) = mintDiscountedKey()
        val bp = unique("bp-cf-dplan")
        val names = List(2) { unique("ent-cf-dp$it") }
        val key = uniqueRuleKey()
        val check = "check-" + UUID.randomUUID().toString().substring(0, 8)
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val ids = names.map { admin.postJson("/api/v1/entities", runnerEntity(bp, it)).body<EntityResponse>().id }
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), honest)
            ids.forEach { TestConformance.openRecord(key, it) }
            val busy = TestConformance.openRecordId(key, ids[0])
            val ruleId = TestConformance.ruleId(key)!!
            // Skewed data as the plain-head plan test has it (96% of the rows of a previous check id), plus a discounted key's newer
            // rows, so the filter has rows to skip.
            val plans = explainOverSeededData(
                analyze = listOf("conformance_results", "conformance_records", "integration_clients"),
                seed = {
                    exec(
                        """
                        INSERT INTO conformance_results
                            (record_id, source, verdict, checked_at, note, reporter_id, reporter_name, created_at, check_id, run_id)
                        SELECT $busy, 'RUNNER', CASE WHEN g % 50 = 0 THEN 'PASS' ELSE 'ERROR' END,
                               1000 + g, 'x', CASE WHEN g > 19000 THEN $discounted ELSE $honest END, 'ci', 1000 + g,
                               CASE WHEN g % 50 < 2 THEN '$check' ELSE 'old-$check' END, 'plan-' || g
                        FROM generate_series(1, 20000) AS g
                        """.trimIndent(),
                    )
                },
                explain = {
                    tx.exec("SET LOCAL enable_seqscan = off")
                    listOf(false, true).map { withMarker ->
                        explain(bindPlanLiterals(newestRunnerHeadSql(OPEN_AUTOMATED_RECORDS, withMarker), "$ruleId"))
                    }
                },
            )
            for (plan in plans) {
                assertTrue("Index Scan using idx_conformance_results_runner_decisive on conformance_results" in plan, plan)
                assertTrue("Index Scan using idx_conformance_results_runner_error on conformance_results" in plan, plan)
                assertTrue("Limit" in plan, plan)
                assertFalse(Regex("Seq Scan on conformance_results").containsMatchIn(plan), plan)
                assertFalse(Regex("\\bSort\\b").containsMatchIn(plan), plan)
                // The discount rides the index scan as a filter on the reporter, against ONE uncorrelated subquery.
                assertTrue("reporter_id" in plan && "NOT" in plan, plan)
            }
        } finally {
            TestIntegrationClients.service.revoke(discountedId)
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    /**
     * V54's promise: a flood of ERROR results of the CURRENT check id (a `report` key is the least trusted credential) can never make
     * the read walk past them. One record holds 20000 runner results, all of the rule's current check id, 98% ERROR and 2% PASS
     * (the [discounted] shape also gives the discounted key the newest 1000 rows). Returns the plans of the shipped statement, one per
     * discount-marker shape asked for.
     */
    private suspend fun ApplicationTestBuilder.currentCheckFloodPlans(discounted: Boolean): List<String> {
        val admin = seededClient("cf-flood", UserRole.ADMIN)
        val honest = TestUsers.seed(uniqueEmail("cf-flood-rep"), "pw")
        val (discountedId, _, discountedKey) = mintDiscountedKey()
        val bp = unique("bp-cf-flood")
        val names = List(2) { unique("ent-cf-fl$it") }
        val key = uniqueRuleKey()
        val check = "check-" + UUID.randomUUID().toString().substring(0, 8)
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val ids = names.map { admin.postJson("/api/v1/entities", runnerEntity(bp, it)).body<EntityResponse>().id }
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), honest)
            ids.forEach { TestConformance.openRecord(key, it) }
            val busy = TestConformance.openRecordId(key, ids[0])
            val ruleId = TestConformance.ruleId(key)!!
            val reporter = if (discounted) "CASE WHEN g > 19000 THEN $discountedKey ELSE $honest END" else "$honest"
            return explainOverSeededData(
                analyze = listOf("conformance_results", "conformance_records", "integration_clients"),
                seed = {
                    exec(
                        """
                        INSERT INTO conformance_results
                            (record_id, source, verdict, checked_at, note, reporter_id, reporter_name, created_at, check_id, run_id)
                        SELECT $busy, 'RUNNER', CASE WHEN g % 50 = 0 THEN 'PASS' ELSE 'ERROR' END, 1000 + g, 'x', $reporter, 'ci',
                               1000 + g, '$check', 'plan-' || g
                        FROM generate_series(1, 20000) AS g
                        """.trimIndent(),
                    )
                },
                explain = {
                    tx.exec("SET LOCAL enable_seqscan = off")
                    val shapes = if (discounted) listOf(false, true) else listOf(false)
                    shapes.map { withMarker ->
                        explain(bindPlanLiterals(newestRunnerHeadSql(OPEN_AUTOMATED_RECORDS, withMarker), "$ruleId"))
                    }
                },
            )
        } finally {
            TestIntegrationClients.service.revoke(discountedId)
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    /**
     * The DECISIVE probe is asserted in full under the flood: its own partial index, a `Limit` directly over it, no sequential scan and
     * no sort of the results. The ERROR probe is only reached when there is no PASS/FAIL, and with 98% of the record's rows ERROR the
     * planner fairly takes either its partial index or the plain record index there (the first row it reads is the answer), so both are
     * accepted for it.
     */
    private fun assertDecisiveProbeSurvivesTheFlood(plan: String) {
        val limitOverDecisive =
            Regex("""Limit {2}\(cost[^\n]*\n\s*->  Index Scan using idx_conformance_results_runner_decisive on conformance_results""")
        assertTrue(limitOverDecisive.containsMatchIn(plan), plan)
        assertTrue(
            Regex("Index Scan using idx_conformance_results_(runner_error|record) on conformance_results").containsMatchIn(plan),
            plan,
        )
        assertFalse(Regex("Seq Scan on conformance_results").containsMatchIn(plan), plan)
        assertFalse(Regex("\\bSort\\b").containsMatchIn(plan), plan)
    }

    @Test
    fun `under a flood of current-check ERRORs the runner head's decisive probe stays an index-ordered top-1 on its own partial index`() =
        testApplication {
            usePostgresTestcontainer()
            val plan = currentCheckFloodPlans(discounted = false).single()
            assertDecisiveProbeSurvivesTheFlood(plan)
            // V55: the probes compare with the RECORD's own check id.
            assertTrue(Regex("check_id\\)::text = \\(r\\.check_id\\)::text").containsMatchIn(plan), plan)
        }

    @Test
    fun `under a flood of current-check ERRORs the discount filter and the marker shape keep the decisive probe index-ordered`() =
        testApplication {
            usePostgresTestcontainer()
            currentCheckFloodPlans(discounted = true).forEach { plan ->
                assertDecisiveProbeSurvivesTheFlood(plan)
                assertTrue("reporter_id" in plan && "NOT" in plan, plan)
            }
        }
}
