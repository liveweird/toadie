package ch.nokillswit

import ch.nokillswit.conformance.ConformanceEntityRef
import ch.nokillswit.conformance.ConformanceMode
import ch.nokillswit.conformance.ConformanceOverride
import ch.nokillswit.conformance.ConformanceQueryFacts
import ch.nokillswit.conformance.ConformanceWaiverEntry
import ch.nokillswit.conformance.ConformanceWaiverSet
import ch.nokillswit.conformance.ATTESTATION_VERDICTS
import ch.nokillswit.conformance.DISCOUNTED_REPORTERS_SQL
import ch.nokillswit.conformance.ManualEnforcement
import ch.nokillswit.conformance.SOURCE_ATTESTATION
import ch.nokillswit.conformance.conformanceQueryFactsSql
import ch.nokillswit.conformance.newestAttestationSql
import ch.nokillswit.conformance.newestRunnerHeadSql
import ch.nokillswit.conformance.replaceWaivers
import ch.nokillswit.entities.ConformanceFacts
import ch.nokillswit.entities.ConformanceFactsSource
import ch.nokillswit.entities.EntityGraph
import ch.nokillswit.entities.EntityGraphFilter
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.ExportScope
import ch.nokillswit.entities.withExportEntities
import ch.nokillswit.entities.graph
import ch.nokillswit.entityquery.QueryConformanceReads
import ch.nokillswit.entityquery.EntityQueryInvalidException
import ch.nokillswit.entityquery.MAX_QUERY_CONFORMANCE_RECORDS
import ch.nokillswit.entityquery.QueryDiagnosticCodes
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.net.URLEncoder
import java.time.Instant
import java.util.UUID
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `n.$rules` and `n.$violations` over real data (2.42.0, `conformance/ConformanceQueryFacts.kt`): the facts come from the conformance
 * tables inside the entity read's own transaction. Query texts spell the dollar as `#`. The records pages are the oracle: a violation is
 * exactly a NON_COMPLIANT or STALE row of the same clock, an EXEMPT row is in `$rules` and never in `$violations`, an override is judged
 * in its own mode. The permit, the ledger and the cap are the seams the entity reads already have.
 */
class ConformanceQueryFactsTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun q(text: String) = text.replace('#', '$')

    private fun at(instant: String) = Instant.parse(instant).toEpochMilli()

    private suspend fun pusher(): UInt = TestUsers.seed(uniqueEmail("cf-qm-by"), "pw")

    private suspend fun HttpClient.create(blueprint: String, identifier: String): UInt =
        postJson("/api/v1/entities", runnerEntity(blueprint, identifier)).also { assertEquals(HttpStatusCode.Created, it.status) }
            .body<EntityResponse>().id

    /** The identifiers the Entity graph shows for [query] (the dollar spelled `#`). */
    private suspend fun HttpClient.shown(query: String): Set<String> =
        get("/api/v1/entities/graph?query=${URLEncoder.encode(q(query), "UTF-8").replace("+", "%20")}").body<EntityGraph>()
            .nodes.map { it.identifier }.toSet()

    /** The identifiers whose row on the rule's records page (the oracle) has a status in [statuses]. */
    private suspend fun HttpClient.pageIdentifiers(rulesKey: String, rule: String, vararg statuses: String): Set<String> =
        get("/integration/conformance/v1/rules/$rule/records?pageSize=100") { header(HttpHeaders.Authorization, "Bearer $rulesKey") }
            .jsonObject().getValue("items").jsonArray.map { it.jsonObject }
            .filter { it.statusOf() in statuses }
            .map { it.getValue("entity").jsonObject.text("identifier") }.toSet()

    private fun manualOverride(blueprint: String, identifier: String) = ConformanceOverride(
        ConformanceEntityRef(blueprint, identifier),
        ConformanceMode.MANUAL,
        manual = ManualEnforcement(30, "Review by hand"),
    )

    private fun facts(clock: () -> Long = runner.now::get, cap: Int = MAX_QUERY_CONFORMANCE_RECORDS) = ConformanceQueryFacts(clock) { cap }

    private fun countingSource(delegate: ConformanceFactsSource, reads: MutableList<QueryConformanceReads>) =
        ConformanceFactsSource { wanted, reservation -> reads += wanted; delegate.load(wanted, reservation) }

    // -- The facts: the records pages are the oracle ------------------------------------------------------------------------

    @Test
    fun `violations are the NON_COMPLIANT and STALE rows of the records pages, EXEMPT is a rule but never a violation`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-qm-admin", UserRole.ADMIN)
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val client = jsonClient()
            val bp = unique("bp-cf-qm")
            val names = List(5) { unique("ent-cf-qm$it") }
            val r1 = uniqueRuleKey()
            val r2 = uniqueRuleKey()
            val check = unique("check")
            val by = pusher()
            val service = TestConformance.service()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val ids = names.map { admin.create(bp, it) }
                val scope = "MATCH (s:`$bp`) RETURN s"
                // r1 is AUTOMATED, but names[3] is overridden to MANUAL; r2 is MANUAL for everyone.
                val overridden = conformanceRule(r1, query = scope, checkId = check).copy(overrides = listOf(manualOverride(bp, names[3])))
                service.pushRule(r1, overridden, by)
                service.pushRule(r2, conformanceRule(r2, query = scope, manualCadence = 30), by)
                runner.cycle(r1)
                runner.cycle(r2)
                val now = runner.now.get()
                val hour = 3_600_000L
                suspend fun record(rule: String, index: Int) = TestConformance.openRecordId(rule, ids[index])

                TestConformance.runnerResult(record(r1, 0), by, "PASS", now - hour, check)
                TestConformance.result(record(r2, 0), by, "FAIL", now)
                TestConformance.runnerResult(record(r1, 1), by, "FAIL", now - hour, check)
                TestConformance.result(record(r2, 1), by, "PASS", now)
                TestConformance.runnerResult(record(r1, 2), by, "PASS", now - 10 * 24 * hour, check)
                TestConformance.result(record(r1, 3), by, "FAIL", now)
                TestConformance.runnerResult(record(r1, 4), by, "FAIL", now - hour, check)
                val waiver = ConformanceWaiverEntry(
                    1, ConformanceEntityRef(bp, names[4]), "2027-01-01", "Replaced", "Ada", "https://hammurabi.example.com/w/1",
                )
                service.replaceWaivers(r1, ConformanceWaiverSet(1, listOf(waiver)))

                // The oracle: the records pages of the same clock.
                assertEquals(setOf(names[1], names[2], names[3]), client.pageIdentifiers(rulesKey, r1, "NON_COMPLIANT", "STALE"))
                assertEquals(setOf(names[0]), client.pageIdentifiers(rulesKey, r2, "NON_COMPLIANT", "STALE"))
                assertEquals(setOf(names[4]), client.pageIdentifiers(rulesKey, r1, "EXEMPT"))

                for (rule in listOf(r1, r2)) {
                    assertEquals(
                        client.pageIdentifiers(rulesKey, rule, "NON_COMPLIANT", "STALE"),
                        admin.shown("MATCH (s:`$bp`) WHERE '$rule' IN s.#violations RETURN s"),
                        "the graph's `\$violations` for $rule equals the records page's NON_COMPLIANT and STALE rows",
                    )
                    assertEquals(
                        names.toSet(),
                        admin.shown("MATCH (s:`$bp`) WHERE '$rule' IN s.#rules RETURN s"),
                        "every record is in scope, EXEMPT included",
                    )
                }
                // A query naming its rules reads only theirs, and answers exactly as the same query forced to read every record (an
                // `IS NOT NULL` is a never-false mention that makes both metas whole).
                val whole = "s.#rules IS NOT NULL AND s.#violations IS NOT NULL"
                for (where in listOf(
                    "'$r1' IN s.#violations",
                    "'$r2' IN s.#violations",
                    "'$r1' IN s.#rules",
                    "NOT '$r1' IN s.#violations",
                    "'$r1' IN s.#violations OR '$r2' IN s.#violations",
                    "'$r2' IN s.#violations AND NOT '$r1' IN s.#violations",
                    "'$r1' IN s.#rules AND '$r2' IN s.#violations",
                    "'$r1' IN s.#rules AND '$r1' IN s.#violations",
                    "'${r1}x' IN s.#rules OR '${r1}x' IN s.#violations",
                    "s.#rules IN '$r2'",
                )) {
                    assertEquals(
                        admin.shown("MATCH (s:`$bp`) WHERE $where AND $whole RETURN s"),
                        admin.shown("MATCH (s:`$bp`) WHERE $where RETURN s"),
                        "the named read of `$where` equals its whole twin",
                    )
                }
                // The EXEMPT entity is in $rules of r1 yet violates nothing; names[0] violates r2 only.
                assertEquals(emptySet(), admin.shown("MATCH (s:`$bp` {#identifier: '${names[4]}'}) WHERE '$r1' IN s.#violations RETURN s"))
                val exemptOnly = "MATCH (s:`$bp`) WHERE '$r1' IN s.#rules AND s.#violations = [] AND s.#identifier = '${names[4]}' RETURN s"
                assertEquals(setOf(names[4]), admin.shown(exemptOnly))
                assertEquals(
                    setOf(names[0]),
                    admin.shown("MATCH (s:`$bp`) WHERE '$r2' IN s.#violations AND NOT '$r1' IN s.#violations RETURN s"),
                )
                // Both arrays ascend: an entity in two rules reads [smaller, larger].
                val (low, high) = listOf(r1, r2).sorted()
                assertEquals(names.toSet(), admin.shown("MATCH (s:`$bp`) WHERE s.#rules = ['$low', '$high'] RETURN s"))
                assertEquals(emptySet(), admin.shown("MATCH (s:`$bp`) WHERE s.#rules = ['$high', '$low'] RETURN s"))

                // The same clock moves both: a day after the waiver the record is back at its underlying FAIL, and a violation.
                runner.now.set(at("2027-01-02T00:00:00Z"))
                val afterExpiry = admin.shown("MATCH (s:`$bp`) WHERE '$r1' IN s.#violations RETURN s")
                assertTrue(names[4] in afterExpiry, "no longer exempt: a violation")
                assertEquals(
                    client.pageIdentifiers(rulesKey, r1, "NON_COMPLIANT", "STALE"),
                    admin.shown("MATCH (s:`$bp`) WHERE '$r1' IN s.#violations RETURN s"),
                )
            } finally {
                TestConformance.purge(r1, r2)
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(rulesId)
            }
        }

    // -- Nothing is read unless a query asks ---------------------------------------------------------------------------------

    @Test
    fun `a query reading neither meta never calls the source, and one reading either calls it exactly once with what it reads`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-qm-spy", UserRole.ADMIN)
            val bp = unique("bp-cf-qm-spy")
            val name = unique("ent-cf-qm-spy")
            val key = uniqueRuleKey()
            val reads = mutableListOf<QueryConformanceReads>()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                admin.create(bp, name)
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s"), pusher())
                runner.cycle(key)
                val service = TestEntities.tunedService(conformanceFacts = countingSource(facts(), reads))
                val plain = "MATCH (s:`$bp`) WHERE s.#tier IS NULL RETURN s"
                assertEquals(1, service.graph(EntityGraphFilter(listOf(bp), q = null, query = q(plain))).nodes.size)
                assertEquals(1, service.graph(EntityGraphFilter(listOf(bp), q = null)).nodes.size)
                assertEquals(emptyList(), reads, "a plain graph and a query reading neither meta load no conformance fact")

                service.graph(EntityGraphFilter(listOf(bp), q = null, query = q("MATCH (s:`$bp`) WHERE '$key' IN s.#rules RETURN s")))
                service.graph(EntityGraphFilter(listOf(bp), q = null, query = q("MATCH (s:`$bp`) WHERE s.#violations = [] RETURN s")))
                service.graph(EntityGraphFilter(listOf(bp), q = null, query = q("MATCH (s:`$bp`) WHERE s.#violations = s.#rules RETURN s")))
                assertEquals(
                    listOf(
                        QueryConformanceReads(rules = true, violations = false, ruleKeys = setOf(key)),
                        QueryConformanceReads(false, true),
                        QueryConformanceReads(true, true),
                    ),
                    reads,
                    "one load per read, asking for exactly what the query reads",
                )
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `only ACTIVE rules count - a withdrawn rule closes its records and leaves rules`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-qm-active", UserRole.ADMIN)
        val bp = unique("bp-cf-qm-act")
        val name = unique("ent-cf-qm-act")
        val live = uniqueRuleKey()
        val gone = uniqueRuleKey()
        val by = pusher()
        val scope = "MATCH (s:`$bp`) RETURN s"
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.create(bp, name)
            TestConformance.service().pushRule(live, conformanceRule(live, query = scope), by)
            TestConformance.service().pushRule(gone, conformanceRule(gone, query = scope), by)
            runner.cycle(live)
            runner.cycle(gone)
            assertEquals(setOf(name), admin.shown("MATCH (s:`$bp`) WHERE '$gone' IN s.#rules RETURN s"))
            TestConformance.service().pushRule(gone, conformanceRule(gone, 2, query = scope, status = "WITHDRAWN"), by)
            assertEquals(emptySet(), admin.shown("MATCH (s:`$bp`) WHERE '$gone' IN s.#rules RETURN s"))
            assertEquals(setOf(name), admin.shown("MATCH (s:`$bp`) WHERE s.#rules = ['$live'] RETURN s"))
        } finally {
            TestConformance.purge(live, gone)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the conversion export reads the same facts - the shown set narrows by the metas`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-qm-export", UserRole.ADMIN)
        val bp = unique("bp-cf-qm-exp")
        val names = List(2) { unique("ent-cf-qm-exp$it") }
        val key = uniqueRuleKey()
        val by = pusher()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val ids = names.map { admin.create(bp, it) }
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", manualCadence = 30), by)
            runner.cycle(key)
            TestConformance.result(TestConformance.openRecordId(key, ids[0]), by, "FAIL", runner.now.get())
            val service = TestEntities.tunedService(conformanceFacts = facts())
            val shown = service.withExportEntities(
                ReadLedger(),
                EntityGraphFilter(listOf(bp), q = null, query = q("MATCH (s:`$bp`) WHERE '$key' IN s.#violations RETURN s")),
                entityId = null,
                scope = ExportScope(setOf(bp), emptyMap()),
                wait = ReadWait.NONE,
            ) { entities, _ -> entities.filter { it.shown }.map { it.identifier } }
            assertEquals(listOf(names[0]), shown)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    // -- The cap, the ledger, and the feature switched off -------------------------------------------------------------------

    @Test
    fun `more current records than the cap is a WORKSPACE_TOO_LARGE 400 with its own message, other queries unaffected`() =
        testApplication {
            val capped = RunnerApp(maxQueryRecords = 1)
            capped.start(this)
            val admin = seededClient("cf-qm-cap", UserRole.ADMIN)
            val bp = unique("bp-cf-qm-cap")
            val names = List(2) { unique("ent-cf-qm-cap$it") }
            val key = uniqueRuleKey()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val ids = names.map { admin.create(bp, it) }
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s"), pusher())
                capped.cycle(key)
                for (meta in listOf("rules", "violations")) {
                    val text = URLEncoder.encode(q("MATCH (s:`$bp`) WHERE s.#$meta = [] RETURN s"), "UTF-8")
                    val refused = admin.get("/api/v1/entities/graph?query=$text")
                    assertEquals(HttpStatusCode.BadRequest, refused.status)
                    val diagnostic = kotlinx.serialization.json.Json.parseToJsonElement(refused.bodyAsText()).jsonObject
                        .getValue("diagnostics").jsonArray.single().jsonObject
                    assertEquals(QueryDiagnosticCodes.WORKSPACE_TOO_LARGE, diagnostic.text("code"))
                    assertTrue("conformance records" in diagnostic.text("message"), "its own message, not the read budget's")
                }
                assertEquals(names.toSet(), admin.shown("MATCH (s:`$bp`) WHERE s.#tier IS NULL RETURN s"))
                assertEquals(2, ids.size)

                // The same cap through the service: the export refuses identically, and a cap that fits (the whole table) answers.
                val tight = TestEntities.tunedService(conformanceFacts = facts(cap = 1))
                val refusedExport = assertFailsWith<EntityQueryInvalidException> {
                    tight.withExportEntities(
                        ReadLedger(),
                        EntityGraphFilter(listOf(bp), q = null, query = q("MATCH (s:`$bp`) WHERE s.#rules = [] RETURN s")),
                        null, ExportScope(setOf(bp), emptyMap()), ReadWait.NONE,
                    ) { entities, _ -> entities }
                }
                assertEquals(QueryDiagnosticCodes.WORKSPACE_TOO_LARGE, refusedExport.diagnostics.single().code)
                // A refusal in the middle of the facts read gives back everything it booked: the ledger is at zero afterwards.
                val ledger = ReadLedger()
                val refusingService = TestEntities.tunedService(readLedger = ledger, conformanceFacts = facts(cap = 1))
                val viaGraph = assertFailsWith<EntityQueryInvalidException> {
                    val text = q("MATCH (s:`$bp`) WHERE s.#violations = [] RETURN s")
                    refusingService.graph(EntityGraphFilter(listOf(bp), q = null, query = text))
                }
                assertEquals(QueryDiagnosticCodes.WORKSPACE_TOO_LARGE, viaGraph.diagnostics.single().code)
                assertEquals(0L, ledger.inFlightBytes, "the cap's refusal releases the reservation")
                val roomy = TestEntities.tunedService(conformanceFacts = facts(cap = TestConformance.currentRecordCount()))
                val inRule = EntityGraphFilter(listOf(bp), q = null, query = q("MATCH (s:`$bp`) WHERE s.#rules = ['$key'] RETURN s"))
                assertEquals(2, roomy.graph(inRule).nodes.size, "exactly the cap is admitted: the refusal is for MORE records than it")
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
            }
        }

    /** What the facts the read kept cost on a reservation: 16 bytes a key and 256 an entity entry, in each map. */
    private fun ConformanceFacts.expectedCharge(): Long =
        listOf(rulesByEntity, violationsByEntity).sumOf { map -> 16L * map.values.sumOf { it.size } + 256L * map.size }

    /** Loads [reads] straight from the source into a fresh ledger: the facts and exactly the bytes the load booked. */
    private suspend fun loadedWithCharge(
        reads: QueryConformanceReads,
        cap: Int = MAX_QUERY_CONFORMANCE_RECORDS,
    ): Pair<ConformanceFacts, Long> =
        suspendTransaction(sharedDatabaseForTests()) {
            val ledger = ReadLedger()
            ledger.open().use { reservation ->
                val loaded = facts(cap = cap).load(reads, reservation)
                assertEquals(reservation.reserved, ledger.inFlightBytes, "nothing but the facts' own charge is booked")
                loaded to reservation.reserved
            }
        }

    @Test
    fun `the ledger is charged 16 bytes a kept key and 256 an entity entry, before the facts are kept, and released after`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-qm-ledger", UserRole.ADMIN)
            val bp = unique("bp-cf-qm-led")
            val names = List(3) { unique("ent-cf-qm-led$it") }
            val key = uniqueRuleKey()
            val manual = uniqueRuleKey()
            val by = pusher()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val ids = names.map { admin.create(bp, it) }
                val scope = "MATCH (s:`$bp`) RETURN s"
                TestConformance.service().pushRule(key, conformanceRule(key, query = scope), by)
                TestConformance.service().pushRule(manual, conformanceRule(manual, query = scope, manualCadence = 30), by)
                runner.cycle(key)
                runner.cycle(manual)
                // Two entities violate the MANUAL rule; the AUTOMATED one has no result yet (UNKNOWN, no violation).
                ids.take(2).forEach { TestConformance.result(TestConformance.openRecordId(manual, it), by, "FAIL", runner.now.get()) }

                fun filter(where: String) = EntityGraphFilter(listOf(bp), q = null, query = q("MATCH (s:`$bp`) $where RETURN s"))
                val probe = ReadLedger()
                TestEntities.tunedService(readLedger = probe, conformanceFacts = facts()).graph(filter("WHERE s.#tier IS NULL"))
                val estimate = probe.peak
                assertTrue(estimate > 0)

                val (rulesFacts, rulesCharge) = loadedWithCharge(QueryConformanceReads(rules = true, violations = false))
                assertEquals(rulesFacts.expectedCharge(), rulesCharge, "16 a key + 256 an entity entry, in the one map `\$rules` fills")
                assertTrue(rulesCharge >= 16L * 6 + 256L * 3, "at least this fixture's three entities and six keys")
                val (violationsFacts, violationsCharge) = loadedWithCharge(QueryConformanceReads(rules = false, violations = true))
                assertEquals(violationsFacts.expectedCharge(), violationsCharge, "only the violating records are kept, and only they pay")
                assertTrue(violationsFacts.rulesByEntity.isEmpty() && violationsCharge >= 16L * 2 + 256L * 2)
                assertEquals(emptyList(), violationsFacts.violationsByEntity[ids[2]].orEmpty(), "the third entity violates nothing")
                val (bothFacts, bothCharge) = loadedWithCharge(QueryConformanceReads(rules = true, violations = true))
                assertEquals(bothFacts.expectedCharge(), bothCharge, "both maps pay: `\$rules` rides the one status statement")
                assertEquals(rulesCharge + violationsCharge, bothCharge)

                val rulesLedger = ReadLedger()
                TestEntities.tunedService(readLedger = rulesLedger, conformanceFacts = facts()).graph(filter("WHERE s.#rules IS NOT NULL"))
                assertEquals(estimate + rulesCharge, rulesLedger.peak)
                assertEquals(0L, rulesLedger.inFlightBytes, "the reservation is released")

                val violationsLedger = ReadLedger()
                val violationsService = TestEntities.tunedService(readLedger = violationsLedger, conformanceFacts = facts())
                violationsService.graph(filter("WHERE s.#violations IS NOT NULL"))
                assertEquals(estimate + violationsCharge, violationsLedger.peak)
                assertEquals(0L, violationsLedger.inFlightBytes)

                // One byte too little for the facts refuses the read as the entity reads do: an own-request miss is WORKSPACE_TOO_LARGE.
                val charges = mapOf("WHERE s.#rules IS NOT NULL" to rulesCharge, "WHERE s.#violations IS NOT NULL" to violationsCharge)
                for ((where, charge) in charges) {
                    val tight = ReadLedger(capacity = estimate + charge - 1)
                    val failure = assertFailsWith<EntityQueryInvalidException> {
                        TestEntities.tunedService(readLedger = tight, conformanceFacts = facts()).graph(filter(where))
                    }
                    assertEquals(QueryDiagnosticCodes.WORKSPACE_TOO_LARGE, failure.diagnostics.single().code)
                    assertEquals(0L, tight.inFlightBytes)
                    val exact = ReadLedger(capacity = estimate + charge)
                    val exactService = TestEntities.tunedService(readLedger = exact, conformanceFacts = facts())
                    assertEquals(3, exactService.graph(filter(where)).nodes.size)
                }

                // The over-cap refusal is the bounded count's: it books nothing, where the stream would have booked its first row.
                val refusedCharge = suspendTransaction(sharedDatabaseForTests()) {
                    ReadLedger().open().use { reservation ->
                        assertFailsWith<EntityQueryInvalidException> {
                            facts(cap = 1).load(QueryConformanceReads(rules = true, violations = true), reservation)
                        }
                        reservation.reserved
                    }
                }
                assertEquals(0L, refusedCharge)
            } finally {
                TestConformance.purge(key, manual)
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `a query naming its rules reads only their records - the cap counts a pass, an unknown key reads nothing, only kept facts pay`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-qm-named", UserRole.ADMIN)
            val bp = unique("bp-cf-qm-named")
            val names = List(5) { unique("ent-cf-qm-nm$it") }
            val a = uniqueRuleKey()
            val b = uniqueRuleKey()
            val check = unique("check")
            val by = pusher()
            fun scope(vararg members: String) =
                q("MATCH (s:`$bp`) WHERE s.#identifier IN [${members.joinToString(", ") { "'$it'" }}] RETURN s")
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val ids = names.map { admin.create(bp, it) }
                // A is MANUAL over the first three entities, B AUTOMATED over the last two.
                val forA = conformanceRule(a, query = scope(*names.take(3).toTypedArray()), manualCadence = 30)
                val forB = conformanceRule(b, query = scope(*names.takeLast(2).toTypedArray()), checkId = check)
                TestConformance.service().pushRule(a, forA, by)
                TestConformance.service().pushRule(b, forB, by)
                runner.cycle(a)
                runner.cycle(b)
                val now = runner.now.get()
                ids.take(2).forEach { TestConformance.result(TestConformance.openRecordId(a, it), by, "FAIL", now) }
                TestConformance.runnerResult(TestConformance.openRecordId(b, ids[3]), by, "FAIL", now - 3_600_000L, check)
                assertEquals(3, TestConformance.openRecordCount(a))
                assertEquals(2, TestConformance.openRecordCount(b))

                suspend fun shown(cap: Int, where: String): Set<String> =
                    TestEntities.tunedService(conformanceFacts = facts(cap = cap))
                        .graph(EntityGraphFilter(listOf(bp), q = null, query = q("MATCH (s:`$bp`) WHERE $where RETURN s")))
                        .nodes.map { it.identifier }.toSet()

                suspend fun refused(cap: Int, where: String): String = assertFailsWith<EntityQueryInvalidException> { shown(cap, where) }
                    .diagnostics.single().also { assertEquals(QueryDiagnosticCodes.WORKSPACE_TOO_LARGE, it.code) }.message

                // The cap is A's three records: its own read is admitted exactly at the cap, the same read forced whole is refused.
                assertEquals(names.take(3).toSet(), shown(3, "'$a' IN s.#rules"))
                assertEquals(names.take(2).toSet(), shown(3, "'$a' IN s.#violations"))
                assertEquals(names.take(3).toSet(), shown(3, "'$a' IN s.#rules AND '$a' IN s.#violations OR '$a' IN s.#rules"))
                assertTrue("conformance records" in refused(3, "'$a' IN s.#rules AND s.#rules IS NOT NULL"))
                assertTrue("conformance records" in refused(3, "'$a' IN s.#violations AND s.#violations IS NOT NULL"))
                // ONE pass over both rules is five records, over the cap; two passes (the metas name different rules) are three and two.
                refused(3, "'$a' IN s.#rules OR '$b' IN s.#rules")
                refused(3, "'$a' IN s.#rules AND '$b' IN s.#rules AND '$a' IN s.#violations")
                assertEquals(names.take(3).toSet() + names[3], shown(3, "'$a' IN s.#rules OR '$b' IN s.#violations"))
                // The message says what the cap counted and that naming the rules reads fewer.
                assertTrue("rules the query names" in refused(2, "'$a' IN s.#rules"))
                assertEquals(names.takeLast(2).toSet(), shown(2, "'$b' IN s.#rules"))
                // A key naming no active rule selects nothing and runs no statement: not even a cap of zero refuses it.
                assertEquals(emptySet(), shown(0, "'${a}x' IN s.#rules OR '${a}x' IN s.#violations"))
                refused(0, "'$a' IN s.#rules")

                // The facts are exactly the named keys, and the charge exactly what was kept (16 a key, 256 an entity entry).
                val sameRule = QueryConformanceReads(rules = true, violations = true, ruleKeys = setOf(a), violationKeys = setOf(a))
                val (together, togetherCharge) = loadedWithCharge(sameRule)
                assertEquals(ids.take(3).toSet(), together.rulesByEntity.keys)
                assertEquals(setOf(a), together.rulesByEntity.values.flatten().toSet())
                assertEquals(ids.take(2).toSet(), together.violationsByEntity.keys)
                assertEquals(3 * (256L + 16) + 2 * (256L + 16), togetherCharge, "`\$rules` and `\$violations` of one rule share one pass")
                val apart = QueryConformanceReads(rules = true, violations = true, ruleKeys = setOf(a), violationKeys = setOf(b))
                val (separate, separateCharge) = loadedWithCharge(apart)
                assertEquals(ids.take(3).toSet(), separate.rulesByEntity.keys)
                assertEquals(setOf(ids[3]), separate.violationsByEntity.keys)
                assertEquals(setOf(b), separate.violationsByEntity.values.flatten().toSet())
                assertEquals(3 * (256L + 16) + (256L + 16), separateCharge)
                val none = QueryConformanceReads(rules = true, violations = true, ruleKeys = setOf("${a}x"), violationKeys = emptySet())
                val (nothing, nothingCharge) = loadedWithCharge(none, cap = 0)
                assertTrue(nothing.rulesByEntity.isEmpty() && nothing.violationsByEntity.isEmpty())
                assertEquals(0L, nothingCharge)
            } finally {
                TestConformance.purge(a, b)
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `the violations statement carries no input-sized text - one constant text and the row limit its only bound argument`() {
        assertEquals(conformanceQueryFactsSql(), conformanceQueryFactsSql())
        assertEquals(1, conformanceQueryFactsSql().count { it == '?' })
        assertTrue(conformanceQueryFactsSql().trimEnd().endsWith("LIMIT ?"))
    }

    /**
     * The three `LATERAL` probes of a statement, keyed by their alias: each one's `WHERE ... ORDER BY ... LIMIT 1` text, whitespace
     * collapsed (the `SELECT` list is the one place the facts statement and the canonical builders legitimately differ).
     */
    private fun probes(sql: String): Map<String, String> =
        Regex("""LATERAL \(\s*SELECT .*?\s(WHERE .*?LIMIT 1)\s*\) (\w+)(?: ON TRUE)?""", RegexOption.DOT_MATCHES_ALL)
            .findAll(sql).associate { it.groupValues[2] to it.groupValues[1].replace(Regex("\\s+"), " ") }

    @Test
    fun `the probes of the violations statement are the canonical probes of the head builders - the copies cannot drift`() {
        val facts = probes(conformanceQueryFactsSql())
        assertEquals(setOf("a", "d", "x"), facts.keys)

        // The canonical statements, rendered for an arbitrary record predicate. The attestation read binds its source and verdicts, so
        // they are substituted here in the order it binds them; its alias is `x`, the facts statement's is `y`.
        val bound = ArrayDeque(listOf(SOURCE_ATTESTATION) + ATTESTATION_VERDICTS)
        val attestation = probes(newestAttestationSql("TRUE")).getValue("h")
            .replace(Regex("\\bx\\."), "y.")
            .replace(Regex("\\?")) { "'${bound.removeFirst()}'" }
        assertTrue(bound.isEmpty(), "every bound value of the attestation read is accounted for")
        val runner = probes(newestRunnerHeadSql("TRUE"))

        // Each facts probe is the canonical one behind its own mode guard (the one-time filter that runs only the probe its mode reads).
        assertEquals("WHERE r.mode = 'MANUAL' AND " + attestation.removePrefix("WHERE "), facts.getValue("a"))
        assertEquals("WHERE r.mode = 'AUTOMATED' AND " + runner.getValue("d").removePrefix("WHERE "), facts.getValue("d"))
        assertEquals("WHERE r.mode = 'AUTOMATED' AND " + runner.getValue("x").removePrefix("WHERE "), facts.getValue("x"))

        // And the canonical probes still carry the clauses this test relies on (a rewrite of them must revisit the copies).
        for (probe in listOf(attestation, runner.getValue("d"), runner.getValue("x"))) {
            assertTrue(probe.endsWith("ORDER BY y.checked_at DESC, y.id DESC LIMIT 1"), probe)
        }
        assertTrue("y.verdict IN ('PASS', 'FAIL')" in attestation, attestation)
        for (alias in listOf("d", "x")) assertTrue("NOT IN ($DISCOUNTED_REPORTERS_SQL)" in runner.getValue(alias), alias)
        assertTrue("y.check_id = r.check_id" in runner.getValue("d") && "y.check_id = r.check_id" in runner.getValue("x"))
        assertTrue("y.verdict = 'ERROR'" in runner.getValue("x"))
    }

    @Test
    fun `a record is judged by the head its own mode reads - a stray result of the other source or another check changes nothing`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-qm-heads", UserRole.ADMIN)
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val client = jsonClient()
            val bp = unique("bp-cf-qm-heads")
            val names = List(5) { unique("ent-cf-qm-hd$it") }
            val auto = uniqueRuleKey()
            val manual = uniqueRuleKey()
            val check = unique("check")
            val by = pusher()
            val scope = "MATCH (s:`$bp`) RETURN s"
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val ids = names.map { admin.create(bp, it) }
                TestConformance.service().pushRule(auto, conformanceRule(auto, query = scope, checkId = check), by)
                TestConformance.service().pushRule(manual, conformanceRule(manual, query = scope, manualCadence = 30), by)
                runner.cycle(auto)
                runner.cycle(manual)
                val now = runner.now.get()
                val hour = 3_600_000L
                suspend fun record(rule: String, index: Int) = TestConformance.openRecordId(rule, ids[index])

                // MANUAL records: [0] only a stray RUNNER FAIL (ignored, UNKNOWN), [1] a real attestation FAIL (a violation).
                TestConformance.runnerResult(record(manual, 0), by, "FAIL", now - hour, check)
                TestConformance.result(record(manual, 1), by, "FAIL", now - hour)
                // AUTOMATED records: [0] a real FAIL (a violation), [1] only a stray ATTESTATION FAIL (ignored, UNKNOWN),
                // [2] a FAIL of ANOTHER check id (ignored, UNKNOWN), [3] an older PASS under a newer ERROR (the PASS decides, COMPLIANT),
                // [4] only ERRORs (UNKNOWN).
                TestConformance.runnerResult(record(auto, 0), by, "FAIL", now - hour, check)
                TestConformance.result(record(auto, 1), by, "FAIL", now - hour)
                TestConformance.runnerResult(record(auto, 2), by, "FAIL", now - hour, "an-older-check")
                TestConformance.runnerResult(record(auto, 3), by, "PASS", now - 2 * hour, check)
                TestConformance.runnerResult(record(auto, 3), by, "ERROR", now - hour, check)
                TestConformance.runnerResult(record(auto, 4), by, "ERROR", now - hour, check)

                // The oracle: the records pages of the same clock.
                assertEquals(setOf(names[0]), client.pageIdentifiers(rulesKey, auto, "NON_COMPLIANT", "STALE"))
                assertEquals(setOf(names[1]), client.pageIdentifiers(rulesKey, manual, "NON_COMPLIANT", "STALE"))
                assertEquals(setOf(names[3]), client.pageIdentifiers(rulesKey, auto, "COMPLIANT"))
                for (rule in listOf(auto, manual)) {
                    assertEquals(
                        client.pageIdentifiers(rulesKey, rule, "NON_COMPLIANT", "STALE"),
                        admin.shown("MATCH (s:`$bp`) WHERE '$rule' IN s.#violations RETURN s"),
                        "the graph's `\$violations` for $rule equals the records page's",
                    )
                }
            } finally {
                TestConformance.purge(auto, manual)
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(rulesId)
            }
        }

    @Test
    fun `a MANUAL record keeps its newest PASS or FAIL attestation - a stray ERROR or NOT_APPLICABLE attestation row is ignored`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-qm-stray", UserRole.ADMIN)
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val client = jsonClient()
            val bp = unique("bp-cf-qm-stray")
            val names = List(3) { unique("ent-cf-qm-st$it") }
            val manual = uniqueRuleKey()
            val by = pusher()
            val scope = "MATCH (s:`$bp`) RETURN s"
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val ids = names.map { admin.create(bp, it) }
                TestConformance.service().pushRule(manual, conformanceRule(manual, query = scope, manualCadence = 30), by)
                runner.cycle(manual)
                val now = runner.now.get()
                val hour = 3_600_000L
                suspend fun record(index: Int) = TestConformance.openRecordId(manual, ids[index])
                // newestAttestationSql only takes the verdicts PASS and FAIL: a NEWER row of any other verdict never replaces the head.
                suspend fun strays(index: Int) {
                    TestConformance.result(record(index), by, "ERROR", now - hour)
                    TestConformance.result(record(index), by, "NOT_APPLICABLE", now - hour / 2)
                }

                // [0] an attestation FAIL under newer strays: still the FAIL (a violation). [1] a PASS under newer strays: still COMPLIANT.
                // [2] only strays: no attestation, UNKNOWN (neither compliant nor a violation).
                TestConformance.result(record(0), by, "FAIL", now - 2 * hour)
                strays(0)
                TestConformance.result(record(1), by, "PASS", now - 2 * hour)
                strays(1)
                strays(2)

                // The oracle: the records page, which reads the head through newestAttestationSql.
                assertEquals(setOf(names[0]), client.pageIdentifiers(rulesKey, manual, "NON_COMPLIANT", "STALE"))
                assertEquals(setOf(names[1]), client.pageIdentifiers(rulesKey, manual, "COMPLIANT"))
                assertEquals(setOf(names[2]), client.pageIdentifiers(rulesKey, manual, "UNKNOWN"))
                assertEquals(
                    setOf(names[0]),
                    admin.shown("MATCH (s:`$bp`) WHERE '$manual' IN s.#violations RETURN s"),
                    "the graph's `\$violations` ignores the strays exactly as the records page does",
                )
                assertEquals(names.toSet(), admin.shown("MATCH (s:`$bp`) WHERE '$manual' IN s.#rules RETURN s"))
            } finally {
                TestConformance.purge(manual)
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(rulesId)
            }
        }

    @Test
    fun `a FAIL inside the grace period is ADOPTING and an overdue MANUAL record is STALE - only the latter is a violation`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-qm-edge", UserRole.ADMIN)
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val client = jsonClient()
            val bp = unique("bp-cf-qm-edge")
            val name = unique("ent-cf-qm-edge")
            val grace = uniqueRuleKey()
            val overdue = uniqueRuleKey()
            val check = unique("check")
            val by = pusher()
            val scope = "MATCH (s:`$bp`) RETURN s"
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val id = admin.create(bp, name)
                val inGrace = conformanceRule(grace, query = scope, checkId = check, complyBy = "2026-12-31")
                TestConformance.service().pushRule(grace, inGrace, by)
                TestConformance.service().pushRule(overdue, conformanceRule(overdue, query = scope, manualCadence = 7), by)
                runner.cycle(grace)
                runner.cycle(overdue)
                val hour = 3_600_000L
                TestConformance.runnerResult(TestConformance.openRecordId(grace, id), by, "FAIL", runner.now.get() - hour, check)
                assertEquals(setOf(name), client.pageIdentifiers(rulesKey, grace, "ADOPTING"))
                fun violating(rule: String) = "MATCH (s:`$bp`) WHERE '$rule' IN s.#violations RETURN s"
                assertEquals(emptySet(), admin.shown(violating(grace)), "ADOPTING is no violation")
                assertEquals(emptySet(), admin.shown(violating(overdue)), "on time, still UNKNOWN")

                // Eight days on: the review (cadence 7) is overdue, and a fresh FAIL is still inside the grace period (until 2026-12-31).
                runner.now.set(at("2026-12-09T12:00:00Z"))
                TestConformance.runnerResult(TestConformance.openRecordId(grace, id), by, "FAIL", runner.now.get() - hour, check)
                assertEquals(setOf(name), client.pageIdentifiers(rulesKey, overdue, "STALE"))
                assertEquals(setOf(name), admin.shown(violating(overdue)), "STALE is a violation")
                assertEquals(setOf(name), client.pageIdentifiers(rulesKey, grace, "ADOPTING"))
                assertEquals(emptySet(), admin.shown(violating(grace)))
                val both = listOf(grace, overdue).sorted().joinToString("', '")
                assertEquals(setOf(name), admin.shown("MATCH (s:`$bp`) WHERE s.#rules = ['$both'] RETURN s"))
            } finally {
                TestConformance.purge(grace, overdue)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(rulesId)
            }
        }

    @Test
    fun `a deleted rule, a soft-deleted entity and a soft-deleted blueprint are left out of the facts`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-qm-dead", UserRole.ADMIN)
        val bp = unique("bp-cf-qm-dead")
        val otherBp = unique("bp-cf-qm-dead2")
        val alive = unique("ent-cf-qm-alive")
        val gone = unique("ent-cf-qm-gone")
        val inDeletedBp = unique("ent-cf-qm-inbp")
        val live = uniqueRuleKey()
        val deletedRule = uniqueRuleKey()
        val byBlueprint = uniqueRuleKey()
        val by = pusher()
        val scope = "MATCH (s:`$bp`) RETURN s"
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.postJson("/api/v1/blueprints", runnerBlueprint(otherBp))
            val aliveId = admin.create(bp, alive)
            val goneId = admin.create(bp, gone)
            val inBpId = admin.create(otherBp, inDeletedBp)
            TestConformance.service().pushRule(live, conformanceRule(live, query = scope), by)
            TestConformance.service().pushRule(deletedRule, conformanceRule(deletedRule, query = scope), by)
            TestConformance.service().pushRule(byBlueprint, conformanceRule(byBlueprint, query = "MATCH (s:`$otherBp`) RETURN s"), by)
            listOf(live, deletedRule, byBlueprint).forEach { runner.cycle(it) }
            // The mirror's own `deleted` flag, the rule still ACTIVE and its records open: only the facts' own filter excludes it.
            suspendTransaction(sharedDatabaseForTests()) {
                val tx = TransactionManager.current()
                tx.exec("UPDATE conformance_rules SET deleted = true WHERE key = '$deletedRule'")
                tx.exec("UPDATE blueprints SET marked_as_deleted = true WHERE identifier = '$otherBp'")
            }
            TestEntities.remove(gone)
            assertEquals(2, TestConformance.openRecordCount(deletedRule), "the deleted rule's records are still open")
            val facts = suspendTransaction(sharedDatabaseForTests()) {
                ReadLedger().open().use { facts().load(QueryConformanceReads(rules = true, violations = true), it) }
            }
            assertEquals(listOf(live), facts.rulesByEntity[aliveId], "only the live rule counts")
            assertTrue(goneId !in facts.rulesByEntity && goneId !in facts.violationsByEntity, "a soft-deleted entity has no facts")
            assertTrue(inBpId !in facts.rulesByEntity && inBpId !in facts.violationsByEntity, "nor an entity of a soft-deleted blueprint")
            assertTrue(deletedRule !in facts.rulesByEntity.values.flatten(), "a deleted rule is nobody's")
        } finally {
            suspendTransaction(sharedDatabaseForTests()) {
                TransactionManager.current().exec("UPDATE blueprints SET marked_as_deleted = false WHERE identifier = '$otherBp'")
            }
            TestConformance.purge(live, deletedRule, byBlueprint)
            TestEntities.remove(alive, gone, inDeletedBp)
            TestBlueprints.remove(bp, otherBp)
        }
    }

    @Test
    fun `with conformance switched off both metas are arrays and nothing is read`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cf-qm-off", UserRole.ADMIN)
        val bp = unique("bp-cf-qm-off")
        val name = unique("ent-cf-qm-off")
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.create(bp, name)
            assertEquals(setOf(name), admin.shown("MATCH (s:`$bp`) WHERE s.#rules = [] RETURN s"))
            assertEquals(setOf(name), admin.shown("MATCH (s:`$bp`) WHERE s.#violations = [] AND s.#rules IS NOT NULL RETURN s"))
            assertEquals(emptySet(), admin.shown("MATCH (s:`$bp`) WHERE 'ADR-0001' IN s.#rules RETURN s"))
            assertEquals(emptySet(), admin.shown("MATCH (s:`$bp`) WHERE 'ADR-0001' IN s.#violations RETURN s"))
        } finally {
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }
}
