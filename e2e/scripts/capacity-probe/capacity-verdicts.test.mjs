import assert from 'node:assert/strict'
import test from 'node:test'
import { runFromRecords } from './capacity-data.mjs'
import {
  collectFindings, hasServerError, judgeBackendCell, judgeBrowserScenario, judgeCheckCell, judgeImport, judgeQueryCell, judgeServer,
  judgeShowEverything, judgeWrite, layoutFailureText, orderFindings,
} from './capacity-verdicts.mjs'

const cellSummary = (over = {}) => ({
  concurrency: 1,
  n: 100,
  firstTry: { statuses: '200x100', ok: 100, share429: 0, p50: 10, p95: 20, ...over.firstTry },
  afterRetry: { statuses: '200x100', failures: 0, failureShare: 0, retried: 0, timeToSuccessP95: 20, ...over.afterRetry },
  requestsPerSecond: 10, bytes: 1000, maxBytes: 1000, encoding: 'gzip', failureStatuses: [], ...over.rest,
})
const backendCell = (id, k, over, variant = 'v') => ({ type: 'backend-cell', rung: 1000, id, variant, k, summary: cellSummary(over) })

test('a list cell is judged on the first-try p95 against the list row of the plan', () => {
  assert.equal(judgeBackendCell(backendCell('B1', 1, { firstTry: { p95: 250 } })).verdict, 'ok')
  assert.equal(judgeBackendCell(backendCell('B1', 1, { firstTry: { p95: 450 } })).verdict, 'watch')
  const slow = judgeBackendCell(backendCell('B1', 1, { firstTry: { p95: 1500 } }))
  assert.equal(slow.verdict, 'breaks')
  assert.equal(slow.reasons[0].kind, 'latency')
})

test('a whole-workspace read uses the heavy row, and its 429 share the 20% band', () => {
  assert.equal(judgeBackendCell(backendCell('B10', 5, { firstTry: { p95: 450 } })).verdict, 'ok')
  assert.equal(judgeBackendCell(backendCell('B10', 5, { firstTry: { p95: 1500 } })).verdict, 'watch')
  assert.equal(judgeBackendCell(backendCell('B12', 5, { firstTry: { share429: 0.12 } })).verdict, 'watch')
  const over = judgeBackendCell(backendCell('B10', 20, { firstTry: { share429: 0.35, ok: 65 }, afterRetry: { failures: 1, failureShare: 0.01, statuses: '200x99, 429x1' } }))
  assert.equal(over.verdict, 'breaks')
  assert.ok(over.reasons.some((entry) => entry.kind === '429'))
})

test('a refused whole-workspace read is broken even when nothing else is slow, and names the read line', () => {
  const judged = judgeBackendCell(backendCell('B10', 1, {
    firstTry: { statuses: '400x12', ok: 0, p50: undefined, p95: undefined },
    afterRetry: { statuses: '400x12', failures: 12, failureShare: 1, timeToSuccessP95: undefined },
    rest: { failureStatuses: [400], n: 12 },
  }))
  assert.equal(judged.verdict, 'breaks')
  assert.equal(judged.reasons.find((entry) => entry.kind === 'refused').verdict, 'breaks')
  const found = collectFindings(runFromRecords({ name: 'r', events: [{ ...backendCell('B10', 1, { firstTry: { ok: 0, p95: undefined }, afterRetry: { statuses: '400x12', failures: 12, failureShare: 1 }, rest: { failureStatuses: [400], n: 12 } }), variant: 'whole', name: 'entity graph' }] }))
  assert.equal(found[0].kind, 'refused')
  assert.match(found[0].limit, /per-read line \(about 18 MiB/)
})

test('server errors anywhere in the answers break the cell; a transport error counts as one', () => {
  assert.equal(hasServerError('200x4, 503x1'), true)
  assert.equal(hasServerError('200x4, ERRx1'), true)
  assert.equal(hasServerError('200x4, 429x1, 400x2'), false)
  assert.equal(judgeBackendCell(backendCell('B1', 5, { afterRetry: { statuses: '200x99, 502x1', failures: 1, failureShare: 0.01 } })).verdict, 'breaks')
})

test('the harness floor is informational and a cell that never ran is a break, not a blank', () => {
  assert.equal(judgeBackendCell(backendCell('B0', 1)).floor, true)
  const dead = judgeBackendCell({ id: 'B10', variant: 'whole', k: 20, error: 'fetch failed' })
  assert.equal(dead.verdict, 'breaks')
  assert.match(dead.reasons[0].text, /fetch failed/)
})

const queryCell = (over) => ({
  type: 'query-cell', rung: 1000, kind: 'graph', template: 'Q1', group: 'canvas', concurrency: 1, samples: 40, p50: 100, p95: 200, firstTry: { OK: 40 }, afterRetries: { OK: 40 },
  firstTry429Share: 0, failureShare: 0, budgetHitRate: 0, nearBudgetShare: 0, ...over,
})

test('a canvas template that hits the deadline or the binding cap at K=1 is broken; a rare hit elsewhere is a watch', () => {
  const canvas = judgeQueryCell(queryCell({ afterRetries: { OK: 38, DEADLINE_EXCEEDED: 2 }, budgetHitRate: 0.05, failureShare: 0.05 }))
  assert.equal(canvas.verdict, 'breaks')
  assert.ok(canvas.reasons.some((entry) => entry.kind === 'deadline'))
  assert.equal(judgeQueryCell(queryCell({ template: 'Q1', concurrency: 5, afterRetries: { OK: 39, BINDING_LIMIT: 1 }, budgetHitRate: 0, failureShare: 0.025 })).verdict, 'breaks', 'a failure share above 1% breaks anyway')
  const rare = judgeQueryCell(queryCell({ template: 'Q13', group: 'predicate', afterRetries: { OK: 199, DEADLINE_EXCEEDED: 1 }, budgetHitRate: 0.005, failureShare: 0.005 }))
  assert.equal(rare.verdict, 'watch')
  assert.equal(judgeQueryCell(queryCell({ afterRetries: { WORKSPACE_TOO_LARGE: 40 }, failureShare: 1 })).verdict, 'breaks')
  assert.equal(judgeQueryCell(queryCell({ p95: 800 })).verdict, 'watch')
  assert.equal(judgeQueryCell(queryCell({ p95: 2500 })).verdict, 'breaks')
})

test('Q19 is a guard-rail probe: it is expected to hit the budget and is never a break', () => {
  const judged = judgeQueryCell(queryCell({ template: 'Q19', group: 'guard', afterRetries: { DEADLINE_EXCEEDED: 6 }, budgetHitRate: 1, failureShare: 1, p95: undefined }))
  assert.equal(judged.verdict, 'guard')
  assert.match(judged.by, /DEADLINE_EXCEEDED/)
  assert.equal(collectFindings(runFromRecords({ name: 'r', events: [queryCell({ template: 'Q19', group: 'guard', afterRetries: { DEADLINE_EXCEEDED: 6 }, failureShare: 1 })] })).length, 0)
})

test('check endpoints and writes use the list and write rows', () => {
  assert.equal(judgeCheckCell({ p95: 4, failureShare: 0, afterRetries: { OK: 10 } }).verdict, 'ok')
  assert.equal(judgeCheckCell({ p95: 1500, failureShare: 0, afterRetries: { OK: 10 } }).verdict, 'breaks')
  assert.equal(judgeWrite(cellSummary({ firstTry: { p95: 250 } })).verdict, 'ok')
  assert.equal(judgeWrite(cellSummary({ firstTry: { p95: 900 } })).verdict, 'watch')
  assert.equal(judgeWrite(cellSummary({ firstTry: { p95: 1100 } })).verdict, 'breaks')
})

test('the ingest verdict reads the rate, the slowest batch and any unexpected row', () => {
  const rung = (wave) => runFromRecords({ name: 'r', events: [{ type: 'import-wave', rung: 1000, ...wave }] }).rungList[0]
  const base = { documents: 996, seconds: 10, documentsPerSecond: 99, batchP50: 500, batchMax: 2000, unexpected: 0, deliberate: {} }
  assert.equal(judgeImport(rung(base)).verdict, 'ok')
  assert.equal(judgeImport(rung({ ...base, documentsPerSecond: 12 })).verdict, 'watch')
  assert.equal(judgeImport(rung({ ...base, documentsPerSecond: 3 })).verdict, 'breaks')
  assert.equal(judgeImport(rung({ ...base, batchMax: 61_000 })).verdict, 'breaks')
  assert.equal(judgeImport(rung({ ...base, unexpected: 2 })).verdict, 'breaks')
  assert.equal(judgeImport(runFromRecords({ name: 'r', events: [{ type: 'rung-total', rung: 1000, expected: 1, actual: 1 }] }).rungList[0]).verdict, 'unknown')
})

const f4 = (steps, fields = {}) => ({
  type: 'browser-scenario', rung: 1000, id: 'F4', title: 'Entity graph (no filter)', status: 'measured',
  summary: { ready: { first: 560, median: 560, max: 560 }, longest: { first: 0, median: 0, max: 0 }, heapMb: { first: 19, median: 19, max: 19 }, ...fields },
  repetitions: [{ throttle: 1, steps, marker: 'drawn', extra: { drawn: 78 } }],
})

test('a layout-failed Show everything is a "breaks" cell carrying its failure class, never a missing number', () => {
  const record = f4([{ name: 'Show everything', ms: 471.9, outcome: 'layout-failed', drawn: 0, total: 992, layoutFailed: true, timedOut: false }])
  const judged = judgeBrowserScenario(record)
  assert.equal(judged.verdict, 'breaks')
  assert.equal(judged.reasons[0].kind, 'layout')
  assert.match(judged.reasons[0].text, /layout-failed: layout worker error after 472 ms \(not the 30 s deadline\), 992 nodes/)
  const show = judgeShowEverything(record)
  assert.equal(show.verdict, 'breaks')
  assert.equal(layoutFailureText({ ms: 30_100, total: 5000 }), 'layout-failed: layout deadline (30 s) elapsed, 5000 nodes')
  assert.match(layoutFailureText({ ms: 100, total: 9, errorClass: 'RangeError' }), /layout-failed: RangeError; layout worker error/)
  const found = collectFindings(runFromRecords({ name: 'r', events: [record] }))
  assert.equal(found.length, 1)
  assert.equal(found[0].surface, 'Front end')
})

test('Show everything is judged on its time when it drew, a timeout breaks, a missing gate is not a number', () => {
  assert.equal(judgeShowEverything(f4([{ name: 'Show everything', ms: 3000, outcome: 'drawn', drawn: 300, total: 300 }])).verdict, 'ok')
  assert.equal(judgeShowEverything(f4([{ name: 'Show everything', ms: 9000, outcome: 'drawn', drawn: 300, total: 300 }])).verdict, 'watch')
  assert.equal(judgeShowEverything(f4([{ name: 'Show everything', ms: 20_000, outcome: 'drawn', drawn: 300, total: 300 }])).verdict, 'breaks')
  const timeout = judgeShowEverything(f4([{ name: 'Show everything', ms: 60_000, outcome: 'timeout', timedOut: true, total: 3000 }]))
  assert.equal(timeout.verdict, 'breaks')
  assert.match(timeout.note, /timeout/)
  assert.equal(judgeShowEverything(f4([{ name: 'Show everything', skipped: 'no large-graph gate' }])).verdict, 'unknown')
  assert.equal(judgeShowEverything(f4([])), undefined)
})

test('browser scenarios are judged on ready, longest task and heap; failed and skipped are reported as such', () => {
  assert.equal(judgeBrowserScenario(f4([])).verdict, 'ok')
  assert.equal(judgeBrowserScenario(f4([], { ready: { median: 2000 } })).verdict, 'watch')
  assert.equal(judgeBrowserScenario(f4([], { longest: { max: 1200 } })).verdict, 'breaks')
  assert.equal(judgeBrowserScenario(f4([], { heapMb: { max: 420 } })).verdict, 'breaks')
  assert.equal(judgeBrowserScenario({ status: 'skipped', reason: 'anchor not found: hub' }).skipped, 'anchor not found: hub')
  const failed = judgeBrowserScenario({ status: 'failed', repetitions: [{ error: 'sign-in failed' }] })
  assert.equal(failed.verdict, 'breaks')
  assert.match(failed.reasons[0].text, /sign-in failed/)
})

const serverRung = (over = {}) => runFromRecords({
  name: 'r',
  manifest: { memoryLimitBytes: 512 * 1048576 },
  events: [
    { type: 'snapshot', rung: 1000, when: 'before-phases', process: { hwmKb: over.hwmKb ?? 200 * 1024 }, database: { activeEntities: 10, workspaceBytes: 1 } },
    { type: 'snapshot', rung: 1000, when: 'after-phases', process: { hwmKb: over.hwmKb ?? 200 * 1024 }, restartCount: over.restarts ?? 0, oomKilled: over.oom ?? false, memoryErrors: over.memoryErrors ?? 0 },
    ...(over.events ?? []),
  ],
}).rungList[0]

test('server memory: 80% is a watch, 90% breaks; an OOM kill, a restart or an OutOfMemoryError break regardless', () => {
  assert.equal(judgeServer(serverRung()).verdict, 'ok')
  assert.equal(judgeServer(serverRung({ hwmKb: 420 * 1024 })).verdict, 'watch')
  assert.equal(judgeServer(serverRung({ hwmKb: 470 * 1024 })).verdict, 'breaks')
  assert.equal(judgeServer(serverRung({ oom: true, restarts: 1 })).reasons[0].kind, 'oom')
  assert.equal(judgeServer(serverRung({ restarts: 2 })).verdict, 'breaks')
  assert.equal(judgeServer(serverRung({ memoryErrors: 3 })).verdict, 'breaks')
})

test('findings are ordered by rung, then surface, then name, one per scenario at its lowest breaking K', () => {
  const slow = { firstTry: { p95: 5000 } }
  const events = [
    { ...backendCell('B10', 5, slow, 'whole'), rung: 5000 },
    { ...backendCell('B10', 1, slow, 'whole'), rung: 5000 },
    { ...backendCell('B12', 1, slow, 'whole'), rung: 1000 },
    queryCell({ rung: 1000, p95: 9000 }),
    f4([{ name: 'Show everything', ms: 400, outcome: 'layout-failed', layoutFailed: true, total: 10 }]),
  ]
  const ordered = orderFindings(collectFindings(runFromRecords({ name: 'r', manifest: { profile: 'typical' }, events })))
  assert.deepEqual(ordered.map((item) => `${item.rung} ${item.surface} ${item.subject.split(' ')[0]}`), ['1000 Back end B12', '1000 Query language Q1', '1000 Front end F4', '5000 Back end B10'])
  assert.equal(ordered.at(-1).k, 1)
  assert.equal(ordered[0].profile, 'typical')
})
