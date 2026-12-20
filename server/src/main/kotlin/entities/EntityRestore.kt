package ch.nokillswit.entities

import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.db.ontologyReadTransaction
import io.ktor.server.plugins.BadRequestException
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.selectAll

private typealias RestoreRows = EntityService.Entities

/**
 * `POST /api/v1/entities/{id}/versions/{version}/restore` body (2.78.0): the `updatedAt` of the entity copy the caller compared the
 * version with ([EntityRestoreCheckResponse.updatedAt]); a different stored value is the `409` of [EntityChangedException]. Absent =
 * unguarded.
 */
@Serializable
data class EntityRestoreRequest(val expectedUpdatedAt: Long? = null)

/** The restore's answer: the [version] it stored, or ABSENT when the entity already held the version's content (nothing written). */
@Serializable
data class EntityRestoreResponse(val version: Int? = null)

/** `GET …/versions/{version}/restore`: what a restore would do NOW. Nothing is written and nothing is audited. */
@Serializable
data class EntityRestoreCheckResponse(
    /** The entity's write stamp the answer was computed for: the restore's `expectedUpdatedAt`. */
    val updatedAt: Long,
    /** The newest stored version, which equals the stored entity: the version a client compares the restored one with. */
    val currentVersion: Int,
    /** How many stored fields a restore would change; 0 = it would write nothing. */
    val changedFields: Int,
    /** Why a restore would be refused, in the save's own words; empty = it would be accepted. */
    val findings: List<EntityFinding>,
    /** What the entity would hold after the restore. */
    val content: EntityRestoreContent,
)

/**
 * The content a restore stores: the version's own, under the entity's CURRENT identifier (its references to itself follow it). [team] is
 * the stored spelling, absent when there is none.
 */
@Serializable
data class EntityRestoreContent(
    val identifier: String,
    val title: String,
    val icon: String? = null,
    val team: JsonElement? = null,
    val properties: JsonObject,
    val relations: JsonObject,
)

/** [restoreVersion]'s outcome for the route. */
internal sealed interface EntityRestoreOutcome {
    /** No such active entity, or the version is not (or no longer) stored: the `404`. */
    data object NotFound : EntityRestoreOutcome

    /** The entity already holds the version's content: nothing was written, so no version, no History entry and no audit event. */
    data object Unchanged : EntityRestoreOutcome

    class Restored(val blueprint: String, val identifier: String, val version: Int) : EntityRestoreOutcome
}

/**
 * Restores a stored version (2.78.0, `.claude/docs/persistence.md` "Entity versions"): the version's title, icon, team, properties and
 * relations become the entity's content through the ordinary strict replace ([EntityService.applyUpdate] under
 * [EntityWriteIntent.RestoreVersion]) — its findings refuse it (`400`), its history entry (`origin=restore`, `restoredVersion`), its
 * review stamp and its new version commit with it. Two things a version holds or misses are NOT restored: the identifier (the entity
 * keeps its current one, so a restore never renames and never cascades) and the source reference (never part of a version).
 *
 * The content comes from the store, never from the caller. The stamp is compared under the lock before anything is judged (404 before
 * 409 before 400). A version whose content the entity already holds writes nothing at all.
 */
internal suspend fun EntityService.restoreVersion(
    id: UInt,
    version: Int,
    actingUserId: UInt,
    expectedUpdatedAt: Long?,
): EntityRestoreOutcome = versionService.admitVersion(id, version) {
    writeTransaction {
        val plan = restorePlan(id, version) ?: return@writeTransaction EntityRestoreOutcome.NotFound
        if (expectedUpdatedAt != null && plan.row[RestoreRows.updatedAt] != expectedUpdatedAt) {
            throw EntityChangedException(
                plan.row[RestoreRows.updatedAt],
                "The entity changed since you opened it. Compare the version with the current state again before restoring it.",
            )
        }
        if (plan.changedFields == 0) return@writeTransaction EntityRestoreOutcome.Unchanged
        // The one finding applyUpdate cannot see: answered together with its own, as the dry run lists them.
        if (plan.hijacked.isNotEmpty()) requireNoFindings(judgeRestore(plan, version, reservation = null))
        applyUpdate(id, plan.row, plan.request, actingUserId, EntityWriteIntent.RestoreVersion(version))
        EntityRestoreOutcome.Restored(plan.request.blueprint, plan.request.identifier, versionService.newestInTransaction(id))
    }
} ?: EntityRestoreOutcome.NotFound

/**
 * The dry run of [restoreVersion], computed by the same [restorePlan] and judged by the same [judgeReplace] inside ONE read snapshot:
 * the JSON text of an [EntityRestoreCheckResponse], encoded inside the version's reservation (the `readBody` rule); null = the `404`. A
 * read, not a writer: when judging needs the whole target snapshot, the same reservation admits it (`429`).
 * The workspace's byte limit is the one refusal only the restore itself answers.
 */
internal suspend fun EntityService.restoreCheckBody(id: UInt, version: Int): String? =
    versionService.admitVersion(id, version) { reservation ->
        val check = ontologyReadTransaction(database) {
            val plan = restorePlan(id, version) ?: return@ontologyReadTransaction null
            val findings = if (plan.changedFields == 0) {
                emptyList()
            } else {
                validateEntityRequest(plan.request)
                judgeRestore(plan, version, reservation)
            }
            EntityRestoreCheckResponse(
                updatedAt = plan.row[RestoreRows.updatedAt],
                currentVersion = versionService.newestInTransaction(id),
                changedFields = plan.changedFields,
                findings = findings,
                content = with(plan.request) { EntityRestoreContent(identifier, title, icon, team, properties, relations) },
            )
        }
        check?.let { blueprintJson.encodeToString(EntityRestoreCheckResponse.serializer(), it) }
    }

/** Every finding the restore is refused for: [RestorePlan.hijacked] and the ordinary replace's. */
private suspend fun EntityService.judgeRestore(plan: RestorePlan, version: Int, reservation: ReadLedger.Reservation?): List<EntityFinding> {
    val stored = StoredShape(plan.request.toDocument(), plan.request.team)
    val intent = EntityWriteIntent.RestoreVersion(version)
    return plan.hijacked +
        judgeReplace(intent, plan.activeBlueprints, plan.blueprint, plan.request, stored, plan.storedState, reservation)
}

/** One restore as the caller's transaction reads it: the stored row, the request that would replace it, and how many fields differ. */
private class RestorePlan(
    val row: ResultRow,
    val request: EntityRequest,
    val storedState: EntityEventState,
    val activeBlueprints: List<EntityService.ActiveBlueprint>,
    val blueprint: EntityService.ActiveBlueprint,
    /**
     * The version's references to ANOTHER entity whose identifier this entity has taken since (that one was deleted or renamed, then this
     * one renamed): restored as written they would silently point at the entity itself, so they are findings like any missing target.
     */
    val hijacked: List<EntityFinding>,
) {
    val changedFields: Int = versionChangedFields(storedState, request.toEventState(storedState.sourceUrl))
}

private suspend fun EntityService.restorePlan(id: UInt, version: Int): RestorePlan? {
    val row = RestoreRows.selectAll().where { (RestoreRows.id eq id) and active() }.singleOrNull() ?: return null
    val content = versionService.contentInTransaction(id, version) ?: return null
    val activeBlueprints = loadActiveBlueprints()
    val blueprint = activeBlueprints.firstOrNull { it.id == row[RestoreRows.blueprintId].value }
        ?: throw BadRequestException("The entity's blueprint is not active")
    val identifier = row[RestoreRows.identifier]
    // The version may name the entity itself under the identifier it had then (a self-relation, a team's own name).
    val shape = withOwnIdentifierRenamed(StoredShape(content.document, content.team), blueprint, content.identifier, identifier)
    val request = EntityRequest(
        blueprint = blueprint.identifier,
        identifier = identifier,
        title = content.title,
        icon = content.icon,
        team = shape.team,
        properties = shape.document.properties,
        relations = shape.document.relations,
    )
    val hijacked = if (content.identifier == identifier) {
        emptyList()
    } else {
        fun judged(exists: TargetExists) = entityFindings(content.document, blueprint.definition, exists, content.team)
        newFindings(judged { target, entity -> target != blueprint.identifier || entity != identifier }, judged { _, _ -> true })
            .map { it.copy(message = "In this version '$identifier' is another entity; that identifier now belongs to this entity itself") }
    }
    return RestorePlan(row, request, row.toEventState(), activeBlueprints, blueprint, hijacked)
}
