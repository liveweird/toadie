package ch.nokillswit.infra.concurrency

import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.routing.Route

/** The per-user bucket of the whole-workspace reads, registered by `auth/RateLimits.kt`. */
internal const val HEAVY_READ_RATE_LIMIT = "heavy-read"

/**
 * Mounts whole-workspace reads (graph, Errors, exports) on their one per-user bucket. Only inside `authenticate`: the key is the
 * verified user. `.claude/docs/security.md` "Per-user bucket on the heavy reads".
 */
internal fun Route.heavyReads(build: Route.() -> Unit) {
    rateLimit(RateLimitName(HEAVY_READ_RATE_LIMIT), build)
}
