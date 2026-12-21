package ch.nokillswit.conformance

import ch.nokillswit.blueprints.requireIdentifierGrammar
import ch.nokillswit.entities.requireEntityIdentifier
import ch.nokillswit.infra.validation.hasBidiControl
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * The runner's result report (`POST /integration/conformance/v1/results`, section 6.9; `.claude/docs/conformance.md` "Reporting results"):
 * a batch of 1-200 rows that REPORTS AND SKIPS per row, the entity import's idiom. This file holds the wire shapes, the pure per-row
 * validation ([sanitizeResultRow]); the write is [ConformanceService.reportResults] (`ConformanceReportWrite.kt`).
 */

/** A batch carries 1-200 rows; any other count is a request-level `400`. */
internal const val MAX_RESULT_ROWS = 200

/** `runId` is 1-128 printable ASCII characters without whitespace (the width of `conformance_results.run_id`). */
internal const val MAX_RUN_ID_LENGTH = 128

/** The bounds of a row's `checkedAt` on the feature clock: no older than 30 days, no more than 5 minutes ahead. */
internal const val MAX_RESULT_AGE_MILLIS = 30 * MILLIS_PER_DAY
internal const val MAX_RESULT_SKEW_MILLIS = 5 * 60 * 1000L

private const val MAX_REPORTED_MESSAGE_LENGTH = 500

/** The request body. `results` stay raw JSON so a malformed row is that row's `INVALID`, never the whole batch's `400`. */
@Serializable
data class ConformanceResultsRequest(val runId: String, val results: List<JsonElement>)

/** The entity a row resolved to, in its stored spelling (6.9: no `title`). */
@Serializable
data class ConformanceReportedEntity(val id: Long, val blueprint: String, val identifier: String)

/**
 * One row's answer, in request order. `entity` is the one live entity the row's reference resolved to or an explicit `null` (a row
 * naming its entity by `{id}` echoes it only when `ACCEPTED` or `DUPLICATE`, CONTRACT.md 6.2: ids are sequential; an `INVALID` row is
 * never resolved); `detail` is present on a row that is not `ACCEPTED` only: one fixed sentence naming the broken bound or the reason,
 * never a submitted value (T-CR-4).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ConformanceResultAnswer(
    val index: Int,
    val status: String,
    val entity: ConformanceReportedEntity?,
    // The server's JSON encodes defaults: NEVER keeps the member OFF the wire of an ACCEPTED row (the fixture's key set), 6.9.
    @EncodeDefault(EncodeDefault.Mode.NEVER) val detail: String? = null,
)

@Serializable
data class ConformanceResultsResponse(val results: List<ConformanceResultAnswer>)

/** The row statuses of 6.9, in the precedence a row is judged by (the first that applies wins). */
internal enum class ResultRowStatus {
    INVALID, UNKNOWN_RULE, RULE_NOT_ACTIVE, UNKNOWN_ENTITY, AMBIGUOUS_ENTITY, NOT_IN_SCOPE, MODE_MISMATCH, DUPLICATE, ACCEPTED,
}

/** The fixed `detail` sentences of the refused statuses (never a submitted value; the INVALID ones are the field checks below). */
internal object ResultDetail {
    const val SHAPE = "The row is not a result object of the documented shape."
    const val RULE = "rule must match ^ADR-\\d{4,}\$ and be at most 40 characters."
    const val CHECK_ID = "checkId must match ^[a-z0-9][a-z0-9._-]{0,63}\$."
    const val ENTITY_FORM = "entity must be exactly one of {blueprint, identifier}, {repository} or {id}."
    const val BLUEPRINT = "entity.blueprint must be 1-100 characters of [A-Za-z0-9@_.:/=-]."
    const val IDENTIFIER = "entity.identifier must be 1-200 characters of the entity identifier grammar and not '.' or '..'."
    const val REPOSITORY = "entity.repository must be a repository address of 1-500 characters without credentials."
    const val ENTITY_ID = "entity.id must be an integer from 1 to 2147483647."
    const val VERDICT = "verdict must be PASS, FAIL, NOT_APPLICABLE or ERROR."
    const val CHECKED_AT = "checkedAt must be at most 5 minutes ahead and at most 30 days old."
    const val EVIDENCE_URL = "evidenceUrl must be an absolute https URL of at most 2000 ASCII characters without credentials."
    const val MESSAGE = "message must be at most 500 characters of single-line text without control or bidirectional characters."
    const val OUT_OF_REACH = "No rule with that key uses this check id."
    const val UNKNOWN_RULE = "No rule with this key has been pushed."
    const val RULE_NOT_ACTIVE = "The rule is not active."
    const val UNKNOWN_ENTITY = "No active entity matches (a repository address is matched as of the last reconciliation)."
    const val AMBIGUOUS_ENTITY = "More than one entity matches this repository address."
    const val NOT_IN_SCOPE = "The entity is not in the rule's scope."
    const val MODE_MANUAL = "The rule is MANUAL for this entity: only a person attests it."
    const val CHECK_ID_DIFFERS = "checkId differs from the check id in force for this entity."
    const val DUPLICATE_STORED = "This reporting key already stored a result with this runId for the entity's current record."
    const val DUPLICATE_IN_BATCH = "An earlier row of this batch already reports this entity's current record."
}

/** A row's decoded shape: every bound is checked by [sanitizeResultRow], never by the decoder. */
@Serializable
private class ReportedRow(
    val rule: String,
    val checkId: String,
    val entity: ReportedEntityReference,
    val verdict: String,
    val checkedAt: Long,
    val evidenceUrl: String? = null,
    val message: String? = null,
)

@Serializable
private class ReportedEntityReference(
    val blueprint: String? = null,
    val identifier: String? = null,
    val repository: String? = null,
    /** Raw so that a string, a fraction or an object is this row's `INVALID` (`ENTITY_ID`), never a `SHAPE`. `JsonNull` reads as absent. */
    val id: JsonElement? = null,
)

/** How a valid row names its entity: by identity, by the NORMALISED repository address, or by the entity's id. */
internal sealed interface EntityTarget {
    data class Identity(val blueprint: String, val identifier: String) : EntityTarget

    data class Repository(val address: String) : EntityTarget

    /** The entity's id, 1..2147483647 (what `/due` answers as `entity.id`). */
    data class Id(val id: UInt) : EntityTarget
}

/** A row that passed every bound, with its free text trimmed and the repository normalised. */
internal class ValidRow(
    val rule: String,
    val checkId: String,
    val target: EntityTarget,
    val verdict: ConformanceVerdict,
    val checkedAt: Long,
    val evidenceUrl: String?,
    val message: String?,
)

internal sealed interface RowCheck {
    class Valid(val row: ValidRow) : RowCheck

    /** [detail] is one of [ResultDetail]'s fixed INVALID sentences. */
    class Invalid(val detail: String) : RowCheck
}

private class InvalidRow(val detail: String) : RuntimeException(detail, null, false, false)

private val strictJson = Json

/** `runId` and the row count: the request-level `400`s (everything else is a row's `INVALID`). */
internal fun requireResultsRequest(request: ConformanceResultsRequest) {
    if (request.runId.length !in 1..MAX_RUN_ID_LENGTH || !request.runId.all { it.code in 0x21..0x7E }) {
        throw BadRequestException("runId must be 1-$MAX_RUN_ID_LENGTH printable ASCII characters without whitespace")
    }
    if (request.results.size !in 1..MAX_RESULT_ROWS) throw BadRequestException("results must carry 1-$MAX_RESULT_ROWS rows")
}

/**
 * Judges ONE raw row on its own bounds, against the feature clock's [now]: [RowCheck.Valid] with the cleaned row, or
 * [RowCheck.Invalid] naming the FIRST bound it breaks, in the contract's member order (`rule`, `checkId`, `entity`, `verdict`,
 * `checkedAt`, `evidenceUrl`, `message`). Pure. The validators are the ones the push, the attestation and the entity write use; their
 * `400` becomes this row's fixed sentence, so nothing a caller sent is ever echoed.
 */
internal fun sanitizeResultRow(element: JsonElement, now: Long): RowCheck = try {
    RowCheck.Valid(parseRow(decodeRow(element), now))
} catch (invalid: InvalidRow) {
    RowCheck.Invalid(invalid.detail)
}

private fun decodeRow(element: JsonElement): ReportedRow = try {
    strictJson.decodeFromJsonElement<ReportedRow>(element)
} catch (_: SerializationException) {
    throw InvalidRow(ResultDetail.SHAPE)
}

private fun parseRow(row: ReportedRow, now: Long) = ValidRow(
    rule = row.rule.also { requireOr(ResultDetail.RULE) { requireRuleKey(it) } },
    checkId = row.checkId.also { requireOr(ResultDetail.CHECK_ID) { requireCheckId(it, "checkId") } },
    target = parseTarget(row.entity),
    verdict = ConformanceVerdict.entries.firstOrNull { it.name == row.verdict } ?: throw InvalidRow(ResultDetail.VERDICT),
    checkedAt = row.checkedAt.also {
        if (it < now - MAX_RESULT_AGE_MILLIS || it > now + MAX_RESULT_SKEW_MILLIS) throw InvalidRow(ResultDetail.CHECKED_AT)
    },
    evidenceUrl = row.evidenceUrl?.let { sanitizeEvidenceUrl(it) },
    message = row.message?.let { sanitizeMessage(it) },
)

/** Runs [check] (one of the shared `400` validators) and turns its refusal into this row's fixed [detail]. */
private inline fun requireOr(detail: String, check: () -> Unit) {
    try {
        check()
    } catch (_: BadRequestException) {
        throw InvalidRow(detail)
    }
}

/** A JSON integer literal without sign, fraction, exponent or leading zero, at most ten digits. */
private val ENTITY_ID_LITERAL = Regex("^[1-9][0-9]{0,9}$")

private fun parseTarget(entity: ReportedEntityReference): EntityTarget {
    val id = entity.id.takeUnless { it == null || it is JsonNull }
    val named = listOf(entity.blueprint != null || entity.identifier != null, entity.repository != null, id != null).count { it }
    val byIdentity = entity.blueprint != null && entity.identifier != null && entity.repository == null && id == null
    val byRepository = entity.repository != null && entity.blueprint == null && entity.identifier == null && id == null
    return when {
        named != 1 -> throw InvalidRow(ResultDetail.ENTITY_FORM)
        byIdentity -> {
            val blueprint = checkNotNull(entity.blueprint)
            val identifier = checkNotNull(entity.identifier)
            requireOr(ResultDetail.BLUEPRINT) { requireIdentifierGrammar(blueprint, "entity.blueprint") }
            requireOr(ResultDetail.IDENTIFIER) { requireEntityIdentifier(identifier, "entity.identifier") }
            EntityTarget.Identity(blueprint, identifier)
        }
        // The index's own bound and normalisation: longer than 500 characters AS WRITTEN (before the trim) or credentials = not matchable.
        byRepository -> {
            val address = normalizeRepository(checkNotNull(entity.repository)) ?: throw InvalidRow(ResultDetail.REPOSITORY)
            EntityTarget.Repository(address)
        }
        id != null -> EntityTarget.Id(parseEntityId(id))
        // One of the two identity members alone: not a form.
        else -> throw InvalidRow(ResultDetail.ENTITY_FORM)
    }
}

/** An entity id as a JSON NUMBER literal, 1..2147483647 (a string, a boolean, a fraction or an exponent is `ENTITY_ID`). */
private fun parseEntityId(element: JsonElement): UInt {
    val literal = (element as? JsonPrimitive)?.takeUnless { it.isString }?.content
    val value = literal?.takeIf { ENTITY_ID_LITERAL.matches(it) }?.toLong()
    if (value == null || value > Int.MAX_VALUE) throw InvalidRow(ResultDetail.ENTITY_ID)
    return value.toUInt()
}

private fun sanitizeEvidenceUrl(raw: String): String {
    val url = raw.trim()
    requireOr(ResultDetail.EVIDENCE_URL) { requireEvidenceUrl(url) }
    return url
}

/** One line, at most 500 characters, no control or bidirectional character; blank means no message. */
private fun sanitizeMessage(raw: String): String? {
    val message = raw.trim()
    val broken = message.length > MAX_REPORTED_MESSAGE_LENGTH || message.any { it.isISOControl() } || hasBidiControl(message)
    if (broken) throw InvalidRow(ResultDetail.MESSAGE)
    return message.ifEmpty { null }
}
