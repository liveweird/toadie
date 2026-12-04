package ch.nokillswit

import ch.nokillswit.conformance.dueSql
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `GET /integration/conformance/v1/due` (6.8) over the real route with the feature clock pinned: exactly the unknown, stale and
 * re-check-flagged records of the ACTIVE AUTOMATED rules of one check id, the reason, the order (oldest attempt first, a record that
 * keeps erroring rotating back), `limit`, the repository and the parameter `400`s. Results are written raw so a test controls
 * `checked_at`; the SQL predicate and the status function must agree, which the test pins against the rule's own records read.
 */
class ConformanceDueTest {
    private val runner = RunnerApp()
    private val day = 86_400_000L

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun pusher(): UInt = TestUsers.seed(uniqueEmail("cf-due-by"), "pw")

    private suspend fun HttpClient.create(bp: String, id: String, repository: String? = null): UInt =
        postJson("/api/v1/entities", runnerEntity(bp, id, repository)).body<EntityResponse>().id

    private suspend fun HttpResponse.items(): List<JsonObject> = jsonObject().getValue("items").jsonArray.map { it.jsonObject }

    /** V55: the records are found by `idx_conformance_records_due` (the check id), never by a scan of every record. */
    private fun assertDrivenByTheDueIndex(plan: String) {
        assertTrue(
            Regex("Index (Only )?Scan using idx_conformance_records_due on conformance_records").containsMatchIn(plan) ||
                Regex("Bitmap Index Scan on idx_conformance_records_due").containsMatchIn(plan),
            plan,
        )
        assertTrue(!Regex("Seq Scan on conformance_records").containsMatchIn(plan), plan)
    }

    /** V55: the waiver of a record is found through the unique identity index, never by a scan of every waiver. */
    private fun assertWaiversJoinedByTheirIndex(plan: String) {
        assertTrue(Regex("Index (Only )?Scan using uq_conformance_waivers_entity on conformance_waivers").containsMatchIn(plan), plan)
        assertTrue(!Regex("Seq Scan on conformance_waivers").containsMatchIn(plan), plan)
    }

    /**
     * V59: both probes keep their `Limit` over an index scan and skip a discounted reporter's rows with a filter on one hashed
     * uncorrelated subquery.
     */
    private fun assertDiscountFilterRidesTheProbe(plan: String) {
        assertEquals(2, Regex("""NOT \(ANY \(reporter_id = \(hashed SubPlan \d+\)\.col1\)\)""").findAll(plan).count(), plan)
        // Each probe is a `Limit` directly over an index scan of the results; whether the planner keeps a `Subquery Scan on d` above them
        // (or flattens it into the outer join) varies with the runner and the statistics, and is not the invariant.
        val probes = Regex("""Limit {2}\(cost[^\n]*\n\s*->  Index Scan using idx_conformance_results_\w+ on conformance_results""")
        assertEquals(2, probes.findAll(plan).count(), plan)
    }

    private class RollBackAfterPlan : RuntimeException()

    private fun usesIndex(plan: String, index: String) =
        Regex("Index (Only )?Scan using $index on conformance_results").containsMatchIn(plan)

    private fun repositoryOf(label: String, repository: String): String? = when (label) {
        "no-repo" -> null
        "never" -> repository
        else -> uniqueRepository()
    }

    private fun JsonObject.identifier() = getValue("entity").jsonObject.text("identifier")

    private fun List<JsonObject>.reasons(): Map<String, String> = associate { it.identifier() to it.text("reason") }

    private suspend fun HttpClient.recordStatuses(rulesKey: String, rule: String): Map<String, String> =
        get("/integration/conformance/v1/rules/$rule/records?pageSize=100") { header(HttpHeaders.Authorization, "Bearer $rulesKey") }
            .items().associate { it.getValue("entity").jsonObject.text("identifier") to it.text("status") }

    @Test
    fun `due lists exactly the unknown, stale, errored and flagged records of the check, and reasons agree with the status`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-due-admin", UserRole.ADMIN)
            val client = jsonClient()
            val reporter = TestUsers.seed(uniqueEmail("cf-due-rep"), "pw")
            val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val bp = unique("bp-cf-due")
            val check = unique("check")
            val other = unique("check-other")
            val key = uniqueRuleKey()
            val manualKey = uniqueRuleKey()
            val withdrawnKey = uniqueRuleKey()
            val otherKey = uniqueRuleKey()
            val names = mutableMapOf<String, String>()
            fun name(label: String) = names.getOrPut(label) { unique("ent-$label") }
            val repository = "https://GitHub.com/Acme/" + UUID.randomUUID().toString().substring(0, 8) + ".git"
            val query = "MATCH (s:`$bp`) RETURN s"
            val service = TestConformance.service()
            val by = pusher()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val ids = listOf("never", "stale", "fresh-pass", "fresh-fail", "error", "flagged", "stale-flagged", "no-repo", "amended")
                    .associateWith { label ->
                        admin.create(bp, name(label), repositoryOf(label, repository))
                    }
                val leftId = admin.create(bp, name("left"))
                val doomedId = admin.create(bp, name("doomed"))
                service.pushRule(key, conformanceRule(key, query = query, checkId = check, freshnessDays = 7), by)
                service.pushRule(manualKey, conformanceRule(manualKey, query = query, manualCadence = 30), by)
                service.pushRule(withdrawnKey, conformanceRule(withdrawnKey, query = query, checkId = check), by)
                service.pushRule(otherKey, conformanceRule(otherKey, query = query, checkId = other), by)
                listOf(key, manualKey, withdrawnKey, otherKey).forEach { runner.cycle(it) }
                service.pushRule(withdrawnKey, conformanceRule(withdrawnKey, 2, query = query, checkId = check, status = "WITHDRAWN"), by)

                val now = runner.now.get()
                suspend fun record(label: String) = TestConformance.openRecordId(key, ids.getValue(label))
                TestConformance.runnerResult(record("stale"), reporter, "PASS", now - 8 * day, check)
                TestConformance.runnerResult(record("fresh-pass"), reporter, "PASS", now - day, check)
                TestConformance.runnerResult(record("fresh-fail"), reporter, "FAIL", now - day, check)
                TestConformance.runnerResult(record("error"), reporter, "ERROR", now - 3_600_000L, check)
                TestConformance.runnerResult(record("flagged"), reporter, "PASS", now - day, check)
                TestConformance.setRecheck(record("flagged"), now - 1000)
                TestConformance.runnerResult(record("stale-flagged"), reporter, "PASS", now - 9 * day, check)
                TestConformance.setRecheck(record("stale-flagged"), now - 1000)
                // A fresh PASS of ANOTHER check id is no result of this rule's check: the record is still unknown.
                TestConformance.runnerResult(record("amended"), reporter, "PASS", now - day, "an-older-$check")
                // The record of an entity that left scope is closed; a soft-deleted entity's record is still open in the table.
                TestConformance.closeRecord(key, leftId, now)
                assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entities/$doomedId").status)

                val due = client.getDue(reportKey, "?checkId=$check")
                assertEquals(HttpStatusCode.OK, due.status)
                val items = due.items()
                assertEquals(
                    mapOf(
                        name("never") to "UNKNOWN", name("stale") to "STALE", name("error") to "UNKNOWN", name("flagged") to "RECHECK",
                        name("stale-flagged") to "STALE", name("no-repo") to "UNKNOWN", name("amended") to "UNKNOWN",
                    ),
                    items.reasons(),
                )
                // Every item: the rule, the entity {id, blueprint, identifier, repository} and the reason.
                items.forEach {
                    assertEquals(setOf("rule", "entity", "reason"), it.keys)
                    assertEquals(JsonPrimitive(key), it["rule"])
                    assertEquals(setOf("id", "blueprint", "identifier", "repository"), it.getValue("entity").jsonObject.keys)
                    assertEquals(JsonPrimitive(bp), it.getValue("entity").jsonObject["blueprint"])
                }
                // The repository is the index's NORMALISED value (lower-cased host, no `.git`), or an explicit null.
                val byName = items.associateBy { it.identifier() }
                val normalised = "https://github.com/Acme/" + repository.substringAfterLast('/').removeSuffix(".git")
                assertEquals(JsonPrimitive(normalised), byName.getValue(name("never")).getValue("entity").jsonObject["repository"])
                assertEquals(JsonNull, byName.getValue(name("no-repo")).getValue("entity").jsonObject["repository"])
                assertEquals(
                    JsonPrimitive(ids.getValue("never").toLong()),
                    byName.getValue(name("never")).getValue("entity").jsonObject["id"],
                )

                // The SQL predicate and the status function agree: a non-RECHECK reason IS the record's status.
                val statuses = client.recordStatuses(rulesKey, key)
                items.filter { it.text("reason") != "RECHECK" }
                    .forEach { assertEquals(statuses[it.identifier()], it.text("reason"), it.identifier()) }
                assertEquals("COMPLIANT", statuses[name("flagged")], "the flagged record is fresh: due only because of the flag")
                // …and no record that is fresh and unflagged, or not due, is listed.
                val fresh = listOf("fresh-pass", "fresh-fail").map { statuses.getValue(name(it)) }.toSet()
                assertEquals(setOf("COMPLIANT", "NON_COMPLIANT"), fresh)

                // The other check id lists its own rule's records, not this one's.
                val otherDue = client.getDue(reportKey, "?checkId=$other").items()
                assertTrue(otherDue.all { it.text("rule") == otherKey }, otherDue.toString())
                assertEquals(setOf(JsonPrimitive(otherKey)), otherDue.map { it["rule"] }.toSet())
                // A check id nobody uses: 200 and no items, never a 404.
                val none = client.getDue(reportKey, "?checkId=${unique("nobody")}")
                assertEquals(HttpStatusCode.OK, none.status)
                assertEquals(emptyList(), none.items())
            } finally {
                TestConformance.purge(key, manualKey, withdrawnKey, otherKey)
                TestEntities.remove(*names.values.toTypedArray())
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(reportId)
                TestIntegrationClients.service.revoke(rulesId)
            }
        }

    @Test
    fun `inside the grace period a record nobody judged is ADOPTING, an errored one is UNKNOWN and a flagged fresh FAIL is RECHECK`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-due-grace", UserRole.ADMIN)
            val client = jsonClient()
            val reporter = TestUsers.seed(uniqueEmail("cf-due-grace-rep"), "pw")
            val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
            val bp = unique("bp-cf-grace")
            val check = unique("check")
            val key = uniqueRuleKey()
            val labels = listOf("adopting", "errored", "failed-fresh")
            val names = labels.associateWith { unique("ent-$it") }
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val ids = names.mapValues { (_, name) -> admin.create(bp, name) }
                TestConformance.service().pushRule(
                    key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check, complyBy = "2026-12-31"), pusher(),
                )
                runner.cycle(key)
                val now = runner.now.get()
                val errored = TestConformance.openRecordId(key, ids.getValue("errored"))
                TestConformance.runnerResult(errored, reporter, "ERROR", now - 1000, check)
                val failed = TestConformance.openRecordId(key, ids.getValue("failed-fresh"))
                TestConformance.runnerResult(failed, reporter, "FAIL", now - 1000, check)
                TestConformance.setRecheck(failed, now - 500)

                assertEquals(
                    mapOf(
                        names.getValue("adopting") to "ADOPTING",
                        names.getValue("errored") to "UNKNOWN",
                        names.getValue("failed-fresh") to "RECHECK",
                    ),
                    client.getDue(reportKey, "?checkId=$check").items().reasons(),
                )
                suspend fun reasonOf(label: String) =
                    client.getDue(reportKey, "?checkId=$check").items().reasons().getValue(names.getValue(label))
                // One day past the grace period the same never-judged record is UNKNOWN.
                runner.now.set(now + 31 * day)
                assertEquals("UNKNOWN", reasonOf("adopting"))
                // A fresh result stops being fresh exactly one millisecond after its freshness instant.
                runner.now.set(now - 1000 + 7 * day)
                assertEquals("RECHECK", reasonOf("failed-fresh"))
                runner.now.set(now - 1000 + 7 * day + 1)
                assertEquals("STALE", reasonOf("failed-fresh"))
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(*names.values.toTypedArray())
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(reportId)
            }
        }

    @Test
    fun `the oldest attempt comes first, never-attempted first by record id, and a record that keeps erroring rotates to the back`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-due-order", UserRole.ADMIN)
            val client = jsonClient()
            val reporter = TestUsers.seed(uniqueEmail("cf-due-order-rep"), "pw")
            val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
            val bp = unique("bp-cf-order")
            val check = unique("check")
            val key = uniqueRuleKey()
            val names = listOf("n1", "n2", "s10", "s9", "erroring").associateWith { unique("ent-$it") }
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val ids = names.mapValues { (_, name) -> admin.create(bp, name) }
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), pusher())
                runner.cycle(key)
                val now = runner.now.get()
                suspend fun record(label: String) = TestConformance.openRecordId(key, ids.getValue(label))
                TestConformance.runnerResult(record("s10"), reporter, "PASS", now - 10 * day, check)
                TestConformance.runnerResult(record("s9"), reporter, "PASS", now - 9 * day, check)
                TestConformance.runnerResult(record("erroring"), reporter, "PASS", now - 20 * day, check)
                TestConformance.runnerResult(record("erroring"), reporter, "ERROR", now - 60_000L, check)

                val recordIds = listOf("n1", "n2").associateWith { record(it) }
                val never = listOf("n1", "n2").sortedBy { recordIds.getValue(it) }.map { names.getValue(it) }
                val expected = never + listOf("s10", "s9", "erroring").map { names.getValue(it) }
                val all = client.getDue(reportKey, "?checkId=$check").items()
                assertEquals(expected, all.map { it.identifier() })
                assertEquals(expected.take(3), client.getDue(reportKey, "?checkId=$check&limit=3").items().map { it.identifier() })
                assertEquals(expected.take(1), client.getDue(reportKey, "?checkId=$check&limit=1").items().map { it.identifier() })
                // The erroring record's reason is its STATUS (stale, behind a PASS older than the freshness window), not RECHECK.
                assertEquals("STALE", all.last().text("reason"))
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(*names.values.toTypedArray())
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(reportId)
            }
        }

    @Test
    fun `the parameters are checked after the scope gate and refuse a bad check id or limit`() = testApplication {
        runner.start(this)
        val client = jsonClient()
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
        val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
        try {
            assertEquals(HttpStatusCode.Unauthorized, client.getDue(null, "?checkId=x").status)
            // 403 precedes the parameter 400.
            assertEquals(HttpStatusCode.Forbidden, client.getDue(rulesKey, "").status)
            assertEquals(HttpStatusCode.Forbidden, client.getDue(rulesKey, "?checkId=x&limit=0").status)
            listOf("", "?checkId=", "?checkId=UPPER", "?checkId=a%20b", "?checkId=-x", "?checkId=" + "a".repeat(65), "?limit=5")
                .forEach { assertEquals(HttpStatusCode.BadRequest, client.getDue(reportKey, it).status, it) }
            listOf("0", "-1", "201", "abc", "1.5", "%2B5", "%205", "5%20", "05a")
                .forEach { assertEquals(HttpStatusCode.BadRequest, client.getDue(reportKey, "?checkId=x&limit=$it").status, it) }
            assertEquals(HttpStatusCode.BadRequest, client.getDue(reportKey, "?checkId=x&checkId=y").status, "a repeated parameter")
            assertEquals(HttpStatusCode.BadRequest, client.getDue(reportKey, "?checkId=x&limit=1&limit=2").status, "a repeated limit")
            assertEquals(HttpStatusCode.OK, client.getDue(reportKey, "?checkId=x&limit=200").status)
            assertEquals(HttpStatusCode.OK, client.getDue(reportKey, "?checkId=x&limit=1").status)
            assertEquals(HttpStatusCode.OK, client.getDue(reportKey, "?checkId=x&limit=").status, "a blank limit is the default")
        } finally {
            TestIntegrationClients.service.revoke(reportId)
            TestIntegrationClients.service.revoke(rulesId)
        }
    }

    /**
     * The shipped due statement's plan over ONE record carrying 20000 results of the rule's check, one in fifty of them a
     * [rareVerdict] and the rest [skewedVerdict] (statistics refreshed): a flood of one verdict must never lengthen the probe of the
     * other, so the probe for the RARE verdict must be an index-ordered top-1 over its own partial index (V54) whatever the skew. The
     * newest 1000 of those rows belong to a DISCOUNTED key (V59), so the `NOT IN` filter of both probes has rows to skip.
     */
    private suspend fun ApplicationTestBuilder.duePlanUnder(skewedVerdict: String, rareVerdict: String): String {
        val admin = seededClient("cf-due-plan", UserRole.ADMIN)
        val reporter = TestUsers.seed(uniqueEmail("cf-due-plan-rep"), "pw")
        val bp = unique("bp-cf-dplan")
        val names = List(2) { unique("ent-cf-dp$it") }
        val key = uniqueRuleKey()
        val check = unique("check")
        val (discountedId, _, discounted) = mintDiscountedKey()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val ids = names.map { admin.create(bp, it) }
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), reporter)
            ids.forEach { TestConformance.openRecord(key, it) }
            val busy = TestConformance.openRecordId(key, ids[0])
            suspendTransaction(sharedDatabaseForTests()) {
                val tx = TransactionManager.current()
                tx.exec(
                    """
                    INSERT INTO conformance_results
                        (record_id, source, verdict, checked_at, note, reporter_id, reporter_name, created_at, check_id, run_id)
                    SELECT $busy, 'RUNNER', CASE WHEN g % 50 = 0 THEN '$rareVerdict' ELSE '$skewedVerdict' END, 1000 + g, 'x',
                           CASE WHEN g > 19000 THEN $discounted ELSE $reporter END, 'ci', 1000 + g, '$check', 'plan-' || g
                    FROM generate_series(1, 20000) AS g
                    """.trimIndent(),
                )
                tx.exec("ANALYZE conformance_results")
                tx.exec("ANALYZE conformance_records")
                tx.exec("ANALYZE integration_clients")
            }
            // The statement's own four placeholders (check id, today's date, now, limit) bound to literals: the values do not change the
            // plan's shape.
            val literals = ArrayDeque(listOf("'$check'", "'2026-12-01'", "1795900000000", "100"))
            val sql = dueSql().map { if (it == '?') literals.removeFirst() else it.toString() }.joinToString("")
            // Skewed, ANALYSED record data as a real deployment has it (V55's index is partial and tiny on a toy table, where the planner
            // may prefer any index): 1000 other rules' open AUTOMATED records, each under a check id of its own, are written INSIDE this
            // transaction, which is rolled back after the EXPLAIN, so nothing outlives the test.
            var plan = ""
            try {
                suspendTransaction(sharedDatabaseForTests()) {
                    val tx = TransactionManager.current()
                    tx.exec(
                        """
                        INSERT INTO conformance_rules
                            (key, adr_id, revision, name, status, url, scope_query, mode, document, pushed_by, created_at, updated_at,
                             check_id, freshness_days)
                        SELECT 'skew-rule-' || g, g, 1, 'skew', 'ACTIVE', 'https://hammurabi.example.com/adrs/1', 'MATCH (s) RETURN s',
                               'AUTOMATED', '{}', $reporter, 1, 1, 'skew-' || g, 7
                        FROM generate_series(1, 1000) AS g
                        """.trimIndent(),
                    )
                    tx.exec(
                        """
                        INSERT INTO conformance_records (rule_id, entity_id, entered_at, mode, check_id, freshness_days)
                        SELECT u.id, e.id, 1, 'AUTOMATED', u.check_id, 7
                        FROM conformance_rules u CROSS JOIN (SELECT id FROM entities ORDER BY id LIMIT 3) e
                        WHERE u.key LIKE 'skew-rule-%'
                        """.trimIndent(),
                    )
                    // Waivers of those same records, so the due statement's LEFT JOIN to `conformance_waivers` meets real rows: the join is
                    // answered by the unique index of V55 (`rule_id`, `blueprint_key`, `identifier_key`), one probe per record.
                    tx.exec(
                        """
                        INSERT INTO conformance_waivers
                            (rule_id, waiver_id, blueprint, identifier, blueprint_key, identifier_key, until, reason, approved_by, url)
                        SELECT r.rule_id, 1, b.identifier, e.identifier, lower(b.identifier), lower(e.identifier), '2027-01-01', 'x', 'x',
                               'https://hammurabi.example.com/w/1'
                        FROM conformance_records r
                        JOIN conformance_rules u ON u.id = r.rule_id AND u.key LIKE 'skew-rule-%'
                        JOIN entities e ON e.id = r.entity_id
                        JOIN blueprints b ON b.id = e.blueprint_id
                        """.trimIndent(),
                    )
                    tx.exec("ANALYZE conformance_results")
                    tx.exec("ANALYZE conformance_rules")
                    tx.exec("ANALYZE conformance_records")
                    tx.exec("ANALYZE conformance_waivers")
                    tx.exec("SET LOCAL enable_seqscan = off")
                    plan = tx.exec("EXPLAIN $sql", explicitStatementType = StatementType.SELECT) { it.get(0, String::class.java).orEmpty() }
                        ?.toList().orEmpty().filterNotNull().joinToString("\n")
                    throw RollBackAfterPlan()
                }
            } catch (_: RollBackAfterPlan) {
                // Expected: the EXPLAIN is read, the data goes.
            }
            return plan
        } finally {
            TestIntegrationClients.service.revoke(discountedId)
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `under a flood of ERRORs the due statement probes the decisive partial index and never scans every result`() = testApplication {
        usePostgresTestcontainer()
        val plan = duePlanUnder(skewedVerdict = "ERROR", rareVerdict = "PASS")
        assertTrue(usesIndex(plan, "idx_conformance_results_runner_decisive"), plan)
        assertTrue("Limit" in plan, plan)
        assertTrue(!Regex("Seq Scan on conformance_results").containsMatchIn(plan), plan)
        assertDrivenByTheDueIndex(plan)
        assertWaiversJoinedByTheirIndex(plan)
        assertDiscountFilterRidesTheProbe(plan)
    }

    @Test
    fun `under a flood of PASSes the due statement probes the error partial index and never scans every result`() = testApplication {
        usePostgresTestcontainer()
        val plan = duePlanUnder(skewedVerdict = "PASS", rareVerdict = "ERROR")
        assertTrue(usesIndex(plan, "idx_conformance_results_runner_error"), plan)
        assertTrue("Limit" in plan, plan)
        assertTrue(!Regex("Seq Scan on conformance_results").containsMatchIn(plan), plan)
        assertDrivenByTheDueIndex(plan)
        assertWaiversJoinedByTheirIndex(plan)
        assertDiscountFilterRidesTheProbe(plan)
    }
}
