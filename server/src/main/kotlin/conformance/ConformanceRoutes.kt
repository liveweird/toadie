package ch.nokillswit.conformance

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.authz.requireAdmin
import ch.nokillswit.auth.CONFORMANCE_ATTEST_RATE_LIMIT
import ch.nokillswit.integration.receiveBoundedBody
import ch.nokillswit.integration.requireJsonContentType
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.infra.paging.optionalString
import ch.nokillswit.infra.paging.parsePaging
import ch.nokillswit.infra.paging.singleValue
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.withCharset
import io.ktor.resources.Resource
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.auth.authenticate
import io.ktor.server.resources.delete
import io.ktor.server.resources.get
import io.ktor.server.resources.href
import io.ktor.server.resources.post
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
@Resource("/api/v1/conformance")
class ConformanceRoute {
    /** The SPA's one probe for the feature flag: always answers, enabled or not. */
    @Serializable
    @Resource("status")
    class Status(val parent: ConformanceRoute = ConformanceRoute())

    @Serializable
    @Resource("rules")
    class Rules(val parent: ConformanceRoute = ConformanceRoute()) {
        @Serializable
        @Resource("{key}")
        class Key(val parent: Rules = Rules(), val key: String) {
            @Serializable
            @Resource("summary")
            class Summary(val parent: Key)

            @Serializable
            @Resource("records")
            class Records(val parent: Key)

            /** ADMIN-only (V57): lifts a revision floor (rule, waivers or both) until the next push; DELETE withdraws a waiting one. */
            @Serializable
            @Resource("revision-reset")
            class RevisionReset(val parent: Key)
        }
    }
}

/**
 * The entity's records across rules. A separate `@Resource` (not a child of `EntitiesRoute.Id`) so that `entities/`'s routes carry
 * no conformance resource (it imports only the Errors report's rule-health read and the config flag, `package-layout.md`): the path is the
 * same shape `{id}/events` has, the owner of the answer is this package.
 */
@Serializable
@Resource("/api/v1/entities/{id}/conformance")
class EntityConformanceRoute(val id: UInt) {
    /** A person's attestations of the entity against a MANUAL rule (2.40.0): the history read and the write share the path. */
    @Serializable
    @Resource("{key}/attestations")
    class Attestations(val parent: EntityConformanceRoute, val key: String)

    /** The runner's results of the entity against a rule (2.46.0): a read only, the people's twin of the runner's own report. */
    @Serializable
    @Resource("{key}/results")
    class Results(val parent: EntityConformanceRoute, val key: String)

    /** A person's re-check request against an AUTOMATED rule (2.41.0): flags the record for the runner's next `/due` poll. */
    @Serializable
    @Resource("{key}/recheck")
    class Recheck(val parent: EntityConformanceRoute, val key: String)
}

/** `GET /api/v1/conformance/status`. */
@Serializable
data class ConformanceStatusResponse(val enabled: Boolean)

private const val NOT_ENABLED = "Conformance is not enabled"

/** An attestation is a verdict, a note of 2000 characters and a URL of 2000: 64 KiB is generous, and a bigger body is a `413`. */
private const val MAX_ATTESTATION_BODY_BYTES = 64L * 1024

/**
 * Reads the attestation body through the integration routes' streaming cap (`receiveBoundedBody`: an oversized body is a `413` while it
 * streams, never buffered whole), requires a JSON content type and decodes it; anything undecodable is the clean `400`.
 */
private suspend fun ApplicationCall.receiveAttestation(): AttestationRequest {
    requireJsonContentType()
    val raw = receiveBoundedBody(MAX_ATTESTATION_BODY_BYTES)
    return try {
        Json.decodeFromString(AttestationRequest.serializer(), raw)
    } catch (_: SerializationException) {
        throw BadRequestException("Request body is missing or not valid JSON")
    }
}

/** The reset body is `{"floor": "BOTH"}` at most: 1 KiB is generous, and a bigger body is a `413`. */
private const val MAX_REVISION_RESET_BODY_BYTES = 1024L

/**
 * The reset's OPTIONAL body: an empty one (no `Content-Type` needed) is the default `BOTH`, exactly what the body-less POST has always
 * meant. Anything else must be `application/json` and decode strictly (an unknown member or `floor` is refused); the text is never echoed.
 */
private suspend fun ApplicationCall.receiveRevisionReset(): ConformanceRevisionResetRequest {
    val raw = receiveBoundedBody(MAX_REVISION_RESET_BODY_BYTES)
    if (raw.isBlank()) return ConformanceRevisionResetRequest()
    requireJsonContentType()
    return try {
        Json.decodeFromString(ConformanceRevisionResetRequest.serializer(), raw)
    } catch (_: SerializationException) {
        throw BadRequestException("Request body must be empty or {\"floor\": \"RULE\" | \"WAIVERS\" | \"BOTH\"}")
    }
}

/** The histories' order (the sub-collection rule of `list-endpoints.md`): newest first, the id breaking a tie. */
private val HISTORY_DEFAULT_SORT = listOf(SortField("checkedAt", descending = true), SortField("id", descending = true))

private const val MANUAL_ONLY_MISMATCH = "The rule is not manual: only the runner reports its results"
private const val AUTOMATED_ONLY_MISMATCH = "The rule is not automated: only a runner's result can be re-checked"

/**
 * The done value, or the refusal's status: 404 for an unknown entity or rule, 409 for the three states of the request.
 * [modeMismatch] is the `409`'s wording for a rule of the wrong mode (an attestation needs MANUAL, a re-check AUTOMATED).
 */
private fun <T> RecordOutcome<T>.orRefused(modeMismatch: String = MANUAL_ONLY_MISMATCH): T = when (this) {
    is RecordOutcome.Done -> value
    is RecordOutcome.Refused -> when (reason) {
        RecordRefusal.UNKNOWN_ENTITY -> throw NotFoundException("Entity not found")
        RecordRefusal.UNKNOWN_RULE -> throw NotFoundException("Rule not found")
        RecordRefusal.RULE_NOT_ACTIVE -> throw ConflictException("The rule is not active")
        RecordRefusal.NOT_IN_SCOPE -> throw ConflictException("The entity is not in the rule's scope")
        RecordRefusal.MODE_MISMATCH -> throw ConflictException(modeMismatch)
    }
}

/**
 * The people's routes of the conformance feature (`.claude/docs/conformance.md` "The people reads", "The attestation write" and
 * "Re-check", section 6.10): the reads, and the two writes — a person's attestation of a MANUAL rule and a person's re-check request
 * against an AUTOMATED one.
 */
fun Application.configureConformanceRoutes() {
    val config = attributes[ConformanceConfigKey]
    val service = attributes[ConformanceServiceKey]

    // The twins stay registered while the feature is off — the anonymous sweep (`AnonymousAccessTest`) walks every `/api/v1` operation —
    // so a signed-in caller of a disabled deployment gets a typed 404 instead (the integration paths simply do not exist).
    fun ApplicationCall.requireEnabled() {
        if (!config.enabled) throw NotFoundException(NOT_ENABLED)
    }

    routing {
        authenticate {
            // Reads, any authenticated user (the shared-workspace posture), never audited.
            get<ConformanceRoute.Status> {
                call.caller()
                call.respond(HttpStatusCode.OK, ConformanceStatusResponse(config.enabled))
            }
            get<ConformanceRoute.Rules> {
                call.caller()
                call.requireEnabled()
                val paging = call.parsePaging(
                    sortable = CONFORMANCE_RULE_SORT_FIELDS,
                    defaultSort = listOf(SortField("key", descending = false)),
                )
                call.respond(HttpStatusCode.OK, service.listRules(paging))
            }
            // The next three answer what their integration counterparts answer (the records page adds only `discounted`, 2.45.0):
            // the same service calls.
            get<ConformanceRoute.Rules.Key> { route ->
                call.caller()
                call.requireEnabled()
                // The ledger-budgeted body, ENCODED inside the service's reservation (`readRuleBody`): the same bytes `respond` would send.
                call.respond(TextContent(service.readRuleBody(route.key).orNotFound("Rule"), JSON_UTF8, HttpStatusCode.OK))
            }
            get<ConformanceRoute.Rules.Key.Summary> { route ->
                call.caller()
                call.requireEnabled()
                call.respond(HttpStatusCode.OK, service.summary(route.parent.key).orNotFound("Rule"))
            }
            get<ConformanceRoute.Rules.Key.Records> { route ->
                call.caller()
                call.requireEnabled()
                // The order is the contract's (severity, then identifier): no `sort` parameter, so any value is a 400.
                val paging = call.parsePaging(sortable = emptySet())
                val parameters = call.request.queryParameters
                val status = parseStatusFilter(parameters.singleValue("status"))
                val team = parameters.optionalString("team")
                // The people's rows add Toadie's own `discounted` marker (2.45.0, V59); the machine route's stay 6.7's exactly.
                call.respond(HttpStatusCode.OK, service.recordsForPeople(route.parent.key, status, team, paging).orNotFound("Rule"))
            }
            // The ADMIN reset of a rule's revision floors (V57). Order of answers: 401, 403 (not an admin), the disabled 404, 400 (the path
            // key), 404 (unknown key). The GET is the pending state the page's badge reads; the POST audits and answers it. The POST's
            // OPTIONAL body (2.89.0, `floor`) is judged right after the path key and BEFORE the unknown-key 404, the attestation POST's
            // order in this file (400 path, 400 body, 404): a malformed body is the caller's own, whatever the key. The DELETE (2.89.0)
            // withdraws a waiting reset: the GET's order, `204` whether or not one was waiting, audited only when one was.
            get<ConformanceRoute.Rules.Key.RevisionReset> { route ->
                requireAdmin(call.caller())
                call.requireEnabled()
                requireRuleKey(route.parent.key, "path key")
                call.respond(HttpStatusCode.OK, service.revisionResetState(route.parent.key).orNotFound("Rule"))
            }
            post<ConformanceRoute.Rules.Key.RevisionReset> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                call.requireEnabled()
                requireRuleKey(route.parent.key, "path key")
                val floor = call.receiveRevisionReset().floor
                val reset = service.resetRevisionFloors(route.parent.key, floor).orNotFound("Rule")
                // `revision` is the stored one the reset left in place, `waiversRevision` the one it cleared (null = none; the current
                // one for a RULE reset, which leaves the waiver floor alone).
                audit(
                    "conformance.rule_revision_reset",
                    "byUserId" to caller.userId.toLong(),
                    "key" to reset.key,
                    "revision" to reset.revision,
                    "waiversRevision" to reset.waiversRevision,
                    "floor" to floor.name,
                )
                call.respond(HttpStatusCode.OK, reset.done(floor))
            }
            delete<ConformanceRoute.Rules.Key.RevisionReset> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                call.requireEnabled()
                requireRuleKey(route.parent.key, "path key")
                val cancel = service.cancelRevisionReset(route.parent.key).orNotFound("Rule")
                // Only a withdrawn reset is a mutation: with none waiting nothing was written, so nothing is audited.
                cancel.cancelledResetAt?.let { resetAt ->
                    audit(
                        "conformance.rule_revision_reset_cancelled",
                        "byUserId" to caller.userId.toLong(),
                        "key" to route.parent.key,
                        "resetAt" to resetAt,
                    )
                }
                call.respond(HttpStatusCode.NoContent)
            }
            get<EntityConformanceRoute.Attestations> { route ->
                call.caller()
                call.requireEnabled()
                requireRuleKey(route.key, "path key")
                val paging = call.parsePaging(sortable = CONFORMANCE_ATTESTATION_SORT_FIELDS, defaultSort = HISTORY_DEFAULT_SORT)
                call.respond(HttpStatusCode.OK, service.attestations(route.parent.id, route.key, paging).orRefused())
            }
            // The runner's result history (2.46.0): the attestation history's twin (same order of answers), no bucket, no audit.
            get<EntityConformanceRoute.Results> { route ->
                call.caller()
                call.requireEnabled()
                requireRuleKey(route.key, "path key")
                val paging = call.parsePaging(sortable = CONFORMANCE_RESULT_SORT_FIELDS, defaultSort = HISTORY_DEFAULT_SORT)
                call.respond(HttpStatusCode.OK, service.runnerResults(route.parent.id, route.key, paging).orRefused())
            }
            // The two writes, behind the per-user attestation bucket (auth/RateLimits.kt, `conformance.attestationsPerMinute`): the bucket
            // is a route interceptor, so it runs AFTER `authenticate` (a 401 still comes first) and BEFORE this handler — a throttled
            // caller gets the 429 before the disabled 404, the path or body 400s or any database read, and every POST counts, refused
            // ones too. Order of answers after it: the disabled 404, 400 (path, then body), 404 (entity, then rule), 409 (rule not
            // ACTIVE, entity not in scope, rule AUTOMATED) — the service resolves the last verdicts under the writer lock.
            rateLimit(RateLimitName(CONFORMANCE_ATTEST_RATE_LIMIT)) {
                post<EntityConformanceRoute.Attestations> { route ->
                    val caller = call.caller()
                    call.requireEnabled()
                    requireRuleKey(route.key, "path key")
                    val request = sanitizeAttestation(call.receiveAttestation())
                    val attestation = service.attest(route.parent.id, route.key, request, caller.userId).orRefused()
                    // Never the note or the URL: a boolean says whether evidence was attached.
                    audit(
                        "conformance.attested",
                        "byUserId" to caller.userId.toLong(),
                        "key" to route.key,
                        "entityId" to route.parent.id.toLong(),
                        "attestationId" to attestation.id,
                        "verdict" to attestation.verdict,
                        "evidence" to (attestation.evidenceUrl != null),
                    )
                    // No member GET exists: the Location is the collection the new row is listed in.
                    call.response.header(HttpHeaders.Location, call.application.href(route))
                    call.respond(HttpStatusCode.Created, attestation)
                }
                // The re-check shares the attestation bucket (any authenticated user, per user): same interceptor, so the same order —
                // 401, 429, the disabled 404, the path 400, then 404 (entity, rule) and 409 (not ACTIVE, not in scope, rule MANUAL).
                // No body is read.
                post<EntityConformanceRoute.Recheck> { route ->
                    val caller = call.caller()
                    call.requireEnabled()
                    requireRuleKey(route.key, "path key")
                    val request = service.requestRecheck(route.parent.id, route.key).orRefused(AUTOMATED_ONLY_MISMATCH)
                    // Only a request that set the flag is a mutation: a repeat while pending writes and audits nothing.
                    if (request.changed) {
                        audit(
                            "conformance.recheck_requested",
                            "byUserId" to caller.userId.toLong(),
                            "key" to route.key,
                            "entityId" to route.parent.id.toLong(),
                        )
                    }
                    call.respond(HttpStatusCode.OK, ConformanceRecheckResponse(request.requestedAt))
                }
            }
            get<EntityConformanceRoute> { route ->
                call.caller()
                call.requireEnabled()
                val paging = call.parsePaging(sortable = emptySet())
                call.respond(HttpStatusCode.OK, service.entityRecords(route.id, paging).orNotFound("Entity"))
            }
        }
    }
}

/** What `ContentNegotiation { json() }` labels a JSON body: the label of a text answer that must equal `respond(value)`. */
private val JSON_UTF8 = ContentType.Application.Json.withCharset(Charsets.UTF_8)
