package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityInvalidException
import ch.nokillswit.entities.EntityReferencedException
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.EntityEventType
import ch.nokillswit.entities.EntitySourceSyncStatus
import ch.nokillswit.entities.EntityStaleException
import ch.nokillswit.entities.EntityWriteKind
import ch.nokillswit.entities.SyncStoredEntity
import ch.nokillswit.entities.baselineJson
import ch.nokillswit.entities.planEntitySourceSync
import ch.nokillswit.entities.syncState
import ch.nokillswit.entities.toDocument
import ch.nokillswit.infra.fetch.SourceReferenceConflictException
import ch.nokillswit.infra.fetch.SourceWrite
import ch.nokillswit.users.UserRole
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.testApplication
import java.sql.DriverManager
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The write-path groundwork of the smart source sync (2.65.0) through the REAL service: `SYNC_KEPT_LOCAL` with `SourceWrite.Reviewed`,
 * `UNLINK`, the lenient findings gate for exactly those two kinds with its under-lock "the request IS the stored row" check, and the
 * optional `expectedUpdatedAt` on `delete`. The pure classifier is `EntitySourceSyncPlanTest`; the rollback of a failed history event for
 * these two kinds is `EntityAtomicHistoryTest`; the single call site of `replaceRow` is `EntityWriteSitesTest`.
 */
class EntitySourceWriteTest {

    private val service: EntityService get() = TestEntities.service

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun seedUser(prefix: String): UInt = TestUsers.seed(uniqueEmail(prefix), "pw", name = prefix, role = UserRole.USER)

    private fun location(marker: String) = "https://github.com/acme/$marker/blob/main/entities.json"

    private fun sized(value: String): JsonObject = buildJsonObject { put("size", value) }

    private fun entity(blueprint: String, identifier: String, size: String = "one", sourceUrl: String? = null, peer: String? = null) =
        EntityRequest(
            blueprint = blueprint, identifier = identifier, title = "T", properties = sized(size), sourceUrl = sourceUrl,
            relations = if (peer == null) JsonObject(emptyMap()) else buildJsonObject { put("peer", peer) },
        )

    private fun doc(request: EntityRequest): JsonObject = blueprintJson.encodeToJsonElement(request).jsonObject

    private fun baselineOf(request: EntityRequest) = baselineJson(request, request.toDocument())

    private suspend fun blueprint(id: String, owner: UInt) {
        TestBlueprints.service.create(
            BlueprintRequest(
                identifier = id, title = "T",
                schema = BlueprintSchema(properties = mapOf("size" to PropertyDefinition(type = "string"))),
                relations = mapOf("peer" to RelationDefinition(title = "Peer", target = id, required = false, many = false)),
            ),
            owner,
        )
    }

    /** The entity as a request carrying exactly the stored document — what a kept-local or unlink write must send. */
    private fun asStored(response: EntityResponse, sourceUrl: String? = null) = EntityRequest(
        blueprint = response.blueprint, identifier = response.identifier, title = response.title, icon = response.icon,
        team = response.team, properties = response.properties, relations = response.relations, sourceUrl = sourceUrl,
    )

    private suspend fun syncStored(id: UInt, url: String): SyncStoredEntity {
        val response = assertNotNull(service.read(id))
        val state = assertNotNull(service.syncState(id))
        return SyncStoredEntity(id, response.updatedAt, response.sourceUrl ?: url, asStored(response), state.syncedDocument)
    }

    private suspend fun statusFor(id: UInt, url: String, remote: EntityRequest): EntitySourceSyncStatus {
        val stored = syncStored(id, url)
        val snapshot = service.importSnapshot(listOf(remote.identifier))
        return planEntitySourceSync(listOf(doc(remote)), url, snapshot, listOf(stored)).rows.single().status
    }

    private suspend fun keepLocal(id: UInt, request: EntityRequest, actor: UInt, url: String, baseline: String, expected: Long?) =
        service.update(id, request, actor, SourceWrite.Reviewed(url, baseline), expected, EntityWriteKind.SYNC_KEPT_LOCAL)

    private fun jdbc() = DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password)

    /** Replaces a blueprint's stored definition — the way an edited blueprint leaves its entities carrying findings. */
    private suspend fun replaceDefinition(blueprint: String, definition: BlueprintDefinition) = withContext(Dispatchers.IO) {
        jdbc().use { connection ->
            connection.prepareStatement("UPDATE blueprints SET definition = ? WHERE identifier = ?").use { statement ->
                statement.setString(1, blueprintJson.encodeToString(definition))
                statement.setString(2, blueprint)
                statement.executeUpdate()
            }
        }
    }

    @Test
    fun `keeping the Toadie version records the declined document and changes nothing else`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("esw-keep")
        val bp = unique("bp-esw-keep")
        val id = unique("ent-esw-keep")
        val url = location(id)
        try {
            blueprint(bp, actor)
            val remote1 = entity(bp, id, size = "one")
            val created = service.create(remote1.copy(sourceUrl = url), actor, SourceWrite.Synced(url))
            val edited = service.update(created.id, entity(bp, id, size = "two", sourceUrl = url), actor)
            val stamp = assertNotNull(edited.updatedAt)

            // Toadie moved one -> two, the file moved one -> three: the conflict the user is asked about.
            val remote2 = entity(bp, id, size = "three")
            assertEquals(EntitySourceSyncStatus.CONFLICT, statusFor(created.id, url, remote2))

            val beforeKeep = assertNotNull(service.read(created.id))
            val kept = keepLocal(created.id, asStored(beforeKeep, url), actor, url, baselineOf(remote2), stamp)
            assertEquals(1, kept.affected)

            val afterKeep = assertNotNull(service.read(created.id))
            assertEquals(beforeKeep.properties, afterKeep.properties, "the document is the Toadie version")
            assertEquals(beforeKeep.title, afterKeep.title)
            assertEquals(url, afterKeep.sourceUrl, "the reference stays")
            assertEquals(created.lastSyncedAt, afterKeep.lastSyncedAt, "keeping is not a sync: the stamp does not move")
            assertTrue(afterKeep.updatedAt > afterKeep.lastSyncedAt, "the list still reads 'local changes'")
            val state = assertNotNull(service.syncState(created.id))
            assertEquals(sized("three"), state.syncedDocument?.properties, "the declined remote document is the baseline")

            // The same file is not asked again; a LATER remote change is.
            assertEquals(EntitySourceSyncStatus.LOCAL_CHANGED, statusFor(created.id, url, remote2))
            assertEquals(EntitySourceSyncStatus.CONFLICT, statusFor(created.id, url, entity(bp, id, size = "four")))

            val events = TestEntityEvents.of(created.id)
            assertEquals(listOf(EntityEventType.CREATED, EntityEventType.UPDATED, EntityEventType.SYNCED), events.map { it.type })
            val keptEvent = events.last()
            assertEquals("sync-kept-local", keptEvent.params["origin"])
            assertFalse("changed" in keptEvent.params, "nothing in the document changed: ${keptEvent.params}")
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a kept-local write is refused when the entity moved since the preview, or sits on another location`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("esw-stale")
        val bp = unique("bp-esw-stale")
        val id = unique("ent-esw-stale")
        val url = location(id)
        try {
            blueprint(bp, actor)
            val created = service.create(entity(bp, id, sourceUrl = url), actor, SourceWrite.Synced(url))
            val declined = baselineOf(entity(bp, id, size = "remote"))
            val before = assertNotNull(service.read(created.id))
            val eventsBefore = TestEntityEvents.count(created.id)

            assertFailsWith<EntityStaleException> {
                keepLocal(created.id, asStored(before), actor, url, declined, before.updatedAt - 1)
            }
            assertFailsWith<SourceReferenceConflictException> {
                keepLocal(created.id, asStored(before), actor, location("elsewhere"), declined, before.updatedAt)
            }
            val unlinked = service.create(entity(bp, unique("ent-esw-loose")), actor)
            assertFailsWith<SourceReferenceConflictException>("an entity with no reference cannot be 'kept' for one") {
                keepLocal(unlinked.id, asStored(unlinked), actor, url, declined, unlinked.updatedAt)
            }

            val after = assertNotNull(service.read(created.id))
            assertEquals(before, after, "nothing was written")
            assertEquals(eventsBefore, TestEntityEvents.count(created.id))
            assertEquals(before.updatedAt, after.updatedAt)
            TestEntities.remove(unlinked.identifier)
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `neither document-untouched kind can change a document, whatever its caller sends`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("esw-pure")
        val bp = unique("bp-esw-pure")
        val id = unique("ent-esw-pure")
        val peerId = unique("ent-esw-peer")
        val url = location(id)
        try {
            blueprint(bp, actor)
            service.create(entity(bp, peerId), actor)
            val created = service.create(entity(bp, id, sourceUrl = url, peer = peerId), actor, SourceWrite.Synced(url))
            val before = assertNotNull(service.read(created.id))
            val sent = asStored(before)
            val tampered = mapOf(
                "title" to sent.copy(title = "Changed"),
                "icon" to sent.copy(icon = "Star"),
                "team" to sent.copy(team = JsonPrimitive("t")),
                "a property" to sent.copy(properties = sized("changed")),
                "a dropped property" to sent.copy(properties = JsonObject(emptyMap())),
                "a relation" to sent.copy(relations = JsonObject(emptyMap())),
                "the identifier" to sent.copy(identifier = unique("ent-esw-renamed")),
            )
            tampered.forEach { (what, request) ->
                assertFailsWith<BadRequestException>("keep must refuse $what") {
                    keepLocal(created.id, request, actor, url, baselineOf(sent), before.updatedAt)
                }
                assertFailsWith<BadRequestException>("unlink must refuse $what") {
                    service.update(created.id, request, actor, kind = EntityWriteKind.UNLINK)
                }
            }
            assertEquals(before, service.read(created.id), "every refusal left the row exactly as it was")

            // The same document in another spelling is still the same document: null members and key order are not changes.
            val respelled = sent.copy(
                properties = buildJsonObject { put("gone", JsonNull); put("size", "one") },
                relations = buildJsonObject { put("peer", peerId); put("other", JsonNull) },
            )
            val kept = keepLocal(created.id, respelled, actor, url, baselineOf(sent), before.updatedAt)
            assertEquals(1, kept.affected)
            val after = assertNotNull(service.read(created.id))
            assertEquals(before.properties, after.properties, "the stored document itself is kept, not the respelled request")
            assertEquals(before.relations, after.relations)

            // Misuse is a programming error, not a request outcome.
            assertFailsWith<IllegalArgumentException> {
                service.update(created.id, sent, actor, SourceWrite.FromRequest, kind = EntityWriteKind.SYNC_KEPT_LOCAL)
            }
            assertFailsWith<IllegalArgumentException> {
                service.update(created.id, sent, actor, SourceWrite.Reviewed(url, baselineOf(sent)), kind = EntityWriteKind.EDIT)
            }
            assertFailsWith<IllegalArgumentException>("an unlink must clear the reference") {
                service.update(created.id, sent.copy(sourceUrl = url), actor, kind = EntityWriteKind.UNLINK)
            }
            assertFailsWith<IllegalStateException>("Reviewed is no create posture") {
                service.create(entity(bp, unique("ent-esw-create")), actor, SourceWrite.Reviewed(url, baselineOf(sent)))
            }
        } finally {
            TestEntities.remove(id, peerId)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a stale entity carrying findings can still be kept and unlinked while an ordinary save of it is refused`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("esw-lenient")
        val bp = unique("bp-esw-lenient")
        val keptId = unique("ent-esw-kept")
        val unlinkedId = unique("ent-esw-unlinked")
        val url = location(keptId)
        try {
            blueprint(bp, actor)
            val a = service.create(entity(bp, keptId, sourceUrl = url), actor, SourceWrite.Synced(url))
            val b = service.create(entity(bp, unlinkedId, sourceUrl = url), actor, SourceWrite.Synced(url))
            // The blueprint no longer declares `size`: both stored documents now carry an UNKNOWN_PROPERTY finding.
            replaceDefinition(bp, BlueprintDefinition())
            val staleA = assertNotNull(service.read(a.id))
            val staleB = assertNotNull(service.read(b.id))
            assertTrue(staleA.findings.isNotEmpty() && staleB.findings.isNotEmpty())
            assertFailsWith<EntityInvalidException>("the control: an ordinary save is strict") {
                service.update(a.id, asStored(staleA, url), actor)
            }

            val declined = baselineOf(entity(bp, keptId, size = "remote"))
            val kept = keepLocal(a.id, asStored(staleA, url), actor, url, declined, staleA.updatedAt)
            assertEquals(1, kept.affected)
            val unlink = service.update(b.id, asStored(staleB), actor, kind = EntityWriteKind.UNLINK, expectedUpdatedAt = staleB.updatedAt)
            assertEquals(1, unlink.affected)
            assertEquals(staleA.properties, assertNotNull(service.read(a.id)).properties)
            assertNull(assertNotNull(service.read(b.id)).sourceUrl)
        } finally {
            TestEntities.remove(keptId, unlinkedId)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `unlinking clears the reference and the sync state and records one UPDATED event through the sourceUrl change`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("esw-unlink")
        val bp = unique("bp-esw-unlink")
        val id = unique("ent-esw-unlink")
        val loose = unique("ent-esw-loose")
        val url = location(id)
        try {
            blueprint(bp, actor)
            val created = service.create(entity(bp, id, sourceUrl = url), actor, SourceWrite.Synced(url))
            val before = assertNotNull(service.read(created.id))
            val result = service.update(
                created.id, asStored(before), actor, kind = EntityWriteKind.UNLINK, expectedUpdatedAt = before.updatedAt,
            )
            assertEquals(1, result.affected)
            val after = assertNotNull(service.read(created.id))
            assertNull(after.sourceUrl)
            assertEquals(0L, after.lastSyncedAt)
            assertNull(assertNotNull(service.syncState(created.id)).syncedDocument, "the baseline goes with the reference")
            assertEquals(before.properties, after.properties)

            val events = TestEntityEvents.of(created.id)
            assertEquals(listOf(EntityEventType.CREATED, EntityEventType.UPDATED), events.map { it.type })
            val event = events.last()
            assertNull(event.params["origin"], "an unlink has no origin of its own")
            assertEquals(listOf("sourceUrl"), event.params["changed"]?.split(","))

            // Unlinking an entity that has no reference changes nothing the history has a word for.
            val never = service.create(entity(bp, loose), actor)
            service.update(never.id, asStored(never), actor, kind = EntityWriteKind.UNLINK)
            assertEquals(listOf(EntityEventType.CREATED), TestEntityEvents.of(never.id).map { it.type })
        } finally {
            TestEntities.remove(id, loose)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `delete takes an optional write-version and refuses a row that moved, before looking for referrers`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("esw-delete")
        val bp = unique("bp-esw-delete")
        val target = unique("ent-esw-target")
        val referrer = unique("ent-esw-referrer")
        val plain = unique("ent-esw-plain")
        try {
            blueprint(bp, actor)
            val a = service.create(entity(bp, plain), actor)
            assertFailsWith<EntityStaleException> { service.delete(a.id, actor, expectedUpdatedAt = a.updatedAt - 1) }
            assertNotNull(service.read(a.id), "a stale delete deletes nothing")
            assertEquals(1, service.delete(a.id, actor, expectedUpdatedAt = a.updatedAt).affected)
            assertNull(service.read(a.id))
            assertEquals(0, service.delete(a.id, actor, expectedUpdatedAt = a.updatedAt).affected, "a vanished row is 0, as before")

            // A moved AND referenced entity is stale first: the caller re-checks, it is not told about referrers it never saw.
            val t = service.create(entity(bp, target), actor)
            service.create(entity(bp, referrer, peer = target), actor)
            assertFailsWith<EntityStaleException> { service.delete(t.id, actor, expectedUpdatedAt = t.updatedAt - 1) }
            assertFailsWith<EntityReferencedException> { service.delete(t.id, actor, expectedUpdatedAt = t.updatedAt) }
            assertFailsWith<EntityReferencedException> { service.delete(t.id, actor) }
        } finally {
            TestEntities.remove(referrer, target, plain)
            TestBlueprints.remove(bp)
        }
    }
}
