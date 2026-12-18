package ch.nokillswit.entities

import ch.nokillswit.infra.importing.ImportMutation
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * The wire shapes of the smart source sync (2.65.0, `.claude/docs/persistence.md` "Source-bound sync"): the check
 * (`POST /api/v1/entity-sources/{key}/sync/check`, `entities/EntitySourceSyncRead.kt`) and the apply
 * (`POST /api/v1/entity-sources/{key}/sync`, `entities/EntitySourceSyncApply.kt`). The check's row is the planner's
 * ([EntitySourceSyncRow], `entities/EntitySourceSyncPlan.kt`).
 */

/** The most documents one check reads — the import's 200 would split a real file; the body cap and the JSON-value cap bound the rest. */
const val MAX_SYNC_CHECK_DOCUMENTS = 2_000

/** The most rows one apply writes: the entity import's batch size. */
const val MAX_SYNC_APPLY_ROWS = 200

/** The referrers a `REFERENCED` row lists — the rest are counted in its message. */
internal const val MAX_SYNC_REFERRERS = 50

@Serializable
data class EntitySourceSyncCheckRequest(val documents: List<JsonObject>)

@Serializable
data class EntitySourceSyncCheckResponse(val rows: List<EntitySourceSyncRow>)

/** What the user decided for one row. */
@Serializable
enum class EntitySourceSyncAction { TAKE_REMOTE, CREATE, KEEP_LOCAL, UNLINK, DELETE }

/**
 * One decision. [document] (TAKE_REMOTE, CREATE, KEEP_LOCAL) is the file's document the user was shown; [id] and [expectedUpdatedAt]
 * name the entity and the write-version the check returned — required for every row that names an existing entity, absent on CREATE.
 */
@Serializable
data class EntitySourceSyncApplyRow(
    val action: EntitySourceSyncAction,
    val document: JsonObject? = null,
    val id: UInt? = null,
    val expectedUpdatedAt: Long? = null,
)

@Serializable
data class EntitySourceSyncApplyRequest(val rows: List<EntitySourceSyncApplyRow>)

@Serializable
enum class EntitySourceSyncResultStatus {
    CREATED, UPDATED, KEPT, UNLINKED, DELETED, UNCHANGED, INVALID, STALE, REFERENCED, CONFLICT, ERROR
}

/** One row's outcome; [index] is the row's position in the request. Never a document. */
@Serializable
data class EntitySourceSyncResult(
    val index: Int,
    val id: UInt? = null,
    val blueprint: String? = null,
    val identifier: String? = null,
    val status: EntitySourceSyncResultStatus,
    val message: String? = null,
    val findings: List<EntityFinding>? = null,
    val referrers: List<String>? = null,
)

@Serializable
data class EntitySourceSyncApplyResponse(val syncId: String, val rows: List<EntitySourceSyncResult>)

/**
 * A committed row of an apply, handed to the route's audit callback right after its transaction committed (never from inside the
 * storage classification — a failing callback must not turn a stored row into an ERROR).
 */
internal sealed interface SyncCommit {
    /** A TAKE_REMOTE or CREATE row, written by the import engine. */
    data class Imported(val mutation: ImportMutation) : SyncCommit

    /** A KEEP_LOCAL or UNLINK row (`entity.updated`). */
    data class Updated(val id: UInt, val blueprint: String, val identifier: String) : SyncCommit

    /** A DELETE row (`entity.deleted`). */
    data class Deleted(val id: UInt, val result: EntityDeleteResult) : SyncCommit
}

/** The apply's answer plus every address whose review record the route should prune when its last entity went. */
internal class SyncApplyOutcome(val response: EntitySourceSyncApplyResponse, val touchedLocations: Set<String>)

/** The check's request-level rule (a plain `400`): the document count. */
internal fun requireSyncCheckShape(request: EntitySourceSyncCheckRequest) {
    if (request.documents.size > MAX_SYNC_CHECK_DOCUMENTS) {
        throw BadRequestException("documents must have at most $MAX_SYNC_CHECK_DOCUMENTS entries")
    }
}

/** The apply's request-level rules (a plain `400`, before anything is read): the row count and each action's required members. */
internal fun requireSyncApplyShape(request: EntitySourceSyncApplyRequest) {
    if (request.rows.isEmpty() || request.rows.size > MAX_SYNC_APPLY_ROWS) {
        throw BadRequestException("rows must have between 1 and $MAX_SYNC_APPLY_ROWS entries")
    }
    request.rows.forEachIndexed { index, row -> requireSyncRow(index, row) }
}

private fun requireSyncRow(index: Int, row: EntitySourceSyncApplyRow) {
    val at = "rows[$index]"
    if (row.action.carriesDocument() && row.document == null) throw BadRequestException("$at.document is required for ${row.action}")
    if (row.action == EntitySourceSyncAction.CREATE) {
        if (row.id != null || row.expectedUpdatedAt != null) {
            throw BadRequestException("$at.id and $at.expectedUpdatedAt must be absent for CREATE")
        }
        return
    }
    if (row.id == null) throw BadRequestException("$at.id is required for ${row.action}")
    val stamp = row.expectedUpdatedAt ?: throw BadRequestException("$at.expectedUpdatedAt is required for ${row.action}")
    if (stamp < 0) throw BadRequestException("$at.expectedUpdatedAt must not be negative")
}

/** TAKE_REMOTE, CREATE and KEEP_LOCAL carry the file's document; UNLINK and DELETE need none. */
internal fun EntitySourceSyncAction.carriesDocument(): Boolean =
    this != EntitySourceSyncAction.UNLINK && this != EntitySourceSyncAction.DELETE
