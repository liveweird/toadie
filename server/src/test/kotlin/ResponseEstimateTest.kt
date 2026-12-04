package ch.nokillswit

import ch.nokillswit.entities.EntityErrorRow
import ch.nokillswit.entities.EntityErrorsReport
import ch.nokillswit.entities.EntityFinding
import ch.nokillswit.entities.EntityGraph
import ch.nokillswit.entities.EntityGraphEdge
import ch.nokillswit.entities.EntityGraphNode
import ch.nokillswit.entities.errorsResponseEstimate
import ch.nokillswit.entities.estimatedFindingsBytes
import ch.nokillswit.entities.graphResponseEstimate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The response DTO estimates the graph and Errors bodies charge after `recycle()` (2.47.0): a fixed figure per node/edge/row plus the
 * strings the DTO really keeps, at two bytes per char — a long title weighs more than a short one. Pure.
 */
class ResponseEstimateTest {
    private fun node(title: String) = EntityGraphNode("1", 1u, "service", "Service", "checkout", title, icon = "Cloud", findings = 0)

    @Test
    fun `a graph node weighs its strings, two bytes a char`() {
        val short = graphResponseEstimate(EntityGraph(listOf(node("a")), emptyList()))
        val long = graphResponseEstimate(EntityGraph(listOf(node("a".repeat(201))), emptyList()))
        assertEquals(2L * 200, long - short)
        assertTrue(short > 2L * ("1".length + "checkout".length + "Cloud".length))
    }

    @Test
    fun `an edge weighs its ids and relation`() {
        val edge = EntityGraphEdge("service:a", "service:b", "dependsOn", listOf("composition"), ownership = false)
        val empty = graphResponseEstimate(EntityGraph(emptyList(), emptyList()))
        val one = graphResponseEstimate(EntityGraph(emptyList(), listOf(edge)))
        assertEquals(0L, empty)
        assertTrue(one >= 2L * ("service:a".length + "service:b".length + "dependsOn".length + "composition".length))
    }

    @Test
    fun `an Errors row weighs its identifier, title, team and findings`() {
        fun row(title: String, findings: List<EntityFinding>) =
            EntityErrorRow(1u, 1u, "service", "Service", "checkout", title, listOf("payments"), findings)

        fun report(row: EntityErrorRow) =
            EntityErrorsReport(entities = listOf(row), checkedEntities = 1, checkedBlueprints = 0, checkedSavedQueries = 0)

        val findings = listOf(EntityFinding("REQUIRED_MISSING", "properties.x", "Required property 'x' is missing"))
        val base = errorsResponseEstimate(report(row("t", findings)))
        assertEquals(2L * 100, errorsResponseEstimate(report(row("t".repeat(101), findings))) - base)
        val without = errorsResponseEstimate(report(row("t", emptyList())))
        assertEquals(estimatedFindingsBytes(findings) - estimatedFindingsBytes(emptyList()), base - without)
    }
}
