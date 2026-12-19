package ch.nokillswit

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.entities.EntityEventType
import ch.nokillswit.entities.EntityImportRequest
import ch.nokillswit.entities.EntityImportResponse
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.EntityWriteKind
import ch.nokillswit.entities.EntitySourceResponse
import ch.nokillswit.entities.EntitySourceReviewRequest
import ch.nokillswit.entities.EntitySourceSyncAction
import ch.nokillswit.entities.EntitySourceSyncApplyRequest
import ch.nokillswit.entities.EntitySourceSyncApplyResponse
import ch.nokillswit.entities.EntitySourceSyncApplyRow
import ch.nokillswit.entities.EntitySourceSyncChoice
import ch.nokillswit.entities.defaultChoice
import ch.nokillswit.entities.EntitySourceSyncCheckRequest
import ch.nokillswit.entities.EntitySourceSyncCheckResponse
import ch.nokillswit.entities.EntitySourceSyncResult
import ch.nokillswit.entities.EntitySourceSyncResultStatus
import ch.nokillswit.entities.EntitySourceSyncRow
import ch.nokillswit.entities.EntitySourceSyncStatus
import ch.nokillswit.entities.sourceSyncApply
import ch.nokillswit.entities.sourceSyncCheck
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWaitSettings
import ch.nokillswit.infra.fetch.SourceWrite
import ch.nokillswit.infra.fetch.sourceLocationKey
import ch.nokillswit.infra.importing.OntologyImportStatus
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.sql.DriverManager
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The smart source sync over HTTP and through the real service (2.65.0: `POST /api/v1/entity-sources/{key}/sync/check` and
 * `.../sync`, `entities/EntitySourceSync*.kt`): the 401/404/400 order, every check status against real stored entities, every apply
 * action and result status, ownership by location, the stale and race cases, delete order, create order, the audit fields, the
 * read ledger, the review record's pruning and the keep-local round trip. Every test mints a unique `esync-<uuid8>` marker that rides
 * its location and cleans up through [TestEntities.remove] / [TestBlueprints.remove].
 */
class EntitySourceSyncTest {

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    /** One test's world: a blueprint with a `tier` string and a `parent` relation to itself, and the location every entity links to. */
    private inner class Fx(val admin: HttpClient, val user: HttpClient) {
        val marker = unique("esync")
        val bp = unique("bp-esync")
        val loc = "https://example.test/$marker/entities.json"
        val other = "https://example.test/$marker/other.json"
        val key = sourceLocationKey(loc)
        val identifiers = mutableListOf<String>()

        fun id(prefix: String) = unique("ent-$prefix").also { identifiers += it }

        suspend fun cleanup() {
            TestEntities.remove(*identifiers.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    private suspend fun ApplicationTestBuilder.fixture(): Fx {
        usePostgresTestcontainer()
        val fx = Fx(seededClient("esync-admin", UserRole.ADMIN), seededClient("esync-user", UserRole.USER))
        val created = fx.admin.postJson(
            "/api/v1/blueprints",
            BlueprintRequest(
                identifier = fx.bp, title = "T",
                schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "string"))),
                relations = mapOf("parent" to RelationDefinition(title = "Parent", target = fx.bp, required = false, many = false)),
            ),
        )
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        return fx
    }

    private fun Fx.doc(
        identifier: String,
        tier: Any? = "gold",
        parent: String? = null,
        title: String = identifier,
        withBlueprint: Boolean = true,
    ): JsonObject = buildJsonObject {
        if (withBlueprint) put("blueprint", bp)
        put("identifier", identifier)
        put("title", title)
        put(
            "properties",
            buildJsonObject {
                when (tier) {
                    is String -> put("tier", tier)
                    is Int -> put("tier", tier)
                }
            },
        )
        put("relations", buildJsonObject { if (parent != null) put("parent", parent) })
    }

    private suspend fun HttpClient.entity(id: UInt): EntityResponse = get("/api/v1/entities/$id").body()

    /** An entity linked to [url] by an import: stored, stamped and with its own document as the baseline. */
    private suspend fun Fx.linked(identifier: String, tier: String = "gold", parent: String? = null, url: String = loc): EntityResponse {
        identifiers += identifier
        val response = user.postJson(
            "/api/v1/entities/import",
            EntityImportRequest(listOf(doc(identifier, tier, parent)), replaceExisting = true, sourceUrl = url),
        ).body<EntityImportResponse>()
        val row = response.results.single()
        assertEquals(OntologyImportStatus.CREATED, row.status, row.message)
        return user.entity(assertNotNull(row.id))
    }

    /** An entity with a reference but NO baseline (a plain create): the planner's UNTRACKED_*. */
    private suspend fun Fx.untracked(identifier: String, tier: String = "gold", url: String = loc): EntityResponse {
        identifiers += identifier
        val created = user.postJson(
            "/api/v1/entities",
            EntityRequest(bp, identifier, identifier, properties = buildJsonObject { put("tier", tier) }, sourceUrl = url),
        )
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        return created.body()
    }

    /** An entity with no source at all. */
    private suspend fun Fx.plain(identifier: String, tier: String = "gold", parent: String? = null): EntityResponse {
        identifiers += identifier
        val created = user.postJson(
            "/api/v1/entities",
            EntityRequest(
                bp, identifier, identifier, properties = buildJsonObject { put("tier", tier) },
                relations = buildJsonObject { if (parent != null) put("parent", parent) },
            ),
        )
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        return created.body()
    }

    /** A local edit through the ordinary PUT, keeping the reference (and so the baseline and the sync stamp). */
    private suspend fun Fx.edit(entity: EntityResponse, tier: String, parent: String? = null): EntityResponse {
        val response = user.putJson(
            "/api/v1/entities/${entity.id}",
            EntityRequest(
                bp, entity.identifier, entity.title, properties = buildJsonObject { put("tier", tier) },
                relations = buildJsonObject { if (parent != null) put("parent", parent) }, sourceUrl = entity.sourceUrl,
            ),
        )
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
        return user.entity(entity.id)
    }

    private suspend fun Fx.checkResponse(documents: List<JsonObject>, client: HttpClient = user, key: String = this.key): HttpResponse =
        client.postJson("/api/v1/entity-sources/$key/sync/check", EntitySourceSyncCheckRequest(documents))

    private suspend fun Fx.check(documents: List<JsonObject>): List<EntitySourceSyncRow> {
        val response = checkResponse(documents)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<EntitySourceSyncCheckResponse>().rows
    }

    private suspend fun Fx.applyResponse(
        rows: List<EntitySourceSyncApplyRow>,
        client: HttpClient = user,
        key: String = this.key,
    ): HttpResponse =
        client.postJson("/api/v1/entity-sources/$key/sync", EntitySourceSyncApplyRequest(rows))

    private suspend fun Fx.apply(vararg rows: EntitySourceSyncApplyRow): EntitySourceSyncApplyResponse {
        val response = applyResponse(rows.toList())
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private fun take(document: JsonObject, entity: EntityResponse) =
        EntitySourceSyncApplyRow(EntitySourceSyncAction.TAKE_REMOTE, document, entity.id, entity.updatedAt)

    private fun create(document: JsonObject) = EntitySourceSyncApplyRow(EntitySourceSyncAction.CREATE, document)

    private fun keep(document: JsonObject, entity: EntityResponse) =
        EntitySourceSyncApplyRow(EntitySourceSyncAction.KEEP_LOCAL, document, entity.id, entity.updatedAt)

    private fun unlink(entity: EntityResponse) =
        EntitySourceSyncApplyRow(EntitySourceSyncAction.UNLINK, id = entity.id, expectedUpdatedAt = entity.updatedAt)

    private fun delete(entity: EntityResponse) =
        EntitySourceSyncApplyRow(EntitySourceSyncAction.DELETE, id = entity.id, expectedUpdatedAt = entity.updatedAt)

    private fun jdbc() = DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password)

    private data class RawSource(val sourceUrl: String?, val lastSyncedAt: Long, val baseline: String?, val updatedAt: Long)

    private fun raw(id: UInt): RawSource = jdbc().use { connection ->
        val sql = "SELECT source_url, last_synced_at, synced_content, updated_at FROM entities WHERE id = ?"
        connection.prepareStatement(sql).use { statement ->
            statement.setLong(1, id.toLong())
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                RawSource(rows.getString(1), rows.getLong(2), rows.getString(3), rows.getLong(4))
            }
        }
    }

    private fun reviewRows(key: String): Int = jdbc().use { connection ->
        connection.prepareStatement("SELECT count(*) FROM entity_sources WHERE source_key = ?").use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }
    }

    private fun List<EntitySourceSyncRow>.at(index: Int) = first { it.index == index }

    private fun EntitySourceSyncApplyResponse.at(index: Int): EntitySourceSyncResult = rows.first { it.index == index }

    // ---- 401, 404, 400 -----------------------------------------------------------------------------------------------------

    @Test
    fun `401 first, then 404 for a malformed or unknown key, then 400 for the body - any authenticated user`() = testApplication {
        val fx = fixture()
        try {
            fx.linked(fx.id("a"))
            val anonymous = jsonClient()
            assertEquals(HttpStatusCode.Unauthorized, fx.checkResponse(emptyList(), anonymous).status)
            assertEquals(HttpStatusCode.Unauthorized, fx.applyResponse(listOf(create(fx.doc("x"))), anonymous).status)

            // A key that names no location is a 404 even with a body that would be a 400.
            val tooMany = List(2001) { fx.doc("x$it") }
            for (key in listOf("0".repeat(64), "nothex", fx.key.uppercase(), fx.key.take(63))) {
                assertEquals(HttpStatusCode.NotFound, fx.checkResponse(tooMany, key = key).status, key)
                assertEquals(HttpStatusCode.NotFound, fx.applyResponse(emptyList(), key = key).status, key)
            }

            assertEquals(HttpStatusCode.BadRequest, fx.checkResponse(tooMany).status)
            val empty = fx.checkResponse(emptyList(), fx.user)
            assertEquals(HttpStatusCode.OK, empty.status, "an empty file is a valid check (everything is missing)")
            val e = fx.untracked(fx.id("e"))
            val bad = listOf(
                emptyList(),
                List(201) { create(fx.doc("y$it")) },
                listOf(EntitySourceSyncApplyRow(EntitySourceSyncAction.TAKE_REMOTE, null, e.id, e.updatedAt)),
                listOf(EntitySourceSyncApplyRow(EntitySourceSyncAction.CREATE, fx.doc("z"), id = e.id)),
                listOf(EntitySourceSyncApplyRow(EntitySourceSyncAction.CREATE, fx.doc("z"), expectedUpdatedAt = 1)),
                listOf(EntitySourceSyncApplyRow(EntitySourceSyncAction.UNLINK, expectedUpdatedAt = e.updatedAt)),
                listOf(EntitySourceSyncApplyRow(EntitySourceSyncAction.DELETE, id = e.id)),
                listOf(EntitySourceSyncApplyRow(EntitySourceSyncAction.KEEP_LOCAL, fx.doc("k"), e.id, -1)),
            )
            bad.forEach { rows -> assertEquals(HttpStatusCode.BadRequest, fx.applyResponse(rows).status, rows.toString()) }
            for (body in listOf("{}", """{"rows":[{"action":"NOPE"}]}""", "[]", "not json")) {
                val response = fx.user.post("/api/v1/entity-sources/${fx.key}/sync") {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status, body)
            }
            val location = fx.user.get("/api/v1/entity-sources/${fx.key}").body<EntitySourceResponse>()
            assertEquals(2L, location.entityCount, "no 400 stored anything")
        } finally {
            fx.cleanup()
        }
    }

    // ---- the check ---------------------------------------------------------------------------------------------------------

    @Test
    fun `the check classifies every document and every linked entity against the stored side and answers no documents`() = testApplication {
        val fx = fixture()
        try {
            val inSync = fx.linked(fx.id("insync"))
            val remoteChanged = fx.linked(fx.id("remote"))
            val localChanged = fx.edit(fx.linked(fx.id("local")), "bronze")
            val conflict = fx.edit(fx.linked(fx.id("conflict")), "bronze")
            val converged = fx.edit(fx.linked(fx.id("conv")), "silver")
            val untrackedSame = fx.untracked(fx.id("usame"), "gold")
            val untrackedDifferent = fx.untracked(fx.id("udiff"), "gold")
            val missing = fx.linked(fx.id("missing"))
            val unlinked = fx.plain(fx.id("unlinked"))
            val elsewhere = fx.linked(fx.id("else"), url = fx.other)
            val bare = fx.linked(fx.id("bare"))
            val newId = fx.id("new")
            val dupId = fx.id("dup")
            val documents = listOf(
                fx.doc(inSync.identifier), // 0
                fx.doc(remoteChanged.identifier, "silver"), // 1
                fx.doc(localChanged.identifier), // 2: the file still says the baseline
                fx.doc(conflict.identifier, "silver"), // 3
                fx.doc(converged.identifier, "silver"), // 4
                fx.doc(untrackedSame.identifier, "gold"), // 5
                fx.doc(untrackedDifferent.identifier, "silver"), // 6
                fx.doc(unlinked.identifier), // 7
                fx.doc(elsewhere.identifier), // 8
                fx.doc(newId), // 9
                fx.doc(fx.id("invalid"), tier = 5), // 10
                fx.doc(dupId), // 11
                fx.doc(dupId), // 12
                fx.doc(fx.id("nowhere"), withBlueprint = false), // 13: no blueprint and no linked entity carries it
                fx.doc(bare.identifier, withBlueprint = false), // 14: exactly one linked entity does, so the blueprint is filled in
            )
            val rows = fx.check(documents)
            assertEquals(documents.size + 1, rows.size, "one row per document, then the one missing entity")

            fun expect(index: Int, status: EntitySourceSyncStatus, entity: EntityResponse? = null) {
                val row = rows.at(index)
                assertEquals(status, row.status, "document $index: ${row.message}")
                if (entity != null) {
                    assertEquals(entity.id, row.id, "document $index")
                    assertEquals(entity.updatedAt, row.updatedAt, "document $index carries the stamp an apply must send back")
                    assertEquals(entity.identifier, row.identifier)
                    assertNotNull(row.order, "a valid document has an apply order")
                }
            }
            expect(0, EntitySourceSyncStatus.IN_SYNC, inSync)
            expect(1, EntitySourceSyncStatus.REMOTE_CHANGED, remoteChanged)
            expect(2, EntitySourceSyncStatus.LOCAL_CHANGED, localChanged)
            expect(3, EntitySourceSyncStatus.CONFLICT, conflict)
            expect(4, EntitySourceSyncStatus.CONVERGED, converged)
            expect(5, EntitySourceSyncStatus.UNTRACKED_SAME, untrackedSame)
            expect(6, EntitySourceSyncStatus.UNTRACKED_DIFFERENT, untrackedDifferent)
            expect(7, EntitySourceSyncStatus.UNLINKED, unlinked)
            expect(8, EntitySourceSyncStatus.LINKED_ELSEWHERE, elsewhere)
            expect(14, EntitySourceSyncStatus.IN_SYNC, bare)
            assertEquals(fx.other, rows.at(8).linkedSourceUrl)
            assertEquals(false, rows.at(3).sameContent)
            assertEquals(true, rows.at(4).sameContent)

            val new = rows.at(9)
            assertEquals(EntitySourceSyncStatus.NEW, new.status)
            assertNull(new.id)
            assertNotNull(new.order)
            val invalid = rows.at(10)
            assertEquals(EntitySourceSyncStatus.INVALID, invalid.status)
            assertTrue(assertNotNull(invalid.findings).isNotEmpty())
            assertNull(invalid.order)
            assertEquals(List(2) { EntitySourceSyncStatus.DUPLICATE }, listOf(11, 12).map { rows.at(it).status })
            assertEquals(EntitySourceSyncStatus.AMBIGUOUS, rows.at(13).status)

            val gone = rows.single { it.index == null }
            assertEquals(EntitySourceSyncStatus.MISSING, gone.status)
            assertEquals(missing.id, gone.id)
            assertEquals(missing.updatedAt, gone.updatedAt)

            // Nothing is stored and the answer never carries a document or a title.
            val text = fx.checkResponse(documents).bodyAsText()
            assertFalse("\"properties\"" in text || "\"title\"" in text || "\"relations\"" in text, text)
            assertEquals(inSync.updatedAt, fx.user.entity(inSync.id).updatedAt)
        } finally {
            fx.cleanup()
        }
    }

    @Test
    fun `a file with a line break in one title still answers for every document`() = testApplication {
        val fx = fixture()
        try {
            val linked = fx.linked(unique("ent-titled"))
            val documents = listOf(fx.doc(linked.identifier, title = "two\nlines"), fx.doc(unique("ent-new")))
            val rows = fx.check(documents)
            assertEquals(listOf(EntitySourceSyncStatus.INVALID, EntitySourceSyncStatus.NEW), listOf(0, 1).map { rows.at(it).status })
            assertEquals(2, rows.size, "the linked entity is in the file, so it is not reported as missing: $rows")
            val applied = fx.apply(take(documents[0], linked), create(documents[1]))
            assertEquals(
                listOf(EntitySourceSyncResultStatus.INVALID, EntitySourceSyncResultStatus.CREATED),
                listOf(0, 1).map { applied.at(it).status },
            )
        } finally {
            fx.cleanup()
        }
    }

    // ---- the apply: every action, every status -----------------------------------------------------------------------------

    @Test
    fun `every action writes what it says and every result status is reported`() = testApplication {
        val fx = fixture()
        try {
            val takeE = fx.linked(fx.id("take"))
            val keepE = fx.edit(fx.linked(fx.id("keep")), "bronze")
            val unlinkE = fx.linked(fx.id("unl"))
            val deleteE = fx.linked(fx.id("del"))
            val inSyncE = fx.linked(fx.id("insync"))
            val localE = fx.edit(fx.linked(fx.id("local")), "bronze")
            val invalidE = fx.linked(fx.id("inv"))
            val staleE = fx.linked(fx.id("stale"))
            val refTarget = fx.linked(fx.id("reft"))
            val referrer = fx.plain(fx.id("refr"), parent = refTarget.identifier)
            val newId = fx.id("new")
            val dupId = fx.id("dup")
            val takeBefore = raw(takeE.id)
            val keepBefore = raw(keepE.id)
            val versionsBefore = listOf(takeE, keepE, unlinkE, inSyncE, localE).associate { it.id to TestEntityVersions.numbers(it.id) }
            val noopEvents = listOf(inSyncE, localE).associate { it.id to TestEntityEvents.count(it.id) }
            fx.edit(staleE, "bronze") // after the stamp the row below carries

            // 2.72.0: age every row (twenty years, no reviewer) so the review each action does or does not make is visible afterwards.
            val agedAt = TestEntities.twentyYearsAgo()
            listOf(takeE, keepE, unlinkE, inSyncE, localE).forEach { TestEntities.backdateReview(it.id, agedAt, by = null) }

            val takeDoc = fx.doc(takeE.identifier, "silver")
            val keepDoc = fx.doc(keepE.identifier, "silver")
            val response = fx.apply(
                take(takeDoc, takeE), // 0
                create(fx.doc(newId, "silver")), // 1
                keep(keepDoc, keepE), // 2
                unlink(unlinkE), // 3
                delete(deleteE), // 4
                take(fx.doc(inSyncE.identifier), inSyncE), // 5: already in sync
                keep(fx.doc(localE.identifier), localE), // 6: the baseline already is the file's document
                take(fx.doc(invalidE.identifier, tier = 5), invalidE), // 7
                take(fx.doc(staleE.identifier, "silver"), staleE), // 8: the stamp the row carries is old
                delete(refTarget), // 9
                unlink(unlinkE), // 10: the same entity again
                create(fx.doc(dupId, "silver")), // 11: the same identity twice
                create(fx.doc(dupId, "gold")), // 12
            )
            assertEquals(UUID.fromString(response.syncId).toString(), response.syncId)
            assertEquals((0..12).toList(), response.rows.map { it.index })
            val expected = listOf(
                EntitySourceSyncResultStatus.UPDATED, EntitySourceSyncResultStatus.CREATED, EntitySourceSyncResultStatus.KEPT,
                EntitySourceSyncResultStatus.UNLINKED, EntitySourceSyncResultStatus.DELETED, EntitySourceSyncResultStatus.UNCHANGED,
                EntitySourceSyncResultStatus.UNCHANGED, EntitySourceSyncResultStatus.INVALID, EntitySourceSyncResultStatus.STALE,
                EntitySourceSyncResultStatus.REFERENCED, EntitySourceSyncResultStatus.CONFLICT,
                EntitySourceSyncResultStatus.CONFLICT, EntitySourceSyncResultStatus.CONFLICT,
            )
            assertEquals(expected, response.rows.map { it.status }, response.rows.toString())

            // TAKE_REMOTE: the file's document, the baseline and the stamp; an ordinary import-origin UPDATED event.
            val took = fx.user.entity(takeE.id)
            assertEquals("silver", (took.properties["tier"] as JsonPrimitive).content)
            assertEquals(fx.loc, took.sourceUrl)
            assertTrue(assertNotNull(raw(takeE.id).baseline).contains("silver"))
            assertTrue(raw(takeE.id).lastSyncedAt >= takeBefore.lastSyncedAt)
            val takeEvent = TestEntityEvents.of(takeE.id).last()
            assertEquals(EntityEventType.UPDATED, takeEvent.type)
            assertEquals("import", takeEvent.params["origin"])

            // CREATE: stored, linked here and synced.
            val created = fx.user.entity(assertNotNull(response.at(1).id))
            assertEquals(fx.loc, created.sourceUrl)
            assertTrue(created.lastSyncedAt > 0)

            // KEEP_LOCAL: the document and the stamp stay, the declined remote document becomes the baseline, one SYNCED event.
            val kept = fx.user.entity(keepE.id)
            assertEquals("bronze", (kept.properties["tier"] as JsonPrimitive).content)
            assertEquals(fx.loc, kept.sourceUrl)
            val keepAfter = raw(keepE.id)
            assertTrue(assertNotNull(keepAfter.baseline).contains("silver") && keepAfter.baseline != keepBefore.baseline)
            assertEquals(keepBefore.lastSyncedAt, keepAfter.lastSyncedAt, "declining the file is not syncing it")
            val keepEvent = TestEntityEvents.of(keepE.id).last()
            assertEquals(EntityEventType.SYNCED, keepEvent.type)
            assertEquals("sync-kept-local", keepEvent.params["origin"])

            // UNLINK: the reference, the stamp and the baseline go; the document stays.
            val unlinked = raw(unlinkE.id)
            assertNull(unlinked.sourceUrl)
            assertNull(unlinked.baseline)
            assertEquals(0L, unlinked.lastSyncedAt)
            assertEquals("gold", (fx.user.entity(unlinkE.id).properties["tier"] as JsonPrimitive).content)
            assertEquals(EntityEventType.UPDATED, TestEntityEvents.of(unlinkE.id).last().type)

            // DELETE: gone.
            assertEquals(HttpStatusCode.NotFound, fx.user.get("/api/v1/entities/${deleteE.id}").status)

            // UNCHANGED writes and records nothing.
            noopEvents.forEach { (id, count) -> assertEquals(count, TestEntityEvents.count(id), "no event for an unchanged row") }

            // INVALID carries the blueprint's verdict and stores nothing; STALE keeps the foreign edit; REFERENCED names the referrer.
            assertTrue(assertNotNull(response.at(7).findings).isNotEmpty())
            assertEquals("gold", (fx.user.entity(invalidE.id).properties["tier"] as JsonPrimitive).content)
            assertEquals("bronze", (fx.user.entity(staleE.id).properties["tier"] as JsonPrimitive).content)
            assertEquals(listOf("${fx.bp}/${referrer.identifier}"), response.at(9).referrers)
            assertEquals(HttpStatusCode.OK, fx.user.get("/api/v1/entities/${refTarget.id}").status)
            val stale = assertNotNull(response.at(8).message)
            assertFalse("convert again" in stale, stale)

            // Versions (2.70.0): a take and a create from a whole location are IMPORT-origin versions (the same kind as the bulk import);
            // declining the file, unlinking (a sourceUrl-only change) and an unchanged row store none.
            val takeVersions = TestEntityVersions.of(takeE.id)
            assertEquals(versionsBefore.getValue(takeE.id) + (versionsBefore.getValue(takeE.id).last() + 1),
                takeVersions.map { it.version })
            assertEquals("IMPORT", takeVersions.last().origin)
            assertEquals(1, takeVersions.last().changedFields)
            assertEquals(listOf(1), TestEntityVersions.numbers(created.id))
            assertEquals("IMPORT", TestEntityVersions.of(created.id).single().origin)
            listOf(keepE, unlinkE, inSyncE, localE).forEach {
                assertEquals(versionsBefore.getValue(it.id), TestEntityVersions.numbers(it.id), "no version for ${it.identifier}")
            }
            TestEntityVersions.assertInvariants(takeE.id, keepE.id, unlinkE.id, created.id, kept = 50)

            // The review timer (2.72.0): taking a changed remote copy, declining it ("keep the Toadie version") and creating a row
            // are reviews by the acting user; an unlink and a row that was already in sync are not.
            val acting = takeEvent.userId
            for (reviewed in listOf(takeE.id, keepE.id)) {
                val review = TestEntities.reviewOf(reviewed)
                assertTrue(review.lastReviewedAt > agedAt, "$reviewed is reviewed now")
                assertEquals(acting, review.lastReviewedBy)
            }
            assertEquals(acting, TestEntities.reviewOf(created.id).lastReviewedBy, "a created row is reviewed by its creator")
            for (untouched in listOf(unlinkE.id, inSyncE.id, localE.id)) {
                val review = TestEntities.reviewOf(untouched)
                assertEquals(agedAt, review.lastReviewedAt, "$untouched: not a review")
                assertNull(review.lastReviewedBy)
            }
        } finally {
            fx.cleanup()
        }
    }

    @Test
    fun `a row that fails storage reports ERROR and its neighbours are still written`() = testApplication {
        val fx = fixture()
        val actor = TestUsers.seed(uniqueEmail("esync-actor"), "pw", name = "actor", role = UserRole.USER)
        try {
            val entities = listOf("a", "b", "c").map { fx.edit(fx.linked(fx.id(it)), "bronze") }
            val request = EntitySourceSyncApplyRequest(entities.map { keep(fx.doc(it.identifier, "silver"), it) })
            val outcome = withFailingEventInsert("NEW.entity_id = ${entities[1].id.toLong()}") {
                TestEntities.service.sourceSyncApply(fx.loc, request, actor, "sync-error") { }
            }
            assertEquals(
                listOf(EntitySourceSyncResultStatus.KEPT, EntitySourceSyncResultStatus.ERROR, EntitySourceSyncResultStatus.KEPT),
                outcome.response.rows.map { it.status },
            )
            assertTrue(assertNotNull(raw(entities[0].id).baseline).contains("silver"))
            assertEquals(entities[1].updatedAt, raw(entities[1].id).updatedAt, "the failed row rolled back with its event")
            assertFalse(assertNotNull(raw(entities[1].id).baseline).contains("silver"))
            assertTrue(assertNotNull(raw(entities[2].id).baseline).contains("silver"))
        } finally {
            fx.cleanup()
        }
    }

    private suspend fun <T> withFailingEventInsert(predicate: String, block: suspend () -> T): T {
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val function = "fail_sync_event_$suffix"
        val trigger = "fail_sync_event_trigger_$suffix"
        withContext(NonCancellable + Dispatchers.IO) {
            jdbc().use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        """
                        CREATE FUNCTION $function() RETURNS trigger LANGUAGE plpgsql AS ${'$'}body${'$'}
                        BEGIN
                            IF $predicate THEN RAISE EXCEPTION 'forced entity history insert failure'; END IF;
                            RETURN NEW;
                        END
                        ${'$'}body${'$'}
                        """.trimIndent(),
                    )
                    statement.execute("CREATE TRIGGER $trigger BEFORE INSERT ON entity_events FOR EACH ROW EXECUTE FUNCTION $function()")
                }
            }
        }
        try {
            return block()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                jdbc().use { connection ->
                    connection.createStatement().use { statement ->
                        statement.execute("DROP TRIGGER IF EXISTS $trigger ON entity_events")
                        statement.execute("DROP FUNCTION IF EXISTS $function()")
                    }
                }
            }
        }
    }

    // ---- the round trip ----------------------------------------------------------------------------------------------------

    @Test
    fun `keeping the Toadie version is asked once and a later remote change is asked again`() = testApplication {
        val fx = fixture()
        try {
            val entity = fx.edit(fx.linked(fx.id("rt")), "bronze")
            val first = fx.check(listOf(fx.doc(entity.identifier, "silver"))).single()
            assertEquals(EntitySourceSyncStatus.CONFLICT, first.status)

            val kept = fx.apply(keep(fx.doc(entity.identifier, "silver"), entity))
            assertEquals(EntitySourceSyncResultStatus.KEPT, kept.rows.single().status)

            // The same file asks nothing: only Toadie changed, and the default is to leave it.
            val after = fx.user.entity(entity.id)
            val again = fx.check(listOf(fx.doc(entity.identifier, "silver"))).single()
            assertEquals(EntitySourceSyncStatus.LOCAL_CHANGED, again.status)
            assertEquals(after.updatedAt, again.updatedAt)
            assertEquals(EntitySourceSyncChoice.SKIP, again.status.defaultChoice())

            // The remote moves on: the same entity is a conflict again.
            val later = fx.check(listOf(fx.doc(entity.identifier, "platinum"))).single()
            assertEquals(EntitySourceSyncStatus.CONFLICT, later.status)
        } finally {
            fx.cleanup()
        }
    }

    // ---- ownership by location, stale and race cases -----------------------------------------------------------------------

    @Test
    fun `keeping the Toadie version is recorded even when the declined document refers to something nobody added`() = testApplication {
        val fx = fixture()
        try {
            val entity = fx.linked(fx.id("declined"))
            val edited = fx.edit(entity, "bronze")
            val remote = fx.doc(entity.identifier, "silver", parent = fx.id("not-added"))
            val stored = fx.user.entity(entity.id)
            assertEquals(EntitySourceSyncResultStatus.INVALID, fx.apply(take(remote, edited)).rows.single().status, "a take stays strict")
            assertEquals(EntitySourceSyncResultStatus.KEPT, fx.apply(keep(remote, edited)).rows.single().status)
            val kept = fx.user.entity(entity.id)
            assertEquals(stored.properties, kept.properties)
            assertEquals(EntitySourceSyncResultStatus.UNCHANGED, fx.apply(keep(remote, kept)).rows.single().status, "recorded once")
            // A document of another entity is still refused.
            assertEquals(
                EntitySourceSyncResultStatus.INVALID,
                fx.apply(keep(fx.doc(fx.id("other"), "silver", parent = fx.id("not-added")), kept)).rows.single().status,
            )
        } finally {
            fx.cleanup()
        }
    }

    @Test
    fun `unlink, delete and keep touch only an entity linked to this location, and a take re-links by design`() = testApplication {
        val fx = fixture()
        try {
            fx.linked(fx.id("here"))
            val elsewhere = fx.linked(fx.id("else"), url = fx.other)
            val none = fx.plain(fx.id("none"))
            val otherKey = sourceLocationKey(fx.other)
            assertEquals(HttpStatusCode.OK, fx.user.put("/api/v1/entity-sources/$otherKey/review") {
                contentType(ContentType.Application.Json)
                setBody(EntitySourceReviewRequest())
            }.status)
            assertEquals(1, reviewRows(otherKey))
            val events = listOf(elsewhere, none).associate { it.id to TestEntityEvents.count(it.id) }

            // One request per row: two rows naming one entity would be a CONFLICT of their own.
            val refused = listOf(
                unlink(elsewhere), delete(elsewhere), keep(fx.doc(elsewhere.identifier, "silver"), elsewhere),
                unlink(none), delete(none), keep(fx.doc(none.identifier, "silver"), none),
            ).map { fx.apply(it).rows.single() }
            assertEquals(List(6) { EntitySourceSyncResultStatus.STALE }, refused.map { it.status }, refused.toString())
            assertEquals(fx.other, raw(elsewhere.id).sourceUrl)
            assertNull(raw(none.id).sourceUrl)
            events.forEach { (id, count) -> assertEquals(count, TestEntityEvents.count(id), "a refused row writes no event") }
            assertEquals(HttpStatusCode.OK, fx.user.get("/api/v1/entities/${elsewhere.id}").status)

            val taken = fx.apply(take(fx.doc(elsewhere.identifier, "silver"), elsewhere), take(fx.doc(none.identifier, "silver"), none))
            assertEquals(List(2) { EntitySourceSyncResultStatus.UPDATED }, taken.rows.map { it.status }, taken.rows.toString())
            assertEquals(fx.loc, raw(elsewhere.id).sourceUrl)
            assertEquals(fx.loc, raw(none.id).sourceUrl)
            assertEquals(0, reviewRows(otherKey), "the address the last entity moved away from keeps no review")
        } finally {
            fx.cleanup()
        }
    }

    @Test
    fun `a moved stamp, an identity that appeared and a vanished entity are STALE and nothing is overwritten`() = testApplication {
        val fx = fixture()
        val actor = TestUsers.seed(uniqueEmail("esync-actor"), "pw", name = "actor", role = UserRole.USER)
        try {
            val moved = fx.linked(fx.id("moved"))
            val gone = fx.linked(fx.id("gone"))
            val newId = fx.id("appears")
            assertEquals(EntitySourceSyncStatus.NEW, fx.check(listOf(fx.doc(newId))).at(0).status)

            val edited = fx.edit(moved, "bronze")
            val appeared = fx.plain(newId)
            assertEquals(HttpStatusCode.NoContent, fx.user.delete("/api/v1/entities/${gone.id}").status)
            val eventsBefore = TestEntityEvents.count(moved.id)

            // One request per vanished-entity row: two rows naming one entity would be a CONFLICT of their own.
            val rows = listOf(
                take(fx.doc(moved.identifier, "silver"), moved), // the stamp the check returned is old
                create(fx.doc(newId, "silver", title = "Created by the sync")),
                take(fx.doc(gone.identifier, "silver"), gone),
                keep(fx.doc(gone.identifier, "silver"), gone),
                unlink(gone),
                delete(gone),
                // The entity exists and is linked here, only its stamp moved.
                keep(fx.doc(moved.identifier, "silver"), moved),
                unlink(moved),
                delete(moved),
            ).map { fx.apply(it).rows.single() }
            assertEquals(List(9) { EntitySourceSyncResultStatus.STALE }, rows.map { it.status }, rows.toString())
            assertEquals(fx.loc, raw(moved.id).sourceUrl, "an entity edited after the check stays, and stays linked")
            rows.forEach { assertFalse("convert again" in it.message.orEmpty(), it.message) }
            assertEquals("bronze", (fx.user.entity(moved.id).properties["tier"] as JsonPrimitive).content)
            assertEquals(edited.updatedAt, raw(moved.id).updatedAt)
            assertEquals(eventsBefore, TestEntityEvents.count(moved.id))
            assertEquals(appeared.title, fx.user.entity(appeared.id).title, "the identity that appeared is never overwritten")
            assertNull(raw(appeared.id).sourceUrl)

            // The write-time guards themselves (the plan can be right and the row still move before the lock).
            val current = fx.linked(fx.id("guard"))
            assertFailsWith<RuntimeException> {
                TestEntities.service.delete(current.id, actor, current.updatedAt, expectedSourceUrl = fx.other)
            }
            assertFailsWith<RuntimeException> {
                TestEntities.service.update(
                    current.id, EntityRequest(fx.bp, current.identifier, current.title, properties = current.properties),
                    actor, SourceWrite.FromRequest, current.updatedAt,
                    EntityWriteKind.UNLINK, expectedSourceUrl = fx.other,
                )
            }
            assertEquals(fx.loc, raw(current.id).sourceUrl)
            assertEquals(HttpStatusCode.OK, fx.user.get("/api/v1/entities/${current.id}").status)
        } finally {
            fx.cleanup()
        }
    }

    // ---- order -------------------------------------------------------------------------------------------------------------

    @Test
    fun `deletes run last and are retried while progress is made, and what stays referenced names its referrers`() = testApplication {
        val fx = fixture()
        try {
            // A refers to B, both in the set: deleting B first fails, A goes, then B goes on the retry.
            val b = fx.linked(fx.id("b"))
            val a = fx.linked(fx.id("a"), parent = b.identifier)
            // C and D refer to each other: neither can go.
            val c = fx.linked(fx.id("c"))
            val d = fx.linked(fx.id("d"), parent = c.identifier)
            val c2 = fx.edit(c, "gold", parent = d.identifier)
            // X is referred to by Y, which is not in the set.
            val x = fx.linked(fx.id("x"))
            val y = fx.plain(fx.id("y"), parent = x.identifier)

            val response = fx.apply(delete(b), delete(a), delete(c2), delete(d), delete(x))
            assertEquals(
                listOf(
                    EntitySourceSyncResultStatus.DELETED, EntitySourceSyncResultStatus.DELETED, EntitySourceSyncResultStatus.REFERENCED,
                    EntitySourceSyncResultStatus.REFERENCED, EntitySourceSyncResultStatus.REFERENCED,
                ),
                response.rows.map { it.status },
                response.rows.toString(),
            )
            assertEquals(HttpStatusCode.NotFound, fx.user.get("/api/v1/entities/${a.id}").status)
            assertEquals(HttpStatusCode.NotFound, fx.user.get("/api/v1/entities/${b.id}").status)
            assertEquals(listOf("${fx.bp}/${d.identifier}"), response.at(2).referrers)
            assertEquals(listOf("${fx.bp}/${c.identifier}"), response.at(3).referrers)
            assertEquals(listOf("${fx.bp}/${y.identifier}"), response.at(4).referrers)
        } finally {
            fx.cleanup()
        }
    }

    @Test
    fun `new entities are created in dependency order whatever the row order`() = testApplication {
        val fx = fixture()
        try {
            fx.linked(fx.id("anchor"))
            val parent = fx.id("parent")
            val child = fx.id("child")
            val documents = listOf(fx.doc(child, parent = parent), fx.doc(parent))
            val checked = fx.check(documents)
            assertTrue(checked.at(1).order!! < checked.at(0).order!!, "the check orders the parent first")

            val response = fx.apply(create(documents[0]), create(documents[1]))
            assertEquals(List(2) { EntitySourceSyncResultStatus.CREATED }, response.rows.map { it.status }, response.rows.toString())
            val stored = fx.user.entity(assertNotNull(response.at(0).id))
            assertEquals(parent, (stored.relations["parent"] as JsonPrimitive).content)
            assertEquals(fx.loc, stored.sourceUrl)
        } finally {
            fx.cleanup()
        }
    }

    // ---- the review record -------------------------------------------------------------------------------------------------

    @Test
    fun `the review record goes when the last entity is unlinked or deleted, and a re-link starts clean`() = testApplication {
        val fx = fixture()
        try {
            val one = fx.linked(fx.id("one"))
            val two = fx.linked(fx.id("two"))
            suspend fun review() = fx.user.put("/api/v1/entity-sources/${fx.key}/review") {
                contentType(ContentType.Application.Json)
                setBody(EntitySourceReviewRequest())
            }
            assertEquals(HttpStatusCode.OK, review().status)
            assertEquals(1, reviewRows(fx.key))

            fx.apply(unlink(one))
            assertEquals(1, reviewRows(fx.key), "an entity is still linked")
            fx.apply(unlink(two))
            assertEquals(0, reviewRows(fx.key))
            assertEquals(HttpStatusCode.NotFound, fx.user.get("/api/v1/entity-sources/${fx.key}").status)

            val again = fx.linked(fx.id("again"))
            assertNull(fx.user.get("/api/v1/entity-sources/${fx.key}").body<EntitySourceResponse>().reviewedAt, "no orphan review survives")
            assertEquals(HttpStatusCode.OK, review().status)
            assertEquals(1, reviewRows(fx.key))
            val current = fx.user.entity(again.id)
            fx.apply(delete(current))
            assertEquals(0, reviewRows(fx.key))
        } finally {
            fx.cleanup()
        }
    }

    // ---- audit -------------------------------------------------------------------------------------------------------------

    @Test
    fun `every committed row audits its event with sourceSync and the run's syncId, never the address or a document`() = testApplication {
        val fx = fixture()
        try {
            val takeE = fx.linked(fx.id("take"))
            val keepE = fx.edit(fx.linked(fx.id("keep")), "bronze")
            val unlinkE = fx.linked(fx.id("unl"))
            val deleteE = fx.linked(fx.id("del"))
            val noop = fx.linked(fx.id("noop"))
            val created = fx.id("new")
            withAuditCapture { capture ->
                fx.check(listOf(fx.doc(takeE.identifier, "silver")))
                assertTrue(capture.events.none { it.hasKeyValue("sourceSync", true) }, "the check audits nothing")

                val response = fx.apply(
                    take(fx.doc(takeE.identifier, "silver", title = "Secret title"), takeE),
                    create(fx.doc(created, "silver", title = "Secret title")),
                    keep(fx.doc(keepE.identifier, "silver"), keepE),
                    unlink(unlinkE),
                    delete(deleteE),
                    take(fx.doc(noop.identifier), noop),
                )
                val lines = capture.events.filter { it.hasKeyValue("syncId", response.syncId) }
                assertEquals(
                    listOf("entity.created", "entity.deleted", "entity.updated", "entity.updated", "entity.updated"),
                    lines.map { it.message }.sorted(),
                    "one line per committed row; the UNCHANGED row audits nothing",
                )
                lines.forEach { line ->
                    assertTrue(line.hasKeyValue("sourceSync", true))
                    assertTrue(line.keyValuePairs.any { it.key == "byUserId" })
                    assertTrue(line.keyValuePairs.any { it.key == "entityId" })
                    assertTrue(line.hasKeyValue("blueprint", fx.bp))
                    val leaked = line.keyValuePairs.any { pair ->
                        val value = pair.value.toString()
                        "example.test" in value || "Secret" in value || "silver" in value
                    } || "example.test" in line.formattedMessage
                    assertFalse(leaked, "neither the address nor a document reaches the audit line")
                }
                val updated = lines.filter { it.message == "entity.updated" }
                val sameKind = setOf(keepE.id.toLong(), unlinkE.id.toLong())
                assertEquals(2, updated.count { line -> sameKind.any { line.hasKeyValue("entityId", it) } })
                assertEquals(1, updated.count { it.hasKeyValue("import", true) }, "only the take is an import-shaped update")
                assertTrue(lines.single { it.message == "entity.created" }.hasKeyValue("import", true))
            }
        } finally {
            fx.cleanup()
        }
    }

    // ---- failure outcomes: what no HTTP request can provoke, provoked through the service's own callback and the database --------

    /** Runs [statements] over a plain JDBC connection: the "somebody else wrote meanwhile" of a race, committed at once. */
    private fun meanwhile(vararg statements: String) {
        jdbc().use { connection -> connection.createStatement().use { statement -> statements.forEach { statement.executeUpdate(it) } } }
    }

    private fun ids(vararg entities: EntityResponse) = entities.joinToString(",") { it.id.toString() }

    private suspend fun actor() = TestUsers.seed(uniqueEmail("esync-actor"), "pw", name = "actor", role = UserRole.USER)

    @Test
    fun `an import that fails as a whole reports a committed row by its blueprint and identifier, never by the identifier alone`() =
        testApplication {
            val fx = fixture()
            val second = unique("bp-esync2")
            val actor = actor()
            try {
                val created = fx.admin.postJson(
                    "/api/v1/blueprints",
                    BlueprintRequest(
                        identifier = second, title = "T2",
                        schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "string"))),
                    ),
                )
                assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
                // One identifier, two blueprints: identifiers are unique per blueprint only.
                val shared = fx.id("same")
                val inFirst = fx.doc(" $shared ") // the import trims an identifier, and so must the match
                val inSecond = buildJsonObject {
                    put("blueprint", second)
                    put("identifier", " $shared ")
                    put("title", shared)
                    put("properties", buildJsonObject { put("tier", "gold") })
                    put("relations", buildJsonObject { })
                }
                // The callback of a committed row throws (an audit sink that fails): the import call dies after ONE row committed.
                var calls = 0
                val outcome = TestEntities.service.sourceSyncApply(
                    fx.loc, EntitySourceSyncApplyRequest(listOf(create(inFirst), create(inSecond))), actor, "sync-whole",
                ) {
                    calls++
                    error("the commit callback failed")
                }
                assertEquals(1, calls, "the import stopped at the first failure")
                val rows = outcome.response.rows
                val written = rows.single { it.status == EntitySourceSyncResultStatus.CREATED }
                val skipped = rows.single { it.status == EntitySourceSyncResultStatus.ERROR }
                assertEquals("Storage failed", skipped.message)
                assertNull(skipped.id)
                assertNotEquals(written.blueprint, skipped.blueprint)
                assertEquals(setOf(fx.bp, second), rows.map { it.blueprint }.toSet())
                // What is stored agrees with the report: exactly one entity, in the blueprint the report names.
                val stored = TestEntities.rawRows().filter { !it.markedAsDeleted && it.identifier == shared }
                assertEquals(listOf(assertNotNull(written.id)), stored.map { it.id })
                assertEquals(written.blueprint, fx.user.entity(stored.single().id).blueprint)
            } finally {
                fx.cleanup()
                TestBlueprints.remove(second)
            }
        }

    @Test
    fun `an import that fails as a whole still reports the update it committed as UPDATED and the row it never wrote as ERROR`() =
        testApplication {
            val fx = fixture()
            val actor = actor()
            try {
                val first = fx.linked(fx.id("first"))
                val second = fx.linked(fx.id("second"))
                val outcome = TestEntities.service.sourceSyncApply(
                    fx.loc,
                    EntitySourceSyncApplyRequest(
                        listOf(take(fx.doc(first.identifier, "silver"), first), take(fx.doc(second.identifier, "silver"), second)),
                    ),
                    actor, "sync-whole-update",
                ) { error("the commit callback failed") }
                val rows = outcome.response.rows
                assertEquals(
                    listOf(EntitySourceSyncResultStatus.UPDATED, EntitySourceSyncResultStatus.ERROR),
                    rows.map { it.status },
                    rows.toString(),
                )
                assertEquals(first.id, rows[0].id)
                assertNull(rows[1].id)
                assertEquals("silver", (fx.user.entity(first.id).properties["tier"] as JsonPrimitive).content)
                assertEquals("gold", (fx.user.entity(second.id).properties["tier"] as JsonPrimitive).content)
            } finally {
                fx.cleanup()
            }
        }

    @Test
    fun `rows the import itself refuses or fails report STALE, INVALID or ERROR without their advice, and the others still write`() =
        testApplication {
            val fx = fixture()
            val actor = actor()
            try {
                val hook = fx.linked(fx.id("hook"))
                val moved = fx.linked(fx.id("moved"))
                val target = fx.plain(fx.id("target"))
                val orphan = fx.linked(fx.id("orphan"))
                val broken = fx.linked(fx.id("broken"))
                val fine = fx.linked(fx.id("fine"))
                val request = EntitySourceSyncApplyRequest(
                    listOf(
                        take(fx.doc(hook.identifier, "silver"), hook),
                        take(fx.doc(moved.identifier, "silver"), moved),
                        take(fx.doc(orphan.identifier, "silver", parent = target.identifier), orphan),
                        take(fx.doc(broken.identifier, "silver"), broken),
                        take(fx.doc(fine.identifier, "silver"), fine),
                    ),
                )
                var fired = false
                val outcome = withFailingEventInsert("NEW.entity_id = ${broken.id.toLong()}") {
                    TestEntities.service.sourceSyncApply(fx.loc, request, actor, "sync-import-rows") {
                        if (fired) return@sourceSyncApply
                        fired = true
                        // After the first row committed and before the others are written: one moved, one referring to a deleted entity.
                        meanwhile(
                            "UPDATE entities SET updated_at = updated_at + 1 WHERE id IN (${ids(moved)})",
                            "UPDATE entities SET marked_as_deleted = true WHERE id IN (${ids(target)})",
                        )
                    }
                }
                val rows = outcome.response.rows
                assertEquals(
                    listOf(
                        EntitySourceSyncResultStatus.UPDATED, EntitySourceSyncResultStatus.STALE, EntitySourceSyncResultStatus.INVALID,
                        EntitySourceSyncResultStatus.ERROR, EntitySourceSyncResultStatus.UPDATED,
                    ),
                    rows.map { it.status },
                    rows.toString(),
                )
                assertFalse(rows[1].message.isNullOrBlank(), "the reason stays, only the advice goes")
                assertFalse("convert again" in rows[1].message.orEmpty(), rows[1].message)
                assertTrue(assertNotNull(rows[2].findings).isNotEmpty(), "the write-time verdict carries its findings")
                assertEquals("Storage failed", rows[3].message)
                assertEquals(rows.map { it.index }, listOf(0, 1, 2, 3, 4))
                listOf(moved, orphan, broken).forEach {
                    assertEquals("gold", (fx.user.entity(it.id).properties["tier"] as JsonPrimitive).content, "${it.identifier} kept")
                }
                listOf(hook, fine).forEach {
                    assertEquals("silver", (fx.user.entity(it.id).properties["tier"] as JsonPrimitive).content, "${it.identifier} taken")
                }
            } finally {
                fx.cleanup()
            }
        }

    @Test
    fun `a keep, unlink or delete whose entity moved after the plan answers for its own row only`() = testApplication {
        val fx = fixture()
        val actor = actor()
        try {
            val keepGone = fx.edit(fx.linked(fx.id("kgone")), "bronze")
            val keepMoved = fx.edit(fx.linked(fx.id("kmoved")), "bronze")
            val keepRelinked = fx.edit(fx.linked(fx.id("krelinked")), "bronze")
            val keepOk = fx.edit(fx.linked(fx.id("kok")), "bronze")
            val unlinkGone = fx.linked(fx.id("ugone"))
            val unlinkMoved = fx.linked(fx.id("umoved"))
            val unlinkRelinked = fx.linked(fx.id("urelinked"))
            val unlinkBroken = fx.linked(fx.id("ubroken"))
            val unlinkOk = fx.linked(fx.id("uok"))
            val deleteGone = fx.linked(fx.id("dgone"))
            val deleteBroken = fx.linked(fx.id("dbroken"))
            val deleteOk = fx.linked(fx.id("dok"))
            // Stored content the write itself refuses (an empty title can only get in below the API); the stamp is untouched.
            meanwhile("UPDATE entities SET title = '' WHERE id = ${unlinkBroken.id}")
            val newId = fx.id("new")
            val silver = { entity: EntityResponse -> keep(fx.doc(entity.identifier, "silver"), entity) }
            val request = EntitySourceSyncApplyRequest(
                listOf(
                    create(fx.doc(newId)), // 0: the first commit, after which the world moves
                    silver(keepGone), silver(keepMoved), silver(keepRelinked), silver(keepOk), // 1-4
                    unlink(unlinkGone), unlink(unlinkMoved), unlink(unlinkRelinked), unlink(unlinkBroken), unlink(unlinkOk), // 5-9
                    delete(deleteGone), delete(deleteBroken), delete(deleteOk), // 10-12
                ),
            )
            var fired = false
            val outcome = withFailingEventInsert("NEW.entity_id = ${deleteBroken.id.toLong()}") {
                TestEntities.service.sourceSyncApply(fx.loc, request, actor, "sync-moved") {
                    if (fired) return@sourceSyncApply
                    fired = true
                    meanwhile(
                        "UPDATE entities SET marked_as_deleted = true WHERE id IN (${ids(keepGone, unlinkGone, deleteGone)})",
                        "UPDATE entities SET updated_at = updated_at + 1 WHERE id IN (${ids(keepMoved, unlinkMoved)})",
                        "UPDATE entities SET source_url = '${fx.other}' WHERE id IN (${ids(keepRelinked, unlinkRelinked)})",
                    )
                }
            }
            val rows = outcome.response.rows
            val stale = EntitySourceSyncResultStatus.STALE
            assertEquals(
                listOf(
                    EntitySourceSyncResultStatus.CREATED,
                    stale, stale, stale, EntitySourceSyncResultStatus.KEPT,
                    stale, stale, stale, EntitySourceSyncResultStatus.INVALID, EntitySourceSyncResultStatus.UNLINKED,
                    stale, EntitySourceSyncResultStatus.ERROR, EntitySourceSyncResultStatus.DELETED,
                ),
                rows.map { it.status },
                rows.toString(),
            )
            val gone = "the entity no longer exists"
            assertEquals(gone, rows[1].message, "a vanished keep")
            assertEquals(gone, rows[5].message, "a vanished unlink")
            assertEquals(gone, rows[10].message, "a vanished delete")
            assertEquals("the entity is no longer linked to this file", rows[3].message, "a keep whose entity was relinked")
            assertTrue(rows[2].message.orEmpty().isNotBlank() && rows[2].message != gone, "a keep whose stamp moved: ${rows[2].message}")
            assertTrue(rows[6].message.orEmpty().isNotBlank() && rows[7].message.orEmpty().isNotBlank())
            assertTrue(assertNotNull(rows[8].message).contains("title"), "the refused stored document is named: ${rows[8].message}")
            assertEquals("Storage failed", rows[11].message)
            assertNull(rows[11].referrers)

            // Nothing a refused row stood for was written; the neighbours were.
            assertFalse(assertNotNull(raw(keepMoved.id).baseline).contains("silver"))
            assertFalse(assertNotNull(raw(keepRelinked.id).baseline).contains("silver"))
            assertTrue(assertNotNull(raw(keepOk.id).baseline).contains("silver"))
            assertEquals(fx.loc, raw(unlinkMoved.id).sourceUrl)
            assertEquals(fx.other, raw(unlinkRelinked.id).sourceUrl)
            assertEquals(fx.loc, raw(unlinkBroken.id).sourceUrl)
            assertNull(raw(unlinkOk.id).sourceUrl)
            assertEquals(HttpStatusCode.OK, fx.user.get("/api/v1/entities/${deleteBroken.id}").status, "a failed delete rolled back")
            assertEquals(HttpStatusCode.NotFound, fx.user.get("/api/v1/entities/${deleteOk.id}").status)
        } finally {
            fx.cleanup()
        }
    }

    @Test
    fun `a declined document that cannot be read, a document naming no entity and a stale plan row are refused in the apply's words`() =
        testApplication {
            val fx = fixture()
            try {
                val unreadable = fx.edit(fx.linked(fx.id("unreadable")), "bronze")
                val multiline = fx.edit(fx.linked(fx.id("multiline")), "bronze")
                val nameless = fx.edit(fx.linked(fx.id("nameless")), "bronze")
                val taken = fx.linked(fx.id("taken"))
                val all = listOf(unreadable, multiline, nameless, taken)
                val baselines = all.associate { it.id to raw(it.id).baseline }

                // `properties` is not an object: the document cannot be decoded at all.
                val notDecodable = buildJsonObject {
                    put("blueprint", fx.bp)
                    put("identifier", unreadable.identifier)
                    put("title", unreadable.identifier)
                    put("properties", "not an object")
                }
                // Decodes, but names a source address of its own: the plan refuses it, and the sanitizer refuses it again when the
                // declined path tries to record it.
                val withAddress = JsonObject(fx.doc(multiline.identifier, "silver") + mapOf("sourceUrl" to JsonPrimitive("not a url")))
                // No blueprint, and no entity of this file carries the identifier: nobody can say whom it means.
                val unnamed = fx.doc(fx.id("nobody"), "silver", withBlueprint = false)
                val unnamedToo = fx.doc(fx.id("nobody"), "silver", withBlueprint = false)

                val response = fx.apply(
                    keep(notDecodable, unreadable), keep(withAddress, multiline), keep(unnamed, nameless),
                    take(unnamedToo, taken),
                )
                assertEquals(List(4) { EntitySourceSyncResultStatus.INVALID }, response.rows.map { it.status }, response.rows.toString())
                assertTrue(response.rows.all { !it.message.isNullOrBlank() }, response.rows.toString())
                assertEquals(baselines, all.associate { it.id to raw(it.id).baseline })
                (all - taken).forEach { assertEquals("bronze", (fx.user.entity(it.id).properties["tier"] as JsonPrimitive).content) }
                assertEquals("gold", (fx.user.entity(taken.id).properties["tier"] as JsonPrimitive).content)
            } finally {
                fx.cleanup()
            }
        }

    @Test
    fun `the second, smaller hold refuses a declined baseline the first read did not need, with nothing stored`() = testApplication {
        val fx = fixture()
        val actor = actor()
        try {
            val entity = fx.edit(fx.linked(fx.id("big")), "bronze")
            // The declined file's copy is far larger than what is stored, so only the write set's own hold outgrows the ledger.
            val request = EntitySourceSyncApplyRequest(listOf(keep(fx.doc(entity.identifier, "x".repeat(100_000)), entity)))
            val before = raw(entity.id)

            val tight = ReadLedger(capacity = 512L * 1024)
            val refusal = assertFailsWith<BadRequestException> {
                TestEntities.tunedService(readLedger = tight).sourceSyncApply(fx.loc, request, actor, "sync-hold") { }
            }
            assertTrue(refusal.message.orEmpty().isNotBlank())
            assertEquals(0L, tight.inFlightBytes, "the refused hold was released")
            assertTrue(tight.peak > 0, "the plan itself was admitted")
            assertEquals(before, raw(entity.id), "nothing was stored")

            // The same request under the usual ledger is admitted: the refusal came from the second hold alone.
            val admitted = TestEntities.tunedService().sourceSyncApply(fx.loc, request, actor, "sync-hold") { }
            assertEquals(listOf(EntitySourceSyncResultStatus.KEPT), admitted.response.rows.map { it.status })
        } finally {
            fx.cleanup()
        }
    }

    // ---- the read ledger ---------------------------------------------------------------------------------------------------

    @Test
    fun `the stored side is admitted through the read ledger - 400 too large, 429 contention, a wait, released after`() = testApplication {
        val fx = fixture()
        val actor = TestUsers.seed(uniqueEmail("esync-actor"), "pw", name = "actor", role = UserRole.USER)
        try {
            val one = fx.edit(fx.linked(fx.id("l1")), "bronze")
            val two = fx.linked(fx.id("l2"))
            val documents = listOf(fx.doc(one.identifier, "silver"), fx.doc(two.identifier, "silver"))
            val request = EntitySourceSyncApplyRequest(listOf(keep(documents[0], one), take(documents[1], two)))

            val tiny = ReadLedger(capacity = 1)
            assertFailsWith<BadRequestException> { TestEntities.tunedService(readLedger = tiny).sourceSyncCheck(fx.loc, documents) }
            assertFailsWith<BadRequestException> {
                TestEntities.tunedService(readLedger = tiny).sourceSyncApply(fx.loc, request, actor, "s") { }
            }
            assertEquals(0L, tiny.inFlightBytes)

            val capacity = 8L * 1024 * 1024
            val busy = ReadLedger(capacity = capacity)
            val holder = busy.open().apply { reserve(capacity - 1) }
            try {
                assertFailsWith<TooManyRequestsException> {
                    TestEntities.tunedService(readLedger = busy).sourceSyncCheck(fx.loc, documents)
                }
                assertFailsWith<TooManyRequestsException> {
                    TestEntities.tunedService(readLedger = busy).sourceSyncApply(fx.loc, request, actor, "s") { }
                }
            } finally {
                holder.close()
            }
            assertEquals(0L, busy.inFlightBytes)
            val stamps = listOf(raw(one.id).updatedAt, raw(two.id).updatedAt)
            assertEquals(listOf(one.updatedAt, two.updatedAt), stamps, "a refused read wrote nothing")

            val ledger = ReadLedger()
            assertEquals(3 - 1, TestEntities.tunedService(readLedger = ledger).sourceSyncCheck(fx.loc, documents).rows.size)
            assertEquals(0L, ledger.inFlightBytes, "released once the answer is built")

            // The real run reads both rows' documents, then keeps only the written (kept) row's while it writes.
            val held = mutableListOf<Long>()
            val real = TestEntities.tunedService(readLedger = ledger)
            val applied = real.sourceSyncApply(fx.loc, request, actor, "s") { held += ledger.inFlightBytes }
            assertEquals(
                listOf(EntitySourceSyncResultStatus.KEPT, EntitySourceSyncResultStatus.UPDATED),
                applied.response.rows.map { it.status },
                applied.response.rows.toString(),
            )
            assertTrue(held.isNotEmpty() && held.all { it > 0 && it < ledger.peak }, "write-set only: held=$held peak=${ledger.peak}")
            assertEquals(0L, ledger.inFlightBytes, "released once the response is built")

            // A read that finds no room WAITS for it (within the configured user wait) and then answers.
            val waiting = ReadLedger(capacity = capacity)
            val service = TestEntities.tunedService(readLedger = waiting, readWaits = ReadWaitSettings(userMillis = 10_000))
            val blocker = waiting.open().apply { reserve(capacity - 1) }
            coroutineScope {
                val check = async(Dispatchers.IO) { service.sourceSyncCheck(fx.loc, documents) }
                withTimeout(10_000) { while (waiting.waited < 1) delay(5) }
                blocker.close()
                assertEquals(documents.size, check.await().rows.size)
            }
            assertEquals(0L, waiting.inFlightBytes)
        } finally {
            fx.cleanup()
        }
    }
}
