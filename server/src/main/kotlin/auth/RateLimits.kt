package ch.nokillswit.auth

import ch.nokillswit.conformance.ConformanceConfigKey
import ch.nokillswit.infra.concurrency.HEAVY_READ_RATE_LIMIT
import ch.nokillswit.infra.validation.intPropertyOrNull
import ch.nokillswit.infra.validation.wholeInt
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitName
import kotlin.time.Duration.Companion.seconds

internal const val LOGIN_RATE_LIMIT = "login"
internal const val REFRESH_RATE_LIMIT = "refresh"
internal const val MFA_RATE_LIMIT = "mfa"
internal const val SSO_RATE_LIMIT = "sso"
internal const val INTEGRATION_RATE_LIMIT = "integration"
internal const val TELEMETRY_RATE_LIMIT = "telemetry"
internal const val CONFORMANCE_ATTEST_RATE_LIMIT = "conformance-attest"

private const val DEFAULT_REFRESH_LIMIT_PER_MINUTE = 30
private const val TELEMETRY_REQUESTS_PER_MINUTE = 30
private const val SSO_PRODUCTION_REQUESTS_PER_MINUTE = 30

/**
 * Every rate bucket of the application: Ktor allows the RateLimit plugin to be installed only once, and a route can mount a bucket
 * only when the plugin is already there, so this module runs before every feature route module (`application.yaml`).
 */
fun Application.configureRateLimits() {
    // Blank follows the mode (see application.yaml): production keeps the 10/min login bucket,
    // development lifts it so a single host driving many logins — the e2e suite — is not
    // throttled. The per-account lockout above is the brute-force defence in both modes.
    val loginLimit = environment.config.intPropertyOrNull("security.rateLimit.loginPerMinute", blankIsAbsent = true)
        ?: if (developmentMode) 1000 else 10

    // The refresh bucket blunts token abuse; blank keeps the default 30/min in both modes
    // (a healthy client refreshes about once per access-token TTL).
    val refreshLimit = environment.config.intPropertyOrNull("security.rateLimit.refreshPerMinute", blankIsAbsent = true)
        ?: DEFAULT_REFRESH_LIMIT_PER_MINUTE

    // The password-reset bucket follows the mode like the login bucket (5/min production,
    // lifted in development — the e2e suite fires several resets from one host in quick
    // succession); PasswordResetRoutes' per-email throttle remains identical in both modes.
    val passwordResetLimit = environment.config.intPropertyOrNull("security.rateLimit.passwordResetPerMinute", blankIsAbsent = true)
        ?: if (developmentMode) 100 else 5

    // The per-IP bucket on /integration/* follows the mode like the login bucket (300/min
    // production, 3000/min development — the e2e GraphQL smoke and the Playwright suite drive
    // from one host); a number pins it. Blank is the default in application.yaml.
    val integrationLimit = integrationRateLimit(
        environment.config.propertyOrNull("security.rateLimit.integrationPerMinute")?.getString(),
        developmentMode,
    )

    // The SSO bucket follows the mode like the login bucket (30/min production; 1000/min development, where the e2e suite
    // drives many sign-ins from one host).
    val ssoLimit = if (developmentMode) 1000 else SSO_PRODUCTION_REQUESTS_PER_MINUTE

    // The conformance attestation bucket's ceiling, validated at boot by `configureConformance` (which runs before this module).
    val attestationLimit = attributes[ConformanceConfigKey].attestationsPerMinute

    val heavyReadLimit = heavyReadRateLimit(
        environment.config.propertyOrNull("security.rateLimit.heavyReadsPerMinute")?.getString(),
        developmentMode,
    )

    // Throttle login to blunt password brute-forcing, and refresh to blunt token abuse: a token
    // bucket per client host.
    install(RateLimit) {
        register(RateLimitName(LOGIN_RATE_LIMIT)) {
            rateLimiter(limit = loginLimit, refillPeriod = 60.seconds)
            requestKey { call -> call.request.origin.remoteHost }
        }
        register(RateLimitName(REFRESH_RATE_LIMIT)) {
            rateLimiter(limit = refreshLimit, refillPeriod = 60.seconds)
            requestKey { call -> call.request.origin.remoteHost }
        }
        register(RateLimitName(PASSWORD_RESET_RATE_LIMIT)) {
            rateLimiter(limit = passwordResetLimit, refillPeriod = 60.seconds)
            requestKey { call -> call.request.origin.remoteHost }
        }
        register(RateLimitName(MFA_RATE_LIMIT)) {
            rateLimiter(limit = 10, refillPeriod = 60.seconds)
            requestKey { call -> call.request.origin.remoteHost }
        }
        register(RateLimitName(PASSWORD_RESET_CONFIRM_RATE_LIMIT)) {
            rateLimiter(limit = 10, refillPeriod = 60.seconds)
            requestKey { call -> call.request.origin.remoteHost }
        }
        // The SSO routes (auth/sso/SsoRoutes.kt, mounted there; the plugin installs only once): 30/min in production, lifted in
        // development like the login bucket. Registered whether or not SSO is enabled — GET /login/options is always mounted on it.
        register(RateLimitName(SSO_RATE_LIMIT)) {
            rateLimiter(limit = ssoLimit, refillPeriod = 60.seconds)
            requestKey { call -> call.request.origin.remoteHost }
        }
        // The integration provider lives here because Ktor allows the RateLimit plugin to be
        // installed only once; it is applied to the /integration/* routes in Integration.kt.
        register(RateLimitName(INTEGRATION_RATE_LIMIT)) {
            rateLimiter(limit = integrationLimit, refillPeriod = 60.seconds)
            requestKey { call -> call.request.origin.remoteHost }
        }
        // The telemetry reads (telemetry/TelemetryRoutes.kt), 30/min PER USER: the routes mount it INSIDE `authenticate`, so the
        // verified principal's userId is the key (never the address: an admin behind a shared proxy keeps their own bucket). The
        // host fallback is unreachable there and only keeps a mis-mounted bucket from throwing.
        register(RateLimitName(TELEMETRY_RATE_LIMIT)) {
            rateLimiter(limit = TELEMETRY_REQUESTS_PER_MINUTE, refillPeriod = 60.seconds)
            requestKey { call -> call.userBucketKey() }
        }
        // The conformance attestation write (conformance/ConformanceRoutes.kt), `conformance.attestationsPerMinute` (default 30) PER USER:
        // mounted INSIDE `authenticate`, so the verified principal's userId is the key (the telemetry bucket's rule). It lives here because
        // Ktor allows the RateLimit plugin to be installed only once.
        register(RateLimitName(CONFORMANCE_ATTEST_RATE_LIMIT)) {
            rateLimiter(limit = attestationLimit, refillPeriod = 60.seconds)
            requestKey { call -> call.userBucketKey() }
        }
        // The whole-workspace reads of both worlds (graph, Errors, exports) PER USER, one bucket for all of them: mounted INSIDE
        // `authenticate` by `infra/concurrency/HeavyReads.kt`. `.claude/docs/security.md` "Per-user bucket on the heavy reads".
        register(RateLimitName(HEAVY_READ_RATE_LIMIT)) {
            rateLimiter(limit = heavyReadLimit, refillPeriod = 60.seconds)
            requestKey { call -> call.userBucketKey() }
        }
    }
}

/**
 * The per-user bucket on the whole-workspace reads (requests a minute): a number pins it, blank FOLLOWS THE MODE. In production 120, far
 * above what clicking through filters reaches; development is lifted, because the e2e suite and the load probe read as one account.
 */
internal fun heavyReadRateLimit(configured: String?, developmentMode: Boolean): Int =
    (configured?.takeIf { it.isNotBlank() }?.let { wholeInt("security.rateLimit.heavyReadsPerMinute", it) }
        ?: if (developmentMode) 100_000 else 120)
        .also { require(it >= 1) { "security.rateLimit.heavyReadsPerMinute must be at least 1" } }

// The verified caller, never the address: a user behind a shared proxy keeps their own allowance. The host fallback is unreachable
// inside `authenticate` and only keeps a mis-mounted bucket from throwing.
private fun ApplicationCall.userBucketKey(): String =
    principal<JWTPrincipal>()?.payload?.getClaim("userId")?.asLong()?.let { "user:$it" } ?: request.origin.remoteHost

// The per-IP integration limit: a configured number pins it; blank follows the mode.
internal fun integrationRateLimit(configured: String?, developmentMode: Boolean): Int =
    configured?.takeIf { it.isNotBlank() }?.let { wholeInt("security.rateLimit.integrationPerMinute", it) }
        ?: if (developmentMode) 3000 else 300
