package ch.nokillswit

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.blueprints.ArrayItems
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.conformance.ConformanceEnforcement
import ch.nokillswit.conformance.ConformanceMode
import ch.nokillswit.conformance.ConformanceResetFloor
import ch.nokillswit.conformance.ConformanceWaiverSet
import ch.nokillswit.conformance.ConformanceRegistryFullException
import ch.nokillswit.conformance.ManualEnforcement
import ch.nokillswit.conformance.ScopePreviewRequest
import ch.nokillswit.conformance.replaceWaivers
import ch.nokillswit.entities.EntityImportRequest
import ch.nokillswit.entities.EntityImportResponse
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entityquery.MAX_CONCURRENT_ENTITY_QUERIES
import ch.nokillswit.entityquery.QueryDiagnosticCodes
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWaitSettings
import ch.nokillswit.infra.importing.OntologyImportStatus
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The conformance service over the shared container: the mirror's ordering and closing rules (section 5.2, H-CR-1)
 * and the scope preview (6.3) with real entities and the budget seams. Every test mints unique rule keys and
 * `bp-cf-*` blueprints and cleans up in `finally`; shared suite state is never asserted absolutely.
 */
class ConformanceServiceTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun HttpClient.createBlueprint(request: BlueprintRequest) = postJson("/api/v1/blueprints", request)

    private suspend fun HttpClient.createEntity(request: EntityRequest): UInt =
        postJson("/api/v1/entities", request).also { assertEquals(HttpStatusCode.Created, it.status) }
            .body<ch.nokillswit.entities.EntityResponse>().id

    private fun frameworksBlueprint(id: String) = BlueprintRequest(
        identifier = id,
        title = "T",
        schema = BlueprintSchema(
            properties = mapOf(
                "frameworks" to PropertyDefinition(type = "array", items = ArrayItems(type = "string")),
                "tier" to PropertyDefinition(type = "string"),
            ),
        ),
        ownership = OwnershipDefinition(type = "Direct"),
    )

    private fun entity(bp: String, id: String, frameworks: List<String>?, team: Any? = null, tier: String? = null) = EntityRequest(
        blueprint = bp,
        identifier = id,
        title = "Title $id",
        team = when (team) {
            null -> null
            is String -> JsonPrimitive(team)
            else -> JsonArray((team as List<*>).map { JsonPrimitive(it as String) })
        },
        properties = buildJsonObject {
            if (frameworks != null) put("frameworks", JsonArray(frameworks.map(::JsonPrimitive)))
            if (tier != null) put("tier", tier)
        },
    )

    // -- The mirror ------------------------------------------------------------------------------

    @Test
    fun `the mirror is last-writer-wins on revision and answers the stored revision`() = testApplication {
        usePostgresTestcontainer()
        val service = TestConformance.service()
        val by = TestUsers.seed(uniqueEmail("cf-lww"), "pw")
        val key = uniqueRuleKey()
        try {
            val first = service.pushRule(key, conformanceRule(key, revision = 5), by)
            assertTrue(first.applied)
            assertEquals(5, first.revision)

            val sameRevision = service.pushRule(key, conformanceRule(key, revision = 5).copy(name = "Changed"), by)
            assertFalse(sameRevision.applied)
            assertEquals(5, sameRevision.revision)

            val older = service.pushRule(key, conformanceRule(key, revision = 3).copy(name = "Older"), by)
            assertFalse(older.applied)
            assertEquals(5, older.revision)
            assertEquals("Rule $key", assertNotNull(service.readRule(key)).name, "a refused push changes nothing")

            val newer = service.pushRule(key, conformanceRule(key, revision = 6).copy(name = "Newer"), by)
            assertTrue(newer.applied)
            val stored = assertNotNull(service.readRule(key))
            assertEquals(6, stored.revision)
            assertEquals("Newer", stored.name)
            assertFalse(stored.deleted)
            assertNull(stored.lastReconciledAt)
        } finally {
            TestConformance.purge(key)
        }
    }

    @Test
    fun `an ADMIN reset lifts a rule stuck on a high revision - the next push of any revision applies once and the floor comes back`() =
        testApplication {
            usePostgresTestcontainer()
            val service = TestConformance.service()
            val by = TestUsers.seed(uniqueEmail("cf-reset"), "pw")
            val key = uniqueRuleKey()
            try {
                assertTrue(service.pushRule(key, conformanceRule(key, revision = 100), by).applied)
                assertEquals(100, service.replaceWaivers(key, ConformanceWaiverSet(100, emptyList())).revision)
                assertFalse(service.pushRule(key, conformanceRule(key, revision = 5).copy(name = "Low"), by).applied, "stuck at 100")
                assertFalse(service.replaceWaivers(key, ConformanceWaiverSet(5, emptyList())).applied, "the waiver set is stuck too")
                assertNull(assertNotNull(service.revisionResetState(key)).resetAt, "no reset pending")

                val reset = assertNotNull(service.resetRevisionFloors(key))
                assertEquals(key, reset.key)
                assertEquals(100, reset.revision)
                assertEquals(100, reset.waiversRevision, "the waiver revision the reset cleared")
                assertNotNull(reset.resetAt)
                val pending = assertNotNull(service.revisionResetState(key))
                assertEquals(reset.resetAt, pending.resetAt)
                assertNull(pending.waiversRevision, "the waiver floor is gone")
                val untouched = assertNotNull(service.readRule(key))
                assertEquals(100, untouched.revision, "the 6.4 read keeps the stored revision until a push applies")
                assertEquals("Rule $key", untouched.name, "the stored content stays")

                val applied = service.pushRule(key, conformanceRule(key, revision = 5).copy(name = "After reset"), by)
                assertTrue(applied.applied)
                assertEquals(5, applied.revision)
                assertEquals("After reset", assertNotNull(service.readRule(key)).name)
                assertNull(assertNotNull(service.revisionResetState(key)).resetAt, "an applied push clears the marker")
                val lower = service.pushRule(key, conformanceRule(key, revision = 4).copy(name = "Lower"), by)
                assertFalse(lower.applied, "the floor is back at 5")
                assertEquals(5, lower.revision)

                val waivers = service.replaceWaivers(key, ConformanceWaiverSet(5, emptyList()))
                assertTrue(waivers.applied, "a waiver set of any revision applies after the reset")
                assertFalse(service.replaceWaivers(key, ConformanceWaiverSet(4, emptyList())).applied)
            } finally {
                TestConformance.purge(key)
            }
        }

    @Test
    fun `a reset of an unknown key is null, a deleted rule qualifies and a second one re-stamps`() = testApplication {
        usePostgresTestcontainer()
        var now = 1_000L
        val service = TestConformance.service(clock = { now })
        val by = TestUsers.seed(uniqueEmail("cf-reset-del"), "pw")
        val key = uniqueRuleKey()
        try {
            assertNull(service.resetRevisionFloors(uniqueRuleKey()))
            assertNull(service.revisionResetState(uniqueRuleKey()))

            assertTrue(service.pushRule(key, conformanceRule(key, revision = 50, status = "WITHDRAWN", deleted = true), by).applied)
            assertEquals(1_000L, assertNotNull(service.resetRevisionFloors(key)).resetAt)
            now = 2_000L
            val again = assertNotNull(service.resetRevisionFloors(key))
            assertEquals(2_000L, again.resetAt)
            assertNull(again.waiversRevision, "nothing left to clear")

            // A stale in-flight push may apply once; the next HIGHER revision corrects it.
            assertTrue(service.pushRule(key, conformanceRule(key, revision = 7, status = "WITHDRAWN", deleted = true), by).applied)
            assertTrue(service.pushRule(key, conformanceRule(key, revision = 8, status = "WITHDRAWN", deleted = true), by).applied)
        } finally {
            TestConformance.purge(key)
        }
    }

    @Test
    fun `a RULE reset keeps the waiver floor - a stale waiver push is still refused while a lower rule push now applies`() =
        testApplication {
            usePostgresTestcontainer()
            var now = 1_000L
            val service = TestConformance.service(clock = { now })
            val by = TestUsers.seed(uniqueEmail("cf-reset-rule"), "pw")
            val key = uniqueRuleKey()
            try {
                assertTrue(service.pushRule(key, conformanceRule(key, revision = 100), by).applied)
                assertTrue(service.replaceWaivers(key, ConformanceWaiverSet(100, emptyList())).applied)

                val reset = assertNotNull(service.resetRevisionFloors(key, ConformanceResetFloor.RULE))
                assertEquals(100, reset.revision)
                assertEquals(100, reset.waiversRevision, "the waiver revision a RULE reset leaves in place")
                assertEquals(1_000L, reset.resetAt)
                assertEquals(100, assertNotNull(service.revisionResetState(key)).waiversRevision, "the waiver floor is still stored")

                assertFalse(service.replaceWaivers(key, ConformanceWaiverSet(100, emptyList())).applied, "a stale waiver push at the floor")
                assertFalse(service.replaceWaivers(key, ConformanceWaiverSet(5, emptyList())).applied, "a stale waiver push below it")
                val lower = service.pushRule(key, conformanceRule(key, revision = 5).copy(name = "Lower"), by)
                assertTrue(lower.applied, "the rule floor is lifted")
                assertEquals("Lower", assertNotNull(service.readRule(key)).name)
                assertFalse(service.pushRule(key, conformanceRule(key, revision = 4), by).applied, "the rule floor is back at 5")
                val stale = service.replaceWaivers(key, ConformanceWaiverSet(100, emptyList()))
                assertFalse(stale.applied, "the waiver floor survived the push")
                assertTrue(service.replaceWaivers(key, ConformanceWaiverSet(101, emptyList())).applied)
            } finally {
                TestConformance.purge(key)
            }
        }

    @Test
    fun `a WAIVERS reset keeps the rule floor and leaves resetAt as it was, an earlier pending RULE reset included`() = testApplication {
        usePostgresTestcontainer()
        var now = 1_000L
        val service = TestConformance.service(clock = { now })
        val by = TestUsers.seed(uniqueEmail("cf-reset-waivers"), "pw")
        val key = uniqueRuleKey()
        val pendingKey = uniqueRuleKey()
        try {
            assertTrue(service.pushRule(key, conformanceRule(key, revision = 100), by).applied)
            assertTrue(service.replaceWaivers(key, ConformanceWaiverSet(100, emptyList())).applied)

            val reset = assertNotNull(service.resetRevisionFloors(key, ConformanceResetFloor.WAIVERS))
            assertEquals(100, reset.revision)
            assertEquals(100, reset.waiversRevision, "the waiver revision it cleared")
            assertNull(reset.resetAt, "nothing waits for a push")
            assertNull(assertNotNull(service.revisionResetState(key)).resetAt)
            assertNull(assertNotNull(service.revisionResetState(key)).waiversRevision)

            assertFalse(service.pushRule(key, conformanceRule(key, revision = 5).copy(name = "Low"), by).applied, "the rule floor stays")
            assertTrue(service.replaceWaivers(key, ConformanceWaiverSet(5, emptyList())).applied, "a lower waiver push applies")
            assertFalse(service.replaceWaivers(key, ConformanceWaiverSet(4, emptyList())).applied, "and sets the new floor")

            // An earlier RULE reset is still pending afterwards, with the stamp it had.
            assertTrue(service.pushRule(pendingKey, conformanceRule(pendingKey, revision = 100), by).applied)
            assertTrue(service.replaceWaivers(pendingKey, ConformanceWaiverSet(100, emptyList())).applied)
            assertEquals(1_000L, assertNotNull(service.resetRevisionFloors(pendingKey, ConformanceResetFloor.RULE)).resetAt)
            now = 2_000L
            val after = assertNotNull(service.resetRevisionFloors(pendingKey, ConformanceResetFloor.WAIVERS))
            assertEquals(1_000L, after.resetAt, "the pending stamp is untouched")
            assertEquals(1_000L, assertNotNull(service.revisionResetState(pendingKey)).resetAt)
        } finally {
            TestConformance.purge(key)
            TestConformance.purge(pendingKey)
        }
    }

    @Test
    fun `a BOTH reset, named or by default, lifts both floors`() = testApplication {
        usePostgresTestcontainer()
        val service = TestConformance.service(clock = { 3_000L })
        val by = TestUsers.seed(uniqueEmail("cf-reset-both"), "pw")
        val key = uniqueRuleKey()
        try {
            assertTrue(service.pushRule(key, conformanceRule(key, revision = 100), by).applied)
            assertTrue(service.replaceWaivers(key, ConformanceWaiverSet(100, emptyList())).applied)
            val named = assertNotNull(service.resetRevisionFloors(key, ConformanceResetFloor.BOTH))
            assertEquals(100, named.waiversRevision)
            assertEquals(3_000L, named.resetAt)
            assertNull(assertNotNull(service.revisionResetState(key)).waiversRevision)
            val default = assertNotNull(service.resetRevisionFloors(key))
            assertNull(default.waiversRevision, "nothing left to clear")
            assertEquals(3_000L, default.resetAt)
            assertTrue(service.pushRule(key, conformanceRule(key, revision = 5), by).applied)
            assertTrue(service.replaceWaivers(key, ConformanceWaiverSet(5, emptyList())).applied)
        } finally {
            TestConformance.purge(key)
        }
    }

    @Test
    fun `cancelling a reset puts the rule floor back, and is a no-op once the push applied, with nothing waiting or for an unknown key`() =
        testApplication {
            usePostgresTestcontainer()
            val service = TestConformance.service(clock = { 4_000L })
            val by = TestUsers.seed(uniqueEmail("cf-reset-cancel"), "pw")
            val key = uniqueRuleKey()
            val closedKey = uniqueRuleKey()
            try {
                assertNull(service.cancelRevisionReset(uniqueRuleKey()), "an unknown key")
                assertTrue(service.pushRule(key, conformanceRule(key, revision = 100), by).applied)
                assertNull(assertNotNull(service.cancelRevisionReset(key)).cancelledResetAt, "nothing waiting")

                service.resetRevisionFloors(key, ConformanceResetFloor.RULE)
                assertEquals(4_000L, assertNotNull(service.cancelRevisionReset(key)).cancelledResetAt)
                assertNull(assertNotNull(service.revisionResetState(key)).resetAt)
                assertFalse(service.pushRule(key, conformanceRule(key, revision = 5), by).applied, "the floor (100) is back")
                assertEquals(100, assertNotNull(service.readRule(key)).revision)
                assertNull(assertNotNull(service.cancelRevisionReset(key)).cancelledResetAt, "a second cancel is a no-op")

                // After the push applied the reset is gone already: cancelling changes nothing.
                service.resetRevisionFloors(key, ConformanceResetFloor.RULE)
                assertTrue(service.pushRule(key, conformanceRule(key, revision = 3).copy(name = "Applied"), by).applied)
                assertNull(assertNotNull(service.cancelRevisionReset(key)).cancelledResetAt)
                assertEquals("Applied", assertNotNull(service.readRule(key)).name)

                // A deleted rule qualifies, as it does for the reset.
                val closed = conformanceRule(closedKey, revision = 50, status = "WITHDRAWN", deleted = true)
                assertTrue(service.pushRule(closedKey, closed, by).applied)
                service.resetRevisionFloors(closedKey, ConformanceResetFloor.RULE)
                assertEquals(4_000L, assertNotNull(service.cancelRevisionReset(closedKey)).cancelledResetAt)
                assertFalse(service.pushRule(closedKey, closed.copy(revision = 7), by).applied)
            } finally {
                TestConformance.purge(key)
                TestConformance.purge(closedKey)
            }
        }

    @Test
    fun `concurrent pushes of one key leave one row at the highest revision`() = testApplication {
        usePostgresTestcontainer()
        val service = TestConformance.service()
        val by = TestUsers.seed(uniqueEmail("cf-race"), "pw")
        val key = uniqueRuleKey()
        try {
            val results = coroutineScope {
                (1L..8L).map { revision -> async { service.pushRule(key, conformanceRule(key, revision), by) } }.awaitAll()
            }
            assertEquals(8, results.maxOf { it.revision }, "no push may report a revision above what finally won")
            assertEquals(8, assertNotNull(service.readRule(key)).revision)
            assertEquals(1, results.count { it.revision == 8L && it.applied })
            assertNotNull(TestConformance.ruleId(key), "exactly one row (the unique index would have refused a second)")
        } finally {
            TestConformance.purge(key)
        }
    }

    @Test
    fun `a push that is not ACTIVE closes every open record and a soft delete is kept`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cf-close", UserRole.ADMIN)
        val service = TestConformance.service()
        val by = TestUsers.seed(uniqueEmail("cf-close-by"), "pw")
        val bp = unique("bp-cf-close")
        val ids = listOf(unique("ent-cf-a"), unique("ent-cf-b"))
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(frameworksBlueprint(bp))
            val entityIds = ids.map { client.createEntity(entity(bp, it, listOf("quarkus"))) }
            val query = "MATCH (s:`$bp`) RETURN s"
            service.pushRule(key, conformanceRule(key, 1, query), by)
            entityIds.forEach { TestConformance.openRecord(key, it) }
            assertEquals(2, TestConformance.openRecordCount(key))

            // A higher ACTIVE revision leaves the records alone.
            service.pushRule(key, conformanceRule(key, 2, query), by)
            assertEquals(2, TestConformance.openRecordCount(key))

            // H-CR-1: the soft delete is a WITHDRAWN push with deleted=true, at a higher revision.
            val deleted = service.pushRule(key, conformanceRule(key, 3, query, status = "WITHDRAWN", deleted = true), by)
            assertTrue(deleted.applied)
            assertEquals(0, TestConformance.openRecordCount(key))
            assertTrue(TestConformance.records(key).all { it.second != null }, "closed, never deleted")
            assertEquals(2, TestConformance.records(key).size)
            assertTrue(assertNotNull(service.readRule(key)).deleted)

            // The same revision again changes nothing (200 applied:false); an older one neither.
            assertFalse(service.pushRule(key, conformanceRule(key, 3, query, "WITHDRAWN", true), by).applied)
            assertFalse(service.pushRule(key, conformanceRule(key, 1, query), by).applied)
            assertTrue(assertNotNull(service.readRule(key)).deleted)
            assertEquals("WITHDRAWN", service.readRule(key)?.status)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `an ACTIVE rule whose query does not validate is stored as SCOPE_INVALID and keeps its records`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cf-invalid", UserRole.ADMIN)
        val service = TestConformance.service()
        val by = TestUsers.seed(uniqueEmail("cf-invalid-by"), "pw")
        val bp = unique("bp-cf-invalid")
        val id = unique("ent-cf-invalid")
        val key = uniqueRuleKey()
        try {
            client.createBlueprint(frameworksBlueprint(bp))
            val entityId = client.createEntity(entity(bp, id, listOf("quarkus")))
            val healthy = service.pushRule(key, conformanceRule(key, 1, "MATCH (s:`$bp`) RETURN s"), by)
            assertNull(healthy.scopeHealth)
            TestConformance.openRecord(key, entityId)

            val broken = service.pushRule(key, conformanceRule(key, 2, "MATCH (s:`${bp}-gone`) RETURN s"), by)
            assertTrue(broken.applied, "a query failing the validator is stored, not a 400")
            assertEquals("SCOPE_INVALID", broken.scopeHealth)
            assertEquals("SCOPE_INVALID", service.readRule(key)?.scopeHealth)
            assertEquals(1, TestConformance.openRecordCount(key))

            // A stale resend reports the stored health, not a fresh one.
            assertEquals("SCOPE_INVALID", service.pushRule(key, conformanceRule(key, 2), by).scopeHealth)

            // Fixed in a later revision: healthy again.
            assertNull(service.pushRule(key, conformanceRule(key, 3, "MATCH (s:`$bp`) RETURN s"), by).scopeHealth)

            // A rule that stops being ACTIVE carries no health at all, even with a query that would not validate.
            val expired = service.pushRule(key, conformanceRule(key, 4, "MATCH (s:`${bp}-gone`) RETURN s", status = "EXPIRED"), by)
            assertNull(expired.scopeHealth)
            assertEquals(0, TestConformance.openRecordCount(key))
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the mirror holds at most maxRules rows, an update never counts against it`() = testApplication {
        usePostgresTestcontainer()
        val by = TestUsers.seed(uniqueEmail("cf-cap-rows"), "pw")
        val service = TestConformance.service(maxRules = TestConformance.ruleCount() + 1)
        val first = uniqueRuleKey()
        val second = uniqueRuleKey()
        try {
            assertTrue(service.pushRule(first, conformanceRule(first, 1), by).applied)
            val full = assertFailsWith<ConformanceRegistryFullException> { service.pushRule(second, conformanceRule(second, 1), by) }
            assertTrue("registry is full" in full.message.orEmpty(), full.message)
            assertNull(TestConformance.ruleId(second), "a refused push stores nothing")
            // The row that is already there may still be updated, and a stale resend of a refused key is still just a refusal.
            assertTrue(service.pushRule(first, conformanceRule(first, 2), by).applied)
            assertFailsWith<ConformanceRegistryFullException> { service.pushRule(second, conformanceRule(second, 1), by) }
        } finally {
            TestConformance.purge(first, second)
        }
    }

    @Test
    fun `a full registry is a BadRequestException subtype, so every other caller still sees a 400`() {
        assertTrue(BadRequestException::class.java.isAssignableFrom(ConformanceRegistryFullException::class.java))
    }

    @Test
    fun `a MANUAL rule's cadence is stored beside the document and cleared when the rule turns AUTOMATED`() = testApplication {
        usePostgresTestcontainer()
        val by = TestUsers.seed(uniqueEmail("cf-cadence"), "pw")
        val service = TestConformance.service()
        val key = uniqueRuleKey()
        try {
            assertTrue(service.pushRule(key, conformanceRule(key, 1), by).applied)
            assertNull(TestConformance.cadenceDays(key), "an AUTOMATED rule has no cadence")
            assertTrue(service.pushRule(key, conformanceRule(key, 2, manualCadence = 90), by).applied)
            assertEquals(90, TestConformance.cadenceDays(key))
            assertTrue(service.pushRule(key, conformanceRule(key, 3, manualCadence = 14), by).applied)
            assertEquals(14, TestConformance.cadenceDays(key), "an amendment moves the cadence")
            assertFalse(service.pushRule(key, conformanceRule(key, 3, manualCadence = 30), by).applied)
            assertEquals(14, TestConformance.cadenceDays(key), "a stale push changes nothing")
            assertTrue(service.pushRule(key, conformanceRule(key, 4), by).applied)
            assertNull(TestConformance.cadenceDays(key), "MANUAL to AUTOMATED clears it")
        } finally {
            TestConformance.purge(key)
        }
    }

    @Test
    fun `an AUTOMATED rule's check id and freshness window are stored beside the document and cleared when the rule turns MANUAL`() =
        testApplication {
            usePostgresTestcontainer()
            val by = TestUsers.seed(uniqueEmail("cf-check"), "pw")
            val service = TestConformance.service()
            val key = uniqueRuleKey()
            try {
                assertTrue(service.pushRule(key, conformanceRule(key, 1, checkId = "first.check", freshnessDays = 7), by).applied)
                assertEquals("first.check" to 7, TestConformance.automatedColumns(key))
                assertTrue(service.pushRule(key, conformanceRule(key, 2, checkId = "second-check", freshnessDays = 365), by).applied)
                assertEquals("second-check" to 365, TestConformance.automatedColumns(key), "an amendment moves both")
                assertFalse(service.pushRule(key, conformanceRule(key, 2, checkId = "stale", freshnessDays = 1), by).applied)
                assertEquals("second-check" to 365, TestConformance.automatedColumns(key), "a stale push changes nothing")
                assertTrue(service.pushRule(key, conformanceRule(key, 3, manualCadence = 30), by).applied)
                assertEquals(null to null, TestConformance.automatedColumns(key), "AUTOMATED to MANUAL clears them")
                assertTrue(service.pushRule(key, conformanceRule(key, 4, checkId = "back", freshnessDays = 1), by).applied)
                assertEquals("back" to 1, TestConformance.automatedColumns(key))
            } finally {
                TestConformance.purge(key)
            }
        }

    @Test
    fun `the stored documents total at most the byte cap, an update replacing its own document`() = testApplication {
        usePostgresTestcontainer()
        val by = TestUsers.seed(uniqueEmail("cf-cap-bytes"), "pw")
        val service = TestConformance.service(maxDocumentBytes = TestConformance.documentBytes() + 1_500)
        val small = uniqueRuleKey()
        val big = uniqueRuleKey()
        fun withInstructions(key: String, revision: Long, size: Int) = conformanceRule(key, revision).copy(
            enforcement = ConformanceEnforcement(
                mode = ConformanceMode.MANUAL,
                manual = ManualEnforcement(cadenceDays = 30, instructions = "x".repeat(size)),
            ),
        )
        try {
            assertTrue(service.pushRule(small, conformanceRule(small, 1), by).applied)
            val refused = assertFailsWith<ConformanceRegistryFullException> { service.pushRule(big, withInstructions(big, 1, 4_000), by) }
            assertTrue("exceed" in refused.message.orEmpty() && "bytes" in refused.message.orEmpty(), refused.message)
            assertNull(TestConformance.ruleId(big))
            // An update is checked against the cap with its own old document taken out.
            assertTrue(service.pushRule(small, conformanceRule(small, 2).copy(name = "Renamed"), by).applied)
            assertFailsWith<ConformanceRegistryFullException> { service.pushRule(small, withInstructions(small, 3, 4_000), by) }
            assertEquals("Renamed", service.readRule(small)?.name, "a refused update changes nothing")
            assertTrue(service.pushRule(big, withInstructions(big, 1, 600), by).applied)
        } finally {
            TestConformance.purge(small, big)
        }
    }

    @Test
    fun `the scope preview waits for room within its two seconds, then answers 429 with Retry-After (T-CR-12)`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cf-wait", UserRole.ADMIN)
        val bp = unique("bp-cf-wait")
        val id = unique("ent-cf-wait")
        val query = ScopePreviewRequest("MATCH (s:`$bp`) RETURN s")
        try {
            client.createBlueprint(frameworksBlueprint(bp))
            client.createEntity(entity(bp, id, listOf("quarkus")))
            val capacity = 8L * 1024 * 1024
            val ledger = ReadLedger(capacity = capacity)
            val waiting = TestEntities.tunedService(readLedger = ledger, readWaits = ReadWaitSettings(integrationMillis = 2_000))
            val holder = ledger.open().apply { reserve(capacity - 1) }
            coroutineScope {
                val preview = async(Dispatchers.IO) { TestConformance.service(waiting).previewScope(query) }
                withTimeout(10_000) { while (ledger.waited < 1) delay(5) }
                holder.close()
                assertEquals(1, preview.await().total, "answered on the room the holder released")
            }
            assertEquals(0L, ledger.refusals)
            assertPermitsReturned(waiting)

            // A wait that runs out is the usual 429, now carrying Retry-After.
            val brief = TestEntities.tunedService(readLedger = ledger, readWaits = ReadWaitSettings(integrationMillis = 1))
            ledger.open().use { held ->
                held.reserve(capacity - 1)
                val refused = assertFailsWith<TooManyRequestsException> { TestConformance.service(brief).previewScope(query) }
                assertEquals(1, refused.retryAfterSeconds)
            }
            assertPermitsReturned(brief)
            assertEquals(0L, ledger.inFlightBytes)
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a scope read is admitted at the decoded-row ratio, not the raw size`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cf-ratio", UserRole.ADMIN)
        val bp = unique("bp-cf-ratio")
        val id = unique("ent-cf-ratio")
        val query = ScopePreviewRequest("MATCH (s:`$bp`) RETURN s")
        try {
            client.createBlueprint(frameworksBlueprint(bp))
            client.createEntity(entity(bp, id, listOf("quarkus")))
            val raw = TestConformance.activeEntityRawBytes()
            assertTrue(raw > 0)
            // The reservation (its peak on a roomy ledger) is three times the raw size plus the per-row objects, not the raw size alone.
            val probe = ReadLedger()
            assertEquals(1, TestConformance.service(TestEntities.tunedService(readLedger = probe)).previewScope(query).total)
            val estimate = probe.peak
            assertTrue(estimate >= raw * 3, "the reservation is three times the raw size, was $estimate for $raw")
            // Twice the raw size would fit the old raw-only estimate but not this one: refused up front.
            val tight = TestEntities.tunedService(readLedger = ReadLedger(capacity = raw * 2))
            val refused = TestConformance.service(tight).previewScope(query)
            assertEquals(QueryDiagnosticCodes.WORKSPACE_TOO_LARGE, refused.diagnostics.single().code)
            assertPermitsReturned(tight)
            // Exactly the estimate admits the read, one byte less refuses it.
            val fitting = ReadLedger(capacity = estimate)
            assertEquals(1, TestConformance.service(TestEntities.tunedService(readLedger = fitting)).previewScope(query).total)
            val oneShort = TestEntities.tunedService(readLedger = ReadLedger(capacity = estimate - 1))
            assertEquals(
                QueryDiagnosticCodes.WORKSPACE_TOO_LARGE,
                TestConformance.service(oneShort).previewScope(query).diagnostics.single().code,
            )
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the service re-validates, and reads reject a malformed key`() = testApplication {
        usePostgresTestcontainer()
        val service = TestConformance.service()
        val by = TestUsers.seed(uniqueEmail("cf-guard"), "pw")
        val key = uniqueRuleKey()
        assertFailsWith<BadRequestException> { service.pushRule(key, conformanceRule(key).copy(status = "active"), by) }
        assertFailsWith<BadRequestException> { service.pushRule("ADR-1", conformanceRule("ADR-1"), by) }
        assertNull(TestConformance.ruleId(key), "a refused push stores nothing")
        assertFailsWith<BadRequestException> { service.readRule("nope") }
        assertNull(service.readRule(uniqueRuleKey()))
    }

    // -- The preview -----------------------------------------------------------------------------

    @Test
    fun `a preview counts the scope, buckets by primary team and counts the undetermined`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cf-preview", UserRole.ADMIN)
        val service = TestConformance.service()
        val bp = unique("bp-cf-prev")
        val teamA = unique("team-cf-a")
        val teamB = unique("team-cf-b")
        val e = List(7) { unique("ent-cf-p$it") }
        try {
            client.createBlueprint(frameworksBlueprint(bp))
            client.postJson("/api/v1/entities", EntityRequest(SYSTEM_TEAM_BLUEPRINT, teamA, teamA))
            client.postJson("/api/v1/entities", EntityRequest(SYSTEM_TEAM_BLUEPRINT, teamB, teamB))
            // In scope: two Quarkus rows for team A (one owned by [A, B]: still ONE bucket, the primary), one unowned.
            client.createEntity(entity(bp, e[0], listOf("quarkus"), team = teamA))
            client.createEntity(entity(bp, e[1], listOf("quarkus", "x"), team = listOf(teamA, teamB)))
            client.createEntity(entity(bp, e[2], listOf("quarkus")))
            // Out of scope but determinate: another framework, and an explicit empty list.
            client.createEntity(entity(bp, e[3], listOf("spring")))
            client.createEntity(entity(bp, e[4], emptyList()))
            // Undetermined: no frameworks value at all, and a JSON null.
            client.createEntity(entity(bp, e[5], null))
            client.createEntity(
                EntityRequest(bp, e[6], "T", properties = buildJsonObject { put("frameworks", JsonNull) }),
            )

            val preview = service.previewScope(ScopePreviewRequest("MATCH (s:`$bp`) WHERE 'quarkus' IN s.frameworks RETURN s", 50))
            assertTrue(preview.diagnostics.isEmpty())
            assertEquals(3, preview.total)
            assertEquals(listOf(bp to 3), preview.byBlueprint.map { it.blueprint to it.count })
            assertEquals(listOf<Pair<String?, Int>>(teamA to 2, null to 1), preview.byTeam.map { it.team to it.count })
            assertEquals(2, preview.undetermined, "the missing and the null frameworks; [] and spring are determinate")
            assertEquals(listOf(e[0], e[1], e[2]).sorted(), preview.sample.map { it.identifier })
            assertEquals(teamA, preview.sample.first { it.identifier == e[1] }.team)
            assertNull(preview.sample.first { it.identifier == e[2] }.team)
            assertTrue(preview.evaluatedAt > 0)
            val capped = service.previewScope(ScopePreviewRequest("MATCH (s:`$bp`) WHERE 'quarkus' IN s.frameworks RETURN s", 2))
            assertEquals(2, capped.sample.size)

            val noSample = service.previewScope(ScopePreviewRequest("MATCH (s:`$bp`) RETURN s", 0))
            assertEquals(7, noSample.total)
            assertTrue(noSample.sample.isEmpty())
            assertEquals(0, noSample.undetermined, "a query reading nothing leaves nothing undetermined")
        } finally {
            TestEntities.remove(*e.toTypedArray(), teamA, teamB)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a refused query is answered as diagnostics with zero counts`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cf-refused", UserRole.ADMIN)
        val service = TestConformance.service()
        val bp = unique("bp-cf-refused")
        try {
            client.createBlueprint(frameworksBlueprint(bp))
            val syntax = service.previewScope(ScopePreviewRequest("MATCH (s:`$bp` RETURN s"))
            assertEquals(QueryDiagnosticCodes.SYNTAX, syntax.diagnostics.first().code)
            val label = service.previewScope(ScopePreviewRequest("MATCH (s:`$bp-gone`) RETURN s"))
            assertEquals(QueryDiagnosticCodes.UNKNOWN_LABEL, label.diagnostics.single().code)
            val blank = service.previewScope(ScopePreviewRequest("   "))
            assertTrue(blank.diagnostics.isNotEmpty())
            val tooLong = service.previewScope(ScopePreviewRequest("MATCH (s:`$bp`) WHERE s.tier = '" + "x".repeat(2100) + "' RETURN s"))
            assertEquals(QueryDiagnosticCodes.QUERY_TOO_LONG, tooLong.diagnostics.single().code)
            listOf(syntax, label, blank, tooLong).forEach {
                assertEquals(0, it.total)
                assertTrue(it.byBlueprint.isEmpty() && it.byTeam.isEmpty() && it.sample.isEmpty())
                assertEquals(0, it.undetermined)
            }
        } finally {
            TestBlueprints.remove(bp)
        }
    }

    // -- The budgets (the tuned entity service is the seam) ----------------------------------------

    @Test
    fun `a deadline miss is a DEADLINE_EXCEEDED diagnostic`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cf-deadline", UserRole.ADMIN)
        val bp = unique("bp-cf-deadline")
        val id = unique("ent-cf-deadline")
        try {
            client.createBlueprint(frameworksBlueprint(bp))
            client.createEntity(entity(bp, id, listOf("x")))
            // Every read of the clock is ten seconds later than the last, so the first checkpoint trips.
            val ticks = AtomicLong(0)
            val tuned = TestEntities.tunedService(queryClock = { ticks.addAndGet(10_000_000_000L) })
            val preview = TestConformance.service(tuned).previewScope(ScopePreviewRequest("MATCH (s:`$bp`) RETURN s"))
            assertEquals(QueryDiagnosticCodes.DEADLINE_EXCEEDED, preview.diagnostics.single().code)
            assertEquals(0, preview.total)
            assertPermitsReturned(tuned)
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `an evaluation past the binding cap is a BINDING_LIMIT diagnostic`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cf-bind", UserRole.ADMIN)
        val xBp = unique("bp-cf-bind-x")
        val yBp = unique("bp-cf-bind-y")
        val zBp = unique("bp-cf-bind-z")
        val zIds = (1..60).map { unique("ent-cf-z$it") }
        val yIds = (1..60).map { unique("ent-cf-y$it") }
        val xIds = (1..40).map { unique("ent-cf-x$it") }
        try {
            client.createBlueprint(BlueprintRequest(identifier = zBp, title = "T", schema = BlueprintSchema()))
            client.createBlueprint(
                BlueprintRequest(
                    identifier = yBp, title = "T", schema = BlueprintSchema(),
                    relations = mapOf("next" to RelationDefinition(title = "Next", target = zBp, required = false, many = true)),
                ),
            )
            client.createBlueprint(
                BlueprintRequest(
                    identifier = xBp, title = "T", schema = BlueprintSchema(),
                    relations = mapOf("next" to RelationDefinition(title = "Next", target = yBp, required = false, many = true)),
                ),
            )
            // 40 x 60 x 60 = 144,000 bindings, past MAX_QUERY_BINDINGS (100,000).
            val toYs = buildJsonObject { put("next", JsonArray(yIds.map(::JsonPrimitive))) }
            val toZs = buildJsonObject { put("next", JsonArray(zIds.map(::JsonPrimitive))) }
            val documents = (
                zIds.map { EntityRequest(zBp, it, "T") } +
                    yIds.map { EntityRequest(yBp, it, "T", relations = toZs) } +
                    xIds.map { EntityRequest(xBp, it, "T", relations = toYs) }
                ).map { Json.encodeToJsonElement(it).jsonObject }
            val imported = client.postJson("/api/v1/entities/import", EntityImportRequest(documents))
            assertTrue(imported.body<EntityImportResponse>().results.all { it.status == OntologyImportStatus.CREATED })

            val tuned = TestEntities.tunedService()
            val preview = TestConformance.service(tuned)
                .previewScope(ScopePreviewRequest("MATCH (x:`$xBp`)-->(y:`$yBp`)-->(z:`$zBp`) RETURN z"))
            assertEquals(QueryDiagnosticCodes.BINDING_LIMIT, preview.diagnostics.single().code)
            assertEquals(0, preview.total)
            assertPermitsReturned(tuned)
        } finally {
            TestEntities.remove(*(xIds + yIds + zIds).toTypedArray())
            TestBlueprints.remove(xBp, yBp, zBp)
        }
    }

    @Test
    fun `a workspace too large for the ledger is a diagnostic, contention for it a 429`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("cf-ledger", UserRole.ADMIN)
        val bp = unique("bp-cf-ledger")
        val id = unique("ent-cf-ledger")
        val query = ScopePreviewRequest("MATCH (s:`$bp`) RETURN s")
        try {
            client.createBlueprint(frameworksBlueprint(bp))
            client.createEntity(entity(bp, id, listOf("x")))

            // One byte of capacity cannot hold the workspace even alone: the query's own fault, a 200 with a diagnostic.
            val tiny = TestEntities.tunedService(readLedger = ReadLedger(capacity = 1))
            val own = TestConformance.service(tiny).previewScope(query)
            assertEquals(QueryDiagnosticCodes.WORKSPACE_TOO_LARGE, own.diagnostics.single().code)
            assertPermitsReturned(tiny)

            // Exactly its own estimate fits; another read holding room makes the same read a contention 429.
            val probe = ReadLedger()
            TestConformance.service(TestEntities.tunedService(readLedger = probe)).previewScope(query)
            val estimate = probe.peak
            assertTrue(estimate > 0)
            val shared = ReadLedger(capacity = estimate)
            val holder = shared.open().also { it.reserve(1) }
            val contended = TestEntities.tunedService(readLedger = shared)
            assertFailsWith<TooManyRequestsException> { TestConformance.service(contended).previewScope(query) }
            assertPermitsReturned(contended)
            holder.close()
            assertEquals(1, TestConformance.service(contended).previewScope(query).total)
            assertEquals(0L, shared.inFlightBytes)
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `no free query permit is a 429 before anything is read`() = testApplication {
        usePostgresTestcontainer()
        val tuned = TestEntities.tunedService(queryPermits = 1)
        assertTrue(tuned.querySlots.tryAcquire(), "hold the only permit")
        try {
            assertFailsWith<TooManyRequestsException> {
                TestConformance.service(tuned).previewScope(ScopePreviewRequest("MATCH (s) RETURN s"))
            }
        } finally {
            tuned.querySlots.release()
        }
        assertEquals(1, tuned.querySlots.availablePermits)
    }

    private fun assertPermitsReturned(tuned: ch.nokillswit.entities.EntityService) =
        assertEquals(MAX_CONCURRENT_ENTITY_QUERIES, tuned.querySlots.availablePermits, "the query permit must be released")
}
