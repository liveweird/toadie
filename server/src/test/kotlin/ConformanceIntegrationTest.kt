package ch.nokillswit

import ch.nokillswit.blueprints.ArrayItems
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.request.put
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The machine conformance surface (`/integration/conformance/v1`, 2.39.0) over HTTP with a bearer key of scope
 * `rules`: the contract fixtures sent verbatim and answered in the fixture's shape (the widened OpenAPI validator
 * checks every response too), the H-CR-1 rules, the scope gate on every integration surface, and the flags. Only
 * the fixture test uses the literal `ADR-0042`; every other test mints its keys and purges them in `finally`.
 */
class ConformanceIntegrationTest {
    private suspend fun ApplicationTestBuilder.enabledApp() {
        configureApp("integration.enabled" to "true", "conformance.enabled" to "true")
        startApplication()
        TestRefTargets.ensure()
    }

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun mintKey(scope: IntegrationScope): Pair<UInt, String> {
        val owner = TestUsers.seed(uniqueEmail("cf-http"), "pw")
        val created = TestIntegrationClients.service.create("cf-${scope.name.lowercase()}-${UUID.randomUUID()}", owner, scope)
        return created.id to created.apiKey
    }

    private suspend fun HttpClient.putRule(key: String, apiKey: String?, body: String): HttpResponse =
        put("/integration/conformance/v1/rules/$key") {
            contentType(ContentType.Application.Json)
            apiKey?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(body)
        }

    private suspend fun HttpClient.getRule(key: String, apiKey: String?): HttpResponse = get("/integration/conformance/v1/rules/$key") {
        apiKey?.let { header(HttpHeaders.Authorization, "Bearer $it") }
    }

    private suspend fun HttpClient.preview(apiKey: String?, body: String): HttpResponse =
        post("/integration/conformance/v1/scope/preview") {
            contentType(ContentType.Application.Json)
            apiKey?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(body)
        }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun ruleBody(key: String, revision: Long, query: String = "MATCH (s:service) RETURN s") =
        Json.encodeToString(ch.nokillswit.conformance.ConformanceRulePush.serializer(), conformanceRule(key, revision, query))

    private fun JsonObject.strictKeys(name: String) = assertEquals(conformanceFixture(name).keys, keys)

    // -- The contract fixtures ---------------------------------------------------------------------

    @Test
    fun `the rule fixtures are accepted verbatim and answered in the fixture's shape`() = testApplication {
        enabledApp()
        TestConformance.purge("ADR-0042")
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val client = jsonClient()
        try {
            val rule = conformanceFixture("rule").toString()
            val pushed = client.putRule("ADR-0042", apiKey, rule)
            assertEquals(HttpStatusCode.OK, pushed.status)
            val answer = pushed.json()
            answer.strictKeys("rule-response")
            assertEquals(JsonPrimitive("ADR-0042"), answer["key"])
            assertEquals(7, answer.getValue("revision").jsonPrimitive.long)
            assertEquals(true, answer.getValue("applied").jsonPrimitive.boolean)
            // The fixture rule names a `service` blueprint the shared container may or may not hold.
            assertTrue(answer["scopeHealth"] == JsonNull || answer["scopeHealth"]?.jsonPrimitive?.content == "SCOPE_INVALID")

            val resent = client.putRule("ADR-0042", apiKey, rule).json()
            assertEquals(false, resent.getValue("applied").jsonPrimitive.boolean)
            assertEquals(7, resent.getValue("revision").jsonPrimitive.long)

            val stored = client.getRule("ADR-0042", apiKey)
            assertEquals(HttpStatusCode.OK, stored.status)
            val document = stored.json()
            val sent = conformanceFixture("rule")
            assertEquals(sent.keys + setOf("deleted", "scopeHealth", "lastReconciledAt"), document.keys)
            assertEquals(JsonPrimitive(false), document["deleted"], "GET always carries deleted, false included")
            assertEquals(JsonNull, document["lastReconciledAt"])
            assertEquals(sent["scope"], document["scope"])
            assertEquals(sent["enforcement"], document["enforcement"])
            assertEquals(sent["overrides"], document["overrides"])
            assertEquals(JsonNull, document["supersededBy"])

            // H-CR-1: the soft delete is one revision later, WITHDRAWN and deleted:true.
            val deleted = conformanceFixture("rule-deleted").toString()
            val withdrawn = client.putRule("ADR-0042", apiKey, deleted).json()
            assertEquals(true, withdrawn.getValue("applied").jsonPrimitive.boolean)
            assertEquals(8, withdrawn.getValue("revision").jsonPrimitive.long)
            val afterDelete = client.getRule("ADR-0042", apiKey).json()
            assertEquals(JsonPrimitive(true), afterDelete["deleted"])
            assertEquals(JsonPrimitive("WITHDRAWN"), afterDelete["status"])

            // The same revision again, and an older document, change nothing and answer the STORED revision.
            val sameAgain = client.putRule("ADR-0042", apiKey, deleted).json()
            assertEquals(false, sameAgain.getValue("applied").jsonPrimitive.boolean)
            assertEquals(8, sameAgain.getValue("revision").jsonPrimitive.long)
            val older = client.putRule("ADR-0042", apiKey, rule).json()
            assertEquals(false, older.getValue("applied").jsonPrimitive.boolean)
            assertEquals(8, older.getValue("revision").jsonPrimitive.long)
            assertEquals(JsonPrimitive(true), client.getRule("ADR-0042", apiKey).json()["deleted"])
        } finally {
            TestConformance.purge("ADR-0042")
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `the preview fixture is accepted verbatim and answered in the fixture's shape`() = testApplication {
        enabledApp()
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        try {
            val response = jsonClient().preview(apiKey, conformanceFixture("preview-request").toString())
            assertEquals(HttpStatusCode.OK, response.status)
            val answer = response.json()
            answer.strictKeys("preview-response")
            val expected = conformanceFixture("preview-response")
            answer.getValue("byBlueprint").jsonArray.forEach {
                assertEquals(expected.getValue("byBlueprint").jsonArray.first().jsonObject.keys, it.jsonObject.keys)
            }
            answer.getValue("sample").jsonArray.forEach {
                assertEquals(expected.getValue("sample").jsonArray.first().jsonObject.keys, it.jsonObject.keys)
            }
            answer.getValue("byTeam").jsonArray.forEach {
                assertEquals(expected.getValue("byTeam").jsonArray.first().jsonObject.keys, it.jsonObject.keys)
            }
            assertTrue(answer.getValue("evaluatedAt").jsonPrimitive.long > 0)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    /**
     * The results and due fixtures against the REAL server with the feature clock pinned an hour after the fixture's `checkedAt` (it is
     * only accepted within 30 days of "now", so the wall clock would age it out): the request verbatim answers `ACCEPTED` in the
     * response fixture's key set, the rule's records row then equals the records fixture's `latest` and `freshUntil`, and eight days later
     * `/due` answers the due fixture's key set with the reason `STALE` and the fixture's repository. The rule is `rule.json` with two
     * substitutions: the scope query (over a unique blueprint) and `complyBy` (null: inside the grace period a fresh FAIL is ADOPTING).
     */
    @Test
    fun `the results and due fixtures are accepted verbatim with a pinned clock and answered in the fixtures' shape`() = testApplication {
        val runner = RunnerApp()
        runner.start(this)
        val request = conformanceFixture("results-request")
        val checkedAt = request.getValue("results").jsonArray.single().jsonObject.getValue("checkedAt").jsonPrimitive.long
        runner.now.set(checkedAt + 3_600_000L)
        TestConformance.purge("ADR-0042")
        val admin = seededClient("cf-http-fixture", UserRole.ADMIN)
        val (rulesId, rulesKey) = mintKey(IntegrationScope.RULES)
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT, name = "ci-archunit")
        val client = jsonClient()
        val bp = unique("bp-cf-fixture")
        val name = unique("ent-cf-fixture")
        val fixtureRow = request.getValue("results").jsonArray.single().jsonObject
        val repository = fixtureRow.getValue("entity").jsonObject.getValue("repository").jsonPrimitive.content
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val entityId = admin.postJson("/api/v1/entities", runnerEntity(bp, name, repository))
                .body<ch.nokillswit.entities.EntityResponse>().id
            val rule = conformanceFixture("rule")
            val substituted = JsonObject(
                rule + mapOf(
                    "scope" to buildJsonObject { put("query", "MATCH (s:`$bp`) RETURN s") },
                    "enforcement" to JsonObject(rule.getValue("enforcement").jsonObject + ("complyBy" to JsonNull)),
                ),
            )
            assertEquals(HttpStatusCode.OK, client.putRule("ADR-0042", rulesKey, substituted.toString()).status)
            runner.cycle("ADR-0042")

            // results-request.json, verbatim.
            val response = client.postResults(reportKey, request.toString())
            assertEquals(HttpStatusCode.OK, response.status)
            val answer = response.json()
            answer.strictKeys("results-response")
            val expectedAnswer = conformanceFixture("results-response").getValue("results").jsonArray.single().jsonObject
            val actualAnswer = answer.getValue("results").jsonArray.single().jsonObject
            assertEquals(expectedAnswer.keys, actualAnswer.keys, "an ACCEPTED row carries no `detail`")
            assertEquals(expectedAnswer.getValue("entity").jsonObject.keys, actualAnswer.getValue("entity").jsonObject.keys)
            assertEquals(expectedAnswer["index"], actualAnswer["index"])
            assertEquals(expectedAnswer["status"], actualAnswer["status"])
            assertEquals(JsonPrimitive(entityId.toLong()), actualAnswer.getValue("entity").jsonObject["id"])
            assertEquals(JsonPrimitive(bp), actualAnswer.getValue("entity").jsonObject["blueprint"])
            assertEquals(JsonPrimitive(name), actualAnswer.getValue("entity").jsonObject["identifier"])

            // The records row's `latest` and `freshUntil` EQUAL records-page.json's, and so does the status (a fresh FAIL outside grace).
            val page = client.get("/integration/conformance/v1/rules/ADR-0042/records") {
                header(HttpHeaders.Authorization, "Bearer $rulesKey")
            }.json()
            val expected = conformanceFixture("records-page").getValue("items").jsonArray.single().jsonObject
            val row = page.getValue("items").jsonArray.single().jsonObject
            assertEquals(expected.keys, row.keys)
            assertEquals(expected["latest"], row["latest"])
            assertEquals(expected["freshUntil"], row["freshUntil"])
            assertEquals(expected["status"], row["status"])
            assertEquals(expected["mode"], row["mode"])
            assertEquals(JsonNull, row["dueOn"])
            assertEquals(JsonNull, row["waiver"])

            // Eight days later the record is stale and due: due.json's key set, STALE, and the fixture's repository.
            runner.now.addAndGet(8 * 86_400_000L)
            val due = client.getDue(reportKey, "?checkId=archunit-constructor-injection&limit=100")
            assertEquals(HttpStatusCode.OK, due.status)
            val dueBody = due.json()
            dueBody.strictKeys("due")
            val expectedItem = conformanceFixture("due").getValue("items").jsonArray.single().jsonObject
            val item = dueBody.getValue("items").jsonArray.single().jsonObject
            assertEquals(expectedItem.keys, item.keys)
            assertEquals(expectedItem.getValue("entity").jsonObject.keys, item.getValue("entity").jsonObject.keys)
            assertEquals(expectedItem["rule"], item["rule"])
            assertEquals(expectedItem["reason"], item["reason"])
            assertEquals(expectedItem.getValue("entity").jsonObject["repository"], item.getValue("entity").jsonObject["repository"])
            assertEquals(JsonPrimitive(name), item.getValue("entity").jsonObject["identifier"])
        } finally {
            TestConformance.purge("ADR-0042")
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(rulesId)
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    /**
     * The waiver fixtures against the REAL server with the feature clock pinned before the fixture's `until` (2027-06-30): `waivers.json`
     * verbatim answers exactly `waivers-response.json`, and — with the blueprint substituted in `rule.json` and `waivers.json` and an
     * in-scope `legacy-billing` — the records row EQUALS `records-page-exempt.json` in every member the fixture pins (the override's
     * mode MANUAL, the status EXEMPT, null `latest`/`freshUntil`/`dueOn` and the waiver without its `entity`).
     */
    @Test
    fun `the waivers fixture is accepted verbatim and the exempt records row equals the exempt fixture`() = testApplication {
        val runner = RunnerApp()
        runner.start(this)
        TestConformance.purge("ADR-0042")
        val admin = seededClient("cf-http-waivers", UserRole.ADMIN)
        val (rulesId, rulesKey) = mintKey(IntegrationScope.RULES)
        val client = jsonClient()
        val bp = unique("bp-cf-wfix")
        val expectedRow = conformanceFixture("records-page-exempt").getValue("items").jsonArray.single().jsonObject
        val identifier = expectedRow.getValue("entity").jsonObject.getValue("identifier").jsonPrimitive.content
        val title = expectedRow.getValue("entity").jsonObject.getValue("title").jsonPrimitive.content
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.postJson("/api/v1/entities", EntityRequest(bp, identifier, title))
            val rule = conformanceFixture("rule")
            val substitutedRule = JsonObject(rule + ("scope" to buildJsonObject { put("query", "MATCH (s:`$bp`) RETURN s") }))
            val withBlueprint = { fixture: JsonObject ->
                fun JsonObject.entityIn(blueprint: String) = JsonObject(this + ("entity" to buildJsonObject {
                    put("blueprint", blueprint)
                    put("identifier", identifier)
                }))
                JsonObject(fixture + ("waivers" to JsonArray(fixture.getValue("waivers").jsonArray.map { it.jsonObject.entityIn(bp) })))
            }
            val overrideBlueprint = JsonObject(
                substitutedRule + ("overrides" to JsonArray(
                    rule.getValue("overrides").jsonArray.map {
                        JsonObject(it.jsonObject + ("entity" to buildJsonObject { put("blueprint", bp); put("identifier", identifier) }))
                    },
                )),
            )
            assertEquals(HttpStatusCode.OK, client.putRule("ADR-0042", rulesKey, overrideBlueprint.toString()).status)
            runner.cycle("ADR-0042")

            // waivers.json, VERBATIM (its entity is a `service` that need not exist): answered exactly as waivers-response.json.
            val verbatim = client.putWaiversRaw("ADR-0042", rulesKey, conformanceFixture("waivers").toString())
            assertEquals(HttpStatusCode.OK, verbatim.status)
            assertEquals(conformanceFixture("waivers-response"), verbatim.json())

            // The fixture's waiver on the real entity: the row of the exempt fixture.
            val pushed = withBlueprint(conformanceFixture("waivers"))
            val applied = client.putWaiversRaw("ADR-0042", rulesKey, JsonObject(pushed + ("revision" to JsonPrimitive(13))).toString())
            assertEquals(JsonPrimitive(true), applied.json()["applied"])
            val page = client.get("/integration/conformance/v1/rules/ADR-0042/records") {
                header(HttpHeaders.Authorization, "Bearer $rulesKey")
            }.json()
            assertEquals(setOf("items", "page", "pageSize", "total"), page.keys)
            val row = page.getValue("items").jsonArray.single().jsonObject
            assertEquals(expectedRow.keys, row.keys)
            listOf("status", "mode", "latest", "freshUntil", "dueOn", "waiver").forEach { assertEquals(expectedRow[it], row[it], it) }
            val entity = row.getValue("entity").jsonObject
            assertEquals(expectedRow.getValue("entity").jsonObject.keys, entity.keys)
            listOf("identifier", "title").forEach { assertEquals(expectedRow.getValue("entity").jsonObject[it], entity[it], it) }
            assertEquals(JsonPrimitive(bp), entity["blueprint"])
        } finally {
            TestConformance.purge("ADR-0042")
            TestEntities.remove(identifier)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(rulesId)
        }
    }

    private suspend fun HttpClient.putWaiversRaw(key: String, apiKey: String?, body: String): HttpResponse =
        put("/integration/conformance/v1/rules/$key/waivers") {
            contentType(ContentType.Application.Json)
            apiKey?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(body)
        }

    @Test
    fun `a preview over real data answers counts with null team buckets and the diagnostics of a refused query`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-http-data", UserRole.ADMIN)
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val bp = unique("bp-cf-http")
        val id = unique("ent-cf-http")
        try {
            admin.postJson(
                "/api/v1/blueprints",
                BlueprintRequest(
                    identifier = bp, title = "T",
                    schema = BlueprintSchema(
                        properties = mapOf("tags" to PropertyDefinition(type = "array", items = ArrayItems(type = "string"))),
                    ),
                ),
            )
            val properties = buildJsonObject { put("tags", JsonArray(listOf(JsonPrimitive("a")))) }
            admin.postJson("/api/v1/entities", EntityRequest(bp, id, "T", properties = properties))
            val client = jsonClient()
            val answer = client.preview(apiKey, """{"query":"MATCH (s:`$bp`) RETURN s","sampleSize":5}""").json()
            assertEquals(1, answer.getValue("total").jsonPrimitive.long)
            assertEquals(JsonNull, answer.getValue("byTeam").jsonArray.single().jsonObject["team"])
            assertEquals(id, answer.getValue("sample").jsonArray.single().jsonObject["identifier"]?.jsonPrimitive?.content)

            val refused = client.preview(apiKey, """{"query":"MATCH (s:`$bp-gone`) RETURN s"}""")
            assertEquals(HttpStatusCode.OK, refused.status)
            val diagnostics = refused.json().getValue("diagnostics").jsonArray
            assertEquals("UNKNOWN_LABEL", diagnostics.single().jsonObject["code"]?.jsonPrimitive?.content)
            assertEquals(0, refused.json().getValue("total").jsonPrimitive.long)
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    // -- The bounds, over HTTP ---------------------------------------------------------------------

    @Test
    fun `malformed pushes are 400 with the problem shape`() = testApplication {
        enabledApp()
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val client = jsonClient()
        val key = uniqueRuleKey()
        try {
            val good = ruleBody(key, 1)
            val cases = mapOf(
                "key mismatch" to client.putRule(uniqueRuleKey(), apiKey, good),
                "deleted without WITHDRAWN" to client.putRule(key, apiKey, good.replace("\"adrId\":42", "\"adrId\":42,\"deleted\":true")),
                "malformed JSON" to client.putRule(key, apiKey, "{"),
                "unknown member" to client.putRule(key, apiKey, good.replace("\"adrId\"", "\"surprise\":1,\"adrId\"")),
                "bad status" to client.putRule(key, apiKey, good.replace("\"ACTIVE\"", "\"active\"")),
                "bad path key" to client.putRule("ADR-1", apiKey, good),
                "bad content type" to client.put("/integration/conformance/v1/rules/$key") {
                    contentType(ContentType.Text.Plain)
                    header(HttpHeaders.Authorization, "Bearer $apiKey")
                    setBody(good)
                },
            )
            cases.forEach { (name, response) ->
                assertEquals(HttpStatusCode.BadRequest, response.status, name)
                val problem = response.body<ProblemDetail>()
                assertNotNull(problem.detail, name)
                assertEquals("about:blank", problem.type, "$name keeps the default problem type")
            }
            assertNull(TestConformance.ruleId(key), "no 400 stores anything")

            assertEquals(HttpStatusCode.BadRequest, client.preview(apiKey, """{"query":"x","sampleSize":51}""").status)
            assertEquals(HttpStatusCode.BadRequest, client.preview(apiKey, "{").status)
            assertEquals(HttpStatusCode.BadRequest, client.getRule("nope", apiKey).status)
            assertEquals(HttpStatusCode.NotFound, client.getRule(uniqueRuleKey(), apiKey).status)
        } finally {
            TestConformance.purge(key)
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `a push with a bidirectional control in its name, url or instructions is a 400 that stores nothing, a closing push included`() =
        testApplication {
            enabledApp()
            val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
            val client = jsonClient()
            val key = uniqueRuleKey()
            try {
                val good = ruleBody(key, 1)
                val manual = conformanceRule(key, manualCadence = 30)
                // JSON escapes, so the wire text carries the code point itself (the rule fixtures never hold one).
                val closing = good.replace("\"adrId\":42", "\"adrId\":42,\"deleted\":true").replace("\"ACTIVE\"", "\"WITHDRAWN\"")
                val cases = mapOf(
                    "name" to good.replace("\"name\":\"Rule $key\"", "\"name\":\"Rule \\u202E$key\""),
                    "url" to good.replace("https://", "https://example.com/\\u200F"),
                    "instructions" to Json.encodeToString(ch.nokillswit.conformance.ConformanceRulePush.serializer(), manual)
                        .replace("Review by hand", "Review\\u2066by hand"),
                    "name of a closing push" to closing.replace("\"name\":\"Rule $key\"", "\"name\":\"Rule \\u2029$key\""),
                )
                cases.forEach { (name, body) ->
                    assertTrue(body != good && body != closing, "$name: the body was rewritten")
                    val response = client.putRule(key, apiKey, body)
                    assertEquals(HttpStatusCode.BadRequest, response.status, name)
                    val problem = response.body<ProblemDetail>()
                    assertEquals("about:blank", problem.type, "$name keeps the default problem type")
                    assertNotNull(problem.detail, name)
                    assertNull(TestConformance.ruleId(key), "$name stores nothing")
                }
                assertEquals(HttpStatusCode.OK, client.putRule(key, apiKey, good).status, "the same rule without the control is accepted")
            } finally {
                TestConformance.purge(key)
                TestIntegrationClients.service.revoke(clientId)
            }
        }

    @Test
    fun `a full mirror is a 400 with the registry-full problem type, an update of a stored key still a 200`() {
        // The count below reads the shared database, so it must already be migrated: a first app start runs Flyway,
        // otherwise a class run alone on a fresh container counts a table that does not exist yet.
        testApplication { usePostgresTestcontainer() }
        testApplication {
            // One row of room over what the shared database already holds: the seed fits, the next NEW key does not.
            configureApp(
                "integration.enabled" to "true",
                "conformance.enabled" to "true",
                "conformance.maxRules" to (TestConformance.ruleCount() + 1).toString(),
            )
            startApplication()
            TestRefTargets.ensure()
            val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
            val client = jsonClient()
            val seeded = uniqueRuleKey()
            val refused = uniqueRuleKey()
            try {
                assertEquals(HttpStatusCode.OK, client.putRule(seeded, apiKey, ruleBody(seeded, 1)).status)

                val full = client.putRule(refused, apiKey, ruleBody(refused, 1))
                assertEquals(HttpStatusCode.BadRequest, full.status)
                val problem = full.body<ProblemDetail>()
                assertEquals("urn:toadie:conformance-registry-full", problem.type)
                assertEquals(400, problem.status)
                assertTrue("registry is full" in problem.detail.orEmpty(), problem.detail)
                assertNull(TestConformance.ruleId(refused), "a refused push stores nothing")

                assertEquals(HttpStatusCode.OK, client.putRule(seeded, apiKey, ruleBody(seeded, 2)).status, "an update never adds a row")
                val malformed = client.putRule(seeded, apiKey, "{")
                assertEquals("about:blank", malformed.body<ProblemDetail>().type, "every other 400 keeps the default type")
            } finally {
                TestConformance.purge(seeded, refused)
                TestIntegrationClients.service.revoke(clientId)
            }
        }
    }

    @Test
    fun `a push is audited as conformance rule_pushed whether or not it applied, without the query`() = testApplication {
        enabledApp()
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val client = jsonClient()
        val key = uniqueRuleKey()
        try {
            withAuditCapture { capture ->
                client.putRule(key, apiKey, ruleBody(key, 2, query = "MATCH (s:secret-query-text) RETURN s"))
                val applied = assertNotNull(
                    capture.awaitEvent { it.message == "conformance.rule_pushed" && it.hasKeyValue("applied", true) },
                )
                assertTrue(applied.hasKeyValue("key", key))
                assertTrue(applied.hasKeyValue("revision", 2L))
                assertTrue(applied.hasKeyValue("clientId", clientId.toLong()))
                assertTrue(applied.keyValuePairs.any { it.key == "byUserId" })

                client.putRule(key, apiKey, ruleBody(key, 1))
                assertNotNull(capture.awaitEvent { it.message == "conformance.rule_pushed" && it.hasKeyValue("applied", false) })
                assertTrue(
                    capture.events.none { event -> event.keyValuePairs.orEmpty().any { "secret-query-text" in it.value.toString() } },
                    "the query text must never be audited",
                )
            }
        } finally {
            TestConformance.purge(key)
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    // -- Scopes and flags --------------------------------------------------------------------------

    @Test
    fun `a key of another scope is 403 on every conformance route before its body is read, and audited`() = testApplication {
        enabledApp()
        val client = jsonClient()
        val key = uniqueRuleKey()
        val keys = IntegrationScope.entries.filter { it != IntegrationScope.RULES }.associateWith { mintKey(it) }
        try {
            withAuditCapture { capture ->
                keys.forEach { (scope, minted) ->
                    val apiKey = minted.second
                    val malformed = client.putRule(key, apiKey, "{")
                    assertEquals(HttpStatusCode.Forbidden, malformed.status, "$scope PUT (a malformed body must not matter)")
                    assertEquals(HttpStatusCode.Forbidden, client.getRule(key, apiKey).status, "$scope GET")
                    assertEquals(HttpStatusCode.Forbidden, client.preview(apiKey, "{").status, "$scope preview")
                    val denied = assertNotNull(
                        capture.awaitEvent {
                            it.message == "integration.scope_denied" && it.hasKeyValue("clientId", minted.first.toLong()) &&
                                it.hasKeyValue("surface", "conformance")
                        },
                    )
                    assertTrue(denied.hasKeyValue("scope", scope.name.lowercase()))
                }
            }
            assertNull(TestConformance.ruleId(key))
        } finally {
            keys.values.forEach { TestIntegrationClients.service.revoke(it.first) }
        }
    }

    @Test
    fun `a rules key never reaches GraphQL or MCP`() = testApplication {
        enabledApp()
        val client = jsonClient()
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val (readId, readKey) = mintKey(IntegrationScope.READ)
        try {
            withAuditCapture { capture ->
                val schema = client.get("/integration/graphql/schema") { header(HttpHeaders.Authorization, "Bearer $apiKey") }
                assertEquals(HttpStatusCode.Forbidden, schema.status)
                val graphql = client.post("/integration/graphql") {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Authorization, "Bearer $apiKey")
                    setBody("""{"query":"{ __typename }"}""")
                }
                assertEquals(HttpStatusCode.Forbidden, graphql.status)
                val mcp = client.post("/integration/mcp") {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Accept, "application/json, text/event-stream")
                    header(HttpHeaders.Authorization, "Bearer $apiKey")
                    setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
                }
                assertEquals(HttpStatusCode.Forbidden, mcp.status)
                for (surface in listOf("graphql", "mcp")) {
                    val denied = capture.awaitEvent {
                        it.message == "integration.scope_denied" && it.hasKeyValue("surface", surface) && it.hasKeyValue("scope", "rules")
                    }
                    assertNotNull(denied, surface)
                }
            }
            // The read key still reads GraphQL, and cannot use the conformance surface.
            val readSchema = client.get("/integration/graphql/schema") { header(HttpHeaders.Authorization, "Bearer $readKey") }
            assertEquals(HttpStatusCode.OK, readSchema.status)
            assertEquals(HttpStatusCode.Forbidden, client.getRule(uniqueRuleKey(), readKey).status)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestIntegrationClients.service.revoke(readId)
        }
    }

    @Test
    fun `an unauthenticated call is 401 and the key is checked before the scope`() = testApplication {
        enabledApp()
        val client = jsonClient()
        assertEquals(HttpStatusCode.Unauthorized, client.putRule(uniqueRuleKey(), null, "{").status)
        assertEquals(HttpStatusCode.Unauthorized, client.getRule(uniqueRuleKey(), null).status)
        assertEquals(HttpStatusCode.Unauthorized, client.preview(null, "{").status)
        assertEquals(HttpStatusCode.Unauthorized, client.preview("toadie_int_" + "A".repeat(43), "{").status)
        assertEquals(HttpStatusCode.Unauthorized, client.putWaiversRaw(uniqueRuleKey(), null, "{").status)
    }

    /** A people (login) JWT, sent as the client's default bearer header, is no integration credential: 401 on the conformance routes. */
    @Test
    fun `a login JWT is 401 on the conformance integration routes`() = testApplication {
        enabledApp()
        val email = uniqueEmail("cf-jwt")
        TestUsers.seed(email, "pw")
        val jwtClient = authedClient(email, "pw")
        val key = uniqueRuleKey()
        assertEquals(HttpStatusCode.Unauthorized, jwtClient.getRule(key, null).status)
        assertEquals(HttpStatusCode.Unauthorized, jwtClient.putWaiversRaw(key, null, "{}").status)
        assertEquals(HttpStatusCode.Unauthorized, jwtClient.putRule(key, null, "{}").status)
    }

    @Test
    fun `the routes do not exist while conformance is disabled, even for a rules key`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        TestRefTargets.ensure()
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val client = jsonClient()
        try {
            val key = uniqueRuleKey()
            assertEquals(HttpStatusCode.NotFound, client.putRule(key, apiKey, ruleBody(key, 1)).status)
            assertEquals(HttpStatusCode.NotFound, client.getRule(key, apiKey).status)
            assertEquals(HttpStatusCode.NotFound, client.preview(apiKey, conformanceFixture("preview-request").toString()).status)
            val (reportId, reportKey) = mintKey(IntegrationScope.REPORT)
            try {
                assertEquals(HttpStatusCode.NotFound, client.getDue(reportKey, "?checkId=archunit-di").status)
                val results = conformanceFixture("results-request").toString()
                assertEquals(HttpStatusCode.NotFound, client.postResults(reportKey, results).status)
            } finally {
                TestIntegrationClients.service.revoke(reportId)
            }
            assertNull(TestConformance.ruleId(key))
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `the routes do not exist while the integration API is disabled`() = testApplication {
        configureApp("conformance.enabled" to "true")
        startApplication()
        val client = jsonClient()
        val key = uniqueRuleKey()
        assertEquals(HttpStatusCode.NotFound, client.putRule(key, "toadie_int_" + "A".repeat(43), ruleBody(key, 1)).status)
        assertEquals(HttpStatusCode.NotFound, client.preview(null, "{}").status)
    }

    @Test
    fun `the per-key allowance refusal carries Retry-After`() = testApplication {
        enabledApp()
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val client = jsonClient()
        val key = uniqueRuleKey()
        try {
            // 120 requests a minute per key: the first 120 are answered (404, never pushed), the 121st is refused.
            repeat(120) { assertEquals(HttpStatusCode.NotFound, client.getRule(key, apiKey).status) }
            val refused = client.getRule(key, apiKey)
            assertEquals(HttpStatusCode.TooManyRequests, refused.status)
            val seconds = assertNotNull(refused.headers[HttpHeaders.RetryAfter]).toInt()
            assertTrue(seconds in 1..60, "Retry-After was $seconds")
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `a stalled body times out with 408 and releases admission`() = testApplication {
        enabledApp()
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val plain = jsonClient()
        val key = uniqueRuleKey()
        try {
            val stalled = withTimeout(8_000) {
                plain.put("/integration/conformance/v1/rules/$key") {
                    header(HttpHeaders.Authorization, "Bearer $apiKey")
                    setBody(object : OutgoingContent.WriteChannelContent() {
                        override val contentType = ContentType.Application.Json
                        override suspend fun writeTo(channel: ByteWriteChannel) {
                            channel.writeStringUtf8("{\"key\":")
                            channel.flush()
                            delay(10_000)
                        }
                    })
                }
            }
            assertEquals(HttpStatusCode.RequestTimeout, stalled.status)
            assertNull(TestConformance.ruleId(key))
            // The permit came back: the next request is served.
            assertEquals(HttpStatusCode.NotFound, plain.getRule(key, apiKey).status)

            // The waiver push has the same body deadline: a stalled body is a 408 and the permit comes back too.
            val stalledWaivers = withTimeout(8_000) {
                plain.put("/integration/conformance/v1/rules/$key/waivers") {
                    header(HttpHeaders.Authorization, "Bearer $apiKey")
                    setBody(object : OutgoingContent.WriteChannelContent() {
                        override val contentType = ContentType.Application.Json
                        override suspend fun writeTo(channel: ByteWriteChannel) {
                            channel.writeStringUtf8("{\"revision\":")
                            channel.flush()
                            delay(10_000)
                        }
                    })
                }
            }
            assertEquals(HttpStatusCode.RequestTimeout, stalledWaivers.status)
            assertEquals(HttpStatusCode.NotFound, plain.getRule(key, apiKey).status)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `a body over the route's limit is 413`() = testApplication {
        enabledApp()
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val client = jsonClient()
        val key = uniqueRuleKey()
        try {
            val bigPreview = """{"query":"${"x".repeat(256 * 1024 + 1)}"}"""
            assertEquals(HttpStatusCode.PayloadTooLarge, client.preview(apiKey, bigPreview).status)
            val bigPush = ruleBody(key, 1).replace("Rule $key", "x".repeat(4 * 1024 * 1024 + 1))
            assertEquals(HttpStatusCode.PayloadTooLarge, client.putRule(key, apiKey, bigPush).status)
            assertNull(TestConformance.ruleId(key))
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `report and rules keys are 403 on GraphQL and MCP before a malformed body is looked at`() = testApplication {
        enabledApp()
        val client = jsonClient()
        val minted = listOf(IntegrationScope.REPORT, IntegrationScope.RULES).map { mintKey(it) }
        try {
            for ((_, apiKey) in minted) {
                val graphql = client.post("/integration/graphql") {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Authorization, "Bearer $apiKey")
                    setBody("{")
                }
                assertEquals(HttpStatusCode.Forbidden, graphql.status)
                val mcp = client.post("/integration/mcp") {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Accept, "application/json, text/event-stream")
                    header(HttpHeaders.Authorization, "Bearer $apiKey")
                    setBody("{")
                }
                assertEquals(HttpStatusCode.Forbidden, mcp.status)
                val schema = client.get("/integration/graphql/schema") { header(HttpHeaders.Authorization, "Bearer $apiKey") }
                assertEquals(HttpStatusCode.Forbidden, schema.status)
            }
        } finally {
            minted.forEach { TestIntegrationClients.service.revoke(it.first) }
        }
    }

    @Test
    fun `enabling conformance without the integration API logs that its routes are inactive`() = testApplication {
        val capture = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            configureApp("conformance.enabled" to "true")
            startApplication()
            assertNotNull(
                capture.awaitEvent { it.level.toString() == "WARN" && "conformance routes are inactive" in it.formattedMessage },
            )
        } finally {
            capture.detach()
        }
    }

    /** A body that carries no content type of its own, so the test's own `Content-Type` header goes out as written (even malformed). */
    private fun rawBytes(text: String) = object : OutgoingContent.ByteArrayContent() {
        override fun bytes() = text.toByteArray()
    }

    // -- Content-Type, deadline, audit fields, order and sweep -------------------------------------

    @Test
    fun `a malformed Content-Type is a 400 on the conformance routes and on GraphQL, never a 500`() = testApplication {
        enabledApp()
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val (readId, readKey) = mintKey(IntegrationScope.READ)
        // The client itself refuses to parse a malformed Content-Type before sending, so the header is swapped in at its last hook.
        var malformed = ""
        val client = createClient {
            toadieTestClientDefaults()
            install(
                createClientPlugin("malformed-content-type") {
                    on(Send) { request ->
                        request.headers[HttpHeaders.ContentType] = malformed
                        proceed(request)
                    }
                },
            )
        }
        try {
            for (value in listOf("bad", "application", "/json", "a/b/c", "zz-not-a-type")) {
                malformed = value
                val push = client.put("/integration/conformance/v1/rules/${uniqueRuleKey()}") {
                    header(HttpHeaders.Authorization, "Bearer $apiKey")
                    setBody(rawBytes("{}"))
                }
                assertEquals(HttpStatusCode.BadRequest, push.status, "PUT with Content-Type '$value'")
                assertTrue("zz-not-a-type" !in push.bodyAsText(), "the header value must not be echoed")
                val preview = client.post("/integration/conformance/v1/scope/preview") {
                    header(HttpHeaders.Authorization, "Bearer $apiKey")
                    setBody(rawBytes("{}"))
                }
                assertEquals(HttpStatusCode.BadRequest, preview.status, "preview with Content-Type '$value'")
                val graphql = client.post("/integration/graphql") {
                    header(HttpHeaders.Authorization, "Bearer $readKey")
                    setBody(rawBytes("{}"))
                }
                assertEquals(HttpStatusCode.BadRequest, graphql.status, "GraphQL with Content-Type '$value'")
            }
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestIntegrationClients.service.revoke(readId)
        }
    }

    @Test
    fun `a push is audited with its status and deleted flag`() = testApplication {
        enabledApp()
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val client = jsonClient()
        val key = uniqueRuleKey()
        try {
            withAuditCapture { capture ->
                val body = Json.encodeToString(
                    ch.nokillswit.conformance.ConformanceRulePush.serializer(),
                    conformanceRule(key, 3, status = "WITHDRAWN", deleted = true),
                )
                assertEquals(HttpStatusCode.OK, client.putRule(key, apiKey, body).status)
                val event = assertNotNull(capture.awaitEvent { it.message == "conformance.rule_pushed" && it.hasKeyValue("key", key) })
                assertTrue(event.hasKeyValue("status", "WITHDRAWN"))
                assertTrue(event.hasKeyValue("deleted", true))
            }
        } finally {
            TestConformance.purge(key)
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `the service call has its own deadline that answers 408`() = testApplication {
        // A 0 ms budget (the dev-only seam) expires before the service call starts — `withTimeoutOrNull` with a non-positive
        // time returns at once — so every route answers 408 deterministically, without racing a real clock.
        configureApp("integration.enabled" to "true", "conformance.enabled" to "true", "conformance.requestTimeoutMillis" to "0")
        startApplication()
        TestRefTargets.ensure()
        val (clientId, apiKey) = mintKey(IntegrationScope.RULES)
        val client = jsonClient()
        try {
            val preview = client.preview(apiKey, conformanceFixture("preview-request").toString())
            assertEquals(HttpStatusCode.RequestTimeout, preview.status)
            val key = "ADR-${(100_000_000..999_999_999).random()}"
            withAuditCapture { capture ->
                assertEquals(HttpStatusCode.RequestTimeout, client.putRule(key, apiKey, ruleBody(key, 1)).status)
                // The waiver push answers 408 too, valid body and key never pushed alike (the deadline fires before the service call).
                val waivers = conformanceFixture("waivers").toString()
                assertEquals(HttpStatusCode.RequestTimeout, client.putWaiversRaw(key, apiKey, waivers).status)
                // Both pushes are audited even though the deadline cut them: `completed=false`, `applied` unknown.
                listOf("conformance.rule_pushed", "conformance.waivers_replaced").forEach { name ->
                    val event = assertNotNull(capture.awaitEvent { it.message == name && it.hasKeyValue("key", key) }, name)
                    assertTrue(event.hasKeyValue("completed", false), name)
                    assertTrue(event.keyValuePairs.none { it.key == "applied" && it.value != null }, name)
                }
            }
            assertEquals(HttpStatusCode.RequestTimeout, client.getRule(key, apiKey).status)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    /**
     * The order on the conformance routes with ZERO admission permits (the `IntegrationClientSecurityTest` idiom): authentication is
     * first (no key = 401), then the scope (a key of another scope = 403 — it never reached admission), then admission (a `rules` key =
     * 429 — before the body, so even a malformed body answers 429, not 400).
     */
    @Test
    fun `the scope gate precedes admission and admission precedes the body`() = testApplication {
        configureApp("integration.enabled" to "true", "conformance.enabled" to "true", "integration.admissionPermits" to "0")
        startApplication()
        TestRefTargets.ensure()
        val (rulesId, rulesKey) = mintKey(IntegrationScope.RULES)
        val (readId, readKey) = mintKey(IntegrationScope.READ)
        val client = jsonClient()
        val key = uniqueRuleKey()
        try {
            assertEquals(HttpStatusCode.Unauthorized, client.putRule(key, null, "{").status)
            assertEquals(HttpStatusCode.Unauthorized, client.getRule(key, null).status)
            assertEquals(HttpStatusCode.Unauthorized, client.preview(null, "{").status)
            assertEquals(HttpStatusCode.Unauthorized, client.putWaiversRaw(key, null, "{").status)

            assertEquals(HttpStatusCode.Forbidden, client.putRule(key, readKey, "{").status)
            assertEquals(HttpStatusCode.Forbidden, client.getRule(key, readKey).status)
            assertEquals(HttpStatusCode.Forbidden, client.preview(readKey, "{").status)
            assertEquals(HttpStatusCode.Forbidden, client.putWaiversRaw(key, readKey, "{").status)

            assertEquals(HttpStatusCode.TooManyRequests, client.putRule(key, rulesKey, "{").status)
            assertEquals(HttpStatusCode.TooManyRequests, client.getRule(key, rulesKey).status)
            assertEquals(HttpStatusCode.TooManyRequests, client.preview(rulesKey, "{").status)
            assertEquals(HttpStatusCode.TooManyRequests, client.putWaiversRaw(key, rulesKey, "{").status, "admission precedes the body")
        } finally {
            TestIntegrationClients.service.revoke(rulesId)
            TestIntegrationClients.service.revoke(readId)
        }
    }

    /**
     * Every operation the spec declares under `/integration/conformance/v1/`: 401 without a key, and 403 for every scope but the one
     * the operation names — the rule routes admit `rules` only, the two runner routes (`due`, `results`) `report` only.
     */
    @Test
    fun `every declared conformance operation is 401 without a key and 403 for every scope but its own`() = testApplication {
        enabledApp()
        val client = jsonClient()
        val minted = IntegrationScope.entries.associateWith { mintKey(it) }
        try {
            val operations = OpenApiSpec.parsed.paths.filterKeys { it.startsWith("/integration/conformance/v1/") }
                .flatMap { (path, item) -> item.readOperationsMap().keys.map { method -> path to method } }
            assertTrue(operations.size >= 8, "the sweep must find the declared operations: $operations")
            for ((path, method) in operations) {
                val required = if (path == "/integration/conformance/v1/due" || path == "/integration/conformance/v1/results") {
                    IntegrationScope.REPORT
                } else {
                    IntegrationScope.RULES
                }
                val url = path.replace("{key}", "ADR-0001")
                suspend fun call(apiKey: String?): HttpResponse = client.request(url) {
                    this.method = io.ktor.http.HttpMethod.parse(method.name)
                    contentType(ContentType.Application.Json)
                    apiKey?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                    if (method.name != "GET") setBody("{}")
                }
                assertEquals(HttpStatusCode.Unauthorized, call(null).status, "$method $path without a key")
                for ((scope, key) in minted.filterKeys { it != required }) {
                    assertEquals(HttpStatusCode.Forbidden, call(key.second).status, "$method $path with a $scope key (needs $required)")
                }
            }
        } finally {
            minted.values.forEach { TestIntegrationClients.service.revoke(it.first) }
        }
    }

    /** The rule routes' scope test for the two runner routes: a key of another scope is 403 before parameters or body, audited. */
    @Test
    fun `a key of another scope is 403 on both runner routes before its parameters or body are read, and audited`() = testApplication {
        enabledApp()
        val client = jsonClient()
        val keys = IntegrationScope.entries.filter { it != IntegrationScope.REPORT }.associateWith { mintKey(it) }
        try {
            withAuditCapture { capture ->
                keys.forEach { (scope, minted) ->
                    val apiKey = minted.second
                    assertEquals(HttpStatusCode.Forbidden, client.getDue(apiKey, "").status, "$scope due (no checkId must not matter)")
                    val badParameters = client.getDue(apiKey, "?checkId=!!&limit=999")
                    assertEquals(HttpStatusCode.Forbidden, badParameters.status, "$scope due (bad parameters)")
                    assertEquals(HttpStatusCode.Forbidden, client.postResults(apiKey, "{").status, "$scope results (a malformed body)")
                    val denied = assertNotNull(
                        capture.awaitEvent {
                            it.message == "integration.scope_denied" && it.hasKeyValue("clientId", minted.first.toLong()) &&
                                it.hasKeyValue("surface", "conformance")
                        },
                    )
                    assertTrue(denied.hasKeyValue("scope", scope.name.lowercase()))
                }
            }
        } finally {
            keys.values.forEach { TestIntegrationClients.service.revoke(it.first) }
        }
    }

    @Test
    fun `a report key reaches only its two routes - 403 on the rule routes, GraphQL and MCP, audited`() = testApplication {
        enabledApp()
        val client = jsonClient()
        val (reportId, reportKey) = mintKey(IntegrationScope.REPORT)
        try {
            withAuditCapture { capture ->
                assertEquals(HttpStatusCode.Forbidden, client.getRule(uniqueRuleKey(), reportKey).status)
                assertEquals(HttpStatusCode.Forbidden, client.preview(reportKey, "{").status)
                assertEquals(HttpStatusCode.Forbidden, client.putRule(uniqueRuleKey(), reportKey, "{").status)
                val schema = client.get("/integration/graphql/schema") { header(HttpHeaders.Authorization, "Bearer $reportKey") }
                assertEquals(HttpStatusCode.Forbidden, schema.status)
                val mcp = client.post("/integration/mcp") {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Accept, "application/json, text/event-stream")
                    header(HttpHeaders.Authorization, "Bearer $reportKey")
                    setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
                }
                assertEquals(HttpStatusCode.Forbidden, mcp.status)
                for (surface in listOf("conformance", "graphql", "mcp")) {
                    assertNotNull(
                        capture.awaitEvent {
                            it.message == "integration.scope_denied" && it.hasKeyValue("surface", surface) &&
                                it.hasKeyValue("scope", "report")
                        },
                        surface,
                    )
                }
            }
            // …and its own two routes answer it.
            assertEquals(HttpStatusCode.OK, client.getDue(reportKey, "?checkId=nobody-uses-this").status)
        } finally {
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    @Test
    fun `a GraphQL or MCP per-key refusal carries Retry-After too`() = testApplication {
        enabledApp()
        val (graphqlId, graphqlKey) = mintKey(IntegrationScope.READ)
        val (mcpId, mcpKey) = mintKey(IntegrationScope.READ)
        val client = jsonClient()
        try {
            suspend fun schema() = client.get("/integration/graphql/schema") { header(HttpHeaders.Authorization, "Bearer $graphqlKey") }
            repeat(120) { assertEquals(HttpStatusCode.OK, schema().status) }
            val refusedSchema = schema()
            assertEquals(HttpStatusCode.TooManyRequests, refusedSchema.status)
            assertTrue(assertNotNull(refusedSchema.headers[HttpHeaders.RetryAfter]).toInt() in 1..60)

            suspend fun mcp() = client.post("/integration/mcp") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(HttpHeaders.Authorization, "Bearer $mcpKey")
                setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
            }
            repeat(120) { assertEquals(HttpStatusCode.OK, mcp().status) }
            val refusedMcp = mcp()
            assertEquals(HttpStatusCode.TooManyRequests, refusedMcp.status)
            assertTrue(assertNotNull(refusedMcp.headers[HttpHeaders.RetryAfter]).toInt() in 1..60)
        } finally {
            TestIntegrationClients.service.revoke(graphqlId)
            TestIntegrationClients.service.revoke(mcpId)
        }
    }
}
