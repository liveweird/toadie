package ch.nokillswit.conformance

import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.infra.paging.optionalString
import ch.nokillswit.infra.paging.parsePaging
import ch.nokillswit.infra.paging.singleValue
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.auth.authenticate
import io.ktor.server.resources.get
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/conformance")
class ConformanceRoute {
    /** The SPA's one probe for the feature flag: always answers, enabled or not. */
    @Serializable
    @Resource("status")
    class Status(val parent: ConformanceRoute = ConformanceRoute())

    @Serializable
    @Resource("rules")
    class Rules(val parent: ConformanceRoute = ConformanceRoute()) {
        @Serializable
        @Resource("{key}")
        class Key(val parent: Rules = Rules(), val key: String) {
            @Serializable
            @Resource("summary")
            class Summary(val parent: Key)

            @Serializable
            @Resource("records")
            class Records(val parent: Key)
        }
    }
}

/**
 * The entity's records across rules. A separate `@Resource` (not a child of `EntitiesRoute.Id`) so that `entities/`'s routes carry
 * no conformance resource (it imports only the Errors report's rule-health read and the config flag, `package-layout.md`): the path is the
 * same shape `{id}/events` has, the owner of the answer is this package.
 */
@Serializable
@Resource("/api/v1/entities/{id}/conformance")
class EntityConformanceRoute(val id: UInt)

/** `GET /api/v1/conformance/status`. */
@Serializable
data class ConformanceStatusResponse(val enabled: Boolean)

private const val NOT_ENABLED = "Conformance is not enabled"

/** The people's reads of the conformance feature (`.claude/docs/conformance.md` "The people reads", section 6.10, read half). */
fun Application.configureConformanceRoutes() {
    val config = attributes[ConformanceConfigKey]
    val service = attributes[ConformanceServiceKey]

    // The twins stay registered while the feature is off — the anonymous sweep (`AnonymousAccessTest`) walks every `/api/v1` operation —
    // so a signed-in caller of a disabled deployment gets a typed 404 instead (the integration paths simply do not exist).
    fun ApplicationCall.requireEnabled() {
        if (!config.enabled) throw NotFoundException(NOT_ENABLED)
    }

    routing {
        authenticate {
            // Reads, any authenticated user (the shared-workspace posture), never audited.
            get<ConformanceRoute.Status> {
                call.caller()
                call.respond(HttpStatusCode.OK, ConformanceStatusResponse(config.enabled))
            }
            get<ConformanceRoute.Rules> {
                call.caller()
                call.requireEnabled()
                val paging = call.parsePaging(
                    sortable = CONFORMANCE_RULE_SORT_FIELDS,
                    defaultSort = listOf(SortField("key", descending = false)),
                )
                call.respond(HttpStatusCode.OK, service.listRules(paging))
            }
            // The next three answer what their integration counterparts answer: the same service calls, the same schemas.
            get<ConformanceRoute.Rules.Key> { route ->
                call.caller()
                call.requireEnabled()
                call.respond(HttpStatusCode.OK, service.readRule(route.key).orNotFound("Rule"))
            }
            get<ConformanceRoute.Rules.Key.Summary> { route ->
                call.caller()
                call.requireEnabled()
                call.respond(HttpStatusCode.OK, service.summary(route.parent.key).orNotFound("Rule"))
            }
            get<ConformanceRoute.Rules.Key.Records> { route ->
                call.caller()
                call.requireEnabled()
                // The order is the contract's (severity, then identifier): no `sort` parameter, so any value is a 400.
                val paging = call.parsePaging(sortable = emptySet())
                val parameters = call.request.queryParameters
                val status = parseStatusFilter(parameters.singleValue("status"))
                val team = parameters.optionalString("team")
                call.respond(HttpStatusCode.OK, service.records(route.parent.key, status, team, paging).orNotFound("Rule"))
            }
            get<EntityConformanceRoute> { route ->
                call.caller()
                call.requireEnabled()
                val paging = call.parsePaging(sortable = emptySet())
                call.respond(HttpStatusCode.OK, service.entityRecords(route.id, paging).orNotFound("Entity"))
            }
        }
    }
}
