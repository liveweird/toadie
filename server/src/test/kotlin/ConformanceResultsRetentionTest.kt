package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.conformance.AttestationRequest
import ch.nokillswit.conformance.ConformanceResultsRequest
import ch.nokillswit.conformance.attest
import ch.nokillswit.conformance.conformanceQueryFactsSql
import ch.nokillswit.conformance.due
import ch.nokillswit.conformance.latestHeadsOf
import ch.nokillswit.conformance.markedRunnerHeadsOf
import ch.nokillswit.conformance.reportResults
import ch.nokillswit.conformance.trimResultsInTransaction
import ch.nokillswit.entities.EntityRequest
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The retention of `conformance_results` (2.88.0, `conformance.resultsKept`): the newest N of one record and one source stay, plus the
 * newest row of every `(check id, verdict, reporter)` group, so every head, due and `$rules` read answers EXACTLY as before the trim
 * (`ConformanceResultsTrim.kt`). The cases seed the rows of a record directly and compare a snapshot of every read before and after one
 * trim; the writers' cases prove the attestation and the runner batch trim the records they touched, and only those.
 */
class ConformanceResultsRetentionTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private class Fixture(val bp: String, val key: String, val check: String, val identifiers: List<String>, val entityIds: List<UInt>)

    /** A blueprint, [count] entities and a pushed rule (MANUAL when [manual]) with an open record each. */
    private suspend fun fixture(prefix: String, count: Int, manual: Boolean, pusher: UInt): Fixture {
        val bp = unique("bp-$prefix")
        TestBlueprints.service.create(
            BlueprintRequest(
                identifier = bp, title = "T",
                schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "string"))),
            ),
            pusher,
        )
        val identifiers = List(count) { unique("ent-$prefix$it") }
        val ids = identifiers.map { TestEntities.service.create(EntityRequest(bp, it, "T"), pusher).id }
        val key = uniqueRuleKey()
        val check = unique("chk")
        val query = "MATCH (s:`$bp`) RETURN s"
        TestConformance.service().pushRule(
            key,
            if (manual) conformanceRule(key, query = query, manualCadence = 30) else conformanceRule(key, query = query, checkId = check),
            pusher,
        )
        ids.forEach { TestConformance.openRecord(key, it) }
        return Fixture(bp, key, check, identifiers, ids)
    }

    private suspend fun cleanup(fixture: Fixture) {
        TestConformance.purge(fixture.key)
        TestEntities.remove(*fixture.identifiers.toTypedArray())
        TestBlueprints.remove(fixture.bp)
    }

    private suspend fun resultIds(recordId: UInt, source: String? = null): List<UInt> = suspendTransaction(sharedDatabaseForTests()) {
        val onlySource = source?.let { " AND source = '$it'" }.orEmpty()
        val sql = "SELECT id FROM conformance_results WHERE record_id = $recordId$onlySource ORDER BY id"
        TransactionManager.current().exec(sql, emptyList(), StatementType.SELECT) { it.get(0, Int::class.javaObjectType) }
            ?.toList().orEmpty().filterNotNull().map { it.toUInt() }
    }

    /** [count] rows of one source/verdict/reporter for [recordId], `checked_at` [firstAt], [firstAt] + 1 …, run ids unique per row. */
    private suspend fun bulk(
        recordId: UInt,
        reporter: UInt,
        count: Int,
        firstAt: Long,
        verdict: String,
        source: String,
        checkId: String?,
    ) {
        val runId = if (checkId == null) "NULL" else "'r-' || g || '-' || $firstAt || '-' || '$verdict'"
        val check = if (checkId == null) "NULL" else "'$checkId'"
        suspendTransaction(sharedDatabaseForTests()) {
            TransactionManager.current().exec(
                """
                INSERT INTO conformance_results
                    (record_id, source, verdict, checked_at, note, reporter_id, reporter_name, created_at, check_id, run_id)
                SELECT $recordId, '$source', '$verdict', $firstAt + g, 'bulk', $reporter, 'Bulk', $firstAt + g, $check, $runId
                FROM generate_series(0, ${count - 1}) AS g
                """.trimIndent(),
            )
        }
    }

    /** Every read that answers from results, for the records: heads of both sources, the discount marker, `$violations` facts and due. */
    private suspend fun answers(fixture: Fixture, records: List<UInt>): List<String> {
        val reads = suspendTransaction(sharedDatabaseForTests()) {
            val ruleId = checkNotNull(TestConformance.ruleId(fixture.key))
            val attestations = latestHeadsOf(records).toSortedMap()
                .map { "A ${it.key}: ${it.value.resultId} ${it.value.verdict} ${it.value.checkedAt}" }
            val marked = markedRunnerHeadsOf(records)
            val runners = marked.heads.toSortedMap().map { "R ${it.key}: ${it.value.resultId} ${it.value.verdict} ${it.value.checkedAt}" }
            val discounted = marked.discounted.sorted().map { "D $it" }
            val facts = TransactionManager.current().exec(
                conformanceQueryFactsSql(ruleSlots = 1),
                listOf(IntegerColumnType() to ruleId.toInt(), IntegerColumnType() to 1000),
                StatementType.SELECT,
            ) { row -> (0 until FACT_COLUMNS).joinToString("|") { "${row.get(it, Any::class.java)}" } }
                ?.toList().orEmpty().filterNotNull().sorted().map { "F $it" }
            attestations + runners + discounted + facts
        }
        val due = TestConformance.service().due(fixture.check, 200).items.filter { it.rule == fixture.key }
            .map { "due ${it.entity.identifier} ${it.reason}" }.sorted()
        return reads + due
    }

    private suspend fun trim(pairs: List<Pair<UInt, String>>, kept: Int) {
        suspendTransaction(sharedDatabaseForTests()) { trimResultsInTransaction(pairs, kept) }
    }

    @Test
    fun `sixty runner ERRORs after one PASS keep the PASS, and every read answers as before the trim`() = testApplication {
        usePostgresTestcontainer()
        val pusher = TestUsers.seed(uniqueEmail("cf-ret"), "pw")
        val honest = TestUsers.seed(uniqueEmail("cf-ret-rep"), "pw")
        val fixture = fixture("cf-ret", 1, manual = false, pusher)
        try {
            val record = TestConformance.openRecordId(fixture.key, fixture.entityIds.single())
            val pass = TestConformance.runnerResult(record, honest, "PASS", System.currentTimeMillis() - 86_400_000, fixture.check)
            bulk(record, honest, 60, System.currentTimeMillis() - 3_600_000, "ERROR", "RUNNER", fixture.check)
            val before = answers(fixture, listOf(record))
            assertTrue(before.any { it.startsWith("R $record: $pass PASS") }, "the PASS is the head despite the newer ERRORs: $before")

            trim(listOf(record to "RUNNER"), kept = 10)

            val rows = resultIds(record)
            assertEquals(11, rows.size, "the newest 10 ERRORs and the one PASS (the newest of its group)")
            assertTrue(pass in rows)
            assertEquals(before, answers(fixture, listOf(record)))
        } finally {
            cleanup(fixture)
        }
    }

    @Test
    fun `a discounted key's sixty results keep the last counted one, and the discount marker is unchanged`() = testApplication {
        usePostgresTestcontainer()
        val pusher = TestUsers.seed(uniqueEmail("cf-ret-d"), "pw")
        val honest = TestUsers.seed(uniqueEmail("cf-ret-drep"), "pw")
        val (discountedId, _, discounted) = mintDiscountedKey()
        val fixture = fixture("cf-ret-d", 1, manual = false, pusher)
        try {
            val record = TestConformance.openRecordId(fixture.key, fixture.entityIds.single())
            val counted = TestConformance.runnerResult(record, honest, "PASS", 1_000, fixture.check)
            bulk(record, discounted, 60, 2_000, "PASS", "RUNNER", fixture.check)
            val before = answers(fixture, listOf(record))
            assertTrue(before.any { it.startsWith("R $record: $counted PASS") }, "the discounted rows are ignored by the head: $before")
            assertTrue("D $record" in before, "and flagged: $before")

            trim(listOf(record to "RUNNER"), kept = 10)

            assertTrue(counted in resultIds(record), "the last counted result stays")
            assertEquals(11, resultIds(record).size)
            assertEquals(before, answers(fixture, listOf(record)))
        } finally {
            TestIntegrationClients.service.revoke(discountedId)
            cleanup(fixture)
        }
    }

    @Test
    fun `a changed check id keeps the old check's newest row`() = testApplication {
        usePostgresTestcontainer()
        val pusher = TestUsers.seed(uniqueEmail("cf-ret-c"), "pw")
        val reporter = TestUsers.seed(uniqueEmail("cf-ret-crep"), "pw")
        val fixture = fixture("cf-ret-c", 1, manual = false, pusher)
        try {
            val record = TestConformance.openRecordId(fixture.key, fixture.entityIds.single())
            // The SAME verdict and reporter on both sides: only the check id separates the groups, so a grouping without it would
            // find the old row "superseded" by the newer rows of the new check and trim it.
            val old = TestConformance.runnerResult(record, reporter, "PASS", 1_000, "chk-old-${fixture.check}")
            bulk(record, reporter, 60, 2_000, "PASS", "RUNNER", fixture.check)
            val before = answers(fixture, listOf(record))

            trim(listOf(record to "RUNNER"), kept = 10)

            assertTrue(old in resultIds(record), "the old check's only row is the newest of its group")
            assertEquals(before, answers(fixture, listOf(record)))
            // A record whose check id is amended back to the old one reads that row again, exactly as before the trim.
            suspendTransaction(sharedDatabaseForTests()) {
                TransactionManager.current().exec(
                    "UPDATE conformance_records SET check_id = 'chk-old-${fixture.check}' WHERE id = $record",
                )
            }
            val heads = suspendTransaction(sharedDatabaseForTests()) { markedRunnerHeadsOf(listOf(record)) }
            assertEquals(old, heads.heads.getValue(record).resultId)
        } finally {
            cleanup(fixture)
        }
    }

    @Test
    fun `attestations and runner results of one record are counted separately`() = testApplication {
        usePostgresTestcontainer()
        val pusher = TestUsers.seed(uniqueEmail("cf-ret-s"), "pw")
        val reporter = TestUsers.seed(uniqueEmail("cf-ret-srep"), "pw")
        val fixture = fixture("cf-ret-s", 1, manual = false, pusher)
        try {
            val record = TestConformance.openRecordId(fixture.key, fixture.entityIds.single())
            bulk(record, reporter, 60, 1_000, "PASS", "ATTESTATION", null)
            bulk(record, reporter, 60, 1_000, "ERROR", "RUNNER", fixture.check)

            trim(listOf(record to "ATTESTATION"), kept = 10)
            assertEquals(10, resultIds(record, "ATTESTATION").size, "the attestations are cut to the window")
            assertEquals(60, resultIds(record, "RUNNER").size, "the runner rows were not named, so not touched")

            trim(listOf(record to "RUNNER"), kept = 10)
            assertEquals(10, resultIds(record, "ATTESTATION").size)
            assertEquals(10, resultIds(record, "RUNNER").size)
            // A trim of a record that is within its window changes nothing, and an unknown pair is a no-op.
            val settled = resultIds(record)
            trim(listOf(record to "RUNNER", record to "ATTESTATION", 999_999_999u to "RUNNER"), kept = 10)
            assertEquals(settled, resultIds(record))
        } finally {
            cleanup(fixture)
        }
    }

    @Test
    fun `an attestation trims its own record and no other, keeping the newest row of a verdict past the window`() = testApplication {
        usePostgresTestcontainer()
        val pusher = TestUsers.seed(uniqueEmail("cf-ret-a"), "pw")
        val attester = TestUsers.seed(uniqueEmail("cf-ret-arep"), "pw")
        val fixture = fixture("cf-ret-a", 2, manual = true, pusher)
        val service = TestConformance.service(resultsKept = 10)
        try {
            val (mine, other) = fixture.entityIds.map { TestConformance.openRecordId(fixture.key, it) }
            // The oldest row is the only FAIL: nothing newer shares its group, so the trim must keep it.
            val fail = TestConformance.result(mine, attester, "FAIL", 1_000)
            bulk(mine, attester, 59, 2_000, "PASS", "ATTESTATION", null)
            bulk(other, attester, 59, 2_000, "PASS", "ATTESTATION", null)

            service.attest(fixture.entityIds[0], fixture.key, AttestationRequest("PASS", "reviewed"), attester)

            val rows = resultIds(mine)
            assertEquals(11, rows.size, "the newest 10 and the lone FAIL")
            assertTrue(fail in rows)
            assertEquals(59, resultIds(other).size, "the other record was not written, so it is not trimmed")
        } finally {
            cleanup(fixture)
        }
    }

    @Test
    fun `a runner batch trims every record it stored and no other`() = testApplication {
        usePostgresTestcontainer()
        val pusher = TestUsers.seed(uniqueEmail("cf-ret-b"), "pw")
        val reporter = TestUsers.seed(uniqueEmail("cf-ret-brep"), "pw")
        val fixture = fixture("cf-ret-b", 3, manual = false, pusher)
        val service = TestConformance.service(resultsKept = 10)
        try {
            val records = fixture.entityIds.map { TestConformance.openRecordId(fixture.key, it) }
            val passes = records.map { TestConformance.runnerResult(it, reporter, "PASS", 1_000, fixture.check) }
            records.forEach { bulk(it, reporter, 59, 2_000, "ERROR", "RUNNER", fixture.check) }
            val untouched = resultIds(records[2])

            val now = System.currentTimeMillis()
            val rows = (0..1).map {
                resultRow(fixture.key, fixture.check, now, "ERROR", blueprint = fixture.bp, identifier = fixture.identifiers[it])
            }
            service.reportResults(ConformanceResultsRequest(unique("run"), rows), reporter, "ci-retention", bound = false)

            for (index in 0..1) {
                val stored = resultIds(records[index])
                assertEquals(11, stored.size, "the newest 10 ERRORs and the PASS, for record $index")
                assertTrue(passes[index] in stored)
            }
            assertEquals(untouched, resultIds(records[2]), "the record the batch did not name keeps every row")
            assertNotEquals(0, untouched.size)
        } finally {
            cleanup(fixture)
        }
    }

    @Test
    fun `a back-dated ACCEPTED row beyond the window survives its own batch and its retry is a DUPLICATE`() = testApplication {
        usePostgresTestcontainer()
        val pusher = TestUsers.seed(uniqueEmail("cf-ret-bd"), "pw")
        val reporter = TestUsers.seed(uniqueEmail("cf-ret-bdrep"), "pw")
        val fixture = fixture("cf-ret-bd", 1, manual = false, pusher)
        val service = TestConformance.service(resultsKept = 10)
        try {
            val record = TestConformance.openRecordId(fixture.key, fixture.entityIds.single())
            val now = System.currentTimeMillis()
            // Fifty-nine newer ERRORs of the same group: a row of this group checked days ago ranks far beyond the window of 10 AND has
            // a newer row of its group, so only "the write's own rows are never trimmed by that write" keeps it.
            bulk(record, reporter, 59, now - 3_600_000, "ERROR", "RUNNER", fixture.check)
            val run = unique("run")
            val identifier = fixture.identifiers.single()
            val fiveDaysAgo = now - 5 * 86_400_000L
            val backDated = resultRow(fixture.key, fixture.check, fiveDaysAgo, "ERROR", blueprint = fixture.bp, identifier = identifier)

            val first = service.reportResults(ConformanceResultsRequest(run, listOf(backDated)), reporter, "ci-retention", bound = false)
            assertEquals(listOf("ACCEPTED"), first.results.map { it.status })
            assertEquals(1, runRows(record, run).size, "ACCEPTED means the result was stored, in its own batch")

            val retry = service.reportResults(ConformanceResultsRequest(run, listOf(backDated)), reporter, "ci-retention", bound = false)
            assertEquals(listOf("DUPLICATE"), retry.results.map { it.status })

            // The accepted edge: a LATER write ranks it like any other row and trims it, and the retry is then judged new.
            service.reportResults(
                ConformanceResultsRequest(
                    unique("run"),
                    listOf(resultRow(fixture.key, fixture.check, now, "ERROR", blueprint = fixture.bp, identifier = identifier)),
                ),
                reporter, "ci-retention", bound = false,
            )
            assertEquals(emptyList(), runRows(record, run), "a later write trimmed the back-dated row")
            val judgedNew = service.reportResults(
                ConformanceResultsRequest(run, listOf(backDated)), reporter, "ci-retention", bound = false,
            )
            assertEquals(listOf("ACCEPTED"), judgedNew.results.map { it.status })
        } finally {
            cleanup(fixture)
        }
    }

    private suspend fun runRows(recordId: UInt, runId: String): List<UInt> = suspendTransaction(sharedDatabaseForTests()) {
        val sql = "SELECT id FROM conformance_results WHERE record_id = $recordId AND run_id = '$runId' ORDER BY id"
        TransactionManager.current().exec(sql, emptyList(), StatementType.SELECT) { it.get(0, Int::class.javaObjectType) }
            ?.toList().orEmpty().filterNotNull().map { it.toUInt() }
    }

    @Test
    fun `a write that fails after the trim rolls the trim back and leaves every row`() = testApplication {
        usePostgresTestcontainer()
        val pusher = TestUsers.seed(uniqueEmail("cf-ret-rb"), "pw")
        val attester = TestUsers.seed(uniqueEmail("cf-ret-rbrep"), "pw")
        val runner = TestUsers.seed(uniqueEmail("cf-ret-rbrun"), "pw")
        val manual = fixture("cf-ret-rba", 1, manual = true, pusher)
        val automated = fixture("cf-ret-rbr", 1, manual = false, pusher)
        val service = TestConformance.service(resultsKept = 10)
        val suffix = UUID.randomUUID().toString().replace("-", "")
        fun execute(sql: String) = java.sql.DriverManager.getConnection(
            PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password,
        ).use { connection -> connection.createStatement().use { it.execute(sql) } }
        try {
            val mine = TestConformance.openRecordId(manual.key, manual.entityIds.single())
            val theirs = TestConformance.openRecordId(automated.key, automated.entityIds.single())
            bulk(mine, attester, 59, 2_000, "PASS", "ATTESTATION", null)
            bulk(theirs, runner, 59, 2_000, "ERROR", "RUNNER", automated.check)
            val beforeMine = resultIds(mine)
            val beforeTheirs = resultIds(theirs)
            // A DEFERRED constraint trigger fires at COMMIT, after the write has inserted and trimmed: failing it undoes both.
            execute(
                """
                CREATE FUNCTION fail_cfret_$suffix() RETURNS trigger LANGUAGE plpgsql AS ${'$'}body${'$'}
                BEGIN
                    IF NEW.reporter_id IN ($attester, $runner) THEN RAISE EXCEPTION 'forced commit failure'; END IF;
                    RETURN NULL;
                END ${'$'}body${'$'}
                """.trimIndent(),
            )
            execute(
                "CREATE CONSTRAINT TRIGGER fail_cfret_$suffix AFTER INSERT ON conformance_results DEFERRABLE INITIALLY DEFERRED " +
                    "FOR EACH ROW EXECUTE FUNCTION fail_cfret_$suffix()",
            )
            try {
                assertFails { service.attest(manual.entityIds.single(), manual.key, AttestationRequest("PASS", "reviewed"), attester) }
                val row = resultRow(
                    automated.key, automated.check, System.currentTimeMillis(), "ERROR",
                    blueprint = automated.bp, identifier = automated.identifiers.single(),
                )
                assertFails {
                    service.reportResults(ConformanceResultsRequest(unique("run"), listOf(row)), runner, "ci-retention", bound = false)
                }
                assertEquals(beforeMine, resultIds(mine), "neither the attestation nor its trim survived")
                assertEquals(beforeTheirs, resultIds(theirs), "neither the runner row nor its trim survived")
            } finally {
                execute("DROP TRIGGER fail_cfret_$suffix ON conformance_results")
                execute("DROP FUNCTION fail_cfret_$suffix()")
            }
            service.attest(manual.entityIds.single(), manual.key, AttestationRequest("PASS", "reviewed"), attester)
            assertEquals(10, resultIds(mine).size, "the same write trims once the trigger is gone")
        } finally {
            cleanup(manual)
            cleanup(automated)
        }
    }

    @Test
    fun `the service refuses a number kept outside 10 to 1000`() = testApplication {
        usePostgresTestcontainer()
        for (bad in listOf(9, 1_001, 0, -1)) {
            kotlin.test.assertFailsWith<IllegalArgumentException> { TestConformance.service(resultsKept = bad) }
        }
        assertEquals(10, TestConformance.service(resultsKept = 10).resultsKept)
        assertEquals(1_000, TestConformance.service(resultsKept = 1_000).resultsKept)
    }

    private companion object {
        /** The columns of `conformanceQueryFactsSql`: entity, rule, entered at, mode, cadence, freshness, waiver, then a, d and x. */
        const val FACT_COLUMNS = 12
    }
}
