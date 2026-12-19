package ch.nokillswit

import ch.nokillswit.audit.neutralized
import ch.nokillswit.auth.LoginRequest
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintResponse
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import io.ktor.client.call.body
import ch.nokillswit.users.UserRole
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The audit trail (audit/Audit.kt): structured SLF4J events on the dedicated
 * `ch.nokillswit.audit` logger, fields as key/values (not message text).
 */
class AuditTest {

    @Test
    fun `successful login emits an audit event with the email as a key-value`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("audited")
        TestUsers.seed(email = email, password = "pw")
        withAuditCapture { capture ->
            jsonClient().postJson("/api/v1/login", LoginRequest(email, "pw"))
            val event = capture.awaitEvent { it.message == "login.success" && it.hasKeyValue("email", email) }
            assertNotNull(event, "expected a login.success audit event for $email")
        }
    }

    @Test
    fun `catalog file mutations emit audit events`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("catalogaudit")
        val userId = TestUsers.seed(email = email, password = "pw", role = UserRole.USER)
        withAuditCapture { capture ->
            val client = authedClient(email, "pw")
            val name = uniqueEntityName("audited")
            val fileId = client.createCatalogFile(componentFile(name)).id
            client.putJson("$CATALOG_FILES_PATH/$fileId", componentFile(name, title = "Edited"))
            client.delete("$CATALOG_FILES_PATH/$fileId")


            for (eventName in listOf("catalog_file.created", "catalog_file.updated", "catalog_file.deleted")) {
                val event = capture.awaitEvent {
                    it.message == eventName && it.hasKeyValue("catalogFileId", fileId.toLong())
                }
                assertNotNull(event, "expected a $eventName audit event for file $fileId")
                assertTrue(event.hasKeyValue("byUserId", userId.toLong()))
            }
        }
    }

    @Test
    fun `entity mutations emit audit events`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("entityaudit")
        val userId = TestUsers.seed(email = email, password = "pw", role = UserRole.USER)
        val adminEmail = uniqueEmail("entityaudit-admin")
        TestUsers.seed(email = adminEmail, password = "pw", role = UserRole.ADMIN)
        val bpId = "bp-audit-${UUID.randomUUID().toString().substring(0, 8)}"
        val entId = "ent-audit-${UUID.randomUUID().toString().substring(0, 8)}"
        try {
            withAuditCapture { capture ->
                val client = authedClient(email, "pw")
                // Blueprints are ADMIN-only (phase 1); entities are not (phase 2) — the USER
                // above only ever mutates the entity, so byUserId below is unambiguous.
                authedClient(adminEmail, "pw")
                    .postJson("/api/v1/blueprints", BlueprintRequest(identifier = bpId, title = "T", schema = BlueprintSchema()))
                    .body<BlueprintResponse>()
                val entity = client.postJson(
                    "/api/v1/entities",
                    EntityRequest(blueprint = bpId, identifier = entId, title = "T"),
                ).body<EntityResponse>()
                client.putJson(
                    "/api/v1/entities/${entity.id}",
                    EntityRequest(blueprint = bpId, identifier = entId, title = "Edited"),
                )
                client.delete("/api/v1/entities/${entity.id}")

                for (eventName in listOf("entity.created", "entity.updated", "entity.deleted")) {
                    val event = capture.awaitEvent { it.message == eventName && it.hasKeyValue("entityId", entity.id.toLong()) }
                    assertNotNull(event, "expected a $eventName audit event for entity ${entity.id}")
                    assertTrue(event.hasKeyValue("byUserId", userId.toLong()))
                    assertTrue(event.hasKeyValue("blueprint", bpId))
                }
            }
        } finally {
            TestEntities.remove(entId)
            TestBlueprints.remove(bpId)
        }
    }

    @Test
    fun `user management mutations emit audit events with deltas`() = testApplication {
        usePostgresTestcontainer()
        val adminEmail = uniqueEmail("useraudit")
        val adminId = TestUsers.seed(email = adminEmail, password = "pw-123456789")
        withAuditCapture { capture ->
            val client = authedClient(adminEmail, "pw-123456789")
            val email = uniqueEmail("audited-user")
            val created = client.post("/api/v1/users") {
                contentType(ContentType.Application.Json)
                setBody(
                    ch.nokillswit.users.UserCreateRequest(
                        name = "Audited One",
                        email = email,
                        password = "initial-pass-123",
                    ),
                )
            }.body<ch.nokillswit.users.UserResponse>()
            client.put("/api/v1/users/${created.id}") {
                contentType(ContentType.Application.Json)
                setBody(
                    ch.nokillswit.users.UserUpdateRequest(
                        name = "Audited Two",
                        email = email,
                        roles = listOf(ch.nokillswit.users.UserRole.ADMIN),
                    ),
                )
            }
            // A route-created user starts with the inverted-default MFA row — clearing it
            // (enabling MFA) is the actual change that must be audited.
            client.put("/api/v1/users/${created.id}/features") {
                contentType(ContentType.Application.Json)
                setBody(ch.nokillswit.users.UserFeaturesUpdateRequest(emptyList()))
            }
            client.delete("/api/v1/users/${created.id}")


            val createdEvent = capture.awaitEvent {
                it.message == "user.created" && it.hasKeyValue("email", email)
            }
            assertNotNull(createdEvent)
            assertTrue(createdEvent.hasKeyValue("byUserId", adminId.toLong()))
            val updatedEvent = capture.awaitEvent {
                it.message == "user.updated" && it.hasKeyValue("targetUserId", created.id.toLong())
            }
            assertNotNull(updatedEvent)
            assertTrue(updatedEvent.hasKeyValue("nameFrom", "Audited One"))
            assertTrue(updatedEvent.hasKeyValue("nameTo", "Audited Two"))
            val rolesEvent = capture.awaitEvent {
                it.message == "user.roles_changed" && it.hasKeyValue("targetUserId", created.id.toLong())
            }
            assertNotNull(rolesEvent)
            assertTrue(rolesEvent.hasKeyValue("rolesFrom", ""))
            assertTrue(rolesEvent.hasKeyValue("rolesTo", "ADMIN"))
            val featuresEvent = capture.awaitEvent {
                it.message == "user.features_changed" && it.hasKeyValue("targetUserId", created.id.toLong())
            }
            assertNotNull(featuresEvent)
            assertTrue(featuresEvent.hasKeyValue("featuresFrom", "MFA"))
            assertTrue(featuresEvent.hasKeyValue("featuresTo", ""))
            assertNotNull(
                capture.awaitEvent {
                    it.message == "user.deleted" && it.hasKeyValue("targetUserId", created.id.toLong())
                },
            )
        }
    }

    @Test
    fun `failed login emits an audit event carrying the failure reason`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("failaudit")
        TestUsers.seed(email = email, password = "right-pw")
        withAuditCapture { capture ->
            jsonClient().postJson("/api/v1/login", LoginRequest(email, "wrong-pw"))
            val event = capture.awaitEvent { it.message == "login.failure" && it.hasKeyValue("email", email) }
            assertNotNull(event, "expected a login.failure audit event for $email")
            assertTrue(event.hasKeyValue("reason", "wrong_password"))
        }
    }

    @Test
    fun `an email that carries line breaks cannot start a new line in the audit trail`() = testApplication {
        usePostgresTestcontainer()
        val marker = UUID.randomUUID().toString()
        withAuditCapture { capture ->
            val response = jsonClient().postJson("/api/v1/login", LoginRequest("$marker\r\nlogin.success email=forged@test\u2028x", "pw"))
            assertEquals(HttpStatusCode.Unauthorized, response.status)
            val event = assertNotNull(
                capture.awaitEvent { e -> e.message == "login.failure" && e.keyValuePairs.any { marker in it.value.toString() } },
            )
            assertTrue(event.hasKeyValue("email", "$marker\\u000d\\u000alogin.success email=forged@test\\u2028x"), "${event.keyValuePairs}")
        }
    }

    @Test
    fun `an audit value keeps its type and text unless a character in it can break, reorder or forge a line`() {
        val untouched = listOf(7L, true, null, "zażółć 👩‍💻 a/b 'c'", UserRole.ADMIN, listOf("a", 1))
        for (plain in untouched) assertEquals(plain, neutralized(plain))
        assertEquals("a\\u000ab\\u0085c\\u007fd", neutralized("a\nb\u0085c\u007fd"))
        assertEquals("x\\u202ey\\u2029", neutralized("x\u202Ey\u2029"))
        assertEquals(listOf("a\\u0009b", 2), neutralized(listOf("a\tb", 2)))
        // A quote would close the value in the console line and start a forged field; a typed escape must not read like a real one.
        assertEquals("x\\u0022, userId=1, z=\\u0022", neutralized("x\", userId=1, z=\""))
        assertEquals("\\u005cu000a", neutralized("\\u000a"))
    }

    @Test
    fun `a denial audits the request path without its query string`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("deniedaudit")
        val userId = TestUsers.seed(email = email, password = "pw", role = UserRole.USER)
        // A filter value that must never reach the audit log (the Users list filters by email).
        val secret = "secret-${UUID.randomUUID()}"
        withAuditCapture { capture ->
            val response = authedClient(email, "pw").get("/api/v1/users?email=$secret")
            assertEquals(HttpStatusCode.Forbidden, response.status)
            val event = capture.awaitEvent { it.message == "authz.denied" && it.hasKeyValue("byUserId", userId.toLong()) }
            assertNotNull(event, "expected an authz.denied audit event for user $userId")
            assertTrue(event.hasKeyValue("path", "/api/v1/users"), "the path, without the query: ${event.keyValuePairs}")
            assertFalse(
                event.keyValuePairs.orEmpty().any { it.value?.toString()?.contains(secret) == true },
                "the query-string value must not appear in any field: ${event.keyValuePairs}",
            )
        }
    }
}
