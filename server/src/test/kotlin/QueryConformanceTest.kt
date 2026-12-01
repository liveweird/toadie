package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintTiers
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.entities.EntityDocument
import ch.nokillswit.entities.GraphBlueprint
import ch.nokillswit.entities.IndexedRow
import ch.nokillswit.entityquery.QueryConformanceReads
import ch.nokillswit.entityquery.InMemoryQueryGraph
import ch.nokillswit.entityquery.MAX_QUERY_BINDINGS
import ch.nokillswit.entityquery.QUERY_META_PROPERTIES
import ch.nokillswit.entityquery.QUERY_NODE_META_PROPERTIES
import ch.nokillswit.entityquery.QueryBudget
import ch.nokillswit.entityquery.QueryConformance
import ch.nokillswit.entityquery.QueryDiagnostic
import ch.nokillswit.entityquery.QueryDiagnosticCodes
import ch.nokillswit.entityquery.QueryGraph
import ch.nokillswit.entityquery.QueryResult
import ch.nokillswit.entityquery.QuerySchema
import ch.nokillswit.entityquery.QueryUse
import ch.nokillswit.entityquery.conformanceReads
import ch.nokillswit.entityquery.parseEntityQuery
import ch.nokillswit.entityquery.runEntityQuery
import ch.nokillswit.entityquery.validateEntityQuery
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The conformance query metas `n.$rules` and `n.$violations` (2.42.0, `entityquery/QueryConformance.kt`) through the pure parser, validator
 * and evaluator — no database. Query texts spell the dollar as `#`. The fixture: services `a` (in ADR-0001 and ADR-0002, violating
 * ADR-0002), `b` (in ADR-0001 only, no violation), `c` (in no rule) and one `cluster` the facts never name.
 */
class QueryConformanceTest {
    private fun q(text: String) = text.replace('#', '$')

    private fun row(blueprint: String, identifier: String) = IndexedRow(
        blueprint, identifier, identifier, null, 1L, 2L,
        EntityDocument(properties = JsonObject(emptyMap()), relations = JsonObject(emptyMap())), null,
    )

    private val peer = RelationDefinition(title = "Peer", target = "service", required = false, many = false)
    private val serviceBp =
        GraphBlueprint("service", "Service", BlueprintDefinition(relations = mapOf("peer" to peer)), emptyMap(), BlueprintTiers())
    private val clusterBp = GraphBlueprint("cluster", "Cluster", BlueprintDefinition(), emptyMap(), BlueprintTiers())
    private val blueprints = listOf(serviceBp, clusterBp).associateBy { it.identifier }
    private val rows = listOf(row("service", "a"), row("service", "b"), row("service", "c"), row("cluster", "k"))
    private val schema = QuerySchema(blueprints, emptySet())

    private val facts = QueryConformance(
        rulesByEntity = mapOf(("service" to "a") to listOf("ADR-0001", "ADR-0002"), ("service" to "b") to listOf("ADR-0001")),
        violationsByEntity = mapOf(("service" to "a") to listOf("ADR-0002")),
    )

    private fun run(text: String, conformance: QueryConformance = facts): QueryResult = runBlocking {
        runEntityQuery(q(text), InMemoryQueryGraph(rows, blueprints, emptySet(), conformance), QueryBudget(60_000, MAX_QUERY_BINDINGS))
    }

    private fun QueryResult.ids(): Set<String> = this.rows.map { it.row.identifier }.toSet()

    private fun diagnostics(text: String, use: QueryUse = QueryUse.READ): List<QueryDiagnostic> =
        validateEntityQuery(parseEntityQuery(q(text)), schema, use)

    // --- validator ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `both metas are accepted on a node variable, in an inline map and inside EXISTS`() {
        assertEquals(emptyList(), diagnostics("MATCH (s:service) WHERE 'ADR-0001' IN s.#rules RETURN s"))
        assertEquals(emptyList(), diagnostics("MATCH (s:service) WHERE 'ADR-0002' IN s.#violations RETURN s"))
        assertEquals(emptyList(), diagnostics("MATCH (s:service {#rules: ['ADR-0001']}) RETURN s"))
        assertEquals(
            emptyList(),
            diagnostics("MATCH (s:service) WHERE EXISTS { (s)-[:peer]->(t:service) WHERE 'ADR-0001' IN t.#rules } RETURN s"),
        )
    }

    @Test
    fun `the metas stay out of the shared meta set and are refused on an edge variable`() {
        assertTrue(
            "\$rules" !in QUERY_META_PROPERTIES && "\$violations" !in QUERY_META_PROPERTIES,
            "aggregation rules must never read conformance",
        )
        assertTrue("\$rules" in QUERY_NODE_META_PROPERTIES && "\$violations" in QUERY_NODE_META_PROPERTIES)
        val refused = diagnostics("MATCH (a)-[r:peer]->(b) WHERE 'x' IN r.#rules RETURN a")
        assertEquals(listOf(QueryDiagnosticCodes.RELATIONSHIP_VARIABLE_REFERENCE), refused.map { it.code })
    }

    @Test
    fun `a scope query reading either meta is UNSUPPORTED with the position of the operand`() {
        val onOperand = diagnostics("MATCH (s:service)\nWHERE 'ADR-0001' IN s.#rules\nRETURN s", QueryUse.SCOPE)
        assertEquals(listOf(QueryDiagnosticCodes.UNSUPPORTED), onOperand.map { it.code })
        assertEquals(2, onOperand.single().line)
        assertTrue("\$rules" in onOperand.single().message)
        val violations = diagnostics("MATCH (s:service) WHERE s.#violations IS NOT NULL RETURN s", QueryUse.SCOPE)
        assertEquals(listOf(QueryDiagnosticCodes.UNSUPPORTED), violations.map { it.code })
        // An inline map and an EXISTS block are refused too, and the same text is fine as an ordinary read.
        assertEquals(1, diagnostics("MATCH (s:service {#rules: []}) RETURN s", QueryUse.SCOPE).size)
        val inExists = "MATCH (s:service) WHERE EXISTS { (s)-[:peer]->(t) WHERE t.#violations = [] } RETURN s"
        assertEquals(1, diagnostics(inExists, QueryUse.SCOPE).size)
        assertEquals(emptyList(), diagnostics("MATCH (s:service {#rules: []}) RETURN s", QueryUse.READ))
        // A scope that reads neither is untouched, the tier metas included.
        assertEquals(emptyList(), diagnostics("MATCH (s:service) WHERE s.#tier IS NULL RETURN s", QueryUse.SCOPE))
    }

    @Test
    fun `a typo of a conformance meta is suggested the meta on a read, never under SCOPE`() {
        val text = "MATCH (s:service) WHERE s.#rulez = [] RETURN s"
        assertEquals(listOf("\$rules"), diagnostics(text, QueryUse.READ).map { it.suggestion })
        assertEquals(listOf(null), diagnostics(text, QueryUse.SCOPE).map { it.suggestion })
    }

    // --- conformanceReads --------------------------------------------------------------------------------------------------------

    private fun reads(text: String) = parseEntityQuery(q(text)).conformanceReads()

    @Test
    fun `conformanceReads sees a meta wherever the query can read one and nowhere else`() {
        assertEquals(QueryConformanceReads(rules = false, violations = false), reads("MATCH (s:service) WHERE s.#tier = 1 RETURN s"))
        assertTrue(reads("MATCH (s:service) RETURN s").isEmpty)
        assertEquals(QueryConformanceReads(rules = true, violations = false), reads("MATCH (s:service) WHERE 'x' IN s.#rules RETURN s"))
        assertEquals(
            QueryConformanceReads(rules = false, violations = true),
            reads("MATCH (s:service) WHERE NOT 'x' IN s.#violations RETURN s"),
        )
        assertEquals(
            QueryConformanceReads(rules = true, violations = true),
            reads("MATCH (s:service) WHERE s.#rules = [] OR s.#violations = [] RETURN s"),
        )
        // an inline map, an OPTIONAL MATCH's WHERE and an EXISTS block's own WHERE and pattern map
        assertEquals(QueryConformanceReads(rules = true, violations = false), reads("MATCH (s:service {#rules: []}) RETURN s"))
        assertEquals(
            QueryConformanceReads(rules = false, violations = true),
            reads("MATCH (s:service) OPTIONAL MATCH (s)-[:peer]->(t) WHERE t.#violations <> [] RETURN s"),
        )
        assertEquals(
            QueryConformanceReads(rules = true, violations = false),
            reads("MATCH (s:service) WHERE EXISTS { (s)-[:peer]->(t:service {#rules: ['x']}) } RETURN s"),
        )
        assertEquals(
            QueryConformanceReads(rules = false, violations = true),
            reads("MATCH (s:service) WHERE EXISTS { (s)-[:peer]->(t) WHERE t.#violations IS NULL } RETURN s"),
        )
    }

    // --- evaluator ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `IN works in both directions and a missing entity has an empty array`() {
        assertEquals(setOf("a", "b"), run("MATCH (s:service) WHERE 'ADR-0001' IN s.#rules RETURN s").ids())
        assertEquals(setOf("a"), run("MATCH (s:service) WHERE 'ADR-0002' IN s.#violations RETURN s").ids())
        // the list on the left of a scalar is the other spelling of the same membership
        assertEquals(setOf("a"), run("MATCH (s:service) WHERE s.#rules IN 'ADR-0002' RETURN s").ids())
        assertEquals(emptySet(), run("MATCH (s:service) WHERE 'ADR-9999' IN s.#rules RETURN s").ids())
        assertEquals(setOf("c", "b"), run("MATCH (s:service) WHERE s.#violations = [] RETURN s").ids())
        assertEquals(setOf("c"), run("MATCH (s:service) WHERE s.#rules = [] RETURN s").ids())
    }

    @Test
    fun `the metas are never NULL and keep ascending order`() {
        assertEquals(emptySet(), run("MATCH (n) WHERE n.#rules IS NULL RETURN n").ids())
        assertEquals(setOf("a", "b", "c", "k"), run("MATCH (n) WHERE n.#violations IS NOT NULL RETURN n").ids())
        assertEquals(setOf("a"), run("MATCH (s:service) WHERE s.#rules = ['ADR-0001', 'ADR-0002'] RETURN s").ids())
        assertEquals(emptySet(), run("MATCH (s:service) WHERE s.#rules = ['ADR-0002', 'ADR-0001'] RETURN s").ids())
        // a blueprint the facts never name has the empty array too
        assertEquals(setOf("k"), run("MATCH (n:cluster) WHERE n.#rules = [] RETURN n").ids())
    }

    @Test
    fun `an inline map compares the whole array`() {
        assertEquals(setOf("b"), run("MATCH (s:service {#rules: ['ADR-0001']}) RETURN s").ids())
        assertEquals(setOf("c", "b"), run("MATCH (s:service {#violations: []}) RETURN s").ids())
    }

    @Test
    fun `no facts means every entity has empty arrays`() {
        assertEquals(emptySet(), run("MATCH (s:service) WHERE 'ADR-0001' IN s.#rules RETURN s", QueryConformance.NONE).ids())
        assertEquals(setOf("a", "b", "c"), run("MATCH (s:service) WHERE s.#violations = [] RETURN s", QueryConformance.NONE).ids())
        assertFalse(QueryConformance.NONE.rules("service" to "a").isNotEmpty())
    }

    @Test
    fun `an optional slot is bound for some rows and unbound for others, and the meta reads only where it is bound`() {
        // d -> b (b is in ADR-0001), e -> c (c is in no rule), and a, b, c, k have no peer: `t` binds for d alone once the
        // extension's WHERE has filtered, and stays unbound for e (filtered out) and for every row with no peer at all.
        fun linked(id: String, to: String?) = IndexedRow(
            "service", id, id, null, 1L, 2L,
            EntityDocument(JsonObject(emptyMap()), JsonObject(to?.let { mapOf("peer" to JsonPrimitive(it)) } ?: emptyMap())), null,
        )
        val linkedRows = listOf(linked("b", null), linked("c", null), linked("d", "b"), linked("e", "c"), linked("f", null))
        val graph = InMemoryQueryGraph(linkedRows, blueprints, emptySet(), facts)
        val budget = QueryBudget(60_000, MAX_QUERY_BINDINGS)
        val inRule = "MATCH (s:service) OPTIONAL MATCH (s)-[:peer]->(t) WHERE 'ADR-0001' IN t.#rules RETURN"
        assertEquals(setOf("b"), runBlocking { runEntityQuery(q("$inRule t"), graph, budget) }.ids(), "bound for d alone")
        val anchors = runBlocking { runEntityQuery(q("$inRule s"), graph, budget) }.ids()
        assertEquals(setOf("b", "c", "d", "e", "f"), anchors, "the anchors stay")
        // The same meta on an unbound slot is absent, never an error: a null anchor extends nothing, so nothing is evaluated.
        val unmatched = "MATCH (s:service) OPTIONAL MATCH (s)-[:peer]->(t) OPTIONAL MATCH (t)-[:peer]->(u) " +
            "WHERE u.#violations = [] RETURN u"
        assertEquals(emptySet(), runBlocking { runEntityQuery(q(unmatched), graph, budget) }.ids())
    }

    @Test
    fun `a graph built without facts is the default and the metas answer arrays`() {
        val graph: QueryGraph = InMemoryQueryGraph(rows, blueprints, emptySet())
        val budget = QueryBudget(60_000, MAX_QUERY_BINDINGS)
        val found = runBlocking { runEntityQuery(q("MATCH (s:service) WHERE s.#rules = [] RETURN s"), graph, budget) }
        assertEquals(setOf("a", "b", "c"), found.ids())
    }
}
