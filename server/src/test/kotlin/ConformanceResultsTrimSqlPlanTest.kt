package ch.nokillswit

import ch.nokillswit.conformance.TRIM_RESULTS_SQL
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.BeforeClass

/**
 * The plan of the results trim (`TRIM_RESULTS_SQL`, 2.88.0), pinned on the SHIPPED text with its placeholders bound to literals, under the
 * DEFAULT planner settings. It runs once per attestation and per runner batch, so it must reach only the touched `(record, source)` pairs'
 * rows through `idx_conformance_results_record` (`record_id, source, checked_at DESC, id DESC`), never read the whole table, however many
 * records and results it holds (here 2,000 records x 60 results, ANALYZEd). It is EXPLAINed twice: first without
 * `PlanSession.markVacuumed` (the realistic floor, whose only pins are the record index and no sequential scan, bitmap scans accepted),
 * then with it (a live table under autovacuum has a fresh visibility map: the BEST case, an index(-only) scan with no Sort). Seeded,
 * ANALYZEd and EXPLAINed in ONE transaction that is rolled back (`explainOverSeededData`); the record ids are synthetic (`replica`
 * role: no foreign keys), so no real row is touched.
 */
class ConformanceResultsTrimSqlPlanTest {
    companion object {
        @BeforeClass
        @JvmStatic
        fun startFixture() = startPlanTestFixture()
    }

    @Test
    fun `the trim reaches only the touched pairs' rows through the record index, never a scan of the table`() = testApplication {
        usePostgresTestcontainer()
        val actor = TestUsers.seed(uniqueEmail("trimplan-cf"), "pw")
        val base = 900_000_000
        val (floor, plan) = explainOverSeededData(
            analyze = listOf("conformance_results"),
            seed = {
                exec(
                    """
                    INSERT INTO conformance_results
                        (record_id, source, verdict, checked_at, reporter_id, reporter_name, created_at, check_id, run_id)
                    SELECT $base + r, 'RUNNER', CASE WHEN v % 7 = 0 THEN 'PASS' ELSE 'ERROR' END, v, $actor, 'ci', v, 'chk', 'run-' || v
                    FROM generate_series(1, 2000) AS r CROSS JOIN generate_series(1, 60) AS v
                    """.trimIndent(),
                )
            },
            explain = {
                // The placeholders in order: the record ids, the sources (comma-joined, pair by pair), the number kept, the write's own
                // result id, its (reporter, run id).
                val records = (1..200).joinToString(",") { "${base + it}" }
                val sources = (1..200).joinToString(",") { "RUNNER" }
                val bound = bindPlanLiterals(TRIM_RESULTS_SQL.trimIndent(), "'$records'", "'$sources'", "50", "NULL", "NULL", "'run-1'")
                val unvacuumed = explain(bound)
                markVacuumed("conformance_results")
                unvacuumed to explain(bound)
            },
        )
        // The realistic floor (no visibility map): any scan the planner picks, the record index serves it and the table is not read whole.
        assertTrue(Regex("(Index (Only )?Scan using|Bitmap Index Scan on) idx_conformance_results_record").containsMatchIn(floor), floor)
        assertFalse(Regex("Seq Scan on conformance_results").containsMatchIn(floor), floor)
        assertTrue(Regex("Index (Only )?Scan using idx_conformance_results_record").containsMatchIn(plan), plan)
        // The window is read in index order and skipped: no sort, no window function, over any of the 120,000 rows.
        assertFalse(Regex("\\bSort\\b|WindowAgg").containsMatchIn(plan), plan)
        assertFalse(Regex("Seq Scan on conformance_results").containsMatchIn(plan), plan)
    }
}
