package ch.nokillswit

import ch.nokillswit.conformance.ScopePreviewRequest
import ch.nokillswit.entities.EntityGraph
import ch.nokillswit.entities.evaluateScope
import ch.nokillswit.entities.requireValidEntityQuery
import ch.nokillswit.entities.withScopeWorkspace
import ch.nokillswit.entityquery.QueryDiagnosticCodes
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.server.testing.testApplication
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A conformance SCOPE query may not read `$rules` or `$violations` (2.42.0, `.claude/docs/conformance.md` "Query metas"): a scope
 * must not depend on conformance. Refused in three layers, proven here: (1) the validator's `QueryUse.SCOPE`, (2) the three call
 * sites that validate a scope — the push stores the rule `SCOPE_INVALID` and keeps its membership (never a `400`), the preview
 * answers the diagnostic in its `200`, the reconciler marks `SCOPE_INVALID` — and (3) `evaluateScope` itself, plus a source pin
 * that no call site validates a scope without `QueryUse.SCOPE`.
 */
class ConformanceScopeMetasTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun q(text: String) = text.replace('#', '$')

    @Test
    fun `a scope reading a meta is stored SCOPE_INVALID by the push, answered by the preview and marked by the reconciler`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-sm-admin", UserRole.ADMIN)
            val by = TestUsers.seed(uniqueEmail("cf-sm-by"), "pw")
            val bp = unique("bp-cf-sm")
            val name = unique("ent-cf-sm")
            val key = uniqueRuleKey()
            val service = TestConformance.service()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                admin.postJson("/api/v1/entities", runnerEntity(bp, name))
                service.pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s"), by)
                runner.cycle(key)
                assertEquals(1, TestConformance.openRecordCount(key))

                // Site 1, the push: stored (never a 400), SCOPE_INVALID, the open record kept.
                for ((revision, meta) in listOf(2L to "rules", 3L to "violations")) {
                    val scope = q("MATCH (s:`$bp`) WHERE s.#$meta = [] RETURN s")
                    val pushed = service.pushRule(key, conformanceRule(key, revision, query = scope), by)
                    assertTrue(pushed.applied)
                    assertEquals("SCOPE_INVALID", pushed.scopeHealth)
                    assertEquals(scope, service.readRule(key)?.scope?.query, "the query is stored as pushed")
                    assertEquals(1, TestConformance.openRecordCount(key), "an invalid scope never empties the membership")
                }

                // Site 3, the reconciler: with the push's health cleared by hand, one cycle marks it again and keeps the record.
                TestConformance.setScopeHealth(key, null)
                runner.cycle(key)
                assertEquals("SCOPE_INVALID", service.readRule(key)?.scopeHealth)
                assertEquals(1, TestConformance.openRecordCount(key))

                // Site 2, the preview: a 200 with the diagnostic, positioned on the operand, and zero counts.
                val preview = service.previewScope(ScopePreviewRequest(q("MATCH (s:`$bp`)\nWHERE 'ADR-0001' IN s.#rules\nRETURN s")))
                val diagnostic = preview.diagnostics.single()
                assertEquals(QueryDiagnosticCodes.UNSUPPORTED, diagnostic.code)
                assertEquals(2, diagnostic.line)
                assertEquals(0, preview.total)
                // The very same text is an ordinary query elsewhere: the graph accepts it.
                assertEquals(0, admin.graphSize(q("MATCH (s:`$bp`) WHERE 'ADR-0001' IN s.#rules RETURN s")))
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
            }
        }

    private suspend fun HttpClient.graphSize(query: String): Int =
        get("/api/v1/entities/graph?query=${URLEncoder.encode(query, "UTF-8").replace("+", "%20")}").body<EntityGraph>().nodes.size

    @Test
    fun `evaluateScope itself refuses a query that reads a meta - the third layer`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-sm-eval", UserRole.ADMIN)
        val bp = unique("bp-cf-sm-eval")
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val service = TestEntities.service
            val failure = assertFailsWith<IllegalArgumentException> {
                service.withScopeWorkspace { workspace ->
                    // Validated as an ordinary READ, so only the evaluator's own guard stands between the query and silent `[]` facts.
                    val (query, slots) = requireValidEntityQuery(q("MATCH (s:`$bp`) WHERE s.#rules = [] RETURN s"), workspace.schema)
                    service.evaluateScope(workspace, query, slots, null)
                }
            }
            assertNotNull(failure.message)
            assertTrue("\$rules" in failure.message.orEmpty())
        } finally {
            TestBlueprints.remove(bp)
        }
    }

    // -- The source pin: no call site validates a scope without QueryUse.SCOPE ---------------------------------------------------

    private val root = Path.of("src/main/kotlin")

    private val names = "requireValidEntityQuery|validateEntityQuery|validateAndBind|checkQuery"
    private val validating = Regex("""\b(?:$names)\s*\(""")
    private val declaration = Regex("""\bfun\s+(?:[\w<>?]+\.)?(?:$names)\s*\(""")

    private fun withoutComments(source: String): String = source
        .replace(Regex("""(?m)^\s*/\*[\s\S]*?\*/"""), " ")
        .replace(Regex("""(?m)(?:^|\s)//.*$"""), " ")

    /** Every call of a validating function in [source], comments stripped, as its text to the closing parenthesis (no declarations). */
    private fun validatingCalls(source: String): List<String> {
        val code = withoutComments(source).replace(Regex("""\s+"""), " ").replace(declaration, " ( ")
        return validating.findAll(code).map { match ->
            var depth = 1
            var end = match.range.last + 1
            while (end < code.length && depth > 0) {
                when (code[end]) {
                    '(' -> depth++
                    ')' -> depth--
                }
                end++
            }
            code.substring(match.range.first, end)
        }.toList()
    }

    /** The calls of [validatingCalls] that do not pass `QueryUse.SCOPE` as an argument. */
    private fun unscopedCalls(source: String): List<String> = validatingCalls(source).filterNot { "QueryUse.SCOPE" in it }

    @Test
    fun `no conformance call site and not the scope read validates a query without QueryUse SCOPE`() {
        val files = Files.list(root.resolve("conformance")).use { stream -> stream.filter { it.toString().endsWith(".kt") }.toList() } +
            listOf(root.resolve("entities/EntityScopeRead.kt"))
        val offenders = files.flatMap { path -> unscopedCalls(path.toFile().readText()).map { "${path.fileName}: $it" } }
        assertEquals(emptyList(), offenders, "a scope is validated with QueryUse.SCOPE — see QueryValidator's conformance meta refusal")
        // The pin sees the three real sites, by CALL SHAPE (comments stripped: a sentence naming QueryUse.SCOPE proves nothing).
        mapOf(
            "conformance/ConformanceService.kt" to "checkQuery",
            "conformance/ConformanceReconciler.kt" to "requireValidEntityQuery",
            "entities/EntityScopeRead.kt" to "requireValidEntityQuery",
        ).forEach { (file, function) ->
            val calls = validatingCalls(root.resolve(file).toFile().readText())
            val scoped = calls.filter { it.startsWith("$function(") && "QueryUse.SCOPE" in it }
            assertTrue(scoped.isNotEmpty(), "$file calls $function(…, QueryUse.SCOPE)")
        }
    }

    @Test
    fun `the scanner sees an unscoped call, a call split across lines and ignores declarations and prose`() {
        assertEquals(1, unscopedCalls("val x = entities.checkQuery(rule.scope.query)").size)
        assertEquals(1, unscopedCalls("requireValidEntityQuery(\n    head.scopeQuery,\n    workspace.schema,\n)").size)
        assertEquals(0, unscopedCalls("entities.checkQuery(rule.scope.query, QueryUse.SCOPE)").size)
        assertEquals(0, unscopedCalls("requireValidEntityQuery(text, schema,\n  QueryUse.SCOPE)").size)
        assertEquals(0, unscopedCalls("internal fun requireValidEntityQuery(text: String, use: QueryUse = QueryUse.READ)").size)
        assertEquals(0, unscopedCalls("suspend fun EntityService.checkQuery(text: String)").size)
        assertEquals(0, unscopedCalls("// checkQuery(x) is described here\n/**\n * validateAndBind(q, s)\n */\nval y = 1").size)
        // A comment that merely names the constant is not a call shape.
        assertEquals(0, validatingCalls("// uses QueryUse.SCOPE\nval y = 1").size)
        assertEquals(1, unscopedCalls("checkQuery(text) // QueryUse.SCOPE").size)
    }
}
