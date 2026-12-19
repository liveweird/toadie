package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.CalculationPropertyDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityEventPageResponse
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityVersionField
import ch.nokillswit.entities.EntityVersionPageResponse
import ch.nokillswit.entities.EntityVersionSummary
import ch.nokillswit.entities.MAX_FIELD_ID_LENGTH
import ch.nokillswit.entities.parseEntityVersionField
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Field history (2.71.0): `GET /api/v1/entities/{id}/versions?field=` — one stored field's value in each stored version, projected in
 * SQL with every user-chosen string BOUND, newest first, with "changed here" measured against the nearest older STORED version.
 * Versions are made by the real write path; the odd documents (keys with quotes, dots, braces and unicode, a value `jsonb` refuses,
 * a team stored as a list) are planted straight into the version rows, below the API, because the write path would not accept them.
 * Also the `version` of a REST History entry (never in MCP).
 */
class EntityVersionFieldHistoryTest {

    private val service get() = TestEntities.service

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun blueprint(id: String, owner: UInt) {
        TestBlueprints.service.create(
            BlueprintRequest(
                identifier = id, title = "T",
                schema = BlueprintSchema(
                    properties = mapOf("tier" to PropertyDefinition(type = "number"), "name" to PropertyDefinition(type = "string")),
                ),
                calculationProperties = mapOf(
                    "double" to CalculationPropertyDefinition(title = "Double", type = "number", calculation = ".properties.tier * 2"),
                ),
            ),
            owner,
        )
    }

    private fun request(
        bp: String,
        id: String,
        tier: Int,
        name: String = "n",
        icon: String? = null,
        title: String = "T",
        team: String? = null,
    ) = EntityRequest(
        bp, id, title, icon = icon, team = team?.let { JsonPrimitive(it) },
        properties = buildJsonObject { put("tier", tier); put("name", name) },
    )

    private fun versionsPath(id: UInt) = "/api/v1/entities/$id/versions"

    private suspend fun HttpClient.history(id: UInt, field: String, query: String = ""): List<EntityVersionSummary> =
        historyPage(id, field, query).items

    private suspend fun HttpClient.historyPage(id: UInt, field: String, query: String = ""): EntityVersionPageResponse {
        val response = get("${versionsPath(id)}?pageSize=100$query") { url { parameters.append("field", field) } }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun plant(entityId: UInt, version: Int, document: String? = null, team: String? = null, clearTeam: Boolean = false) =
        TestEntityVersions.plant(entityId, version, document, team, clearTeam)

    private suspend fun unstore(entityId: UInt, version: Int) = TestEntityVersions.unstore(entityId, version)

    private fun doc(properties: String = "", relations: String = "") = """{"properties":{$properties},"relations":{$relations}}"""

    @Test
    fun `the field parameter names a stored field or nothing, and the id is kept whole`() {
        for (column in listOf("identifier", "title", "icon", "team")) {
            assertEquals(EntityVersionField(column, ""), parseEntityVersionField(column))
        }
        assertEquals(EntityVersionField("properties", "tier"), parseEntityVersionField("properties.tier"))
        assertEquals(EntityVersionField("relations", "owner"), parseEntityVersionField("relations.owner"))
        assertEquals("a.b.c", parseEntityVersionField("properties.a.b.c")?.id, "everything after the FIRST dot")
        assertEquals("properties.a.b.c", parseEntityVersionField("properties.a.b.c")?.path)
        assertEquals("a\"b'{x}ünï", parseEntityVersionField("properties.a\"b'{x}ünï")?.id)
        assertEquals("a".repeat(MAX_FIELD_ID_LENGTH), parseEntityVersionField("properties.${"a".repeat(MAX_FIELD_ID_LENGTH)}")?.id)
        for (bad in listOf(
            "", "foo", "properties", "properties.", "relations.", ".x", "sourceUrl", "Properties.x", "team.x", "identifier.x",
            "document", "blueprint", "properties.${"a".repeat(MAX_FIELD_ID_LENGTH + 1)}", "properties.a\u0000b",
        )) {
            assertNull(parseEntityVersionField(bad), bad.take(40))
        }
    }

    @Test
    fun `a property's value in each version, newest first, changed against the nearest older stored version`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vfield-prop")
        val user = TestUsers.seed(email, "pw", name = "Reader", role = UserRole.USER)
        val editor = TestUsers.seed(uniqueEmail("vfield-editor"), "pw", name = "Editor Person", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-vfield-prop")
        val id = unique("ent-vfield-prop")
        try {
            blueprint(bp, user)
            // v1 tier 1 / name n; v2 tier 2; v3 name x (tier unchanged); v4 tier 3
            val created = service.create(request(bp, id, 1), user)
            service.update(created.id, request(bp, id, 2), editor)
            service.update(created.id, request(bp, id, 2, name = "x"), user)
            service.update(created.id, request(bp, id, 3, name = "x"), user)

            val tier = client.history(created.id, "properties.tier")
            assertEquals(listOf(4, 3, 2, 1), tier.map { it.version })
            assertEquals(listOf(3, 2, 2, 1).map { JsonPrimitive(it) }, tier.map { it.fieldValue })
            assertEquals(listOf(true, false, true, false), tier.map { it.fieldChanged }, "the oldest stored version claims no change")
            assertTrue(tier.all { it.fieldPresent == true && it.fieldValueOmitted == null })
            // who and when ride along, exactly as in the timeline
            assertEquals(listOf("Reader", "Reader", "Editor Person", "Reader"), tier.map { it.userName })
            assertEquals(client.get(versionsPath(created.id)).body<EntityVersionPageResponse>().items.map { it.createdAt },
                tier.map { it.createdAt })

            val name = client.history(created.id, "properties.name")
            assertEquals(listOf("x", "x", "n", "n").map { JsonPrimitive(it) }, name.map { it.fieldValue })
            assertEquals(listOf(false, true, false, false), name.map { it.fieldChanged })

            // a page boundary never changes a flag: the first row of a page is compared with its older neighbour on the next one
            val firstOnly = client.get("${versionsPath(created.id)}?pageSize=1&page=1") {
                url { parameters.append("field", "properties.tier") }
            }
                .body<EntityVersionPageResponse>()
            assertEquals(listOf(true), firstOnly.items.map { it.fieldChanged })
            val pageTwo = client.get("${versionsPath(created.id)}?pageSize=2&page=2") {
                url { parameters.append("field", "properties.tier") }
            }
                .body<EntityVersionPageResponse>()
            assertEquals(4, pageTwo.total)
            assertEquals(listOf(2, 1), pageTwo.items.map { it.version })
            assertEquals(listOf(true, false), pageTwo.items.map { it.fieldChanged })
            val ascending = client.history(created.id, "properties.tier", "&sort=version")
            assertEquals(listOf(1, 2, 3, 4), ascending.map { it.version })
            assertEquals(listOf(false, true, false, true), ascending.map { it.fieldChanged })

            // a version removed in between is skipped: v4 (tier 3) now follows v2 (tier 2), v3 (name x) is gone
            unstore(created.id, 3)
            val skipped = client.history(created.id, "properties.name")
            assertEquals(listOf(4, 2, 1), skipped.map { it.version })
            assertEquals(
                listOf(true, false, false),
                skipped.map { it.fieldChanged },
                "x against n, compared with the nearest STORED older version",
            )
            unstore(created.id, 1)
            assertEquals(listOf(true, false), client.history(created.id, "properties.tier").map { it.fieldChanged },
                "the oldest stored version, whichever number it has, claims no change")
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `without the field parameter no field member appears, and the four members are absent rather than null`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vfield-plain")
        val user = TestUsers.seed(email, "pw", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-vfield-plain")
        val id = unique("ent-vfield-plain")
        try {
            blueprint(bp, user)
            val created = service.create(request(bp, id, 1), user)
            val plain = blueprintJson.parseToJsonElement(client.get(versionsPath(created.id)).bodyAsText()).jsonObject
            assertTrue(plain["items"]!!.let { it as JsonArray }.all { item ->
                listOf("fieldPresent", "fieldChanged", "fieldValue", "fieldValueOmitted").none { it in item.jsonObject }
            }, plain.toString())
            // a blank value is "not given", like every other optional query parameter
            val blank = client.get("${versionsPath(created.id)}?field=").body<EntityVersionPageResponse>()
            assertNull(blank.items.single().fieldPresent)

            val withField = blueprintJson.parseToJsonElement(
                client.get("${versionsPath(created.id)}?field=properties.tier").bodyAsText(),
            ).jsonObject["items"]!!.let { it as JsonArray }.single().jsonObject
            assertTrue("fieldValueOmitted" !in withField, "only ever true, never false or null: $withField")
            assertEquals(JsonPrimitive(1), withField["fieldValue"])
            assertTrue(withField.values.none { it is JsonNull }, withField.toString())
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `absent is not null, a key the blueprint never declared still reads, and a computed property is never a stored value`() =
        testApplication {
            usePostgresTestcontainer()
            val email = uniqueEmail("vfield-absent")
            val user = TestUsers.seed(email, "pw", role = UserRole.USER)
            val client = authedClient(email, "pw")
            val bp = unique("bp-vfield-absent")
            val id = unique("ent-vfield-absent")
            try {
                blueprint(bp, user)
                val created = service.create(request(bp, id, 1), user)
                service.update(created.id, request(bp, id, 2), user)
                service.update(created.id, request(bp, id, 3), user)
                service.update(created.id, request(bp, id, 4), user)
                plant(created.id, 1, doc("\"ghost\":\"boo\",\"zero\":0"))
                plant(created.id, 2, doc("\"ghost\":null,\"zero\":null"))
                plant(created.id, 3, doc("\"zero\":false"))
                plant(created.id, 4, doc("\"zero\":\"\""))

                val ghost = client.history(created.id, "properties.ghost")
                // newest first: v4 absent, v3 absent, v2 explicit null, v1 "boo"
                assertEquals(listOf(false, false, true, true), ghost.map { it.fieldPresent })
                assertEquals(listOf(null, null, null, JsonPrimitive("boo")), ghost.map { it.fieldValue.takeUnless { v -> v is JsonNull } })
                // an explicit null and a missing key are ONE "not set", as in the comparison: only boo -> null changes
                assertEquals(listOf(false, false, true, false), ghost.map { it.fieldChanged }, "boo -> null changed; null -> absent not")
                val raw = blueprintJson.parseToJsonElement(
                    client.get("${versionsPath(created.id)}?field=properties.ghost").bodyAsText(),
                ).jsonObject["items"]!!.let { it as JsonArray }.map { it.jsonObject }
                assertTrue("fieldValue" in raw[2] && raw[2]["fieldValue"] is JsonNull, "an explicit null is sent as null")
                assertTrue("fieldValue" !in raw[0], "a missing key sends no fieldValue")

                // 0, false, "" and null are four different values
                val zero = client.history(created.id, "properties.zero")
                assertEquals(listOf(JsonPrimitive(""), JsonPrimitive(false), null, JsonPrimitive(0)),
                    zero.map { it.fieldValue.takeUnless { v -> v is JsonNull } })
                assertEquals(listOf(true, true, true, false), zero.map { it.fieldChanged })

                // a computed property is evaluated at read time and never stored: no version holds it
                val double = client.history(created.id, "properties.double")
                assertTrue(double.none { it.fieldPresent == true } && double.none { it.fieldValue != null }, double.toString())
                assertTrue(double.none { it.fieldChanged == true })

                // 1 and 1.0 are different texts
                plant(created.id, 3, doc("\"zero\":1"))
                plant(created.id, 4, doc("\"zero\":1.0"))
                assertEquals(true, client.history(created.id, "properties.zero").first().fieldChanged)
            } finally {
                TestEntities.remove(id)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `identifier, title, icon and team read from their own columns, a team as a string or as a list`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vfield-env")
        val user = TestUsers.seed(email, "pw", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-vfield-env")
        val id = unique("ent-vfield-env")
        val renamed = unique("ent-vfield-renamed")
        try {
            blueprint(bp, user)
            val created = service.create(request(bp, id, 1), user)
            service.update(created.id, request(bp, id, 1, icon = "Star", title = "Second"), user)
            service.update(created.id, request(bp, renamed, 1, icon = "Star", title = "Second"), user)
            service.update(created.id, request(bp, renamed, 1, title = "Second"), user)

            val identifier = client.history(created.id, "identifier")
            assertEquals(listOf(renamed, renamed, id, id).map { JsonPrimitive(it) }, identifier.map { it.fieldValue })
            assertEquals(listOf(false, true, false, false), identifier.map { it.fieldChanged })
            val title = client.history(created.id, "title")
            assertEquals(listOf("Second", "Second", "Second", "T").map { JsonPrimitive(it) }, title.map { it.fieldValue })
            assertEquals(listOf(false, false, true, false), title.map { it.fieldChanged })

            // icon, newest first: unset, Star, Star, unset
            val icon = client.history(created.id, "icon")
            assertEquals(listOf(false, true, true, false), icon.map { it.fieldPresent })
            assertEquals(listOf(null, JsonPrimitive("Star"), JsonPrimitive("Star"), null), icon.map { it.fieldValue })
            assertEquals(listOf(true, false, true, false), icon.map { it.fieldChanged })

            // team: none, a string, a list, a list in another order, the string again
            plant(created.id, 1, clearTeam = true)
            plant(created.id, 2, team = "\"payments\"")
            plant(created.id, 3, team = "[\"payments\",\"core\"]")
            plant(created.id, 4, team = "[\"core\",\"payments\"]")
            val team = client.history(created.id, "team")
            assertEquals(listOf(4, 3, 2, 1), team.map { it.version })
            assertEquals(listOf(true, true, true, false), team.map { it.fieldPresent })
            assertEquals(JsonArray(listOf("core", "payments").map { JsonPrimitive(it) }), team[0].fieldValue)
            assertEquals(JsonArray(listOf("payments", "core").map { JsonPrimitive(it) }), team[1].fieldValue)
            assertEquals(JsonPrimitive("payments"), team[2].fieldValue)
            assertNull(team[3].fieldValue)
            assertFalse(team[3].fieldPresent == true)
            assertEquals(
                listOf(true, true, true, false),
                team.map { it.fieldChanged },
                "a reordered list is a change, a string and a list differ",
            )
        } finally {
            TestEntities.remove(id, renamed)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `relations are read like properties, a one-item list apart from a string`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vfield-rel")
        val user = TestUsers.seed(email, "pw", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-vfield-rel")
        val id = unique("ent-vfield-rel")
        try {
            blueprint(bp, user)
            val created = service.create(request(bp, id, 1), user)
            for (n in 2..3) service.update(created.id, request(bp, id, n), user)
            plant(created.id, 1, doc(relations = ""))
            plant(created.id, 2, doc(relations = "\"owner\":\"alpha\""))
            plant(created.id, 3, doc(relations = "\"owner\":[\"alpha\"]"))
            val owner = client.history(created.id, "relations.owner")
            assertEquals(listOf(JsonArray(listOf(JsonPrimitive("alpha"))), JsonPrimitive("alpha"), null), owner.map { it.fieldValue })
            assertEquals(
                listOf(true, true, false),
                owner.map { it.fieldChanged },
                "a string and a one-item list are different stored values",
            )
            assertEquals(listOf(true, true, false), owner.map { it.fieldPresent })
            // the same key under properties is another field
            assertTrue(client.history(created.id, "properties.owner").none { it.fieldPresent == true })
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `ids are bound, never interpreted - quotes, dots, braces, unicode and SQL text are just keys`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vfield-ids")
        val user = TestUsers.seed(email, "pw", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-vfield-ids")
        val id = unique("ent-vfield-ids")
        try {
            blueprint(bp, user)
            val created = service.create(request(bp, id, 1), user)
            service.update(created.id, request(bp, id, 2), user)
            val hostile = linkedMapOf(
                "a\"b" to 1, "a.b" to 2, "{x}" to 3, "ünï ✓" to 4, "'; DROP TABLE entity_versions; --" to 5, "$.a" to 6,
                "a,b" to 7, "properties" to 8, "a\\b" to 9, "{\"x\":1}" to 10, "[0]" to 11, "%s" to 12, "x'y\"z" to 13, "?" to 14,
            )
            val json = hostile.entries.joinToString(",") { (key, value) ->
                "${blueprintJson.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(key))}:$value"
            }
            plant(created.id, 1, doc(json + ",\"x\":{\"y\":99}"))
            plant(created.id, 2, doc(json.replace(":1,", ":101,")))
            for ((key, value) in hostile) {
                val rows = client.history(created.id, "properties.$key")
                assertEquals(JsonPrimitive(value), rows.last().fieldValue, key)
                assertTrue(rows.all { it.fieldPresent == true }, key)
            }
            assertEquals(JsonPrimitive(101), client.history(created.id, "properties.a\"b").first().fieldValue)
            assertEquals(true, client.history(created.id, "properties.a\"b").first().fieldChanged)
            // a dotted id is one key, never a path: `a` and `x.y` do not exist (x holds an object, not a key `x.y`)
            assertTrue(client.history(created.id, "properties.a").none { it.fieldPresent == true })
            assertTrue(client.history(created.id, "properties.x.y").none { it.fieldPresent == true })
            assertTrue(client.history(created.id, "properties.A.B").none { it.fieldPresent == true }, "keys are case-sensitive")
            // the same ids under relations, and nothing was dropped
            plant(created.id, 2, doc(relations = "\"a.b\":\"rel\""))
            assertEquals(JsonPrimitive("rel"), client.history(created.id, "relations.a.b").first().fieldValue)
            assertEquals(2, TestEntityVersions.count(created.id))
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a value over 2000 characters is withheld and marked, its comparison still counts, and a document jsonb refuses is unknown`() =
        testApplication {
            usePostgresTestcontainer()
            val email = uniqueEmail("vfield-long")
            val user = TestUsers.seed(email, "pw", role = UserRole.USER)
            val client = authedClient(email, "pw")
            val bp = unique("bp-vfield-long")
            val id = unique("ent-vfield-long")
            try {
                blueprint(bp, user)
                val created = service.create(request(bp, id, 1), user)
                for (n in 2..6) service.update(created.id, request(bp, id, n), user)
                // 1998 characters + two quotes = 2000: still inline; 1999 + 2 = 2001: withheld
                plant(created.id, 1, doc("\"v\":\"${"a".repeat(1998)}\""))
                plant(created.id, 2, doc("\"v\":\"${"a".repeat(1999)}\""))
                plant(created.id, 3, doc("\"v\":\"${"a".repeat(1999)}\""))
                plant(created.id, 4, doc("\"v\":\"${"b".repeat(1999)}\""))
                plant(created.id, 5, doc("\"v\":[${(1..800).joinToString(",")}]"))
                plant(created.id, 6, doc("\"v\":\"short\""))
                val rows = client.history(created.id, "properties.v").associateBy { it.version }
                assertEquals(JsonPrimitive("a".repeat(1998)), rows.getValue(1).fieldValue)
                assertNull(rows.getValue(1).fieldValueOmitted)
                for (version in listOf(2, 3, 4, 5)) {
                    val row = rows.getValue(version)
                    assertEquals(listOf(true, null, true), listOf(row.fieldPresent, row.fieldValue, row.fieldValueOmitted), "v$version")
                }
                assertEquals(JsonPrimitive("short"), rows.getValue(6).fieldValue)
                // compared on the WHOLE value, not the withheld text: the same long value is unchanged, another one changed
                assertEquals(true, rows.getValue(2).fieldChanged, "2000 -> 2001 characters")
                assertEquals(false, rows.getValue(3).fieldChanged, "the same long value twice")
                assertEquals(true, rows.getValue(4).fieldChanged)
                assertEquals(true, rows.getValue(5).fieldChanged)
                assertEquals(true, rows.getValue(6).fieldChanged)

                // a NUL escape and a lone-surrogate escape in a value: jsonb refuses the document, the field is unknown, never a 500
                plant(created.id, 4, doc("\"v\":\"a\\u0000b\""))
                plant(created.id, 5, doc("\"v\":\"\\ud800\""))
                val refused = client.history(created.id, "properties.v").associateBy { it.version }
                for (version in listOf(4, 5)) {
                    val row = refused.getValue(version)
                    // nothing is claimed for it: no presence, no value, no change, and it is not "too long" either
                    assertEquals(
                        listOf(null, null, null, null, true),
                        listOf(row.fieldPresent, row.fieldValue, row.fieldValueOmitted, row.fieldChanged, row.fieldUnreadable),
                        "v$version",
                    )
                }
                assertNull(refused.getValue(6).fieldChanged, "the version after an unreadable one cannot be compared: no claim")
                assertNull(refused.getValue(6).fieldUnreadable)
                assertEquals(JsonPrimitive("short"), refused.getValue(6).fieldValue)
                assertEquals(false, refused.getValue(1).fieldChanged)
                assertEquals(false, refused.getValue(3).fieldChanged, "readable next to readable keeps its verdict")
                // the envelope fields of the same entity do not touch the document and stay readable
                assertEquals(6, client.history(created.id, "title").size)
                assertEquals(JsonPrimitive("T"), client.history(created.id, "title").first().fieldValue)
            } finally {
                TestEntities.remove(id)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `a field that is not a stored field's name is a 400 after the 404, and an id of 200 characters is the limit`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vfield-400")
        val user = TestUsers.seed(email, "pw", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-vfield-400")
        val id = unique("ent-vfield-400")
        try {
            blueprint(bp, user)
            val created = service.create(request(bp, id, 1), user)
            for (bad in listOf(
                "foo", "properties", "properties.", "relations.", "sourceUrl", "Properties.x", "team.x", "identifier.x", "document",
                "properties.${"a".repeat(MAX_FIELD_ID_LENGTH + 1)}", "properties.a\u0000b", "a.b.c",
            )) {
                val response = client.get(versionsPath(created.id)) { url { parameters.append("field", bad) } }
                assertEquals(HttpStatusCode.BadRequest, response.status, bad.take(30))
            }
            assertEquals(HttpStatusCode.OK, client.get(versionsPath(created.id)) {
                url { parameters.append("field", "properties.${"a".repeat(MAX_FIELD_ID_LENGTH)}") }
            }.status)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/entities/999999999/versions") {
                url { parameters.append("field", "foo") }
            }.status, "404 wins over 400")
            assertEquals(HttpStatusCode.BadRequest, client.get("${versionsPath(created.id)}?sort=title&field=title").status)
            service.delete(created.id, user)
            val unknown = client.get(versionsPath(created.id)) { url { parameters.append("field", "title") } }
            assertEquals(HttpStatusCode.NotFound, unknown.status)
        } finally {
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a History entry names the version its write stored while it is still stored, in REST only`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vfield-events")
        val user = TestUsers.seed(email, "pw", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-vfield-events")
        val id = unique("ent-vfield-events")
        try {
            blueprint(bp, user)
            val created = service.create(request(bp, id, 1), user)
            service.update(created.id, request(bp, id, 2), user)
            service.update(created.id, request(bp, id, 3), user)
            val stored = TestEntityVersions.of(created.id)

            val page: EntityEventPageResponse = client.get("/api/v1/entities/${created.id}/events").body()
            assertEquals(listOf("UPDATED", "UPDATED", "CREATED"), page.items.map { it.type.name })
            assertEquals(listOf(3, 2, 1), page.items.map { it.version })
            assertEquals(stored.reversed().map { it.eventId }, page.items.map { it.id }, "each event's version is the row that names it")

            unstore(created.id, 2)
            val afterDelete: EntityEventPageResponse = client.get("/api/v1/entities/${created.id}/events").body()
            assertEquals(listOf(3, null, 1), afterDelete.items.map { it.version }, "a version that is no longer stored is no link")
            val raw = blueprintJson.parseToJsonElement(client.get("/api/v1/entities/${created.id}/events").bodyAsText())
                .jsonObject["items"]!!.let { it as JsonArray }.map { it.jsonObject }
            assertTrue("version" !in raw[1], "absent, never null: ${raw[1]}")
            // paging keeps the link; the whole page costs ONE read of the entity's event -> version pairs, never one per entry
            val second: EntityEventPageResponse = client.get("/api/v1/entities/${created.id}/events?pageSize=1&page=3").body()
            assertEquals(listOf(1), second.items.map { it.version })

            // the service that the MCP history tool reads never fills it
            val direct = TestEntities.service.eventService.listForEntity(
                created.id,
                ch.nokillswit.infra.paging.PageRequest(1, 10, emptyList()),
            )
            assertTrue(direct.items.none { it.version != null })
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }
}
