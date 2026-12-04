package ch.nokillswit

import ch.nokillswit.blueprints.ArrayItems
import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.entities.BulkRowPlan
import ch.nokillswit.entities.EntityBulkChangeRequest
import ch.nokillswit.entities.EntityBulkOperation
import ch.nokillswit.entities.EntityBulkStaleField
import ch.nokillswit.entities.EntityFinding
import ch.nokillswit.entities.BulkSection
import ch.nokillswit.entities.EntityDocument
import ch.nokillswit.entities.EntityEventState
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.MAX_BULK_ITEMS
import ch.nokillswit.entities.MAX_BULK_STALE_FIELDS
import ch.nokillswit.entities.UndeclaredClear
import ch.nokillswit.plugins.API_MAX_JSON_DEPTH
import ch.nokillswit.entities.newFindings
import ch.nokillswit.entities.requireStoredSomewhere
import ch.nokillswit.entities.staleFieldsOf
import ch.nokillswit.entities.EntityBulkStatus
import ch.nokillswit.entities.EntityBulkTarget
import ch.nokillswit.entities.EntityImportBlueprint
import ch.nokillswit.entities.EntityImportSnapshot
import ch.nokillswit.entities.MAX_BULK_VALUE_CHARS
import ch.nokillswit.entities.ResolvedBulkChange
import ch.nokillswit.entities.StoredEntity
import ch.nokillswit.entities.applyBulkOperation
import ch.nokillswit.entities.planEntityBulkChange
import ch.nokillswit.entities.requireBulkShape
import ch.nokillswit.entities.resolveBulkChange
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.measureTime

/**
 * The pure bulk-change planner (`entities/EntityBulk.kt` + `EntityBulkPlan.kt`): the request-level rules, every operation's
 * semantics, and one case per classification step in its documented order. No database.
 */
class EntityBulkPlanTest {

    private val bp = "svc"

    private val definition = BlueprintDefinition(
        schema = BlueprintSchema(
            properties = mapOf(
                "tier" to PropertyDefinition(type = "string", enum = listOf(JsonPrimitive("gold"), JsonPrimitive("silver"))),
                "tags" to PropertyDefinition(type = "array", items = ArrayItems(type = "string")),
                "n" to PropertyDefinition(type = "number"),
                "note" to PropertyDefinition(type = "string", maxLength = 20),
                "doc" to PropertyDefinition(type = "string", format = "markdown"),
            ),
            required = listOf("tier"),
        ),
        relations = mapOf(
            "owner" to RelationDefinition(title = "Owner", target = bp, required = false, many = false),
            "peers" to RelationDefinition(title = "Peers", target = bp, required = false, many = true),
        ),
    )

    private val inheritedDefinition = definition.copy(ownership = OwnershipDefinition(type = "Inherited", path = "owner"))

    private fun json(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject(block)

    private fun list(vararg items: String): JsonArray = buildJsonArray { items.forEach { add(it) } }

    private fun snapshot(documentBytes: Long = 0L, bytes: Map<UInt, Long> = emptyMap()) = EntityImportSnapshot(
        blueprints = listOf(
            EntityImportBlueprint(1u, bp, definition),
            EntityImportBlueprint(2u, SYSTEM_TEAM_BLUEPRINT, BlueprintDefinition()),
        ),
        identifiersByBlueprint = mapOf(
            1u to listOf("a" to 10u, "b" to 11u, "c" to 12u),
            2u to listOf("alpha" to 20u, "beta" to 21u),
        ),
        total = 5L,
        countsByBlueprint = mapOf(1u to 3L, 2u to 2L),
        documentBytes = documentBytes,
        bytesById = bytes,
    )

    private fun entity(
        id: UInt,
        properties: JsonObject = json { put("tier", "gold") },
        relations: JsonObject = JsonObject(emptyMap()),
        team: JsonElement? = null,
        blueprint: String = bp,
        updatedAt: Long = 100L + id.toLong(),
    ) = StoredEntity(id, blueprint, "ent-$id", "Entity $id", null, team, properties, relations, updatedAt)

    private fun request(
        field: String,
        operation: EntityBulkOperation,
        value: JsonElement? = null,
        entities: List<EntityBulkTarget> = listOf(EntityBulkTarget(1u)),
    ) = EntityBulkChangeRequest(bp, field, operation, value, entities)

    private fun change(
        field: String,
        operation: EntityBulkOperation,
        value: JsonElement? = null,
        def: BlueprintDefinition = definition,
    ): ResolvedBulkChange = resolveBulkChange(request(field, operation, value), def)

    private fun plan(
        change: ResolvedBulkChange,
        stored: List<StoredEntity>,
        targets: List<EntityBulkTarget> = stored.map { EntityBulkTarget(it.id) },
        snapshot: EntityImportSnapshot = snapshot(),
        workspaceBytes: Long = 1_000_000L,
    ): List<BulkRowPlan> = planEntityBulkChange(targets, stored.associateBy { it.id }, change, snapshot, workspaceBytes)

    private fun single(change: ResolvedBulkChange, stored: StoredEntity, target: EntityBulkTarget = EntityBulkTarget(stored.id)) =
        plan(change, listOf(stored), listOf(target)).single()

    // ---- request-level rules -------------------------------------------------------------------------------------------------

    @Test
    fun `the request shape rules each refuse with a 400`() {
        fun refused(request: EntityBulkChangeRequest) = assertFailsWith<BadRequestException> { requireBulkShape(request) }
        refused(request("team", EntityBulkOperation.CLEAR, entities = emptyList()))
        refused(request("team", EntityBulkOperation.CLEAR, entities = List(201) { EntityBulkTarget(it.toUInt()) }))
        refused(request("team", EntityBulkOperation.CLEAR, entities = listOf(EntityBulkTarget(1u), EntityBulkTarget(1u, 5L))))
        refused(request("team", EntityBulkOperation.CLEAR, entities = listOf(EntityBulkTarget(1u, -1L))))
        refused(request("properties.n", EntityBulkOperation.SET, value = null))
        refused(request("properties.n", EntityBulkOperation.CLEAR, value = JsonPrimitive(1)))
        refused(request("properties.tags", EntityBulkOperation.ADD, value = null))
        refused(request("properties.tags", EntityBulkOperation.ADD, value = JsonArray(emptyList())))
        refused(request("properties.tags", EntityBulkOperation.REMOVE, value = JsonPrimitive("x")))
        refused(request("properties.note", EntityBulkOperation.SET, value = JsonPrimitive("x".repeat(300 * 1024))))
        val atTheCap = List(200) { EntityBulkTarget(it.toUInt()) }
        requireBulkShape(request("properties.tags", EntityBulkOperation.ADD, value = list("x"), entities = atTheCap))
    }

    @Test
    fun `the field must be declared, writable and fit the operation`() {
        fun refused(field: String, operation: EntityBulkOperation, value: JsonElement? = null, def: BlueprintDefinition = definition) =
            assertFailsWith<BadRequestException> { resolveBulkChange(request(field, operation, value), def) }
        refused("title", EntityBulkOperation.SET, JsonPrimitive("x"))
        refused("properties.unknown", EntityBulkOperation.SET, JsonPrimitive("x"))
        refused("relations.unknown", EntityBulkOperation.SET, JsonPrimitive("x"))
        val calculated = ch.nokillswit.blueprints.CalculationPropertyDefinition(title = "D", calculation = ".x", type = "string")
        val withCalculation = definition.copy(calculationProperties = mapOf("derived" to calculated))
        refused("properties.derived", EntityBulkOperation.SET, JsonPrimitive("x"), def = withCalculation)
        refused("properties.derived", EntityBulkOperation.ADD, list("x"), def = withCalculation)
        refused("team", EntityBulkOperation.CLEAR, def = inheritedDefinition)
        refused("properties.tier", EntityBulkOperation.ADD, list("gold"))
        refused("properties.n", EntityBulkOperation.REMOVE, list("1"))
        refused("relations.owner", EntityBulkOperation.ADD, list("a"))
        // the list-capable fields accept ADD/REMOVE
        change("properties.tags", EntityBulkOperation.ADD, list("x"))
        change("relations.peers", EntityBulkOperation.REMOVE, list("a"))
        change("team", EntityBulkOperation.ADD, list("alpha"))
    }

    // ---- the operations --------------------------------------------------------------------------------------------------------

    @Test
    fun `SET replaces and CLEAR drops`() {
        assertEquals(JsonPrimitive("silver"), applyBulkOperation(JsonPrimitive("gold"), EntityBulkOperation.SET, JsonPrimitive("silver")))
        assertEquals(JsonPrimitive("silver"), applyBulkOperation(null, EntityBulkOperation.SET, JsonPrimitive("silver")))
        assertNull(applyBulkOperation(JsonPrimitive("gold"), EntityBulkOperation.CLEAR, null))
    }

    @Test
    fun `ADD is set-like and order-preserving, and leaves a field with nothing to add untouched`() {
        assertEquals(list("a", "b", "c"), applyBulkOperation(list("a", "b"), EntityBulkOperation.ADD, list("c", "a", "c")))
        assertEquals(list("x"), applyBulkOperation(null, EntityBulkOperation.ADD, list("x", "x")))
        val untouched = list("a", "b")
        assertEquals(untouched, applyBulkOperation(untouched, EntityBulkOperation.ADD, list("b", "a")))
        // a bare string (a team stored as a scalar) counts as the one-item list it is
        assertEquals(list("alpha", "beta"), applyBulkOperation(JsonPrimitive("alpha"), EntityBulkOperation.ADD, list("beta")))
        assertEquals(JsonPrimitive("alpha"), applyBulkOperation(JsonPrimitive("alpha"), EntityBulkOperation.ADD, list("alpha")))
    }

    @Test
    fun `REMOVE drops the listed items and the key once the list is empty`() {
        assertEquals(list("a", "c"), applyBulkOperation(list("a", "b", "c"), EntityBulkOperation.REMOVE, list("b", "z")))
        assertNull(applyBulkOperation(list("a", "b"), EntityBulkOperation.REMOVE, list("b", "a")))
        val untouched = list("a")
        assertEquals(untouched, applyBulkOperation(untouched, EntityBulkOperation.REMOVE, list("z")))
        assertNull(applyBulkOperation(null, EntityBulkOperation.REMOVE, list("z")))
    }

    // ---- the classification steps, in order ------------------------------------------------------------------------------------

    @Test
    fun `step 1 - a target that is no longer active is STALE`() {
        val change = change("properties.tier", EntityBulkOperation.SET, JsonPrimitive("silver"))
        val row = plan(change, emptyList(), listOf(EntityBulkTarget(99u))).single().row
        assertEquals(EntityBulkStatus.STALE, row.status)
        assertEquals(99u, row.id)
        assertNull(row.identifier)
        assertNull(row.updatedAt)
    }

    @Test
    fun `step 2 - an entity of another blueprint is INVALID`() {
        val row = single(change("properties.tier", EntityBulkOperation.SET, JsonPrimitive("silver")), entity(1u, blueprint = "other")).row
        assertEquals(EntityBulkStatus.INVALID, row.status)
        assertTrue(row.message!!.contains("other"), row.message!!)
    }

    @Test
    fun `step 3 - a client stamp that differs from the stored one is STALE and a matching one proceeds`() {
        val change = change("properties.tier", EntityBulkOperation.SET, JsonPrimitive("silver"))
        val stored = entity(1u)
        val stale = single(change, stored, EntityBulkTarget(1u, stored.updatedAt - 1)).row
        assertEquals(EntityBulkStatus.STALE, stale.status)
        assertEquals(stored.updatedAt, stale.updatedAt)
        assertEquals(EntityBulkStatus.UPDATED, single(change, stored, EntityBulkTarget(1u, stored.updatedAt)).row.status)
        // the stamp check outranks UNCHANGED: a stale view of an unchanged row is still STALE
        val noop = change("properties.tier", EntityBulkOperation.SET, JsonPrimitive("gold"))
        assertEquals(EntityBulkStatus.STALE, single(noop, stored, EntityBulkTarget(1u, 1L)).row.status)
    }

    @Test
    fun `step 4 - no difference is UNCHANGED, even when the entity would otherwise fail validation`() {
        val stale = entity(1u, properties = json { put("tier", "bronze") }) // already violates the enum
        val row = single(change("properties.tags", EntityBulkOperation.REMOVE, list("z")), stale).row
        assertEquals(EntityBulkStatus.UNCHANGED, row.status)
        assertEquals(stale.updatedAt, row.updatedAt)
        fun unchanged(change: ResolvedBulkChange, stored: StoredEntity) =
            assertEquals(EntityBulkStatus.UNCHANGED, single(change, stored).row.status)
        unchanged(change("properties.tier", EntityBulkOperation.SET, JsonPrimitive("gold")), entity(1u))
        unchanged(change("properties.n", EntityBulkOperation.CLEAR), entity(1u))
        unchanged(change("team", EntityBulkOperation.ADD, list("alpha")), entity(1u, team = list("alpha")))
        // a pure reorder is nothing worth a write (the history would record none)
        val tagged = entity(1u, properties = json { put("tier", "gold"); put("tags", list("a", "b")) })
        unchanged(change("properties.tags", EntityBulkOperation.SET, list("b", "a")), tagged)
    }

    @Test
    fun `step 5 - the PUT shape rules refuse the after-document`() {
        val long = entity(1u, team = JsonPrimitive("alpha"))
        val row = single(change("team", EntityBulkOperation.SET, JsonPrimitive("x".repeat(101))), long).row
        assertEquals(EntityBulkStatus.INVALID, row.status)
        assertTrue(row.message!!.contains("team"), row.message!!)
        assertNull(row.findings)
    }

    @Test
    fun `step 6 - findings over the whole after-document are INVALID and carry the findings`() {
        val enumBreak = single(change("properties.tier", EntityBulkOperation.SET, JsonPrimitive("bronze")), entity(1u)).row
        assertEquals(listOf("ENUM_MISMATCH"), enumBreak.findings!!.map { it.code })
        assertEquals(EntityBulkStatus.INVALID, enumBreak.status)

        val requiredClear = single(change("properties.tier", EntityBulkOperation.CLEAR), entity(1u)).row
        assertEquals(listOf("REQUIRED_MISSING"), requiredClear.findings!!.map { it.code })

        val danglingRelation = single(change("relations.owner", EntityBulkOperation.SET, JsonPrimitive("ghost")), entity(1u)).row
        assertEquals(listOf("RELATION_TARGET_MISSING"), danglingRelation.findings!!.map { it.code })

        val missingTeam = single(change("team", EntityBulkOperation.ADD, list("nobody")), entity(1u)).row
        assertEquals(listOf("TEAM_TARGET_MISSING"), missingTeam.findings!!.map { it.code })

        // an unrelated pre-existing violation also refuses the row: a bulk write is an ordinary strict write
        val alreadyBroken = entity(1u, properties = json { put("tier", "gold"); put("note", "x".repeat(40)) })
        val row = single(change("properties.n", EntityBulkOperation.SET, JsonPrimitive(3)), alreadyBroken).row
        assertEquals(EntityBulkStatus.INVALID, row.status)
        assertEquals("properties.note", row.findings!!.single().field)
    }

    @Test
    fun `step 7 - the running workspace byte budget refuses the rows that do not fit, in request order`() {
        val change = change("properties.note", EntityBulkOperation.SET, JsonPrimitive("0123456789"))
        val entities = listOf(entity(1u), entity(2u), entity(3u))
        val ledger = snapshot(documentBytes = 100L, bytes = mapOf(1u to 30L, 2u to 30L, 3u to 30L))
        // each write grows its row by well under 100 bytes; a budget of 130 admits one growth only
        val rows = plan(change, entities, snapshot = ledger, workspaceBytes = 140L).map { it.row.status }
        assertEquals(listOf(EntityBulkStatus.UPDATED, EntityBulkStatus.INVALID, EntityBulkStatus.INVALID), rows)
        assertTrue(plan(change, entities, snapshot = ledger, workspaceBytes = 140L)[1].row.message!!.contains("workspace is full"))
        assertTrue(plan(change, entities, snapshot = ledger).all { it.row.status == EntityBulkStatus.UPDATED })
    }

    @Test
    fun `step 8 - UPDATED carries the full after-document, the stamp to expect and before and after`() {
        val stored = entity(
            1u,
            properties = json { put("tier", "gold"); put("tags", list("a")) },
            relations = json { put("peers", list("a")) },
        )
        val plan = single(change("properties.tags", EntityBulkOperation.ADD, list("b")), stored) as BulkRowPlan.Write
        assertEquals(EntityBulkStatus.UPDATED, plan.row.status)
        assertEquals(stored.updatedAt, plan.expectedUpdatedAt)
        assertEquals(list("a"), plan.row.before)
        assertEquals(list("a", "b"), plan.row.after)
        assertEquals(list("a", "b"), plan.request.properties["tags"])
        assertEquals("gold", (plan.request.properties["tier"] as JsonPrimitive).content, "untouched fields ride along")
        assertEquals(list("a"), plan.request.relations["peers"])
        assertEquals("ent-1", plan.request.identifier)
        assertNull(plan.request.sourceUrl)
    }

    @Test
    fun `CLEAR on a relation and on team drops the key`() {
        val owned = entity(1u, relations = json { put("owner", "a") }, team = JsonPrimitive("alpha"))
        val relation = single(change("relations.owner", EntityBulkOperation.CLEAR), owned) as BulkRowPlan.Write
        assertTrue("owner" !in relation.request.relations)
        assertNull(relation.row.after)
        assertEquals(JsonPrimitive("a"), relation.row.before)
        val team = single(change("team", EntityBulkOperation.CLEAR), owned) as BulkRowPlan.Write
        assertNull(team.request.team)
    }

    @Test
    fun `an explicit JSON null stored value reads as absent`() {
        val withNull = entity(1u, properties = json { put("tier", "gold"); put("n", JsonNull) })
        assertEquals(EntityBulkStatus.UNCHANGED, single(change("properties.n", EntityBulkOperation.CLEAR), withNull).row.status)
    }

    @Test
    fun `before and after beyond the cap are withheld with valuesOmitted`() {
        val big = "y".repeat(MAX_BULK_VALUE_CHARS + 10)
        val row = single(change("properties.doc", EntityBulkOperation.SET, JsonPrimitive(big)), entity(1u)).row
        assertEquals(EntityBulkStatus.UPDATED, row.status)
        assertNull(row.before)
        assertNull(row.after)
        assertEquals(true, row.valuesOmitted)
        val small = single(change("properties.doc", EntityBulkOperation.SET, JsonPrimitive("short")), entity(1u)).row
        assertNull(small.valuesOmitted)
    }

    @Test
    fun `results keep request order across mixed outcomes`() {
        val change = change("properties.tier", EntityBulkOperation.SET, JsonPrimitive("silver"))
        val stored = listOf(entity(1u), entity(2u, properties = json { put("tier", "silver") }), entity(3u, blueprint = "other"))
        val order = listOf(3u, 2u, 1u, 9u).map { EntityBulkTarget(it) }
        val rows = plan(change, stored, order).map { it.row }
        assertEquals(listOf(3u, 2u, 1u, 9u), rows.map { it.id })
        assertEquals(
            listOf(EntityBulkStatus.INVALID, EntityBulkStatus.UNCHANGED, EntityBulkStatus.UPDATED, EntityBulkStatus.STALE),
            rows.map { it.status },
        )
    }

    // ---- 2.46.0: clearing a key the blueprint no longer declares ---------------------------------------------------------------

    private val calculated = ch.nokillswit.blueprints.CalculationPropertyDefinition(title = "D", calculation = ".x", type = "string")
    private val withCalculation = definition.copy(calculationProperties = mapOf("derived" to calculated))

    @Test
    fun `only a CLEAR may name a key the blueprint no longer declares - every other operation keeps its 400`() {
        val property = change("properties.ghost", EntityBulkOperation.CLEAR).field
        assertTrue(property.undeclared)
        assertEquals("ghost", property.key)
        assertTrue(change("relations.gone", EntityBulkOperation.CLEAR).field.undeclared)
        // a computed id is not in schema.properties either: a stored key shadowed by it can be cleared, never set
        assertTrue(change("properties.derived", EntityBulkOperation.CLEAR, def = withCalculation).field.undeclared)
        // a declared field is never flagged, and team never is
        assertTrue(!change("properties.note", EntityBulkOperation.CLEAR).field.undeclared)
        assertTrue(!change("relations.owner", EntityBulkOperation.CLEAR).field.undeclared)
        assertTrue(!change("team", EntityBulkOperation.CLEAR).field.undeclared)
        val setMessage = assertFailsWith<BadRequestException> { change("properties.ghost", EntityBulkOperation.SET, JsonPrimitive("x")) }
        assertEquals("'ghost' is not a declared property", setMessage.message)
        assertEquals(
            "'derived' is a computed property and cannot be changed",
            assertFailsWith<BadRequestException> {
                change("properties.derived", EntityBulkOperation.SET, JsonPrimitive("x"), def = withCalculation)
            }.message,
        )
        assertEquals(
            "'gone' is not a declared relation",
            assertFailsWith<BadRequestException> { change("relations.gone", EntityBulkOperation.ADD, list("a")) }.message,
        )
        assertFailsWith<BadRequestException> { change("properties.ghost", EntityBulkOperation.REMOVE, list("a")) }
        assertFailsWith<BadRequestException> { change("team", EntityBulkOperation.CLEAR, def = inheritedDefinition) }
    }

    @Test
    fun `an undeclared CLEAR no selected entity of the blueprint stores is the request-level 400 of today`() {
        val ghost = change("properties.ghost", EntityBulkOperation.CLEAR)
        val holds = entity(1u, properties = json { put("tier", "gold"); put("ghost", "x") })
        requireStoredSomewhere(ghost, listOf(entity(2u), holds))
        val none = assertFailsWith<BadRequestException> { requireStoredSomewhere(ghost, listOf(entity(1u), entity(2u))) }
        assertEquals("'ghost' is not a declared property", none.message)
        // an entity of ANOTHER blueprint holding the key does not count
        assertFailsWith<BadRequestException> {
            requireStoredSomewhere(ghost, listOf(entity(1u), holds.copy(blueprint = "other")))
        }
        // any value counts as stored, an explicit null and an empty list included
        requireStoredSomewhere(ghost, listOf(entity(3u, properties = json { put("tier", "gold"); put("ghost", JsonNull) })))
        requireStoredSomewhere(ghost, listOf(entity(3u, properties = json { put("tier", "gold"); put("ghost", JsonArray(emptyList())) })))
        // the relation twin, and the computed message for a shadowed key nobody stores
        val holdsRelation = entity(1u, relations = json { put("gone", "a") })
        requireStoredSomewhere(change("relations.gone", EntityBulkOperation.CLEAR), listOf(holdsRelation))
        assertEquals(
            "'derived' is a computed property and cannot be changed",
            assertFailsWith<BadRequestException> {
                requireStoredSomewhere(change("properties.derived", EntityBulkOperation.CLEAR, def = withCalculation), listOf(entity(1u)))
            }.message,
        )
        // a declared field is never subject to the stored-somewhere rule
        requireStoredSomewhere(change("properties.n", EntityBulkOperation.CLEAR), listOf(entity(1u)))
    }

    @Test
    fun `clearing an undeclared key is UPDATED, even for a null or empty value, and UNCHANGED where it is not stored`() {
        val ghost = change("properties.ghost", EntityBulkOperation.CLEAR)
        fun stored(id: UInt, value: JsonElement?) =
            entity(id, properties = json { put("tier", "gold"); value?.let { put("ghost", it) } })
        val rows = plan(
            ghost,
            listOf(stored(1u, JsonPrimitive("x")), stored(2u, JsonNull), stored(3u, JsonArray(emptyList())), stored(4u, null)),
        )
        assertEquals(
            listOf(EntityBulkStatus.UPDATED, EntityBulkStatus.UPDATED, EntityBulkStatus.UPDATED, EntityBulkStatus.UNCHANGED),
            rows.map { it.row.status },
        )
        val written = rows[1] as BulkRowPlan.Write
        assertTrue("ghost" !in written.request.properties, "the null-valued key is dropped from the document")
        assertEquals(JsonPrimitive("gold"), written.request.properties["tier"])
        // the relation twin
        val gone = change("relations.gone", EntityBulkOperation.CLEAR)
        val relation = single(gone, entity(1u, relations = json { put("gone", "a"); put("owner", "b") })) as BulkRowPlan.Write
        assertTrue("gone" !in relation.request.relations)
        assertEquals(JsonPrimitive("b"), relation.request.relations["owner"])
        assertEquals(EntityBulkStatus.UNCHANGED, single(gone, entity(1u)).row.status)
    }

    @Test
    fun `an undeclared CLEAR leaves the findings the stored entity already had and refuses only the ones it would add`() {
        val ghost = change("properties.ghost", EntityBulkOperation.CLEAR)
        // the stored entity ALSO breaks a length rule, a relation target and (via the ghost) the declared-property rule
        val stale = entity(
            1u,
            properties = json { put("tier", "gold"); put("note", "x".repeat(40)); put("ghost", "x") },
            relations = json { put("owner", "nobody") },
        )
        val written = single(ghost, stale) as BulkRowPlan.Write
        assertEquals(EntityBulkStatus.UPDATED, written.row.status)
        assertEquals(JsonPrimitive("x".repeat(40)), written.request.properties["note"], "the pre-existing violation is left alone")
        // the ordinary strict CLEAR of a declared key on the very same entity is still refused for those findings
        val strict = single(change("properties.n", EntityBulkOperation.SET, JsonPrimitive(3)), stale).row
        assertEquals(EntityBulkStatus.INVALID, strict.status)

        // a clear that ADDS a finding is refused: the schema's `required` names the key the clear drops
        val requiredGhost = definition.copy(schema = definition.schema.copy(required = definition.schema.required + "ghost"))
        val refused = single(change("properties.ghost", EntityBulkOperation.CLEAR, def = requiredGhost), entity(1u, properties = json {
            put("tier", "gold"); put("ghost", "x")
        })).row
        assertEquals(EntityBulkStatus.INVALID, refused.status)
        assertEquals(listOf("REQUIRED_MISSING"), refused.findings!!.map { it.code })
        assertEquals("properties.ghost", refused.findings!!.single().field)
    }

    @Test
    fun `newFindings keeps what the stored state did not have`() {
        val a = EntityFinding("X", "properties.a", "m")
        val b = EntityFinding("Y", "properties.b", "m")
        assertEquals(listOf(b), newFindings(listOf(a, b), listOf(a)))
        assertTrue(newFindings(listOf(a), listOf(a, b)).isEmpty())
        assertEquals(listOf(a), newFindings(listOf(a), emptyList()))
        // the same code and field with another message is a different finding
        val a2 = a.copy(message = "other")
        assertEquals(listOf(a2), newFindings(listOf(a2), listOf(a)))
    }

    @Test
    fun `the stale-fields discovery lists undeclared keys with counts, sorted, capped, ignoring other blueprints`() {
        val one = entity(
            1u,
            properties = json { put("tier", "gold"); put("zeta", "1"); put("alpha", JsonNull) },
            relations = json { put("gone", "a"); put("owner", "b") },
        )
        val two = entity(2u, properties = json { put("tier", "gold"); put("alpha", "2") })
        val foreign = entity(3u, properties = json { put("tier", "gold"); put("foreign", "3") }, blueprint = "other")
        val computedShadow = entity(4u, properties = json { put("tier", "gold"); put("derived", "d") })
        assertEquals(
            listOf(
                EntityBulkStaleField("properties.alpha", 2),
                EntityBulkStaleField("properties.zeta", 1),
                EntityBulkStaleField("relations.gone", 1),
            ),
            staleFieldsOf(listOf(one, two, foreign), bp, definition).fields,
        )
        assertFalse(staleFieldsOf(listOf(one, two, foreign), bp, definition).truncated)
        val shadowed = staleFieldsOf(listOf(computedShadow), bp, withCalculation).fields
        assertEquals(listOf(EntityBulkStaleField("properties.derived", 1)), shadowed)
        assertTrue(staleFieldsOf(listOf(entity(5u)), bp, definition).fields.isEmpty())
        val keys = (0 until 150).associate { "k%03d".format(it) to JsonPrimitive("v") } + ("tier" to JsonPrimitive("gold"))
        val wide = entity(6u, properties = JsonObject(keys))
        val answer = staleFieldsOf(listOf(wide), bp, definition)
        val capped = answer.fields
        assertEquals(MAX_BULK_STALE_FIELDS, capped.size)
        assertEquals("properties.k000", capped.first().field)
        assertEquals("properties.k099", capped.last().field)
        assertTrue(answer.truncated, "150 undeclared keys exceed the cap of $MAX_BULK_STALE_FIELDS")
        val atCap = (0 until MAX_BULK_STALE_FIELDS).associate { "k%03d".format(it) to JsonPrimitive("v") }
        val exact = entity(7u, properties = JsonObject(atCap))
        assertFalse(staleFieldsOf(listOf(exact), bp, definition).truncated, "exactly the cap is not truncated")
    }

    // ---- 2.46.0 review round --------------------------------------------------------------------------------------------------

    @Test
    fun `an undeclared CLEAR never shows the stored value, preview and result alike`() {
        val ghost = change("properties.ghost", EntityBulkOperation.CLEAR)
        val row = single(ghost, entity(1u, properties = json { put("tier", "gold"); put("ghost", "secret-value") })).row
        assertEquals(EntityBulkStatus.UPDATED, row.status)
        assertNull(row.before)
        assertNull(row.after)
        assertEquals(true, row.valuesOmitted)
        // a refused row withholds it too
        val requiredGhost = definition.copy(schema = definition.schema.copy(required = definition.schema.required + "ghost"))
        val refused = single(
            change("properties.ghost", EntityBulkOperation.CLEAR, def = requiredGhost),
            entity(1u, properties = json { put("tier", "gold"); put("ghost", "secret-value") }),
        ).row
        assertEquals(EntityBulkStatus.INVALID, refused.status)
        assertNull(refused.before)
        assertEquals(true, refused.valuesOmitted)
        // the relation twin: identifiers are values too
        val relation = single(change("relations.gone", EntityBulkOperation.CLEAR), entity(1u, relations = json { put("gone", "a") })).row
        assertNull(relation.before)
        assertEquals(true, relation.valuesOmitted)
        // a DECLARED clear keeps showing its values
        assertEquals(JsonPrimitive("x"), single(change("properties.note", EntityBulkOperation.CLEAR), entity(1u, json {
            put("tier", "gold"); put("note", "x")
        })).row.before)
    }

    @Test
    fun `an ADD or REMOVE value names at most MAX_BULK_ITEMS items, and the nesting is the REST depth`() {
        fun shape(operation: EntityBulkOperation, value: JsonElement) = requireBulkShape(request("properties.tags", operation, value))
        val atCap = JsonArray(List(MAX_BULK_ITEMS) { JsonPrimitive("t$it") })
        val overCap = JsonArray(List(MAX_BULK_ITEMS + 1) { JsonPrimitive("t$it") })
        shape(EntityBulkOperation.ADD, atCap)
        shape(EntityBulkOperation.REMOVE, atCap)
        assertFailsWith<BadRequestException> { shape(EntityBulkOperation.ADD, overCap) }
        assertFailsWith<BadRequestException> { shape(EntityBulkOperation.REMOVE, overCap) }
        // SET is not an item list: its bound is the byte cap, not the item cap
        requireBulkShape(request("properties.tags", EntityBulkOperation.SET, overCap))
        // a value nested deeper than the REST body allows (one wrapper level) is refused for every surface sharing the rule
        fun nested(levels: Int): JsonElement = (1 until levels).fold<Int, JsonElement>(JsonArray(listOf(JsonPrimitive(1)))) { inner, _ ->
            JsonArray(listOf(inner))
        }
        requireBulkShape(request("properties.n", EntityBulkOperation.SET, nested(API_MAX_JSON_DEPTH - 1)))
        assertFailsWith<BadRequestException> {
            requireBulkShape(request("properties.n", EntityBulkOperation.SET, nested(API_MAX_JSON_DEPTH)))
        }
        assertFailsWith<BadRequestException> {
            requireBulkShape(request("properties.n", EntityBulkOperation.SET, nested(500)))
        }
    }

    @Test
    fun `ADD and REMOVE stay linear on a large stored list`() {
        val stored = JsonArray(List(300_000) { JsonPrimitive("item-$it") })
        val items = JsonArray(List(MAX_BULK_ITEMS) { JsonPrimitive("item-${it * 250}") })
        val fresh = JsonArray(List(MAX_BULK_ITEMS) { JsonPrimitive("new-$it") })
        // the quadratic form was ~3e8 JsonElement comparisons per call; the hash-set form is a few milliseconds
        val took = measureTime {
            assertEquals(stored.size + MAX_BULK_ITEMS, (applyBulkOperation(stored, EntityBulkOperation.ADD, fresh) as JsonArray).size)
            assertEquals(stored, applyBulkOperation(stored, EntityBulkOperation.ADD, items))
            assertEquals(stored.size - MAX_BULK_ITEMS, (applyBulkOperation(stored, EntityBulkOperation.REMOVE, items) as JsonArray).size)
        }
        assertTrue(took.inWholeSeconds < 5, "ADD/REMOVE over 300k stored items took $took")
        // order and set-likeness are the old semantics
        assertEquals(list("a", "c"), applyBulkOperation(list("a", "b", "c"), EntityBulkOperation.REMOVE, list("b", "b")))
    }

    @Test
    fun `an undeclared clear is pure only when the request is the stored row minus that key`() {
        val key = UndeclaredClear(BulkSection.PROPERTIES, "ghost")
        val stored = entity(
            1u,
            properties = json { put("tier", "gold"); put("ghost", "x"); put("note", JsonNull) },
            relations = json { put("owner", "b") },
            team = JsonPrimitive("alpha"),
        )
        val document = EntityDocument(stored.properties, stored.relations)
        val state = EntityEventState(stored.identifier, stored.title, stored.icon, stored.team, document, null)
        fun request(
            properties: JsonObject = json { put("tier", "gold") },
            relations: JsonObject = json { put("owner", "b") },
            title: String = stored.title,
            team: JsonElement? = stored.team,
        ) = EntityRequest(
            blueprint = bp, identifier = stored.identifier, title = title, team = team, properties = properties, relations = relations,
        )
        key.requirePureClear(state, request()) // the exact row minus the key (a null-valued key counts as absent)
        assertFailsWith<BadRequestException> { key.requirePureClear(state, request(properties = json { put("tier", "silver") })) }
        val extra = json { put("tier", "gold"); put("extra", 1) }
        assertFailsWith<BadRequestException> { key.requirePureClear(state, request(properties = extra)) }
        val kept = json { put("tier", "gold"); put("ghost", "x") }
        assertFailsWith<BadRequestException> { key.requirePureClear(state, request(properties = kept)) }
        assertFailsWith<BadRequestException> { key.requirePureClear(state, request(relations = JsonObject(emptyMap()))) }
        assertFailsWith<BadRequestException> { key.requirePureClear(state, request(title = "Renamed")) }
        assertFailsWith<BadRequestException> { key.requirePureClear(state, request(team = null)) }
        // the key is judged undeclared against the CURRENT definition only
        assertTrue(key.isUndeclaredIn(definition))
        assertTrue(!key.copy(key = "tier").isUndeclaredIn(definition))
        assertTrue(UndeclaredClear(BulkSection.RELATIONS, "gone").isUndeclaredIn(definition))
        assertTrue(!UndeclaredClear(BulkSection.RELATIONS, "owner").isUndeclaredIn(definition))
    }
}
