package ch.nokillswit

import ch.nokillswit.conformance.AutomatedEnforcement
import ch.nokillswit.conformance.ConformanceEnforcement
import ch.nokillswit.conformance.ConformanceMode
import ch.nokillswit.conformance.ConformanceRulePush
import ch.nokillswit.conformance.ConformanceScope
import ch.nokillswit.conformance.ConformanceService
import ch.nokillswit.entities.EntityService
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlin.random.Random

/**
 * A unique `ADR-<digits>` key. The literal `ADR-0042` is only for the contract-fixture tests: `ConformanceIntegrationTest`'s (which
 * stores it and purges it) and the pure `ConformanceRuleValidationTest` (which never stores anything).
 */
internal fun uniqueRuleKey(): String = "ADR-" + Random.nextLong(100_000_000L, 999_999_999L)

/** A valid ACTIVE automated rule over [query]; every member is overridable for the case under test. */
internal fun conformanceRule(
    key: String,
    revision: Long = 1,
    query: String = "MATCH (s:service) RETURN s",
    status: String = "ACTIVE",
    deleted: Boolean = false,
    complyBy: String? = null,
) = ConformanceRulePush(
    key = key,
    adrId = 42,
    revision = revision,
    name = "Rule $key",
    status = status,
    deleted = deleted,
    url = "https://hammurabi.example.com/adrs/42",
    scope = ConformanceScope(query),
    enforcement = ConformanceEnforcement(
        mode = ConformanceMode.AUTOMATED,
        automated = AutomatedEnforcement(checkId = "archunit-di", freshnessDays = 7),
        complyBy = complyBy,
    ),
)

/** The conformance tables over the shared container database, for fixtures and raw assertions. */
object TestConformance {
    fun service(
        entities: EntityService = TestEntities.service,
        clock: () -> Long = System::currentTimeMillis,
        maxRules: Int = 1000,
        maxDocumentBytes: Long = 64L * 1024 * 1024,
    ): ConformanceService = ConformanceService(sharedDatabaseForTests(), entities, clock, maxRules, maxDocumentBytes)

    suspend fun ruleId(key: String): UInt? = suspendTransaction(sharedDatabaseForTests()) {
        val t = ConformanceService.Rules
        t.selectAll().where { t.key eq key }.map { it[t.id].value }.toList().singleOrNull()
    }

    /** Opens a record the way the reconciler (a later slice) will: no `left_at`. */
    suspend fun openRecord(ruleKey: String, entityId: UInt, enteredAt: Long = 1_000L) {
        val ruleId = checkNotNull(ruleId(ruleKey)) { "rule $ruleKey was never pushed" }
        suspendTransaction(sharedDatabaseForTests()) {
            ConformanceService.Records.insert {
                it[this.ruleId] = ruleId
                it[this.entityId] = entityId
                it[this.enteredAt] = enteredAt
            }
        }
    }

    /** (entity id, left_at) of every record of the rule, closed ones included. */
    suspend fun records(ruleKey: String): List<Pair<UInt, Long?>> = suspendTransaction(sharedDatabaseForTests()) {
        val id = ruleId(ruleKey) ?: return@suspendTransaction emptyList()
        val t = ConformanceService.Records
        t.selectAll().where { t.ruleId eq id }.map { it[t.entityId].value to it[t.leftAt] }.toList()
    }

    /** One record's raw columns, closed ones included. */
    data class RecordRow(val entityId: UInt, val enteredAt: Long, val leftAt: Long?, val team: String)

    /** Every record of the rule (closed ones too), the oldest first. */
    suspend fun recordRows(ruleKey: String): List<RecordRow> = suspendTransaction(sharedDatabaseForTests()) {
        val id = ruleId(ruleKey) ?: return@suspendTransaction emptyList()
        val t = ConformanceService.Records
        t.selectAll().where { t.ruleId eq id }.orderBy(t.id)
            .map { RecordRow(it[t.entityId].value, it[t.enteredAt], it[t.leftAt], it[t.team]) }.toList()
    }

    /** The rule's stored `undetermined_count`. */
    suspend fun undetermined(ruleKey: String): Int = suspendTransaction(sharedDatabaseForTests()) {
        val t = ConformanceService.Rules
        t.selectAll().where { t.key eq ruleKey }.map { it[t.undeterminedCount] }.toList().single()
    }

    suspend fun openRecordCount(ruleKey: String): Int = suspendTransaction(sharedDatabaseForTests()) {
        val id = ruleId(ruleKey) ?: return@suspendTransaction 0
        val t = ConformanceService.Records
        t.selectAll().where { (t.ruleId eq id) and t.leftAt.isNull() }.count().toInt()
    }

    /** The raw `octet_length(document) + octet_length(team)` of every active entity — the figure the ledger's estimate is a ratio of. */
    suspend fun activeEntityRawBytes(): Long = suspendTransaction(sharedDatabaseForTests()) {
        val t = EntityService.Entities
        t.selectAll().where { t.markedAsDeleted eq false }
            .map { (it[t.document].toByteArray().size + (it[t.team]?.toByteArray()?.size ?: 0)).toLong() }.toList().sum()
    }

    suspend fun ruleCount(): Int = suspendTransaction(sharedDatabaseForTests()) {
        ConformanceService.Rules.selectAll().count().toInt()
    }

    /** The stored documents' total size in bytes, the figure the mirror's byte cap is checked against. */
    suspend fun documentBytes(): Long = suspendTransaction(sharedDatabaseForTests()) {
        val t = ConformanceService.Rules
        t.selectAll().map { it[t.document].toByteArray().size.toLong() }.toList().sum()
    }

    /** Writes a rule's raw `scope_health`, the way a stale value left by a later-disabled feature sits in the table. */
    suspend fun setScopeHealth(ruleKey: String, health: String?) {
        suspendTransaction(sharedDatabaseForTests()) {
            val t = ConformanceService.Rules
            t.update({ t.key eq ruleKey }) { it[scopeHealth] = health }
        }
    }

    /** Hard-deletes the rules and their records — a test fixture's cleanup only; production never deletes either. */
    suspend fun purge(vararg keys: String) {
        suspendTransaction(sharedDatabaseForTests()) {
            val rules = ConformanceService.Rules
            val records = ConformanceService.Records
            keys.forEach { key ->
                val id = rules.selectAll().where { rules.key eq key }.map { it[rules.id].value }.toList().singleOrNull() ?: return@forEach
                records.deleteWhere { records.ruleId eq id }
                rules.deleteWhere { rules.id eq id }
            }
        }
    }
}
