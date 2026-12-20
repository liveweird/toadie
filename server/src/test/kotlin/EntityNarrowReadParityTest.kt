package ch.nokillswit

import ch.nokillswit.blueprints.AggregationCalculationSpec
import ch.nokillswit.blueprints.AggregationPropertyDefinition
import ch.nokillswit.blueprints.AggregationQuery
import ch.nokillswit.blueprints.ArrayItems
import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.CalculationPropertyDefinition
import ch.nokillswit.blueprints.MirrorPropertyDefinition
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityDocument
import ch.nokillswit.entities.EntityFilter
import ch.nokillswit.entities.EntityImportRequest
import ch.nokillswit.entities.EntityImportResponse
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.EntityService
import ch.nokillswit.infra.importing.OntologyImportStatus
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * The proof that the narrowed list/read (2.60.0, `.claude/docs/security.md` "A page or single read fetches only the rows its answer
 * consults") answers byte-for-byte what the whole-blueprint read of 2.59.0 answers: two service instances over ONE database — the
 * `narrowReads = false` twin (exactly 2.59.0) and the narrowed one — are asked the same question and the encoded responses, `total` and
 * `revision` are compared as text. Every case also asserts the narrowed service NEVER fell back to the whole path (`abandons == 0`): a
 * fallback would answer correctly and so hide the very gap this suite exists to find.
 *
 * Two corpora: the sample ontology through the real import (every blueprint and the no-blueprint list, page sizes 1/20/100 over all
 * pages, sorts, `q`, `team` Direct and Inherited, `identifier`, and a single read of every entity), and randomized seeded ontologies
 * planted verbatim (relations, cycles and self relations, mirror depth 0-3 with every terminal kind, Inherited chains broken and whole,
 * every aggregation shape, `format: team|user` values, and hostile references: dangling, case-variant, non-ASCII, soft-deleted, NUL,
 * over-long, an unpaired surrogate). Every assertion names its seed.
 */
class EntityNarrowReadParityTest {

    private val whole: EntityService by lazy { TestEntities.tunedService(narrowReads = false) }
    private val narrow: EntityService by lazy { TestEntities.tunedService(narrowReads = true) }
    private val itemsSerializer = ListSerializer(EntityResponse.serializer())

    /** Minted per run: the fixture names (blueprints, teams, users) never meet a leftover of an earlier or concurrent run. */
    private val run = UUID.randomUUID().toString().substring(0, 8)

    private var cases = 0

    private fun encode(items: List<EntityResponse>): String = blueprintJson.encodeToString(itemsSerializer, items)

    private fun page(page: Int, size: Int, sort: List<SortField>) = PageRequest(page, size, sort + SortField("id", false))

    /** One list question asked of both twins; returns the page's rows. */
    private suspend fun listParity(filter: EntityFilter, paging: PageRequest, label: String): List<EntityResponse> {
        val expected = whole.list(filter, paging)
        val actual = narrow.list(filter, paging)
        cases++
        val where = "$label filter=$filter page=${paging.page}/${paging.pageSize} sort=${paging.sort}"
        assertEquals(encode(expected.items), encode(actual.items), "items differ: $where")
        assertEquals(expected.total, actual.total, "total differs: $where")
        assertEquals(expected.revision, actual.revision, "revision differs: $where")
        return expected.items
    }

    private suspend fun allPages(
        filter: EntityFilter,
        size: Int,
        label: String,
        maxPages: Int = 200,
        sort: List<SortField> = emptyList(),
    ): List<EntityResponse> {
        val seen = mutableListOf<EntityResponse>()
        var pageNumber = 1
        while (pageNumber <= maxPages) {
            val rows = listParity(filter, page(pageNumber, size, sort), label)
            seen += rows
            if (rows.size < size) break
            pageNumber++
        }
        return seen
    }

    private suspend fun readParity(id: UInt, label: String) {
        val expected = whole.read(id)
        val actual = narrow.read(id)
        cases++
        assertEquals(expected?.let { blueprintJson.encodeToString(EntityResponse.serializer(), it) },
            actual?.let { blueprintJson.encodeToString(EntityResponse.serializer(), it) }, "read $id differs: $label")
    }

    private fun teamsOf(team: JsonElement?): List<String> = when (team) {
        is JsonArray -> team.map { (it as JsonPrimitive).content }
        is JsonPrimitive -> listOf(team.content)
        else -> emptyList()
    }

    private fun assertNoAbandons(label: String) {
        assertEquals(0L, narrow.narrowReads.totalAbandons, "the narrowed read fell back to the whole path ($label)")
        assertEquals(0L, whole.narrowReads.totalAbandons, "the whole twin never narrows ($label)")
    }

    // ---------------------------------------------------------------------------------------
    // The sample ontology
    // ---------------------------------------------------------------------------------------

    @Test
    fun `the sample ontology answers identically on every blueprint, page size, sort and filter and on every read`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("np-sample", UserRole.ADMIN)
        val bpFiles = SampleData.numberedFiles("blueprints")
        val requests = bpFiles.associate {
            val request = blueprintJson.decodeFromString<BlueprintRequest>(it.readText())
            request.identifier to request
        }
        val documents = SampleData.numberedFiles("entities")
            .flatMap { Json.parseToJsonElement(it.readText()).jsonArray.map { d -> d.jsonObject } }
        val entityIdentifiers = mutableListOf<String>()
        val hierarchiesBefore = SampleData.snapshotHierarchies()
        try {
            TestHierarchies.ensure(*SampleData.requiredHierarchies)
            SampleData.loadBlueprints(admin, bpFiles)
            val imported = admin.postJson("/api/v1/entities/import", EntityImportRequest(documents = documents))
                .body<EntityImportResponse>()
            imported.results.forEach { row -> row.identifier?.let { entityIdentifiers += it } }
            assertTrue(imported.results.all { it.status == OntologyImportStatus.CREATED }, "sample import: ${imported.results}")

            val blueprints = requests.keys.toList()
            val every = allPages(EntityFilter(null, null), 100, "sample all")
            assertTrue(every.size >= 76, "the sample entities are listed (${every.size})")
            for (size in listOf(1, 20, 100)) {
                allPages(EntityFilter(null, null), size, "sample all", maxPages = if (size == 1) 100 else 20)
                blueprints.forEach { bp -> allPages(EntityFilter(bp, null), size, "sample $bp") }
            }
            val sorts = listOf(
                listOf(SortField("identifier", false)),
                listOf(SortField("identifier", true)),
                listOf(SortField("title", true)),
            )
            blueprints.forEach { bp -> sorts.forEach { sort -> allPages(EntityFilter(bp, null), 20, "sample $bp sorted", sort = sort) } }
            listOf("a", "pay", "svc", "checkout", "zzz-nothing").forEach { q ->
                allPages(EntityFilter(null, q), 20, "sample q=$q")
                blueprints.forEach { bp -> allPages(EntityFilter(bp, q), 20, "sample $bp q=$q") }
            }
            // team: every team identifier that is stored on the sample's entities, on Direct blueprints and (workload) Inherited ones.
            val teams = every.flatMap { teamsOf(it.team) }.distinct()
            assertTrue(teams.isNotEmpty(), "the sample carries teams")
            teams.forEach { team ->
                allPages(EntityFilter(null, null, team = team), 20, "sample team=$team")
                listOf("workload", "service", "system").forEach { bp ->
                    allPages(EntityFilter(bp, null, team = team), 20, "sample $bp team=$team")
                }
            }
            every.map { it.identifier }.distinct().forEach { identifier ->
                allPages(EntityFilter(null, null, identifier = identifier), 20, "sample identifier")
            }
            every.forEach { readParity(it.id, "sample ${it.blueprint}/${it.identifier}") }
            readParity(0u, "sample absent id")
            assertNoAbandons("sample ontology")
            assertTrue(cases > 400, "the sample corpus is exercised ($cases cases)")
        } finally {
            try {
                TestEntities.removeInBulk(*entityIdentifiers.toTypedArray())
                TestBlueprints.restoreSystemBlueprints()
                TestBlueprints.removeInBulk(*requests.keys.toTypedArray())
            } finally {
                SampleData.restoreHierarchies(hierarchiesBefore)
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Randomized seeded ontologies, planted verbatim
    // ---------------------------------------------------------------------------------------

    private class Fixture(val blueprints: Map<String, String>, val entities: List<TestEntities.Planted>, val identifiers: List<String>)

    private val relationIds = listOf("r1", "r2", "r3")
    private val terminals =
        listOf("p", "n", "\$team", "\$identifier", "\$title", "\$blueprint", "\$icon", "\$createdAt", "\$updatedAt", "c", "nope")
    private val surrogateToken = "§SURROGATE§"

    private fun relation(target: String, many: Boolean) = RelationDefinition(title = "R", target = target, required = false, many = many)

    private fun entry(from: String, path: List<String>) = buildJsonObject {
        put("fromBlueprint", from)
        put("path", JsonArray(path.map { JsonPrimitive(it) }))
    }

    private fun randomPath(random: Random, max: Int): List<String> = (0 until 1 + random.nextInt(max)).map { relationIds.random(random) }

    private fun randomAggregation(random: Random, own: String, names: List<String>): AggregationPropertyDefinition {
        val target = names.random(random)
        val filters: List<JsonObject>? = when (random.nextInt(6)) {
            0, 1 -> null
            2 -> listOf(entry(own, randomPath(random, 3)))
            3 -> listOf(entry(target, randomPath(random, 3)))
            4 -> listOf(entry(own, randomPath(random, 2)), entry(target, randomPath(random, 3)))
            else -> listOf(buildJsonObject { put("fromBlueprint", target) }, entry(names.random(random), randomPath(random, 2)))
        }
        val spec = if (random.nextBoolean()) {
            AggregationCalculationSpec("entities", "count")
        } else {
            AggregationCalculationSpec("property", listOf("sum", "max", "median").random(random), property = "n")
        }
        val query = when (random.nextInt(4)) {
            0 -> AggregationQuery("and", listOf(buildJsonObject { put("property", "\$team"); put("operator", "isNotEmpty") }))
            1 -> AggregationQuery("or", listOf(buildJsonObject { put("property", "p"); put("operator", "contains"); put("value", "s1") }))
            else -> null
        }
        return AggregationPropertyDefinition(title = "A", target = target, calculationSpec = spec, query = query, pathFilter = filters)
    }

    private fun randomDefinition(random: Random, own: String, names: List<String>): BlueprintDefinition {
        val targets = names + listOf("_team", "_user")
        val relations = mapOf(
            "r1" to relation(targets.random(random), many = false),
            "r2" to relation(targets.random(random), many = true),
            "r3" to relation(names.random(random), many = false),
        )
        val ownership = when (random.nextInt(5)) {
            0, 1 -> null
            2, 3 -> OwnershipDefinition(
                "Inherited",
                path = (0 until 1 + random.nextInt(3)).joinToString(".") { listOf("r1", "r3", "r3", "r2", "zz").random(random) },
            )
            else -> OwnershipDefinition("Direct")
        }
        return BlueprintDefinition(
            schema = BlueprintSchema(
                properties = mapOf(
                    "p" to PropertyDefinition(type = "string"),
                    "n" to PropertyDefinition(type = "number"),
                    "owner" to PropertyDefinition(type = "string", format = "team"),
                    "rev" to PropertyDefinition(type = "string", format = "user"),
                    "tags" to PropertyDefinition(type = "array", items = ArrayItems(type = "string", format = "team")),
                ),
            ),
            relations = relations,
            mirrorProperties = (0 until random.nextInt(4)).associate { index ->
                val hops = (0 until random.nextInt(4)).map { relationIds.random(random) }
                "m$index" to MirrorPropertyDefinition("M", (hops + terminals.random(random)).joinToString("."))
            },
            calculationProperties = if (random.nextInt(3) == 0) {
                mapOf("c" to CalculationPropertyDefinition(title = "C", type = "string", calculation = ".identifier"))
            } else {
                emptyMap()
            },
            aggregationProperties = (0 until random.nextInt(3)).associate { index -> "a$index" to randomAggregation(random, own, names) },
            ownership = ownership,
        )
    }

    private fun hostileValue(random: Random): String = when (random.nextInt(6)) {
        0 -> "ghost"
        1 -> "bad\u0000nul"
        2 -> "x".repeat(300)
        3 -> surrogateToken
        4 -> "ghost-${random.nextInt(9)}"
        else -> ""
    }

    private fun fixture(seed: Int): Fixture {
        val random = Random(seed)
        val names = (0 until 4).map { "np$run${seed}b$it" }
        val teamIds = (1..3).map { "np$run$seed-t$it" }
        val userIds = (1..2).map { "np$run$seed-u$it" }
        val nonAscii = listOf("Ünï$seed", "ΑΣ$seed", "İstanbul$seed")
        val identifiersByBlueprint = names.associateWith { name ->
            (0 until 6 + random.nextInt(8)).map { j ->
                when {
                    random.nextInt(8) == 0 -> nonAscii.random(random) + "-$j"
                    random.nextInt(6) == 0 -> "E$j"
                    else -> "e$j"
                }
            }.distinctBy { it.lowercase() }
        }
        val pool = identifiersByBlueprint.values.flatten() + teamIds + userIds
        fun flipCase(value: String) = if (random.nextInt(6) == 0) value.uppercase().takeIf { it != value } ?: value.lowercase() else value
        fun reference(): String = when {
            random.nextInt(9) == 0 -> hostileValue(random)
            else -> flipCase(pool.random(random))
        }
        fun teamValue(): JsonElement? = when (random.nextInt(4)) {
            0 -> null
            1 -> JsonPrimitive(flipCase((teamIds + "ghost-team").random(random)))
            2 -> JsonArray((0 until 1 + random.nextInt(3)).map { JsonPrimitive(flipCase((teamIds + "ghost-team").random(random))) })
            else -> JsonPrimitive(userIds.random(random))
        }
        val definitions = names.associateWith { randomDefinition(random, it, names) }
        val entities = mutableListOf<TestEntities.Planted>()
        names.forEach { name ->
            identifiersByBlueprint.getValue(name).forEachIndexed { j, identifier ->
                val relations = buildJsonObject {
                    if (random.nextInt(5) != 0) put("r1", reference())
                    put("r2", JsonArray((0 until random.nextInt(5)).map { JsonPrimitive(reference()) }))
                    if (random.nextInt(4) != 0) put("r3", reference())
                }
                val properties = buildJsonObject {
                    put("p", "s$j")
                    put("n", j)
                    put("owner", reference())
                    put("rev", reference())
                    put("tags", JsonArray((0 until random.nextInt(3)).map { JsonPrimitive(reference()) }))
                }
                val document = blueprintJson.encodeToString(EntityDocument(properties, relations)).replace(surrogateToken, "\\ud800")
                val team = teamValue()?.let { blueprintJson.encodeToString(JsonElement.serializer(), it) }
                entities += TestEntities.Planted(name, identifier, document, team = team)
                if (random.nextInt(7) == 0) {
                    entities += TestEntities.Planted(name, identifier.lowercase() + "-gone", document, deleted = true)
                    entities += TestEntities.Planted(name, "${identifier}x", document, deleted = true)
                }
            }
        }
        teamIds.forEach { entities += TestEntities.Planted("_team", it) }
        userIds.forEach { entities += TestEntities.Planted("_user", it) }
        // A soft-deleted twin of a live identifier: an absent target for the live key's spelling... and a deleted team.
        entities += TestEntities.Planted("_team", "np$run$seed-gone", deleted = true)
        return Fixture(
            definitions.mapValues { blueprintJson.encodeToString(BlueprintDefinition.serializer(), it.value) },
            entities,
            identifiersByBlueprint.values.flatten() + teamIds,
        )
    }

    /** Seeds [seeds] planted, compared and removed one after the other (the harness gives a test body a minute: four seeds each). */
    private fun randomParity(seeds: IntRange) = testApplication {
        usePostgresTestcontainer()
        val creator = TestUsers.seed(uniqueEmail("np-random"), "pw")
        for (seed in seeds) {
            val fx = fixture(seed)
            val label = "seed=$seed"
            try {
                TestBlueprints.plant(fx.blueprints, creator)
                TestEntities.plant(fx.entities, creator)
                fx.blueprints.keys.forEach { bp ->
                    val everything = allPages(EntityFilter(bp, null), 5, label)
                    allPages(EntityFilter(bp, null), 1, label, maxPages = 3)
                    allPages(EntityFilter(bp, null), 100, label)
                    allPages(EntityFilter(bp, null), 7, label, sort = listOf(SortField("identifier", true)))
                    allPages(EntityFilter(bp, "e1"), 5, label)
                    allPages(EntityFilter(bp, null, team = "np$run$seed-t1"), 5, label)
                    allPages(EntityFilter(bp, null, team = "NP$run$seed-T2"), 5, label)
                    everything.take(3).forEach { allPages(EntityFilter(bp, null, identifier = it.identifier), 5, label) }
                    everything.forEach { readParity(it.id, "$label ${it.blueprint}/${it.identifier}") }
                }
                assertNoAbandons(label)
            } finally {
                TestEntities.removeInBulk(*fx.entities.map { it.identifier }.toTypedArray())
                TestBlueprints.removeInBulk(*fx.blueprints.keys.toTypedArray())
            }
        }
        assertTrue(cases > 60 * seeds.count(), "the randomized corpus is exercised ($cases cases over $seeds)")
    }

    @Test
    fun `randomized ontologies with hostile references answer identically and never fall back, seeds 1 to 4`() = randomParity(1..4)

    @Test
    fun `randomized ontologies with hostile references answer identically and never fall back, seeds 5 to 8`() = randomParity(5..8)

    @Test
    fun `randomized ontologies with hostile references answer identically and never fall back, seeds 9 to 12`() = randomParity(9..12)

    @Test
    fun `randomized ontologies with hostile references answer identically and never fall back, seeds 13 to 16`() = randomParity(13..16)

    @Test
    fun `randomized ontologies with hostile references answer identically and never fall back, seeds 17 to 20`() = randomParity(17..20)

    @Test
    fun `randomized ontologies with hostile references answer identically and never fall back, seeds 21 to 24`() = randomParity(21..24)

    @Test
    fun `hostile references in a page row are answered as the whole path answers them, without a fallback`() = testApplication {
        usePostgresTestcontainer()
        val creator = TestUsers.seed(uniqueEmail("np-hostile"), "pw")
        val tag = "np$run"
        val target = "${tag}t"
        val source = "${tag}s"
        val definitions = mapOf(
            target to BlueprintDefinition(),
            source to BlueprintDefinition(
                schema = BlueprintSchema(properties = mapOf("owner" to PropertyDefinition(type = "string", format = "team"))),
                relations = mapOf("one" to relation(target, many = false), "many" to relation(target, many = true)),
                mirrorProperties = mapOf("title" to MirrorPropertyDefinition("M", "one.\$title")),
            ),
        ).mapValues { blueprintJson.encodeToString(BlueprintDefinition.serializer(), it.value) }
        val hostile = listOf("bad\u0000nul", "x".repeat(300), surrogateToken, "", "ghost", "Live", "LIVE", "ΑΣ", "ας", "gone")
        val doc = { value: String ->
            blueprintJson.encodeToString(
                EntityDocument(
                    buildJsonObject { put("owner", value) },
                    buildJsonObject { put("one", value); put("many", JsonArray(hostile.map { JsonPrimitive(it) })) },
                ),
            ).replace(surrogateToken, "\\ud800")
        }
        val rows = listOf(
            TestEntities.Planted(target, "live"),
            TestEntities.Planted(target, "ΑΣ"),
            TestEntities.Planted(target, "gone", deleted = true),
        ) + hostile.mapIndexed { index, value -> TestEntities.Planted(source, "row$index", doc(value)) }
        try {
            TestBlueprints.plant(definitions, creator)
            TestEntities.plant(rows, creator)
            allPages(EntityFilter(source, null), 3, "hostile")
            val everything = allPages(EntityFilter(source, null), 100, "hostile")
            assertEquals(hostile.size, everything.size)
            everything.forEach { readParity(it.id, "hostile ${it.identifier}") }
            // The planted rows are the case-variant, soft-deleted, non-ASCII and unstorable references: they were answered, not refused.
            assertTrue(everything.all { it.findings.isNotEmpty() || it.identifier == "row0" }, "the hostile rows report their findings")
            assertNoAbandons("hostile")
        } finally {
            TestEntities.removeInBulk(*rows.map { it.identifier }.toTypedArray())
            TestBlueprints.removeInBulk(*definitions.keys.toTypedArray())
        }
    }

    @Test
    fun `more entities pointing at one than an aggregation counts are cut at the same ones, without a fallback`() = testApplication {
        usePostgresTestcontainer()
        val creator = TestUsers.seed(uniqueEmail("np-fan"), "pw")
        val hub = "np${run}hub"
        val spoke = "np${run}spoke"
        val sum = AggregationPropertyDefinition("S", spoke, AggregationCalculationSpec("property", "sum", "n"))
        val count = AggregationPropertyDefinition("C", spoke, AggregationCalculationSpec("entities", "count"))
        val definitions = mapOf(
            hub to BlueprintDefinition(aggregationProperties = mapOf("sum" to sum, "count" to count)),
            spoke to BlueprintDefinition(
                schema = BlueprintSchema(properties = mapOf("n" to PropertyDefinition(type = "number"))),
                relations = mapOf("r1" to relation(hub, many = false), "r2" to relation(hub, many = true)),
            ),
        )
        // Every third names h1 twice in one list: the repeats take places under the fan-out bound, in the order the rows are stored.
        val spokes = (1..1_100).map { n ->
            val relations = if (n % 3 == 0) """{"r2":["h1","h2","h1"]}""" else """{"r1":"h1"}"""
            TestEntities.Planted(spoke, "s$n", """{"properties":{"n":$n},"relations":$relations}""")
        }
        val hubs = listOf("h1", "h2", "h3").map { TestEntities.Planted(hub, it) }
        try {
            val encoded = definitions.mapValues { blueprintJson.encodeToString(BlueprintDefinition.serializer(), it.value) }
            TestBlueprints.plant(encoded, creator)
            TestEntities.plant(hubs + spokes, creator)
            val rows = allPages(EntityFilter(hub, null), 20, "fan-out").associateBy { it.identifier }
            rows.values.forEach { readParity(it.id, "fan-out ${it.identifier}") }
            val counted = rows.getValue("h1").properties["count"].toString().toInt()
            assertTrue(counted in 500..999, "the bound cut the 1,100 entities ($counted counted)")
            assertEquals("366", rows.getValue("h2").properties["count"].toString())
            assertEquals("0", rows.getValue("h3").properties["count"].toString())
            assertNoAbandons("fan-out")
        } finally {
            TestEntities.removeInBulk(*(hubs + spokes).map { it.identifier }.toTypedArray())
            TestBlueprints.removeInBulk(hub, spoke)
        }
    }
}
