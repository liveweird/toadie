package ch.nokillswit

import ch.nokillswit.conformance.conformanceQueryFactsSql
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.BeforeClass

/**
 * The plan of the ONE statement behind `$violations` (`ConformanceQueryFacts.kt`), pinned on the SHIPPED text
 * (`conformanceQueryFactsSql()`) under the DEFAULT planner settings — the point is what the planner picks, so nothing is forced off.
 * The data is skewed like a long-lived deployment and ANALYZEd: two records with 20 000 mixed results each, a few thousand open records
 * of ACTIVE rules in both modes, a bulk of CLOSED history many times larger, and the records of a withdrawn rule. It is written INSIDE a
 * transaction that is rolled back after the EXPLAINs, under synthetic keys (`skew-…`) that cannot meet a real rule. The cost must be
 * O(open records): the outer access is never a sequential scan of every record ever written, and results are reached by an
 * index-ordered top-1 per record, never a scan or a sort of them — each probe guarded by the record's own mode, so a record runs only
 * the probe its mode reads. A read that names its rules is driven by `uq_conformance_records_open` on exactly those rules.
 */
class ConformanceQueryFactsSqlPlanTest {
    companion object {
        /** The container, Flyway and app-boot cost is the class's, not the first testcase's (`startPlanTestFixture`). */
        @BeforeClass
        @JvmStatic
        fun startFixture() = startPlanTestFixture()

        /** Both tests read the plan of the SAME seeded data, so the seed, the `ANALYZE` and the `EXPLAIN` run once per class. */
        private var cachedPlans: Plans? = null
    }

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    /** The whole read's plan, and the plan of a read naming two of the rules (`rule_id IN (?, ?)`). */
    private class Plans(val whole: String, val named: String)

    private suspend fun ApplicationTestBuilder.planOverSkewedData(): Plans {
        cachedPlans?.let { return it }
        val admin = seededClient("cf-qf-plan", UserRole.ADMIN)
        val reporter = TestUsers.seed(uniqueEmail("cf-qf-plan-rep"), "pw")
        val bp = unique("bp-cf-qfp")
        val names = List(6) { unique("ent-cf-qfp$it") }
        val tag = unique("skew").replace("-", "")
        val plans: Plans
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val ids = names.map { admin.postJson("/api/v1/entities", runnerEntity(bp, it)).body<EntityResponse>().id }
            val entityList = ids.joinToString(", ")
            plans = explainOverSeededData(
                analyze = listOf("rules", "records", "results", "waivers").map { "conformance_$it" } + listOf("entities", "blueprints"),
                seed = {
                    // 400 AUTOMATED and 400 MANUAL ACTIVE rules, and 100 WITHDRAWN ones.
                    exec(
                        """
                        INSERT INTO conformance_rules
                            (key, adr_id, revision, name, status, url, scope_query, mode, document, pushed_by, created_at, updated_at,
                             check_id, freshness_days, cadence_days)
                        SELECT '$tag-' || g, g, 1, 'skew', CASE WHEN g > 800 THEN 'WITHDRAWN' ELSE 'ACTIVE' END,
                               'https://hammurabi.example.com/adrs/1', 'MATCH (s) RETURN s',
                               CASE WHEN g % 2 = 0 THEN 'AUTOMATED' ELSE 'MANUAL' END, '{}', $reporter, 1, 1,
                               CASE WHEN g % 2 = 0 THEN '$tag-chk-' || g END,
                               CASE WHEN g % 2 = 0 THEN 7 END,
                               CASE WHEN g % 2 = 1 THEN 30 END
                        FROM generate_series(1, 900) AS g
                        """.trimIndent(),
                    )
                    // OPEN records: every rule (the withdrawn ones too, a leftover the EXISTS must filter) x the six entities.
                    exec(
                        """
                        INSERT INTO conformance_records (rule_id, entity_id, entered_at, mode, check_id, freshness_days, cadence_days)
                        SELECT u.id, e.id, 1, u.mode, u.check_id, u.freshness_days, u.cadence_days
                        FROM conformance_rules u CROSS JOIN (SELECT unnest(ARRAY[$entityList]) AS id) e
                        WHERE u.key LIKE '$tag-%'
                        """.trimIndent(),
                    )
                    // CLOSED history: the same pairs re-entered and left 40 times, many times the open count.
                    exec(
                        """
                        INSERT INTO conformance_records
                            (rule_id, entity_id, entered_at, left_at, mode, check_id, freshness_days, cadence_days)
                        SELECT u.id, e.id, 1, 2, u.mode, u.check_id, u.freshness_days, u.cadence_days
                        FROM conformance_rules u CROSS JOIN (SELECT unnest(ARRAY[$entityList]) AS id) e
                        CROSS JOIN generate_series(1, 40) AS h
                        WHERE u.key LIKE '$tag-%'
                        """.trimIndent(),
                    )
                    // One MANUAL and one AUTOMATED open record with 20 000 mixed results each.
                    exec(
                        """
                        INSERT INTO conformance_results
                            (record_id, source, verdict, checked_at, note, reporter_id, reporter_name, created_at)
                        SELECT r.id, 'ATTESTATION', CASE WHEN g % 2 = 0 THEN 'PASS' ELSE 'FAIL' END, 1000 + g, 'x', $reporter, 'r', 1000 + g
                        FROM (SELECT r.id FROM conformance_records r JOIN conformance_rules u ON u.id = r.rule_id
                              WHERE u.key = '$tag-1' AND r.left_at IS NULL ORDER BY r.id LIMIT 1) r
                        CROSS JOIN generate_series(1, 20000) AS g
                        """.trimIndent(),
                    )
                    exec(
                        """
                        INSERT INTO conformance_results
                            (record_id, source, verdict, checked_at, note, reporter_id, reporter_name, created_at, check_id, run_id)
                        SELECT r.id, 'RUNNER', CASE WHEN g % 50 = 0 THEN 'PASS' WHEN g % 7 = 0 THEN 'FAIL' ELSE 'ERROR' END, 1000 + g, 'x',
                               $reporter, 'ci', 1000 + g, r.check_id, 'plan-' || g
                        FROM (SELECT r.id, r.check_id FROM conformance_records r JOIN conformance_rules u ON u.id = r.rule_id
                              WHERE u.key = '$tag-2' AND r.left_at IS NULL ORDER BY r.id LIMIT 1) r
                        CROSS JOIN generate_series(1, 20000) AS g
                        """.trimIndent(),
                    )
                },
                explain = {
                    // The placeholders (the rule ids, the row limit) bound to literals; the values never change a plan shape.
                    val manual = int("SELECT id FROM conformance_rules WHERE key = '$tag-1'")
                    val automated = int("SELECT id FROM conformance_rules WHERE key = '$tag-2'")
                    Plans(
                        whole = explain(bindPlanLiterals(conformanceQueryFactsSql(), "100001")),
                        named = explain(bindPlanLiterals(conformanceQueryFactsSql(ruleSlots = 2), "$manual", "$automated", "100001")),
                    )
                },
            )
        } finally {
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
        cachedPlans = plans
        return plans
    }

    /** The outer access to the records is bounded by what is OPEN (a partial index), never a sequential scan of the whole history. */
    private fun assertOuterIsNotASeqScan(plan: String) {
        assertFalse(Regex("Seq Scan on conformance_records").containsMatchIn(plan), plan)
        assertTrue(
            Regex(
                "(Index (Only )?Scan using|Bitmap Index Scan on) " +
                    "(uq_conformance_records_open|idx_conformance_records_due|idx_conformance_records_entity_open)",
            ).containsMatchIn(plan),
            plan,
        )
    }

    private fun resultIndexes(plan: String): Set<String> =
        Regex("Index (?:Only )?Scan using (\\w+) on conformance_results").findAll(plan).map { it.groupValues[1] }.toSet() +
            Regex("Bitmap Index Scan on (\\w+)").findAll(plan).map { it.groupValues[1] }.filter { it.startsWith("idx_conformance_results") }

    @Test
    fun `the facts statement is an O(open) walk - the closed history is never scanned and every result comes by an index-ordered top-1`() =
        testApplication {
            usePostgresTestcontainer()
            val plan = planOverSkewedData().whole
            assertOuterIsNotASeqScan(plan)
            assertFalse("idx_conformance_records_closed" in plan, plan)
            assertTrue("Limit" in plan, plan)
            assertFalse(Regex("Seq Scan on conformance_results").containsMatchIn(plan), plan)
            assertFalse(Regex("Sort Key: .*checked_at").containsMatchIn(plan), plan)
            // Results are reached through exactly the three indexes of the probes, never another one.
            assertEquals(
                setOf("idx_conformance_results_record", "idx_conformance_results_runner_decisive", "idx_conformance_results_runner_error"),
                resultIndexes(plan),
                plan,
            )
        }

    @Test
    fun `each probe is guarded by the record's own mode and the runner probes compare with the record's own check id`() = testApplication {
        usePostgresTestcontainer()
        val plan = planOverSkewedData().whole
        // The guards are one-time filters on the outer record's mode: a record runs only the probe its mode reads.
        assertTrue(Regex("One-Time Filter: .*r\\.mode.*'MANUAL'").containsMatchIn(plan), plan)
        assertTrue(Regex("One-Time Filter: .*r\\.mode.*'AUTOMATED'").containsMatchIn(plan), plan)
        // V55: the probes compare with the RECORD's own check id, never a joined rule's.
        assertTrue(Regex("check_id\\)::text = \\(r\\.check_id\\)::text").containsMatchIn(plan), plan)
    }

    @Test
    fun `a read naming its rules is driven by the open-records index on those rules, with the same probes`() = testApplication {
        usePostgresTestcontainer()
        val plan = planOverSkewedData().named
        assertOuterIsNotASeqScan(plan)
        assertTrue("uq_conformance_records_open" in plan, plan)
        // The named rules' ids are the index condition: only their open records are fetched, whatever the rest of the table holds.
        assertTrue(Regex("Index Cond: \\(rule_id = ANY").containsMatchIn(plan), plan)
        assertFalse("idx_conformance_records_closed" in plan, plan)
        assertFalse(Regex("Seq Scan on conformance_results").containsMatchIn(plan), plan)
        assertFalse(Regex("Sort Key: .*checked_at").containsMatchIn(plan), plan)
        assertEquals(
            setOf("idx_conformance_results_record", "idx_conformance_results_runner_decisive", "idx_conformance_results_runner_error"),
            resultIndexes(plan),
            plan,
        )
    }
}
