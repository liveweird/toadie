// The sections of the capacity report (plan section 6), each a function from the loaded runs to markdown lines. Every
// number comes from a record; a cell the runs did not produce is written out ("not measured", "refused (...)", "failed"),
// never left blank and never zero. The verdicts are `capacity-verdicts.mjs`, the predictions and candidates are
// `capacity-claims.mjs`, the numbers behind both are the thresholds of `thresholds.mjs`.

import {
  backendCell, browserScenario, containerFlags, databaseBytes, entitiesTableBytes, eventsBytes, largestBlueprint, LEDGER_BYTES,
  MAX_ENTITIES_PER_BLUEPRINT, MAX_ENTITIES_TOTAL, memoryLimitBytes, msPerDocument, peakHwmKb, queryCell, READ_LINE_BYTES, READ_LINE_LABEL, telemetryMax,
  waveMidpoint, waveMsPerDocument, WRITE_CAP_BYTES, workspaceBytes,
} from './capacity-data.mjs'
import { renderLogScan } from './app-log.mjs'
import { bestSeries, growth } from './capacity-claims.mjs'
import {
  collectFindings, gcShare, judgeBackendCell, judgeBrowserScenario, judgeCheckCell, judgeImport, judgeQueryCell, judgeServer,
  judgeWrite, orderFindings,
} from './capacity-verdicts.mjs'
import { worst } from './thresholds.mjs'

export const NOT_MEASURED = 'not measured'

// ---- formatting ---------------------------------------------------------------------------------------

const escapeCell = (value) => String(value ?? '').replace(/\|/g, '\\|').replace(/\n/g, ' ')

/** A markdown table; `rows` are arrays of cell values. */
export function table(headers, rows, align = []) {
  if (rows.length === 0) return []
  const rule = headers.map((_, index) => (align[index] === 'r' ? '---:' : '---'))
  return [`| ${headers.join(' | ')} |`, `| ${rule.join(' | ')} |`, ...rows.map((row) => `| ${row.map(escapeCell).join(' | ')} |`)]
}

const finite = (value) => typeof value === 'number' && Number.isFinite(value)
export const num = (value, digits = 0) => (finite(value)
  ? value.toLocaleString('en-US', { maximumFractionDigits: digits, minimumFractionDigits: 0 }) : NOT_MEASURED)
export const msText = (value) => (finite(value) ? `${num(value, value < 10 ? 1 : 0)} ms` : NOT_MEASURED)
export const mibText = (bytes) => (finite(bytes) ? `${(bytes / 1048576).toFixed(2)} MiB` : NOT_MEASURED)
export const kibText = (bytes) => {
  if (!finite(bytes)) return NOT_MEASURED
  return bytes < 1024 ? `${num(bytes)} B` : `${num(bytes / 1024, bytes < 10240 ? 1 : 0)} KiB`
}
export const pctText = (share, digits = 0) => (finite(share) ? `${(share * 100).toFixed(digits)}%` : NOT_MEASURED)
const rungLabel = (rung) => `${num(rung.rung)}${rung.n !== undefined && rung.n !== rung.rung ? ` (N=${num(rung.n)})` : ''}`

const VERDICT_TEXT = { ok: 'ok', watch: 'watch', breaks: '**breaks**', unknown: 'n/a', guard: 'by design' }
export const verdictText = (verdict) => VERDICT_TEXT[verdict] ?? String(verdict)
const withReasons = (judged) => `${verdictText(judged.verdict)}${judged.reasons?.length ? ` (${judged.reasons.map((entry) => entry.text).join('; ')})` : ''}`

const multi = (runs) => runs.length > 1
const rungsOf = (run) => run.rungList.filter((rung) => rung.measured)
const phaseRan = (runs, predicate) => runs.some((run) => run.rungList.some(predicate))

// ---- the five-line verdict -----------------------------------------------------------------------------

/** Counts of judged cells over every run: ok / watch / breaks per surface (guard and floor cells are not judged). */
export function tally(runs) {
  const counts = {}
  const bump = (surface, verdict) => {
    if (verdict === 'unknown' || verdict === 'guard') return
    counts[surface] ??= { ok: 0, watch: 0, breaks: 0 }
    counts[surface][verdict] += 1
  }
  for (const run of runs) {
    for (const rung of run.rungList) {
      for (const cell of rung.backend.cells) {
        const judged = judgeBackendCell(cell)
        if (!judged.floor) bump('Back end', judged.verdict)
      }
      for (const triplet of rung.writes.triplets) bump('Back end', judgeWrite(triplet.summary).verdict)
      for (const cell of rung.query.cells) bump('Query language', judgeQueryCell(cell).verdict)
      for (const cell of rung.query.checks) bump('Query language', judgeCheckCell(cell).verdict)
      for (const record of rung.browser.scenarios) bump('Front end', judgeBrowserScenario(record).verdict)
      if (rung.import.wave) bump('Ingest', judgeImport(rung).verdict)
    }
  }
  return counts
}

export function verdictSection(runs, claims, findings) {
  const lines = ['## Verdict in five lines', '']
  const rungs = runs.flatMap(rungsOf)
  const top = rungs.reduce((best, rung) => (!best || (rung.n ?? 0) > (best.n ?? 0) ? rung : best), undefined)
  const missing = ['backend', 'query', 'browser', 'writes'].filter((phase) => !phaseRan(runs, (rung) => ({
    backend: rung.backend.cells.length > 0, query: rung.query.cells.length > 0, browser: rung.browser.scenarios.length > 0, writes: rung.writes.triplets.length > 0,
  })[phase]))
  lines.push(`1. **Coverage.** ${runs.length} run(s), ${rungs.length} rung(s)${top ? `, the largest at N=${num(top.n)} (W ${mibText(workspaceBytes(top))}, ${pctText((workspaceBytes(top) ?? 0) / READ_LINE_BYTES)} of the ${READ_LINE_LABEL} read line)` : ''}; ${missing.length === 0 ? 'all four measuring phases ran' : `no records at all for: ${missing.join(', ')} (${NOT_MEASURED})`}.`)
  const first = findings[0]
  lines.push(`2. **Breaks first.** ${first ? `${first.surface}, ${first.subject}, at rung ${num(first.rung)} (${first.run}): ${first.symptom}. Behind it: ${first.limit}.` : 'No judged cell reached "breaks" in these runs.'}${findings.length > 1 ? ` ${findings.length - 1} further finding(s) below.` : ''}`)
  const counts = tally(runs)
  const totals = Object.values(counts).reduce((sum, row) => ({ ok: sum.ok + row.ok, watch: sum.watch + row.watch, breaks: sum.breaks + row.breaks }), { ok: 0, watch: 0, breaks: 0 })
  lines.push(`3. **Cells.** ${totals.ok} ok, ${totals.watch} watch, ${totals.breaks} breaks (${Object.entries(counts).map(([surface, row]) => `${surface}: ${row.ok}/${row.watch}/${row.breaks}`).join('; ') || NOT_MEASURED}).`)
  const servers = rungs.map((rung) => ({ rung, hwm: peakHwmKb(rung), flags: containerFlags(rung) })).filter((entry) => entry.hwm !== undefined)
  const peak = servers.reduce((best, entry) => (!best || entry.hwm > best.hwm ? entry : best), undefined)
  lines.push(`4. **Server.** ${peak ? `peak VmHWM ${num(peak.hwm / 1024)} MiB (${pctText((peak.hwm * 1024) / memoryLimitBytes(peak.rung.run))} of the container limit, rung ${num(peak.rung.rung)}); ${servers.some((entry) => entry.flags.oomKilled || entry.flags.restartCount > 0) ? 'the container was restarted or OOM-killed' : 'no restart, no OOM kill'}` : `${NOT_MEASURED} (no snapshot recorded VmHWM)`}.`)
  const held = claims.predictions.filter((entry) => entry.verdict === 'held').length
  const corrected = claims.predictions.filter((entry) => entry.verdict === 'corrected').length
  const confirmed = claims.candidates.filter((entry) => entry.verdict === 'confirmed').length
  const dismissed = claims.candidates.filter((entry) => entry.verdict === 'dismissed').length
  lines.push(`5. **Claims.** Predictions P1-P8: ${held} held, ${corrected} corrected, ${claims.predictions.length - held - corrected} not measured. Candidates O1-O19: ${confirmed} confirmed, ${dismissed} dismissed, ${claims.candidates.length - confirmed - dismissed} inconclusive.`)
  return lines
}

// ---- setup -----------------------------------------------------------------------------------------------

export function setupSection(runs) {
  const lines = ['## Setup', '']
  const short = (value) => (value ? String(value).slice(0, 7) : 'unknown')
  const rows = runs.map((run) => {
    const m = run.manifest
    return [
      run.name, short(m?.commit), m?.status ?? 'no manifest', m?.profile ?? '?', m?.sources ?? '?', (m?.rungs ?? run.rungList.map((rung) => rung.rung)).map((rung) => num(rung)).join(', '),
      (m?.phases ?? []).join(', ') || '?', m?.quick ? 'quick' : 'full', m?.conformance ? `on (${m.rules} rules)` : 'off', m?.cpus ?? 'none',
      m?.memoryLimitBytes ? `${Math.round(m.memoryLimitBytes / 1048576)} MiB` : '512 MiB (assumed)', m?.seed ?? '?', short(m?.documentDigest),
    ]
  })
  lines.push(...table(['Run', 'Commit', 'Status', 'Profile', 'Sources', 'Rungs', 'Phases', 'Mode', 'Conformance', 'CPU limit', 'Memory limit', 'Seed', 'Doc digest'], rows))
  lines.push('', 'The host, the shape file and the app environment VALUES are not stored in the artefacts (only the environment KEYS: '
    + `${[...new Set(runs.flatMap((run) => run.manifest?.appEnvKeys ?? []))].join(', ') || 'none'}).`)
  const caveats = []
  for (const run of runs) {
    const m = run.manifest
    if (!m) caveats.push(`${run.name}: no manifest.json, so profile, seed and limits are unknown`)
    else if (m.status !== 'complete') caveats.push(`${run.name}: manifest status "${m.status}"${m.completedRungs !== undefined ? `, ${m.completedRungs} of ${m.rungs?.length} rungs completed` : ''}: the run did not finish cleanly`)
    if (m?.quick) caveats.push(`${run.name}: --quick (core scenarios, 2-second cells, no throttled browser run): p99 needs 200 samples and most cells have fewer, K=20 is absent`)
    if (run.badLines > 0) caveats.push(`${run.name}: ${run.badLines} unreadable line(s) in events.jsonl were skipped (a run stopped mid-write)`)
    for (const rung of run.rungList) if (!rung.measured) caveats.push(`${run.name}: rung ${num(rung.rung)} has no records (the run stopped before it)`)
    if (run.longLived && run.longLived.unchanged === false) caveats.push(`${run.name}: a long-lived container changed its start time during the run`)
    const environment = run.rungList.map((rung) => rung.browser.environment).find(Boolean)
    if (environment && !environment.gpu) caveats.push(`${run.name}: the browser had no GPU renderer (${environment.label}): browser numbers are software-rasterised and pessimistic`)
  }
  const commits = new Set(runs.map((run) => run.manifest?.commit).filter(Boolean))
  if (commits.size > 1) caveats.push(`the runs come from ${commits.size} different commits`)
  const cpus = new Set(runs.map((run) => run.manifest?.cpus ?? 'none'))
  if (cpus.size > 1) caveats.push('the runs differ in the CPU limit: their numbers are not directly comparable')
  caveats.push('numbers come from one Mac with the load generator and the browser on the same host: good to about 10-15%, an upper bound for a small pod')
  lines.push('', 'Caveats:', ...caveats.map((entry) => `- ${entry}`))
  return lines
}

// ---- the workspace per rung --------------------------------------------------------------------------------

export function workspaceSection(runs) {
  const lines = ['## The workspace per rung', '']
  const rows = []
  for (const run of runs) {
    for (const rung of rungsOf(run)) {
      const w = workspaceBytes(rung)
      const counts = rung.plan?.counts
      const top = counts ? Object.entries(counts).sort((a, b) => b[1] - a[1]).slice(0, 4).map(([name, count]) => `${name} ${num(count)}`).join(', ') : NOT_MEASURED
      const edges = queryCell(rung, 'Q20', 1)?.edges
      const row = [
        num(rung.rung), num(rung.n), top, run.setup.blueprintDocuments ? num(run.setup.blueprintDocuments) : NOT_MEASURED,
        'not recorded', edges === undefined ? NOT_MEASURED : `${num(edges)} (Q20)`, mibText(w), pctText(w / READ_LINE_BYTES), pctText(w / WRITE_CAP_BYTES),
        mibText(databaseBytes(rung)), mibText(eventsBytes(rung)), mibText(rung.snapshots.before?.database?.syncBaselineBytes),
      ]
      rows.push(multi(runs) ? [run.name, ...row] : row)
    }
  }
  const headers = ['Rung', 'N', 'Largest blueprints', 'Blueprints', 'Relation values', 'Graph edges', 'W', `% of ${READ_LINE_LABEL} read line`, '% of 16 MiB write cap', 'Database', 'entity_events', 'Sync baselines']
  lines.push(...table(multi(runs) ? ['Run', ...headers] : headers, rows))
  if (rows.length === 0) lines.push(NOT_MEASURED)
  lines.push('', 'Relation values per rung are printed by `--print-plan` but not stored in the artefacts; the graph edge count is the shown edges of the every-node query (Q20), present only when the query phase ran. The blueprint count is the blueprint documents imported at setup.')
  return lines
}

// ---- ingest -------------------------------------------------------------------------------------------------

const sumStatuses = (rung) => {
  const counts = {}
  for (const batch of rung.import.batches) for (const [status, count] of Object.entries(batch.statuses ?? {})) counts[status] = (counts[status] ?? 0) + count
  return Object.entries(counts).map(([status, count]) => `${status} ${num(count)}`).join(', ') || NOT_MEASURED
}

export function ingestSection(runs) {
  const lines = ['## Ingest', '']
  const rows = []
  for (const run of runs) {
    const rungs = rungsOf(run)
    for (const rung of rungs) {
      const wave = rung.import.wave
      if (!wave) {
        rows.push([run.name, num(rung.rung), ...Array(11).fill(NOT_MEASURED)])
        continue
      }
      const judged = judgeImport(rung)
      const check = rung.import.check
      const first = rung.import.batches[0]
      const re = rung.import.reimport
      rows.push([
        run.name, num(rung.rung), num(wave.documents), num(wave.seconds, 1), num(wave.documentsPerSecond, 1), msText(waveMsPerDocument(rung)),
        ['service', 'workload', 'api_adoption'].map((name) => `${name} ${msText(msPerDocument(rung, name))}`).join(', '),
        `${msText(wave.batchP50)} / ${msText(wave.batchMax)}`, sumStatuses(rung), `${JSON.stringify(wave.deliberate)}, unexpected ${wave.unexpected}`,
        wave.checkParity === undefined ? NOT_MEASURED : `${wave.checkParity ? 'same counts' : 'DIFFERENT counts'} (${msText(check?.ms)} dry-run against ${msText(first?.ms)})`,
        re ? `EXISTS ${msText(re.exists.ms)} for ${num(re.exists.documents)}, UPDATED ${msText(re.updated.ms)}` : NOT_MEASURED, withReasons(judged),
      ])
    }
  }
  const headers = ['Run', 'Rung', 'Documents', 'Seconds', 'Documents/s', 'ms/document', 'ms/document per blueprint', 'Batch p50 / max', 'Statuses', 'Deliberate refusals', 'Dry run against real run', 're-import paths', 'Verdict']
  lines.push(...table(headers, rows))
  if (rows.length === 0) lines.push(NOT_MEASURED)
  lines.push('', 'ms per document is the wave\'s wall time over its documents; per blueprint it is the batches that hold one blueprint only. A wave\'s cost belongs to the entities already stored, so a slope reads best across rungs (see P4 and O5).')
  return lines
}

// ---- back end -----------------------------------------------------------------------------------------------

const cellRow = (cell, extra = []) => {
  if (!cell.summary) return [`${cell.id} ${cell.variant ?? ''}`.trim(), cell.k ?? '?', ...Array(6).fill('did not run'), withReasons(judgeBackendCell(cell))]
  const { summary } = cell
  const judged = judgeBackendCell(cell)
  const refused = summary.firstTry.ok === 0 && summary.afterRetry.failures > 0
  const latency = (value) => (refused ? `refused (${summary.afterRetry.statuses})` : msText(value))
  return [
    `${cell.id} ${cell.variant}`, cell.k, latency(summary.firstTry.p50), latency(summary.firstTry.p95), refused ? 'refused' : (summary.firstTry.p99 === undefined ? `n<200 (${summary.n})` : msText(summary.firstTry.p99)),
    pctText(summary.firstTry.share429, summary.firstTry.share429 > 0 && summary.firstTry.share429 < 0.1 ? 1 : 0),
    `${summary.afterRetry.failures} of ${summary.n}${summary.afterRetry.failures ? ` (${summary.afterRetry.statuses})` : ''}`,
    summary.bytes === undefined ? NOT_MEASURED : `${kibText(summary.bytes)} ${summary.encoding}`, judged.floor ? 'floor' : withReasons(judged), ...extra,
  ]
}

export function backendSection(runs) {
  const lines = ['## Back end, per rung', '']
  let any = false
  for (const run of runs) {
    for (const rung of rungsOf(run)) {
      const heading = `### ${multi(runs) ? `${run.name}, ` : ''}rung ${rungLabel(rung)}`
      if (rung.backend.cells.length === 0 && rung.writes.triplets.length === 0) {
        lines.push(heading, '', `${NOT_MEASURED}: no back-end records at this rung (phase \`backend\` ${run.manifest?.phases?.includes('backend') ? 'was requested but produced nothing' : 'was not requested'}).`, '')
        continue
      }
      any = true
      lines.push(heading, '')
      lines.push(...table(['Scenario', 'K', 'p50', 'p95', 'p99', 'First-try 429', 'Failed after retries', 'Payload', 'Verdict'], rung.backend.cells.map((cell) => cellRow(cell)), ['l', 'r']))
      if (rung.backend.skipped.length > 0) lines.push('', `Not measured at this rung: ${rung.backend.skipped.map((item) => `${item.id} ${item.variant} (${item.reason})`).join('; ')}.`)
      if (rung.writes.triplets.length > 0 || rung.writes.mixed) {
        lines.push('', 'Writes:', '')
        const writeRows = rung.writes.triplets.map((triplet) => {
          const s = triplet.summary
          return [`B17 ${triplet.operation}`, triplet.k, msText(s.firstTry.p50), msText(s.firstTry.p95), `${s.afterRetry.failures} of ${s.n}`, withReasons(judgeWrite(s))]
        })
        for (const error of rung.writes.errors) writeRows.push([`B17 ${error.operation ?? ''}`.trim(), error.k ?? '?', 'did not run', 'did not run', error.error, '**breaks**'])
        lines.push(...table(['Scenario', 'K', 'p50', 'p95', 'Failures', 'Verdict'], writeRows, ['l', 'r']))
        const mixed = rung.writes.mixed
        if (mixed?.bulk) {
          lines.push('', `B18 mixed: a bulk change of ${mixed.workloads} workloads took ${msText(mixed.bulk.ms)} (HTTP ${mixed.bulk.status}, ${JSON.stringify(mixed.bulk.statuses)}); five readers saw p95 ${msText(mixed.during?.firstTry?.p95)} during it (${num(mixed.during?.n)} requests) against ${msText(mixed.outside?.firstTry?.p95)} outside (${num(mixed.outside?.n)}).`)
        } else if (mixed?.error) lines.push('', `B18 mixed: did not run (${mixed.error}).`)
      }
      lines.push('')
    }
  }
  if (!any) lines.push(`${NOT_MEASURED}: no run holds back-end records.`)
  return lines
}

// ---- query language -----------------------------------------------------------------------------------------

const tallyText = (counts) => Object.entries(counts ?? {}).map(([key, value]) => `${key} ${value}`).join(', ') || NOT_MEASURED

export function querySection(runs) {
  const lines = ['## Query language, per rung', '']
  let any = false
  for (const run of runs) {
    for (const rung of rungsOf(run)) {
      const heading = `### ${multi(runs) ? `${run.name}, ` : ''}rung ${rungLabel(rung)}`
      if (rung.query.cells.length === 0 && rung.query.checks.length === 0) {
        const aborted = rung.query.phase?.status === 'aborted' ? ` The phase ABORTED at ${rung.query.phase.template} (${(rung.query.phase.codes ?? []).join(', ')}).` : ''
        lines.push(heading, '', `${NOT_MEASURED}: no query records at this rung (phase \`query\` ${run.manifest?.phases?.includes('query') ? 'was requested but produced nothing' : 'was not requested'}).${aborted}`, '')
        continue
      }
      any = true
      lines.push(heading, '')
      const pre = rung.query.preflight
      if (pre) lines.push(`Preflight through the check endpoint: ${pre.checked} texts, ${pre.accepted.length} accepted${pre.dropped.length ? `, dropped by the validator: ${pre.dropped.map((item) => `${item.id} (${item.codes.join(', ')})`).join('; ')}` : ''}.`, '')
      const rows = rung.query.cells.map((cell) => {
        const judged = judgeQueryCell(cell)
        const refused = cell.firstTry && !cell.firstTry.OK
        return [
          `${cell.template} ${cell.name ?? ''}`.trim(), cell.concurrency, refused ? `refused (${tallyText(cell.firstTry)})` : msText(cell.p50), refused ? 'refused' : msText(cell.p95),
          cell.p99 === undefined ? `n<200 (${cell.samples})` : msText(cell.p99), tallyText(cell.firstTry),
          JSON.stringify(cell.afterRetries) === JSON.stringify(cell.firstTry) ? 'same' : tallyText(cell.afterRetries),
          pctText(cell.budgetHitRate), pctText(cell.nearBudgetShare), cell.nodes === undefined ? NOT_MEASURED : `${num(cell.nodes)} nodes, ${num(cell.edges)} edges`,
          cell.bytes === undefined ? NOT_MEASURED : kibText(cell.bytes), judged.guard ? `${verdictText('guard')}: ${judged.by}` : withReasons(judged),
        ]
      })
      lines.push(...table(['Template', 'K', 'p50', 'p95', 'p99', 'First-try outcomes', 'After retries', 'Budget hit rate', 'Near budget (1.5 s+)', 'Shown', 'Payload', 'Verdict'], rows, ['l', 'r']))
      if (rung.query.checks.length > 0) {
        lines.push('', 'Check endpoint:', '')
        lines.push(...table(['Text', 'Characters', 'K', 'p50', 'p95', 'Diagnostics', 'Verdict'], rung.query.checks.map((cell) => [
          cell.template, num(cell.characters), cell.concurrency, msText(cell.p50), msText(cell.p95), cell.diagnostics === undefined ? NOT_MEASURED : cell.diagnostics, withReasons(judgeCheckCell(cell)),
        ]), ['l', 'r']))
      }
      const q20 = queryCell(rung, 'Q20', 1)
      const b10 = backendCell(rung, 'B10', 'whole', 1)
      if (q20?.p95 !== undefined && b10?.summary?.firstTry.p95 !== undefined) {
        lines.push('', `Fixed cost of the query path: Q20 (every node) p95 ${msText(q20.p95)} against the plain graph read B10 ${msText(b10.summary.firstTry.p95)}; the difference is parse, permit and full decode, the rest is evaluation.`)
      }
      lines.push('')
    }
  }
  if (!any) lines.push(`${NOT_MEASURED}: no run holds query records.`)
  return lines
}

// ---- front end ----------------------------------------------------------------------------------------------

export function browserSection(runs) {
  const lines = ['## Front end, per rung', '']
  let any = false
  for (const run of runs) {
    for (const rung of rungsOf(run)) {
      const heading = `### ${multi(runs) ? `${run.name}, ` : ''}rung ${rungLabel(rung)}`
      if (rung.browser.scenarios.length === 0) {
        lines.push(heading, '', `${NOT_MEASURED}: no browser records at this rung (phase \`browser\` ${run.manifest?.phases?.includes('browser') ? 'was requested but produced nothing' : 'was not requested'}).`, '')
        continue
      }
      any = true
      lines.push(heading, '')
      const env = rung.browser.environment
      if (env) lines.push(`Chromium ${env.version}, ${env.viewport}, renderer ${env.label} (${env.gpu ? 'GPU' : 'NO GPU'}).`, '')
      const rows = rung.browser.scenarios.map((record) => {
        const judged = judgeBrowserScenario(record)
        const s = record.summary ?? {}
        const throttled = rung.browser.throttled.find((entry) => entry.id === record.id)?.repetition
        const cold = (field) => (s[field] ? `${num(s[field].first)} / ${num(s[field].median)}` : NOT_MEASURED)
        if (record.status === 'skipped') return [`${record.id} ${record.title}`, `skipped: ${record.reason}`, ...Array(9).fill(NOT_MEASURED), verdictText('unknown')]
        return [
          `${record.id} ${record.title}`, record.status, cold('ready'), cold('quiet'), s.longest ? msText(s.longest.max) : NOT_MEASURED, s.blocking ? msText(s.blocking.max) : NOT_MEASURED,
          s.heapMb ? `${num(s.heapMb.max, 1)} MB` : NOT_MEASURED, s.dom ? num(s.dom.max) : NOT_MEASURED, s.requests ? num(s.requests.max) : NOT_MEASURED,
          s.wireKb ? kibText(s.wireKb.max * 1024) : NOT_MEASURED,
          throttled ? (throttled.error ? `failed (${throttled.error})` : `${msText(throttled.ready)} (longest ${msText(throttled.load?.longest)})`) : NOT_MEASURED, withReasons(judged),
        ]
      })
      lines.push(...table(['Scenario', 'Status', 'Ready, cold / median (ms)', 'Quiet, cold / median (ms)', 'Longest task', 'Blocking', 'JS heap', 'DOM nodes', 'API requests', 'Wire', 'Ready at 4x CPU', 'Verdict'], rows, ['l', 'l', 'r']))
      const stepRows = []
      for (const record of rung.browser.scenarios) {
        const first = (record.repetitions ?? []).find((repetition) => !repetition.error) ?? record.repetitions?.[0]
        for (const step of first?.steps ?? []) {
          const note = step.skipped ? `skipped: ${step.skipped}` : step.error ? `FAILED: ${step.error}` : [step.outcome, step.drawn !== undefined ? `drawn ${step.drawn}` : undefined, step.total !== undefined ? `of ${step.total}` : undefined, step.selected !== undefined ? `selected ${step.selected}` : undefined].filter(Boolean).join(', ') || 'completed'
          stepRows.push([record.id, step.name, step.ms === undefined ? NOT_MEASURED : msText(step.ms), step.longest === undefined ? NOT_MEASURED : msText(step.longest), note])
        }
        if (record.id === 'F3') {
          const extra = first?.extra
          if (extra?.listRequests) stepRows.push(['F3', 'relation pickers ready', msText(extra.pickersReadyAt), 'n/a', `${extra.listRequests.count} list requests, ${kibText(extra.listRequests.decodedBytes)} decoded, largest ${kibText(extra.listRequests.largest?.decoded)}`])
        }
      }
      if (stepRows.length > 0) lines.push('', 'Steps of the first repetition:', '', ...table(['Scenario', 'Step', 'Time', 'Longest task', 'Outcome'], stepRows))
      for (const record of rung.browser.scenarios) {
        const judged = judgeBrowserScenario(record)
        if (judged.show?.failed) lines.push('', `**${record.id} Show everything breaks**: ${judged.show.note}. A layout failure is recorded as an outcome, not as a missing number.`)
      }
      lines.push('')
    }
  }
  if (!any) lines.push(`${NOT_MEASURED}: no run holds browser records.`)
  return lines
}

// ---- conformance --------------------------------------------------------------------------------------------

export function conformanceSection(runs) {
  const lines = ['## Conformance on against off', '']
  const on = runs.filter((run) => run.manifest?.conformance === true || run.rungList.some((rung) => rung.conformance.reconcile))
  if (on.length === 0) {
    lines.push(`${NOT_MEASURED}: no run used \`--conformance on\`.`)
    return lines
  }
  const rows = []
  for (const run of on) {
    for (const rung of rungsOf(run)) {
      const off = runs.filter((other) => other !== run && other.manifest?.conformance === false && other.manifest?.profile === run.manifest?.profile).map((other) => other.rungs.get(rung.rung)).find((candidate) => candidate?.import.wave)
      const costOn = waveMsPerDocument(rung)
      const costOff = off ? waveMsPerDocument(off) : undefined
      const rec = rung.conformance.reconcile
      const results = rung.conformance.results
      rows.push([
        run.name, num(rung.rung), msText(costOn), off ? `${msText(costOff)} (${off.run.name})` : `${NOT_MEASURED} (no run with conformance off at this rung)`,
        costOn && costOff ? `${(costOn / costOff).toFixed(2)}x` : NOT_MEASURED,
        rec ? `${rec.seconds} s${rec.timedOut ? ' TIMED OUT' : ''}, ${rec.records ?? '?'} records, ${JSON.stringify(rec.health)}` : NOT_MEASURED,
        results ? `${num(results.rows)} rows in ${results.seconds} s (${JSON.stringify(results.statuses)}; ${JSON.stringify(results.verdicts)})` : NOT_MEASURED,
        `${msText(queryCell(rung, 'Q21', 1)?.p95)} / ${msText(queryCell(rung, 'Q22', 1)?.p95)}`,
      ])
    }
  }
  lines.push(...table(['Run', 'Rung', 'Import ms/document, conformance on', 'Conformance off', 'Ratio', 'First reconcile after the restart', 'Runner results', 'Q21 / Q22 p95'], rows))
  for (const run of on) {
    for (const setup of run.setup.conformance) lines.push('', `${run.name}: rule pack "${setup.label}": ${setup.rules} rules pushed in ${setup.seconds} s, scope health ${JSON.stringify(setup.health)} (${setup.automated} automated, ${setup.manual} manual).`)
    if (run.setup.labelLess) lines.push(`${run.name}: a label-less scope (\`MATCH (n) RETURN n\`) was ${run.setup.labelLess.accepted ? 'accepted' : 'REFUSED; the alternation of every label was used instead'}.`)
  }
  lines.push('', 'Reads refused during the import (the O6 evidence) are not recorded by the probe; the scope cap and the 200,000-record cap show as `SCOPE_TOO_LARGE` / record-cap health on the rules above.')
  return lines
}

// ---- server resources ---------------------------------------------------------------------------------------

const serverErrorsPeak = (rung) => {
  const values = rung.backend.groups.map((group) => group.telemetry?.requests?.serverErrors).filter((value) => typeof value === 'number')
  return values.length > 0 ? Math.max(...values) : NOT_MEASURED
}
const containerOf = (record, suffix) => Object.entries(record?.containers ?? {}).find(([name]) => name.endsWith(suffix))?.[1]

export function serverSection(runs) {
  const lines = ['## Server resources, per rung and phase', '']
  const rows = []
  for (const run of runs) {
    const limit = memoryLimitBytes(run)
    for (const rung of rungsOf(run)) {
      const flags = containerFlags(rung)
      const judged = judgeServer(rung)
      const heap = rung.backend.history?.history?.memory?.series?.['mem.heap_used']?.peak
      const oldGen = rung.backend.history?.history?.memory?.series?.['mem.old_gen_peak']?.peak
      const app = containerOf(rung.backend.end, '-app')
      const pg = containerOf(rung.backend.end, '-postgres')
      const phases = [
        ['before phases', rung.snapshots.before?.process?.hwmKb], ['backend', rung.backend.end?.process?.hwmKb],
        ['query', rung.query.memory?.after?.hwmKb], ['writes', rung.writes.end?.process?.hwmKb], ['after phases', rung.snapshots.after?.process?.hwmKb],
      ].filter(([, value]) => value !== undefined).map(([label, value]) => `${label} ${num(value / 1024)}`).join(', ')
      rows.push([
        run.name, num(rung.rung), phases || NOT_MEASURED, peakHwmKb(rung) === undefined ? NOT_MEASURED : pctText((peakHwmKb(rung) * 1024) / limit),
        heap === undefined ? NOT_MEASURED : mibText(heap), oldGen === undefined ? NOT_MEASURED : mibText(oldGen), gcShare(rung) === undefined ? NOT_MEASURED : pctText(gcShare(rung), 1),
        app ? `${num(app.cpuMean)}% / ${num(app.cpuPeak)}%` : NOT_MEASURED, pg ? `${num(pg.cpuMean)}% / ${num(pg.cpuPeak)}%` : NOT_MEASURED,
        telemetryMax(rung, 'poolPending') ?? NOT_MEASURED, rung.backend.end?.connections?.peakTotal ?? NOT_MEASURED,
        telemetryMax(rung, 'ledgerPeakBytes') === undefined ? NOT_MEASURED : `${mibText(telemetryMax(rung, 'ledgerPeakBytes'))} of ${mibText(LEDGER_BYTES)}`,
        telemetryMax(rung, 'ledgerSharedBytes') === undefined ? NOT_MEASURED : mibText(telemetryMax(rung, 'ledgerSharedBytes')),
        telemetryMax(rung, 'ledgerRefusals') ?? NOT_MEASURED, telemetryMax(rung, 'queryRefusals') ?? NOT_MEASURED,
        `${telemetryMax(rung, 'jqQueued') ?? NOT_MEASURED} / ${telemetryMax(rung, 'jqQuarantined') ?? NOT_MEASURED}`,
        serverErrorsPeak(rung),
        flags.logs ? `oom ${flags.logs.outOfMemory}, pool ${flags.logs.poolAcquireTimeout}, stmt ${flags.logs.statementTimeout}, deadline ${flags.logs.responseDeadline}, errors ${flags.logs.errorRecords ?? NOT_MEASURED}, unhandled ${flags.logs.unhandledException ?? NOT_MEASURED}` : NOT_MEASURED,
        `${flags.restartCount ?? NOT_MEASURED}${flags.oomKilled ? ' OOM-killed' : ''}`, withReasons(judged),
      ])
    }
  }
  lines.push(...table(['Run', 'Rung', 'VmHWM MiB by phase', 'Peak % of limit', 'Heap peak', 'Old-gen peak', 'GC share', 'App CPU mean / peak', 'PostgreSQL CPU mean / peak', 'pool.pending peak', 'Connections peak', 'Ledger peak', 'Shared workspace peak', 'Ledger refusals', 'Query refusals', 'jq queued / quarantined', '5xx (60 s window)', 'Log counts', 'Restarts', 'Verdict'], rows))
  if (rows.length === 0) lines.push(NOT_MEASURED)
  lines.push('', 'CPU is `docker stats` (100% = one core) over the back-end phase; the heap and old-gen peaks come from the telemetry history, so a quick run (no wait for the last 60-second bucket) shows them as not measured; the GC share is the GC time between the first and the last telemetry reading of the phase over the elapsed time.')
  lines.push(...serverErrorLines(runs))
  return lines
}

/** The load driver's 5xx answers (method, path, time, body) and the app log's errors with the first stack trace, per run. */
export function serverErrorLines(runs) {
  const lines = []
  for (const run of runs) {
    const answers = run.serverErrors ?? []
    const scan = run.finalLogScan ?? rungsOf(run).map((rung) => containerFlags(rung).logScan).filter(Boolean).at(-1)
    const logLines = renderLogScan(scan)
    if (answers.length === 0 && logLines.length === 0) continue
    lines.push('', `### Server errors: ${run.name}`, '')
    const total = run.serverErrorTotal?.total ?? answers.length
    if (total > answers.length) lines.push(`${total} 5xx answers in total; the first ${answers.length} are listed.`, '')
    for (const answer of answers) {
      const where = [answer.rung === undefined ? undefined : `rung ${num(answer.rung)}`, answer.phase, answer.id, answer.variant, answer.operation, answer.k === undefined ? undefined : `K=${answer.k}`].filter(Boolean).join(' ')
      lines.push(`- ${where}: ${answer.at} ${answer.method} ${answer.path} answered ${answer.status}: ${JSON.stringify(answer.body)}`)
    }
    if (logLines.length > 0) lines.push('', ...logLines)
  }
  return lines
}

// ---- where it breaks first ----------------------------------------------------------------------------------

export function breaksSection(runs) {
  const findings = orderFindings(runs.flatMap((run) => collectFindings(run)))
  const lines = ['## Where it breaks first', '']
  if (findings.length === 0) {
    lines.push('No judged cell reached "breaks" in these runs (thresholds: plan 3.8, `thresholds.mjs`).')
    return { lines, findings }
  }
  lines.push('Ordered by rung, then surface; each row is the lowest concurrency at which the scenario broke.', '')
  lines.push(...table(['#', 'Rung', 'Run (profile)', 'Surface', 'Scenario', 'Symptom', 'The limit behind it'], findings.map((item, index) => [
    index + 1, `${num(item.rung)}${item.n !== undefined && item.n !== item.rung ? ` (N=${num(item.n)})` : ''}`, `${item.run} (${item.profile})`, item.surface, item.subject, item.symptom, item.limit,
  ])))
  return { lines, findings }
}

// ---- which cap binds where ----------------------------------------------------------------------------------

export function capsSection(runs) {
  const lines = ['## Which cap binds where', '']
  const rungs = runs.flatMap(rungsOf)
  const top = rungs.reduce((best, rung) => (!best || (rung.n ?? 0) > (best.n ?? 0) ? rung : best), undefined)
  const maxW = Math.max(0, ...rungs.map((rung) => workspaceBytes(rung) ?? 0))
  const bigBlueprint = rungs.map((rung) => ({ rung, big: largestBlueprint(rung) })).filter((entry) => entry.big).reduce((best, entry) => (!best || entry.big.count > best.big.count ? entry : best), undefined)
  const scopeRows = rungs.filter((rung) => rung.conformance.reconcile).map((rung) => `rung ${num(rung.rung)}: ${(rung.conformance.reconcile.health?.SCOPE_TOO_LARGE ?? 0)} SCOPE_TOO_LARGE`)
  const f3 = rungs.map((rung) => ({ rung, count: browserScenario(rung, 'F3')?.repetitions?.[0]?.extra?.listRequests?.count })).filter((entry) => entry.count !== undefined)
  const f4 = rungs.map((rung) => ({ rung, repetition: browserScenario(rung, 'F4')?.repetitions?.find((candidate) => !candidate.error) })).filter((entry) => entry.repetition)
  const rows = [
    ['Entities in total', `${num(MAX_ENTITIES_TOTAL)}`, top ? `largest rung N=${num(top.n)} (${pctText(top.n / MAX_ENTITIES_TOTAL)})` : NOT_MEASURED, top && top.n >= MAX_ENTITIES_TOTAL * 0.98 ? 'reached' : top ? 'not reached' : NOT_MEASURED],
    ['Entities per blueprint', `${num(MAX_ENTITIES_PER_BLUEPRINT)}`, bigBlueprint ? `largest: ${bigBlueprint.big.name} ${num(bigBlueprint.big.count)} at rung ${num(bigBlueprint.rung.rung)}` : NOT_MEASURED, bigBlueprint ? (bigBlueprint.big.count >= MAX_ENTITIES_PER_BLUEPRINT * 0.98 ? 'reached' : 'not reached') : NOT_MEASURED],
    [`Read line (one unshared whole-workspace read, 3 x W of the ledger)`, `${READ_LINE_LABEL} of W`, maxW ? `largest W ${mibText(maxW)} (${pctText(maxW / READ_LINE_BYTES)})` : NOT_MEASURED, maxW ? (maxW > READ_LINE_BYTES ? 'exceeded' : 'not reached') : NOT_MEASURED],
    ['Write cap (workspace document bytes)', '16 MiB of W', maxW ? `largest W ${mibText(maxW)} (${pctText(maxW / WRITE_CAP_BYTES)})` : NOT_MEASURED, maxW ? (maxW > WRITE_CAP_BYTES ? 'exceeded' : 'not reached') : NOT_MEASURED],
    ['Concurrent whole-workspace reads (ledger 64 MiB)', `floor(${READ_LINE_LABEL} / W) at once`, 'see P1 and the 429 columns of B10, B12', 'see Back end'],
    ['Scope cap (conformance, per rule scope)', '5,000 entities', scopeRows.length ? scopeRows.join('; ') : NOT_MEASURED, scopeRows.length ? (scopeRows.some((row) => !row.endsWith(' 0 SCOPE_TOO_LARGE')) ? 'binds' : 'not reached') : NOT_MEASURED],
    ['Record cap (`$rules` / `$violations`)', '200,000 records', largestReconcile(runs), 'not reached by the 90-rule stress pack (about 100,000 records)'],
    ['Aggregation / mirror fan-out', '1,000', runs.flatMap((run) => run.rungList.flatMap((rung) => rung.knownAnswers.filter((answer) => answer.check === 'aggregation'))).some((answer) => answer.cappedAtFanOut) ? 'a hub was capped' : (rungs.some((rung) => rung.knownAnswers.some((answer) => answer.check === 'aggregation' && answer.expected > 1000)) ? 'a hub above 1,000 matched its truth' : 'no hub above 1,000 at these rungs'), 'see O12'],
    ['Relation picker pool (2,000 per blueprint in pages of 100)', '2,000', f3.length ? f3.map((entry) => `rung ${num(entry.rung.rung)}: ${entry.count} list requests`).join('; ') : NOT_MEASURED, f3.length ? 'see O2' : NOT_MEASURED],
    ['Graph gate', '300 nodes', f4.length ? f4.map((entry) => `rung ${num(entry.rung.rung)}: ${entry.repetition.marker === 'gate' ? 'gate shown' : `${entry.repetition.extra?.drawn} drawn at open`}`).join('; ') : NOT_MEASURED, f4.length ? 'see O9, O10' : NOT_MEASURED],
  ]
  lines.push(...table(['Cap', 'Value', 'Measured', 'Verdict'], rows))
  return lines
}

function largestReconcile(runs) {
  const records = runs.flatMap((run) => run.rungList.map((rung) => rung.conformance.reconcile?.records).filter((value) => typeof value === 'number'))
  return records.length ? `largest reconcile: ${num(Math.max(...records))} records` : NOT_MEASURED
}

// ---- capacity statement -------------------------------------------------------------------------------------

/** The group label of a run: its profile, with the switches that change the numbers (a quick run never pools with a full one). */
export const groupOf = (run) => `${run.manifest?.profile ?? 'unknown'}${run.manifest?.conformance ? ', conformance on' : ''}${run.manifest?.cpus ? `, ${run.manifest.cpus} CPUs` : ''}${run.manifest?.quick ? ', quick' : ''}`

const STATEMENT_SURFACES = ['Back end', 'Query', 'Front end']

/** The judged cells of one rung for one surface at concurrency `k`, each with the label the statement names it by. */
function surfaceCells(rung, surface, k) {
  const cells = []
  if (surface === 'Back end') {
    for (const cell of rung.backend.cells) if (cell.k === k) cells.push({ label: `${cell.id} ${cell.variant}`, verdict: judgeBackendCell(cell).verdict })
    for (const triplet of rung.writes.triplets) if (triplet.k === k) cells.push({ label: `B17 ${triplet.operation}`, verdict: judgeWrite(triplet.summary).verdict })
    if (k === 1 && rung.import.wave) cells.push({ label: 'import', verdict: judgeImport(rung).verdict })
  } else if (surface === 'Query') {
    for (const cell of rung.query.cells) if (cell.concurrency === k) cells.push({ label: cell.template, verdict: judgeQueryCell(cell).verdict })
    for (const cell of rung.query.checks) if (cell.concurrency === k) cells.push({ label: 'check', verdict: judgeCheckCell(cell).verdict })
  } else if (k === 1) {
    for (const record of rung.browser.scenarios) cells.push({ label: record.id, verdict: judgeBrowserScenario(record).verdict })
  }
  return cells.filter((cell) => cell.verdict !== 'guard')
}

const RANK = { ok: 0, watch: 1, breaks: 2 }
const cite = (names) => (names.length > 3 ? `${names.slice(0, 3).join(', ')} +${names.length - 3}` : names.join(', '))

/**
 * Per profile group, surface and concurrency: the largest N up to which every judged cell (at that N and every smaller one)
 * is `ok` (comfortable) or not `breaks` (degraded), the first N with a `breaks`, and the cells that end each range.
 */
export function capacityStatement(runs) {
  const groups = new Map()
  for (const run of runs) {
    const key = groupOf(run)
    groups.set(key, [...(groups.get(key) ?? []), run])
  }
  const rows = []
  for (const [key, members] of groups) {
    for (const surface of STATEMENT_SURFACES) {
      for (const [label, k] of [['1', 1], ['5', 5], ['20', 20]]) {
        if (surface === 'Front end' && k !== 1) continue
        const byN = new Map()
        for (const run of members) {
          for (const rung of rungsOf(run)) {
            const cells = surfaceCells(rung, surface, k)
            if (cells.length > 0) byN.set(rung.n, [...(byN.get(rung.n) ?? []), ...cells])
          }
        }
        const ladder = [...byN.entries()].sort((a, b) => a[0] - b[0]).map(([n, cells]) => ({ n, cells, verdict: worst(...cells.map((cell) => cell.verdict)) }))
        if (ladder.length === 0) {
          rows.push([key, surface, label, NOT_MEASURED, NOT_MEASURED, NOT_MEASURED, 'none'])
          continue
        }
        const endOf = (limit) => {
          let last
          for (const step of ladder) {
            if (RANK[step.verdict] > limit) return { last, stop: step }
            last = step
          }
          return { last }
        }
        const comfortable = endOf(RANK.ok)
        const degraded = endOf(RANK.watch)
        // the cells that end a range: anything not `ok` ends the comfortable one, a `breaks` ends the degraded one
        const range = (end, limit) => {
          const upTo = end.last ? `N=${num(end.last.n)}` : `below N=${num(ladder[0].n)}`
          if (!end.stop) return `${upTo}, the largest measured`
          const names = [...new Set(end.stop.cells.filter((cell) => RANK[cell.verdict] > limit).map((cell) => cell.label))]
          return `${upTo} (${cite(names)} at N=${num(end.stop.n)})`
        }
        const broken = ladder.find((step) => step.verdict === 'breaks')
        rows.push([
          key, surface, label, range(comfortable, RANK.ok), range(degraded, RANK.watch),
          broken ? `N=${num(broken.n)} (${cite([...new Set(broken.cells.filter((cell) => cell.verdict === 'breaks').map((cell) => cell.label))])})` : 'not reached',
          ladder.map((step) => num(step.n)).join(', '),
        ])
      }
    }
  }
  return { rows }
}

export function statementSection(runs) {
  const lines = ['## Capacity statement', '']
  const { rows } = capacityStatement(runs)
  lines.push(...table(['Profile', 'Surface', 'K', 'Comfortable up to', 'Degraded up to', 'Broken from', 'Entity counts measured'], rows))
  if (rows.length === 0) lines.push(NOT_MEASURED)
  lines.push('', 'One row per surface and concurrency (Front end is measured with one user only). "Comfortable" means every judged cell of that surface at that concurrency, at that N and every smaller one, is `ok`; "degraded" means none is `breaks`; the cells in brackets are the ones that end the range, so one slow scenario reads as that scenario, not as the whole product. Quick runs (2-second cells) form their own group. A surface the runs did not measure cannot lower the verdict, so read the measured counts in the last column and the "not measured" cells above before quoting a figure.')
  return lines
}

// ---- beyond the cap -----------------------------------------------------------------------------------------

export function beyondSection(runs) {
  const lines = ['## Beyond the cap (25k, 50k): extrapolation from the slopes, and what would have to change', '']
  lines.push('As built, 25,000 and 50,000 entities cannot be loaded through the API (10,000 total, 2,000 per blueprint). What follows is arithmetic on the measured slopes, not a measurement.', '')
  const ctx = { runs }
  const series = bestSeries(ctx, (rung) => (workspaceBytes(rung) && rung.n ? workspaceBytes(rung) / rung.n : undefined), 1)
  const rows = []
  if (series) {
    const bytesPerEntity = series.points.at(-1).value
    for (const n of [10000, 25000, 50000]) {
      const w = bytesPerEntity * n
      rows.push([num(n), `${num(Math.round(bytesPerEntity))} B x N`, mibText(w), pctText(w / READ_LINE_BYTES), pctText(w / WRITE_CAP_BYTES), Math.floor(READ_LINE_BYTES / w) >= 1 ? `${Math.floor(READ_LINE_BYTES / w)} at once` : 'none: refused even for one user'])
    }
    lines.push(...table(['Entities', 'Bytes per entity (measured)', 'W', `% of the ${READ_LINE_LABEL} read line`, '% of the 16 MiB write cap', 'Whole-workspace reads admitted'], rows))
    lines.push('', `At ${num(Math.round(bytesPerEntity))} bytes per entity W reaches the read line at about ${num(Math.round(READ_LINE_BYTES / bytesPerEntity))} entities and the write cap at about ${num(Math.round(WRITE_CAP_BYTES / bytesPerEntity))}.`)
  } else lines.push(`${NOT_MEASURED}: no rung recorded W.`)
  lines.push('')
  const slopes = []
  for (const [label, pick] of [
    ['B10 entity graph K=1 p95', (rung) => backendCell(rung, 'B10', 'whole', 1)?.summary?.firstTry.p95],
    ['B12 Errors report K=1 p95', (rung) => backendCell(rung, 'B12', 'whole', 1)?.summary?.firstTry.p95],
    ['Q20 every-node query K=1 p95', (rung) => queryCell(rung, 'Q20', 1)?.p95],
    ['B1 list service K=1 p95', (rung) => backendCell(rung, 'B1', 'service', 1)?.summary?.firstTry.p95],
  ]) {
    const line = bestSeries(ctx, pick)
    if (!line) {
      slopes.push([label, NOT_MEASURED, NOT_MEASURED, NOT_MEASURED, NOT_MEASURED])
      continue
    }
    const g = growth(line)
    const perEntity = (g.last.value - g.first.value) / (g.last.n - g.first.n)
    const at = (n) => msText(Math.max(0, g.last.value + perEntity * (n - g.last.n)))
    slopes.push([label, `${msText(g.first.value)} at N=${num(g.first.n)} to ${msText(g.last.value)} at N=${num(g.last.n)}`, at(10000), at(25000), at(50000)])
  }
  let importLine = [NOT_MEASURED, NOT_MEASURED, NOT_MEASURED, NOT_MEASURED]
  for (const run of runs) {
    const list = rungsOf(run)
    const points = list.map((rung, index) => ({ n: waveMidpoint(list, index), value: waveMsPerDocument(rung) })).filter((point) => point.n > 0 && typeof point.value === 'number')
    if (points.length >= 2) {
      const g = growth({ points })
      const exponent = g.exponent ?? 1
      const at = (n) => msText(g.last.value * (n / g.last.n) ** exponent)
      importLine = [`${msText(g.first.value)} at N~${num(Math.round(g.first.n))} to ${msText(g.last.value)} at N~${num(Math.round(g.last.n))} (power ${exponent.toFixed(2)})`, at(10000), at(25000), at(50000)]
      break
    }
  }
  slopes.push(['Import ms per document (power-law fit)', ...importLine])
  lines.push(...table(['Series', 'Measured', 'At 10,000', 'At 25,000', 'At 50,000'], slopes))
  lines.push('', 'Linear extrapolation through the first and last rung of the widest run (a power law for the import); a series with a single rung has no slope and is not measured.', '',
    'What would have to change to hold 25,000 or 50,000 entities (the plan\'s decision D1; nothing here is built):',
    '- `MAX_ENTITIES_TOTAL` and `MAX_ENTITIES_PER_BLUEPRINT` (compile-time constants in `entities/Entity.kt`) go up.',
    '- the 64 MiB ledger (the read line is a third of it less 1 KiB a row, ' + READ_LINE_LABEL + ' at 10,000 entities) goes up together with `-Xmx` and the container limit, or whole-workspace reads stop decoding the whole workspace (a snapshot cache, O4), because W at 50,000 entities is above the read line at the typical profile.',
    '- the 16 MiB workspace write cap goes up with them, or payloads shrink.',
    '- the import needs a different shape than one transaction per document with a growing cost (O5): ingest alone is hours at the quadratic rate.',
    '- the SPA needs a folded or paged graph payload (O10, O11) and a layout that survives large graphs (O9).')
  return lines
}

// ---- predictions and candidates -----------------------------------------------------------------------------

export function predictionsSection(predictions) {
  const lines = ['## Predictions P1-P8: held or corrected', '']
  lines.push(...table(['#', 'Prediction', 'Verdict', 'Evidence'], predictions.map((entry) => [
    entry.id, entry.title, entry.verdict === 'corrected' ? '**corrected**' : entry.verdict, entry.evidence.join(' / '),
  ])))
  return lines
}

export function candidatesSection(candidates) {
  const lines = ['## Optimisation candidates O1-O19: verdict, evidence, suggested next step', '']
  lines.push(...table(['#', 'Hypothesis', 'Verdict', 'Evidence', 'Suggested next step'], candidates.map((entry) => [
    entry.id, entry.title, entry.verdict === 'confirmed' ? '**confirmed**' : entry.verdict, entry.evidence.join(' / '), entry.next,
  ])))
  lines.push('', 'The decision rule of each row is the plan\'s (section 7); "inconclusive" names the run that would settle it. A confirmed candidate is a separate piece of work, planned after this report.')
  return lines
}
