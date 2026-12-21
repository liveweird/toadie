package ch.nokillswit.integration

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.conformance.ConformancePushResponse
import ch.nokillswit.conformance.ConformanceResultsRequest
import ch.nokillswit.conformance.ConformanceResultsResponse
import ch.nokillswit.conformance.ConformanceRulePush
import ch.nokillswit.conformance.ConformanceService
import ch.nokillswit.conformance.ConformanceWaiverSet
import ch.nokillswit.conformance.ResultRowStatus
import ch.nokillswit.conformance.ScopePreviewRequest
import ch.nokillswit.conformance.due
import ch.nokillswit.conformance.parseDueLimit
import ch.nokillswit.conformance.parseStatusFilter
import ch.nokillswit.conformance.records
import ch.nokillswit.conformance.replaceWaivers
import ch.nokillswit.conformance.reportResults
import ch.nokillswit.conformance.requireDueCheckId
import ch.nokillswit.conformance.requirePreviewRequest
import ch.nokillswit.conformance.requireResultsRequest
import ch.nokillswit.conformance.sanitizeRulePush
import ch.nokillswit.conformance.sanitizeWaiverSet
import ch.nokillswit.conformance.summary
import ch.nokillswit.infra.paging.optionalString
import ch.nokillswit.infra.paging.parsePaging
import ch.nokillswit.infra.paging.singleValue
import ch.nokillswit.plugins.respondProblem
import ch.nokillswit.infra.validation.JsonShapeVerdict
import ch.nokillswit.infra.validation.scanJsonShape
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The machine conformance surface (`conformance/v1`, 2.39.0): the one surface a `rules` key may call. */
private const val CONFORMANCE_SURFACE = "conformance"
private const val MILLIS_PER_SECOND = 1_000L
private const val CONFORMANCE_PATH = "/integration/conformance/v1"
private const val DUE_ROUTE = "due"
private const val RESULTS_ROUTE = "results"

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
 * A waiver set is up to 1000 waivers; one at the field maximums (2000-unit reason and URL) is ~4.5 KiB, so a contract-maximal set does not
 * fit and the per-push limit is 1000 waivers within 4 MiB (T-CR-7).
 */
private const val MAX_WAIVERS_BODY_BYTES = 4L * 1024 * 1024

/** A results batch is up to 200 rows of up to ~3 KiB each (a 2000-character evidence link, a 500-character message): 2 MiB is generous. */
private const val MAX_RESULTS_BODY_BYTES = 2L * 1024 * 1024

/**
 * `POST …/scope/preview` (6.3), `PUT …/rules/{key}` and `GET …/rules/{key}` (6.4), `GET …/rules/{key}/summary` (6.6) and
 * `GET …/rules/{key}/records` (6.7) and `PUT …/rules/{key}/waivers` (6.5, 2.42.0) — the `rules` scope's — and `GET …/due` (6.8) and
 * `POST …/results` (6.9), the `report` scope's — registered inside the integration
 * module's per-IP `rateLimit` block ONLY when `conformance.enabled` (`integration/Integration.kt`), so a disabled
 * deployment answers the catch-all 404. Each route authenticates first (the per-key bucket included, under the
 * integration deadline), then requires its scope, and only then takes an admission permit and reads the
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
            // Applied or not: a retried or stale push is still a security-relevant call, and so is one the service deadline or a
            // disconnect cut around the commit (`completed=false`, `applied` unknown: the push may be stored). Never the query text.
            val result = auditedServiceCall(requestTimeoutMillis, { outcome ->
                audit(
                    "conformance.rule_pushed",
                    "key" to push.key,
                    "revision" to push.revision,
                    "status" to push.status,
                    "deleted" to push.deleted,
                    "applied" to outcome?.applied,
                    "completed" to (outcome != null),
                    "clientId" to principal.clientId.toLong(),
                    "byUserId" to principal.writerId().toLong(),
                )
            }) { service.pushRule(call.pathKey(), push, principal.writerId()) }
            if (result == null) return@withAdmission call.respondProblem(HttpStatusCode.RequestTimeout, "Integration request timed out")
            // Any applied push (a status change closes records, a query amendment needs a fresh scope) wakes the reconciler for this rule.
            if (result.applied) requestReconcile(result.key)
            call.respond(ConformancePushResponse(result.key, result.revision, result.applied, result.scopeHealth))
        }
    }
    get("$CONFORMANCE_PATH/rules/{key}") {
        val principal = call.authenticateIntegration(clients, limits) ?: return@get
        call.requireIntegrationScope(principal, CONFORMANCE_SURFACE, IntegrationScope.RULES)
        withAdmission(limits) {
            // The ledger-budgeted body (`readRuleBody`): after the scope 403 and the admission 429 comes the ledger's own 429. The text is
            // already encoded, so it is sent as JSON text rather than through `respond`.
            val body = withTimeoutOrNull(requestTimeoutMillis) {
                service.readRuleBody(call.pathKey()) ?: throw NotFoundException("Rule not found")
            }
            if (body == null) {
                call.respondProblem(HttpStatusCode.RequestTimeout, "Integration request timed out")
            } else {
                call.respond(TextContent(body, JSON_UTF8, HttpStatusCode.OK))
            }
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
    conformanceWaiverRoute(clients, limits, service, requestTimeoutMillis)
    conformanceRunnerRoutes(clients, limits, service, requestTimeoutMillis)
}

/**
 * The waiver push (`PUT …/rules/{key}/waivers`, 6.5, 2.42.0, the `rules` scope). Order of answers: 401, the per-key 429, 403, the
 * admission 429, the body 408/413/400 (a malformed body is a 400 BEFORE the rule is looked up), the service 408, 404 (a key never
 * pushed), 200.
 */
private fun Route.conformanceWaiverRoute(
    clients: IntegrationClientService,
    limits: IntegrationLimits,
    service: ConformanceService,
    requestTimeoutMillis: Long,
) {
    put("$CONFORMANCE_PATH/rules/{key}/waivers") {
        val principal = call.authenticateIntegration(clients, limits) ?: return@put
        call.requireIntegrationScope(principal, CONFORMANCE_SURFACE, IntegrationScope.RULES)
        withAdmission(limits) {
            val received = call.receiveJsonBody<ConformanceWaiverSet>(MAX_WAIVERS_BODY_BYTES, ::scanWaiversBody) ?: return@withAdmission
            // Validated here as well as in the service (route AND service); a body 400 precedes the 404 of a key never pushed.
            val set = sanitizeWaiverSet(call.pathKey(), received)
            // Applied, stale, or cut by the deadline or a disconnect (`completed=false`, `applied` unknown: the set may be stored).
            // Counts only: never a reason, an approver, a URL or an entity. A `400` or `404` from the service emits nothing.
            val result = auditedServiceCall(requestTimeoutMillis, { outcome ->
                audit(
                    "conformance.waivers_replaced",
                    "key" to call.pathKey(),
                    "revision" to set.revision,
                    "count" to set.waivers.size,
                    "applied" to outcome?.applied,
                    "completed" to (outcome != null),
                    "clientId" to principal.clientId.toLong(),
                    "byUserId" to principal.writerId().toLong(),
                )
            }) { service.replaceWaivers(call.pathKey(), set) }
            if (result == null) return@withAdmission call.respondProblem(HttpStatusCode.RequestTimeout, "Integration request timed out")
            call.respond(result)
        }
    }
}

/**
 * The runner's two routes (2.41.0, the `report` scope): `GET …/due` (6.8) and `POST …/results` (6.9). A bound key (2.45.0, V58) adds the
 * check-id 403. Order of answers: `due` 401, the per-key 429, 403 scope, 403 check id, the parameter 400, the runner-slot 429, the
 * admission 429, the service 408, 200; `results` 401, the per-key 429, 403 scope, the runner-slot and admission 429, the Content-Encoding
 * 400, the body 408/413/400, 403 check id, the request-level 400, the result-row budget 429, the service 408, 200.
 */
private fun Route.conformanceRunnerRoutes(
    clients: IntegrationClientService,
    limits: IntegrationLimits,
    service: ConformanceService,
    requestTimeoutMillis: Long,
) {
    get("$CONFORMANCE_PATH/due") {
        val principal = call.authenticateIntegration(clients, limits) ?: return@get
        call.requireIntegrationScope(principal, CONFORMANCE_SURFACE, IntegrationScope.REPORT)
        val parameters = call.request.queryParameters
        // A bound key naming a check id outside its set is refused BEFORE the parameter validation
        // (403 precedes 400, even for a malformed id).
        call.requireBoundCheckIds(principal, DUE_ROUTE, parameters.getAll("checkId").orEmpty())
        val checkId = requireDueCheckId(parameters.singleValue("checkId"))
        val limit = parseDueLimit(parameters.singleValue("limit"))
        call.withRunnerSlot(limits, principal) {
            withAdmission(limits) {
                // A pure read of the work list: never audited.
                call.respondWithin(requestTimeoutMillis) { service.due(checkId, limit) }
            }
        }
    }
    post("$CONFORMANCE_PATH/results") {
        val principal = call.authenticateIntegration(clients, limits) ?: return@post
        call.requireIntegrationScope(principal, CONFORMANCE_SURFACE, IntegrationScope.REPORT)
        call.withRunnerSlot(limits, principal) {
            withAdmission(limits) { reportResults(limits, principal, service, requestTimeoutMillis) }
        }
    }
}

private suspend fun RoutingContext.reportResults(
    limits: IntegrationLimits,
    principal: IntegrationClientPrincipal,
    service: ConformanceService,
    requestTimeoutMillis: Long,
) {
    val request = call.receiveJsonBody<ConformanceResultsRequest>(MAX_RESULTS_BODY_BYTES, ::scanResultsBody)
    if (request == null) {
        // The body deadline already answered 408: leave the client's id in the trail (no body was read, so nothing else is known).
        audit(
            "integration.request_timed_out",
            "clientId" to principal.clientId.toLong(),
            "clientName" to principal.name,
            "surface" to CONFORMANCE_SURFACE,
            "phase" to "body",
        )
        return
    }
    // A bound key whose batch names ANY check id outside its set is refused whole (403), before a row is judged or any budget is spent.
    call.requireBoundCheckIds(principal, RESULTS_ROUTE, request.results.mapNotNull(::rowCheckId))
    requireResultsRequest(request)
    // The whole batch or nothing, before any database work: a refused batch spends none of the budget.
    call.requireResultRowAllowance(limits, principal, request.results.size)
    var response: ConformanceResultsResponse? = null
    try {
        response = withTimeoutOrNull(requestTimeoutMillis) {
            service.reportResults(request, principal.writerId(), principal.name, bound = principal.checkIds != null)
        }
    } finally {
        // In `finally`, like `integration.mcp_call`: a deadline or a disconnect that cancels the call around the commit still leaves the
        // event, `completed=false` and without counts (the rows may be stored). Counts only: never a run id, a URL, a message or an entity.
        auditResultsReported(principal, request.results.size, response)
    }
    if (response == null) {
        call.respondProblem(HttpStatusCode.RequestTimeout, "Integration request timed out")
    } else {
        call.respond(response)
    }
}

/** The row's `checkId` when it is a JSON object with a string member of that name; any other row is judged (`INVALID`) per row. */
private fun rowCheckId(row: JsonElement): String? =
    ((row as? JsonObject)?.get("checkId") as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun auditResultsReported(principal: IntegrationClientPrincipal, rows: Int, response: ConformanceResultsResponse?) {
    val statuses = response?.results?.groupingBy { it.status }?.eachCount()
    val accepted = statuses?.let { it[ResultRowStatus.ACCEPTED.name] ?: 0 }
    val duplicates = statuses?.let { it[ResultRowStatus.DUPLICATE.name] ?: 0 }
    audit(
        "conformance.results_reported",
        "clientId" to principal.clientId.toLong(),
        "clientName" to principal.name,
        "byUserId" to principal.writerId().toLong(),
        "rows" to rows,
        "completed" to (response != null),
        "accepted" to accepted,
        "duplicates" to duplicates,
        "skipped" to if (accepted == null || duplicates == null) null else rows - accepted - duplicates,
    )
}

/**
 * A `report` key may have ONE admitted runner request in flight (`IntegrationLimits.tryEnterRunner`): a stalled body (five seconds each)
 * would otherwise let one key hold all four shared admission permits. Taken after the scope gate and before admission, so a refused
 * request neither takes a permit nor reads a byte. Over it: `429` with `Retry-After`, audited as `integration.rate_limited` with
 * `budget=runner_concurrency`. Scoped to the runner routes: Hammurabi's, GraphQL's and MCP's behaviour is unchanged.
 */
private suspend fun ApplicationCall.withRunnerSlot(
    limits: IntegrationLimits,
    principal: IntegrationClientPrincipal,
    block: suspend () -> Unit,
) {
    val slot = limits.tryEnterRunner(principal.clientId)
    if (slot == null) {
        audit(
            "integration.rate_limited",
            "clientId" to principal.clientId.toLong(),
            "clientName" to principal.name,
            "budget" to "runner_concurrency",
        )
        response.headers.append(HttpHeaders.RetryAfter, (EXECUTION_TIMEOUT_MILLIS / MILLIS_PER_SECOND).toString())
        throw TooManyRequestsException("A runner request of this key is already in flight — retry shortly")
    }
    slot.use { block() }
}

/**
 * The results body's structural caps (the MCP scan's pattern, `infra/validation/JsonShapeScan.kt`), checked over the raw text BEFORE any
 * `JsonElement` tree
 * exists: a 2 MiB body of `0,` literals would otherwise build ~77 MiB of tree, and a deeply nested one would overflow the stack. The
 * documented shape is four levels deep and holds about 11 values a row, so 8 levels and 10,000 values (200 rows is ~2,200) leave
 * headroom. A breach is a `400`.
 */
private const val RESULTS_MAX_JSON_DEPTH = 8
private const val RESULTS_MAX_JSON_VALUES = 10_000

private fun scanResultsBody(bytes: ByteArray) = scanJsonShape(bytes, RESULTS_MAX_JSON_DEPTH, RESULTS_MAX_JSON_VALUES)

/**
 * The waiver set's structural caps, the same scan: the documented shape is four levels deep (set, array, waiver, entity) and holds 9 values
 * a waiver (a thousand are ~9,000), so 8 levels and 12,000 values leave headroom. A breach is a `400`.
 */
private const val WAIVERS_MAX_JSON_DEPTH = 8
private const val WAIVERS_MAX_JSON_VALUES = 12_000

private fun scanWaiversBody(bytes: ByteArray) = scanJsonShape(bytes, WAIVERS_MAX_JSON_DEPTH, WAIVERS_MAX_JSON_VALUES)

/**
 * Spends [rows] of the key's result-row budgets (`conformance.resultRowsPerMinute` and `conformance.resultRowsPerDay`, both or neither)
 * or answers the whole batch `429` with `Retry-After`, audited as `integration.rate_limited` with `budget=result_rows` or
 * `result_rows_day`.
 */
private fun ApplicationCall.requireResultRowAllowance(limits: IntegrationLimits, principal: IntegrationClientPrincipal, rows: Int) {
    val refused = limits.spendResultRows(principal.clientId, rows) ?: return
    audit(
        "integration.rate_limited",
        "clientId" to principal.clientId.toLong(),
        "clientName" to principal.name,
        "budget" to if (refused == ResultRowBudget.DAY) "result_rows_day" else "result_rows",
    )
    response.headers.append(HttpHeaders.RetryAfter, limits.resultRowsRetryAfterSeconds(principal.clientId, refused).toString())
    throw TooManyRequestsException("Result row budget exceeded — retry later")
}

/**
 * Runs [call] under [timeoutMillis] and emits the route's audit event through [emit] whatever happens around the commit — the answer
 * (`emit(result)`), the service deadline (`emit(null)`, returned as null) and a cancelled request (`emit(null)`, rethrown), the
 * `conformance.results_reported` shape. A REFUSED call (the service threw a `400` or `404`, nothing stored) emits nothing.
 */
private suspend fun <T : Any> auditedServiceCall(timeoutMillis: Long, emit: (T?) -> Unit, call: suspend () -> T): T? {
    var result: T? = null
    var refused = false
    try {
        result = withTimeoutOrNull(timeoutMillis) { call() }
    } catch (refusal: BadRequestException) {
        refused = true
        throw refusal
    } catch (refusal: NotFoundException) {
        refused = true
        throw refusal
    } finally {
        if (!refused) emit(result)
    }
    return result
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
private suspend inline fun <reified T> ApplicationCall.receiveJsonBody(
    limit: Long,
    noinline scan: ((ByteArray) -> JsonShapeVerdict)? = null,
): T? {
    val body = withTimeoutOrNull(EXECUTION_TIMEOUT_MILLIS) {
        requireJsonContentType()
        val raw = receiveBoundedBytes(limit)
        // A structural breach is a 400 before any String or tree is built (the MCP pre-read's order; the message is fixed: nothing of
        // the body is echoed).
        if (scan != null && scan(raw) != JsonShapeVerdict.Ok) {
            throw BadRequestException("Request body is too deeply nested or holds too many values")
        }
        try {
            Json.decodeFromString<T>(raw.toString(Charsets.UTF_8))
        } catch (_: SerializationException) {
            throw BadRequestException("Request body is missing or not valid JSON")
        }
    }
    if (body == null) respondProblem(HttpStatusCode.RequestTimeout, "Integration request timed out")
    return body
}

/** What `ContentNegotiation { json() }` labels a JSON body: the label of a text answer that must equal `respond(value)`. */
private val JSON_UTF8 = ContentType.Application.Json.withCharset(Charsets.UTF_8)
