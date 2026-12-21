package ch.nokillswit

import ch.nokillswit.conformance.CHECK_IDS_IN_REACH_SQL
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.statements.StatementType
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.BeforeClass

/**
 * The plan of a BOUND report key's reach lookup (`CHECK_IDS_IN_REACH_SQL`, T-CR-13, 2.90.0) under the DEFAULT planner settings, pinned on
 * the SHIPPED text with its one placeholder bound to a literal of 200 pairs (a batch's most: the values never change the plan's shape).
 * It runs under the conformance rules lock, once per batch, so for each pair the closed-record side must be an index probe of V68's
 * `idx_conformance_records_closed_check` and never a read of the rule's closed records (here ONE rule holds 12,000 of them, ten check ids
 * between them, and 299 others 40 each, ANALYZEd) or of the table, and the override side must ride the primary key (a rule's own, at most
 * 200). The pairs name a check id NO rule holds, the worst case: nothing short-circuits. Seeded, ANALYZEd and EXPLAINed in ONE transaction
 * that is rolled back (`explainOverSeededData`), under synthetic keys that cannot meet a real rule.
 */
class ConformanceReachSqlPlanTest {
    companion object {
        /** The container, Flyway and app-boot cost is the class's, not the first testcase's (`startPlanTestFixture`). */
        @BeforeClass
        @JvmStatic
        fun startFixture() = startPlanTestFixture()
    }

    private val entityBase = 900_000_000

    @Test
    fun `the reach probe reads closed records through the V68 index and overrides through the primary key`() = testApplication {
        usePostgresTestcontainer()
        val pusher = TestUsers.seed(uniqueEmail("cf-reach-plan"), "pw")
        val tag = "reach" + UUID.randomUUID().toString().replace("-", "").substring(0, 10)
        val (floor, plan) = explainOverSeededData(
            analyze = listOf("conformance_rules", "conformance_records", "conformance_overrides"),
            seed = {
                exec(
                    """
                    INSERT INTO conformance_rules
                        (key, adr_id, revision, name, status, url, scope_query, mode, document, pushed_by, created_at, updated_at,
                         check_id, freshness_days)
                    SELECT '$tag-' || g, g, 1, 'skew', 'ACTIVE', 'https://hammurabi.example.com/adrs/1', 'MATCH (s) RETURN s',
                           'AUTOMATED', '{}', $pusher, 1, 1, 'chk', 7
                    FROM generate_series(1, 300) AS g
                    """.trimIndent(),
                )
                // The first rule alone holds 12,000 closed records over ten check ids; the others hold 40 each.
                exec(
                    """
                    INSERT INTO conformance_records (rule_id, entity_id, entered_at, left_at, mode, check_id, freshness_days)
                    SELECT u.id, $entityBase + (h % 6), 1, 2, 'AUTOMATED', 'c' || (h % 10), 7
                    FROM conformance_rules u CROSS JOIN generate_series(1, 12000) AS h
                    WHERE u.key = '$tag-1'
                    """.trimIndent(),
                )
                exec(
                    """
                    INSERT INTO conformance_records (rule_id, entity_id, entered_at, left_at, mode, check_id, freshness_days)
                    SELECT u.id, $entityBase + (h % 6), 1, 2, 'AUTOMATED', 'c' || (h % 10), 7
                    FROM conformance_rules u CROSS JOIN generate_series(1, 40) AS h
                    WHERE u.key LIKE '$tag-%' AND u.key <> '$tag-1'
                    """.trimIndent(),
                )
                // Open records and overrides: every rule has 6 open ones; the first 20 rules hold 200 overrides each.
                exec(
                    """
                    INSERT INTO conformance_records (rule_id, entity_id, entered_at, mode, check_id, freshness_days)
                    SELECT u.id, $entityBase + h, 1, 'AUTOMATED', 'chk', 7
                    FROM conformance_rules u CROSS JOIN generate_series(1, 6) AS h WHERE u.key LIKE '$tag-%'
                    """.trimIndent(),
                )
                exec(
                    """
                    INSERT INTO conformance_overrides (rule_id, blueprint_key, identifier_key, mode, check_id, freshness_days)
                    SELECT u.id, 'bp', 'ent-' || h, 'AUTOMATED', 'o' || (h % 10), 3
                    FROM conformance_rules u CROSS JOIN generate_series(1, 200) AS h
                    WHERE u.key LIKE '$tag-%' AND u.adr_id <= 20
                    """.trimIndent(),
                )
            },
            explain = {
                val first = int("SELECT min(id) FROM conformance_rules WHERE key LIKE '$tag-%'")
                val pairs = (0 until 200).joinToString(",", "[", "]") { """{"r":${first + it},"c":"nobody"}""" }
                val bound = bindPlanLiterals(CHECK_IDS_IN_REACH_SQL.trimIndent(), "'$pairs'")
                val unvacuumed = explain(bound)
                markVacuumed("conformance_records", "conformance_overrides")
                unvacuumed to explain(bound)
            },
        )
        for (shown in listOf(floor, plan)) {
            assertTrue(Regex("Index (Only )?Scan using idx_conformance_records_closed_check").containsMatchIn(shown), shown)
            assertTrue("pk_conformance_overrides" in shown, shown)
            assertFalse(Regex("Seq Scan on conformance_(records|overrides)").containsMatchIn(shown), shown)
            assertFalse("idx_conformance_records_closed " in shown, "the rule's whole closed history must not be walked:\n$shown")
        }
    }

    /**
     * The shape the V68 index was NOT enough for on its own: few rules and a big closed history. With four rules the planner
     * has no reason to prefer a probe per pair over one pass, and (before the comparison moved out of the `LATERAL`) it chose
     * a sequential scan of the table for every one of the 200 pairs on pages that are not all-visible. Four rules, 20,000
     * closed records, one check id each, 200 pairs that all miss, in three states of the table: (a) ANALYZEd and never
     * vacuumed, (b) marked vacuumed, (c) marked vacuumed and then a quarter of the rows rewritten, with half of the pages no
     * longer all-visible (the `EXPLAIN (ANALYZE)` of this one is the real execution). Only `conformance_records` is judged
     * here: four rules' 800 overrides may as well be read whole, and the 300-rule test pins their primary key. The answers are
     * checked too: the first, a middle and the last key hit, and a miss before the first key, between two keys and past the
     * last key, for another rule's check id, and for rule id 0 (the id a never-pushed rule is asked under), do not.
     */
    @Test
    fun `with few rules and a large closed history the probe never scans the table, vacuumed or not, rewritten or not`() = testApplication {
        usePostgresTestcontainer()
        val pusher = TestUsers.seed(uniqueEmail("cf-reach-few"), "pw")
        val tag = "reachfew" + UUID.randomUUID().toString().replace("-", "").substring(0, 8)
        val shapes = explainOverSeededData(
            analyze = listOf("conformance_rules", "conformance_records", "conformance_overrides"),
            seed = {
                exec(
                    """
                    INSERT INTO conformance_rules
                        (key, adr_id, revision, name, status, url, scope_query, mode, document, pushed_by, created_at, updated_at,
                         check_id, freshness_days)
                    SELECT '$tag-' || g, g, 1, 'few', 'ACTIVE', 'https://hammurabi.example.com/adrs/1', 'MATCH (s) RETURN s',
                           'AUTOMATED', '{}', $pusher, 1, 1, 'c' || (g - 1), 7
                    FROM generate_series(1, 4) AS g
                    """.trimIndent(),
                )
                exec(
                    """
                    INSERT INTO conformance_records (rule_id, entity_id, entered_at, left_at, mode, check_id, freshness_days)
                    SELECT u.id, $entityBase + (h % 50), 1, 2, 'AUTOMATED', u.check_id, 7
                    FROM conformance_rules u CROSS JOIN generate_series(1, 5000) AS h WHERE u.key LIKE '$tag-%'
                    """.trimIndent(),
                )
                exec(
                    """
                    INSERT INTO conformance_overrides (rule_id, blueprint_key, identifier_key, mode, check_id, freshness_days)
                    SELECT u.id, 'bp', 'ent-' || h, 'AUTOMATED', 'o' || (h % 10), 3
                    FROM conformance_rules u CROSS JOIN generate_series(1, 200) AS h WHERE u.key LIKE '$tag-%'
                    """.trimIndent(),
                )
            },
            explain = {
                val ids = (1..4).map { int("SELECT id FROM conformance_rules WHERE key = '$tag-$it'") }
                fun json(pairs: List<Pair<Int, String>>) = pairs.joinToString(",", "[", "]") { (r, c) -> """{"r":$r,"c":"$c"}""" }
                fun bound(pairs: List<Pair<Int, String>>) = bindPlanLiterals(CHECK_IDS_IN_REACH_SQL.trimIndent(), "'${json(pairs)}'")
                // 200 pairs, all misses: before the first key, between two keys, past the last one, and another rule's check id.
                val misses = (0 until 200).map { n ->
                    ids[n % 4] to when (n % 4) {
                        0 -> "a$n"
                        1 -> "c0x$n"
                        2 -> "zz$n"
                        else -> "c0"
                    }
                }
                val probes = listOf(
                    ids[0] to "c0", ids[1] to "c1", ids[2] to "c2", ids[3] to "c3",
                    ids[0] to "a", ids[0] to "c0x", ids[3] to "zz", ids[0] to "c1", ids[3] to "c0", 0 to "c0",
                    // Through an override (ordinal 11) and a miss past its keys (12).
                    ids[1] to "o5", ids[2] to "o77",
                )
                suspend fun hits(): List<Long> = tx.exec(bound(probes), explicitStatementType = StatementType.SELECT) {
                    checkNotNull(it.get(0, Long::class.javaObjectType))
                }?.toList().orEmpty().filterNotNull().sorted()
                val missesSql = bound(misses)
                val unvacuumed = Triple(explain(missesSql), hits(), "never vacuumed")
                markVacuumed("conformance_records", "conformance_overrides")
                val vacuumed = Triple(explain(missesSql), hits(), "vacuumed")
                // The seed's synthetic entity ids have no rows: the foreign-key check of the rewritten rows is skipped as the seed's was.
                tx.exec("SET LOCAL session_replication_role = replica")
                tx.exec("UPDATE conformance_records SET team = '[\"rewritten\"]' WHERE id % 4 = 0")
                tx.exec("UPDATE pg_class SET relallvisible = relpages / 2 WHERE oid = 'conformance_records'::regclass")
                val rewritten = Triple(explain("(ANALYZE) $missesSql"), hits(), "a quarter rewritten after the vacuum")
                listOf(unvacuumed, vacuumed, rewritten)
            },
        )
        for ((plan, hits, state) in shapes) {
            assertEquals(listOf(1L, 2L, 3L, 4L, 11L), hits, "$state: first, middle, last key and an override hit")
            assertTrue(Regex("Index (Only )?Scan using idx_conformance_records_closed_check").containsMatchIn(plan), "$state:\n$plan")
            assertFalse("Seq Scan on conformance_records" in plan, "$state:\n$plan")
        }
    }
}
