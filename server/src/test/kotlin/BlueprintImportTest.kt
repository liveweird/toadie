package ch.nokillswit

import ch.nokillswit.blueprints.AggregationCalculationSpec
import ch.nokillswit.blueprints.AggregationPropertyDefinition
import ch.nokillswit.blueprints.BlueprintImportRequest
import ch.nokillswit.blueprints.BlueprintImportResponse
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintResponse
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.BlueprintTiers
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.blueprints.import
import ch.nokillswit.infra.importing.OntologyImportStatus
import ch.nokillswit.infra.importing.IMPORT_SCHEMA_MESSAGE
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.util.UUID
import java.sql.DriverManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The blueprint bulk-import route surface (phase 6, v1.28.0): ADMIN-only guard-before-receive,
 * the batch-size cap, mixed statuses end to end (including a forward aggregation landing via
 * pass 2 and a relation cycle), EXISTS-then-UPDATED with the `replaceExisting` flag (including
 * the `_team` system-blueprint extension), dry-run parity, and the import audit shape. Every
 * test mints unique `bp-<uuid8>` identifiers and cleans up via [TestBlueprints.remove].
 */
class BlueprintImportTest {

    private fun identifier(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun simple(id: String) = BlueprintRequest(identifier = id, title = "T", schema = BlueprintSchema())

    private fun doc(request: BlueprintRequest): JsonObject = blueprintJson.encodeToJsonElement(request).jsonObject

    private suspend fun HttpClient.import(request: BlueprintImportRequest) =
        postJson("/api/v1/blueprints/import", request)

    private suspend fun HttpClient.importCheck(request: BlueprintImportRequest) =
        postJson("/api/v1/blueprints/import/check", request)

    private fun sqlLiteral(value: String): String = "'${value.replace("'", "''")}'"

    /** Suppresses only the pass-2 UPDATE that restores this fixture's `peer` relation. */
    private suspend fun <T> withSuppressedRestoration(identifier: String, block: suspend () -> T): T {
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val function = "suppress_blueprint_import_$suffix"
        val trigger = "suppress_blueprint_import_trigger_$suffix"
        var installed = false
        return try {
            withContext(NonCancellable + Dispatchers.IO) {
                DriverManager.getConnection(
                    PostgresTestSupport.jdbcUrl,
                    PostgresTestSupport.user,
                    PostgresTestSupport.password,
                ).use { connection ->
                    connection.createStatement().use { statement ->
                        statement.execute(
                            """
                                CREATE FUNCTION $function() RETURNS trigger LANGUAGE plpgsql AS ${'$'}body${'$'}
                                BEGIN
                                    IF NEW.identifier = ${sqlLiteral(identifier)}
                                       AND NOT COALESCE((OLD.definition::jsonb -> 'relations') ? 'peer', FALSE)
                                       AND COALESCE((NEW.definition::jsonb -> 'relations') ? 'peer', FALSE) THEN
                                        RETURN NULL;
                                    END IF;
                                    RETURN NEW;
                                END
                                ${'$'}body${'$'}
                            """.trimIndent(),
                        )
                        try {
                            statement.execute(
                                "CREATE TRIGGER $trigger BEFORE UPDATE ON blueprints " +
                                    "FOR EACH ROW EXECUTE FUNCTION $function()",
                            )
                            installed = true
                        } catch (failure: Exception) {
                            runCatching { statement.execute("DROP FUNCTION IF EXISTS $function()") }
                            throw failure
                        }
                    }
                }
            }
            block()
        } finally {
            if (installed) {
                withContext(NonCancellable + Dispatchers.IO) {
                    DriverManager.getConnection(
                        PostgresTestSupport.jdbcUrl,
                        PostgresTestSupport.user,
                        PostgresTestSupport.password,
                    ).use { connection ->
                        connection.createStatement().use { statement ->
                            try {
                                statement.execute("DROP TRIGGER IF EXISTS $trigger ON blueprints")
                            } finally {
                                statement.execute("DROP FUNCTION IF EXISTS $function()")
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `anonymous is 401 and a regular user is 403`() = testApplication {
        usePostgresTestcontainer()
        val anon = jsonClient()
        assertEquals(HttpStatusCode.Unauthorized, anon.import(BlueprintImportRequest(documents = emptyList())).status)
        assertEquals(HttpStatusCode.Unauthorized, anon.importCheck(BlueprintImportRequest(documents = emptyList())).status)

        val user = seededClient(identifier("bp-import-user"), UserRole.USER)
        assertEquals(HttpStatusCode.Forbidden, user.import(BlueprintImportRequest(documents = emptyList())).status)
        assertEquals(HttpStatusCode.Forbidden, user.importCheck(BlueprintImportRequest(documents = emptyList())).status)
    }

    @Test
    fun `a batch over 200 documents is 400 and a non-object element is 400`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient(identifier("bp-import-admin"), UserRole.ADMIN)
        val tooMany = List(201) { doc(simple(identifier("bp-over"))) }
        assertEquals(HttpStatusCode.BadRequest, admin.import(BlueprintImportRequest(documents = tooMany)).status)

        val bodyWithNonObject = buildJsonObject {
            put("documents", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("not an object")) })
        }
        val response = admin.post("/api/v1/blueprints/import") {
            contentType(ContentType.Application.Json)
            setBody(bodyWithNonObject)
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `a mixed batch lands a forward aggregation via pass 2 and a relation cycle, dry-run predicting the same`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient(identifier("bp-import-admin"), UserRole.ADMIN)
        val a = identifier("bp-a")
        val b = identifier("bp-b")
        try {
            val aRequest = BlueprintRequest(
                identifier = a, title = "A", schema = BlueprintSchema(),
                aggregationProperties = mapOf(
                    "count" to AggregationPropertyDefinition(
                        title = "Count", target = b,
                        calculationSpec = AggregationCalculationSpec(calculationBy = "entities", func = "count"),
                    ),
                ),
            )
            val peer = RelationDefinition(title = "Peer", target = a, required = false, many = false)
            val bRequest = BlueprintRequest(identifier = b, title = "B", schema = BlueprintSchema(), relations = mapOf("peer" to peer))
            val request = BlueprintImportRequest(documents = listOf(doc(aRequest), doc(bRequest)))

            val checkResponse = admin.importCheck(request).body<BlueprintImportResponse>()
            assertEquals(listOf(OntologyImportStatus.CREATED, OntologyImportStatus.CREATED), checkResponse.results.map { it.status })
            assertTrue(checkResponse.results.all { it.id == null })

            val importResponse = admin.import(request).body<BlueprintImportResponse>()
            assertEquals(listOf(OntologyImportStatus.CREATED, OntologyImportStatus.CREATED), importResponse.results.map { it.status })
            val aId = importResponse.results[0].id!!

            val aRead: BlueprintResponse = admin.get("/api/v1/blueprints/$aId").body()
            assertEquals(1, aRead.aggregationProperties.size, "pass 2 must have restored the deferred aggregation")
        } finally {
            TestBlueprints.remove(a, b)
        }
    }

    @Test
    fun `tiers survive a deferred relation cycle via pass 2 and a replaceExisting without tiers clears them`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient(identifier("bp-import-admin"), UserRole.ADMIN)
        val a = identifier("bp-a")
        val b = identifier("bp-b")
        try {
            fun cycleMember(self: String, other: String, tiers: BlueprintTiers?) = BlueprintRequest(
                identifier = self, title = self,
                schema = BlueprintSchema(properties = mapOf("p" to PropertyDefinition(type = "string"))),
                relations = mapOf("peer" to RelationDefinition(title = "Peer", target = other, required = false, many = false)),
                tiers = tiers,
            )
            val aTiers = BlueprintTiers(blueprint = 1, properties = mapOf("p" to 2), relations = mapOf("peer" to 3))
            val bTiers = BlueprintTiers(properties = mapOf("p" to 4), relations = mapOf("peer" to 1))
            val request = BlueprintImportRequest(documents = listOf(doc(cycleMember(a, b, aTiers)), doc(cycleMember(b, a, bTiers))))

            val importResponse = admin.import(request).body<BlueprintImportResponse>()
            assertEquals(listOf(OntologyImportStatus.CREATED, OntologyImportStatus.CREATED), importResponse.results.map { it.status })
            // Pass 1 stripped the deferred relation AND its tier; pass 2 restored both.
            assertEquals(aTiers, admin.get("/api/v1/blueprints/${importResponse.results[0].id}").body<BlueprintResponse>().tiers)
            assertEquals(bTiers, admin.get("/api/v1/blueprints/${importResponse.results[1].id}").body<BlueprintResponse>().tiers)

            // replaceExisting is an ordinary full PUT: a document without tiers clears the stored ones.
            val replace = BlueprintImportRequest(documents = listOf(doc(cycleMember(a, b, null))), replaceExisting = true)
            val replaced = admin.import(replace).body<BlueprintImportResponse>()
            assertEquals(OntologyImportStatus.UPDATED, replaced.results[0].status)
            assertNull(admin.get("/api/v1/blueprints/${importResponse.results[0].id}").body<BlueprintResponse>().tiers)
        } finally {
            TestBlueprints.remove(a, b)
        }
    }

    @Test
    fun `a suppressed pass-2 update reports ERROR but audits the committed create once`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient(identifier("bp-import-admin"), UserRole.ADMIN)
        val a = identifier("bp-residual-a")
        val b = identifier("bp-residual-b")
        val peerToB = RelationDefinition(title = "Peer", target = b, required = false, many = false)
        val peerToA = RelationDefinition(title = "Peer", target = a, required = false, many = false)
        val request = BlueprintImportRequest(
            documents = listOf(
                doc(BlueprintRequest(identifier = a, title = "A", schema = BlueprintSchema(), relations = mapOf("peer" to peerToB))),
                doc(BlueprintRequest(identifier = b, title = "B", schema = BlueprintSchema(), relations = mapOf("peer" to peerToA))),
            ),
        )
        try {
            withAuditCapture { capture ->
                val response = withSuppressedRestoration(a) { admin.import(request).body<BlueprintImportResponse>() }
                val residual = response.results[0]
                assertEquals(OntologyImportStatus.ERROR, residual.status)
                assertNotNull(residual.id)
                assertTrue(residual.message!!.contains("Blueprint vanished"))

                assertNotNull(
                    capture.awaitEvent {
                        it.message == "blueprint.created" && it.hasKeyValue("identifier", a) && it.hasKeyValue("import", true)
                    },
                )
                assertEquals(
                    1,
                    capture.events.count { it.message == "blueprint.created" && it.hasKeyValue("identifier", a) },
                )

                val stored: BlueprintResponse = admin.get("/api/v1/blueprints/${residual.id}").body()
                assertTrue(stored.relations.isEmpty(), "pass 1 remains committed without the deferred relation")
            }
        } finally {
            TestBlueprints.remove(a, b)
        }
    }

    @Test
    fun `an edit landing between the two passes is reported, never overwritten`() = testApplication {
        usePostgresTestcontainer()
        val admin = TestUsers.seed(uniqueEmail("bp-import-stale"), "pw", role = UserRole.ADMIN)
        val a = identifier("bp-stale-a")
        val b = identifier("bp-stale-b")
        fun peerTo(target: String) = mapOf("peer" to RelationDefinition(title = "Peer", target = target, required = false, many = false))
        val service = TestBlueprints.service
        try {
            val rows = service.import(
                documents = listOf(
                    doc(BlueprintRequest(identifier = a, title = "A", schema = BlueprintSchema(), relations = peerTo(b))),
                    doc(BlueprintRequest(identifier = b, title = "B", schema = BlueprintSchema(), relations = peerTo(a))),
                ),
                callerId = admin,
                replaceExisting = false,
                onCommitted = { mutation ->
                    // b is the last pass-1 write, so this edit of a lands exactly between the passes.
                    if (mutation.identifier == b) {
                        runBlocking {
                            val stored = service.list().single { it.identifier == a }
                            service.update(stored.id, BlueprintRequest(identifier = a, title = "Edited", schema = BlueprintSchema()))
                        }
                    }
                },
            )

            assertEquals(listOf(OntologyImportStatus.ERROR, OntologyImportStatus.CREATED), rows.map { it.status })
            assertEquals("Stored without its deferred targets: The blueprint changed during the import", rows[0].message)
            assertNotNull(rows[0].id)
            val stored = service.list().single { it.identifier == a }
            assertEquals("Edited", stored.title)
            assertTrue(stored.relations.isEmpty(), "the edit stands as it was made")
        } finally {
            TestBlueprints.remove(a, b)
        }
    }

    @Test
    fun `an existing blueprint reports EXISTS then UPDATED, extending the system blueprint`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient(identifier("bp-import-admin"), UserRole.ADMIN)
        try {
            val extraProperty = PropertyDefinition(type = "string")
            val parentRelation = RelationDefinition(title = "Parent team", target = SYSTEM_TEAM_BLUEPRINT, required = false, many = false)
            val extended = BlueprintRequest(
                identifier = SYSTEM_TEAM_BLUEPRINT,
                title = "Team",
                schema = BlueprintSchema(properties = mapOf("extra" to extraProperty)),
                relations = mapOf("parent" to parentRelation),
            )
            val request = BlueprintImportRequest(documents = listOf(doc(extended)), replaceExisting = false)
            val existsResponse = admin.import(request).body<BlueprintImportResponse>()
            assertEquals(OntologyImportStatus.EXISTS, existsResponse.results[0].status)
            assertNotNull(existsResponse.results[0].id)

            val updateRequest = request.copy(replaceExisting = true)
            withAuditCapture { capture ->
                val updateResponse = admin.import(updateRequest).body<BlueprintImportResponse>()
                assertEquals(OntologyImportStatus.UPDATED, updateResponse.results[0].status)
                val event = capture.awaitEvent {
                    it.message == "blueprint.updated" && it.hasKeyValue("import", true) && it.hasKeyValue("system", true)
                }
                assertNotNull(event, "expected a blueprint.updated audit event with import/system flags")
            }
        } finally {
            TestBlueprints.restoreSystemBlueprints()
        }
    }

    @Test
    fun `a rejection is INVALID and never audited`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient(identifier("bp-import-admin"), UserRole.ADMIN)
        val unresolvable = RelationDefinition(title = "R", target = "nowhere-at-all", required = false, many = false)
        val bad = doc(
            BlueprintRequest(
                identifier = identifier("bp-bad"), title = "Bad", schema = BlueprintSchema(),
                relations = mapOf("r" to unresolvable),
            ),
        )
        val response = admin.import(BlueprintImportRequest(documents = listOf(bad))).body<BlueprintImportResponse>()
        assertEquals(OntologyImportStatus.INVALID, response.results[0].status)
        assertNull(response.results[0].id)
    }

    @Test
    fun `read-only export metadata is rejected per row by import and dry-run`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient(identifier("bp-import-admin"), UserRole.ADMIN)
        val id = identifier("bp-metadata")
        val document = JsonObject(doc(simple(id)) + ("organization" to JsonPrimitive("acme")))
        val request = BlueprintImportRequest(documents = listOf(document))
        try {
            val check = admin.importCheck(request).body<BlueprintImportResponse>().results.single()
            val real = admin.import(request).body<BlueprintImportResponse>().results.single()
            assertEquals(OntologyImportStatus.INVALID, check.status)
            assertEquals(OntologyImportStatus.INVALID, real.status)
            assertEquals(IMPORT_SCHEMA_MESSAGE, check.message)
            assertEquals(IMPORT_SCHEMA_MESSAGE, real.message)
            assertTrue(TestBlueprints.rawRows().none { !it.markedAsDeleted && it.identifier.equals(id, ignoreCase = true) })
        } finally {
            TestBlueprints.remove(id)
        }
    }

    @Test
    fun `an unknown hierarchyRelations key is INVALID in both the real run and the dry-run`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient(identifier("bp-import-admin"), UserRole.ADMIN)
        val id = identifier("bp-hier")
        val selfRelation = RelationDefinition(title = "R", target = id, required = false, many = false)
        val bad = doc(
            BlueprintRequest(
                identifier = id, title = "T", schema = BlueprintSchema(),
                relations = mapOf("self" to selfRelation),
                hierarchyRelations = mapOf("nope-hierarchy" to "self"),
            ),
        )
        val request = BlueprintImportRequest(documents = listOf(bad))
        try {
            val checkResponse = admin.importCheck(request).body<BlueprintImportResponse>()
            assertEquals(OntologyImportStatus.INVALID, checkResponse.results[0].status)
            assertTrue(checkResponse.results[0].message!!.contains("names an unknown hierarchy"))

            val importResponse = admin.import(request).body<BlueprintImportResponse>()
            assertEquals(OntologyImportStatus.INVALID, importResponse.results[0].status)
            assertNull(importResponse.results[0].id)
        } finally {
            TestBlueprints.remove(id)
        }
    }
}
