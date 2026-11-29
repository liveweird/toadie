package ch.nokillswit.conformance

import ch.nokillswit.blueprints.requireIdentifierGrammar
import ch.nokillswit.entities.requireEntityIdentifier
import ch.nokillswit.entityquery.MAX_QUERY_LENGTH
import ch.nokillswit.infra.validation.requireNoDuplicates
import ch.nokillswit.infra.validation.sanitizeMultiLine
import ch.nokillswit.infra.validation.sanitizeSingleLine
import io.ktor.server.plugins.BadRequestException
import java.net.URI
import java.net.URISyntaxException
import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * The `conformance/v1` push and preview bounds (`.claude/docs/conformance.md` "Rule bounds"). Every
 * violation is a `400` naming the field. The route runs [sanitizeRulePush] and [requirePreviewRequest] (after the
 * scope gate, which must win over any 400) and the service re-runs them, so a direct caller stays guarded: the
 * feature template's route AND service. A scope query that
 * merely fails the query validator is NOT here — it is stored and reported as `SCOPE_INVALID`.
 */

/** The rule key: Hammurabi's ADR key — `ADR-` and at least four digits, at most the column's 40 characters. */
private val RULE_KEY_REGEX = Regex("^ADR-\\d{4,}$")
private const val MAX_RULE_KEY_LENGTH = 40

/** A token, not a closed enum (agreed with Hammurabi): only `ACTIVE` enforces, anything else closes. */
private val STATUS_REGEX = Regex("^[A-Z][A-Z0-9_]{0,31}$")
internal const val ACTIVE_STATUS = "ACTIVE"
internal const val WITHDRAWN_STATUS = "WITHDRAWN"

private const val MAX_RULE_NAME_LENGTH = 300
private const val MAX_RULE_URL_LENGTH = 2048
private val CHECK_ID_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
private val DATE_SHAPE = Regex("^\\d{4}-\\d{2}-\\d{2}$")
private const val MIN_FRESHNESS_DAYS = 1
private const val MAX_FRESHNESS_DAYS = 365
private const val MIN_CADENCE_DAYS = 7
private const val MAX_CADENCE_DAYS = 730
private const val MAX_INSTRUCTIONS_LENGTH = 4000
private const val MAX_OVERRIDES = 200
private val URL_SCHEMES = setOf("http", "https")

internal const val DEFAULT_PREVIEW_SAMPLE_SIZE = 20
private const val MAX_PREVIEW_SAMPLE_SIZE = 50

/** Validates a rule key's grammar: `^ADR-\d{4,}$`, at most 40 characters. */
internal fun requireRuleKey(key: String, field: String = "key") {
    if (key.length > MAX_RULE_KEY_LENGTH || !RULE_KEY_REGEX.matches(key)) {
        throw BadRequestException("$field must match ^ADR-\\d{4,}\$ and be at most $MAX_RULE_KEY_LENGTH characters")
    }
}

/**
 * Returns [push] with its free-text members trimmed; throws a `400` for the first bound it breaks.
 * [pathKey] is the URL's key, which the body must repeat.
 */
internal fun sanitizeRulePush(pathKey: String, push: ConformanceRulePush): ConformanceRulePush {
    requireRuleKey(pathKey, "path key")
    requireRuleKey(push.key)
    if (push.key != pathKey) throw BadRequestException("key must equal the path key")
    if (push.adrId < 1) throw BadRequestException("adrId must be positive")
    if (push.revision < 0) throw BadRequestException("revision must not be negative")
    val name = sanitizeSingleLine(push.name, "name")
    if (name.length !in 1..MAX_RULE_NAME_LENGTH) throw BadRequestException("name must be 1-$MAX_RULE_NAME_LENGTH characters")
    if (!STATUS_REGEX.matches(push.status)) throw BadRequestException("status must match ^[A-Z][A-Z0-9_]{0,31}\$")
    if (push.deleted && push.status != WITHDRAWN_STATUS) {
        throw BadRequestException("deleted may only be true with status $WITHDRAWN_STATUS")
    }
    requireRuleUrl(push.url)
    push.supersededBy?.let {
        requireRuleKey(it, "supersededBy")
        if (it == push.key) throw BadRequestException("supersededBy must not name the rule itself")
    }
    if (push.scope.query.isBlank() || push.scope.query.length > MAX_QUERY_LENGTH) {
        throw BadRequestException("scope.query must be 1-$MAX_QUERY_LENGTH characters")
    }
    return push.copy(
        name = name,
        enforcement = sanitizeEnforcement(push.enforcement),
        overrides = sanitizeOverrides(push.overrides),
    )
}

private fun requireRuleUrl(url: String) {
    val uri = try {
        URI(url)
    } catch (_: URISyntaxException) {
        throw BadRequestException("url must be an absolute http(s) URL")
    }
    val valid = url.length <= MAX_RULE_URL_LENGTH && uri.isAbsolute && uri.scheme.lowercase() in URL_SCHEMES &&
        !uri.host.isNullOrBlank() && uri.rawUserInfo == null
    if (!valid) {
        throw BadRequestException("url must be an absolute http(s) URL of at most $MAX_RULE_URL_LENGTH characters without credentials")
    }
}

private fun sanitizeEnforcement(enforcement: ConformanceEnforcement): ConformanceEnforcement {
    val (automated, manual) = sanitizeModeBody(enforcement.mode, enforcement.automated, enforcement.manual, "enforcement")
    return enforcement.copy(automated = automated, manual = manual, complyBy = enforcement.complyBy?.also(::requireStrictDate))
}

private fun sanitizeModeBody(
    mode: ConformanceMode,
    automated: AutomatedEnforcement?,
    manual: ManualEnforcement?,
    field: String,
): Pair<AutomatedEnforcement?, ManualEnforcement?> = when (mode) {
    ConformanceMode.AUTOMATED -> {
        if (automated == null || manual != null) {
            throw BadRequestException("$field.automated is required, and $field.manual must be null, for mode AUTOMATED")
        }
        if (!CHECK_ID_REGEX.matches(automated.checkId)) {
            throw BadRequestException("$field.automated.checkId must match ^[a-z0-9][a-z0-9._-]{0,63}\$")
        }
        if (automated.freshnessDays !in MIN_FRESHNESS_DAYS..MAX_FRESHNESS_DAYS) {
            throw BadRequestException("$field.automated.freshnessDays must be $MIN_FRESHNESS_DAYS-$MAX_FRESHNESS_DAYS")
        }
        automated to null
    }
    ConformanceMode.MANUAL -> {
        if (manual == null || automated != null) {
            throw BadRequestException("$field.manual is required, and $field.automated must be null, for mode MANUAL")
        }
        if (manual.cadenceDays !in MIN_CADENCE_DAYS..MAX_CADENCE_DAYS) {
            throw BadRequestException("$field.manual.cadenceDays must be $MIN_CADENCE_DAYS-$MAX_CADENCE_DAYS")
        }
        val instructions = sanitizeMultiLine(manual.instructions, "$field.manual.instructions")
        if (instructions.length > MAX_INSTRUCTIONS_LENGTH) {
            throw BadRequestException("$field.manual.instructions must be at most $MAX_INSTRUCTIONS_LENGTH characters")
        }
        null to manual.copy(instructions = instructions)
    }
}

/** `YYYY-MM-DD` exactly, and a real calendar date (`2027-02-30` is refused). */
private fun requireStrictDate(value: String) {
    val valid = DATE_SHAPE.matches(value) && try {
        LocalDate.parse(value)
        true
    } catch (_: DateTimeParseException) {
        false
    }
    if (!valid) throw BadRequestException("enforcement.complyBy must be a YYYY-MM-DD date")
}

private fun sanitizeOverrides(overrides: List<ConformanceOverride>): List<ConformanceOverride> {
    if (overrides.size > MAX_OVERRIDES) throw BadRequestException("overrides must carry at most $MAX_OVERRIDES entries")
    val sanitized = overrides.mapIndexed { index, override ->
        val field = "overrides[$index]"
        requireIdentifierGrammar(override.entity.blueprint, "$field.entity.blueprint")
        requireEntityIdentifier(override.entity.identifier, "$field.entity.identifier")
        val (automated, manual) = sanitizeModeBody(override.mode, override.automated, override.manual, field)
        override.copy(automated = automated, manual = manual)
    }
    // Entities are matched case-insensitively (findByIdentity), so two spellings of one entity are one duplicate.
    requireNoDuplicates(
        sanitized.map { "${it.entity.blueprint}|${it.entity.identifier}" },
        "overrides must not name an entity twice",
    ) { it.lowercase() }
    return sanitized
}

/** The preview body's only bound: `sampleSize` 0..50. The query text is judged by the query validator (its diagnostics are a `200`). */
internal fun requirePreviewRequest(request: ScopePreviewRequest) {
    if (request.sampleSize !in 0..MAX_PREVIEW_SAMPLE_SIZE) {
        throw BadRequestException("sampleSize must be 0-$MAX_PREVIEW_SAMPLE_SIZE")
    }
}
