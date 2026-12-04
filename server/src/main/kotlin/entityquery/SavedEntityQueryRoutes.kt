package ch.nokillswit.entityquery

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.isAdmin
import ch.nokillswit.authz.requireAdmin
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.*
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.resources.delete
import io.ktor.server.resources.get
import io.ktor.server.resources.href
import io.ktor.server.resources.post
import io.ktor.server.resources.put
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/entity-queries")
class EntityQueriesRoute {
    @Serializable
    @Resource("{id}")
    class Id(val parent: EntityQueriesRoute = EntityQueriesRoute(), val id: UInt) {
        /** `PUT …/{id}/check`: the ADMIN-only check flag (V60) — a separate endpoint, never part of the creator's PUT. */
        @Serializable
        @Resource("check")
        class Check(val parent: Id)
    }
}

/**
 * Maps the service's mutation verdict to the deliberate hybrid disclosure policy (see
 * `.claude/docs/authorization.md`): foreign-PRIVATE and unknown ids are uniformly 404,
 * foreign-PUBLIC is the honest 403 (audited `authz.denied` centrally by throwing).
 */
private fun SavedEntityQueryMutationResult.orThrow() {
    when (this) {
        SavedEntityQueryMutationResult.OK -> Unit
        SavedEntityQueryMutationResult.NOT_FOUND -> throw NotFoundException("Saved entity query not found")
        SavedEntityQueryMutationResult.FORBIDDEN_PUBLIC ->
            throw ForbiddenException("Only the creator may modify a public saved entity query")
    }
}

fun Application.configureSavedEntityQueryRoutes() {
    val entityQueryService = attributes[SavedEntityQueryServiceKey]

    routing {
        authenticate {
            // Every route is any-authenticated: saved queries are per-user content, and the
            // ownership/visibility rules live in the service verdict — there is no admin gate
            // anywhere (ADMIN gets no special content access, the standing rule).
            get<EntityQueriesRoute> {
                val caller = call.caller()
                call.respond(
                    HttpStatusCode.OK,
                    SavedEntityQueryList(items = entityQueryService.list(caller.userId)),
                )
            }
            post<EntityQueriesRoute> {
                val caller = call.caller()
                val request = sanitizedSavedEntityQueryRequest(call.receive())
                validateSavedEntityQueryRequest(request)
                val created = entityQueryService.create(request, caller.userId)
                audit(
                    "entity_query.created",
                    "byUserId" to caller.userId.toLong(),
                    "entityQueryId" to created.id.toLong(),
                    "name" to created.name,
                    "visibility" to created.visibility.name,
                )
                call.response.header(
                    HttpHeaders.Location,
                    call.application.href(EntityQueriesRoute.Id(id = created.id)),
                )
                call.respond(HttpStatusCode.Created, created)
            }
            put<EntityQueriesRoute.Id> { route ->
                val caller = call.caller()
                // No route-side sanitizedSavedEntityQueryRequest/validateSavedEntityQueryRequest
                // here: the service checks the ownership verdict FIRST so 403/404 wins over 400
                // (the password-PUT precedent, the lens idiom), then sanitizes AND validates
                // inside the same transaction — sanitizing route-side could itself 400 (e.g. a
                // control character in `name`) before the verdict ever ran.
                val request = call.receive<SavedEntityQueryRequest>()
                val outcome = entityQueryService.update(route.id, request, caller.userId, caller.isAdmin())
                outcome.result.orThrow()
                // Sanitize AFTER the verdict succeeded, purely to audit the value actually
                // stored (trimmed) rather than the raw request — safe here since the service
                // already sanitized+validated the identical request without throwing.
                val sanitized = sanitizedSavedEntityQueryRequest(request)
                audit(
                    "entity_query.updated",
                    "byUserId" to caller.userId.toLong(),
                    "entityQueryId" to route.id.toLong(),
                    "name" to sanitized.name,
                    "visibility" to sanitized.visibility.name,
                    "check" to outcome.check,
                    "checkCleared" to outcome.checkCleared,
                )
                call.respond(HttpStatusCode.NoContent)
            }
            delete<EntityQueriesRoute.Id> { route ->
                val caller = call.caller()
                val outcome = entityQueryService.delete(route.id, caller.userId)
                outcome.result.orThrow()
                audit(
                    "entity_query.deleted",
                    "byUserId" to caller.userId.toLong(),
                    "entityQueryId" to route.id.toLong(),
                    "checkCleared" to outcome.checkCleared,
                )
                call.respond(HttpStatusCode.NoContent)
            }
            put<EntityQueriesRoute.Id.Check> { route ->
                val caller = call.caller()
                // The one ADMIN gate in this file. Guard before receive/id lookup: a non-admin
                // gets 403 even for an unknown id or a malformed body. Then 400 (body, including a
                // missing `expectedUpdatedAt` on a mark), 404 (unknown, deleted, or another user's
                // PRIVATE row), 409 (marking a PRIVATE row), 409 typed (the row changed since the admin
                // reviewed it), 400 (the check registry is full). Idempotent: a repeat answers 204 without an audit.
                requireAdmin(caller)
                val request = call.receive<SavedEntityQueryCheckRequest>()
                if (request.check && request.expectedUpdatedAt == null) {
                    throw BadRequestException("expectedUpdatedAt is required when check is true")
                }
                val outcome = entityQueryService.setCheck(route.parent.id, request.check, request.expectedUpdatedAt, caller.userId)
                when (outcome.result) {
                    SavedEntityQueryCheckResult.NOT_FOUND -> throw NotFoundException("Saved entity query not found")
                    SavedEntityQueryCheckResult.NOT_PUBLIC ->
                        throw ConflictException("Only a public saved entity query can be marked as a check")
                    SavedEntityQueryCheckResult.CHANGED_SINCE_REVIEW -> throw EntityQueryChangedException()
                    SavedEntityQueryCheckResult.UNCHANGED -> Unit
                    SavedEntityQueryCheckResult.CHANGED -> audit(
                        "entity_query.check_changed",
                        "byUserId" to caller.userId.toLong(),
                        "entityQueryId" to route.parent.id.toLong(),
                        "check" to request.check,
                        "updatedAt" to outcome.updatedAt,
                    )
                }
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
