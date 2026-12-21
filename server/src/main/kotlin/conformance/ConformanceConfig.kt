package ch.nokillswit.conformance

import ch.nokillswit.plugins.boundedIntProperty
import io.ktor.server.config.ApplicationConfig
import io.ktor.util.AttributeKey

/** `conformance.reconcileIntervalSeconds` bounds (one minute .. one day). */
internal const val MIN_RECONCILE_INTERVAL_SECONDS = 60
internal const val MAX_RECONCILE_INTERVAL_SECONDS = 86_400

/** `conformance.maxRules` bounds: the most rule rows the mirror may hold (a push of a NEW key beyond it is a 400). */
internal const val MIN_MAX_RULES = 1
internal const val MAX_MAX_RULES = 10_000

/** `conformance.maxScope` bounds: the most entities one rule's scope may hold before it is `SCOPE_TOO_LARGE`. */
internal const val MIN_MAX_SCOPE = 1
internal const val MAX_MAX_SCOPE = 10_000

/** `conformance.attestationsPerMinute` bounds: the per-user ceiling on `POST …/attestations` (a token bucket, 429 beyond it). */
internal const val MIN_ATTESTATIONS_PER_MINUTE = 1
internal const val MAX_ATTESTATIONS_PER_MINUTE = 600

/** `conformance.resultRowsPerMinute` bounds: the result rows ONE `report` key may submit a minute (a batch carries up to 200). */
internal const val MIN_RESULT_ROWS_PER_MINUTE = 200
internal const val MAX_RESULT_ROWS_PER_MINUTE = 24_000

/** `conformance.resultRowsPerDay` bounds: the result rows ONE `report` key may submit per 24 hours (never below the per-minute value). */
internal const val MIN_RESULT_ROWS_PER_DAY = 1_000
internal const val MAX_RESULT_ROWS_PER_DAY = 1_000_000

/**
 * `conformance.resultsKept` bounds: how many of the newest results of ONE record and ONE source stay (2.88.0). A trim also keeps the
 * newest row of every `(check id, verdict, reporter)` group, so a record may hold more than this many.
 */
internal const val DEFAULT_RESULTS_KEPT = 50
internal const val MIN_RESULTS_KEPT = 10
internal const val MAX_RESULTS_KEPT = 1_000

/** The entity property read as an entity's repository address unless `conformance.repositoryProperty` names another. */
internal const val DEFAULT_REPOSITORY_PROPERTY = "repository"

/** A property id the SQL projection accepts: the `jsonTextAt` path-segment guard (letters, digits and `_`), 1..100 long. */
private val REPOSITORY_PROPERTY_PATTERN = Regex("[A-Za-z0-9_]{1,100}")

/**
 * The `conformance.*` block (`application.yaml`, `.claude/docs/conformance.md` "Configuration"). Read
 * and validated on EVERY boot in every mode — a malformed value refuses startup naming its key even
 * while `enabled` is false, the `telemetry.*` and `postgres.pool.*` idiom.
 */
data class ConformanceConfig(
    val enabled: Boolean,
    /** How often the reconciler re-evaluates every active rule's scope (60..86400). */
    val reconcileIntervalSeconds: Int,
    /** The most entities one rule's scope may hold (1..10000); more is `SCOPE_TOO_LARGE`, membership unchanged. */
    val maxScope: Int,
    /** The most rule rows the mirror holds (1..10000, default 1000). */
    val maxRules: Int,
    /** The most attestations ONE user may write per minute (1..600, default 30); the history read is never limited. */
    val attestationsPerMinute: Int,
    /** The blueprint string property (`[A-Za-z0-9_]{1,100}`, default `repository`) whose value is an entity's repository address. */
    val repositoryProperty: String,
    /** The most result rows ONE `report` key may submit per minute (200..24000, default 1200); a batch over the rest is a `429`. */
    val resultRowsPerMinute: Int,
    /** The most result rows ONE `report` key may submit in 24 hours (1000..1000000, default 20000, at least the per-minute value). */
    val resultRowsPerDay: Int,
    /** How many of the newest results of ONE record and ONE source stay (10..1000, default 50); see [DEFAULT_RESULTS_KEPT]. */
    val resultsKept: Int,
)

/** Published by `configureConformance` so the integration module reads the one validated flag, not the raw string. */
val ConformanceConfigKey = AttributeKey<ConformanceConfig>("ConformanceConfig")

fun readConformanceConfig(config: ApplicationConfig): ConformanceConfig {
    val enabledKey = "conformance.enabled"
    val rawEnabled = config.property(enabledKey).getString()
    // true/false in any letter case (an operator's CONFORMANCE_ENABLED=True); anything else refuses boot.
    val enabled = rawEnabled.lowercase().toBooleanStrictOrNull()
    require(enabled != null) { "$enabledKey must be true or false (was \"$rawEnabled\")" }
    val resultRowsPerMinute = boundedIntProperty(
        config, "conformance.resultRowsPerMinute", min = MIN_RESULT_ROWS_PER_MINUTE, max = MAX_RESULT_ROWS_PER_MINUTE,
    )
    val resultRowsPerDay = boundedIntProperty(
        config, "conformance.resultRowsPerDay", min = MIN_RESULT_ROWS_PER_DAY, max = MAX_RESULT_ROWS_PER_DAY,
    )
    // A day cap below the minute cap would make the minute budget unreachable: refuse the boot naming both keys.
    require(resultRowsPerDay >= resultRowsPerMinute) {
        "conformance.resultRowsPerDay ($resultRowsPerDay) must not be below conformance.resultRowsPerMinute ($resultRowsPerMinute)"
    }
    return ConformanceConfig(
        enabled = enabled,
        reconcileIntervalSeconds = boundedIntProperty(
            config, "conformance.reconcileIntervalSeconds", min = MIN_RECONCILE_INTERVAL_SECONDS, max = MAX_RECONCILE_INTERVAL_SECONDS,
        ),
        maxScope = boundedIntProperty(config, "conformance.maxScope", min = MIN_MAX_SCOPE, max = MAX_MAX_SCOPE),
        maxRules = boundedIntProperty(config, "conformance.maxRules", min = MIN_MAX_RULES, max = MAX_MAX_RULES),
        attestationsPerMinute = boundedIntProperty(
            config, "conformance.attestationsPerMinute", min = MIN_ATTESTATIONS_PER_MINUTE, max = MAX_ATTESTATIONS_PER_MINUTE,
        ),
        repositoryProperty = repositoryProperty(config),
        resultRowsPerMinute = resultRowsPerMinute,
        resultRowsPerDay = resultRowsPerDay,
        resultsKept = boundedIntProperty(config, "conformance.resultsKept", min = MIN_RESULTS_KEPT, max = MAX_RESULTS_KEPT),
    )
}

private fun repositoryProperty(config: ApplicationConfig): String {
    val key = "conformance.repositoryProperty"
    val value = config.property(key).getString()
    require(REPOSITORY_PROPERTY_PATTERN.matches(value)) { "$key must match [A-Za-z0-9_]{1,100} (was \"$value\")" }
    return value
}
