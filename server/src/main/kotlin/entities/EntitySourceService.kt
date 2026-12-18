package ch.nokillswit.entities

import ch.nokillswit.entities.EntityService.Entities
import ch.nokillswit.infra.db.containsNormalized
import ch.nokillswit.infra.fetch.parseSourceReference
import ch.nokillswit.infra.fetch.sourceLocationKey
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.applyPaging
import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.longLiteral
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

val EntitySourceServiceKey = AttributeKey<EntitySourceService>("EntitySourceService")

/** The sort fields `GET /api/v1/entity-sources` offers; `id` (the always-appended tiebreaker) maps to the URL, unique per row. */
internal val ENTITY_SOURCE_SORT_FIELDS: Set<String> = setOf("sourceUrl", "entityCount", "lastSyncedAt")

/**
 * The read side of the Source locations page (2.63.0): the active entities grouped by `source_url`. A READ of the entities'
 * envelope columns only — no write, no history, no audit, no migration; the table is the entities' own, so a location exists
 * exactly as long as one active entity carries its address. The grouped aggregate selects no content column (never `document`,
 * `team` or `synced_content`), so it reserves nothing in the read ledger (`.claude/docs/security.md` "Whole-workspace content
 * reads are admitted through the one read ledger", the scalar-projection exception).
 */
class EntitySourceService(private val database: R2dbcDatabase) {

    private val entityCount = Entities.id.count()
    private val newestSync = Entities.lastSyncedAt.max()

    // NULLIF(last_synced_at, 0) turns "never synced" into NULL, which MIN and COUNT then skip:
    // the oldest REAL stamp and how many entities have one.
    private val syncedStamp = CustomFunction("nullif", LongColumnType(), Entities.lastSyncedAt, longLiteral(0))
    private val oldestSync = CustomFunction("min", LongColumnType(), syncedStamp)
    private val syncedCount = CustomFunction("count", LongColumnType(), syncedStamp)

    private val sortColumns: Map<String, Expression<*>> = mapOf(
        "sourceUrl" to Entities.sourceUrl,
        "entityCount" to entityCount,
        "lastSyncedAt" to newestSync,
        "id" to Entities.sourceUrl,
    )

    private fun linked(): Op<Boolean> = (Entities.markedAsDeleted eq false) and Entities.sourceUrl.isNotNull()

    /**
     * One page of locations; [q] is a case- and accent-insensitive substring of the URL. Count and rows are read on ONE predicate in
     * ONE transaction (the `list` rule, `.claude/docs/list-endpoints.md`).
     */
    suspend fun list(q: String?, paging: PageRequest): EntitySourceListResult = suspendTransaction(database) {
        var predicate = linked()
        q?.let { predicate = predicate and Entities.sourceUrl.containsNormalized(it) }
        val total = grouped(predicate).count()
        val items = grouped(predicate).applyPaging(paging, sortColumns).map { it.toLocation() }.toList()
        EntitySourceListResult(items, total)
    }

    /** The location with [key], or null when no active entity carries an address that hashes to it. */
    suspend fun get(key: String): EntitySourceResponse? = suspendTransaction(database) {
        grouped(linked() and sourceKeyPredicate(key)).map { it.toLocation() }.toList().singleOrNull()
    }

    private fun grouped(predicate: Op<Boolean>) =
        Entities.select(Entities.sourceUrl, entityCount, newestSync, oldestSync, syncedCount)
            .where { predicate }
            .groupBy(Entities.sourceUrl)

    private fun ResultRow.toLocation(): EntitySourceResponse {
        val url = checkNotNull(this[Entities.sourceUrl]) { "a linked row always carries its source URL" }
        val total = this[entityCount]
        return EntitySourceResponse(
            key = sourceLocationKey(url),
            sourceUrl = url,
            entityCount = total,
            lastSyncedAt = this[newestSync] ?: 0L,
            oldestSyncedAt = getOrNull(oldestSync) ?: 0L,
            neverSyncedCount = total - (getOrNull(syncedCount) ?: 0L),
            reference = parseSourceReference(url).toResponse(),
        )
    }
}
