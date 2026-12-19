package ch.nokillswit.entityquery

import ch.nokillswit.infra.db.lockingTransaction
import ch.nokillswit.users.UserService
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.stringParam
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

val SavedEntityQueryServiceKey = AttributeKey<SavedEntityQueryService>("SavedEntityQueryService")

/**
 * A mutation's authorization verdict, decided inside the mutation's own transaction — the
 * `lenses/LensService.kt` [ch.nokillswit.lenses.LensMutationResult] shape verbatim: an absent,
 * soft-deleted, or foreign PRIVATE saved query is uniformly [NOT_FOUND] (a private query's
 * existence is itself the secret), while a foreign PUBLIC one — visible in everyone's list
 * anyway — gets the honest [FORBIDDEN_PUBLIC] → 403.
 */
enum class SavedEntityQueryMutationResult { OK, NOT_FOUND, FORBIDDEN_PUBLIC }

/**
 * A creator mutation's verdict plus whether the same transaction cleared the row's ADMIN check
 * flag (V60: going PRIVATE, a non-admin rename or text change, or the delete clears it) — the
 * route's audit line says so — and the flag the row carries AFTER the write ([check], false for a
 * delete). [checkCleared] and [check] are only ever true with [SavedEntityQueryMutationResult.OK].
 */
data class SavedEntityQueryMutationOutcome(
    val result: SavedEntityQueryMutationResult,
    val checkCleared: Boolean = false,
    val check: Boolean = false,
)

/**
 * The verdict of the ADMIN check-flag write, in the route's answer order after the guard.
 * [CHANGED_SINCE_REVIEW] is the marking admin's `expectedUpdatedAt` no longer matching the stored row (SA-M1): the
 * row was edited after the admin read it, so the reviewed text is not the text that would be evaluated.
 */
enum class SavedEntityQueryCheckResult { CHANGED, UNCHANGED, NOT_FOUND, NOT_PUBLIC, CHANGED_SINCE_REVIEW }

/** [SavedEntityQueryService.setCheck]'s answer: the verdict plus the row's `updatedAt` as it stood (0 if unknown), for the audit. */
data class SavedEntityQueryCheckOutcome(val result: SavedEntityQueryCheckResult, val updatedAt: Long = 0)

/**
 * `LOCK TABLE entity_queries IN ROW EXCLUSIVE MODE` — the first statement of the creator's PUT and DELETE (and the one the
 * `setCheck` cap lock conflicts with): see the lock-order note on [SavedEntityQueryService.setCheck].
 */
private const val LOCK_ENTITY_QUERIES_ROW_EXCLUSIVE = "LOCK TABLE entity_queries IN ROW EXCLUSIVE MODE"
private const val LOCK_ENTITY_QUERIES_SHARE_ROW_EXCLUSIVE = "LOCK TABLE entity_queries IN SHARE ROW EXCLUSIVE MODE"

/**
 * The own-or-PUBLIC visibility predicate every saved-query reader shares — extracted from
 * [SavedEntityQueryService.list] (2.5.0 — `entities/EntityErrors.kt`'s Errors report is the
 * second caller, a sanctioned cross-feature table read of [SavedEntityQueryService.EntityQueries]
 * that needs the SAME rule without going through [SavedEntityQueryService.list]'s own
 * transaction/DTO shape). A top-level function, not a class member: it needs no service
 * instance, only the table object itself.
 */
internal fun savedQueriesVisibleTo(callerId: UInt): Op<Boolean> {
    val active = SavedEntityQueryService.EntityQueries.markedAsDeleted eq false
    return active and (
        (SavedEntityQueryService.EntityQueries.visibility eq SavedEntityQueryVisibility.PUBLIC.name) or
            (SavedEntityQueryService.EntityQueries.createdBy eq callerId)
        )
}

class SavedEntityQueryService(private val database: R2dbcDatabase) {
    object EntityQueries : UIntIdTable("entity_queries") {
        // Per-owner case-folded name uniqueness is enforced by the partial unique index
        // uq_entity_queries_owner_name_active (active rows only; V35), so a soft-deleted row
        // frees its name. Exposed table defs are query-only (not DDL), so no `.uniqueIndex()`.
        val name = varchar("name", length = MAX_SAVED_ENTITY_QUERY_NAME_LENGTH)
        val visibility = varchar("visibility", length = 10)
        val query = text("query")

        // The ADMIN check flag (V60): always PUBLIC (a table CHECK), at most MAX_ERROR_CHECKS active.
        val isCheck = bool("is_check").default(false)
        val createdBy = reference("created_by", UserService.Users)
        val createdAt = long("created_at")
        val updatedAt = long("updated_at")
        val markedAsDeleted = bool("marked_as_deleted").default(false)
    }

    private fun active(): Op<Boolean> = EntityQueries.markedAsDeleted eq false

    // The sanctioned cross-feature table read (see persistence.md): the creator's display
    // fields must come from the same transaction as the saved-query rows, so the users table
    // is joined directly instead of calling UserService (which would open a second transaction).
    private fun joined() = EntityQueries.join(
        UserService.Users,
        JoinType.INNER,
        onColumn = EntityQueries.createdBy,
        otherColumn = UserService.Users.id,
    )

    private fun ResultRow.toResponse() = SavedEntityQuery(
        id = this[EntityQueries.id].value,
        name = this[EntityQueries.name],
        visibility = SavedEntityQueryVisibility.valueOf(this[EntityQueries.visibility]),
        query = this[EntityQueries.query],
        check = this[EntityQueries.isCheck],
        createdBy = this[EntityQueries.createdBy].value,
        creatorName = this[UserService.Users.name],
        creatorDeleted = this[UserService.Users.markedAsDeleted],
        createdAt = this[EntityQueries.createdAt],
        updatedAt = this[EntityQueries.updatedAt],
    )

    /**
     * Every saved query the caller may see: their own (both visibilities) plus everyone's
     * PUBLIC ones — name-ordered case-insensitively (id as deterministic tiebreaker), unpaged
     * (the labels/lenses posture: a personal-plus-curated scale).
     */
    suspend fun list(callerId: UInt): List<SavedEntityQuery> = suspendTransaction(database) {
        joined().selectAll()
            .where { savedQueriesVisibleTo(callerId) }
            .orderBy(EntityQueries.name.lowerCase() to SortOrder.ASC, EntityQueries.id to SortOrder.ASC)
            .map { it.toResponse() }
            .toList()
    }

    /**
     * Creates a saved query, refusing with a `400` when the caller already has [MAX_SAVED_ENTITY_QUERIES_PER_USER] ACTIVE ones.
     * The count and the insert are ONE atomic step: `SHARE ROW EXCLUSIVE` on the table (self-conflicting, so two concurrent creates —
     * of any users — queue; the `LabelService.create` / [setCheck] cap idiom) is taken before the count, and READ COMMITTED lets the
     * second one see the first one's committed row. The lock is the FIRST statement and no row lock is held before it, so it follows the
     * lock order documented on [setCheck]: the creator's PUT/DELETE (`ROW EXCLUSIVE` first) and the check flag (`SHARE ROW EXCLUSIVE`)
     * conflict with it before any of them holds a row — no cycle. Validation runs first (a malformed request is a `400` of its own and
     * takes no lock); a user above the cap is only refused here, never in [update] or [delete]. The refusal is the typed
     * [SavedEntityQueryLimitException] (`400`, `urn:toadie:saved-query-limit`); a duplicate active name of the caller wins over it
     * as a `409`.
     */
    suspend fun create(request: SavedEntityQueryRequest, callerId: UInt): SavedEntityQuery {
        // Re-checked service-side so direct callers stay guarded.
        validateSavedEntityQueryRequest(request)
        return lockingTransaction(database, LOCK_ENTITY_QUERIES_SHARE_ROW_EXCLUSIVE) {
            val owned = EntityQueries.selectAll().where { active() and (EntityQueries.createdBy eq callerId) }.count()
            // Order at the cap: a name the caller already holds (case-folded, the unique index's own comparison) is still the `409` —
            // the insert below hits the index and the ordinary mapping answers — so a client that relies on it (the sample loader) is
            // told "exists", never "full".
            if (owned >= MAX_SAVED_ENTITY_QUERIES_PER_USER && !callerHoldsName(callerId, request.name)) {
                throw SavedEntityQueryLimitException()
            }
            val now = System.currentTimeMillis()
            val id = EntityQueries.insert {
                it[name] = request.name
                it[visibility] = request.visibility.name
                it[query] = request.query
                it[createdBy] = callerId
                it[createdAt] = now
                it[updatedAt] = now
            }[EntityQueries.id].value
            joined().selectAll().where { EntityQueries.id eq id }.map { it.toResponse() }.singleOrNull()
                ?: error("saved entity query $id vanished between insert and read-back")
        }
    }

    /**
     * Whole-row replace (name, visibility, AND query text — overwrite, rename, and the
     * visibility flip are all this one PUT). Creator-only; see [SavedEntityQueryMutationResult]
     * for the disclosure split. The ADMIN check flag (V60) is NOT writable here: it survives the
     * replace only while the row stays PUBLIC and either NEITHER the name NOR the text changes or the
     * creator is an ADMIN ([callerIsAdmin]) — otherwise it is cleared in this same transaction and
     * the outcome says so (the name is what the Errors report prints on every matched entity's row,
     * so a rename changes what the finding says exactly as a text change changes what it matches).
     * The table lock comes before the row lock: see the lock-order note on [setCheck].
     */
    suspend fun update(
        id: UInt,
        request: SavedEntityQueryRequest,
        callerId: UInt,
        callerIsAdmin: Boolean,
    ): SavedEntityQueryMutationOutcome = lockingTransaction(database, LOCK_ENTITY_QUERIES_ROW_EXCLUSIVE) {
        // Verdict BEFORE sanitize/validation — 403/404 wins over 400 (the convention
        // everywhere); the route deliberately does NOT pre-sanitize/pre-validate the PUT
        // for the same reason (sanitizing could itself throw a 400).
        val stored = lockedRow(id)
        val verdict = verdictOf(stored, callerId)
        if (verdict != SavedEntityQueryMutationResult.OK) return@lockingTransaction SavedEntityQueryMutationOutcome(verdict)
        val sanitized = sanitizedSavedEntityQueryRequest(request)
        validateSavedEntityQueryRequest(sanitized)
        val clearsCheck = stored != null && stored.isCheck &&
            !(
                sanitized.visibility == SavedEntityQueryVisibility.PUBLIC &&
                    ((sanitized.query == stored.query && sanitized.name == stored.name) || callerIsAdmin)
                )
        EntityQueries.update({ (EntityQueries.id eq id) and active() }) {
            it[name] = sanitized.name
            it[visibility] = sanitized.visibility.name
            it[query] = sanitized.query
            if (clearsCheck) it[isCheck] = false
            // Strictly after the row's previous stamp, even inside one millisecond: the check mark's `expectedUpdatedAt` guard (SA-M1)
            // must tell two edits apart.
            it[updatedAt] = maxOf(System.currentTimeMillis(), (stored?.updatedAt ?: 0) + 1)
        }
        SavedEntityQueryMutationOutcome(
            SavedEntityQueryMutationResult.OK,
            checkCleared = clearsCheck,
            check = stored != null && stored.isCheck && !clearsCheck,
        )
    }

    /**
     * Soft delete; a check loses its flag in the same statement (the report must never read a deleted row's flag). Same
     * table-then-row lock order as [update].
     */
    suspend fun delete(id: UInt, callerId: UInt): SavedEntityQueryMutationOutcome =
        lockingTransaction(database, LOCK_ENTITY_QUERIES_ROW_EXCLUSIVE) {
            val stored = lockedRow(id)
            val verdict = verdictOf(stored, callerId)
            if (verdict != SavedEntityQueryMutationResult.OK) return@lockingTransaction SavedEntityQueryMutationOutcome(verdict)
            EntityQueries.update({ (EntityQueries.id eq id) and active() }) {
                it[markedAsDeleted] = true
                it[isCheck] = false
            }
            SavedEntityQueryMutationOutcome(SavedEntityQueryMutationResult.OK, checkCleared = stored?.isCheck == true)
        }

    /**
     * ADMIN-only (the route guards it) idempotent set/clear of the check flag on any PUBLIC row —
     * the creator is irrelevant. The table lock (the `ConversionMappingService.create` cap idiom)
     * serialises concurrent marks so the [MAX_ERROR_CHECKS] cap holds; the row lock inside it
     * orders the write against a creator's concurrent PUT/DELETE (which locks the same row), so the
     * `is_check -> PUBLIC` table CHECK can never fire.
     *
     * **Lock order (A1).** `SHARE ROW EXCLUSIVE` conflicts with the `ROW EXCLUSIVE` every UPDATE takes, so a creator who held the
     * row lock and then reached its UPDATE while this transaction held the table lock and waited for that row would deadlock
     * (`40P01`, a `500`). The creator's PUT and DELETE therefore take `ROW EXCLUSIVE` on the table FIRST
     * ([LOCK_ENTITY_QUERIES_ROW_EXCLUSIVE]): the two sides now conflict before either holds a row, so whichever arrives
     * second waits holding nothing.
     *
     * Order: an unknown, deleted, or another user's PRIVATE row is [SavedEntityQueryCheckResult.NOT_FOUND]; marking a
     * PRIVATE row is [SavedEntityQueryCheckResult.NOT_PUBLIC] (clearing one is a no-op: it can carry no flag); marking a row
     * whose `updatedAt` is not [expectedUpdatedAt] is [SavedEntityQueryCheckResult.CHANGED_SINCE_REVIEW] (SA-M1: the admin
     * marks the text they reviewed, never one swapped in between — a null expectation never matches); a full registry throws a
     * `400`. Setting the value a row already has is [SavedEntityQueryCheckResult.UNCHANGED] — never refused for the cap or
     * the expectation, never audited.
     */
    suspend fun setCheck(id: UInt, check: Boolean, expectedUpdatedAt: Long?, callerId: UInt): SavedEntityQueryCheckOutcome =
        lockingTransaction(database, LOCK_ENTITY_QUERIES_SHARE_ROW_EXCLUSIVE) {
            val stored = EntityQueries.selectAll()
                .where { (EntityQueries.id eq id) and savedQueriesVisibleTo(callerId) }
                .forUpdate()
                .map { it.toStored() }
                .singleOrNull()
            val result = when {
                stored == null -> SavedEntityQueryCheckResult.NOT_FOUND
                stored.isCheck == check -> SavedEntityQueryCheckResult.UNCHANGED
                !check -> {
                    EntityQueries.update({ (EntityQueries.id eq id) and active() }) { it[isCheck] = false }
                    SavedEntityQueryCheckResult.CHANGED
                }
                stored.visibility != SavedEntityQueryVisibility.PUBLIC.name -> SavedEntityQueryCheckResult.NOT_PUBLIC
                stored.updatedAt != expectedUpdatedAt -> SavedEntityQueryCheckResult.CHANGED_SINCE_REVIEW
                else -> {
                    if (EntityQueries.selectAll().where { active() and (EntityQueries.isCheck eq true) }.count() >= MAX_ERROR_CHECKS) {
                        throw BadRequestException("The check registry is full ($MAX_ERROR_CHECKS checks)")
                    }
                    EntityQueries.update({ (EntityQueries.id eq id) and active() }) { it[isCheck] = true }
                    SavedEntityQueryCheckResult.CHANGED
                }
            }
            SavedEntityQueryCheckOutcome(result, stored?.updatedAt ?: 0)
        }

    /** Whether [callerId] has an ACTIVE query named [name], compared case-folded in SQL like `uq_entity_queries_owner_name_active`. */
    private suspend fun callerHoldsName(callerId: UInt, name: String): Boolean = EntityQueries.selectAll()
        .where {
            active() and (EntityQueries.createdBy eq callerId) and (EntityQueries.name.lowerCase() eq stringParam(name).lowerCase())
        }
        .count() > 0

    /** The columns a mutation verdict and the check-flag rules read, from one row-locking SELECT. */
    private data class StoredRow(
        val createdBy: UInt,
        val name: String,
        val visibility: String,
        val query: String,
        val isCheck: Boolean,
        val updatedAt: Long,
    )

    private fun ResultRow.toStored() = StoredRow(
        createdBy = this[EntityQueries.createdBy].value,
        name = this[EntityQueries.name],
        visibility = this[EntityQueries.visibility],
        query = this[EntityQueries.query],
        isCheck = this[EntityQueries.isCheck],
        updatedAt = this[EntityQueries.updatedAt],
    )

    /** The active row [id], locked FOR UPDATE so a concurrent check-flag write waits for this mutation (and vice versa). */
    private suspend fun lockedRow(id: UInt): StoredRow? = EntityQueries.selectAll()
        .where { (EntityQueries.id eq id) and active() }
        .forUpdate()
        .map { it.toStored() }
        .singleOrNull()

    /** One read deciding the mutation's fate — see [SavedEntityQueryMutationResult] for the split. */
    private fun verdictOf(row: StoredRow?, callerId: UInt): SavedEntityQueryMutationResult = when {
        row == null -> SavedEntityQueryMutationResult.NOT_FOUND
        row.createdBy == callerId -> SavedEntityQueryMutationResult.OK
        row.visibility == SavedEntityQueryVisibility.PUBLIC.name -> SavedEntityQueryMutationResult.FORBIDDEN_PUBLIC
        else -> SavedEntityQueryMutationResult.NOT_FOUND
    }
}
