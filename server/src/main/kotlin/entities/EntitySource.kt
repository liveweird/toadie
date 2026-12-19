package ch.nokillswit.entities

import ch.nokillswit.infra.fetch.SourceProvider
import ch.nokillswit.infra.fetch.SourceReference
import ch.nokillswit.infra.fetch.SourceRemoteStatus
import ch.nokillswit.infra.paging.PageResponse
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.stringLiteral
import org.jetbrains.exposed.v1.core.stringParam

/**
 * Source locations (2.63.0): the distinct `source_url` values the active entities are linked to, one row per address — derived
 * from the entities' own envelope columns, never stored (`.claude/docs/port-data-model.md` "Source locations"). A location's
 * identity is its [key], the lowercase hex SHA-256 of the exact stored URL; the URL itself never rides a path, a query string or
 * a log line, because a source URL may carry query-string credentials and query strings reach trace spans.
 */
@Serializable
data class EntitySourceReferenceResponse(
    val provider: SourceProvider,
    /** True for a GitHub or GitLab address of ONE file — the only shape a remote copy can be looked up for. */
    val file: Boolean,
)

/**
 * One location. [lastSyncedAt] is the NEWEST entity stamp (0 = no entity of it was ever synced), [oldestSyncedAt] the oldest stamp
 * among the entities that were (0 when none), and [neverSyncedCount] how many entities carry the reference without ever having been synced.
 */
@Serializable
data class EntitySourceResponse(
    val key: String,
    val sourceUrl: String,
    val entityCount: Long,
    val lastSyncedAt: Long,
    val oldestSyncedAt: Long,
    val neverSyncedCount: Long,
    val reference: EntitySourceReferenceResponse,
    /** 2.64.0: when the location was last recorded as reconciled with the file (`PUT …/review`), or null when never. */
    val reviewedAt: Long? = null,
)

typealias EntitySourcePageResponse = PageResponse<EntitySourceResponse>

/**
 * The review record of one location (V63): the epoch millis it was recorded at and the repository [revision] it was recorded
 * against (null when unknown). Internal to the change verdict; only `reviewedAt` is part of the response.
 */
internal data class SourceReview(val reviewedAt: Long, val revision: String?)

/**
 * `PUT /api/v1/entity-sources/{key}/review`: [revision] is the commit id the entities were reconciled against, if the client knows it;
 * [readMillisAgo] how long before this request the file was read (2.65.0). The review is dated by the READ: a person may spend minutes
 * on the decisions, and without a commit id a change made meanwhile would otherwise look older than the review. An age rather than a
 * time, so the client's clock does not matter.
 */
@Serializable
data class EntitySourceReviewRequest(val revision: String? = null, val readMillisAgo: Long? = null)

/** The longest age a review may claim; the SPA clamps to it. */
internal const val MAX_REVIEW_READ_AGE_MILLIS = 24L * 60 * 60 * 1_000

/** The revision shape a review accepts: a FULL lowercase hex commit id, 40 or 64 characters — the verdict compares ids for equality. */
internal val REVIEW_REVISION = Regex("^(?:[0-9a-f]{40}|[0-9a-f]{64})$")

/** Whether the remote file changed after the entities were imported or synced, and on what evidence. */
@Serializable
enum class EntitySourceChange { CHANGED, UNCHANGED, UNKNOWN }

/** `REVISION`: a recorded commit id against the remote's. `DATE`: the remote's commit date against the review or the oldest sync. */
@Serializable
enum class EntitySourceChangeBasis { REVISION, DATE }

/**
 * `GET /api/v1/entity-sources/{key}/remote-state` (2.64.0). [committedAt] and [revision] describe the last commit that touched the
 * file — read at [checkedAt], which on a failed check is when the last GOOD answer was read. [retryAt] only for `RATE_LIMITED`.
 */
@Serializable
data class EntitySourceRemoteStateResponse(
    val status: SourceRemoteStatus,
    val committedAt: Long?,
    val revision: String?,
    val checkedAt: Long,
    val retryAt: Long?,
    val change: EntitySourceChange,
    val changeBasis: EntitySourceChangeBasis?,
)

/** [EntitySourceService.list]'s outcome: the page and the number of locations before pagination. */
data class EntitySourceListResult(val items: List<EntitySourceResponse>, val total: Long)

internal fun SourceReference.toResponse(): EntitySourceReferenceResponse = EntitySourceReferenceResponse(provider, isFile)

/**
 * The location key as SQL, so a key can be matched without being stored: `encode(sha256(convert_to(source_url, 'UTF8')), 'hex')`
 * — the UTF-8 bytes of the stored text, hashed, in lowercase hex, which is exactly what `ch.nokillswit.infra.fetch.sourceLocationKey`
 * computes in Kotlin (`EntitySourceListTest` pins the two together on a non-ASCII URL). The comparison is a per-row computation
 * over the active rows — fine at the workspace cap, and the one place an index could be added later.
 */
internal val SOURCE_KEY_SQL: Expression<String> = CustomFunction(
    "encode",
    TextColumnType(),
    CustomFunction(
        "sha256",
        TextColumnType(),
        CustomFunction("convert_to", TextColumnType(), EntityService.Entities.sourceUrl, stringLiteral("UTF8")),
    ),
    stringLiteral("hex"),
)

/**
 * `GET /api/v1/entities?sourceKey=`: the entities linked to exactly the location with this key
 * (a row without a reference never matches).
 */
internal fun sourceKeyPredicate(key: String): Op<Boolean> = SOURCE_KEY_SQL eq stringParam(key)
