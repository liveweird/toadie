package ch.nokillswit.infra.concurrency

import ch.nokillswit.authz.TooManyRequestsException
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The process-wide READ memory budget (2.4.0, relocated here from `entities/` in 2.19.0): every
 * whole-workspace read charges the raw bytes it loads and the estimated heap of what it decodes
 * against one [ReadLedger], so a read that cannot fit answers a named `400`/`429` instead of
 * exhausting the heap. Derived from `-Xmx256m` (`server/build.gradle.kts`): a ~170 MiB old
 * generation, ~130 MiB of it headroom after the ~21 MiB idle baseline, half of that headroom the
 * ledger — change the two together. Writers are exempt (serialized by the V28 lock, at most one
 * raw candidate set at a time). `.claude/docs/security.md` "Entity read memory budget".
 */
const val READ_BUDGET_BYTES = 64L * 1024 * 1024

/**
 * Thrown by [ReadLedger.Reservation.reserve] and [ReadLedger.Reservation.charge] when the bytes do
 * not fit. [ownRequest] is true when THIS reservation alone would exceed the capacity (the
 * caller's workspace is too large — a `400`), false when other in-flight reads hold the room
 * (contention — a `429`). A ledger refusal always names the bytes it asked for; [requested] 0 is a contention refusal that booked
 * nothing (2.49.0: the shared workspace's build lock did not come in time), which `withWaitingReservation` rethrows as it is — there is
 * no room to wait for.
 */
class ReadBudgetExceeded(val ownRequest: Boolean, val requested: Long) :
    RuntimeException("read budget exceeded (ownRequest=$ownRequest, requested=$requested)")

/** The most reads queued for room at once, every [ReadWaitLane] together (2.48.0). The next one is refused at once. */
const val MAX_READ_WAITERS = 16

/**
 * Who is waiting for room (2.48.0, `.claude/docs/security.md` "Heavy reads wait briefly before a 429"): a user's `/api/v1` read, or a
 * machine read under `/integration/`, which may hold at most [maxWaiters] of the [MAX_READ_WAITERS] places so it never crowds users out.
 */
enum class ReadWaitLane(val maxWaiters: Int) {
    USER(MAX_READ_WAITERS),
    INTEGRATION(2),
}

// Operational only (never audited, `.claude/docs/observability.md` "Not audit events"): sizes, no
// caller and no content. The `JqCalculation.kt` named-logger idiom.
private val log = LoggerFactory.getLogger("ch.nokillswit.infra.concurrency.ReadLedger")

/**
 * One reading of the [ReadLedger] for the telemetry sampler ([ReadLedger.snapshot]): the bytes held now, the highest in-flight
 * total since the previous [ReadLedger.endInterval] ([intervalPeak]), the refusals since the process started (a cumulative counter -
 * the sampler differences it) and the [capacity].
 */
class LedgerSnapshot(
    val inFlightBytes: Long,
    val intervalPeak: Long,
    val refusals: Long,
    val capacity: Long,
    val waited: Long = 0,
    /** The part of [inFlightBytes] held by [ReadLedger.SharedHold]s (2.49.0): booked on the same total, reported separately. */
    val sharedBytes: Long = 0,
)

/**
 * The process-wide in-flight read ledger — one per application; a test seam via its capacity.
 * A read PREPAYS: [Reservation.reserve] books its whole conservative estimate in one step (it is
 * admitted or refused up front, nothing is held while deciding), and the per-row decode
 * [Reservation.charge]s that follow draw that prepaid pool down instead of moving the shared
 * total. N concurrent reads therefore admit exactly floor(capacity / estimate) and the rest are
 * refused immediately, rather than every read discovering the overflow row by row.
 *
 * Since 2.48.0 a refused reader may instead QUEUE for the room it asked for ([Reservation.awaitRoom]): a closing reservation grants
 * the waiters, first-fit in arrival order, the bytes it released, as credit their next [Reservation.reserve] draws on. A reader that
 * fits when it arrives is still admitted at once (a waiter that does not fit never blocks one that does); a background reader
 * ([open] `background`) is refused while anyone waits.
 *
 * Since 2.49.0 the ledger also books LONG-LIVED content ([SharedHold], `.claude/docs/security.md` "A long-lived shared holder is
 * charged to the read ledger and makes way under pressure"): a reservation that built it settles into the hold
 * ([Reservation.settleShared]), readers lease it, and while nobody leases it the hold is EVICTED whenever that admits a refused or
 * a waiting reader. Its bytes stay on the one in-flight total, so the figure the heap bound rests on is still the whole truth.
 */
class ReadLedger(private val capacity: Long = READ_BUDGET_BYTES) {
    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val inFlight = AtomicLong(0)
    private val peakSeen = AtomicLong(0)
    private val intervalPeak = AtomicLong(0)

    /** The highest in-flight total since the latest [snapshot]: what the next interval starts with when [endInterval] commits it. */
    private val sinceSnapshot = AtomicLong(0)
    private val refusalCount = AtomicLong(0)

    /** Guards [waiters] and every grant; the admission fast path ([Reservation.reserve]) never takes it. */
    private val waitLock = Any()
    private val waiters = ArrayDeque<Waiter>()
    private val waiterCount = AtomicInteger(0)
    private val waitedCount = AtomicLong(0)

    /** The one ACTIVE hold (2.49.0), or null; read and written under [waitLock] only. */
    private var activeShared: SharedHold? = null

    /** Bytes of every hold not yet freed ([sharedBytes]); moved under [waitLock] only, read lock-free. */
    private val sharedTotal = AtomicLong(0)

    private class Waiter(val bytes: Long, val lane: ReadWaitLane) {
        val signal = CompletableDeferred<Unit>()

        /** Set under [waitLock] when the room is booked on the waiter's behalf; read by the waiter under the same lock. */
        var granted = false
    }

    /** The highest in-flight total observed (a test seam: "one read, not two"). */
    val peak: Long get() = peakSeen.get()

    /** The bytes currently reserved across every open reservation. */
    val inFlightBytes: Long get() = inFlight.get()

    /** The reads refused so far (own-request 400s and contention 429s alike). */
    val refusals: Long get() = refusalCount.get()

    /** True while at least one reader is queued for room: a background reader yields to it (2.48.0). */
    val hasWaiters: Boolean get() = waiterCount.get() > 0

    /** The readers that have queued for room so far, granted or not (a cumulative counter, like [refusals]). */
    val waited: Long get() = waitedCount.get()

    /** Bytes of every [SharedHold] not yet freed — ACTIVE ones and RETIRED ones still leased (2.49.0); a part of [inFlightBytes]. */
    val sharedBytes: Long get() = sharedTotal.get()

    /** Whether a read of [bytes] could ever fit beside [hold] (2.49.0): the hold's bytes plus the read's within the capacity. */
    fun fitsBeside(hold: SharedHold, bytes: Long): Boolean = hold.bytes + bytes <= capacity

    /**
     * Counts one refusal that no reservation counted itself: a reader that opened its attempts with `countRefusals = false` and is
     * finally refused (its wait ended without room, or it was too large) counts once here, so a read that waited and then succeeded
     * is never a refusal (2.48.0).
     */
    fun countRefusal() {
        refusalCount.incrementAndGet()
    }

    /**
     * The telemetry sampler's reading: in-flight bytes, the interval peak, the refusal count and the capacity. It does NOT end the
     * interval - that happens only when the sampler has durably stored the figure ([endInterval]), so a failed write loses no peak:
     * the next reading still covers it. It starts the "since this snapshot" accumulator that [endInterval] hands to the next
     * interval. The lifetime [peak] seam is untouched.
     */
    fun snapshot(): LedgerSnapshot {
        val held = inFlight.get()
        sinceSnapshot.set(held)
        return LedgerSnapshot(held, maxOf(held, intervalPeak.get()), refusalCount.get(), capacity, waitedCount.get(), sharedTotal.get())
    }

    /**
     * Ends the interval of the latest [snapshot], whose figures have been stored: the next interval starts from the highest total
     * reached SINCE that snapshot (a burst that came and went in between is kept, however small) and from what is held right now.
     * Admission and accounting are untouched - this only moves the telemetry peak.
     */
    fun endInterval() {
        // snapshot() and endInterval() both run on the sampler; only add() moves sinceSnapshot concurrently, so a changed value
        // after the set means a reservation landed in between - recompute so its peak is never dropped.
        do {
            val since = sinceSnapshot.get()
            intervalPeak.set(maxOf(since, inFlight.get()))
        } while (sinceSnapshot.get() != since)
    }

    /**
     * Opens a reservation. [countRefusals] false keeps THIS reservation's refusals out of [refusals] (and so out of the telemetry pressure
     * figures): the conformance reconciler, whose refused cycles are retried and are not user-facing traffic, and a waiting reader's
     * attempts ([withWaitingReservation], which counts the final refusal once). [background] true refuses this reservation's every
     * booking while a reader is queued for room ([hasWaiters]), so the reconciler never takes room a user is waiting for (2.48.0), and
     * never evicts a [SharedHold]. [beside] names the hold a read leases and computes over (2.49.0): the read can never fit beside it
     * when the hold's bytes plus its own exceed the capacity, so such a refusal is the read's OWN request, not contention.
     */
    fun open(countRefusals: Boolean = true, background: Boolean = false, beside: SharedHold? = null): Reservation =
        Reservation(countRefusals, background, beside)

    /**
     * Books [bytes] for a waiter without refusing: false when they do not fit. Called under [waitLock] only (by [grantLocked]); the
     * lock-free [Reservation.reserve] path may race it, which the compare-and-set settles.
     */
    private fun tryBook(bytes: Long): Boolean {
        while (true) {
            val current = inFlight.get()
            val next = current + bytes
            if (next > capacity) return false
            if (inFlight.compareAndSet(current, next)) {
                recordPeak(next)
                return true
            }
        }
    }

    private fun recordPeak(next: Long) {
        peakSeen.accumulateAndGet(next, ::maxOf)
        // sinceSnapshot first: endInterval() re-reads it to detect a reservation that landed while it ran.
        sinceSnapshot.accumulateAndGet(next, ::maxOf)
        intervalPeak.accumulateAndGet(next, ::maxOf)
    }

    /**
     * Grants every queued waiter whose bytes fit now, first-fit in arrival order, and returns them. Caller holds [waitLock] and wakes
     * the returned waiters ([wake]) only AFTER leaving it: a waiter resumed inline (an unconfined dispatcher, the same Netty event loop)
     * must never run its retried read while the lock is held.
     */
    private fun grantLocked(): List<Waiter> {
        val granted = mutableListOf<Waiter>()
        grantPassLocked(granted)
        // 2.49.0: an idle shared hold makes way when that grants a waiter the pass above left short — never otherwise.
        val hold = activeShared
        if (hold != null && hold.idleLocked && waiters.any { inFlight.get() - hold.bytes + it.bytes <= capacity }) {
            evictLocked(hold)
            grantPassLocked(granted)
        }
        return granted
    }

    /** One first-fit pass over the queue in arrival order, adding every waiter it books to [granted]. Caller holds [waitLock]. */
    private fun grantPassLocked(granted: MutableList<Waiter>) {
        val iterator = waiters.iterator()
        while (iterator.hasNext()) {
            val waiter = iterator.next()
            if (tryBook(waiter.bytes)) {
                waiter.granted = true
                iterator.remove()
                waiterCount.decrementAndGet()
                granted += waiter
            }
        }
    }

    /**
     * Frees an idle ACTIVE [hold] (2.49.0): its bytes leave the total and its callback drops the owner's reference. Caller holds
     * [waitLock], has checked that nobody leases it, and that freeing it admits a reader (the caller's own booking or a waiter's).
     */
    private fun evictLocked(hold: SharedHold) {
        hold.freeLocked()
        hold.onEvicted(hold)
    }

    /**
     * The refusal path's eviction (2.49.0): when an idle [SharedHold] stands between a non-background reservation and the [bytes] it
     * asks for, the hold is evicted and the bytes booked in the same locked step; the room left over goes to the queue. [Eviction.NONE]
     * (nothing evicted) when no idle hold exists or evicting it would still not admit the reservation; [Eviction.EVICTED] when the hold
     * was evicted but the booking found the freed room taken — a lock-free [Reservation.reserve] on another thread booked it between
     * the free and the booking — so the caller goes back to its compare-and-set loop instead of refusing (with no hold left to evict,
     * the loop either books or refuses on the ledger's own figures).
     *
     * That race has no deterministic test: the free and the booking are one step under [waitLock], and the only code that runs
     * between them is the eviction callback, which runs on the evicting thread and can only TAKE room (a reserve it makes is still
     * held when the booking runs). Room taken there and given back before the retry needs a second thread to close its reservation
     * exactly between this function returning and the loop's next read — a timing no gate can reach without a hook inside
     * `Reservation.add`.
     * `ReadLedgerSharedTest` pins the deterministic half: the room taken in the callback, the booking failing, and the retried loop
     * ending in one ordinary refusal with nothing leaked.
     */
    private fun admitByEviction(bytes: Long): Eviction {
        var granted: List<Waiter> = emptyList()
        val outcome = synchronized(waitLock) {
            val hold = activeShared
            if (hold == null || !hold.idleLocked || inFlight.get() - hold.bytes + bytes > capacity) return Eviction.NONE
            evictLocked(hold)
            val booked = tryBook(bytes)
            granted = grantLocked()
            if (booked) Eviction.BOOKED else Eviction.EVICTED
        }
        wake(granted)
        return outcome
    }

    /** What [admitByEviction] did: nothing, evicted and booked, or evicted without booking (the freed room was taken first). */
    private enum class Eviction { NONE, BOOKED, EVICTED }

    private fun wake(granted: List<Waiter>) {
        granted.forEach { it.signal.complete(Unit) }
    }

    /** After bytes were released: hands them to the queue, if anyone waits. */
    private fun released() {
        if (waiterCount.get() == 0) return
        wake(synchronized(waitLock) { grantLocked() })
    }

    /**
     * A LONG-LIVED booking on the ledger's one in-flight total (2.49.0, `.claude/docs/security.md` "A long-lived shared holder is
     * charged to the read ledger and makes way under pressure"), created only by [Reservation.settleShared]. ACTIVE (at most one at a
     * time) it takes leases; [retire] makes it RETIRED (no new lease, freed when its last lease is released); an ACTIVE hold nobody
     * leases is EVICTED (FREED at once, [onEvicted] called) whenever that admits a refused or waiting reader. Every state change runs
     * under the ledger's wait lock, and waiters granted by one are woken after leaving it.
     */
    inner class SharedHold internal constructor(initialBytes: Long, internal val onEvicted: (SharedHold) -> Unit) {
        @Volatile
        private var booked = initialBytes
        private var leases = 1
        private var state = SharedState.ACTIVE

        /** The bytes booked on the in-flight total for this hold (what it held when it was freed, once FREED). */
        val bytes: Long get() = booked

        /** Leases taken and not released (a test seam). Read under [waitLock] by the ledger itself. */
        val leaseCount: Int get() = synchronized(waitLock) { leases }

        /** ACTIVE and leased by nobody: what eviction requires. Caller holds [waitLock]. */
        internal val idleLocked: Boolean get() = state == SharedState.ACTIVE && leases == 0

        /** True until the hold is retired or evicted (a test seam). */
        val isActive: Boolean get() = synchronized(waitLock) { state == SharedState.ACTIVE }

        /** Takes one lease: false unless the hold is ACTIVE (a RETIRED or FREED hold never takes a new one). */
        fun lease(): Boolean = synchronized(waitLock) {
            if (state != SharedState.ACTIVE) return false
            leases++
            true
        }

        /**
         * Releases one lease. The last one frees a RETIRED hold; an ACTIVE hold left idle stays booked but makes way at once for a
         * waiter that would fit without it. Waiters are woken after the lock is left.
         */
        fun release() {
            val granted = synchronized(waitLock) {
                check(leases > 0) { "a shared hold released more often than leased" }
                leases--
                if (leases > 0) return
                if (state == SharedState.RETIRED) freeLocked()
                grantLocked()
            }
            wake(granted)
        }

        /**
         * ACTIVE -> RETIRED: no new lease; freed at once when unleased, else by the last [release]. Idempotent; never calls
         * [onEvicted]. Answers the leases still holding it when this call retired it — 0: its bytes were freed here — or null when it
         * was not ACTIVE (already retired or evicted: nothing changed).
         */
        fun retire(): Int? {
            var granted: List<Waiter> = emptyList()
            val leased = synchronized(waitLock) {
                if (state != SharedState.ACTIVE) return null
                state = SharedState.RETIRED
                if (activeShared === this) activeShared = null
                if (leases == 0) {
                    freeLocked()
                    granted = grantLocked()
                }
                leases
            }
            wake(granted)
            return leased
        }

        /**
         * Moves [bytes] that [from] was CHARGED for since its last [Reservation.recycle] onto this hold: the reservation holds them no
         * longer, the hold does, and the in-flight total does not move. False (nothing moves) unless the hold is ACTIVE.
         */
        fun adopt(from: Reservation, bytes: Long): Boolean = synchronized(waitLock) {
            if (state != SharedState.ACTIVE) return false
            from.yieldCharged(bytes)
            booked += bytes
            sharedTotal.addAndGet(bytes)
            true
        }

        /** Releases this hold's bytes (RETIRED with no lease, or an idle ACTIVE one being evicted). Caller holds [waitLock]. */
        internal fun freeLocked() {
            check(state != SharedState.FREED) { "a shared hold freed twice" }
            state = SharedState.FREED
            if (activeShared === this) activeShared = null
            inFlight.addAndGet(-booked)
            sharedTotal.addAndGet(-booked)
        }
    }

    inner class Reservation(
        private val countRefusals: Boolean = true,
        private val background: Boolean = false,
        private val beside: SharedHold? = null,
    ) : AutoCloseable {
        private var held = 0L
        private var prepaid = 0L

        /** Bytes granted by [awaitRoom] and not yet drawn by a [reserve]: already [held], so a reserve takes them before adding. */
        private var credit = 0L
        private var reservedTotal = 0L
        private var chargedTotal = 0L
        private var overflowTotal = 0L
        private var closed = false

        /** Bytes booked through [reserve] (admission estimates), a test seam. */
        val reserved: Long get() = reservedTotal

        /** Bytes presented to [charge] so far (decode charges), a test seam. */
        val charged: Long get() = chargedTotal

        /** The part of [charged] that exceeded the prepaid pool and was reserved on top, a test seam. */
        val overflow: Long get() = overflowTotal

        /**
         * All-or-nothing admission: books the whole [estimate] on top of what this reservation
         * already holds in ONE step and adds it to the prepaid pool [charge] draws down, or throws
         * [ReadBudgetExceeded] with nothing held. May be called more than once per reservation (the
         * integration list's team-filter prologue precedes its read set — a bounded two-step).
         */
        fun reserve(estimate: Long) {
            check(!closed) { "reservation already closed" }
            if (estimate <= 0) return
            val fromCredit = minOf(credit, estimate)
            if (estimate > fromCredit) add(estimate - fromCredit)
            credit -= fromCredit
            prepaid += estimate
            reservedTotal += estimate
        }

        /**
         * Makes sure the next [bytes] of [charge]s are paid for, booking only what the prepaid pool lacks: for a reader that learns the
         * size of its next stage midway (the conversion export's response), so it is refused BEFORE doing that work, not inside it.
         */
        fun prepay(bytes: Long) {
            reserve(bytes - prepaid)
        }

        /**
         * Queues this EMPTY reservation for [bytes] of room (2.48.0) — the total a refused attempt asked for — for at most
         * [timeoutMillis]: true once the room is booked on its behalf (held as credit the next [reserve]s draw on, released by [close]
         * like any other booking), false when the time runs out or the queue is full ([MAX_READ_WAITERS] in all, [ReadWaitLane.maxWaiters]
         * per lane). Granted room is never lost: a grant that races the timeout or a cancellation is still applied to this reservation,
         * and [close] releases it. Nothing is held while waiting, and the caller holds no database connection.
         */
        suspend fun awaitRoom(bytes: Long, timeoutMillis: Long, lane: ReadWaitLane = ReadWaitLane.USER): Boolean {
            check(!closed) { "reservation already closed" }
            check(held == 0L) { "only an empty reservation waits for room" }
            require(bytes in 1..capacity) { "a waiter asks for 1..capacity bytes" }
            if (timeoutMillis <= 0) return false
            val waiter = Waiter(bytes, lane)
            val granted = synchronized(waitLock) {
                if (waiters.size >= MAX_READ_WAITERS || waiters.count { it.lane == lane } >= lane.maxWaiters) return false
                waiters.addLast(waiter)
                waiterCount.incrementAndGet()
                // Room freed before this waiter was queued would otherwise wake nobody: grant now if it already fits.
                grantLocked()
            }
            wake(granted)
            waitedCount.incrementAndGet()
            try {
                withTimeoutOrNull(timeoutMillis) { waiter.signal.await() }
            } finally {
                synchronized(waitLock) {
                    if (waiter.granted) {
                        held += bytes
                        credit += bytes
                    } else if (waiters.remove(waiter)) {
                        waiterCount.decrementAndGet()
                    }
                }
            }
            return waiter.granted
        }

        /**
         * Accounts [bytes] decoded by this read: drawn from the prepaid pool first (the shared
         * total does not move); only the excess is reserved on top, and can still be refused as
         * [reserve] would be. Overflow stays charged because a dense-JSON workspace is charged at
         * its estimated heap (`.claude/docs/security.md` "Entity read memory budget"); with the
         * calibrated admission ratios it is ~zero for sample-shaped data.
         */
        fun charge(bytes: Long) {
            check(!closed) { "reservation already closed" }
            if (bytes <= 0) return
            val drawn = minOf(prepaid, bytes)
            // Room granted by [awaitRoom] beyond what the reserves took (the overflow a refused attempt charged) is drawn next.
            val fromCredit = minOf(credit, bytes - drawn)
            val excess = bytes - drawn - fromCredit
            if (excess > 0) {
                add(excess, admission = false)
                overflowTotal += excess
            }
            prepaid -= drawn
            credit -= fromCredit
            chargedTotal += bytes
        }

        /**
         * Declares everything charged so far UNREACHABLE: the prepaid pool becomes all that is [held], so the charges that follow
         * (the response built from what remains) reuse that room before reserving anything on top. The caller's duty is the other
         * half — the decoded rows and sources must really be out of scope (a separate function returned) before it calls this; the
         * shared total does not move, so a sibling still sees the room as occupied until [close].
         */
        fun recycle() {
            check(!closed) { "reservation already closed" }
            prepaid = held
            // The prepaid pool now covers everything held, unused credit included: never count those bytes twice.
            credit = 0
        }

        /**
         * Turns this reservation into the ledger's ACTIVE [SharedHold] (2.49.0): what was CHARGED stays booked as the hold's bytes, the
         * prepaid estimate and credit it did not use are released (and handed to waiters, woken after the lock is left), and the
         * reservation ends closed holding nothing. The hold is returned with ONE lease already taken — the builder's — in the same
         * locked step, so no waiter can evict it before it is published. Refused (nothing changes) while another hold is ACTIVE.
         */
        fun settleShared(onEvicted: (SharedHold) -> Unit): SharedHold {
            var granted: List<Waiter> = emptyList()
            val hold = synchronized(waitLock) {
                check(!closed) { "reservation already closed" }
                check(activeShared == null) { "a second active shared hold" }
                val keep = held - prepaid - credit
                val release = held - keep
                val hold = SharedHold(keep, onEvicted)
                activeShared = hold
                sharedTotal.addAndGet(keep)
                inFlight.addAndGet(-release)
                held = 0
                prepaid = 0
                credit = 0
                closed = true
                if (release > 0) granted = grantLocked()
                hold
            }
            wake(granted)
            return hold
        }

        /** [SharedHold.adopt]'s half: gives up [bytes] this reservation was charged for. Caller holds [waitLock]. */
        internal fun yieldCharged(bytes: Long) {
            check(!closed) { "reservation already closed" }
            require(bytes in 0..(held - prepaid - credit)) { "a reservation yields only bytes it was charged for" }
            held -= bytes
        }

        /** Whether a booking that leaves this reservation holding [requested] bytes can never fit: alone, or beside the hold it reads. */
        private fun ownRequest(requested: Long): Boolean = (beside?.bytes ?: 0L) + requested > capacity

        /**
         * Books [bytes] on the shared total. [admission] false marks a decode overflow ([charge]) of a read already admitted: a background
         * reader yields to waiting readers only at admission, never in the middle of an evaluation it has started.
         */
        private fun add(bytes: Long, admission: Boolean = true) {
            if (background && admission && waiterCount.get() > 0) {
                // A queued user read is waiting for room: the background reader yields (contention, never counted).
                throw ReadBudgetExceeded(ownRequest = ownRequest(held + bytes), requested = held + bytes)
            }
            while (true) {
                val current = inFlight.get()
                val next = current + bytes
                if (next <= capacity) {
                    if (inFlight.compareAndSet(current, next)) {
                        held += bytes
                        recordPeak(next)
                        return
                    }
                    continue
                }
                // 2.49.0: an idle shared hold makes way when that admits this read; a background reader never evicts one. Evicted but
                // not booked (a lock-free reserve took the freed room first): the loop reads the total again, with no hold left.
                when (if (background) Eviction.NONE else admitByEviction(bytes)) {
                    Eviction.BOOKED -> {
                        held += bytes
                        return
                    }
                    Eviction.EVICTED -> continue
                    Eviction.NONE -> refuse(current, bytes)
                }
            }
        }

        /** Refuses a booking of [bytes] the ledger at [current] has no room for: counted (unless this reservation counts none), logged. */
        private fun refuse(current: Long, bytes: Long): Nothing {
            if (countRefusals) refusalCount.incrementAndGet()
            val requested = held + bytes
            val own = ownRequest(requested)
            log.info(
                "read budget refused: ownRequest={} requested={} inFlight={} capacity={}",
                own, requested, current, capacity,
            )
            throw ReadBudgetExceeded(ownRequest = own, requested = requested)
        }

        override fun close() {
            if (closed) return
            closed = true
            val freed = held
            inFlight.addAndGet(-freed)
            held = 0
            prepaid = 0
            credit = 0
            if (freed > 0) released()
        }
    }
}

/**
 * Published by `configureDatabase` where the one [ReadLedger] is built: the telemetry sampler reads [ReadLedger.snapshot] through
 * it (`telemetry/`, which nothing imports back).
 */
val ReadLedgerKey = AttributeKey<ReadLedger>("ReadLedger")

/** A [ReadLedger.SharedHold]'s life: ACTIVE (leasable), RETIRED (no new lease, freed by its last release), FREED. */
private enum class SharedState { ACTIVE, RETIRED, FREED }

/** The `Retry-After` of a read-contention `429` (2.48.0, D4): a second is the usual time a whole-workspace read holds its room. */
const val READ_RETRY_AFTER_SECONDS = 1

/**
 * `.claude/docs/security.md` "Entity read memory budget": the refusal mapping of a plain
 * (non-query) whole-workspace read — [ReadBudgetExceeded.ownRequest] means THIS call's own
 * [workspace] read is too large for the budget on its own (a plain `400`); otherwise other
 * in-flight reads hold the room (a `429` naming contention, not this caller's fault).
 */
fun throwReadBudgetHttp(cause: ReadBudgetExceeded, workspace: String): Nothing {
    if (cause.ownRequest) {
        throw BadRequestException("The $workspace workspace exceeds the server's read budget")
    }
    throw TooManyRequestsException("Too many workspace reads are in flight — retry shortly", retryAfterSeconds = READ_RETRY_AFTER_SECONDS)
}
