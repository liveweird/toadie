package ch.nokillswit.conformance

import ch.nokillswit.infra.db.insertRowsIgnoringConflicts
import io.ktor.server.plugins.BadRequestException
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager

/**
 * The enforcement IN FORCE for each open record (`.claude/docs/conformance.md` "Overrides", V55): the rule's own, or the override's when
 * one names the entity. It is stored on the record (`mode`, `check_id`, `freshness_days`, `cadence_days`, `overridden`) so every read of
 * a record probes `r.check_id` and filters `r.mode` instead of joining overrides, and the due-work read is driven by one partial index.
 * The overrides themselves are mirrored as rows (`conformance_overrides`), replaced by every applied push; there are two writers of the
 * record columns, both in a `lockingTransaction(LOCK_CONFORMANCE_RULES)` and both through [syncRecordEnforcement] (the reconciler's
 * joiners are inserted or reopened with the rule's own enforcement first), so a self-healing derived column never drifts for longer than
 * one cycle.
 */

/** One override as a row: the identity FOLDED by PostgreSQL's `lower(...)`, its mode and the block of its own mode. */
internal class OverrideRow(
    val blueprintKey: String,
    val identifierKey: String,
    val mode: ConformanceMode,
    val checkId: String?,
    val freshnessDays: Int?,
    val cadenceDays: Int?,
)

/**
 * The ONE statement that folds identity keys, whatever the number of identities: the refs travel as ONE JSON text parameter and the
 * rows come back in order (`WITH ORDINALITY`). r2dbc-postgresql caches every distinct SQL text as a named prepared statement for the life
 * of the pooled connection (bounded since 2.59.0: `postgres.preparedStatementCacheQueries`), so a text that grew with the size of a
 * request (a `VALUES` list of N rows) would let a
 * caller mint one cached statement per size. `ConformanceWaiversTest` pins that sizes 1, 7 and 1000 share this text.
 */
internal const val FOLD_IDENTITIES_SQL = """
    SELECT lower(t.e ->> 'b'), lower(t.e ->> 'i')
      FROM jsonb_array_elements(CAST(? AS jsonb)) WITH ORDINALITY AS t(e, n)
     ORDER BY t.n
"""

/** The statement text and its one bound argument for [refs]; the text never depends on [refs]. The grammar keeps NUL out of an identity. */
internal fun foldIdentitiesStatement(refs: List<ConformanceEntityRef>): Pair<String, List<Pair<IColumnType<*>, Any?>>> {
    val json = JsonArray(refs.map { buildJsonObject { put("b", it.blueprint); put("i", it.identifier) } }).toString()
    return FOLD_IDENTITIES_SQL.trimIndent() to listOf<Pair<IColumnType<*>, Any?>>(TextColumnType() to json)
}

/**
 * The identity keys of [refs], folded by the DATABASE's `lower(...)` in one statement and answered in the same order. THE RULE: an
 * identity key is folded by PostgreSQL `lower()` everywhere (this insert, the sync and the V55 backfill compare with it), never by
 * Kotlin's `lowercase()`, which differs for non-ASCII (a Greek final sigma, a dotted capital I) — so what is stored and what is compared
 * can never disagree. The waivers' identity keys and the overrides' duplicate judgment follow it ([requireDistinctEntities]).
 */
internal suspend fun foldIdentities(refs: List<ConformanceEntityRef>): List<Pair<String, String>> {
    if (refs.isEmpty()) return emptyList()
    val (sql, args) = foldIdentitiesStatement(refs)
    return TransactionManager.current()
        .exec(sql, args, StatementType.SELECT) { row ->
            checkNotNull(row.get(0, String::class.java)) to checkNotNull(row.get(1, String::class.java))
        }?.toList().orEmpty().filterNotNull()
}

/**
 * "No entity twice" for a list of identities (an override list, a waiver set), judged by the database's folding: two spellings that
 * `lower()` folds together are ONE entity, a `400` with [message] — and never the primary key's or the unique index's `409`. Returns the
 * folded keys, in order, for the caller's insert. Runs inside the caller's transaction.
 */
internal suspend fun requireDistinctEntities(refs: List<ConformanceEntityRef>, message: String): List<Pair<String, String>> {
    val keys = foldIdentities(refs)
    if (keys.size != keys.toSet().size) throw BadRequestException(message)
    return keys
}

/**
 * Replaces the rule's `conformance_overrides` rows with [overrides] (delete, then one multi-row insert of at most 200). Runs inside the
 * push's locked transaction. [keys] are the identities folded by the database BEFORE the lock ([requireDistinctEntities], which refused
 * two spellings that `lower()` folds together), so the insert's `ON CONFLICT DO NOTHING` is only a guard and a push never fails on the
 * primary key.
 */
internal suspend fun replaceOverrides(ruleId: UInt, overrides: List<ConformanceOverride>, keys: List<Pair<String, String>>) {
    val table = ConformanceService.Overrides
    table.deleteWhere { table.ruleId eq ruleId }
    val rows = overrides.zip(keys) { override, (blueprintKey, identifierKey) ->
        OverrideRow(
            blueprintKey = blueprintKey,
            identifierKey = identifierKey,
            mode = override.mode,
            checkId = override.automated?.checkId,
            freshnessDays = override.automated?.freshnessDays,
            cadenceDays = override.manual?.cadenceDays,
        )
    }
    table.insertRowsIgnoringConflicts(rows) { row ->
        this[table.ruleId] = ruleId
        this[table.blueprintKey] = row.blueprintKey
        this[table.identifierKey] = row.identifierKey
        this[table.mode] = row.mode.name
        this[table.checkId] = row.checkId
        this[table.freshnessDays] = row.freshnessDays
        this[table.cadenceDays] = row.cadenceDays
    }
}

/**
 * The one SELECT that decides the enforcement in force of every OPEN record of a rule (and V55's backfill, written out verbatim there):
 * the override naming the entity (`lower(...)` of the blueprint and the entity identifier against the stored keys) replaces the rule's mode
 * AND its mode's own block; `complyBy` is never replaced. `?` is the rule id.
 */
private const val ENFORCEMENT_IN_FORCE = """
    SELECT r2.id,
           COALESCE(o.mode, u.mode) AS mode,
           CASE WHEN o.rule_id IS NULL THEN u.check_id       ELSE o.check_id       END AS check_id,
           CASE WHEN o.rule_id IS NULL THEN u.freshness_days ELSE o.freshness_days END AS freshness_days,
           CASE WHEN o.rule_id IS NULL THEN u.cadence_days   ELSE o.cadence_days   END AS cadence_days,
           (o.rule_id IS NOT NULL) AS overridden
      FROM conformance_records r2
      JOIN conformance_rules u ON u.id = r2.rule_id
      JOIN entities e ON e.id = r2.entity_id
      JOIN blueprints b ON b.id = e.blueprint_id
      LEFT JOIN conformance_overrides o
             ON o.rule_id = u.id AND o.blueprint_key = lower(b.identifier) AND o.identifier_key = lower(e.identifier)
     WHERE r2.left_at IS NULL AND r2.rule_id = ?
"""

/** The record-sync statement: only rows whose enforcement differs are written; a record whose MODE changes loses its pending re-check. */
internal const val SYNC_RECORD_ENFORCEMENT_SQL = """
    UPDATE conformance_records r
       SET mode = x.mode, check_id = x.check_id, freshness_days = x.freshness_days,
           cadence_days = x.cadence_days, overridden = x.overridden,
           recheck_requested_at = CASE WHEN r.mode IS DISTINCT FROM x.mode THEN NULL ELSE r.recheck_requested_at END
      FROM ($ENFORCEMENT_IN_FORCE) x
     WHERE r.id = x.id
       AND (r.mode, r.check_id, r.freshness_days, r.cadence_days, r.overridden)
           IS DISTINCT FROM (x.mode, x.check_id, x.freshness_days, x.cadence_days, x.overridden)
"""

/**
 * Brings every OPEN record of [ruleId] to the enforcement in force (the rule's own, or its override's), in ONE statement, from the rule
 * row and the override rows as they stand in the caller's transaction. Idempotent: a record already right is not written. A record whose
 * mode changes loses its pending re-check request (a request belongs to the AUTOMATED mode it was made under). A closed record is never
 * touched. Runs inside the caller's `lockingTransaction(LOCK_CONFORMANCE_RULES)`, never a transaction of its own.
 */
internal suspend fun syncRecordEnforcement(ruleId: UInt) {
    val args: List<Pair<IColumnType<*>, Any?>> = listOf(IntegerColumnType() to ruleId.toInt())
    TransactionManager.current().exec(SYNC_RECORD_ENFORCEMENT_SQL.trimIndent(), args)
}
