package ch.nokillswit

import ch.nokillswit.conformance.REOPEN_RECORDS_SQL
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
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
 * The plan of the reconciler's reopen statement (`REOPEN_RECORDS_SQL`, 2.42.1) under the DEFAULT planner settings, pinned on the SHIPPED
 * text with its placeholders bound to literals (the values never change the plan's shape). Closed history is the bulk of
 * `conformance_records` (here: 300 rules x 6 entities x 40 closed rows, ANALYZEd), so the probe for one rule must reach its closed
 * records through `idx_conformance_records_closed` (V56) and never read the whole table. Written inside a transaction that is rolled
 * back after the EXPLAIN, under synthetic keys (`reopen-...`) that cannot meet a real rule.
 */
class ConformanceReopenPlanTest {
    private class RollBackAfterPlan : RuntimeException()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    @Test
    fun `the reopen probe reaches the closed records of one rule through the V56 index, never a scan of the table`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cf-reopen-plan", UserRole.ADMIN)
        val reporter = TestUsers.seed(uniqueEmail("cf-reopen-plan-by"), "pw")
        val bp = unique("bp-cf-rp")
        val names = List(6) { unique("ent-cf-rp$it") }
        val tag = unique("reopen").replace("-", "")
        var plan = ""
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val ids = names.map { admin.postJson("/api/v1/entities", runnerEntity(bp, it)).body<EntityResponse>().id }
            try {
                suspendTransaction(sharedDatabaseForTests()) {
                    val tx = TransactionManager.current()
                    tx.exec(
                        """
                        INSERT INTO conformance_rules
                            (key, adr_id, revision, name, status, url, scope_query, mode, document, pushed_by, created_at, updated_at,
                             check_id, freshness_days)
                        SELECT '$tag-' || g, g, 1, 'skew', 'ACTIVE', 'https://hammurabi.example.com/adrs/1', 'MATCH (s) RETURN s',
                               'AUTOMATED', '{}', $reporter, 1, 1, 'chk', 7
                        FROM generate_series(1, 300) AS g
                        """.trimIndent(),
                    )
                    tx.exec(
                        """
                        INSERT INTO conformance_records
                            (rule_id, entity_id, entered_at, left_at, mode, check_id, freshness_days)
                        SELECT u.id, e.id, 1, 2, u.mode, u.check_id, u.freshness_days
                        FROM conformance_rules u CROSS JOIN (SELECT unnest(ARRAY[${ids.joinToString(", ")}]) AS id) e
                        CROSS JOIN generate_series(1, 40) AS h
                        WHERE u.key LIKE '$tag-%'
                        """.trimIndent(),
                    )
                    listOf("conformance_rules", "conformance_records", "conformance_results").forEach { tx.exec("ANALYZE $it") }
                    val ruleId = tx.exec(
                        "SELECT min(id) FROM conformance_rules WHERE key LIKE '$tag-%'",
                        explicitStatementType = StatementType.SELECT,
                    ) { it.get(0, Int::class.javaObjectType) }?.toList().orEmpty().filterNotNull().single()
                    // The placeholders in order: the joiners (jsonb), the rule id, the time, then the rule's own mode, check id,
                    // freshness days and cadence days.
                    val joiners = ids.joinToString(",", "[", "]") { """{"e":$it,"t":"[]"}""" }
                    val literals = ArrayDeque(listOf("'$joiners'", "$ruleId", "5", "'AUTOMATED'", "'chk'", "7", "NULL"))
                    val sql = REOPEN_RECORDS_SQL.trimIndent()
                        .map { if (it == '?') literals.removeFirst() else it.toString() }.joinToString("")
                    plan = tx.exec("EXPLAIN $sql", explicitStatementType = StatementType.SELECT) {
                        it.get(0, String::class.java).orEmpty()
                    }?.toList().orEmpty().filterNotNull().joinToString("\n")
                    throw RollBackAfterPlan()
                }
            } catch (_: RollBackAfterPlan) {
                // Expected: the plan is read, the data goes.
            }
        } finally {
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
        assertTrue(
            Regex("(Index (Only )?Scan using|Bitmap Index Scan on) idx_conformance_records_closed").containsMatchIn(plan),
            plan,
        )
        assertFalse(Regex("Seq Scan on conformance_records").containsMatchIn(plan), plan)
    }
}
