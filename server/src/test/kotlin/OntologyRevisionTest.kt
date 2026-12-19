package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintResponse
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.BlueprintTiers
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.SyncBlueprintRequest
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.conversion.ConversionMapping
import ch.nokillswit.conversion.ConversionMappingRequest
import ch.nokillswit.dictionaries.Dictionary
import ch.nokillswit.dictionaries.DictionaryEntryInput
import ch.nokillswit.dictionaries.DictionaryUpdateRequest
import ch.nokillswit.entities.EntityBulkChangeRequest
import ch.nokillswit.entities.EntityBulkChangeResponse
import ch.nokillswit.entities.EntityBulkOperation
import ch.nokillswit.entities.EntityBulkStatus
import ch.nokillswit.entities.EntityBulkTarget
import ch.nokillswit.entities.EntityImportRequest
import ch.nokillswit.entities.EntityImportResponse
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.EntityReviewMarkRequest
import ch.nokillswit.entities.SyncEntityRequest
import ch.nokillswit.entities.ontologyRevision
import ch.nokillswit.entityquery.SavedEntityQuery
import ch.nokillswit.entityquery.SavedEntityQueryRequest
import ch.nokillswit.entityquery.SavedEntityQueryVisibility
import ch.nokillswit.infra.importing.OntologyImportStatus
import ch.nokillswit.integration.GraphQLHttpRequest
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.lenses.LensFilters
import ch.nokillswit.lenses.LensRequest
import ch.nokillswit.lenses.LensResponse
import ch.nokillswit.lenses.LensVisibility
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The V39 monotonic ontology-revision counter (`.claude/docs/persistence.md` "V39",
 * `.claude/docs/integration-api.md` "Ontology revision"): every committed blueprint write,
 * entity write, and `HIERARCHY`-dictionary replace bumps it exactly once; a rejected write, a
 * NAMESPACE/LIFECYCLE dictionary replace, and every pure read never do. `TestOntologyRevision`
 * (`TestEnvironment.kt`) reads the counter directly — it has no REST surface of its own, only a
 * GraphQL `revision` field on `BlueprintPage`/`EntityPage`/`OntologyErrors`.
 *
 * Sync is exercised on the real `POST …/{id}/sync` routes with a local fixture document: both
 * routes take the remote copy in the request body (`SyncEntityRequest`/`SyncBlueprintRequest`),
 * so no network fetch is involved. The MCP write tools and a deferring entity import are pinned
 * here too, since they reach the counter through their own call paths.
 */
class OntologyRevisionTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun simpleBlueprint(id: String, title: String = "T") =
        BlueprintRequest(identifier = id, title = title, schema = BlueprintSchema())

    private fun entityRequest(blueprint: String, identifier: String, title: String = "T") =
        EntityRequest(blueprint = blueprint, identifier = identifier, title = title)

    private suspend fun HttpClient.graphql(key: String, query: String): HttpResponse = post("/integration/graphql") {
        contentType(ContentType.Application.Json)
        header(HttpHeaders.Authorization, "Bearer $key")
        setBody(GraphQLHttpRequest(query))
    }

    @Test
    fun `blueprint create update and delete each bump the ontology revision exactly once`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("rev-bp-crud", UserRole.ADMIN)
        val id = unique("rev-bp")
        try {
            val beforeCreate = TestOntologyRevision.current()
            val created = admin.postJson("/api/v1/blueprints", simpleBlueprint(id)).body<BlueprintResponse>()
            assertEquals(beforeCreate + 1, TestOntologyRevision.current())

            val beforeUpdate = TestOntologyRevision.current()
            val update = admin.putJson("/api/v1/blueprints/${created.id}", simpleBlueprint(id, title = "T2"))
            assertEquals(HttpStatusCode.NoContent, update.status)
            assertEquals(beforeUpdate + 1, TestOntologyRevision.current())

            val beforeDelete = TestOntologyRevision.current()
            val delete = admin.delete("/api/v1/blueprints/${created.id}")
            assertEquals(HttpStatusCode.NoContent, delete.status)
            assertEquals(beforeDelete + 1, TestOntologyRevision.current())
        } finally {
            TestBlueprints.remove(id)
        }
    }

    @Test
    fun `entity create update and delete each bump the ontology revision exactly once, including a byte-identical PUT`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("rev-ent-crud", UserRole.ADMIN)
            val bpId = unique("rev-bp-owner")
            val entId = unique("rev-ent")
            try {
                admin.postJson("/api/v1/blueprints", simpleBlueprint(bpId))

                val beforeCreate = TestOntologyRevision.current()
                val created = admin.postJson("/api/v1/entities", entityRequest(bpId, entId)).body<EntityResponse>()
                assertEquals(beforeCreate + 1, TestOntologyRevision.current())

                // A byte-identical resubmission still bumps: `updatedAt` bumps on every entity/
                // blueprint PUT regardless of whether the document changed (`.claude/docs/
                // persistence.md`'s "D2" rule) — this counter follows the SAME posture rather than
                // diffing the document first, since it answers "did a write commit", not "did
                // anything change".
                val beforeNoop = TestOntologyRevision.current()
                val noop = admin.putJson("/api/v1/entities/${created.id}", entityRequest(bpId, entId))
                assertEquals(HttpStatusCode.NoContent, noop.status)
                assertEquals(beforeNoop + 1, TestOntologyRevision.current())

                val beforeDelete = TestOntologyRevision.current()
                assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entities/${created.id}").status)
                assertEquals(beforeDelete + 1, TestOntologyRevision.current())
            } finally {
                TestEntities.remove(entId)
                TestBlueprints.remove(bpId)
            }
        }

    // MCP groundwork (release 2.15.0): EntityService.ontologyRevision() is the same counter a
    // future non-HTTP caller reads directly, without a GraphQL/REST round trip.
    @Test
    fun `EntityService ontologyRevision matches the direct read and advances by one after an entity create`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("rev-ent-service"), "pw")
        val bpId = unique("rev-bp-service")
        val entId = unique("rev-ent-service")
        try {
            TestBlueprints.service.create(BlueprintRequest(identifier = bpId, title = "T", schema = BlueprintSchema()), owner)

            assertEquals(TestOntologyRevision.current(), TestEntities.service.ontologyRevision())

            val before = TestEntities.service.ontologyRevision()
            TestEntities.service.create(
                EntityRequest(blueprint = bpId, identifier = entId, title = "T"),
                owner,
            )
            assertEquals(before + 1, TestEntities.service.ontologyRevision())
            assertEquals(TestOntologyRevision.current(), TestEntities.service.ontologyRevision())
        } finally {
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `an entity import batch with no deferrals bumps the ontology revision exactly once per row`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("rev-ent-import", UserRole.ADMIN)
        val bpId = unique("rev-bp-import")
        val rowIdentifiers = (1..3).map { unique("rev-ent-import-row") }
        try {
            admin.postJson("/api/v1/blueprints", simpleBlueprint(bpId))
            val documents: List<JsonObject> = rowIdentifiers.map { blueprintJson.encodeToJsonElement(entityRequest(bpId, it)).jsonObject }

            val before = TestOntologyRevision.current()
            val response = admin.postJson("/api/v1/entities/import", EntityImportRequest(documents = documents))
                .body<EntityImportResponse>()
            assertTrue(response.results.all { it.status == OntologyImportStatus.CREATED }, response.results.toString())
            // No relation cycle, so every row lands on pass one — exactly one bump per row, never
            // a deferred pass-2 restoration for this batch.
            assertEquals(before + rowIdentifiers.size, TestOntologyRevision.current())
        } finally {
            TestEntities.remove(*rowIdentifiers.toTypedArray())
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `a rejected blueprint or entity write never bumps the ontology revision`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("rev-rejected", UserRole.ADMIN)
        val bpId = unique("rev-bp-reject")
        try {
            admin.postJson("/api/v1/blueprints", simpleBlueprint(bpId))

            val beforeConflict = TestOntologyRevision.current()
            val duplicate = admin.postJson("/api/v1/blueprints", simpleBlueprint(bpId))
            assertEquals(HttpStatusCode.Conflict, duplicate.status)
            assertEquals(beforeConflict, TestOntologyRevision.current())

            val beforeBadEntity = TestOntologyRevision.current()
            val badEntity = admin.postJson(
                "/api/v1/entities",
                entityRequest(blueprint = "does-not-exist-$bpId", identifier = unique("rev-ent-reject")),
            )
            assertEquals(HttpStatusCode.BadRequest, badEntity.status)
            assertEquals(beforeBadEntity, TestOntologyRevision.current())
        } finally {
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `a NAMESPACE replace never bumps while a HIERARCHY replace adding a value bumps once`() = testApplication {
        usePostgresTestcontainer()
        val namespaceValue = unique("rev-ns")
        val hierarchyValue = unique("rev-hier")
        try {
            val beforeNamespace = TestOntologyRevision.current()
            TestNamespaces.ensure(namespaceValue)
            assertEquals(beforeNamespace, TestOntologyRevision.current())

            val beforeHierarchy = TestOntologyRevision.current()
            TestHierarchies.ensure(hierarchyValue)
            assertEquals(beforeHierarchy + 1, TestOntologyRevision.current())
        } finally {
            TestNamespaces.remove(namespaceValue)
            TestHierarchies.remove(hierarchyValue)
        }
    }

    @Test
    fun `the GraphQL entities page carries the ontology revision, which advances by one after a PUT`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        TestRefTargets.ensure()
        val admin = seededClient("rev-gql", UserRole.ADMIN)
        val bpId = unique("rev-gql-bp")
        val entId = unique("rev-gql-ent")
        var clientId: UInt? = null
        try {
            admin.postJson("/api/v1/blueprints", simpleBlueprint(bpId))
            val created = admin.postJson("/api/v1/entities", entityRequest(bpId, entId)).body<EntityResponse>()
            val creator = TestUsers.seed(uniqueEmail("rev-gql-key"), "pw")
            val (id, key) = TestIntegrationClients.service.create("rev-gql-${UUID.randomUUID()}", creator)
            clientId = id
            val plain = jsonClient()
            val query = "{ entities(blueprint: \"$bpId\") { items { id } revision } }"

            val first = plain.graphql(key, query).body<JsonObject>()["data"]!!.jsonObject["entities"]!!.jsonObject
            val firstRevision = first["revision"]!!.jsonPrimitive.content.toLong()
            assertEquals(TestOntologyRevision.current(), firstRevision)

            admin.putJson("/api/v1/entities/${created.id}", entityRequest(bpId, entId, title = "Renamed"))

            val second = plain.graphql(key, query).body<JsonObject>()["data"]!!.jsonObject["entities"]!!.jsonObject
            val secondRevision = second["revision"]!!.jsonPrimitive.content.toLong()
            assertEquals(firstRevision + 1, secondRevision)
            assertEquals(TestOntologyRevision.current(), secondRevision)
        } finally {
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
            clientId?.let { TestIntegrationClients.service.revoke(it) }
        }
    }

    /**
     * The uncommitted-writer case: a raw JDBC connection performs the SAME two writes a real
     * committed entity PUT would (the row's own column plus the counter), under the SAME
     * `entities` SHARE ROW EXCLUSIVE lock the V28 protocol takes, but withholds the COMMIT —
     * `BlueprintConcurrencyTest`/`EntityConcurrencyTest`'s held-lock idiom retargeted from "does
     * a second writer wait" to "what does a concurrent reader see". It pins the observable
     * contract: while the writer is open a GraphQL page answers the OLD rows with the OLD
     * revision, and after the commit the NEW rows with the NEW revision.
     *
     * What it deliberately does NOT prove: that rows and revision ride ONE statement. A
     * two-statement implementation would pass this case too, because nothing commits BETWEEN a
     * single reader call's two statements here — that window is a few microseconds wide and has
     * no seam to hold it open without production timing hooks (which `.claude/docs/testing.md`
     * forbids). The same-statement property is enforced by code shape instead:
     * `ontologyRevisionExpression()` is a column of the row SELECT in `entityPageRowsWithRevision`
     * (`entities/EntityFilter.kt`) and `BlueprintService.listPage`, and review keeps it there.
     */
    @Test
    fun `a concurrent GraphQL read never sees a torn mix of old rows with the new revision or vice versa`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        TestRefTargets.ensure()
        val admin = seededClient("rev-torn", UserRole.ADMIN)
        val bpId = unique("rev-torn-bp")
        val entId = unique("rev-torn-ent")
        val originalTitle = "original"
        val heldTitle = "held-${UUID.randomUUID()}"
        var clientId: UInt? = null
        var holder: Connection? = null
        try {
            admin.postJson("/api/v1/blueprints", simpleBlueprint(bpId))
            val created = admin.postJson("/api/v1/entities", entityRequest(bpId, entId, title = originalTitle)).body<EntityResponse>()
            val creator = TestUsers.seed(uniqueEmail("rev-torn-key"), "pw")
            val (id, key) = TestIntegrationClients.service.create("rev-torn-${UUID.randomUUID()}", creator)
            clientId = id
            val plain = jsonClient()
            val query = "{ entities(blueprint: \"$bpId\") { items { id title } revision } }"

            val before = TestOntologyRevision.current()

            val connection = withContext(NonCancellable + Dispatchers.IO) {
                DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).apply {
                    autoCommit = false
                    createStatement().use { it.execute("LOCK TABLE entities IN SHARE ROW EXCLUSIVE MODE") }
                    prepareStatement("UPDATE entities SET title = ? WHERE id = ?").use { statement ->
                        statement.setString(1, heldTitle)
                        statement.setLong(2, created.id.toLong())
                        statement.executeUpdate()
                    }
                    createStatement().use { it.execute("UPDATE ontology_revision SET revision = revision + 1 WHERE id = 1") }
                }
            }
            holder = connection

            // The writer holds its lock and its write UNCOMMITTED — a plain read (ACCESS SHARE,
            // compatible with SHARE ROW EXCLUSIVE) proceeds without waiting, and MVCC guarantees
            // it sees the PRE-transaction snapshot: the old title together with the old revision.
            val duringWrite = plain.graphql(key, query).body<JsonObject>()["data"]!!.jsonObject["entities"]!!.jsonObject
            val itemDuring = duringWrite.getValue("items").jsonArray
                .single { it.jsonObject["id"]!!.jsonPrimitive.content == created.id.toString() }
            assertEquals(originalTitle, itemDuring.jsonObject["title"]!!.jsonPrimitive.content)
            assertEquals(before, duringWrite["revision"]!!.jsonPrimitive.content.toLong())

            withContext(NonCancellable + Dispatchers.IO) { connection.commit() }

            val afterCommit = plain.graphql(key, query).body<JsonObject>()["data"]!!.jsonObject["entities"]!!.jsonObject
            val itemAfter = afterCommit.getValue("items").jsonArray
                .single { it.jsonObject["id"]!!.jsonPrimitive.content == created.id.toString() }
            assertEquals(heldTitle, itemAfter.jsonObject["title"]!!.jsonPrimitive.content)
            assertEquals(before + 1, afterCommit["revision"]!!.jsonPrimitive.content.toLong())
        } finally {
            holder?.let { conn -> withContext(NonCancellable + Dispatchers.IO) { runCatching { conn.rollback() }; conn.close() } }
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
            clientId?.let { TestIntegrationClients.service.revoke(it) }
        }
    }

    @Test
    fun `an entity sync bumps the ontology revision exactly once`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("rev-ent-sync", UserRole.ADMIN)
        val bpId = unique("rev-bp-esync")
        val entId = unique("rev-ent-esync")
        try {
            admin.postJson("/api/v1/blueprints", simpleBlueprint(bpId))
            val created = admin.postJson(
                "/api/v1/entities",
                entityRequest(bpId, entId).copy(sourceUrl = "https://example.com/$entId/entity.json"),
            ).body<EntityResponse>()

            val before = TestOntologyRevision.current()
            val synced = admin.postJson(
                "/api/v1/entities/${created.id}/sync",
                SyncEntityRequest(document = entityRequest(bpId, entId, title = "From remote")),
            )
            assertEquals(HttpStatusCode.NoContent, synced.status)
            assertEquals(before + 1, TestOntologyRevision.current())
        } finally {
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `a blueprint sync bumps the ontology revision exactly once`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("rev-bp-sync", UserRole.ADMIN)
        val bpId = unique("rev-bp-bsync")
        try {
            val created = admin.postJson(
                "/api/v1/blueprints",
                simpleBlueprint(bpId).copy(sourceUrl = "https://example.com/$bpId/blueprint.json"),
            ).body<BlueprintResponse>()

            val before = TestOntologyRevision.current()
            val synced = admin.postJson(
                "/api/v1/blueprints/${created.id}/sync",
                SyncBlueprintRequest(document = simpleBlueprint(bpId, title = "From remote")),
            )
            assertEquals(HttpStatusCode.NoContent, synced.status)
            assertEquals(before + 1, TestOntologyRevision.current())
        } finally {
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `an entity import that defers a mutual optional relation bumps once per stored row and once per pass-two restoration`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("rev-ent-import-defer", UserRole.ADMIN)
            val bpId = unique("rev-bp-defer")
            val a = unique("rev-ent-defer-a")
            val b = unique("rev-ent-defer-b")
            try {
                admin.postJson(
                    "/api/v1/blueprints",
                    BlueprintRequest(
                        identifier = bpId,
                        title = "T",
                        schema = BlueprintSchema(),
                        relations = mapOf("peer" to RelationDefinition(title = "Peer", target = bpId, required = false, many = false)),
                    ),
                )
                fun document(identifier: String, peer: String) = blueprintJson.encodeToJsonElement(
                    EntityRequest(
                        blueprint = bpId,
                        identifier = identifier,
                        title = "T",
                        relations = buildJsonObject { put("peer", peer) },
                    ),
                ).jsonObject

                val before = TestOntologyRevision.current()
                val response = admin.postJson(
                    "/api/v1/entities/import",
                    EntityImportRequest(documents = listOf(document(a, b), document(b, a))),
                ).body<EntityImportResponse>()
                assertTrue(response.results.all { it.status == OntologyImportStatus.CREATED }, response.results.toString())

                // The mutual cycle forces ONE sibling reference to be deferred: both rows are stored
                // on pass one (2 bumps), then the deferred row's relation is restored by a pass-two
                // UPDATE (1 more). A fourth bump would mean a restoration ran for a row that deferred
                // nothing; a missing one, that pass two did not write through the bumping update.
                assertEquals(before + 3, TestOntologyRevision.current())
            } finally {
                TestEntities.remove(a, b)
                TestBlueprints.remove(bpId)
            }
        }

    @Test
    fun `MCP import_entities bumps once per stored row and delete_entity once`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        TestRefTargets.ensure()
        val owner = TestUsers.seed(uniqueEmail("rev-mcp"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("rev-mcp-${UUID.randomUUID()}", owner, IntegrationScope.WRITE)
        val bpId = unique("rev-bp-mcp")
        val rows = (1..3).map { unique("rev-ent-mcp") }
        try {
            TestBlueprints.service.create(simpleBlueprint(bpId), owner)
            val plain = jsonClient()
            val documents = JsonArray(rows.map { blueprintJson.encodeToJsonElement(entityRequest(bpId, it)).jsonObject })

            val beforeImport = TestOntologyRevision.current()
            val imported = plain.mcpToolCall(key, "import_entities", buildJsonObject { put("documents", documents) })
            assertEquals(rows.size, imported["summary"]!!.jsonObject["CREATED"]!!.jsonPrimitive.content.toInt())
            assertEquals(beforeImport + rows.size, TestOntologyRevision.current())

            val beforeDelete = TestOntologyRevision.current()
            val deleted = plain.mcpToolCall(
                key,
                "delete_entity",
                buildJsonObject { put("blueprint", bpId); put("identifier", rows.first()) },
            )
            assertEquals("true", deleted["deleted"]!!.jsonPrimitive.content)
            assertEquals(beforeDelete + 1, TestOntologyRevision.current())
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestEntities.remove(*rows.toTypedArray())
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `a lifecycles dictionary replace never bumps the ontology revision`() = testApplication {
        usePostgresTestcontainer()
        val lifecycle = unique("rev-lc")
        try {
            val beforeAdd = TestOntologyRevision.current()
            TestLifecycles.ensure(lifecycle)
            assertEquals(beforeAdd, TestOntologyRevision.current())

            val beforeRemove = TestOntologyRevision.current()
            TestLifecycles.remove(lifecycle)
            assertEquals(beforeRemove, TestOntologyRevision.current())
        } finally {
            TestLifecycles.remove(lifecycle)
        }
    }

    // ---- 2.49.0: the revision is the shared workspace's validity key (persistence.md, rule C) ------------------------------

    private fun selfRelatedBlueprint(id: String) = BlueprintRequest(
        identifier = id,
        title = "T",
        schema = BlueprintSchema(properties = mapOf("note" to PropertyDefinition(type = "string"))),
        relations = mapOf("peer" to RelationDefinition(title = "Peer", target = id, required = false, many = false)),
    )

    private fun noted(blueprint: String, identifier: String, note: String) =
        entityRequest(blueprint, identifier).copy(properties = buildJsonObject { put("note", note) })

    @Test
    fun `an entity rename bumps once together with its cascade`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("rev-ent-rename", UserRole.ADMIN)
        val bpId = unique("rev-bp-erename")
        val (a, b, renamed) = listOf(unique("rev-a"), unique("rev-b"), unique("rev-a2"))
        try {
            admin.postJson("/api/v1/blueprints", selfRelatedBlueprint(bpId))
            val target = admin.postJson("/api/v1/entities", entityRequest(bpId, a)).body<EntityResponse>()
            val referrer = admin.postJson(
                "/api/v1/entities",
                entityRequest(bpId, b).copy(relations = buildJsonObject { put("peer", a) }),
            ).body<EntityResponse>()

            val before = TestOntologyRevision.current()
            assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/entities/${target.id}", entityRequest(bpId, renamed)).status)
            assertEquals(before + 1, TestOntologyRevision.current(), "the rename and the referrer it rewrote: one transaction, one bump")
            val rewritten = admin.get("/api/v1/entities/${referrer.id}").body<EntityResponse>()
            assertEquals(JsonPrimitive(renamed), rewritten.relations["peer"], "the cascade did run")
        } finally {
            TestEntities.remove(a, b, renamed)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `a blueprint rename bumps once together with its cascade`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("rev-bp-rename", UserRole.ADMIN)
        val (target, referrer, renamed) = listOf(unique("rev-bp-t"), unique("rev-bp-r"), unique("rev-bp-t2"))
        try {
            val created = admin.postJson("/api/v1/blueprints", simpleBlueprint(target)).body<BlueprintResponse>()
            val referring = admin.postJson(
                "/api/v1/blueprints",
                simpleBlueprint(referrer).copy(
                    relations = mapOf("rel" to RelationDefinition(title = "Rel", target = target, required = false, many = false)),
                ),
            ).body<BlueprintResponse>()

            val before = TestOntologyRevision.current()
            assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/blueprints/${created.id}", simpleBlueprint(renamed)).status)
            assertEquals(before + 1, TestOntologyRevision.current())
            val rewritten = admin.get("/api/v1/blueprints/${referring.id}").body<BlueprintResponse>()
            assertEquals(renamed, rewritten.relations.getValue("rel").target, "the cascade did run")
        } finally {
            TestBlueprints.remove(referrer, target, renamed)
        }
    }

    @Test
    fun `a bulk change bumps once per written row and never for an unchanged or stale row`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("rev-bulk", UserRole.ADMIN)
        val bpId = unique("rev-bp-bulk")
        val idents = listOf(unique("rev-bulk-write"), unique("rev-bulk-stale"), unique("rev-bulk-same"))
        try {
            admin.postJson("/api/v1/blueprints", selfRelatedBlueprint(bpId))
            val (write, stale, same) = idents.mapIndexed { index, identifier ->
                admin.postJson("/api/v1/entities", noted(bpId, identifier, if (index == 2) "new" else "old")).body<EntityResponse>()
            }
            val request = EntityBulkChangeRequest(
                blueprint = bpId,
                field = "properties.note",
                operation = EntityBulkOperation.SET,
                value = JsonPrimitive("new"),
                entities = listOf(
                    EntityBulkTarget(write.id, write.updatedAt),
                    EntityBulkTarget(stale.id, stale.updatedAt - 1),
                    EntityBulkTarget(same.id, same.updatedAt),
                ),
            )

            val beforeCheck = TestOntologyRevision.current()
            admin.postJson("/api/v1/entities/bulk-change/check", request)
            assertEquals(beforeCheck, TestOntologyRevision.current(), "the preview writes nothing")

            val before = TestOntologyRevision.current()
            val response = admin.postJson("/api/v1/entities/bulk-change", request).body<EntityBulkChangeResponse>()
            assertEquals(
                listOf(EntityBulkStatus.UPDATED, EntityBulkStatus.STALE, EntityBulkStatus.UNCHANGED),
                response.results.map { it.status },
            )
            assertEquals(before + 1, TestOntologyRevision.current())
        } finally {
            TestEntities.remove(*idents.toTypedArray())
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `a team or user system entity write bumps like any other entity`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("rev-system", UserRole.ADMIN)
        val team = unique("rev-team")
        val user = unique("rev-user")
        try {
            val beforeTeam = TestOntologyRevision.current()
            val created = admin.postJson("/api/v1/entities", EntityRequest(blueprint = "_team", identifier = team, title = team))
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            assertEquals(beforeTeam + 1, TestOntologyRevision.current())

            val beforeUser = TestOntologyRevision.current()
            val userRequest = EntityRequest(
                blueprint = "_user",
                identifier = user,
                title = user,
                properties = buildJsonObject { put("email", "$user@example.com") },
                relations = buildJsonObject { put("team", JsonArray(listOf(JsonPrimitive(team)))) },
            )
            val stored = admin.postJson("/api/v1/entities", userRequest)
            assertEquals(HttpStatusCode.Created, stored.status, stored.bodyAsText())
            assertEquals(beforeUser + 1, TestOntologyRevision.current())

            val beforeEdit = TestOntologyRevision.current()
            val id = stored.body<EntityResponse>().id
            assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/entities/$id", userRequest.copy(title = "Renamed")).status)
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entities/$id").status)
            assertEquals(beforeEdit + 2, TestOntologyRevision.current())
        } finally {
            TestEntities.remove(user, team)
        }
    }

    @Test
    fun `a PUT that changes only the source reference bumps`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("rev-source", UserRole.ADMIN)
        val bpId = unique("rev-bp-source")
        val entId = unique("rev-ent-source")
        try {
            admin.postJson("/api/v1/blueprints", simpleBlueprint(bpId))
            val created = admin.postJson("/api/v1/entities", entityRequest(bpId, entId)).body<EntityResponse>()
            val before = TestOntologyRevision.current()
            val sourced = entityRequest(bpId, entId).copy(sourceUrl = "https://example.com/$entId/entity.json")
            assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/entities/${created.id}", sourced).status)
            assertEquals(before + 1, TestOntologyRevision.current())
        } finally {
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `a blueprint PUT that changes only tiers or hierarchy relations bumps`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("rev-bp-tiers", UserRole.ADMIN)
        val bpId = unique("rev-bp-tiers")
        val hierarchy = unique("rev-tiers-h")
        try {
            TestHierarchies.ensure(hierarchy)
            val created = admin.postJson("/api/v1/blueprints", selfRelatedBlueprint(bpId)).body<BlueprintResponse>()

            val beforeTiers = TestOntologyRevision.current()
            val tiered = selfRelatedBlueprint(bpId).copy(tiers = BlueprintTiers(blueprint = 2))
            assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/blueprints/${created.id}", tiered).status)
            assertEquals(beforeTiers + 1, TestOntologyRevision.current())

            val beforeHierarchy = TestOntologyRevision.current()
            val rooted = tiered.copy(hierarchyRelations = mapOf(hierarchy to "peer"))
            assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/blueprints/${created.id}", rooted).status)
            assertEquals(beforeHierarchy + 1, TestOntologyRevision.current())
        } finally {
            TestBlueprints.remove(bpId)
            TestHierarchies.remove(hierarchy)
        }
    }

    @Test
    fun `a HIERARCHY replace that renames or removes a value bumps once`() = testApplication {
        usePostgresTestcontainer()
        val original = unique("rev-h")
        val renamed = unique("rev-h2")
        try {
            TestHierarchies.ensure(original)
            val entries = TestHierarchies.service.read(Dictionary.HIERARCHY)
            val beforeRename = TestOntologyRevision.current()
            TestHierarchies.service.replace(
                Dictionary.HIERARCHY,
                DictionaryUpdateRequest(entries.map { DictionaryEntryInput(it.id, if (it.value == original) renamed else it.value) }),
            )
            assertEquals(beforeRename + 1, TestOntologyRevision.current())

            val beforeRemove = TestOntologyRevision.current()
            TestHierarchies.remove(renamed)
            assertEquals(beforeRemove + 1, TestOntologyRevision.current())
        } finally {
            TestHierarchies.remove(original, renamed)
        }
    }

    @Test
    fun `MCP bulk_change_entities bumps once per written row`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        TestRefTargets.ensure()
        val owner = TestUsers.seed(uniqueEmail("rev-mcp-bulk"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("rev-mcp-bulk-${UUID.randomUUID()}", owner, IntegrationScope.WRITE)
        val bpId = unique("rev-bp-mcp-bulk")
        val idents = listOf(unique("rev-mcp-bulk-a"), unique("rev-mcp-bulk-b"), unique("rev-mcp-bulk-same"))
        try {
            TestBlueprints.service.create(selfRelatedBlueprint(bpId), owner)
            val rows = idents.mapIndexed { index, identifier ->
                TestEntities.service.create(noted(bpId, identifier, if (index == 2) "new" else "old"), owner)
            }
            val plain = jsonClient()
            fun arguments(dryRun: Boolean) = buildJsonObject {
                put("blueprint", bpId)
                put("field", "properties.note")
                put("operation", "SET")
                put("value", "new")
                put("entities", JsonArray(rows.map { row -> buildJsonObject { put("id", row.id.toLong()) } }))
                put("dryRun", dryRun)
            }

            val beforePreview = TestOntologyRevision.current()
            plain.mcpToolCall(key, "bulk_change_entities", arguments(dryRun = true))
            assertEquals(beforePreview, TestOntologyRevision.current(), "a dry run writes nothing")

            val before = TestOntologyRevision.current()
            val result = plain.mcpToolCall(key, "bulk_change_entities", arguments(dryRun = false))
            val statuses = result.getValue("results").jsonArray.map { it.jsonObject.getValue("status").jsonPrimitive.content }
            assertEquals(listOf("UPDATED", "UPDATED", "UNCHANGED"), statuses)
            assertEquals(before + 2, TestOntologyRevision.current())
        } finally {
            TestIntegrationClients.service.revoke(clientId)
            TestEntities.remove(*idents.toTypedArray())
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `a review mark never bumps the ontology revision, and the edit after it still does`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("rev-review-mark", UserRole.ADMIN)
        val bpId = unique("rev-bp-review")
        val entId = unique("rev-ent-review")
        try {
            admin.postJson("/api/v1/blueprints", simpleBlueprint(bpId))
            val created = admin.postJson("/api/v1/entities", entityRequest(bpId, entId)).body<EntityResponse>()

            // No cached whole-workspace read, graph body or query consults the review columns (`.claude/docs/persistence.md` "V65"),
            // so a mark changes what no revision-keyed read shows. The settings row of the thresholds is equally outside the counter.
            val before = TestOntologyRevision.current()
            val mark = admin.postJson("/api/v1/entities/${created.id}/review", EntityReviewMarkRequest(created.updatedAt))
            assertEquals(HttpStatusCode.NoContent, mark.status, mark.bodyAsText())
            assertEquals(before, TestOntologyRevision.current(), "a mark never bumps")

            val edit = admin.putJson("/api/v1/entities/${created.id}", entityRequest(bpId, entId))
            assertEquals(HttpStatusCode.NoContent, edit.status)
            assertEquals(before + 1, TestOntologyRevision.current(), "an ordinary write after it still bumps once")
        } finally {
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `conformance, saved query, lens and mapping writes never bump`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("rev-other-writes", UserRole.ADMIN)
        val pusher = TestUsers.seed(uniqueEmail("rev-other-pusher"), "pw")
        val ruleKey = uniqueRuleKey()
        try {
            val before = TestOntologyRevision.current()

            val lens = admin.postJson(
                "/api/v1/lenses",
                LensRequest(name = unique("rev-lens"), visibility = LensVisibility.PRIVATE, filters = LensFilters()),
            )
            assertEquals(HttpStatusCode.Created, lens.status, lens.bodyAsText())
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/lenses/${lens.body<LensResponse>().id}").status)

            val query = admin.postJson(
                "/api/v1/entity-queries",
                SavedEntityQueryRequest(unique("rev-query"), SavedEntityQueryVisibility.PRIVATE, "MATCH (e) RETURN e"),
            )
            assertEquals(HttpStatusCode.Created, query.status, query.bodyAsText())
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entity-queries/${query.body<SavedEntityQuery>().id}").status)

            val minimal = Json.parseToJsonElement("""{"schemaVersion": 1, "apiVersion": "backstage.io/v1alpha1", "pairs": []}""")
            val mapping = admin.postJson("/api/v1/conversion-mappings", ConversionMappingRequest(unique("rev-mapping"), minimal))
            assertEquals(HttpStatusCode.Created, mapping.status, mapping.bodyAsText())
            val mappingId = mapping.body<ConversionMapping>().id
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/conversion-mappings/$mappingId").status)

            TestConformance.service().pushRule(ruleKey, conformanceRule(ruleKey), pusher)

            assertEquals(before, TestOntologyRevision.current(), "none of these change what a whole-workspace entity read shows")
        } finally {
            TestConformance.purge(ruleKey)
        }
    }

    /** One stateless MCP `tools/call` POST; returns the tool result's `structuredContent`. */
    private suspend fun HttpClient.mcpToolCall(key: String, tool: String, arguments: JsonObject): JsonObject {
        val response = post("/integration/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            header(HttpHeaders.Authorization, "Bearer $key")
            setBody(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", 1)
                    put("method", "tools/call")
                    put("params", buildJsonObject { put("name", tool); put("arguments", arguments) })
                }.toString(),
            )
        }
        val text = response.bodyAsText()
        assertEquals(HttpStatusCode.OK, response.status, text)
        val result = Json.parseToJsonElement(text).jsonObject["result"]!!.jsonObject
        assertTrue(result["isError"]?.jsonPrimitive?.content != "true", text)
        return result["structuredContent"]!!.jsonObject
    }
}
