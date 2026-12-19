package ch.nokillswit

import ch.nokillswit.entities.FIELD_HISTORY_SQL
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.BeforeClass

/**
 * The plan of the field history (`FIELD_HISTORY_SQL`, 2.71.0) under the DEFAULT planner settings, pinned on the SHIPPED text with its
 * placeholders bound to literals: it reads ONE entity's versions through the primary key (`pk_entity_versions`) however many entities and
 * versions the table holds (here 2,000 entities x 50 versions, ANALYZEd), and never scans the whole table. Seeded, ANALYZEd and EXPLAINed
 * in ONE rolled-back transaction (`explainOverSeededData`); the entity ids are synthetic (`replica` role: no foreign keys).
 */
class EntityVersionFieldSqlPlanTest {
    companion object {
        @BeforeClass
        @JvmStatic
        fun startFixture() = startPlanTestFixture()
    }

    @Test
    fun `the field history reaches one entity's versions through the primary key, never a scan of the table`() = testApplication {
        usePostgresTestcontainer()
        val actor = TestUsers.seed(uniqueEmail("vfplan"), "pw")
        val base = 900_000_000
        val plan = explainOverSeededData(
            analyze = listOf("entity_versions", "entities"),
            seed = {
                // the entities (the query joins the ACTIVE entity row by its primary key; `replica` role: no foreign keys)
                exec(
                    """
                    INSERT INTO entities (id, blueprint_id, identifier, title, document, created_by, created_at, updated_at)
                    SELECT $base + e, 1, 'i' || e, 't', '{}', $actor, 1, 1 FROM generate_series(1, 2000) AS e
                    """.trimIndent(),
                )
                exec(
                    """
                    INSERT INTO entity_versions (entity_id, version, created_by, created_at, origin, changed_fields, identifier, title, document)
                    SELECT $base + e, v, $actor, 1, 'EDIT', 1, 'i' || e, 't', '{"properties":{"p":"x"},"relations":{}}'
                    FROM generate_series(1, 2000) AS e CROSS JOIN generate_series(1, 50) AS v
                    """.trimIndent(),
                )
            },
            explain = {
                // The placeholders in order: the group, the id, the unreadable-text pattern, the entity id,
                // the sort sign, the page size, the offset.
                explain(bindPlanLiterals(FIELD_HISTORY_SQL.trimIndent(), "'properties'", "'p'", "'x'", "${base + 1000}", "-1", "100", "0"))
            },
        )
        assertTrue("pk_entity_versions" in plan, plan)
        assertFalse(Regex("Seq Scan on entity_versions").containsMatchIn(plan), plan)
        assertFalse(Regex("Seq Scan on entities").containsMatchIn(plan), plan)
    }
}
