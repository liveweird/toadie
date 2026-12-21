package ch.nokillswit.conformance

import ch.nokillswit.entities.ENTITY_FULL_ROW_RATIO
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.ScopeAttempt
import ch.nokillswit.entities.ScopeMember
import ch.nokillswit.entities.checkQuery
import ch.nokillswit.entities.evaluateScopeText
import ch.nokillswit.entityquery.QueryDiagnostic
import ch.nokillswit.entityquery.QueryUse
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.throwReadBudgetHttp
import ch.nokillswit.infra.db.lockingTransaction
import ch.nokillswit.users.UserService
import io.ktor.serialization.kotlinx.json.DefaultJson
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

val ConformanceServiceKey = AttributeKey<ConformanceService>("ConformanceService")

/** The scope-health code a rule whose ACTIVE query no longer validates is stored with (`.claude/docs/conformance.md`). */
internal const val SCOPE_INVALID = "SCOPE_INVALID"

/** The most rule rows the mirror holds unless configured otherwise (`conformance.maxRules`). */
internal const val DEFAULT_MAX_RULES = 1000

/**
 * What one rule read reserves against the read ledger, per stored document byte: the raw text held (1) + the decoded body (~4.5, the
 * `ENTITY_FULL_ROW_RATIO` derivation: JSON heap is ~1.5x raw for relations and ~4.5x for properties) + the response copy sharing it,
 * rounded up to the entity read's own [ENTITY_FULL_ROW_RATIO] (8). A 4 MiB push (the body cap) reserves 32 MiB of the 64 MiB ledger.
 */
internal const val RULE_READ_RATIO = ENTITY_FULL_ROW_RATIO

/** The most bytes the stored rule documents may total across every row: a thousand multi-MiB rules must not be able to fill the disk. */
internal const val MAX_RULE_DOCUMENT_BYTES = 64L * 1024 * 1024

private fun octetLength(column: Expression<*>): CustomFunction<Long?> = CustomFunction("octet_length", LongColumnType(), column)

internal const val LOCK_CONFORMANCE_RULES = "LOCK TABLE conformance_rules IN SHARE ROW EXCLUSIVE MODE"

/**
 * The mirror is full (CR-B): a push of a NEW key beyond `conformance.maxRules`, or one that would take the stored documents past
 * [MAX_RULE_DOCUMENT_BYTES]. A [BadRequestException] with its own problem `type` (`urn:toadie:conformance-registry-full`, mapped in
 * `plugins/ErrorHandling.kt`), so Hammurabi can tell a deployment alarm from a fault in the document it sent. [detail] names the cap.
 */
class ConformanceRegistryFullException(detail: String) : BadRequestException(detail)

/**
 * The stored head of a rule: what [ConformanceService.pushRule] orders a push against. [resetPending] is V57's `revision_reset_at` being
 * set: the revision floor is lifted until the next applied push.
 */
internal class StoredRuleHead(val revision: Long, val scopeHealth: String?, val resetPending: Boolean = false) {
    /** A push at [pushed] changes nothing: the floor is in force and the push is at or below it. */
    fun holds(pushed: Long): Boolean = !resetPending && pushed <= revision
}

/** [ConformanceService.pushRule]'s outcome: the STORED revision and scope health, and whether this push changed them. */
class PushResult(val key: String, val revision: Long, val applied: Boolean, val scopeHealth: String?)

/**
 * The mirror of Hammurabi's rules and the membership history of the entities in each rule's scope
 * (`.claude/docs/conformance.md`, V52). The mirror is last-writer-wins on `revision`; only an `ACTIVE`
 * rule enforces, and any other status closes every open record. Nothing here writes `entities`, so no
 * entity history event is minted and the blueprints→entities lock protocol is not joined: the one writer
 * lock is `LOCK TABLE conformance_rules` ([lockingTransaction]), taken by a push, by each rule's membership write (the
 * reconciler) and its repository index refresh, by an attestation, by a result report batch, by a waiver push and by the re-check
 * request; a rule's scope is evaluated over a committed snapshot outside any transaction (`entities/EntityScopeRead.kt`).
 */
class ConformanceService(
    internal val database: R2dbcDatabase,
    private val entities: EntityService,
    internal val clock: () -> Long = System::currentTimeMillis,
    /** `conformance.maxRules`: a push of a NEW key beyond it is a 400. A test seam beside the config. */
    private val maxRules: Int = DEFAULT_MAX_RULES,
    /** The total stored-document cap — a test seam. */
    private val maxDocumentBytes: Long = MAX_RULE_DOCUMENT_BYTES,
    /**
     * `conformance.resultsKept` (2.88.0, boot-checked to [MIN_RESULTS_KEPT]..[MAX_RESULTS_KEPT]): how many of the newest results of one
     * record and one source stay (`ConformanceResultsTrim.kt`). Before [maxWaiverBytes], which the test fixtures bind as a trailing lambda.
     */
    internal val resultsKept: Int = DEFAULT_RESULTS_KEPT,
    /** The total stored-waiver-text cap (D3, [waiverBytes]), resolved on every push — a test seam beside the constant. */
    internal val maxWaiverBytes: () -> Long = { MAX_WAIVER_BYTES },
) {
    init {
        require(resultsKept in MIN_RESULTS_KEPT..MAX_RESULTS_KEPT) {
            "conformance.resultsKept must be between $MIN_RESULTS_KEPT and $MAX_RESULTS_KEPT"
        }
    }

    object Rules : UIntIdTable("conformance_rules") {
        val key = varchar("key", length = 40)
        val adrId = long("adr_id")
        val revision = long("revision")

        // V57: epoch millis of an ADMIN reset waiting for its next push (the revision floor is lifted until a push applies and writes
        // null back); null = the floor is in force.
        val revisionResetAt = long("revision_reset_at").nullable()
        val name = varchar("name", length = 300)
        val status = varchar("status", length = 32)
        val deleted = bool("deleted").default(false)
        val url = varchar("url", length = 2048)
        val supersededBy = varchar("superseded_by", length = 40).nullable()
        val scopeQuery = text("scope_query")
        val mode = varchar("mode", length = 10)
        val complyBy = varchar("comply_by", length = 10).nullable()

        // A MANUAL rule's review cadence (V53), stored beside `document` because the status derivation needs it without decoding the
        // document; null for an AUTOMATED rule (the database's CHECK pins that a MANUAL one has it).
        val cadenceDays = integer("cadence_days").nullable()

        // An AUTOMATED rule's check id and freshness window (V54), stored beside `document` for the same reason; null for a MANUAL rule
        // (the database's CHECK pins that an AUTOMATED one has both).
        val checkId = varchar("check_id", length = 64).nullable()
        val freshnessDays = integer("freshness_days").nullable()

        // The scope/enforcement/overrides as one JSON text (ConformanceRuleBody): TEXT, not JSONB, like every
        // stored document here (the Exposed setup has no JSONB support).
        val document = text("document")

        // The latest waiver set pushed for this rule (V55): its revision (null = no set was ever pushed, so a first
        // push of any revision applies), the instant it was stored, and the running total of its stored text ([waiverBytes]) the 64 MiB
        // cap over every rule is a SUM of. Written only by `replaceWaivers`, never by a rule push.
        val waiversRevision = long("waivers_revision").nullable()
        val waiversUpdatedAt = long("waivers_updated_at").nullable()
        val waiversBytes = long("waivers_bytes").default(0L)
        val scopeHealth = varchar("scope_health", length = 30).nullable()
        val undeterminedCount = integer("undetermined_count").default(0)
        val lastReconciledAt = long("last_reconciled_at").nullable()
        val pushedBy = reference("pushed_by", UserService.Users)
        val createdAt = long("created_at")
        val updatedAt = long("updated_at")
    }

    object Records : UIntIdTable("conformance_records") {
        val ruleId = reference("rule_id", Rules)
        val entityId = reference("entity_id", EntityService.Entities)
        val enteredAt = long("entered_at")
        val leftAt = long("left_at").nullable()

        // The entity's effective team list as JSON text, refreshed by the reconciler while the record is open.
        val team = text("team").default("[]")

        // Epoch millis of a pending re-check request (V54); null = none. Cleared by an accepted decisive result at or after it.
        val recheckRequestedAt = long("recheck_requested_at").nullable()

        // The enforcement IN FORCE for this record (V55): the rule's own, or the entity's override when one names it (`overridden`).
        // Set when the record opens and kept right by `syncRecordEnforcement`; null only on a closed record, which keeps what it had
        // (the database's CHECK pins that an OPEN record has them, and that each mode has its own block).
        val mode = varchar("mode", length = 10).nullable()
        val checkId = varchar("check_id", length = 64).nullable()
        val freshnessDays = integer("freshness_days").nullable()
        val cadenceDays = integer("cadence_days").nullable()
        val overridden = bool("overridden").default(false)
    }

    /**
     * The per-entity overrides of a rule as rows (V55): a DERIVED mirror of `conformance_rules.document` -> `overrides`, replaced by every
     * applied push (`ConformanceEnforcement.kt`). The identity is stored LOWER-CASED and compared with the database's own `lower(...)`
     * of the entity's identity. A hard-delete table: a derived mirror that can always be rebuilt from the document.
     */
    object Overrides : Table("conformance_overrides") {
        val ruleId = reference("rule_id", Rules)
        val blueprintKey = varchar("blueprint_key", length = 100)
        val identifierKey = varchar("identifier_key", length = 400)
        val mode = varchar("mode", length = 10)
        val checkId = varchar("check_id", length = 64).nullable()
        val freshnessDays = integer("freshness_days").nullable()
        val cadenceDays = integer("cadence_days").nullable()
        override val primaryKey = PrimaryKey(ruleId, blueprintKey, identifierKey)
    }

    /**
     * The LATEST waiver set Hammurabi pushed for a rule, one row per waiver (V55; `ConformanceWaivers.kt`): replaced wholesale by every
     * applied waiver push. The identity is stored as pushed (`blueprint`, `identifier`) and FOLDED by the database's `lower(...)`
     * (`*Key`), the one comparison of every identity key. A hard-delete table: a mirrored set whose PUT is a wholesale replace.
     */
    object Waivers : LongIdTable("conformance_waivers") {
        val ruleId = reference("rule_id", Rules)
        val waiverId = integer("waiver_id")
        val blueprint = varchar("blueprint", length = 100)
        val identifier = varchar("identifier", length = 200)
        val blueprintKey = varchar("blueprint_key", length = 100)
        val identifierKey = varchar("identifier_key", length = 400)
        val until = varchar("until", length = 10)
        val reason = varchar("reason", length = 2000)
        val approvedBy = varchar("approved_by", length = 50)
        val url = varchar("url", length = 2000)
    }

    /**
     * The evidence of a record (V53): one row per attestation or runner result. Never updated; removed only by the retention trim
     * ([trimResultsInTransaction], 2.88.0), which keeps the newest `conformance.resultsKept` of a record and source and the newest row of
     * every (check id, verdict, reporter) group. `reporterName` is a
     * snapshot of the reporter's name at write time; `checkId` and `runId` (V54) are set together on a runner result and null otherwise.
     */
    object Results : UIntIdTable("conformance_results") {
        val recordId = reference("record_id", Records)
        val resultSource = varchar("source", length = 12)
        val verdict = varchar("verdict", length = 16)
        val checkedAt = long("checked_at")
        val evidenceUrl = varchar("evidence_url", length = 2000).nullable()
        val note = varchar("note", length = 2000).nullable()
        val reporterId = reference("reporter_id", UserService.Users)
        val reporterName = varchar("reporter_name", length = 100)
        val createdAt = long("created_at")
        val checkId = varchar("check_id", length = 64).nullable()
        val runId = varchar("run_id", length = 128).nullable()
    }

    /**
     * The repository index (V54): entity -> its normalised repository address, kept by the reconciler (`ConformanceRepository.kt`) and
     * read to resolve a result reported by repository. A DERIVED table: its rows die with their entity.
     */
    object Repositories : Table("conformance_repositories") {
        val entityId = reference("entity_id", EntityService.Entities)
        val repository = varchar("repository", length = MAX_REPOSITORY_LENGTH)
        override val primaryKey = PrimaryKey(entityId)
    }

    private val json = Json

    /** What `plugins/Serialization.kt`'s `ContentNegotiation { json() }` encodes with, so the text equals `respond(response)`. */
    private val responseJson = DefaultJson

    /**
     * Applies one pushed rule (section 6.4): `revision` at or below the stored one changes nothing and answers
     * the STORED revision; otherwise every column is written. A non-`ACTIVE` status closes every open record
     * and clears the scope health; an `ACTIVE` rule whose query no longer validates stores `SCOPE_INVALID` and
     * keeps its records. The query is checked BEFORE the lock (never a transaction inside the locked write), and
     * a push already known stale skips the check.
     */
    suspend fun pushRule(pathKey: String, push: ConformanceRulePush, pushedBy: UInt): PushResult {
        val rule = sanitizeRulePush(pathKey, push)
        // "No override names an entity twice" is judged by the database's lower() (never Kotlin's lowercase()): a 400 before anything
        // else is read, a stale push included, and the folded keys are the ones the locked write inserts.
        val overrideKeys = suspendTransaction(database) {
            requireDistinctEntities(rule.overrides.map { it.entity }, "overrides must not name an entity twice")
        }
        readHead(rule.key)?.takeIf { it.holds(rule.revision) }?.let { return it.unchanged(rule.key) }
        // A scope may not read the conformance metas (`QueryUse.SCOPE`): such a rule is stored SCOPE_INVALID, never refused.
        val scopeInvalid = rule.status == ACTIVE_STATUS && entities.checkQuery(rule.scope.query, QueryUse.SCOPE).isNotEmpty()
        val health = if (scopeInvalid) SCOPE_INVALID else null
        return lockingTransaction(database, LOCK_CONFORMANCE_RULES) {
            val existing = Rules.select(Rules.id, Rules.revision, Rules.revisionResetAt, Rules.scopeHealth, Rules.scopeQuery, Rules.status)
                .where { Rules.key eq rule.key }.singleOrNull()
            val head = existing?.let { StoredRuleHead(it[Rules.revision], it[Rules.scopeHealth], it[Rules.revisionResetAt] != null) }
            if (head != null && head.holds(rule.revision)) return@lockingTransaction head.unchanged(rule.key)
            requireRoomFor(rule, isNew = existing == null)
            val now = clock()
            val amend = existing?.let { ScopeAmendment.of(it, rule, health) } ?: ScopeAmendment(health, resetsReconciliation = false)
            val ruleId = if (existing == null) {
                Rules.insert { writeRule(it, rule, amend, pushedBy, now); it[createdAt] = now }[Rules.id].value
            } else {
                val id = existing[Rules.id].value
                Rules.update({ Rules.id eq id }) { writeRule(it, rule, amend, pushedBy, now) }
                id
            }
            replaceOverrides(ruleId, rule.overrides, overrideKeys)
            // The records already open take the new enforcement (the rule's own, or an override's) in this same transaction. A pending
            // re-check request belongs to the AUTOMATED mode it was made under: a record whose mode changes drops it, so AUTOMATED ->
            // MANUAL -> AUTOMATED never revives an old request. A rule that is not ACTIVE closes its records below and keeps nothing open.
            if (existing != null && rule.status == ACTIVE_STATUS) syncRecordEnforcement(ruleId)
            if (rule.status != ACTIVE_STATUS) {
                Records.update({ (Records.ruleId eq ruleId) and Records.leftAt.isNull() }) { it[leftAt] = now }
            }
            PushResult(rule.key, rule.revision, applied = true, scopeHealth = amend.health)
        }
    }

    /**
     * What an applied push stores of the reconciler's figures. A non-ACTIVE push clears the health. An ACTIVE push whose query no longer
     * validates stores `SCOPE_INVALID`. Otherwise the previous health stays unless this push amends the scope (the query changed, or the
     * rule is being reactivated — its records were all closed): then the previous scope's health and reconciliation are stale, so the
     * health is cleared and `last_reconciled_at`/`undetermined_count` reset until the reconciler has looked at the new scope. A stored
     * `SCOPE_INVALID` never survives a push whose query validates.
     */
    private class ScopeAmendment(val health: String?, val resetsReconciliation: Boolean) {
        companion object {
            fun of(existing: ResultRow, rule: ConformanceRulePush, queryHealth: String?): ScopeAmendment {
                if (rule.status != ACTIVE_STATUS) return ScopeAmendment(null, resetsReconciliation = false)
                val amended = existing[Rules.scopeQuery] != rule.scope.query || existing[Rules.status] != ACTIVE_STATUS
                if (queryHealth != null) return ScopeAmendment(queryHealth, resetsReconciliation = amended)
                val kept = existing[Rules.scopeHealth]?.takeUnless { amended || it == SCOPE_INVALID }
                return ScopeAmendment(kept, resetsReconciliation = amended)
            }
        }
    }

    /**
     * The mirror's two caps, checked under the table lock so concurrent pushes cannot jointly pass them: at most [maxRules] rows (a NEW key
     * only — an update never adds a row) and at most [maxDocumentBytes] of stored documents in total (this rule's new document
     * replacing its own old one). Either miss is a `400` naming the cap.
     */
    private suspend fun requireRoomFor(rule: ConformanceRulePush, isNew: Boolean) {
        if (isNew && Rules.selectAll().count() >= maxRules) {
            throw ConformanceRegistryFullException("The conformance rule registry is full ($maxRules rules)")
        }
        val total = octetLength(Rules.document).sum()
        val others = Rules.select(total).where { Rules.key neq rule.key }.map { it[total] }.singleOrNull() ?: 0L
        if (others + documentOf(rule).toByteArray().size > maxDocumentBytes) {
            throw ConformanceRegistryFullException("The stored conformance rule documents would exceed $maxDocumentBytes bytes in total")
        }
    }

    private fun documentOf(rule: ConformanceRulePush): String =
        json.encodeToString(ConformanceRuleBody.serializer(), ConformanceRuleBody(rule.scope, rule.enforcement, rule.overrides))

    private fun writeRule(
        statement: org.jetbrains.exposed.v1.core.statements.UpdateBuilder<*>,
        rule: ConformanceRulePush,
        amend: ScopeAmendment,
        pushedBy: UInt,
        now: Long,
    ) {
        statement[Rules.key] = rule.key
        statement[Rules.adrId] = rule.adrId
        statement[Rules.revision] = rule.revision
        // An applied push always writes the floor back (V57): a reset was waiting for exactly this push.
        statement[Rules.revisionResetAt] = null
        statement[Rules.name] = rule.name
        statement[Rules.status] = rule.status
        statement[Rules.deleted] = rule.deleted
        statement[Rules.url] = rule.url
        statement[Rules.supersededBy] = rule.supersededBy
        statement[Rules.scopeQuery] = rule.scope.query
        statement[Rules.mode] = rule.enforcement.mode.name
        statement[Rules.complyBy] = rule.enforcement.complyBy
        statement[Rules.cadenceDays] = rule.enforcement.manual?.cadenceDays
        // Both cleared by a push that turns the rule MANUAL: only the mode's own block is ever stored in its columns.
        statement[Rules.checkId] = rule.enforcement.automated?.checkId
        statement[Rules.freshnessDays] = rule.enforcement.automated?.freshnessDays
        statement[Rules.document] = documentOf(rule)
        statement[Rules.scopeHealth] = amend.health
        if (rule.status != ACTIVE_STATUS || amend.resetsReconciliation) statement[Rules.undeterminedCount] = 0
        if (amend.resetsReconciliation) statement[Rules.lastReconciledAt] = null
        statement[Rules.pushedBy] = pushedBy
        statement[Rules.updatedAt] = now
    }

    private suspend fun readHead(key: String): StoredRuleHead? = suspendTransaction(database) {
        // The head only: `document` can be megabytes and an unbudgeted content read must not ride a stale-push check.
        Rules.select(Rules.revision, Rules.revisionResetAt, Rules.scopeHealth).where { Rules.key eq key }.singleOrNull()
            ?.let { StoredRuleHead(it[Rules.revision], it[Rules.scopeHealth], it[Rules.revisionResetAt] != null) }
    }

    private fun StoredRuleHead.unchanged(key: String) = PushResult(key, revision, applied = false, scopeHealth = scopeHealth)

    /**
     * The ADMIN reset of [key]'s revision floors (V57, `.claude/docs/conformance.md` "Revision reset"): [floor] names what is lifted.
     * The rule's own floor is lifted until the next push applies (`revision_reset_at` is stamped with the clock) for `RULE`/`BOTH`; the
     * waiver set's floor is reset through `waivers_revision = NULL` for `WAIVERS`/`BOTH`. The floor not named is left as it was, and
     * a `WAIVERS` reset leaves `revision_reset_at` untouched (nothing waits for a push). Nothing else is touched — the stored rule, its
     * records, overrides and waivers stay as they were. Any stored rule qualifies, a deleted or closed one included. Under the one rules
     * lock, so it orders against a concurrent push. Returns the revision it left, the waiver revision (the one it cleared, null when
     * there was none; for `RULE` the current one) and the row's `resetAt` after the write, or null for an unknown key.
     */
    suspend fun resetRevisionFloors(key: String, floor: ConformanceResetFloor = ConformanceResetFloor.BOTH): ConformanceRevisionReset? =
        lockingTransaction(database, LOCK_CONFORMANCE_RULES) {
            val row = Rules.select(Rules.id, Rules.revision, Rules.waiversRevision, Rules.revisionResetAt)
                .where { Rules.key eq key }.singleOrNull() ?: return@lockingTransaction null
            val stamp = if (floor.liftsRule) clock() else null
            Rules.update({ Rules.id eq row[Rules.id].value }) {
                if (stamp != null) it[revisionResetAt] = stamp
                if (floor.liftsWaivers) it[waiversRevision] = null
            }
            ConformanceRevisionReset(key, row[Rules.revision], row[Rules.waiversRevision], stamp ?: row[Rules.revisionResetAt])
        }

    /**
     * Withdraws a reset still waiting for its push (2.89.0): `revision_reset_at` goes back to NULL, so the rule's revision floor is in
     * force again. Idempotent — nothing waiting is a no-op ([ConformanceResetCancel.cancelledResetAt] null). A cleared waiver floor
     * cannot come back (its old revision is gone). Any stored rule qualifies. Under the same lock as the reset and a push. Null for an
     * unknown key.
     */
    internal suspend fun cancelRevisionReset(key: String): ConformanceResetCancel? = lockingTransaction(database, LOCK_CONFORMANCE_RULES) {
        val row = Rules.select(Rules.id, Rules.revisionResetAt).where { Rules.key eq key }.singleOrNull()
            ?: return@lockingTransaction null
        val pending = row[Rules.revisionResetAt]
        if (pending != null) Rules.update({ Rules.id eq row[Rules.id].value }) { it[revisionResetAt] = null }
        ConformanceResetCancel(pending)
    }

    /** The reset state of [key]: `resetAt` is set while a reset waits for its next push. Null for an unknown key. */
    suspend fun revisionResetState(key: String): ConformanceRevisionReset? = suspendTransaction(database) {
        Rules.select(Rules.revision, Rules.waiversRevision, Rules.revisionResetAt).where { Rules.key eq key }.singleOrNull()
            ?.let { ConformanceRevisionReset(key, it[Rules.revision], it[Rules.waiversRevision], it[Rules.revisionResetAt]) }
    }

    /**
     * The stored rule — deleted rules included, with `deleted` always present — or null when the key was never pushed. NOT budgeted:
     * the routes answer through [readRuleBody]; this is the in-process seam (the reconciler's and the tests' reads).
     */
    internal suspend fun readRule(key: String): ConformanceRuleResponse? {
        requireRuleKey(key, "path key")
        return suspendTransaction(database) {
            Rules.selectAll().where { Rules.key eq key }.singleOrNull()?.let(::ruleResponse)
        }
    }

    /**
     * The JSON text of `GET …/rules/{key}`, or null when the key was never pushed (a `404` that reserved nothing). The stored
     * `document` can be megabytes (the push body cap is 4 MiB) and both routes answer any authenticated caller or `rules` key, so
     * the read is admitted through the one [ch.nokillswit.infra.concurrency.ReadLedger] (`.claude/docs/security.md`
     * "Whole-workspace content reads are admitted through the one read ledger"): the row's size is read first (a scalar, never the
     * text), [RULE_READ_RATIO] times it is reserved, the row is read, any growth over the reserved size is charged, and the
     * response is ENCODED inside the reservation (the `ConversionImportService.entityDocumentsBody` idiom) so it is released only
     * once nothing but the finished text is left. A refusal is the ledger's `429` (or the `400` when this one rule is larger than
     * the whole budget).
     */
    suspend fun readRuleBody(key: String): String? {
        requireRuleKey(key, "path key")
        val size = suspendTransaction(database) {
            val length = octetLength(Rules.document)
            Rules.select(length).where { Rules.key eq key }.singleOrNull()?.let { it[length] ?: 0L }
        } ?: return null
        entities.readLedger.open().use { reservation ->
            try {
                reservation.reserve(size * RULE_READ_RATIO)
                val (response, readSize) = suspendTransaction(database) {
                    val length = octetLength(Rules.document)
                    Rules.select(Rules.columns + length).where { Rules.key eq key }.singleOrNull()
                        ?.let { ruleResponse(it) to (it[length] ?: 0L) }
                } ?: return null
                // Drawn from what the reservation prepaid; only a row that grew since the size read reserves on top.
                reservation.charge(readSize * RULE_READ_RATIO)
                return responseJson.encodeToString(ConformanceRuleResponse.serializer(), response)
            } catch (cause: ReadBudgetExceeded) {
                throwReadBudgetHttp(cause, "conformance")
            }
        }
    }

    private fun ruleResponse(row: ResultRow): ConformanceRuleResponse {
        val body = json.decodeFromString(ConformanceRuleBody.serializer(), row[Rules.document])
        return ConformanceRuleResponse(
            key = row[Rules.key],
            adrId = row[Rules.adrId],
            revision = row[Rules.revision],
            name = row[Rules.name],
            status = row[Rules.status],
            deleted = row[Rules.deleted],
            url = row[Rules.url],
            supersededBy = row[Rules.supersededBy],
            scope = body.scope,
            enforcement = body.enforcement,
            overrides = body.overrides,
            scopeHealth = row[Rules.scopeHealth],
            lastReconciledAt = row[Rules.lastReconciledAt],
        )
    }

    /**
     * Section 6.3: evaluates [request]'s query over the whole active workspace and counts what it selects. Stores,
     * audits and logs nothing. A refused query (syntax, validation, budget, a workspace too large on its own) is a
     * `200` carrying its diagnostics and zero counts; contention is a `429` (with `Retry-After`) once the request has waited up to
     * `INTEGRATION_READ_WAIT_MILLIS` for a permit and for room (T-CR-12, 2.48.0).
     */
    suspend fun previewScope(request: ScopePreviewRequest): ScopePreviewResponse {
        requirePreviewRequest(request)
        // T-CR-14: refused before any permit or ledger room is taken, and for this path only.
        rawBidiControlDiagnostic(request.query)?.let { return emptyPreview(listOf(it)) }
        return when (val attempt = entities.evaluateScopeText(request.query, entities.integrationReadWait())) {
            is ScopeAttempt.Refused -> emptyPreview(attempt.diagnostics)
            is ScopeAttempt.Evaluated -> {
                val members = attempt.evaluation.members.sortedWith(compareBy({ it.blueprint }, { it.identifier }))
                ScopePreviewResponse(
                    diagnostics = emptyList(),
                    total = members.size,
                    byBlueprint = members.groupingBy { it.blueprint }.eachCount().toSortedMap()
                        .map { ScopeBlueprintCount(it.key, it.value) },
                    byTeam = byTeam(members),
                    undetermined = attempt.evaluation.undetermined,
                    sample = members.take(request.sampleSize).map {
                        ScopeSampleEntity(it.id.toLong(), it.blueprint, it.identifier, it.title, it.team.firstOrNull())
                    },
                    evaluatedAt = clock(),
                )
            }
        }
    }

    private fun emptyPreview(diagnostics: List<QueryDiagnostic>) = ScopePreviewResponse(
        diagnostics = diagnostics,
        total = 0,
        byBlueprint = emptyList(),
        byTeam = emptyList(),
        undetermined = 0,
        sample = emptyList(),
        evaluatedAt = clock(),
    )

    /** One bucket per PRIMARY team (the first effective value; none = `null`), the biggest first, the unowned last on a tie. */
    private fun byTeam(members: List<ScopeMember>): List<ScopeTeamCount> =
        members.groupingBy { it.team.firstOrNull() }.eachCount().map { ScopeTeamCount(it.key, it.value) }
            .sortedWith(compareByDescending<ScopeTeamCount> { it.count }.thenBy(nullsLast()) { it.team })
}
