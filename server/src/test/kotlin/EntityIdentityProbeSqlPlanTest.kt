package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.entities.ENTITY_IDENTITY_PROBE_SQL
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
 * The plan of the narrowed read's SHIPPED identity probe (`ENTITY_IDENTITY_PROBE_SQL`, 2.60.0), under the DEFAULT planner settings, with
 * its one JSON parameter bound to a literal: 40,000 active entities of the probed blueprint (and 40,000 soft-deleted ones of another),
 * ANALYZEd, so a wanted identity MUST be found through `uq_entities_blueprint_identifier_active` (`blueprint_id, lower(identifier)`,
 * V28) — one index probe per wanted identity — and never by reading the blueprint's rows. A page that names a hundred identities and a
 * page that names one share the one statement text. Seeded, ANALYZEd and EXPLAINed in ONE rolled-back transaction
 * (`explainOverSeededData`), under synthetic identifiers.
 */
class EntityIdentityProbeSqlPlanTest {
    companion object {
        /** The container, Flyway and app-boot cost is the class's, not the first testcase's (`startPlanTestFixture`). */
        @BeforeClass
        @JvmStatic
        fun startFixture() = startPlanTestFixture()
    }

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    @Test
    fun `the shipped identity probe reaches an entity through the unique identifier index, never the blueprint's rows`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("ent-probe-plan", UserRole.ADMIN)
        val bp = unique("bp-probe")
        val tag = unique("probe").replace("-", "")
        val probeNames = mutableListOf<String>()
        val plans: List<String>
        try {
            admin.postJson("/api/v1/blueprints", BlueprintRequest(identifier = bp, title = "T", schema = BlueprintSchema()))
            val probe = unique("ent-probe")
            probeNames += probe
            val probeId = admin.postJson("/api/v1/entities", EntityRequest(bp, probe, "Probe")).body<EntityResponse>().id
            plans = explainOverSeededData(
                analyze = listOf("entities"),
                seed = {
                    exec(
                        """
                        INSERT INTO entities (blueprint_id, identifier, title, document, created_by, created_at, updated_at, marked_as_deleted)
                        SELECT e.blueprint_id, '$tag-' || g, 't', e.document, e.created_by, 1, 1, FALSE
                        FROM entities e CROSS JOIN generate_series(1, 40000) AS g WHERE e.id = $probeId
                        """.trimIndent(),
                    )
                    exec(
                        """
                        INSERT INTO entities (blueprint_id, identifier, title, document, created_by, created_at, updated_at, marked_as_deleted)
                        SELECT e.blueprint_id, '$tag-gone-' || g, 't', e.document, e.created_by, 1, 1, TRUE
                        FROM entities e CROSS JOIN generate_series(1, 40000) AS g WHERE e.id = $probeId
                        """.trimIndent(),
                    )
                },
                explain = {
                    val blueprintId = int("SELECT blueprint_id FROM entities WHERE id = $probeId")
                    // The one placeholder: the JSON text of the wanted identities (case variants of stored ones, and missing ones).
                    fun wanted(n: Int) = """{"b":$blueprintId,"i":"${tag.uppercase()}-${n * 7}","c":${n % 2}}"""
                    fun json(count: Int) = (1..count).joinToString(",", "[", "]") { wanted(it) }
                    listOf(1, 100).map { explain(bindPlanLiterals(ENTITY_IDENTITY_PROBE_SQL, "'${json(it)}'")) }
                },
            )
        } finally {
            TestEntities.remove(*probeNames.toTypedArray())
            TestBlueprints.remove(bp)
        }
        plans.forEach { plan ->
            assertTrue(
                Regex("(Index (Only )?Scan using|Bitmap Index Scan on) uq_entities_blueprint_identifier_active").containsMatchIn(plan),
                plan,
            )
            assertFalse(Regex("Seq Scan on entities").containsMatchIn(plan), plan)
        }
    }
}
