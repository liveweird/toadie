package ch.nokillswit.integration

import ch.nokillswit.conformance.LOCK_CONFORMANCE_RULES
import ch.nokillswit.conformance.restampRechecksClearedBy
import ch.nokillswit.conformance.withdrawRechecksStampedBy
import ch.nokillswit.infra.db.lockingTransaction
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.applyPaging
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.users.MAX_NAME_LENGTH
import ch.nokillswit.users.SERVICE_ACCOUNT_EMAIL_DOMAIN
import ch.nokillswit.users.UserService
import ch.nokillswit.users.discardedServiceAccountPasswordHash
import ch.nokillswit.users.insertServiceAccountInTransaction
import io.ktor.util.AttributeKey
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable
import org.jetbrains.exposed.v1.r2dbc.*
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

const val INTEGRATION_API_KEY_PREFIX = "toadie_int_"
private val keyRandom = SecureRandom()

/** 256 bits of random entropy, URL-safe and returned once. */
internal fun generateApiKey(): String = INTEGRATION_API_KEY_PREFIX +
    Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(keyRandom::nextBytes))

val IntegrationClientServiceKey = AttributeKey<IntegrationClientService>("IntegrationClientService")

/** The authenticated machine identity behind an integration API key (see integration/Integration.kt). */
data class IntegrationClientPrincipal(
    val clientId: UInt,
    val name: String,
    val scope: IntegrationScope,
    val serviceUserId: UInt?,
    /** A bound `report` key's check ids (2.45.0); null = unbound (every other scope, and a `report` key created before V58). */
    val checkIds: Set<String>? = null,
    /** A `report` key whose results an administrator discounted (V59): its rows are stored but ignored by the record heads. */
    val resultsDiscounted: Boolean = false,
)

/**
 * The user a non-`read` client's writes are attributed to: a `write` key's MCP entity writes, a `rules` key's
 * conformance pushes (`conformance_rules.pushed_by`). Every client carries one regardless of scope (see
 * [IntegrationClientService.create]); only the scopes that write are expected to ever use it.
 */
fun IntegrationClientPrincipal.writerId(): UInt =
    checkNotNull(serviceUserId) { "integration client $clientId has no paired service account" }

enum class RevokeOutcome { REVOKED, NOT_FOUND, ALREADY_REVOKED }

/** [IntegrationClientService.revoke]'s result: the outcome plus the client's paired service
 *  account id (null for a pre-V42 row that never got one), so the route can audit it without a
 *  second read. */
data class RevokeResult(val outcome: RevokeOutcome, val serviceUserId: UInt?)

/** What an edit of a client's check ids or discount flag did. */
enum class ClientEditOutcome { CHANGED, UNCHANGED, NOT_FOUND, NOT_REPORT, REVOKED }

/**
 * [IntegrationClientService.setCheckIds]'s result: the outcome, the stored list before and after (sorted, null = unbound) and the
 * client's service account for the audit.
 */
data class CheckIdsChange(
    val outcome: ClientEditOutcome,
    val before: List<String>? = null,
    val after: List<String>? = null,
    val serviceUserId: UInt? = null,
)

/** [IntegrationClientService.setResultsDiscount]'s result: the outcome and the client's service account for the audit. */
data class ResultsDiscountChange(val outcome: ClientEditOutcome, val serviceUserId: UInt? = null)

private val checkIdsSerializer = ListSerializer(String.serializer())

private fun encodeCheckIds(checkIds: List<String>): String = Json.encodeToString(checkIdsSerializer, checkIds)

private fun decodeCheckIds(stored: String?): List<String>? = stored?.let { Json.decodeFromString(checkIdsSerializer, it) }

/** SHA-256 hex digest — the at-rest form of every API key. No bcrypt work factor needed:
 *  keys contain 256 bits of server-generated randomness, not human-chosen secrets. */
internal fun apiKeyHash(rawKey: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(rawKey.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/**
 * Admin-managed technical identities for the read-only integration API (v2.7.0).
 * A client holds exactly one immutable key: create → shown once, revoke → terminal
 * (`revoked_at` is the removal — no update/delete; see migration V36). The paginated
 * registry retains revoked rows for administrators to inspect.
 */
class IntegrationClientService(val database: R2dbcDatabase) {
    object IntegrationClients : UIntIdTable("integration_clients") {
        val name = varchar("name", length = 100)
        val keyHash = varchar("key_hash", length = 64)
        val createdBy = reference("created_by", UserService.Users)
        val createdAt = long("created_at")
        val lastUsedAt = long("last_used_at").nullable()
        val revokedAt = long("revoked_at").nullable()
        val scope = varchar("scope", length = 10)
        val serviceUserId = reference("service_user_id", UserService.Users).nullable()
        /** V58: a `report` key's sorted JSON array of check ids; NULL = unrestricted (or not a `report` key). */
        val checkIds = text("check_ids").nullable()
        /** V59: when a `report` key's results were discounted; NULL = counted. */
        val resultsDiscountedAt = long("results_discounted_at").nullable()
    }

    /** The result of [create]: the new client's id, its one-time plaintext key, and the
     *  paired service account (V41) every client owns regardless of scope. */
    data class IntegrationClientCreated(val id: UInt, val apiKey: String, val serviceUserId: UInt)

    /**
     * Inserts the client AND its paired service account in one transaction — three statements,
     * since the service account's email embeds the client's own id: the client row (inserted
     * as `read` with `service_user_id` NULL, the one state the V42 CHECK permits without a
     * service user), the service account (name = the client's own, email
     * `integration-client-<clientId>@toadie.invalid`), then ONE update setting the requested
     * scope, `service_user_id` and (V58, a `report` key only) the check ids together, so `write` never
     * exists without its service user nor a bound key without its scope. A `report` key MUST carry
     * 1..50 check ids ([validatedClientCheckIds], a `400` before any statement).
     * The service account's discarded password is hashed with bcrypt BEFORE the transaction
     * opens ([discardedServiceAccountPasswordHash]'s own contract) so the CPU-bound hash never
     * runs while this create holds a pooled connection.
     */
    suspend fun create(
        name: String,
        createdBy: UInt,
        scope: IntegrationScope = IntegrationScope.READ,
        checkIds: List<String>? = null,
    ): IntegrationClientCreated {
        validateIntegrationClientName(name)
        val storedCheckIds = validatedClientCheckIds(scope, checkIds)?.let(::encodeCheckIds)
        val serviceAccountPasswordHash = discardedServiceAccountPasswordHash()
        return suspendTransaction(database) {
            val rawKey = generateApiKey()
            val record = IntegrationClients.insert {
                it[IntegrationClients.name] = name
                it[keyHash] = apiKeyHash(rawKey)
                it[IntegrationClients.createdBy] = createdBy
                it[createdAt] = System.currentTimeMillis()
                it[IntegrationClients.scope] = IntegrationScope.READ.name.lowercase()
            }
            val clientId = record[IntegrationClients.id].value
            val serviceUserId = insertServiceAccountInTransaction(
                name = name.take(MAX_NAME_LENGTH),
                email = "integration-client-$clientId@$SERVICE_ACCOUNT_EMAIL_DOMAIN",
                passwordHash = serviceAccountPasswordHash,
            )
            IntegrationClients.update({ IntegrationClients.id eq clientId }) {
                it[IntegrationClients.scope] = scope.name.lowercase()
                it[IntegrationClients.serviceUserId] = serviceUserId
                it[IntegrationClients.checkIds] = storedCheckIds
            }
            IntegrationClientCreated(id = clientId, apiKey = rawKey, serviceUserId = serviceUserId)
        }
    }

    suspend fun read(id: UInt): IntegrationClientResponse? = suspendTransaction(database) {
        joined().where { IntegrationClients.id eq id }.map { it.toResponse() }.singleOrNull()
    }

    suspend fun list(paging: PageRequest): IntegrationClientListResponse = suspendTransaction(database) {
        val total = IntegrationClients.selectAll().count()
        val items = joined().applyPaging(paging, mapOf("id" to IntegrationClients.id))
            .map { it.toResponse() }.toList()
        paging.toPage(items, total)
    }

    suspend fun revoke(id: UInt): RevokeResult = suspendTransaction(database) {
        // Keep the whole row: a `map { it[revokedAt] }.singleOrNull()` would fold the
        // legitimate "exists with NULL revoked_at" case into "missing".
        val row = IntegrationClients.selectAll()
            .where { IntegrationClients.id eq id }
            .singleOrNull()
            ?: return@suspendTransaction RevokeResult(RevokeOutcome.NOT_FOUND, serviceUserId = null)
        val serviceUserId = row[IntegrationClients.serviceUserId]?.value
        if (row[IntegrationClients.revokedAt] != null) {
            return@suspendTransaction RevokeResult(RevokeOutcome.ALREADY_REVOKED, serviceUserId)
        }
        // Conditional on the flag so a concurrent revoke loses cleanly: the second caller's
        // update matches zero rows and answers 409 instead of double-stamping (checkup #30, A-L1).
        val updated = IntegrationClients.update({
            (IntegrationClients.id eq id) and IntegrationClients.revokedAt.isNull()
        }) {
            it[IntegrationClients.revokedAt] = System.currentTimeMillis()
        }
        if (updated == 0) return@suspendTransaction RevokeResult(RevokeOutcome.ALREADY_REVOKED, serviceUserId)
        // Soft-delete the paired service account (V41) in the SAME transaction. Pre-V42 rows
        // (migrated with no service_user_id) skip this — nothing to delete.
        serviceUserId?.let { accountId ->
            UserService.Users.update({ UserService.Users.id eq accountId }) {
                it[UserService.Users.markedAsDeleted] = true
            }
        }
        RevokeResult(RevokeOutcome.REVOKED, serviceUserId)
    }

    /**
     * Replaces a live `report` key's check ids (2.45.0, V58): the row is locked, so two edits serialise and the audited before/after are
     * truthful. [checkIds] is validated here as well as in the route; an unchanged list writes nothing ([ClientEditOutcome.UNCHANGED]).
     * A client that is not a `report` key, or is revoked, is refused ([ClientEditOutcome.NOT_REPORT], [ClientEditOutcome.REVOKED]).
     */
    suspend fun setCheckIds(id: UInt, checkIds: List<String>): CheckIdsChange {
        val after = requireReportCheckIds(checkIds)
        return suspendTransaction(database) {
            val row = IntegrationClients.selectAll().where { IntegrationClients.id eq id }.forUpdate().singleOrNull()
                ?: return@suspendTransaction CheckIdsChange(ClientEditOutcome.NOT_FOUND)
            val serviceUserId = row[IntegrationClients.serviceUserId]?.value
            val before = decodeCheckIds(row[IntegrationClients.checkIds])
            when {
                row[IntegrationClients.scope] != IntegrationScope.REPORT.name.lowercase() ->
                    CheckIdsChange(ClientEditOutcome.NOT_REPORT, before, null, serviceUserId)
                row[IntegrationClients.revokedAt] != null -> CheckIdsChange(ClientEditOutcome.REVOKED, before, null, serviceUserId)
                before == after -> CheckIdsChange(ClientEditOutcome.UNCHANGED, before, after, serviceUserId)
                else -> {
                    IntegrationClients.update({ IntegrationClients.id eq id }) { it[IntegrationClients.checkIds] = encodeCheckIds(after) }
                    CheckIdsChange(ClientEditOutcome.CHANGED, before, after, serviceUserId)
                }
            }
        }
    }

    /**
     * Sets ([discounted]) or clears a `report` key's results discount (2.45.0, V59). Valid on a live or a revoked key; the result rows
     * themselves are never touched. A no-op is [ClientEditOutcome.UNCHANGED]; a client that is not a `report` key is
     * [ClientEditOutcome.NOT_REPORT].
     *
     * It runs under `LOCK_CONFORMANCE_RULES`, the lock a runner's result batch judges and stores under (the first lock either takes; the
     * client row's `FOR UPDATE` comes after it, and no path takes them the other way round), so a batch either committed before the
     * discount or reads the flag. Setting it also asks again for every re-check the key's decisive results cleared
     * ([restampRechecksClearedBy], in the same transaction): the discounted result no longer answers it.
     */
    suspend fun setResultsDiscount(id: UInt, discounted: Boolean): ResultsDiscountChange =
        lockingTransaction(database, LOCK_CONFORMANCE_RULES) {
            val row = IntegrationClients.selectAll().where { IntegrationClients.id eq id }.forUpdate().singleOrNull()
                ?: return@lockingTransaction ResultsDiscountChange(ClientEditOutcome.NOT_FOUND)
            val serviceUserId = row[IntegrationClients.serviceUserId]?.value
            when {
                row[IntegrationClients.scope] != IntegrationScope.REPORT.name.lowercase() ->
                    ResultsDiscountChange(ClientEditOutcome.NOT_REPORT, serviceUserId)
                (row[IntegrationClients.resultsDiscountedAt] != null) == discounted ->
                    ResultsDiscountChange(ClientEditOutcome.UNCHANGED, serviceUserId)
                else -> {
                    val now = System.currentTimeMillis()
                    val discountedAt = row[IntegrationClients.resultsDiscountedAt]
                    IntegrationClients.update({ IntegrationClients.id eq id }) {
                        it[resultsDiscountedAt] = if (discounted) now else null
                    }
                    // The discount stamps at its own instant, so counting again can withdraw exactly those requests.
                    if (serviceUserId != null) {
                        if (discounted) {
                            restampRechecksClearedBy(serviceUserId, now)
                        } else if (discountedAt != null) {
                            withdrawRechecksStampedBy(serviceUserId, discountedAt)
                        }
                    }
                    ResultsDiscountChange(ClientEditOutcome.CHANGED, serviceUserId)
                }
            }
        }

    /** The bearer-provider lookup: non-revoked hash match → principal (stamping `last_used_at`), else null. */
    suspend fun authenticate(rawKey: String): IntegrationClientPrincipal? = suspendTransaction(database) {
        val row = IntegrationClients.selectAll()
            .where { (IntegrationClients.keyHash eq apiKeyHash(rawKey)) and IntegrationClients.revokedAt.isNull() }
            .singleOrNull()
            ?: return@suspendTransaction null
        val clientId = row[IntegrationClients.id].value
        // Conditional on non-revoked so a revoke committing between the select and this update
        // is never recorded as a post-revocation "use" (checkup #30, A-L2).
        val updated = IntegrationClients.update({
            (IntegrationClients.id eq clientId) and IntegrationClients.revokedAt.isNull()
        }) {
            it[lastUsedAt] = System.currentTimeMillis()
        }
        if (updated == 0) null else IntegrationClientPrincipal(
            clientId = clientId,
            name = row[IntegrationClients.name],
            scope = IntegrationScope.valueOf(row[IntegrationClients.scope].uppercase()),
            serviceUserId = row[IntegrationClients.serviceUserId]?.value,
            checkIds = decodeCheckIds(row[IntegrationClients.checkIds])?.toSet(),
            resultsDiscounted = row[IntegrationClients.resultsDiscountedAt] != null,
        )
    }

    // Two FKs into Users (createdBy, serviceUserId) since V42 — the join must name the
    // creator's column explicitly, or Exposed's FK auto-detection is ambiguous.
    private fun joined() = IntegrationClients.innerJoin(
        UserService.Users,
        onColumn = { IntegrationClients.createdBy },
        otherColumn = { UserService.Users.id },
    ).select(
        IntegrationClients.id,
        IntegrationClients.name,
        IntegrationClients.createdAt,
        IntegrationClients.lastUsedAt,
        IntegrationClients.revokedAt,
        IntegrationClients.scope,
        IntegrationClients.checkIds,
        IntegrationClients.resultsDiscountedAt,
        UserService.Users.name,
    )

    private fun ResultRow.toResponse() = IntegrationClientResponse(
        id = this[IntegrationClients.id].value,
        name = this[IntegrationClients.name],
        createdAt = this[IntegrationClients.createdAt],
        createdByName = this[UserService.Users.name],
        lastUsedAt = this[IntegrationClients.lastUsedAt],
        revoked = this[IntegrationClients.revokedAt] != null,
        revokedAt = this[IntegrationClients.revokedAt],
        scope = IntegrationScope.valueOf(this[IntegrationClients.scope].uppercase()),
        checkIds = decodeCheckIds(this[IntegrationClients.checkIds]),
        resultsDiscountedAt = this[IntegrationClients.resultsDiscountedAt],
    )
}
