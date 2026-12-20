package ch.nokillswit.entities

import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlinx.coroutines.sync.Mutex

/**
 * What a report answering the kept findings needs beside them, in copies: its estimate of the same findings and their encoded text,
 * each about as large as the findings themselves ([SharedGeneration.leavesRoom]).
 */
internal const val REPORT_COPIES_OF_FINDINGS = 2L

/**
 * The [entityFindings] of one generation's rows, judged once and kept with it (2.77.0, `.claude/docs/security.md` "A shared read holds
 * only its own working set, beside the generation it leased"). They depend on the row, its blueprint and the identities that exist, which
 * the ontology revision covers, so every read of the generation would judge the same. Filled row by row as reads ask, so a narrow
 * filter pays only for what it shows. What is NOT here, because the revision does not cover it or it is cheap: the ownership, source,
 * shared-address and check findings the report adds (`entityErrorsReport`).
 */
internal class SharedFindings(private val generation: SharedGeneration) {
    /** By row position; null = not judged yet. Written under [lock], after the hold took the bytes; a list is never changed once here. */
    private val kept = AtomicReferenceArray<List<EntityFinding>?>(generation.rows.size)
    internal val lock = Mutex()

    /** Set once the findings are known not to fit beside this generation: later readers judge their own at once, without the lock. */
    @Volatile
    private var declined = false

    /** Rows judged for keeping, kept or not (a test seam, the [SharedWorkspace.builds] idiom). */
    internal val judged = AtomicLong(0)

    /**
     * The findings of [shown], in its order, or null: the caller judges its own rows (no lock within [wait], or no room). Judging runs
     * under a lock, so readers arriving together judge once, on a reservation of its own: a refusal there keeps nothing and never
     * decides the caller's read. Call it with the caller's own room occupied — the row decoded in passing is in it.
     */
    suspend fun of(shown: List<SharedRow>, ledger: ReadLedger, wait: ReadWait): List<List<EntityFinding>>? {
        val positions = IntArray(shown.size) { generation.positionOf(shown[it]) }
        keptAt(positions)?.let { return it }
        if (declined) return null
        val remaining = wait.remainingMillis
        if (!lock.tryLock() && !(remaining > 0 && lock.lockWithin(remaining))) return null
        try {
            if (!declined) fill(positions, ledger)
        } finally {
            lock.unlock()
        }
        return keptAt(positions)
    }

    /**
     * Takes over what [earlier] kept for the rows this generation still has, before anyone reads it (2.80.0): only when both hold the same
     * identities in the same places, because a finding depends on which entities exist; the blueprints are the same, or this generation
     * would not have been refreshed from [earlier]. All of it or none, on the hold's usual terms: without it every row is judged anew.
     */
    fun carryFrom(earlier: SharedGeneration, ledger: ReadLedger) {
        val rows = generation.rows
        if (rows.size != earlier.rows.size) return
        val unchanged = BooleanArray(rows.size) { rows[it] === earlier.rows[it] }
        if (rows.indices.any { !unchanged[it] && !rows[it].sameIdentityAs(earlier.rows[it]) }) return
        val carried = rows.indices.map { if (unchanged[it]) earlier.findings.kept.get(it) else null }
        val bytes = carried.sumOf { if (it.isNullOrEmpty()) 0L else estimatedFindingsBytes(it) }
        try {
            ledger.open(countRefusals = false, beside = generation.hold).use { own ->
                own.charge(bytes)
                if (generation.adoptBeside(ledger, own, bytes, findings = bytes)) carried.forEachIndexed(kept::set)
            }
        } catch (_: ReadBudgetExceeded) {
            // Contention for the room: nothing was taken over.
        }
    }

    private fun SharedRow.sameIdentityAs(other: SharedRow) = blueprint == other.blueprint && identifier == other.identifier

    private fun keptAt(positions: IntArray): List<List<EntityFinding>>? {
        val found = ArrayList<List<EntityFinding>>(positions.size)
        for (position in positions) found.add(kept.get(position) ?: return null)
        return found
    }

    /**
     * Caller holds [lock]. Judging stops, for good, as soon as the findings can no longer be kept (or the generation is retired, which
     * keeps nothing more), before they are charged: so a refused charge is contention, keeps nothing, and the next reader tries again.
     */
    private fun fill(positions: IntArray, ledger: ReadLedger) {
        declined = !generation.hold.isActive
        if (declined) return
        val missing = positions.filter { kept.get(it) == null }
        try {
            ledger.open(countRefusals = false, beside = generation.hold).use { own ->
                var bytes = 0L
                val fresh = missing.map { position ->
                    val findings = judge(generation.rows[position])
                    if (findings.isNotEmpty()) {
                        val size = estimatedFindingsBytes(findings)
                        bytes += size
                        declined = !generation.leavesRoom(ledger, bytes, findings = bytes)
                        if (declined) return
                        own.charge(size)
                    }
                    findings
                }
                declined = !generation.adoptBeside(ledger, own, bytes, findings = bytes)
                if (!declined) missing.forEachIndexed { index, position -> kept.set(position, fresh[index]) }
            }
        } catch (_: ReadBudgetExceeded) {
            // Contention for the room: nothing was kept (the reservation's charges are released as it closes).
        }
    }

    private fun judge(row: SharedRow): List<EntityFinding> {
        judged.incrementAndGet()
        val document = EntityDocument(row.decodeProperties(), row.skeleton.document.relations)
        val definition = generation.blueprintsById.getValue(row.blueprintId).definition
        // An empty result is the shared empty list: a clean row keeps nothing but its slot.
        return entityFindings(document, definition, generation.targetExists, row.skeleton.team).ifEmpty { emptyList() }
    }
}
