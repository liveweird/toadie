package ch.nokillswit.conversion

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.catalog.CatalogFile
import ch.nokillswit.catalog.CatalogFileService
import ch.nokillswit.entities.EntityGraphFilter
import ch.nokillswit.entities.EntityService
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.ExportScope
import ch.nokillswit.entities.withExportEntities
import ch.nokillswit.infra.concurrency.ChargedJsonBody
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.throwReadBudgetHttp
import io.ktor.util.AttributeKey

val ConversionExportServiceKey = AttributeKey<ConversionExportService>("ConversionExportService")

/**
 * The orchestration of `GET /api/v1/conversion-mappings/{id}/catalog-documents` — a PURE read:
 * no writes, no locks, no audit event. It takes ONE reservation on the process-wide [readLedger] and
 * holds it across everything that keeps the workspace snapshot alive: the entity read ([withExportEntities],
 * the Entity graph's filter set), the stored-catalog read when merging
 * ([CatalogFileService.readActiveSources], narrowed to the identities the export will emit), the pure
 * conversion ([ExportRun]) and the response, which is converted and encoded ONE ENTITY AT A TIME
 * ([ChargedJsonBody.TwoArrays]): an entity's decoded properties and its document are garbage before the next
 * one is read. Every part charges that one reservation, so their costs ADD (a second read cannot
 * be admitted on top of room the first already holds), and it is released only when the answer is built.
 * The mapping and its blueprints/registries are read first, without the ledger (a registry-sized read).
 */
class ConversionExportService(
    private val mappingService: ConversionMappingService,
    private val entityService: EntityService,
    private val catalogFileService: CatalogFileService,
    private val readLedger: ReadLedger,
) {
    /** How long the route's read waits for a query permit and for room on the ledger, the Entity graph's own setting. */
    internal fun userReadWait(): ReadWait = entityService.userReadWait()

    /**
     * The documents and the per-entity report ([CatalogDocumentsResponse] as `blueprintJson` encodes it, no `null` member); null when
     * [mappingId] is not an active mapping, a `409` when it has blocking findings.
     */
    suspend fun catalogDocumentsBody(
        mappingId: UInt,
        filter: EntityGraphFilter,
        entityId: UInt?,
        merge: Boolean,
        wait: ReadWait = ReadWait.NONE,
    ): ChargedJsonBody? {
        val basis = mappingService.exportBasis(mappingId) ?: return null
        val document = basis.document ?: throw ConflictException(
            "The conversion mapping has ${basis.mapping.findings.size} blocking finding(s) — fix the mapping before converting",
        )
        try {
            return entityService.withExportEntities(readLedger, filter, entityId, exportScopeOf(document), wait) { entities, reservation ->
                val run = ExportRun(ExportInput(document, basis.blueprints, basis.registry, basis.defaultNamespace, entities))
                // The stored counterparts' id + revision are named merge or not (an identity-only read, outside the ledger).
                val identities = run.shownIdentities()
                val revisions = catalogFileService.readStoredRevisions(identities)
                // Merge only over the stored files the export can write to: a narrow export reads (and reserves) little.
                val existing = if (merge) catalogFileService.readActiveSources(reservation, identities) else null
                val body = ChargedJsonBody.TwoArrays(reservation, blueprintJson, first = "files", second = "rows")
                run.convertEach(StoredCounterparts(existing, revisions)) { converted ->
                    converted.file?.let { body.addFirst(CatalogFile.serializer(), it) }
                    body.addSecond(ConversionRow.serializer(), converted.row)
                }
                body.finish()
            }
        } catch (cause: ReadBudgetExceeded) {
            throwReadBudgetHttp(cause, "entity")
        }
    }
}

/** What the entity read needs from a mapping: its blueprints, and per blueprint the properties its namespace rules read. */
internal fun exportScopeOf(document: MappingDocument): ExportScope = ExportScope(
    contextBlueprints = document.pairs.map { it.blueprint }.toSet(),
    identityProperties = document.pairs.associate { pair ->
        pair.blueprint to pair.rules
            .filter { it.writesOnExport && it.backstage == BackstageAddress.Metadata(MetadataField.NAMESPACE) }
            .mapNotNull { (it.port as? PortAddress.Property)?.id }
            .toSet()
    },
)
