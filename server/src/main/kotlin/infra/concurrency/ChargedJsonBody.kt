package ch.nokillswit.infra.concurrency

import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.withCharset
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToStream
import java.io.OutputStream
import java.util.zip.GZIPOutputStream

/** The size of one buffer chunk, and so the granularity at which the encoded response is charged to the reservation. */
const val CHARGED_BODY_CHUNK_BYTES = 64 * 1024

/** A body held as 64 KiB chunks, the last one used up to [lastChunkLength]: what [ChargedJsonBody] and [GzipVariant] both are. */
internal class ChunkedBytes(val chunks: List<ByteArray>, val lastChunkLength: Int) {
    val size: Long = if (chunks.isEmpty()) 0L else (chunks.size - 1).toLong() * CHARGED_BODY_CHUNK_BYTES + lastChunkLength

    /** Every chunk at its full [CHARGED_BODY_CHUNK_BYTES], the last one included: what the encoder charged for it. */
    val chargedBytes: Long = chunks.size.toLong() * CHARGED_BODY_CHUNK_BYTES

    inline fun forEachChunk(action: (ByteArray, Int) -> Unit) {
        chunks.forEachIndexed { index, chunk -> action(chunk, if (index == chunks.lastIndex) lastChunkLength else chunk.size) }
    }

    fun toByteArray(): ByteArray {
        val out = ByteArray(Math.toIntExact(size))
        var offset = 0
        forEachChunk { chunk, length ->
            System.arraycopy(chunk, 0, out, offset, length)
            offset += length
        }
        return out
    }

    /** The response of these bytes under [code]: `application/json; charset=UTF-8`, the length known up front, plus [extraHeaders]. */
    fun toContent(code: HttpStatusCode, extraHeaders: Headers): OutgoingContent = object : OutgoingContent.WriteChannelContent() {
        override val contentType: ContentType = ContentType.Application.Json.withCharset(Charsets.UTF_8)
        override val contentLength: Long = size
        override val status: HttpStatusCode = code
        override val headers: Headers = extraHeaders

        override suspend fun writeTo(channel: ByteWriteChannel) {
            forEachChunk { chunk, length -> channel.writeFully(chunk, 0, length) }
        }
    }
}

/**
 * `Vary: Accept-Encoding` plus `Content-Encoding: gzip`: the second header makes the Compression plugin leave the bytes alone. Only a
 * pre-encoded answer carries a `Vary` of its own: whatever the plugin encodes gets its own (it appends to the original's), so naming it
 * on the plain content would answer it twice.
 */
private val GZIP_HEADERS: Headers = Headers.build {
    append(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
    append(HttpHeaders.ContentEncoding, "gzip")
}

/**
 * The gzip encoding of one [ChargedJsonBody] (`.claude/docs/security.md` "The response of a whole-workspace read is built inside its
 * reservation"), compressed ONCE and kept beside the body it came from: [toContent] answers the finished bytes with
 * `Content-Encoding: gzip` and the exact `Content-Length`, which the Compression plugin does not encode again (it skips any content
 * that already names a `Content-Encoding`). Its chunks are charged exactly as the body's are, so the shared hold adopts them the same way.
 */
class GzipVariant internal constructor(private val bytes: ChunkedBytes) {
    /** The compressed size in bytes — what `Content-Length` says. */
    val size: Long get() = bytes.size

    /** The bytes the compression charged: every chunk at its full [CHARGED_BODY_CHUNK_BYTES]. */
    val chargedBytes: Long get() = bytes.chargedBytes

    /** The compressed body as one array — a test seam; the route answers [toContent], which never concatenates. */
    fun toByteArray(): ByteArray = bytes.toByteArray()

    /** The pre-encoded response under [code]: the body's content type, `Content-Encoding: gzip`, `Vary: Accept-Encoding`. */
    fun toContent(code: HttpStatusCode): OutgoingContent = bytes.toContent(code, GZIP_HEADERS)
}

/**
 * A JSON response encoded INTO the read ledger (`.claude/docs/security.md` "The response of a whole-workspace read is built
 * inside its reservation"): [encode] writes the value as UTF-8 into 64 KiB chunks and charges the [ReadLedger.Reservation] for each
 * chunk BEFORE allocating it, so a response that outweighs the estimate the read was admitted at is refused like any other ledger
 * overrun (`ReadBudgetExceeded`, from inside the encoder, unchanged) instead of being built unaccounted as one `String`. The chunks
 * are the finished body: [toContent] answers them as they are (no further copy), with the exact `Content-Length`.
 */
class ChargedJsonBody private constructor(private val bytes: ChunkedBytes) {
    /** The encoded size in bytes — what `Content-Length` says when the answer is not compressed. */
    val size: Long get() = bytes.size

    /**
     * The bytes [encode] charged for this body: every chunk at its full [CHARGED_BODY_CHUNK_BYTES], the last one included (2.49.0, what
     * the shared workspace moves onto its hold when it keeps the unfiltered graph's body).
     */
    val chargedBytes: Long get() = bytes.chargedBytes

    /**
     * The gzip encoding kept beside this body, or null (none was asked for, the body is not one a generation keeps, or the room beside
     * it was refused). Set once by the generation that keeps the body ([keepGzip]), never cleared: it leaves with the body.
     */
    @Volatile
    var gzipVariant: GzipVariant? = null
        private set

    /** The body as one array — a test seam; the route answers [toContent], which never concatenates. */
    fun toByteArray(): ByteArray = bytes.toByteArray()

    /**
     * The response: `application/json; charset=UTF-8` (the header `TextContent` of `respondEntity` sends today) under [code], with
     * the body length known up front. A `WriteChannelContent`, so the Compression plugin encodes it like
     * any other body — unless [gzip] is true AND a [gzipVariant] is kept, when the pre-encoded bytes are answered instead (the caller
     * decides [gzip] by the request's `Accept-Encoding` exactly as the plugin would).
     */
    fun toContent(code: HttpStatusCode, gzip: Boolean = false): OutgoingContent =
        (if (gzip) gzipVariant else null)?.toContent(code) ?: bytes.toContent(code, Headers.Empty)

    /**
     * Compresses this body into chunks charged to [reservation] (each BEFORE it is allocated, a refusal surfacing as the ledger's own
     * `ReadBudgetExceeded`) and returns the variant WITHOUT attaching it: the generation that keeps this body books the bytes on its
     * hold first, and only then calls [keepGzip].
     */
    fun gzip(reservation: ReadLedger.Reservation): GzipVariant {
        val sink = ChargingChunkStream(reservation)
        GZIPOutputStream(sink, CHARGED_BODY_CHUNK_BYTES).use { out -> bytes.forEachChunk { chunk, length -> out.write(chunk, 0, length) } }
        return GzipVariant(sink.finish())
    }

    /** Attaches the [variant] whose chunks the generation's hold now carries. */
    internal fun keepGzip(variant: GzipVariant) {
        gzipVariant = variant
    }

    companion object {
        /**
         * Encodes [value] with [json] into chunks charged to [reservation]. A [ReadBudgetExceeded] from a charge propagates out of
         * the encoder unchanged (the stream is the only thing that throws it); nothing is retained by a failed encode.
         */
        @OptIn(ExperimentalSerializationApi::class)
        fun <T> encode(reservation: ReadLedger.Reservation, json: Json, serializer: SerializationStrategy<T>, value: T): ChargedJsonBody {
            val sink = ChargingChunkStream(reservation)
            json.encodeToStream(serializer, value, sink)
            return ChargedJsonBody(sink.finish())
        }
    }

    /**
     * Builds `{"<first>":[…],"<second>":[…]}` ONE ELEMENT AT A TIME (the conversion export): each element is encoded and charged as it is
     * added, so the caller keeps no element alive beyond its own turn, and the finished bytes are exactly what [encode] answers for the
     * same object. The second array is buffered beside the body and copied in by [finish], so keep the larger array first.
     */
    class TwoArrays(reservation: ReadLedger.Reservation, private val json: Json, first: String, private val second: String) {
        private val body = ChargingChunkStream(reservation)
        private val tail = ChargingChunkStream(reservation)
        private var firstEmpty = true
        private var secondEmpty = true

        init {
            body.writeText("{\"$first\":[")
        }

        fun <T> addFirst(serializer: SerializationStrategy<T>, value: T) {
            add(body, firstEmpty, serializer, value)
            firstEmpty = false
        }

        fun <T> addSecond(serializer: SerializationStrategy<T>, value: T) {
            add(tail, secondEmpty, serializer, value)
            secondEmpty = false
        }

        fun finish(): ChargedJsonBody {
            body.writeText("],\"$second\":[")
            tail.finish().forEachChunk { chunk, length -> body.write(chunk, 0, length) }
            body.writeText("]}")
            return ChargedJsonBody(body.finish())
        }

        @OptIn(ExperimentalSerializationApi::class)
        private fun <T> add(sink: ChargingChunkStream, empty: Boolean, serializer: SerializationStrategy<T>, value: T) {
            if (!empty) sink.writeText(",")
            json.encodeToStream(serializer, value, sink)
        }
    }

    private class ChargingChunkStream(private val reservation: ReadLedger.Reservation) : OutputStream() {
        private val chunks = ArrayList<ByteArray>()
        private var current = ByteArray(0)
        private var position = 0

        override fun write(b: Int) {
            writeByte(b.toByte())
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var offset = off
            var remaining = len
            while (remaining > 0) {
                if (position == current.size) nextChunk()
                val step = minOf(remaining, current.size - position)
                System.arraycopy(b, offset, current, position, step)
                position += step
                offset += step
                remaining -= step
            }
        }

        fun writeText(text: String) {
            write(text.encodeToByteArray())
        }

        private fun writeByte(value: Byte) {
            if (position == current.size) nextChunk()
            current[position++] = value
        }

        /** Charges the next chunk BEFORE allocating it: a refusal leaves nothing newly held. */
        private fun nextChunk() {
            reservation.charge(CHARGED_BODY_CHUNK_BYTES.toLong())
            current = ByteArray(CHARGED_BODY_CHUNK_BYTES)
            chunks.add(current)
            position = 0
        }

        fun finish(): ChunkedBytes = ChunkedBytes(chunks, position)
    }
}
