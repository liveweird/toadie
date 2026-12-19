package ch.nokillswit.conformance

import ch.nokillswit.entities.MAX_ENTITIES_TOTAL
import ch.nokillswit.entities.SharedRepositoryEntry
import ch.nokillswit.entities.SharedRepositoryHolder
import kotlinx.coroutines.flow.filterNotNull
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager

/** How many holders of one address a group names: a reader sees the others (at most three) and so needs its own row plus three. */
private const val NAMED_HOLDERS = 4

/** The characters of a `REPOSITORY_SHARED` message besides the address and the names: the fixed sentences and `and N more`. */
private const val MESSAGE_FIXED_CHARS = 330

/** The characters of the finding's code and of the `properties.` prefix of its field, counted besides the property name. */
private const val FINDING_FIXED_CHARS = 27

/** The heap of one finding object and its list slot, besides its characters (the figure `estimatedFindingsBytes` uses). */
private const val FINDING_OBJECT_BYTES = 160L

private const val BYTES_PER_CHAR = 2L

/**
 * The heap of one row's `sharedRepository` member besides its characters: the object, its list of at most three others and their slots.
 * The address and the holders' names are the group's own strings (never copied per row), but the response estimate and the booking count
 * their characters per row anyway, as the finding's, so a larger body is refused before it exists. Shared with `errorsResponseEstimate`.
 */
internal const val SHARED_REPOSITORY_REF_BYTES = 96L

/**
 * One repository address held by more than one active entity (the Port Errors report's `REPOSITORY_SHARED`,
 * `.claude/docs/conformance.md` "The repository index"). [holders] is how many active entities hold it (at least two); [named] is the
 * first [NAMED_HOLDERS] of them in `blueprint/identifier` order, so ANY holder's three other holders are among them.
 */
internal class SharedRepositoryGroup(val repository: String, val holders: Int, val named: MutableList<SharedRepositoryHolder>) {
    /**
     * The finding AND `sharedRepository` member every holder outside [named] shares (their three other holders are the first three, the
     * same for all of them): built once for the property [outsiderProperty], so a group of thousands holds ONE message string and ONE
     * member, not one per holder.
     */
    var outsider: SharedRepositoryEntry? = null
    var outsiderProperty: String? = null

    /** The characters of the address and the named holders' `blueprint/identifier` labels: the part of a row that is this group's. */
    fun holderChars(): Int = repository.length + named.sumOf { it.blueprint.length + 1 + it.identifier.length }

    /** The characters of the longest message any holder of this group is told: the address, the names and the fixed text. */
    fun messageChars(): Int = MESSAGE_FIXED_CHARS + holderChars()
}

/**
 * Every active entity whose address is shared, by entity id. The stored index is what a runner is resolved against, so this follows the
 * INDEX, not the entity documents: it lags an edit until the next reconcile, exactly like the `AMBIGUOUS_ENTITY` it explains.
 */
internal class SharedRepositories(val groupByEntity: Map<UInt, SharedRepositoryGroup>) {
    /**
     * What the report will hold because of these groups, booked BEFORE it is built (`ErrorInputs.charge`): the groups themselves (an
     * address and at most four named holders once per group, an id and a pointer per holder) and, for EVERY holder, the finding and the
     * `sharedRepository` member its row will carry for [repositoryProperty] — an upper bound, since only the shown holders get a row and
     * the holders outside a group's named four share one finding and one member instance, while the response estimate that comes later
     * counts every row's characters.
     */
    fun estimatedBytes(repositoryProperty: String): Long {
        val groups = groupByEntity.values.toSet()
        val groupBytes = groups.sumOf { group ->
            GROUP_BYTES + BYTES_PER_CHAR * group.holderChars()
        }
        val findingBytes = groupByEntity.values.sumOf {
            FINDING_OBJECT_BYTES + BYTES_PER_CHAR * (FINDING_FIXED_CHARS + repositoryProperty.length + it.messageChars()) +
                SHARED_REPOSITORY_REF_BYTES + BYTES_PER_CHAR * it.holderChars()
        }
        return groupBytes + ENTRY_BYTES * groupByEntity.size + findingBytes
    }

    companion object {
        val NONE = SharedRepositories(emptyMap())
        private const val ENTRY_BYTES = 48L
        private const val GROUP_BYTES = 256L
    }
}

/**
 * The shared-address statement: ONE read of `conformance_repositories` joined to ACTIVE entities and ACTIVE blueprints (the join
 * [entitiesByRepository] of `ConformanceReportWrite.kt` resolves a runner against, so the two agree on who "holds" an address), the
 * addresses with a count above one, ordered so each group's first holders come first (`COLLATE "C"`: byte order, one answer whatever
 * the database's locale). A holder row is NUMBERS only (group, rank in the group, the group's holder count, the entity id): the address
 * travels once per group (its first row) and the labels only for the first [NAMED_HOLDERS] holders, so ten thousand holders of one
 * 500-character address are ten thousand small rows and one address, never ten thousand addresses. Bounded by the entity cap — the join
 * cannot return more rows than there are active entities — and a `LIMIT` of that cap says so to the planner and to a reader. No
 * parameters.
 */
private val SHARED_REPOSITORIES_SQL = """
    SELECT x.g, x.n, x.c, x.id,
           CASE WHEN x.n = 1 THEN x.repository END,
           CASE WHEN x.n <= $NAMED_HOLDERS THEN x.blueprint END,
           CASE WHEN x.n <= $NAMED_HOLDERS THEN x.identifier END
    FROM (
        SELECT p.repository, e.id, b.identifier AS blueprint, e.identifier,
               dense_rank() OVER (ORDER BY p.repository) AS g,
               row_number() OVER (
                   PARTITION BY p.repository
                   ORDER BY b.identifier COLLATE "C", e.identifier COLLATE "C", e.id
               ) AS n,
               count(*) OVER (PARTITION BY p.repository) AS c
        FROM conformance_repositories p
        JOIN entities e ON e.id = p.entity_id AND e.marked_as_deleted = false
        JOIN blueprints b ON b.id = e.blueprint_id AND b.marked_as_deleted = false
    ) x
    WHERE x.c > 1
    ORDER BY x.g, x.n
    LIMIT $MAX_ENTITIES_TOTAL
""".trimIndent()

/**
 * The addresses held by more than one active entity, read inside the caller's (Errors report) transaction — a sanctioned cross-feature
 * table read (`persistence.md`), scalar columns only, never an entity `document`. The caller reads it only while conformance is
 * enabled, so an index left behind by a later-disabled feature is never reported. Sharing is judged over the whole workspace: the
 * report's `blueprint`/`q`/`team` filters choose the rows SHOWN, never who counts as a holder. Rows are folded into the groups as they
 * arrive, so the only transient is one small row at a time.
 */
internal suspend fun loadSharedRepositories(): SharedRepositories {
    val byEntity = HashMap<UInt, SharedRepositoryGroup>()
    var current: SharedRepositoryGroup? = null
    var currentGroup = -1L
    TransactionManager.current().exec(SHARED_REPOSITORIES_SQL, emptyList(), StatementType.SELECT) { row ->
        SharedRow(
            group = checkNotNull(row.get(0, Long::class.javaObjectType)),
            rank = checkNotNull(row.get(1, Long::class.javaObjectType)).toInt(),
            holders = checkNotNull(row.get(2, Long::class.javaObjectType)).toInt(),
            id = checkNotNull(row.get(3, Int::class.javaObjectType)).toUInt(),
            repository = row.get(4, String::class.java),
            blueprint = row.get(5, String::class.java),
            identifier = row.get(6, String::class.java),
        )
    }?.filterNotNull()?.collect { row ->
        if (row.group != currentGroup) {
            // The first row of a group (rank 1) carries its address; the rows come ordered by group, then rank.
            current = SharedRepositoryGroup(checkNotNull(row.repository), row.holders, ArrayList(NAMED_HOLDERS))
            currentGroup = row.group
        }
        val owner = checkNotNull(current)
        if (row.rank <= NAMED_HOLDERS) {
            owner.named += SharedRepositoryHolder(row.id, checkNotNull(row.blueprint), checkNotNull(row.identifier))
        }
        byEntity[row.id] = owner
    }
    return SharedRepositories(byEntity)
}

/** One row of [SHARED_REPOSITORIES_SQL]: numbers, and text only where the statement sends it (see there). */
private class SharedRow(
    val group: Long,
    val rank: Int,
    val holders: Int,
    val id: UInt,
    val repository: String?,
    val blueprint: String?,
    val identifier: String?,
)
