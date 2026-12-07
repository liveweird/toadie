package ch.nokillswit

import ch.nokillswit.conformance.ConformanceMode
import ch.nokillswit.conformance.ConformanceStanding
import ch.nokillswit.conformance.ConformanceStatus
import ch.nokillswit.conformance.ConformanceVerdict
import ch.nokillswit.conformance.CurrentRecord
import ch.nokillswit.conformance.DECISIVE_VERDICTS
import ch.nokillswit.conformance.SEVERITY_THEN_IDENTIFIER
import ch.nokillswit.conformance.SUMMARY_STATUS_ORDER
import ch.nokillswit.conformance.LatestVerdict
import ch.nokillswit.conformance.RecordFacts
import ch.nokillswit.conformance.RuleFacts
import ch.nokillswit.conformance.conformanceStatus
import ch.nokillswit.conformance.decisiveVerdictSqlList
import ch.nokillswit.conformance.utcDate
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** An arbitrary instant for a record whose entry time the case does not read. */
private const val DAY0 = 1_000L

/**
 * The status function (section 5.4, the MANUAL and AUTOMATED branches included) branch by branch, and the record order of 6.7. Pure.
 * The clock is an instant: the MANUAL clock reads its UTC date, the AUTOMATED one the instant itself.
 */
class ConformanceStatusTest {
    private fun open(enteredAt: Long = DAY0) = RecordFacts(leftAt = null, enteredAt = enteredAt)

    private fun automated(complyBy: String? = null, status: String = "ACTIVE", freshnessDays: Int? = 7) =
        RuleFacts(status, ConformanceMode.AUTOMATED, complyBy?.let(LocalDate::parse), cadenceDays = null, freshnessDays = freshnessDays)

    private fun manual(cadence: Int = 90, complyBy: String? = null, status: String = "ACTIVE") =
        RuleFacts(status, ConformanceMode.MANUAL, complyBy?.let(LocalDate::parse), cadence, freshnessDays = null)

    private fun at(date: String, millisIntoDay: Long = 0): Long =
        LocalDate.parse(date).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() + millisIntoDay

    private fun verdict(v: ConformanceVerdict, date: String, millisIntoDay: Long = 0) = LatestVerdict(v, at(date, millisIntoDay))

    private val pass = ConformanceVerdict.PASS
    private val fail = ConformanceVerdict.FAIL
    private val error = ConformanceVerdict.ERROR
    private val notApplicable = ConformanceVerdict.NOT_APPLICABLE
    private val day = 86_400_000L

    /** The standing at the start of the UTC day [on] (default: 2026-12-01). */
    private fun standing(record: RecordFacts, rule: RuleFacts, latest: LatestVerdict?, on: String = "2026-12-01") =
        conformanceStatus(record, rule, latest, at(on))

    /** The standing at the instant [now]. */
    private fun standingAt(rule: RuleFacts, latest: LatestVerdict?, now: Long) = conformanceStatus(open(), rule, latest, now)

    private fun assertStanding(
        status: ConformanceStatus,
        dueOn: String?,
        actual: ConformanceStanding,
        message: String? = null,
        freshUntil: Long? = null,
    ) {
        assertEquals(status, actual.status, message)
        assertEquals(dueOn?.let(LocalDate::parse), actual.dueOn, message)
        assertEquals(freshUntil, actual.freshUntil, message)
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

    // -- AUTOMATED ------------------------------------------------------------------------------------

    @Test
    fun `an open AUTOMATED record with no results is UNKNOWN without a grace period`() {
        assertStanding(ConformanceStatus.UNKNOWN, null, standing(open(), automated(), null))
    }

    @Test
    fun `an open AUTOMATED record with no results is ADOPTING until complyBy, the day itself included, and UNKNOWN after`() {
        assertStanding(ConformanceStatus.ADOPTING, null, standing(open(), automated("2026-12-02"), null))
        val onTheDay = standing(open(), automated("2026-12-01"), null)
        assertStanding(ConformanceStatus.ADOPTING, null, onTheDay, "today == complyBy is still grace")
        assertStanding(ConformanceStatus.UNKNOWN, null, standing(open(), automated("2026-11-30"), null))
    }

    @Test
    fun `an AUTOMATED record with only ERROR results is UNKNOWN, inside the grace period too, with no freshness`() {
        for (complyBy in listOf(null, "2026-11-30", "2026-12-01", "2027-12-31")) {
            val label = "complyBy=$complyBy"
            assertStanding(ConformanceStatus.UNKNOWN, null, standing(open(), automated(complyBy), verdict(error, "2026-12-01")), label)
            // An ERROR is never judged by age: a long-ago one reads the same.
            assertStanding(ConformanceStatus.UNKNOWN, null, standing(open(), automated(complyBy), verdict(error, "2025-01-01")), label)
        }
    }

    @Test
    fun `a fresh PASS is COMPLIANT and carries its freshUntil instant, whatever the grace period says`() {
        val checked = at("2026-12-01", 3_600_000L)
        val until = checked + 7 * day
        for (complyBy in listOf(null, "2026-11-30", "2027-12-31")) {
            val result = standing(open(), automated(complyBy), LatestVerdict(pass, checked), "2026-12-05")
            assertStanding(ConformanceStatus.COMPLIANT, null, result, "complyBy=$complyBy", freshUntil = until)
        }
    }

    @Test
    fun `a fresh FAIL is NON_COMPLIANT, ADOPTING inside the grace period, and always carries its freshUntil`() {
        val checked = at("2026-12-01")
        val until = checked + 7 * day
        val failed = LatestVerdict(fail, checked)
        assertStanding(ConformanceStatus.NON_COMPLIANT, null, standing(open(), automated(), failed, "2026-12-05"), freshUntil = until)
        val inGrace = standing(open(), automated("2026-12-05"), failed, "2026-12-05")
        assertStanding(ConformanceStatus.ADOPTING, null, inGrace, "the last day of grace", freshUntil = until)
        val outOfGrace = standing(open(), automated("2026-12-04"), failed, "2026-12-05")
        assertStanding(ConformanceStatus.NON_COMPLIANT, null, outOfGrace, "the day after grace", freshUntil = until)
    }

    @Test
    fun `freshUntil is an instant, still fresh exactly at it and STALE one millisecond later`() {
        val checked = at("2026-12-01", 1_234L)
        val until = checked + 7 * day
        for (verdict in listOf(pass, fail)) {
            val latest = LatestVerdict(verdict, checked)
            val fresh = if (verdict == pass) ConformanceStatus.COMPLIANT else ConformanceStatus.NON_COMPLIANT
            assertStanding(fresh, null, standingAt(automated(), latest, until - 1), "$verdict just before", freshUntil = until)
            assertStanding(fresh, null, standingAt(automated(), latest, until), "$verdict exactly at it", freshUntil = until)
            val after = standingAt(automated(), latest, until + 1)
            assertStanding(ConformanceStatus.STALE, null, after, "$verdict one ms after", freshUntil = until)
        }
    }

    @Test
    fun `a stale PASS or FAIL is STALE even inside the grace period`() {
        val checked = at("2026-12-01")
        val until = checked + 7 * day
        for (verdict in listOf(pass, fail)) {
            val stale = standing(open(), automated("2027-12-31"), LatestVerdict(verdict, checked), "2026-12-09")
            assertStanding(ConformanceStatus.STALE, null, stale, "$verdict", freshUntil = until)
        }
    }

    // -- AUTOMATED: NOT_APPLICABLE (A-CR-1) ------------------------------------------------------------

    @Test
    fun `a fresh NOT_APPLICABLE is NOT_APPLICABLE with its freshUntil, inside the grace period too, never ADOPTING`() {
        val checked = at("2026-12-01", 3_600_000L)
        val until = checked + 7 * day
        for (complyBy in listOf(null, "2026-11-30", "2026-12-05", "2027-12-31")) {
            val result = standing(open(), automated(complyBy), LatestVerdict(notApplicable, checked), "2026-12-05")
            assertStanding(ConformanceStatus.NOT_APPLICABLE, null, result, "complyBy=$complyBy", freshUntil = until)
        }
    }

    @Test
    fun `NOT_APPLICABLE is still fresh exactly at freshUntil and STALE one millisecond later, inside the grace period too`() {
        val checked = at("2026-12-01", 1_234L)
        val until = checked + 7 * day
        val latest = LatestVerdict(notApplicable, checked)
        for (complyBy in listOf(null, "2027-12-31")) {
            val rule = automated(complyBy)
            assertStanding(ConformanceStatus.NOT_APPLICABLE, null, standingAt(rule, latest, until - 1), freshUntil = until)
            assertStanding(ConformanceStatus.NOT_APPLICABLE, null, standingAt(rule, latest, until), "exactly at it", freshUntil = until)
            assertStanding(ConformanceStatus.STALE, null, standingAt(rule, latest, until + 1), "one ms after", freshUntil = until)
        }
    }

    @Test
    fun `a waiver wins over NOT_APPLICABLE and the underlying status returns when it ends`() {
        val rule = automated()
        val latest = verdict(notApplicable, "2026-11-30")
        assertStanding(ConformanceStatus.EXEMPT, null, standing(waived("2026-12-02"), rule, latest, "2026-12-02"))
        assertStanding(
            ConformanceStatus.NOT_APPLICABLE, null, standing(waived("2026-12-02"), rule, latest, "2026-12-03"),
            freshUntil = latest.checkedAt + 7 * day,
        )
        assertStanding(ConformanceStatus.CLOSED, null, standing(waived("2026-12-31", leftAt = 5), rule, latest))
    }

    @Test
    fun `a MANUAL record is never judged by a NOT_APPLICABLE, which is not an attestation verdict`() {
        assertFailsWith<IllegalStateException> { standing(open(), manual(), verdict(notApplicable, "2026-12-01")) }
        assertFailsWith<IllegalStateException> { standing(open(), manual(), verdict(notApplicable, "2025-01-01")) }
    }

    @Test
    fun `the decisive verdicts are every verdict but ERROR, and the SQL literal list names them in declaration order`() {
        assertEquals(listOf(pass, fail, notApplicable), DECISIVE_VERDICTS)
        assertEquals("'PASS', 'FAIL', 'NOT_APPLICABLE'", decisiveVerdictSqlList())
    }

    @Test
    fun `the freshness window is a plain day count at both bounds, a day and a year`() {
        val checked = at("2026-12-01")
        assertStanding(
            ConformanceStatus.COMPLIANT, null,
            standingAt(automated(freshnessDays = 1), LatestVerdict(pass, checked), checked + day), freshUntil = checked + day,
        )
        assertStanding(
            ConformanceStatus.STALE, null,
            standingAt(automated(freshnessDays = 1), LatestVerdict(pass, checked), checked + day + 1), freshUntil = checked + day,
        )
        assertStanding(
            ConformanceStatus.COMPLIANT, null,
            standingAt(automated(freshnessDays = 365), LatestVerdict(pass, checked), checked + 365 * day), freshUntil = checked + 365 * day,
        )
        val year = automated(freshnessDays = 365)
        assertStanding(
            ConformanceStatus.STALE, null, standingAt(year, LatestVerdict(pass, checked), checked + 365 * day + 1),
            freshUntil = checked + 365 * day,
        )
    }

    @Test
    fun `an AUTOMATED record never has a due date, and a closed one has neither date`() {
        val passed = standing(open(), automated(), verdict(pass, "2026-12-01"))
        assertStanding(ConformanceStatus.COMPLIANT, null, passed, freshUntil = at("2026-12-08"))
        val left = RecordFacts(leftAt = 5, enteredAt = DAY0)
        assertStanding(ConformanceStatus.CLOSED, null, standing(left, automated(), verdict(pass, "2026-12-01")))
        assertStanding(ConformanceStatus.CLOSED, null, standing(open(), automated(status = "WITHDRAWN"), verdict(pass, "2026-12-01")))
    }

    @Test
    fun `an AUTOMATED rule without a freshness window is a programming error, never a silent default`() {
        assertFailsWith<IllegalStateException> { standing(open(), automated(freshnessDays = null), null) }
        assertFailsWith<IllegalStateException> { standing(open(), automated(freshnessDays = null), verdict(pass, "2026-12-01")) }
    }

    @Test
    fun `a MANUAL record is never judged by an ERROR, and has no freshUntil`() {
        assertFailsWith<IllegalStateException> { standing(open(), manual(), verdict(error, "2026-12-01")) }
        // Even overdue: the guard does not depend on the review clock.
        assertFailsWith<IllegalStateException> { standing(open(), manual(), verdict(error, "2025-01-01")) }
        assertStanding(ConformanceStatus.COMPLIANT, "2027-03-01", standing(open(), manual(90), verdict(pass, "2026-12-01")))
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
            standing(open(), RuleFacts("ACTIVE", ConformanceMode.MANUAL, null, null, null), null)
        }
    }

    @Test
    fun `utcDate truncates an instant to its UTC calendar day`() {
        assertEquals(LocalDate.parse("1970-01-01"), utcDate(0))
        assertEquals(LocalDate.parse("2026-12-01"), utcDate(at("2026-12-02") - 1))
        assertEquals(LocalDate.parse("2026-12-02"), utcDate(at("2026-12-02")))
    }

    // -- Exempt (a waiver in force) ---------------------------------------------------------------------

    private fun waived(until: String?, enteredAt: Long = DAY0, leftAt: Long? = null) =
        RecordFacts(leftAt = leftAt, enteredAt = enteredAt, exemptUntil = until?.let(LocalDate::parse))

    @Test
    fun `a waiver is EXEMPT on its until day, to the last millisecond, and not from 00_00 UTC the day after`() {
        val until = "2026-12-05"
        val rule = manual(30)
        assertStanding(ConformanceStatus.EXEMPT, null, standing(waived(until), rule, null, "2026-12-01"))
        assertStanding(ConformanceStatus.EXEMPT, null, standing(waived(until), rule, null, until))
        assertEquals(ConformanceStatus.EXEMPT, conformanceStatus(waived(until), rule, null, at(until, day - 1)).status)
        // The record entered scope on 2026-12-01, so inside its first review window it is simply unjudged.
        val entered = at("2026-12-01")
        assertEquals(ConformanceStatus.UNKNOWN, conformanceStatus(waived(until, entered), rule, null, at("2026-12-06")).status)
        // A waiver that ended long ago is inert too, and no waiver at all is the underlying status.
        assertEquals(ConformanceStatus.UNKNOWN, standing(waived("2026-11-30", entered), rule, null).status)
        assertEquals(ConformanceStatus.UNKNOWN, standing(waived(null, entered), rule, null).status)
    }

    @Test
    fun `EXEMPT wins over the grace period, every verdict, staleness and an unknown record, with no dueOn and no freshUntil`() {
        val waiver = waived("2026-12-31")
        val grace = "2027-03-31"
        listOf(
            automated(grace) to null, automated() to null,
            automated() to verdict(pass, "2026-11-30"), automated() to verdict(fail, "2026-11-30"),
            automated(grace) to verdict(fail, "2026-11-30"), automated() to verdict(error, "2026-11-30"),
            // Stale: a result far older than the freshness window.
            automated() to verdict(pass, "2026-01-01"), automated() to verdict(fail, "2026-01-01"),
            manual(30) to null, manual(30, grace) to null,
            manual(30) to verdict(pass, "2026-11-30"), manual(30) to verdict(fail, "2026-11-30"),
            // Overdue: a review whose cadence ran out.
            manual(7) to verdict(pass, "2026-01-01"),
        ).forEachIndexed { index, (rule, latest) ->
            assertStanding(ConformanceStatus.EXEMPT, null, standing(waiver, rule, latest), "case $index")
        }
    }

    @Test
    fun `CLOSED wins over EXEMPT - a closed record or a rule that is not ACTIVE is never exempt`() {
        assertStanding(ConformanceStatus.CLOSED, null, standing(waived("2026-12-31", leftAt = 5), manual(), null))
        assertStanding(ConformanceStatus.CLOSED, null, standing(waived("2026-12-31"), manual(status = "WITHDRAWN"), null))
        assertStanding(ConformanceStatus.CLOSED, null, standing(waived("2026-12-31"), automated(status = "EXPIRED"), null))
    }

    @Test
    fun `the underlying status returns when the waiver ends - the result the record had is judged again`() {
        val rule = automated()
        val latest = verdict(fail, "2026-11-30")
        assertStanding(ConformanceStatus.EXEMPT, null, standing(waived("2026-12-02"), rule, latest, "2026-12-02"))
        assertStanding(
            ConformanceStatus.NON_COMPLIANT, null, standing(waived("2026-12-02"), rule, latest, "2026-12-03"),
            freshUntil = latest.checkedAt + 7 * day,
        )
    }

    // -- The record order of 6.7 ---------------------------------------------------------------------

    private fun record(identifier: String, status: ConformanceStatus, blueprint: String = "bp", id: Long = 1) =
        CurrentRecord(
            1u, id, blueprint, identifier, identifier, 0, emptyList(), ConformanceMode.MANUAL, ConformanceStanding(status, null, null),
            latest = null,
        )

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
            record("f", ConformanceStatus.NOT_APPLICABLE),
        )
        assertEquals(
            listOf("y", "z", "c", "e", "d", "b", "f", "a"),
            rows.sortedWith(SEVERITY_THEN_IDENTIFIER).map { it.identifier },
        )
    }

    @Test
    fun `the current statuses are the seven of 6_6 in severity order and the summary order is the contract fixture's`() {
        assertEquals(
            listOf("NON_COMPLIANT", "STALE", "UNKNOWN", "ADOPTING", "EXEMPT", "NOT_APPLICABLE", "COMPLIANT"),
            ConformanceStatus.entries.filter { it != ConformanceStatus.CLOSED }.map { it.name },
        )
        assertEquals(
            listOf("COMPLIANT", "NON_COMPLIANT", "ADOPTING", "EXEMPT", "NOT_APPLICABLE", "UNKNOWN", "STALE"),
            SUMMARY_STATUS_ORDER.map { it.name },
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
