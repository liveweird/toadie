package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.conformance.ConformanceOverrides
import ch.nokillswit.conformance.ConformanceOverridesKey
import ch.nokillswit.conformance.ConformanceReconcilerKey
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.integration.IntegrationClientService
import ch.nokillswit.integration.IntegrationScope
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared fixtures of the runner-surface tests (`/due`, `/results`, the re-check): a blueprint that REALLY declares the `repository`
 * string property (a raw repository-index row is wiped by any reconciler cycle unless its entity's blueprint declares it), entities
 * carrying real repository values, the two machine calls and a `report` key.
 */

internal fun runnerBlueprint(id: String) = BlueprintRequest(
    identifier = id,
    title = "T",
    schema = BlueprintSchema(properties = mapOf("repository" to PropertyDefinition(type = "string"))),
    ownership = OwnershipDefinition(type = "Direct"),
)

internal fun runnerEntity(blueprint: String, id: String, repository: String? = null) = EntityRequest(
    blueprint = blueprint,
    identifier = id,
    title = "Title $id",
    properties = buildJsonObject { if (repository != null) put("repository", repository) },
)

/** A unique, valid repository address: the index is global in the shared container, so no two tests may share one. */
internal fun uniqueRepository(): String = "https://github.com/acme/${UUID.randomUUID().toString().substring(0, 12)}"

/** A result row's JSON: by identity when [identifier] is given, else by [repository]; every optional member is left out when null. */
internal fun resultRow(
    rule: String,
    checkId: String,
    checkedAt: Long,
    verdict: String = "PASS",
    repository: String? = null,
    blueprint: String? = null,
    identifier: String? = null,
    evidenceUrl: String? = null,
    message: String? = null,
): JsonObject = buildJsonObject {
    put("rule", rule)
    put("checkId", checkId)
    put(
        "entity",
        buildJsonObject {
            if (blueprint != null) put("blueprint", blueprint)
            if (identifier != null) put("identifier", identifier)
            if (repository != null) put("repository", repository)
        },
    )
    put("verdict", verdict)
    put("checkedAt", checkedAt)
    if (evidenceUrl != null) put("evidenceUrl", evidenceUrl)
    if (message != null) put("message", message)
}

internal fun resultsBody(runId: String, vararg rows: JsonElement): String =
    buildJsonObject {
        put("runId", runId)
        put("results", JsonArray(rows.toList()))
    }.toString()

internal suspend fun HttpClient.postResults(apiKey: String?, body: String): HttpResponse =
    post("/integration/conformance/v1/results") {
        contentType(ContentType.Application.Json)
        apiKey?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        setBody(body)
    }

internal suspend fun HttpClient.getDue(apiKey: String?, query: String): HttpResponse =
    get("/integration/conformance/v1/due$query") {
        apiKey?.let { header(HttpHeaders.Authorization, "Bearer $it") }
    }

internal suspend fun HttpResponse.jsonObject(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

/** The answers of a `/results` response, in request order. */
internal suspend fun HttpResponse.answers(): List<JsonObject> = jsonObject().getValue("results").jsonArray.map { it.jsonObject }

internal fun JsonObject.text(member: String): String = getValue(member).jsonPrimitive.content

internal fun JsonObject.statusOf(): String = text("status")

/**
 * A key of [scope] with its own service account, named [name] (the reporter's name snapshot of a `report` key). A `report` key is minted
 * UNBOUND (`check_ids` NULL, the state of a key created before V58) unless [checkIds] binds it: the service refuses to create an unbound
 * one, so it is created bound and the column is then cleared, which keeps the meaning of every older runner test.
 */
internal suspend fun mintScopedKey(
    scope: IntegrationScope,
    name: String = "ci-${UUID.randomUUID()}",
    checkIds: List<String>? = null,
): Triple<UInt, String, String> {
    val owner = TestUsers.seed(uniqueEmail("cf-run-owner"), "pw")
    val unbound = scope == IntegrationScope.REPORT && checkIds == null
    val created = TestIntegrationClients.service.create(name, owner, scope, if (unbound) listOf("unbound-placeholder") else checkIds)
    if (unbound) clearCheckIds(created.id)
    return Triple(created.id, created.apiKey, name)
}

/**
 * A `report` key whose results an administrator DISCOUNTED (V59): (client id, api key, the key's service-account user id: its
 * reporter id).
 */
internal suspend fun mintDiscountedKey(): Triple<UInt, String, UInt> {
    val (id, apiKey, _) = mintScopedKey(IntegrationScope.REPORT)
    val change = TestIntegrationClients.service.setResultsDiscount(id, true)
    return Triple(id, apiKey, checkNotNull(change.serviceUserId))
}

/** NULLs a `report` client's `check_ids` on the shared test database: the pre-V58 "unrestricted" state. */
internal suspend fun clearCheckIds(clientId: UInt) {
    suspendTransaction(TestIntegrationClients.service.database) {
        IntegrationClientService.IntegrationClients.update({ IntegrationClientService.IntegrationClients.id eq clientId }) {
            it[checkIds] = null
        }
    }
}

internal fun jsonString(value: String): JsonElement = JsonPrimitive(value)

/**
 * One enabled app with the FEATURE CLOCK pinned (moved by tests through [now]) and no background reconciler cycle (a test runs its own,
 * which also refreshes the repository index). [attestationsPerMinute] is high by default: the re-check tests post far more than 30 a
 * minute (the rate-limit test owns the limit).
 */
internal class RunnerApp(
    start: String = "2026-12-01T12:00:00Z",
    private val maxWaiverBytes: Long? = null,
    /** The `$rules`/`$violations` record cap (`ConformanceOverrides.maxQueryRecords`); null = the real one. */
    private val maxQueryRecords: Int? = null,
    /** The reconciler's first-cycle delay: the default keeps the loop out of the way (a test runs its own cycles). */
    private val firstCycleDelayMillis: Long = 3_600_000L,
    /** The wake spacing of an entity-write-woken cycle; null = the real one. */
    private val wakeSpacingMillis: Long? = null,
) {
    lateinit var app: Application
    val now = AtomicLong(Instant.parse(start).toEpochMilli())

    suspend fun start(builder: ApplicationTestBuilder, vararg extra: Pair<String, String>) {
        builder.configureApp(
            "integration.enabled" to "true",
            "conformance.enabled" to "true",
            "conformance.attestationsPerMinute" to "600",
            *extra,
        )
        builder.application {
            app = this
            attributes.put(
                ConformanceOverridesKey,
                ConformanceOverrides(
                    clock = now::get,
                    firstCycleDelayMillis = firstCycleDelayMillis,
                    maxWaiverBytes = maxWaiverBytes,
                    maxQueryRecords = maxQueryRecords,
                    wakeSpacingMillis = wakeSpacingMillis,
                ),
            )
        }
        builder.startApplication()
        TestRefTargets.ensure()
    }

    /** One reconcile cycle over [key]: opens the records of the entities in scope and refreshes the repository index. */
    suspend fun cycle(key: String) = app.attributes[ConformanceReconcilerKey].runCycle(setOf(key))
}
