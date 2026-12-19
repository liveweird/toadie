package ch.nokillswit.entities

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.authz.requireAdmin
import ch.nokillswit.infra.paging.repeatedValues
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.post
import io.ktor.server.resources.put
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

/** 2.72.0 (V65): the global review thresholds — readable by everyone, changed by an ADMIN. */
@Serializable
@Resource("/api/v1/entity-review-policy")
class EntityReviewPolicyRoute

/**
 * The review surface of 2.72.0 (`.claude/docs/persistence.md` "V65: entity review"): the thresholds (`GET`/`PUT
 * /api/v1/entity-review-policy`), the due/overdue id overlay (`GET /api/v1/entities/review-status`) and "mark as reviewed"
 * (`POST /api/v1/entities/{id}/review`). The resources of the last two sit with their siblings in `EntityRoutes.kt`.
 */
fun Application.configureEntityReviewRoutes() {
    val policyService = attributes[EntityReviewPolicyServiceKey]
    val entityService = attributes[EntityServiceKey]

    routing {
        authenticate {
            // Any authenticated user reads the thresholds (the UI explains why an entity is due), a pure read, never audited.
            get<EntityReviewPolicyRoute> {
                call.caller()
                call.respond(HttpStatusCode.OK, policyService.get())
            }
            // ADMIN only, the guard FIRST (403 before 400). Both thresholds, replaced as one: 1 <= should < must <= 3650.
            put<EntityReviewPolicyRoute> {
                val caller = call.caller()
                requireAdmin(caller)
                val request = call.receive<EntityReviewPolicyRequest>()
                validateEntityReviewPolicy(request)
                val before = policyService.update(request, caller.userId)
                audit(
                    "entity_review_policy.updated",
                    "byUserId" to caller.userId.toLong(),
                    "shouldReviewAfterDays" to request.shouldReviewAfterDays,
                    "mustReviewAfterDays" to request.mustReviewAfterDays,
                    "previousShouldReviewAfterDays" to before.shouldReviewAfterDays,
                    "previousMustReviewAfterDays" to before.mustReviewAfterDays,
                )
                call.respond(HttpStatusCode.NoContent)
            }
            // The ids of the active entities that are due and overdue now: identity only, one snapshot, never audited.
            get<EntitiesRoute.ReviewStatus> {
                call.caller()
                call.respond(HttpStatusCode.OK, entityService.reviewStatusOverlay(policyService.get(), System.currentTimeMillis()))
            }
            // Any authenticated user (the shared-workspace rule). Order: 401, 404 (no such active entity), 409 (the entity moved
            // past `expectedUpdatedAt`), and a body that cannot be decoded is the plain 400 before any of them reads the row.
            post<EntitiesRoute.Id.Review> { route ->
                val caller = call.caller()
                val request = call.receive<EntityReviewMarkRequest>()
                val result = entityService.markReviewed(route.parent.id, caller.userId, request.expectedUpdatedAt)
                result.affected.orNotFound("Entity")
                auditReviewedEntity(caller.userId, route.parent.id, result)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

/**
 * The list's `reviewStatus` filter (repeatable `CURRENT`, `DUE`, `OVERDUE`, any-of), resolved against the thresholds in force NOW into
 * one [ReviewScope]; null when the parameter is absent. An unknown value is a plain 400, decided before the policy is read.
 */
internal suspend fun ApplicationCall.reviewScope(policyService: EntityReviewPolicyService): ReviewScope? {
    val raw = request.queryParameters.repeatedValues("reviewStatus")
    if (raw.isEmpty()) return null
    val statuses = raw.map { value ->
        ReviewStatus.entries.firstOrNull { it.name == value }
            ?: throw BadRequestException("reviewStatus must be one of ${ReviewStatus.entries.joinToString()}")
    }.toSet()
    // Every status is no filter: the graph then keeps its cached body instead of paying for a read that narrows nothing.
    if (statuses.size == ReviewStatus.entries.size) return null
    return policyService.get().scope(statuses, System.currentTimeMillis())
}
