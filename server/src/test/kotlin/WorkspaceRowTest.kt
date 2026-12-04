package ch.nokillswit

import ch.nokillswit.entities.RawEntityColumns
import ch.nokillswit.entities.WorkspaceRow
import ch.nokillswit.infra.concurrency.ReadLedger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive

/**
 * Pure tests of `entities/EntityWorkspaceRead.kt`'s [WorkspaceRow] decode tiers against the read
 * ledger's charged/overflow seams (`.claude/docs/persistence.md` "Entity read memory budget"): the
 * scan readers' `peekFull()` charges nothing and memoizes nothing, `full()` charges once and is
 * what `peekFull()` then returns. No database.
 */
class WorkspaceRowTest {

    private companion object {
        /** More than any decode of the small fixture row below, so nothing overflows the pool. */
        const val PREPAID = 100_000L
    }

    private fun row(reservation: ReadLedger.Reservation?): WorkspaceRow = WorkspaceRow(
        RawEntityColumns(
            id = 1u,
            blueprintId = 1u,
            blueprint = "service",
            identifier = "checkout",
            title = "Checkout",
            icon = null,
            teamRaw = "\"payments\"",
            documentRaw = """{"properties":{"tier":"gold","notes":"a long enough value"},"relations":{"owner":"core"}}""",
            createdAt = 1L,
            updatedAt = 2L,
            sourceUrl = null,
        ),
        shown = true,
        reservation = reservation,
    )

    @Test
    fun `peekFull decodes the properties without charging or memoizing them`() {
        val ledger = ReadLedger(capacity = 1_000_000)
        ledger.open().use { reservation ->
            reservation.reserve(PREPAID)
            val row = row(reservation)
            row.skeleton()
            val afterSkeleton = reservation.charged
            assertTrue(afterSkeleton > 0)

            val peeked = row.peekFull()

            assertEquals(JsonPrimitive("gold"), peeked.document.properties["tier"])
            assertEquals(JsonPrimitive("core"), peeked.document.relations["owner"])
            assertEquals(JsonPrimitive("payments"), peeked.team)
            assertEquals(afterSkeleton, reservation.charged)
            assertEquals(0L, reservation.overflow)
            assertEquals(PREPAID, ledger.inFlightBytes)
            // Nothing was stored: a second peek decodes afresh, and so would a later full().
            assertNotSame(peeked, row.peekFull())
        }
    }

    @Test
    fun `peekFull never reserves on top of an exhausted prepaid pool`() {
        val ledger = ReadLedger(capacity = 1_000_000)
        ledger.open().use { reservation ->
            val row = row(reservation)
            // A pool smaller than the properties: only the skeleton is drawn from it, a peek adds nothing beyond it.
            reservation.reserve(1)
            row.skeleton()
            val held = ledger.inFlightBytes
            val overflow = reservation.overflow
            repeat(3) { row.peekFull() }
            assertEquals(held, ledger.inFlightBytes)
            assertEquals(overflow, reservation.overflow)
        }
    }

    @Test
    fun `full charges the properties once and peekFull then returns the same memoized instance`() {
        val ledger = ReadLedger(capacity = 1_000_000)
        ledger.open().use { reservation ->
            reservation.reserve(PREPAID)
            val row = row(reservation)
            val skeletonCharge = run { row.skeleton(); reservation.charged }

            val full = row.full()
            val fullCharge = reservation.charged
            assertTrue(fullCharge > skeletonCharge)

            assertSame(full, row.full())
            assertSame(full, row.peekFull())
            assertEquals(fullCharge, reservation.charged)
            assertEquals(0L, reservation.overflow)
        }
    }

    @Test
    fun `a row without a reservation decodes with no accounting`() {
        val row = row(null)
        assertEquals(JsonPrimitive("gold"), row.peekFull().document.properties["tier"])
        assertEquals(JsonPrimitive("gold"), row.full().document.properties["tier"])
    }
}
