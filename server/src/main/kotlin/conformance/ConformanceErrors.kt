package ch.nokillswit.conformance

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll

/**
 * One stored rule whose scope is unhealthy — a row of the Port-world Errors report (`entities/EntityErrors.kt`, class 7). The rule
 * carries a [scopeHealth] code (`.claude/docs/conformance.md` "Reconciliation"): report-only, it never blocks anything. A rule that is
 * merely non-compliant is NOT a row (decision D4: non-compliance lives on the Conformance page).
 */
@Serializable
data class RuleErrorRow(
    val key: String,
    val name: String,
    val status: String,
    val url: String,
    val scopeHealth: String,
    /** Absent from the report when `null`: the Port Errors report's encoder omits null members (`blueprintJson`). */
    val lastReconciledAt: Long? = null,
)

/** What the Errors report reads of the mirror: the unhealthy rows and how many non-deleted rules were looked at. */
internal class StoredRuleHealth(val rows: List<RuleErrorRow>, val checked: Int)

/**
 * The key-ordered rows of every non-deleted rule whose `scope_health` is set, and the count of non-deleted rules, read inside the
 * caller's (Errors report) transaction — a sanctioned cross-feature table read (`persistence.md`, the V45 paragraph), the
 * [loadStoredMappings] idiom of `conversion/MappingErrors.kt`: scalar columns only, never `document`, and bounded by
 * `conformance.maxRules`. The caller reads it only while conformance is enabled, so a health value left behind by a
 * later-disabled feature is never reported.
 */
internal suspend fun loadStoredRuleHealth(): StoredRuleHealth {
    val rules = ConformanceService.Rules
    val live = rules.deleted eq false
    val checked = rules.selectAll().where { live }.count().toInt()
    val rows = rules.select(rules.key, rules.name, rules.status, rules.url, rules.scopeHealth, rules.lastReconciledAt)
        .where { live and rules.scopeHealth.isNotNull() }
        .map {
            RuleErrorRow(
                key = it[rules.key],
                name = it[rules.name],
                status = it[rules.status],
                url = it[rules.url],
                scopeHealth = checkNotNull(it[rules.scopeHealth]),
                lastReconciledAt = it[rules.lastReconciledAt],
            )
        }
        .toList()
        .sortedBy { it.key }
    return StoredRuleHealth(rows, checked)
}
