package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.conformance.ConformanceVerdict
import ch.nokillswit.conformance.decisiveVerdictSqlList
import ch.nokillswit.conformance.dueSql
import ch.nokillswit.conformance.newestRunnerHeadSql
import ch.nokillswit.conformance.latestHeadsOf
import ch.nokillswit.conformance.latestHeadsOfOpenRecords
import ch.nokillswit.conformance.latestRunnerHeadsOf
import ch.nokillswit.conformance.markedRunnerHeadsOf
import ch.nokillswit.conformance.markedRunnerHeadsOfOpenRecords
import ch.nokillswit.conformance.latestRunnerHeadsOfOpenRecords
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
import kotlin.test.assertTrue

/**
 * The newest-result reads cost O(records), not O(results): a record with thousands of results is still one index probe (the attestation
 * head since 2.40.0, the runner's since 2.41.0). Each head is proven correct over 5000 bulk-inserted rows plus the traps (a newer row
 * of the other source, a newer unknown verdict, a same-millisecond tie, another check id, a flood of newer ERROR results). The shipped
 * statements' PLANS are pinned in `ConformanceLatestHeadSqlPlanTest`.
 */
class ConformanceLatestHeadTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    /**
     * The SQL text of the reads carries the decisive verdicts as LITERALS (a generic plan cannot prove a partial index's predicate from a
     * parameter), so they must equal the predicate of the LIVE `idx_conformance_results_runner_decisive` (A-CR-1: `NOT_APPLICABLE` joined
     * PASS and FAIL). The predicate is read back from the migrated database, so a later migration that redefines the index cannot pass
     * silently. The plan tests pin that the statements really use the index.
     */
    @Test
    fun `the decisive verdict literals of the reads equal the predicate of the live decisive index`() = testApplication {
        usePostgresTestcontainer()
        val definition = suspendTransaction(sharedDatabaseForTests()) {
            TransactionManager.current().exec(
                "SELECT pg_get_indexdef('idx_conformance_results_runner_decisive'::regclass)",
                emptyList(),
                StatementType.SELECT,
            ) { row -> checkNotNull(row.get(0, String::class.java)) }?.toList().orEmpty().filterNotNull().single()
        }
        val predicate = definition.substringAfter(" WHERE ")
        val indexed = Regex("""'([A-Z_]+)'::""").findAll(predicate.substringAfter("verdict")).map { it.groupValues[1] }.toList()
        assertEquals(
            ConformanceVerdict.entries.filter { it != ConformanceVerdict.ERROR }.map { it.name }.sorted(),
            indexed.sorted(),
            "the live decisive index must cover exactly the decisive verdicts: $definition",
        )
        assertEquals(
            indexed.sorted(),
            Regex("""'([A-Z_]+)'""").findAll(decisiveVerdictSqlList()).map { it.groupValues[1] }.toList().sorted(),
            "the literal list of the reads must equal the index predicate: $definition",
        )
        assertTrue("'RUNNER'" in predicate, definition)
        // The longest verdict fits the widened column.
        assertTrue(ConformanceVerdict.entries.all { it.name.length <= 16 })
        // Every shipped read names the same literals.
        listOf(newestRunnerHeadSql("r.id = ?"), newestRunnerHeadSql("r.id = ?", withDiscountMarker = true), dueSql()).forEach {
            assertTrue("verdict IN (${decisiveVerdictSqlList()})" in it, it)
        }
    }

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
                    SELECT $busy, 'ATTESTATION', CASE WHEN g % 2 = 0 THEN 'PASS' ELSE 'FAIL' END, 1000 + g, 'bulk', $reporter, 'Bulk',
                           1000 + g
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
            // An ERROR is a runner's verdict, never an attestation's: a stray one must not decide a MANUAL record (F3).
            TestConformance.result(busy, reporter, "ERROR", 9_500_000)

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

    /**
     * The entity-level head reads pad their `r.id IN (...)` list to a power-of-two size (`quantizedForInList`, 2.59.0): the answer must
     * be the one of the unpadded list at every bucket boundary and wherever the real ids sit (the LAST element is the one repeated), and
     * the statement text must come in a handful of sizes, never one per record count.
     */
    @Test
    fun `an entity's head reads answer the same at every padded list size and use a handful of statement texts`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cf-pad", UserRole.ADMIN)
        val reporter = TestUsers.seed(uniqueEmail("cf-pad-rep"), "pw")
        val bp = unique("bp-cf-pad")
        val names = List(2) { unique("ent-cf-pad$it") }
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", blueprint(bp))
            val ids = names.map { admin.postJson("/api/v1/entities", entity(bp, it)).body<EntityResponse>().id }
            TestConformance.service().pushRule(key, conformanceRule(key, manualCadence = 30), reporter)
            ids.forEach { TestConformance.openRecord(key, it) }
            val first = TestConformance.openRecordId(key, ids[0])
            val second = TestConformance.openRecordId(key, ids[1])
            val firstResult = TestConformance.result(first, reporter, "PASS", 1_000)
            val secondResult = TestConformance.result(second, reporter, "FAIL", 2_000)
            val real = listOf(first, second)
            val expected = mapOf(first to firstResult, second to secondResult)
            // Ids no record has (the sequence never reaches them), so only the real ones can answer.
            fun fillers(n: Int) = List(n) { 2_000_000_000u - it.toUInt() }
            for (size in listOf(2, 3, 4, 5, 7, 8, 9, 16, 17, 31, 33)) {
                val tail = real + fillers(size - 2)
                val head = fillers(size - 2) + real
                val middle = fillers((size - 2) / 2) + real + fillers(size - 2 - (size - 2) / 2)
                listOf(tail, head, middle).forEach { list ->
                    val heads = suspendTransaction(sharedDatabaseForTests()) { latestHeadsOf(list) }
                    assertEquals(expected, heads.mapValues { it.value.resultId }, "size $size, $list")
                }
            }
            val texts = (1..1000).map { ch.nokillswit.conformance.recordIdPredicate(List(it) { i -> i.toUInt() }) }
            assertTrue(texts.map { it.first }.toSet().size <= 11, "one text per power-of-two bucket, not one per count")
            assertTrue(texts.all { (sql, args) -> sql.count { it == '?' } == args.size }, "one bound argument per marker")
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    private fun blueprint(id: String) = BlueprintRequest(
        identifier = id,
        title = "T",
        schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "string"))),
        ownership = OwnershipDefinition(type = "Direct"),
    )

    private fun entity(bp: String, id: String) =
        EntityRequest(blueprint = bp, identifier = id, title = "T", properties = buildJsonObject { put("tier", "x") })

    @Test
    fun `the runner head ranks a decisive result over 5000 newer ERRORs, then the newest ERROR, and ignores other checks and sources`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("cf-rhead", UserRole.ADMIN)
            val reporter = TestUsers.seed(uniqueEmail("cf-rhead-rep"), "pw")
            val bp = unique("bp-cf-rhead")
            val names = List(5) { unique("ent-cf-rh$it") }
            val key = uniqueRuleKey()
            val check = "check-" + UUID.randomUUID().toString().substring(0, 8)
            val query = "MATCH (s:`$bp`) RETURN s"
            try {
                admin.postJson("/api/v1/blueprints", blueprint(bp))
                val ids = names.map { admin.postJson("/api/v1/entities", entity(bp, it)).body<EntityResponse>().id }
                val service = TestConformance.service()
                service.pushRule(key, conformanceRule(key, query = query, checkId = check), reporter)
                ids.forEach { TestConformance.openRecord(key, it) }
                val records = ids.map { TestConformance.openRecordId(key, it) }
                val busy = records[0]
                val errorOnly = records[1]
                val noisy = records[2]
                val quiet = records[3]
                val empty = records[4]

                // busy: ONE PASS at 1000, then 5000 newer ERRORs of the same check by the same source.
                val passId = TestConformance.runnerResult(busy, reporter, "PASS", 1_000, check)
                suspendTransaction(sharedDatabaseForTests()) {
                    TransactionManager.current().exec(
                        """
                        INSERT INTO conformance_results
                            (record_id, source, verdict, checked_at, note, reporter_id, reporter_name, created_at, check_id, run_id)
                        SELECT $busy, 'RUNNER', 'ERROR', 10000 + g, 'boom', $reporter, 'ci', 10000 + g, '$check', 'flood-' || g
                        FROM generate_series(1, 5000) AS g
                        """.trimIndent(),
                    )
                }
                // errorOnly: no PASS/FAIL at all: the newest ERROR (the greater id breaking a tie) is the head.
                TestConformance.runnerResult(errorOnly, reporter, "ERROR", 2_000, check)
                val newestError = TestConformance.runnerResult(errorOnly, reporter, "ERROR", 3_000, check)
                // noisy: traps only: another check's PASS, an attestation, an unknown verdict, a result of a row with no runner members.
                TestConformance.runnerResult(noisy, reporter, "PASS", 4_000, "another-check")
                TestConformance.result(noisy, reporter, "PASS", 5_000)
                TestConformance.runnerResult(noisy, reporter, "GARBAGE", 6_000, check)
                TestConformance.result(noisy, reporter, "PASS", 7_000, source = "RUNNER")
                // quiet: an older FAIL, a newer PASS (newest wins), a same-millisecond tie broken by id, and (A-CR-1) a NOT_APPLICABLE that
                // wins such a tie at a later millisecond; a newer ERROR ranks behind it.
                TestConformance.runnerResult(quiet, reporter, "FAIL", 1_000, check)
                TestConformance.runnerResult(quiet, reporter, "PASS", 2_000, check)
                TestConformance.runnerResult(quiet, reporter, "FAIL", 2_000, check)
                TestConformance.runnerResult(quiet, reporter, "PASS", 4_000, check)
                val tied = TestConformance.runnerResult(quiet, reporter, "NOT_APPLICABLE", 4_000, check)
                TestConformance.runnerResult(quiet, reporter, "ERROR", 9_000, check)

                val expected = mapOf(
                    busy to Triple(passId, ConformanceVerdict.PASS, 1_000L),
                    errorOnly to Triple(newestError, ConformanceVerdict.ERROR, 3_000L),
                    quiet to Triple(tied, ConformanceVerdict.NOT_APPLICABLE, 4_000L),
                )
                suspend fun assertHeads(heads: Map<UInt, ch.nokillswit.conformance.ResultHead>) {
                    assertEquals(expected.keys, heads.keys, "no head for a record with no result of this check (noisy, empty)")
                    expected.forEach { (record, want) ->
                        val head = heads.getValue(record)
                        assertEquals(want.first, head.resultId, "result of $record")
                        assertEquals(want.second, head.verdict, "verdict of $record")
                        assertEquals(want.third, head.checkedAt, "time of $record")
                    }
                }
                assertHeads(suspendTransaction(sharedDatabaseForTests()) { latestRunnerHeadsOfOpenRecords(TestConformance.ruleId(key)!!) })
                val all = listOf(busy, errorOnly, noisy, quiet, empty)
                assertHeads(suspendTransaction(sharedDatabaseForTests()) { latestRunnerHeadsOf(all) })
                assertEquals(emptyMap(), suspendTransaction(sharedDatabaseForTests()) { latestRunnerHeadsOf(emptyList()) })

                // The attestation read of the same records never sees a runner row, and the runner read never sees an attestation.
                assertEquals(emptyMap(), suspendTransaction(sharedDatabaseForTests()) { latestHeadsOf(listOf(busy, errorOnly, quiet)) })

                // Amending the rule's check id resets every record: the old results are kept and ignored.
                service.pushRule(key, conformanceRule(key, 2, query = query, checkId = "amended-$check"), reporter)
                assertEquals(
                    emptyMap(),
                    suspendTransaction(sharedDatabaseForTests()) { latestRunnerHeadsOfOpenRecords(TestConformance.ruleId(key)!!) },
                )
                assertEquals(5010, TestConformance.resultRows(key).count { it.checkId == check }, "nothing was deleted by the amendment")
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `a discounted key's runner rows are skipped by the head, and only the marker shape flags the record they were the head of`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("cf-disc", UserRole.ADMIN)
            val honest = TestUsers.seed(uniqueEmail("cf-disc-rep"), "pw")
            val (discountedId, _, discounted) = mintDiscountedKey()
            val bp = unique("bp-cf-disc")
            val names = List(5) { unique("ent-cf-dc$it") }
            val key = uniqueRuleKey()
            val check = "check-" + UUID.randomUUID().toString().substring(0, 8)
            try {
                admin.postJson("/api/v1/blueprints", blueprint(bp))
                val ids = names.map { admin.postJson("/api/v1/entities", entity(bp, it)).body<EntityResponse>().id }
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), honest)
                ids.forEach { TestConformance.openRecord(key, it) }
                val records = ids.map { TestConformance.openRecordId(key, it) }
                val newerDiscounted = records[0]
                val onlyDiscounted = records[1]
                val olderDiscounted = records[2]
                val errors = records[3]
                val onlyError = records[4]
                // newerDiscounted: an honest PASS, then a NEWER discounted FAIL: the honest one is the head, and the marker says so.
                val honestPass = TestConformance.runnerResult(newerDiscounted, honest, "PASS", 1_000, check)
                TestConformance.runnerResult(newerDiscounted, discounted, "FAIL", 2_000, check)
                // onlyDiscounted: nothing but a discounted PASS: no head at all, yet flagged.
                TestConformance.runnerResult(onlyDiscounted, discounted, "PASS", 3_000, check)
                // olderDiscounted: an honest FAIL newer than a discounted PASS: the newest PASS/FAIL is honest, so no flag.
                val honestFail = TestConformance.runnerResult(olderDiscounted, honest, "FAIL", 5_000, check)
                TestConformance.runnerResult(olderDiscounted, discounted, "PASS", 4_000, check)
                // errors: a newer discounted ERROR over an honest one: the honest ERROR is the head; no flag (an ERROR is never a verdict).
                val honestError = TestConformance.runnerResult(errors, honest, "ERROR", 6_000, check)
                TestConformance.runnerResult(errors, discounted, "ERROR", 7_000, check)
                // onlyError: a discounted ERROR alone is skipped without a flag.
                TestConformance.runnerResult(onlyError, discounted, "ERROR", 8_000, check)
                val ruleId = TestConformance.ruleId(key)!!

                suspend fun plain() = suspendTransaction(sharedDatabaseForTests()) { latestRunnerHeadsOfOpenRecords(ruleId) }
                suspend fun marked() = suspendTransaction(sharedDatabaseForTests()) { markedRunnerHeadsOfOpenRecords(ruleId) }
                val heads = plain()
                assertEquals(setOf(newerDiscounted, olderDiscounted, errors), heads.keys)
                assertEquals(honestPass, heads.getValue(newerDiscounted).resultId)
                assertEquals(honestFail, heads.getValue(olderDiscounted).resultId)
                assertEquals(honestError, heads.getValue(errors).resultId)
                assertEquals(ConformanceVerdict.ERROR, heads.getValue(errors).verdict)
                val withMarker = marked()
                assertEquals(
                    heads.mapValues { it.value.resultId },
                    withMarker.heads.mapValues { it.value.resultId },
                    "the marker shape's heads are the plain ones",
                )
                assertEquals(setOf(newerDiscounted, onlyDiscounted), withMarker.discounted)
                // The id-list read of an entity's Rules section is the same selection.
                val byIds = suspendTransaction(sharedDatabaseForTests()) { markedRunnerHeadsOf(records) }
                assertEquals(withMarker.discounted, byIds.discounted)
                assertEquals(heads.keys, byIds.heads.keys)
                assertEquals(emptyMap(), suspendTransaction(sharedDatabaseForTests()) { markedRunnerHeadsOf(emptyList()) }.heads)

                // Counting the key again restores every row: nothing was deleted, and nothing is flagged.
                TestIntegrationClients.service.setResultsDiscount(discountedId, false)
                assertEquals(records.toSet(), plain().keys)
                assertEquals(ConformanceVerdict.FAIL, plain().getValue(newerDiscounted).verdict)
                assertEquals(emptySet(), marked().discounted)
            } finally {
                TestIntegrationClients.service.revoke(discountedId)
                TestConformance.purge(key)
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
            }
        }
}
