package ch.nokillswit

import ch.nokillswit.conformance.AutomatedEnforcement
import ch.nokillswit.conformance.ConformanceEntityRef
import ch.nokillswit.conformance.ConformanceMode
import ch.nokillswit.conformance.ConformanceOverride
import ch.nokillswit.conformance.ManualEnforcement
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.server.plugins.BadRequestException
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
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Per-entity overrides are HONOURED (V55, 2.42.0): the enforcement in force is stored on the open record, so one entity of an AUTOMATED
 * rule can be reviewed by hand, or checked under its own check id, freshness window or cadence. Every consumer is proven against the same
 * records: the rule's records page (`mode` per row, `complyBy` still the rule's), the entity's rows (`overridden`), the due work (listed
 * under the override's check id and absent under the rule's), the result report (`MODE_MISMATCH` both ways), the attestation and re-check
 * writes (the `409`s follow the mode in force), a push (applied at once to records already open; a re-check dropped only for a record
 * whose mode changed) and the reconciler (a joiner, and an entity renamed onto an override's identity, take theirs at the next cycle).
 */
class ConformanceOverridesTest {
    private val runner = RunnerApp()
    private val day = 86_400_000L

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun pusher(): UInt = TestUsers.seed(uniqueEmail("cf-ov-by"), "pw")

    private fun manualOverride(blueprint: String, identifier: String, cadenceDays: Int = 30, instructions: String = "Review by hand") =
        ConformanceOverride(
            ConformanceEntityRef(blueprint, identifier),
            ConformanceMode.MANUAL,
            manual = ManualEnforcement(cadenceDays, instructions),
        )

    private fun automatedOverride(blueprint: String, identifier: String, checkId: String, freshnessDays: Int) = ConformanceOverride(
        ConformanceEntityRef(blueprint, identifier),
        ConformanceMode.AUTOMATED,
        automated = AutomatedEnforcement(checkId, freshnessDays),
    )

    private suspend fun HttpClient.create(blueprint: String, identifier: String): UInt =
        postJson("/api/v1/entities", runnerEntity(blueprint, identifier)).also { assertEquals(HttpStatusCode.Created, it.status) }
            .body<EntityResponse>().id

    private suspend fun HttpClient.recordRows(rulesKey: String, rule: String): Map<String, JsonObject> =
        get("/integration/conformance/v1/rules/$rule/records?pageSize=100") { header(HttpHeaders.Authorization, "Bearer $rulesKey") }
            .jsonObject().getValue("items").jsonArray.map { it.jsonObject }
            .associateBy { it.getValue("entity").jsonObject.text("identifier") }

    private suspend fun HttpClient.entityRows(entityId: UInt): Map<String, JsonObject> =
        get("/api/v1/entities/$entityId/conformance").jsonObject().getValue("items").jsonArray.map { it.jsonObject }
            .associateBy { it.text("key") }

    private suspend fun HttpClient.dueIdentifiers(reportKey: String, checkId: String): Map<String, String> =
        getDue(reportKey, "?checkId=$checkId").jsonObject().getValue("items").jsonArray.map { it.jsonObject }
            .associate { it.getValue("entity").jsonObject.text("identifier") to it.text("reason") }

    private suspend fun HttpClient.attest(entityId: UInt, key: String): HttpResponse =
        post("/api/v1/entities/$entityId/conformance/$key/attestations") {
            contentType(ContentType.Application.Json)
            setBody("""{"verdict":"PASS","note":"reviewed"}""")
        }

    private suspend fun HttpClient.recheck(entityId: UInt, key: String): HttpResponse =
        post("/api/v1/entities/$entityId/conformance/$key/recheck")

    private fun JsonObject.str(member: String) = getValue(member).jsonPrimitive.content

    @Test
    fun `an override is honoured by the records, the entity rows, the due work, the result report and both writes`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-ov-admin", UserRole.ADMIN)
        val user = seededClient("cf-ov-user", UserRole.USER)
        val client = jsonClient()
        val (_, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
        val (_, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
        val reporter = pusher()
        val bp = unique("bp-cf-ov")
        val manualName = unique("ent-manual")
        val plainName = unique("ent-plain")
        val ownName = unique("ent-own")
        val key = uniqueRuleKey()
        val check = unique("check")
        val ownCheck = unique("own-check")
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val manualId = admin.create(bp, manualName)
            val plainId = admin.create(bp, plainName)
            val ownId = admin.create(bp, ownName)
            // The override identities are spelled in UPPER case: entities are matched case-insensitively.
            val push = conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check, freshnessDays = 7, complyBy = "2027-03-01")
                .copy(
                    overrides = listOf(
                        manualOverride(bp.uppercase(), manualName.uppercase(), cadenceDays = 30),
                        automatedOverride(bp, ownName.uppercase(), ownCheck, freshnessDays = 3),
                    ),
                )
            TestConformance.service().pushRule(key, push, reporter)
            runner.cycle(key)

            // The records page: `mode` per row; complyBy is still the RULE's (the manual override's first review is due on the later of
            // complyBy and entered + cadence), so every row is inside the grace period.
            val rows = client.recordRows(rulesKey, key)
            assertEquals(setOf(manualName, plainName, ownName), rows.keys)
            assertEquals("MANUAL", rows.getValue(manualName).str("mode"))
            assertEquals("AUTOMATED", rows.getValue(plainName).str("mode"))
            assertEquals("AUTOMATED", rows.getValue(ownName).str("mode"))
            assertEquals(JsonPrimitive("2027-03-01"), rows.getValue(manualName)["dueOn"])
            assertEquals(JsonNull, rows.getValue(plainName)["dueOn"])
            rows.values.forEach { assertEquals("ADOPTING", it.str("status")) }

            // The entity rows say which mode is the override's.
            val manualRow = user.entityRows(manualId).getValue(key)
            assertEquals(JsonPrimitive("MANUAL"), manualRow["mode"])
            assertEquals(JsonPrimitive(true), manualRow["overridden"])
            assertEquals(JsonPrimitive(false), user.entityRows(plainId).getValue(key)["overridden"])
            assertEquals(JsonPrimitive(true), user.entityRows(ownId).getValue(key)["overridden"])

            // Due work: the rule's check lists the plain entity only, the override's own check id lists its entity only.
            assertEquals(mapOf(plainName to "ADOPTING"), client.dueIdentifiers(reportKey, check))
            assertEquals(mapOf(ownName to "ADOPTING"), client.dueIdentifiers(reportKey, ownCheck))

            // Results: MODE_MISMATCH both ways, judged against what is in force for the entity.
            val checkedAt = runner.now.get() - 1_000
            val answers = client.postResults(
                reportKey,
                resultsBody(
                    "run-ov-1",
                    resultRow(key, check, checkedAt, blueprint = bp, identifier = manualName),
                    resultRow(key, check, checkedAt, blueprint = bp, identifier = plainName),
                    resultRow(key, check, checkedAt, blueprint = bp, identifier = ownName),
                    resultRow(key, ownCheck, checkedAt, blueprint = bp, identifier = ownName),
                    resultRow(key, ownCheck, checkedAt, blueprint = bp, identifier = plainName),
                ),
            ).answers()
            assertEquals(
                listOf("MODE_MISMATCH", "ACCEPTED", "MODE_MISMATCH", "ACCEPTED", "MODE_MISMATCH"),
                answers.map { it.statusOf() },
            )
            assertEquals("The rule is MANUAL for this entity: only a person attests it.", answers[0].text("detail"))
            assertEquals("checkId differs from the check id in force for this entity.", answers[2].text("detail"))

            // The override's freshness window is in force: three days, not the rule's seven.
            val after = client.recordRows(rulesKey, key)
            assertEquals("COMPLIANT", after.getValue(plainName).str("status"))
            assertEquals(JsonPrimitive(checkedAt + 7 * day), after.getValue(plainName)["freshUntil"])
            assertEquals("COMPLIANT", after.getValue(ownName).str("status"))
            assertEquals(JsonPrimitive(checkedAt + 3 * day), after.getValue(ownName)["freshUntil"])

            // The writes follow the mode in force: attest is for the manual entity, re-check for the automated ones.
            assertEquals(HttpStatusCode.Created, user.attest(manualId, key).status)
            assertEquals(HttpStatusCode.Conflict, user.attest(plainId, key).status)
            assertEquals(HttpStatusCode.OK, user.recheck(plainId, key).status)
            assertEquals(HttpStatusCode.Conflict, user.recheck(manualId, key).status)
            val reviewed = client.recordRows(rulesKey, key).getValue(manualName)
            assertEquals("COMPLIANT", reviewed.str("status"))
            assertEquals(JsonPrimitive("2026-12-31"), reviewed["dueOn"], "the review clock is the override's cadence")
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(manualName, plainName, ownName)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a push applies an override at once, drops a re-check only where the mode changed, and removing it restores the rule`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-ov-push", UserRole.ADMIN)
            val user = seededClient("cf-ov-push-u", UserRole.USER)
            val client = jsonClient()
            val (_, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
            val (_, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val by = pusher()
            val bp = unique("bp-cf-ovp")
            val xName = unique("ent-x")
            val yName = unique("ent-y")
            val key = uniqueRuleKey()
            val check = unique("check")
            val other = unique("other-check")
            val query = "MATCH (s:`$bp`) RETURN s"
            val service = TestConformance.service()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val xId = admin.create(bp, xName)
                val yId = admin.create(bp, yName)
                service.pushRule(key, conformanceRule(key, query = query, checkId = check), by)
                runner.cycle(key)
                TestConformance.setRecheck(TestConformance.openRecordId(key, xId), 5_000)
                TestConformance.setRecheck(TestConformance.openRecordId(key, yId), 6_000)

                // Revision 2: y becomes MANUAL. No reconcile in between: the open record changes in the push's own transaction, and only
                // y, whose mode changed, loses its pending re-check.
                service.pushRule(
                    key,
                    conformanceRule(key, 2, query = query, checkId = check).copy(overrides = listOf(manualOverride(bp, yName))),
                    by,
                )
                assertEquals("MANUAL", client.recordRows(rulesKey, key).getValue(yName).str("mode"))
                val y = TestConformance.enforcement(key, yId)
                assertEquals(
                    listOf("MANUAL", true, null, null, 30),
                    listOf(y.mode, y.overridden, y.checkId, y.freshnessDays, y.cadenceDays),
                )
                assertNull(y.recheckRequestedAt, "a record whose mode changed loses its pending request")
                assertEquals(5_000L, TestConformance.enforcement(key, xId).recheckRequestedAt, "an unchanged record keeps its request")

                // Revision 3: x keeps its MODE but gets its own check id and window; the rule's check now lists nobody but y's absence.
                service.pushRule(
                    key,
                    conformanceRule(key, 3, query = query, checkId = check).copy(
                        overrides = listOf(manualOverride(bp, yName), automatedOverride(bp, xName, other, freshnessDays = 2)),
                    ),
                    by,
                )
                val x = TestConformance.enforcement(key, xId)
                assertEquals(listOf("AUTOMATED", true, other, 2), listOf(x.mode, x.overridden, x.checkId, x.freshnessDays))
                assertEquals(5_000L, x.recheckRequestedAt, "the same mode keeps the request")
                assertEquals(mapOf(xName to "UNKNOWN"), client.dueIdentifiers(reportKey, other))
                assertEquals(emptyMap(), client.dueIdentifiers(reportKey, check), "x moved to its own check; y is manual")

                // Revision 4: no overrides. Both records are the rule's own again at once, and the override rows are gone.
                service.pushRule(key, conformanceRule(key, 4, query = query, checkId = check), by)
                assertEquals(emptyList(), TestConformance.overrideRows(key))
                listOf(xId, yId).forEach {
                    val own = TestConformance.enforcement(key, it)
                    assertEquals(
                        listOf("AUTOMATED", false, check, 7, null),
                        listOf(own.mode, own.overridden, own.checkId, own.freshnessDays, own.cadenceDays),
                    )
                }
                assertEquals(JsonPrimitive(false), user.entityRows(yId).getValue(key)["overridden"])
                assertEquals(setOf(xName, yName), client.dueIdentifiers(reportKey, check).keys)
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(xName, yName)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `a joiner and an entity renamed onto an override take it at the next cycle, and an override naming no entity is kept`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-ov-join", UserRole.ADMIN)
            val by = pusher()
            val bp = unique("bp-cf-ovj")
            val stayerName = unique("ent-stayer")
            val joinerName = unique("ent-joiner")
            val renamedFrom = unique("ent-old")
            val renamedTo = unique("ent-new")
            val key = uniqueRuleKey()
            val check = unique("check")
            val query = "MATCH (s:`$bp`) RETURN s"
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val stayerId = admin.create(bp, stayerName)
                val renamedId = admin.create(bp, renamedFrom)
                TestConformance.service().pushRule(
                    key,
                    conformanceRule(key, query = query, checkId = check).copy(
                        overrides = listOf(manualOverride(bp, joinerName), manualOverride(bp.uppercase(), renamedTo.uppercase())),
                    ),
                    by,
                )
                // Stored lower-cased, whatever the spelling, and kept although no entity bears either identity yet.
                assertEquals(
                    listOf(joinerName to "MANUAL", renamedTo to "MANUAL").sortedBy { it.first },
                    TestConformance.overrideRows(key).map { it.identifierKey to it.mode }.sortedBy { it.first },
                )
                assertEquals(setOf(bp), TestConformance.overrideRows(key).map { it.blueprintKey }.toSet())
                runner.cycle(key)
                assertEquals("AUTOMATED", TestConformance.enforcement(key, stayerId).mode)
                assertEquals(false, TestConformance.enforcement(key, renamedId).overridden)
                // A pending re-check request belongs to the AUTOMATED mode: the rename that flips the mode drops it at the cycle.
                TestConformance.setRecheck(TestConformance.openRecordId(key, renamedId), 5_000)
                assertEquals(5_000L, TestConformance.enforcement(key, renamedId).recheckRequestedAt)

                // The joiner enters the scope: its record opens with the override already applied.
                val joinerId = admin.create(bp, joinerName)
                runner.cycle(key)
                val joiner = TestConformance.enforcement(key, joinerId)
                assertEquals(
                    listOf("MANUAL", true, null, null, 30),
                    listOf(joiner.mode, joiner.overridden, joiner.checkId, joiner.freshnessDays, joiner.cadenceDays),
                )

                // A rename onto an override's identity lags by one cycle, like membership; a rename away undoes it.
                assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/entities/$renamedId", runnerEntity(bp, renamedTo)).status)
                assertEquals("AUTOMATED", TestConformance.enforcement(key, renamedId).mode, "stale until the next reconciliation")
                runner.cycle(key)
                assertEquals(listOf("MANUAL", true), TestConformance.enforcement(key, renamedId).let { listOf(it.mode, it.overridden) })
                assertNull(TestConformance.enforcement(key, renamedId).recheckRequestedAt, "a rename that flips the mode drops the request")
                assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/entities/$renamedId", runnerEntity(bp, renamedFrom)).status)
                runner.cycle(key)
                assertEquals(listOf("AUTOMATED", false), TestConformance.enforcement(key, renamedId).let { listOf(it.mode, it.overridden) })
                assertEquals(2, TestConformance.overrideRows(key).size, "the override rows never changed")
                assertEquals(3, TestConformance.openRecordCount(key))
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(stayerName, joinerName, renamedFrom, renamedTo)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `an override stores its own block, the other one absent, and replaces the whole set on the next push`() = testApplication {
        runner.start(this)
        val by = pusher()
        val key = uniqueRuleKey()
        try {
            val service = TestConformance.service()
            service.pushRule(
                key,
                conformanceRule(key).copy(
                    overrides = listOf(
                        automatedOverride("Svc", "A-1", "own.check", 5),
                        manualOverride("Svc", "B-2", cadenceDays = 90),
                    ),
                ),
                by,
            )
            assertEquals(
                listOf(
                    TestConformance.OverrideRow("svc", "a-1", "AUTOMATED", "own.check", 5, null),
                    TestConformance.OverrideRow("svc", "b-2", "MANUAL", null, null, 90),
                ),
                TestConformance.overrideRows(key),
            )
            service.pushRule(key, conformanceRule(key, 2).copy(overrides = listOf(manualOverride("svc", "c-3", cadenceDays = 7))), by)
            assertEquals(listOf("c-3"), TestConformance.overrideRows(key).map { it.identifierKey })
            // A stale push changes nothing, overrides included.
            service.pushRule(key, conformanceRule(key, 1).copy(overrides = emptyList()), by)
            assertEquals(listOf("c-3"), TestConformance.overrideRows(key).map { it.identifierKey })
        } finally {
            TestConformance.purge(key)
        }
    }

    @Test
    fun `an override of one rule never reaches the same entity's record under another rule`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-ov-cross", UserRole.ADMIN)
        val by = pusher()
        val bp = unique("bp-cf-ovx")
        val name = unique("ent-x")
        val overriddenKey = uniqueRuleKey()
        val plainKey = uniqueRuleKey()
        val query = "MATCH (s:`$bp`) RETURN s"
        val service = TestConformance.service()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val id = admin.create(bp, name)
            service.pushRule(plainKey, conformanceRule(plainKey, query = query, checkId = "plain-check", freshnessDays = 5), by)
            service.pushRule(
                overriddenKey,
                conformanceRule(overriddenKey, query = query).copy(overrides = listOf(manualOverride(bp, name))),
                by,
            )
            runner.cycle(plainKey)
            runner.cycle(overriddenKey)
            // Again through the push's own sync (the records are already open): the other rule's record is still untouched.
            service.pushRule(
                overriddenKey,
                conformanceRule(overriddenKey, 2, query = query).copy(overrides = listOf(manualOverride(bp, name, cadenceDays = 60))),
                by,
            )
            val mine = TestConformance.enforcement(overriddenKey, id)
            assertEquals(listOf("MANUAL", true, 60), listOf(mine.mode, mine.overridden, mine.cadenceDays))
            val other = TestConformance.enforcement(plainKey, id)
            assertEquals(
                listOf("AUTOMATED", false, "plain-check", 5, null),
                listOf(other.mode, other.overridden, other.checkId, other.freshnessDays, other.cadenceDays),
            )
        } finally {
            TestConformance.purge(overriddenKey, plainKey)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a scope that stays SCOPE_INVALID still takes a rename onto an override at the next cycle`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-ov-invalid", UserRole.ADMIN)
        val by = pusher()
        val bp = unique("bp-cf-ovi")
        val oldName = unique("ent-old")
        val newName = unique("ent-new")
        val key = uniqueRuleKey()
        val service = TestConformance.service()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val id = admin.create(bp, oldName)
            service.pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s"), by)
            runner.cycle(key)
            // Revision 2: the query no longer validates (a blueprint that does not exist). The rule is stored SCOPE_INVALID and KEEPS its
            // open record; it names an override for an identity the entity does not bear yet.
            val invalid = conformanceRule(key, 2, query = "MATCH (s:`${unique("no-such-bp")}`) RETURN s")
                .copy(overrides = listOf(manualOverride(bp, newName)))
            assertEquals("SCOPE_INVALID", service.pushRule(key, invalid, by).scopeHealth)
            assertEquals(false, TestConformance.enforcement(key, id).overridden)

            assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/entities/$id", runnerEntity(bp, newName)).status)
            runner.cycle(key)
            assertEquals("SCOPE_INVALID", TestConformance.service().readRule(key)?.scopeHealth)
            assertEquals(listOf("MANUAL", true), TestConformance.enforcement(key, id).let { listOf(it.mode, it.overridden) })
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(oldName, newName)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `identity keys are folded by the database, a non-ASCII identity matches and spellings that fold together are one override`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-ov-fold", UserRole.ADMIN)
            val by = pusher()
            val bp = unique("bp-cf-ovf")
            // A Greek identity ending in a capital sigma: Kotlin's lowercase() writes the FINAL sigma, PostgreSQL's lower() does not.
            val greek = unique("ent") + "-ΔΙΚΤΥΟΣ"
            val key = uniqueRuleKey()
            val twin = uniqueRuleKey()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val id = admin.create(bp, greek)
                TestConformance.service().pushRule(
                    key,
                    conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s").copy(overrides = listOf(manualOverride(bp, greek))),
                    by,
                )
                assertEquals(listOf(TestConformance.dbLower(greek)), TestConformance.overrideRows(key).map { it.identifierKey })
                runner.cycle(key)
                assertEquals(listOf("MANUAL", true), TestConformance.enforcement(key, id).let { listOf(it.mode, it.overridden) })

                // "No entity twice" is judged by the DATABASE's lower(): two spellings Kotlin keeps apart fold to ONE key, so the push is a
                // 400 (the message the pure validator used to give), never a primary-key `409`, and nothing is stored — a stale push too.
                val greekPair = listOf("Σ-ΟΣ", "σ-οσ")
                assertEquals(1, greekPair.map { TestConformance.dbLower(it) }.toSet().size)
                for (spellings in listOf(greekPair, listOf("Legacy", "legacy"), listOf("Legacy", "LEGACY"))) {
                    val failure = assertFailsWith<BadRequestException> {
                        TestConformance.service().pushRule(
                            twin,
                            conformanceRule(twin).copy(overrides = spellings.map { manualOverride(bp, it) }),
                            by,
                        )
                    }
                    assertEquals("overrides must not name an entity twice", failure.message, spellings.toString())
                }
                assertNull(TestConformance.ruleId(twin), "a refused push stores nothing")
                // Over the wire it is the same 400.
                val (_, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
                val body = ch.nokillswit.conformance.ConformanceRulePush.serializer().let {
                    kotlinx.serialization.json.Json.encodeToString(
                        it, conformanceRule(twin).copy(overrides = greekPair.map { s -> manualOverride(bp, s) }),
                    )
                }
                val wire = jsonClient().put("/integration/conformance/v1/rules/$twin") {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Authorization, "Bearer $rulesKey")
                    setBody(body)
                }
                assertEquals(HttpStatusCode.BadRequest, wire.status)
                assertNull(TestConformance.ruleId(twin))
            } finally {
                TestConformance.purge(key, twin)
                TestEntities.remove(greek)
                TestBlueprints.remove(bp)
            }
        }
}
