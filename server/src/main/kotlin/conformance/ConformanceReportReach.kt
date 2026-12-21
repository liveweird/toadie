package ch.nokillswit.conformance

import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager

/**
 * A BOUND report key's reach (T-CR-13, CONTRACT.md 6.9; `.claude/docs/conformance.md` "Reporting results"): the lookup that tells which
 * `(rule, check id)` pairs of a batch name a check id the rule uses OTHER than its own, in ONE statement of ONE text whatever the batch
 * (the pairs travel as one JSON text parameter, like [FOLD_IDENTITIES_SQL], so the prepared-statement cache never grows with the batch).
 * A row whose rule was never pushed is asked for too, under rule id 0 (which no rule has), so that it runs the very statements a row of an
 * existing rule outside the reach runs ([reachOf] in `ConformanceReportWrite.kt`). What is left is the read of an existing rule's own
 * overrides (at most 200 rows by primary key), which a rule that does not exist has none of.
 *
 * A pair is in reach when an override of the rule (`conformance_overrides`, the derived mirror of the stored document: its primary key
 * leads with `rule_id`, so the probe reads at most that rule's 200 overrides, aggregated, with no `LIMIT`) or a CLOSED record of the rule
 * carries the check id. The closed side is ONE index descent per pair into V68's `idx_conformance_records_closed_check`
 * (`(check_id, rule_id) WHERE left_at IS NOT NULL`), however many closed records the rule holds.
 *
 * The closed probe is written as an index-ordered TOP ONE, compared OUTSIDE the lateral: the first closed record at or after the key
 * `(check_id, rule_id)` in index order, and the row is in reach when that record IS the key. That shape cannot be answered by anything but
 * a descent. The obvious `WHERE rule_id = ? AND check_id = ? LIMIT 1` is not: the planner takes a `LIMIT 1` for a cheap read of a plentiful
 * match (it believes the first heap row it meets qualifies), and with few rules and a large closed history on pages that are not
 * all-visible it chose a sequential scan of the whole table once per pair (measured: 200 scans of 20,000-100,000 rows under the rules
 * lock). `EXISTS` is no way out either: PostgreSQL drops a positive `LIMIT` from it and turns it into a HASHED subplan that reads both
 * tables once per batch. `ConformanceReachSqlPlanTest` pins the shape in three states of the table.
 *
 * OPEN records need no probe of their own: `syncRecordEnforcement` (every applied ACTIVE push and every reconciler write, in the same
 * locked transaction) keeps an open record's `check_id` equal to the rule's own or to an override's, and this statement runs
 * under the same lock, so an open record's check id is always one of those two (`ConformanceReachTest` pins it). A closed record keeps the
 * enforcement it had, which is how a check id that only an override used stays in reach after a closing push carried `overrides: []`.
 */
internal const val CHECK_IDS_IN_REACH_SQL = """
    SELECT t.n
      FROM jsonb_array_elements(CAST(? AS jsonb)) WITH ORDINALITY AS t(p, n)
      LEFT JOIN LATERAL (SELECT bool_or(o.check_id = t.p ->> 'c') AS hit FROM conformance_overrides o
                          WHERE o.rule_id = CAST(t.p ->> 'r' AS INTEGER)) ov ON TRUE
      LEFT JOIN LATERAL (SELECT c.rule_id, c.check_id FROM conformance_records c
                          WHERE c.left_at IS NOT NULL AND (c.check_id, c.rule_id) >= (t.p ->> 'c', CAST(t.p ->> 'r' AS INTEGER))
                          ORDER BY c.check_id, c.rule_id LIMIT 1) cr ON TRUE
     WHERE ov.hit OR (cr.rule_id = CAST(t.p ->> 'r' AS INTEGER) AND cr.check_id = t.p ->> 'c')
"""

/** The statement text and its one bound argument for [pairs] (at most 200: one per row of a batch); the text never depends on [pairs]. */
internal fun checkIdsInReachStatement(pairs: List<Pair<UInt, String>>): Pair<String, List<Pair<IColumnType<*>, Any?>>> {
    val json = JsonArray(pairs.map { (rule, checkId) -> buildJsonObject { put("r", rule.toInt()); put("c", checkId) } }).toString()
    return CHECK_IDS_IN_REACH_SQL.trimIndent() to listOf<Pair<IColumnType<*>, Any?>>(TextColumnType() to json)
}

/** The members of [pairs] an override or a closed record names: ONE statement, inside the caller's transaction. */
internal suspend fun checkIdsInReach(pairs: List<Pair<UInt, String>>): Set<Pair<UInt, String>> {
    val (sql, args) = checkIdsInReachStatement(pairs)
    return TransactionManager.current()
        .exec(sql, args, StatementType.SELECT) { row -> checkNotNull(row.get(0, Long::class.javaObjectType)).toInt() - 1 }
        ?.toList().orEmpty().filterNotNull().mapTo(HashSet()) { pairs[it] }
}
