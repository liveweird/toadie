package ch.nokillswit.entities

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.fetch.requireExpectedSourceUrl
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.json.JsonElement
import org.jetbrains.exposed.v1.core.ResultRow

/**
 * The named steps of `EntityService.applyUpdate` that need no write — the guards, the blueprint-immutability rule, the document as it
 * will be stored (the self-reference rename included) and the judging — declared as free functions, the `entities/EntitySync.kt` idiom,
 * to keep the service under the repo's `LargeClass` threshold. `applyUpdate` calls them in a fixed order that is part of the contract
 * (stale stamp, reviewed reference, expected reference, request validation, blueprint immutability, pure clear, unchanged document, byte
 * budget, findings, then the write): never reorder them, and add no database statement here (`EntityWriteStatementsTest`).
 */

private typealias ReplaceRows = EntityService.Entities

private typealias ReplaceBlueprint = EntityService.ActiveBlueprint

/**
 * The guards that read nothing but the row and the intent, in their order: what only the REQUEST's content can say (an unlink clears
 * the reference through the ordinary request reset — the one rule [EntityWriteIntent] cannot type), the write-version stamp, the
 * reference a kept-local review names, and the location an unlink must still be linked to (the source sync's ownership rule, 2.65.0).
 */
internal fun requireReplaceGuards(row: ResultRow, request: EntityRequest, intent: EntityWriteIntent, expectedUpdatedAt: Long?) {
    require(intent !is EntityWriteIntent.Unlink || request.sourceUrl == null) {
        "an unlink clears the reference through the ordinary request reset"
    }
    if (expectedUpdatedAt != null && row[ReplaceRows.updatedAt] != expectedUpdatedAt) {
        throw EntityStaleException(STALE_CHANGED)
    }
    if (intent is EntityWriteIntent.KeepLocal) requireExpectedSourceUrl(intent.sourceUrl, row[ReplaceRows.sourceUrl])
    val location = intent.expectedSourceUrl
    if (location != null && row[ReplaceRows.sourceUrl] != location) throw EntityStaleException(STALE_CHANGED)
}

/** The row's own blueprint, refused (`400`) when the request names another: an entity never moves blueprints. */
internal fun requireSameBlueprint(
    id: UInt,
    row: ResultRow,
    request: EntityRequest,
    activeBlueprints: List<ReplaceBlueprint>,
): ReplaceBlueprint {
    val currentBlueprint = activeBlueprints.firstOrNull { it.id == row[ReplaceRows.blueprintId].value }
        ?: error("entity $id references a blueprint that is not active")
    if (request.blueprint != currentBlueprint.identifier) {
        throw BadRequestException("blueprint must be '${currentBlueprint.identifier}' and cannot be changed")
    }
    return currentBlueprint
}

/** The document and team a replace stores — after the self-reference rename rewrite, so they are also what is budgeted and judged. */
internal class StoredShape(val document: EntityDocument, val team: JsonElement?)

/**
 * What the write will store. A document-untouched write stores the stored document itself: equal in content to the request (just
 * proved), identical in bytes. Otherwise the request's, and a rename must also rewrite this SAME entity's own self-reference before
 * validation: the submitted document/team typically still names the OLD identifier (a client that renamed the identifier field but
 * forgot its own self-relation/team), and both the synthetic self-match in [judgeReplace] and baseSnapshot's pre-rename read would
 * otherwise let that stale reference pass entityFindings and be stored unchanged.
 */
internal fun documentToStore(
    row: ResultRow,
    request: EntityRequest,
    storedState: EntityEventState,
    currentBlueprint: ReplaceBlueprint,
    untouched: Boolean,
): StoredShape {
    val document = if (untouched) storedState.document else request.toDocument()
    val team = if (untouched) storedState.team else request.team
    return withOwnIdentifierRenamed(StoredShape(document, team), currentBlueprint, row[ReplaceRows.identifier], request.identifier)
}

/**
 * [shape] with the entity's references to ITSELF moved from the identifier [old] to [new]: its self-relations and, for `_team`/`_user`,
 * the `format` properties and the team naming it. The same shape when the two are equal.
 */
internal fun withOwnIdentifierRenamed(shape: StoredShape, blueprint: ReplaceBlueprint, old: String, new: String): StoredShape {
    if (old == new) return shape
    val document = withEntityTargetRenamed(shape.document, blueprint.definition, blueprint.identifier, old, new)
    val format = systemFormatFor(blueprint.identifier) ?: return StoredShape(document, shape.team)
    return StoredShape(
        withFormatTargetRenamed(document, blueprint.definition, format, old, new),
        if (format == "team") withTeamRenamed(shape.team, old, new) else shape.team,
    )
}

/**
 * The findings a replace is refused for. The SELECT backing the targets runs before THIS row's identifier rename is written, so a
 * self-blueprint relation naming the row's own NEW identifier would be wrongly rejected; treat it as a synthetic self-match.
 * [reservation]: see [judgeTargets] (null for every write).
 */
internal suspend fun EntityService.judgeReplace(
    intent: EntityWriteIntent,
    activeBlueprints: List<ReplaceBlueprint>,
    currentBlueprint: ReplaceBlueprint,
    request: EntityRequest,
    stored: StoredShape,
    storedState: EntityEventState,
    reservation: ReadLedger.Reservation? = null,
): List<EntityFinding> {
    val definition = currentBlueprint.definition
    return judgeTargets(activeBlueprints, definition, reservation) { exists ->
        val targetExists: TargetExists = { targetBlueprint, entityId ->
            (targetBlueprint == currentBlueprint.identifier && entityId == request.identifier) || exists(targetBlueprint, entityId)
        }
        strictFindings(intent, definition, { entityFindings(stored.document, definition, targetExists, stored.team) }) {
            entityFindings(storedState.document, definition, targetExists, storedState.team)
        }
    }
}

/**
 * The findings a write is refused for: all of [after] (lazy: an untouched document is never judged), except (1) a write of a kind
 * that [EntityWriteKind.leavesDocumentUntouched] (a kept-local review, an unlink — 2.65.0), whose request
 * [requireUnchangedDocument] already proved identical to the stored row, so it is refused for none; and (2) a
 * [EntityWriteKind.BULK_CLEAR_UNDECLARED] write whose [EntityWriteIntent.clear] key is STILL undeclared in the CURRENT
 * [definition] — the other documented exception to "every entity write is strict" (2.46.0) — which is refused only for
 * those the STORED state, [stored] (computed lazily, under the same lock and snapshot), did not already have. A key a blueprint
 * edit re-declared since the plan is judged strictly, like the ordinary CLEAR of a declared field.
 */
private fun strictFindings(
    intent: EntityWriteIntent,
    definition: BlueprintDefinition,
    after: () -> List<EntityFinding>,
    stored: () -> List<EntityFinding>,
): List<EntityFinding> {
    val clear = intent.clear
    return when {
        intent.kind.leavesDocumentUntouched -> emptyList()
        clear != null && clear.isUndeclaredIn(definition) -> newFindings(after(), stored())
        else -> after()
    }
}
