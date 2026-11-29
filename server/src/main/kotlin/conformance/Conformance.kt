package ch.nokillswit.conformance

import io.ktor.server.application.Application
import io.ktor.server.application.log

/**
 * The ADR-conformance module (`.claude/docs/conformance.md`). `conformance.*` is validated on every
 * boot, enabled or not, and the validated [ConformanceConfig] is published for the integration module
 * (`integration/ConformanceIntegration.kt` registers its routes only when `enabled`). Registered right
 * after `configureTelemetry` (`application.yaml`), before the integration module that reads the key.
 * The reconciler's lifecycle joins this module in a later slice.
 */
fun Application.configureConformance() {
    val config = readConformanceConfig(environment.config)
    attributes.put(ConformanceConfigKey, config)
    val integrationEnabled = environment.config.propertyOrNull("integration.enabled")?.getString()?.toBoolean() == true
    if (config.enabled && !integrationEnabled) {
        // The routes live in the integration module: a deployment that sets one flag and forgets the other should see why they 404.
        log.warn("Conformance is enabled but the integration API is not (integration.enabled=false): the conformance routes are inactive")
    }
}
