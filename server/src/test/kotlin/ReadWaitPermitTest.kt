package ch.nokillswit

import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.acquireWithin
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.yield

/** [acquireWithin]: the places entity queries and field histories run in. A lost place would answer `429` until a restart. */
class ReadWaitPermitTest {

    @Test
    fun `requests cancelled while they get their place never keep it`() = runBlocking(Dispatchers.Default) {
        val places = Semaphore(1)
        val waiters = AtomicInteger(0)
        // The release and the cancellation race on two threads: a request can be cancelled after it got the place and before its wait
        // returned. Each round must end with the one place free, whoever won.
        repeat(ROUNDS) { round ->
            assertTrue(places.acquireWithin(ReadWait.NONE, waiters), "round $round: a place was lost")
            val waiter = launch { if (places.acquireWithin(ReadWait(60_000), waiters)) places.release() }
            while (waiters.get() == 0) yield()
            val cancelling = launch { waiter.cancel() }
            places.release()
            joinAll(waiter, cancelling)
        }
        assertEquals(0, waiters.get())
        assertEquals(1, places.availablePermits)
    }

    private companion object {
        const val ROUNDS = 50_000
    }
}
