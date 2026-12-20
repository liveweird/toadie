// Reads the artefacts of an ontology probe run (`events.jsonl` + `manifest.json`, see ontology.mjs and the phase modules)
// into one indexed structure per run and per rung, so the capacity report can ask "what did rung 5,000 measure for B10 at
// K=5?" without scanning lines. Pure apart from `loadRun`, which only reads files: no Docker, no network, no writes.

import { existsSync, readFileSync } from 'node:fs'
import { basename, join, resolve } from 'node:path'

export const LEDGER_BYTES = 64 * 1048576
// Since 2.47.0 an unshared whole-workspace graph/Errors read (ENTITY_SHARED_WORKSPACE=false, or a team filter, since 2.49.0) reserves 3 x W (the skeleton ratio, ENTITY_SKELETON_ROW_RATIO; plus 8 x its largest row),
// so a single read is refused above this W: the ledger / 3, above the 16 MiB write cap. The conversion export does too since 2.75.0; a query
// that reads properties still reserves 8 x W.
// 2.47.0: rows are admitted at 3x their document plus a fixed 1 KiB each (ROW_OVERHEAD_BYTES), so the line is quoted at the
// 10,000-entity cap (an ASCII workspace; a predominantly non-Latin-1 one reads about 13.5 MiB, `.claude/docs/security.md`).
export const READ_LINE_BYTES = Math.floor((LEDGER_BYTES - 10000 * 1024) / 3)
export const READ_LINE_LABEL = `${(READ_LINE_BYTES / 1048576).toFixed(1)} MiB`
export const WRITE_CAP_BYTES = 16 * 1048576
export const MAX_ENTITIES_TOTAL = 10_000
export const MAX_ENTITIES_PER_BLUEPRINT = 2_000

/** Parses JSON lines; a line that does not parse (a run killed mid-write) is counted, never fatal. */
export function parseEvents(text) {
  const events = []
  let bad = 0
  for (const line of text.split('\n')) {
    if (line.trim() === '') continue
    try {
      events.push(JSON.parse(line))
    } catch {
      bad += 1
    }
  }
  return { events, bad }
}

const bucket = () => ({
  cells: [], scenarios: new Map(), groups: [], skipped: [],
})

function emptyRung(run, rung) {
  return {
    run,
    rung,
    recorded: false,
    plan: run.manifest?.plan?.find((entry) => entry.requested === rung),
    snapshots: {},
    import: { check: undefined, batches: [], wave: undefined, reimport: undefined, total: undefined },
    backend: { ...bucket(), start: undefined, history: undefined, end: undefined },
    writes: { triplets: [], windows: [], mixed: undefined, end: undefined, errors: [] },
    query: { preflight: undefined, cells: [], checks: [], memory: undefined, phase: undefined },
    browser: { environment: undefined, scenarios: [], throttled: [] },
    knownAnswers: [],
    conformance: { reconcile: undefined, results: undefined },
    drift: [],
  }
}

const sizeOf = (snapshot, table) => snapshot?.database?.sizes?.[table]

function absorb(rung, event) {
  rung.recorded = true
  switch (event.type) {
    case 'snapshot':
      rung.snapshots[event.when === 'before-phases' ? 'before' : 'after'] = event
      break
    case 'import-check': rung.import.check ??= event; break
    case 'import-batch': rung.import.batches.push(event); break
    case 'import-wave': rung.import.wave = event; break
    case 'reimport': rung.import.reimport = event; break
    case 'rung-total': rung.import.total = event; break
    case 'drift': rung.drift.push(event); break
    case 'known-answer': rung.knownAnswers.push(event); break
    case 'backend-start': rung.backend.start = event; break
    case 'backend-skipped': rung.backend.skipped.push(event); break
    case 'backend-cell': rung.backend.cells.push(event); break
    case 'backend-scenario': rung.backend.scenarios.set(`${event.id}/${event.variant}`, event); break
    case 'backend-group': rung.backend.groups.push(event); break
    case 'backend-history': rung.backend.history = event; break
    case 'backend-end': rung.backend.end = event; break
    case 'writes-triplet':
      if (event.error) rung.writes.errors.push(event)
      else rung.writes.triplets.push(event)
      break
    case 'writes-window': rung.writes.windows.push(event); break
    case 'writes-mixed': rung.writes.mixed = event; break
    case 'writes-end': rung.writes.end = event; break
    case 'query-preflight': rung.query.preflight = event; break
    case 'query-cell': (event.kind === 'check' ? rung.query.checks : rung.query.cells).push(event); break
    case 'query-memory': rung.query.memory = event; break
    case 'phase': if (event.phase === 'query') rung.query.phase = event; break
    case 'browser-environment': rung.browser.environment = event; break
    case 'browser-scenario': rung.browser.scenarios.push(event); break
    case 'browser-scenario-throttled': rung.browser.throttled.push(event); break
    case 'conformance-reconcile': rung.conformance.reconcile = event; break
    case 'conformance-results': rung.conformance.results = event; break
    default: break
  }
}

/** The active entity count a rung ended up with: the snapshot, the server's own total, else the plan. */
function entityCount(rung) {
  return rung.snapshots.before?.database?.activeEntities
    ?? rung.snapshots.after?.database?.activeEntities
    ?? rung.import.total?.actual
    ?? rung.plan?.total
}

/**
 * Indexes one run's records. `manifest` may be undefined (a run that died before writing it); the run is then
 * described by its records alone. Rungs are keyed by the requested rung size and listed ascending.
 */
export function runFromRecords({
  name, dir = undefined, manifest = undefined, events, badLines = 0,
}) {
  const run = {
    name, dir, manifest, badLines, events, rungs: new Map(), rungList: [], setup: { blueprintDocuments: 0, conformance: [], labelLess: undefined, filler: undefined }, longLived: undefined,
    serverErrors: [], serverErrorTotal: undefined,
  }
  for (const event of events) {
    // The 5xx answers belong to the run, whichever rung or stage they came from.
    if (event.type === 'server-5xx') { run.serverErrors.push(event); continue }
    if (event.type === 'server-5xx-total') { run.serverErrorTotal = event; continue }
    if (typeof event.rung === 'number') {
      if (!run.rungs.has(event.rung)) run.rungs.set(event.rung, emptyRung(run, event.rung))
      absorb(run.rungs.get(event.rung), event)
    } else if (event.type === 'setup-blueprints') {
      run.setup.blueprintDocuments += event.documents ?? 0
    } else if (event.type === 'setup-filler-entities') {
      run.setup.filler = event
    } else if (event.type === 'setup-conformance') {
      run.setup.conformance.push(event)
    } else if (event.type === 'conformance-label-less') {
      run.setup.labelLess = event
    } else if (event.type === 'long-lived-stacks') {
      run.longLived = event
    } else if (event.type === 'log-scan') {
      run.finalLogScan = event.logScan
    }
  }
  for (const entry of manifest?.plan ?? []) {
    if (!run.rungs.has(entry.requested)) run.rungs.set(entry.requested, emptyRung(run, entry.requested))
  }
  run.rungList = [...run.rungs.keys()].sort((a, b) => a - b).map((key) => run.rungs.get(key))
  for (const rung of run.rungList) {
    // a rung the plan lists but no record names was never reached: it is not measured, and its planned size is not a measurement
    rung.measured = rung.recorded === true
    rung.n = rung.measured ? entityCount(rung) : undefined
  }
  return run
}

/** Reads one artefact directory. A missing `events.jsonl` is an error; a missing manifest is not. */
export function loadRun(dir) {
  const path = resolve(dir)
  const eventsFile = join(path, 'events.jsonl')
  if (!existsSync(eventsFile)) throw new Error(`no events.jsonl in ${path}: is this a probe artefact directory?`)
  const { events, bad } = parseEvents(readFileSync(eventsFile, 'utf8'))
  const manifestFile = join(path, 'manifest.json')
  let manifest
  if (existsSync(manifestFile)) {
    try {
      manifest = JSON.parse(readFileSync(manifestFile, 'utf8'))
    } catch {
      manifest = undefined
    }
  }
  return runFromRecords({ name: basename(path), dir: path, manifest, events, badLines: bad })
}

// ---- lookups ------------------------------------------------------------------------------------------

/** The back-end cell of a scenario variant at K, or undefined. `variant` undefined matches any variant of the id. */
export function backendCell(rung, id, variant, k) {
  return rung.backend.cells.find((cell) => cell.id === id && (variant === undefined || cell.variant === variant) && cell.k === k)
}

/** Every back-end cell of the id (all variants, all K). */
export const backendCells = (rung, id) => rung.backend.cells.filter((cell) => cell.id === id)

export const queryCell = (rung, template, k) => rung.query.cells.find((cell) => cell.template === template && cell.concurrency === k)

export const browserScenario = (rung, id) => rung.browser.scenarios.find((scenario) => scenario.id === id)

export const knownAnswer = (rung, check) => rung.knownAnswers.filter((answer) => answer.check === check)

/** W (the workspace document bytes the server budgets) of the rung. */
export const workspaceBytes = (rung) => rung.snapshots.before?.database?.workspaceBytes ?? rung.backend.start?.database?.workspaceBytes

export const eventsBytes = (rung) => sizeOf(rung.snapshots.after, 'entity_events') ?? sizeOf(rung.snapshots.before, 'entity_events')
export const entitiesTableBytes = (rung) => sizeOf(rung.snapshots.after, 'entities') ?? sizeOf(rung.snapshots.before, 'entities')
export const databaseBytes = (rung) => sizeOf(rung.snapshots.after, 'database') ?? sizeOf(rung.snapshots.before, 'database')

/** Ms per document of the wave's batches that hold ONE blueprint (null when no such batch exists at the rung). */
export function msPerDocument(rung, blueprint) {
  let docs = 0
  let ms = 0
  for (const batch of rung.import.batches) {
    const names = Object.keys(batch.blueprints ?? {})
    if (blueprint === undefined ? true : names.length === 1 && names[0] === blueprint) {
      docs += batch.documents
      ms += batch.ms
    }
  }
  return docs > 0 ? ms / docs : undefined
}

/** Entities of the whole wave per millisecond, as ms per stored document over every batch. */
export function waveMsPerDocument(rung) {
  const wave = rung.import.wave
  if (!wave || wave.documents === 0) return undefined
  return (wave.seconds * 1000) / wave.documents
}

/** Midpoint of the entity counts a wave imported across: the "N" its per-document cost belongs to. */
export function waveMidpoint(rungs, index) {
  const before = index > 0 ? rungs[index - 1].n ?? rungs[index - 1].plan?.total ?? 0 : 0
  const after = rungs[index].n ?? rungs[index].plan?.total
  return after === undefined ? undefined : (before + after) / 2
}

/** The latest telemetry reading of the rung's back-end phase (the process-wide counters only grow). */
export function lastTelemetry(rung) {
  const groups = rung.backend.groups.filter((group) => group.telemetry && !group.telemetry.error)
  return groups.at(-1)?.telemetry
}

/** The maximum of a numeric telemetry field over every group reading of the rung's back-end phase. */
export function telemetryMax(rung, field) {
  const values = rung.backend.groups.map((group) => group.telemetry?.[field]).filter((value) => typeof value === 'number')
  return values.length > 0 ? Math.max(...values) : undefined
}

/** Per-series peak or total of a back-end history group (`memory`, `pressure`, `requests`, `jvm`). */
export function historySeries(rung, group, key) {
  return rung.backend.history?.history?.[group]?.series?.[key]
}

/** Sum of `total` over every series of a group whose key starts with `prefix` (GC counts and times are one series per collector). */
export function historyTotal(rung, group, prefix) {
  const series = rung.backend.history?.history?.[group]?.series
  if (!series) return undefined
  const matching = Object.entries(series).filter(([key]) => key.startsWith(prefix))
  if (matching.length === 0) return undefined
  return matching.reduce((sum, [, entry]) => sum + (entry.total ?? 0), 0)
}

/** The memory limit of a run's app container in bytes (the manifest records it; 512 MiB otherwise, the limit of the runs before 2.74.5). */
export const memoryLimitBytes = (run) => run.manifest?.memoryLimitBytes ?? 512 * 1048576

/** Highest VmHWM (kB) recorded anywhere in the rung: snapshots and every phase's end record. */
export function peakHwmKb(rung) {
  const values = [
    rung.snapshots.before?.process?.hwmKb, rung.snapshots.after?.process?.hwmKb, rung.backend.end?.process?.hwmKb,
    rung.writes.end?.process?.hwmKb, rung.query.memory?.after?.hwmKb, rung.query.memory?.before?.hwmKb,
  ].filter((value) => typeof value === 'number')
  return values.length > 0 ? Math.max(...values) : undefined
}

/** `{ restartCount, oomKilled, memoryErrors, logs, logScan }` from the rung's closing snapshot, falling back to the back-end end record. */
export function containerFlags(rung) {
  const after = rung.snapshots.after
  const end = rung.backend.end
  return {
    restartCount: after?.restartCount ?? end?.restartCount,
    oomKilled: after?.oomKilled ?? end?.oomKilled,
    memoryErrors: after?.memoryErrors,
    logs: end?.logs,
    logScan: after?.logScan,
  }
}

/** The largest per-blueprint count the plan holds at the rung (the 2,000 cap's neighbour). */
export function largestBlueprint(rung) {
  const entries = Object.entries(rung.plan?.counts ?? {})
  if (entries.length === 0) return undefined
  const [name, count] = entries.reduce((best, entry) => (entry[1] > best[1] ? entry : best))
  return { name, count }
}

/** Shared profile/seed of a run, with the documented defaults when the manifest is missing. */
export const profileOf = (run) => run.manifest?.profile ?? 'unknown'
