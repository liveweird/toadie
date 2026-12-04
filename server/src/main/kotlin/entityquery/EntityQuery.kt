package ch.nokillswit.entityquery

import ch.nokillswit.infra.validation.InvalidPayloadException
import ch.nokillswit.infra.validation.invalidPayloadJson
import kotlinx.serialization.Serializable

/**
 * Port migration phase 7 (v2.0.0, `.claude/docs/entity-query-language.md`): the **entity query
 * language** — a read-only, openCypher-shaped subset (`MATCH` / `OPTIONAL MATCH` / `WHERE` /
 * `RETURN` / `LIMIT`) evaluated IN MEMORY over the active entity workspace. The matched
 * entities become the SHOWN set of the Entity graph / Entity hierarchy canvases, intersected
 * with the ordinary `blueprint`/`q`/`team` filters.
 *
 * This file holds the vocabulary every other file in the package compiles against: the caps,
 * the diagnostic codes, the wire [QueryDiagnostic], and [QueryException] — the parser's and
 * validator's ONE failure shape. Parsing (`QueryParser.kt`), validation (`QueryValidator.kt`)
 * and evaluation (`QueryEvaluator.kt`) are pure — no database, no Ktor — so their tests run
 * without Docker.
 */

/** Query text ceiling — declared as `maxLength` on the `query` parameter and the check body. */
const val MAX_QUERY_LENGTH = 2000

/** Node patterns across every MATCH / OPTIONAL MATCH clause. */
const val MAX_QUERY_NODE_PATTERNS = 32

/** Distinct node + edge variables in one query. */
const val MAX_QUERY_VARIABLES = 32

/**
 * Variable-length upper bound (`*` alone = `1..10`; a larger explicit bound is `RANGE_INVALID`).
 * Deliberately its own constant, equal to `MAX_COMPUTED_HOPS`: the two limits happen to agree
 * today, and neither should silently move the other.
 */
const val MAX_QUERY_HOPS = 10

/** Intermediate join rows (bindings) an evaluation may hold before it is refused (`BINDING_LIMIT`). */
const val MAX_QUERY_BINDINGS = 100_000

/**
 * `CONTAINS`/`STARTS WITH`/`ENDS WITH` operand ceilings: a haystack longer than
 * [MAX_STRING_OPERAND_CHARS] or a needle longer than [MAX_STRING_NEEDLE_CHARS] makes the
 * comparison UNKNOWN. `String.contains` is O(haystack × needle) in the worst case, and one
 * comparison runs between two budget checkpoints, so these caps bound how far past the deadline
 * a single candidate can carry the evaluation (a 256 KiB document property against a 256 KiB
 * needle would otherwise be minutes of uninterruptible work).
 */
const val MAX_STRING_OPERAND_CHARS = 16_384
const val MAX_STRING_NEEDLE_CHARS = 256

/**
 * Concurrent evaluations one instance runs (`EntityService`): each holds the decoded workspace
 * for the length of its evaluation, so the count is bounded (a `429` when exhausted) and every
 * evaluation runs on the dedicated `entity-query` pool of the same size — never on
 * `Dispatchers.Default`, which bcrypt and the request pipeline share.
 */
const val MAX_CONCURRENT_ENTITY_QUERIES = 4

/** Suggestion inputs longer than this (no identifier is) skip the Levenshtein scan — `Suggestions.kt`. */
const val MAX_SUGGESTION_INPUT_CHARS = 128

/** Evaluation budget bounds (`entityQuery.deadlineMillis`, the `computed.jq.deadlineMillis` idiom). */
const val MAX_ENTITY_QUERY_DEADLINE_MILLIS = 60_000L
const val DEFAULT_ENTITY_QUERY_DEADLINE_MILLIS = 2_000L

/** The ownership pseudo edge type: an entity's EFFECTIVE `$team` values → the `_team` entities. */
const val OWNERSHIP_EDGE_TYPE = "\$team"

/**
 * Meta-property names an operand may address after the dot (`v.$identifier`): Port's own
 * spelling, the SAME keys `entities/AggregationQuery.kt`'s value lookup resolves, so one
 * vocabulary serves aggregation rules and queries alike.
 */
val QUERY_META_PROPERTIES: Set<String> =
    setOf("\$identifier", "\$title", "\$blueprint", "\$team", "\$icon", "\$createdAt", "\$updatedAt")

/** The blueprint tier meta (`n.$tier`, and `r.$tier` on a single-hop relationship variable) — 2.18.0. */
const val TIER_META = "\$tier"

/** The highest fully filled tier meta (`n.$fillTier`) — 2.18.0. */
const val FILL_TIER_META = "\$fillTier"

/**
 * The two fill-in tier metas (2.18.0, `.claude/docs/entity-query-language.md`). They are QUERY-ONLY
 * and therefore deliberately NOT part of [QUERY_META_PROPERTIES]: that set is shared with
 * aggregation rules and mirror-terminal checks (`entities/AggregationQuery.kt`,
 * `entities/EntityErrors.kt`), and tiers must never feed a computed value.
 */
val QUERY_TIER_META_PROPERTIES: Set<String> = setOf(TIER_META, FILL_TIER_META)

/** The keys of the rules an entity is in scope of (`n.$rules`) — 2.42.0, `.claude/docs/entity-query-language.md` "Conformance metas". */
const val RULES_META = "\$rules"

/** The keys of the rules an entity is NON_COMPLIANT or STALE against (`n.$violations`) — 2.42.0. */
const val VIOLATIONS_META = "\$violations"

/**
 * The two conformance metas (2.42.0). Like the tier metas they are QUERY-ONLY and deliberately NOT part of [QUERY_META_PROPERTIES]
 * (aggregation rules and mirror terminals must never read conformance); unlike them they need facts the pure evaluator does not hold
 * (`QueryConformance.kt`), and a SCOPE query may not read them (`QueryUse.SCOPE`).
 */
val QUERY_CONFORMANCE_META_PROPERTIES: Set<String> = setOf(RULES_META, VIOLATIONS_META)

/**
 * Every meta a NODE operand or inline map may address: the seven shared metas, the two tier metas and the two conformance metas.
 * Edge variables expose `$tier` alone.
 */
val QUERY_NODE_META_PROPERTIES: Set<String> =
    QUERY_META_PROPERTIES + QUERY_TIER_META_PROPERTIES + QUERY_CONFORMANCE_META_PROPERTIES

/**
 * The most CURRENT conformance records (open, of live entities, across every ACTIVE rule) a read may load to answer `$rules` or
 * `$violations` (2.42.0): above it the query is refused with `WORKSPACE_TOO_LARGE` and its own message. A query that reads neither meta
 * never loads a record.
 */
const val MAX_QUERY_CONFORMANCE_RECORDS = 100_000

/**
 * Stable diagnostic codes — the wire contract the SPA switches on. Every code is an ERROR:
 * a query is either accepted whole or refused, the strict posture of every registry check.
 */
object QueryDiagnosticCodes {
    /** Lexical or grammatical failure (unterminated string, unexpected token, …). */
    const val SYNTAX = "SYNTAX"

    /** A Cypher feature outside the accepted subset, named in the message. */
    const val UNSUPPORTED = "UNSUPPORTED"

    const val UNKNOWN_LABEL = "UNKNOWN_LABEL"
    const val UNKNOWN_RELATION = "UNKNOWN_RELATION"
    const val UNKNOWN_PROPERTY = "UNKNOWN_PROPERTY"
    const val UNKNOWN_VARIABLE = "UNKNOWN_VARIABLE"
    const val DUPLICATE_VARIABLE = "DUPLICATE_VARIABLE"

    /**
     * An edge variable used where it is not allowed: in RETURN, with any key other than `$tier`,
     * or `r.$tier` on a variable-length edge (2.18.0 — `r.$tier` on a SINGLE-hop edge variable
     * is the one accepted use; relations carry no other properties in Toadie).
     */
    const val RELATIONSHIP_VARIABLE_REFERENCE = "RELATIONSHIP_VARIABLE_REFERENCE"
    const val RANGE_INVALID = "RANGE_INVALID"
    const val LIMIT_INVALID = "LIMIT_INVALID"

    /** Plain MATCH patterns that share no node variable — a cartesian product, refused. */
    const val DISCONNECTED_PATTERN = "DISCONNECTED_PATTERN"
    const val TOO_MANY_PATTERNS = "TOO_MANY_PATTERNS"
    const val TOO_MANY_VARIABLES = "TOO_MANY_VARIABLES"
    const val QUERY_TOO_LONG = "QUERY_TOO_LONG"

    /** Evaluation refused: the deadline passed (`entityQuery.deadlineMillis`). No position. */
    const val DEADLINE_EXCEEDED = "DEADLINE_EXCEEDED"

    /** Evaluation refused: more than [MAX_QUERY_BINDINGS] intermediate rows. No position. */
    const val BINDING_LIMIT = "BINDING_LIMIT"

    /**
     * Evaluation refused (2.4.0 — `.claude/docs/security.md` "Entity read memory budget"): the
     * combined shown-plus-target row set exceeds the process-wide entity read budget, with or
     * without a `query`. No position — this is a workspace-scale refusal, not a text one.
     */
    const val WORKSPACE_TOO_LARGE = "WORKSPACE_TOO_LARGE"

    /**
     * A check query (2.46.0) the Errors report did not evaluate this time: no `entity-query` permit was free, other
     * reads held the ledger, or the report's check budget was spent. Reported on the check's own saved-query row.
     */
    const val CHECK_NOT_EVALUATED = "CHECK_NOT_EVALUATED"

    /** A check query (2.46.0) returned more entities than the report lists (`MAX_CHECK_ENTITIES`); no entity row is added. */
    const val CHECK_TOO_BROAD = "CHECK_TOO_BROAD"
}

/**
 * One problem with a query, positioned in the SOURCE text (1-based line/column, end exclusive)
 * when it has a position — evaluation-time refusals carry none. [suggestion] is the nearest
 * known name for the UNKNOWN_* codes ("did you mean …"), absent otherwise. Rendered by the SPA
 * both as an editor lint marker and as a list row; the SAME shape rides the graph GET's `400`
 * problem body (`EntityQueryProblem`) and the `/query/check` `200` payload.
 */
@Serializable
data class QueryDiagnostic(
    val code: String,
    val message: String,
    val line: Int? = null,
    val column: Int? = null,
    val endLine: Int? = null,
    val endColumn: Int? = null,
    val suggestion: String? = null,
)

/**
 * The parser's and validator's failure: one or more [diagnostics]. The parser stops at its
 * FIRST syntax error (a recursive-descent parser cannot resynchronize meaningfully), the
 * validator reports EVERY finding it can. Never thrown by evaluation — the budget has its own
 * exception, mapped by the service.
 */
class QueryException(val diagnostics: List<QueryDiagnostic>) : RuntimeException(
    diagnostics.joinToString("; ") { d ->
        if (d.line != null) "${d.line}:${d.column} ${d.message}" else d.message
    },
) {
    constructor(diagnostic: QueryDiagnostic) : this(listOf(diagnostic))
}

/**
 * PR2 (`entities/EntityService.kt`'s `graph`): thrown when a `query` filter fails to parse,
 * fails validation, or exhausts its evaluation budget — the ONE findings-bearing `400` this
 * feature uses (the `entities.EntityInvalidException`/`EntityInvalidProblem` idiom,
 * `infra/validation/InvalidPayloadException.kt`). Carries the FULL [diagnostics] list so the
 * SPA can paint them on the query bar without a second `/query/check` round trip.
 */
class EntityQueryInvalidException(val diagnostics: List<QueryDiagnostic>) : InvalidPayloadException(
    diagnostics.joinToString("; ") { d -> if (d.line != null) "${d.line}:${d.column} ${d.message}" else d.message },
) {
    override fun problemJson(title: String, status: Int, instance: String?): String =
        invalidPayloadJson.encodeToString(
            EntityQueryProblem.serializer(),
            EntityQueryProblem(title = title, status = status, detail = message, instance = instance, diagnostics = diagnostics),
        )
}

/**
 * [ch.nokillswit.plugins.ProblemDetail]'s own shape plus [diagnostics] — the `getEntityGraph`
 * `400` body (`EntityQueryInvalid` response in the OpenAPI contract). A `400` that is not about
 * the query text itself (a repeated scalar parameter, an over-long `query`) is thrown as a plain
 * `BadRequestException` instead and never reaches this shape.
 */
@Serializable
data class EntityQueryProblem(
    val type: String = "about:blank",
    val title: String,
    val status: Int,
    val detail: String? = null,
    val instance: String? = null,
    val diagnostics: List<QueryDiagnostic>,
)

/** `POST /api/v1/entities/query/check` request body — the editor's live-diagnostics call. */
@Serializable
data class EntityQueryCheckRequest(val query: String)

/** `POST /api/v1/entities/query/check` response — in source order, empty when [EntityQueryCheckRequest.query] would be accepted. */
@Serializable
data class EntityQueryCheckResponse(val diagnostics: List<QueryDiagnostic>)
