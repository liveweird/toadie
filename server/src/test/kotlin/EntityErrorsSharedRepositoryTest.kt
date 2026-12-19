package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.conformance.ConformanceOverrides
import ch.nokillswit.conformance.ConformanceOverridesKey
import ch.nokillswit.conformance.SharedRepositories
import ch.nokillswit.conformance.SharedRepositoryGroup
import ch.nokillswit.conformance.loadSharedRepositories
import ch.nokillswit.conformance.refreshRepositoryIndex
import ch.nokillswit.entities.CHECK_MATCHED
import ch.nokillswit.entities.CalculationVerdict
import ch.nokillswit.entities.EntityErrorEntitySubject
import ch.nokillswit.entities.EntityErrorRow
import ch.nokillswit.entities.EntityErrorSubjects
import ch.nokillswit.entities.EntityErrorsReport
import ch.nokillswit.entities.EntityFinding
import ch.nokillswit.entities.EntityGraphFilter
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.ErrorConformance
import ch.nokillswit.entities.ErrorCheck
import ch.nokillswit.entities.ErrorCheckOutcome
import ch.nokillswit.entities.ErrorInputs
import ch.nokillswit.entities.REPOSITORY_SHARED
import ch.nokillswit.entities.SOURCE_MISSING
import ch.nokillswit.entities.SharedRepositoryHolder
import ch.nokillswit.entities.SharedRepositoryRef
import ch.nokillswit.entities.entityErrorsReport
import ch.nokillswit.entities.errors
import ch.nokillswit.entities.errorsBody
import ch.nokillswit.entities.errorsResponseEstimate
import ch.nokillswit.entities.ontologyErrors
import ch.nokillswit.entities.estimatedFindingsBytes
import ch.nokillswit.entities.repositoryShared
import ch.nokillswit.entities.repositorySharedFinding
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `REPOSITORY_SHARED` (2.68.0): a canonical repository address held by more than one active entity is a report-only finding on EVERY
 * holder's row of the Port Errors report, read from the repository index (`conformance_repositories`) only while conformance is on.
 * The index is global across the suite, so every test mints unique addresses and blueprints and reads the report through a
 * `blueprint` filter naming its own blueprints (sharing itself stays workspace-wide, which is also pinned).
 */
class EntityErrorsSharedRepositoryTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private val on = ErrorConformance("repository")

    private fun blueprint(id: String) = BlueprintRequest(
        identifier = id,
        title = "T",
        schema = BlueprintSchema(properties = mapOf("repository" to PropertyDefinition(type = "string"))),
        ownership = OwnershipDefinition(type = "Direct"),
    )

    private fun entity(bp: String, id: String, repository: JsonElement?) = EntityRequest(
        blueprint = bp,
        identifier = id,
        title = "Title $id",
        properties = buildJsonObject { if (repository != null) put("repository", repository) },
        sourceUrl = "https://example.com/entities/$id.json",
    )

    private suspend fun HttpClient.createBlueprint(id: String) =
        assertEquals(HttpStatusCode.Created, postJson("/api/v1/blueprints", blueprint(id)).status)

    private suspend fun HttpClient.create(bp: String, id: String, repository: String?): UInt =
        postJson("/api/v1/entities", entity(bp, id, repository?.let { JsonPrimitive(it) }))
            .also { assertEquals(HttpStatusCode.Created, it.status) }.body<EntityResponse>().id

    private suspend fun refresh() = refreshRepositoryIndex(sharedDatabaseForTests(), TestEntities.service, "repository")

    private fun filter(vararg bps: String, q: String? = null) = EntityGraphFilter(bps.toList(), q = q)

    /** The report on the plain path AND on the shared-workspace path; they must answer identically. */
    private suspend fun bothPaths(f: EntityGraphFilter, owner: UInt, conformance: ErrorConformance? = on): EntityErrorsReport {
        val plain = TestEntities.tunedService(sharedWorkspace = false).errors(f, owner, conformance)
        val shared = TestEntities.tunedService(sharedWorkspace = true).errors(f, owner, conformance)
        assertEquals(plain, shared, "ENTITY_SHARED_WORKSPACE true and false answer the same for $f")
        return plain
    }

    private fun EntityErrorsReport.sharedFinding(identifier: String): EntityFinding? =
        entities.singleOrNull { it.identifier == identifier }?.findings?.singleOrNull { it.code == REPOSITORY_SHARED }

    private fun EntityErrorsReport.sharedRef(identifier: String): SharedRepositoryRef? =
        entities.singleOrNull { it.identifier == identifier }?.sharedRepository

    private fun EntityErrorsReport.sharedRows(): List<EntityErrorRow> =
        entities.filter { row -> row.findings.any { it.code == REPOSITORY_SHARED } }

    @Test
    fun `an ssh and an https spelling of one address are both reported and each names the other`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("esr-two", UserRole.ADMIN)
        val owner = TestUsers.seed(uniqueEmail("esr-two-owner"), "pw")
        val bp = unique("bp-esr-two")
        val a = unique("ent-esr-a")
        val b = unique("ent-esr-b")
        val lonely = unique("ent-esr-c")
        val none = unique("ent-esr-d")
        val tag = unique("acme")
        try {
            admin.createBlueprint(bp)
            val first = admin.create(bp, a, "git@GitHub.com:$tag/mono.git")
            val second = admin.create(bp, b, "https://github.com/$tag/mono")
            admin.create(bp, lonely, "https://github.com/$tag/elsewhere")
            admin.create(bp, none, null)
            refresh()

            val report = bothPaths(filter(bp), owner)
            val address = "https://github.com/$tag/mono"
            val findingA = assertNotNull(report.sharedFinding(a))
            val findingB = assertNotNull(report.sharedFinding(b))
            assertEquals("properties.repository", findingA.field)
            assertTrue(findingA.message.contains(address), findingA.message)
            assertTrue(findingA.message.contains("$bp/$b") && !findingA.message.contains("$bp/$a"), findingA.message)
            assertTrue(findingB.message.contains("$bp/$a") && !findingB.message.contains("$bp/$b"), findingB.message)
            assertTrue(
                findingA.message.contains("cannot tell them apart; it can name the entity by identifier instead"),
                findingA.message,
            )
            assertFalse(findingA.message.contains("more"), "two holders have no 'and N more': ${findingA.message}")
            assertEquals(setOf(a, b), report.sharedRows().map { it.identifier }.toSet(), "only the holders")
            // Two holders: the structured member names the one other holder, no "more", and the lonely entity carries none.
            val refA = assertNotNull(report.sharedRef(a))
            assertEquals(address, refA.repository)
            assertEquals(listOf("$bp/$b"), refA.others.map { "${it.blueprint}/${it.identifier}" })
            assertEquals(0, refA.more)
            assertEquals(listOf(second), refA.others.map { it.id }, "the link target is the other holder's id")
            assertEquals(listOf("$bp/$a"), assertNotNull(report.sharedRef(b)).others.map { "${it.blueprint}/${it.identifier}" })
            assertTrue(report.entities.filter { it.identifier !in setOf(a, b) }.all { it.sharedRepository == null })
            assertEquals(4, report.checkedEntities)

            // Report-only: the entity itself reads clean and a third save of the same address is accepted.
            assertTrue(admin.get("/api/v1/entities/$first").body<EntityResponse>().findings.isEmpty())
            admin.create(bp, unique("ent-esr-e"), "ssh://git@github.com/$tag/mono.git")
        } finally {
            TestEntities.remove(a, b, lonely, none)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `three holders name the other two sorted, five name three and then and 1 more`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("esr-many", UserRole.ADMIN)
        val owner = TestUsers.seed(uniqueEmail("esr-many-owner"), "pw")
        val bp = unique("bp-esr-many")
        val prefix = unique("ent-esr")
        val ids = listOf("a", "b", "c", "d", "e").map { "$prefix-$it" }
        val tag = unique("acme")
        try {
            admin.createBlueprint(bp)
            // Created out of order: the names are sorted by identifier, never by creation.
            val shuffled = listOf(3, 0, 4, 1, 2)
            shuffled.take(3).forEach { admin.create(bp, ids[it], "https://github.com/$tag/mono") }
            refresh()
            val three = bothPaths(filter(bp), owner)
            val threeHolders = shuffled.take(3).sorted().map { ids[it] }
            threeHolders.forEach { holder ->
                val others = threeHolders.filter { it != holder }.joinToString(", ") { "$bp/$it" }
                assertTrue(
                    assertNotNull(three.sharedFinding(holder)).message.contains("is also held by $others."),
                    three.sharedFinding(holder)?.message,
                )
                val ref = assertNotNull(three.sharedRef(holder))
                assertEquals(threeHolders.filter { it != holder }, ref.others.map { it.identifier }, "sorted, never itself")
                assertEquals(0, ref.more)
            }

            shuffled.drop(3).forEach { admin.create(bp, ids[it], "https://github.com/$tag/mono") }
            refresh()
            val five = bothPaths(filter(bp), owner)
            assertEquals(5, five.sharedRows().size)
            // a b c d e: a names b c d and 1 more; d is inside the first four and still names three others; e is not named at all.
            val expected = mapOf(
                0 to "$bp/${ids[1]}, $bp/${ids[2]}, $bp/${ids[3]} and 1 more",
                1 to "$bp/${ids[0]}, $bp/${ids[2]}, $bp/${ids[3]} and 1 more",
                2 to "$bp/${ids[0]}, $bp/${ids[1]}, $bp/${ids[3]} and 1 more",
                3 to "$bp/${ids[0]}, $bp/${ids[1]}, $bp/${ids[2]} and 1 more",
                4 to "$bp/${ids[0]}, $bp/${ids[1]}, $bp/${ids[2]} and 1 more",
            )
            expected.forEach { (index, names) ->
                val message = assertNotNull(five.sharedFinding(ids[index])).message
                assertTrue(message.contains("is also held by $names."), "holder ${ids[index]}: $message")
            }
            // The structured member says the same: three others at most, and the count beyond them.
            val named = mapOf(0 to listOf(1, 2, 3), 1 to listOf(0, 2, 3), 2 to listOf(0, 1, 3), 3 to listOf(0, 1, 2), 4 to listOf(0, 1, 2))
            named.forEach { (index, others) ->
                val ref = assertNotNull(five.sharedRef(ids[index]))
                assertEquals(others.map { ids[it] }, ref.others.map { it.identifier }, "holder ${ids[index]}")
                assertEquals(1, ref.more, "five holders: four others, three named, one more")
                assertTrue(ref.others.all { it.blueprint == bp })
            }
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a deleted holder stops counting at once and the last remaining holder is no longer shared`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("esr-del", UserRole.ADMIN)
        val owner = TestUsers.seed(uniqueEmail("esr-del-owner"), "pw")
        val bp = unique("bp-esr-del")
        val ids = List(3) { unique("ent-esr-$it") }.sorted()
        val tag = unique("acme")
        try {
            admin.createBlueprint(bp)
            ids.forEach { admin.create(bp, it, "https://github.com/$tag/mono") }
            refresh()
            assertEquals(3, bothPaths(filter(bp), owner).sharedRows().size)

            // The index still holds the deleted entity's row until the next reconcile, but the read joins ACTIVE entities.
            TestEntities.remove(ids[1])
            val two = bothPaths(filter(bp), owner)
            assertEquals(listOf(ids[0], ids[2]), two.sharedRows().map { it.identifier }.sorted())
            val message = assertNotNull(two.sharedFinding(ids[0])).message
            assertTrue(message.contains("is also held by $bp/${ids[2]}.") && !message.contains(ids[1]), message)

            TestEntities.remove(ids[2])
            assertEquals(emptyList(), bothPaths(filter(bp), owner).sharedRows(), "one holder left: nothing is shared")
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the finding follows the index, so an edit shows after the next reconcile`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("esr-lag", UserRole.ADMIN)
        val owner = TestUsers.seed(uniqueEmail("esr-lag-owner"), "pw")
        val bp = unique("bp-esr-lag")
        val a = unique("ent-esr-a")
        val b = unique("ent-esr-b")
        val tag = unique("acme")
        try {
            admin.createBlueprint(bp)
            val idA = admin.create(bp, a, "https://github.com/$tag/mono")
            admin.create(bp, b, "https://github.com/$tag/mono")
            refresh()
            assertEquals(2, bothPaths(filter(bp), owner).sharedRows().size)

            val moved = admin.putJson("/api/v1/entities/$idA", entity(bp, a, JsonPrimitive("https://github.com/$tag/moved")))
            assertEquals(HttpStatusCode.NoContent, moved.status)
            assertEquals(2, bothPaths(filter(bp), owner).sharedRows().size, "the index is as fresh as the last reconcile")
            refresh()
            assertEquals(emptyList(), bothPaths(filter(bp), owner).sharedRows())
        } finally {
            TestEntities.remove(a, b)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `conformance off reads and reports nothing`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("esr-off", UserRole.ADMIN)
        val owner = TestUsers.seed(uniqueEmail("esr-off-owner"), "pw")
        val bp = unique("bp-esr-off")
        val a = unique("ent-esr-a")
        val b = unique("ent-esr-b")
        val tag = unique("acme")
        try {
            admin.createBlueprint(bp)
            admin.create(bp, a, "https://github.com/$tag/mono")
            admin.create(bp, b, "https://github.com/$tag/mono")
            refresh()

            assertEquals(emptyList(), bothPaths(filter(bp), owner, conformance = null).sharedRows())
            // The default test app has conformance disabled: the route passes null, so the REST body carries no such finding.
            val body = admin.get("/api/v1/entities/errors?blueprint=$bp").bodyAsText()
            assertFalse(body.contains(REPOSITORY_SHARED) || body.contains("sharedRepository"), body)
            // The ontology-only shape (what GraphQL and MCP list) never carries the member, even for an address two entities share.
            val ontology = TestEntities.tunedService().ontologyErrors(filter(bp))
            assertTrue(ontology.entities.all { it.sharedRepository == null && it.findings.none { f -> f.code == REPOSITORY_SHARED } })
            val sdl = checkNotNull(javaClass.getResource("/graphql/schema.graphqls")).readText()
            assertFalse(sdl.contains("sharedRepository") || sdl.contains(REPOSITORY_SHARED), "the GraphQL schema is unchanged")
        } finally {
            TestEntities.remove(a, b)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the route reports it while conformance is enabled, under the configured property name`() = testApplication {
        configureApp("conformance.enabled" to "true")
        // The reconciler's loop stays parked: only this test's own refresh writes the index.
        application { attributes.put(ConformanceOverridesKey, ConformanceOverrides(firstCycleDelayMillis = 3_600_000L)) }
        startApplication()
        TestRefTargets.ensure()
        val admin = seededClient("esr-route", UserRole.ADMIN)
        val bp = unique("bp-esr-route")
        val a = unique("ent-esr-a")
        val b = unique("ent-esr-b")
        val tag = unique("acme")
        try {
            admin.createBlueprint(bp)
            admin.create(bp, a, "https://github.com/$tag/mono")
            admin.create(bp, b, "git@github.com:$tag/mono")
            refresh()

            val report = admin.get("/api/v1/entities/errors?blueprint=$bp").body<EntityErrorsReport>()
            assertEquals(setOf(a, b), report.sharedRows().map { it.identifier }.toSet())
            assertEquals("properties.repository", report.sharedFinding(a)?.field)
            assertTrue(report.sharedFinding(a)?.message?.contains("$bp/$b") == true)
            assertEquals(listOf(b), report.sharedRef(a)?.others?.map { it.identifier })
            val raw = admin.get("/api/v1/entities/errors?blueprint=$bp").bodyAsText()
            assertTrue(raw.contains("\"sharedRepository\":{\"repository\":\"https://github.com/$tag/mono\""), raw)
        } finally {
            TestEntities.remove(a, b)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a filter hides rows but sharing and the other holders' names stay workspace-wide`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("esr-filter", UserRole.ADMIN)
        val owner = TestUsers.seed(uniqueEmail("esr-filter-owner"), "pw")
        val bpA = unique("bp-esr-fa")
        val bpB = unique("bp-esr-fb")
        val a = unique("ent-esr-a")
        val b = unique("ent-esr-b")
        val tag = unique("acme")
        try {
            admin.createBlueprint(bpA)
            admin.createBlueprint(bpB)
            admin.create(bpA, a, "https://github.com/$tag/mono")
            admin.create(bpB, b, "https://github.com/$tag/mono")
            refresh()

            val onlyA = bothPaths(filter(bpA), owner)
            assertEquals(listOf(a), onlyA.sharedRows().map { it.identifier }, "the filtered-out holder has no row here")
            assertTrue(assertNotNull(onlyA.sharedFinding(a)).message.contains("$bpB/$b"), "but it is still named")

            val byText = bothPaths(filter(bpA, bpB, q = a), owner)
            assertEquals(listOf(a), byText.sharedRows().map { it.identifier })
            assertTrue(assertNotNull(byText.sharedFinding(a)).message.contains("$bpB/$b"))

            assertEquals(setOf(a, b), bothPaths(filter(bpA, bpB), owner).sharedRows().map { it.identifier }.toSet())
        } finally {
            TestEntities.remove(a, b)
            TestBlueprints.remove(bpA, bpB)
        }
    }

    @Test
    fun `the encoded response body carries the finding and equals the report`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("esr-body", UserRole.ADMIN)
        val owner = TestUsers.seed(uniqueEmail("esr-body-owner"), "pw")
        val bp = unique("bp-esr-body")
        val a = unique("ent-esr-a")
        val b = unique("ent-esr-b")
        val tag = unique("acme")
        try {
            admin.createBlueprint(bp)
            admin.create(bp, a, "https://github.com/$tag/mono")
            admin.create(bp, b, "https://github.com/$tag/mono")
            refresh()
            val f = filter(bp)
            val body = TestEntities.tunedService().errorsBody(f, owner, on).toByteArray().decodeToString()
            assertTrue(body.contains(REPOSITORY_SHARED) && body.contains("properties.repository"), body)
            val sharedBody = TestEntities.tunedService(sharedWorkspace = true).errorsBody(f, owner, on).toByteArray().decodeToString()
            assertEquals(body, sharedBody)
        } finally {
            TestEntities.remove(a, b)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the shared-address read is bounded by its own groups and names at most four holders of a group`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("esr-load", UserRole.ADMIN)
        val bp = unique("bp-esr-load")
        val ids = List(6) { unique("ent-esr-$it") }.sorted()
        val tag = unique("acme")
        try {
            admin.createBlueprint(bp)
            val created = ids.map { admin.create(bp, it, "https://github.com/$tag/mono") }
            refresh()
            val shared = suspendTransaction(sharedDatabaseForTests()) { loadSharedRepositories() }
            val group = assertNotNull(shared.groupByEntity[created[0]])
            assertEquals(6, group.holders)
            val names = group.named.map { "${it.blueprint}/${it.identifier}" }
            assertEquals(ids.take(4).map { "$bp/$it" }, names, "the first four by blueprint/identifier")
            assertTrue(created.all { shared.groupByEntity[it] === group }, "one group object serves every holder")
            assertTrue(shared.estimatedBytes("repository") > 0)
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the shared groups are booked against the reservation and a read that cannot afford them is refused`() {
        val group = SharedRepositoryGroup(
            "https://github.com/acme/mono", 2,
            mutableListOf(SharedRepositoryHolder(1u, "svc", "a"), SharedRepositoryHolder(2u, "svc", "b")),
        )
        val shared = SharedRepositories(mapOf(1u to group, 2u to group))
        val inputs = ErrorInputs(repositoryProperty = "repository", sharedRepositories = shared)
        val room = ReadLedger(capacity = 10L * 1024 * 1024)
        room.open().use { reservation ->
            val estimate = inputs.sharedRepositories.estimatedBytes("repository")
            reservation.reserve(estimate)
            inputs.charge(reservation)
            assertEquals(estimate, reservation.charged)
        }
        ReadLedger(capacity = 16).open().use { reservation ->
            assertFailsWith<ReadBudgetExceeded> { inputs.charge(reservation) }
        }
        // Nothing to book while conformance is off: the empty inputs never touch the ledger.
        ReadLedger(capacity = 1).open().use { ErrorInputs().charge(it) }
    }

    @Test
    fun `the message is built from the group of the entity, never names itself and is absent without the property or the entity`() {
        val holders = listOf("a", "b", "c", "d", "e").mapIndexed { i, name -> SharedRepositoryHolder((i + 1).toUInt(), "bp", name) }
        val group = SharedRepositoryGroup("https://github.com/acme/mono", 5, holders.take(4).toMutableList())
        val shared = SharedRepositories(holders.associate { it.id to group })
        assertNull(repositorySharedFinding(99u, "repository", shared), "an entity outside the shared set")
        assertNull(repositorySharedFinding(1u, null, shared), "conformance off")
        assertNull(repositorySharedFinding(1u, "repository", SharedRepositories.NONE))
        val first = assertNotNull(repositorySharedFinding(1u, "repo_url", shared))
        assertEquals(REPOSITORY_SHARED, first.code)
        assertEquals("properties.repo_url", first.field)
        assertTrue(first.message.contains("is also held by bp/b, bp/c, bp/d and 1 more."), first.message)
        val fifth = assertNotNull(repositorySharedFinding(5u, "repository", shared))
        assertTrue(fifth.message.contains("is also held by bp/a, bp/b, bp/c and 1 more."), fifth.message)
        assertFalse(first.message.contains("bp/a"), "never names itself")
        assertFalse(listOf("mistake", "wrong", "duplicate").any { first.message.contains(it) }, "sharing is not called a mistake")
    }

    @Test
    fun `holders outside the named four share one message instance, and the booked estimate covers every finding the report builds`() {
        val address = "https://github.com/" + "a".repeat(480)
        val holders = (1..40).map { SharedRepositoryHolder(it.toUInt(), "bp", "entity-$it") }
        val group = SharedRepositoryGroup(address, holders.size, holders.take(4).toMutableList())
        val shared = SharedRepositories(holders.associate { it.id to group })
        val findings = holders.map { assertNotNull(repositorySharedFinding(it.id, "repository", shared)) }
        assertSame(findings[5], findings[39], "the holders outside the named four are told the same text: one instance")
        assertTrue(findings[0].message != findings[5].message && findings[0].message != findings[1].message, "a named holder skips itself")
        val built = findings.sumOf { estimatedFindingsBytes(listOf(it)) - estimatedFindingsBytes(emptyList()) }
        assertTrue(shared.estimatedBytes("repository") >= built, "booked ${shared.estimatedBytes("repository")} < built $built")
        // The structured member rides the same one instance for the outsiders and never names the holder itself.
        val entries = holders.map { assertNotNull(repositoryShared(it.id, "repository", shared)) }
        assertSame(entries[5].ref, entries[39].ref, "the outsiders share one structured member")
        assertSame(entries[5].finding, findings[5], "and the finding is the same instance as the one built before")
        assertEquals(address, entries[5].ref.repository)
        assertEquals(listOf(1u, 2u, 3u), entries[5].ref.others.map { it.id })
        assertEquals(36, entries[5].ref.more)
        assertEquals(listOf(2u, 3u, 4u), entries[0].ref.others.map { it.id }, "a named holder skips itself")
        assertEquals(36, entries[0].ref.more)
        // The booked estimate covers the member of every row, and the response estimate counts it row by row.
        val rows = holders.mapIndexed { i, h ->
            EntityErrorRow(h.id, 1u, "bp", "BP", h.identifier, "T", emptyList(), listOf(findings[i]), entries[i].ref)
        }
        val withRefs = EntityErrorsReport(entities = rows, checkedEntities = rows.size, checkedBlueprints = 0, checkedSavedQueries = 0)
        val withoutRefs = withRefs.copy(entities = rows.map { it.copy(sharedRepository = null) })
        val refBytes = errorsResponseEstimate(withRefs) - errorsResponseEstimate(withoutRefs)
        assertTrue(refBytes >= 40 * 2L * address.length, "the response estimate counts the address of every row: $refBytes")
        // The property name is part of the field of every finding.
        assertTrue(shared.estimatedBytes("a".repeat(100)) > shared.estimatedBytes("r"))
    }

    @Test
    fun `within a row the finding comes after the entity's own, SOURCE_MISSING, before CHECK_MATCHED`() {
        val definition = BlueprintDefinition()
        val subject = EntityErrorEntitySubject(
            1u, 1u, "bp", "BP", "e1", "E1", emptyList(),
            listOf(EntityFinding("REQUIRED_MISSING", "properties.x", "m")), sourceUrl = null,
        )
        val named = mutableListOf(SharedRepositoryHolder(1u, "bp", "e1"), SharedRepositoryHolder(2u, "bp", "e2"))
        val group = SharedRepositoryGroup("https://github.com/acme/mono", 2, named)
        val check = ErrorCheck(10u, "A check", "MATCH (a) RETURN a")
        val subjects = EntityErrorSubjects(
            entities = listOf(subject),
            blueprintCandidates = emptyList(),
            definitionsByIdentifier = mapOf("bp" to definition),
            savedQueries = emptyList(),
            querySchema = null,
            checks = listOf(check),
            checkOutcomes = mapOf(10u to ErrorCheckOutcome.Matched(setOf(1u))),
            repositoryProperty = "repository",
            sharedRepositories = SharedRepositories(mapOf(1u to group, 2u to group)),
        )
        val report = entityErrorsReport(subjects) { _, _ -> CalculationVerdict.Ok }
        assertEquals(
            listOf("REQUIRED_MISSING", SOURCE_MISSING, REPOSITORY_SHARED, CHECK_MATCHED),
            report.entities.single().findings.map { it.code },
        )
        assertEquals(listOf("bp/e2"), report.entities.single().sharedRepository?.others?.map { "${it.blueprint}/${it.identifier}" })
    }

    /** The report on a private ledger and that ledger's peak, which with `errors` (the DTO seam) is the admission plus what was charged. */
    private suspend fun peakOf(
        sharedWorkspace: Boolean,
        conformance: ErrorConformance?,
        f: EntityGraphFilter,
        owner: UInt,
    ): Pair<Long, EntityErrorsReport> {
        val probe = ReadLedger()
        val report = TestEntities.tunedService(readLedger = probe, sharedWorkspace = sharedWorkspace).errors(f, owner, conformance)
        return probe.peak to report
    }

    @Test
    fun `both charge call sites book the shared groups before any finding is built`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("esr-peak", UserRole.ADMIN)
        val owner = TestUsers.seed(uniqueEmail("esr-peak-owner"), "pw")
        val bp = unique("bp-esr-peak")
        val ids = List(8) { unique("ent-esr-$it") }
        // A short address: the booking is mostly fixed text, so it outgrows the prepaid pool of a small document.
        val address = "https://github.com/${unique("acme")}/m"
        try {
            admin.createBlueprint(bp)
            ids.forEach { admin.create(bp, it, address) }
            refresh()
            val f = filter(bp)
            for (sharedWorkspace in listOf(false, true)) {
                val (without, off) = peakOf(sharedWorkspace, null, f, owner)
                val (with, reported) = peakOf(sharedWorkspace, on, f, owner)
                assertEquals(0, off.sharedRows().size)
                assertEquals(8, reported.sharedRows().size)
                assertTrue(with > without, "sharedWorkspace=$sharedWorkspace: peak with the groups booked $with must exceed $without")
            }
            // The unshared read is refused at its own booking, on a ledger that held everything else.
            val without = peakOf(false, null, f, owner).first
            assertFailsWith<BadRequestException> {
                TestEntities.tunedService(readLedger = ReadLedger(capacity = without)).errors(f, owner, on)
            }
            val exact = ReadLedger(capacity = peakOf(false, on, f, owner).first)
            assertEquals(8, TestEntities.tunedService(readLedger = exact).errors(f, owner, on).sharedRows().size)
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a team filter reads on the unshared branch of a shared-workspace service and answers the same`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("esr-team", UserRole.ADMIN)
        val owner = TestUsers.seed(uniqueEmail("esr-team-owner"), "pw")
        val bp = unique("bp-esr-team")
        val team = unique("team-esr")
        val inTeam = unique("ent-esr-a")
        val alsoInTeam = unique("ent-esr-b")
        val outside = unique("ent-esr-c")
        // A short address: the booking is mostly fixed text, so it outgrows the prepaid pool of a small document.
        val address = "https://github.com/${unique("acme")}/m"
        try {
            admin.createBlueprint(bp)
            assertEquals(
                HttpStatusCode.Created,
                admin.postJson(
                    "/api/v1/entities",
                    EntityRequest(
                        blueprint = SYSTEM_TEAM_BLUEPRINT, identifier = team, title = team, sourceUrl = "https://example.com/t/$team.json",
                    ),
                ).status,
            )
            for (id in listOf(inTeam, alsoInTeam, outside)) {
                val request = entity(bp, id, JsonPrimitive(address))
                    .let { if (id == outside) it else it.copy(team = JsonPrimitive(team)) }
                assertEquals(HttpStatusCode.Created, admin.postJson("/api/v1/entities", request).status)
            }
            refresh()

            val byTeam = EntityGraphFilter(listOf(bp), q = null, team = team)
            val plain = TestEntities.tunedService(sharedWorkspace = false).errors(byTeam, owner, on)
            val shared = TestEntities.tunedService(sharedWorkspace = true).errors(byTeam, owner, on)
            assertEquals(plain, shared)
            val rows = shared.sharedRows().map { it.identifier }.toSet()
            assertEquals(setOf(inTeam, alsoInTeam), rows, "the holder outside the team has no row")
            assertTrue(assertNotNull(shared.sharedFinding(inTeam)).message.contains("$bp/$outside"), "but it is named")
            assertTrue(assertNotNull(shared.sharedRef(inTeam)).others.any { it.identifier == outside }, "and linked by the member")
            // The charge is on this branch too: booked before the findings are built.
            val without = peakOf(true, null, byTeam, owner).first
            assertTrue(peakOf(true, on, byTeam, owner).first > without)
        } finally {
            TestEntities.remove(inTeam, alsoInTeam, outside, team)
            TestBlueprints.remove(bp)
        }
    }
}
