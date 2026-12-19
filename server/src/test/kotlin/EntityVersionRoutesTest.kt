package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.CalculationPropertyDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityVersionPageResponse
import ch.nokillswit.entities.EntityVersionResponse
import ch.nokillswit.infra.concurrency.READ_BUDGET_BYTES
import ch.nokillswit.infra.concurrency.ReadLedgerKey
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `GET /api/v1/entities/{id}/versions`, `GET …/versions/{version}` and `DELETE …/versions/{version}` (2.70.0): the History read rule
 * (any authenticated user, 404 for a missing or deleted entity, 404 before a bad page parameter), a timeline without content, one
 * version admitted through the read ledger, and the ADMIN-only permanent deletion of one old version — guard first (403 before
 * 400/404/409, a path parameter that is not a whole number being refused earlier), 204 then 404, the newest refused with 409, an audit
 * line of ids and the number only.
 */
class EntityVersionRoutesTest {

    private val service get() = TestEntities.service

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    /** `tier` (a number), `name` (a string) and a computed `double` that must never reach a version. */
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

    private fun request(bp: String, id: String, tier: Int, name: String = "n", icon: String? = null, team: String? = null) = EntityRequest(
        bp, id, "T", icon = icon, team = team?.let { JsonPrimitive(it) },
        properties = buildJsonObject { put("tier", tier); put("name", name) },
    )

    private fun versionsPath(id: UInt) = "/api/v1/entities/$id/versions"

    @Test
    fun `every versions route answers 401 to an anonymous caller`() = testApplication {
        usePostgresTestcontainer()
        val anonymous = jsonClient()
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/entities/1/versions").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/entities/1/versions/1").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.delete("/api/v1/entities/1/versions/1").status)
    }

    @Test
    fun `the timeline lists newest first without any content, with the actor resolved and unset members absent`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vroute-list")
        val reader = TestUsers.seed(email, "pw", name = "Reader", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val editor = TestUsers.seed(uniqueEmail("vroute-editor"), "pw", name = "Editor Person", role = UserRole.USER)
        val bp = unique("bp-vroute-list")
        val id = unique("ent-vroute-list")
        try {
            blueprint(bp, reader)
            val created = service.create(request(bp, id, 1, name = "SECRET-VALUE"), reader)
            service.update(created.id, request(bp, id, 2, name = "SECRET-VALUE"), editor)

            val response = client.get(versionsPath(created.id))
            assertEquals(HttpStatusCode.OK, response.status)
            val raw = response.bodyAsText()
            assertFalse("SECRET-VALUE" in raw, "the timeline carries no content: $raw")
            val page: EntityVersionPageResponse = client.get(versionsPath(created.id)).body()
            assertEquals(2, page.total)
            assertEquals(listOf(2, 1), page.items.map { it.version })
            val (update, creation) = page.items
            assertEquals(listOf("EDIT", 1, editor, "Editor Person"),
                listOf(update.origin.name, update.changedFields, update.userId, update.userName))
            assertEquals(false, update.userDeleted)
            assertEquals(false, update.userServiceAccount)
            assertEquals(TestEntityEvents.of(created.id).last().id, update.eventId)
            assertNull(creation.changedFields)
            val items = parseJsonObject(raw)["items"] as JsonArray
            val oldest = items.last().jsonObject
            assertFalse("changedFields" in oldest, "unset optionals are absent, never null: $oldest")
            for (item in items.map { it.jsonObject }) {
                assertFalse("document" in item || "properties" in item || "team" in item || "identifier" in item, item.toString())
                val actor = listOf("userId", "userName", "userDeleted", "userServiceAccount").map { it in item }
                assertTrue(actor.all { it } || actor.none { it }, "the user* members come together or not at all: $item")
            }
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    private fun parseJsonObject(text: String): JsonObject = ch.nokillswit.blueprints.blueprintJson.parseToJsonElement(text).jsonObject

    @Test
    fun `the timeline pages, sorts on version only, and answers 404 before a bad parameter`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vroute-paging")
        val user = TestUsers.seed(email, "pw", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-vroute-paging")
        val id = unique("ent-vroute-paging")
        try {
            blueprint(bp, user)
            val created = service.create(request(bp, id, 0), user)
            for (n in 1..3) service.update(created.id, request(bp, id, n), user)
            val base = versionsPath(created.id)

            val second: EntityVersionPageResponse = client.get("$base?page=2&pageSize=3").body()
            assertEquals(4, second.total)
            assertEquals(listOf(1), second.items.map { it.version }, "page 2 of the newest-first order holds the oldest")
            val ascending: EntityVersionPageResponse = client.get("$base?sort=version").body()
            assertEquals(listOf(1, 2, 3, 4), ascending.items.map { it.version })
            val descending: EntityVersionPageResponse = client.get("$base?sort=-version&pageSize=100").body()
            assertEquals(listOf(4, 3, 2, 1), descending.items.map { it.version })

            for (bad in listOf("sort=title", "sort=createdAt", "page=0", "pageSize=0", "pageSize=101", "page=x")) {
                assertEquals(HttpStatusCode.BadRequest, client.get("$base?$bad").status, bad)
            }
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/entities/999999999/versions?sort=title").status, "404 wins over 400")
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `one version carries the stored content exactly, never a computed value, and absent members stay absent`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vroute-one")
        val user = TestUsers.seed(email, "pw", name = "Reader", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val serviceAccount = TestUsers.seedServiceAccount("vroute-client", uniqueEmail("vroute-svc"))
        val bp = unique("bp-vroute-one")
        val id = unique("ent-vroute-one")
        val team = unique("team-vroute")
        try {
            blueprint(bp, user)
            service.create(EntityRequest(SYSTEM_TEAM_BLUEPRINT, team, "Team"), user)
            val created = service.create(request(bp, id, 4), user)
            service.update(created.id, request(bp, id, 5, name = "later", icon = "Star", team = team), serviceAccount)
            assertTrue("double" in assertNotNull(service.read(created.id)).properties, "the entity read does compute it")

            val stored = client.get("${versionsPath(created.id)}/1")
            assertEquals("no-store", stored.headers[HttpHeaders.CacheControl], "a stored copy is never cached")
            val first: EntityVersionResponse = client.get("${versionsPath(created.id)}/1").body()
            assertEquals(listOf(1, "EDIT", id, "T"), listOf(first.version, first.origin.name, first.identifier, first.title))
            assertEquals(buildJsonObject { put("tier", 4); put("name", "n") }, first.properties)
            assertFalse("double" in first.properties, "stored properties only, never a computed value")
            assertNull(first.icon)
            assertNull(first.team)
            val rawFirst = parseJsonObject(client.get("${versionsPath(created.id)}/1").bodyAsText())
            assertFalse("icon" in rawFirst || "team" in rawFirst || "changedFields" in rawFirst, "absent, never null: $rawFirst")
            assertEquals(JsonObject(emptyMap()), first.relations)

            val second: EntityVersionResponse = client.get("${versionsPath(created.id)}/2").body()
            assertEquals(listOf("Star", JsonPrimitive(team)), listOf(second.icon, second.team))
            assertEquals(buildJsonObject { put("tier", 5); put("name", "later") }, second.properties)
            assertEquals(listOf(serviceAccount, true, 4), listOf(second.userId, second.userServiceAccount, second.changedFields))
            assertEquals(false, second.userDeleted)
        } finally {
            TestEntities.remove(id, team)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `one version answers 400 below 1, 404 for an unstored version or a missing entity, and 429 while the ledger is full`() =
        testApplication {
            usePostgresTestcontainer()
            val email = uniqueEmail("vroute-404")
            val user = TestUsers.seed(email, "pw", role = UserRole.USER)
            val client = authedClient(email, "pw")
            val bp = unique("bp-vroute-404")
            val id = unique("ent-vroute-404")
            try {
                blueprint(bp, user)
                val created = service.create(request(bp, id, 1), user)
                val base = versionsPath(created.id)
                assertEquals(HttpStatusCode.OK, client.get("$base/1").status)
                assertEquals(HttpStatusCode.NotFound, client.get("$base/2").status, "not (yet) stored")
                for (bad in listOf("0", "-1", "abc", "99999999999")) {
                    assertEquals(HttpStatusCode.BadRequest, client.get("$base/$bad").status, bad)
                }
                assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/entities/999999999/versions/0").status, "400 before the lookup")
                assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/entities/999999999/versions/1").status)

                val ledger = checkNotNull(application.attributes[ReadLedgerKey])
                val holder = ledger.open().apply { reserve(READ_BUDGET_BYTES - 1) }
                try {
                    val busy = client.get("$base/1")
                    assertEquals(HttpStatusCode.TooManyRequests, busy.status)
                    assertEquals("1", busy.headers[HttpHeaders.RetryAfter])
                    assertEquals(HttpStatusCode.NotFound, client.get("$base/7").status, "an unstored version reserves nothing")
                    assertEquals(HttpStatusCode.OK, client.get(base).status, "the timeline holds no content and reserves nothing")
                } finally {
                    holder.close()
                }
                assertEquals(HttpStatusCode.OK, client.get("$base/1").status, "released after")
                assertEquals(0L, ledger.inFlightBytes)

                service.delete(created.id, user)
                assertEquals(HttpStatusCode.NotFound, client.get("$base/1").status, "a deleted entity's versions are gone")
                assertEquals(HttpStatusCode.NotFound, client.get(base).status)
            } finally {
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `a BASELINE version has no actor and a version by a deleted user says so, on the list and on the single read`() =
        testApplication {
            usePostgresTestcontainer()
            val email = uniqueEmail("vroute-actor")
            val reader = TestUsers.seed(email, "pw", name = "Reader", role = UserRole.USER)
            val client = authedClient(email, "pw")
            val gone = TestUsers.seed(uniqueEmail("vroute-gone"), "pw", name = "Gone Person", role = UserRole.USER)
            val bp = unique("bp-vroute-actor")
            val id = unique("ent-vroute-actor")
            val actorMembers = listOf("userId", "userName", "userDeleted", "userServiceAccount")
            try {
                blueprint(bp, reader)
                val created = service.create(request(bp, id, 1), reader)
                service.update(created.id, request(bp, id, 2), gone)
                // Version 1 becomes what V64 would have seeded: a BASELINE (no actor, no History entry, no count) — the CHECK ties the two.
                suspendTransaction(sharedDatabaseForTests()) {
                    TransactionManager.current().exec(
                        "UPDATE entity_versions SET origin = 'BASELINE', created_by = NULL, event_id = NULL, changed_fields = NULL " +
                            "WHERE entity_id = ${created.id} AND version = 1",
                    )
                }
                TestUsers.softDelete(gone)
                val base = versionsPath(created.id)

                // A LEFT JOIN keeps the actor-less row on the list; an INNER JOIN would drop it (and the single read would be a 404).
                val items = parseJsonObject(client.get(base).bodyAsText())["items"] as JsonArray
                assertEquals(listOf(2, 1), items.map { it.jsonObject.getValue("version").toString().toInt() })
                val (listed2, listed1) = items.map { it.jsonObject }
                assertEquals("BASELINE", (listed1.getValue("origin") as JsonPrimitive).content)
                assertTrue(actorMembers.none { it in listed1 }, "every user* member is absent on a BASELINE: $listed1")
                assertTrue("eventId" !in listed1 && "changedFields" !in listed1, listed1.toString())
                assertEquals(true, (listed2.getValue("userDeleted") as JsonPrimitive).content.toBoolean())
                assertEquals(gone.toString(), (listed2.getValue("userId") as JsonPrimitive).content)

                val baseline = client.get("$base/1")
                assertEquals(HttpStatusCode.OK, baseline.status, "the BASELINE is readable: the single read joins the actor on the left")
                val baselineJson = parseJsonObject(baseline.bodyAsText())
                assertTrue(actorMembers.none { it in baselineJson }, "every user* member is absent on a BASELINE: $baselineJson")
                val byDeleted: EntityVersionResponse = client.get("$base/2").body()
                assertEquals(listOf(gone, true, false), listOf(byDeleted.userId, byDeleted.userDeleted, byDeleted.userServiceAccount))
            } finally {
                TestEntities.remove(id)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `one version is admitted at exactly eight times its document and team bytes, no less`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vroute-ratio")
        val user = TestUsers.seed(email, "pw", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-vroute-ratio")
        val id = unique("ent-vroute-ratio")
        val team = unique("team-vroute-ratio")
        try {
            blueprint(bp, user)
            service.create(EntityRequest(SYSTEM_TEAM_BLUEPRINT, team, "Team"), user)
            // Non-ASCII text: a reservation counted in characters instead of bytes would come out short.
            val created = service.create(request(bp, id, 1, name = "zażółć gęślą jaźń", team = team), user)
            val stored = TestEntityVersions.of(created.id).single()
            val bytes = stored.document.toByteArray().size + checkNotNull(stored.team).toByteArray().size
            assertTrue(bytes > stored.document.length + checkNotNull(stored.team).length, "the fixture has multi-byte text")
            val needed = bytes.toLong() * 8
            val ledger = checkNotNull(application.attributes[ReadLedgerKey])
            val path = "${versionsPath(created.id)}/1"

            // One byte short of the real reservation (8 x (document + team) bytes): refused.
            ledger.open().use { holder ->
                holder.reserve(READ_BUDGET_BYTES - (needed - 1))
                assertEquals(HttpStatusCode.TooManyRequests, client.get(path).status)
            }
            // Exactly enough room: admitted (a missing ratio or a missing team length would have been admitted above).
            ledger.open().use { holder ->
                holder.reserve(READ_BUDGET_BYTES - needed)
                assertEquals(HttpStatusCode.OK, client.get(path).status)
            }
            assertEquals(0L, ledger.inFlightBytes, "released after")
        } finally {
            TestEntities.remove(id, team)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the delete answers 403 before every check of the handler, and a version that is not a number is refused earlier with 400`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("vroute-guard-admin", UserRole.ADMIN)
            val plain = seededClient("vroute-guard-plain", UserRole.USER)
            val owner = TestUsers.seed(uniqueEmail("vroute-guard-owner"), "pw", role = UserRole.USER)
            val bp = unique("bp-vroute-guard")
            val id = unique("ent-vroute-guard")
            try {
                blueprint(bp, owner)
                val created = service.create(request(bp, id, 1), owner)
                service.update(created.id, request(bp, id, 2), owner)
                val base = versionsPath(created.id)
                // The guard comes first: below 1, a missing entity, a missing version and the newest are all 403 for a plain user.
                for (path in listOf("$base/0", "/api/v1/entities/999999999/versions/1", "$base/9", "$base/2", "$base/1")) {
                    assertEquals(HttpStatusCode.Forbidden, plain.delete(path).status, path)
                }
                // A version that is not a whole number (or is negative) never reaches the handler, for everyone.
                for (client in listOf(plain, admin)) {
                    for (bad in listOf("abc", "99999999999", "-1")) {
                        assertEquals(HttpStatusCode.BadRequest, client.delete("$base/$bad").status, bad)
                    }
                }
                assertEquals(listOf(1, 2), TestEntityVersions.numbers(created.id), "nothing was deleted")
            } finally {
                TestEntities.remove(id)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `both reads require the entity to be active themselves, whatever the route checked`() = testApplication {
        usePostgresTestcontainer()
        val user = TestUsers.seed(uniqueEmail("vroute-active"), "pw", role = UserRole.USER)
        val bp = unique("bp-vroute-active")
        val id = unique("ent-vroute-active")
        val versions = TestEntities.service.versionService
        val page = PageRequest(1, 50, listOf(SortField("version", descending = true)))
        try {
            blueprint(bp, user)
            val created = service.create(request(bp, id, 1), user)
            assertEquals(1L, versions.list(created.id, page).total)
            assertNotNull(versions.readBody(created.id, 1))
            // What an older build leaves behind: the entity soft-deleted, its versions still stored.
            setDeleted(created.id, true)
            assertEquals(1, TestEntityVersions.count(created.id).toInt(), "the versions are still stored")
            val listed = versions.list(created.id, page)
            assertEquals(0L, listed.total)
            assertTrue(listed.items.isEmpty())
            assertNull(versions.readBody(created.id, 1))
            setDeleted(created.id, false)
            assertNotNull(versions.readBody(created.id, 1))
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    private suspend fun setDeleted(entityId: UInt, deleted: Boolean) {
        suspendTransaction(sharedDatabaseForTests()) {
            TransactionManager.current().exec("UPDATE entities SET marked_as_deleted = $deleted WHERE id = $entityId")
        }
    }

    @Test
    fun `an origin this build does not know reads as EDIT and never fails the timeline`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vroute-origin")
        val user = TestUsers.seed(email, "pw", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-vroute-origin")
        val id = unique("ent-vroute-origin")
        try {
            blueprint(bp, user)
            val created = service.create(request(bp, id, 1), user)
            service.update(created.id, request(bp, id, 2), user)
            // A newer build wrote an origin this one has never heard of; the actor CHECK only constrains BASELINE.
            suspendTransaction(sharedDatabaseForTests()) {
                TransactionManager.current().exec(
                    "UPDATE entity_versions SET origin = 'RESTORE' WHERE entity_id = ${created.id} AND version = 2",
                )
            }
            val page: EntityVersionPageResponse = client.get(versionsPath(created.id)).body()
            assertEquals(listOf(2, 1), page.items.map { it.version })
            assertEquals(listOf("EDIT", "EDIT"), page.items.map { it.origin.name })
            val field: EntityVersionPageResponse = client.get("${versionsPath(created.id)}?field=title").body()
            assertEquals(listOf("EDIT", "EDIT"), field.items.map { it.origin.name })
            val one: EntityVersionResponse = client.get("${versionsPath(created.id)}/2").body()
            assertEquals("EDIT", one.origin.name)
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a stored version that no longer decodes answers 500 and logs its ids and the class, never its text`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vroute-decode")
        val user = TestUsers.seed(email, "pw", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-vroute-decode")
        val id = unique("ent-vroute-decode")
        val capture = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            blueprint(bp, user)
            val created = service.create(request(bp, id, 1), user)
            service.update(created.id, request(bp, id, 2), user)
            suspendTransaction(sharedDatabaseForTests()) {
                TransactionManager.current().exec(
                    "UPDATE entity_versions SET document = '{\"properties\": PASTED-SECRET-TEXT' " +
                        "WHERE entity_id = ${created.id} AND version = 1",
                )
            }
            val broken = client.get("${versionsPath(created.id)}/1")
            assertEquals(HttpStatusCode.InternalServerError, broken.status)
            assertFalse("PASTED-SECRET-TEXT" in broken.bodyAsText())
            assertEquals(HttpStatusCode.OK, client.get("${versionsPath(created.id)}/2").status, "the other versions are untouched")
            assertEquals(HttpStatusCode.OK, client.get(versionsPath(created.id)).status, "the timeline reads no content")
            val lines = capture.events.filter {
                it.level == ch.qos.logback.classic.Level.ERROR && it.formattedMessage.startsWith("Unhandled exception")
            }
            assertEquals(1, lines.size)
            val text = lines.single().formattedMessage + " " +
                generateSequence(lines.single().throwableProxy) { it.cause }.joinToString(" ") { it.message.orEmpty() }
            assertFalse("PASTED-SECRET-TEXT" in text, "no stored text in the log")
            assertTrue("stored version 1 of entity ${created.id} cannot be decoded" in text, text)
        } finally {
            capture.detach()
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `an administrator deletes one old version, the delete is guarded first, audited without content and leaves History alone`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("vroute-admin", UserRole.ADMIN)
            val plain = seededClient("vroute-plain", UserRole.USER)
            val owner = TestUsers.seed(uniqueEmail("vroute-owner"), "pw", role = UserRole.USER)
            val bp = unique("bp-vroute-del")
            val id = unique("ent-vroute-del")
            try {
                blueprint(bp, owner)
                val created = service.create(request(bp, id, 1, name = "PASTED-SECRET"), owner)
                service.update(created.id, request(bp, id, 2), owner)
                service.update(created.id, request(bp, id, 3), owner)
                val base = versionsPath(created.id)
                val events = TestEntityEvents.count(created.id)
                val revision = TestOntologyRevision.current()

                // 403 first, whatever else is wrong with the request.
                assertEquals(HttpStatusCode.Forbidden, plain.delete("$base/1").status)
                assertEquals(HttpStatusCode.Forbidden, plain.delete("$base/0").status, "403 before 400")
                assertEquals(HttpStatusCode.Forbidden, plain.delete("/api/v1/entities/999999999/versions/1").status, "403 before 404")
                assertEquals(HttpStatusCode.Forbidden, plain.delete("$base/3").status, "403 before 409")
                assertEquals(listOf(1, 2, 3), TestEntityVersions.numbers(created.id))

                assertEquals(HttpStatusCode.BadRequest, admin.delete("$base/0").status)
                assertEquals(HttpStatusCode.NotFound, admin.delete("/api/v1/entities/999999999/versions/1").status)
                assertEquals(HttpStatusCode.NotFound, admin.delete("$base/9").status)
                assertEquals(HttpStatusCode.Conflict, admin.delete("$base/3").status, "the newest equals the stored entity")

                withAuditCapture { capture ->
                    assertEquals(HttpStatusCode.NoContent, admin.delete("$base/1").status)
                    val event = capture.awaitEvent { it.message == "entity_version.deleted" && it.hasKeyValue("entityId",
                        created.id.toLong()) }
                    assertNotNull(event, "audited after success")
                    assertTrue(event.hasKeyValue("version", 1))
                    assertTrue(event.hasKeyValue("blueprint", bp) && event.hasKeyValue("identifier", id))
                    assertTrue(event.keyValuePairs.orEmpty().none { it.value?.toString()?.contains("PASTED-SECRET") == true },
                        "never content")
                    assertEquals(1,
                        capture.events.count { it.message == "entity_version.deleted" && it.hasKeyValue("entityId", created.id.toLong()) })
                }
                assertEquals(HttpStatusCode.NotFound, admin.delete("$base/1").status, "a repeat finds nothing")
                assertEquals(HttpStatusCode.NotFound, plain.get("$base/1").status, "the version is gone")
                assertEquals(listOf(2, 3), TestEntityVersions.numbers(created.id))
                val page: EntityVersionPageResponse = plain.get(base).body()
                assertEquals(listOf(3, 2), page.items.map { it.version })
                assertEquals(events, TestEntityEvents.count(created.id), "History is untouched")
                assertEquals(revision, TestOntologyRevision.current(), "no ontology-revision bump: nothing the read model sees changed")
                TestEntityVersions.assertInvariants(created.id)
            } finally {
                TestEntities.remove(id)
                TestBlueprints.remove(bp)
            }
        }
}
