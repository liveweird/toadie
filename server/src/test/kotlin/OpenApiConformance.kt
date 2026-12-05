package ch.nokillswit

import com.atlassian.oai.validator.OpenApiInteractionValidator
import com.atlassian.oai.validator.model.SimpleRequest
import com.atlassian.oai.validator.model.SimpleResponse
import com.atlassian.oai.validator.report.LevelResolver
import com.atlassian.oai.validator.report.SimpleValidationReportFormat
import com.atlassian.oai.validator.report.ValidationReport
import io.ktor.client.call.save
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.statement.bodyAsText
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.parser.OpenAPIV3Parser
import io.swagger.v3.parser.core.models.ParseOptions
import java.nio.file.Files
import java.nio.channels.FileChannel
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Runtime OpenAPI conformance: the [OpenApiConformance] client plugin (installed by
 * [toadieTestClientDefaults], i.e. in every `jsonClient()`/`authedClient()`) validates each
 * `/api/` interaction the test suite produces against `openapi/documentation.yaml` and fails the
 * exercising test on drift — undeclared endpoints/methods/status codes, response bodies that
 * don't match their declared schema, wrong content types.
 *
 * Scope decisions:
 *  - **Response side is fully validated.** Request-side validation is ignored except the two
 *    routing signals ([LevelResolver] below): a request hitting a path/method not in the spec is
 *    an error (catches undocumented endpoints), but deliberately malformed payloads and missing
 *    bearer tokens — which many tests send to assert 400/401 behavior — are not flagged. The
 *    error *responses* those probes provoke are still validated against `ProblemDetail`.
 *  - Non-`/api/` paths (`/openapi`, the SPA, GraphQL, MCP) are skipped, except the machine conformance
 *    surface `/integration/conformance/` (declared in the spec since 2.39.0, T-CR-1).
 *  - Mode switch: `-Dopenapi.conformance=fail|warn|off` (default `fail`; `warn` prints instead of
 *    throwing — for one-shot drift triage only).
 *
 * Known blind spots (documented, accepted):
 *  - Tests using `testApplication`'s default `client` (not the shared factories) bypass the plugin.
 *  - `autoHeadResponse` answers HEAD on GET routes but the spec declares no HEAD operations; no
 *    test sends HEAD today — one that does through a validated client will (correctly) trip
 *    `validation.request.operation.notAllowed`.
 *
 * The published OpenAPI 3.0.3 document is consumed verbatim by both the validator and the
 * frontend generator. Never relabel it for a tool: that would validate different nullability
 * semantics from the contract external consumers receive.
 */
object OpenApiSpec {
    /** The committed spec text, also used verbatim by the parser and validator. */
    val rawYaml: String by lazy {
        checkNotNull(OpenApiSpec::class.java.classLoader.getResource("openapi/documentation.yaml")) {
            "openapi/documentation.yaml not on the test classpath"
        }.readText()
    }

    /** Parsed swagger model — drives the coverage report and the static sanity tests. */
    val parsed: OpenAPI by lazy {
        val result = OpenAPIV3Parser().readContents(rawYaml, null, ParseOptions().apply { isResolve = true })
        checkNotNull(result.openAPI) { "spec failed to parse: ${result.messages}" }
    }

    val validator: OpenApiInteractionValidator by lazy {
        OpenApiInteractionValidator.createForInlineApiSpecification(rawYaml)
            .withLevelResolver(
                LevelResolver.create()
                    // Ignore request-side validation (payload/parameter/security) — tests probe
                    // error paths with deliberately invalid requests...
                    .withLevel("validation.request", ValidationReport.Level.IGNORE)
                    // ...but an /api/ request outside the spec is exactly the drift we hunt.
                    .withLevel("validation.request.path.missing", ValidationReport.Level.ERROR)
                    .withLevel("validation.request.operation.notAllowed", ValidationReport.Level.ERROR)
                    .withLevel("validation.response", ValidationReport.Level.ERROR)
                    .build()
            )
            // Whitelist deliberately absent: fix drift in the spec or the code, don't suppress it.
            // If an entry ever becomes unavoidable, add `.withWhitelist(...)` with a justification.
            .build()
    }
}

/** The machine conformance surface (2.39.0) is declared in the spec and validated like `/api/`; GraphQL and MCP stay outside it. */
private const val CONFORMANCE_MACHINE_PREFIX = "/integration/conformance/"

/**
 * Ktor client plugin validating every `/api/` request/response pair against [OpenApiSpec].
 * Installed once per test client via [toadieTestClientDefaults]. Throws [AssertionError] from
 * inside the exercising test on a conformance violation (see [OpenApiSpec] KDoc for modes/scope).
 */
val OpenApiConformance = createClientPlugin("OpenApiConformance") {
    on(Send) { request ->
        val call = proceed(request)
        val path = call.request.url.encodedPath
        if (!path.startsWith("/api/") && !path.startsWith(CONFORMANCE_MACHINE_PREFIX)) return@on call

        val saved = call.save() // buffer the body so the test can still read it after us
        val bodyText = saved.response.bodyAsText()

        val simpleRequest = SimpleRequest.Builder(call.request.method.value, path).apply {
            call.request.url.parameters.forEach { name, values -> values.forEach { withQueryParam(name, it) } }
            call.request.headers.forEach { name, values -> values.forEach { withHeader(name, it) } }
            // No request body on purpose: request-side validation is ignored (see LevelResolver).
        }.build()
        val simpleResponse = SimpleResponse.Builder(saved.response.status.value).apply {
            saved.response.headers.forEach { name, values -> values.forEach { withHeader(name, it) } }
            if (bodyText.isNotEmpty()) withBody(bodyText)
        }.build()

        val report = OpenApiSpec.validator.validate(simpleRequest, simpleResponse)
        // Record before any throw so failing interactions still show in the coverage report.
        OpenApiCoverage.record(call.request.method.value, path, saved.response.status.value)

        if (report.hasErrors()) {
            val message = "OpenAPI conformance violation: ${call.request.method.value} $path -> " +
                "${saved.response.status.value}\n" +
                SimpleValidationReportFormat.getInstance().apply(report) +
                "\nresponse body: $bodyText"
            when (System.getProperty("openapi.conformance", "fail")) {
                "off" -> {}
                "warn" -> System.err.println(message)
                else -> throw AssertionError(message)
            }
        }
        saved
    }
}

/**
 * Records the (method, path-template, status) triples the suite exercised and writes
 * `build/reports/openapi-conformance/coverage.md` at JVM exit — a report, not a gate.
 * Each JVM (parallel forks of `test`) writes its raw hits to `raw/<task>/<worker>.txt` and re-renders the report from the UNION of every
 * raw file under a file lock, so the last JVM to exit leaves the full picture; the `planTest` task (one JVM per plan class, fixtures
 * only) sets `openapi.coverage.report=off` and writes nothing.
 */
object OpenApiCoverage {
    private data class Template(val path: String, val regex: Regex, val paramCount: Int)

    /** Spec path templates, most-literal-first so `/teams/members` beats `/teams/{id}`. */
    private val templates: List<Template> by lazy {
        OpenApiSpec.parsed.paths.keys.map { template ->
            val paramCount = Regex("""\{[^}]+}""").findAll(template).count()
            val pattern = template.split("/").joinToString("/") { segment ->
                if (segment.startsWith("{") && segment.endsWith("}")) "[^/]+" else Regex.escape(segment)
            }
            Template(template, Regex("^$pattern$"), paramCount)
        }.sortedWith(compareBy({ it.paramCount }, { -it.path.length }))
    }

    private val exercised = ConcurrentHashMap.newKeySet<Triple<String, String, Int>>()

    fun record(method: String, path: String, status: Int) {
        val template = templates.firstOrNull { it.regex.matches(path) }?.path ?: "(no template: $path)"
        exercised.add(Triple(method.uppercase(), template, status))
    }

    init {
        Runtime.getRuntime().addShutdownHook(Thread { writeReport() })
    }

    /** This JVM's raw hits, one `METHOD<TAB>STATUS<TAB>TEMPLATE` line each, in `raw/<task>/<worker>.txt` (a directory per Test task). */
    private fun writeRawHits(rawRoot: java.nio.file.Path) {
        val task = System.getProperty("openapi.coverage.task", "test")
        val worker = System.getProperty("org.gradle.test.worker") ?: ProcessHandle.current().pid().toString()
        val file = rawRoot.resolve(task).resolve("$worker.txt")
        Files.createDirectories(file.parent)
        Files.write(file, exercised.map { (method, template, status) -> "$method\t$status\t$template" })
    }

    /** The union of every JVM's raw hits (all tasks) under [rawRoot]: parallel forks exit separately, so no JVM sees them all. */
    private fun readAllRawHits(rawRoot: java.nio.file.Path): Set<Triple<String, String, Int>> = Files.walk(rawRoot).use { paths ->
        paths.filter { it.fileName.toString().endsWith(".txt") }.toList().flatMap { Files.readAllLines(it) }.mapNotNull { line ->
            val parts = line.split('\t', limit = 3)
            if (parts.size == 3) Triple(parts[0], parts[2], parts[1].toInt()) else null
        }.toSet()
    }

    private fun writeReport() {
        if (exercised.isEmpty() || System.getProperty("openapi.coverage.report") == "off") return
        val reportDir = Paths.get("build/reports/openapi-conformance")
        val rawRoot = reportDir.resolve("raw")
        Files.createDirectories(rawRoot)
        // Each Test task clears only its own raw directory at start (server/build.gradle.kts); the report is re-rendered from the
        // union of all raw files, serialized by a lock so two forks exiting together cannot interleave a render with a raw write.
        FileChannel.open(rawRoot.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                writeRawHits(rawRoot)
                renderReport(readAllRawHits(rawRoot), reportDir.resolve("coverage.md"))
            }
        }
    }

    private fun renderReport(allHits: Set<Triple<String, String, Int>>, target: java.nio.file.Path) {
        val lines = mutableListOf("# OpenAPI conformance coverage", "")
        var operations = 0
        var operationsHit = 0
        var pairs = 0
        var pairsHit = 0
        OpenApiSpec.parsed.paths.forEach { (path, item) ->
            item.readOperationsMap().forEach { (method, operation) ->
                operations++
                val declared = operation.responses.keys
                val hits = allHits.filter { it.first == method.name && it.second == path }.map { it.third }
                if (hits.isNotEmpty()) operationsHit++
                lines += "### ${method.name} $path — ${operation.operationId ?: "(no operationId)"}"
                declared.forEach { statusKey ->
                    pairs++
                    val hit = hits.any { it.toString() == statusKey }
                    if (hit) pairsHit++
                    lines += "- [${if (hit) "x" else " "}] $statusKey"
                }
                val undeclared = hits.filter { h -> declared.none { it == h.toString() } && "default" !in declared }
                if (undeclared.isNotEmpty()) lines += "- ⚠ exercised but undeclared: ${undeclared.sorted().joinToString()}"
                lines += ""
            }
        }
        val unresolved = allHits.filter { it.second.startsWith("(no template") }
        if (unresolved.isNotEmpty()) {
            lines += "## Requests matching no spec path"
            unresolved.sortedBy { it.second }.forEach { lines += "- ${it.first} ${it.second} -> ${it.third}" }
            lines += ""
        }
        lines.add(2, "")
        lines.add(2, "$operationsHit of $operations operations exercised; $pairsHit of $pairs declared (operation, status) pairs.")
        Files.write(target, lines)
    }
}
