package ch.nokillswit.entities

import ch.nokillswit.infra.db.octetLength
import kotlinx.coroutines.flow.singleOrNull
import org.jetbrains.exposed.v1.core.Case
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Sum
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.longLiteral
import org.jetbrains.exposed.v1.r2dbc.select

/**
 * What an entity WRITE reads (2.69.0, `.claude/docs/persistence.md` "A write reads what it judges"; the write twin of
 * `EntityNarrowRead.kt`). Every create, update, sync, bulk row, source-sync row and import row runs under the V28 lock and, until 2.69.0,
 * loaded every active row of every blueprint its document might name, content included, only so [entityFindings] could ask whether a few
 * named targets EXIST. A write now runs its own pure judge against a recording [NarrowEntityIndex], probes exactly the (blueprint,
 * identifier) pairs the judge asked about with the constant-text identity probe (`ENTITY_IDENTITY_PROBE_SQL`: exact, case-sensitive,
 * `storable`, in chunks), and runs the judge again on the answers. The second pass is the result: it asked nothing new, so every lookup
 * it made was answered by the database inside the same locked transaction — the answer the whole snapshot would have given, finding for
 * finding and in the same order.
 *
 * A bound ([NarrowReadLimits]) or an unanticipated lookup abandons the attempt and the caller runs today's whole read: a cap only ever
 * chooses the path, never an answer. `ENTITY_NARROW_READS=false` ([NarrowReads.enabled]) is that whole read for every write.
 */

/**
 * Runs [judge] over the existence of the targets it asks about, resolved by identity inside the CALLER's open write transaction: the
 * keys of the blueprints in [allowed] (the whole set `narrowTargets` would have loaded) are probed, every other blueprint answers
 * absent exactly as the whole snapshot does. Returns null when narrowing is off or the attempt gave up (counted and logged like a read's
 * abandon); the caller then runs [judge] against a [loadReadSet] snapshot.
 *
 * [judge] must be PURE and cheap: it is run once to record what it asks (every unknown answer is "absent") and once more on the answers,
 * and again for any key a later pass asks that no earlier pass did, up to [NarrowReadLimits.maxRounds]. The pass that asks nothing
 * new is the one returned, so a judge whose questions depend on earlier answers is still exact or abandoned, never wrong.
 */
internal suspend fun <T> NarrowReads.judgeByIdentity(
    activeBlueprints: List<EntityService.ActiveBlueprint>,
    allowed: Set<String>,
    judge: (TargetExists) -> T,
): T? {
    if (!enabled) return null
    val blueprintsByIdentifier = activeBlueprints.associateBy { it.identifier }
    val blueprintsById = activeBlueprints.associateBy { it.id }
    val index = NarrowEntityIndex(
        blueprintsByIdentifier, allowed, emptySet(), EntitySnapshot(emptyList(), blueprintsByIdentifier, blueprintsById), limits,
    )
    return try {
        settle(index, blueprintsByIdentifier, limits.maxRounds, judge)
    } catch (abandon: NarrowReadAbandoned) {
        noteAbandon(abandon, NarrowSite.WRITE)
        null
    }
}

private suspend fun <T> settle(
    index: NarrowEntityIndex,
    blueprintsByIdentifier: Map<String, EntityService.ActiveBlueprint>,
    maxRounds: Int,
    judge: (TargetExists) -> T,
): T {
    repeat(maxRounds) {
        index.beginPass()
        val result = judge(index.targetExists)
        val wants = index.pendingDemands()
        if (wants.isEmpty()) return result
        resolve(index, wants, blueprintsByIdentifier, reservation = null)
    }
    index.exhaustedRounds()
}

/**
 * What the create caps read, in ONE statement over the active rows (2.69.0): the workspace's entity count, the blueprint's own count and
 * the document+team byte sum — what the three statements of `checkCaps` returned one by one, from one scan.
 */
internal data class WorkspaceTotals(val entities: Long, val blueprintEntities: Long, val bytes: Long)

internal suspend fun readWorkspaceTotals(blueprintId: UInt): WorkspaceTotals {
    val table = EntityService.Entities
    val entities = table.id.count()
    val blueprintEntities = Sum(Case().When(table.blueprintId eq blueprintId, longLiteral(1)).Else(longLiteral(0)), LongColumnType())
    val documentSum = Sum(octetLength(table.document), LongColumnType())
    val teamSum = Sum(octetLength(table.team), LongColumnType())
    val row = table.select(entities, blueprintEntities, documentSum, teamSum).where { table.markedAsDeleted eq false }.singleOrNull()
        ?: error("an aggregate SELECT without GROUP BY must always answer exactly one row")
    return WorkspaceTotals(
        entities = row[entities],
        blueprintEntities = row.getOrNull(blueprintEntities) ?: 0L,
        bytes = (row.getOrNull(documentSum) ?: 0L) + (row.getOrNull(teamSum) ?: 0L),
    )
}
