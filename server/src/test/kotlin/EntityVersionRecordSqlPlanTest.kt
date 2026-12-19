package ch.nokillswit

import ch.nokillswit.entities.RECORD_ENTITY_VERSION_SQL
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.BeforeClass

/**
 * The plan of the version recorder (`RECORD_ENTITY_VERSION_SQL`, 2.70.0) under the DEFAULT planner settings, pinned on the SHIPPED text
 * with
 * its placeholders bound to literals. It runs once per version-making write, so it must reach one entity's versions through the primary key
 * (`pk_entity_versions`: the `MAX(version)` probe and the prune range) and never read the whole table, however many entities and versions
 * the table holds (here 2,000 entities x 50 versions, ANALYZEd). Seeded, ANALYZEd and EXPLAINed in ONE transaction that is rolled back
 * (`explainOverSeededData`); the entity ids are synthetic (`replica` role: no foreign keys), so no real row is touched.
 */
class EntityVersionRecordSqlPlanTest {
    companion object {
        @BeforeClass
        @JvmStatic
        fun startFixture() = startPlanTestFixture()
    }

    @Test
    fun `the recorder reaches one entity's versions through the primary key, never a scan of the table`() = testApplication {
        usePostgresTestcontainer()
        val actor = TestUsers.seed(uniqueEmail("vplan"), "pw")
        val base = 900_000_000
        val plan = explainOverSeededData(
            analyze = listOf("entity_versions"),
            seed = {
                exec(
                    """
                    INSERT INTO entity_versions (entity_id, version, created_by, created_at, origin, changed_fields, identifier, title, document)
                    SELECT $base + e, v, $actor, 1, 'EDIT', 1, 'i' || e, 't', '{"properties":{},"relations":{}}'
                    FROM generate_series(1, 2000) AS e CROSS JOIN generate_series(1, 50) AS v
                    """.trimIndent(),
                )
            },
            explain = {
                // The placeholders in order: the History entry, the actor, the instant, the origin, the count, the entity id, the number
                // kept.
                explain(bindPlanLiterals(RECORD_ENTITY_VERSION_SQL.trimIndent(), "NULL", "$actor", "5", "'EDIT'", "1", "${base + 1000}",
                    "50"))
            },
        )
        assertTrue("pk_entity_versions" in plan, plan)
        assertFalse(Regex("Seq Scan on entity_versions").containsMatchIn(plan), plan)
    }
}
