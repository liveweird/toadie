import assert from 'node:assert/strict'
import test from 'node:test'
import {
  classifyRenderer, describeScenario, INIT_SCRIPT, isEntityListRequest, median, quietAfter, selectScenarios, settleTime, summarizeRepetitions,
  summarizeRequests, summarizeTasks,
} from './browser.mjs'
import { SCENARIOS } from './browser-scenarios.mjs'

test('median of an odd, even and empty list ignores non-numbers', () => {
  assert.equal(median([3, 1, 2]), 2)
  assert.equal(median([4, 1, 3, 2]), 2.5)
  assert.equal(median([undefined, 5, Number.NaN]), 5)
  assert.equal(median([]), undefined)
})

test('long-task statistics count only tasks that start inside the window', () => {
  const tasks = [{ start: 100, duration: 60 }, { start: 400, duration: 200 }, { start: 2000, duration: 90 }]
  assert.deepEqual(summarizeTasks(tasks, 0, 1000), { count: 2, longest: 200, blocking: 10 + 150, busy: 260 })
  assert.deepEqual(summarizeTasks(tasks), { count: 3, longest: 200, blocking: 10 + 150 + 40, busy: 350 })
  assert.deepEqual(summarizeTasks([]), { count: 0, longest: 0, blocking: 0, busy: 0 })
})

test('settle time follows the chain of long tasks that begin within the gap and stops at the first quiet half second', () => {
  assert.equal(settleTime([], 800), 800)
  // A task that ended before ready is irrelevant; a chain of three each within 500 ms of the previous end moves the cursor.
  const chain = [{ start: 100, duration: 100 }, { start: 850, duration: 100 }, { start: 1300, duration: 100 }, { start: 1500, duration: 100 }]
  assert.equal(settleTime(chain, 800), 1600)
  // A task starting 500 ms or more after the cursor is a later event, not part of settling.
  assert.equal(settleTime([{ start: 1300, duration: 100 }], 800), 800)
  assert.equal(settleTime([{ start: 1299, duration: 100 }], 800), 1399)
  // A task that started before ready and ends after it extends it.
  assert.equal(settleTime([{ start: 700, duration: 300 }], 800), 1000)
})

test('pickers are ready when the chain of list requests after the form rendered has ended; an unfinished request never settles', () => {
  const lists = [{ start: 300, end: 900 }, { start: 950, end: 1400 }, { start: 3000, end: 3200 }]
  assert.equal(quietAfter(lists, 500), 1400)
  assert.equal(quietAfter([], 500), 500)
  assert.equal(quietAfter([{ start: 600, end: undefined }], 500), Number.POSITIVE_INFINITY)
  assert.equal(quietAfter([{ start: 100, end: 200 }], 500), 500)
})

test('request totals add wire and decoded bytes, pick the largest response and tally statuses', () => {
  const summary = summarizeRequests([
    { path: '/api/v1/entities', status: 200, wire: 1000, decoded: 8000 },
    { path: '/api/v1/entities/graph', status: 200, wire: 5000, decoded: 90000 },
    { path: '/api/v1/entities/graph', status: 429, wire: 100, decoded: 100 },
    { path: '/api/v1/x', status: undefined },
  ])
  assert.equal(summary.count, 4)
  assert.equal(summary.wireBytes, 6100)
  assert.equal(summary.decodedBytes, 98100)
  assert.deepEqual(summary.statuses, { 200: 2, 429: 1, failed: 1 })
  assert.deepEqual(summary.largest, { path: '/api/v1/entities/graph', status: 200, wire: 5000, decoded: 90000 })
  assert.equal(summarizeRequests([]).largest, undefined)
})

test('only GET /api/v1/entities is an entity list request', () => {
  assert.equal(isEntityListRequest({ method: 'GET', path: '/api/v1/entities' }), true)
  assert.equal(isEntityListRequest({ method: 'GET', path: '/api/v1/entities/graph' }), false)
  assert.equal(isEntityListRequest({ method: 'POST', path: '/api/v1/entities' }), false)
})

test('the renderer string decides whether a GPU was used', () => {
  assert.equal(classifyRenderer('ANGLE (Apple, ANGLE Metal Renderer: Apple M5 Max, Unspecified Version)').gpu, true)
  assert.equal(classifyRenderer('ANGLE (Google, Vulkan 1.3.0 (SwiftShader Device (Subzero)), SwiftShader driver)').gpu, false)
  assert.equal(classifyRenderer('llvmpipe (LLVM 15.0.7, 256 bits)').gpu, false)
  assert.equal(classifyRenderer('none').gpu, false)
  assert.equal(classifyRenderer(undefined).gpu, false)
})

test('repetitions aggregate to first, median and worst, and failed ones are counted apart', () => {
  const rep = (ready, extra = {}) => ({ ready, quiet: ready + 10, load: { longest: ready / 10, blocking: 5 }, heapMb: 20, dom: 1000, requests: { count: 4, wireBytes: 2048 }, ...extra })
  const summary = summarizeRepetitions([rep(900), rep(700), { error: 'boom' }, rep(800)])
  assert.equal(summary.repetitions, 4)
  assert.equal(summary.failed, 1)
  assert.deepEqual(summary.fields.ready, { first: 900, median: 800, max: 900 })
  assert.deepEqual(summary.fields.wireKb, { first: 2, median: 2, max: 2 })
  const allFailed = summarizeRepetitions([{ error: 'x' }, { error: 'y' }])
  assert.equal(allFailed.failed, 2)
  assert.deepEqual(allFailed.fields, {})
})

test('the scenario registry has each scenario once, with a URL and a ready marker', () => {
  assert.deepEqual(SCENARIOS.map((scenario) => scenario.id), ['F1', 'F2', 'F3', 'F4', 'F5', 'F6', 'F7', 'F8', 'F9', 'F10', 'F11', 'F12', 'F13', 'F14'])
  for (const scenario of SCENARIOS) {
    assert.equal(typeof scenario.url, 'function', scenario.id)
    assert.equal(typeof scenario.ready, 'function', scenario.id)
    assert.ok(Array.isArray(scenario.actions), scenario.id)
    for (const action of scenario.actions) assert.equal(typeof action.run, 'function', `${scenario.id} ${action.name}`)
  }
})

test('scenario selection: --quick keeps the core ones, conformance and filler scenarios need their switches', () => {
  const ids = (options) => selectScenarios(SCENARIOS, options).map((scenario) => scenario.id).join(',')
  assert.equal(ids({ quick: true }), 'F1,F2,F3,F4,F6,F7')
  assert.equal(ids({}), 'F1,F2,F3,F4,F5,F6,F7,F8,F11,F12')
  assert.equal(ids({ conformance: true }), 'F1,F2,F3,F4,F5,F6,F7,F8,F9,F11,F12')
  assert.equal(ids({ fillers: true, conformance: true }), 'F1,F2,F3,F4,F5,F6,F7,F8,F9,F10,F11,F12')
  assert.equal(ids({ quick: true, conformance: true, fillers: true }), 'F1,F2,F3,F4,F6,F7')
})

test('explicit scenario selection runs the requested scenarios and validates their prerequisites', () => {
  assert.deepEqual(selectScenarios(SCENARIOS, { quick: true, ids: ['F7', 'F3'] }).map(({ id }) => id), ['F3', 'F7'])
  assert.throws(() => selectScenarios(SCENARIOS, { ids: ['F99'] }), /Unknown browser scenario F99/)
  assert.throws(() => selectScenarios(SCENARIOS, { ids: ['F9'] }), /F9 requires --conformance on/)
  assert.throws(() => selectScenarios(SCENARIOS, { ids: ['F10'] }), /F10 requires --filler-blueprints/)
})

test('experimental scenarios run only when explicitly selected', () => {
  const scenarios = [{ id: 'F1', core: true }, { id: 'F2', core: true, optIn: true }]
  assert.deepEqual(selectScenarios(scenarios), [scenarios[0]])
  assert.deepEqual(selectScenarios(scenarios, { quick: true }), [scenarios[0]])
  assert.deepEqual(selectScenarios(scenarios, { ids: ['F2'] }), [scenarios[1]])
})

test('the init script is valid JavaScript that registers the long-task collector', () => {
  assert.doesNotThrow(() => new Function(INIT_SCRIPT))
  assert.match(INIT_SCRIPT, /longtask/)
  assert.match(INIT_SCRIPT, /__capLong/)
})

test('a scenario line names ready, quiet, longest task, blocking, heap, DOM and requests; a failure says so', () => {
  const rep = { ready: 900, quiet: 1000, load: { longest: 120, blocking: 70 }, heapMb: 33.4, dom: 5200, requests: { count: 12, wireBytes: 20480 } }
  const line = describeScenario({ id: 'F1', title: 'Entities list' }, summarizeRepetitions([rep, rep]))
  assert.match(line, /F1 Entities list: ready 900 ms \(cold 900 ms, worst 900 ms\), quiet 1000 ms, longest task 120 ms, blocking 70 ms, heap 33 MB, DOM 5200, 12 requests \/ 20 KiB wire/)
  assert.match(describeScenario({ id: 'F4', title: 'Graph' }, summarizeRepetitions([{ error: 'timed out' }])), /F4 Graph: FAILED \(timed out\)/)
})
