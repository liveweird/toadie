package ch.nokillswit

import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.blueprints.ArrayItems
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.plugins.API_MAX_JSON_DEPTH
import ch.nokillswit.plugins.API_MAX_JSON_VALUES
import ch.nokillswit.plugins.JSON_CHARSET_REFUSAL
import ch.nokillswit.plugins.JSON_DEPTH_REFUSAL
import ch.nokillswit.plugins.JSON_VALUES_REFUSAL
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodedPath
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The structural scan in front of every JSON `call.receive` body (2.42.2, `plugins/JsonShapeLimit.kt`: keyed on the BODY, not the
 * path): an over-deep or over-wide
 * body is a `400` BEFORE ContentNegotiation builds a tree, on every entity, blueprint and conversion route that decodes a JSON document.
 * The bodies are raw strings through a client WITHOUT the OpenAPI conformance plugin (they are deliberately not valid requests).
 */
class JsonShapeLimitTest {

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private val tooDeep = "[".repeat(API_MAX_JSON_DEPTH + 10) + "]".repeat(API_MAX_JSON_DEPTH + 10)
    private val tooWide = "[" + "0,".repeat(API_MAX_JSON_VALUES) + "0]"

    private suspend fun ApplicationTestBuilder.rawClient(role: UserRole): HttpClient {
        val email = uniqueEmail("shape")
        TestUsers.seed(email = email, password = "pw", role = role)
        val token = jsonClient().login(email, "pw").body<LoginResponse>().token
        return createClient { install(DefaultRequest) { header(HttpHeaders.Authorization, "Bearer $token") } }
    }

    private suspend fun HttpClient.rawPost(path: String, json: String): HttpResponse = post(path) {
        contentType(ContentType.Application.Json)
        setBody(json)
    }

    private suspend fun HttpClient.rawPut(path: String, json: String): HttpResponse = put(path) {
        contentType(ContentType.Application.Json)
        setBody(json)
    }

    private fun entityDoc(bp: String, id: String, properties: String) =
        """{"blueprint":"$bp","identifier":"$id","title":"T","properties":$properties}"""

    private suspend fun HttpResponse.assertRefused(label: String) {
        assertEquals(HttpStatusCode.BadRequest, status, "$label: ${bodyAsText()}")
        val text = bodyAsText()
        assertTrue(JSON_DEPTH_REFUSAL in text || JSON_VALUES_REFUSAL in text, "$label: $text")
    }

    @Test
    fun `an over-deep or over-wide body is a 400 on every entity route that decodes a document`() = testApplication {
        usePostgresTestcontainer()
        val client = rawClient(UserRole.USER)
        for ((shape, label) in listOf(tooDeep to "deep", tooWide to "wide")) {
            val document = entityDoc("any", "x", """{"p":$shape}""")
            val documents = """{"documents":[$document]}"""
            client.rawPost("/api/v1/entities", document).assertRefused("create/$label")
            client.rawPut("/api/v1/entities/1", document).assertRefused("update/$label")
            client.rawPost("/api/v1/entities/1/sync", """{"document":$document}""").assertRefused("sync/$label")
            client.rawPost("/api/v1/entities/import", documents).assertRefused("import/$label")
            client.rawPost("/api/v1/entities/import/check", documents).assertRefused("import-check/$label")
            val bulk = """{"blueprint":"any","field":"properties.p","operation":"SET","value":$shape,"entities":[{"id":1}]}"""
            client.rawPost("/api/v1/entities/bulk-change", bulk).assertRefused("bulk/$label")
            client.rawPost("/api/v1/entities/bulk-change/check", bulk).assertRefused("bulk-check/$label")
        }
    }

    @Test
    fun `an over-deep or over-wide body is a 400 on the blueprint and conversion routes`() = testApplication {
        usePostgresTestcontainer()
        val admin = rawClient(UserRole.ADMIN)
        for ((shape, label) in listOf(tooDeep to "deep", tooWide to "wide")) {
            val blueprint = """{"identifier":"any","title":"T","schema":{"properties":{"o":{"type":"object","default":$shape}}}}"""
            admin.rawPost("/api/v1/blueprints", blueprint).assertRefused("blueprint create/$label")
            admin.rawPut("/api/v1/blueprints/1", blueprint).assertRefused("blueprint update/$label")
            admin.rawPost("/api/v1/blueprints/1/sync", """{"document":$blueprint}""").assertRefused("blueprint sync/$label")
            admin.rawPost("/api/v1/blueprints/import", """{"documents":[$blueprint]}""").assertRefused("blueprint import/$label")
            admin.rawPost("/api/v1/blueprints/import/check", """{"documents":[$blueprint]}""")
                .assertRefused("blueprint import-check/$label")
            admin.rawPost("/api/v1/conversion-mappings/1/entity-documents", """{"files":[{"x":$shape}]}""")
                .assertRefused("conversion/$label")
            admin.rawPost("/api/v1/conversion-mappings", """{"name":"x","document":$shape}""").assertRefused("mapping create/$label")
        }
    }

    @Test
    fun `the guards still run first and a gzip body is scanned decoded`() = testApplication {
        usePostgresTestcontainer()
        val body = entityDoc("any", "x", """{"p":$tooDeep}""")
        // 401: no token, nothing of the body is read.
        assertEquals(HttpStatusCode.Unauthorized, createClient { }.rawPost("/api/v1/entities", body).status)
        // 403: a non-admin blueprint write is refused before the body is received.
        val user = rawClient(UserRole.USER)
        val blueprint = """{"identifier":"any","title":"T","schema":{"properties":{"o":{"type":"object","default":$tooDeep}}}}"""
        assertEquals(HttpStatusCode.Forbidden, user.rawPost("/api/v1/blueprints", blueprint).status)
        // The scan sees the DECODED bytes: a tiny gzip body that inflates into a too-wide document is refused the same way.
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(entityDoc("any", "x", """{"p":$tooWide}""").toByteArray()) }
        val gzipped = user.post("/api/v1/entities") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.ContentEncoding, "gzip")
            setBody(out.toByteArray())
        }
        gzipped.assertRefused("gzip")
    }

    private suspend fun HttpClient.rawPostAt(encodedPath: String, json: String, contentType: String = "application/json"): HttpResponse =
        post {
            url {
                protocol = io.ktor.http.URLProtocol.HTTP
                host = "localhost"
                this.encodedPath = encodedPath
            }
            header(HttpHeaders.ContentType, contentType)
            setBody(json)
        }

    @Test
    fun `a non-canonical path reaches the same handler and the same scan`() = testApplication {
        usePostgresTestcontainer()
        val client = rawClient(UserRole.USER)
        val document = entityDoc("any", "x", """{"p":$tooDeep}""")
        // Ktor's router drops empty segments and percent-decodes: both of these ARE POST /api/v1/entities.
        for (path in listOf("//api/v1/entities", "/api//v1/entities", "/api/v1/%65ntities", "/%61pi/v1/entities")) {
            client.rawPostAt(path, document).assertRefused(path)
        }
    }

    @Test
    fun `any typed JSON body is scanned wherever it is received, not only on the ontology paths`() = testApplication {
        usePostgresTestcontainer()
        val client = rawClient(UserRole.USER)
        // 10 MiB of `"a",` in a catalog tags list would otherwise build ~2.6 M strings before the typed validators ever run.
        val wideTags = """{"kind":"Component","name":"x","tags":[""" + "\"a\",".repeat(API_MAX_JSON_VALUES) + "\"a\"]}"
        client.rawPost(CATALOG_FILES_PATH, wideTags).assertRefused("catalog files")
        client.rawPost("/api/v1/lenses", """{"name":"x","filters":$tooDeep}""").assertRefused("lenses")
        // An ADMIN may write any user's layout, so the guard passes and the body is what is judged.
        val layout = """{"mode":"auto","collapsed":$tooWide}"""
        rawClient(UserRole.ADMIN).rawPut("/api/v1/users/1/graph-layout", layout).assertRefused("graph layout")
    }

    @Test
    fun `a JSON body in a charset other than UTF-8 is refused before the byte scan`() = testApplication {
        usePostgresTestcontainer()
        val client = rawClient(UserRole.USER)
        // UTF-16LE: the byte 0x22 (a quote) can sit inside another character, so an ASCII scan would desync from the decoder.
        val utf16 = client.post("/api/v1/entities") {
            header(HttpHeaders.ContentType, "application/json; charset=utf-16le")
            setBody(entityDoc("any", "x", "{}").toByteArray(Charsets.UTF_16LE))
        }
        assertEquals(HttpStatusCode.BadRequest, utf16.status)
        assertContains(utf16.bodyAsText(), JSON_CHARSET_REFUSAL)
        val unknown = client.rawPostAt("/api/v1/entities", entityDoc("any", "x", "{}"), "application/json; charset=nonsense")
        assertContains(unknown.bodyAsText(), JSON_CHARSET_REFUSAL)
        // UTF-8 spelled either way, or absent, is the normal case.
        val ok = client.rawPostAt("/api/v1/entities", entityDoc("any", "x", "{}"), "application/json; charset=UTF-8")
        assertEquals("Unknown blueprint", Json.parseToJsonElement(ok.bodyAsText()).jsonObject["detail"]!!.jsonPrimitive.content)
    }

    @Test
    fun `non-JSON content types are not scanned`() = testApplication {
        usePostgresTestcontainer()
        val client = rawClient(UserRole.USER)
        val response = client.rawPostAt("/api/v1/entities", tooWide, "text/plain")
        assertTrue(JSON_VALUES_REFUSAL !in response.bodyAsText(), response.bodyAsText())
    }

    @Test
    fun `the refusal names which limit was hit and how to proceed, without echoing the body`() = testApplication {
        usePostgresTestcontainer()
        val client = rawClient(UserRole.USER)
        val deep = client.rawPost("/api/v1/entities", entityDoc("any", "x", """{"p":$tooDeep}"""))
        assertContains(deep.bodyAsText(), JSON_DEPTH_REFUSAL)
        val wide = client.rawPost("/api/v1/entities", entityDoc("any", "x", """{"p":$tooWide}"""))
        assertContains(wide.bodyAsText(), JSON_VALUES_REFUSAL)
        assertContains(wide.bodyAsText(), "split a larger batch")
        assertTrue(wide.bodyAsText().length < 500, "nothing of the body is echoed")
    }

    @Test
    fun `the value cap is aggregate per body, so a batch of many modest documents is refused as a whole`() = testApplication {
        usePostgresTestcontainer()
        val client = rawClient(UserRole.USER)
        val array = (1..1001).joinToString(",", "[", "]")
        val documents = (1..200).joinToString(",") { entityDoc("any", "x$it", """{"scores":$array}""") }
        val response = client.rawPost("/api/v1/entities/import/check", """{"documents":[$documents]}""")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertContains(response.bodyAsText(), JSON_VALUES_REFUSAL)
    }

    @Test
    fun `a gzip body inflating past the ceiling is a 413 on an ontology route, read through the scan`() = testApplication {
        usePostgresTestcontainer()
        val client = rawClient(UserRole.USER)
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gzip ->
            gzip.write("""{"blueprint":"any","identifier":"x","title":"T","properties":{"p":"""".toByteArray())
            repeat(11 * 16) { gzip.write(ByteArray(64 * 1024) { ' '.code.toByte() }) }
            gzip.write("\"}}".toByteArray())
        }
        val response = client.post("/api/v1/entities") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.ContentEncoding, "gzip")
            setBody(out.toByteArray())
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status, response.bodyAsText())
    }

    @Test
    fun `a large but legitimate import is still accepted`() = testApplication {
        usePostgresTestcontainer()
        val admin = rawClient(UserRole.ADMIN)
        val seed = seededClient("shape-bp", UserRole.ADMIN)
        val bpId = unique("bp-shape")
        val ids = (1..200).map { unique("ent-shape$it") }
        try {
            seed.postJson(
                "/api/v1/blueprints",
                BlueprintRequest(
                    identifier = bpId,
                    title = "T",
                    schema = BlueprintSchema(
                        properties = mapOf("scores" to PropertyDefinition(type = "array", items = ArrayItems(type = "number"))),
                    ),
                ),
            )
            // 200 documents of 300 numbers each: ~60,000 values and ~240 KB of body — well beyond a real import, well within the caps.
            val scores = (1..300).joinToString(",", "[", "]")
            val documents = ids.joinToString(",") { entityDoc(bpId, it, """{"scores":$scores}""") }
            val check = admin.rawPost("/api/v1/entities/import/check", """{"documents":[$documents]}""")
            assertEquals(HttpStatusCode.OK, check.status, check.bodyAsText().take(300))
            val import = admin.rawPost("/api/v1/entities/import", """{"documents":[$documents]}""")
            assertEquals(HttpStatusCode.OK, import.status, import.bodyAsText().take(300))
            assertEquals(200, Regex(""""status":"CREATED"""").findAll(import.bodyAsText()).count())
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `a PUT to a missing id with a malformed-shape body is the 400, like any malformed body`() = testApplication {
        usePostgresTestcontainer()
        val client = rawClient(UserRole.USER)
        // Documented order: the body is received (and scanned) where call.receive sits, before the service's 404 — exactly where a
        // syntactically malformed body's 400 already is.
        client.rawPut("/api/v1/entities/999999", entityDoc("any", "x", """{"p":$tooDeep}""")).assertRefused("put/missing")
        assertEquals(HttpStatusCode.NotFound, client.rawPut("/api/v1/entities/999999", entityDoc("any", "x", """{"p":1}""")).status)
    }
}
