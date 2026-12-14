package ch.nokillswit.plugins

import io.ktor.http.HttpHeaders
import io.ktor.http.parseHeaderValue
import io.ktor.server.application.ApplicationCall

/**
 * The size under which the Compression plugin leaves a body alone (Ktor's `DEFAULT_MINIMAL_COMPRESSION_SIZE`, internal to the plugin and
 * not changed by `plugins/Http.kt`): a pre-compressed answer must not exist for a body the plugin would send as it is.
 */
internal const val COMPRESSION_FLOOR_BYTES: Long = 200

/** One encoder `Compression` is installed with (`plugins/Http.kt` keeps Ktor's defaults: gzip 1.0, deflate 0.9, identity 1.0). */
private class Encoder(val name: String, val priority: Double)

/**
 * The encoders in the order the plugin ranks ties in: it keeps them in a `HashMap` and sorts stably, so equal quality AND priority
 * resolve in the map's iteration order for these three keys — deflate, identity, gzip. At a tie `identity` therefore beats `gzip`
 * (`Accept-Encoding: *` and `gzip, identity` are answered unencoded, labelled `Content-Encoding: identity`).
 */
private val ENCODERS = listOf(Encoder("deflate", 0.9), Encoder("identity", 1.0), Encoder("gzip", 1.0))

/**
 * Whether the Compression plugin would answer a request carrying [acceptEncoding] with `gzip` — the choice a route needs to make
 * itself when it serves a pre-compressed body the plugin then skips (`ChargedJsonBody.gzipVariant`). It is the plugin's own rule: an
 * encoder is accepted at the quality its entry names, or at the `*` entry's when it has none, never at 0; the accepted ones are ranked
 * by quality, then by priority, then by [ENCODERS]' order, and the first wins. So `gzip;q=0`, a header naming only `identity` or
 * `deflate`, no header at all, `*` and `gzip, identity` (a tie `identity` wins) and `identity, gzip;q=0.5` are all NOT gzip (the plugin
 * leaves the body as it is or deflates it), while `gzip`, `gzip, deflate` and `deflate;q=0.5, gzip` are. `SharedGraphBodyTest` pins
 * this against the plugin on a battery of headers over HTTP, so a Ktor change to the rule fails there instead of mislabelling a response.
 */
internal fun picksGzip(acceptEncoding: String?): Boolean {
    if (acceptEncoding.isNullOrBlank()) return false
    val entries = parseHeaderValue(acceptEncoding)
    val star = entries.firstOrNull { it.value == "*" }
    val ranked = ENCODERS
        .mapNotNull { encoder ->
            val entry = entries.firstOrNull { it.value.equals(encoder.name, ignoreCase = true) } ?: star
            entry?.quality?.takeIf { it > 0 }?.let { encoder to it }
        }
        .sortedWith(compareByDescending<Pair<Encoder, Double>> { it.second }.thenByDescending { it.first.priority })
    return ranked.firstOrNull()?.first?.name == "gzip"
}

/** [picksGzip] for this request's `Accept-Encoding`. */
internal fun ApplicationCall.picksGzip(): Boolean = picksGzip(request.headers[HttpHeaders.AcceptEncoding])
