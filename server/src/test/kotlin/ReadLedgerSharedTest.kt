package ch.nokillswit

import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Pure tests of the 2.49.0 shared holder in `infra/concurrency/ReadLedger.kt` (`.claude/docs/security.md` "A long-lived shared holder
 * is charged to the read ledger and makes way under pressure"): settling, leases, retirement, adoption and eviction, and the invariant
 * that the in-flight total is always the live reservations plus the live holds. Every test but the last runs on ONE `runBlocking`
 * thread, so the interleavings are the ones written here (the `ReadLedgerWaitTest` idiom); no sleeps.
 */
class ReadLedgerSharedTest {

    private val long = 60_000L

    /** A hold of [charge] bytes settled from a reservation that prepaid [reserve]: returned with the builder's one lease taken. */
    private fun settled(
        ledger: ReadLedger,
        charge: Long,
        reserve: Long = charge,
        onEvicted: (ReadLedger.SharedHold) -> Unit = {},
    ): ReadLedger.SharedHold {
        val reservation = ledger.open()
        reservation.reserve(reserve)
        reservation.charge(charge)
        return reservation.settleShared(onEvicted)
    }

    /** A settled hold whose builder's lease is already released: ACTIVE and idle. */
    private fun idle(ledger: ReadLedger, charge: Long, onEvicted: (ReadLedger.SharedHold) -> Unit = {}): ReadLedger.SharedHold =
        settled(ledger, charge, onEvicted = onEvicted).also { it.release() }

    /** Launches a reader that queues for [bytes] of room and, once granted, holds it until cancelled. */
    private fun kotlinx.coroutines.CoroutineScope.waiter(ledger: ReadLedger, bytes: Long, granted: MutableList<Long>): Job = launch {
        ledger.open().use { reservation ->
            if (reservation.awaitRoom(bytes, long)) {
                granted += bytes
                reservation.reserve(bytes)
                kotlinx.coroutines.awaitCancellation()
            }
        }
    }

    private suspend fun awaitQueued(ledger: ReadLedger, count: Long) {
        withTimeout(5_000) { while (ledger.waited < count || !ledger.hasWaiters) yield() }
    }

    @Test
    fun `settling keeps what was charged, releases the unused estimate and reports it as shared bytes`() {
        val ledger = ReadLedger(capacity = 100)
        val reservation = ledger.open().also { it.reserve(60) }
        reservation.charge(40)
        val hold = reservation.settleShared {}
        assertEquals(40L, hold.bytes)
        assertEquals(40L, ledger.inFlightBytes, "the 20 prepaid and never charged left the total")
        assertEquals(40L, ledger.sharedBytes)
        assertEquals(40L, ledger.snapshot().sharedBytes)
        assertEquals(1, hold.leaseCount, "the builder's lease is taken in the settling step")
        assertFailsWith<IllegalStateException> { reservation.reserve(1) }
        reservation.close() // closed by the settle: nothing released twice
        assertEquals(40L, ledger.inFlightBytes)

        hold.release()
        assertEquals(40L, ledger.sharedBytes, "an idle hold stays booked while nobody needs its room")
        hold.retire()
        assertEquals(0L, ledger.inFlightBytes)
        assertEquals(0L, ledger.sharedBytes)

        // An overflow charged beyond the estimate is kept too: it is part of what was charged.
        val overflowing = ledger.open().also { it.reserve(10) }
        overflowing.charge(30)
        val second = overflowing.settleShared {}
        assertEquals(30L, second.bytes)
        assertEquals(30L, ledger.inFlightBytes)
        second.retire()
        second.release()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a settled hold counts toward the in-flight total and the interval peak`() {
        val ledger = ReadLedger(capacity = 100)
        val hold = settled(ledger, charge = 40, reserve = 60)
        ledger.snapshot()
        ledger.endInterval()
        assertEquals(40L, ledger.snapshot().intervalPeak, "the interval starts from what the hold keeps booked")
        ledger.endInterval()
        ledger.open().use { reservation ->
            reservation.reserve(50)
            assertEquals(90L, ledger.inFlightBytes)
            val reading = ledger.snapshot()
            assertEquals(90L, reading.intervalPeak)
            assertEquals(40L, reading.sharedBytes)
        }
        assertEquals(40L, ledger.inFlightBytes)
        hold.retire()
        hold.release()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a reservation beside a hold that can never fit beside it is its own request, one that fits later is contention`() {
        val ledger = ReadLedger(capacity = 100)
        val hold = settled(ledger, charge = 60)
        ledger.open(beside = hold).use { reservation ->
            val error = assertFailsWith<ReadBudgetExceeded> { reservation.reserve(50) }
            assertTrue(error.ownRequest, "60 held beside plus 50 can never fit in 100")
            assertEquals(50L, error.requested, "the request names the read's own bytes")
        }
        // Without beside the same refusal would read as contention: the hold is someone else's room.
        ledger.open().use { assertFalse(assertFailsWith<ReadBudgetExceeded> { it.reserve(50) }.ownRequest) }

        val sibling = ledger.open().also { it.reserve(20) }
        ledger.open(beside = hold).use { reservation ->
            assertFalse(assertFailsWith<ReadBudgetExceeded> { reservation.reserve(30) }.ownRequest, "it fits once the sibling is gone")
        }
        sibling.close()
        ledger.open(beside = hold).use { it.reserve(30) }
        assertTrue(hold.isActive, "a leased hold is never evicted for the read beside it")
        hold.retire()
        hold.release()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a refused admission evicts an idle hold when that admits it`() {
        val ledger = ReadLedger(capacity = 100)
        val evicted = AtomicInteger(0)
        val hold = idle(ledger, 60) { evicted.incrementAndGet() }
        ledger.open().use { reservation ->
            reservation.reserve(50)
            assertEquals(50L, ledger.inFlightBytes, "the hold made way and the read is booked")
            assertEquals(0L, ledger.sharedBytes)
        }
        assertEquals(1, evicted.get())
        assertFalse(hold.isActive)
        assertFalse(hold.lease(), "an evicted hold takes no lease")
        assertEquals(0L, ledger.refusals, "an admission that evicted is not a refusal")
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `an eviction whose freed room a reserve takes first ends in one ordinary refusal with nothing leaked`() {
        val ledger = ReadLedger(capacity = 100)
        val taker = ledger.open()
        // The eviction callback runs between the free and the booking: a reserve made there takes the freed room first.
        idle(ledger, 60) { taker.reserve(60) }
        val reader = ledger.open()
        val refused = assertFailsWith<ReadBudgetExceeded> { reader.reserve(50) }
        assertFalse(refused.ownRequest)
        assertEquals(50L, refused.requested)
        assertEquals(1L, ledger.refusals, "the retried loop refused once, with no hold left to evict")
        assertEquals(60L, ledger.inFlightBytes, "the taker's room only: the hold was freed and the refused read holds nothing")
        assertEquals(0L, ledger.sharedBytes)
        reader.close()
        taker.close()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `an idle hold stays when evicting it would still not admit the reader`() {
        val ledger = ReadLedger(capacity = 100)
        val evicted = AtomicInteger(0)
        val hold = idle(ledger, 30) { evicted.incrementAndGet() }
        ledger.open().use { sibling ->
            sibling.reserve(50)
            ledger.open().use { reservation ->
                val error = assertFailsWith<ReadBudgetExceeded> { reservation.reserve(80) } // 50 + 80 > 100 even without the hold
                assertFalse(error.ownRequest)
            }
        }
        assertEquals(0, evicted.get())
        assertTrue(hold.isActive)
        assertEquals(30L, ledger.sharedBytes)
        assertEquals(30L, ledger.inFlightBytes)
        hold.retire()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a leased hold is never evicted and the reader is refused for contention`() {
        val ledger = ReadLedger(capacity = 100)
        val evicted = AtomicInteger(0)
        val hold = settled(ledger, 60) { evicted.incrementAndGet() }
        ledger.open().use { reservation ->
            val error = assertFailsWith<ReadBudgetExceeded> { reservation.reserve(50) }
            assertFalse(error.ownRequest)
        }
        assertEquals(0, evicted.get())
        assertTrue(hold.isActive)
        assertEquals(1L, ledger.refusals)
        hold.release()
        hold.retire()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a reader that queues while the hold is idle is granted at once by evicting it`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val evicted = AtomicInteger(0)
        val hold = idle(ledger, 60) { evicted.incrementAndGet() }
        ledger.open().use { sibling ->
            sibling.reserve(30)
            ledger.open().use { reservation ->
                assertTrue(reservation.awaitRoom(50, long), "90 + 50 does not fit, 90 - 60 + 50 does: granted on queueing")
                assertEquals(80L, ledger.inFlightBytes)
            }
        }
        assertEquals(1, evicted.get())
        assertFalse(hold.isActive)
        assertFalse(ledger.hasWaiters)
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `the last lease released while a reader waits evicts the hold and grants the waiter`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val evicted = AtomicInteger(0)
        val hold = settled(ledger, 60) { evicted.incrementAndGet() }
        val sibling = ledger.open().also { it.reserve(30) }
        val granted = mutableListOf<Long>()
        val job = waiter(ledger, 50, granted)
        awaitQueued(ledger, 1)
        assertEquals(0, evicted.get(), "leased: the waiter queues")

        hold.release()
        assertEquals(1, evicted.get())
        assertFalse(ledger.hasWaiters)
        withTimeout(5_000) { while (granted.isEmpty()) yield() }
        assertEquals(80L, ledger.inFlightBytes)
        assertEquals(0L, ledger.sharedBytes)

        job.cancel()
        job.join()
        sibling.close()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a close that leaves the first waiter short evicts the idle hold when that grants it`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val evicted = AtomicInteger(0)
        val hold = idle(ledger, 40) { evicted.incrementAndGet() }
        val large = ledger.open().also { it.reserve(40) }
        val small = ledger.open().also { it.reserve(20) }
        val granted = mutableListOf<Long>()
        val job = waiter(ledger, 70, granted)
        awaitQueued(ledger, 1)
        assertEquals(0, evicted.get(), "100 - 40 + 70 does not fit: nobody is admitted by an eviction, so none happens")

        small.close() // 80 in flight: 80 - 40 + 70 still does not fit
        assertEquals(0, evicted.get())
        assertTrue(hold.isActive)

        large.close() // 40 in flight: 40 + 70 does not fit, 70 fits only with the hold gone
        assertEquals(1, evicted.get())
        withTimeout(5_000) { while (granted.isEmpty()) yield() }
        assertEquals(70L, ledger.inFlightBytes)

        job.cancel()
        job.join()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a retired hold takes no lease and frees its bytes when its last lease is released`() {
        val ledger = ReadLedger(capacity = 100)
        val evicted = AtomicInteger(0)
        val hold = settled(ledger, 60) { evicted.incrementAndGet() }
        assertTrue(hold.lease())
        hold.retire()
        hold.retire() // idempotent
        assertFalse(hold.isActive)
        assertFalse(hold.lease(), "a retired hold takes no new lease")
        assertEquals(60L, ledger.sharedBytes, "its leases still read it: it stays booked")
        hold.release()
        assertEquals(60L, ledger.inFlightBytes)
        hold.release()
        assertEquals(0L, ledger.inFlightBytes)
        assertEquals(0L, ledger.sharedBytes)
        assertEquals(0, evicted.get())
        assertFailsWith<IllegalStateException> { hold.release() }
        assertEquals(0L, ledger.inFlightBytes, "a lease count never goes negative and nothing is released twice")
    }

    /**
     * An idle ACTIVE hold and a waiter its room would admit never coexist (eviction grants that waiter first), so the waiter here queues
     * behind a LEASED hold: retiring it keeps it booked for its lease, and the last release frees it and grants the waiter. An idle hold
     * retired with nobody waiting is freed at once.
     */
    @Test
    fun `retiring frees an idle hold at once and a leased one at its last release, which grants the waiter`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val evicted = AtomicInteger(0)
        val first = idle(ledger, 30) { evicted.incrementAndGet() }
        assertEquals(0, first.retire(), "retired with no lease: freed by this call")
        assertEquals(null, first.retire(), "idempotent: nothing changed")
        assertEquals(0L, ledger.inFlightBytes, "idle: freed at once")
        assertEquals(0L, ledger.sharedBytes)

        val hold = settled(ledger, 60) { evicted.incrementAndGet() }
        val sibling = ledger.open().also { it.reserve(30) }
        val granted = mutableListOf<Long>()
        val job = waiter(ledger, 50, granted)
        awaitQueued(ledger, 1)
        assertEquals(1, hold.retire(), "retired under one lease")
        assertTrue(ledger.hasWaiters, "retired but leased: still booked")
        hold.release()
        assertFalse(ledger.hasWaiters)
        withTimeout(5_000) { while (granted.isEmpty()) yield() }
        assertEquals(80L, ledger.inFlightBytes)
        assertEquals(0, evicted.get(), "retirement never calls the eviction callback")

        job.cancel()
        job.join()
        sibling.close()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a background reservation never evicts a hold`() {
        val ledger = ReadLedger(capacity = 100)
        val evicted = AtomicInteger(0)
        val hold = idle(ledger, 60) { evicted.incrementAndGet() }
        ledger.open(countRefusals = false, background = true).use { background ->
            assertFalse(assertFailsWith<ReadBudgetExceeded> { background.reserve(50) }.ownRequest)
        }
        ledger.open(countRefusals = false, background = true).use { background ->
            background.reserve(30)
            assertFailsWith<ReadBudgetExceeded> { background.charge(50) } // the overflow of 20 does not fit either
        }
        assertEquals(0, evicted.get())
        assertTrue(hold.isActive)
        assertEquals(0L, ledger.refusals)
        hold.retire()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `adopting moves bytes from a reservation to the hold without moving the total`() {
        val ledger = ReadLedger(capacity = 100)
        val hold = settled(ledger, 20)
        val reservation = ledger.open().also { it.reserve(50) }
        reservation.charge(30)
        assertFailsWith<IllegalArgumentException> { hold.adopt(reservation, 31) }
        assertEquals(70L, ledger.inFlightBytes)
        assertTrue(hold.adopt(reservation, 30))
        assertEquals(50L, hold.bytes)
        assertEquals(50L, ledger.sharedBytes)
        assertEquals(70L, ledger.inFlightBytes, "the total does not move")
        reservation.close()
        assertEquals(50L, ledger.inFlightBytes, "the reservation released only what it still held")
        hold.retire()
        hold.release()
        assertEquals(0L, ledger.inFlightBytes)
        assertEquals(0L, ledger.sharedBytes)
    }

    @Test
    fun `a retired hold adopts nothing and the reservation keeps its bytes`() {
        val ledger = ReadLedger(capacity = 100)
        val hold = settled(ledger, 20)
        hold.retire()
        ledger.open().use { reservation ->
            reservation.reserve(30)
            reservation.charge(30)
            assertFalse(hold.adopt(reservation, 30))
            assertEquals(20L, hold.bytes)
            assertEquals(50L, ledger.inFlightBytes)
        }
        assertEquals(20L, ledger.inFlightBytes)
        hold.release()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `the eviction callback runs once on eviction and never on retire`() {
        val ledger = ReadLedger(capacity = 100)
        val calls = mutableListOf<ReadLedger.SharedHold>()
        val evictable = idle(ledger, 60) { calls += it }
        ledger.open().use { it.reserve(50) }
        ledger.open().use { it.reserve(90) } // nothing left to evict: the callback is not called again
        assertEquals(listOf(evictable), calls)

        val retired = idle(ledger, 60) { calls += it }
        retired.retire()
        ledger.open().use { it.reserve(90) }
        assertEquals(listOf(evictable), calls)
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a second active hold is refused`() {
        val ledger = ReadLedger(capacity = 100)
        val first = settled(ledger, 20)
        val second = ledger.open().also { it.reserve(30) }
        second.charge(10)
        assertFailsWith<IllegalStateException> { second.settleShared {} }
        assertEquals(50L, ledger.inFlightBytes, "the refused settle changed nothing")
        second.close()
        assertEquals(20L, ledger.inFlightBytes)
        first.retire()
        // Once the first is retired a new hold may settle.
        val third = settled(ledger, 10)
        assertEquals(30L, ledger.sharedBytes)
        first.release()
        third.retire()
        third.release()
        assertEquals(0L, ledger.inFlightBytes)
        assertEquals(0L, ledger.sharedBytes)
    }

    @Test
    fun `leases, releases, admissions and evictions racing each other leave nothing booked`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 1_000)
        val current = AtomicReference<ReadLedger.SharedHold?>(null)
        val settles = AtomicInteger(0)
        val workers = (0 until 16).map { worker ->
            async(Dispatchers.Default) {
                repeat(400) { i ->
                    when ((i + worker) % 5) {
                        0 -> current.get()?.let { hold ->
                            if (hold.lease()) {
                                try {
                                    ledger.open(beside = hold).use { runCatching { it.reserve(50) } }
                                } finally {
                                    hold.release()
                                }
                            }
                        }
                        1 -> ledger.open().use { runCatching { it.reserve(600) } } // evicts an idle hold when that admits it
                        2 -> ledger.open().use { reservation ->
                            runCatching {
                                reservation.reserve(400)
                                reservation.charge(300)
                                reservation.settleShared { evicted -> current.compareAndSet(evicted, null) }
                            }.onSuccess { hold ->
                                settles.incrementAndGet()
                                current.set(hold)
                                hold.release()
                            }
                        }
                        3 -> current.get()?.retire()
                        else -> ledger.open().use { reservation ->
                            if (reservation.awaitRoom(200, 1)) reservation.reserve(200)
                        }
                    }
                }
            }
        }
        withTimeout(60_000) { workers.awaitAll() }
        assertTrue(settles.get() > 0, "the race settled holds")
        current.get()?.retire()
        assertEquals(0L, ledger.sharedBytes, "every hold byte was released exactly once")
        assertEquals(0L, ledger.inFlightBytes)
        assertFalse(ledger.hasWaiters)
        assertNotNull(ledger.snapshot())
    }
}
