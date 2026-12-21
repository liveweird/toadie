package ch.nokillswit.entityquery

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * The query-only conformance metas (2.42.0, `.claude/docs/entity-query-language.md` "Conformance metas"): `n.$rules` (the keys of
 * the rules the entity is in scope of, EXEMPT ones included) and `n.$violations` (the keys of the rules it is NON_COMPLIANT or STALE
 * against), both arrays of rule keys in ascending order and never `null`. Pure: the evaluator never reads a database, so the facts
 * are HANDED to it ([QueryConformance]) by a read that loaded them once.
 */

/** Where a query's text will be used: an ordinary read, or a conformance rule's SCOPE (which may not read the conformance metas). */
enum class QueryUse { READ, SCOPE }

/**
 * Which conformance metas a query reads — decided by a pure AST walk, so a query reading neither loads no conformance fact — and, per
 * meta, WHICH rule keys it can tell apart ([ruleKeys], [violationKeys]; null = the whole array, every key). A set is given only when
 * every mention of the meta is a membership test against one string literal (see [conformanceReads]): the read may then load just those
 * rules' records, and an entity's array holding only those keys answers every such test exactly as the whole array would.
 */
data class QueryConformanceReads(
    val rules: Boolean,
    val violations: Boolean,
    val ruleKeys: Set<String>? = null,
    val violationKeys: Set<String>? = null,
) {
    val isEmpty: Boolean get() = !rules && !violations
}

/**
 * Whether [this] reads `$rules` and/or `$violations`: as an operand of any WHERE (an `EXISTS { … }` block's included) or as a key of an
 * inline property map on any node pattern (an `EXISTS` block's patterns included). The variable is not looked at: an edge variable
 * carrying either meta is refused by the validator before anything is evaluated.
 *
 * A meta is NARROWED to a key set only when EVERY mention of it is one operand of an `IN` whose other operand is a string literal
 * (`'ADR-0042' IN s.$rules`, either order, under `NOT`/`AND`/`OR`, in an `EXISTS` block or an `OPTIONAL MATCH`'s WHERE): `IN`
 * is exact element equality (`inList`) and a meta is never `null`, so such a test cannot tell an array from the same array restricted to
 * the literals the query names. Any other mention — a comparison (`= []` sees every key), `IS NULL`, a bare operand, a string operator,
 * an inline-map key, an `IN` against a property, a number, `null` or a list literal, or against the other meta — leaves it whole.
 */
fun Query.conformanceReads(): QueryConformanceReads {
    val keys = namedKeys()
    val mentions = MetaMentions()
    (matches + optionals).forEach { clause ->
        clause.allPatterns().forEach { pattern -> pattern.nodes.forEach { node -> node.properties.keys.forEach(mentions::whole) } }
        clause.where?.let(mentions::walk)
    }
    val rules = RULES_META in keys
    val violations = VIOLATIONS_META in keys
    return QueryConformanceReads(
        rules = rules,
        violations = violations,
        ruleKeys = if (rules) mentions.narrowed(RULES_META) else null,
        violationKeys = if (violations) mentions.narrowed(VIOLATIONS_META) else null,
    )
}

/** The mentions of the two conformance metas in one query: the string literals each is tested against, and which need the whole array. */
private class MetaMentions {
    private val literals = QUERY_CONFORMANCE_META_PROPERTIES.associateWith { HashSet<String>() }
    private val whole = HashSet<String>()

    /** [key] (a property id or a meta) is read as the whole array when it is a conformance meta. */
    fun whole(key: String) {
        if (key in literals) whole += key
    }

    private fun whole(operand: Operand) {
        if (operand is Operand.Property) whole(operand.key)
    }

    /** The literals the meta [key] is tested against, or null when some mention needs the whole array. */
    fun narrowed(key: String): Set<String>? = if (key in whole) null else literals.getValue(key)

    fun walk(expr: Expr) {
        when (expr) {
            is Expr.And -> { walk(expr.left); walk(expr.right) }
            is Expr.Or -> { walk(expr.left); walk(expr.right) }
            is Expr.Not -> walk(expr.operand)
            is Expr.Exists -> expr.where?.let(::walk)
            is Expr.In -> if (!membership(expr.left, expr.right) && !membership(expr.right, expr.left)) {
                whole(expr.left)
                whole(expr.right)
            }
            is Expr.Compare -> { whole(expr.left); whole(expr.right) }
            is Expr.StringOp -> { whole(expr.left); whole(expr.right) }
            is Expr.IsNull -> whole(expr.operand)
            is Expr.Truthy -> whole(expr.operand)
        }
    }

    /** Records `meta IN 'literal'` (or the mirror) when [meta] is a conformance meta and [probe] a string literal; false otherwise. */
    private fun membership(meta: Operand, probe: Operand): Boolean {
        if (meta !is Operand.Property || meta.key !in literals) return false
        val literal = (probe as? Operand.Value)?.literal?.value as? JsonPrimitive ?: return false
        if (!literal.isString) return false
        literals.getValue(meta.key) += literal.content
        return true
    }
}

/** Every key, property id or meta, [this] names after a variable or in an inline map, `EXISTS` blocks included. */
internal fun Query.namedKeys(): Set<String> {
    val keys = HashSet<String>()
    (matches + optionals).forEach { clause ->
        clause.allPatterns().forEach { pattern -> pattern.nodes.forEach { node -> keys += node.properties.keys } }
        clause.where?.operandKeys(keys)
    }
    return keys
}

private fun Expr.operandKeys(into: MutableSet<String>) {
    when (this) {
        is Expr.And -> { left.operandKeys(into); right.operandKeys(into) }
        is Expr.Or -> { left.operandKeys(into); right.operandKeys(into) }
        is Expr.Not -> operand.operandKeys(into)
        is Expr.Exists -> where?.operandKeys(into)
        is Expr.Compare -> { left.addKey(into); right.addKey(into) }
        is Expr.In -> { left.addKey(into); right.addKey(into) }
        is Expr.StringOp -> { left.addKey(into); right.addKey(into) }
        is Expr.IsNull -> operand.addKey(into)
        is Expr.Truthy -> operand.addKey(into)
    }
}

private fun Operand.addKey(into: MutableSet<String>) {
    if (this is Operand.Property) into += key
}

/**
 * The conformance facts of one query evaluation, keyed by the evaluator's own row identity — (blueprint identifier, entity identifier),
 * byte-exact — each entity's rule keys ALREADY ascending and already the evaluator's [JsonArray] (one shared `JsonPrimitive` per
 * rule key, built once by the read that loaded the facts). An entity absent from a map has none and answers ONE shared empty array,
 * and [NONE] (no facts: the feature is off, or the query reads neither meta) answers it for every entity, so a meta is never `null`.
 */
class QueryConformance(
    private val rulesByEntity: Map<Pair<String, String>, JsonArray>,
    private val violationsByEntity: Map<Pair<String, String>, JsonArray>,
) {
    /** `$rules` of the entity [key], as the evaluator's value. */
    fun rules(key: Pair<String, String>): JsonArray = rulesByEntity[key] ?: NO_KEYS

    /** `$violations` of the entity [key], as the evaluator's value. */
    fun violations(key: Pair<String, String>): JsonArray = violationsByEntity[key] ?: NO_KEYS

    companion object {
        private val NO_KEYS = JsonArray(emptyList())

        val NONE = QueryConformance(emptyMap(), emptyMap())
    }
}
