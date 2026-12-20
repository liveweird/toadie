package ch.nokillswit.entities

import ch.nokillswit.audit.AuditEvent
import ch.nokillswit.audit.audit
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.authz.requireAdmin
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.conformance.ConformanceConfigKey
import ch.nokillswit.entityquery.EntityQueryCheckRequest
import ch.nokillswit.entityquery.EntityQueryCheckResponse
import ch.nokillswit.entityquery.MAX_QUERY_LENGTH
import ch.nokillswit.infra.concurrency.heavyReads
import ch.nokillswit.infra.db.EVENT_LOG_DEFAULT_SORT
import ch.nokillswit.infra.db.EVENT_LOG_SORT_FIELDS
import ch.nokillswit.infra.fetch.FetchAuditEvents
import ch.nokillswit.infra.fetch.FetchSource
import ch.nokillswit.infra.fetch.FetchSourceResponse
import ch.nokillswit.infra.fetch.SourceRemoteStatesKey
import ch.nokillswit.infra.fetch.SourceRemoteStatus
import ch.nokillswit.infra.fetch.fetchForCaller
import ch.nokillswit.infra.fetch.UrlFetcher
import ch.nokillswit.infra.fetch.UrlFetcherKey
import ch.nokillswit.infra.fetch.isSourceLocationKey
import ch.nokillswit.infra.importing.ontologyImportPreflight
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.infra.paging.optionalString
import ch.nokillswit.infra.paging.parsePaging
import ch.nokillswit.infra.paging.repeatedValues
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.infra.validation.requireNoDocumentSourceUrl
import ch.nokillswit.plugins.picksGzip
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.withCharset
import io.ktor.resources.Resource
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.BadRequestException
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
@Resource("/api/v1/entities")
class EntitiesRoute {
    @Serializable
    @Resource("{id}")
    class Id(val parent: EntitiesRoute = EntitiesRoute(), val id: UInt) {
        @Serializable
        @Resource("sync")
        class Sync(val parent: Id)

        // 2.37.0 (V51): the entity's change history — the `CatalogFiles.Id.Events` twin.
        @Serializable
        @Resource("events")
        class Events(val parent: Id) {
            // 2.79.0: blanking one entry's recorded values (GET = what else holds some); handlers in `EntityEventRedactionRoutes.kt`.
            @Serializable
            @Resource("{eventId}")
            class Event(val parent: Events, val eventId: UInt) {
                @Serializable
                @Resource("redact")
                class Redact(val parent: Event)
            }
        }

        // 2.72.0 (V65): "mark as reviewed" — the handler lives in `EntityReviewRoutes.kt`, the resource here beside its siblings.
        @Serializable
        @Resource("review")
        class Review(val parent: Id)

        // 2.70.0 (V64): the entity's stored versions; two `{param}` segments below `{id}`, so neither collides with `sync`/`events`.
        @Serializable
        @Resource("versions")
        class Versions(val parent: Id) {
            @Serializable
            @Resource("{version}")
            class Version(val parent: Versions, val version: Int) {
                // 2.78.0: restoring the version (GET = what it would do, the `…/sync` pair's idiom); handlers in `EntityRestoreRoutes.kt`.
                @Serializable
                @Resource("restore")
                class Restore(val parent: Version)
            }
        }
    }

    // 2.72.0 (V65): the due/overdue id overlay — a literal segment beating {id}; its handler is in `EntityReviewRoutes.kt`.
    @Serializable
    @Resource("review-status")
    class ReviewStatus(val parent: EntitiesRoute = EntitiesRoute())

    // A literal segment beats {id} in Ktor's route resolution (the CatalogFiles.Graph idiom).
    @Serializable
    @Resource("graph")
    class Graph(val parent: EntitiesRoute = EntitiesRoute())

    // 2.9.0: source references & HTTP re-sync — the `catalog/CatalogFiles.Fetch` twin, one
    // level down; a literal segment beats {id}, the same idiom.
    @Serializable
    @Resource("fetch")
    class Fetch(val parent: EntitiesRoute = EntitiesRoute())

    // 2.5.0: the Port-world Errors report — a second literal segment beating {id}, same idiom.
    @Serializable
    @Resource("errors")
    class Errors(val parent: EntitiesRoute = EntitiesRoute())

    @Serializable
    @Resource("import")
    class Import(val parent: EntitiesRoute = EntitiesRoute()) {
        @Serializable
        @Resource("check")
        class Check(val parent: Import = Import())
    }

    // 2.38.0: bulk change of one field across a blueprint's entities — the same literal-segment + Check shape as Import.
    @Serializable
    @Resource("bulk-change")
    class BulkChange(val parent: EntitiesRoute = EntitiesRoute()) {
        @Serializable
        @Resource("check")
        class Check(val parent: BulkChange = BulkChange())

        // 2.46.0: which keys the targets store that the blueprint no longer declares (the bulk CLEAR's discovery).
        @Serializable
        @Resource("stale-fields")
        class StaleFields(val parent: BulkChange = BulkChange())
    }

    // 2.73.0: bulk "mark as reviewed" — a literal segment beating {id}, no dry run (one confirm names the count).
    @Serializable
    @Resource("bulk-review")
    class BulkReview(val parent: EntitiesRoute = EntitiesRoute())

    // Phase 7 (2.0.0, entity query bar): a second literal segment, the same Import.Check shape.
    @Serializable
    @Resource("query")
    class Query(val parent: EntitiesRoute = EntitiesRoute()) {
        @Serializable
        @Resource("check")
        class Check(val parent: Query = Query())
    }
}

/**
 * Encodes with [blueprintJson] via [TextContent] — the `blueprints/BlueprintRoutes.kt`
 * `respondBlueprint` precedent — so unset optional fields (`icon`, `team`) are ABSENT rather
 * than explicit `null`.
 */
internal suspend inline fun <reified T> ApplicationCall.respondEntity(status: HttpStatusCode, body: T) {
    respond(TextContent(blueprintJson.encodeToString(body), ContentType.Application.Json.withCharset(Charsets.UTF_8), status))
}

fun Application.configureEntityRoutes() {
    val entityService = attributes[EntityServiceKey]
    val eventService = attributes[EntityEventServiceKey]
    val versionService = attributes[EntityVersionServiceKey]
    val reviewPolicy = attributes[EntityReviewPolicyServiceKey]
    // The conformance rows (rule scope health, 2.39.0; shared repository addresses, 2.68.0) ride the Errors report
    // only while the feature is on.
    val errorConformance = attributes[ConformanceConfigKey].let { if (it.enabled) ErrorConformance(it.repositoryProperty) else null }
    // Stateless, no DB — constructed here rather than in the composition root, the
    // `catalog/CatalogFileRoutes.kt` idiom (same shared `UrlFetcherKey` test seam).
    val urlFetcher by lazy { attributes.getOrNull(UrlFetcherKey) ?: UrlFetcher() }
    val remoteStates = attributes[SourceRemoteStatesKey]

    routing {
        authenticate {
            // Shared workspace, the catalog-files/blueprints-read posture: every authenticated
            // user has full CRUD (no isAdmin gate anywhere in this feature — creator recorded
            // for display/audit only).
            get<EntitiesRoute> {
                call.caller()
                val paging = call.parsePaging(
                    sortable = ENTITY_SORT_FIELDS,
                    defaultSort = listOf(SortField("identifier", descending = false)),
                )
                val identifier = call.request.queryParameters.optionalString("identifier")
                requireIdentifierFilterLength(identifier)
                // 400 on an unknown status BEFORE the policy is read; the cutoffs are computed once per request.
                val review = call.reviewScope(reviewPolicy)
                val filter = EntityFilter(
                    blueprint = call.request.queryParameters.optionalString("blueprint"),
                    q = call.request.queryParameters.optionalString("q"),
                    team = call.request.queryParameters.optionalString("team"),
                    identifier = identifier,
                    sourceKey = call.request.queryParameters.optionalString("sourceKey").also(::requireSourceKeyFilter),
                    review = review,
                )
                val result = entityService.list(filter, paging, wait = entityService.userReadWait())
                call.respondEntity(HttpStatusCode.OK, paging.toPage(result.items, result.total))
            }
            get<EntitiesRoute.Id> { route ->
                call.caller()
                val entity = entityService.read(route.id, wait = entityService.userReadWait()).orNotFound("Entity")
                call.respondEntity(HttpStatusCode.OK, entity)
            }
            heavyReads {
                get<EntitiesRoute.Graph> {
                    call.caller()
                    val query = call.request.queryParameters.optionalString("query")
                    requireQueryLength(query)
                    // The body is built and encoded inside the read reservation (`graphBody`), the same bytes `respondEntity` would
                    // send. `gzip`: the Compression plugin would answer this request gzip, so a kept unfiltered body also keeps (and
                    // is answered as) its compressed variant instead of being compressed again on every response.
                    val gzip = call.picksGzip()
                    // 2.73.0: `reviewStatus` is resolved HERE, not inside [entityGraphFilter] — the conversion export's route reads
                    // that too.
                    val filter = call.entityGraphFilter(query).copy(review = call.reviewScope(reviewPolicy))
                    val body = entityService.graphBody(filter, entityService.userReadWait(), gzip)
                    call.respond(body.toContent(HttpStatusCode.OK, gzip))
                }
                // 2.5.0: the Port-world Errors report — a pure read, never audited (the
                // `/check`/`/errors`/export rule, `.claude/docs/authorization.md`). The `query`
                // filter is deliberately absent here (the report is a workspace sweep, not a
                // traversal); [entityGraphFilter] simply reads `null` for it.
                get<EntitiesRoute.Errors> {
                    val caller = call.caller()
                    val wait = entityService.userReadWait()
                    val filter = call.entityGraphFilter().copy(review = call.reviewScope(reviewPolicy))
                    val body = entityService.errorsBody(filter, caller.userId, errorConformance, wait)
                    call.respond(body.toContent(HttpStatusCode.OK))
                }
            }
            // 2.9.0: source references & HTTP re-sync — the SSRF-guarded fetch, verbatim from
            // `catalog/CatalogFileRoutes.kt` (`.claude/docs/security.md` "Outbound URL fetch").
            post<EntitiesRoute.Fetch> {
                val caller = call.caller()
                call.fetchForCaller(
                    urlFetcher,
                    FetchAuditEvents(
                        blocked = AuditEvent("entity.fetch_blocked"),
                        fetched = AuditEvent("entity.fetched"),
                        failed = AuditEvent("entity.fetch_failed"),
                    ),
                    byUserId = caller.userId,
                    // 2.64.0: the repository file's last commit, read first and bounded; the download then reads the file AT that
                    // commit, so the import page can record the location as reconciled at that revision. Null (an address
                    // that is no unpinned repository file) omits `source`; a failed lookup names the location without a commit.
                    lookupSource = { rawUrl ->
                        remoteStates.lookupForFetch(rawUrl, caller.userId.toLong())?.let { found ->
                            val state = found.state
                            if (found.calls > 0) {
                                audit(
                                    "entity_source.remote_checked",
                                    "byUserId" to caller.userId.toLong(),
                                    *sourceAuditFields(rawUrl, found.file),
                                    "status" to (state?.status ?: SourceRemoteStatus.UNAVAILABLE).name,
                                    "calls" to found.calls,
                                    "authenticated" to found.authenticated,
                                )
                            }
                            FetchSource(
                                FetchSourceResponse(found.key, found.file.provider, state?.revision, state?.committedAt),
                                found.contentUrl,
                                found.resolved,
                            )
                        }
                    },
                )
            }
            post<EntitiesRoute> {
                val caller = call.caller()
                val request = sanitizedEntityRequest(call.receive())
                validateEntityRequest(request)
                val created = entityService.create(request, caller.userId)
                audit(
                    "entity.created",
                    "byUserId" to caller.userId.toLong(),
                    "entityId" to created.id.toLong(),
                    "blueprint" to created.blueprint,
                    "identifier" to created.identifier,
                    // The STORED count (created.properties also carries computed values since
                    // v1.27.0 — mirror/calculation/aggregation ids the request could never have
                    // sent), matching entity.updated's own audit field.
                    "properties" to request.properties.size,
                    "relations" to created.relations.size,
                )
                call.response.header(HttpHeaders.Location, call.application.href(EntitiesRoute.Id(id = created.id)))
                call.respondEntity(HttpStatusCode.Created, created)
            }
            put<EntitiesRoute.Id> { route ->
                val caller = call.caller()
                // No route-side validateEntityRequest: the service checks the row's existence
                // FIRST so a missing id 404s before an invalid body would 400 (the
                // BlueprintRoutes/LensRoutes PUT precedent), then validates inside the same
                // locked transaction.
                val request = sanitizedEntityRequest(call.receive())
                val result = entityService.update(route.id, request, caller.userId)
                result.affected.orNotFound("Entity")
                val fields = buildList<Pair<String, Any?>> {
                    add("byUserId" to caller.userId.toLong())
                    add("entityId" to route.id.toLong())
                    add("blueprint" to request.blueprint)
                    add("identifier" to request.identifier)
                    add("properties" to request.properties.size)
                    add("relations" to request.relations.size)
                    add("cascaded" to result.cascaded.size)
                    result.renamedFrom?.let { add("renamedFrom" to it) }
                }
                audit("entity.updated", *fields.toTypedArray())
                call.respond(HttpStatusCode.NoContent)
            }
            get<EntitiesRoute.Id.Events> { route ->
                call.caller()
                // Whoever may read the entity may read its history — in this shared workspace, every authenticated user. A missing
                // or soft-deleted entity is the plain 404; `exists` is a one-column lookup, never `read` (computed properties, ledger).
                entityService.exists(route.parent.id).takeIf { it }.orNotFound("Entity")
                val paging = call.parsePaging(sortable = EVENT_LOG_SORT_FIELDS, defaultSort = EVENT_LOG_DEFAULT_SORT)
                val result = eventService.listForEntity(route.parent.id, paging)
                // 2.71.0: each entry names the version its write stored, while it is still stored — ONE read of the entity's own
                // event -> version pairs for the whole page (never a query per entry). REST only: `listForEntity` stays untouched
                // because the MCP history tool serializes the same DTO.
                val versions = if (result.items.isEmpty()) emptyMap() else versionService.versionsByEvent(route.parent.id)
                val items = result.items.map { event -> versions[event.id]?.let { event.copy(version = it) } ?: event }
                // An entry can hold a value an administrator is about to remove (2.79.0): no cache keeps it (the version read's rule).
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondEntity(HttpStatusCode.OK, paging.toPage(items, result.total))
            }
            // 2.70.0: the entity's stored versions — the History rule (any authenticated user; a missing or soft-deleted entity is the
            // plain 404, and 404 wins over a bad page parameter like the events route). The timeline carries no content, so it reserves
            // nothing.
            get<EntitiesRoute.Id.Versions> { route ->
                call.caller()
                entityService.exists(route.parent.id).takeIf { it }.orNotFound("Entity")
                val paging = call.parsePaging(
                    sortable = ENTITY_VERSION_SORT_FIELDS,
                    defaultSort = listOf(SortField("version", descending = true)),
                )
                // 2.71.0: `?field=` adds that field's value to every item (400 for anything but a stored field's name).
                val field = call.request.queryParameters.optionalString("field")?.let {
                    parseEntityVersionField(it) ?: throw BadRequestException(
                        "field must be identifier, title, icon, team, properties.<id> or relations.<id> " +
                            "(the id 1-$MAX_FIELD_ID_LENGTH characters)",
                    )
                }
                val result = if (field == null) versionService.list(route.parent.id, paging)
                else versionService.listWithField(route.parent.id, paging, field, entityService.userReadWait())
                call.respondEntity(HttpStatusCode.OK, paging.toPage(result.items, result.total))
            }
            // One version with its content: the 400 for a number below 1 comes first (a malformed number is the Resources plugin's 400),
            // then 404 for the entity or a version not stored; the body is built and encoded inside its read-ledger reservation.
            get<EntitiesRoute.Id.Versions.Version> { route ->
                call.caller()
                requireVersionNumber(route.version)
                val entityId = route.parent.parent.id
                entityService.exists(entityId).takeIf { it }.orNotFound("Entity")
                val body = versionService.readBody(entityId, route.version).orNotFound("Entity version")
                // A version is a stored copy of an entity's content, possibly one an administrator is about to delete: no cache keeps it.
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respond(TextContent(body, ContentType.Application.Json.withCharset(Charsets.UTF_8), HttpStatusCode.OK))
            }
            // ADMIN only, the guard FIRST (403 before 400/404/409). Permanently removes one OLD version; the newest is refused (409).
            delete<EntitiesRoute.Id.Versions.Version> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                requireVersionNumber(route.version)
                val entityId = route.parent.parent.id
                when (val outcome = versionService.delete(entityId, route.version)) {
                    EntityVersionDeleteOutcome.NotFound -> throw NotFoundException("Entity version not found")
                    EntityVersionDeleteOutcome.Newest ->
                        throw ConflictException("The newest version equals the stored entity and cannot be deleted")
                    is EntityVersionDeleteOutcome.Deleted -> {
                        // Ids and the number only — never a version's content.
                        audit(
                            "entity_version.deleted",
                            "byUserId" to caller.userId.toLong(),
                            "entityId" to entityId.toLong(),
                            "blueprint" to outcome.blueprint,
                            "identifier" to outcome.identifier,
                            "version" to route.version,
                        )
                        call.respond(HttpStatusCode.NoContent)
                    }
                }
            }
            get<EntitiesRoute.Id.Sync> { route ->
                call.caller()
                val state = entityService.syncState(route.parent.id).orNotFound("Entity")
                call.respondEntity(HttpStatusCode.OK, state)
            }
            post<EntitiesRoute.Id.Sync> { route ->
                val caller = call.caller()
                // The remote->DB sync: the client fetched the source URL (POST …/entities/fetch)
                // and parsed/decoded it (a client concern); strict, no waiver exists for
                // entities (unlike the catalog's repo sync) — a fetched copy failing
                // `entityFindings` is refused outright.
                // The service checks the row's existence FIRST, so a missing id 404s before the
                // service's OWN `entityFindings` validation would 400 (the PUT precedent above);
                // the two route-side guards below — `requireNoDocumentSourceUrl` and the
                // sanitizer — still run before the service and can answer 400 for an unknown id,
                // the same partial ordering as the PUT.
                val request = call.receive<SyncEntityRequest>()
                requireNoDocumentSourceUrl(request.document.sourceUrl)
                val document = sanitizedEntityRequest(request.document)
                val result = entityService.syncFromSource(route.parent.id, document, caller.userId, request.expectedSourceUrl)
                result.affected.orNotFound("Entity")
                val fields = buildList<Pair<String, Any?>> {
                    add("byUserId" to caller.userId.toLong())
                    add("entityId" to route.parent.id.toLong())
                    add("blueprint" to document.blueprint)
                    add("identifier" to document.identifier)
                    add("properties" to document.properties.size)
                    add("relations" to document.relations.size)
                    add("cascaded" to result.cascaded.size)
                    result.renamedFrom?.let { add("renamedFrom" to it) }
                }
                audit("entity.synced", *fields.toTypedArray())
                call.respond(HttpStatusCode.NoContent)
            }
            delete<EntitiesRoute.Id> { route ->
                val caller = call.caller()
                val result = entityService.delete(route.id, caller.userId)
                result.affected.orNotFound("Entity")
                auditEntityDeleted(caller.userId, route.id, result)
                call.respond(HttpStatusCode.NoContent)
            }
            // Bulk import (phase 6, v1.28.0): the same shared-workspace posture as the rest of
            // this feature — no admin gate. The dry-run and the real run share ONE
            // classification (EntityImport.kt); only the real run writes and audits.
            post<EntitiesRoute.Import.Check> {
                call.caller()
                val request = call.receive<EntityImportRequest>()
                ontologyImportPreflight(request.documents.size, request.sourceUrl, request.expected.map { it.index to it.updatedAt })
                val rows = entityService.importCheck(request.documents, request.replaceExisting, request.expected.byIndex())
                call.respondEntity(HttpStatusCode.OK, EntityImportResponse(rows))
            }
            post<EntitiesRoute.Import> {
                val caller = call.caller()
                val request = call.receive<EntityImportRequest>()
                val sourceUrl = ontologyImportPreflight(
                    request.documents.size, request.sourceUrl, request.expected.map { it.index to it.updatedAt },
                )
                val rows = entityService.import(
                    request.documents,
                    caller.userId,
                    request.replaceExisting,
                    sourceUrl = sourceUrl,
                    expected = request.expected.byIndex(),
                ) { mutation ->
                    auditImportedEntityMutation(caller.userId, mutation)
                }
                call.respondEntity(HttpStatusCode.OK, EntityImportResponse(rows))
            }
            // 2.38.0 bulk change: any authenticated user, the shared-workspace rule (no admin gate). The dry-run and the real run share
            // ONE classification (EntityBulkPlan.kt); only the real run writes and audits, one entity.updated per committed row.
            post<EntitiesRoute.BulkChange.Check> {
                call.caller()
                val request = call.receive<EntityBulkChangeRequest>()
                call.respondEntity(HttpStatusCode.OK, entityService.bulkChangeCheck(request))
            }
            post<EntitiesRoute.BulkChange.StaleFields> {
                call.caller()
                val request = call.receive<EntityBulkStaleFieldsRequest>()
                call.respondEntity(HttpStatusCode.OK, entityService.bulkStaleFields(request))
            }
            post<EntitiesRoute.BulkChange> {
                val caller = call.caller()
                val request = call.receive<EntityBulkChangeRequest>()
                val response = entityService.bulkChange(request, caller.userId) { commit -> auditBulkChangedEntity(caller.userId, commit) }
                call.respondEntity(HttpStatusCode.OK, response)
            }
            // 2.73.0 bulk mark as reviewed: any authenticated user, one transaction, one REVIEWED event and one entity.reviewed
            // audit line per marked row (the run's `bulkId` on each); a stale, missing or failed row never stops its neighbours.
            post<EntitiesRoute.BulkReview> {
                val caller = call.caller()
                val request = call.receive<EntityBulkReviewRequest>()
                val response = entityService.bulkReview(request, caller.userId) { commit ->
                    auditReviewedEntity(caller.userId, commit.id, commit.result, commit.bulkId)
                }
                call.respondEntity(HttpStatusCode.OK, response)
            }
            // Phase 7 (2.0.0, entity query bar): the editor's live-diagnostics call — a pure
            // read (never evaluates the query), so no audit event (the `/errors`/`/check`
            // posture, `.claude/docs/authorization.md`).
            post<EntitiesRoute.Query.Check> {
                call.caller()
                val request = call.receive<EntityQueryCheckRequest>()
                requireQueryLength(request.query)
                call.respondEntity(HttpStatusCode.OK, EntityQueryCheckResponse(entityService.checkQuery(request.query)))
            }
        }
    }
}

/**
 * `blueprint`/`q`/`team` (the [EntityGraphFilter] shared filter set) shared by
 * `GET …/entities/graph` and 2.5.0's `GET …/entities/errors` (the `catalog/CatalogFileFilter.kt`
 * `catalogFileFilter()` precedent; also read by the conversion export's route). [query] is the graph route's already-length-checked `query`
 * param — the Errors report has no such param and always passes the default `null`.
 */
internal fun ApplicationCall.entityGraphFilter(query: String? = null): EntityGraphFilter = EntityGraphFilter(
    blueprints = request.queryParameters.repeatedValues("blueprint"),
    q = request.queryParameters.optionalString("q"),
    team = request.queryParameters.optionalString("team"),
    query = query,
)

/** The list's `identifier` filter length gate (2.44.0) — an over-long value can match no identifier, so it is a plain 400. */
internal fun requireIdentifierFilterLength(identifier: String?) {
    if (identifier != null && identifier.length > MAX_ENTITY_IDENTIFIER_LENGTH) {
        throw BadRequestException("identifier must be at most $MAX_ENTITY_IDENTIFIER_LENGTH characters")
    }
}

/**
 * The list's `sourceKey` filter shape gate (2.63.0): 64 lowercase hex digits, the key of a source location —
 * anything else is a plain 400.
 */
internal fun requireSourceKeyFilter(sourceKey: String?) {
    if (sourceKey != null && !isSourceLocationKey(sourceKey)) {
        throw BadRequestException("sourceKey must be 64 lowercase hexadecimal characters")
    }
}

/** `version` is a positive number (API-RES-005): below 1 is a plain 400 before any lookup. */
internal fun requireVersionNumber(version: Int) {
    if (version < 1) throw BadRequestException("version must be at least 1")
}

/** The route-level `query` length gate, shared by the graph filter and the check body — a plain 400 before the service ever sees it. */
internal fun requireQueryLength(query: String?) {
    if (query != null && query.length > MAX_QUERY_LENGTH) {
        throw BadRequestException("query must be at most $MAX_QUERY_LENGTH characters")
    }
}

