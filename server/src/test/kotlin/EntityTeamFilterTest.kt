package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.entities.EntityFilter
import ch.nokillswit.entities.EntityGraphFilter
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.REFUSED_ESCAPE
import ch.nokillswit.entities.UNCASTABLE_ESCAPE
import ch.nokillswit.entities.errors
import ch.nokillswit.entities.graph
import ch.nokillswit.entities.teamValues
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The `team` filter's SQL predicate (2.76.0, `entities/EntityFilter.kt` `teamPredicate`) against the in-memory ownership walk every
 * answer's `team` comes from (`effectiveTeam`): the rows a filter keeps are exactly the rows whose answered team contains the value, on
 * the list, the graph and the Errors report, shared workspace on and off — over one hop and two, relation values that resolve to
 * nothing, and documents holding escapes `jsonb` refuses. The fold has its own cases in `EntityTest`.
 */
class EntityTeamFilterTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private val page = PageRequest(1, 100, listOf(SortField("identifier", false)))

    private fun single(target: String) = RelationDefinition(title = "R", target = target, required = false, many = false)

    private fun blueprint(id: String, relations: Map<String, RelationDefinition>, ownership: OwnershipDefinition) = BlueprintRequest(
        identifier = id,
        title = "T",
        schema = BlueprintSchema(properties = mapOf("note" to PropertyDefinition(type = "string"))),
        relations = relations,
        ownership = ownership,
    )

    /** Writes a stored document no save would produce, bypassing every check. */
    private suspend fun plant(id: UInt, document: String) {
        suspendTransaction(sharedDatabaseForTests()) {
            EntityService.Entities.update({ EntityService.Entities.id eq id }) { it[EntityService.Entities.document] = document }
        }
    }

    /** Soft-deletes a row other rows still name, which the service refuses. */
    private suspend fun markDeleted(id: UInt) {
        suspendTransaction(sharedDatabaseForTests()) {
            EntityService.Entities.update({ EntityService.Entities.id eq id }) { it[EntityService.Entities.markedAsDeleted] = true }
        }
    }

    @Test
    fun `every short sequence of escapes is castable after the repair, and a castable one is left as it was`() = testApplication {
        usePostgresTestcontainer()
        // Every string of one to four of these pieces, backslash runs and false pairs included, as a JSON string's content: the guard
        // must see all that `jsonb` refuses, the repair must leave none of it, and must not touch what `jsonb` takes.
        val pieces = listOf("""\\""", """\u0000""", """\ud800""", """\uDC00""", "ud800", "udc00", "u0000", """\n""", "a")
        val sql = """
            WITH RECURSIVE piece(p) AS (VALUES ${pieces.joinToString { "('$it')" }}),
            text(n, t) AS (SELECT 1, p FROM piece UNION ALL SELECT n + 1, t || p FROM text, piece WHERE n < 4),
            judged AS (
                SELECT '"' || t || '"' AS raw, regexp_replace('"' || t || '"', '$REFUSED_ESCAPE', ' ', 'g') AS repaired,
                       ('"' || t || '"') ~ '$UNCASTABLE_ESCAPE' AS guarded
                  FROM text
            )
            SELECT count(*), count(*) FILTER (WHERE NOT pg_input_is_valid(raw, 'jsonb')),
                   count(*) FILTER (WHERE NOT guarded AND NOT pg_input_is_valid(raw, 'jsonb')),
                   count(*) FILTER (WHERE NOT pg_input_is_valid(repaired, 'jsonb')),
                   count(*) FILTER (WHERE pg_input_is_valid(raw, 'jsonb') AND repaired <> raw)
              FROM judged
        """.trimIndent()
        val counts = suspendTransaction(sharedDatabaseForTests()) {
            TransactionManager.current().exec(sql, explicitStatementType = StatementType.SELECT) { row ->
                (0..4).map { (row.get(it) as Number).toLong() }
            }!!.toList().single()!!
        }
        assertEquals(9L + 81 + 729 + 6561, counts[0])
        assertTrue(counts[1] > 1_000, "the pieces do make refused texts")
        assertEquals(0L, counts[2], "refused, but not seen by the guard")
        assertEquals(0L, counts[3], "still refused after the repair")
        assertEquals(0L, counts[4], "castable, but changed by the repair")
    }

    @Test
    fun `the filter keeps exactly the rows whose effective team contains the value, on every read`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("team-filter"), "pw")
        val (direct, child, grandchild) = listOf(unique("tf-d"), unique("tf-c"), unique("tf-g"))
        val looped = unique("tf-s")
        val (teamA, teamB) = listOf(unique("tf-team-a"), unique("tf-team-b"))
        val tag = unique("tf")
        val service = TestEntities.service
        val identifiers = mutableListOf(teamA, teamB)

        suspend fun create(blueprint: String, name: String, team: JsonElement? = null, relation: Pair<String, String>? = null): UInt {
            identifiers += "$tag-$name"
            val relations = buildJsonObject { relation?.let { (key, target) -> put(key, "$tag-$target") } }
            return service.create(EntityRequest(blueprint, "$tag-$name", "T", team = team, relations = relations), owner).id
        }
        try {
            TestBlueprints.service.create(blueprint(direct, emptyMap(), OwnershipDefinition("Direct")), owner)
            TestBlueprints.service.create(
                blueprint(child, mapOf("parent" to single(direct)), OwnershipDefinition("Inherited", path = "parent")), owner,
            )
            TestBlueprints.service.create(
                blueprint(grandchild, mapOf("owner" to single(child)), OwnershipDefinition("Inherited", path = "owner.parent")), owner,
            )
            // Its own rows are a hop of its walk, and the path names more than the walk uses: it stops at the first Direct blueprint.
            val loop = mapOf("up" to single(looped), "parent" to single(direct))
            TestBlueprints.service.create(blueprint(looped, loop, OwnershipDefinition("Inherited", path = "up.parent.unused")), owner)
            listOf(teamA, teamB).forEach { service.create(EntityRequest(SYSTEM_TEAM_BLUEPRINT, it, "T"), owner) }
            create(direct, "d1", JsonPrimitive(teamA))
            create(direct, "d2", JsonArray(listOf(JsonPrimitive(teamB), JsonPrimitive(teamA))))
            create(direct, "d\\3", JsonPrimitive(teamB))
            create(direct, "d4")
            create(child, "c1", relation = "parent" to "d1")
            create(child, "c2", relation = "parent" to "d2")
            create(child, "c3", relation = "parent" to "d\\3")
            create(child, "c4", relation = "parent" to "d4")
            create(child, "c5")
            create(grandchild, "g1", relation = "owner" to "c1")
            create(grandchild, "g3", relation = "owner" to "c3")
            create(grandchild, "g5", relation = "owner" to "c5")
            create(looped, "s1", relation = "parent" to "d1")
            create(looped, "s2", relation = "up" to "s1")
            create(looped, "s3", relation = "up" to "s2")
            val gone = create(direct, "gone", JsonPrimitive(teamA))
            create(child, "orphan", relation = "parent" to "gone")
            markDeleted(gone)
            // Escapes `jsonb` refuses beside a relation that still resolves, in the row itself and in the row a walk passes through.
            val nul = create(child, "nul", relation = "parent" to "d1")
            create(grandchild, "through-nul", relation = "owner" to "nul")
            plant(nul, """{"properties":{"note":"a\u0000\u0000b"},"relations":{"parent":"$tag-d1"}}""")
            val surrogate = create(child, "surrogate")
            plant(surrogate, """{"properties":{"note":"\\\ud800 \ud83d\ude00 \\u0000"},"relations":{"parent":"$tag-d\\3"}}""")
            // A literal backslash and `ud800` right before an unpaired low surrogate: not a pair.
            val falsePair = create(child, "false-pair")
            plant(falsePair, """{"properties":{"note":"\\ud800\udc00"},"relations":{"parent":"$tag-d1"}}""")
            // Values that name no entity: another case, a number, a list, and the same identifier broken by a NUL.
            listOf(""""${tag.uppercase()}-D1"""", "5", """["$tag-d1"]""", """"$tag-d\u00001"""").forEachIndexed { i, value ->
                plant(create(child, "stale$i"), """{"properties":{},"relations":{"parent":$value}}""")
            }

            val blueprints = listOf(direct, child, grandchild, looped)
            val answered = blueprints.flatMap { service.list(EntityFilter(it, null), page).items }
            assertEquals(identifiers.size - 3, answered.size, "all but the two teams and the deleted owner")
            val sharedLedger = ReadLedger()
            val shared = TestEntities.tunedService(readLedger = sharedLedger, sharedWorkspace = true)
            for (team in listOf(teamA, teamB, teamA.uppercase(), unique("no-such-team"))) {
                val expected = answered.filter { row -> teamValues(row.team).any { it.equals(team, ignoreCase = true) } }
                for (blueprint in blueprints) {
                    val listed = service.list(EntityFilter(blueprint, null, team), page)
                    val wanted = expected.filter { it.blueprint == blueprint }.map { it.identifier }.toSet()
                    assertEquals(wanted, listed.items.map { it.identifier }.toSet(), "list of $blueprint by $team")
                    assertEquals(wanted.size.toLong(), listed.total)
                }
                val filter = EntityGraphFilter(blueprints, null, team)
                val graph = service.graph(filter)
                assertEquals(expected.map { it.identifier }.toSet(), graph.nodes.map { it.identifier }.toSet(), "graph by $team")
                assertEquals(graph, shared.graph(filter), "shared graph by $team")
                val errors = service.errors(filter, owner)
                assertEquals(expected.size, errors.checkedEntities, "errors by $team")
                assertEquals(errors, shared.errors(filter, owner), "shared errors by $team")
            }
            val ofTeamA = answered.filter { teamA in teamValues(it.team) }.map { it.identifier.removePrefix("$tag-") }.toSet()
            // The walk itself, so the parity above is not vacuous.
            assertEquals(setOf("d1", "d2", "c1", "c2", "g1", "nul", "through-nul", "false-pair", "s2"), ofTeamA)
            val ofTeamB = answered.filter { teamB in teamValues(it.team) }.map { it.identifier.removePrefix("$tag-") }.toSet()
            assertEquals(setOf("d2", "d\\3", "c2", "c3", "g3", "surrogate"), ofTeamB)
            assertTrue(sharedLedger.sharedBytes > 0, "the shared reads used a generation")
        } finally {
            TestEntities.remove(*identifiers.toTypedArray())
            TestBlueprints.remove(looped, grandchild, child, direct)
        }
    }
}
