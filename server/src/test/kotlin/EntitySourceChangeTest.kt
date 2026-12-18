package ch.nokillswit

import ch.nokillswit.entities.CACHE_MARGIN_MILLIS
import ch.nokillswit.entities.EntitySourceChange
import ch.nokillswit.entities.EntitySourceChangeBasis
import ch.nokillswit.entities.EntitySourceReferenceResponse
import ch.nokillswit.entities.EntitySourceResponse
import ch.nokillswit.entities.SourceReview
import ch.nokillswit.entities.deriveChange
import ch.nokillswit.infra.fetch.SourceProvider
import ch.nokillswit.infra.fetch.SourceRemoteState
import ch.nokillswit.infra.fetch.SourceRemoteStatus
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * "Changed in the repository AFTER the import or sync" (2.64.0), the pure verdict — no Docker. Revision identity first, the date
 * as fallback, `UNKNOWN` when nothing proves either; a single entity's own sync is NOT a review, so it cannot clear the badge.
 */
class EntitySourceChangeTest {
    private val rev1 = "1".repeat(40)
    private val rev2 = "2".repeat(40)

    private fun remote(revision: String? = rev2, committedAt: Long? = 1_000, status: SourceRemoteStatus = SourceRemoteStatus.OK) =
        SourceRemoteState(status, revision, committedAt, checkedAt = 5_000, retryAt = null, calls = 0)

    private fun location(oldest: Long = 100, neverSynced: Long = 0, newest: Long = 500) = EntitySourceResponse(
        key = "k".repeat(64), sourceUrl = "https://github.com/a/b/blob/main/f.json", entityCount = 3, lastSyncedAt = newest,
        oldestSyncedAt = oldest, neverSyncedCount = neverSynced, reference = EntitySourceReferenceResponse(SourceProvider.GITHUB, true),
    )

    private fun verdict(remote: SourceRemoteState, location: EntitySourceResponse, review: SourceReview? = null) =
        deriveChange(remote, location, review)

    @Test
    fun `a recorded revision that differs from the remote's is CHANGED by revision, whatever the dates say`() {
        // The commit's own date (1_000) is OLDER than the review (2_000): a date comparison would call it unchanged.
        assertEquals(
            EntitySourceChange.CHANGED to EntitySourceChangeBasis.REVISION,
            verdict(remote(rev2, committedAt = 1_000), location(), SourceReview(reviewedAt = 2_000, revision = rev1)),
        )
    }

    @Test
    fun `the same revision is UNCHANGED by revision, even when the remote's date is later than the review`() {
        assertEquals(
            EntitySourceChange.UNCHANGED to EntitySourceChangeBasis.REVISION,
            verdict(remote(rev1, committedAt = 9_000), location(), SourceReview(reviewedAt = 2_000, revision = rev1)),
        )
    }

    @Test
    fun `a review without a revision falls back to the commit date against the review time`() {
        val edge = 2_000L
        val reviewedAt = edge + CACHE_MARGIN_MILLIS
        val noRevision = SourceReview(reviewedAt, revision = null)
        assertEquals(
            EntitySourceChange.CHANGED to EntitySourceChangeBasis.DATE,
            verdict(remote(committedAt = 2_001), location(), noRevision),
        )
        assertEquals(
            EntitySourceChange.UNCHANGED to EntitySourceChangeBasis.DATE,
            verdict(remote(committedAt = 2_000), location(), noRevision),
        )
        // A remote that reports no revision is compared by date too, even against a review that has one.
        assertEquals(
            EntitySourceChange.CHANGED to EntitySourceChangeBasis.DATE,
            verdict(remote(revision = null, committedAt = 2_500), location(), SourceReview(reviewedAt, rev1)),
        )
    }

    @Test
    fun `with no review the date is compared with the OLDEST entity sync, never the newest`() {
        // One entity was synced after the file changed (the newest), the others were not (the oldest): still CHANGED.
        val oldest = 100 + CACHE_MARGIN_MILLIS
        assertEquals(
            EntitySourceChange.CHANGED to EntitySourceChangeBasis.DATE,
            verdict(remote(committedAt = 500), location(oldest = oldest, newest = oldest + 800)),
        )
        assertEquals(
            EntitySourceChange.UNCHANGED to EntitySourceChangeBasis.DATE,
            verdict(remote(committedAt = 100), location(oldest = oldest, newest = oldest + 800)),
        )
    }

    @Test
    fun `a never-synced entity with no review to vouch for it is UNKNOWN, and so is a remote with no commit`() {
        assertEquals(EntitySourceChange.UNKNOWN to null, verdict(remote(committedAt = 9_000), location(oldest = 100, neverSynced = 1)))
        assertEquals(EntitySourceChange.UNKNOWN to null, verdict(remote(committedAt = 9_000), location(oldest = 0, neverSynced = 3)))
        assertEquals(EntitySourceChange.UNKNOWN to null, verdict(remote(revision = null, committedAt = null), location()))
        assertEquals(
            EntitySourceChange.UNKNOWN to null,
            verdict(remote(null, null, SourceRemoteStatus.NOT_FOUND), location(), SourceReview(2_000, rev1)),
        )
    }

    @Test
    fun `a review cannot vouch for an entity linked afterwards, but a changed file is still CHANGED`() {
        val review = SourceReview(2_000, rev1)
        assertEquals(EntitySourceChange.UNKNOWN to null, verdict(remote(rev1), location(neverSynced = 1), review))
        assertEquals(
            EntitySourceChange.CHANGED to EntitySourceChangeBasis.REVISION,
            verdict(remote(rev2), location(neverSynced = 1), review),
        )
    }

    @Test
    fun `a failed check that remembers the last good commit still yields a verdict from it`() {
        val limited = remote(rev2, committedAt = 1_000, status = SourceRemoteStatus.RATE_LIMITED)
        assertEquals(
            EntitySourceChange.CHANGED to EntitySourceChangeBasis.REVISION,
            verdict(limited, location(), SourceReview(2_000, rev1)),
        )
    }
}
