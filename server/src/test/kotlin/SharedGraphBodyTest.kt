package ch.nokillswit

import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.ENTITY_FULL_ROW_RATIO
import ch.nokillswit.entities.EntityGraph
import ch.nokillswit.entities.EntityGraphFilter
import ch.nokillswit.entities.EntityGraphNode
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.EntityServiceKey
import ch.nokillswit.entities.LoadedWorkspace
import ch.nokillswit.entities.RawEntityColumns
import ch.nokillswit.entities.RowLength
import ch.nokillswit.entities.SHARED_GRAPH_ROW_BYTES
import ch.nokillswit.entities.SHARED_QUERY_ROW_BYTES
import ch.nokillswit.entities.SharedGeneration
import ch.nokillswit.entities.SharedLease
import ch.nokillswit.entities.SharedRow
import ch.nokillswit.entities.graphBody
import ch.nokillswit.entities.sharedRowOf
import ch.nokillswit.infra.concurrency.CHARGED_BODY_CHUNK_BYTES
import ch.nokillswit.infra.concurrency.ChargedJsonBody
import ch.nokillswit.infra.concurrency.READ_BUDGET_BYTES
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.ReadWaitSettings
import ch.nokillswit.plugins.COMPRESSION_FLOOR_BYTES
import ch.nokillswit.plugins.picksGzip
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.testing.testApplication
import java.util.UUID
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The unfiltered Entity graph's body, encoded once per generation and kept with it (2.49.0, `entities/SharedWorkspace.kt`
 * `SharedGeneration.unfilteredGraphBody`, `.claude/docs/security.md` "The response of a whole-workspace read is built inside its
 * reservation"): the kept body is the unshared response byte for byte (route headers and gzip included), one revision encodes it once,
 * a write answers the new graph, every filter builds its own, and its bytes ride the generation's hold. The first five cases run the
 * real readers with the switch ON over the whole shared database (fixtures through the services, which bump; parity compares the two
 * paths at one revision, nothing is asserted absolutely); the last three drive one generation built over a hand-made hold on ONE
 * `runBlocking` thread, with gates instead of sleeps (`.claude/docs/testing.md`).
 */
class SharedGraphBodyTest {

    private val long = 60_000L
    private val unfiltered = EntityGraphFilter(emptyList(), null)

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun shared(ledger: ReadLedger = ReadLedger(), waitMillis: Long = 0) = TestEntities.tunedService(
        readLedger = ledger, readWaits = ReadWaitSettings(userMillis = waitMillis), sharedWorkspace = true,
    )

    private fun unshared() = TestEntities.tunedService()

    private fun blueprintRequest(identifier: String) = BlueprintRequest(
        identifier = identifier,
        title = "Graph body $identifier",
        schema = BlueprintSchema(properties = mapOf("note" to PropertyDefinition(type = "string"))),
        relations = mapOf("peer" to RelationDefinition(title = "Peer", target = identifier, required = false, many = true)),
    )

    private fun entityRequest(blueprint: String, identifier: String, peers: List<String> = emptyList()) = EntityRequest(
        blueprint = blueprint,
        identifier = identifier,
        title = "Zażółć $identifier",
        properties = buildJsonObject { put("note", "note of $identifier") },
        relations = buildJsonObject { put("peer", JsonArray(peers.map(::JsonPrimitive))) },
    )

    /** One blueprint and two linked entities, written through the services (which bump the revision). */
    private class Fixture(val bp: String, val ids: List<String>, val owner: UInt)

    private suspend fun fixture(prefix: String): Fixture {
        val owner = TestUsers.seed(uniqueEmail(prefix), "pw")
        val bp = unique(prefix)
        val (a, b) = listOf(unique("a"), unique("b"))
        TestBlueprints.service.create(blueprintRequest(bp), owner)
        TestEntities.service.create(entityRequest(bp, a), owner)
        TestEntities.service.create(entityRequest(bp, b, peers = listOf(a)), owner)
        return Fixture(bp, listOf(a, b), owner)
    }

    private suspend fun Fixture.remove(vararg extra: String) {
        TestEntities.remove(*(ids + extra).toTypedArray())
        TestBlueprints.remove(bp)
    }

    /** A lease at the current revision (the consistency model's order: ticket, revision, lease). */
    private suspend fun EntityService.leaseNow(): SharedLease {
        val workspace = assertNotNull(sharedWorkspace)
        val ticket = workspace.ticket()
        return assertNotNull(workspace.lease(TestOntologyRevision.current(), ticket, ReadWait.NONE))
    }

    private fun EntityService.builds(): Long = assertNotNull(sharedWorkspace).builds.get()

    private fun ByteArray.gunzip(): ByteArray = GZIPInputStream(inputStream()).use { it.readBytes() }

    @Test
    fun `the cached body is byte for byte the unshared response with the same content type and length and gzip when asked`() =
        testApplication {
            lateinit var app: Application
            configureApp("entityRead.sharedWorkspace" to "true")
            application { app = this }
            startApplication()
            TestRefTargets.ensure()
            val fx = fixture("sgb-http")
            try {
                val client = seededClient("sgb-http", UserRole.USER)
                val token = jsonClient().login(uniqueEmail("sgb-gzip").also { TestUsers.seed(it, "pw") }, "pw")
                assertEquals(HttpStatusCode.OK, token.status)
                val bearer = "Bearer ${token.body<LoginResponse>().token}"
                val plain = createClient { install(DefaultRequest) { header(HttpHeaders.Authorization, bearer) } }
                // The unshared response at this revision (the suite's services run with the switch off): nothing writes below.
                val expected = TestEntities.service.graphBody(unfiltered).toByteArray()

                for (attempt in listOf("encoded", "cached")) {
                    val response = client.get("/api/v1/entities/graph")
                    assertEquals(HttpStatusCode.OK, response.status, attempt)
                    assertEquals("application/json; charset=UTF-8", response.headers[HttpHeaders.ContentType], attempt)
                    assertEquals(expected.size.toString(), response.headers[HttpHeaders.ContentLength], attempt)
                    assertContentEquals(expected, response.readRawBytes(), attempt)
                }
                for (attempt in listOf("compressed", "kept")) {
                    val gzipped = plain.get("/api/v1/entities/graph") { header(HttpHeaders.AcceptEncoding, "gzip") }
                    assertEquals(HttpStatusCode.OK, gzipped.status, attempt)
                    assertEquals("gzip", gzipped.headers[HttpHeaders.ContentEncoding], attempt)
                    assertEquals(listOf("Accept-Encoding"), gzipped.headers.getAll(HttpHeaders.Vary), "exactly one Vary line: $attempt")
                    assertEquals("application/json; charset=UTF-8", gzipped.headers[HttpHeaders.ContentType], attempt)
                    val raw = gzipped.readRawBytes()
                    assertEquals(raw.size.toString(), gzipped.headers[HttpHeaders.ContentLength], "the bytes carry their length")
                    assertContentEquals(expected, raw.gunzip(), attempt)
                }
                // A client that refuses gzip, or names only identity, gets the identity bytes under the plugin's own label.
                val labels = mapOf("identity" to "identity", "gzip;q=0" to null, "br" to null)
                for ((accept, label) in labels) {
                    val identity = plain.get("/api/v1/entities/graph") { header(HttpHeaders.AcceptEncoding, accept) }
                    assertEquals(label, identity.headers[HttpHeaders.ContentEncoding], accept)
                    assertContentEquals(expected, identity.readRawBytes(), accept)
                }

                val service = app.attributes[EntityServiceKey]
                service.leaseNow().use { lease ->
                    assertTrue(lease.generation.keepsGraphBody)
                    assertEquals(1L, lease.generation.graphBodyBuilds.get(), "seven answers, one encode")
                    assertEquals(1L, lease.generation.gzipBuilds.get(), "two gzip answers, one compression")
                }
                assertEquals(1L, service.builds())
            } finally {
                fx.remove()
            }
        }

    @Test
    fun `unfiltered reads of one revision encode once`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("sgb-once")
        try {
            val service = shared(waitMillis = 10_000)
            // Arriving together: one reader builds the generation, one encodes the body, the others wait for it within their wait.
            val bodies = coroutineScope {
                List(4) { async(Dispatchers.IO) { service.graphBody(unfiltered, ReadWait(10_000)) } }.awaitAll()
            }
            val again = service.graphBody(unfiltered)
            bodies.forEach { assertSame(again, it, "the one kept body") }
            assertContentEquals(unshared().graphBody(unfiltered).toByteArray(), again.toByteArray())
            service.leaseNow().use { assertEquals(1L, it.generation.graphBodyBuilds.get()) }
            assertEquals(1L, service.builds())
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `a write between two unfiltered reads answers the new graph`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("sgb-write")
        val added = unique("added")
        try {
            val service = shared()
            val before = service.graphBody(unfiltered).toByteArray()
            service.create(entityRequest(fx.bp, added, peers = listOf(fx.ids[0])), fx.owner)
            val after = service.graphBody(unfiltered).toByteArray()
            val nodes = { body: ByteArray ->
                blueprintJson.decodeFromString(EntityGraph.serializer(), body.toString(Charsets.UTF_8)).nodes.map { it.identifier }
            }
            assertFalse(added in nodes(before))
            assertTrue(added in nodes(after), "the new entity is in the next unfiltered read")
            assertContentEquals(unshared().graphBody(unfiltered).toByteArray(), after)
            assertEquals(2L, service.builds())
        } finally {
            fx.remove(added)
        }
    }

    @Test
    fun `a blueprint, q, team or query parameter never serves or fills the cached body`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("sgb-filters")
        try {
            val service = shared()
            val twin = unshared()
            val everyBlueprint = TestBlueprints.rawRows().filter { !it.markedAsDeleted }.map { it.identifier }
            val filters = listOf(
                EntityGraphFilter(listOf(fx.bp), null),
                EntityGraphFilter(emptyList(), fx.ids[0]),
                EntityGraphFilter(emptyList(), null, team = unique("team")),
                EntityGraphFilter(emptyList(), null, query = "MATCH (s:`${fx.bp}`) RETURN s"),
                EntityGraphFilter(everyBlueprint, null),
            )
            for (filter in filters) {
                assertContentEquals(twin.graphBody(filter).toByteArray(), service.graphBody(filter).toByteArray(), "before: $filter")
            }
            service.leaseNow().use { lease ->
                assertFalse(lease.generation.keepsGraphBody, "no filtered read fills it")
                assertEquals(0L, lease.generation.graphBodyBuilds.get())
            }
            val kept = service.graphBody(unfiltered)
            for (filter in filters) {
                val body = service.graphBody(filter)
                assertNotSame(kept, body, "after: $filter")
                assertContentEquals(twin.graphBody(filter).toByteArray(), body.toByteArray(), "after: $filter")
            }
            service.leaseNow().use { assertEquals(1L, it.generation.graphBodyBuilds.get(), "only the unfiltered read encoded it") }
        } finally {
            fx.remove()
        }
    }

    @Test
    fun `the body's bytes ride the shared bytes and leave with the generation`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("sgb-bytes")
        val added = unique("added")
        try {
            val ledger = ReadLedger()
            val service = shared(ledger)
            service.graphBody(EntityGraphFilter(listOf(fx.bp), null))
            val generationBytes = ledger.sharedBytes
            assertTrue(generationBytes > 0)

            val body = service.graphBody(unfiltered)
            assertEquals(generationBytes + body.chargedBytes, ledger.sharedBytes, "the chunks moved onto the hold")
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes, "the read's own room was released; the body stays with the generation")
            val hold = service.leaseNow().use { it.generation.hold }
            assertEquals(ledger.sharedBytes, hold.bytes)

            // A write retires the idle generation: its bytes, the body's included, leave with it.
            service.create(entityRequest(fx.bp, added), fx.owner)
            service.graphBody(EntityGraphFilter(listOf(fx.bp), null))
            assertFalse(hold.isActive)
            service.leaseNow().use { lease ->
                assertFalse(lease.generation.keepsGraphBody)
                assertEquals(lease.generation.hold.bytes, ledger.sharedBytes)
            }
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes)

            // An eviction takes a kept body with the generation as well.
            service.graphBody(unfiltered)
            ledger.open().use { it.reserve(READ_BUDGET_BYTES - ledger.sharedBytes + 1) }
            assertEquals(0L, ledger.sharedBytes)
            assertEquals(0L, ledger.inFlightBytes)
        } finally {
            fx.remove(added)
        }
    }

    @Test
    fun `the gzip variant is compressed once per kept body, rides the hold and leaves with the generation`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("sgb-gzip")
        val added = unique("added")
        try {
            val ledger = ReadLedger()
            val service = shared(ledger)
            val identity = service.graphBody(unfiltered)
            assertNull(identity.gzipVariant, "no gzip reader yet: nothing compressed")
            val bodyBytes = ledger.sharedBytes
            val hold = service.leaseNow().use { it.generation.hold }

            val first = service.graphBody(unfiltered, gzip = true)
            val second = service.graphBody(unfiltered, gzip = true)
            assertSame(identity, first)
            assertSame(identity, second)
            val variant = assertNotNull(first.gzipVariant)
            assertContentEquals(identity.toByteArray(), variant.toByteArray().gunzip())
            assertEquals(bodyBytes + variant.chargedBytes, ledger.sharedBytes, "the compressed chunks moved onto the hold")
            assertEquals(ledger.sharedBytes, ledger.inFlightBytes, "the compressing reservation's room was released")
            service.leaseNow().use { assertEquals(1L, it.generation.gzipBuilds.get()) }

            // A write answers a NEW body and a NEW variant; the retired generation's bytes, the variant's included, are gone.
            service.create(entityRequest(fx.bp, added, peers = listOf(fx.ids[0])), fx.owner)
            val next = service.graphBody(unfiltered, gzip = true)
            assertNotSame(identity, next)
            val nextVariant = assertNotNull(next.gzipVariant)
            assertNotSame(variant, nextVariant)
            assertContentEquals(next.toByteArray(), nextVariant.toByteArray().gunzip())
            assertFalse(hold.isActive)
            service.leaseNow().use { lease ->
                assertEquals(1L, lease.generation.gzipBuilds.get(), "one compression for the new generation")
                assertEquals(lease.generation.hold.bytes, ledger.sharedBytes)
            }

            // An eviction takes body and variant together.
            ledger.open().use { it.reserve(READ_BUDGET_BYTES - ledger.sharedBytes + 1) }
            assertEquals(0L, ledger.sharedBytes)
            assertEquals(0L, ledger.inFlightBytes)
        } finally {
            fx.remove(added)
        }
    }

    @Test
    fun `a filtered read never compresses or keeps a variant`() = testApplication {
        usePostgresTestcontainer()
        val fx = fixture("sgb-gzip-filter")
        try {
            val service = shared()
            val filtered = service.graphBody(EntityGraphFilter(listOf(fx.bp), null), gzip = true)
            assertNull(filtered.gzipVariant)
            service.leaseNow().use { assertEquals(0L, it.generation.gzipBuilds.get()) }
        } finally {
            fx.remove()
        }
    }

    /**
     * The route's choice against the plugin's: the filtered graph is always compressed BY the plugin, the unfiltered one is answered by
     * the kept variant when [picksGzip] says gzip, so every `Accept-Encoding` must name the same `Content-Encoding` on both.
     */
    @Test
    fun `the route picks gzip exactly where the Compression plugin does`() = testApplication {
        configureApp("entityRead.sharedWorkspace" to "true")
        startApplication()
        TestRefTargets.ensure()
        val fx = fixture("sgb-parity")
        try {
            val token = jsonClient().login(uniqueEmail("sgb-parity").also { TestUsers.seed(it, "pw") }, "pw")
            val bearer = "Bearer ${token.body<LoginResponse>().token}"
            val plain = createClient { install(DefaultRequest) { header(HttpHeaders.Authorization, bearer) } }
            val headers = listOf(
                null, "gzip", "GZIP", "identity", "deflate", "br", "*", "gzip;q=0", "gzip;q=0, *", "*;q=0",
                "gzip, deflate", "deflate, gzip",
                "deflate;q=0.5, gzip", "deflate;q=1, gzip;q=0.9", "identity, gzip;q=0.5", "gzip, identity", "identity;q=0.5, gzip;q=0.9",
                "gzip;q=0.8, *;q=0.2", "*;q=0.1, gzip;q=0", "gzip, deflate, br",
            )
            for (accept in headers) {
                val asked: HttpRequestBuilder.() -> Unit = { accept?.let { header(HttpHeaders.AcceptEncoding, it) } }
                val viaPlugin = plain.get("/api/v1/entities/graph?blueprint=${fx.bp}", asked)
                val kept = plain.get("/api/v1/entities/graph", asked)
                val label = "Accept-Encoding: $accept"
                assertEquals(viaPlugin.headers[HttpHeaders.ContentEncoding], kept.headers[HttpHeaders.ContentEncoding], label)
                assertEquals(accept?.let(::picksGzip) == true, kept.headers[HttpHeaders.ContentEncoding] == "gzip", label)
                // One Vary line, whoever encoded it: the variant's equals what the plugin appends to its own answers.
                assertEquals(viaPlugin.headers.getAll(HttpHeaders.Vary), kept.headers.getAll(HttpHeaders.Vary), label)
                assertTrue((kept.headers.getAll(HttpHeaders.Vary) ?: emptyList()).size <= 1, label)
                // A body under the plugin's floor is answered identity even to a client asking gzip (the route builds no variant for it).
                val tiny = plain.get("/api/v1/entities/graph?blueprint=${fx.bp}&q=no-such-entity-zzz", asked)
                assertNotEquals("gzip", tiny.headers[HttpHeaders.ContentEncoding], label)
            }
        } finally {
            fx.remove()
        }
    }

    // The three cases below drive one generation over a hand-made hold of [HOLD] bytes, whose builder's lease stands for a reader's.

    private fun generation(ledger: ReadLedger, rows: List<SharedRow> = emptyList()): SharedGeneration {
        val hold = ledger.open().also { it.reserve(HOLD) }.also { it.charge(HOLD) }.settleShared {}
        return SharedGeneration(LoadedWorkspace(1, 1, rows, emptyList(), emptySet()), hold, 0)
    }

    /** One plain row of [octets] stored bytes: no relations, no team. */
    private fun row(octets: Long): SharedRow {
        val columns = RawEntityColumns(1u, 1u, "bp", "one", "One", null, null, """{"properties":{},"relations":{}}""", 0, 0, null)
        return sharedRowOf(columns, RowLength(1u, 1u, octets, octets))
    }

    /** An empty graph encoded into [reservation]: one chunk. */
    private fun encodeEmpty(reservation: ReadLedger.Reservation): ChargedJsonBody =
        ChargedJsonBody.encode(reservation, blueprintJson, EntityGraph.serializer(), EntityGraph(emptyList(), emptyList()))

    /** A graph of [nodes] plain nodes encoded into [reservation]: one chunk, over the plugin's 200-byte compression floor from 3 up. */
    private fun encodeNodes(reservation: ReadLedger.Reservation, nodes: Int = 3): ChargedJsonBody = ChargedJsonBody.encode(
        reservation, blueprintJson, EntityGraph.serializer(),
        EntityGraph(
            List(nodes) { EntityGraphNode("service|svc-$it", it.toUInt(), "service", "Service", "svc-$it", "Gateway $it", null, 0) },
            emptyList(),
        ),
    )

    /** A later gzip reader of the generation: the body is kept already, so nothing is encoded. */
    private suspend fun gzipAgain(ledger: ReadLedger, generation: SharedGeneration) {
        ledger.open(beside = generation.hold).use { reservation ->
            generation.unfilteredGraphBody(ledger, ReadWait.NONE, reservation, gzip = true) { error("kept") }
        }
    }

    private suspend fun until(condition: () -> Boolean) {
        withTimeout(5_000) { while (!condition()) yield() }
    }

    @Test
    fun `a reader that cannot take the body lock builds its own response and caches nothing`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 1_000_000)
        val generation = generation(ledger)
        val gate = CompletableDeferred<Unit>()
        val encoder = async {
            ledger.open(beside = generation.hold).use { reservation ->
                generation.unfilteredGraphBody(ledger, ReadWait(long), reservation) {
                    gate.await()
                    encodeEmpty(reservation)
                }
            }
        }
        until { generation.graphBodyBuilds.get() == 1L }
        // A reader that waits for the lock is served what the encoder keeps; one without a wait budget builds its own.
        val waiter = async {
            ledger.open(beside = generation.hold).use { generation.unfilteredGraphBody(ledger, ReadWait(long), it) { error("it waits") } }
        }
        yield()
        val own = ledger.open(beside = generation.hold).use { reservation ->
            generation.unfilteredGraphBody(ledger, ReadWait.NONE, reservation) { encodeEmpty(reservation) }
        }
        assertEquals(2L, generation.graphBodyBuilds.get())
        assertFalse(generation.keepsGraphBody, "the reader without the lock kept nothing")
        assertEquals(HOLD, ledger.sharedBytes)

        gate.complete(Unit)
        val kept = encoder.await()
        assertSame(kept, waiter.await())
        assertNotSame(kept, own)
        assertContentEquals(kept.toByteArray(), own.toByteArray())
        assertTrue(generation.keepsGraphBody)
        assertEquals(2L, generation.graphBodyBuilds.get())
        assertEquals(HOLD + kept.chargedBytes, ledger.sharedBytes)
        assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
        generation.hold.retire()
        generation.hold.release()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a body that would leave no room for a whole graph read or a scope read is served and not kept`() = runBlocking<Unit> {
        // One plain row: a scope read (a kibibyte a row) needs more room than a whole graph read beside the generation.
        val room = SHARED_QUERY_ROW_BYTES + ENTITY_FULL_ROW_RATIO * 10
        // Room for the body beside the hold, one byte short of room for the body AND the wider read beside it.
        val ledger = ReadLedger(capacity = HOLD + CHARGED_BODY_CHUNK_BYTES + room - 1)
        val generation = generation(ledger, listOf(row(octets = 10)))
        assertEquals(SHARED_GRAPH_ROW_BYTES + ENTITY_FULL_ROW_RATIO * 10, generation.graphRoom(generation.rows))
        assertEquals(room, generation.widestRoom)
        val reservation = ledger.open(beside = generation.hold)
        val body = generation.unfilteredGraphBody(ledger, ReadWait.NONE, reservation) { encodeEmpty(reservation) }
        assertTrue(body.size > 0, "served")
        assertFalse(generation.keepsGraphBody)
        assertEquals(HOLD, ledger.sharedBytes, "nothing moved onto the hold")
        assertEquals(HOLD + body.chargedBytes, ledger.inFlightBytes, "the reservation still holds its chunks")
        reservation.close()
        assertEquals(HOLD, ledger.inFlightBytes)
        generation.hold.retire()
        generation.hold.release()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a body finished after its generation was retired is served and not kept`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 1_000_000)
        val generation = generation(ledger)
        val reservation = ledger.open(beside = generation.hold)
        val body = generation.unfilteredGraphBody(ledger, ReadWait.NONE, reservation) {
            generation.hold.retire() // a newer revision retired it while the body was being encoded
            encodeEmpty(reservation)
        }
        assertTrue(body.size > 0, "served")
        assertFalse(generation.keepsGraphBody, "a retired hold adopts nothing")
        assertEquals(HOLD, ledger.sharedBytes, "retired, still leased: its own bytes only")
        reservation.close()
        assertEquals(HOLD, ledger.inFlightBytes)
        generation.hold.release()
        assertEquals(0L, ledger.sharedBytes)
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a body under the plugin's compression floor gets no variant`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 1_000_000)
        val generation = generation(ledger)
        val body = ledger.open(beside = generation.hold).use { reservation ->
            assertTrue(encodeNodes(reservation).size >= COMPRESSION_FLOOR_BYTES, "the other cases' body is over the floor")
            generation.unfilteredGraphBody(ledger, ReadWait.NONE, reservation, gzip = true) { encodeEmpty(reservation) }
        }
        assertTrue(body.size < COMPRESSION_FLOOR_BYTES, "an empty workspace's graph")
        assertTrue(generation.keepsGraphBody)
        gzipAgain(ledger, generation)
        assertNull(body.gzipVariant, "the plugin answers it identity, so the route does too")
        assertEquals(0L, generation.gzipBuilds.get())
    }

    @Test
    fun `a gzip variant with no room beside the generation is declined once and never retried`() = runBlocking<Unit> {
        // No rows: the wider read needs nothing. Room for the body beside the hold, one byte short of room for a body's worth more.
        val ledger = ReadLedger(capacity = HOLD + 2L * CHARGED_BODY_CHUNK_BYTES - 1)
        val generation = generation(ledger)
        val body = ledger.open(beside = generation.hold).use { reservation ->
            generation.unfilteredGraphBody(ledger, ReadWait.NONE, reservation, gzip = true) { encodeNodes(reservation) }
        }
        assertTrue(generation.keepsGraphBody)
        repeat(2) {
            gzipAgain(ledger, generation)
        }
        assertNull(body.gzipVariant)
        assertEquals(0L, generation.gzipBuilds.get(), "refused before compressing, and not asked again")
        assertEquals(HOLD + body.chargedBytes, ledger.sharedBytes)
    }

    @Test
    fun `a gzip variant refused for contention keeps nothing and the next gzip reader tries again`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = HOLD + 2L * CHARGED_BODY_CHUNK_BYTES)
        val generation = generation(ledger)
        val body = ledger.open(beside = generation.hold).use { reservation ->
            generation.unfilteredGraphBody(ledger, ReadWait.NONE, reservation) { encodeNodes(reservation) }
        }
        val refusals = ledger.refusals
        ledger.open().use { sibling ->
            sibling.reserve(1) // one byte short of the compressed chunk's room
            gzipAgain(ledger, generation)
            assertNull(body.gzipVariant, "the response is the plugin's")
            assertEquals(1L, generation.gzipBuilds.get())
            assertEquals(refusals, ledger.refusals, "a refusal nobody sees is not counted")
            assertEquals(HOLD + body.chargedBytes + 1, ledger.inFlightBytes, "the failed attempt held nothing")
        }
        gzipAgain(ledger, generation)
        val variant = assertNotNull(body.gzipVariant)
        assertEquals(2L, generation.gzipBuilds.get())
        assertEquals(HOLD + body.chargedBytes + variant.chargedBytes, ledger.sharedBytes)
        assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
    }

    @Test
    fun `a variant finished after its generation was retired is dropped`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 1_000_000)
        val generation = generation(ledger)
        val body = ledger.open(beside = generation.hold).use { reservation ->
            generation.unfilteredGraphBody(ledger, ReadWait.NONE, reservation) { encodeNodes(reservation) }
        }
        generation.hold.retire() // a newer revision retired it; this reader still holds its lease
        gzipAgain(ledger, generation)
        assertNull(body.gzipVariant, "a retired hold adopts nothing")
        assertEquals(HOLD + body.chargedBytes, ledger.sharedBytes)
        assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
        generation.hold.release()
        assertEquals(0L, ledger.inFlightBytes)
    }

    private companion object {
        const val HOLD = 100L
    }
}
