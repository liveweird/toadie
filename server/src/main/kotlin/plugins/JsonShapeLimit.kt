package ch.nokillswit.plugins

import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.validation.JsonShapeVerdict
import ch.nokillswit.infra.validation.scanJsonShape
import io.ktor.http.BadContentTypeFormatException
import io.ktor.http.ContentType
import io.ktor.server.application.Application
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.request.contentType
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readBuffer
import java.io.InputStream
import java.nio.charset.Charset
import kotlinx.io.Source
import kotlinx.io.readByteArray

/**
 * Nesting depth a JSON request body decoded by `call.receive` may reach (2.42.2). A legitimate document nests a handful of levels
 * (an aggregation's `query` rules are capped at `MAX_QUERY_DEPTH` 10 combinators, about 30 JSON levels; the import wrapper adds
 * three); 128 leaves a wide margin while keeping every recursive encoder downstream far from the stack limit. An entity stored
 * before 2.42.2 that nests deeper than about 125 levels can therefore no longer be PUT, synced or re-imported through REST. The
 * MCP `import_entities` tool allows 512 (`MCP_MAX_JSON_DEPTH`, `integration/McpBodyScan.kt`), so a document stored through it
 * may nest deeper than the REST routes accept back. The MCP `bulk_change_entities` tool's `value` is NOT such a gap: the shared
 * `requireBulkShape` (`entities/EntityBulk.kt`) holds it to this REST depth (less the one wrapper level), for both surfaces.
 */
const val API_MAX_JSON_DEPTH = 128

/**
 * JSON values (every scalar, object and array; keys excluded) one such BODY may hold, in total. A parsed tree costs about 70 B a
 * value, so 200,000 bounds one request's tree to roughly 14 MiB (the heap is the reason it is not raised). It sits above every
 * legitimate SINGLE-document extreme: the 131,072 `0,` literals a maximal 256 KiB entity or blueprint document can hold
 * (`MAX_ENTITY_DOCUMENT_BYTES`, `MAX_BLUEPRINT_DEFINITION_BYTES`), the 100,000 values the MCP scan allows a whole 200-document
 * import (`MCP_MAX_JSON_VALUES`), and the layout documents (at most 1,000 positions and 1,000 collapsed ids, about 4,000 values).
 * It is an AGGREGATE limit, not a per-document one: a batch of 200 entities with a 1,001-element array each (about 1 MB) is over it
 * and is refused whole, so a larger import is split into several requests. Without a cap a 10 MiB body of `0,` builds a ~360 MiB
 * tree before any size check.
 */
const val API_MAX_JSON_VALUES = 200_000

/** What an over-deep body answers: fixed text naming the limit, nothing of the body echoed. */
const val JSON_DEPTH_REFUSAL = "Request body is nested deeper than $API_MAX_JSON_DEPTH levels"

/**
 * What an over-wide body answers: fixed text naming the limit (it counts the WHOLE body, so a batch of many documents hits it
 * long before any one document would) and the remedy, nothing of the body echoed.
 */
const val JSON_VALUES_REFUSAL =
    "Request body holds more than $API_MAX_JSON_VALUES JSON values in total; split a larger batch into several requests"

/** A JSON request charset other than UTF-8 (the scan works on UTF-8 bytes; see [scanJsonShape]). */
const val JSON_CHARSET_REFUSAL = "JSON request bodies must be UTF-8"

/** Any failure reading or decoding the body stream (a truncated or invalid `Content-Encoding` stream, an aborted upload). */
const val BODY_UNREADABLE = "Request body could not be read"

/** Receive types that stream the body to a caller that bounds its OWN read (the integration readers, `receiveBoundedBytes`). */
private val RAW_STREAM_TYPES = setOf(ByteReadChannel::class, InputStream::class, Source::class)

/**
 * Structural scan of every JSON request body a route decodes through `call.receive` (2.42.2): the raw bytes are scanned for
 * nesting depth and value count BEFORE ContentNegotiation builds a tree, and a breach is a `400` ([JSON_DEPTH_REFUSAL] or
 * [JSON_VALUES_REFUSAL]). It is keyed on the BODY, never the path (a path-keyed rule was bypassed by `//api/…` and `/%65ntities`):
 * an `application/json` or `+json` content type and a receive type that is not a raw stream. A `charset` other than UTF-8 is
 * refused first (`400` [JSON_CHARSET_REFUSAL]; no `415` exists in the problem vocabulary), since the byte scan would desync from
 * a UTF-16 decoder. UTF-8 only is a decision: `US-ASCII` and `ISO-8859-1` are refused too. Non-JSON content types are not scanned.
 *
 * Raw-stream receivers (`receiveChannel`, `receiveStream`) are skipped on purpose: they cap and count what they buffer
 * themselves, with their own answer order (the conformance attestation and re-check 64 KiB streaming cap answers `413` first,
 * `.claude/docs/conformance.md`; the integration readers' `receiveBoundedBytes`).
 *
 * It runs in the receive pipeline, so it is reached exactly where `call.receive` is: after authentication and the handler's own
 * guards (401 and 403 keep winning) and at the position a malformed body's `400` already has (before a PUT's 404, as that `400`
 * does). The replay hands ContentNegotiation the same bytes, so every decode rule is unchanged. Receive transforms run in
 * INSTALL order: what is load-bearing is that [configureJsonShapeLimit] is registered BEFORE `configureSerialization`
 * (ContentNegotiation must see the replayed bytes). It follows `configureHttp` because Compression's request decoding (capped
 * at the global ceiling) is its own earlier receive transform, so the bytes scanned are the DECODED ones.
 */
val JsonShapeLimit = createApplicationPlugin("JsonShapeLimit") {
    onCallReceive { call ->
        if (call.request.hasJsonContentType()) {
            transformBody { body ->
                if (requestedType?.type in RAW_STREAM_TYPES) return@transformBody body
                call.request.requireUtf8Json()
                val bytes = body.readBounded()
                when (scanJsonShape(bytes, API_MAX_JSON_DEPTH, API_MAX_JSON_VALUES)) {
                    JsonShapeVerdict.TooDeep -> throw BadRequestException(JSON_DEPTH_REFUSAL)
                    JsonShapeVerdict.TooManyValues, JsonShapeVerdict.TooManyMessages -> throw BadRequestException(JSON_VALUES_REFUSAL)
                    JsonShapeVerdict.Ok -> Unit
                }
                ByteReadChannel(bytes)
            }
        }
    }
}

/** Installs [JsonShapeLimit]; registered in `application.yaml` before `configureSerialization` (load-bearing, see above). */
fun Application.configureJsonShapeLimit() {
    install(JsonShapeLimit)
}

private fun io.ktor.server.request.ApplicationRequest.hasJsonContentType(): Boolean {
    val type = try {
        contentType()
    } catch (_: BadContentTypeFormatException) {
        return false
    }
    return type.match(ContentType.Application.Json) || (type.contentType == "application" && type.contentSubtype.endsWith("+json"))
}

private fun io.ktor.server.request.ApplicationRequest.requireUtf8Json() {
    val declared = contentType().parameter("charset")?.trim('"') ?: return
    val charset = runCatching { Charset.forName(declared) }.getOrNull()
    if (charset != Charsets.UTF_8) throw BadRequestException(JSON_CHARSET_REFUSAL)
}

/**
 * The whole body, at most the global ceiling + 1 byte. The channel's own close cause is rethrown after the read: a channel closed
 * by the decoded-size cap or a broken `Content-Encoding` stream can still hand back the bytes read so far, and a scan of a
 * truncated body would pass it on as if it were whole. A decoded-size breach stays a `PayloadTooLargeException` (`413`); every
 * other read or decode failure is the fixed [BODY_UNREADABLE] `400` (never a class name, never a stack trace, never a `500`).
 */
private suspend fun ByteReadChannel.readBounded(): ByteArray = catchingFailures(
    block = {
        val bytes = readBuffer(MAX_REQUEST_BODY_BYTES + 1).readByteArray()
        closedCause?.let { throw it }
        if (bytes.size > MAX_REQUEST_BODY_BYTES) throw PayloadTooLargeException(MAX_REQUEST_BODY_BYTES)
        bytes
    },
    onFailure = { e ->
        when {
            e is PayloadTooLargeException -> throw e
            e.hasPayloadTooLargeCause() -> throw PayloadTooLargeException(MAX_REQUEST_BODY_BYTES)
            else -> throw BadRequestException(BODY_UNREADABLE)
        }
    },
)

private fun Throwable.hasPayloadTooLargeCause(): Boolean = generateSequence(this) { it.cause }.any { it is PayloadTooLargeException }
