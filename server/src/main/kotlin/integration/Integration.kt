package ch.nokillswit.integration

import ch.nokillswit.audit.audit
import ch.nokillswit.auth.INTEGRATION_RATE_LIMIT
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.authz.UnauthorizedException
import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.blueprints.BlueprintServiceKey
import ch.nokillswit.conformance.ConformanceConfig
import ch.nokillswit.conformance.ConformanceConfigKey
import ch.nokillswit.conformance.ConformanceReconcilerKey
import ch.nokillswit.conformance.ConformanceServiceKey
import ch.nokillswit.entities.EntityServiceKey
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.validation.intPropertyOrNull
import ch.nokillswit.infra.validation.longPropertyOrNull
import ch.nokillswit.plugins.BODY_UNREADABLE
import ch.nokillswit.plugins.respondProblem
import graphql.ExecutionInput
import graphql.GraphQL
import graphql.GraphQLContext
import io.ktor.http.BadContentTypeFormatException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.call
import io.ktor.server.application.log
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.contentType
import io.ktor.server.response.respondText
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.util.function.Consumer
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import io.ktor.utils.io.readAvailable

/** Registers the separately authenticated, read-only Port integration API when explicitly
 * enabled. Its SDL is the contract and its resolvers only call domain services. */
fun Application.configureIntegration() {
    val enabled = environment.config.propertyOrNull("integration.enabled")?.getString()?.toBoolean() == true
    if (!enabled) {
        log.info("Integration API disabled (integration.enabled=false)")
        return
    }

    val clients = attributes[IntegrationClientServiceKey]
    val conformanceConfig = attributes[ConformanceConfigKey]
    val conformance = if (conformanceConfig.enabled) attributes[ConformanceServiceKey] else null
    val services = IntegrationServices(attributes[BlueprintServiceKey], attributes[EntityServiceKey], conformance)
    val sdl = checkNotNull(javaClass.getResource("/graphql/schema.graphqls")) {
        "graphql/schema.graphqls missing from the classpath"
    }.readText()
    val graphQL = buildIntegrationGraphQL(sdl, services)
    // Admission-permit count is a test seam only (never set in application.yaml): zero permits
    // prove admission runs AFTER authentication, which no real configuration can show. Honoured
    // in development mode only and never negative, so production keeps the fixed bound.
    val limits = environment.config.intPropertyOrNull("integration.admissionPermits")
        ?.takeIf { developmentMode }
        ?.also { require(it >= 0) { "integration.admissionPermits must be >= 0" } }
        ?.let { limitsWith(conformanceConfig, concurrentRequests = it) }
        ?: limitsWith(conformanceConfig)
    val retainedLedger = IntegrationRetainedLedger()
    // The telemetry sampler's seam (a function, so it reads live figures); absent when the API is disabled (the early return above).
    attributes.put(IntegrationPressureKey) {
        IntegrationPressure(limits.inUse, limits.admissionPermits, limits.refusals, retainedLedger.inFlightBytes, retainedLedger.capacity)
    }
    val executor = IntegrationExecutor()
    monitor.subscribe(ApplicationStopped) { executor.close() }
    // The conformance request deadline is a test seam like the permits above (never set in application.yaml; development mode only).
    val conformanceTimeoutMillis = environment.config.longPropertyOrNull("conformance.requestTimeoutMillis")
        ?.takeIf { developmentMode }?.also { require(it >= 0) { "conformance.requestTimeoutMillis must not be negative" } }
        ?: CONFORMANCE_REQUEST_TIMEOUT_MILLIS

    routing {
        // The per-IP bucket (registered in configureAuthRoutes, where the plugin is installed)
        // fronts every integration route; authentication then precedes admission on each of them.
        rateLimit(RateLimitName(INTEGRATION_RATE_LIMIT)) {
            get("/integration/graphql/schema") {
                val principal = call.authenticateIntegration(clients, limits) ?: return@get
                call.requireIntegrationScope(principal, GRAPHQL_SURFACE, *READ_SCOPES)
                withAdmission(limits) {
                    call.respondText(sdl, ContentType.Text.Plain)
                }
            }
            post("/integration/graphql") {
                val principal = call.authenticateIntegration(clients, limits) ?: return@post
                call.requireIntegrationScope(principal, GRAPHQL_SURFACE, *READ_SCOPES)
                withAdmission(limits) {
                    call.respondIntegrationGraphQL(principal, retainedLedger, executor, graphQL, services.entities::integrationReadWait)
                }
            }
            route("/integration/mcp") {
                encodeMcpResponsesWithMcpJson()
                replayMcpPreReadBody()
                post {
                    val principal = call.authenticateIntegration(clients, limits) ?: return@post
                    call.requireIntegrationScope(principal, MCP_SURFACE, *READ_SCOPES)
                    withAdmission(limits) {
                        call.respondIntegrationMcp(principal, limits, retainedLedger, services)
                    }
                }
            }
            // The machine conformance surface (2.39.0): absent — the catch-all 404 — unless CONFORMANCE_ENABLED.
            conformance?.let {
                // Looked up per request: the reconciler is created at ApplicationStarted, after this module registered its routes.
                conformanceIntegrationRoutes(clients, limits, it, conformanceTimeoutMillis) { key ->
                    this@configureIntegration.attributes.getOrNull(ConformanceReconcilerKey)?.requestReconcile(key)
                }
            }
        }
    }
}

/** The integration limits with the conformance result-row budgets of [config] (a `concurrentRequests` of null keeps the shipped four). */
private fun limitsWith(config: ConformanceConfig, concurrentRequests: Int? = null) = IntegrationLimits(
    concurrentRequests = concurrentRequests ?: DEFAULT_CONCURRENT_REQUESTS,
    resultRowsPerMinute = config.resultRowsPerMinute,
    resultRowsPerDay = config.resultRowsPerDay,
)

private const val GRAPHQL_SURFACE = "graphql"
private const val MCP_SURFACE = "mcp"

/** The scopes that may use the GraphQL API and the MCP endpoint; `rules` and `report` keys never see them (`integration-api.md`). */
private val READ_SCOPES = arrayOf(IntegrationScope.READ, IntegrationScope.WRITE)

/**
 * The route-level scope gate: a key whose scope is not in [allowed] is refused with a `403` and an
 * `integration.scope_denied` audit event (surface + the key's scope, never a credential). Runs AFTER
 * authentication and BEFORE the admission permit and any body read, so a refused key neither takes a
 * permit nor has its body parsed (403 precedes 400).
 */
internal fun ApplicationCall.requireIntegrationScope(
    principal: IntegrationClientPrincipal,
    surface: String,
    vararg allowed: IntegrationScope,
) {
    if (principal.scope in allowed) return
    audit(
        "integration.scope_denied",
        "clientId" to principal.clientId.toLong(),
        "clientName" to principal.name,
        "surface" to surface,
        "scope" to principal.scope.name.lowercase(),
    )
    throw ForbiddenException("This key's scope does not allow the $surface surface")
}

/**
 * The check-id gate of a bound `report` key (2.45.0, V58): an UNBOUND principal (`checkIds == null`: a key created before V58, or any
 * other scope) passes; a bound one is refused (`403`, fixed text) when ANY of [named] lies outside its set, audited as
 * `integration.check_denied` with the route and the COUNT of refused values (never the values, which are request data). Runs after the
 * scope gate and, on `due`, before the parameter validation (403 precedes 400); on `results`, after the body is read and before any
 * row is judged, so one unbound row refuses the whole batch with nothing stored and no row budget spent.
 */
internal fun ApplicationCall.requireBoundCheckIds(principal: IntegrationClientPrincipal, route: String, named: Collection<String>) {
    val bound = principal.checkIds ?: return
    val denied = named.count { it !in bound }
    if (denied == 0) return
    audit(
        "integration.check_denied",
        "clientId" to principal.clientId.toLong(),
        "clientName" to principal.name,
        "route" to route,
        "denied" to denied,
    )
    throw ForbiddenException("This key is not bound to the named check id")
}

/** Authentication and the per-client allowance under the five-second deadline, BEFORE any
 * admission permit is taken: an unauthenticated flood must never touch the shared semaphore.
 * Answers the 408 itself and returns null when the deadline passes. */
internal suspend fun ApplicationCall.authenticateIntegration(
    clients: IntegrationClientService,
    limits: IntegrationLimits,
): IntegrationClientPrincipal? {
    val principal = withTimeoutOrNull(EXECUTION_TIMEOUT_MILLIS) {
        integrationCaller(clients).also { requireRateAllowance(limits, it) }
    }
    if (principal == null) respondProblem(HttpStatusCode.RequestTimeout, "Integration request timed out")
    return principal
}

/**
 * The integration readers scan and cap the bytes they buffer (`receiveBoundedBytes`, the MCP pre-read), and Compression decodes a
 * `Content-Encoding` request body on the way: a gzip body would be scanned compressed and PARSED inflated (up to the global
 * ceiling, past the batch/value/depth caps). Nothing legitimate compresses a machine request, so any non-identity encoding is
 * refused (`400`, fixed text; no `415` exists in the problem vocabulary). Called by [withAdmission] once the permit is held, i.e. LATE:
 * the order of answers stays 401 (authentication) → per-key 429 → 403 (`integration.scope_denied` is audited) → runner-slot and
 * admission 429 → this 400 → the body readers' own answers.
 */
internal fun ApplicationCall.requireIdentityContentEncoding() {
    val encodings = request.headers.getAll(HttpHeaders.ContentEncoding).orEmpty()
        .flatMap { it.split(',') }
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() && it != "identity" }
    if (encodings.isNotEmpty()) throw BadRequestException("Content-Encoding is not supported on the integration API")
}

private suspend fun ApplicationCall.respondIntegrationGraphQL(
    principal: IntegrationClientPrincipal,
    retainedLedger: IntegrationRetainedLedger,
    executor: IntegrationExecutor,
    graphQL: GraphQL,
    // ONE wait deadline for the whole request (2.48.0), started once the body is in: every entity read its fields resolve shares it.
    readWait: () -> ReadWait,
) {
    val body = receiveGraphQLRequest() ?: run {
        respondProblem(HttpStatusCode.RequestTimeout, "Integration request timed out")
        return
    }
    if (body.query.utf8Size() > MAX_QUERY_SOURCE_BYTES) {
        respondProblem(HttpStatusCode.PayloadTooLarge, "GraphQL query exceeds the size limit")
        return
    }
    retainedLedger.open().use { retained ->
        val specification = executeBounded(graphQL, body, retained, executor, readWait())
        auditIntegrationRequest(principal, body, specification)
        val encoded = boundedGraphQLJson(specification)
        if (encoded == null) {
            respondProblem(HttpStatusCode.PayloadTooLarge, "GraphQL response exceeds the size limit")
        } else {
            respondText(encoded, ContentType.Application.Json, HttpStatusCode.OK)
        }
    }
}

private suspend fun ApplicationCall.receiveGraphQLRequest(): GraphQLHttpRequest? =
    withTimeoutOrNull(EXECUTION_TIMEOUT_MILLIS) {
        requireJsonContentType()
        val rawBody = receiveBoundedBody()
        validateGraphQLBodyStructure(rawBody)
        try {
            integrationHttpJson.decodeFromString<GraphQLHttpRequest>(rawBody)
        } catch (_: SerializationException) {
            throw BadRequestException("Request body is missing or not valid JSON")
        }
    }

private suspend fun executeBounded(
    graphQL: GraphQL,
    body: GraphQLHttpRequest,
    retained: IntegrationRetainedLedger.Reservation,
    executor: IntegrationExecutor,
    readWait: ReadWait,
): Map<String, Any?> = withTimeoutOrNull(EXECUTION_TIMEOUT_MILLIS) {
    withContext(executor.dispatcher) {
        executeInRequestScope(graphQL, body, retained, readWait)
    }
} ?: timeoutSpecification()

private suspend fun executeInRequestScope(
    graphQL: GraphQL,
    body: GraphQLHttpRequest,
    retained: IntegrationRetainedLedger.Reservation,
    readWait: ReadWait,
): Map<String, Any?> {
    if (!hasValidBoundedSyntax(body.query)) return invalidDocumentSpecification()
    return supervisorScope {
        val scope = this
        val context = Consumer<GraphQLContext.Builder> {
            it.put(SCOPE_CONTEXT_KEY, scope)
            it.put(MEMO_CONTEXT_KEY, RequestMemo(scope, retained, readWait))
        }
        graphQL.executeAsync(
            ExecutionInput.newExecutionInput()
                .query(body.query)
                .operationName(body.operationName)
                .variables(body.variables?.mapValues { (_, value) -> value.toAnyValue() } ?: emptyMap())
                .graphQLContext(context)
                .build(),
        ).await().toSpecification()
    }
}

private fun auditIntegrationRequest(
    principal: IntegrationClientPrincipal,
    body: GraphQLHttpRequest,
    specification: Map<String, Any?>,
) = audit(
    "integration.request",
    "clientId" to principal.clientId.toLong(),
    "clientName" to principal.name,
    "operationName" to body.operationName?.take(MAX_AUDITED_OPERATION_NAME),
    "rootFields" to responseRootKeys(specification),
)

private val integrationHttpJson = Json

/**
 * `Content-Type` must be `application/json` (parameters ignored). A header that does not even parse as a media type is the same
 * `400` — never the unhandled [BadContentTypeFormatException] (a logged 500 that would also echo the caller's header).
 */
internal fun ApplicationCall.requireJsonContentType() {
    val json = try {
        request.contentType().withoutParameters() == ContentType.Application.Json
    } catch (_: BadContentTypeFormatException) {
        false
    }
    if (!json) throw BadRequestException("Content-Type must be application/json")
}

/** Reads the request body as UTF-8 text, refusing (413) one that exceeds [limit] bytes while streaming it. */
internal suspend fun ApplicationCall.receiveBoundedBody(limit: Long = MAX_INTEGRATION_BODY_BYTES): String =
    receiveBoundedBytes(limit).toString(Charsets.UTF_8)

/** The same streaming cap, answering the raw bytes, so a caller can scan them BEFORE a String (or a tree) is built from them. */
internal suspend fun ApplicationCall.receiveBoundedBytes(limit: Long = MAX_INTEGRATION_BODY_BYTES): ByteArray {
    val channel = receiveChannel()
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    try {
        while (true) {
            val read = channel.readAvailable(buffer)
            if (read == -1) break
            if (output.size().toLong() + read > limit) {
                throw PayloadTooLargeException(limit)
            }
            output.write(buffer, 0, read)
        }
    } catch (e: IOException) {
        // A body-read failure (an aborted upload, a broken Content-Encoding stream) is the client's: the fixed 400, never a 500.
        if (generateSequence<Throwable>(e) { it.cause }.any { it is PayloadTooLargeException }) throw PayloadTooLargeException(limit)
        throw BadRequestException(BODY_UNREADABLE)
    }
    return output.toByteArray()
}

private fun invalidDocumentSpecification(): Map<String, Any?> = mapOf(
    "data" to null,
    "errors" to listOf(mapOf("message" to "Invalid GraphQL document")),
)

private fun timeoutSpecification(): Map<String, Any?> = mapOf(
    "data" to null,
    "errors" to listOf(mapOf("message" to "Execution timed out")),
)

internal suspend fun io.ktor.server.routing.RoutingContext.withAdmission(
    limits: IntegrationLimits,
    block: suspend () -> Unit,
) {
    val lease = limits.tryAcquire() ?: throw TooManyRequestsException("Too many integration requests — retry shortly")
    lease.use {
        call.requireIdentityContentEncoding()
        block()
    }
}

private fun responseRootKeys(specification: Map<String, Any?>): String =
    ((specification["data"] as? Map<*, *>)?.keys.orEmpty())
        .map { it.toString() }
        .filter { it in AUDITABLE_ROOT_FIELDS }
        .joinToString(",")
        .take(500)

private val AUDITABLE_ROOT_FIELDS = setOf(
    "blueprints", "blueprint", "entities", "entity", "errors", "__schema", "__type", "__typename",
)

private fun integrationBearerToken(call: ApplicationCall): String? {
    val header = call.request.headers.getAll(HttpHeaders.Authorization)?.singleOrNull() ?: return null
    return BEARER_PATTERN.matchEntire(header.trim())?.groupValues?.get(1)
}

internal suspend fun ApplicationCall.integrationCaller(
    clients: IntegrationClientService,
): IntegrationClientPrincipal {
    val key = integrationBearerToken(this)
    if (key == null) {
        audit("integration.auth_failed", "reason" to "missing_or_malformed")
        throw UnauthorizedException("Missing or invalid integration API key")
    }
    return clients.authenticate(key) ?: run {
        audit("integration.auth_failed", "reason" to "unknown_or_revoked")
        throw UnauthorizedException("Missing or invalid integration API key")
    }
}

internal fun ApplicationCall.requireRateAllowance(limits: IntegrationLimits, principal: IntegrationClientPrincipal) {
    if (!limits.allow(principal.clientId)) {
        audit("integration.rate_limited", "clientId" to principal.clientId.toLong(), "clientName" to principal.name)
        response.headers.append(HttpHeaders.RetryAfter, limits.retryAfterSeconds(principal.clientId).toString())
        throw TooManyRequestsException("Integration client rate limit exceeded — retry later")
    }
}

private val BEARER_PATTERN = Regex(
    "^(?i:Bearer)[\\t ]+(${Regex.escape(INTEGRATION_API_KEY_PREFIX)}[A-Za-z0-9_-]{43})[\\t ]*$",
)
