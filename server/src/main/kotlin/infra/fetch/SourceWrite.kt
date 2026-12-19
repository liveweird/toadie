package ch.nokillswit.infra.fetch

import io.ktor.server.plugins.BadRequestException

/**
 * The shared write-path policy for a record's `sourceUrl`/`lastSyncedAt`/`synced_content`
 * envelope — one level below `catalog/CatalogFileService.kt`'s own inline handling, common to
 * `entities/EntityService.kt` (2.9.0, V37) and `blueprints/BlueprintService.kt` (2.10.0, V38):
 * [FromRequest] is the ordinary create/PUT posture (the submitted `sourceUrl`, resetting the sync
 * stamp when it differs from the stored one); [Keep] leaves all three columns untouched (an
 * import row replaced without a batch `sourceUrl`, D3); [Synced] is a fetch-backed write (a batch
 * import with a `sourceUrl`, or the record's own `POST …/{id}/sync`) — stamps the reference, the
 * sync timestamp, and the baseline document together. Relocated here (from `entities/Entity.kt`)
 * once a second consumer needed the identical policy, byte-identical, rather than a second copy.
 */
sealed interface SourceWrite {
    data object FromRequest : SourceWrite

    data object Keep : SourceWrite

    data class Synced(val sourceUrl: String) : SourceWrite

    /**
     * An ENTITY write that records a declined remote copy (2.65.0, smart source sync "keep the Toadie version"): the document is left
     * as stored, the reference is left as stored (and must still be [sourceUrl], else [SourceReferenceConflictException]), the
     * `last_synced_at` stamp does NOT move, and the baseline becomes [baseline] — the declined remote document, request-shaped
     * (`entities/EntitySync.kt` `baselineJson`). The same conflict is therefore not asked again, while a LATER remote change is.
     * Never valid for a create, for blueprints or for catalog files ([reviewedIsEntityUpdateOnly]).
     */
    data class Reviewed(val sourceUrl: String, val baseline: String) : SourceWrite
}

/** [SourceWrite.Reviewed] reached a write path it does not exist for — a programming error, never a request outcome. */
internal fun reviewedIsEntityUpdateOnly(): Nothing = error("SourceWrite.Reviewed applies to an entity replace only")

/** The three source-reference columns a write resolves together — one record's [SourceWrite] envelope. */
data class SourceColumns(val sourceUrl: String?, val lastSyncedAt: Long, val syncedContent: String?)

/**
 * A guarded source sync named a reference that is no longer current. Kept separate from
 * identity/unique conflicts so clients can offer reload/retry behavior from a stable RFC 7807
 * type without parsing the human-readable detail or receiving either URL in the response.
 */
internal class SourceReferenceConflictException : RuntimeException(
    "Source reference changed while syncing; reload the record and try again",
)

/**
 * Validates an optional v1-compatible source guard and compares it with the source reference
 * read under the caller's existing write lock. A missing guard preserves legacy behavior.
 */
internal fun requireExpectedSourceUrl(expectedSourceUrl: String?, currentSourceUrl: String?) {
    if (expectedSourceUrl == null) return
    val expected = sanitizedSourceUrl(expectedSourceUrl)
        ?: throw BadRequestException(SOURCE_URL_INVALID_DETAIL)
    if (expected != currentSourceUrl) throw SourceReferenceConflictException()
}

/**
 * The PURE dispatch [SourceWrite] describes, extracted from `entities/EntitySync.kt`'s and
 * `blueprints/BlueprintSync.kt`'s byte-identical `replaceRow` `when (source)` blocks (verified
 * identical when extracted — `.claude/docs/persistence.md` "V37"/"V38"): [SourceWrite.FromRequest]
 * keeps [current]'s stamp/baseline when [requestSourceUrl] is unchanged, else resets both to
 * `0`/`null`; [SourceWrite.Keep] leaves [current] untouched; [SourceWrite.Synced] stamps [now] and
 * invokes [baseline] — the ONLY branch that does, since it is the one write that needs one; [SourceWrite.Reviewed]
 * (entities only, 2.65.0) keeps the reference and the stamp and swaps in its own baseline.
 * `catalog/CatalogFileService.kt`'s own repo sync (`syncFromRepo`) predates this type, always
 * waives, and stays its own inline copy rather than a third consumer; its import-side twin
 * (`update` under `replaceExisting`) uses [Keep]/[Synced] directly as a posture selector
 * and mirrors `syncFromRepo`'s writes for [Synced].
 */
fun resolveSourceColumns(
    source: SourceWrite,
    requestSourceUrl: String?,
    current: SourceColumns,
    now: Long,
    baseline: () -> String,
): SourceColumns = when (source) {
    SourceWrite.FromRequest -> if (requestSourceUrl != current.sourceUrl) {
        SourceColumns(requestSourceUrl, 0L, null)
    } else {
        current
    }
    SourceWrite.Keep -> current
    is SourceWrite.Synced -> SourceColumns(source.sourceUrl, now, baseline())
    // The stamp stays where it was and the declined remote copy becomes the baseline; the guard on the reference is the writer's.
    is SourceWrite.Reviewed -> SourceColumns(current.sourceUrl, current.lastSyncedAt, source.baseline)
}
