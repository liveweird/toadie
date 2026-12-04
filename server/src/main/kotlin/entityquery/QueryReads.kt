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
 * Which entities' decoded `properties` a query keeps alive while it runs (2.47.0): nothing, the entities of the named blueprints, or
 * (when unsure) the whole workspace. The graph read admits a row of such a blueprint at the full decoded-row ratio, every other row at the
 * skeleton ratio (`entities/EntityReadBudget.kt`).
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
 * them when the blueprint has a tiered property. The row is that of the variable's blueprint labels, taken from EVERY labelled mention
 * of the variable (an `OPTIONAL MATCH` and an `EXISTS` block included, unlike [subjectReads]); a variable with no labelled mention,
 * or an anonymous node pattern with no label, reads ALL blueprints. A pure AST walk — conservative: unsure means [PropertyReads.All].
 */
fun Query.propertyReads(): PropertyReads {
    val clauses = matches + optionals
    val nodes = clauses.flatMap { clause -> clause.allPatterns().flatMap { it.nodes } }
    val labelsByVariable = nodes.filter { it.variable != null }
        .groupBy({ it.variable }, { it.labels }).mapValues { (_, mentions) -> mentions.flatten().toSet() }
    val reads = mutableListOf<Set<String>>()
    nodes.filter { node -> node.properties.keys.any(::readsProperties) }
        .forEach { node -> reads += (node.variable?.let { labelsByVariable[it] } ?: node.labels.toSet()) }
    clauses.forEach { clause ->
        clause.where?.propertyOperands().orEmpty().filter { readsProperties(it.key) }
            .forEach { operand -> reads += labelsByVariable[operand.variable].orEmpty() }
    }
    return when {
        reads.isEmpty() -> PropertyReads.None
        reads.any { it.isEmpty() } -> PropertyReads.All
        else -> PropertyReads.Blueprints(reads.flatten().toSet())
    }
}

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

private fun Expr.propertyOperands(): List<Operand.Property> = when (this) {
    is Expr.And -> left.propertyOperands() + right.propertyOperands()
    is Expr.Or -> left.propertyOperands() + right.propertyOperands()
    is Expr.Not -> operand.propertyOperands()
    is Expr.Exists -> where?.propertyOperands().orEmpty()
    is Expr.Compare -> listOf(left, right).filterIsInstance<Operand.Property>()
    is Expr.In -> listOf(left, right).filterIsInstance<Operand.Property>()
    is Expr.StringOp -> listOf(left, right).filterIsInstance<Operand.Property>()
    is Expr.IsNull -> listOfNotNull(operand as? Operand.Property)
    is Expr.Truthy -> listOfNotNull(operand as? Operand.Property)
}
