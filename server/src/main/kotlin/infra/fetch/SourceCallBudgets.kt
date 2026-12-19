package ch.nokillswit.infra.fetch

import ch.nokillswit.infra.concurrency.BoundedTtlStore
import ch.nokillswit.infra.concurrency.BoundedTtlStore.Admission
import ch.nokillswit.infra.concurrency.WhenFull

/**
 * What each user has spent of the provider allowance in the last hour (`.claude/docs/security.md` "Provider metadata calls" and
 * "Source host tokens"). The unauthenticated allowance is ONE pool for the whole instance, so a user's fetch-time lookups stop at
 * [UNAUTHENTICATED_CALLS_PER_USER] an hour; a source-host token has a far larger allowance of its own, so a user's token-bearing calls
 * (a fetch's lookups and downloads; the Source locations page's checks in an instance of their own) stop at [TOKEN_CALLS_PER_USER]
 * an hour, after which the fetch runs without the token. The window starts with a user's first call and is not extended by later ones.
 * A thin policy over [BoundedTtlStore]; instance-local like every such store.
 */
class SourceCallBudgets(private val clock: () -> Long) {
    private class Spent(val calls: Int, val until: Long)

    private val unauthenticated = BoundedTtlStore<Long, Spent>(CAPACITY, WhenFull.EVICT_OLDEST, clock) { it.until }
    private val token = BoundedTtlStore<Long, Spent>(CAPACITY, WhenFull.EVICT_OLDEST, clock) { it.until }

    private fun store(token: Boolean) = if (token) this.token else unauthenticated

    /** The calls [userId] has spent in the current window of the token or the unauthenticated pool. */
    fun spent(userId: Long, token: Boolean): Int =
        // update() hands over an expired entry too: a window that has ended is judged here.
        store(token).update(userId) { current -> current to (current?.takeIf { clock() < it.until }?.calls ?: 0) }

    fun spend(userId: Long, token: Boolean, calls: Int) {
        if (calls <= 0) return
        val first = Spent(calls, clock() + WINDOW_MILLIS)
        val target = store(token)
        if (target.admit(userId, first) == Admission.ADMITTED) return
        // A live entry blocked the insert; update() cannot insert, so an entry that vanished meanwhile simply stays gone (one call
        // uncounted at a window edge is not worth a retry loop).
        target.update(userId) { current ->
            val live = current?.takeIf { clock() < it.until }
            (if (live != null) Spent(live.calls + calls, live.until) else if (current != null) first else null) to Unit
        }
    }

    companion object {
        const val CAPACITY = 2_000
        const val UNAUTHENTICATED_CALLS_PER_USER = 30
        const val TOKEN_CALLS_PER_USER = 300
        const val WINDOW_MILLIS = 3_600_000L
    }
}
