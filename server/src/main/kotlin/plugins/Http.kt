package ch.nokillswit.plugins

import io.ktor.server.application.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.plugins.cachingheaders.*
import io.ktor.server.response.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.defaultheaders.*
import io.ktor.server.plugins.forwardedheaders.*
import io.ktor.server.plugins.hsts.*
import io.ktor.server.plugins.httpsredirect.*
import io.ktor.server.routing.*
import io.ktor.server.plugins.swagger.*
import io.ktor.server.plugins.bodylimit.*
import io.ktor.server.plugins.mutableOriginConnectionPoint
import ch.nokillswit.infra.validation.intPropertyOrNull

/**
 * Global request-body ceiling: a memory-DoS backstop, not a business rule — every payload
 * field already carries its own maxLength, and the largest legitimate body (a bulk
 * catalog-file import) sits orders of magnitude below this. Exceeding it answers 413
 * (problem body via ErrorHandling.kt).
 */
const val MAX_REQUEST_BODY_BYTES: Long = 10L * 1024 * 1024

fun Application.configureHttp() {
    install(RequestBodyLimit) {
        bodyLimit { MAX_REQUEST_BODY_BYTES }
    }
    install(CachingHeaders) {
        options { call, outgoingContent ->
            when (outgoingContent.contentType?.withoutParameters()) {
                // The SPA's static assets are content-hashed by Vite, so a day-long cache is
                // safe for both stylesheets and scripts (both JS media types — the served one
                // depends on the container's mime mapping). index.html stays uncached: it is
                // the un-hashed entry point that must pick up new asset names on deploy.
                ContentType.Text.CSS,
                ContentType.Text.JavaScript,
                ContentType.Application.JavaScript,
                -> CachingOptions(CacheControl.MaxAge(maxAgeSeconds = 24 * 60 * 60))
                else -> null
            }
        }
    }
    // CORS is installed only when a cross-origin caller actually exists (an explicit allow-list
    // via CORS_ALLOWED_HOSTS). Production is single-origin (Ktor serves the SPA) and local dev
    // goes through the Vite proxy, so the default is: no CORS plugin, browsers enforce
    // same-origin, and no Access-Control-* headers are emitted.
    val corsHosts = environment.config.propertyOrNull("http.corsHosts")?.getString()
        ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        .orEmpty()
    // Ktor reads `*` as any origin over any scheme, which no allow-list means.
    require("*" !in corsHosts) { "http.corsHosts must name hosts; '*' is not allowed" }
    if (corsHosts.isNotEmpty()) {
        install(CORS) {
            allowMethod(HttpMethod.Options)
            allowMethod(HttpMethod.Put)
            allowMethod(HttpMethod.Delete)
            allowMethod(HttpMethod.Patch)
            allowHeader(HttpHeaders.Authorization)
            allowHeader(HttpHeaders.ContentType)
            allowHeader("X-Expected-Revision")
            // https only: a page served over plain http can be rewritten on the way, so its origin proves nothing.
            corsHosts.forEach { allowHost(it, schemes = listOf("https")) }
        }
    }
    // Behind a TLS-terminating reverse proxy / ingress, trust X-Forwarded-* so the client IP
    // (rate-limit buckets) and scheme (HTTPS redirect) are the real client's, not the proxy's.
    // Off by default: honoring these headers from direct clients would let them spoof both.
    if (environment.config.propertyOrNull("http.behindProxy")?.getString()?.toBoolean() == true) {
        val proxyHops = environment.config.intPropertyOrNull("http.proxyHops", blankIsAbsent = true) ?: 1
        require(proxyHops >= 1) { "http.proxyHops must be >= 1 (was $proxyHops)" }
        // HAProxy's `option forwardedfor` APPENDS a fresh X-Forwarded-For header LINE instead of
        // merging into a line the client already sent, so the request can carry the client's own
        // (spoofed) line first and the proxy's real one second. XForwardedHeaders resolves the
        // for-header via Headers.get(name) — the FIRST header LINE only — so it would key the
        // rate limiter on the spoofable client line. Fold every X-Forwarded-For line ourselves
        // (RFC 9110 5.3: multiple field lines sharing a name may be combined by joining their
        // values with a comma, in the order received) and resolve the trusted hop directly.
        // What keeps XForwardedHeaders from overwriting the result is its EMPTY forHeaders list
        // below (it then never sets remoteHost) — not phase order: its CallSetup hook runs in
        // the same Setup phase as this interceptor. Never restore the default forHeaders.
        // RawForwardedForLinesTest pins the folding against a real Netty engine — ktor-client's
        // own request writer folds repeated header() calls into one wire line before send, so a
        // plain testApplication client cannot reproduce it.
        intercept(ApplicationCallPipeline.Setup) {
            resolveForwardedForOrigin(call, proxyHops)
        }
        install(XForwardedHeaders) {
            // Only the headers the proxy contract sets — and therefore overwrites. Ktor's defaults
            // also honour X-Forwarded-Server / X-Forwarded-Protocol / X-Forwarded-SSL /
            // Front-End-Https, which a proxy that sets just the canonical ones passes through
            // from the client untouched (Lettuce's v3.6.2 finding; ProductionHttpTest).
            hostHeaders.clear()
            hostHeaders.add(HttpHeaders.XForwardedHost)
            protoHeaders.clear()
            protoHeaders.add(HttpHeaders.XForwardedProto)
            httpsFlagHeaders.clear()
            // Untrusted too: a client-supplied non-numeric value throws a NumberFormatException
            // inside Ktor's own handler (a 500 raised from CallSetup, before any route runs), and
            // nothing reads it — the scheme-derived default port set via protoHeaders above is
            // all the HTTPS redirect needs.
            portHeaders.clear()
            // X-Forwarded-For is resolved by resolveForwardedForOrigin above (multi-line fold);
            // leave this empty so XForwardedHeaders never overwrites that result with its own
            // first-line-only, unfolded read.
            forHeaders.clear()
        }
    }
    install(Compression) {
        // Ktor's default (-1) decodes a Content-Encoding request body without bound, and RequestBodyLimit counts only the
        // WIRE bytes: a few KiB of gzip could inflate past the 10 MiB ceiling on any call.receive route, the public login
        // included. The decoded stream is capped at the same ceiling; a breach throws the same PayloadTooLargeException
        // (a 413 problem via ErrorHandling.kt) the moment the decoded count passes it (RequestDecompressionTest).
        maxDecodedContentLength = MAX_REQUEST_BODY_BYTES
        // One stage only: with `Content-Encoding: gzip, gzip` the inner stage's output is not bounded by the cap on the outer
        // one, so a two-stage chain burnt CPU on an unauthenticated route (the login's bcrypt pool). Nothing legitimate chains.
        maxEncodingChainLength = 1
    }
    install(DefaultHeaders)
    if (!developmentMode) {
        // Behind ingress-nginx this header is OVERWRITTEN by the controller (configmap `hsts`,
        // `hsts-include-subdomains`, default on/on) — it matters pod-direct and behind proxies
        // that pass upstream headers through, so the policy lives there, not in a knob here.
        install(HSTS) {
            includeSubDomains = true
        }
        install(HttpsRedirect) {
            // The port to redirect to. By default 443, the default HTTPS port.
            sslPort = 443
            // 301 Moved Permanently, or 302 Found redirect.
            permanentRedirect = true
        }
    }
    // Swagger UI + the full spec are an API roadmap for anyone who can reach the host, so they
    // are served only in development mode — or when explicitly re-enabled for a trusted
    // environment via HTTP_EXPOSE_OPENAPI=true. (Bearer-token auth cannot protect a
    // browser-loaded UI: page loads carry no Authorization header.)
    if (openApiExposed()) {
        // swaggerUI serves both the UI page and the spec (GET /openapi/documentation.yaml).
        routing {
            swaggerUI(path = "openapi")
        }
    }
}

/**
 * The proxy-trust counterpart to XForwardedHeaders' built-in for-header handling — the identical
 * trust-from-the-end selection (`http.proxyHops`; ForwardedHeadersTest), but folding EVERY
 * X-Forwarded-For header LINE first (`getAll`, not `get`), so a line a trusted proxy APPENDS
 * rather than merges is not shadowed by a client-supplied line of the same name. A hop count in
 * excess of what the request actually carries falls back to the last available value — same
 * fallback Ktor's own useLastProxy()/skipLastProxies() apply — never an exception. Writes
 * directly into the call's MutableOriginConnectionPoint (the same attribute XForwardedHeaders
 * itself populates), so RateLimits' `call.request.origin.remoteHost` sees the resolved value
 * whether or not X-Forwarded-For is present at all.
 */
private fun resolveForwardedForOrigin(call: ApplicationCall, proxyHops: Int) {
    val hops = call.request.headers.getAll(HttpHeaders.XForwardedFor)
        ?.flatMap { it.split(',') }
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.takeIf { it.isNotEmpty() }
        ?: return
    val chosen = hops.getOrNull(hops.size - proxyHops) ?: hops.last()
    val origin = call.mutableOriginConnectionPoint
    origin.remoteHost = chosen
    // Ktor's own resolution (io.ktor.server.plugins.forwardedheaders.isNotHostAddress, internal)
    // also sets remoteAddress only for a value that looks like an IP rather than a hostname — no
    // letters, or an IPv6 literal (which always contains ':'); reimplemented here since the
    // original is not visible outside its module.
    if (chosen.contains(':') || chosen.none { it.isLetter() }) origin.remoteAddress = chosen
}

/** Whether Swagger UI and the spec are served: `http.exposeOpenApi` when set, development mode otherwise (blank follows the mode). */
internal fun Application.openApiExposed(): Boolean =
    environment.config.propertyOrNull("http.exposeOpenApi")?.getString()
        ?.takeIf { it.isNotBlank() }?.toBoolean()
        ?: developmentMode
