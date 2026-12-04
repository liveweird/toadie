import assert from 'node:assert/strict'
import test from 'node:test'
import {
  classify, isWorse, THRESHOLDS, VERDICTS, worst,
} from './thresholds.mjs'

test('lower-is-better metrics include their bounds and break above the watch bound', () => {
  assert.equal(classify('list.p95Ms', 300), 'ok')
  assert.equal(classify('list.p95Ms', 300.1), 'watch')
  assert.equal(classify('list.p95Ms', 1000), 'watch')
  assert.equal(classify('list.p95Ms', 1000.1), 'breaks')
  assert.equal(classify('heavy.p95Ms', 500), 'ok')
  assert.equal(classify('heavy.p95Ms', 2001), 'breaks')
  assert.equal(classify('query.p95Ms', 2000), 'watch')
  assert.equal(classify('write.p95Ms', 1001), 'breaks')
  assert.equal(classify('page.readyMs', 4000), 'watch')
  assert.equal(classify('showEverything.ms', 15000), 'watch')
  assert.equal(classify('showEverything.ms', 15001), 'breaks')
  assert.equal(classify('main.longestTaskMs', 200), 'ok')
  assert.equal(classify('browser.heapMb', 400), 'watch')
  assert.equal(classify('browser.heapMb', 401), 'breaks')
})

test('the import rate reads the other way round: 20 a second or more is ok, under 5 breaks', () => {
  assert.equal(classify('import.docsPerSecond', 142), 'ok')
  assert.equal(classify('import.docsPerSecond', 20), 'ok')
  assert.equal(classify('import.docsPerSecond', 19.9), 'watch')
  assert.equal(classify('import.docsPerSecond', 5), 'watch')
  assert.equal(classify('import.docsPerSecond', 4.9), 'breaks')
  assert.equal(classify('import.batchSeconds', 60), 'ok')
  assert.equal(classify('import.batchSeconds', 61), 'breaks')
})

test('server memory and GC use strict bounds: 80% and 5% are already a watch, 90% and 10% are not', () => {
  assert.equal(classify('server.memoryShare', 0.79), 'ok')
  assert.equal(classify('server.memoryShare', 0.8), 'watch')
  assert.equal(classify('server.memoryShare', 0.899), 'watch')
  assert.equal(classify('server.memoryShare', 0.9), 'breaks')
  assert.equal(classify('server.gcShare', 0.049), 'ok')
  assert.equal(classify('server.gcShare', 0.05), 'watch')
  assert.equal(classify('server.gcShare', 0.1), 'watch')
  assert.equal(classify('server.gcShare', 0.101), 'breaks')
})

test('shares: any failure is a watch up to 1%, a canvas deadline hit is broken, a rare deadline hit is a watch', () => {
  assert.equal(classify('failureShare', 0), 'ok')
  assert.equal(classify('failureShare', 0.004), 'watch')
  assert.equal(classify('failureShare', 0.01), 'watch')
  assert.equal(classify('failureShare', 0.011), 'breaks')
  assert.equal(classify('heavy.share429', 0), 'ok')
  assert.equal(classify('heavy.share429', 0.2), 'watch')
  assert.equal(classify('heavy.share429', 0.21), 'breaks')
  assert.equal(classify('query.budgetHitRate', 0), 'ok')
  assert.equal(classify('query.budgetHitRate', 0.009), 'watch')
  assert.equal(classify('query.budgetHitRate', 0.01), 'breaks')
  assert.equal(classify('query.canvasBudgetHit', 0), 'ok')
  assert.equal(classify('query.canvasBudgetHit', 0.01), 'breaks')
})

test('counts: pool pending and quarantine are a watch, an acquire timeout breaks', () => {
  assert.equal(classify('server.poolPending', 0), 'ok')
  assert.equal(classify('server.poolPending', 3), 'watch')
  assert.equal(classify('server.jqQuarantined', 1), 'watch')
  assert.equal(classify('server.acquireTimeouts', 0), 'ok')
  assert.equal(classify('server.acquireTimeouts', 1), 'breaks')
})

test('a missing value is unknown, never ok, and a misspelled metric is an error', () => {
  for (const value of [undefined, null, Number.NaN, 'fast']) assert.equal(classify('list.p95Ms', value), 'unknown')
  assert.throws(() => classify('list.p99Ms', 1), /unknown threshold metric/)
})

test('every metric carries both bounds, a surface and a direction', () => {
  for (const [name, rule] of Object.entries(THRESHOLDS)) {
    assert.ok(rule.surface && rule.unit, name)
    assert.ok(['lower', 'higher'].includes(rule.direction), name)
    assert.equal(typeof rule.ok, 'number', name)
    assert.equal(typeof rule.watch, 'number', name)
    // the watch bound is never on the good side of the ok bound
    assert.ok(rule.direction === 'lower' ? rule.watch >= rule.ok : rule.watch <= rule.ok, name)
  }
  assert.deepEqual(VERDICTS, ['ok', 'watch', 'breaks'])
})

test('worst picks the worst measured verdict and ranks unknown below everything measured', () => {
  assert.equal(worst('ok', 'watch', 'ok'), 'watch')
  assert.equal(worst('ok', 'breaks', 'watch'), 'breaks')
  assert.equal(worst('unknown', 'ok'), 'ok')
  assert.equal(worst('unknown', 'unknown'), 'unknown')
  assert.equal(worst(), 'unknown')
  assert.equal(worst(['ok', 'watch']), 'watch')
  assert.equal(isWorse('breaks', 'watch'), true)
  assert.equal(isWorse('ok', 'ok'), false)
})
