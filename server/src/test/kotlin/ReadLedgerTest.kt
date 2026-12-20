package ch.nokillswit

import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking

/**
 * Pure tests of `infra/concurrency/ReadLedger.kt` (`.claude/docs/security.md` "Entity read memory
 * budget"): [ReadLedger]'s own-vs-contention distinction, release-on-close and (2.19.0) the
 * all-or-nothing prepaid admission. No database.
 */
class ReadLedgerTest {

    @Test
    fun `a reservation charges against the shared ledger and releases on close`() {
        val ledger = ReadLedger(capacity = 1000)
        ledger.open().use { reservation ->
            reservation.charge(500)
            assertEquals(500L, ledger.inFlightBytes)
            assertEquals(500L, reservation.charged)
        }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a charge that alone exceeds capacity is the caller's own request`() {
        val ledger = ReadLedger(capacity = 100)
        ledger.open().use { reservation ->
            val error = assertFailsWith<ReadBudgetExceeded> { reservation.charge(200) }
            assertTrue(error.ownRequest)
        }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a charge that fits alone but not alongside another reservation is contention, not the caller's own request`() {
        val ledger = ReadLedger(capacity = 100)
        ledger.open().use { first ->
            first.charge(60)
            ledger.open().use { second ->
                val error = assertFailsWith<ReadBudgetExceeded> { second.charge(60) }
                assertFalse(error.ownRequest)
            }
        }
    }

    @Test
    fun `peak tracks the highest observed in-flight total across reservations`() {
        val ledger = ReadLedger(capacity = 1000)
        ledger.open().use { first ->
            first.charge(300)
            ledger.open().use { second ->
                second.charge(200)
                assertEquals(500L, ledger.peak)
            }
        }
        // peak is never reduced by closing reservations
        assertEquals(500L, ledger.peak)
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a non-positive charge is a no-op`() {
        val ledger = ReadLedger(capacity = 10)
        ledger.open().use { reservation ->
            reservation.charge(0)
            reservation.charge(-5)
            assertEquals(0L, ledger.inFlightBytes)
        }
    }

    @Test
    fun `a reservation admits its whole estimate at once and releases it on close`() {
        val ledger = ReadLedger(capacity = 1000)
        ledger.open().use { reservation ->
            reservation.reserve(700)
            assertEquals(700L, ledger.inFlightBytes)
            assertEquals(700L, reservation.reserved)
            assertEquals(700L, ledger.peak)
        }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `an estimate that alone exceeds capacity is refused at admission as the caller's own request`() {
        val ledger = ReadLedger(capacity = 100)
        ledger.open().use { reservation ->
            val error = assertFailsWith<ReadBudgetExceeded> { reservation.reserve(101) }
            assertTrue(error.ownRequest)
            assertEquals(0L, reservation.reserved)
        }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `an estimate that fits alone but not beside a sibling is refused as contention and the sibling keeps its room`() {
        val ledger = ReadLedger(capacity = 100)
        ledger.open().use { first ->
            first.reserve(60)
            ledger.open().use { second ->
                val error = assertFailsWith<ReadBudgetExceeded> { second.reserve(60) }
                assertFalse(error.ownRequest)
                assertEquals(0L, second.reserved)
            }
            assertEquals(60L, ledger.inFlightBytes)
        }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `decode charges draw down the prepaid estimate without moving the shared total`() {
        val ledger = ReadLedger(capacity = 1000)
        ledger.open().use { reservation ->
            reservation.reserve(500)
            reservation.charge(200)
            reservation.charge(300)
            assertEquals(500L, ledger.inFlightBytes)
            assertEquals(500L, reservation.charged)
            assertEquals(0L, reservation.overflow)
        }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a decode charge beyond the prepaid estimate reserves only the excess`() {
        val ledger = ReadLedger(capacity = 1000)
        ledger.open().use { reservation ->
            reservation.reserve(100)
            reservation.charge(60)
            reservation.charge(70) // 40 prepaid left, 30 over
            assertEquals(130L, ledger.inFlightBytes)
            assertEquals(130L, reservation.charged)
            assertEquals(30L, reservation.overflow)
            // The excess is refused like any other charge once it no longer fits.
            val error = assertFailsWith<ReadBudgetExceeded> { reservation.charge(900) }
            assertTrue(error.ownRequest)
            assertEquals(130L, ledger.inFlightBytes)
        }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `prepay books only what the prepaid pool lacks, and refuses before anything is charged`() {
        val ledger = ReadLedger(capacity = 1000)
        ledger.open().use { r ->
            r.reserve(300)
            r.charge(200)
            r.prepay(80)
            assertEquals(300L, ledger.inFlightBytes, "100 of the estimate are still unused")
            r.prepay(150)
            assertEquals(350L, ledger.inFlightBytes)
            r.charge(150)
            assertEquals(0L, r.overflow)
            assertFailsWith<ReadBudgetExceeded> { r.prepay(651) }
            assertEquals(350L, ledger.inFlightBytes)
        }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `after recycle a charge reuses what is held and moves the shared total only past it`() {
        val ledger = ReadLedger(capacity = 1000)
        ledger.open().use { reservation ->
            reservation.reserve(300)
            reservation.charge(300) // the decode drew the whole pool down
            reservation.charge(100) // 100 past it: reserved on top, held is now 400
            assertEquals(400L, ledger.inFlightBytes)
            reservation.recycle()
            // Everything held (400) is reusable again: the shared total does not move for the next 400 ...
            reservation.charge(250)
            reservation.charge(150)
            assertEquals(400L, ledger.inFlightBytes)
            // ... and only the part past `held` is reserved on top.
            reservation.charge(50)
            assertEquals(450L, ledger.inFlightBytes)
            assertEquals(850L, reservation.charged, "charged counts every presented byte")
        }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a recycled reservation still holds its room for a sibling and refuses its own overrun as before`() {
        val ledger = ReadLedger(capacity = 1000)
        ledger.open().use { first ->
            first.reserve(600)
            first.recycle()
            ledger.open().use { second ->
                // The sibling still sees the 600 as occupied: recycle never frees the shared total.
                val contention = assertFailsWith<ReadBudgetExceeded> { second.reserve(401) }
                assertFalse(contention.ownRequest)
            }
            first.charge(600)
            assertEquals(600L, ledger.inFlightBytes)
            // Past held, an overrun that fits only alone is the sibling-free case: refused as the reader's own request.
            val own = assertFailsWith<ReadBudgetExceeded> { first.charge(401) }
            assertTrue(own.ownRequest)
            assertEquals(600L, ledger.inFlightBytes)
        }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `when estimates sum beyond capacity exactly the reads that fit are admitted and the rest are refused up front`() {
        val ledger = ReadLedger(capacity = 100)
        val reservations = List(7) { ledger.open() }
        try {
            val refusals = reservations.mapNotNull { reservation ->
                try {
                    reservation.reserve(30)
                    null
                } catch (error: ReadBudgetExceeded) {
                    error
                }
            }
            assertEquals(4, refusals.size)
            assertTrue(refusals.none { it.ownRequest })
            assertEquals(90L, ledger.inFlightBytes)
            // The admitted reads decode within their prepaid estimate: the total does not move.
            reservations.filter { it.reserved > 0 }.forEach { it.charge(30) }
            assertEquals(90L, ledger.inFlightBytes)
            // Closing one admitted read makes room for exactly one more.
            reservations.first { it.reserved > 0 }.close()
            reservations.first { it.reserved == 0L }.reserve(30)
            assertEquals(90L, ledger.inFlightBytes)
        } finally {
            reservations.forEach { it.close() }
        }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `concurrent admissions never starve each other`() = runBlocking {
        val ledger = ReadLedger(capacity = 100)
        val attempts = 16
        val attempted = AtomicInteger(0)
        val allAttempted = CompletableDeferred<Unit>()
        val admitted = (1..attempts).map {
            async(Dispatchers.Default) {
                val reservation = ledger.open()
                val ok = try {
                    reservation.reserve(25)
                    true
                } catch (_: ReadBudgetExceeded) {
                    false
                }
                // Hold every admitted reservation until each attempt has returned: no timing.
                if (attempted.incrementAndGet() == attempts) allAttempted.complete(Unit)
                allAttempted.await()
                reservation.close()
                ok
            }
        }.awaitAll()
        assertEquals(4, admitted.count { it })
        assertEquals(0L, ledger.inFlightBytes)
    }

    // -- The telemetry seam (`snapshot()`, `refusals`): read by the sampler once per interval.

    @Test
    fun `a snapshot resets nothing, the interval ends only when its peak was stored`() {
        val ledger = ReadLedger(capacity = 1000)
        ledger.open().use { it.reserve(300) }
        val first = ledger.snapshot()
        assertEquals(0L, first.inFlightBytes)
        assertEquals(300L, first.intervalPeak, "the burst that already ended is still the interval's peak")
        assertEquals(1000L, first.capacity)
        assertEquals(300L, ledger.snapshot().intervalPeak, "reading again resets nothing: a failed write loses no peak")
        ledger.endInterval()
        assertEquals(0L, ledger.snapshot().intervalPeak, "the next interval starts from what is held now")
        assertEquals(300L, ledger.peak, "the lifetime peak seam is untouched")

        ledger.open().use { held ->
            held.reserve(200)
            val spanning = ledger.snapshot()
            assertEquals(200L, spanning.intervalPeak)
            ledger.endInterval()
            val next = ledger.snapshot()
            assertEquals(200L, next.inFlightBytes)
            assertEquals(200L, next.intervalPeak, "a long read is the peak of every interval it spans")
        }
    }

    @Test
    fun `a peak reached after the stored snapshot belongs to the next interval`() {
        val ledger = ReadLedger(capacity = 1000)
        ledger.open().use { first ->
            first.reserve(100)
            ledger.snapshot() // the stored figures: starts the since-snapshot accumulator
            ledger.open().use { second ->
                second.reserve(150) // 250 held: above what was stored
                ledger.endInterval()
                assertEquals(250L, ledger.snapshot().intervalPeak)
            }
        }
    }

    @Test
    fun `a burst between the stored snapshot and the commit, however small, is the next interval's peak`() {
        val ledger = ReadLedger(capacity = 1000)
        ledger.open().use { it.reserve(100) }
        val stored = ledger.snapshot()
        assertEquals(100L, stored.intervalPeak)
        ledger.open().use { it.reserve(50) } // reserved and released before the commit; lower than the stored 100
        ledger.endInterval()
        val next = ledger.snapshot()
        assertEquals(0L, next.inFlightBytes)
        assertEquals(50L, next.intervalPeak, "the 50-byte burst belongs to the interval that follows the stored one")
    }

    @Test
    fun `every refusal is counted, the caller's own and contention alike`() {
        val ledger = ReadLedger(capacity = 100)
        assertEquals(0L, ledger.refusals)
        ledger.open().use { first ->
            first.reserve(60)
            ledger.open().use { second -> assertFailsWith<ReadBudgetExceeded> { second.reserve(60) } }
            ledger.open().use { third -> assertFailsWith<ReadBudgetExceeded> { third.charge(500) } }
            assertEquals(2L, ledger.snapshot().refusals)
        }
        ledger.open().use { it.reserve(50) }
        assertEquals(2L, ledger.refusals, "an admitted read is not a refusal")
    }
}
