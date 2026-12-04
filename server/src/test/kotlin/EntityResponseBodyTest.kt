package ch.nokillswit

import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintResponse
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityErrorsReport
import ch.nokillswit.entities.EntityGraph
import ch.nokillswit.entities.EntityGraphFilter
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.errors
import ch.nokillswit.entities.errorsBody
import ch.nokillswit.entities.graph
import ch.nokillswit.entities.graphBody
import ch.nokillswit.entityquery.EntityQueryInvalidException
import ch.nokillswit.entityquery.QueryDiagnosticCodes
import ch.nokillswit.infra.concurrency.CHARGED_BODY_CHUNK_BYTES
import ch.nokillswit.infra.concurrency.READ_BUDGET_BYTES
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadLedgerKey
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `GET /api/v1/entities/graph` and `/errors` answer a body built and ENCODED inside the read reservation (2.47.0,
 * `.claude/docs/security.md` "The response of a whole-workspace read is built inside its reservation"): the bytes are exactly what
 * `blueprintJson.encodeToString` of the in-process DTO (`graph()`/`errors()`) would send, headers stay the ones `respondEntity` sent
 * (Compression still applies), and a response that outweighs the estimate the read was admitted at is refused like any other
 * ledger overrun — `400` alone, `429` beside a sibling. Fixtures use Polish titles so the UTF-8 encoding is really exercised.
 */
class EntityResponseBodyTest {

    private lateinit var app: Application

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun ApplicationTestBuilder.startApp() {
        configureApp()
        application { app = this }
        startApplication()
        TestRefTargets.ensure()
    }

    private suspend fun HttpClient.seed(blueprint: String, count: Int): List<String> =
        List(count) { index ->
            val identifier = unique("ent-rb-body")
            // No sourceUrl: every entity (and the blueprint) is a SOURCE_MISSING row, so the Errors body is not empty.
            postJson(
                "/api/v1/entities",
                EntityRequest(blueprint = blueprint, identifier = identifier, title = "Zażółć gęślą jaźń $index 😀"),
            )
            identifier
        }

    private suspend fun HttpClient.seedBlueprint(identifier: String) =
        postJson("/api/v1/blueprints", BlueprintRequest(identifier = identifier, title = "Usługi płatnicze", schema = BlueprintSchema()))

    private fun ByteArray.gunzip(): ByteArray = GZIPInputStream(inputStream()).use { it.readBytes() }

    @Test
    fun `the graph and Errors bodies are the DTOs' JSON byte for byte, non-Latin-1 titles included`() = testApplication {
        startApp()
        val client = seededClient("ent-rb-bytes", UserRole.ADMIN)
        val bp = unique("bp-rb-bytes")
        val ids = mutableListOf<String>()
        try {
            client.seedBlueprint(bp)
            ids += client.seed(bp, 3)
            val service = TestEntities.service
            val filter = EntityGraphFilter(listOf(bp), q = null)

            val graphBody = service.graphBody(filter).toByteArray()
            val graph = service.graph(filter)
            assertEquals(3, graph.nodes.size)
            assertContentEquals(blueprintJson.encodeToString(EntityGraph.serializer(), graph).toByteArray(Charsets.UTF_8), graphBody)

            val errorsBody = service.errorsBody(filter, 1u).toByteArray()
            val errors = service.errors(filter, 1u)
            assertTrue(errors.entities.size >= 3, "the source-less fixtures are report rows")
            assertContentEquals(
                blueprintJson.encodeToString(EntityErrorsReport.serializer(), errors).toByteArray(Charsets.UTF_8),
                errorsBody,
            )
            // A query graph rides the same body path (the permit is released with it).
            val queried = EntityGraphFilter(listOf(bp), q = null, query = "MATCH (a:`$bp`) RETURN a")
            assertContentEquals(
                blueprintJson.encodeToString(EntityGraph.serializer(), service.graph(queried)).toByteArray(Charsets.UTF_8),
                service.graphBody(queried).toByteArray(),
            )
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the routes answer the same bytes and headers, with an exact length and gzip when asked`() = testApplication {
        startApp()
        val client = seededClient("ent-rb-route", UserRole.ADMIN)
        val bp = unique("bp-rb-route")
        val ids = mutableListOf<String>()
        try {
            client.seedBlueprint(bp)
            ids += client.seed(bp, 3)
            val filter = EntityGraphFilter(listOf(bp), q = null)
            val expectedGraph = blueprintJson.encodeToString(EntityGraph.serializer(), TestEntities.service.graph(filter))

            val graph = client.get("/api/v1/entities/graph?blueprint=$bp")
            assertEquals(HttpStatusCode.OK, graph.status)
            assertEquals("application/json; charset=UTF-8", graph.headers[HttpHeaders.ContentType])
            assertEquals(expectedGraph, graph.bodyAsText())
            assertEquals(expectedGraph.toByteArray(Charsets.UTF_8).size.toString(), graph.headers[HttpHeaders.ContentLength])

            val errors = client.get("/api/v1/entities/errors?blueprint=$bp")
            assertEquals(HttpStatusCode.OK, errors.status)
            assertEquals("application/json; charset=UTF-8", errors.headers[HttpHeaders.ContentType])
            assertTrue(client.get("/api/v1/entities/errors?blueprint=$bp").body<EntityErrorsReport>().entities.size >= 3)

            // Compression still applies to the streamed body: a plain client asking for gzip gets gzip, decoding to the same bytes.
            val token = jsonClient().login(uniqueEmail("ent-rb-gzip").also { TestUsers.seed(it, "pw") }, "pw")
            assertEquals(HttpStatusCode.OK, token.status)
            val bearer = "Bearer ${token.body<LoginResponse>().token}"
            val plain = createClient { install(DefaultRequest) { header(HttpHeaders.Authorization, bearer) } }
            val gzipped = plain.get("/api/v1/entities/graph?blueprint=$bp") { header(HttpHeaders.AcceptEncoding, "gzip") }
            assertEquals("gzip", gzipped.headers[HttpHeaders.ContentEncoding])
            assertEquals(expectedGraph, gzipped.readRawBytes().gunzip().toString(Charsets.UTF_8))
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    /** The decode-side estimate of one read: what a private ledger sees at its peak (the admission estimate, nothing more). */
    private suspend fun peakOf(read: suspend (EntityService) -> Unit): Long {
        val probe = ReadLedger()
        read(TestEntities.tunedService(readLedger = probe))
        return probe.peak.also { assertTrue(it in 1 until 64L * 1024) }
    }

    @Test
    fun `a graph response that outweighs its estimate is a 400 alone and a 429 beside a sibling`() = testApplication {
        startApp()
        val client = seededClient("ent-rb-graph", UserRole.ADMIN)
        val bp = unique("bp-rb-graph")
        val ids = mutableListOf<String>()
        try {
            client.seedBlueprint(bp)
            ids += client.seed(bp, 3)
            val filter = EntityGraphFilter(listOf(bp), q = null)
            val estimate = peakOf { it.graph(filter) }

            // The read itself fits exactly; the first 64 KiB body chunk does not fit beside it: the reader's own request.
            val alone = ReadLedger(capacity = estimate)
            assertEquals(3, TestEntities.tunedService(readLedger = alone).graph(filter).nodes.size)
            val failure = assertFailsWith<EntityQueryInvalidException> { TestEntities.tunedService(readLedger = alone).graphBody(filter) }
            assertEquals(QueryDiagnosticCodes.WORKSPACE_TOO_LARGE, failure.diagnostics.single().code)
            assertEquals(0L, alone.inFlightBytes)

            // A roomy ledger whose sibling leaves exactly the read's own estimate: admitted, then the body is contention.
            val capacity = 8L * 1024 * 1024
            val busy = ReadLedger(capacity = capacity)
            val sibling = busy.open().apply { reserve(capacity - estimate) }
            try {
                assertFailsWith<TooManyRequestsException> { TestEntities.tunedService(readLedger = busy).graphBody(filter) }
            } finally {
                sibling.close()
            }
            assertEquals(0L, busy.inFlightBytes)
            assertEquals(3, blueprintJson.decodeFromString<EntityGraph>(
                TestEntities.tunedService(readLedger = busy).graphBody(filter).toByteArray().toString(Charsets.UTF_8),
            ).nodes.size)
            assertEquals(0L, busy.inFlightBytes, "released once the body is built")
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `an Errors response that outweighs its estimate is a 400 alone and a 429 beside a sibling`() = testApplication {
        startApp()
        val client = seededClient("ent-rb-errors", UserRole.ADMIN)
        val bp = unique("bp-rb-errors")
        val ids = mutableListOf<String>()
        try {
            client.seedBlueprint(bp)
            ids += client.seed(bp, 3)
            val filter = EntityGraphFilter(listOf(bp), q = null)
            val estimate = peakOf { it.errors(filter, 1u) }

            val alone = ReadLedger(capacity = estimate)
            assertTrue(TestEntities.tunedService(readLedger = alone).errors(filter, 1u).entities.size >= 3)
            assertFailsWith<BadRequestException> { TestEntities.tunedService(readLedger = alone).errorsBody(filter, 1u) }
            assertEquals(0L, alone.inFlightBytes)

            val capacity = 8L * 1024 * 1024
            val busy = ReadLedger(capacity = capacity)
            val sibling = busy.open().apply { reserve(capacity - estimate) }
            try {
                assertFailsWith<TooManyRequestsException> { TestEntities.tunedService(readLedger = busy).errorsBody(filter, 1u) }
            } finally {
                sibling.close()
            }
            assertEquals(0L, busy.inFlightBytes)
            TestEntities.tunedService(readLedger = busy).errorsBody(filter, 1u)
            assertEquals(0L, busy.inFlightBytes, "released once the body is built")
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `over HTTP the body charge is refused as the ordinary 429 beside a sibling and the same request then succeeds`() = testApplication {
        startApp()
        val client = seededClient("ent-rb-http", UserRole.ADMIN)
        val bp = unique("bp-rb-http")
        val ids = mutableListOf<String>()
        try {
            client.seedBlueprint(bp)
            ids += client.seed(bp, 3)
            val filter = EntityGraphFilter(listOf(bp), q = null)
            val graphEstimate = peakOf { it.graph(filter) }
            val errorsEstimate = peakOf { it.errors(filter, 1u) }
            val ledger = checkNotNull(app.attributes[ReadLedgerKey])
            // The request is admitted (exactly its estimate is free) and refused only when its response is charged.
            val graphSibling = ledger.open().apply { reserve(READ_BUDGET_BYTES - graphEstimate - ledger.inFlightBytes) }
            try {
                assertEquals(HttpStatusCode.TooManyRequests, client.get("/api/v1/entities/graph?blueprint=$bp").status)
            } finally {
                graphSibling.close()
            }
            val errorsSibling = ledger.open().apply { reserve(READ_BUDGET_BYTES - errorsEstimate - ledger.inFlightBytes) }
            try {
                assertEquals(HttpStatusCode.TooManyRequests, client.get("/api/v1/entities/errors?blueprint=$bp").status)
            } finally {
                errorsSibling.close()
            }
            // One body chunk more room and the very same request is answered: the refusal above was the response, not the admission.
            // Since 2.47.0 the admission estimate is the skeleton ratio, so the response DTO's own estimate (768 B for three nodes) no
            // longer fits the prepaid pool: the room is the estimate, one body chunk and that DTO charge (rounded up to 4 KiB).
            val roomy = ledger.open().apply {
                reserve(READ_BUDGET_BYTES - graphEstimate - CHARGED_BODY_CHUNK_BYTES - DTO_CHARGE_SLACK_BYTES - ledger.inFlightBytes)
            }
            try {
                assertEquals(HttpStatusCode.OK, client.get("/api/v1/entities/graph?blueprint=$bp").status)
            } finally {
                roomy.close()
            }
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/entities/graph?blueprint=$bp").status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/entities/errors?blueprint=$bp").status)
            assertEquals(0L, ledger.inFlightBytes)
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `Errors charges each subject's findings as it is built, so a findings-heavy report is refused early`() = testApplication {
        startApp()
        val client = seededClient("ent-rb-findings", UserRole.ADMIN)
        val bp = unique("bp-rb-findings")
        val ids = mutableListOf<String>()
        try {
            val created = client.seedBlueprint(bp).also { assertEquals(HttpStatusCode.Created, it.status) }.body<BlueprintResponse>()
            ids += client.seed(bp, FINDINGS_ENTITIES)
            // Then the blueprint grows 200 required properties: every stored entity now carries 200 REQUIRED_MISSING findings.
            val required = List(FINDINGS_REQUIRED) { "required-property-number-$it" }
            val stricter = BlueprintRequest(
                identifier = bp, title = "Usługi płatnicze",
                schema = BlueprintSchema(properties = required.associateWith { PropertyDefinition(type = "string") }, required = required),
            )
            assertEquals(HttpStatusCode.NoContent, client.putJson("/api/v1/blueprints/${created.id}", stricter).status)
            val filter = EntityGraphFilter(listOf(bp), q = null)

            // The admission estimate (rows only) is tiny; the findings are megabytes. A ledger that fits the first and not the second
            // refuses the DTO seam itself — before the findings list of the last subject is on the heap, not at the response.
            val capacity = 512L * 1024
            val ledger = ReadLedger(capacity = capacity)
            assertFailsWith<BadRequestException> { TestEntities.tunedService(readLedger = ledger).errors(filter, 1u) }
            assertEquals(0L, ledger.inFlightBytes)
            assertTrue(ledger.peak <= capacity, "the refusal is booked inside the ledger, never above it")
            // The same workspace is answered by a roomy ledger (so the refusal was the findings, not the rows).
            val roomy = ReadLedger()
            val report = TestEntities.tunedService(readLedger = roomy).errors(filter, 1u)
            assertEquals(
                FINDINGS_REQUIRED,
                report.entities.first { it.identifier == ids.first() }.findings.count { it.code == "REQUIRED_MISSING" },
            )
            assertTrue(roomy.peak > capacity, "the findings are what the read holds: peak ${roomy.peak}")
            // Beside a sibling the same read is the ordinary contention 429.
            val busy = ReadLedger(capacity = 4L * 1024 * 1024)
            val sibling = busy.open().apply { reserve(3584L * 1024) }
            try {
                assertFailsWith<TooManyRequestsException> { TestEntities.tunedService(readLedger = busy).errors(filter, 1u) }
            } finally {
                sibling.close()
            }
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    private companion object {
        const val DTO_CHARGE_SLACK_BYTES = 4096L
        const val FINDINGS_ENTITIES = 20
        const val FINDINGS_REQUIRED = 200
    }
}
