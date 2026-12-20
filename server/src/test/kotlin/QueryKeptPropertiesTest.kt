package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintTiers
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.blueprints.toDefinition
import ch.nokillswit.entities.EntityDocument
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityRowView
import ch.nokillswit.entities.GraphBlueprint
import ch.nokillswit.entities.IndexedRow
import ch.nokillswit.entities.LoadedRow
import ch.nokillswit.entities.RawEntityColumns
import ch.nokillswit.entities.estimatedHeapBytes
import ch.nokillswit.entities.toDocument
import ch.nokillswit.entityquery.InMemoryQueryGraph
import ch.nokillswit.entityquery.QueryBudget
import ch.nokillswit.entityquery.parseEntityQuery
import ch.nokillswit.entityquery.propertyKeys
import ch.nokillswit.entityquery.runEntityQuery
import ch.nokillswit.infra.concurrency.ReadLedger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A query reads only the properties it names (2.81.0, `.claude/docs/persistence.md` "Entity read memory budget"). Every query shape of
 * the language runs twice over the Port sample and the capacity probe's long-text entities: over rows holding EVERY property with no
 * list of names, and over lazily decoded rows keeping the named ones. The answers must be equal, and the second run may never need the
 * whole document for a property: that would mean [propertyKeys] missed a read. Pure, no database.
 */
class QueryKeptPropertiesTest {
    private val blueprints: Map<String, GraphBlueprint> = SampleData.numberedFiles("blueprints")
        .map { blueprintJson.decodeFromString<BlueprintRequest>(it.readText()) }
        .map { GraphBlueprint(it.identifier, it.title, it.toDefinition(), it.hierarchyRelations.orEmpty(), it.tiers ?: BlueprintTiers()) }
        .associateBy { it.identifier }

    private val longTexts = checkNotNull(javaClass.getResource("/read-budget/rich.json")).readText()

    private val requests: List<EntityRequest> =
        (SampleData.numberedFiles("entities").map { it.readText() } + longTexts)
            .flatMap { blueprintJson.decodeFromString<List<EntityRequest>>(it) }
            .distinctBy { it.blueprint to it.identifier }

    private val hierarchies = blueprints.values.flatMapTo(HashSet()) { it.hierarchyRelations.keys }

    private fun eager(request: EntityRequest): EntityRowView = IndexedRow(
        request.blueprint, request.identifier, request.title, request.icon, 1L, 2L, request.toDocument(), request.team,
    )

    private fun lazy(request: EntityRequest, reservation: ReadLedger.Reservation?) = LoadedRow(
        RawEntityColumns(
            id = 1u, blueprintId = 1u, blueprint = request.blueprint, identifier = request.identifier, title = request.title,
            icon = request.icon, teamRaw = request.team?.let { blueprintJson.encodeToString(it) },
            documentRaw = blueprintJson.encodeToString(request.toDocument()), createdAt = 1L, updatedAt = 2L, sourceUrl = null,
        ),
        shown = false, reservation = reservation,
    )

    /** Counts the reads of the whole document: allowed for `$fillTier` only. */
    private class Watched(private val row: EntityRowView, private val onWhole: () -> Unit) : EntityRowView by row {
        override val properties: JsonObject get() = error("a query must never keep every property")
        // Not [document]: the one decode a kept value takes is not a read of the whole document, only the fallback is counted.
        override fun keptProperties(keys: Set<String>, document: () -> JsonObject): JsonObject = row.keptProperties(keys)
        override fun peekProperties(): JsonObject = row.peekProperties().also { onWhole() }
    }

    private fun answer(text: String, rows: List<EntityRowView>, keys: Set<String>): List<Pair<String, String>> = runBlocking {
        val graph = InMemoryQueryGraph(rows, blueprints, hierarchies, propertyKeys = keys)
        runEntityQuery(text, graph, QueryBudget(60_000)).rows.map { it.key }
    }

    private val shapes = listOf(
        "MATCH (s:service) WHERE s.pci_dss = true RETURN s",
        "MATCH (s:service {pci_dss: true}) RETURN s",
        "MATCH (s:SERVICE) WHERE NOT s.pci_dss OR s.lifecycle = 'production' RETURN s",
        "MATCH (s:service) WHERE s.lifecycle IN ['production', 'experimental'] AND s.description IS NOT NULL RETURN s",
        "MATCH (n) WHERE n.description CONTAINS 'a' RETURN n",
        "MATCH (n) WHERE n.description STARTS WITH 'T' OR n.notes ENDS WITH '.' RETURN n",
        "MATCH (n) WHERE n.type = n.lifecycle OR n.type <> 'x' RETURN n",
        "MATCH (n) WHERE n.oncall_schedule IS NULL RETURN n LIMIT 25",
        "MATCH (n) WHERE n.\$title CONTAINS 'a' AND n.type IS NOT NULL RETURN n",
        "MATCH (s:service)-[:system]->(y:system) WHERE s.type = y.type OR y.description CONTAINS 'e' RETURN s, y",
        "MATCH (s:service)-[:consumes_apis]->(a:api {type: 'openapi'}) RETURN s, a",
        "MATCH (s:service) WHERE EXISTS { (s)-[:consumes_apis]->(a:api) WHERE a.lifecycle = s.lifecycle } RETURN s",
        "MATCH (s:service) WHERE NOT EXISTS { (s)-[:system]->(:system {type: 'product'}) } RETURN s",
        "MATCH (s:service) OPTIONAL MATCH (s)-[:uses]->(r:resource) WHERE r.type = 'database' RETURN s, r",
        "MATCH (s:service) MATCH (s {lifecycle: 'production'})-->(t) WHERE t.description IS NOT NULL RETURN s, t",
        "MATCH (s:service)-[:system*1..3]->(t) WHERE s.banking_outsourcing = false RETURN s, t",
    )

    private val tierShapes = listOf(
        "MATCH (s:service) WHERE s.\$fillTier < 2 RETURN s",
        "MATCH (n) WHERE n.\$fillTier >= 1 AND n.description IS NOT NULL RETURN n",
        "MATCH (s:service {\$fillTier: 2}) RETURN s",
    )

    private val samples = SampleData.numberedFiles("queries")
        .map { Json.parseToJsonElement(it.readText()).jsonObject.getValue("query").jsonPrimitive.content }

    @Test
    fun `every query answers the same from the named properties as from all of them, and never needs the whole document`() {
        val everything = requests.map(::eager)
        var withAnswers = 0
        (shapes + samples + tierShapes).forEach { text ->
            var whole = 0
            val named = requests.map { Watched(lazy(it, null).view) { whole++ } }
            val expected = answer(text, everything, keys = emptySet())
            assertEquals(expected, answer(text, named, parseEntityQuery(text).propertyKeys()), text)
            if ("fillTier" !in text) assertEquals(0, whole, "a property was read that propertyKeys() does not name: $text")
            if (expected.isNotEmpty()) withAnswers++
        }
        assertTrue(withAnswers >= 20, "only $withAnswers queries answered anything")
    }

    @Test
    fun `a property the list misses is still answered from the document`() {
        val text = "MATCH (s:service) WHERE s.pci_dss = true RETURN s"
        val expected = answer(text, requests.map(::eager), keys = emptySet())
        assertTrue(expected.isNotEmpty())
        assertEquals(expected, answer(text, requests.map { lazy(it, null).view }, keys = emptySet()))
        assertEquals(expected, answer(text, requests.map { lazy(it, null).view }, keys = setOf("description")))
    }

    @Test
    fun `a query is charged for what it keeps and a fill tier for nothing`() {
        fun charged(text: String): Long = ReadLedger().open().use { reservation ->
            val rows = requests.map { lazy(it, reservation) }
            rows.forEach { it.skeleton() }
            val skeletons = reservation.charged
            answer(text, rows.map { it.view }, parseEntityQuery(text).propertyKeys())
            reservation.charged - skeletons
        }
        val services = requests.filter { it.blueprint == "service" }
        val flags = services.sumOf { keptBytes(it.toDocument(), "pci_dss") }
        assertTrue(flags > 0)
        assertEquals(flags, charged("MATCH (s:service) WHERE s.pci_dss = true RETURN s"))
        assertEquals(0L, charged("MATCH (n) WHERE n.\$fillTier < 2 RETURN n"))
        assertTrue(flags * 10 < services.sumOf { estimatedHeapBytes(it.toDocument().properties) })
    }

    @Test
    fun `a fill tier and a property of the same row take one decode`() {
        val services = requests.filter { it.blueprint == "service" }
        var whole = 0
        val rows = services.map { request ->
            val row = lazy(request, null).view
            object : EntityRowView by row {
                override fun keptProperties(keys: Set<String>, document: () -> JsonObject) = row.keptProperties(keys, document)
                override fun peekProperties() = row.peekProperties().also { whole++ }
            }
        }
        val text = "MATCH (s:service) WHERE s.\$fillTier < 5 AND s.pci_dss IS NOT NULL RETURN s"
        assertEquals(answer(text, services.map(::eager), emptySet()), answer(text, rows, setOf("pci_dss")))
        assertEquals(services.size, whole)
    }

    private fun keptBytes(document: EntityDocument, key: String): Long {
        val value: JsonElement = document.properties[key] ?: return 0
        return estimatedHeapBytes(JsonObject(mapOf(key to value)))
    }
}
