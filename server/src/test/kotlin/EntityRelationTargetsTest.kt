package ch.nokillswit

import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.DocumentRelationsOnly
import ch.nokillswit.entities.partialDocumentJson
import ch.nokillswit.entities.storable
import io.ktor.server.testing.testApplication
import java.sql.DriverManager
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * V66's `entity_relation_targets(document)`, the key of the inbound probe: for ANY document text a save can store it must name every
 * identifier the relations hold as Kotlin reads them (a missed one is an entity missing from a count), or answer the empty string, which
 * every probe asks for as well; and it must never fail, because a failing index expression fails the save.
 */
class EntityRelationTargetsTest {

    private fun targetsOf(documents: List<String>): List<Set<String>> {
        val pg = PostgresTestSupport
        return DriverManager.getConnection(pg.jdbcUrl, pg.user, pg.password).use { connection ->
            connection.prepareStatement("SELECT entity_relation_targets(?)").use { statement ->
                documents.map { document ->
                    statement.setString(1, document)
                    statement.executeQuery().use { rows ->
                        rows.next()
                        @Suppress("UNCHECKED_CAST") // a text[] column is an array of strings
                        (rows.getArray(1).array as Array<String>).toSet()
                    }
                }
            }
        }
    }

    /** The identifiers Kotlin reads from the stored text: one string, or every string of a list, that an entity could be stored under. */
    private fun namedBy(document: String): Set<String> =
        partialDocumentJson.decodeFromString<DocumentRelationsOnly>(document).relations.values
            .flatMap { if (it is JsonArray) it else listOf(it) }
            .filterIsInstance<JsonPrimitive>().filter { it.isString }.map { it.content }.filter(::storable).toSet()

    private fun document(relations: String, properties: String = "{}") = """{"properties":$properties,"relations":$relations}"""

    @Test
    fun `it answers the strings of every relation and nothing else`() = testApplication {
        usePostgresTestcontainer()
        val long = "x".repeat(200)
        val cases = listOf(
            document("{}") to emptySet(),
            """{"properties":{"a":"b"}}""" to emptySet(),
            document("""{"one":"a","many":["b","c","b"],"none":null,"number":1,"mixed":["d",2,null,true]}""") to setOf("a", "b", "c", "d"),
            document("""{"one":"a"}""", """{"note":"elsewhere","relations":{"x":"y"}}""") to setOf("a"),
            document("""{"one":"","two":"$long","three":"${long}x"}""") to setOf(long),
            document("""{"one":"a\"b\\c/d","two":"\u0041\ud83d\ude00"}""") to setOf("a\"b\\c/d", "A\uD83D\uDE00"),
            document("""{"one":"a"}""", """{"note":"a literal \\u0000 is text"}""") to setOf("a"),
        )
        assertEquals(cases.map { it.second }, targetsOf(cases.map { it.first }))
    }

    @Test
    fun `a document jsonb refuses answers the empty string instead of failing the save`() = testApplication {
        usePostgresTestcontainer()
        val refused = listOf(
            document("""{"one":"a"}""", """{"note":"nul \u0000"}"""),
            document("""{"one":"a\ud800"}"""),
            document("""{"one":"a"}""", """{"n":1e999999}"""),
            document("""{"one":"a"}""", """{"deep":${"[".repeat(100_000)}${"]".repeat(100_000)}}"""),
            "not json",
        )
        targetsOf(refused).forEachIndexed { i, answer -> assertEquals(setOf(""), answer, "case $i") }
    }

    @Test
    fun `randomized documents never hide an identifier Kotlin reads`() = testApplication {
        usePostgresTestcontainer()
        val random = Random(66)
        val pieces = listOf(
            "a", "Z", "0", "-", "_", ".", "/", "@", " ", "\"", "\\", "\\u0000", "\\ud800", "\n", "\u0001", "é", "İ", "\uD83D\uDE00", "ß",
        )
        fun text() = (0 until random.nextInt(5)).joinToString("") { pieces.random(random) }
            .let { if (random.nextInt(20) == 0) it.repeat(80) else it }
        fun scalar(): JsonElement = when (random.nextInt(8)) {
            0 -> JsonPrimitive(random.nextInt())
            1 -> JsonPrimitive(random.nextBoolean())
            else -> JsonPrimitive(text())
        }
        fun value(): JsonElement = if (random.nextBoolean()) scalar() else JsonArray(List(random.nextInt(4)) { scalar() })
        fun fields() = JsonObject((0 until random.nextInt(4)).associate { "k$it ${text()}" to value() })
        // Escapes planted verbatim, as an older writer could have left them: kotlinx itself escapes only control characters.
        val escapes = listOf("\\u0041", "\\u0000", "\\ud800", "\\udc00", "\\ud83d\\ude00", "\\\\u0000", "\\\\\\ud800")
        val documents = (1..3_000).map {
            fun json() = blueprintJson.encodeToString(JsonElement.serializer(), fields())
            val encoded = document(relations = json(), properties = json())
            if (random.nextInt(3) == 0) encoded.replaceFirst("\"a", "\"${escapes.random(random)}a") else encoded
        }
        var named = 0
        var refused = 0
        targetsOf(documents).forEachIndexed { i, answer ->
            val wanted = namedBy(documents[i])
            if (answer == setOf("")) refused++ else assertEquals(wanted, answer, "document ${documents[i]}")
            named += wanted.size
        }
        assertTrue(named > 1_000 && refused in 1..1_000, "the corpus exercises both answers ($named named, $refused refused)")
    }
}
