package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.entities.EntityEventType
import ch.nokillswit.entities.EntityFilter
import ch.nokillswit.entities.EntityPageResponse
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.EntityReviewMarkRequest
import ch.nokillswit.entities.EntityReviewStatusResponse
import ch.nokillswit.entities.ReviewScope
import ch.nokillswit.entities.ReviewStatus
import ch.nokillswit.entities.markReviewed
import ch.nokillswit.entities.syncState
import ch.nokillswit.infra.fetch.SourceWrite
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserService.GuardedMutation
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Mark as reviewed" (`POST /api/v1/entities/{id}/review`, 2.72.0, V65), the review facts on the entity DTO, the `reviewStatus` list
 * filter and the `lastReviewedAt` sort, and the due/overdue overlay (`GET /api/v1/entities/review-status`).
 *
 * Nothing here writes the global review policy (that is `EntityReviewPolicyTest`'s alone), so every fixture holds under ANY valid
 * policy: a row backdated twenty years is overdue and a fresh one is current. The cutoffs of the boundary cases are passed
 * explicitly instead.
 */
class EntityReviewTest {

    private val service get() = TestEntities.service

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun blueprint(id: String, owner: UInt) {
        TestBlueprints.service.create(BlueprintRequest(identifier = id, title = "T", schema = BlueprintSchema()), owner)
    }

    private fun request(bp: String, id: String, sourceUrl: String? = null) =
        EntityRequest(bp, id, "T", sourceUrl = sourceUrl)

    private fun markPath(id: UInt) = "/api/v1/entities/$id/review"

    // ---- the mark ------------------------------------------------------------------------------------------------------------------

    @Test
    fun `a mark stamps the reviewer and nothing else, over a synced entity`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("ereview-mark-owner"), "pw", name = "Owner", role = UserRole.USER)
        val email = uniqueEmail("ereview-marker")
        val marker = TestUsers.seed(email, "pw", name = "Marker Person", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-ereview-mark")
        val id = unique("ent-ereview-mark")
        val url = "https://example.test/$id.json"
        try {
            blueprint(bp, owner)
            val entity = service.create(request(bp, id), owner, SourceWrite.Synced(url))
            TestEntities.backdateReview(entity.id, TestEntities.twentyYearsAgo(), by = owner)
            val stored = TestEntities.reviewOf(entity.id)
            val syncBefore = assertNotNull(service.syncState(entity.id))
            val versionsBefore = TestEntityVersions.numbers(entity.id)
            val eventsBefore = TestEntityEvents.count(entity.id)
            val revisionBefore = TestOntologyRevision.current()
            val documentBefore = TestEntities.rawContent(entity.id)

            withAuditCapture { capture ->
                val before = System.currentTimeMillis()
                val response = client.postJson(markPath(entity.id), EntityReviewMarkRequest(entity.updatedAt))
                assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())

                val review = TestEntities.reviewOf(entity.id)
                assertTrue(review.lastReviewedAt >= before, "the review date is now: $review")
                assertEquals(marker, review.lastReviewedBy)
                assertEquals(stored.updatedAt, review.updatedAt, "updatedAt is untouched, so an open editor still saves")
                assertEquals(syncBefore, service.syncState(entity.id), "the sync stamp, the source and the baseline are untouched")
                assertEquals(documentBefore, TestEntities.rawContent(entity.id), "no stored field moved")
                assertEquals(versionsBefore, TestEntityVersions.numbers(entity.id), "a mark stores no version")
                assertEquals(revisionBefore, TestOntologyRevision.current(), "a mark never bumps the ontology revision")

                val events = TestEntityEvents.of(entity.id)
                assertEquals(eventsBefore + 1, events.size.toLong())
                val reviewed = events.last()
                assertEquals(EntityEventType.REVIEWED, reviewed.type)
                assertEquals(marker, reviewed.userId)
                assertEquals(emptyMap(), reviewed.params)

                val line = assertNotNull(capture.awaitEvent { it.message == "entity.reviewed" })
                assertTrue(line.hasKeyValue("byUserId", marker.toLong()))
                assertTrue(line.hasKeyValue("entityId", entity.id.toLong()))
                assertTrue(line.hasKeyValue("blueprint", bp))
                assertTrue(line.hasKeyValue("identifier", id))
            }

            val read: EntityResponse = client.get("/api/v1/entities/${entity.id}").body()
            assertEquals("Marker Person", read.reviewerName)
            assertEquals(stored.updatedAt, read.updatedAt)
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a mark answers 401, then 404 for a gone entity, then 409 for a changed one, and any role may mark`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("ereview-409-owner"), "pw", role = UserRole.USER)
        val client = seededClient("ereview-409", UserRole.USER)
        val bp = unique("bp-ereview-409")
        val id = unique("ent-ereview-409")
        val deleted = unique("ent-ereview-409-gone")
        try {
            blueprint(bp, owner)
            val entity = service.create(request(bp, id), owner)
            val old = TestEntities.twentyYearsAgo()
            TestEntities.backdateReview(entity.id, old, by = null)

            assertEquals(HttpStatusCode.Unauthorized, jsonClient().postJson(markPath(entity.id), EntityReviewMarkRequest()).status)
            assertEquals(HttpStatusCode.NotFound, client.postJson(markPath(999_999_999u), EntityReviewMarkRequest(5)).status)
            val gone = service.create(request(bp, deleted), owner)
            service.delete(gone.id, owner)
            assertEquals(HttpStatusCode.NotFound, client.postJson(markPath(gone.id), EntityReviewMarkRequest()).status)

            // 404 wins over a stale stamp; a stale stamp is the typed 409 and writes nothing.
            val stale = client.postJson(markPath(entity.id), EntityReviewMarkRequest(entity.updatedAt - 1))
            assertEquals(HttpStatusCode.Conflict, stale.status)
            val problem: ProblemDetail = stale.body()
            assertEquals("urn:toadie:entity-changed", problem.type)
            assertEquals(old, TestEntities.reviewOf(entity.id).lastReviewedAt, "the refused mark wrote nothing")
            assertEquals(1, TestEntityEvents.count(entity.id), "and recorded nothing")

            // Unguarded (no stamp) and guarded with the matching stamp both go through.
            assertEquals(HttpStatusCode.NoContent, client.postJson(markPath(entity.id), EntityReviewMarkRequest()).status)
            TestEntities.backdateReview(entity.id, old, by = null)
            assertEquals(
                HttpStatusCode.NoContent,
                client.postJson(markPath(entity.id), EntityReviewMarkRequest(entity.updatedAt)).status,
            )
            assertTrue(TestEntities.reviewOf(entity.id).lastReviewedAt > old)
        } finally {
            TestEntities.remove(id, deleted)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a mark never wakes the conformance reconciler while a write does`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("ereview-wake-owner"), "pw", role = UserRole.USER)
        val wakes = AtomicInteger()
        val watched = TestEntities.tunedService(onWriteCommitted = { wakes.incrementAndGet() })
        val bp = unique("bp-ereview-wake")
        val id = unique("ent-ereview-wake")
        try {
            blueprint(bp, owner)
            val entity = watched.create(request(bp, id), owner)
            assertEquals(1, wakes.get(), "a create wakes it")

            val result = watched.markReviewed(entity.id, owner)
            assertEquals(1, result.affected)
            assertEquals(1, wakes.get(), "a mark changes nothing the reconciler reads")

            assertEquals(0, watched.markReviewed(999_999_999u, owner).affected)
            assertEquals(1, wakes.get())

            watched.update(entity.id, request(bp, id).copy(title = "Changed"), owner)
            assertEquals(2, wakes.get(), "an edit wakes it")
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    // ---- the list: filter, sort, members -------------------------------------------------------------------------------------------

    private suspend fun io.ktor.client.HttpClient.page(query: String): List<String> {
        val response = get("/api/v1/entities?$query")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<EntityPageResponse>().items.map { it.identifier }
    }

    @Test
    fun `the list filters by review status, sorts by the review date and carries the review facts`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("ereview-list-owner"), "pw", name = "Owner", role = UserRole.USER)
        val client = seededClient("ereview-list", UserRole.USER)
        val bp = unique("bp-ereview-list")
        val oldest = unique("ent-ereview-a")
        val older = unique("ent-ereview-b")
        val fresh = unique("ent-ereview-c")
        try {
            blueprint(bp, owner)
            val a = service.create(request(bp, oldest), owner)
            val b = service.create(request(bp, older), owner)
            service.create(request(bp, fresh), owner)
            val twentyYears = TestEntities.twentyYearsAgo()
            TestEntities.backdateReview(a.id, twentyYears, by = null)
            TestEntities.backdateReview(b.id, twentyYears + 86_400_000L, by = owner)

            assertEquals(listOf(oldest, older), client.page("blueprint=$bp&reviewStatus=OVERDUE&sort=lastReviewedAt"))
            assertEquals(listOf(fresh), client.page("blueprint=$bp&reviewStatus=CURRENT"))
            assertEquals(
                setOf(oldest, older, fresh),
                client.page("blueprint=$bp&reviewStatus=CURRENT&reviewStatus=OVERDUE&reviewStatus=DUE").toSet(),
                "all three statuses is no restriction",
            )
            assertEquals(
                setOf(oldest, older, fresh),
                client.page("blueprint=$bp&reviewStatus=CURRENT&reviewStatus=OVERDUE").toSet(),
                "repetition is any-of",
            )
            assertEquals(3, client.page("blueprint=$bp&reviewStatus=").size, "a blank value is no filter")
            assertEquals(listOf(oldest, older, fresh), client.page("blueprint=$bp&sort=lastReviewedAt"))
            assertEquals(listOf(fresh, older, oldest), client.page("blueprint=$bp&sort=-lastReviewedAt"))

            val unknown = client.get("/api/v1/entities?blueprint=$bp&reviewStatus=STALE")
            assertEquals(HttpStatusCode.BadRequest, unknown.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/entities?blueprint=$bp&reviewStatus=overdue").status)

            // The members: the date always, the reviewer facts together or not at all.
            val items = client.get("/api/v1/entities?blueprint=$bp&sort=lastReviewedAt").body<EntityPageResponse>().items
            assertEquals(twentyYears, items[0].lastReviewedAt)
            assertNull(items[0].reviewerName, "no reviewer: the three reviewer members are absent together")
            assertNull(items[0].reviewerDeleted)
            assertNull(items[0].reviewerServiceAccount)
            assertEquals("Owner", items[1].reviewerName)
            assertEquals(false, items[1].reviewerDeleted)
            assertEquals(false, items[1].reviewerServiceAccount)
            val raw = client.get("/api/v1/entities/${a.id}").bodyAsText()
            assertFalse("reviewerName" in raw || "reviewerDeleted" in raw, "never an explicit null: $raw")

            // A reviewer whose account is gone keeps the name and is flagged; the creator of the entity is still an active person.
            val leaver = TestUsers.seed(uniqueEmail("ereview-leaver"), "pw", name = "Leaver", role = UserRole.USER)
            TestEntities.backdateReview(a.id, twentyYears, by = leaver)
            assertEquals(GuardedMutation.DONE, TestUsers.service.deleteGuarded(leaver))
            val left = client.get("/api/v1/entities/${a.id}").body<EntityResponse>()
            assertEquals("Leaver", left.reviewerName)
            assertEquals(true, left.reviewerDeleted)
            assertEquals(false, left.creatorDeleted)
        } finally {
            TestEntities.remove(oldest, older, fresh)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the boundaries of the filter are the cutoffs themselves, inclusive for the older status`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("ereview-bound-owner"), "pw", role = UserRole.USER)
        val bp = unique("bp-ereview-bound")
        val ids = listOf("overdue-edge", "due-just-after", "due-edge", "current-just-after").map { unique("ent-ereview-$it") }
        try {
            blueprint(bp, owner)
            val rows = ids.map { service.create(request(bp, it), owner) }
            val dueBefore = 5_000_000_000_000L
            val overdueBefore = 4_000_000_000_000L
            listOf(overdueBefore, overdueBefore + 1, dueBefore, dueBefore + 1).forEachIndexed { index, at ->
                TestEntities.backdateReview(rows[index].id, at, by = null)
            }
            suspend fun identifiers(vararg statuses: ReviewStatus) = service.list(
                EntityFilter(bp, null, review = ReviewScope(statuses.toSet(), dueBefore, overdueBefore)),
                PageRequest(1, 50, listOf(SortField("lastReviewedAt", descending = false))),
            ).items.map { it.identifier }

            assertEquals(listOf(ids[0]), identifiers(ReviewStatus.OVERDUE))
            assertEquals(listOf(ids[1], ids[2]), identifiers(ReviewStatus.DUE))
            assertEquals(listOf(ids[3]), identifiers(ReviewStatus.CURRENT))
            assertEquals(listOf(ids[0], ids[3]), identifiers(ReviewStatus.OVERDUE, ReviewStatus.CURRENT))
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    // ---- the overlay ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `the overlay lists the late active entities by id and nothing else`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("ereview-overlay-owner"), "pw", role = UserRole.USER)
        val client = seededClient("ereview-overlay", UserRole.USER)
        val bp = unique("bp-ereview-overlay")
        val late = unique("ent-ereview-late")
        val fresh = unique("ent-ereview-fresh")
        val gone = unique("ent-ereview-gone")
        try {
            blueprint(bp, owner)
            val lateRow = service.create(request(bp, late), owner)
            val freshRow = service.create(request(bp, fresh), owner)
            val goneRow = service.create(request(bp, gone), owner)
            TestEntities.backdateReview(lateRow.id, TestEntities.twentyYearsAgo(), by = null)
            TestEntities.backdateReview(goneRow.id, TestEntities.twentyYearsAgo(), by = null)
            service.delete(goneRow.id, owner)

            assertEquals(HttpStatusCode.Unauthorized, jsonClient().get("/api/v1/entities/review-status").status)
            val before = System.currentTimeMillis()
            val overlay: EntityReviewStatusResponse = client.get("/api/v1/entities/review-status").body()
            assertTrue(overlay.generatedAt >= before)
            assertTrue(lateRow.id in overlay.overdue, "an entity reviewed twenty years ago is overdue")
            assertFalse(lateRow.id in overlay.due, "and not also due")
            assertFalse(freshRow.id in overlay.overdue || freshRow.id in overlay.due, "a fresh entity is in neither list")
            assertFalse(goneRow.id in overlay.overdue || goneRow.id in overlay.due, "a deleted entity is in neither list")
            assertEquals(overlay.overdue.toSet().size, overlay.overdue.size, "each id once")
        } finally {
            TestEntities.remove(late, fresh, gone)
            TestBlueprints.remove(bp)
        }
    }
}
