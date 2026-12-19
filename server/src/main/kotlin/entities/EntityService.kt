package ch.nokillswit.entities

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.blueprints.BlueprintTiers
import ch.nokillswit.blueprints.decodeTiers
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.blueprints.SYSTEM_USER_BLUEPRINT
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.dictionaries.Dictionary
import ch.nokillswit.dictionaries.DictionaryService
import ch.nokillswit.entityquery.DEFAULT_ENTITY_QUERY_DEADLINE_MILLIS
import ch.nokillswit.entityquery.MAX_CONCURRENT_ENTITY_QUERIES
import ch.nokillswit.entityquery.QuerySchema
import ch.nokillswit.infra.concurrency.MAX_READ_WAITERS
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.ReadWaitLane
import ch.nokillswit.infra.concurrency.throwReadBudgetHttp
import ch.nokillswit.infra.concurrency.withWaitingReservation
import ch.nokillswit.infra.db.bumpOntologyRevision
import ch.nokillswit.infra.db.lockingTransaction
import ch.nokillswit.infra.db.lowerByDatabase
import ch.nokillswit.infra.db.octetLength
import ch.nokillswit.infra.db.ontologyReadTransaction
import ch.nokillswit.infra.db.wakeAfterCommit
import ch.nokillswit.infra.fetch.MAX_FETCH_URL_LENGTH
import ch.nokillswit.infra.fetch.SourceWrite
import ch.nokillswit.infra.fetch.requireExpectedSourceUrl
import ch.nokillswit.infra.fetch.reviewedIsEntityUpdateOnly
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.users.UserService
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.LowerCase
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Sum
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

val EntityServiceKey = AttributeKey<EntityService>("EntityService")

/** [EntityService.list]'s outcome — [items], [total], and V39 [revision] share one read snapshot. */
data class EntityListResult(val items: List<EntityResponse>, val total: Long, val revision: Long)

/**
 * [EntityService.update]'s outcome: affected-row count plus what the rename cascaded (for the audit), and
 * [updatedAt] — the stamp the write left on the row (null when nothing was written), which a multi-pass
 * import hands back as the next write's expectation.
 */
data class EntityUpdateResult(val affected: Int, val cascaded: List<String>, val renamedFrom: String?, val updatedAt: Long? = null)

/** What the import's create keeps of the row it wrote ([EntityService.createStored]): its id and the `updatedAt` stamp the row carries. */
internal data class WrittenEntity(val id: UInt, val updatedAt: Long)

/** [EntityService.delete]'s outcome: affected-row count plus the deleted identity (for the audit). */
data class EntityDeleteResult(val affected: Int, val blueprint: String?, val identifier: String?)

internal val SORTABLE_COLUMNS: Map<String, Column<*>> = mapOf(
    "id" to EntityService.Entities.id,
    "identifier" to EntityService.Entities.identifier,
    "title" to EntityService.Entities.title,
    "updatedAt" to EntityService.Entities.updatedAt,
    "lastSyncedAt" to EntityService.Entities.lastSyncedAt,
    "lastReviewedAt" to EntityService.Entities.lastReviewedAt,
)

/** The ONE sortable whitelist — mirrors `catalog/CatalogFileService.kt`'s `CATALOG_FILE_SORT_FIELDS`. */
val ENTITY_SORT_FIELDS: Set<String> = SORTABLE_COLUMNS.keys

/** The blueprint identifier whose entities' `team` a rename/delete widens its scan for — `null` for an ordinary blueprint. */
private fun systemFormatFor(blueprintIdentifier: String): String? = when (blueprintIdentifier) {
    SYSTEM_TEAM_BLUEPRINT -> "team"
    SYSTEM_USER_BLUEPRINT -> "user"
    else -> null
}

/** The V28 fixed global lock order this service's every mutation runs under (`.claude/docs/persistence.md`). */
private const val LOCK_BLUEPRINTS_SHARE = "LOCK TABLE blueprints IN SHARE MODE"
private const val LOCK_ENTITIES_SHARE_ROW_EXCLUSIVE = "LOCK TABLE entities IN SHARE ROW EXCLUSIVE MODE"

/** One reading of the entity service's bounded resources ([EntityService.pressure]). */
class EntityPressure(val queryInUse: Int, val queryPermits: Int, val queryRefusals: Long, val jq: JqPoolStats)

class EntityService(
    internal val database: R2dbcDatabase,
    internal val jq: JqEvaluator = JqEvaluator(),
    /** `entityQuery.deadlineMillis` (`infra/db/Database.kt`) — the per-`query` evaluation budget (`graph`). */
    internal val queryDeadlineMillis: Long = DEFAULT_ENTITY_QUERY_DEADLINE_MILLIS,
    /** The evaluation budget's clock — injectable so tests pin the deadline and cancellation paths deterministically. */
    internal val queryClock: () -> Long = System::nanoTime,
    /** In-flight query evaluations this instance allows at once (each holds a decoded workspace) — a test seam. */
    queryPermits: Int = MAX_CONCURRENT_ENTITY_QUERIES,
    /** The workspace document byte budget every create/replace/import is checked against — a test seam. */
    internal val workspaceDocumentBytes: Long = MAX_WORKSPACE_DOCUMENT_BYTES,
    /**
     * The process-wide read ledger every graph/list/read charges — REQUIRED so the composition root
     * passes the one shared instance (a test seam).
     */
    internal val readLedger: ReadLedger,
    /** The entity history log (V51) every write below appends to inside its own transaction — one shared instance in production. */
    internal val eventService: EntityEventService = EntityEventService(database),
    /**
     * The entity version store (V64, 2.70.0) every write below also appends to, in the same transaction — one shared instance in
     * production (`entityVersions.kept`, boot-checked). A failure to store a version rolls the whole write back.
     */
    internal val versionService: EntityVersionService = EntityVersionService(database, readLedger = readLedger),
    /**
     * Where a query's `$rules`/`$violations` come from (`EntityConformanceFacts.kt`): the conformance feature's reader while it is
     * enabled, null otherwise — then both metas answer `[]` and nothing is read.
     */
    internal val conformanceFacts: ConformanceFactsSource? = null,
    /**
     * Called after every COMMITTED entity write (never inside the transaction, never awaited): the conformance reconciler's wake while
     * the feature is on (`infra/db/Database.kt`), null otherwise — then a write pays nothing. It must not throw or block.
     */
    internal val onWriteCommitted: (() -> Unit)? = null,
    /**
     * `entityRead.*` (2.48.0): how long a user's whole-workspace read on `/api/v1` (graph, Errors, list, read) and a machine read under
     * `/integration/` may wait for a query permit and for ledger room before the `429`; the default (0) refuses at once. Since 2.49.0
     * also whether whole-workspace reads may share one decoded workspace per ontology revision ([sharedWorkspace]; off by default).
     */
    internal val readSettings: EntityReadSettings = EntityReadSettings(),
) {
    /** Whether list/read fetch only the rows their answer consults (2.60.0, `entities/EntityNarrowRead.kt`), and how often they gave up. */
    internal val narrowReads = NarrowReads(readSettings.narrowReads, readSettings.narrowLimits)

    /** The one decoded workspace per ontology revision (2.49.0, `entities/SharedWorkspace.kt`), or null while the switch is off. */
    internal val sharedWorkspace: SharedWorkspace? = newSharedWorkspace()

    /**
     * The query permits: `tryAcquire` first; since 2.48.0 a user's read may then wait for one within its [ReadWait] (at most
     * [MAX_READ_WAITERS] waiting at once, [queryWaiters]) before the `429` — the background reconciler never waits.
     */
    internal val querySlots = Semaphore(queryPermits)

    /** Readers waiting for a query permit now (2.48.0): capped at [MAX_READ_WAITERS], like the ledger's queue. */
    internal val queryWaiters = AtomicInteger(0)

    /** A user's `/api/v1` read budget: one deadline from now (2.48.0). */
    internal fun userReadWait(): ReadWait = ReadWait(readSettings.waits.userMillis)

    /** A machine read's budget under `/integration/` (2.48.0, T-CR-12): its own lane in the ledger's queue. */
    internal fun integrationReadWait(): ReadWait = ReadWait(readSettings.waits.integrationMillis, ReadWaitLane.INTEGRATION)
    private val queryPermitCount = queryPermits

    /** The Errors report's shared check results (`EntityErrorChecks.kt`, SA-M2): one evaluation per revision and check set. */
    internal val errorChecksCache = ErrorChecksCache(queryClock)

    /** Queries refused for want of a permit since this instance was built (`EntityGraphRead.kt`'s `withParsedQuery`): telemetry only. */
    internal val queryRefusals = AtomicLong(0)

    /** The telemetry sampler's reading (`.claude/docs/observability.md` "Telemetry"): permits taken, refusals so far, the jq pool. */
    fun pressure(): EntityPressure =
        EntityPressure(queryPermitCount - querySlots.availablePermits, queryPermitCount, queryRefusals.get(), jq.poolStats())

    init {
        // The `entity-query` pool (QUERY_DISPATCHER, private to EntityGraphRead.kt) has exactly MAX_CONCURRENT_ENTITY_QUERIES threads: more
        // permits than threads would queue evaluations, each holding a decoded workspace.
        require(queryPermits in 1..MAX_CONCURRENT_ENTITY_QUERIES) { "queryPermits must be between 1 and $MAX_CONCURRENT_ENTITY_QUERIES" }
        require(workspaceDocumentBytes > 0) { "workspaceDocumentBytes must be positive" }
    }

    object Entities : UIntIdTable("entities") {
        // Case-folded identifier uniqueness PER BLUEPRINT is enforced by the partial unique
        // index uq_entities_blueprint_identifier_active (active rows only; V28) — a
        // soft-deleted entity frees its identifier within the same blueprint. FK to
        // blueprints.id (not the identifier), so a blueprint rename never touches entities.
        val blueprintId = reference("blueprint_id", BlueprintService.Blueprints)
        val identifier = varchar("identifier", length = MAX_ENTITY_IDENTIFIER_LENGTH)
        val title = varchar("title", length = MAX_ENTITY_TITLE_LENGTH)
        val icon = varchar("icon", length = MAX_ENTITY_ICON_LENGTH).nullable()
        // The JSON value EXACTLY as sent ("x" or ["x","y"]); NULL = absent. STORED (Direct/
        // absent ownership) — an Inherited blueprint's entities never write this column, and
        // effectiveTeam() computes what a caller sees instead (entities/EntityOwnership.kt).
        val team = text("team").nullable()
        // {properties, relations} as one blueprintJson document (the blueprints.definition
        // precedent).
        val document = text("document")
        val createdBy = reference("created_by", UserService.Users)
        val createdAt = long("created_at")
        val updatedAt = long("updated_at")
        val markedAsDeleted = bool("marked_as_deleted").default(false)
        // Source references & HTTP re-sync (2.9.0, V37 — the `catalog_files` envelope one level
        // down): the https URL of the entity's canonical remote copy; NULL = none set.
        val sourceUrl = varchar("source_url", length = MAX_FETCH_URL_LENGTH).nullable()
        // Epoch millis of the last HTTP->DB sync; 0 = never (the catalog_files.last_synced_at idiom).
        val lastSyncedAt = long("last_synced_at").default(0)
        // The request-shaped document snapshot taken at sync time — the sync modal's baseline. NULL = never synced.
        val syncedContent = text("synced_content").nullable()
        // Entity review (2.72.0, V65): epoch millis of the last review (a create, a change of a stored field, a kept-local sync or an
        // explicit mark), 0 = never; and who did it (null only for a row written without one). Status is computed from these, never stored.
        val lastReviewedAt = long("last_reviewed_at").default(0)
        val lastReviewedBy = reference("last_reviewed_by", UserService.Users).nullable()
    }

    /**
     * One global lock order — `blueprints` before `entities` (`.claude/docs/persistence.md`):
     * SHARE on `blueprints` (self-compatible; entity writers only ever serialize against EACH
     * OTHER, on `entities`) yet conflicting with a blueprint writer's SHARE ROW EXCLUSIVE, so an
     * entity is never validated against a definition mid-change nor attached to a blueprint
     * being deleted — via the shared [lockingTransaction] helper (`infra/db/Locking.kt`), which
     * executes [LOCK_BLUEPRINTS_SHARE] then [LOCK_ENTITIES_SHARE_ROW_EXCLUSIVE] in that fixed
     * order.
     */
    // The ONE place every entity write (create, update, sync, delete — and so every import row, bulk-change row, MCP write and
    // `_team`/`_user` write) passes through; `wakeAfterCommit` wakes the reconciler after the commit (a refusal and a 404 wake nothing).
    internal suspend fun <T> writeTransaction(block: suspend R2dbcTransaction.() -> T): T =
        wakeAfterCommit(onWriteCommitted, ::wroteNothing) {
            lockingTransaction(database, LOCK_BLUEPRINTS_SHARE, LOCK_ENTITIES_SHARE_ROW_EXCLUSIVE, block = block)
        }

    private fun wroteNothing(result: Any?): Boolean =
        (result is EntityUpdateResult && result.affected == 0) || (result is EntityDeleteResult && result.affected == 0) ||
            // A review mark changes nothing the conformance reconciler reads (2.72.0): never a wake.
            result is EntityReviewMarkResult

    internal fun active(): Op<Boolean> = Entities.markedAsDeleted eq false

    internal fun activeBlueprints(): Op<Boolean> = BlueprintService.Blueprints.markedAsDeleted eq false

    // The sanctioned cross-feature table reads (persistence.md): the creator's display fields
    // and the blueprint's identifier must come from the same transaction as the entity row.
    internal fun joined() = Entities
        .join(UserService.Users, JoinType.INNER, onColumn = Entities.createdBy, otherColumn = UserService.Users.id)
        .join(BlueprintService.Blueprints, JoinType.INNER, onColumn = Entities.blueprintId, otherColumn = BlueprintService.Blueprints.id)
        .join(reviewerAlias, JoinType.LEFT, onColumn = Entities.lastReviewedBy, otherColumn = reviewerAlias[UserService.Users.id])

    // Widened to internal (from private) so entities/EntityFilter.kt's team/blueprint filter
    // helpers — which need to read `.id`/`.definition` — can take it as a parameter; the ONE
    // deliberate crack in this class's otherwise-private state (`.claude/docs/persistence.md`).
    internal data class ActiveBlueprint(
        val id: UInt,
        val identifier: String,
        val title: String,
        val definition: BlueprintDefinition,
        /** Hierarchy identifier -> relation key (V34) — decoded from `blueprints.hierarchy_relations`. */
        val hierarchyRelations: Map<String, String>,
        /** Fill-in tiers (2.18.0, V44) — threaded through for the query engine; never read by validation or findings. */
        val tiers: BlueprintTiers,
        /** The blueprint's source reference (2.10.0, V38) — threaded through for `entities/EntityErrors.kt`'s `SOURCE_MISSING`. */
        val sourceUrl: String?,
    )

    internal suspend fun loadActiveBlueprints(budget: OntologyReadBudget? = null): List<ActiveBlueprint> =
        BlueprintService.Blueprints.selectAll().where { activeBlueprints() }
            .map {
                ActiveBlueprint(
                    it[BlueprintService.Blueprints.id].value,
                    it[BlueprintService.Blueprints.identifier],
                    it[BlueprintService.Blueprints.title],
                    decodeForRead<BlueprintDefinition>(it[BlueprintService.Blueprints.definition], budget),
                    blueprintJson.decodeFromString<Map<String, String>>(it[BlueprintService.Blueprints.hierarchyRelations]),
                    decodeTiers(it[BlueprintService.Blueprints.tiers]) ?: BlueprintTiers(),
                    it[BlueprintService.Blueprints.sourceUrl],
                )
            }
            .toList()

    /** Everything [toResponse] needs beyond one row's own columns — built once per call. */
    internal data class EntityContext(
        val blueprintsById: Map<UInt, ActiveBlueprint>,
        val definitionsByIdentifier: Map<String, BlueprintDefinition>,
        val snapshot: EntityLookupIndex,
        val jq: JqEvaluator,
        val now: Long,
    )

    /** One read of the active blueprints + `HIERARCHY` values as the validator's [QuerySchema] — no entity rows. */
    internal suspend fun loadQuerySchema(): QuerySchema {
        val graphBlueprintsByIdentifier = loadActiveBlueprints().associate {
            it.identifier to GraphBlueprint(it.identifier, it.title, it.definition, it.hierarchyRelations, it.tiers)
        }
        return QuerySchema(graphBlueprintsByIdentifier, loadActiveHierarchies())
    }

    /**
     * The active `HIERARCHY` dictionary values a `[:hierarchyId]` query edge type may name — a
     * sanctioned cross-feature table read of [DictionaryService.Entries] (`.claude/docs/
     * persistence.md`), run inside the SAME transaction as [graph]'s other reads (the
     * `blueprints/BlueprintService.kt` `hierarchyDictionaryPredicate`/`knownHierarchies`
     * precedent, which opens its own separate transaction — this one shares the caller's).
     */
    internal suspend fun loadActiveHierarchies(): Set<String> {
        val hierarchyDictionary = DictionaryService.Entries.dictionary eq Dictionary.HIERARCHY.name
        val active = DictionaryService.Entries.markedAsDeleted eq false
        return DictionaryService.Entries
            .selectAll()
            .where { hierarchyDictionary and active }
            .map { it[DictionaryService.Entries.value] }
            .toList()
            .toSet()
    }

    /**
     * `entities/EntityFilter.kt`'s [inheritedTeamMatches] access point into this class's private
     * read-set machinery — it only ever needs the resulting [RowLookup] to walk an Inherited
     * ownership path, never [EntitySnapshot]/[WorkspaceRow] themselves, so this ONE narrow
     * accessor is internal rather than [loadReadSet] (or its private return type) directly.
     * Every reader passes its reservation (REST and integration alike, 2.19.0): the lookup retains
     * decoded target skeletons while matching candidates, even though candidate full documents
     * are transient. A null reservation exempts only writers.
     */
    internal suspend fun rowLookupFor(
        definitions: Collection<BlueprintDefinition>,
        blueprintsByIdentifier: Map<String, ActiveBlueprint>,
        reservation: ReadLedger.Reservation? = null,
    ): RowLookup {
        val definitionsByIdentifier = blueprintsByIdentifier.mapValues { it.value.definition }
        val targets = narrowTargets(definitions, definitionsByIdentifier, computed = false)
        return loadReadSet(Op.FALSE, targets, blueprintsByIdentifier, reservation, TARGETS_ONLY_ADMISSION).snapshot.rowLookup
    }

    /** One entity row as [toResponse] needs it — decoded ONCE, before computed-property evaluation runs OUTSIDE the transaction. */
    internal data class RawEntity(
        val id: UInt,
        val blueprintId: UInt,
        val identifier: String,
        val title: String,
        val icon: String?,
        val document: EntityDocument,
        val storedTeam: JsonElement?,
        val createdBy: UInt,
        val creatorName: String,
        val creatorDeleted: Boolean,
        val createdAt: Long,
        val updatedAt: Long,
        val sourceUrl: String?,
        val lastSyncedAt: Long,
        val lastReviewedAt: Long = 0L,
        val reviewer: EntityReviewer? = null,
    )

    internal fun ResultRow.toRawEntity(budget: OntologyReadBudget? = null): RawEntity = RawEntity(
        id = this[Entities.id].value,
        blueprintId = this[Entities.blueprintId].value,
        identifier = this[Entities.identifier],
        title = this[Entities.title],
        icon = this[Entities.icon],
        document = decodeForRead(this[Entities.document], budget),
        storedTeam = this[Entities.team]?.let { blueprintJson.decodeFromString<JsonElement>(it) },
        createdBy = this[Entities.createdBy].value,
        creatorName = this[UserService.Users.name],
        creatorDeleted = this[UserService.Users.markedAsDeleted],
        createdAt = this[Entities.createdAt],
        updatedAt = this[Entities.updatedAt],
        sourceUrl = this[Entities.sourceUrl],
        lastSyncedAt = this[Entities.lastSyncedAt],
        lastReviewedAt = this[Entities.lastReviewedAt],
        reviewer = reviewerOf(),
    )

    /**
     * A plain function over an in-memory [RawEntity] (choice 1, `.claude/docs/persistence.md`):
     * `list`/`read`/`create` materialize [RawEntity] rows plus the [EntityContext] snapshot INSIDE
     * their transaction, then map them through this function AFTER it closes, so a pathological
     * jq expression or a large aggregation fan-out never pins a pooled R2DBC connection or the
     * entity write lock. (What a create does under its lock is the bounded identity lookups of the discovery —
     * no jq, no document decode, and for a blueprint with an INBOUND aggregation not even those: it loads the whole source rows, as
     * 2.68.0 did, and evaluates only here.) The effective team is computed FIRST — it feeds the response `team`
     * field, the jq calculation input, and every `$team` mirror/aggregation terminal alike.
     * `findings` is unchanged: computed against the STORED document, never the computed values.
     * `suspend` since v1.28.1: computed-property evaluation now runs on [JqEvaluator]'s bounded
     * pool ([JqEvaluator.evaluateBounded]) rather than blocking this coroutine's own thread.
     */
    private suspend fun toResponse(raw: RawEntity, context: EntityContext, budget: OntologyReadBudget? = null): EntityResponse {
        // A blueprint can only be deleted once its active entity count is 0 (BlueprintService.
        // delete), so any active entity's blueprint is guaranteed active here.
        val blueprint = context.blueprintsById[raw.blueprintId]
            ?: error("entity ${raw.id} references blueprint ${raw.blueprintId}, which is not active")
        val subject = computedSubjectOf(raw, blueprint, context.definitionsByIdentifier, context.snapshot.rowLookup)
        val effectiveTeamValue = subject.team
        val computed = computedProperties(
            subject, blueprint.definition, context.definitionsByIdentifier, context.snapshot, context.jq, context.now, budget,
        )
        return EntityResponse(
            id = raw.id,
            blueprint = blueprint.identifier,
            blueprintId = raw.blueprintId,
            identifier = raw.identifier,
            title = raw.title,
            icon = raw.icon,
            team = effectiveTeamValue,
            properties = JsonObject(raw.document.properties + computed),
            relations = raw.document.relations,
            findings = entityFindings(raw.document, blueprint.definition, context.snapshot.targetExists, raw.storedTeam)
                .also { budget?.retainFindings(it) },
            createdBy = raw.createdBy,
            creatorName = raw.creatorName,
            creatorDeleted = raw.creatorDeleted,
            createdAt = raw.createdAt,
            updatedAt = raw.updatedAt,
            sourceUrl = raw.sourceUrl,
            lastSyncedAt = raw.lastSyncedAt,
            lastReviewedAt = raw.lastReviewedAt,
            reviewerName = raw.reviewer?.name,
            reviewerDeleted = raw.reviewer?.deleted,
            reviewerServiceAccount = raw.reviewer?.serviceAccount,
        )
    }

    // The list/graph filter machinery — teamSelfMatch, teamPredicate, inheritedTeamMatches, the
    // `q` predicate, and the blueprint folded-lookup helpers — lives in `entities/EntityFilter.kt`
    // (the `catalog/CatalogFileFilter.kt` shape), called from [list]/[graph] below.

    internal data class Materialized<T>(val payload: T, val context: EntityContext)

    /**
     * `q` substring-matches identifier OR title; an unknown `blueprint` identifier is empty
     * (never a 404/400). Rows, totals, definitions, targets, revision, and the empty-page
     * revision fallback materialize inside ONE REPEATABLE READ transaction; computed properties
     * evaluate over them AFTER it closes (choice 1, `.claude/docs/persistence.md`).
     * `team` matches the EFFECTIVE team (v1.30.0): [inheritedTeamMatches] resolves the matching
     * Inherited entity ids from the SAME committed read first, then folds them into the ONE
     * SQL [predicate] via [teamPredicate] — `count()` and the page rows stay one shared
     * predicate, so `total`/paging never disagree with the Inherited half of the match.
     */
    suspend fun list(
        filter: EntityFilter,
        paging: PageRequest,
        budget: OntologyReadBudget? = null,
        wait: ReadWait = ReadWait.NONE,
    ): EntityListResult {
        val now = System.currentTimeMillis()
        try {
            return narrowReads.withNarrowFallback { narrow ->
                readLedger.withWaitingReservation(wait) { reservation ->
                    val attemptBudget = budget.forAttempt()
                    val materialized = ontologyReadTransaction(database) {
                        val activeBlueprints = loadActiveBlueprints(attemptBudget)
                        val blueprintsByIdentifier = activeBlueprints.associateBy { it.identifier }
                        val blueprintsById = activeBlueprints.associateBy { it.id }
                        val definitionsByIdentifier = activeBlueprints.associate { it.identifier to it.definition }
                        // The list filter is the ONE case-insensitive lookup (blueprint identifiers are
                        // unique case-insensitively); every other identifier-keyed map here (targetExists)
                        // stays byte-exact.
                        val blueprintsByIdentifierFolded = foldedByIdentifier(activeBlueprints)
                        val filterBlueprint = resolveBlueprintFilter(filter.blueprint, blueprintsByIdentifierFolded)
                        val unknownBlueprint = filter.blueprint != null && filterBlueprint == null

                        var predicate: Op<Boolean> = active()
                        filterBlueprint?.let { predicate = predicate and (Entities.blueprintId eq it.id) }
                        filter.rowPredicate()?.let { predicate = predicate and it }
                        if (filter.team != null && !unknownBlueprint) {
                            val candidates = filterBlueprint?.let { listOf(it) } ?: activeBlueprints
                            val inheritedIds = inheritedTeamMatches(filter.team, candidates, blueprintsByIdentifier, reservation)
                            predicate = predicate and teamPredicate(filter.team, blueprintsByIdentifierFolded, inheritedIds)
                        }

                        val total = if (unknownBlueprint) 0L else joined().selectAll().where { predicate }.count()
                        val (rows, revision) = entityPageRowsWithRevision(predicate, unknownBlueprint, paging, attemptBudget)
                        // REST bounds the page by row count; integration additionally caps decoded
                        // page documents with budget. The rows the response consults in OTHER blueprints
                        // (reference targets, ownership paths, computed paths) are what can scale across
                        // the workspace: loadResponseIndex fetches only those (narrow) or all of them.
                        val snapshot = loadResponseIndex(rows, activeBlueprints, reservation, narrowReads.limitsIf(narrow))
                        val context = EntityContext(blueprintsById, definitionsByIdentifier, snapshot, jq, now)
                        Materialized(Triple(rows, total, revision), context)
                    }
                    val (rows, total, revision) = materialized.payload
                    EntityListResult(rows.map { toResponse(it, materialized.context, attemptBudget) }, total, revision)
                }
            }
        } catch (cause: ReadBudgetExceeded) {
            throwReadBudgetHttp(cause, "entity")
        }
    }

    suspend fun read(id: UInt, budget: OntologyReadBudget? = null, wait: ReadWait = ReadWait.NONE): EntityResponse? {
        val now = System.currentTimeMillis()
        try {
            return narrowReads.withNarrowFallback { narrow ->
                readLedger.withWaitingReservation(wait) { reservation ->
                    val attemptBudget = budget.forAttempt()
                    // One REPEATABLE READ snapshot, as list: the row, the definitions and every row the answer consults agree.
                    val materialized = ontologyReadTransaction(database) {
                        val row = joined().selectAll().where { (Entities.id eq id) and active() }.singleOrNull()
                            ?: return@ontologyReadTransaction null
                        val activeBlueprints = loadActiveBlueprints(attemptBudget)
                        val raw = row.toRawEntity(attemptBudget)
                        val snapshot = loadResponseIndex(listOf(raw), activeBlueprints, reservation, narrowReads.limitsIf(narrow))
                        val context = EntityContext(
                            activeBlueprints.associateBy { it.id }, activeBlueprints.associate { it.identifier to it.definition },
                            snapshot, jq, now,
                        )
                        Materialized(raw, context)
                    } ?: return@withWaitingReservation null
                    toResponse(materialized.payload, materialized.context, attemptBudget)
                }
            }
        } catch (cause: ReadBudgetExceeded) {
            throwReadBudgetHttp(cause, "entity")
        }
    }

    /**
     * The read seam bulk import needs (`entities/EntityImport.kt`): active blueprint
     * definitions plus every active entity's identity, in ONE plain transaction (no write
     * lock — a snapshot read, the same posture as [graph]). [EntityImportSnapshot] resolves
     * relation/team/format targets BYTE-EXACT (the `targetExists` convention every other
     * snapshot in this file follows) and existing-row lookups case-insensitively (the
     * partial-unique-index convention).
     */
    suspend fun importSnapshot(requestIdentifiers: Collection<String> = emptyList()): EntityImportSnapshot = suspendTransaction(database) {
        val activeBlueprints = loadActiveBlueprints()
        val blueprints = activeBlueprints.map { EntityImportBlueprint(it.id, it.identifier, it.definition) }
        val documentBytesExpr = octetLength(Entities.document)
        val teamBytesExpr = octetLength(Entities.team)
        val foldedExpr = LowerCase(Entities.identifier)
        val rows = Entities
            .select(
                Entities.blueprintId, Entities.identifier, foldedExpr, Entities.id, Entities.updatedAt,
                documentBytesExpr, teamBytesExpr,
            )
            .where { active() }
            .map {
                ImportSnapshotRow(
                    it[Entities.blueprintId].value,
                    it[Entities.identifier],
                    it[foldedExpr],
                    it[Entities.id].value,
                    it[Entities.updatedAt],
                    (it.getOrNull(documentBytesExpr) ?: 0L) + (it.getOrNull(teamBytesExpr) ?: 0L),
                )
            }
            .toList()
        // The request's spellings folded by the DATABASE in this same transaction (`.claude/docs/persistence.md` "Identity folding").
        val distinctRequested = requestIdentifiers.distinct()
        val requestFolds = distinctRequested.zip(lowerByDatabase(distinctRequested)).toMap()
        val identifiersByBlueprint = rows.groupBy({ it.blueprintId }, { it.identifier to it.id })
        val storedFolds = rows.groupBy({ it.blueprintId }, { it.identifier to it.folded }).mapValues { it.value.toMap() }
        val countsByBlueprint = rows.groupingBy { it.blueprintId }.eachCount().mapValues { it.value.toLong() }
        val bytesById = rows.associate { it.id to it.bytes }
        val updatedAtById = rows.associate { it.id to it.updatedAt }
        EntityImportSnapshot(
            blueprints, identifiersByBlueprint, rows.size.toLong(), countsByBlueprint,
            documentBytes = rows.sumOf { it.bytes }, bytesById = bytesById, updatedAtById = updatedAtById,
            storedFolds = storedFolds, requestFolds = requestFolds,
        )
    }

    /**
     * One [importSnapshot] row's identity (and the database's fold of it), its write-version stamp ([Entities.updatedAt]) and its stored
     * document+team byte size — never the text (`.claude/docs/persistence.md`).
     */
    private data class ImportSnapshotRow(
        val blueprintId: UInt,
        val identifier: String,
        val folded: String,
        val id: UInt,
        val updatedAt: Long,
        val bytes: Long,
    )

    /**
     * The public create: the stored entity as a caller reads it (computed properties and findings included). The row is written by
     * [createRow]; the response index is loaded in the same transaction, BEFORE the insert (the snapshot the write was judged against
     * has never held the new row), and the computed properties evaluate after the commit.
     */
    suspend fun create(
        request: EntityRequest,
        callerId: UInt,
        source: SourceWrite = SourceWrite.FromRequest,
        kind: EntityWriteKind = EntityWriteKind.EDIT,
    ): EntityResponse {
        val created = createRow(request, callerId, source, kind, withResponse = true)
        val materialized = checkNotNull(created.materialized) { "a create asked for its response carries it" }
        return try {
            toResponse(materialized.payload, materialized.context)
        } catch (abandon: NarrowReadAbandoned) {
            // Never expected: the response asked for a key its discovery did not. The row IS committed, so it is answered by the ordinary
            // read (with its own whole-path fallback, and waiting for room like any user's read) instead of a 500.
            narrowReads.noteAbandon(abandon, NarrowSite.WRITE)
            read(created.id, wait = userReadWait()) ?: error("entity ${created.id} vanished after its create")
        }
    }

    /**
     * The import's create (2.69.0): the same write — caps, findings, row, history event, ontology revision, one locked transaction — but
     * nothing is read back or computed, because the import keeps only the id and the stamp the row carries ([WrittenEntity]).
     */
    internal suspend fun createStored(
        request: EntityRequest,
        callerId: UInt,
        source: SourceWrite,
        kind: EntityWriteKind,
    ): WrittenEntity {
        if (!narrowReads.enabled) {
            // The switch is off: exactly 2.68.0's import create — the public create, response and all, of which the import keeps the stamp.
            val response = create(request, callerId, source, kind)
            return WrittenEntity(response.id, response.updatedAt)
        }
        val created = createRow(request, callerId, source, kind, withResponse = false)
        return WrittenEntity(created.id, created.now)
    }

    /**
     * The workspace-wide document+team byte budget (2.4.0, `.claude/docs/persistence.md` "Entity
     * targets under concurrency (V28)"): `SUM(octet_length(document)) + SUM(octet_length(team))`
     * over active rows, read under the SAME V28 lock [checkCaps]/[update] already hold, so the
     * count is never stale mid-write. [replacingBytes] is the row's OWN current contribution
     * (already loaded by the caller) — a replace/update only grows the workspace by the
     * DIFFERENCE, so a shrinking edit frees room for a later create.
     */
    internal suspend fun checkDocumentByteBudget(incomingBytes: Long, replacingBytes: Long = 0L) {
        val documentSum = Sum(octetLength(Entities.document), LongColumnType())
        val teamSum = Sum(octetLength(Entities.team), LongColumnType())
        val row = Entities.select(documentSum, teamSum).where { active() }.singleOrNull()
            ?: error("an aggregate SELECT without GROUP BY must always answer exactly one row")
        requireByteRoom((row.getOrNull(documentSum) ?: 0L) + (row.getOrNull(teamSum) ?: 0L), incomingBytes, replacingBytes)
    }

    internal fun requireByteRoom(total: Long, incomingBytes: Long, replacingBytes: Long) {
        if (total - replacingBytes + incomingBytes > workspaceDocumentBytes) {
            throw BadRequestException("The entity workspace is full ($workspaceDocumentBytes bytes of documents)")
        }
    }

    /**
     * The findings a write is refused for: all of [after] (lazy: an untouched document is never judged), except (1) a write of a kind that [EntityWriteKind.leavesDocumentUntouched]
     * (a kept-local review, an unlink — 2.65.0), whose request [requireUnchangedDocument] already proved identical to the stored row, so
     * it is refused for none; and (2) a [EntityWriteKind.BULK_CLEAR_UNDECLARED] write whose [clear] key is STILL undeclared in the
     * CURRENT [definition] — the other documented exception to "every entity write is strict" (2.46.0) — which is refused only for
     * those the STORED state, [stored] (computed lazily, under the same lock and snapshot), did not already have. A key a blueprint
     * edit re-declared since the plan is judged strictly, like the ordinary CLEAR of a declared field.
     */
    private fun strictFindings(
        kind: EntityWriteKind,
        clear: UndeclaredClear?,
        definition: BlueprintDefinition,
        after: () -> List<EntityFinding>,
        stored: () -> List<EntityFinding>,
    ): List<EntityFinding> = when {
        kind.leavesDocumentUntouched -> emptyList()
        clear != null && clear.isUndeclaredIn(definition) -> newFindings(after(), stored())
        else -> after()
    }

    internal fun requireNoFindings(findings: List<EntityFinding>) {
        if (findings.isNotEmpty()) {
            throw EntityInvalidException(findings)
        }
    }

    /**
     * The create's write: the row, its CREATED history event, its first version and the ontology-revision bump, in the caller's locked
     * transaction —
     * kept here, beside the other sites that write `entities` (`EntityWriteSitesTest`), though the create itself (`EntityCreate.kt`)
     * lives in extension functions.
     */
    internal suspend fun storeCreated(
        request: EntityRequest,
        blueprint: ActiveBlueprint,
        document: EntityDocument,
        callerId: UInt,
        now: Long,
        source: SourceWrite,
        kind: EntityWriteKind,
    ): UInt {
        val id = insertRow(request, blueprint.id, document, callerId, now, source)
        val eventId = eventService.recordInTransaction(id, callerId, entityCreationEvent(blueprint.identifier, kind))
        // The first recorded state: always a version, no changed-field count (a creation has nothing before it).
        versionService.recordInTransaction(id, callerId, kind.versionOrigin(), changedFields = null, eventId = eventId, now = now)
        bumpOntologyRevision() // V39, ch.nokillswit.infra.db.OntologyRevision — one bump per committed write
        return id
    }

    private suspend fun insertRow(
        request: EntityRequest,
        blueprintId: UInt,
        document: EntityDocument,
        callerId: UInt,
        now: Long,
        source: SourceWrite,
    ): UInt {
        val (sourceUrlValue, lastSyncedAtValue, syncedContentValue) = when (source) {
            SourceWrite.FromRequest -> Triple(request.sourceUrl, 0L, null)
            // Keep only ever reaches create via an import row with NO batch sourceUrl:
            // requireNoDocumentSourceUrl guarantees request.sourceUrl == null on every such path.
            SourceWrite.Keep -> Triple(null, 0L, null)
            is SourceWrite.Synced -> Triple(source.sourceUrl, now, baselineJson(request, document))
            is SourceWrite.Reviewed -> reviewedIsEntityUpdateOnly()
        }
        return Entities.insert {
            it[Entities.blueprintId] = blueprintId
            it[identifier] = request.identifier
            it[title] = request.title
            it[icon] = request.icon
            it[team] = request.team?.let { team -> blueprintJson.encodeToString(team) }
            it[Entities.document] = blueprintJson.encodeToString(document)
            it[createdBy] = callerId
            it[createdAt] = now
            it[updatedAt] = now
            it[Entities.sourceUrl] = sourceUrlValue
            it[Entities.lastSyncedAt] = lastSyncedAtValue
            it[Entities.syncedContent] = syncedContentValue
            // A creation is a review (2.72.0, V65): by the acting user, an MCP write's service account included.
            it[lastReviewedAt] = now
            it[lastReviewedBy] = callerId
        }[Entities.id].value
    }

    /**
     * Row missing → affected 0 (the route's 404), decided BEFORE validation — the `LensService`/
     * `BlueprintService` order. `request.blueprint` must equal the stored row's blueprint
     * (400 otherwise: an entity never moves blueprints). An identifier rename cascades into
     * every OTHER active entity whose blueprint has a relation targeting THIS blueprint and
     * whose relation value names the old identifier, in this same locked transaction — plus,
     * when this entity's OWN blueprint is `_team`/`_user`, every OTHER active entity's `team`
     * column / `format: team|user` property values naming the old identifier (Phase 4).
     */
    suspend fun update(
        id: UInt,
        request: EntityRequest,
        actingUserId: UInt,
        source: SourceWrite = SourceWrite.FromRequest,
        expectedUpdatedAt: Long? = null,
        kind: EntityWriteKind = EntityWriteKind.EDIT,
        bulkId: String? = null,
        clear: UndeclaredClear? = null,
        expectedSourceUrl: String? = null,
    ): EntityUpdateResult = writeTransaction {
        val row = Entities.selectAll().where { (Entities.id eq id) and active() }.singleOrNull()
            ?: return@writeTransaction EntityUpdateResult(0, emptyList(), null)
        applyUpdate(id, row, request, actingUserId, source, expectedUpdatedAt, kind, bulkId, clear, expectedSourceUrl)
    }

    /**
     * The shared body of [update] and `entities/EntitySync.kt`'s `syncFromSource`, once the row
     * is known to exist: validation, the blueprint-immutability rule, the self-reference rename
     * rewrite, findings, and the rename cascade — parameterized only by [source] (the
     * `sourceUrl`/sync-stamp write policy, `.claude/docs/persistence.md` "V37") and by [expectedUpdatedAt],
     * the import's optional write-version expectation: compared against the row as read under the lock,
     * BEFORE any validation or mutation (the "cheap row checks first" posture of `entities/EntitySync.kt`),
     * and refused with [EntityStaleException]. Null = unguarded. [actingUserId] and [kind] decide the
     * history event the write mints in this same transaction (`entities/EntityEvents.kt` [replaceEvent]); [bulkId]
     * rides that event when the write is one row of a bulk change. [clear] names the key of a
     * [EntityWriteKind.BULK_CLEAR_UNDECLARED] write (required for exactly that kind): under the lock the request must be the stored
     * row minus that key ([UndeclaredClear.requirePureClear]) and the lenient findings gate applies only while the key is still undeclared.
     * The two document-untouched kinds ([EntityWriteKind.SYNC_KEPT_LOCAL], [EntityWriteKind.UNLINK], 2.65.0) require, under the same lock,
     * that the request IS the stored row ([requireUnchangedDocument]) and are then refused for no finding and no byte budget; the first
     * names its declined baseline through [SourceWrite.Reviewed] (whose reference must still be the stored one, else
     * `SourceReferenceConflictException`), the second must clear the reference (`request.sourceUrl == null`, [SourceWrite.FromRequest]).
     */
    internal suspend fun applyUpdate(
        id: UInt,
        row: ResultRow,
        request: EntityRequest,
        actingUserId: UInt,
        source: SourceWrite,
        expectedUpdatedAt: Long? = null,
        kind: EntityWriteKind = EntityWriteKind.EDIT,
        bulkId: String? = null,
        clear: UndeclaredClear? = null,
        expectedSourceUrl: String? = null,
    ): EntityUpdateResult {
        require((kind == EntityWriteKind.BULK_CLEAR_UNDECLARED) == (clear != null)) { "an undeclared clear names its key, and only it" }
        require((kind == EntityWriteKind.SYNC_KEPT_LOCAL) == (source is SourceWrite.Reviewed)) {
            "a kept-local review carries its baseline as SourceWrite.Reviewed, and only it"
        }
        require(kind != EntityWriteKind.UNLINK || (source == SourceWrite.FromRequest && request.sourceUrl == null)) {
            "an unlink clears the reference through the ordinary request reset"
        }
        if (expectedUpdatedAt != null && row[Entities.updatedAt] != expectedUpdatedAt) {
            throw EntityStaleException(STALE_CHANGED)
        }
        if (source is SourceWrite.Reviewed) requireExpectedSourceUrl(source.sourceUrl, row[Entities.sourceUrl])
        // The source sync's ownership rule (2.65.0): an unlink touches only an entity still linked to the location the user chose.
        if (expectedSourceUrl != null && row[Entities.sourceUrl] != expectedSourceUrl) throw EntityStaleException(STALE_CHANGED)
        validateEntityRequest(request) // re-checked service-side so direct callers stay guarded
        val activeBlueprints = loadActiveBlueprints()
        val blueprintsById = activeBlueprints.associateBy { it.id }
        val currentBlueprint = blueprintsById[row[Entities.blueprintId].value]
            ?: error("entity $id references a blueprint that is not active")
        if (request.blueprint != currentBlueprint.identifier) {
            throw BadRequestException("blueprint must be '${currentBlueprint.identifier}' and cannot be changed")
        }
        val storedState = row.toEventState()
        clear?.requirePureClear(storedState, request)
        if (kind.leavesDocumentUntouched) requireUnchangedDocument(storedState, request)
        val replacingBytes = row[Entities.document].toByteArray(Charsets.UTF_8).size.toLong() +
            (row[Entities.team]?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: 0L)
        // A document-untouched write stores the stored document itself: equal in content to the request (just proved), identical in bytes.
        var document = if (kind.leavesDocumentUntouched) storedState.document else request.toDocument()
        var team = if (kind.leavesDocumentUntouched) storedState.team else request.team
        val currentIdentifier = row[Entities.identifier]
        val renamed = currentIdentifier != request.identifier
        // A rename must also rewrite this SAME entity's own self-reference before validation:
        // the submitted document/team typically still names the OLD identifier (a client that
        // renamed the identifier field but forgot its own self-relation/team), and both the
        // synthetic self-match below and baseSnapshot's pre-rename read would otherwise let that
        // stale reference pass entityFindings and be stored unchanged.
        if (renamed) {
            document = withEntityTargetRenamed(
                document, currentBlueprint.definition, currentBlueprint.identifier, currentIdentifier, request.identifier,
            )
            systemFormatFor(currentBlueprint.identifier)?.let { format ->
                document = withFormatTargetRenamed(document, currentBlueprint.definition, format, currentIdentifier, request.identifier)
                if (format == "team") {
                    team = withTeamRenamed(team, currentIdentifier, request.identifier)
                }
            }
        }
        val now = System.currentTimeMillis()
        // Budgeted on the bytes that will actually be stored — AFTER the self-reference rewrite,
        // so a rename never drifts from what `octet_length` reports on the next write.
        if (!kind.leavesDocumentUntouched) checkDocumentByteBudget(documentByteSize(document, team).toLong(), replacingBytes)
        val definition = currentBlueprint.definition
        // The SELECT backing the targets runs before THIS row's identifier rename is written, so a self-blueprint relation naming the
        // row's own NEW identifier would be wrongly rejected; treat it as a synthetic self-match.
        requireNoFindings(
            judgeTargets(activeBlueprints, definition) { exists ->
                val targetExists: TargetExists = { targetBlueprint, entityId ->
                    (targetBlueprint == currentBlueprint.identifier && entityId == request.identifier) || exists(targetBlueprint, entityId)
                }
                strictFindings(kind, clear, definition, { entityFindings(document, definition, targetExists, team) }) {
                    entityFindings(storedState.document, definition, targetExists, storedState.team)
                }
            },
        )

        val finalRequest = request.copy(team = team, properties = document.properties, relations = document.relations)
        // Whether this write is a review (2.72.0, V65): decided per kind from the diff History records (the reference
        // left out), before the row is written, so the one UPDATE of `replaceRow` carries it and no write gains a statement.
        val contentChanges = entityChanges(storedState, finalRequest.toEventState(storedState.sourceUrl), currentBlueprint.definition)
        val reviewer = actingUserId.takeIf { kind.resetsReview(changed = !contentChanges.isEmpty) }
        val resolved = replaceRow(id, row, finalRequest, source, now, reviewer) ?: return EntityUpdateResult(0, emptyList(), null)
        // V39 — a PUT always bumps, even a byte-identical resubmission (updatedAt already does
        // the same unconditionally, `.claude/docs/persistence.md`'s "D2" rule); shared by
        // `update` and `entities/EntitySync.kt`'s `syncFromSource`, which both call this.
        bumpOntologyRevision()

        val cascaded = if (renamed) {
            val cause = CascadeCause(id, currentBlueprint.identifier, currentIdentifier, request.identifier)
            cascadeRename(activeBlueprints, cause, actingUserId)
        } else {
            emptyList()
        }
        recordReplaceHistory(
            ReplaceHistory(id, actingUserId, kind, source is SourceWrite.Synced, bulkId, now, cascaded.size),
            storedState,
            finalRequest.toEventState(resolved.sourceUrl),
            currentBlueprint.definition,
        )
        return EntityUpdateResult(1, cascaded, if (renamed) currentIdentifier else null, updatedAt = now)
    }

    /** What one replace needs to mint its history entry and its version (the same transaction as the row write). */
    private class ReplaceHistory(
        val id: UInt,
        val actingUserId: UInt,
        val kind: EntityWriteKind,
        val synced: Boolean,
        val bulkId: String?,
        val now: Long,
        val cascadedCount: Int,
    )

    /**
     * The History entry of a replace ([replaceEvent]) and, if and only if a stored field changed ([versionChangedFields]), its version: a
     * no-op PUT, a reorder of object keys, a `sourceUrl`-only change and a kept-local/unlink write store none. The entry may be absent
     * where a version is not: a pure reorder of a scalar list, or an empty list replacing an absent value on a declared property (or the
     * reverse), changes the stored document but not History's diff.
     */
    private suspend fun recordReplaceHistory(
        write: ReplaceHistory,
        before: EntityEventState,
        after: EntityEventState,
        definition: BlueprintDefinition,
    ) {
        val changes = entityChanges(before, after, definition)
        val eventId = replaceEvent(write.kind, write.synced, changes, write.cascadedCount, write.bulkId)
            ?.let { eventService.recordInTransaction(write.id, write.actingUserId, it) }
        val changedFields = versionChangedFields(before, after)
        if (changedFields > 0) {
            versionService.recordInTransaction(write.id, write.actingUserId, write.kind.versionOrigin(), changedFields, eventId, write.now)
        }
    }

    /**
     * Rewrites every OTHER active entity referencing [oldIdentifier] within
     * [blueprintIdentifier]; returns "blueprint/identifier" strings. For an ordinary blueprint,
     * the candidate set stays scoped to REFERRER blueprints (a relation targeting
     * [blueprintIdentifier]) — the phase-2 shape. For `_team`/`_user` (Phase 4), the `team`
     * column and `format: team|user` property values can live on ANY entity regardless of its
     * own blueprint's relations, so the scan widens to every active entity.
     */
    private suspend fun cascadeRename(
        activeBlueprints: List<ActiveBlueprint>,
        cause: CascadeCause,
        actingUserId: UInt,
    ): List<String> {
        val blueprintIdentifier = cause.blueprint
        val oldIdentifier = cause.from
        val newIdentifier = cause.to
        val excludingId = cause.entityId
        val format = systemFormatFor(blueprintIdentifier)
        val candidateBlueprintIds =
            if (format != null) activeBlueprints.map { it.id } else referrerBlueprintIds(activeBlueprints, blueprintIdentifier)
        if (candidateBlueprintIds.isEmpty()) return emptyList()
        val blueprintsById = activeBlueprints.associateBy { it.id }
        val now = System.currentTimeMillis()
        val cascaded = mutableListOf<String>()
        // The renamed row itself is never a cascade candidate: its own self-references are rewritten
        // in [update] before validation, and counting it here would inflate the audited `cascaded`.
        candidateEntities(candidateBlueprintIds).filter { it[Entities.id].value != excludingId }.forEach { candidate ->
            val candidateBlueprint = blueprintsById.getValue(candidate[Entities.blueprintId].value)
            val candidateDocument = blueprintJson.decodeFromString<EntityDocument>(candidate[Entities.document])
            val storedTeam = candidate[Entities.team]?.let { blueprintJson.decodeFromString<JsonElement>(it) }
            val relationHit = blueprintIdentifier to oldIdentifier in entityTargets(candidateDocument, candidateBlueprint.definition)
            val teamHit = format == "team" && storedTeam != null && oldIdentifier in teamValues(storedTeam)
            val formatHit = format != null && oldIdentifier in formatTargets(candidateDocument, candidateBlueprint.definition, format)
            if (!relationHit && !teamHit && !formatHit) return@forEach

            var newDocument = candidateDocument
            if (relationHit) {
                newDocument = withEntityTargetRenamed(
                    newDocument, candidateBlueprint.definition, blueprintIdentifier, oldIdentifier, newIdentifier,
                )
            }
            if (formatHit) {
                newDocument = withFormatTargetRenamed(newDocument, candidateBlueprint.definition, format!!, oldIdentifier, newIdentifier)
            }
            val newTeam = if (teamHit) withTeamRenamed(storedTeam, oldIdentifier, newIdentifier) else storedTeam
            Entities.update({ Entities.id eq candidate[Entities.id] }) {
                it[document] = blueprintJson.encodeToString(newDocument)
                it[team] = newTeam?.let { t -> blueprintJson.encodeToString(t) }
                it[updatedAt] = now
            }
            val (beforeState, afterState) = cascadeStates(candidate, candidateDocument, storedTeam, newDocument, newTeam)
            val rewritten = entityChanges(beforeState, afterState, candidateBlueprint.definition)
            val candidateId = candidate[Entities.id].value
            val eventId = eventService.recordInTransaction(candidateId, actingUserId, cascadeEvent(rewritten, cause))
            // A referrer is written only on a hit, which always changes a stored reference; the count is the same predicate anyway.
            val changedFields = versionChangedFields(beforeState, afterState)
            if (changedFields > 0) {
                versionService.recordInTransaction(candidateId, actingUserId, EntityVersionOrigin.CASCADE, changedFields, eventId, now)
            }
            cascaded += "${candidateBlueprint.identifier}/${candidate[Entities.identifier]}"
        }
        return cascaded
    }

    private fun referrerBlueprintIds(activeBlueprints: List<ActiveBlueprint>, targetIdentifier: String): List<UInt> =
        activeBlueprints
            .filter { targetIdentifier in it.definition.relations.values.map { relation -> relation.target } }
            .map { it.id }

    private suspend fun candidateEntities(blueprintIds: List<UInt>): List<ResultRow> =
        Entities.selectAll().where { (Entities.blueprintId inList blueprintIds) and active() }.toList()

    /**
     * Referrers = other active entities naming this one through a relation targeting this
     * blueprint, plus — for `_team`/`_user` (Phase 4) — the `team` column / `format: team|user`
     * property values; a self-reference never blocks. [expectedUpdatedAt] (2.65.0, the source sync's delete of a missing entity) is the
     * write-version the caller read: compared against the row under the lock BEFORE the referrer scan and refused with
     * [EntityStaleException] when it moved; null = unguarded, exactly as before. [expectedSourceUrl] likewise guards the reference.
     */
    suspend fun delete(
        id: UInt,
        actingUserId: UInt,
        expectedUpdatedAt: Long? = null,
        expectedSourceUrl: String? = null,
    ): EntityDeleteResult = writeTransaction {
        val row = Entities.selectAll().where { (Entities.id eq id) and active() }.singleOrNull()
            ?: return@writeTransaction EntityDeleteResult(0, null, null)
        if (expectedUpdatedAt != null && row[Entities.updatedAt] != expectedUpdatedAt) throw EntityStaleException(STALE_CHANGED)
        // [expectedSourceUrl] (2.65.0): the source sync deletes only an entity still linked to ITS location (else the same STALE).
        if (expectedSourceUrl != null && row[Entities.sourceUrl] != expectedSourceUrl) throw EntityStaleException(STALE_CHANGED)
        val activeBlueprints = loadActiveBlueprints()
        val blueprintsById = activeBlueprints.associateBy { it.id }
        val blueprintId = row[Entities.blueprintId].value
        val blueprint = blueprintsById[blueprintId] ?: error("entity $id references blueprint $blueprintId, which is not active")
        val identifier = row[Entities.identifier]
        val referrers = findReferrers(id, activeBlueprints, blueprintsById, blueprint.identifier, identifier)
        if (referrers.isNotEmpty()) {
            val target = "${blueprint.identifier}/$identifier"
            throw EntityReferencedException(target, referrers)
        }
        val affected = Entities.update({ (Entities.id eq id) and active() }) { it[markedAsDeleted] = true }
        if (affected > 0) {
            eventService.recordInTransaction(id, actingUserId, entityDeletionEvent())
            // The versions of a deleted entity are unreachable (the History 404 rule) and would only grow the table: removed with it.
            versionService.purgeInTransaction(id)
            bumpOntologyRevision() // V39
        }
        EntityDeleteResult(affected, blueprint.identifier, identifier)
    }

    private suspend fun findReferrers(
        id: UInt,
        activeBlueprints: List<ActiveBlueprint>,
        blueprintsById: Map<UInt, ActiveBlueprint>,
        blueprintIdentifier: String,
        identifier: String,
    ): List<String> {
        val format = systemFormatFor(blueprintIdentifier)
        val candidateBlueprintIds =
            if (format != null) activeBlueprints.map { it.id } else referrerBlueprintIds(activeBlueprints, blueprintIdentifier)
        if (candidateBlueprintIds.isEmpty()) return emptyList()
        return Entities.selectAll()
            .where { (Entities.blueprintId inList candidateBlueprintIds) and active() and (Entities.id neq id) }
            .toList()
            .mapNotNull { candidate -> referrerLabel(candidate, blueprintsById, blueprintIdentifier, identifier, format) }
    }

    private fun referrerLabel(
        candidate: ResultRow,
        blueprintsById: Map<UInt, ActiveBlueprint>,
        blueprintIdentifier: String,
        identifier: String,
        format: String?,
    ): String? {
        val candidateBlueprint = blueprintsById.getValue(candidate[Entities.blueprintId].value)
        val candidateDocument = blueprintJson.decodeFromString<EntityDocument>(candidate[Entities.document])
        val relationHit = blueprintIdentifier to identifier in entityTargets(candidateDocument, candidateBlueprint.definition)
        val storedTeam = candidate[Entities.team]?.let { blueprintJson.decodeFromString<JsonElement>(it) }
        val teamHit = format == "team" && storedTeam != null && identifier in teamValues(storedTeam)
        val formatHit = format != null && identifier in formatTargets(candidateDocument, candidateBlueprint.definition, format)
        if (!relationHit && !teamHit && !formatHit) return null
        return "${candidateBlueprint.identifier}/${candidate[Entities.identifier]}"
    }
}
