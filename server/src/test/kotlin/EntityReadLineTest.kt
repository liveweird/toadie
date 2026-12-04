package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.entities.EntityGraphFilter
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.ExportScope
import ch.nokillswit.entities.errors
import ch.nokillswit.entities.exportEntities
import ch.nokillswit.entities.graph
import ch.nokillswit.entityquery.EntityQueryInvalidException
import ch.nokillswit.entityquery.QueryDiagnosticCodes
import ch.nokillswit.infra.concurrency.READ_BUDGET_BYTES
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadLedgerKey
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.net.URLEncoder
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * The read line (2.47.0, `.claude/docs/security.md` "Entity read memory budget"): a workspace whose stored bytes are ABOVE the ledger
 * capacity / ENTITY_FULL_ROW_RATIO and under capacity / ENTITY_SKELETON_ROW_RATIO is still answered by the Entity graph, a traversal
 * query that reads no property, and the Errors report — they keep only relations/team and decode properties in passing — while the
 * readers that RETAIN properties (the conversion export, a query that reads a property) are admitted at the full ratio and refuse with
 * the named 400. The capacity is MEASURED, not assumed: each read's roomy-ledger peak is its admission estimate, and the HTTP cases
 * leave the app's own ledger exactly that much room beside a sibling reservation.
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

    /** Sixteen entities carrying 16 KiB of free text each: the workspace's bytes are overwhelmingly properties. */
    private suspend fun HttpClient.seed(
        blueprint: String,
        notes: String = "n".repeat(NOTES_BYTES),
        count: Int = ENTITY_COUNT,
    ): List<String> {
        postJson(
            "/api/v1/blueprints",
            BlueprintRequest(
                identifier = blueprint,
                title = "Notes",
                schema = BlueprintSchema(properties = mapOf("notes" to PropertyDefinition(type = "string"))),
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
                    properties = buildJsonObject { put("notes", JsonPrimitive(notes)) },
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
    fun `a workspace between capacity over 8 and capacity over 3 is read by the graph, a property-free query and Errors, not the export`() =
        testApplication {
            startApp()
            val client = seededClient("ent-rl-line", UserRole.ADMIN)
            val bp = unique("bp-rl-line")
            val ids = mutableListOf<String>()
            try {
                ids += client.seed(bp)
                val unfiltered = EntityGraphFilter(emptyList(), q = null)
                val traversal = EntityGraphFilter(emptyList(), q = null, query = "MATCH (a:`$bp`) RETURN a")
                val byMetaQuery = "MATCH (a:`$bp` {\$identifier: '${ids.first()}'}) RETURN a"
                val byMeta = EntityGraphFilter(emptyList(), q = null, query = byMetaQuery)
                val readsNotes = EntityGraphFilter(emptyList(), q = null, query = "MATCH (a:`$bp`) WHERE a.notes IS NOT NULL RETURN a")

                // The room each reader needs, then one capacity that fits them all with headroom for a response body.
                val estimates = listOf(
                    peakOf { it.graph(unfiltered) },
                    peakOf { it.graph(traversal) },
                    peakOf { it.graph(byMeta) },
                    peakOf { it.errors(unfiltered, 1u) },
                )
                val capacity = estimates.max() + RESPONSE_HEADROOM_BYTES
                val raw = TestConformance.activeEntityRawBytes()
                assertTrue(raw * 8 > capacity, "premise: the workspace ($raw raw bytes) is above capacity ($capacity) / 8")
                assertTrue(raw * 3 <= capacity, "premise: the workspace is under capacity / 3")

                // The service level: all four answer inside the capacity ...
                val tuned = { TestEntities.tunedService(readLedger = ReadLedger(capacity = capacity)) }
                assertTrue(tuned().graph(unfiltered).nodes.size >= ENTITY_COUNT)
                assertEquals(ENTITY_COUNT, tuned().graph(traversal).nodes.size)
                assertEquals(1, tuned().graph(byMeta).nodes.size)
                assertTrue(tuned().errors(unfiltered, 1u).entities.size >= ENTITY_COUNT)

                // ... the readers that keep properties do not: the export (shown rows at the full ratio) ...
                val exportLedger = ReadLedger(capacity = capacity)
                assertFailsWith<BadRequestException> {
                    exportLedger.open().use { reservation ->
                        val scope = ExportScope(setOf(bp), emptyMap())
                        TestEntities.tunedService(readLedger = exportLedger).exportEntities(unfiltered, null, scope, reservation)
                    }
                }
                assertEquals(0L, exportLedger.inFlightBytes)
                // ... and neither does a query that reads a property of the blueprint (its rows are admitted at the full ratio).
                val refused = assertFailsWith<EntityQueryInvalidException> { tuned().graph(readsNotes) }
                assertEquals(QueryDiagnosticCodes.WORKSPACE_TOO_LARGE, refused.diagnostics.single().code)

                // The HTTP level: the app's own ledger with exactly `capacity` free beside a sibling answers the three routes.
                val ledger = checkNotNull(app.attributes[ReadLedgerKey])
                val sibling = ledger.open().apply { reserve(READ_BUDGET_BYTES - capacity - ledger.inFlightBytes) }
                try {
                    assertEquals(HttpStatusCode.OK, client.status("/api/v1/entities/graph"))
                    assertEquals(HttpStatusCode.OK, client.status("/api/v1/entities/graph?query=${encoded("MATCH (a:`$bp`) RETURN a")}"))
                    assertEquals(HttpStatusCode.OK, client.status("/api/v1/entities/errors"))
                    // Beside the sibling the property-reading query is contention, not "too large alone": the ordinary 429.
                    assertEquals(
                        HttpStatusCode.TooManyRequests,
                        client.status("/api/v1/entities/graph?query=${encoded("MATCH (a:`$bp`) WHERE a.notes IS NOT NULL RETURN a")}"),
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
        const val RESPONSE_HEADROOM_BYTES = 256L * 1024
        const val WIDE_ENTITY_COUNT = 10
        const val WIDE_NOTES_CHARS = 2000
    }
}
