package ch.nokillswit.entities

import ch.nokillswit.infra.db.jsonTextAt
import ch.nokillswit.infra.db.jsonTypeAt
import ch.nokillswit.infra.db.ontologyReadTransaction
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.intParam
import org.jetbrains.exposed.v1.core.stringParam
import org.jetbrains.exposed.v1.r2dbc.select

/** The `type` of a blueprint property that holds text. */
private const val STRING_PROPERTY_TYPE = "string"

/**
 * A document text `jsonb` would refuse (SQLSTATE 22P05): a `\u0000` escape (a NUL in some property value) or a `\ud800`-`\udfff`
 * surrogate escape. Entity property values are not control-character sanitised, so ONE such entity, which any user can create, would
 * otherwise fail the cast of every refresh. Matched as text (the POSIX pattern below) so the cast is never attempted on it; such an
 * entity is simply not indexed. (A value holding a literal backslash followed by `u0000` is escaped with two backslashes and matches
 * too: also not indexed.)
 */
internal const val UNCASTABLE_ESCAPE = "\\\\u(0000|[dD][89a-fA-F])"

/**
 * `CASE WHEN NOT (document ~ [UNCASTABLE_ESCAPE]) THEN CASE WHEN <type> = 'string' THEN left(<text>, n) END END`: the JSON cast sits
 * inside `CASE` branches, which PostgreSQL evaluates in order (unlike the clauses of a `WHERE`), so it is never reached for an
 * uncastable document, and only a JSON STRING yields a value (a stale entity's number, object or array does not).
 */
private class GuardedStringValue(
    private val document: Expression<String>,
    private val propertyPath: List<String>,
    private val maxChars: Int,
) : ExpressionWithColumnType<String?>() {
    override val columnType = TextColumnType()

    override fun toQueryBuilder(queryBuilder: QueryBuilder) {
        queryBuilder.append("CASE WHEN NOT (")
        queryBuilder.append(document)
        queryBuilder.append(" ~ ")
        queryBuilder.append(stringParam(UNCASTABLE_ESCAPE))
        queryBuilder.append(") THEN CASE WHEN ")
        queryBuilder.append(document.jsonTypeAt(propertyPath))
        queryBuilder.append(" = 'string' THEN left(")
        queryBuilder.append(document.jsonTextAt(propertyPath))
        queryBuilder.append(", ")
        queryBuilder.append(intParam(maxChars))
        queryBuilder.append(") END END")
    }
}

/**
 * One string property of every ACTIVE entity whose blueprint declares it, as `entity id -> value` — the conformance repository index's
 * read (`conformance/ConformanceRepository.kt`). A SQL-side scalar projection, so no `document` crosses the wire: the value is
 * `left(jsonb_extract_path_text(document, 'properties', [propertyId]), maxLength + 1)` ([jsonTextAt], whose path guard keeps [propertyId]
 * a simple identifier), so a value of up to [maxLength] characters arrives whole, a longer one arrives as exactly `maxLength + 1`
 * characters (the caller treats it as too long), and no value is ever larger than that. Only a JSON STRING is read ([jsonTypeAt]); an
 * entity whose property is absent, JSON `null` or not a string (a stale entity's number or object), or whose document holds an escape
 * `jsonb` cannot cast ([UNCASTABLE_ESCAPE]), is not in the map. The JSON expressions sit in the SELECT list only; the WHERE clause is
 * `blueprint_id IN (…)` and the active flag, so PostgreSQL parses only the documents of the entities that qualify. The blueprints and the
 * entities are one repeatable-read snapshot.
 *
 * It is on the exception list of the read ledger rule (`.claude/docs/security.md` "Whole-workspace content reads are admitted through the
 * one read ledger"), beside `CatalogFileService.readIdentities`: a bounded SQL-side projection (one id and at most `maxLength + 1`
 * characters per active entity, so the result grows linearly with the entity count, which the workspace limit caps), never a decoded
 * document and never a retained row. Only a blueprint that declares the property as a `string` is read.
 */
internal suspend fun EntityService.stringPropertyValues(propertyId: String, maxLength: Int): Map<UInt, String> =
    ontologyReadTransaction(database) {
        val declaring = loadActiveBlueprints()
            .filter { it.definition.schema.properties[propertyId]?.type == STRING_PROPERTY_TYPE }
            .map { it.id }
        if (declaring.isEmpty()) return@ontologyReadTransaction emptyMap()
        val entities = EntityService.Entities
        val value: Expression<String?> = GuardedStringValue(entities.document, listOf("properties", propertyId), maxLength + 1)
        entities.select(entities.id, value)
            .where { (entities.blueprintId inList declaring) and active() }
            .map { row -> row.getOrNull(value)?.let { row[entities.id].value to it } }
            .toList()
            .filterNotNull()
            .toMap()
    }
