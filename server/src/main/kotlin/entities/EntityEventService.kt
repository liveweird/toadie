package ch.nokillswit.entities

import ch.nokillswit.infra.db.DEFAULT_HISTORY_ENTRIES_KEPT
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.EventLogTable
import ch.nokillswit.infra.db.decodeParams
import ch.nokillswit.infra.db.encodeParams
import ch.nokillswit.infra.paging.PageRequest
import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

val EntityEventServiceKey = AttributeKey<EntityEventService>("EntityEventService")

/** One page of an entity's history plus the pre-pagination total (the list-endpoint envelope). */
data class EntityEventListResult(
    val items: List<EntityEventResponse>,
    val total: Long,
)

/**
 * The entity's audit trail — a thin wrapper over the shared [EventLog] mechanics
 * (`infra/db/EventLog.kt`), the `catalog/CatalogFileEventService.kt` twin; only the typed DTO
 * mapping lives here. Entity writes append through [recordInTransaction], so each event commits
 * or rolls back with its owning write (`.claude/docs/persistence.md` "Entity mutations and
 * product history"). Only the newest [kept] entries of an entity stay (`history.kept`, `HISTORY_ENTRIES_KEPT`, 2.88.0): each write
 * trims its own entity in the same transaction, never the `CREATED` entry and never an entry a stored version points to
 * (`entity_versions.event_id` is `ON DELETE SET NULL`, a trim would silently unlink it). [redact] is the only thing that updates a
 * row: it removes the recorded values of an entry, never the entry.
 */
class EntityEventService(private val database: R2dbcDatabase, kept: Int = DEFAULT_HISTORY_ENTRIES_KEPT) {

    object EntityEvents : EventLogTable("entity_events", "entity_id", EntityService.Entities) {
        /** Feature-named alias for direct DSL use (the same Column instance). */
        val entityId get() = ownerId
    }

    private val log = EventLog(
        database, EntityEvents, createdType = EntityEventType.CREATED.name, kept = kept,
        // An index probe (pk_entity_versions or V67's idx_entity_versions_event): never a read of the whole versions table.
        keepWhen = "NOT EXISTS (SELECT 1 FROM entity_versions v WHERE v.entity_id = ev.entity_id AND v.event_id = ev.id)",
    )

    /** How many of an entity's newest entries stay (`history.kept`). */
    val kept: Int get() = log.kept

    /**
     * The shipped append-and-trim statement (`?`: five event fields, the entity id, the number kept less one): internal so a plan test
     * EXPLAINs exactly its text.
     */
    internal val appendSql: String get() = log.appendSql

    /**
     * Appends one event in the entity write's current transaction and trims the entity's older ones in the same transaction (the
     * entity's write lock serializes both).
     */
    internal suspend fun recordInTransaction(
        entityId: UInt,
        byUserId: UInt,
        descriptor: EntityEventDescriptor,
    ): UInt = log.appendInTransaction(entityId, byUserId, descriptor.type.name, descriptor.params)

    /** The entity's history, newest first (id descending as the same-instant tiebreaker). */
    suspend fun listForEntity(entityId: UInt, paging: PageRequest): EntityEventListResult {
        val page = log.listFor(entityId, paging)
        return EntityEventListResult(
            items = page.items.map {
                EntityEventResponse(
                    id = it.id,
                    entityId = it.ownerId,
                    userId = it.userId,
                    userName = it.userName,
                    userDeleted = it.userDeleted,
                    userServiceAccount = it.userServiceAccount,
                    timestamp = it.timestamp,
                    type = EntityEventType.valueOf(it.type),
                    params = it.params,
                )
            },
            total = page.total,
        )
    }

    /**
     * How many OTHER entries of the entity hold a value for a field this entry names; null when the entity is not active or the entry is
     * not its own.
     */
    suspend fun relatedEventCount(entityId: UInt, eventId: UInt): Int? = suspendTransaction(database) {
        val paths = changedPathsOf(activeEventParams(entityId, eventId) ?: return@suspendTransaction null)
        var related = 0
        forEachRelatedEvent(entityId, eventId, paths) { _, _ -> related++ }
        related
    }

    /**
     * Removes the recorded values of one entry and, with [includeRelated], of every other entry of the SAME entity that holds a value for
     * a field it names — for good, in one transaction. An entry that holds none is left as it is, so a repeat blanks nothing and keeps the
     * first moment. Null as in [relatedEventCount]. The entity, its versions and its review date are not touched.
     */
    internal suspend fun redact(entityId: UInt, eventId: UInt, includeRelated: Boolean): EntityEventRedaction? =
        suspendTransaction(database) {
            // One redaction of an entity at a time (and none beside a write or delete of it): two that overlap would otherwise wait for
            // each other's rows, or overwrite the first moment. Event inserts only share the key, so nothing else waits on this lock.
            EntityService.Entities.select(EntityService.Entities.id)
                .where { (EntityService.Entities.id eq entityId) and (EntityService.Entities.markedAsDeleted eq false) }
                .forUpdate().singleOrNull() ?: return@suspendTransaction null
            val params = activeEventParams(entityId, eventId) ?: return@suspendTransaction null
            val now = System.currentTimeMillis()
            val redacted = mutableListOf<UInt>()
            suspend fun blank(id: UInt, recorded: Map<String, String>) {
                EntityEvents.update({ EntityEvents.id eq id }) { it[EntityEvents.params] = encodeParams(redactParams(recorded, now)) }
                redacted += id
            }
            if (holdsValues(params)) blank(eventId, params)
            if (includeRelated) forEachRelatedEvent(entityId, eventId, changedPathsOf(params), ::blank)
            EntityEventRedaction(redacted, now)
        }

    /** The entry's params, when the entity is active and the entry is its own. */
    private suspend fun activeEventParams(entityId: UInt, eventId: UInt): Map<String, String>? =
        EntityEvents.join(EntityService.Entities, JoinType.INNER, onColumn = EntityEvents.entityId, otherColumn = EntityService.Entities.id)
            .select(EntityEvents.params)
            .where {
                (EntityEvents.id eq eventId) and (EntityEvents.entityId eq entityId) and (EntityService.Entities.markedAsDeleted eq false)
            }
            .singleOrNull()?.let { decodeParams(it[EntityEvents.params]) }

    /** Walks the entity's other entries holding a value for one of [paths], a bounded batch at a time (a history has no size limit). */
    private suspend fun forEachRelatedEvent(
        entityId: UInt,
        eventId: UInt,
        paths: List<String>,
        action: suspend (UInt, Map<String, String>) -> Unit,
    ) {
        if (paths.isEmpty()) return
        var after = 0u
        do {
            val batch = EntityEvents.select(EntityEvents.id, EntityEvents.params)
                .where { (EntityEvents.entityId eq entityId) and (EntityEvents.id greater after) }
                .orderBy(EntityEvents.id)
                .limit(REDACTION_BATCH)
                .map { it[EntityEvents.id].value to decodeParams(it[EntityEvents.params]) }
                .toList()
            batch.forEach { (id, params) -> if (id != eventId && holdsValueFor(params, paths)) action(id, params) }
            after = batch.lastOrNull()?.first ?: after
        } while (batch.size == REDACTION_BATCH)
    }

    private companion object {
        const val REDACTION_BATCH = 200
    }
}
