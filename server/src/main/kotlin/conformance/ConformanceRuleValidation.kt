package ch.nokillswit.conformance

import ch.nokillswit.blueprints.requireIdentifierGrammar
import ch.nokillswit.entities.requireEntityIdentifier
import ch.nokillswit.entityquery.MAX_QUERY_LENGTH
import ch.nokillswit.entityquery.QueryDiagnostic
import ch.nokillswit.entityquery.QueryDiagnosticCodes
import ch.nokillswit.infra.validation.hasBidiControl
import ch.nokillswit.infra.validation.isBidiControlOrSeparator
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
internal val RULE_URL_SCHEMES = setOf("http", "https")

internal const val DEFAULT_PREVIEW_SAMPLE_SIZE = 20
private const val MAX_PREVIEW_SAMPLE_SIZE = 50

/** Validates a check id (a rule's `automated.checkId`, a result row's, a `/due` request's): `^[a-z0-9][a-z0-9._-]{0,63}$`. */
internal fun requireCheckId(value: String, field: String) {
    if (!CHECK_ID_REGEX.matches(value)) throw BadRequestException("$field must match ^[a-z0-9][a-z0-9._-]{0,63}\$")
}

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
    requireNoBidiControl(name, "name")
    if (name.length !in 1..MAX_RULE_NAME_LENGTH) throw BadRequestException("name must be 1-$MAX_RULE_NAME_LENGTH characters")
    if (!STATUS_REGEX.matches(push.status)) throw BadRequestException("status must match ^[A-Z][A-Z0-9_]{0,31}\$")
    if (push.deleted && push.status != WITHDRAWN_STATUS) {
        throw BadRequestException("deleted may only be true with status $WITHDRAWN_STATUS")
    }
    requireRuleUrl(push.url)
    requireNoBidiControl(push.url, "url")
    push.supersededBy?.let {
        requireRuleKey(it, "supersededBy")
        if (it == push.key) throw BadRequestException("supersededBy must not name the rule itself")
    }
    if (push.scope.query.isBlank() || push.scope.query.length > MAX_QUERY_LENGTH) {
        throw BadRequestException("scope.query must be 1-$MAX_QUERY_LENGTH characters")
    }
    // T-CR-14: an ACTIVE rule's query carries none of these characters RAW (an escape inside a string literal stays legal). A closing
    // push is not judged, so a rule can always be closed, and a stored rule is never re-judged (the reconciler does not come through here).
    if (push.status == ACTIVE_STATUS) requireNoBidiControl(push.scope.query, "scope.query")
    return push.copy(
        name = name,
        enforcement = sanitizeEnforcement(push.enforcement),
        overrides = sanitizeOverrides(push.overrides),
    )
}

/** A rule's free text (name, url, every instructions block) refuses the bidirectional controls an attestation's note does. */
private fun requireNoBidiControl(text: String, field: String) {
    if (hasBidiControl(text)) throw BadRequestException("$field must not contain bidirectional control characters")
}

private fun requireRuleUrl(url: String) = requireWebUrl(url, "url", RULE_URL_SCHEMES, MAX_RULE_URL_LENGTH, shownSchemes = "http(s)")

private const val MAX_PORT = 65_535

/**
 * The one web-URL check of the package: an absolute URL of one of [schemes] with a host, no userinfo (an empty one included) and at most
 * [maxLength] characters (with [asciiOnly], also a port within 0-65535); any miss is a `400` naming [field]. The length is checked BEFORE
 * the URI is parsed, so an oversized value never reaches the parser. With [asciiOnly] every character must be ASCII (an evidence link: no
 * bidirectional or invisible characters can hide in it, and an internationalised host must be written in punycode). The rule's `url`
 * accepts `http` and `https` (2048 characters), an attestation's evidence link `https` only (2000, ASCII). [shownSchemes] is how the
 * message names them. The URL is only ever stored and rendered, never fetched (`.claude/docs/security.md`).
 */
internal fun requireWebUrl(
    url: String,
    field: String,
    schemes: Set<String>,
    maxLength: Int,
    shownSchemes: String,
    asciiOnly: Boolean = false,
) {
    val refusal = {
        val ascii = if (asciiOnly) " ASCII" else ""
        val punycode = if (asciiOnly) " (write an internationalised host in punycode)" else ""
        BadRequestException(
            "$field must be an absolute $shownSchemes URL of at most $maxLength$ascii characters without credentials$punycode",
        )
    }
    if (url.length > maxLength || (asciiOnly && !url.all { it.code in 0x21..0x7E })) throw refusal()
    val uri = try {
        URI(url)
    } catch (_: URISyntaxException) {
        throw BadRequestException("$field must be an absolute $shownSchemes URL")
    }
    // The port bound is the evidence link's alone (with asciiOnly): the rule `url` keeps the frozen conformance/v1 behaviour unchanged.
    val valid = uri.isAbsolute && uri.scheme.lowercase() in schemes && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
        (!asciiOnly || uri.port <= MAX_PORT)
    if (!valid) throw refusal()
}

private fun sanitizeEnforcement(enforcement: ConformanceEnforcement): ConformanceEnforcement {
    val (automated, manual) = sanitizeModeBody(enforcement.mode, enforcement.automated, enforcement.manual, "enforcement")
    val complyBy = enforcement.complyBy?.also { requireStrictDate(it, "enforcement.complyBy") }
    return enforcement.copy(automated = automated, manual = manual, complyBy = complyBy)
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
        requireCheckId(automated.checkId, "$field.automated.checkId")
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
        requireNoBidiControl(instructions, "$field.manual.instructions")
        if (instructions.length > MAX_INSTRUCTIONS_LENGTH) {
            throw BadRequestException("$field.manual.instructions must be at most $MAX_INSTRUCTIONS_LENGTH characters")
        }
        null to manual.copy(instructions = instructions)
    }
}

/** `YYYY-MM-DD` exactly, and a real calendar date (`2027-02-30` is refused); [field] names it in the `400`. */
internal fun requireStrictDate(value: String, field: String) {
    val valid = DATE_SHAPE.matches(value) && try {
        LocalDate.parse(value)
        true
    } catch (_: DateTimeParseException) {
        false
    }
    if (!valid) throw BadRequestException("$field must be a YYYY-MM-DD date")
}

private fun sanitizeOverrides(overrides: List<ConformanceOverride>): List<ConformanceOverride> {
    if (overrides.size > MAX_OVERRIDES) throw BadRequestException("overrides must carry at most $MAX_OVERRIDES entries")
    // "No entity twice" is NOT judged here: entities are matched by PostgreSQL's lower() (findByIdentity), and Kotlin's lowercase()
    // disagrees with it for non-ASCII, so `ConformanceService.pushRule` judges it through `requireDistinctEntities` before the lock.
    return overrides.mapIndexed { index, override ->
        val field = "overrides[$index]"
        requireIdentifierGrammar(override.entity.blueprint, "$field.entity.blueprint")
        requireEntityIdentifier(override.entity.identifier, "$field.entity.identifier")
        val (automated, manual) = sanitizeModeBody(override.mode, override.automated, override.manual, field)
        override.copy(automated = automated, manual = manual)
    }
}

private const val RAW_BIDI_MESSAGE =
    "A scope query must not contain a raw bidirectional control character; write it as an escape inside a string literal."

/**
 * T-CR-14, the preview's side: the ONE `SYNTAX` diagnostic of a [query] that carries a raw bidirectional control or line/paragraph
 * separator character (the push's set, `hasBidiControl`), positioned at the FIRST such character in the query lexer's own convention
 * (1-based; only `\n` advances the line, every other character, U+2028 and U+2029 included, advances the column; the end is exclusive).
 * The message never repeats the character. Null when the query has none. Judged for the scope path only: a person's entity query, a saved
 * query, GraphQL and MCP keep accepting what they accept.
 */
internal fun rawBidiControlDiagnostic(query: String): QueryDiagnostic? {
    var line = 1
    var column = 1
    for (c in query) {
        if (c.isBidiControlOrSeparator()) {
            return QueryDiagnostic(QueryDiagnosticCodes.SYNTAX, RAW_BIDI_MESSAGE, line, column, line, column + 1)
        }
        if (c == '\n') {
            line++
            column = 1
        } else {
            column++
        }
    }
    return null
}

/** The preview body's only bound: `sampleSize` 0..50. The query text is judged by the query validator (its diagnostics are a `200`). */
internal fun requirePreviewRequest(request: ScopePreviewRequest) {
    if (request.sampleSize !in 0..MAX_PREVIEW_SAMPLE_SIZE) {
        throw BadRequestException("sampleSize must be 0-$MAX_PREVIEW_SAMPLE_SIZE")
    }
}
