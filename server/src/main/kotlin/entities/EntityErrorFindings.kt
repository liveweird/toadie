package ch.nokillswit.entities

import ch.nokillswit.blueprints.AggregationPropertyDefinition
import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.CalculationPropertyDefinition
import ch.nokillswit.blueprints.MirrorPropertyDefinition
import ch.nokillswit.entityquery.QUERY_META_PROPERTIES
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * The Port-world Errors report's pure finding calculators — one small function per rule (the `PropertyValidation.kt` shape): a blueprint's
 * mirror, aggregation, calculation and ownership-path findings ([blueprintFindings]), an entity's ownership finding and the source-missing
 * finding of an entity or a blueprint row. Moved verbatim out of `EntityErrors.kt` (the report's DTOs, the one transaction that gathers its
 * inputs and the merge that assembles it); the finding codes stay beside the DTOs there. Nothing here reads a row or the database.
 */

/**
 * One mirror property's static path walk — the same split as [mirrorValue]'s runtime walk, minus
 * a document/[EntityIndex] (nothing here reads an entity row): a 1-segment path walks NO hop and
 * reads its terminal off the entity's OWN blueprint (`mirrorValue` drops only the last segment, so a
 * relation and a same-named property make a working self-mirror), an unknown hop relation or inactive
 * hop target blueprint stops the walk, and the terminal must be one of the seven known meta names
 * ([QUERY_META_PROPERTIES]) or a genuine (non-computed) property of the LANDED blueprint — a
 * terminal naming a computed id or an unknown key would resolve to absent for EVERY entity, never
 * just some.
 */
internal fun mirrorPathFindings(
    ownIdentifier: String,
    id: String,
    mirror: MirrorPropertyDefinition,
    ownDefinition: BlueprintDefinition,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): EntityFinding? {
    val field = "mirrorProperties.$id"
    val segments = mirror.path.split('.').map { it.trim() }.filter { it.isNotEmpty() }
    if (segments.isEmpty()) return EntityFinding(MIRROR_PATH_STALE, field, "path '${mirror.path}' is blank")
    val hops = segments.dropLast(1)
    val terminal = segments.last()
    var currentIdentifier = ownIdentifier
    var currentDefinition = ownDefinition
    for ((index, segment) in hops.withIndex()) {
        val relation = currentDefinition.relations[segment]
            ?: return EntityFinding(MIRROR_PATH_STALE, field, "hop ${index + 1} '$segment' is not a relation of '$currentIdentifier'")
        val target = blueprintsByIdentifier[relation.target]
            ?: return EntityFinding(MIRROR_PATH_STALE, field, "hop ${index + 1} '$segment' targets inactive blueprint '${relation.target}'")
        currentIdentifier = relation.target
        currentDefinition = target
    }
    return mirrorTerminalFinding(field, terminal, currentIdentifier, currentDefinition)
}

/** [mirrorPathFindings]'s terminal check, split out purely to keep its own [ReturnCount] under the gate. */
private fun mirrorTerminalFinding(
    field: String,
    terminal: String,
    landedIdentifier: String,
    landedDefinition: BlueprintDefinition,
): EntityFinding? {
    if (terminal.startsWith("$")) {
        return if (terminal in QUERY_META_PROPERTIES) {
            null
        } else {
            EntityFinding(MIRROR_PATH_STALE, field, "terminal '$terminal' is not a supported meta-property")
        }
    }
    if (terminal in computedPropertyIds(landedDefinition)) {
        return EntityFinding(
            MIRROR_PATH_STALE, field, "terminal '$terminal' is a computed property of '$landedIdentifier' and never resolves",
        )
    }
    if (terminal !in landedDefinition.schema.properties) {
        return EntityFinding(MIRROR_PATH_STALE, field, "terminal '$terminal' is not a property of '$landedIdentifier'")
    }
    return null
}

/**
 * One `pathFilter` entry's static walk — mirrors [relatedEntities]'s `pathFilterCandidates` split
 * without a document: `fromBlueprint`/`path` must be present, `from` must name either this
 * blueprint or [target], and the walk itself (forward from THIS blueprint, or reverse starting at
 * [target] and ending back at this blueprint) must never break. [target]'s own existence is
 * V27-guaranteed (an aggregation target can never be deleted while referenced) and never checked
 * here.
 */
internal fun aggregationPathFindings(
    field: String,
    ownIdentifier: String,
    ownDefinition: BlueprintDefinition,
    agg: AggregationPropertyDefinition,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): List<EntityFinding> =
    agg.pathFilter.orEmpty().mapNotNull { entry ->
        aggregationPathEntryFinding(field, ownIdentifier, ownDefinition, agg.target, entry, blueprintsByIdentifier)
    }

private fun aggregationPathEntryFinding(
    field: String,
    ownIdentifier: String,
    ownDefinition: BlueprintDefinition,
    target: String,
    entry: JsonObject,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): EntityFinding? {
    val from = (entry["fromBlueprint"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return EntityFinding(AGGREGATION_PATH_STALE, field, "pathFilter entry is missing 'fromBlueprint'")
    val path = (entry["path"] as? JsonArray)?.filterIsInstance<JsonPrimitive>()?.filter { it.isString }?.map { it.content }.orEmpty()
    if (path.isEmpty()) {
        return EntityFinding(AGGREGATION_PATH_STALE, field, "pathFilter entry for '$from' has an empty path")
    }
    if (path.size > MAX_COMPUTED_HOPS) {
        return EntityFinding(AGGREGATION_PATH_STALE, field, "pathFilter entry for '$from' exceeds $MAX_COMPUTED_HOPS hops")
    }
    return when (from) {
        ownIdentifier -> forwardPathFinding(field, ownIdentifier, ownDefinition, path, target, blueprintsByIdentifier)
        target -> reversePathFinding(field, ownIdentifier, target, path, blueprintsByIdentifier)
        else -> EntityFinding(AGGREGATION_PATH_STALE, field, "pathFilter fromBlueprint '$from' must be '$ownIdentifier' or '$target'")
    }
}

/** [AGGREGATION_PATH_STALE] on [field] with [message] — shortens every call site below under the line-length gate. */
private fun aggPathFinding(field: String, message: String) = EntityFinding(AGGREGATION_PATH_STALE, field, message)

private fun forwardPathFinding(
    field: String,
    ownIdentifier: String,
    ownDefinition: BlueprintDefinition,
    path: List<String>,
    target: String,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): EntityFinding? {
    var currentIdentifier = ownIdentifier
    var currentDefinition = ownDefinition
    path.forEachIndexed { index, relationId ->
        val relation = currentDefinition.relations[relationId]
            ?: return aggPathFinding(field, "forward hop ${index + 1} '$relationId' is not a relation of '$currentIdentifier'")
        val targetDefinition = blueprintsByIdentifier[relation.target]
            ?: return aggPathFinding(field, "forward hop ${index + 1} targets inactive blueprint '${relation.target}'")
        if (index == path.lastIndex && relation.target != target) {
            return aggPathFinding(field, "forward path ends at '${relation.target}', not the aggregation target '$target'")
        }
        currentIdentifier = relation.target
        currentDefinition = targetDefinition
    }
    return null
}

private fun reversePathFinding(
    field: String,
    ownIdentifier: String,
    target: String,
    path: List<String>,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): EntityFinding? {
    var currentIdentifier = target
    // target's own existence is V27-guaranteed; a defensive absent-map lookup never fires in practice.
    var currentDefinition = blueprintsByIdentifier[target] ?: return null
    path.forEachIndexed { index, relationId ->
        val relation = currentDefinition.relations[relationId]
            ?: return aggPathFinding(field, "reverse hop ${index + 1} '$relationId' is not a relation of '$currentIdentifier'")
        val targetDefinition = blueprintsByIdentifier[relation.target]
            ?: return aggPathFinding(field, "reverse hop ${index + 1} targets inactive blueprint '${relation.target}'")
        currentIdentifier = relation.target
        currentDefinition = targetDefinition
    }
    return if (currentIdentifier != ownIdentifier) {
        aggPathFinding(field, "reverse path ends at '$currentIdentifier', not this blueprint '$ownIdentifier'")
    } else {
        null
    }
}

/**
 * [AggregationCalculationSpec]'s two blueprint-dependent fields — never checked by
 * [EntityAggregation.kt] itself (it just skips a non-numeric/unparsable value at runtime): a
 * `calculationBy: "property"` spec's `property` must be a `type: number` property of [target],
 * and a non-meta `measureTimeBy` must be a property of [target] (any type — [measuredTimeMillis]
 * only requires it be a parseable date-time STRING, which this static check cannot verify, so a
 * present-but-wrong-shape property is a runtime absence, not a report finding).
 */
internal fun aggregationPropertyFindings(
    field: String,
    agg: AggregationPropertyDefinition,
    targetDefinition: BlueprintDefinition?,
): List<EntityFinding> {
    val findings = mutableListOf<EntityFinding>()
    val spec = agg.calculationSpec
    if (spec.calculationBy == "property") {
        val propertyId = spec.property
        val propertyDefinition = propertyId?.let { targetDefinition?.schema?.properties?.get(it) }
        if (propertyDefinition == null || propertyDefinition.type != "number") {
            findings += EntityFinding(
                AGGREGATION_PROPERTY_STALE, field,
                "calculationSpec.property '$propertyId' is not a number property of '${agg.target}'",
            )
        }
    }
    val measureTimeBy = spec.measureTimeBy
    if (measureTimeBy != null && measureTimeBy !in setOf("\$createdAt", "\$updatedAt")) {
        if (targetDefinition?.schema?.properties?.containsKey(measureTimeBy) != true) {
            findings += EntityFinding(
                AGGREGATION_PROPERTY_STALE, field,
                "calculationSpec.measureTimeBy '$measureTimeBy' is not a property of '${agg.target}'",
            )
        }
    }
    return findings
}

/** One aggregation property's combined path + property findings. */
internal fun aggregationFindings(
    ownIdentifier: String,
    ownDefinition: BlueprintDefinition,
    id: String,
    agg: AggregationPropertyDefinition,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): List<EntityFinding> {
    val field = "aggregationProperties.$id"
    val pathFindings = aggregationPathFindings(field, ownIdentifier, ownDefinition, agg, blueprintsByIdentifier)
    val targetDefinition = blueprintsByIdentifier[agg.target]
    return pathFindings + aggregationPropertyFindings(field, agg, targetDefinition)
}

/**
 * One calculation property's compile verdict, via [check] ([JqEvaluator.calculationVerdict] in
 * production) — never evaluates the expression, so a hostile `calculationProperties` entry costs
 * nothing extra to report beyond what its OWN entity reads already pay.
 */
internal fun calculationFindings(
    id: String,
    blueprintIdentifier: String,
    def: CalculationPropertyDefinition,
    check: (String, String) -> CalculationVerdict,
): EntityFinding? {
    val field = "calculationProperties.$id"
    return when (val verdict = check(def.calculation, "$blueprintIdentifier.$id")) {
        CalculationVerdict.Ok -> null
        CalculationVerdict.Quarantined -> EntityFinding(
            CALCULATION_QUARANTINED, field,
            "This server instance quarantined the calculation after it exceeded its deadline — restart or edit it to retry",
        )
        is CalculationVerdict.CompileFailed -> EntityFinding(CALCULATION_COMPILE_FAILED, field, verdict.message)
    }
}

/**
 * One blueprint's `ownership.path` static walk — the same give-up rules as [ownershipHop]'s
 * runtime walk, minus a document/[RowLookup]. Critically, [inheritedTeam]'s runtime walk STOPS
 * at the FIRST hop that lands on a Direct/absent blueprint, never even looking at later path
 * segments — so this static walk must do the same: a hop's relation gone, `many`, or its target
 * blueprint inactive is stale ONLY for a hop that is actually reached (hop 1 always resolves —
 * write-time guarantees `path.first()` names a relation of THIS blueprint,
 * `BlueprintValidation.kt`'s `requirePathSegments` — so only a REACHED hop 2+ can drift); the
 * walk is stale only if it consumes the WHOLE path while every landed blueprint stayed Inherited.
 */
internal fun ownershipPathFindings(
    identifier: String,
    definition: BlueprintDefinition,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): EntityFinding? {
    if (!isInherited(definition)) return null
    val path = definition.ownership?.path?.split('.')?.filter { it.isNotBlank() }.orEmpty()
    if (path.isEmpty()) return null // write-time guarantees non-blank when Inherited; defensive only
    return walkOwnershipPath(identifier, definition, path, blueprintsByIdentifier)
}

/** [ownershipPathFindings]'s hop-by-hop walk, split out purely to keep its own [ReturnCount] under the gate. */
private fun walkOwnershipPath(
    identifier: String,
    definition: BlueprintDefinition,
    path: List<String>,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
): EntityFinding? {
    val field = "ownership.path"
    var currentIdentifier = identifier
    var currentDefinition = definition
    for ((index, segment) in path.withIndex()) {
        val relation = currentDefinition.relations[segment]
            ?: return EntityFinding(OWNERSHIP_PATH_STALE, field, "hop ${index + 1} '$segment' is not a relation of '$currentIdentifier'")
        if (relation.many) {
            return EntityFinding(OWNERSHIP_PATH_STALE, field, "hop ${index + 1} '$segment' is a many relation and cannot be walked")
        }
        val target = blueprintsByIdentifier[relation.target]
            ?: return EntityFinding(
                OWNERSHIP_PATH_STALE, field, "hop ${index + 1} '$segment' targets inactive blueprint '${relation.target}'",
            )
        currentIdentifier = relation.target
        currentDefinition = target
        // Landing on a Direct/absent blueprint is where the RUNTIME walk stops too, ignoring any
        // remaining path segments — so this static walk must never flag those as unreachable.
        if (!isInherited(currentDefinition)) return null
    }
    return EntityFinding(OWNERSHIP_PATH_STALE, field, "path is exhausted at '$currentIdentifier', which is still Inherited")
}

/** One blueprint's every static finding, in class order: mirror -> calculation -> aggregation -> ownership. */
internal fun blueprintFindings(
    identifier: String,
    definition: BlueprintDefinition,
    blueprintsByIdentifier: Map<String, BlueprintDefinition>,
    check: (String, String) -> CalculationVerdict,
): List<EntityFinding> {
    val findings = mutableListOf<EntityFinding>()
    definition.mirrorProperties.forEach { (id, mirror) ->
        mirrorPathFindings(identifier, id, mirror, definition, blueprintsByIdentifier)?.let { findings += it }
    }
    definition.calculationProperties.forEach { (id, calc) ->
        calculationFindings(id, identifier, calc, check)?.let { findings += it }
    }
    definition.aggregationProperties.forEach { (id, agg) ->
        findings += aggregationFindings(identifier, definition, id, agg, blueprintsByIdentifier)
    }
    ownershipPathFindings(identifier, definition, blueprintsByIdentifier)?.let { findings += it }
    return findings
}

/**
 * One entity's ownership finding: [OWNERSHIP_UNRESOLVED] when its blueprint is Inherited, its
 * effective [team] is empty, and its blueprint does NOT already carry [OWNERSHIP_PATH_STALE]
 * ([pathStale]) — the suppression rule (the path is the root cause, not each individual entity).
 * A Direct/absent blueprint, or one with a non-empty effective team, never trips (the documented
 * non-goal: an unowned Direct/absent entity is unremarkable and never reported).
 */
internal fun ownershipFinding(definition: BlueprintDefinition, team: List<String>, pathStale: Boolean): EntityFinding? {
    if (!isInherited(definition) || pathStale || team.isNotEmpty()) return null
    return EntityFinding(OWNERSHIP_UNRESOLVED, "team", "This entity's Inherited ownership path did not resolve to a team")
}

/**
 * [SOURCE_MISSING] — the `catalog/Errors.kt` twin, one level over: the opposite kind of
 * report-only finding (the reference is OPTIONAL on writes, never a save blocker), entity AND
 * (2.10.0) blueprint rows alike. `null`/blank [sourceUrl] both mean "no reference" — the write
 * path already folds a blank submission to `null` (`sanitizedSourceUrl`), but a defensive blank
 * check costs nothing here. [subject] names the row kind in the message ("entity"/"blueprint").
 */
internal fun sourceMissingFinding(sourceUrl: String?, subject: String): EntityFinding? =
    if (sourceUrl.isNullOrBlank()) EntityFinding(SOURCE_MISSING, "source", "This $subject has no source reference") else null
