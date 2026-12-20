package ch.nokillswit

import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.ENTITY_FULL_ROW_RATIO
import ch.nokillswit.entities.ENTITY_SKELETON_ROW_RATIO
import ch.nokillswit.entities.ENTITY_TARGET_ADMISSION_RATIO
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.MAX_ENTITIES_TOTAL
import ch.nokillswit.entities.MAX_ENTITY_DOCUMENT_BYTES
import ch.nokillswit.entities.MAX_WORKSPACE_DOCUMENT_BYTES
import ch.nokillswit.entities.KeptProperties
import ch.nokillswit.entities.PeekedRows
import ch.nokillswit.entities.ROW_OVERHEAD_BYTES
import ch.nokillswit.entities.ReadAdmission
import ch.nokillswit.entities.RowLength
import ch.nokillswit.entities.TARGET_ROW_OVERHEAD_BYTES
import ch.nokillswit.entities.documentByteSize
import ch.nokillswit.entities.estimate
import ch.nokillswit.entities.estimatedHeapBytes
import ch.nokillswit.entities.toDocument
import ch.nokillswit.infra.concurrency.READ_BUDGET_BYTES
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * Pure tests of `entities/EntityReadBudget.kt` (2.4.0 — `.claude/docs/security.md` "Entity read
 * memory budget"): the [estimatedHeapBytes] formula per shape, the write-side cap pin
 * (`MAX_WORKSPACE_DOCUMENT_BYTES`) and the admission-ratio calibration against the Port sample.
 * No database. The ledger itself is `ReadLedgerTest`.
 */
class EntityReadBudgetTest {

    @Test
    fun `a whole-workspace read over a cap-sized workspace always fits alone`() {
        // .claude/docs/persistence.md / entities/Entity.kt: every whole-workspace reader — the paged list/read (target rows admitted
        // at raw x ENTITY_TARGET_ADMISSION_RATIO, the decoded ones charged as overflow) and, since 2.47.0, the graph and the Errors
        // report (shown rows at raw x ENTITY_SKELETON_ROW_RATIO, properties decoded in passing) — keeps at worst a row's raw string
        // and its decoded relations/team: ENTITY_SKELETON_ROW_RATIO x raw. A workspace sitting right at its write-time cap therefore
        // never blows the read ledger just by being read. Readers that RETAIN properties (the conversion export, a query that reads
        // them) are admitted at ENTITY_FULL_ROW_RATIO and refuse earlier, with the named 400.
        assertTrue(
            MAX_WORKSPACE_DOCUMENT_BYTES * ENTITY_SKELETON_ROW_RATIO <= READ_BUDGET_BYTES,
            "MAX_WORKSPACE_DOCUMENT_BYTES ($MAX_WORKSPACE_DOCUMENT_BYTES) * ENTITY_SKELETON_ROW_RATIO " +
                "($ENTITY_SKELETON_ROW_RATIO) must fit READ_BUDGET_BYTES ($READ_BUDGET_BYTES)",
        )
        assertTrue(ENTITY_TARGET_ADMISSION_RATIO <= ENTITY_SKELETON_ROW_RATIO && ENTITY_SKELETON_ROW_RATIO < ENTITY_FULL_ROW_RATIO)
    }

    /** [rows] rows sharing [totalOctets] stored bytes, one of them [largest] bytes; [charsPerOctet] < 1 models non-ASCII text. */
    private fun workspace(rows: Int, totalOctets: Long, largest: Long, charsOf: (Long) -> Long): List<RowLength> {
        val rest = (totalOctets - largest) / (rows - 1)
        return List(rows) { index ->
            val octets = if (index == 0) largest else rest
            RowLength(index.toUInt(), 1u, octets, charsOf(octets))
        }
    }

    private fun admissionOf(rows: List<RowLength>, admission: ReadAdmission) =
        admission.estimate(rows, rows.mapTo(HashSet()) { it.id }, emptyMap())

    @Test
    fun `an ASCII workspace at the write cap with 10,000 rows is admitted by the graph and Errors scans`() {
        // The invariant the admission's per-row terms must not break: MAX_WORKSPACE_DOCUMENT_BYTES at MAX_ENTITIES_TOTAL rows, the
        // largest row a full MAX_ENTITY_DOCUMENT_BYTES document, every row shown, every string compact (ASCII: octets == chars).
        val rows = workspace(MAX_ENTITIES_TOTAL, MAX_WORKSPACE_DOCUMENT_BYTES, MAX_ENTITY_DOCUMENT_BYTES.toLong()) { it }
        val scan = ReadAdmission(shownRatio = ENTITY_SKELETON_ROW_RATIO, peeks = PeekedRows.SHOWN)
        val estimate = admissionOf(rows, scan)
        assertTrue(estimate <= READ_BUDGET_BYTES, "estimate $estimate must fit READ_BUDGET_BYTES ($READ_BUDGET_BYTES)")
        // Pinned shape: skeleton ratio x octets + the per-row objects + the one peeked row at the full ratio.
        val peeked = (ENTITY_FULL_ROW_RATIO - 1) * MAX_ENTITY_DOCUMENT_BYTES + MAX_ENTITY_DOCUMENT_BYTES
        assertEquals(ENTITY_SKELETON_ROW_RATIO * rows.sumOf { it.octets } + MAX_ENTITIES_TOTAL * ROW_OVERHEAD_BYTES + peeked, estimate)
    }

    @Test
    fun `a predominantly non-Latin-1 workspace has a lower read line, about 13 MiB at 10,000 rows`() {
        // ASCII text with one non-Latin-1 character per document is the worst case: the JVM stores each such String as UTF-16, so the
        // raw string weighs 2 x chars (about twice its octets) and the scan's admission is 4 x octets + the per-row objects.
        // READ_BUDGET_BYTES - 10,000 x ROW_OVERHEAD_BYTES = 56.8 MB / 4 = 14.2 MB for uniform rows, ~13.6 MB beside a 256 KiB row.
        val scan = ReadAdmission(shownRatio = ENTITY_SKELETON_ROW_RATIO, peeks = PeekedRows.SHOWN)
        val utf16 = { octets: Long -> octets - 3 } // one 4-byte character (an emoji) among ASCII
        val mib = 1024L * 1024
        val largest = MAX_ENTITY_DOCUMENT_BYTES.toLong()
        assertTrue(admissionOf(workspace(MAX_ENTITIES_TOTAL, 12 * mib, largest, utf16), scan) <= READ_BUDGET_BYTES)
        assertTrue(admissionOf(workspace(MAX_ENTITIES_TOTAL, 14 * mib, largest, utf16), scan) > READ_BUDGET_BYTES)
        // Text of mostly 2-byte characters (Cyrillic) is no worse than ASCII: 2 x chars == octets.
        val cyrillic = { octets: Long -> octets / 2 }
        val allCyrillic = workspace(MAX_ENTITIES_TOTAL, MAX_WORKSPACE_DOCUMENT_BYTES, MAX_ENTITY_DOCUMENT_BYTES.toLong(), cyrillic)
        assertTrue(admissionOf(allCyrillic, scan) <= READ_BUDGET_BYTES)
    }

    @Test
    fun `a row is admitted at its ratio plus its raw heap and per-row objects`() {
        val ascii = RowLength(1u, 1u, octets = 1000, chars = 1000)
        val utf16 = RowLength(2u, 1u, octets = 1000, chars = 600)
        assertEquals(2 * 1000 + 1000 + ROW_OVERHEAD_BYTES, ascii.admitted(ENTITY_SKELETON_ROW_RATIO))
        assertEquals(2 * 1000 + 2 * 600 + ROW_OVERHEAD_BYTES, utf16.admitted(ENTITY_SKELETON_ROW_RATIO))
        assertEquals(7 * 1000 + 1000 + ROW_OVERHEAD_BYTES, ascii.admitted(ENTITY_FULL_ROW_RATIO))
        // A raw-only target is its string plus the smaller per-row objects.
        assertEquals(1000 + TARGET_ROW_OVERHEAD_BYTES, ascii.admitted(ENTITY_TARGET_ADMISSION_RATIO))
        assertEquals(2 * 600 + TARGET_ROW_OVERHEAD_BYTES, utf16.admitted(ENTITY_TARGET_ADMISSION_RATIO))
    }

    @Test
    fun `the row a scan decodes in passing is prepaid for shown rows, or for every row when nothing is shown`() {
        val small = RowLength(1u, 1u, 100, 100)
        val large = RowLength(2u, 1u, 4000, 4000)
        val peekAllowance = (ENTITY_FULL_ROW_RATIO - 1) * 4000 + 4000
        val rows = listOf(small, large)
        val nothingShown = emptySet<UInt>()
        val base = ReadAdmission(shownRatio = ENTITY_SKELETON_ROW_RATIO, targetRatio = ENTITY_SKELETON_ROW_RATIO)
        val rowsOnly = base.estimate(rows, nothingShown, emptyMap())
        // Nothing shown, the scope read peeks any row: its largest is the allowance (the countUndetermined walk).
        assertEquals(rowsOnly + peekAllowance, base.copy(peeks = PeekedRows.ALL).estimate(rows, nothingShown, emptyMap()))
        // Shown-only peeking with nothing shown prepays nothing; shown = the small row prepays that row's allowance only.
        assertEquals(rowsOnly, base.copy(peeks = PeekedRows.SHOWN).estimate(rows, nothingShown, emptyMap()))
        assertEquals(
            rowsOnly + (ENTITY_FULL_ROW_RATIO - 1) * 100 + 100,
            base.copy(peeks = PeekedRows.SHOWN).estimate(rows, setOf(1u), emptyMap()),
        )
    }

    @Test
    fun `what a query keeps is prepaid per row and key, and never above keeping every property`() {
        val octets = List(1_000) { 2_000L }
        val everything = (ENTITY_FULL_ROW_RATIO - ENTITY_SKELETON_ROW_RATIO) * octets.sum()
        val transient = ENTITY_FULL_ROW_RATIO * 2_000
        fun room(keys: Int) = KeptProperties(setOf("service"), keys).room(octets)
        assertEquals(1_000 * 64 + transient, room(0).total, "a fill tier keeps its number alone")
        assertEquals(1_000 * (64 + 256) + transient, room(1).total)
        assertEquals(transient, room(1).transient)
        // Many names over small documents: the old bound, with nothing set apart.
        assertEquals(everything, room(100).total)
        assertEquals(0L, room(100).transient)
        assertEquals(0L, KeptProperties.NONE.room(emptyList()).total)
        // One huge row: its passing decode alone would cost more than keeping everything.
        assertEquals(5 * 100_000L, KeptProperties(setOf("service"), 1).room(listOf(100_000L)).total)
    }

    @Test
    fun `the baseline ontology's documents decode within the full- and skeleton-row ratios`() {
        // The calibration pin behind ENTITY_FULL_ROW_RATIO / ENTITY_SKELETON_ROW_RATIO: workspace-level sums over the Port sample,
        // raw = the stored encoding the service writes (document + team).
        val sample = SampleData.numberedFiles("entities")
            .flatMap { blueprintJson.decodeFromString<List<EntityRequest>>(it.readText()) }
        assertRatiosHold("sample", sample)
    }

    @Test
    fun `the capacity probe's lean, typical and rich shapes decode within the same ratios`() {
        // `server/src/test/resources/read-budget/{lean,typical,rich}.json`: ~200 entities each, generated by the capacity probe's
        // `generateOrg` (e2e/scripts/capacity-probe/org.mjs, rungs [200], default seed) in the EntityRequest shape — the profiles
        // the probe measures the read line with. The figures are the ESTIMATOR's (estimatedHeapBytes), not a heap measurement.
        listOf("lean", "typical", "rich").forEach { profile ->
            val text = checkNotNull(javaClass.getResource("/read-budget/$profile.json")) { "read-budget/$profile.json" }.readText()
            assertRatiosHold(profile, blueprintJson.decodeFromString<List<EntityRequest>>(text))
        }
    }

    private fun assertRatiosHold(name: String, requests: List<EntityRequest>) {
        var raw = 0L
        var fullEstimate = 0L
        var skeletonEstimate = 0L
        requests.forEach { request ->
            val document = request.toDocument()
            raw += documentByteSize(document, request.team)
            val skeleton = estimatedHeapBytes(document.relations) + (request.team?.let(::estimatedHeapBytes) ?: 0L)
            skeletonEstimate += skeleton
            fullEstimate += skeleton + estimatedHeapBytes(document.properties)
        }
        assertTrue(raw > 0, "$name: no documents")
        assertTrue(
            raw + fullEstimate <= ENTITY_FULL_ROW_RATIO * raw,
            "$name full rows: raw $raw + decoded $fullEstimate must stay within $ENTITY_FULL_ROW_RATIO x raw",
        )
        assertTrue(
            raw + skeletonEstimate <= ENTITY_SKELETON_ROW_RATIO * raw,
            "$name skeleton rows: raw $raw + relations/team $skeletonEstimate must stay within $ENTITY_SKELETON_ROW_RATIO x raw",
        )
    }

    @Test
    fun `a JsonNull costs nothing`() {
        assertEquals(0L, estimatedHeapBytes(JsonNull))
    }

    @Test
    fun `a scalar costs its overhead plus content length`() {
        val short = estimatedHeapBytes(JsonPrimitive("ab"))
        val long = estimatedHeapBytes(JsonPrimitive("abcdefghij"))
        assertTrue(short > 0)
        assertEquals(8L, long - short) // the extra 8 content chars, overhead cancels
    }

    @Test
    fun `an array costs container overhead plus one slot and its own estimate per element`() {
        val empty = estimatedHeapBytes(buildJsonArray {})
        val oneElement = estimatedHeapBytes(buildJsonArray { add(JsonPrimitive("x")) })
        assertTrue(oneElement > empty)
    }

    @Test
    fun `an object costs container overhead plus one entry plus key length per member`() {
        val empty = estimatedHeapBytes(buildJsonObject {})
        val oneMember = estimatedHeapBytes(buildJsonObject { put("k", JsonPrimitive("v")) })
        assertTrue(oneMember > empty)
    }

    @Test
    fun `a nested object recurses into its members' own estimate`() {
        val flat = estimatedHeapBytes(buildJsonObject { put("k", JsonPrimitive("v")) })
        val nested = estimatedHeapBytes(
            buildJsonObject { put("k", buildJsonObject { put("inner", JsonPrimitive("v")) }) },
        )
        assertTrue(nested > flat)
    }
}
