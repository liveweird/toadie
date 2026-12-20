package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.BlueprintTiers
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.entities.EntityEventType
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.findByIdentity
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.MCP_MAX_BATCH_SIZE
import ch.nokillswit.integration.MCP_MAX_BODY_BYTES
import ch.nokillswit.integration.MCP_MAX_JSON_VALUES
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The MCP (Model Context Protocol) endpoint (2.15.0, `POST /integration/mcp`, `integration/Mcp.kt`
 * + `McpTools.kt`/`McpReadTools.kt`/`McpWriteTools.kt`) — drives raw JSON-RPC 2.0 over
 * [jsonClient] (the [OpenApiConformance] plugin only validates `/api/` traffic, so it never sees
 * this path).
 *
 * **Stateless-transport finding (verified by running this class).** `respondIntegrationMcp` builds a
 * brand-new [io.modelcontextprotocol.kotlin.sdk.server.Server] +
 * [io.modelcontextprotocol.kotlin.sdk.server.StreamableHttpServerTransport] PER HTTP POST with
 * `setSessionIdGenerator(null)`. In that stateless mode the transport's `validateSession` returns
 * early, so a lone `tools/list`/`tools/call` POST needs NO prior `initialize` — every request here
 * is a single JSON-RPC object. A batch mixing `initialize` with another request is refused by the
 * transport (`Only one initialization request is allowed`), which is why the helper never batches.
 */
class IntegrationMcpTest {
    private suspend fun ApplicationTestBuilder.enabledApp() {
        configureApp("integration.enabled" to "true")
        startApplication()
        TestRefTargets.ensure()
    }

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun initializeRpc(id: Int) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", "initialize")
        put(
            "params",
            buildJsonObject {
                put("protocolVersion", "2025-06-18")
                put("capabilities", buildJsonObject {})
                put("clientInfo", buildJsonObject { put("name", "test"); put("version", "1") })
            },
        )
    }

    private suspend fun HttpClient.mcp(key: String?, method: String, params: JsonObject? = null, id: Int = 1): HttpResponse {
        val call = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            params?.let { put("params", it) }
        }
        val body: JsonElement = if (method == "initialize") initializeRpc(id) else call
        return post("/integration/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            key?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(body.toString())
        }
    }

    private fun toolCallParams(name: String, arguments: JsonObject = buildJsonObject {}) = buildJsonObject {
        put("name", name)
        put("arguments", arguments)
    }

    /** A top-level JSON-RPC 2.0 BATCH (an array of request objects) — the SDK transport dispatches
     *  its calls concurrently, which is exactly the shape M1's serialization/rate-charge guard covers. */
    private suspend fun HttpClient.mcpBatch(key: String?, calls: List<Pair<String, JsonObject>>): HttpResponse {
        val body = JsonArray(
            calls.mapIndexed { index, (method, params) ->
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", index + 1)
                    put("method", method)
                    put("params", params)
                }
            },
        )
        return post("/integration/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            key?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(body.toString())
        }
    }

    private suspend fun HttpResponse.rpc(): JsonObject {
        val text = bodyAsText()
        check(status == HttpStatusCode.OK) { "MCP answered $status: $text" }
        val parsed = Json.parseToJsonElement(text)
        return when (parsed) {
            is JsonArray -> parsed.last().jsonObject
            is JsonObject -> parsed
            else -> error("unexpected MCP response shape: $text")
        }
    }

    private fun simpleBlueprint(id: String) = BlueprintRequest(
        identifier = id,
        title = "T",
        schema = BlueprintSchema(properties = mapOf("note" to PropertyDefinition(type = "string", title = "Note"))),
    )

    private fun referrerBlueprint(id: String, target: String) = BlueprintRequest(
        identifier = id,
        title = "Referrer",
        schema = BlueprintSchema(),
        relations = mapOf("target" to RelationDefinition(title = "Target", target = target, required = false, many = false)),
    )

    private fun entityDocument(blueprint: String, identifier: String, properties: JsonObject = buildJsonObject {}) =
        Json.encodeToJsonElement(
            EntityRequest.serializer(),
            EntityRequest(blueprint = blueprint, identifier = identifier, title = "Title $identifier", properties = properties),
        ).jsonObject

    @Test
    fun `disabled endpoint is absent`() = testApplication {
        usePostgresTestcontainer()
        assertEquals(HttpStatusCode.NotFound, jsonClient().post("/integration/mcp").status)
    }

    @Test
    fun `authentication precedes the JSON-RPC body`() = testApplication {
        enabledApp()
        val plain = jsonClient()
        withAuditCapture { capture ->
            val response = plain.mcp(null, "initialize")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertNotNull(capture.awaitEvent { it.message == "integration.auth_failed" })
        }

        val email = uniqueEmail("mcp-auth")
        TestUsers.seed(email, "pw")
        val jwtClient = authedClient(email, "pw")
        // A login JWT never matches the `toadie_int_...` bearer grammar and is never accepted here.
        assertEquals(HttpStatusCode.Unauthorized, jwtClient.mcp(null, "initialize").status)
        assertEquals(HttpStatusCode.Unauthorized, plain.mcp("not-a-real-key", "initialize").status)
    }

    @Test
    fun `initialize answers server identity and tool capability`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-init"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-init-${UUID.randomUUID()}", owner)
        try {
            val response = jsonClient().mcp(key, "initialize")
            assertEquals(HttpStatusCode.OK, response.status)
            val result = response.rpc()["result"]!!.jsonObject
            assertEquals("toadie", result["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
            assertNotNull(result["capabilities"]!!.jsonObject["tools"])
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `responses carry no null members so the TypeScript client accepts them`() = testApplication {
        // 2.15.1: JSON-response mode goes through Ktor's ContentNegotiation; the application-wide
        // serializer wrote `"resources":null`, `"title":null`, `"_meta":null`, `"$schema":null`, which
        // the official TypeScript SDK's schemas reject (`invalid_union`) — the route now negotiates
        // with the SDK's own `McpJson`. Assert on the RAW bodies, the BlueprintTest posture.
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-nulls"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-nulls-${UUID.randomUUID()}", owner)
        try {
            val client = jsonClient()
            val bodies = listOf(
                client.mcp(key, "initialize", initializeRpc(1)["params"]!!.jsonObject).bodyAsText(),
                client.mcp(key, "tools/list").bodyAsText(),
                client.mcp(key, "tools/call", toolCallParams("get_ontology_revision")).bodyAsText(),
                client.mcpBatch(
                    key,
                    listOf("get_ontology_revision" to buildJsonObject {}, "list_blueprints" to buildJsonObject { put("pageSize", 1) }),
                ).bodyAsText(),
            )
            bodies.forEach { body ->
                assertTrue(body.isNotBlank())
                assertNoNullMembers(Json.parseToJsonElement(body), "$")
            }
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    private fun assertNoNullMembers(element: JsonElement, path: String) {
        when (element) {
            is JsonObject -> element.forEach { (k, v) ->
                assertTrue(v !is JsonNull, "null member at $path.$k — the TypeScript MCP client rejects explicit nulls")
                assertNoNullMembers(v, "$path.$k")
            }
            is JsonArray -> element.forEachIndexed { i, v -> assertNoNullMembers(v, "$path[$i]") }
            else -> Unit
        }
    }

    @Test
    fun `tools list is the same twelve tools for every key regardless of scope`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-toolslist"), "pw")
        val (readId, readKey) = TestIntegrationClients.service.create("mcp-read-${UUID.randomUUID()}", owner, IntegrationScope.READ)
        val (writeId, writeKey) = TestIntegrationClients.service.create("mcp-write-${UUID.randomUUID()}", owner, IntegrationScope.WRITE)
        val expected = setOf(
            "check_entities", "get_blueprint", "get_entity", "get_entity_history", "get_ontology_revision",
            "list_blueprints", "list_entities", "ontology_errors",
            "upsert_entity", "import_entities", "bulk_change_entities", "delete_entity",
        )
        try {
            val readTools = jsonClient().mcp(readKey, "tools/list").rpc()["result"]!!
                .jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet()
            assertEquals(expected, readTools, "a read-scope key must still see all twelve tools listed")

            val writeTools = jsonClient().mcp(writeKey, "tools/list").rpc()["result"]!!
                .jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet()
            assertEquals(expected, writeTools)
        } finally {
            TestIntegrationClients.service.revoke(readId)
            TestIntegrationClients.service.revoke(writeId)
        }
    }

    @Test
    fun `a JSON-RPC batch runs every tools call and answers one result per call`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-batch"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-batch-${UUID.randomUUID()}", owner)
        try {
            val response = jsonClient().mcpBatch(
                key,
                List(3) { "tools/call" to toolCallParams("get_ontology_revision") },
            )
            assertEquals(HttpStatusCode.OK, response.status)
            val results = Json.parseToJsonElement(response.bodyAsText()).jsonArray
            assertEquals(3, results.size)
            val byId = results.associateBy { it.jsonObject["id"]!!.jsonPrimitive.content }
            assertEquals(setOf("1", "2", "3"), byId.keys)
            byId.values.forEach { entry ->
                val result = entry.jsonObject["result"]!!.jsonObject
                assertEquals(null, result["isError"]?.jsonPrimitive?.booleanOrNull)
                assertNotNull(result["structuredContent"]!!.jsonObject["revision"])
            }
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `a batch call beyond the exhausted per-client bucket answers RATE_LIMITED`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-batchrate"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-batchrate-${UUID.randomUUID()}", owner)
        try {
            val client = jsonClient()
            // Warm up the shared per-client bucket (120/min) to exactly one token short of the
            // request this test itself is about to make, so that request's own top-level admission
            // consumes the LAST token — leaving the batch's second tool call with none.
            repeat(119) {
                val warmup = client.get("/integration/graphql/schema") { header(HttpHeaders.Authorization, "Bearer $key") }
                assertEquals(HttpStatusCode.OK, warmup.status)
            }
            val response = client.mcpBatch(
                key,
                listOf(
                    "tools/call" to toolCallParams("get_ontology_revision"),
                    "tools/call" to toolCallParams("get_ontology_revision"),
                ),
            )
            assertEquals(HttpStatusCode.OK, response.status)
            val results = Json.parseToJsonElement(response.bodyAsText()).jsonArray.map { it.jsonObject["result"]!!.jsonObject }
            val outcomes = results.map { it["isError"]?.jsonPrimitive?.booleanOrNull == true }
            assertEquals(listOf(false, true).sorted(), outcomes.sorted(), "exactly one call must succeed and one must be rate-limited")
            val rateLimited = results.first { it["isError"]?.jsonPrimitive?.booleanOrNull == true }
            assertEquals("RATE_LIMITED", rateLimited["structuredContent"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `list_blueprints summary vs full shapes`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-lb"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-lb-${UUID.randomUUID()}", owner)
        val bpId = unique("bp-mcp-lb")
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            val summary = jsonClient().mcp(key, "tools/call", toolCallParams("list_blueprints")).rpc()
            val summaryContent = summary["result"]!!.jsonObject["structuredContent"]!!.jsonObject
            val summaryRow = summaryContent["items"]!!.jsonArray
                .first { it.jsonObject["identifier"]!!.jsonPrimitive.content == bpId }.jsonObject
            assertNotNull(summaryRow["identifier"])
            assertNotNull(summaryRow["properties"])
            assertNotNull(summaryRow["relations"])
            assertEquals(null, summaryRow["schema"])

            val full = jsonClient().mcp(key, "tools/call", toolCallParams("list_blueprints", buildJsonObject { put("full", true) })).rpc()
            val fullContent = full["result"]!!.jsonObject["structuredContent"]!!.jsonObject
            val fullRow = fullContent["items"]!!.jsonArray.first { it.jsonObject["identifier"]!!.jsonPrimitive.content == bpId }.jsonObject
            assertNotNull(fullRow["schema"])
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `blueprint tools emit tiers only when set`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-tiers"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-tiers-${UUID.randomUUID()}", owner)
        val tieredId = unique("bp-mcp-tiered")
        val plainId = unique("bp-mcp-plain")
        try {
            TestBlueprints.service.create(
                simpleBlueprint(tieredId).copy(tiers = BlueprintTiers(blueprint = 1, properties = mapOf("note" to 2))),
                owner,
            )
            TestBlueprints.service.create(simpleBlueprint(plainId), owner)
            suspend fun structured(identifier: String) =
                jsonClient().mcp(key, "tools/call", toolCallParams("get_blueprint", buildJsonObject { put("identifier", identifier) }))
            val tiered = structured(tieredId).rpc()["result"]!!.jsonObject["structuredContent"]!!.jsonObject["tiers"]!!.jsonObject
            assertEquals("1", tiered["blueprint"]!!.jsonPrimitive.content)
            assertEquals("2", tiered["properties"]!!.jsonObject["note"]!!.jsonPrimitive.content)
            assertEquals(null, structured(plainId).rpc()["result"]!!.jsonObject["structuredContent"]!!.jsonObject["tiers"])

            // The summary shape (no `full`) carries tiers too; an untiered row has none.
            val summary = jsonClient().mcp(key, "tools/call", toolCallParams("list_blueprints")).rpc()
            val summaryItems = summary["result"]!!.jsonObject["structuredContent"]!!.jsonObject["items"]!!.jsonArray
            val summaryRow = summaryItems.first { it.jsonObject["identifier"]!!.jsonPrimitive.content == tieredId }.jsonObject
            assertEquals("1", summaryRow["tiers"]!!.jsonObject["blueprint"]!!.jsonPrimitive.content)
            assertEquals(null, summaryItems.first { it.jsonObject["identifier"]!!.jsonPrimitive.content == plainId }.jsonObject["tiers"])

            val full = jsonClient().mcp(key, "tools/call", toolCallParams("list_blueprints", buildJsonObject { put("full", true) })).rpc()
            val fullRow = full["result"]!!.jsonObject["structuredContent"]!!.jsonObject["items"]!!.jsonArray
                .first { it.jsonObject["identifier"]!!.jsonPrimitive.content == tieredId }.jsonObject
            assertNotNull(fullRow["tiers"])
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestBlueprints.remove(tieredId, plainId)
        }
    }

    @Test
    fun `get_blueprint hits and misses`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-gb"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-gb-${UUID.randomUUID()}", owner)
        val bpId = unique("bp-mcp-gb")
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            val hitParams = toolCallParams("get_blueprint", buildJsonObject { put("identifier", bpId) })
            val hit = jsonClient().mcp(key, "tools/call", hitParams).rpc()
            val hitResult = hit["result"]!!.jsonObject
            assertNotEquals(true, hitResult["isError"]?.jsonPrimitive?.content?.toBoolean())
            assertEquals(bpId, hitResult["structuredContent"]!!.jsonObject["identifier"]!!.jsonPrimitive.content)

            val missParams = toolCallParams("get_blueprint", buildJsonObject { put("identifier", unique("bp-missing")) })
            val miss = jsonClient().mcp(key, "tools/call", missParams).rpc()
            val missResult = miss["result"]!!.jsonObject
            assertEquals(true, missResult["isError"]!!.jsonPrimitive.boolean)
            assertEquals("NOT_FOUND", missResult["structuredContent"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `list_entities filters by blueprint and gates properties behind includeProperties`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-le"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-le-${UUID.randomUUID()}", owner)
        val bpId = unique("bp-mcp-le")
        val entId = unique("ent-mcp-le")
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            TestEntities.service.create(
                EntityRequest(blueprint = bpId, identifier = entId, title = "T", properties = buildJsonObject { put("note", "hi") }),
                owner,
            )
            val bareParams = toolCallParams("list_entities", buildJsonObject { put("blueprint", bpId) })
            val bare = jsonClient().mcp(key, "tools/call", bareParams).rpc()
            val bareItems = bare["result"]!!.jsonObject["structuredContent"]!!.jsonObject["items"]!!.jsonArray
            val bareRow = bareItems.single().jsonObject
            assertEquals(entId, bareRow["identifier"]!!.jsonPrimitive.content)
            assertEquals(null, bareRow["properties"])

            val withProps = jsonClient().mcp(
                key,
                "tools/call",
                toolCallParams("list_entities", buildJsonObject { put("blueprint", bpId); put("includeProperties", true) }),
            ).rpc()
            val propsRow = withProps["result"]!!.jsonObject["structuredContent"]!!.jsonObject["items"]!!.jsonArray.single().jsonObject
            assertEquals("hi", propsRow["properties"]!!.jsonObject["note"]!!.jsonPrimitive.content)
            assertNotNull(withProps["result"]!!.jsonObject["structuredContent"]!!.jsonObject["revision"])
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `get_entity matches the REST detail response`() = testApplication {
        enabledApp()
        val ownerEmail = uniqueEmail("mcp-ge")
        val owner = TestUsers.seed(ownerEmail, "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-ge-${UUID.randomUUID()}", owner)
        val bpId = unique("bp-mcp-ge")
        val entId = unique("ent-mcp-ge")
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            val created = TestEntities.service.create(EntityRequest(blueprint = bpId, identifier = entId, title = "T"), owner)
            val rest = authedClient(ownerEmail, "pw").get("/api/v1/entities/${created.id}")
                .body<ch.nokillswit.entities.EntityResponse>()

            val response = jsonClient().mcp(key, "tools/call", toolCallParams("get_entity", buildJsonObject {
                put("blueprint", bpId)
                put("identifier", entId)
            })).rpc()
            val entity = response["result"]!!.jsonObject["structuredContent"]!!.jsonObject
            assertEquals(rest.id.toString(), entity["id"]!!.jsonPrimitive.content)
            assertEquals(rest.identifier, entity["identifier"]!!.jsonPrimitive.content)
            assertEquals(rest.blueprint, entity["blueprint"]!!.jsonPrimitive.content)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `ontology_errors reports a blueprint edit that leaves an entity stale`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-oe"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-oe-${UUID.randomUUID()}", owner)
        val bpId = unique("bp-mcp-oe")
        val entId = unique("ent-mcp-oe")
        try {
            val blueprint = TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            TestEntities.service.create(EntityRequest(blueprint = bpId, identifier = entId, title = "T"), owner)
            TestBlueprints.service.update(
                blueprint.id,
                BlueprintRequest(
                    identifier = bpId,
                    title = "T",
                    schema = BlueprintSchema(
                        properties = mapOf("note" to PropertyDefinition(type = "string", title = "Note")),
                        required = listOf("note"),
                    ),
                ),
            )

            val errorsParams = toolCallParams("ontology_errors", buildJsonObject { put("blueprint", bpId) })
            val response = jsonClient().mcp(key, "tools/call", errorsParams).rpc()
            val content = response["result"]!!.jsonObject["structuredContent"]!!.jsonObject
            assertTrue(content["entities"]!!.jsonObject["total"]!!.jsonPrimitive.content.toInt() >= 1)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `check_entities validates without storing anything`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-check"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-check-${UUID.randomUUID()}", owner)
        val bpId = unique("bp-mcp-check")
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            val validId = unique("ent-mcp-check-ok")
            val invalidId = unique("ent-mcp-check-bad")
            val documents = JsonArray(
                listOf(
                    entityDocument(bpId, validId),
                    entityDocument(bpId, invalidId, buildJsonObject { put("bogus", "x") }),
                ),
            )
            val checkParams = toolCallParams("check_entities", buildJsonObject { put("documents", documents) })
            val response = jsonClient().mcp(key, "tools/call", checkParams).rpc()
            val content = response["result"]!!.jsonObject["structuredContent"]!!.jsonObject
            val summary = content["summary"]!!.jsonObject
            assertEquals(1, summary["CREATED"]!!.jsonPrimitive.content.toInt())
            assertEquals(1, summary["INVALID"]!!.jsonPrimitive.content.toInt())

            val listParams = toolCallParams("list_entities", buildJsonObject { put("blueprint", bpId) })
            val total = jsonClient().mcp(key, "tools/call", listParams).rpc()
            assertEquals(
                0,
                total["result"]!!.jsonObject["structuredContent"]!!.jsonObject["total"]!!.jsonPrimitive.content.toInt(),
                "check_entities must store nothing",
            )
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `get_ontology_revision matches the direct counter read`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-rev"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-rev-${UUID.randomUUID()}", owner)
        try {
            val response = jsonClient().mcp(key, "tools/call", toolCallParams("get_ontology_revision")).rpc()
            val revision = response["result"]!!.jsonObject["structuredContent"]!!.jsonObject["revision"]!!.jsonPrimitive.content.toLong()
            assertEquals(TestOntologyRevision.current(), revision)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `upsert_entity creates then updates, attributed to the client's service account`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-upsert"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-upsert-${UUID.randomUUID()}", owner, IntegrationScope.WRITE)
        val bpId = unique("bp-mcp-upsert")
        val entId = unique("ent-mcp-upsert")
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            val client = jsonClient()
            withAuditCapture { capture ->
                val revisionBefore = TestOntologyRevision.current()
                val created = client.mcp(
                    key,
                    "tools/call",
                    toolCallParams("upsert_entity", buildJsonObject { put("document", entityDocument(bpId, entId)) }),
                ).rpc()
                val createdContent = created["result"]!!.jsonObject["structuredContent"]!!.jsonObject
                assertEquals("CREATED", createdContent["status"]!!.jsonPrimitive.content)
                assertEquals(revisionBefore + 1, TestOntologyRevision.current())

                val storedId = createdContent["id"]!!.jsonPrimitive.content.toUInt()
                val serviceUserId = checkNotNull(entityCreatedBy(storedId))
                assertNotEquals(owner, serviceUserId, "an MCP write must never be attributed to the login user")
                // 2.72.0: the creation is a review, by the service account — the reviewer an MCP write records.
                assertEquals(serviceUserId, TestEntities.reviewOf(storedId).lastReviewedBy)
                val agedAt = TestEntities.twentyYearsAgo()
                TestEntities.backdateReview(storedId, agedAt, by = owner)
                // The flags are the REVIEWER's, not the creator's: the creator here is the service account, the reviewer a person.
                assertEquals(false, TestEntities.service.read(storedId)!!.reviewerServiceAccount)

                val createdEvent = assertNotNull(capture.awaitEvent { it.message == "entity.created" })
                assertTrue(createdEvent.hasKeyValue("byUserId", serviceUserId.toLong()))
                assertTrue(createdEvent.hasKeyValue("import", true))
                assertTrue(createdEvent.hasKeyValue("clientId", clientId.toLong()))

                val updated = client.mcp(
                    key,
                    "tools/call",
                    toolCallParams(
                        "upsert_entity",
                        buildJsonObject { put("document", entityDocument(bpId, entId, buildJsonObject { put("note", "v2") })) },
                    ),
                ).rpc()
                val updatedContent = updated["result"]!!.jsonObject["structuredContent"]!!.jsonObject
                assertEquals("UPDATED", updatedContent["status"]!!.jsonPrimitive.content)
                // ... and so is an MCP update that changes the entity: the service account becomes the reviewer.
                val reviewed = TestEntities.reviewOf(storedId)
                assertEquals(serviceUserId, reviewed.lastReviewedBy)
                assertEquals(true, TestEntities.service.read(storedId)!!.reviewerServiceAccount)
                assertTrue(reviewed.lastReviewedAt > agedAt)

                // The entity's history (V51): an MCP write is an import-pipeline write attributed to the service account.
                val history = TestEntityEvents.of(storedId)
                assertEquals(listOf(EntityEventType.CREATED, EntityEventType.UPDATED), history.map { it.type })
                assertTrue(history.all { it.userId == serviceUserId && it.userServiceAccount }, history.toString())
                assertTrue(history.all { it.params["origin"] == "import" }, history.toString())
                assertEquals(listOf("properties.note"), history.last().params["changed"]?.split(","))

                // 2.70.0: each of those writes stored a version, under the same service account and the same History entry.
                val versions = TestEntityVersions.of(storedId)
                assertEquals(listOf(1, 2), versions.map { it.version })
                assertEquals(listOf("IMPORT", "IMPORT"), versions.map { it.origin })
                assertTrue(versions.all { it.createdBy == serviceUserId }, versions.toString())
                assertEquals(history.map { it.id }, versions.map { it.eventId })
                assertEquals(listOf(null, 1), versions.map { it.changedFields })
                TestEntityVersions.assertInvariants(storedId, kept = 50)
            }
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `upsert_entity stamps an optional source reference`() = testApplication {
        enabledApp()
        val ownerEmail = uniqueEmail("mcp-src")
        val owner = TestUsers.seed(ownerEmail, "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-src-${UUID.randomUUID()}", owner, IntegrationScope.WRITE)
        val bpId = unique("bp-mcp-src")
        val entId = unique("ent-mcp-src")
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            val response = jsonClient().mcp(
                key,
                "tools/call",
                toolCallParams(
                    "upsert_entity",
                    buildJsonObject {
                        put("document", entityDocument(bpId, entId))
                        put("sourceUrl", "https://example.com/x.json")
                    },
                ),
            ).rpc()
            val id = response["result"]!!.jsonObject["structuredContent"]!!.jsonObject["id"]!!.jsonPrimitive.content
            val rest = authedClient(ownerEmail, "pw").get("/api/v1/entities/$id").body<ch.nokillswit.entities.EntityResponse>()
            assertEquals("https://example.com/x.json", rest.sourceUrl)
            assertTrue(rest.lastSyncedAt > 0)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `upsert_entity rejects a document violating the blueprint`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-invalid"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-invalid-${UUID.randomUUID()}", owner, IntegrationScope.WRITE)
        val bpId = unique("bp-mcp-invalid")
        val entId = unique("ent-mcp-invalid")
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            val response = jsonClient().mcp(
                key,
                "tools/call",
                toolCallParams("upsert_entity", buildJsonObject {
                    put("document", entityDocument(bpId, entId, buildJsonObject { put("nonExistentProperty", "x") }))
                }),
            ).rpc()
            val result = response["result"]!!.jsonObject
            assertEquals(true, result["isError"]!!.jsonPrimitive.boolean)
            val content = result["structuredContent"]!!.jsonObject
            assertEquals("INVALID", content["code"]!!.jsonPrimitive.content)
            assertTrue(content["findings"]!!.jsonArray.isNotEmpty())
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `import_entities is report-and-skip`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-import"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-import-${UUID.randomUUID()}", owner, IntegrationScope.WRITE)
        val bpId = unique("bp-mcp-import")
        val okId = unique("ent-mcp-import-ok")
        val badId = unique("ent-mcp-import-bad")
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            val documents = JsonArray(
                listOf(
                    entityDocument(bpId, okId),
                    entityDocument(bpId, badId, buildJsonObject { put("nonExistentProperty", "x") }),
                ),
            )
            val response = jsonClient().mcp(
                key,
                "tools/call",
                toolCallParams("import_entities", buildJsonObject { put("documents", documents) }),
            ).rpc()
            val summary = response["result"]!!.jsonObject["structuredContent"]!!.jsonObject["summary"]!!.jsonObject
            assertEquals(1, summary["CREATED"]!!.jsonPrimitive.content.toInt())
            assertEquals(1, summary["INVALID"]!!.jsonPrimitive.content.toInt())
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestEntities.remove(okId, badId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `delete_entity is idempotent-in-effect (404 the second time)`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-delete"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-delete-${UUID.randomUUID()}", owner, IntegrationScope.WRITE)
        val bpId = unique("bp-mcp-delete")
        val entId = unique("ent-mcp-delete")
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            val stored = TestEntities.service.create(EntityRequest(blueprint = bpId, identifier = entId, title = "T"), owner)
            val client = jsonClient()
            val deleteParams = toolCallParams("delete_entity", buildJsonObject { put("blueprint", bpId); put("identifier", entId) })
            val first = client.mcp(key, "tools/call", deleteParams).rpc()
            val firstResult = first["result"]!!.jsonObject
            assertNotEquals(true, firstResult["isError"]?.jsonPrimitive?.booleanOrNull) // the SDK encodes a null isError explicitly
            assertEquals(true, firstResult["structuredContent"]!!.jsonObject["deleted"]!!.jsonPrimitive.boolean)

            // The delete mints DELETED (V51), attributed to the client's service account, not the entity's creator.
            val deletion = TestEntityEvents.of(stored.id).last()
            assertEquals(EntityEventType.DELETED, deletion.type)
            assertTrue(deletion.userServiceAccount)
            assertNotEquals(owner, deletion.userId)

            val second = client.mcp(key, "tools/call", deleteParams).rpc()
            val secondResult = second["result"]!!.jsonObject
            assertEquals(true, secondResult["isError"]!!.jsonPrimitive.boolean)
            assertEquals("NOT_FOUND", secondResult["structuredContent"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `delete_entity refuses while another entity still references it`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-referrer"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-referrer-${UUID.randomUUID()}", owner, IntegrationScope.WRITE)
        val targetBpId = unique("bp-mcp-target")
        val referrerBpId = unique("bp-mcp-referrer")
        val targetEntId = unique("ent-mcp-target")
        val referrerEntId = unique("ent-mcp-referrer")
        try {
            TestBlueprints.service.create(simpleBlueprint(targetBpId), owner)
            TestBlueprints.service.create(referrerBlueprint(referrerBpId, targetBpId), owner)
            TestEntities.service.create(EntityRequest(blueprint = targetBpId, identifier = targetEntId, title = "T"), owner)
            TestEntities.service.create(
                EntityRequest(
                    blueprint = referrerBpId,
                    identifier = referrerEntId,
                    title = "R",
                    relations = buildJsonObject { put("target", targetEntId) },
                ),
                owner,
            )

            val response = jsonClient().mcp(
                key,
                "tools/call",
                toolCallParams("delete_entity", buildJsonObject { put("blueprint", targetBpId); put("identifier", targetEntId) }),
            ).rpc()
            val result = response["result"]!!.jsonObject
            assertEquals(true, result["isError"]!!.jsonPrimitive.boolean)
            val content = result["structuredContent"]!!.jsonObject
            assertEquals("CONFLICT", content["code"]!!.jsonPrimitive.content)
            assertTrue(content["referrers"]!!.jsonArray.any { it.jsonPrimitive.content == "$referrerBpId/$referrerEntId" })
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestEntities.remove(referrerEntId, targetEntId)
            TestBlueprints.remove(referrerBpId, targetBpId)
        }
    }

    @Test
    fun `every tool that is not marked read-only refuses a read key, and no other tool does`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-gate"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-gate-${UUID.randomUUID()}", owner, IntegrationScope.READ)
        try {
            val client = jsonClient()
            val tools = client.mcp(key, "tools/list").rpc()["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject }
            val (readOnly, writing) = tools.partition { it["annotations"]?.jsonObject?.get("readOnlyHint")?.jsonPrimitive?.boolean == true }
                .let { (read, write) -> read.map { it.toolName() } to write.map { it.toolName() } }
            assertEquals(setOf("upsert_entity", "import_entities", "bulk_change_entities", "delete_entity"), writing.toSet())
            withAuditCapture { capture ->
                for (tool in writing + readOnly) {
                    val content = client.mcp(key, "tools/call", toolCallParams(tool)).rpc()["result"]!!.jsonObject
                    val refused = content["structuredContent"]?.jsonObject?.get("code")?.jsonPrimitive?.content == "FORBIDDEN"
                    assertEquals(tool in writing, refused, "$tool: $content")
                }
                val denied = capture.events.filter {
                    it.message == "integration.scope_denied" && it.hasKeyValue("clientId", clientId.toLong())
                }
                assertEquals(writing.toSet(), denied.map { e -> e.keyValuePairs.single { it.key == "tool" }.value }.toSet())
            }
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    private fun JsonObject.toolName(): String = this["name"]!!.jsonPrimitive.content

    @Test
    fun `a read-scope key cannot call a write tool and nothing is stored`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-readonly"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-readonly-${UUID.randomUUID()}", owner, IntegrationScope.READ)
        val bpId = unique("bp-mcp-readonly")
        val entId = unique("ent-mcp-readonly")
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            withAuditCapture { capture ->
                val response = jsonClient().mcp(
                    key,
                    "tools/call",
                    toolCallParams("upsert_entity", buildJsonObject { put("document", entityDocument(bpId, entId)) }),
                ).rpc()
                val result = response["result"]!!.jsonObject
                assertEquals(true, result["isError"]!!.jsonPrimitive.boolean)
                assertEquals("FORBIDDEN", result["structuredContent"]!!.jsonObject["code"]!!.jsonPrimitive.content)
                val denied = assertNotNull(capture.awaitEvent { it.message == "integration.scope_denied" })
                assertTrue(denied.hasKeyValue("clientId", clientId.toLong()))
                assertTrue(denied.hasKeyValue("tool", "upsert_entity"))
            }
            assertEquals(null, TestEntities.service.findByIdentity(bpId, entId), "a read-scope key must never store an entity")
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `an oversized body is rejected`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-oversized"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-oversized-${UUID.randomUUID()}", owner)
        try {
            val padding = "x".repeat(5 * 1024 * 1024)
            val response = jsonClient().post("/integration/mcp") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(HttpHeaders.Authorization, "Bearer $key")
                setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"padding":"$padding"}}""")
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
            // Our problem body, not the SDK transport's JSON-RPC error.
            assertEquals(ContentType.Application.ProblemJson, response.contentType()?.withoutParameters())
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `a batch of tools call messages over the cap is refused with 400 and no tool ran`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-batchcap"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-batchcap-${UUID.randomUUID()}", owner)
        try {
            withAuditCapture { capture ->
                val calls = List(MCP_MAX_BATCH_SIZE + 1) { "tools/call" to toolCallParams("get_ontology_revision") }
                val response = jsonClient().mcpBatch(key, calls)
                assertEquals(HttpStatusCode.BadRequest, response.status)
                assertEquals(ContentType.Application.ProblemJson, response.contentType()?.withoutParameters())
                assertTrue(response.bodyAsText().contains("MCP batch exceeds $MCP_MAX_BATCH_SIZE messages"))
                assertTrue(capture.events.none { it.message == "integration.mcp_call" }, "no tool may have run")
            }
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `a 4 MiB body of JSON values within the byte limit is refused with the values message`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-values"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-values-${UUID.randomUUID()}", owner)
        try {
            // ~2M elements nested inside ONE message: the message cap passes, the value cap must refuse it.
            val tail = "0,".repeat(2_000_000) + "0"
            val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"x","arguments":{"a":[$tail]}}}"""
            val response = jsonClient().post("/integration/mcp") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(HttpHeaders.Authorization, "Bearer $key")
                setBody(body)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(ContentType.Application.ProblemJson, response.contentType()?.withoutParameters())
            assertTrue(response.bodyAsText().contains("MCP request exceeds $MCP_MAX_JSON_VALUES JSON values"))
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `an oversized streaming body that never completes is refused promptly`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-hang"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-hang-${UUID.randomUUID()}", owner)
        try {
            val never = CompletableDeferred<Unit>()
            val response = withTimeout(5_000) {
                jsonClient().post("/integration/mcp") {
                    header(HttpHeaders.Accept, "application/json, text/event-stream")
                    header(HttpHeaders.Authorization, "Bearer $key")
                    setBody(object : OutgoingContent.WriteChannelContent() {
                        override val contentType = ContentType.Application.Json
                        override suspend fun writeTo(channel: ByteWriteChannel) {
                            channel.writeFully(ByteArray(MCP_MAX_BODY_BYTES.toInt() + 1) { ' '.code.toByte() })
                            channel.flush()
                            never.await()
                        }
                    })
                }
            }
            never.complete(Unit)
            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
            assertEquals(ContentType.Application.ProblemJson, response.contentType()?.withoutParameters())
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `a batch of exactly the cap is answered in full`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-batchmax"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-batchmax-${UUID.randomUUID()}", owner)
        try {
            val response = jsonClient().mcpBatch(key, List(MCP_MAX_BATCH_SIZE) { "tools/list" to buildJsonObject {} })
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(MCP_MAX_BATCH_SIZE, Json.parseToJsonElement(response.bodyAsText()).jsonArray.size)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `a malformed JSON body is the transport's 400 not a 500`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-malformed"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-malformed-${UUID.randomUUID()}", owner)
        try {
            val response = jsonClient().post("/integration/mcp") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(HttpHeaders.Authorization, "Bearer $key")
                setBody("""[{"jsonrpc":"2.0","id":1,"method":""")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `an out-of-range pageSize argument is BAD_REQUEST`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-badreq"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-badreq-${UUID.randomUUID()}", owner)
        try {
            val response = jsonClient().mcp(
                key,
                "tools/call",
                toolCallParams("list_blueprints", buildJsonObject { put("pageSize", 0) }),
            ).rpc()
            val result = response["result"]!!.jsonObject
            assertEquals(true, result["isError"]!!.jsonPrimitive.boolean)
            assertEquals("BAD_REQUEST", result["structuredContent"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `every tools call audits integration mcp_call with the tool name and outcome`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-audit"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-audit-${UUID.randomUUID()}", owner)
        try {
            withAuditCapture { capture ->
                jsonClient().mcp(key, "tools/call", toolCallParams("get_ontology_revision"))
                val event = assertNotNull(capture.awaitEvent { it.message == "integration.mcp_call" })
                assertTrue(event.hasKeyValue("tool", "get_ontology_revision"))
                assertTrue(event.hasKeyValue("ok", true))
                assertTrue(event.hasKeyValue("clientId", clientId.toLong()))
            }
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    // ---- 2.46.0: get_entity_history and bulk_change_entities ---------------------------------------------------------------

    private fun JsonObject.toolContent(): JsonObject = this["result"]!!.jsonObject["structuredContent"]!!.jsonObject

    private fun JsonObject.toolFailed(): Boolean = this["result"]!!.jsonObject["isError"]?.jsonPrimitive?.booleanOrNull == true

    private fun JsonObject.statuses(): List<String> =
        this["results"]!!.jsonArray.map { it.jsonObject["status"]!!.jsonPrimitive.content }

    private fun JsonObject.toolCode(): String = toolContent()["code"]!!.jsonPrimitive.content

    @Test
    fun `get_entity_history answers the REST events, newest first and paged, to a read key`() = testApplication {
        enabledApp()
        val ownerEmail = uniqueEmail("mcp-hist")
        val owner = TestUsers.seed(ownerEmail, "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-hist-${UUID.randomUUID()}", owner, IntegrationScope.READ)
        val bpId = unique("bp-mcp-hist")
        val entId = unique("ent-mcp-hist")
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            val created = TestEntities.service.create(EntityRequest(blueprint = bpId, identifier = entId, title = "T"), owner)
            fun withNote(note: String) = EntityRequest(
                blueprint = bpId, identifier = entId, title = "T", properties = buildJsonObject { put("note", note) },
            )
            TestEntities.service.update(created.id, withNote("v1"), owner)
            TestEntities.service.update(created.id, withNote("v2"), owner)
            val rest = authedClient(ownerEmail, "pw").get("/api/v1/entities/${created.id}/events")
                .body<ch.nokillswit.entities.EntityEventPageResponse>()
            assertEquals(3L, rest.total)

            val client = jsonClient()
            val answer = client.mcp(
                key, "tools/call",
                // the identifier is matched case-insensitively and answered in its stored spelling
                toolCallParams("get_entity_history", buildJsonObject { put("blueprint", bpId); put("identifier", entId.uppercase()) }),
            ).rpc().toolContent()
            val entity = answer["entity"]!!.jsonObject
            assertEquals(created.id.toLong(), entity["id"]!!.jsonPrimitive.content.toLong())
            assertEquals(bpId, entity["blueprint"]!!.jsonPrimitive.content)
            assertEquals(entId, entity["identifier"]!!.jsonPrimitive.content)
            assertEquals(3L, answer["total"]!!.jsonPrimitive.content.toLong())
            val items = answer["items"]!!.jsonArray.map { it.jsonObject }
            assertEquals(rest.items.map { it.id.toString() }, items.map { it["id"]!!.jsonPrimitive.content })
            assertEquals(listOf("UPDATED", "UPDATED", "CREATED"), items.map { it["type"]!!.jsonPrimitive.content })
            assertEquals("properties.note", items.first()["params"]!!.jsonObject["changed"]!!.jsonPrimitive.content)
            assertTrue(items.all { item -> item.values.none { it is JsonNull } }, "no explicit null member")
            // the "history actors" provenance exception (integration-api.md): the display name and the two flags, NEVER the login
            // account's id - the exact member set of an item is pinned, so a new REST member cannot ride into the tool unseen
            val actorKeys = setOf("id", "entityId", "userName", "userDeleted", "userServiceAccount", "timestamp", "type", "params")
            assertEquals(actorKeys, items.first().keys, "the item key set")
            // 2.71.0: the REST events name the version each write stored; the tool's items never carry it (the set above is exact)
            assertTrue(rest.items.all { it.version != null }, "REST fills the version")
            assertTrue(items.none { "version" in it }, "the MCP history item has no version")
            assertTrue(items.all { it.keys.all { member -> member in actorKeys } && "userId" !in it.keys })
            assertTrue(rest.items.all { event -> event.userId != 0u }, "the REST twin still carries the id the tool drops")

            // 2.79.0: values an administrator removed are gone from the tool too, and the entry says so.
            TestEntityEvents.service.redact(created.id, rest.items.first().id, includeRelated = true)
            val cleaned = client.mcp(
                key, "tools/call",
                toolCallParams("get_entity_history", buildJsonObject { put("blueprint", bpId); put("identifier", entId) }),
            ).rpc().toolContent()["items"]!!.jsonArray.map { it.jsonObject["params"]!!.jsonObject }
            assertEquals(setOf("changed", "redactedAt"), cleaned.first().keys)
            assertTrue(cleaned.none { params -> params.values.any { it.jsonPrimitive.content in setOf("v1", "v2") } })

            // paging: the second page of size one is the middle event
            val second = client.mcp(
                key, "tools/call",
                toolCallParams(
                    "get_entity_history",
                    buildJsonObject { put("blueprint", bpId); put("identifier", entId); put("page", 2); put("pageSize", 1) },
                ),
            ).rpc().toolContent()
            val secondIds = second["items"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
            assertEquals(listOf(rest.items[1].id.toString()), secondIds)
            assertEquals(3L, second["total"]!!.jsonPrimitive.content.toLong())

            // unknown entity: NOT_FOUND; an out-of-range page size: BAD_REQUEST
            val unknown = client.mcp(
                key, "tools/call",
                toolCallParams("get_entity_history", buildJsonObject { put("blueprint", bpId); put("identifier", unique("nope")) }),
            ).rpc()
            assertTrue(unknown.toolFailed())
            assertEquals("NOT_FOUND", unknown.toolCode())
            val bad = client.mcp(
                key, "tools/call",
                toolCallParams(
                    "get_entity_history",
                    buildJsonObject { put("blueprint", bpId); put("identifier", entId); put("pageSize", 0) },
                ),
            ).rpc()
            assertEquals("BAD_REQUEST", bad.toolCode())
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    private fun bulkArguments(
        blueprint: String,
        field: String,
        operation: String,
        entities: List<Pair<UInt, Long?>>,
        dryRun: Boolean?,
        value: JsonElement? = null,
    ) = buildJsonObject {
        put("blueprint", blueprint)
        put("field", field)
        put("operation", operation)
        value?.let { put("value", it) }
        put(
            "entities",
            JsonArray(
                entities.map { (id, updatedAt) ->
                    buildJsonObject { put("id", id.toLong()); updatedAt?.let { put("updatedAt", it) } }
                },
            ),
        )
        dryRun?.let { put("dryRun", it) }
    }

    @Test
    fun `bulk_change_entities needs write scope in both modes, a dryRun flag, and stores nothing on a refusal`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-bulk-scope"), "pw")
        val (readId, readKey) = TestIntegrationClients.service.create("mcp-bulk-read-${UUID.randomUUID()}", owner, IntegrationScope.READ)
        val (writeId, writeKey) =
            TestIntegrationClients.service.create("mcp-bulk-write-${UUID.randomUUID()}", owner, IntegrationScope.WRITE)
        val bpId = unique("bp-mcp-bulk-scope")
        val entId = unique("ent-mcp-bulk-scope")
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            val stored = TestEntities.service.create(
                EntityRequest(blueprint = bpId, identifier = entId, title = "T", properties = buildJsonObject { put("note", "a") }),
                owner,
            )
            val client = jsonClient()
            fun call(key: String, dryRun: Boolean?) = toolCallParams(
                "bulk_change_entities",
                bulkArguments(bpId, "properties.note", "SET", listOf(stored.id to null), dryRun, JsonPrimitive("b")),
            ).let { params -> suspend { client.mcp(key, "tools/call", params).rpc() } }

            withAuditCapture { capture ->
                for (dryRun in listOf(true, false)) {
                    val refused = call(readKey, dryRun)()
                    assertTrue(refused.toolFailed())
                    assertEquals("FORBIDDEN", refused.toolCode(), "dryRun=$dryRun")
                }
                assertTrue(capture.events.count { it.message == "integration.scope_denied" } >= 2)
            }
            // the flag is REQUIRED, never defaulted
            val missing = call(writeKey, null)()
            assertTrue(missing.toolFailed())
            assertEquals("BAD_REQUEST", missing.toolCode())
            // ... and a JSON boolean only: the string "false" would otherwise start a real run
            val asString = toolCallParams(
                "bulk_change_entities",
                JsonObject(
                    bulkArguments(bpId, "properties.note", "SET", listOf(stored.id to null), null, JsonPrimitive("b")) +
                        ("dryRun" to JsonPrimitive("false")),
                ),
            )
            val stringFlag = client.mcp(writeKey, "tools/call", asString).rpc()
            assertTrue(stringFlag.toolFailed())
            assertEquals("BAD_REQUEST", stringFlag.toolCode())
            assertEquals(JsonPrimitive("a"), TestEntities.service.read(stored.id)!!.properties["note"], "nothing was stored")
            assertEquals(1, TestEntityEvents.of(stored.id).size)
        } finally {
            TestIntegrationClients.service.revoke(readId)
            TestIntegrationClients.service.revoke(writeId)
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `bulk_change_entities predicts with dryRun and writes strictly without, attributed to the service account`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-bulk"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-bulk-${UUID.randomUUID()}", owner, IntegrationScope.WRITE)
        val bpId = unique("bp-mcp-bulk")
        val idents = listOf(unique("ent-mcp-bulk-a"), unique("ent-mcp-bulk-b"), unique("ent-mcp-bulk-c"))
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            val rows = idents.mapIndexed { index, identifier ->
                TestEntities.service.create(
                    EntityRequest(
                        blueprint = bpId, identifier = identifier, title = "T",
                        // the third entity already holds the target value
                        properties = buildJsonObject { put("note", if (index == 2) "new" else "old") },
                    ),
                    owner,
                )
            }
            val client = jsonClient()
            val targets = rows.map { it.id to null as Long? }
            // 2.72.0: a bulk change is not a review, so the reviewer and the date the rows carry must survive the run.
            val agedAt = TestEntities.twentyYearsAgo()
            rows.forEach { TestEntities.backdateReview(it.id, agedAt, by = owner) }
            val arguments = { dryRun: Boolean ->
                toolCallParams(
                    "bulk_change_entities",
                    bulkArguments(bpId, "properties.note", "SET", targets, dryRun, JsonPrimitive("new")),
                )
            }
            withAuditCapture { capture ->
                val predicted = client.mcp(key, "tools/call", arguments(true)).rpc().toolContent()
                assertEquals(listOf("UPDATED", "UPDATED", "UNCHANGED"), predicted.statuses())
                assertNull(predicted["bulkId"], "a dry run has no run id")
                assertEquals(2, predicted["summary"]!!.jsonObject["UPDATED"]!!.jsonPrimitive.content.toInt())
                assertEquals(JsonPrimitive("old"), TestEntities.service.read(rows[0].id)!!.properties["note"], "the dry run stored nothing")
                assertTrue(capture.events.none { it.message == "entity.updated" && it.hasKeyValue("bulk", true) })

                val applied = client.mcp(key, "tools/call", arguments(false)).rpc().toolContent()
                val bulkId = applied["bulkId"]!!.jsonPrimitive.content
                assertEquals(listOf("UPDATED", "UPDATED", "UNCHANGED"), applied.statuses())
                rows.forEach { assertEquals(JsonPrimitive("new"), TestEntities.service.read(it.id)!!.properties["note"]) }
                rows.forEach {
                    val review = TestEntities.reviewOf(it.id)
                    assertEquals(agedAt, review.lastReviewedAt, "an MCP bulk change is not a review")
                    assertEquals(owner, review.lastReviewedBy)
                }

                // history: origin=bulk + bulkId, attributed to the service account (never the owner), none for the unchanged row
                val event = TestEntityEvents.of(rows[0].id).last()
                assertEquals(EntityEventType.UPDATED, event.type)
                assertEquals("bulk", event.params["origin"])
                assertEquals(bulkId, event.params["bulkId"])
                assertTrue(event.userServiceAccount)
                assertNotEquals(owner, event.userId)
                assertEquals(1, TestEntityEvents.of(rows[2].id).size)

                // audit: one entity.updated per written row, with the field and the client, never the value
                val lines = capture.events.filter { it.message == "entity.updated" && it.hasKeyValue("bulkId", bulkId) }
                assertEquals(2, lines.size)
                lines.forEach {
                    assertTrue(it.hasKeyValue("bulk", true))
                    assertTrue(it.hasKeyValue("field", "properties.note"))
                    assertTrue(it.hasKeyValue("clientId", clientId.toLong()))
                    assertTrue(it.keyValuePairs.none { pair -> pair.value == "new" })
                }
                // the mcp_call line says which mode ran (a dry run and a real run look different to an operator)
                for (mode in listOf(true, false)) {
                    assertNotNull(capture.awaitEvent {
                        it.message == "integration.mcp_call" && it.hasKeyValue("tool", "bulk_change_entities") &&
                            it.hasKeyValue("dryRun", mode)
                    })
                }
            }

            // the entity's `updatedAt` is the staleness guard: an old stamp is STALE and nothing is stored for the row
            val stale = client.mcp(
                key, "tools/call",
                toolCallParams(
                    "bulk_change_entities",
                    bulkArguments(bpId, "properties.note", "SET", listOf(rows[0].id to rows[0].updatedAt), false, JsonPrimitive("newer")),
                ),
            ).rpc().toolContent()
            assertEquals("STALE", stale["results"]!!.jsonArray.single().jsonObject["status"]!!.jsonPrimitive.content)
            assertEquals(JsonPrimitive("new"), TestEntities.service.read(rows[0].id)!!.properties["note"])

            // request-level refusals are BAD_REQUEST tool errors, never a partial run
            val tooMany = client.mcp(
                key, "tools/call",
                toolCallParams(
                    "bulk_change_entities",
                    bulkArguments(bpId, "properties.note", "SET", List(201) { (it + 1).toUInt() to null }, true, JsonPrimitive("x")),
                ),
            ).rpc()
            assertEquals("BAD_REQUEST", tooMany.toolCode())
            val badOperation = client.mcp(
                key, "tools/call",
                toolCallParams("bulk_change_entities", bulkArguments(bpId, "properties.note", "WIPE", targets, true)),
            ).rpc()
            assertEquals("BAD_REQUEST", badOperation.toolCode())
            val undeclared = client.mcp(
                key, "tools/call",
                toolCallParams("bulk_change_entities", bulkArguments(bpId, "properties.ghost", "SET", targets, true, JsonPrimitive("x"))),
            ).rpc()
            assertEquals("BAD_REQUEST", undeclared.toolCode())
            // an ADD/REMOVE value over 1000 items, and a value nested deeper than the REST routes accept back: the shared 400
            val tooManyItems = client.mcp(
                key, "tools/call",
                toolCallParams(
                    "bulk_change_entities",
                    bulkArguments(bpId, "properties.note", "ADD", targets, true, JsonArray(List(1001) { JsonPrimitive("t$it") })),
                ),
            ).rpc()
            assertEquals("BAD_REQUEST", tooManyItems.toolCode())
            val deep = (1 until 200).fold<Int, JsonElement>(JsonArray(listOf(JsonPrimitive(1)))) { inner, _ -> JsonArray(listOf(inner)) }
            val tooDeep = client.mcp(
                key, "tools/call",
                toolCallParams("bulk_change_entities", bulkArguments(bpId, "properties.note", "SET", targets, true, deep)),
            ).rpc()
            assertEquals("BAD_REQUEST", tooDeep.toolCode())
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestEntities.remove(*idents.toTypedArray())
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `bulk_change_entities clears a key the blueprint no longer declares and keeps the entity's other findings`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-bulk-stale"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-bulk-stale-${UUID.randomUUID()}", owner, IntegrationScope.WRITE)
        val bpId = unique("bp-mcp-bulk-stale")
        val entId = unique("ent-mcp-bulk-stale")
        try {
            val blueprint = TestBlueprints.service.create(
                BlueprintRequest(
                    identifier = bpId, title = "T",
                    schema = BlueprintSchema(
                        properties = mapOf(
                            "note" to PropertyDefinition(type = "string", title = "Note", maxLength = 5),
                            "legacy" to PropertyDefinition(type = "string", title = "Legacy"),
                        ),
                    ),
                ),
                owner,
            )
            val stored = TestEntities.service.create(
                EntityRequest(
                    blueprint = bpId, identifier = entId, title = "T",
                    properties = buildJsonObject { put("note", "short"); put("legacy", "old-value") },
                ),
                owner,
            )
            // the blueprint stops declaring `legacy` AND tightens `note`: the entity is now stale twice over
            TestBlueprints.service.update(
                blueprint.id,
                BlueprintRequest(
                    identifier = bpId, title = "T",
                    schema = BlueprintSchema(
                        properties = mapOf("note" to PropertyDefinition(type = "string", title = "Note", maxLength = 3)),
                    ),
                ),
            )
            val client = jsonClient()
            val cleared = client.mcp(
                key, "tools/call",
                toolCallParams("bulk_change_entities", bulkArguments(bpId, "properties.legacy", "CLEAR", listOf(stored.id to null), false)),
            ).rpc().toolContent()
            assertEquals(listOf("UPDATED"), cleared.statuses(), cleared.toString())
            // the stored value of a key nothing validates any more is never echoed
            val clearedRow = cleared["results"]!!.jsonArray.single().jsonObject
            assertTrue("before" !in clearedRow && "after" !in clearedRow && "old-value" !in cleared.toString(), cleared.toString())
            assertEquals(true, clearedRow["valuesOmitted"]!!.jsonPrimitive.booleanOrNull)
            val after = TestEntities.service.read(stored.id)!!
            assertNull(after.properties["legacy"])
            assertEquals(JsonPrimitive("short"), after.properties["note"])
            assertEquals(listOf("LENGTH_OUT_OF_RANGE"), after.findings.map { it.code }, "the unrelated finding is left as it was")
            val event = TestEntityEvents.of(stored.id).last()
            assertEquals("properties.legacy", event.params["changed"])
            assertEquals("bulk", event.params["origin"])
            assertTrue(event.userServiceAccount)
            // an ordinary SET on the same stale entity is still refused for its pre-existing finding
            val strict = client.mcp(
                key, "tools/call",
                toolCallParams(
                    "bulk_change_entities",
                    bulkArguments(bpId, "properties.note", "SET", listOf(stored.id to null), false, JsonPrimitive("abcd")),
                ),
            ).rpc().toolContent()
            assertEquals("INVALID", strict["results"]!!.jsonArray.single().jsonObject["status"]!!.jsonPrimitive.content)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `bulk_change_entities never runs on a number that is not finite, in both modes`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-bulk-nf"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-bulk-nf-${UUID.randomUUID()}", owner, IntegrationScope.WRITE)
        val bpId = unique("bp-mcp-bulk-nf")
        val entId = unique("ent-mcp-bulk-nf")
        try {
            TestBlueprints.service.create(
                BlueprintRequest(
                    identifier = bpId, title = "T",
                    schema = BlueprintSchema(properties = mapOf("n" to PropertyDefinition(type = "number"))),
                ),
                owner,
            )
            val stored = TestEntities.service.create(
                EntityRequest(blueprint = bpId, identifier = entId, title = "T", properties = buildJsonObject { put("n", 1) }),
                owner,
            )
            for (dryRun in listOf(true, false)) {
                val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"bulk_change_entities","arguments":""" +
                    """{"blueprint":"$bpId","field":"properties.n","operation":"SET","value":1e999,""" +
                    """"entities":[{"id":${stored.id}}],"dryRun":$dryRun}}}"""
                val response = jsonClient().post("/integration/mcp") {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Accept, "application/json, text/event-stream")
                    header(HttpHeaders.Authorization, "Bearer $key")
                    setBody(body)
                }
                assertEquals(HttpStatusCode.OK, response.status, "dryRun=$dryRun: ${response.bodyAsText()}")
                val rpc = response.rpc()
                // The SDK's own params decoding may refuse the literal first (a JSON-RPC `Invalid params`); if it reaches the tool,
                // the service's request-level rule answers BAD_REQUEST. Either way nothing runs and nothing is stored.
                if (rpc["error"] == null) {
                    assertTrue(rpc.toolFailed(), "dryRun=$dryRun: $rpc")
                    assertEquals("BAD_REQUEST", rpc.toolCode())
                }
            }
            assertEquals("1", TestEntities.service.read(stored.id)!!.properties["n"].toString())
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    private suspend fun entityCreatedBy(id: UInt): UInt? = TestEntities.service.read(id)?.createdBy
}
