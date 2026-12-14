package ch.nokillswit.infra.db

import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.LikeEscapeOp
import org.jetbrains.exposed.v1.core.LikePattern
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.LowerCase
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.stringParam
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager

/** A single JSON path segment: identifier-only, guarding [jsonArrayContains]/[requireSimplePath]'s literal splice. */
private val SIMPLE_JSON_PATH_SEGMENT = Regex("[A-Za-z0-9_]+")

/**
 * Case- and diacritics-insensitive contains-match: renders
 * `LOWER(public.unaccent(col)) LIKE LOWER(public.unaccent(?)) ESCAPE '\'`, so "zolw" matches
 * "Żółw" and vice versa. Both sides fold through PG's unaccent (extension enabled in V4) — the
 * rules can't drift between query and stored text (ł→l, ß→ss, æ→ae, …), and unaccent never
 * touches ASCII `% _ \`, so [containsPattern]'s escaping survives the folding. unaccent runs
 * BEFORE LOWER on purpose: unaccent maps to same-case ASCII base letters, which LOWER folds
 * correctly under any DB locale — in a C-locale database (the postgres:18-alpine default),
 * `LOWER('Ż')` alone would leave the letter uppercase and uppercase-diacritic input would
 * silently stop matching. Every per-column substring filter MUST use this — never hand-roll
 * `lowerCase() like`.
 */
fun Expression<out String?>.containsNormalized(raw: String): Op<Boolean> {
    val pattern = containsPattern(raw)
    return LikeEscapeOp(
        LowerCase(unaccent(this)),
        LowerCase(unaccent(stringParam(pattern.pattern))),
        like = true,
        escapeChar = pattern.escapeChar,
    )
}

// Schema-qualified so resolution never depends on search_path. Accepts nullable string
// expressions too: a NULL value never LIKE-matches, which is exactly what a substring filter
// over an optional column should do.
private fun unaccent(expr: Expression<*>): CustomFunction<String> =
    CustomFunction("public.unaccent", TextColumnType(), expr)

/**
 * Case-insensitive contains-match pattern with SQL LIKE metacharacters escaped — the escaping
 * is correctness-sensitive and must not drift. Used only via [containsNormalized]; internal so
 * no filter site can bypass the diacritics folding.
 */
internal fun containsPattern(raw: String): LikePattern {
    val escaped = raw.lowercase()
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")
    return LikePattern("%$escaped%", escapeChar = '\\')
}

/**
 * Exact membership test against a JSON string ARRAY nested inside a TEXT column holding a
 * JSON document: renders `jsonb_exists(CAST(col AS jsonb) #> '{a,b}', ?)` — the value is a
 * bound parameter, never interpolated, and `jsonb_exists` (the function form of jsonb's `?`
 * operator) matches whole array elements only, so no LIKE-style false positives from other
 * strings in the document. The cast is a per-row seq-scan cost — fine at this scale; the day
 * a filter here needs an index is the day the field gets a denormalized column instead.
 * [path] segments are compile-time constants by contract (guarded — they land inside a SQL
 * literal).
 */
fun Expression<String>.jsonArrayContains(path: List<String>, value: String): Op<Boolean> {
    require(path.isNotEmpty() && path.all { it.matches(SIMPLE_JSON_PATH_SEGMENT) }) {
        "jsonArrayContains path segments must be simple identifiers"
    }
    return object : Op<Boolean>() {
        // Chained single-arg appends on purpose — the vararg overload is absent from the
        // QueryBuilder this resolves against in a cold (Docker) build.
        override fun toQueryBuilder(queryBuilder: QueryBuilder) {
            queryBuilder.append("jsonb_exists(CAST(")
            queryBuilder.append(this@jsonArrayContains)
            queryBuilder.append(" AS jsonb) #> '{${path.joinToString(",")}}', ")
            queryBuilder.append(stringParam(value))
            queryBuilder.append(")")
        }
    }
}

/**
 * Case-folded exact match against a scalar STRING field nested inside a TEXT column holding a
 * JSON document: renders `LOWER(CAST(col AS jsonb) #>> '{a,b}') = ?` with the value bound
 * lowercased. An absent field extracts to SQL NULL, which never equals — exactly what a filter
 * over an optional field should do (encodeDefaults=false stores absent fields as absent).
 * Same seq-scan/denormalization trade-off as [jsonArrayContains]; [path] segments are
 * compile-time constants by contract (guarded — they land inside a SQL literal).
 */
fun Expression<String>.jsonTextEqualsFolded(path: List<String>, value: String): Op<Boolean> {
    requireSimplePath(path)
    return object : Op<Boolean>() {
        override fun toQueryBuilder(queryBuilder: QueryBuilder) {
            queryBuilder.append("LOWER(CAST(")
            queryBuilder.append(this@jsonTextEqualsFolded)
            queryBuilder.append(" AS jsonb) #>> '{${path.joinToString(",")}}') = ")
            queryBuilder.append(stringParam(value.lowercase()))
        }
    }
}

/**
 * Key-presence test against a JSON OBJECT nested inside a TEXT column: `jsonb_exists` on an
 * object checks key membership (the same function [jsonArrayContains] uses for array
 * elements), so this is the same rendering under an honest name. The KEY is a bound
 * parameter — label keys legally carry `.`/`-`/`/` and must never travel as path segments.
 */
fun Expression<String>.jsonObjectHasKey(path: List<String>, key: String): Op<Boolean> =
    jsonArrayContains(path, key)

/**
 * Any-of match of the value stored under a caller-supplied KEY of a JSON object: renders
 * `LOWER((CAST(col AS jsonb) #> '{a,b}') ->> ?) IN (?, …)` — the key AND every value bound,
 * values folded on both sides. A missing object or key extracts to SQL NULL → no match.
 */
fun Expression<String>.jsonObjectValueIn(path: List<String>, key: String, values: List<String>): Op<Boolean> {
    requireSimplePath(path)
    require(values.isNotEmpty()) { "jsonObjectValueIn needs at least one value" }
    return object : Op<Boolean>() {
        override fun toQueryBuilder(queryBuilder: QueryBuilder) {
            queryBuilder.append("LOWER((CAST(")
            queryBuilder.append(this@jsonObjectValueIn)
            queryBuilder.append(" AS jsonb) #> '{${path.joinToString(",")}}') ->> ")
            queryBuilder.append(stringParam(key))
            queryBuilder.append(") IN (")
            values.forEachIndexed { index, value ->
                if (index > 0) queryBuilder.append(", ")
                queryBuilder.append(stringParam(value.lowercase()))
            }
            queryBuilder.append(")")
        }
    }
}

/**
 * Case-folded membership test against a TEXT column holding EITHER a JSON string OR a JSON
 * string ARRAY — no nested path, unlike [jsonArrayContains]/[jsonTextEqualsFolded]: this is the
 * `entities.team` shape, exactly what the client sent. Renders `EXISTS (SELECT 1 FROM
 * jsonb_array_elements_text(CASE WHEN jsonb_typeof(CAST(col AS jsonb)) = 'array' THEN
 * CAST(col AS jsonb) ELSE jsonb_build_array(CAST(col AS jsonb)) END) elem WHERE LOWER(elem) = LOWER(?))`
 * — wrapping a scalar in `jsonb_build_array` lets ONE predicate serve both stored shapes, and
 * `jsonb_array_elements_text` (rather than `jsonb_exists`, which cannot fold case) lets every
 * element be compared case-insensitively. A NULL column folds to `jsonb_build_array(NULL)` =
 * `[null]`, whose one element extracts to SQL NULL, so NULL never matches — exactly what a
 * membership filter over an optional column should do. [value] is bound RAW and folded by the
 * database's own `LOWER(?)`, the same function that folds the element — never Kotlin's
 * `lowercase()`, which differs for non-ASCII (`.claude/docs/persistence.md` "Identity folding").
 */
fun Expression<String?>.jsonStringOrArrayContainsFolded(value: String): Op<Boolean> = object : Op<Boolean>() {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) {
        queryBuilder.append("EXISTS (SELECT 1 FROM jsonb_array_elements_text(CASE WHEN jsonb_typeof(CAST(")
        queryBuilder.append(this@jsonStringOrArrayContainsFolded)
        queryBuilder.append(" AS jsonb)) = 'array' THEN CAST(")
        queryBuilder.append(this@jsonStringOrArrayContainsFolded)
        queryBuilder.append(" AS jsonb) ELSE jsonb_build_array(CAST(")
        queryBuilder.append(this@jsonStringOrArrayContainsFolded)
        queryBuilder.append(" AS jsonb)) END) elem WHERE LOWER(elem) = ")
        queryBuilder.append(LowerCase(stringParam(value)))
        queryBuilder.append(")")
    }
}

/**
 * PostgreSQL `octet_length(col)` — reads a TEXT value's stored byte length from its varlena
 * header without detoasting it, so summing it over many rows (the entity workspace document
 * byte budget, `.claude/docs/persistence.md` "Entity targets under concurrency (V28)") is cheap
 * even when individual documents are large. Postgres's own `octet_length` returns `integer`;
 * this is decoded through [LongColumnType] so a `Sum` over the whole active table never risks
 * 32-bit overflow. A NULL [column] (an absent `entities.team`) extracts to SQL NULL — read it
 * back via `ResultRow.getOrNull` and fall back to `0`, never assume non-null.
 */
fun octetLength(column: Expression<out String?>): CustomFunction<Long> =
    CustomFunction("octet_length", LongColumnType(), column)

/**
 * A field nested inside a TEXT column holding a JSON document, as a SELECT projection: renders
 * `jsonb_extract_path_text(CAST(col AS jsonb), 'a', 'b')`. An absent field is SQL NULL; a scalar comes
 * back as its text, but an OBJECT or ARRAY comes back as its serialised JSON text — as large as the
 * subtree — so callers project short scalar fields only (the conversion import's selector lookup is
 * restricted to the single-word `type`/`lifecycle`, `SELECTOR_SPEC_FIELDS`). [path] segments are
 * bound parameters, guarded as simple identifiers to keep the contract uniform with the filters above.
 */
fun Expression<String>.jsonTextAt(path: List<String>): ExpressionWithColumnType<String?> {
    requireSimplePath(path)
    return object : ExpressionWithColumnType<String?>() {
        override val columnType = TextColumnType()

        override fun toQueryBuilder(queryBuilder: QueryBuilder) {
            queryBuilder.append("jsonb_extract_path_text(CAST(")
            queryBuilder.append(this@jsonTextAt)
            queryBuilder.append(" AS jsonb)")
            path.forEach {
                queryBuilder.append(", ")
                queryBuilder.append(stringParam(it))
            }
            queryBuilder.append(")")
        }
    }
}

/**
 * The JSON TYPE of a field nested inside a TEXT column holding a JSON document, as a SELECT projection: renders
 * `jsonb_typeof(jsonb_extract_path(CAST(col AS jsonb), 'a', 'b'))`
 * — `string`, `number`, `boolean`, `array`, `object` or `null`, SQL NULL when
 * the field is absent. The companion of [jsonTextAt] (the same guarded, bound path segments) for a caller that must tell the string `"42"`
 * from the number `42`, which [jsonTextAt] renders alike.
 */
fun Expression<String>.jsonTypeAt(path: List<String>): ExpressionWithColumnType<String?> {
    requireSimplePath(path)
    return object : ExpressionWithColumnType<String?>() {
        override val columnType = TextColumnType()

        override fun toQueryBuilder(queryBuilder: QueryBuilder) {
            queryBuilder.append("jsonb_typeof(jsonb_extract_path(CAST(")
            queryBuilder.append(this@jsonTypeAt)
            queryBuilder.append(" AS jsonb)")
            path.forEach {
                queryBuilder.append(", ")
                queryBuilder.append(stringParam(it))
            }
            queryBuilder.append("))")
        }
    }
}

private fun requireSimplePath(path: List<String>) {
    require(path.isNotEmpty() && path.all { it.matches(SIMPLE_JSON_PATH_SEGMENT) }) {
        "JSON path segments must be simple identifiers"
    }
}

/**
 * Post-commit read-back guard: the create/transition already committed (Location set, audit
 * emitted), so a missing re-read is a server-side anomaly (500 via [error]), never a client
 * 404. Reads `X.read(id).orVanished("CatalogFile", id)`; transitions pass a phase like
 * "after opening".
 */
fun <T> T?.orVanished(resource: String, id: Any, phase: String = "between create and re-read"): T =
    this ?: error("$resource $id vanished $phase")

/**
 * The ONE statement [lowerByDatabase] runs, whatever the number of values: they travel as ONE JSON array text parameter and come back in
 * order (`WITH ORDINALITY`), so the text never depends on the input size (r2dbc-postgresql caches every distinct SQL text as a named
 * prepared statement per pooled connection, bounded by `postgres.preparedStatementCacheQueries` — `.claude/docs/persistence.md`
 * "Prepared statements", the `FOLD_IDENTITIES_SQL` rule).
 */
internal const val LOWER_BY_DATABASE_SQL = """
    SELECT lower(t.e)
      FROM jsonb_array_elements_text(CAST(? AS jsonb)) WITH ORDINALITY AS t(e, n)
     ORDER BY t.n
"""

/**
 * [values] folded by PostgreSQL `lower()` in ONE statement, answered in the same order (`.claude/docs/persistence.md` "Identity folding"):
 * the fold an entity identifier's unique index and every SQL filter use, which Kotlin's `lowercase()` does NOT reproduce for non-ASCII
 * (a Greek final sigma, a dotted capital I). Runs in the CALLER's transaction; no statement for an empty list. Callers pass strings
 * without U+0000 (`jsonb` cannot hold one) — the entity identifier grammar already excludes it.
 */
suspend fun lowerByDatabase(values: List<String>): List<String> {
    if (values.isEmpty()) return emptyList()
    val json = JsonArray(values.map(::JsonPrimitive)).toString()
    val args = listOf<Pair<IColumnType<*>, Any?>>(TextColumnType() to json)
    val folded = TransactionManager.current()
        .exec(LOWER_BY_DATABASE_SQL.trimIndent(), args, StatementType.SELECT) { row -> checkNotNull(row.get(0, String::class.java)) }
        ?.toList().orEmpty().filterNotNull()
    check(folded.size == values.size) { "the database folded ${folded.size} of ${values.size} values" }
    return folded
}
