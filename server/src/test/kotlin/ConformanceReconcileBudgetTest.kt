package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.conformance.ConformanceReconciler
import ch.nokillswit.conformance.CycleResult
import ch.nokillswit.conformance.REFRESH_TEAMS_SQL
import ch.nokillswit.conformance.cycleBudgetFor
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.ScopeMember
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The reconcile cycle's wall-clock budget, the failure backoff and the set-based team refresh (2.43.0,
 * `conformance/ConformanceReconciler.kt`), driven by `runCycle`/`turn` on an injected clock. The budget is spent through the
 * `beforeRule` seam (it moves the clock), so nothing sleeps. Every test mints its own rule keys and cleans up.
 */
class ConformanceReconcileBudgetTest {
    private val clock = AtomicLong(1_000)

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun HttpClient.createEntity(bp: String, id: String): UInt =
        postJson("/api/v1/entities", runnerEntity(bp, id)).also { assertEquals(HttpStatusCode.Created, it.status) }
            .body<EntityResponse>().id

    private suspend fun pushAll(keys: List<String>, bp: String, by: UInt) =
        keys.forEach { TestConformance.service().pushRule(it, conformanceRule(it, query = "MATCH (s:`$bp`) RETURN s"), by) }

    private suspend fun stamp(key: String) = TestConformance.service().readRule(key)?.lastReconciledAt

    @Test
    fun `the budget derives from the interval and never exceeds its ceiling`() {
        assertEquals(30_000, cycleBudgetFor(900_000))
        assertEquals(30_000, cycleBudgetFor(60_000), "the smallest configurable interval gives the ceiling exactly")
        assertEquals(1_250, cycleBudgetFor(2_500))
    }

    @Test
    fun `a cycle stops when its budget is spent and the next one starts with the rules it skipped, ahead of a never-stamped rule`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("cb-budget", UserRole.ADMIN)
            val by = TestUsers.seed(uniqueEmail("cb-budget-by"), "pw")
            val bp = unique("bp-cb-budget")
            val name = unique("ent-cb-budget")
            val keys = List(3) { uniqueRuleKey() }
            // Sorts FIRST in the database order (`last_reconciled_at` NULLS FIRST, then key) and never gets stamped (its query is invalid):
            // only the carry-over can put the skipped rules ahead of it.
            val bad = "ADR-0" + (10_000_000..99_999_999).random()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                admin.createEntity(bp, name)
                pushAll(keys, bp, by)
                TestConformance.service().pushRule(bad, conformanceRule(bad, query = "MATCH (s:`no-such-$bp`) RETURN s"), by)
                val reconciler = ConformanceReconciler(
                    sharedDatabaseForTests(), TestEntities.service, 5000, clock::get, intervalMillis = 900_000, cycleBudgetMillis = 1_000,
                )
                // Every rule of ours "takes" five seconds against a one-second budget: each cycle reaches exactly one rule.
                val attempted = mutableListOf<String>()
                reconciler.beforeRule = { attempted += it; clock.addAndGet(5_000) }
                clock.set(10_000)
                val all = (keys + bad).toSet()

                assertEquals(CycleResult.COMPLETED, reconciler.runCycle(all))
                assertEquals(listOf(bad), attempted, "the first rule always runs, the budget is spent after it")
                assertNull(stamp(bad), "an invalid scope is never a reconciliation: it stays first in the database order")
                keys.forEach { assertNull(stamp(it)) }

                // Without the carry-over ordering `bad` would be attempted first again, every cycle. The skipped rules go in the order
                // they were skipped, which was the database order of cycle one: the keys ascending.
                repeat(3) { assertEquals(CycleResult.COMPLETED, reconciler.runCycle(all)) }
                assertEquals(keys.sorted(), attempted.drop(1), "the next three cycles reached the three skipped rules in turn")
                keys.forEach { assertNotEquals(null, stamp(it)) }
                assertEquals(1, TestConformance.openRecordCount(attempted[1]))
            } finally {
                TestConformance.purge(bad, *keys.toTypedArray())
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `the loop schedules the rules a cut cycle skipped as a keyed continuation after the retry base`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cb-loop", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cb-loop-by"), "pw")
        val bp = unique("bp-cb-loop")
        val name = unique("ent-cb-loop")
        val keys = List(3) { uniqueRuleKey() }
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.createEntity(bp, name)
            val loop = ConformanceReconciler(
                sharedDatabaseForTests(), TestEntities.service, 5000, clock::get, intervalMillis = 900_000, retryBaseMillis = 100,
                cycleBudgetMillis = 1_000,
            )
            clock.set(10_000)
            loop.turn() // the first turn is the full cycle (no rule of ours yet; the clock does not move for foreign rules)
            pushAll(keys, bp, by)
            val attempted = mutableListOf<String>()
            loop.beforeRule = { if (it in keys) { attempted += it; clock.addAndGet(5_000) } }
            keys.forEach { loop.requestReconcile(it) }

            clock.set(20_000)
            loop.turn()
            assertEquals(1, attempted.size)
            assertEquals(100, loop.waitMillis(), "two rules were skipped: their keyed cycle follows after the retry base")
            loop.turn()
            assertEquals(1, attempted.size, "the continuation is not due yet")
            clock.addAndGet(100)
            loop.turn()
            assertEquals(2, attempted.size)
            assertEquals(100, loop.waitMillis(), "one rule is still skipped")
            clock.addAndGet(100)
            loop.turn()
            assertEquals(keys.toSet(), attempted.toSet())
            assertEquals(3, attempted.size)
            assertEquals(910_000 - clock.get(), loop.waitMillis(), "nothing is carried over: the next sleep is the full-cycle deadline")
        } finally {
            TestConformance.purge(*keys.toTypedArray())
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a failed or skipped continuation keeps the retry backoff instead of snapping back to the retry base`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cb-cont", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cb-cont-by"), "pw")
        val bp = unique("bp-cb-cont")
        val name = unique("ent-cb-cont")
        val keys = List(3) { uniqueRuleKey() }
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.createEntity(bp, name)
            val tuned = TestEntities.tunedService(queryPermits = 1)
            val loop = ConformanceReconciler(
                sharedDatabaseForTests(), tuned, 5000, clock::get, intervalMillis = 900_000, retryBaseMillis = 1_000,
                cycleBudgetMillis = 1_000,
            )
            clock.set(10_000)
            loop.turn() // the first turn is the full cycle
            pushAll(keys, bp, by)
            val attempted = mutableListOf<String>()
            loop.beforeRule = { if (it in keys) { attempted += it; clock.addAndGet(5_000) } }
            keys.forEach { loop.requestReconcile(it) }
            clock.set(20_000)
            loop.turn()
            assertEquals(1, attempted.size)
            assertEquals(1_000, loop.waitMillis(), "the continuation follows after the retry base (the clock is now 25000)")

            // The continuation finds no free permit: SKIPPED twice, and the backoff doubles (1 s, 2 s) rather than snapping back to 1 s.
            assertTrue(tuned.querySlots.tryAcquire(), "hold the only permit")
            clock.set(26_000)
            loop.turn()
            assertEquals(1_000, loop.waitMillis())
            clock.set(27_000)
            loop.turn()
            assertEquals(2_000, loop.waitMillis(), "the second skip waits two seconds: the carry-over does not lower the retry")
            tuned.querySlots.release()
            clock.set(28_999)
            loop.turn()
            assertEquals(1, attempted.size, "not due before the backoff has passed")
            clock.set(29_000)
            loop.turn()
            assertEquals(2, attempted.size, "then the continuation runs")
        } finally {
            TestConformance.purge(*keys.toTypedArray())
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `an own-request ledger refusal on carried rules backs them off and schedules no keyed cycle until the backoff has passed`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("cb-own", UserRole.ADMIN)
            val by = TestUsers.seed(uniqueEmail("cb-own-by"), "pw")
            val bp = unique("bp-cb-own")
            val name = unique("ent-cb-own")
            val keys = List(3) { uniqueRuleKey() }
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                admin.createEntity(bp, name)
                val loop = ConformanceReconciler(
                    sharedDatabaseForTests(), TestEntities.service, 5000, clock::get, intervalMillis = 900_000, retryBaseMillis = 1_000,
                    cycleBudgetMillis = 1_000,
                )
                clock.set(10_000)
                loop.turn()
                val fullDeadline = 910_000L
                pushAll(keys, bp, by)
                val attempted = mutableListOf<String>()
                val spend = AtomicBoolean(true)
                loop.beforeRule = { if (it in keys) { attempted += it; if (spend.get()) clock.addAndGet(5_000) } }
                keys.forEach { loop.requestReconcile(it) }
                clock.set(20_000)
                loop.turn() // one rule reached, two carried
                assertEquals(1, attempted.size)
                assertEquals(1_000, loop.waitMillis())

                // The continuation's workspace load is refused for its own size: every due rule fails and is backed off.
                loop.workspaceFault = { throw ReadBudgetExceeded(ownRequest = true, requested = 1) }
                clock.set(26_000)
                loop.turn()
                assertEquals(1, attempted.size, "the refused load reached no rule")
                assertEquals(
                    2,
                    keys.count { TestConformance.service().readRule(it)?.scopeHealth == "SCOPE_EVALUATION_FAILED" },
                    "both carried rules are marked failed",
                )
                assertEquals(fullDeadline - 26_000, loop.waitMillis(), "no keyed cycle is scheduled: only the full-cycle deadline remains")
                clock.set(30_000)
                loop.turn()
                assertEquals(1, attempted.size, "nothing runs while only the backoff governs the carried rules")

                // The full cycle finds their backoff expired and evaluates them again.
                loop.workspaceFault = null
                spend.set(false)
                clock.set(fullDeadline)
                loop.turn()
                assertEquals(keys.toSet(), attempted.toSet())
            } finally {
                TestConformance.purge(*keys.toTypedArray())
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `an entity-write wake never runs a full cycle early while a failed full cycle is backing off`() = testApplication {
        usePostgresTestcontainer()
        val by = TestUsers.seed(uniqueEmail("cb-wakeblock-by"), "pw")
        val key = uniqueRuleKey()
        val tuned = TestEntities.tunedService(queryPermits = 1)
        val loop = ConformanceReconciler(
            sharedDatabaseForTests(), tuned, 5000, clock::get, intervalMillis = 900_000, retryBaseMillis = 1_000, wakeSpacingMillis = 100,
        )
        try {
            // An ACTIVE rule, so a cycle needs the workspace and with it the only permit.
            TestConformance.service().pushRule(key, conformanceRule(key), by)
            clock.set(10_000)
            // The first (full) cycle finds no free permit: SKIPPED, retried after the base backoff.
            assertTrue(tuned.querySlots.tryAcquire())
            loop.turn()
            assertEquals(0, loop.fullCycleCount)
            tuned.querySlots.release()

            loop.requestReconcileAll()
            clock.set(10_500)
            loop.turn()
            assertEquals(0, loop.fullCycleCount, "the spacing has passed, but the full retry is still backing off")
            assertEquals(500, loop.waitMillis(), "the loop sleeps until the retry, not until the wake")
            clock.set(11_000)
            loop.turn()
            assertEquals(1, loop.fullCycleCount, "the retry runs on time and takes the pending write with it")
            loop.turn()
            assertEquals(1, loop.fullCycleCount, "the wake flag was consumed by that full cycle")
        } finally {
            TestConformance.purge(key)
        }
    }

    @Test
    fun `a rule that failed is skipped with a doubling backoff, and a push or a success resets it`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cb-backoff", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cb-backoff-by"), "pw")
        val bp = unique("bp-cb-backoff")
        val name = unique("ent-cb-backoff")
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.createEntity(bp, name)
            val service = TestConformance.service()
            service.pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s"), by)
            // While `failing`, the query clock jumps ten seconds on every read: the first checkpoint trips the deadline.
            val failing = AtomicBoolean(true)
            val ticks = AtomicLong(0)
            val entities = TestEntities.tunedService(
                queryClock = { if (failing.get()) ticks.addAndGet(10_000_000_000L) else System.nanoTime() },
            )
            val reconciler = ConformanceReconciler(
                sharedDatabaseForTests(), entities, 5000, clock::get, intervalMillis = 100_000, retryBaseMillis = 1_000,
            )
            val attempts = AtomicInteger()
            reconciler.beforeRule = { if (it == key) attempts.incrementAndGet() }
            suspend fun runAt(at: Long): Int {
                clock.set(at)
                assertEquals(CycleResult.COMPLETED, reconciler.runCycle(setOf(key)))
                return attempts.get()
            }

            assertEquals(1, runAt(10_000), "the first failure")
            assertEquals("SCOPE_EVALUATION_FAILED", service.readRule(key)?.scopeHealth)
            assertEquals(1, runAt(10_999), "backed off for the base: not evaluated again")
            assertEquals("SCOPE_EVALUATION_FAILED", service.readRule(key)?.scopeHealth, "its health stays visible while skipped")
            assertNull(stamp(key), "a failed evaluation is not a reconciliation")
            assertEquals(2, runAt(11_000), "retried once the base has passed (the second failure doubles the wait)")
            assertEquals(2, runAt(12_999))
            assertEquals(3, runAt(13_000))
            assertEquals(3, runAt(16_999), "the third failure waits four seconds")

            // A push (the route calls requestReconcile) resets the backoff at once.
            reconciler.requestReconcile(key)
            assertEquals(4, runAt(16_999))
            // A push of a NEW revision does too: the backoff belongs to the revision that failed.
            service.pushRule(key, conformanceRule(key, 2, query = "MATCH (s:`$bp`) RETURN s"), by)
            assertEquals(5, runAt(17_000))

            // A success clears it; the next failure starts again from the base, not from the doubled wait.
            failing.set(false)
            assertEquals(6, runAt(100_000).also { assertNull(service.readRule(key)?.scopeHealth) })
            failing.set(true)
            assertEquals(7, runAt(100_001), "after a success the backoff is gone")
            assertEquals(7, runAt(100_500))
            assertEquals(8, runAt(101_001), "the first failure again waited only the base")
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the backoff never waits longer than the interval`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cb-cap", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cb-cap-by"), "pw")
        val bp = unique("bp-cb-cap")
        val name = unique("ent-cb-cap")
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            admin.createEntity(bp, name)
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s"), by)
            val ticks = AtomicLong(0)
            val entities = TestEntities.tunedService(queryClock = { ticks.addAndGet(10_000_000_000L) })
            val reconciler = ConformanceReconciler(
                sharedDatabaseForTests(), entities, 5000, clock::get, intervalMillis = 2_500, retryBaseMillis = 1_000,
            )
            val attempts = AtomicInteger()
            reconciler.beforeRule = { if (it == key) attempts.incrementAndGet() }
            suspend fun runAt(at: Long): Int {
                clock.set(at)
                reconciler.runCycle(setOf(key))
                return attempts.get()
            }
            assertEquals(1, runAt(10_000)) // the first failure waits 1000
            assertEquals(2, runAt(11_000)) // the second waits 2000
            assertEquals(3, runAt(13_000)) // the third would wait 4000, the interval caps it at 2500
            assertEquals(3, runAt(15_499))
            assertEquals(4, runAt(15_500), "capped at the interval: an uncapped doubling would still be skipped here")
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    // -- The set-based team refresh -----------------------------------------------------------------------------

    @Test
    fun `a team rename refreshes every stayer's stored team, through one statement`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cb-team", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cb-team-by"), "pw")
        val bp = unique("bp-cb-team")
        val teamA = unique("team-cb-a")
        val teamB = unique("team-cb-b")
        val names = List(25) { unique("ent-cb-t$it") }
        val key = uniqueRuleKey()
        try {
            admin.postJson(
                "/api/v1/blueprints",
                BlueprintRequest(
                    identifier = bp,
                    title = "T",
                    schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "string"))),
                    ownership = OwnershipDefinition(type = "Direct"),
                ),
            )
            admin.postJson("/api/v1/entities", EntityRequest(SYSTEM_TEAM_BLUEPRINT, teamA, teamA))
            admin.postJson("/api/v1/entities", EntityRequest(SYSTEM_TEAM_BLUEPRINT, teamB, teamB))
            val ids = names.map { name ->
                admin.postJson("/api/v1/entities", EntityRequest(bp, name, "T", team = JsonPrimitive(teamA)))
                    .also { assertEquals(HttpStatusCode.Created, it.status) }.body<EntityResponse>().id
            }
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s"), by)
            val reconciler = ConformanceReconciler(sharedDatabaseForTests(), TestEntities.service, 5000, clock::get)
            assertEquals(CycleResult.COMPLETED, reconciler.runCycle(setOf(key)))
            assertEquals(setOf("""["$teamA"]"""), TestConformance.recordRows(key).map { it.team }.toSet())

            // Every member moves to team B: the cycle refreshes all 25 stored teams and opens no second record.
            names.forEachIndexed { i, name ->
                assertEquals(
                    HttpStatusCode.NoContent,
                    admin.putJson("/api/v1/entities/${ids[i]}", EntityRequest(bp, name, "T", team = JsonPrimitive(teamB))).status,
                )
            }
            assertEquals(CycleResult.COMPLETED, reconciler.runCycle(setOf(key)))
            val rows = TestConformance.recordRows(key)
            assertEquals(25, rows.size, "a team change is a refresh, not a new record")
            assertEquals(setOf("""["$teamB"]"""), rows.map { it.team }.toSet())
            assertTrue(rows.all { it.leftAt == null })

            // The statement itself: ONE exec updates all of them (its RETURNING answers one row each) and a second pass finds nothing
            // distinct. Constant text: no per-member list is ever spliced in.
            val members = ids.map { ScopeMember(it, bp, "x", "T", listOf(teamA)) }
            assertFalse(REFRESH_TEAMS_SQL.contains(" IN ("), "the member list travels as one jsonb parameter")
            val ruleId = TestConformance.ruleId(key)!!
            val updated = suspendTransaction(sharedDatabaseForTests()) { reconciler.refreshStayerTeams(ruleId, members) }
            assertEquals(25, updated)
            assertEquals(setOf("""["$teamA"]"""), TestConformance.recordRows(key).map { it.team }.toSet())
            val again = suspendTransaction(sharedDatabaseForTests()) { reconciler.refreshStayerTeams(ruleId, members) }
            assertEquals(0, again, "an unchanged team is never rewritten (IS DISTINCT FROM)")
            val none = suspendTransaction(sharedDatabaseForTests()) { reconciler.refreshStayerTeams(ruleId, emptyList()) }
            assertEquals(0, none)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray(), teamA, teamB)
            TestBlueprints.remove(bp)
        }
    }
}
