package ch.nokillswit.entities

import ch.nokillswit.blueprints.blueprintJson
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonElement
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * Field history (2.71.0): one stored field's value in each stored version of an entity, newest first, projected INSIDE PostgreSQL —
 * `GET …/versions?field=` — so no document ever reaches the JVM for it. The value of a version is at most [FIELD_VALUE_MAX_CHARS]
 * characters of JSON text per row (a longer one is withheld and marked, and the SPA links to that version's comparison), the rows are at
 * most one entity's versions ([MAX_ENTITY_VERSIONS_KEPT]), and only STORED values are read — never a computed one.
 */

/** A version's value is returned inline up to this many characters of its JSON text; beyond it the value is withheld and marked. */
const val FIELD_VALUE_MAX_CHARS = 2000

/** The longest `<id>` of `properties.<id>` / `relations.<id>` the route accepts; ids are user data, bound, never interpreted. */
const val MAX_FIELD_ID_LENGTH = 200

/**
 * The field a field history reads: [group] is `identifier`, `title`, `icon`, `team`, `properties` or `relations`, and [id] the key
 * below the last two (empty for the first four). The id is carried and bound exactly as given — it may hold dots, quotes, braces,
 * unicode: it is never parsed, split or put into SQL text.
 */
data class EntityVersionField(val group: String, val id: String) {
    val path: String get() = if (id.isEmpty()) group else "$group.$id"
}

private val FIELD_COLUMNS = setOf("identifier", "title", "icon", "team")
private val FIELD_KEY_GROUPS = setOf("properties", "relations")

/**
 * The field a `field` query value names, or null when it names none: one of the four envelope columns, or `properties.` / `relations.`
 * followed by a non-empty id of at most [MAX_FIELD_ID_LENGTH] characters without a NUL (PostgreSQL text cannot hold one). The id is
 * everything after the FIRST dot, so an id with dots in it stays whole.
 */
fun parseEntityVersionField(raw: String): EntityVersionField? {
    if (raw in FIELD_COLUMNS) return EntityVersionField(raw, "")
    val dot = raw.indexOf('.')
    if (dot < 1) return null
    val group = raw.substring(0, dot)
    val id = raw.substring(dot + 1)
    if (group !in FIELD_KEY_GROUPS || id.isEmpty() || id.length > MAX_FIELD_ID_LENGTH || '\u0000' in id) return null
    return EntityVersionField(group, id)
}

/**
 * A stored text `jsonb` would refuse (SQLSTATE 22P05): an UNESCAPED backslash followed by `u0000` or a `ud800`-`udfff` surrogate escape
 * (a NUL or a lone surrogate inside some value; kotlinx writes a lone surrogate that way). "Unescaped" means an EVEN number of backslashes
 * before it counts the pairs: the text `\\ud83d` (an escaped backslash, then the letters `ud83d`, which is what an OpenAPI text with an
 * escaped emoji or the regex `[^\u0000]` is stored as) is ordinary text `jsonb` accepts, so it must NOT match — the property
 * projection's own pattern (`EntityPropertyProjection.kt`, left as it is for the search index) matches it too, and ONE such value would
 * have made every property of its entity read "unreadable". A valid surrogate PAIR written as escapes also matches (kotlinx never writes
 * one): at worst a version is declared unreadable, never the reverse. Bound as a parameter, never part of the SQL text.
 */
private const val UNREADABLE_JSON_ESCAPE = """(^|[^\\])(\\\\)*\\u(0000|[dD][89a-fA-F])"""

/** The guard over one column, evaluated ONCE per version and only when the text holds a `\u` at all (a cheap `strpos` first). */
private const val GUARD_DOCUMENT =
    "CASE WHEN strpos(v.document, '\\u') > 0 THEN v.document ~ p.uncastable ELSE false END"
private const val GUARD_TEAM = "CASE WHEN strpos(v.team, '\\u') > 0 THEN v.team ~ p.uncastable ELSE false END"

/**
 * The ONE constant-text statement of the field history (the prepared-statement cache rule): `?` in order — the field group, the field
 * id, the unreadable-text pattern ([UNREADABLE_JSON_ESCAPE]), the entity id, the sort sign (1 or -1), the page size and the offset. The
 * group and the id are BOUND values: nothing a user chose is ever part of the SQL text, so a key holding quotes, dots, braces or
 * unicode is just a string. The entity must be ACTIVE (the join on `entities`), like every other version read.
 *
 * `shaped` reads each version once. Its inner select (an `OFFSET 0` fence, so the planner evaluates each expression once per row and
 * does not inline it into the outer ones) computes `unproj` — the guard, ONCE — and `vtext`, the field's JSON text: `to_jsonb` of a
 * column, the `team` text, or `jsonb_extract_path(document, <group>, <id>)`, a document being cast only when the guard passed (so
 * one entity with a NUL or lone-surrogate escape in a value can never fail the request). The outer select reduces it at once to
 * small columns — an md5 of the text (the comparison key), its length, and the text itself ONLY when it is at most
 * [FIELD_VALUE_MAX_CHARS] characters — so no full value is ever part of a materialized row, a sort or a window. SQL NULL is "no value"
 * (a missing key, an unset `icon` or `team`); a stored JSON `null` is the text `null`: the two are told apart for display
 * (`present`) but compare as ONE "not set", the version comparison's own rule. The window reads the nearest older STORED version
 * (`LAG` over every version of the entity, before the page's `LIMIT`), so a page boundary or a deleted version in between never changes
 * `changed`; the oldest has no predecessor and never claims a change. A version that cannot be read (`unproj`) has no known presence,
 * value or change, and neither has the version after it (the two cannot be compared): both report NULL, never a claim. The
 * comparison is on the `jsonb` TEXT, so `1` and `1.0` differ and key order does not matter.
 *
 * What PostgreSQL does is NOT bounded by the 2,000 characters: it reads (and for `properties`/`relations`/`team` parses) every stored
 * version of the entity, up to [MAX_ENTITY_VERSIONS_KEPT] documents of 256 KiB, whatever the page size — `security.md` "Field history".
 */
internal const val FIELD_HISTORY_SQL = """
    WITH p AS (
        SELECT CAST(? AS text) AS grp, CAST(? AS text) AS fid, CAST(? AS text) AS uncastable
    ), shaped AS MATERIALIZED (
        SELECT s.version, s.created_at, s.origin, s.changed_fields, s.event_id, s.created_by,
               s.user_name, s.user_deleted, s.user_service_account, s.unproj,
               s.vtext IS NOT NULL AS has_value,
               CASE WHEN s.vtext IS NULL OR s.vtext = 'null' THEN NULL ELSE md5(s.vtext) END AS vhash,
               COALESCE(length(s.vtext) > $FIELD_VALUE_MAX_CHARS, false) AS omitted,
               CASE WHEN length(s.vtext) > $FIELD_VALUE_MAX_CHARS THEN NULL ELSE s.vtext END AS value_text
          FROM (
              SELECT v.version, v.created_at, v.origin, v.changed_fields, v.event_id, v.created_by,
                     u.name AS user_name, u.marked_as_deleted AS user_deleted, u.service_account AS user_service_account,
                     g.unproj,
                     CASE WHEN g.unproj THEN NULL ELSE CAST(CASE p.grp
                         WHEN 'identifier' THEN to_jsonb(v.identifier)
                         WHEN 'title' THEN to_jsonb(v.title)
                         WHEN 'icon' THEN to_jsonb(v.icon)
                         WHEN 'team' THEN CAST(v.team AS jsonb)
                         ELSE jsonb_extract_path(CAST(v.document AS jsonb), p.grp, p.fid)
                     END AS text) END AS vtext
                FROM entity_versions v
                JOIN entities e ON e.id = v.entity_id AND NOT e.marked_as_deleted
               CROSS JOIN p
                LEFT JOIN users u ON u.id = v.created_by
               CROSS JOIN LATERAL (
                   SELECT CASE p.grp
                              WHEN 'team' THEN $GUARD_TEAM
                              WHEN 'properties' THEN $GUARD_DOCUMENT
                              WHEN 'relations' THEN $GUARD_DOCUMENT
                              ELSE false
                          END AS unproj
                   OFFSET 0
               ) g
               WHERE v.entity_id = CAST(? AS integer)
              OFFSET 0
          ) s
    )
    SELECT version, created_at, origin, changed_fields, event_id, created_by, user_name, user_deleted, user_service_account,
           CASE WHEN unproj THEN NULL ELSE has_value END AS present,
           CASE WHEN unproj OR COALESCE(LAG(unproj) OVER w, false) THEN NULL
                WHEN LAG(version) OVER w IS NULL THEN false
                ELSE vhash IS DISTINCT FROM LAG(vhash) OVER w
           END AS changed,
           value_text, omitted, unproj
      FROM shaped
    WINDOW w AS (ORDER BY version)
     ORDER BY version * CAST(? AS integer)
     LIMIT CAST(? AS integer) OFFSET CAST(? AS bigint)
"""

/**
 * One page of the entity's versions with [field]'s value in each ([FIELD_HISTORY_SQL]): the page is cut AFTER the window ran over every
 * version, so a version's `changed` never depends on where the page starts. The total counts the versions of the ACTIVE entity.
 */
internal suspend fun fieldHistoryPage(
    database: R2dbcDatabase,
    entityId: UInt,
    field: EntityVersionField,
    pageSize: Int,
    offset: Long,
    descending: Boolean,
): EntityVersionListResult = suspendTransaction(database) {
    val v = EntityVersionService.EntityVersions
    val entities = EntityService.Entities
    val total = v.join(entities, JoinType.INNER, onColumn = v.entityId, otherColumn = entities.id)
        .select(v.version).where { (v.entityId eq entityId) and (entities.markedAsDeleted eq false) }.count()
    val args: List<Pair<IColumnType<*>, Any?>> = listOf(
        TextColumnType() to field.group,
        TextColumnType() to field.id,
        TextColumnType() to UNREADABLE_JSON_ESCAPE,
        IntegerColumnType() to entityId.toInt(),
        IntegerColumnType() to if (descending) -1 else 1,
        IntegerColumnType() to pageSize,
        LongColumnType() to offset,
    )
    val items = TransactionManager.current().exec(FIELD_HISTORY_SQL.trimIndent(), args, StatementType.SELECT) { row ->
        val actor = row.get(5, Int::class.javaObjectType)
        val omitted = checkNotNull(row.get(12, Boolean::class.javaObjectType))
        val unreadable = checkNotNull(row.get(13, Boolean::class.javaObjectType))
        val valueText = row.get(11, String::class.java)
        val version = checkNotNull(row.get(0, Int::class.javaObjectType))
        EntityVersionSummary(
            version = version,
            createdAt = checkNotNull(row.get(1, Long::class.javaObjectType)),
            origin = originOf(checkNotNull(row.get(2, String::class.java)), entityId, version),
            changedFields = row.get(3, Int::class.javaObjectType),
            eventId = row.get(4, Int::class.javaObjectType)?.toUInt(),
            userId = actor?.toUInt(),
            userName = actor?.let { row.get(6, String::class.java) },
            userDeleted = actor?.let { row.get(7, Boolean::class.javaObjectType) },
            userServiceAccount = actor?.let { row.get(8, Boolean::class.javaObjectType) },
            fieldPresent = row.get(9, Boolean::class.javaObjectType),
            fieldChanged = row.get(10, Boolean::class.javaObjectType),
            fieldValue = valueText?.let { blueprintJson.decodeFromString<JsonElement>(it) },
            fieldValueOmitted = if (omitted) true else null,
            fieldUnreadable = if (unreadable) true else null,
        )
    }?.toList().orEmpty().filterNotNull()
    EntityVersionListResult(items, total)
}

/**
 * The version each of an entity's History entries stored, `event id -> version`, for the versions still stored (2.71.0). ONE
 * constant-text statement over the entity's own rows by primary key — at most [MAX_ENTITY_VERSIONS_KEPT] of them — so a page of History
 * costs one extra query whatever its size, never one per entry. A version with no event (the baseline, a change History does not
 * list) is not in the map; neither is one that was pruned or deleted.
 */
internal suspend fun versionsByEvent(database: R2dbcDatabase, entityId: UInt): Map<UInt, Int> = suspendTransaction(database) {
    val v = EntityVersionService.EntityVersions
    v.select(v.eventId, v.version)
        .where { (v.entityId eq entityId) and v.eventId.isNotNull() }
        .toList()
        .mapNotNull { row -> row[v.eventId]?.let { it to row[v.version] } }
        .toMap()
}
