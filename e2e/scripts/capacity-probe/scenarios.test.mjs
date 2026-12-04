import assert from 'node:assert/strict'
import test from 'node:test'
import { repositoryRoot } from '../graphql-smoke/support.mjs'
import { generateOrg, planOrg, readSampleBlueprints } from './org.mjs'
import {
  anchorEntities, buildScenarios, CORE_KS, freshDocuments, FULL_KS, lastPage, selectScenarios, withQuery,
} from './scenarios.mjs'

const root = repositoryRoot(new URL('./run.mjs', import.meta.url))
const org = generateOrg({ blueprints: readSampleBlueprints(root), plan: planOrg({ rungs: [300, 600] }), seed: 'scenarios' })
const truth = org.truth.rungs[1]
const lookup = (blueprint, identifier) => ({ id: identifier.length * 7, updatedAt: 123, blueprint })
const workloads = Array.from({ length: 250 }, (_, index) => ({ id: 1000 + index, updatedAt: 5000 + index, identifier: `w-${index}` }))
const build = (extra = {}) => buildScenarios({
  anchors: truth.anchors, lookup, counts: truth.counts, workloads, mappingId: 3,
  documents: { fresh: freshDocuments([{ blueprint: 'library', identifier: 'x', title: 'X', properties: {}, relations: {} }], 200, 'cap-new'), existing: [{ blueprint: 'service', identifier: 's' }] },
  ...extra,
})

test('queries are built with repeated keys, encoded values and no undefined parameters', () => {
  assert.equal(withQuery('/a', [['blueprint', 'service'], ['blueprint', 'api'], ['q', 'a b&c'], ['x', undefined]]), '/a?blueprint=service&blueprint=api&q=a%20b%26c')
  assert.equal(withQuery('/a', []), '/a')
  assert.equal(lastPage(0, 100), 1)
  assert.equal(lastPage(101, 100), 2)
})

test('B1-B16 are built from the anchors, deterministically, with no duplicate variants', () => {
  const first = build()
  assert.equal(JSON.stringify(first), JSON.stringify(build()), 'the sequence page builders are functions and drop out of the JSON')
  const ids = new Set(first.scenarios.map((scenario) => scenario.id))
  for (let index = 1; index <= 16; index += 1) assert.ok(ids.has(`B${index}`), `B${index} is missing (skipped: ${JSON.stringify(first.skipped)})`)
  const keys = first.scenarios.map((scenario) => `${scenario.id}/${scenario.variant}`)
  assert.equal(new Set(keys).size, keys.length)
  for (const scenario of first.scenarios) {
    assert.ok(scenario.name.length > 0)
    if (scenario.kind === 'cell') assert.match(scenario.request.path, /^\/api\/v1\//)
  }
  const named = (id, variant) => first.scenarios.find((scenario) => scenario.id === id && scenario.variant === variant)
  assert.equal(named('B1', 'service').request.path, '/api/v1/entities?blueprint=service&page=1&pageSize=20')
  assert.match(named('B6', 'hub-service').request.path, /identifier=/)
  assert.equal(named('B11', 'service-api').request.path, '/api/v1/entities/graph?blueprint=service&blueprint=api')
  assert.equal(named('B13', 'catalog-documents').request.path, '/api/v1/conversion-mappings/3/catalog-documents')
  assert.equal(named('B10', 'whole').core, true)
  assert.equal(named('B16', 'service-pages').kind, 'sequence')
  assert.deepEqual(named('B16', 'service-pages').ks, [1])
})

test('the bulk dry run names at most 200 workloads with their write-version', () => {
  const body = build().scenarios.find((scenario) => scenario.id === 'B14').request.body
  assert.equal(body.entities.length, 200)
  assert.deepEqual(body.entities[0], { id: 1000, updatedAt: 5000 })
  assert.deepEqual({ blueprint: body.blueprint, field: body.field, operation: body.operation }, { blueprint: 'workload', field: 'properties.health', operation: 'SET' })
})

test('what the rung does not have is reported as skipped with its reason, not dropped', () => {
  const none = buildScenarios({ anchors: {}, lookup: () => undefined, counts: { service: 50 }, workloads: [], documents: {}, conformance: false })
  const reasons = new Map(none.skipped.map((item) => [`${item.id}/${item.variant}`, item.reason]))
  assert.match(reasons.get('B4/service-by-squad'), /squad/)
  assert.match(reasons.get('B8/largest-system'), /largestSystem/)
  assert.match(reasons.get('B13/catalog-documents'), /conversion mapping/)
  assert.match(reasons.get('B14/workloads-200'), /workload/)
  assert.match(reasons.get('B2/service-last'), /single page/)
  assert.ok(none.scenarios.some((scenario) => scenario.id === 'B10'), 'the unconditional scenarios stay')
  const stored = buildScenarios({ anchors: truth.anchors, lookup: (blueprint, identifier) => (identifier === truth.anchors.largestSystem.identifier ? undefined : lookup(blueprint, identifier)), counts: truth.counts })
  assert.match(stored.skipped.find((item) => item.id === 'B8' && item.variant === 'largest-system').reason, /not stored/)
})

test('the conformance variant of B9 exists only with conformance on', () => {
  assert.ok(!build().scenarios.some((scenario) => scenario.id === 'B9' && scenario.variant === 'conformance'))
  assert.ok(build({ conformance: true }).scenarios.some((scenario) => scenario.id === 'B9' && scenario.variant === 'conformance'))
})

test('core keeps the flagged scenarios at K 1 and 5 and leaves the full list alone', () => {
  const { scenarios } = build()
  const core = selectScenarios(scenarios, { core: true })
  assert.ok(core.length > 0 && core.length < scenarios.length)
  assert.ok(core.every((scenario) => scenario.core && scenario.ks.every((k) => CORE_KS.includes(k))))
  assert.deepEqual(core.find((scenario) => scenario.id === 'B10').ks, [1, 5])
  const full = selectScenarios(scenarios, { core: false })
  assert.equal(full.length, scenarios.length)
  assert.deepEqual(full.find((scenario) => scenario.id === 'B10').ks, FULL_KS)
})

test('the anchors a single read needs are listed once each', () => {
  const wanted = anchorEntities(truth.anchors)
  assert.ok(wanted.length >= 5)
  assert.equal(new Set(wanted.map((item) => `${item.blueprint}/${item.identifier}`)).size, wanted.length)
  assert.deepEqual(anchorEntities(undefined), [])
})

test('fresh import documents are renamed copies and never reuse an identifier', () => {
  const templates = [{ blueprint: 'library', identifier: 'a', title: 'A', properties: { x: 1 }, relations: {} }]
  const docs = freshDocuments(templates, 200, 'cap-new')
  assert.equal(docs.length, 200)
  assert.equal(new Set(docs.map((doc) => doc.identifier)).size, 200)
  assert.equal(templates[0].identifier, 'a', 'the template is not mutated')
  assert.deepEqual(freshDocuments([], 5, 'x'), [])
})
