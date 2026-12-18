package ch.nokillswit.entities

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.infra.fetch.SourceReference
import ch.nokillswit.infra.fetch.SourceRemoteStatesKey
import ch.nokillswit.infra.fetch.isSourceLocationKey
import ch.nokillswit.infra.fetch.parseSourceReference
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.infra.paging.optionalString
import ch.nokillswit.infra.paging.parsePaging
import ch.nokillswit.infra.paging.toPage
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.Application
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.put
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
    class Key(val parent: EntitySourcesRoute = EntitySourcesRoute(), val key: String) {
        // 2.64.0: the remote file's last commit, and whether it changed after the import or sync.
        @Serializable
        @Resource("remote-state")
        class RemoteState(val parent: Key)

        // 2.64.0 (V63): record the location as reconciled with its file now.
        @Serializable
        @Resource("review")
        class Review(val parent: Key)
    }
}

fun Application.configureEntitySourceRoutes() {
    val service = attributes[EntitySourceServiceKey]
    val remote = attributes[SourceRemoteStatesKey]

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
            // 2.64.0: the one place a location's check contacts GitHub or GitLab — and only when its address is a repository file and
            // the cache cannot answer. Order: 401, 404 (no such location), 400 (`refresh`). Audited only when a provider was called.
            get<EntitySourcesRoute.Key.RemoteState> { route ->
                val caller = call.caller()
                val key = route.parent.key.takeIf(::isSourceLocationKey)
                val (location, review) = (key?.let { service.getWithReview(it) }).orNotFound("Source location")
                val refresh = when (call.request.queryParameters["refresh"]) {
                    null, "false" -> false
                    "true" -> true
                    else -> throw BadRequestException("refresh must be true or false")
                }
                val reference = parseSourceReference(location.sourceUrl)
                val state = remote.check(reference, refresh)
                if (state.calls > 0) {
                    audit(
                        "entity_source.remote_checked",
                        "byUserId" to caller.userId.toLong(),
                        *sourceAuditFields(location.sourceUrl, reference),
                        "status" to state.status.name,
                        "calls" to state.calls,
                    )
                }
                call.respond(HttpStatusCode.OK, state.toResponse(location, review))
            }
            // 2.64.0 (V63): "the file and its entities were reconciled just now" — written by the SPA after a clean import from the
            // URL, never by a single-entity sync. Order: 401, 404 (no active entity carries the location), 400 (the body).
            put<EntitySourcesRoute.Key.Review> { route ->
                val caller = call.caller()
                val key = route.parent.key.takeIf(::isSourceLocationKey)
                (key?.let { service.get(it) }).orNotFound("Source location")
                val request = call.receive<EntitySourceReviewRequest>()
                val revision = request.revision
                if (revision != null && !REVIEW_REVISION.matches(revision)) {
                    throw BadRequestException("revision must be a lowercase hexadecimal commit id of 40 or 64 characters")
                }
                val location = service.review(checkNotNull(key), revision).orNotFound("Source location")
                audit(
                    "entity_source.reviewed",
                    "byUserId" to caller.userId.toLong(),
                    *sourceAuditFields(location.sourceUrl, parseSourceReference(location.sourceUrl)),
                    // The key is a hash any user can list; with the commit id it tells WHICH file was declared reconciled, and at what.
                    "sourceKey" to location.key,
                    "revision" to revision,
                )
                call.respond(HttpStatusCode.OK, location)
            }
        }
    }
}

/**
 * The audit fields that describe a source address WITHOUT revealing it: the scheme and host, and for a GitHub/GitLab file the
 * provider and the project path. Never the URL — it may carry query-string credentials — and never a ref or a file path.
 */
internal fun sourceAuditFields(sourceUrl: String, reference: SourceReference): Array<Pair<String, Any?>> {
    val uri = runCatching { java.net.URI(sourceUrl.trim()) }.getOrNull()
    return arrayOf<Pair<String, Any?>>(
        "scheme" to uri?.scheme,
        "host" to uri?.host,
        "provider" to reference.provider.name,
        "project" to (reference as? SourceReference.RepositoryFile)?.project,
    )
}
