package ch.nokillswit

import ch.nokillswit.conformance.dueSql
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.BeforeClass

/**
 * The plan of the shipped due statement behind `GET /integration/conformance/v1/due` (`dueSql()`, the behaviour lives in
 * `ConformanceDueTest`), under the DEFAULT planner settings except that sequential scans are off for the probe, so the pin is about the
 * plan SHAPE the statement allows. Seeded, ANALYZEd at full statistics and EXPLAINed in ONE rolled-back transaction
 * (`explainOverSeededData`), over rows this test creates itself.
 */
class ConformanceDueSqlPlanTest {
    companion object {
        /** The container, Flyway and app-boot cost is the class's, not the first testcase's (`startPlanTestFixture`). */
        @BeforeClass
        @JvmStatic
        fun startFixture() = startPlanTestFixture()
    }

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    /** V55: the records are found by `idx_conformance_records_due` (the check id), never by a scan of every record. */
    private fun assertDrivenByTheDueIndex(plan: String) {
        assertTrue(
            Regex("Index (Only )?Scan using idx_conformance_records_due on conformance_records").containsMatchIn(plan) ||
                Regex("Bitmap Index Scan on idx_conformance_records_due").containsMatchIn(plan),
            plan,
        )
        assertTrue(!Regex("Seq Scan on conformance_records").containsMatchIn(plan), plan)
    }

    /** V55: the waiver of a record is found through the unique identity index, never by a scan of every waiver. */
    private fun assertWaiversJoinedByTheirIndex(plan: String) {
        assertTrue(Regex("Index (Only )?Scan using uq_conformance_waivers_entity on conformance_waivers").containsMatchIn(plan), plan)
        assertTrue(!Regex("Seq Scan on conformance_waivers").containsMatchIn(plan), plan)
    }

    /**
     * V59: both probes keep their `Limit` over an index scan and skip a discounted reporter's rows with a filter on one hashed
     * uncorrelated subquery.
     */
    private fun assertDiscountFilterRidesTheProbe(plan: String) {
        assertEquals(2, Regex("""NOT \(ANY \(reporter_id = \(hashed SubPlan \d+\)\.col1\)\)""").findAll(plan).count(), plan)
        // Each probe is a `Limit` directly over an index scan of the results; whether the planner keeps a `Subquery Scan on d` above them
        // (or flattens it into the outer join) varies with the runner and the statistics, and is not the invariant.
        val probes = Regex("""Limit {2}\(cost[^\n]*\n\s*->  Index Scan using idx_conformance_results_\w+ on conformance_results""")
        assertEquals(2, probes.findAll(plan).count(), plan)
    }

    private fun usesIndex(plan: String, index: String) =
        Regex("Index (Only )?Scan using $index on conformance_results").containsMatchIn(plan)


    /**
     * The shipped due statement's plan over ONE record carrying 20000 results of the rule's check, one in fifty of them a
     * [rareVerdict] and the rest [skewedVerdict] (statistics refreshed): a flood of one verdict must never lengthen the probe of the
     * other, so the probe for the RARE verdict must be an index-ordered top-1 over its own partial index (V54) whatever the skew. The
     * newest 1000 of those rows belong to a DISCOUNTED key (V59), so the `NOT IN` filter of both probes has rows to skip. 1000 other
     * rules' open AUTOMATED records (each under a check id of its own, over entities this test creates) and their waivers are skewed
     * context, as a real deployment has it (V55's index is partial and tiny on a toy table, where the planner may prefer any index).
     */
    private suspend fun ApplicationTestBuilder.duePlanUnder(skewedVerdict: String, rareVerdict: String): String {
        val admin = seededClient("cf-due-plan", UserRole.ADMIN)
        val reporter = TestUsers.seed(uniqueEmail("cf-due-plan-rep"), "pw")
        val bp = unique("bp-cf-dplan")
        val names = List(3) { unique("ent-cf-dp$it") }
        val key = uniqueRuleKey()
        val check = unique("check")
        val skew = unique("skew").replace("-", "")
        val (discountedId, _, discounted) = mintDiscountedKey()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val ids = names.map { admin.postJson("/api/v1/entities", runnerEntity(bp, it)).body<EntityResponse>().id }
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), reporter)
            ids.forEach { TestConformance.openRecord(key, it) }
            val busy = TestConformance.openRecordId(key, ids[0])
            return explainOverSeededData(
                analyze = listOf(
                    "conformance_results", "conformance_rules", "conformance_records", "conformance_waivers", "conformance_repositories",
                    "entities", "blueprints", "integration_clients",
                ),
                seed = {
                    exec(
                        """
                        INSERT INTO conformance_results
                            (record_id, source, verdict, checked_at, note, reporter_id, reporter_name, created_at, check_id, run_id)
                        SELECT $busy, 'RUNNER', CASE WHEN g % 50 = 0 THEN '$rareVerdict' ELSE '$skewedVerdict' END, 1000 + g, 'x',
                               CASE WHEN g > 19000 THEN $discounted ELSE $reporter END, 'ci', 1000 + g, '$check', 'plan-' || g
                        FROM generate_series(1, 20000) AS g
                        """.trimIndent(),
                    )
                    exec(
                        """
                        INSERT INTO conformance_rules
                            (key, adr_id, revision, name, status, url, scope_query, mode, document, pushed_by, created_at, updated_at,
                             check_id, freshness_days)
                        SELECT '$skew-' || g, g, 1, 'skew', 'ACTIVE', 'https://hammurabi.example.com/adrs/1', 'MATCH (s) RETURN s',
                               'AUTOMATED', '{}', $reporter, 1, 1, '$skew-' || g, 7
                        FROM generate_series(1, 1000) AS g
                        """.trimIndent(),
                    )
                    exec(
                        """
                        INSERT INTO conformance_records (rule_id, entity_id, entered_at, mode, check_id, freshness_days)
                        SELECT u.id, e.id, 1, 'AUTOMATED', u.check_id, 7
                        FROM conformance_rules u CROSS JOIN (SELECT unnest(ARRAY[${ids.joinToString(", ")}]) AS id) e
                        WHERE u.key LIKE '$skew-%'
                        """.trimIndent(),
                    )
                    // Waivers of those same records, so the due statement's LEFT JOIN to `conformance_waivers` meets real rows: the join is
                    // answered by the unique index of V55 (`rule_id`, `blueprint_key`, `identifier_key`), one probe per record.
                    exec(
                        """
                        INSERT INTO conformance_waivers
                            (rule_id, waiver_id, blueprint, identifier, blueprint_key, identifier_key, until, reason, approved_by, url)
                        SELECT r.rule_id, 1, b.identifier, e.identifier, lower(b.identifier), lower(e.identifier), '2027-01-01', 'x', 'x',
                               'https://hammurabi.example.com/w/1'
                        FROM conformance_records r
                        JOIN conformance_rules u ON u.id = r.rule_id AND u.key LIKE '$skew-%'
                        JOIN entities e ON e.id = r.entity_id
                        JOIN blueprints b ON b.id = e.blueprint_id
                        """.trimIndent(),
                    )
                },
                explain = {
                    // The statement's own four placeholders (check id, today's date, now, limit) bound to literals: the values do not
                    // change the plan's shape.
                    val sql = bindPlanLiterals(dueSql(), "'$check'", "'2026-12-01'", "1795900000000", "100")
                    tx.exec("SET LOCAL enable_seqscan = off")
                    explain(sql)
                },
            )
        } finally {
            TestIntegrationClients.service.revoke(discountedId)
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `under a flood of ERRORs the due statement probes the decisive partial index and never scans every result`() = testApplication {
        usePostgresTestcontainer()
        val plan = duePlanUnder(skewedVerdict = "ERROR", rareVerdict = "PASS")
        assertTrue(usesIndex(plan, "idx_conformance_results_runner_decisive"), plan)
        assertTrue("Limit" in plan, plan)
        assertTrue(!Regex("Seq Scan on conformance_results").containsMatchIn(plan), plan)
        assertDrivenByTheDueIndex(plan)
        assertWaiversJoinedByTheirIndex(plan)
        assertDiscountFilterRidesTheProbe(plan)
    }

    @Test
    fun `under a flood of PASSes the due statement probes the error partial index and never scans every result`() = testApplication {
        usePostgresTestcontainer()
        val plan = duePlanUnder(skewedVerdict = "PASS", rareVerdict = "ERROR")
        assertTrue(usesIndex(plan, "idx_conformance_results_runner_error"), plan)
        assertTrue("Limit" in plan, plan)
        assertTrue(!Regex("Seq Scan on conformance_results").containsMatchIn(plan), plan)
        assertDrivenByTheDueIndex(plan)
        assertWaiversJoinedByTheirIndex(plan)
        assertDiscountFilterRidesTheProbe(plan)
    }
}
