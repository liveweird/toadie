// The plan's predictions (P1-P8, plan 1.4) and optimisation candidates (O1-O19, plan 7) as functions of the loaded runs.
// Each returns `{ id, title, verdict, evidence, next }`. A prediction is `held` or `corrected`, an honest `not measured` when
// the runs did not reach the rung it speaks about; a candidate is `confirmed` (its decision rule fired), `dismissed` (the
// rule was tested over a range wide enough to see it and did not fire) or `inconclusive` (the runs cannot say, and the
// evidence names the run that could). The decision rules are the plan's, quoted in each evidence line where a number is used.

import {
  backendCell, backendCells, browserScenario, containerFlags, databaseBytes, entitiesTableBytes, eventsBytes, knownAnswer,
  LEDGER_BYTES, MAX_ENTITIES_TOTAL, memoryLimitBytes, msPerDocument, peakHwmKb, queryCell, READ_LINE_BYTES, telemetryMax,
  waveMidpoint, waveMsPerDocument, workspaceBytes,
} from './capacity-data.mjs'
import { classify } from './thresholds.mjs'
import { judgeBackendCell, judgeShowEverything } from './capacity-verdicts.mjs'

const MIB = 1048576
const round = (value, digits = 1) => (typeof value === 'number' ? Number(value.toFixed(digits)) : value)
const NM = 'not measured'
const mib = (bytes) => (bytes === undefined ? NM : `${(bytes / MIB).toFixed(2)} MiB`)
const num = (value) => (value === undefined ? NM : value.toLocaleString('en-US'))
const ms = (value) => (value === undefined ? NM : `${value >= 100 ? Math.round(value) : round(value)} ms`)
const times = (value) => (value === undefined ? NM : `${round(value, 2)}x`)
const share = (value) => (value === undefined ? NM : `${round(value * 100)}%`)

// ---- shared helpers ------------------------------------------------------------------------------------

const measuredRungs = (run) => run.rungList.filter((rung) => rung.measured && rung.n !== undefined)
const allRungs = (ctx) => ctx.runs.flatMap(measuredRungs)

/**
 * One run's series of `{ rung, n, value }` for the rungs where `pick(rung)` is a number, for the run with the widest span of
 * entity counts (at least `minPoints` points). Undefined when no run has such a series.
 */
export function bestSeries(ctx, pick, minPoints = 2) {
  let best
  for (const run of ctx.runs) {
    const points = measuredRungs(run).map((rung) => ({ rung: rung.rung, n: rung.n, value: pick(rung), run: run.name })).filter((point) => typeof point.value === 'number')
    if (points.length < minPoints) continue
    const span = points.at(-1).n / Math.max(1, points[0].n)
    if (!best || span > best.span) best = { run: run.name, points, span }
  }
  return best
}

/** First to last growth of a series: the value ratio, the entity-count ratio and the power-law exponent between them. */
export function growth(series) {
  const first = series.points[0]
  const last = series.points.at(-1)
  const ratio = first.value > 0 ? last.value / first.value : undefined
  const nRatio = first.n > 0 ? last.n / first.n : undefined
  const exponent = ratio && nRatio && nRatio > 1 && ratio > 0 ? Math.log(ratio) / Math.log(nRatio) : undefined
  return { first, last, ratio, nRatio, exponent }
}

const p95 = (cell) => cell?.summary?.firstTry?.p95
const cellP95 = (id, variant, k) => (rung) => p95(backendCell(rung, id, variant, k))

/** Has any measured rung at least `n` entities? A candidate is only dismissed once the runs got to the sizes where its rule bites. */
const reached = (ctx, n = 5000) => Math.max(0, ...allRungs(ctx).map((rung) => rung.n)) >= n
const stopsAt = (ctx) => `the measured rungs stop at N=${num(Math.max(0, ...allRungs(ctx).map((rung) => rung.n)))}; this rule is settled from 5,000 entities up`

const result = (id, title, verdict, evidence, next = '') => ({ id, title, verdict, evidence: Array.isArray(evidence) ? evidence : [evidence], next })

/** Two runs at the same rung that differ in one manifest property: `[a, b, rung]` or undefined. */
function runPair(ctx, differ) {
  for (const a of ctx.runs) {
    for (const b of ctx.runs) {
      if (a === b || !a.manifest || !b.manifest) continue
      if (a.manifest.profile !== b.manifest.profile) continue
      if (!differ(a, b)) continue
      const common = measuredRungs(a).filter((rung) => b.rungs.get(rung.rung)?.measured).map((rung) => rung.rung)
      if (common.length > 0) return { a, b, rung: Math.max(...common) }
    }
  }
  return undefined
}

// ---- predictions ---------------------------------------------------------------------------------------

function p1(ctx) {
  const lines = []
  let corrected = false
  for (const rung of allRungs(ctx)) {
    const w = workspaceBytes(rung)
    const k20 = backendCell(rung, 'B10', 'whole', 20)
    const k5 = backendCell(rung, 'B10', 'whole', 5)
    if (!w || !(k20?.summary || k5?.summary)) continue
    const admitted = Math.floor(READ_LINE_BYTES / w)
    const peak = telemetryMax(rung, 'ledgerPeakBytes')
    const observed = [[20, k20], [5, k5]].filter(([, cell]) => cell?.summary).map(([k, cell]) => {
      const expected429 = k > admitted
      const seen = cell.summary.firstTry.share429 > 0
      if (expected429 !== seen) corrected = true
      return `K=${k} first-try 429 ${share(cell.summary.firstTry.share429)} (${expected429 ? 'predicted' : 'not predicted'})`
    })
    lines.push(`${rung.run.name} rung ${num(rung.rung)}: W ${mib(w)}, ${admitted} reads admitted at once; ${observed.join('; ')}; ledger peak ${peak === undefined ? NM : `${round(peak / (8 * w))} x 8W`} of ${mib(LEDGER_BYTES)}`)
  }
  if (lines.length === 0) return result('P1', 'A whole-workspace read reserves 8 x W: floor(8 MiB / W) of them fit, the rest get an immediate 429', 'not measured', 'no rung has a B10 (entity graph) cell at K=5 or K=20: run the backend phase')
  return result('P1', 'A whole-workspace read reserves 8 x W: floor(8 MiB / W) of them fit, the rest get an immediate 429', corrected ? 'corrected' : 'held', lines)
}

function p2(ctx) {
  const lines = []
  let verdict
  const rungs = allRungs(ctx)
  for (const rung of rungs) {
    const w = workspaceBytes(rung)
    if (!w || w <= READ_LINE_BYTES) continue
    const k1 = backendCell(rung, 'B10', 'whole', 1)
    if (!k1?.summary) continue
    const refused = k1.summary.failureStatuses.includes(400) || k1.summary.firstTry.ok === 0
    lines.push(`${rung.run.name} rung ${num(rung.rung)}: W ${mib(w)} is above the 8 MiB line; the graph read for one user ${refused ? `was refused (${k1.summary.afterRetry.statuses})` : 'was answered'}`)
    if (verdict !== 'corrected') verdict = refused ? 'held' : 'corrected'
  }
  if (verdict) return result('P2', 'Above W = 8 MiB one whole-workspace read is refused for a single user while writes are still accepted up to 16 MiB', verdict, lines)
  const largest = rungs.map((rung) => workspaceBytes(rung)).filter(Boolean)
  return result('P2', 'Above W = 8 MiB one whole-workspace read is refused for a single user while writes are still accepted up to 16 MiB', 'not measured',
    largest.length === 0 ? 'no workspace size was recorded' : `no rung reached the line: the largest W is ${mib(Math.max(...largest))} (${share(Math.max(...largest) / READ_LINE_BYTES)} of 8 MiB); the count cap binds first at this payload profile (rich payloads reach it, 7,600 entities predicted)`)
}

function p3(ctx) {
  const series = bestSeries(ctx, cellP95('B1', 'service', 1))
  const title = 'A paged list and a single GET load every row of the target blueprints, so their cost grows with N at a constant page size'
  if (!series) return result('P3', title, 'not measured', 'needs the backend phase at two or more rungs (B1 service at K=1)')
  const g = growth(series)
  if (!g.nRatio || g.nRatio < 3) return result('P3', title, 'not measured', `the rungs span only ${times(g.nRatio)} in N (${num(g.first.n)} to ${num(g.last.n)}): too short to see a slope`)
  return result('P3', title, g.ratio >= 1.5 ? 'held' : 'corrected',
    `${series.run}: B1 service K=1 p95 ${ms(g.first.value)} at N=${num(g.first.n)} to ${ms(g.last.value)} at N=${num(g.last.n)} (${times(g.ratio)} for ${times(g.nRatio)} the entities, page size constant at 20 rows); held when the growth is 1.5x or more`)
}

function p4(ctx) {
  const title = 'Import cost per document grows about linearly with N, so a full load is quadratic'
  let best
  for (const run of ctx.runs) {
    const rungs = measuredRungs(run)
    const points = rungs.map((rung, index) => ({ rung: rung.rung, n: waveMidpoint(rungs, index), value: waveMsPerDocument(rung) })).filter((point) => point.n > 0 && typeof point.value === 'number')
    if (points.length >= 2 && (!best || points.at(-1).n / points[0].n > best.span)) best = { run: run.name, points, span: points.at(-1).n / points[0].n }
  }
  if (!best) return result('P4', title, 'not measured', 'needs the import of two or more rungs (every run has it; a one-rung run has no slope)')
  const g = growth(best)
  if (g.exponent === undefined) return result('P4', title, 'not measured', 'the per-document cost could not be fitted')
  if (g.nRatio < 5) return result('P4', title, 'not measured', `${best.run}: the waves span only ${times(g.nRatio)} in N (about ${num(Math.round(g.first.n))} to ${num(Math.round(g.last.n))}; the first wave also carries the JIT warm-up): a slope needs 5x`)
  const held = g.exponent >= 0.5 && g.exponent <= 1.5
  return result('P4', title, held ? 'held' : 'corrected',
    `${best.run}: ${round(g.first.value)} ms per document in the wave around N=${num(Math.round(g.first.n))} to ${round(g.last.value)} ms around N=${num(Math.round(g.last.n))}: cost ~ N^${round(g.exponent, 2)} (linear is 1; held for 0.5 to 1.5)`)
}

function p5(ctx) {
  const title = 'Opening the entity editor for a service at 10,000 entities fires about 50 list requests (eager relation pickers)'
  const lines = []
  let top
  for (const rung of allRungs(ctx)) {
    const record = browserScenario(rung, 'F3')
    const count = record?.repetitions?.[0]?.extra?.listRequests?.count
    if (typeof count !== 'number') continue
    lines.push(`${rung.run.name} rung ${num(rung.rung)} (N=${num(rung.n)}): ${count} list requests, ${num(Math.round((record.repetitions[0].extra.listRequests.decodedBytes ?? 0) / 1024))} KiB decoded`)
    if (!top || rung.n > top.n) top = { n: rung.n, count }
  }
  if (!top) return result('P5', title, 'not measured', 'no F3 (entity editor) record: run the browser phase')
  if (top.n < 7500) return result('P5', title, 'not measured', [...lines, `the largest rung measured is N=${num(top.n)}; the prediction speaks about 10,000 (about 50 requests) and needs a rung of 7,500 or more`])
  return result('P5', title, top.count >= 40 ? 'held' : 'corrected', [...lines, `at the largest rung (N=${num(top.n)}) the editor sent ${top.count} requests; held for 40 or more`])
}

function p6(ctx) {
  const title = 'The folded Entity graph is not small: the flat _user blueprint (no hierarchy relation) makes about 720 users top-level at 10,000 entities'
  const lines = []
  let verdict
  for (const rung of allRungs(ctx)) {
    const record = browserScenario(rung, 'F4')
    const repetition = record?.repetitions?.find((candidate) => !candidate.error)
    if (!repetition) continue
    const users = rung.plan?.counts?._user
    const gate = repetition.marker === 'gate'
    const drawn = repetition.extra?.drawn
    if (!gate && typeof drawn !== 'number') continue
    if (!gate && rung.n <= 300) {
      lines.push(`${rung.run.name} rung ${num(rung.rung)} (N=${num(rung.n)}): under the 300-node gate every node is drawn (${drawn}), so nothing is folded and the prediction cannot show`)
      continue
    }
    const held = gate || (users !== undefined && drawn >= 0.8 * users)
    lines.push(`${rung.run.name} rung ${num(rung.rung)} (N=${num(rung.n)}): the graph opened ${gate ? 'on the Large-graph gate (more than 300 top-level nodes)' : `with ${drawn} top-level nodes`}; ${users ?? '?'} _user entities exist${gate || !rung.n ? '' : `, so about ${num(Math.round(drawn / rung.n * MAX_ENTITIES_TOTAL))} top-level nodes at 10,000 at this ratio`}`)
    if (verdict !== 'corrected') verdict = held ? 'held' : 'corrected'
  }
  if (!verdict) return result('P6', title, 'not measured', [...lines, 'no F4 (entity graph) record of a rung above the 300-node gate: run the browser phase at a rung of 1,000 or more'])
  return result('P6', title, verdict, [...lines, 'held when the canvas opens on the gate or with at least 80% as many top-level nodes as there are users'])
}

function p7(ctx) {
  const title = 'With ACTIVE rules every committed entity write wakes a full reconcile, so an import triggers a whole-workspace read every few seconds'
  const pair = runPair(ctx, (a, b) => b.manifest.conformance === true && a.manifest.conformance === false)
  if (!pair) return result('P7', title, 'not measured', 'needs one run with --conformance on and one with it off at the same rung and profile (R3 against R1)')
  const off = pair.a.rungs.get(pair.rung)
  const on = pair.b.rungs.get(pair.rung)
  const offCost = waveMsPerDocument(off)
  const onCost = waveMsPerDocument(on)
  if (offCost === undefined || onCost === undefined) return result('P7', title, 'not measured', 'the import wave of the pair is missing')
  const ratio = onCost / offCost
  // a pair too small to show the cost cannot correct the prediction: only a pair from 5,000 entities up says "not slower"
  const verdict = ratio >= 1.2 ? 'held' : (pair.rung >= 5000 ? 'corrected' : 'not measured')
  return result('P7', title, verdict, [
    `rung ${num(pair.rung)}: import ${round(offCost)} ms per document with conformance off (${pair.a.name}) against ${round(onCost)} ms with it on (${pair.b.name}) = ${times(ratio)}; held for 1.2x or more`,
    `ledger peak ${mib(telemetryMax(off, 'ledgerPeakBytes'))} off against ${mib(telemetryMax(on, 'ledgerPeakBytes'))} on`,
    ...(verdict === 'not measured' ? [`the pair is at rung ${num(pair.rung)}: the import is not slower, but the reconcile cost is settled from 5,000 entities up`] : []),
  ])
}

function p8(ctx) {
  const title = 'The 5,000 scope cap cannot bind for a single-blueprint scope (2,000 per blueprint); it binds only for multi-blueprint scopes above 5,000 entities'
  const lines = []
  let wrong = false
  let above = false
  for (const rung of allRungs(ctx)) {
    const health = rung.conformance.reconcile?.health
    if (!health) continue
    const tooLarge = health.SCOPE_TOO_LARGE ?? 0
    lines.push(`${rung.run.name} rung ${num(rung.rung)} (N=${num(rung.n)}): SCOPE_TOO_LARGE on ${tooLarge} rule(s) (health ${JSON.stringify(health)})`)
    if (rung.n <= 5000 && tooLarge > 0) wrong = true
    if (rung.n > 5000) {
      above = true
      if (tooLarge === 0) wrong = true
    }
  }
  if (lines.length === 0) return result('P8', title, 'not measured', 'no conformance run (--conformance on): the scope health of the pack was never read')
  if (wrong) return result('P8', title, 'corrected', lines)
  if (!above) return result('P8', title, 'not measured', [...lines, 'no rung above 5,000 entities: the crossing the prediction names was not reached (below it no scope was too large, as predicted)'])
  return result('P8', title, 'held', lines)
}

export function predictions(ctx) {
  return [p1, p2, p3, p4, p5, p6, p7, p8].map((evaluate) => evaluate(ctx))
}

// ---- optimisation candidates ---------------------------------------------------------------------------

/** `confirmed` when `fired`; `dismissed` when the rule was testable (`testable`) and did not fire; else `inconclusive`. */
function decide(id, title, {
  fired, testable, evidence, why, next,
}) {
  // the confirmed candidates' next step comes from NEXT below; `next` here is what an inconclusive one needs run
  if (fired) return result(id, title, 'confirmed', evidence)
  if (testable) return result(id, title, 'dismissed', evidence, 'none: the rule did not fire')
  return result(id, title, 'inconclusive', [...evidence, why], next)
}

function o1(ctx) {
  const title = 'List and single-GET cost grows with the target blueprints\' rows, not with the page'
  const evidence = []
  let fired = false
  let testable = false
  for (const run of ctx.runs) {
    const ids = new Set(run.rungList.flatMap((rung) => [...backendCells(rung, 'B1'), ...backendCells(rung, 'B8')].map((cell) => `${cell.id}/${cell.variant}`)))
    for (const key of ids) {
      const [id, variant] = key.split('/')
      const series = bestSeries({ runs: [run] }, cellP95(id, variant, 1))
      if (!series) continue
      const g = growth(series)
      if (g.nRatio >= 5) testable = true
      if (g.ratio >= 3) fired = true
      if (g.ratio >= 3 || evidence.length < 4) evidence.push(`${run.name} ${id} ${variant} K=1 p95 ${ms(g.first.value)} (N=${num(g.first.n)}) to ${ms(g.last.value)} (N=${num(g.last.n)}) = ${times(g.ratio)}`)
    }
    for (const rung of run.rungList) {
      for (const cell of [...backendCells(rung, 'B1'), ...backendCells(rung, 'B8')]) {
        if (cell.summary?.firstTry.share429 > 0) {
          fired = true
          evidence.push(`${run.name} rung ${num(rung.rung)} ${cell.id} ${cell.variant} K=${cell.k}: first-try 429 ${share(cell.summary.firstTry.share429)}`)
        }
      }
    }
  }
  if (evidence.length === 0) evidence.push('no B1 / B8 cell was measured')
  return decide('O1', title, {
    fired, testable, evidence: [...evidence, 'rule: p95 at the top rung is 3x the bottom rung at a constant page size, or any 429 on B1 / B8'],
    why: 'the rungs span less than 5x in N (needs 1,000 to 5,000 or more) and no 429 was seen', next: 'run R1 (rungs 1,000 to 10,000, backend phase)',
  })
}

function o2(ctx) {
  const title = 'The entity editor loads every relation target\'s whole pool eagerly'
  const lines = []
  let fired = false
  let testable = false
  for (const rung of allRungs(ctx)) {
    const repetition = browserScenario(rung, 'F3')?.repetitions?.find((candidate) => !candidate.error)
    const count = repetition?.extra?.listRequests?.count
    if (typeof count !== 'number') continue
    const pickers = repetition.extra.pickersReadyAt
    lines.push(`${rung.run.name} rung ${num(rung.rung)} (N=${num(rung.n)}): ${count} list requests, pickers ready at ${ms(pickers)}`)
    if (rung.n >= 5000) {
      testable = true
      if (count >= 30 || pickers > 2000) fired = true
    }
  }
  if (lines.length === 0) lines.push('no F3 record: run the browser phase')
  return decide('O2', title, {
    fired, testable, evidence: [...lines, 'rule at 5,000 entities or above: 30 or more list requests, or pickers ready after 2 s'],
    why: 'no rung of 5,000 entities or more has an F3 record', next: 'run the browser phase at a rung of 5,000 or more (R1)',
  })
}

function sourcePair(ctx) {
  return runPair(ctx, (a, b) => a.manifest.sources === 'none' && b.manifest.sources === 'all')
}

function o3(ctx) {
  const title = 'Workspace reads fetch the sync baseline they never use'
  const pair = sourcePair(ctx)
  if (!pair) {
    return result('O3', title, 'inconclusive', ['rule: 15% or more difference in latency or peak memory between sources `all` and `none`', 'needs two runs at the same rung and profile, one with --sources none and one with --sources all (R4)'], 'run R4 (10,000 rung, sources none then all; list, GET, graph, Errors)')
  }
  const none = pair.a.rungs.get(pair.rung)
  const all = pair.b.rungs.get(pair.rung)
  const lines = []
  let fired = false
  for (const [id, variant] of [['B1', 'service'], ['B8', 'median-service'], ['B10', 'whole'], ['B12', 'whole']]) {
    const a = p95(backendCell(none, id, variant, 1))
    const b = p95(backendCell(all, id, variant, 1))
    if (a === undefined || b === undefined) continue
    lines.push(`${id} ${variant} K=1 p95 ${ms(a)} (none) against ${ms(b)} (all) = ${times(b / a)}`)
    if (b / a >= 1.15) fired = true
  }
  const hwmNone = peakHwmKb(none)
  const hwmAll = peakHwmKb(all)
  if (hwmNone && hwmAll) {
    lines.push(`peak VmHWM ${num(Math.round(hwmNone / 1024))} MiB (none) against ${num(Math.round(hwmAll / 1024))} MiB (all) = ${times(hwmAll / hwmNone)}`)
    if (hwmAll / hwmNone >= 1.15) fired = true
  }
  return decide('O3', title, { fired, testable: lines.length > 0 && pair.rung >= 5000, evidence: [`rung ${num(pair.rung)}: ${pair.a.name} (none) against ${pair.b.name} (all)`, ...lines], why: lines.length === 0 ? 'the pair has no comparable cells' : 'the pair is at a rung under 5,000 entities, where the baseline bytes are too few to show', next: 'run R4 (10,000 rung) with the backend phase in both runs' })
}

function o4(ctx) {
  const title = 'Read admission (the ledger) is the first concurrency limit'
  const evidence = []
  let fired = false
  let testable = false
  for (const rung of allRungs(ctx)) {
    const k5 = backendCell(rung, 'B10', 'whole', 5)
    const k1 = backendCell(rung, 'B10', 'whole', 1)
    if (k5) {
      const judged = judgeBackendCell(k5)
      evidence.push(`${rung.run.name} rung ${num(rung.rung)} (N=${num(rung.n)}): B10 K=5 ${judged.verdict}${judged.reasons.length ? ` (${judged.reasons.map((entry) => entry.text).join('; ')})` : ''}`)
      if (rung.n >= 5000) testable = true
      if (rung.n <= 5000 && judged.verdict !== 'ok' && judged.verdict !== 'unknown') fired = true
    }
    if (k1?.summary && (k1.summary.failureStatuses.includes(400) || k1.summary.firstTry.ok === 0) && rung.n < MAX_ENTITIES_TOTAL * 0.95) {
      fired = true
      evidence.push(`${rung.run.name} rung ${num(rung.rung)}: one user (K=1) was refused below the count cap`)
    }
  }
  if (evidence.length === 0) evidence.push('no B10 cell at K=5')
  return decide('O4', title, {
    fired, testable, evidence: [...evidence, 'rule: B10 at K=5 is degraded or worse at or below 5,000 entities (typical), or one user is refused below the count cap'],
    why: 'no B10 K=5 cell at a rung of 5,000 entities or more', next: 'run R1 (graph at K=5 up to 5,000) and R2 (rich payloads)',
  })
}

function o5(ctx) {
  const title = 'Import is quadratic'
  const lines = []
  let fired = false
  let testable = false
  for (const run of ctx.runs) {
    const rungs = measuredRungs(run)
    const points = rungs.map((rung, index) => ({ n: waveMidpoint(rungs, index), value: waveMsPerDocument(rung), rung })).filter((point) => typeof point.value === 'number' && point.n > 0)
    for (const point of points) if (point.rung.import.wave.documentsPerSecond < 20) { fired = true; lines.push(`${run.name} rung ${num(point.rung.rung)}: ${point.rung.import.wave.documentsPerSecond} documents/s (under 20)`) }
    if (points.length >= 2) {
      const g = growth({ points })
      if (g.ratio >= 3) fired = true
      if (g.nRatio >= 5) testable = true
      lines.push(`${run.name}: ${round(g.first.value)} ms per document (N~${num(Math.round(g.first.n))}) to ${round(g.last.value)} ms (N~${num(Math.round(g.last.n))}) = ${times(g.ratio)}`)
      for (const blueprint of ['service', 'workload', 'api_adoption']) {
        const a = msPerDocument(points[0].rung, blueprint)
        const b = msPerDocument(points.at(-1).rung, blueprint)
        if (a !== undefined && b !== undefined) lines.push(`  ${blueprint}: ${round(a)} ms to ${round(b)} ms per document = ${times(b / a)}`)
      }
    }
  }
  if (lines.length === 0) lines.push('only one rung of import is recorded')
  return decide('O5', title, {
    fired, testable, evidence: [...lines, 'rule: a document costs 3x more at the top rung than at the bottom, or throughput under 20 a second'],
    why: 'the waves span less than 5x in N', next: 'run R1 (all rungs, import is part of every rung)',
  })
}

function o6(ctx) {
  const title = 'ACTIVE rules turn an import into a reconcile storm'
  const pair = runPair(ctx, (a, b) => b.manifest.conformance === true && a.manifest.conformance === false)
  if (!pair) return result('O6', title, 'inconclusive', ['rule: import 20% slower or more with conformance on, or reads refused during the import', 'needs a run with --conformance on and one with it off at the same rung and profile'], 'run R3 (conformance on, 24 rules) next to R1')
  const off = pair.a.rungs.get(pair.rung)
  const on = pair.b.rungs.get(pair.rung)
  const a = waveMsPerDocument(off)
  const b = waveMsPerDocument(on)
  if (a === undefined || b === undefined) return result('O6', title, 'inconclusive', [`rung ${num(pair.rung)}: the import wave of the pair is missing (${pair.a.name}: ${ms(a)}, ${pair.b.name}: ${ms(b)} per document)`], 'run both with the import recorded (every run has it)')
  const reconcile = on.conformance.reconcile
  const evidence = [`rung ${num(pair.rung)}: ${round(a)} ms per document off (${pair.a.name}) against ${round(b)} ms on (${pair.b.name}) = ${times(b / a)}`]
  if (reconcile) evidence.push(`first reconcile after the restart: ${reconcile.seconds} s${reconcile.timedOut ? ' (TIMED OUT)' : ''}, ${reconcile.records ?? '?'} records, health ${JSON.stringify(reconcile.health)}`)
  evidence.push('reads refused during the import are not recorded by the probe (only the import batches\' own retries)')
  return decide('O6', title, { fired: b / a >= 1.2, testable: a !== undefined && b !== undefined && pair.rung >= 5000, evidence, why: a !== undefined && b !== undefined ? `the pair is at rung ${num(pair.rung)}; this rule is settled from 5,000 entities up` : 'the import of the pair is missing', next: 'run both' })
}

function o7(ctx) {
  const title = 'The jq pool saturates under concurrent list pages'
  const evidence = []
  let fired = false
  let testable = false
  for (const rung of allRungs(ctx)) {
    const quarantined = telemetryMax(rung, 'jqQuarantined')
    const queued = telemetryMax(rung, 'jqQueued')
    if (quarantined !== undefined) {
      testable = true
      evidence.push(`${rung.run.name} rung ${num(rung.rung)}: jq.quarantined peak ${quarantined}, jq.queued peak ${queued}`)
      // a quarantine is one expression missing its deadline, not a saturated pool: only a queue counts
      if (queued > 0) fired = true
    }
    for (const answer of knownAnswer(rung, 'jq-saturation')) {
      testable = true
      evidence.push(`${rung.run.name} rung ${num(rung.rung)}: ${answer.rows} rows, missing at K=1: ${answer.k1Missing}, at K=20 up to ${answer.k20MaxMissing} (${answer.k20Refused} refused)`)
      if (answer.saturated || (answer.k20MaxMissing ?? 0) > (answer.k1Missing ?? 0)) fired = true
    }
  }
  if (evidence.length === 0) evidence.push('no telemetry reading and no jq-saturation known answer')
  return decide('O7', title, { fired, testable: testable && reached(ctx), evidence: [...evidence, 'rule: any queued jq work, or any value missing at K=20 that is present at K=1 (a quarantine alone is one slow expression and does not count)'], why: testable ? stopsAt(ctx) : 'neither telemetry nor the known answer was recorded', next: 'run the backend and writes phases' })
}

function o8(ctx) {
  const title = 'C1-only JIT and SerialGC cap CPU-bound reads'
  const pair = runPair(ctx, (a, b) => !(a.manifest.appEnvKeys ?? []).includes('JAVA_OPTS') && (b.manifest.appEnvKeys ?? []).includes('JAVA_OPTS'))
  if (!pair) return result('O8', title, 'inconclusive', ['rule: p95 of B10 / Q20 better by 25% or more inside the memory envelope', 'needs a repeat of a rung with --app-env JAVA_OPTS=... next to the default run (the manifest names the key, never the value)'], 'one A/B repeat of the 10,000 rung with JAVA_OPTS')
  const base = pair.a.rungs.get(pair.rung)
  const tuned = pair.b.rungs.get(pair.rung)
  const lines = []
  let fired = false
  for (const [label, a, b] of [['B10 whole K=1', p95(backendCell(base, 'B10', 'whole', 1)), p95(backendCell(tuned, 'B10', 'whole', 1))], ['Q20 K=1', queryCell(base, 'Q20', 1)?.p95, queryCell(tuned, 'Q20', 1)?.p95]]) {
    if (a === undefined || b === undefined) continue
    lines.push(`${label}: ${ms(a)} base against ${ms(b)} tuned = ${share(1 - b / a)} better`)
    if (b <= a * 0.75) fired = true
  }
  const hwm = peakHwmKb(tuned)
  if (hwm) lines.push(`tuned peak VmHWM ${share((hwm * 1024) / memoryLimitBytes(pair.b))} of the limit`)
  return decide('O8', title, { fired: fired && (!hwm || (hwm * 1024) / memoryLimitBytes(pair.b) < 0.9), testable: lines.length > 0 && pair.rung >= 5000, evidence: [`rung ${num(pair.rung)}: ${pair.a.name} against ${pair.b.name}`, ...lines], why: lines.length > 0 ? `the pair is at rung ${num(pair.rung)}; this rule is settled from 5,000 entities up` : 'no comparable cell in the pair', next: 'run the backend and query phases in both' })
}

function showEverything(ctx) {
  const lines = []
  for (const rung of allRungs(ctx)) {
    const record = browserScenario(rung, 'F4')
    const show = record ? judgeShowEverything(record) : undefined
    if (!show) continue
    lines.push({ rung, show })
  }
  return lines
}

function o9(ctx) {
  const title = 'Show everything does not scale past a few thousand nodes'
  const rows = showEverything(ctx)
  const evidence = rows.map(({ rung, show }) => `${rung.run.name} rung ${num(rung.rung)} (N=${num(rung.n)}): ${show.verdict === 'unknown' ? show.note : `${show.verdict}: ${show.note}`}`)
  const fired = rows.some(({ rung, show }) => rung.n <= 5000 && show.verdict === 'breaks')
  const testable = rows.some(({ rung, show }) => rung.n >= 5000 && show.verdict !== 'unknown')
  if (evidence.length === 0) evidence.push('no F4 record with a Show-everything step: run the browser phase')
  return decide('O9', title, { fired, testable, evidence: [...evidence, 'rule: Show everything is broken (layout failed, no canvas, or over 15 s) at or below 5,000 entities'], why: 'Show everything was not measured at a rung of 5,000 or more', next: 'run R1 with the browser phase' })
}

function o10(ctx) {
  const title = 'Flat root blueprints (users, orphans) defeat the fold'
  const lines = []
  let fired = false
  let testable = false
  for (const rung of allRungs(ctx)) {
    const record = browserScenario(rung, 'F4')
    const repetition = record?.repetitions?.find((candidate) => !candidate.error)
    if (!repetition) continue
    const gate = repetition.marker === 'gate'
    const drawn = repetition.extra?.drawn
    const ready = record.summary?.ready?.median
    lines.push(`${rung.run.name} rung ${num(rung.rung)} (N=${num(rung.n)}): opened ${gate ? 'on the gate (over 300 nodes)' : `with ${drawn} nodes`} in ${ms(ready)}`)
    if (rung.n >= 5000) testable = true
    if (rung.n <= 5000 && (gate || drawn > 300 || ready > 1500)) fired = true
  }
  if (lines.length === 0) lines.push('no F4 record')
  return decide('O10', title, { fired, testable, evidence: [...lines, 'rule at or below 5,000 entities: more than 300 nodes at open, or the open is degraded (over 1.5 s)'], why: 'F4 was not measured at a rung of 5,000 or more', next: 'run R1 with the browser phase' })
}

function o11(ctx) {
  const title = 'The whole graph is shipped even when the canvas opens folded'
  const lines = []
  let fired = false
  let testable = false
  for (const rung of allRungs(ctx)) {
    const cell = backendCell(rung, 'B10', 'whole', 1)
    const bytes = cell?.summary?.maxBytes
    const longest = browserScenario(rung, 'F4')?.summary?.longest?.max
    if (bytes === undefined && longest === undefined) continue
    lines.push(`${rung.run.name} rung ${num(rung.rung)} (N=${num(rung.n)}): graph body ${bytes === undefined ? NM : mib(bytes)} decoded (${cell?.summary?.encoding ?? NM}), F4 longest task ${ms(longest)}`)
    if (bytes > 8 * MIB || longest > 200) fired = true
    if (rung.n >= 5000) testable = true
  }
  if (lines.length === 0) lines.push('no B10 cell and no F4 record')
  return decide('O11', title, { fired, testable, evidence: [...lines, 'rule: more than 8 MB decoded, or a parse long task above 200 ms'], why: 'no rung of 5,000 entities or more has the numbers', next: 'run R1 (backend and browser phases)' })
}

function o12(ctx) {
  const title = 'Aggregation counts are silently capped at 1,000'
  const lines = []
  let mismatch = false
  let largest = 0
  let checks = 0
  let errors = 0
  for (const rung of allRungs(ctx)) {
    for (const answer of knownAnswer(rung, 'aggregation')) {
      if (answer.error) {
        errors += 1
        lines.push(`${rung.run.name} rung ${num(rung.rung)} ${answer.identifier}: not measured (${answer.error})`)
        continue
      }
      checks += 1
      largest = Math.max(largest, answer.expected)
      if (answer.match === false || answer.cappedAtFanOut) {
        mismatch = true
        lines.push(`${rung.run.name} rung ${num(rung.rung)} ${answer.blueprint} ${answer.identifier} ${answer.property}: expected ${answer.expected}, got ${answer.actual}${answer.cappedAtFanOut ? ' (CAPPED at the fan-out)' : ''}`)
      }
    }
  }
  if (checks + errors === 0) lines.push('no aggregation known answer: run the writes phase')
  else lines.unshift(`${checks} hub aggregation(s) compared with the generator's truth, ${checks - lines.filter((line) => line.includes('expected')).length} matching; the largest expected count is ${num(largest)}`)
  return decide('O12', title, { fired: mismatch, testable: checks > 0 && largest > 1000, evidence: [...lines, 'rule: any mismatch (only a hub above 1,000 can show the cap)'], why: checks > 0 ? 'no hub reached 1,000, so the cap cannot show at these rungs' : 'the writes phase did not run', next: 'run the writes phase at a rung where a hub exceeds 1,000 (10,000 entities)' })
}

function o13(ctx) {
  const title = 'History grows without bound'
  const lines = []
  let fired = false
  let testable = false
  for (const rung of allRungs(ctx)) {
    const events = eventsBytes(rung)
    const entities = entitiesTableBytes(rung)
    if (events === undefined || entities === undefined) continue
    testable = true
    lines.push(`${rung.run.name} rung ${num(rung.rung)}: entity_events ${mib(events)} against entities ${mib(entities)} (${share(events / entities)}); database ${mib(databaseBytes(rung))}`)
    if (events > entities) fired = true
    const b9 = backendCell(rung, 'B9', 'events', 1)
    if (b9) {
      const judged = judgeBackendCell(b9)
      lines.push(`  B9 history page K=1: ${ms(p95(b9))}, ${judged.verdict}`)
      if (judged.verdict === 'watch' || judged.verdict === 'breaks') fired = true
    }
  }
  if (lines.length === 0) lines.push('no snapshot with table sizes')
  return decide('O13', title, { fired, testable: testable && reached(ctx), evidence: [...lines, 'rule: the history table outgrows the entities table, or B9 is degraded'], why: testable ? stopsAt(ctx) : 'no snapshot recorded the table sizes', next: 'run any rung' })
}

function o14(ctx) {
  const title = 'Every source-less entity is an Errors row'
  const lines = []
  let notOk = false
  let measured = false
  for (const rung of allRungs(ctx)) {
    const b12 = backendCell(rung, 'B12', 'whole', 1)
    const f7 = browserScenario(rung, 'F7')
    if (b12) {
      measured = true
      const judged = judgeBackendCell(b12)
      lines.push(`${rung.run.name} (sources ${rung.run.manifest?.sources ?? '?'}) rung ${num(rung.rung)}: B12 K=1 p95 ${ms(p95(b12))}, ${judged.verdict}`)
      if (judged.verdict === 'watch' || judged.verdict === 'breaks') notOk = true
    }
    if (f7?.summary?.ready) {
      measured = true
      lines.push(`${rung.run.name} rung ${num(rung.rung)}: F7 ready ${ms(f7.summary.ready.median)}`)
      if (classify('page.readyMs', f7.summary.ready.median) !== 'ok') notOk = true
    }
  }
  const pair = sourcePair(ctx)
  let fired = false
  if (pair && notOk) {
    const a = p95(backendCell(pair.a.rungs.get(pair.rung), 'B12', 'whole', 1))
    const b = p95(backendCell(pair.b.rungs.get(pair.rung), 'B12', 'whole', 1))
    if (a && b) {
      lines.push(`sources none against all at rung ${num(pair.rung)}: B12 p95 ${ms(a)} against ${ms(b)} = ${times(b / a)}`)
      fired = b / a >= 1.15
    }
  }
  if (lines.length === 0) lines.push('no B12 cell and no F7 record')
  const dismissed = measured && !notOk
  return decide('O14', title, {
    fired, testable: (dismissed || (pair !== undefined && notOk)) && reached(ctx), evidence: [...lines, 'rule: B12 or F7 is degraded because of SOURCE_MISSING rows (attributed by a sources none / all pair)'],
    why: dismissed || (pair !== undefined && notOk) ? stopsAt(ctx) : (notOk ? 'B12 or F7 is degraded but no run pair (sources none and all) attributes it to SOURCE_MISSING rows' : 'neither B12 nor F7 was measured'), next: 'run R4 (sources none then all)',
  })
}

function o15(ctx) {
  const title = 'The memory envelope is the limit'
  const lines = []
  let fired = false
  let top = 0
  for (const rung of allRungs(ctx)) {
    const hwm = peakHwmKb(rung)
    if (hwm === undefined) continue
    const flags = containerFlags(rung)
    const fraction = (hwm * 1024) / memoryLimitBytes(rung.run)
    lines.push(`${rung.run.name} rung ${num(rung.rung)} (N=${num(rung.n)}): VmHWM ${num(Math.round(hwm / 1024))} MiB = ${share(fraction)} of the limit, restarts ${flags.restartCount ?? NM}${flags.oomKilled ? ', OOM-killed' : ''}`)
    top = Math.max(top, rung.n)
    if (fraction >= 0.9 || flags.oomKilled || (flags.restartCount ?? 0) > 0) fired = true
  }
  if (lines.length === 0) lines.push('no VmHWM recorded')
  return decide('O15', title, { fired, testable: top >= 7500, evidence: [...lines, 'rule: 90% of 512 MiB or more, or an OOM kill'], why: 'no rung of 7,500 entities or more was measured', next: 'run R1 to 10,000' })
}

function o16(ctx) {
  const title = 'One writer at a time bounds write throughput'
  const lines = []
  let fired = false
  let testable = false
  for (const run of ctx.runs) {
    // the signal must hold at the run's largest rung or at two rungs: one noisy rung in the middle of a ladder is not a bound
    const hits = []
    const rungs = measuredRungs(run).sort((a, b) => a.n - b.n)
    for (const rung of rungs) {
      let hit = false
      for (const triplet of rung.writes.triplets.filter((entry) => entry.k === 5)) {
        testable = true
        const value = triplet.summary.firstTry.p95
        lines.push(`${run.name} rung ${num(rung.rung)}: B17 ${triplet.operation} K=5 p95 ${ms(value)}`)
        if (value > 1000) hit = true
      }
      const mixed = rung.writes.mixed
      if (mixed?.during?.firstTry && mixed?.outside?.firstTry) {
        const during = mixed.during.firstTry.p95
        const outside = mixed.outside.firstTry.p95
        lines.push(`${run.name} rung ${num(rung.rung)}: B18 bulk change ${mixed.bulk?.ms} ms (${mixed.bulk?.status}); reads p95 ${ms(during)} during against ${ms(outside)} outside = ${times(during / outside)}`)
        if (during >= 2 * outside && classify('list.p95Ms', during) !== 'ok') hit = true
      }
      if (hit) hits.push(rung)
    }
    const top = rungs.at(-1)
    if (hits.length >= 2 || (top && hits.includes(top))) fired = true
    else if (hits.length === 1) lines.push(`${run.name}: only rung ${num(hits[0].rung)} fired, and the larger rungs did not repeat it`)
  }
  if (lines.length === 0) lines.push('no B17 / B18 record: run the writes phase')
  return decide('O16', title, { fired, testable: testable && reached(ctx), evidence: [...lines, 'rule: write p95 above 1 s at K=5, or reads degrade during B18 (the probe reads that as p95 doubling and leaving "ok"), at the largest rung of a run or at two of its rungs'], why: testable ? stopsAt(ctx) : 'the writes phase did not run', next: 'run the writes phase' })
}

function o17(ctx) {
  const title = 'The team filter\'s Inherited resolution is expensive'
  const lines = []
  let fired = false
  let testable = false
  for (const rung of allRungs(ctx)) {
    const inherited = p95(backendCell(rung, 'B4', 'workload-by-squad', 1))
    const plain = p95(backendCell(rung, 'B1', 'workload', 1))
    if (inherited === undefined || plain === undefined) continue
    testable = true
    lines.push(`${rung.run.name} rung ${num(rung.rung)}: B4 workload by squad (Inherited) p95 ${ms(inherited)} against B1 workload ${ms(plain)} = ${times(inherited / plain)}`)
    if (inherited / plain >= 2) fired = true
  }
  if (lines.length === 0) lines.push('no B4 / B1 workload pair')
  return decide('O17', title, { fired, testable: testable && reached(ctx), evidence: [...lines, 'rule: 2x or more over the plain list of the same blueprint'], why: testable ? stopsAt(ctx) : 'no rung has both cells', next: 'run the backend phase (B4 workload-by-squad is core)' })
}

function o18(ctx) {
  const title = 'The blueprint registry is read and decoded on every request'
  const pair = runPair(ctx, (a, b) => (a.manifest.fillerBlueprints ?? 0) < (b.manifest.fillerBlueprints ?? 0))
  if (!pair) return result('O18', title, 'inconclusive', ['rule: 20% or more from 15 to 200 blueprints on B1, B8, B17 and the check endpoint', 'needs runs with --filler-blueprints at the same rung and profile (R5: 15, 50, 100, 200 blueprints)'], 'run R5 (5,000 entities with 15, 50, 100 and 200 blueprints)')
  const few = pair.a.rungs.get(pair.rung)
  const many = pair.b.rungs.get(pair.rung)
  const lines = []
  let fired = false
  for (const [id, variant] of [['B1', 'service'], ['B8', 'median-service']]) {
    const a = p95(backendCell(few, id, variant, 1))
    const b = p95(backendCell(many, id, variant, 1))
    if (a === undefined || b === undefined) continue
    lines.push(`${id} ${variant} K=1 p95 ${ms(a)} (${pair.a.manifest.fillerBlueprints} fillers) against ${ms(b)} (${pair.b.manifest.fillerBlueprints}) = ${times(b / a)}`)
    if (b / a >= 1.2) fired = true
  }
  return decide('O18', title, { fired, testable: lines.length > 0 && pair.rung >= 5000, evidence: [`rung ${num(pair.rung)}: ${pair.a.name} against ${pair.b.name}`, ...lines], why: lines.length > 0 ? `the pair is at rung ${num(pair.rung)}; this rule is settled from 5,000 entities up` : 'no comparable cell', next: 'run the backend phase in both' })
}

function o19(ctx) {
  const title = 'The pool is a bottleneck and its wait is not observable'
  const lines = []
  let fired = false
  let testable = false
  for (const rung of allRungs(ctx)) {
    const windows = [...rung.backend.scenarios.values()].map((scenario) => scenario.connections).filter((connections) => connections?.samples > 0)
    const plateau = windows.length > 0 ? Math.max(...windows.map((connections) => connections.shareAtPoolMax ?? 0)) : undefined
    const peak = windows.length > 0 ? Math.max(...windows.map((connections) => connections.peakTotal ?? 0)) : undefined
    const pending = telemetryMax(rung, 'poolPending')
    const timeouts = containerFlags(rung).logs?.poolAcquireTimeout
    if (peak === undefined && pending === undefined) continue
    testable = true
    lines.push(`${rung.run.name} rung ${num(rung.rung)}: connections peaked at ${peak ?? NM} of 20, share of samples at 20: ${share(plateau)}, pool.pending peak ${pending ?? NM}, acquire timeouts ${timeouts ?? NM}`)
    // the pool keeps the connections it grew (max idle 30 min), so a plateau at 20 is its size, not a queue: only a wait counts
    if (pending > 0 || timeouts > 0) fired = true
  }
  if (lines.length === 0) lines.push('no connection samples and no telemetry')
  return decide('O19', title, { fired, testable: testable && reached(ctx), evidence: [...lines, 'rule: any pending acquire (pool.pending) or any acquire timeout; a plateau at 20 connections alone is the grown pool, not a wait'], why: testable ? stopsAt(ctx) : 'the backend phase did not run', next: 'run the backend phase' })
}

const NEXT = {
  O1: 'Load only the rows a list page or a single GET needs (relation targets by id) instead of every row of the target blueprints.',
  O2: 'Load relation pickers lazily (on open, with a search) instead of eagerly paging every target\'s pool.',
  O3: 'Leave `synced_content` out of workspace reads (select the columns the read uses).',
  O4: 'Reconsider read admission: queue instead of all-or-nothing, or serve whole-workspace reads from a shared snapshot.',
  O5: 'Profile the import write path (the planner and the per-document re-reads) and batch the existence checks.',
  O6: 'Debounce reconcile wake-ups for the length of an import run.',
  O7: 'Size the jq pool, or cache a calculation per entity revision.',
  O8: 'Repeat the A/B with the winning JAVA_OPTS before touching the build defaults.',
  O9: 'Fix the layout worker failure on large graphs first (a RangeError in the worker), then bound or chunk Show everything.',
  O10: 'Group or fold flat root blueprints so the first canvas stays under the gate.',
  O11: 'Serve the graph folded or paged instead of whole.',
  O12: 'Raise the fan-out cap, or surface a finding when an aggregation is cut.',
  O13: 'Add history retention or compaction, and a size alert.',
  O14: 'Collapse SOURCE_MISSING rows into one counted row per blueprint.',
  O15: 'Shrink the read set\'s heap footprint, or raise the container limit together with -Xmx.',
  O16: 'Shorten the write lock hold, or split a bulk change into smaller transactions.',
  O17: 'Resolve Inherited ownership by an indexed path instead of walking it per row.',
  O18: 'Cache the decoded blueprint registry per revision.',
  O19: 'Add a pool-wait timer to telemetry first, then size the pool.',
}

export function candidates(ctx) {
  const all = [o1, o2, o3, o4, o5, o6, o7, o8, o9, o10, o11, o12, o13, o14, o15, o16, o17, o18, o19].map((evaluate) => evaluate(ctx))
  return all.map((entry) => ({ ...entry, next: entry.verdict === 'confirmed' ? NEXT[entry.id] : entry.next }))
}
