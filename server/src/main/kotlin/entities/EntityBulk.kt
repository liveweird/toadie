package ch.nokillswit.entities

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.MAX_BLUEPRINT_IDENTIFIER_LENGTH
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.blueprints.containsNonFiniteNumber
import ch.nokillswit.infra.importing.requireBatchSize
import ch.nokillswit.plugins.API_MAX_JSON_DEPTH
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * Bulk change of ONE field across entities of ONE blueprint (2.38.0, `.claude/docs/port-data-model.md`
 * "Bulk change"): `POST /api/v1/entities/bulk-change` + `/check`, any authenticated user (the entity
 * shared-workspace rule — no admin gate). The wire types and the request-level rules live here; the
 * PURE per-row planner is `entities/EntityBulkPlan.kt`; the effectful orchestration (the read ledger,
 * the writes) is `entities/EntityBulkService.kt`. There is deliberately no bulk-log table: the run's
 * server-minted `bulkId` rides each row's history event and audit line only.
 */

/** The request member naming the targets — the 200-entry cap is the ontology imports' (`MAX_IMPORT_DOCUMENTS`), one request, no paging. */
private const val BULK_FIELD_ENTITIES = "entities"

/** An ADD/REMOVE `value` names at most this many items (a longer one is a request-level `400`, REST and MCP alike). */
internal const val MAX_BULK_ITEMS = 1_000

/** `before`/`after` ride a result only up to this many encoded characters each; beyond it both are withheld (`valuesOmitted`). */
internal const val MAX_BULK_VALUE_CHARS = 2_000

/** The longest valid `field`: the `properties.` prefix plus a blueprint-grammar id — a longer one is refused before any database read. */
internal const val MAX_BULK_FIELD_CHARS = "properties.".length + MAX_BLUEPRINT_IDENTIFIER_LENGTH

/** The blueprint-identifier charset (`blueprints/BlueprintValidation.kt`) behind `properties.<id>` / `relations.<id>`;`team` aside. */
private val BULK_FIELD_REGEX = Regex("(properties|relations)\\.[A-Za-z0-9@_.:/=-]+")

@Serializable
enum class EntityBulkOperation { SET, CLEAR, ADD, REMOVE }

@Serializable
enum class EntityBulkStatus { UPDATED, UNCHANGED, INVALID, STALE, ERROR }

/** One target: the entity [id] and, when the client read it, the `updatedAt` it saw (a different stored stamp makes the row `STALE`). */
@Serializable
data class EntityBulkTarget(val id: UInt, val updatedAt: Long? = null)

@Serializable
data class EntityBulkChangeRequest(
    val blueprint: String,
    /** `properties.<id>`, `relations.<id>` or `team` — the findings/history path grammar. */
    val field: String,
    val operation: EntityBulkOperation,
    /** SET: the new value (any JSON). ADD/REMOVE: a non-empty array of items. CLEAR: absent. */
    val value: JsonElement? = null,
    val entities: List<EntityBulkTarget>,
)

@Serializable
data class EntityBulkResult(
    val id: UInt,
    val identifier: String? = null,
    val title: String? = null,
    val status: EntityBulkStatus,
    val message: String? = null,
    val findings: List<EntityFinding>? = null,
    /** The stored write-version stamp after this row's outcome (the new one for `UPDATED`); absent when the entity is gone. */
    val updatedAt: Long? = null,
    val before: JsonElement? = null,
    val after: JsonElement? = null,
    /** True when `before`/`after` exceeded [MAX_BULK_VALUE_CHARS] and were withheld. */
    val valuesOmitted: Boolean? = null,
)

@Serializable
data class EntityBulkChangeResponse(
    /** The run's identifier (real run only) — also the `bulkId` param of each written row's history event and its audit line. */
    val bulkId: String? = null,
    val results: List<EntityBulkResult>,
)

/**
 * 2.46.0 discovery for the SPA: the request of `POST /api/v1/entities/bulk-change/stale-fields` — which keys the [entities] (ids, 1..200,
 * distinct, of [blueprint]) still store that the blueprint no longer declares. Names and counts only, never a value.
 */
@Serializable
data class EntityBulkStaleFieldsRequest(val blueprint: String, val entities: List<UInt>)

/** One undeclared key: the findings-grammar [field] and how many of the selected entities store it. */
@Serializable
data class EntityBulkStaleField(val field: String, val entities: Int)

@Serializable
data class EntityBulkStaleFieldsResponse(
    val fields: List<EntityBulkStaleField>,
    /** True when more than [MAX_BULK_STALE_FIELDS] undeclared keys exist: [fields] is the first (by name) of them, not the whole set. */
    val truncated: Boolean,
)

/** At most this many undeclared fields are listed (sorted by name) — a blueprint rewritten wholesale must not bloat the answer. */
internal const val MAX_BULK_STALE_FIELDS = 100

/**
 * The undeclared `properties.<id>` / `relations.<id>` keys [stored] (the entities of [blueprint] among them) still hold, each with the
 * number of entities holding it (an explicit `null` value counts: the key is stored), sorted by field name and capped at
 * [MAX_BULK_STALE_FIELDS] (`truncated` says the cap bit). A computed property's id is undeclared here too — a stored key shadowed
 * by one is exactly what a clear sheds.
 */
internal fun staleFieldsOf(
    stored: Collection<StoredEntity>,
    blueprint: String,
    definition: BlueprintDefinition,
): EntityBulkStaleFieldsResponse {
    val counts = sortedMapOf<String, Int>()
    stored.filter { it.blueprint == blueprint }.forEach { entity ->
        val keys = entity.properties.keys.filter { it !in definition.schema.properties }.map { "properties.$it" } +
            entity.relations.keys.filter { it !in definition.relations }.map { "relations.$it" }
        keys.forEach { counts.merge(it, 1, Int::plus) }
    }
    return EntityBulkStaleFieldsResponse(
        counts.entries.take(MAX_BULK_STALE_FIELDS).map { EntityBulkStaleField(it.key, it.value) },
        truncated = counts.size > MAX_BULK_STALE_FIELDS,
    )
}

/** One committed row, handed to the route's audit callback right after its transaction committed. */
internal data class EntityBulkCommit(val id: UInt, val blueprint: String, val identifier: String, val field: String, val bulkId: String)

/** Which part of the entity a [ResolvedBulkField] addresses. */
enum class BulkSection { PROPERTIES, RELATIONS, TEAM }

/**
 * The field a bulk change addresses, resolved against the blueprint: [listLike] fields accept ADD/REMOVE. [undeclared] marks the ONE
 * exception to "the field must be declared now" (2.46.0): a CLEAR of a `properties.<id>` / `relations.<id>` key the blueprint no
 * longer declares (a computed property's id included — a stored key shadowed by one), which is how a stale entity sheds it.
 */
internal data class ResolvedBulkField(
    val path: String,
    val section: BulkSection,
    val key: String?,
    val listLike: Boolean,
    val undeclared: Boolean = false,
)

/**
 * The key one [EntityWriteKind.BULK_CLEAR_UNDECLARED] write sheds — what confines the strictness exception inside
 * `EntityService.applyUpdate` instead of trusting its caller: under the write lock the request must be the STORED row minus exactly this
 * key ([requirePureClear]), and the lenient gate applies only while the key is still undeclared in the CURRENT blueprint
 * ([isUndeclaredIn]); a re-declared key is judged strictly, like the ordinary CLEAR of a declared field.
 */
data class UndeclaredClear(val section: BulkSection, val key: String) {
    /** The planner's own test (`resolveBulkField`): a computed property's id is not in the schema, so it is undeclared too. */
    fun isUndeclaredIn(definition: BlueprintDefinition): Boolean = when (section) {
        BulkSection.PROPERTIES -> key !in definition.schema.properties
        BulkSection.RELATIONS -> key !in definition.relations
        BulkSection.TEAM -> false
    }

    /**
     * Refuses ([BadRequestException], a per-row INVALID) a [request] that is not [stored] with this key dropped and nothing else
     * changed: the envelope fields, the other keys and their values must be the stored ones (an explicit `null` is an absent key).
     */
    internal fun requirePureClear(stored: EntityEventState, request: EntityRequest) {
        fun JsonObject.present() = filterValues { it != JsonNull }
        fun JsonObject.without(dropped: Boolean) = JsonObject(if (dropped) present() - key else present())
        val expected = EntityDocument(
            stored.document.properties.without(section == BulkSection.PROPERTIES),
            stored.document.relations.without(section == BulkSection.RELATIONS),
        )
        val pure = request.identifier == stored.identifier && request.title == stored.title && request.icon == stored.icon &&
            request.team.takeUnless { it is JsonNull } == stored.team.takeUnless { it is JsonNull } &&
            request.toDocument() == expected
        if (!pure) throw BadRequestException("a clear of a key the blueprint no longer declares may change nothing else")
    }
}

/** A request that passed every request-level rule, with its field resolved against the blueprint's CURRENT definition. */
internal data class ResolvedBulkChange(
    val blueprint: String,
    val definition: BlueprintDefinition,
    val field: ResolvedBulkField,
    val operation: EntityBulkOperation,
    val value: JsonElement?,
)

/**
 * The target rules both bulk endpoints share (the change and the "no longer declared" discovery): a bounded `blueprint`, 1..200
 * distinct entity ids. Checked first, so a bad request costs nothing.
 */
internal fun requireBulkTargets(blueprint: String, ids: List<UInt>) {
    if (blueprint.length !in 1..MAX_BLUEPRINT_IDENTIFIER_LENGTH) {
        throw BadRequestException("blueprint must be 1-$MAX_BLUEPRINT_IDENTIFIER_LENGTH characters")
    }
    requireBulkIds(ids)
}

/** The batch rules of every bulk write (2.73.0: the bulk review shares them, having no blueprint): 1..200 distinct entity ids. */
internal fun requireBulkIds(ids: List<UInt>) {
    if (ids.isEmpty()) throw BadRequestException("$BULK_FIELD_ENTITIES must have at least 1 entry")
    requireBatchSize(ids.size, BULK_FIELD_ENTITIES)
    if (ids.toSet().size != ids.size) throw BadRequestException("$BULK_FIELD_ENTITIES must not name the same entity twice")
}

/**
 * The request-SHAPE rules that need no database: bounded `blueprint` and grammar-valid `field` (so a bad request costs nothing and
 * never echoes more than a fixed message), 1..200 targets, distinct ids, no negative stamp, the operation/value pairing of SET and
 * CLEAR and a bounded value. Run by the service for both endpoints, AFTER the route's guard and `receive` (401 wins).
 */
internal fun requireBulkShape(request: EntityBulkChangeRequest) {
    requireBulkTargets(request.blueprint, request.entities.map { it.id })
    if (request.field.length > MAX_BULK_FIELD_CHARS) {
        throw BadRequestException("field must be at most $MAX_BULK_FIELD_CHARS characters")
    }
    if (request.field != "team" && !BULK_FIELD_REGEX.matches(request.field)) throw BadRequestException(FIELD_FORM_MESSAGE)
    if (request.entities.any { (it.updatedAt ?: 0L) < 0 }) throw BadRequestException("updatedAt must not be negative")
    val value = request.value
    when (request.operation) {
        EntityBulkOperation.SET -> if (value == null) throw BadRequestException("SET needs a value")
        EntityBulkOperation.CLEAR -> if (value != null) throw BadRequestException("CLEAR takes no value")
        EntityBulkOperation.ADD, EntityBulkOperation.REMOVE -> {
            if (value !is JsonArray || value.isEmpty()) throw BadRequestException("${request.operation} needs a non-empty array of items")
            if (value.size > MAX_BULK_ITEMS) throw BadRequestException("${request.operation} takes at most $MAX_BULK_ITEMS items")
        }
    }
    // BEFORE the encode below: kotlinx refuses to encode a literal like `1e999`, which would be a 500 instead of this request-level 400.
    if (value != null && value.containsNonFiniteNumber()) throw BadRequestException("value must not contain a number that is not finite")
    // The MCP tool's body scan allows 512 levels (`MCP_MAX_JSON_DEPTH`); a stored value must stay re-PUT-able through REST, so the REST
    // depth (the body wraps `value` in one object) binds here too — the same verdict for both surfaces.
    if (value != null && value.nestsDeeperThan(API_MAX_JSON_DEPTH - 1)) {
        throw BadRequestException("value must not be nested deeper than ${API_MAX_JSON_DEPTH - 1} levels")
    }
    if (value != null && blueprintJson.encodeToString(value).toByteArray(Charsets.UTF_8).size > MAX_ENTITY_DOCUMENT_BYTES) {
        throw BadRequestException("value must be at most $MAX_ENTITY_DOCUMENT_BYTES bytes")
    }
}

/** Whether this value holds more than [levels] nested objects/arrays (stops at the limit, so the recursion is bounded by it). */
private fun JsonElement.nestsDeeperThan(levels: Int): Boolean = when (this) {
    is JsonObject -> levels < 1 || values.any { it.nestsDeeperThan(levels - 1) }
    is JsonArray -> levels < 1 || any { it.nestsDeeperThan(levels - 1) }
    else -> false
}

/**
 * The field against [definition]: declared (a computed property and an Inherited blueprint's `team` are never writable), and the
 * operation fitting it (ADD/REMOVE only on a list — an `array` property, a `many` relation, `team`). Every refusal is a request-level
 * `400`: the same verdict for every row, so it is never a per-row status.
 */
internal fun resolveBulkChange(request: EntityBulkChangeRequest, definition: BlueprintDefinition): ResolvedBulkChange {
    val field = resolveBulkField(request.field, definition, request.operation)
    val listOnly = request.operation == EntityBulkOperation.ADD || request.operation == EntityBulkOperation.REMOVE
    if (listOnly && !field.listLike) {
        throw BadRequestException("${request.operation} only applies to a list field; '${field.path}' is not one")
    }
    return ResolvedBulkChange(request.blueprint, definition, field, request.operation, request.value)
}

private fun resolveBulkField(path: String, definition: BlueprintDefinition, operation: EntityBulkOperation): ResolvedBulkField = when {
    path == "team" -> {
        if (isInherited(definition)) {
            throw BadRequestException("team is computed on this blueprint (Inherited ownership) and cannot be changed")
        }
        ResolvedBulkField(path, BulkSection.TEAM, null, listLike = true)
    }
    path.startsWith("properties.") -> {
        val id = path.removePrefix("properties.")
        val declared = definition.schema.properties[id]
        when {
            declared != null -> ResolvedBulkField(path, BulkSection.PROPERTIES, id, listLike = declared.type == "array")
            operation == EntityBulkOperation.CLEAR ->
                ResolvedBulkField(path, BulkSection.PROPERTIES, id, listLike = false, undeclared = true)
            else -> throw BadRequestException(undeclaredMessage(BulkSection.PROPERTIES, id, definition))
        }
    }
    path.startsWith("relations.") -> {
        val id = path.removePrefix("relations.")
        val declared = definition.relations[id]
        when {
            declared != null -> ResolvedBulkField(path, BulkSection.RELATIONS, id, listLike = declared.many)
            operation == EntityBulkOperation.CLEAR ->
                ResolvedBulkField(path, BulkSection.RELATIONS, id, listLike = false, undeclared = true)
            else -> throw BadRequestException(undeclaredMessage(BulkSection.RELATIONS, id, definition))
        }
    }
    else -> throw BadRequestException(FIELD_FORM_MESSAGE)
}

/** The `400` text for an undeclared key — the one text for a non-CLEAR operation and for a CLEAR no selected entity stores. */
internal fun undeclaredMessage(section: BulkSection, id: String, definition: BlueprintDefinition): String = when {
    section == BulkSection.RELATIONS -> "'$id' is not a declared relation"
    id in computedPropertyIds(definition) -> "'$id' is a computed property and cannot be changed"
    else -> "'$id' is not a declared property"
}

/** The request-level `400` of an undeclared CLEAR no selected entity of the blueprint stores: nothing to clear, no oracle for the key. */
internal fun requireStoredSomewhere(change: ResolvedBulkChange, stored: Collection<StoredEntity>) {
    val field = change.field
    if (!field.undeclared) return
    if (stored.none { it.blueprint == change.blueprint && it.storesKey(field) }) {
        throw BadRequestException(undeclaredMessage(field.section, field.key.orEmpty(), change.definition))
    }
}

/** Whether the STORED document holds [field]'s key at all (any value, an explicit `null` included). */
internal fun StoredEntity.storesKey(field: ResolvedBulkField): Boolean = when (field.section) {
    BulkSection.PROPERTIES -> field.key in properties
    BulkSection.RELATIONS -> field.key in relations
    BulkSection.TEAM -> team != null
}

private const val FIELD_FORM_MESSAGE = "field must be 'team', 'properties.<id>' or 'relations.<id>'"

/** The field's STORED value on [entity] (explicit null is the same absence as a missing key), null when absent. */
internal fun StoredEntity.fieldValue(field: ResolvedBulkField): JsonElement? =
    when (field.section) {
        BulkSection.PROPERTIES -> properties[field.key]
        BulkSection.RELATIONS -> relations[field.key]
        BulkSection.TEAM -> team
    }.takeUnless { it is JsonNull }

/**
 * The field's value after [operation] ([value] per the request), null = the key is dropped. SET replaces, CLEAR drops; ADD appends
 * the items not yet present (set-like, order-preserving, the value's own duplicates collapsed) and leaves the field untouched when
 * there is nothing to add; REMOVE drops the listed items and drops the key when none is left (untouched when none matched). A
 * non-list stored value (a team stored as a bare string) counts as the one-item list it is.
 */
internal fun applyBulkOperation(existing: JsonElement?, operation: EntityBulkOperation, value: JsonElement?): JsonElement? {
    val items: List<JsonElement> = (value as? JsonArray).orEmpty()
    val current = when (existing) {
        null -> emptyList()
        is JsonArray -> existing.toList()
        else -> listOf(existing)
    }
    // Hash-set membership (order still comes from the lists): ADD/REMOVE stay linear however long the stored list and the value are.
    return when (operation) {
        EntityBulkOperation.SET -> value
        EntityBulkOperation.CLEAR -> null
        EntityBulkOperation.ADD -> {
            val present = current.toHashSet()
            val added = items.distinct().filterNot { it in present }
            if (added.isEmpty()) existing else JsonArray(current + added)
        }
        EntityBulkOperation.REMOVE -> {
            val dropped = items.toHashSet()
            val remaining = current.filterNot { it in dropped }
            when {
                remaining.size == current.size -> existing
                remaining.isEmpty() -> null
                else -> JsonArray(remaining)
            }
        }
    }
}

/** [entity] with the field set to [newValue] (null drops the key) as the PUT-shaped request the ordinary strict write takes. */
internal fun StoredEntity.withField(field: ResolvedBulkField, newValue: JsonElement?): EntityRequest {
    fun JsonObject.with(key: String): JsonObject =
        JsonObject(toMutableMap().also { if (newValue == null) it.remove(key) else it[key] = newValue })
    return EntityRequest(
        blueprint = blueprint,
        identifier = identifier,
        title = title,
        icon = icon,
        team = if (field.section == BulkSection.TEAM) newValue else team,
        properties = if (field.section == BulkSection.PROPERTIES) properties.with(field.key.orEmpty()) else properties,
        relations = if (field.section == BulkSection.RELATIONS) relations.with(field.key.orEmpty()) else relations,
    )
}
