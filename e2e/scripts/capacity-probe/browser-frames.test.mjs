import assert from 'node:assert/strict'
import { describe, it } from 'node:test'
import { DEPLOYMENT_FRAME_SCENARIO, FRAME_SCENARIO, fullCanvasOutcome, verifiedWorker } from './browser-frames.mjs'

describe('entity graph hierarchy-frame capacity scenario', () => {
  it('gives both hierarchy shapes independent opt-in measurements', () => {
    assert.equal(FRAME_SCENARIO.id, 'F13')
    assert.equal(FRAME_SCENARIO.optIn, true)
    assert.equal(DEPLOYMENT_FRAME_SCENARIO.id, 'F14')
    assert.equal(DEPLOYMENT_FRAME_SCENARIO.optIn, true)
    assert.deepEqual(FRAME_SCENARIO.actions.map(({ name }) => name), [
      'measure deep composition frames',
    ])
    assert.deepEqual(DEPLOYMENT_FRAME_SCENARIO.actions.map(({ name }) => name), [
      'measure wide deployment frames',
    ])
  })

  it('installs the experimental asset route before navigation', () => {
    assert.equal(typeof FRAME_SCENARIO.setup, 'function')
    assert.equal(typeof FRAME_SCENARIO.ready, 'function')
    assert.equal(FRAME_SCENARIO.url(), '/entity-graph')
  })

  it('distinguishes a shipped under-gate canvas from an explicitly admitted large canvas', () => {
    assert.equal(fullCanvasOutcome(300), 'under-gate')
    assert.equal(fullCanvasOutcome(301), 'already-full')
  })

  it('accepts only a complete finite worker measurement', () => {
    const worker = { nodes: 10_000, ms: 123.5, roundTripMs: 141.2, outcome: 'complete' }
    assert.equal(verifiedWorker(worker), worker)
    assert.throws(() => verifiedWorker({ ...worker, ms: undefined }), /invalid layout worker result/)
    assert.throws(() => verifiedWorker({ ...worker, outcome: 'failed' }), /invalid layout worker result/)
    assert.throws(() => verifiedWorker(undefined), /no matching layout worker result/)
  })
})
