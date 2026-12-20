package ch.nokillswit.entities

import ch.nokillswit.infra.paging.PageResponse
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Entity versions (2.70.0, V64; `.claude/docs/persistence.md` "Entity versions"): the whole stored state of an entity as it stood after
 * each write that changed it, kept so two recent states can be compared field by field. History ([EntityEventType]) stays the immutable
 * structural record of WHAT changed; a version is the full copy, bounded to the newest [EntityVersionService.kept] per entity.
 */

/** The default of `ENTITY_VERSIONS_KEPT` / `entityVersions.kept`: the newest this many versions of one entity stay. */
const val DEFAULT_ENTITY_VERSIONS_KEPT = 50

/** The bounds of `entityVersions.kept`: at least two (so "the one before" always exists), at most one page ([MAX_PAGE_SIZE]). */
const val MIN_ENTITY_VERSIONS_KEPT = 2
const val MAX_ENTITY_VERSIONS_KEPT = 100

/** One stored version is admitted through the read ledger at this many times its stored bytes (the `RULE_READ_RATIO` idiom). */
internal const val ENTITY_VERSION_READ_RATIO = ENTITY_FULL_ROW_RATIO

/**
 * How the write that stored a version arrived — the wire vocabulary (a client meeting an unknown value shows it raw). The Kotlin enum
 * is the whitelist for `entity_versions.origin` (no CHECK, the V51 idiom); [BASELINE] is written only by the V64 migration.
 */
@Serializable
enum class EntityVersionOrigin { EDIT, IMPORT, IMPORT_DEFERRED, SYNC, BULK, CASCADE, BASELINE, RESTORE }

/** The origin of the version a write of [this] kind stores. A kept-local review and an unlink change no document, so they store none. */
internal fun EntityWriteKind.versionOrigin(): EntityVersionOrigin = when (this) {
    EntityWriteKind.EDIT, EntityWriteKind.UNLINK -> EntityVersionOrigin.EDIT
    EntityWriteKind.SYNC, EntityWriteKind.SYNC_KEPT_LOCAL -> EntityVersionOrigin.SYNC
    EntityWriteKind.IMPORT -> EntityVersionOrigin.IMPORT
    EntityWriteKind.IMPORT_DEFERRED -> EntityVersionOrigin.IMPORT_DEFERRED
    EntityWriteKind.BULK, EntityWriteKind.BULK_CLEAR_UNDECLARED -> EntityVersionOrigin.BULK
    EntityWriteKind.RESTORE -> EntityVersionOrigin.RESTORE
}

/**
 * How many STORED fields [after] changes against [before]: identifier, title, icon, team, and each `properties` / `relations` key.
 * Values compare as JSON values (kotlinx `JsonElement` equality): object key order is irrelevant, array order and a number's spelling
 * are significant, an explicit `null` is not an absent key (the stored text differs). `sourceUrl` is envelope row state and never part
 * of a version, so it is ignored. 0 = nothing a version holds changed: the write stores NO version. This is the single predicate of
 * the "a write makes a version if and only if it changes a stored field" rule and the timeline's `changedFields`, and it costs no
 * statement: it reads the two states the history diff ([entityChanges]) already holds.
 */
internal fun versionChangedFields(before: EntityEventState, after: EntityEventState): Int {
    var count = 0
    if (before.identifier != after.identifier) count++
    if (before.title != after.title) count++
    if (before.icon != after.icon) count++
    if (before.team != after.team) count++
    return count + differingKeys(before.document.properties, after.document.properties) +
        differingKeys(before.document.relations, after.document.relations)
}

private fun differingKeys(before: JsonObject, after: JsonObject): Int = (before.keys + after.keys).count { before[it] != after[it] }

/**
 * One stored version without its content — the timeline row. The four `user*` members are present together or all absent
 * ([EntityVersionOrigin.BASELINE]); unset optionals are ABSENT on the wire, never `null` (`blueprintJson`).
 */
@Serializable
data class EntityVersionSummary(
    val version: Int,
    /** Epoch milliseconds of the write that stored the version (the V64 instant for BASELINE). Server-managed. */
    val createdAt: Long,
    val origin: EntityVersionOrigin,
    /** How many stored fields the write changed; absent for a first recorded state (a creation, or BASELINE). */
    val changedFields: Int? = null,
    /** The History entry of the same write; absent for BASELINE and for a change History does not list. */
    val eventId: UInt? = null,
    val userId: UInt? = null,
    val userName: String? = null,
    val userDeleted: Boolean? = null,
    val userServiceAccount: Boolean? = null,
    /**
     * 2.71.0, only for `?field=`: the version stores a value for the field ([EntityVersionField]); an explicit JSON `null` counts.
     * Absent when the version is [fieldUnreadable].
     */
    val fieldPresent: Boolean? = null,
    /**
     * 2.71.0, only for `?field=`: the value differs from the nearest older STORED version's; false on the oldest. Absent (unknown) on an
     * [fieldUnreadable] version and on the version after it.
     */
    val fieldChanged: Boolean? = null,
    /** 2.71.0, only for `?field=`: the stored value, when it is at most [FIELD_VALUE_MAX_CHARS] characters of JSON text. */
    val fieldValue: JsonElement? = null,
    /** 2.71.0: true (never false) when the value was withheld for being over [FIELD_VALUE_MAX_CHARS] characters. */
    val fieldValueOmitted: Boolean? = null,
    /** 2.71.0: true (never false) when the database cannot read the version's stored document as JSON: nothing is claimed about it. */
    val fieldUnreadable: Boolean? = null,
)

/**
 * One stored version with its content: the summary's members REPEATED (the contract does not compose with `allOf`) plus the copied
 * columns. [properties] holds the STORED properties only, never a computed value.
 */
@Serializable
data class EntityVersionResponse(
    val version: Int,
    val createdAt: Long,
    val origin: EntityVersionOrigin,
    val changedFields: Int? = null,
    val eventId: UInt? = null,
    val userId: UInt? = null,
    val userName: String? = null,
    val userDeleted: Boolean? = null,
    val userServiceAccount: Boolean? = null,
    val identifier: String,
    val title: String,
    val icon: String? = null,
    /** The stored team exactly as stored (a string or an array of strings); absent when none was stored. */
    val team: JsonElement? = null,
    val properties: JsonObject,
    val relations: JsonObject,
)

typealias EntityVersionPageResponse = PageResponse<EntityVersionSummary>

/** One page of an entity's versions plus the pre-pagination total (the list-endpoint envelope). */
data class EntityVersionListResult(val items: List<EntityVersionSummary>, val total: Long)

/** What [EntityVersionService.delete] did; the route maps it to 204 / 404 / 409 and audits [Deleted] with the entity's identity. */
sealed interface EntityVersionDeleteOutcome {
    /** The entity or the version is not (or no longer) there: the `404` — also the answer to a repeated delete. */
    data object NotFound : EntityVersionDeleteOutcome

    /** The version is the entity's newest, which equals its stored row: refused with `409`. */
    data object Newest : EntityVersionDeleteOutcome

    class Deleted(val blueprint: String, val identifier: String) : EntityVersionDeleteOutcome
}
