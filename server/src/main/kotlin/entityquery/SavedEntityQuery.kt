package ch.nokillswit.entityquery

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.infra.validation.sanitizeMultiLine
import ch.nokillswit.infra.validation.sanitizeSingleLine
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable

/**
 * Saved entity queries (phase 7, v2.1.0 — `.claude/docs/entity-query-language.md`): named,
 * saveable entity-query texts for the Entity graph / Entity hierarchy query bar — the
 * `lenses/Lens.kt` shape verbatim with the nine shared catalog filter slots replaced by ONE
 * query text. A PRIVATE saved query is visible only to its creator; a PUBLIC one is visible to
 * every authenticated user but stays creator-only mutable (ADMIN gets no special access, the
 * standing rule).
 *
 * An ADMIN can additionally mark a PUBLIC saved query as a **check** (2.46.0, V60): the Port
 * Errors report then evaluates it and lists the entities it returns as report-only findings.
 * The flag is NOT part of the creator's PUT body — it has its own ADMIN-only endpoint
 * (`PUT /api/v1/entity-queries/{id}/check`) and the service clears it when its preconditions
 * stop holding (`.claude/docs/entity-query-language.md` "Check queries").
 *
 * The query text is validated STRUCTURALLY and must PARSE (syntax + the supported Cypher
 * subset) — schema validity (unknown blueprints/relations/properties) is deliberately NOT
 * checked at save time: blueprints change, and a stale saved query simply shows its
 * diagnostics the next time it is applied.
 */
enum class SavedEntityQueryVisibility { PRIVATE, PUBLIC }

@Serializable
data class SavedEntityQuery(
    val id: UInt,
    val name: String,
    val visibility: SavedEntityQueryVisibility,
    val query: String,
    /** ADMIN-marked check (V60): always PUBLIC, evaluated by the Port Errors report. */
    val check: Boolean,
    val createdBy: UInt,
    val creatorName: String,
    val creatorDeleted: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
data class SavedEntityQueryList(val items: List<SavedEntityQuery>)

@Serializable
data class SavedEntityQueryRequest(
    val name: String,
    val visibility: SavedEntityQueryVisibility,
    val query: String,
)

/**
 * The body of `PUT /api/v1/entity-queries/{id}/check` — an idempotent set of the ADMIN check flag. [expectedUpdatedAt] (epoch
 * millis) is the `updatedAt` of the row the admin REVIEWED and is REQUIRED when [check] is true (SA-M1): a stored row with a
 * different `updatedAt` is a typed `409` ([EntityQueryChangedException]), so the mark is bound to the text that was read.
 */
@Serializable
data class SavedEntityQueryCheckRequest(val check: Boolean, val expectedUpdatedAt: Long? = null)

/** The row an admin was about to mark as a check changed after they read it → typed `409` `urn:toadie:entity-query-changed`. */
class EntityQueryChangedException : ConflictException("The saved query changed since you reviewed it")

/**
 * The caller already has [MAX_SAVED_ENTITY_QUERIES_PER_USER] active saved queries (2.67.0) → a `400` with its own problem `type`
 * `urn:toadie:saved-query-limit` (mapped in `plugins/ErrorHandling.kt`, the [ch.nokillswit.conformance.ConformanceRegistryFullException]
 * pattern), so the SPA can tell the cap from every other plain `400` (a blank or over-long query, a control character).
 */
class SavedEntityQueryLimitException : BadRequestException(
    "You already have $MAX_SAVED_ENTITY_QUERIES_PER_USER saved queries (the limit); delete one before saving another",
)

const val MAX_SAVED_ENTITY_QUERY_NAME_LENGTH = 100

/**
 * The most saved queries that may carry the check flag at once, and the most the Errors report
 * ever evaluates: marking an 11th is a `400` under a table lock, and the report also reads
 * `ORDER BY id LIMIT` this value, so a flag set by other means still cannot widen the pass.
 */
const val MAX_ERROR_CHECKS = 10

/**
 * The most ACTIVE saved queries one user may have created (2.67.0): the Errors report loads, parses and validates every query its
 * caller can see on every request, so an unbounded creator would grow that work for everyone (2.46.0 audit, L10). A create past it is a
 * `400` under the table lock ([SavedEntityQueryService.create]); a user already above it (rows made before the cap) keeps every
 * query and may still edit and delete them. Soft-deleted queries do not count.
 */
const val MAX_SAVED_ENTITY_QUERIES_PER_USER = 100

/**
 * Trims the name (the `sanitizeSingleLine` convention — control characters → 400) and the
 * query text (`sanitizeMultiLine` — newlines/tabs allowed, other control characters → 400).
 */
fun sanitizedSavedEntityQueryRequest(request: SavedEntityQueryRequest): SavedEntityQueryRequest =
    SavedEntityQueryRequest(
        name = sanitizeSingleLine(request.name, "name"),
        visibility = request.visibility,
        query = sanitizeMultiLine(request.query, "query"),
    )

/**
 * The saved-query validation rules — enforced by the route AND re-checked by the service (the
 * lens idiom). A query that fails to parse throws [EntityQueryInvalidException] carrying the
 * full diagnostics list rather than a plain [BadRequestException] — the one findings-bearing
 * `400` shape this feature reuses from `entities/EntityService.kt`'s own query filter.
 */
fun validateSavedEntityQueryRequest(request: SavedEntityQueryRequest) {
    if (request.name.isEmpty()) throw BadRequestException("name must not be blank")
    if (request.name.length > MAX_SAVED_ENTITY_QUERY_NAME_LENGTH) {
        throw BadRequestException("name must be at most $MAX_SAVED_ENTITY_QUERY_NAME_LENGTH characters")
    }
    if (request.query.isEmpty()) throw BadRequestException("query must not be blank")
    if (request.query.length > MAX_QUERY_LENGTH) {
        throw BadRequestException("query must be at most $MAX_QUERY_LENGTH characters")
    }
    try {
        parseEntityQuery(request.query)
    } catch (cause: QueryException) {
        throw EntityQueryInvalidException(cause.diagnostics).apply { initCause(cause) }
    }
}
