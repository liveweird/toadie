package ch.nokillswit.integration

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.conformance.ConformancePushResponse
import ch.nokillswit.conformance.ConformanceRulePush
import ch.nokillswit.conformance.ConformanceService
import ch.nokillswit.conformance.ScopePreviewRequest
import ch.nokillswit.conformance.parseStatusFilter
import ch.nokillswit.conformance.records
import ch.nokillswit.conformance.requirePreviewRequest
import ch.nokillswit.conformance.sanitizeRulePush
import ch.nokillswit.conformance.summary
import ch.nokillswit.infra.paging.optionalString
import ch.nokillswit.infra.paging.parsePaging
import ch.nokillswit.infra.paging.singleValue
import ch.nokillswit.plugins.respondProblem
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/** The machine conformance surface (`conformance/v1`, 2.39.0): the one surface a `rules` key may call. */
private const val CONFORMANCE_SURFACE = "conformance"
private const val CONFORMANCE_PATH = "/integration/conformance/v1"

/**
 * One deadline over a conformance route's service call, inside admission (the body read has its own, [EXECUTION_TIMEOUT_MILLIS]); a miss is
 * the `408` of the other integration routes. The MCP endpoint's [MCP_REQUEST_TIMEOUT_MILLIS] is the precedent: a preview reads the whole
 * workspace, so five seconds would be too tight, and 30 s stays under the 45 s database response deadline.
 */
internal const val CONFORMANCE_REQUEST_TIMEOUT_MILLIS = MCP_REQUEST_TIMEOUT_MILLIS

/** A preview carries one query (2000 characters); 256 KiB is already generous. */
private const val MAX_PREVIEW_BODY_BYTES = 256L * 1024

/** A rule carries a query, up to 200 overrides and up to 201 instruction texts of 4000 characters: well under 4 MiB. */
private const val MAX_RULE_BODY_BYTES = 4L * 1024 * 1024

/**
 * `POST …/scope/preview` (6.3), `PUT …/rules/{key}` and `GET …/rules/{key}` (6.4), `GET …/rules/{key}/summary` (6.6) and
 * `GET …/rules/{key}/records` (6.7) — registered inside the integration
 * module's per-IP `rateLimit` block ONLY when `conformance.enabled` (`integration/Integration.kt`), so a disabled
 * deployment answers the catch-all 404. Each route authenticates first (the per-key bucket included, under the
 * integration deadline), then requires the `rules` scope, and only then takes an admission permit and reads the
 * body: an unauthenticated flood never touches the shared semaphore, and a key of another scope never has its
 * body parsed (403 precedes 400). The routes only call [ConformanceService] (and, after an applied push, [requestReconcile]).
 */
internal fun Route.conformanceIntegrationRoutes(
    clients: IntegrationClientService,
    limits: IntegrationLimits,
    service: ConformanceService,
    requestTimeoutMillis: Long = CONFORMANCE_REQUEST_TIMEOUT_MILLIS,
    /** Asks the reconciler for a cycle over one rule (a no-op until it has started); never blocks. */
    requestReconcile: (String) -> Unit = {},
) {
    post("$CONFORMANCE_PATH/scope/preview") {
        val principal = call.authenticateIntegration(clients, limits) ?: return@post
        call.requireIntegrationScope(principal, CONFORMANCE_SURFACE, IntegrationScope.RULES)
        withAdmission(limits) {
            val request = call.receiveJsonBody<ScopePreviewRequest>(MAX_PREVIEW_BODY_BYTES)?.also(::requirePreviewRequest)
                ?: return@withAdmission
            // Nothing is stored, audited or logged: the query text must never reach a log.
            call.respondWithin(requestTimeoutMillis) { service.previewScope(request) }
        }
    }
    put("$CONFORMANCE_PATH/rules/{key}") {
        val principal = call.authenticateIntegration(clients, limits) ?: return@put
        call.requireIntegrationScope(principal, CONFORMANCE_SURFACE, IntegrationScope.RULES)
        withAdmission(limits) {
            val received = call.receiveJsonBody<ConformanceRulePush>(MAX_RULE_BODY_BYTES) ?: return@withAdmission
            // Validated here as well as in the service (route AND service); nothing precedes it that must win over a 400.
            val push = sanitizeRulePush(call.pathKey(), received)
            val result = withTimeoutOrNull(requestTimeoutMillis) { service.pushRule(call.pathKey(), push, principal.writerId()) }
                ?: return@withAdmission call.respondProblem(HttpStatusCode.RequestTimeout, "Integration request timed out")
            // Applied or not: a retried or stale push is still a security-relevant call. Never the query text.
            audit(
                "conformance.rule_pushed",
                "key" to result.key,
                "revision" to push.revision,
                "status" to push.status,
                "deleted" to push.deleted,
                "applied" to result.applied,
                "clientId" to principal.clientId.toLong(),
                "byUserId" to principal.writerId().toLong(),
            )
            // Any applied push (a status change closes records, a query amendment needs a fresh scope) wakes the reconciler for this rule.
            if (result.applied) requestReconcile(result.key)
            call.respond(ConformancePushResponse(result.key, result.revision, result.applied, result.scopeHealth))
        }
    }
    get("$CONFORMANCE_PATH/rules/{key}") {
        val principal = call.authenticateIntegration(clients, limits) ?: return@get
        call.requireIntegrationScope(principal, CONFORMANCE_SURFACE, IntegrationScope.RULES)
        withAdmission(limits) {
            call.respondWithin(requestTimeoutMillis) { service.readRule(call.pathKey()) ?: throw NotFoundException("Rule not found") }
        }
    }
    get("$CONFORMANCE_PATH/rules/{key}/summary") {
        val principal = call.authenticateIntegration(clients, limits) ?: return@get
        call.requireIntegrationScope(principal, CONFORMANCE_SURFACE, IntegrationScope.RULES)
        withAdmission(limits) {
            call.respondWithin(requestTimeoutMillis) { service.summary(call.pathKey()) ?: throw NotFoundException("Rule not found") }
        }
    }
    get("$CONFORMANCE_PATH/rules/{key}/records") {
        val principal = call.authenticateIntegration(clients, limits) ?: return@get
        call.requireIntegrationScope(principal, CONFORMANCE_SURFACE, IntegrationScope.RULES)
        // The order is the contract's (severity, then identifier): no `sort` parameter, so any value is a 400 like an unknown field.
        val paging = call.parsePaging(sortable = emptySet())
        val parameters = call.request.queryParameters
        val status = parseStatusFilter(parameters.singleValue("status"))
        val team = parameters.optionalString("team")
        withAdmission(limits) {
            call.respondWithin(requestTimeoutMillis) {
                service.records(call.pathKey(), status, team, paging) ?: throw NotFoundException("Rule not found")
            }
        }
    }
}

/** Runs [block] under [timeoutMillis] and answers its result; a miss answers `408` itself. */
private suspend inline fun <reified T : Any> ApplicationCall.respondWithin(timeoutMillis: Long, crossinline block: suspend () -> T) {
    val result = withTimeoutOrNull(timeoutMillis) { block() }
    if (result == null) respondProblem(HttpStatusCode.RequestTimeout, "Integration request timed out") else respond(result)
}

private fun ApplicationCall.pathKey(): String = parameters["key"].orEmpty()

/**
 * Reads and decodes the body under the integration's five-second body deadline (the `receiveGraphQLRequest` rule): a stalled or
 * slow-drip body must not hold one of the four shared admission permits. A miss answers `408` itself and returns null.
 */
private suspend inline fun <reified T> ApplicationCall.receiveJsonBody(limit: Long): T? {
    val body = withTimeoutOrNull(EXECUTION_TIMEOUT_MILLIS) {
        requireJsonContentType()
        val raw = receiveBoundedBody(limit)
        try {
            Json.decodeFromString<T>(raw)
        } catch (_: SerializationException) {
            throw BadRequestException("Request body is missing or not valid JSON")
        }
    }
    if (body == null) respondProblem(HttpStatusCode.RequestTimeout, "Integration request timed out")
    return body
}
