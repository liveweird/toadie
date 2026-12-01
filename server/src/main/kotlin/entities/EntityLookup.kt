package ch.nokillswit.entities

import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.infra.db.currentOntologyRevision
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.LowerCase
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.stringParam
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

// Identity lookups the MCP endpoint needs (2.15.0), kept as extension functions in a sibling
// file — the `EntitySync.kt` idiom — so `EntityService` stays under detekt's LargeClass threshold.

/**
 * Resolve `(blueprint, identifier)` to an entity id — the lookup (both sides folded by PostgreSQL `lower()`,
 * never Kotlin `lowercase()`) the V28 partial
 * unique index enforces (`LOWER(identifier)` scoped to `blueprint_id`), joined against the owning
 * blueprint's OWN identifier the same way. A soft-deleted entity, a soft-deleted blueprint, or the
 * same identifier under a DIFFERENT blueprint all answer `null`.
 */
suspend fun EntityService.findByIdentity(blueprint: String, identifier: String): UInt? =
    suspendTransaction(database) {
        EntityService.Entities
            .join(
                BlueprintService.Blueprints,
                JoinType.INNER,
                onColumn = EntityService.Entities.blueprintId,
                otherColumn = BlueprintService.Blueprints.id,
            )
            .selectAll()
            .where {
                (LowerCase(BlueprintService.Blueprints.identifier) eq LowerCase(stringParam(blueprint))) and
                    (LowerCase(EntityService.Entities.identifier) eq LowerCase(stringParam(identifier))) and
                    active() and
                    activeBlueprints()
            }
            .map { it[EntityService.Entities.id].value }
            .singleOrNull()
    }

/** An entity's id with its blueprint's and its own identifier in the STORED spelling (see [findStoredIdentity]). */
class StoredEntityIdentity(val id: UInt, val blueprint: String, val identifier: String)

/**
 * [findByIdentity]'s lookup (the same lower-casing and the same active entity + active blueprint filter), but selecting the THREE scalar
 * columns only — never the `document` — so it is no content read and needs no ledger reservation. Answers the stored spelling of both
 * identifiers, which a caller that matched case-insensitively echoes back. The SQL text is constant.
 */
suspend fun EntityService.findStoredIdentity(blueprint: String, identifier: String): StoredEntityIdentity? =
    suspendTransaction(database) {
        EntityService.Entities
            .join(
                BlueprintService.Blueprints,
                JoinType.INNER,
                onColumn = EntityService.Entities.blueprintId,
                otherColumn = BlueprintService.Blueprints.id,
            )
            .select(EntityService.Entities.id, BlueprintService.Blueprints.identifier, EntityService.Entities.identifier)
            .where {
                (LowerCase(BlueprintService.Blueprints.identifier) eq LowerCase(stringParam(blueprint))) and
                    (LowerCase(EntityService.Entities.identifier) eq LowerCase(stringParam(identifier))) and
                    active() and
                    activeBlueprints()
            }
            .map {
                StoredEntityIdentity(
                    it[EntityService.Entities.id].value,
                    it[BlueprintService.Blueprints.identifier],
                    it[EntityService.Entities.identifier],
                )
            }
            .singleOrNull()
    }

/** Whether an ACTIVE entity holds [id] — a one-column lookup (no document decode, no computed properties, no read ledger). */
suspend fun EntityService.exists(id: UInt): Boolean =
    suspendTransaction(database) {
        EntityService.Entities.select(EntityService.Entities.id)
            .where { (EntityService.Entities.id eq id) and active() }
            .singleOrNull() != null
    }

/** The V39 ontology-revision counter, read outside any lock (`.claude/docs/persistence.md` "Ontology revision (V39)"). */
suspend fun EntityService.ontologyRevision(): Long = suspendTransaction(database) { currentOntologyRevision() }
