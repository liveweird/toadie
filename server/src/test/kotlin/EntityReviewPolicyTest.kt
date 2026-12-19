package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.entities.EntityPageResponse
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityReviewPolicyRequest
import ch.nokillswit.entities.EntityReviewPolicyResponse
import ch.nokillswit.entities.EntityReviewStatusResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The review thresholds (`GET`/`PUT /api/v1/entity-review-policy`, 2.72.0, V65). The policy is one global row, so this class is the ONLY
 * one that writes it: every test reads it first and puts it back in a `finally` (`.claude/docs/testing.md`). Alongside the route rules
 * (401, 403 before 400, the bounds, the audit line) it pins the one thing only a changed policy can show: DUE sits between the two
 * thresholds, and moving a threshold moves every entity's status without touching an entity or the ontology revision.
 */
class EntityReviewPolicyTest {

    private val service get() = TestEntities.service

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private val day = 86_400_000L

    private suspend fun HttpClient.policy(): EntityReviewPolicyResponse {
        val response = get("/api/v1/entity-review-policy")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.restore(original: EntityReviewPolicyResponse) {
        val response = postPolicy(original.shouldReviewAfterDays, original.mustReviewAfterDays)
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
    }

    private suspend fun HttpClient.postPolicy(should: Int, must: Int) =
        putJson("/api/v1/entity-review-policy", EntityReviewPolicyRequest(should, must))

    @Test
    fun `the policy is readable by any signed-in user and by nobody else`() = testApplication {
        usePostgresTestcontainer()
        val user = seededClient("epolicy-read", UserRole.USER)
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().get("/api/v1/entity-review-policy").status)
        assertEquals(
            HttpStatusCode.Unauthorized,
            jsonClient().putJson("/api/v1/entity-review-policy", EntityReviewPolicyRequest(10, 20)).status,
        )
        val policy = user.policy()
        assertTrue(policy.shouldReviewAfterDays >= 1 && policy.mustReviewAfterDays > policy.shouldReviewAfterDays, policy.toString())
        assertTrue(policy.mustReviewAfterDays <= 3650)
    }

    @Test
    fun `only an ADMIN replaces it, the guard comes before the body, and the bounds are 1 below must at most 3650`() = testApplication {
        usePostgresTestcontainer()
        val user = seededClient("epolicy-user", UserRole.USER)
        val admin = seededClient("epolicy-admin", UserRole.ADMIN)
        val original = admin.policy()
        try {
            val before = admin.policy()
            assertEquals(HttpStatusCode.Forbidden, user.postPolicy(10, 20).status)
            assertEquals(HttpStatusCode.Forbidden, user.postPolicy(0, 0).status, "403 before 400")
            assertEquals(HttpStatusCode.Forbidden, user.putRaw("not json").status, "403 before even reading the body")
            assertEquals(before, admin.policy(), "a refused change stored nothing")

            for ((should, must) in listOf(0 to 10, -5 to 10, 10 to 10, 10 to 5, 5 to 3651, 3650 to 3651)) {
                val refused = admin.postPolicy(should, must)
                assertEquals(HttpStatusCode.BadRequest, refused.status, "$should / $must: ${refused.bodyAsText()}")
            }
            assertEquals(HttpStatusCode.BadRequest, admin.putRaw("""{"shouldReviewAfterDays": 10}""").status, "a missing member")
            assertEquals(HttpStatusCode.BadRequest, admin.putRaw("""{"shouldReviewAfterDays": "x", "mustReviewAfterDays": 20}""").status)
            assertEquals(before, admin.policy(), "a refused change stored nothing")

            assertEquals(HttpStatusCode.NoContent, admin.postPolicy(1, 2).status, "the narrowest valid pair")
            assertEquals(HttpStatusCode.NoContent, admin.postPolicy(3649, 3650).status, "the widest valid pair")
        } finally {
            admin.restore(original)
        }
    }

    @Test
    fun `a change is audited with both pairs and a read shows it`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("epolicy-audit", UserRole.ADMIN)
        val original = admin.policy()
        try {
            admin.restore(EntityReviewPolicyResponse(11, 22, 0))
            withAuditCapture { capture ->
                assertEquals(HttpStatusCode.NoContent, admin.postPolicy(12, 34).status)
                val line = assertNotNull(capture.awaitEvent { it.message == "entity_review_policy.updated" })
                assertTrue(line.hasKeyValue("shouldReviewAfterDays", 12))
                assertTrue(line.hasKeyValue("mustReviewAfterDays", 34))
                assertTrue(line.hasKeyValue("previousShouldReviewAfterDays", 11))
                assertTrue(line.hasKeyValue("previousMustReviewAfterDays", 22))
            }
            val now = admin.policy()
            assertEquals(12, now.shouldReviewAfterDays)
            assertEquals(34, now.mustReviewAfterDays)
            assertTrue(now.updatedAt > 0, "the change is stamped")
        } finally {
            admin.restore(original)
        }
    }

    @Test
    fun `DUE sits between the thresholds and a changed threshold moves every status at once, with no entity or revision touched`() =
        testApplication {
            usePostgresTestcontainer()
            val owner = TestUsers.seed(uniqueEmail("epolicy-status-owner"), "pw", role = UserRole.USER)
            val admin = seededClient("epolicy-status", UserRole.ADMIN)
            val original = admin.policy()
            val bp = unique("bp-epolicy-status")
            val ids = listOf("current", "due", "overdue").map { unique("ent-epolicy-$it") }
            try {
                TestBlueprints.service.create(BlueprintRequest(identifier = bp, title = "T", schema = BlueprintSchema()), owner)
                val rows = ids.map { service.create(EntityRequest(bp, it, "T"), owner) }
                val now = System.currentTimeMillis()
                // 5 days, 15 days and 25 days since the last review.
                listOf(5L, 15L, 25L).forEachIndexed { index, days ->
                    TestEntities.backdateReview(rows[index].id, now - days * day, by = null)
                }
                val stamps = rows.map { TestEntities.reviewOf(it.id) }

                suspend fun listed(vararg statuses: String): List<String> =
                    admin.get("/api/v1/entities?blueprint=$bp&sort=lastReviewedAt&" + statuses.joinToString("&") { "reviewStatus=$it" })
                        .body<EntityPageResponse>().items.map { it.identifier }

                assertEquals(HttpStatusCode.NoContent, admin.postPolicy(10, 20).status)
                val revision = TestOntologyRevision.current()
                assertEquals(listOf(ids[2]), listed("OVERDUE"))
                assertEquals(listOf(ids[1]), listed("DUE"))
                assertEquals(listOf(ids[0]), listed("CURRENT"))
                assertEquals(listOf(ids[2], ids[1]), listed("DUE", "OVERDUE"))
                val overlay: EntityReviewStatusResponse = admin.get("/api/v1/entities/review-status").body()
                assertTrue(rows[1].id in overlay.due && rows[1].id !in overlay.overdue)
                assertTrue(rows[2].id in overlay.overdue && rows[2].id !in overlay.due)
                assertFalse(rows[0].id in overlay.due || rows[0].id in overlay.overdue)

                // Wider thresholds: the 15-day and the 25-day entities both become current, the same request later, nothing stored.
                assertEquals(HttpStatusCode.NoContent, admin.postPolicy(30, 60).status)
                assertEquals(ids.toSet(), listed("CURRENT").toSet())
                assertEquals(emptyList(), listed("DUE", "OVERDUE"))
                // Narrower: all three are late.
                assertEquals(HttpStatusCode.NoContent, admin.postPolicy(2, 4).status)
                assertEquals(listOf(ids[2], ids[1], ids[0]), listed("OVERDUE"))

                assertEquals(revision, TestOntologyRevision.current(), "a policy change never bumps the ontology revision")
                assertEquals(stamps, rows.map { TestEntities.reviewOf(it.id) }, "and touches no entity row")
            } finally {
                admin.restore(original)
                TestEntities.remove(*ids.toTypedArray())
                TestBlueprints.remove(bp)
            }
        }

    private suspend fun HttpClient.putRaw(body: String) = put("/api/v1/entity-review-policy") {
        contentType(ContentType.Application.Json)
        setBody(body)
    }
}
