// The `query` phase of the ontology ladder (plan 3.5): every query template goes through `GET /api/v1/entities/graph?query=`
// at K in {1, 5, 20} (core: K in {1, 5}), after a preflight through `POST /api/v1/entities/query/check`; the check endpoint
// is then measured on its own. A phase module exports `run(ctx)`; `ctx` carries the owned stack's session, the generated org,
// the current rung, `record(type, data)` for the artefact stream and, with `--conformance on`, the conformance handle.

import { repositoryRoot } from '../graphql-smoke/support.mjs'
import { appMemory } from './measure.mjs'
import {
  buildTemplates, checkTexts, deriveAnchors, readSampleQueries,
} from './queries.mjs'
import {
  cellPolicy, outcomeOf, runCell,
} from './query-cell.mjs'

export const name = 'query'

const FULL_CONCURRENCIES = [1, 5, 20]
const CORE_CONCURRENCIES = [1, 5]
// Every status a query exchange may legitimately answer: anything else is a probe error, not a measurement.
const ANSWERS = [200, 400, 401, 403, 408, 413, 429, 500, 502, 503, 504]

/** One HTTP exchange of `send()`, never throwing: a transport failure is an `ERROR` outcome. */
export function exchange(session, path, init = {}) {
  return async () => {
    const started = performance.now()
    try {
      const response = await session.request(path, { ...init, expected: ANSWERS })
      return {
        status: response.status, outcome: outcomeOf(response.status, response.text), ms: response.ms,
        bytes: Buffer.byteLength(response.text), body: response.text, encoding: response.headers.get('content-encoding') ?? undefined,
      }
    } catch {
      return { status: 'ERR', outcome: 'ERROR', ms: performance.now() - started, bytes: 0 }
    }
  }
}

const graphPath = (query) => `/api/v1/entities/graph?query=${encodeURIComponent(query)}`
const compact = (cell) => `K=${cell.concurrency} n=${cell.samples} p50 ${cell.p50 ?? '-'} p95 ${cell.p95 ?? '-'} ms, ${JSON.stringify(cell.firstTry)}`

/** The diagnostic codes the check endpoint answers for `text` (an empty list = the text is accepted). */
async function diagnosticCodes(session, text) {
  const response = await session.post('/api/v1/entities/query/check', { query: text })
  return (response.json().diagnostics ?? []).map((diagnostic) => diagnostic.code)
}

export async function run(ctx) {
  const {
    session, org, rung, truth, record, log, names, conformance,
  } = ctx
  const policy = cellPolicy({ quick: ctx.quick })
  const concurrencies = ctx.quick ? CORE_CONCURRENCIES : FULL_CONCURRENCIES
  const samples = readSampleQueries(repositoryRoot(import.meta.url))
  const anchors = deriveAnchors({ truth, org, rungIndex: rung.index })
  const templates = buildTemplates({ anchors, samples, conformance: conformance?.queryRules })
  const emit = (data) => record('query-cell', { rung: rung.requested, ...data })
  const before = await appMemory(names.app)

  // Preflight: every text through the check endpoint. A template that is allowed to be refused (Q19) is dropped and reported;
  // any other diagnostic aborts the phase with the codes, because a measurement of a refused query measures nothing.
  const accepted = []
  const dropped = []
  for (const template of templates) {
    const codes = await diagnosticCodes(session, template.text)
    if (codes.length === 0) accepted.push(template)
    else if (template.mayBeRejected) dropped.push({ id: template.id, codes })
    else {
      record('phase', { phase: name, rung: rung.requested, status: 'aborted', template: template.id, codes })
      log(`  phase ${name}: ABORTED, ${template.id} (${template.name}) was refused by the check endpoint: ${codes.join(', ')}`)
      return { status: 'aborted', template: template.id, codes }
    }
  }
  record('query-preflight', { rung: rung.requested, checked: templates.length, accepted: accepted.map((template) => template.id), dropped })
  if (dropped.length > 0) log(`  queries dropped by the validator: ${dropped.map((item) => `${item.id} (${item.codes.join(', ')})`).join('; ')}`)

  const suite = ctx.quick ? accepted.filter((template) => template.core) : accepted
  let cells = 0
  log(`  query suite: ${suite.length} templates, K ${concurrencies.join('/')}, ${policy.seconds} s cells`)
  for (const template of suite) {
    for (const concurrency of concurrencies) {
      let nodes
      let edges
      session.serverErrors?.detail({ id: template.id, k: concurrency })
      const cell = await runCell({
        attempt: exchange(session, graphPath(template.text)), concurrency, policy,
        capture: (body) => {
          const graph = JSON.parse(body)
          nodes = graph.nodes?.length
          edges = graph.edges?.length
        },
      })
      cells += 1
      emit({ kind: 'graph', template: template.id, name: template.name, group: template.group, ...cell, nodes, edges })
      log(`  ${template.id} ${compact(cell)}${nodes === undefined ? '' : `, ${nodes} nodes`}`)
      if (template.id === 'Q20' && concurrency === 1) {
        record('known-answer', { rung: rung.requested, check: 'every-node-query', expected: truth.total, actual: nodes })
      }
    }
  }

  // The check endpoint on its own: every text, the 32-pattern maximum and the misspelled label.
  const checks = checkTexts(accepted.length > 0 ? accepted : templates).filter((item) => !ctx.quick || item.core)
  for (const item of checks) {
    for (const concurrency of concurrencies) {
      let diagnostics
      session.serverErrors?.detail({ id: `check ${item.id}`, k: concurrency })
      const cell = await runCell({
        attempt: exchange(session, '/api/v1/entities/query/check', { method: 'POST', body: { query: item.text } }), concurrency, policy,
        capture: (body) => { diagnostics = JSON.parse(body).diagnostics?.length },
      })
      cells += 1
      emit({ kind: 'check', template: item.id, characters: item.text.length, ...cell, diagnostics })
      log(`  check ${item.id} ${compact(cell)}${diagnostics === undefined ? '' : `, ${diagnostics} diagnostics`}`)
    }
  }

  const after = await appMemory(names.app)
  record('query-memory', { rung: rung.requested, before, after })
  record('phase', { phase: name, rung: rung.requested, status: 'complete', cells, dropped: dropped.map((item) => item.id) })
  return { status: 'complete', cells, dropped }
}
