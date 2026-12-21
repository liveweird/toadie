package ch.nokillswit.conformance

import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager

/**
 * The retention trim of `conformance_results` (2.88.0, `conformance.resultsKept` / `CONFORMANCE_RESULTS_KEPT`,
 * `.claude/docs/persistence.md` "Event logs and conformance results keep the newest N"): ONE constant statement over the
 * `(record_id, source)` pairs a write touched. For each pair it deletes the rows beyond the newest `?` (ordered `checked_at DESC, id
 * DESC`, the order every status read ranks by) that are NOT this write's own rows and that have a NEWER row of the same
 * `(check_id, verdict, reporter_id)` group, so the newest row of every group stays.
 *
 * Why that exception keeps every answer exactly: each read of `conformance_results` is "the newest row of record R, source S, filtered
 * by check id, a verdict set and (through the discount) the reporter" (`newestAttestationSql`, `newestRunnerHeadSql`, `dueSql`,
 * `NEWEST_DECISIVE_REPORTER_SQL`, the three probes of `conformanceQueryFactsSql`); the newest row matching such a filter is the newest
 * row of some group, and every group keeps its newest. A record therefore always keeps at least one row (the reconciler's "reopen a
 * record that holds no result" rule is unaffected), and at most `kept` plus one per distinct group.
 *
 * The write's own rows are never trimmed by that same write: `ACCEPTED` ("the result was stored", CONTRACT.md) and a retry's `DUPLICATE`
 * must hold for the batch itself, also for a back-dated `checkedAt` that ranks beyond the window. They are named by their id (an
 * attestation) or by `(reporter, run id)` (a runner batch: V54's unique index makes that exactly this batch's rows within the touched
 * records). Accepted edge: such a row is ranked by `checked_at` like any other, so a LATER write may trim it, and a retry of that run is
 * then judged new, not a DUPLICATE (`recordsWithRun`). Only the History list shows fewer rows otherwise.
 *
 * The pairs travel as two comma-joined lists (`string_to_array`, the `SharedWorkspaceLoad` idiom) so the text never changes with the
 * batch size. Each pair's candidates come from a `LATERAL` subquery that reads `idx_conformance_results_record (record_id, source,
 * checked_at DESC, id DESC)` in its own order and skips `kept` rows (no sort, no window), whatever the planner's estimate of the pair
 * list: a plain join against the list was planned (and pinned by `ConformanceResultsTrimSqlPlanTest`) as a hash join over a scan of the
 * whole table. Only the candidates (the rows beyond the window) are then fetched by key and probed for a newer row of their group
 * (`IS NOT DISTINCT FROM`: an attestation's check id is NULL). `IS NOT TRUE` keeps a NULL comparison (no run id on an attestation) from
 * dropping the row. The own-attestation exclusion (`r.id = ?`) is defensive: an attestation is stamped by the clock, so it is
 * always inside the window unless the clock moved backwards, and no test pins it.
 */
internal const val TRIM_RESULTS_SQL = """
    DELETE FROM conformance_results r
     USING (
           SELECT c.id
             FROM unnest(CAST(string_to_array(?, ',') AS integer[]), CAST(string_to_array(?, ',') AS varchar[]))
                  AS p(record_id, source)
            CROSS JOIN LATERAL (
                  SELECT y.id
                    FROM conformance_results y
                   WHERE y.record_id = p.record_id AND y.source = p.source
                   ORDER BY y.checked_at DESC, y.id DESC
                  OFFSET CAST(? AS integer)
                 ) c
           ) doomed
     WHERE r.id = doomed.id
       AND (r.id = CAST(? AS integer)) IS NOT TRUE
       AND (r.reporter_id = CAST(? AS integer) AND r.run_id = CAST(? AS varchar)) IS NOT TRUE
       AND EXISTS (
           SELECT 1 FROM conformance_results z
            WHERE z.record_id = r.record_id AND z.source = r.source
              AND z.check_id IS NOT DISTINCT FROM r.check_id
              AND z.verdict = r.verdict AND z.reporter_id = r.reporter_id
              AND (z.checked_at, z.id) > (r.checked_at, r.id)
           )
"""

/**
 * Trims the results of [recordSourcePairs] (the `(record id, source)` pairs a write just inserted into) down to the newest [kept] plus
 * each group's newest and the write's own rows ([TRIM_RESULTS_SQL]): [ownResultId] is an attestation's row, [ownRun] the
 * `(reporter id, run id)` of a runner batch. In the caller's transaction and under its `LOCK_CONFORMANCE_RULES`, so a failed write rolls
 * the trim back with it. A policy, not a user action: no audit event, no per-trim log line.
 */
internal suspend fun trimResultsInTransaction(
    recordSourcePairs: Collection<Pair<UInt, String>>,
    kept: Int,
    ownResultId: UInt? = null,
    ownRun: Pair<UInt, String>? = null,
) {
    val pairs = recordSourcePairs.toSet()
    if (pairs.isEmpty()) return
    TransactionManager.current().exec(
        TRIM_RESULTS_SQL.trimIndent(),
        listOf(
            TextColumnType() to pairs.joinToString(",") { it.first.toString() },
            TextColumnType() to pairs.joinToString(",") { it.second },
            IntegerColumnType() to kept,
            IntegerColumnType() to ownResultId?.toInt(),
            IntegerColumnType() to ownRun?.first?.toInt(),
            VarCharColumnType(MAX_RUN_ID_LENGTH) to ownRun?.second,
        ),
    )
}
