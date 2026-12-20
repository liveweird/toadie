package ch.nokillswit.entities

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.fetch.SourceWrite
import io.ktor.server.plugins.BadRequestException
import kotlinx.coroutines.flow.singleOrNull
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.selectAll

/**
 * The write half of [EntityService.create] (2.69.0, `.claude/docs/persistence.md` "A write reads what it judges"), declared as
 * `EntityService` extension functions — the `entities/EntitySync.kt` idiom — to keep the service under the repo's `LargeClass` threshold.
 * [createRow] is the ONE create: the public create asks for its response, the import's does not.
 */

/** What [createRow] leaves for its caller: the new row's id, the stamp it carries, and (when asked for) the response's materials. */
internal class CreatedRow(val id: UInt, val now: Long, val materialized: EntityService.Materialized<EntityService.RawEntity>?)

internal suspend fun EntityService.createRow(
    request: EntityRequest,
    callerId: UInt,
    source: SourceWrite,
    kind: EntityWriteKind,
    withResponse: Boolean,
): CreatedRow {
    validateEntityRequest(request) // re-checked service-side so direct callers stay guarded
    val now = System.currentTimeMillis()
    return writeTransaction {
        val activeBlueprints = loadActiveBlueprints()
        val blueprintsByIdentifier = activeBlueprints.associateBy { it.identifier }
        val blueprint = blueprintsByIdentifier[request.blueprint] ?: throw BadRequestException("Unknown blueprint")
        checkCaps(blueprint.id, documentByteSize(request).toLong())
        val document = request.toDocument()
        val definitionsByIdentifier = activeBlueprints.associate { it.identifier to it.definition }
        // Writers are exempt from the read budget (`reservation = null`) — already serialized
        // by the V28 lock, at most one raw candidate set at a time (`.claude/docs/persistence.md`).
        val judge: (TargetExists) -> List<EntityFinding> = { exists ->
            entityFindings(document, blueprint.definition, exists, request.team)
        }
        val allowed = narrowTargets(listOf(blueprint.definition), definitionsByIdentifier, computed = false)
        var responseIndex: EntityLookupIndex? = null
        val byIdentity = narrowReads.judgeByIdentity(activeBlueprints, allowed, judge)
        val findings = if (byIdentity != null) {
            byIdentity
        } else {
            // The whole read of 2.68.0 (the switch off, or a bound crossed): one snapshot of every target blueprint, which also serves
            // the response when there is one — widened by the computed paths exactly as before.
            val targets = if (withResponse) {
                narrowTargets(listOf(blueprint.definition), definitionsByIdentifier, computed = true)
            } else {
                allowed
            }
            val snapshot = loadReadSet(Op.FALSE, targets, blueprintsByIdentifier, reservation = null, TARGETS_ONLY_ADMISSION).snapshot
            responseIndex = snapshot.takeIf { withResponse }
            judge(snapshot.targetExists)
        }
        requireNoFindings(findings)
        // The response index is the snapshot BEFORE the insert (as 2.68.0's whole read was): discovered from the row the insert is about
        // to write, then handed to the response builder once the row has its id.
        if (withResponse && responseIndex == null) {
            responseIndex = loadCreateResponseIndex(request, document, blueprint, activeBlueprints, callerId, now)
        }
        val id = storeCreated(request, blueprint, document, callerId, now, source, kind)
        val discovered = responseIndex ?: return@writeTransaction CreatedRow(id, now, null)
        val row = joined().selectAll().where { EntityService.Entities.id eq id }.singleOrNull()
            ?: error("entity $id vanished between insert and read-back")
        val context = EntityService.EntityContext(activeBlueprints.associateBy { it.id }, definitionsByIdentifier, discovered, jq, now)
        CreatedRow(id, now, EntityService.Materialized(row.toRawEntity(), context))
    }
}

/**
 * The index the response of a created entity is built from, loaded inside the write transaction before the insert: the narrowed discovery
 * of a read ([loadResponseIndex] — the rows the response consults, found by identity) from the row about to be stored, or the whole
 * `narrowTargets` load of 2.68.0 when a bound is crossed — or when the blueprint has an INBOUND aggregation: its discovery would rehearse
 * (and evaluate) the inbound lookups over the whole source blueprints under the V28 lock, work 2.68.0 did after the commit, so those
 * creates load the rows and nothing more under the lock, as before. No reservation: writers are exempt.
 */
private suspend fun EntityService.loadCreateResponseIndex(
    request: EntityRequest,
    document: EntityDocument,
    blueprint: EntityService.ActiveBlueprint,
    activeBlueprints: List<EntityService.ActiveBlueprint>,
    callerId: UInt,
    now: Long,
): EntityLookupIndex {
    val aboutToBeStored = EntityService.RawEntity(
        id = 0u, blueprintId = blueprint.id, identifier = request.identifier, title = request.title, icon = request.icon,
        document = document, storedTeam = request.team, createdBy = callerId, creatorName = "", creatorDeleted = false,
        createdAt = now, updatedAt = now, sourceUrl = null, lastSyncedAt = 0L,
    )
    val definitionsByIdentifier = activeBlueprints.associate { it.identifier to it.definition }
    val inbound = inboundAggregationBlueprints(blueprint.definition, definitionsByIdentifier)
        .intersect(narrowTargets(listOf(blueprint.definition), definitionsByIdentifier, computed = true))
    if (inbound.isNotEmpty()) return loadResponseIndex(listOf(aboutToBeStored), activeBlueprints, null, null)
    return try {
        loadResponseIndex(listOf(aboutToBeStored), activeBlueprints, null, narrowReads.limitsIf(narrowReads.enabled))
    } catch (abandon: NarrowReadAbandoned) {
        narrowReads.noteAbandon(abandon, NarrowSite.WRITE)
        loadResponseIndex(listOf(aboutToBeStored), activeBlueprints, null, null)
    }
}

/**
 * Runs [judge] (a write's pure findings function) over the existence of the targets [definition] may name: by identity when narrowing is
 * on ([judgeByIdentity], one probe statement for the keys it asked about), else — the switch off, or a bound crossed — against the whole
 * `narrowTargets` snapshot of 2.68.0 ([loadReadSet]). Either way the answer is the one the whole snapshot gives. [reservation] admits that
 * snapshot for a READ that judges (the restore's dry run); null = a writer, which the V28 lock serializes.
 */
internal suspend fun <T : Any> EntityService.judgeTargets(
    activeBlueprints: List<EntityService.ActiveBlueprint>,
    definition: BlueprintDefinition,
    reservation: ReadLedger.Reservation? = null,
    judge: (TargetExists) -> T,
): T {
    val definitionsByIdentifier = activeBlueprints.associate { it.identifier to it.definition }
    val allowed = narrowTargets(listOf(definition), definitionsByIdentifier, computed = false)
    narrowReads.judgeByIdentity(activeBlueprints, allowed, judge)?.let { return it }
    val blueprintsByIdentifier = activeBlueprints.associateBy { it.identifier }
    val snapshot = loadReadSet(Op.FALSE, allowed, blueprintsByIdentifier, reservation, TARGETS_ONLY_ADMISSION).snapshot
    return judge(snapshot.targetExists)
}

private suspend fun EntityService.checkCaps(blueprintId: UInt, incomingBytes: Long) {
    if (!narrowReads.enabled) return checkCapsOneByOne(blueprintId, incomingBytes)
    // One statement for the three figures; the refusals keep 2.68.0's order: the workspace count, the blueprint's, the bytes.
    val totals = readWorkspaceTotals(blueprintId)
    if (totals.entities >= MAX_ENTITIES_TOTAL) throw BadRequestException(REGISTRY_FULL)
    if (totals.blueprintEntities >= MAX_ENTITIES_PER_BLUEPRINT) throw BadRequestException(BLUEPRINT_FULL)
    requireByteRoom(totals.bytes, incomingBytes, replacingBytes = 0L)
}

/** `ENTITY_NARROW_READS=false`: the three caps statements of 2.68.0 (the switch's comparison twin). */
private suspend fun EntityService.checkCapsOneByOne(blueprintId: UInt, incomingBytes: Long) {
    val table = EntityService.Entities
    if (table.selectAll().where { active() }.count() >= MAX_ENTITIES_TOTAL) throw BadRequestException(REGISTRY_FULL)
    if (table.selectAll().where { (table.blueprintId eq blueprintId) and active() }.count() >= MAX_ENTITIES_PER_BLUEPRINT) {
        throw BadRequestException(BLUEPRINT_FULL)
    }
    checkDocumentByteBudget(incomingBytes)
}

private const val REGISTRY_FULL = "The entity registry is full ($MAX_ENTITIES_TOTAL entities)"
private const val BLUEPRINT_FULL = "This blueprint's entities are full ($MAX_ENTITIES_PER_BLUEPRINT entities)"
