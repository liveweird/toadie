package ch.nokillswit

import ch.nokillswit.infra.concurrency.MAX_READ_WAITERS
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.ReadWaitLane
import ch.nokillswit.infra.concurrency.withWaitingReservation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Pure tests of the 2.48.0 wait queue in `infra/concurrency/ReadLedger.kt` and `ReadWait.kt` (`.claude/docs/security.md` "Heavy reads
 * wait briefly before a 429"). Every test runs on ONE `runBlocking` thread, so the interleavings are the ones written here: a waiter
 * runs up to its suspension when the test yields, and a grant is observed only when the test yields again. No sleeps.
 */
class ReadLedgerWaitTest {

    private val long = 60_000L

    /** Yields until [ledger] has [count] waiters queued (each launched waiter runs up to its suspension). */
    private suspend fun awaitQueued(ledger: ReadLedger, count: Int, queued: () -> Int) {
        withTimeout(5_000) {
            while (queued() < count || (count > 0 && !ledger.hasWaiters)) yield()
        }
    }

    private fun CoroutineScope.waiter(
        ledger: ReadLedger,
        bytes: Long,
        granted: MutableList<Long>,
        lane: ReadWaitLane = ReadWaitLane.USER,
    ): Job = launch {
        ledger.open().use { reservation ->
            if (reservation.awaitRoom(bytes, long, lane)) {
                synchronized(granted) { granted += bytes }
                reservation.reserve(bytes) // drawn from the granted credit: the shared total does not move
                kotlinx.coroutines.awaitCancellation()
            }
        }
    }

    @Test
    fun `a queued reader is granted the room a closing reservation releases, as credit its reserve draws on`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val first = ledger.open().also { it.reserve(80) }
        val granted = mutableListOf<Long>()
        val job = waiter(ledger, 60, granted)
        awaitQueued(ledger, 1) { ledger.waited.toInt() }
        assertTrue(ledger.hasWaiters)
        assertEquals(80L, ledger.inFlightBytes)

        first.close()
        assertEquals(60L, ledger.inFlightBytes, "the close booked the waiter's room at once")
        assertFalse(ledger.hasWaiters)
        withTimeout(5_000) { while (granted.isEmpty()) yield() }
        assertEquals(listOf(60L), granted)
        assertEquals(60L, ledger.inFlightBytes, "the waiter's reserve drew its credit: nothing booked twice")

        job.cancel()
        job.join()
        assertEquals(0L, ledger.inFlightBytes)
        assertEquals(0L, ledger.refusals, "a reader that waited is not a refusal")
    }

    @Test
    fun `waiters are granted first-fit in arrival order, and one that does not fit never blocks a later one`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val holder = ledger.open().also { it.reserve(100) }
        val granted = mutableListOf<Long>()
        val jobs = listOf(70L, 50L, 30L).map { waiter(ledger, it, granted) }
        awaitQueued(ledger, 3) { ledger.waited.toInt() }

        holder.close()
        // 70 fits first; 50 no longer fits beside it (120); 30 does (100).
        assertEquals(100L, ledger.inFlightBytes)
        assertTrue(ledger.hasWaiters, "the 50-byte reader still waits")
        withTimeout(5_000) { while (granted.size < 2) yield() }
        assertEquals(listOf(70L, 30L), granted.sorted().reversed())

        jobs[0].cancel()
        jobs[0].join()
        // The 70 released: the 50 still queued fits now (30 + 50).
        withTimeout(5_000) { while (granted.size < 3) yield() }
        assertEquals(80L, ledger.inFlightBytes)
        jobs.forEach { it.cancel() }
        jobs.forEach { it.join() }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a wait that runs out of time holds nothing and leaves the queue`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        ledger.open().use { holder ->
            holder.reserve(100)
            ledger.open().use { reservation ->
                assertFalse(reservation.awaitRoom(50, 1))
            }
            assertFalse(ledger.hasWaiters)
            assertEquals(100L, ledger.inFlightBytes)
        }
        assertEquals(0L, ledger.inFlightBytes)
        assertEquals(1L, ledger.waited)
    }

    @Test
    fun `a cancelled waiter leaves the queue, and a later close grants nothing to it`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val holder = ledger.open().also { it.reserve(100) }
        val granted = mutableListOf<Long>()
        val job = waiter(ledger, 60, granted)
        awaitQueued(ledger, 1) { ledger.waited.toInt() }
        job.cancel()
        job.join()
        assertFalse(ledger.hasWaiters)
        holder.close()
        assertEquals(0L, ledger.inFlightBytes)
        assertTrue(granted.isEmpty())
    }

    @Test
    fun `a grant that races the waiter's cancellation is applied to its reservation and released by its close`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val holder = ledger.open().also { it.reserve(100) }
        val job = launch { ledger.open().use { it.awaitRoom(60, long) } }
        awaitQueued(ledger, 1) { ledger.waited.toInt() }
        holder.close() // grants 60 on the waiter's behalf; the waiter has not resumed yet (one thread)
        assertEquals(60L, ledger.inFlightBytes)
        job.cancel() // cancelled before it ever runs again
        job.join()
        assertEquals(0L, ledger.inFlightBytes, "the granted room is never lost")
    }

    @Test
    fun `room already free when the reader queues is granted at once`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        ledger.open().use { reservation ->
            assertTrue(reservation.awaitRoom(50, long))
            assertEquals(50L, ledger.inFlightBytes)
            reservation.reserve(50)
            assertEquals(50L, ledger.inFlightBytes)
            reservation.reserve(10) // beyond the credit: booked on top as usual
            assertEquals(60L, ledger.inFlightBytes)
        }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `the queue holds at most sixteen readers, and at most two of them from the integration lane`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val holder = ledger.open().also { it.reserve(100) }
        val granted = mutableListOf<Long>()
        val integration = List(ReadWaitLane.INTEGRATION.maxWaiters) { waiter(ledger, 10, granted, ReadWaitLane.INTEGRATION) }
        awaitQueued(ledger, 2) { ledger.waited.toInt() }
        ledger.open().use { assertFalse(it.awaitRoom(10, long, ReadWaitLane.INTEGRATION), "a third integration waiter is refused") }

        val users = List(MAX_READ_WAITERS - 2) { waiter(ledger, 10, granted) }
        awaitQueued(ledger, MAX_READ_WAITERS) { ledger.waited.toInt() }
        ledger.open().use { assertFalse(it.awaitRoom(10, long), "the seventeenth waiter is refused at once") }

        (integration + users).forEach { it.cancel() }
        (integration + users).forEach { it.join() }
        holder.close()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `only an empty reservation waits`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        ledger.open().use { reservation ->
            reservation.reserve(10)
            assertFailsWith<IllegalStateException> { reservation.awaitRoom(10, long) }
        }
    }

    @Test
    fun `a background reader is refused while a reader waits, a fitting user reader is still admitted`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val holder = ledger.open().also { it.reserve(50) }
        val granted = mutableListOf<Long>()
        val job = waiter(ledger, 60, granted)
        awaitQueued(ledger, 1) { ledger.waited.toInt() }

        ledger.open(countRefusals = false, background = true).use { background ->
            val error = assertFailsWith<ReadBudgetExceeded> { background.reserve(10) }
            assertFalse(error.ownRequest)
        }
        ledger.open().use { user -> user.reserve(10) }
        assertEquals(0L, ledger.refusals, "the background refusal is not counted")

        holder.close()
        withTimeout(5_000) { while (granted.isEmpty()) yield() }
        ledger.open(countRefusals = false, background = true).use { it.reserve(10) } // nobody waits now
        job.cancel()
        job.join()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a waiting read retries on the granted room and is not a refusal`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val holder = ledger.open().also { it.reserve(70) }
        var attempts = 0
        val read = async {
            ledger.withWaitingReservation(ReadWait(long)) { reservation ->
                attempts++
                reservation.reserve(60)
                assertEquals(60L, reservation.reserved)
                "done"
            }
        }
        awaitQueued(ledger, 1) { ledger.waited.toInt() }
        assertEquals(1, attempts)
        holder.close()
        assertEquals("done", read.await())
        assertEquals(2, attempts)
        assertEquals(0L, ledger.refusals)
        assertEquals(1L, ledger.waited)
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a waiting read beside a hold retries on the granted room`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val built = ledger.open().also { it.reserve(40) }
        built.charge(40)
        val hold = built.settleShared {} // leased by the read below for its whole life
        val sibling = ledger.open().also { it.reserve(40) }
        var attempts = 0
        val read = async {
            ledger.withWaitingReservation(ReadWait(long), beside = hold) { reservation ->
                attempts++
                reservation.reserve(30) // 40 + 40 + 30 > 100, but 40 + 30 fits beside the hold: contention, so it waits
                "done"
            }
        }
        awaitQueued(ledger, 1) { ledger.waited.toInt() }
        assertEquals(1, attempts)
        sibling.close()
        assertEquals("done", read.await())
        assertEquals(2, attempts)
        assertTrue(hold.isActive, "a leased hold is never evicted for the read beside it")
        assertEquals(0L, ledger.refusals)
        assertEquals(40L, ledger.inFlightBytes)
        hold.retire()
        hold.release()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `an uncounted own-request refusal beside a hold leaves the refusal counter alone`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val built = ledger.open().also { it.reserve(60) }
        built.charge(60)
        val hold = built.settleShared {}
        val error = assertFailsWith<ReadBudgetExceeded> {
            ledger.withWaitingReservation(ReadWait(long), beside = hold, countOwnRequest = false) { it.reserve(50) }
        }
        assertTrue(error.ownRequest, "50 can never fit beside the 60 it reads")
        assertEquals(0L, ledger.refusals, "the caller's fallback counts its own verdict")
        assertEquals(0L, ledger.waited, "an own request never waits")
        // The same refusal counted (the default) is one refusal.
        assertFailsWith<ReadBudgetExceeded> { ledger.withWaitingReservation(ReadWait(long), beside = hold) { it.reserve(50) } }
        assertEquals(1L, ledger.refusals)
        hold.retire()
        hold.release()
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a waiting read whose time runs out is refused for contention and counted once`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        ledger.open().use { holder ->
            holder.reserve(70)
            val error = assertFailsWith<ReadBudgetExceeded> {
                ledger.withWaitingReservation(ReadWait(1)) { it.reserve(60) }
            }
            assertFalse(error.ownRequest)
            assertEquals(1L, ledger.refusals)
        }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a read too large on its own never waits`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val error = assertFailsWith<ReadBudgetExceeded> {
            ledger.withWaitingReservation(ReadWait(long)) { it.reserve(200) }
        }
        assertTrue(error.ownRequest)
        assertEquals(0L, ledger.waited)
        assertEquals(1L, ledger.refusals)
    }

    @Test
    fun `no wait budget answers a contention refusal at once`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        ledger.open().use { holder ->
            holder.reserve(70)
            assertFailsWith<ReadBudgetExceeded> { ledger.withWaitingReservation(ReadWait.NONE) { it.reserve(60) } }
        }
        assertEquals(0L, ledger.waited)
        assertEquals(1L, ledger.refusals)
    }

    @Test
    fun `a read refused inside a charge is granted the overflow too, and its retry books it once`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val holder = ledger.open().also { it.reserve(30) }
        val held = mutableListOf<Long>()
        val read = async {
            ledger.withWaitingReservation(ReadWait(long)) { reservation ->
                reservation.reserve(60)
                reservation.charge(90) // 60 from the prepaid pool, 30 beyond it: refused beside the holder on the first attempt
                held += ledger.inFlightBytes
            }
        }
        awaitQueued(ledger, 1) { ledger.waited.toInt() }
        holder.close()
        read.await()
        assertEquals(listOf(90L), held, "the retry holds the 90 it asked for, never 90 plus the overflow again")
        assertEquals(0L, ledger.inFlightBytes)
        assertEquals(0L, ledger.refusals)
    }

    @Test
    fun `recycle folds unused credit into the prepaid pool instead of counting it twice`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 200)
        ledger.open().use { reservation ->
            assertTrue(reservation.awaitRoom(80, long))
            reservation.reserve(50) // 30 of the credit unused
            reservation.recycle()
            reservation.reserve(30) // a later reserve must not draw the same 30 again
            assertEquals(110L, ledger.inFlightBytes, "80 granted plus 30 newly booked: the folded credit is not drawn again")
        }
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a background reader's decode overflow is not refused because a reader waits`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 100)
        val background = ledger.open(countRefusals = false, background = true).also { it.reserve(40) }
        val granted = mutableListOf<Long>()
        val job = waiter(ledger, 70, granted) // 40 + 70 > 100: queued
        awaitQueued(ledger, 1) { ledger.waited.toInt() }
        background.charge(50) // 40 prepaid + 10 overflow: fits, and an admitted evaluation never yields mid-way
        assertEquals(50L, ledger.inFlightBytes)
        background.close()
        withTimeout(5_000) { while (granted.isEmpty()) yield() }
        job.cancel()
        job.join()
        assertEquals(0L, ledger.inFlightBytes)
    }
}
