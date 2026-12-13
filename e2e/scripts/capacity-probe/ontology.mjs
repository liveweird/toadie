#!/usr/bin/env node
// The ontology capacity ladder (plan 3.3): one owned, disposable stack that grows through the rungs
// with a seeded, realistic org imported through the real API in timed batches, drift switched on for
// the measuring phases and off again before the next wave. This step runs the data side; the phases
// (backend, query, browser, writes) are modules exporting `run(ctx)` that later steps fill in.

import { createHash } from 'node:crypto'
import { appendFileSync, existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { isAbsolute, join, resolve } from 'node:path'
import { loadSamples } from '../graphql-smoke/orchestration.mjs'
import { READ_LINE_BYTES, READ_LINE_LABEL } from './capacity-data.mjs'
import { command, repositoryRoot } from '../graphql-smoke/support.mjs'
import { startConformance } from './conformance.mjs'
import { activeTotal, importDocuments } from './load.mjs'
import { appLogScan, appMemory, containerState } from './measure.mjs'
import {
  canonicalJson, DEFAULT_SHAPE, fillerBlueprints, generateOrg, mergeShape, planOrg, PROFILES, readSampleBlueprints, renderPlan,
  SOURCE_MODES,
} from './org.mjs'
import { percentile } from './report.mjs'
import { MAX_ENTITIES_TOTAL } from './replicate.mjs'
import { createServerErrorLog } from './server-errors.mjs'
import { createSession } from './session.mjs'
import {
  errorMessage, isMain, longLivedStarts, parseAppEnv, withOwnedStack,
} from './stack.mjs'

export const PHASE_NAMES = ['backend', 'query', 'browser', 'writes']
export const DEFAULT_RUNGS = [1000, 2500, 5000, 7500, 10000]
const SOURCE_URL_OF_BLUEPRINTS = 'https://git.example.com/acme/catalog/blob/main/ontology/blueprints.json'
const MAX_FILLERS = 185 // the registry holds 200 blueprints; the fifteen samples take their share

export function usage() {
  return `Usage: npm run probe:ontology -- [--rungs 1000,2500,5000,7500,10000] [--seed S] [--profile lean|typical|rich]
         [--sources none|mixed|all] [--shape file.json] [--conformance on|off] [--rules N]
         [--filler-blueprints N] [--phases backend,query,browser,writes] [--browser-scenarios F12,F13,F14]
         [--quick] [--cpus N] [--headed]
         [--out dir] [--keep] [--app-env KEY=VALUE]... [--use-image REF] [--print-plan]

Grows ONE owned, disposable Compose project (random toadie-cap-* name, its own image tag, volume and
loopback port) through the rungs with a seeded realistic ontology (the sample blueprints, an org of
services, systems, teams, users, APIs, resources, workloads and adoptions), importing every wave through
the real import API in timed batches of at most 200, then runs the measuring phases with four
reversible blueprint tightenings active so a known share of entities is stale. It accepts no URL,
project, namespace or volume, and never touches the long-lived stacks. --print-plan prints the rung
table, the realised bytes and the digest of the generated documents without Docker.

--use-image REF tags an already built local image of THIS checkout for the run instead of building
(the run owns only its own tag). --cpus N adds a CPU limit to the probe's app container only.
--app-env (repeatable) sets variables on the probe's own app container (keys are recorded, never values).
Artefacts (append-only JSON lines plus manifest.json) go under --out, default e2e/capacity-results/<id>/.`
}

function integer(name, value, minimum, maximum = Number.MAX_SAFE_INTEGER) {
  const parsed = Number(value)
  if (!Number.isInteger(parsed) || parsed < minimum || parsed > maximum) {
    throw new Error(`${name} needs an integer between ${minimum} and ${maximum}\n\n${usage()}`)
  }
  return parsed
}

export function parseArgs(argv) {
  if (argv.includes('--help') || argv.includes('-h')) return { help: true }
  const options = {
    rungs: DEFAULT_RUNGS, seed: 'toadie-capacity', profile: 'typical', sources: 'mixed', shape: undefined,
    conformance: false, rules: 24, fillerBlueprints: 0, phases: PHASE_NAMES, quick: false, cpus: undefined, headed: false,
    out: undefined, keep: false, appEnv: Object.create(null), useImage: undefined, printPlan: false,
  }
  const flags = { '--keep': 'keep', '--quick': 'quick', '--headed': 'headed', '--print-plan': 'printPlan' }
  for (let index = 0; index < argv.length; index += 1) {
    const option = argv[index]
    const value = argv[index + 1]
    if (option in flags) options[flags[option]] = true
    else if (value === undefined) throw new Error(`Unknown or incomplete option: ${option}\n\n${usage()}`)
    else {
      index += 1
      switch (option) {
        case '--rungs':
          options.rungs = value.split(',').map((item) => integer('--rungs', item, 100))
          break
        case '--seed':
          if (value === '') throw new Error(`--seed needs a non-empty value\n\n${usage()}`)
          options.seed = value
          break
        case '--profile':
          if (!(value in PROFILES)) throw new Error(`--profile must be one of ${Object.keys(PROFILES).join(', ')}\n\n${usage()}`)
          options.profile = value
          break
        case '--sources':
          if (!SOURCE_MODES.includes(value)) throw new Error(`--sources must be one of ${SOURCE_MODES.join(', ')}\n\n${usage()}`)
          options.sources = value
          break
        case '--shape':
          options.shape = value
          break
        case '--conformance':
          if (!['on', 'off'].includes(value)) throw new Error(`--conformance must be on or off\n\n${usage()}`)
          options.conformance = value === 'on'
          break
        case '--rules':
          options.rules = integer('--rules', value, 0, 1000)
          break
        case '--filler-blueprints':
          options.fillerBlueprints = integer('--filler-blueprints', value, 0, MAX_FILLERS)
          break
        case '--phases': {
          const phases = value === '' ? [] : value.split(',')
          for (const phase of phases) if (!PHASE_NAMES.includes(phase)) throw new Error(`--phases names ${PHASE_NAMES.join(', ')}\n\n${usage()}`)
          options.phases = phases
          break
        }
        case '--browser-scenarios':
          if (!/^F[1-9]\d*(,F[1-9]\d*)*$/.test(value)) throw new Error('--browser-scenarios needs comma-separated scenario IDs')
          options.browserScenarios = value.split(',')
          break
        case '--cpus': {
          const cpus = Number(value)
          if (!(cpus > 0 && cpus <= 64)) throw new Error(`--cpus needs a number between 0 and 64\n\n${usage()}`)
          options.cpus = cpus
          break
        }
        case '--out':
          options.out = value
          break
        case '--app-env':
          parseAppEnv(options.appEnv, value, usage)
          break
        case '--use-image':
          if (!/^[A-Za-z0-9][A-Za-z0-9_.:/@-]*$/.test(value)) throw new Error(`--use-image needs a local image reference\n\n${usage()}`)
          options.useImage = value
          break
        default:
          throw new Error(`Unknown or incomplete option: ${option}\n\n${usage()}`)
      }
    }
  }
  if (options.browserScenarios && !options.phases.includes('browser')) throw new Error('--browser-scenarios requires the browser phase')
  for (let index = 1; index < options.rungs.length; index += 1) {
    if (options.rungs[index] <= options.rungs[index - 1]) throw new Error(`--rungs must be strictly ascending\n\n${usage()}`)
  }
  return options
}

/** Everything that needs no Docker: blueprints, shape, plan and the generated org. */
export function prepare(options, root) {
  const blueprints = readSampleBlueprints(root)
  const shape = options.shape ? mergeShape(JSON.parse(readFileSync(resolve(options.shape), 'utf8'))) : DEFAULT_SHAPE
  const fillers = options.fillerBlueprints > 0 ? fillerBlueprints(options.fillerBlueprints, blueprints, options.seed) : { blueprints: [], entities: [] }
  const plan = planOrg({
    rungs: options.rungs, shape,
    caps: { total: MAX_ENTITIES_TOTAL, perBlueprint: 2000, reserve: 50 + fillers.entities.length },
  })
  const org = generateOrg({ blueprints, plan, seed: options.seed, profile: options.profile, sources: options.sources })
  return { blueprints, shape, plan, org, fillers }
}

const mib = (bytes) => (bytes / 1048576).toFixed(2)

/** The `--print-plan` text: the rung table with realised bytes, the totals and the digest. */
export function renderPrepared({ plan, org }, options) {
  const lines = [`## Ontology plan (seed ${org.seed}, profile ${org.profile}, sources ${org.sources})`, '']
  lines.push(renderPlan(plan, [
    ['W MiB', (rung) => mib(org.truth.rungs[rung.index].bytes)],
    [`% of ${READ_LINE_LABEL}`, (rung) => `${(org.truth.rungs[rung.index].bytes / READ_LINE_BYTES * 100).toFixed(0)}`],
    ['stale', (rung) => String(org.truth.rungs[rung.index].stale.total)],
  ]))
  lines.push('', `Documents: ${org.stats.entities} valid + ${org.invalid.length} deliberately invalid, ${org.stats.batches} batches of at most 200`)
  lines.push(`Average ${org.stats.averageBytes.toFixed(0)} bytes per entity; ${org.stats.relationValues} relation values, about ${org.stats.graphEdges} graph edges`)
  if (options.fillerBlueprints > 0) lines.push(`Filler blueprints: ${options.fillerBlueprints} (imported before the ladder)`)
  lines.push(`Digest of the document stream: ${org.digest}`)
  return lines.join('\n')
}

function artefacts(directory) {
  mkdirSync(directory, { recursive: true })
  const events = join(directory, 'events.jsonl')
  const manifest = join(directory, 'manifest.json')
  if (existsSync(manifest)) throw new Error('the output directory already holds a run (manifest.json); pick another --out')
  return {
    directory,
    record(type, data = {}) {
      appendFileSync(events, `${JSON.stringify({ type, at: new Date().toISOString(), ...data })}\n`)
    },
    writeManifest(data) {
      writeFileSync(manifest, `${JSON.stringify(data, null, 2)}\n`)
    },
  }
}

/** Per-blueprint document counts of the rows that are meant to be stored. */
function blueprintMix(batch) {
  const mix = {}
  batch.documents.forEach((document, index) => {
    if (batch.expect[index] === 'CREATED') mix[document.blueprint] = (mix[document.blueprint] ?? 0) + 1
  })
  return mix
}

const SNAPSHOT_SQL = `
select 'active|' || count(*) || '|' || coalesce(sum(octet_length(document) + coalesce(octet_length(team), 0)), 0)
  || '|' || coalesce(sum(octet_length(synced_content)), 0) from entities where not marked_as_deleted
union all select 'size|' || relname || '|' || pg_total_relation_size(oid) from pg_class
  where relname in ('entities', 'entity_events', 'blueprints') and relkind = 'r'
union all select 'size|database|' || pg_database_size('toadie')`

/** W (the workspace document bytes the server budgets), the sync-baseline bytes and the table sizes, read in the probe's own PostgreSQL. */
export async function databaseSnapshot(container) {
  const { stdout } = await command('docker', ['exec', container, 'psql', '-U', 'toadie', '-d', 'toadie', '-At', '-c', SNAPSHOT_SQL], { timeout: 60_000 })
  const snapshot = { sizes: {} }
  for (const line of stdout.trim().split('\n')) {
    const [kind, first, second, third] = line.split('|')
    if (kind === 'active') Object.assign(snapshot, { activeEntities: Number(first), workspaceBytes: Number(second), syncBaselineBytes: Number(third) })
    else if (kind === 'size') snapshot.sizes[first] = Number(second)
  }
  return snapshot
}

async function setup({ session, options, prepared, stack, record, log, baseUrl }) {
  const { root, temp, password } = stack
  // The hierarchies dictionary gains `deployment` (what blueprints/load.sh ensures before any blueprint names it).
  const dictionary = (await session.get('/api/v1/dictionaries/hierarchies')).json().items
  const wanted = [...dictionary]
  for (const value of ['composition', 'deployment']) if (!wanted.some((item) => item.value === value)) wanted.push({ value, isDefault: false })
  if (wanted.length !== dictionary.length) await session.put('/api/v1/dictionaries/hierarchies', { items: wanted }, { expected: [204] })

  const importBlueprints = async (documents, label) => {
    const body = { documents, replaceExisting: true }
    if (options.sources !== 'none') body.sourceUrl = SOURCE_URL_OF_BLUEPRINTS
    const response = await session.post('/api/v1/blueprints/import', body)
    const rows = response.json().results
    const statuses = {}
    for (const row of rows) statuses[row.status] = (statuses[row.status] ?? 0) + 1
    const bad = rows.filter((row) => !['CREATED', 'UPDATED'].includes(row.status))
    record('setup-blueprints', { label, documents: documents.length, ms: Math.round(response.ms), statuses })
    if (bad.length > 0) {
      throw new Error(`blueprint import (${label}) left ${bad.length} rows unstored: ${bad.slice(0, 3).map((row) => `${row.identifier} ${row.status} ${String(row.message ?? '').slice(0, 120)}`).join('; ')}`)
    }
    log(`  blueprints (${label}): ${documents.length} in ${Math.round(response.ms)} ms, ${JSON.stringify(statuses)}`)
  }
  await importBlueprints(prepared.blueprints, 'samples')
  if (prepared.fillers.blueprints.length > 0) {
    await importBlueprints(prepared.fillers.blueprints, 'filler')
    const imported = await importDocuments({
      baseUrl: baseUrl(), token: await session.token(), onServerError: session.serverErrors.capture, path: '/api/v1/entities/import', field: 'documents', documents: prepared.fillers.entities,
    })
    record('setup-filler-entities', { documents: prepared.fillers.entities.length, counts: imported.counts, failures: imported.failures })
  }
  for (const area of ['queries', 'mapping']) {
    try {
      // loadSamples claims `<temp>/bin` for its curl shim, so every call gets a directory of its own.
      const areaTemp = join(temp, `samples-${area}`)
      mkdirSync(areaTemp, { mode: 0o700 })
      await loadSamples({ root, temp: areaTemp, baseUrl: baseUrl(), password, areas: [area], extraEnv: { TOADIE_SOURCE_BASE: '' } })
      record('setup-samples', { area, status: 'loaded' })
    } catch (error) {
      record('setup-samples', { area, status: 'failed', message: errorMessage(error).slice(0, 300) })
      log(`  sample ${area}: failed (${errorMessage(error).slice(0, 120)}); continuing`)
    }
  }
}

/** PUTs the tightened (`on`) or original (`off`) blueprint documents; the PUT replaces the document, so the source reference is sent again. */
async function applyDrift({ session, org, options, state, on, record, log }) {
  const edits = on ? org.drift.on : org.drift.off
  if (state.ids === undefined) {
    const list = (await session.get('/api/v1/blueprints?pageSize=100')).json().items
    state.ids = Object.fromEntries(list.map((blueprint) => [blueprint.identifier, blueprint.id]))
  }
  const results = []
  for (const { identifier, document } of edits) {
    const body = options.sources !== 'none' ? { ...document, sourceUrl: SOURCE_URL_OF_BLUEPRINTS } : document
    const response = await session.put(`/api/v1/blueprints/${state.ids[identifier]}`, body, { expected: [200, 204] })
    results.push({ identifier, status: response.status, ms: Math.round(response.ms) })
  }
  record('drift', { on, results })
  log(`  drift ${on ? 'on' : 'off'}: ${edits.map((edit) => edit.identifier).join(', ')}`)
}

/** Rows of a blueprint's list carrying findings: the stale entities the drift made. */
async function countStale(session, blueprint) {
  let stale = 0
  let total = 0
  for (let page = 1; ; page += 1) {
    const body = (await session.get(`/api/v1/entities?blueprint=${encodeURIComponent(blueprint)}&page=${page}&pageSize=100&sort=identifier`)).json()
    for (const row of body.items) if ((row.findings ?? []).length > 0) stale += 1
    total = body.total
    if (page * 100 >= total) return { stale, total }
  }
}

async function importWave({ session, wave, org, baseUrl, record, log, rung }) {
  const batchRows = []
  const started = performance.now()
  let unexpected = 0
  let deliberate = {}
  const failures = []
  // Planner-only dry run of the wave's first batch, compared with the real run of the same batch afterwards.
  const first = wave.batches[0]
  const dry = await importDocuments({
    baseUrl: baseUrl(), token: await session.token(), onServerError: session.serverErrors.capture, path: '/api/v1/entities/import', field: 'documents',
    documents: first.documents, expected: first.expect, sourceUrl: first.sourceUrl, check: true,
    onBatch: (info) => record('import-check', { rung: rung.requested, wave: wave.index, ...info, batch: first.index }),
  })
  for (const batch of wave.batches) {
    const result = await importDocuments({
      baseUrl: baseUrl(), token: await session.token(), onServerError: session.serverErrors.capture, path: '/api/v1/entities/import', field: 'documents',
      documents: batch.documents, expected: batch.expect, sourceUrl: batch.sourceUrl,
      onBatch: (info) => {
        const row = { rung: rung.requested, wave: wave.index, batch: batch.index, ...info, blueprints: blueprintMix(batch), sourced: Boolean(batch.sourceUrl) }
        batchRows.push(row)
        record('import-batch', row)
      },
    })
    unexpected += result.unexpected
    for (const [status, count] of Object.entries(result.deliberate)) deliberate[status] = (deliberate[status] ?? 0) + count
    failures.push(...result.failures)
    if (result.refused) throw new Error(`the server refused a create at rung ${rung.requested}: ${result.refused}`)
    if (result.unexpected > 0) log(`  batch ${batch.index}: ${result.unexpected} unexpected rows (${result.failures[0] ?? ''})`)
  }
  const seconds = (performance.now() - started) / 1000
  const documents = wave.batches.reduce((sum, batch) => sum + batch.documents.length, 0)
  const latencies = batchRows.map((row) => row.ms)
  const summary = {
    rung: rung.requested, wave: wave.index, documents, batches: batchRows.length, seconds: Number(seconds.toFixed(2)),
    documentsPerSecond: Number((documents / seconds).toFixed(1)), batchP50: Math.round(percentile(latencies, 0.5) ?? 0),
    batchMax: Math.round(Math.max(...latencies)), unexpected, deliberate, failures: failures.slice(0, 5),
    checkParity: JSON.stringify(dry.counts) === JSON.stringify(batchRows[0] ? batchRows[0].statuses : {}),
  }
  record('import-wave', summary)
  log(`  wave ${wave.index + 1}: ${documents} documents in ${summary.seconds} s (${summary.documentsPerSecond}/s), batch p50 ${summary.batchP50} ms, max ${summary.batchMax} ms, unexpected ${unexpected}, deliberate ${JSON.stringify(deliberate)}`)
  return summary
}

/** One 200-document batch of already stored entities re-imported twice: without replaceExisting (EXISTS), then with (UPDATED). */
async function reimportPaths({ session, wave, baseUrl, record, log, rung }) {
  const batch = [...wave.batches].sort((a, b) => b.documents.length - a.documents.length)[0]
  const documents = batch.documents.filter((_, index) => batch.expect[index] === 'CREATED')
  const run = async (replaceExisting) => {
    const timings = []
    const result = await importDocuments({
      baseUrl: baseUrl(), token: await session.token(), onServerError: session.serverErrors.capture, path: '/api/v1/entities/import', field: 'documents', documents,
      sourceUrl: batch.sourceUrl, replaceExisting, onBatch: (info) => timings.push(info),
    })
    return { counts: result.counts, ms: Math.round(timings[0].ms), documents: documents.length }
  }
  const exists = await run(false)
  const updated = await run(true)
  record('reimport', { rung: rung.requested, exists, updated })
  log(`  re-import ${documents.length}: EXISTS path ${exists.ms} ms ${JSON.stringify(exists.counts)}; UPDATED path ${updated.ms} ms ${JSON.stringify(updated.counts)}`)
}

async function runRung({
  rung, org, options, session, stack, record, log, baseUrl, setBaseUrl, driftState, phases, fillerEntities, conformance,
}) {
  const wave = org.waves[rung.index]
  const truth = org.truth.rungs[rung.index]
  session.serverErrors.scope({ rung: rung.requested, phase: 'ladder' })
  log(`Rung ${rung.requested} (${rung.total} entities planned, ${truth.stale.total} stale under drift)`)
  if (rung.index > 0) await applyDrift({ session, org, options, state: driftState, on: false, record, log })

  const importSummary = await importWave({ session, wave, org, baseUrl, record, log, rung })
  await reimportPaths({ session, wave, baseUrl, record, log, rung })
  const total = await activeTotal(baseUrl(), await session.token(), '/api/v1/entities')
  const expectedTotal = rung.total + fillerEntities
  record('rung-total', { rung: rung.requested, expected: expectedTotal, actual: total })
  if (total !== expectedTotal) log(`  total ${total} differs from the plan (${expectedTotal})`)

  await applyDrift({ session, org, options, state: driftState, on: true, record, log })
  const [restarted] = await stack.deployment.restart()
  setBaseUrl(restarted)
  session.forget()
  log('  app restarted (cold JVM)')
  if (conformance) await conformance.afterRestart({ rung, last: rung.index === org.waves.length - 1 })

  const before = { database: await databaseSnapshot(stack.names.postgres), process: await appMemory(stack.names.app) }
  record('snapshot', { rung: rung.requested, when: 'before-phases', ...before })
  log(`  W = ${mib(before.database.workspaceBytes)} MiB (${(before.database.workspaceBytes / READ_LINE_BYTES * 100).toFixed(0)}% of the ${READ_LINE_LABEL} read line), ${before.database.activeEntities} active entities`)

  // Known answer: the drift made exactly the stale entities the generator counted (also settles that the PUT is accepted with entities present).
  for (const blueprint of ['service', 'api', 'dataset', 'resource']) {
    const found = await countStale(session, blueprint)
    record('known-answer', { rung: rung.requested, check: 'stale-by-list', blueprint, expected: truth.stale[blueprint], actual: found.stale, listed: found.total })
    log(`  stale ${blueprint}: ${found.stale} of ${found.total} (generator ${truth.stale[blueprint]})`)
  }

  const context = {
    session, stack, org, rung, options, record, log, baseUrl, names: stack.names, quick: options.quick, truth, setBaseUrl, conformance,
  }
  for (const phase of phases) {
    session.serverErrors.scope({ rung: rung.requested, phase: phase.name })
    await phase.run(context)
  }
  session.serverErrors.scope({ rung: rung.requested, phase: 'ladder' })

  const after = { database: await databaseSnapshot(stack.names.postgres), process: await appMemory(stack.names.app) }
  const state = await containerState(stack.names.app)
  const logScan = await appLogScan(stack.names.app)
  const { memoryErrors } = logScan
  record('snapshot', { rung: rung.requested, when: 'after-phases', ...after, restartCount: state.restartCount, oomKilled: state.oomKilled, memoryErrors, logScan })
  if (logScan.unhandled > 0) log(`  app log: ${logScan.unhandled} "Unhandled exception" records (first trace kept in the artefacts)`)
  return { importSummary, before, after, state, memoryErrors }
}

/**
 * The whole app log, read while the stack still exists (the owned stack is removed when the run ends, and a 500 with
 * nothing else to go on is then unexplainable): counts, the requests of the "Unhandled exception" records and the first
 * stack trace. Best effort: a failed read is a record, never a second failure.
 */
async function finalLogScan({ stack, record, log, serverErrors }) {
  const counted = serverErrors.summary()
  record('server-5xx-total', counted)
  if (counted.total > 0) log(`5xx answers seen by the probe: ${counted.total} (${counted.recorded} recorded as server-5xx)`)
  try {
    const logScan = await appLogScan(stack.names.app)
    record('log-scan', { when: 'final', logScan })
    log(`App log at the end: ${logScan.errorRecords} ERROR records, ${logScan.unhandled} "Unhandled exception" records`)
    if (logScan.firstUnhandled) log(`First unhandled exception (${logScan.firstUnhandled.at}):\n${logScan.firstUnhandled.lines.join('\n')}`)
  } catch (error) {
    record('log-scan', { when: 'final', error: errorMessage(error).slice(0, 200) })
    log(`App log at the end: not read (${errorMessage(error).slice(0, 120)})`)
  }
}

async function loadPhases(names) {
  const modules = { backend: './phase-backend.mjs', query: './phase-query.mjs', browser: './phase-browser.mjs', writes: './phase-writes.mjs' }
  return Promise.all(names.map((name) => import(modules[name])))
}

export async function main(argv = process.argv.slice(2)) {
  const options = parseArgs(argv)
  if (options.help) {
    console.log(usage())
    return
  }
  const root = repositoryRoot(import.meta.url)
  const prepared = prepare(options, root)
  if (options.printPlan) {
    console.log(renderPrepared(prepared, options))
    return
  }
  const phases = await loadPhases(options.phases)
  for (const phase of phases) phase.validateOptions?.(options)
  const appEnv = { TELEMETRY_SAMPLE_INTERVAL_SECONDS: '60', ...options.appEnv }
  if (options.conformance) appEnv.CONFORMANCE_ENABLED = 'true'
  console.log(`${renderPrepared(prepared, options)}\n`)
  const failures = []

  await withOwnedStack({ appEnv, cpus: options.cpus, keep: options.keep, useImage: options.useImage }, async (stack) => {
    const { id, deployment } = stack
    const directory = options.out ? (isAbsolute(options.out) ? options.out : resolve(options.out)) : join(root, 'e2e', 'capacity-results', id)
    const store = artefacts(directory)
    const log = (line) => { console.log(line) }
    const commit = await command('git', ['rev-parse', 'HEAD'], { cwd: root }).then(({ stdout }) => stdout.trim()).catch(() => 'unknown')
    const manifest = {
      id, startedAt: new Date().toISOString(), commit, seed: options.seed, profile: options.profile, sources: options.sources,
      rungs: options.rungs, phases: options.phases, quick: options.quick, conformance: options.conformance, rules: options.rules,
      fillerBlueprints: options.fillerBlueprints, browserScenarios: options.browserScenarios,
      cpus: options.cpus ?? null, memoryLimitBytes: stack.memoryBytes,
      appEnvKeys: Object.keys(appEnv), shapeDigest: createHash('sha256').update(canonicalJson(prepared.shape)).digest('hex'),
      documentDigest: prepared.org.digest, plan: prepared.plan.rungs.map(({ requested, total, counts }) => ({ requested, total, counts })),
      node: process.version, status: 'running',
    }
    store.writeManifest(manifest)
    const record = (type, data) => store.record(type, data)
    log(`Artefacts: ${directory}`)
    const serverErrors = createServerErrorLog({ record, log })
    // From here on, whatever throws, the app log is read before the owned stack is removed (a 500 explained only by it).
    try {

      let currentBase = (await deployment.targets())[0]
      const baseUrl = () => currentBase
      const setBaseUrl = (value) => { currentBase = value }
      const session = createSession({ baseUrl, password: deployment.password, serverErrors })
      const startedAt = performance.now()

      serverErrors.scope({ phase: 'setup' })
      log('Stage: setup (dictionary, blueprints, saved queries, conversion mapping)')
      await setup({ session, options, prepared, stack, record, log, baseUrl })
      // Rules are ACTIVE before the first wave is imported, the way an organisation that already uses conformance grows.
      const conformance = options.conformance
        ? await startConformance({ session, options, prepared, record, log, baseUrl, quick: options.quick })
        : undefined
      const driftState = {}
      const results = []
      for (const rung of prepared.plan.rungs) {
        const result = await runRung({
          rung, org: prepared.org, options, session, stack, record, log, baseUrl, setBaseUrl, driftState, phases,
          fillerEntities: prepared.fillers.entities.length, conformance,
        })
        results.push(result)
        if (result.importSummary.unexpected > 0) failures.push(`rung ${rung.requested}: ${result.importSummary.unexpected} unexpected import rows`)
        store.writeManifest({ ...manifest, status: 'running', completedRungs: results.length })
      }
      serverErrors.scope({ phase: 'teardown' })
      await applyDrift({ session, org: prepared.org, options, state: driftState, on: false, record, log })
      await conformance?.finish()
      const endStarts = await longLivedStarts()
      const unchanged = JSON.stringify(endStarts) === JSON.stringify(stack.startsBefore)
      record('long-lived-stacks', { before: stack.startsBefore, after: endStarts, unchanged })
      log(`Long-lived containers untouched: ${unchanged ? 'yes' : 'NO'} (${Object.keys(endStarts).length} observed)`)
      if (!unchanged) failures.push('a long-lived container changed its start time during the run')
      store.writeManifest({ ...manifest, status: failures.length === 0 ? 'complete' : 'complete-with-failures', failures, seconds: Math.round((performance.now() - startedAt) / 1000), completedRungs: results.length })
      log(`\nDone: ${results.length} rung(s), artefacts in ${directory}`)
      if (options.keep) log(`The stack is kept at ${baseUrl()} (sign in as the seeded admin); the removal commands follow.`)
    } finally {
      await finalLogScan({ stack, record, log, serverErrors })
    }
  })
  if (failures.length > 0) {
    console.error(`Run finished with problems:\n- ${failures.join('\n- ')}`)
    process.exitCode = 1
  }
}

if (isMain(import.meta.url)) {
  main().catch((error) => {
    console.error(errorMessage(error))
    if (!process.exitCode) process.exitCode = 1
  })
}
