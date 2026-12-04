package ch.nokillswit

import ch.nokillswit.conformance.HISTORY_TWIN_ENTITIES_SQL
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
 * The plan of the history's twin lookup (`HISTORY_TWIN_ENTITIES_SQL`, 2.46.0, V61) under the DEFAULT planner settings, pinned on the
 * SHIPPED text with its placeholders bound to literals. Soft-deleted entities are the bulk of `entities` over time (here 30,000 of one
 * blueprint, ANALYZEd), so finding the deleted twins of ONE identity must go through `idx_entities_deleted_identity`, never read the
 * blueprint's rows. Written inside a transaction rolled back after the EXPLAIN, under synthetic identifiers.
 */
class ConformanceHistoryPlanTest {
    private class RollBackAfterPlan : RuntimeException()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    @Test
    fun `the deleted-twin lookup reaches one identity through the V61 index, never the blueprint's rows`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cf-hist-plan", UserRole.ADMIN)
        val bp = unique("bp-cf-hp")
        val tag = unique("hist").replace("-", "")
        var plan = ""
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
                    tx.exec("ANALYZE entities")
                    val blueprintId = tx.exec(
                        "SELECT blueprint_id FROM entities WHERE id = $probeId",
                        explicitStatementType = StatementType.SELECT,
                    ) { it.get(0, Int::class.javaObjectType) }?.toList().orEmpty().filterNotNull().single()
                    val literals = ArrayDeque(listOf("$blueprintId", "'$tag-77'"))
                    val sql = HISTORY_TWIN_ENTITIES_SQL.map { if (it == '?') literals.removeFirst() else it.toString() }.joinToString("")
                    plan = tx.exec("EXPLAIN $sql", explicitStatementType = StatementType.SELECT) {
                        it.get(0, String::class.java).orEmpty()
                    }?.toList().orEmpty().filterNotNull().joinToString("\n")
                    throw RollBackAfterPlan()
                }
            } catch (_: RollBackAfterPlan) {
                // Expected: the plan is read, the data goes.
            }
        } finally {
            TestEntities.remove(*probeNames.toTypedArray())
            TestBlueprints.remove(bp)
        }
        assertTrue(
            Regex("(Index (Only )?Scan using|Bitmap Index Scan on) idx_entities_deleted_identity").containsMatchIn(plan),
            plan,
        )
        assertFalse(Regex("Seq Scan on entities").containsMatchIn(plan), plan)
    }
}
