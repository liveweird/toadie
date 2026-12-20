package ch.nokillswit.entities

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.infra.concurrency.ReadLedger
import java.util.concurrent.atomic.AtomicLongArray
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.slf4j.LoggerFactory

/**
 * Narrow list/read (2.60.0, `.claude/docs/security.md` "A page or single read fetches only the rows its answer consults"): a page, or a
 * single entity, is answered from the rows its OWN answer consults, never from every row of every blueprint it might touch.
 *
 * Today's read ([loadReadSet] over [narrowTargets]) loads and reserves every active row of every relation-target, ownership-path and
 * computed-path blueprint. What a response really needs from another row is small and decidable by identity: [entityFindings] asks whether
 * a named row EXISTS, the effective team and the mirror/aggregation landings read the few rows a page row's relation values name. So the
 * read runs the response's own pure functions ([computedSubjectOf], [entityFindings], [probeComputedLookups]) against a recording
 * [NarrowEntityIndex] inside the read transaction, rounds of "ask, fetch what was named" until a pass asks nothing new, and then seals it:
 * the last pass is an exact rehearsal of the response pass, so the response sees the answer the whole-blueprint snapshot would have given
 * for every key it asks — a row that exists, the same row's content, or an absence — which is why the responses are byte-identical.
 *
 * An aggregation's INBOUND question ("who points at this entity") is asked by the target's identifier (2.82.0, [ENTITY_INBOUND_PROBE_SQL]):
 * the V66 index names every row of the source blueprints ([inboundAggregationBlueprints]) that MAY point at it, those are loaded, and the
 * exact answer is read from their relations by the same [EntitySnapshot.inbound] index the whole snapshot builds.
 *
 * Not narrowed: the whole-path fallback itself ([withNarrowFallback]). Any cap or an unanticipated lookup abandons the narrowed attempt,
 * whose reservation is closed, and the read runs once more exactly as 2.59.0 did. A cap only ever chooses the path; it never changes an
 * answer.
 */
private val log = LoggerFactory.getLogger("ch.nokillswit.entities.EntityNarrowRead")

/** Identity keys per probe statement ([NARROW_ROWS_PER_STATEMENT]'s twin: every result stays below one 256-message r2dbc batch). */
private const val NARROW_CHUNK = NARROW_ROWS_PER_STATEMENT

/**
 * The bounds of one narrowed read's discovery — constructor-injectable so a test can reach each abandon path without a huge fixture.
 * Exceeding one is never an error: the read falls back to the whole path.
 */
class NarrowReadLimits(
    /** Distinct identities probed in one read, the inbound questions ("who points at this one") included. */
    val maxIdentities: Int = 4_096,
    /** Characters of the identifiers those probes carry. */
    val maxIdentifierChars: Long = 262_144,
    /** Passes (a pass that asks nothing new seals the index). */
    val maxRounds: Int = 24,
    /** Lookups the discovery passes make in all. */
    val maxLookups: Int = 200_000,
) {
    init {
        require(maxIdentities > 0 && maxIdentifierChars > 0 && maxRounds > 0 && maxLookups > 0) { "narrow read limits must be positive" }
    }
}

/** Why a narrowed attempt gave up (the counter test seam names them; the first four are caps, logged at INFO). */
internal enum class NarrowAbandon(val capped: Boolean) {
    IDENTITIES(true),
    IDENTIFIER_CHARS(true),
    ROUNDS(true),
    LOOKUPS(true),

    /** The sealed index was asked a key no pass had asked (a probe gap): never expected, logged at WARN. */
    UNDEMANDED_LOOKUP(false),

    /** An inbound question about a blueprint no aggregation of the page names as a source, or the unfiltered inbound read. */
    INBOUND_SOURCE(false),
}

/** Whether the narrowed attempt that gave up was a read or a write (the abandon log line says which). */
internal enum class NarrowSite { READ, WRITE }

/** The abandon signal: no stack (a control-flow value); it propagates through `withWaitingReservation`, which closes the reservation. */
internal class NarrowReadAbandoned(val reason: NarrowAbandon, val counts: String) : RuntimeException(reason.name, null, false, false)

/**
 * `entityRead.narrowReads` as one service instance holds it, plus the abandon counters ([abandons] is the test seam: a parity run must
 * count zero on the sample ontology).
 */
internal class NarrowReads(
    val enabled: Boolean,
    val limits: NarrowReadLimits,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val abandoned = AtomicLongArray(NarrowAbandon.entries.size)
    private val loggedAt = AtomicLongArray(NarrowAbandon.entries.size)

    /** [limits] for an attempt that runs narrowed, null for the whole path. */
    fun limitsIf(narrow: Boolean): NarrowReadLimits? = limits.takeIf { narrow }

    fun abandons(reason: NarrowAbandon): Long = abandoned.get(reason.ordinal)

    val totalAbandons: Long get() = NarrowAbandon.entries.sumOf { abandons(it) }

    internal fun count(reason: NarrowAbandon) {
        abandoned.incrementAndGet(reason.ordinal)
    }

    /**
     * Whether this abandon's log line is due: at most one per [LOG_INTERVAL_MILLIS] per reason, so a workload that keeps crossing a cap
     * (every page of a wide fan-out) cannot flood the log; [abandons] still counts every one.
     */
    fun logDue(reason: NarrowAbandon): Boolean {
        val now = clock()
        val last = loggedAt.get(reason.ordinal)
        return (last == 0L || now - last >= LOG_INTERVAL_MILLIS) && loggedAt.compareAndSet(reason.ordinal, last, now)
    }

    companion object {
        const val LOG_INTERVAL_MILLIS = 60_000L
    }
}

/**
 * Runs [read] narrowed ([enabled]) and, when the narrowed attempt abandons, once more on the whole path. [read] opens its own reservation
 * and transaction each time (`withWaitingReservation`), so the abandoned attempt has released both before the second begins; the caller's
 * one [ch.nokillswit.infra.concurrency.ReadWait] keeps its single deadline across the two. One log line per abandon, at most one a
 * minute per reason: the reason and counts, never an identifier.
 */
internal suspend fun <T> NarrowReads.withNarrowFallback(read: suspend (narrow: Boolean) -> T): T {
    if (!enabled) return read(false)
    return try {
        read(true)
    } catch (abandon: NarrowReadAbandoned) {
        noteAbandon(abandon)
        read(false)
    }
}

/**
 * Counts [abandon] and logs it (the reason and the counts, never an identifier; at most one line a minute per reason); [site] says
 * whether it was a read or a write (2.69.0) that gave up the narrowed attempt.
 */
internal fun NarrowReads.noteAbandon(abandon: NarrowReadAbandoned, site: NarrowSite = NarrowSite.READ) {
    count(abandon.reason)
    if (logDue(abandon.reason)) {
        val line = "narrow entity {} abandoned for the whole path (at most one line a minute per reason): reason={} {}"
        val word = site.name.lowercase()
        if (abandon.reason.capped) {
            log.info(line, word, abandon.reason, abandon.counts)
        } else {
            log.warn(line, word, abandon.reason, abandon.counts)
        }
    }
}

/** One wanted identity: the blueprint and the identifier byte-for-byte as the response asked for it. */
internal data class NarrowKey(val blueprintId: UInt, val identifier: String)

/** What the identity probe learned about one key: [id] null = no active row of exactly this identifier; [lengths] only when asked for. */
internal class Probed(val id: UInt?, val lengths: RowLength?)

/** One inbound question: which rows of the source blueprint [sourceBlueprintId] name [identifier] in a relation, whatever its target. */
internal data class InboundKey(val sourceBlueprintId: UInt, val identifier: String)

/**
 * The recording index of one narrowed read. While it records (before [seal]) a lookup the index cannot answer yet is noted as a demand
 * and answered "absent"; the loader resolves the demands and the next pass asks again. Once sealed it answers from what was loaded
 * and refuses ([NarrowAbandon.UNDEMANDED_LOOKUP]) a key nobody asked before.
 *
 * A key is answered exactly as the whole snapshot would have answered it: a blueprint outside [allowed] (the whole set `narrowTargets`
 * would have loaded) has no rows; any other key is looked up by its EXACT identifier — the probe finds a row by the database's `lower()`
 * (the unique index's fold), and a row whose identifier differs in case is NOT the key. An inbound question (only about the blueprints in
 * [inboundSources]) is answered from ALL loaded rows: once it was probed, every row that names the identifier is among them, and
 * [EntitySnapshot.inbound] keeps exactly those that name it, in id order, whatever else was loaded for another reason.
 */
internal class NarrowEntityIndex(
    private val blueprintsByIdentifier: Map<String, EntityService.ActiveBlueprint>,
    private val allowed: Set<String>,
    private val inboundSources: Set<String>,
    private val limits: NarrowReadLimits,
) : EntityLookupIndex {
    private val probed = HashMap<NarrowKey, Probed>()
    private val loaded = HashMap<NarrowKey, LoadedRow>()
    private val loadedIds = HashSet<UInt>()
    private val demands = LinkedHashMap<NarrowKey, Boolean>()
    private val inboundProbed = HashSet<InboundKey>()
    private val inboundDemands = LinkedHashSet<InboundKey>()
    private val blueprintsById = blueprintsByIdentifier.values.associateBy { it.id }

    /** What the inbound answers are read from: every loaded row, in id order (the order the whole snapshot holds them in). */
    private var loadedRows = EntitySnapshot(emptyList(), blueprintsByIdentifier, blueprintsById)
    private var sealed = false
    private var lookups = 0

    /** Demands noted so far; a page row whose pass leaves this unchanged is settled ([rehearse]). */
    var demandEvents = 0
        private set

    /** Identities and identifier characters sent to the database so far (the caps' meters). */
    var identities = 0
        private set
    var identifierChars = 0L
        private set

    /** Passes run so far, for the abandon log line. */
    var passes = 0

    private fun abandon(reason: NarrowAbandon): Nothing = throw NarrowReadAbandoned(reason, counts())

    fun counts(): String = "passes=$passes lookups=$lookups identities=$identities"

    private fun keyOf(blueprint: String, identifier: String): NarrowKey? {
        if (blueprint !in allowed) return null
        val id = blueprintsByIdentifier[blueprint]?.id ?: return null
        return NarrowKey(id, identifier)
    }

    /**
     * Counts [weight] lookups of a discovery pass against [NarrowReadLimits.maxLookups]. EVERY answer is metered — each candidate an
     * inbound question returns included — because discovery runs inside the read transaction: the cap is what bounds the connection
     * time it can take, and a fan-out over it falls back to the whole path, whose evaluation runs after the transaction. A sealed
     * index (the response pass, outside the transaction) is not metered.
     */
    private fun meter(weight: Int = 1) {
        if (sealed) return
        lookups += weight
        if (lookups > limits.maxLookups) abandon(NarrowAbandon.LOOKUPS)
    }

    /** Notes that [key] must be probed (and, for [content], fetched); the answer for now is "absent". */
    private fun demand(key: NarrowKey, content: Boolean) {
        if (sealed) abandon(NarrowAbandon.UNDEMANDED_LOOKUP)
        if (!storable(key.identifier)) {
            probed[key] = Probed(null, null)
            return
        }
        demands[key] = (demands[key] ?: false) || content
        demandEvents++
    }

    private fun exists(key: NarrowKey): Boolean {
        if (key in loaded) return true
        val known = probed[key]
        if (known == null) {
            demand(key, content = false)
            return false
        }
        return known.id != null
    }

    private fun content(key: NarrowKey): LoadedRow? {
        loaded[key]?.let { return it }
        val known = probed[key]
        if (known == null || known.id != null) demand(key, content = true)
        return null
    }

    override val targetExists: TargetExists = { blueprint, identifier ->
        meter()
        keyOf(blueprint, identifier)?.let { exists(it) } ?: false
    }

    override fun row(blueprint: String, identifier: String): EntityRowView? {
        meter()
        return keyOf(blueprint, identifier)?.let { content(it) }?.view
    }

    override val rowLookup: RowLookup = { blueprint, identifier -> row(blueprint, identifier)?.asOwned() }

    override fun inbound(blueprint: String, identifier: String): List<Inbound> = abandon(NarrowAbandon.INBOUND_SOURCE)

    override fun inboundFrom(blueprint: String, identifier: String, sourceBlueprint: String, relationId: String?): List<Inbound> {
        val source = blueprintsByIdentifier[sourceBlueprint]?.takeIf { sourceBlueprint in inboundSources }
            ?: abandon(NarrowAbandon.INBOUND_SOURCE)
        meter()
        if (!storable(identifier)) return emptyList()
        val key = InboundKey(source.id, identifier)
        if (key !in inboundProbed) {
            if (sealed) abandon(NarrowAbandon.UNDEMANDED_LOOKUP)
            inboundDemands += key
            demandEvents++
            return emptyList()
        }
        return loadedRows.inboundFrom(blueprint, identifier, sourceBlueprint, relationId).also { meter(it.size) }
    }

    fun beginPass() {
        demands.clear()
        inboundDemands.clear()
        passes++
    }

    /** The keys this pass asked about that were not answerable yet, each with whether its content (not just existence) is wanted. */
    fun pendingDemands(): Map<NarrowKey, Boolean> = demands.toMap()

    /** The inbound questions this pass asked that were not answerable yet. */
    fun pendingInbound(): Set<InboundKey> = inboundDemands.toSet()

    /** Whether this pass asked nothing that is not answerable: the discovery is complete. */
    val settled: Boolean get() = demands.isEmpty() && inboundDemands.isEmpty()

    fun seal() {
        sealed = true
    }

    /** The keys of [pendingDemands] the database must be asked about: never probed, or probed for existence and now wanted whole. */
    fun needsProbe(key: NarrowKey, content: Boolean): Boolean {
        val known = probed[key] ?: return true
        return content && known.id != null && known.lengths == null && key !in loaded
    }

    /** Counts [wanted] against the identity caps BEFORE they are sent: a read over a cap never issues the statement. */
    fun meterProbes(wanted: List<Pair<NarrowKey, Boolean>>, inbound: Set<InboundKey> = emptySet()) {
        identities += wanted.size + inbound.size
        identifierChars += wanted.sumOf { it.first.identifier.length.toLong() } + inbound.sumOf { it.identifier.length.toLong() }
        if (identities > limits.maxIdentities) abandon(NarrowAbandon.IDENTITIES)
        if (identifierChars > limits.maxIdentifierChars) abandon(NarrowAbandon.IDENTIFIER_CHARS)
    }

    fun recordProbe(key: NarrowKey, result: Probed) {
        probed[key] = result
    }

    fun probedRow(key: NarrowKey): Probed? = probed[key]

    fun isLoaded(key: NarrowKey): Boolean = key in loaded

    fun isLoaded(id: UInt): Boolean = id in loadedIds

    fun addLoaded(rows: List<LoadedRow>) {
        rows.forEach {
            loaded[NarrowKey(it.blueprintId, it.identifier)] = it
            loadedIds += it.id
        }
    }

    /** Records that every row naming one of [keys] is loaded ([addLoaded]), so their questions are answered from now on. */
    fun recordInbound(keys: Set<InboundKey>) {
        if (keys.isEmpty()) return
        inboundProbed += keys
        loadedRows = EntitySnapshot(loaded.values.sortedBy { it.id }, blueprintsByIdentifier, blueprintsById)
    }

    fun exhaustedRounds(): Nothing = abandon(NarrowAbandon.ROUNDS)
}

/**
 * Whether [identifier] can be a stored entity identifier at all — and is safe to bind: a stored identifier holds no NUL (`jsonb` and
 * `text` refuse one), no unpaired surrogate (the driver's UTF-8 encoding would turn it into `?` and match a DIFFERENT identifier) and
 * is at most [MAX_ENTITY_IDENTIFIER_LENGTH] code points. Anything else is answered absent, as the whole snapshot would answer it, and
 * never sent.
 */
internal fun storable(identifier: String): Boolean {
    if (identifier.isEmpty() || identifier.codePointCount(0, identifier.length) > MAX_ENTITY_IDENTIFIER_LENGTH) return false
    var i = 0
    while (i < identifier.length) {
        val c = identifier[i]
        when {
            c == '\u0000' -> return false
            c.isHighSurrogate() -> if (i + 1 < identifier.length && identifier[i + 1].isLowSurrogate()) i++ else return false
            c.isLowSurrogate() -> return false
        }
        i++
    }
    return true
}

/**
 * The identity probe: ONE constant statement text whatever the number of identities (the identities travel as one JSON parameter —
 * `FOLD_IDENTITIES_SQL`'s rule, so the statement cache holds one entry), no content column. Each element `{b: blueprint id, i:
 * identifier, c: 1 when the stored lengths are wanted}` is looked up through the unique index `uq_entities_blueprint_identifier_active`
 * (`blueprint_id, lower(identifier)` over active rows) — BOTH sides folded by PostgreSQL `lower()`, never Kotlin's, so the comparison is
 * the index's own — and the exact `identifier = …` that follows lets the unique index fetch the row, then drops a case variant in the
 * database (the Kotlin compare stays as the arbiter). `WITH ORDINALITY` ties each answer to its element; no row = no active row of
 * exactly that identifier.
 */
internal const val ENTITY_IDENTITY_PROBE_SQL = """
    SELECT w.n, CAST(e.id AS bigint), e.identifier, CAST(e.octets AS bigint), CAST(e.chars AS bigint)
      FROM jsonb_array_elements(CAST(? AS jsonb)) WITH ORDINALITY AS w(p, n)
     CROSS JOIN LATERAL (
           SELECT t.id, t.identifier,
                  CASE WHEN w.p ->> 'c' = '1' THEN octet_length(t.document) + COALESCE(octet_length(t.team), 0) END AS octets,
                  CASE WHEN w.p ->> 'c' = '1' THEN char_length(t.document) + COALESCE(char_length(t.team), 0) END AS chars
             FROM entities t
            WHERE t.blueprint_id = CAST(w.p ->> 'b' AS integer)
              AND lower(t.identifier) = lower(w.p ->> 'i')
              AND t.identifier = w.p ->> 'i'
              AND NOT t.marked_as_deleted
            LIMIT 1) e
"""

/** One probe row, before it is matched to its key. */
private class ProbeRow(val n: Int, val id: UInt, val identifier: String, val octets: Long?, val chars: Long?)

/** The probe statement's text and its one bound argument for [items] (at most [NARROW_CHUNK]); the text never depends on [items]. */
internal fun identityProbeStatement(items: List<Pair<NarrowKey, Boolean>>): Pair<String, List<Pair<IColumnType<*>, Any?>>> {
    val json = JsonArray(
        items.map { (key, content) ->
            buildJsonObject {
                put("b", key.blueprintId.toLong())
                put("i", key.identifier)
                put("c", if (content) 1 else 0)
            }
        },
    ).toString()
    return ENTITY_IDENTITY_PROBE_SQL.trimIndent() to listOf<Pair<IColumnType<*>, Any?>>(TextColumnType() to json)
}

private suspend fun probeChunk(items: List<Pair<NarrowKey, Boolean>>): List<ProbeRow> {
    val (sql, args) = identityProbeStatement(items)
    return TransactionManager.current()
        .exec(sql, args, StatementType.SELECT) { row ->
            ProbeRow(
                n = checkNotNull(row.get(0, Long::class.javaObjectType)).toInt(),
                id = checkNotNull(row.get(1, Long::class.javaObjectType)).toUInt(),
                identifier = checkNotNull(row.get(2, String::class.java)),
                octets = row.get(3, Long::class.javaObjectType),
                chars = row.get(4, Long::class.javaObjectType),
            )
        }?.toList().orEmpty().filterNotNull()
}

/** Probes [wanted] (chunks of [NARROW_CHUNK]) and records each key's outcome: exact identifier or absent. */
private suspend fun probe(index: NarrowEntityIndex, wanted: List<Pair<NarrowKey, Boolean>>) {
    wanted.chunked(NARROW_CHUNK).forEach { chunk ->
        val byOrdinal = probeChunk(chunk).associateBy { it.n }
        chunk.forEachIndexed { position, (key, content) ->
            val found = byOrdinal[position + 1]?.takeIf { it.identifier == key.identifier }
            val lengths = found?.takeIf { content }?.let { RowLength(it.id, key.blueprintId, it.octets ?: 0L, it.chars ?: 0L) }
            index.recordProbe(key, Probed(found?.id, lengths))
        }
    }
}

/**
 * The inbound probe (2.82.0): the active rows of the asked source blueprints whose relations name one of the asked identifiers, with
 * their stored lengths, through the V66 index (`idx_entities_relation_targets`). ONE constant statement text, like the identity probe's.
 * The answer is a SUPERSET of what was asked: the index holds the identifiers of every relation, whatever its target, and the document
 * it cannot read is in it under the empty string, which is therefore asked for as well; the exact answer is read from the loaded rows.
 */
internal const val ENTITY_INBOUND_PROBE_SQL = """
    SELECT CAST(t.id AS bigint), CAST(t.blueprint_id AS bigint),
           CAST(octet_length(t.document) + COALESCE(octet_length(t.team), 0) AS bigint),
           CAST(char_length(t.document) + COALESCE(char_length(t.team), 0) AS bigint)
      FROM entities t
     WHERE entity_relation_targets(t.document) && ARRAY(SELECT '' UNION SELECT jsonb_array_elements_text(CAST(? AS jsonb)))
       AND t.blueprint_id = ANY (ARRAY(SELECT CAST(jsonb_array_elements_text(CAST(? AS jsonb)) AS integer)))
       AND NOT t.marked_as_deleted
"""

/** The inbound probe's text and its two bound arguments (the identifiers, the source blueprints); the text never depends on [keys]. */
internal fun inboundProbeStatement(keys: Set<InboundKey>): Pair<String, List<Pair<IColumnType<*>, Any?>>> {
    val identifiers = JsonArray(keys.map { it.identifier }.distinct().map { JsonPrimitive(it) }).toString()
    val sources = JsonArray(keys.map { it.sourceBlueprintId }.distinct().map { JsonPrimitive(it.toLong()) }).toString()
    return ENTITY_INBOUND_PROBE_SQL.trimIndent() to
        listOf<Pair<IColumnType<*>, Any?>>(TextColumnType() to identifiers, TextColumnType() to sources)
}

private suspend fun probeInbound(keys: Set<InboundKey>): List<RowLength> {
    if (keys.isEmpty()) return emptyList()
    val (sql, args) = inboundProbeStatement(keys)
    return TransactionManager.current()
        .exec(sql, args, StatementType.SELECT) { row ->
            RowLength(
                id = checkNotNull(row.get(0, Long::class.javaObjectType)).toUInt(),
                blueprintId = checkNotNull(row.get(1, Long::class.javaObjectType)).toUInt(),
                octets = checkNotNull(row.get(2, Long::class.javaObjectType)),
                chars = checkNotNull(row.get(3, Long::class.javaObjectType)),
            )
        }?.toList().orEmpty().filterNotNull()
}

/**
 * One round's resolution of [wants] and of the [inbound] questions: probe what was never probed, reserve the content rows' admission in
 * ONE all-or-nothing step (BEFORE any document crosses the wire — the probes read no content column and reserve nothing), then fetch them
 * by id, a row wanted twice once. A null
 * [reservation] is a WRITER (2.69.0, `entities/EntityWriteRead.kt`: serialized by the V28 lock, exempt from the ledger like `loadReadSet`).
 */
internal suspend fun resolve(
    index: NarrowEntityIndex,
    wants: Map<NarrowKey, Boolean>,
    blueprintsByIdentifier: Map<String, EntityService.ActiveBlueprint>,
    reservation: ReadLedger.Reservation?,
    inbound: Set<InboundKey> = emptySet(),
) {
    val unprobed = wants.filter { (key, content) -> index.needsProbe(key, content) }.toList()
    index.meterProbes(unprobed, inbound)
    probe(index, unprobed)
    val toFetch = wants.filter { (key, content) -> content && index.probedRow(key)?.id != null && !index.isLoaded(key) }.keys
        .map { checkNotNull(checkNotNull(index.probedRow(it)).lengths) { "a content demand is probed with its lengths" } }
    val lengths = (toFetch + probeInbound(inbound)).distinctBy { it.id }.filterNot { index.isLoaded(it.id) }
    if (lengths.isNotEmpty()) {
        reservation?.reserve(TARGETS_ONLY_ADMISSION.estimate(lengths, emptySet(), blueprintsByIdentifier))
        val blueprintsById = blueprintsByIdentifier.values.associateBy { it.id }
        index.addLoaded(loadRowsById(lengths.map { it.id }, blueprintsById, reservation))
    }
    index.recordInbound(inbound)
}

/**
 * One pass of the response's own lookups over [pageRows] (see the file comment); [findings] only on the first, whose keys never change.
 * Returns the rows still UNSETTLED: a row whose pass noted no demand asked only keys with a known answer, and a known answer never
 * changes (a probed absence stays absent, a loaded row stays loaded), so its next pass would ask the same keys and get the same
 * answers — it is not rehearsed again. This is what keeps discovery's in-transaction work proportional to what is still being
 * resolved, not to the page times the number of rounds. The sealed index still refuses any key no pass asked.
 */
private fun rehearse(
    index: NarrowEntityIndex,
    pageRows: List<EntityService.RawEntity>,
    blueprintsById: Map<UInt, EntityService.ActiveBlueprint>,
    definitionsByIdentifier: Map<String, BlueprintDefinition>,
    findings: Boolean,
): List<EntityService.RawEntity> = pageRows.filter { raw ->
    val blueprint = blueprintsById[raw.blueprintId] ?: return@filter false
    val before = index.demandEvents
    val subject = computedSubjectOf(raw, blueprint, definitionsByIdentifier, index.rowLookup)
    if (findings) entityFindings(raw.document, blueprint.definition, index.targetExists, raw.storedTeam)
    probeComputedLookups(subject, blueprint.definition, definitionsByIdentifier, index)
    index.demandEvents != before
}

/**
 * The index a list page or a single read builds its responses from. [narrow] false is exactly 2.59.0: every active row of every
 * [narrowTargets] blueprint, one admission. [narrow] true discovers the rows the answer consults and loads only those.
 */
internal suspend fun loadResponseIndex(
    pageRows: List<EntityService.RawEntity>,
    activeBlueprints: List<EntityService.ActiveBlueprint>,
    reservation: ReadLedger.Reservation?,
    narrow: NarrowReadLimits?,
): EntityLookupIndex {
    val blueprintsByIdentifier = activeBlueprints.associateBy { it.identifier }
    val blueprintsById = activeBlueprints.associateBy { it.id }
    val definitionsByIdentifier = activeBlueprints.associate { it.identifier to it.definition }
    val definitions = pageRows.mapNotNull { blueprintsById[it.blueprintId]?.definition }
    val allowed = narrowTargets(definitions, definitionsByIdentifier, computed = true)
    if (narrow == null) return loadReadSet(Op.FALSE, allowed, blueprintsByIdentifier, reservation, TARGETS_ONLY_ADMISSION).snapshot

    val inboundSources = definitions.distinct().flatMap { inboundAggregationBlueprints(it, definitionsByIdentifier) }.toSet()
    val index = NarrowEntityIndex(blueprintsByIdentifier, allowed, inboundSources.intersect(allowed), narrow)
    var unsettled = pageRows
    repeat(narrow.maxRounds) { round ->
        index.beginPass()
        unsettled = rehearse(index, unsettled, blueprintsById, definitionsByIdentifier, findings = round == 0)
        if (index.settled) {
            index.seal()
            return index
        }
        resolve(index, index.pendingDemands(), blueprintsByIdentifier, reservation, index.pendingInbound())
    }
    index.exhaustedRounds()
}
