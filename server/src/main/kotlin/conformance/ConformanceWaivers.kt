package ch.nokillswit.conformance

import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.blueprints.requireIdentifierGrammar
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.requireEntityIdentifier
import ch.nokillswit.infra.db.insertRows
import ch.nokillswit.infra.db.lockingTransaction
import ch.nokillswit.infra.validation.hasBidiControl
import ch.nokillswit.infra.validation.sanitizeSingleLine
import ch.nokillswit.infra.db.quantizedForInList
import io.ktor.server.plugins.BadRequestException
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.core.Join
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import java.time.LocalDate

/**
 * Waivers (`.claude/docs/conformance.md` "Waivers", section 6.5, V55): the latest approved, unexpired set Hammurabi pushes for a rule,
 * mirrored whole. A waiver is read, never written, by the status function: a record whose entity has one in force reads
 * [ConformanceStatus.EXEMPT] (`ConformanceStatus.kt`). The identity of a waiver is matched by the DATABASE's `lower(...)` like an
 * override's (`ConformanceEnforcement.kt`'s rule: never Kotlin's `lowercase()`).
 */

/**
 * One waiver of a `PUT …/rules/{key}/waivers` body (6.5). `waiverId` is a Long so a value past `Int` is a named `400`, not a decode
 * failure.
 */
@Serializable
data class ConformanceWaiverEntry(
    val waiverId: Long,
    val entity: ConformanceEntityRef,
    val until: String,
    val reason: String,
    val approvedBy: String,
    val url: String,
)

/** `PUT /integration/conformance/v1/rules/{key}/waivers` — Hammurabi's whole approved, unexpired set for one rule (section 6.5). */
@Serializable
data class ConformanceWaiverSet(val revision: Long, val waivers: List<ConformanceWaiverEntry>)

/** The answer: the waiver-set revision Toadie HOLDS after the call (the pushed one when applied, the higher stored one when not). */
@Serializable
data class ConformanceWaiversResponse(val key: String, val revision: Long, val applied: Boolean)

/**
 * The waiver in force on a 6.7 row (T-CR-6): the 6.5 waiver without its `entity`. Non-null exactly when the row's status is EXEMPT.
 * Plain text everywhere it is rendered; `url` is only ever stored and shown, never fetched.
 */
@Serializable
data class ConformanceWaiver(val waiverId: Int, val until: String, val reason: String, val approvedBy: String, val url: String)

internal const val MAX_WAIVERS = 1000
private const val MAX_WAIVER_REASON_LENGTH = 2000
private const val MAX_WAIVER_APPROVER_LENGTH = 50
private const val MAX_WAIVER_URL_LENGTH = 2000

/** The most waiver text the whole mirror may hold, in [waiverBytes]: the rule mirror's own figure (CR-B, extended to 6.5 by T-CR-7). */
internal const val MAX_WAIVER_BYTES = 64L * 1024 * 1024

/**
 * THE byte measure of the stored-waiver cap, defined once: the UTF-8 octet length of the six text members a push stores for a waiver
 * (`blueprint`, `identifier`, `until`, `reason`, `approvedBy`, `url`; PostgreSQL's `octet_length` of those columns). The numeric
 * `waiverId` and the two derived identity keys are not counted. A rule's total is kept in `conformance_rules.waivers_bytes` by the push
 * that replaces its set.
 */
internal fun waiverBytes(waiver: ConformanceWaiverEntry): Long =
    listOf(waiver.entity.blueprint, waiver.entity.identifier, waiver.until, waiver.reason, waiver.approvedBy, waiver.url)
        .sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() }

/**
 * Returns [set] with its free-text members trimmed; throws a `400` for the first bound it breaks (CR-C): the path key's grammar;
 * `revision` at least 0; at most [MAX_WAIVERS] waivers; per waiver `waiverId` 1..2^31-1, `entity` by the 6.2 grammar (no `repository`: an
 * unknown member is the decoder's `400`), `until` a real calendar date (a past one is accepted: it is inert), `reason` 1-2000 and
 * `approvedBy` 1-50 UTF-16 units after the trim and on one line, `url` an absolute http(s) URL with a host and no userinfo (2000), and no
 * control or bidirectional character in any of the three texts. `[]` is valid. Duplicate entities are NOT judged here: "one waiver per
 * entity" is matched by the database's `lower(...)` (see [replaceWaivers]), the one folding every identity key is stored and compared by.
 */
internal fun sanitizeWaiverSet(pathKey: String, set: ConformanceWaiverSet): ConformanceWaiverSet {
    requireRuleKey(pathKey, "path key")
    if (set.revision < 0) throw BadRequestException("revision must not be negative")
    if (set.waivers.size > MAX_WAIVERS) throw BadRequestException("waivers must carry at most $MAX_WAIVERS entries")
    return set.copy(waivers = set.waivers.mapIndexed { index, waiver -> sanitizeWaiver(waiver, "waivers[$index]") })
}

private fun sanitizeWaiver(waiver: ConformanceWaiverEntry, field: String): ConformanceWaiverEntry {
    if (waiver.waiverId !in 1..Int.MAX_VALUE) throw BadRequestException("$field.waiverId must be 1-${Int.MAX_VALUE}")
    requireIdentifierGrammar(waiver.entity.blueprint, "$field.entity.blueprint")
    requireEntityIdentifier(waiver.entity.identifier, "$field.entity.identifier")
    requireStrictDate(waiver.until, "$field.until")
    val reason = sanitizeWaiverText(waiver.reason, "$field.reason", MAX_WAIVER_REASON_LENGTH)
    val approvedBy = sanitizeWaiverText(waiver.approvedBy, "$field.approvedBy", MAX_WAIVER_APPROVER_LENGTH)
    val url = sanitizeSingleLine(waiver.url, "$field.url")
    if (hasBidiControl(url)) throw BadRequestException("$field.url must not contain bidirectional control characters")
    requireWebUrl(url, "$field.url", RULE_URL_SCHEMES, MAX_WAIVER_URL_LENGTH, shownSchemes = "http(s)")
    return waiver.copy(reason = reason, approvedBy = approvedBy, url = url)
}

private fun sanitizeWaiverText(value: String, field: String, maxLength: Int): String {
    val text = sanitizeSingleLine(value, field)
    if (hasBidiControl(text)) throw BadRequestException("$field must not contain bidirectional control characters")
    if (text.length !in 1..maxLength) throw BadRequestException("$field must be 1-$maxLength characters")
    return text
}

/** What a push is ordered against: the rule row's id and the stored waiver-set revision (null = none was ever pushed). */
private class WaiverHead(val ruleId: UInt, val revision: Long?)

private suspend fun readWaiverHead(key: String): WaiverHead? {
    val rules = ConformanceService.Rules
    return rules.select(rules.id, rules.waiversRevision).where { rules.key eq key }.singleOrNull()
        ?.let { WaiverHead(it[rules.id].value, it[rules.waiversRevision]) }
}

/** A push at or below the stored revision changes nothing; a rule never given a set takes any revision. */
private fun WaiverHead.supersedes(revision: Long) = this.revision == null || revision > this.revision

/**
 * Section 6.5: replaces the rule's waiver set with [input]. Whole-set replace, last-writer-wins on `revision`, in this order:
 *
 *  1. the bounds ([sanitizeWaiverSet]) — a `400` before anything is read;
 *  2. in one short read transaction the identity keys of the set are folded by the DATABASE's `lower(...)` and two waivers whose keys
 *     are equal are a `400` (never the unique index's `409`: spellings that Kotlin keeps apart but `lower()` folds together are ONE
 *     entity), then the head is read: a key never pushed is a `404` (a rule pushed as deleted keeps its row, so Hammurabi's closing `[]`
 *     is a `200`), and a `revision` at or below the stored one is answered `applied: false` with the STORED revision WITHOUT taking the
 *     lock (the full resync sends every set every six hours);
 *  3. otherwise ONE `LOCK_CONFORMANCE_RULES` transaction: the head is read again, the 64 MiB cap is checked against the running totals
 *     (`SUM(waivers_bytes)` over the other rules' rows plus this set's [waiverBytes]; a miss is the typed `400` of
 *     [ConformanceRegistryFullException]), the old rows are deleted, the new ones inserted and the revision, time and byte total stamped.
 *
 * No record is written and no reconcile is requested: a waiver is read at status time, so the push is effective at once, for a set
 * kept for an entity that is not in scope yet as well. A set for a rule that is not ACTIVE is stored and inert.
 */
suspend fun ConformanceService.replaceWaivers(pathKey: String, input: ConformanceWaiverSet): ConformanceWaiversResponse {
    val set = sanitizeWaiverSet(pathKey, input)
    val (keys, head) = suspendTransaction(database) {
        val keys = requireDistinctEntities(set.waivers.map { it.entity }, "waivers must not name an entity twice")
        keys to (readWaiverHead(pathKey) ?: throw NotFoundException("Rule not found"))
    }
    if (!head.supersedes(set.revision)) return ConformanceWaiversResponse(pathKey, checkNotNull(head.revision), applied = false)
    return lockingTransaction(database, LOCK_CONFORMANCE_RULES) {
        val locked = readWaiverHead(pathKey) ?: throw NotFoundException("Rule not found")
        if (!locked.supersedes(set.revision)) {
            return@lockingTransaction ConformanceWaiversResponse(pathKey, checkNotNull(locked.revision), applied = false)
        }
        val bytes = set.waivers.sumOf(::waiverBytes)
        requireWaiverRoom(locked.ruleId, bytes)
        val waivers = ConformanceService.Waivers
        waivers.deleteWhere { waivers.ruleId eq locked.ruleId }
        waivers.insertRows(set.waivers.zip(keys)) { (waiver, key) ->
            this[waivers.ruleId] = locked.ruleId
            this[waivers.waiverId] = waiver.waiverId.toInt()
            this[waivers.blueprint] = waiver.entity.blueprint
            this[waivers.identifier] = waiver.entity.identifier
            this[waivers.blueprintKey] = key.first
            this[waivers.identifierKey] = key.second
            this[waivers.until] = waiver.until
            this[waivers.reason] = waiver.reason
            this[waivers.approvedBy] = waiver.approvedBy
            this[waivers.url] = waiver.url
        }
        val rules = ConformanceService.Rules
        rules.update({ rules.id eq locked.ruleId }) {
            it[waiversRevision] = set.revision
            it[waiversUpdatedAt] = clock()
            it[waiversBytes] = bytes
        }
        ConformanceWaiversResponse(pathKey, set.revision, applied = true)
    }
}

/**
 * The 64 MiB cap over every stored waiver text (D3, CR-B extended to 6.5): the OTHER rules' running totals plus this set's [bytes]. One
 * `SUM` over at most `maxRules` rule rows, under the table lock so concurrent pushes cannot jointly pass it. A miss is the typed `400`
 * ([ConformanceRegistryFullException]) whose `detail` names the cap.
 */
private suspend fun ConformanceService.requireWaiverRoom(ruleId: UInt, bytes: Long) {
    val rules = ConformanceService.Rules
    val total = rules.waiversBytes.sum()
    val others = rules.select(total).where { rules.id neq ruleId }.map { it[total] }.singleOrNull() ?: 0L
    val cap = maxWaiverBytes()
    if (others + bytes > cap) {
        throw ConformanceRegistryFullException("The stored conformance waivers would exceed $cap bytes in total")
    }
}

/**
 * [ConformanceService.Records]' join with the waiver naming each record's entity (a LEFT join, so a record without one is kept): the
 * rule's own set, matched by the database's `lower(...)` of the blueprint and entity identifier against the stored keys. The waiver is
 * read at status time and never feeds an index probe, so it needs no column on the record.
 */
internal fun Join.leftJoinWaivers(): Join {
    val records = ConformanceService.Records
    val waivers = ConformanceService.Waivers
    return join(waivers, JoinType.LEFT, additionalConstraint = {
        (waivers.ruleId eq records.ruleId) and
            (waivers.blueprintKey eq BlueprintService.Blueprints.identifier.lowerCase()) and
            (waivers.identifierKey eq EntityService.Entities.identifier.lowerCase())
    })
}

/**
 * The waivers the pushes stored for ONE entity across rules, by rule id, as `(waiver row id, until)`: small tuples, matched by identity in
 * the database. The caller's transaction. A waiver whose day has passed is returned too (the status function ignores it).
 */
internal suspend fun waiversOfEntity(entityId: UInt): Map<UInt, Pair<Long, LocalDate>> {
    val entities = EntityService.Entities
    val blueprints = BlueprintService.Blueprints
    val waivers = ConformanceService.Waivers
    return (entities innerJoin blueprints)
        .join(waivers, JoinType.INNER, additionalConstraint = {
            (waivers.blueprintKey eq blueprints.identifier.lowerCase()) and (waivers.identifierKey eq entities.identifier.lowerCase())
        })
        .select(waivers.ruleId, waivers.id, waivers.until)
        .where { entities.id eq entityId }
        .toList()
        .associate { it[waivers.ruleId].value to (it[waivers.id].value to LocalDate.parse(it[waivers.until])) }
}

/** The wire waivers of the given waiver row ids (a page's rows, never every waiver): the texts are read here only. */
internal suspend fun waiverDetails(rowIds: Collection<Long>): Map<Long, ConformanceWaiver> {
    if (rowIds.isEmpty()) return emptyMap()
    val waivers = ConformanceService.Waivers
    return waivers.selectAll().where { waivers.id inList rowIds.quantizedForInList() }
        .map {
            it[waivers.id].value to ConformanceWaiver(
                waiverId = it[waivers.waiverId],
                until = it[waivers.until],
                reason = it[waivers.reason],
                approvedBy = it[waivers.approvedBy],
                url = it[waivers.url],
            )
        }
        .toList().toMap()
}
