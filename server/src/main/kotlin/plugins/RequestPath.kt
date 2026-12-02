package ch.nokillswit.plugins

import io.ktor.http.URLDecodeException
import io.ktor.http.decodeURLPart
import io.ktor.server.request.ApplicationRequest
import io.ktor.server.request.path

/**
 * The request path the ROUTER sees (2.42.2): Ktor's routing drops empty segments (`//api/v1/entities`), percent-decodes each segment
 * (`/api/v1/%65ntities`) and has no dot segments, while [path] is the raw text. Any decision keyed on a path string (a header,
 * a status, a body rule) must use this form, or `//api/…` and `/api/v1/%65ntities` reach the same handler yet skip the decision.
 *
 * The result is DECODED text, so it must never be decoded again (a second `decodeURLPart` turns `%25` into a lone `%` and throws),
 * and it is TOTAL: a segment that does not decode (`%`, `%zz`) stays as written, never an exception. An encoded slash (`%2F`) does
 * not split a segment (the router does not split there), so it stays INSIDE its segment as `%2F` and `/openapi%2Fx` never compares
 * equal to `/openapi/x`. `.` is dropped and `..` pops, defensively.
 */
fun ApplicationRequest.normalizedPath(): String {
    val segments = ArrayDeque<String>()
    for (raw in path().split('/')) {
        val segment = try {
            raw.decodeURLPart().replace("/", "%2F")
        } catch (_: URLDecodeException) {
            raw
        }
        when (segment) {
            "", "." -> Unit
            ".." -> segments.removeLastOrNull()
            else -> segments.addLast(segment)
        }
    }
    return segments.joinToString("/", prefix = "/")
}
