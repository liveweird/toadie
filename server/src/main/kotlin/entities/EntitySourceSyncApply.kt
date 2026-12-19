package ch.nokillswit.entities

import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.throwReadBudgetHttp
import ch.nokillswit.infra.fetch.SourceReferenceConflictException
import ch.nokillswit.infra.fetch.SourceWrite
import ch.nokillswit.infra.importing.ImportMutation
import ch.nokillswit.infra.importing.ImportMutationKind
import ch.nokillswit.infra.importing.OntologyImportStatus
import ch.nokillswit.infra.importing.decodeDocument
import io.ktor.server.plugins.BadRequestException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("ch.nokillswit.entities.EntitySourceSync")

private const val NOT_LINKED_HERE = "the entity is no longer linked to this file"
private const val SYNC_NO_LONGER_ACTIVE = "the entity no longer exists"
private const val NOT_NAMED_ANYMORE = "the file's document no longer names this entity"
private const val APPEARED_MEANWHILE = "an entity with this identifier exists now"
private const val STORAGE_FAILED = "Storage failed"
private const val DUPLICATE_ROW = "another row of this request names the same entity"
private const val UNDECODABLE = "the document can no longer be read"

/**
 * The apply of the smart source sync (2.65.0, `POST /api/v1/entity-sources/{key}/sync`; `.claude/docs/persistence.md` "Source-bound
 * sync"): the user's decisions for up to 200 rows, written as ordinary entity writes — one transaction, one history event and one audit
 * callback per row, reporting and skipping per row. The shape is the bulk change's (`entities/EntityBulkService.kt`): the stored side
 * is read and planned under one ledger reservation that is released as soon as the plan exists, then a SECOND, smaller hold keeps
 * only the stored documents of the rows that still write (kept and unlinked), booked BEFORE the first write so a refusal answers `429`
 * with nothing stored, and then, in this order:
 *
 * 1. TAKE_REMOTE and CREATE rows — ONE [EntityService.import] with `replaceExisting`, the location as `sourceUrl` and the row's
 *    `expected` write-version (0 for a create), so dependency order, strict findings, the byte budget and the locked write are the
 *    import's own; its "convert again" advice is replaced by the sync's own wording;
 * 2. KEEP_LOCAL ([EntityWriteKind.SYNC_KEPT_LOCAL]) and UNLINK ([EntityWriteKind.UNLINK]) rows, each stamp- and reference-guarded;
 * 3. DELETE rows LAST, retried while a pass makes progress, so a referrer deleted in the same request goes first and what remains
 *    answers `REFERENCED` with its referrers, as `DELETE /api/v1/entities/{id}` does.
 *
 * Ownership is decided under the write lock, never from the plan: UNLINK, DELETE and KEEP_LOCAL carry the location as the expected
 * reference, so an entity moved to another file in the meantime is `STALE`; TAKE_REMOTE re-links by design. A row whose stamp moved
 * writes nothing; a CREATE whose identity appeared meanwhile is `STALE`, never an overwrite. One row's failure never touches its
 * neighbours and an unexpected failure of a later phase never hides what an earlier one committed.
 */
internal suspend fun EntityService.sourceSyncApply(
    location: String,
    request: EntitySourceSyncApplyRequest,
    callerId: UInt,
    syncId: String,
    onCommitted: (SyncCommit) -> Unit,
): SyncApplyOutcome {
    requireSyncApplyShape(request)
    val steps = prepareSyncSteps(location, request.rows)
    val results = arrayOfNulls<EntitySourceSyncResult>(request.rows.size)
    steps.filterIsInstance<SyncStep.Finished>().forEach { results[it.row] = it.result }
    val moved = mutableSetOf<String>()
    holdSyncWriteSet(steps).use {
        runImports(steps.filterIsInstance<SyncStep.Take>(), location, callerId, onCommitted, results, moved)
        steps.filterIsInstance<SyncStep.Keep>().forEach { results[it.row] = keepLocal(it, location, callerId, onCommitted) }
        steps.filterIsInstance<SyncStep.Unlink>().forEach { results[it.row] = unlink(it, location, callerId, onCommitted) }
        runDeletes(steps.filterIsInstance<SyncStep.Remove>(), location, callerId, onCommitted, results)
    }
    val rows = results.mapIndexed { index, result ->
        result ?: EntitySourceSyncResult(index, status = EntitySourceSyncResultStatus.ERROR, message = "The row was not processed")
    }
    return SyncApplyOutcome(EntitySourceSyncApplyResponse(syncId, rows), moved + location)
}

/** One request row after the plan: finished (refused or nothing to write) or a write still to run. */
private sealed interface SyncStep {
    val row: Int

    class Finished(override val row: Int, val result: EntitySourceSyncResult) : SyncStep

    /** A TAKE_REMOTE or CREATE row: [document] is the import's input (blueprint filled, identifier in the STORED spelling). */
    class Take(override val row: Int, val document: JsonObject, val expected: Long, val movedFrom: String?) : SyncStep

    class Keep(override val row: Int, val entity: SyncStoredEntity, val baseline: String, val expected: Long) : SyncStep

    class Unlink(override val row: Int, val entity: SyncStoredEntity, val expected: Long) : SyncStep

    class Remove(override val row: Int, val id: UInt, val blueprint: String, val identifier: String, val expected: Long) : SyncStep
}

/** The stored side read and planned (one released reservation), then every row classified against it. */
private suspend fun EntityService.prepareSyncSteps(location: String, rows: List<EntitySourceSyncApplyRow>): List<SyncStep> {
    val documents = rows.filter { it.action.carriesDocument() }.map { checkNotNull(it.document) { "shape-checked document" } }
    val namedIds = rows.filter { it.action != EntitySourceSyncAction.DELETE }.mapNotNull { it.id }
    val planned = planSourceSync(location, documents, namedIds, allLinked = false)
    return SyncClassifier(location, rows, planned).classify()
}

private class SyncClassifier(
    private val location: String,
    private val rows: List<EntitySourceSyncApplyRow>,
    private val planned: SyncPlanned,
) {
    private val planRowOf: Map<Int, EntitySourceSyncRow> = rows.indices.filter { rows[it].action.carriesDocument() }
        .withIndex().associate { (position, rowIndex) -> rowIndex to planned.plan.rows[position] }

    fun classify(): List<SyncStep> {
        val seen = mutableSetOf<UInt>()
        return rows.mapIndexed { index, row ->
            val id = row.id
            when {
                id != null && !seen.add(id) -> finished(index, EntitySourceSyncResultStatus.CONFLICT, id = id, message = DUPLICATE_ROW)
                row.action == EntitySourceSyncAction.CREATE -> create(index, row, planRowOf.getValue(index))
                row.action == EntitySourceSyncAction.TAKE_REMOTE -> take(index, row, planRowOf.getValue(index))
                row.action == EntitySourceSyncAction.KEEP_LOCAL -> keep(index, row, planRowOf.getValue(index))
                row.action == EntitySourceSyncAction.UNLINK -> unlink(index, row)
                else -> remove(index, row)
            }
        }
    }

    private fun create(index: Int, row: EntitySourceSyncApplyRow, plan: EntitySourceSyncRow): SyncStep =
        refusal(index, plan)
            ?: if (plan.status != EntitySourceSyncStatus.NEW) {
                finishedStale(index, plan.id, APPEARED_MEANWHILE, plan)
            } else {
                SyncStep.Take(index, prepared(row, plan), 0L, null)
            }

    private fun take(index: Int, row: EntitySourceSyncApplyRow, plan: EntitySourceSyncRow): SyncStep {
        refusal(index, plan)?.let { return it }
        val entity = planned.storedById[plan.id]
        return when {
            plan.status == EntitySourceSyncStatus.NEW || plan.id != row.id || entity == null ->
                finishedStale(index, row.id, if (entity == null) SYNC_NO_LONGER_ACTIVE else NOT_NAMED_ANYMORE, plan)
            entity.updatedAt != row.expectedUpdatedAt -> finishedStale(index, row.id, STALE_CHANGED, plan)
            plan.status == EntitySourceSyncStatus.IN_SYNC -> finished(index, EntitySourceSyncResultStatus.UNCHANGED, plan = plan)
            else -> SyncStep.Take(index, prepared(row, plan), entity.updatedAt, entity.sourceUrl?.takeIf { it != location })
        }
    }

    /**
     * The declined document never goes live, so it only has to be readable and name the entity: findings (it may refer to something the
     * user declined too) and the byte budget do not refuse it.
     */
    private fun keep(index: Int, row: EntitySourceSyncApplyRow, plan: EntitySourceSyncRow): SyncStep {
        val declined = planned.storedById[row.id]?.takeIf { plan.status == EntitySourceSyncStatus.INVALID && names(plan, it) }
        if (declined == null) refusal(index, plan)?.let { return it }
        val entity = declined ?: planned.storedById[plan.id]
        return when {
            plan.status == EntitySourceSyncStatus.NEW || (declined == null && plan.id != row.id) || entity == null ->
                finishedStale(index, row.id, if (entity == null) SYNC_NO_LONGER_ACTIVE else NOT_NAMED_ANYMORE, plan)
            entity.sourceUrl != location -> finishedStale(index, row.id, NOT_LINKED_HERE, plan)
            entity.updatedAt != row.expectedUpdatedAt -> finishedStale(index, row.id, STALE_CHANGED, plan)
            // The baseline already says what the file says: there is nothing to record (and no history event to mint).
            plan.status == EntitySourceSyncStatus.IN_SYNC || plan.status == EntitySourceSyncStatus.LOCAL_CHANGED ->
                finished(index, EntitySourceSyncResultStatus.UNCHANGED, plan = plan)
            else -> record(index, row, plan, entity)
        }
    }

    private fun record(index: Int, row: EntitySourceSyncApplyRow, plan: EntitySourceSyncRow, entity: SyncStoredEntity): SyncStep {
        val identity = plan.copy(blueprint = entity.document.blueprint, identifier = entity.document.identifier)
        val baseline = keptBaseline(prepared(row, identity), entity.document)
        val known = entity.baseline
        return when {
            baseline == null ->
                refusal(index, plan) ?: finished(index, EntitySourceSyncResultStatus.INVALID, plan = plan, message = UNDECODABLE)
            known != null && decodeSyncBaseline(baseline)?.let { sameSyncDocument(it, known) } == true ->
                finished(index, EntitySourceSyncResultStatus.UNCHANGED, plan = identity.copy(id = entity.id))
            else -> SyncStep.Keep(index, entity, baseline, entity.updatedAt)
        }
    }

    private fun names(plan: EntitySourceSyncRow, entity: SyncStoredEntity): Boolean {
        val identifier = plan.identifier ?: return false
        val snapshot = planned.read.snapshot
        return plan.blueprint == entity.document.blueprint &&
            snapshot.identityKey(identifier) == snapshot.identityKey(entity.document.identifier)
    }

    /** The entity a row names, when it is still linked to THIS location; null otherwise (the row is then `STALE`). */
    private fun linkedHere(row: EntitySourceSyncApplyRow): SyncStoredEntity? =
        planned.storedById[row.id]?.takeIf { it.sourceUrl == location }

    private fun unlink(index: Int, row: EntitySourceSyncApplyRow): SyncStep {
        val entity = linkedHere(row) ?: return finishedStale(index, row.id, NOT_LINKED_HERE)
        if (entity.updatedAt != row.expectedUpdatedAt) return finishedStale(index, row.id, STALE_CHANGED)
        return SyncStep.Unlink(index, entity, entity.updatedAt)
    }

    private fun remove(index: Int, row: EntitySourceSyncApplyRow): SyncStep {
        val entity = linkedHere(row) ?: return finishedStale(index, row.id, NOT_LINKED_HERE)
        // A stub (identity only) carries no stamp: the guarded delete compares it under the lock.
        val stamped = entity.id !in planned.read.stubs
        if (stamped && entity.updatedAt != row.expectedUpdatedAt) return finishedStale(index, row.id, STALE_CHANGED)
        return SyncStep.Remove(index, entity.id, entity.document.blueprint, entity.document.identifier, checkNotNull(row.expectedUpdatedAt))
    }

    /** A refused document: the plan's own verdict, in the apply's vocabulary. Null = the document is a valid one. */
    private fun refusal(index: Int, plan: EntitySourceSyncRow): SyncStep? = when (plan.status) {
        EntitySourceSyncStatus.INVALID, EntitySourceSyncStatus.AMBIGUOUS ->
            finished(index, EntitySourceSyncResultStatus.INVALID, plan = plan, message = plan.message, findings = plan.findings)
        EntitySourceSyncStatus.DUPLICATE -> finished(index, EntitySourceSyncResultStatus.CONFLICT, plan = plan, message = plan.message)
        EntitySourceSyncStatus.STALE -> finishedStale(index, plan.id, plan.message ?: STALE_CHANGED, plan)
        else -> null
    }

    private fun prepared(row: EntitySourceSyncApplyRow, plan: EntitySourceSyncRow): JsonObject {
        val document = checkNotNull(row.document) { "shape-checked document" }
        return JsonObject(
            document + mapOf(
                "blueprint" to JsonPrimitive(checkNotNull(plan.blueprint)),
                "identifier" to JsonPrimitive(checkNotNull(plan.identifier)),
            ),
        )
    }

    private fun finished(
        index: Int,
        status: EntitySourceSyncResultStatus,
        plan: EntitySourceSyncRow? = null,
        id: UInt? = null,
        message: String? = null,
        findings: List<EntityFinding>? = null,
    ): SyncStep = SyncStep.Finished(
        index,
        EntitySourceSyncResult(
            index, id = plan?.id ?: id, blueprint = plan?.blueprint, identifier = plan?.identifier, status = status,
            message = message, findings = findings,
        ),
    )

    private fun finishedStale(index: Int, id: UInt?, message: String, plan: EntitySourceSyncRow? = null): SyncStep {
        val known = id?.let(planned.storedById::get)
        return SyncStep.Finished(
            index,
            EntitySourceSyncResult(
                index, id = id ?: plan?.id, blueprint = plan?.blueprint ?: known?.document?.blueprint,
                identifier = plan?.identifier ?: known?.document?.identifier,
                status = EntitySourceSyncResultStatus.STALE, message = message,
            ),
        )
    }
}

/**
 * The baseline a KEEP_LOCAL records: the declined remote document, request-shaped and in the STORED identifier spelling (the planner
 * compares the two spellings as equal and a take never renames), or null when it cannot be read back.
 */
private fun keptBaseline(prepared: JsonObject, stored: EntityRequest): String? {
    val decoded = decodeDocument<EntityRequest>(prepared) ?: return null
    val remote = try {
        sanitizedEntityRequest(decoded)
    } catch (_: BadRequestException) {
        return null
    }
    val shaped = remote.copy(identifier = stored.identifier, sourceUrl = null)
    return baselineJson(shaped, shaped.toDocument())
}

/**
 * The second, smaller reservation: the stored documents (and declined baselines) of the rows that still write, [ENTITY_FULL_ROW_RATIO]
 * like the read — booked all-or-nothing before the first write; a refusal is the usual `400`/`429` with nothing stored.
 */
private fun EntityService.holdSyncWriteSet(steps: List<SyncStep>): ReadLedger.Reservation {
    val bytes = steps.sumOf {
        when (it) {
            is SyncStep.Keep -> documentByteSize(it.entity.document).toLong() + it.baseline.length
            is SyncStep.Unlink -> documentByteSize(it.entity.document).toLong()
            else -> 0L
        }
    }
    val reservation = readLedger.open()
    try {
        reservation.reserve(bytes * ENTITY_FULL_ROW_RATIO)
    } catch (cause: ReadBudgetExceeded) {
        reservation.close()
        throwReadBudgetHttp(cause, "entity")
    }
    return reservation
}

// ---------------------------------------------------------------------------------------------------------------------------------
// Phase 1: TAKE_REMOTE and CREATE — the import engine
// ---------------------------------------------------------------------------------------------------------------------------------

// The import reports and skips per row itself; this catch is for the one failure it cannot classify (its own plan or snapshot read,
// before anything is written). Rows its callback saw commit keep their verdict; the others answer ERROR.
@Suppress("TooGenericExceptionCaught")
private suspend fun EntityService.runImports(
    steps: List<SyncStep.Take>,
    location: String,
    callerId: UInt,
    onCommitted: (SyncCommit) -> Unit,
    results: Array<EntitySourceSyncResult?>,
    moved: MutableSet<String>,
) {
    if (steps.isEmpty()) return
    val committed = mutableListOf<ImportMutation>()
    val rows = try {
        import(
            steps.map { it.document }, callerId, true, sourceUrl = location,
            expected = steps.mapIndexed { position, step -> position to step.expected }.toMap(),
        ) { mutation ->
            committed += mutation
            onCommitted(SyncCommit.Imported(mutation))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("source sync import failed: cause={}", e.javaClass.name)
        null
    }
    steps.forEachIndexed { position, step ->
        val result = importResult(step, rows?.getOrNull(position), committed)
        results[step.row] = result
        // Also after a failed row: its first pass may have moved the entity, and pruning only ever removes a record nobody needs.
        step.movedFrom?.let(moved::add)
    }
}

private fun importResult(step: SyncStep.Take, row: EntityImportRow?, committed: List<ImportMutation>): EntitySourceSyncResult {
    val blueprint = row?.blueprint
    val identifier = row?.identifier
    if (row == null) {
        // Identity is the blueprint AND the identifier (an identifier is unique per blueprint only), read as the import read it.
        val identity = identityOf(step.document)
        val seen = identity?.let { (named, wanted) ->
            committed.firstOrNull { it.identifier.equals(wanted, ignoreCase = true) && it.blueprint.equals(named, ignoreCase = true) }
        }
        val status = when {
            seen == null -> EntitySourceSyncResultStatus.ERROR
            seen.kind == ImportMutationKind.CREATED -> EntitySourceSyncResultStatus.CREATED
            else -> EntitySourceSyncResultStatus.UPDATED
        }
        return EntitySourceSyncResult(
            step.row, id = seen?.id, blueprint = identity?.first, identifier = identity?.second ?: step.identifier(), status = status,
            message = if (seen == null) STORAGE_FAILED else null,
        )
    }
    val status = when (row.status) {
        OntologyImportStatus.CREATED -> EntitySourceSyncResultStatus.CREATED
        OntologyImportStatus.UPDATED -> EntitySourceSyncResultStatus.UPDATED
        OntologyImportStatus.INVALID -> EntitySourceSyncResultStatus.INVALID
        OntologyImportStatus.CONFLICT -> EntitySourceSyncResultStatus.CONFLICT
        OntologyImportStatus.ERROR -> EntitySourceSyncResultStatus.ERROR
        OntologyImportStatus.STALE, OntologyImportStatus.EXISTS -> EntitySourceSyncResultStatus.STALE
    }
    val message = when (row.status) {
        OntologyImportStatus.CONFLICT -> DUPLICATE_ROW
        else -> row.message?.replace(IMPORT_STALE_ADVICE, "")
    }
    return EntitySourceSyncResult(
        step.row, id = row.id, blueprint = blueprint, identifier = identifier, status = status, message = message, findings = row.findings,
    )
}

private fun SyncStep.Take.identifier(): String = document.text("identifier").orEmpty()

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

// ---------------------------------------------------------------------------------------------------------------------------------
// Phase 2: KEEP_LOCAL and UNLINK — the stamp-guarded document-untouched writes
// ---------------------------------------------------------------------------------------------------------------------------------

private suspend fun EntityService.keepLocal(
    step: SyncStep.Keep,
    location: String,
    callerId: UInt,
    onCommitted: (SyncCommit) -> Unit,
): EntitySourceSyncResult {
    val entity = step.entity
    return guardedWrite(step.row, entity.id, entity.document, onCommitted) {
        val result = update(
            entity.id, entity.document, callerId, SourceWrite.Reviewed(location, step.baseline), step.expected,
            EntityWriteKind.SYNC_KEPT_LOCAL,
        )
        if (result.affected == 0) null else EntitySourceSyncResultStatus.KEPT
    }
}

private suspend fun EntityService.unlink(
    step: SyncStep.Unlink,
    location: String,
    callerId: UInt,
    onCommitted: (SyncCommit) -> Unit,
): EntitySourceSyncResult {
    val entity = step.entity
    return guardedWrite(step.row, entity.id, entity.document, onCommitted) {
        val result = update(
            entity.id, entity.document, callerId, SourceWrite.FromRequest, step.expected, EntityWriteKind.UNLINK,
            expectedSourceUrl = location,
        )
        if (result.affected == 0) null else EntitySourceSyncResultStatus.UNLINKED
    }
}

/**
 * Runs one document-untouched write and classifies its failure like `EntityBulkService.writeBulkRow` (cancellation propagates, a moved
 * stamp or reference is `STALE`, a refused write `INVALID`, anything else `ERROR` with the exception CLASS only in the log). [write]
 * returns the committed status, or null when the entity vanished. The commit callback runs after, outside the classification.
 */
@Suppress("TooGenericExceptionCaught")
private suspend fun guardedWrite(
    row: Int,
    id: UInt,
    document: EntityRequest,
    onCommitted: (SyncCommit) -> Unit,
    write: suspend () -> EntitySourceSyncResultStatus?,
): EntitySourceSyncResult {
    fun result(status: EntitySourceSyncResultStatus, message: String? = null, findings: List<EntityFinding>? = null) =
        EntitySourceSyncResult(row, id, document.blueprint, document.identifier, status, message, findings)
    var committed = false
    val outcome = try {
        val status = write()
        if (status == null) {
            result(EntitySourceSyncResultStatus.STALE, SYNC_NO_LONGER_ACTIVE)
        } else {
            committed = true
            result(status)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: EntityStaleException) {
        result(EntitySourceSyncResultStatus.STALE, e.message ?: STALE_CHANGED)
    } catch (_: SourceReferenceConflictException) {
        result(EntitySourceSyncResultStatus.STALE, NOT_LINKED_HERE)
    } catch (e: EntityInvalidException) {
        result(EntitySourceSyncResultStatus.INVALID, e.message, e.findings)
    } catch (e: BadRequestException) {
        result(EntitySourceSyncResultStatus.INVALID, e.message)
    } catch (e: Exception) {
        // The entity id and the exception CLASS only — never the document or the message (they can carry content).
        log.warn("source sync row failed: entityId={} cause={}", id, e.javaClass.name)
        result(EntitySourceSyncResultStatus.ERROR, STORAGE_FAILED)
    }
    if (committed) onCommitted(SyncCommit.Updated(id, document.blueprint, document.identifier))
    return outcome
}

// ---------------------------------------------------------------------------------------------------------------------------------
// Phase 3: DELETE — last, retried while progress is made
// ---------------------------------------------------------------------------------------------------------------------------------

/**
 * Each pass tries every row still pending; a row that reports [EntitySourceSyncResultStatus.REFERENCED] waits for the next pass, which
 * runs only when the previous one deleted something (its referrer may have been in this very set). What is still pending when no
 * pass makes progress keeps the verdict of its last attempt.
 */
private suspend fun EntityService.runDeletes(
    steps: List<SyncStep.Remove>,
    location: String,
    callerId: UInt,
    onCommitted: (SyncCommit) -> Unit,
    results: Array<EntitySourceSyncResult?>,
) {
    var pending = steps
    var progress = true
    while (pending.isNotEmpty() && progress) {
        progress = false
        val next = mutableListOf<SyncStep.Remove>()
        for (step in pending) {
            val result = deleteOne(step, location, callerId, onCommitted)
            results[step.row] = result
            when (result.status) {
                EntitySourceSyncResultStatus.REFERENCED -> next += step
                EntitySourceSyncResultStatus.DELETED -> progress = true
                else -> Unit
            }
        }
        pending = next
    }
}

// Per-row isolation, like guardedWrite above: one delete's unexpected failure answers ERROR for that row only, never fails its
// neighbours or hides what earlier phases committed (cancellation is rethrown first).
@Suppress("TooGenericExceptionCaught")
private suspend fun EntityService.deleteOne(
    step: SyncStep.Remove,
    location: String,
    callerId: UInt,
    onCommitted: (SyncCommit) -> Unit,
): EntitySourceSyncResult {
    fun result(status: EntitySourceSyncResultStatus, message: String? = null, referrers: List<String>? = null) =
        EntitySourceSyncResult(step.row, step.id, step.blueprint, step.identifier, status, message, referrers = referrers)
    var committed: EntityDeleteResult? = null
    val outcome = try {
        val deleted = delete(step.id, callerId, step.expected, expectedSourceUrl = location)
        if (deleted.affected == 0) {
            result(EntitySourceSyncResultStatus.STALE, SYNC_NO_LONGER_ACTIVE)
        } else {
            committed = deleted
            result(EntitySourceSyncResultStatus.DELETED)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: EntityStaleException) {
        result(EntitySourceSyncResultStatus.STALE, e.message ?: STALE_CHANGED)
    } catch (e: EntityReferencedException) {
        val more = e.referrers.size - MAX_SYNC_REFERRERS
        val message = "other entities still refer to it" + if (more > 0) " ($more more not listed)" else ""
        result(EntitySourceSyncResultStatus.REFERENCED, message, e.referrers.take(MAX_SYNC_REFERRERS))
    } catch (e: Exception) {
        log.warn("source sync delete failed: entityId={} cause={}", step.id, e.javaClass.name)
        result(EntitySourceSyncResultStatus.ERROR, STORAGE_FAILED)
    }
    committed?.let { onCommitted(SyncCommit.Deleted(step.id, it)) }
    return outcome
}
