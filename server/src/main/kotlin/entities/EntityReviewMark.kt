package ch.nokillswit.entities

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.blueprints.BlueprintService
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update

private typealias ReviewMarkRows = EntityService.Entities

/**
 * `POST /api/v1/entities/{id}/review` body (2.72.0): the `updatedAt` the caller's copy of the entity carries. When it no longer matches
 * the stored one the entity changed since the caller looked at it, and confirming it is still right would be a lie
 * ([EntityChangedException]); absent = unguarded (an integration, a caller with no copy).
 */
@Serializable
data class EntityReviewMarkRequest(val expectedUpdatedAt: Long? = null)

/**
 * The entity changed since the caller read it, so "mark as reviewed" — or, since 2.78.0, restoring a version — is refused (`409`,
 * `urn:toadie:entity-changed`). A
 * [ConflictException] subclass, deliberately NOT [EntityStaleException], which never reaches a route.
 */
class EntityChangedException(
    /** The stored write-version stamp the refusal found (2.73.0; a bulk row reports it so a retry is not stale forever). */
    val currentUpdatedAt: Long? = null,
    message: String = "The entity changed since you opened it. Reload it before marking it as reviewed.",
) : ConflictException(message)

/**
 * [markReviewed]'s outcome: [affected] 0 = no such active entity (the route's 404); the identity names the audit. [title] and
 * [updatedAt] (the stamp a mark leaves untouched) are what a bulk row's result shows.
 */
internal class EntityReviewMarkResult(
    val affected: Int,
    val blueprint: String?,
    val identifier: String?,
    val reviewedAt: Long,
    val title: String? = null,
    val updatedAt: Long? = null,
)

/**
 * "Mark as reviewed" (2.72.0, V65): someone confirmed the entity is still right. The FIFTH write to the `entities` table
 * (`EntityWriteSitesTest`) and the smallest: it stamps `last_reviewed_at`/`last_reviewed_by` and nothing else — never `updated_at`
 * (an open editor, a bulk-change stamp, an import stamp and every source-sync comparison keep working), the document, the sync
 * columns or the source reference. It records one REVIEWED history event and stores NO version (nothing a version holds changed), and
 * it bumps NO ontology revision (no cached read, graph body or query consults the review columns — `persistence.md` "V65") and wakes no
 * conformance reconciler (`EntityService.wroteNothing`). It runs in the ordinary entity write transaction, so it takes the documented
 * lock order and cannot interleave with another write of the entity. [expectedUpdatedAt] is compared with the row UNDER the lock,
 * after the existence check (404 before 409). [bulkId] marks a row of a bulk run in the event.
 */
internal suspend fun EntityService.markReviewed(
    id: UInt,
    actingUserId: UInt,
    expectedUpdatedAt: Long? = null,
    bulkId: String? = null,
): EntityReviewMarkResult = writeTransaction {
    val row = joined().selectAll().where { (ReviewMarkRows.id eq id) and active() }.singleOrNull()
        ?: return@writeTransaction EntityReviewMarkResult(0, null, null, 0L)
    if (expectedUpdatedAt != null && row[ReviewMarkRows.updatedAt] != expectedUpdatedAt) {
        throw EntityChangedException(row[ReviewMarkRows.updatedAt])
    }
    val now = System.currentTimeMillis()
    ReviewMarkRows.update({ (ReviewMarkRows.id eq id) and active() }) {
        it[lastReviewedAt] = now
        it[lastReviewedBy] = actingUserId
    }
    val params = if (bulkId == null) emptyMap() else mapOf("origin" to "bulk", "bulkId" to bulkId)
    eventService.recordInTransaction(id, actingUserId, EntityEventDescriptor(EntityEventType.REVIEWED, params))
    EntityReviewMarkResult(
        1, row[BlueprintService.Blueprints.identifier], row[ReviewMarkRows.identifier], now,
        title = row[ReviewMarkRows.title], updatedAt = row[ReviewMarkRows.updatedAt],
    )
}
