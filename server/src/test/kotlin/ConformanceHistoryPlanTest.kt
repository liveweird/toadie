package ch.nokillswit

import ch.nokillswit.conformance.HISTORY_COUNT_SQL
import ch.nokillswit.conformance.historyRowsSql
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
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
 * The plan of the history's SHIPPED count and rows statements (`HISTORY_COUNT_SQL` and `historyRowsSql`, 2.46.0, V61), which carry the
 * record resolution and the deleted-twin lookup as subqueries, under the DEFAULT planner settings, with their placeholders bound to
 * literals. Soft-deleted entities are the bulk of `entities` over time (here 30,000 of one blueprint, ANALYZEd), so finding the deleted
 * twins of ONE identity must go through `idx_entities_deleted_identity` in BOTH statements, never read the blueprint's rows, and (33,000
 * records of other identities seeded) the rule's records through the partial record indexes, never a scan of the table. Written
 * inside a transaction rolled back after the EXPLAINs, under synthetic identifiers.
 */
class ConformanceHistoryPlanTest {
    private class RollBackAfterPlan : RuntimeException()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    @Test
    fun `the shipped count and rows statements reach a deleted identity through the V61 index, never blueprint rows`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cf-hist-plan", UserRole.ADMIN)
        val bp = unique("bp-cf-hp")
        val tag = unique("hist").replace("-", "")
        val reporter = TestUsers.seed(uniqueEmail("cf-hist-plan-by"), "pw")
        var countPlan = ""
        var rowsPlan = ""
        val probeNames = mutableListOf<String>()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            // One live entity just to learn the blueprint's id and a valid creator.
            val probe = unique("ent-cf-hp")
            probeNames += probe
            val probeId = admin.postJson("/api/v1/entities", runnerEntity(bp, probe)).body<EntityResponse>().id
            try {
                suspendTransaction(sharedDatabaseForTests()) {
                    val tx = TransactionManager.current()
                    tx.exec(
                        """
                        INSERT INTO entities (blueprint_id, identifier, title, document, created_by, created_at, updated_at, marked_as_deleted)
                        SELECT e.blueprint_id, '$tag-' || g, 't', e.document, e.created_by, 1, 1, TRUE
                        FROM entities e CROSS JOIN generate_series(1, 30000) AS g WHERE e.id = $probeId
                        """.trimIndent(),
                    )
                    // Closed history is the bulk of `conformance_records`: 300 rules x 10 entities x (1 open + 10 closed) = 33,000 rows
                    // (each with a result) of OTHER identities: a table scan of the records must be the unattractive plan.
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
                        INSERT INTO conformance_records (rule_id, entity_id, entered_at, left_at, mode, check_id, freshness_days)
                        SELECT u.id, e.id, 1, CASE WHEN h = 0 THEN NULL ELSE 2 END, 'AUTOMATED', 'chk', 7
                        FROM conformance_rules u
                        CROSS JOIN (SELECT id FROM entities WHERE identifier LIKE '$tag-%' ORDER BY id LIMIT 10) e
                        CROSS JOIN generate_series(0, 10) AS h
                        WHERE u.key LIKE '$tag-%'
                        """.trimIndent(),
                    )
                    // Every record holds a RUNNER result: the planner may drive from either table, and a scan of the records is its way out
                    // if the partial indexes are not provable for the statement.
                    tx.exec(
                        """
                        INSERT INTO conformance_results
                            (record_id, source, verdict, checked_at, reporter_id, reporter_name, created_at, check_id, run_id)
                        SELECT r.id, 'RUNNER', 'PASS', 1, $reporter, 'ci', 1, 'chk', 'run-' || r.id
                        FROM conformance_records r JOIN conformance_rules u ON u.id = r.rule_id WHERE u.key LIKE '$tag-%'
                        """.trimIndent(),
                    )
                    listOf("entities", "conformance_rules", "conformance_records", "conformance_results").forEach { tx.exec("ANALYZE $it") }
                    val ruleId = tx.exec(
                        "SELECT min(id) FROM conformance_rules WHERE key LIKE '$tag-%'",
                        explicitStatementType = StatementType.SELECT,
                    ) { it.get(0, Int::class.javaObjectType) }?.toList().orEmpty().filterNotNull().single()
                    val blueprintId = tx.exec(
                        "SELECT blueprint_id FROM entities WHERE id = $probeId",
                        explicitStatementType = StatementType.SELECT,
                    ) { it.get(0, Int::class.javaObjectType) }?.toList().orEmpty().filterNotNull().single()
                    suspend fun explain(shipped: String, vararg bound: String): String {
                        val literals = ArrayDeque(bound.toList())
                        val sql = shipped.map { if (it == '?') literals.removeFirst() else it.toString() }.joinToString("")
                        check(literals.isEmpty()) { "unused literals: $literals" }
                        return tx.exec("EXPLAIN $sql", explicitStatementType = StatementType.SELECT) {
                            it.get(0, String::class.java).orEmpty()
                        }?.toList().orEmpty().filterNotNull().joinToString("\n")
                    }
                    // The placeholders in order: source, rule id, live entity, blueprint, identifier (then limit and offset).
                    val filter = arrayOf("'RUNNER'", "$ruleId", "$probeId", "$blueprintId", "'$tag-77'")
                    countPlan = explain(HISTORY_COUNT_SQL, *filter)
                    rowsPlan = explain(
                        historyRowsSql(PageRequest(1, 20, listOf(SortField("checkedAt", true), SortField("id", true)))),
                        *filter,
                        "20",
                        "0",
                    )
                    throw RollBackAfterPlan()
                }
            } catch (_: RollBackAfterPlan) {
                // Expected: the plan is read, the data goes.
            }
        } finally {
            TestEntities.remove(*probeNames.toTypedArray())
            TestBlueprints.remove(bp)
        }
        listOf("count" to countPlan, "rows" to rowsPlan).forEach { (statement, plan) ->
            assertTrue(
                Regex("(Index (Only )?Scan using|Bitmap Index Scan on) idx_entities_deleted_identity").containsMatchIn(plan),
                "$statement: $plan",
            )
            assertFalse(Regex("Seq Scan on entities").containsMatchIn(plan), "$statement: $plan")
            // The records come through the two partial indexes (the open and the closed one), never a read of the whole table.
            assertFalse(Regex("Seq Scan on conformance_records").containsMatchIn(plan), "$statement: $plan")
            assertTrue(
                Regex("(Index (Only )?Scan using|Bitmap Index Scan on) (uq_conformance_records_open|idx_conformance_records_closed)")
                    .containsMatchIn(plan),
                "$statement: $plan",
            )
        }
    }
}
