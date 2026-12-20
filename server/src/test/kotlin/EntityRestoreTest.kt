package ch.nokillswit

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.entities.EntityInvalidProblem
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityRestoreCheckResponse
import ch.nokillswit.entities.EntityRestoreOutcome
import ch.nokillswit.entities.EntityRestoreRequest
import ch.nokillswit.entities.EntityRestoreResponse
import ch.nokillswit.entities.EntityVersionPageResponse
import ch.nokillswit.entities.restoreCheckBody
import ch.nokillswit.entities.restoreVersion
import ch.nokillswit.entities.syncFromSource
import ch.nokillswit.infra.concurrency.READ_BUDGET_BYTES
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadLedgerKey
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `GET`/`POST /api/v1/entities/{id}/versions/{version}/restore` (2.78.0): an old version's content becomes a NEW version on top through
 * the ordinary strict, stamp-guarded replace — the identifier and the source reference stay, a version that no longer fits is refused
 * with the findings the check announced, and a restore of what the entity already holds writes nothing.
 */
class EntityRestoreTest {

    private val service get() = TestEntities.service

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun restorePath(id: UInt, version: Int) = "/api/v1/entities/$id/versions/$version/restore"

    private suspend fun HttpClient.check(id: UInt, version: Int): EntityRestoreCheckResponse = get(restorePath(id, version)).body()

    private suspend fun HttpClient.restore(id: UInt, version: Int, expected: Long? = null) =
        postJson(restorePath(id, version), EntityRestoreRequest(expected))

    /** `tier`, `name` and an optional self-relation `peer`; [extra] adds or drops properties for the changed-blueprint journeys. */
    private fun blueprintRequest(id: String, extra: Map<String, PropertyDefinition>, required: List<String> = emptyList()) =
        BlueprintRequest(
            identifier = id, title = "T",
            schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "number")) + extra, required = required),
            relations = mapOf("peer" to RelationDefinition(title = "Peer", target = id, required = false, many = false)),
        )

    private val named = mapOf("name" to PropertyDefinition(type = "string"))

    private fun entity(bp: String, id: String, tier: Int, name: String? = null, peer: String? = null, title: String = "T") = EntityRequest(
        bp, id, title,
        properties = buildJsonObject {
            put("tier", tier)
            name?.let { put("name", it) }
        },
        relations = buildJsonObject { peer?.let { put("peer", it) } },
    )

    /** Waits until the clock has moved past [stamp], so the next write's stamp differs from it. */
    private suspend fun laterThan(stamp: Long) {
        while (System.currentTimeMillis() <= stamp) delay(1)
    }

    private class Fixture(val bp: String, val bpId: UInt, val id: String, val user: UInt, val client: HttpClient)

    /** One user, one blueprint and one entity name, removed afterwards (with [others] of the same blueprint). */
    private fun journey(others: Int = 0, block: suspend ApplicationTestBuilder.(Fixture, List<String>) -> Unit) = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("restore")
        val user = TestUsers.seed(email, "pw", name = "Restorer", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-restore")
        val id = unique("ent-restore")
        val rest = List(others) { unique("ent-restore-other") }
        try {
            val stored = TestBlueprints.service.create(blueprintRequest(bp, named), user)
            block(Fixture(bp, stored.id, id, user, client), rest)
        } finally {
            TestEntities.remove(id, *rest.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `both routes answer 401 to an anonymous caller`() = testApplication {
        usePostgresTestcontainer()
        val anonymous = jsonClient()
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get(restorePath(1u, 1)).status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.restore(1u, 1).status)
    }

    @Test
    fun `a restore stores the old content as a new version, with its history entry, its review and its audit line`() = journey { fx, _ ->
        val author = TestUsers.seed(uniqueEmail("restore-author"), "pw", name = "Author", role = UserRole.USER)
        val created = service.create(
            entity(fx.bp, fx.id, 1, name = "FIRST-VALUE", title = "First").copy(icon = "Rocket"), author,
        )
        service.update(created.id, entity(fx.bp, fx.id, 2, title = "Second"), author)
        TestEntities.backdateReview(created.id, 1_000L, by = author)

        val check = fx.client.check(created.id, 1)
        assertEquals(2, check.currentVersion)
        assertEquals(4, check.changedFields, "title, icon, tier and name")
        assertEquals(emptyList(), check.findings)
        assertEquals("First", check.content.title)
        assertEquals(2L, TestEntityEvents.count(created.id), "the check records nothing")
        assertEquals(listOf(1, 2), TestEntityVersions.numbers(created.id), "and stores nothing")

        withAuditCapture { capture ->
            val response = fx.client.restore(created.id, 1, check.updatedAt)
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(3, response.body<EntityRestoreResponse>().version)
            val line = assertNotNull(
                capture.awaitEvent { it.message == "entity_version.restored" && it.hasKeyValue("entityId", created.id.toLong()) },
            )
            assertTrue(line.hasKeyValue("version", 1) && line.hasKeyValue("newVersion", 3))
            assertTrue(line.hasKeyValue("blueprint", fx.bp) && line.hasKeyValue("identifier", fx.id))
            assertTrue(line.keyValuePairs.orEmpty().none { "FIRST-VALUE" in it.value.toString() }, "never content")
        }

        val now = assertNotNull(service.read(created.id))
        assertEquals(listOf("First", "Rocket"), listOf(now.title, now.icon))
        assertEquals(entity(fx.bp, fx.id, 1, name = "FIRST-VALUE").properties, now.properties)
        val review = TestEntities.reviewOf(created.id)
        assertEquals(fx.user, review.lastReviewedBy, "a restore is a review, like an edit")
        val event = TestEntityEvents.of(created.id).last()
        assertEquals("UPDATED", event.type.name)
        assertEquals("restore", event.params["origin"])
        assertEquals("1", event.params["restoredVersion"])
        assertEquals(fx.user, event.userId)
        val newest = fx.client.get("/api/v1/entities/${created.id}/versions").body<EntityVersionPageResponse>().items.first()
        assertEquals(listOf(3, "RESTORE", 4, event.id), listOf(newest.version, newest.origin.name, newest.changedFields, newest.eventId))
        val versions = TestEntityVersions.of(created.id)
        assertEquals(versions.first().document, versions.last().document, "the restored document is the old one, byte for byte")
        TestEntityVersions.assertInvariants(created.id)

        // Undone the same way: the version the restore replaced is still there.
        assertEquals(4, fx.client.restore(created.id, 2).body<EntityRestoreResponse>().version, "without a stamp it is unguarded")
        assertEquals("Second", assertNotNull(service.read(created.id)).title)
    }

    @Test
    fun `a renamed entity keeps its identifier and the version's references to itself follow it`() = journey(others = 1) { fx, (renamed) ->
        val created = service.create(entity(fx.bp, fx.id, 1), fx.user)
        service.update(created.id, entity(fx.bp, fx.id, 1, peer = fx.id), fx.user)
        service.update(created.id, entity(fx.bp, renamed, 3), fx.user)

        val check = fx.client.check(created.id, 2)
        assertEquals(emptyList(), check.findings)
        assertEquals(renamed, check.content.identifier)
        assertEquals(JsonPrimitive(renamed), check.content.relations["peer"])
        assertEquals(HttpStatusCode.OK, fx.client.restore(created.id, 2, check.updatedAt).status)
        val now = assertNotNull(service.read(created.id))
        assertEquals(renamed, now.identifier)
        assertEquals(JsonPrimitive(renamed), now.relations["peer"])
        assertEquals(JsonPrimitive(1), now.properties["tier"])
    }

    @Test
    fun `a version naming an entity that is gone is refused with the findings the check announced`() = journey(others = 1) { fx, (peer) ->
        val target = service.create(entity(fx.bp, peer, 1), fx.user)
        val created = service.create(entity(fx.bp, fx.id, 1, peer = peer), fx.user)
        service.update(created.id, entity(fx.bp, fx.id, 2), fx.user)
        service.delete(target.id, fx.user)
        val before = assertNotNull(service.read(created.id))

        val check = fx.client.check(created.id, 1)
        assertEquals(listOf("relations.peer"), check.findings.map { it.field })
        val refused = fx.client.restore(created.id, 1, check.updatedAt)
        assertEquals(HttpStatusCode.BadRequest, refused.status)
        assertEquals(check.findings, refused.body<EntityInvalidProblem>().findings)
        val after = assertNotNull(service.read(created.id))
        assertEquals(before.updatedAt, after.updatedAt, "nothing written")
        assertEquals(listOf(1, 2), TestEntityVersions.numbers(created.id))
        assertEquals(2L, TestEntityEvents.count(created.id))
    }

    @Test
    fun `a version the blueprint has moved past is refused, naming the dropped and the newly required field`() = journey { fx, _ ->
        val created = service.create(entity(fx.bp, fx.id, 1, name = "n"), fx.user)
        service.update(created.id, entity(fx.bp, fx.id, 2), fx.user)
        TestBlueprints.service.update(
            fx.bpId, blueprintRequest(fx.bp, mapOf("owner" to PropertyDefinition(type = "string")), required = listOf("owner")),
        )
        val check = fx.client.check(created.id, 1)
        assertEquals(setOf("properties.name", "properties.owner"), check.findings.map { it.field }.toSet())
        assertEquals(JsonPrimitive("n"), check.content.properties["name"], "the content still shows what the version holds")
        assertEquals(HttpStatusCode.BadRequest, fx.client.restore(created.id, 1).status)
    }

    @Test
    fun `an entity changed since the check answers 409 and is left alone`() = journey { fx, _ ->
        val created = service.create(entity(fx.bp, fx.id, 1), fx.user)
        service.update(created.id, entity(fx.bp, fx.id, 2), fx.user)
        val check = fx.client.check(created.id, 1)
        laterThan(check.updatedAt)
        service.update(created.id, entity(fx.bp, fx.id, 3), fx.user)

        val stale = fx.client.restore(created.id, 1, check.updatedAt)
        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertEquals("urn:toadie:entity-changed", stale.body<ProblemDetail>().type)
        assertEquals(listOf(1, 2, 3), TestEntityVersions.numbers(created.id))
        assertEquals(JsonPrimitive(3), assertNotNull(service.read(created.id)).properties["tier"])
        // Stale wins over "nothing to change": the answer is about the copy the person compared.
        assertEquals(HttpStatusCode.Conflict, fx.client.restore(created.id, 3, check.updatedAt).status)
    }

    @Test
    fun `restoring what the entity already holds writes nothing`() = journey { fx, _ ->
        val created = service.create(entity(fx.bp, fx.id, 1), fx.user)
        service.update(created.id, entity(fx.bp, fx.id, 2), fx.user)
        service.update(created.id, entity(fx.bp, fx.id, 1), fx.user)
        val before = assertNotNull(service.read(created.id))
        val revision = TestOntologyRevision.current()
        for (version in listOf(1, 3)) {
            assertEquals(0, fx.client.check(created.id, version).changedFields)
            val response = fx.client.restore(created.id, version, before.updatedAt)
            assertEquals(HttpStatusCode.OK, response.status)
            assertNull(response.body<EntityRestoreResponse>().version)
        }
        assertEquals(before.updatedAt, assertNotNull(service.read(created.id)).updatedAt)
        assertEquals(listOf(1, 2, 3), TestEntityVersions.numbers(created.id))
        assertEquals(3L, TestEntityEvents.count(created.id))
        assertEquals(revision, TestOntologyRevision.current())
    }

    @Test
    fun `a linked entity keeps its source and its sync state and reads as changed locally`() = journey { fx, _ ->
        val url = "https://raw.githubusercontent.com/acme/${fx.id}/main/entity.json"
        val created = service.create(entity(fx.bp, fx.id, 1), fx.user)
        service.update(created.id, entity(fx.bp, fx.id, 1).copy(sourceUrl = url), fx.user)
        service.syncFromSource(created.id, entity(fx.bp, fx.id, 2), fx.user)
        val synced = assertNotNull(service.read(created.id))
        laterThan(synced.updatedAt)

        assertEquals(HttpStatusCode.OK, fx.client.restore(created.id, 1, synced.updatedAt).status)
        val now = assertNotNull(service.read(created.id))
        assertEquals(JsonPrimitive(1), now.properties["tier"])
        assertEquals(url, now.sourceUrl)
        assertEquals(synced.lastSyncedAt, now.lastSyncedAt)
        assertNotEquals(0L, now.lastSyncedAt)
        assertTrue(now.updatedAt > now.lastSyncedAt, "local changes")
    }

    @Test
    fun `an unknown entity, version or another entity's version is 404 and a number below 1 is 400`() = journey(others = 1) { fx, (other) ->
        val created = service.create(entity(fx.bp, fx.id, 1), fx.user)
        val second = service.create(entity(fx.bp, other, 1), fx.user)
        service.update(created.id, entity(fx.bp, fx.id, 2), fx.user)
        service.update(created.id, entity(fx.bp, fx.id, 3), fx.user)
        service.versionService.delete(created.id, 1)

        for ((id, version, status) in listOf(
            Triple(created.id, 1, HttpStatusCode.NotFound),
            Triple(created.id, 9, HttpStatusCode.NotFound),
            Triple(second.id, 2, HttpStatusCode.NotFound),
            Triple(999_999_999u, 1, HttpStatusCode.NotFound),
            Triple(created.id, 0, HttpStatusCode.BadRequest),
            Triple(999_999_999u, 0, HttpStatusCode.BadRequest),
        )) {
            assertEquals(status, fx.client.get(restorePath(id, version)).status, "GET $id/$version")
            assertEquals(status, fx.client.restore(id, version, expected = 1).status, "POST $id/$version")
        }
        service.delete(created.id, fx.user)
        assertEquals(HttpStatusCode.NotFound, fx.client.get(restorePath(created.id, 2)).status)
        assertEquals(HttpStatusCode.NotFound, fx.client.restore(created.id, 2).status)
    }

    @Test
    fun `both routes admit the version through the read ledger and no cache keeps the check`() = journey { fx, _ ->
        val created = service.create(entity(fx.bp, fx.id, 1), fx.user)
        service.update(created.id, entity(fx.bp, fx.id, 2), fx.user)
        assertEquals("no-store", fx.client.get(restorePath(created.id, 1)).headers[HttpHeaders.CacheControl])
        val ledger = checkNotNull(application.attributes[ReadLedgerKey])
        ledger.open().use { holder ->
            holder.reserve(READ_BUDGET_BYTES - 1)
            for (busy in listOf(fx.client.get(restorePath(created.id, 1)), fx.client.restore(created.id, 1))) {
                assertEquals(HttpStatusCode.TooManyRequests, busy.status)
                assertEquals("1", busy.headers[HttpHeaders.RetryAfter])
            }
        }
        assertEquals(listOf(1, 2), TestEntityVersions.numbers(created.id))
        assertEquals(HttpStatusCode.OK, fx.client.restore(created.id, 1).status)
        assertEquals(0L, ledger.inFlightBytes, "released after")
    }

    @Test
    fun `a reference to another entity whose identifier this one has taken since is refused, never turned into a self-reference`() =
        journey(others = 1) { fx, (other) ->
            val target = service.create(entity(fx.bp, other, 1), fx.user)
            val created = service.create(entity(fx.bp, fx.id, 1, peer = other), fx.user)
            service.update(created.id, entity(fx.bp, fx.id, 2), fx.user)
            service.delete(target.id, fx.user)
            service.update(created.id, entity(fx.bp, other, 2), fx.user)

            val check = fx.client.check(created.id, 1)
            assertEquals(listOf("relations.peer"), check.findings.map { it.field })
            assertTrue("belongs to this entity itself" in check.findings.single().message, "says why, not that it does not exist")
            val refused = fx.client.restore(created.id, 1)
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertEquals(check.findings, refused.body<EntityInvalidProblem>().findings)
            assertNull(assertNotNull(service.read(created.id)).relations["peer"])
        }

    @Test
    fun `the team comes back with the version, and one that is gone or no longer allowed is refused`() = journey { fx, _ ->
        val team = unique("team-restore")
        try {
            val teamId = service.create(EntityRequest("_team", team, "Team"), fx.user).id
            val created = service.create(entity(fx.bp, fx.id, 1).copy(team = JsonPrimitive(team)), fx.user)
            service.update(created.id, entity(fx.bp, fx.id, 1), fx.user)
            assertEquals(HttpStatusCode.OK, fx.client.restore(created.id, 1).status)
            assertEquals(JsonPrimitive(team), assertNotNull(service.read(created.id)).team)
            TestEntityVersions.assertInvariants(created.id)

            service.update(created.id, entity(fx.bp, fx.id, 1), fx.user)
            service.delete(teamId, fx.user)
            assertEquals(listOf("TEAM_TARGET_MISSING"), fx.client.check(created.id, 1).findings.map { it.code })
            assertEquals(HttpStatusCode.BadRequest, fx.client.restore(created.id, 1).status)

            TestBlueprints.service.update(
                fx.bpId, blueprintRequest(fx.bp, named).copy(ownership = OwnershipDefinition(type = "Inherited", path = "peer")),
            )
            assertEquals(listOf("TEAM_NOT_ALLOWED"), fx.client.check(created.id, 1).findings.map { it.code })
            assertEquals(HttpStatusCode.BadRequest, fx.client.restore(created.id, 1).status)
        } finally {
            TestEntities.remove(fx.id, team)
        }
    }

    @Test
    fun `a renamed team that owned itself owns itself again`() = journey { fx, _ ->
        val old = unique("team-restore-old")
        val new = unique("team-restore-new")
        try {
            val id = service.create(EntityRequest("_team", old, "One"), fx.user).id
            service.update(id, EntityRequest("_team", old, "Two", team = JsonPrimitive(old)), fx.user)
            service.update(id, EntityRequest("_team", new, "Three"), fx.user)
            val check = fx.client.check(id, 2)
            assertEquals(emptyList(), check.findings)
            assertEquals(JsonPrimitive(new), check.content.team)
            assertEquals(HttpStatusCode.OK, fx.client.restore(id, 2, check.updatedAt).status)
            val now = assertNotNull(service.read(id))
            assertEquals(listOf(new, "Two"), listOf(now.identifier, now.title))
            assertEquals(JsonPrimitive(new), now.team)
        } finally {
            TestEntities.remove(old, new)
        }
    }

    @Test
    fun `at the limit of kept versions the restored state and the one it replaced both stay`() = journey { fx, _ ->
        val small = TestEntities.tunedService(versionsKept = 2)
        val created = small.create(entity(fx.bp, fx.id, 1), fx.user)
        small.update(created.id, entity(fx.bp, fx.id, 2), fx.user)
        val outcome = small.restoreVersion(created.id, 1, fx.user, expectedUpdatedAt = null)
        assertEquals(3, (outcome as EntityRestoreOutcome.Restored).version)
        assertEquals(listOf(2, 3), TestEntityVersions.numbers(created.id), "the oldest goes, as after any save")
        TestEntityVersions.assertInvariants(created.id, kept = 2)
        small.restoreVersion(created.id, 2, fx.user, expectedUpdatedAt = null)
        assertEquals(JsonPrimitive(2), assertNotNull(service.read(created.id)).properties["tier"], "and the restore can be undone")
    }

    @Test
    fun `the workspace's byte limit refuses the restore itself and leaves everything as it was`() = journey { fx, _ ->
        val created = service.create(entity(fx.bp, fx.id, 1, name = "a longer document than the current one"), fx.user)
        service.update(created.id, entity(fx.bp, fx.id, 2), fx.user)
        val full = TestEntities.tunedService(workspaceDocumentBytes = 1)
        assertNotNull(full.restoreCheckBody(created.id, 1), "the dry run does not judge it")
        assertFailsWith<BadRequestException> { full.restoreVersion(created.id, 1, fx.user, expectedUpdatedAt = null) }
        assertEquals(listOf(1, 2), TestEntityVersions.numbers(created.id))
        assertEquals(JsonPrimitive(2), assertNotNull(service.read(created.id)).properties["tier"])
    }

    @Test
    fun `a dry run that needs the whole target snapshot is admitted through the read ledger`() = journey { fx, _ ->
        val created = service.create(entity(fx.bp, fx.id, 1), fx.user)
        service.update(created.id, entity(fx.bp, fx.id, 2), fx.user)
        val ledger = ReadLedger()
        val whole = TestEntities.tunedService(readLedger = ledger, narrowReads = false)
        assertNotNull(whole.restoreCheckBody(created.id, 1))
        ledger.open().use { holder ->
            // Room for the one small version, not for the rows of the blueprint the relation targets.
            holder.reserve(READ_BUDGET_BYTES - 500)
            assertFailsWith<TooManyRequestsException> { whole.restoreCheckBody(created.id, 1) }
            // The restore itself is a writer, serialized by the lock: it needs no room for them.
            assertNotNull(whole.restoreVersion(created.id, 1, fx.user, expectedUpdatedAt = null))
        }
        assertEquals(0L, ledger.inFlightBytes)
        assertEquals(listOf(1, 2, 3), TestEntityVersions.numbers(created.id))
    }
}
