package ch.nokillswit

import ch.nokillswit.conformance.AutomatedEnforcement
import ch.nokillswit.conformance.ConformanceEnforcement
import ch.nokillswit.conformance.ConformanceMode
import ch.nokillswit.conformance.ConformanceRulePush
import ch.nokillswit.conformance.ConformanceScope
import ch.nokillswit.conformance.ConformanceService
import ch.nokillswit.conformance.DEFAULT_RESULTS_KEPT
import ch.nokillswit.conformance.ManualEnforcement
import ch.nokillswit.entities.EntityService
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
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
    /** A MANUAL rule with this review cadence (7..730) instead of the automated check. */
    manualCadence: Int? = null,
    /** The AUTOMATED rule's check id and freshness window (ignored for a MANUAL rule). */
    checkId: String = "archunit-di",
    freshnessDays: Int = 7,
) = ConformanceRulePush(
    key = key,
    adrId = 42,
    revision = revision,
    name = "Rule $key",
    status = status,
    deleted = deleted,
    url = "https://hammurabi.example.com/adrs/42",
    scope = ConformanceScope(query),
    enforcement = if (manualCadence == null) {
        ConformanceEnforcement(
            mode = ConformanceMode.AUTOMATED,
            automated = AutomatedEnforcement(checkId = checkId, freshnessDays = freshnessDays),
            complyBy = complyBy,
        )
    } else {
        ConformanceEnforcement(
            mode = ConformanceMode.MANUAL,
            manual = ManualEnforcement(cadenceDays = manualCadence, instructions = "Review by hand"),
            complyBy = complyBy,
        )
    },
)

/** The conformance tables over the shared container database, for fixtures and raw assertions. */
object TestConformance {
    fun service(
        entities: EntityService = TestEntities.service,
        clock: () -> Long = System::currentTimeMillis,
        maxRules: Int = 1000,
        maxDocumentBytes: Long = 64L * 1024 * 1024,
        maxWaiverBytes: Long = 64L * 1024 * 1024,
        resultsKept: Int = DEFAULT_RESULTS_KEPT,
    ): ConformanceService =
        ConformanceService(sharedDatabaseForTests(), entities, clock, maxRules, maxDocumentBytes, resultsKept) { maxWaiverBytes }

    suspend fun ruleId(key: String): UInt? = suspendTransaction(sharedDatabaseForTests()) {
        val t = ConformanceService.Rules
        t.selectAll().where { t.key eq key }.map { it[t.id].value }.toList().singleOrNull()
    }

    /**
     * Opens a record the way the reconciler does: no `left_at`, and the RULE's own enforcement in force (V55's CHECK demands a mode on an
     * open record). An override is NOT applied here; a test that wants one pushes it and lets the reconciler (or `syncRecordEnforcement`)
     * do it.
     */
    suspend fun openRecord(ruleKey: String, entityId: UInt, enteredAt: Long = 1_000L) {
        val ruleId = checkNotNull(ruleId(ruleKey)) { "rule $ruleKey was never pushed" }
        suspendTransaction(sharedDatabaseForTests()) {
            val rules = ConformanceService.Rules
            val own = rules.selectAll().where { rules.id eq ruleId }.single()
            ConformanceService.Records.insert {
                it[this.ruleId] = ruleId
                it[this.entityId] = entityId
                it[this.enteredAt] = enteredAt
                it[this.mode] = own[rules.mode]
                it[this.checkId] = own[rules.checkId]
                it[this.freshnessDays] = own[rules.freshnessDays]
                it[this.cadenceDays] = own[rules.cadenceDays]
            }
        }
    }

    /** The rule's stored `check_id` and `freshness_days` (both null for a MANUAL rule). */
    suspend fun automatedColumns(ruleKey: String): Pair<String?, Int?> = suspendTransaction(sharedDatabaseForTests()) {
        val t = ConformanceService.Rules
        t.selectAll().where { t.key eq ruleKey }.map { it[t.checkId] to it[t.freshnessDays] }.toList().single()
    }

    /** The rule's stored `cadence_days` (null for an AUTOMATED rule). */
    suspend fun cadenceDays(ruleKey: String): Int? = suspendTransaction(sharedDatabaseForTests()) {
        val t = ConformanceService.Rules
        t.selectAll().where { t.key eq ruleKey }.map { it[t.cadenceDays] }.toList().single()
    }

    /** The id of the rule's OPEN record of [entityId]: what a result is stored against. */
    suspend fun openRecordId(ruleKey: String, entityId: UInt): UInt = suspendTransaction(sharedDatabaseForTests()) {
        val t = ConformanceService.Records
        val id = checkNotNull(ruleId(ruleKey)) { "rule $ruleKey was never pushed" }
        t.selectAll().where { (t.ruleId eq id) and (t.entityId eq entityId) and t.leftAt.isNull() }.map { it[t.id].value }.toList().single()
    }

    /**
     * Stores one result row the way the attestation write (a later slice) and the runner will: a raw insert, so a test controls
     * `checked_at`, the source and the reporter. [reporter] must be an existing user (the foreign key).
     */
    suspend fun result(
        recordId: UInt,
        reporter: UInt,
        verdict: String = "PASS",
        checkedAt: Long,
        source: String = "ATTESTATION",
        evidenceUrl: String? = null,
        note: String? = "note",
        reporterName: String = "Test Reporter",
        /** A runner result's check id and run id: set together (V54's CHECK), or both null. */
        checkId: String? = null,
        runId: String? = null,
    ): UInt = suspendTransaction(sharedDatabaseForTests()) {
        ConformanceService.Results.insert {
            it[this.recordId] = recordId
            it[this.resultSource] = source
            it[this.verdict] = verdict
            it[this.checkedAt] = checkedAt
            it[this.evidenceUrl] = evidenceUrl
            it[this.note] = note
            it[this.reporterId] = reporter
            it[this.reporterName] = reporterName
            it[this.createdAt] = checkedAt
            it[this.checkId] = checkId
            it[this.runId] = runId
        }[ConformanceService.Results.id].value
    }

    /** A RUNNER result of [checkId] stored the way the runner surface will: both runner members set, the message in `note`. */
    suspend fun runnerResult(
        recordId: UInt,
        reporter: UInt,
        verdict: String,
        checkedAt: Long,
        checkId: String = "archunit-di",
        runId: String = "run-" + Random.nextLong(1, Long.MAX_VALUE),
        message: String? = null,
        reporterName: String = "ci-archunit",
    ): UInt = result(
        recordId, reporter, verdict, checkedAt,
        source = "RUNNER", note = message, reporterName = reporterName, checkId = checkId, runId = runId,
    )

    /** Sets (or clears, with null) the record's pending re-check request. */
    suspend fun setRecheck(recordId: UInt, requestedAt: Long?) {
        suspendTransaction(sharedDatabaseForTests()) {
            val t = ConformanceService.Records
            t.update({ t.id eq recordId }) { it[recheckRequestedAt] = requestedAt }
        }
    }

    /** Writes one repository index row raw (a test never waits for a reconciliation to get one). */
    suspend fun setRepository(entityId: UInt, repository: String) {
        suspendTransaction(sharedDatabaseForTests()) {
            val t = ConformanceService.Repositories
            t.deleteWhere { t.entityId eq entityId }
            t.insert {
                it[this.entityId] = entityId
                it[this.repository] = repository
            }
        }
    }

    /** The repository index rows of [entityIds], as `entity id -> address`. */
    suspend fun repositories(entityIds: Collection<UInt>): Map<UInt, String> = suspendTransaction(sharedDatabaseForTests()) {
        val t = ConformanceService.Repositories
        t.selectAll().where { t.entityId inList entityIds }.map { it[t.entityId].value to it[t.repository] }.toList().toMap()
    }

    /** One stored result row's raw columns. */
    data class ResultRow(
        val id: UInt,
        val source: String,
        val verdict: String,
        val checkedAt: Long,
        val evidenceUrl: String?,
        val note: String?,
        val reporterId: UInt,
        val reporterName: String,
        val createdAt: Long,
        val checkId: String?,
        val runId: String?,
    )

    /** Every result of every record of the rule (closed records too), oldest id first. */
    suspend fun resultRows(ruleKey: String): List<ResultRow> = suspendTransaction(sharedDatabaseForTests()) {
        val id = ruleId(ruleKey) ?: return@suspendTransaction emptyList()
        val records = ConformanceService.Records
        val results = ConformanceService.Results
        (results innerJoin records).selectAll().where { records.ruleId eq id }.orderBy(results.id)
            .map {
                ResultRow(
                    it[results.id].value, it[results.resultSource], it[results.verdict], it[results.checkedAt], it[results.evidenceUrl],
                    it[results.note], it[results.reporterId].value, it[results.reporterName], it[results.createdAt],
                    it[results.checkId], it[results.runId],
                )
            }
            .toList()
    }

    /** Closes the entity's open record of the rule at [leftAt], the way the reconciler does when the entity leaves scope. */
    suspend fun closeRecord(ruleKey: String, entityId: UInt, leftAt: Long = 2_000L) {
        val id = checkNotNull(ruleId(ruleKey)) { "rule $ruleKey was never pushed" }
        suspendTransaction(sharedDatabaseForTests()) {
            val t = ConformanceService.Records
            t.update({ (t.ruleId eq id) and (t.entityId eq entityId) and t.leftAt.isNull() }) { it[this.leftAt] = leftAt }
        }
    }

    /** (entity id, left_at) of every record of the rule, closed ones included. */
    suspend fun records(ruleKey: String): List<Pair<UInt, Long?>> = suspendTransaction(sharedDatabaseForTests()) {
        val id = ruleId(ruleKey) ?: return@suspendTransaction emptyList()
        val t = ConformanceService.Records
        t.selectAll().where { t.ruleId eq id }.map { it[t.entityId].value to it[t.leftAt] }.toList()
    }

    /** One record's raw columns, closed ones included. */
    data class RecordRow(val id: UInt, val entityId: UInt, val enteredAt: Long, val leftAt: Long?, val team: String)

    /** Every record of the rule (closed ones too), the oldest first. */
    suspend fun recordRows(ruleKey: String): List<RecordRow> = suspendTransaction(sharedDatabaseForTests()) {
        val id = ruleId(ruleKey) ?: return@suspendTransaction emptyList()
        val t = ConformanceService.Records
        t.selectAll().where { t.ruleId eq id }.orderBy(t.id)
            .map { RecordRow(it[t.id].value, it[t.entityId].value, it[t.enteredAt], it[t.leftAt], it[t.team]) }.toList()
    }

    /** One `conformance_overrides` row's raw columns. */
    data class OverrideRow(
        val blueprintKey: String,
        val identifierKey: String,
        val mode: String,
        val checkId: String?,
        val freshnessDays: Int?,
        val cadenceDays: Int?,
    )

    /** The rule's override rows (V55), ordered by identity. */
    suspend fun overrideRows(ruleKey: String): List<OverrideRow> = suspendTransaction(sharedDatabaseForTests()) {
        val id = ruleId(ruleKey) ?: return@suspendTransaction emptyList()
        val t = ConformanceService.Overrides
        t.selectAll().where { t.ruleId eq id }.orderBy(t.blueprintKey).orderBy(t.identifierKey)
            .map { OverrideRow(it[t.blueprintKey], it[t.identifierKey], it[t.mode], it[t.checkId], it[t.freshnessDays], it[t.cadenceDays]) }
            .toList()
    }

    /** One `conformance_waivers` row's raw columns. */
    data class WaiverRow(
        val waiverId: Int,
        val blueprint: String,
        val identifier: String,
        val blueprintKey: String,
        val identifierKey: String,
        val until: String,
        val reason: String,
        val approvedBy: String,
        val url: String,
    )

    /** The rule's stored waiver rows (V55), ordered by identifier key. */
    suspend fun waiverRows(ruleKey: String): List<WaiverRow> = suspendTransaction(sharedDatabaseForTests()) {
        val id = ruleId(ruleKey) ?: return@suspendTransaction emptyList()
        val t = ConformanceService.Waivers
        t.selectAll().where { t.ruleId eq id }.orderBy(t.identifierKey)
            .map {
                WaiverRow(
                    it[t.waiverId], it[t.blueprint], it[t.identifier], it[t.blueprintKey], it[t.identifierKey], it[t.until],
                    it[t.reason], it[t.approvedBy], it[t.url],
                )
            }
            .toList()
    }

    /** The rule's waiver-set columns: its revision (null = never pushed), the instant it was stored and its running byte total. */
    data class WaiverSetHead(val revision: Long?, val updatedAt: Long?, val bytes: Long)

    suspend fun waiverSetHead(ruleKey: String): WaiverSetHead = suspendTransaction(sharedDatabaseForTests()) {
        val t = ConformanceService.Rules
        t.selectAll().where { t.key eq ruleKey }.map { WaiverSetHead(it[t.waiversRevision], it[t.waiversUpdatedAt], it[t.waiversBytes]) }
            .toList().single()
    }

    /** The running waiver byte total of EVERY rule (the figure the 64 MiB cap is a sum of). */
    suspend fun waiverBytesTotal(): Long = suspendTransaction(sharedDatabaseForTests()) {
        val t = ConformanceService.Rules
        t.selectAll().map { it[t.waiversBytes] }.toList().sum()
    }

    /** The enforcement in force stored on one record (V55) and its pending re-check request. */
    data class RecordEnforcement(
        val mode: String?,
        val checkId: String?,
        val freshnessDays: Int?,
        val cadenceDays: Int?,
        val overridden: Boolean,
        val recheckRequestedAt: Long?,
    )

    /** The enforcement stored on the entity's OPEN record of the rule. */
    suspend fun enforcement(ruleKey: String, entityId: UInt): RecordEnforcement = suspendTransaction(sharedDatabaseForTests()) {
        val id = checkNotNull(ruleId(ruleKey)) { "rule $ruleKey was never pushed" }
        val t = ConformanceService.Records
        t.selectAll().where { (t.ruleId eq id) and (t.entityId eq entityId) and t.leftAt.isNull() }
            .map {
                RecordEnforcement(
                    it[t.mode], it[t.checkId], it[t.freshnessDays], it[t.cadenceDays], it[t.overridden], it[t.recheckRequestedAt],
                )
            }
            .toList().single()
    }

    /** PostgreSQL's own `lower(...)` of [text]: the function every identity key is folded and compared with (V55). */
    suspend fun dbLower(text: String): String = suspendTransaction(sharedDatabaseForTests()) {
        TransactionManager.current()
            .exec("SELECT lower(?)", listOf(VarCharColumnType(400) to text), StatementType.SELECT) { row ->
                checkNotNull(row.get(0, String::class.java))
            }
            ?.toList().orEmpty().filterNotNull().single()
    }

    /** The `mode` column of every CLOSED record of the entity under the rule (V55 leaves it NULL on a record that closed before it). */
    suspend fun closedRecordModes(ruleKey: String, entityId: UInt): List<String?> = suspendTransaction(sharedDatabaseForTests()) {
        val id = checkNotNull(ruleId(ruleKey)) { "rule $ruleKey was never pushed" }
        val t = ConformanceService.Records
        t.selectAll().where { (t.ruleId eq id) and (t.entityId eq entityId) and t.leftAt.isNotNull() }.map { it[t.mode] }.toList()
    }

    /** The `check_id` column of every CLOSED record of the entity under the rule: a closed record keeps the check id it had in force. */
    suspend fun closedRecordCheckIds(ruleKey: String, entityId: UInt): List<String?> = suspendTransaction(sharedDatabaseForTests()) {
        val id = checkNotNull(ruleId(ruleKey)) { "rule $ruleKey was never pushed" }
        val t = ConformanceService.Records
        t.selectAll().where { (t.ruleId eq id) and (t.entityId eq entityId) and t.leftAt.isNotNull() }.map { it[t.checkId] }.toList()
    }

    /** The rule's stored `undetermined_count`. */
    suspend fun undetermined(ruleKey: String): Int = suspendTransaction(sharedDatabaseForTests()) {
        val t = ConformanceService.Rules
        t.selectAll().where { t.key eq ruleKey }.map { it[t.undeterminedCount] }.toList().single()
    }

    /** The records the query metas count: OPEN, of ACTIVE not deleted rules, of live entities and blueprints (any test's). */
    suspend fun currentRecordCount(): Int = suspendTransaction(sharedDatabaseForTests()) {
        val records = ConformanceService.Records
        val rules = ConformanceService.Rules
        val entities = EntityService.Entities
        val blueprints = ch.nokillswit.blueprints.BlueprintService.Blueprints
        (records innerJoin rules innerJoin entities innerJoin blueprints).selectAll()
            .where {
                records.leftAt.isNull() and (rules.status eq "ACTIVE") and (rules.deleted eq false) and
                    (entities.markedAsDeleted eq false) and (blueprints.markedAsDeleted eq false)
            }
            .count().toInt()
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

    /** The active entity rows: what the per-row admission overhead (`ROW_OVERHEAD_BYTES`) multiplies. */
    suspend fun activeEntityCount(): Long = suspendTransaction(sharedDatabaseForTests()) {
        val t = EntityService.Entities
        t.selectAll().where { t.markedAsDeleted eq false }.count()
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

    /**
     * Hard-deletes the rules, their records, their results, their override rows and their waivers (children first: the foreign keys are
     * RESTRICT) — a test fixture's cleanup only; production deletes none of them but a push's wholesale replace of the last two.
     */
    suspend fun purge(vararg keys: String) {
        suspendTransaction(sharedDatabaseForTests()) {
            val rules = ConformanceService.Rules
            val records = ConformanceService.Records
            val results = ConformanceService.Results
            keys.forEach { key ->
                val id = rules.selectAll().where { rules.key eq key }.map { it[rules.id].value }.toList().singleOrNull() ?: return@forEach
                val recordIds = records.select(records.id).where { records.ruleId eq id }.map { it[records.id].value }.toList()
                if (recordIds.isNotEmpty()) results.deleteWhere { results.recordId inList recordIds }
                records.deleteWhere { records.ruleId eq id }
                ConformanceService.Overrides.let { overrides -> overrides.deleteWhere { overrides.ruleId eq id } }
                TransactionManager.current().exec("DELETE FROM conformance_waivers WHERE rule_id = $id")
                rules.deleteWhere { rules.id eq id }
            }
        }
    }
}
