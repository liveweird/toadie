package ch.nokillswit

import ch.nokillswit.conformance.CURRENT_AUTOMATED_RECORDS
import ch.nokillswit.conformance.CURRENT_MANUAL_RECORDS
import ch.nokillswit.conformance.newestAttestationSql
import ch.nokillswit.conformance.newestRunnerHeadSql
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The plans of the two WORKSPACE-WIDE head statements behind `$violations` (`ConformanceQueryFacts.kt`), pinned on the SHIPPED texts
 * (`newestAttestationSql(CURRENT_MANUAL_RECORDS)`, `newestRunnerHeadSql(CURRENT_AUTOMATED_RECORDS)`) under the DEFAULT planner settings —
 * the point is what the planner picks, so nothing is forced off. The data is skewed like a long-lived deployment and ANALYZEd: two records
 * with 20 000 mixed results each, a few thousand open records of ACTIVE rules in both modes, a bulk of CLOSED history many times larger,
 * and the records of a withdrawn rule. It is written INSIDE a transaction that is rolled back after the EXPLAINs, under synthetic keys
 * (`skew-…`) that cannot meet a real rule. The cost must be O(open records): the outer access is never a sequential scan of every record
 * ever written, and results are reached by an index-ordered top-1 per record, never a scan or a sort of them.
 */
class ConformanceQueryFactsPlanTest {
    private class RollBackAfterPlan : RuntimeException()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private class Plans(val manual: String, val automated: String)

    private suspend fun ApplicationTestBuilder.plansOverSkewedData(): Plans {
        val admin = seededClient("cf-qf-plan", UserRole.ADMIN)
        val reporter = TestUsers.seed(uniqueEmail("cf-qf-plan-rep"), "pw")
        val bp = unique("bp-cf-qfp")
        val names = List(6) { unique("ent-cf-qfp$it") }
        val tag = unique("skew").replace("-", "")
        var manual = ""
        var automated = ""
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val ids = names.map { admin.postJson("/api/v1/entities", runnerEntity(bp, it)).body<EntityResponse>().id }
            val entityList = ids.joinToString(", ")
            try {
                suspendTransaction(sharedDatabaseForTests()) {
                    val tx = TransactionManager.current()
                    // 400 AUTOMATED and 400 MANUAL ACTIVE rules, and 100 WITHDRAWN ones.
                    tx.exec(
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
                    tx.exec(
                        """
                        INSERT INTO conformance_records (rule_id, entity_id, entered_at, mode, check_id, freshness_days, cadence_days)
                        SELECT u.id, e.id, 1, u.mode, u.check_id, u.freshness_days, u.cadence_days
                        FROM conformance_rules u CROSS JOIN (SELECT unnest(ARRAY[$entityList]) AS id) e
                        WHERE u.key LIKE '$tag-%'
                        """.trimIndent(),
                    )
                    // CLOSED history: the same pairs re-entered and left 40 times, many times the open count.
                    tx.exec(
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
                    tx.exec(
                        """
                        INSERT INTO conformance_results
                            (record_id, source, verdict, checked_at, note, reporter_id, reporter_name, created_at)
                        SELECT r.id, 'ATTESTATION', CASE WHEN g % 2 = 0 THEN 'PASS' ELSE 'FAIL' END, 1000 + g, 'x', $reporter, 'r', 1000 + g
                        FROM (SELECT r.id FROM conformance_records r JOIN conformance_rules u ON u.id = r.rule_id
                              WHERE u.key = '$tag-1' AND r.left_at IS NULL ORDER BY r.id LIMIT 1) r
                        CROSS JOIN generate_series(1, 20000) AS g
                        """.trimIndent(),
                    )
                    tx.exec(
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
                    val tables = listOf("rules", "records", "results", "waivers").map { "conformance_$it" } +
                        listOf("entities", "blueprints")
                    tables.forEach { tx.exec("ANALYZE $it") }
                    suspend fun explain(sql: String) =
                        tx.exec("EXPLAIN $sql", explicitStatementType = StatementType.SELECT) { it.get(0, String::class.java).orEmpty() }
                            ?.toList().orEmpty().filterNotNull().joinToString("\n")
                    // The attestation statement's placeholders (source, two verdicts) bound to literals; the values never change a plan.
                    val literals = ArrayDeque(listOf("'ATTESTATION'", "'PASS'", "'FAIL'"))
                    val manualSql = newestAttestationSql(CURRENT_MANUAL_RECORDS)
                        .map { if (it == '?') literals.removeFirst() else it.toString() }.joinToString("")
                    manual = explain(manualSql)
                    automated = explain(newestRunnerHeadSql(CURRENT_AUTOMATED_RECORDS))
                    throw RollBackAfterPlan()
                }
            } catch (_: RollBackAfterPlan) {
                // Expected: the plans are read, the data goes.
            }
        } finally {
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
        return Plans(manual, automated)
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

    @Test
    fun `the workspace-wide attestation head is an O(open) walk with an index-ordered top-1 per record`() = testApplication {
        usePostgresTestcontainer()
        val plan = plansOverSkewedData().manual
        assertOuterIsNotASeqScan(plan)
        assertTrue(Regex("Index (Only )?Scan using idx_conformance_results_record on conformance_results").containsMatchIn(plan), plan)
        assertTrue("Limit" in plan, plan)
        assertFalse(Regex("Seq Scan on conformance_results").containsMatchIn(plan), plan)
        assertFalse(Regex("Sort Key: .*checked_at").containsMatchIn(plan), plan)
    }

    @Test
    fun `the workspace-wide runner head probes both partial indexes per record, on the record's own check id`() = testApplication {
        usePostgresTestcontainer()
        val plan = plansOverSkewedData().automated
        assertOuterIsNotASeqScan(plan)
        assertTrue(
            Regex("Index (Only )?Scan using idx_conformance_results_runner_decisive on conformance_results").containsMatchIn(plan),
            plan,
        )
        assertTrue(
            Regex("Index (Only )?Scan using idx_conformance_results_runner_error on conformance_results").containsMatchIn(plan),
            plan,
        )
        assertFalse(Regex("Seq Scan on conformance_results").containsMatchIn(plan), plan)
        assertFalse(Regex("Sort Key: .*checked_at").containsMatchIn(plan), plan)
        // V55: the probes compare with the RECORD's own check id, never a joined rule's.
        assertTrue(Regex("check_id\\)::text = \\(r\\.check_id\\)::text").containsMatchIn(plan), plan)
    }
}
