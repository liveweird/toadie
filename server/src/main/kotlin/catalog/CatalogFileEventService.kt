package ch.nokillswit.catalog

import ch.nokillswit.infra.db.DEFAULT_HISTORY_ENTRIES_KEPT
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.EventLogTable
import ch.nokillswit.infra.paging.PageRequest
import io.ktor.util.AttributeKey
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase

val CatalogFileEventServiceKey = AttributeKey<CatalogFileEventService>("CatalogFileEventService")

/** One page of a file's history plus the pre-pagination total (the list-endpoint envelope). */
data class CatalogFileEventListResult(
    val items: List<CatalogFileEventResponse>,
    val total: Long,
)

/**
 * The catalog file's audit trail — a thin wrapper over the shared [EventLog] mechanics
 * (`infra/db/EventLog.kt`); only the typed DTO mapping lives here. Catalog mutations append
 * through [recordInTransaction], so each event commits or rolls back with its owning write.
 * There is no create endpoint and nothing here updates a row. Only the newest [kept] entries of a file stay (`history.kept`,
 * `HISTORY_ENTRIES_KEPT`, 2.88.0, the entity log's setting): each write trims its own file in the same transaction, never the
 * `CREATED` entry.
 */
class CatalogFileEventService(database: R2dbcDatabase, kept: Int = DEFAULT_HISTORY_ENTRIES_KEPT) {

    object CatalogFileEvents : EventLogTable(
        "catalog_file_events",
        "catalog_file_id",
        CatalogFileService.CatalogFiles,
    ) {
        /** Feature-named alias for direct DSL use (the same Column instance). */
        val catalogFileId get() = ownerId
    }

    private val log = EventLog(database, CatalogFileEvents, createdType = CatalogFileEventType.CREATED.name, kept = kept)

    /** How many of a file's newest entries stay (`history.kept`). */
    val kept: Int get() = log.kept

    /**
     * The shipped append-and-trim statement (`?`: five event fields, the file id, the number kept less one): internal so a plan test
     * EXPLAINs exactly its text.
     */
    internal val appendSql: String get() = log.appendSql

    /** Appends one event in the catalog write's current transaction and trims the file's older ones in the same transaction. */
    internal suspend fun recordInTransaction(
        catalogFileId: UInt,
        byUserId: UInt,
        descriptor: CatalogFileEventDescriptor,
    ): UInt = log.appendInTransaction(catalogFileId, byUserId, descriptor.type.name, descriptor.params)

    /** The file's history, newest first (id descending as the same-instant tiebreaker). */
    suspend fun listForFile(catalogFileId: UInt, paging: PageRequest): CatalogFileEventListResult {
        val page = log.listFor(catalogFileId, paging)
        return CatalogFileEventListResult(
            items = page.items.map {
                CatalogFileEventResponse(
                    id = it.id,
                    catalogFileId = it.ownerId,
                    userId = it.userId,
                    userName = it.userName,
                    timestamp = it.timestamp,
                    type = CatalogFileEventType.valueOf(it.type),
                    params = it.params,
                )
            },
            total = page.total,
        )
    }
}
