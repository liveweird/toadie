package ch.nokillswit.entities

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.blueprints.SYSTEM_USER_BLUEPRINT
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.db.quantizedForInList
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll

/**
 * `EntityService`'s consolidated READ machinery (2.4.0 — `.claude/docs/persistence.md` "Entity
 * read memory budget"), split into its own file purely to keep `EntityService.kt` under the
 * repo's `LargeClass` threshold (`config/detekt/detekt.yml`) — every declaration here is either
 * a plain top-level helper or takes its `EntityService.ActiveBlueprint`/`EntityService.Entities`
 * inputs as parameters, the SAME `entities/EntityFilter.kt` idiom (file-local `typealias`es —
 * uniquely named, since two files of one package may not both declare a private `Entities` —,
 * no ambient `EntityService` receiver, ordinary suspend functions run inside the CALLER's
 * already-open transaction).
 */

private typealias ReadActiveBlueprint = EntityService.ActiveBlueprint
private typealias ReadEntities = EntityService.Entities

private fun active(): Op<Boolean> = ReadEntities.markedAsDeleted eq false

/**
 * `octet_length(column)` — the STORED byte length, read straight off PostgreSQL without ever
 * bringing the value itself into the application layer ([loadReadSet]'s up-front admission
 * charge). An `entities/`-owned copy (internal since 2.49.0: the shared workspace's build reads the same lengths): the write-side
 * workspace-byte-budget check defines its OWN `octetLengthOf` (this service's read side and the write side never share the
 * helper, by design — see the feature's own scaffold comment).
 */
internal fun octetLengthOf(column: Expression<*>): CustomFunction<Long?> = CustomFunction("octet_length", LongColumnType(), column)

/**
 * `char_length(column)` — the CHARACTER count, [octetLengthOf]'s companion: where the two agree the value is ASCII and the JVM keeps it
 * as one byte per character (compact strings), where they differ it may be stored as UTF-16 (two bytes per character,
 * [RowLength.rawHeap]). Unlike `octet_length` PostgreSQL has to read (and decompress) a TOASTed value to count it, but the row scan that
 * follows reads it anyway, so the cost is one more pass inside the database over bytes that are about to be fetched, and nothing
 * on the wire.
 */
internal fun charLengthOf(column: Expression<*>): CustomFunction<Long?> = CustomFunction("char_length", LongColumnType(), column)

/** Decodes ONLY the `relations` (or `properties`) top-level key of a stored document — see [WorkspaceRow]. */
@kotlinx.serialization.Serializable
internal data class DocumentRelationsOnly(val relations: JsonObject = JsonObject(emptyMap()))

@kotlinx.serialization.Serializable
internal data class DocumentPropertiesOnly(val properties: JsonObject = JsonObject(emptyMap()))

/** `blueprintJson`'s settings, but tolerating the ONE sibling top-level key each partial decode above ignores. */
internal val partialDocumentJson = Json(blueprintJson) { ignoreUnknownKeys = true }

/** [WorkspaceRow]'s raw, undecoded columns — bundled into ONE param so the constructor stays under the repo's `LongParameterList` cap. */
internal data class RawEntityColumns(
    val id: UInt,
    val blueprintId: UInt,
    val blueprint: String,
    val identifier: String,
    val title: String,
    val icon: String?,
    val teamRaw: String?,
    val documentRaw: String,
    val createdAt: Long,
    val updatedAt: Long,
    val sourceUrl: String?,
)

/**
 * One workspace row as every whole-workspace reader sees it (2.49.0: one surface for two implementations) — a [LoadedRow] read by
 * [loadReadSet] for this request alone, or a `LeasedRow` (`EntitySharedRead.kt`) wrapping a row of the shared generation. [skeleton]
 * is the relations + team decode, [full] additionally `properties` (charged to the reader's reservation and memoized on the reader's
 * own row object), [keptProperties] only the named ones of them (2.81.0, what a query reads), [peekFull] a one-shot scan of
 * `properties` that is neither charged nor kept. [view] is the [EntityRowView] every
 * computed-property/aggregation/query lookup touches.
 */
internal sealed interface WorkspaceRow {
    val id: UInt
    val blueprintId: UInt
    val blueprint: String
    val identifier: String
    val title: String
    val icon: String?
    val createdAt: Long
    val updatedAt: Long

    /** The `source_url` column, for [SOURCE_MISSING] (`EntityErrors.kt`) — a bare column read, no sync/baseline state. */
    val sourceUrl: String?

    /** Length of the stored `document` text: what a reader sizes a response made of the rows' own content by. */
    val documentLength: Int

    /** This row's [entityFindings] when the shared workspace already judged them (2.77.0); null = the reader judges the row itself. */
    val findings: List<EntityFinding>? get() = null

    /** Whether this row matched the CALLER's own predicate (as opposed to being loaded only as a validation/lookup target). */
    val shown: Boolean

    fun skeleton(): IndexedRow

    fun full(): IndexedRow

    fun peekFull(): IndexedRow

    /** At least the `properties` named by [keys], out of [document]: only the named ones are charged and memoized. */
    fun keptProperties(keys: Set<String>, document: () -> JsonObject = { peekFull().document.properties }): JsonObject

    /** At least the `properties` named by [keys]: what this row keeps when that covers them, otherwise a [peekFull]. Keeps nothing new. */
    fun peekNamed(keys: Set<String>): JsonObject

    val view: EntityRowView
}

/**
 * The two lookups every whole-workspace builder resolves references through (2.49.0): an [EntitySnapshot] over a [loadReadSet] row set,
 * or the shared generation (`SharedWorkspace.kt`) — so both paths feed the same pure builders.
 */
internal interface WorkspaceLookups {
    val targetExists: TargetExists
    val rowLookup: RowLookup
}

/**
 * What [EntityService.list]/[EntityService.read] hand `toResponse`: both lookups a response is built from — the [EntityIndex] the
 * computed properties walk and the [WorkspaceLookups] the findings and the effective team resolve through. [EntitySnapshot] is the
 * whole-set implementation, `NarrowEntityIndex` (`EntityNarrowRead.kt`) the one holding only the rows a page consults.
 */
internal interface EntityLookupIndex : EntityIndex, WorkspaceLookups

internal val NO_PROPERTIES = JsonObject(emptyMap())

/**
 * How both kinds of [WorkspaceRow] read `properties`: decoded from the raw document each time they are needed and charged to THIS
 * read's [reservation] for exactly what stays on the row. One reader at a time (a read evaluates its queries one after another).
 */
internal abstract class LazyWorkspaceRow(private val reservation: ReadLedger.Reservation?) : WorkspaceRow {
    private var fullRow: IndexedRow? = null
    private var keptKeys: Set<String> = emptySet()
    private var kept: JsonObject = NO_PROPERTIES

    /** A FRESH decode of `properties`, never stored by the implementation. */
    protected abstract fun decodeProperties(): JsonObject

    override fun full(): IndexedRow {
        fullRow?.let { return it }
        val base = skeleton()
        val properties = decodeProperties()
        reservation?.charge(estimatedHeapBytes(properties))
        val row = base.copy(document = EntityDocument(properties, base.document.relations))
        fullRow = row
        return row
    }

    /**
     * The full row for a reader that only SCANS [properties][EntityDocument.properties] once and keeps nothing
     * (the graph's and the Errors report's findings count, the scope read's undetermined count, a query's `$fillTier`): the memoized
     * [full] row if something already paid for it, otherwise a FRESH decode that is neither
     * stored on this row nor charged to the reservation — the decoded properties are garbage as soon as the caller
     * has counted them, so a scan never grows the retained workspace. [skeleton] is still memoized and charged
     * (relations and team are what every reader keeps).
     */
    override fun peekFull(): IndexedRow {
        fullRow?.let { return it }
        val base = skeleton()
        return base.copy(document = EntityDocument(decodeProperties(), base.document.relations))
    }

    override fun keptProperties(keys: Set<String>, document: () -> JsonObject): JsonObject {
        fullRow?.let { return it.document.properties }
        if (keptKeys.containsAll(keys)) return kept
        val wanted = keptKeys + keys
        val properties = document()
        val named = LinkedHashMap<String, JsonElement>()
        for (key in wanted) properties[key]?.let { named[key] = it }
        val next = if (named.isEmpty()) NO_PROPERTIES else JsonObject(named)
        // A row that keeps nothing holds the shared empty object. The values kept before are replaced by equal ones: only growth is new.
        reservation?.charge(keptBytes(next) - keptBytes(kept))
        keptKeys = wanted
        kept = next
        return next
    }

    override fun peekNamed(keys: Set<String>): JsonObject =
        if (fullRow == null && keptKeys.containsAll(keys)) kept else peekFull().document.properties

    private fun keptBytes(properties: JsonObject): Long = if (properties.isEmpty()) 0L else estimatedHeapBytes(properties)

    override val view: EntityRowView = WorkspaceRowView(this)
}

/**
 * One row loaded by [loadReadSet] — RAW only inside its own transaction, no decode
 * (`.claude/docs/persistence.md` "Entity read memory budget"). [skeleton] decodes `relations` +
 * `team` and charges [reservation] exactly once (memoized); `properties` are read as every [LazyWorkspaceRow] reads them. [view]
 * is the [EntityRowView] every computed-property/aggregation/query lookup actually touches — its `properties` accessor is the
 * ONE thing in this whole read path that can still throw [ReadBudgetExceeded] after the
 * transaction that loaded the row has already closed (the query-evaluation path).
 */
internal class LoadedRow(
    private val raw: RawEntityColumns,
    override val shown: Boolean,
    private val reservation: ReadLedger.Reservation?,
) : LazyWorkspaceRow(reservation) {
    override val id: UInt get() = raw.id
    override val blueprintId: UInt get() = raw.blueprintId
    override val blueprint: String get() = raw.blueprint
    override val identifier: String get() = raw.identifier
    override val title: String get() = raw.title
    override val icon: String? get() = raw.icon
    override val createdAt: Long get() = raw.createdAt
    override val updatedAt: Long get() = raw.updatedAt
    override val sourceUrl: String? get() = raw.sourceUrl
    override val documentLength: Int get() = raw.documentRaw.length

    private var skeletonRow: IndexedRow? = null

    override fun skeleton(): IndexedRow {
        skeletonRow?.let { return it }
        val relations = partialDocumentJson.decodeFromString<DocumentRelationsOnly>(raw.documentRaw).relations
        val team = raw.teamRaw?.let { blueprintJson.decodeFromString<JsonElement>(it) }
        reservation?.charge(estimatedHeapBytes(relations) + (team?.let(::estimatedHeapBytes) ?: 0L))
        val document = EntityDocument(JsonObject(emptyMap()), relations)
        val row = IndexedRow(blueprint, identifier, title, icon, createdAt, updatedAt, document, team)
        skeletonRow = row
        return row
    }

    override fun decodeProperties(): JsonObject =
        partialDocumentJson.decodeFromString<DocumentPropertiesOnly>(raw.documentRaw).properties
}

/** The [EntityRowView] of any [WorkspaceRow]: `properties` through [WorkspaceRow.full] (charged by the row's own reader). */
internal class WorkspaceRowView(private val owner: WorkspaceRow) : EntityRowView {
    override val blueprint get() = owner.blueprint
    override val identifier get() = owner.identifier
    override val title get() = owner.title
    override val icon get() = owner.icon
    override val createdAt get() = owner.createdAt
    override val updatedAt get() = owner.updatedAt
    override val team get() = owner.skeleton().team
    override val relations get() = owner.skeleton().document.relations
    override val properties get() = owner.full().document.properties
    override fun keptProperties(keys: Set<String>, document: () -> JsonObject) = owner.keptProperties(keys, document)
    override fun peekProperties() = owner.peekFull().document.properties
}

private fun ResultRow.toWorkspaceRow(
    blueprintsById: Map<UInt, ReadActiveBlueprint>,
    shownIds: Set<UInt>,
    reservation: ReadLedger.Reservation?,
): LoadedRow {
    val blueprint = blueprintsById.getValue(this[ReadEntities.blueprintId].value)
    val id = this[ReadEntities.id].value
    val raw = RawEntityColumns(
        id = id,
        blueprintId = blueprint.id,
        blueprint = blueprint.identifier,
        identifier = this[ReadEntities.identifier],
        title = this[ReadEntities.title],
        icon = this[ReadEntities.icon],
        teamRaw = this[ReadEntities.team],
        documentRaw = this[ReadEntities.document],
        createdAt = this[ReadEntities.createdAt],
        updatedAt = this[ReadEntities.updatedAt],
        sourceUrl = this[ReadEntities.sourceUrl],
    )
    return LoadedRow(raw, shown = id in shownIds, reservation = reservation)
}

/**
 * One snapshot of active rows for every blueprint [targetExists]/[rowLookup]/computed-property
 * evaluation might be asked about: relation targets, `_team`/`_user` (format-team/user property
 * checks and the team finding), every blueprint an Inherited `ownership.path` might walk through,
 * and — when the caller's target set widens it — every blueprint a mirror/aggregation property
 * might touch ([computedPathBlueprints]) — loaded ONCE per call by [loadReadSet]
 * (`.claude/docs/persistence.md`), rows decoded lazily and once each
 * ([WorkspaceRow.skeleton]/[WorkspaceRow.full]). Implements [EntityIndex] so
 * `EntityComputed.kt`/`EntityAggregation.kt` never query the database mid-evaluation; [inbound]
 * is itself `by lazy` so `update`/`graph` (which never ask for it) never pay for building it, and
 * building it charges only [WorkspaceRow.skeleton] (relations), never `properties`.
 */
internal class EntitySnapshot(
    rows: List<WorkspaceRow>,
    blueprintsByIdentifier: Map<String, ReadActiveBlueprint>,
    private val blueprintsById: Map<UInt, ReadActiveBlueprint>,
) : EntityLookupIndex {
    private data class Key(val blueprintId: UInt, val identifier: String)

    private val rowsByKey: Map<Key, WorkspaceRow> = rows.associateBy { Key(it.blueprintId, it.identifier) }
    private val idByIdentifier: Map<String, UInt> = blueprintsByIdentifier.mapValues { it.value.id }

    override val targetExists: TargetExists = { targetBlueprint, entityId ->
        val id = idByIdentifier[targetBlueprint]
        id != null && Key(id, entityId) in rowsByKey
    }

    override val rowLookup: RowLookup = { blueprint, identifier -> row(blueprint, identifier)?.asOwned() }

    override fun row(blueprint: String, identifier: String): EntityRowView? {
        val id = idByIdentifier[blueprint] ?: return null
        return rowsByKey[Key(id, identifier)]?.view
    }

    private val inboundIndex: Map<Key, List<Inbound>> by lazy {
        val index = mutableMapOf<Key, MutableList<Inbound>>()
        rowsByKey.values.forEach { sourceRow ->
            val sourceBlueprint = blueprintsById[sourceRow.blueprintId] ?: return@forEach
            val sourceView = sourceRow.view
            sourceBlueprint.definition.relations.forEach { (relationId, relationDef) ->
                val targetId = idByIdentifier[relationDef.target] ?: return@forEach
                val values = hopTargetIdentifiers(sourceView.relations[relationId], relationDef.many)
                values.forEach { value ->
                    index.getOrPut(Key(targetId, value)) { mutableListOf() } += Inbound(sourceView, relationId)
                }
            }
        }
        index
    }

    override fun inbound(blueprint: String, identifier: String): List<Inbound> {
        val id = idByIdentifier[blueprint] ?: return emptyList()
        return inboundIndex[Key(id, identifier)].orEmpty()
    }
}

/**
 * The narrower ("targets only") set [loadReadSet] widens a `shownPredicate`-only read with:
 * relation targets, `_team`/`_user`, every blueprint an Inherited `ownership.path` might walk
 * through, and — when [computed] — every blueprint a mirror/aggregation property might touch
 * ([computedPathBlueprints]). The pure set computation the pre-2.4.0 `loadSnapshot` used to do
 * inline (`.claude/docs/persistence.md`).
 */
internal fun narrowTargets(
    definitions: Collection<BlueprintDefinition>,
    definitionsByIdentifier: Map<String, BlueprintDefinition>,
    computed: Boolean,
): Set<String> {
    val relationTargets = definitions.flatMap { it.relations.values.map { relation -> relation.target } }.toSet()
    val ownershipTargets = definitions.flatMap { ownershipPathBlueprints(it, definitionsByIdentifier) }.toSet()
    val computedTargets =
        if (computed) definitions.flatMap { computedPathBlueprints(it, definitionsByIdentifier) }.toSet() else emptySet()
    return relationTargets + ownershipTargets + computedTargets + SYSTEM_TEAM_BLUEPRINT + SYSTEM_USER_BLUEPRINT
}

/** Which rows a reader decodes IN PASSING ([WorkspaceRow.peekFull]) — [loadReadSet] prepays the largest of them at the full ratio. */
internal enum class PeekedRows {
    /** None: the reader keeps what it decodes (or decodes nothing). */
    NONE,

    /** The shown rows (the graph, the Errors report: findings are counted for what is shown). */
    SHOWN,

    /** Every loaded row (the scope read's undetermined count walks the subject blueprints' rows, shown or not). */
    ALL,
}

/**
 * What [loadReadSet] prepays per row (`EntityReadBudget.kt` carries the calibration): a SHOWN row at [shownRatio] — REQUIRED, so a new
 * reader must choose (the SKELETON ratio for a scan that keeps relations and team only and decodes `properties` in passing, the FULL
 * ratio for one that retains them) —, a TARGET-only row at [targetRatio] (raw only by default; the scope read and a graph query, which
 * decode every row's skeleton, pass the skeleton ratio), what a query [keeps] of the `properties` of the rows it reads, shown or
 * target ([KeptProperties.room]), and, for the rows named by [peeks], the one largest row decoded in passing at the full ratio on top.
 */
internal data class ReadAdmission(
    val shownRatio: Long,
    val targetRatio: Long = ENTITY_TARGET_ADMISSION_RATIO,
    val keeps: KeptProperties = KeptProperties.NONE,
    val peeks: PeekedRows = PeekedRows.NONE,
)

/** For a reader that loads only lookup/validation TARGETS (no shown predicate): `shownRatio` is never applied, so it is the safe one. */
internal val TARGETS_ONLY_ADMISSION = ReadAdmission(shownRatio = ENTITY_FULL_ROW_RATIO)

/**
 * One row's stored size: [octets] = `octet_length(document) + octet_length(team)` (what the ledger is calibrated in), [chars] = the same
 * with `char_length`. PostgreSQL stores UTF-8; the JVM keeps a String of Latin-1 content at one byte per char but ANY other character
 * turns the whole String into UTF-16 (two bytes per char), so the raw string's heap is [octets] when the two agree (ASCII) and
 * `2 x chars` otherwise (which is at most the octets for a text of mostly 2-byte characters and up to twice them for ASCII with one
 * non-Latin-1 character).
 */
internal class RowLength(val id: UInt, val blueprintId: UInt, val octets: Long, val chars: Long) {
    val rawHeap: Long get() = if (octets == chars) octets else 2L * chars

    /** The row admitted at [ratio] x its octets, with its raw heap counted as stored and the per-row objects ([rowOverheadBytes]) added. */
    fun admitted(ratio: Long): Long = (ratio - 1) * octets + rawHeap + rowOverheadBytes(ratio)
}

/** The up-front estimate for [lengths] (`loadReadSet`): every row at its ratio, what a query keeps, the scan's one transient decode. */
internal fun ReadAdmission.estimate(
    lengths: List<RowLength>,
    shownIds: Set<UInt>,
    blueprintsByIdentifier: Map<String, ReadActiveBlueprint>,
): Long {
    val rows = lengths.sumOf { row -> row.admitted(if (row.id in shownIds) shownRatio else targetRatio) }
    return rows + keptRoom(lengths, blueprintsByIdentifier).total + largestPeek(lengths, shownIds)
}

/** The room of what a query [ReadAdmission.keeps] of the rows among [lengths] it reads the `properties` of. */
private fun ReadAdmission.keptRoom(lengths: List<RowLength>, blueprintsByIdentifier: Map<String, ReadActiveBlueprint>): KeptRoom {
    val read = keeps.blueprints.mapNotNull { blueprintsByIdentifier[it]?.id }.toSet()
    return keeps.room(lengths.filter { it.blueprintId in read }.map { it.octets })
}

/** The largest row a scan decodes in passing ([WorkspaceRow.peekFull]): garbage once read, but alive while it is being read. */
private fun ReadAdmission.largestPeek(lengths: List<RowLength>, shownIds: Set<UInt>): Long = lengths
    .filter {
        when (peeks) {
            PeekedRows.NONE -> false
            PeekedRows.SHOWN -> it.id in shownIds
            PeekedRows.ALL -> true
        }
    }
    .maxOfOrNull { (ENTITY_FULL_ROW_RATIO - 1) * it.octets + it.rawHeap } ?: 0L

/**
 * What [loadReadSet] answers. [pinnedBytes] is the part of the prepaid estimate no decode ever charges — every row's raw string and its
 * per-row objects, and the one row decoded in passing: a reader that keeps the rows alive while it builds its response charges it
 * first (the conversion export), so the response never draws on room the rows still occupy. Every row is counted as a decoded one, so it
 * fits an admission of at least the skeleton ratio. Zero without a reservation.
 */
internal class ReadSet(val rows: List<WorkspaceRow>, val snapshot: EntitySnapshot, val pinnedBytes: Long = 0)

/**
 * ONE consolidated entity read (2.4.0 — `.claude/docs/persistence.md` "Entity read memory
 * budget"), replacing the former `loadSnapshot`/`loadWorkspaceSnapshot`/graph's own raw row
 * SELECT: loads every row [shownPredicate] matches PLUS every active row of [targetIdentifiers]
 * inside ONE transaction (the CALLER's — this is an ordinary suspend function, not a method on
 * `EntityService`, so it runs inside whatever `suspendTransaction`/`writeTransaction` the caller
 * already opened). BEFORE a single document/team value crosses the wire, [reservation] RESERVES
 * the whole estimate of the combined row set — per row `octet_length(document) +
 * octet_length(team)` weighted by [admission] (a shown row at [ReadAdmission.shownRatio], a row loaded only as a target at
 * [ReadAdmission.targetRatio], the few decoded ones charged as overflow, the properties a query names as [ReadAdmission.keeps] says;
 * the raw string counted at its JVM heap ([RowLength.rawHeap]), a per-row object overhead
 * ([ROW_OVERHEAD_BYTES]) on top, and the largest row a scan decodes in passing, [WorkspaceRow.peekFull], at [ENTITY_FULL_ROW_RATIO] once
 * more) — in ONE all-or-nothing step: an
 * over-budget workspace is refused (`ReadBudgetExceeded`) before its bytes are ever fetched, and
 * nothing is held while a read is being refused. Rows come back RAW ([WorkspaceRow.skeleton]/
 * [WorkspaceRow.full] decode only when actually touched, after this call returns) and their
 * decode charges DRAW DOWN that prepaid pool (`ReadLedger.Reservation.charge`) instead of moving
 * the shared total; only an overrun is reserved on top.
 * [reservation] = `null` exempts writers (`create`/`update`, already serialized by the V28 lock)
 * from both the admission check and the later decode charges.
 */
internal suspend fun loadReadSet(
    shownPredicate: Op<Boolean>,
    targetIdentifiers: Set<String>,
    blueprintsByIdentifier: Map<String, ReadActiveBlueprint>,
    reservation: ReadLedger.Reservation?,
    admission: ReadAdmission,
): ReadSet {
    val blueprintsById = blueprintsByIdentifier.values.associateBy { it.id }
    val targetIds = targetIdentifiers.mapNotNull { blueprintsByIdentifier[it]?.id }
    val targetPredicate: Op<Boolean> = if (targetIds.isEmpty()) Op.FALSE else ReadEntities.blueprintId inList targetIds
    val combinedPredicate = active() and (shownPredicate or targetPredicate)

    val shownIds = ReadEntities.select(ReadEntities.id).where { active() and shownPredicate }
        .map { it[ReadEntities.id].value }.toList().toSet()

    var pinnedBytes = 0L
    reservation?.let {
        val docLen = octetLengthOf(ReadEntities.document)
        val teamLen = octetLengthOf(ReadEntities.team)
        val docChars = charLengthOf(ReadEntities.document)
        val teamChars = charLengthOf(ReadEntities.team)
        val lengths = ReadEntities.select(ReadEntities.id, ReadEntities.blueprintId, docLen, teamLen, docChars, teamChars)
            .where { combinedPredicate }
            .map { row ->
                RowLength(
                    row[ReadEntities.id].value,
                    row[ReadEntities.blueprintId].value,
                    octets = (row[docLen] ?: 0L) + (row[teamLen] ?: 0L),
                    chars = (row[docChars] ?: 0L) + (row[teamChars] ?: 0L),
                )
            }
            .toList()
        it.reserve(admission.estimate(lengths, shownIds, blueprintsByIdentifier))
        it.charge(admission.keptRoom(lengths, blueprintsByIdentifier).transient)
        pinnedBytes = lengths.sumOf { length -> length.rawHeap + ROW_OVERHEAD_BYTES } + admission.largestPeek(lengths, shownIds)
    }

    val rows = ReadEntities.selectAll().where { combinedPredicate }
        .orderBy(ReadEntities.id, SortOrder.ASC)
        .map { it.toWorkspaceRow(blueprintsById, shownIds, reservation) }
        .toList()

    return ReadSet(rows, EntitySnapshot(rows, blueprintsByIdentifier, blueprintsById), pinnedBytes)
}

/**
 * The narrowed read's content fetch (2.60.0, `EntityNarrowRead.kt`): the active rows of [ids] — at most [NARROW_ROWS_PER_STATEMENT] per
 * statement, so no result reaches one 256-message r2dbc batch — as raw, lazily decoded [LoadedRow]s of this request ([reservation]
 * charges their decodes against the admission the caller already reserved), in id order. Only the columns [toWorkspaceRow] reads. The
 * `IN` list is padded to a power of two ([quantizedForInList]) so the statement cache holds at most eight texts for it.
 */
internal suspend fun loadRowsById(
    ids: List<UInt>,
    blueprintsById: Map<UInt, ReadActiveBlueprint>,
    reservation: ReadLedger.Reservation?,
): List<LoadedRow> = ids.sorted().chunked(NARROW_ROWS_PER_STATEMENT).flatMap { chunk ->
    ReadEntities
        .select(
            ReadEntities.id, ReadEntities.blueprintId, ReadEntities.identifier, ReadEntities.title, ReadEntities.icon,
            ReadEntities.team, ReadEntities.document, ReadEntities.createdAt, ReadEntities.updatedAt, ReadEntities.sourceUrl,
        )
        .where { active() and (ReadEntities.id inList chunk.quantizedForInList(NARROW_ROWS_PER_STATEMENT)) }
        .orderBy(ReadEntities.id, SortOrder.ASC)
        .map { it.toWorkspaceRow(blueprintsById, emptySet(), reservation) }
        .toList()
}

/** Rows (and identity keys) per statement of a narrowed read: every result stays below one 256-message batch. */
internal const val NARROW_ROWS_PER_STATEMENT = 200
