package ch.nokillswit.auth

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.authz.UnauthorizedException
import ch.nokillswit.conformance.ConformanceConfigKey
import ch.nokillswit.infra.mail.mailAppUrl
import ch.nokillswit.infra.mail.mailer
import ch.nokillswit.infra.validation.intProperty
import ch.nokillswit.infra.validation.intPropertyOrNull
import ch.nokillswit.infra.validation.longProperty
import ch.nokillswit.infra.validation.wholeInt
import ch.nokillswit.plugins.JwtConfig
import ch.nokillswit.plugins.JwtConfigKey
import ch.nokillswit.plugins.normalizedPath
import ch.nokillswit.users.Feature
import ch.nokillswit.users.MAX_EMAIL_LENGTH
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserServiceKey
import ch.nokillswit.users.canonicalEmail
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.exceptions.JWTVerificationException
import java.util.UUID
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.CannotTransformContentToTypeException
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds

private const val LOGIN_RATE_LIMIT = "login"
private const val REFRESH_RATE_LIMIT = "refresh"
private const val MFA_RATE_LIMIT = "mfa"
internal const val SSO_RATE_LIMIT = "sso"
internal const val INTEGRATION_RATE_LIMIT = "integration"
internal const val TELEMETRY_RATE_LIMIT = "telemetry"
internal const val CONFORMANCE_ATTEST_RATE_LIMIT = "conformance-attest"

private const val DEFAULT_REFRESH_LIMIT_PER_MINUTE = 30
private const val TELEMETRY_REQUESTS_PER_MINUTE = 30
private const val SSO_PRODUCTION_REQUESTS_PER_MINUTE = 30

@Serializable
data class LoginRequest(val email: String, val password: String)

/**
 * The MFA branch of POST /api/v1/login: credentials verified, second factor pending — no
 * tokens yet. The client sends the emailed 6-digit code with [challengeId] to
 * POST /api/v1/login/mfa to obtain the ordinary [LoginResponse].
 */
@Serializable
data class MfaChallengeResponse(
    // Literal discriminator against LoginResponse in the login 200 oneOf; @EncodeDefault
    // keeps the defaulted value on the wire.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault
    val mfaRequired: Boolean = true,
    val challengeId: String,
    /** Epoch millis when the challenge (and its code) expires. */
    val expiresAt: Long,
)

@Serializable
data class MfaVerifyRequest(val challengeId: String, val code: String)

@Serializable
data class RefreshRequest(val refreshToken: String)

@Serializable
data class LogoutRequest(val refreshToken: String? = null)

/**
 * The `200` body of `POST /logout` for an SSO session whose provider advertises an end-session endpoint: the location the
 * SPA navigates to so the provider's own session ends too. Carries the ID token as `id_token_hint` — never log or audit it.
 */
@Serializable
class LogoutResponse(val endSessionUrl: String) {
    // A plain class, not a data class: the generated toString would print the URL, which embeds the ID token.
    override fun toString(): String = "LogoutResponse"
}

@Serializable
data class LoginResponse(
    val token: String,
    val expiresAt: Long,
    val refreshToken: String,
    val refreshExpiresAt: Long,
    val userId: UInt,
    /** Additional roles of the authenticated user — empty for a regular user. */
    val roles: List<UserRole>,
    /** Per-user feature flags (V12) — the admin-disabled set; empty = full access. */
    val disabledFeatures: List<Feature>,
    /** The user's stored language (V18) — the SPA applies it to the UI on login/refresh. */
    val language: String,
    /** False for a passwordless (SSO-only, V48) account — the SPA hides password-change affordances. */
    val hasPassword: Boolean,
)

private const val LOGIN_PATH = "/api/v1/login"
private const val MFA_PATH = "$LOGIN_PATH/mfa"
private const val REFRESH_PATH = "/api/v1/refresh"

/** The routes that answer with session tokens, or with the challenge that leads to them. */
private val TOKEN_ANSWER_PATHS = setOf(LOGIN_PATH, MFA_PATH, REFRESH_PATH)

// The refresh rejection detail per audited reason — data beside the handler, not control flow
// in it. Every reason has its explicit entry; the handler's fallback is generic, so a typo in
// a reason string can never masquerade as a specific message.
private val REFRESH_REJECT_MESSAGES = mapOf(
    "invalid_or_expired" to "Invalid or expired refresh token",
    "wrong_token_type" to "Not a refresh token",
    "revoked" to "Refresh token revoked",
    "malformed" to "Malformed refresh token",
    "user_gone" to "User no longer exists",
)

internal suspend fun JwtConfig.authResponse(
    userId: UInt,
    user: User,
    sessions: AuthSessionService,
    existingSessionId: String? = null,
    /** The SSO sign-in's raw ID token, stored with a NEW session only (a refresh keeps the row, hence the token). */
    idToken: String? = null,
): LoginResponse {
    val roles = user.additionalRoles
    val sessionId = existingSessionId ?: UUID.randomUUID().toString()
    val access = issueAccessToken(userId, user.email, roles, user.disabledFeatures, sessionId)
    val refresh = issueRefreshToken(userId, user.email, roles, user.disabledFeatures, sessionId)
    val expiresAt = maxOf(access.expiresAt, refresh.expiresAt)
    val active = if (existingSessionId == null) {
        sessions.create(sessionId, userId, user.authVersion, expiresAt, idToken)
    } else {
        sessions.renew(sessionId, userId, user.authVersion, expiresAt)
    }
    if (!active) {
        audit("session.rejected", "userId" to userId.toLong())
        throw UnauthorizedException("Session expired or revoked — sign in again")
    }
    return LoginResponse(
        token = access.token,
        expiresAt = access.expiresAt,
        refreshToken = refresh.token,
        refreshExpiresAt = refresh.expiresAt,
        userId = userId,
        roles = roles.sortedBy { it.name },
        disabledFeatures = user.disabledFeatures.sortedBy { it.name },
        // Not a JWT claim: the SPA reads it from this response, and emails read it fresh
        // at send time — nothing needs it inside the token.
        language = user.language,
        hasPassword = user.hasPassword,
    )
}

fun Application.configureAuthRoutes() {
    val jwtConfig = attributes[JwtConfigKey]
    val userService = attributes[UserServiceKey]
    val blocklist = attributes[TokenBlocklistServiceKey]
    val sessions = attributes[AuthSessionServiceKey]

    // Per-account lockout, complementing the per-IP RateLimit below (which rotating hosts
    // sidestep): N consecutive failures for one email → locked for the configured window.
    val loginThrottle = LoginThrottle(
        threshold = environment.config.intProperty("security.lockout.threshold"),
        lockoutMillis = environment.config.longProperty("security.lockout.durationSeconds") * 1000,
    )

    val mailer = mailer()
    val mailAppUrl = mailAppUrl()

    // Email MFA: pending challenges for MFA-enabled accounts mid-login. In-memory,
    // per-instance, like the throttles above. The issuance worker itself lives beside the
    // email content (auth/MfaEmail.kt — route files stay declarative registrars).
    val mfaTtlSeconds = environment.config.longProperty("security.mfa.codeTtlSeconds")
    val mfaChallenges = MfaChallenges(
        ttlMillis = mfaTtlSeconds * 1000,
        maxAttempts = environment.config.intProperty("security.mfa.maxAttempts"),
    )
    val mfaTtlMinutes = (mfaTtlSeconds + 59) / 60

    // Verifies signature/issuer/audience/expiry of a presented refresh token. Same secret as the
    // access-token verifier in configureSecurity; the `typ` claim is checked separately below.
    val refreshVerifier = JWT.require(Algorithm.HMAC256(jwtConfig.secret))
        .withAudience(jwtConfig.audience)
        .withIssuer(jwtConfig.issuer)
        .build()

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
            requestKey { call ->
                call.principal<JWTPrincipal>()?.payload?.getClaim("userId")?.asLong()?.let { "user:$it" } ?: call.request.origin.remoteHost
            }
        }
        // The conformance attestation write (conformance/ConformanceRoutes.kt), `conformance.attestationsPerMinute` (default 30) PER USER:
        // mounted INSIDE `authenticate`, so the verified principal's userId is the key (the telemetry bucket's rule). It lives here because
        // Ktor allows the RateLimit plugin to be installed only once, so the conformance routes module runs AFTER this one.
        register(RateLimitName(CONFORMANCE_ATTEST_RATE_LIMIT)) {
            rateLimiter(limit = attestationLimit, refillPeriod = 60.seconds)
            requestKey { call ->
                call.principal<JWTPrincipal>()?.payload?.getClaim("userId")?.asLong()?.let { "user:$it" } ?: call.request.origin.remoteHost
            }
        }
    }

    // Setup also covers a rate-limit or malformed-body answer before any handler runs (the password-reset idiom): these
    // answers carry session tokens or a challenge id, so nothing on the way may keep a copy.
    intercept(ApplicationCallPipeline.Setup) {
        if (call.request.normalizedPath() in TOKEN_ANSWER_PATHS) call.response.header("Cache-Control", "no-store")
    }

    routing {
        rateLimit(RateLimitName(LOGIN_RATE_LIMIT)) {
            post(LOGIN_PATH) {
                val req = call.receive<LoginRequest>()
                // No stored account can exceed this length, so an over-long email is rejected
                // up front — before the lockout/throttle machinery ever sees it — with a plain
                // 400, never a uniform 401 (there is nothing to enumerate here).
                if (req.email.length > MAX_EMAIL_LENGTH) {
                    throw BadRequestException("email must be at most $MAX_EMAIL_LENGTH characters")
                }
                // Canonical identity: accounts are stored under the folded email, so the login
                // lookup folds the same way — a padded or case-variant submission matches its
                // account (and keeps sharing one lockout bucket).
                val email = canonicalEmail(req.email)
                if (loginThrottle.isLocked(email)) {
                    audit("login.rejected_locked", "email" to email)
                    // Thrown (not respondProblem) so StatusPages marks the call handled and its
                    // generic 429 status handler cannot replace this specific detail.
                    throw TooManyRequestsException(
                        "Too many failed login attempts for this account — try again later",
                    )
                }
                val record = userService.findWithIdByEmail(email)
                // The unknown-email branch pays a full (discarded) bcrypt verify so its latency
                // matches the wrong-password branch — without it the fast 401 is a timing oracle
                // for account enumeration (the reset path equalizes the same way, via async work).
                val credentialsValid =
                    if (record == null) {
                        verifyPassword(req.password, TIMING_EQUALIZER_HASH)
                        false
                    } else {
                        // A passwordless account (V48) pays the same bcrypt round and fails inside.
                        verifyPassword(req.password, record.second.passwordHash)
                    }
                if (record == null || !credentialsValid) {
                    val tripped = loginThrottle.recordFailure(email)
                    audit(
                        "login.failure",
                        "email" to email,
                        "reason" to when {
                            record == null -> "unknown_email"
                            !record.second.hasPassword -> "no_password"
                            else -> "wrong_password"
                        },
                    )
                    if (tripped) audit("login.lockout", "email" to email)
                    throw UnauthorizedException("Unknown email or wrong password")
                }
                val (userId, user) = record
                loginThrottle.recordSuccess(email)
                // Email MFA (opt-in via the MFA feature flag, read straight off the DB record —
                // no JWT exists yet): correct credentials answer with a challenge, not tokens.
                if (Feature.MFA !in user.disabledFeatures) {
                    issueMfaChallenge(call, mfaChallenges, mailer, mfaTtlMinutes, userId, user)
                    return@post
                }
                val response = jwtConfig.authResponse(userId, user, sessions)
                audit("login.success", "email" to user.email, "userId" to userId.toLong())
                call.respond(HttpStatusCode.OK, response)
            }
        }
        rateLimit(RateLimitName(MFA_RATE_LIMIT)) {
            // Second login step for MFA-enabled accounts: exchange the challenge id + the
            // emailed code for the ordinary token pair. Not behind `authenticate` — there is
            // no token yet.
            post(MFA_PATH) {
                val req = call.receive<MfaVerifyRequest>()
                // Nothing this endpoint issued is longer, so an over-long value is a plain 400 before it reaches the
                // challenge store's lock (the formats are public — there is nothing to enumerate).
                if (req.challengeId.length > MAX_MFA_CHALLENGE_ID_LENGTH) {
                    throw BadRequestException("challengeId must be at most $MAX_MFA_CHALLENGE_ID_LENGTH characters")
                }
                if (req.code.length > MAX_MFA_CODE_LENGTH) {
                    throw BadRequestException("code must be at most $MAX_MFA_CODE_LENGTH characters")
                }
                when (val outcome = mfaChallenges.verify(req.challengeId, req.code)) {
                    is MfaChallenges.Outcome.Failure -> {
                        audit("login.mfa_failure", "reason" to outcome.reason)
                        // Uniform for every failure mode — a guesser learns nothing about
                        // whether the challenge exists, expired, or the code was wrong.
                        throw UnauthorizedException("Invalid or expired sign-in code")
                    }
                    is MfaChallenges.Outcome.Success -> {
                        val userId = outcome.userId
                        // One read (the /refresh precedent): the user must still exist and be
                        // active, and the pair is minted from their current roles/flags.
                        val user = userService.read(userId)
                        if (user == null || user.authVersion != outcome.authVersion) {
                            audit("login.mfa_failure", "reason" to "credentials_changed_or_user_gone", "userId" to userId.toLong())
                            throw UnauthorizedException("Invalid or expired sign-in code")
                        }
                        val response = jwtConfig.authResponse(userId, user, sessions)
                        audit("login.mfa_success", "email" to user.email, "userId" to userId.toLong())
                        call.respond(HttpStatusCode.OK, response)
                    }
                }
            }
        }
        rateLimit(RateLimitName(REFRESH_RATE_LIMIT)) {
            // Not behind `authenticate`: the access token may already be expired here. Pure-sliding —
            // a fresh pair stays in the same server-side family; logout revokes ALL its pairs.
            post(REFRESH_PATH) {
                val req = call.receive<RefreshRequest>()
                fun reject(reason: String, userId: Long? = null): Nothing {
                    audit("refresh.rejected", "reason" to reason, "userId" to userId)
                    throw UnauthorizedException(REFRESH_REJECT_MESSAGES[reason] ?: "Refresh token rejected")
                }

                val decoded = try {
                    refreshVerifier.verify(req.refreshToken)
                } catch (_: JWTVerificationException) {
                    reject("invalid_or_expired")
                }
                if (decoded.getClaim("typ").asString() != TOKEN_TYPE_REFRESH) {
                    reject("wrong_token_type")
                }
                val rawUserId = decoded.getClaim("userId").asLong()
                // A jti-less token could never be blocklisted, so it is malformed by definition
                // (every server-minted token carries one).
                val jti = decoded.id ?: reject("malformed", rawUserId)
                if (blocklist.isRevoked(jti)) {
                    reject("revoked", rawUserId)
                }
                val userId = decoded.sessionUserId() ?: reject("malformed")
                val sessionId = decoded.getClaim("sid").asString() ?: reject("malformed", rawUserId)
                // One read: confirm the user still exists and isn't soft-deleted, and pick up their
                // current role/email so changes take effect on the next refresh.
                val user = userService.read(userId)
                    ?: reject("user_gone", rawUserId)
                // Renewal atomically checks the current account epoch and existing family.
                // Unlike second-precision iat, this also rejects same-instant credential changes.
                call.respond(HttpStatusCode.OK, jwtConfig.authResponse(userId, user, sessions, sessionId))
            }
        }
        authenticate {
            post("/api/v1/logout") {
                val principal = call.principal<JWTPrincipal>()!!
                val userId = principal.payload.sessionUserId()!!
                val sessionId = principal.payload.getClaim("sid").asString()!!
                // Revocation first, then anything that can wait on the provider: the ID token leaves the database with its row.
                val idToken = sessions.revoke(sessionId, userId)
                val jti = principal.payload.id
                val exp = principal.payload.expiresAt?.time ?: System.currentTimeMillis()
                if (jti != null) {
                    blocklist.revoke(jti, exp)
                }
                // The whole family is already revoked, including superseded refresh tokens.
                // Keep optional per-token blocklisting for compatibility and defense in depth.
                // Best-effort by design (logout always revokes and answers 2xx — 200 with the provider's
                // end-session URL for an SSO session, 204 otherwise), but the failures are NARROW
                // and logged — a blanket catch would silently skip revocation on unrelated errors
                // and swallow coroutine cancellation.
                val body = try {
                    call.receive<LogoutRequest?>()
                } catch (cause: BadRequestException) {
                    // ContentNegotiation's malformed-JSON wrap. The cause chain can embed a body
                    // excerpt (kotlinx's decode error message) — log the exception CLASS NAME
                    // only, the login.mfa_send_failed/password_reset.send_failed `errorType` rule
                    // (.claude/docs/observability.md), never the throwable itself.
                    val errorType = cause.cause?.javaClass?.simpleName ?: cause.javaClass.simpleName
                    call.application.log.debug(
                        "Logout body unparsable — skipping refresh-token revocation ({})",
                        errorType,
                    )
                    null
                } catch (cause: CannotTransformContentToTypeException) {
                    // A body-less/Content-Type-less POST never enters ContentNegotiation.
                    call.application.log.debug(
                        "Logout sent no body — skipping refresh-token revocation ({})",
                        cause.javaClass.simpleName,
                    )
                    null
                }
                body?.refreshToken?.let { rt ->
                    val decoded = try {
                        refreshVerifier.verify(rt)
                    } catch (cause: JWTVerificationException) {
                        // auth0's JWTDecodeException message can embed the decoded token segment — the
                        // exception CLASS NAME only, never the throwable (observability.md).
                        call.application.log.debug(
                            "Logout refresh token invalid — nothing to revoke ({})",
                            cause.javaClass.simpleName,
                        )
                        null
                    }
                    // An optional body must never revoke a different login/device/user.
                    decoded?.takeIf {
                        it.sessionUserId() == userId && it.getClaim("sid").asString() == sessionId
                    }?.id?.let { rjti ->
                        blocklist.revoke(rjti, decoded.expiresAt?.time ?: System.currentTimeMillis())
                    }
                }
                // Only a session that held an ID token is an SSO session we can sign out of the provider; `sso` is null = none held.
                // The seam runs under NonCancellable with a short deadline and never throws for a provider problem.
                val signOut = idToken?.let { token ->
                    call.application.attributes.getOrNull(ProviderSignOutKey)?.endSessionUrl(token) ?: ProviderSignOutResult.Unsupported
                }
                audit(
                    "logout",
                    "userId" to principal.payload.getClaim("userId").asLong(),
                    "email" to principal.payload.getClaim("email").asString(),
                    "sso" to signOut?.auditWire,
                )
                if (signOut is ProviderSignOutResult.Redirect) {
                    // The URL embeds the ID token: never cached anywhere.
                    call.response.header("Cache-Control", "no-store")
                    call.respond(HttpStatusCode.OK, LogoutResponse(signOut.url))
                } else {
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }
    }
}

// The per-IP integration limit: a configured number pins it; blank follows the mode.
internal fun integrationRateLimit(configured: String?, developmentMode: Boolean): Int =
    configured?.takeIf { it.isNotBlank() }?.let { wholeInt("security.rateLimit.integrationPerMinute", it) }
        ?: if (developmentMode) 3000 else 300
