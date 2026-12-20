package ch.nokillswit

import ch.nokillswit.blueprints.ArrayItems
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityBulkChangeRequest
import ch.nokillswit.entities.EntityBulkOperation
import ch.nokillswit.entities.EntityBulkTarget
import ch.nokillswit.entities.EntityImportRequest
import ch.nokillswit.entities.EntityImportResponse
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.EntityWriteKind
import ch.nokillswit.entities.ReviewStatus
import ch.nokillswit.entities.bulkChange
import ch.nokillswit.entities.resetsReview
import ch.nokillswit.entities.reviewStatusOf
import ch.nokillswit.entities.syncFromSource
import ch.nokillswit.infra.importing.OntologyImportStatus
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The review timer on every write path (2.72.0, V65; `.claude/docs/persistence.md` "V65: entity review"): which writes count as a
 * review of the entity they write and which do not. Each scenario ages the entity first ([TestEntities.backdateReview], twenty years,
 * no reviewer), writes through the path under test and reads the raw review columns back, so "reset" means the date moved to now AND the
 * acting user is the reviewer, and "not reset" means both columns are exactly what the backdating left. The MCP rows of the table
 * live in `IntegrationMcpTest`, the source-sync rows in `EntitySourceSyncTest`; the policy itself in `EntityReviewTest`.
 */
class EntityReviewResetTest {

    private val service get() = TestEntities.service

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun seedUser(prefix: String): UInt = TestUsers.seed(uniqueEmail(prefix), "pw", name = prefix, role = UserRole.USER)

    /** `tier` (a string) and `peer` (a relation to the same blueprint, optional). */
    private suspend fun blueprint(id: String, owner: UInt) {
        TestBlueprints.service.create(
            BlueprintRequest(
                identifier = id, title = "T",
                schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "string"))),
                relations = mapOf("peer" to RelationDefinition(title = "Peer", target = id, required = false, many = false)),
            ),
            owner,
        )
    }

    private fun request(
        bp: String,
        id: String,
        tier: String = "gold",
        title: String = "T",
        peer: String? = null,
        sourceUrl: String? = null,
    ) = EntityRequest(
        bp, id, title,
        properties = buildJsonObject { put("tier", tier) },
        relations = buildJsonObject { if (peer != null) put("peer", peer) },
        sourceUrl = sourceUrl,
    )

    private fun doc(request: EntityRequest): JsonObject = blueprintJson.encodeToJsonElement(request).jsonObject

    /** The entity as it stood before the write: aged, with no reviewer. */
    private suspend fun aged(id: UInt): Long = TestEntities.twentyYearsAgo().also { TestEntities.backdateReview(id, it, by = null) }

    private suspend fun assertReviewedBy(id: UInt, by: UInt, since: Long, what: String) {
        val review = TestEntities.reviewOf(id)
        assertTrue(review.lastReviewedAt >= since, "$what moved the review date to now: $review")
        assertEquals(by, review.lastReviewedBy, "$what records the acting user as the reviewer")
    }

    private suspend fun assertNotReviewed(id: UInt, old: Long, what: String) {
        val review = TestEntities.reviewOf(id)
        assertEquals(old, review.lastReviewedAt, "$what leaves the review date alone")
        assertNull(review.lastReviewedBy, "$what leaves the reviewer alone")
    }

    // ---- the rule itself -----------------------------------------------------------------------------------------------------------

    @Test
    fun `every write kind is classified and only a change, a kept-local review or a creation counts`() {
        val counts = mapOf(
            EntityWriteKind.EDIT to Pair(false, true),
            EntityWriteKind.SYNC to Pair(false, true),
            EntityWriteKind.IMPORT to Pair(false, true),
            EntityWriteKind.IMPORT_DEFERRED to Pair(false, true),
            EntityWriteKind.SYNC_KEPT_LOCAL to Pair(true, true),
            EntityWriteKind.BULK to Pair(false, false),
            EntityWriteKind.BULK_CLEAR_UNDECLARED to Pair(false, false),
            EntityWriteKind.UNLINK to Pair(false, false),
            EntityWriteKind.RESTORE to Pair(false, true),
        )
        assertEquals(EntityWriteKind.entries.toSet(), counts.keys, "a new write kind must be classified here too")
        for ((kind, expected) in counts) {
            val (atZero, atOne) = expected
            assertEquals(atZero, kind.resetsReview(changed = false), "$kind with no change")
            assertEquals(atOne, kind.resetsReview(changed = true), "$kind with a change")
        }
    }

    @Test
    fun `the status boundaries are inclusive at the cutoff and exclusive just after it`() {
        val due = 1_000L
        val overdue = 400L
        assertEquals(ReviewStatus.OVERDUE, reviewStatusOf(0, due, overdue), "never reviewed")
        assertEquals(ReviewStatus.OVERDUE, reviewStatusOf(overdue, due, overdue), "exactly at the overdue cutoff")
        assertEquals(ReviewStatus.DUE, reviewStatusOf(overdue + 1, due, overdue))
        assertEquals(ReviewStatus.DUE, reviewStatusOf(due, due, overdue), "exactly at the due cutoff")
        assertEquals(ReviewStatus.CURRENT, reviewStatusOf(due + 1, due, overdue))
    }

    // ---- create, edit, rename -----------------------------------------------------------------------------------------------------

    @Test
    fun `a creation is a review by its creator, over REST too`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("ereview-create")
        val creator = TestUsers.seed(email, "pw", name = "Creator Person", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-ereview-create")
        val id = unique("ent-ereview-create")
        try {
            blueprint(bp, creator)
            val before = System.currentTimeMillis()
            val response = client.postJson("/api/v1/entities", request(bp, id))
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val created: EntityResponse = response.body()
            assertTrue(created.lastReviewedAt >= before, "reviewed at the moment of creation")
            assertEquals(created.createdAt, created.lastReviewedAt)
            assertEquals("Creator Person", created.reviewerName)
            assertEquals(false, created.reviewerDeleted)
            assertEquals(false, created.reviewerServiceAccount)
            assertReviewedBy(created.id, creator, before, "the creation")
            val read: EntityResponse = client.get("/api/v1/entities/${created.id}").body()
            assertEquals(created.lastReviewedAt, read.lastReviewedAt)
            assertEquals("Creator Person", read.reviewerName)
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `an edit that changes a stored field is a review by the editor, over REST`() = testApplication {
        usePostgresTestcontainer()
        val owner = seedUser("ereview-edit-owner")
        val email = uniqueEmail("ereview-edit")
        val editor = TestUsers.seed(email, "pw", name = "Editor Person", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-ereview-edit")
        val id = unique("ent-ereview-edit")
        try {
            blueprint(bp, owner)
            val entity = service.create(request(bp, id), owner)
            aged(entity.id)
            val before = System.currentTimeMillis()
            val response = client.putJson("/api/v1/entities/${entity.id}", request(bp, id, tier = "silver"))
            assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
            assertReviewedBy(entity.id, editor, before, "an edit")
            val read: EntityResponse = client.get("/api/v1/entities/${entity.id}").body()
            assertEquals("Editor Person", read.reviewerName)
            assertTrue(read.updatedAt >= read.lastReviewedAt - 1, "the write stamp and the review stamp come from one write")
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a no-op PUT, a reorder of properties and a change of the source reference alone are not reviews`() = testApplication {
        usePostgresTestcontainer()
        val owner = seedUser("ereview-noop-owner")
        val editor = seedUser("ereview-noop-editor")
        val bp = unique("bp-ereview-noop")
        val id = unique("ent-ereview-noop")
        try {
            TestBlueprints.service.create(
                BlueprintRequest(
                    identifier = bp, title = "T",
                    schema = BlueprintSchema(
                        properties = mapOf("a" to PropertyDefinition(type = "string"), "b" to PropertyDefinition(type = "string")),
                    ),
                ),
                owner,
            )
            val values = mapOf("a" to "1", "b" to "2")
            fun two(first: String, second: String, sourceUrl: String? = null) = EntityRequest(
                bp, id, "T",
                properties = buildJsonObject { put(first, values.getValue(first)); put(second, values.getValue(second)) },
                sourceUrl = sourceUrl,
            )
            val entity = service.create(two("a", "b"), owner)
            val old = aged(entity.id)

            service.update(entity.id, two("a", "b"), editor)
            assertNotReviewed(entity.id, old, "a byte-identical PUT")

            service.update(entity.id, two("b", "a"), editor)
            assertNotReviewed(entity.id, old, "a reorder of the keys of an object")

            service.update(entity.id, two("a", "b", sourceUrl = "https://example.test/$id.json"), editor)
            assertNotReviewed(entity.id, old, "setting the source reference alone")

            service.update(entity.id, two("a", "b"), editor)
            assertNotReviewed(entity.id, old, "clearing the source reference alone")
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a reorder of a list, which History does not record, is not a review`() = testApplication {
        usePostgresTestcontainer()
        val owner = seedUser("ereview-reorder-owner")
        val editor = seedUser("ereview-reorder-editor")
        val bp = unique("bp-ereview-reorder")
        val id = unique("ent-ereview-reorder")
        try {
            TestBlueprints.service.create(
                BlueprintRequest(
                    identifier = bp, title = "T",
                    schema = BlueprintSchema(
                        properties = mapOf("tags" to PropertyDefinition(type = "array", items = ArrayItems(type = "string"))),
                    ),
                ),
                owner,
            )
            fun tagged(vararg tags: String) =
                EntityRequest(bp, id, "T", properties = buildJsonObject { put("tags", JsonArray(tags.map(::JsonPrimitive))) })
            val entity = service.create(tagged("a", "b"), owner)
            val old = aged(entity.id)
            val events = TestEntityEvents.count(entity.id)

            service.update(entity.id, tagged("b", "a"), editor)
            assertEquals(events, TestEntityEvents.count(entity.id), "History does not record a reorder")
            assertNotReviewed(entity.id, old, "a reorder of a list")

            val before = System.currentTimeMillis()
            service.update(entity.id, tagged("b", "a", "c"), editor)
            assertEquals(events + 1, TestEntityEvents.count(entity.id))
            assertReviewedBy(entity.id, editor, before, "an added list item")
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a rename reviews the renamed entity and never the referrers the cascade rewrites`() = testApplication {
        usePostgresTestcontainer()
        val owner = seedUser("ereview-rename-owner")
        val renamer = seedUser("ereview-renamer")
        val bp = unique("bp-ereview-rename")
        val oldId = unique("ent-ereview-old")
        val newId = unique("ent-ereview-new")
        val referrerId = unique("ent-ereview-ref")
        try {
            blueprint(bp, owner)
            val target = service.create(request(bp, oldId), owner)
            val referrer = service.create(request(bp, referrerId, peer = oldId), owner)
            val old = aged(target.id)
            TestEntities.backdateReview(referrer.id, old, by = null)
            val referrerStamp = TestEntities.reviewOf(referrer.id).updatedAt

            val before = System.currentTimeMillis()
            val result = service.update(target.id, request(bp, newId), renamer)
            assertEquals(listOf("$bp/$referrerId"), result.cascaded)

            assertReviewedBy(target.id, renamer, before, "the rename")
            assertNotReviewed(referrer.id, old, "a cascade rewrite of a reference")
            assertTrue(TestEntities.reviewOf(referrer.id).updatedAt >= referrerStamp, "the referrer was rewritten all the same")
            assertEquals(JsonPrimitive(newId), service.read(referrer.id)!!.relations["peer"])
        } finally {
            TestEntities.remove(referrerId, oldId, newId)
            TestBlueprints.remove(bp)
        }
    }

    // ---- the entity's own sync ----------------------------------------------------------------------------------------------------

    @Test
    fun `a sync reviews the entity only when the remote copy changed it`() = testApplication {
        usePostgresTestcontainer()
        val owner = seedUser("ereview-sync-owner")
        val syncer = seedUser("ereview-syncer")
        val bp = unique("bp-ereview-sync")
        val id = unique("ent-ereview-sync")
        val url = "https://example.test/$id.json"
        try {
            blueprint(bp, owner)
            val entity = service.create(request(bp, id, sourceUrl = url), owner)
            val old = aged(entity.id)

            service.syncFromSource(entity.id, request(bp, id), syncer)
            assertNotReviewed(entity.id, old, "a sync whose remote copy matched")

            val before = System.currentTimeMillis()
            service.syncFromSource(entity.id, request(bp, id, tier = "silver"), syncer)
            assertReviewedBy(entity.id, syncer, before, "a sync that changed the entity")
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    // ---- import -------------------------------------------------------------------------------------------------------------------

    private suspend fun HttpClient.import(request: EntityImportRequest): EntityImportResponse {
        val response = postJson("/api/v1/entities/import", request)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    @Test
    fun `an import creates reviewed rows, replaces only when it changes, and pass two reviews a restored reference`() = testApplication {
        usePostgresTestcontainer()
        val owner = seedUser("ereview-import-owner")
        val email = uniqueEmail("ereview-importer")
        val importer = TestUsers.seed(email, "pw", name = "Importer", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-ereview-import")
        val kept = unique("ent-ereview-kept")
        val changed = unique("ent-ereview-changed")
        val fresh = unique("ent-ereview-fresh")
        val linked = unique("ent-ereview-linked")
        val target = unique("ent-ereview-target")
        try {
            blueprint(bp, owner)
            val keptRow = service.create(request(bp, kept), owner)
            val changedRow = service.create(request(bp, changed), owner)
            val linkedRow = service.create(request(bp, linked), owner)
            val old = aged(keptRow.id)
            TestEntities.backdateReview(changedRow.id, old, by = null)
            TestEntities.backdateReview(linkedRow.id, old, by = null)

            val before = System.currentTimeMillis()
            val rows = client.import(
                EntityImportRequest(
                    replaceExisting = true,
                    documents = listOf(
                        doc(request(bp, kept)), // byte-identical: reported UPDATED, but nothing changed, so never a review
                        doc(request(bp, changed, tier = "silver")), // pass one, changed
                        doc(request(bp, fresh)), // created
                        // pass two: the reference to a row created in this same file is restored after both rows exist
                        doc(request(bp, linked, peer = target)),
                        doc(request(bp, target)),
                    ),
                ),
            ).results
            assertEquals(
                listOf(
                    OntologyImportStatus.UPDATED, OntologyImportStatus.UPDATED, OntologyImportStatus.CREATED,
                    OntologyImportStatus.UPDATED, OntologyImportStatus.CREATED,
                ),
                rows.map { it.status },
                rows.toString(),
            )

            assertNotReviewed(keptRow.id, old, "an import row that matched the stored entity")
            assertReviewedBy(changedRow.id, importer, before, "an import row that changed the entity")
            assertReviewedBy(assertNotNull(rows[2].id), importer, before, "an import row that created the entity")
            assertReviewedBy(linkedRow.id, importer, before, "pass two restoring a reference")
            assertReviewedBy(assertNotNull(rows[4].id), importer, before, "an import row that created the target")
        } finally {
            TestEntities.remove(kept, changed, fresh, linked, target)
            TestBlueprints.remove(bp)
        }
    }

    // ---- bulk change --------------------------------------------------------------------------------------------------------------

    @Test
    fun `a bulk change is not a review, over the service and REST`() = testApplication {
        usePostgresTestcontainer()
        val owner = seedUser("ereview-bulk-owner")
        val email = uniqueEmail("ereview-bulker")
        val bulker = TestUsers.seed(email, "pw", name = "Bulker", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-ereview-bulk")
        val a = unique("ent-ereview-bulk-a")
        val b = unique("ent-ereview-bulk-b")
        try {
            blueprint(bp, owner)
            val rows = listOf(a, b).map { service.create(request(bp, it), owner) }
            val old = aged(rows[0].id)
            TestEntities.backdateReview(rows[1].id, old, by = null)

            val set = EntityBulkChangeRequest(
                bp, "properties.tier", EntityBulkOperation.SET, JsonPrimitive("platinum"), listOf(EntityBulkTarget(rows[0].id)),
            )
            val viaService = service.bulkChange(set, bulker) {}
            assertEquals(1, viaService.results.count { it.status.name == "UPDATED" }, viaService.toString())
            assertNotReviewed(rows[0].id, old, "a bulk change through the service")

            val viaRest = client.postJson(
                "/api/v1/entities/bulk-change",
                set.copy(value = JsonPrimitive("bronze"), entities = listOf(EntityBulkTarget(rows[1].id))),
            )
            assertEquals(HttpStatusCode.OK, viaRest.status, viaRest.bodyAsText())
            assertEquals("bronze", (service.read(rows[1].id)!!.properties["tier"] as JsonPrimitive).content, "the row was written")
            assertNotReviewed(rows[1].id, old, "a bulk change over REST")
            assertFalse(TestEntities.reviewOf(rows[1].id).lastReviewedBy == bulker)
        } finally {
            TestEntities.remove(a, b)
            TestBlueprints.remove(bp)
        }
    }
}
