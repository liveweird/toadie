package ch.nokillswit.entities

import ch.nokillswit.entityquery.QueryConformanceReads
import ch.nokillswit.entityquery.QueryConformance
import ch.nokillswit.infra.concurrency.ReadLedger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * The seam through which an entity query reads conformance (`$rules`, `$violations`; `.claude/docs/entity-query-language.md`
 * "Conformance metas"). `entities/` never imports `conformance/`: the composition root hands [EntityService] an implementation
 * (`conformance/ConformanceQueryFacts.kt`) while the feature is on, and a query reading neither meta never calls it.
 */
fun interface ConformanceFactsSource {
    /**
     * The facts [reads] asks for, by ENTITY ID, loaded inside the CALLER's read transaction and charged to its ledger [reservation] before
     * they are kept. A workspace with more current records than the cap is refused with a query-shaped `WORKSPACE_TOO_LARGE` `400`; a
     * refused ledger charge is a [ch.nokillswit.infra.concurrency.ReadBudgetExceeded] like any other read's.
     */
    suspend fun load(reads: QueryConformanceReads, reservation: ReadLedger.Reservation): ConformanceFacts
}

/**
 * What a [ConformanceFactsSource] answers: the rule keys of each entity (by id), unordered. [violationsByEntity] holds only the entities
 * with at least one NON_COMPLIANT or STALE record; a map the query did not ask for is empty.
 */
class ConformanceFacts(val rulesByEntity: Map<UInt, List<String>>, val violationsByEntity: Map<UInt, List<String>>)

/**
 * The facts of one query read, re-keyed to the evaluator's row identity (its rows carry no entity id): none while the feature is off
 * (no source) or when [reads] is empty — the rule keys come back ascending, never `null`. [rows] is the workspace the query evaluates
 * over, so a fact about an entity outside it (deleted since the facts were read) is dropped. The re-keyed copy's heap is already part of
 * the per-key and per-entity figures `ConformanceQueryFacts` books on the read's reservation, so nothing is charged here.
 */
internal suspend fun EntityService.loadQueryConformance(
    reads: QueryConformanceReads,
    rows: List<WorkspaceRow>,
    reservation: ReadLedger.Reservation,
): QueryConformance {
    val source = conformanceFacts
    if (reads.isEmpty || source == null) return QueryConformance.NONE
    val facts = source.load(reads, reservation)
    return QueryConformance(
        rulesByEntity = byIdentity(rows, facts.rulesByEntity),
        violationsByEntity = byIdentity(rows, facts.violationsByEntity),
    )
}

private fun byIdentity(rows: List<WorkspaceRow>, byId: Map<UInt, List<String>>): Map<Pair<String, String>, JsonArray> {
    if (byId.isEmpty()) return emptyMap()
    // One JsonPrimitive per distinct rule key, shared by every entity's array (the keys themselves are the rules' own Strings).
    val primitives = HashMap<String, JsonPrimitive>()
    val keyed = HashMap<Pair<String, String>, JsonArray>(byId.size * 2)
    rows.forEach { row ->
        byId[row.id]?.let { keys ->
            keyed[row.blueprint to row.identifier] = JsonArray(keys.sorted().map { key -> primitives.getOrPut(key) { JsonPrimitive(key) } })
        }
    }
    return keyed
}
