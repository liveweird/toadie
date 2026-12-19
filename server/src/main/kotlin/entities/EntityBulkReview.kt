package ch.nokillswit.entities

import io.ktor.server.plugins.BadRequestException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("ch.nokillswit.entities.EntityBulkReview")

/**
 * Bulk "mark as reviewed" (2.73.0, `.claude/docs/port-data-model.md` "Bulk mark as reviewed"): `POST /api/v1/entities/bulk-review`, any
 * authenticated user (the shared-workspace rule). Up to 200 distinct entities of any blueprints — [EntityBulkTarget] and the batch rules
 * ([requireBulkIds]) are the bulk change's — each marked by the ordinary [markReviewed] in its OWN transaction, under the V28 lock,
 * with its own REVIEWED history event (`origin=bulk`, the run's `bulkId`) naming the caller. There is no dry run: the page confirms the
 * count once and reports a result per row. A target carrying `updatedAt` is marked only while the entity still has that stamp, so a
 * changed entity comes back as [EntityBulkReviewStatus.STALE] and is never silently confirmed (a mark itself never moves the stamp).
 */
@Serializable
data class EntityBulkReviewRequest(val entities: List<EntityBulkTarget>)

/** REVIEWED = marked now; STALE = changed since the caller read it or gone, nothing written; ERROR = storage failed, nothing written. */
@Serializable
enum class EntityBulkReviewStatus { REVIEWED, STALE, ERROR }

@Serializable
data class EntityBulkReviewResult(
    val id: UInt,
    val identifier: String? = null,
    val title: String? = null,
    val status: EntityBulkReviewStatus,
    val message: String? = null,
    /** The stored write-version stamp (a mark leaves it as it was); the current one for a STALE row, absent when the entity is gone. */
    val updatedAt: Long? = null,
)

@Serializable
data class EntityBulkReviewResponse(
    /** The run's identifier — also the `bulkId` param of each written row's history event and its audit line. */
    val bulkId: String,
    val results: List<EntityBulkReviewResult>,
)

/** One committed mark, handed to the route's audit callback right after its transaction committed. */
internal class EntityBulkReviewCommit(val id: UInt, val result: EntityReviewMarkResult, val bulkId: String)

/** The request-level rules, checked before any database work: 1..200 distinct ids, no negative stamp. */
internal fun requireBulkReviewShape(request: EntityBulkReviewRequest) {
    requireBulkIds(request.entities.map { it.id })
    if (request.entities.any { (it.updatedAt ?: 0L) < 0 }) throw BadRequestException("updatedAt must not be negative")
}

/**
 * The real run: [onCommitted] fires once per marked row, right after that row's transaction committed (the route audits from it).
 * Rows go one after another in request order; a stale, missing or failed row never stops its neighbours.
 */
internal suspend fun EntityService.bulkReview(
    request: EntityBulkReviewRequest,
    callerId: UInt,
    onCommitted: (EntityBulkReviewCommit) -> Unit,
): EntityBulkReviewResponse {
    requireBulkReviewShape(request)
    val bulkId = UUID.randomUUID().toString()
    return EntityBulkReviewResponse(bulkId, request.entities.map { markBulkRow(it, callerId, bulkId, onCommitted) })
}

// Per-row isolation, the EntityBulkService.kt `writeBulkRow` catch ladder: cancellation propagates, a changed or vanished row is STALE,
// anything else ERROR — one row never fails its siblings.
@Suppress("TooGenericExceptionCaught")
private suspend fun EntityService.markBulkRow(
    target: EntityBulkTarget,
    callerId: UInt,
    bulkId: String,
    onCommitted: (EntityBulkReviewCommit) -> Unit,
): EntityBulkReviewResult {
    var marked: EntityReviewMarkResult? = null
    val outcome = try {
        val result = markReviewed(target.id, callerId, target.updatedAt, bulkId)
        if (result.affected == 0) {
            EntityBulkReviewResult(target.id, status = EntityBulkReviewStatus.STALE, message = NO_LONGER_ACTIVE)
        } else {
            marked = result
            EntityBulkReviewResult(
                target.id, result.identifier, result.title, EntityBulkReviewStatus.REVIEWED, updatedAt = result.updatedAt,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: EntityChangedException) {
        EntityBulkReviewResult(
            target.id, status = EntityBulkReviewStatus.STALE, message = STALE_CHANGED, updatedAt = e.currentUpdatedAt,
        )
    } catch (e: Exception) {
        // The entity id, the run and the exception CLASS only — never the message (it can carry content).
        log.warn("bulk review row failed: entityId={} bulkId={} cause={}", target.id, bulkId, e.javaClass.name)
        EntityBulkReviewResult(target.id, status = EntityBulkReviewStatus.ERROR, message = "Storage failed")
    }
    // Deliberately outside the storage classification above: the mark IS committed, so a failing callback must never turn it into an ERROR.
    marked?.let { onCommitted(EntityBulkReviewCommit(target.id, it, bulkId)) }
    return outcome
}
