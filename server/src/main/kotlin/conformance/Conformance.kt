package ch.nokillswit.conformance

import ch.nokillswit.entities.EntityServiceKey
import ch.nokillswit.entityquery.MAX_QUERY_CONFORMANCE_RECORDS
import ch.nokillswit.infra.db.DatabaseKey
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.log
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

private const val SHUTDOWN_JOIN_TIMEOUT_MS = 2_000L

/** Published once the reconciler runs: `ConformanceLifecycleTest`'s "started" seam and the handle route tests request cycles through. */
val ConformanceReconcilerKey = AttributeKey<ConformanceReconciler>("ConformanceReconciler")

/**
 * Test seam (`ConformanceLifecycleTest`): put on `Application.attributes` from a test's `application {}` block — which runs after the
 * yaml modules and before [ApplicationStarted], where the reconciler reads it — to replace the clock, the interval, the first-cycle
 * delay or the retry backoff base of the reconciler `configureConformance` starts. Every field defaults to the real thing (the
 * `TelemetryOverrides` idiom).
 */
class ConformanceOverrides(
    val clock: () -> Long = System::currentTimeMillis,
    val intervalMillis: Long? = null,
    val firstCycleDelayMillis: Long = DEFAULT_FIRST_CYCLE_DELAY_MILLIS,
    val retryBaseMillis: Long = DEFAULT_RETRY_BASE_MILLIS,
    /** The total waiver-text cap (`replaceWaivers`); null = the real 64 MiB. Lets a test reach the typed 400 over HTTP. */
    val maxWaiverBytes: Long? = null,
    /** The `$rules`/`$violations` record cap (`ConformanceQueryFacts`); null = the real [MAX_QUERY_CONFORMANCE_RECORDS]. */
    val maxQueryRecords: Int? = null,
    /** The least gap between a cycle's end and an entity-write-woken cycle; null = the real [DEFAULT_WAKE_SPACING_MILLIS]. */
    val wakeSpacingMillis: Long? = null,
)

val ConformanceOverridesKey = AttributeKey<ConformanceOverrides>("ConformanceOverrides")

/**
 * The ONE clock of the conformance feature: the service the routes read through and the reconciler both use it, so a test that moves
 * [ConformanceOverrides.clock] moves every date (`today`, `entered_at`, `checkedAt`). Resolves the override on EVERY call, not once:
 * the service is built by the yaml modules, before a test's `application {}` block puts the overrides.
 */
fun Application.conformanceClock(): () -> Long = { (attributes.getOrNull(ConformanceOverridesKey)?.clock ?: System::currentTimeMillis)() }

/** The waiver-text cap the service enforces, resolved on every push like [conformanceClock] (built before a test's overrides). */
fun Application.conformanceWaiverByteCap(): () -> Long =
    { attributes.getOrNull(ConformanceOverridesKey)?.maxWaiverBytes ?: MAX_WAIVER_BYTES }

/** The record cap of the `$rules`/`$violations` metas, resolved on every read like [conformanceClock] (built before a test's overrides). */
fun Application.conformanceQueryRecordCap(): () -> Int =
    { attributes.getOrNull(ConformanceOverridesKey)?.maxQueryRecords ?: MAX_QUERY_CONFORMANCE_RECORDS }

/**
 * The ADR-conformance module (`.claude/docs/conformance.md`). `conformance.*` is validated on every
 * boot, enabled or not, and the validated [ConformanceConfig] is published for the integration module
 * (`integration/ConformanceIntegration.kt` registers its routes only when `enabled`). Registered right
 * after `configureTelemetry` (`application.yaml`), before the integration module that reads the key.
 *
 * With `conformance.enabled` the reconciler starts on [ApplicationStarted] — when a test's overrides are visible and the database and
 * entity service are published — in its own `SupervisorJob` scope (the telemetry sampler's idiom) and is cancelled on
 * [ApplicationStopping], before the connection pool is disposed (`infra/db/Database.kt`); the bounded join lets an in-flight
 * membership write release its pooled connection first.
 */
fun Application.configureConformance() {
    val config = readConformanceConfig(environment.config)
    attributes.put(ConformanceConfigKey, config)
    val integrationEnabled = environment.config.propertyOrNull("integration.enabled")?.getString()?.toBoolean() == true
    if (config.enabled && !integrationEnabled) {
        // The routes live in the integration module: a deployment that sets one flag and forgets the other should see why they 404.
        log.warn("Conformance is enabled but the integration API is not (integration.enabled=false): the conformance routes are inactive")
    }
    if (!config.enabled) return

    monitor.subscribe(ApplicationStarted) { app ->
        val overrides = app.attributes.getOrNull(ConformanceOverridesKey) ?: ConformanceOverrides()
        val reconciler = ConformanceReconciler(
            database = app.attributes[DatabaseKey],
            entities = app.attributes[EntityServiceKey],
            maxScope = config.maxScope,
            clock = overrides.clock,
            intervalMillis = overrides.intervalMillis ?: (config.reconcileIntervalSeconds * 1000L),
            firstCycleDelayMillis = overrides.firstCycleDelayMillis,
            retryBaseMillis = overrides.retryBaseMillis,
            repositoryProperty = config.repositoryProperty,
            wakeSpacingMillis = overrides.wakeSpacingMillis ?: DEFAULT_WAKE_SPACING_MILLIS,
            // From the CONFIGURED interval, never a test's shortened one: a tiny override would cut every cycle after its first rule.
            cycleBudgetMillis = cycleBudgetFor(config.reconcileIntervalSeconds * 1000L),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        reconciler.start(scope)
        app.attributes.put(ConformanceReconcilerKey, reconciler)
        app.monitor.subscribe(ApplicationStopping) {
            val rootJob = scope.coroutineContext[Job]
            scope.cancel()
            if (rootJob != null) runBlocking { withTimeoutOrNull(SHUTDOWN_JOIN_TIMEOUT_MS) { rootJob.join() } }
        }
    }
}
