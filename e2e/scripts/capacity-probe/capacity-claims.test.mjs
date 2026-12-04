import assert from 'node:assert/strict'
import test from 'node:test'
import { runFromRecords } from './capacity-data.mjs'
import { bestSeries, candidates, growth, predictions } from './capacity-claims.mjs'

const MIB = 1048576
const summary = (over = {}) => ({
  concurrency: 1, n: 100,
  firstTry: { statuses: '200x100', ok: 100, share429: 0, p50: 10, p95: 20, ...over.firstTry },
  afterRetry: { statuses: '200x100', failures: 0, failureShare: 0, retried: 0, timeToSuccessP95: 20, ...over.afterRetry },
  requestsPerSecond: 10, bytes: 1000, maxBytes: 1000, encoding: 'gzip', failureStatuses: [], ...over.rest,
})
const cell = (rung, id, variant, k, over) => ({ type: 'backend-cell', rung, id, variant, k, summary: summary(over) })
const snapshot = (rung, n, w = 1000 * n, hwmKb = 200 * 1024) => ({
  type: 'snapshot', rung, when: 'before-phases', database: { activeEntities: n, workspaceBytes: w, syncBaselineBytes: 0, sizes: { entities: 1e6, entity_events: 1e5, database: 2e7 } }, process: { hwmKb },
})
const wave = (rung, documents, seconds) => ({ type: 'import-wave', rung, documents, seconds, documentsPerSecond: documents / seconds, batchP50: 100, batchMax: 500, unexpected: 0, deliberate: {} })
const run = (name, events, manifest = {}) => runFromRecords({ name, manifest: { profile: 'typical', conformance: false, sources: 'mixed', memoryLimitBytes: 512 * MIB, ...manifest }, events })
const get = (list, id) => list.find((entry) => entry.id === id)
const ctxOf = (...runs) => ({ runs })

test('the catalogue is complete: P1-P8 and O1-O19, each with a verdict, evidence and (for an open one) a next step', () => {
  const ctx = ctxOf(run('empty', []))
  const p = predictions(ctx)
  const o = candidates(ctx)
  assert.deepEqual(p.map((entry) => entry.id), ['P1', 'P2', 'P3', 'P4', 'P5', 'P6', 'P7', 'P8'])
  assert.deepEqual(o.map((entry) => entry.id), Array.from({ length: 19 }, (_, index) => `O${index + 1}`))
  for (const entry of p) {
    assert.equal(entry.verdict, 'not measured', `${entry.id} on an empty run`)
    assert.ok(entry.evidence.every((line) => typeof line === 'string' && line.length > 0))
  }
  for (const entry of o) {
    assert.equal(entry.verdict, 'inconclusive', `${entry.id} on an empty run`)
    assert.ok(entry.next.length > 0, `${entry.id} names what to run`)
  }
})

test('growth and bestSeries read the widest run, and an exponent needs more than one entity count', () => {
  const small = run('small', [snapshot(1000, 1000), cell(1000, 'B1', 'service', 1, { firstTry: { p95: 10 } })])
  const wide = run('wide', [
    snapshot(1000, 1000), cell(1000, 'B1', 'service', 1, { firstTry: { p95: 10 } }),
    snapshot(10000, 10000), cell(10000, 'B1', 'service', 1, { firstTry: { p95: 100 } }),
  ])
  const series = bestSeries(ctxOf(small, wide), (rung) => rung.backend.cells[0]?.summary.firstTry.p95)
  assert.equal(series.run, 'wide')
  const g = growth(series)
  assert.equal(g.ratio, 10)
  assert.equal(g.nRatio, 10)
  assert.equal(g.exponent, 1)
  assert.equal(bestSeries(ctxOf(small), (rung) => rung.backend.cells[0]?.summary.firstTry.p95), undefined)
})

test('P1 compares the predicted number of admitted reads with the first-try 429s', () => {
  const w = 2 * MIB // floor(21.3 MiB / 2 MiB) = 10 reads admitted
  const refused = run('a', [snapshot(5000, 5000, w), cell(5000, 'B10', 'whole', 20, { firstTry: { share429: 0.4 } })])
  assert.equal(get(predictions(ctxOf(refused)), 'P1').verdict, 'held')
  const wrong = run('b', [snapshot(5000, 5000, w), cell(5000, 'B10', 'whole', 20, { firstTry: { share429: 0 } })])
  assert.equal(get(predictions(ctxOf(wrong)), 'P1').verdict, 'corrected')
})

test('P2 is a workspace up to the write cap read by one user: an answered read holds, a refused one corrects, no graph cell is not measured', () => {
  const refusedCell = cell(7500, 'B10', 'whole', 1, { firstTry: { ok: 0, p95: undefined }, afterRetry: { statuses: '400x9', failures: 9, failureShare: 1 }, rest: { failureStatuses: [400] } })
  assert.equal(get(predictions(ctxOf(run('a', [snapshot(7500, 7500, 9 * MIB), cell(7500, 'B10', 'whole', 1)]))), 'P2').verdict, 'held')
  assert.equal(get(predictions(ctxOf(run('b', [snapshot(7500, 7500, 9 * MIB), refusedCell]))), 'P2').verdict, 'corrected')
  const none = get(predictions(ctxOf(run('c', [snapshot(1000, 1000, 0.5 * MIB)]))), 'P2')
  assert.equal(none.verdict, 'not measured')
  assert.match(none.evidence[0], /no rung has a B10 \(entity graph\) cell at K=1/)
})

test('P3 (list cost grows with N) and P4 (import cost per document grows about linearly) need a wide enough span', () => {
  const grows = run('grows', [
    snapshot(1000, 1000), cell(1000, 'B1', 'service', 1, { firstTry: { p95: 20 } }),
    snapshot(10000, 10000), cell(10000, 'B1', 'service', 1, { firstTry: { p95: 90 } }),
    wave(1000, 1000, 5), wave(10000, 9000, 600),
  ])
  const flat = run('flat', [
    snapshot(1000, 1000), cell(1000, 'B1', 'service', 1, { firstTry: { p95: 20 } }),
    snapshot(10000, 10000), cell(10000, 'B1', 'service', 1, { firstTry: { p95: 21 } }),
    wave(1000, 1000, 5), wave(10000, 9000, 40),
  ])
  assert.equal(get(predictions(ctxOf(grows)), 'P3').verdict, 'held')
  assert.equal(get(predictions(ctxOf(flat)), 'P3').verdict, 'corrected')
  assert.equal(get(predictions(ctxOf(grows)), 'P4').verdict, 'held')
  assert.equal(get(predictions(ctxOf(flat)), 'P4').verdict, 'corrected')
  const narrow = run('narrow', [snapshot(1000, 1000), cell(1000, 'B1', 'service', 1), snapshot(2000, 2000), cell(2000, 'B1', 'service', 1), wave(1000, 1000, 5), wave(2000, 1000, 9)])
  assert.equal(get(predictions(ctxOf(narrow)), 'P3').verdict, 'not measured')
  assert.equal(get(predictions(ctxOf(narrow)), 'P4').verdict, 'not measured')
})

test('P7 and O6 compare a conformance-on run with a conformance-off run of the same rung and profile', () => {
  const off = run('off', [snapshot(5000, 5000), wave(5000, 5000, 50)], { conformance: false })
  const slow = run('on', [snapshot(5000, 5000), wave(5000, 5000, 80)], { conformance: true })
  assert.equal(get(predictions(ctxOf(off, slow)), 'P7').verdict, 'held')
  assert.equal(get(candidates(ctxOf(off, slow)), 'O6').verdict, 'confirmed')
  const same = run('on2', [snapshot(5000, 5000), wave(5000, 5000, 51)], { conformance: true })
  assert.equal(get(predictions(ctxOf(off, same)), 'P7').verdict, 'corrected')
  assert.equal(get(candidates(ctxOf(off, same)), 'O6').verdict, 'dismissed')
  assert.equal(get(predictions(ctxOf(off)), 'P7').verdict, 'not measured')
})

test('P8 reads the scope health of the pack at each rung against the 5,000 line', () => {
  const reconcile = (rung, health) => ({ type: 'conformance-reconcile', rung, seconds: 1, rules: 24, health, records: 100 })
  const good = run('c', [snapshot(5000, 5000), reconcile(5000, { healthy: 24 }), snapshot(7500, 7500), reconcile(7500, { healthy: 23, SCOPE_TOO_LARGE: 1 })], { conformance: true })
  assert.equal(get(predictions(ctxOf(good)), 'P8').verdict, 'held')
  const early = run('d', [snapshot(1000, 1000), reconcile(1000, { healthy: 23, SCOPE_TOO_LARGE: 1 })], { conformance: true })
  assert.equal(get(predictions(ctxOf(early)), 'P8').verdict, 'corrected')
  const short = run('e', [snapshot(1000, 1000), reconcile(1000, { healthy: 24 })], { conformance: true })
  assert.equal(get(predictions(ctxOf(short)), 'P8').verdict, 'not measured')
})

test('O1 confirms on a 3x growth or any 429, dismisses on a flat wide span and stays inconclusive on one rung', () => {
  const build = (top, extra = []) => run('r', [
    snapshot(1000, 1000), cell(1000, 'B1', 'service', 1, { firstTry: { p95: 30 } }),
    snapshot(10000, 10000), cell(10000, 'B1', 'service', 1, { firstTry: { p95: top } }), ...extra,
  ])
  assert.equal(get(candidates(ctxOf(build(100))), 'O1').verdict, 'confirmed')
  assert.equal(get(candidates(ctxOf(build(36))), 'O1').verdict, 'dismissed')
  assert.equal(get(candidates(ctxOf(build(36, [cell(10000, 'B8', 'median-service', 5, { firstTry: { share429: 0.1 } })]))), 'O1').verdict, 'confirmed')
  assert.equal(get(candidates(ctxOf(run('one', [snapshot(1000, 1000), cell(1000, 'B1', 'service', 1)]))), 'O1').verdict, 'inconclusive')
})

test('O9 is confirmed by a layout failure at or below 5,000 entities and says so with the rung', () => {
  const failed = run('r', [
    snapshot(1000, 1000),
    {
      type: 'browser-scenario', rung: 1000, id: 'F4', title: 'graph', status: 'measured', summary: { ready: { median: 500 } },
      repetitions: [{ steps: [{ name: 'Show everything', ms: 470, outcome: 'layout-failed', layoutFailed: true, total: 992 }], marker: 'drawn', extra: { drawn: 78 } }],
    },
  ])
  const o9 = get(candidates(ctxOf(failed)), 'O9')
  assert.equal(o9.verdict, 'confirmed')
  assert.match(o9.evidence.join(' '), /rung 1,000 \(N=1,000\): breaks: layout-failed/)
  assert.match(o9.next, /layout worker/)
})

test('O12 confirms a mismatch, dismisses only when a hub above 1,000 matched, and is inconclusive when no hub could show the cap', () => {
  const answer = (over) => ({ type: 'known-answer', rung: 10000, check: 'aggregation', blueprint: 'system', identifier: 'big', property: 'service_count', ...over })
  const build = (...answers) => run('r', [snapshot(10000, 10000), ...answers])
  assert.equal(get(candidates(ctxOf(build(answer({ expected: 1500, actual: 1000, match: false, cappedAtFanOut: true })))), 'O12').verdict, 'confirmed')
  assert.equal(get(candidates(ctxOf(build(answer({ expected: 1500, actual: 1500, match: true, cappedAtFanOut: false })))), 'O12').verdict, 'dismissed')
  assert.equal(get(candidates(ctxOf(build(answer({ expected: 40, actual: 40, match: true })))), 'O12').verdict, 'inconclusive')
})

test('O15 confirms at 90% of the limit or an OOM kill; a safe margin only counts from 7,500 entities up', () => {
  const build = (n, hwmMb, extra = []) => run('r', [snapshot(n, n, 1000 * n, hwmMb * 1024), ...extra])
  assert.equal(get(candidates(ctxOf(build(10000, 470))), 'O15').verdict, 'confirmed')
  assert.equal(get(candidates(ctxOf(build(10000, 300))), 'O15').verdict, 'dismissed')
  assert.equal(get(candidates(ctxOf(build(1000, 300))), 'O15').verdict, 'inconclusive')
  assert.equal(get(candidates(ctxOf(build(1000, 200, [{ type: 'snapshot', rung: 1000, when: 'after-phases', process: { hwmKb: 1 }, restartCount: 1, oomKilled: true }]))), 'O15').verdict, 'confirmed')
})

test('O3 and O18 need a pair of runs differing in exactly that setting, at 5,000 entities or more', () => {
  const sourced = (name, sources, p95) => run(name, [snapshot(10000, 10000), cell(10000, 'B10', 'whole', 1, { firstTry: { p95 } })], { sources })
  assert.equal(get(candidates(ctxOf(sourced('none', 'none', 400), sourced('all', 'all', 520))), 'O3').verdict, 'confirmed')
  assert.equal(get(candidates(ctxOf(sourced('none', 'none', 400), sourced('all', 'all', 410))), 'O3').verdict, 'dismissed')
  assert.equal(get(candidates(ctxOf(sourced('mixed', 'mixed', 400))), 'O3').verdict, 'inconclusive')
  const fillers = (name, count, p95) => run(name, [snapshot(5000, 5000), cell(5000, 'B1', 'service', 1, { firstTry: { p95 } })], { fillerBlueprints: count })
  assert.equal(get(candidates(ctxOf(fillers('few', 0, 20), fillers('many', 185, 30))), 'O18').verdict, 'confirmed')
})

test('candidates that a small run cannot settle stay inconclusive instead of being dismissed', () => {
  const small = run('s', [
    snapshot(300, 300), cell(300, 'B1', 'workload', 1), cell(300, 'B4', 'workload-by-squad', 1),
    { type: 'writes-triplet', rung: 300, id: 'B17', operation: 'create', k: 5, summary: summary() },
    { type: 'backend-scenario', rung: 300, id: 'B1', variant: 'service', connections: { samples: 4, peakTotal: 5, shareAtPoolMax: 0 } },
  ])
  const found = candidates(ctxOf(small))
  for (const id of ['O13', 'O16', 'O17', 'O19']) {
    assert.equal(get(found, id).verdict, 'inconclusive', id)
    assert.match(get(found, id).evidence.join(' '), /5,000 entities up/)
  }
})

test('O7, O16 and O19 fire on a real bound only: a lone quarantine, one noisy rung or a grown pool is dismissed', () => {
  const group = (rung, telemetry) => ({ type: 'backend-group', rung, telemetry })
  const triplet = (rung, p95) => ({ type: 'writes-triplet', rung, id: 'B17', operation: 'update', k: 5, summary: summary({ firstTry: { p95 } }) })
  const grown = { type: 'backend-scenario', rung: 5000, id: 'B1', variant: 'service', connections: { samples: 10, peakTotal: 20, shareAtPoolMax: 1 } }
  const quiet = run('quiet', [
    snapshot(5000, 5000), group(5000, { jqQuarantined: 1, jqQueued: 0, poolPending: 0 }), triplet(5000, 900), grown,
    snapshot(7500, 7500), triplet(7500, 1200),
    snapshot(10000, 10000), triplet(10000, 150),
  ])
  for (const id of ['O7', 'O16', 'O19']) assert.equal(get(candidates(ctxOf(quiet)), id).verdict, 'dismissed', id)
  assert.match(get(candidates(ctxOf(quiet)), 'O16').evidence.join(' '), /only rung 7,500 fired/)

  const bound = run('bound', [
    snapshot(5000, 5000), group(5000, { jqQuarantined: 0, jqQueued: 3, poolPending: 2 }), triplet(5000, 900), grown,
    snapshot(10000, 10000), triplet(10000, 1500),
  ])
  for (const id of ['O7', 'O16', 'O19']) assert.equal(get(candidates(ctxOf(bound)), id).verdict, 'confirmed', id)
})
