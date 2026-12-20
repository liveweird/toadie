package ch.nokillswit.entities

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Measured against kotlinx-serialization-json 1.11.0 on JDK 21 (compact strings, SerialGC):
// a scalar is a JsonLiteral (24 B) + a String (40 B + content); an object is a LinkedHashMap
// (64 B) + 40 B per entry + ~5 B of table slot + the key String; an array is an ArrayList
// (64 B) + 4 B per slot. Reproduces seven measured shapes within ±5 %.
private const val SCALAR_OVERHEAD = 64L
private const val CONTAINER_OVERHEAD = 64L
private const val OBJECT_ENTRY_OVERHEAD = 45L
private const val STRING_OVERHEAD = 40L
private const val ARRAY_SLOT = 4L

/** Estimated retained heap bytes of a decoded [element] (a `JsonNull` costs nothing — it is a singleton). */
fun estimatedHeapBytes(element: JsonElement): Long = when (element) {
    is JsonNull -> 0L
    is JsonPrimitive -> SCALAR_OVERHEAD + element.content.length
    is JsonArray -> CONTAINER_OVERHEAD + element.sumOf { ARRAY_SLOT + estimatedHeapBytes(it) }
    is JsonObject -> CONTAINER_OVERHEAD +
        element.entries.sumOf { (k, v) -> OBJECT_ENTRY_OVERHEAD + STRING_OVERHEAD + k.length + estimatedHeapBytes(v) }
}

// Admission weights (2.19.0, re-weighted 2.47.0): `loadReadSet` reserves `raw x ratio` per row up front, where raw is the
// row's stored `octet_length(document) + octet_length(team)`. Two decoded shapes are admitted, named by what a row KEEPS:
//  - FULL (ENTITY_FULL_ROW_RATIO = 8): raw string 1 + relations/team + decoded properties. Calibrated on the Port sample
//    (`SampleData.numberedFiles("entities")`, pinned by `EntityReadBudgetTest`): 1 + 1.52 + 4.51 = 7.03, rounded up to 8.
//    The probe shapes' ESTIMATOR figures are 6.10 / 5.80 / 4.69 (lean / typical / rich) — the same fixtures pin them too.
//  - SKELETON (ENTITY_SKELETON_ROW_RATIO = 3): raw string 1 + relations/team 1.52 = 2.52 on the sample, rounded up to 3
//    (probe shapes, estimator figures: 2.87 / 2.20 / 1.54). What a scan reader that decodes properties IN PASSING keeps
//    (graph, Errors report: `WorkspaceRow.peekFull`), and the worst case a paged read pins against the write cap.
// A SHOWN row is admitted at the reader's `ReadAdmission.shownRatio`, plus what a query keeps of the properties it names
// (`ReadAdmission.keeps`, `KeptProperties.room`), plus the largest peeked row x FULL for the one row being decoded in
// passing (`ReadAdmission.peeks`); a TARGET-only row (a lookup/validation target, mostly never decoded) at `ReadAdmission.targetRatio`, the
// rows that ARE decoded being charged as overflow. A dense-JSON workspace can decode past its estimate; that overrun is charged on top
// (the ledger's overflow) rather than admitted for free.
//
// What the ratios do NOT model (2.47.0 fix round), admitted per row instead (`RowLength.admitted`):
//  - the raw string's own heap: the JVM keeps a Latin-1 String at one byte per char but ANY other character makes the whole String
//    UTF-16, so a row whose `octet_length` differs from its `char_length` is admitted at `2 x char_length` for that string (at most the
//    octets for a text of mostly 2-byte characters, up to twice them for ASCII with one non-Latin-1 character);
//  - the per-row objects around the strings: the WorkspaceRow and RawEntityColumns, the identifier/title/icon/source strings, the
//    snapshot's key and map entry, and — for a decoded row — IndexedRow, EntityDocument, the row view and the graph source or Errors
//    subject. Measured shapes put them at 0.6-1 KiB; ROW_OVERHEAD_BYTES is the round upper figure.
const val ENTITY_FULL_ROW_RATIO = 8L
const val ENTITY_TARGET_ADMISSION_RATIO = 1L
const val ENTITY_SKELETON_ROW_RATIO = 3L

/** Per-row objects of a row that is DECODED (any ratio above 1): see the model notes above. */
const val ROW_OVERHEAD_BYTES = 1024L

/**
 * Per-row objects of a row kept RAW only (a lookup/validation target at ratio 1): the WorkspaceRow, its RawEntityColumns, the
 * identifier/title strings and the snapshot's key + map entry, without the decode-side objects — about a quarter of a decoded row's.
 */
const val TARGET_ROW_OVERHEAD_BYTES = 256L

internal fun rowOverheadBytes(ratio: Long): Long =
    if (ratio > ENTITY_TARGET_ADMISSION_RATIO) ROW_OVERHEAD_BYTES else TARGET_ROW_OVERHEAD_BYTES

/** The object around the values a query keeps of one row (2.81.0). */
private const val KEPT_ROW_BYTES = 64L

/** One kept value's prepay: its map entry, key and literal (about 190 B) and a short text. A longer one is charged as overflow. */
private const val KEPT_PROPERTY_BYTES = 256L

/** Room for what a query keeps: [total], of which [transient] is the one row being decoded in passing (never drawn on by a charge). */
internal class KeptRoom(val total: Long, val transient: Long)

/**
 * What a query keeps of the `properties` of the rows it reads (2.81.0): of every row of [blueprints] the values of at most [keys] named
 * properties — none for `$fillTier`, which keeps its number alone. Everything else of the decoded document is garbage at once.
 */
internal data class KeptProperties(val blueprints: Set<String>, val keys: Int) {
    /**
     * The room for rows of [octets] stored bytes each: a prepay per row and key, and the largest row decoded in passing. The values' real
     * size is charged as they are kept, past the prepay as overflow: long values meet contention while the query runs, not at admission.
     * Never more than keeping every property would take (then nothing is set apart for the passing decode, as before 2.81.0).
     */
    fun room(octets: List<Long>): KeptRoom {
        if (octets.isEmpty()) return KeptRoom(0, 0)
        val everything = (ENTITY_FULL_ROW_RATIO - ENTITY_SKELETON_ROW_RATIO) * octets.sum()
        val transient = ENTITY_FULL_ROW_RATIO * octets.max()
        val named = octets.size * (KEPT_ROW_BYTES + keys * KEPT_PROPERTY_BYTES) + transient
        return if (named < everything) KeptRoom(named, transient) else KeptRoom(everything, 0)
    }

    companion object {
        val NONE = KeptProperties(emptySet(), 0)
    }
}

/** A String outside Latin-1 is UTF-16 on the heap: the response estimates count every string's chars at this width (conservative). */
internal const val UTF16_BYTES_PER_CHAR = 2L

// The shared workspace (2.49.0, `entities/SharedWorkspace.kt`, `.claude/docs/security.md` "A long-lived shared holder is charged to
// the read ledger and makes way under pressure"): ONE decoded copy of the active workspace per ontology revision, booked on the read
// ledger as a `SharedHold`. A generation keeps, per row, its raw document (for the on-demand `properties` decode), the decoded
// relations and team, and the row objects; a read leasing it reserves only its own working set beside it. Derived from the object
// shapes (the model notes above), checked by the capacity probe's heap figures, never heap-measured one by one.

/**
 * Per-row objects a generation RETAINS beside the strings it counts on their own: the SharedRow, its RawEntityColumns, the IndexedRow
 * and its EntityDocument, the OwnedRow, the lookup index's two map entries and the row's list slot — about 300 B; rounded up.
 */
const val SHARED_ROW_BASE_BYTES = 320L

/**
 * Per-row PREPAY of a generation build on top of `2 x octets + rawHeap`: [SHARED_ROW_BASE_BYTES] plus the identifier, title, icon
 * and source URL Strings (40 B each before their content, at most a few hundred chars together at typical shapes) — what the build
 * admits before it has seen a row. The charge that follows counts each string at its real length, so a workspace of long source URLs
 * runs past this estimate into ordinary overflow instead of being refused.
 */
const val SHARED_ROW_PREPAY_BYTES = 640L

/** A generation admits and keeps the active blueprints' decoded definitions at this multiple of their stored octets (JSON trees). */
const val SHARED_BLUEPRINT_RATIO = 4L

/**
 * What an Errors read holds per SHOWN row beside the generation: its row wrapper and the subject it builds (about 100 B), plus the
 * findings-count entry (about 64 B) — 164 B measured on the object shapes, rounded up.
 */
const val SHARED_SCAN_ROW_BYTES = 192L

/** What a graph read holds per SHOWN row beside the generation: the row wrapper, the graph source and its node DTO with a fresh id. */
const val SHARED_GRAPH_ROW_BYTES = 512L

/**
 * What a graph read holds per EDGE it can emit beside the generation: the edge DTO with its id strings and the dedupe set entry
 * (the strings of relation and hierarchy names are the generation's own).
 */
const val SHARED_GRAPH_EDGE_BYTES = 256L

/** What a graph read holds per id a `q` match returned (the probe's id set): a boxed id and its set entry. */
const val SHARED_MATCH_ID_BYTES = 64L

/**
 * What a query or scope read holds per row of the WHOLE generation beside it: a `QueryRow` with its six lazies and three index
 * entries is about 0.8 KiB (`entityquery/QueryGraph.kt`) — the known-safe legacy figure [ROW_OVERHEAD_BYTES].
 */
const val SHARED_QUERY_ROW_BYTES = ROW_OVERHEAD_BYTES

/**
 * How long a generation is served at most (60 s), whatever the revision says: the staleness bound for a change the ontology revision
 * cannot see (manual SQL, a restore) — the `ERROR_CHECKS_CACHE_TTL_NANOS` precedent. Its price: an unchanged workspace is refreshed
 * once a minute while it is being read (`SharedWorkspaceLoad.kt`: its rows' stamps are read, none is fetched).
 */
const val SHARED_WORKSPACE_MAX_AGE_NANOS = 60_000_000_000L

/**
 * The most readers waiting at once for a build in flight. A waiter holds nothing (no connection, no ledger room), and the capacity
 * probe's twenty concurrent readers must never be refused at this door; the next one is refused for contention at once.
 */
const val SHARED_BUILD_MAX_WAITERS = 64
