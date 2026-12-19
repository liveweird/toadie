package ch.nokillswit.entities

import ch.nokillswit.infra.fetch.SourceRemoteState

/** How long GitHub's raw host may keep serving a branch file's previous content (`max-age=300`). */
internal const val CACHE_MARGIN_MILLIS = 5 * 60_000L

/**
 * Whether the remote file changed AFTER its entities were imported or synced (2.64.0, `.claude/docs/port-data-model.md` "Source
 * locations"). PURE; the evidence, strongest first:
 *
 * 1. **Revision.** The location has a [review] recorded against a commit id and the remote reports one: `CHANGED` when they
 *    differ, otherwise `UNCHANGED`. Identity, not a date — a merge commit landing on the branch after the import moves the file's
 *    history by a commit whose own date can still be older than the import, which a date comparison would miss.
 * 2. **Date.** Otherwise the file's last commit date is compared with the review's time, or — with no review at all — with the
 *    OLDEST entity sync stamp (the newest would let one entity's own sync clear the whole file's badge). `CHANGED` when the commit is
 *    later; basis `DATE`, which the SPA words as "by commit date".
 *    The comparison leans [CACHE_MARGIN_MILLIS] towards `CHANGED`: without a commit id the content may have come from the
 *    provider's cache, so a commit made shortly before the import may not have been in it.
 * 3. **Unknown.** An entity that was never synced, with no review to vouch for it, cannot be called up to date or changed; and a
 *    remote with no commit to read says nothing. A review records the file as reconciled, so it never turns `CHANGED` into
 *    `UNKNOWN`, but with a never-synced entity beside it an unchanged file is still only `UNKNOWN` (the review cannot vouch for an
 *    entity linked afterwards).
 *
 * Only a review recorded through `PUT …/review` counts: a single entity's own sync NEVER marks the location reviewed, so after
 * syncing one entity of three the badge keeps asking the question — the revision comparison is unaffected, and the date one is
 * anchored at the oldest stamp.
 */
internal fun deriveChange(
    remote: SourceRemoteState,
    location: EntitySourceResponse,
    review: SourceReview?,
): Pair<EntitySourceChange, EntitySourceChangeBasis?> {
    val unknown = EntitySourceChange.UNKNOWN to null
    val remoteRevision = remote.revision
    val committedAt = remote.committedAt
    val unvouched = location.neverSyncedCount > 0
    val reviewedRevision = review?.revision
    return when {
        remoteRevision != null && reviewedRevision != null -> when {
            remoteRevision != reviewedRevision -> EntitySourceChange.CHANGED to EntitySourceChangeBasis.REVISION
            unvouched -> unknown
            else -> EntitySourceChange.UNCHANGED to EntitySourceChangeBasis.REVISION
        }
        committedAt == null -> unknown
        review != null -> when {
            committedAt > review.reviewedAt - CACHE_MARGIN_MILLIS -> EntitySourceChange.CHANGED to EntitySourceChangeBasis.DATE
            unvouched -> unknown
            else -> EntitySourceChange.UNCHANGED to EntitySourceChangeBasis.DATE
        }
        unvouched || location.oldestSyncedAt == 0L -> unknown
        committedAt > location.oldestSyncedAt - CACHE_MARGIN_MILLIS -> EntitySourceChange.CHANGED to EntitySourceChangeBasis.DATE
        else -> EntitySourceChange.UNCHANGED to EntitySourceChangeBasis.DATE
    }
}

internal fun SourceRemoteState.toResponse(
    location: EntitySourceResponse,
    review: SourceReview?,
): EntitySourceRemoteStateResponse {
    val (change, basis) = deriveChange(this, location, review)
    return EntitySourceRemoteStateResponse(status, committedAt, revision, checkedAt, retryAt, change, basis)
}
