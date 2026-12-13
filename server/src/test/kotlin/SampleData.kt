package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintList
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintResponse
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.blueprints.isSystemIdentifier
import ch.nokillswit.entities.EntityResponse
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlin.test.assertEquals

/**
 * Shared helpers for the numbered JSON sample sets under
 * `sample-data/port/commerce-payments/` — the blueprint set
 * (the baseline ontology, [SampleBlueprintsTest]) and its entity set ([SampleEntitiesTest]) both
 * read their fixtures this way. Test cwd is `server/` (the Gradle test task's default working
 * directory), so files are read via `../sample-data/port/commerce-payments/<dir>`.
 */
object SampleData {
    /**
     * The public raw-GitHub base every sample blueprint/entity is stamped with (2.10.2) unless a
     * caller opts out — the very same default `sample-data/port/commerce-payments/{blueprints,
     * entities}/load.sh` use, so a freshly loaded sample workspace shows no `SOURCE_MISSING` rows
     * in either loading path.
     */
    const val SAMPLE_SOURCE_BASE = "https://raw.githubusercontent.com/liveweird/toadie/master/sample-data/port/commerce-payments"

    fun numberedFiles(dir: String): List<File> =
        File("../sample-data/port/commerce-payments/$dir")
            .listFiles { f -> f.name.matches(Regex("[0-9]{2}-.*\\.json")) }
            ?.sortedBy { it.name }
            ?: error("sample-data/port/commerce-payments/$dir not found relative to the test working directory")

    /**
     * Loads one sample blueprint file through the real API: a `_`-prefixed identifier (v1.26.0's
     * system blueprints, `_team`/`_user`) is an EXTENSION of the row `V31__system_blueprints.sql`
     * already seeded, so this looks it up by identifier and `PUT`s the file's full desired
     * definition over it (204); every other identifier is `POST`ed fresh (201). Either way the
     * row is re-`GET`, so callers always see the stored, canonical [BlueprintResponse].
     */
    suspend fun loadBlueprint(client: HttpClient, text: String): BlueprintResponse {
        val request = blueprintJson.decodeFromString<BlueprintRequest>(text)
        val id = if (isSystemIdentifier(request.identifier)) {
            val existing = client.get("/api/v1/blueprints").body<BlueprintList>().items
                .first { it.identifier == request.identifier }
            val put = client.put("/api/v1/blueprints/${existing.id}") {
                contentType(ContentType.Application.Json)
                setBody(text)
            }
            assertEquals(HttpStatusCode.NoContent, put.status, "PUT ${request.identifier}: ${put.bodyAsText()}")
            existing.id
        } else {
            val post = client.post("/api/v1/blueprints") {
                contentType(ContentType.Application.Json)
                setBody(text)
            }
            assertEquals(HttpStatusCode.Created, post.status, "POST ${request.identifier}: ${post.bodyAsText()}")
            post.body<BlueprintResponse>().id
        }
        return client.get("/api/v1/blueprints/$id").body()
    }

    /**
     * Loads a full blueprint set through the real API in TWO PASSES, mirroring
     * `sample-data/port/commerce-payments/blueprints/load.sh` (phase 5, v1.27.0): pass 1
     * [loadBlueprint]s every file, in the given (dependency) order, with
     * `aggregationProperties` STRIPPED — an aggregation's
     * `target` must already be an ACTIVE blueprint
     * (`BlueprintService.requireTargetsExist`/`.claude/docs/persistence.md` "Blueprint targets
     * under concurrency (V27)"), so a forward-referencing rollup (domain -> system, system ->
     * service/workload) names a blueprint that has not loaded yet. Pass 2 `PUT`s the FULL
     * definition back onto every blueprint that actually declares `aggregationProperties`, now
     * that every target exists. Returns the FINAL (post-pass-2) response per identifier.
     *
     * [sourceUrl] (default `true`, 2.10.2) attaches `sourceUrl = SAMPLE_SOURCE_BASE/blueprints/
     * <file name>` to every request on BOTH passes — `sample-data/port/commerce-payments/
     * blueprints/load.sh`'s own default — so a caller that wants the pre-2.10.2 source-less
     * behavior (e.g. a dedicated regression) passes `false`.
     */
    suspend fun loadBlueprints(client: HttpClient, files: List<File>, sourceUrl: Boolean = true): Map<String, BlueprintResponse> {
        val decoded = files.map { file ->
            val request = blueprintJson.decodeFromString<BlueprintRequest>(file.readText())
            file to if (sourceUrl) request.copy(sourceUrl = "$SAMPLE_SOURCE_BASE/blueprints/${file.name}") else request
        }

        decoded.forEach { (_, request) ->
            loadBlueprint(client, blueprintJson.encodeToString(request.copy(aggregationProperties = emptyMap())))
        }

        val idByIdentifier = client.get("/api/v1/blueprints").body<BlueprintList>().items.associate { it.identifier to it.id }

        decoded.filter { (_, request) -> request.aggregationProperties.isNotEmpty() }.forEach { (_, request) ->
            val id = idByIdentifier.getValue(request.identifier)
            val put = client.put("/api/v1/blueprints/$id") {
                contentType(ContentType.Application.Json)
                setBody(blueprintJson.encodeToString(request))
            }
            assertEquals(HttpStatusCode.NoContent, put.status, "PUT (aggregations) ${request.identifier}: ${put.bodyAsText()}")
        }

        return decoded.associate { (_, request) ->
            request.identifier to client.get("/api/v1/blueprints/${idByIdentifier.getValue(request.identifier)}").body<BlueprintResponse>()
        }
    }

    /**
     * The checked-in Backstage sample (`sample-data/backstage/commerce-payments/catalog-info.yaml`) as catalog
     * documents - the multi-document YAML read with Jackson, `apiVersion` dropped (the catalog document has
     * none). The one reader behind [SampleCatalogTest] and [SampleConversionTest].
     */
    fun backstageSampleFiles(): List<ch.nokillswit.catalog.CatalogFile> {
        val text = File("../sample-data/backstage/commerce-payments/catalog-info.yaml").readText()
        val yaml = com.fasterxml.jackson.databind.ObjectMapper(com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
        val json = com.fasterxml.jackson.databind.ObjectMapper()
        val documents = yaml.readerFor(com.fasterxml.jackson.databind.JsonNode::class.java)
            .readValues<com.fasterxml.jackson.databind.JsonNode>(text).readAll()
        return documents.filterNot { it.isNull }.map { document ->
            (document as com.fasterxml.jackson.databind.node.ObjectNode).remove("apiVersion")
            Json.decodeFromString(json.writeValueAsString(document))
        }
    }

    /**
     * `GET /api/v1/entities/{id}` for every id in [ids], issued a few at a time ([READ_CONCURRENCY]) and returned in the order of
     * [ids] — the sample sets re-read all 76 entities after a bulk load, and doing that one request at a
     * time was most of those tests' read time. Each response still goes through the client's status
     * and OpenAPI-conformance checks exactly like a single `get`.
     */
    suspend fun getEntities(client: HttpClient, ids: List<UInt>): List<EntityResponse> =
        // At most READ_CONCURRENCY in flight: the suite answers a read-ledger shortfall with an immediate 429 (no wait) and the
        // 4-worker entity-jq pool drops a computed value it cannot queue, so an unbounded burst could make a read flaky.
        ids.chunked(READ_CONCURRENCY).flatMap { chunk ->
            coroutineScope { chunk.map { id -> async { client.get("/api/v1/entities/$id").body<EntityResponse>() } }.awaitAll() }
        }

    private const val READ_CONCURRENCY = 4

    val requiredHierarchies = arrayOf("composition", "deployment")

    /** Snapshots the shared hierarchy dictionary, retaining ids so referenced rows stay updates. */
    suspend fun snapshotHierarchies(): List<ch.nokillswit.dictionaries.DictionaryEntryInput> =
        TestHierarchies.service.read(ch.nokillswit.dictionaries.Dictionary.HIERARCHY).map {
            ch.nokillswit.dictionaries.DictionaryEntryInput(id = it.id, value = it.value, isDefault = it.isDefault)
        }

    /** Restores the exact hierarchy values captured before a sample test changed shared state. */
    suspend fun restoreHierarchies(snapshot: List<ch.nokillswit.dictionaries.DictionaryEntryInput>) {
        TestHierarchies.service.replace(
            ch.nokillswit.dictionaries.Dictionary.HIERARCHY,
            ch.nokillswit.dictionaries.DictionaryUpdateRequest(snapshot),
        )
    }

    /**
     * Cleanup counterpart to [loadBlueprints]'s two-pass load: `domain.critical_systems`
     * targets `system`, whose own `domain` relation targets `domain` back, so the two form a
     * genuine two-node reference cycle — [TestBlueprints.remove]'s order-independent retry loop
     * can delete a CHAIN (it removes whichever blueprints have no remaining referrer, then
     * retries the rest), but never a cycle, since neither of the two ever loses its last
     * referrer. Strips `aggregationProperties` from every NON-SYSTEM blueprint in
     * [requestsByIdentifier] that declares one, via a direct service update (no HTTP; dropping a
     * family only narrows the definition, so no re-validation concern), breaking the cycle so
     * [TestBlueprints.remove] can then delete every identifier in plain referrer order. `_team`'s
     * own `member_count` needs no such treatment: [TestBlueprints.restoreSystemBlueprints]
     * resets it (and every other system-blueprint extension) directly, never going through
     * [TestBlueprints.remove] at all.
     */
    suspend fun stripAggregationsForCleanup(requestsByIdentifier: Map<String, BlueprintRequest>) {
        val rowsByIdentifier = TestBlueprints.service.list().associateBy { it.identifier }
        requestsByIdentifier.values
            .filter { !isSystemIdentifier(it.identifier) && it.aggregationProperties.isNotEmpty() }
            .forEach { request ->
                val row = rowsByIdentifier[request.identifier] ?: return@forEach
                TestBlueprints.service.update(row.id, request.copy(aggregationProperties = emptyMap()))
            }
    }

    /** [text] decoded as a request and re-encoded via [blueprintJson] — the canonical, defaults-expanded form. */
    fun canonicalBlueprint(text: String): JsonElement =
        Json.parseToJsonElement(blueprintJson.encodeToString(blueprintJson.decodeFromString<BlueprintRequest>(text)))

    /** The definitional fields of a stored [BlueprintResponse], reshaped back into a [BlueprintRequest]. */
    fun BlueprintResponse.asRequest() = BlueprintRequest(
        identifier = identifier,
        title = title,
        description = description,
        icon = icon,
        schema = schema,
        relations = relations,
        mirrorProperties = mirrorProperties,
        calculationProperties = calculationProperties,
        aggregationProperties = aggregationProperties,
        ownership = ownership,
        hierarchyRelations = hierarchyRelations,
        tiers = tiers,
    )
}
