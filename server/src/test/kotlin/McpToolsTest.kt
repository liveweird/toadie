package ch.nokillswit

import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.blueprints.BlueprintServiceKey
import ch.nokillswit.entities.EntityBulkChangeResponse
import ch.nokillswit.entities.EntityBulkResult
import ch.nokillswit.entities.EntityBulkStatus
import ch.nokillswit.entities.EntityFinding
import ch.nokillswit.entities.EntityInvalidException
import ch.nokillswit.entities.EntityReferencedException
import ch.nokillswit.entities.EntityServiceKey
import ch.nokillswit.infra.paging.inMemoryPage
import ch.nokillswit.integration.IntegrationClientPrincipal
import ch.nokillswit.integration.IntegrationLimits
import ch.nokillswit.integration.IntegrationRetainedLedger
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.IntegrationServices
import ch.nokillswit.integration.McpCallNotes
import ch.nokillswit.integration.McpToolContext
import ch.nokillswit.integration.bulkChangeTruncatedJson
import ch.nokillswit.integration.argBool
import ch.nokillswit.integration.argJson
import ch.nokillswit.integration.argInt
import ch.nokillswit.integration.argObject
import ch.nokillswit.integration.argObjects
import ch.nokillswit.integration.argString
import ch.nokillswit.integration.guarded
import ch.nokillswit.integration.mcpPageRequest
import ch.nokillswit.integration.requireBool
import ch.nokillswit.integration.requireObject
import ch.nokillswit.integration.requireString
import ch.nokillswit.integration.stringProp
import ch.nokillswit.integration.toolResult
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.testApplication
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The MCP tool plumbing (`integration/McpTools.kt`, `McpSchemas.kt`) below the route: the
 * argument decoders' every refusal, the in-memory pager's edges, and `guarded`'s exception →
 * tool-result table. `IntegrationMcpTest` drives the happy paths over the wire; this file pins the
 * branches a well-behaved client never exercises.
 */
class McpToolsTest {
    private fun request(vararg args: Pair<String, Any?>): CallToolRequest = CallToolRequest(
        CallToolRequestParams(
            name = "t",
            arguments = buildJsonObject {
                args.forEach { (k, v) ->
                    when (v) {
                        null -> put(k, JsonPrimitive(null as String?))
                        is String -> put(k, v)
                        is Int -> put(k, v)
                        is Boolean -> put(k, v)
                        is JsonObject -> put(k, v)
                        is JsonArray -> put(k, v)
                        else -> error("unsupported fixture value $v")
                    }
                }
            },
        ),
    )

    private fun noArgs() = CallToolRequest(CallToolRequestParams(name = "t", arguments = null))

    private fun badRequest(block: () -> Any?): String = assertFailsWith<BadRequestException> { block() }.message!!

    @Test
    fun `argString accepts strings and refuses everything else`() {
        assertEquals("x", request("a" to "x").argString("a"))
        assertNull(noArgs().argString("a"))
        assertNull(request("b" to "x").argString("a"))
        assertEquals("a is required", badRequest { request("b" to "x").argString("a", required = true) })
        assertEquals("a must be a string", badRequest { request("a" to 1).argString("a") })
        assertEquals("a must be a string", badRequest { request("a" to buildJsonObject {}).argString("a") })
        assertEquals("x", request("a" to "x").requireString("a"))
        assertEquals("a is required", badRequest { noArgs().requireString("a") })
    }

    @Test
    fun `argInt defaults, parses, and bounds`() {
        assertEquals(7, request().argInt("n", default = 7, min = 1, max = 10))
        assertEquals(3, request("n" to 3).argInt("n", default = 7, min = 1, max = 10))
        assertEquals(3, request("n" to "3").argInt("n", default = 7, min = 1, max = 10))
        assertEquals("n must be an integer", badRequest { request("n" to "three").argInt("n", 7, 1, 10) })
        assertEquals("n must be an integer", badRequest { request("n" to buildJsonObject {}).argInt("n", 7, 1, 10) })
        assertEquals("n must be between 1 and 10", badRequest { request("n" to 0).argInt("n", 7, 1, 10) })
        assertEquals("n must be between 1 and 10", badRequest { request("n" to 11).argInt("n", 7, 1, 10) })
    }

    @Test
    fun `requireBool has no default and an argJson null is absent`() {
        assertEquals(true, request("d" to true).requireBool("d"))
        assertEquals(false, request("d" to false).requireBool("d"))
        assertEquals("d is required", badRequest { request().requireBool("d") })
        assertEquals("d is required", badRequest { noArgs().requireBool("d") })
        assertEquals("d must be a boolean", badRequest { request("d" to "maybe").requireBool("d") })
        // a JSON boolean only: the STRING "false"/"true" is no boolean (argBool stays lenient for the optional flags)
        assertEquals("d must be a boolean", badRequest { request("d" to "false").requireBool("d") })
        assertEquals("d must be a boolean", badRequest { request("d" to "true").requireBool("d") })
        assertEquals("d must be a boolean", badRequest { request("d" to null).requireBool("d") })
        assertEquals("d must be a boolean", badRequest { request("d" to 1).requireBool("d") })
        // a bulk change's `value`: any JSON as sent, an explicit null counts as absent
        assertEquals(JsonPrimitive(1), request("v" to 1).argJson("v"))
        assertEquals(JsonPrimitive("x"), request("v" to "x").argJson("v"))
        assertEquals(buildJsonObject { put("a", 1) }, request("v" to buildJsonObject { put("a", 1) }).argJson("v"))
        assertNull(request().argJson("v"))
        assertNull(noArgs().argJson("v"))
        val explicitNull = buildJsonObject { put("v", kotlinx.serialization.json.JsonNull) }
        assertNull(CallToolRequest(CallToolRequestParams(name = "t", arguments = explicitNull)).argJson("v"))
    }

    @Test
    fun `argBool defaults and refuses non-booleans`() {
        assertEquals(false, request().argBool("b"))
        assertEquals(true, request().argBool("b", default = true))
        assertEquals(true, request("b" to true).argBool("b"))
        assertEquals(false, request("b" to "false").argBool("b"))
        assertEquals("b must be a boolean", badRequest { request("b" to "yes").argBool("b") })
        assertEquals("b must be a boolean", badRequest { request("b" to 1).argBool("b") })
        assertEquals("b must be a boolean", badRequest { request("b" to buildJsonObject {}).argBool("b") })
    }

    @Test
    fun `argObject and argObjects refuse wrong shapes and sizes`() {
        val obj = buildJsonObject { put("k", "v") }
        assertEquals(obj, request("o" to obj).argObject("o"))
        assertNull(request().argObject("o"))
        assertEquals("o is required", badRequest { request().argObject("o", required = true) })
        assertEquals("o must be an object", badRequest { request("o" to "s").argObject("o") })
        assertEquals("o must be an object", badRequest { request("o" to JsonArray(emptyList())).argObject("o") })
        assertEquals(obj, request("o" to obj).requireObject("o"))
        assertEquals("o is required", badRequest { noArgs().requireObject("o") })

        val docs = JsonArray(listOf(obj, obj))
        assertEquals(2, request("d" to docs).argObjects("d", 1, 5).size)
        assertEquals("d is required", badRequest { request().argObjects("d", 1, 5) })
        assertEquals("d must be an array", badRequest { request("d" to obj).argObjects("d", 1, 5) })
        assertEquals("d must contain between 1 and 5 items", badRequest { request("d" to JsonArray(emptyList())).argObjects("d", 1, 5) })
        assertEquals("d must contain between 1 and 1 items", badRequest { request("d" to docs).argObjects("d", 1, 1) })
        assertEquals("d items must be objects", badRequest { request("d" to JsonArray(listOf(JsonPrimitive("s")))).argObjects("d", 1, 5) })
    }

    @Test
    fun `page request and in-memory pager honour bounds and edges`() {
        val defaults = request().mcpPageRequest(emptyList())
        assertEquals(1, defaults.page)
        assertEquals(20, defaults.pageSize)
        assertEquals(2, request("page" to 2, "pageSize" to 5).mcpPageRequest(emptyList()).page)
        assertTrue(badRequest { request("pageSize" to 101).mcpPageRequest(emptyList()) }.startsWith("pageSize must be between"))
        assertTrue(badRequest { request("page" to 0).mcpPageRequest(emptyList()) }.startsWith("page must be between"))

        val items = (1..5).toList()
        assertEquals(listOf(1, 2) to 5L, inMemoryPage(items, page = 1, pageSize = 2))
        assertEquals(listOf(5) to 5L, inMemoryPage(items, page = 3, pageSize = 2))
        assertEquals(emptyList<Int>() to 5L, inMemoryPage(items, page = 4, pageSize = 2))
        assertEquals(emptyList<Int>() to 0L, inMemoryPage(emptyList<Int>(), page = 1, pageSize = 2))
    }

    @Test
    fun `stringProp carries an enum only when given one`() {
        assertNull(stringProp("d")["enum"])
        assertEquals(listOf("a", "b"), stringProp("d", listOf("a", "b"))["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    private fun code(result: CallToolResult): String = result.structuredContent!!["code"]!!.jsonPrimitive.content

    @Test
    fun `a cancelled tool call still audits integration mcp_call ok false exactly once and rethrows`() = testApplication {
        usePostgresTestcontainer()
        val services = IntegrationServices(application.attributes[BlueprintServiceKey], application.attributes[EntityServiceKey])
        val principal = IntegrationClientPrincipal(clientId = 1u, name = "t", scope = IntegrationScope.WRITE, serviceUserId = null)
        withAuditCapture { capture ->
            IntegrationRetainedLedger().open().use { retained ->
                val context = McpToolContext(principal, services, retained)
                assertFailsWith<CancellationException> {
                    context.guarded("cancelled_tool") { throw CancellationException("deadline") }
                }
                val calls = capture.events.filter { it.message == "integration.mcp_call" }
                val event = calls.single()
                assertTrue(event.hasKeyValue("tool", "cancelled_tool"))
                assertTrue(event.hasKeyValue("ok", false))
                // The request lock was released by the cancelled call: the same context still serves.
                val next = context.guarded("after_cancel") { toolResult(buildJsonObject { put("k", "v") }) }
                assertTrue(next.isError != true)
            }
        }
    }

    @Test
    fun `guarded maps every domain failure to a structured tool error and rethrows cancellation`() = testApplication {
        usePostgresTestcontainer()
        val services = IntegrationServices(application.attributes[BlueprintServiceKey], application.attributes[EntityServiceKey])
        val principal = IntegrationClientPrincipal(clientId = 1u, name = "t", scope = IntegrationScope.WRITE, serviceUserId = null)
        val capture = LogCapture("ch.nokillswit.audit")
        try {
            IntegrationRetainedLedger().open().use { retained ->
                val context = McpToolContext(principal, services, retained)
                val ok = context.guarded("t") { toolResult(buildJsonObject { put("k", "v") }) }
                assertEquals(null, ok.isError)
                assertEquals("v", ok.structuredContent!!["k"]!!.jsonPrimitive.content)

                val invalid = context.guarded("t") { throw EntityInvalidException(listOf(EntityFinding("X", "f", "m"))) }
                assertEquals("INVALID", code(invalid))
                assertEquals("X", invalid.structuredContent!!["findings"]!!.jsonArray.single().jsonObject["code"]!!.jsonPrimitive.content)

                val referenced = context.guarded("t") { throw EntityReferencedException("bp/e", listOf("bp2/r")) }
                assertEquals("CONFLICT", code(referenced))
                assertEquals("bp2/r", referenced.structuredContent!!["referrers"]!!.jsonArray.single().jsonPrimitive.content)

                assertEquals("BAD_REQUEST", code(context.guarded("t") { throw BadRequestException("bad") }))
                assertEquals("NOT_FOUND", code(context.guarded("t") { throw NotFoundException("gone") }))
                assertEquals("BUDGET_EXCEEDED", code(context.guarded("t") { throw TooManyRequestsException("busy") }))
                assertEquals("INTERNAL", code(context.guarded("t") { throw IllegalStateException("boom") }))
                assertEquals("TIMEOUT", code(context.guarded("t") { withTimeout(1) { delay(10_000); toolResult(buildJsonObject {}) } }))
                assertFailsWith<CancellationException> { context.guarded("t") { throw CancellationException("caller went away") } }

                val huge = buildJsonObject { put("blob", "x".repeat(4 * 1024 * 1024 + 1)) }
                assertEquals("BUDGET_EXCEEDED", code(context.guarded("t") { toolResult(huge) }))
            }
            IntegrationRetainedLedger(capacity = 1).open().use { tiny ->
                val context = McpToolContext(principal, services, tiny)
                assertEquals("BUDGET_EXCEEDED", code(context.guarded("t") { toolResult(buildJsonObject { put("k", "v".repeat(64)) }) }))
            }
            val calls = capture.events.filter { it.message == "integration.mcp_call" }
            assertTrue(calls.any { it.hasKeyValue("ok", true) } && calls.any { it.hasKeyValue("ok", false) })
            assertTrue(calls.all { it.hasKeyValue("tool", "t") })
        } finally {
            capture.detach()
        }
    }

    @Test
    fun `a committed write's fallback answers instead of BUDGET_EXCEEDED, and the call notes ride the mcp_call line`() = testApplication {
        usePostgresTestcontainer()
        val services = IntegrationServices(application.attributes[BlueprintServiceKey], application.attributes[EntityServiceKey])
        val principal = IntegrationClientPrincipal(clientId = 1u, name = "t", scope = IntegrationScope.WRITE, serviceUserId = null)
        val capture = LogCapture("ch.nokillswit.audit")
        try {
            val response = EntityBulkChangeResponse(
                bulkId = "run-1",
                results = listOf(
                    EntityBulkResult(1u, status = EntityBulkStatus.UPDATED),
                    EntityBulkResult(2u, status = EntityBulkStatus.STALE),
                ),
            )
            val minimal = toolResult(bulkChangeTruncatedJson(response))
            assertEquals(setOf("bulkId", "summary", "truncated"), minimal.structuredContent!!.keys)
            assertEquals("run-1", minimal.structuredContent!!["bulkId"]!!.jsonPrimitive.content)
            assertEquals(true, minimal.structuredContent!!["truncated"]!!.jsonPrimitive.content.toBoolean())
            assertEquals(1, minimal.structuredContent!!["summary"]!!.jsonObject["UPDATED"]!!.jsonPrimitive.content.toInt())

            val huge = buildJsonObject { put("blob", "x".repeat(4 * 1024 * 1024 + 1)) }
            IntegrationRetainedLedger().open().use { retained ->
                val context = McpToolContext(principal, services, retained)
                // too large for the response: the fallback, a success; without one the old refusal
                val notes = McpCallNotes().apply { dryRun = false; fallback = minimal }
                val answered = context.guarded("t", write = true, notes) { toolResult(huge) }
                assertTrue(answered.isError != true)
                assertEquals("run-1", answered.structuredContent!!["bulkId"]!!.jsonPrimitive.content)
                assertEquals("BUDGET_EXCEEDED", code(context.guarded("t", write = true) { toolResult(huge) }))
            }
            // memory busy: the same fallback (uncharged), never a refusal for a committed write
            IntegrationRetainedLedger(capacity = 1).open().use { tiny ->
                val context = McpToolContext(principal, services, tiny)
                val notes = McpCallNotes().apply { dryRun = false; fallback = minimal }
                val answered = context.guarded("t", write = true, notes) { toolResult(buildJsonObject { put("k", "v".repeat(64)) }) }
                assertTrue(answered.isError != true)
                assertEquals("run-1", answered.structuredContent!!["bulkId"]!!.jsonPrimitive.content)
            }
            // a fitting result is returned as is, and `dryRun` rides the audit line only when the tool noted it
            IntegrationRetainedLedger().open().use { retained ->
                val context = McpToolContext(principal, services, retained)
                val notes = McpCallNotes().apply { dryRun = true }
                val fits = context.guarded("t", write = true, notes) { toolResult(buildJsonObject { put("k", "v") }) }
                assertEquals("v", fits.structuredContent!!["k"]!!.jsonPrimitive.content)
                context.guarded("plain", write = true) { toolResult(buildJsonObject { put("k", "v") }) }
            }
            val calls = capture.events.filter { it.message == "integration.mcp_call" }
            assertTrue(calls.any { it.hasKeyValue("tool", "t") && it.hasKeyValue("dryRun", true) })
            assertTrue(calls.any { it.hasKeyValue("tool", "t") && it.hasKeyValue("dryRun", false) })
            val plain = calls.single { it.hasKeyValue("tool", "plain") }
            assertTrue(plain.keyValuePairs.none { it.key == "dryRun" }, "a tool without the flag leaves the line unchanged")
        } finally {
            capture.detach()
        }
    }

    @Test
    fun `a read-scope principal is refused FORBIDDEN before a write tool's block runs`() = testApplication {
        usePostgresTestcontainer()
        val services = IntegrationServices(application.attributes[BlueprintServiceKey], application.attributes[EntityServiceKey])
        val principal = IntegrationClientPrincipal(clientId = 1u, name = "t", scope = IntegrationScope.READ, serviceUserId = null)
        val capture = LogCapture("ch.nokillswit.audit")
        try {
            IntegrationRetainedLedger().open().use { retained ->
                val context = McpToolContext(principal, services, retained)
                var ran = false
                val result = context.guarded("t", write = true) { ran = true; toolResult(buildJsonObject {}) }
                assertEquals("FORBIDDEN", code(result))
                assertTrue(ran.not(), "a scope-denied write tool must never run its block")
            }
            val denied = assertNotNull(capture.events.find { it.message == "integration.scope_denied" })
            assertTrue(denied.hasKeyValue("tool", "t"))
            assertTrue(capture.events.any { it.message == "integration.mcp_call" && it.hasKeyValue("ok", false) })
        } finally {
            capture.detach()
        }
    }

    @Test
    fun `the second call in one request draws from the per-client bucket, the first does not`() = testApplication {
        usePostgresTestcontainer()
        val services = IntegrationServices(application.attributes[BlueprintServiceKey], application.attributes[EntityServiceKey])
        val principal = IntegrationClientPrincipal(clientId = 1u, name = "t", scope = IntegrationScope.WRITE, serviceUserId = null)
        val limits = IntegrationLimits(requestsPerMinute = 1)
        // The request-level admission check (`requireRateAllowance`, `integration/Integration.kt`)
        // already draws the request's own token from this SAME bucket before any tool call runs —
        // simulate that here so the bucket is already exhausted when the SECOND tool call asks.
        assertTrue(limits.allow(principal.clientId))
        IntegrationRetainedLedger().open().use { retained ->
            val context = McpToolContext(principal, services, retained, limits)
            val first = context.guarded("t") { toolResult(buildJsonObject {}) }
            assertEquals(null, first.isError)
            val second = context.guarded("t") { toolResult(buildJsonObject {}) }
            assertEquals("RATE_LIMITED", code(second))
        }
    }

    /** A queued call can get the lock before its own cancellation arrives; the request is already over, so nothing may start. */
    @Test
    fun `a call whose request was cancelled never starts and leaves no audit event`() = testApplication {
        usePostgresTestcontainer()
        val services = IntegrationServices(application.attributes[BlueprintServiceKey], application.attributes[EntityServiceKey])
        val principal = IntegrationClientPrincipal(clientId = 1u, name = "t", scope = IntegrationScope.WRITE, serviceUserId = null)
        val capture = LogCapture("ch.nokillswit.audit")
        try {
            IntegrationRetainedLedger().open().use { retained ->
                val request = Job()
                val context = McpToolContext(principal, services, retained, request = request)
                assertEquals(null, context.guarded("before", write = true) { toolResult(buildJsonObject {}) }.isError)
                request.cancel()
                var ran = false
                assertFailsWith<CancellationException> {
                    context.guarded("after", write = true) { ran = true; toolResult(buildJsonObject {}) }
                }
                assertTrue(ran.not(), "a write must not start for a request that is over")
            }
            assertTrue(capture.events.any { it.hasKeyValue("tool", "before") })
            assertTrue(capture.events.none { it.hasKeyValue("tool", "after") }, "a call that never started leaves no event")
        } finally {
            capture.detach()
        }
    }

    /**
     * The request lock (M1): a JSON-RPC batch dispatches its calls concurrently on the SDK
     * transport, so `guarded` must run one call's block at a time per context. Deterministic, no
     * sleeps: both calls run on ONE serial dispatcher (`limitedParallelism(1)`), so after the
     * second call is launched a single `yield()` lets it run to its first suspension point — which
     * is the mutex while the first block still holds the latch, and would be the end of its whole
     * block if the lock did not exist. The latches then release the first and the order is read back.
     */
    @Test
    fun `two concurrent guarded calls on one context run strictly one after the other`() = testApplication {
        usePostgresTestcontainer()
        val services = IntegrationServices(application.attributes[BlueprintServiceKey], application.attributes[EntityServiceKey])
        val principal = IntegrationClientPrincipal(clientId = 1u, name = "t", scope = IntegrationScope.WRITE, serviceUserId = null)
        IntegrationRetainedLedger().open().use { retained ->
            val context = McpToolContext(principal, services, retained)
            val order = mutableListOf<String>()
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                val first = async {
                    context.guarded("first") {
                        order += "first-start"
                        firstEntered.complete(Unit)
                        releaseFirst.await()
                        order += "first-end"
                        toolResult(buildJsonObject {})
                    }
                }
                firstEntered.await()
                val second = async {
                    context.guarded("second") {
                        order += "second-start"
                        toolResult(buildJsonObject {})
                    }
                }
                yield() // the second call runs up to the request lock (or, without one, through its whole block)
                assertEquals(listOf("first-start"), order.toList(), "the second call must wait for the first to release the lock")
                releaseFirst.complete(Unit)
                assertEquals(null, first.await().isError)
                assertEquals(null, second.await().isError)
            }
            assertEquals(listOf("first-start", "first-end", "second-start"), order)
        }
    }
}
