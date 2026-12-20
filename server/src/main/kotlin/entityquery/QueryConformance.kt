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

/** Which conformance metas a query reads — decided by a pure AST walk, so a query reading neither loads no conformance fact. */
data class QueryConformanceReads(val rules: Boolean, val violations: Boolean) {
    val isEmpty: Boolean get() = !rules && !violations
}

/**
 * Whether [this] reads `$rules` and/or `$violations`: as an operand of any WHERE (an `EXISTS { … }` block's included) or as a key of an
 * inline property map on any node pattern (an `EXISTS` block's patterns included). The variable is not looked at: an edge variable
 * carrying either meta is refused by the validator before anything is evaluated.
 */
fun Query.conformanceReads(): QueryConformanceReads {
    val keys = namedKeys()
    return QueryConformanceReads(rules = RULES_META in keys, violations = VIOLATIONS_META in keys)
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
 * byte-exact — with the rule keys of each entity ALREADY ascending. An entity absent from a map has none, and [NONE] (no facts: the
 * feature is off, or the query reads neither meta) answers `[]` for every entity, so a meta is never `null`.
 */
class QueryConformance(
    private val rulesByEntity: Map<Pair<String, String>, List<String>>,
    private val violationsByEntity: Map<Pair<String, String>, List<String>>,
) {
    /** `$rules` of the entity [key], as the evaluator's value. */
    fun rules(key: Pair<String, String>): JsonArray = array(rulesByEntity[key])

    /** `$violations` of the entity [key], as the evaluator's value. */
    fun violations(key: Pair<String, String>): JsonArray = array(violationsByEntity[key])

    private fun array(keys: List<String>?): JsonArray = JsonArray(keys.orEmpty().map(::JsonPrimitive))

    companion object {
        val NONE = QueryConformance(emptyMap(), emptyMap())
    }
}
