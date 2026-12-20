package ch.nokillswit

import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityDocument
import ch.nokillswit.entities.EntityEventState
import ch.nokillswit.entities.EntityVersionOrigin
import ch.nokillswit.entities.EntityWriteKind
import ch.nokillswit.entities.versionChangedFields
import ch.nokillswit.entities.versionOrigin
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The pure half of entity versions (2.70.0): [versionChangedFields] is the ONE predicate of "a write makes a version if and only if it
 * changes a stored field" and the timeline's `changedFields`, so its edge cases are pinned here without a database — kotlinx
 * `JsonElement` equality (key order irrelevant, array order and number spelling significant) is the contract it leans on.
 */
class EntityVersionsTest {

    private fun state(
        identifier: String = "e1",
        title: String = "T",
        icon: String? = null,
        team: JsonElement? = null,
        properties: JsonObject = JsonObject(emptyMap()),
        relations: JsonObject = JsonObject(emptyMap()),
        sourceUrl: String? = null,
    ) = EntityEventState(identifier, title, icon, team, EntityDocument(properties, relations), sourceUrl)

    private fun count(before: EntityEventState, after: EntityEventState) = versionChangedFields(before, after)

    @Test
    fun `an identical state changes nothing`() {
        val s = state(properties = buildJsonObject { put("a", 1) }, relations = buildJsonObject { put("peer", "x") })
        assertEquals(0, count(s, s.copy()))
    }

    @Test
    fun `each changed envelope field counts once`() {
        val before = state()
        assertEquals(1, count(before, before.copy(identifier = "e2")))
        assertEquals(1, count(before, before.copy(title = "U")))
        assertEquals(1, count(before, before.copy(icon = "Star")))
        assertEquals(1, count(before, before.copy(team = JsonPrimitive("core"))))
        assertEquals(4, count(before, before.copy(identifier = "e2", title = "U", icon = "Star", team = JsonPrimitive("core"))))
    }

    @Test
    fun `properties and relations count per key, an added or removed key included`() {
        val before = state(properties = buildJsonObject { put("a", 1); put("b", 2) }, relations = buildJsonObject { put("peer", "x") })
        val after = state(properties = buildJsonObject { put("a", 1); put("b", 3); put("c", 4) }, relations = buildJsonObject { })
        assertEquals(3, count(before, after), "b changed, c added, peer removed")
    }

    @Test
    fun `object key order is irrelevant, array order and number spelling are significant`() {
        val before = state(properties = buildJsonObject { put("a", 1); put("b", 2) })
        val reordered = state(properties = buildJsonObject { put("b", 2); put("a", 1) })
        assertEquals(0, count(before, reordered), "only the order of an object's keys moved")

        val list = state(properties = buildJsonObject { put("tags", JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b")))) })
        val swapped = state(properties = buildJsonObject { put("tags", JsonArray(listOf(JsonPrimitive("b"), JsonPrimitive("a")))) })
        assertEquals(1, count(list, swapped), "a reorder of a list is a stored change (History does not list it, a version does)")

        val one = state(properties = buildJsonObject { put("n", JsonPrimitive(1)) })
        val onePointZero = state(properties = buildJsonObject { put("n", JsonPrimitive(1.0)) })
        assertEquals(1, count(one, onePointZero), "1 and 1.0 are two stored texts")
        val nested = state(properties = buildJsonObject { put("o", buildJsonObject { put("x", 1); put("y", 2) }) })
        val nestedReordered = state(properties = buildJsonObject { put("o", buildJsonObject { put("y", 2); put("x", 1) }) })
        assertEquals(0, count(nested, nestedReordered), "key order is ignored at any depth")
    }

    @Test
    fun `an empty value, an explicit null and an absent key are three different stored states`() {
        val absent = state()
        val emptyList = state(properties = buildJsonObject { put("tags", JsonArray(emptyList())) })
        val explicitNull = state(properties = buildJsonObject { put("tags", JsonNull) })
        assertEquals(1, count(absent, emptyList), "[] versus absent is a stored change")
        assertEquals(1, count(absent, explicitNull), "an explicit null is not an absent key")
        assertEquals(1, count(emptyList, explicitNull))
    }

    @Test
    fun `a team reshaped from a string to a one-item list is a change`() {
        val string = state(team = JsonPrimitive("core"))
        val list = state(team = JsonArray(listOf(JsonPrimitive("core"))))
        assertEquals(1, count(string, list))
        assertEquals(1, count(state(), string), "set from nothing")
        assertEquals(0, count(list, list.copy()))
    }

    @Test
    fun `the source reference is envelope state and never counts`() {
        val before = state(sourceUrl = null)
        assertEquals(0, count(before, before.copy(sourceUrl = "https://example.com/e.json")))
        assertEquals(1, count(before, before.copy(sourceUrl = "https://example.com/e.json", title = "U")))
    }

    @Test
    fun `every write kind maps to the origin its version carries`() {
        assertEquals(EntityVersionOrigin.EDIT, EntityWriteKind.EDIT.versionOrigin())
        assertEquals(EntityVersionOrigin.SYNC, EntityWriteKind.SYNC.versionOrigin())
        assertEquals(EntityVersionOrigin.IMPORT, EntityWriteKind.IMPORT.versionOrigin())
        assertEquals(EntityVersionOrigin.IMPORT_DEFERRED, EntityWriteKind.IMPORT_DEFERRED.versionOrigin())
        assertEquals(EntityVersionOrigin.BULK, EntityWriteKind.BULK.versionOrigin())
        assertEquals(EntityVersionOrigin.BULK, EntityWriteKind.BULK_CLEAR_UNDECLARED.versionOrigin())
        // The two document-untouched kinds never store a version (their count is 0); the mapping only has to be total.
        assertEquals(EntityVersionOrigin.SYNC, EntityWriteKind.SYNC_KEPT_LOCAL.versionOrigin())
        assertEquals(EntityVersionOrigin.EDIT, EntityWriteKind.UNLINK.versionOrigin())
        // Exhaustive: a new write kind is not in this map, so it fails here until its origin is decided on purpose. CASCADE (the rename's
        // rewrite of a referrer) and BASELINE (V64's seed) are minted outside any write kind, so no kind may map to them.
        val expected = mapOf(
            EntityWriteKind.EDIT to EntityVersionOrigin.EDIT,
            EntityWriteKind.UNLINK to EntityVersionOrigin.EDIT,
            EntityWriteKind.SYNC to EntityVersionOrigin.SYNC,
            EntityWriteKind.SYNC_KEPT_LOCAL to EntityVersionOrigin.SYNC,
            EntityWriteKind.IMPORT to EntityVersionOrigin.IMPORT,
            EntityWriteKind.IMPORT_DEFERRED to EntityVersionOrigin.IMPORT_DEFERRED,
            EntityWriteKind.BULK to EntityVersionOrigin.BULK,
            EntityWriteKind.BULK_CLEAR_UNDECLARED to EntityVersionOrigin.BULK,
            EntityWriteKind.RESTORE to EntityVersionOrigin.RESTORE,
        )
        assertEquals(expected, EntityWriteKind.entries.associateWith { it.versionOrigin() })
        assertTrue(expected.values.none { it == EntityVersionOrigin.CASCADE || it == EntityVersionOrigin.BASELINE })
    }

    @Test
    fun `the wire names of the origin are the contract's`() {
        assertEquals(
            listOf("EDIT", "IMPORT", "IMPORT_DEFERRED", "SYNC", "BULK", "CASCADE", "BASELINE", "RESTORE"),
            EntityVersionOrigin.entries.map { it.name },
        )
        assertEquals("\"CASCADE\"", blueprintJson.encodeToString(EntityVersionOrigin.serializer(), EntityVersionOrigin.CASCADE))
    }
}
