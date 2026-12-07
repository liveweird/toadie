package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.conformance.ResultDetail
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.integration.IntegrationScope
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `POST /integration/conformance/v1/results` (6.9) over the real route with the feature clock pinned: one case per row status by
 * identity and by repository, the precedence, the retry key (reporter, run id, record), in-batch duplicates, the stored row, the
 * re-check flag, the audit event, the request-level `400`s, the size and deadline limits and the per-key row budget. Entities carry a
 * REAL `repository` property (a raw index row would be wiped by any reconciler cycle).
 */
class ConformanceReportTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun pusher(): UInt = TestUsers.seed(uniqueEmail("cf-rep-by"), "pw")

    private suspend fun HttpClient.create(bp: String, id: String, repository: String? = null): UInt =
        postJson("/api/v1/entities", runnerEntity(bp, id, repository)).body<EntityResponse>().id

    private fun List<JsonObject>.statuses() = map { it.statusOf() }

    private suspend fun HttpClient.records(rulesKey: String, rule: String): List<JsonObject> =
        get("/integration/conformance/v1/rules/$rule/records?pageSize=100") {
            header(HttpHeaders.Authorization, "Bearer $rulesKey")
        }.jsonObject().getValue("items").jsonArray.map { it.jsonObject }

    /** A result row naming its entity by `{"id": n}` (the id member is raw JSON, so [id] may be any element). */
    private fun rowById(rule: String, checkId: String, at: Long, id: JsonElement, verdict: String = "PASS") = JsonObject(
        mapOf(
            "rule" to JsonPrimitive(rule),
            "checkId" to JsonPrimitive(checkId),
            "entity" to JsonObject(mapOf("id" to id)),
            "verdict" to JsonPrimitive(verdict),
            "checkedAt" to JsonPrimitive(at),
        ),
    )

    @Test
    fun `every row status is answered by identity and by repository with its sentence and its resolved entity`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-rep-admin", UserRole.ADMIN)
        val client = jsonClient()
        val (reportId, reportKey, clientName) = mintScopedKey(IntegrationScope.REPORT)
        val bp = unique("bp-cf-rep")
        val outBp = unique("bp-cf-repout")
        val check = unique("check")
        val key = uniqueRuleKey()
        val manualKey = uniqueRuleKey()
        val withdrawnKey = uniqueRuleKey()
        val neverKey = uniqueRuleKey()
        val repoA2 = uniqueRepository()
        val repoOut = uniqueRepository()
        val repoTwin = uniqueRepository()
        val names = listOf("a1", "a2", "out", "twin-in", "twin-out").associateWith { unique("ent-$it") }
        val service = TestConformance.service()
        val by = pusher()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.postJson("/api/v1/blueprints", runnerBlueprint(outBp))
            val ids = mapOf(
                "a1" to admin.create(bp, names.getValue("a1"), uniqueRepository()),
                "a2" to admin.create(bp, names.getValue("a2"), repoA2),
                "out" to admin.create(outBp, names.getValue("out"), repoOut),
                "twin-in" to admin.create(bp, names.getValue("twin-in"), repoTwin),
                "twin-out" to admin.create(outBp, names.getValue("twin-out"), repoTwin.replace("github.com", "GitHub.COM")),
            )
            val query = "MATCH (s:`$bp`) RETURN s"
            service.pushRule(key, conformanceRule(key, query = query, checkId = check), by)
            service.pushRule(manualKey, conformanceRule(manualKey, query = query, manualCadence = 30), by)
            service.pushRule(withdrawnKey, conformanceRule(withdrawnKey, query = query, checkId = check), by)
            listOf(key, manualKey, withdrawnKey).forEach { runner.cycle(it) }
            service.pushRule(withdrawnKey, conformanceRule(withdrawnKey, 2, query = query, checkId = check, status = "WITHDRAWN"), by)

            val at = runner.now.get() - 1000
            fun row(
                rule: String = key,
                checkId: String = check,
                verdict: String = "PASS",
                repository: String? = null,
                identifier: String? = null,
                blueprint: String? = bp,
            ) = resultRow(rule, checkId, at, verdict, repository, if (identifier == null) null else blueprint, identifier)
            val a1 = names.getValue("a1")
            val rows = listOf(
                /* 0 */ row(identifier = a1.uppercase()),
                /* 1 */ row(repository = repoA2.replace("github.com", "GITHUB.com")),
                /* 2 */ row(rule = neverKey, identifier = a1),
                /* 3 */ row(rule = withdrawnKey, identifier = a1),
                /* 4 */ row(identifier = "nobody-" + UUID.randomUUID()),
                /* 5 */ row(repository = uniqueRepository()),
                /* 6 */ row(repository = repoTwin),
                /* 7 */ row(identifier = names.getValue("out"), blueprint = outBp),
                /* 8 */ row(repository = repoOut),
                /* 9 */ row(rule = manualKey, identifier = a1),
                /* 10 */ row(checkId = "another-check", identifier = a1),
                /* 11 */ row(verdict = "MAYBE", identifier = a1),
            )
            val response = client.postResults(reportKey, resultsBody("run-1", *rows.toTypedArray()))
            assertEquals(HttpStatusCode.OK, response.status)
            val answers = response.answers()
            assertEquals(
                listOf(
                    "ACCEPTED", "ACCEPTED", "UNKNOWN_RULE", "RULE_NOT_ACTIVE", "UNKNOWN_ENTITY", "UNKNOWN_ENTITY", "AMBIGUOUS_ENTITY",
                    "NOT_IN_SCOPE", "NOT_IN_SCOPE", "MODE_MISMATCH", "MODE_MISMATCH", "INVALID",
                ),
                answers.statuses(),
            )
            assertEquals((0..11).toList(), answers.map { it.getValue("index").toString().toInt() })

            fun entityOf(index: Int) = answers[index]["entity"]
            fun resolved(label: String, blueprint: String = bp) = ids.getValue(label).let { id ->
                kotlinx.serialization.json.buildJsonObject {
                    put("id", JsonPrimitive(id.toLong()))
                    put("blueprint", JsonPrimitive(blueprint))
                    put("identifier", JsonPrimitive(names.getValue(label)))
                }
            }
            // The entity is answered in its STORED spelling (the request spelled it in upper case), whatever the status.
            assertEquals(resolved("a1"), entityOf(0))
            assertEquals(resolved("a2"), entityOf(1))
            assertEquals(resolved("a1"), entityOf(2))
            assertEquals(resolved("a1"), entityOf(3))
            assertEquals(JsonNull, entityOf(4))
            assertEquals(JsonNull, entityOf(5))
            assertEquals(JsonNull, entityOf(6), "an ambiguous repository resolves to no one entity")
            assertEquals(resolved("out", outBp), entityOf(7))
            assertEquals(resolved("out", outBp), entityOf(8))
            assertEquals(resolved("a1"), entityOf(9))
            assertEquals(resolved("a1"), entityOf(10))
            assertEquals(JsonNull, entityOf(11), "an INVALID row is never resolved")

            // `detail`: absent on ACCEPTED, one fixed sentence on every other row.
            assertEquals(setOf("index", "status", "entity"), answers[0].keys)
            assertEquals(setOf("index", "status", "entity"), answers[1].keys)
            val sentences = answers.drop(2).map { it.text("detail") }
            assertEquals(
                listOf(
                    "No rule with this key has been pushed.", "The rule is not active.",
                    "No active entity matches (a repository address is matched as of the last reconciliation).",
                    "No active entity matches (a repository address is matched as of the last reconciliation).",
                    "More than one entity matches this repository address.", "The entity is not in the rule's scope.",
                    "The entity is not in the rule's scope.", "The rule is MANUAL for this entity: only a person attests it.",
                    "checkId differs from the check id in force for this entity.", "verdict must be PASS, FAIL, NOT_APPLICABLE or ERROR.",
                ),
                sentences,
            )
            answers.drop(2).forEach { assertEquals(setOf("index", "status", "entity", "detail"), it.keys) }

            // Only the two ACCEPTED rows were stored, as runner results of the key's service account.
            val stored = TestConformance.resultRows(key)
            assertEquals(2, stored.size)
            stored.forEach {
                assertEquals("RUNNER", it.source)
                assertEquals(check, it.checkId)
                assertEquals("run-1", it.runId)
                assertEquals(clientName, it.reporterName)
            }
            assertEquals(emptyList(), TestConformance.resultRows(manualKey))
            assertEquals(emptyList(), TestConformance.resultRows(withdrawnKey))
        } finally {
            TestConformance.purge(key, manualKey, withdrawnKey)
            TestEntities.remove(*names.values.toTypedArray())
            TestBlueprints.remove(bp, outBp)
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    @Test
    fun `a row naming the entity by id is judged by the same ladder as the other forms, a stale id is UNKNOWN_ENTITY`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-rep-id", UserRole.ADMIN)
        val client = jsonClient()
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
        val bp = unique("bp-cf-id")
        val outBp = unique("bp-cf-idout")
        val deadBp = unique("bp-cf-iddead")
        val check = unique("check")
        val key = uniqueRuleKey()
        val manualKey = uniqueRuleKey()
        val repository = uniqueRepository()
        val names = listOf("in", "gone", "out", "dead-blueprint").associateWith { unique("ent-$it") }
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.postJson("/api/v1/blueprints", runnerBlueprint(outBp))
            admin.postJson("/api/v1/blueprints", runnerBlueprint(deadBp))
            val ids = mapOf(
                "in" to admin.create(bp, names.getValue("in"), repository),
                "gone" to admin.create(bp, names.getValue("gone")),
                "out" to admin.create(outBp, names.getValue("out")),
                "dead-blueprint" to admin.create(deadBp, names.getValue("dead-blueprint")),
            )
            val query = "MATCH (s:`$bp`) RETURN s"
            val service = TestConformance.service()
            service.pushRule(key, conformanceRule(key, query = query, checkId = check), pusher())
            service.pushRule(manualKey, conformanceRule(manualKey, query = query, manualCadence = 30), pusher())
            listOf(key, manualKey).forEach { runner.cycle(it) }
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entities/${ids.getValue("gone")}").status)
            suspendTransaction(sharedDatabaseForTests()) {
                val table = BlueprintService.Blueprints
                table.update({ table.identifier eq deadBp }) { it[markedAsDeleted] = true }
            }
            fun id(label: String) = JsonPrimitive(ids.getValue(label).toLong())
            val at = runner.now.get() - 1000
            val rows = listOf(
                /* 0 */ rowById(key, check, at, id("in")),
                /* 1 */ rowById(key, check, at, id("gone")),
                /* 2 */ rowById(key, check, at, JsonPrimitive(Int.MAX_VALUE)),
                /* 3 */ rowById(key, check, at, id("out")),
                /* 4 */ rowById(manualKey, check, at, id("in")),
                /* 5 */ rowById(key, check, at, id("dead-blueprint")),
                /* 6 */ rowById(key, check, at, JsonPrimitive("1")),
                /* 7 */ rowById(key, check, at, id("in")),
                /* 8 */ resultRow(key, check, at, blueprint = bp, identifier = names.getValue("in").uppercase()),
                /* 9 */ resultRow(key, check, at, repository = repository),
            )
            val answers = client.postResults(reportKey, resultsBody("run-id-1", *rows.toTypedArray())).answers()
            assertEquals(
                listOf(
                    "ACCEPTED", "UNKNOWN_ENTITY", "UNKNOWN_ENTITY", "NOT_IN_SCOPE", "MODE_MISMATCH", "UNKNOWN_ENTITY", "INVALID",
                    "DUPLICATE", "DUPLICATE", "DUPLICATE",
                ),
                answers.statuses(),
            )
            val resolved = kotlinx.serialization.json.JsonObject(
                mapOf(
                    "id" to id("in"), "blueprint" to JsonPrimitive(bp), "identifier" to JsonPrimitive(names.getValue("in")),
                ),
            )
            assertEquals(resolved, answers[0]["entity"])
            assertEquals(JsonNull, answers[1]["entity"], "a soft-deleted entity is no match")
            assertEquals(JsonNull, answers[2]["entity"])
            // A refused id row echoes no entity (NOT_IN_SCOPE, MODE_MISMATCH, an unknown or inactive rule): ids are
            // sequential, so an echo would page the directory for any report key (CONTRACT.md 6.2).
            assertEquals(JsonNull, answers[3]["entity"], "an id outside the rule's scope is not echoed")
            assertEquals(JsonNull, answers[4]["entity"], "an id under another mode is not echoed")
            assertEquals(resolved, answers[7]["entity"], "a DUPLICATE by id keeps its echo")
            val unknownRule = client.postResults(
                reportKey,
                resultsBody("run-id-0", rowById(uniqueRuleKey(), check, at, id("out"))),
            ).answers()
            assertEquals(listOf("UNKNOWN_RULE"), unknownRule.statuses())
            assertEquals(JsonNull, unknownRule[0]["entity"], "an id under an unknown rule is not echoed")
            assertEquals(JsonNull, answers[5]["entity"], "a soft-deleted blueprint hides its entities")
            assertEquals(JsonNull, answers[6]["entity"])
            assertEquals(ResultDetail.ENTITY_ID, answers[6].text("detail"))
            // One record, three spellings of its entity: the first is stored, the other forms of the same batch are duplicates of it.
            assertEquals(
                "An earlier row of this batch already reports this entity's current record.",
                answers[7].text("detail"),
            )
            assertEquals(1, TestConformance.resultRows(key).size)
            assertEquals(emptyList(), TestConformance.resultRows(manualKey))

            // A large batch of unknown ids is one bounded read and every row UNKNOWN_ENTITY.
            val many = (1..200).map { rowById(key, check, at, JsonPrimitive(Int.MAX_VALUE - it)) }
            val unknown = client.postResults(reportKey, resultsBody("run-id-2", *many.toTypedArray())).answers()
            assertEquals(List(200) { "UNKNOWN_ENTITY" }, unknown.statuses())

            // The same record again under another run id by id: a fresh PASS is stored (the stored-duplicate rule is per run id).
            val again = client.postResults(reportKey, resultsBody("run-id-3", rowById(key, check, at + 1, id("in")))).answers()
            assertEquals(listOf("ACCEPTED"), again.statuses())
            assertEquals(
                listOf("DUPLICATE"),
                client.postResults(reportKey, resultsBody("run-id-3", rowById(key, check, at + 2, id("in")))).answers().statuses(),
            )
        } finally {
            TestConformance.purge(key, manualKey)
            suspendTransaction(sharedDatabaseForTests()) {
                val table = BlueprintService.Blueprints
                table.update({ table.identifier eq deadBp }) { it[markedAsDeleted] = false }
            }
            TestEntities.remove(*names.values.toTypedArray())
            TestBlueprints.remove(bp, outBp, deadBp)
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    @Test
    fun `the precedence is the contract's order and a row that fails an earlier check never reaches a later one`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-rep-prec", UserRole.ADMIN)
        val client = jsonClient()
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
        val bp = unique("bp-cf-prec")
        val outBp = unique("bp-cf-precout")
        val check = unique("check")
        val key = uniqueRuleKey()
        val manualKey = uniqueRuleKey()
        val withdrawnKey = uniqueRuleKey()
        val neverKey = uniqueRuleKey()
        val inName = unique("ent-in")
        val outName = unique("ent-out")
        val service = TestConformance.service()
        val by = pusher()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.postJson("/api/v1/blueprints", runnerBlueprint(outBp))
            admin.create(bp, inName)
            admin.create(outBp, outName)
            val query = "MATCH (s:`$bp`) RETURN s"
            service.pushRule(key, conformanceRule(key, query = query, checkId = check), by)
            service.pushRule(manualKey, conformanceRule(manualKey, query = query, manualCadence = 30), by)
            service.pushRule(withdrawnKey, conformanceRule(withdrawnKey, query = query, checkId = check), by)
            listOf(key, manualKey, withdrawnKey).forEach { runner.cycle(it) }
            service.pushRule(withdrawnKey, conformanceRule(withdrawnKey, 2, query = query, checkId = check, status = "WITHDRAWN"), by)
            val at = runner.now.get() - 1000
            val ghost = "ghost-" + UUID.randomUUID()
            fun row(rule: String, entity: String, blueprint: String = bp, checkId: String = check, verdict: String = "PASS") =
                resultRow(rule, checkId, at, verdict, blueprint = blueprint, identifier = entity)

            // Seed a stored result of run "p" so DUPLICATE is available to the last cases.
            assertEquals(listOf("ACCEPTED"), client.postResults(reportKey, resultsBody("p", row(key, inName))).answers().statuses())

            val answers = client.postResults(
                reportKey,
                resultsBody(
                    "p",
                    /* 0 INVALID beats an unknown rule */ row(neverKey, ghost, verdict = "?"),
                    /* 1 UNKNOWN_RULE beats an unknown entity */ row(neverKey, ghost),
                    /* 2 RULE_NOT_ACTIVE beats an unknown entity */ row(withdrawnKey, ghost),
                    /* 3 UNKNOWN_ENTITY beats everything below */ row(manualKey, ghost),
                    /* 4 NOT_IN_SCOPE beats MODE_MISMATCH (manual rule, out-of-scope entity) */ row(manualKey, outName, outBp),
                    /* 5 NOT_IN_SCOPE beats a differing check id */ row(key, outName, outBp, checkId = "other"),
                    /* 6 MODE_MISMATCH beats DUPLICATE (run stored, other check id) */ row(key, inName, checkId = "other"),
                    /* 7 DUPLICATE */ row(key, inName),
                ),
            ).answers().statuses()
            assertEquals(
                listOf(
                    "INVALID", "UNKNOWN_RULE", "RULE_NOT_ACTIVE", "UNKNOWN_ENTITY", "NOT_IN_SCOPE", "NOT_IN_SCOPE", "MODE_MISMATCH",
                    "DUPLICATE",
                ),
                answers,
            )
            assertEquals(1, TestConformance.resultRows(key).size, "nothing but the seed was stored")
        } finally {
            TestConformance.purge(key, manualKey, withdrawnKey)
            TestEntities.remove(inName, outName)
            TestBlueprints.remove(bp, outBp)
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    @Test
    fun `a retry is DUPLICATE and stores nothing, another key may reuse the run id, a re-entry starts afresh`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-rep-retry", UserRole.ADMIN)
            val client = jsonClient()
            val (firstId, firstKey, _) = mintScopedKey(IntegrationScope.REPORT)
            val (secondId, secondKey, _) = mintScopedKey(IntegrationScope.REPORT)
            val bp = unique("bp-cf-retry")
            val check = unique("check")
            val key = uniqueRuleKey()
            val name = unique("ent-retry")
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val id = admin.create(bp, name)
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), pusher())
                runner.cycle(key)
                val at = runner.now.get() - 1000
                val body = resultsBody("gha-991", resultRow(key, check, at, blueprint = bp, identifier = name))

                assertEquals(listOf("ACCEPTED"), client.postResults(firstKey, body).answers().statuses())
                val retry = client.postResults(firstKey, body).answers()
                assertEquals(listOf("DUPLICATE"), retry.statuses())
                assertEquals(
                    "This reporting key already stored a result with this runId for the entity's current record.",
                    retry.single().text("detail"),
                )
                assertEquals(1, TestConformance.resultRows(key).size, "a retry stores nothing")
                // Another key may reuse the run id (it cannot suppress this key's result by doing so).
                assertEquals(listOf("ACCEPTED"), client.postResults(secondKey, body).answers().statuses())
                assertEquals(2, TestConformance.resultRows(key).size)
                // A different run id of the same key is a new result.
                assertEquals(
                    listOf("ACCEPTED"),
                    client.postResults(firstKey, resultsBody("gha-992", resultRow(key, check, at + 1, blueprint = bp, identifier = name)))
                        .answers().statuses(),
                )

                // After the entity re-enters scope the retry lands on the NEW record, which holds no result of the run.
                TestConformance.closeRecord(key, id, runner.now.get())
                runner.cycle(key)
                assertEquals(2, TestConformance.records(key).size)
                assertEquals(listOf("ACCEPTED"), client.postResults(firstKey, body).answers().statuses())
                assertEquals(listOf("DUPLICATE"), client.postResults(firstKey, body).answers().statuses())
                assertEquals(4, TestConformance.resultRows(key).size)
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(firstId)
                TestIntegrationClients.service.revoke(secondId)
            }
        }

    @Test
    fun `of two rows naming one record the first that can be accepted is, the later is a DUPLICATE`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-rep-batch", UserRole.ADMIN)
        val client = jsonClient()
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
        val bp = unique("bp-cf-batch")
        val check = unique("check")
        val key = uniqueRuleKey()
        val name = unique("ent-batch")
        val repository = uniqueRepository()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.create(bp, name, repository)
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), pusher())
            runner.cycle(key)
            val at = runner.now.get() - 1000
            val answers = client.postResults(
                reportKey,
                resultsBody(
                    "batch-1",
                    resultRow(key, "wrong-check", at, blueprint = bp, identifier = name),
                    resultRow(key, check, at, "FAIL", blueprint = bp, identifier = name),
                    resultRow(key, check, at + 1, "PASS", repository = repository),
                    resultRow(key, check, at + 2, "ERROR", blueprint = bp, identifier = name.uppercase()),
                ),
            ).answers()
            assertEquals(listOf("MODE_MISMATCH", "ACCEPTED", "DUPLICATE", "DUPLICATE"), answers.statuses())
            assertEquals("An earlier row of this batch already reports this entity's current record.", answers[2].text("detail"))
            val stored = TestConformance.resultRows(key).single()
            assertEquals("FAIL", stored.verdict, "the first row that could be accepted is the one stored")
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    @Test
    fun `an entity holding the https address is matched by its scp, ssh and http spellings, all naming one record`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-rep-forms", UserRole.ADMIN)
        val client = jsonClient()
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
        val bp = unique("bp-cf-forms")
        val check = unique("check")
        val key = uniqueRuleKey()
        val name = unique("ent-forms")
        val repository = uniqueRepository()
        val path = repository.removePrefix("https://github.com/")
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val entityId = admin.create(bp, name, repository)
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), pusher())
            runner.cycle(key)
            val at = runner.now.get() - 1000
            val answers = client.postResults(
                reportKey,
                resultsBody(
                    "forms-1",
                    resultRow(key, check, at, repository = "git@GitHub.com:$path.git"),
                    resultRow(key, check, at + 1, repository = "ssh://git@github.com:22/$path/"),
                    resultRow(key, check, at + 2, repository = "http://GITHUB.com/$path"),
                    resultRow(key, check, at + 3, repository = "github.com:$path"),
                ),
            ).answers()
            // The first spelling resolves the entity; every later one names the same record, so each is a DUPLICATE, never UNKNOWN_ENTITY.
            assertEquals(listOf("ACCEPTED", "DUPLICATE", "DUPLICATE", "DUPLICATE"), answers.statuses())
            assertEquals(entityId.toLong(), answers[0].getValue("entity").jsonObject.getValue("id").toString().toLong())
            assertEquals(1, TestConformance.resultRows(key).size)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    @Test
    fun `an accepted row is stored as a runner result of the key with the message in note, an ERROR ranks behind a PASS`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-rep-store", UserRole.ADMIN)
            val client = jsonClient()
            val (reportId, reportKey, clientName) = mintScopedKey(IntegrationScope.REPORT)
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val bp = unique("bp-cf-store")
            val check = unique("check")
            val key = uniqueRuleKey()
            val name = unique("ent-store")
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val id = admin.create(bp, name)
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), pusher())
                runner.cycle(key)
                val at = runner.now.get() - 5000
                val evidence = "https://ci.example.com/runs/991"
                val answers = client.postResults(
                    reportKey,
                    resultsBody(
                        "run-store-1",
                        resultRow(
                            key, check, at, "PASS", blueprint = bp, identifier = name,
                            evidenceUrl = " $evidence ", message = "  all green  ",
                        ),
                    ),
                ).answers()
                assertEquals(listOf("ACCEPTED"), answers.statuses())
                val stored = TestConformance.resultRows(key).single()
                assertEquals("RUNNER", stored.source)
                assertEquals("PASS", stored.verdict)
                assertEquals(at, stored.checkedAt, "checkedAt is the runner's")
                assertEquals(runner.now.get(), stored.createdAt, "createdAt is the server's clock")
                assertEquals(evidence, stored.evidenceUrl)
                assertEquals("all green", stored.note)
                assertEquals(check, stored.checkId)
                assertEquals("run-store-1", stored.runId)
                assertEquals(clientName, stored.reporterName)
                assertNotNull(stored.reporterId)

                // A NEWER ERROR is stored but never judges the record: the older PASS stays its status and its `latest`.
                client.postResults(
                    reportKey,
                    resultsBody(
                        "run-store-2",
                        resultRow(key, check, at + 1000, "ERROR", blueprint = bp, identifier = name, message = "boom"),
                    ),
                )
                assertEquals(2, TestConformance.resultRows(key).size)
                val row = client.records(rulesKey, key).single()
                assertEquals("COMPLIANT", row.text("status"))
                assertEquals(JsonPrimitive("PASS"), row.getValue("latest").jsonObject["verdict"])
                assertEquals(JsonPrimitive(clientName), row.getValue("latest").jsonObject["reporter"])
                // The entity's own read carries the message of the head result (plain text), the flag and the freshness instant.
                val page = admin.get("/api/v1/entities/$id/conformance").jsonObject().getValue("items").jsonArray
                assertEquals(JsonPrimitive("all green"), page.single().jsonObject["message"])
                assertEquals(JsonNull, page.single().jsonObject["recheckRequestedAt"])
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(reportId)
                TestIntegrationClients.service.revoke(rulesId)
            }
        }

    @Test
    fun `a pending re-check is cleared only by an accepted PASS or FAIL checked at or after it`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-rep-flag", UserRole.ADMIN)
        val client = jsonClient()
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
        val bp = unique("bp-cf-flag")
        val check = unique("check")
        val key = uniqueRuleKey()
        val names = List(4) { unique("ent-flag$it") }
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val ids = names.map { admin.create(bp, it) }
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), pusher())
            runner.cycle(key)
            val requestedAt = runner.now.get() - 10_000
            val records = ids.map { TestConformance.openRecordId(key, it) }
            records.forEach { TestConformance.setRecheck(it, requestedAt) }
            suspend fun pending(entity: Int): Long? =
                admin.get("/api/v1/entities/${ids[entity]}/conformance").jsonObject().getValue("items").jsonArray.single().jsonObject
                    .getValue("recheckRequestedAt").let { (it as? JsonPrimitive)?.takeUnless { p -> p is JsonNull }?.content?.toLong() }
            suspend fun post(run: String, entity: Int, verdict: String, checkedAt: Long) =
                client.postResults(
                    reportKey,
                    resultsBody(run, resultRow(key, check, checkedAt, verdict, blueprint = bp, identifier = names[entity])),
                )
                    .answers().single().statusOf()
            assertEquals(List(4) { requestedAt }, List(4) { pending(it) })
            assertEquals("ACCEPTED", post("f0", 0, "ERROR", requestedAt + 1000))
            assertEquals("ACCEPTED", post("f1", 1, "PASS", requestedAt - 1))
            assertEquals("ACCEPTED", post("f2", 2, "FAIL", requestedAt))
            assertEquals("ACCEPTED", post("f3", 3, "PASS", requestedAt + 5000))
            // An ERROR (however new) and a PASS checked before the request clear nothing; a FAIL AT the request and a later PASS do.
            assertEquals(listOf<Long?>(requestedAt, requestedAt, null, null), List(4) { pending(it) })
            // Cleared records are not due any more (their result is fresh); the two still flagged are listed.
            val due = client.getDue(reportKey, "?checkId=$check").jsonObject().getValue("items").jsonArray
                .map { it.jsonObject.getValue("entity").jsonObject.text("identifier") }.toSet()
            assertEquals(setOf(names[0], names[1]), due)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    @Test
    fun `a batch of invalid rows is a 200 that stores nothing and an audit event carries counts only`() = testApplication {
        runner.start(this)
        val client = jsonClient()
        val (reportId, reportKey, clientName) = mintScopedKey(IntegrationScope.REPORT)
        try {
            withAuditCapture { capture ->
                val secretRun = "run-secret-${UUID.randomUUID()}"
                val secretUrl = "https://evidence.example.com/secret-path-9f3a"
                val secrets = listOf(secretRun, "secret-path", "secret-message")
                val response = client.postResults(
                    reportKey,
                    resultsBody(
                        secretRun,
                        resultRow(
                            "ADR-0001", "c", runner.now.get(), "BAD", blueprint = "b", identifier = "i",
                            evidenceUrl = secretUrl, message = "secret-message-text",
                        ),
                        JsonPrimitive("not an object"),
                    ),
                )
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals(listOf("INVALID", "INVALID"), response.answers().statuses())
                val event = assertNotNull(capture.awaitEvent { it.message == "conformance.results_reported" })
                assertEquals(
                    setOf("clientId", "clientName", "byUserId", "rows", "completed", "accepted", "duplicates", "skipped"),
                    event.keyValuePairs.map { it.key }.toSet(),
                )
                assertTrue(event.hasKeyValue("clientId", reportId.toLong()))
                assertTrue(event.hasKeyValue("clientName", clientName))
                assertTrue(event.hasKeyValue("rows", 2))
                assertTrue(event.hasKeyValue("accepted", 0))
                assertTrue(event.hasKeyValue("duplicates", 0))
                assertTrue(event.hasKeyValue("skipped", 2))
                assertTrue(
                    capture.events.none { e ->
                        secrets.any { it in e.formattedMessage } ||
                            e.keyValuePairs.orEmpty().any { pair -> secrets.any { it in pair.value.toString() } }
                    },
                    "no run id, URL or message may reach the audit trail",
                )
            }
        } finally {
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    @Test
    fun `a request-level fault is a 400 and a row's fault never is, a content type is required and 2 MiB is the cap`() = testApplication {
        runner.start(this)
        val client = jsonClient()
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
        val row = resultRow("ADR-0001", "c", runner.now.get(), blueprint = "b", identifier = "i")
        try {
            val bad = listOf(
                "malformed" to "{",
                "empty body" to "",
                "a list" to "[]",
                "no runId" to """{"results":[${row}]}""",
                "no results" to """{"runId":"r"}""",
                "results not an array" to """{"runId":"r","results":{}}""",
                "runId not a string" to """{"runId":5,"results":[$row]}""",
                "unknown top-level member" to """{"runId":"r","results":[$row],"extra":1}""",
                "empty runId" to resultsBody("", row),
                "runId over 128" to resultsBody("r".repeat(129), row),
                "runId with a space" to resultsBody("a b", row),
                "runId with a tab" to resultsBody("a\tb", row),
                "runId not ASCII" to resultsBody("café", row),
                "no rows" to resultsBody("r"),
                "201 rows" to resultsBody("r", *Array(201) { row }),
            )
            bad.forEach { (label, body) -> assertEquals(HttpStatusCode.BadRequest, client.postResults(reportKey, body).status, label) }
            // The bounds' own edges are accepted: 128 characters, 200 rows (each INVALID, so nothing is stored).
            val edges = resultsBody("r".repeat(128), *Array(200) { JsonObject(emptyMap()) })
            assertEquals(HttpStatusCode.OK, client.postResults(reportKey, edges).status)
            // A wrong content type is a 400 too.
            val plain = client.post("/integration/conformance/v1/results") {
                contentType(ContentType.Text.Plain)
                header(HttpHeaders.Authorization, "Bearer $reportKey")
                setBody(resultsBody("r", row))
            }
            assertEquals(HttpStatusCode.BadRequest, plain.status)
            // Over 2 MiB: 413 while streaming, before any decoding.
            val huge = client.postResults(reportKey, """{"runId":"r","results":[{"message":"${"x".repeat(2 * 1024 * 1024)}"}]}""")
            assertEquals(HttpStatusCode.PayloadTooLarge, huge.status)
        } finally {
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    @Test
    fun `the service call has its own deadline that answers 408 on both runner routes`() = testApplication {
        runner.start(this, "conformance.requestTimeoutMillis" to "0")
        val client = jsonClient()
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
        try {
            val row = resultRow("ADR-0001", "c", runner.now.get(), blueprint = "b", identifier = "i")
            assertEquals(HttpStatusCode.RequestTimeout, client.postResults(reportKey, resultsBody("r", row)).status)
            assertEquals(HttpStatusCode.RequestTimeout, client.getDue(reportKey, "?checkId=c").status)
        } finally {
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    @Test
    fun `a batch over the key's row budget is refused whole with Retry-After before any work and spends none of it`() = testApplication {
        runner.start(this, "conformance.resultRowsPerMinute" to "200")
        val client = jsonClient()
        val (reportId, reportKey, clientName) = mintScopedKey(IntegrationScope.REPORT)
        val (otherId, otherKey, _) = mintScopedKey(IntegrationScope.REPORT)
        try {
            val empty = JsonObject(emptyMap())
            suspend fun post(key: String, rows: Int) = client.postResults(key, resultsBody("r", *Array(rows) { empty }))
            assertEquals(HttpStatusCode.OK, post(reportKey, 150).status)
            withAuditCapture { capture ->
                val refused = post(reportKey, 51)
                assertEquals(HttpStatusCode.TooManyRequests, refused.status)
                assertTrue(assertNotNull(refused.headers[HttpHeaders.RetryAfter]).toInt() in 1..60)
                val event = assertNotNull(
                    capture.awaitEvent { it.message == "integration.rate_limited" && it.hasKeyValue("budget", "result_rows") },
                )
                assertTrue(event.hasKeyValue("clientId", reportId.toLong()))
                assertTrue(event.hasKeyValue("clientName", clientName))
            }
            // The refusal spent nothing: exactly the 50 left still fit, and then one row more does not.
            assertEquals(HttpStatusCode.OK, post(reportKey, 50).status)
            assertEquals(HttpStatusCode.TooManyRequests, post(reportKey, 1).status)
            // The budget is per key.
            assertEquals(HttpStatusCode.OK, post(otherKey, 200).status)
            // A request-level 400 spends none of the budget (it is taken after the body is decoded and checked): a FRESH key whose first
            // calls are a malformed body and a 201-row batch still has its whole 200 rows afterwards.
            val (freshId, freshKey, _) = mintScopedKey(IntegrationScope.REPORT)
            try {
                assertEquals(HttpStatusCode.BadRequest, client.postResults(freshKey, "{").status)
                assertEquals(HttpStatusCode.BadRequest, client.postResults(freshKey, resultsBody("r", *Array(201) { empty })).status)
                assertEquals(HttpStatusCode.OK, post(freshKey, 200).status, "the 400s spent nothing")
                assertEquals(HttpStatusCode.TooManyRequests, post(freshKey, 1).status)
            } finally {
                TestIntegrationClients.service.revoke(freshId)
            }
        } finally {
            TestIntegrationClients.service.revoke(reportId)
            TestIntegrationClients.service.revoke(otherId)
        }
    }

    @Test
    fun `a full day budget refuses a batch whole with a Retry-After of hours, audited as result_rows_day`() = testApplication {
        // The minute budget is raised to the day's (1000) so that only the DAY can be the one that runs out.
        runner.start(this, "conformance.resultRowsPerMinute" to "1000", "conformance.resultRowsPerDay" to "1000")
        val client = jsonClient()
        val (reportId, reportKey, clientName) = mintScopedKey(IntegrationScope.REPORT)
        val (otherId, otherKey, _) = mintScopedKey(IntegrationScope.REPORT)
        try {
            val empty = JsonObject(emptyMap())
            suspend fun post(key: String, rows: Int) = client.postResults(key, resultsBody("r", *Array(rows) { empty }))
            repeat(5) { assertEquals(HttpStatusCode.OK, post(reportKey, 200).status, "batch ${it + 1}") }
            withAuditCapture { capture ->
                val refused = post(reportKey, 1)
                assertEquals(HttpStatusCode.TooManyRequests, refused.status)
                // The day window reopens a day after it started: far more than the minute's 60 s ceiling.
                assertTrue(assertNotNull(refused.headers[HttpHeaders.RetryAfter]).toInt() > 60)
                val event = assertNotNull(
                    capture.awaitEvent { it.message == "integration.rate_limited" && it.hasKeyValue("budget", "result_rows_day") },
                )
                assertTrue(event.hasKeyValue("clientId", reportId.toLong()))
                assertTrue(event.hasKeyValue("clientName", clientName))
            }
            // Per key; and a request-level 400 spends neither budget.
            assertEquals(HttpStatusCode.BadRequest, client.postResults(otherKey, "{").status)
            assertEquals(HttpStatusCode.OK, post(otherKey, 200).status)
        } finally {
            TestIntegrationClients.service.revoke(reportId)
            TestIntegrationClients.service.revoke(otherId)
        }
    }

    @Test
    fun `the response of a refused request is a problem whose detail never echoes the request`() = testApplication {
        runner.start(this)
        val client = jsonClient()
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
        try {
            val row = resultRow("ADR-0001", "c", runner.now.get())
            val response: HttpResponse = client.postResults(reportKey, resultsBody("canary run id", row))
            assertEquals(HttpStatusCode.BadRequest, response.status)
            val text = response.bodyAsText()
            assertTrue("canary" !in text, text)
        } finally {
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    @Test
    fun `a soft-deleted entity or blueprint is no match, by identity and by repository, even before a new cycle`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-rep-del", UserRole.ADMIN)
        val client = jsonClient()
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
        val bp = unique("bp-cf-del")
        val deadBp = unique("bp-cf-deadbp")
        val check = unique("check")
        val key = uniqueRuleKey()
        val twinRepository = uniqueRepository()
        val soleRepository = uniqueRepository()
        val deadBlueprintRepository = uniqueRepository()
        val names = listOf("live-twin", "dead-twin", "sole", "byid", "inactive").associateWith { unique("ent-$it") }
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.postJson("/api/v1/blueprints", runnerBlueprint(deadBp))
            val ids = mapOf(
                "live-twin" to admin.create(bp, names.getValue("live-twin"), twinRepository),
                "dead-twin" to admin.create(bp, names.getValue("dead-twin"), twinRepository),
                "sole" to admin.create(bp, names.getValue("sole"), soleRepository),
                "byid" to admin.create(bp, names.getValue("byid")),
                "inactive" to admin.create(deadBp, names.getValue("inactive"), deadBlueprintRepository),
            )
            TestConformance.service().pushRule(
                key, conformanceRule(key, query = "MATCH (s) RETURN s", checkId = check), pusher(),
            )
            // The scope covers every blueprint here: all five entities get an open record, and the index holds their repositories.
            runner.cycle(key)
            // Now soft-delete WITHOUT another cycle: the index and the records still name them.
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entities/${ids.getValue("dead-twin")}").status)
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entities/${ids.getValue("sole")}").status)
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entities/${ids.getValue("byid")}").status)
            val at = runner.now.get() - 1000
            val answers = client.postResults(
                reportKey,
                resultsBody(
                    "run-del",
                    /* 0 */ resultRow(key, check, at, repository = twinRepository),
                    /* 1 */ resultRow(key, check, at, repository = soleRepository),
                    /* 2 */ resultRow(key, check, at, blueprint = bp, identifier = names.getValue("byid")),
                ),
            ).answers()
            // The deleted twin no longer makes the address ambiguous; the deleted sole match and the deleted identity are unknown.
            assertEquals(listOf("ACCEPTED", "UNKNOWN_ENTITY", "UNKNOWN_ENTITY"), answers.statuses())
            assertEquals(JsonPrimitive(ids.getValue("live-twin").toLong()), answers[0].getValue("entity").jsonObject["id"])
            assertEquals(JsonNull, answers[1]["entity"])
            assertEquals(JsonNull, answers[2]["entity"])

            // A soft-deleted BLUEPRINT hides its entities too (flagged raw: the service refuses to delete a blueprint that has entities).
            suspendTransaction(sharedDatabaseForTests()) {
                val table = BlueprintService.Blueprints
                table.update({ table.identifier eq deadBp }) { it[markedAsDeleted] = true }
            }
            val afterBlueprint = client.postResults(
                reportKey,
                resultsBody(
                    "run-del2",
                    resultRow(key, check, at, repository = deadBlueprintRepository),
                    resultRow(key, check, at, blueprint = deadBp, identifier = names.getValue("inactive")),
                ),
            ).answers()
            assertEquals(listOf("UNKNOWN_ENTITY", "UNKNOWN_ENTITY"), afterBlueprint.statuses())
        } finally {
            TestConformance.purge(key)
            // Un-flag the blueprint first: the entity cleanup refuses an entity whose blueprint is not active.
            suspendTransaction(sharedDatabaseForTests()) {
                val table = BlueprintService.Blueprints
                table.update({ table.identifier eq deadBp }) { it[markedAsDeleted] = false }
            }
            TestEntities.remove(*names.values.toTypedArray())
            TestBlueprints.remove(bp, deadBp)
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    @Test
    fun `the insert of a full batch is a bounded number of statements, never one per row`() {
        // 11 columns are set on a result row, so one statement carries up to 32000 / 11 rows and a batch of at most 200 is the binary
        // decomposition of its row count: at most seven statements for any batch size, however large it is.
        val maxRows = 32_000 / 11
        for (rows in 1..200) {
            val sizes = ch.nokillswit.infra.db.chunkSizes(rows, maxRows)
            assertEquals(rows, sizes.sum())
            assertTrue(sizes.size <= 7, "$rows rows -> ${sizes.size} statements")
        }
    }

    @Test
    fun `a non-ASCII identity is reported back by identity on the right record, and a sibling that folds apart never receives it`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-rep-sigma", UserRole.ADMIN)
            val client = jsonClient()
            val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val bp = unique("bp-cf-sigma")
            val check = unique("check")
            val key = uniqueRuleKey()
            // A CAPITAL sigma at the end: Kotlin's lowercase() writes the FINAL sigma ("ς"), PostgreSQL's lower() the ordinary one
            // ("σ"), so
            // the sibling spelled with a final sigma is a DIFFERENT identity to the database but the SAME one after Kotlin's fold.
            val stem = unique("ent")
            val capital = "$stem-ΟΣ"
            val final = "$stem-ος"
            try {
                assertTrue(TestConformance.dbLower(capital) != TestConformance.dbLower(final), "the database folds the two apart")
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                admin.create(bp, capital)
                admin.create(bp, final)
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), pusher())
                runner.cycle(key)
                val at = runner.now.get() - 1000

                // Both are due, each under its own spelling.
                val due = client.getDue(reportKey, "?checkId=$check").jsonObject().getValue("items").jsonArray
                    .map { it.jsonObject.getValue("entity").jsonObject.text("identifier") }
                assertEquals(setOf(capital, final), due.toSet())

                // Reported back by the spelling /due printed: ACCEPTED on exactly that entity, never the sibling.
                val first = client.postResults(
                    reportKey,
                    resultsBody("run-sigma-1", resultRow(key, check, at, "PASS", blueprint = bp, identifier = capital)),
                ).answers().single()
                assertEquals("ACCEPTED", first.statusOf())
                assertEquals(capital, first.getValue("entity").jsonObject.text("identifier"))
                var rows = client.records(rulesKey, key).associateBy { it.getValue("entity").jsonObject.text("identifier") }
                assertEquals("COMPLIANT", rows.getValue(capital).statusOf())
                assertEquals("UNKNOWN", rows.getValue(final).statusOf())

                // The sibling's own spelling, and the upper-cased capital one, land on their own entities (a new run id: a new retry key).
                val second = client.postResults(
                    reportKey,
                    resultsBody(
                        "run-sigma-2",
                        resultRow(key, check, at, "FAIL", blueprint = bp, identifier = final),
                        resultRow(key, check, at, "PASS", blueprint = bp.uppercase(), identifier = capital.uppercase()),
                    ),
                ).answers()
                assertEquals(listOf("ACCEPTED", "ACCEPTED"), second.map { it.statusOf() })
                assertEquals(listOf(final, capital), second.map { it.getValue("entity").jsonObject.text("identifier") })
                rows = client.records(rulesKey, key).associateBy { it.getValue("entity").jsonObject.text("identifier") }
                assertEquals("NON_COMPLIANT", rows.getValue(final).statusOf())
                assertEquals("COMPLIANT", rows.getValue(capital).statusOf())
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(capital, final)
                TestBlueprints.remove(bp)
                listOf(reportId, rulesId).forEach { TestIntegrationClients.service.revoke(it) }
            }
        }
}
