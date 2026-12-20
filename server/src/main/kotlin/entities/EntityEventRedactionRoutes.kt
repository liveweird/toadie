package ch.nokillswit.entities

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.authz.requireAdmin
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.post
import io.ktor.server.response.respond
import io.ktor.server.routing.routing

/**
 * Blanking the recorded values of one History entry (2.79.0), ADMIN only: `GET …/events/{eventId}/redact` counts the entity's other
 * entries that hold values for the same fields, `POST` removes the values for good. The resource sits with its siblings in
 * `EntityRoutes.kt`. Order: 401, 403 (the guard is the handler's FIRST statement), 400 (the body), 404 (the entity, or an entry that is
 * not this entity's). The one exception to "history never changes" (`.claude/docs/security.md` "Redacting a History entry").
 */
fun Application.configureEntityEventRedactionRoutes() {
    val eventService = attributes[EntityEventServiceKey]

    routing {
        authenticate {
            get<EntitiesRoute.Id.Events.Event.Redact> { route ->
                requireAdmin(call.caller())
                val entityId = route.parent.parent.parent.id
                val related = eventService.relatedEventCount(entityId, route.parent.eventId).orNotFound("History entry")
                call.respond(HttpStatusCode.OK, EntityEventRedactionCheckResponse(related))
            }
            post<EntitiesRoute.Id.Events.Event.Redact> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                val request = call.receive<EntityEventRedactionRequest>()
                val entityId = route.parent.parent.parent.id
                val eventId = route.parent.eventId
                val done = eventService.redact(entityId, eventId, request.includeRelated).orNotFound("History entry")
                // Ids and a count only: never a value, nor the entity's identifier, which can BE the value being removed. The moment is
                // on every blanked entry too (`redactedAt`), so the line names them all however many there were.
                if (done.eventIds.isNotEmpty()) {
                    audit(
                        "entity_event.redacted",
                        "byUserId" to caller.userId.toLong(),
                        "entityId" to entityId.toLong(),
                        "eventId" to eventId.toLong(),
                        "includeRelated" to request.includeRelated,
                        "redactedEvents" to done.eventIds.size,
                        "redactedAt" to done.redactedAt,
                    )
                }
                call.respond(HttpStatusCode.OK, EntityEventRedactionResponse(done.eventIds.size))
            }
        }
    }
}
