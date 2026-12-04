package ch.nokillswit

import ch.nokillswit.conformance.ConformanceEntityRef
import ch.nokillswit.conformance.ConformanceMode
import ch.nokillswit.conformance.ConformanceOverride
import ch.nokillswit.conformance.ManualEnforcement
import ch.nokillswit.conformance.ConformanceWaiverEntry
import ch.nokillswit.conformance.ConformanceWaiverSet
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The three ADR-conformance MCP read tools (2.42.0 and `list_rules` 2.43.0, `integration/McpConformanceTools.kt`): registered only while
 * `CONFORMANCE_ENABLED`
 * (the ten-tool case with the flag off is pinned by `IntegrationMcpTest`, untouched), answering the REST read paths' own rows with no
 * explicit `null` anywhere, for `read` and `write` keys, while `rules` and `report` keys keep their `403` on the whole route.
 */
class IntegrationMcpConformanceTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun HttpClient.mcp(key: String?, method: String, params: JsonObject? = null, id: Int = 1): HttpResponse =
        post("/integration/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            key?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("method", method)
                    params?.let { put("params", it) }
                }.toString(),
            )
        }

    private suspend fun HttpClient.call(key: String, tool: String, arguments: JsonObject = buildJsonObject {}): JsonObject {
        val response = mcp(key, "tools/call", buildJsonObject { put("name", tool); put("arguments", arguments) })
        assertEquals(HttpStatusCode.OK, response.status)
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("result").jsonObject
    }

    private fun JsonObject.structured() = getValue("structuredContent").jsonObject

    private fun JsonObject.errorCode(): String {
        assertEquals(JsonPrimitive(true), this["isError"])
        return structured().getValue("code").jsonPrimitive.content
    }

    /** The REST answer carries explicit `null`s; the MCP one omits them: the same facts. */
    private fun withoutNulls(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.filterValues { it !is JsonNull }.mapValues { withoutNulls(it.value) })
        is JsonArray -> JsonArray(element.map(::withoutNulls))
        else -> element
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

    private suspend fun HttpClient.toolNames(key: String): Set<String> =
        Json.parseToJsonElement(mcp(key, "tools/list").bodyAsText()).jsonObject.getValue("result").jsonObject
            .getValue("tools").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }.toSet()

    @Test
    fun `tools list is thirteen tools while conformance is on, for read and write keys, and rules and report keys stay forbidden`() =
        testApplication {
            runner.start(this)
            val (readId, readKey, _) = mintScopedKey(IntegrationScope.READ)
            val (writeId, writeKey, _) = mintScopedKey(IntegrationScope.WRITE)
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
            val client = jsonClient()
            try {
                val readTools = client.toolNames(readKey)
                assertEquals(13, readTools.size)
                assertTrue(setOf("list_rules", "rules_for_entity", "rule_summary").all { it in readTools })
                assertEquals(readTools, client.toolNames(writeKey))
                assertEquals(HttpStatusCode.Forbidden, client.mcp(rulesKey, "tools/list").status)
                assertEquals(HttpStatusCode.Forbidden, client.mcp(reportKey, "tools/list").status)
            } finally {
                listOf(readId, writeId, rulesId, reportId).forEach { TestIntegrationClients.service.revoke(it) }
            }
        }

    @Test
    fun `rules_for_entity and rule_summary answer the REST rows with the waiver, no null member, one audit event per call`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-mcp-admin", UserRole.ADMIN)
            val (readId, readKey, _) = mintScopedKey(IntegrationScope.READ)
            val (writeId, writeKey, _) = mintScopedKey(IntegrationScope.WRITE)
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val client = jsonClient()
            val bp = unique("bp-cf-mcp")
            val waived = unique("ent-waived")
            val plain = unique("ent-plain")
            val none = unique("ent-none")
            val key = uniqueRuleKey()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val waivedId = admin.postJson("/api/v1/entities", runnerEntity(bp, waived)).body<EntityResponse>().id
                admin.postJson("/api/v1/entities", runnerEntity(bp, plain))
                val owner = TestUsers.seed(uniqueEmail("cf-mcp-by"), "pw")
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", manualCadence = 30), owner)
                runner.cycle(key)
                val entry = ConformanceWaiverEntry(
                    7, ConformanceEntityRef(bp.uppercase(), waived.uppercase()), "2026-12-31", "Replaced in Q2", "Ada Lovelace",
                    "https://hammurabi.example.com/adrs/42/waivers/7",
                )
                val pushed = client.put("/integration/conformance/v1/rules/$key/waivers") {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Authorization, "Bearer $rulesKey")
                    setBody(Json.encodeToString(ConformanceWaiverSet.serializer(), ConformanceWaiverSet(1, listOf(entry))))
                }
                assertEquals(HttpStatusCode.OK, pushed.status)

                withAuditCapture { capture ->
                    val forEntity = client.call(
                        readKey, "rules_for_entity",
                        buildJsonObject { put("blueprint", bp.uppercase()); put("identifier", waived.uppercase()) },
                    )
                    assertNoNullMembers(forEntity, "$")
                    val rows = forEntity.structured()
                    assertEquals(
                        buildJsonObject { put("id", waivedId.toString()); put("blueprint", bp); put("identifier", waived) },
                        rows.getValue("entity"),
                        "the stored spelling, not the caller's",
                    )
                    assertEquals(1, rows.getValue("total").jsonPrimitive.content.toInt())
                    val row = rows.getValue("items").jsonArray.single().jsonObject
                    assertEquals(key, row.getValue("key").jsonPrimitive.content)
                    assertEquals("EXEMPT", row.getValue("status").jsonPrimitive.content)
                    assertEquals("MANUAL", row.getValue("mode").jsonPrimitive.content)
                    assertEquals(JsonPrimitive(false), row["overridden"])
                    assertNull(row["dueOn"], "an EXEMPT row has no review date, and the member is omitted rather than null")
                    assertNull(row["freshUntil"])
                    assertEquals(
                        buildJsonObject {
                            put("waiverId", 7)
                            put("until", "2026-12-31")
                            put("reason", "Replaced in Q2")
                            put("approvedBy", "Ada Lovelace")
                            put("url", "https://hammurabi.example.com/adrs/42/waivers/7")
                        },
                        row["waiver"],
                    )
                    // The write scope reads the same row, and the MCP row is the REST row.
                    val sameEntity = buildJsonObject { put("blueprint", bp); put("identifier", waived) }
                    val byWriteKey = client.call(writeKey, "rules_for_entity", sameEntity)
                    assertEquals(forEntity, byWriteKey)
                    val rest = admin.get("/api/v1/entities/$waivedId/conformance").bodyAsText()
                    assertEquals(withoutNulls(Json.parseToJsonElement(rest).jsonObject.getValue("items")), rows.getValue("items"))

                    val summary = client.call(readKey, "rule_summary", buildJsonObject { put("key", key) })
                    assertNoNullMembers(summary, "$")
                    val counts = summary.structured()
                    assertEquals(key, counts.getValue("key").jsonPrimitive.content)
                    assertEquals(2, counts.getValue("total").jsonPrimitive.content.toInt())
                    assertEquals(JsonPrimitive(1), counts.getValue("byStatus").jsonObject["EXEMPT"])
                    assertEquals(JsonPrimitive(1), counts.getValue("byStatus").jsonObject["UNKNOWN"])
                    val rule = counts.getValue("rule").jsonObject
                    assertEquals("MANUAL", rule.getValue("mode").jsonPrimitive.content)
                    assertEquals("ACTIVE", rule.getValue("status").jsonPrimitive.content)
                    assertEquals("Rule $key", rule.getValue("name").jsonPrimitive.content)
                    assertNull(rule["deleted"], "present only when true")
                    assertNull(rule["complyBy"])
                    val summaryRest = client.get("/integration/conformance/v1/rules/$key/summary") {
                        header(HttpHeaders.Authorization, "Bearer $rulesKey")
                    }.bodyAsText()
                    assertEquals(
                        withoutNulls(Json.parseToJsonElement(summaryRest)),
                        JsonObject(counts - "rule"),
                        "the MCP summary is 6.6's, plus the rule head",
                    )
                    assertEquals(3, capture.events.count { it.message == "integration.mcp_call" && it.hasKeyValue("ok", true) })
                    assertNotNull(capture.awaitEvent { it.message == "integration.mcp_call" && it.hasKeyValue("tool", "rule_summary") })
                    assertNotNull(capture.awaitEvent { it.message == "integration.mcp_call" && it.hasKeyValue("tool", "rules_for_entity") })
                }

                // An entity in no rule's scope is an empty page, not an error.
                admin.postJson("/api/v1/entities", runnerEntity(bp, none))
                val empty = client.call(readKey, "rules_for_entity", buildJsonObject { put("blueprint", bp); put("identifier", none) })
                assertEquals(JsonArray(emptyList()), empty.structured()["items"])
                assertEquals(JsonPrimitive(0), empty.structured()["total"])
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(waived, plain, none)
                TestBlueprints.remove(bp)
                listOf(readId, writeId, rulesId).forEach { TestIntegrationClients.service.revoke(it) }
            }
        }

    @Test
    fun `rules_for_entity resolves an identity with a capital final sigma, and a sibling that folds apart is another entity`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-mcp-sigma", UserRole.ADMIN)
            val (readId, readKey, _) = mintScopedKey(IntegrationScope.READ)
            val client = jsonClient()
            val bp = unique("bp-cf-mcp-sigma")
            // PostgreSQL's lower() writes an ordinary sigma for a capital one; Kotlin's lowercase() a FINAL one at the end of a word.
            val stem = unique("ent")
            val capital = "$stem-ΟΣ"
            val final = "$stem-ος"
            val key = uniqueRuleKey()
            try {
                assertTrue(TestConformance.dbLower(capital) != TestConformance.dbLower(final), "the database folds the two apart")
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val capitalId = admin.postJson("/api/v1/entities", runnerEntity(bp, capital)).body<EntityResponse>().id
                // Only the capital one holds a record of the rule (opened by hand), so the sibling answers an empty page, not its row.
                val owner = TestUsers.seed(uniqueEmail("cf-mcp-sigma-by"), "pw")
                admin.postJson("/api/v1/entities", runnerEntity(bp, final))
                TestConformance.service()
                    .pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", manualCadence = 30), owner)
                TestConformance.openRecord(key, capitalId)

                val found = client.call(readKey, "rules_for_entity", buildJsonObject { put("blueprint", bp); put("identifier", capital) })
                assertEquals(
                    buildJsonObject { put("id", capitalId.toString()); put("blueprint", bp); put("identifier", capital) },
                    found.structured().getValue("entity"),
                )
                assertEquals(key, found.structured().getValue("items").jsonArray.single().jsonObject.getValue("key").jsonPrimitive.content)
                val sibling = client.call(readKey, "rules_for_entity", buildJsonObject { put("blueprint", bp); put("identifier", final) })
                assertEquals(final, sibling.structured().getValue("entity").jsonObject.getValue("identifier").jsonPrimitive.content)
                assertEquals(JsonArray(emptyList()), sibling.structured()["items"])
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(capital, final)
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(readId)
            }
        }

    @Test
    fun `not found, bad request and bounds are tool errors, and both tools work inside one batch`() = testApplication {
        runner.start(this)
        val (readId, readKey, _) = mintScopedKey(IntegrationScope.READ)
        val client = jsonClient()
        try {
            val args = { blueprint: String, identifier: String ->
                buildJsonObject { put("blueprint", blueprint); put("identifier", identifier) }
            }
            assertEquals("NOT_FOUND", client.call(readKey, "rules_for_entity", args("no-such-bp", "no-such")).errorCode())
            assertEquals("NOT_FOUND", client.call(readKey, "rule_summary", buildJsonObject { put("key", "ADR-999999999999") }).errorCode())
            assertEquals("BAD_REQUEST", client.call(readKey, "rule_summary", buildJsonObject { put("key", "adr-42") }).errorCode())
            assertEquals("BAD_REQUEST", client.call(readKey, "rule_summary").errorCode())
            assertEquals("BAD_REQUEST", client.call(readKey, "rules_for_entity", buildJsonObject { put("blueprint", "x") }).errorCode())
            assertEquals(
                "BAD_REQUEST",
                client.call(
                    readKey, "rules_for_entity",
                    buildJsonObject { put("blueprint", "x"); put("identifier", "y"); put("pageSize", 101) },
                ).errorCode(),
            )

            // Only that both tools answer inside a batch: the serialization and the per-call rate charge live in `guarded` and are
            // pinned by `IntegrationMcpTest`'s "a batch call beyond the exhausted per-client bucket answers RATE_LIMITED".
            val batch = JsonArray(
                listOf("rule_summary" to buildJsonObject { put("key", "ADR-999999999998") }, "rules_for_entity" to args("none", "none"))
                    .mapIndexed { index, (name, arguments) ->
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", index + 1)
                            put("method", "tools/call")
                            put("params", buildJsonObject { put("name", name); put("arguments", arguments) })
                        }
                    },
            )
            val response = client.post("/integration/mcp") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(HttpHeaders.Authorization, "Bearer $readKey")
                setBody(batch.toString())
            }
            assertEquals(HttpStatusCode.OK, response.status)
            val results = Json.parseToJsonElement(response.bodyAsText()).jsonArray
            assertEquals(2, results.size)
            results.forEach { assertEquals("NOT_FOUND", it.jsonObject.getValue("result").jsonObject.errorCode()) }
        } finally {
            TestIntegrationClients.service.revoke(readId)
        }
    }

    @Test
    fun `a soft-deleted entity is NOT_FOUND`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-mcp-del", UserRole.ADMIN)
        val (readId, readKey, _) = mintScopedKey(IntegrationScope.READ)
        val client = jsonClient()
        val bp = unique("bp-cf-mcp-del")
        val gone = unique("ent-gone")
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.postJson("/api/v1/entities", runnerEntity(bp, gone))
            val args = buildJsonObject { put("blueprint", bp); put("identifier", gone) }
            assertEquals(JsonArray(emptyList()), client.call(readKey, "rules_for_entity", args).structured()["items"])
            TestEntities.remove(gone)
            assertEquals("NOT_FOUND", client.call(readKey, "rules_for_entity", args).errorCode())
        } finally {
            TestEntities.remove(gone)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(readId)
        }
    }

    @Test
    fun `a deleted rule summarises as deleted with empty counts, from one snapshot`() = testApplication {
        runner.start(this)
        val (readId, readKey, _) = mintScopedKey(IntegrationScope.READ)
        val client = jsonClient()
        val key = uniqueRuleKey()
        val service = TestConformance.service()
        try {
            val owner = TestUsers.seed(uniqueEmail("cf-mcp-del-by"), "pw")
            service.pushRule(key, conformanceRule(key), owner)
            service.pushRule(key, conformanceRule(key, revision = 2, status = "WITHDRAWN", deleted = true), owner)
            val summary = client.call(readKey, "rule_summary", buildJsonObject { put("key", key) })
            assertNoNullMembers(summary, "$")
            val counts = summary.structured()
            assertEquals(JsonPrimitive(2), counts["revision"])
            assertEquals(JsonPrimitive(0), counts["total"])
            assertEquals(JsonArray(emptyList()), counts["byTeam"])
            val rule = counts.getValue("rule").jsonObject
            assertEquals(JsonPrimitive(true), rule["deleted"])
            assertEquals("WITHDRAWN", rule.getValue("status").jsonPrimitive.content)
        } finally {
            TestConformance.purge(key)
            TestIntegrationClients.service.revoke(readId)
        }
    }

    @Test
    fun `rules_for_entity never learns of a discount, its row reads the status the plain head gives`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-mcp-disc", UserRole.ADMIN)
        val (readId, readKey, _) = mintScopedKey(IntegrationScope.READ)
        val (discountedId, _, discountedUser) = mintDiscountedKey()
        val client = jsonClient()
        val bp = unique("bp-cf-mcp-disc")
        val name = unique("ent-disc")
        val check = unique("check")
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val id = admin.postJson("/api/v1/entities", runnerEntity(bp, name)).body<EntityResponse>().id
            val owner = TestUsers.seed(uniqueEmail("cf-mcp-disc-by"), "pw")
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), owner)
            runner.cycle(key)
            // The record's only PASS comes from a discounted key: the people's row says so, no head counts it.
            TestConformance.runnerResult(TestConformance.openRecordId(key, id), discountedUser, "PASS", runner.now.get() - 1_000, check)
            val rest = Json.parseToJsonElement(admin.get("/api/v1/entities/$id/conformance").bodyAsText())
                .jsonObject.getValue("items").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(true), rest["discounted"], "the people's view flags it")

            val row = client.call(readKey, "rules_for_entity", buildJsonObject { put("blueprint", bp); put("identifier", name) })
                .structured().getValue("items").jsonArray.single().jsonObject
            assertNull(row["discounted"], "no MCP tool learns of a discount")
            assertEquals(rest.getValue("status"), row["status"], "the status the plain head gives")
            assertTrue(row.getValue("status").jsonPrimitive.content != "COMPLIANT")
            assertNull(row["latest"], "the discounted PASS is no head")
            assertEquals(withoutNulls(JsonObject(rest - "discounted")), row)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            listOf(readId, discountedId).forEach { TestIntegrationClients.service.revoke(it) }
        }
    }

    @Test
    fun `an overridden row is the REST row, and paging walks past page one`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-mcp-over", UserRole.ADMIN)
        val (readId, readKey, _) = mintScopedKey(IntegrationScope.READ)
        val client = jsonClient()
        val bp = unique("bp-cf-mcp-over")
        val name = unique("ent-over")
        val first = uniqueRuleKey()
        val second = uniqueRuleKey()
        val service = TestConformance.service()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val id = admin.postJson("/api/v1/entities", runnerEntity(bp, name)).body<EntityResponse>().id
            val owner = TestUsers.seed(uniqueEmail("cf-mcp-over-by"), "pw")
            val query = "MATCH (s:`$bp`) RETURN s"
            val override = ConformanceOverride(
                ConformanceEntityRef(bp, name),
                ConformanceMode.MANUAL,
                manual = ManualEnforcement(cadenceDays = 30, instructions = "By hand"),
            )
            service.pushRule(first, conformanceRule(first, query = query).copy(overrides = listOf(override)), owner)
            service.pushRule(second, conformanceRule(second, query = query), owner)
            runner.cycle(first)
            runner.cycle(second)
            val args = { page: Int ->
                buildJsonObject { put("blueprint", bp); put("identifier", name); put("page", page); put("pageSize", 1) }
            }

            val pageOne = client.call(readKey, "rules_for_entity", args(1)).structured()
            val pageTwo = client.call(readKey, "rules_for_entity", args(2)).structured()
            assertEquals(listOf(JsonPrimitive(2), JsonPrimitive(2)), listOf(pageOne["total"], pageTwo["total"]))
            assertEquals(JsonPrimitive(2), pageTwo["page"])
            assertEquals(JsonPrimitive(1), pageTwo["pageSize"])
            val rows = (pageOne.getValue("items").jsonArray + pageTwo.getValue("items").jsonArray).map { it.jsonObject }
            val keys = rows.map { it.getValue("key").jsonPrimitive.content }
            assertEquals(listOf(first, second).sorted(), keys, "worst status first, then key")
            val overridden = rows.single { it.getValue("key").jsonPrimitive.content == first }
            assertEquals(JsonPrimitive(true), overridden["overridden"])
            assertEquals("MANUAL", overridden.getValue("mode").jsonPrimitive.content)
            assertEquals(JsonPrimitive(false), rows.single { it.getValue("key").jsonPrimitive.content == second }["overridden"])
            val rest = Json.parseToJsonElement(admin.get("/api/v1/entities/$id/conformance?pageSize=100").bodyAsText())
                .jsonObject.getValue("items").jsonArray.map { it.jsonObject }
            fun List<JsonElement>.byKey() = sortedBy { it.jsonObject.getValue("key").jsonPrimitive.content }
            assertEquals(rest.map(::withoutNulls).byKey(), rows.byKey())

            val beyond = client.call(readKey, "rules_for_entity", args(3)).structured()
            assertEquals(JsonArray(emptyList()), beyond["items"])
            assertEquals(JsonPrimitive(2), beyond["total"])
        } finally {
            TestConformance.purge(first, second)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(readId)
        }
    }

    @Test
    fun `list_rules pages the REST rule rows by key without the document, and only read and write keys may call it`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-mcp-list", UserRole.ADMIN)
        val (readId, readKey, _) = mintScopedKey(IntegrationScope.READ)
        val (writeId, writeKey, _) = mintScopedKey(IntegrationScope.WRITE)
        val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
        val client = jsonClient()
        val bp = unique("bp-cf-mcp-list")
        val name = unique("ent-cf-mcp-list")
        val keys = List(3) { uniqueRuleKey() }.sorted()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.postJson("/api/v1/entities", runnerEntity(bp, name))
            val owner = TestUsers.seed(uniqueEmail("cf-mcp-list-by"), "pw")
            keys.forEach { TestConformance.service().pushRule(it, conformanceRule(it, query = "MATCH (s:`$bp`) RETURN s"), owner) }
            runner.cycle(keys[0])

            // The REST list is the oracle: every row of the first page, with the same members (null members omitted).
            val rest = Json.parseToJsonElement(admin.get("/api/v1/conformance/rules?pageSize=100").bodyAsText()).jsonObject
            val restRows = rest.getValue("items").jsonArray.map { it.jsonObject }.associateBy { it.getValue("key").jsonPrimitive.content }
            val total = rest.getValue("total").jsonPrimitive.content.toInt()

            val everything = client.call(readKey, "list_rules", buildJsonObject { put("pageSize", 100) }).structured()
            assertEquals(JsonPrimitive(total), everything["total"])
            assertEquals(JsonPrimitive(1), everything["page"])
            val rows = everything.getValue("items").jsonArray.map { it.jsonObject }
            val rowKeys = rows.map { it.getValue("key").jsonPrimitive.content }
            assertEquals(rowKeys.sorted(), rowKeys)
            keys.forEach { key ->
                val row = rows.single { it.getValue("key").jsonPrimitive.content == key }
                assertEquals(withoutNulls(restRows.getValue(key)), row)
                assertTrue("document" !in row, "a list row never carries the rule document")
                assertNoNullMembers(row, "$.items[$key]")
            }
            assertEquals(JsonPrimitive(1), rows.single { it.getValue("key").jsonPrimitive.content == keys[0] }["recordCount"])
            assertEquals(JsonPrimitive(0), rows.single { it.getValue("key").jsonPrimitive.content == keys[1] }["recordCount"])

            // Paging: pageSize 1 walks the same keys in order, a page beyond the end is empty and keeps the total.
            val walked = (1..total).map { page ->
                client.call(readKey, "list_rules", buildJsonObject { put("page", page); put("pageSize", 1) }).structured()
                    .getValue("items").jsonArray.single().jsonObject.getValue("key").jsonPrimitive.content
            }
            assertEquals(rowKeys, walked)
            val beyond = client.call(readKey, "list_rules", buildJsonObject { put("page", total + 1); put("pageSize", 1) }).structured()
            assertEquals(JsonArray(emptyList()), beyond["items"])
            assertEquals(JsonPrimitive(total), beyond["total"])
            assertEquals(
                "BAD_REQUEST",
                client.call(readKey, "list_rules", buildJsonObject { put("pageSize", 101) }).errorCode(),
            )

            // A write key reads the same list; a rules or report key has no MCP access at all.
            assertEquals(everything, client.call(writeKey, "list_rules", buildJsonObject { put("pageSize", 100) }).structured())
            listOf(rulesKey, reportKey).forEach { forbidden ->
                val response = client.mcp(
                    forbidden, "tools/call", buildJsonObject { put("name", "list_rules"); put("arguments", buildJsonObject {}) },
                )
                assertEquals(HttpStatusCode.Forbidden, response.status)
            }
        } finally {
            TestConformance.purge(*keys.toTypedArray())
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            listOf(readId, writeId, rulesId, reportId).forEach { TestIntegrationClients.service.revoke(it) }
        }
    }
}
