import assert from 'node:assert/strict'
import test from 'node:test'
import {
  cellPolicy, outcomeOf, runCell, summarizeCell, tally,
} from './query-cell.mjs'

test('answers are labelled by what the user would see', () => {
  assert.equal(outcomeOf(200, '{}'), 'OK')
  assert.equal(outcomeOf(429, ''), 'RATE_LIMITED')
  assert.equal(outcomeOf(400, JSON.stringify({ diagnostics: [{ code: 'DEADLINE_EXCEEDED' }] })), 'DEADLINE_EXCEEDED')
  assert.equal(outcomeOf(400, 'not json'), 'HTTP_400')
  assert.equal(outcomeOf(400, '{"title":"Bad Request"}'), 'HTTP_400')
  assert.equal(outcomeOf(503, ''), 'HTTP_503')
  assert.equal(outcomeOf('ERR', ''), 'ERROR')
  assert.deepEqual(tally(['a', 'b', 'a']), { a: 2, b: 1 })
})

test('the policy is the plan\'s, and --quick shortens it', () => {
  assert.deepEqual(cellPolicy(), { warmups: 3, seconds: 6, maxSamples: 400, minSamples: 20, hardStopSeconds: 60, retryDelaysMs: [1000, 2000] })
  assert.equal(cellPolicy({ quick: true }).seconds, 2)
})

const instant = { warmups: 1, seconds: 0, maxSamples: 10, minSamples: 4, hardStopSeconds: 60, retryDelaysMs: [0, 0] }

test('a cell collects at least the minimum samples and stops at the cap, warm-ups excluded', async () => {
  let calls = 0
  const cell = await runCell({
    attempt: async () => { calls += 1; return { status: 200, outcome: 'OK', ms: 5, bytes: 100 } },
    concurrency: 2, policy: instant, wait: async () => {},
  })
  assert.ok(cell.samples >= 4 && cell.samples <= 11, String(cell.samples))
  assert.equal(calls, cell.samples + 1)
  assert.deepEqual(cell.firstTry, { OK: cell.samples })
  assert.equal(cell.p50, 5)
  assert.equal(cell.p99, undefined, 'p99 needs 200 first-try successes')
  assert.equal(cell.failureShare, 0)
})

test('a 429 is retried twice, the first try and the final answer are told apart', async () => {
  let call = 0
  const delays = []
  const cell = await runCell({
    attempt: async () => {
      call += 1
      // The warm-up answers 200; every sample then gets 429, 429, 200.
      if (call === 1) return { status: 200, outcome: 'OK', ms: 1, bytes: 1 }
      return (call - 1) % 3 === 0 ? { status: 200, outcome: 'OK', ms: 7, bytes: 50, body: '{"nodes":[1,2]}' } : { status: 429, outcome: 'RATE_LIMITED', ms: 1, bytes: 0 }
    },
    concurrency: 1, policy: { ...instant, minSamples: 3, maxSamples: 3, retryDelaysMs: [1000, 2000] }, wait: async (ms) => { delays.push(ms) },
    capture: (body) => assert.equal(JSON.parse(body).nodes.length, 2),
  })
  assert.equal(cell.samples, 3)
  assert.deepEqual(cell.firstTry, { RATE_LIMITED: 3 })
  assert.deepEqual(cell.afterRetries, { OK: 3 })
  assert.equal(cell.firstTry429Share, 1)
  assert.equal(cell.failureShare, 0)
  assert.deepEqual(delays, [1000, 2000, 1000, 2000, 1000, 2000])
})

test('a persistent 429 becomes a failure after the two retries', async () => {
  const cell = await runCell({
    attempt: async () => ({ status: 429, outcome: 'RATE_LIMITED', ms: 1, bytes: 0 }),
    concurrency: 1, policy: { ...instant, minSamples: 2, maxSamples: 2 }, wait: async () => {},
  })
  assert.deepEqual(cell.afterRetries, { RATE_LIMITED: 2 })
  assert.equal(cell.failureShare, 1)
  assert.equal(cell.p50, undefined)
})

test('the hard stop ends a cell that cannot reach its minimum', async () => {
  let clock = 0
  const cell = await runCell({
    attempt: async () => { clock += 40_000; return { status: 200, outcome: 'OK', ms: 40_000, bytes: 1 } },
    concurrency: 1, policy: { ...instant, minSamples: 20, hardStopSeconds: 60 }, now: () => clock, wait: async () => {},
  })
  assert.ok(cell.samples < 20)
})

test('the summary counts budget hits, near-budget answers and p99 with 200 samples', () => {
  const rows = [
    ...Array.from({ length: 200 }, (_, index) => ({ firstOutcome: 'OK', outcome: 'OK', firstMs: index + 1, totalMs: index + 1, bytes: 10 })),
    { firstOutcome: 'DEADLINE_EXCEEDED', outcome: 'DEADLINE_EXCEEDED', firstMs: 2100, totalMs: 2100, bytes: 0 },
    { firstOutcome: 'OK', outcome: 'OK', firstMs: 1600, totalMs: 1600, bytes: 99 },
  ]
  const summary = summarizeCell(rows, 10, 1)
  assert.equal(summary.samples, 202)
  assert.equal(summary.budgetHitRate, Number((1 / 202).toFixed(4)))
  assert.equal(summary.nearBudgetShare, Number((2 / 202).toFixed(4)))
  assert.equal(summary.bytes, 99)
  assert.ok(summary.p99 !== undefined)
  assert.equal(summary.requestsPerSecond, 20.2)
})
