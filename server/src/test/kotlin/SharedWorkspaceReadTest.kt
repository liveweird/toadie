package ch.nokillswit

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.blueprints.ArrayItems
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.conformance.ConformanceReconciler
import ch.nokillswit.conformance.CycleResult
import ch.nokillswit.entities.ConformanceFacts
import ch.nokillswit.entities.ConformanceFactsSource
import ch.nokillswit.entities.EntityErrorsReport
import ch.nokillswit.entities.EntityGraph
import ch.nokillswit.entities.EntityGraphFilter
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.EntityServiceKey
import ch.nokillswit.entities.ErrorCheck
import ch.nokillswit.entities.ErrorCheckOutcome
import ch.nokillswit.entities.ErrorCheckSet
import ch.nokillswit.entities.ErrorChecksCache
import ch.nokillswit.entities.ErrorInputs
import ch.nokillswit.entities.KeptProperties
import ch.nokillswit.entities.LoadedWorkspace
import ch.nokillswit.entities.OntologyReadBudget
import ch.nokillswit.entities.SHARED_MATCH_ID_BYTES
import ch.nokillswit.entities.ScopeAttempt
import ch.nokillswit.entities.SharedGeneration
import ch.nokillswit.entities.SharedLease
import ch.nokillswit.entities.SharedWorkspace
import ch.nokillswit.entities.errors
import ch.nokillswit.entities.errorsBody
import ch.nokillswit.entities.estimatedHeapBytes
import ch.nokillswit.entities.evaluateErrorChecks
import ch.nokillswit.entities.evaluateScope
import ch.nokillswit.entities.evaluateScopeText
import ch.nokillswit.entities.graph
import ch.nokillswit.entities.graphBody
import ch.nokillswit.entities.leasedOrUnshared
import ch.nokillswit.entities.ontologyErrors
import ch.nokillswit.entities.sharedErrorReport
import ch.nokillswit.entities.sharedOrUnshared
import ch.nokillswit.entities.shownRows
import ch.nokillswit.entities.withScopeWorkspace
import ch.nokillswit.entityquery.EntityQueryInvalidException
import ch.nokillswit.entityquery.QueryDiagnosticCodes
import ch.nokillswit.entityquery.SavedEntityQueryRequest
import ch.nokillswit.entityquery.SavedEntityQueryService
import ch.nokillswit.entityquery.SavedEntityQueryVisibility
import ch.nokillswit.entities.requireValidEntityQuery
import ch.nokillswit.entityquery.QueryUse
import ch.nokillswit.entityquery.subjectReads
import ch.nokillswit.infra.concurrency.READ_BUDGET_BYTES
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadLedgerKey
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.ReadWaitSettings
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.testApplication
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The 2.49.0 shared-workspace READERS (`entities/EntitySharedRead.kt`, `.claude/docs/security.md` "A shared read holds only its own
 * working set, beside the generation it leased"): parity with the unshared path (`q` and the bodies included), read-after-write, the
 * readers that stay unshared, what each kind of read holds beside the generation and what it charges on top, the own-request
 * fallback, a scope read giving the generation up, waits and their cancellation, a budget miss, rollover, the Errors check phase and
 * its bounded lock, the reconciler, and the switch. Services are built with the switch ON
 * (`TestEntities.tunedService(sharedWorkspace = true)`) over the whole shared database, fixtures are written through the services
 * (which bump the revision), and nothing is asserted absolutely:
 * parity compares the two paths at one revision, and the byte cases measure the read's high-water mark as the interval peak above the
 * held generation (`.claude/docs/testing.md`).
 */
class SharedWorkspaceReadTest {

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun shared(ledger: ReadLedger = ReadLedger(), facts: ConformanceFactsSource? = null, waitMillis: Long = 0) =
        TestEntities.tunedService(
            readLedger = ledger, conformanceFacts = facts, readWaits = ReadWaitSettings(userMillis = waitMillis), sharedWorkspace = true,
        )

    private fun unshared(facts: ConformanceFactsSource? = null) = TestEntities.tunedService(conformanceFacts = facts)

    private fun blueprintRequest(identifier: String, required: List<String> = emptyList()) = BlueprintRequest(
        identifier = identifier,
        title = "Shared read $identifier",
        schema = BlueprintSchema(properties = mapOf("note" to PropertyDefinition(type = "string")), required = required),
        relations = mapOf("peer" to RelationDefinition(title = "Peer", target = identifier, required = false, many = true)),
    )

    private fun entityRequest(
        blueprint: String,
        identifier: String,
        note: String? = "note of $identifier",
        peers: List<String> = emptyList(),
    ) = EntityRequest(
        blueprint = blueprint,
        identifier = identifier,
        title = "Title $identifier",
        properties = buildJsonObject { if (note != null) put("note", note) },
        relations = buildJsonObject { put("peer", JsonArray(peers.map(::JsonPrimitive))) },
    )

    /** A lease at the current revision (the consistency model's order: ticket, revision, lease). */
    private suspend fun EntityService.leaseNow(): SharedLease {
        val workspace = assertNotNull(sharedWorkspace)
        val ticket = workspace.ticket()
        return assertNotNull(workspace.lease(TestOntologyRevision.current(), ticket, ReadWait.NONE))
    }

    private fun EntityService.builds(): Long = assertNotNull(sharedWorkspace).builds.get()

    /** Ends the ledger's interval, runs [read], and answers the read's own high-water mark above the generation it read beside. */
    private suspend fun ReadLedger.measure(read: suspend () -> Unit): Long {
        snapshot()
        endInterval()
        read()
        return snapshot().intervalPeak - sharedBytes
    }

    private suspend fun until(condition: () -> Boolean) {
        withTimeout(10_000) { while (!condition()) delay(5) }
    }

    private fun filterOf(vararg blueprints: String, q: String? = null, query: String? = null) =
        EntityGraphFilter(blueprints.toList(), q, query = query)

    /** The fixture most cases share: one blueprint, three linked entities (the third without a note), all through the services. */
    private class Fixture(val bp: String, val ids: List<String>, val entityIds: List<UInt>, val owner: UInt)

    private suspend fun fixture(prefix: String): Fixture {
        val owner = TestUsers.seed(uniqueEmail(prefix), "pw")
        val bp = unique(prefix)
        val (a, b, c) = listOf(unique("a"), unique("b"), unique("c"))
        TestBlueprints.service.create(blueprintRequest(bp), owner)
        val created = listOf(
            TestEntities.service.create(entityRequest(bp, a), owner),
            TestEntities.service.create(entityRequest(bp, b, peers = listOf(a)), owner),
            TestEntities.service.create(entityRequest(bp, c, note = null, peers = listOf(a, b)), owner),
        )
        return Fixture(bp, listOf(a, b, c), created.map { it.id }, owner)
    }

    private suspend fun Fixture.remove() {
        TestEntities.remove(*ids.toTypedArray())
        TestBlueprints.remove(bp)
    }

    private fun q(text: String) = text.replace('#', '$')

    @Test
    fun `graph, Errors, queries and scope reads answer over the shared generation what the unshared path answers`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-parity")
        val saved = SavedEntityQueryService(sharedDatabaseForTests())
        val savedIds = mutableListOf<UInt>()
        try {
            val visibility = SavedEntityQueryVisibility.PUBLIC
            savedIds += saved.create(SavedEntityQueryRequest(unique("swr-ok"), visibility, "MATCH (s:`${fx.bp}`) RETURN s"), fx.owner).id
            val broken = "MATCH (s:`no-such-${fx.bp}`) RETURN s"
            savedIds += saved.create(SavedEntityQueryRequest(unique("swr-bad"), visibility, broken), fx.owner).id
            val facts = ConformanceFactsSource { _, _ -> ConformanceFacts(mapOf(fx.entityIds[1] to listOf("ADR-0001")), emptyMap()) }
            val sharedService = shared(facts = facts)
            val twin = unshared(facts)
            val filters = listOf(
                filterOf(),
                filterOf(fx.bp.uppercase()),
                filterOf(q = fx.ids[1]),
                filterOf(fx.bp, query = "MATCH (s:`${fx.bp}`)-[:peer]->(t) RETURN s"),
                filterOf(query = "MATCH (s:`${fx.bp}`) WHERE s.note = 'note of ${fx.ids[0]}' RETURN s"),
                filterOf(query = q("MATCH (s:`${fx.bp}`) WHERE 'ADR-0001' IN s.#rules RETURN s")),
            )
            for (filter in filters) {
                assertEquals(twin.graph(filter), sharedService.graph(filter), "graph $filter")
            }
            assertEquals(listOf(fx.ids[1]), sharedService.graph(filters.last()).nodes.map { it.identifier }, "the facts were read")
            for (filter in listOf(filterOf(), filterOf(fx.bp), filterOf(q = fx.ids[0]))) {
                val expected = twin.errors(filter, fx.owner)
                assertEquals(expected, sharedService.errors(filter, fx.owner), "errors $filter")
                assertTrue(expected.savedQueries.any { it.id == savedIds[1] }, "the broken saved query is reported on both paths")
            }
            val scope = "MATCH (s:`${fx.bp}`) WHERE s.note = 'note of ${fx.ids[0]}' RETURN s"
            val expectedScope = assertIs<ScopeAttempt.Evaluated>(twin.evaluateScopeText(scope)).evaluation
            val sharedScope = assertIs<ScopeAttempt.Evaluated>(sharedService.evaluateScopeText(scope)).evaluation
            assertEquals(expectedScope.members.map { it.id to it.team }, sharedScope.members.map { it.id to it.team })
            assertEquals(1, sharedScope.undetermined, "the row without a note is undetermined")
            assertEquals(expectedScope.undetermined, sharedScope.undetermined)
            assertEquals(1L, sharedService.builds(), "every read above shared one generation")
        } finally {
            TestSavedEntityQueries.remove(*savedIds.toUIntArray())
            fx.remove()
        }
    }

    @Test
    fun `a filter naming only unknown blueprints is an empty graph and an empty report on both paths`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("swr-unknown"), "pw")
        val filter = filterOf(unique("no-such-bp"))
        val sharedService = shared()
        val twin = unshared()
        assertEquals(EntityGraph(emptyList(), emptyList()), sharedService.graph(filter))
        assertEquals(EntityGraph(emptyList(), emptyList()), twin.graph(filter))
        val report = sharedService.errors(filter, owner)
        assertEquals(twin.errors(filter, owner), report)
        assertEquals(0, report.checkedEntities)
        assertEquals(0, report.checkedBlueprints)
    }

    @Test
    fun `several reads build one generation`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-once")
        try {
            val service = shared(waitMillis = 10_000)
            coroutineScope {
                // Arriving together, the readers that find the build in flight wait for it within their wait and share its generation.
                List(6) { index ->
                    async(Dispatchers.IO) {
                        val wait = ReadWait(10_000)
                        if (index % 2 == 0) service.graph(filterOf(fx.bp), wait) else service.errors(filterOf(fx.bp), fx.owner, wait = wait)
                    }
                }.forEach { it.await() }
            }
            service.graph(filterOf(query = "MATCH (s:`${fx.bp}`) RETURN s"))
            service.evaluateScopeText("MATCH (s:`${fx.bp}`) RETURN s")
            assertEquals(1L, service.builds())
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `a committed entity write is in the next graph and Errors read`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-write")
        val added = unique("added")
        try {
            val service = shared()
            assertEquals(fx.ids, service.graph(filterOf(fx.bp)).nodes.map { it.identifier })
            val created = service.create(entityRequest(fx.bp, added, peers = listOf(fx.ids[0])), fx.owner)
            assertEquals(fx.ids + added, service.graph(filterOf(fx.bp)).nodes.map { it.identifier })
            assertTrue(service.errors(filterOf(fx.bp), fx.owner).entities.any { it.identifier == added }, "SOURCE_MISSING on the new row")
            service.update(created.id, entityRequest(fx.bp, added).copy(title = "Renamed"), fx.owner)
            assertEquals("Renamed", service.graph(filterOf(fx.bp)).nodes.single { it.identifier == added }.title)
            assertEquals(3L, service.builds(), "one generation per revision read")
        } finally {
            TestEntities.remove(added)
            fx.remove()
        }
    }

    @Test
    fun `a committed blueprint or HIERARCHY write rebuilds for the next read`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-bp")
        val hierarchy = unique("swr-h")
        try {
            val service = shared()
            val before = service.errors(filterOf(fx.bp), fx.owner).entities
            assertTrue(before.all { row -> row.findings.none { it.code == "REQUIRED_MISSING" } })
            val bpId = TestBlueprints.rawRows().single { it.identifier == fx.bp && !it.markedAsDeleted }.id
            TestBlueprints.service.update(bpId, blueprintRequest(fx.bp, required = listOf("note")).copy(title = "Now required"))
            val report = service.errors(filterOf(fx.bp), fx.owner)
            val missing = report.entities.filter { row -> row.findings.any { it.code == "REQUIRED_MISSING" } }.map { it.identifier }
            assertEquals(listOf(fx.ids[2]), missing, "the stale row, judged against the new definition")
            assertTrue(report.entities.all { it.blueprintTitle == "Now required" }, "the blueprint's new title, from the new generation")
            assertTrue(service.graph(filterOf(fx.bp)).nodes.all { it.blueprintTitle == "Now required" })
            assertEquals(2L, service.builds())
            TestHierarchies.ensure(hierarchy)
            service.graph(filterOf(fx.bp))
            assertEquals(3L, service.builds(), "a HIERARCHY replace bumps the revision and rebuilds")
            service.leaseNow().use { assertTrue(hierarchy in it.generation.hierarchies) }
        } finally {
            fx.remove()
            TestHierarchies.remove(hierarchy)
        }
    }

    @Test
    fun `a team filter is answered over the shared generation, its ids read and charged like those a q matches`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-team")
        val teams = mutableListOf<String>()
        try {
            val ledger = ReadLedger()
            val service = shared(ledger)
            val team = unique("swr-owner")
            teams += team
            TestEntities.service.create(EntityRequest(SYSTEM_TEAM_BLUEPRINT, team, "T"), fx.owner)
            TestEntities.service.update(fx.entityIds[1], entityRequest(fx.bp, fx.ids[1]).copy(team = JsonPrimitive(team)), fx.owner)
            val owned = EntityGraphFilter(emptyList(), null, team = team)
            val filters = listOf(
                owned, owned.copy(blueprints = listOf(fx.bp)), owned.copy(q = fx.ids[1]), owned.copy(q = fx.ids[0]),
                owned.copy(query = "MATCH (s:`${fx.bp}`) RETURN s"), owned.copy(team = unique("team")),
            )
            for (filter in filters) {
                assertEquals(unshared().graph(filter), service.graph(filter), "graph $filter")
                assertEquals(unshared().errors(filter, fx.owner), service.errors(filter, fx.owner), "errors $filter")
            }
            assertEquals(setOf(team, fx.ids[1]), service.graph(owned).nodes.map { it.identifier }.toSet())
            assertEquals(1L, service.builds(), "every read above shared one generation")
            // The same one row, matched by `q` and by `team`: the same room, the matched id's charge included (pinned for `q` below).
            val byQ = ledger.measure { service.errors(filterOf(fx.bp, q = fx.ids[1]), fx.owner) }
            val byTeam = ledger.measure { service.errors(owned.copy(blueprints = listOf(fx.bp)), fx.owner) }
            assertEquals(byQ, byTeam)
        } finally {
            TestEntities.remove(*teams.toTypedArray())
            fx.remove()
        }
    }

    @Test
    fun `GraphQL and MCP errors answer over the shared generation what the unshared path answers, charging their budget the same`() =
        testApplication {
            usePostgresTestcontainer()
            val fx = fixture("swr-machine")
            try {
                // The note becomes required, so the entity without one has a finding the shared generation keeps (and charges).
                val bpId = TestBlueprints.rawRows().single { it.identifier == fx.bp && !it.markedAsDeleted }.id
                TestBlueprints.service.update(bpId, blueprintRequest(fx.bp, required = listOf("note")))
                val service = shared()
                val twin = unshared()
                service.ontologyErrors(filterOf(fx.bp), OntologyReadBudget())
                assertEquals(1L, service.builds(), "a read with a per-request budget is answered over the shared generation")
                for (filter in listOf(filterOf(), filterOf(fx.bp.uppercase()), filterOf(q = fx.ids[2]), filterOf("no-such-${fx.bp}"))) {
                    val unsharedBudget = OntologyReadBudget()
                    val expected = twin.ontologyErrors(filter, unsharedBudget)
                    val sharedBudget = OntologyReadBudget()
                    val viaGraphql = service.ontologyErrors(filter, sharedBudget)
                    assertEquals(expected, viaGraphql, "report $filter")
                    assertEquals(expected, service.ontologyErrors(filter), "no budget $filter")
                    val charged = assertNotNull(unsharedBudget.lastAttempt).charged
                    assertTrue(charged.first > 0 && charged.second > 0, "the unshared read charged its definitions")
                    assertEquals(charged, assertNotNull(sharedBudget.lastAttempt).charged, "the same charges $filter")
                }
                val missing = twin.ontologyErrors(filterOf(fx.bp)).entities.single { it.identifier == fx.ids[2] }
                assertTrue(missing.findings.any { it.code == "REQUIRED_MISSING" }, "a kept finding is reported and charged")
                assertEquals(1L, service.builds(), "every machine read above shared one generation")
            } finally {
                fx.remove()
            }
        }

    @Test
    fun `GraphQL and MCP errors are refused over the shared generation exactly where the unshared path refuses`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-machine-cap")
        try {
            val service = shared()
            val twin = unshared()
            val filter = filterOf(fx.bp)
            val measured = OntologyReadBudget().also { twin.ontologyErrors(filter, it) }
            val (raw, decoded) = assertNotNull(measured.lastAttempt).charged
            val cases = listOf(raw to decoded, raw - 1 to decoded, raw to decoded - 1)
            for ((rawLimit, decodedLimit) in cases) {
                val refused = rawLimit < raw || decodedLimit < decoded
                for (path in listOf(twin, service)) {
                    val outcome = runCatching { path.ontologyErrors(filter, OntologyReadBudget(rawLimit, decodedLimit)) }
                    assertEquals(refused, outcome.exceptionOrNull() is BadRequestException, "limits $rawLimit/$decodedLimit")
                    if (!refused) outcome.getOrThrow()
                }
            }
            assertEquals(1L, service.builds(), "every budgeted read but a raw refusal was answered over the shared generation")
            // Over the raw limit by the stored definitions alone: refused before any build, on the shared path as on the unshared.
            val fresh = shared()
            assertFailsWith<BadRequestException> { fresh.ontologyErrors(filter, OntologyReadBudget(0, Long.MAX_VALUE)) }
            assertEquals(0L, fresh.builds(), "a raw refusal builds nothing")
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `an Errors read holds 192 bytes a shown row beside the generation and its findings are the generation's`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-errors-room")
        try {
            val ledger = ReadLedger()
            val service = shared(ledger)
            service.graph(filterOf(fx.bp)) // builds
            val room = service.leaseNow().use { lease ->
                val generation = lease.generation
                val shown = assertNotNull(generation.shownRows(filterOf(fx.bp), null))
                assertEquals(3, shown.size)
                generation.scanRoom(shown)
            }
            // The subject phase alone: the check phase (any check-marked saved query anywhere in the shared database) runs before it on a
            // reservation of its own, so `errors()` would measure the larger of the two.
            val peak = ledger.measure {
                service.sharedOrUnshared(
                    ReadWait.NONE, { ErrorInputs() },
                    { generation, inputs, reservation ->
                        service.sharedErrorReport(generation, filterOf(fx.bp), inputs, emptyList(), emptyMap(), reservation, ReadWait.NONE)
                    },
                    { error("the generation leaves room for the report") },
                )
            }
            // The kept findings are the hold's (2.77.0), so the read holds its room and nothing on top.
            assertEquals(room, peak, "the room occupied at once, the findings the generation's")
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `a filtered graph holds its rows and edges beside the generation and a refused one books nothing`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-graph-room")
        try {
            val ledger = ReadLedger()
            val service = shared(ledger)
            val expected = service.graph(filterOf(fx.bp))
            val room = service.leaseNow().use { lease ->
                lease.generation.let { it.graphRoom(assertNotNull(it.shownRows(filterOf(fx.bp), null))) }
            }
            assertEquals(room, ledger.measure { service.graph(filterOf(fx.bp)) })
            val qRoom = service.leaseNow().use { lease ->
                lease.generation.let { it.graphRoom(assertNotNull(it.shownRows(filterOf(fx.bp), setOf(fx.entityIds[1])))) }
            }
            val qPeak = ledger.measure { service.graph(filterOf(fx.bp, q = fx.ids[1])) }
            assertEquals(SHARED_MATCH_ID_BYTES + qRoom, qPeak, "the one id `q` matched, charged as it was read, and the room of its row")
            val free = READ_BUDGET_BYTES - ledger.sharedBytes
            ledger.open().use { sibling ->
                sibling.reserve(free - room + 1)
                val booked = ledger.inFlightBytes
                assertFailsWith<TooManyRequestsException> { service.graph(filterOf(fx.bp)) }
                assertEquals(booked, ledger.inFlightBytes, "the refused read booked nothing and the generation stayed")
            }
            ledger.open().use { sibling ->
                sibling.reserve(free - room)
                assertEquals(expected, service.graph(filterOf(fx.bp)), "exactly its room beside the generation is enough")
            }
            assertEquals(1L, service.builds())
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `a query decodes properties for itself, charges them to the read and leaves the shared bytes alone`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-query-room")
        try {
            val ledger = ReadLedger()
            val service = shared(ledger)
            service.graph(filterOf(fx.bp))
            val held = ledger.sharedBytes
            val (room, overflow) = service.leaseNow().use { lease ->
                val rows = lease.generation.rows.filter { it.blueprint == fx.bp }
                val kept = rows.sumOf { row -> estimatedHeapBytes(JsonObject(row.decodeProperties().filterKeys { it == "note" })) }
                val room = lease.generation.queryRoom(KeptProperties(setOf(fx.bp), 1))
                room.total to maxOf(0L, kept - (room.total - room.transient))
            }
            val query = "MATCH (s:`${fx.bp}`) WHERE s.note = 'note of ${fx.ids[0]}' RETURN s"
            var graph: EntityGraph? = null
            val peak = ledger.measure { graph = service.graph(filterOf(query = query)) }
            assertEquals(listOf(fx.ids[0]), graph?.nodes?.map { it.identifier })
            assertEquals(
                room + overflow, peak,
                "every row's query slot charged at once; the named property draws on its prepay, and overflow past it",
            )
            assertEquals(held, ledger.sharedBytes, "nothing the query decoded was added to the generation")
            service.leaseNow().use { lease ->
                assertTrue(lease.generation.rows.filter { it.blueprint == fx.bp }.all { it.skeleton.document.properties.isEmpty() })
            }
            assertEquals(1L, service.builds())
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `a scope read holds one kibibyte a row and its property reads are overflow for the workspace's lifetime`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-scope-room")
        try {
            val ledger = ReadLedger()
            val service = shared(ledger)
            service.graph(filterOf(fx.bp))
            val room = service.leaseNow().use { it.generation.scopeRoom }
            service.withScopeWorkspace { workspace ->
                assertEquals(room, ledger.inFlightBytes - ledger.sharedBytes)
                val row = workspace.rows.single { it.identifier == fx.ids[0] }
                val full = row.full()
                assertSame(full, row.full(), "memoized on the read's own row")
                assertEquals("note of ${fx.ids[0]}", (full.document.properties["note"] as JsonPrimitive).content)
                assertEquals(
                    room + estimatedHeapBytes(full.document.properties), ledger.inFlightBytes - ledger.sharedBytes,
                    "the room was occupied at admission: a property read is overflow on top of it",
                )
            }
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
            assertEquals(1L, service.builds())
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `queries sharing a scope workspace name their properties first, keep the union once and answer as they do alone`() =
        testApplication {
            usePostgresTestcontainer()
            val owner = TestUsers.seed(uniqueEmail("swr-keep"), "pw")
            val bp = unique("swr-keep")
            val ids = List(3) { unique("keep") }
            val names = listOf("note", "size", "other")
            val schema = BlueprintSchema(properties = names.associateWith { PropertyDefinition(type = "string") })
            TestBlueprints.service.create(blueprintRequest(bp).copy(schema = schema), owner)
            try {
                ids.forEachIndexed { index, id ->
                    val properties = buildJsonObject { put("note", "n$index"); put("other", "o"); if (index > 0) put("size", "s$index") }
                    TestEntities.service.create(entityRequest(bp, id).copy(properties = properties), owner)
                }
                val ledger = ReadLedger()
                val service = shared(ledger)
                val texts = listOf("s.note = 'n0'", "s.size = 's1'", "s.other = 'o'").map { "MATCH (s:`$bp`) WHERE $it RETURN s" }

                // Per query: who is in scope, how many are undetermined, and what the workspace had been charged by then.
                suspend fun run(kept: Int) = service.withScopeWorkspace { workspace ->
                    val room = ledger.inFlightBytes
                    val queries = texts.map { requireValidEntityQuery(it, workspace.schema, QueryUse.SCOPE) }
                    if (kept > 0) workspace.keep(queries.take(kept).map { it.first })
                    queries.map { (query, slots) ->
                        val scope = service.evaluateScope(workspace, query, slots, query.subjectReads())
                        Triple(scope.members.map { it.identifier }, scope.undetermined, ledger.inFlightBytes - room)
                    }
                }
                val alone = run(kept = 0)
                assertEquals(listOf(listOf(ids[0]), listOf(ids[1]), ids), alone.map { it.first })
                assertEquals(listOf(0, 1, 0), alone.map { it.second }, "the first entity has no size")
                assertTrue(alone[0].third in 1 until alone[1].third, "without names each query adds its own property")

                val together = run(kept = 2)
                assertEquals(alone.map { it.first to it.second }, together.map { it.first to it.second })
                assertEquals(together[0].third, together[1].third, "the first query kept what the second reads")
                assertEquals(alone[1].third, together[1].third, "and the two keep the same values either way")
                assertEquals(alone[2].third, together[2].third, "a query whose property was not named reads its own")
                assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
            } finally {
                TestEntities.remove(*ids.toTypedArray())
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `a read that can never fit beside the generation is answered by the unshared path and counts no refusal`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val workspace = SharedWorkspace(ledger, { 0L }, { reservation, ticket ->
            val taken = ticket()
            reservation.reserve(6_000)
            reservation.charge(6_000)
            LoadedWorkspace(1, taken, emptyList(), emptyList(), emptySet())
        })
        val lease = assertNotNull(workspace.lease(1, workspace.ticket(), ReadWait.NONE))
        val hold = lease.generation.hold
        var sharedAttempts = 0
        val answer = leasedOrUnshared(
            ledger, lease, ReadWait(10_000),
            shared = { _: SharedGeneration, reservation ->
                sharedAttempts++
                reservation.reserve(5_000)
                "shared"
            },
            unshared = { reservation ->
                assertEquals(0, hold.leaseCount, "the lease was released before the unshared read began")
                reservation.reserve(5_000)
                assertFalse(hold.isActive, "so the idle generation made way for it")
                "unshared"
            },
        )
        assertEquals("unshared", answer)
        assertEquals(1, sharedAttempts, "an own-request refusal is never waited for")
        assertEquals(0L, ledger.refusals)
        assertEquals(0L, ledger.sharedBytes)
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a shared read waits for room beside the generation and answers once a sibling releases it`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-wait")
        try {
            val ledger = ReadLedger()
            val service = shared(ledger, waitMillis = 10_000)
            val expected = service.graph(filterOf(fx.bp))
            val sibling = ledger.open().apply { reserve(READ_BUDGET_BYTES - ledger.sharedBytes - 1) }
            coroutineScope {
                val waiting = async(Dispatchers.IO) { service.graph(filterOf(fx.bp), ReadWait(10_000)) }
                until { ledger.waited >= 1 }
                assertTrue(ledger.sharedBytes > 0, "the waiting reader's lease keeps the generation")
                sibling.close()
                assertEquals(expected, waiting.await())
            }
            assertEquals(0L, ledger.refusals)
            assertEquals(1L, service.builds())
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `a read holding the old generation keeps it booked across a rollover and frees it on release`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-rollover")
        val added = unique("rolled")
        try {
            val ledger = ReadLedger()
            val service = shared(ledger)
            val old = service.leaseNow()
            old.use {
                val oldBytes = it.generation.hold.bytes
                service.create(entityRequest(fx.bp, added), fx.owner)
                assertEquals(fx.ids + added, service.graph(filterOf(fx.bp)).nodes.map { node -> node.identifier })
                assertEquals(2L, service.builds())
                assertFalse(it.generation.hold.isActive, "retired by the reader that saw the newer revision")
                assertTrue(ledger.sharedBytes > oldBytes, "the old generation stays booked beside the new one while it is leased")
                assertEquals(fx.ids, it.generation.rows.filter { row -> row.blueprint == fx.bp }.map { row -> row.identifier })
            }
            val current = service.leaseNow().use { it.generation.hold.bytes }
            assertEquals(current, ledger.sharedBytes, "released, the old generation is freed")
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
        } finally {
            TestEntities.remove(added)
            fx.remove()
        }
    }

    /** A build held in flight: a sibling takes the whole ledger, so the first reader's build waits for room under the build lock. */
    private suspend fun <T> withBuildInFlight(
        ledger: ReadLedger,
        service: EntityService,
        fx: Fixture,
        block: suspend (CoroutineScope) -> T,
    ): T = coroutineScope {
        val sibling = ledger.open().apply { reserve(READ_BUDGET_BYTES - 1) }
        val builder = async(Dispatchers.IO) { service.graph(filterOf(fx.bp), ReadWait(10_000)) }
        until { ledger.waited >= 1 }
        val answer = try {
            block(this)
        } finally {
            sibling.close()
        }
        assertEquals(fx.ids, builder.await().nodes.map { it.identifier })
        answer
    }

    @Test
    fun `the check phase waits for a build in flight within the request's wait and evaluates once`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-check-wait")
        try {
            val ledger = ReadLedger()
            val service = shared(ledger)
            val workspace = assertNotNull(service.sharedWorkspace)
            val check = ErrorCheck(4_000_000_000u, "swr-check", "MATCH (s:`${fx.bp}`) RETURN s")
            val outcomes = withBuildInFlight(ledger, service, fx) { scope ->
                val checking = scope.async(Dispatchers.IO) { service.evaluateErrorChecks(listOf(check), wait = ReadWait(10_000)) }
                until { workspace.waitingForBuild == 1 }
                checking
            }.await()
            assertEquals(fx.entityIds.toSet(), assertIs<ErrorCheckOutcome.Matched>(outcomes.getValue(check.id)).entityIds)
            assertEquals(1L, service.builds(), "the check phase shared the generation the build in flight published")
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `the check phase without a wait budget reports its checks as not evaluated and stores nothing`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-check-nowait")
        try {
            val ledger = ReadLedger()
            val service = shared(ledger)
            val check = ErrorCheck(4_000_000_001u, "swr-check", "MATCH (s:`${fx.bp}`) RETURN s")
            val set = ErrorCheckSet(listOf(check), TestOntologyRevision.current())
            val cache = ErrorChecksCache(System::nanoTime)
            val refused = withBuildInFlight(ledger, service, fx) { _ ->
                cache.outcomes(set) { service.evaluateErrorChecks(listOf(check)) }
            }
            val diagnostic = assertIs<ErrorCheckOutcome.Refused>(refused.getValue(check.id)).diagnostics.single()
            assertEquals(QueryDiagnosticCodes.CHECK_NOT_EVALUATED, diagnostic.code)
            val evaluated = cache.outcomes(set) { service.evaluateErrorChecks(listOf(check)) }
            assertIs<ErrorCheckOutcome.Matched>(evaluated.getValue(check.id))
            assertEquals(2L, cache.evaluations.get(), "the transient refusal was not stored")
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `a reconcile cycle reads the shared generation and releases its lease when the cycle ends`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-reconcile")
        val key = uniqueRuleKey()
        try {
            val ledger = ReadLedger()
            val service = shared(ledger)
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`${fx.bp}`) RETURN s"), fx.owner)
            val reconciler = ConformanceReconciler(sharedDatabaseForTests(), service, 5000, intervalMillis = 900_000)
            var during = -1L
            reconciler.workspaceFault = { during = ledger.inFlightBytes - ledger.sharedBytes }
            assertEquals(CycleResult.COMPLETED, reconciler.runCycle(setOf(key)))
            assertEquals(3, TestConformance.openRecordCount(key))
            assertEquals(1L, service.builds())
            service.leaseNow().use { lease ->
                assertEquals(lease.generation.scopeRoom, during, "the cycle's room beside the generation")
                assertEquals(1, lease.generation.hold.leaseCount, "the cycle's lease was released")
            }
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
        } finally {
            TestConformance.purge(key)
            fx.remove()
        }
    }

    @Test
    fun `the reconciler's build is refused while a reader waits and the cycle is skipped`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-reconcile-skip")
        val key = uniqueRuleKey()
        try {
            val ledger = ReadLedger()
            val service = shared(ledger)
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`${fx.bp}`) RETURN s"), fx.owner)
            val reconciler = ConformanceReconciler(sharedDatabaseForTests(), service, 5000, intervalMillis = 900_000)
            val sibling = ledger.open().apply { reserve(READ_BUDGET_BYTES / 2) }
            coroutineScope {
                val waiter = async(Dispatchers.IO) { ledger.open().use { it.awaitRoom(READ_BUDGET_BYTES * 3 / 4, 10_000) } }
                until { ledger.hasWaiters }
                assertEquals(CycleResult.SKIPPED, reconciler.runCycle(setOf(key)))
                assertEquals(1L, service.builds(), "the build was attempted")
                assertEquals(0L, ledger.sharedBytes, "and nothing was built")
                sibling.close()
                assertTrue(waiter.await())
            }
            assertEquals(0, TestConformance.openRecordCount(key))
            assertEquals(0L, ledger.refusals, "a background refusal is never counted")
            assertEquals(0L, ledger.inFlightBytes)
        } finally {
            TestConformance.purge(key)
            fx.remove()
        }
    }

    @Test
    fun `a q filter shows over the shared generation exactly the rows the database predicate matches`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("swr-q"), "pw")
        val bp = unique("swr-q")
        val tag = UUID.randomUUID().toString().substring(0, 8)
        val ids = listOf("Żółw_$tag", "snake\\case_$tag", "Plain-$tag")
        val titles = listOf("Żółw 50% Off", "under_score back\\slash", "ZOLW plain")
        TestBlueprints.service.create(blueprintRequest(bp), owner)
        try {
            ids.zip(titles).forEach { (id, title) -> TestEntities.service.create(entityRequest(bp, id).copy(title = title), owner) }
            val sharedService = shared()
            val twin = unshared()
            // Mixed case, LIKE metacharacters, a backslash, diacritics on either side, and a value matching nothing.
            val values = listOf("żÓŁw", "zolw", "50%", "%", "_", "\\", "E\\C", "ł", "%off", "SCORE B", tag.uppercase(), "none-$tag")
            for (q in values) {
                assertEquals(twin.graph(filterOf(bp, q = q)), sharedService.graph(filterOf(bp, q = q)), "graph q=$q")
                assertEquals(twin.errors(filterOf(bp, q = q), owner), sharedService.errors(filterOf(bp, q = q), owner), "errors q=$q")
            }
            assertEquals(listOf(ids[0], ids[2]), sharedService.graph(filterOf(bp, q = "żÓŁw")).nodes.map { it.identifier })
            assertEquals(listOf(ids[0]), sharedService.graph(filterOf(bp, q = "%")).nodes.map { it.identifier })
            assertEquals(listOf(ids[0], ids[1]), sharedService.graph(filterOf(bp, q = "_")).nodes.map { it.identifier })
            assertEquals(listOf(ids[1]), sharedService.graph(filterOf(bp, q = "\\")).nodes.map { it.identifier })
            val everywhere = filterOf(q = tag.uppercase())
            assertEquals(ids, sharedService.graph(everywhere).nodes.map { it.identifier }, "no blueprint filter: the tag is unique")
            assertEquals(twin.graph(everywhere), sharedService.graph(everywhere))
            assertEquals(twin.errors(everywhere, owner), sharedService.errors(everywhere, owner))
            val queried = filterOf(bp, q = "zolw", query = "MATCH (s:`$bp`) WHERE s.note IS NOT NULL RETURN s")
            assertEquals(twin.graph(queried), sharedService.graph(queried))
            assertEquals(listOf(ids[0], ids[2]), sharedService.graph(queried).nodes.map { it.identifier })
            assertEquals(1L, sharedService.builds())
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the filtered graph and Errors bodies are the unshared path's byte for byte`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-bodies")
        try {
            val sharedService = shared()
            val twin = unshared()
            for (filter in listOf(filterOf(fx.bp), filterOf(fx.bp, q = fx.ids[0].uppercase()))) {
                assertContentEquals(twin.graphBody(filter).toByteArray(), sharedService.graphBody(filter).toByteArray(), "graph $filter")
                assertContentEquals(
                    twin.errorsBody(filter, fx.owner).toByteArray(),
                    sharedService.errorsBody(filter, fx.owner).toByteArray(),
                    "errors $filter",
                )
            }
            assertEquals(1L, sharedService.builds())
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `kept findings answer what the unshared path judges, are judged once, and follow a blueprint write`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-findings")
        try {
            val sharedService = shared()
            val twin = unshared()
            suspend fun compare(expectedFindings: Int) {
                for (filter in listOf(filterOf(fx.bp, q = fx.ids[2]), filterOf(fx.bp), filterOf(), filterOf(fx.bp))) {
                    val expected = twin.errors(filter, fx.owner)
                    assertEquals(expected, sharedService.errors(filter, fx.owner), "errors $filter")
                    assertEquals(twin.graph(filter), sharedService.graph(filter), "graph $filter")
                    val errorsBody = sharedService.errorsBody(filter, fx.owner)
                    assertContentEquals(twin.errorsBody(filter, fx.owner).toByteArray(), errorsBody.toByteArray(), "errors body $filter")
                    assertContentEquals(twin.graphBody(filter).toByteArray(), sharedService.graphBody(filter).toByteArray(), "$filter")
                    val third = expected.entities.single { it.identifier == fx.ids[2] }
                    assertEquals(expectedFindings, third.findings.count { it.code == "REQUIRED_MISSING" }, "$third")
                }
                sharedService.leaseNow().use { assertEquals(it.generation.rows.size.toLong(), it.generation.findings.judged.get()) }
            }
            compare(expectedFindings = 0)
            val bpId = TestBlueprints.rawRows().single { it.identifier == fx.bp && !it.markedAsDeleted }.id
            TestBlueprints.service.update(bpId, blueprintRequest(fx.bp, required = listOf("note")))
            compare(expectedFindings = 1)
            assertEquals(2L, sharedService.builds(), "one generation per revision")
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `a query that can never fit beside the generation falls back and only the unshared 400 is counted`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("swr-own"), "pw")
        val bp = unique("swr-own")
        val ids = List(16) { unique("own") }
        val schema = BlueprintSchema(
            properties = mapOf(
                "note" to PropertyDefinition(type = "string"),
                "dense" to PropertyDefinition(type = "array", items = ArrayItems(type = "number")),
            ),
        )
        TestBlueprints.service.create(blueprintRequest(bp).copy(schema = schema), owner)
        try {
            // Long arrays of small numbers weigh about 35 times their stored size once decoded: a query that keeps them needs far more
            // room than any other read of the workspace.
            val dense = buildJsonObject { put("dense", JsonArray(List(DENSE_VALUES) { JsonPrimitive(1) })) }
            ids.forEach { TestEntities.service.create(entityRequest(bp, it).copy(properties = dense), owner) }
            val probe = ReadLedger()
            val (capacity, held) = shared(probe).leaseNow().use { lease ->
                val generation = lease.generation
                // The least capacity that still builds and publishes this generation: its build's peak, or the generation beside the
                // widest read every generation must leave room for.
                val least = maxOf(probe.peak, generation.hold.bytes + generation.widestRoom)
                least to generation.hold.bytes
            }
            assertTrue(held + ids.size * estimatedHeapBytes(dense) > capacity, "the shared query can never fit beside the generation")
            val ledger = ReadLedger(capacity)
            val service = shared(ledger)
            service.leaseNow().close()
            assertEquals(1L, service.builds())
            val refused = assertFailsWith<EntityQueryInvalidException> {
                service.graph(filterOf(query = "MATCH (s) WHERE 'none' IN s.dense RETURN s"), ReadWait(10_000))
            }
            assertEquals(QueryDiagnosticCodes.WORKSPACE_TOO_LARGE, refused.diagnostics.single().code)
            assertEquals(1L, ledger.refusals, "the unshared read's own verdict, once; the shared attempt's refusal is not counted")
            assertEquals(1L, service.builds(), "evicting the generation would not have admitted the unshared read: it stays")
            assertTrue(ledger.sharedBytes > 0)
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    /** Grows [generation]'s hold by adopted bytes until [room] no longer fits beside it (a hold that outgrew a read). */
    private fun ReadLedger.outgrow(generation: SharedGeneration, room: Long) {
        val bytes = READ_BUDGET_BYTES - inFlightBytes - room + 1
        open().use { reservation ->
            reservation.reserve(bytes)
            reservation.charge(bytes)
            assertTrue(generation.hold.adopt(reservation, bytes))
        }
        assertFalse(fitsBeside(generation.hold, room))
    }

    @Test
    fun `a graph and an Errors read the generation leaves no room for are answered by the unshared path with no refusal`() =
        testApplication {
            usePostgresTestcontainer()
            val fx = fixture("swr-outgrown")
            try {
                val ledger = ReadLedger()
                val service = shared(ledger)
                val twin = unshared()
                val generation = service.leaseNow().use { lease ->
                    val shown = assertNotNull(lease.generation.shownRows(filterOf(fx.bp), null))
                    ledger.outgrow(lease.generation, lease.generation.graphRoom(shown))
                    lease.generation
                }
                assertEquals(twin.graph(filterOf(fx.bp)), service.graph(filterOf(fx.bp)))
                assertEquals(0, generation.hold.leaseCount, "the fallback released the lease")
                assertEquals(0L, ledger.refusals)
                assertEquals(ledger.sharedBytes, ledger.inFlightBytes)

                // The Errors report, over the next generation. Any check-marked saved query in the shared database runs its check phase
                // first, which gives a generation it cannot fit beside up: the report then reads unshared from the start. Either way the
                // unshared path answers, and nothing is counted.
                ledger.open().use { it.reserve(READ_BUDGET_BYTES) } // evicts the idle generation, unless the unshared read already did
                assertEquals(0L, ledger.sharedBytes)
                service.leaseNow().use { lease ->
                    val generation = lease.generation
                    ledger.outgrow(generation, generation.scanRoom(assertNotNull(generation.shownRows(filterOf(fx.bp), null))))
                }
                assertEquals(twin.errors(filterOf(fx.bp), fx.owner), service.errors(filterOf(fx.bp), fx.owner))
                assertEquals(0L, ledger.refusals)
                assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
            } finally {
                fx.remove()
            }
        }

    @Test
    fun `a scope read the generation leaves no room for gives it up and reads unshared, the reconciler's included`() =
        testApplication {
            usePostgresTestcontainer()
            val fx = fixture("swr-scope-giveway")
            try {
                val ledger = ReadLedger()
                val service = shared(ledger)
                val generation = service.leaseNow().use { lease ->
                    ledger.outgrow(lease.generation, lease.generation.scopeRoom)
                    lease.generation
                }
                // A background reservation never evicts a hold: without giving the generation up the cycle could not read at all.
                val rows = service.withScopeWorkspace(background = true) { workspace -> workspace.rows.count { it.blueprint == fx.bp } }
                assertEquals(3, rows)
                assertFalse(generation.hold.isActive, "given up")
                assertEquals(0L, ledger.sharedBytes, "idle, it was freed at once")
                assertEquals(0L, ledger.inFlightBytes)
                assertEquals(fx.ids, service.graph(filterOf(fx.bp)).nodes.map { it.identifier })
                assertEquals(1L, service.builds(), "its revision now reads unshared until it moves")
                assertEquals(0L, ledger.refusals)
            } finally {
                fx.remove()
            }
        }

    @Test
    fun `a cancelled shared read waiting for room releases its lease and books nothing`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-cancel-room")
        try {
            val ledger = ReadLedger()
            val service = shared(ledger)
            val generation = service.leaseNow().use { it.generation }
            val sibling = ledger.open().apply { reserve(READ_BUDGET_BYTES - ledger.sharedBytes - 1) }
            try {
                coroutineScope {
                    val waiting = async(Dispatchers.IO) { service.graph(filterOf(fx.bp), ReadWait(10_000)) }
                    until { ledger.waited >= 1 }
                    assertEquals(1, generation.hold.leaseCount, "the waiting reader keeps its lease")
                    waiting.cancelAndJoin()
                }
            } finally {
                sibling.close()
            }
            assertEquals(0, generation.hold.leaseCount)
            assertFalse(ledger.hasWaiters)
            assertTrue(generation.hold.isActive)
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
            assertEquals(0L, ledger.refusals, "a cancelled read is not a refusal")
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `a cancelled shared read waiting for the build lock leaves the queue and holds no lease`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-cancel-build")
        try {
            val ledger = ReadLedger()
            val service = shared(ledger)
            val workspace = assertNotNull(service.sharedWorkspace)
            withBuildInFlight(ledger, service, fx) { scope ->
                val waiting = scope.async(Dispatchers.IO) { service.graph(filterOf(fx.bp), ReadWait(10_000)) }
                until { workspace.waitingForBuild == 1 }
                waiting.cancelAndJoin()
                assertEquals(0, workspace.waitingForBuild)
            }
            service.leaseNow().use { lease -> assertEquals(1, lease.generation.hold.leaseCount, "this lease alone") }
            assertEquals(1L, service.builds())
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `a query that misses its budget on the shared path answers its 400 and releases its lease`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("swr-deadline")
        try {
            val ledger = ReadLedger()
            // A clock that stands still until the query runs, then moves a second a reading: the evaluation misses its deadline.
            val now = AtomicLong(0)
            val stepping = AtomicBoolean(false)
            val clock = { if (stepping.get()) now.addAndGet(1_000_000_000) else now.get() }
            val service = TestEntities.tunedService(readLedger = ledger, queryClock = clock, sharedWorkspace = true)
            val generation = service.leaseNow().use { it.generation }
            stepping.set(true)
            val refused = try {
                assertFailsWith<EntityQueryInvalidException> { service.graph(filterOf(query = "MATCH (s:`${fx.bp}`) RETURN s")) }
            } finally {
                stepping.set(false)
            }
            assertEquals(QueryDiagnosticCodes.DEADLINE_EXCEEDED, refused.diagnostics.single().code)
            assertEquals(0, generation.hold.leaseCount)
            assertTrue(generation.hold.isActive)
            assertEquals(1L, service.builds())
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `the check results' lock is taken within the request's wait and a request that misses it evaluates nothing`() =
        runBlocking<Unit> {
            val cache = ErrorChecksCache(System::nanoTime)
            val check = ErrorCheck(1u, "swr-lock", "MATCH (s) RETURN s")
            val set = ErrorCheckSet(listOf(check), 1)
            val gate = CompletableDeferred<Unit>()
            val first = async {
                cache.outcomes(set, ReadWait(10_000)) {
                    gate.await()
                    mapOf(check.id to ErrorCheckOutcome.Matched(setOf(7u)))
                }
            }
            until { cache.evaluations.get() == 1L }
            for (wait in listOf(ReadWait(50), ReadWait.NONE)) {
                val missed = cache.outcomes(set, wait) { error("never evaluated while the lock is held") }
                val diagnostic = assertIs<ErrorCheckOutcome.Refused>(missed.getValue(check.id)).diagnostics.single()
                assertEquals(QueryDiagnosticCodes.CHECK_NOT_EVALUATED, diagnostic.code)
            }
            gate.complete(Unit)
            assertIs<ErrorCheckOutcome.Matched>(first.await().getValue(check.id))
            val cached = cache.outcomes(set, ReadWait.NONE) { error("stored by the first evaluation") }
            assertEquals(setOf(7u), assertIs<ErrorCheckOutcome.Matched>(cached.getValue(check.id)).entityIds)
            assertEquals(1L, cache.evaluations.get(), "the requests that missed the lock evaluated nothing and stored nothing")
        }

    @Test
    fun `with the switch off nothing is built and no bytes are shared`() = testApplication {
        lateinit var app: Application
        configureApp()
        application { app = this }
        startApplication()
        TestRefTargets.ensure()
        assertNull(app.attributes[EntityServiceKey].sharedWorkspace, "the suite's default")
        val fx = fixture("swr-off")
        try {
            val ledger = ReadLedger()
            val service = TestEntities.tunedService(readLedger = ledger)
            assertNull(service.sharedWorkspace)
            service.graph(filterOf(fx.bp))
            service.errors(filterOf(fx.bp), fx.owner)
            service.evaluateScopeText("MATCH (s:`${fx.bp}`) RETURN s")
            assertEquals(0L, ledger.sharedBytes)
            assertEquals(0L, ledger.inFlightBytes)
            assertTrue(ledger.peak > 0, "the reads did use the ledger")
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `the narrowed-reads switch reaches the attributed service, on by default`() {
        testApplication {
            lateinit var app: Application
            configureApp()
            application { app = this }
            startApplication()
            assertTrue(app.attributes[EntityServiceKey].narrowReads.enabled, "2.60.0 default")
        }
        testApplication {
            lateinit var app: Application
            configureApp("entityRead.narrowReads" to "false")
            application { app = this }
            startApplication()
            assertEquals(false, app.attributes[EntityServiceKey].narrowReads.enabled, "ENTITY_NARROW_READS=false is the 2.59.0 read")
        }
    }

    @Test
    fun `a malformed narrowed-reads switch value refuses to start`() {
        for (value in listOf("yes", "1", "")) {
            testApplication {
                configureApp("entityRead.narrowReads" to value)
                assertStartupFails("entityRead.narrowReads") { startApplication() }
            }
        }
        testApplication {
            configureApp("entityRead.narrowReads" to "TRUE")
            startApplication()
        }
    }

    @Test
    fun `with the switch on the routes answer through the generation and the ledger reports shared bytes`() = testApplication {
        lateinit var app: Application
        configureApp("entityRead.sharedWorkspace" to "true")
        application { app = this }
        startApplication()
        TestRefTargets.ensure()
        val fx = fixture("swr-on")
        try {
            val service = app.attributes[EntityServiceKey]
            assertNotNull(service.sharedWorkspace)
            val client = seededClient("swr-on", UserRole.USER)
            val graph = client.get("/api/v1/entities/graph?blueprint=${fx.bp}")
            assertEquals(HttpStatusCode.OK, graph.status)
            assertEquals(fx.ids, graph.body<EntityGraph>().nodes.map { it.identifier })
            val errors = client.get("/api/v1/entities/errors?blueprint=${fx.bp}")
            assertEquals(HttpStatusCode.OK, errors.status)
            assertEquals(3, errors.body<EntityErrorsReport>().checkedEntities)
            assertEquals(1L, service.builds())
            val ledger = app.attributes[ReadLedgerKey]
            assertTrue(ledger.sharedBytes > 0)
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes, "only the generation stays booked between requests")
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `a malformed switch value refuses to start`() {
        for (value in listOf("yes", "1", "")) {
            testApplication {
                configureApp("entityRead.sharedWorkspace" to value)
                assertStartupFails("entityRead.sharedWorkspace") { startApplication() }
            }
        }
        testApplication {
            configureApp("entityRead.sharedWorkspace" to "TRUE")
            startApplication()
        }
    }

    private companion object {
        const val DENSE_VALUES = 8_000
    }
}
