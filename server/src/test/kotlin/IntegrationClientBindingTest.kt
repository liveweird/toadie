package ch.nokillswit

import ch.nokillswit.integration.IntegrationClientCreateResponse
import ch.nokillswit.integration.IntegrationClientRequest
import ch.nokillswit.integration.IntegrationClientResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A `report` key's check ids and results discount (2.45.0, V58/V59) through the ADMIN registry: the create rules, the two PUTs' order of
 * answers (401, 403, 400, 404, 409), what each audits (and what a no-op does not), and the legacy "unrestricted" state a pre-V58 key keeps.
 */
class IntegrationClientBindingTest {
    private fun uniqueName(prefix: String) = "$prefix-${UUID.randomUUID()}"

    private suspend fun HttpClient.create(name: String, scope: IntegrationScope, checkIds: List<String>?): HttpResponse =
        post("/api/v1/integration-clients") {
            contentType(ContentType.Application.Json)
            setBody(IntegrationClientRequest(name = name, scope = scope, checkIds = checkIds))
        }

    private suspend fun HttpClient.putCheckIds(id: Any, body: String): HttpResponse =
        put("/api/v1/integration-clients/$id/check-ids") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun HttpClient.putDiscount(id: Any, body: String): HttpResponse =
        put("/api/v1/integration-clients/$id/results-discount") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private fun ch.qos.logback.classic.spi.ILoggingEvent.value(key: String) = keyValuePairs?.firstOrNull { it.key == key }?.value

    @Test
    fun `a report key takes 1 to 50 distinct valid check ids, stored sorted, and no other scope may carry them`() = testApplication {
        usePostgresTestcontainer()
        val adminEmail = uniqueEmail("intb-create")
        TestUsers.seed(adminEmail, "pw")
        val admin = authedClient(adminEmail, "pw")

        val created = admin.create(uniqueName("intb"), IntegrationScope.REPORT, listOf("zeta-check", "alpha.check"))
        assertEquals(HttpStatusCode.Created, created.status)
        val body = created.body<IntegrationClientCreateResponse>()
        assertEquals(listOf("alpha.check", "zeta-check"), body.client.checkIds, "stored and returned sorted")
        assertNull(body.client.resultsDiscountedAt)
        val reread = admin.get("/api/v1/integration-clients/${body.client.id}").body<IntegrationClientResponse>()
        assertEquals(listOf("alpha.check", "zeta-check"), reread.checkIds)

        // Refused: a report key without ids, with none, with too many, with a malformed or repeated one; any other scope with ids.
        assertEquals(HttpStatusCode.BadRequest, admin.create(uniqueName("intb"), IntegrationScope.REPORT, null).status)
        assertEquals(HttpStatusCode.BadRequest, admin.create(uniqueName("intb"), IntegrationScope.REPORT, emptyList()).status)
        assertEquals(HttpStatusCode.BadRequest, admin.create(uniqueName("intb"), IntegrationScope.REPORT, List(51) { "check-$it" }).status)
        assertEquals(HttpStatusCode.Created, admin.create(uniqueName("intb"), IntegrationScope.REPORT, List(50) { "check-$it" }).status)
        for (bad in listOf("UPPER", "-lead", "has space", "", "a".repeat(65))) {
            assertEquals(HttpStatusCode.BadRequest, admin.create(uniqueName("intb"), IntegrationScope.REPORT, listOf(bad)).status, bad)
        }
        assertEquals(HttpStatusCode.BadRequest, admin.create(uniqueName("intb"), IntegrationScope.REPORT, listOf("dup", "dup")).status)
        for (scope in listOf(IntegrationScope.READ, IntegrationScope.WRITE, IntegrationScope.RULES)) {
            assertEquals(HttpStatusCode.BadRequest, admin.create(uniqueName("intb"), scope, listOf("x")).status, scope.name)
            assertEquals(HttpStatusCode.BadRequest, admin.create(uniqueName("intb"), scope, emptyList()).status, scope.name)
            val plain = admin.create(uniqueName("intb"), scope, null)
            assertEquals(HttpStatusCode.Created, plain.status)
            assertNull(plain.body<IntegrationClientCreateResponse>().client.checkIds)
        }
    }

    @Test
    fun `the check ids of a live report key are replaced by an admin, in the documented order, audited only when they change`() =
        testApplication {
            usePostgresTestcontainer()
            val adminEmail = uniqueEmail("intb-edit")
            val adminId = TestUsers.seed(adminEmail, "pw")
            val admin = authedClient(adminEmail, "pw")
            val userEmail = uniqueEmail("intb-edit-user")
            TestUsers.seed(userEmail, "pw", role = UserRole.USER)
            val user = authedClient(userEmail, "pw")
            val report = admin.create(uniqueName("intb"), IntegrationScope.REPORT, listOf("b-check", "a-check"))
                .body<IntegrationClientCreateResponse>().client
            val rules = admin.create(uniqueName("intb-rules"), IntegrationScope.RULES, null).body<IntegrationClientCreateResponse>().client
            val revoked = admin.create(uniqueName("intb-revoked"), IntegrationScope.REPORT, listOf("x"))
                .body<IntegrationClientCreateResponse>().client
            admin.post("/api/v1/integration-clients/${revoked.id}/revoke")
            val ok = """{"checkIds":["c-check","a-check"]}"""

            // 401, then 403 before the body is read, then 400, then 404, then 409.
            assertEquals(HttpStatusCode.Unauthorized, jsonClient().putCheckIds(report.id, ok).status)
            assertEquals(HttpStatusCode.Forbidden, user.putCheckIds(report.id, ok).status)
            assertEquals(HttpStatusCode.Forbidden, user.putCheckIds(999_999_999, "{}").status, "403 before 404 and 400")
            for (bad in listOf("""{"checkIds":[]}""", """{"checkIds":["UPPER"]}""", """{"checkIds":["a","a"]}""", """{}""", "not json")) {
                assertEquals(HttpStatusCode.BadRequest, admin.putCheckIds(report.id, bad).status, bad)
                assertEquals(HttpStatusCode.BadRequest, admin.putCheckIds(999_999_999, bad).status, "400 before 404: $bad")
            }
            assertEquals(HttpStatusCode.NotFound, admin.putCheckIds(999_999_999, ok).status)
            assertEquals(HttpStatusCode.Conflict, admin.putCheckIds(rules.id, ok).status, "not a report key")
            assertEquals(HttpStatusCode.Conflict, admin.putCheckIds(revoked.id, ok).status, "revoked")
            val reread = admin.get("/api/v1/integration-clients/${report.id}").body<IntegrationClientResponse>()
            assertEquals(listOf("a-check", "b-check"), reread.checkIds)

            withAuditCapture { capture ->
                val changed = admin.putCheckIds(report.id, ok)
                assertEquals(HttpStatusCode.OK, changed.status)
                assertEquals(listOf("a-check", "c-check"), changed.body<IntegrationClientResponse>().checkIds)
                val event = assertNotNull(capture.events.singleOrNull { it.message == "integration_client.check_ids_changed" })
                assertTrue(event.hasKeyValue("byUserId", adminId.toLong()))
                assertTrue(event.hasKeyValue("clientId", report.id.toLong()))
                assertEquals("a-check,b-check", event.value("before"))
                assertEquals("a-check,c-check", event.value("after"))
                assertEquals("c-check", event.value("added"))
                assertEquals("b-check", event.value("removed"))
                // The same list again (any order) is a 200 that writes and audits nothing.
                assertEquals(HttpStatusCode.OK, admin.putCheckIds(report.id, """{"checkIds":["c-check","a-check"]}""").status)
                assertEquals(1, capture.events.count { it.message == "integration_client.check_ids_changed" })
            }
        }

    @Test
    fun `an administrator binds a pre-V58 unrestricted report key with the same call`() = testApplication {
        usePostgresTestcontainer()
        val adminEmail = uniqueEmail("intb-legacy")
        TestUsers.seed(adminEmail, "pw")
        val admin = authedClient(adminEmail, "pw")
        val (id, _, _) = mintScopedKey(IntegrationScope.REPORT)
        assertNull(admin.get("/api/v1/integration-clients/$id").body<IntegrationClientResponse>().checkIds, "unrestricted")
        withAuditCapture { capture ->
            val bound = admin.putCheckIds(id, """{"checkIds":["only-this"]}""")
            assertEquals(HttpStatusCode.OK, bound.status)
            assertEquals(listOf("only-this"), bound.body<IntegrationClientResponse>().checkIds)
            val event = assertNotNull(capture.events.singleOrNull { it.message == "integration_client.check_ids_changed" })
            assertNull(event.value("before"), "the key was unrestricted")
            assertEquals("only-this", event.value("added"))
        }
        TestIntegrationClients.service.revoke(id)
    }

    @Test
    fun `the results discount is set and cleared by an admin on a live or revoked report key, audited on a change`() = testApplication {
        usePostgresTestcontainer()
        val adminEmail = uniqueEmail("intb-disc")
        val adminId = TestUsers.seed(adminEmail, "pw")
        val admin = authedClient(adminEmail, "pw")
        val userEmail = uniqueEmail("intb-disc-user")
        TestUsers.seed(userEmail, "pw", role = UserRole.USER)
        val user = authedClient(userEmail, "pw")
        val report = admin.create(uniqueName("intb"), IntegrationScope.REPORT, listOf("x")).body<IntegrationClientCreateResponse>().client
        val read = admin.create(uniqueName("intb-read"), IntegrationScope.READ, null).body<IntegrationClientCreateResponse>().client

        assertEquals(HttpStatusCode.Unauthorized, jsonClient().putDiscount(report.id, """{"discounted":true}""").status)
        assertEquals(HttpStatusCode.Forbidden, user.putDiscount(report.id, """{"discounted":true}""").status)
        assertEquals(HttpStatusCode.Forbidden, user.putDiscount(999_999_999, "{}").status)
        for (bad in listOf("{}", """{"discounted":"yes"}""", "not json")) {
            assertEquals(HttpStatusCode.BadRequest, admin.putDiscount(report.id, bad).status, bad)
            assertEquals(HttpStatusCode.BadRequest, admin.putDiscount(999_999_999, bad).status, "400 before 404: $bad")
        }
        assertEquals(HttpStatusCode.NotFound, admin.putDiscount(999_999_999, """{"discounted":true}""").status)
        assertEquals(HttpStatusCode.Conflict, admin.putDiscount(read.id, """{"discounted":true}""").status, "not a report key")

        withAuditCapture { capture ->
            val on = admin.putDiscount(report.id, """{"discounted":true}""")
            assertEquals(HttpStatusCode.OK, on.status)
            assertNotNull(on.body<IntegrationClientResponse>().resultsDiscountedAt)
            val event = assertNotNull(capture.events.singleOrNull { it.message == "integration_client.results_discounted" })
            assertTrue(event.hasKeyValue("byUserId", adminId.toLong()))
            assertTrue(event.hasKeyValue("clientId", report.id.toLong()))
            assertNotNull(event.value("serviceUserId"))
            // Repeating it changes nothing: still a 200, no second event, and the instant is the first one's.
            val first = on.body<IntegrationClientResponse>().resultsDiscountedAt
            val again = admin.putDiscount(report.id, """{"discounted":true}""").body<IntegrationClientResponse>()
            assertEquals(first, again.resultsDiscountedAt)
            assertEquals(1, capture.events.count { it.message == "integration_client.results_discounted" })

            // A revoked key may be counted again and discounted again: its past results are what the flag is about.
            assertEquals(HttpStatusCode.NoContent, admin.post("/api/v1/integration-clients/${report.id}/revoke").status)
            val off = admin.putDiscount(report.id, """{"discounted":false}""")
            assertEquals(HttpStatusCode.OK, off.status)
            assertNull(off.body<IntegrationClientResponse>().resultsDiscountedAt)
            assertNotNull(capture.events.singleOrNull { it.message == "integration_client.results_counted" })
            assertEquals(HttpStatusCode.OK, admin.putDiscount(report.id, """{"discounted":false}""").status)
            assertEquals(1, capture.events.count { it.message == "integration_client.results_counted" })
            assertNotNull(admin.putDiscount(report.id, """{"discounted":true}""").body<IntegrationClientResponse>().resultsDiscountedAt)
        }
        // The check ids of a revoked key stay frozen: a 409, not an edit.
        assertEquals(HttpStatusCode.Conflict, admin.putCheckIds(report.id, """{"checkIds":["y"]}""").status)
    }

    @Test
    fun `the V58 and V59 CHECKs keep the columns meaningless on any other scope`() = testApplication {
        usePostgresTestcontainer()
        val ownerId = TestUsers.seed(uniqueEmail("intb-check"), "pw")
        val created = TestIntegrationClients.service.create(uniqueName("intb-check"), ownerId, IntegrationScope.RULES)
        for ((column, value, constraint) in listOf(
            Triple("check_ids", "'[\"x\"]'", "ck_integration_clients_check_ids_report_only"),
            Triple("results_discounted_at", "1", "ck_integration_clients_results_discount_report_only"),
        )) {
            val thrown = runCatching {
                org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction(TestIntegrationClients.service.database) {
                    org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager.current()
                        .exec("UPDATE integration_clients SET $column = $value WHERE id = ${created.id}")
                }
            }.exceptionOrNull()
            assertNotNull(thrown, "$column on a rules key must be refused")
            assertTrue(generateSequence(thrown) { it.cause }.any { it.message?.contains(constraint) == true }, "$constraint in $thrown")
        }
        TestIntegrationClients.service.revoke(created.id)
    }
}
