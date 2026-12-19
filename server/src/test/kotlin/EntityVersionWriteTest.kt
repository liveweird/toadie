package ch.nokillswit

import ch.nokillswit.blueprints.ArrayItems
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityBulkChangeRequest
import ch.nokillswit.entities.EntityBulkOperation
import ch.nokillswit.entities.EntityBulkStatus
import ch.nokillswit.entities.EntityBulkTarget
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.EntityWriteKind
import ch.nokillswit.entities.baselineJson
import ch.nokillswit.entities.bulkChange
import ch.nokillswit.entities.import
import ch.nokillswit.entities.syncFromSource
import ch.nokillswit.entities.toDocument
import ch.nokillswit.infra.fetch.SourceWrite
import ch.nokillswit.infra.importing.OntologyImportStatus
import ch.nokillswit.users.UserRole
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every writer of an entity stores its version in the write's own transaction (2.70.0, `.claude/docs/persistence.md` "Entity
 * versions"): one case per row of the writer matrix — version count, origin, `changedFields`, the link to the History entry — and,
 * after every write, the invariant that the NEWEST version equals the stored row (`TestEntityVersions.assertInvariants`). The pins that
 * no writer can skip the hook are `EntityWriteSitesTest`'s; the rollback regressions are `EntityVersionAtomicTest`'s.
 */
class EntityVersionWriteTest {

    private val service: EntityService get() = TestEntities.service

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun seedUser(prefix: String): UInt = TestUsers.seed(uniqueEmail(prefix), "pw", name = prefix, role = UserRole.USER)

    private fun sourceUrl(marker: String) = "https://example.com/$marker/entity.json"

    private fun doc(request: EntityRequest): JsonObject = blueprintJson.encodeToJsonElement(request).jsonObject

    private fun strings(vararg values: String) = JsonArray(values.map { JsonPrimitive(it) })

    /** `tier` (a number), `tags` (a list of strings), `notes` (markdown) and a self-relation `peer`. */
    private suspend fun blueprint(id: String, owner: UInt) {
        TestBlueprints.service.create(
            BlueprintRequest(
                identifier = id, title = "T",
                schema = BlueprintSchema(
                    properties = mapOf(
                        "tier" to PropertyDefinition(type = "number"),
                        "tags" to PropertyDefinition(type = "array", items = ArrayItems(type = "string")),
                        "notes" to PropertyDefinition(type = "string", format = "markdown"),
                    ),
                ),
                relations = mapOf("peer" to RelationDefinition(title = "Peer", target = id, required = false, many = false)),
            ),
            owner,
        )
    }

    private fun request(
        blueprint: String,
        identifier: String,
        title: String = "T",
        properties: JsonObject = JsonObject(emptyMap()),
        relations: JsonObject = JsonObject(emptyMap()),
        sourceUrl: String? = null,
    ) = EntityRequest(blueprint, identifier, title, properties = properties, relations = relations, sourceUrl = sourceUrl)

    private fun props(vararg pairs: Pair<String, Any>): JsonObject = buildJsonObject {
        pairs.forEach { (key, value) ->
            when (value) {
                is JsonArray -> put(key, value)
                is Number -> put(key, value)
                else -> put(key, value.toString())
            }
        }
    }

    @Test
    fun `a create stores version 1 with the creator, the creation event and no changed-field count`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("ever-create")
        val bp = unique("bp-ever-create")
        val id = unique("ent-ever-create")
        try {
            blueprint(bp, actor)
            val created = service.create(request(bp, id, properties = props("tier" to 2)), actor)
            val versions = TestEntityVersions.of(created.id)
            val version = versions.single()
            assertEquals(1, version.version)
            assertEquals("EDIT", version.origin)
            assertNull(version.changedFields, "a first recorded state has no count")
            assertEquals(actor, version.createdBy)
            assertEquals(TestEntityEvents.of(created.id).single().id, version.eventId, "the version links to the CREATED event")
            assertEquals(created.updatedAt, version.createdAt, "the write's own instant")
            TestEntityVersions.assertInvariants(created.id)
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a PUT stores a version only when a stored field changed, and no-op PUTs, key reorders and a source-only change store none`() =
        testApplication {
            usePostgresTestcontainer()
            val actor = seedUser("ever-put")
            val editor = seedUser("ever-put-editor")
            val bp = unique("bp-ever-put")
            val id = unique("ent-ever-put")
            try {
                blueprint(bp, actor)
                val created = service.create(request(bp, id, properties = props("tier" to 1, "notes" to "n")), actor)

                service.update(created.id, request(bp, id, properties = props("tier" to 1, "notes" to "n")), editor)
                assertEquals(1, TestEntityVersions.count(created.id), "a byte-identical PUT stores nothing")

                service.update(created.id, request(bp, id, properties = props("notes" to "n", "tier" to 1)), editor)
                assertEquals(1, TestEntityVersions.count(created.id), "a PUT that only reorders object keys stores nothing")

                val eventsBefore = TestEntityEvents.count(created.id)
                service.update(created.id, request(bp, id, properties = props("tier" to 1, "notes" to "n"), sourceUrl = sourceUrl(id)),
                    editor)
                assertEquals(1, TestEntityVersions.count(created.id), "a source-reference-only change stores no version")
                assertEquals(eventsBefore + 1, TestEntityEvents.count(created.id), "...though History records it")

                service.update(
                    created.id, request(bp, id, title = "Edited", properties = props("tier" to 2, "notes" to "n"),
                        sourceUrl = sourceUrl(id)), editor,
                )
                val second = TestEntityVersions.of(created.id).last()
                assertEquals(2, second.version)
                assertEquals("EDIT", second.origin)
                assertEquals(2, second.changedFields, "title and properties.tier")
                assertEquals(editor, second.createdBy)
                assertEquals(TestEntityEvents.of(created.id).last().id, second.eventId, "linked to the UPDATED event")
                assertEquals("Edited", second.title)
                TestEntityVersions.assertInvariants(created.id)
            } finally {
                TestEntities.remove(id)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `a reorder of a list of scalars stores a version that has no History entry`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("ever-reorder")
        val bp = unique("bp-ever-reorder")
        val id = unique("ent-ever-reorder")
        try {
            blueprint(bp, actor)
            val created = service.create(request(bp, id, properties = props("tags" to strings("a", "b"))), actor)
            val events = TestEntityEvents.count(created.id)
            service.update(created.id, request(bp, id, properties = props("tags" to strings("b", "a"))), actor)
            assertEquals(events, TestEntityEvents.count(created.id), "History's diff ignores a pure reorder of a scalar list")
            val reordered = TestEntityVersions.of(created.id).last()
            assertEquals(2, reordered.version, "the stored document did change, so a version exists")
            assertNull(reordered.eventId)
            assertEquals(1, reordered.changedFields)
            assertTrue("\"b\",\"a\"" in reordered.document.replace(" ", ""), reordered.document)
            TestEntityVersions.assertInvariants(created.id)
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a bulk change stores a BULK version per updated row and none for an unchanged one`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("ever-bulk")
        val bp = unique("bp-ever-bulk")
        val ids = listOf(unique("ent-ever-bulk1"), unique("ent-ever-bulk2"))
        try {
            blueprint(bp, actor)
            val a = service.create(request(bp, ids[0], properties = props("tier" to 1)), actor)
            val b = service.create(request(bp, ids[1], properties = props("tier" to 5)), actor)
            val change = EntityBulkChangeRequest(
                bp, "properties.tier", EntityBulkOperation.SET, JsonPrimitive(5), listOf(EntityBulkTarget(a.id), EntityBulkTarget(b.id)),
            )
            val committed = mutableListOf<UInt>()
            val response = service.bulkChange(change, actor) { committed += it.id }
            assertEquals(listOf(EntityBulkStatus.UPDATED, EntityBulkStatus.UNCHANGED), response.results.map { it.status })
            val written = TestEntityVersions.of(a.id)
            assertEquals(listOf("EDIT", "BULK"), written.map { it.origin })
            assertEquals(1, written.last().changedFields)
            assertEquals(TestEntityEvents.of(a.id).last().id, written.last().eventId)
            assertEquals(1, TestEntityVersions.count(b.id), "an UNCHANGED row is not written, so it stores no version")
            TestEntityVersions.assertInvariants(a.id, b.id)
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `an entity sync stores a SYNC version when the copy differs and none when it matches, though it always records SYNCED`() =
        testApplication {
            usePostgresTestcontainer()
            val actor = seedUser("ever-sync")
            val bp = unique("bp-ever-sync")
            val id = unique("ent-ever-sync")
            try {
                blueprint(bp, actor)
                val url = sourceUrl(id)
                val created = service.create(request(bp, id, properties = props("tier" to 1), sourceUrl = url), actor)

                val events = TestEntityEvents.count(created.id)
                service.syncFromSource(created.id, request(bp, id, properties = props("tier" to 1)), actor)
                assertEquals(events + 1, TestEntityEvents.count(created.id), "a matching copy still mints its SYNCED event")
                assertEquals(1, TestEntityVersions.count(created.id), "...but no version")

                service.syncFromSource(created.id, request(bp, id, properties = props("tier" to 9)), actor)
                val synced = TestEntityVersions.of(created.id).last()
                assertEquals(listOf(2, "SYNC", 1), listOf(synced.version, synced.origin, synced.changedFields))
                assertEquals(TestEntityEvents.of(created.id).last().id, synced.eventId)
                TestEntityVersions.assertInvariants(created.id)
            } finally {
                TestEntities.remove(id)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `keeping the Toadie version and unlinking never store a version`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("ever-keep")
        val bp = unique("bp-ever-keep")
        val id = unique("ent-ever-keep")
        try {
            blueprint(bp, actor)
            val url = "https://github.com/acme/$id/blob/main/entities.json"
            val whole = request(bp, id, properties = props("tier" to 1))
            val created = service.create(whole.copy(sourceUrl = url), actor, SourceWrite.Synced(url))
            val declined = request(bp, "declined", title = "Declined")

            val kept = service.update(
                created.id, whole.copy(sourceUrl = url), actor, SourceWrite.Reviewed(url, baselineJson(declined, declined.toDocument())),
                created.updatedAt, EntityWriteKind.SYNC_KEPT_LOCAL,
            )
            assertEquals(1, kept.affected)
            assertEquals(1, TestEntityVersions.count(created.id), "a kept-local review changes no document")

            service.update(created.id, whole, actor, kind = EntityWriteKind.UNLINK, expectedUpdatedAt = kept.updatedAt)
            assertEquals(1, TestEntityVersions.count(created.id), "an unlink changes no document")
            TestEntityVersions.assertInvariants(created.id)
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the import stores IMPORT versions, a replace stores one only when it changed, and pass two stores a second version`() =
        testApplication {
            usePostgresTestcontainer()
            val importer = seedUser("ever-import")
            val bp = unique("bp-ever-import")
            val plain = unique("ent-ever-plain")
            val a = unique("ent-ever-cyc-a")
            val b = unique("ent-ever-cyc-b")
            try {
                blueprint(bp, importer)
                val rows = service.import(listOf(doc(request(bp, plain, properties = props("tier" to 1)))), importer,
                    replaceExisting = false) { }
                val plainId = assertNotNull(rows.single().id)
                val created = TestEntityVersions.of(plainId).single()
                assertEquals("IMPORT", created.origin)
                assertNull(created.changedFields)
                assertEquals(TestEntityEvents.of(plainId).single().id, created.eventId)

                // EXISTS and an UNCHANGED replace store nothing; a CHANGED replace stores one.
                assertEquals(
                    OntologyImportStatus.EXISTS,
                    service.import(listOf(doc(request(bp, plain, title = "X"))), importer, replaceExisting = false) { }.single().status,
                )
                service.import(listOf(doc(request(bp, plain, properties = props("tier" to 1)))), importer, replaceExisting = true) { }
                assertEquals(1, TestEntityVersions.count(plainId), "an UNCHANGED replace and an EXISTS row store no version")
                service.import(listOf(doc(request(bp, plain, properties = props("tier" to 2)))), importer, replaceExisting = true) { }
                assertEquals(listOf("IMPORT", "IMPORT"), TestEntityVersions.of(plainId).map { it.origin })
                assertEquals(1, TestEntityVersions.of(plainId).last().changedFields)

                // A mandatory-looking reference cycle: pass one stores the first row without its reference, pass two restores it.
                val cycle = service.import(
                    listOf(
                        doc(request(bp, a, relations = buildJsonObject { put("peer", b) })),
                        doc(request(bp, b, relations = buildJsonObject { put("peer", a) })),
                    ),
                    importer, replaceExisting = false,
                ) { }
                val ids = cycle.map { assertNotNull(it.id) }
                val origins = ids.map { id -> TestEntityVersions.of(id).map { it.origin } }
                assertEquals(1, origins.count { it == listOf("IMPORT", "IMPORT_DEFERRED") },
                    "one row got its second, deferred version: $origins")
                assertEquals(1, origins.count { it == listOf("IMPORT") }, origins.toString())
                val deferred = TestEntityVersions.of(ids[origins.indexOfFirst { it.size == 2 }]).last()
                assertEquals(1, deferred.changedFields)
                TestEntityVersions.assertInvariants(plainId, *ids.toUIntArray())
            } finally {
                TestEntities.remove(plain, a, b)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `a rename stores a version for the renamed entity and a CASCADE version for each rewritten referrer only`() = testApplication {
        usePostgresTestcontainer()
        val owner = seedUser("ever-rename-owner")
        val renamer = seedUser("ever-renamer")
        val bp = unique("bp-ever-rename")
        val oldId = unique("ent-ever-old")
        val newId = unique("ent-ever-new")
        val referrer = unique("ent-ever-referrer")
        val bystander = unique("ent-ever-bystander")
        try {
            blueprint(bp, owner)
            val target = service.create(request(bp, oldId), owner)
            val ref = service.create(request(bp, referrer, relations = buildJsonObject { put("peer", oldId) }), owner)
            val other = service.create(request(bp, bystander), owner)

            service.update(target.id, request(bp, newId), renamer)

            val own = TestEntityVersions.of(target.id).last()
            assertEquals(listOf(2, "EDIT", 1, renamer), listOf(own.version, own.origin, own.changedFields, own.createdBy))
            val cascaded = TestEntityVersions.of(ref.id)
            assertEquals(listOf("EDIT", "CASCADE"), cascaded.map { it.origin })
            assertEquals(listOf(1, renamer), listOf(cascaded.last().changedFields, cascaded.last().createdBy),
                "the renaming actor, one field")
            assertEquals(TestEntityEvents.of(ref.id).last().id, cascaded.last().eventId, "linked to the cascade's UPDATED event")
            assertTrue("\"$newId\"" in cascaded.last().document)
            assertEquals(1, TestEntityVersions.count(other.id), "an entity that held no reference gets no version")
            TestEntityVersions.assertInvariants(target.id, ref.id, other.id)
        } finally {
            TestEntities.remove(referrer, bystander, oldId, newId)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `renaming a team entity stores CASCADE versions for the team column and the format-team property of its referrers`() =
        testApplication {
            usePostgresTestcontainer()
            val owner = seedUser("ever-team-owner")
            val bp = unique("bp-ever-team")
            val oldTeam = unique("team-ever-old")
            val newTeam = unique("team-ever-new")
            val member = unique("ent-ever-member")
            try {
                TestBlueprints.service.create(
                    BlueprintRequest(
                        identifier = bp, title = "T",
                        schema = BlueprintSchema(properties = mapOf("squad" to PropertyDefinition(type = "string", format = "team"))),
                    ),
                    owner,
                )
                val team = service.create(EntityRequest(SYSTEM_TEAM_BLUEPRINT, oldTeam, "Team"), owner)
                val referrer = service.create(
                    EntityRequest(bp, member, "M", team = JsonPrimitive(oldTeam), properties = buildJsonObject { put("squad", oldTeam) }),
                    owner,
                )

                service.update(team.id, EntityRequest(SYSTEM_TEAM_BLUEPRINT, newTeam, "Team"), owner)

                val cascade = TestEntityVersions.of(referrer.id).last()
                assertEquals(listOf(2, "CASCADE", 2), listOf(cascade.version, cascade.origin, cascade.changedFields),
                    "team and properties.squad")
                assertEquals(JsonPrimitive(newTeam), blueprintJson.parseToJsonElement(assertNotNull(cascade.team)))
                TestEntityVersions.assertInvariants(team.id, referrer.id)
            } finally {
                TestEntities.remove(member, oldTeam, newTeam)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `deleting an entity removes its versions with it`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("ever-delete")
        val bp = unique("bp-ever-delete")
        val id = unique("ent-ever-delete")
        try {
            blueprint(bp, actor)
            val created = service.create(request(bp, id), actor)
            service.update(created.id, request(bp, id, title = "Edited"), actor)
            assertEquals(2, TestEntityVersions.count(created.id))
            assertEquals(1, service.delete(created.id, actor).affected)
            assertEquals(0, TestEntityVersions.count(created.id),
                "unreachable (the History 404 rule), so removed in the delete's transaction")
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a seeded run of mixed writes keeps the invariants and stores a version exactly when the stored row changed`() = testApplication {
        usePostgresTestcontainer()
        val actor = seedUser("ever-random")
        val bp = unique("bp-ever-random")
        val ids = listOf(unique("ent-ever-r1"), unique("ent-ever-r2"))
        try {
            blueprint(bp, actor)
            val entities = ids.map { service.create(request(bp, it), actor) }
            val random = Random(70)
            val tagSets = listOf(strings("a", "b"), strings("b", "a"), strings("a"), JsonArray(emptyList()))
            repeat(30) { step ->
                val subject = entities[random.nextInt(entities.size)]
                val identifier = subject.identifier
                val before = TestEntityVersions.snapshot(subject.id)
                val builder = request(bp, identifier)
                val next = when (random.nextInt(6)) {
                    0 -> builder.copy(title = "T${random.nextInt(3)}")
                    1 -> builder.copy(properties = props("tier" to random.nextInt(3)))
                    2 -> builder.copy(properties = props("tags" to tagSets[random.nextInt(tagSets.size)]))
                    3 -> builder.copy(properties = props("tier" to 1, "notes" to "n"),
                        relations = buildJsonObject { put("peer", ids.first { it != identifier }) })
                    4 -> builder.copy(properties = props("notes" to "n",
                        "tier" to 1)) // the same content as one of case 3's, other key order
                    else -> builder
                }
                val versionsBefore = TestEntityVersions.count(subject.id)
                service.update(subject.id, next, actor)
                val changed = TestEntityVersions.snapshot(subject.id) != before
                assertEquals(
                    versionsBefore + if (changed) 1 else 0, TestEntityVersions.count(subject.id),
                    "step $step: a version exactly when the stored row changed as JSON values",
                )
                TestEntityVersions.assertInvariants(*entities.map { it.id }.toUIntArray())
            }
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }
}
