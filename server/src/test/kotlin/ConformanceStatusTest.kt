package ch.nokillswit

import ch.nokillswit.conformance.ConformanceMode
import ch.nokillswit.conformance.ConformanceStanding
import ch.nokillswit.conformance.ConformanceStatus
import ch.nokillswit.conformance.ConformanceVerdict
import ch.nokillswit.conformance.CurrentRecord
import ch.nokillswit.conformance.SEVERITY_THEN_IDENTIFIER
import ch.nokillswit.conformance.LatestVerdict
import ch.nokillswit.conformance.RecordFacts
import ch.nokillswit.conformance.RuleFacts
import ch.nokillswit.conformance.conformanceStatus
import ch.nokillswit.conformance.utcDate
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** An arbitrary instant for a record whose entry time the case does not read. */
private const val DAY0 = 1_000L

/** The status function (section 5.4, phase 2's MANUAL branch included) branch by branch, and the record order of 6.7. Pure. */
class ConformanceStatusTest {
    private fun open(enteredAt: Long = DAY0) = RecordFacts(leftAt = null, enteredAt = enteredAt)

    private fun automated(complyBy: String? = null, status: String = "ACTIVE") =
        RuleFacts(status, ConformanceMode.AUTOMATED, complyBy?.let(LocalDate::parse), cadenceDays = null)

    private fun manual(cadence: Int = 90, complyBy: String? = null, status: String = "ACTIVE") =
        RuleFacts(status, ConformanceMode.MANUAL, complyBy?.let(LocalDate::parse), cadence)

    private fun at(date: String, millisIntoDay: Long = 0): Long =
        LocalDate.parse(date).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() + millisIntoDay

    private fun verdict(v: ConformanceVerdict, date: String, millisIntoDay: Long = 0) = LatestVerdict(v, at(date, millisIntoDay))

    private val pass = ConformanceVerdict.PASS
    private val fail = ConformanceVerdict.FAIL

    /** The standing on [on] (default: 2026-12-01). */
    private fun standing(record: RecordFacts, rule: RuleFacts, latest: LatestVerdict?, on: String = "2026-12-01") =
        conformanceStatus(record, rule, latest, LocalDate.parse(on))

    private fun assertStanding(status: ConformanceStatus, dueOn: String?, actual: ConformanceStanding, message: String? = null) {
        assertEquals(status, actual.status, message)
        assertEquals(dueOn?.let(LocalDate::parse), actual.dueOn, message)
    }

    // -- Closed -------------------------------------------------------------------------------------

    @Test
    fun `a record that left scope is closed whatever its rule says`() {
        val left = RecordFacts(leftAt = 5, enteredAt = DAY0)
        assertStanding(ConformanceStatus.CLOSED, null, standing(left, automated(), null))
        assertStanding(ConformanceStatus.CLOSED, null, standing(left, automated("2026-12-31"), null))
        assertStanding(ConformanceStatus.CLOSED, null, standing(left, manual(), verdict(pass, "2026-12-01")))
    }

    @Test
    fun `a record of a rule that is not ACTIVE is closed`() {
        listOf("EXPIRED", "WITHDRAWN", "SUPERSEDED", "DRAFT", "active").forEach {
            assertStanding(ConformanceStatus.CLOSED, null, standing(open(), automated("2026-12-31", it), null), it)
            assertStanding(ConformanceStatus.CLOSED, null, standing(open(), manual(status = it), verdict(pass, "2026-12-01")), it)
        }
    }

    // -- AUTOMATED: nothing judges it yet ------------------------------------------------------------

    @Test
    fun `an open AUTOMATED record with no results is UNKNOWN without a grace period`() {
        assertStanding(ConformanceStatus.UNKNOWN, null, standing(open(), automated(), null))
    }

    @Test
    fun `an open AUTOMATED record is ADOPTING until complyBy, the day itself included, and UNKNOWN after`() {
        assertStanding(ConformanceStatus.ADOPTING, null, standing(open(), automated("2026-12-02"), null))
        val onTheDay = standing(open(), automated("2026-12-01"), null)
        assertStanding(ConformanceStatus.ADOPTING, null, onTheDay, "today == complyBy is still grace")
        assertStanding(ConformanceStatus.UNKNOWN, null, standing(open(), automated("2026-11-30"), null))
    }

    @Test
    fun `an AUTOMATED record never reads an attestation, and never has a due date`() {
        assertStanding(ConformanceStatus.UNKNOWN, null, standing(open(), automated(), verdict(fail, "2026-12-01")))
        assertStanding(ConformanceStatus.UNKNOWN, null, standing(open(), automated(), verdict(pass, "2026-12-01")))
    }

    // -- MANUAL: the first review --------------------------------------------------------------------

    @Test
    fun `a MANUAL record never reviewed is due its cadence after entering, UNKNOWN until the day after`() {
        val entered = open(at("2026-12-01", millisIntoDay = 13 * 3_600_000L))
        assertStanding(ConformanceStatus.UNKNOWN, "2027-03-01", standing(entered, manual(90), null))
        // The due day itself is on time; STALE starts at 00:00 UTC the day after.
        assertStanding(ConformanceStatus.UNKNOWN, "2027-03-01", standing(entered, manual(90), null, "2027-03-01"))
        assertStanding(ConformanceStatus.STALE, "2027-03-01", standing(entered, manual(90), null, "2027-03-02"))
    }

    @Test
    fun `the first review is due the later of complyBy and entry plus cadence`() {
        val entered = open(at("2026-12-01"))
        // complyBy before entry + cadence (2027-03-01): the cadence decides.
        val early = manual(90, "2027-02-01")
        assertStanding(ConformanceStatus.ADOPTING, "2027-03-01", standing(entered, early, null, "2027-02-01"))
        assertStanding(ConformanceStatus.UNKNOWN, "2027-03-01", standing(entered, early, null, "2027-02-02"))
        // complyBy after it: complyBy decides, and the whole stretch to it is grace.
        val late = manual(90, "2027-06-30")
        assertStanding(ConformanceStatus.ADOPTING, "2027-06-30", standing(entered, late, null, "2027-03-02"))
        assertStanding(ConformanceStatus.ADOPTING, "2027-06-30", standing(entered, late, null, "2027-06-30"))
        assertStanding(ConformanceStatus.STALE, "2027-06-30", standing(entered, late, null, "2027-07-01"))
        // complyBy exactly on entry + cadence: either reading gives the same date.
        assertStanding(ConformanceStatus.ADOPTING, "2027-03-01", standing(entered, manual(90, "2027-03-01"), null))
    }

    // -- MANUAL: after a review ----------------------------------------------------------------------

    @Test
    fun `a PASS is COMPLIANT until its cadence is over and the next due date counts from the review day`() {
        val reviewed = verdict(pass, "2027-02-10")
        val entered = open(at("2026-12-01"))
        assertStanding(ConformanceStatus.COMPLIANT, "2027-05-11", standing(entered, manual(90), reviewed, "2027-02-10"))
        val dueDay = standing(entered, manual(90), reviewed, "2027-05-11")
        assertStanding(ConformanceStatus.COMPLIANT, "2027-05-11", dueDay, "the due day is on time")
        assertStanding(ConformanceStatus.STALE, "2027-05-11", standing(entered, manual(90), reviewed, "2027-05-12"))
    }

    @Test
    fun `a FAIL is NON_COMPLIANT, ADOPTING inside the grace period, and STALE once overdue either way`() {
        val failed = verdict(fail, "2026-12-01")
        assertStanding(ConformanceStatus.NON_COMPLIANT, "2027-03-01", standing(open(), manual(90), failed))
        assertStanding(ConformanceStatus.ADOPTING, "2027-03-01", standing(open(), manual(90, "2026-12-01"), failed), "in grace")
        assertStanding(ConformanceStatus.NON_COMPLIANT, "2027-03-01", standing(open(), manual(90, "2026-11-30"), failed), "out of grace")
        assertStanding(ConformanceStatus.STALE, "2027-03-01", standing(open(), manual(90), failed, "2027-03-02"))
    }

    @Test
    fun `an overdue PASS is STALE even inside the grace period`() {
        val reviewed = verdict(pass, "2026-12-01")
        assertStanding(ConformanceStatus.STALE, "2027-03-01", standing(open(), manual(90, "2027-12-31"), reviewed, "2027-03-02"))
    }

    @Test
    fun `the review clock is in UTC calendar days at both ends of the day`() {
        val lastMilli = 86_399_999L
        val lastMilliOfFirst = standing(open(at("2026-12-01", lastMilli)), manual(90), null)
        assertStanding(ConformanceStatus.UNKNOWN, "2027-03-01", lastMilliOfFirst, "23:59:59.999")
        val midnightOfSecond = standing(open(at("2026-12-02")), manual(90), null)
        assertStanding(ConformanceStatus.UNKNOWN, "2027-03-02", midnightOfSecond, "00:00:00.000 is the 2nd")
        val late = LatestVerdict(pass, at("2026-12-01", lastMilli))
        assertStanding(ConformanceStatus.COMPLIANT, "2027-03-01", standing(open(), manual(90), late))
        assertStanding(ConformanceStatus.COMPLIANT, "2027-03-02", standing(open(), manual(90), LatestVerdict(pass, late.checkedAt + 1)))
    }

    @Test
    fun `the cadence bounds, a week and two years, are plain day counts`() {
        val reviewed = verdict(pass, "2026-12-01")
        assertStanding(ConformanceStatus.COMPLIANT, "2026-12-08", standing(open(), manual(7), reviewed))
        assertStanding(ConformanceStatus.COMPLIANT, "2028-11-30", standing(open(), manual(730), reviewed))
        assertStanding(ConformanceStatus.STALE, "2026-12-08", standing(open(), manual(7), reviewed, "2026-12-09"))
    }

    @Test
    fun `a MANUAL rule without a cadence is a programming error, never a silent default`() {
        assertFailsWith<IllegalStateException> {
            standing(open(), RuleFacts("ACTIVE", ConformanceMode.MANUAL, null, null), null)
        }
    }

    @Test
    fun `utcDate truncates an instant to its UTC calendar day`() {
        assertEquals(LocalDate.parse("1970-01-01"), utcDate(0))
        assertEquals(LocalDate.parse("2026-12-01"), utcDate(at("2026-12-02") - 1))
        assertEquals(LocalDate.parse("2026-12-02"), utcDate(at("2026-12-02")))
    }

    // -- The record order of 6.7 ---------------------------------------------------------------------

    private fun record(identifier: String, status: ConformanceStatus, blueprint: String = "bp", id: Long = 1) =
        CurrentRecord(1u, id, blueprint, identifier, identifier, 0, emptyList(), status, dueOn = null, latest = null)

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
