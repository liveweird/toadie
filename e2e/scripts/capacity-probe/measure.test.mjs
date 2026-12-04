import assert from 'node:assert/strict'
import test from 'node:test'
import { runCell, runSequence, SPA_RETRY_DELAYS_MS } from './measure.mjs'

/** A fake clock: `send` and `sleep` advance it, so a "6 second" cell takes no real time. */
function clock() {
  const state = { t: 0, sleeps: [] }
  return {
    state,
    now: () => state.t,
    sleep: async (ms) => { state.sleeps.push(ms); state.t += ms },
  }
}

test('a cell runs the closed loop until the duration has passed and the minimum was started', async () => {
  const { state, now, sleep } = clock()
  let calls = 0
  const send = async () => { calls += 1; state.t += 10; return { status: 200, bytes: 1024, encoding: 'gzip' } }
  const cell = await runCell({ concurrency: 1, send, durationMs: 100, minSamples: 5, maxSamples: 400, warmups: 3, now, sleep })
  assert.equal(cell.samples.length, 10)
  assert.equal(calls, 13, 'three warm-ups are sent but never recorded')
  assert.deepEqual(cell.samples.map((sample) => sample.ms), Array(10).fill(10))
  assert.equal(cell.stopped, 'time')
  assert.equal(cell.samples[0].encoding, 'gzip')
  assert.equal(cell.samples[3].at, 30)
})

test('the minimum outlives the duration, the maximum and the hard stop outrank everything', async () => {
  const slow = clock()
  const sendSlow = async () => { slow.state.t += 1_000; return { status: 200 } }
  const minimum = await runCell({ concurrency: 1, send: sendSlow, durationMs: 100, minSamples: 20, warmups: 0, hardStopMs: 60_000, now: slow.now, sleep: slow.sleep })
  assert.equal(minimum.samples.length, 20, 'twenty samples even though the 100 ms are long gone')

  const capped = clock()
  const sendFast = async () => { capped.state.t += 1; return { status: 200 } }
  const maximum = await runCell({ concurrency: 4, send: sendFast, durationMs: 1_000_000, maxSamples: 25, warmups: 0, now: capped.now, sleep: capped.sleep })
  assert.equal(maximum.samples.length, 25)
  assert.equal(maximum.stopped, 'samples')

  const stuck = clock()
  const sendStuck = async () => { stuck.state.t += 5_000; return { status: 200 } }
  const hard = await runCell({ concurrency: 1, send: sendStuck, durationMs: 1_000, minSamples: 20, warmups: 0, hardStopMs: 20_000, now: stuck.now, sleep: stuck.sleep })
  assert.equal(hard.samples.length, 4, 'the hard stop beats the 20-sample minimum')
  assert.equal(hard.stopped, 'hard-stop')
})

test('a 429 is retried the way the SPA retries it: after 1 s and after 2 s, then the failure stands', async () => {
  assert.deepEqual(SPA_RETRY_DELAYS_MS, [1_000, 2_000])
  const absorbed = clock()
  const answers = [429, 429, 200]
  const sendAbsorbed = async () => { absorbed.state.t += 20; return { status: answers.shift() ?? 200, bytes: 7 } }
  const one = await runCell({ concurrency: 1, send: sendAbsorbed, durationMs: 0, minSamples: 1, maxSamples: 1, warmups: 0, now: absorbed.now, sleep: absorbed.sleep })
  assert.deepEqual(absorbed.state.sleeps, [1_000, 2_000])
  assert.deepEqual({ ...one.samples[0], at: undefined }, {
    firstStatus: 429, status: 200, ms: 20, totalMs: 20 + 1_000 + 20 + 2_000 + 20, bytes: 7, encoding: '', retries: 2, at: undefined,
  })

  const refused = clock()
  const sendRefused = async () => { refused.state.t += 5; return { status: 429 } }
  const two = await runCell({ concurrency: 1, send: sendRefused, durationMs: 0, minSamples: 1, maxSamples: 1, warmups: 0, now: refused.now, sleep: refused.sleep })
  assert.equal(two.samples[0].status, 429)
  assert.equal(two.samples[0].retries, 2)
  assert.deepEqual(refused.state.sleeps, [1_000, 2_000], 'two retries and no more')

  const other = clock()
  let sent = 0
  const sendBad = async () => { sent += 1; return { status: 503 } }
  await runCell({ concurrency: 1, send: sendBad, durationMs: 0, minSamples: 1, maxSamples: 1, warmups: 0, now: other.now, sleep: other.sleep })
  assert.equal(sent, 1, 'only a 429 is retried')
})

test('a transport failure is a sample with status ERR, not a thrown cell', async () => {
  const { now, sleep } = clock()
  const cell = await runCell({ concurrency: 2, send: async () => { throw new Error('socket hang up') }, durationMs: 0, minSamples: 4, maxSamples: 4, warmups: 1, now, sleep })
  assert.equal(cell.samples.length, 4)
  assert.ok(cell.samples.every((sample) => sample.status === 'ERR' && sample.firstStatus === 'ERR'))
})

test('a sequence sends every page once, in order, with the same 429 policy', async () => {
  const { state, now, sleep } = clock()
  const seen = []
  let first = true
  const sendPage = async (page) => {
    seen.push(page)
    state.t += 3
    if (page === 2 && first) { first = false; return { status: 429 } }
    return { status: 200, bytes: page }
  }
  const run = await runSequence({ pages: 3, sendPage, now, sleep })
  assert.deepEqual(seen, [1, 2, 2, 3])
  assert.deepEqual(run.samples.map((sample) => sample.status), [200, 200, 200])
  assert.equal(run.samples[1].retries, 1)
  assert.equal(run.stopped, 'complete')
})
