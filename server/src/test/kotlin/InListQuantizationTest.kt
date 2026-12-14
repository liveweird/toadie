package ch.nokillswit

import ch.nokillswit.conformance.ConformanceService
import ch.nokillswit.infra.db.quantizedForInList
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `infra/db/InListQuantization.kt`: an `IN (...)` list padded to a power-of-two size, so the SQL text (one named prepared statement per
 * pooled connection, `.claude/docs/persistence.md` "Prepared statements") comes in a handful of sizes. The padding repeats the list's
 * own last value, so the answer never changes.
 */
class InListQuantizationTest {
    @Test
    fun `a list is padded to the next power of two with its own last element and never shrinks`() {
        val expectedSize =
            mapOf(1 to 1, 2 to 2, 3 to 4, 4 to 4, 5 to 8, 8 to 8, 9 to 16, 100 to 128, 129 to 256, 1000 to 1024, 1025 to 2048)
        expectedSize.forEach { (size, bucket) ->
            val padded = List(size) { it }.quantizedForInList()
            assertEquals(bucket, padded.size, "size $size")
            assertEquals(List(size) { it }, padded.take(size), "the original values come first, in order")
            assertTrue(padded.drop(size).all { it == size - 1 }, "size $size is padded with its last element only")
        }
    }

    @Test
    fun `a list at or past the cap is untouched, one under it pads only up to the cap, empty stays empty`() {
        val full = List(1000) { it }
        assertSame(full, full.quantizedForInList(1000), "a full chunk is its own top bucket")
        assertEquals(1000, List(600) { it }.quantizedForInList(1000).size, "a remainder pads to the cap, not past it")
        assertEquals(512, List(400) { it }.quantizedForInList(1000).size)
        assertEquals(emptyList<Int>(), emptyList<Int>().quantizedForInList())
        assertEquals(listOf(7), setOf(7).quantizedForInList(), "a set is accepted; one value stays one value")
    }

    @Test
    fun `the Exposed IN statement comes in at most eleven texts for any size from 1 to 1000`() = testApplication {
        usePostgresTestcontainer()
        val rules = ConformanceService.Rules
        val texts = suspendTransaction(sharedDatabaseForTests()) {
            (1..1000).map { size ->
                val query = rules.select(rules.key).where { rules.key inList List(size) { "k$it" }.quantizedForInList(1000) }
                query.prepareSQL(this)
            }.toSet()
        }
        assertTrue(texts.size <= 11, "one text per bucket (1, 2, 4, ... 512, 1000), got ${texts.size}")
        assertTrue(texts.size >= 10, "padding must not collapse the buckets into one: ${texts.size}")
    }

    /** The semantics: `x IN (a, b, b, b)` answers what `x IN (a, b)` does, whichever position the real values hold. */
    @Test
    fun `a padded list matches exactly the rows the unpadded list matches`() = testApplication {
        usePostgresTestcontainer()
        suspend fun matching(values: List<Int>): List<Int> = suspendTransaction(sharedDatabaseForTests()) {
            val marks = values.joinToString(", ") { "?" }
            TransactionManager.current().exec(
                "SELECT g FROM generate_series(1, 60) AS g WHERE g IN ($marks) ORDER BY g",
                values.map { IntegerColumnType() to it },
                StatementType.SELECT,
            ) { row -> checkNotNull(row.get(0, Int::class.javaObjectType)) }?.toList().orEmpty().filterNotNull()
        }
        for (size in 1..40) {
            val values = List(size) { (it * 3 + 1) % 70 }.distinct()
            assertEquals(matching(values), matching(values.quantizedForInList()), "size ${values.size}")
        }
    }
}
