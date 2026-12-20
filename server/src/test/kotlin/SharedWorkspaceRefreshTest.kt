package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityBulkChangeRequest
import ch.nokillswit.entities.EntityBulkOperation
import ch.nokillswit.entities.EntityBulkTarget
import ch.nokillswit.entities.EntityImportRequest
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.EntityRestoreRequest
import ch.nokillswit.entities.EntityReviewMarkRequest
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.LoadedWorkspace
import ch.nokillswit.entities.SharedGeneration
import ch.nokillswit.entities.SharedRow
import ch.nokillswit.entities.SyncEntityRequest
import ch.nokillswit.entities.loadSharedWorkspace
import ch.nokillswit.entities.refreshSharedWorkspace
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.update

/**
 * The refresh of the shared workspace (2.80.0, `entities/SharedWorkspaceLoad.kt`) against the real database: after EVERY kind of write
 * the generation made from the one before it holds exactly what a whole load reads at that moment — rows, order, blueprints, findings
 * and booked bytes — while fetching only the rows that write touched; and a base that cannot be trusted is refused. The unchanged rows
 * are asserted by instance, so a refresh that quietly fetched everything would fail too.
 */
class SharedWorkspaceRefreshTest {

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun blueprintRequest(id: String, title: String = "T") = BlueprintRequest(
        identifier = id,
        title = title,
        schema = BlueprintSchema(properties = mapOf("note" to PropertyDefinition(type = "string"))),
        relations = mapOf("peer" to RelationDefinition(title = "Peer", target = id, required = false, many = false)),
    )

    private fun entity(bp: String, id: String, note: String = "n", peer: String? = null) = EntityRequest(
        blueprint = bp,
        identifier = id,
        title = "Title $id",
        properties = buildJsonObject { put("note", note) },
        relations = buildJsonObject { peer?.let { put("peer", it) } },
    )

    /** One load and what it charged. */
    private class Load(val workspace: LoadedWorkspace, val charged: Long)

    private suspend fun EntityService.whole(): Load = ReadLedger().open().use { reservation ->
        Load(loadSharedWorkspace(reservation, { 1 }), reservation.charged)
    }

    private suspend fun EntityService.refresh(base: LoadedWorkspace, maxRows: Int = 1_000): Load? = ReadLedger().open().use { reservation ->
        refreshSharedWorkspace(reservation, { 2 }, generation(base), maxRows)?.let { Load(it, reservation.charged + it.takenOver) }
    }

    private fun generation(loaded: LoadedWorkspace, ledger: ReadLedger = ReadLedger()) =
        SharedGeneration(loaded, ledger.open().also { it.charge(1) }.settleShared {}, 0)

    /** Everything a reader can see of a row, and what the ledger is told about it. */
    private fun SharedRow.contents(): List<Any?> = listOf(
        id, blueprintId, blueprint, identifier, title, icon, createdAt, updatedAt, sourceUrl, documentLength, octets, relationValues,
        retained, stamp, skeleton.document, skeleton.team, decodeProperties(),
    )

    private fun assertSameWorkspace(expected: Load, actual: Load, step: String) {
        assertEquals(expected.workspace.revision, actual.workspace.revision, step)
        assertEquals(expected.workspace.rows.map { it.contents() }, actual.workspace.rows.map { it.contents() }, step)
        assertEquals(expected.workspace.blueprints, actual.workspace.blueprints, step)
        assertEquals(expected.workspace.hierarchies, actual.workspace.hierarchies, step)
        assertEquals(expected.workspace.definitionsStamp, actual.workspace.definitionsStamp, step)
        assertEquals(expected.charged, actual.charged, "$step: a refreshed generation books what a whole one does")
    }

    private suspend fun ok(response: HttpResponse): HttpResponse =
        response.also { assertTrue(it.status.isSuccess(), "${it.status} ${it.bodyAsText()}") }

    private class Fixture(val bp: String, val blueprintId: UInt, val ids: List<String>, val client: HttpClient, val service: EntityService)

    private fun journey(block: suspend (Fixture) -> Unit) = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("shared-refresh")
        val owner = TestUsers.seed(email, "pw", role = UserRole.ADMIN)
        val client = authedClient(email, "pw")
        val bp = unique("shared-refresh")
        val ids = List(6) { unique("refresh-$it") }
        try {
            val blueprint = TestBlueprints.service.create(blueprintRequest(bp), owner)
            block(Fixture(bp, blueprint.id, ids, client, TestEntities.tunedService(sharedWorkspace = true)))
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `after every kind of write the refreshed workspace is the one a whole load reads, with only the touched rows fetched`() =
        journey { fx ->
            val (a, b, renamed) = fx.ids
            val (c, d) = fx.ids.drop(3)
            var base = fx.service.whole().workspace

            suspend fun step(name: String, fetched: Int, write: suspend () -> Unit) {
                write()
                val refreshed = assertNotNull(fx.service.refresh(base), name)
                assertSameWorkspace(fx.service.whole(), refreshed, name)
                assertEquals(fetched, refreshed.workspace.fetched, "$name: the rows it fetched")
                val earlier = base.rows.associateBy { it.id }
                val taken = refreshed.workspace.rows.count { it === earlier[it.id] }
                assertEquals(refreshed.workspace.rows.size - fetched, taken, "$name: every other row is the base's own")
                base = refreshed.workspace
            }

            suspend fun HttpClient.create(request: EntityRequest) = ok(postJson("/api/v1/entities", request)).body<EntityResponse>()
            lateinit var first: EntityResponse
            lateinit var second: EntityResponse
            step("nothing changed", 0) {}
            step("create", 1) { first = fx.client.create(entity(fx.bp, a, note = "one")) }
            step("create with a relation", 1) {
                second = fx.client.create(entity(fx.bp, b, peer = a).copy(sourceUrl = "https://example.com/$b/entity.json"))
            }
            step("edit", 1) { ok(fx.client.putJson("/api/v1/entities/${first.id}", entity(fx.bp, a, note = "zażółć"))) }
            step("rename, which rewrites the entity pointing at it", 2) {
                ok(fx.client.putJson("/api/v1/entities/${first.id}", entity(fx.bp, renamed, note = "two")))
            }
            step("sync from a source", 1) {
                val document = entity(fx.bp, b, note = "from the source", peer = renamed)
                ok(fx.client.postJson("/api/v1/entities/${second.id}/sync", SyncEntityRequest(document = document)))
            }
            step("import", 2) {
                val documents = listOf(c, d).map { blueprintJson.encodeToJsonElement(entity(fx.bp, it)).jsonObject }
                ok(fx.client.postJson("/api/v1/entities/import", EntityImportRequest(documents = documents)))
            }
            step("bulk change", 2) {
                val targets = base.rows.filter { it.identifier == c || it.identifier == d }.map { EntityBulkTarget(it.id, it.updatedAt) }
                val change = EntityBulkChangeRequest(
                    blueprint = fx.bp, field = "properties.note", operation = EntityBulkOperation.SET, value = JsonPrimitive("bulk"),
                    entities = targets,
                )
                ok(fx.client.postJson("/api/v1/entities/bulk-change", change))
            }
            step("restore of an old version", 1) {
                ok(fx.client.postJson("/api/v1/entities/${first.id}/versions/2/restore", EntityRestoreRequest(null)))
            }
            step("review mark, which moves no revision", 1) {
                val current = base.rows.single { it.id == first.id }
                ok(fx.client.postJson("/api/v1/entities/${first.id}/review", EntityReviewMarkRequest(current.updatedAt)))
            }
            step("a change made directly in the database, which moves no revision", 1) {
                inTestTransaction {
                    EntityService.Entities.update({ EntityService.Entities.id eq first.id }) { it[title] = "Changed by hand" }
                }
            }
            assertEquals("Changed by hand", base.rows.single { it.id == first.id }.title)
            step("delete", 0) { ok(fx.client.delete("/api/v1/entities/${second.id}")) }
            assertNull(base.rows.find { it.id == second.id })
        }

    @Test
    fun `a write that commits while a refresh reads is left to the next one`() = journey { fx ->
        val base = fx.service.whole().workspace
        ok(fx.client.postJson("/api/v1/entities", entity(fx.bp, fx.ids[0])))
        val revision = TestOntologyRevision.current()
        val refreshed = ReadLedger().open().use { reservation ->
            fx.service.refreshSharedWorkspace(reservation, { 2 }, generation(base), afterRevisionRead = {
                CoroutineScope(Dispatchers.IO).async { ok(fx.client.postJson("/api/v1/entities", entity(fx.bp, fx.ids[1]))) }.await()
            })
        }
        assertEquals(revision, assertNotNull(refreshed).revision)
        assertEquals(listOf(fx.ids[0]), refreshed.rows.filter { it.blueprint == fx.bp }.map { it.identifier })
        val next = assertNotNull(fx.service.refresh(refreshed))
        assertSameWorkspace(fx.service.whole(), next, "the next refresh")
        assertEquals(1, next.workspace.fetched)
    }

    @Test
    fun `a base that cannot be trusted is refused`() = journey { fx ->
        fx.ids.take(2).forEach { ok(fx.client.postJson("/api/v1/entities", entity(fx.bp, it))) }
        val base = fx.service.whole().workspace
        fun altered(
            revision: Long = base.revision,
            stamp: String = base.definitionsStamp,
            hierarchies: Set<String> = base.hierarchies,
            rows: List<SharedRow> = base.rows,
        ) = LoadedWorkspace(revision, base.ticket, rows, base.blueprints, hierarchies, stamp)

        assertNotNull(fx.service.refresh(altered()), "as it is, it serves")
        assertNull(fx.service.refresh(altered(revision = base.revision + 1)), "the counter moved backwards")
        assertNull(fx.service.refresh(altered(stamp = "0" + base.definitionsStamp)), "the database was restarted")
        assertNull(fx.service.refresh(altered(hierarchies = base.hierarchies + unique("gone"))), "a hierarchy changed")
        val missingTwo = base.rows.filter { it.blueprint != fx.bp }
        assertNotNull(fx.service.refresh(altered(rows = missingTwo), maxRows = 2))
        assertNull(fx.service.refresh(altered(rows = missingTwo), maxRows = 1), "more rows changed than a refresh fetches")

        ok(fx.client.putJson("/api/v1/blueprints/${fx.blueprintId}", blueprintRequest(fx.bp, title = "Changed")))
        assertNull(fx.service.refresh(base), "a blueprint changed")
    }

    @Test
    fun `the service refreshes after an entity write, loads whole after a blueprint write, and keeps the findings that still hold`() =
        journey { fx ->
            val workspace = assertNotNull(fx.service.sharedWorkspace)
            suspend fun <T> read(block: suspend (SharedGeneration) -> T): T {
                val ticket = workspace.ticket()
                return assertNotNull(workspace.lease(TestOntologyRevision.current(), ticket, ReadWait.NONE)).use { block(it.generation) }
            }
            val created = ok(fx.client.postJson("/api/v1/entities", entity(fx.bp, fx.ids[0]))).body<EntityResponse>()
            val ledger = fx.service.readLedger
            val first = read { it.also { generation -> assertNotNull(generation.findings.of(generation.rows, ledger, ReadWait.NONE)) } }

            ok(fx.client.putJson("/api/v1/entities/${created.id}", entity(fx.bp, fx.ids[0], note = "edited")))
            read { generation ->
                assertEquals(2, workspace.builds.get())
                assertEquals(1, workspace.refreshes.get())
                val kept = first.rows.filter { it.id != created.id }
                kept.forEach { row -> assertSame(row, generation.rows.single { it.id == row.id }) }
                assertNotNull(generation.findings.of(generation.rows, ledger, ReadWait.NONE))
                assertEquals(1, generation.findings.judged.get(), "only the edited row is judged again")
            }
            ok(fx.client.postJson("/api/v1/entities", entity(fx.bp, fx.ids[1])))
            read { generation ->
                assertEquals(2, workspace.refreshes.get())
                assertNotNull(generation.findings.of(generation.rows, ledger, ReadWait.NONE))
                assertEquals(generation.rows.size.toLong(), generation.findings.judged.get(), "a new identity can settle any row's finding")
            }
            ok(fx.client.putJson("/api/v1/blueprints/${fx.blueprintId}", blueprintRequest(fx.bp, title = "Changed")))
            read {
                assertEquals(4, workspace.builds.get())
                assertEquals(2, workspace.refreshes.get(), "loaded whole")
            }
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes, "only the current generation stays booked")
        }
}
