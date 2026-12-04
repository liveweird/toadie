package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.SHARED_ROW_BASE_BYTES
import ch.nokillswit.entities.SharedLease
import ch.nokillswit.entities.estimatedHeapBytes
import ch.nokillswit.entities.loadSharedWorkspace
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * The 2.49.0 shared workspace's loader (`entities/SharedWorkspace.kt` `loadSharedWorkspace`) against the real database, through a
 * private service with the switch ON (`TestEntities.tunedService(sharedWorkspace = true)`, `.claude/docs/testing.md`): what a
 * generation holds, the one-snapshot rule of `.claude/docs/persistence.md` "Ontology revision (V39)", and what it books. Fixtures are
 * written through the services (which bump the revision); the workspace is the whole shared database, so nothing is asserted
 * absolutely beyond what one revision fixes, and every case ends with only the generation booked.
 */
class SharedWorkspaceLoadTest {

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    /** A lease at the current revision: the reader's ticket, then its revision read, then the lease (the consistency model's order). */
    private suspend fun EntityService.leaseNow(): SharedLease {
        val workspace = assertNotNull(sharedWorkspace)
        val ticket = workspace.ticket()
        val revision = TestOntologyRevision.current()
        return assertNotNull(workspace.lease(revision, ticket, ReadWait.NONE))
    }

    private fun blueprintRequest(identifier: String) = BlueprintRequest(
        identifier = identifier,
        title = "Shared $identifier",
        schema = BlueprintSchema(properties = mapOf("note" to PropertyDefinition(type = "string"))),
        relations = mapOf(
            "peer" to RelationDefinition(title = "Peer", target = identifier, required = false, many = true),
            "parent" to RelationDefinition(title = "Parent", target = identifier, required = false, many = false),
        ),
    )

    private fun entityRequest(blueprint: String, identifier: String, peers: List<String> = emptyList()) = EntityRequest(
        blueprint = blueprint,
        identifier = identifier,
        title = "Title $identifier",
        properties = buildJsonObject { put("note", "note of $identifier") },
        relations = buildJsonObject { put("peer", kotlinx.serialization.json.JsonArray(peers.map(::JsonPrimitive))) },
    )

    @Test
    fun `the generation holds the active rows in id order, decoded, and no soft-deleted row`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("shared-load-rows"), "pw")
        val bp = unique("shared-rows")
        val (a, b, gone) = listOf(unique("a"), unique("b"), unique("gone"))
        val ledger = ReadLedger()
        val service = TestEntities.tunedService(readLedger = ledger, sharedWorkspace = true)
        try {
            TestBlueprints.service.create(blueprintRequest(bp), owner)
            service.create(entityRequest(bp, a), owner)
            service.create(entityRequest(bp, b, peers = listOf(a)), owner)
            val deleted = service.create(entityRequest(bp, gone), owner)
            service.delete(deleted.id, owner)

            service.leaseNow().use { lease ->
                val generation = lease.generation
                assertEquals(TestOntologyRevision.current(), generation.revision)
                // The workspace is the whole shared database: its shape is asserted, never its absolute contents.
                val ids = generation.rows.map { it.id }
                assertTrue(ids.zipWithNext().all { (earlier, later) -> earlier < later }, "id ASC, strictly")
                assertTrue(generation.rows.all { it.blueprintId in generation.blueprintsById }, "every row's blueprint is an active one")
                val ours = generation.rows.filter { it.blueprint == bp }
                assertEquals(listOf(a, b), ours.map { it.identifier })
                assertFalse(generation.rows.any { it.id == deleted.id })
                val second = ours[1]
                val peers = buildJsonObject { put("peer", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(a)))) }
                assertEquals(peers, second.skeleton.document.relations)
                assertTrue(second.skeleton.document.properties.isEmpty(), "properties are never kept")
                assertEquals(buildJsonObject { put("note", "note of $b") }, second.decodeProperties())
                assertEquals(1, second.relationValues)
                assertTrue(generation.targetExists(bp, a))
                assertNotNull(generation.rowLookup(bp, b))
                assertNull(generation.rowLookup(bp, gone))
            }
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes, "only the generation is booked once its lease is released")
        } finally {
            TestEntities.remove(a, b, gone)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `rows and revision come from one snapshot even when a write commits during the load`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("shared-load-snapshot"), "pw")
        val bp = unique("shared-snap")
        val before = unique("before")
        val during = unique("during")
        val ledger = ReadLedger()
        val service = TestEntities.tunedService(readLedger = ledger, sharedWorkspace = true)
        try {
            TestBlueprints.service.create(blueprintRequest(bp), owner)
            service.create(entityRequest(bp, before), owner)
            val revision = TestOntologyRevision.current()
            var ticket = 0L
            val loaded = ledger.open().use { reservation ->
                service.loadSharedWorkspace(reservation, { ++ticket }, afterRevisionRead = {
                    // Another connection commits an entity write (and its bump) after the load read the revision: a coroutine
                    // outside the load's transaction context, so the write opens its own transaction instead of joining the read.
                    CoroutineScope(Dispatchers.IO).async { TestEntities.service.create(entityRequest(bp, during), owner) }.await()
                })
            }
            assertEquals(1L, ticket, "the loader takes one ticket, before its revision read")
            assertEquals(revision, loaded.revision)
            assertEquals(revision + 1, TestOntologyRevision.current(), "the write did commit")
            val ours = loaded.rows.filter { it.blueprint == bp }.map { it.identifier }
            assertEquals(listOf(before), ours, "the rows are the revision's, never the write that committed during the load")
            assertEquals(0L, ledger.inFlightBytes)
        } finally {
            TestEntities.remove(before, during)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `added entities raise the held bytes by their raw, decoded and per-row figures`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("shared-load-bytes"), "pw")
        val bp = unique("shared-bytes")
        val first = unique("first")
        val added = listOf(unique("added"), unique("added"))
        val ledger = ReadLedger()
        val service = TestEntities.tunedService(readLedger = ledger, sharedWorkspace = true)
        try {
            TestBlueprints.service.create(blueprintRequest(bp), owner)
            service.create(entityRequest(bp, first), owner)
            val before = service.leaseNow().use { it.generation.hold.bytes }
            added.forEach { service.create(entityRequest(bp, it, peers = listOf(first)), owner) }

            service.leaseNow().use { lease ->
                val generation = lease.generation
                val newRows = generation.rows.filter { it.identifier in added }
                assertEquals(2, newRows.size)
                newRows.forEach { row ->
                    // ASCII document, no team, no icon, no source: the raw string at its octets, the row objects, two strings, relations.
                    val expected = row.octets + SHARED_ROW_BASE_BYTES + (40 + row.identifier.length) + (40 + row.title.length) +
                        estimatedHeapBytes(row.skeleton.document.relations)
                    assertEquals(expected, row.retained, row.identifier)
                }
                assertEquals(before + newRows.sumOf { it.retained }, generation.hold.bytes, "the hold is exactly what was charged")
                assertEquals(generation.hold.bytes, ledger.sharedBytes)
            }
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
        } finally {
            TestEntities.remove(first, *added.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `blueprints, hierarchies and the query schema are the generation's own`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("shared-load-schema"), "pw")
        val bp = unique("shared-schema")
        val hierarchy = unique("shared-h")
        val ledger = ReadLedger()
        val service = TestEntities.tunedService(readLedger = ledger, sharedWorkspace = true)
        try {
            TestHierarchies.ensure(hierarchy)
            TestBlueprints.service.create(blueprintRequest(bp).copy(hierarchyRelations = mapOf(hierarchy to "parent")), owner)
            service.leaseNow().use { lease ->
                val generation = lease.generation
                val expected = suspendTransaction(service.database) { service.loadQuerySchema() }
                assertEquals(expected, generation.schema, "the same schema a separate read at this revision answers")
                assertEquals(mapOf(hierarchy to "parent"), generation.blueprintsByIdentifier.getValue(bp).hierarchyRelations)
                val active = generation.blueprintsByIdentifier.getValue(bp)
                assertEquals(active, generation.blueprintsByIdentifierFolded.getValue(bp.lowercase()))
                assertEquals(active.definition, generation.definitionsByIdentifier.getValue(bp))
                assertEquals(generation.graphBlueprintsByIdentifier.getValue(bp), generation.graphBlueprintsById.getValue(active.id))
                assertTrue(hierarchy in generation.hierarchies)
            }
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
        } finally {
            TestBlueprints.remove(bp)
            TestHierarchies.remove(hierarchy)
        }
    }
}
