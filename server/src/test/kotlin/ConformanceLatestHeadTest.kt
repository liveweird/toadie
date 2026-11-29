package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.conformance.ConformanceVerdict
import ch.nokillswit.conformance.latestHeadsOf
import ch.nokillswit.conformance.latestHeadsOfOpenRecords
import ch.nokillswit.conformance.newestAttestationSql
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The newest-attestation read costs O(records), not O(results) (2.40.0): a record with thousands of results is still one index probe.
 * The head is proven correct over 5000 bulk-inserted rows plus the traps (a newer runner row, a newer unknown verdict, a same-millisecond
 * tie), and the shipped statement's plan is pinned to a `Limit` over an index scan under the lateral (sequential scans disabled for
 * the probe, so the pin is about the plan SHAPE the query allows, never the planner's cost mood on a small test table).
 */
class ConformanceLatestHeadTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    @Test
    fun `a record with 5000 results resolves its newest attestation, ignoring a runner row and an unknown verdict`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cf-head", UserRole.ADMIN)
        val reporter = TestUsers.seed(uniqueEmail("cf-head-rep"), "pw")
        val bp = unique("bp-cf-head")
        val names = List(2) { unique("ent-cf-head$it") }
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
            val ids = names.map {
                admin.postJson(
                    "/api/v1/entities",
                    EntityRequest(blueprint = bp, identifier = it, title = "T", properties = buildJsonObject { put("tier", "x") }),
                ).body<EntityResponse>().id
            }
            TestConformance.service().pushRule(key, conformanceRule(key, manualCadence = 30), reporter)
            ids.forEach { TestConformance.openRecord(key, it) }
            val busy = TestConformance.openRecordId(key, ids[0])
            val quiet = TestConformance.openRecordId(key, ids[1])

            suspendTransaction(sharedDatabaseForTests()) {
                TransactionManager.current().exec(
                    """
                    INSERT INTO conformance_results (record_id, source, verdict, checked_at, note, reporter_id, reporter_name, created_at)
                    SELECT $busy, 'ATTESTATION', CASE WHEN g % 2 = 0 THEN 'PASS' ELSE 'FAIL' END, 1000 + g, 'bulk', $reporter, 'Bulk', 1000 + g
                    FROM generate_series(1, 5000) AS g
                    """.trimIndent(),
                )
            }
            // 5000 is the newest of the bulk (a PASS, checked_at 6000). The traps: two results in one millisecond (the greater id wins),
            // a newer RUNNER row, and a newest row whose verdict this build does not know.
            TestConformance.result(busy, reporter, "PASS", 7_000_000)
            val tiedWinner = TestConformance.result(busy, reporter, "FAIL", 7_000_000)
            TestConformance.result(busy, reporter, "PASS", 9_000_000, source = "RUNNER")
            TestConformance.result(busy, reporter, "GARBAGE", 8_000_000)

            val heads = suspendTransaction(sharedDatabaseForTests()) { latestHeadsOfOpenRecords(TestConformance.ruleId(key)!!) }
            assertEquals(setOf(busy), heads.keys, "a record without results has no head")
            val head = heads.getValue(busy)
            assertEquals(tiedWinner, head.resultId)
            assertEquals(ConformanceVerdict.FAIL, head.verdict)
            assertEquals(7_000_000L, head.checkedAt)

            val byIds = suspendTransaction(sharedDatabaseForTests()) { latestHeadsOf(listOf(busy, quiet)) }
            assertEquals(setOf(busy), byIds.keys)
            assertEquals(tiedWinner, byIds.getValue(busy).resultId)
            assertEquals(emptyMap(), suspendTransaction(sharedDatabaseForTests()) { latestHeadsOf(emptyList()) })

            // A record whose newest rows are all excluded falls back to its newest VALID attestation.
            val validOne = TestConformance.result(quiet, reporter, "PASS", 1_000)
            TestConformance.result(quiet, reporter, "GARBAGE", 2_000)
            TestConformance.result(quiet, reporter, "FAIL", 3_000, source = "RUNNER")
            val fallback = suspendTransaction(sharedDatabaseForTests()) { latestHeadsOf(listOf(quiet)) }
            assertEquals(validOne, fallback.getValue(quiet).resultId)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the shipped statement plans a Limit over an index scan under the lateral, never a scan of every result`() = testApplication {
        usePostgresTestcontainer()
        // The statement's own placeholders, bound to literals for EXPLAIN (the values do not change the plan's shape).
        val literals = ArrayDeque(listOf("'ATTESTATION'") + ConformanceVerdict.entries.map { "'${it.name}'" } + "1")
        val sql = newestAttestationSql("r.rule_id = ? AND r.left_at IS NULL")
            .map { if (it == '?') literals.removeFirst() else it.toString() }
            .joinToString("")
        val plan = suspendTransaction(sharedDatabaseForTests()) {
            val tx = TransactionManager.current()
            tx.exec("SET LOCAL enable_seqscan = off")
            tx.exec("EXPLAIN $sql", explicitStatementType = StatementType.SELECT) { row -> row.get(0, String::class.java).orEmpty() }
                ?.toList().orEmpty().filterNotNull().joinToString("\n")
        }
        assertTrue("Limit" in plan, plan)
        assertTrue("Index Scan using idx_conformance_results_record on conformance_results" in plan, plan)
        assertFalse(Regex("Seq Scan on conformance_results").containsMatchIn(plan), plan)
    }
}
