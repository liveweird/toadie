package ch.nokillswit.entities

import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.infra.fetch.isSourceLocationKey
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.infra.paging.optionalString
import ch.nokillswit.infra.paging.parsePaging
import ch.nokillswit.infra.paging.toPage
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.Application
import io.ktor.server.auth.authenticate
import io.ktor.server.resources.get
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

/**
 * Source locations (2.63.0, `.claude/docs/port-data-model.md` "Source locations"): the distinct `sourceUrl` values the active
 * entities are linked to. A location is addressed by its KEY — the SHA-256 of the exact URL — never by the URL, which may carry
 * query-string credentials and would reach trace spans from a path or a query string.
 */
@Serializable
@Resource("/api/v1/entity-sources")
class EntitySourcesRoute {
    @Serializable
    @Resource("{key}")
    class Key(val parent: EntitySourcesRoute = EntitySourcesRoute(), val key: String)
}

fun Application.configureEntitySourceRoutes() {
    val service = attributes[EntitySourceServiceKey]

    routing {
        authenticate {
            // Shared workspace, like `/api/v1/entities`: any authenticated user, no admin gate. Pure reads — never audited.
            get<EntitySourcesRoute> {
                call.caller()
                val paging = call.parsePaging(
                    sortable = ENTITY_SOURCE_SORT_FIELDS,
                    defaultSort = listOf(SortField("sourceUrl", descending = false)),
                )
                val result = service.list(call.request.queryParameters.optionalString("q"), paging)
                call.respond(HttpStatusCode.OK, paging.toPage(result.items, result.total))
            }
            get<EntitySourcesRoute.Key> { route ->
                call.caller()
                // A key of any other shape cannot name a location: the plain 404, never a 400 (and never a database read).
                val location = route.key.takeIf(::isSourceLocationKey)?.let { service.get(it) }
                call.respond(HttpStatusCode.OK, location.orNotFound("Source location"))
            }
        }
    }
}
