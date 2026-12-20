package ch.nokillswit.entities

import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.db.currentOntologyRevision
import ch.nokillswit.infra.db.ontologyReadTransaction
import ch.nokillswit.infra.db.quantizedForInList
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager

/*
 * How a generation of the shared workspace (`SharedWorkspace.kt`) is read: whole ([loadSharedWorkspace]), or (2.80.0) from the one before
 * it, fetching only the rows that changed ([refreshSharedWorkspace]). Nearly all of a whole load is moving every row through the driver,
 * so what is needed per row before its content (its stamp, its size) comes back as ONE value for the whole table.
 */

/** The service's [SharedWorkspace] while `EntityReadSettings.sharedWorkspace` is on, loading through this file. */
internal fun EntityService.newSharedWorkspace(): SharedWorkspace? =
    if (readSettings.sharedWorkspace) {
        SharedWorkspace(
            readLedger,
            queryClock,
            load = { reservation, ticket -> loadSharedWorkspace(reservation, ticket) },
            refresh = { reservation, ticket, base -> refreshSharedWorkspace(reservation, ticket, base) },
        )
    } else {
        null
    }

private typealias SharedEntities = EntityService.Entities

/**
 * The most changed rows a refresh fetches; with more, the generation is loaded whole. Well above what one edit, sync or bulk change
 * (200 rows) touches, and few enough that fetching them stays a small part of a whole load of the 10,000-entity cap.
 */
internal const val SHARED_REFRESH_MAX_ROWS = 1_000

/** What T2 reads: everything raw, decoded only after the transaction closed. */
private class RawWorkspace(
    val revision: Long,
    val ticket: Long,
    val stamps: StoredStamps,
    val blueprints: List<EntityService.ActiveBlueprint>,
    val hierarchies: Set<String>,
    val blueprintOctets: Long,
    /** The rows taken over from the base, by id: none in a whole load. */
    val kept: Map<UInt, SharedRow>,
    val lengths: List<RowLength>,
    val columns: List<RawEntityColumns>,
)

/**
 * Reads one generation (T2): ONE read-only REPEATABLE READ snapshot whose FIRST statement is the ontology revision (the ticket taken
 * just before it), then the stamps, the active blueprints, the `HIERARCHY` values, the blueprint and row lengths, the admission
 * ([sharedBuildEstimate], reserved before a single document crosses the wire) and the raw rows in id order. Decoding and charging what
 * is kept happen after the transaction closed. [afterRevisionRead] is a test seam (a write committing between the revision and the
 * rows must not be seen).
 */
internal suspend fun EntityService.loadSharedWorkspace(
    reservation: ReadLedger.Reservation,
    ticket: () -> Long,
    afterRevisionRead: suspend () -> Unit = {},
): LoadedWorkspace =
    checkNotNull(readWorkspace(reservation, ticket, base = null, afterRevisionRead = afterRevisionRead)) {
        "a whole load has no base to refuse"
    }

/**
 * The same generation [loadSharedWorkspace] would read, with every row of [base] whose stamp is unchanged taken over as it is and only
 * the others fetched: the same snapshot and order, and the same bytes once the caller charged [LoadedWorkspace.takenOver]. Null when
 * [base] cannot serve: a blueprint or `HIERARCHY` value changed, the database was restarted (a restored or promoted one may give an old
 * stamp to a new row), the revision moved backwards, or more than [maxRows] rows changed. The caller holds a lease on [base].
 */
internal suspend fun EntityService.refreshSharedWorkspace(
    reservation: ReadLedger.Reservation,
    ticket: () -> Long,
    base: SharedGeneration,
    maxRows: Int = SHARED_REFRESH_MAX_ROWS,
    afterRevisionRead: suspend () -> Unit = {},
): LoadedWorkspace? = readWorkspace(reservation, ticket, base, maxRows, afterRevisionRead)

private suspend fun EntityService.readWorkspace(
    reservation: ReadLedger.Reservation,
    ticket: () -> Long,
    base: SharedGeneration?,
    maxRows: Int = 0,
    afterRevisionRead: suspend () -> Unit = {},
): LoadedWorkspace? {
    val raw = ontologyReadTransaction(database) {
        val taken = ticket()
        val revision = currentOntologyRevision()
        afterRevisionRead()
        val stamps = storedStamps()
        if (base != null && (revision < base.revision || stamps.definitions != base.definitionsStamp)) return@ontologyReadTransaction null
        val kept = base?.rows.orEmpty().filter { stamps.rows[it.id] == it.stamp }.associateBy { it.id }
        val changed = base?.let { stamps.rows.keys.filterNot(kept::containsKey) }
        val hierarchies = loadActiveHierarchies()
        if (base != null && (hierarchies != base.hierarchies || checkNotNull(changed).size > maxRows)) {
            return@ontologyReadTransaction null
        }
        val blueprints = loadActiveBlueprints(measured = true)
        val blueprintOctets = activeBlueprintOctets()
        val lengths = activeRowLengths(changed)
        reservation.reserve(sharedBuildEstimate(lengths, blueprintOctets))
        val columns = activeRowColumns(blueprints.associateBy { it.id }, changed)
        RawWorkspace(revision, taken, stamps, blueprints, hierarchies, blueprintOctets, kept, lengths, columns)
    } ?: return null
    reservation.charge(SHARED_BLUEPRINT_RATIO * raw.blueprintOctets)
    return LoadedWorkspace(
        raw.revision, raw.ticket, raw.decodedRows(reservation), raw.blueprints, raw.hierarchies, raw.stamps.definitions,
        fetched = raw.columns.size, takenOver = raw.kept.values.sumOf { it.retained },
    )
}

/** Every active row in id order: the fetched ones decoded and charged what they retain, the kept ones as they are. */
private fun RawWorkspace.decodedRows(reservation: ReadLedger.Reservation): List<SharedRow> {
    val lengthById = lengths.associateBy { it.id }
    val fetched = columns.associateBy { it.id }
    return stamps.rows.mapNotNull { (id, stamp) ->
        kept[id] ?: fetched[id]?.let { sharedRowOf(it, lengthById.getValue(id), stamp) }?.also { reservation.charge(it.retained) }
    }
}

/** A build's admission: every row at twice its octets plus its raw heap and [SHARED_ROW_PREPAY_BYTES], the blueprints at their ratio. */
internal fun sharedBuildEstimate(lengths: List<RowLength>, blueprintOctets: Long): Long =
    lengths.sumOf { 2 * it.octets + it.rawHeap + SHARED_ROW_PREPAY_BYTES } + SHARED_BLUEPRINT_RATIO * blueprintOctets

/** The active rows' stamps by id, in id order, and the one value standing for every active blueprint and the database's run. */
private class StoredStamps(val rows: Map<UInt, Long>, val definitions: String)

/**
 * The stamps of every active row. A row's stamp is its `xmin`, the transaction that stored it: every UPDATE, whoever makes it, stores a
 * new row version, and one transaction leaves at most one visible version of an id, so the same id with the same `xmin` is the same
 * content. `xmin` repeats only after four billion transactions, or in a database restored or promoted to an earlier state, which is
 * why `pg_postmaster_start_time()` is part of the definitions' stamp.
 */
private const val STORED_STAMPS_SQL = """
    SELECT (SELECT string_agg(id || ',' || xmin, ';' ORDER BY id) FROM entities WHERE NOT marked_as_deleted),
           (SELECT string_agg(id || ',' || xmin, ';' ORDER BY id) FROM blueprints WHERE NOT marked_as_deleted),
           extract(epoch FROM pg_postmaster_start_time())::text
"""

private suspend fun storedStamps(): StoredStamps =
    checkNotNull(
        TransactionManager.current().exec(STORED_STAMPS_SQL.trimIndent(), emptyList(), StatementType.SELECT) { row ->
            StoredStamps(
                rows = figures(row.get(0, String::class.java)).associate { (id, stamp) -> id.toUInt() to stamp },
                definitions = "${row.get(2, String::class.java)}/${row.get(1, String::class.java).orEmpty()}",
            )
        }?.toList()?.single(),
    )

/** An aggregated value taken apart: rows separated by `;`, each row's whole numbers by `,`. Null (no row) is empty. */
private fun figures(aggregated: String?): List<List<Long>> =
    aggregated?.split(';')?.map { row -> row.split(',').map(String::toLong) }.orEmpty()

internal suspend fun activeBlueprintOctets(): Long {
    val blueprints = BlueprintService.Blueprints
    val length = octetLengthOf(blueprints.definition)
    return blueprints.select(length).where { blueprints.markedAsDeleted eq false }.map { it[length] ?: 0L }.toList().sum()
}

/** The `loadReadSet` lengths, as one value: of every active row, or of the ids bound as a comma-separated list. */
private const val ROW_LENGTHS_SQL = """
    SELECT string_agg(
             id || ',' || blueprint_id || ',' || (octet_length(document) + COALESCE(octet_length(team), 0))
                || ',' || (char_length(document) + COALESCE(char_length(team), 0)), ';')
      FROM entities
     WHERE NOT marked_as_deleted
"""
private const val ONLY_IDS_SQL = " AND id = ANY (CAST(string_to_array(?, ',') AS integer[]))"

private suspend fun activeRowLengths(ids: List<UInt>?): List<RowLength> {
    if (ids != null && ids.isEmpty()) return emptyList()
    val sql = ROW_LENGTHS_SQL.trimIndent() + if (ids == null) "" else ONLY_IDS_SQL
    val args = listOfNotNull<Pair<IColumnType<*>, Any?>>(ids?.let { TextColumnType() to it.joinToString(",") })
    return TransactionManager.current().exec(sql, args, StatementType.SELECT) { row -> figures(row.get(0, String::class.java)) }
        ?.toList().orEmpty().filterNotNull().flatten()
        .map { RowLength(id = it[0].toUInt(), blueprintId = it[1].toUInt(), octets = it[2], chars = it[3]) }
}

/**
 * The active rows, raw, id ASC: every one, or those of [ids] ([loadRowsById]'s chunks and padding). A row whose blueprint is not active
 * (never expected: a blueprint with active entities cannot be deleted) is skipped.
 */
private suspend fun activeRowColumns(
    blueprintsById: Map<UInt, EntityService.ActiveBlueprint>,
    ids: List<UInt>?,
): List<RawEntityColumns> {
    val chunks = ids?.chunked(NARROW_ROWS_PER_STATEMENT) ?: listOf(null)
    return chunks.flatMap { chunk -> activeRowColumnsOf(blueprintsById, chunk?.quantizedForInList(NARROW_ROWS_PER_STATEMENT)) }
}

private suspend fun activeRowColumnsOf(
    blueprintsById: Map<UInt, EntityService.ActiveBlueprint>,
    ids: List<UInt>?,
): List<RawEntityColumns> =
    SharedEntities.select(
        SharedEntities.id, SharedEntities.blueprintId, SharedEntities.identifier, SharedEntities.title, SharedEntities.icon,
        SharedEntities.team, SharedEntities.document, SharedEntities.createdAt, SharedEntities.updatedAt, SharedEntities.sourceUrl,
    )
        .where {
            val active = SharedEntities.markedAsDeleted eq false
            if (ids == null) active else active and (SharedEntities.id inList ids)
        }
        .orderBy(SharedEntities.id, SortOrder.ASC)
        .map { row ->
            blueprintsById[row[SharedEntities.blueprintId].value]?.let { blueprint ->
                RawEntityColumns(
                    id = row[SharedEntities.id].value,
                    blueprintId = blueprint.id,
                    blueprint = blueprint.identifier,
                    identifier = row[SharedEntities.identifier],
                    title = row[SharedEntities.title],
                    icon = row[SharedEntities.icon],
                    teamRaw = row[SharedEntities.team],
                    documentRaw = row[SharedEntities.document],
                    createdAt = row[SharedEntities.createdAt],
                    updatedAt = row[SharedEntities.updatedAt],
                    sourceUrl = row[SharedEntities.sourceUrl],
                )
            }
        }
        .toList()
        .filterNotNull()
