package ch.nokillswit.infra.concurrency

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
 * Runs [read] inside a reservation that may WAIT for room (2.48.0). The first attempt runs at once; when it is refused for contention
 * (other reads hold the room — never when the caller's own read is too large), its reservation is closed, a fresh one queues for the
 * total the refused attempt asked for ([ReadLedger.Reservation.awaitRoom]) within what is left of [wait], and [read] runs again on the
 * granted room. A read that grew while it waited may be refused and queue again, still within the one deadline. The final refusal
 * — too large, the time spent, or the queue full — is rethrown as the [ReadBudgetExceeded] the caller already maps, and counted
 * once ([ReadLedger.countRefusal]); a read that waited and then succeeded is not a refusal.
 *
 * [read] must be safe to run more than once (a read: it opens its own transaction each time), and must hold no database connection
 * when it throws — the wait happens between attempts, outside any transaction.
 */
suspend fun <T> ReadLedger.withWaitingReservation(wait: ReadWait, read: suspend (ReadLedger.Reservation) -> T): T {
    var room = 0L
    while (true) {
        when (val outcome = open(countRefusals = false).use { attempt(it, room, wait, read) }) {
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
    read: suspend (ReadLedger.Reservation) -> T,
): Attempt<T> {
    if (room > 0 && !reservation.awaitRoom(room, wait.remainingMillis, wait.lane)) {
        countRefusal()
        throw ReadBudgetExceeded(ownRequest = false, requested = room)
    }
    return try {
        Attempt.Done(read(reservation))
    } catch (cause: ReadBudgetExceeded) {
        if (cause.ownRequest || wait.remainingMillis <= 0) {
            countRefusal()
            throw cause
        }
        Attempt.Retry(cause.requested)
    }
}
