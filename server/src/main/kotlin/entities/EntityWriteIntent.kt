package ch.nokillswit.entities

import ch.nokillswit.infra.fetch.SourceWrite

/**
 * What an entity REPLACE ([EntityService.update], `applyUpdate`) is for: one case per kind of write, each carrying exactly what that
 * kind needs and nothing it must not have. It replaced five loose parameters (the source write, the [EntityWriteKind], the bulk run id,
 * the [UndeclaredClear] key and the expected reference) whose illegal combinations were refused by `require`s at run time; a combination
 * that has no case no longer compiles.
 *
 * The values the write machinery reads — what it stamps on the source columns, which history origin and version origin it mints, which
 * findings gate applies, whether the write counts as a review — are DERIVED from the case, so a case names one posture and cannot
 * contradict it: [kind] and [source] are the exact pair each case used to be called with, [bulkId] and [clear] ride only the bulk cases
 * and [expectedSourceUrl] only the unlink.
 *
 * What the type cannot say is about the REQUEST's content, and stays a run-time check: an unlink must clear the reference
 * (`request.sourceUrl == null`, `applyUpdate`).
 */
sealed interface EntityWriteIntent {
    /** The history origin / version origin / review rule / findings posture of the write. */
    val kind: EntityWriteKind

    /** The `source_url` / `last_synced_at` / `synced_content` write policy (`.claude/docs/persistence.md` "V37"). */
    val source: SourceWrite

    /** The bulk run whose one row this write is — rides the history event as a param and nowhere else. */
    val bulkId: String? get() = null

    /** The key a bulk CLEAR of an undeclared field sheds: what confines the lenient findings gate under the write lock. */
    val clear: UndeclaredClear? get() = null

    /** The stored version a restore puts back — rides the history event as a param and nowhere else. */
    val restoredVersion: Int? get() = null

    /** The source location the entity must still be linked to (else `EntityStaleException`), or null = unguarded. */
    val expectedSourceUrl: String? get() = null

    /** The ordinary PUT: the request's own reference decides the source columns ([SourceWrite.FromRequest]). */
    data object Edit : EntityWriteIntent {
        override val kind = EntityWriteKind.EDIT
        override val source: SourceWrite = SourceWrite.FromRequest
    }

    /** The entity's own HTTP re-sync: stamps the sync state against the entity's stored reference, [sourceUrl]. */
    data class SyncFromSource(val sourceUrl: String) : EntityWriteIntent {
        override val kind = EntityWriteKind.SYNC
        override val source: SourceWrite = SourceWrite.Synced(sourceUrl)
    }

    /**
     * Pass one of the batch import (REST import, the conversion import, every MCP write): a batch WITH a [sourceUrl] moves and re-stamps
     * the reference, one without keeps the stored one untouched ([SourceWrite.Keep]).
     */
    data class Import(val sourceUrl: String?) : EntityWriteIntent {
        override val kind = EntityWriteKind.IMPORT
        override val source: SourceWrite = importSource(sourceUrl)
    }

    /** The import's pass two: the references pass one withheld, restored under the same source posture as [Import]. */
    data class ImportDeferred(val sourceUrl: String?) : EntityWriteIntent {
        override val kind = EntityWriteKind.IMPORT_DEFERRED
        override val source: SourceWrite = importSource(sourceUrl)
    }

    /** One row of the bulk change of a single declared field; the source columns stay as stored. */
    data class Bulk(override val bulkId: String) : EntityWriteIntent {
        override val kind = EntityWriteKind.BULK
        override val source: SourceWrite = SourceWrite.Keep
    }

    /** One row of the bulk CLEAR of a key the blueprint no longer declares ([clear]); the source columns stay as stored. */
    data class BulkClear(override val bulkId: String, override val clear: UndeclaredClear) : EntityWriteIntent {
        override val kind = EntityWriteKind.BULK_CLEAR_UNDECLARED
        override val source: SourceWrite = SourceWrite.Keep
    }

    /**
     * "Keep the Toadie version" of a source sync: the document and the reference stay as stored (the reference must still be
     * [sourceUrl]), and [baseline] — the declined remote document — becomes the sync baseline ([SourceWrite.Reviewed]).
     */
    data class KeepLocal(val sourceUrl: String, val baseline: String) : EntityWriteIntent {
        override val kind = EntityWriteKind.SYNC_KEPT_LOCAL
        override val source: SourceWrite = SourceWrite.Reviewed(sourceUrl, baseline)
    }

    /**
     * Unlinking an entity from its source: the ordinary reset of the reference over a request that equals the stored row and carries no
     * `sourceUrl`. [location] is the location the entity must still be linked to (the source sync's ownership rule); null = unguarded.
     */
    data class Unlink(val location: String? = null) : EntityWriteIntent {
        override val kind = EntityWriteKind.UNLINK
        override val source: SourceWrite = SourceWrite.FromRequest
        override val expectedSourceUrl: String? get() = location
    }

    /**
     * Restoring the stored version [version] (2.78.0): an ordinary strict replace whose content comes from the version store. A version
     * never holds the source reference, so the source columns stay as stored: a linked entity then shows as changed locally.
     */
    data class RestoreVersion(val version: Int) : EntityWriteIntent {
        override val kind = EntityWriteKind.RESTORE
        override val source: SourceWrite = SourceWrite.Keep
        override val restoredVersion: Int? get() = version
    }
}

private fun importSource(sourceUrl: String?): SourceWrite = sourceUrl?.let { SourceWrite.Synced(it) } ?: SourceWrite.Keep
