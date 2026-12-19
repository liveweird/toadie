package ch.nokillswit.entities

import ch.nokillswit.audit.audit
import ch.nokillswit.infra.importing.ImportMutation
import ch.nokillswit.infra.importing.ImportMutationKind

/**
 * `entity.created`/`entity.updated`, `import: true` — emitted from the committed pass-1
 * mutation. Extracted from `EntityRoutes.kt` (MCP groundwork, 2.15.0) so the future MCP
 * entity-import endpoint can reuse it unchanged, passing `"clientId" to <id>` as [extra] instead
 * of duplicating this per-mutation-kind audit shape.
 */
internal fun auditImportedEntityMutation(callerId: UInt, mutation: ImportMutation, vararg extra: Pair<String, Any?>) {
    when (mutation.kind) {
        ImportMutationKind.CREATED -> audit(
            "entity.created",
            "byUserId" to callerId.toLong(),
            "entityId" to mutation.id.toLong(),
            "blueprint" to mutation.blueprint,
            "identifier" to mutation.identifier,
            "import" to true,
            *extra,
        )
        ImportMutationKind.UPDATED -> audit(
            "entity.updated",
            "byUserId" to callerId.toLong(),
            "entityId" to mutation.id.toLong(),
            "blueprint" to mutation.blueprint,
            "identifier" to mutation.identifier,
            "import" to true,
            *extra,
        )
    }
}

/**
 * `entity.deleted` — the one field set shared by `DELETE /api/v1/entities/{id}` and the MCP
 * `delete_entity` tool (which appends `"clientId" to <id>` as [extra]). Call it only after the
 * delete's [EntityDeleteResult.affected] was verified, exactly as both callers do.
 */
internal fun auditEntityDeleted(callerId: UInt, entityId: UInt, result: EntityDeleteResult, vararg extra: Pair<String, Any?>) {
    audit(
        "entity.deleted",
        "byUserId" to callerId.toLong(),
        "entityId" to entityId.toLong(),
        "blueprint" to result.blueprint,
        "identifier" to result.identifier,
        *extra,
    )
}

/**
 * `entity.updated`, `bulk: true` — one per row the entity bulk change committed (`entities/EntityBulkService.kt`), emitted from the
 * per-row `onCommitted` callback. Carries the run's `bulkId` and the `field` path, NEVER the value (the audit rule: no document
 * contents). The dry-run (`/check`) and the rows that were not written audit nothing. The MCP `bulk_change_entities` tool (2.46.0)
 * passes `"clientId" to <id>` as [extra], like the other MCP writes.
 */
internal fun auditBulkChangedEntity(callerId: UInt, commit: EntityBulkCommit, vararg extra: Pair<String, Any?>) {
    audit(
        "entity.updated",
        "byUserId" to callerId.toLong(),
        "entityId" to commit.id.toLong(),
        "blueprint" to commit.blueprint,
        "identifier" to commit.identifier,
        "bulk" to true,
        "bulkId" to commit.bulkId,
        "field" to commit.field,
        *extra,
    )
}

/**
 * One committed row of a smart source sync (2.65.0, `POST /api/v1/entity-sources/{key}/sync`): the ordinary `entity.created` /
 * `entity.updated` (`import: true` for a take or a create) / `entity.deleted` event of the write, plus `sourceSync: true` and the run's
 * `syncId`. A kept-local review and an unlink are `entity.updated` without `import`. NEVER the address, the document or a value —
 * the location is identified by nothing but the run.
 */
internal fun auditSyncCommit(callerId: UInt, syncId: String, commit: SyncCommit) {
    val extra = arrayOf<Pair<String, Any?>>("sourceSync" to true, "syncId" to syncId)
    when (commit) {
        is SyncCommit.Imported -> auditImportedEntityMutation(callerId, commit.mutation, *extra)
        is SyncCommit.Updated -> audit(
            "entity.updated",
            "byUserId" to callerId.toLong(),
            "entityId" to commit.id.toLong(),
            "blueprint" to commit.blueprint,
            "identifier" to commit.identifier,
            *extra,
        )
        is SyncCommit.Deleted -> auditEntityDeleted(callerId, commit.id, commit.result, *extra)
    }
}

/**
 * `entity.reviewed` (2.72.0): someone marked an entity as reviewed. Ids and names only — the entity's identity, never a value. A row of a
 * bulk mark carries `bulk` and the run's `bulkId`; the MCP surface would pass `"clientId" to <id>` as [extra].
 */
internal fun auditReviewedEntity(
    callerId: UInt,
    entityId: UInt,
    result: EntityReviewMarkResult,
    bulkId: String? = null,
    vararg extra: Pair<String, Any?>,
) {
    audit(
        "entity.reviewed",
        "byUserId" to callerId.toLong(),
        "entityId" to entityId.toLong(),
        "blueprint" to result.blueprint,
        "identifier" to result.identifier,
        *(if (bulkId == null) emptyArray() else arrayOf<Pair<String, Any?>>("bulk" to true, "bulkId" to bulkId)),
        *extra,
    )
}
