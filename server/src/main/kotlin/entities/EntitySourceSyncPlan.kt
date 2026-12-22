package ch.nokillswit.entities

import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.infra.importing.OntologyImportStatus
import ch.nokillswit.infra.importing.decodeDocument
import ch.nokillswit.infra.importing.rawString
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The pure classification behind the smart sync of one source location (2.65.0, `.claude/docs/persistence.md` "Source-bound sync"): given
 * the documents a remote file holds, the location they came from and what Toadie stores, decide for EVERY document and every linked
 * entity what kind of difference it is and what the user is asked. No database, no I/O, no clock — the service reads the stored side
 * (`entities/EntitySourceService.kt` calls this) and applies the user's choices through the ordinary strict writes.
 *
 * Three documents are compared, all request-shaped ([sameSyncDocument]): L, the STORED entity; B, its BASELINE (`synced_content`, the
 * remote document as of the last sync or the last "keep the Toadie version"); R, the REMOTE document. "Local changed" is decided by
 * CONTENT against the baseline, never by `updatedAt` (every PUT, bulk change and rename cascade moves that stamp). A rename cascade
 * therefore reads as a local change of the referrer — its stored relation now differs from its baseline though nobody edited it — and is
 * classified like any other one (`LOCAL_CHANGED` when the file still says what the baseline says, `CONFLICT` when the file changed it
 * too, `CONVERGED` when the file names the new identifier as well); there is no special rule for it.
 *
 * Validity and apply order come from the import's own planner ([planEntityImport], `replaceExisting = true`, unguarded): the same
 * shape/blueprint/findings/byte-budget verdicts, the same dependency order, so a preview and the write agree. What it adds is the
 * first-match table below ([EntitySourceSyncStatus], first row wins):
 *
 * 1. `AMBIGUOUS` — no `blueprint`, and not exactly ONE entity linked to this location carries that identifier (one fills it in);
 * 2. `INVALID` — shape invalid, unknown blueprint, strict findings under the CURRENT blueprint, or over the workspace budget;
 * 3. `DUPLICATE` — the same blueprint and identifier more than once in the file, on EVERY occurrence (stricter than the import's
 *    first-wins on purpose: a sync overwrites). An occurrence that is itself `INVALID` stays `INVALID`;
 * 4. linked to THIS location: `IN_SYNC` (L = B = R), `REMOTE_CHANGED` (L = B, R differs), `LOCAL_CHANGED` (R = B, L differs),
 *    `CONFLICT` (both differ from B and from each other) or `CONVERGED` (both differ from B, L = R); with no usable baseline
 *    `UNTRACKED_SAME` (L = R) or `UNTRACKED_DIFFERENT`;
 * 5. `NEW` — no active entity has that identity; `UNLINKED` — it has no source; `LINKED_ELSEWHERE` — it is linked to another address;
 * 6. `MISSING` — a linked entity no document names (an entity a broken, ambiguous or duplicated document might name is NOT missing),
 *    or `NOT_YET_IN_FILE` (2.91.0) when it has no usable baseline: it was linked in Toadie and never synced with this file, so the file
 *    did not lose it — it was never there;
 * 7. `STALE` — only if the stored side vanished between the snapshot and the stored read (a check; the apply is the service's).
 *
 * The remote identifier is compared in the STORED spelling (the match is the database's case folding), so a case-only difference is never
 * a change and a take-remote never renames. Number literals are compared as written (`1` is not `1.0`).
 */

/** What one row of a source-sync check says. See [planEntitySourceSync] for the first-match table. */
@Serializable
enum class EntitySourceSyncStatus {
    AMBIGUOUS,
    INVALID,
    DUPLICATE,
    IN_SYNC,
    REMOTE_CHANGED,
    LOCAL_CHANGED,
    CONFLICT,
    CONVERGED,
    UNTRACKED_SAME,
    UNTRACKED_DIFFERENT,
    NEW,
    MISSING,
    NOT_YET_IN_FILE,
    UNLINKED,
    LINKED_ELSEWHERE,
    STALE,
}

/**
 * What a user may decide for a row. [SKIP] writes nothing — it is also what "keep" means where there is nothing to record (a
 * `LOCAL_CHANGED` row's baseline already equals the file, a `MISSING` or `NOT_YET_IN_FILE` row is kept as it is); [KEEP_LOCAL]
 * is the one that RECORDS the declined remote document as the baseline (`CONFLICT`, `UNTRACKED_DIFFERENT`); [TAKE_REMOTE]
 * writes the file's document, baseline and stamp (for `CONVERGED`/`UNTRACKED_SAME` it only records, the document being equal;
 * for `UNLINKED`/`LINKED_ELSEWHERE` it is "overwrite and link/move here"); [DECIDE_LATER] is the undecided default, which an
 * apply never sends.
 */
@Serializable
enum class EntitySourceSyncChoice { TAKE_REMOTE, CREATE, KEEP_LOCAL, UNLINK, DELETE, SKIP, DECIDE_LATER }

/** The choice a row starts on, null when none exists (the row can only be shown). */
fun EntitySourceSyncStatus.defaultChoice(): EntitySourceSyncChoice? = when (this) {
    EntitySourceSyncStatus.AMBIGUOUS,
    EntitySourceSyncStatus.INVALID,
    EntitySourceSyncStatus.DUPLICATE,
    EntitySourceSyncStatus.IN_SYNC,
    EntitySourceSyncStatus.STALE,
    -> null
    EntitySourceSyncStatus.REMOTE_CHANGED,
    EntitySourceSyncStatus.CONVERGED,
    EntitySourceSyncStatus.UNTRACKED_SAME,
    -> EntitySourceSyncChoice.TAKE_REMOTE
    EntitySourceSyncStatus.LOCAL_CHANGED,
    EntitySourceSyncStatus.MISSING,
    EntitySourceSyncStatus.NOT_YET_IN_FILE,
    EntitySourceSyncStatus.UNLINKED,
    EntitySourceSyncStatus.LINKED_ELSEWHERE,
    -> EntitySourceSyncChoice.SKIP
    EntitySourceSyncStatus.CONFLICT,
    EntitySourceSyncStatus.UNTRACKED_DIFFERENT,
    -> EntitySourceSyncChoice.DECIDE_LATER
    EntitySourceSyncStatus.NEW -> EntitySourceSyncChoice.CREATE
}

/** Every choice a row offers, the default first; empty when the row can only be shown. */
fun EntitySourceSyncStatus.choices(): List<EntitySourceSyncChoice> = when (this) {
    EntitySourceSyncStatus.AMBIGUOUS,
    EntitySourceSyncStatus.INVALID,
    EntitySourceSyncStatus.DUPLICATE,
    EntitySourceSyncStatus.IN_SYNC,
    EntitySourceSyncStatus.STALE,
    -> emptyList()
    EntitySourceSyncStatus.REMOTE_CHANGED,
    EntitySourceSyncStatus.CONVERGED,
    EntitySourceSyncStatus.UNTRACKED_SAME,
    -> listOf(EntitySourceSyncChoice.TAKE_REMOTE, EntitySourceSyncChoice.SKIP)
    EntitySourceSyncStatus.LOCAL_CHANGED,
    EntitySourceSyncStatus.UNLINKED,
    EntitySourceSyncStatus.LINKED_ELSEWHERE,
    -> listOf(EntitySourceSyncChoice.SKIP, EntitySourceSyncChoice.TAKE_REMOTE)
    EntitySourceSyncStatus.CONFLICT,
    EntitySourceSyncStatus.UNTRACKED_DIFFERENT,
    -> listOf(EntitySourceSyncChoice.DECIDE_LATER, EntitySourceSyncChoice.KEEP_LOCAL, EntitySourceSyncChoice.TAKE_REMOTE)
    EntitySourceSyncStatus.NEW -> listOf(EntitySourceSyncChoice.CREATE, EntitySourceSyncChoice.SKIP)
    EntitySourceSyncStatus.MISSING,
    EntitySourceSyncStatus.NOT_YET_IN_FILE,
    -> listOf(EntitySourceSyncChoice.SKIP, EntitySourceSyncChoice.UNLINK, EntitySourceSyncChoice.DELETE)
}

/**
 * One active entity as the sync reads it: identity, write-version [updatedAt], reference, the STORED document ([document], request-shaped
 * with its blueprint) and the decoded baseline ([baseline], null = none or unusable — see [decodeSyncBaseline]).
 */
data class SyncStoredEntity(
    val id: UInt,
    val updatedAt: Long,
    val sourceUrl: String?,
    val document: EntityRequest,
    val baseline: EntityRequest?,
)

/**
 * One row of the check — a document of the file ([index] set) or a linked entity no document names (`MISSING` or
 * `NOT_YET_IN_FILE`, [index] null). [order] is
 * the position of a valid document in the apply order (dependencies first; null for a row that is not a valid document); [sameContent]
 * says L = R wherever both exist. Never a document: the client already holds the file.
 */
@Serializable
data class EntitySourceSyncRow(
    val index: Int? = null,
    val id: UInt? = null,
    val blueprint: String? = null,
    val identifier: String? = null,
    val status: EntitySourceSyncStatus,
    val updatedAt: Long? = null,
    val linkedSourceUrl: String? = null,
    val sameContent: Boolean? = null,
    val order: Int? = null,
    val message: String? = null,
    val findings: List<EntityFinding>? = null,
)

/**
 * [rows]: the file's documents in file order, then the unnamed linked entities (blueprint, identifier); [order]: the valid documents'
 * indexes, dependencies first.
 */
data class EntitySourceSyncPlan(val rows: List<EntitySourceSyncRow>, val order: List<Int>)

internal const val SYNC_AMBIGUOUS_MESSAGE =
    "the document has no blueprint, and not exactly one entity linked to this file has this identifier"
internal const val SYNC_DUPLICATE_MESSAGE = "the same blueprint and identifier appear more than once in the file"

/**
 * A stored baseline as the planner compares it: the request-shaped document, or null when there is none or it cannot be read back (a
 * baseline from an older shape is simply "no baseline": the entity is then `UNTRACKED_*`, asked about, never overwritten).
 */
fun decodeSyncBaseline(text: String?): EntityRequest? =
    if (text == null) {
        null
    } else {
        try {
            blueprintJson.decodeFromString<EntityRequest>(text)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

/**
 * Classifies [documents] (the file's entity documents, in file order) against [stored]: every entity linked to [location] (its exact
 * stored `source_url`) plus every entity a document's identity resolves to. [snapshot] is the import's read of the workspace; to match
 * identities by the database's case folding the caller pre-folds every document identifier AND every linked entity's identifier
 * ([EntityService.importSnapshot]'s `requestIdentifiers`) — an identifier nobody folded matches ASCII-case-insensitively or exactly.
 */
fun planEntitySourceSync(
    documents: List<JsonObject>,
    location: String,
    snapshot: EntityImportSnapshot,
    stored: Collection<SyncStoredEntity>,
    workspaceDocumentBytes: Long = MAX_WORKSPACE_DOCUMENT_BYTES,
): EntitySourceSyncPlan {
    val byId = stored.associateBy { it.id }
    val linked = stored.filter { it.sourceUrl == location }
    val claimed = mutableSetOf<UInt>()
    val rows = arrayOfNulls<EntitySourceSyncRow>(documents.size)

    val prepared = mutableMapOf<Int, JsonObject>()
    documents.forEachIndexed { index, document ->
        val filled = resolveBlueprint(document, linked, snapshot)
        if (filled != null) {
            prepared[index] = filled
        } else {
            // The linked entities it might have meant are not "missing from the file": the user has to look at the document.
            linkedMatches(document, linked, snapshot).forEach { claimed += it.id }
            rows[index] = EntitySourceSyncRow(
                index = index, identifier = rawString(document, "identifier"),
                status = EntitySourceSyncStatus.AMBIGUOUS, message = SYNC_AMBIGUOUS_MESSAGE,
            )
        }
    }
    val work = prepared.keys.sorted()
    val duplicates = duplicateIndexes(work.map { it to prepared.getValue(it) }, snapshot)

    // Run one sees every document, to tell an INVALID occurrence of a duplicated identity from a plain duplicate; run two is the real
    // plan over the documents that remain, so a duplicated identity takes no part in anybody's findings, caps or ordering.
    if (duplicates.isNotEmpty()) {
        val full = planEntityImport(work.map { prepared.getValue(it) }, snapshot, true, workspaceDocumentBytes)
        work.forEachIndexed { position, index ->
            if (index !in duplicates) return@forEachIndexed
            val verdict = full.verdicts[position]
            rows[index] = if (verdict is EntityPlanVerdict.Rejected && verdict.row.status == OntologyImportStatus.INVALID) {
                invalidRow(index, verdict.row)
            } else {
                duplicateRow(index, prepared.getValue(index))
            }
        }
    }
    val remaining = work.filterNot { it in duplicates }
    val plan = planEntityImport(remaining.map { prepared.getValue(it) }, snapshot, true, workspaceDocumentBytes)
    val order = plan.order.map { remaining[it] }
    val positions = order.withIndex().associate { it.value to it.index }
    plan.verdicts.forEachIndexed { position, verdict ->
        val index = remaining[position]
        rows[index] = when (verdict) {
            is EntityPlanVerdict.Rejected -> invalidRow(index, verdict.row)
            is EntityPlanVerdict.Store -> classifyStored(index, verdict, location, byId, positions.getValue(index))
        }
    }
    // Every entity a document names, valid or not, is accounted for: only the unnamed linked ones are missing from the file.
    // A broken document whose blueprint does not resolve (a typo) still accounts for the linked entities carrying its identifier.
    prepared.forEach { (index, document) ->
        val named = document.claimedBy(snapshot)
        if (named != null) {
            claimed += named
        } else if (rows[index]?.status == EntitySourceSyncStatus.INVALID) {
            linkedMatches(document, linked, snapshot).forEach { claimed += it.id }
        }
    }
    val missing = linked.filter { it.id !in claimed }
        .sortedWith(compareBy({ it.document.blueprint }, { it.document.identifier }))
        .map { missingRow(it) }
    return EntitySourceSyncPlan(rows.map { it ?: error("source sync document left unclassified") } + missing, order)
}

/** The document with its blueprint, filled in from the ONE linked entity carrying its identifier when it names none; null = ambiguous. */
private fun resolveBlueprint(document: JsonObject, linked: List<SyncStoredEntity>, snapshot: EntityImportSnapshot): JsonObject? {
    val named = document["blueprint"]
    if (named != null && named !is JsonNull) return document
    val matches = linkedMatches(document, linked, snapshot)
    val only = matches.singleOrNull() ?: return null
    return JsonObject(document + ("blueprint" to JsonPrimitive(only.document.blueprint)))
}

private fun linkedMatches(document: JsonObject, linked: List<SyncStoredEntity>, snapshot: EntityImportSnapshot): List<SyncStoredEntity> {
    val identifier = rawString(document, "identifier")?.trim() ?: return emptyList()
    val key = snapshot.identityKey(identifier)
    return linked.filter { snapshot.identityKey(it.document.identifier) == key }
}

/** A document's identity: decoded and sanitized as the import will, else its raw strings; null when it names no blueprint or identifier. */
internal fun identityOf(document: JsonObject): Pair<String, String>? {
    val decoded = decodeDocument<EntityRequest>(document)
    if (decoded != null) {
        try {
            val sanitized = sanitizedEntityRequest(decoded)
            return sanitized.blueprint to sanitized.identifier
        } catch (_: BadRequestException) {
            // fall through to the raw strings
        }
    }
    val blueprint = rawString(document, "blueprint") ?: return null
    return rawString(document, "identifier")?.trim()?.let { blueprint to it }
}

private fun JsonObject.claimedBy(snapshot: EntityImportSnapshot): UInt? = identityOf(this)?.let { (blueprint, identifier) ->
    snapshot.existingId(blueprint, identifier)
}

private fun duplicateIndexes(documents: List<Pair<Int, JsonObject>>, snapshot: EntityImportSnapshot): Set<Int> =
    documents
        .mapNotNull { (index, document) ->
            identityOf(document)?.let { (blueprint, identifier) -> index to (blueprint to snapshot.identityKey(identifier)) }
        }
        .groupBy({ it.second }, { it.first })
        .values.filter { it.size > 1 }.flatten().toSet()

private fun invalidRow(index: Int, row: EntityImportRow) = EntitySourceSyncRow(
    index = index, blueprint = row.blueprint, identifier = row.identifier, status = EntitySourceSyncStatus.INVALID,
    id = row.id, message = row.message, findings = row.findings,
)

private fun duplicateRow(index: Int, document: JsonObject): EntitySourceSyncRow {
    val identity = identityOf(document)
    return EntitySourceSyncRow(
        index = index, blueprint = identity?.first, identifier = identity?.second,
        status = EntitySourceSyncStatus.DUPLICATE, message = SYNC_DUPLICATE_MESSAGE,
    )
}

private fun missingRow(entity: SyncStoredEntity) = EntitySourceSyncRow(
    id = entity.id, blueprint = entity.document.blueprint, identifier = entity.document.identifier,
    status = if (entity.baseline == null) EntitySourceSyncStatus.NOT_YET_IN_FILE else EntitySourceSyncStatus.MISSING,
    updatedAt = entity.updatedAt,
)

/** A valid document: new, linked here, unlinked or linked elsewhere — and, linked here, which of L, B and R moved. */
private fun classifyStored(
    index: Int,
    verdict: EntityPlanVerdict.Store,
    location: String,
    byId: Map<UInt, SyncStoredEntity>,
    order: Int,
): EntitySourceSyncRow {
    val remote = verdict.request
    val existing = verdict.existingId
        ?: return EntitySourceSyncRow(
            index = index, blueprint = remote.blueprint, identifier = remote.identifier, status = EntitySourceSyncStatus.NEW, order = order,
        )
    val entity = byId[existing]
        ?: return EntitySourceSyncRow(
            index = index, id = existing, blueprint = remote.blueprint, identifier = remote.identifier,
            status = EntitySourceSyncStatus.STALE, message = STALE_CHANGED,
        )
    val local = entity.document
    val sameContent = sameSyncDocument(local, remote.copy(identifier = local.identifier))
    val linkedSourceUrl = entity.sourceUrl?.takeIf { it != location }
    val status = when {
        entity.sourceUrl == null -> EntitySourceSyncStatus.UNLINKED
        linkedSourceUrl != null -> EntitySourceSyncStatus.LINKED_ELSEWHERE
        else -> linkedStatus(local, entity.baseline, remote, sameContent)
    }
    return EntitySourceSyncRow(
        index = index, id = entity.id, blueprint = local.blueprint, identifier = local.identifier, status = status,
        updatedAt = entity.updatedAt, linkedSourceUrl = linkedSourceUrl, sameContent = sameContent, order = order,
    )
}

private fun linkedStatus(
    local: EntityRequest,
    baseline: EntityRequest?,
    remote: EntityRequest,
    sameContent: Boolean,
): EntitySourceSyncStatus {
    if (baseline == null) return if (sameContent) EntitySourceSyncStatus.UNTRACKED_SAME else EntitySourceSyncStatus.UNTRACKED_DIFFERENT
    val remoteInStoredSpelling = remote.copy(identifier = local.identifier)
    val localMatchesBaseline = sameSyncDocument(local, baseline)
    val remoteMatchesBaseline = sameSyncDocument(remoteInStoredSpelling, baseline)
    return when {
        localMatchesBaseline && remoteMatchesBaseline -> EntitySourceSyncStatus.IN_SYNC
        localMatchesBaseline -> EntitySourceSyncStatus.REMOTE_CHANGED
        remoteMatchesBaseline -> EntitySourceSyncStatus.LOCAL_CHANGED
        sameContent -> EntitySourceSyncStatus.CONVERGED
        else -> EntitySourceSyncStatus.CONFLICT
    }
}
