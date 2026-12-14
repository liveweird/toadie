import assert from 'node:assert/strict'
import { EventEmitter } from 'node:events'
import test from 'node:test'
import {
  CONNECTIONS_SQL, createTelemetryReader, newestLiveProcess, parseConnections, parseSize, parseSnapshot, parseStatsLine, parseTelemetryCurrent, startConnectionSampler,
  startStatsStream, summarizeConnections, summarizeHistory, summarizeStats,
} from './signals.mjs'

const processBody = (overrides = {}) => ({
  id: 2, instance: 'app', startedAt: 2_000, lastSeenAt: 9_000, sampledAt: 9_000, stale: false, version: null, commit: null,
  memory: {
    heapUsedBytes: 100, heapCommittedBytes: 200, heapMaxBytes: 256, oldGenPeakBytes: 90, nonHeapBytes: 1, directBytes: 2, rssBytes: 300,
    cgroupCurrentBytes: 1, cgroupAnonBytes: 1, workingSetBytes: 280, cgroupPeakBytes: 400, containerLimitBytes: 512, percentOfLimit: 54.7,
  },
  jvm: { cpuRatio: 0.25, threads: 40, gcCount: 3, gcTimeMs: 12, poolAcquired: 4, poolIdle: 2, poolPending: 1, poolAllocated: 6 },
  pressure: {
    ledgerInFlightBytes: 10, ledgerPeakBytes: 5_000_000, ledgerRefusals: 2, ledgerSharedBytes: 4_000_000, queryInUse: 1, queryRefusals: 0, jqQuarantined: 0,
    jqActive: 1, jqQueued: 3, fetchActive: 0, fetchQueued: 0, integrationInUse: null, integrationRetainedBytes: null, integrationRefusals: null,
  },
  ...overrides,
})

test('the newest live process wins; stale ones only count when nothing else lives', () => {
  const old = processBody({ id: 1, startedAt: 1_000, stale: true })
  const fresh = processBody({ id: 2, startedAt: 2_000 })
  assert.equal(newestLiveProcess([old, fresh]).id, 2)
  assert.equal(newestLiveProcess([processBody({ id: 1, startedAt: 1_000, stale: true }), processBody({ id: 3, startedAt: 3_000, stale: true })]).id, 3)
  assert.equal(newestLiveProcess([]), undefined)
})

test('telemetry current is flattened and keeps null as null', () => {
  const flat = parseTelemetryCurrent({
    processes: [processBody({ id: 1, startedAt: 1_000, stale: true }), processBody()],
    limits: { readLedgerBytes: 67_108_864, entityQueryPermits: 4, jqWorkers: 4, jqQueueCapacity: 64, poolMaxSize: 20, secret: 'ignored' },
    requests: { windowSeconds: 60, total: { route: '*', count: 100, p50Ms: 4, p95Ms: 40, serverErrors: 0, rateLimited: 7 }, routes: [] },
  })
  assert.equal(flat.processId, 2)
  assert.equal(flat.ledgerPeakBytes, 5_000_000)
  assert.equal(flat.ledgerSharedBytes, 4_000_000, 'the shared workspace bytes (2.49.0) ride the flat reading')
  assert.equal(flat.poolPending, 1)
  assert.deepEqual(flat.requests, { windowSeconds: 60, count: 100, p50Ms: 4, p95Ms: 40, serverErrors: 0, rateLimited: 7 })
  assert.equal(flat.limits.readLedgerBytes, 67_108_864)
  assert.equal('secret' in flat.limits, false)
  assert.deepEqual(parseTelemetryCurrent({ processes: [] }), { processes: 0 })
  assert.equal(parseTelemetryCurrent({ processes: [processBody({ memory: { ...processBody().memory, oldGenPeakBytes: null } })] }).oldGenPeakBytes, null)
})

test('a history is reduced to peak, total (deltas) or mean (gauges) over the buckets inside the window', () => {
  const body = {
    group: 'pressure', range: '24h', bucketSeconds: 60, truncated: false,
    series: [
      { key: 'ledger.peak', metric: 'ledger.peak', label: '', unit: 'BYTES', kind: 'GAUGE', points: [{ t: 0, avg: 9, max: 99 }, { t: 100_000, avg: 4, max: 6 }, { t: 160_000, avg: 6, max: 8 }] },
      { key: 'ledger.refusals', metric: 'ledger.refusals', label: '', unit: 'COUNT', kind: 'DELTA', points: [{ t: 100_000, avg: 2, max: 2 }, { t: 160_000, avg: 3, max: 3 }] },
      { key: 'old', metric: 'old', label: '', unit: 'COUNT', kind: 'GAUGE', points: [{ t: 0, avg: 1, max: 1 }] },
    ],
  }
  const summary = summarizeHistory(body, 100_000)
  assert.deepEqual(summary.series['ledger.peak'], { unit: 'BYTES', kind: 'GAUGE', points: 2, peak: 8, mean: 5 })
  assert.deepEqual(summary.series['ledger.refusals'], { unit: 'COUNT', kind: 'DELTA', points: 2, peak: 3, total: 5 })
  assert.equal('old' in summary.series, false, 'a series with nothing inside the window is left out')
  assert.equal(summary.bucketSeconds, 60)
})

test('the telemetry reader spaces its calls, waits out one 429 and never throws', async () => {
  let clock = 0
  const sleeps = []
  const calls = []
  const answers = [{ status: 200, body: { processes: [processBody()], requests: { total: null } } }, { status: 429 }, { status: 200, body: { group: 'jvm', range: '24h', bucketSeconds: 60, series: [] } }]
  const session = {
    get: async (path) => {
      calls.push([clock, path])
      const answer = answers.shift()
      return { status: answer.status, json: () => answer.body }
    },
  }
  const reader = createTelemetryReader({ session, gap: 2_500, refillWait: 20_000, now: () => clock, sleep: async (ms) => { sleeps.push(ms); clock += ms } })
  assert.equal((await reader.current()).processId, 2)
  clock += 100
  const history = await reader.history('jvm', '24h', 0)
  assert.equal(history.group, 'jvm')
  assert.deepEqual(sleeps, [2_400, 20_000], 'the gap, then the refill wait (which already covers the next gap)')
  assert.match(calls[2][1], /history\?group=jvm&range=24h/)

  const failing = createTelemetryReader({ session: { get: async () => { throw new Error('boom') } }, gap: 0, now: () => 0, sleep: async () => {} })
  assert.deepEqual(await failing.current(), { error: 'boom' })
  const limited = createTelemetryReader({ session: { get: async () => ({ status: 429, json: () => ({}) }) }, gap: 0, refillWait: 0, now: () => 0, sleep: async () => {} })
  assert.deepEqual(await limited.current(), { error: 'rate-limited' })
})

test('docker prints binary and decimal sizes', () => {
  assert.equal(parseSize('512MiB'), 536_870_912)
  assert.equal(parseSize('1.5GiB'), 1_610_612_736)
  assert.equal(parseSize('120kB'), 120_000)
  assert.equal(parseSize('0B'), 0)
  assert.equal(parseSize('12 parsecs'), undefined)
  assert.equal(parseSize(undefined), undefined)
})

test('a docker stats line parses, with or without the terminal escape codes', () => {
  const line = '{"Name":"toadie-cap-x-app","CPUPerc":"105.25%","MemUsage":"301.5MiB / 512MiB","MemPerc":"58.9%"}'
  assert.deepEqual(parseStatsLine(line), { name: 'toadie-cap-x-app', cpuPercent: 105.25, memBytes: 316_145_664, memLimitBytes: 536_870_912 })
  assert.equal(parseStatsLine(`\u001b[2J\u001b[H${line}`).cpuPercent, 105.25)
  assert.equal(parseStatsLine('not json'), undefined)
  assert.equal(parseStatsLine('{"Name":"x","CPUPerc":"--","MemUsage":"-- / --"}'), undefined)
})

test('stats are summarised per container inside a window only', () => {
  const samples = [
    { name: 'a', at: 0, cpuPercent: 500, memBytes: 9 }, { name: 'a', at: 10, cpuPercent: 100, memBytes: 100 },
    { name: 'a', at: 20, cpuPercent: 300, memBytes: 300 }, { name: 'b', at: 20, cpuPercent: 10, memBytes: 5 }, { name: 'a', at: 99, cpuPercent: 900, memBytes: 900 },
  ]
  assert.deepEqual(summarizeStats(samples, 5, 50), {
    a: { samples: 2, cpuMean: 200, cpuPeak: 300, memMeanBytes: 200, memPeakBytes: 300 },
    b: { samples: 1, cpuMean: 10, cpuPeak: 10, memMeanBytes: 5, memPeakBytes: 5 },
  })
  assert.deepEqual(summarizeStats(samples, 200, 300), {})
})

test('the stats stream cuts chunks into lines and windows what it received', async () => {
  const stdout = new EventEmitter()
  stdout.setEncoding = () => {}
  let stopped = false
  let clock = 0
  const spawn = () => ({ child: { stdout }, stop: async () => { stopped = true } })
  const stream = startStatsStream(['app', 'db'], { spawn, now: () => clock })
  const row = (name, cpu) => `{"Name":"${name}","CPUPerc":"${cpu}%","MemUsage":"10MiB / 512MiB"}`
  clock = 100
  stdout.emit('data', `${row('app', 50)}\n${row('db', 5).slice(0, 20)}`)
  clock = 200
  stdout.emit('data', `${row('db', 5).slice(20)}\n`)
  assert.equal(stream.samples.length, 2)
  assert.deepEqual(stream.window(0, 150).app.samples, 1)
  assert.deepEqual(Object.keys(stream.window(150, 300)), ['db'])
  await stream.stop()
  assert.equal(stopped, true)
})

test('connection rows parse and a plateau at the pool size shows', () => {
  assert.deepEqual(parseConnections('active|3\nidle|4\nidle in transaction|1\n'), { total: 8, byState: { active: 3, idle: 4, 'idle in transaction': 1 } })
  assert.deepEqual(parseConnections(''), { total: 0, byState: {} })
  const samples = [
    { at: 1, total: 20, byState: { active: 15, idle: 5 } }, { at: 2, total: 20, byState: { active: 12, 'idle in transaction': 2 } },
    { at: 3, total: 6, byState: { idle: 6 } }, { at: 99, total: 20, byState: {} },
  ]
  assert.deepEqual(summarizeConnections(samples, 0, 10), { samples: 3, peakTotal: 20, peakActive: 15, peakIdleInTransaction: 2, shareAtPoolMax: 0.67 })
  assert.deepEqual(summarizeConnections(samples, 50, 60), { samples: 0 })
})

test('the connection sampler skips a failed tick and stops cleanly', async () => {
  let calls = 0
  const sampler = startConnectionSampler('pg', {
    intervalMs: 1,
    exec: async () => { calls += 1; if (calls === 2) throw new Error('exec failed'); return 'active|2\nidle|1\n' },
  })
  while (calls < 4) await new Promise((resolve) => setTimeout(resolve, 2))
  await sampler.stop()
  assert.ok(sampler.samples.length >= 2)
  assert.deepEqual(sampler.samples[0].byState, { active: 2, idle: 1 })
  assert.equal(sampler.window(0, Date.now() + 1000).peakTotal, 3)
  assert.equal(sampler.window(0, Date.now() + 1000).failedTicks, 1)
  assert.equal(sampler.window(0, Date.now() + 1000).lastError, 'exec failed')
})

test('the connection query groups by the state alone (an aggregate cannot be in GROUP BY)', () => {
  assert.match(CONNECTIONS_SQL, /group by 1\) counted$/)
  assert.doesNotMatch(CONNECTIONS_SQL.split('from (')[0], /count/)
})

test('the database snapshot parses W, the sync baseline and the tables', () => {
  assert.deepEqual(parseSnapshot('active|1000|524288|1024\ntable|entities|9000000\ntable|entity_events|3000\ndatabase|42000000\n'), {
    tables: { entities: 9_000_000, entity_events: 3_000 }, activeEntities: 1000, workspaceBytes: 524_288, syncBaselineBytes: 1024, databaseBytes: 42_000_000,
  })
})

test('the unhandled-exception and ERROR-record patterns select exactly the exporter records they name (grep -E, as logCounts runs it)', async () => {
  const { execFileSync } = await import('node:child_process')
  const { LOG_PATTERNS } = await import('./signals.mjs')
  const log = [
    "2026-12-04T10:00:00.100Z INFO 'Application started' : 00000000000000000000000000000000 0000000000000000 [scopeInfo: a:] {}",
    "2026-12-04T10:00:01.123456Z ERROR 'Unhandled exception while processing GET /api/v1/x' : 0af7651916cd43dd8448eb211c80319c b9c7c989f97918e1 [scopeInfo: a:] {exception.stacktrace=\"x.Y: z",
    '\tat a.B.c(B.kt:1)", exception.type="x.Y"}',
    "2026-12-04T10:00:02Z ERROR 'Database failure' : 00000000000000000000000000000000 0000000000000000 [scopeInfo: a:] {}",
    "2026-12-04T10:00:02.5Z FATAL [eventName: x] 'Out of memory' : 00000000000000000000000000000000 0000000000000000 [scopeInfo: a:] {}",
    "2026-12-04T10:00:03Z WARN 'Unhandled exception while processing is only a WARN here' : 00000000000000000000000000000000 0000000000000000 [scopeInfo: a:] {}",
    '',
  ].join('\n')
  const count = (name) => Number(execFileSync('sh', ['-c', 'grep -c -E "$1" || true', 'sh', LOG_PATTERNS[name]], { input: log, encoding: 'utf8' }).trim())
  assert.equal(count('unhandledException'), 2, 'the body prefix, whatever the severity')
  assert.equal(count('errorRecords'), 3, 'ERROR and FATAL header lines (with or without an event name), not the stack trace lines')
})
