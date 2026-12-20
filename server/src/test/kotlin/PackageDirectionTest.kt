package ch.nokillswit

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The package-direction ratchet behind `.claude/docs/package-layout.md` "Package direction": the areas of
 * `server/src/main/kotlin/<area>/` may only depend on each other along the edges listed in [allowedEdges], and the list may only SHRINK.
 * A file that imports (or names, fully qualified) another area adds an edge; an edge that is not listed fails the test with the file
 * that adds it, and a listed edge that no longer exists fails it too (remove it, so a cleaned-up direction can never silently come back).
 * The areas that import each other are kept separately in [mutualPairs] — the cycles the layout has today — and no NEW pair may join them.
 *
 * The scan is textual, the `EntityWriteSitesTest` idiom: [areaEdges] reads import lines and the fully-qualified `ch.nokillswit.<area>.`
 * uses outside comments and string literals, and is itself tested on synthetic sources (`the ratchet bites ...`) so the pin is proven
 * to discriminate rather than merely to pass.
 */
class PackageDirectionTest {

    private val root = Path.of("src/main/kotlin")

    /** area -> the areas it depends on today (an import of, or a fully-qualified use from, one of their files). */
    private val allowedEdges: Map<String, Set<String>> = mapOf(
        "annotations" to setOf("audit", "authz", "catalog", "infra"),
        "audit" to setOf("infra"),
        "auth" to setOf("audit", "authz", "conformance", "infra", "plugins", "users"),
        "authz" to setOf("users"),
        "blueprints" to setOf("audit", "authz", "dictionaries", "entities", "infra", "plugins", "users"),
        "catalog" to setOf("annotations", "audit", "authz", "dictionaries", "infra", "labels", "plugins", "tags", "types", "users"),
        "conformance" to setOf(
            "audit", "auth", "authz", "blueprints", "entities", "entityquery", "infra", "integration", "plugins", "users",
        ),
        "conversion" to setOf("audit", "authz", "blueprints", "catalog", "entities", "infra", "users"),
        "dictionaries" to setOf("audit", "authz", "blueprints", "catalog", "infra"),
        "entities" to setOf(
            "audit", "authz", "blueprints", "catalog", "conformance", "conversion", "dictionaries", "entityquery", "infra", "plugins",
            "users",
        ),
        "entityquery" to setOf("audit", "authz", "blueprints", "entities", "infra", "users"),
        "infra" to setOf(
            "annotations", "audit", "auth", "authz", "blueprints", "catalog", "conformance", "conversion", "dictionaries", "entities",
            "entityquery", "integration", "labels", "lenses", "plugins", "tags", "types", "users",
        ),
        "integration" to setOf("audit", "auth", "authz", "blueprints", "conformance", "entities", "infra", "plugins", "users"),
        "labels" to setOf("audit", "authz", "catalog", "infra"),
        "lenses" to setOf("audit", "authz", "catalog", "infra", "users"),
        "plugins" to setOf("audit", "auth", "authz", "catalog", "conformance", "dictionaries", "entities", "entityquery", "infra"),
        "tags" to setOf("audit", "authz", "catalog", "infra"),
        "telemetry" to setOf("auth", "authz", "entities", "infra", "integration", "plugins"),
        "types" to setOf("audit", "authz", "catalog", "infra"),
        "users" to setOf("audit", "auth", "authz", "dictionaries", "infra"),
    )

    /**
     * The area pairs that import EACH OTHER today (each pair sorted, both directions present in [allowedEdges]) — the cycles to untangle,
     * never to extend: a pair leaves this list when one of its two directions goes, and none may join it.
     */
    private val mutualPairs: Set<Pair<String, String>> = setOf(
        "annotations" to "catalog", "annotations" to "infra", "audit" to "infra", "auth" to "conformance", "auth" to "infra",
        "auth" to "plugins", "auth" to "users", "authz" to "users", "blueprints" to "dictionaries", "blueprints" to "entities",
        "blueprints" to "infra", "catalog" to "dictionaries", "catalog" to "infra", "catalog" to "labels", "catalog" to "plugins",
        "catalog" to "tags", "catalog" to "types", "conformance" to "entities", "conformance" to "infra", "conformance" to "integration",
        "conformance" to "plugins", "conversion" to "entities", "conversion" to "infra", "dictionaries" to "infra",
        "entities" to "entityquery", "entities" to "infra", "entities" to "plugins", "entityquery" to "infra", "infra" to "integration",
        "infra" to "labels", "infra" to "lenses", "infra" to "plugins", "infra" to "tags", "infra" to "types", "infra" to "users",
    )

    private val importLine = Regex("""^import\s+ch\.nokillswit\.([A-Za-z_]\w*)\.""")
    private val commentOrPackage = listOf("package ", "*", "/*", "//")
    private val qualifiedUse = Regex("""\bch\.nokillswit\.([a-z]\w*)\.""")

    /**
     * Every area -> area edge the [sources] (path relative to the source root -> text) hold, each with the files that add it. A file at the
     * root of the source tree (`main.kt`) belongs to no area; an edge to the file's own area is no edge.
     */
    private fun areaEdges(sources: Map<String, String>): Map<Pair<String, String>, Set<String>> {
        val edges = mutableMapOf<Pair<String, String>, MutableSet<String>>()
        for ((path, text) in sources) {
            if ('/' !in path) continue
            val area = path.substringBefore('/')
            for (line in text.lineSequence()) {
                for (target in targetsOf(line)) {
                    if (target != area) edges.getOrPut(area to target) { mutableSetOf() }.add(path)
                }
            }
        }
        return edges
    }

    /** The areas one source line depends on: its import, or the fully-qualified uses in its code (not in a comment or a string). */
    private fun targetsOf(line: String): List<String> {
        importLine.find(line)?.let { return listOf(it.groupValues[1]) }
        val trimmed = line.trim()
        if (commentOrPackage.any { trimmed.startsWith(it) }) return emptyList()
        val code = trimmed.replace(Regex("""\s//.*$"""), "").replace(Regex(""""[^"\n]*""""), "\"\"")
        return qualifiedUse.findAll(code).map { it.groupValues[1] }.toList()
    }

    private fun mutualPairsOf(edges: Set<Pair<String, String>>): Set<Pair<String, String>> =
        edges.filter { (a, b) -> a < b && (b to a) in edges }.toSet()

    /** What is wrong with [actual] against the two lists: a new edge (with its files), a vanished edge, a new or a vanished cycle. */
    private fun problems(
        actual: Map<Pair<String, String>, Set<String>>,
        allowed: Set<Pair<String, String>>,
        mutual: Set<Pair<String, String>>,
    ): List<String> = buildList {
        for ((edge, files) in actual.toSortedMap(compareBy({ it.first }, { it.second }))) {
            if (edge in allowed) continue
            add(
                "${files.sorted().take(MAX_FILES_NAMED).joinToString()} adds the dependency ${edge.first} -> ${edge.second}, " +
                    "which is not in allowedEdges: reconsider the direction, or extend allowedEdges deliberately",
            )
        }
        for (edge in allowed.toSortedSet(compareBy({ it.first }, { it.second }))) {
            if (edge !in actual) {
                add("allowedEdges lists ${edge.first} -> ${edge.second}, which no longer exists: remove it (the list only shrinks)")
            }
        }
        val actualMutual = mutualPairsOf(actual.keys)
        for (pair in actualMutual.toSortedSet(compareBy({ it.first }, { it.second }))) {
            if (pair !in mutual) {
                add("${pair.first} and ${pair.second} now import each other: a new cycle between areas — break it instead of listing it")
            }
        }
        for (pair in mutual.toSortedSet(compareBy({ it.first }, { it.second }))) {
            if (pair !in actualMutual) {
                add("mutualPairs lists ${pair.first} <-> ${pair.second}, which no longer import each other: remove it")
            }
        }
    }

    private fun kotlinSources(): Map<String, String> = Files.walk(root).use { stream ->
        stream.filter { it.name.endsWith(".kt") }.toList()
    }.associate { root.relativize(it).invariantSeparatorsPathString to it.readText() }

    private val allowedPairs: Set<Pair<String, String>> = allowedEdges.flatMap { (from, targets) -> targets.map { from to it } }.toSet()

    @Test
    fun `the areas depend on each other along the listed edges only`() {
        val found = problems(areaEdges(kotlinSources()), allowedPairs, mutualPairs)
        assertTrue(found.isEmpty(), found.joinToString(separator = "\n", prefix = "\n"))
    }

    @Test
    fun `the lists are consistent - every area listed exists, every mutual pair is listed both ways, none points at itself`() {
        val areas = Files.list(root).use { stream -> stream.filter { Files.isDirectory(it) }.map { it.name }.toList() }.toSet()
        assertTrue(areas.containsAll(allowedEdges.keys), "allowedEdges names a directory that does not exist: ${allowedEdges.keys - areas}")
        assertTrue(allowedPairs.none { it.first == it.second }, "an area never lists itself")
        val targets = allowedPairs.map { it.second }.toSet()
        assertTrue(areas.containsAll(targets), "allowedEdges points at an unknown area: ${targets - areas}")
        assertEquals(mutualPairs, mutualPairsOf(allowedPairs), "mutualPairs is exactly the pairs allowedEdges lists in both directions")
    }

    @Test
    fun `the scan reads imports and fully-qualified uses and nothing else`() {
        val edges = areaEdges(
            mapOf(
                "main.kt" to "import ch.nokillswit.audit.Audit",
                "a/One.kt" to listOf(
                    "package ch.nokillswit.a",
                    "import ch.nokillswit.b.Thing",
                    "import ch.nokillswit.a.Own",
                    "import ch.nokillswit.getOpenTelemetry",
                    "import io.ktor.server.application.Application",
                    "/** names ch.nokillswit.c.Thing in prose */",
                    " * and ch.nokillswit.d.Other here",
                    "// ch.nokillswit.e.Thing",
                    "val x = 1 // see ch.nokillswit.f.Thing",
                    "val log = LoggerFactory.getLogger(\"ch.nokillswit.g.Logger\")",
                    "typealias Page = ch.nokillswit.h.Page<Int>",
                ).joinToString("\n"),
                "b/Two.kt" to "import ch.nokillswit.a.One as Other",
            ),
        )
        assertEquals(
            mapOf(("a" to "b") to setOf("a/One.kt"), ("a" to "h") to setOf("a/One.kt"), ("b" to "a") to setOf("b/Two.kt")),
            edges,
        )
        assertEquals(setOf("a" to "b"), mutualPairsOf(edges.keys))
    }

    @Test
    fun `the ratchet bites on a new edge, a vanished edge and a new cycle`() {
        val allowed = setOf("a" to "b")
        val clean = areaEdges(mapOf("a/One.kt" to "import ch.nokillswit.b.Thing"))
        assertEquals(emptyList(), problems(clean, allowed, emptySet()))

        val added = areaEdges(mapOf("a/One.kt" to "import ch.nokillswit.b.Thing", "a/Two.kt" to "val x = ch.nokillswit.c.Thing()"))
        val newEdge = problems(added, allowed, emptySet()).single()
        assertTrue("a/Two.kt adds the dependency a -> c" in newEdge && "reconsider the direction" in newEdge, newEdge)

        val gone = problems(areaEdges(mapOf("a/One.kt" to "val x = 1")), allowed, emptySet()).single()
        assertTrue("lists a -> b, which no longer exists: remove it" in gone, gone)

        val cycle = areaEdges(mapOf("a/One.kt" to "import ch.nokillswit.b.Thing", "b/Two.kt" to "import ch.nokillswit.a.Thing"))
        val found = problems(cycle, setOf("a" to "b", "b" to "a"), emptySet()).single()
        assertTrue("a and b now import each other" in found, found)
        assertEquals(emptyList(), problems(cycle, setOf("a" to "b", "b" to "a"), setOf("a" to "b")))
        val resolved = problems(clean, allowed, setOf("a" to "b")).single()
        assertTrue("mutualPairs lists a <-> b" in resolved, resolved)
    }

    private companion object {
        const val MAX_FILES_NAMED = 5
    }
}
