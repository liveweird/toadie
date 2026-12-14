// The `backend` phase of the ontology ladder (plan 3.4): the latency matrix B1-B16 against the rung's
// workspace, every scenario at K = 1, 5 and 20 requests in flight (core scenarios at K = 1 and 5 with
// `--quick`, in 2-second cells), plus the server-side signals of the window: telemetry, container CPU and
// memory, java VmRSS/VmHWM, the pool-wait evidence, log counts. It records; verdicts are the report's job.
// B17, B18 and the known-answer checks are the `writes` phase.
//
// The artefact lines, all `type`d JSON: `backend-start`, `backend-skipped` (a scenario with no anchor at the
// rung), `backend-cell` (one scenario at one K: the summary plus the raw samples as
// `[firstStatus, status, firstMs, totalMs, bytes]`), `backend-scenario` (the signals after all K of one
// variant), `backend-group` (telemetry after each B group), `backend-history` and `backend-end`. A 5xx answer is a
// `server-5xx` line of its own (server-errors.mjs), shared with the other phases.

import { setTimeout as delay } from 'node:timers/promises'
import { appMemory, containerState, httpSender, runCell, runSequence } from './measure.mjs'
import {
  cellSettings, identityOf, openSignals, roundMs, storedRows,
} from './phase-support.mjs'
import { summarizeCell } from './report.mjs'
import {
  anchorEntities, buildScenarios, freshDocuments, selectScenarios,
} from './scenarios.mjs'
import { databaseSnapshot, logCounts } from './signals.mjs'

export const name = 'backend'

const SETTLE_MS = 62_000
const HISTORY_GROUPS = ['memory', 'pressure', 'requests', 'jvm']
const compactSample = (sample) => [sample.firstStatus, sample.status, Math.round(sample.ms * 10) / 10, Math.round(sample.totalMs), sample.bytes]

/** A stored conversion mapping with no blocking finding (B13 answers 409 for one that has), or undefined. */
async function usableMapping(session) {
  try {
    const items = (await session.get('/api/v1/conversion-mappings')).json().items ?? []
    return items.find((item) => (item.findings ?? []).length === 0)?.id
  } catch {
    return undefined
  }
}

/** Everything the scenarios are built from, read through the real API (identities, workloads, a mapping, import documents). */
export async function prepareScenarios(ctx) {
  const { session, org, rung, truth } = ctx
  const identities = new Map()
  for (const wanted of anchorEntities(truth.anchors)) {
    const found = await identityOf(session, wanted.blueprint, wanted.identifier)
    if (found) identities.set(`${wanted.blueprint}/${wanted.identifier}`, found)
  }
  const workloads = await storedRows(session, 'workload', 2)
  const libraryCount = truth.counts.library ?? 0
  const templates = (org.entities.library ?? []).filter((entity) => entity.ordinal < libraryCount).map((entity) => entity.document)
  const firstBatch = org.waves[0]?.batches[0]
  const existing = firstBatch ? firstBatch.documents.filter((_, index) => firstBatch.expect[index] === 'CREATED').slice(0, 200) : []
  const built = buildScenarios({
    anchors: truth.anchors,
    lookup: (blueprint, identifier) => identities.get(`${blueprint}/${identifier}`),
    counts: truth.counts,
    workloads,
    documents: { fresh: freshDocuments(templates, 200, `cap-new-r${rung.requested}`), existing },
    mappingId: await usableMapping(session),
    conformance: ctx.options.conformance,
  })
  return { ...built, workloads }
}

export async function run(ctx) {
  const {
    session, options, record, log, baseUrl, names, rung,
  } = ctx
  const settings = cellSettings(options)
  const phaseStart = Date.now()
  const sinceIso = new Date(phaseStart).toISOString()
  const { scenarios: all, skipped } = await prepareScenarios(ctx)
  const scenarios = selectScenarios(all, { core: options.quick })
  for (const item of skipped) record('backend-skipped', { rung: rung.requested, ...item })
  const floor = { id: 'B0', variant: 'readyz', name: 'harness floor (/readyz)', kind: 'cell', core: true, ks: options.quick ? [1, 5] : [1, 5, 20], request: { method: 'GET', path: '/readyz' } }
  const plan = [floor, ...scenarios]
  const cellCount = plan.reduce((sum, scenario) => sum + scenario.ks.length, 0)
  log(`  phase ${name}: ${plan.length} scenario variants, ${cellCount} cells (${options.quick ? 'core, 2 s' : 'full, 6 s'} each), ${skipped.length} skipped`)

  const signals = openSignals({ session, names })
  try {
    const before = {
      telemetry: await signals.telemetry.current(), process: await appMemory(names.app), database: await databaseSnapshot(names.postgres),
    }
    record('backend-start', {
      rung: rung.requested, scenarios: plan.length, cells: cellCount, quick: Boolean(options.quick), settings, ...before,
      conformance: Boolean(options.conformance),
    })
    const token = () => session.token()
    let lastGroup
    const finishGroup = async (id) => {
      record('backend-group', { rung: rung.requested, group: id, telemetry: await signals.telemetry.current() })
    }
    for (const scenario of plan) {
      if (lastGroup !== undefined && lastGroup !== scenario.id) await finishGroup(lastGroup)
      lastGroup = scenario.id
      const from = Date.now()
      const cells = []
      for (const k of scenario.ks) {
        let cell
        try {
          if (scenario.kind === 'sequence') {
            cell = await runSequence({
              pages: scenario.pages,
              sendPage: (page) => httpSender({ baseUrl, token, path: scenario.path(page), timeout: 120_000 })(),
            })
          } else {
            cell = await runCell({ ...settings, concurrency: k, send: httpSender({ baseUrl, token, ...scenario.request }) })
          }
        } catch (error) {
          record('backend-cell', { rung: rung.requested, id: scenario.id, variant: scenario.variant, k, error: String(error.message).slice(0, 200) })
          continue
        }
        const summary = summarizeCell(cell)
        cells.push(summary)
        // Every 5xx answer (up to the run's cap) on its own `server-5xx` line, so it can be matched with the app log.
        for (const error of cell.samples.flatMap((sample) => sample.serverErrors ?? [])) {
          session.serverErrors.add({ id: scenario.id, variant: scenario.variant, name: scenario.name, k }, error)
        }
        record('backend-cell', {
          rung: rung.requested, id: scenario.id, variant: scenario.variant, name: scenario.name, k, kind: scenario.kind,
          stopped: cell.stopped, elapsedMs: roundMs(cell.elapsedMs), summary, samples: cell.samples.map(compactSample),
        })
      }
      const process = await appMemory(names.app).catch(() => undefined)
      record('backend-scenario', { rung: rung.requested, id: scenario.id, variant: scenario.variant, process, ...signals.window(from) })
      const line = cells.map((summary) => `K${summary.concurrency} p95 ${summary.firstTry.p95 ?? '-'} ms${summary.firstTry.share429 > 0 ? ` 429 ${(summary.firstTry.share429 * 100).toFixed(0)}%` : ''}${summary.afterRetry.failures > 0 ? ` FAIL ${summary.afterRetry.failures}` : ''}`).join(' | ')
      log(`    ${scenario.id} ${scenario.variant}: ${line}`)
    }
    if (lastGroup !== undefined) await finishGroup(lastGroup)

    // The window's trends: once per group at the end (the read API allows 30 requests a minute). The sampler
    // stores a bucket a minute (the probe sets TELEMETRY_SAMPLE_INTERVAL_SECONDS=60), so a full run waits one
    // interval for the last bucket; a quick run does not and its final bucket may be missing.
    if (!options.quick) await delay(SETTLE_MS)
    const history = {}
    for (const group of HISTORY_GROUPS) history[group] = await signals.telemetry.history(group, '24h', phaseStart)
    record('backend-history', { rung: rung.requested, from: phaseStart, history })
    const state = await containerState(names.app)
    const after = {
      process: await appMemory(names.app), database: await databaseSnapshot(names.postgres), restartCount: state.restartCount,
      oomKilled: state.oomKilled, logs: await logCounts(names.app, sinceIso), ...signals.window(phaseStart),
    }
    record('backend-end', { rung: rung.requested, seconds: Math.round((Date.now() - phaseStart) / 1000), ...after })
    log(`  phase ${name}: done in ${Math.round((Date.now() - phaseStart) / 1000)} s, VmHWM ${after.process?.hwmKb ?? '?'} kB, restarts ${state.restartCount}${state.oomKilled ? ' (OOM-killed)' : ''}, logs ${JSON.stringify(after.logs)}`)
    return { status: 'ok', cells: cellCount, skipped: skipped.length }
  } finally {
    await signals.close()
  }
}
