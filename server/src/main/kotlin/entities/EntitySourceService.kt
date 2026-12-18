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
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.notExists
import org.jetbrains.exposed.v1.core.longLiteral
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.upsert

val EntitySourceServiceKey = AttributeKey<EntitySourceService>("EntitySourceService")

/** The sort fields `GET /api/v1/entity-sources` offers; `id` (the always-appended tiebreaker) maps to the URL, unique per row. */
internal val ENTITY_SOURCE_SORT_FIELDS: Set<String> = setOf("sourceUrl", "entityCount", "lastSyncedAt")

/**
 * The Source locations page's store (2.63.0 read, 2.64.0 review): the active entities grouped by `source_url`, plus the V63
 * review records. The location list is a READ of the entities' envelope columns only — no history, no migration of its own; a
 * location exists exactly as long as one active entity carries its address. The grouped aggregate selects no content column
 * (never `document`, `team` or `synced_content`), so it reserves nothing in the read ledger (`.claude/docs/security.md`
 * "Whole-workspace content reads are admitted through the one read ledger", the scalar-projection exception). The one write is
 * [review]: an upsert into `entity_sources`, never into an entity — no entity write site is touched.
 */
class EntitySourceService(
    private val database: R2dbcDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /**
     * V63's bookkeeping row of one location, keyed by the lowercase hex SHA-256 of its exact URL. A hard-delete, latest-wins table
     * (`.claude/docs/persistence.md` "V63"): nothing but [review] writes it.
     */
    object EntitySources : Table("entity_sources") {
        val sourceKey = char("source_key", 64)
        val sourceUrl = varchar("source_url", 2048)
        val reviewedAt = long("reviewed_at")
        val reviewedRevision = varchar("reviewed_revision", 64).nullable()
        override val primaryKey = PrimaryKey(sourceKey)
    }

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
        val reviews = reviewsOf(items.map { it.key })
        EntitySourceListResult(items.map { it.copy(reviewedAt = reviews[it.key]?.reviewedAt) }, total)
    }

    /** The location with [key], or null when no active entity carries an address that hashes to it. */
    suspend fun get(key: String): EntitySourceResponse? = getWithReview(key)?.first

    /** [get] with its review record (V63) — the pair the remote-state verdict reads, in one transaction. */
    internal suspend fun getWithReview(key: String): Pair<EntitySourceResponse, SourceReview?>? = suspendTransaction(database) {
        locate(key)
    }

    /**
     * Records the location with [key] as reconciled with its file as it was [readMillisAgo] before now, against the commit
     * [revision] when the caller knows it (V63): an upsert, latest wins. Null when no ACTIVE entity carries an address that
     * hashes to the key — nothing is written for a location that does not exist. The check and the write share one transaction; an
     * entity deleted in the instant between them leaves one orphan row, which nothing reads (the list is derived from the
     * entities' side).
     */
    internal suspend fun review(
        key: String,
        revision: String?,
        readMillisAgo: Long = 0,
    ): EntitySourceResponse? = suspendTransaction(database) {
        val (location, _) = locate(key) ?: return@suspendTransaction null
        val now = clock() - readMillisAgo
        EntitySources.upsert {
            it[sourceKey] = key
            it[sourceUrl] = location.sourceUrl
            it[reviewedAt] = now
            it[reviewedRevision] = revision
        }
        location.copy(reviewedAt = now)
    }

    /**
     * Removes the V63 review record of the location at [sourceUrl] when NO active entity carries it any more (2.65.0: the source sync's
     * unlink, delete and move-away), so a later re-link of the same address never reads "changed" against a review nobody can see. One
     * statement — the `NOT EXISTS` and the delete share a snapshot — so an entity linked in the same instant at worst loses an
     * advisory record (the badge then falls back to the entities' own stamps); never a record a live entity still needs. True when a
     * row was removed.
     */
    internal suspend fun pruneReview(sourceUrl: String): Boolean = suspendTransaction(database) {
        EntitySources.deleteWhere {
            (sourceKey eq sourceLocationKey(sourceUrl)) and
                notExists(Entities.select(Entities.id).where { (Entities.sourceUrl eq sourceUrl) and (Entities.markedAsDeleted eq false) })
        } > 0
    }

    private suspend fun locate(key: String): Pair<EntitySourceResponse, SourceReview?>? {
        val location = grouped(linked() and sourceKeyPredicate(key)).map { it.toLocation() }.toList().singleOrNull() ?: return null
        val review = reviewsOf(listOf(key))[key]
        return location.copy(reviewedAt = review?.reviewedAt) to review
    }

    private suspend fun reviewsOf(keys: List<String>): Map<String, SourceReview> =
        if (keys.isEmpty()) {
            emptyMap()
        } else {
            EntitySources.selectAll().where { EntitySources.sourceKey inList keys }.toList()
                .associate { it[EntitySources.sourceKey] to SourceReview(it[EntitySources.reviewedAt], it[EntitySources.reviewedRevision]) }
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
