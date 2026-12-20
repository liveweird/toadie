package ch.nokillswit

import ch.nokillswit.blueprints.ArrayItems
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.entities.EntityGraphFilter
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.ExportScope
import ch.nokillswit.entities.errors
import ch.nokillswit.entities.graph
import ch.nokillswit.entities.withExportEntities
import ch.nokillswit.entityquery.EntityQueryInvalidException
import ch.nokillswit.entityquery.QueryDiagnosticCodes
import ch.nokillswit.infra.concurrency.READ_BUDGET_BYTES
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.ReadLedgerKey
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.net.URLEncoder
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * The read line (2.47.0, `.claude/docs/security.md` "Entity read memory budget"): a workspace whose stored bytes are ABOVE the ledger
 * capacity / ENTITY_FULL_ROW_RATIO and under capacity / ENTITY_SKELETON_ROW_RATIO is still answered by the Entity graph, a traversal
 * query that reads no property, the Errors report, (since 2.75.0) the conversion export — they keep only relations/team and decode
 * properties in passing — and (since 2.81.0) a query that reads a property, which keeps the values it names alone. A query whose named
 * values are themselves too much is still refused. The
 * capacity is MEASURED, not assumed: each read's roomy-ledger peak is its admission estimate, and the HTTP cases leave the app's own
 * ledger exactly that much room beside a sibling reservation.
 */
class EntityReadLineTest {

    private lateinit var app: Application

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun ApplicationTestBuilder.startApp() {
        configureApp()
        application { app = this }
        startApplication()
        TestRefTargets.ensure()
    }

    /** Sixteen entities carrying 16 KiB of free text and [dense] small numbers each: the workspace's bytes are nearly all properties. */
    private suspend fun HttpClient.seed(
        blueprint: String,
        notes: String = "n".repeat(NOTES_BYTES),
        count: Int = ENTITY_COUNT,
        dense: Int = 0,
    ): List<String> {
        postJson(
            "/api/v1/blueprints",
            BlueprintRequest(
                identifier = blueprint,
                title = "Notes",
                schema = BlueprintSchema(
                    properties = mapOf(
                        "notes" to PropertyDefinition(type = "string"),
                        "dense" to PropertyDefinition(type = "array", items = ArrayItems(type = "number")),
                    ),
                ),
            ),
        )
        return List(count) { index ->
            val identifier = unique("ent-rl")
            postJson(
                "/api/v1/entities",
                EntityRequest(
                    blueprint = blueprint,
                    identifier = identifier,
                    title = "Note $index",
                    properties = buildJsonObject {
                        put("notes", JsonPrimitive(notes))
                        if (dense > 0) put("dense", JsonArray(List(dense) { JsonPrimitive(1) }))
                    },
                ),
            )
            identifier
        }
    }

    private suspend fun peakOf(read: suspend (EntityService) -> Unit): Long {
        val probe = ReadLedger()
        read(TestEntities.tunedService(readLedger = probe))
        return probe.peak
    }

    private suspend fun HttpClient.status(path: String) = get(path).status

    private fun encoded(query: String) = URLEncoder.encode(query, "UTF-8")

    @Test
    fun `a workspace between capacity over 8 and capacity over 3 is read by the graph, a property-free query, Errors and the export`() =
        testApplication {
            startApp()
            val client = seededClient("ent-rl-line", UserRole.ADMIN)
            val bp = unique("bp-rl-line")
            val ids = mutableListOf<String>()
            try {
                ids += client.seed(bp, dense = DENSE_VALUES)
                val unfiltered = EntityGraphFilter(emptyList(), q = null)
                val traversal = EntityGraphFilter(emptyList(), q = null, query = "MATCH (a:`$bp`) RETURN a")
                val byMetaQuery = "MATCH (a:`$bp` {\$identifier: '${ids.first()}'}) RETURN a"
                val byMeta = EntityGraphFilter(emptyList(), q = null, query = byMetaQuery)
                val readsNotes = EntityGraphFilter(emptyList(), q = null, query = "MATCH (a:`$bp`) WHERE a.notes IS NOT NULL RETURN a")
                val readsDenseQuery = "MATCH (a:`$bp`) WHERE a.dense IS NOT NULL RETURN a"
                val readsDense = EntityGraphFilter(emptyList(), q = null, query = readsDenseQuery)

                // The room each reader needs, then one capacity that fits them all with headroom for a response body.
                val estimates = listOf(
                    peakOf { it.graph(unfiltered) },
                    peakOf { it.graph(traversal) },
                    peakOf { it.graph(byMeta) },
                    peakOf { it.graph(readsNotes) },
                    peakOf { it.errors(unfiltered, 1u) },
                )
                val capacity = estimates.max() + RESPONSE_HEADROOM_BYTES
                val raw = TestConformance.activeEntityRawBytes()
                assertTrue(raw * 8 > capacity, "premise: the workspace ($raw raw bytes) is above capacity ($capacity) / 8")
                assertTrue(raw * 3 <= capacity, "premise: the workspace is under capacity / 3")

                // The service level: all five answer inside the capacity ...
                val tuned = { TestEntities.tunedService(readLedger = ReadLedger(capacity = capacity)) }
                assertTrue(tuned().graph(unfiltered).nodes.size >= ENTITY_COUNT)
                assertEquals(ENTITY_COUNT, tuned().graph(traversal).nodes.size)
                assertEquals(1, tuned().graph(byMeta).nodes.size)
                assertEquals(ENTITY_COUNT, tuned().graph(readsNotes).nodes.size, "it keeps the notes, not the numbers beside them")
                assertTrue(tuned().errors(unfiltered, 1u).entities.size >= ENTITY_COUNT)

                // ... and so does the conversion export's read, which decodes one entity's properties at a time (2.75.0) ...
                val exportLedger = ReadLedger(capacity = capacity)
                val scope = ExportScope(setOf(bp), emptyMap())
                suspend fun export(filter: EntityGraphFilter) = TestEntities.tunedService(readLedger = exportLedger)
                    .withExportEntities(exportLedger, filter, null, scope, ReadWait.NONE) { entities, _ ->
                        entities.filter { it.shown && it.blueprint == bp }.sumOf { it.decodeProperties().toString().length }
                    }
                assertTrue(export(unfiltered) >= ENTITY_COUNT * NOTES_BYTES, "every entity's properties were readable")
                assertEquals(0L, exportLedger.inFlightBytes)
                assertTrue(export(readsNotes) >= ENTITY_COUNT * NOTES_BYTES)
                // ... but not a query whose own values outgrow the capacity once decoded, whether the graph or the export runs it.
                val refusedExport = assertFailsWith<ReadBudgetExceeded> { export(readsDense) }
                assertTrue(refusedExport.ownRequest)
                assertEquals(0L, exportLedger.inFlightBytes)
                val refused = assertFailsWith<EntityQueryInvalidException> { tuned().graph(readsDense) }
                assertEquals(QueryDiagnosticCodes.WORKSPACE_TOO_LARGE, refused.diagnostics.single().code)

                // The HTTP level: the app's own ledger with exactly `capacity` free beside a sibling answers the same reads.
                val ledger = checkNotNull(app.attributes[ReadLedgerKey])
                val sibling = ledger.open().apply { reserve(READ_BUDGET_BYTES - capacity - ledger.inFlightBytes) }
                try {
                    assertEquals(HttpStatusCode.OK, client.status("/api/v1/entities/graph"))
                    assertEquals(HttpStatusCode.OK, client.status("/api/v1/entities/graph?query=${encoded("MATCH (a:`$bp`) RETURN a")}"))
                    assertEquals(HttpStatusCode.OK, client.status("/api/v1/entities/errors"))
                    assertEquals(
                        HttpStatusCode.OK,
                        client.status("/api/v1/entities/graph?query=${encoded(checkNotNull(readsNotes.query))}"),
                    )
                    // Beside the sibling the query that keeps too much is contention, not "too large alone": the ordinary 429.
                    assertEquals(
                        HttpStatusCode.TooManyRequests,
                        client.status("/api/v1/entities/graph?query=${encoded(readsDenseQuery)}"),
                    )
                } finally {
                    sibling.close()
                }
                assertEquals(0L, ledger.inFlightBytes)
            } finally {
                TestEntities.remove(*ids.toTypedArray())
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `the export's read gives a context row only its identity properties and lets the query permit go before the conversion`() =
        testApplication {
            startApp()
            val client = seededClient("rl-export", UserRole.ADMIN)
            val bp = unique("bp-rl-export")
            val ids = mutableListOf<String>()
            try {
                ids += client.seed(bp, notes = "short", count = 3)
                val ledger = ReadLedger()
                val service = TestEntities.tunedService(readLedger = ledger, queryPermits = 1)
                val one = EntityGraphFilter(listOf(bp), q = null, query = "MATCH (a:`$bp` {\$identifier: '${ids.first()}'}) RETURN a")
                suspend fun read(identity: Set<String>) =
                    service.withExportEntities(ledger, one, null, ExportScope(setOf(bp), mapOf(bp to identity)), ReadWait.NONE) { rows, _ ->
                        // The one permit is free again: another query answers while this block still converts.
                        assertEquals(1, service.graph(one).nodes.size)
                        rows.filter { it.blueprint == bp }.associate { it.identifier to (it.shown to it.identityProperties.keys) }
                    }
                assertEquals(ids.associateWith { (it == ids.first()) to setOf("notes") }, read(setOf("notes")))
                assertEquals(ids.associateWith { (it == ids.first()) to emptySet() }, read(emptySet()))
                assertEquals(0L, ledger.inFlightBytes)
            } finally {
                TestEntities.remove(*ids.toTypedArray())
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `a document that is UTF-16 on the heap is admitted at twice its characters`() = testApplication {
        startApp()
        val client = seededClient("ent-rl-utf16", UserRole.ADMIN)
        val ascii = unique("bp-rl-ascii")
        val wide = unique("bp-rl-wide")
        val ids = mutableListOf<String>()
        try {
            // Same shape and (to within the 3 extra octets of one emoji) the same stored bytes: only the JVM's String width differs.
            ids += client.seed(ascii, notes = "n".repeat(WIDE_NOTES_CHARS), count = WIDE_ENTITY_COUNT)
            ids += client.seed(wide, notes = "n".repeat(WIDE_NOTES_CHARS) + "\uD83D\uDE00", count = WIDE_ENTITY_COUNT)
            val asciiPeak = peakOf { it.graph(EntityGraphFilter(listOf(ascii), q = null)) }
            val widePeak = peakOf { it.graph(EntityGraphFilter(listOf(wide), q = null)) }
            // Each wide row's raw string is ~2 x chars instead of ~1 x chars: at least WIDE_NOTES_CHARS more per row, and the largest
            // peeked row is prepaid at the full ratio once more.
            val extra = WIDE_ENTITY_COUNT * WIDE_NOTES_CHARS * 9L / 10
            assertTrue(widePeak - asciiPeak >= extra, "wide $widePeak vs ascii $asciiPeak must differ by at least $extra")
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(ascii)
            TestBlueprints.remove(wide)
        }
    }

    private companion object {
        const val ENTITY_COUNT = 16
        const val NOTES_BYTES = 16 * 1024
        const val DENSE_VALUES = 2_000
        const val RESPONSE_HEADROOM_BYTES = 256L * 1024
        const val WIDE_ENTITY_COUNT = 10
        const val WIDE_NOTES_CHARS = 2000
    }
}
