package ch.nokillswit.integration

import ch.nokillswit.authz.orNotFound
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityBulkChangeRequest
import ch.nokillswit.entities.EntityBulkChangeResponse
import ch.nokillswit.entities.EntityBulkOperation
import ch.nokillswit.entities.EntityBulkResult
import ch.nokillswit.entities.EntityBulkStatus
import ch.nokillswit.entities.EntityBulkTarget
import ch.nokillswit.entities.EntityImportRow
import ch.nokillswit.entities.auditBulkChangedEntity
import ch.nokillswit.entities.auditEntityDeleted
import ch.nokillswit.entities.auditImportedEntityMutation
import ch.nokillswit.entities.bulkChange
import ch.nokillswit.entities.bulkChangeCheck
import ch.nokillswit.entities.findByIdentity
import ch.nokillswit.entities.import
import ch.nokillswit.infra.importing.MAX_IMPORT_DOCUMENTS
import ch.nokillswit.infra.importing.OntologyImportStatus
import io.ktor.server.plugins.BadRequestException
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The four WRITE tools — registered for EVERY integration key (2.15.0+) so `tools/list` always
 * shows the full catalogue (twelve tools, fifteen while conformance is on), but refused with `FORBIDDEN` inside `guarded`'s `write = true`
 * gate unless the caller's key carries `write` scope (`.claude/docs/authorization.md` "Machine
 * integration clients"). Every write is attributed to the client's paired service account
 * ([ch.nokillswit.integration.writerId], V41), never to a human `users` row, and reuses the
 * ordinary [ch.nokillswit.entities.EntityService] entry points (`import`/`delete`/`update`, the last through the bulk change's own
 * planner) so it runs
 * under the SAME V28 lock protocol, findings rules, and ontology-revision bump as the REST
 * surface — there is no separate write path for MCP.
 */
internal fun Server.registerWriteTools(context: McpToolContext) {
    addUpsertEntity(context)
    addImportEntities(context)
    addBulkChangeEntities(context)
    addDeleteEntity(context)
}

private fun Server.addUpsertEntity(context: McpToolContext) {
    addTool(
        name = "upsert_entity",
        description = "Create or replace one Port entity document — create if new, replace in place if its " +
            "(blueprint, identifier) already exists.",
        inputSchema = objectSchema(
            mapOf(
                "document" to objectProp("The Port entity document, including its blueprint identifier"),
                "sourceUrl" to stringProp("An optional https source reference to stamp on the stored row"),
            ),
            required = listOf("document"),
        ),
        toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true),
    ) { request ->
        context.guarded("upsert_entity", write = true) {
            val document = request.requireObject("document")
            val sourceUrl = request.argString("sourceUrl")
            val callerId = context.principal.writerId()
            val clientId = context.principal.clientId.toLong()
            val rows = context.services.entities.import(
                listOf(document), callerId, replaceExisting = true, sourceUrl = sourceUrl,
            ) { mutation -> auditImportedEntityMutation(callerId, mutation, "clientId" to clientId) }
            entityUpsertResult(rows.single())
        }
    }
}

private fun entityUpsertResult(row: EntityImportRow): CallToolResult = when (row.status) {
    OntologyImportStatus.CREATED, OntologyImportStatus.UPDATED -> toolResult(
        buildJsonObject {
            row.id?.let { put("id", it.toString()) }
            row.blueprint?.let { put("blueprint", it) }
            row.identifier?.let { put("identifier", it) }
            put("status", row.status.name)
            row.findings?.let { put("findings", findingsJson(it)) }
        },
    )
    else -> toolError(
        row.status.name,
        row.message ?: "The entity was not stored",
        buildJsonObject { row.findings?.let { put("findings", findingsJson(it)) } },
    )
}

private fun Server.addImportEntities(context: McpToolContext) {
    addTool(
        name = "import_entities",
        description = "Bulk create/replace up to 200 Port entity documents in one call — report-and-skip, never all-or-nothing.",
        inputSchema = objectSchema(
            mapOf(
                "documents" to arrayOfObjectsProp(
                    "1-200 Port entity documents, each including its blueprint identifier",
                    1,
                    MAX_IMPORT_DOCUMENTS,
                ),
                "replaceExisting" to boolProp(
                    "Treat an existing (blueprint, identifier) document as an update rather than EXISTS (default false)",
                ),
                "sourceUrl" to stringProp("An optional https source reference stamped on every CREATED/UPDATED row"),
            ),
            required = listOf("documents"),
        ),
        toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true),
    ) { request ->
        context.guarded("import_entities", write = true) {
            val documents = request.argObjects("documents", 1, MAX_IMPORT_DOCUMENTS)
            val replaceExisting = request.argBool("replaceExisting")
            val sourceUrl = request.argString("sourceUrl")
            val callerId = context.principal.writerId()
            val rows = context.services.entities.import(documents, callerId, replaceExisting, sourceUrl) { mutation ->
                auditImportedEntityMutation(callerId, mutation, "clientId" to context.principal.clientId.toLong())
            }
            toolResult(importResultJson(rows))
        }
    }
}

private fun Server.addBulkChangeEntities(context: McpToolContext) {
    addTool(
        name = "bulk_change_entities",
        description = "Change ONE field (`properties.<id>`, `relations.<id>` or `team`) of up to 200 entities of ONE blueprint with " +
            "one operation — SET, CLEAR, ADD or REMOVE (list fields) — report-and-skip per row, never all-or-nothing. " +
            "`dryRun` is REQUIRED: true predicts every row and stores nothing; false writes each row as an ordinary strict " +
            "entity update (its own history event and audit line), refusing one that changed since you read it when its " +
            "`updatedAt` is given (STALE). CLEAR may also remove a key the blueprint no longer declares (refused only for " +
            "findings the entity did not already have). Run it with dryRun=true first. A real run whose full per-row result would " +
            "exceed the response size limit still succeeds and answers just `{bulkId, summary, truncated: true}` — read the rows " +
            "back with get_entity_history or list the entities.",
        inputSchema = objectSchema(
            mapOf(
                "blueprint" to stringProp("The blueprint identifier every target entity must belong to"),
                "field" to stringProp("`properties.<id>`, `relations.<id>` or `team`"),
                "operation" to stringProp(
                    "SET replaces (needs value), CLEAR removes (no value), " +
                        "ADD/REMOVE add/remove items of a list field (value: a non-empty array)",
                    enum = EntityBulkOperation.entries.map { it.name },
                ),
                "value" to anyProp("The new value (SET) or the items (ADD/REMOVE) — any JSON, typed by the field; absent for CLEAR"),
                "entities" to bulkTargetsProp(),
                "dryRun" to boolProp("REQUIRED. true = predict only, store nothing; false = write"),
            ),
            required = listOf("blueprint", "field", "operation", "entities", "dryRun"),
        ),
        toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = false),
    ) { request ->
        val notes = McpCallNotes()
        context.guarded("bulk_change_entities", write = true, notes) {
            val change = bulkChangeRequestOf(request)
            val dryRun = request.requireBool("dryRun")
            notes.dryRun = dryRun
            val callerId = context.principal.writerId()
            val clientId = context.principal.clientId.toLong()
            val response = if (dryRun) {
                context.services.entities.bulkChangeCheck(change)
            } else {
                context.services.entities.bulkChange(change, callerId) { commit ->
                    auditBulkChangedEntity(callerId, commit, "clientId" to clientId)
                }
            }
            // A committed run must never read as a refusal: when the rows do not fit, `guarded` answers this instead.
            if (!dryRun) notes.fallback = toolResult(bulkChangeTruncatedJson(response))
            toolResult(bulkChangeResultJson(response))
        }
    }
}

/** The tool's `entities` argument: 1..200 objects `{id, updatedAt?}`; the rules beyond that are the service's (`requireBulkShape`). */
private fun bulkTargetsProp(): JsonObject = buildJsonObject {
    put("type", "array")
    put("description", "1-200 target entities of the blueprint: `{id, updatedAt?}` — the `updatedAt` you read marks a changed row STALE")
    put(
        "items",
        buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put("id", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                    put("updatedAt", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                },
            )
            put("required", JsonArray(listOf(JsonPrimitive("id"))))
        },
    )
    put("minItems", 1)
    put("maxItems", MAX_IMPORT_DOCUMENTS)
}

private fun bulkChangeRequestOf(request: CallToolRequest): EntityBulkChangeRequest {
    val operation = request.requireString("operation").let { name ->
        EntityBulkOperation.entries.firstOrNull { it.name == name }
            ?: throw BadRequestException("operation must be one of ${EntityBulkOperation.entries.joinToString(", ")}")
    }
    val targets = request.argObjects("entities", 1, MAX_IMPORT_DOCUMENTS).mapIndexed { index, target ->
        val id = (target["id"] as? JsonPrimitive)?.content?.toUIntOrNull()
            ?: throw BadRequestException("entities[$index].id must be a non-negative integer")
        val updatedAt = target["updatedAt"]?.takeUnless { it is JsonNull }?.let {
            (it as? JsonPrimitive)?.content?.toLongOrNull() ?: throw BadRequestException("entities[$index].updatedAt must be an integer")
        }
        EntityBulkTarget(id, updatedAt)
    }
    return EntityBulkChangeRequest(
        blueprint = request.requireString("blueprint"),
        field = request.requireString("field"),
        operation = operation,
        value = request.argJson("value"),
        entities = targets,
    )
}

/** `{bulkId?, results, summary}` — each row the REST [EntityBulkResult] (absent members omitted), the summary a count per status. */
private fun bulkChangeResultJson(response: EntityBulkChangeResponse): JsonObject = buildJsonObject {
    response.bulkId?.let { put("bulkId", it) }
    put("results", JsonArray(response.results.map { blueprintJson.encodeToJsonElement(EntityBulkResult.serializer(), it) }))
    put("summary", bulkSummaryJson(response))
}

/** `{bulkId?, summary, truncated: true}` — the minimal success of a committed run whose rows exceed the response budget. */
internal fun bulkChangeTruncatedJson(response: EntityBulkChangeResponse): JsonObject = buildJsonObject {
    response.bulkId?.let { put("bulkId", it) }
    put("summary", bulkSummaryJson(response))
    put("truncated", true)
}

private fun bulkSummaryJson(response: EntityBulkChangeResponse): JsonObject {
    val counts = response.results.groupingBy { it.status }.eachCount()
    return buildJsonObject { EntityBulkStatus.entries.forEach { put(it.name, counts[it] ?: 0) } }
}

private fun Server.addDeleteEntity(context: McpToolContext) {
    addTool(
        name = "delete_entity",
        description = "Delete one Port entity by blueprint + identifier — refused (CONFLICT) while another entity still references it.",
        inputSchema = objectSchema(
            mapOf(
                "blueprint" to stringProp("The owning blueprint's identifier"),
                "identifier" to stringProp("The entity's identifier"),
            ),
            required = listOf("blueprint", "identifier"),
        ),
        toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = false),
    ) { request ->
        context.guarded("delete_entity", write = true) {
            val blueprint = request.requireString("blueprint")
            val identifier = request.requireString("identifier")
            val callerId = context.principal.writerId()
            val id = context.services.entities.findByIdentity(blueprint, identifier).orNotFound("Entity")
            val result = context.services.entities.delete(id, callerId)
            result.affected.orNotFound("Entity")
            auditEntityDeleted(callerId, id, result, "clientId" to context.principal.clientId.toLong())
            toolResult(
                buildJsonObject {
                    put("id", id.toString())
                    put("blueprint", result.blueprint)
                    put("identifier", result.identifier)
                    put("deleted", true)
                },
            )
        }
    }
}
