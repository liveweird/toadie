package ch.nokillswit

import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The result batch's locking (`ConformanceReportWrite.kt`): ONE `lockingTransaction(LOCK_CONFORMANCE_RULES)` per batch, opened only when a
 * row passed its own bounds. A SHARE lock held on `conformance_rules` by another connection makes the batch observably WAIT
 * (`pg_locks`, no sleeps); every row is judged against the state it finds once it holds the lock, so a rule withdrawn or a record
 * closed meanwhile is seen, and a batch that needs no database never waits.
 */
class ConformanceReportConcurrencyTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private class World(
        val client: HttpClient,
        val reportKey: String,
        val bp: String,
        val name: String,
        val entityId: UInt,
        val key: String,
        val check: String,
    )

    /** One entity in the scope of one AUTOMATED rule with an open record, and a `report` key; cleans up after [block]. */
    private suspend fun ApplicationTestBuilder.withRecord(prefix: String, block: suspend (World) -> Unit) {
        runner.start(this)
        val admin = seededClient(prefix, UserRole.ADMIN)
        val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
        val bp = unique("bp-$prefix")
        val name = unique("ent-$prefix")
        val key = uniqueRuleKey()
        val check = unique("check")
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val id = admin.postJson("/api/v1/entities", runnerEntity(bp, name)).body<EntityResponse>().id
            TestConformance.service().pushRule(
                key,
                conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check),
                TestUsers.seed(uniqueEmail("$prefix-by"), "pw"),
            )
            runner.cycle(key)
            block(World(jsonClient(), reportKey, bp, name, id, key, check))
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(reportId)
        }
    }

    private fun withdrawn(world: World) = conformanceRule(
        world.key, 2, query = "MATCH (s:`${world.bp}`) RETURN s", checkId = world.check, status = "WITHDRAWN",
    )

    private fun World.body(): String =
        resultsBody("run-conc", resultRow(key, check, runner.now.get() - 1000, blueprint = bp, identifier = name))

    private suspend fun World.postBehindRuleLock(whileWaiting: suspend () -> Unit = {}): HttpResponse = coroutineScope {
        val barrier = ConformanceRulesWriteBarrier.acquire()
        val pending = async { client.postResults(reportKey, body()) }
        try {
            barrier.awaitWriters(1)
            whileWaiting()
        } finally {
            barrier.release()
        }
        withTimeout(15_000) { pending.await() }
    }

    private suspend fun HttpResponse.single(): JsonObject = answers().single()

    @Test
    fun `a batch is observed waiting for the rule lock and, finding nothing changed, stores its row`() = testApplication {
        withRecord("cf-repc-ok") { world ->
            val response = world.postBehindRuleLock()
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("ACCEPTED", response.single().statusOf())
            assertEquals(1, TestConformance.resultRows(world.key).size)
        }
    }

    @Test
    fun `a record closed while the batch waited is NOT_IN_SCOPE and nothing is stored`() = testApplication {
        withRecord("cf-repc-close") { world ->
            val response = world.postBehindRuleLock { TestConformance.closeRecord(world.key, world.entityId) }
            assertEquals("NOT_IN_SCOPE", response.single().statusOf())
            assertEquals(emptyList(), TestConformance.resultRows(world.key))
        }
    }

    @Test
    fun `a rule withdrawn ahead of the batch in the lock queue is RULE_NOT_ACTIVE and no row is written`() = testApplication {
        withRecord("cf-repc-withdrawn") { world ->
            val service = TestConformance.service()
            val response = coroutineScope {
                val barrier = ConformanceRulesWriteBarrier.acquire()
                val withdrawal = async {
                    service.pushRule(
                        world.key,
                        withdrawn(world),
                        TestUsers.seed(uniqueEmail("cf-repc-wd"), "pw"),
                    )
                }
                val pending: kotlinx.coroutines.Deferred<HttpResponse>
                try {
                    barrier.awaitWriters(1)
                    pending = async { world.client.postResults(world.reportKey, world.body()) }
                    barrier.awaitWriters(2)
                } finally {
                    barrier.release()
                }
                withTimeout(15_000) { withdrawal.await() }
                withTimeout(15_000) { pending.await() }
            }
            assertEquals("RULE_NOT_ACTIVE", response.single().statusOf())
            assertEquals(emptyList(), TestConformance.resultRows(world.key))
        }
    }

    @Test
    fun `a batch ahead of a withdrawal in the lock queue is judged against the rule it saw and keeps its row`() = testApplication {
        withRecord("cf-repc-first") { world ->
            val service = TestConformance.service()
            val response = coroutineScope {
                val barrier = ConformanceRulesWriteBarrier.acquire()
                val pending = async { world.client.postResults(world.reportKey, world.body()) }
                val withdrawal: kotlinx.coroutines.Deferred<*>
                try {
                    barrier.awaitWriters(1)
                    withdrawal = async {
                        service.pushRule(
                            world.key,
                            withdrawn(world),
                            TestUsers.seed(uniqueEmail("cf-repc-wd2"), "pw"),
                        )
                    }
                    barrier.awaitWriters(2)
                } finally {
                    barrier.release()
                }
                withTimeout(15_000) { withdrawal.await() }
                withTimeout(15_000) { pending.await() }
            }
            assertEquals("ACCEPTED", response.single().statusOf())
            assertEquals(1, TestConformance.resultRows(world.key).size, "the withdrawal never rewrites an earlier result")
        }
    }

    @Test
    fun `a batch of invalid rows and a request-level 400 never wait for the rule lock`() = testApplication {
        withRecord("cf-repc-bad") { world ->
            val barrier = ConformanceRulesWriteBarrier.acquire()
            try {
                val invalid = withTimeout(5_000) {
                    world.client.postResults(
                        world.reportKey,
                        resultsBody(
                            "run-bad",
                            resultRow(
                            world.key, world.check, runner.now.get() - 1000, "MAYBE", blueprint = world.bp, identifier = world.name,
                        ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, invalid.status)
                assertEquals("INVALID", invalid.single().statusOf())
                val malformed = withTimeout(5_000) { world.client.postResults(world.reportKey, "{") }
                assertEquals(HttpStatusCode.BadRequest, malformed.status)
            } finally {
                barrier.release()
            }
            assertEquals(emptyList(), TestConformance.resultRows(world.key))
        }
    }
}
