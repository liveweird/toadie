import assert from 'node:assert/strict'
import test from 'node:test'
import { repositoryRoot } from '../graphql-smoke/support.mjs'
import { generateOrg, planOrg, readSampleBlueprints } from './org.mjs'
import { prepareScenarios } from './phase-backend.mjs'

const root = repositoryRoot(new URL('./run.mjs', import.meta.url))
const org = generateOrg({ blueprints: readSampleBlueprints(root), plan: planOrg({ rungs: [300, 600] }), seed: 'backend' })

/** The slice of the entity API the scenario preparation reads: identity lookups, workload pages, the mapping list. */
function fakeSession({ mappings = [{ id: 9, findings: [] }] } = {}) {
  const requested = []
  return {
    requested,
    get: async (path) => {
      requested.push(path)
      const url = new URL(path, 'http://x')
      let body = {}
      if (url.pathname === '/api/v1/entities' && url.searchParams.has('identifier')) {
        body = { items: [{ id: 500 + requested.length, updatedAt: 42, identifier: url.searchParams.get('identifier') }], total: 1 }
      } else if (url.pathname === '/api/v1/entities' && url.searchParams.get('blueprint') === 'workload') {
        const page = Number(url.searchParams.get('page'))
        body = { items: Array.from({ length: 100 }, (_, index) => ({ id: page * 1000 + index, updatedAt: 7, identifier: `w-${page}-${index}` })), total: 250 }
      } else if (url.pathname === '/api/v1/conversion-mappings') body = { items: mappings }
      return { status: 200, json: () => body }
    },
  }
}

const context = (session, overrides = {}) => ({
  session, org, rung: { requested: 600, index: 1 }, truth: org.truth.rungs[1], options: { conformance: false }, ...overrides,
})

test('the scenarios are built from identities read through the API', async () => {
  const session = fakeSession()
  const { scenarios, skipped, workloads } = await prepareScenarios(context(session))
  assert.equal(workloads.length, 200, 'two pages of 100 are read')
  assert.ok(scenarios.some((scenario) => scenario.id === 'B8' && scenario.variant === 'largest-system'))
  const fresh = scenarios.find((scenario) => scenario.id === 'B15' && scenario.variant === 'all-new').request.body.documents
  assert.equal(fresh.length, 200)
  assert.ok(fresh.every((document) => document.blueprint === 'library' && document.identifier.startsWith('cap-new-r600-')))
  const existing = scenarios.find((scenario) => scenario.id === 'B15' && scenario.variant === 'all-existing').request.body.documents
  assert.ok(existing.length > 0 && existing.length <= 200)
  assert.equal(scenarios.find((scenario) => scenario.id === 'B13').request.path, '/api/v1/conversion-mappings/9/catalog-documents')
  assert.ok(skipped.every((item) => item.reason))
  assert.ok(session.requested.some((path) => path.includes('identifier=')), 'anchors are resolved through the identity filter')
})

test('a mapping with blocking findings is not used and conformance on adds its B9 variant', async () => {
  const session = fakeSession({ mappings: [{ id: 1, findings: [{ code: 'X' }] }] })
  const built = await prepareScenarios(context(session, { options: { conformance: true } }))
  assert.equal(built.scenarios.some((scenario) => scenario.id === 'B13'), false)
  assert.match(built.skipped.find((item) => item.id === 'B13').reason, /mapping/)
  assert.ok(built.scenarios.some((scenario) => scenario.id === 'B9' && scenario.variant === 'conformance'))
})
