package ch.nokillswit.entities

import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.infra.fetch.SourceColumns
import ch.nokillswit.infra.fetch.SourceWrite
import ch.nokillswit.infra.fetch.requireExpectedSourceUrl
import ch.nokillswit.infra.fetch.resolveSourceColumns
import ch.nokillswit.infra.fetch.sourceLocationKey
import io.ktor.server.plugins.BadRequestException
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

/**
 * Source references & HTTP re-sync (2.9.0, V37) — the `catalog/CatalogFileService.kt`
 * `syncFromRepo`/`syncState` twin, one level down. Declared as `EntityService` EXTENSION
 * functions (the `entities/EntityFilter.kt` `entityPageRowsWithRevision` idiom) purely to keep
 * `EntityService.kt` under the repo's `LargeClass` threshold (`config/detekt/detekt.yml`);
 * `writeTransaction`/`applyUpdate` widened to `internal` so this file can reach them.
 */

private typealias EntityRows = EntityService.Entities

/**
 * `POST …/entities/{id}/sync`: overwrites the stored document with the submitted [request] —
 * the remote copy the client fetched and parsed client-side — under the SAME strict rules as
 * `EntityService.update` (no waiver exists for entities, unlike the catalog's repo sync):
 * findings, the blueprint-must-equal-stored 400, and the rename cascade all apply unchanged via
 * `EntityService.applyUpdate`. The cheap row checks (existence, then a source reference) run
 * BEFORE that heavier blueprint/findings work.
 */
internal suspend fun EntityService.syncFromSource(
    id: UInt,
    request: EntityRequest,
    actingUserId: UInt,
    expectedSourceUrl: String? = null,
): EntityUpdateResult = writeTransaction {
    val row = EntityRows.selectAll().where { (EntityRows.id eq id) and active() }.singleOrNull()
        ?: return@writeTransaction EntityUpdateResult(0, emptyList(), null)
    val currentSourceUrl = row[EntityRows.sourceUrl]
    requireExpectedSourceUrl(expectedSourceUrl, currentSourceUrl)
    val sourceUrl = currentSourceUrl
        ?: throw BadRequestException("This entity has no source reference — set one before syncing")
    applyUpdate(id, row, request, actingUserId, EntityWriteIntent.SyncFromSource(sourceUrl))
}

/** The sync state of one active entity (null = no such entity — the route's 404). Plain read, not audited. */
internal suspend fun EntityService.syncState(id: UInt): EntitySyncStateResponse? = suspendTransaction(database) {
    EntityRows.select(EntityRows.sourceUrl, EntityRows.lastSyncedAt, EntityRows.syncedContent)
        .where { (EntityRows.id eq id) and active() }
        .toList()
        .singleOrNull()
        ?.let { row ->
            val sourceUrl = row[EntityRows.sourceUrl]
            EntitySyncStateResponse(
                sourceUrl = sourceUrl,
                lastSyncedAt = row[EntityRows.lastSyncedAt],
                syncedDocument = row[EntityRows.syncedContent]?.let { blueprintJson.decodeFromString<EntityRequest>(it) },
                sourceKey = sourceUrl?.let(::sourceLocationKey),
                sourceEntityCount = sourceUrl?.let { url ->
                    // At least this entity: one deleted between the two reads still answers the state that was read.
                    EntityRows.selectAll().where { (EntityRows.sourceUrl eq url) and active() }.count().coerceAtLeast(1)
                },
            )
        }
}

/**
 * The write half of `EntityService.applyUpdate`, sharing ONE [now] with the caller so an
 * ordinary update's `updatedAt` and a sync's `lastSyncedAt` stamp identically (D2,
 * `.claude/docs/persistence.md` "V37"). [row] is the row already loaded by the caller — its
 * CURRENT source columns decide the [SourceWrite.FromRequest] reset rule. [request] carries the
 * FINAL values to persist, i.e. after any rename rewriting. Returns the source columns the row now
 * holds (the history diff's `sourceUrl` side), or null when no active row matched. [reviewedBy] (2.72.0, V65) is the acting user
 * when the write counts as a review ([resetsReview]): the same UPDATE then also stamps `last_reviewed_at`/`last_reviewed_by`; null
 * leaves both columns as stored.
 */
internal suspend fun EntityService.replaceRow(
    id: UInt,
    row: ResultRow,
    request: EntityRequest,
    source: SourceWrite,
    now: Long,
    reviewedBy: UInt? = null,
): SourceColumns? {
    val current = SourceColumns(row[EntityRows.sourceUrl], row[EntityRows.lastSyncedAt], row[EntityRows.syncedContent])
    val resolved = resolveSourceColumns(source, request.sourceUrl, current, now) {
        baselineJson(request, EntityDocument(request.properties, request.relations))
    }
    val affected = EntityRows.update({ (EntityRows.id eq id) and active() }) {
        it[identifier] = request.identifier
        it[title] = request.title
        it[icon] = request.icon
        it[EntityRows.team] = request.team?.let { t -> blueprintJson.encodeToString(t) }
        it[EntityRows.document] = blueprintJson.encodeToString(EntityDocument(request.properties, request.relations))
        it[updatedAt] = now
        it[EntityRows.sourceUrl] = resolved.sourceUrl
        it[EntityRows.lastSyncedAt] = resolved.lastSyncedAt
        it[EntityRows.syncedContent] = resolved.syncedContent
        if (reviewedBy != null) {
            it[lastReviewedAt] = now
            it[lastReviewedBy] = reviewedBy
        }
    }
    return if (affected == 0) null else resolved
}

/**
 * The sync baseline: the request-shaped document (blueprint/identifier/title/icon/team plus
 * the ALREADY-FILTERED `document.properties`/`relations`) with `sourceUrl` absent — the
 * DB-vs-remote comparison the sync modal renders, never the envelope reference itself. `internal`
 * (not `private`) since `EntityService.insertRow` (`EntityService.kt`) uses it too.
 */
internal fun baselineJson(request: EntityRequest, document: EntityDocument): String = blueprintJson.encodeToString(
    EntityRequest(
        blueprint = request.blueprint,
        identifier = request.identifier,
        title = request.title,
        icon = request.icon,
        team = request.team,
        properties = document.properties,
        relations = document.relations,
    ),
)

/**
 * Whether two request-shaped documents are the SAME document for the source sync (2.65.0; the planner's L/B/R comparison and the
 * under-lock "unchanged" check of [EntityWriteKind.SYNC_KEPT_LOCAL] / [EntityWriteKind.UNLINK] share it): blueprint, identifier, title,
 * icon, `team`, `properties` and `relations` — never `sourceUrl`, which is row state. An absent member and an explicit `null` are the same,
 * at any depth of an object (the server drops a top-level `null` on store; a baseline and a remote document may still carry a nested
 * one), and key order never matters (a JSON object is a map). An array is compared in order and number literals as written, so `1` and
 * `1.0` are two values. Identifier spelling is exact: a caller that matched the two by the database's case folding passes the stored
 * spelling on both sides.
 */
internal fun sameSyncDocument(a: EntityRequest, b: EntityRequest): Boolean =
    a.blueprint == b.blueprint && a.identifier == b.identifier && a.title == b.title && a.icon == b.icon &&
        a.team?.withoutNullMembers().takeUnless { it is JsonNull } == b.team?.withoutNullMembers().takeUnless { it is JsonNull } &&
        a.properties.withoutNullMembers() == b.properties.withoutNullMembers() &&
        a.relations.withoutNullMembers() == b.relations.withoutNullMembers()

private fun JsonElement.withoutNullMembers(): JsonElement = when (this) {
    is JsonObject -> JsonObject(filterValues { it !is JsonNull }.mapValues { (_, value) -> value.withoutNullMembers() })
    is JsonArray -> JsonArray(map { it.withoutNullMembers() })
    else -> this
}

/**
 * The under-lock half of the two document-untouched write kinds ([EntityWriteKind.leavesDocumentUntouched]): refuses (`400`,
 * a per-row INVALID) a [request] that is not exactly the [stored] row, so neither kind can ever change a document, whatever its
 * caller sends — the strictness exception of [UndeclaredClear.requirePureClear], narrowed to "nothing at all".
 */
internal fun requireUnchangedDocument(stored: EntityEventState, request: EntityRequest) {
    val storedRequest = EntityRequest(
        request.blueprint, stored.identifier, stored.title, stored.icon, stored.team, stored.document.properties, stored.document.relations,
    )
    if (!sameSyncDocument(storedRequest, request)) {
        throw BadRequestException("keeping the Toadie version or unlinking an entity may change nothing in its document")
    }
}
