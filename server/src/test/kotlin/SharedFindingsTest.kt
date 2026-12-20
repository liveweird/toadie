package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.BlueprintTiers
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.LoadedWorkspace
import ch.nokillswit.entities.RawEntityColumns
import ch.nokillswit.entities.RowLength
import ch.nokillswit.entities.SharedGeneration
import ch.nokillswit.entities.SharedRow
import ch.nokillswit.entities.entityFindings
import ch.nokillswit.entities.estimatedFindingsBytes
import ch.nokillswit.entities.sharedRowOf
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * The findings a shared generation keeps (2.77.0, `entities/SharedFindings.kt`): judged once per row however many readers ask, filled by
 * the rows a read shows, booked on the hold beside the widest read, and absent — the reader judges its own — whenever they do not fit.
 * One generation over a hand-made hold, no database; that the answers equal the unshared reads' is `SharedWorkspaceReadTest`'s.
 */
class SharedFindingsTest {

    private val definition = BlueprintDefinition(
        schema = BlueprintSchema(properties = mapOf("note" to PropertyDefinition(type = "string")), required = listOf("note")),
    )

    private val blueprint = EntityService.ActiveBlueprint(
        id = 1u, identifier = "bp", title = "Bp", definition = definition, hierarchyRelations = emptyMap(),
        tiers = BlueprintTiers(), sourceUrl = null,
    )

    /** A row with a note (clean), or without its required one (exactly one finding). */
    private fun row(id: UInt, clean: Boolean, identifier: String = "e$id"): SharedRow {
        val document = if (clean) """{"properties":{"note":"n"},"relations":{}}""" else """{"properties":{},"relations":{}}"""
        val octets = document.length.toLong()
        return sharedRowOf(
            RawEntityColumns(id, 1u, "bp", identifier, "E$id", null, null, document, 0, 0, null), RowLength(id, 1u, octets, octets),
        )
    }

    private val rows = listOf(row(1u, clean = true), row(2u, clean = false), row(3u, clean = false))

    private fun generation(ledger: ReadLedger, rows: List<SharedRow> = this.rows): SharedGeneration {
        val hold = ledger.open().also { it.reserve(HOLD) }.also { it.charge(HOLD) }.settleShared {}
        return SharedGeneration(LoadedWorkspace(1, 1, rows, listOf(blueprint), emptySet()), hold, 0)
    }

    private fun SharedGeneration.expected(row: SharedRow) =
        entityFindings(row.skeleton.document.copy(properties = row.decodeProperties()), definition, targetExists, row.skeleton.team)

    @Test
    fun `findings are judged once per row, as reads ask for them, and their bytes ride the hold`() = runBlocking<Unit> {
        val ledger = ReadLedger()
        val generation = generation(ledger)
        val size = estimatedFindingsBytes(generation.expected(rows[1]))

        val narrow = assertNotNull(generation.findings.of(listOf(rows[2]), ledger, ReadWait.NONE))
        assertEquals(listOf(generation.expected(rows[2])), narrow)
        assertEquals(1, generation.findings.judged.get(), "a narrow read pays for what it shows")
        assertEquals(HOLD + size, generation.hold.bytes)

        val all = assertNotNull(generation.findings.of(rows, ledger, ReadWait.NONE))
        assertEquals(rows.map { generation.expected(it) }, all)
        assertEquals(listOf(0, 1, 1), all.map { it.size })
        assertSame(narrow.single(), all[2])
        assertEquals(3, generation.findings.judged.get(), "the row judged before is not judged again")
        assertEquals(HOLD + 2 * size, generation.hold.bytes, "a clean row keeps no bytes")

        val reversed = assertNotNull(generation.findings.of(rows.reversed(), ledger, ReadWait.NONE))
        assertEquals(all.reversed(), reversed, "in the order the caller shows them")
        assertEquals(3, generation.findings.judged.get())
        assertEquals(generation.hold.bytes, ledger.inFlightBytes, "nothing else stays booked")
        generation.hold.retire()
        generation.hold.release()
        assertEquals(0, ledger.inFlightBytes, "they leave with the generation")
    }

    @Test
    fun `readers arriving together judge the rows once`() = runBlocking<Unit> {
        val ledger = ReadLedger()
        val generation = generation(ledger)
        val answers = List(16) {
            async(Dispatchers.Default) { generation.findings.of(rows, ledger, ReadWait(WAIT_MILLIS)) }
        }.awaitAll()
        assertEquals(1, answers.distinct().size)
        assertNotNull(answers.first())
        assertEquals(3, generation.findings.judged.get())
    }

    @Test
    fun `findings that would not leave the widest read its room are not kept and not tried again`() = runBlocking<Unit> {
        val size = 2 * estimatedFindingsBytes(generation(ReadLedger()).expected(rows[1]))
        val room = HOLD + generation(ReadLedger()).widestRoom + 3 * size
        // The report's two copies are owed for what earlier reads kept too, whatever is kept next.
        val steps = ReadLedger(room - 1)
        val stepwise = generation(steps)
        assertNotNull(stepwise.findings.of(rows.take(2), steps, ReadWait.NONE))
        assertNull(stepwise.findings.of(rows, steps, ReadWait.NONE), "row by row it is refused where the whole set is")
        assertEquals(HOLD + size / 2, stepwise.hold.bytes)
        assertNotNull(stepwise.findings.of(rows.take(2), steps, ReadWait.NONE), "what is kept stays")
        assertTrue(stepwise.leavesRoom(steps, size / 2) && !stepwise.leavesRoom(steps, 2 * size), "a body leaves that room free too")

        val tight = ReadLedger(room - 1)
        val generation = generation(tight)
        repeat(2) { assertNull(generation.findings.of(rows, tight, ReadWait.NONE)) }
        assertEquals(3, generation.findings.judged.get(), "declined once, then left to the readers")
        assertEquals(HOLD, generation.hold.bytes)
        assertEquals(HOLD, tight.inFlightBytes)
        assertEquals(0, tight.snapshot().refusals)

        val enough = ReadLedger(room)
        assertNotNull(generation(enough).findings.of(rows, enough, ReadWait.NONE))
    }

    @Test
    fun `room taken by other reads keeps nothing now and lets a later read keep them`() = runBlocking<Unit> {
        val ledger = ReadLedger(HOLD + BUSY)
        val generation = generation(ledger)
        ledger.open().use { other ->
            other.reserve(BUSY)
            assertNull(generation.findings.of(rows, ledger, ReadWait.NONE))
            assertEquals(0, ledger.snapshot().refusals, "the reader's own read decides, so nothing is counted")
        }
        assertNotNull(generation.findings.of(rows, ledger, ReadWait.NONE))
        assertTrue(generation.hold.bytes > HOLD)
    }

    @Test
    fun `a generation retired while it is read keeps nothing more`() = runBlocking<Unit> {
        val ledger = ReadLedger()
        val generation = generation(ledger)
        generation.hold.retire()
        assertNull(generation.findings.of(rows, ledger, ReadWait.NONE))
        assertEquals(HOLD, ledger.inFlightBytes)
        assertEquals(0, generation.findings.judged.get(), "nothing is judged for nobody")
    }

    @Test
    fun `a reader that does not get the lock in time judges its own rows, and a cancelled one leaves the lock free`() = runBlocking<Unit> {
        val ledger = ReadLedger()
        val generation = generation(ledger)
        generation.findings.lock.lock()
        assertNull(generation.findings.of(rows, ledger, ReadWait.NONE))
        assertNull(generation.findings.of(rows, ledger, ReadWait(1)))
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { generation.findings.of(rows, ledger, ReadWait(WAIT_MILLIS)) }
        assertTrue(waiting.isActive)
        waiting.cancelAndJoin()
        generation.findings.lock.unlock()
        assertEquals(0, generation.findings.judged.get())
        assertNotNull(generation.findings.of(rows, ledger, ReadWait.NONE))
    }

    /** [generation], read whole, then retired with its lease released: what the next generation is refreshed from. */
    private suspend fun judgedAndGone(ledger: ReadLedger): SharedGeneration = generation(ledger).also {
        assertNotNull(it.findings.of(rows, ledger, ReadWait.NONE))
        it.hold.retire()
        it.hold.release()
    }

    @Test
    fun `a refreshed generation takes the findings of its unchanged rows over and judges only the others`() = runBlocking<Unit> {
        val ledger = ReadLedger()
        val earlier = judgedAndGone(ledger)
        val edited = listOf(rows[0], row(2u, clean = true), rows[2])
        val next = generation(ledger, edited)
        next.findings.carryFrom(earlier, ledger)
        val size = estimatedFindingsBytes(next.expected(rows[2]))
        assertEquals(HOLD + size, next.hold.bytes, "what is taken over rides the new hold")
        assertEquals(next.hold.bytes, ledger.inFlightBytes)

        val all = assertNotNull(next.findings.of(edited, ledger, ReadWait.NONE))
        assertEquals(edited.map { next.expected(it) }, all)
        assertEquals(1, next.findings.judged.get(), "the edited row only")
        assertEquals(HOLD + size, next.hold.bytes)
    }

    @Test
    fun `no finding is taken over once an entity was added, removed or renamed`() = runBlocking<Unit> {
        val ledger = ReadLedger()
        val earlier = judgedAndGone(ledger)
        val renamed = row(2u, clean = false, identifier = "renamed")
        for (changed in listOf(rows + row(4u, clean = true), rows.drop(1), listOf(rows[0], renamed, rows[2]))) {
            val next = generation(ledger, changed)
            next.findings.carryFrom(earlier, ledger)
            assertEquals(HOLD, next.hold.bytes)
            assertNotNull(next.findings.of(changed, ledger, ReadWait.NONE))
            assertEquals(changed.size.toLong(), next.findings.judged.get())
            next.hold.retire()
            next.hold.release()
        }
    }

    @Test
    fun `findings that do not fit beside the refreshed generation are not taken over, and nothing is refused for it`() =
        runBlocking<Unit> {
            val earlier = judgedAndGone(ReadLedger())
            val size = 2 * estimatedFindingsBytes(earlier.expected(rows[1]))
            for ((room, carried) in listOf(3 * size to size, 3 * size - 1 to 0L)) {
                val ledger = ReadLedger(HOLD + earlier.widestRoom + room)
                val next = generation(ledger)
                next.findings.carryFrom(earlier, ledger)
                assertEquals(HOLD + carried, next.hold.bytes)
                assertEquals(next.hold.bytes, ledger.inFlightBytes)
            }
            val busy = ReadLedger(HOLD + BUSY)
            val next = generation(busy)
            busy.open().use { other ->
                other.reserve(BUSY)
                next.findings.carryFrom(earlier, busy)
            }
            assertEquals(HOLD, next.hold.bytes)
            assertEquals(0, busy.snapshot().refusals)
            assertNotNull(next.findings.of(rows, busy, ReadWait.NONE), "a later read judges and keeps them")
        }

    private companion object {
        const val HOLD = 10_000L
        const val BUSY = 1_000_000L
        const val WAIT_MILLIS = 60_000L
    }
}
