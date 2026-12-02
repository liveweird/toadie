package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.conformance.ConformanceReconciler
import ch.nokillswit.conformance.ConformanceReconcilerKey
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The entity-write wake of the conformance reconciler (2.43.0, `ConformanceReconciler.requestReconcileAll`): a committed entity or
 * blueprint write sets ONE flag, the loop runs a full cycle at least [wakeSpacing] after the last cycle ended, and a write that commits
 * mid-cycle re-arms it. The end-to-end case proves it through the real loop and the real services with a 900 s periodic interval, so
 * only the wake can have reconciled; the schedule cases drive `turn()` by hand on an injected clock (no sleeps).
 */
class ConformanceWakeTest {
    private val wakeSpacing = 5_000L
    private val clock = AtomicLong(1_000)

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun awaitTrue(what: String, condition: suspend () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            delay(50)
        }
        error("never reached within the deadline: $what")
    }

    @Test
    fun `an entity created with a repository reaches due, the records and a by-repository result through the wake alone`() {
        val runner = RunnerApp(firstCycleDelayMillis = 0, wakeSpacingMillis = 0)
        runBlocking {
            testApplication {
                runner.start(this)
                val admin = seededClient("cf-wake", UserRole.ADMIN)
                val client = jsonClient()
                val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
                val by = TestUsers.seed(uniqueEmail("cf-wake-by"), "pw")
                val reconciler = runner.app.attributes[ConformanceReconcilerKey]
                val bp = unique("bp-cf-wake")
                val name = unique("ent-cf-wake")
                val key = uniqueRuleKey()
                val check = unique("check")
                val repository = uniqueRepository()
                val service = TestConformance.service()
                try {
                    awaitTrue("the first full cycle") { reconciler.fullCycleCount >= 1 }
                    admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                    service.pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), by)
                    reconciler.requestReconcile(key) // what the push route does
                    awaitTrue("the pushed rule reconciled") { service.readRule(key)?.lastReconciledAt != null }
                    assertEquals(0, TestConformance.openRecordCount(key), "no entity is in scope yet")

                    // From here the periodic cycle (900 s) cannot run: only the entity's wake can open the record and index the address.
                    val created = admin.postJson("/api/v1/entities", runnerEntity(bp, name, repository))
                    assertEquals(HttpStatusCode.Created, created.status)
                    awaitTrue("the entity in /due") {
                        val due = client.getDue(reportKey, "?checkId=$check")
                        due.status == HttpStatusCode.OK &&
                            due.jsonObject().getValue("items").jsonArray.any {
                                it.jsonObject.getValue("entity").jsonObject.text("identifier") == name
                            }
                    }
                    assertEquals(1, TestConformance.openRecordCount(key))
                    val posted = client.postResults(
                        reportKey,
                        resultsBody("wake-1", resultRow(key, check, runner.now.get() - 1000, repository = repository)),
                    )
                    assertEquals(listOf("ACCEPTED"), posted.answers().map { it.statusOf() }, "the repository address is indexed")
                } finally {
                    TestConformance.purge(key)
                    TestEntities.remove(name)
                    TestBlueprints.remove(bp)
                    TestIntegrationClients.service.revoke(reportId)
                }
            }
        }
    }

    private fun loop() = ConformanceReconciler(
        sharedDatabaseForTests(), TestEntities.service, 5000, clock::get, intervalMillis = 900_000, retryBaseMillis = 100,
        wakeSpacingMillis = wakeSpacing,
    )

    @Test
    fun `a thousand writes make one cycle, never sooner than the spacing after the last cycle, and a write mid-cycle re-arms it`() =
        testApplication {
            usePostgresTestcontainer()
            val loop = loop()
            clock.set(10_000)
            loop.turn() // the very first turn is the full cycle
            assertEquals(1, loop.fullCycleCount)
            assertEquals(900_000, loop.waitMillis(), "nothing is waiting: the next sleep is the interval")

            repeat(1000) { loop.requestReconcileAll() }
            clock.set(12_000)
            loop.turn()
            assertEquals(1, loop.fullCycleCount, "inside the spacing nothing runs")
            assertEquals(3_000, loop.waitMillis(), "the loop sleeps until the spacing has passed")
            clock.set(15_000)
            loop.turn()
            assertEquals(2, loop.fullCycleCount, "a thousand writes, one cycle")
            loop.turn()
            assertEquals(2, loop.fullCycleCount, "the flag was taken: no second cycle for the same writes")
            assertEquals(900_000, loop.waitMillis())

            // A write that commits while a cycle runs may be missing from its workspace: it must re-arm the wake.
            val armed = AtomicBoolean(true)
            loop.cycleFault = { if (armed.getAndSet(false)) loop.requestReconcileAll() }
            loop.requestReconcileAll()
            clock.set(20_000)
            loop.turn()
            assertEquals(3, loop.fullCycleCount)
            loop.turn()
            assertEquals(3, loop.fullCycleCount, "the mid-cycle write waits for the spacing")
            assertEquals(5_000, loop.waitMillis())
            clock.set(25_000)
            loop.turn()
            assertEquals(4, loop.fullCycleCount, "and then gets its own cycle")
        }

    @Test
    fun `an entity write calls the hook once, after its commit, and a refused or absent write calls nothing`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("cf-wake-hook"), "pw")
        val bp = unique("bp-cf-hook")
        val name = unique("ent-cf-hook")
        val calls = AtomicInteger()
        // What a SEPARATE transaction sees of the row when the hook fires: proof that the hook runs after the commit, not inside it.
        val activeAtHook = mutableListOf<Boolean>()
        val entities = TestEntities.tunedService(
            onWriteCommitted = {
                calls.incrementAndGet()
                activeAtHook += runBlocking { TestEntities.rawRows().any { it.identifier == name && !it.markedAsDeleted } }
            },
        )
        val blueprintCalls = AtomicInteger()
        val blueprints = BlueprintService(sharedDatabaseForTests(), onWriteCommitted = { blueprintCalls.incrementAndGet() })
        try {
            blueprints.create(BlueprintRequest(identifier = bp, title = "T", schema = BlueprintSchema()), owner)
            assertEquals(1, blueprintCalls.get())
            assertFailsWith<io.ktor.server.plugins.BadRequestException> {
                blueprints.create(BlueprintRequest(identifier = "_$bp", title = "T", schema = BlueprintSchema()), owner)
            }
            assertEquals(1, blueprintCalls.get(), "a refused blueprint write wakes nothing")

            val created = entities.create(EntityRequest(blueprint = bp, identifier = name, title = "T"), owner)
            assertEquals(1, calls.get())
            assertFailsWith<io.ktor.server.plugins.BadRequestException> {
                entities.create(EntityRequest(blueprint = "no-such-$bp", identifier = name, title = "T"), owner)
            }
            assertEquals(1, calls.get(), "a refused write rolled back: no wake")
            assertEquals(1, entities.update(created.id, EntityRequest(blueprint = bp, identifier = name, title = "T2"), owner).affected)
            assertEquals(2, calls.get())
            assertEquals(1, entities.delete(created.id, owner).affected)
            assertEquals(3, calls.get())
            assertEquals(listOf(true, true, false), activeAtHook, "create and update were visible, the delete was committed, at the hook")
            // Nothing was written: a missing id answers `affected = 0` and wakes nothing.
            assertEquals(0, entities.update(2_000_000_000u, EntityRequest(blueprint = bp, identifier = name, title = "T"), owner).affected)
            assertEquals(0, entities.delete(2_000_000_000u, owner).affected)
            assertEquals(0, entities.delete(created.id, owner).affected)
            assertEquals(3, calls.get(), "a 404 wakes nothing")
            assertEquals(1, blueprints.delete(TestBlueprints.rawRows().first { it.identifier == bp }.id).affected)
            assertEquals(2, blueprintCalls.get())
        } finally {
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }
}
