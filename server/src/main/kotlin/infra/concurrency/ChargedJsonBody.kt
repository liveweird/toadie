package ch.nokillswit.infra.concurrency

import io.ktor.http.ContentType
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

/** The size of one buffer chunk, and so the granularity at which the encoded response is charged to the reservation. */
const val CHARGED_BODY_CHUNK_BYTES = 64 * 1024

/**
 * A JSON response encoded INTO the read ledger (`.claude/docs/security.md` "The response of a whole-workspace read is built
 * inside its reservation"): [encode] writes the value as UTF-8 into 64 KiB chunks and charges the [ReadLedger.Reservation] for each
 * chunk BEFORE allocating it, so a response that outweighs the estimate the read was admitted at is refused like any other ledger
 * overrun (`ReadBudgetExceeded`, from inside the encoder, unchanged) instead of being built unaccounted as one `String`. The chunks
 * are the finished body: [toContent] answers them as they are (no further copy), with the exact `Content-Length`.
 */
class ChargedJsonBody private constructor(private val chunks: List<ByteArray>, private val lastChunkLength: Int) {
    /** The encoded size in bytes — what `Content-Length` says when the answer is not compressed. */
    val size: Long = if (chunks.isEmpty()) 0L else (chunks.size - 1).toLong() * CHARGED_BODY_CHUNK_BYTES + lastChunkLength

    /**
     * The bytes [encode] charged for this body: every chunk at its full [CHARGED_BODY_CHUNK_BYTES], the last one included (2.49.0, what
     * the shared workspace moves onto its hold when it keeps the unfiltered graph's body).
     */
    val chargedBytes: Long = chunks.size.toLong() * CHARGED_BODY_CHUNK_BYTES

    /** The body as one array — a test seam; the route answers [toContent], which never concatenates. */
    fun toByteArray(): ByteArray {
        val out = ByteArray(Math.toIntExact(size))
        var offset = 0
        forEachChunk { chunk, length ->
            System.arraycopy(chunk, 0, out, offset, length)
            offset += length
        }
        return out
    }

    /**
     * The response: `application/json; charset=UTF-8` (the header `TextContent` of `respondEntity` sends today) under [code], with
     * the body length known up front. A `WriteChannelContent`, so the Compression plugin encodes it like any other body.
     */
    fun toContent(code: HttpStatusCode): OutgoingContent = object : OutgoingContent.WriteChannelContent() {
        override val contentType: ContentType = ContentType.Application.Json.withCharset(Charsets.UTF_8)
        override val contentLength: Long = size
        override val status: HttpStatusCode = code

        override suspend fun writeTo(channel: ByteWriteChannel) {
            forEachChunk { chunk, length -> channel.writeFully(chunk, 0, length) }
        }
    }

    private inline fun forEachChunk(action: (ByteArray, Int) -> Unit) {
        chunks.forEachIndexed { index, chunk -> action(chunk, if (index == chunks.lastIndex) lastChunkLength else chunk.size) }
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
            return sink.finish()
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

        fun finish(): ChargedJsonBody = ChargedJsonBody(chunks, position)
    }
}
