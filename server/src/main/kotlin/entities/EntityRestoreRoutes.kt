package ch.nokillswit.entities

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.withCharset
import io.ktor.server.application.Application
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.post
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.routing

/**
 * Restoring an entity's stored version (2.78.0): `GET …/versions/{version}/restore` says what a restore would change and why it would be
 * refused, `POST` does it. Any authenticated user, the rule of the entity's own PUT (the shared-workspace rule). The resource sits with
 * its siblings in `EntityRoutes.kt`. Order: 401, 400 (the body, a version below 1), 404 (the entity or the version), 409 (the entity
 * changed), 400 (the findings).
 */
fun Application.configureEntityRestoreRoutes() {
    val entityService = attributes[EntityServiceKey]

    routing {
        authenticate {
            get<EntitiesRoute.Id.Versions.Version.Restore> { route ->
                call.caller()
                requireVersionNumber(route.parent.version)
                val body = entityService.restoreCheckBody(route.parent.parent.parent.id, route.parent.version).orNotFound("Entity version")
                // A copy of the stored version's content: no cache keeps it (the version read's rule).
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respond(TextContent(body, ContentType.Application.Json.withCharset(Charsets.UTF_8), HttpStatusCode.OK))
            }
            post<EntitiesRoute.Id.Versions.Version.Restore> { route ->
                val caller = call.caller()
                val request = call.receive<EntityRestoreRequest>()
                val version = route.parent.version
                requireVersionNumber(version)
                val entityId = route.parent.parent.parent.id
                when (val outcome = entityService.restoreVersion(entityId, version, caller.userId, request.expectedUpdatedAt)) {
                    EntityRestoreOutcome.NotFound -> throw NotFoundException("Entity version not found")
                    EntityRestoreOutcome.Unchanged -> call.respondEntity(HttpStatusCode.OK, EntityRestoreResponse())
                    is EntityRestoreOutcome.Restored -> {
                        // Ids and the numbers only, never a version's content.
                        audit(
                            "entity_version.restored",
                            "byUserId" to caller.userId.toLong(),
                            "entityId" to entityId.toLong(),
                            "blueprint" to outcome.blueprint,
                            "identifier" to outcome.identifier,
                            "version" to version,
                            "newVersion" to outcome.version,
                        )
                        call.respondEntity(HttpStatusCode.OK, EntityRestoreResponse(outcome.version))
                    }
                }
            }
        }
    }
}
