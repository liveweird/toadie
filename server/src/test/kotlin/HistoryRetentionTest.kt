package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.catalog.CatalogFileEventService
import ch.nokillswit.catalog.CatalogFileEventServiceKey
import ch.nokillswit.entities.EntityEventService
import ch.nokillswit.entities.EntityEventServiceKey
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.users.UserRole
import io.ktor.server.testing.testApplication
import java.sql.DriverManager
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * History keeps the newest N entries per record (2.88.0, `history.kept` / `HISTORY_ENTRIES_KEPT`, 50..10000), for entities and catalog
 * files alike: each write trims its own record in the same transaction, never the `CREATED` entry and, for an entity, never an entry a
 * stored version points to (`entity_versions.event_id` is `ON DELETE SET NULL`). The floor is 50, so the cases that only need rows over
 * the window seed them directly and let ONE real write trim. Also the boot check of `history.kept`.
 */
class HistoryRetentionTest {

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun seedUser(prefix: String): UInt = TestUsers.seed(uniqueEmail(prefix), "pw", name = prefix, role = UserRole.USER)

    private suspend fun blueprint(id: String, owner: UInt) {
        TestBlueprints.service.create(
            BlueprintRequest(
                identifier = id, title = "T",
                schema = BlueprintSchema(properties = mapOf("n" to PropertyDefinition(type = "number"))),
            ),
            owner,
        )
    }

    private fun request(bp: String, id: String, n: Int) = EntityRequest(bp, id, "T", properties = buildJsonObject { put("n", n) })

    private fun jdbc() = DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password)

    private fun ids(sql: String, owner: UInt): List<UInt> = jdbc().use { connection ->
        connection.prepareStatement(sql).use { statement ->
            statement.setInt(1, owner.toInt())
            statement.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getInt(1).toUInt() else null }.toList() }
        }
    }

    private fun entityEvents(entityId: UInt) = ids("SELECT id FROM entity_events WHERE entity_id = ? ORDER BY id", entityId)

    private fun fileEvents(fileId: UInt) = ids("SELECT id FROM catalog_file_events WHERE catalog_file_id = ? ORDER BY id", fileId)

    private fun versionEventIds(entityId: UInt) =
        ids("SELECT event_id FROM entity_versions WHERE entity_id = ? AND event_id IS NOT NULL ORDER BY version", entityId)

    private fun execute(sql: String) = jdbc().use { connection -> connection.createStatement().use { it.execute(sql) } }

    /** Seeds [count] plain UPDATED entries straight into the log (the floor of 50 makes the real writes the slow way to cross it). */
    private fun seedEntityEvents(entityId: UInt, actor: UInt, count: Int) = execute(
        """
        INSERT INTO entity_events (entity_id, user_id, created_at, event_type, params)
        SELECT $entityId, $actor, 1, 'UPDATED', '{}' FROM generate_series(1, $count)
        """.trimIndent(),
    )

    @Test
    fun `55 writes keep the newest 50 entries and the creation entry`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("hret")
        val bp = unique("bp-hret")
        val id = unique("ent-hret")
        val service = TestEntities.tunedService(historyKept = 50, versionsKept = 2)
        try {
            blueprint(bp, actor)
            val created = service.create(request(bp, id, 0), actor)
            val minted = mutableListOf(entityEvents(created.id).single())
            for (n in 1..55) {
                service.update(created.id, request(bp, id, n), actor)
                minted += entityEvents(created.id).last()
            }
            assertEquals(listOf(minted.first()) + minted.takeLast(50), entityEvents(created.id), "CREATED plus the newest 50")

            service.update(created.id, request(bp, id, 55), actor)
            assertEquals(listOf(minted.first()) + minted.takeLast(50), entityEvents(created.id), "a no-op save mints and trims nothing")
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `an entry a stored version points to outlives the window, and no version loses its entry`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("hret-linked")
        val bp = unique("bp-hret-linked")
        val id = unique("ent-hret-linked")
        // 61 writes (ordinals 0..60): the version window (52) reaches further back than the history window (50).
        val service = TestEntities.tunedService(historyKept = 50, versionsKept = 52)
        try {
            blueprint(bp, actor)
            val created = service.create(request(bp, id, 0), actor)
            val minted = mutableListOf(entityEvents(created.id).single())
            for (n in 1..60) {
                service.update(created.id, request(bp, id, n), actor)
                minted += entityEvents(created.id).last()
            }
            // The trim of write 60 ran before that write pruned version 9 (the entry of write 8), so write 8's entry trails by one.
            assertEquals(listOf(minted[0]) + minted.subList(8, 61), entityEvents(created.id))
            val linked = versionEventIds(created.id)
            assertEquals(52, linked.size, "every kept version still names its History entry")
            assertTrue(entityEvents(created.id).containsAll(linked))
            service.update(created.id, request(bp, id, 61), actor)
            minted += entityEvents(created.id).last()
            assertEquals(listOf(minted[0]) + minted.subList(9, 62), entityEvents(created.id), "the next write lets the entry go")
            assertEquals(52, versionEventIds(created.id).size)
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a record over the window is trimmed by its next write, and only its own rows`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("hret-seeded")
        val bp = unique("bp-hret-seeded")
        val first = unique("ent-hret-a")
        val second = unique("ent-hret-b")
        val service = TestEntities.tunedService(historyKept = 50)
        try {
            blueprint(bp, actor)
            val a = service.create(request(bp, first, 0), actor)
            val b = service.create(request(bp, second, 0), actor)
            seedEntityEvents(a.id, actor, 80)
            seedEntityEvents(b.id, actor, 80)
            val beforeB = entityEvents(b.id)
            assertEquals(81, entityEvents(a.id).size)
            service.update(a.id, request(bp, first, 1), actor)
            val kept = entityEvents(a.id)
            assertEquals(51, kept.size, "CREATED plus the newest 50")
            assertEquals(ids("SELECT id FROM entity_events WHERE entity_id = ? AND event_type = 'CREATED'", a.id), listOf(kept.first()))
            assertEquals(beforeB, entityEvents(b.id), "the other entity is untouched until it is written")
        } finally {
            TestEntities.remove(first, second)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a write that fails after the trim rolls the trim back`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("hret-rollback")
        val bp = unique("bp-hret-rollback")
        val id = unique("ent-hret-rollback")
        val service = TestEntities.tunedService(historyKept = 50)
        val suffix = UUID.randomUUID().toString().replace("-", "")
        try {
            blueprint(bp, actor)
            val created = service.create(request(bp, id, 0), actor)
            seedEntityEvents(created.id, actor, 80)
            val before = entityEvents(created.id)
            // The version insert comes AFTER the event insert and its trim in the same transaction: failing it undoes both.
            withContext(NonCancellable + Dispatchers.IO) {
                execute(
                    """
                    CREATE FUNCTION fail_hret_$suffix() RETURNS trigger LANGUAGE plpgsql AS ${'$'}body${'$'}
                    BEGIN
                        IF NEW.entity_id = ${created.id} THEN RAISE EXCEPTION 'forced version failure'; END IF;
                        RETURN NEW;
                    END ${'$'}body${'$'}
                    """.trimIndent(),
                )
                execute(
                    "CREATE TRIGGER fail_hret_$suffix BEFORE INSERT ON entity_versions FOR EACH ROW EXECUTE FUNCTION fail_hret_$suffix()",
                )
            }
            try {
                assertFails { service.update(created.id, request(bp, id, 1), actor) }
                assertEquals(before, entityEvents(created.id), "neither the new entry nor the trim survived")
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    execute("DROP TRIGGER fail_hret_$suffix ON entity_versions")
                    execute("DROP FUNCTION fail_hret_$suffix()")
                }
            }
            service.update(created.id, request(bp, id, 1), actor)
            assertEquals(51, entityEvents(created.id).size, "the same write trims once the trigger is gone")
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a catalog file is trimmed the same way`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("hret-file")
        val service = TestCatalogFiles.tunedService(historyKept = 50)
        val name = uniqueEntityName("hret")
        val fileId = service.create(componentFile(name), actor, allowInvalid = true).id
        val minted = mutableListOf(fileEvents(fileId).single())
        for (n in 1..55) {
            service.update(fileId, componentFile(name, title = "Title $n"), actor, allowInvalid = true)
            minted += fileEvents(fileId).last()
        }
        assertEquals(listOf(minted.first()) + minted.takeLast(50), fileEvents(fileId), "CREATED plus the newest 50")
        service.update(fileId, componentFile(name, title = "Title 55"), actor, allowInvalid = true)
        assertEquals(listOf(minted.first()) + minted.takeLast(50), fileEvents(fileId), "a no-op save records and trims nothing")
        // A lowered setting trims at the next write: seed rows over the window, one write brings the file back to it.
        execute(
            """
            INSERT INTO catalog_file_events (catalog_file_id, user_id, created_at, event_type, params)
            SELECT $fileId, $actor, 1, 'UPDATED', '{}' FROM generate_series(1, 40)
            """.trimIndent(),
        )
        service.update(fileId, componentFile(name, title = "Title 56"), actor, allowInvalid = true)
        assertEquals(51, fileEvents(fileId).size)
    }

    @Test
    fun `the services refuse a number kept outside 50 to 10000`() = testApplication {
        usePostgresTestcontainer()
        for (bad in listOf(49, 10_001, 0, -5)) {
            assertFailsWith<IllegalArgumentException> { EntityEventService(sharedDatabaseForTests(), bad) }
            assertFailsWith<IllegalArgumentException> { CatalogFileEventService(sharedDatabaseForTests(), bad) }
        }
        assertEquals(50, EntityEventService(sharedDatabaseForTests(), 50).kept)
        assertEquals(10_000, CatalogFileEventService(sharedDatabaseForTests(), 10_000).kept)
    }

    @Test
    fun `a number kept outside 50 to 10000 or not an integer refuses to start, naming the key`() {
        for (bad in listOf("49", "10001", "abc", "")) {
            testApplication {
                configureApp("history.kept" to bad)
                assertStartupFails("history.kept") { startApplication() }
            }
        }
    }

    @Test
    fun `the booted application publishes the configured history window to both logs`() = testApplication {
        configureApp("history.kept" to "75")
        startApplication()
        assertEquals(75, application.attributes[EntityEventServiceKey].kept)
        assertEquals(75, application.attributes[CatalogFileEventServiceKey].kept)
    }
}
