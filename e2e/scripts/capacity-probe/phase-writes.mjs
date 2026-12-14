// The `writes` phase of the ontology ladder (plan 3.3 steps 8-9): B17, the create/update/delete triplet on
// `library` at K = 1 and 5; B18, a REAL bulk change of 200 workloads while a K=5 loop reads a service list
// page and a single service; and the known-answer checks (reported, never fatal): the Errors report's stale
// count against the generator's, the hub aggregations against the truth (a mismatch above 1,000 exposes the
// silent fan-out cap), and the share of service rows missing a computed property at K=20 against K=1 (jq
// saturation). Everything it creates it deletes again; fifty entity slots stay free at the top rung.
//
// Artefact lines: `writes-triplet` (one op at one K: summary plus raw samples), `writes-mixed` (B18),
// `known-answer` and `writes-end`.

import { setTimeout as delay } from 'node:timers/promises'
import { appMemory, httpSender, runCell } from './measure.mjs'
import {
  cellSettings, identityOf, openSignals, roundMs, storedRows,
} from './phase-support.mjs'
import { summarizeCell } from './report.mjs'
import { bulkChangeBody, ENTITIES, withQuery } from './scenarios.mjs'
import { databaseSnapshot } from './signals.mjs'

export const name = 'writes'

/** Every status is an answer here: the verdict is the report's, a refused write is a data point. */
const ANY_STATUS = Array.from({ length: 500 }, (_, index) => 100 + index)
/** Entities a triplet creates at once; the top rung keeps fifty slots free. */
const TRIPLET_SIZE = 20
const compactSample = (sample) => [sample.firstStatus, sample.status, Math.round(sample.ms * 10) / 10, Math.round(sample.totalMs), sample.bytes]

/** A valid `library` document under a new identifier: the generator's first library when the rung holds one. */
export function libraryDocument(org, rung, identifier, revision = 0) {
  const template = org.entities.library?.[0]?.document
  const base = template ? structuredClone(template) : {
    blueprint: 'library', properties: { lifecycle: 'experimental', repository: 'https://git.example.com/acme/capacity-probe' }, relations: {},
  }
  delete base.team
  return { ...base, identifier, title: `Capacity write ${identifier} r${revision}` }
}

/** B17: create, update and delete `TRIPLET_SIZE` libraries at concurrency `k`, each operation its own timed cell. */
export async function writeTriplet({ ctx, k, tag }) {
  const { session, org, rung } = ctx
  const pool = []
  const live = new Map()
  let counter = 0
  const create = async () => {
    ctx.session.serverErrors?.detail({ id: 'B17', operation: 'create', k })
    counter += 1
    const identifier = `cap-w-${tag}-k${k}-${counter}`
    const response = await session.request(ENTITIES, { method: 'POST', body: libraryDocument(org, rung, identifier), expected: ANY_STATUS })
    if (response.status === 201) {
      const entry = { id: response.json().id, identifier, revision: 0 }
      pool.push(entry)
      live.set(entry.id, entry)
    }
    return { status: response.status, bytes: Buffer.byteLength(response.text) }
  }
  let updates = 0
  const update = async () => {
    ctx.session.serverErrors?.detail({ id: 'B17', operation: 'update', k })
    const target = pool[updates % pool.length]
    updates += 1
    target.revision += 1
    const response = await session.request(`${ENTITIES}/${target.id}`, {
      method: 'PUT', body: libraryDocument(org, rung, target.identifier, target.revision), expected: ANY_STATUS,
    })
    return { status: response.status, bytes: Buffer.byteLength(response.text) }
  }
  const doomed = []
  const remove = async () => {
    ctx.session.serverErrors?.detail({ id: 'B17', operation: 'delete', k })
    const target = doomed.shift()
    if (!target) return { status: 'ERR', bytes: 0 }
    const response = await session.request(`${ENTITIES}/${target.id}`, { method: 'DELETE', expected: ANY_STATUS })
    if (response.status === 204 || response.status === 404) live.delete(target.id)
    return { status: response.status, bytes: Buffer.byteLength(response.text) }
  }
  const shape = { warmups: 0, durationMs: 0, hardStopMs: 120_000 }
  const results = []
  try {
    const created = await runCell({ ...shape, concurrency: k, send: create, minSamples: TRIPLET_SIZE, maxSamples: TRIPLET_SIZE })
    results.push({ operation: 'create', cell: created })
    if (pool.length > 0) results.push({ operation: 'update', cell: await runCell({ ...shape, concurrency: k, send: update, minSamples: pool.length, maxSamples: pool.length }) })
    doomed.push(...pool)
    if (doomed.length > 0) results.push({ operation: 'delete', cell: await runCell({ ...shape, concurrency: k, send: remove, minSamples: doomed.length, maxSamples: doomed.length }) })
  } finally {
    for (const leftover of live.values()) {
      await session.request(`${ENTITIES}/${leftover.id}`, { method: 'DELETE', expected: ANY_STATUS }).catch(() => undefined)
    }
  }
  return results
}

/** B18: a real bulk change of 200 workloads while K=5 virtual users read a service list page and one service. */
export async function mixedBulk({ ctx, settings }) {
  const { session, baseUrl } = ctx
  const workloads = await storedRows(session, 'workload', 2)
  const median = ctx.truth.anchors.medianService
  const service = median ? await identityOf(session, median.blueprint, median.identifier) : undefined
  if (workloads.length === 0) return { skipped: 'no workload is stored' }
  const token = () => session.token()
  const reads = [
    httpSender({ baseUrl, token, path: withQuery(ENTITIES, [['blueprint', 'service'], ['page', 1], ['pageSize', 20]]) }),
    ...(service ? [httpSender({ baseUrl, token, path: `${ENTITIES}/${service.id}` })] : []),
  ]
  let turn = 0
  const send = () => reads[turn++ % reads.length]()
  const body = bulkChangeBody(workloads, 'degraded')
  let bulk
  const cellStart = performance.now()
  const bulkRun = (async () => {
    await delay(1_000)
    const startedAt = performance.now()
    const response = await session.request(`${ENTITIES}/bulk-change`, { method: 'POST', body, expected: ANY_STATUS, timeout: 180_000 })
    const statuses = {}
    if (response.status === 200) for (const row of response.json().results ?? []) statuses[row.status] = (statuses[row.status] ?? 0) + 1
    bulk = { status: response.status, ms: roundMs(response.ms), statuses, startOffsetMs: roundMs(startedAt - cellStart), endOffsetMs: roundMs(performance.now() - cellStart) }
  })()
  session.serverErrors?.detail({ id: 'B18' })
  const cell = await runCell({ ...settings, durationMs: Math.max(settings.durationMs, 8_000), concurrency: 5, warmups: 0, send })
  await bulkRun
  // The reads go through `httpSender` (not the session), so their 5xx answers are handed over here; the bulk change itself is a session request.
  for (const error of cell.samples.flatMap((sample) => sample.serverErrors ?? [])) session.serverErrors.add({ id: 'B18', operation: 'read' }, error)
  const inside = cell.samples.filter((sample) => sample.at >= bulk.startOffsetMs && sample.at <= bulk.endOffsetMs)
  const outside = cell.samples.filter((sample) => sample.at < bulk.startOffsetMs || sample.at > bulk.endOffsetMs)
  const window = (samples, elapsedMs) => summarizeCell({ samples, elapsedMs, concurrency: 5 })
  return {
    bulk, workloads: Math.min(200, workloads.length),
    during: window(inside, bulk.endOffsetMs - bulk.startOffsetMs), outside: window(outside, cell.elapsedMs - (bulk.endOffsetMs - bulk.startOffsetMs)),
    all: window(cell.samples, cell.elapsedMs), samples: cell.samples.map((sample) => [...compactSample(sample), Math.round(sample.at)]),
  }
}

/** Entity rows of the Errors report that are STALE (a save would refuse them), counted per blueprint. */
export function staleByBlueprint(report) {
  const counts = {}
  for (const row of report.entities ?? []) {
    const hard = (row.findings ?? []).some((finding) => finding.field !== 'source' && finding.code !== 'OWNERSHIP_UNRESOLVED')
    if (hard) counts[row.blueprint] = (counts[row.blueprint] ?? 0) + 1
  }
  return counts
}

/** The share of a service page's rows that lack a computed property (`stack`, `risk`). */
export function missingComputedShare(items) {
  if (items.length === 0) return 0
  return items.filter((item) => item.properties?.stack === undefined || item.properties?.risk === undefined).length / items.length
}

async function knownAnswers(ctx) {
  const { session, rung, truth, record, log } = ctx
  session.serverErrors?.detail({ id: 'known-answers' })
  const results = []
  const note = (check, data) => {
    results.push({ check, ...data })
    record('known-answer', { rung: rung.requested, check, ...data })
  }
  // 1. the Errors report's stale rows against the generator's count.
  try {
    const report = (await session.get(`${ENTITIES}/errors`, { expected: [200, 429] }))
    if (report.status === 200) {
      const found = staleByBlueprint(report.json())
      for (const blueprint of ['service', 'api', 'dataset', 'resource']) {
        note('stale-by-errors-report', { blueprint, expected: truth.stale[blueprint], actual: found[blueprint] ?? 0, match: (found[blueprint] ?? 0) === truth.stale[blueprint] })
      }
    } else note('stale-by-errors-report', { error: `the report answered ${report.status}` })
  } catch (error) {
    note('stale-by-errors-report', { error: String(error.message).slice(0, 200) })
  }
  // 2. the hub aggregations against the truth.
  for (const wanted of truth.aggregations ?? []) {
    try {
      const found = await identityOf(session, wanted.blueprint, wanted.identifier)
      if (!found) { note('aggregation', { ...wanted, error: 'entity not stored' }); continue }
      const entity = (await session.get(`${ENTITIES}/${found.id}`)).json()
      const actual = entity.properties?.[wanted.property]
      note('aggregation', {
        ...wanted, actual, match: actual === wanted.expected, cappedAtFanOut: wanted.expected > 1000 && actual === 1000,
      })
    } catch (error) {
      note('aggregation', { ...wanted, error: String(error.message).slice(0, 200) })
    }
  }
  // 3. jq saturation: the same service page sequentially and 20 at a time.
  try {
    const path = withQuery(ENTITIES, [['blueprint', 'service'], ['page', 1], ['pageSize', 100]])
    const single = (await session.get(path)).json().items
    const burst = await Promise.all(Array.from({ length: 20 }, () => session.request(path, { expected: [200, 429] })))
    const answered = burst.filter((response) => response.status === 200).map((response) => missingComputedShare(response.json().items))
    const k1 = missingComputedShare(single)
    note('jq-saturation', {
      rows: single.length, k1Missing: k1, k20Answered: answered.length, k20Refused: burst.length - answered.length,
      k20MaxMissing: answered.length ? Math.max(...answered) : undefined, saturated: answered.some((share) => share > k1),
    })
  } catch (error) {
    note('jq-saturation', { error: String(error.message).slice(0, 200) })
  }
  const bad = results.filter((result) => result.match === false || result.saturated === true || result.error)
  log(`  known answers: ${results.length} checks, ${bad.length} to read (${bad.map((result) => result.check).join(', ') || 'none'})`)
  return results
}

export async function run(ctx) {
  const {
    session, options, record, log, names, rung,
  } = ctx
  const settings = cellSettings(options)
  const phaseStart = Date.now()
  const signals = openSignals({ session, names })
  try {
    const before = await databaseSnapshot(names.postgres)
    const tag = `r${rung.requested}`
    for (const k of [1, 5]) {
      const from = Date.now()
      try {
        for (const { operation, cell } of await writeTriplet({ ctx, k, tag })) {
          const summary = summarizeCell(cell)
          record('writes-triplet', {
            rung: rung.requested, id: 'B17', operation, k, summary, elapsedMs: roundMs(cell.elapsedMs), samples: cell.samples.map(compactSample),
          })
          log(`    B17 ${operation} K${k}: p95 ${summary.firstTry.p95 ?? '-'} ms, ${summary.afterRetry.failures} failed of ${summary.n}`)
        }
      } catch (error) {
        record('writes-triplet', { rung: rung.requested, id: 'B17', k, error: String(error.message).slice(0, 200) })
        log(`    B17 K${k}: failed (${String(error.message).slice(0, 120)})`)
      }
      record('writes-window', { rung: rung.requested, id: 'B17', k, ...signals.window(from) })
    }
    const mixedFrom = Date.now()
    try {
      const mixed = await mixedBulk({ ctx, settings })
      record('writes-mixed', { rung: rung.requested, id: 'B18', ...mixed, ...signals.window(mixedFrom) })
      if (mixed.skipped) log(`    B18: skipped (${mixed.skipped})`)
      else {
        log(`    B18 bulk ${mixed.bulk.status} in ${mixed.bulk.ms} ms ${JSON.stringify(mixed.bulk.statuses)}; reads p95 ${mixed.outside.firstTry.p95 ?? '-'} ms outside, ${mixed.during.firstTry.p95 ?? '-'} ms during (${mixed.during.n} samples)`)
      }
    } catch (error) {
      record('writes-mixed', { rung: rung.requested, id: 'B18', error: String(error.message).slice(0, 200) })
      log(`    B18: failed (${String(error.message).slice(0, 120)})`)
    }
    const answers = await knownAnswers(ctx)
    const after = await databaseSnapshot(names.postgres)
    record('writes-end', {
      rung: rung.requested, seconds: Math.round((Date.now() - phaseStart) / 1000), process: await appMemory(names.app).catch(() => undefined),
      databaseBefore: before, databaseAfter: after, knownAnswers: answers.length,
    })
    return { status: 'ok', knownAnswers: answers.length }
  } finally {
    await signals.close()
  }
}
