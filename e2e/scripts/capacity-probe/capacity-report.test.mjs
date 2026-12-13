import assert from 'node:assert/strict'
import {
  cpSync, existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync,
} from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { scanLogText } from './app-log.mjs'
import { loadRun, parseEvents, runFromRecords } from './capacity-data.mjs'
import {
  parseReportArgs, renderCapacityReport, renderCapacityReportFromRuns, reportUsage, writeCapacityReport,
} from './report.mjs'

// Fixture directories are trimmed real artefact lines (the 2026-12-04 R0 smoke, a full back-end/writes run, the browser phase with its
// layout failure and a conformance run with the query suite), with the raw samples cut to three. See fixtures/capacity-report/README.md.
const FIXTURES = fileURLToPath(new URL('./fixtures/capacity-report/', import.meta.url))
const RUN_A = join(FIXTURES, 'run-a')
const RUN_B = join(FIXTURES, 'run-b')
const report = renderCapacityReport([RUN_A, RUN_B])
const section = (text, heading) => {
  const start = text.indexOf(`\n## ${heading}`)
  assert.ok(start >= 0, `section ${heading} exists`)
  const next = text.indexOf('\n## ', start + 5)
  return text.slice(start, next < 0 ? undefined : next)
}

test('the report follows the section order of the plan template', () => {
  const headings = [...report.matchAll(/^## (.+)$/gm)].map((match) => match[1])
  assert.deepEqual(headings, [
    'Verdict in five lines', 'Setup', 'The workspace per rung', 'Ingest', 'Back end, per rung', 'Query language, per rung', 'Front end, per rung',
    'Conformance on against off', 'Server resources, per rung and phase', 'Where it breaks first', 'Which cap binds where', 'Capacity statement',
    'Beyond the cap (25k, 50k): extrapolation from the slopes, and what would have to change', 'Predictions P1-P8: held or corrected',
    'Optimisation candidates O1-O19: verdict, evidence, suggested next step',
  ])
  assert.match(report, /^# Toadie capacity report, 2026-12-04, build 149ec33, be3c0bf\n/)
})

test('the verdict lines come from the records: coverage, the first break, the cell tally, the server peak and the claim tally', () => {
  const verdict = section(report, 'Verdict in five lines')
  assert.match(verdict, /1\. \*\*Coverage\.\*\* 2 run\(s\), 3 rung\(s\), the largest at N=992/)
  assert.match(verdict, /2\. \*\*Breaks first\.\*\* Front end, F4 Entity graph \(no filter\), at rung 1,000 \(run-a\)/)
  assert.match(verdict, /3\. \*\*Cells\.\*\* \d+ ok, \d+ watch, 1 breaks/)
  assert.match(verdict, /4\. \*\*Server\.\*\* peak VmHWM \d+ MiB \(\d+% of the container limit/)
  assert.match(verdict, /5\. \*\*Claims\.\*\* Predictions P1-P8: \d+ held, \d+ corrected, \d+ not measured\. Candidates O1-O19: \d+ confirmed/)
})

test('the layout-worker failure of Show everything is a breaks cell with its failure class, first in "where it breaks first"', () => {
  const breaks = section(report, 'Where it breaks first')
  assert.match(breaks, /\| 1 \| 1,000 \(N=992\) \| run-a \(typical\) \| Front end \| F4 Entity graph \(no filter\) \| Show everything: layout-failed: layout worker error after 472 ms \(not the 30 s deadline\), 992 nodes \|/)
  const front = section(report, 'Front end, per rung')
  assert.match(front, /\| F4 Entity graph \(no filter\) \| measured .* \| \*\*breaks\*\* \(Show everything: layout-failed/)
  assert.match(front, /\*\*F4 Show everything breaks\*\*/)
  assert.match(front, /\| F4 \| Show everything \| 472 ms \| 0 ms \| layout-failed, drawn 0, of 992 \|/)
})

test('every prediction and every candidate has a row with a verdict, and the confirmed ones carry a next step', () => {
  const predictions = section(report, 'Predictions P1-P8: held or corrected')
  for (let index = 1; index <= 8; index += 1) assert.match(predictions, new RegExp(`\\| P${index} \\|.*\\| (held|\\*\\*corrected\\*\\*|not measured) \\|`))
  const candidates = section(report, 'Optimisation candidates O1-O19: verdict, evidence, suggested next step')
  for (let index = 1; index <= 19; index += 1) assert.match(candidates, new RegExp(`\\| O${index} \\|.*\\| (\\*\\*confirmed\\*\\*|dismissed|inconclusive) \\|`))
  assert.match(candidates, /\| O9 \|.*\| \*\*confirmed\*\* \|.*layout-failed.*\| Fix the layout worker failure/)
  assert.match(predictions, /\| P3 \|.*\| held \|.*B1 service K=1 p95 13\.4 ms at N=296 to 30\.7 ms at N=992/)
  assert.match(predictions, /\| P2 \|.*\| held \| run-a rung 300: W 0\.13 MiB .*the graph read for one user was answered/)
})

test('a cell the runs did not produce is written out, never blank: the conformance run has no back end or browser records', () => {
  assert.match(section(report, 'Back end, per rung'), /### run-b, rung 1,000 \(N=992\)\n\nnot measured: no back-end records at this rung \(phase `backend` was not requested\)/)
  assert.match(section(report, 'Front end, per rung'), /### run-b, rung 1,000 \(N=992\)\n\nnot measured: no browser records/)
  assert.match(section(report, 'Query language, per rung'), /### run-a, rung 1,000 \(N=992\)\n\nnot measured: no query records at this rung \(phase `query` was requested but produced nothing\)/)
  assert.match(section(report, 'Back end, per rung'), /\| B1 service \| 1 \| 27 ms \| 31 ms \| n<200 \(75\) \| 0% \| 0 of 75 \| 31 KiB gzip \| ok \|/)
  const server = section(report, 'Server resources, per rung and phase')
  assert.match(server, /\| run-b \| 1,000 \| before phases 208, query 351, after phases 351 \| 69% \| not measured \|/)
  for (const line of report.split('\n').filter((entry) => entry.startsWith('|'))) assert.doesNotMatch(line, /\| {2,}\||\|\s*\|/, `an empty cell in: ${line.slice(0, 120)}`)
})

test('the conformance section sets a run with the rules on against the run with them off', () => {
  const conformance = section(report, 'Conformance on against off')
  assert.match(conformance, /\| run-b \| 1,000 \| 9 ms \| 11 ms \(run-a\) \| 0\.80x \| 0\.3 s, 2851 records/)
  assert.match(conformance, /rule pack "standard": 24 rules pushed/)
  assert.match(conformance, /a label-less scope .* was accepted/)
})

test('the query table carries the outcome histograms, the budget columns and the shown graph', () => {
  const query = section(report, 'Query language, per rung')
  assert.match(query, /\| Template \| K \| p50 \| p95 \| p99 \| First-try outcomes \| After retries \| Budget hit rate \| Near budget \(1\.5 s\+\) \| Shown \| Payload \| Verdict \|/)
  assert.match(query, /Q20 Every node \| 1 \|.*3,880 edges/)
  assert.match(query, /Fixed cost of the query path: Q20 \(every node\) p95/)
})

test('the workspace table gives W against the read line and the 16 MiB write cap, and the edges of Q20', () => {
  const workspace = section(report, 'The workspace per rung')
  assert.match(workspace, /\| run-a \| 1,000 \| 992 \| workload 267, api_adoption 168, resource 135, service 108 \| 15 \| not recorded \| not measured \| 0\.46 MiB \| 3% \| 3% \|/)
  assert.match(workspace, /\| run-b \| 1,000 \| 992 \|.*\| 3,880 \(Q20\) \| 0\.46 MiB/)
})

test('the beyond-the-cap section extrapolates W, and says when a series has no slope', () => {
  const beyond = section(report, 'Beyond the cap (25k, 50k): extrapolation from the slopes, and what would have to change')
  assert.match(beyond, /\| 25,000 \| \d+ B x N \| 11\.\d+ MiB \| 6\d% \|/)
  assert.match(beyond, /\| Q20 every-node query K=1 p95 \| not measured \| not measured \|/)
  assert.match(beyond, /\| B10 entity graph K=1 p95 \| 20 ms at N=296 to 75 ms at N=992 \|/)
})

test('the capacity statement gives each surface its own range and names the cells that end it', () => {
  const statement = section(report, 'Capacity statement')
  assert.match(statement, /\| typical, quick \| Front end \| 1 \| below N=296 \(F4 at N=296\) \| N=296 \(F4 at N=992\) \| N=992 \(F4\) \| 296, 992 \|/)
  assert.match(statement, /\| typical, quick \| Back end \| 1 \| N=992, the largest measured \| N=992, the largest measured \| not reached \| 296, 992 \|/)
  assert.match(statement, /\| typical, conformance on, quick \| Back end \| 20 \| not measured \| not measured \| not measured \| none \|/)
  assert.doesNotMatch(statement, /\| typical, quick \| Front end \| 5 \|/)
})

test('the same artefacts always render the same report, and nothing renders as undefined, NaN or [object]', () => {
  assert.equal(renderCapacityReport([RUN_A, RUN_B]), report)
  assert.doesNotMatch(report, /undefined|NaN|\[object|Infinity/)
})

test('a report survives any single record type missing, with or without the manifest', () => {
  const a = loadRun(RUN_A)
  const b = loadRun(RUN_B)
  const types = [...new Set([...a.events, ...b.events].map((event) => event.type))]
  for (const type of ['none', ...types]) {
    for (const withManifest of [true, false]) {
      const rebuild = (run) => runFromRecords({ name: run.name, manifest: withManifest ? run.manifest : undefined, events: run.events.filter((event) => event.type !== type) })
      const text = renderCapacityReportFromRuns([rebuild(a), rebuild(b)])
      assert.doesNotMatch(text, /undefined|NaN|\[object|Infinity/, `without ${type}${withManifest ? '' : ' and the manifest'}`)
    }
  }
})

test('a single run renders without the run column, and a run stopped mid-write is reported, not fatal', () => {
  const dir = mkdtempSync(join(tmpdir(), 'cap-report-'))
  try {
    cpSync(RUN_A, dir, { recursive: true })
    const eventsFile = join(dir, 'events.jsonl')
    writeFileSync(eventsFile, `${readFileSync(eventsFile, 'utf8')}{"type":"backend-cell","rung":300,"id":"B1","va`)
    const manifestFile = join(dir, 'manifest.json')
    writeFileSync(manifestFile, JSON.stringify({ ...JSON.parse(readFileSync(manifestFile, 'utf8')), status: 'running', completedRungs: 1 }))
    const text = renderCapacityReport(dir)
    assert.match(text, /1 unreadable line\(s\) in events\.jsonl were skipped/)
    assert.match(text, /manifest status "running", 1 of 2 rungs completed/)
    assert.match(section(text, 'The workspace per rung'), /\| Rung \| N \| Largest blueprints \|/)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test('a missing events file is an error naming the directory; an unreadable line is only counted', () => {
  assert.throws(() => loadRun(join(FIXTURES, 'nowhere')), /no events\.jsonl in .*nowhere/)
  assert.deepEqual(parseEvents('{"type":"a"}\n\n{"type":'), { events: [{ type: 'a' }], bad: 1 })
  assert.throws(() => renderCapacityReportFromRuns([]), /at least one artefact directory/)
})

test('writeCapacityReport writes capacity-report.md into the first directory, or to --out', () => {
  const dir = mkdtempSync(join(tmpdir(), 'cap-report-'))
  try {
    cpSync(RUN_A, join(dir, 'a'), { recursive: true })
    cpSync(RUN_B, join(dir, 'b'), { recursive: true })
    const first = writeCapacityReport([join(dir, 'a'), join(dir, 'b')])
    assert.equal(first, join(dir, 'a', 'capacity-report.md'))
    assert.match(readFileSync(first, 'utf8'), /^# Toadie capacity report/)
    const custom = writeCapacityReport([join(dir, 'a')], join(dir, 'nested', 'out.md'))
    assert.equal(custom, join(dir, 'nested', 'out.md'))
    assert.ok(existsSync(custom))
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test('the command line takes directories as arguments or --report lists, --out, and refuses anything else', () => {
  assert.deepEqual(parseReportArgs(['a,b', 'c', '--out', 'x.md']), { dirs: ['a', 'b', 'c'], out: 'x.md' })
  assert.deepEqual(parseReportArgs(['--report', 'a,b']), { dirs: ['a', 'b'], out: undefined })
  assert.deepEqual(parseReportArgs(['--help']), { help: true })
  assert.throws(() => parseReportArgs([]), /name at least one artefact directory/)
  assert.throws(() => parseReportArgs(['a', '--out']), /--out needs a value/)
  assert.throws(() => parseReportArgs(['a', '--project', 'x']), /Unknown option: --project/)
  assert.match(reportUsage(), /only READS those files/)
})

test('5xx answers from every phase and the final app log scan are indexed and rendered with the first stack trace', async () => {
  const { serverErrorLines } = await import('./capacity-sections.mjs')
  const scan = scanLogText([
    "2026-12-04T10:00:01.000Z ERROR 'Unhandled exception while processing GET /api/v1/entities' : 0af7651916cd43dd8448eb211c80319c b9c7c989f97918e1 [scopeInfo: a:] {exception.stacktrace=\"x.Y: boom",
    '\tat a.B.c(B.kt:1)"}',
  ].join('\n'))
  const events = [
    { type: 'server-5xx', rung: 1000, phase: 'backend', id: 'B3', variant: 'common-token', k: 20, method: 'GET', path: '/api/v1/entities', at: '2026-12-04T10:00:01.040Z', status: 500, body: '{"status":500}' },
    { type: 'server-5xx', rung: 1000, phase: 'writes', id: 'B17', operation: 'update', k: 5, method: 'PUT', path: '/api/v1/entities/7', at: '2026-12-04T10:01:00.000Z', status: 503, body: '' },
    { type: 'server-5xx', phase: 'setup', method: 'POST', path: '/api/v1/blueprints/import', at: '2026-12-04T09:00:00.000Z', status: 500, body: 'x' },
    { type: 'server-5xx-total', rung: undefined, total: 120, recorded: 3 },
    { type: 'log-scan', at: '2026-12-04T10:05:00.000Z', when: 'final', logScan: scan },
  ]
  const run = runFromRecords({ name: 'run-x', events })
  assert.equal(run.serverErrors.length, 3, 'the answers of a stage with no rung are kept too')
  assert.equal(run.serverErrorTotal.total, 120)
  assert.equal(run.finalLogScan.unhandled, 1)
  run.rungList = [...run.rungs.values()].map((rung) => ({ ...rung, measured: true }))
  const text = serverErrorLines([run]).join('\n')
  assert.match(text, /### Server errors: run-x/)
  assert.match(text, /120 5xx answers in total; the first 3 are listed\./)
  assert.match(text, /- rung 1,000 backend B3 common-token K=20: 2026-12-04T10:00:01\.040Z GET \/api\/v1\/entities answered 500: "\{\\"status\\":500\}"/)
  assert.match(text, /- rung 1,000 writes B17 update K=5: 2026-12-04T10:01:00\.000Z PUT \/api\/v1\/entities\/7 answered 503/)
  assert.match(text, /- setup: 2026-12-04T09:00:00\.000Z POST \/api\/v1\/blueprints\/import answered 500/)
  assert.match(text, /First unhandled exception \(2026-12-04T10:00:01\.000Z\):/)
  assert.deepEqual(serverErrorLines([runFromRecords({ name: 'quiet', events: [] })]), [], 'nothing to say, nothing rendered')
})
