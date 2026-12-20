package ch.nokillswit.entities

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entityquery.QuerySchema
import ch.nokillswit.infra.concurrency.ChargedJsonBody
import ch.nokillswit.infra.concurrency.GzipVariant
import ch.nokillswit.infra.concurrency.ReadBudgetExceeded
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.concurrency.ReadWaitSettings
import ch.nokillswit.infra.concurrency.withWaitingReservation
import ch.nokillswit.infra.db.currentOntologyRevision
import ch.nokillswit.infra.db.ontologyReadTransaction
import ch.nokillswit.plugins.COMPRESSION_FLOOR_BYTES
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.select
import org.slf4j.LoggerFactory

/*
 * The shared workspace (2.49.0): ONE decoded, immutable copy of the active workspace per V39 ontology revision ("generation"), booked
 * on the read ledger as its one `SharedHold` and leased by every whole-workspace read that can use it, so a read holds only its own
 * working set beside it. `.claude/docs/security.md` "A long-lived shared holder is charged to the read ledger and makes way under
 * pressure" (the ledger side) and `.claude/docs/persistence.md` "Ontology revision (V39)" (the validity key and the consistency
 * model). Its readers (`EntitySharedRead.kt`: the graph, the REST Errors report, the scope reads) use it behind
 * `EntityReadSettings.sharedWorkspace` (`entityRead.sharedWorkspace`, `ENTITY_SHARED_WORKSPACE`).
 */

// Operational only (never audited, `.claude/docs/observability.md` "Not audit events"): revisions, counts and sizes, no content.
private val log = LoggerFactory.getLogger("ch.nokillswit.entities.SharedWorkspace")

/**
 * `entityRead.*` as the entity service reads it: the 2.48.0 [waits], (2.49.0) whether whole-workspace reads share one decoded
 * workspace per ontology revision ([sharedWorkspace]; off by default — the test suite's posture, `.claude/docs/testing.md`) and (2.60.0)
 * whether a list page or a single read fetches only the rows its answer consults ([narrowReads], ON by default, bounded by
 * [narrowLimits]; off = exactly the 2.59.0 read) — since 2.69.0 also whether an entity write probes the targets it names by identity
 * instead of loading every row of every blueprint it might name (off = exactly the 2.68.0 write).
 */
class EntityReadSettings(
    val waits: ReadWaitSettings = ReadWaitSettings(),
    val sharedWorkspace: Boolean = false,
    val narrowReads: Boolean = true,
    val narrowLimits: NarrowReadLimits = NarrowReadLimits(),
)

private val NO_PROPERTIES = JsonObject(emptyMap())

/**
 * One active entity of a generation — immutable, shared by every read that leases the generation. Keeps the raw document (only for
 * [decodeProperties], which the CALLER charges or drops), the decoded relations and team as a properties-free [skeleton], and the
 * ownership walk's view of it ([owned], sharing the skeleton's document). A read never writes into it.
 */
internal class SharedRow(
    private val raw: RawEntityColumns,
    /** `octet_length(document) + octet_length(team)`: what per-read admission is calibrated in. */
    val octets: Long,
    /** How many edges this row can contribute: the string values of its relations. */
    val relationValues: Int,
    val skeleton: IndexedRow,
    /** The bytes the build charged for this row: its raw string, its objects and strings, its decoded relations and team. */
    val retained: Long,
) {
    val id: UInt get() = raw.id
    val blueprintId: UInt get() = raw.blueprintId
    val blueprint: String get() = raw.blueprint
    val identifier: String get() = raw.identifier
    val title: String get() = raw.title
    val icon: String? get() = raw.icon
    val createdAt: Long get() = raw.createdAt
    val updatedAt: Long get() = raw.updatedAt
    val sourceUrl: String? get() = raw.sourceUrl
    val documentLength: Int get() = raw.documentRaw.length

    val owned: OwnedRow = OwnedRow(raw.blueprint, raw.identifier, skeleton.document, skeleton.team)

    /** A FRESH decode of `properties`, never stored here: the caller charges it to its own reservation, or keeps nothing of it. */
    fun decodeProperties(): JsonObject = partialDocumentJson.decodeFromString<DocumentPropertiesOnly>(raw.documentRaw).properties
}

/** A String's heap: 40 B of objects plus its content, one byte a char when Latin-1, two otherwise. */
private fun stringHeap(value: String?): Long {
    if (value == null) return 0L
    val width = if (value.all { it.code < LATIN1_LIMIT }) 1L else UTF16_BYTES_PER_CHAR
    return STRING_OBJECT_BYTES + width * value.length
}

private const val LATIN1_LIMIT = 256
private const val STRING_OBJECT_BYTES = 40L

private fun relationValueCount(relations: JsonObject): Int = relations.values.sumOf { value ->
    when (value) {
        is JsonPrimitive -> if (value.isString) 1 else 0
        is JsonArray -> value.count { it is JsonPrimitive && it.isString }
        else -> 0
    }
}

/** Decodes one stored row into its [SharedRow]: relations and team once, `properties` never. [length] is its stored size. */
internal fun sharedRowOf(columns: RawEntityColumns, length: RowLength): SharedRow {
    val relations = partialDocumentJson.decodeFromString<DocumentRelationsOnly>(columns.documentRaw).relations
    val team = columns.teamRaw?.let { blueprintJson.decodeFromString<JsonElement>(it) }
    val skeleton = IndexedRow(
        columns.blueprint, columns.identifier, columns.title, columns.icon, columns.createdAt, columns.updatedAt,
        EntityDocument(NO_PROPERTIES, relations), team,
    )
    val retained = length.rawHeap + SHARED_ROW_BASE_BYTES +
        stringHeap(columns.identifier) + stringHeap(columns.title) + stringHeap(columns.icon) + stringHeap(columns.sourceUrl) +
        estimatedHeapBytes(relations) + (team?.let(::estimatedHeapBytes) ?: 0L)
    // The raw team is decoded into the skeleton and dropped; its octets stay in the raw heap figure (conservative).
    return SharedRow(columns.copy(teamRaw = null), length.octets, relationValueCount(relations), skeleton, retained)
}

/** What one build loaded: every active row in id order, the active blueprints and `HIERARCHY` values, all at [revision]'s snapshot. */
internal class LoadedWorkspace(
    val revision: Long,
    /** The [SharedWorkspace.ticket] taken just before the revision was read. */
    val ticket: Long,
    val rows: List<SharedRow>,
    val blueprints: List<EntityService.ActiveBlueprint>,
    val hierarchies: Set<String>,
)

/**
 * One generation: a [LoadedWorkspace] with every lookup a whole-workspace read derives from it, built once, never a second database
 * read. Its bytes are [hold]'s; it is read only under a [SharedLease].
 */
internal class SharedGeneration(loaded: LoadedWorkspace, val hold: ReadLedger.SharedHold, val builtAtNanos: Long) : WorkspaceLookups {
    val revision: Long = loaded.revision
    val ticket: Long = loaded.ticket

    /** Id ASC, the order `loadReadSet` answers. */
    val rows: List<SharedRow> = loaded.rows
    val hierarchies: Set<String> = loaded.hierarchies

    /** The active blueprints in the order the unshared reads load them (the Errors report's candidates). */
    val blueprints: List<EntityService.ActiveBlueprint> = loaded.blueprints
    val blueprintsById: Map<UInt, EntityService.ActiveBlueprint> = loaded.blueprints.associateBy { it.id }
    val blueprintsByIdentifier: Map<String, EntityService.ActiveBlueprint> = loaded.blueprints.associateBy { it.identifier }
    val blueprintsByIdentifierFolded: Map<String, EntityService.ActiveBlueprint> =
        loaded.blueprints.associateBy { it.identifier.lowercase() }
    val definitionsByIdentifier: Map<String, BlueprintDefinition> = loaded.blueprints.associate { it.identifier to it.definition }
    val graphBlueprintsById: Map<UInt, GraphBlueprint> = blueprintsById.mapValues { (_, it) ->
        GraphBlueprint(it.identifier, it.title, it.definition, it.hierarchyRelations, it.tiers)
    }
    val graphBlueprintsByIdentifier: Map<String, GraphBlueprint> = graphBlueprintsById.values.associateBy { it.identifier }
    val schema: QuerySchema = QuerySchema(graphBlueprintsByIdentifier, hierarchies)

    /** Blueprint identifier -> entity identifier -> index into [rows]: the `EntitySnapshot` key, exact (never folded). */
    private val index: Map<String, Map<String, Int>> = HashMap<String, HashMap<String, Int>>().also { index ->
        rows.forEachIndexed { position, row -> index.getOrPut(row.blueprint) { HashMap() }[row.identifier] = position }
    }

    override val targetExists: TargetExists = { targetBlueprint, entityId -> index[targetBlueprint]?.containsKey(entityId) == true }

    override val rowLookup: RowLookup = { blueprint, identifier -> index[blueprint]?.get(identifier)?.let { rows[it].owned } }

    /** Where [row], one of [rows], stands in it. */
    fun positionOf(row: SharedRow): Int = index.getValue(row.blueprint).getValue(row.identifier)

    /** The widest stored team: bounds the ownership edges one row can contribute (an Inherited team is some row's stored one). */
    val teamWidth: Int = rows.maxOfOrNull { teamValues(it.skeleton.team).size } ?: 0

    /** An Errors read's room beside this generation: [SHARED_SCAN_ROW_BYTES] a shown row, and the largest shown row decoded in passing. */
    fun scanRoom(shown: List<SharedRow>): Long = shown.size * SHARED_SCAN_ROW_BYTES + largestPeek(shown)

    /**
     * A graph read's room beside this generation: [SHARED_GRAPH_ROW_BYTES] a shown row, [SHARED_GRAPH_EDGE_BYTES] for every edge the
     * shown rows can emit (their relation values plus [teamWidth] ownership edges each) and the largest shown row decoded in passing. The
     * ids a `q` filter matched are not in it: they are charged as they are read (`sharedMatches`).
     */
    fun graphRoom(shown: List<SharedRow>): Long {
        val edgesAtMost = shown.sumOf { it.relationValues.toLong() } + shown.size.toLong() * teamWidth
        return shown.size * SHARED_GRAPH_ROW_BYTES + edgesAtMost * SHARED_GRAPH_EDGE_BYTES + largestPeek(shown)
    }

    /**
     * A query or scope read's room beside this generation: [SHARED_QUERY_ROW_BYTES] for EVERY row, the `properties` it retains of the
     * rows of [propertyBlueprints] (the full ratio less the skeleton the generation already holds), and with [peek] the largest row
     * decoded in passing.
     */
    fun queryRoom(propertyBlueprints: Set<String>, peek: Boolean): Long {
        val retainedOctets = rows.filter { it.blueprint in propertyBlueprints }.sumOf { it.octets }
        return rows.size * SHARED_QUERY_ROW_BYTES + (ENTITY_FULL_ROW_RATIO - ENTITY_SKELETON_ROW_RATIO) * retainedOctets +
            (if (peek) largestPeek(rows) else 0L)
    }

    private fun largestPeek(rows: List<SharedRow>): Long = ENTITY_FULL_ROW_RATIO * (rows.maxOfOrNull { it.octets } ?: 0L)

    /** A conformance scope read's room beside this generation: [queryRoom] of every row with the largest row decoded in passing. */
    val scopeRoom: Long = queryRoom(emptySet(), peek = true)

    /**
     * The room this generation must always leave beside it: a whole graph read's or a scope read's, whichever is larger. A generation
     * that leaves less is never published, and a graph body or findings that would leave less are never kept — so neither kind of read, the
     * reconciler's included, can find a published generation in its way for good.
     */
    val widestRoom: Long = maxOf(graphRoom(rows), scopeRoom)

    /** The rows' own findings, judged as reads ask for them and kept (2.77.0). */
    val findings = SharedFindings(this)

    /** The bytes of [hold] that are findings. Guarded by this generation's monitor. */
    private var keptFindingsBytes = 0L

    /**
     * Whether [bytes] more on [hold], [findings] of them findings, still leave the room this generation owes its readers: [widestRoom],
     * and [REPORT_COPIES_OF_FINDINGS] times ALL findings kept — whatever is kept later must not take what a report of the earlier needs.
     */
    @Synchronized
    fun leavesRoom(ledger: ReadLedger, bytes: Long, findings: Long = 0): Boolean =
        ledger.fitsBeside(hold, bytes + widestRoom + REPORT_COPIES_OF_FINDINGS * (keptFindingsBytes + findings))

    /**
     * Moves [bytes] ([findings] of them findings) from [from] onto [hold] while that [leavesRoom]: false (nothing moves) otherwise, or
     * once the hold is retired. One keeper at a time, so a graph body and findings never take the same room twice.
     */
    @Synchronized
    fun adoptBeside(ledger: ReadLedger, from: ReadLedger.Reservation, bytes: Long, findings: Long = 0): Boolean {
        if (!leavesRoom(ledger, bytes, findings) || !hold.adopt(from, bytes)) return false
        keptFindingsBytes += findings
        return true
    }

    /** The unfiltered graph's encoded response once one was kept (its chunks booked on [hold]); never cleared: it leaves with the hold. */
    @Volatile
    private var encodedGraph: ChargedJsonBody? = null
    private val graphBodyLock = Mutex()

    /** Unfiltered graph bodies encoded over this generation, kept or not (a test seam, the [SharedWorkspace.builds] idiom). */
    internal val graphBodyBuilds = AtomicLong(0)

    /** Whether this generation keeps an encoded unfiltered graph body (a test seam). */
    internal val keepsGraphBody: Boolean get() = encodedGraph != null

    /** Gzip variants compressed beside the kept body, kept or not (a test seam, the [graphBodyBuilds] idiom). */
    internal val gzipBuilds = AtomicLong(0)

    /** Set once a gzip variant is known never to fit beside this generation: later readers leave the compression to the plugin. */
    @Volatile
    private var gzipDeclined = false

    /**
     * The unfiltered Entity graph's response over this generation (2.49.0, `.claude/docs/security.md` "The response of a whole-workspace
     * read is built inside its reservation"): the kept body when there is one — the same immutable chunks, answered through a fresh
     * `toContent` each time, so the status and headers are the unshared response's. Otherwise [build] runs inside the
     * caller's [reservation] under a lock taken within [wait], so readers arriving together encode it once, and the body is KEPT when the
     * generation still [leavesRoom] with the body and [hold] adopts its chunks from
     * [reservation] — a retired hold adopts nothing, so a body finished after its generation was retired is served and dropped. A reader
     * that does not get the lock in time builds its own response in its own room and keeps nothing.
     *
     * With [gzip] (the caller's request would be answered gzip by the Compression plugin) a KEPT body also gets its gzip variant
     * ([ChargedJsonBody.gzipVariant]): compressed once, by the first such reader, under the same lock, into chunks charged to a
     * reservation of their own and adopted by [hold] like the body's, so the plugin does not compress the same ~7 MiB on every response.
     * A variant that cannot be had — no lock in time, no room beside the generation, a contention refusal — is simply absent: the
     * reader gets the body and the plugin encodes it as before.
     */
    suspend fun unfilteredGraphBody(
        ledger: ReadLedger,
        wait: ReadWait,
        reservation: ReadLedger.Reservation,
        gzip: Boolean = false,
        build: suspend () -> ChargedJsonBody,
    ): ChargedJsonBody {
        val body = keptOrBuilt(ledger, wait, reservation, build)
        if (gzip) keepGzipVariant(ledger, wait, body)
        return body
    }

    private suspend fun keptOrBuilt(
        ledger: ReadLedger,
        wait: ReadWait,
        reservation: ReadLedger.Reservation,
        build: suspend () -> ChargedJsonBody,
    ): ChargedJsonBody {
        encodedGraph?.let { return it }
        val remaining = wait.remainingMillis
        if (!graphBodyLock.tryLock() && !(remaining > 0 && graphBodyLock.lockWithin(remaining))) return encodeGraphBody(build)
        try {
            encodedGraph?.let { return it }
            val body = encodeGraphBody(build)
            if (adoptBeside(ledger, reservation, body.chargedBytes)) encodedGraph = body
            return body
        } finally {
            graphBodyLock.unlock()
        }
    }

    /**
     * Compresses [body] once if it is the one this generation keeps. The lock is the body's own (a gzip reader and an encoding reader
     * never overlap, and two gzip readers compress once); the bound on the room is the body's again: the variant can only be about
     * as large as the body, so it is attempted only when a body's worth of bytes plus [widestRoom] still fits beside the hold.
     */
    private suspend fun keepGzipVariant(ledger: ReadLedger, wait: ReadWait, body: ChargedJsonBody) {
        if (!wantsGzipVariant(body)) return
        val remaining = wait.remainingMillis
        if (!graphBodyLock.tryLock() && !(remaining > 0 && graphBodyLock.lockWithin(remaining))) return
        try {
            // Off the request thread: the one-off compression of several MiB is CPU-bound and blocking. The lock is held throughout.
            if (wantsGzipVariant(body)) withContext(Dispatchers.Default) { compressBeside(ledger, body) }
        } finally {
            graphBodyLock.unlock()
        }
    }

    /**
     * [body] is the kept one, has no variant yet, none was found too large for this generation, and the plugin itself would compress it:
     * it leaves a body under [COMPRESSION_FLOOR_BYTES] alone, so a tiny kept body (an empty workspace) answers identity as before.
     */
    private fun wantsGzipVariant(body: ChargedJsonBody): Boolean =
        body === encodedGraph && body.gzipVariant == null && !gzipDeclined && body.size >= COMPRESSION_FLOOR_BYTES

    /** Caller holds the body lock. A contention refusal keeps nothing: the plugin encodes this response, the next reader tries again. */
    private fun compressBeside(ledger: ReadLedger, body: ChargedJsonBody) {
        if (!leavesRoom(ledger, body.chargedBytes)) {
            gzipDeclined = true
            return
        }
        gzipBuilds.incrementAndGet()
        try {
            ledger.open(countRefusals = false, beside = hold).use { own -> adoptGzipVariant(ledger, body, body.gzip(own), own) }
        } catch (_: ReadBudgetExceeded) {
            // Contention for the room: nothing was kept (the reservation's charges are released as it closes).
        }
    }

    private fun adoptGzipVariant(ledger: ReadLedger, body: ChargedJsonBody, variant: GzipVariant, own: ReadLedger.Reservation) {
        if (adoptBeside(ledger, own, variant.chargedBytes)) body.keepGzip(variant) else gzipDeclined = true
    }

    private suspend fun encodeGraphBody(build: suspend () -> ChargedJsonBody): ChargedJsonBody {
        graphBodyBuilds.incrementAndGet()
        return build()
    }
}

/** A read's hold on one [generation]: closing it releases the lease, exactly once. The generation is read only while it is open. */
internal class SharedLease(val generation: SharedGeneration) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) generation.hold.release()
    }
}

/**
 * The one generation of this instance, built single-flight and replaced when the ontology revision moves (`.claude/docs/persistence.md`
 * "Ontology revision (V39)"). [load] reads and decodes a generation into the reservation it is given (`EntityService.loadSharedWorkspace`
 * in production, a fake in `SharedWorkspaceTest`), so this class touches no database. [clock] only ages a generation ([maxAgeNanos]).
 */
internal class SharedWorkspace(
    private val ledger: ReadLedger,
    private val clock: () -> Long,
    private val load: suspend (ReadLedger.Reservation, () -> Long) -> LoadedWorkspace,
    private val maxAgeNanos: Long = SHARED_WORKSPACE_MAX_AGE_NANOS,
) {
    private val tickets = AtomicLong(0)
    private val current = AtomicReference<SharedGeneration?>(null)

    /**
     * The revision and bytes of the generation the ledger evicted, until its log line is written outside the ledger's lock (at the next
     * [lease]). The figures only: keeping the generation would keep its rows on the heap after the ledger freed their bytes.
     */
    private val evicted = AtomicReference<Pair<Long, Long>?>(null)
    private val buildLock = Mutex()
    private val buildWaiters = AtomicInteger(0)

    /** The revisions a build found too large to share (from the reader's to the loaded one), until the revision moves past them. */
    private val unshareable = AtomicReference<LongRange?>(null)

    /** Builds started so far (a test seam, the `ErrorChecksCache.evaluations` idiom). */
    internal val builds = AtomicLong(0)

    /** Readers waiting for the build lock now (a test seam), at most [SHARED_BUILD_MAX_WAITERS]. */
    internal val waitingForBuild: Int get() = buildWaiters.get()

    /**
     * Monotonic; a reader takes one just BEFORE its revision read, the loader just before its own — what decides whether a generation
     * read at a later revision was read after the reader's check began (`.claude/docs/persistence.md` "Ontology revision (V39)").
     */
    fun ticket(): Long = tickets.incrementAndGet()

    /**
     * A lease on a generation valid for a reader that read [revision] after taking [ticket], building one when none is (retiring the
     * old one first). Null: use the unshared path (this revision is too large to share, or the build read an earlier one). Throws a
     * contention [ReadBudgetExceeded] when the build lock did not come within [wait] (counted once for a user, never for a [background]
     * reader, which never waits for it; it names no bytes, so a wait loop it ever reached would rethrow it as it is), or when the
     * build's own reservation was refused for contention (counted by its wait loop). Never call it inside a `withWaitingReservation`
     * lambda, and hold no database connection while calling it.
     */
    suspend fun lease(revision: Long, ticket: Long, wait: ReadWait, background: Boolean = false): SharedLease? {
        logEviction()
        leaseCurrent(revision, ticket)?.let { return it }
        if (isUnshareable(revision)) return null
        if (!acquireBuildLock(wait, background)) {
            if (!background) ledger.countRefusal()
            throw ReadBudgetExceeded(ownRequest = false, requested = 0)
        }
        try {
            leaseCurrent(revision, ticket)?.let { return it }
            if (isUnshareable(revision)) return null
            current.getAndSet(null)?.let(::retire)
            return build(revision, wait, background)
        } finally {
            buildLock.unlock()
        }
    }

    private fun isUnshareable(revision: Long): Boolean = unshareable.get()?.contains(revision) == true

    /**
     * The acceptance rule: the current generation is younger than [maxAgeNanos] and read at [revision], or at a later revision by a
     * loader whose ticket is later than the reader's (otherwise the counter moved backwards — a restore — and it is rebuilt).
     */
    private fun leaseCurrent(revision: Long, ticket: Long): SharedLease? {
        val generation = current.get() ?: return null
        val young = clock() - generation.builtAtNanos < maxAgeNanos
        val valid = generation.revision == revision || (generation.revision > revision && generation.ticket > ticket)
        if (!young || !valid || !generation.hold.lease()) return null
        return SharedLease(generation)
    }

    /**
     * Retires [generation] and says what that did: "released" only when this call freed its bytes (nobody leased it), "retired" with
     * the lease count when its readers still hold it (their last release frees it), nothing when it was already gone (an eviction
     * logs itself).
     */
    private fun retire(generation: SharedGeneration) {
        val leases = generation.hold.retire() ?: return
        if (leases == 0) {
            log.info("shared workspace released: revision={} bytes={} reason=retired", generation.revision, generation.hold.bytes)
        } else {
            log.info("shared workspace retired: revision={} bytes={} leases={}", generation.revision, generation.hold.bytes, leases)
        }
    }

    /**
     * The eviction callback: runs under the ledger's lock, so it only drops the reference to the evicted generation and leaves it for
     * [logEviction] (no logging under the lock).
     */
    private fun forget(hold: ReadLedger.SharedHold) {
        val generation = current.get()
        if (generation != null && generation.hold === hold && current.compareAndSet(generation, null)) {
            evicted.set(generation.revision to hold.bytes)
        }
    }

    /** Writes the "released … reason=evicted" line of the generation [forget] dropped, once, outside the ledger's lock. */
    private fun logEviction() {
        val (revision, bytes) = evicted.getAndSet(null) ?: return
        log.info("shared workspace released: revision={} bytes={} reason=evicted", revision, bytes)
    }

    /** Takes the build lock at once, or waits for it within [wait] — the `acquireQuerySlot` shape; a background reader never waits. */
    private suspend fun acquireBuildLock(wait: ReadWait, background: Boolean): Boolean {
        if (buildLock.tryLock()) return true
        val remaining = wait.remainingMillis
        if (background || remaining <= 0) return false
        if (buildWaiters.incrementAndGet() > SHARED_BUILD_MAX_WAITERS) {
            buildWaiters.decrementAndGet()
            return false
        }
        try {
            return buildLock.lockWithin(remaining)
        } finally {
            buildWaiters.decrementAndGet()
        }
    }

    /**
     * Builds and publishes the next generation inside ONE reservation: a user's waits for room within [wait] and its own-request
     * refusal is left uncounted (the unshared read that follows counts its own verdict); the reconciler's is a background reservation.
     */
    private suspend fun build(revision: Long, wait: ReadWait, background: Boolean): SharedLease? {
        builds.incrementAndGet()
        val started = clock()
        return try {
            if (background) {
                ledger.open(countRefusals = false, background = true).use { publish(it, revision, started) }
            } else {
                ledger.withWaitingReservation(wait, countOwnRequest = false) { publish(it, revision, started) }
            }
        } catch (cause: ReadBudgetExceeded) {
            if (!cause.ownRequest) throw cause
            markUnshareable(revision, revision)
            log.info("shared workspace not built: revision={} requested={} reason=too large", revision, cause.requested)
            null
        }
    }

    /**
     * Loads into [reservation], settles it into the hold (with the builder's lease, in one step) and publishes the generation — unless a
     * whole-workspace graph read or a scope read could never fit beside it ([SharedGeneration.widestRoom]), when the hold is released at
     * once and the revisions marked unshareable.
     * A generation loaded at a revision EARLIER than [revision] is published but answered as null (the reader reads unshared).
     */
    private suspend fun publish(reservation: ReadLedger.Reservation, revision: Long, started: Long): SharedLease? {
        val loaded = load(reservation, ::ticket)
        val hold = reservation.settleShared(::forget)
        var published = false
        try {
            val generation = SharedGeneration(loaded, hold, clock())
            if (!ledger.fitsBeside(hold, generation.widestRoom)) {
                markUnshareable(minOf(revision, loaded.revision), maxOf(revision, loaded.revision))
                log.info("shared workspace released: revision={} bytes={} reason=too large", loaded.revision, hold.bytes)
                return null
            }
            current.set(generation)
            published = true
            log.info(
                "shared workspace built: revision={} rows={} bytes={} millis={}",
                loaded.revision, loaded.rows.size, hold.bytes, (clock() - started) / NANOS_PER_MILLI,
            )
            val lease = SharedLease(generation)
            // The acceptance rule, applied to the build too: a generation read at an EARLIER revision than the reader's (the counter
            // went backwards — a restore) is published for the readers of its own revision, but this reader takes the unshared path.
            if (loaded.revision < revision) {
                lease.close()
                return null
            }
            return lease
        } finally {
            if (!published) {
                hold.retire()
                hold.release()
            }
        }
    }

    /**
     * Called by a scope read [generation] left no room for, after its lease was released (unreachable while [publish], the kept graph
     * body and the kept findings hold [SharedGeneration.widestRoom] free, kept as the guard against a hold that ever grows past it):
     * the revision is marked unshareable and the generation retired when it is still the current one — freed at once when nobody
     * leases it — so the reader's unshared fallback finds the room (the reconciler's background reservation never evicts a hold), and
     * the next readers of that revision read unshared instead of rebuilding it.
     */
    fun giveWay(generation: SharedGeneration) {
        markUnshareable(generation.revision, generation.revision)
        if (current.compareAndSet(generation, null)) retire(generation)
    }

    private fun markUnshareable(from: Long, to: Long) {
        unshareable.set(from..to)
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

/**
 * Takes this lock within [millis] — the `acquireQuerySlot` shape: the flag, not `withTimeoutOrNull`'s result, decides, because the
 * timeout can fire after `lock()` returned, and the lock is then still taken (the caller holds it and releases it); a cancellation after
 * the lock was taken releases it before propagating.
 */
internal suspend fun Mutex.lockWithin(millis: Long): Boolean {
    var acquired = false
    try {
        withTimeoutOrNull(millis) {
            lock()
            acquired = true
        }
    } catch (cause: CancellationException) {
        if (acquired) unlock()
        throw cause
    }
    return acquired
}

/** The service's [SharedWorkspace] while `EntityReadSettings.sharedWorkspace` is on, loading through [loadSharedWorkspace]. */
internal fun EntityService.newSharedWorkspace(): SharedWorkspace? =
    if (readSettings.sharedWorkspace) {
        SharedWorkspace(readLedger, queryClock, { reservation, ticket -> loadSharedWorkspace(reservation, ticket) })
    } else {
        null
    }

private typealias SharedEntities = EntityService.Entities

/** What T2 reads: everything raw, decoded only after the transaction closed. */
private class RawWorkspace(
    val revision: Long,
    val ticket: Long,
    val blueprints: List<EntityService.ActiveBlueprint>,
    val hierarchies: Set<String>,
    val blueprintOctets: Long,
    val lengths: List<RowLength>,
    val columns: List<RawEntityColumns>,
)

/**
 * Reads one generation (T2): ONE read-only REPEATABLE READ snapshot whose FIRST statement is the ontology revision (the ticket taken
 * just before it), then the active blueprints, the `HIERARCHY` values, the blueprint and row lengths, the admission
 * ([sharedBuildEstimate], reserved before a single document crosses the wire) and the raw rows in id order. Decoding and charging what
 * is kept happen after the transaction closed. [afterRevisionRead] is a test seam (a write committing between the revision and the
 * rows must not be seen).
 */
internal suspend fun EntityService.loadSharedWorkspace(
    reservation: ReadLedger.Reservation,
    ticket: () -> Long,
    afterRevisionRead: suspend () -> Unit = {},
): LoadedWorkspace {
    val raw = ontologyReadTransaction(database) {
        val taken = ticket()
        val revision = currentOntologyRevision()
        afterRevisionRead()
        val blueprints = loadActiveBlueprints()
        val hierarchies = loadActiveHierarchies()
        val blueprintOctets = activeBlueprintOctets()
        val lengths = activeRowLengths()
        reservation.reserve(sharedBuildEstimate(lengths, blueprintOctets))
        val columns = activeRowColumns(blueprints.associateBy { it.id })
        RawWorkspace(revision, taken, blueprints, hierarchies, blueprintOctets, lengths, columns)
    }
    reservation.charge(SHARED_BLUEPRINT_RATIO * raw.blueprintOctets)
    val lengthById = raw.lengths.associateBy { it.id }
    val rows = raw.columns.map { columns ->
        sharedRowOf(columns, lengthById.getValue(columns.id)).also { reservation.charge(it.retained) }
    }
    return LoadedWorkspace(raw.revision, raw.ticket, rows, raw.blueprints, raw.hierarchies)
}

/** A build's admission: every row at twice its octets plus its raw heap and [SHARED_ROW_PREPAY_BYTES], the blueprints at their ratio. */
internal fun sharedBuildEstimate(lengths: List<RowLength>, blueprintOctets: Long): Long =
    lengths.sumOf { 2 * it.octets + it.rawHeap + SHARED_ROW_PREPAY_BYTES } + SHARED_BLUEPRINT_RATIO * blueprintOctets

private suspend fun activeBlueprintOctets(): Long {
    val blueprints = BlueprintService.Blueprints
    val length = octetLengthOf(blueprints.definition)
    return blueprints.select(length).where { blueprints.markedAsDeleted eq false }.map { it[length] ?: 0L }.toList().sum()
}

/** The `loadReadSet` lengths SELECT over every active row. */
private suspend fun activeRowLengths(): List<RowLength> {
    val docLen = octetLengthOf(SharedEntities.document)
    val teamLen = octetLengthOf(SharedEntities.team)
    val docChars = charLengthOf(SharedEntities.document)
    val teamChars = charLengthOf(SharedEntities.team)
    return SharedEntities.select(SharedEntities.id, SharedEntities.blueprintId, docLen, teamLen, docChars, teamChars)
        .where { SharedEntities.markedAsDeleted eq false }
        .map { row ->
            RowLength(
                row[SharedEntities.id].value,
                row[SharedEntities.blueprintId].value,
                octets = (row[docLen] ?: 0L) + (row[teamLen] ?: 0L),
                chars = (row[docChars] ?: 0L) + (row[teamChars] ?: 0L),
            )
        }
        .toList()
}

/**
 * Every active row, raw, id ASC; a row whose blueprint is not active (never expected: a blueprint with active entities cannot be
 * deleted) is skipped.
 */
private suspend fun activeRowColumns(blueprintsById: Map<UInt, EntityService.ActiveBlueprint>): List<RawEntityColumns> =
    SharedEntities.select(
        SharedEntities.id, SharedEntities.blueprintId, SharedEntities.identifier, SharedEntities.title, SharedEntities.icon,
        SharedEntities.team, SharedEntities.document, SharedEntities.createdAt, SharedEntities.updatedAt, SharedEntities.sourceUrl,
    )
        .where { SharedEntities.markedAsDeleted eq false }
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
