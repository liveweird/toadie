package ch.nokillswit.integration

import ch.nokillswit.conformance.requireCheckId
import ch.nokillswit.infra.paging.PageResponse
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A key's scope (2.15.0): `read` grants the GraphQL API and the MCP read tools; `write`
 * additionally grants the MCP entity write tools. 2.39.0 adds `rules` (Hammurabi's key: the rule routes of
 * `/integration/conformance/v1` and nothing else) and 2.41.0 gives `report` its surface (a CI runner's key: the
 * two runner routes, `GET …/due` and `POST …/results`, and nothing else; offered by the SPA's create form, like the API, while
 * conformance is enabled).
 * Immutable once created — rotate by creating a new client. Every client, regardless of scope, is
 * paired with its own service account (V41) so an entity write made through the MCP endpoint, or
 * a rule pushed through the conformance surface, carries an ordinary user id.
 * `.claude/docs/integration-api.md` holds the scope-by-surface matrix.
 */
@Serializable
enum class IntegrationScope {
    @SerialName("read") READ,
    @SerialName("write") WRITE,
    @SerialName("rules") RULES,
    @SerialName("report") REPORT,
}

@Serializable
data class IntegrationClientRequest(
    val name: String,
    val scope: IntegrationScope = IntegrationScope.READ,
    /** 1..50 check ids a `report` key is bound to (2.45.0); required for `report`, refused for any other scope. */
    val checkIds: List<String>? = null,
)

/** `PUT /api/v1/integration-clients/{id}/check-ids` (2.45.0): the whole new list of a live `report` key. */
@Serializable
data class IntegrationClientCheckIdsRequest(val checkIds: List<String>)

/** `PUT /api/v1/integration-clients/{id}/results-discount` (2.45.0): set or clear a `report` key's discount flag. */
@Serializable
data class IntegrationClientResultsDiscountRequest(val discounted: Boolean)

@Serializable
data class IntegrationClientResponse(
    val id: UInt,
    val name: String,
    val createdAt: Long,
    val createdByName: String,
    val lastUsedAt: Long? = null,
    val revoked: Boolean,
    val revokedAt: Long? = null,
    val scope: IntegrationScope,
    /** A `report` key's sorted check ids; null on every other scope and on a `report` key created before 2.45.0 (UNRESTRICTED). */
    val checkIds: List<String>? = null,
    /** When a `report` key's results were discounted (2.45.0); null = counted (always null on any other scope). */
    val resultsDiscountedAt: Long? = null,
)

/** The one-time create response: only the key's SHA-256 digest is stored. */
@Serializable
data class IntegrationClientCreateResponse(
    val client: IntegrationClientResponse,
    val apiKey: String,
)

typealias IntegrationClientListResponse = PageResponse<IntegrationClientResponse>

// Column limit (integration_clients.name varchar(100)) enforced up-front: 400 instead of a
// DB-level 500. The route checks it for the
// 403-before-400 ordering, and the service re-checks so direct service callers stay guarded.
internal const val MAX_INTEGRATION_CLIENT_NAME_LENGTH = 100

internal fun validateIntegrationClientName(name: String) {
    if (name.isBlank()) throw BadRequestException("Client name must not be blank")
    if (name.length > MAX_INTEGRATION_CLIENT_NAME_LENGTH) {
        throw BadRequestException("Client name must be at most $MAX_INTEGRATION_CLIENT_NAME_LENGTH characters")
    }
}

/** A `report` key names between one and this many check ids. */
internal const val MAX_INTEGRATION_CLIENT_CHECK_IDS = 50

/**
 * The check ids a client may be stored with: a `report` key needs 1..[MAX_INTEGRATION_CLIENT_CHECK_IDS] distinct ids of the push grammar
 * (`requireCheckId`), returned sorted (the stored order); any other scope must carry none (`null` in, `null` out). A `400` otherwise.
 */
internal fun validatedClientCheckIds(scope: IntegrationScope, checkIds: List<String>?): List<String>? {
    if (scope != IntegrationScope.REPORT) {
        if (checkIds != null) throw BadRequestException("checkIds is only allowed on a report key")
        return null
    }
    return requireReportCheckIds(checkIds)
}

/** The list of a `report` key (create or edit): 1..50 distinct valid check ids, sorted. */
internal fun requireReportCheckIds(checkIds: List<String>?): List<String> {
    if (checkIds == null) throw BadRequestException("checkIds is required on a report key")
    if (checkIds.size !in 1..MAX_INTEGRATION_CLIENT_CHECK_IDS) {
        throw BadRequestException("checkIds must hold 1-$MAX_INTEGRATION_CLIENT_CHECK_IDS check ids")
    }
    checkIds.forEach { requireCheckId(it, "checkIds") }
    if (checkIds.toSet().size != checkIds.size) throw BadRequestException("checkIds must not repeat a check id")
    return checkIds.sorted()
}
