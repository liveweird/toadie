package ch.nokillswit.entities

import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.throwReadBudgetHttp
import ch.nokillswit.infra.concurrency.withWaitingReservation
import ch.nokillswit.infra.db.octetLength
import ch.nokillswit.infra.importing.rawString
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * The stored side of the smart source sync (2.65.0), read for the check and the apply alike: the STORED documents (never the
 * computed-property view) with their reference and baseline, for every entity linked to the location plus every entity a document's
 * identity resolves to. A content read like [readStoredEntities]: reserved in the one read ledger at [ENTITY_FULL_ROW_RATIO] over the
 * entities' stored sizes AND the baselines' (a baseline is a second request-shaped document), BEFORE any content crosses the wire,
 * and waiting like a user's read before the `429` ([withWaitingReservation]; `.claude/docs/security.md` "Whole-workspace content
 * reads are admitted through the one read ledger"). The identities it needs first come from scalar columns only (no content).
 */

/** One entity linked to the location, as the identity read sees it: no content, only the size of its baseline. */
internal class SyncLinkedHead(val id: UInt, val blueprint: String, val identifier: String, val baselineBytes: Long)

/** What a sync run reads: the identity [snapshot], the [stored] side, and which of it are [stubs] (identity only, no content). */
internal class SyncRead(val snapshot: EntityImportSnapshot, val stored: List<SyncStoredEntity>, val stubs: Set<UInt>)

/** A planned run: the pure [plan] and the stored side it was made over. */
internal class SyncPlanned(val plan: EntitySourceSyncPlan, val read: SyncRead) {
    val storedById: Map<UInt, SyncStoredEntity> = read.stored.associateBy { it.id }
}

/** The check (`POST /api/v1/entity-sources/{key}/sync/check`): the plan's rows, nothing stored, nothing audited. */
suspend fun EntityService.sourceSyncCheck(location: String, documents: List<JsonObject>): EntitySourceSyncCheckResponse =
    EntitySourceSyncCheckResponse(planSourceSync(location, documents, emptyList(), allLinked = true).plan.rows)

/**
 * Reads the stored side and plans [documents] over it, under ONE ledger reservation that is released when this returns (the decoded
 * stored documents outlive it only for the apply rows that still write, which the apply re-holds). [allLinked]: the check reads every
 * linked entity in full (it must compare them all); the apply reads only the entities its rows name and its documents resolve to, and
 * the other linked entities are identity stubs — enough for the planner's blueprint fill-in, never classified.
 */
internal suspend fun EntityService.planSourceSync(
    location: String,
    documents: List<JsonObject>,
    namedIds: Collection<UInt>,
    allLinked: Boolean,
): SyncPlanned =
    try {
        readLedger.withWaitingReservation(userReadWait()) { reservation ->
            val read = readSyncState(location, documents, namedIds, allLinked, reservation)
            SyncPlanned(planEntitySourceSync(documents, location, read.snapshot, read.stored, workspaceDocumentBytes), read)
        }
    } catch (cause: ReadBudgetExceeded) {
        throwReadBudgetHttp(cause, "entity")
    }

private suspend fun EntityService.readSyncState(
    location: String,
    documents: List<JsonObject>,
    namedIds: Collection<UInt>,
    allLinked: Boolean,
    reservation: ReadLedger.Reservation,
): SyncRead {
    val heads = linkedHeads(location)
    val snapshot = importSnapshot(foldableIdentifiers(documents, heads))
    val full = buildSet {
        if (allLinked) heads.mapTo(this) { it.id }
        addAll(namedIds)
        addAll(documentMatches(documents, heads, snapshot))
    }
    val stored = readSyncStored(location, full, heads, snapshot, reservation)
    val stubs = heads.filter { it.id !in full }.map {
        SyncStoredEntity(it.id, 0L, location, EntityRequest(it.blueprint, it.identifier, ""), null)
    }
    return SyncRead(snapshot, stored + stubs, stubs.mapTo(mutableSetOf()) { it.id })
}

/** Every active entity linked to [location]: identity and the baseline's byte size — scalar columns, so nothing is reserved. */
private suspend fun EntityService.linkedHeads(location: String): List<SyncLinkedHead> = suspendTransaction(database) {
    val entities = EntityService.Entities
    val blueprints = BlueprintService.Blueprints
    val baselineBytes = octetLength(entities.syncedContent)
    entities.join(blueprints, JoinType.INNER, onColumn = entities.blueprintId, otherColumn = blueprints.id)
        .select(entities.id, blueprints.identifier, entities.identifier, baselineBytes)
        .where { (entities.sourceUrl eq location) and active() }
        .map {
            SyncLinkedHead(it[entities.id].value, it[blueprints.identifier], it[entities.identifier], it.getOrNull(baselineBytes) ?: 0L)
        }
        .toList()
}

/**
 * The strings [EntityService.importSnapshot] pre-folds in the database: the identifiers the import planner will see, the documents' raw
 * identifiers (a document with no blueprint is matched against the linked entities by its raw identifier) and the linked entities'.
 */
private fun foldableIdentifiers(documents: List<JsonObject>, heads: List<SyncLinkedHead>): List<String> {
    val raw = documents.mapNotNull { rawString(it, "identifier")?.trim() }
        .filter { it.isNotEmpty() && it.length <= MAX_ENTITY_IDENTIFIER_LENGTH && '\u0000' !in it }
    return (batchIdentifiers(documents) + raw + heads.map { it.identifier }).distinct()
}

/** The ids the documents' identities resolve to: a named blueprint through the snapshot, an unnamed one through the linked heads. */
private fun documentMatches(documents: List<JsonObject>, heads: List<SyncLinkedHead>, snapshot: EntityImportSnapshot): Set<UInt> =
    documents.flatMapTo(mutableSetOf()) { document ->
        val identity = identityOf(document)
        if (identity != null) {
            listOfNotNull(snapshot.existingId(identity.first, identity.second))
        } else {
            val key = rawString(document, "identifier")?.trim()?.let(snapshot::identityKey)
            if (key == null) emptyList() else heads.filter { snapshot.identityKey(it.identifier) == key }.map { it.id }
        }
    }

private suspend fun EntityService.readSyncStored(
    location: String,
    ids: Set<UInt>,
    heads: List<SyncLinkedHead>,
    snapshot: EntityImportSnapshot,
    reservation: ReadLedger.Reservation,
): List<SyncStoredEntity> {
    if (ids.isEmpty()) return emptyList()
    val linkedHere = heads.filter { it.id in ids }
    return suspendTransaction(database) {
        reservation.reserve((ids.sumOf { snapshot.bytesFor(it) } + linkedHere.sumOf { it.baselineBytes }) * ENTITY_FULL_ROW_RATIO)
        val entities = EntityService.Entities
        val blueprints = BlueprintService.Blueprints
        val rows = entities.join(blueprints, JoinType.INNER, onColumn = entities.blueprintId, otherColumn = blueprints.id)
            .select(
                entities.id, blueprints.identifier, entities.identifier, entities.title, entities.icon, entities.team,
                entities.document, entities.updatedAt, entities.sourceUrl,
            )
            .where { (entities.id inList ids) and active() }
            .toList()
        val baselines = if (linkedHere.isEmpty()) {
            emptyMap()
        } else {
            entities.select(entities.id, entities.syncedContent)
                .where { (entities.id inList linkedHere.map { it.id }) and (entities.sourceUrl eq location) and active() }
                .map { it[entities.id].value to it[entities.syncedContent] }
                .toList().toMap()
        }
        rows.map { row ->
            val id = row[entities.id].value
            val document = blueprintJson.decodeFromString<EntityDocument>(row[entities.document])
            SyncStoredEntity(
                id = id,
                updatedAt = row[entities.updatedAt],
                sourceUrl = row[entities.sourceUrl],
                document = EntityRequest(
                    blueprint = row[blueprints.identifier],
                    identifier = row[entities.identifier],
                    title = row[entities.title],
                    icon = row[entities.icon],
                    team = row[entities.team]?.let { blueprintJson.decodeFromString<JsonElement>(it) },
                    properties = document.properties,
                    relations = document.relations,
                ),
                baseline = decodeSyncBaseline(baselines[id]),
            )
        }
    }
}
