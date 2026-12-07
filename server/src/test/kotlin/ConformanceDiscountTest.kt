package ch.nokillswit

import ch.nokillswit.entities.EntityGraph
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A DISCOUNTED `report` key (2.45.0, V59) over the real routes: its rows are stored and answered `ACCEPTED` like any other, but no record
 * head counts them (the status, the people's `discounted` marker, the due work list) and one never clears a re-check request; counting the
 * key again restores everything, because no result row is ever updated or deleted.
 */
class ConformanceDiscountTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun HttpResponse.items(): List<JsonObject> = jsonObject().getValue("items").jsonArray.map { it.jsonObject }

    private suspend fun HttpClient.discount(clientId: UInt, discounted: Boolean): HttpResponse =
        put("/api/v1/integration-clients/$clientId/results-discount") {
            contentType(ContentType.Application.Json)
            setBody("""{"discounted":$discounted}""")
        }

    /** The identifiers the Entity graph shows for [query] (the dollar spelled `#`). */
    private suspend fun HttpClient.shown(query: String): Set<String> =
        get("/api/v1/entities/graph?query=${URLEncoder.encode(query.replace('#', '$'), "UTF-8").replace("+", "%20")}")
            .body<EntityGraph>().nodes.map { it.identifier }.toSet()

    @Test
    fun `a discounted key's results are stored but leave the record unknown and due, flagged for people, never clearing a re-check`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-disc-admin", UserRole.ADMIN)
            val client = jsonClient()
            val (discountedId, discountedKey, _) = mintScopedKey(IntegrationScope.REPORT, "ci-discounted-" + UUID.randomUUID())
            val (honestId, honestKey, _) = mintScopedKey(IntegrationScope.REPORT, "ci-honest-" + UUID.randomUUID())
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val bp = unique("bp-cf-disc")
            val name = unique("ent-disc")
            val check = unique("check")
            val key = uniqueRuleKey()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val id = admin.postJson("/api/v1/entities", runnerEntity(bp, name)).body<EntityResponse>().id
                val by = TestUsers.seed(uniqueEmail("cf-disc-by"), "pw")
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), by)
                runner.cycle(key)
                val record = TestConformance.openRecordId(key, id)
                val now = runner.now.get()
                TestConformance.setRecheck(record, now - 5_000)

                suspend fun due() = client.getDue(honestKey, "?checkId=$check").items()
                suspend fun machineRow() = client.get("/integration/conformance/v1/rules/$key/records") {
                    header(HttpHeaders.Authorization, "Bearer $rulesKey")
                }.items().single()
                suspend fun peopleRow() = admin.get("/api/v1/conformance/rules/$key/records").items().single()
                suspend fun entityRow() = admin.get("/api/v1/entities/$id/conformance").items().single()

                // The key is discounted BEFORE it reports: an administrator's call, through the registry endpoint.
                assertEquals(
                    HttpStatusCode.OK,
                    admin.put("/api/v1/integration-clients/$discountedId/results-discount") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"discounted":true}""")
                    }.status,
                )
                val reported = client.postResults(
                    discountedKey,
                    resultsBody("run-d", resultRow(key, check, now - 1_000, "PASS", blueprint = bp, identifier = name)),
                )
                assertEquals(listOf("ACCEPTED"), reported.answers().map { it.statusOf() }, "a discounted key is answered like any other")
                assertEquals(1, TestConformance.resultRows(key).size, "and its row is stored")

                // Nothing counts it: the record reads as if no result existed, and the re-check request is still pending.
                assertTrue(machineRow().text("status") in setOf("UNKNOWN", "ADOPTING"), machineRow().toString())
                assertEquals(JsonNull, machineRow()["latest"])
                assertFalse("discounted" in machineRow(), "the machine row is 6.7's, with no discount member")
                assertEquals(JsonPrimitive(true), peopleRow()["discounted"], "people are told a discounted result is ignored")
                assertEquals(JsonNull, peopleRow()["latest"])
                assertEquals(JsonPrimitive(true), entityRow()["discounted"])
                assertTrue(entityRow().getValue("recheckRequestedAt") != JsonNull, "a discounted PASS never clears a re-check request")
                val listed = due()
                assertEquals(listOf(name), listed.map { it.getValue("entity").jsonObject.text("identifier") }, "the record is due again")

                // An honest key's newer PASS counts: COMPLIANT, the request cleared, nothing due, and no marker (the newest PASS is
                // honest).
                val honest = client.postResults(
                    honestKey,
                    resultsBody("run-h", resultRow(key, check, now - 500, "PASS", blueprint = bp, identifier = name)),
                )
                assertEquals(listOf("ACCEPTED"), honest.answers().map { it.statusOf() })
                assertEquals("COMPLIANT", machineRow().text("status"))
                assertEquals(JsonNull, peopleRow()["discounted"])
                assertEquals(JsonNull, entityRow()["discounted"])
                assertEquals(JsonNull, entityRow()["recheckRequestedAt"])
                assertEquals(emptyList(), due())

                // A discounted key's NEWER PASS is ignored beside it, and flagged: the honest one stays the head.
                runner.now.addAndGet(1_000)
                client.postResults(
                    discountedKey,
                    resultsBody("run-d2", resultRow(key, check, runner.now.get() - 100, "FAIL", blueprint = bp, identifier = name)),
                )
                assertEquals("COMPLIANT", machineRow().text("status"), "the discounted FAIL is ignored")
                assertEquals(JsonPrimitive(true), peopleRow()["discounted"])

                // Counting the key again restores its rows: the newer FAIL is now the head.
                assertEquals(
                    HttpStatusCode.OK,
                    admin.put("/api/v1/integration-clients/$discountedId/results-discount") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"discounted":false}""")
                    }.status,
                )
                assertEquals("NON_COMPLIANT", machineRow().text("status"))
                assertEquals(JsonNull, peopleRow()["discounted"])
                assertEquals(3, TestConformance.resultRows(key).size, "no row was ever deleted")
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
                listOf(discountedId, honestId, rulesId).forEach { TestIntegrationClients.service.revoke(it) }
            }
        }

    @Test
    fun `discounting a key asks again for the re-checks its PASS cleared, and leaves a record whose newest result is another key's`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-disc-restamp", UserRole.ADMIN)
            val client = jsonClient()
            val (discountedId, discountedKey, _) = mintScopedKey(IntegrationScope.REPORT, "ci-restamp-d-" + UUID.randomUUID())
            val (honestId, honestKey, _) = mintScopedKey(IntegrationScope.REPORT, "ci-restamp-h-" + UUID.randomUUID())
            val bp = unique("bp-cf-rs")
            val names = List(3) { unique("ent-cf-rs$it") }
            val check = unique("check")
            val key = uniqueRuleKey()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val ids = names.map { admin.postJson("/api/v1/entities", runnerEntity(bp, it)).body<EntityResponse>().id }
                val by = TestUsers.seed(uniqueEmail("cf-rs-by"), "pw")
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), by)
                runner.cycle(key)
                val records = ids.map { TestConformance.openRecordId(key, it) }
                val now = runner.now.get()
                records.forEach { TestConformance.setRecheck(it, now - 5_000) }

                // 0: an honest PASS from before the request (it clears nothing), then the soon-to-be-discounted key's, which does.
                // 1: only the honest key. 2: the soon-to-be-discounted key, then the honest one (the newest result is the honest key's).
                fun row(index: Int, at: Long) = resultRow(key, check, at, "PASS", blueprint = bp, identifier = names[index])
                client.postResults(honestKey, resultsBody("run-b", row(0, now - 6_000), row(1, now - 2_000), row(2, now - 1_000)))
                client.postResults(discountedKey, resultsBody("run-a", row(0, now - 3_000), row(2, now - 3_000)))
                suspend fun pending(index: Int) =
                    admin.get("/api/v1/entities/${ids[index]}/conformance").items().single()["recheckRequestedAt"]
                ids.indices.forEach { assertEquals(JsonNull, pending(it), "record $it: the PASS cleared the request") }
                assertEquals(emptyList(), client.getDue(honestKey, "?checkId=$check").items())

                assertEquals(HttpStatusCode.OK, admin.discount(discountedId, true).status)
                assertTrue(pending(0) != JsonNull, "the request key A's PASS cleared is pending again")
                assertEquals(JsonNull, pending(1), "a record whose newest result is the honest key's is not touched")
                assertEquals(JsonNull, pending(2), "nor one the honest key answered after the discounted one")
                val due = client.getDue(honestKey, "?checkId=$check").items()
                assertEquals(listOf(names[0]), due.map { it.getValue("entity").jsonObject.text("identifier") })
                assertEquals(listOf("RECHECK"), due.map { it.text("reason") })

                // Counting the key again restores the PASS to the head and withdraws exactly the request the discount made.
                assertEquals(HttpStatusCode.OK, admin.discount(discountedId, false).status)
                ids.indices.forEach { assertEquals(JsonNull, pending(it), "record $it: no request is left behind") }
                assertEquals(emptyList(), client.getDue(honestKey, "?checkId=$check").items())

                // A person's request made while the key is discounted is theirs: counting the key again keeps it.
                assertEquals(HttpStatusCode.OK, admin.discount(discountedId, true).status)
                TestConformance.setRecheck(records[0], runner.now.get() + 1_000)
                assertEquals(HttpStatusCode.OK, admin.discount(discountedId, false).status)
                assertTrue(pending(0) != JsonNull, "the person's request survives counting the key again")
                assertEquals(5, TestConformance.resultRows(key).size, "no row was ever deleted")
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
                listOf(discountedId, honestId).forEach { TestIntegrationClients.service.revoke(it) }
            }
        }

    @Test
    fun `a discounted key's NOT_APPLICABLE is ignored like a PASS, flagged for people, and its cleared re-check is asked for again`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-disc-na", UserRole.ADMIN)
            val client = jsonClient()
            val (discountedId, discountedKey, _) = mintScopedKey(IntegrationScope.REPORT, "ci-na-d-" + UUID.randomUUID())
            val (honestId, honestKey, _) = mintScopedKey(IntegrationScope.REPORT, "ci-na-h-" + UUID.randomUUID())
            val bp = unique("bp-cf-dna")
            val name = unique("ent-cf-dna")
            val check = unique("check")
            val key = uniqueRuleKey()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val id = admin.postJson("/api/v1/entities", runnerEntity(bp, name)).body<EntityResponse>().id
                val by = TestUsers.seed(uniqueEmail("cf-dna-by"), "pw")
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), by)
                runner.cycle(key)
                val record = TestConformance.openRecordId(key, id)
                val now = runner.now.get()
                TestConformance.setRecheck(record, now - 5_000)

                suspend fun peopleRow() = admin.get("/api/v1/conformance/rules/$key/records").items().single()
                suspend fun entityRow() = admin.get("/api/v1/entities/$id/conformance").items().single()
                suspend fun due() = client.getDue(honestKey, "?checkId=$check").items()

                // The key is still counted: its NOT_APPLICABLE is decisive, so it judges the record and answers the re-check request.
                val reported = client.postResults(
                    discountedKey,
                    resultsBody("run-na", resultRow(key, check, now - 1_000, "NOT_APPLICABLE", blueprint = bp, identifier = name)),
                )
                assertEquals(listOf("ACCEPTED"), reported.answers().map { it.statusOf() })
                assertEquals("NOT_APPLICABLE", peopleRow().text("status"))
                assertEquals(JsonNull, peopleRow()["discounted"])
                assertEquals(JsonNull, entityRow()["recheckRequestedAt"], "a counted NOT_APPLICABLE clears the request")
                assertEquals(emptyList(), due())

                // Discounting the key: the result stops counting (UNKNOWN or ADOPTING, due again), people are told, and the request it
                // had answered is pending again.
                assertEquals(HttpStatusCode.OK, admin.discount(discountedId, true).status)
                assertTrue(peopleRow().text("status") in setOf("UNKNOWN", "ADOPTING"), peopleRow().toString())
                assertEquals(JsonNull, peopleRow()["latest"], "the discounted result is no head")
                assertEquals(JsonPrimitive(true), peopleRow()["discounted"])
                assertEquals(JsonPrimitive(true), entityRow()["discounted"])
                assertTrue(entityRow().getValue("recheckRequestedAt") != JsonNull, "the re-check it cleared is asked for again")
                val again = due()
                assertEquals(listOf(name), again.map { it.getValue("entity").jsonObject.text("identifier") }, "the record is due again")
                assertTrue(again.single().text("reason") in setOf("UNKNOWN", "ADOPTING"), again.toString())

                // Counting the key again restores the result and withdraws the request the discount made.
                assertEquals(HttpStatusCode.OK, admin.discount(discountedId, false).status)
                assertEquals("NOT_APPLICABLE", peopleRow().text("status"))
                assertEquals(JsonNull, peopleRow()["discounted"])
                assertEquals(JsonNull, entityRow()["recheckRequestedAt"])
                assertEquals(emptyList(), due())
                assertEquals(1, TestConformance.resultRows(key).size, "no row was ever deleted")
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
                listOf(discountedId, honestId).forEach { TestIntegrationClients.service.revoke(it) }
            }
        }

    @Test
    fun `revoking a report key and then discounting it works over the real routes, the status and the due work follow`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-disc-revoke", UserRole.ADMIN)
        val client = jsonClient()
        val (discountedId, discountedKey, _) = mintScopedKey(IntegrationScope.REPORT, "ci-revoke-d-" + UUID.randomUUID())
        val (honestId, honestKey, _) = mintScopedKey(IntegrationScope.REPORT, "ci-revoke-h-" + UUID.randomUUID())
        val bp = unique("bp-cf-rv")
        val name = unique("ent-cf-rv")
        val check = unique("check")
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val id = admin.postJson("/api/v1/entities", runnerEntity(bp, name)).body<EntityResponse>().id
            val by = TestUsers.seed(uniqueEmail("cf-rv-by"), "pw")
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), by)
            runner.cycle(key)
            val now = runner.now.get()
            val reported = client.postResults(
                discountedKey,
                resultsBody("run-rv", resultRow(key, check, now - 1_000, "PASS", blueprint = bp, identifier = name)),
            )
            assertEquals(listOf("ACCEPTED"), reported.answers().map { it.statusOf() })
            suspend fun status() = admin.get("/api/v1/entities/$id/conformance").items().single().text("status")
            assertEquals("COMPLIANT", status())
            assertEquals(emptyList(), client.getDue(honestKey, "?checkId=$check").items())

            assertEquals(HttpStatusCode.NoContent, admin.post("/api/v1/integration-clients/$discountedId/revoke").status)
            assertEquals(HttpStatusCode.Unauthorized, client.postResults(discountedKey, resultsBody("run-rv2")).status, "the key is gone")
            assertEquals(HttpStatusCode.OK, admin.discount(discountedId, true).status, "a revoked key may still be discounted")

            assertTrue(status() != "COMPLIANT", "the discounted PASS no longer counts")
            val due = client.getDue(honestKey, "?checkId=$check").items()
            assertEquals(listOf(name), due.map { it.getValue("entity").jsonObject.text("identifier") })
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            listOf(discountedId, honestId).forEach { TestIntegrationClients.service.revoke(it) }
        }
    }

    @Test
    fun `the summary and the violations facts read the plain head, so a discounted result is ignored by both`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-disc-facts", UserRole.ADMIN)
        val (discountedId, _, discountedUser) = mintDiscountedKey()
        val bp = unique("bp-cf-fx")
        val names = List(2) { unique("ent-cf-fx$it") }
        val check = unique("check")
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val ids = names.map { admin.postJson("/api/v1/entities", runnerEntity(bp, it)).body<EntityResponse>().id }
            val by = TestUsers.seed(uniqueEmail("cf-fx-by"), "pw")
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), by)
            runner.cycle(key)
            val now = runner.now.get()
            val hour = 3_600_000L
            val records = ids.map { TestConformance.openRecordId(key, it) }
            // 0: an honest PASS, then a NEWER discounted FAIL. 1: only a discounted FAIL.
            TestConformance.runnerResult(records[0], by, "PASS", now - 2 * hour, check)
            TestConformance.runnerResult(records[0], discountedUser, "FAIL", now - hour, check)
            TestConformance.runnerResult(records[1], discountedUser, "FAIL", now - hour, check)

            val byStatus = admin.get("/api/v1/conformance/rules/$key/summary").jsonObject().getValue("byStatus").jsonObject
            assertEquals(1, byStatus.getValue("COMPLIANT").jsonPrimitive.content.toInt(), "the honest PASS is the head: $byStatus")
            val violating = byStatus["NON_COMPLIANT"]?.jsonPrimitive?.content?.toInt() ?: 0
            assertEquals(0, violating, "the discounted FAIL counts nowhere: $byStatus")
            assertEquals(emptySet(), admin.shown("MATCH (s:`$bp`) WHERE '$key' IN s.#violations RETURN s"))
            assertEquals(names.toSet(), admin.shown("MATCH (s:`$bp`) WHERE '$key' IN s.#rules RETURN s"))

            // Counting the key again makes both FAILs real: the summary and the facts follow.
            assertEquals(HttpStatusCode.OK, admin.discount(discountedId, false).status)
            assertEquals(2, admin.get("/api/v1/conformance/rules/$key/summary").jsonObject().getValue("byStatus").jsonObject
                .getValue("NON_COMPLIANT").jsonPrimitive.content.toInt())
            assertEquals(names.toSet(), admin.shown("MATCH (s:`$bp`) WHERE '$key' IN s.#violations RETURN s"))
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(discountedId)
        }
    }
}
