package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintResponse
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.conformance.ConformanceReconciler
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The reconciler (`conformance/ConformanceReconciler.kt`) over the shared container, driven by calling `runCycle` directly with an
 * injected clock — no loop, no sleeps. Membership moves by editing entities or by pushing the rule at a higher revision with another
 * query. Every test mints unique rule keys and `bp-cr-*` blueprints, restricts its cycles to its own keys and cleans up in `finally`.
 */
class ConformanceReconcilerTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private val clock = AtomicLong(1_000)

    private fun reconciler(
        entities: ch.nokillswit.entities.EntityService = TestEntities.service,
        maxScope: Int = 5000,
    ) = ConformanceReconciler(sharedDatabaseForTests(), entities, maxScope, clock = clock::get)

    private fun blueprint(id: String, withTier: Boolean = true) = BlueprintRequest(
        identifier = id,
        title = "T",
        schema = BlueprintSchema(
            properties = buildMap {
                put("name", PropertyDefinition(type = "string"))
                if (withTier) put("tier", PropertyDefinition(type = "string"))
            },
        ),
        ownership = OwnershipDefinition(type = "Direct"),
    )

    private fun entity(bp: String, id: String, tier: String?, team: Any? = null) = EntityRequest(
        blueprint = bp,
        identifier = id,
        title = "Title $id",
        team = when (team) {
            null -> null
            is String -> JsonPrimitive(team)
            else -> JsonArray((team as List<*>).map { JsonPrimitive(it as String) })
        },
        properties = buildJsonObject { if (tier != null) put("tier", tier) },
    )

    private suspend fun HttpClient.createBlueprint(request: BlueprintRequest): UInt =
        postJson("/api/v1/blueprints", request).also { assertEquals(HttpStatusCode.Created, it.status) }.body<BlueprintResponse>().id

    private suspend fun HttpClient.createEntity(request: EntityRequest): UInt =
        postJson("/api/v1/entities", request).also { assertEquals(HttpStatusCode.Created, it.status) }
            .body<ch.nokillswit.entities.EntityResponse>().id

    private suspend fun HttpClient.retier(entityId: UInt, request: EntityRequest) =
        assertEquals(HttpStatusCode.NoContent, putJson("/api/v1/entities/$entityId", request).status)

    private suspend fun service() = TestConformance.service()

    private suspend fun pushQuery(key: String, revision: Long, query: String, by: UInt, status: String = "ACTIVE") =
        service().pushRule(key, conformanceRule(key, revision, query, status), by)

    private suspend fun open(key: String): Set<UInt> =
        TestConformance.recordRows(key).filter { it.leftAt == null }.map { it.entityId }.toSet()

    // -- Membership ---------------------------------------------------------------------------------

    @Test
    fun `entities enter and leave a scope and a returning entity reopens its empty record`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-enter", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-enter-by"), "pw")
        val bp = unique("bp-cr-enter")
        val names = List(3) { unique("ent-cr-$it") }
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            val ids = listOf(
                client.createEntity(entity(bp, names[0], "a")),
                client.createEntity(entity(bp, names[1], "a")),
                client.createEntity(entity(bp, names[2], "b")),
            )
            pushQuery(key, 1, "MATCH (s:`$bp`) WHERE s.tier = 'a' RETURN s", by)
            assertNull(service().readRule(key)?.lastReconciledAt, "a pushed rule has not been reconciled")

            clock.set(2_000)
            reconciler().runCycle(setOf(key))
            assertEquals(setOf(ids[0], ids[1]), open(key))
            assertEquals(2_000, service().readRule(key)?.lastReconciledAt)
            assertEquals(listOf(2_000L, 2_000L), TestConformance.recordRows(key).map { it.enteredAt })

            // e1 drops out, e2 joins; e0 stays and keeps its original record.
            client.retier(ids[1], entity(bp, names[1], "b"))
            client.retier(ids[2], entity(bp, names[2], "a"))
            clock.set(3_000)
            reconciler().runCycle(setOf(key))
            assertEquals(setOf(ids[0], ids[2]), open(key))
            val afterLeave = TestConformance.recordRows(key)
            assertEquals(3, afterLeave.size)
            assertEquals(2_000, afterLeave.first { it.entityId == ids[0] }.enteredAt, "a stayer keeps its record")
            assertEquals(3_000, afterLeave.first { it.entityId == ids[1] }.leftAt)

            // e1 returns: its closed record holds no result, so it is REOPENED (same id, a fresh entered_at) - no new row. A record that
            // holds a result is never reopened (`ConformanceRecordReopenTest`).
            val closedId = afterLeave.first { it.entityId == ids[1] }.id
            client.retier(ids[1], entity(bp, names[1], "a"))
            clock.set(4_000)
            reconciler().runCycle(setOf(key))
            assertEquals(setOf(ids[0], ids[1], ids[2]), open(key))
            val returned = TestConformance.recordRows(key).filter { it.entityId == ids[1] }
            assertEquals(listOf(closedId), returned.map { it.id })
            assertEquals(listOf<Long?>(null), returned.map { it.leftAt })
            assertEquals(4_000, returned.single().enteredAt)
            assertEquals(3, TestConformance.recordRows(key).size)

            // An unchanged workspace changes no record.
            val before = TestConformance.recordRows(key)
            clock.set(5_000)
            reconciler().runCycle(setOf(key))
            assertEquals(before, TestConformance.recordRows(key))
            assertEquals(5_000, service().readRule(key)?.lastReconciledAt)

            // A soft-deleted entity leaves the workspace and so the scope.
            TestEntities.remove(names[0])
            clock.set(6_000)
            reconciler().runCycle(setOf(key))
            assertFalse(ids[0] in open(key))
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a stayer's stored team list is refreshed, the whole list kept`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-team", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-team-by"), "pw")
        val bp = unique("bp-cr-team")
        val name = unique("ent-cr-team")
        val teamA = unique("team-cr-a")
        val teamB = unique("team-cr-b")
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            client.postJson("/api/v1/entities", EntityRequest(SYSTEM_TEAM_BLUEPRINT, teamA, teamA))
            client.postJson("/api/v1/entities", EntityRequest(SYSTEM_TEAM_BLUEPRINT, teamB, teamB))
            val id = client.createEntity(entity(bp, name, "a", team = listOf(teamA, teamB)))
            pushQuery(key, 1, "MATCH (s:`$bp`) RETURN s", by)

            reconciler().runCycle(setOf(key))
            assertEquals("""["$teamA","$teamB"]""", TestConformance.recordRows(key).single().team)

            client.retier(id, entity(bp, name, "a", team = teamB))
            reconciler().runCycle(setOf(key))
            val rows = TestConformance.recordRows(key)
            assertEquals(1, rows.size, "a team change is a refresh, not a new record")
            assertEquals("""["$teamB"]""", rows.single().team)
            assertNull(rows.single().leftAt)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name, teamA, teamB)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `an inactive rule is never reconciled`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-inactive", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-inactive-by"), "pw")
        val bp = unique("bp-cr-inactive")
        val name = unique("ent-cr-inactive")
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            client.createEntity(entity(bp, name, "a"))
            pushQuery(key, 1, "MATCH (s:`$bp`) RETURN s", by, status = "EXPIRED")
            reconciler().runCycle(setOf(key))
            assertTrue(TestConformance.recordRows(key).isEmpty())
            assertNull(service().readRule(key)?.lastReconciledAt)

            // Reactivated: reconciled again. Then withdrawn: its records close and a cycle opens nothing.
            pushQuery(key, 2, "MATCH (s:`$bp`) RETURN s", by)
            reconciler().runCycle(setOf(key))
            assertEquals(1, TestConformance.openRecordCount(key))
            pushQuery(key, 3, "MATCH (s:`$bp`) RETURN s", by, status = "WITHDRAWN")
            reconciler().runCycle(setOf(key))
            assertEquals(0, TestConformance.openRecordCount(key))
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    // -- Health ---------------------------------------------------------------------------------------

    @Test
    fun `a scope that more than halves is SCOPE_DROPPED but still changes, an empty one is SCOPE_EMPTY`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-drop", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-drop-by"), "pw")
        val bp = unique("bp-cr-drop")
        val names = List(4) { unique("ent-cr-d$it") }
        val keepOne = uniqueRuleKey()
        val keepTwo = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            val tiers = listOf("x", "y", "z", "z")
            names.forEachIndexed { index, name -> client.createEntity(entity(bp, name, tiers[index])) }
            val all = "MATCH (s:`$bp`) RETURN s"
            pushQuery(keepOne, 1, all, by)
            pushQuery(keepTwo, 1, all, by)
            reconciler().runCycle(setOf(keepOne, keepTwo))
            assertEquals(4, TestConformance.openRecordCount(keepOne))
            assertNull(service().readRule(keepOne)?.scopeHealth)

            // 4 -> 1: more than halved. Flagged, informational: the membership still shrank.
            pushQuery(keepOne, 2, "MATCH (s:`$bp`) WHERE s.tier = 'x' RETURN s", by)
            reconciler().runCycle(setOf(keepOne))
            assertEquals("SCOPE_DROPPED", service().readRule(keepOne)?.scopeHealth)
            assertEquals(1, TestConformance.openRecordCount(keepOne))

            // The next cycle over an unchanged scope is no longer a drop.
            reconciler().runCycle(setOf(keepOne))
            assertNull(service().readRule(keepOne)?.scopeHealth)

            // 4 -> 2 is exactly half: not a drop.
            pushQuery(keepTwo, 2, "MATCH (s:`$bp`) WHERE s.tier = 'z' RETURN s", by)
            reconciler().runCycle(setOf(keepTwo))
            assertNull(service().readRule(keepTwo)?.scopeHealth)
            assertEquals(2, TestConformance.openRecordCount(keepTwo))

            // 2 -> 0 is EMPTY, not DROPPED, and closes the records (an evaluated empty scope is a real answer).
            pushQuery(keepTwo, 3, "MATCH (s:`$bp`) WHERE s.tier = 'nobody' RETURN s", by)
            reconciler().runCycle(setOf(keepTwo))
            assertEquals("SCOPE_EMPTY", service().readRule(keepTwo)?.scopeHealth)
            assertEquals(0, TestConformance.openRecordCount(keepTwo))
            assertNotNull(service().readRule(keepTwo)?.lastReconciledAt)
        } finally {
            TestConformance.purge(keepOne, keepTwo)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a scope beyond maxScope is SCOPE_TOO_LARGE and keeps the previous membership`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-large", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-large-by"), "pw")
        val bp = unique("bp-cr-large")
        val names = List(3) { unique("ent-cr-l$it") }
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            names.forEachIndexed { index, name -> client.createEntity(entity(bp, name, if (index < 2) "a" else "b")) }
            pushQuery(key, 1, "MATCH (s:`$bp`) WHERE s.tier = 'a' RETURN s", by)
            reconciler(maxScope = 2).runCycle(setOf(key))
            assertEquals(2, TestConformance.openRecordCount(key))
            val stamped = service().readRule(key)?.lastReconciledAt

            // Widened to 3 entities with a cap of 2: nothing changes but the health.
            pushQuery(key, 2, "MATCH (s:`$bp`) RETURN s", by)
            clock.set(9_000)
            reconciler(maxScope = 2).runCycle(setOf(key))
            assertEquals("SCOPE_TOO_LARGE", service().readRule(key)?.scopeHealth)
            assertEquals(2, TestConformance.openRecordCount(key), "the previous membership is kept")
            assertEquals(2, TestConformance.recordRows(key).size)
            assertNull(service().readRule(key)?.lastReconciledAt, "the amended scope has not been reconciled")
            assertNotNull(stamped)

            // With room again it reconciles and the health clears.
            reconciler(maxScope = 3).runCycle(setOf(key))
            assertNull(service().readRule(key)?.scopeHealth)
            assertEquals(3, TestConformance.openRecordCount(key))
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a query that stops validating is SCOPE_INVALID and keeps its membership`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-invalid", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-invalid-by"), "pw")
        val bp = unique("bp-cr-invalid")
        val name = unique("ent-cr-invalid")
        val key = uniqueRuleKey()
        try {
            val blueprintId = client.createBlueprint(blueprint(bp))
            client.createEntity(entity(bp, name, "a"))
            pushQuery(key, 1, "MATCH (s:`$bp`) WHERE s.tier = 'a' RETURN s", by)
            reconciler().runCycle(setOf(key))
            assertEquals(1, TestConformance.openRecordCount(key))

            // The property the query reads is removed from the blueprint after the push validated it.
            val dropped = client.putJson("/api/v1/blueprints/$blueprintId", blueprint(bp, withTier = false))
            assertEquals(HttpStatusCode.NoContent, dropped.status)
            reconciler().runCycle(setOf(key))
            assertEquals("SCOPE_INVALID", service().readRule(key)?.scopeHealth)
            assertEquals(1, TestConformance.openRecordCount(key), "an invalid evaluation never empties a scope")
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a missed deadline or an exhausted ledger is SCOPE_EVALUATION_FAILED and keeps the membership`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-failed", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-failed-by"), "pw")
        val bp = unique("bp-cr-failed")
        val name = unique("ent-cr-failed")
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            client.createEntity(entity(bp, name, "a"))
            pushQuery(key, 1, "MATCH (s:`$bp`) RETURN s", by)
            reconciler().runCycle(setOf(key))
            assertEquals(1, TestConformance.openRecordCount(key))
            val stamped = service().readRule(key)?.lastReconciledAt
            clock.set(77_000)

            // The query clock jumps ten seconds on every read: the first checkpoint trips the deadline.
            val ticks = AtomicLong(0)
            reconciler(TestEntities.tunedService(queryClock = { ticks.addAndGet(10_000_000_000L) })).runCycle(setOf(key))
            assertEquals("SCOPE_EVALUATION_FAILED", service().readRule(key)?.scopeHealth)
            assertEquals(1, TestConformance.openRecordCount(key))
            assertEquals(stamped, service().readRule(key)?.lastReconciledAt, "a failed evaluation is not a reconciliation")

            // A healthy cycle recovers it.
            reconciler().runCycle(setOf(key))
            assertNull(service().readRule(key)?.scopeHealth)

            // A ledger too small for the workspace on its own fails the rule the same way.
            reconciler(TestEntities.tunedService(readLedger = ReadLedger(capacity = 1))).runCycle(setOf(key))
            assertEquals("SCOPE_EVALUATION_FAILED", service().readRule(key)?.scopeHealth)
            assertEquals(1, TestConformance.openRecordCount(key))
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    // -- Contention and races --------------------------------------------------------------------------------

    @Test
    fun `a cycle with no free entity-query permit changes nothing`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-permit", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-permit-by"), "pw")
        val bp = unique("bp-cr-permit")
        val name = unique("ent-cr-permit")
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            client.createEntity(entity(bp, name, "a"))
            pushQuery(key, 1, "MATCH (s:`$bp`) RETURN s", by)
            val tuned = TestEntities.tunedService(queryPermits = 1)
            assertTrue(tuned.querySlots.tryAcquire(), "hold the only permit")
            try {
                reconciler(tuned).runCycle(setOf(key))
            } finally {
                tuned.querySlots.release()
            }
            assertTrue(TestConformance.recordRows(key).isEmpty())
            assertNull(service().readRule(key)?.lastReconciledAt)
            assertNull(service().readRule(key)?.scopeHealth)

            reconciler(tuned).runCycle(setOf(key))
            assertEquals(1, TestConformance.openRecordCount(key))
            assertEquals(1, tuned.querySlots.availablePermits, "the permit is returned")
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `three rules share one cycle, one permit and one ledger reservation`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-three", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-three-by"), "pw")
        val bp = unique("bp-cr-three")
        val name = unique("ent-cr-three")
        val keys = List(3) { uniqueRuleKey() }
        try {
            client.createBlueprint(blueprint(bp))
            client.createEntity(entity(bp, name, "a"))
            keys.forEach { pushQuery(it, 1, "MATCH (s:`$bp`) RETURN s", by) }
            val ledger = ReadLedger()
            val tuned = TestEntities.tunedService(queryPermits = 1, readLedger = ledger)
            reconciler(tuned).runCycle(keys.toSet())
            keys.forEach { assertEquals(1, TestConformance.openRecordCount(it), it) }
            assertEquals(1, tuned.querySlots.availablePermits)
            // One read of the workspace: the reservation the three rules shared was the workspace's estimate once, not three times over.
            val probe = ReadLedger()
            reconciler(TestEntities.tunedService(readLedger = probe)).runCycle(setOf(keys.first()))
            assertEquals(probe.peak, ledger.peak, "three rules reserved what one rule does")
        } finally {
            TestConformance.purge(*keys.toTypedArray())
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a push between the evaluation and the write makes the write skip`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-race", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-race-by"), "pw")
        val bp = unique("bp-cr-race")
        val name = unique("ent-cr-race")
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            client.createEntity(entity(bp, name, "a"))
            val query = "MATCH (s:`$bp`) RETURN s"
            pushQuery(key, 1, query, by)

            // The evaluation budget's clock is read during the evaluation, after the cycle read revision 1: bump the revision there.
            val armed = AtomicBoolean(true)
            val tuned = TestEntities.tunedService(
                queryClock = {
                    if (armed.compareAndSet(true, false)) {
                        runBlocking(Dispatchers.IO) { pushQuery(key, 2, query, by, status = "WITHDRAWN") }
                    }
                    System.nanoTime()
                },
            )
            reconciler(tuned).runCycle(setOf(key))
            assertFalse(armed.get(), "the hook ran")
            assertTrue(TestConformance.recordRows(key).isEmpty(), "the stale evaluation wrote nothing")
            assertEquals("WITHDRAWN", service().readRule(key)?.status)
            assertNull(service().readRule(key)?.lastReconciledAt)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    // -- The undetermined count and the amendment reset --------------------------------------------------------

    @Test
    fun `the cycle stores the undetermined count`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-undet", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-undet-by"), "pw")
        val bp = unique("bp-cr-undet")
        val names = List(3) { unique("ent-cr-u$it") }
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            client.createEntity(entity(bp, names[0], "a"))
            client.createEntity(entity(bp, names[1], "b"))
            client.createEntity(entity(bp, names[2], null))
            pushQuery(key, 1, "MATCH (s:`$bp`) WHERE s.tier = 'a' RETURN s", by)
            reconciler().runCycle(setOf(key))
            assertEquals(1, TestConformance.undetermined(key), "only the entity without a tier is undetermined")
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a push that amends the scope forgets the previous reconciliation, any other push keeps it`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-amend", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-amend-by"), "pw")
        val bp = unique("bp-cr-amend")
        val names = List(2) { unique("ent-cr-m$it") }
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            client.createEntity(entity(bp, names[0], "a"))
            client.createEntity(entity(bp, names[1], null))
            val nobody = "MATCH (s:`$bp`) WHERE s.tier = 'nobody' RETURN s"
            pushQuery(key, 1, nobody, by)
            reconciler().runCycle(setOf(key))
            assertEquals("SCOPE_EMPTY", service().readRule(key)?.scopeHealth)
            assertEquals(1_000, service().readRule(key)?.lastReconciledAt)
            assertEquals(1, TestConformance.undetermined(key))

            // A rename (same query) keeps what the reconciler found.
            val renamed = service().pushRule(key, conformanceRule(key, 2, nobody).copy(name = "Renamed"), by)
            assertEquals("SCOPE_EMPTY", renamed.scopeHealth)
            assertEquals(1_000, service().readRule(key)?.lastReconciledAt)
            assertEquals(1, TestConformance.undetermined(key))

            // A new query resets the reconciliation figures and clears the stale health.
            val amended = pushQuery(key, 3, "MATCH (s:`$bp`) WHERE s.tier = 'a' RETURN s", by)
            assertNull(amended.scopeHealth)
            assertNull(service().readRule(key)?.scopeHealth)
            assertNull(service().readRule(key)?.lastReconciledAt)
            assertEquals(0, TestConformance.undetermined(key))

            // An invalid new query resets too and stores SCOPE_INVALID, never a stale EMPTY/DROPPED.
            reconciler().runCycle(setOf(key))
            assertNotNull(service().readRule(key)?.lastReconciledAt)
            val broken = pushQuery(key, 4, "MATCH (s:`$bp-gone`) RETURN s", by)
            assertEquals("SCOPE_INVALID", broken.scopeHealth)
            assertNull(service().readRule(key)?.lastReconciledAt)
            // Fixed with the old query text: valid again, SCOPE_INVALID does not survive.
            assertNull(pushQuery(key, 5, "MATCH (s:`$bp`) WHERE s.tier = 'a' RETURN s", by).scopeHealth)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    // -- The loop's schedule (driven by hand through turn(), on the injected clock) ----------------------------

    private fun loopReconciler(
        entities: ch.nokillswit.entities.EntityService = TestEntities.service,
        interval: Long = 1_000,
        retryBase: Long = 100,
    ) = ConformanceReconciler(sharedDatabaseForTests(), entities, 5000, clock::get, interval, retryBaseMillis = retryBase)

    private suspend fun stamp(key: String) = service().readRule(key)?.lastReconciledAt

    @Test
    fun `key-only turns arriving faster than the interval cannot starve the full cycle`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-starve", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-starve-by"), "pw")
        val bp = unique("bp-cr-starve")
        val name = unique("ent-cr-starve")
        val keys = List(3) { uniqueRuleKey() }
        try {
            client.createBlueprint(blueprint(bp))
            client.createEntity(entity(bp, name, "a"))
            val query = "MATCH (s:`$bp`) RETURN s"
            val loop = loopReconciler(interval = 1_000)
            pushQuery(keys[0], 1, query, by)
            clock.set(10_000)
            loop.turn() // the first turn is the full cycle
            assertEquals(10_000, stamp(keys[0]))
            assertEquals(1, loop.fullCycleCount)

            // Two more rules are pushed. Pushes keep waking the loop for keys[1] only, every 400 ms: its keyed cycles run, keys[2] waits.
            pushQuery(keys[1], 1, query, by)
            pushQuery(keys[2], 1, query, by)
            clock.set(10_400)
            loop.requestReconcile(keys[1])
            loop.turn()
            assertEquals(10_400, stamp(keys[1]))
            assertNull(stamp(keys[2]), "a keyed cycle reconciles only the named rule")
            clock.set(10_800)
            loop.requestReconcile(keys[1])
            loop.turn()
            assertNull(stamp(keys[2]))
            assertEquals(200, loop.waitMillis(), "the full cycle is due at 11000, however often the loop was woken")

            // Past the deadline the next wake-up is the full cycle, not another keyed one.
            clock.set(11_200)
            loop.requestReconcile(keys[1])
            loop.turn()
            assertEquals(11_200, stamp(keys[2]))
            assertEquals(2, loop.fullCycleCount)
            assertEquals(1_000, loop.waitMillis(), "the deadline advanced after the completed full cycle")
        } finally {
            TestConformance.purge(*keys.toTypedArray())
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a skipped keyed or full cycle is retried after the backoff and not dropped`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-retry", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-retry-by"), "pw")
        val bp = unique("bp-cr-retry")
        val name = unique("ent-cr-retry")
        val keys = List(2) { uniqueRuleKey() }
        try {
            client.createBlueprint(blueprint(bp))
            client.createEntity(entity(bp, name, "a"))
            val query = "MATCH (s:`$bp`) RETURN s"
            val tuned = TestEntities.tunedService(queryPermits = 1)
            val loop = loopReconciler(tuned, interval = 900_000, retryBase = 1_000)
            pushQuery(keys[0], 1, query, by)

            // The very first (full) cycle finds no free permit: skipped, retried after the base backoff.
            clock.set(10_000)
            assertTrue(tuned.querySlots.tryAcquire(), "hold the only permit")
            loop.turn()
            assertEquals(0, loop.fullCycleCount)
            assertEquals(1_000, loop.waitMillis())
            tuned.querySlots.release()
            clock.set(11_000)
            loop.turn()
            assertEquals(1, loop.fullCycleCount)
            assertEquals(11_000, stamp(keys[0]))

            // A keyed cycle that is skipped puts its key back; a wake-up before the retry is due does not run it early.
            pushQuery(keys[1], 1, query, by)
            assertTrue(tuned.querySlots.tryAcquire())
            clock.set(12_000)
            loop.requestReconcile(keys[1])
            loop.turn()
            tuned.querySlots.release()
            assertNull(stamp(keys[1]))
            assertEquals(1_000, loop.waitMillis())
            clock.set(12_999)
            loop.turn()
            assertNull(stamp(keys[1]), "the retry is not due yet")
            clock.set(13_000)
            loop.turn()
            assertEquals(13_000, stamp(keys[1]), "the retried key was reconciled")
            assertEquals(0, tuned.pressure().queryRefusals, "a background refusal is not user-facing pressure")
        } finally {
            TestConformance.purge(*keys.toTypedArray())
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a fatal Error ends one cycle as failed, and the next turn still runs`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-fatal", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-fatal-by"), "pw")
        val bp = unique("bp-cr-fatal")
        val name = unique("ent-cr-fatal")
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            client.createEntity(entity(bp, name, "a"))
            pushQuery(key, 1, "MATCH (s:`$bp`) RETURN s", by)
            val loop = loopReconciler(interval = 1_000, retryBase = 100)

            // The first (full) cycle dies of an OutOfMemoryError: not an Exception, yet the turn returns, the loop is not ended, and the
            // cycle is retried after the base backoff like any failed one.
            loop.cycleFault = { throw OutOfMemoryError("test: a fatal error") }
            clock.set(10_000)
            loop.turn()
            assertEquals(0, loop.fullCycleCount)
            assertNull(stamp(key))
            assertEquals(100, loop.waitMillis())

            loop.cycleFault = null
            clock.set(10_100)
            loop.turn()
            assertEquals(1, loop.fullCycleCount, "the next turn ran the full cycle")
            assertEquals(10_100, stamp(key))
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a fatal Error inside the workspace block releases the permit and the cycle lock for the next turn`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-fatal-ws", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-fatal-ws-by"), "pw")
        val bp = unique("bp-cr-fatal-ws")
        val name = unique("ent-cr-fatal-ws")
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            client.createEntity(entity(bp, name, "a"))
            pushQuery(key, 1, "MATCH (s:`$bp`) RETURN s", by)
            val tuned = TestEntities.tunedService(queryPermits = 1)
            val loop = loopReconciler(tuned, interval = 1_000, retryBase = 100)

            // The Error strikes while the ONLY entity-query permit and the ledger reservation are held and the cycle mutex is taken.
            loop.workspaceFault = { throw OutOfMemoryError("test: a fatal error inside the workspace block") }
            clock.set(10_000)
            loop.turn()
            assertEquals(0, loop.fullCycleCount)
            assertNull(stamp(key))
            assertTrue(tuned.querySlots.tryAcquire(), "the permit was released")
            tuned.querySlots.release()

            loop.workspaceFault = null
            clock.set(10_100)
            loop.turn() // takes the mutex and the permit again
            assertEquals(1, loop.fullCycleCount)
            assertEquals(10_100, stamp(key))
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `retries back off up to the cap, stop after the last attempt and leave the key to the next full cycle`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-giveup", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-giveup-by"), "pw")
        val bp = unique("bp-cr-giveup")
        val name = unique("ent-cr-giveup")
        val keys = List(2) { uniqueRuleKey() }
        try {
            client.createBlueprint(blueprint(bp))
            client.createEntity(entity(bp, name, "a"))
            val query = "MATCH (s:`$bp`) RETURN s"
            val tuned = TestEntities.tunedService(queryPermits = 1)
            val loop = loopReconciler(tuned, interval = 900_000, retryBase = 40_000)
            pushQuery(keys[0], 1, query, by)
            clock.set(10_000)
            loop.turn()
            pushQuery(keys[1], 1, query, by)
            val fullAt = clock.get() + 900_000

            assertTrue(tuned.querySlots.tryAcquire(), "hold the only permit for every attempt")
            try {
                loop.requestReconcile(keys[1])
                loop.turn() // attempt 1 fails
                for (expected in listOf(40_000L, 60_000L, 60_000L, 60_000L, 60_000L)) {
                    assertEquals(expected, loop.waitMillis(), "doubling from the base, capped at 60 s")
                    clock.addAndGet(expected)
                    loop.turn()
                }
            } finally {
                tuned.querySlots.release()
            }
            // The fifth retry failed too: the key is given up on, nothing else is armed, and a turn now runs nothing.
            assertEquals(fullAt - clock.get(), loop.waitMillis())
            loop.turn()
            assertNull(stamp(keys[1]))
            clock.set(fullAt)
            loop.turn()
            assertEquals(fullAt, stamp(keys[1]), "the next full cycle covers it")
        } finally {
            TestConformance.purge(*keys.toTypedArray())
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    // -- Skips and resets ------------------------------------------------------------------------------------------

    @Test
    fun `a newer revision pushed during the evaluation makes the write skip even when it stays ACTIVE`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-rev", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-rev-by"), "pw")
        val bp = unique("bp-cr-rev")
        val name = unique("ent-cr-rev")
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            val entityId = client.createEntity(entity(bp, name, "a"))
            pushQuery(key, 1, "MATCH (s:`$bp`) WHERE s.tier = 'a' RETURN s", by)
            reconciler().runCycle(setOf(key))
            assertEquals(setOf(entityId), open(key))

            // The entity leaves the revision-1 scope: a stale evaluation would write SCOPE_EMPTY and close its record.
            client.retier(entityId, entity(bp, name, "b"))
            val before = TestConformance.recordRows(key)
            val armed = AtomicBoolean(true)
            val tuned = TestEntities.tunedService(
                queryClock = {
                    if (armed.compareAndSet(true, false)) {
                        runBlocking(Dispatchers.IO) { pushQuery(key, 2, "MATCH (s:`$bp`) WHERE s.tier = 'b' RETURN s", by) }
                    }
                    System.nanoTime()
                },
            )
            reconciler(tuned).runCycle(setOf(key))
            assertFalse(armed.get(), "the hook ran")
            assertEquals(before, TestConformance.recordRows(key), "the stale evaluation wrote no record")
            val stored = assertNotNull(service().readRule(key))
            assertEquals(2, stored.revision)
            assertEquals("ACTIVE", stored.status)
            assertNull(stored.lastReconciledAt, "the amending push reset it and the skipped write did not stamp it")
            assertNull(stored.scopeHealth, "no SCOPE_EMPTY from the stale evaluation")
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `ledger contention while the workspace loads skips the cycle and counts no refusal`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-contend", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-contend-by"), "pw")
        val bp = unique("bp-cr-contend")
        val name = unique("ent-cr-contend")
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            val entityId = client.createEntity(entity(bp, name, "a"))
            pushQuery(key, 1, "MATCH (s:`$bp`) RETURN s", by)
            // A stale index row (this blueprint does not declare the property): only a refresh would delete it.
            TestConformance.setRepository(entityId, "https://h/$name")
            val raw = TestConformance.activeEntityRawBytes()
            assertTrue(raw > 0)
            // Another read holds nearly the whole ledger: the workspace would fit by itself (not an own-request miss), but not now.
            // Capacity covers any admission estimate (3 x raw, the largest row at 8 x, 1 KiB a row), so only the sibling can refuse.
            val capacity = raw * 12 + TestConformance.activeEntityCount() * ch.nokillswit.entities.ROW_OVERHEAD_BYTES
            val ledger = ReadLedger(capacity = capacity)
            val other = ledger.open()
            other.reserve(capacity - 1)
            val tuned = TestEntities.tunedService(readLedger = ledger)
            try {
                assertEquals(ch.nokillswit.conformance.CycleResult.SKIPPED, reconciler(tuned).runCycle(setOf(key)))
            } finally {
                other.close()
            }
            assertTrue(TestConformance.recordRows(key).isEmpty())
            assertNull(service().readRule(key)?.lastReconciledAt)
            assertNull(service().readRule(key)?.scopeHealth, "contention is not a failed evaluation")
            assertEquals(0, ledger.refusals, "the reconciler's refusal stays out of the ledger's counter")
            assertEquals(ch.nokillswit.entityquery.MAX_CONCURRENT_ENTITY_QUERIES, tuned.querySlots.availablePermits)
            val kept = TestConformance.repositories(listOf(entityId)).keys
            assertEquals(setOf(entityId), kept, "a skipped cycle does not project the workspace")

            assertEquals(ch.nokillswit.conformance.CycleResult.COMPLETED, reconciler(tuned).runCycle(setOf(key)))
            assertEquals(1, TestConformance.openRecordCount(key))
            assertEquals(emptyMap(), TestConformance.repositories(listOf(entityId)), "the admitted cycle refreshed the index")
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `reactivating a rule resets its reconciliation in the push itself`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cr-react", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cr-react-by"), "pw")
        val bp = unique("bp-cr-react")
        val names = List(2) { unique("ent-cr-re$it") }
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(blueprint(bp))
            client.createEntity(entity(bp, names[0], "a"))
            client.createEntity(entity(bp, names[1], null))
            val query = "MATCH (s:`$bp`) WHERE s.tier = 'a' RETURN s"
            pushQuery(key, 1, query, by)
            reconciler().runCycle(setOf(key))
            assertNotNull(service().readRule(key)?.lastReconciledAt)
            assertEquals(1, TestConformance.undetermined(key))

            // Expired: the records close, the history of the last reconciliation is kept.
            pushQuery(key, 2, query, by, status = "EXPIRED")
            assertNotNull(service().readRule(key)?.lastReconciledAt)

            // Reactivated with the SAME query: the push forgets it, before any cycle ran.
            pushQuery(key, 3, query, by)
            assertNull(service().readRule(key)?.lastReconciledAt)
            assertEquals(0, TestConformance.undetermined(key))
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `an empty key set runs nothing`() = testApplication {
        usePostgresTestcontainer()
        val by = TestUsers.seed(uniqueEmail("cr-none-by"), "pw")
        val key = uniqueRuleKey()
        try {
            pushQuery(key, 1, "MATCH (s) RETURN s", by)
            reconciler().runCycle(emptySet())
            assertNull(service().readRule(key)?.lastReconciledAt)
        } finally {
            TestConformance.purge(key)
        }
    }
}
