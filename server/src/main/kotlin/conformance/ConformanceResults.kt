package ch.nokillswit.conformance

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.r2dbc.select

/**
 * The reads over a record's results (`.claude/docs/conformance.md` "Summary and records", V53). Phase 2 has one source, the
 * attestation of a person; a later phase adds the runner's. Both reads run inside the caller's transaction (the summary, records and
 * entity reads hold ONE repeatable-read snapshot) and never select `note` or any rule `document`.
 */

/** The `source` of a result a person wrote. The Kotlin constant is the whitelist: the column has no CHECK. */
internal const val SOURCE_ATTESTATION = "ATTESTATION"

/**
 * `latest` of a record row (6.7): the newest result with its reporter. `evidenceUrl` is optional on an attestation and `reporter` is the
 * attesting person's display name as it was at attest time. Logic-free wire DTO, no defaults (the explicit-null idiom).
 */
@Serializable
data class ConformanceLatest(val verdict: String, val checkedAt: Long, val evidenceUrl: String?, val reporter: String)

/** The verdict names the status derivation understands; any other stored value is ignored by [latestAttestationHeads]. */
private val KNOWN_VERDICTS: List<String> = ConformanceVerdict.entries.map { it.name }

/** The head of a record's newest result: the small tuple the status derivation and the detail load need (never a URL or a note). */
internal class ResultHead(val recordId: UInt, val resultId: UInt, val verdict: ConformanceVerdict, val checkedAt: Long) {
    fun toLatestVerdict() = LatestVerdict(verdict, checkedAt)
}

/**
 * The newest attestation of every record matching [records] (a predicate over `conformance_records` columns), keyed by record id.
 * Selection lives HERE and nowhere else: a later phase changes only its source predicate and ordering (the runner's result for the
 * effective check, an `ERROR` ranking behind an older PASS/FAIL). Newest = greatest `checked_at`, the greater id breaking a tie.
 * Selects `record_id, id, verdict, checked_at` only, so the answer is at most one small tuple per record; the evidence URL and the
 * reporter are loaded by [latestDetails] for the rows a page actually shows. Runs inside the caller's transaction.
 *
 * A row whose verdict this build does not know is excluded IN the predicate (not skipped afterwards), so `DISTINCT ON` cannot pick it as
 * the head: an older valid result decides, and the row reads like no result at all rather than failing the whole read.
 *
 * `DISTINCT ON (record_id)` over the `(record_id, source, checked_at DESC, id DESC)` index of V53.
 */
internal suspend fun latestAttestationHeads(records: Op<Boolean>): Map<UInt, ResultHead> {
    val results = ConformanceService.Results
    val stored = ConformanceService.Records
    return (results innerJoin stored)
        .select(results.recordId, results.id, results.verdict, results.checkedAt)
        .where { (results.resultSource eq SOURCE_ATTESTATION) and (results.verdict inList KNOWN_VERDICTS) and records }
        .withDistinctOn(results.recordId to SortOrder.ASC)
        .orderBy(results.checkedAt to SortOrder.DESC, results.id to SortOrder.DESC)
        .map {
            val verdict = ConformanceVerdict.valueOf(it[results.verdict])
            ResultHead(it[results.recordId].value, it[results.id].value, verdict, it[results.checkedAt])
        }
        .toList()
        .associateBy { it.recordId }
}

/**
 * The wire `latest` of each head in [heads], keyed by record id: the evidence URL and the reporter's name snapshot, read by result id
 * (an immutable row, so the read cannot disagree with the head). Called for a page's rows only, never for a whole scope: URLs are up to
 * 2000 characters. Runs inside the caller's transaction.
 */
internal suspend fun latestDetails(heads: Collection<ResultHead>): Map<UInt, ConformanceLatest> {
    if (heads.isEmpty()) return emptyMap()
    val results = ConformanceService.Results
    val byResult = heads.associateBy { it.resultId }
    return results.select(results.id, results.evidenceUrl, results.reporterName)
        .where { results.id inList byResult.keys }
        .map { row ->
            val head = byResult.getValue(row[results.id].value)
            head.recordId to ConformanceLatest(head.verdict.name, head.checkedAt, row[results.evidenceUrl], row[results.reporterName])
        }
        .toList()
        .toMap()
}
