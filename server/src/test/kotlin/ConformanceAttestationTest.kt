package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.conformance.ConformanceOverrides
import ch.nokillswit.conformance.ConformanceOverridesKey
import ch.nokillswit.conformance.ConformanceReconcilerKey
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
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
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The attestation write and its history read (2.40.0, section 6.10) over the real routes: the refusal ladder in its order, the stored
 * row and the reporter's name snapshot, the audit event without the note or the URL, the history's paging and sort, the disabled
 * `404`s, and the in-process S3 loop (UNKNOWN, attest PASS, COMPLIANT, a clock past the due day, STALE, attest FAIL, NON_COMPLIANT).
 */
class ConformanceAttestationTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private lateinit var app: Application
    private val now = AtomicLong(at("2026-12-01T12:00:00Z"))

    private fun at(instant: String): Long = Instant.parse(instant).toEpochMilli()

    private suspend fun ApplicationTestBuilder.enabledApp() {
        // A high per-user ceiling: these tests post far more than the shipped 30 a minute (the rate-limit test owns the limit).
        configureApp(
            "integration.enabled" to "true",
            "conformance.enabled" to "true",
            "conformance.attestationsPerMinute" to "600",
        )
        application {
            app = this
            attributes.put(ConformanceOverridesKey, ConformanceOverrides(clock = now::get, firstCycleDelayMillis = 3_600_000L))
        }
        startApplication()
        TestRefTargets.ensure()
    }

    private fun blueprint(id: String) = BlueprintRequest(
        identifier = id,
        title = "T",
        schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "string"))),
        ownership = OwnershipDefinition(type = "Direct"),
    )

    private fun entity(bp: String, id: String) = EntityRequest(
        blueprint = bp,
        identifier = id,
        title = "Title $id",
        properties = buildJsonObject { put("tier", "x") },
    )

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun payload(verdict: String = "PASS", note: String? = "Reviewed by hand", evidenceUrl: String? = null): String =
        buildJsonObject {
            put("verdict", verdict)
            if (note != null) put("note", note)
            if (evidenceUrl != null) put("evidenceUrl", evidenceUrl)
        }.toString()

    private suspend fun HttpClient.attest(entityId: Any, key: String, json: String = payload()): HttpResponse =
        post("/api/v1/entities/$entityId/conformance/$key/attestations") {
            contentType(ContentType.Application.Json)
            setBody(json)
        }

    private suspend fun HttpClient.history(entityId: Any, key: String, query: String = ""): HttpResponse =
        get("/api/v1/entities/$entityId/conformance/$key/attestations$query")

    private suspend fun problemOf(response: HttpResponse): ProblemDetail = response.body()

    private fun JsonObject.ids(): List<Long> = getValue("items").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.long }

    private suspend fun pusher(): UInt = TestUsers.seed(uniqueEmail("cf-att-by"), "pw")

    private suspend fun cycle(key: String) = app.attributes[ConformanceReconcilerKey].runCycle(setOf(key))

    @Test
    fun `the refusal ladder answers 401, 400, 404 and 409 in that order and stores nothing`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-att-ladder", UserRole.ADMIN)
        val user = seededClient("cf-att-ladder-u", UserRole.USER)
        val bp = unique("bp-cf-lad")
        val otherBp = unique("bp-cf-lad2")
        val inScope = unique("ent-cf-in")
        val outside = unique("ent-cf-out")
        val doomed = unique("ent-cf-doomed")
        val manualKey = uniqueRuleKey()
        val automatedKey = uniqueRuleKey()
        val withdrawnKey = uniqueRuleKey()
        val neverPushed = uniqueRuleKey()
        val service = TestConformance.service()
        val by = pusher()
        try {
            admin.postJson("/api/v1/blueprints", blueprint(bp))
            admin.postJson("/api/v1/blueprints", blueprint(otherBp))
            val inId = admin.postJson("/api/v1/entities", entity(bp, inScope)).body<EntityResponse>().id
            val outId = admin.postJson("/api/v1/entities", entity(otherBp, outside)).body<EntityResponse>().id
            val doomedId = admin.postJson("/api/v1/entities", entity(bp, doomed)).body<EntityResponse>().id
            val query = "MATCH (s:`$bp`) RETURN s"
            service.pushRule(manualKey, conformanceRule(manualKey, query = query, manualCadence = 30), by)
            service.pushRule(automatedKey, conformanceRule(automatedKey, query = query), by)
            service.pushRule(withdrawnKey, conformanceRule(withdrawnKey, query = query, manualCadence = 30), by)
            cycle(manualKey)
            cycle(automatedKey)
            cycle(withdrawnKey)
            service.pushRule(withdrawnKey, conformanceRule(withdrawnKey, 2, query = query, manualCadence = 30, status = "WITHDRAWN"), by)
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entities/$doomedId").status)

            // 401: signed out, whatever the path or body.
            assertEquals(HttpStatusCode.Unauthorized, jsonClient().attest(inId, manualKey).status)

            // 400 wins over every 404/409: the path key, then the body, even for an unknown entity or rule.
            listOf("ADR-1", "adr-0042", "ADR-12ab", "X" + manualKey).forEach {
                assertEquals(HttpStatusCode.BadRequest, user.attest(inId, it).status, it)
                assertEquals(HttpStatusCode.BadRequest, user.attest(2_000_000_000, it).status, it)
            }
            val badBodies = mapOf(
                "ERROR verdict" to payload("ERROR"),
                "NOT_APPLICABLE verdict" to payload("NOT_APPLICABLE"),
                "lowercase verdict" to payload("pass"),
                "missing note" to payload(note = null),
                "blank note" to payload(note = "   "),
                "note over 2000" to payload(note = "a".repeat(2001)),
                "control character" to payload(note = "bell\u0007"),
                "http evidence" to payload(evidenceUrl = "http://ci.example.com/1"),
                "evidence with credentials" to payload(evidenceUrl = "https://u:p@ci.example.com/1"),
                "blank evidence" to payload(evidenceUrl = ""),
                "unknown member" to """{"verdict":"PASS","note":"n","checkedAt":1}""",
                "malformed JSON" to "{",
            )
            badBodies.forEach { (label, json) ->
                assertEquals(HttpStatusCode.BadRequest, user.attest(inId, manualKey, json).status, label)
                assertEquals(HttpStatusCode.BadRequest, user.attest(2_000_000_000, neverPushed, json).status, "$label (unknown ids)")
            }

            // 404: the entity first (unknown, then soft-deleted), then the rule.
            val unknownEntity = user.attest(2_000_000_000, neverPushed)
            assertEquals(HttpStatusCode.NotFound, unknownEntity.status)
            assertEquals("Entity not found", problemOf(unknownEntity).detail)
            assertEquals("Entity not found", problemOf(user.attest(doomedId, manualKey)).detail)
            assertEquals(HttpStatusCode.NotFound, user.attest(doomedId, manualKey).status)
            val unknownRule = user.attest(inId, neverPushed)
            assertEquals(HttpStatusCode.NotFound, unknownRule.status)
            assertEquals("Rule not found", problemOf(unknownRule).detail)

            // 409: a rule that is not ACTIVE, an entity outside the scope, a rule that is AUTOMATED.
            val withdrawn = user.attest(inId, withdrawnKey)
            assertEquals(HttpStatusCode.Conflict, withdrawn.status)
            assertEquals("The rule is not active", problemOf(withdrawn).detail)
            val outOfScope = user.attest(outId, manualKey)
            assertEquals(HttpStatusCode.Conflict, outOfScope.status)
            assertEquals("The entity is not in the rule's scope", problemOf(outOfScope).detail)
            assertEquals(HttpStatusCode.Conflict, user.attest(inId, automatedKey).status)
            assertTrue("manual" in problemOf(user.attest(inId, automatedKey)).detail.orEmpty())
            // "Not in scope" is decided before the mode: an out-of-scope entity on an AUTOMATED rule is told about the scope.
            assertEquals("The entity is not in the rule's scope", problemOf(user.attest(outId, automatedKey)).detail)
            // A rule that is not ACTIVE is decided before the scope.
            assertEquals("The rule is not active", problemOf(user.attest(outId, withdrawnKey)).detail)

            // Not one refusal stored a row.
            listOf(manualKey, automatedKey, withdrawnKey).forEach { assertEquals(emptyList(), TestConformance.resultRows(it), it) }

            // The same request, valid and in scope, now succeeds: the refusals were the request's, not the rule's.
            assertEquals(HttpStatusCode.Created, user.attest(inId, manualKey).status)
            assertEquals(1, TestConformance.resultRows(manualKey).size)
        } finally {
            TestConformance.purge(manualKey, automatedKey, withdrawnKey)
            TestEntities.remove(inScope, outside, doomed)
            TestBlueprints.remove(bp, otherBp)
        }
    }

    @Test
    fun `an attestation stores its row with the reporter's name snapshot, answers 201 with Location, and audits without secrets`() =
        testApplication {
            enabledApp()
            val admin = seededClient("cf-att-ok", UserRole.ADMIN)
            val email = uniqueEmail("cf-att-rae")
            val reporterId = TestUsers.seed(email, "pw", name = "Reviewer Rae", role = UserRole.USER)
            val reviewer = authedClient(email, "pw")
            val bp = unique("bp-cf-ok")
            val name = unique("ent-cf-ok")
            val key = uniqueRuleKey()
            try {
                admin.postJson("/api/v1/blueprints", blueprint(bp))
                val id = admin.postJson("/api/v1/entities", entity(bp, name)).body<EntityResponse>().id
                val query = "MATCH (s:`$bp`) RETURN s"
                TestConformance.service().pushRule(key, conformanceRule(key, query = query, manualCadence = 30), pusher())
                cycle(key)
                val secretNote = "secret-note-text\nsecond line"
                val secretUrl = "https://evidence.example.com/secret-path-9f3a"

                withAuditCapture { capture ->
                    val withEvidence = reviewer.attest(id, key, payload("FAIL", secretNote, secretUrl))
                    assertEquals(HttpStatusCode.Created, withEvidence.status)
                    val location = withEvidence.headers[HttpHeaders.Location].orEmpty()
                    assertTrue(location.endsWith("/api/v1/entities/$id/conformance/$key/attestations"), location)
                    val created = withEvidence.json()
                    assertEquals(
                        setOf("id", "verdict", "checkedAt", "note", "evidenceUrl", "reporter", "recordClosedAt", "entityDeleted"),
                        created.keys,
                    )
                    assertEquals(JsonNull, created["recordClosedAt"])
                    assertEquals(JsonPrimitive(false), created["entityDeleted"])
                    assertEquals(JsonPrimitive("FAIL"), created["verdict"])
                    assertEquals(JsonPrimitive(now.get()), created["checkedAt"])
                    assertEquals(JsonPrimitive(secretNote), created["note"])
                    assertEquals(JsonPrimitive(secretUrl), created["evidenceUrl"])
                    assertEquals(JsonPrimitive("Reviewer Rae"), created["reporter"])

                    val bare = reviewer.attest(id, key, payload("PASS", "  second  ")).json()
                    assertEquals(JsonNull, bare["evidenceUrl"])
                    assertEquals(JsonPrimitive("second"), bare["note"], "the note is stored trimmed")

                    // The audit trail: who, what, which row, whether evidence came with it — never the note or the URL.
                    val events = capture.events.filter { it.message == "conformance.attested" }
                    assertEquals(2, events.size)
                    val first = events.first()
                    assertTrue(first.hasKeyValue("byUserId", reporterId.toLong()))
                    assertTrue(first.hasKeyValue("key", key))
                    assertTrue(first.hasKeyValue("entityId", id.toLong()))
                    assertTrue(first.hasKeyValue("attestationId", created.getValue("id").jsonPrimitive.long))
                    assertTrue(first.hasKeyValue("verdict", "FAIL"))
                    assertTrue(first.hasKeyValue("evidence", true))
                    assertTrue(events.last().hasKeyValue("evidence", false))
                    assertEquals(
                        setOf("byUserId", "key", "entityId", "attestationId", "verdict", "evidence"),
                        first.keyValuePairs.map { it.key }.toSet(),
                    )
                    assertTrue(
                        capture.events.none { event ->
                            "secret-note-text" in event.formattedMessage ||
                                event.keyValuePairs.orEmpty().any { pair ->
                                    listOf("secret-note-text", "secret-path").any { it in pair.value.toString() }
                                }
                        },
                        "neither the note nor the evidence URL may reach the audit trail",
                    )
                }

                val rows = TestConformance.resultRows(key)
                assertEquals(2, rows.size)
                val stored = rows.first()
                assertEquals("ATTESTATION", stored.source)
                assertEquals("FAIL", stored.verdict)
                assertEquals(now.get(), stored.checkedAt)
                assertEquals(now.get(), stored.createdAt)
                assertEquals(secretNote, stored.note)
                assertEquals(secretUrl, stored.evidenceUrl)
                assertEquals(reporterId, stored.reporterId)
                assertEquals("Reviewer Rae", stored.reporterName)

                // The name is a snapshot: a later rename never rewrites who attested.
                suspendTransaction(sharedDatabaseForTests()) {
                    UserService.Users.update({ UserService.Users.id eq reporterId }) { it[UserService.Users.name] = "Renamed Person" }
                }
                val listed = reviewer.history(id, key).json().getValue("items").jsonArray.map { it.jsonObject }
                assertEquals(setOf(JsonPrimitive("Reviewer Rae")), listed.map { it["reporter"] }.toSet())
                assertEquals(JsonPrimitive("Reviewer Rae"), reviewer.get("/api/v1/entities/$id/conformance").json()
                    .getValue("items").jsonArray.single().jsonObject.getValue("latest").jsonObject["reporter"])
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `the history pages and sorts in SQL, lists no runner row and refuses like the write`() = testApplication {
        enabledApp()
        val admin = seededClient("cf-att-hist", UserRole.ADMIN)
        val bp = unique("bp-cf-hist")
        val otherBp = unique("bp-cf-hist2")
        val name = unique("ent-cf-hist")
        val outside = unique("ent-cf-histout")
        val key = uniqueRuleKey()
        val automatedKey = uniqueRuleKey()
        val withdrawnKey = uniqueRuleKey()
        val service = TestConformance.service()
        val by = pusher()
        try {
            admin.postJson("/api/v1/blueprints", blueprint(bp))
            admin.postJson("/api/v1/blueprints", blueprint(otherBp))
            val id = admin.postJson("/api/v1/entities", entity(bp, name)).body<EntityResponse>().id
            val outId = admin.postJson("/api/v1/entities", entity(otherBp, outside)).body<EntityResponse>().id
            val query = "MATCH (s:`$bp`) RETURN s"
            service.pushRule(key, conformanceRule(key, query = query, manualCadence = 30), by)
            service.pushRule(automatedKey, conformanceRule(automatedKey, query = query), by)
            service.pushRule(withdrawnKey, conformanceRule(withdrawnKey, query = query, manualCadence = 30), by)
            cycle(key)
            cycle(automatedKey)
            cycle(withdrawnKey)
            service.pushRule(withdrawnKey, conformanceRule(withdrawnKey, 2, query = query, manualCadence = 30, status = "WITHDRAWN"), by)

            // Nothing attested yet: an empty page, not a 404.
            val empty = admin.history(id, key)
            assertEquals(HttpStatusCode.OK, empty.status)
            assertEquals(0, empty.json().getValue("total").jsonPrimitive.int)
            assertEquals(emptyList(), empty.json().getValue("items").jsonArray.toList())

            // a1 @ t1, a2 @ t2, a3 and a4 in the SAME millisecond @ t3; a newer RUNNER row is not an attestation.
            val ids = mutableListOf<Long>()
            for (instant in listOf("2026-12-02T10:00:00Z", "2026-12-03T10:00:00Z", "2026-12-04T10:00:00Z", "2026-12-04T10:00:00Z")) {
                now.set(at(instant))
                val response = admin.attest(id, key, payload(if (ids.size % 2 == 0) "PASS" else "FAIL", "note ${ids.size}"))
                assertEquals(HttpStatusCode.Created, response.status)
                ids += response.json().getValue("id").jsonPrimitive.long
            }
            val (a1, a2, a3) = ids
            val a4 = ids[3]
            TestConformance.result(TestConformance.openRecordId(key, id), by, "PASS", at("2026-12-05T10:00:00Z"), source = "RUNNER")

            val newestFirst = admin.history(id, key).json()
            assertEquals(listOf(a4, a3, a2, a1), newestFirst.ids(), "default -checkedAt,-id: the same-millisecond tie breaks on the id")
            assertEquals(4, newestFirst.getValue("total").jsonPrimitive.int)
            val first = newestFirst.getValue("items").jsonArray.first().jsonObject
            assertEquals(
                setOf("id", "verdict", "checkedAt", "note", "evidenceUrl", "reporter", "recordClosedAt", "entityDeleted"),
                first.keys,
            )
            assertEquals(JsonNull, first["recordClosedAt"])
            assertEquals(JsonPrimitive(false), first["entityDeleted"])
            assertEquals(JsonPrimitive("note 3"), first["note"])
            assertEquals(listOf(a1, a2, a3, a4), admin.history(id, key, "?sort=checkedAt").json().ids())
            assertEquals(listOf(a1, a2, a3, a4), admin.history(id, key, "?sort=id").json().ids())
            assertEquals(listOf(a4, a3, a2, a1), admin.history(id, key, "?sort=-id").json().ids())
            val page2 = admin.history(id, key, "?pageSize=2&page=2").json()
            assertEquals(listOf(a2, a1), page2.ids())
            assertEquals(4, page2.getValue("total").jsonPrimitive.int)
            assertEquals(2, page2.getValue("page").jsonPrimitive.int)
            assertEquals(emptyList(), admin.history(id, key, "?pageSize=2&page=3").json().ids())
            listOf("?sort=note", "?sort=reporter", "?page=0", "?pageSize=101", "?pageSize=0").forEach {
                assertEquals(HttpStatusCode.BadRequest, admin.history(id, key, it).status, it)
            }

            // No record holds an attestation -> an empty page: an entity out of scope, a rule that is not ACTIVE, an AUTOMATED rule.
            assertEquals(0, admin.history(outId, key).json().getValue("total").jsonPrimitive.int)
            assertEquals(0, admin.history(id, withdrawnKey).json().getValue("total").jsonPrimitive.int)
            assertEquals(0, admin.history(id, automatedKey).json().getValue("total").jsonPrimitive.int)

            // 404: an unknown entity, then a rule that was never pushed; 400 for a malformed key.
            assertEquals("Entity not found", problemOf(admin.history(2_000_000_000, key)).detail)
            assertEquals("Rule not found", problemOf(admin.history(id, uniqueRuleKey())).detail)
            assertEquals(HttpStatusCode.BadRequest, admin.history(id, "ADR-1").status)
            assertEquals(HttpStatusCode.Unauthorized, jsonClient().history(id, key).status)

            // The entity leaves the scope and re-enters: a NEW record, and the history (2.46.0) reads both: the closed record's rows carry
            // `recordClosedAt`, the new open record's do not.
            TestConformance.closeRecord(key, id, leftAt = now.get())
            assertEquals(4, admin.history(id, key).json().getValue("total").jsonPrimitive.int)
            TestConformance.openRecord(key, id, enteredAt = now.get())
            assertEquals(4, admin.history(id, key).json().getValue("total").jsonPrimitive.int)
            assertEquals(5, TestConformance.resultRows(key).size, "closed record's rows are kept")
            val again = admin.attest(id, key)
            assertEquals(HttpStatusCode.Created, again.status)
            val afterReentry = admin.history(id, key).json()
            assertEquals(listOf(again.json().getValue("id").jsonPrimitive.long, a4, a3, a2, a1), afterReentry.ids())
            assertEquals(
                listOf(JsonNull, JsonPrimitive(now.get()), JsonPrimitive(now.get()), JsonPrimitive(now.get()), JsonPrimitive(now.get())),
                afterReentry.getValue("items").jsonArray.map { it.jsonObject.getValue("recordClosedAt") },
            )
        } finally {
            TestConformance.purge(key, automatedKey, withdrawnKey)
            TestEntities.remove(name, outside)
            TestBlueprints.remove(bp, otherBp)
        }
    }

    @Test
    fun `while conformance is disabled both operations are a typed 404 before any body or path check`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cf-att-off", UserRole.USER)
        val path = "/api/v1/entities/1/conformance/${uniqueRuleKey()}/attestations"
        val read = client.get(path)
        assertEquals(HttpStatusCode.NotFound, read.status)
        assertEquals("Conformance is not enabled", read.body<ProblemDetail>().detail)
        val write = client.attest(1, uniqueRuleKey(), payload())
        assertEquals(HttpStatusCode.NotFound, write.status)
        assertEquals("Conformance is not enabled", write.body<ProblemDetail>().detail)
        // Even a malformed key and a malformed body answer the disabled 404: it is the first verdict after the 401.
        assertEquals("Conformance is not enabled", client.attest(1, "ADR-1", "{").body<ProblemDetail>().detail)
        val malformedRead = client.get("/api/v1/entities/1/conformance/ADR-1/attestations")
        assertEquals("Conformance is not enabled", malformedRead.body<ProblemDetail>().detail)
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().attest(1, uniqueRuleKey()).status)
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().get(path).status)
    }

    @Test
    fun `S3 in process - UNKNOWN, attest PASS, COMPLIANT, a day past due STALE, attest FAIL, NON_COMPLIANT, all through the real routes`() =
        testApplication {
            enabledApp()
            val admin = seededClient("cf-att-s3", UserRole.ADMIN)
            val reader = seededClient("cf-att-s3-rd", UserRole.USER)
            val bp = unique("bp-cf-s3")
            val name = unique("ent-cf-s3")
            val key = uniqueRuleKey()
            try {
                admin.postJson("/api/v1/blueprints", blueprint(bp))
                val id = admin.postJson("/api/v1/entities", entity(bp, name)).body<EntityResponse>().id
                val query = "MATCH (s:`$bp`) RETURN s"
                TestConformance.service().pushRule(key, conformanceRule(key, query = query, manualCadence = 30), pusher())
                cycle(key)

                suspend fun entityRow(): JsonObject =
                    reader.get("/api/v1/entities/$id/conformance").json().getValue("items").jsonArray.single().jsonObject
                suspend fun summary(): JsonObject =
                    reader.get("/api/v1/conformance/rules/$key/summary").json().getValue("byStatus").jsonObject
                suspend fun recordRow(): JsonObject =
                    reader.get("/api/v1/conformance/rules/$key/records").json().getValue("items").jsonArray.single().jsonObject

                // Entered 2026-12-01: UNKNOWN, first review due 30 days later.
                assertEquals(JsonPrimitive("UNKNOWN"), entityRow()["status"])
                assertEquals(JsonPrimitive("2026-12-31"), entityRow()["dueOn"])
                assertEquals(JsonNull, entityRow()["latest"])

                // A PASS on 2026-12-06 restarts the clock from that UTC day: COMPLIANT until 2027-01-05.
                now.set(at("2026-12-06T09:00:00Z"))
                val pass = admin.attest(id, key, payload("PASS", "Walked through the checklist", "https://wiki.example.com/reviews/1"))
                assertEquals(HttpStatusCode.Created, pass.status)
                assertEquals(JsonPrimitive("COMPLIANT"), entityRow()["status"])
                assertEquals(JsonPrimitive("2027-01-05"), entityRow()["dueOn"])
                assertEquals(1, summary().getValue("COMPLIANT").jsonPrimitive.int)
                val latest = entityRow().getValue("latest").jsonObject
                assertEquals(JsonPrimitive("PASS"), latest["verdict"])
                assertEquals(JsonPrimitive("https://wiki.example.com/reviews/1"), latest["evidenceUrl"])
                assertEquals(JsonPrimitive("COMPLIANT"), recordRow()["status"])

                // The due day is still on time; at 00:00 UTC the day after, the review is overdue.
                now.set(at("2027-01-05T23:59:59Z"))
                assertEquals(JsonPrimitive("COMPLIANT"), entityRow()["status"])
                now.set(at("2027-01-06T00:00:00Z"))
                assertEquals(JsonPrimitive("STALE"), entityRow()["status"])
                assertEquals(JsonPrimitive("STALE"), recordRow()["status"])
                assertEquals(1, summary().getValue("STALE").jsonPrimitive.int)
                assertEquals(0, summary().getValue("COMPLIANT").jsonPrimitive.int)

                // A FAIL is the new newest result: NON_COMPLIANT, due again 30 days from that day.
                val fail = admin.attest(id, key, payload("FAIL", "Two of five checklist items missing"))
                assertEquals(HttpStatusCode.Created, fail.status)
                assertEquals(JsonPrimitive("NON_COMPLIANT"), entityRow()["status"])
                assertEquals(JsonPrimitive("2027-02-05"), entityRow()["dueOn"])
                assertEquals(JsonPrimitive("FAIL"), entityRow().getValue("latest").jsonObject["verdict"])
                assertEquals(1, summary().getValue("NON_COMPLIANT").jsonPrimitive.int)
                assertEquals(JsonPrimitive("NON_COMPLIANT"), recordRow()["status"])

                // The history keeps both, newest first.
                val history = admin.history(id, key).json().getValue("items").jsonArray.map { it.jsonObject.getValue("verdict") }
                assertEquals(listOf(JsonPrimitive("FAIL"), JsonPrimitive("PASS")), history)

                // Re-attesting PASS the same day recovers; the rule amended to AUTOMATED refuses further attestations.
                assertEquals(HttpStatusCode.Created, admin.attest(id, key).status)
                assertEquals(JsonPrimitive("COMPLIANT"), entityRow()["status"])
                TestConformance.service().pushRule(key, conformanceRule(key, 2, query = query), pusher())
                assertEquals(HttpStatusCode.Conflict, admin.attest(id, key).status)
                // The open record's attestations are KEPT and listed whatever the rule's mode now is (they count again if it returns).
                assertEquals(3, admin.history(id, key).json().getValue("total").jsonPrimitive.int)
                assertEquals(
                    listOf(JsonPrimitive("PASS"), JsonPrimitive("FAIL"), JsonPrimitive("PASS")),
                    admin.history(id, key).json().getValue("items").jsonArray.map { it.jsonObject.getValue("verdict") },
                )
                assertEquals(null, TestConformance.cadenceDays(key), "the amendment cleared the stored cadence")
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `a path 400 beats a body 400, and a bad body is never told apart by the entity`() = testApplication {
        enabledApp()
        val user = seededClient("cf-att-order", UserRole.USER)
        val badKey = user.attest(2_000_000_000, "ADR-1", payload("ERROR"))
        assertEquals(HttpStatusCode.BadRequest, badKey.status)
        assertTrue("path key" in problemOf(badKey).detail.orEmpty(), problemOf(badKey).detail)
        val badBody = user.attest(2_000_000_000, uniqueRuleKey(), payload("ERROR"))
        assertEquals(HttpStatusCode.BadRequest, badBody.status)
        assertTrue("verdict" in problemOf(badBody).detail.orEmpty())
    }

    @Test
    fun `an integration key of any scope and a refresh token are 401 on both operations`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("cf-att-keyowner"), "pw")
        val email = uniqueEmail("cf-att-refresh")
        TestUsers.seed(email, "pw")
        val session = jsonClient().login(email, "pw").body<ch.nokillswit.auth.LoginResponse>()
        val keys = ch.nokillswit.integration.IntegrationScope.entries.map {
            TestIntegrationClients.service.create(
                "cf-att-${it.name.lowercase()}-${UUID.randomUUID()}",
                owner,
                it,
                listOf("cf-att-check").takeIf { _ -> it == ch.nokillswit.integration.IntegrationScope.REPORT },
            )
        }
        try {
            val credentials = keys.map { it.apiKey } + session.refreshToken
            val path = "/api/v1/entities/1/conformance/${uniqueRuleKey()}/attestations"
            credentials.forEach { credential ->
                val read = jsonClient().get(path) { header(HttpHeaders.Authorization, "Bearer $credential") }
                assertEquals(HttpStatusCode.Unauthorized, read.status)
                val write = jsonClient().post(path) {
                    header(HttpHeaders.Authorization, "Bearer $credential")
                    contentType(ContentType.Application.Json)
                    setBody(payload())
                }
                assertEquals(HttpStatusCode.Unauthorized, write.status)
            }
        } finally {
            keys.forEach { TestIntegrationClients.service.revoke(it.id) }
        }
    }

    @Test
    fun `a malformed id is a 400 even signed out, and an oversized or non-JSON body is refused before any lookup`() = testApplication {
        enabledApp()
        val user = seededClient("cf-att-body", UserRole.USER)
        val key = uniqueRuleKey()
        // The resource decode and the negative-id interceptor run before authentication: a bad {id} is a 400 for everyone.
        listOf("abc", "-1", "99999999999", "1.5").forEach {
            assertEquals(HttpStatusCode.BadRequest, jsonClient().attest(it, key).status, it)
            assertEquals(HttpStatusCode.BadRequest, jsonClient().history(it, key).status, it)
            assertEquals(HttpStatusCode.BadRequest, user.attest(it, key).status, it)
        }
        // The body is read through the integration routes' 64 KiB streaming cap: a JSON body bigger than that is a 413 (a wrong content
        // type is refused first, as a 400).
        val huge = user.attest(2_000_000_000, key, payload(note = "a".repeat(70 * 1024)))
        assertEquals(HttpStatusCode.PayloadTooLarge, huge.status)
        val justUnder = user.attest(2_000_000_000, key, payload(note = "a".repeat(2001)))
        assertEquals(HttpStatusCode.BadRequest, justUnder.status, "a 2001-character note is the validator's 400, not the cap's")
        val notJson = user.post("/api/v1/entities/2000000000/conformance/$key/attestations") {
            contentType(ContentType.Text.Plain)
            setBody(payload())
        }
        assertEquals(HttpStatusCode.BadRequest, notJson.status)
    }
}
