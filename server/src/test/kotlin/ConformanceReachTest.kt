package ch.nokillswit

import ch.nokillswit.conformance.AutomatedEnforcement
import ch.nokillswit.conformance.ConformanceEntityRef
import ch.nokillswit.conformance.ConformanceMode
import ch.nokillswit.conformance.ConformanceOverride
import ch.nokillswit.conformance.ConformanceResultsRequest
import ch.nokillswit.conformance.ConformanceService
import ch.nokillswit.conformance.ResultDetail
import ch.nokillswit.conformance.checkIdsInReachStatement
import ch.nokillswit.conformance.reportResults
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.r2dbc.pool.ConnectionPool
import io.r2dbc.pool.ConnectionPoolConfiguration
import io.r2dbc.spi.Batch
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryOptions
import io.r2dbc.spi.Statement
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.reactivestreams.Publisher
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * T-CR-13 (2.90.0, CONTRACT.md 6.9): a result row of a BOUND `report` key whose rule is not within its reach is ALWAYS
 * `MODE_MISMATCH`, no entity, one fixed sentence, whether or not the rule or the entity exists. A rule is within reach of a row when the
 * row's check id is the rule's own, an override's, or that of any record of the rule, closed ones included. Rows in reach keep the whole
 * ladder; an UNBOUND key (V58's `check_ids` NULL) is judged exactly as before, `UNKNOWN_RULE` included.
 */
class ConformanceReachTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun pusher(): UInt = TestUsers.seed(uniqueEmail("cf-reach-by"), "pw")

    private suspend fun HttpClient.create(bp: String, id: String, repository: String? = null): UInt =
        postJson("/api/v1/entities", runnerEntity(bp, id, repository)).body<EntityResponse>().id

    private fun byId(rule: String, checkId: String, at: Long, id: UInt, verdict: String = "PASS") = JsonObject(
        mapOf(
            "rule" to JsonPrimitive(rule),
            "checkId" to JsonPrimitive(checkId),
            "entity" to JsonObject(mapOf("id" to JsonPrimitive(id.toLong()))),
            "verdict" to JsonPrimitive(verdict),
            "checkedAt" to JsonPrimitive(at),
        ),
    )

    private fun overrideOf(blueprint: String, identifier: String, checkId: String) = ConformanceOverride(
        ConformanceEntityRef(blueprint, identifier),
        ConformanceMode.AUTOMATED,
        automated = AutomatedEnforcement(checkId, freshnessDays = 3),
    )

    private fun List<JsonObject>.withoutIndex() = map { JsonObject(it - "index") }

    private val outOfReach = JsonObject(
        mapOf(
            "status" to JsonPrimitive("MODE_MISMATCH"),
            "entity" to JsonNull,
            "detail" to JsonPrimitive("No rule with that key uses this check id."),
        ),
    )

    @Test
    fun `the sentence of an out-of-reach row is the contract's, byte for byte`() {
        assertEquals("No rule with that key uses this check id.", ResultDetail.OUT_OF_REACH)
    }

    @Test
    fun `a bound key gets one identical answer for every rule outside its reach, and the full ladder inside it`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-reach-admin", UserRole.ADMIN)
        val client = jsonClient()
        val bp = unique("bp-cf-reach")
        val outBp = unique("bp-cf-reachout")
        val mine = unique("mine")
        val other = unique("other")
        val (boundId, boundKey, _) = mintScopedKey(IntegrationScope.REPORT, checkIds = listOf(mine, "second-bound"))
        val (looseId, looseKey, _) = mintScopedKey(IntegrationScope.REPORT)
        val ownKey = uniqueRuleKey()
        val otherKey = uniqueRuleKey()
        val otherWithdrawnKey = uniqueRuleKey()
        val ownWithdrawnKey = uniqueRuleKey()
        val neverKey = uniqueRuleKey()
        val twinRepository = uniqueRepository()
        val inRepository = uniqueRepository()
        val names = listOf("in", "twin-a", "twin-b", "out").associateWith { unique("ent-$it") }
        val service = TestConformance.service()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.postJson("/api/v1/blueprints", runnerBlueprint(outBp))
            val ids = mapOf(
                "in" to admin.create(bp, names.getValue("in"), inRepository),
                "twin-a" to admin.create(bp, names.getValue("twin-a"), twinRepository),
                "twin-b" to admin.create(bp, names.getValue("twin-b"), twinRepository),
                "out" to admin.create(outBp, names.getValue("out"), uniqueRepository()),
            )
            val query = "MATCH (s:`$bp`) RETURN s"
            service.pushRule(ownKey, conformanceRule(ownKey, query = query, checkId = mine), pusher())
            service.pushRule(ownWithdrawnKey, conformanceRule(ownWithdrawnKey, query = query, checkId = mine), pusher())
            service.pushRule(otherKey, conformanceRule(otherKey, query = query, checkId = other), pusher())
            service.pushRule(otherWithdrawnKey, conformanceRule(otherWithdrawnKey, query = query, checkId = other), pusher())
            listOf(ownKey, ownWithdrawnKey, otherKey, otherWithdrawnKey).forEach { runner.cycle(it) }
            listOf(ownWithdrawnKey to mine, otherWithdrawnKey to other).forEach { (withdrawn, check) ->
                service.pushRule(withdrawn, conformanceRule(withdrawn, 2, query = query, checkId = check, status = "WITHDRAWN"), pusher())
            }

            val at = runner.now.get() - 1000
            /** The same entity addressings, every one against [rule] under the key's own check id. */
            fun forms(rule: String) = listOf(
                resultRow(rule, mine, at, blueprint = bp, identifier = names.getValue("in").uppercase()),
                resultRow(rule, mine, at, repository = inRepository),
                byId(rule, mine, at, ids.getValue("in")),
                resultRow(rule, mine, at, blueprint = outBp, identifier = names.getValue("out")),
                resultRow(rule, mine, at, repository = uniqueRepository()),
                byId(rule, mine, at, ids.getValue("out")),
                resultRow(rule, mine, at, blueprint = bp, identifier = "nobody-" + UUID.randomUUID()),
                resultRow(rule, mine, at, repository = twinRepository),
                byId(rule, mine, at, UInt.MAX_VALUE shr 1),
            )
            val rows: List<JsonElement> =
                forms(neverKey) + forms(otherKey) + forms(otherWithdrawnKey) +
                    // INVALID is judged before the reach: a broken row of a never-pushed rule is that row's INVALID.
                    resultRow(neverKey, mine, at, verdict = "MAYBE", blueprint = bp, identifier = names.getValue("in"))
            val answers = client.postResults(boundKey, resultsBody("run-1", *rows.toTypedArray())).answers()
            assertEquals(28, answers.size)
            assertEquals((0..27).toList(), answers.map { it.getValue("index").toString().toInt() })

            // Never pushed, active with another check, withdrawn with another check: every form, in scope or not, existing or not,
            // ambiguous or not, is the SAME answer apart from its index.
            assertEquals(setOf(outOfReach), answers.take(27).withoutIndex().toSet())
            assertEquals("INVALID", answers[27].statusOf())

            // Inside the reach the whole ladder is unchanged, entity echo included.
            val inside = listOf(
                resultRow(ownKey, mine, at, blueprint = bp, identifier = names.getValue("in").uppercase()),
                resultRow(ownKey, mine, at, blueprint = outBp, identifier = names.getValue("out")),
                resultRow(ownKey, mine, at, blueprint = bp, identifier = "nobody-" + UUID.randomUUID()),
                resultRow(ownKey, mine, at, repository = twinRepository),
                resultRow(ownWithdrawnKey, mine, at, blueprint = bp, identifier = names.getValue("in")),
                resultRow(ownKey, "second-bound", at, blueprint = bp, identifier = names.getValue("in")),
            )
            val ladder = client.postResults(boundKey, resultsBody("run-2", *inside.toTypedArray())).answers()
            assertEquals(
                listOf("ACCEPTED", "NOT_IN_SCOPE", "UNKNOWN_ENTITY", "AMBIGUOUS_ENTITY", "RULE_NOT_ACTIVE", "MODE_MISMATCH"),
                ladder.map { it.statusOf() },
            )
            assertEquals(names.getValue("in"), ladder[0].getValue("entity").let { (it as JsonObject).text("identifier") })
            // The key's other bound id is no check id of this rule: out of reach, however bound the key is to it.
            assertEquals(outOfReach, JsonObject(ladder[5] - "index"))

            // An UNBOUND key is judged as before the contract: UNKNOWN_RULE for a rule never pushed, the old ladder behind another check.
            val loose = client.postResults(
                looseKey,
                resultsBody(
                    "run-3",
                    resultRow(neverKey, mine, at, blueprint = bp, identifier = names.getValue("in")),
                    resultRow(otherKey, mine, at, blueprint = bp, identifier = names.getValue("in")),
                    resultRow(otherKey, mine, at, blueprint = outBp, identifier = names.getValue("out")),
                    resultRow(otherWithdrawnKey, mine, at, blueprint = bp, identifier = names.getValue("in")),
                    resultRow(otherKey, mine, at, repository = twinRepository),
                ),
            ).answers()
            assertEquals(
                listOf("UNKNOWN_RULE", "MODE_MISMATCH", "NOT_IN_SCOPE", "RULE_NOT_ACTIVE", "AMBIGUOUS_ENTITY"),
                loose.map { it.statusOf() },
            )
            assertEquals(ResultDetail.UNKNOWN_RULE, loose[0].text("detail"))
            assertEquals(ResultDetail.CHECK_ID_DIFFERS, loose[1].text("detail"))

            // Only the one accepted row was stored.
            assertEquals(1, TestConformance.resultRows(ownKey).size)
            assertEquals(emptyList(), TestConformance.resultRows(otherKey))
        } finally {
            TestConformance.purge(ownKey, ownWithdrawnKey, otherKey, otherWithdrawnKey)
            TestEntities.remove(*names.values.toTypedArray())
            TestBlueprints.remove(bp, outBp)
            TestIntegrationClients.service.revoke(boundId)
            TestIntegrationClients.service.revoke(looseId)
        }
    }

    @Test
    fun `an override's check id is in reach with or without a record, a MANUAL rule's included`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-reach-ov", UserRole.ADMIN)
        val client = jsonClient()
        val bp = unique("bp-cf-reachov")
        val outBp = unique("bp-cf-reachovout")
        val viaOverride = unique("via-override")
        val manualOverrideCheck = unique("manual-via")
        val bound = listOf(viaOverride, manualOverrideCheck, "elsewhere")
        val (boundId, boundKey, _) = mintScopedKey(IntegrationScope.REPORT, checkIds = bound)
        val key = uniqueRuleKey()
        val manualKey = uniqueRuleKey()
        val names = listOf("covered", "plain", "ghost", "m1", "m2").associateWith { unique("ent-$it") }
        val service = TestConformance.service()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.postJson("/api/v1/blueprints", runnerBlueprint(outBp))
            admin.create(bp, names.getValue("covered"))
            admin.create(bp, names.getValue("plain"))
            // An override whose entity lies OUTSIDE the scope: it has no record, only the stored document and its mirror row.
            admin.create(outBp, names.getValue("ghost"))
            admin.create(bp, names.getValue("m1"))
            admin.create(bp, names.getValue("m2"))
            val query = "MATCH (s:`$bp`) RETURN s"
            service.pushRule(
                key,
                conformanceRule(key, query = query, checkId = unique("own")).copy(
                    overrides = listOf(
                        overrideOf(bp, names.getValue("covered"), viaOverride),
                        overrideOf(outBp, names.getValue("ghost"), viaOverride),
                    ),
                ),
                pusher(),
            )
            service.pushRule(
                manualKey,
                conformanceRule(manualKey, query = query, manualCadence = 30).copy(
                    overrides = listOf(overrideOf(bp, names.getValue("m1"), manualOverrideCheck)),
                ),
                pusher(),
            )
            listOf(key, manualKey).forEach { runner.cycle(it) }

            val at = runner.now.get() - 1000
            val rows = listOf(
                /* 0 */ resultRow(key, viaOverride, at, blueprint = bp, identifier = names.getValue("covered")),
                /* 1 */ resultRow(key, viaOverride, at, blueprint = outBp, identifier = names.getValue("ghost")),
                /* 2 */ resultRow(key, viaOverride, at, blueprint = bp, identifier = names.getValue("plain")),
                /* 3 */ resultRow(key, "elsewhere", at, blueprint = bp, identifier = names.getValue("plain")),
                /* 4 */ resultRow(manualKey, manualOverrideCheck, at, blueprint = bp, identifier = names.getValue("m1")),
                /* 5 */ resultRow(manualKey, manualOverrideCheck, at, blueprint = bp, identifier = names.getValue("m2")),
                /* 6 */ resultRow(manualKey, "elsewhere", at, blueprint = bp, identifier = names.getValue("m1")),
            )
            val answers = client.postResults(boundKey, resultsBody("run-1", *rows.toTypedArray())).answers()
            assertEquals(
                listOf(
                    "ACCEPTED", "NOT_IN_SCOPE", "MODE_MISMATCH", "MODE_MISMATCH", "ACCEPTED", "MODE_MISMATCH", "MODE_MISMATCH",
                ),
                answers.map { it.statusOf() },
            )
            // The entity with no record: reached through the override, so the ladder answers (and echoes the entity).
            assertTrue(answers[1].getValue("entity") is JsonObject)
            // A rule's own check id does not make another check id reachable: only the override's entity gets it, the ladder still says so.
            assertEquals(ResultDetail.CHECK_ID_DIFFERS, answers[2].text("detail"))
            assertTrue(answers[2].getValue("entity") is JsonObject)
            // The MANUAL rule's other entity is MANUAL for it: reached through the override's check id, refused by the ladder.
            assertEquals(ResultDetail.MODE_MANUAL, answers[5].text("detail"))
            // "elsewhere" is no check id of either rule: out of reach, nothing echoed.
            assertEquals(outOfReach, JsonObject(answers[3] - "index"))
            assertEquals(outOfReach, JsonObject(answers[6] - "index"))
        } finally {
            TestConformance.purge(key, manualKey)
            TestEntities.remove(*names.values.toTypedArray())
            TestBlueprints.remove(bp, outBp)
            TestIntegrationClients.service.revoke(boundId)
        }
    }

    @Test
    fun `a closing push keeps the check id in force on the closed records, so the runner of an override is told the rule is not active`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-reach-closed", UserRole.ADMIN)
            val client = jsonClient()
            val bp = unique("bp-cf-reachcl")
            val otherBp = unique("bp-cf-reachclo")
            val ovCheck = unique("ov")
            val ovCheckLeaving = unique("ovleave")
            val (boundId, boundKey, _) = mintScopedKey(IntegrationScope.REPORT, checkIds = listOf(ovCheck, ovCheckLeaving))
            val withdrawnKey = uniqueRuleKey()
            val leavingKey = uniqueRuleKey()
            val names = listOf("w", "l").associateWith { unique("ent-$it") }
            val service = TestConformance.service()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                admin.postJson("/api/v1/blueprints", runnerBlueprint(otherBp))
                val wId = admin.create(bp, names.getValue("w"))
                val lId = admin.create(bp, names.getValue("l"))
                val query = "MATCH (s:`$bp`) RETURN s"
                val own = unique("own")
                // 1. WITHDRAWN: the override alone names the check id; the closing push carries `overrides: []`.
                service.pushRule(
                    withdrawnKey,
                    conformanceRule(withdrawnKey, query = query, checkId = own)
                        .copy(overrides = listOf(overrideOf(bp, names.getValue("w"), ovCheck))),
                    pusher(),
                )
                runner.cycle(withdrawnKey)
                assertEquals(ovCheck, TestConformance.enforcement(withdrawnKey, wId).checkId)
                service.pushRule(
                    withdrawnKey,
                    conformanceRule(withdrawnKey, 2, query = query, checkId = own, status = "WITHDRAWN"),
                    pusher(),
                )
                assertEquals(emptyList(), TestConformance.overrideRows(withdrawnKey))
                // The finding the contract's rationale rests on: the closing push does not re-stamp the records it closes.
                assertEquals(listOf<String?>(ovCheck), TestConformance.closedRecordCheckIds(withdrawnKey, wId))

                // 2. The entity LEAVES the scope with the override still in the document, then an ACTIVE push drops the override.
                val leavingQuery = query
                service.pushRule(
                    leavingKey,
                    conformanceRule(leavingKey, query = leavingQuery, checkId = own)
                        .copy(overrides = listOf(overrideOf(bp, names.getValue("l"), ovCheckLeaving))),
                    pusher(),
                )
                runner.cycle(leavingKey)
                val elsewhere = "MATCH (s:`$otherBp`) RETURN s"
                service.pushRule(
                    leavingKey,
                    conformanceRule(leavingKey, 2, query = elsewhere, checkId = own)
                        .copy(overrides = listOf(overrideOf(bp, names.getValue("l"), ovCheckLeaving))),
                    pusher(),
                )
                runner.cycle(leavingKey)
                service.pushRule(leavingKey, conformanceRule(leavingKey, 3, query = elsewhere, checkId = own), pusher())
                assertEquals(emptyList(), TestConformance.overrideRows(leavingKey))
                assertEquals(listOf<String?>(ovCheckLeaving), TestConformance.closedRecordCheckIds(leavingKey, lId))

                val at = runner.now.get() - 1000
                val answers = client.postResults(
                    boundKey,
                    resultsBody(
                        "run-1",
                        resultRow(withdrawnKey, ovCheck, at, blueprint = bp, identifier = names.getValue("w")),
                        resultRow(leavingKey, ovCheckLeaving, at, blueprint = bp, identifier = names.getValue("l")),
                        // Neither check id was ever in force for the other rule.
                        resultRow(withdrawnKey, ovCheckLeaving, at, blueprint = bp, identifier = names.getValue("w")),
                        resultRow(leavingKey, ovCheck, at, blueprint = bp, identifier = names.getValue("l")),
                    ),
                ).answers()
                assertEquals(listOf("RULE_NOT_ACTIVE", "NOT_IN_SCOPE", "MODE_MISMATCH", "MODE_MISMATCH"), answers.map { it.statusOf() })
                assertEquals(outOfReach, JsonObject(answers[2] - "index"))
                assertEquals(outOfReach, JsonObject(answers[3] - "index"))
            } finally {
                TestConformance.purge(withdrawnKey, leavingKey)
                TestEntities.remove(*names.values.toTypedArray())
                TestBlueprints.remove(bp, otherBp)
                TestIntegrationClients.service.revoke(boundId)
            }
        }

    @Test
    fun `a bound key's list of several ids is judged per row by that row's check id, in one mixed batch`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-reach-mixed", UserRole.ADMIN)
        val client = jsonClient()
        val bp = unique("bp-cf-reachmix")
        val first = unique("first")
        val second = unique("second")
        val bound = List(50) { "id-$it-${UUID.randomUUID().toString().substring(0, 6)}" }
        val (boundId, boundKey, _) = mintScopedKey(IntegrationScope.REPORT, checkIds = listOf(first, second))
        val (wideId, wideKey, _) = mintScopedKey(IntegrationScope.REPORT, checkIds = bound)
        val firstKey = uniqueRuleKey()
        val secondKey = uniqueRuleKey()
        val name = unique("ent-mix")
        val service = TestConformance.service()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.create(bp, name)
            val query = "MATCH (s:`$bp`) RETURN s"
            service.pushRule(firstKey, conformanceRule(firstKey, query = query, checkId = first), pusher())
            service.pushRule(secondKey, conformanceRule(secondKey, query = query, checkId = second), pusher())
            listOf(firstKey, secondKey).forEach { runner.cycle(it) }

            val at = runner.now.get() - 1000
            fun row(rule: String, checkId: String, verdict: String = "PASS") =
                resultRow(rule, checkId, at, verdict, blueprint = bp, identifier = name)
            val answers = client.postResults(
                boundKey,
                resultsBody(
                    "run-1",
                    row(firstKey, first),
                    row(firstKey, second),
                    row(secondKey, second),
                    row(secondKey, first),
                    row(uniqueRuleKey(), second),
                    row(firstKey, first, verdict = "MAYBE"),
                    row(firstKey, first),
                ),
            ).answers()
            assertEquals(
                listOf("ACCEPTED", "MODE_MISMATCH", "ACCEPTED", "MODE_MISMATCH", "MODE_MISMATCH", "INVALID", "DUPLICATE"),
                answers.map { it.statusOf() },
            )
            assertEquals(ResultDetail.OUT_OF_REACH, answers[1].text("detail"))
            assertEquals(ResultDetail.OUT_OF_REACH, answers[3].text("detail"))
            assertEquals(ResultDetail.OUT_OF_REACH, answers[4].text("detail"))
            assertEquals(ResultDetail.DUPLICATE_IN_BATCH, answers[6].text("detail"))

            // The largest batch: 200 rows over the key's fifty ids, every one outside the reach of the one rule, all answered alike.
            val big = (0 until 200).map { row(firstKey, bound[it % bound.size]) }
            val bigAnswers = client.postResults(wideKey, resultsBody("run-2", *big.toTypedArray()))
            assertEquals(HttpStatusCode.OK, bigAnswers.status)
            val bigRows = bigAnswers.answers()
            assertEquals(200, bigRows.size)
            assertEquals(setOf(outOfReach), bigRows.withoutIndex().toSet())
            assertEquals(2, TestConformance.resultRows(firstKey).size + TestConformance.resultRows(secondKey).size)
        } finally {
            TestConformance.purge(firstKey, secondKey)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(boundId)
            TestIntegrationClients.service.revoke(wideId)
        }
    }

    @Test
    fun `the reach lookup is one statement of one text whatever the number of pairs`() {
        val texts = listOf(1, 7, 50, 200).map { size ->
            checkIdsInReachStatement(List(size) { it.toUInt() to "check-$it" }).let { (sql, args) ->
                assertEquals(1, args.size, "the pairs travel as ONE bound parameter")
                sql
            }
        }
        assertEquals(1, texts.toSet().size, "a text that grew with the batch would mint one cached prepared statement per size")
    }

    private class RecordingFactory(private val delegate: ConnectionFactory, private val log: MutableList<String>) :
        ConnectionFactory by delegate {
        override fun create(): Publisher<out Connection> =
            reactor.core.publisher.Mono.from(delegate.create()).map { RecordingConnection(it, log) }
    }

    private class RecordingConnection(private val delegate: Connection, private val log: MutableList<String>) : Connection by delegate {
        override fun createStatement(sql: String): Statement {
            log += sql
            return delegate.createStatement(sql)
        }

        override fun createBatch(): Batch = delegate.createBatch()
    }

    @Test
    fun `a never-pushed rule and an existing rule outside the reach run the same statements, a batch of one row included`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-reach-stmts", UserRole.ADMIN)
            val bp = unique("bp-cf-reachst")
            val mine = unique("mine")
            val (boundId, _, _) = mintScopedKey(IntegrationScope.REPORT, checkIds = listOf(mine))
            val existing = uniqueRuleKey()
            val name = unique("ent-st")
            val reporter = TestUsers.seed(uniqueEmail("cf-reach-st-by"), "pw")
            val statements = CopyOnWriteArrayList<String>()
            val options = ConnectionFactoryOptions.parse(PostgresTestSupport.r2dbcUrl).mutate()
                .option(ConnectionFactoryOptions.USER, PostgresTestSupport.user)
                .option(ConnectionFactoryOptions.PASSWORD, PostgresTestSupport.password)
                .build()
            val pool = ConnectionPool(
                ConnectionPoolConfiguration.builder(RecordingFactory(ConnectionFactories.get(options), statements)).maxSize(2).build(),
            )
            val database = R2dbcDatabase.connect(
                connectionFactory = pool,
                databaseConfig = R2dbcDatabaseConfig.Builder().apply {
                    connectionFactoryOptions = options
                    defaultMaxAttempts = 1
                },
            )
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                admin.create(bp, name)
                val rule = conformanceRule(existing, query = "MATCH (s:`$bp`) RETURN s", checkId = "other")
                TestConformance.service().pushRule(existing, rule, pusher())
                runner.cycle(existing)
                val recording = ConformanceService(database, TestEntities.service, runner.now::get)
                val at = runner.now.get() - 1000

                suspend fun run(vararg rows: JsonObject): List<String> {
                    statements.clear()
                    recording.reportResults(ConformanceResultsRequest(unique("run"), rows.toList()), reporter, "ci-st", bound = true)
                    // The rules-by-key list is padded to a power of two (the statement-cache bound): its width is not what is compared.
                    return statements.map {
                        it.replace(Regex("\\s+"), " ").trim().replace(Regex("""\."key" (= \$1|IN \([^)]*\))"""), ".\"key\" IN (...)")
                    }
                }

                fun row(rule: String, check: String = mine) = resultRow(rule, check, at, blueprint = bp, identifier = name)
                val never = run(row(uniqueRuleKey()))
                val outside = run(row(existing))
                val many = run(*Array(7) { row(if (it % 2 == 0) uniqueRuleKey() else existing) })
                assertTrue(never.isNotEmpty() && never.any { "conformance_overrides" in it }, "the reach lookup ran")
                assertEquals(never, outside, "one row: a rule that never existed and one outside the reach execute the same statements")
                assertEquals(never, many, "seven rows of both kinds still execute the same statements")
                // The detector detects: a row that IS in reach goes on to resolve its entity, so it executes more.
                val inside = run(row(existing, "other"))
                assertNotEquals(never, inside)
                assertTrue(inside.size > never.size, "${inside.size} statements for a row in reach, ${never.size} for one outside it")
            } finally {
                pool.dispose()
                TestConformance.purge(existing)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(boundId)
            }
        }

    /**
     * What the reach lookup leans on instead of probing open records: every OPEN record of a rule carries the rule's own check id or an
     * override's. [overridden] says how many carry an override's, so the check cannot pass on a rule with no override.
     */
    private suspend fun assertOpenRecordsCarryOnlyInForceCheckIds(ruleKey: String, open: Int, overridden: Int, step: String) {
        suspendTransaction(sharedDatabaseForTests()) {
            val rules = ConformanceService.Rules
            val records = ConformanceService.Records
            val overrides = ConformanceService.Overrides
            val rule = rules.selectAll().where { rules.key eq ruleKey }.toList().single()
            val own = rule[rules.checkId]
            val ruleId = rule[rules.id].value
            val overrideChecks = overrides.selectAll().where { overrides.ruleId eq ruleId }
                .map { it[overrides.checkId] }.toList().filterNotNull()
            val openChecks = records.selectAll().where { (records.ruleId eq ruleId) and records.leftAt.isNull() }
                .map { it[records.checkId] }.toList()
            assertEquals(open, openChecks.size, "$step: open records")
            openChecks.forEach { assertTrue(it == own || it in overrideChecks, "$step: $it is neither $own nor one of $overrideChecks") }
            assertEquals(overridden, openChecks.count { it != own }, "$step: records under an override's check id")
        }
    }

    @Test
    fun `every open record carries the rule's own check id or an override's, through pushes, reopens and inserts`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-reach-inv", UserRole.ADMIN)
        val bpA = unique("bp-cf-reachinvA")
        val bpB = unique("bp-cf-reachinvB")
        val key = uniqueRuleKey()
        val names = listOf("e1", "e2", "e3", "e5").associateWith { unique("ent-$it") }
        val inB = unique("ent-b")
        val service = TestConformance.service()
        val own = unique("own")
        val queryA = "MATCH (s:`$bpA`) RETURN s"
        fun push(revision: Long, query: String, check: String, vararg overrides: ConformanceOverride) =
            conformanceRule(key, revision, query = query, checkId = check).copy(overrides = overrides.toList())
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bpA))
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bpB))
            listOf("e1", "e2", "e3").forEach { admin.create(bpA, names.getValue(it)) }
            admin.create(bpB, inB)

            service.pushRule(key, push(1, queryA, own, overrideOf(bpA, names.getValue("e1"), "c1")), pusher())
            runner.cycle(key)
            assertOpenRecordsCarryOnlyInForceCheckIds(key, open = 3, overridden = 1, step = "inserted by the reconciler")

            // An ACTIVE push that changes one override and adds another: the open records are re-stamped in the push.
            service.pushRule(
                key,
                push(2, queryA, own, overrideOf(bpA, names.getValue("e1"), "c1b"), overrideOf(bpA, names.getValue("e2"), "c2")),
                pusher(),
            )
            assertOpenRecordsCarryOnlyInForceCheckIds(key, open = 3, overridden = 2, step = "an override changed and one added")

            // ...one dropped.
            service.pushRule(key, push(3, queryA, own, overrideOf(bpA, names.getValue("e2"), "c2")), pusher())
            assertOpenRecordsCarryOnlyInForceCheckIds(key, open = 3, overridden = 1, step = "an override dropped")

            // ...the rule's own check id changed, with the last override dropped too.
            val renamed = unique("own2")
            service.pushRule(key, push(4, queryA, renamed), pusher())
            assertOpenRecordsCarryOnlyInForceCheckIds(key, open = 3, overridden = 0, step = "the own check id changed")

            // The scope leaves every record, then comes back with an override and a new entity: records are REOPENED (they hold no
            // result) and INSERTED, and the override of a reopened one is applied by the same write.
            service.pushRule(key, push(5, "MATCH (s:`$bpB`) RETURN s", renamed), pusher())
            runner.cycle(key)
            assertOpenRecordsCarryOnlyInForceCheckIds(key, open = 1, overridden = 0, step = "scope moved away")
            admin.create(bpA, names.getValue("e5"))
            service.pushRule(key, push(6, queryA, renamed, overrideOf(bpA, names.getValue("e3"), "c3")), pusher())
            runner.cycle(key)
            assertOpenRecordsCarryOnlyInForceCheckIds(key, open = 4, overridden = 1, step = "reopened and inserted")
            // Reopened, not re-inserted: the three bpA records, the bpB one and the new bpA one are the only rows the rule ever had.
            assertEquals(5, TestConformance.recordRows(key).size)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.values.toTypedArray(), inB)
            TestBlueprints.remove(bpA, bpB)
        }
    }
}
