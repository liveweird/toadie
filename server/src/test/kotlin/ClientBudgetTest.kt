package ch.nokillswit.integration

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `ClientBudget` (`integration/IntegrationLimits.kt`), the per-client allowance window that [IntegrationLimits] now delegates its
 * request window to and hands out a second time for result rows: weighted takes, all or nothing, the window reset, the clock going
 * backwards, the bounded LRU map and the `Retry-After` arithmetic. `IntegrationLimitsTest` pins the request window's own behaviour.
 */
class ClientBudgetTest {
    private var now = 1_000_000L

    private fun budget(perMinute: Int, capacity: Int = 16) = ClientBudget({ now }, perMinute, capacity)

    @Test
    fun `a take spends its units and a take that does not fit is refused whole and spends nothing`() {
        val budget = budget(perMinute = 10)
        assertTrue(budget.take(1u, 6))
        assertFalse(budget.take(1u, 5), "6 + 5 does not fit in 10")
        assertTrue(budget.take(1u, 4), "the refusal spent nothing: 4 still fit")
        assertFalse(budget.take(1u, 1))
        // Another client has its own window.
        assertTrue(budget.take(2u, 10))
    }

    @Test
    fun `a single unit is the request allowance and a weight above the whole budget never fits`() {
        val budget = budget(perMinute = 2)
        assertTrue(budget.take(1u))
        assertTrue(budget.take(1u))
        assertFalse(budget.take(1u))
        assertFalse(budget.take(9u, 3), "a first take larger than the budget is refused and creates no window")
        assertEquals(1, budget.count())
        assertEquals(1, budget.retryAfterSeconds(9u), "a client with no window can retry at once")
    }

    @Test
    fun `the window reopens a minute after it started and a clock that went backwards restarts it`() {
        val budget = budget(perMinute = 3)
        assertTrue(budget.take(1u, 3))
        assertFalse(budget.take(1u))
        now += 59_999
        assertFalse(budget.take(1u))
        now += 1
        assertTrue(budget.take(1u, 3), "the window reopened with its full budget")
        assertFalse(budget.take(1u))
        now -= 5_000
        assertTrue(budget.take(1u, 3), "a clock before the window start restarts it")
        // A refused take after a reset on a window that cannot fit it leaves the new window alone.
        now += 60_000
        assertFalse(budget.take(1u, 4))
        assertTrue(budget.take(1u, 3))
    }

    @Test
    fun `Retry-After is the whole seconds until the window reopens, between 1 and 60`() {
        val budget = budget(perMinute = 1)
        assertTrue(budget.take(1u))
        assertEquals(60, budget.retryAfterSeconds(1u))
        now += 1
        assertEquals(60, budget.retryAfterSeconds(1u), "59.999 s rounds up")
        now += 29_000
        assertEquals(31, budget.retryAfterSeconds(1u))
        now += 30_998
        assertEquals(1, budget.retryAfterSeconds(1u))
        now += 100_000
        assertEquals(1, budget.retryAfterSeconds(1u), "never below 1")
    }

    @Test
    fun `the map is bounded and evicts the least recently used client`() {
        val budget = budget(perMinute = 1, capacity = 2)
        assertTrue(budget.take(1u))
        assertTrue(budget.take(2u))
        assertFalse(budget.take(1u), "touching client 1 makes client 2 the eldest")
        assertTrue(budget.take(3u))
        assertEquals(2, budget.count())
        assertTrue(budget.take(2u), "client 2 was evicted, so it starts a fresh window")
    }

    @Test
    fun `one class serves a longer window too, with its own reopening and Retry-After`() {
        val day = ClientBudget({ now }, 10, 16, 86_400_000L)
        assertTrue(day.take(1u, 10))
        assertFalse(day.take(1u))
        now += 86_399_999
        assertFalse(day.fits(1u))
        assertEquals(1, day.retryAfterSeconds(1u))
        now -= 86_399_999
        assertEquals(86_400, day.retryAfterSeconds(1u), "up to the whole day, not capped at a minute")
        now += 86_400_000
        assertTrue(day.fits(1u, 10), "fits spends nothing and sees the reopened window")
        assertTrue(day.take(1u, 10))
    }

    @Test
    fun `the limits spend the minute and the day budget together, and a refusal by either spends none of the other`() {
        val limits = IntegrationLimits(nowMillis = { now }, requestsPerMinute = 1, resultRowsPerMinute = 200, resultRowsPerDay = 1000)
        assertTrue(limits.allow(1u))
        assertFalse(limits.allow(1u))
        assertEquals(1, limits.refusals)
        assertNull(limits.spendResultRows(1u, 150))
        // The minute refuses: the day budget must not have been charged for the refused batch.
        assertEquals(ResultRowBudget.MINUTE, limits.spendResultRows(1u, 100))
        assertEquals(2, limits.refusals, "a row-budget refusal counts too")
        assertTrue(limits.resultRowsRetryAfterSeconds(1u, ResultRowBudget.MINUTE) in 1..60)
        // 150 spent; four more full minutes bring the day to 950: only possible if the refused 100 never touched it.
        repeat(4) {
            now += 60_000
            assertNull(limits.spendResultRows(1u, 200), "minute ${it + 2}")
        }
        now += 60_000
        assertNull(limits.spendResultRows(1u, 50), "the day is at exactly 1000")
        assertEquals(ResultRowBudget.DAY, limits.spendResultRows(1u, 1))
        assertEquals(3, limits.refusals)
        assertTrue(limits.resultRowsRetryAfterSeconds(1u, ResultRowBudget.DAY) > 60, "the day window reopens a day after it started")
        // A key's day budget is its own.
        assertNull(limits.spendResultRows(2u, 200))
        // The request window is a separate one.
        assertEquals(1, limits.bucketCount())
    }

    @Test
    fun `a day refusal spends none of the minute budget, and a full day is reported before a full minute`() {
        val limits = IntegrationLimits(nowMillis = { now }, resultRowsPerMinute = 200, resultRowsPerDay = 1000)
        repeat(4) {
            assertNull(limits.spendResultRows(1u, 200))
            now += 60_000
        }
        assertNull(limits.spendResultRows(1u, 100))
        now += 60_000
        // 900 of the day spent, the minute is fresh: 200 does not fit the day, so the DAY refuses and the minute is untouched.
        assertEquals(ResultRowBudget.DAY, limits.spendResultRows(1u, 200))
        // Had the refused 200 been charged to the minute, this 100 would now be refused by the MINUTE (200 + 100 > 200): it fits.
        assertNull(limits.spendResultRows(1u, 100))
        // The day is now full and the minute is not (100 of 200): the DAY is the one named.
        assertEquals(ResultRowBudget.DAY, limits.spendResultRows(1u, 1))
    }
}
