package ch.nokillswit.entityquery

/**
 * What a conformance scope query's SUBJECT reads (`.claude/docs/conformance.md` "Undetermined
 * entities"): the blueprint [labels] of the entities the rule is about and the property ids [keys] the
 * query's plain-`MATCH` conditions test on them. An entity of those blueprints that is not in scope but
 * leaves one of those properties unset is "undetermined" — the data gap a scope hides.
 */
data class SubjectReads(val labels: List<String>, val keys: Set<String>)

/**
 * The subject is the first node of the first pattern of the first `MATCH`; it needs a variable (only a
 * variable can be read by a WHERE) and a label, taken from its first LABELLED mention anywhere in the
 * plain `MATCH` clauses (`(s)-->(t) MATCH (s:service)` still has the subject `s` of `service`). Null when
 * there is no such subject, which counts as no undetermined entities.
 *
 * The reads are every property id the subject variable is tested on in a plain `MATCH`'s `WHERE`
 * (including the inner `WHERE` of an `EXISTS { … }` block) plus the keys of inline maps on its node
 * mentions. `$` metas are not data a record can leave unset, other variables are other entities, and an
 * `OPTIONAL MATCH` never narrows the scope, so none of them count. A pure AST walk: the validator does
 * not retain what it saw, and the `Expr.existsBlocks()` walk is the precedent.
 */
fun Query.subjectReads(): SubjectReads? {
    val variable = matches.firstOrNull()?.patterns?.firstOrNull()?.nodes?.firstOrNull()?.variable ?: return null
    val mentions = matches.flatMap { clause -> clause.allPatterns().flatMap { it.nodes } }.filter { it.variable == variable }
    val labels = mentions.firstOrNull { it.labels.isNotEmpty() }?.labels ?: return null
    val keys = linkedSetOf<String>()
    mentions.forEach { node -> node.properties.keys.filterTo(keys) { !it.startsWith(META_PREFIX) } }
    matches.forEach { clause -> clause.where?.collectReads(variable, keys) }
    return SubjectReads(labels, keys)
}

private const val META_PREFIX = "$"

private fun Expr.collectReads(variable: String, into: MutableSet<String>) {
    when (this) {
        is Expr.And -> { left.collectReads(variable, into); right.collectReads(variable, into) }
        is Expr.Or -> { left.collectReads(variable, into); right.collectReads(variable, into) }
        is Expr.Not -> operand.collectReads(variable, into)
        is Expr.Exists -> where?.collectReads(variable, into)
        is Expr.Compare -> { left.collectRead(variable, into); right.collectRead(variable, into) }
        is Expr.In -> { left.collectRead(variable, into); right.collectRead(variable, into) }
        is Expr.StringOp -> { left.collectRead(variable, into); right.collectRead(variable, into) }
        is Expr.IsNull -> operand.collectRead(variable, into)
        is Expr.Truthy -> operand.collectRead(variable, into)
    }
}

private fun Operand.collectRead(variable: String, into: MutableSet<String>) {
    if (this is Operand.Property && this.variable == variable && !key.startsWith(META_PREFIX)) into += key
}

/**
 * Which entities' `properties` a query decodes while it runs (2.47.0): nothing, the entities of the named blueprints, or
 * (when unsure) the whole workspace. A read admits what the query keeps of such a row ([propertyKeys], 2.81.0) on top of its skeleton
 * (`KeptProperties`, `entities/EntityReadBudget.kt`).
 */
sealed interface PropertyReads {
    data object None : PropertyReads

    /** The blueprint [labels], as written in the query (the validator folds them; the caller resolves them the same way). */
    data class Blueprints(val labels: Set<String>) : PropertyReads

    data object All : PropertyReads
}

/**
 * The reads that decode a row's `properties`: a property operand or an inline map key that is not a node meta
 * ([QUERY_NODE_META_PROPERTIES] — `QueryRow.nodeValue` answers the seven shared metas without them) and `$fillTier`, which reads
 * them when the blueprint has a tiered property.
 *
 * The rows a read touches are those the evaluator has bound by then (`QueryEvaluator.kt`): each clause's WHERE runs as soon as that
 * clause's patterns have matched, BEFORE any later clause can narrow the variable, and an `OPTIONAL MATCH` or an `EXISTS` block never
 * narrows an outer binding. So a variable's labels are those of its INTRODUCING clause only (the union of that clause's mentions — a
 * clause's patterns all match before its WHERE); a variable first mentioned without a label reads ALL blueprints however a later
 * clause labels it. An inline map on a mention reads that mention's own labels, or — unlabelled — the labels the variable was
 * introduced with by an EARLIER clause; an `EXISTS`-local variable takes the block's own mentions. A pure AST walk — conservative:
 * unsure (an anonymous or unknown variable included) means [PropertyReads.All].
 */
fun Query.propertyReads(): PropertyReads {
    val reads = mutableListOf<Set<String>>()
    val introduced = mutableMapOf<String, Set<String>>()
    (matches + optionals).forEach { clause ->
        val earlier = introduced.toMap()
        val nodes = clause.patterns.flatMap { it.nodes }
        introduced += nodes.introducedLabels(earlier)
        nodes.forEach { node -> node.mapReads(earlier)?.let { reads += it } }
        clause.where?.collectReads(introduced, reads)
    }
    return when {
        reads.isEmpty() -> PropertyReads.None
        reads.any { it.isEmpty() } -> PropertyReads.All
        else -> PropertyReads.Blueprints(reads.flatten().toSet())
    }
}

/** Per variable first mentioned in [this] clause (absent from [earlier]): the labels of this clause's mentions; empty = unlabelled. */
private fun List<NodePattern>.introducedLabels(earlier: Map<String, Set<String>>): Map<String, Set<String>> =
    mapNotNull { node -> node.variable?.takeIf { it !in earlier }?.let { it to node.labels } }
        .groupBy({ it.first }, { it.second }).mapValues { (_, mentions) -> mentions.flatten().toSet() }

/** The labels an inline map on this node reads (empty = any blueprint), or null when the map reads no document. */
private fun NodePattern.mapReads(earlier: Map<String, Set<String>>): Set<String>? =
    if (properties.keys.none(::readsProperties)) null else labels.toSet().ifEmpty { variable?.let { earlier[it] }.orEmpty() }

private fun MutableList<Set<String>>.addOperandReads(operands: List<Operand>, scope: Map<String, Set<String>>) {
    operands.filterIsInstance<Operand.Property>().filter { readsProperties(it.key) }.forEach { this += scope[it.variable].orEmpty() }
}

private fun Expr.collectReads(scope: Map<String, Set<String>>, into: MutableList<Set<String>>) {
    when (this) {
        is Expr.And -> { left.collectReads(scope, into); right.collectReads(scope, into) }
        is Expr.Or -> { left.collectReads(scope, into); right.collectReads(scope, into) }
        is Expr.Not -> operand.collectReads(scope, into)
        is Expr.Exists -> {
            val nodes = patterns.flatMap { it.nodes }
            nodes.forEach { node -> node.mapReads(scope)?.let { into += it } }
            where?.collectReads(scope + nodes.introducedLabels(scope), into)
        }
        is Expr.Compare -> into.addOperandReads(listOf(left, right), scope)
        is Expr.In -> into.addOperandReads(listOf(left, right), scope)
        is Expr.StringOp -> into.addOperandReads(listOf(left, right), scope)
        is Expr.IsNull -> into.addOperandReads(listOf(operand), scope)
        is Expr.Truthy -> into.addOperandReads(listOf(operand), scope)
    }
}

/**
 * Every property id the query names on any variable (2.81.0): as an operand of any WHERE or a key of any inline map, `EXISTS` blocks
 * and `OPTIONAL MATCH` included. These are the only stored values the evaluator can ask a row for (`QueryRow.property`), so they are
 * the only ones a read keeps. `$fillTier` names none: it keeps its number.
 */
fun Query.propertyKeys(): Set<String> = namedKeys().filterTo(HashSet()) { it !in QUERY_NODE_META_PROPERTIES }

/**
 * The blueprint identifiers among [identifiers] whose rows these reads decode: none, ALL of them, or the named ones (labels fold
 * case-insensitively, as the validator folds them; a label that resolves to nothing — a validated query has none — means all).
 */
fun PropertyReads.resolve(identifiers: Set<String>): Set<String> = when (this) {
    PropertyReads.None -> emptySet()
    PropertyReads.All -> identifiers
    is PropertyReads.Blueprints -> {
        val resolved = labels.map { label -> identifiers.firstOrNull { it.equals(label, ignoreCase = true) } }
        if (resolved.any { it == null }) identifiers else resolved.filterNotNull().toSet()
    }
}

private fun readsProperties(key: String): Boolean = key == FILL_TIER_META || key !in QUERY_NODE_META_PROPERTIES
