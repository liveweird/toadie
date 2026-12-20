package ch.nokillswit.plugins

import ch.nokillswit.audit.audit
import ch.nokillswit.audit.neutralized
import ch.nokillswit.authz.BadGatewayException
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.PasswordNotSetException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.authz.UnauthorizedException
import ch.nokillswit.auth.sso.SSO_CALLBACK_PATH
import ch.nokillswit.auth.sso.SSO_ERROR_FAILED
import ch.nokillswit.auth.sso.ssoErrorLocation
import ch.nokillswit.catalog.CatalogRevisionConflictException
import ch.nokillswit.conformance.ConformanceRegistryFullException
import ch.nokillswit.entities.EntityChangedException
import ch.nokillswit.entityquery.EntityQueryChangedException
import ch.nokillswit.entityquery.SavedEntityQueryLimitException
import ch.nokillswit.infra.fetch.SourceReferenceConflictException
import ch.nokillswit.infra.validation.InvalidPayloadException
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLDecodeException
import io.ktor.http.content.TextContent
import io.ktor.http.withCharset
import io.ktor.serialization.ContentConvertException
import io.ktor.server.application.*
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.CannotTransformContentToTypeException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.utils.io.ClosedWriteChannelException
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.RoutingPipelineCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import io.r2dbc.spi.R2dbcException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException

/**
 * RFC 7807 problem detail. Serialized as `application/problem+json`.
 *
 * `type` defaults to `about:blank`, in which case `title` is the standard reason phrase for
 * `status` (per the RFC). `detail` is the occurrence-specific message.
 */
@Serializable
data class ProblemDetail(
    val type: String = "about:blank",
    val title: String,
    val status: Int,
    val detail: String? = null,
    val instance: String? = null,
)

/** RFC 7807 media type for error bodies. */
val ProblemJson: ContentType = ContentType("application", "problem+json")

private val problemSerializer = Json { encodeDefaults = true; explicitNulls = false }

/**
 * Respond with an RFC 7807 `application/problem+json` body. Goes through [TextContent] explicitly
 * so ContentNegotiation does not relabel it as `application/json`. Usable from anywhere — including
 * the JWT `challenge`, which runs outside [StatusPages].
 */
suspend fun ApplicationCall.respondProblem(
    status: HttpStatusCode,
    detail: String? = null,
    title: String = status.description,
    instance: String? = null,
    type: String = "about:blank",
) {
    val problem = ProblemDetail(type = type, title = title, status = status.value, detail = detail, instance = instance)
    respond(
        TextContent(
            problemSerializer.encodeToString(ProblemDetail.serializer(), problem),
            ProblemJson.withCharset(Charsets.UTF_8),
            status,
        )
    )
}

private const val PG_UNIQUE_VIOLATION = "23505"

// character_not_in_repertoire: PostgreSQL rejects NUL (0x00) inside text values — a client
// error (nothing legitimate contains NUL), not a server fault.
private const val PG_CHARACTER_NOT_IN_REPERTOIRE = "22021"

/** One cause-chain walk for every predicate below (self included). */
private inline fun Throwable.anyInChain(predicate: (Throwable) -> Boolean): Boolean {
    var cur: Throwable? = this
    while (cur != null) {
        if (predicate(cur)) return true
        cur = cur.cause
    }
    return false
}

private fun Throwable.hasSqlState(state: String): Boolean =
    anyInChain { it is R2dbcException && it.sqlState == state }

private const val MAX_LOGGED_CAUSE_DEPTH = 16

/**
 * Stand-in logged INSTEAD of a database failure. `ExposedR2dbcException.getMessage()` appends the
 * statements that failed (`causedByQueries()` — Exposed 1.6.0 R2DBC renders an unexpandable placeholder
 * there, but nothing pins that), and the driver's own message can quote the offending row, so a
 * database message may carry document contents — the never-log-document-contents rule
 * (`.claude/docs/observability.md`) therefore never lets one through. It
 * carries only the exception classes along the cause chain and the SQLSTATE, plus the ORIGINAL stack
 * trace (so the failing call site stays diagnosable), and never a message.
 */
internal class DatabaseFailureLogged(description: String, original: Throwable) : RuntimeException(description) {
    init {
        stackTrace = original.stackTrace
    }
}

/**
 * What to hand a logger for this throwable: itself, unless a database exception (R2DBC or Exposed) sits
 * in its cause chain, in which case a [DatabaseFailureLogged] with the classes and the SQLSTATE only.
 * Every site that logs a throwable which may come from a query goes through this (`respondInternalError`,
 * the readiness probe's WARN).
 */
internal fun Throwable.safeForLog(): Throwable {
    val classes = ArrayList<String>()
    var sqlState: String? = null
    var hasDatabaseException = false
    var cur: Throwable? = this
    while (cur != null && classes.size < MAX_LOGGED_CAUSE_DEPTH) {
        classes += cur.javaClass.name
        if (cur is R2dbcException) {
            hasDatabaseException = true
            sqlState = sqlState ?: cur.sqlState
        }
        if (cur is ExposedSQLException) {
            hasDatabaseException = true
            sqlState = sqlState ?: cur.sqlState
        }
        cur = cur.cause
    }
    if (!hasDatabaseException) return this
    return DatabaseFailureLogged("database failure (sqlState=${sqlState ?: "none"}, causes=${classes.joinToString(" <- ")})", this)
}

// Internal (not private): the user-import loop classifies per-row duplicates with it.
internal fun Throwable.isUniqueViolation(): Boolean = hasSqlState(PG_UNIQUE_VIOLATION)

internal fun Throwable.isCharacterNotInRepertoire(): Boolean = hasSqlState(PG_CHARACTER_NOT_IN_REPERTOIRE)

// Per-constraint 409 wording: Postgres names the violated unique index in its error message
// ('duplicate key value violates unique constraint "uq_…"'), so the detail can say WHAT
// already exists instead of the generic fallback. Keyed by the partial unique indexes the
// migrations define; an unmapped constraint (a future migration) falls back to the generic.
private val UNIQUE_CONSTRAINT_DETAILS = mapOf(
    "uq_users_email_active" to "A user with this email already exists",
    "uq_catalog_files_entity_active" to "A catalog file with this kind, namespace, and name already exists",
    "uq_dictionary_entries_value_active" to "This value is already in the dictionary",
    "uq_dictionary_entries_default_active" to "Another entry is already flagged as the default",
    "uq_labels_key_active" to "A label with this key already exists",
    "uq_tag_categories_name_active" to "A tag category with this name already exists",
    "uq_entity_types_kind_active" to "This kind already has a type dictionary",
    "uq_annotation_keys_key_active" to "An annotation key with this name already exists",
    "uq_lenses_owner_name_active" to "You already have a lens with this name",
    "uq_entity_queries_owner_name_active" to "You already have a saved query with this name",
    "uq_blueprints_identifier_active" to "A blueprint with this identifier already exists",
    "uq_entities_blueprint_identifier_active" to "An entity with this identifier already exists in this blueprint",
    "uq_conversion_mappings_name_active" to "A conversion mapping with this name already exists",
    "uq_users_sso_identity" to "This single sign-on identity is already linked to an account",
    "uq_integration_clients_key_hash" to "An integration client with this key already exists",
    "uq_integration_clients_service_user" to "This service account already belongs to an integration client",
    "uq_conformance_rules_key" to "A conformance rule with this key already exists",
    "uq_conformance_records_open" to "This entity already has an open record for this rule",
    "uq_conformance_results_run" to "This run has already reported a result for this record",
    "pk_conformance_overrides" to "This rule already has an override for this entity",
    "uq_conformance_waivers_entity" to "This rule already has a waiver for this entity",
)

// Internal (not private) only so UniqueConstraintDetailsTest can pin the whole map without a database.
internal fun Throwable.uniqueViolationDetail(): String {
    var found: String? = null
    anyInChain { t ->
        val message = t.message ?: return@anyInChain false
        found = UNIQUE_CONSTRAINT_DETAILS.entries.firstOrNull { (name, _) -> name in message }?.value
        found != null
    }
    return found ?: "Resource already exists"
}

private suspend fun ApplicationCall.respondConflict(cause: Throwable) =
    respondProblem(HttpStatusCode.Conflict, cause.uniqueViolationDetail())

private suspend fun ApplicationCall.respondDbFailure(cause: Throwable) = when {
    cause.isUniqueViolation() -> respondConflict(cause)
    cause.isCharacterNotInRepertoire() ->
        respondProblem(HttpStatusCode.BadRequest, "Text must not contain the NUL character")
    else -> respondInternalError(cause)
}

// Internal (not private): the JWT `validate`/`challenge` pair in plugins/Security.kt answers a
// revocation-lookup failure with this same catch-all 500 instead of a 401 (the 500-not-401 rule —
// see "An outage reads as 500, never 401" in .claude/docs/security.md).
internal suspend fun ApplicationCall.respondInternalError(cause: Throwable) {
    application.log.error(
        "Unhandled exception while processing ${describedForLog()}",
        cause.safeForLog(),
    )
    respondProblem(HttpStatusCode.InternalServerError, "An unexpected error occurred")
}

// The PATH only: the query string can carry user data (an entity query's text, filters). Neutralized, like an audit value.
private fun ApplicationCall.describedForLog(): String = "${request.local.method.value} ${neutralized(request.path())}"

/**
 * True when [cause] is Ktor giving up on writing an answer (a cancellation, or the closed response channel) AND the connection is
 * really gone: the browser left, which is no server fault. Both halves are needed. Any other exception, and either of these on a
 * live connection, stays on the logged path; so does a timeout, which is a cancellation only by class.
 */
private fun ApplicationCall.clientLeft(cause: Throwable): Boolean {
    val gaveUpWriting = cause is ClosedWriteChannelException || (cause is CancellationException && cause !is TimeoutCancellationException)
    val engineCall = (this as? RoutingCall)?.pipelineCall?.engineCall ?: (this as? RoutingPipelineCall)?.engineCall ?: this
    return gaveUpWriting && (engineCall as? NettyApplicationCall)?.context?.channel()?.isActive == false
}

// ContentNegotiation wraps every converter failure in BadRequestException("Failed to convert
// request body to class ch.nokillswit...", JsonConvertException) — the FQCN is internal
// structure in a client-facing body (MT-007; API-ERR-003) and the text is Ktor-version
// -dependent, so it is replaced with fixed vocabulary. The wrap always carries a
// ContentConvertException in its cause chain; our own validators throw BadRequestException
// with no such cause, so their intentional messages pass through untouched.
private fun Throwable.hasContentConvertCause(): Boolean =
    // Starts at the CAUSE on purpose: a validator's own BadRequestException has no wrap.
    cause?.anyInChain { it is ContentConvertException } == true

// The Resources plugin's path/query decode failures arrive as BadRequestException with this
// exact message (an overflowing id, a non-numeric segment) — equally internal vocabulary.
private const val RESOURCE_DECODE_MESSAGE = "Can't transform call to resource"

// ContentNegotiation's own wrap text ("Failed to convert request body to class <FQCN>"): whatever the cause behind it, a
// body-read or decode failure included, the client never sees the class name (the fixed vocabulary, `authorization.md`).
private const val CONVERT_WRAP_PREFIX = "Failed to convert request body"

private fun clientSafeBadRequestDetail(cause: BadRequestException): String = when {
    cause.hasContentConvertCause() || cause.message?.startsWith(CONVERT_WRAP_PREFIX) == true ->
        "Request body is invalid or does not match the expected schema"
    cause.message == RESOURCE_DECODE_MESSAGE -> "Path or query parameter is malformed"
    else -> cause.message ?: "Bad request"
}

// Path ids are unsigned (UInt) end-to-end, but kotlinx's UInt decoding parses via
// toInt().toUInt() — a negative segment like /users/-1 silently WRAPPED to 4294967295 and
// flowed into the normal lookup instead of failing (MT-005), contradicting the spec's
// `minimum: 0`. No legitimate /api/ path has a negative-integer segment.
private val NEGATIVE_ID_SEGMENT = Regex("""^-\d+$""")

private fun ApplicationCall.hasNegativeIdSegment(): Boolean {
    val path = request.normalizedPath()
    return path.startsWith("/api/") &&
        // The segments of normalizedPath() are already decoded: decoding again would turn `%25` into a lone `%` and throw.
        path.split('/').any { NEGATIVE_ID_SEGMENT.matches(it) }
}

/** The fixed `400` detail for a malformed percent-escape in a query string or a cookie: never the input itself. */
const val MALFORMED_ESCAPE = "Request contains a malformed percent-encoding"

fun Application.configureErrorHandling() {
    install(StatusPages) {
        // The per-IP RateLimit plugin rejects with a bodiless 429; give it the same RFC 7807
        // body every other error carries. NOTE: this status handler intercepts EVERY 429 that
        // StatusPages itself didn't produce — so caller-specific 429s (the login lockout) must
        // go through TooManyRequestsException below (handled calls are marked and skipped),
        // never a direct respondProblem, or their specific detail would be replaced.
        status(HttpStatusCode.TooManyRequests) { call, status ->
            // The SSO callback is a browser navigation from the IdP: EVERY outcome, a throttled one included, ends at the
            // login page's error redirect, never a JSON page (auth/sso/SsoRoutes.kt).
            if (call.request.normalizedPath() == SSO_CALLBACK_PATH) {
                call.respondRedirect(ssoErrorLocation(SSO_ERROR_FAILED))
            } else {
                call.respondProblem(status, "Rate limit exceeded — retry later")
            }
        }
        // Routing's wrong-method-on-an-existing-path rejection is a bodiless 405; give it the
        // RFC 7807 body every other error carries (MT-004; API-ERR-001). No `Allow` header —
        // Ktor does not surface the allowed-method set at this point (noted in the guidelines).
        status(HttpStatusCode.MethodNotAllowed) { call, status ->
            call.respondProblem(status, "Method not allowed for this resource")
        }
        exception<TooManyRequestsException> { call, cause ->
            cause.retryAfterSeconds?.let { call.response.headers.append(HttpHeaders.RetryAfter, it.toString()) }
            call.respondProblem(HttpStatusCode.TooManyRequests, cause.message ?: "Too many requests")
        }
        // The global RequestBodyLimit plugin (plugins/Http.kt) rejects oversized bodies with
        // this exception; give the 413 the RFC 7807 body every other error carries.
        exception<PayloadTooLargeException> { call, _ ->
            call.respondProblem(HttpStatusCode.PayloadTooLarge, "Request body exceeds the size limit")
        }
        // A malformed percent-escape in a query string or a cookie (`?q=%zz`, a cookie `%`) is thrown by Ktor's lazy decoding
        // wherever a handler first reads it: the client's doing, so a fixed-text 400, never a 500 with an ERROR stack that
        // would also carry the raw input (2.43.0; the path's own escapes are `normalizedPath()`'s, plugins/RequestPath.kt).
        exception<URLDecodeException> { call, _ ->
            call.respondProblem(HttpStatusCode.BadRequest, MALFORMED_ESCAPE)
        }
        exception<BadRequestException> { call, cause ->
            // A body ceiling hit WHILE ContentNegotiation reads the channel (the decoded size of a Content-Encoding body,
            // Compression's maxDecodedContentLength) arrives wrapped in the converter's BadRequestException: still the 413.
            if (cause.cause?.anyInChain { it is PayloadTooLargeException } == true) {
                call.respondProblem(HttpStatusCode.PayloadTooLarge, "Request body exceeds the size limit")
            } else {
                call.respondProblem(HttpStatusCode.BadRequest, clientSafeBadRequestDetail(cause))
            }
        }
        // The one findings-bearing 400 shape (v1.31.0): every strict-save rejection that must
        // surface its FULL list of violated checks on the RFC 7807 body — not just an
        // aggregated `detail` string — goes through this ONE handler regardless of feature
        // (EntityInvalidException, CatalogFileInvalidException, …). Each subtype encodes its
        // OWN problem DTO (EntityInvalidProblem, CatalogFileInvalidProblem in the OpenAPI
        // contract) via `problemJson`, so the SPA can paint per-field errors without re-parsing
        // `detail` or asking a sibling `/check` endpoint.
        exception<InvalidPayloadException> { call, cause ->
            call.respond(
                TextContent(
                    cause.problemJson(
                        title = HttpStatusCode.BadRequest.description,
                        status = HttpStatusCode.BadRequest.value,
                        instance = null,
                    ),
                    ProblemJson.withCharset(Charsets.UTF_8),
                    HttpStatusCode.BadRequest,
                ),
            )
        }
        // A POST/PUT with NO Content-Type (a truly body-less request) never enters
        // ContentNegotiation (no converter matches ContentType.Any), so `call.receive` throws
        // this instead of the BadRequestException the converter path wraps malformed JSON in —
        // and it used to escape to the 500 catch-all (v2.34.0; the 22021 central-mapping
        // precedent). Deliberately NOT the abstract ContentTransformationException parent:
        // that would mislabel PayloadTooLarge (413, mapped above) / a future
        // UnsupportedMediaType (415).
        exception<CannotTransformContentToTypeException> { call, _ ->
            call.respondProblem(HttpStatusCode.BadRequest, "Request body is missing or not JSON")
        }
        exception<UnauthorizedException> { call, cause ->
            call.respondProblem(HttpStatusCode.Unauthorized, cause.message ?: "Unauthorized")
        }
        exception<ForbiddenException> { call, cause ->
            // Denials are part of the security audit trail: who tried what they may not do. The PATH
            // only, never the query string: it can carry search text (an email on the Users list),
            // filter values or an entity query's text - the catch-all 500 line's rule.
            audit(
                "authz.denied",
                "method" to call.request.local.method.value,
                "path" to call.request.path(),
                "byUserId" to call.principal<JWTPrincipal>()?.payload?.getClaim("userId")?.asLong(),
                "detail" to cause.message,
            )
            call.respondProblem(HttpStatusCode.Forbidden, cause.message ?: "Forbidden")
        }
        exception<NotFoundException> { call, cause ->
            call.respondProblem(HttpStatusCode.NotFound, cause.message ?: "Resource not found")
        }
        exception<ConflictException> { call, cause ->
            call.respondProblem(HttpStatusCode.Conflict, cause.message ?: "Conflict")
        }
        // CR-B: a full conformance mirror is a 400 with its own type, so Hammurabi tells the deployment alarm from a malformed
        // document. The subclass handler wins over the BadRequestException one above (the most specific class is chosen).
        exception<ConformanceRegistryFullException> { call, cause ->
            call.respondProblem(
                HttpStatusCode.BadRequest,
                cause.message,
                type = "urn:toadie:conformance-registry-full",
            )
        }
        // 2.67.0: the per-user cap on saved entity queries is a 400 with its own type, so the SPA words it exactly (the subclass handler
        // wins over the BadRequestException one above).
        exception<SavedEntityQueryLimitException> { call, cause ->
            call.respondProblem(
                HttpStatusCode.BadRequest,
                cause.message ?: "Saved query limit reached",
                type = "urn:toadie:saved-query-limit",
            )
        }
        exception<PasswordNotSetException> { call, cause ->
            call.respondProblem(
                HttpStatusCode.Conflict,
                cause.message,
                type = "urn:toadie:password-not-set",
            )
        }
        // 2.72.0: "mark as reviewed" over a copy the entity has since moved past (this subclass handler wins over ConflictException).
        exception<EntityChangedException> { call, cause ->
            call.respondProblem(HttpStatusCode.Conflict, cause.message ?: "The entity changed", type = "urn:toadie:entity-changed")
        }
        exception<EntityQueryChangedException> { call, cause ->
            call.respondProblem(
                HttpStatusCode.Conflict,
                cause.message ?: "The saved query changed since you reviewed it",
                type = "urn:toadie:entity-query-changed",
            )
        }
        exception<CatalogRevisionConflictException> { call, cause ->
            call.respondProblem(
                HttpStatusCode.Conflict,
                cause.message,
                type = "urn:toadie:catalog-revision-conflict",
            )
        }
        exception<SourceReferenceConflictException> { call, cause ->
            call.respondProblem(
                HttpStatusCode.Conflict,
                cause.message ?: "Source reference changed while syncing",
                type = "urn:toadie:source-reference-conflict",
            )
        }
        exception<BadGatewayException> { call, cause ->
            call.respondProblem(HttpStatusCode.BadGateway, cause.message ?: "Upstream request failed")
        }
        // Non-unique DB failures fall through to a 500 problem (logged) instead of rethrowing,
        // which would escape StatusPages and yield a bodiless default 500.
        exception<ExposedSQLException> { call, cause ->
            call.respondDbFailure(cause)
        }
        exception<R2dbcException> { call, cause ->
            call.respondDbFailure(cause)
        }
        exception<Throwable> { call, cause ->
            // The decoded-size cap (Compression's maxDecodedContentLength) closes the body channel with the PayloadTooLargeException; a
            // reader that was awaiting content (infra/validation/JsonShapeLimit.kt) sees it as the channel's own
            // ClosedByteChannelException, not wrapped by ContentNegotiation: still the 413.
            if (call.clientLeft(cause)) {
                // Nobody is there to answer. The path only, like the ERROR line of [respondInternalError].
                call.application.log.debug("The client left before its answer to ${call.describedForLog()}")
            } else if (cause.anyInChain { it is PayloadTooLargeException }) {
                call.respondProblem(HttpStatusCode.PayloadTooLarge, "Request body exceeds the size limit")
            } else if (cause.anyInChain { it is ClosedByteChannelException } && !cause.anyInChain { it is ClosedWriteChannelException }) {
                // A REQUEST body channel that closed under its reader (an aborted upload, a broken Content-Encoding stream): the
                // client's doing, never a 500 with an ERROR stack. A response-side ClosedWriteChannelException stays on the
                // catch-all's logged path below.
                call.respondProblem(HttpStatusCode.BadRequest, BODY_UNREADABLE)
            } else {
                call.respondInternalError(cause)
            }
        }
    }
    // The negative-id rejection (MT-005) runs before routing, so no handler ever sees the
    // silently wrapped value; StatusPages above turns the throw into the problem body.
    intercept(ApplicationCallPipeline.Plugins) {
        if (call.hasNegativeIdSegment()) {
            throw BadRequestException("Path id must be a non-negative integer")
        }
    }
}
