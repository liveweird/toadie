package ch.nokillswit.infra.concurrency

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * The upper bound of `entityRead.waitMillis` (`ENTITY_READ_WAIT_MILLIS`, 2.48.0) and of `catalogRead.waitMillis`
 * (`CATALOG_READ_WAIT_MILLIS`, 2.59.0): a user's read waits at most ten seconds.
 */
const val MAX_ENTITY_READ_WAIT_MILLIS = 10_000L

/** The upper bound of `entityRead.integrationWaitMillis` (`INTEGRATION_READ_WAIT_MILLIS`): `CONTRACT.md` T-CR-12's two seconds. */
const val MAX_INTEGRATION_READ_WAIT_MILLIS = 2_000L

/**
 * The configured waits (2.48.0): `entityRead.waitMillis` for a user's `/api/v1` read and `entityRead.integrationWaitMillis` for a machine
 * read, both validated at boot ([MAX_ENTITY_READ_WAIT_MILLIS], [MAX_INTEGRATION_READ_WAIT_MILLIS]). The defaults (0) refuse at once — the
 * test seam; production reads `application.yaml`.
 */
class ReadWaitSettings(val userMillis: Long = 0, val integrationMillis: Long = 0) {
    init {
        require(userMillis in 0..MAX_ENTITY_READ_WAIT_MILLIS) { "entityRead.waitMillis must be between 0 and $MAX_ENTITY_READ_WAIT_MILLIS" }
        require(integrationMillis in 0..MAX_INTEGRATION_READ_WAIT_MILLIS) {
            "entityRead.integrationWaitMillis must be between 0 and $MAX_INTEGRATION_READ_WAIT_MILLIS"
        }
    }
}

/**
 * One request's wait budget (2.48.0, `.claude/docs/security.md` "Heavy reads wait briefly before a 429"): ONE deadline shared by
 * every wait the request makes — a query permit first, then room in the [ReadLedger] — so a request never waits longer than
 * [waitMillis] in all. [NONE] (0 ms) is the pre-2.48.0 answer: refused at once.
 */
class ReadWait(waitMillis: Long, val lane: ReadWaitLane = ReadWaitLane.USER) {
    private val deadlineNanos = System.nanoTime() + waitMillis.coerceAtLeast(0) * NANOS_PER_MILLI

    /** What is left of the budget, in whole milliseconds; 0 once the deadline has passed. */
    val remainingMillis: Long get() = ((deadlineNanos - System.nanoTime()) / NANOS_PER_MILLI).coerceAtLeast(0)

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L

        /** No wait: a contention refusal answers at once. */
        val NONE: ReadWait get() = ReadWait(0)
    }
}

/**
 * Takes one permit at once, or waits for one within what is left of [wait] — at most [MAX_READ_WAITERS] requests wait at once, counted
 * in [waiters]; the next is refused at once. False when none came: the caller answers its `429`. True means the caller holds the
 * permit and releases it. Shared by the entity query places and the field-history places (2.71.0).
 */
internal suspend fun Semaphore.acquireWithin(wait: ReadWait, waiters: AtomicInteger): Boolean {
    if (tryAcquire()) return true
    val remaining = wait.remainingMillis
    if (remaining <= 0) return false
    if (waiters.incrementAndGet() > MAX_READ_WAITERS) {
        waiters.decrementAndGet()
        return false
    }
    // The flag, not withTimeoutOrNull's result: the timeout can fire after acquire() returned, and the permit must still count.
    var acquired = false
    try {
        withTimeoutOrNull(remaining) {
            acquire()
            acquired = true
        }
        return acquired
    } catch (cause: CancellationException) {
        // The request went away between getting the permit and returning: nobody else would give it back.
        if (acquired) release()
        throw cause
    } finally {
        waiters.decrementAndGet()
    }
}

/**
 * Runs [read] inside a reservation that may WAIT for room (2.48.0). The first attempt runs at once; when it is refused for contention
 * (other reads hold the room — never when the caller's own read is too large), its reservation is closed, a fresh one queues for the
 * total the refused attempt asked for ([ReadLedger.Reservation.awaitRoom]) within what is left of [wait], and [read] runs again on the
 * granted room. A read that grew while it waited may be refused and queue again, still within the one deadline. The final refusal
 * — too large, the time spent, or the queue full — is rethrown as the [ReadBudgetExceeded] the caller already maps, and counted
 * once ([ReadLedger.countRefusal]); a read that waited and then succeeded is not a refusal.
 *
 * [read] must be safe to run more than once (a read: it opens its own transaction each time), and must hold no database connection
 * when it throws — the wait happens between attempts, outside any transaction.
 *
 * Since 2.49.0 each attempt's reservation is opened [beside] the [ReadLedger.SharedHold] the read leases (a read too large to ever
 * fit beside it is its own request, never a wait), and [countOwnRequest] false rethrows an own-request refusal UNCOUNTED: the caller
 * falls back to a read whose own verdict is the one counted.
 */
suspend fun <T> ReadLedger.withWaitingReservation(
    wait: ReadWait,
    beside: ReadLedger.SharedHold? = null,
    countOwnRequest: Boolean = true,
    read: suspend (ReadLedger.Reservation) -> T,
): T {
    var room = 0L
    while (true) {
        when (val outcome = open(countRefusals = false, beside = beside).use { attempt(it, room, wait, countOwnRequest, read) }) {
            is Attempt.Done -> return outcome.value
            is Attempt.Retry -> room = outcome.room
        }
    }
}

private sealed interface Attempt<out T> {
    class Done<T>(val value: T) : Attempt<T>

    /** Refused for contention with time left: wait for [room] bytes, then run again. */
    class Retry(val room: Long) : Attempt<Nothing>
}

/** One attempt of [withWaitingReservation] on a fresh [reservation]: first waits for [room] (when a previous attempt was refused). */
private suspend fun <T> ReadLedger.attempt(
    reservation: ReadLedger.Reservation,
    room: Long,
    wait: ReadWait,
    countOwnRequest: Boolean,
    read: suspend (ReadLedger.Reservation) -> T,
): Attempt<T> {
    if (room > 0 && !reservation.awaitRoom(room, wait.remainingMillis, wait.lane)) {
        countRefusal()
        throw ReadBudgetExceeded(ownRequest = false, requested = room)
    }
    return try {
        Attempt.Done(read(reservation))
    } catch (cause: ReadBudgetExceeded) {
        if (cause.ownRequest) {
            if (countOwnRequest) countRefusal()
            throw cause
        }
        // A contention refusal that names no bytes is not a ledger booking (2.49.0: the shared workspace's build lock did not come in
        // time, counted where it was thrown): there is no room to wait for, so it is never a zero-byte wait and never counted again.
        if (cause.requested <= 0) throw cause
        if (wait.remainingMillis <= 0) {
            countRefusal()
            throw cause
        }
        Attempt.Retry(cause.requested)
    }
}
