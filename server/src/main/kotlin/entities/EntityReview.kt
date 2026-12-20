package ch.nokillswit.entities

import ch.nokillswit.infra.db.ontologyReadTransaction
import ch.nokillswit.users.UserService
import io.ktor.server.plugins.BadRequestException
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.alias
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.r2dbc.select

/**
 * The entity review process (2.72.0, V65; `.claude/docs/persistence.md` "V65: entity review"): every entity carries WHEN it was last
 * reviewed and BY WHOM, and a status (current / due / overdue) computed from that date and the global thresholds
 * ([EntityReviewPolicyService]) — never stored. This file holds the pure parts: the rule that decides which writes are reviews
 * ([resetsReview]), the status definition (one SQL predicate, [ReviewScope.predicate], used by the list filter and the overlay alike so
 * an icon and a filter can never disagree), the thresholds' bounds and the reviewer's display facts.
 */

private typealias ReviewRows = EntityService.Entities

/** One day of the thresholds: 24 hours on the server clock. */
internal const val REVIEW_DAY_MILLIS = 86_400_000L

/** The upper bound of either threshold, in days (ten years). */
const val MAX_REVIEW_DAYS = 3650

/** An entity's review status: [CURRENT] until it has gone `should` days without a review, [DUE] until `must` days, then [OVERDUE]. */
enum class ReviewStatus { CURRENT, DUE, OVERDUE }

/** The second join of `entities` on `users`: the account that last reviewed the row, beside the creator the first join reads. */
internal val reviewerAlias = UserService.Users.alias("reviewers")

/** The display facts of the last reviewer: the same three an event's actor carries. */
internal class EntityReviewer(val name: String, val deleted: Boolean, val serviceAccount: Boolean)

/** The reviewer of a row read through [EntityService.joined], or null when the row was written without one (a LEFT JOIN with no match). */
internal fun ResultRow.reviewerOf(): EntityReviewer? {
    val name = getOrNull(reviewerAlias[UserService.Users.name]) ?: return null
    return EntityReviewer(
        name,
        this[reviewerAlias[UserService.Users.markedAsDeleted]],
        this[reviewerAlias[UserService.Users.serviceAccount]],
    )
}

/**
 * Whether a write of this kind is a review of the entity it writes — the ONE place the rule lives, an exhaustive `when` so a new
 * [EntityWriteKind] does not compile until it is classified. [changed] is whether HISTORY records a change of the entity itself
 * ([entityChanges] with the source reference left out), so every review has a History entry naming who did it: a no-op PUT, a reorder
 * (of object keys or of a list of scalars, which stores a version and no entry) and a change of the source reference alone are not
 * changes. A create is always a review (it never reaches this function).
 * Not a review: a bulk change of any kind (a field set across many entities is not a look at each), an unlink,
 * and the rename cascade, which has its own write and is never routed here.
 */
internal fun EntityWriteKind.resetsReview(changed: Boolean): Boolean = when (this) {
    EntityWriteKind.EDIT, EntityWriteKind.SYNC, EntityWriteKind.IMPORT, EntityWriteKind.IMPORT_DEFERRED, EntityWriteKind.RESTORE -> changed
    EntityWriteKind.SYNC_KEPT_LOCAL -> true
    EntityWriteKind.BULK, EntityWriteKind.BULK_CLEAR_UNDECLARED, EntityWriteKind.UNLINK -> false
}

/**
 * The `reviewStatus` filter, resolved: the wanted [statuses] and the two cutoffs the route computed from the policy for THIS request.
 * `dueBefore = now - should days` and `overdueBefore = now - must days`, so an entity is OVERDUE when `lastReviewedAt <= overdueBefore`,
 * DUE when `lastReviewedAt <= dueBefore` and it is not overdue, CURRENT otherwise.
 */
data class ReviewScope(val statuses: Set<ReviewStatus>, val dueBefore: Long, val overdueBefore: Long) {
    init {
        require(overdueBefore < dueBefore) { "the overdue cutoff is older than the due one" }
    }
}

/** The status of an entity last reviewed at [lastReviewedAt] against the cutoffs — the pure twin of [ReviewScope.predicate]. */
internal fun reviewStatusOf(lastReviewedAt: Long, dueBefore: Long, overdueBefore: Long): ReviewStatus = when {
    lastReviewedAt <= overdueBefore -> ReviewStatus.OVERDUE
    lastReviewedAt <= dueBefore -> ReviewStatus.DUE
    else -> ReviewStatus.CURRENT
}

/** The SQL predicate of the wanted statuses; null (no restriction) when all three are wanted. */
internal fun ReviewScope.predicate(): Op<Boolean>? {
    if (statuses.containsAll(ReviewStatus.entries)) return null
    val column = ReviewRows.lastReviewedAt
    return statuses.map { status ->
        when (status) {
            ReviewStatus.OVERDUE -> column lessEq overdueBefore
            ReviewStatus.DUE -> (column lessEq dueBefore) and (column greater overdueBefore)
            ReviewStatus.CURRENT -> column greater dueBefore
        }
    }.reduce { a, b -> a or b }
}

/** The thresholds an administrator sets: due after [shouldReviewAfterDays], overdue after [mustReviewAfterDays]. */
@Serializable
data class EntityReviewPolicyRequest(val shouldReviewAfterDays: Int, val mustReviewAfterDays: Int)

/** `GET /api/v1/entity-review-policy`; [updatedAt] is epoch millis, 0 = the shipped defaults, never changed. */
@Serializable
data class EntityReviewPolicyResponse(val shouldReviewAfterDays: Int, val mustReviewAfterDays: Int, val updatedAt: Long)

/** 1 <= should < must <= [MAX_REVIEW_DAYS]; enforced by the service always and by the route too (the database CHECK is the backstop). */
fun validateEntityReviewPolicy(request: EntityReviewPolicyRequest) {
    if (request.shouldReviewAfterDays < 1) throw BadRequestException("shouldReviewAfterDays must be at least 1")
    if (request.mustReviewAfterDays > MAX_REVIEW_DAYS) throw BadRequestException("mustReviewAfterDays must be at most $MAX_REVIEW_DAYS")
    if (request.mustReviewAfterDays <= request.shouldReviewAfterDays) {
        throw BadRequestException("mustReviewAfterDays must be greater than shouldReviewAfterDays")
    }
}

/** The cutoffs of the policy at [now] (epoch millis). */
internal fun EntityReviewPolicyResponse.scope(statuses: Set<ReviewStatus>, now: Long): ReviewScope =
    ReviewScope(statuses, now - shouldReviewAfterDays * REVIEW_DAY_MILLIS, now - mustReviewAfterDays * REVIEW_DAY_MILLIS)

/**
 * `GET /api/v1/entities/review-status`: the ids of the ACTIVE entities that are due and overdue now, nothing else (a current entity is
 * in neither list). A small identity-only overlay for the surfaces that show a status icon beside an entity they already hold.
 * [generatedAt] is the server clock the cutoffs were computed at.
 */
@Serializable
data class EntityReviewStatusResponse(val generatedAt: Long, val due: List<UInt>, val overdue: List<UInt>)

/**
 * The overlay's two id lists under the SAME predicate the list filter uses ([ReviewScope.predicate]), read in one snapshot. Identity
 * only (`.claude/docs/security.md`: no document is read), so no read-ledger reservation: at most [MAX_ENTITIES_TOTAL] ids.
 */
internal suspend fun EntityService.reviewStatusOverlay(policy: EntityReviewPolicyResponse, now: Long): EntityReviewStatusResponse {
    val due = policy.scope(setOf(ReviewStatus.DUE), now)
    val overdue = policy.scope(setOf(ReviewStatus.OVERDUE), now)
    val (dueIds, overdueIds) = ontologyReadTransaction(database) {
        suspend fun ids(scope: ReviewScope): List<UInt> =
            ReviewRows.select(ReviewRows.id).where { active() and checkNotNull(scope.predicate()) }.map { it[ReviewRows.id].value }.toList()
        ids(due) to ids(overdue)
    }
    return EntityReviewStatusResponse(now, dueIds, overdueIds)
}
