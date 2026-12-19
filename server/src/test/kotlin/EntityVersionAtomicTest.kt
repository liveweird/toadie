package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityBulkChangeRequest
import ch.nokillswit.entities.EntityBulkOperation
import ch.nokillswit.entities.EntityBulkStatus
import ch.nokillswit.entities.EntityBulkTarget
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.bulkChange
import ch.nokillswit.entities.import
import ch.nokillswit.entities.syncFromSource
import ch.nokillswit.infra.importing.OntologyImportStatus
import ch.nokillswit.users.UserRole
import io.ktor.server.testing.testApplication
import java.sql.DriverManager
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull

/**
 * A version is part of its write (2.70.0, `.claude/docs/persistence.md` "Entity versions"): when the version insert fails, the WHOLE write
 * rolls back — the `EntityAtomicHistoryTest` twin with its BEFORE INSERT trigger on `entity_versions` instead of `entity_events`. The
 * trigger's predicate names the actor and the target, so neighbours and fixtures in the shared database are never disturbed.
 */
class EntityVersionAtomicTest {

    private val service: EntityService get() = TestEntities.service

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun seedUser(prefix: String): UInt = TestUsers.seed(uniqueEmail(prefix), "pw", name = prefix, role = UserRole.USER)

    private fun request(blueprint: String, identifier: String, title: String = "T") =
        EntityRequest(blueprint = blueprint, identifier = identifier, title = title)

    private fun doc(request: EntityRequest): JsonObject = blueprintJson.encodeToJsonElement(request).jsonObject

    private suspend fun simpleBlueprint(id: String, owner: UInt) {
        TestBlueprints.service.create(
            BlueprintRequest(
                identifier = id, title = "T",
                schema = BlueprintSchema(properties = mapOf("size" to PropertyDefinition(type = "string"))),
                relations = mapOf("peer" to RelationDefinition(title = "Peer", target = id, required = false, many = false)),
            ),
            owner,
        )
    }

    private fun jdbc() = DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password)

    private fun scalar(sql: String, vararg args: Long): Long = jdbc().use { connection ->
        connection.prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, value -> statement.setLong(index + 1, value) }
            statement.executeQuery().use { rows -> check(rows.next()); rows.getLong(1) }
        }
    }

    private fun rowJson(id: UInt): String = jdbc().use { connection ->
        connection.prepareStatement("SELECT row_to_json(e)::text FROM entities e WHERE e.id = ?").use { statement ->
            statement.setLong(1, id.toLong())
            statement.executeQuery().use { rows -> check(rows.next()) { "missing entity fixture $id" }; rows.getString(1) }
        }
    }

    private fun eventCount(entityId: UInt) = scalar("SELECT COUNT(*) FROM entity_events WHERE entity_id = ?", entityId.toLong())

    private fun eventCountForActor(actor: UInt) = scalar("SELECT COUNT(*) FROM entity_events WHERE user_id = ?", actor.toLong())

    private fun versionCountForActor(actor: UInt) = scalar("SELECT COUNT(*) FROM entity_versions WHERE created_by = ?", actor.toLong())

    private fun entityCount(identifier: String): Long = jdbc().use { connection ->
        connection.prepareStatement("SELECT COUNT(*) FROM entities WHERE identifier = ?").use { statement ->
            statement.setString(1, identifier)
            statement.executeQuery().use { rows -> rows.next(); rows.getLong(1) }
        }
    }

    private fun sqlLiteral(value: String) = "'${value.replace("'", "''")}'"

    /** Installs a BEFORE INSERT trigger on `entity_versions` that raises when [predicate] (over `NEW`) holds, runs [block], removes it. */
    private suspend fun <T> withFailingVersionInsert(predicate: String, block: suspend () -> T): T {
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val function = "fail_entity_version_$suffix"
        val trigger = "fail_entity_version_trigger_$suffix"
        var installed = false
        return try {
            withContext(NonCancellable + Dispatchers.IO) {
                jdbc().use { connection ->
                    connection.createStatement().use { statement ->
                        statement.execute(
                            """
                                CREATE FUNCTION $function() RETURNS trigger LANGUAGE plpgsql AS ${'$'}body${'$'}
                                BEGIN
                                    IF $predicate THEN
                                        RAISE EXCEPTION 'forced entity version insert failure';
                                    END IF;
                                    RETURN NEW;
                                END
                                ${'$'}body${'$'}
                            """.trimIndent(),
                        )
                        try {
                            statement.execute(
                                "CREATE TRIGGER $trigger BEFORE INSERT ON entity_versions FOR EACH ROW EXECUTE FUNCTION $function()",
                            )
                            installed = true
                        } catch (failure: Exception) {
                            runCatching { statement.execute("DROP FUNCTION IF EXISTS $function()") }
                            throw failure
                        }
                    }
                }
            }
            block()
        } finally {
            if (installed) {
                withContext(NonCancellable + Dispatchers.IO) {
                    jdbc().use { connection ->
                        connection.createStatement().use { statement ->
                            try {
                                statement.execute("DROP TRIGGER IF EXISTS $trigger ON entity_versions")
                            } finally {
                                statement.execute("DROP FUNCTION IF EXISTS $function()")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun forActorOn(actor: UInt, entityId: UInt) = "NEW.created_by = ${actor.toLong()} AND NEW.entity_id = ${entityId.toLong()}"

    private fun forActorOnIdentifier(actor: UInt, identifier: String) =
        "NEW.created_by = ${actor.toLong()} AND " +
            "EXISTS (SELECT 1 FROM entities WHERE id = NEW.entity_id AND identifier = ${sqlLiteral(identifier)})"

    @Test
    fun `a failed version insert rolls back a create, its row and its creation event`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("vatomic-create")
        val bp = unique("bp-vatomic-create")
        val id = unique("ent-vatomic-create")
        try {
            simpleBlueprint(bp, actor)
            withFailingVersionInsert(forActorOnIdentifier(actor, id)) {
                assertFails { service.create(request(bp, id), actor) }
            }
            assertEquals(0, entityCount(id), "the insert rolled back with its version")
            assertEquals(0, eventCountForActor(actor), "and so did the creation event")
            assertEquals(0, versionCountForActor(actor))
            assertEquals(id, service.create(request(bp, id), actor).identifier, "the same write succeeds once the trigger is gone")
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a failed version insert leaves an updated or synced row byte-equal and mints no event`() = testApplication {
        usePostgresTestcontainer()
        val creator = seedUser("vatomic-creator")
        val actor = seedUser("vatomic-actor")
        val bp = unique("bp-vatomic-write")
        val id = unique("ent-vatomic-write")
        try {
            simpleBlueprint(bp, creator)
            val created = service.create(request(bp, id).copy(sourceUrl = "https://example.com/$id/entity.json"), creator)
            val before = rowJson(created.id)
            val events = eventCount(created.id)
            withFailingVersionInsert(forActorOn(actor, created.id)) {
                assertFails { service.update(created.id, request(bp, id, title = "Edited"), actor) }
                assertEquals(before, rowJson(created.id), "a failed version rolled the edit back")
                assertFails { service.syncFromSource(created.id, request(bp, id, title = "Synced"), actor) }
                assertEquals(before, rowJson(created.id), "a failed version rolled the sync (and its stamp) back")
            }
            assertEquals(events, eventCount(created.id))
            assertEquals(0, eventCountForActor(actor))
            assertEquals(1, TestEntityVersions.count(created.id))
            assertNotNull(service.read(created.id))
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a failed version at the end of a rename rolls back the rename and every cascaded referrer with its version`() = testApplication {
        usePostgresTestcontainer()
        val owner = seedUser("vatomic-cascade-owner")
        val renamer = seedUser("vatomic-renamer")
        val bp = unique("bp-vatomic-cascade")
        val oldId = unique("ent-vatomic-old")
        val newId = unique("ent-vatomic-new")
        val referrer = unique("ent-vatomic-ref")
        try {
            simpleBlueprint(bp, owner)
            val target = service.create(request(bp, oldId), owner)
            val ref = service.create(request(bp, referrer).copy(relations = buildJsonObject { put("peer", oldId) }), owner)
            val snapshot = listOf(target.id, ref.id).associateWith { rowJson(it) }
            val versions = listOf(target.id, ref.id).associateWith { TestEntityVersions.count(it) }

            // The renamed entity's own version is recorded after the referrers', so failing it proves they all roll back together.
            withFailingVersionInsert(forActorOn(renamer, target.id)) {
                assertFails { service.update(target.id, request(bp, newId), renamer) }
            }

            snapshot.forEach { (id, json) -> assertEquals(json, rowJson(id), "entity $id was rolled back") }
            versions.forEach { (id, count) -> assertEquals(count, TestEntityVersions.count(id), "entity $id gained no version") }
            assertEquals(0, versionCountForActor(renamer), "the referrer's CASCADE version rolled back too")
            assertEquals(0, eventCountForActor(renamer))
        } finally {
            TestEntities.remove(referrer, oldId, newId)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a failed version makes one import row an ERROR while its neighbours keep row, event and version`() = testApplication {
        usePostgresTestcontainer()
        val importer = seedUser("vatomic-import")
        val bp = unique("bp-vatomic-import")
        val good1 = unique("ent-vatomic-good1")
        val failing = unique("ent-vatomic-failing")
        val good2 = unique("ent-vatomic-good2")
        try {
            simpleBlueprint(bp, importer)
            val rows = withFailingVersionInsert(forActorOnIdentifier(importer, failing)) {
                service.import(listOf(good1, failing, good2).map { doc(request(bp, it)) }, importer, replaceExisting = false) { }
            }
            assertEquals(
                listOf(OntologyImportStatus.CREATED, OntologyImportStatus.ERROR, OntologyImportStatus.CREATED), rows.map { it.status },
            )
            assertEquals(0, entityCount(failing))
            for (row in listOf(rows[0], rows[2])) {
                val id = assertNotNull(row.id)
                assertEquals(1, TestEntityEvents.count(id).toInt())
                assertEquals(listOf("IMPORT"), TestEntityVersions.of(id).map { it.origin })
            }
            assertEquals(2, eventCountForActor(importer))
            assertEquals(2, versionCountForActor(importer))
        } finally {
            TestEntities.remove(good1, failing, good2)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a failed version makes one bulk row an ERROR while its neighbours keep row, event and version`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("vatomic-bulk")
        val bp = unique("bp-vatomic-bulk")
        val names = listOf(unique("ent-vatomic-b1"), unique("ent-vatomic-b2"), unique("ent-vatomic-b3"))
        try {
            simpleBlueprint(bp, actor)
            val created = names.map { service.create(request(bp, it), actor) }
            val failingRow = rowJson(created[1].id)
            val bulk = EntityBulkChangeRequest(
                bp, "properties.size", EntityBulkOperation.SET, JsonPrimitive("XL"), created.map { EntityBulkTarget(it.id) },
            )
            val response = withFailingVersionInsert(forActorOn(actor, created[1].id)) { service.bulkChange(bulk, actor) { } }
            assertEquals(listOf(EntityBulkStatus.UPDATED, EntityBulkStatus.ERROR, EntityBulkStatus.UPDATED),
                response.results.map { it.status })
            assertEquals(failingRow, rowJson(created[1].id), "the failed row rolled back with its version")
            assertEquals(1, TestEntityVersions.count(created[1].id))
            assertEquals(1, TestEntityEvents.count(created[1].id).toInt())
            for (neighbour in listOf(created[0], created[2])) {
                assertEquals(listOf("EDIT", "BULK"), TestEntityVersions.of(neighbour.id).map { it.origin })
                TestEntityVersions.assertInvariants(neighbour.id)
            }
        } finally {
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }
}
