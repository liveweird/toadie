package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.EntityVersionService.EntityVersions
import ch.nokillswit.users.UserRole
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * V64's baseline seed, run VERBATIM from the classpath (the `ConformanceEnforcementBackfillTest` idiom) over a workspace whose versions
 * were removed: every ACTIVE entity gets version 1 with origin `BASELINE`, no actor, no History entry and one identical instant; a
 * soft-deleted entity gets none; the content equals the entity row byte for byte. The seed and its reads run in ONE transaction that is
 * rolled back, so nothing of it is committed (it rewrites no existing row, it only inserts).
 */
class EntityVersionBaselineTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    /** The seed statement of the migration, cut out of the file the database was built from. */
    private fun seedStatement(): String {
        val resource = javaClass.getResource("/db/migration/V64__create_entity_versions.sql")
        val sql = checkNotNull(resource) { "V64 is not on the classpath" }.readText()
        val from = sql.indexOf("INSERT INTO entity_versions")
        assertTrue(from >= 0, "V64 has the seed statement")
        return sql.substring(from, sql.indexOf(';', from) + 1)
    }

    private class Seeded(val rows: List<Row>, val activeEntities: Long, val seededRows: Long)

    private class Row(
        val entityId: UInt, val version: Int, val eventId: UInt?, val createdBy: UInt?, val createdAt: Long, val origin: String,
        val changedFields: Int?, val identifier: String, val title: String, val icon: String?, val team: String?, val document: String,
    )

    private class RollBack(val seeded: Seeded) : RuntimeException()

    @Test
    fun `the baseline gives every active entity version 1 as BASELINE without actor or event and skips a deleted one`() = testApplication {
        usePostgresTestcontainer()
        val actor = TestUsers.seed(uniqueEmail("vbase"), "pw", name = "Actor", role = UserRole.USER)
        val bp = unique("bp-vbase")
        val names = listOf(unique("ent-vbase-a"), unique("ent-vbase-b"), unique("ent-vbase-gone"))
        val team = unique("team-vbase")
        try {
            TestBlueprints.service.create(
                BlueprintRequest(
                    identifier = bp, title = "T",
                    schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "number"))),
                ),
                actor,
            )
            TestEntities.service.create(EntityRequest(SYSTEM_TEAM_BLUEPRINT, team, "Team"), actor)
            val a = TestEntities.service.create(
                EntityRequest(bp, names[0], "A", icon = "Star", team = JsonPrimitive(team),
                    properties = buildJsonObject { put("tier", 1) }),
                actor,
            )
            val b = TestEntities.service.create(EntityRequest(bp, names[1], "B"), actor)
            val gone = TestEntities.service.create(EntityRequest(bp, names[2], "Gone"), actor)
            TestEntities.service.update(
                a.id,
                EntityRequest(
                    bp, names[0], "A2", icon = "Star", team = JsonPrimitive(team), properties = buildJsonObject { put("tier", 2) },
                ),
                actor,
            )
            TestEntities.service.delete(gone.id, actor)
            val fixtures = listOf(a.id, b.id, gone.id)
            val before = fixtures.associateWith { TestEntityVersions.numbers(it) }
            assertEquals(listOf(1, 2), before.getValue(a.id))

            var seeded: Seeded? = null
            try {
                suspendTransaction(sharedDatabaseForTests()) {
                    val tx = TransactionManager.current()
                    // The upgrade's starting point: a database that has no versions yet (the primary key would refuse a second version 1).
                    tx.exec("DELETE FROM entity_versions")
                    tx.exec(seedStatement())
                    val v = EntityVersions
                    val rows = v.selectAll().where { v.entityId inList fixtures }.map {
                        Row(
                            it[v.entityId].value, it[v.version], it[v.eventId], it[v.createdBy]?.value, it[v.createdAt], it[v.origin],
                            it[v.changedFields], it[v.identifier], it[v.title], it[v.icon], it[v.team], it[v.document],
                        )
                    }.toList()
                    val entities = EntityService.Entities
                    val active = entities.selectAll().where { entities.markedAsDeleted eq false }.count()
                    throw RollBack(Seeded(rows, active, v.selectAll().count()))
                }
            } catch (done: RollBack) {
                seeded = done.seeded
            }
            val read = checkNotNull(seeded)

            assertEquals(read.activeEntities, read.seededRows,
                "one version per active entity in the whole workspace, none for a deleted one")
            assertEquals(setOf(a.id, b.id), read.rows.map { it.entityId }.toSet(), "the soft-deleted entity gets no baseline")
            assertTrue(read.rows.all { it.version == 1 && it.origin == "BASELINE" })
            assertTrue(read.rows.all { it.createdBy == null && it.eventId == null && it.changedFields == null },
                "no actor, no event, no count")
            assertEquals(1, read.rows.map { it.createdAt }.toSet().size, "one identical instant")
            assertTrue(read.rows.first().createdAt > 0)

            // The content is the entity row's own columns, as stored.
            val rowA = assertNotNull(TestEntities.rawContent(a.id))
            val baselineA = read.rows.single { it.entityId == a.id }
            assertEquals(listOf(rowA.identifier, rowA.title, rowA.icon, rowA.team, rowA.document),
                listOf(baselineA.identifier, baselineA.title, baselineA.icon, baselineA.team, baselineA.document))
            assertEquals("A2", baselineA.title, "the state on upgrade day, not the creation")
            assertNull(read.rows.single { it.entityId == b.id }.team)

            // Nothing was committed: the shared database still holds the versions the writes made.
            fixtures.forEach { assertEquals(before.getValue(it), TestEntityVersions.numbers(it)) }
        } finally {
            TestEntities.remove(*names.toTypedArray(), team)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the database refuses a baseline with an actor, an actor-less edit, a zero count and a repeated number`() = testApplication {
        usePostgresTestcontainer()
        val actor = TestUsers.seed(uniqueEmail("vcheck"), "pw", role = UserRole.USER)
        val bp = unique("bp-vcheck")
        val name = unique("ent-vcheck")
        try {
            TestBlueprints.service.create(BlueprintRequest(identifier = bp, title = "T", schema = BlueprintSchema()), actor)
            val created = TestEntities.service.create(EntityRequest(bp, name, "T"), actor)
            suspend fun insert(version: Int, by: UInt?, origin: String, changed: Int?) {
                suspendTransaction(sharedDatabaseForTests()) {
                    TransactionManager.current().exec(
                        "INSERT INTO entity_versions (entity_id, version, created_by, created_at, origin, changed_fields, " +
                            "identifier, title, document) " +
                            "VALUES (${created.id}, $version, ${by ?: "NULL"}, 1, '$origin', ${changed ?: "NULL"}, 'i', 't', '{}')",
                    )
                }
            }
            assertTrue(runCatching { insert(10, actor, "BASELINE", null) }.isFailure, "a BASELINE carries no actor")
            assertTrue(runCatching { insert(11, null, "EDIT", null) }.isFailure, "an actor-less version is a BASELINE")
            assertTrue(runCatching { insert(12, actor, "EDIT", 0) }.isFailure, "a changed-field count is at least 1")
            assertTrue(runCatching { insert(0, actor, "EDIT", 1) }.isFailure, "a version number is at least 1")
            assertTrue(runCatching { insert(1, actor, "EDIT", 1) }.isFailure, "version 1 already exists: the primary key")
            insert(2, actor, "EDIT", 1)
            assertEquals(listOf(1, 2), TestEntityVersions.numbers(created.id))
        } finally {
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }
}
