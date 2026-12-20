package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintTiers
import ch.nokillswit.entities.ENTITY_FULL_ROW_RATIO
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.KeptProperties
import ch.nokillswit.entities.LoadedWorkspace
import ch.nokillswit.entities.RawEntityColumns
import ch.nokillswit.entities.RowLength
import ch.nokillswit.entities.SHARED_BUILD_MAX_WAITERS
import ch.nokillswit.entities.SHARED_GRAPH_EDGE_BYTES
import ch.nokillswit.entities.SHARED_GRAPH_ROW_BYTES
import ch.nokillswit.entities.SHARED_QUERY_ROW_BYTES
import ch.nokillswit.entities.SHARED_SCAN_ROW_BYTES
import ch.nokillswit.entities.SHARED_WORKSPACE_MAX_AGE_NANOS
import ch.nokillswit.entities.SharedGeneration
import ch.nokillswit.entities.SharedLease
import ch.nokillswit.entities.SharedRow
import ch.nokillswit.entities.SharedWorkspace
import ch.nokillswit.entities.sharedRowOf
import ch.nokillswit.entities.teamValues
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.withWaitingReservation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The 2.49.0 shared workspace (`entities/SharedWorkspace.kt`) over a FAKE loader, no database: single-flight builds, the acceptance
 * rule of `.claude/docs/persistence.md` "Ontology revision (V39)" (revision, ticket, age), retirement and eviction on the ledger, the
 * build-lock wait and its caps, cancellation, and the room figures. Every test runs on ONE `runBlocking` thread: a launched reader runs
 * up to its suspension when the test yields (the `ReadLedgerWaitTest` idiom); no sleeps.
 */
class SharedWorkspaceTest {

    private val long = 60_000L

    /** A loader whose revision, admission and charge the test sets; [gate] (when set) holds every load after it reserved. */
    private class FakeLoad(var revision: Long = 1, var reserve: Long = 100, var charge: Long = 100) {
        var rows: List<SharedRow> = emptyList()
        var gate: CompletableDeferred<Unit>? = null
        var started = 0

        suspend fun invoke(reservation: ReadLedger.Reservation, ticket: () -> Long): LoadedWorkspace {
            val taken = ticket()
            started++
            reservation.reserve(reserve)
            gate?.await()
            reservation.charge(charge)
            return LoadedWorkspace(revision, taken, rows, emptyList(), emptySet())
        }
    }

    private class Clock(var now: Long = 0)

    private fun workspace(ledger: ReadLedger, load: FakeLoad, clock: Clock = Clock()) =
        SharedWorkspace(ledger, { clock.now }, { reservation, ticket -> load.invoke(reservation, ticket) })

    private suspend fun SharedWorkspace.leaseAt(
        revision: Long,
        wait: ReadWait = ReadWait.NONE,
        background: Boolean = false,
    ): SharedLease? = lease(revision, ticket(), wait, background)

    private suspend fun until(condition: () -> Boolean) {
        withTimeout(5_000) { while (!condition()) yield() }
    }

    @Test
    fun `the first lease builds and later leases at the same revision share the generation`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val workspace = workspace(ledger, FakeLoad())
        val first = assertNotNull(workspace.leaseAt(1))
        val second = assertNotNull(workspace.leaseAt(1))
        assertSame(first.generation, second.generation)
        assertEquals(1L, workspace.builds.get())
        assertEquals(2, first.generation.hold.leaseCount)
        assertEquals(100L, ledger.sharedBytes)
        first.close()
        first.close() // a lease is released once
        second.close()
        assertEquals(0, first.generation.hold.leaseCount)
        assertEquals(100L, ledger.sharedBytes, "an idle generation stays booked until someone needs its room")
        assertEquals(100L, ledger.inFlightBytes)
    }

    @Test
    fun `readers arriving together build once`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad().apply { gate = CompletableDeferred() }
        val workspace = workspace(ledger, load)
        val readers = List(5) { async { workspace.leaseAt(1, ReadWait(long)) } }
        until { load.started == 1 && workspace.waitingForBuild == 4 }
        load.gate!!.complete(Unit)
        val leases = readers.awaitAll().map { assertNotNull(it) }
        assertEquals(1L, workspace.builds.get())
        assertEquals(1, leases.map { it.generation }.toSet().size)
        assertEquals(5, leases.first().generation.hold.leaseCount)
        leases.forEach { it.close() }
        assertEquals(0L, ledger.refusals)
    }

    @Test
    fun `a reader that saw a newer revision retires the generation and builds the next`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad()
        val workspace = workspace(ledger, load)
        val old = assertNotNull(workspace.leaseAt(1)).also { it.close() }.generation
        load.revision = 2
        val next = assertNotNull(workspace.leaseAt(2))
        assertEquals(2L, next.generation.revision)
        assertEquals(2L, workspace.builds.get())
        assertFalse(old.hold.isActive)
        assertEquals(100L, ledger.sharedBytes, "the idle old generation was freed when it was retired")
        next.close()
    }

    @Test
    fun `a retired generation stays booked until its last lease is released and takes no new lease`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad()
        val workspace = workspace(ledger, load)
        val reading = assertNotNull(workspace.leaseAt(1))
        load.revision = 2
        val next = assertNotNull(workspace.leaseAt(2))
        assertFalse(reading.generation.hold.isActive)
        assertFalse(reading.generation.hold.lease())
        assertEquals(200L, ledger.sharedBytes, "old and new are both alive: both booked")
        reading.close()
        assertEquals(100L, ledger.sharedBytes)
        assertEquals(100L, ledger.inFlightBytes)
        next.close()
    }

    @Test
    fun `a build that does not fit beside the retired but leased generation waits for its last lease`() = runBlocking<Unit> {
        // 100 held by the old generation + 200 the build admits > 250: the build queues for room until the old one is freed.
        val ledger = ReadLedger(capacity = 250)
        val load = FakeLoad(reserve = 200, charge = 100)
        val workspace = workspace(ledger, load)
        val reading = assertNotNull(workspace.leaseAt(1))
        load.revision = 2
        val next = async { workspace.leaseAt(2, ReadWait(long)) }
        until { ledger.hasWaiters }
        assertFalse(reading.generation.hold.isActive, "retired before the build")
        assertEquals(100L, ledger.sharedBytes, "retired but leased: still booked")
        reading.close()
        val lease = assertNotNull(next.await())
        assertEquals(2L, lease.generation.revision)
        assertEquals(100L, ledger.sharedBytes, "the new build's charge")
        assertEquals(ledger.sharedBytes, ledger.inFlightBytes)
        assertEquals(0L, ledger.refusals, "a build that waited and then succeeded is no refusal")
        lease.close()
    }

    @Test
    fun `a build that read an earlier revision than the reader's is published for that revision and answers null`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val workspace = workspace(ledger, FakeLoad(revision = 3))
        assertNull(workspace.leaseAt(5), "the counter went backwards (a restore): this reader reads unshared")
        assertEquals(100L, ledger.sharedBytes, "published all the same")
        val own = assertNotNull(workspace.leaseAt(3), "a reader of the restored revision shares it")
        assertEquals(1L, workspace.builds.get())
        assertEquals(1, own.generation.hold.leaseCount, "the builder's lease was released")
        own.close()
        assertEquals(0L, ledger.refusals)
    }

    @Test
    fun `a generation newer than the reader's revision is shared when it was read after the reader's check began`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad(revision = 5)
        val workspace = workspace(ledger, load)
        val readerTicket = workspace.ticket() // the reader takes its ticket, then reads revision 4
        val built = assertNotNull(workspace.leaseAt(5)) // a later loader read revision 5
        val shared = assertNotNull(workspace.lease(4, readerTicket, ReadWait.NONE))
        assertSame(built.generation, shared.generation)
        assertEquals(1L, workspace.builds.get())
        built.close()
        shared.close()
    }

    @Test
    fun `a generation newer than the reader's revision but read before the check began is rebuilt`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad(revision = 5)
        val workspace = workspace(ledger, load)
        val built = assertNotNull(workspace.leaseAt(5)).also { it.close() }
        // The reader's ticket comes AFTER the loader's: a revision 4 read then means the counter moved backwards (a restore).
        val rebuilt = assertNotNull(workspace.lease(4, workspace.ticket(), ReadWait.NONE))
        assertEquals(2L, workspace.builds.get())
        assertFalse(built.generation.hold.isActive)
        rebuilt.close()
    }

    @Test
    fun `a generation past its maximum age is rebuilt at the same revision`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val clock = Clock()
        val workspace = workspace(ledger, FakeLoad(), clock)
        val first = assertNotNull(workspace.leaseAt(1)).also { it.close() }
        clock.now += SHARED_WORKSPACE_MAX_AGE_NANOS - 1
        assertNotNull(workspace.leaseAt(1)).close()
        assertEquals(1L, workspace.builds.get())
        clock.now += 1
        val second = assertNotNull(workspace.leaseAt(1))
        assertEquals(2L, workspace.builds.get())
        assertFalse(first.generation.hold.isActive)
        second.close()
        assertEquals(100L, ledger.inFlightBytes)
    }

    @Test
    fun `a build refused for contention fails that reader only and the next reader builds`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 1_000)
        val workspace = workspace(ledger, FakeLoad())
        val sibling = ledger.open().also { it.reserve(950) }
        val error = assertFailsWith<ReadBudgetExceeded> { workspace.leaseAt(1) }
        assertFalse(error.ownRequest)
        assertEquals(1L, ledger.refusals, "the build's wait loop counted it once")
        assertEquals(950L, ledger.inFlightBytes, "the refused build booked nothing")
        sibling.close()
        val lease = assertNotNull(workspace.leaseAt(1))
        assertEquals(2L, workspace.builds.get())
        lease.close()
    }

    @Test
    fun `a workspace too large to build marks its revision unshareable until the revision moves and counts no refusal`() =
        runBlocking<Unit> {
            val ledger = ReadLedger(capacity = 1_000)
            val load = FakeLoad(reserve = 2_000)
            val workspace = workspace(ledger, load)
            assertNull(workspace.leaseAt(1))
            assertEquals(0L, ledger.refusals, "the unshared read that follows counts its own verdict")
            assertNull(workspace.leaseAt(1))
            assertEquals(1L, workspace.builds.get(), "an unshareable revision is not built again")
            assertEquals(1, load.started)

            load.revision = 2
            assertNull(workspace.leaseAt(2))
            assertEquals(2L, workspace.builds.get(), "a moved revision is tried again")

            load.revision = 3
            load.reserve = 100
            assertNotNull(workspace.leaseAt(3)).close()
            assertEquals(0L, ledger.refusals)
            assertEquals(100L, ledger.inFlightBytes)
        }

    @Test
    fun `a generation that leaves no room for a whole graph read is released and its revision marked unshareable`() =
        runBlocking<Unit> {
            val ledger = ReadLedger(capacity = 2_000)
            val load = FakeLoad(reserve = 1_900, charge = 1_900).apply { rows = listOf(row(1u, "a", "x", octets = 10)) }
            val workspace = workspace(ledger, load)
            assertNull(workspace.leaseAt(1), "1,900 held leaves less than one graph row of room")
            assertEquals(0L, ledger.sharedBytes)
            assertEquals(0L, ledger.inFlightBytes)
            assertEquals(0L, ledger.refusals)
            assertNull(workspace.leaseAt(1))
            assertEquals(1L, workspace.builds.get())
        }

    @Test
    fun `a generation that leaves room for a whole graph read but not for a scope read is not published`() = runBlocking<Unit> {
        // One plain row of 10 octets: a whole graph read needs 512 + 80 bytes beside it, a scope read 1,024 + 80.
        val ledger = ReadLedger(capacity = 2_000)
        val load = FakeLoad(reserve = 1_000, charge = 1_000).apply { rows = listOf(row(1u, "a", "x", octets = 10)) }
        val workspace = workspace(ledger, load)
        assertNull(workspace.leaseAt(1), "1,000 held leaves room for the graph read and not for the reconciler's scope read")
        assertEquals(0L, ledger.sharedBytes)
        assertEquals(0L, ledger.inFlightBytes)
        assertNull(workspace.leaseAt(1), "the revision is unshareable")
        assertEquals(1L, workspace.builds.get())

        load.revision = 2
        load.charge = 800
        val lease = assertNotNull(workspace.leaseAt(2), "800 held leaves room for both")
        assertTrue(ledger.fitsBeside(lease.generation.hold, lease.generation.widestRoom))
        lease.close()
    }

    @Test
    fun `giving a generation up retires it and marks its revision unshareable`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad()
        val workspace = workspace(ledger, load)
        val lease = assertNotNull(workspace.leaseAt(1))
        val generation = lease.generation
        lease.close()
        workspace.giveWay(generation)
        assertFalse(generation.hold.isActive)
        assertEquals(0L, ledger.inFlightBytes, "idle, it was freed at once")
        assertNull(workspace.leaseAt(1), "its revision reads unshared")
        assertEquals(1L, workspace.builds.get())
        workspace.giveWay(generation) // no longer the current one: nothing happens
        load.revision = 2
        assertNotNull(workspace.leaseAt(2)).close()
        assertEquals(2L, workspace.builds.get(), "a moved revision is built again")
    }

    @Test
    fun `a reader without a wait budget is refused at once while another reader builds`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad().apply { gate = CompletableDeferred() }
        val workspace = workspace(ledger, load)
        val builder = async { workspace.leaseAt(1, ReadWait(long)) }
        until { load.started == 1 }
        val error = assertFailsWith<ReadBudgetExceeded> { workspace.leaseAt(1) }
        assertFalse(error.ownRequest)
        assertEquals(1L, ledger.refusals)
        load.gate!!.complete(Unit)
        assertNotNull(builder.await()).close()
        assertEquals(1L, workspace.builds.get())
    }

    @Test
    fun `a reader that waits for the build in flight shares its generation`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad().apply { gate = CompletableDeferred() }
        val workspace = workspace(ledger, load)
        val builder = async { workspace.leaseAt(1, ReadWait(long)) }
        until { load.started == 1 }
        val waiter = async { workspace.leaseAt(1, ReadWait(long)) }
        until { workspace.waitingForBuild == 1 }
        load.gate!!.complete(Unit)
        val built = assertNotNull(builder.await())
        val shared = assertNotNull(waiter.await())
        assertSame(built.generation, shared.generation)
        assertEquals(1L, workspace.builds.get())
        assertEquals(0, workspace.waitingForBuild)
        built.close()
        shared.close()
    }

    @Test
    fun `a reader cancelled while it waits for the build lock leaves the queue and the lock to the next reader`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad().apply { gate = CompletableDeferred() }
        val workspace = workspace(ledger, load)
        val builder = async { workspace.leaseAt(1, ReadWait(long)) }
        until { load.started == 1 }
        val waiter = launch { workspace.leaseAt(1, ReadWait(long)) }
        until { workspace.waitingForBuild == 1 }
        waiter.cancel()
        waiter.join()
        assertEquals(0, workspace.waitingForBuild)
        load.gate!!.complete(Unit)
        assertNotNull(builder.await()).close()

        load.gate = null
        load.revision = 2
        val next = assertNotNull(workspace.leaseAt(2), "the lock is free: a reader without a wait budget builds at once")
        assertEquals(2L, workspace.builds.get())
        next.close()
        assertEquals(0L, ledger.refusals)
    }

    @Test
    fun `a build-lock refusal reaching a waiting reservation is rethrown at once and counted once`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad().apply { gate = CompletableDeferred() }
        val workspace = workspace(ledger, load)
        val builder = async { workspace.leaseAt(1, ReadWait(long)) }
        until { load.started == 1 }
        // Against the rule ("never inside a withWaitingReservation lambda") on purpose: the refusal names no bytes, so the wait loop
        // must neither wait for zero bytes nor retry it.
        var attempts = 0
        val refused = assertFailsWith<ReadBudgetExceeded> {
            ledger.withWaitingReservation(ReadWait(long)) {
                attempts++
                workspace.leaseAt(1)
            }
        }
        assertFalse(refused.ownRequest)
        assertEquals(0L, refused.requested)
        assertEquals(1, attempts, "one attempt, no zero-byte wait")
        assertEquals(1L, ledger.refusals, "counted where it was thrown, never again by the wait loop")
        load.gate!!.complete(Unit)
        assertNotNull(builder.await()).close()
        assertEquals(100L, ledger.inFlightBytes)
    }

    @Test
    fun `at most sixty-four readers wait for a build and the next one is refused at once`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad().apply { gate = CompletableDeferred() }
        val workspace = workspace(ledger, load)
        val builder = async { workspace.leaseAt(1, ReadWait(long)) }
        until { load.started == 1 }
        val waiters = List(SHARED_BUILD_MAX_WAITERS) { async { workspace.leaseAt(1, ReadWait(long)) } }
        until { workspace.waitingForBuild == SHARED_BUILD_MAX_WAITERS }
        assertFailsWith<ReadBudgetExceeded> { workspace.leaseAt(1, ReadWait(long)) }
        assertEquals(1L, ledger.refusals)
        assertEquals(SHARED_BUILD_MAX_WAITERS, workspace.waitingForBuild, "the refused reader never joined the queue")
        load.gate!!.complete(Unit)
        val leases = (listOf(builder) + waiters).awaitAll().map { assertNotNull(it) }
        assertEquals(1L, workspace.builds.get())
        assertEquals(1, leases.map { it.generation }.toSet().size)
        leases.forEach { it.close() }
    }

    @Test
    fun `an evicted generation is forgotten and the next lease rebuilds`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 1_000)
        val workspace = workspace(ledger, FakeLoad())
        val first = assertNotNull(workspace.leaseAt(1)).also { it.close() }
        ledger.open().use { it.reserve(950) } // the idle generation makes way
        assertFalse(first.generation.hold.isActive)
        assertEquals(0L, ledger.sharedBytes)
        val second = assertNotNull(workspace.leaseAt(1))
        assertEquals(2L, workspace.builds.get())
        second.close()
    }

    @Test
    fun `a cancelled builder leaves no generation, nothing booked and the build lock free`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad().apply { gate = CompletableDeferred() }
        val workspace = workspace(ledger, load)
        val builder = launch { workspace.leaseAt(1, ReadWait(long)) }
        until { load.started == 1 }
        assertEquals(100L, ledger.inFlightBytes, "the build reserved before it was held")
        builder.cancel()
        builder.join()
        assertEquals(0L, ledger.inFlightBytes)
        assertEquals(0L, ledger.sharedBytes)

        load.gate = null
        val lease = assertNotNull(workspace.leaseAt(1), "the lock is free: a reader without a wait budget builds at once")
        assertEquals(2L, workspace.builds.get())
        lease.close()
        assertEquals(0L, ledger.refusals)
    }

    @Test
    fun `a cancelled reader releases its lease`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 1_000)
        val workspace = workspace(ledger, FakeLoad())
        val leased = CompletableDeferred<SharedLease>()
        val reader = launch {
            assertNotNull(workspace.leaseAt(1)).use { lease ->
                leased.complete(lease)
                awaitCancellation()
            }
        }
        val hold = leased.await().generation.hold
        assertEquals(1, hold.leaseCount)
        reader.cancel()
        reader.join()
        assertEquals(0, hold.leaseCount)
        ledger.open().use { it.reserve(950) } // idle now, so it makes way
        assertFalse(hold.isActive)
        assertEquals(0L, ledger.inFlightBytes)
    }

    @Test
    fun `a background lease never waits for a build and builds as a background reservation`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 1_000)
        val load = FakeLoad().apply { gate = CompletableDeferred() }
        val workspace = workspace(ledger, load)
        val builder = async { workspace.leaseAt(1, ReadWait(long)) }
        until { load.started == 1 }
        val busy = assertFailsWith<ReadBudgetExceeded> { workspace.leaseAt(1, ReadWait(long), background = true) }
        assertFalse(busy.ownRequest)
        assertEquals(0, workspace.waitingForBuild)
        assertEquals(0L, ledger.refusals, "a background reader's refusal is never counted")
        load.gate!!.complete(Unit)
        val built = assertNotNull(builder.await())
        built.close()

        // A user read queued for room: the background build's reservation yields at admission (and evicts nothing).
        load.gate = null
        load.revision = 2
        val sibling = ledger.open().also { it.reserve(850) }
        val queued = launch { ledger.open().use { if (it.awaitRoom(200, long)) it.reserve(200) } }
        until { ledger.hasWaiters }
        assertFailsWith<ReadBudgetExceeded> { workspace.leaseAt(2, background = true) }
        assertEquals(0L, ledger.refusals)
        assertEquals(850L, ledger.inFlightBytes, "the sibling and nothing else: the old generation was retired before the build")
        queued.cancel()
        queued.join()
        sibling.close()
        assertEquals(0L, ledger.inFlightBytes)
    }

    /** A refresher that answers [revision] after booking like [FakeLoad], or null while [usable] is false. */
    private class FakeRefresh(var revision: Long = 2, var reserve: Long = 100, var takenOver: Long = 0) {
        var usable = true
        var gate: CompletableDeferred<Unit>? = null
        val bases = mutableListOf<SharedGeneration>()

        suspend fun invoke(reservation: ReadLedger.Reservation, ticket: () -> Long, base: SharedGeneration): LoadedWorkspace? {
            val taken = ticket()
            bases += base
            if (!usable) return null
            reservation.reserve(reserve)
            gate?.await()
            reservation.charge(reserve)
            return LoadedWorkspace(revision, taken, base.rows, emptyList(), emptySet(), takenOver = takenOver)
        }
    }

    private fun refreshing(ledger: ReadLedger, load: FakeLoad, refresh: FakeRefresh, clock: Clock = Clock()) = SharedWorkspace(
        ledger, { clock.now }, { reservation, ticket -> load.invoke(reservation, ticket) },
        refresh = { reservation, ticket, base -> refresh.invoke(reservation, ticket, base) },
    )

    @Test
    fun `an outdated or aged generation is refreshed from itself, staying leasable until the next one is ready`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad()
        val refresh = FakeRefresh().apply { gate = CompletableDeferred() }
        val clock = Clock()
        val workspace = refreshing(ledger, load, refresh, clock)
        val first = assertNotNull(workspace.leaseAt(1)).also { it.close() }.generation
        assertTrue(refresh.bases.isEmpty(), "the first generation has nothing to be refreshed from")

        val next = async { workspace.leaseAt(2, ReadWait(long)) }
        until { refresh.bases.size == 1 }
        assertSame(first, refresh.bases.single())
        assertEquals(1, first.hold.leaseCount, "leased while it is read, so nothing evicts it")
        assertNotNull(workspace.leaseAt(1), "a reader of its own revision is still served").close()
        refresh.gate!!.complete(Unit)
        val second = assertNotNull(next.await())
        assertEquals(2L, second.generation.revision)
        assertEquals(100L, ledger.inFlightBytes, "the old one was given up for it")
        assertFalse(first.hold.isActive)
        second.close()

        clock.now += SHARED_WORKSPACE_MAX_AGE_NANOS
        assertNotNull(workspace.leaseAt(2)).close()
        assertSame(second.generation, refresh.bases.last())
        assertEquals(1, load.started, "nothing was loaded whole again")
        assertEquals(3L, workspace.builds.get())
        assertEquals(2L, workspace.refreshes.get())
        assertEquals(100L, ledger.inFlightBytes)
    }

    @Test
    fun `a refresh that cannot use the old generation or does not fit beside it gives way to a whole load, never to a refusal`() =
        runBlocking<Unit> {
            val ledger = ReadLedger(capacity = 250)
            val load = FakeLoad()
            val refresh = FakeRefresh().apply { usable = false }
            val workspace = refreshing(ledger, load, refresh)
            val first = assertNotNull(workspace.leaseAt(1)).also { it.close() }.generation
            load.revision = 2
            assertNotNull(workspace.leaseAt(2)).close()
            assertFalse(first.hold.isActive)
            assertEquals(2, load.started)

            refresh.usable = true
            refresh.reserve = 151 // fetched beside the 100 of the old generation: over the 250 there are
            load.revision = 3
            assertEquals(3L, assertNotNull(workspace.leaseAt(3)).also { it.close() }.generation.revision)
            assertEquals(2, refresh.bases.size)
            assertEquals(3, load.started)
            assertEquals(3L, workspace.builds.get(), "a build that fell back is one build")
            assertEquals(0L, workspace.refreshes.get())
            assertEquals(0L, ledger.refusals)
            assertEquals(100L, ledger.inFlightBytes)
        }

    @Test
    fun `a reader of the old generation keeps it while the next is refreshed from it`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val workspace = refreshing(ledger, FakeLoad(), FakeRefresh())
        val reading = assertNotNull(workspace.leaseAt(1))
        val next = assertNotNull(workspace.leaseAt(2))
        assertEquals(200L, ledger.sharedBytes, "both are alive: both booked")
        assertEquals(1, reading.generation.hold.leaseCount, "the refresh gave its own lease back")
        reading.close()
        next.close()
        assertEquals(100L, ledger.inFlightBytes)
    }

    @Test
    fun `rows taken over are booked once, after the old generation is given up, and need no room for two`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 150)
        val load = FakeLoad()
        val refresh = FakeRefresh(reserve = 10, takenOver = 90).apply { gate = CompletableDeferred() }
        val workspace = refreshing(ledger, load, refresh)
        assertNotNull(workspace.leaseAt(1)).close()
        val next = async { workspace.leaseAt(2, ReadWait(long)) }
        until { refresh.bases.size == 1 }
        assertEquals(110L, ledger.inFlightBytes, "the old generation and what is fetched, nothing twice")
        refresh.gate!!.complete(Unit)
        assertNotNull(next.await()).close()
        assertEquals(100L, ledger.inFlightBytes)
        assertEquals(1L, workspace.refreshes.get())

        // A reader that still holds the old generation keeps its bytes: both do not fit, so the next is built whole once it is done.
        val reading = assertNotNull(workspace.leaseAt(2))
        refresh.revision = 3
        load.revision = 3
        val third = async { workspace.leaseAt(3, ReadWait(long)) }
        until { ledger.hasWaiters }
        reading.close()
        assertEquals(3L, assertNotNull(third.await()).also { it.close() }.generation.revision)
        assertEquals(1L, workspace.refreshes.get())
        assertEquals(3, load.started, "the first load, one that found no room, and the one that waited for it")
        assertEquals(3L, workspace.builds.get())
        assertEquals(0L, ledger.refusals)
        assertEquals(100L, ledger.inFlightBytes)
    }

    @Test
    fun `a cancelled refresh leaves nothing booked and the old generation to the next one`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad()
        val refresh = FakeRefresh().apply { gate = CompletableDeferred() }
        val workspace = refreshing(ledger, load, refresh)
        val first = assertNotNull(workspace.leaseAt(1)).also { it.close() }.generation
        val builder = launch { workspace.leaseAt(2, ReadWait(long)) }
        until { refresh.bases.size == 1 }
        builder.cancelAndJoin()
        assertEquals(0, first.hold.leaseCount)
        assertEquals(100L, ledger.inFlightBytes)
        assertEquals(1, load.started, "a cancelled reader loads nothing whole either")

        refresh.gate = null
        assertNotNull(workspace.leaseAt(2)).close()
        assertSame(first, refresh.bases.last())
        assertEquals(100L, ledger.inFlightBytes)
    }

    @Test
    fun `a refresh that breaks is answered by a whole load`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val load = FakeLoad()
        val broken = CompletableDeferred<Unit>().apply { completeExceptionally(IllegalStateException("broken")) }
        val workspace = refreshing(ledger, load, FakeRefresh().apply { gate = broken })
        val first = assertNotNull(workspace.leaseAt(1)).also { it.close() }.generation
        load.revision = 2
        assertEquals(2L, assertNotNull(workspace.leaseAt(2)).also { it.close() }.generation.revision)
        assertEquals(2, load.started)
        assertFalse(first.hold.isActive)
        assertEquals(0L, workspace.refreshes.get())
        assertEquals(100L, ledger.inFlightBytes)
    }

    @Test
    fun `a generation given up while the next is refreshed from it stays given up`() = runBlocking<Unit> {
        val ledger = ReadLedger(capacity = 10_000)
        val refresh = FakeRefresh().apply { gate = CompletableDeferred() }
        val workspace = refreshing(ledger, FakeLoad(), refresh)
        val first = assertNotNull(workspace.leaseAt(1)).also { it.close() }.generation
        val next = async { workspace.leaseAt(2, ReadWait(long)) }
        until { refresh.bases.size == 1 }
        workspace.giveWay(first)
        assertFalse(first.hold.isActive)
        refresh.gate!!.complete(Unit)
        assertEquals(2L, assertNotNull(next.await()).also { it.close() }.generation.revision)
        assertEquals(100L, ledger.inFlightBytes)
    }

    @Test
    fun `the room figures follow the row, edge and team counts`() {
        val ledger = ReadLedger(capacity = 10_000)
        val a = row(1u, "alpha", "a1", octets = 100, relations = 3, team = listOf("t1", "t2"))
        val b = row(2u, "beta", "b1", octets = 50, team = listOf("t3"))
        val hold = ledger.open().also { it.reserve(10) }.also { it.charge(10) }.settleShared {}
        val blueprints = listOf(blueprint(1u, "alpha"), blueprint(2u, "beta"))
        val generation = SharedGeneration(LoadedWorkspace(7, 1, listOf(a, b), blueprints, setOf("h")), hold, 0)

        assertEquals(3, a.relationValues)
        assertEquals(2, generation.teamWidth)
        val largest = ENTITY_FULL_ROW_RATIO * 100
        assertEquals(2 * SHARED_SCAN_ROW_BYTES + largest, generation.scanRoom(listOf(a, b)))
        assertEquals(
            2 * SHARED_GRAPH_ROW_BYTES + (3 + 2 * 2) * SHARED_GRAPH_EDGE_BYTES + largest,
            generation.graphRoom(listOf(a, b)),
        )
        assertEquals(
            SHARED_GRAPH_ROW_BYTES + 2 * SHARED_GRAPH_EDGE_BYTES + ENTITY_FULL_ROW_RATIO * 50,
            generation.graphRoom(listOf(b)),
        )
        assertEquals(2 * SHARED_QUERY_ROW_BYTES, generation.queryRoom(KeptProperties.NONE).total)
        val reading = generation.queryRoom(KeptProperties(setOf("alpha"), 1))
        assertEquals(2 * SHARED_QUERY_ROW_BYTES + 5 * 100, reading.total, "one small row: never more than keeping every property")
        assertEquals(2 * SHARED_QUERY_ROW_BYTES, reading.transient)
        assertEquals(2 * SHARED_QUERY_ROW_BYTES + largest, generation.scopeRoom)
        assertEquals(maxOf(generation.graphRoom(listOf(a, b)), generation.scopeRoom), generation.widestRoom)
        assertEquals(0L, generation.scanRoom(emptyList()))

        assertTrue(generation.targetExists("alpha", "a1"))
        assertFalse(generation.targetExists("alpha", "b1"))
        assertFalse(generation.targetExists("ALPHA", "a1"), "blueprint identifiers are exact here, as in the snapshot")
        assertEquals(listOf("t3"), generation.rowLookup("beta", "b1")?.team?.let { teamValues(it) })
        assertSame(generation.blueprintsByIdentifier["alpha"], generation.blueprintsByIdentifierFolded["alpha"])
        assertEquals(setOf("alpha", "beta"), generation.schema.blueprints.keys)
        assertEquals(setOf("h"), generation.schema.hierarchies)
        hold.retire()
        hold.release()
    }

    private fun blueprint(id: UInt, identifier: String) =
        EntityService.ActiveBlueprint(id, identifier, identifier, BlueprintDefinition(), emptyMap(), BlueprintTiers(), null)

    /** A shared row whose relations hold [relations] string values (one plain, the rest in an array, plus one non-string). */
    private fun row(
        id: UInt,
        blueprint: String,
        identifier: String,
        octets: Long,
        relations: Int = 0,
        team: List<String>? = null,
    ): SharedRow {
        val relationsJson = buildJsonObject {
            if (relations > 0) put("one", "target-0")
            if (relations > 1) {
                put(
                    "many",
                    buildJsonArray {
                        (1 until relations).forEach { add(JsonPrimitive("target-$it")) }
                        add(JsonPrimitive(3))
                    },
                )
            }
        }
        val document = buildJsonObject {
            put("properties", JsonObject(emptyMap()))
            put("relations", relationsJson)
        }.toString()
        val teamRaw = team?.let { values -> buildJsonArray { values.forEach { add(JsonPrimitive(it)) } }.toString() }
        val columns = RawEntityColumns(id, id, blueprint, identifier, identifier, null, teamRaw, document, 0, 0, null)
        return sharedRowOf(columns, RowLength(id, id, octets, octets))
    }
}
