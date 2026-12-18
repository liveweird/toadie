package ch.nokillswit.entities

import ch.nokillswit.infra.fetch.SourceProvider
import ch.nokillswit.infra.fetch.SourceReference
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
)

typealias EntitySourcePageResponse = PageResponse<EntitySourceResponse>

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
