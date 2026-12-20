package ch.nokillswit

import ch.nokillswit.blueprints.ArrayItems
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.entities.EntityChangeSet
import ch.nokillswit.entities.EntityEventRedactionCheckResponse
import ch.nokillswit.entities.EntityEventRedactionRequest
import ch.nokillswit.entities.EntityEventRedactionResponse
import ch.nokillswit.entities.EntityEventResponse
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityWriteKind
import ch.nokillswit.entities.PARAM_REDACTED_AT
import ch.nokillswit.entities.holdsValues
import ch.nokillswit.entities.redactParams
import ch.nokillswit.entities.replaceEvent
import ch.nokillswit.infra.db.FieldChange
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val SECRET = "PASTED-SECRET"

/**
 * `GET`/`POST /api/v1/entities/{id}/events/{eventId}/redact` (2.79.0): an administrator removes the recorded values of a History entry.
 * The entry keeps its time, actor and changed field names; with `includeRelated` the entity's other entries that hold a value for the
 * same fields are blanked too; nothing else is touched, and the audit line carries ids and a count only.
 */
class EntityEventRedactionTest {

    private val service get() = TestEntities.service

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun path(entityId: UInt, eventId: UInt) = "/api/v1/entities/$entityId/events/$eventId/redact"

    private suspend fun HttpClient.related(entityId: UInt, eventId: UInt): Int =
        get(path(entityId, eventId)).body<EntityEventRedactionCheckResponse>().relatedEvents

    private suspend fun HttpClient.redact(entityId: UInt, eventId: UInt, includeRelated: Boolean = false) =
        post(path(entityId, eventId)) {
            contentType(ContentType.Application.Json)
            setBody(EntityEventRedactionRequest(includeRelated))
        }

    private suspend fun HttpClient.redacted(entityId: UInt, eventId: UInt, includeRelated: Boolean = false): Int {
        val response = redact(entityId, eventId, includeRelated)
        assertEquals(HttpStatusCode.OK, response.status)
        return response.body<EntityEventRedactionResponse>().redactedEvents
    }

    private class Fixture(val bp: String, val ids: List<String>, val owner: UInt, val admin: HttpClient, val plain: HttpClient)

    /** An administrator, an ordinary user, one blueprint (`name`, `tier`, `tags`, `peer`) and two entity names. */
    private fun journey(block: suspend ApplicationTestBuilder.(Fixture) -> Unit) = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("redact-admin", UserRole.ADMIN)
        val plain = seededClient("redact-plain", UserRole.USER)
        val owner = TestUsers.seed(uniqueEmail("redact-owner"), "pw", name = "Owner", role = UserRole.USER)
        val bp = unique("bp-redact")
        val ids = List(3) { unique("ent-redact") }
        try {
            TestBlueprints.service.create(
                BlueprintRequest(
                    identifier = bp, title = "T",
                    schema = BlueprintSchema(
                        properties = mapOf(
                            "name" to PropertyDefinition(type = "string"),
                            "tier" to PropertyDefinition(type = "number"),
                            "tags" to PropertyDefinition(type = "array", items = ArrayItems(type = "string")),
                        ),
                    ),
                    relations = mapOf("peer" to RelationDefinition(title = "Peer", target = bp, required = false, many = false)),
                ),
                owner,
            )
            block(Fixture(bp, ids, owner, admin, plain))
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    private fun entity(fx: Fixture, id: String, name: String?, tier: Int = 1, tags: List<String> = emptyList(), peer: String? = null) =
        EntityRequest(
            fx.bp, id, "T",
            properties = buildJsonObject {
                name?.let { put("name", it) }
                put("tier", tier)
                if (tags.isNotEmpty()) put("tags", JsonArray(tags.map(::JsonPrimitive)))
            },
            relations = buildJsonObject { peer?.let { put("peer", it) } },
        )

    private fun EntityEventResponse.mark(): Long? = params[PARAM_REDACTED_AT]?.toLong()

    @Test
    fun `an anonymous caller gets 401, an ordinary user 403 before any other check`() = journey { fx ->
        val anonymous = jsonClient()
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get(path(1u, 1u)).status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.redact(1u, 1u).status)

        val created = service.create(entity(fx, fx.ids[0], SECRET), fx.owner)
        service.update(created.id, entity(fx, fx.ids[0], "clean"), fx.owner)
        val entry = TestEntityEvents.of(created.id).last()
        assertEquals(HttpStatusCode.Forbidden, fx.plain.get(path(created.id, entry.id)).status)
        assertEquals(HttpStatusCode.Forbidden, fx.plain.redact(created.id, entry.id).status)
        assertEquals(HttpStatusCode.Forbidden, fx.plain.get(path(999_999_999u, 1u)).status, "403 before 404")
        val badBody = fx.plain.post(path(created.id, entry.id)) {
            contentType(ContentType.Application.Json)
            setBody("[]")
        }
        assertEquals(HttpStatusCode.Forbidden, badBody.status, "403 before 400")
        assertEquals(SECRET, TestEntityEvents.of(created.id).last().params["properties.name.from"], "nothing was removed")
    }

    @Test
    fun `an unknown entity or entry, another entity's entry and a deleted entity are 404`() = journey { fx ->
        val mine = service.create(entity(fx, fx.ids[0], "a"), fx.owner)
        val other = service.create(entity(fx, fx.ids[1], SECRET), fx.owner)
        service.update(other.id, entity(fx, fx.ids[1], "b"), fx.owner)
        val foreign = TestEntityEvents.of(other.id).last()
        for ((entityId, eventId) in listOf(999_999_999u to foreign.id, mine.id to 999_999_999u, mine.id to foreign.id)) {
            assertEquals(HttpStatusCode.NotFound, fx.admin.get(path(entityId, eventId)).status)
            assertEquals(HttpStatusCode.NotFound, fx.admin.redact(entityId, eventId, includeRelated = true).status)
        }
        service.delete(other.id, fx.owner)
        assertEquals(HttpStatusCode.NotFound, fx.admin.get(path(other.id, foreign.id)).status)
        assertEquals(HttpStatusCode.NotFound, fx.admin.redact(other.id, foreign.id).status)
        assertEquals(foreign.params, TestEntityEvents.of(other.id).first { it.id == foreign.id }.params)
    }

    @Test
    fun `one entry loses its values and nothing else changes`() = journey { fx ->
        val created = service.create(entity(fx, fx.ids[0], "before", tags = listOf("keep")), fx.owner)
        service.update(created.id, entity(fx, fx.ids[0], SECRET, tier = 2, tags = listOf("keep", "$SECRET-tag")), fx.owner)
        service.update(created.id, entity(fx, fx.ids[0], "after", tier = 2, tags = listOf("keep")), fx.owner)
        val (creation, paste, removal) = TestEntityEvents.of(created.id)
        assertEquals("$SECRET-tag", paste.params["properties.tags.added"])
        val stored = assertNotNull(service.read(created.id))
        val review = TestEntities.reviewOf(created.id)
        val versions = TestEntityVersions.of(created.id)
        val revision = TestOntologyRevision.current()

        assertEquals(1, fx.admin.related(created.id, paste.id), "the entry that removed the value")
        withAuditCapture { capture ->
            assertEquals(1, fx.admin.redacted(created.id, paste.id))
            val line = assertNotNull(
                capture.awaitEvent { it.message == "entity_event.redacted" && it.hasKeyValue("entityId", created.id.toLong()) },
            )
            assertTrue(line.hasKeyValue("eventId", paste.id.toLong()) && line.hasKeyValue("redactedEvents", 1))
            assertTrue(line.hasKeyValue("includeRelated", false))
            assertTrue(line.keyValuePairs.orEmpty().none { SECRET in it.value.toString() || fx.ids[0] in it.value.toString() })

            val after = TestEntityEvents.of(created.id)
            val blank = after.first { it.id == paste.id }
            assertTrue(line.hasKeyValue("redactedAt", assertNotNull(blank.mark())), "the line and the entry carry the same moment")
            assertEquals(setOf("changed", PARAM_REDACTED_AT), blank.params.keys)
            assertEquals(paste.params["changed"], blank.params["changed"])
            assertEquals(paste.copy(params = blank.params), blank, "time, actor and type stay")
            assertEquals(listOf(creation, removal), after.filter { it.id != paste.id }, "the other entries are as they were")

            // Twice changes nothing, the moment included, and writes no second line.
            assertEquals(0, fx.admin.redacted(created.id, paste.id))
            assertEquals(after, TestEntityEvents.of(created.id))
            assertEquals(1, capture.events.count {
                it.message == "entity_event.redacted" && it.hasKeyValue("entityId", created.id.toLong())
            })
        }
        assertEquals(stored, service.read(created.id))
        assertEquals(review, TestEntities.reviewOf(created.id))
        assertEquals(versions, TestEntityVersions.of(created.id))
        assertEquals(revision, TestOntologyRevision.current())
    }

    @Test
    fun `the related entries are this entity's entries with a value for the same fields, and they go together`() = journey { fx ->
        val created = service.create(entity(fx, fx.ids[0], "before"), fx.owner)
        service.update(created.id, entity(fx, fx.ids[0], SECRET), fx.owner)
        service.update(created.id, entity(fx, fx.ids[0], SECRET, tier = 2), fx.owner)
        service.update(created.id, entity(fx, fx.ids[0], "after", tier = 3), fx.owner)
        val other = service.create(entity(fx, fx.ids[1], SECRET), fx.owner)
        service.update(other.id, entity(fx, fx.ids[1], "x"), fx.owner)
        val before = TestEntityEvents.of(created.id)
        val paste = before[1]
        val elsewhere = TestEntityEvents.of(other.id)

        assertEquals(1, fx.admin.related(created.id, paste.id), "the tier-only entry and the creation are not related")
        assertEquals(2, fx.admin.redacted(created.id, paste.id, includeRelated = true))
        val after = TestEntityEvents.of(created.id)
        assertEquals(listOf(false, true, false, true), after.map { it.mark() != null })
        assertEquals(after[1].mark(), after[3].mark(), "one moment for the run")
        assertEquals(setOf("changed", PARAM_REDACTED_AT), after[3].params.keys, "the related entry goes whole, its tier value too")
        assertEquals(before[2], after[2])
        assertTrue(after.none { event -> event.params.values.any { SECRET in it } })
        assertEquals(elsewhere, TestEntityEvents.of(other.id), "another entity's history is not touched")
        assertEquals(0, fx.admin.related(created.id, paste.id))
    }

    @Test
    fun `an entry blanked earlier still leads to its related entries`() = journey { fx ->
        val created = service.create(entity(fx, fx.ids[0], SECRET), fx.owner)
        service.update(created.id, entity(fx, fx.ids[0], "b"), fx.owner)
        service.update(created.id, entity(fx, fx.ids[0], "c"), fx.owner)
        val first = TestEntityEvents.of(created.id)[1]
        assertEquals(1, fx.admin.redacted(created.id, first.id))
        val mark = TestEntityEvents.of(created.id)[1].mark()
        assertEquals(1, fx.admin.redacted(created.id, first.id, includeRelated = true), "only the other one held a value")
        assertEquals(mark, TestEntityEvents.of(created.id)[1].mark())
    }

    @Test
    fun `an entry that emptied the field holds the old value and is counted and blanked`() = journey { fx ->
        val created = service.create(entity(fx, fx.ids[0], null), fx.owner)
        service.update(created.id, entity(fx, fx.ids[0], SECRET), fx.owner)
        service.update(created.id, entity(fx, fx.ids[0], null), fx.owner)
        val (_, paste, cleared) = TestEntityEvents.of(created.id)
        assertEquals(SECRET, cleared.params["properties.name.from"])
        assertFalse("properties.name.to" in cleared.params)
        assertEquals(1, fx.admin.related(created.id, paste.id))
        assertEquals(2, fx.admin.redacted(created.id, paste.id, includeRelated = true))
        val page = fx.plain.get("/api/v1/entities/${created.id}/events")
        assertFalse(SECRET in page.bodyAsText())
        assertEquals("no-store", page.headers[HttpHeaders.CacheControl])
    }

    /** Documented, not prevented: the order is entity first, then history. */
    @Test
    fun `a value the entity still holds is recorded again by the next change, in an entry of its own`() = journey { fx ->
        val created = service.create(entity(fx, fx.ids[0], null), fx.owner)
        service.update(created.id, entity(fx, fx.ids[0], SECRET), fx.owner)
        val paste = TestEntityEvents.of(created.id).last()
        assertEquals(1, fx.admin.redacted(created.id, paste.id))
        service.update(created.id, entity(fx, fx.ids[0], "after"), fx.owner)
        val next = TestEntityEvents.of(created.id).last()
        assertEquals(SECRET, next.params["properties.name.from"])
        assertEquals(1, fx.admin.related(created.id, paste.id), "the cleaned entry still leads to it")
        assertEquals(1, fx.admin.redacted(created.id, next.id))
    }

    @Test
    fun `redactions of one entity that overlap blank every entry once and never fail`() = journey { fx ->
        repeat(5) { round ->
            val created = service.create(entity(fx, fx.ids[0], "a"), fx.owner)
            repeat(6) { service.update(created.id, entity(fx, fx.ids[0], "$SECRET-$it"), fx.owner) }
            val entries = TestEntityEvents.of(created.id).drop(1)
            val counts = coroutineScope {
                entries.map { entry -> async(Dispatchers.IO) { fx.admin.redacted(created.id, entry.id, includeRelated = true) } }.awaitAll()
            }
            assertEquals(entries.size, counts.sum(), "round $round: each entry is blanked by exactly one of them: $counts")
            assertEquals(1, TestEntityEvents.of(created.id).mapNotNull { it.mark() }.toSet().size, "the first moment stays")
            service.delete(created.id, fx.owner)
        }
    }

    @Test
    fun `an entry that records no value stays unmarked`() = journey { fx ->
        val created = service.create(entity(fx, fx.ids[0], "a"), fx.owner)
        val creation = TestEntityEvents.of(created.id).single()
        assertEquals(0, fx.admin.related(created.id, creation.id))
        assertEquals(0, fx.admin.redacted(created.id, creation.id, includeRelated = true))
        assertEquals(creation, TestEntityEvents.of(created.id).single())
    }

    @Test
    fun `a rename's entries lose both identifiers, and a referrer's entry keeps what caused it`() = journey { fx ->
        val target = service.create(entity(fx, fx.ids[0], null), fx.owner)
        val referrer = service.create(entity(fx, fx.ids[1], null, peer = fx.ids[0]), fx.owner)
        service.update(target.id, entity(fx, fx.ids[2], null), fx.owner)
        val own = TestEntityEvents.of(target.id).last()
        val cascade = TestEntityEvents.of(referrer.id).last()
        assertEquals(1, fx.admin.redacted(target.id, own.id))
        assertEquals(fx.ids[0], TestEntityEvents.of(referrer.id).last().params["causeFrom"], "another entity's entry is its own")
        assertEquals(1, fx.admin.redacted(referrer.id, cascade.id))
        val ownAfter = TestEntityEvents.of(target.id).last().params
        val cascadeAfter = TestEntityEvents.of(referrer.id).last().params
        assertEquals(setOf("changed", "cascaded", PARAM_REDACTED_AT), ownAfter.keys)
        assertEquals(setOf("origin", "causeEntityId", "causeBlueprint", "changed", PARAM_REDACTED_AT), cascadeAfter.keys)
        assertTrue((ownAfter.values + cascadeAfter.values).none { it == fx.ids[0] || it == fx.ids[2] })
    }

    @Test
    fun `related entries are found past one batch`() = journey { fx ->
        val created = service.create(entity(fx, fx.ids[0], "a"), fx.owner)
        service.update(created.id, entity(fx, fx.ids[0], SECRET), fx.owner)
        val paste = TestEntityEvents.of(created.id).last()
        TestEntityEvents.plant(created.id, fx.owner, List(450) { mapOf("changed" to "properties.name", "properties.name.to" to "v$it") })
        assertEquals(450, fx.admin.related(created.id, paste.id))
        assertEquals(451, fx.admin.redacted(created.id, paste.id, includeRelated = true))
        assertEquals(0, fx.admin.related(created.id, paste.id))
    }

    /** The allowlist against every param a write can mint: what is kept holds no typed value, and an unknown param goes. */
    @Test
    fun `only field names, ids, counts and markers survive`() {
        val changes = EntityChangeSet(
            listOf(FieldChange("title", "v1", "v2"), FieldChange("properties.x.from", "v3", "v4"), FieldChange("team", added = listOf("v5"),
                removed = listOf("v6"))),
            more = 3,
        )
        val params = assertNotNull(
            replaceEvent(EntityWriteKind.RESTORE, synced = false, changes, cascaded = 2, bulkId = "b", restoredVersion = 4),
        ).params + mapOf("blueprint" to "bp", "aLaterParam" to "v7")
        assertTrue(holdsValues(params))
        val blank = redactParams(params, 99L)
        assertEquals(
            mapOf(
                "origin" to "restore", "bulkId" to "b", "restoredVersion" to "4", "cascaded" to "2", "blueprint" to "bp",
                "changed" to "title,properties.x.from,team", "more" to "3", PARAM_REDACTED_AT to "99",
            ),
            blank,
        )
        assertFalse(holdsValues(blank))
    }
}
