package ch.nokillswit

import ch.nokillswit.catalog.CatalogFileEventService
import ch.nokillswit.entities.EntityEventService
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.BeforeClass

/**
 * The plans of the History append-and-trim statements (`EventLog.appendSql`, 2.88.0), pinned on the SHIPPED text with its placeholders
 * bound to literals, under the DEFAULT planner settings. They run once per entity or catalog write, so each must reach ONE record's
 * entries through V67's composite owner index (`idx_entity_events_entity_id`, `idx_catalog_file_events_file_id`: owner, id), and the
 * entity variant must probe `entity_versions` through an index (its primary key or V67's `idx_entity_versions_event`), never read either
 * whole table, however many records and entries it holds (here 2,000 owners x 60 entries, ANALYZEd). Each statement is EXPLAINed twice.
 * The first is over tables marked vacuumed (`PlanSession.markVacuumed` sets `relallvisible`, which a live table has under autovacuum and
 * the test container, with none, does not): the BEST case, a BACKWARDS (index-only) scan with no Sort. The second is without it, the
 * realistic floor, where the planner may prefer a bitmap scan plus a sort of about `kept` ids: it pins only that the trimmed table is
 * never read whole and the owner index is used (bitmap or index scans accepted). Seeded, ANALYZEd and EXPLAINed in ONE transaction that
 * is rolled back (`explainOverSeededData`); the owner ids are synthetic (`replica` role: no FKs).
 */
class EventLogTrimSqlPlanTest {
    companion object {
        @BeforeClass
        @JvmStatic
        fun startFixture() = startPlanTestFixture()
    }

    private val base = 900_000_000

    /** The realistic floor: whatever the planner picks, the owner's index serves the read and the table is never read whole. */
    private fun assertOwnerIndexNeverSeqScan(plan: String, table: String, index: String) {
        assertTrue(Regex("(Index (Only )?Scan( Backward)? using|Bitmap Index Scan on) $index").containsMatchIn(plan), plan)
        assertFalse(Regex("Seq Scan on $table").containsMatchIn(plan), plan)
    }

    @Test
    fun `the entity append-and-trim reads one entity's entries by index, and its versions by index`() = testApplication {
        usePostgresTestcontainer()
        val actor = TestUsers.seed(uniqueEmail("trimplan"), "pw")
        val sql = EntityEventService(sharedDatabaseForTests()).appendSql
        val (floor, plan) = explainOverSeededData(
            analyze = listOf("entity_events", "entity_versions"),
            seed = {
                exec(
                    """
                    INSERT INTO entity_events (entity_id, user_id, created_at, event_type, params)
                    SELECT $base + e, $actor, 1, CASE WHEN v = 1 THEN 'CREATED' ELSE 'UPDATED' END, '{}'
                    FROM generate_series(1, 2000) AS e CROSS JOIN generate_series(1, 60) AS v
                    """.trimIndent(),
                )
                exec(
                    """
                    INSERT INTO entity_versions (entity_id, version, created_by, created_at, origin, changed_fields, identifier, title, document)
                    SELECT $base + e, v, $actor, 1, 'EDIT', 1, 'i' || e, 't', '{"properties":{},"relations":{}}'
                    FROM generate_series(1, 2000) AS e CROSS JOIN generate_series(1, 50) AS v
                    """.trimIndent(),
                )
            },
            explain = {
                val bound = bindPlanLiterals(sql, "${base + 1000}", "$actor", "1", "'UPDATED'", "'{}'", "${base + 1000}", "49")
                val unvacuumed = explain(bound)
                markVacuumed("entity_events", "entity_versions")
                unvacuumed to explain(bound)
            },
        )
        assertOwnerIndexNeverSeqScan(floor, "entity_events", "idx_entity_events_entity_id")
        assertTrue(Regex("Index (Only )?Scan Backward using idx_entity_events_entity_id").containsMatchIn(plan), plan)
        assertFalse(Regex("\\bSort\\b").containsMatchIn(plan), plan)
        // Since V67 the probe may ride `idx_entity_versions_event` (the entry id is more selective than the entity): either is an index.
        assertTrue("pk_entity_versions" in plan || "idx_entity_versions_event" in plan, plan)
        assertFalse(Regex("Seq Scan on entity_versions").containsMatchIn(plan), plan)
        assertFalse(Regex("Seq Scan on entity_events").containsMatchIn(plan), plan)
    }

    @Test
    fun `the catalog append-and-trim reaches one file's entries through its index`() = testApplication {
        usePostgresTestcontainer()
        val actor = TestUsers.seed(uniqueEmail("trimplan-file"), "pw")
        val sql = CatalogFileEventService(sharedDatabaseForTests()).appendSql
        val (floor, plan) = explainOverSeededData(
            analyze = listOf("catalog_file_events"),
            seed = {
                exec(
                    """
                    INSERT INTO catalog_file_events (catalog_file_id, user_id, created_at, event_type, params)
                    SELECT $base + f, $actor, 1, CASE WHEN v = 1 THEN 'CREATED' ELSE 'UPDATED' END, '{}'
                    FROM generate_series(1, 2000) AS f CROSS JOIN generate_series(1, 60) AS v
                    """.trimIndent(),
                )
            },
            explain = {
                val bound = bindPlanLiterals(sql, "${base + 1000}", "$actor", "1", "'UPDATED'", "'{}'", "${base + 1000}", "49")
                val unvacuumed = explain(bound)
                markVacuumed("catalog_file_events")
                unvacuumed to explain(bound)
            },
        )
        assertOwnerIndexNeverSeqScan(floor, "catalog_file_events", "idx_catalog_file_events_file_id")
        assertTrue(Regex("Index (Only )?Scan Backward using idx_catalog_file_events_file_id").containsMatchIn(plan), plan)
        assertFalse(Regex("\\bSort\\b").containsMatchIn(plan), plan)
        assertFalse(Regex("Seq Scan on catalog_file_events").containsMatchIn(plan), plan)
    }

    /**
     * V67: the foreign key action of `entity_versions.event_id` (`ON DELETE SET NULL`) fires once per event the trim deletes, and its
     * statement is exactly this shape. Without `idx_entity_versions_event` it reads every version of every entity (here 2,000 x 50, all
     * naming an entry, ANALYZEd), so the pin is that it is an index probe and never a scan of the table.
     */
    @Test
    fun `the foreign key action of a deleted event is an index probe, never a scan of the versions`() = testApplication {
        usePostgresTestcontainer()
        val actor = TestUsers.seed(uniqueEmail("trimplan-fk"), "pw")
        val plan = explainOverSeededData(
            analyze = listOf("entity_versions"),
            seed = {
                exec(
                    """
                    INSERT INTO entity_versions
                        (entity_id, version, event_id, created_by, created_at, origin, changed_fields, identifier, title, document)
                    SELECT $base + e, v, 1000000 + (e - 1) * 50 + v, $actor, 1, 'EDIT', 1, 'i' || e, 't', '{"properties":{},"relations":{}}'
                    FROM generate_series(1, 2000) AS e CROSS JOIN generate_series(1, 50) AS v
                    """.trimIndent(),
                )
            },
            explain = { explain("UPDATE entity_versions SET event_id = NULL WHERE event_id = 1050000") },
        )
        assertTrue(Regex("(Index (Only )?Scan using|Bitmap Index Scan on) idx_entity_versions_event").containsMatchIn(plan), plan)
        assertFalse(Regex("Seq Scan on entity_versions").containsMatchIn(plan), plan)
    }
}
