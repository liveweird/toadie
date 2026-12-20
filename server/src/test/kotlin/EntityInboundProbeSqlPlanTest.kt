package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.entities.ENTITY_INBOUND_PROBE_SQL
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.BeforeClass

/**
 * The plan of the narrowed read's SHIPPED inbound probe (`ENTITY_INBOUND_PROBE_SQL`, 2.82.0), under the DEFAULT planner settings, with its
 * two JSON parameters bound to literals: 40,000 active entities of the source blueprint, each naming a target of its own (and 40,000
 * soft-deleted ones), ANALYZEd, so the rows naming a page's entities MUST be found through `idx_entities_relation_targets` (V66) and never
 * by reading the source blueprint's rows. Seeded, ANALYZEd and EXPLAINed in ONE rolled-back transaction (`explainOverSeededData`), under
 * synthetic identifiers.
 */
class EntityInboundProbeSqlPlanTest {
    companion object {
        /** The container, Flyway and app-boot cost is the class's, not the first testcase's (`startPlanTestFixture`). */
        @BeforeClass
        @JvmStatic
        fun startFixture() = startPlanTestFixture()
    }

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    @Test
    fun `the shipped inbound probe reaches the naming rows through the relation targets index, never the source blueprint's rows`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("ent-inbound-plan", UserRole.ADMIN)
            val bp = unique("bp-inbound")
            val tag = unique("inbound").replace("-", "")
            val probe = unique("ent-inbound")
            val plans: List<String>
            try {
                admin.postJson("/api/v1/blueprints", BlueprintRequest(identifier = bp, title = "T", schema = BlueprintSchema()))
                val probeId = admin.postJson("/api/v1/entities", EntityRequest(bp, probe, "Probe")).body<EntityResponse>().id
                plans = explainOverSeededData(
                    analyze = listOf("entities"),
                    seed = {
                        for (deleted in listOf("FALSE", "TRUE")) {
                            exec(
                                """
                                INSERT INTO entities (blueprint_id, identifier, title, document, created_by, created_at, updated_at, marked_as_deleted)
                                SELECT e.blueprint_id, '$tag-$deleted-' || g, 't', '{"properties":{},"relations":{"to":"$tag-t' || g || '"}}',
                                       e.created_by, 1, 1, $deleted
                                FROM entities e CROSS JOIN generate_series(1, 40000) AS g WHERE e.id = $probeId
                                """.trimIndent(),
                            )
                        }
                    },
                    explain = {
                        val blueprintId = int("SELECT blueprint_id FROM entities WHERE id = $probeId")
                        fun targets(count: Int) = (1..count).joinToString(",", "[", "]") { "\"$tag-t${it * 7}\"" }
                        listOf(1, 100).map { explain(bindPlanLiterals(ENTITY_INBOUND_PROBE_SQL, "'${targets(it)}'", "'[$blueprintId]'")) }
                    },
                )
            } finally {
                TestEntities.remove(probe)
                TestBlueprints.remove(bp)
            }
            plans.forEach { plan ->
                assertTrue("Bitmap Index Scan on idx_entities_relation_targets" in plan, plan)
                assertFalse(Regex("Seq Scan on entities").containsMatchIn(plan), plan)
            }
        }
}
