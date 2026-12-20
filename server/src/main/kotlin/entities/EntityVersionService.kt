package ch.nokillswit.entities

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.infra.concurrency.MAX_READ_WAITERS
import ch.nokillswit.infra.concurrency.READ_RETRY_AFTER_SECONDS
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.acquireWithin
import ch.nokillswit.infra.concurrency.throwReadBudgetHttp
import ch.nokillswit.infra.db.octetLength
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.applyPaging
import ch.nokillswit.users.UserService
import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.json.JsonElement
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import java.util.concurrent.atomic.AtomicInteger
import org.slf4j.LoggerFactory

val EntityVersionServiceKey = AttributeKey<EntityVersionService>("EntityVersionService")

/** The sortable field of the timeline; `id` (the tiebreaker `parsePaging` appends) is the same number, unique within an entity. */
internal val ENTITY_VERSION_SORT_FIELDS: Set<String> = setOf("version")

/**
 * The version recorder: ONE constant-text statement per stored version (the prepared-statement cache rule), written in the entity
 * write's own transaction. `?` in order: the History entry's id (NULL when the write minted none), the acting user, the write's
 * instant, the origin, the changed-field count (NULL for a first recorded state), the entity id, and the number of versions kept.
 *
 * The content is copied INSIDE PostgreSQL from the row the write just stored, so the newest version always equals the stored row (as JSON
 * values: a PUT that only reorders object keys stores none) and no document crosses the wire a second time. The number is `MAX + 1`
 * (one primary-key probe) — stable and never reused, because the
 * newest version of an active entity is never removed (the prune below keeps it, the administrator's delete refuses it) and entity
 * writers are serialized by the V28 lock. The second CTE prunes by number window: a version goes once `kept` newer numbers exist, an
 * index range on the primary key, usually empty. Data-modifying CTEs run to completion on one snapshot whether or not they are
 * referenced. No returned row means the entity row was not there.
 */
internal const val RECORD_ENTITY_VERSION_SQL = """
    WITH ins AS (
        INSERT INTO entity_versions (entity_id, version, event_id, created_by, created_at, origin, changed_fields,
                                     identifier, title, icon, team, document)
        SELECT e.id,
               COALESCE((SELECT MAX(v.version) FROM entity_versions v WHERE v.entity_id = e.id), 0) + 1,
               CAST(? AS integer), CAST(? AS integer), CAST(? AS bigint), CAST(? AS varchar), CAST(? AS integer),
               e.identifier, e.title, e.icon, e.team, e.document
          FROM entities e
         WHERE e.id = CAST(? AS integer)
        RETURNING entity_id, version
    ), pruned AS (
        DELETE FROM entity_versions old
         USING ins
         WHERE old.entity_id = ins.entity_id
           AND old.version <= ins.version - CAST(? AS integer)
    )
    SELECT version FROM ins
"""

/**
 * The entity version store (2.70.0, V64; `.claude/docs/persistence.md` "Entity versions"): [recordInTransaction] and
 * [purgeInTransaction] ride the entity writes of [EntityService] (same transaction, so a failure here rolls the whole write back); the
 * timeline [list], one version's [readBody] and the ADMIN's permanent [delete] of one old version are its reads and its only other
 * write. [kept] is `entityVersions.kept` (`ENTITY_VERSIONS_KEPT`), boot-checked to [MIN_ENTITY_VERSIONS_KEPT]..[MAX_ENTITY_VERSIONS_KEPT].
 */
class EntityVersionService(
    private val database: R2dbcDatabase,
    val kept: Int = DEFAULT_ENTITY_VERSIONS_KEPT,
    /** The process-wide read ledger one stored version is admitted through ([readBody]). */
    internal val readLedger: ReadLedger = ReadLedger(),
    /** How many field histories ([listWithField]) may run in the database at once — a test seam ([MAX_CONCURRENT_FIELD_HISTORIES]). */
    fieldPermits: Int = MAX_CONCURRENT_FIELD_HISTORIES,
) {
    /**
     * The field history's places (2.71.0): the projection costs the DATABASE a read and parse of every stored version of the entity
     * (the JVM holds nothing), so only [fieldPermits] run at once; the next waits within its [ReadWait] (at most [MAX_READ_WAITERS]
     * waiting, [fieldWaiters]) before the `429` — the heavy reads' own permit-then-wait-then-`429` shape (`EntityGraphRead.kt`'s
     * `acquireQuerySlot`), on a pool of its own so a field history never takes a query evaluation's place.
     */
    internal val fieldSlots = Semaphore(fieldPermits)
    internal val fieldWaiters = AtomicInteger(0)

    init {
        require(fieldPermits >= 1) { "fieldPermits must be at least 1" }
        require(kept in MIN_ENTITY_VERSIONS_KEPT..MAX_ENTITY_VERSIONS_KEPT) {
            "entityVersions.kept must be between $MIN_ENTITY_VERSIONS_KEPT and $MAX_ENTITY_VERSIONS_KEPT"
        }
    }

    /**
     * `entity_versions` (V64). A hard-delete table by design (`persistence.md`): the retention window, an ADMIN's deletion of one
     * version and the entity's own deletion remove rows; [recordInTransaction] is the only writer of new ones.
     */
    object EntityVersions : Table("entity_versions") {
        val entityId = reference("entity_id", EntityService.Entities)
        val version = integer("version")
        val eventId = uinteger("event_id").nullable()
        val createdBy = reference("created_by", UserService.Users).nullable()
        val createdAt = long("created_at")
        val origin = varchar("origin", length = ORIGIN_COLUMN_LENGTH)
        val changedFields = integer("changed_fields").nullable()
        val identifier = varchar("identifier", length = MAX_ENTITY_IDENTIFIER_LENGTH)
        val title = varchar("title", length = MAX_ENTITY_TITLE_LENGTH)
        val icon = varchar("icon", length = MAX_ENTITY_ICON_LENGTH).nullable()
        val team = text("team").nullable()
        val document = text("document")

        override val primaryKey = PrimaryKey(entityId, version)
    }

    /**
     * Stores the entity's CURRENT row as its next version, in the write's transaction, and prunes the versions that fell out of the
     * window. [eventId] is the History entry the same write minted (null when it minted none); [changedFields] is
     * [versionChangedFields] (null for a first recorded state). The row must already be written: the copy is taken from it.
     */
    internal suspend fun recordInTransaction(
        entityId: UInt,
        byUserId: UInt,
        origin: EntityVersionOrigin,
        changedFields: Int?,
        eventId: UInt?,
        now: Long,
    ) {
        require(changedFields == null || changedFields >= 1) { "a version's changed-field count is at least 1" }
        val args: List<Pair<IColumnType<*>, Any?>> = listOf(
            IntegerColumnType() to eventId?.toInt(),
            IntegerColumnType() to byUserId.toInt(),
            LongColumnType() to now,
            VarCharColumnType(ORIGIN_COLUMN_LENGTH) to origin.name,
            IntegerColumnType() to changedFields,
            IntegerColumnType() to entityId.toInt(),
            IntegerColumnType() to kept,
        )
        val stored = TransactionManager.current().exec(RECORD_ENTITY_VERSION_SQL.trimIndent(), args, StatementType.SELECT) { row ->
            checkNotNull(row.get(0, Int::class.javaObjectType))
        }?.toList().orEmpty()
        // No row = the entity row is not there: nothing to copy. Throwing rolls the whole write back (a version is part of the write).
        check(stored.size == 1) { "entity $entityId has no row to store a version of" }
    }

    /**
     * Removes every version of [entityId], in the entity's deletion transaction: they are unreachable (the History 404 rule) from then
     * on.
     */
    internal suspend fun purgeInTransaction(entityId: UInt) {
        EntityVersions.deleteWhere { EntityVersions.entityId eq entityId }
    }

    /**
     * The entity's versions, newest first by default: count and rows on one predicate in one transaction, the acting user's display
     * fields from a LEFT JOIN (BASELINE has no actor). It selects no `team` and no `document` column — no content, so no reservation.
     */
    suspend fun list(entityId: UInt, paging: PageRequest): EntityVersionListResult = suspendTransaction(database) {
        val v = EntityVersions
        val users = UserService.Users
        val entities = EntityService.Entities
        val active = v.join(entities, JoinType.INNER, onColumn = v.entityId, otherColumn = entities.id)
        val onlyActive = (v.entityId eq entityId) and (entities.markedAsDeleted eq false)
        val total = active.select(v.version).where { onlyActive }.count()
        val rows = active.join(users, JoinType.LEFT, onColumn = v.createdBy, otherColumn = users.id)
            .select(v.version, v.createdAt, v.origin, v.changedFields, v.eventId, v.createdBy, users.name, users.markedAsDeleted,
                users.serviceAccount)
            .where { onlyActive }
            .applyPaging(paging.withoutIdTiebreaker(), mapOf("version" to v.version))
            .map { row ->
                val actor = row[v.createdBy]?.value
                EntityVersionSummary(
                    version = row[v.version],
                    createdAt = row[v.createdAt],
                    origin = originOf(row[v.origin], entityId, row[v.version]),
                    changedFields = row[v.changedFields],
                    eventId = row[v.eventId],
                    userId = actor,
                    userName = actor?.let { row.getOrNull(users.name) },
                    userDeleted = actor?.let { row.getOrNull(users.markedAsDeleted) },
                    userServiceAccount = actor?.let { row.getOrNull(users.serviceAccount) },
                )
            }
            .toList()
        EntityVersionListResult(rows, total)
    }

    /**
     * The timeline of [list] with [field]'s value in each version (2.71.0, `GET …/versions?field=`): one statement projects the field
     * inside the database ([FIELD_HISTORY_SQL]), at most [FIELD_VALUE_MAX_CHARS] characters per row, so it reads no whole document and
     * reserves nothing (the ledger rule's bounded SQL-side projection exception, `security.md`).
     */
    suspend fun listWithField(
        entityId: UInt,
        paging: PageRequest,
        field: EntityVersionField,
        wait: ReadWait = ReadWait.NONE,
    ): EntityVersionListResult {
        val descending = paging.sort.firstOrNull { it.name == "version" }?.descending ?: false
        if (!acquireFieldSlot(wait)) {
            log.info("field history refused: all places are taken")
            throw TooManyRequestsException("Too many field histories are being read — retry shortly", READ_RETRY_AFTER_SECONDS)
        }
        try {
            return fieldHistoryPage(database, entityId, field, paging.pageSize, (paging.page - 1).toLong() * paging.pageSize, descending)
        } finally {
            fieldSlots.release()
        }
    }

    /** Takes a field-history place at once, or waits for one within what is left of [wait]; false when none came (the `429`). */
    internal suspend fun acquireFieldSlot(wait: ReadWait): Boolean = fieldSlots.acquireWithin(wait, fieldWaiters)

    /** The version each History entry of the entity stored, for the versions still stored: one statement (2.71.0; [versionsByEvent]). */
    suspend fun versionsByEvent(entityId: UInt): Map<UInt, Int> = versionsByEvent(database, entityId)

    /**
     * The JSON text of `GET …/versions/{n}`, or null when that version is not (or no longer) stored — a `404` that reserved nothing.
     * One version holds up to a whole document (256 KiB), so it is admitted through the one [ReadLedger] (`.claude/docs/security.md`
     * "Whole-workspace content reads are admitted through the one read ledger"), the `ConformanceService.readRuleBody` shape: the stored
     * size is read first as a scalar (never the text), [ENTITY_VERSION_READ_RATIO] times it is reserved, the row is read and decoded,
     * any growth over the reserved size is charged, and the response is ENCODED inside the reservation. A refusal is the ledger's
     * `429` (with `Retry-After`).
     */
    suspend fun readBody(entityId: UInt, version: Int): String? = admitVersion(entityId, version) { reservation ->
        val (response, readSize) = suspendTransaction(database) { readVersion(entityId, version) } ?: return@admitVersion null
        // Drawn from what the reservation prepaid; only a row that grew since the size read reserves on top.
        reservation.charge(readSize * ENTITY_VERSION_READ_RATIO)
        blueprintJson.encodeToString(EntityVersionResponse.serializer(), response)
    }

    /**
     * Runs [block] inside the reservation that admits ONE stored version's content (see [readBody]; 2.78.0 shares it with the restore):
     * null, reserving nothing, when the entity or the version is not there; a refusal is the ledger's `429`.
     */
    internal suspend fun <T : Any> admitVersion(entityId: UInt, version: Int, block: suspend (ReadLedger.Reservation) -> T?): T? {
        val size = suspendTransaction(database) {
            val v = EntityVersions
            val entities = EntityService.Entities
            val documentBytes = octetLength(v.document)
            val teamBytes = octetLength(v.team)
            v.join(entities, JoinType.INNER, onColumn = v.entityId, otherColumn = entities.id)
                .select(documentBytes, teamBytes)
                .where { (v.entityId eq entityId) and (v.version eq version) and (entities.markedAsDeleted eq false) }.singleOrNull()
                ?.let { (it.getOrNull(documentBytes) ?: 0L) + (it.getOrNull(teamBytes) ?: 0L) }
        } ?: return null
        return readLedger.open().use { reservation ->
            try {
                reservation.reserve(size * ENTITY_VERSION_READ_RATIO)
                block(reservation)
            } catch (cause: ReadBudgetExceeded) {
                throwReadBudgetHttp(cause, "entity")
            }
        }
    }

    /** One stored version's content, read in the CALLER's transaction under its [admitVersion] (the restore); null when not stored. */
    internal suspend fun contentInTransaction(entityId: UInt, version: Int): EntityVersionContent? {
        val v = EntityVersions
        val row = v.select(v.identifier, v.title, v.icon, v.team, v.document)
            .where { (v.entityId eq entityId) and (v.version eq version) }.singleOrNull() ?: return null
        val (document, team) = decodeStored(row[v.document], row[v.team], entityId, version)
        return EntityVersionContent(row[v.identifier], row[v.title], row[v.icon], team, document)
    }

    /** The number of the entity's newest version, in the caller's transaction: every active entity has one (V64). */
    internal suspend fun newestInTransaction(entityId: UInt): Int {
        val newest = EntityVersions.version.max()
        return checkNotNull(EntityVersions.select(newest).where { EntityVersions.entityId eq entityId }.singleOrNull()?.get(newest)) {
            "entity $entityId has no stored version"
        }
    }

    private suspend fun readVersion(entityId: UInt, version: Int): Pair<EntityVersionResponse, Long>? {
        val v = EntityVersions
        val users = UserService.Users
        val entities = EntityService.Entities
        val documentBytes = octetLength(v.document)
        val teamBytes = octetLength(v.team)
        val row = v.join(entities, JoinType.INNER, onColumn = v.entityId, otherColumn = entities.id)
            .join(users, JoinType.LEFT, onColumn = v.createdBy, otherColumn = users.id)
            .select(v.columns + users.name + users.markedAsDeleted + users.serviceAccount + documentBytes + teamBytes)
            .where { (v.entityId eq entityId) and (v.version eq version) and (entities.markedAsDeleted eq false) }
            .singleOrNull() ?: return null
        val actor = row[v.createdBy]?.value
        val (document, team) = decodeStored(row[v.document], row[v.team], entityId, version)
        val response = EntityVersionResponse(
            version = row[v.version],
            createdAt = row[v.createdAt],
            origin = originOf(row[v.origin], entityId, version),
            changedFields = row[v.changedFields],
            eventId = row[v.eventId],
            userId = actor,
            userName = actor?.let { row.getOrNull(users.name) },
            userDeleted = actor?.let { row.getOrNull(users.markedAsDeleted) },
            userServiceAccount = actor?.let { row.getOrNull(users.serviceAccount) },
            identifier = row[v.identifier],
            title = row[v.title],
            icon = row[v.icon],
            team = team,
            properties = document.properties,
            relations = document.relations,
        )
        return response to ((row.getOrNull(documentBytes) ?: 0L) + (row.getOrNull(teamBytes) ?: 0L))
    }

    /**
     * An ADMIN's permanent deletion of ONE old version (2.70.0): a plain transaction — no table lock, no ontology-revision bump, no
     * reconciler wake (nothing the ontology read model sees changed). Safe without a lock because a version that is not the newest
     * can never become it. The newest version is refused ([EntityVersionDeleteOutcome.Newest]): it equals the stored row, so deleting
     * it would remove nothing and let `MAX + 1` hand its number out again. A repeated delete finds no row: not found.
     */
    suspend fun delete(entityId: UInt, version: Int): EntityVersionDeleteOutcome = suspendTransaction(database) {
        val entities = EntityService.Entities
        val blueprints = BlueprintService.Blueprints
        val entity = entities.join(blueprints, JoinType.INNER, onColumn = entities.blueprintId, otherColumn = blueprints.id)
            .select(entities.identifier, blueprints.identifier)
            .where { (entities.id eq entityId) and (entities.markedAsDeleted eq false) }
            .singleOrNull() ?: return@suspendTransaction EntityVersionDeleteOutcome.NotFound
        val newest = EntityVersions.version.max()
        val newestStored = EntityVersions.select(newest).where { EntityVersions.entityId eq entityId }.singleOrNull()?.get(newest)
        when {
            newestStored == null || version > newestStored -> EntityVersionDeleteOutcome.NotFound
            version == newestStored -> EntityVersionDeleteOutcome.Newest
            else -> {
                val removed = EntityVersions.deleteWhere { (EntityVersions.entityId eq entityId) and (EntityVersions.version eq version) }
                // Zero: a gap (an earlier delete, or the retention window) or a concurrent delete won.
                if (removed == 0) {
                    EntityVersionDeleteOutcome.NotFound
                } else {
                    EntityVersionDeleteOutcome.Deleted(entity[blueprints.identifier], entity[entities.identifier])
                }
            }
        }
    }

    /** `id` (the tiebreaker `parsePaging` appends) IS the version here: drop it rather than order by the same column twice. */
    private fun PageRequest.withoutIdTiebreaker(): PageRequest = copy(sort = sort.filterNot { it.name == "id" })

    /**
     * Decodes a stored version's document and team. A text that no longer decodes (a migration that rewrote `entities.document` and left
     * the versions behind, `persistence.md` "Entity versions") fails the one read with a `500` whose message and log carry the entity id,
     * the version and the exception CLASS only: the serialization failure's own message quotes the input, which is document text.
     */
    private fun decodeStored(document: String, team: String?, entityId: UInt, version: Int): Pair<EntityDocument, JsonElement?> =
        try {
            blueprintJson.decodeFromString<EntityDocument>(document) to team?.let { blueprintJson.decodeFromString<JsonElement>(it) }
        } catch (ignored: IllegalArgumentException) {
            // Named `ignored` on purpose: the failure is deliberately NOT chained (its message quotes the stored text); only its class
            // travels.
            throw EntityVersionUnreadableException(entityId, version, ignored.javaClass.name)
        }
}

/** What a stored version holds of the entity: everything but its metadata and, by design, the source reference. */
internal class EntityVersionContent(
    val identifier: String,
    val title: String,
    val icon: String?,
    val team: JsonElement?,
    val document: EntityDocument,
)

/** A stored version that cannot be decoded: ids and the failure's class only, no cause attached (its message would quote the text). */
internal class EntityVersionUnreadableException(entityId: UInt, version: Int, causeClass: String) :
    IllegalStateException("stored version $version of entity $entityId cannot be decoded ($causeClass)")

private val log = LoggerFactory.getLogger("ch.nokillswit.entities.EntityVersions")

private const val ORIGIN_COLUMN_LENGTH = 20

/** Field histories ([EntityVersionService.listWithField]) that may run in the database at once; the next waits, then the `429`. */
const val MAX_CONCURRENT_FIELD_HISTORIES = 2

/**
 * The Kotlin enum is the whitelist for `entity_versions.origin` (no CHECK): this release writes only its constants. A row a NEWER build
 * wrote with an origin this one does not know must not fail the whole timeline, and the contract's enum is closed, so it is reported
 * as [EntityVersionOrigin.EDIT] ("an ordinary create or save", the one origin that claims nothing about an import, a sync or a rename
 * cascade); the row is named in the log by its ids, never by the stored text.
 */
internal fun originOf(stored: String, entityId: UInt, version: Int): EntityVersionOrigin =
    EntityVersionOrigin.entries.firstOrNull { it.name == stored } ?: EntityVersionOrigin.EDIT.also {
        log.warn("entity version {} of entity {} has an origin this build does not know; reporting EDIT", version, entityId)
    }
