package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.entities.EntityErrorsReport
import ch.nokillswit.entities.EntityGraph
import ch.nokillswit.entities.EntityGraphFilter
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.ReviewScope
import ch.nokillswit.entities.ReviewStatus
import ch.nokillswit.entities.errors
import ch.nokillswit.entities.errorsBody
import ch.nokillswit.entities.graph
import ch.nokillswit.entities.graphBody
import ch.nokillswit.entities.markReviewed
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The `reviewStatus` filter of `GET /api/v1/entities/graph` and `/errors` (2.73.0): the shown rows are narrowed by the review
 * columns IN SQL, so the shared-workspace read and the unshared one give the same answer, a review mark (which bumps no revision) is
 * in the very next filtered read of the SAME generation, and no review filter ever serves or fills the cached unfiltered graph body.
 * Cutoffs are passed explicitly (`ReviewScope`), the rows dated by `TestEntities.backdateReview`, the blueprint filter keeps the shared
 * database's other rows out: nothing is asserted absolutely.
 */
class EntityReviewGraphFilterTest {

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun shared() = TestEntities.tunedService(sharedWorkspace = true)

    private fun unshared() = TestEntities.tunedService()

    // Rows dated 1_000 (overdue), 2_500 (due) and 5_000 (current) against these cutoffs.
    private val dueBefore = 3_000L
    private val overdueBefore = 2_000L

    private fun scope(vararg statuses: ReviewStatus) = ReviewScope(statuses.toSet(), dueBefore, overdueBefore)

    private fun filter(bp: String, vararg statuses: ReviewStatus) =
        EntityGraphFilter(listOf(bp), null, review = if (statuses.isEmpty()) null else scope(*statuses))

    private class Fixture(val bp: String, val overdue: String, val due: String, val current: String, val owner: UInt, val ids: List<UInt>)

    private suspend fun fixture(prefix: String): Fixture {
        val owner = TestUsers.seed(uniqueEmail(prefix), "pw", role = UserRole.USER)
        val bp = unique(prefix)
        TestBlueprints.service.create(
            BlueprintRequest(
                identifier = bp,
                title = "Review filter $bp",
                schema = BlueprintSchema(properties = mapOf("note" to PropertyDefinition(type = "string"))),
                relations = mapOf("peer" to RelationDefinition(title = "Peer", target = bp, required = false, many = true)),
            ),
            owner,
        )
        val (overdue, due, current) = listOf(unique("overdue"), unique("due"), unique("current"))
        fun request(id: String, peers: List<String>) = EntityRequest(
            blueprint = bp,
            identifier = id,
            title = "T $id",
            properties = buildJsonObject { put("note", "n") },
            relations = buildJsonObject { put("peer", JsonArray(peers.map(::JsonPrimitive))) },
        )
        val created = listOf(
            TestEntities.service.create(request(overdue, emptyList()), owner),
            TestEntities.service.create(request(due, listOf(overdue)), owner),
            TestEntities.service.create(request(current, listOf(overdue, due)), owner),
        )
        listOf(1_000L, 2_500L, 5_000L).forEachIndexed { i, at -> TestEntities.backdateReview(created[i].id, at, by = owner) }
        return Fixture(bp, overdue, due, current, owner, created.map { it.id })
    }

    private suspend fun Fixture.remove() {
        TestEntities.remove(overdue, due, current)
        TestBlueprints.remove(bp)
    }

    private fun EntityGraph.identifiers() = nodes.map { it.identifier }.toSet()

    @Test
    fun `the shared and the unshared graph and Errors answer the same for every status set, and the right rows`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("erg-parity")
        try {
            val sharedService = shared()
            val twin = unshared()
            val expected = mapOf(
                listOf(ReviewStatus.OVERDUE) to setOf(fx.overdue),
                listOf(ReviewStatus.DUE) to setOf(fx.due),
                listOf(ReviewStatus.CURRENT) to setOf(fx.current),
                listOf(ReviewStatus.OVERDUE, ReviewStatus.DUE) to setOf(fx.overdue, fx.due),
                listOf(ReviewStatus.DUE, ReviewStatus.CURRENT) to setOf(fx.due, fx.current),
                ReviewStatus.entries to setOf(fx.overdue, fx.due, fx.current),
            )
            for ((statuses, identifiers) in expected) {
                val filter = filter(fx.bp, *statuses.toTypedArray())
                val graph = twin.graph(filter)
                assertEquals(identifiers, graph.identifiers(), "unshared graph $statuses")
                assertEquals(graph, sharedService.graph(filter), "graph $statuses")
                assertContentEquals(
                    twin.graphBody(filter).toByteArray(), sharedService.graphBody(filter).toByteArray(), "graph body $statuses",
                )
                val report: EntityErrorsReport = twin.errors(filter, fx.owner)
                assertEquals(report, sharedService.errors(filter, fx.owner), "errors $statuses")
                assertContentEquals(
                    twin.errorsBody(filter, fx.owner).toByteArray(), sharedService.errorsBody(filter, fx.owner).toByteArray(),
                    "errors body $statuses",
                )
            }
            // The both-ends rule: an edge needs both ends shown.
            val onlyCurrent = twin.graph(filter(fx.bp, ReviewStatus.CURRENT))
            assertTrue(onlyCurrent.edges.isEmpty(), "the current entity's peers are hidden, so it has no edge")
            assertEquals(1, twin.graph(filter(fx.bp, ReviewStatus.OVERDUE, ReviewStatus.DUE)).edges.size)
            // A filter that names every status is no filter: the same graph as none.
            assertEquals(twin.graph(filter(fx.bp)), twin.graph(filter(fx.bp, *ReviewStatus.entries.toTypedArray())))
            // The Errors report narrows the entity rows it checks by status, like `q`.
            assertEquals(1, twin.errors(filter(fx.bp, ReviewStatus.OVERDUE), fx.owner).checkedEntities)
            assertEquals(3, twin.errors(filter(fx.bp), fx.owner).checkedEntities)
            assertEquals(1L, sharedService.sharedWorkspace?.builds?.get(), "every read ran over one generation")
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `a mark is in the next filtered read of the same generation and a review filter never serves or fills the cached body`() =
        testApplication {
            usePostgresTestcontainer()
            val fx = fixture("erg-cache")
            try {
                val sharedService = shared()
                val workspace = assertNotNull(sharedService.sharedWorkspace)
                val unfiltered = EntityGraphFilter(emptyList(), null)
                val overdueOnly = filter(fx.bp, ReviewStatus.OVERDUE)

                // A review-filtered read first: it builds the generation and fills no body.
                assertEquals(setOf(fx.overdue), sharedService.graph(overdueOnly).identifiers())
                sharedService.graphBody(overdueOnly)
                assertEquals(1L, workspace.builds.get())
                val ticket = workspace.ticket()
                workspace.lease(TestOntologyRevision.current(), ticket, ReadWait.NONE)?.use { lease ->
                    assertFalse(lease.generation.keepsGraphBody, "a review filter never fills the kept body")
                    assertEquals(0L, lease.generation.graphBodyBuilds.get())
                } ?: error("no lease")

                val kept = sharedService.graphBody(unfiltered)
                val revision = TestOntologyRevision.current()
                // The mark: review columns only, no revision, so the SAME generation answers the next filtered read.
                assertEquals(1, sharedService.markReviewed(fx.ids[0], fx.owner).affected)
                assertEquals(revision, TestOntologyRevision.current())
                assertEquals(emptySet(), sharedService.graph(overdueOnly).identifiers(), "the marked entity left the overdue set at once")
                assertEquals(emptySet(), sharedService.graph(filter(fx.bp, ReviewStatus.OVERDUE)).identifiers())
                assertTrue(fx.overdue in sharedService.graph(filter(fx.bp, ReviewStatus.CURRENT)).identifiers())
                assertEquals(1L, workspace.builds.get(), "no rebuild: the status is not in the generation")
                // The cached unfiltered body is untouched and still the one served; the filtered body is its own.
                assertSame(kept, sharedService.graphBody(unfiltered), "the kept body is served again")
                val filteredBody = sharedService.graphBody(overdueOnly)
                assertFalse(filteredBody === kept)
                workspace.lease(TestOntologyRevision.current(), workspace.ticket(), ReadWait.NONE)?.use { lease ->
                    assertEquals(1L, lease.generation.graphBodyBuilds.get(), "encoded once, by the unfiltered reads")
                } ?: error("no lease")
            } finally {
                fx.remove()
            }
        }

    @Test
    fun `the review filter combines with q, a query and a team, the shared read answering like the unshared one`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("erg-combined")
        val team = unique("team")
        val owned = listOf(unique("owned-old"), unique("owned-new"))
        try {
            TestEntities.service.create(EntityRequest(blueprint = "_team", identifier = team, title = team), fx.owner)
            val teamField = JsonArray(listOf(JsonPrimitive(team)))
            val ids = owned.map {
                TestEntities.service.create(
                    EntityRequest(blueprint = fx.bp, identifier = it, title = "T $it", team = teamField), fx.owner,
                ).id
            }
            TestEntities.backdateReview(ids[0], 1_000L, by = fx.owner)
            TestEntities.backdateReview(ids[1], 5_000L, by = fx.owner)
            val sharedService = shared()
            val twin = unshared()
            val overdue = filter(fx.bp, ReviewStatus.OVERDUE)
            // Each other filter alone also matches a row of another status, so a dropped half would show.
            val linked = "MATCH (a:`${fx.bp}`)-[:peer]->(b:`${fx.bp}`) RETURN a, b"
            val cases = listOf(
                overdue.copy(q = "owned-") to setOf(owned[0]),
                overdue.copy(query = linked) to setOf(fx.overdue),
                overdue.copy(q = "overdue", query = linked) to setOf(fx.overdue),
                overdue.copy(q = "owned-", query = linked) to emptySet(),
                overdue.copy(team = team) to setOf(owned[0]),
            )
            for ((filter, identifiers) in cases) {
                val graph = twin.graph(filter)
                assertEquals(identifiers, graph.identifiers(), "unshared graph $filter")
                assertEquals(graph, sharedService.graph(filter), "graph $filter")
                // The Errors report takes no query.
                val report = twin.errors(filter.copy(query = null), fx.owner)
                assertEquals(report, sharedService.errors(filter.copy(query = null), fx.owner), "errors $filter")
            }
            assertEquals(1, twin.errors(overdue.copy(team = team), fx.owner).checkedEntities)
        } finally {
            TestEntities.remove(*owned.toTypedArray())
            fx.remove()
            TestEntities.remove(team)
        }
    }

    @Test
    fun `the routes filter by reviewStatus, refuse an unknown value and an unfiltered graph is unchanged`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("erg-route")
        try {
            val client = seededClient("erg-route", UserRole.USER)
            // The default policy is not touched here: a row backdated twenty years is overdue and a fresh one current under any valid one.
            TestEntities.backdateReview(fx.ids[0], TestEntities.twentyYearsAgo(), by = fx.owner)
            TestEntities.backdateReview(fx.ids[1], System.currentTimeMillis(), by = fx.owner)
            TestEntities.backdateReview(fx.ids[2], System.currentTimeMillis(), by = fx.owner)

            suspend fun nodes(query: String): Set<String> {
                val response = client.get("/api/v1/entities/graph?blueprint=${fx.bp}$query")
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                return response.body<EntityGraph>().identifiers()
            }
            assertEquals(setOf(fx.overdue, fx.due, fx.current), nodes(""))
            assertEquals(setOf(fx.overdue), nodes("&reviewStatus=OVERDUE"))
            assertEquals(setOf(fx.due, fx.current), nodes("&reviewStatus=CURRENT"))
            assertEquals(setOf(fx.overdue, fx.due, fx.current), nodes("&reviewStatus=CURRENT&reviewStatus=OVERDUE&reviewStatus=DUE"))
            assertEquals(setOf(fx.overdue, fx.due, fx.current), nodes("&reviewStatus="), "a blank value is no filter")

            assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/entities/graph?reviewStatus=NOPE").status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/entities/errors?reviewStatus=NOPE").status)

            val all: EntityErrorsReport = client.get("/api/v1/entities/errors?blueprint=${fx.bp}").body()
            val overdue: EntityErrorsReport = client.get("/api/v1/entities/errors?blueprint=${fx.bp}&reviewStatus=OVERDUE").body()
            assertEquals(all.checkedEntities, overdue.checkedEntities + 2, "the filter narrows the entity rows checked")
        } finally {
            fx.remove()
        }
    }
}
