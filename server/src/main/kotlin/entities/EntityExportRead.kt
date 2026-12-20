package ch.nokillswit.entities

import ch.nokillswit.entityquery.resolve
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.CHARGED_BODY_CHUNK_BYTES
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.withWaitingReservation
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * One stored entity as the Port -> Backstage conversion reads it (`conversion/BackstageExport.kt`):
 * the stored properties/[relations] (computed values are never mapped, so none are merged), the
 * EFFECTIVE [team] (Inherited ownership resolved, exactly as the Entity graph shows it) and [shown]
 * — whether the caller's filter selected the row, as opposed to it being loaded only as CONTEXT
 * (a reference target or the far end of a reverse/derive rule, whose converted identity the shown
 * documents need). [identityProperties] holds only the properties the pair's namespace rules read (empty for
 * almost every mapping) — all an identity needs. The complete properties are NOT kept: [decodeProperties] decodes them afresh on every
 * call ([WorkspaceRow.peekFull]), so the conversion asks once, for the one entity it is converting, and lets them go.
 */
internal data class ExportEntity(
    val id: UInt,
    val blueprint: String,
    val identifier: String,
    val title: String,
    val icon: String?,
    val team: List<String>,
    val identityProperties: JsonObject,
    val relations: JsonObject,
    val shown: Boolean,
    /** Length of the stored document's text: what the answer's size is estimated by. */
    val documentLength: Int,
    val decodeProperties: () -> JsonObject,
)

/**
 * What the export needs to know about the mapping to read entities: [contextBlueprints] are the mapped
 * blueprints (every entity of them is loaded, shown or not), [identityProperties] the properties per
 * blueprint that its pair's `metadata.namespace` rules read — the only properties a CONTEXT row needs.
 */
internal data class ExportScope(val contextBlueprints: Set<String>, val identityProperties: Map<String, Set<String>>)

/**
 * The conversion export's entity read (`GET …/conversion-mappings/{id}/catalog-documents`): the
 * Entity graph's read path (`EntityGraphRead.kt`) with a different payload. The SHOWN set is the
 * graph's own filter set — `blueprint` IN, `q`, `team` ([shownScope], one filter parser), the
 * optional [entityId], and the optional entity `query` ([parseQuery]: parsed/validated before any
 * row is read, one `entity-query` permit, evaluated OUTSIDE the transaction over the whole workspace and
 * narrowing the shown rows only) — and the CONTEXT set is every active entity of [ExportScope.contextBlueprints]
 * regardless of the filter (a document's references and the derive pass must see the whole workspace of the
 * mapped blueprints, or filtering would silently drop edges).
 *
 * The read is charged to ONE reservation on [ledger], open for as long as [block] runs over the returned entities
 * (`ConversionExportService` converts and encodes inside it): their raw rows outlive the transaction, so
 * releasing the reservation earlier would let concurrent exports hold far more heap than the ledger sees.
 * Every row is admitted at the SKELETON ratio: it keeps its raw string, relations and team, while a shown row's properties are decoded
 * one entity at a time during the conversion (since 2.75.0; before that every shown row kept them, at the full ratio). Only a query
 * that reads properties keeps those of the blueprints it reads, exactly as the graph does. A refusal for contention waits within [wait]
 * ([withWaitingReservation]) and then runs the read again from the start. The room of the answer [block] builds is claimed before
 * [block] runs ([exportResponseBytes]), so two exports that cannot both finish are told apart before either converts anything; an
 * answer that outgrows its estimate is still charged chunk by chunk, and a refusal there repeats the whole attempt within the same
 * deadline. The `entity-query` permit covers the read and the evaluation only, not the conversion. [ReadBudgetExceeded] propagates:
 * the caller names the refusal.
 * No write lock, no audit; rows come back in id order.
 */
internal suspend fun <T> EntityService.withExportEntities(
    ledger: ReadLedger,
    filter: EntityGraphFilter,
    entityId: UInt?,
    scope: ExportScope,
    wait: ReadWait,
    block: suspend (List<ExportEntity>, ReadLedger.Reservation) -> T,
): T {
    val parsed = parseQuery(filter.query)
    var permitWait = wait
    return ledger.withWaitingReservation(wait) { reservation ->
        val entities = withQueryPermit(parsed, permitWait) {
            // From here on a retry holds the room it was granted: it never waits for a permit on top of it.
            permitWait = ReadWait.NONE
            exportWithPlan(filter, entityId, scope, parsed, reservation)
        }
        reservation.prepay(exportResponseBytes(entities))
        block(entities, reservation)
    }
}

private val NO_PROPERTIES = JsonObject(emptyMap())

// What the conversion keeps per entity beside the row (object shapes, not heap measurements): its identity with the rendered reference
// and three map entries (about 400 B), and per relation value one reverse-index key, entry and list (about 160 B).
private const val EXPORT_ENTITY_BYTES = 512L
private const val EXPORT_RELATION_VALUE_BYTES = 160L

/** What the conversion's identity map and reverse-relation index hold for one entity with [relations]. */
private fun exportEntityBytes(relations: JsonObject): Long =
    EXPORT_ENTITY_BYTES + EXPORT_RELATION_VALUE_BYTES * relations.values.sumOf { if (it is JsonArray) it.size else 1 }

// The answer (`ChargedJsonBody.TwoArrays`): a document is about as long as the stored one it comes from, and a report row is about 260
// bytes (measured at 9,941 generated entities, 2026-12-20), held twice while the second array is copied in; plus three open chunks.
private const val EXPORT_REPORT_ROW_BYTES = 768L
private const val EXPORT_OPEN_CHUNKS = 3L

/** What the answer over the selected [entities] is expected to take while it is being written. */
private fun exportResponseBytes(entities: List<ExportEntity>): Long =
    EXPORT_OPEN_CHUNKS * CHARGED_BODY_CHUNK_BYTES + entities.sumOf { if (it.shown) it.documentLength + EXPORT_REPORT_ROW_BYTES else 0L }

private class ExportLoad(val entities: List<ExportEntity>, val plan: GraphQueryPlan?)

private suspend fun EntityService.exportWithPlan(
    filter: EntityGraphFilter,
    entityId: UInt?,
    scope: ExportScope,
    parsed: ParsedQuery?,
    reservation: ReadLedger.Reservation,
): List<ExportEntity> {
    val loaded = suspendTransaction(database) { materializeExport(filter, entityId, scope, parsed, reservation) }
        ?: return emptyList()
    val matched = loaded.plan?.let { plan -> evaluateEntityQuery(plan).rows.map { it.key }.toSet() }
        ?: return loaded.entities
    return loaded.entities.map { it.copy(shown = it.shown && (it.blueprint to it.identifier) in matched) }
}

private suspend fun EntityService.materializeExport(
    filter: EntityGraphFilter,
    entityId: UInt?,
    scope: ExportScope,
    parsed: ParsedQuery?,
    reservation: ReadLedger.Reservation,
): ExportLoad? {
    val activeBlueprints = loadActiveBlueprints()
    val blueprintsById = activeBlueprints.associateBy { it.id }
    val blueprintsByIdentifier = activeBlueprints.associateBy { it.identifier }
    val definitionsByIdentifier = activeBlueprints.associate { it.identifier to it.definition }

    val shownScope = shownScope(filter, activeBlueprints, reservation) ?: return null
    val shownPredicate = entityId?.let { shownScope.predicate and (EntityService.Entities.id eq it) } ?: shownScope.predicate

    val context = scope.contextBlueprints.filter { it in definitionsByIdentifier }.toSet()
    // A query may traverse through any blueprint; otherwise only the context blueprints and the
    // blueprints an Inherited ownership path walks through (for the effective team) are needed.
    val targets = if (parsed != null) {
        blueprintsByIdentifier.keys
    } else {
        context + context.flatMap { ownershipPathBlueprints(definitionsByIdentifier.getValue(it), definitionsByIdentifier) }
    }
    val admission = ReadAdmission(
        shownRatio = ENTITY_SKELETON_ROW_RATIO,
        targetRatio = ENTITY_SKELETON_ROW_RATIO,
        fullRowBlueprints = parsed?.propertyReads?.resolve(blueprintsByIdentifier.keys).orEmpty(),
        peeks = PeekedRows.ALL,
    )
    val readSet = loadReadSet(shownPredicate, targets, blueprintsByIdentifier, reservation, admission)
    reservation.charge(readSet.pinnedBytes)

    val entities = readSet.rows.filter { it.shown || it.blueprint in context }.map { row ->
        val definition = blueprintsById.getValue(row.blueprintId).definition
        val skeleton = row.skeleton()
        val identityKeys = scope.identityProperties[row.blueprint].orEmpty()
        val identityProperties = if (identityKeys.isEmpty()) {
            NO_PROPERTIES
        } else {
            JsonObject(row.peekFull().document.properties.filterKeys { it in identityKeys })
        }
        reservation.charge(exportEntityBytes(skeleton.document.relations) + estimatedHeapBytes(identityProperties))
        ExportEntity(
            id = row.id,
            blueprint = row.blueprint,
            identifier = row.identifier,
            title = row.title,
            icon = row.icon,
            team = teamValues(
                effectiveTeam(skeleton.team, skeleton.document, definition, definitionsByIdentifier, readSet.snapshot.rowLookup),
            ),
            identityProperties = identityProperties,
            relations = skeleton.document.relations,
            shown = row.shown,
            documentLength = row.documentLength,
            decodeProperties = { row.peekFull().document.properties },
        )
    }
    val plan = parsed?.let {
        val graphBlueprints = activeBlueprints.associate {
            it.identifier to GraphBlueprint(it.identifier, it.title, it.definition, it.hierarchyRelations, it.tiers)
        }
        val conformance = loadQueryConformance(it.conformanceReads, readSet.rows, reservation)
        GraphQueryPlan(it.query, it.slots, readSet.rows, graphBlueprints, it.hierarchies, it.textLength, conformance)
    }
    return ExportLoad(entities, plan)
}
