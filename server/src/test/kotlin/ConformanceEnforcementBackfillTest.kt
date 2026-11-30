package ch.nokillswit

import ch.nokillswit.conformance.AutomatedEnforcement
import ch.nokillswit.conformance.ConformanceEntityRef
import ch.nokillswit.conformance.ConformanceMode
import ch.nokillswit.conformance.ConformanceOverride
import ch.nokillswit.conformance.ConformanceService
import ch.nokillswit.conformance.ManualEnforcement
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.server.testing.testApplication
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/**
 * V55's two data rewrites, run VERBATIM from the classpath over rows knocked to wrong sentinels: an override stored in a pushed document
 * must land as a `conformance_overrides` row (the identity folded by PostgreSQL) and on its OPEN record, the other open records take
 * the rule's own enforcement (the same entity under a rule without overrides included), a closed record keeps its NULLs, and a document
 * without overrides inserts nothing. The whole rewrite and its reads run in ONE transaction that is rolled back. Real databases hold rules
 * and records pushed before the columns existed; this is their upgrade. The named CHECKs of the file are exercised too.
 */
class ConformanceEnforcementBackfillTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    /** One statement of the migration, cut out of the file the database was built from: from [start] to its terminating `;`. */
    private fun statement(start: String): String {
        val resource = checkNotNull(javaClass.getResource("/db/migration/V55__conformance_waivers_overrides.sql")) {
            "V55 is not on the classpath"
        }
        val sql = resource.readText()
        val from = sql.indexOf(start)
        assertTrue(from >= 0, "V55 has the statement `$start`")
        return sql.substring(from, sql.indexOf(';', from) + 1)
    }

    /** What the rolled-back transaction read after the backfill: the override rows and every record of the two rules, raw. */
    private class Snapshot(val overrides: List<TestConformance.OverrideRow>, val records: List<Rec>)

    private class Rec(
        val ruleId: UInt,
        val entityId: UInt,
        val leftAt: Long?,
        val mode: String?,
        val checkId: String?,
        val freshnessDays: Int?,
        val cadenceDays: Int?,
        val overridden: Boolean,
        val recheck: Long?,
    ) {
        fun shape() = listOf(mode, checkId, freshnessDays, cadenceDays, overridden)
    }

    /** Thrown inside the transaction once the snapshot is read, so it ROLLS BACK (the backfill rewrites every rule and record). */
    private class RollBackAfterSnapshot(val snapshot: Snapshot) : RuntimeException()

    @Test
    fun `the backfill rebuilds the override rows and every open record's enforcement, and leaves a closed record NULL`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cf-ebackfill", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cf-ebackfill-by"), "pw")
        val bp = unique("bp-cf-bf")
        val names = List(4) { unique("ent-cf-bf$it") }
        val key = uniqueRuleKey()
        val plainKey = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val ids = names.map { admin.postJson("/api/v1/entities", runnerEntity(bp, it)).body<EntityResponse>().id }
            val manual = ids[0]
            val automated = ids[1]
            val plain = ids[2]
            val closed = ids[3]
            val service = TestConformance.service()
            service.pushRule(
                key,
                conformanceRule(key, checkId = "rule-check", freshnessDays = 7).copy(
                    overrides = listOf(
                        ConformanceOverride(
                            ConformanceEntityRef(bp.uppercase(), names[0].uppercase()),
                            ConformanceMode.MANUAL,
                            manual = ManualEnforcement(cadenceDays = 45, instructions = "By hand"),
                        ),
                        ConformanceOverride(
                            ConformanceEntityRef(bp, names[1]),
                            ConformanceMode.AUTOMATED,
                            automated = AutomatedEnforcement(checkId = "own-check", freshnessDays = 3),
                        ),
                    ),
                ),
                by,
            )
            service.pushRule(plainKey, conformanceRule(plainKey, manualCadence = 60), by)
            ids.forEach { TestConformance.openRecord(key, it) }
            // The same entity under ANOTHER rule, which has no override: an override of `key` must never reach it.
            TestConformance.openRecord(plainKey, manual)
            TestConformance.openRecord(plainKey, plain)
            TestConformance.closeRecord(key, closed)
            // A pre-V55 re-check request sat on every AUTOMATED record: the one an override turns MANUAL loses it, the other keeps it.
            TestConformance.setRecheck(TestConformance.openRecordId(key, manual), 1_000)
            TestConformance.setRecheck(TestConformance.openRecordId(key, automated), 2_000)

            val ruleId = checkNotNull(TestConformance.ruleId(key))
            val plainRuleId = checkNotNull(TestConformance.ruleId(plainKey))
            // Everything below happens in ONE transaction that is rolled back: the sentinels, the verbatim statements (which rewrite every
            // rule and record of the shared database) and the reads. Nothing of it is committed.
            var snapshot: Snapshot? = null
            try {
                suspendTransaction(sharedDatabaseForTests()) {
                    // The upgrade's starting point: records with the sentinel `MANUAL`/cadence 1 (the CHECK forbids a half-filled
                    // block), no
                    // override rows, and the closed record with nothing at all.
                    val records = ConformanceService.Records
                    records.update({ records.leftAt.isNull() and (records.entityId eq manual) and (records.ruleId eq ruleId) }) {
                        it[mode] = "MANUAL"
                        it[cadenceDays] = 1
                    }
                    records.update({ records.leftAt.isNull() and (records.entityId eq automated) }) {
                        it[mode] = "MANUAL"
                        it[checkId] = null
                        it[freshnessDays] = null
                        it[cadenceDays] = 1
                    }
                    records.update({ records.entityId eq closed }) {
                        it[mode] = null
                        it[checkId] = null
                        it[freshnessDays] = null
                        it[cadenceDays] = null
                    }
                    val overrides = ConformanceService.Overrides
                    overrides.deleteWhere { overrides.ruleId eq ruleId }
                    assertEquals(0L, overrides.selectAll().where { overrides.ruleId eq ruleId }.count())

                    val tx = TransactionManager.current()
                    tx.exec(statement("INSERT INTO conformance_overrides"))
                    tx.exec(statement("UPDATE conformance_records r"))

                    throw RollBackAfterSnapshot(
                        Snapshot(
                            overrides = overrides.selectAll().where { overrides.ruleId eq ruleId }.orderBy(overrides.identifierKey)
                                .map {
                                    TestConformance.OverrideRow(
                                        it[overrides.blueprintKey], it[overrides.identifierKey], it[overrides.mode],
                                        it[overrides.checkId], it[overrides.freshnessDays], it[overrides.cadenceDays],
                                    )
                                }.toList(),
                            records = records.selectAll().where { records.ruleId inList listOf(ruleId, plainRuleId) }
                                .map {
                                    Rec(
                                        it[records.ruleId].value, it[records.entityId].value, it[records.leftAt], it[records.mode],
                                        it[records.checkId], it[records.freshnessDays], it[records.cadenceDays], it[records.overridden],
                                        it[records.recheckRequestedAt],
                                    )
                                }.toList(),
                        ),
                    )
                }
            } catch (done: RollBackAfterSnapshot) {
                snapshot = done.snapshot
            }
            val read = checkNotNull(snapshot)
            fun record(rule: UInt, entity: UInt) = read.records.single { it.ruleId == rule && it.entityId == entity }

            assertEquals(
                listOf(
                    TestConformance.OverrideRow(bp, names[0], "MANUAL", null, null, 45),
                    TestConformance.OverrideRow(bp, names[1], "AUTOMATED", "own-check", 3, null),
                ).sortedBy { it.identifierKey },
                read.overrides,
                "lower-cased by the database, only the mode's own block",
            )
            assertEquals(listOf("MANUAL", null, null, 45, true), record(ruleId, manual).shape())
            assertEquals(listOf("AUTOMATED", "own-check", 3, null, true), record(ruleId, automated).shape())
            assertEquals(listOf("AUTOMATED", "rule-check", 7, null, false), record(ruleId, plain).shape())
            // The other rule has no override: the same entity's record there stays the rule's own, not overridden.
            assertEquals(listOf("MANUAL", null, null, 60, false), record(plainRuleId, manual).shape())
            assertEquals(listOf("MANUAL", null, null, 60, false), record(plainRuleId, plain).shape())
            val closedRecord = record(ruleId, closed)
            assertTrue(closedRecord.leftAt != null)
            assertEquals(listOf(null, null, null, null, false), closedRecord.shape(), "a closed record stays NULL")
            assertEquals(null, record(ruleId, manual).recheck, "a record an override turns MANUAL loses its re-check request")
            assertEquals(2_000L, record(ruleId, automated).recheck, "a record that stays AUTOMATED keeps it")

            // Nothing was committed: the shared database still holds the pushed rows, not the sentinels or the rewritten ones.
            assertEquals(2, TestConformance.overrideRows(key).size)
            assertEquals("AUTOMATED", TestConformance.enforcement(key, manual).mode, "the committed record is as the fixture opened it")
            assertEquals(emptyList(), TestConformance.overrideRows(plainKey), "a rule without overrides inserts nothing")
        } finally {
            TestConformance.purge(key, plainKey)
            TestEntities.remove(*names.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the database refuses an open record without its mode and a half-filled block, and an override or waiver twice for one entity`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("cf-echeck", UserRole.ADMIN)
            val by = TestUsers.seed(uniqueEmail("cf-echeck-by"), "pw")
            val bp = unique("bp-cf-ck")
            val name = unique("ent-cf-ck")
            val key = uniqueRuleKey()
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                val id = admin.postJson("/api/v1/entities", runnerEntity(bp, name)).body<EntityResponse>().id
                TestConformance.service().pushRule(key, conformanceRule(key, checkId = "kept", freshnessDays = 3), by)
                TestConformance.openRecord(key, id)
                val records = ConformanceService.Records
                suspend fun refused(block: suspend () -> Unit) = assertFails { block() }
                refused { suspendTransaction(sharedDatabaseForTests()) { records.update({ records.entityId eq id }) { it[mode] = null } } }
                refused {
                    suspendTransaction(sharedDatabaseForTests()) { records.update({ records.entityId eq id }) { it[checkId] = null } }
                }
                refused {
                    suspendTransaction(sharedDatabaseForTests()) {
                        records.update({ records.entityId eq id }) { it[mode] = "MANUAL"; it[cadenceDays] = null }
                    }
                }
                assertEquals("AUTOMATED", TestConformance.enforcement(key, id).mode, "the refused updates changed nothing")

                val ruleId = checkNotNull(TestConformance.ruleId(key))
                val waiver = """
                    INSERT INTO conformance_waivers (rule_id, waiver_id, blueprint, identifier, blueprint_key, identifier_key, until, reason, approved_by, url)
                    VALUES ($ruleId, 1, 'B', 'I', 'b', 'i', '2027-06-30', 'because', 'Ada', 'https://hammurabi.example.com/w/1')
                """.trimIndent()
                suspendTransaction(sharedDatabaseForTests()) { TransactionManager.current().exec(waiver) }
                refused { suspendTransaction(sharedDatabaseForTests()) { TransactionManager.current().exec(waiver) } }
                refused {
                    suspendTransaction(sharedDatabaseForTests()) {
                        TransactionManager.current().exec(waiver.replace("'2027-06-30'", "'2027-6-30'").replace("'b', 'i'", "'c', 'j'"))
                    }
                }
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
            }
        }
}
