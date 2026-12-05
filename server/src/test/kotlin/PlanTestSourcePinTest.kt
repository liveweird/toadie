package ch.nokillswit

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The source pin behind `.claude/docs/testing.md` "SQL plan-shape tests": the `planTest` Gradle task runs exactly the classes named
 * `*SqlPlanTest` (one JVM and one autovacuum-free PostgreSQL each) and `test` excludes them, so a plan read anywhere else would run in
 * the shared suite database over whatever other classes left in it. Every test source that issues a plan statement is therefore a
 * `*SqlPlanTest.kt` or the helper `PlanTestSupport.kt` (`explainOverSeededData`).
 */
class PlanTestSourcePinTest {
    private val root = Path.of("src/test/kotlin")

    /** Any case, the keyword followed by whitespace. Built from two pieces so this file does not contain the statement it pins. */
    private val planStatement = Regex("(?i)" + "explain" + """\s""")

    private fun testSources(): List<Path> = Files.walk(root).use { stream -> stream.filter { it.name.endsWith(".kt") }.toList() }

    @Test
    fun `only a SqlPlanTest or the plan helper issues a plan statement`() {
        val allowed = { name: String -> name.endsWith("SqlPlanTest.kt") || name == "PlanTestSupport.kt" }
        val offenders = testSources().filter { planStatement.containsMatchIn(it.readText()) && !allowed(it.name) }.map { it.name }.sorted()
        assertEquals(emptyList(), offenders, "plan statements belong in a *SqlPlanTest.kt (run by :server:planTest) or PlanTestSupport.kt")
    }
}
