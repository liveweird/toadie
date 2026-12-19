package ch.nokillswit

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every `@Suppress` / `@file:Suppress` in the server's and core's main sources says why: a `//` comment on the same line, or a
 * comment line directly above it (`//`, or a line of a KDoc or block comment, closing line included). The rule is
 * `.claude/docs/testing.md` "Static analysis (detekt)": a per-site suppression needs a one-line justifying comment, and
 * `config/detekt/detekt.yml` is where a deliberate repo idiom is tuned instead. Pure source sweep, no database. The scan must find
 * both source trees and at least one suppression, or an empty result would prove nothing.
 */
class SuppressCommentTest {
    private val sourceRoots = listOf(File("src/main/kotlin"), File("../core/src"))

    private val suppression = Regex("""@(?:file:)?Suppress\b""")

    private fun sources(): List<File> = sourceRoots.flatMap { root ->
        assertTrue(root.isDirectory, "source tree not found: $root (the test runs in the server module)")
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    private fun isComment(line: String): Boolean {
        val text = line.trim()
        return text.startsWith("//") || text.startsWith("*") || text.startsWith("/*") || text.endsWith("*/")
    }

    /** `path:line` of every suppression that has neither a trailing comment nor a comment line directly above. */
    private fun unexplained(file: File): List<String> {
        val lines = file.readLines()
        return lines.indices.filter { index ->
            val line = lines[index]
            suppression.containsMatchIn(line) && !line.contains("//") && (index == 0 || !isComment(lines[index - 1]))
        }.map { "${file.path}:${it + 1}" }
    }

    @Test
    fun `every suppression in main sources carries its reason`() {
        val files = sources()
        assertTrue(files.size > 100, "too few sources scanned: ${files.size}")
        assertTrue(files.any { file -> file.readLines().any { suppression.containsMatchIn(it) } }, "no suppression found at all")
        assertEquals(emptyList(), files.flatMap(::unexplained))
    }

    @Test
    fun `the sweep recognises an unexplained suppression and an explained one`() {
        val dir = kotlin.io.path.createTempDirectory("suppress-sweep").toFile()
        try {
            val file = File(dir, "Sample.kt")
            file.writeText(
                listOf(
                    "// explained above",
                    "@Suppress(\"A\")",
                    "fun a() = Unit",
                    "",
                    "@Suppress(\"B\") // explained on the line",
                    "fun b() = Unit",
                    "",
                    "/** a block that ends here",
                    " */",
                    "@Suppress(\"C\")",
                    "fun c() = Unit",
                    "",
                    "@Suppress(\"D\")",
                    "fun d() = Unit",
                    "val e = 1",
                    "@file:Suppress(\"F\")",
                ).joinToString("\n"),
            )
            assertEquals(listOf("${file.path}:13", "${file.path}:16"), unexplained(file))
        } finally {
            dir.deleteRecursively()
        }
    }
}
