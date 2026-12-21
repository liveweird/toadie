package ch.nokillswit.infra.db

import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.infra.paging.applyPaging
import ch.nokillswit.users.UserService
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * The shared shape of the per-record audit-event tables (`catalog_file_events`, V23, and
 * `entity_events`, V51) — ported from Lettuce, where seven `*_events` tables ride it: an FK to
 * the owning record, the acting user, a creation timestamp, and a STRUCTURED event (kind + JSON
 * params) the SPA localizes. Feature packages declare
 * `object XEvents : EventLogTable("x_events", "x_id", XTable)` and keep their typed
 * create/list wrappers; the mechanics live once here.
 *
 * Two deliberate departures from Lettuce's copy. Its opt-in `commentColumn` hook (an
 * encrypted free-text column on `goal_events`) is left behind: Toadie's events never store
 * document free text — the diff records the FACT that a free-text field changed, never its
 * value (`catalog/CatalogFileEvents.kt`, `entities/EntityEvents.kt`). And [listFor] is PAGED, because a catalog file's
 * event count is large (repo sync alone mints one per run; capped per record since 2.88.0, `history.kept`) and
 * `api-guidelines/API-GUIDELINES.md` admits the unpaged `{items}` wrapper only for an
 * intrinsically tiny set.
 */
abstract class EventLogTable(
    name: String,
    ownerColumn: String,
    ownerTable: IdTable<UInt>,
) : UIntIdTable(name) {
    val ownerId: Column<EntityID<UInt>> = reference(ownerColumn, ownerTable)
    val userId = reference("user_id", UserService.Users)
    val timestamp = long("created_at")
    // Structured event so the SPA can localize it: the kind plus a JSON params map.
    val eventType = varchar("event_type", EVENT_TYPE_LENGTH)
    val params = text("params")
}

private const val EVENT_TYPE_LENGTH = 40

/** The default of `HISTORY_ENTRIES_KEPT` / `history.kept`: the newest this many entries of one record's History stay. */
const val DEFAULT_HISTORY_ENTRIES_KEPT = 200

/**
 * The bounds of `history.kept`, boot-checked and checked again by the services that trim. The floor is deliberately NOT lowered for tests:
 * a test seeds the rows of a window directly (a plain insert into the events table) and lets ONE real write trim them.
 */
const val MIN_HISTORY_ENTRIES_KEPT = 50
const val MAX_HISTORY_ENTRIES_KEPT = 10_000

/** The sortable whitelist every events endpoint declares (an event has nothing else to sort on). */
val EVENT_LOG_SORT_FIELDS: Set<String> = setOf("id", "timestamp")

/**
 * Newest first, with the id tiebreaker DESCENDING too: one mutation mints its events inside a
 * single millisecond, so only the id ordering makes them read as a true reversal of mint order.
 */
val EVENT_LOG_DEFAULT_SORT: List<SortField> =
    listOf(SortField("timestamp", descending = true), SortField("id", descending = true))

/** One raw event row with the acting user resolved — feature wrappers map it to their typed response. */
data class EventLogRow(
    val id: UInt,
    val ownerId: UInt,
    val userId: UInt,
    val userName: String,
    /** The acting account has since been soft-deleted (its name is still the one recorded). */
    val userDeleted: Boolean,
    /** The acting account is an integration client's service account (V41) — an MCP write. */
    val userServiceAccount: Boolean,
    val timestamp: Long,
    val type: String,
    val params: Map<String, String>,
)

/** One page of a record's history plus the pre-pagination total (the list-endpoint envelope). */
data class EventLogPage(val items: List<EventLogRow>, val total: Long)

/**
 * [keepWhen] is an extra SQL condition (over the alias `ev` of the events table) that holds for every row a trim must NOT remove, beyond
 * the owner's [createdType] entries and its newest [kept] ones: the entity log names the entries a stored version points to.
 * Constant text, built once per log, so the append-and-trim is one prepared statement for the life of the process.
 */
class EventLog(
    private val database: R2dbcDatabase,
    private val table: EventLogTable,
    /** The event type that is never trimmed: the record's own creation entry. */
    createdType: String,
    keepWhen: String? = null,
    /** How many of a record's newest entries stay (`history.kept`, [MIN_HISTORY_ENTRIES_KEPT]..[MAX_HISTORY_ENTRIES_KEPT]). */
    val kept: Int = DEFAULT_HISTORY_ENTRIES_KEPT,
) {

    init {
        require(kept in MIN_HISTORY_ENTRIES_KEPT..MAX_HISTORY_ENTRIES_KEPT) {
            "history.kept must be between $MIN_HISTORY_ENTRIES_KEPT and $MAX_HISTORY_ENTRIES_KEPT"
        }
    }

    // ONE constant statement per event: the insert and the trim of the owner's older entries (the shape of RECORD_ENTITY_VERSION_SQL).
    // A data-modifying CTE sees the snapshot from BEFORE the statement, so the DELETE does not see the row just inserted: the new
    // entry is the newest of the window, hence OFFSET `kept - 1` over the OLD rows (`?` 7). The candidates are the owner's old entries
    // beyond that, read backwards through the composite owner index (owner, id) without a sort, minus the creation entry and whatever
    // [keepWhen] protects.
    internal val appendSql = """
        WITH ins AS (
            INSERT INTO ${table.tableName} (${table.ownerId.name}, user_id, created_at, event_type, params)
            VALUES (CAST(? AS integer), CAST(? AS integer), CAST(? AS bigint), CAST(? AS varchar), CAST(? AS text))
            RETURNING id
        ), trimmed AS (
            DELETE FROM ${table.tableName} ev
             USING (SELECT o.id FROM ${table.tableName} o
                     WHERE o.${table.ownerId.name} = CAST(? AS integer)
                     ORDER BY o.id DESC
                    OFFSET CAST(? AS integer)) old
             WHERE ev.id = old.id
               AND ev.event_type <> '$createdType'${keepWhen?.let { "\n               AND $it" }.orEmpty()}
        )
        SELECT id FROM ins
    """.trimIndent()

    // The sanctioned cross-feature table read (see persistence.md): the acting user's display
    // fields must come from the same transaction as the event rows, so the users table is
    // joined directly instead of calling UserService (a second transaction).
    private fun joined() = table.join(
        UserService.Users,
        JoinType.INNER,
        onColumn = table.userId,
        otherColumn = UserService.Users.id,
    )

    private val sortableColumns: Map<String, Column<*>> =
        mapOf("id" to table.id, "timestamp" to table.timestamp)

    /**
     * Inserts an event using the caller's current transaction and, in the same statement, removes the owner's entries beyond the newest
     * [kept] (the new one included): one round trip, under the owner's write lock, so a failed write rolls the trim back with it. Never
     * removes the owner's creation entry nor what `keepWhen` protects. A policy, not a user action: no audit event, no per-trim log line.
     * The timestamp is set here, never taken from a caller. Rows are removed only by this trim (the newest `history.kept` stay) and an
     * event outlives its (soft-deleted) record. They are immutable too, with ONE exception the entity log owns: an administrator's
     * redaction of recorded values (`entities/EntityEventRedaction.kt`).
     */
    internal suspend fun appendInTransaction(
        ownerId: UInt,
        actingUserId: UInt,
        type: String,
        eventParams: Map<String, String>,
    ): UInt {
        val args: List<Pair<IColumnType<*>, Any?>> = listOf(
            IntegerColumnType() to ownerId.toInt(),
            IntegerColumnType() to actingUserId.toInt(),
            LongColumnType() to System.currentTimeMillis(),
            VarCharColumnType(EVENT_TYPE_LENGTH) to type,
            TextColumnType() to encodeParams(eventParams),
            IntegerColumnType() to ownerId.toInt(),
            IntegerColumnType() to kept - 1,
        )
        val minted = TransactionManager.current().exec(appendSql, args, StatementType.SELECT) { row ->
            checkNotNull(row.get(0, Int::class.javaObjectType))
        }?.toList().orEmpty()
        check(minted.size == 1) { "the event of $ownerId was not stored" }
        return checkNotNull(minted.single()).toUInt()
    }

    /** The record's history page with acting user names; count + rows on one predicate, one transaction. */
    suspend fun listFor(ownerId: UInt, paging: PageRequest): EventLogPage = suspendTransaction(database) {
        val total = joined().selectAll().where { table.ownerId eq ownerId }.count()
        val rows = joined().selectAll()
            .where { table.ownerId eq ownerId }
            .applyPaging(paging, sortableColumns)
            .map { row ->
                EventLogRow(
                    id = row[table.id].value,
                    ownerId = ownerId,
                    userId = row[table.userId].value,
                    userName = row[UserService.Users.name],
                    userDeleted = row[UserService.Users.markedAsDeleted],
                    userServiceAccount = row[UserService.Users.serviceAccount],
                    timestamp = row[table.timestamp],
                    type = row[table.eventType],
                    params = decodeParams(row[table.params]),
                )
            }
            .toList()
        EventLogPage(items = rows, total = total)
    }
}
