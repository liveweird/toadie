package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityVersionDeleteOutcome
import ch.nokillswit.entities.EntityVersionService
import ch.nokillswit.entities.EntityVersionServiceKey
import ch.nokillswit.users.UserRole
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * The retention window of entity versions (2.70.0): a version goes once `kept` NEWER numbers exist, numbers are never reused, an
 * administrator's deletion inside the window leaves the entity with one fewer, and a lowered limit applies at the entity's NEXT
 * version-making write only. Also the boot check of `entityVersions.kept`.
 */
class EntityVersionPruneTest {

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

    private fun request(bp: String, id: String, n: Int) =
        EntityRequest(bp, id, "T", properties = buildJsonObject { put("n", n) })

    @Test
    fun `only the newest versions stay, numbers keep counting, and a no-op write moves nothing`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("vprune")
        val bp = unique("bp-vprune")
        val id = unique("ent-vprune")
        val service = TestEntities.tunedService(versionsKept = 3)
        try {
            blueprint(bp, actor)
            val created = service.create(request(bp, id, 0), actor)
            assertEquals(listOf(1), TestEntityVersions.numbers(created.id))
            for (n in 1..2) service.update(created.id, request(bp, id, n), actor)
            assertEquals(listOf(1, 2, 3), TestEntityVersions.numbers(created.id))
            service.update(created.id, request(bp, id, 2), actor)
            assertEquals(listOf(1, 2, 3), TestEntityVersions.numbers(created.id), "a no-op PUT prunes nothing")
            service.update(created.id, request(bp, id, 3), actor)
            assertEquals(listOf(2, 3, 4), TestEntityVersions.numbers(created.id), "version 1 left the window of 3")
            for (n in 4..6) service.update(created.id, request(bp, id, n), actor)
            assertEquals(listOf(5, 6, 7), TestEntityVersions.numbers(created.id), "numbers never restart or reuse")
            TestEntityVersions.assertInvariants(created.id, kept = 3)
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `an administrator's deletion inside the window leaves one fewer, and the number is not handed out again`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("vprune-admin")
        val bp = unique("bp-vprune-admin")
        val id = unique("ent-vprune-admin")
        val service = TestEntities.tunedService(versionsKept = 3)
        try {
            blueprint(bp, actor)
            val created = service.create(request(bp, id, 0), actor)
            for (n in 1..2) service.update(created.id, request(bp, id, n), actor)
            assertIs<EntityVersionDeleteOutcome.Deleted>(service.versionService.delete(created.id, 2))
            assertEquals(listOf(1, 3), TestEntityVersions.numbers(created.id))
            assertIs<EntityVersionDeleteOutcome.NotFound>(service.versionService.delete(created.id, 2), "a repeat finds nothing")
            assertIs<EntityVersionDeleteOutcome.Newest>(service.versionService.delete(created.id, 3), "the newest equals the stored row")
            service.update(created.id, request(bp, id, 3), actor)
            assertEquals(listOf(3, 4), TestEntityVersions.numbers(created.id),
                "version 2 is a gap, never reused; 1 left the window of numbers 2..4")
            service.update(created.id, request(bp, id, 4), actor)
            assertEquals(listOf(3, 4, 5), TestEntityVersions.numbers(created.id))
            assertIs<EntityVersionDeleteOutcome.NotFound>(service.versionService.delete(created.id, 99), "beyond the newest")
            assertIs<EntityVersionDeleteOutcome.NotFound>(service.versionService.delete(created.id, 1), "pruned by the window")
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a lowered limit applies at the entity's next version-making write, a raised one restores nothing`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("vprune-lower")
        val bp = unique("bp-vprune-lower")
        val id = unique("ent-vprune-lower")
        try {
            blueprint(bp, actor)
            val roomy = TestEntities.tunedService(versionsKept = 6)
            val created = roomy.create(request(bp, id, 0), actor)
            for (n in 1..4) roomy.update(created.id, request(bp, id, n), actor)
            assertEquals(listOf(1, 2, 3, 4, 5), TestEntityVersions.numbers(created.id))

            val tight = TestEntities.tunedService(versionsKept = 2)
            tight.update(created.id, request(bp, id, 4), actor)
            assertEquals(listOf(1, 2, 3, 4, 5), TestEntityVersions.numbers(created.id), "nothing is swept without a version-making write")
            tight.update(created.id, request(bp, id, 5), actor)
            assertEquals(listOf(5, 6), TestEntityVersions.numbers(created.id))

            roomy.update(created.id, request(bp, id, 6), actor)
            assertEquals(listOf(5, 6, 7), TestEntityVersions.numbers(created.id), "raising the limit restores nothing")
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the service refuses a number kept outside 2 to 100`() = testApplication {
        usePostgresTestcontainer()
        for (bad in listOf(1, 101, 0, -5)) {
            assertFailsWith<IllegalArgumentException> { EntityVersionService(sharedDatabaseForTests(), bad) }
        }
        assertEquals(2, EntityVersionService(sharedDatabaseForTests(), 2).kept)
        assertEquals(100, EntityVersionService(sharedDatabaseForTests(), 100).kept)
    }

    @Test
    fun `a number kept above 100 refuses to start, naming the key`() = testApplication {
        configureApp("entityVersions.kept" to "101")
        assertStartupFails("entityVersions.kept") { startApplication() }
    }

    @Test
    fun `a number kept that is not an integer refuses to start, naming the key`() = testApplication {
        configureApp("entityVersions.kept" to "abc")
        assertStartupFails("entityVersions.kept") { startApplication() }
    }

    @Test
    fun `a number kept below 2 refuses to start, naming the key`() = testApplication {
        configureApp("entityVersions.kept" to "1")
        assertStartupFails("entityVersions.kept") { startApplication() }
    }

    @Test
    fun `the booted application publishes the configured version store`() = testApplication {
        configureApp("entityVersions.kept" to "7")
        startApplication()
        assertEquals(7, application.attributes[EntityVersionServiceKey].kept)
    }
}
