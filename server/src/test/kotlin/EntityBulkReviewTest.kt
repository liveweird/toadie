package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.entities.EntityBulkReviewRequest
import ch.nokillswit.entities.EntityBulkReviewResponse
import ch.nokillswit.entities.EntityBulkReviewStatus
import ch.nokillswit.entities.EntityBulkTarget
import ch.nokillswit.entities.EntityEventType
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Bulk "mark as reviewed" (`POST /api/v1/entities/bulk-review`, 2.73.0): the batch rules, a mixed run reporting a result per entity in
 * request order, one REVIEWED event (`origin=bulk`, the run's `bulkId`) and one `entity.reviewed` audit line per marked row and none
 * for the others, and a mark that never moves the write stamp, stores a version or bumps the ontology revision. The failed-row case
 * (a neighbour keeps its mark) is `EntityAtomicHistoryTest`'s. Nothing here writes the global review policy.
 */
class EntityBulkReviewTest {

    private val service get() = TestEntities.service

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun blueprint(id: String, owner: UInt) {
        TestBlueprints.service.create(BlueprintRequest(identifier = id, title = "T", schema = BlueprintSchema()), owner)
    }

    private fun request(bp: String, id: String, title: String = "T") = EntityRequest(bp, id, title)

    private val path = "/api/v1/entities/bulk-review"

    @Test
    fun `a mixed run marks the current rows and reports the changed, gone and unknown ones, in request order`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("ebulkrev-owner"), "pw", name = "Owner", role = UserRole.USER)
        val email = uniqueEmail("ebulkrev-marker")
        val marker = TestUsers.seed(email, "pw", name = "Marker Person", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bpA = unique("bp-ebulkrev-a")
        val bpB = unique("bp-ebulkrev-b")
        val names = listOf("guarded", "unguarded", "moved", "gone", "other").map { unique("ent-ebulkrev-$it") }
        try {
            blueprint(bpA, owner)
            blueprint(bpB, owner)
            val guarded = service.create(request(bpA, names[0], "Guarded"), owner)
            val unguarded = service.create(request(bpA, names[1], "Unguarded"), owner)
            val moved = service.create(request(bpA, names[2], "Moved"), owner)
            val gone = service.create(request(bpA, names[3]), owner)
            val other = service.create(request(bpB, names[4], "Other blueprint"), owner)
            val old = TestEntities.twentyYearsAgo()
            listOf(guarded, unguarded, moved, gone, other).forEach { TestEntities.backdateReview(it.id, old, by = owner) }
            // `moved` is edited after the caller read it; `gone` is deleted.
            val movedAfter = service.update(moved.id, request(bpA, names[2], "Moved again"), owner)
            TestEntities.backdateReview(moved.id, old, by = owner)
            service.delete(gone.id, owner)
            val missing = 999_999_999u
            val stamps = listOf(guarded, unguarded, other).associate { it.id to TestEntities.reviewOf(it.id).updatedAt }
            val movedStamp = TestEntities.reviewOf(moved.id).updatedAt
            val versionsBefore = listOf(guarded, unguarded, other).associate { it.id to TestEntityVersions.numbers(it.id) }
            val eventsBefore = listOf(guarded, unguarded, moved, other).associate { it.id to TestEntityEvents.count(it.id) }
            val revisionBefore = TestOntologyRevision.current()

            withAuditCapture { capture ->
                val before = System.currentTimeMillis()
                val response = client.postJson(
                    path,
                    EntityBulkReviewRequest(
                        listOf(
                            EntityBulkTarget(guarded.id, guarded.updatedAt),
                            EntityBulkTarget(unguarded.id),
                            EntityBulkTarget(moved.id, moved.updatedAt),
                            EntityBulkTarget(gone.id),
                            EntityBulkTarget(missing),
                            EntityBulkTarget(other.id, other.updatedAt),
                        ),
                    ),
                )
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                val body: EntityBulkReviewResponse = response.body()
                assertTrue(body.bulkId.isNotBlank())
                assertEquals(
                    listOf(
                        EntityBulkReviewStatus.REVIEWED, EntityBulkReviewStatus.REVIEWED, EntityBulkReviewStatus.STALE,
                        EntityBulkReviewStatus.STALE, EntityBulkReviewStatus.STALE, EntityBulkReviewStatus.REVIEWED,
                    ),
                    body.results.map { it.status },
                )
                assertEquals(
                    listOf(guarded.id, unguarded.id, moved.id, gone.id, missing, other.id), body.results.map { it.id },
                    "one result per entity, in request order",
                )

                val guardedRow = body.results[0]
                val unguardedRow = body.results[1]
                val movedRow = body.results[2]
                val goneRow = body.results[3]
                val missingRow = body.results[4]
                val otherRow = body.results[5]
                assertEquals(names[0], guardedRow.identifier)
                assertEquals("Guarded", guardedRow.title)
                assertEquals(stamps.getValue(guarded.id), guardedRow.updatedAt, "a mark leaves the stamp as it was")
                assertNull(guardedRow.message)
                assertEquals("Other blueprint", otherRow.title, "any blueprint, one run")
                assertNotNull(movedRow.message)
                assertEquals(movedStamp, movedRow.updatedAt, "a changed row carries the CURRENT stamp, so a retry is not stale again")
                assertEquals(movedAfter.updatedAt, movedRow.updatedAt)
                assertNull(movedRow.identifier)
                assertNotNull(goneRow.message)
                assertNull(goneRow.updatedAt)
                assertNotNull(missingRow.message)
                assertNull(unguardedRow.message)

                for (marked in listOf(guarded, unguarded, other)) {
                    val review = TestEntities.reviewOf(marked.id)
                    assertTrue(review.lastReviewedAt >= before, "marked now: $review")
                    assertEquals(marker, review.lastReviewedBy)
                    assertEquals(stamps.getValue(marked.id), review.updatedAt)
                    assertEquals(versionsBefore.getValue(marked.id), TestEntityVersions.numbers(marked.id), "a mark stores no version")
                    val events = TestEntityEvents.of(marked.id)
                    assertEquals(eventsBefore.getValue(marked.id) + 1L, events.size.toLong())
                    val event = events.last()
                    assertEquals(EntityEventType.REVIEWED, event.type)
                    assertEquals(marker, event.userId, "attributed to the person")
                    assertEquals(mapOf("origin" to "bulk", "bulkId" to body.bulkId), event.params)
                }
                // The changed entity was not confirmed: no review, no event.
                assertEquals(old, TestEntities.reviewOf(moved.id).lastReviewedAt)
                assertEquals(eventsBefore.getValue(moved.id), TestEntityEvents.count(moved.id))
                assertEquals(revisionBefore, TestOntologyRevision.current(), "a bulk mark never bumps the ontology revision")

                // The audit line is written before the response is sent, so no wait is needed; the run's id keeps siblings out.
                val lines = capture.events.filter { it.message == "entity.reviewed" && it.hasKeyValue("bulkId", body.bulkId) }
                assertEquals(3, lines.size, "one audit line per marked row, none for the others")
                for (line in lines) {
                    assertTrue(line.hasKeyValue("byUserId", marker.toLong()))
                    assertTrue(line.hasKeyValue("bulk", true))
                }
                assertEquals(
                    setOf(names[0], names[1], names[4]),
                    lines.mapNotNull { l -> names.firstOrNull { l.hasKeyValue("identifier", it) } }.toSet(),
                )
            }
        } finally {
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bpA)
            TestBlueprints.remove(bpB)
        }
    }

    @Test
    fun `the batch rules are the bulk change's - 401, then 400 for none, over 200, a repeat or a negative stamp`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("ebulkrev-rules", UserRole.USER)
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().postJson(path, EntityBulkReviewRequest(listOf(EntityBulkTarget(1u)))).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson(path, EntityBulkReviewRequest(emptyList())).status)
        assertEquals(
            HttpStatusCode.BadRequest,
            client.postJson(path, EntityBulkReviewRequest((1u..201u).map { EntityBulkTarget(it) })).status,
            "201 targets",
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.postJson(path, EntityBulkReviewRequest(listOf(EntityBulkTarget(7u), EntityBulkTarget(7u, 5)))).status,
            "the same entity twice",
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.postJson(path, EntityBulkReviewRequest(listOf(EntityBulkTarget(7u, -1)))).status,
            "a negative stamp",
        )
        // 200 is the cap itself: ids that do not exist are reported per row, never a 400.
        val cap = client.postJson(path, EntityBulkReviewRequest((900_000_001u..900_000_200u).map { EntityBulkTarget(it) }))
        assertEquals(HttpStatusCode.OK, cap.status, cap.bodyAsText())
        val capBody: EntityBulkReviewResponse = cap.body()
        assertEquals(200, capBody.results.size)
        assertTrue(capBody.results.all { it.status == EntityBulkReviewStatus.STALE })
        assertFalse(capBody.bulkId.isBlank())
    }
}
