package ch.nokillswit

import ch.nokillswit.conformance.ConformanceStatus
import ch.nokillswit.conformance.CurrentRecord
import ch.nokillswit.conformance.SEVERITY_THEN_IDENTIFIER
import ch.nokillswit.conformance.conformanceStatus
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

/** The status function (section 5.4) branch by branch, and the record order of 6.7. Pure: no database. */
class ConformanceStatusTest {
    private val today = LocalDate.parse("2026-12-01")

    @Test
    fun `a record that left scope is closed whatever its rule says`() {
        assertEquals(ConformanceStatus.CLOSED, conformanceStatus(leftAt = 5, ruleStatus = "ACTIVE", complyBy = null, today = today))
        assertEquals(ConformanceStatus.CLOSED, conformanceStatus(5, "ACTIVE", today.plusDays(30), today))
    }

    @Test
    fun `a record of a rule that is not ACTIVE is closed`() {
        listOf("EXPIRED", "WITHDRAWN", "SUPERSEDED", "DRAFT", "active").forEach {
            assertEquals(ConformanceStatus.CLOSED, conformanceStatus(null, it, today.plusDays(30), today), it)
        }
    }

    @Test
    fun `an open record with no results is UNKNOWN without a grace period`() {
        assertEquals(ConformanceStatus.UNKNOWN, conformanceStatus(null, "ACTIVE", null, today))
    }

    @Test
    fun `an open record is ADOPTING until complyBy, the day itself included, and UNKNOWN after`() {
        assertEquals(ConformanceStatus.ADOPTING, conformanceStatus(null, "ACTIVE", today.plusDays(1), today))
        assertEquals(ConformanceStatus.ADOPTING, conformanceStatus(null, "ACTIVE", today, today), "today == complyBy is still grace")
        assertEquals(ConformanceStatus.UNKNOWN, conformanceStatus(null, "ACTIVE", today.minusDays(1), today))
    }

    private fun record(identifier: String, status: ConformanceStatus, blueprint: String = "bp", id: Long = 1) =
        CurrentRecord(id, blueprint, identifier, identifier, 0, emptyList(), status)

    @Test
    fun `records are ordered worst status first, then by identifier`() {
        val rows = listOf(
            record("a", ConformanceStatus.COMPLIANT),
            record("z", ConformanceStatus.NON_COMPLIANT),
            record("b", ConformanceStatus.EXEMPT),
            record("c", ConformanceStatus.STALE),
            record("y", ConformanceStatus.NON_COMPLIANT),
            record("d", ConformanceStatus.ADOPTING),
            record("e", ConformanceStatus.UNKNOWN),
        )
        assertEquals(
            listOf("y", "z", "c", "e", "d", "b", "a"),
            rows.sortedWith(SEVERITY_THEN_IDENTIFIER).map { it.identifier },
        )
    }

    @Test
    fun `equal identifiers fall back to blueprint then id so the order is total`() {
        val rows = listOf(
            record("same", ConformanceStatus.UNKNOWN, "b", 3),
            record("Same", ConformanceStatus.UNKNOWN, "a", 2),
            record("same", ConformanceStatus.UNKNOWN, "a", 1),
        )
        // Lowercase-equal identifiers: the raw ("Same" before "same"), then the blueprint, decide.
        assertEquals(listOf(2L, 1L, 3L), rows.sortedWith(SEVERITY_THEN_IDENTIFIER).map { it.entityId })
    }
}
