// Pure result summarising and markdown rendering for the capacity probe: the first probe's single report (`renderReport`) and the
// ontology ladder's capacity report (`renderCapacityReport`, plan section 6), which reads the artefact directories of one or more runs.

import { mkdirSync, writeFileSync } from 'node:fs'
import { dirname, isAbsolute, join, resolve } from 'node:path'
import { renderLogScan } from './app-log.mjs'
import { MAX_SERVER_ERRORS } from './server-errors.mjs'
import { loadRun } from './capacity-data.mjs'
import { candidates, predictions } from './capacity-claims.mjs'
import {
  beyondSection, backendSection, breaksSection, browserSection, candidatesSection, capsSection, conformanceSection, ingestSection,
  predictionsSection, querySection, serverSection, setupSection, statementSection, verdictSection, workspaceSection,
} from './capacity-sections.mjs'
import { fileURLToPath } from 'node:url'

/** `{ status, ms, bytes }` samples -> "200x8, 429x2" (numeric order, errors last). */
export function statusHistogram(samples) {
  const counts = new Map()
  for (const { status } of samples) counts.set(status, (counts.get(status) ?? 0) + 1)
  const rank = (status) => (typeof status === 'number' ? status : Number.POSITIVE_INFINITY)
  return [...counts.entries()]
    .sort(([a], [b]) => rank(a) - rank(b) || String(a).localeCompare(String(b)))
    .map(([status, count]) => `${status}x${count}`)
    .join(', ')
}

/** Nearest-rank percentile of a numeric list; `undefined` for an empty list. */
export function percentile(values, p) {
  if (values.length === 0) return undefined
  const sorted = [...values].sort((a, b) => a - b)
  return sorted[Math.min(sorted.length - 1, Math.max(0, Math.ceil(p * sorted.length) - 1))]
}

/** One table row's numbers: histogram, p50/max latency of every sample, KiB of the largest 200 body. */
export function summarize(samples) {
  const latencies = samples.map((sample) => sample.ms)
  const bodies = samples.filter((sample) => sample.status === 200).map((sample) => sample.bytes)
  return {
    statuses: statusHistogram(samples),
    p50: percentile(latencies, 0.5),
    max: latencies.length ? Math.max(...latencies) : undefined,
    kib: bodies.length ? Math.max(...bodies) / 1024 : undefined,
  }
}

/** Samples needed before a p99 means anything (plan 3.4). */
export const P99_MIN_SAMPLES = 200

const isSuccess = (status) => typeof status === 'number' && status >= 200 && status < 300
const rounded = (value) => (value === undefined ? undefined : Math.round(value * 10) / 10)

/**
 * One back-end cell (`runCell`'s `{ concurrency, samples, elapsedMs }`) in two views: what the first attempt
 * of each request saw (percentiles of first-try successes, the first-try status histogram and `429` share)
 * and what the user ends up with after the SPA's retries (failures, p95 of the time to success including the
 * waits). p99 only with 200 or more samples. `bytes` is the median decoded body of the answered successes.
 */
export function summarizeCell({ samples, elapsedMs, concurrency }) {
  const n = samples.length
  const firstOk = samples.filter((sample) => isSuccess(sample.firstStatus))
  const finalOk = samples.filter((sample) => isSuccess(sample.status))
  const firstMs = firstOk.map((sample) => sample.ms)
  const bodies = finalOk.map((sample) => sample.bytes)
  const encodings = [...new Set(finalOk.map((sample) => sample.encoding).filter(Boolean))]
  const failed = samples.filter((sample) => !isSuccess(sample.status))
  return {
    concurrency,
    n,
    firstTry: {
      statuses: statusHistogram(samples.map((sample) => ({ status: sample.firstStatus }))),
      ok: firstOk.length,
      share429: n ? samples.filter((sample) => sample.firstStatus === 429).length / n : 0,
      p50: rounded(percentile(firstMs, 0.5)),
      p95: rounded(percentile(firstMs, 0.95)),
      p99: n >= P99_MIN_SAMPLES ? rounded(percentile(firstMs, 0.99)) : undefined,
    },
    afterRetry: {
      statuses: statusHistogram(samples),
      failures: failed.length,
      failureShare: n ? failed.length / n : 0,
      retried: samples.filter((sample) => sample.retries > 0).length,
      timeToSuccessP95: rounded(percentile(finalOk.map((sample) => sample.totalMs), 0.95)),
    },
    requestsPerSecond: elapsedMs > 0 ? rounded((n / elapsedMs) * 1000) : undefined,
    bytes: bodies.length ? percentile(bodies, 0.5) : undefined,
    maxBytes: bodies.length ? Math.max(...bodies) : undefined,
    encoding: encodings.join(',') || 'identity',
    failureStatuses: [...new Set(failed.map((sample) => sample.status))],
  }
}

/** Extracts VmRSS / VmHWM (kB) from the text of /proc/<pid>/status. */
export function parseVmStatus(text) {
  const read = (key) => {
    const match = text.match(new RegExp(`^${key}:\\s+(\\d+)\\s*kB`, 'm'))
    return match ? Number(match[1]) : undefined
  }
  return { rssKb: read('VmRSS'), hwmKb: read('VmHWM') }
}

/** Lines of an app log naming a heap or Netty direct-buffer exhaustion. */
export function countMemoryErrors(text) {
  return text.split('\n').filter((line) => /OutOfMemoryError|OutOfDirectMemoryError/.test(line)).length
}

const mib = (kb) => (kb === undefined ? 'n/a' : `${(kb / 1024).toFixed(0)} MiB`)
const ms = (value) => (value === undefined ? 'n/a' : String(Math.round(value)))
const kib = (value) => (value === undefined ? 'n/a' : value.toFixed(0))

/**
 * Renders the whole probe result as markdown.
 * `cells`: [{ endpoint, concurrency, samples }]; `memory`: { before, after, restartCount, oomKilled }
 * (before/after are parseVmStatus results; `memoryErrors` is countMemoryErrors of the app log,
 * undefined when the log could not be read); `workspace`: { entities, files, notes } counts as reached.
 */
export function renderReport({ workspace, cells, memory }) {
  const lines = ['## Capacity probe', '']
  lines.push(`Workspace: ${workspace.entities} entities, ${workspace.files} catalog files.`)
  for (const note of workspace.notes ?? []) lines.push(`- ${note}`)
  lines.push('', '### Whole-workspace reads', '')
  lines.push('| Endpoint | Concurrency | Statuses | p50 ms | max ms | Payload KiB |')
  lines.push('|---|---:|---|---:|---:|---:|')
  for (const { endpoint, concurrency, samples } of cells) {
    const row = summarize(samples)
    lines.push(`| \`${endpoint}\` | ${concurrency} | ${row.statuses} | ${ms(row.p50)} | ${ms(row.max)} | ${kib(row.kib)} |`)
  }
  lines.push('', '### App process', '')
  lines.push('| | VmRSS | VmHWM |')
  lines.push('|---|---:|---:|')
  lines.push(`| before reads | ${mib(memory.before.rssKb)} | ${mib(memory.before.hwmKb)} |`)
  lines.push(`| after reads | ${mib(memory.after.rssKb)} | ${mib(memory.after.hwmKb)} |`)
  lines.push('', `Container restarts: ${memory.restartCount}${memory.oomKilled ? ' (OOM-killed)' : ''}`, '')
  lines.push(`App log lines with OutOfMemoryError / OutOfDirectMemoryError: ${memory.memoryErrors ?? 'n/a'}`, '')
  const failures = cells.flatMap(({ concurrency, samples }) => samples.filter((sample) => sample.failure).map((sample) => ({ concurrency, ...sample.failure })))
  if (failures.length > 0) {
    lines.push('### Server errors seen', '')
    if (failures.length > MAX_SERVER_ERRORS) lines.push(`${failures.length} 5xx answers in total; the first ${MAX_SERVER_ERRORS} are listed.`, '')
    for (const failure of failures.slice(0, MAX_SERVER_ERRORS)) lines.push(`- ${failure.at} K=${failure.concurrency} ${failure.method} ${failure.path} answered ${failure.status}: ${JSON.stringify(failure.body)}`)
    lines.push('')
  }
  const logLines = renderLogScan(memory.logScan)
  if (logLines.length > 0) lines.push('### App log', '', ...logLines, '')
  return lines.join('\n')
}

// ---- the ontology capacity report --------------------------------------------------------------------------

/** The date of a run set: the latest record time (so the same artefacts always render the same text), else the manifest start. */
function reportDate(runs) {
  const stamps = runs.flatMap((run) => [...run.events.map((event) => event.at), run.manifest?.startedAt]).filter((value) => typeof value === 'string')
  const latest = stamps.sort().at(-1)
  return latest ? latest.slice(0, 10) : 'unknown date'
}

/** Renders already loaded runs (`runFromRecords` / `loadRun`) as the capacity report markdown. */
export function renderCapacityReportFromRuns(runs) {
  if (runs.length === 0) throw new Error('the capacity report needs at least one artefact directory')
  const ctx = { runs }
  const claims = { predictions: predictions(ctx), candidates: candidates(ctx) }
  const breaks = breaksSection(runs)
  const commits = [...new Set(runs.map((run) => run.manifest?.commit).filter(Boolean).map((commit) => commit.slice(0, 7)))]
  const lines = [
    `# Toadie capacity report, ${reportDate(runs)}, build ${commits.length > 0 ? commits.join(', ') : 'unknown commit'}`, '',
    `Artefacts: ${runs.map((run) => run.name).join(', ')}. Every number below comes from those records; a cell the runs did not produce says so.`, '',
    ...verdictSection(runs, claims, breaks.findings), '',
    ...setupSection(runs), '',
    ...workspaceSection(runs), '',
    ...ingestSection(runs), '',
    ...backendSection(runs),
    ...querySection(runs),
    ...browserSection(runs),
    ...conformanceSection(runs), '',
    ...serverSection(runs), '',
    ...breaks.lines, '',
    ...capsSection(runs), '',
    ...statementSection(runs), '',
    ...beyondSection(runs), '',
    ...predictionsSection(claims.predictions), '',
    ...candidatesSection(claims.candidates), '',
  ]
  return lines.join('\n')
}

/** Renders the report of one or more artefact directories (the first is the primary run). */
export function renderCapacityReport(runDirs) {
  const dirs = Array.isArray(runDirs) ? runDirs : [runDirs]
  return renderCapacityReportFromRuns(dirs.map((dir) => loadRun(dir)))
}

/** Writes `capacity-report.md` into the first directory, or to `out`; returns the path. */
export function writeCapacityReport(runDirs, out) {
  const dirs = Array.isArray(runDirs) ? runDirs : [runDirs]
  const target = out ? (isAbsolute(out) ? out : resolve(out)) : join(resolve(dirs[0]), 'capacity-report.md')
  const markdown = renderCapacityReport(dirs)
  mkdirSync(dirname(target), { recursive: true })
  writeFileSync(target, markdown)
  return target
}

export function reportUsage() {
  return `Usage: npm run probe:report -- <artefact-dir>[,<artefact-dir>...] [--out file.md]

Renders the capacity report (plan section 6) from the artefact directories of one or more ontology probe runs
(events.jsonl + manifest.json, written by \`npm run probe:ontology\`). It only READS those files: it starts no
stack, calls no Docker and no URL, and touches no running project. The report is written to capacity-report.md
in the first directory, or to --out; it is also printed when --out is "-".`
}

export function parseReportArgs(argv) {
  if (argv.includes('--help') || argv.includes('-h')) return { help: true }
  const options = { dirs: [], out: undefined }
  for (let index = 0; index < argv.length; index += 1) {
    const argument = argv[index]
    if (argument === '--out' || argument === '--report') {
      if (argv[index + 1] === undefined) throw new Error(`${argument} needs a value\n\n${reportUsage()}`)
      if (argument === '--out') options.out = argv[index + 1]
      else options.dirs.push(...argv[index + 1].split(',').filter(Boolean))
      index += 1
    } else if (argument.startsWith('--')) {
      throw new Error(`Unknown option: ${argument}\n\n${reportUsage()}`)
    } else {
      options.dirs.push(...argument.split(',').filter(Boolean))
    }
  }
  if (options.dirs.length === 0) throw new Error(`name at least one artefact directory\n\n${reportUsage()}`)
  return options
}

export function reportMain(argv = process.argv.slice(2)) {
  const options = parseReportArgs(argv)
  if (options.help) {
    console.log(reportUsage())
    return
  }
  if (options.out === '-') {
    console.log(renderCapacityReport(options.dirs))
    return
  }
  console.log(`Wrote ${writeCapacityReport(options.dirs, options.out)}`)
}

// The report reads files only, so it keeps clear of stack.mjs (Docker orchestration): a local main check and message.
if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  try {
    reportMain()
  } catch (error) {
    console.error(String(error?.message ?? error))
    process.exitCode = 1
  }
}
