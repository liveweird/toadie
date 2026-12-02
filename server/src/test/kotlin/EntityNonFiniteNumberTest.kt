package ch.nokillswit

import ch.nokillswit.blueprints.ArrayItems
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintResponse
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.request.header
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A JSON number that overflows a double (`1e999`, `-1e999`) parses as a numeric literal but is not a finite number: it must be a
 * validation answer (a `400` naming the field), never a `500` out of a later encode. The 2.42.2 reproduction.
 */
class EntityNonFiniteNumberTest {

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun HttpClient.rawPost(path: String, json: String) = post(path) {
        contentType(ContentType.Application.Json)
        setBody(json)
    }

    private suspend fun HttpClient.rawPut(path: String, json: String) = put(path) {
        contentType(ContentType.Application.Json)
        setBody(json)
    }

    private val entityBlueprint = BlueprintRequest(
        identifier = "placeholder",
        title = "T",
        schema = BlueprintSchema(
            properties = mapOf(
                "tier" to PropertyDefinition(type = "number", title = "Tier"),
                "extra" to PropertyDefinition(type = "object", title = "Extra"),
                "scores" to PropertyDefinition(type = "array", title = "Scores", items = ArrayItems(type = "number")),
            ),
        ),
    )

    @Test
    fun `an overflowing or non-finite number in an entity property is a 400, not a 500`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("nonfinite-admin", UserRole.ADMIN)
        val bpId = unique("bp-nf")
        val entId = unique("ent-nf")
        try {
            admin.postJson("/api/v1/blueprints", entityBlueprint.copy(identifier = bpId)).body<BlueprintResponse>()
            fun body(properties: String) =
                """{"blueprint":"$bpId","identifier":"$entId","title":"T","properties":$properties}"""
            // The tree reader keeps unquoted NaN/Infinity as literals too, so they are the same case.
            val bad = listOf(
                """{"tier":1e999}""", """{"tier":-1e999}""", """{"tier":NaN}""", """{"tier":Infinity}""", """{"tier":-Infinity}""",
                """{"extra":{"deep":[1,{"n":1e999}]}}""", """{"scores":[1,2,1e400]}""",
            )
            for (properties in bad) {
                val response = admin.rawPost("/api/v1/entities", body(properties))
                assertEquals(HttpStatusCode.BadRequest, response.status, "$properties: ${response.bodyAsText()}")
            }
            val relation = admin.rawPost(
                "/api/v1/entities",
                """{"blueprint":"$bpId","identifier":"$entId-r","title":"T","relations":{"anything":[1e999]}}""",
            )
            assertEquals(HttpStatusCode.BadRequest, relation.status, relation.bodyAsText())
            // The same refusal on the update route, and the finite neighbours stay valid.
            val created = admin.rawPost("/api/v1/entities", body("""{"tier":1.7976931348623157e308,"scores":[1,2.5,-3e10]}"""))
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val id = created.body<EntityResponse>().id
            val update = admin.rawPut("/api/v1/entities/$id", body("""{"tier":1e999}"""))
            assertEquals(HttpStatusCode.BadRequest, update.status, update.bodyAsText())
        } finally {
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `an entity import row with an overflowing number is reported and skipped, not a 500`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("nonfinite-import", UserRole.ADMIN)
        val bpId = unique("bp-nfi")
        val okId = unique("ent-ok")
        val badId = unique("ent-bad")
        try {
            admin.postJson("/api/v1/blueprints", entityBlueprint.copy(identifier = bpId)).body<BlueprintResponse>()
            val documents = """[
                {"blueprint":"$bpId","identifier":"$badId","title":"T","properties":{"tier":1e999}},
                {"blueprint":"$bpId","identifier":"$okId","title":"T","properties":{"tier":3}}
            ]"""
            for (path in listOf("/api/v1/entities/import/check", "/api/v1/entities/import")) {
                val response = admin.rawPost(path, """{"documents":$documents}""")
                assertEquals(HttpStatusCode.OK, response.status, "$path: ${response.bodyAsText()}")
                val rows = Json.parseToJsonElement(response.bodyAsText()).jsonObject["results"]!!.jsonArray
                assertEquals(2, rows.size)
                assertTrue(rows[0].jsonObject["status"]!!.jsonPrimitive.content.contains("INVALID"), rows[0].toString())
            }
        } finally {
            TestEntities.remove(okId)
            TestEntities.remove(badId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `a bulk change setting an overflowing number is refused per row, not a 500`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("nonfinite-bulk", UserRole.ADMIN)
        val bpId = unique("bp-nfk")
        val entId = unique("ent-nfk")
        try {
            admin.postJson("/api/v1/blueprints", entityBlueprint.copy(identifier = bpId)).body<BlueprintResponse>()
            val created = admin.rawPost(
                "/api/v1/entities",
                """{"blueprint":"$bpId","identifier":"$entId","title":"T","properties":{"tier":1}}""",
            ).body<EntityResponse>()
            for (path in listOf("/api/v1/entities/bulk-change/check", "/api/v1/entities/bulk-change")) {
                val response = admin.rawPost(
                    path,
                    """{"blueprint":"$bpId","field":"properties.tier","operation":"SET","value":1e999,"entities":[{"id":${created.id}}]}""",
                )
                assertTrue(response.status.value < 500, "$path: ${response.status} ${response.bodyAsText()}")
                assertTrue(
                    response.status == HttpStatusCode.BadRequest ||
                        Json.parseToJsonElement(response.bodyAsText()).jsonObject["results"]!!.jsonArray
                            .none { it.jsonObject["status"]!!.jsonPrimitive.content == "UPDATED" },
                    "$path: ${response.bodyAsText()}",
                )
            }
            val stored = admin.get("/api/v1/entities/${created.id}").body<EntityResponse>()
            assertEquals("1", stored.properties["tier"].toString())
        } finally {
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `an aggregation that overflows to Infinity reads as absent, not a 500 on every read of the parent`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("nonfinite-agg", UserRole.ADMIN)
        val parent = unique("bp-aggp")
        val child = unique("bp-aggc")
        val parentEntity = unique("ent-aggp")
        val kids = listOf(unique("ent-aggc"), unique("ent-aggc"))
        try {
            val parentId = admin.postJson(
                "/api/v1/blueprints",
                BlueprintRequest(identifier = parent, title = "P", schema = BlueprintSchema()),
            ).body<BlueprintResponse>().id
            admin.rawPost(
                "/api/v1/blueprints",
                """{"identifier":"$child","title":"C","schema":{"properties":{"n":{"type":"number"}}},""" +
                    """"relations":{"parent":{"title":"P","target":"$parent","required":false,"many":false}}}""",
            )
            val update = admin.rawPut(
                "/api/v1/blueprints/$parentId",
                """{"identifier":"$parent","title":"P","schema":{"properties":{}},"aggregationProperties":{"total":{"title":"T",""" +
                    """"target":"$child","calculationSpec":{"calculationBy":"property","func":"sum","property":"n"}}}}""",
            )
            assertEquals(HttpStatusCode.NoContent, update.status, update.bodyAsText())
            val created = admin.rawPost("/api/v1/entities", """{"blueprint":"$parent","identifier":"$parentEntity","title":"P"}""")
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            kids.forEach {
                val response = admin.rawPost(
                    "/api/v1/entities",
                    """{"blueprint":"$child","identifier":"$it","title":"C","properties":{"n":1e308},""" +
                        """"relations":{"parent":"$parentEntity"}}""",
                )
                assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            }
            // 1e308 + 1e308 overflows a double: the computed value is absent, and the parent still reads.
            val id = created.body<EntityResponse>().id
            val read = admin.get("/api/v1/entities/$id")
            assertEquals(HttpStatusCode.OK, read.status, read.bodyAsText())
            assertTrue(!read.bodyAsText().contains("Infinity") && !read.bodyAsText().contains("total"), read.bodyAsText())
            assertEquals(HttpStatusCode.OK, admin.get("/api/v1/entities?blueprint=$parent").status)
        } finally {
            TestEntities.remove(*kids.toTypedArray(), parentEntity)
            TestBlueprints.remove(child, parent)
        }
    }

    @Test
    fun `a graph layout with a non-finite coordinate is a 400 on both layout routes`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("nonfinite-layout")
        val userId = TestUsers.seed(email = email, password = "pw")
        val token = jsonClient().login(email, "pw").body<ch.nokillswit.auth.LoginResponse>().token
        val client = createClient { install(DefaultRequest) { header(HttpHeaders.Authorization, "Bearer $token") } }
        for (path in listOf("graph-layout", "entity-graph-layout")) {
            for (literal in listOf("1e999", "-1e999", "NaN")) {
                val response = client.rawPut(
                    "/api/v1/users/$userId/$path",
                    """{"mode":"manual","positions":{"a:b/c":{"x":$literal,"y":0}},"collapsed":[]}""",
                )
                assertEquals(HttpStatusCode.BadRequest, response.status, "$path $literal: ${response.bodyAsText()}")
            }
            val finite = """{"mode":"manual","positions":{"a:b/c":{"x":1.5,"y":-2}},"collapsed":[]}"""
            val ok = client.rawPut("/api/v1/users/$userId/$path", finite)
            assertEquals(HttpStatusCode.NoContent, ok.status, ok.bodyAsText())
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/users/$userId/$path").status)
        }
    }

    @Test
    fun `an overflowing number anywhere in a blueprint definition is a 400, not a 500`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("nonfinite-bp", UserRole.ADMIN)
        val bpId = unique("bp-nfb")
        try {
            fun blueprint(properties: String, extra: String = "") =
                """{"identifier":"$bpId","title":"T","schema":{"properties":$properties}$extra}"""
            val bad = listOf(
                blueprint("""{"n":{"type":"number","default":1e999}}"""),
                blueprint("""{"n":{"type":"number","enum":[1,1e999]}}"""),
                blueprint("""{"n":{"type":"array","items":{"type":"number"},"default":[1,1e999]}}"""),
                blueprint("""{"o":{"type":"object","default":{"deep":{"n":1e999}}}}"""),
                blueprint("""{"o":{"type":"object","properties":{"n":{"type":"number","maximum":1e999}}}}"""),
                blueprint("""{"n":{"type":"number","minimum":1e999}}"""),
                blueprint("""{"n":{"type":"number","exclusiveMaximum":-1e999}}"""),
                blueprint("""{"n":{"type":"number","maximum":NaN}}"""),
                blueprint(
                    """{"n":{"type":"number"}}""",
                    ""","aggregationProperties":{"a":{"title":"A","target":"_team","calculationSpec":{"calculationBy":"entities",""" +
                        """"func":"count"},"query":{"combinator":"and","rules":[{"property":"p","operator":"=","value":1e999}]}}}""",
                ),
            )
            for (body in bad) {
                val response = admin.rawPost("/api/v1/blueprints", body)
                assertEquals(HttpStatusCode.BadRequest, response.status, "$body: ${response.bodyAsText()}")
            }
        } finally {
            TestBlueprints.remove(bpId)
        }
    }
}
