package ch.nokillswit

import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityGraph
import ch.nokillswit.entities.EntityGraphEdge
import ch.nokillswit.entities.EntityGraphNode
import ch.nokillswit.infra.concurrency.CHARGED_BODY_CHUNK_BYTES
import ch.nokillswit.infra.concurrency.ChargedJsonBody
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.io.readByteArray
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure tests of `infra/concurrency/ChargedJsonBody.kt` (`.claude/docs/security.md` "The response of a whole-workspace read is built
 * inside its reservation"): the chunked, ledger-charged encoding is byte-for-byte what `blueprintJson.encodeToString` would send, at
 * any size and for any character, and a refusal while charging surfaces unchanged with nothing left held. No database.
 */
class ChargedJsonBodyTest {

    private fun node(index: Int, title: String) = EntityGraphNode(
        id = "service|svc-$index",
        entityId = index.toUInt(),
        blueprint = "service",
        blueprintTitle = "Usługa",
        identifier = "svc-$index",
        title = title,
        icon = null,
        findings = index % 3,
    )

    private fun graph(nodes: Int, title: (Int) -> String) = EntityGraph(
        nodes = List(nodes) { node(it, title(it)) },
        edges = List(nodes / 2) { EntityGraphEdge("service|svc-$it", "service|svc-${it + 1}", "dependsOn", listOf("composition"), false) },
    )

    private fun encoded(value: EntityGraph, ledger: ReadLedger = ReadLedger(capacity = 64L * 1024 * 1024)): ByteArray =
        ledger.open().use { ChargedJsonBody.encode(it, blueprintJson, EntityGraph.serializer(), value).toByteArray() }

    @Test
    fun `an ASCII body is byte-identical to the string encoding`() {
        val value = graph(3) { "Payment gateway $it" }
        assertContentEquals(blueprintJson.encodeToString(EntityGraph.serializer(), value).toByteArray(Charsets.UTF_8), encoded(value))
    }

    @Test
    fun `a non-Latin-1 body is byte-identical to the string encoding - Polish, CJK and a surrogate pair`() {
        val value = graph(4) { listOf("Zażółć gęślą jaźń", "支払いゲートウェイ", "Płatności 😀 ✓", "Łódź – Żółwie")[it] }
        val expected = blueprintJson.encodeToString(EntityGraph.serializer(), value).toByteArray(Charsets.UTF_8)
        assertTrue(expected.size > value.nodes.sumOf { it.title.length }, "multi-byte characters are really in the body")
        assertContentEquals(expected, encoded(value))
    }

    @Test
    fun `a body spanning many chunks stays identical whatever falls on a chunk boundary`() {
        // Two-byte characters throughout: some code point straddles every 64 KiB boundary at one of the shifts.
        for (shift in 0..1) {
            val value = graph(2_500) { "Ż".repeat(5 + shift) + "ółć $it" }
            val expected = blueprintJson.encodeToString(EntityGraph.serializer(), value).toByteArray(Charsets.UTF_8)
            assertTrue(expected.size > 3 * CHARGED_BODY_CHUNK_BYTES, "the fixture spans several chunks")
            assertContentEquals(expected, encoded(value))
        }
    }

    @Test
    fun `the body is charged one chunk at a time and released with the reservation`() {
        val value = graph(2_500) { "Usługa $it" }
        val ledger = ReadLedger(capacity = 64L * 1024 * 1024)
        val size = ledger.open().use { reservation ->
            val body = ChargedJsonBody.encode(reservation, blueprintJson, EntityGraph.serializer(), value)
            val chunks = (body.size + CHARGED_BODY_CHUNK_BYTES - 1) / CHARGED_BODY_CHUNK_BYTES
            assertEquals(chunks * CHARGED_BODY_CHUNK_BYTES, reservation.charged, "every chunk, and nothing else, is charged")
            assertEquals(chunks * CHARGED_BODY_CHUNK_BYTES, ledger.inFlightBytes, "nothing prepaid: the shared total moved by the chunks")
            body.size
        }
        assertEquals(0L, ledger.inFlightBytes)
        assertEquals(blueprintJson.encodeToString(EntityGraph.serializer(), value).toByteArray(Charsets.UTF_8).size.toLong(), size)
    }

    @Test
    fun `a charge refused while encoding surfaces unchanged and leaves nothing held`() {
        val value = graph(2_500) { "Usługa $it" }
        // Alone: the first chunk fits, the body does not - the reader's own request.
        val alone = ReadLedger(capacity = 2L * CHARGED_BODY_CHUNK_BYTES)
        val own = assertFailsWith<ReadBudgetExceeded> { encoded(value, alone) }
        assertTrue(own.ownRequest)
        assertEquals(0L, alone.inFlightBytes)
        // Beside a sibling holding the rest, the same body is contention.
        val busy = ReadLedger(capacity = 64L * 1024 * 1024)
        val sibling = busy.open().apply { reserve(64L * 1024 * 1024 - CHARGED_BODY_CHUNK_BYTES) }
        try {
            val contention = assertFailsWith<ReadBudgetExceeded> { encoded(value, busy) }
            assertEquals(false, contention.ownRequest)
        } finally {
            sibling.close()
        }
        assertEquals(0L, busy.inFlightBytes)
    }

    @Test
    fun `a recycled reservation encodes inside the room it already holds`() {
        val value = graph(3) { "Usługa $it" }
        val ledger = ReadLedger(capacity = 64L * 1024 * 1024)
        ledger.open().use { reservation ->
            reservation.reserve(8L * CHARGED_BODY_CHUNK_BYTES)
            reservation.recycle()
            ChargedJsonBody.encode(reservation, blueprintJson, EntityGraph.serializer(), value)
            assertEquals(8L * CHARGED_BODY_CHUNK_BYTES, ledger.inFlightBytes, "the one chunk drew the recycled room, not new bytes")
            assertEquals(0L, reservation.overflow)
        }
    }

    @Test
    fun `the content carries the status, the JSON content type, the exact length and the same bytes`() = runBlocking {
        val value = graph(2_500) { "Usługa $it" }
        val ledger = ReadLedger(capacity = 64L * 1024 * 1024)
        val body = ledger.open().use { ChargedJsonBody.encode(it, blueprintJson, EntityGraph.serializer(), value) }
        val content = body.toContent(HttpStatusCode.OK) as OutgoingContent.WriteChannelContent
        assertEquals(HttpStatusCode.OK, content.status)
        assertEquals(ContentType.Application.Json.withParameter("charset", "UTF-8"), content.contentType)
        assertEquals(body.size, content.contentLength)
        val channel = ByteChannel()
        val received = async { channel.readBuffer().readByteArray() }
        content.writeTo(channel)
        channel.close()
        assertContentEquals(body.toByteArray(), received.await())
        assertEquals(body.size, received.await().size.toLong())
    }

    private fun ByteArray.gunzip(): ByteArray = GZIPInputStream(inputStream()).use { it.readBytes() }

    @Test
    fun `the gzip variant decompresses to the body, is charged by the chunk and answers with its own headers`() = runBlocking {
        val value = graph(2_500) { "Usługa $it" }
        val ledger = ReadLedger(capacity = 64L * 1024 * 1024)
        val body = ledger.open().use { ChargedJsonBody.encode(it, blueprintJson, EntityGraph.serializer(), value) }
        val variant = ledger.open().use { reservation ->
            val gzipped = body.gzip(reservation)
            assertEquals(gzipped.chargedBytes, reservation.charged, "every compressed chunk, and nothing else, is charged")
            gzipped
        }
        assertEquals(0L, ledger.inFlightBytes, "released with the reservation")
        assertContentEquals(body.toByteArray(), variant.toByteArray().gunzip())
        assertTrue(variant.size < body.size / 4, "the JSON compresses well: ${variant.size} of ${body.size}")
        assertNull(body.gzipVariant, "compressing does not attach: the generation books the bytes first")

        // Not attached, or not asked for: the identity answer, which the Compression plugin may still encode.
        for (content in listOf(body.toContent(HttpStatusCode.OK), body.toContent(HttpStatusCode.OK, gzip = true))) {
            assertNull(content.headers[HttpHeaders.Vary], "the plugin adds its own Vary: a second line would double it")
            assertNull(content.headers[HttpHeaders.ContentEncoding])
            assertEquals(body.size, content.contentLength)
        }
        body.keepGzip(variant)
        assertEquals(body.size, body.toContent(HttpStatusCode.OK).contentLength, "identity stays identity")
        assertNull(body.toContent(HttpStatusCode.OK).headers[HttpHeaders.ContentEncoding])

        val content = body.toContent(HttpStatusCode.OK, gzip = true) as OutgoingContent.WriteChannelContent
        assertEquals(HttpStatusCode.OK, content.status)
        assertEquals("gzip", content.headers[HttpHeaders.ContentEncoding], "the plugin skips content that names its encoding")
        assertEquals(listOf("Accept-Encoding"), content.headers.getAll(HttpHeaders.Vary), "exactly one Vary line")
        assertEquals(ContentType.Application.Json.withParameter("charset", "UTF-8"), content.contentType)
        assertEquals(variant.size, content.contentLength)
        val channel = ByteChannel()
        val received = async { channel.readBuffer().readByteArray() }
        content.writeTo(channel)
        channel.close()
        assertContentEquals(variant.toByteArray(), received.await())
    }

    @Test
    fun `a charge refused while compressing surfaces unchanged`() {
        val value = graph(2_500) { "Usługa $it" }
        val body = ReadLedger(capacity = 64L * 1024 * 1024).open().use {
            ChargedJsonBody.encode(it, blueprintJson, EntityGraph.serializer(), value)
        }
        val tiny = ReadLedger(capacity = CHARGED_BODY_CHUNK_BYTES.toLong() / 2)
        tiny.open().use { reservation ->
            assertFailsWith<ReadBudgetExceeded> { body.gzip(reservation) }
        }
        assertEquals(0L, tiny.inFlightBytes)
    }

    private fun arrays(value: EntityGraph, ledger: ReadLedger = ReadLedger()): ByteArray = ledger.open().use { reservation ->
        val body = ChargedJsonBody.TwoArrays(reservation, blueprintJson, first = "nodes", second = "edges")
        // Interleaved, as the conversion export adds them: an element of each array in turn.
        for (index in 0 until maxOf(value.nodes.size, value.edges.size)) {
            value.nodes.getOrNull(index)?.let { body.addFirst(EntityGraphNode.serializer(), it) }
            value.edges.getOrNull(index)?.let { body.addSecond(EntityGraphEdge.serializer(), it) }
        }
        body.finish().toByteArray()
    }

    @Test
    fun `two arrays written one element at a time are byte-identical to the whole object - empty, small and over many chunks`() {
        val empty = EntityGraph(emptyList(), emptyList())
        for (value in listOf(empty, graph(1) { "a" }, graph(3) { "Łódź 😀 $it" }, graph(4_000) { "Żółw $it" })) {
            assertContentEquals(encoded(value), arrays(value))
        }
    }

    @Test
    fun `two arrays are refused in the middle by a full ledger, with nothing left held`() {
        val ledger = ReadLedger(capacity = 3L * CHARGED_BODY_CHUNK_BYTES)
        assertFailsWith<ReadBudgetExceeded> { arrays(graph(4_000) { "Payment gateway $it" }, ledger) }
        assertEquals(0L, ledger.inFlightBytes)
    }
}
