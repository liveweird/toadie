package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintResponse
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.entities.CHECK_MATCHED
import ch.nokillswit.entities.EntityErrorsReport
import ch.nokillswit.entities.EntityGraphFilter
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.ErrorCheck
import ch.nokillswit.entities.ErrorCheckOutcome
import ch.nokillswit.entities.errors
import ch.nokillswit.entities.evaluateErrorChecks
import ch.nokillswit.entities.loadErrorChecks
import ch.nokillswit.entities.ontologyErrors
import ch.nokillswit.entityquery.MAX_ERROR_CHECKS
import ch.nokillswit.entityquery.QueryDiagnosticCodes
import ch.nokillswit.entityquery.SavedEntityQuery
import ch.nokillswit.entityquery.SavedEntityQueryCheckRequest
import ch.nokillswit.entityquery.SavedEntityQueryList
import ch.nokillswit.entityquery.SavedEntityQueryRequest
import ch.nokillswit.entityquery.SavedEntityQueryVisibility
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The Port Errors report evaluating ADMIN-marked check queries (2.46.0, `entities/EntityErrorChecks.kt`):
 * the HTTP surface (rows for a non-admin caller, narrowing by the filters, an unmarked or deleted check
 * contributing nothing) and every refusal of the evaluation table forced through the same seams the
 * conformance reconciler tests use (query clock, permits, read ledger). The pure merge is pinned in
 * `EntityErrorsCheckTest`; the flag rules in `EntityQueryCheckFlagTest`. Every fixture is a unique
 * `eqk-<uuid8>` row removed (and unflagged) in `finally`, and no assertion depends on other suites' checks.
 */
class EntityErrorsQueryChecksTest {

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun HttpClient.createBlueprint(identifier: String): UInt = postJson(
        "/api/v1/blueprints",
        BlueprintRequest(identifier = identifier, title = "T", sourceUrl = "https://example.com/blueprints/$identifier.json"),
    ).also { assertEquals(HttpStatusCode.Created, it.status) }.body<BlueprintResponse>().id

    private suspend fun HttpClient.createEntity(blueprint: String, identifier: String) {
        val request = EntityRequest(
            blueprint = blueprint, identifier = identifier, title = "Title $identifier",
            sourceUrl = "https://example.com/entities/$identifier.json",
        )
        assertEquals(HttpStatusCode.Created, postJson("/api/v1/entities", request).status)
    }

    /** A saved query as [this] user (PUBLIC by default); the caller marks it separately. */
    private suspend fun HttpClient.saveQuery(
        query: String,
        visibility: SavedEntityQueryVisibility = SavedEntityQueryVisibility.PUBLIC,
    ): SavedEntityQuery = postJson(
        "/api/v1/entity-queries",
        SavedEntityQueryRequest(name = unique("eqk"), visibility = visibility, query = query),
    ).also { assertEquals(HttpStatusCode.Created, it.status) }.body()

    private suspend fun HttpClient.mark(id: UInt, check: Boolean = true) {
        val reviewed = get("/api/v1/entity-queries").body<SavedEntityQueryList>().items.single { it.id == id }.updatedAt
        assertEquals(
            HttpStatusCode.NoContent,
            putJson("/api/v1/entity-queries/$id/check", SavedEntityQueryCheckRequest(check, reviewed)).status,
        )
    }

    private suspend fun HttpClient.readErrors(query: String = ""): EntityErrorsReport = get("/api/v1/entities/errors$query").body()

    private fun matchAll(blueprint: String) = "MATCH (a:`$blueprint`) RETURN a"

    private fun filter(blueprint: String) = EntityGraphFilter(listOf(blueprint), q = null)

    /** The runnable check of [saved] as the report loads it. */
    private fun checkOf(saved: SavedEntityQuery) = ErrorCheck(saved.id, saved.name, saved.query, saved.updatedAt)

    @Test
    fun `a check names every entity it returns on that entity's row, for a non-admin caller too, and the filters narrow them`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("eqk-admin", UserRole.ADMIN)
            val reader = seededClient("eqk-reader")
            val bp = unique("bp-eqk")
            val other = unique("bp-eqk-other")
            val names = List(2) { unique("ent-eqk") }
            val otherName = unique("ent-eqk-o")
            val saved = mutableListOf<UInt>()
            try {
                admin.createBlueprint(bp)
                admin.createBlueprint(other)
                names.forEach { admin.createEntity(bp, it) }
                admin.createEntity(other, otherName)
                val check = admin.saveQuery(matchAll(bp)).also { saved += it.id }
                // Before the mark the query is an ordinary saved query: no entity row at all.
                assertTrue(reader.readErrors("?blueprint=$bp").entities.isEmpty())

                admin.mark(check.id)
                val report = reader.readErrors("?blueprint=$bp")
                assertEquals(names.toSet(), report.entities.map { it.identifier }.toSet())
                report.entities.forEach { row ->
                    val finding = row.findings.single()
                    assertEquals(CHECK_MATCHED, finding.code)
                    assertEquals(check.name, finding.field, "the finding is named after the query")
                }
                assertTrue(report.checkedChecks >= 1)
                assertTrue(report.savedQueries.none { it.id == check.id }, "a healthy check has no saved-query row")

                // The filters narrow what is SHOWN: q keeps one, another blueprint keeps none, and the other
                // blueprint's own (unmatched) entity never appears.
                assertEquals(listOf(names[0]), reader.readErrors("?blueprint=$bp&q=${names[0]}").entities.map { it.identifier })
                assertTrue(reader.readErrors("?blueprint=$other").entities.isEmpty())

                // Unmarking withdraws every row at once.
                admin.mark(check.id, check = false)
                assertTrue(reader.readErrors("?blueprint=$bp").entities.isEmpty())
            } finally {
                TestSavedEntityQueries.remove(*saved.toUIntArray())
                TestEntities.remove(*names.toTypedArray(), otherName)
                TestBlueprints.remove(bp, other)
            }
        }

    @Test
    fun `a check that no longer validates adds nothing and a check reading rules or violations gets its own UNSUPPORTED row`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("eqk-bad", UserRole.ADMIN)
            val bp = unique("bp-eqk-bad")
            val name = unique("ent-eqk-bad")
            val saved = mutableListOf<UInt>()
            try {
                admin.createBlueprint(bp)
                admin.createEntity(bp, name)
                val stale = admin.saveQuery("MATCH (a:`ghost-${UUID.randomUUID()}`) RETURN a").also { saved += it.id }
                val meta = admin.saveQuery("MATCH (a:`$bp`) WHERE a.\$rules = [] RETURN a").also { saved += it.id }
                admin.mark(stale.id)
                admin.mark(meta.id)

                val report = admin.readErrors("?blueprint=$bp")
                assertTrue(report.entities.isEmpty(), "neither check adds an entity row")
                val staleRow = report.savedQueries.single { it.id == stale.id }
                assertTrue(staleRow.check)
                assertEquals(listOf(QueryDiagnosticCodes.UNKNOWN_LABEL), staleRow.diagnostics.map { it.code })
                val metaRow = report.savedQueries.single { it.id == meta.id }
                assertEquals(listOf(QueryDiagnosticCodes.UNSUPPORTED), metaRow.diagnostics.map { it.code })
            } finally {
                TestSavedEntityQueries.remove(*saved.toUIntArray())
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `the evaluation table - deadline, too large, no permit, ledger contention and too broad each answer a row of their own`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("eqk-table", UserRole.ADMIN)
            val callerId = TestUsers.seed(uniqueEmail("eqk-table-caller"), "pw")
            val bp = unique("bp-eqk-table")
            val names = List(3) { unique("ent-eqk-t") }
            val saved = mutableListOf<UInt>()
            try {
                admin.createBlueprint(bp)
                names.forEach { admin.createEntity(bp, it) }
                val first = admin.saveQuery(matchAll(bp)).also { saved += it.id }
                val second = admin.saveQuery(matchAll(bp) + " LIMIT 2").also { saved += it.id }
                val checks = listOf(checkOf(first), checkOf(second))

                // A healthy evaluation first: both are matched, the entity ids are the stored rows'.
                val healthy = TestEntities.tunedService().evaluateErrorChecks(checks)
                assertEquals(3, assertIs<ErrorCheckOutcome.Matched>(healthy.getValue(first.id)).entityIds.size)
                assertEquals(2, assertIs<ErrorCheckOutcome.Matched>(healthy.getValue(second.id)).entityIds.size)

                // The clock jumps ten seconds per read: the first check trips its own deadline, and the phase budget
                // (5 s since the first started) is gone before the second starts.
                val ticks = AtomicLong(0)
                val slow = TestEntities.tunedService(queryClock = { ticks.addAndGet(10_000_000_000L) }).evaluateErrorChecks(checks)
                assertEquals(
                    QueryDiagnosticCodes.DEADLINE_EXCEEDED,
                    assertIs<ErrorCheckOutcome.Refused>(slow.getValue(first.id)).diagnostics.single().code,
                )
                assertEquals(
                    QueryDiagnosticCodes.CHECK_NOT_EVALUATED,
                    assertIs<ErrorCheckOutcome.Refused>(slow.getValue(second.id)).diagnostics.single().code,
                )

                // A workspace too large on its own refuses every check with its own message.
                val tiny = TestEntities.tunedService(readLedger = ReadLedger(capacity = 1)).evaluateErrorChecks(checks)
                checks.forEach {
                    assertEquals(
                        QueryDiagnosticCodes.WORKSPACE_TOO_LARGE,
                        assertIs<ErrorCheckOutcome.Refused>(tiny.getValue(it.id)).diagnostics.single().code,
                    )
                }

                // No free permit: CHECK_NOT_EVALUATED, and the report itself still answers.
                val oneSlot = TestEntities.tunedService(queryPermits = 1)
                assertTrue(oneSlot.querySlots.tryAcquire(), "hold the only permit")
                try {
                    val denied = oneSlot.evaluateErrorChecks(checks)
                    checks.forEach {
                        assertEquals(
                            QueryDiagnosticCodes.CHECK_NOT_EVALUATED,
                            assertIs<ErrorCheckOutcome.Refused>(denied.getValue(it.id)).diagnostics.single().code,
                        )
                    }
                    admin.mark(first.id)
                    val report = oneSlot.errors(filter(bp), callerId)
                    assertTrue(report.entities.isEmpty(), "an unevaluated check adds no entity row")
                    val row = report.savedQueries.single { it.id == first.id }
                    assertEquals(listOf(QueryDiagnosticCodes.CHECK_NOT_EVALUATED), row.diagnostics.map { it.code })
                    assertTrue(row.check)
                } finally {
                    oneSlot.querySlots.release()
                }

                // Ledger contention (another read holds almost all of it): not evaluated, never a 429 here.
                val capacity = 8L * 1024 * 1024
                val busyLedger = ReadLedger(capacity = capacity)
                val holder = busyLedger.open().apply { reserve(capacity - 1) }
                try {
                    val busy = TestEntities.tunedService(readLedger = busyLedger).evaluateErrorChecks(checks)
                    checks.forEach {
                        assertEquals(
                            QueryDiagnosticCodes.CHECK_NOT_EVALUATED,
                            assertIs<ErrorCheckOutcome.Refused>(busy.getValue(it.id)).diagnostics.single().code,
                        )
                    }
                } finally {
                    holder.close()
                }

                // Too broad: a lowered cap turns the three-entity result into a row of its own, with no entity ids.
                val broad = TestEntities.tunedService().evaluateErrorChecks(checks, maxEntities = 2)
                assertEquals(
                    QueryDiagnosticCodes.CHECK_TOO_BROAD,
                    assertIs<ErrorCheckOutcome.Refused>(broad.getValue(first.id)).diagnostics.single().code,
                )
                assertIs<ErrorCheckOutcome.Matched>(broad.getValue(second.id))
            } finally {
                TestSavedEntityQueries.remove(*saved.toUIntArray())
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `only the first ten checks are ever loaded, no check takes no permit, and the ontology-only shape carries no check rows`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("eqk-cap", UserRole.ADMIN)
            val bp = unique("bp-eqk-cap")
            val name = unique("ent-eqk-cap")
            val saved = mutableListOf<UInt>()
            try {
                admin.createBlueprint(bp)
                admin.createEntity(bp, name)
                // The API refuses an 11th mark; a flag set by other means still cannot widen the pass.
                val existing = TestSavedEntityQueries.rawRows().count { it.isCheck && !it.markedAsDeleted }
                repeat(MAX_ERROR_CHECKS + 1 - existing) { saved += admin.saveQuery(matchAll(bp)).id }
                saved.forEach { TestSavedEntityQueries.forceCheck(it) }
                val loaded = TestEntities.tunedService().loadErrorChecks().checks
                assertEquals(MAX_ERROR_CHECKS, loaded.size)
                assertEquals(loaded.map { it.id }.sorted(), loaded.map { it.id }, "ordered by id")
                val flagged = TestSavedEntityQueries.rawRows().filter { it.isCheck && !it.markedAsDeleted }.map { it.id }
                assertTrue(flagged.max() !in loaded.map { it.id }, "the highest id is the one left out")

                // The ontology-only shape (GraphQL/MCP) never evaluates a check.
                val ontology = TestEntities.service.ontologyErrors(filter(bp))
                assertTrue(ontology.entities.none { row -> row.findings.any { it.code == CHECK_MATCHED } })

                // Nothing marked: nothing read, no permit taken — even with every permit held.
                saved.forEach { TestSavedEntityQueries.remove(it) }
                val noSlot = TestEntities.tunedService(queryPermits = 1)
                assertTrue(noSlot.querySlots.tryAcquire())
                try {
                    assertTrue(noSlot.evaluateErrorChecks(emptyList()).isEmpty())
                    assertNotNull(noSlot.errors(filter(bp), TestUsers.seed(uniqueEmail("eqk-cap-caller"), "pw")))
                } finally {
                    noSlot.querySlots.release()
                }
            } finally {
                TestSavedEntityQueries.remove(*saved.toUIntArray())
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `the team filter narrows the CHECK_MATCHED rows to the entities of that team`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("eqk-team", UserRole.ADMIN)
        val bp = unique("bp-eqk-team")
        val teamA = unique("team-eqk-a")
        val teamB = unique("team-eqk-b")
        val inA = unique("ent-eqk-a")
        val inB = unique("ent-eqk-b")
        val saved = mutableListOf<UInt>()
        try {
            admin.createBlueprint(bp)
            listOf(teamA, teamB).forEach {
                val team = EntityRequest(
                    blueprint = SYSTEM_TEAM_BLUEPRINT, identifier = it, title = it, sourceUrl = "https://example.com/entities/$it.json",
                )
                assertEquals(HttpStatusCode.Created, admin.postJson("/api/v1/entities", team).status)
            }
            listOf(inA to teamA, inB to teamB).forEach { (identifier, team) ->
                val request = EntityRequest(
                    blueprint = bp, identifier = identifier, title = identifier, team = JsonPrimitive(team),
                    sourceUrl = "https://example.com/entities/$identifier.json",
                )
                assertEquals(HttpStatusCode.Created, admin.postJson("/api/v1/entities", request).status)
            }
            val check = admin.saveQuery(matchAll(bp)).also { saved += it.id }
            admin.mark(check.id)

            val both = admin.readErrors("?blueprint=$bp")
            assertEquals(setOf(inA, inB), both.entities.map { it.identifier }.toSet())
            val onlyA = admin.readErrors("?blueprint=$bp&team=$teamA")
            assertEquals(listOf(inA), onlyA.entities.map { it.identifier }, "the team filter narrows the check's rows")
            assertEquals(CHECK_MATCHED, onlyA.entities.single().findings.single().code)
            assertEquals(listOf(inB), admin.readErrors("?blueprint=$bp&team=$teamB").entities.map { it.identifier })
            assertTrue(onlyA.checkedChecks >= 1, "the check itself is still evaluated and counted")
        } finally {
            TestSavedEntityQueries.remove(*saved.toUIntArray())
            TestEntities.remove(inA, inB, teamA, teamB)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a failure inside one check is CHECK_NOT_EVALUATED on that check alone and the others still run`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("eqk-boom", UserRole.ADMIN)
        val bp = unique("bp-eqk-boom")
        val name = unique("ent-eqk-boom")
        val saved = mutableListOf<UInt>()
        try {
            admin.createBlueprint(bp)
            admin.createEntity(bp, name)
            val first = admin.saveQuery(matchAll(bp)).also { saved += it.id }
            val second = admin.saveQuery(matchAll(bp)).also { saved += it.id }
            // Clock reads: #1 starts the phase, #2 is the FIRST check's budget — it throws there, inside the evaluation.
            val reads = AtomicLong(0)
            val service = TestEntities.tunedService(
                queryClock = { if (reads.incrementAndGet() == 2L) error("injected failure") else System.nanoTime() },
            )
            val outcomes = service.evaluateErrorChecks(listOf(checkOf(first), checkOf(second)))
            assertEquals(
                QueryDiagnosticCodes.CHECK_NOT_EVALUATED,
                assertIs<ErrorCheckOutcome.Refused>(outcomes.getValue(first.id)).diagnostics.single().code,
            )
            assertEquals(1, assertIs<ErrorCheckOutcome.Matched>(outcomes.getValue(second.id)).entityIds.size)
        } finally {
            TestSavedEntityQueries.remove(*saved.toUIntArray())
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `concurrent reports share one evaluation, a write or an edited check re-evaluates, and a transient refusal is never kept`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("eqk-cache", UserRole.ADMIN)
            val callerId = TestUsers.seed(uniqueEmail("eqk-cache-caller"), "pw")
            val bp = unique("bp-eqk-cache")
            val names = mutableListOf(unique("ent-eqk-c"))
            val saved = mutableListOf<UInt>()
            try {
                admin.createBlueprint(bp)
                admin.createEntity(bp, names.single())
                val check = admin.saveQuery(matchAll(bp)).also { saved += it.id }
                admin.mark(check.id)
                val service = TestEntities.tunedService()

                // N concurrent Errors reads: ONE evaluation (the others queue on the single-flight and read its result).
                val reports = coroutineScope {
                    List(8) { async(Dispatchers.Default) { service.errors(filter(bp), callerId) } }.awaitAll()
                }
                assertEquals(1, service.errorChecksCache.evaluations.get(), "eight concurrent reports must share one evaluation")
                reports.forEach { report ->
                    assertEquals(names, report.entities.map { it.identifier }, "every report carries the shared result")
                }
                // A later request is served from the cache too.
                service.errors(filter(bp), callerId)
                assertEquals(1, service.errorChecksCache.evaluations.get())

                // A committed entity write bumps the ontology revision: the next report evaluates again and sees the new row.
                names += unique("ent-eqk-c2").also { admin.createEntity(bp, it) }
                val afterWrite = service.errors(filter(bp), callerId)
                assertEquals(2, service.errorChecksCache.evaluations.get())
                assertEquals(names.toSet(), afterWrite.entities.map { it.identifier }.toSet())

                // An edited check (a new `updatedAt`) is a new key as well.
                assertEquals(
                    HttpStatusCode.NoContent,
                    admin.putJson(
                        "/api/v1/entity-queries/${check.id}",
                        SavedEntityQueryRequest(check.name, SavedEntityQueryVisibility.PUBLIC, matchAll(bp) + " LIMIT 1"),
                    ).status,
                )
                assertEquals(1, service.errors(filter(bp), callerId).entities.size)
                assertEquals(3, service.errorChecksCache.evaluations.get())

                // A refusal for want of a permit is transient: it is not kept, the next request evaluates again.
                val oneSlot = TestEntities.tunedService(queryPermits = 1)
                assertTrue(oneSlot.querySlots.tryAcquire())
                try {
                    repeat(2) { oneSlot.errors(filter(bp), callerId) }
                    assertEquals(2, oneSlot.errorChecksCache.evaluations.get(), "a CHECK_NOT_EVALUATED result is never cached")
                } finally {
                    oneSlot.querySlots.release()
                }
                assertEquals(1, oneSlot.errors(filter(bp), callerId).entities.size)
                assertEquals(3, oneSlot.errorChecksCache.evaluations.get())
            } finally {
                TestSavedEntityQueries.remove(*saved.toUIntArray())
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
            }
        }
}
