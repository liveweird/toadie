package ch.nokillswit.entities

import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.stringParam

/**
 * Exactly the escapes that make `jsonb` refuse a stored document (SQLSTATE 22P05 / 22P02): a NUL and an UNPAIRED surrogate, each only
 * where its backslash starts an escape (an even number of backslashes before it), so a literal backslash followed by `u0000` and an
 * escaped emoji are left alone; the high surrogate before a low one is held to the same rule, or an escaped backslash followed by
 * `ud800` would hide an unpaired low surrogate behind it. Stricter than [UNCASTABLE_ESCAPE], which is the cheap test deciding whether
 * to look for them at all.
 */
internal const val REFUSED_ESCAPE =
    """(?<=(?:^|[^\\])(?:\\\\)*)\\u(?:0000|[dD][89abAB]..(?!\\u[dD][c-fC-F])""" +
        """|(?<!(?:^|[^\\])(?:\\\\)*\\u[dD][89abAB]..\\u)[dD][c-fC-F]..)"""

/**
 * The value one entity stores for [relation], as `jsonb`: `jsonb_extract_path(<document>, 'relations', [relation])`, SQL NULL when it
 * has none. Property values are not control-character sanitised, so a document may hold an escape `jsonb` refuses ([REFUSED_ESCAPE]);
 * such a document is cast with each of them replaced by a space, so ONE entity never fails the read and is still matched. No entity
 * identifier holds a space, so a relation value that held such an escape still names no entity. The cast sits inside `CASE` branches,
 * which PostgreSQL evaluates in order, and every other document pays only the cheap test. [relation] is bound.
 */
internal class RelationValue(
    private val document: Expression<String>,
    private val relation: String,
) : ExpressionWithColumnType<String?>() {
    override val columnType = TextColumnType()

    // Chained single-argument appends on purpose (`infra/db/Sql.kt` "jsonArrayContains").
    override fun toQueryBuilder(queryBuilder: QueryBuilder) {
        queryBuilder.append("jsonb_extract_path(CASE WHEN ")
        queryBuilder.append(document)
        queryBuilder.append(" ~ ")
        queryBuilder.append(stringParam(UNCASTABLE_ESCAPE))
        queryBuilder.append(" THEN CAST(regexp_replace(")
        queryBuilder.append(document)
        queryBuilder.append(", ")
        queryBuilder.append(stringParam(REFUSED_ESCAPE))
        queryBuilder.append(", ' ', 'g') AS jsonb) ELSE CAST(")
        queryBuilder.append(document)
        queryBuilder.append(" AS jsonb) END, 'relations', ")
        queryBuilder.append(stringParam(relation))
        queryBuilder.append(")")
    }
}

/** `to_jsonb([text])`: a text as the JSON string [RelationValue] is compared with. */
internal class ToJsonb(text: Expression<String>) : CustomFunction<String?>("to_jsonb", TextColumnType(), text)
