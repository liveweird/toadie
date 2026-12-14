package ch.nokillswit

import ch.nokillswit.blueprints.AggregationCalculationSpec
import ch.nokillswit.blueprints.AggregationPropertyDefinition
import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.MirrorPropertyDefinition
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.entities.ComputedSubject
import ch.nokillswit.entities.EntityDocument
import ch.nokillswit.entities.EntityIndex
import ch.nokillswit.entities.EntityRowView
import ch.nokillswit.entities.Inbound
import ch.nokillswit.entities.IndexedRow
import ch.nokillswit.entities.JqEvaluator
import ch.nokillswit.entities.RowLookup
import ch.nokillswit.entities.asOwned
import ch.nokillswit.entities.computedProperties
import ch.nokillswit.entities.effectiveTeam
import ch.nokillswit.entities.entityFindings
import ch.nokillswit.entities.hopTargetIdentifiers
import ch.nokillswit.entities.inboundAggregationBlueprints
import ch.nokillswit.entities.probeComputedLookups
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The pure completeness proof behind the narrowed list/read (2.60.0, `.claude/docs/security.md` "A page or single read fetches only the
 * rows its answer consults"): over randomized ontologies and rows, EVERY lookup the response's own functions make for a row — its
 * effective team, [computedProperties] and [entityFindings] — is one `probeComputedLookups` (plus the same effective team and findings)
 * made too, or concerns a blueprint [inboundAggregationBlueprints] loads whole. The narrowed read fetches what the probe names, so a lookup
 * the probe missed would be a row the response asked for and never got. No database: a full in-memory index answers both runs, which is
 * what makes the two question sets comparable; the adaptive rounds over a partial index are exercised by `EntityNarrowReadParityTest`.
 */
class EntityProbeCompletenessTest {

    private val blueprintNames = listOf("svc", "sys", "dom", "dep", "grp")
    private val teamBlueprint = "_team"
    private val userBlueprint = "_user"

    /** Records every question: a content lookup (`row`), an existence check (`exists`) or an inbound read (`in`, by source blueprint). */
    private class Recorder(private val rows: Map<Pair<String, String>, IndexedRow>) : EntityIndex {
        val asked = linkedSetOf<String>()
        private val inboundMap: Map<Pair<String, String>, List<Inbound>> by lazy { buildInbound() }

        lateinit var definitions: Map<String, BlueprintDefinition>

        private fun buildInbound(): Map<Pair<String, String>, List<Inbound>> {
            val result = linkedMapOf<Pair<String, String>, MutableList<Inbound>>()
            rows.values.forEach { source ->
                definitions[source.blueprint]?.relations.orEmpty().forEach { (relationId, relation) ->
                    hopTargetIdentifiers(source.relations[relationId], relation.many).forEach { value ->
                        result.getOrPut(relation.target to value) { mutableListOf() } += Inbound(source, relationId)
                    }
                }
            }
            return result
        }

        override fun row(blueprint: String, identifier: String): EntityRowView? {
            asked += "row:$blueprint:$identifier"
            return rows[blueprint to identifier]
        }

        override fun inbound(blueprint: String, identifier: String): List<Inbound> = error("an aggregation asks inboundFrom, never inbound")

        override fun inboundFrom(blueprint: String, identifier: String, sourceBlueprint: String, relationId: String?): List<Inbound> {
            asked += "in:$sourceBlueprint:$blueprint:$identifier"
            return inboundMap[blueprint to identifier].orEmpty()
                .filter { it.source.blueprint == sourceBlueprint && (relationId == null || it.relationId == relationId) }
        }

        override val rowLookup: RowLookup = { bp, id -> row(bp, id)?.asOwned() }

        val targetExists: (String, String) -> Boolean = { bp, id ->
            asked += "exists:$bp:$id"
            (bp to id) in rows
        }
    }

    private fun relation(target: String, many: Boolean) = RelationDefinition(title = "R", target = target, required = false, many = many)

    private fun count(target: String, pathFilter: List<JsonObject>?) = AggregationPropertyDefinition(
        title = "A", target = target, calculationSpec = AggregationCalculationSpec("entities", "count"), pathFilter = pathFilter,
    )

    private fun entry(from: String, path: List<String>) = buildJsonObject {
        put("fromBlueprint", from)
        put("path", JsonArray(path.map { JsonPrimitive(it) }))
    }

    private fun randomDefinitions(random: Random): Map<String, BlueprintDefinition> {
        val relationIds = listOf("r1", "r2", "r3")
        val shells = blueprintNames.associateWith { relationIds.associateWith { blueprintNames.random(random) to random.nextBoolean() } }
        return blueprintNames.associateWith { name ->
            val relations = shells.getValue(name).mapValues { (_, shell) -> relation(shell.first, shell.second) }
            val singleRelations = relations.filterValues { !it.many }.keys.toList()
            val inherited = singleRelations.isNotEmpty() && random.nextInt(3) == 0
            BlueprintDefinition(
                schema = BlueprintSchema(
                    properties = mapOf(
                        "p" to PropertyDefinition(type = "string"),
                        "owner" to PropertyDefinition(type = "string", format = if (random.nextBoolean()) "team" else "user"),
                        "owners" to PropertyDefinition(type = "array", items = ch.nokillswit.blueprints.ArrayItems(type = "string")),
                    ),
                ),
                relations = relations,
                mirrorProperties = (0 until random.nextInt(3)).associate {
                    "m$it" to MirrorPropertyDefinition("M", randomMirrorPath(random, relationIds))
                },
                aggregationProperties = (0 until random.nextInt(3)).associate { "a$it" to randomAggregation(random, name, relationIds) },
                ownership = if (inherited) {
                    val path = (0 until 1 + random.nextInt(3)).joinToString(".") { relationIds.random(random) }
                    OwnershipDefinition("Inherited", path = path)
                } else {
                    null
                },
            )
        }
    }

    private fun randomMirrorPath(random: Random, relationIds: List<String>): String {
        val hops = (0 until random.nextInt(4)).map { relationIds.random(random) }
        val terminal = listOf("p", "\$team", "\$identifier", "\$title").random(random)
        return (hops + terminal).joinToString(".")
    }

    private fun randomAggregation(random: Random, own: String, relationIds: List<String>): AggregationPropertyDefinition {
        val target = blueprintNames.random(random)
        val filters = when (random.nextInt(4)) {
            0 -> null
            1 -> listOf(entry(own, (0 until 1 + random.nextInt(3)).map { relationIds.random(random) }))
            2 -> listOf(entry(target, (0 until 1 + random.nextInt(3)).map { relationIds.random(random) }))
            else -> listOf(
                entry(own, listOf(relationIds.random(random))),
                entry(target, listOf(relationIds.random(random), relationIds.random(random))),
            )
        }
        return count(target, filters)
    }

    private fun randomValue(random: Random, many: Boolean, pool: List<String>): JsonElement? = when {
        random.nextInt(5) == 0 -> null
        many -> JsonArray((0 until random.nextInt(4)).map { JsonPrimitive(pool.random(random)) })
        else -> JsonPrimitive(pool.random(random))
    }

    private fun randomRows(random: Random, definitions: Map<String, BlueprintDefinition>): Map<Pair<String, String>, IndexedRow> {
        val identifiers = (1..4).map { "e$it" } + "dangling"
        val rows = linkedMapOf<Pair<String, String>, IndexedRow>()
        (blueprintNames + teamBlueprint + userBlueprint).forEach { name ->
            (1..4).filter { random.nextInt(4) != 0 }.forEach { n ->
                val id = "e$n"
                val definition = definitions[name]
                val relations = buildJsonObject {
                    definition?.relations.orEmpty().forEach { (relationId, relation) ->
                        randomValue(random, relation.many, identifiers)?.let { put(relationId, it) }
                    }
                }
                val team = if (random.nextBoolean()) JsonPrimitive(identifiers.random(random)) else null
                rows[name to id] = IndexedRow(name, id, id, null, 1, 2, EntityDocument(JsonObject(emptyMap()), relations), team)
            }
        }
        return rows
    }

    private fun storedDocument(random: Random, row: IndexedRow, identifiers: List<String>): EntityDocument {
        val properties = buildJsonObject {
            put("owner", identifiers.random(random))
            put("owners", JsonArray((0 until random.nextInt(3)).map { JsonPrimitive(identifiers.random(random)) }))
        }
        return EntityDocument(properties, row.document.relations)
    }

    @Test
    fun `every lookup the response makes is one the probe makes, or concerns a whole-loaded blueprint`() {
        val identifiers = (1..4).map { "e$it" } + "dangling"
        val jq = JqEvaluator()
        var subjects = 0
        var asks = 0
        for (seed in 1..400) {
            val random = Random(seed)
            val definitions = randomDefinitions(random)
            val rows = randomRows(random, definitions)
            rows.values.filter { it.blueprint in definitions }.forEach { stored ->
                val definition = definitions.getValue(stored.blueprint)
                val document = storedDocument(random, stored, identifiers)

                val real = Recorder(rows).also { it.definitions = definitions }
                val team = effectiveTeam(stored.team, document, definition, definitions, real.rowLookup)
                val subject = ComputedSubject(
                    stored.blueprint, stored.identifier, stored.title, null, team, document, stored.createdAt, stored.updatedAt,
                )
                runBlocking { computedProperties(subject, definition, definitions, real, jq, now = 1_000L) }
                entityFindings(document, definition, real.targetExists, stored.team)

                val probe = Recorder(rows).also { it.definitions = definitions }
                val probeTeam = effectiveTeam(stored.team, document, definition, definitions, probe.rowLookup)
                entityFindings(document, definition, probe.targetExists, stored.team)
                probeComputedLookups(subject.copy(team = probeTeam), definition, definitions, probe)

                val whole = inboundAggregationBlueprints(definition, definitions)
                // A probe content lookup (`row:`) may stand in for a real existence check (`exists:`) of the same key, never the reverse.
                real.asked.filter { !covered(it, probe.asked) && !concernsWhole(it, whole) }.let { missed ->
                    assertTrue(
                        missed.isEmpty(),
                        "seed $seed ${stored.blueprint}/${stored.identifier}: the response asked ${missed.take(5)} the probe did not",
                    )
                }
                subjects++
                asks += real.asked.size
            }
        }
        assertTrue(subjects > 1000 && asks > 1000, "the fixtures exercise the lookups ($subjects subjects, $asks asks)")
    }

    private fun covered(asked: String, probeAsked: Set<String>): Boolean =
        asked in probeAsked || (asked.startsWith("exists:") && "row:${asked.removePrefix("exists:")}" in probeAsked)

    /** An `in:` question concerns its SOURCE blueprint, a `row:` one its own blueprint. */
    private fun concernsWhole(asked: String, whole: Set<String>): Boolean {
        val parts = asked.split(':')
        return parts[1] in whole
    }
}
