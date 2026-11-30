package ch.nokillswit.integration

import ch.nokillswit.entities.estimatedHeapBytes
import ch.nokillswit.authz.TooManyRequestsException
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.serialization.json.JsonElement

internal const val MAX_QUERY_SOURCE_BYTES = 64 * 1024
internal const val MAX_INTEGRATION_BODY_BYTES = 256L * 1024
internal const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
internal const val EXECUTION_TIMEOUT_MILLIS = 5_000L
internal const val MAX_QUERY_DEPTH = 15
internal const val MAX_QUERY_COMPLEXITY = 1_000
internal const val MAX_DISTINCT_EXPENSIVE_ROOTS = 8
internal const val MAX_AUDITED_OPERATION_NAME = 200
private const val MAX_CONCURRENT_REQUESTS = 4

/** The shipped admission permit count, for the composition root. */
internal const val DEFAULT_CONCURRENT_REQUESTS = MAX_CONCURRENT_REQUESTS
private const val CLIENT_REQUESTS_PER_MINUTE = 120
private const val CLIENT_BUCKET_CAPACITY = 1_024
/** The result rows one key may report a minute unless `conformance.resultRowsPerMinute` says otherwise (`ConformanceConfig.kt`). */
internal const val DEFAULT_RESULT_ROWS_PER_MINUTE = 1_200

/** The result rows one key may report in 24 hours unless `conformance.resultRowsPerDay` says otherwise (`ConformanceConfig.kt`). */
internal const val DEFAULT_RESULT_ROWS_PER_DAY = 20_000
private const val WINDOW_MILLIS = 60_000L
private const val MILLIS_PER_SECOND = 1_000L
internal const val MAX_RETAINED_GRAPHQL_HEAP_BYTES = 32L * 1024 * 1024

/**
 * One reading of the integration API's bounded resources for the telemetry sampler: admission permits taken of [permits], the
 * refusals so far (admission and per-client rate refusals; a cumulative counter), the retained-result bytes held of
 * [retainedCapacity]. Published as a function under [IntegrationPressureKey] only when the API is enabled.
 */
class IntegrationPressure(
    val inUse: Int,
    val permits: Int,
    val refusals: Long,
    val retainedBytes: Long,
    val retainedCapacity: Long,
)

/** Absent when `integration.enabled` is false (`Integration.kt`); the sampler then writes no `integration.*` rows. */
val IntegrationPressureKey = AttributeKey<() -> IntegrationPressure>("IntegrationPressure")

private const val DAY_MILLIS = 86_400_000L

/**
 * A per-client fixed-window allowance: [unitsPerWindow] units per [windowMillis] (a minute unless told otherwise) per client, in a map
 * bounded to [capacity] clients (the least
 * recently used is evicted). A request takes [take] units ALL OR NOTHING: a take that does not fit is refused and changes nothing, so a
 * refused batch never spends part of the budget. The clock going backwards restarts the window. Only authenticated clients ever become
 * keys (the caller's rule), so the map is bounded by the keys that exist and by [capacity].
 */
internal class ClientBudget(
    private val nowMillis: () -> Long,
    private val unitsPerWindow: Int,
    private val capacity: Int,
    private val windowMillis: Long = WINDOW_MILLIS,
) {
    private val windows = LinkedHashMap<UInt, Window>(16, 0.75f, true)

    private data class Window(var startedAt: Long, var used: Int)

    /**
     * Whether [units] would fit in [clientId]'s window right now, spending nothing (an expired window, or a clock gone backwards, is
     * a fresh one): the check of a two-budget spend ([IntegrationLimits.spendResultRows]) that must spend both or neither.
     */
    @Synchronized
    fun fits(clientId: UInt, units: Int = 1): Boolean {
        if (units > unitsPerWindow) return false
        val now = nowMillis()
        val window = windows[clientId] ?: return true
        if (now - window.startedAt >= windowMillis || now < window.startedAt) return true
        return window.used + units <= unitsPerWindow
    }

    /** Spends [units] of [clientId]'s current window, or answers false (nothing spent) when they do not fit. */
    @Synchronized
    fun take(clientId: UInt, units: Int = 1): Boolean {
        val now = nowMillis()
        val window = windows[clientId]
        if (window == null) {
            if (units > unitsPerWindow) return false
            if (windows.size >= capacity) {
                val eldest = windows.entries.iterator()
                if (eldest.hasNext()) {
                    eldest.next()
                    eldest.remove()
                }
            }
            windows[clientId] = Window(now, units)
            return true
        }
        if (now - window.startedAt >= windowMillis || now < window.startedAt) {
            if (units > unitsPerWindow) return false
            window.startedAt = now
            window.used = units
            return true
        }
        if (window.used + units > unitsPerWindow) return false
        window.used += units
        return true
    }

    /**
     * Whole seconds (1..60) until [clientId]'s current window reopens — the `Retry-After` of a refusal (2.39.0). A client with no window
     * (never admitted, or evicted) can retry at once.
     */
    @Synchronized
    fun retryAfterSeconds(clientId: UInt): Int {
        val window = windows[clientId] ?: return 1
        val remainingMillis = window.startedAt + windowMillis - nowMillis()
        val seconds = ((remainingMillis + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).toInt()
        return seconds.coerceIn(1, (windowMillis / MILLIS_PER_SECOND).toInt())
    }

    @Synchronized
    fun count(): Int = windows.size
}

/** The result-row budget that refused a batch (`audit` field `budget`: `result_rows` for the minute, `result_rows_day` for the day). */
internal enum class ResultRowBudget { MINUTE, DAY }

/** Bounded admission (taken after authentication since 2.16.0) and bounded, authenticated-client-only allowances (one per
 * request, one per reported result row, 2.41.0). Invalid credentials never become map keys, and saturation never queues a coroutine. */
internal class IntegrationLimits(
    nowMillis: () -> Long = System::currentTimeMillis,
    concurrentRequests: Int = MAX_CONCURRENT_REQUESTS,
    requestsPerMinute: Int = CLIENT_REQUESTS_PER_MINUTE,
    bucketCapacity: Int = CLIENT_BUCKET_CAPACITY,
    /** The most result rows ONE key may report a minute (`conformance.resultRowsPerMinute`). */
    resultRowsPerMinute: Int = DEFAULT_RESULT_ROWS_PER_MINUTE,
    /** The most result rows ONE key may report in a 24-hour window (`conformance.resultRowsPerDay`). */
    resultRowsPerDay: Int = DEFAULT_RESULT_ROWS_PER_DAY,
) {
    private val admission = Semaphore(concurrentRequests)
    private val permits = concurrentRequests
    private val refusalCount = AtomicLong(0)
    private val requestWindows = ClientBudget(nowMillis, requestsPerMinute, bucketCapacity)
    private val resultRowWindows = ClientBudget(nowMillis, resultRowsPerMinute, bucketCapacity)
    private val resultRowDayWindows = ClientBudget(nowMillis, resultRowsPerDay, bucketCapacity, DAY_MILLIS)

    /** The clients with a runner request (`due`, `results`) in flight right now: at most one each (2.41.0). */
    private val runnerInFlight = ConcurrentHashMap.newKeySet<UInt>()

    internal class Lease(private val semaphore: Semaphore) : AutoCloseable {
        private var closed = false

        override fun close() {
            if (!closed) {
                closed = true
                semaphore.release()
            }
        }
    }

    /** Admission permits taken right now (telemetry). */
    val inUse: Int get() = permits - admission.availablePermits()

    /** The admission permits this instance allows at once (telemetry). */
    val admissionPermits: Int get() = permits

    /**
     * Admission and per-client-allowance refusals so far (telemetry): each is one refusal, not necessarily one HTTP `429` (an MCP
     * tool call refused by the allowance is answered inside a `200`). The result-row budget's refusals count too.
     */
    val refusals: Long get() = refusalCount.get()

    fun tryAcquire(): Lease? {
        if (admission.tryAcquire()) return Lease(admission)
        refusalCount.incrementAndGet()
        return null
    }

    fun allow(clientId: UInt): Boolean = requestWindows.take(clientId).also { if (!it) refusalCount.incrementAndGet() }

    /** Whole seconds (1..60) until [clientId]'s request window reopens — the `Retry-After` of a per-key refusal (2.39.0). */
    fun retryAfterSeconds(clientId: UInt): Int = requestWindows.retryAfterSeconds(clientId)

    /**
     * Spends [rows] of [clientId]'s result-row budgets (2.41.0), ALL OR NOTHING across both windows: the per-minute and the per-day
     * budget are both checked first (the day first, since a full day makes waiting out the minute pointless) and only then both taken, so
     * a refusal by either spends none of the other. Null = spent; otherwise the budget that refused, counted into [refusals].
     */
    @Synchronized
    fun spendResultRows(clientId: UInt, rows: Int): ResultRowBudget? {
        val refused = when {
            !resultRowDayWindows.fits(clientId, rows) -> ResultRowBudget.DAY
            !resultRowWindows.fits(clientId, rows) -> ResultRowBudget.MINUTE
            else -> null
        }
        if (refused != null) {
            refusalCount.incrementAndGet()
            return refused
        }
        resultRowDayWindows.take(clientId, rows)
        resultRowWindows.take(clientId, rows)
        return null
    }

    /** Whole seconds until [clientId]'s window of [budget] reopens (1..60 for the minute, up to a day) — the `Retry-After` of a refusal. */
    fun resultRowsRetryAfterSeconds(clientId: UInt, budget: ResultRowBudget): Int = when (budget) {
        ResultRowBudget.MINUTE -> resultRowWindows.retryAfterSeconds(clientId)
        ResultRowBudget.DAY -> resultRowDayWindows.retryAfterSeconds(clientId)
    }

    /**
     * Enters the one runner slot of [clientId]: a `report` key may have ONE admitted runner request in flight, so a stalled body (the
     * five-second deadline) can hold at most one of the four shared admission permits. Null (counted as a refusal) when its slot is
     * taken; close the returned handle when the request ends.
     */
    fun tryEnterRunner(clientId: UInt): AutoCloseable? {
        if (!runnerInFlight.add(clientId)) {
            refusalCount.incrementAndGet()
            return null
        }
        return AutoCloseable { runnerInFlight.remove(clientId) }
    }

    internal fun bucketCount(): Int = requestWindows.count()
}

internal fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size

/** Process-wide budget for result objects retained after a domain service releases its own read
 * reservation. Each GraphQL request holds one reservation until its response is encoded. */
internal class IntegrationRetainedLedger(val capacity: Long = MAX_RETAINED_GRAPHQL_HEAP_BYTES) {
    private val inFlight = AtomicLong(0)

    /** The bytes retained across every open reservation (telemetry). */
    val inFlightBytes: Long get() = inFlight.get()

    fun open(): Reservation = Reservation()

    inner class Reservation : AutoCloseable {
        private var held = 0L
        private var closed = false

        fun charge(value: Any?) {
            check(!closed) { "reservation already closed" }
            val bytes = estimatedRetainedBytes(value)
            while (true) {
                val current = inFlight.get()
                val next = current + bytes
                if (next > capacity) {
                    if (held + bytes > capacity) {
                        throw BadRequestException("Root result exceeds the response memory limit")
                    }
                    throw TooManyRequestsException("Integration response memory is busy — retry shortly")
                }
                if (inFlight.compareAndSet(current, next)) {
                    held += bytes
                    return
                }
            }
        }

        override fun close() {
            if (!closed) {
                closed = true
                inFlight.addAndGet(-held)
            }
        }
    }
}

internal fun estimatedRetainedBytes(value: Any?): Long = when (value) {
    null -> 0L
    is JsonElement -> estimatedHeapBytes(value)
    is String -> 40L + value.length * 2L
    is Map<*, *> -> 64L + value.entries.sumOf { (key, child) ->
        45L + estimatedRetainedBytes(key.toString()) + estimatedRetainedBytes(child)
    }
    is Iterable<*> -> 64L + value.sumOf { 4L + estimatedRetainedBytes(it) }
    is Array<*> -> 64L + value.sumOf { 4L + estimatedRetainedBytes(it) }
    else -> 24L
}

/** Dedicated bounded executor for parsing and graphql-java orchestration. Service fetchers are
 * children of the request scope created on these workers, so timeout/disconnect cancellation
 * still reaches their futures. */
internal class IntegrationExecutor : AutoCloseable {
    private val executor = Executors.newFixedThreadPool(MAX_CONCURRENT_REQUESTS) { runnable ->
        Thread(runnable, "integration-graphql").apply { isDaemon = true }
    }
    val dispatcher: ExecutorCoroutineDispatcher = executor.asCoroutineDispatcher()

    override fun close() = dispatcher.close()
}
