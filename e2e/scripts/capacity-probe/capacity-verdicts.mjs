// Turns the probe's records into verdicts (ok / watch / breaks) against the thresholds of plan 3.8, and collects every
// "breaks" into the findings the report orders under "Where it breaks first". Pure: records in, plain objects out.
//
// A verdict carries its `reasons`: `{ kind, text }`, where `kind` names the failure class so the report can say which
// limit is behind it (a refused whole-workspace read points at the read line, a deadline hit at the 2-second budget).

import {
  containerFlags, memoryLimitBytes, peakHwmKb, telemetryMax,
} from './capacity-data.mjs'
import { classify, worst } from './thresholds.mjs'

export const HEAVY_SCENARIOS = new Set(['B10', 'B11', 'B12', 'B13'])
export const CANVAS_TEMPLATES = new Set(['Q1', 'Q2', 'Q3', 'Q4', 'Q5', 'Q6', 'Q7'])
export const GUARD_TEMPLATE = 'Q19' // the unanchored 1..10-hop pattern is MEANT to hit the budget (plan 3.5)

const SERVER_ERROR = /^(5\d\d|ERR)/

/** Does a status histogram text such as `200x4, 503x1, ERRx2` name a 5xx or a transport error? */
export function hasServerError(statusText) {
  return String(statusText ?? '').split(',').some((part) => SERVER_ERROR.test(part.trim()))
}

export function surfaceOfBackend(id) {
  if (id === 'B0') return 'floor'
  if (HEAVY_SCENARIOS.has(id)) return 'heavy'
  return 'list'
}

const reason = (kind, text) => ({ kind, text })
const pct = (share) => `${(share * 100).toFixed(share > 0 && share < 0.1 ? 1 : 0)}%`
const verdictOf = (verdicts, reasons) => ({ verdict: worst(...verdicts), reasons })

function addIf(verdict, reasons, kind, text, collection) {
  collection.push(verdict)
  if (verdict === 'watch' || verdict === 'breaks') reasons.push({ ...reason(kind, text), verdict })
}

/** One back-end cell: p95 of the first-try successes (or the time to success when no first try succeeded), 429s, failures, 5xx. */
export function judgeBackendCell(cell) {
  if (!cell.summary) return { verdict: 'breaks', reasons: [{ ...reason('cell-failed', `the cell did not run: ${cell.error ?? 'no summary'}`), verdict: 'breaks' }], failed: true }
  const { summary, id } = cell
  const surface = surfaceOfBackend(id)
  if (surface === 'floor') return { verdict: 'ok', reasons: [], floor: true }
  const verdicts = []
  const reasons = []
  const latency = summary.firstTry.p95 ?? summary.afterRetry.timeToSuccessP95
  const metric = surface === 'heavy' ? 'heavy.p95Ms' : 'list.p95Ms'
  addIf(classify(metric, latency), reasons, 'latency', `p95 ${Math.round(latency ?? 0)} ms`, verdicts)
  if (hasServerError(summary.firstTry.statuses) || hasServerError(summary.afterRetry.statuses)) {
    verdicts.push('breaks')
    reasons.push({ ...reason('5xx', `server errors in the answers (${summary.afterRetry.statuses})`), verdict: 'breaks' })
  }
  if (summary.afterRetry.failures > 0) {
    // a refusal is broken whatever its share: one user cannot have the view at all
    if (summary.failureStatuses.includes(400) && surface === 'heavy') {
      verdicts.push('breaks')
      reasons.push({ ...reason('refused', `refused for the user (HTTP 400, ${summary.afterRetry.failures} of ${summary.n})`), verdict: 'breaks' })
    } else {
      addIf(classify('failureShare', summary.afterRetry.failureShare), reasons, 'failures',
        `${summary.afterRetry.failures} of ${summary.n} failed after the retries (${pct(summary.afterRetry.failureShare)})`, verdicts)
    }
  }
  if (surface === 'heavy') addIf(classify('heavy.share429', summary.firstTry.share429), reasons, '429', `first-try 429 ${pct(summary.firstTry.share429)}`, verdicts)
  else if (summary.firstTry.share429 > 0) {
    // lists are not read-ledger-bound by the plan's table, but a 429 on one is the O1 evidence: report it
    reasons.push({ ...reason('429', `first-try 429 ${pct(summary.firstTry.share429)}`), verdict: 'watch' })
    verdicts.push('watch')
  }
  return verdictOf(verdicts, reasons)
}

/** One query cell (`graph`): the plan's query row plus the canvas and guard rules. */
export function judgeQueryCell(cell) {
  const verdicts = []
  const reasons = []
  const after = cell.afterRetries ?? {}
  const keys = Object.keys(after)
  const guard = cell.template === GUARD_TEMPLATE
  if (keys.some((key) => /^HTTP_5|^ERROR$/.test(key))) {
    verdicts.push('breaks')
    reasons.push({ ...reason('5xx', `server errors in the answers (${JSON.stringify(after)})`), verdict: 'breaks' })
  }
  if (after.WORKSPACE_TOO_LARGE) {
    verdicts.push('breaks')
    reasons.push({ ...reason('refused', `refused: WORKSPACE_TOO_LARGE x${after.WORKSPACE_TOO_LARGE}`), verdict: 'breaks' })
  }
  const hits = (after.DEADLINE_EXCEEDED ?? 0) + (after.BINDING_LIMIT ?? 0)
  if (guard) {
    return { verdict: 'guard', reasons: [], guard: true, by: `by design: ${keys.map((key) => `${key} x${after[key]}`).join(', ')}` }
  }
  if (CANVAS_TEMPLATES.has(cell.template) && cell.concurrency === 1 && hits > 0) {
    verdicts.push('breaks')
    const code = after.DEADLINE_EXCEEDED ? 'DEADLINE_EXCEEDED' : 'BINDING_LIMIT'
    reasons.push({ ...reason(code === 'DEADLINE_EXCEEDED' ? 'deadline' : 'binding', `canvas template ends in ${code} at K=1`), verdict: 'breaks' })
  }
  const latency = cell.p95 ?? cell.successP95
  addIf(classify('query.p95Ms', latency), reasons, 'latency', `p95 ${Math.round(latency ?? 0)} ms`, verdicts)
  if (cell.budgetHitRate > 0) {
    addIf(classify('query.budgetHitRate', cell.budgetHitRate), reasons, 'deadline', `deadline hits ${pct(cell.budgetHitRate)}`, verdicts)
  }
  if (cell.firstTry429Share > 0) addIf(classify('heavy.share429', cell.firstTry429Share), reasons, '429', `first-try 429 ${pct(cell.firstTry429Share)}`, verdicts)
  const failedOther = (cell.failureShare ?? 0) - (cell.budgetHitRate ?? 0)
  if (failedOther > 0) addIf(classify('failureShare', failedOther), reasons, 'failures', `failures after the retries ${pct(failedOther)}`, verdicts)
  return verdictOf(verdicts, reasons)
}

/** One check-endpoint cell: the "check endpoints" side of the list row. */
export function judgeCheckCell(cell) {
  const verdicts = []
  const reasons = []
  addIf(classify('list.p95Ms', cell.p95 ?? cell.successP95), reasons, 'latency', `p95 ${Math.round(cell.p95 ?? 0)} ms`, verdicts)
  const after = cell.afterRetries ?? {}
  if (Object.keys(after).some((key) => /^HTTP_5|^ERROR$/.test(key))) {
    verdicts.push('breaks')
    reasons.push({ ...reason('5xx', `server errors in the answers (${JSON.stringify(after)})`), verdict: 'breaks' })
  }
  if ((cell.failureShare ?? 0) > 0) addIf(classify('failureShare', cell.failureShare), reasons, 'failures', `failures ${pct(cell.failureShare)}`, verdicts)
  return verdictOf(verdicts, reasons)
}

/** A write triplet operation (B17) or the whole-cell summary of a mixed window. */
export function judgeWrite(summary) {
  const verdicts = []
  const reasons = []
  addIf(classify('write.p95Ms', summary.firstTry?.p95 ?? summary.afterRetry?.timeToSuccessP95), reasons, 'latency', `p95 ${Math.round(summary.firstTry?.p95 ?? 0)} ms`, verdicts)
  if (hasServerError(summary.afterRetry?.statuses)) {
    verdicts.push('breaks')
    reasons.push({ ...reason('5xx', `server errors (${summary.afterRetry.statuses})`), verdict: 'breaks' })
  }
  if ((summary.afterRetry?.failures ?? 0) > 0) addIf(classify('failureShare', summary.afterRetry.failureShare), reasons, 'failures', `${summary.afterRetry.failures} failed`, verdicts)
  return verdictOf(verdicts, reasons)
}

/** The ingest of one rung's wave. */
export function judgeImport(rung) {
  const wave = rung.import.wave
  if (!wave) return { verdict: 'unknown', reasons: [] }
  const verdicts = []
  const reasons = []
  addIf(classify('import.docsPerSecond', wave.documentsPerSecond), reasons, 'ingest-rate', `${wave.documentsPerSecond} documents/s`, verdicts)
  addIf(classify('import.batchSeconds', wave.batchMax / 1000), reasons, 'ingest-batch', `a batch took ${(wave.batchMax / 1000).toFixed(1)} s`, verdicts)
  if (wave.unexpected > 0) {
    verdicts.push('breaks')
    reasons.push({ ...reason('ingest-rows', `${wave.unexpected} unexpected import rows`), verdict: 'breaks' })
  }
  return verdictOf(verdicts, reasons)
}

const stepsOf = (record) => (record.repetitions ?? []).flatMap((repetition, index) => (repetition.steps ?? []).map((step) => ({ ...step, repetition: index })))

/** The Show-everything step of a graph scenario: the worst of its repetitions (a layout failure or timeout is broken, never a missing number). */
export function judgeShowEverything(record) {
  const steps = stepsOf(record).filter((step) => step.name === 'Show everything')
  if (steps.length === 0) return undefined
  const measured = steps.filter((step) => !step.skipped && !step.error)
  if (measured.length === 0) return { verdict: 'unknown', note: steps[0].skipped ? `skipped (${steps[0].skipped})` : `step failed (${steps[0].error})`, steps }
  const failed = measured.find((step) => step.outcome === 'layout-failed' || step.layoutFailed || step.outcome === 'timeout' || step.timedOut)
  if (failed) {
    const timeout = failed.outcome === 'timeout' || failed.timedOut
    return {
      verdict: 'breaks', failed, steps, timeout,
      note: timeout ? `no canvas within the wait (timeout, ${failed.total ?? '?'} nodes)` : layoutFailureText(failed),
    }
  }
  const slowest = Math.max(...measured.map((step) => step.ms))
  return { verdict: classify('showEverything.ms', slowest), ms: slowest, steps, note: `${Math.round(slowest)} ms, ${measured[0].drawn ?? '?'} of ${measured[0].total ?? '?'} nodes drawn` }
}

/**
 * Text of a `layout-failed` outcome with its message class. The probe records the SPA's Alert (`graphLayout.failedTitle` or `errorTitle`);
 * which of the two messages sits under it is read from how long it took: the worker's own error answers at once, the
 * 30-second deadline answers after the deadline. `errorClass` / `message` (a recorded worker error such as RangeError) win when present.
 */
export function layoutFailureText(step) {
  const recorded = step.errorClass ?? step.message
  const path = step.ms >= 29_000 ? 'layout deadline (30 s) elapsed' : `layout worker error after ${Math.round(step.ms)} ms (not the 30 s deadline)`
  const where = `${step.total ?? '?'} nodes`
  return `layout-failed: ${recorded ? `${recorded}; ` : ''}${path}, ${where}`
}

const median = (record, field) => record.summary?.[field]?.median
const max = (record, field) => record.summary?.[field]?.max

/** A browser scenario: page ready (median of the repetitions), the longest task, the JS heap, and the Show-everything step. */
export function judgeBrowserScenario(record) {
  if (record.status === 'skipped') return { verdict: 'unknown', reasons: [], skipped: record.reason }
  if (record.status === 'failed') {
    const error = (record.repetitions ?? []).find((repetition) => repetition.error)?.error
    return { verdict: 'breaks', reasons: [{ ...reason('browser-failed', `every repetition failed${error ? ` (${error})` : ''}`), verdict: 'breaks' }], failed: true }
  }
  const verdicts = []
  const reasons = []
  addIf(classify('page.readyMs', median(record, 'ready')), reasons, 'page-ready', `ready ${Math.round(median(record, 'ready') ?? 0)} ms`, verdicts)
  addIf(classify('main.longestTaskMs', max(record, 'longest')), reasons, 'main-thread', `longest task ${Math.round(max(record, 'longest') ?? 0)} ms`, verdicts)
  addIf(classify('browser.heapMb', max(record, 'heapMb')), reasons, 'browser-heap', `JS heap ${Math.round(max(record, 'heapMb') ?? 0)} MB`, verdicts)
  const show = judgeShowEverything(record)
  if (show && show.verdict !== 'unknown') {
    verdicts.push(show.verdict)
    if (show.verdict !== 'ok') reasons.push({ ...reason(show.failed ? (show.timeout ? 'timeout' : 'layout') : 'show-everything', `Show everything: ${show.note}`), verdict: show.verdict })
  }
  return { ...verdictOf(verdicts, reasons), show }
}

/** Server-side health of one rung: VmHWM against the container limit, OOM, restarts, GC, the pool, jq quarantine. */
export function judgeServer(rung) {
  const verdicts = []
  const reasons = []
  const hwmKb = peakHwmKb(rung)
  const memoryShare = hwmKb === undefined ? undefined : (hwmKb * 1024) / memoryLimitBytes(rung.run)
  addIf(classify('server.memoryShare', memoryShare), reasons, 'memory', `VmHWM ${(memoryShare * 100).toFixed(0)}% of the limit`, verdicts)
  const flags = containerFlags(rung)
  if (flags.oomKilled || (flags.restartCount ?? 0) > 0) {
    verdicts.push('breaks')
    reasons.push({ ...reason('oom', `${flags.oomKilled ? 'OOM-killed' : 'restarted'} (restart count ${flags.restartCount})`), verdict: 'breaks' })
  }
  if ((flags.memoryErrors ?? 0) > 0 || (flags.logs?.outOfMemory ?? 0) > 0) {
    verdicts.push('breaks')
    reasons.push({ ...reason('oom', `OutOfMemoryError lines in the app log (${flags.memoryErrors ?? flags.logs.outOfMemory})`), verdict: 'breaks' })
  }
  const gc = gcShare(rung)
  addIf(classify('server.gcShare', gc), reasons, 'gc', `GC ${(gc * 100).toFixed(1)}% of the window`, verdicts)
  const pending = telemetryMax(rung, 'poolPending')
  addIf(classify('server.poolPending', pending), reasons, 'pool', `pool.pending peaked at ${pending}`, verdicts)
  addIf(classify('server.acquireTimeouts', flags.logs?.poolAcquireTimeout), reasons, 'pool-timeout', `${flags.logs?.poolAcquireTimeout} pool acquire timeouts`, verdicts)
  addIf(classify('server.jqQuarantined', telemetryMax(rung, 'jqQuarantined')), reasons, 'jq', `${telemetryMax(rung, 'jqQuarantined')} jq expressions quarantined`, verdicts)
  return { ...verdictOf(verdicts, reasons), memoryShare, gcShare: gc }
}

/** GC time as a share of the back-end window, from the telemetry readings of one process (undefined when it restarted inside the window). */
export function gcShare(rung) {
  const readings = [rung.backend.start?.telemetry, ...rung.backend.groups.map((group) => group.telemetry)]
    .filter((reading) => reading && !reading.error && typeof reading.gcTimeMs === 'number' && typeof reading.generatedAt === 'number')
  if (readings.length < 2) return undefined
  const first = readings[0]
  const last = readings.at(-1)
  if (first.processId !== last.processId || last.generatedAt <= first.generatedAt) return undefined
  return (last.gcTimeMs - first.gcTimeMs) / (last.generatedAt - first.generatedAt)
}

// ---- the limit behind a break ----------------------------------------------------------------------------

const LIMITS = {
  refused: 'the per-read line (about 18 MiB at 10,000 entities): an unshared whole-workspace read reserves 3 x W plus 1 KiB a row of the 64 MiB ledger (8 x W for the export and for a query that reads properties) and a single read over its line is a 400 (WORKSPACE_TOO_LARGE)',
  429: 'the read ledger: 64 MiB process-wide, all-or-nothing, no wait queue (unshared whole-workspace reads reserve 3 x W)',
  deadline: 'the 2-second query deadline',
  binding: 'the 100,000-binding query cap',
  layout: 'the SPA layout worker failing on Show everything (the 300-node gate is bypassed deliberately)',
  timeout: 'the SPA layout deadline (30 s)',
  'page-ready': 'the SPA render path at this size (virtual lists start at 300 rows, the graph gate at 300 nodes)',
  'main-thread': 'main-thread work in the SPA (parse, layout hand-off, render)',
  'browser-heap': 'the browser JS heap',
  'show-everything': 'Show everything lays the whole graph out in the worker (30 s deadline)',
  memory: 'the 512 MiB container limit (heap 256 MiB, SerialGC, MALLOC_ARENA_MAX=2)',
  oom: 'the 512 MiB container limit',
  'ingest-rate': 'import cost per document grows with N (the planner and write path re-read what already exists)',
  'ingest-batch': 'one import batch (200 documents) holds the entity write lock',
  'ingest-rows': 'a cap refusal or an unexpected import row (2,000 per blueprint, 10,000 total)',
  latency: 'per-request cost at this size (list and GET read every row of the target blueprints; whole-workspace reads decode the whole workspace)',
  'cell-failed': 'the probe cell itself failed before it produced numbers',
  '5xx': 'a server error: see the app log counts of the rung (statement timeout, response deadline, pool acquire timeout)',
  failures: 'requests still failing after the SPA retry policy (two retries after 1 s and 2 s)',
  'pool-timeout': 'the R2DBC pool (20 connections, 10 s acquire)',
  'browser-failed': 'the browser scenario itself (see its first error)',
}

export const limitBehind = (kind) => LIMITS[kind] ?? 'not attributed'

// ---- findings --------------------------------------------------------------------------------------------

export const SURFACE_ORDER = ['Server', 'Ingest', 'Back end', 'Query language', 'Front end']

function finding(run, rung, surface, subject, verdict, symptom, kind, extra = {}) {
  return {
    run: run.name, profile: run.manifest?.profile ?? 'unknown', rung: rung.rung, n: rung.n, surface, subject, verdict, symptom, kind, limit: limitBehind(kind), ...extra,
  }
}

/** Every "breaks" of a run, deduplicated to the worst cell of each scenario and rung. */
export function collectFindings(run) {
  const found = []
  for (const rung of run.rungList) {
    const server = judgeServer(rung)
    for (const item of server.reasons.filter((entry) => entry.verdict === 'breaks')) found.push(finding(run, rung, 'Server', 'app container', 'breaks', item.text, item.kind))
    const importVerdict = judgeImport(rung)
    for (const item of importVerdict.reasons.filter((entry) => entry.verdict === 'breaks')) found.push(finding(run, rung, 'Ingest', 'wave import', 'breaks', item.text, item.kind))

    const perScenario = new Map()
    for (const cell of rung.backend.cells) {
      const judged = judgeBackendCell(cell)
      if (judged.verdict !== 'breaks') continue
      const key = `${cell.id}/${cell.variant}`
      const text = judged.reasons.filter((entry) => entry.verdict === 'breaks').map((entry) => entry.text).join('; ')
      const kind = judged.reasons.find((entry) => entry.verdict === 'breaks')?.kind
      const current = perScenario.get(key)
      if (!current || cell.k < current.cell.k) perScenario.set(key, { cell, text, kind })
    }
    for (const { cell, text, kind } of perScenario.values()) {
      found.push(finding(run, rung, 'Back end', `${cell.id} ${cell.variant}`, 'breaks', `K=${cell.k}: ${text}`, kind, { k: cell.k }))
    }
    for (const triplet of rung.writes.triplets) {
      const judged = judgeWrite(triplet.summary)
      if (judged.verdict === 'breaks') found.push(finding(run, rung, 'Back end', `B17 ${triplet.operation}`, 'breaks', `K=${triplet.k}: ${judged.reasons.map((entry) => entry.text).join('; ')}`, judged.reasons[0]?.kind ?? 'latency', { k: triplet.k }))
    }

    const perTemplate = new Map()
    for (const cell of rung.query.cells) {
      const judged = judgeQueryCell(cell)
      if (judged.verdict !== 'breaks') continue
      const current = perTemplate.get(cell.template)
      if (!current || cell.concurrency < current.cell.concurrency) {
        perTemplate.set(cell.template, { cell, text: judged.reasons.filter((entry) => entry.verdict === 'breaks').map((entry) => entry.text).join('; '), kind: judged.reasons.find((entry) => entry.verdict === 'breaks')?.kind })
      }
    }
    for (const { cell, text, kind } of perTemplate.values()) {
      found.push(finding(run, rung, 'Query language', `${cell.template} ${cell.name ?? ''}`.trim(), 'breaks', `K=${cell.concurrency}: ${text}`, kind, { k: cell.concurrency }))
    }

    for (const record of rung.browser.scenarios) {
      const judged = judgeBrowserScenario(record)
      if (judged.verdict !== 'breaks') continue
      for (const item of judged.reasons.filter((entry) => entry.verdict === 'breaks')) found.push(finding(run, rung, 'Front end', `${record.id} ${record.title}`, 'breaks', item.text, item.kind))
    }
  }
  return found
}

/** Findings of several runs ordered "first to break": smallest rung first, then surface, then subject. */
export function orderFindings(findings) {
  const surface = (item) => SURFACE_ORDER.indexOf(item.surface)
  return [...findings].sort((a, b) => a.rung - b.rung || surface(a) - surface(b) || a.subject.localeCompare(b.subject) || a.run.localeCompare(b.run))
}
