import assert from 'node:assert/strict'
import test from 'node:test'
import { scanLogText } from './app-log.mjs'
import {
  countMemoryErrors,
  parseVmStatus, percentile, renderReport, statusHistogram, summarize, summarizeCell,
} from './report.mjs'

const sample = (status, ms, bytes = 0) => ({ status, ms, bytes })

test('status histogram orders numeric statuses first and counts transport errors last', () => {
  const samples = [sample(429, 5), sample(200, 5), sample('ERR', 5), sample(200, 5), sample(502, 5)]
  assert.equal(statusHistogram(samples), '200x2, 429x1, 502x1, ERRx1')
  assert.equal(statusHistogram([]), '')
})

test('percentile is nearest-rank and tolerates empty and single inputs', () => {
  assert.equal(percentile([], 0.5), undefined)
  assert.equal(percentile([7], 0.5), 7)
  assert.equal(percentile([10, 40, 20, 30], 0.5), 20)
  assert.equal(percentile([10, 40, 20, 30], 1), 40)
})

test('summary takes latency from every sample but payload only from successful responses', () => {
  const row = summarize([sample(200, 100, 2048), sample(429, 10, 90_000), sample(200, 300, 4096)])
  assert.equal(row.statuses, '200x2, 429x1')
  assert.equal(row.p50, 100)
  assert.equal(row.max, 300)
  assert.equal(row.kib, 4)
  assert.equal(summarize([sample(500, 1, 10)]).kib, undefined)
})

test('VM status parsing reads RSS and high-water mark and survives a missing field', () => {
  const text = 'Name:\tjava\nVmPeak:\t 900000 kB\nVmHWM:\t  532480 kB\nVmRSS:\t  518144 kB\nThreads:\t40\n'
  assert.deepEqual(parseVmStatus(text), { rssKb: 518144, hwmKb: 532480 })
  assert.deepEqual(parseVmStatus('Name:\tjava\n'), { rssKb: undefined, hwmKb: undefined })
})

test('report renders one row per endpoint and concurrency plus the memory section', () => {
  const markdown = renderReport({
    workspace: { entities: 300, files: 297, notes: ['entities: stopped by limit'] },
    cells: [
      { endpoint: '/api/v1/entities/graph', concurrency: 1, samples: [sample(200, 120, 1024 * 512)] },
      { endpoint: '/api/v1/entities/graph', concurrency: 3, samples: [sample(200, 400, 1024 * 512), sample(429, 20), sample(200, 380, 1024 * 512)] },
    ],
    memory: { before: { rssKb: 300 * 1024, hwmKb: 310 * 1024 }, after: { rssKb: 500 * 1024, hwmKb: 520 * 1024 }, restartCount: 0, oomKilled: false },
  })
  assert.match(markdown, /Workspace: 300 entities, 297 catalog files\./)
  assert.match(markdown, /- entities: stopped by limit/)
  assert.match(markdown, /\| `\/api\/v1\/entities\/graph` \| 1 \| 200x1 \| 120 \| 120 \| 512 \|/)
  assert.match(markdown, /\| `\/api\/v1\/entities\/graph` \| 3 \| 200x2, 429x1 \| 380 \| 400 \| 512 \|/)
  assert.match(markdown, /\| before reads \| 300 MiB \| 310 MiB \|/)
  assert.match(markdown, /\| after reads \| 500 MiB \| 520 MiB \|/)
  assert.match(markdown, /Container restarts: 0\n/)
})

test('report flags an OOM-killed restarting container and unreadable memory', () => {
  const markdown = renderReport({
    workspace: { entities: 1, files: 1 },
    cells: [],
    memory: { before: {}, after: {}, restartCount: 2, oomKilled: true },
  })
  assert.match(markdown, /Container restarts: 2 \(OOM-killed\)/)
  assert.match(markdown, /\| after reads \| n\/a \| n\/a \|/)
})

test('app log memory errors are counted per line and reported as n/a when the log is unreadable', () => {
  const log = 'ok\njava.lang.OutOfMemoryError: Java heap space\nx\nio.netty.util.internal.OutOfDirectMemoryError: failed\n'
  assert.equal(countMemoryErrors(log), 2)
  assert.equal(countMemoryErrors('all quiet\n'), 0)
  const base = { workspace: { entities: 1, files: 1 }, cells: [], memory: { before: {}, after: {}, restartCount: 0, oomKilled: false } }
  assert.match(renderReport(base), /OutOfDirectMemoryError: n\/a\n/)
  assert.match(renderReport({ ...base, memory: { ...base.memory, memoryErrors: 2 } }), /OutOfDirectMemoryError: 2\n/)
})

const cellSample = (firstStatus, status, ms, totalMs = ms, bytes = 1000, retries = 0, encoding = 'gzip') => ({
  firstStatus, status, ms, totalMs, bytes, encoding, retries,
})

test('a cell summary keeps the first attempt apart from what the user ends up with', () => {
  const samples = [
    cellSample(200, 200, 10), cellSample(200, 200, 20), cellSample(200, 200, 30), cellSample(200, 200, 40),
    cellSample(429, 200, 5, 1_030, 2000, 1), cellSample(429, 429, 5, 3_020, 0, 2), cellSample(503, 503, 50, 50, 0),
  ]
  const summary = summarizeCell({ samples, elapsedMs: 2_000, concurrency: 5 })
  assert.equal(summary.n, 7)
  assert.equal(summary.firstTry.statuses, '200x4, 429x2, 503x1')
  assert.equal(summary.firstTry.ok, 4)
  assert.equal(Number(summary.firstTry.share429.toFixed(3)), 0.286)
  assert.equal(summary.firstTry.p50, 20, 'first-try successes only: 10, 20, 30, 40')
  assert.equal(summary.firstTry.p95, 40)
  assert.equal(summary.firstTry.p99, undefined, 'p99 needs 200 samples')
  assert.equal(summary.afterRetry.statuses, '200x5, 429x1, 503x1')
  assert.equal(summary.afterRetry.failures, 2)
  assert.equal(summary.afterRetry.retried, 2)
  assert.equal(summary.afterRetry.timeToSuccessP95, 1_030, 'the waits count for the user')
  assert.equal(summary.requestsPerSecond, 3.5)
  assert.equal(summary.encoding, 'gzip')
  assert.equal(summary.maxBytes, 2000)
  assert.deepEqual(summary.failureStatuses.sort(), [429, 503])
})

test('p99 appears with 200 samples and an empty cell does not divide by zero', () => {
  const many = Array.from({ length: 200 }, (_, index) => cellSample(200, 200, index + 1))
  assert.equal(summarizeCell({ samples: many, elapsedMs: 1_000, concurrency: 1 }).firstTry.p99, 198)
  const none = summarizeCell({ samples: [], elapsedMs: 0, concurrency: 1 })
  assert.deepEqual({ n: none.n, share: none.firstTry.share429, failures: none.afterRetry.failureShare, rps: none.requestsPerSecond, bytes: none.bytes }, { n: 0, share: 0, failures: 0, rps: undefined, bytes: undefined })
})

test('the probe:capacity report lists every 5xx answer and the app log scan with its first stack trace', () => {
  const log = scanLogText([
    "2026-12-04T10:00:01.000Z ERROR 'Unhandled exception while processing GET /api/v1/entities/graph' : 0af7651916cd43dd8448eb211c80319c b9c7c989f97918e1 [scopeInfo: a:] {exception.stacktrace=\"x.Y: boom",
    '\tat a.B.c(B.kt:1)"}',
  ].join('\n'))
  const failure = { method: 'GET', path: '/api/v1/entities/graph', at: '2026-12-04T10:00:01.050Z', status: 500, body: '{"title":"An unexpected error occurred"}' }
  const markdown = renderReport({
    workspace: { entities: 1, files: 1 },
    cells: [{ endpoint: '/api/v1/entities/graph', concurrency: 5, samples: [{ ...sample(500, 12), failure }, sample(200, 10)] }],
    memory: { before: {}, after: {}, restartCount: 0, oomKilled: false, memoryErrors: 0, logScan: log },
  })
  assert.match(markdown, /### Server errors seen\n\n- 2026-12-04T10:00:01\.050Z K=5 GET \/api\/v1\/entities\/graph answered 500: "\{\\"title\\":\\"An unexpected error occurred\\"\}"/)
  assert.match(markdown, /### App log\n\nApp log: 1 ERROR records, 1 "Unhandled exception" records\./)
  assert.match(markdown, /```\n2026-12-04T10:00:01\.000Z ERROR 'Unhandled exception while processing GET[^\n]*\n\tat a\.B\.c\(B\.kt:1\)"\}\n```/)
  const quiet = renderReport({ workspace: { entities: 1, files: 1 }, cells: [], memory: { before: {}, after: {}, restartCount: 0, oomKilled: false } })
  assert.doesNotMatch(quiet, /Server errors seen|### App log/)
})

test('the probe:capacity report lists at most 50 of the 5xx answers and says how many there were', () => {
  const failure = (index) => ({ method: 'GET', path: `/p${index}`, at: 'T', status: 500, body: '' })
  const samples = Array.from({ length: 60 }, (_, index) => ({ ...sample(500, 1), failure: failure(index) }))
  const markdown = renderReport({
    workspace: { entities: 1, files: 1 }, cells: [{ endpoint: '/e', concurrency: 20, samples }],
    memory: { before: {}, after: {}, restartCount: 0, oomKilled: false },
  })
  assert.match(markdown, /60 5xx answers in total; the first 50 are listed\./)
  assert.equal(markdown.split('\n').filter((line) => line.startsWith('- T K=20')).length, 50)
})
