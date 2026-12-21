package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.conformance.ConformanceOverrides
import ch.nokillswit.conformance.ConformanceOverridesKey
import ch.nokillswit.conformance.ConformanceReconcilerKey
import ch.nokillswit.conformance.ConformanceRulePush
import ch.nokillswit.conformance.ConformanceWaiverSet
import ch.nokillswit.conformance.replaceWaivers
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.infra.concurrency.READ_BUDGET_BYTES
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadLedgerKey
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `/api/v1` reads of the conformance feature (2.39.0, section 6.10): the feature flag probe, the rule list, the three per-rule
 * twins of the integration reads and an entity's records across rules. Every route is registered whatever the flag says (the anonymous
 * sweep walks them), so a signed-in caller of a disabled deployment gets a typed 404 and `/status` its `{enabled:false}`.
 */
class ConformanceRoutesTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private lateinit var app: Application

    /** Enabled, with the reconciler's loop parked in its first-cycle delay: the only cycles are the ones a test calls. */
    private suspend fun ApplicationTestBuilder.enabledApp(withIntegration: Boolean = false) {
        configureApp(
            "conformance.enabled" to "true",
            "integration.enabled" to withIntegration.toString(),
        )
        application {
            app = this
            attributes.put(ConformanceOverridesKey, ConformanceOverrides(firstCycleDelayMillis = 3_600_000L))
        }
        startApplication()
        TestRefTargets.ensure()
    }

    private suspend fun pusher(): UInt = TestUsers.seed(uniqueEmail("cf-routes-by"), "pw")

    private suspend fun push(key: String, rule: ConformanceRulePush = conformanceRule(key)) =
        TestConformance.service().pushRule(key, rule, pusher())

    private suspend fun cycle(key: String) = app.attributes[ConformanceReconcilerKey].runCycle(setOf(key))

    private fun blueprint(id: String) = BlueprintRequest(
        identifier = id,
        title = "T",
        schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "string"))),
        ownership = OwnershipDefinition(type = "Direct"),
    )

    private fun entity(bp: String, id: String, tier: String = "x") = EntityRequest(
        blueprint = bp,
        identifier = id,
        title = "Title $id",
        properties = buildJsonObject { put("tier", tier) },
    )

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun totalOf(page: JsonObject): Long = page.getValue("total").jsonPrimitive.content.toLong()

    private val ruleKeys = listOf(
        "/api/v1/conformance/rules",
        "/api/v1/conformance/rules/ADR-0001",
        "/api/v1/conformance/rules/ADR-0001/summary",
        "/api/v1/conformance/rules/ADR-0001/records",
        "/api/v1/entities/1/conformance",
        "/api/v1/entities/1/conformance/ADR-0001/attestations",
        "/api/v1/entities/1/conformance/ADR-0001/results",
    )

    @Test
    fun `while conformance is disabled every read but the status is a typed 404 and the status says so`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cf-routes-off", UserRole.USER)
        ruleKeys.forEach { path ->
            val response = client.get(path)
            assertEquals(HttpStatusCode.NotFound, response.status, path)
            assertEquals("Conformance is not enabled", response.body<ProblemDetail>().detail, path)
        }
        val status = client.get("/api/v1/conformance/status")
        assertEquals(HttpStatusCode.OK, status.status)
        assertEquals(JsonPrimitive(false), status.json()["enabled"])
        // Signed out, all of them are the uniform 401, the status included.
        (ruleKeys + "/api/v1/conformance/status").forEach {
            assertEquals(HttpStatusCode.Unauthorized, jsonClient().get(it).status, it)
        }
    }

    @Test
    fun `the status says enabled once the feature is on`() = testApplication {
        enabledApp()
        val client = seededClient("cf-routes-on", UserRole.USER)
        val status = client.get("/api/v1/conformance/status")
        assertEquals(HttpStatusCode.OK, status.status)
        assertEquals(setOf("enabled"), status.json().keys)
        assertEquals(JsonPrimitive(true), status.json()["enabled"])
    }

    @Test
    fun `the rule list pages and sorts, leaves deleted rules out and counts current records`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-routes-list", UserRole.ADMIN)
        val bp = unique("bp-cf-list")
        val names = List(2) { unique("ent-cf-l$it") }
        val keys = List(3) { uniqueRuleKey() }.sorted()
        val deletedKey = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", blueprint(bp))
            names.forEach { admin.postJson("/api/v1/entities", entity(bp, it)) }
            push(keys[0], conformanceRule(keys[0], query = "MATCH (s:`$bp`) RETURN s"))
            push(keys[1], conformanceRule(keys[1], query = "MATCH (s:`${bp}-gone`) RETURN s"))
            push(keys[2], conformanceRule(keys[2], query = "MATCH (s:`$bp`) RETURN s"))
            push(deletedKey, conformanceRule(deletedKey, status = "WITHDRAWN", deleted = true))
            cycle(keys[0])
            // keys[2] is reconciled while ACTIVE (two open records), then expired: its records close and no longer count.
            cycle(keys[2])
            assertEquals(2, TestConformance.openRecordCount(keys[2]))
            push(keys[2], conformanceRule(keys[2], revision = 2, query = "MATCH (s:`$bp`) RETURN s", status = "EXPIRED"))
            assertEquals(0, TestConformance.openRecordCount(keys[2]))
            assertEquals(2, TestConformance.records(keys[2]).size, "closed records stay as history")

            val everything = admin.get("/api/v1/conformance/rules?pageSize=100").json()
            assertEquals(setOf("items", "page", "pageSize", "total"), everything.keys)
            val rows = everything.getValue("items").jsonArray.map { it.jsonObject }
            val mine = rows.filter { it.getValue("key").jsonPrimitive.content in keys + deletedKey }
            assertEquals(
                keys,
                mine.map { it.getValue("key").jsonPrimitive.content },
                "the default order is the key, and a deleted rule is left out",
            )
            mine.forEach {
                assertEquals(
                    setOf("key", "name", "status", "url", "supersededBy", "scopeHealth", "lastReconciledAt", "recordCount"),
                    it.keys,
                )
                assertEquals(JsonNull, it["supersededBy"])
            }
            val byKey = mine.associateBy { it.getValue("key").jsonPrimitive.content }
            assertEquals(2, byKey.getValue(keys[0]).getValue("recordCount").jsonPrimitive.int)
            assertTrue(byKey.getValue(keys[0]).getValue("lastReconciledAt") != JsonNull)
            assertEquals(JsonNull, byKey.getValue(keys[0])["scopeHealth"])
            assertEquals(JsonPrimitive("SCOPE_INVALID"), byKey.getValue(keys[1])["scopeHealth"])
            assertEquals(0, byKey.getValue(keys[1]).getValue("recordCount").jsonPrimitive.int)
            assertEquals(JsonPrimitive("EXPIRED"), byKey.getValue(keys[2])["status"])
            assertEquals(0, byKey.getValue(keys[2]).getValue("recordCount").jsonPrimitive.int)

            // Sorting: descending key, by name (the rule names embed the key), and the whitelist.
            val descending = admin.get("/api/v1/conformance/rules?pageSize=100&sort=-key").json().getValue("items").jsonArray
                .map { it.jsonObject.getValue("key").jsonPrimitive.content }.filter { it in keys }
            assertEquals(keys.reversed(), descending)
            val byName = admin.get("/api/v1/conformance/rules?pageSize=100&sort=name").json().getValue("items").jsonArray
                .map { it.jsonObject.getValue("key").jsonPrimitive.content }.filter { it in keys }
            assertEquals(keys, byName)
            assertEquals(HttpStatusCode.BadRequest, admin.get("/api/v1/conformance/rules?sort=document").status)
            // Any authenticated user reads it: no admin gate.
            val asUser = seededClient("cf-routes-list-usr", UserRole.USER).get("/api/v1/conformance/rules?pageSize=100")
            assertEquals(HttpStatusCode.OK, asUser.status)
            assertEquals(
                totalOf(everything),
                asUser.json().getValue("total").jsonPrimitive.content.toLong(),
                "a plain USER sees the same list",
            )

            // Paging: the envelope, the total across pages, a page past the end.
            val total = everything.getValue("total").jsonPrimitive.content.toLong()
            val second = admin.get("/api/v1/conformance/rules?pageSize=1&page=2").json()
            assertEquals(1, second.getValue("items").jsonArray.size)
            assertEquals(total, second.getValue("total").jsonPrimitive.content.toLong())
            assertEquals(1, second.getValue("pageSize").jsonPrimitive.int)
            assertEquals(2, second.getValue("page").jsonPrimitive.int)
            assertEquals(0, admin.get("/api/v1/conformance/rules?page=${total + 1}").json().getValue("items").jsonArray.size)
            listOf("pageSize=101", "pageSize=0", "page=0").forEach {
                assertEquals(HttpStatusCode.BadRequest, admin.get("/api/v1/conformance/rules?$it").status, it)
            }
        } finally {
            TestConformance.purge(*keys.toTypedArray(), deletedKey)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the per-rule twins answer exactly what the integration routes answer, and are not audited`() = testApplication {
        enabledApp(withIntegration = true)
        val admin = seededClient("cf-routes-twin", UserRole.ADMIN)
        // The people's side of every comparison is a plain USER: the reads have no admin gate.
        val reader = seededClient("cf-routes-twin-usr", UserRole.USER)
        val owner = TestUsers.seed(uniqueEmail("cf-routes-twin-key"), "pw")
        val minted = TestIntegrationClients.service.create("cf-routes-${UUID.randomUUID()}", owner, IntegrationScope.RULES)
        val machine = jsonClient()
        val bp = unique("bp-cf-twin")
        val names = List(3) { unique("ent-cf-t$it") }
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", blueprint(bp))
            names.forEach { admin.postJson("/api/v1/entities", entity(bp, it)) }
            push(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", complyBy = "2999-12-31"))
            cycle(key)

            suspend fun machineGet(suffix: String): HttpResponse =
                machine.get("/integration/conformance/v1/rules/$suffix") { header(HttpHeaders.Authorization, "Bearer ${minted.apiKey}") }

            suspend fun assertSame(suffix: String, expected: HttpStatusCode = HttpStatusCode.OK): JsonElement {
                val theirs = machineGet(suffix)
                val ours = reader.get("/api/v1/conformance/rules/$suffix")
                assertEquals(expected, theirs.status, "machine $suffix")
                assertEquals(expected, ours.status, "people $suffix")
                if (expected == HttpStatusCode.OK) {
                    // The people's records add Toadie's own `discounted` marker (2.45.0, V59): an explicit null here, dropped for the
                    // comparison.
                    val people = Json.parseToJsonElement(ours.bodyAsText()).let { body ->
                        if (!suffix.contains("/records")) {
                            body
                        } else {
                            JsonObject(
                                body.jsonObject + ("items" to JsonArray(
                                    body.jsonObject.getValue("items").jsonArray.map { item ->
                                        assertEquals(
                                            JsonNull,
                                            item.jsonObject["discounted"],
                                            "the member is always present, null unless discounted",
                                        )
                                        JsonObject(item.jsonObject - "discounted")
                                    },
                                )),
                            )
                        }
                    }
                    assertEquals(Json.parseToJsonElement(theirs.bodyAsText()), people, suffix)
                } else {
                    assertEquals(theirs.body<ProblemDetail>().detail, ours.body<ProblemDetail>().detail, suffix)
                }
                return Json.parseToJsonElement(ours.bodyAsText())
            }

            withAuditCapture { capture ->
                val rule = assertSame(key).jsonObject
                assertEquals(JsonPrimitive(key), rule["key"])
                val summary = assertSame("$key/summary").jsonObject
                assertEquals(3, summary.getValue("total").jsonPrimitive.int)
                val page = assertSame("$key/records").jsonObject
                assertEquals(3, page.getValue("total").jsonPrimitive.int)
                assertSame("$key/records?status=ADOPTING&pageSize=2&page=2")
                assertSame("$key/records?team=nobody")
                assertSame("${uniqueRuleKey()}/summary", HttpStatusCode.NotFound)
                assertSame("${uniqueRuleKey()}/records", HttpStatusCode.NotFound)
                assertSame(uniqueRuleKey(), HttpStatusCode.NotFound)
                assertSame("nope/summary", HttpStatusCode.BadRequest)
                assertSame("$key/records?status=CLOSED", HttpStatusCode.BadRequest)
                assertSame("$key/records?sort=identifier", HttpStatusCode.BadRequest)
                assertTrue(capture.events.none { it.formattedMessage.contains("conformance") }, "reads are never audited")
            }
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(minted.id)
        }
    }

    @Test
    fun `the rule document read is admitted through the read ledger on both surfaces - 429 when it has no room, 404 reserves nothing`() =
        testApplication {
            enabledApp(withIntegration = true)
            val reader = seededClient("cf-routes-ledger", UserRole.USER)
            val owner = TestUsers.seed(uniqueEmail("cf-routes-ledger-key"), "pw")
            val minted = TestIntegrationClients.service.create("cf-ledger-${UUID.randomUUID()}", owner, IntegrationScope.RULES)
            val machine = jsonClient()
            val key = uniqueRuleKey()
            val missing = uniqueRuleKey()
            try {
                push(key)
                suspend fun machineGet(suffix: String) =
                    machine.get("/integration/conformance/v1/rules/$suffix") {
                        header(HttpHeaders.Authorization, "Bearer ${minted.apiKey}")
                    }

                // Service level: a ledger smaller than the reservation is the "too large" 400, a busy one the contention 429, and a
                // missing key answers null having reserved nothing, whatever the ledger holds.
                val tiny = ReadLedger(capacity = 1)
                val tinyService = TestConformance.service(entities = TestEntities.tunedService(readLedger = tiny))
                assertFailsWith<BadRequestException> { tinyService.readRuleBody(key) }
                assertNull(tinyService.readRuleBody(missing))
                assertEquals(0L, tiny.peak, "a missing key reserves nothing")
                assertEquals(0L, tiny.inFlightBytes)

                val ledger = checkNotNull(app.attributes[ReadLedgerKey])
                val other = ledger.open().apply { reserve(READ_BUDGET_BYTES - 1) }
                try {
                    assertEquals(HttpStatusCode.TooManyRequests, reader.get("/api/v1/conformance/rules/$key").status)
                    assertEquals(HttpStatusCode.TooManyRequests, machineGet(key).status)
                    assertEquals(HttpStatusCode.NotFound, reader.get("/api/v1/conformance/rules/$missing").status)
                    assertEquals(HttpStatusCode.NotFound, machineGet(missing).status)
                    assertEquals(HttpStatusCode.BadRequest, machineGet("nope").status, "the key grammar is judged before the ledger")
                } finally {
                    other.close()
                }
                assertEquals(HttpStatusCode.OK, reader.get("/api/v1/conformance/rules/$key").status)
                assertEquals(HttpStatusCode.OK, machineGet(key).status)
                assertEquals(0L, ledger.inFlightBytes, "released once the text is built")
                assertTrue(
                    reader.get("/api/v1/conformance/rules/$key").headers[HttpHeaders.ContentType].orEmpty().startsWith("application/json"),
                )
            } finally {
                TestConformance.purge(key)
                TestIntegrationClients.service.revoke(minted.id)
            }
        }

    @Test
    fun `the revision reset is ADMIN only - 403 before the disabled 404, 400 for a bad key, 404 for an unknown one, audited once`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("cf-routes-reset-adm", UserRole.ADMIN)
            val user = seededClient("cf-routes-reset-usr", UserRole.USER)
            val path = "/api/v1/conformance/rules/ADR-0001/revision-reset"
            // Disabled deployment: a USER is the 403 first, an ADMIN the typed 404.
            assertEquals(HttpStatusCode.Forbidden, user.get(path).status)
            assertEquals(HttpStatusCode.Forbidden, user.post(path).status)
            assertEquals(HttpStatusCode.NotFound, admin.get(path).status)
            assertEquals("Conformance is not enabled", admin.post(path).body<ProblemDetail>().detail)
            assertEquals(HttpStatusCode.Unauthorized, jsonClient().post(path).status)
            // The DELETE (2.89.0) has the GET's order: 401, 403 before the disabled 404.
            assertEquals(HttpStatusCode.Forbidden, user.delete(path).status)
            assertEquals("Conformance is not enabled", admin.delete(path).body<ProblemDetail>().detail)
            assertEquals(HttpStatusCode.Unauthorized, jsonClient().delete(path).status)
        }

    @Test
    fun `the revision reset answers its state, stamps the rule and emits conformance rule_revision_reset`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-routes-reset", UserRole.ADMIN)
        val user = seededClient("cf-routes-reset-u", UserRole.USER)
        val key = uniqueRuleKey()
        try {
            push(key, conformanceRule(key, revision = 100))
            val before = admin.get("/api/v1/conformance/rules/$key/revision-reset").json()
            assertEquals(setOf("key", "revision", "waiversRevision", "resetAt"), before.keys)
            assertEquals(JsonNull, before["resetAt"])
            assertEquals(JsonPrimitive(100), before["revision"])

            assertEquals(HttpStatusCode.Forbidden, user.post("/api/v1/conformance/rules/$key/revision-reset").status)
            assertEquals(HttpStatusCode.BadRequest, admin.post("/api/v1/conformance/rules/nope/revision-reset").status)
            assertEquals(HttpStatusCode.NotFound, admin.post("/api/v1/conformance/rules/${uniqueRuleKey()}/revision-reset").status)
            assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/conformance/rules/${uniqueRuleKey()}/revision-reset").status)

            withAuditCapture { capture ->
                val done = admin.post("/api/v1/conformance/rules/$key/revision-reset")
                assertEquals(HttpStatusCode.OK, done.status)
                val body = done.json()
                assertEquals(JsonPrimitive(key), body["key"])
                assertEquals(JsonPrimitive(100), body["revision"])
                assertTrue(body.getValue("resetAt").jsonPrimitive.content.toLong() > 0)
                assertEquals(JsonPrimitive("BOTH"), body["floor"], "a body-less POST means BOTH")

                val event = assertNotNull(
                    capture.awaitEvent { it.message == "conformance.rule_revision_reset" && it.hasKeyValue("key", key) },
                )
                assertTrue(event.hasKeyValue("revision", 100L))
                assertTrue(event.hasKeyValue("floor", "BOTH"))
                assertTrue(event.keyValuePairs.any { it.key == "byUserId" })
            }
            val pending = admin.get("/api/v1/conformance/rules/$key/revision-reset").json()
            assertTrue(pending.getValue("resetAt").jsonPrimitive.content.toLong() > 0)
            val stored = admin.get("/api/v1/conformance/rules/$key").json()
            assertEquals(JsonPrimitive(100), stored["revision"], "the 6.4 read keeps the revision")
        } finally {
            TestConformance.purge(key)
        }
    }

    @Test
    fun `the revision reset names its floor - RULE and WAIVERS answer what they left, the GET never carries floor`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-routes-floor", UserRole.ADMIN)
        val key = uniqueRuleKey()
        val path = "/api/v1/conformance/rules/$key/revision-reset"
        val service = TestConformance.service()
        try {
            push(key, conformanceRule(key, revision = 100))
            service.replaceWaivers(key, ConformanceWaiverSet(70, emptyList()))

            withAuditCapture { capture ->
                val rule = admin.post(path) {
                    contentType(ContentType.Application.Json)
                    setBody("""{"floor":"RULE"}""")
                }
                assertEquals(HttpStatusCode.OK, rule.status)
                val ruleText = rule.bodyAsText()
                val resetAt = Json.parseToJsonElement(ruleText).jsonObject.getValue("resetAt").jsonPrimitive.content.toLong()
                assertTrue(resetAt > 0)
                assertEquals("""{"key":"$key","revision":100,"waiversRevision":70,"resetAt":$resetAt,"floor":"RULE"}""", ruleText)
                val get = admin.get(path)
                val getText = get.bodyAsText()
                assertEquals("""{"key":"$key","revision":100,"waiversRevision":70,"resetAt":$resetAt}""", getText)
                assertFalse("floor" in Json.parseToJsonElement(getText).jsonObject, "absent on the GET, not null")
                val ruleEvent = assertNotNull(
                    capture.awaitEvent {
                        it.message == "conformance.rule_revision_reset" && it.hasKeyValue("floor", "RULE") && it.hasKeyValue("key", key)
                    },
                )
                assertTrue(ruleEvent.hasKeyValue("waiversRevision", 70L))

                // WAIVERS leaves the pending stamp and answers the waiver revision it cleared.
                val waivers = admin.post(path) {
                    contentType(ContentType.Application.Json)
                    setBody("""{"floor":"WAIVERS"}""")
                }.json()
                assertEquals(
                    setOf("key", "revision", "waiversRevision", "resetAt", "floor"),
                    waivers.keys,
                )
                assertEquals(JsonPrimitive(70), waivers["waiversRevision"])
                assertEquals(JsonPrimitive(resetAt), waivers["resetAt"], "the earlier RULE stamp is untouched")
                assertEquals(JsonPrimitive("WAIVERS"), waivers["floor"])
                assertNotNull(capture.awaitEvent { it.hasKeyValue("floor", "WAIVERS") && it.hasKeyValue("key", key) })
                assertEquals(JsonNull, admin.get(path).json()["waiversRevision"])

                // An explicit BOTH, and an empty JSON object (the default), are the same lift.
                assertEquals(JsonPrimitive("BOTH"), admin.post(path) {
                    contentType(ContentType.Application.Json)
                    setBody("{}")
                }.json()["floor"])
                assertEquals(JsonPrimitive("BOTH"), admin.post(path) {
                    contentType(ContentType.Application.Json)
                    setBody("""{"floor":"BOTH"}""")
                }.json()["floor"])
                val emptyTyped = admin.post(path) { contentType(ContentType.Application.Json) }
                assertEquals(HttpStatusCode.OK, emptyTyped.status, "an empty JSON-typed body")
            }
        } finally {
            TestConformance.purge(key)
        }
    }

    @Test
    fun `a bad revision reset body is a 400 - unknown floor or member, malformed JSON, wrong content type - before the unknown-key 404`() =
        testApplication {
            enabledApp()
            val admin = seededClient("cf-routes-floor-bad", UserRole.ADMIN)
            val user = seededClient("cf-routes-floor-bad-u", UserRole.USER)
            val key = uniqueRuleKey()
            val path = "/api/v1/conformance/rules/$key/revision-reset"
            suspend fun io.ktor.client.HttpClient.postBody(path: String, body: String, type: ContentType = ContentType.Application.Json) =
                post(path) {
                    contentType(type)
                    setBody(body)
                }
            try {
                push(key, conformanceRule(key, revision = 100))
                withAuditCapture { capture ->
                    val bad = listOf(
                        """{"floor":"NEITHER"}""", """{"floor":"rule"}""", """{"floor":null}""", """{"floor":1}""",
                        """{"floor":"RULE","x":1}""", "{", "[]", "null", "nope",
                    )
                    for (body in bad) {
                        val answer = admin.postBody(path, body)
                        assertEquals(HttpStatusCode.BadRequest, answer.status, body)
                        assertFalse(answer.bodyAsText().contains("NEITHER"), "the body is never echoed")
                    }
                    assertEquals(HttpStatusCode.BadRequest, admin.postBody(path, """{"floor":"RULE"}""", ContentType.Text.Plain).status)
                    // The body is judged before the unknown-key 404; the guards and the path key still come first.
                    val unknown = "/api/v1/conformance/rules/${uniqueRuleKey()}/revision-reset"
                    assertEquals(HttpStatusCode.BadRequest, admin.postBody(unknown, """{"floor":"NEITHER"}""").status)
                    assertEquals(HttpStatusCode.NotFound, admin.post(unknown).status)
                    assertEquals(HttpStatusCode.Forbidden, user.postBody(path, """{"floor":"NEITHER"}""").status)
                    assertEquals(HttpStatusCode.BadRequest, admin.postBody("/api/v1/conformance/rules/nope/revision-reset", "{").status)
                    assertEquals(HttpStatusCode.PayloadTooLarge, admin.postBody(path, "{\"floor\":\"RULE\"}" + " ".repeat(2_000)).status)
                    assertTrue(capture.events.none { it.message == "conformance.rule_revision_reset" }, "a refused body is never audited")
                }
                assertNull(admin.get(path).json().getValue("resetAt").takeIf { it != JsonNull }, "nothing was stamped")
            } finally {
                TestConformance.purge(key)
            }
        }

    @Test
    fun `cancelling a revision reset answers 204, restores the floor and audits only a reset that was waiting`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-routes-cancel", UserRole.ADMIN)
        val user = seededClient("cf-routes-cancel-u", UserRole.USER)
        val key = uniqueRuleKey()
        val path = "/api/v1/conformance/rules/$key/revision-reset"
        try {
            push(key, conformanceRule(key, revision = 100))
            assertEquals(HttpStatusCode.Forbidden, user.delete(path).status)
            assertEquals(HttpStatusCode.BadRequest, admin.delete("/api/v1/conformance/rules/nope/revision-reset").status)

            withAuditCapture { capture ->
                assertEquals(HttpStatusCode.NotFound, admin.delete("/api/v1/conformance/rules/${uniqueRuleKey()}/revision-reset").status)
                assertEquals(HttpStatusCode.NoContent, admin.delete(path).status, "idempotent with nothing waiting")
                assertTrue(
                    capture.events.none { it.message == "conformance.rule_revision_reset_cancelled" },
                    "neither an unknown key nor a no-op cancel is audited",
                )

                val resetAt = admin.post(path) {
                    contentType(ContentType.Application.Json)
                    setBody("""{"floor":"RULE"}""")
                }.json().getValue("resetAt").jsonPrimitive.content.toLong()
                assertEquals(HttpStatusCode.NoContent, admin.delete(path).status)
                assertEquals(JsonNull, admin.get(path).json()["resetAt"])
                assertFalse(push(key, conformanceRule(key, revision = 5)).applied, "the floor is back at 100")
                val event = assertNotNull(
                    capture.awaitEvent { it.message == "conformance.rule_revision_reset_cancelled" && it.hasKeyValue("key", key) },
                )
                assertTrue(event.hasKeyValue("resetAt", resetAt))
                assertTrue(event.keyValuePairs.any { it.key == "byUserId" })

                assertEquals(HttpStatusCode.NoContent, admin.delete(path).status, "a second cancel")
                val cancels = capture.events.count {
                    it.message == "conformance.rule_revision_reset_cancelled" && it.hasKeyValue("key", key)
                }
                assertEquals(1, cancels)
            }
        } finally {
            TestConformance.purge(key)
        }
    }

    @Test
    fun `an entity lists the rules it is in scope of, worst status first, and nothing else`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-routes-ent", UserRole.ADMIN)
        val reader = seededClient("cf-routes-ent-usr", UserRole.USER)
        val bp = unique("bp-cf-ent")
        val inScope = unique("ent-cf-in")
        val outOfScope = unique("ent-cf-out")
        val adopting = uniqueRuleKey()
        val unknown = uniqueRuleKey()
        val closed = uniqueRuleKey()
        val unrelated = uniqueRuleKey()
        val keys = arrayOf(adopting, unknown, closed, unrelated)
        try {
            admin.postJson("/api/v1/blueprints", blueprint(bp))
            val entityId = admin.postJson("/api/v1/entities", entity(bp, inScope)).body<EntityResponse>().id
            val otherId = admin.postJson("/api/v1/entities", entity(bp, outOfScope)).body<EntityResponse>().id
            val both = "MATCH (s:`$bp`) RETURN s"
            push(adopting, conformanceRule(adopting, query = both, complyBy = "2999-12-31"))
            push(unknown, conformanceRule(unknown, query = both, complyBy = "2000-01-01"))
            push(closed, conformanceRule(closed, query = both))
            push(unrelated, conformanceRule(unrelated, query = "MATCH (s:`$bp`) WHERE s.\$identifier = '$outOfScope' RETURN s"))
            keys.forEach { cycle(it) }
            push(closed, conformanceRule(closed, revision = 2, query = both, status = "EXPIRED"))

            val page = reader.get("/api/v1/entities/$entityId/conformance").json()
            assertEquals(setOf("items", "page", "pageSize", "total"), page.keys)
            assertEquals(2, page.getValue("total").jsonPrimitive.int, "a closed rule's record is history, not current")
            val rows = page.getValue("items").jsonArray.map { it.jsonObject }
            assertEquals(listOf(unknown, adopting), rows.map { it.getValue("key").jsonPrimitive.content }, "UNKNOWN before ADOPTING")
            assertEquals(listOf("UNKNOWN", "ADOPTING"), rows.map { it.getValue("status").jsonPrimitive.content })
            rows.forEach {
                val members = setOf(
                    "key", "name", "url", "status", "mode", "overridden", "latest", "dueOn", "freshUntil", "message", "recheckRequestedAt",
                    "waiver", "discounted",
                )
                assertEquals(members, it.keys)
                assertEquals(JsonNull, it["waiver"], "no waiver names this entity")
                assertEquals(JsonPrimitive("AUTOMATED"), it["mode"])
                assertEquals(JsonPrimitive(false), it["overridden"], "no override names this entity")
                assertEquals(JsonNull, it["latest"])
                assertEquals(JsonNull, it["dueOn"])
                assertEquals(JsonPrimitive("https://hammurabi.example.com/adrs/42"), it["url"])
            }
            assertEquals(JsonPrimitive("Rule $unknown"), rows.first()["name"])

            val paged = reader.get("/api/v1/entities/$entityId/conformance?pageSize=1&page=2").json()
            assertEquals(listOf(adopting), paged.getValue("items").jsonArray.map { it.jsonObject.getValue("key").jsonPrimitive.content })
            assertEquals(2, paged.getValue("total").jsonPrimitive.int)

            val other = reader.get("/api/v1/entities/$otherId/conformance").json()
            assertEquals(
                listOf(unrelated, unknown, adopting).sortedBy { it },
                other.getValue("items").jsonArray.map { it.jsonObject.getValue("key").jsonPrimitive.content }.sortedBy { it },
                "each entity sees its own records",
            )
            assertEquals(HttpStatusCode.BadRequest, reader.get("/api/v1/entities/$entityId/conformance?sort=key").status)

            // An unknown entity and a soft-deleted one are the same 404.
            assertEquals(HttpStatusCode.NotFound, reader.get("/api/v1/entities/${entityId + 100_000u}/conformance").status)
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entities/$otherId").status)
            assertEquals(HttpStatusCode.NotFound, reader.get("/api/v1/entities/$otherId/conformance").status)
            assertEquals(HttpStatusCode.OK, reader.get("/api/v1/entities/$entityId/conformance").status)
        } finally {
            TestConformance.purge(*keys)
            TestEntities.remove(inScope, outOfScope)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a record that left scope and came back counts once, closed history never shows`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-routes-reenter", UserRole.ADMIN)
        val reader = seededClient("cf-routes-reenter-usr", UserRole.USER)
        val bp = unique("bp-cf-reenter")
        val id = unique("ent-cf-reenter")
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", blueprint(bp))
            val entityId = admin.postJson("/api/v1/entities", entity(bp, id)).body<EntityResponse>().id
            push(key, conformanceRule(key, query = "MATCH (s:`$bp`) WHERE s.tier = 'x' RETURN s"))

            suspend fun recordCount(): Int = reader.get("/api/v1/conformance/rules?pageSize=100").json().getValue("items").jsonArray
                .map { it.jsonObject }.single { it.getValue("key").jsonPrimitive.content == key }
                .getValue("recordCount").jsonPrimitive.int

            suspend fun rows(): JsonObject = reader.get("/api/v1/entities/$entityId/conformance").json()

            cycle(key)
            assertEquals(1, rows().getValue("total").jsonPrimitive.int)
            // The record holds a result, so it stays closed history when the entity leaves (an evidence-free one is REOPENED instead:
            // `ConformanceRecordReopenTest`).
            TestConformance.runnerResult(
                TestConformance.openRecordId(key, entityId), TestUsers.seed(uniqueEmail("cf-routes-reenter-by"), "pw"), "PASS", 1_000L,
            )
            // It leaves scope: its record closes, so neither view shows it.
            assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/entities/$entityId", entity(bp, id, tier = "y")).status)
            cycle(key)
            assertEquals(0, rows().getValue("total").jsonPrimitive.int)
            assertEquals(0, recordCount())
            // It comes back: a NEW record opens beside the closed one.
            assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/entities/$entityId", entity(bp, id, tier = "x")).status)
            cycle(key)
            assertEquals(2, TestConformance.records(key).size, "one closed record and one open one")
            assertEquals(1, TestConformance.openRecordCount(key))
            val page = rows()
            assertEquals(1, page.getValue("total").jsonPrimitive.int, "the closed record is history, not a second row")
            assertEquals(listOf(key), page.getValue("items").jsonArray.map { it.jsonObject.getValue("key").jsonPrimitive.content })
            assertEquals(1, recordCount())
            assertEquals(
                1,
                reader.get("/api/v1/conformance/rules/$key/records").json().getValue("total").jsonPrimitive.int,
            )
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `while disabled malformed query input still gets the typed 404, a malformed path segment its 400`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cf-routes-off-bad", UserRole.USER)
        listOf(
            "/api/v1/conformance/rules?pageSize=0",
            "/api/v1/conformance/rules?sort=document",
            "/api/v1/conformance/rules/ADR-0001/records?status=CLOSED",
            "/api/v1/conformance/rules/nope/summary",
            "/api/v1/entities/1/conformance?sort=x",
        ).forEach { path ->
            val response = client.get(path)
            assertEquals(HttpStatusCode.NotFound, response.status, path)
            assertEquals("Conformance is not enabled", response.body<ProblemDetail>().detail, path)
        }
        // The `{id}` path parameter is decoded before the route runs, so it is the one input that outranks the flag.
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/entities/-1/conformance").status)
    }

    @Test
    fun `an entity with no records answers an empty page, not a 404`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-routes-none", UserRole.ADMIN)
        val bp = unique("bp-cf-none")
        val id = unique("ent-cf-none")
        try {
            admin.postJson("/api/v1/blueprints", blueprint(bp))
            val entityId = admin.postJson("/api/v1/entities", entity(bp, id)).body<EntityResponse>().id
            val page = admin.get("/api/v1/entities/$entityId/conformance").json()
            assertEquals(0, page.getValue("total").jsonPrimitive.int)
            assertEquals(0, page.getValue("items").jsonArray.size)
            assertEquals(JsonPrimitive(1), page["page"])
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }
}
