// The server-side signals of the back-end phase (plan 3.4): the paced telemetry reader, the `docker stats`
// stream, the 1 Hz PostgreSQL connection count, the database snapshot and the per-window log counts. The
// parsers and window reducers are pure (and tested); the readers shell out through `command`/`background`
// and never throw into a measurement: a signal that could not be read is `{ error }`, not a failed run.
// Only counts and numbers leave this module, never a log line, a token or a query.

import { setTimeout as delay } from 'node:timers/promises'
import { background, command } from '../graphql-smoke/support.mjs'

// ---- telemetry ------------------------------------------------------------------------------------

/** The telemetry read API allows 30 requests a minute per user: stay under 24 (one every 2.5 s). */
export const TELEMETRY_MIN_GAP_MS = 2_500

/** The newest live process of a `/telemetry/current` body (the app restarts between rungs, so older ones linger as stale). */
export function newestLiveProcess(processes) {
  const live = (processes ?? []).filter((process) => !process.stale)
  const pool = live.length > 0 ? live : (processes ?? [])
  return [...pool].sort((a, b) => b.startedAt - a.startedAt || b.lastSeenAt - a.lastSeenAt)[0]
}

/** Flattens `/telemetry/current` to the figures the report reads (null stays null; never zero for "unknown"). */
export function parseTelemetryCurrent(body) {
  const process = newestLiveProcess(body?.processes)
  if (!process) return { processes: 0 }
  const { memory, jvm, pressure } = process
  const total = body.requests?.total
  return {
    processes: body.processes.length,
    processId: process.id,
    startedAt: process.startedAt,
    lastSeenAt: process.lastSeenAt,
    generatedAt: body.generatedAt,
    sampledAt: process.sampledAt,
    stale: process.stale,
    heapUsedBytes: memory.heapUsedBytes,
    heapMaxBytes: memory.heapMaxBytes,
    oldGenPeakBytes: memory.oldGenPeakBytes,
    rssBytes: memory.rssBytes,
    workingSetBytes: memory.workingSetBytes,
    cgroupPeakBytes: memory.cgroupPeakBytes,
    percentOfLimit: memory.percentOfLimit,
    cpuRatio: jvm.cpuRatio,
    threads: jvm.threads,
    gcCount: jvm.gcCount,
    gcTimeMs: jvm.gcTimeMs,
    poolAcquired: jvm.poolAcquired,
    poolPending: jvm.poolPending,
    poolAllocated: jvm.poolAllocated,
    ledgerInFlightBytes: pressure.ledgerInFlightBytes,
    ledgerPeakBytes: pressure.ledgerPeakBytes,
    ledgerRefusals: pressure.ledgerRefusals,
    // 2.49.0: the part of ledgerInFlightBytes the shared workspace holds (absent before 2.49.0, then undefined).
    ledgerSharedBytes: pressure.ledgerSharedBytes,
    queryInUse: pressure.queryInUse,
    queryRefusals: pressure.queryRefusals,
    jqQuarantined: pressure.jqQuarantined,
    jqActive: pressure.jqActive,
    jqQueued: pressure.jqQueued,
    requests: total ? {
      windowSeconds: body.requests.windowSeconds, count: total.count, p50Ms: total.p50Ms, p95Ms: total.p95Ms,
      serverErrors: total.serverErrors, rateLimited: total.rateLimited,
    } : undefined,
    limits: body.limits ? {
      readLedgerBytes: body.limits.readLedgerBytes, entityQueryPermits: body.limits.entityQueryPermits, jqWorkers: body.limits.jqWorkers,
      jqQueueCapacity: body.limits.jqQueueCapacity, poolMaxSize: body.limits.poolMaxSize,
    } : undefined,
  }
}

/**
 * Reduces a `/telemetry/history` body to one line per series for the buckets at or after `fromMs` (the phase's
 * start, widened by one bucket): `peak` (the largest `max`), `total` of a DELTA series (sum of the bucket totals),
 * `mean` of the others (plain mean of the bucket averages) and the point count.
 */
export function summarizeHistory(body, fromMs = 0) {
  const widen = (body?.bucketSeconds ?? 0) * 1000
  const series = {}
  for (const entry of body?.series ?? []) {
    const points = (entry.points ?? []).filter((point) => point.t + widen >= fromMs)
    if (points.length === 0) continue
    const line = { unit: entry.unit, kind: entry.kind, points: points.length, peak: Math.max(...points.map((point) => point.max)) }
    const sum = points.reduce((total, point) => total + point.avg, 0)
    if (entry.kind === 'DELTA') line.total = sum
    else line.mean = sum / points.length
    series[entry.key] = line
  }
  return { group: body?.group, range: body?.range, bucketSeconds: body?.bucketSeconds, truncated: body?.truncated, series }
}

/**
 * The paced reader of the ADMIN telemetry endpoints. `gap` spaces consecutive calls (the per-user allowance is
 * 30 a minute and the probe's own session is that user); a `429` is waited out once. Failures answer `{ error }`.
 */
export function createTelemetryReader({
  session, gap = TELEMETRY_MIN_GAP_MS, now = () => Date.now(), sleep = (ms) => delay(ms), refillWait = 20_000,
}) {
  let last = Number.NEGATIVE_INFINITY
  async function read(path) {
    for (let attempt = 0; attempt < 2; attempt += 1) {
      const wait = gap - (now() - last)
      if (wait > 0) await sleep(wait)
      last = now()
      try {
        const response = await session.get(path, { expected: [200, 429], timeout: 30_000 })
        if (response.status === 200) return response.json()
        await sleep(refillWait)
      } catch (error) {
        return { error: String(error.message).slice(0, 200) }
      }
    }
    return { error: 'rate-limited' }
  }
  return {
    async current() {
      const body = await read('/api/v1/telemetry/current')
      return body.error ? body : parseTelemetryCurrent(body)
    },
    async history(group, range = '24h', fromMs = 0) {
      const body = await read(`/api/v1/telemetry/history?group=${encodeURIComponent(group)}&range=${encodeURIComponent(range)}`)
      return body.error ? body : summarizeHistory(body, fromMs)
    },
  }
}

// ---- docker stats ---------------------------------------------------------------------------------

const UNITS = { b: 1, kb: 1e3, mb: 1e6, gb: 1e9, tb: 1e12, kib: 1024, mib: 1024 ** 2, gib: 1024 ** 3, tib: 1024 ** 4 }

/** "123.4MiB" -> bytes (docker prints both decimal and binary units); undefined for anything else. */
export function parseSize(text) {
  const match = /^\s*([0-9.]+)\s*([A-Za-z]*)\s*$/.exec(text ?? '')
  if (!match) return undefined
  const unit = UNITS[match[2].toLowerCase() || 'b']
  return unit === undefined ? undefined : Math.round(Number(match[1]) * unit)
}

// eslint-disable-next-line no-control-regex
const ANSI = /\u001b\[[0-9;?]*[A-Za-z]/g

/** One `docker stats --format '{{json .}}'` line -> `{ name, cpuPercent, memBytes, memLimitBytes }`, or undefined. */
export function parseStatsLine(line) {
  const clean = line.replace(ANSI, '').trim()
  if (!clean.startsWith('{')) return undefined
  try {
    const row = JSON.parse(clean)
    const [used, limit] = String(row.MemUsage ?? '').split('/')
    const cpuPercent = Number(String(row.CPUPerc ?? '').replace('%', ''))
    const memBytes = parseSize(used)
    if (!row.Name || !Number.isFinite(cpuPercent) || memBytes === undefined) return undefined
    return { name: row.Name, cpuPercent, memBytes, memLimitBytes: parseSize(limit) }
  } catch {
    return undefined
  }
}

/** Per container: sample count, mean and peak CPU % (100 = one core) and memory over the samples inside `[from, to]`. */
export function summarizeStats(samples, from, to) {
  const byName = {}
  for (const sample of samples) {
    if (sample.at < from || sample.at > to) continue
    byName[sample.name] ??= []
    byName[sample.name].push(sample)
  }
  const result = {}
  for (const [name, rows] of Object.entries(byName)) {
    const mean = (pick) => rows.reduce((total, row) => total + pick(row), 0) / rows.length
    result[name] = {
      samples: rows.length,
      cpuMean: Number(mean((row) => row.cpuPercent).toFixed(1)),
      cpuPeak: Math.max(...rows.map((row) => row.cpuPercent)),
      memMeanBytes: Math.round(mean((row) => row.memBytes)),
      memPeakBytes: Math.max(...rows.map((row) => row.memBytes)),
    }
  }
  return result
}

/**
 * Streams `docker stats` for the named containers until `stop()`. Samples carry the host receipt time, so a window
 * is just two timestamps; docker prints a row about every two seconds, so a cell shorter than that has none.
 */
export function startStatsStream(containers, { now = () => Date.now(), spawn = background } = {}) {
  const samples = []
  const handle = spawn('docker', ['stats', '--format', '{{json .}}', ...containers], { stdio: ['ignore', 'pipe', 'ignore'] })
  let buffer = ''
  handle.child.stdout?.setEncoding('utf8')
  handle.child.stdout?.on('data', (chunk) => {
    buffer += chunk
    const lines = buffer.split('\n')
    buffer = lines.pop() ?? ''
    for (const line of lines) {
      const parsed = parseStatsLine(line)
      if (parsed) samples.push({ ...parsed, at: now() })
    }
  })
  return {
    samples,
    window: (from, to = now()) => summarizeStats(samples, from, to),
    stop: () => handle.stop(),
  }
}

// ---- PostgreSQL (read-only SQL inside the probe's own container) -------------------------------------

async function psql(container, sql, timeout = 30_000) {
  const { stdout } = await command('docker', ['exec', container, 'psql', '-U', 'toadie', '-d', 'toadie', '-At', '-c', sql], { timeout })
  return stdout
}

export const CONNECTIONS_SQL = "select state || '|' || n from (select coalesce(state, 'none') as state, count(*) as n from pg_stat_activity where application_name = 'toadie' group by 1) counted"

/** `state|count` lines -> `{ total, byState }`. */
export function parseConnections(stdout) {
  const byState = {}
  let total = 0
  for (const line of stdout.trim().split('\n')) {
    const [state, count] = line.split('|')
    if (!state || !Number.isFinite(Number(count))) continue
    byState[state] = Number(count)
    total += Number(count)
  }
  return { total, byState }
}

/** Peak of the pool-wait evidence over the samples inside `[from, to]` (a plateau at the pool size is C5/O19's signature). */
export function summarizeConnections(samples, from, to, poolMaxSize = 20) {
  const rows = samples.filter((sample) => sample.at >= from && sample.at <= to)
  if (rows.length === 0) return { samples: 0 }
  const peak = (pick) => Math.max(...rows.map(pick))
  const atMax = rows.filter((row) => row.total >= poolMaxSize).length
  return {
    samples: rows.length,
    peakTotal: peak((row) => row.total),
    peakActive: peak((row) => row.byState.active ?? 0),
    peakIdleInTransaction: peak((row) => row.byState['idle in transaction'] ?? 0),
    shareAtPoolMax: Number((atMax / rows.length).toFixed(2)),
  }
}

/** A 1 Hz sampler of the app's connections as PostgreSQL sees them; failures skip a tick. */
export function startConnectionSampler(container, { intervalMs = 1_000, now = () => Date.now(), exec = psql } = {}) {
  const samples = []
  const failed = { ticks: 0, last: undefined }
  let running = true
  const loop = (async () => {
    while (running) {
      const started = now()
      try {
        samples.push({ at: started, ...parseConnections(await exec(container, CONNECTIONS_SQL, 10_000)) })
      } catch (error) {
        // a missed tick is a gap in the series, never a failed run; it is counted so an always-failing query is visible
        failed.ticks += 1
        failed.last = String(error.message).slice(0, 160)
      }
      const wait = intervalMs - (now() - started)
      if (running && wait > 0) await delay(wait)
    }
  })()
  return {
    samples,
    failed,
    window: (from, to = now(), poolMaxSize) => ({
      ...summarizeConnections(samples, from, to, poolMaxSize), ...(failed.ticks > 0 ? { failedTicks: failed.ticks, lastError: failed.last } : {}),
    }),
    async stop() {
      running = false
      await loop
    },
  }
}

const SNAPSHOT_SQL = `
select 'active|' || count(*) || '|' || coalesce(sum(octet_length(document) + coalesce(octet_length(team), 0)), 0)
  || '|' || coalesce(sum(octet_length(synced_content)), 0) from entities where not marked_as_deleted
union all select 'table|' || relname || '|' || pg_total_relation_size(oid) from (
  select oid, relname from pg_class where relkind = 'r' and relnamespace = 'public'::regnamespace
  order by pg_total_relation_size(oid) desc limit 8) largest
union all select 'database|' || pg_database_size('toadie')`

/** W (the document bytes the server budgets), the sync-baseline bytes and the eight largest tables. */
export function parseSnapshot(stdout) {
  const snapshot = { tables: {} }
  for (const line of stdout.trim().split('\n')) {
    const [kind, first, second, third] = line.split('|')
    if (kind === 'active') Object.assign(snapshot, { activeEntities: Number(first), workspaceBytes: Number(second), syncBaselineBytes: Number(third) })
    else if (kind === 'table') snapshot.tables[first] = Number(second)
    else if (kind === 'database') snapshot.databaseBytes = Number(first)
  }
  return snapshot
}

export async function databaseSnapshot(container) {
  try {
    return parseSnapshot(await psql(container, SNAPSHOT_SQL, 60_000))
  } catch (error) {
    return { error: String(error.message).slice(0, 200) }
  }
}

// ---- logs -----------------------------------------------------------------------------------------

/** What each counter greps for (class and message names read from the code, not from a captured log). */
export const LOG_PATTERNS = {
  outOfMemory: 'OutOfMemoryError|OutOfDirectMemoryError',
  poolAcquireTimeout: 'PoolAcquireTimeoutException|has been pending for more than the acquireTimeout',
  statementTimeout: 'canceling statement due to statement timeout',
  responseDeadline: 'DatabaseResponseTimeoutException|R2dbcTimeoutException',
  // The catch-all 500 handler's record body (plugins/ErrorHandling.kt) and every ERROR/FATAL-severity record of the OpenTelemetry
  // console exporter (`<ISO time> ERROR '<body>' : ...`, app-log.mjs); the first stack trace is `appLogScan`'s job.
  unhandledException: 'Unhandled exception while processing',
  errorRecords: "^[0-9T:.Z-]+(\\[[A-Za-z0-9/_+-]+\\])? (ERROR|FATAL)[0-9]*( \\[eventName:[^]]*\\])? '",
}

/**
 * Counts of log lines since `sinceIso` per pattern. The count happens inside a shell pipe (`grep -c`), so only a
 * number crosses back: the whole log would overflow the 16 MiB buffer of `command` and never belongs in an artefact.
 */
export async function logCounts(container, sinceIso, patterns = LOG_PATTERNS) {
  const counts = {}
  for (const [name, pattern] of Object.entries(patterns)) {
    try {
      const { stdout } = await command(
        'sh', ['-c', 'docker logs --since "$1" "$2" 2>&1 | grep -c -E "$3" || true', 'sh', sinceIso, container, pattern], { timeout: 60_000 },
      )
      counts[name] = Number(stdout.trim()) || 0
    } catch {
      counts[name] = null
    }
  }
  return counts
}
