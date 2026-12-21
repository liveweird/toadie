package ch.nokillswit

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.conformance.ConformanceRulePush
import ch.nokillswit.conformance.ScopePreviewRequest
import ch.nokillswit.conformance.sanitizeRulePush
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entityquery.EntityQueryCheckRequest
import ch.nokillswit.entityquery.EntityQueryCheckResponse
import ch.nokillswit.entityquery.QueryDiagnosticCodes
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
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
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * T-CR-14 (2.90.0, CONTRACT.md 6.3 and 6.4): an `ACTIVE` rule's `scope.query` carries none of the 14 characters of `hasBidiControl`
 * RAW (the Bidi_Control set plus U+2028 and U+2029) — a `400` with the default problem type, before the stale-revision check, nothing
 * stored. A closing push is not judged, the escaped form stays legal, a stored rule is never re-judged, and the scope PREVIEW answers a
 * query with one as a single `SYNTAX` diagnostic at the first such character. People's entity queries are untouched.
 */
class ConformanceScopeBidiTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private val bidiControls: List<Char> =
        listOf('\u061C', '\u200E', '\u200F', '\u2028', '\u2029') + ('\u202A'..'\u202E') + ('\u2066'..'\u2069')

    private val key = "ADR-0042"

    /** The three places a raw character can hide in a query: a comment, a string literal, a backtick name. */
    private fun placements(c: Char) = mapOf(
        "comment" to "MATCH (s) RETURN s // see${c}note",
        "string" to "MATCH (s) WHERE s.x = 'a${c}b' RETURN s",
        "backtick name" to "MATCH (s:`bp${c}x`) RETURN s",
    )

    private suspend fun pusher(): UInt = TestUsers.seed(uniqueEmail("cf-bidi-by"), "pw")

    private fun body(key: String, revision: Long, query: String, status: String = "ACTIVE", deleted: Boolean = false): String =
        Json.encodeToString(
            ConformanceRulePush.serializer(),
            conformanceRule(key, revision, query, status = status, deleted = deleted),
        )

    private suspend fun HttpClient.putRule(key: String, apiKey: String, body: String): HttpResponse =
        put("/integration/conformance/v1/rules/$key") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $apiKey")
            setBody(body)
        }

    private suspend fun HttpClient.preview(apiKey: String, query: String): HttpResponse =
        post("/integration/conformance/v1/scope/preview") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $apiKey")
            setBody(Json.encodeToString(ScopePreviewRequest.serializer(), ScopePreviewRequest(query)))
        }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun JsonObject.onlyDiagnostic(): JsonObject = getValue("diagnostics").jsonArray.single().jsonObject

    /** A diagnostic's `[line, column, endLine, endColumn]`. */
    private fun JsonObject.position() = listOf("line", "column", "endLine", "endColumn").map { getValue(it).jsonPrimitive.int }

    @Test
    fun `every one of the 14 characters, in a comment, a string and a backtick name, refuses an ACTIVE push and no other status`() {
        assertEquals(14, bidiControls.size)
        bidiControls.forEach { c ->
            placements(c).forEach { (place, query) ->
                val refused = assertFailsWith<BadRequestException>("U+%04X in a $place".format(c.code)) {
                    sanitizeRulePush(key, conformanceRule(key, query = query))
                }
                assertEquals("scope.query must not contain bidirectional control characters", refused.message)
                // The message never echoes the query or the character.
                assertFalse(c.toString() in refused.message.orEmpty())
                // A closing push of any status, deleted included, is not judged.
                listOf("WITHDRAWN", "EXPIRED", "SUPERSEDED").forEach { status ->
                    assertEquals(query, sanitizeRulePush(key, conformanceRule(key, query = query, status = status)).scope.query)
                }
                val deleted = conformanceRule(key, query = query, status = "WITHDRAWN", deleted = true)
                assertEquals(query, sanitizeRulePush(key, deleted).scope.query)
            }
        }
        // The escaped form is text a reviewer can see: legal, and so is a query with no such character.
        val escaped = "MATCH (s) WHERE s.x = '\\u200E' RETURN s"
        assertEquals(escaped, sanitizeRulePush(key, conformanceRule(key, query = escaped)).scope.query)
    }

    @Test
    fun `over the route a raw character is a default-type 400 that stores nothing, before the stale check, a closing push still lands`() =
        testApplication {
            runner.start(this)
            val (clientId, apiKey, _) = mintScopedKey(IntegrationScope.RULES)
            val client = jsonClient()
            val rule = uniqueRuleKey()
            val clean = "MATCH (s) RETURN s"
            try {
                bidiControls.forEachIndexed { index, c ->
                    val query = placements(c).values.toList()[index % 3]
                    val response = client.putRule(rule, apiKey, body(rule, 1, query))
                    assertEquals(HttpStatusCode.BadRequest, response.status, "U+%04X".format(c.code))
                    val problem = response.body<ProblemDetail>()
                    assertEquals("about:blank", problem.type, "the default problem type, not a SCOPE_INVALID")
                    assertEquals(
                        "scope.query must not contain bidirectional control characters",
                        problem.detail,
                        "U+%04X: the exact detail, with no query text and no character".format(c.code),
                    )
                    assertNull(TestConformance.ruleId(rule), "nothing is stored")
                }

                // The same revision as the stored one: the 400 still wins over the unchanged answer (the resync included).
                assertEquals(HttpStatusCode.OK, client.putRule(rule, apiKey, body(rule, 5, clean)).status)
                val resync = client.putRule(rule, apiKey, body(rule, 5, "MATCH (s) RETURN s // a\u202Eb"))
                assertEquals(HttpStatusCode.BadRequest, resync.status)
                assertEquals("about:blank", resync.body<ProblemDetail>().type)
                val older = client.putRule(rule, apiKey, body(rule, 2, "MATCH (s) RETURN s // a\u2028b"))
                assertEquals(HttpStatusCode.BadRequest, older.status, "a stale revision is not told apart from a bad one")
                assertEquals(clean, TestConformance.service().readRule(rule)?.scope?.query)

                // A closing push carries the character through: any other status, and the soft delete.
                val closing = "MATCH (s) RETURN s // a\u202Eb"
                assertEquals(HttpStatusCode.OK, client.putRule(rule, apiKey, body(rule, 6, closing, status = "WITHDRAWN")).status)
                assertEquals(closing, TestConformance.service().readRule(rule)?.scope?.query)
                assertEquals(
                    HttpStatusCode.OK,
                    client.putRule(rule, apiKey, body(rule, 7, closing, status = "WITHDRAWN", deleted = true)).status,
                )
                assertEquals(true, TestConformance.service().readRule(rule)?.deleted)
                // ...but re-activating it with that query is refused, and the escaped form is accepted.
                assertEquals(HttpStatusCode.BadRequest, client.putRule(rule, apiKey, body(rule, 8, closing)).status)
                val escaped = "MATCH (s) WHERE s.x = '\\u200E' RETURN s"
                assertEquals(HttpStatusCode.OK, client.putRule(rule, apiKey, body(rule, 9, escaped)).status)
                assertEquals(escaped, TestConformance.service().readRule(rule)?.scope?.query)
            } finally {
                TestConformance.purge(rule)
                TestIntegrationClients.service.revoke(clientId)
            }
        }

    @Test
    fun `a stored rule that carries the character is not re-judged, the reconciler still evaluates it`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-bidi-stored", UserRole.ADMIN)
        val bp = unique("bp-cf-bidi")
        val name = unique("ent-bidi")
        val rule = uniqueRuleKey()
        val service = TestConformance.service()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.postJson("/api/v1/entities", runnerEntity(bp, name)).body<EntityResponse>()
            val query = "MATCH (s:`$bp`) RETURN s"
            service.pushRule(rule, conformanceRule(rule, query = query), pusher())
            // A rule stored before 2.90.0 may hold one: written under the service's feet, as the rows of an older release are.
            val stored = "$query // legacy\u202Enote"
            suspendTransaction(sharedDatabaseForTests()) {
                val table = ch.nokillswit.conformance.ConformanceService.Rules
                table.update({ table.key eq rule }) { it[scopeQuery] = stored }
            }
            runner.cycle(rule)
            assertEquals(1, TestConformance.openRecordCount(rule), "the stored query is still evaluated")
            assertNull(service.readRule(rule)?.scopeHealth, "and is not SCOPE_INVALID")
        } finally {
            TestConformance.purge(rule)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the preview answers one SYNTAX diagnostic at the first raw character, never repeating it, and ordinary previews still run`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-bidi-preview", UserRole.ADMIN)
            val (clientId, apiKey, _) = mintScopedKey(IntegrationScope.RULES)
            val client = jsonClient()
            val bp = unique("bp-cf-bidip")
            val name = unique("ent-bidip")
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                admin.postJson("/api/v1/entities", runnerEntity(bp, name))
                bidiControls.forEach { c ->
                    // Line 2, column 15: "WHERE s.x = 'a" is fourteen characters; the character is the fifteenth.
                    val response = client.preview(apiKey, "MATCH (s:`$bp`)\nWHERE s.x = 'a${c}b'\nRETURN s")
                    assertEquals(HttpStatusCode.OK, response.status, "U+%04X".format(c.code))
                    val json = response.json()
                    val diagnostic = json.getValue("diagnostics").jsonArray.single().jsonObject
                    assertEquals(QueryDiagnosticCodes.SYNTAX, diagnostic.getValue("code").jsonPrimitive.content)
                    assertEquals(listOf(2, 15, 2, 16), diagnostic.position())
                    assertFalse(c.toString() in diagnostic.getValue("message").jsonPrimitive.content, "the message omits the character")
                    assertEquals(0, json.getValue("total").jsonPrimitive.int)
                    assertEquals(JsonArray(emptyList()), json.getValue("sample"))
                    assertEquals(JsonArray(emptyList()), json.getValue("byBlueprint"))
                }
                // The FIRST character wins, in the lexer's own convention: only a line feed starts a new line (U+2028 and U+2029 do not).
                val first = client.preview(apiKey, "MATCH (s)\u2028\nRETURN s // \u202E").json().onlyDiagnostic()
                assertEquals(listOf(1, 10, 1, 11), first.position())
                val later = client.preview(apiKey, "MATCH (s)\n\n  RETURN s // \u061C").json().onlyDiagnostic()
                assertEquals(listOf(3, 15, 3, 16), later.position())

                // An ordinary query is evaluated as before (the escaped form included).
                val ordinary = client.preview(apiKey, "MATCH (s:`$bp`) RETURN s").json()
                assertEquals(1, ordinary.getValue("total").jsonPrimitive.int)
                assertEquals(JsonArray(emptyList()), ordinary.getValue("diagnostics"))
                val escaped = client.preview(apiKey, "MATCH (s:`$bp`) WHERE s.repository = '\\u200E' RETURN s").json()
                assertEquals(0, escaped.getValue("total").jsonPrimitive.int)
                assertEquals(JsonArray(emptyList()), escaped.getValue("diagnostics"))

                // A person's own entity query keeps accepting what it accepted: the check says nothing about the comment.
                val check = admin.postJson(
                    "/api/v1/entities/query/check",
                    EntityQueryCheckRequest("MATCH (s:`$bp`) RETURN s // a\u202Eb"),
                )
                assertEquals(HttpStatusCode.OK, check.status)
                assertEquals(emptyList(), check.body<EntityQueryCheckResponse>().diagnostics)
            } finally {
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(clientId)
            }
        }

    @Test
    fun `the preview refusal takes no permit and no ledger room, so contention cannot turn it into a 429`() = testApplication {
        usePostgresTestcontainer()
        val ledger = ReadLedger()
        val tuned = TestEntities.tunedService(readLedger = ledger, queryPermits = 1)
        assertTrue(tuned.querySlots.tryAcquire(), "hold the only permit")
        try {
            val service = TestConformance.service(tuned)
            val refused = service.previewScope(ScopePreviewRequest("MATCH (s) RETURN s // a\u202Eb"))
            assertEquals(QueryDiagnosticCodes.SYNTAX, refused.diagnostics.single().code)
            assertEquals(0, refused.total)
            assertEquals(0L, ledger.peak, "no ledger reservation was opened")
            // The same query without the character is the ordinary contention 429: the guard sits in front of the permit.
            assertFailsWith<TooManyRequestsException> { service.previewScope(ScopePreviewRequest("MATCH (s) RETURN s")) }
        } finally {
            tuned.querySlots.release()
        }
    }
}
