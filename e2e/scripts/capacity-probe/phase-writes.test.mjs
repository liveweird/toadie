import assert from 'node:assert/strict'
import test from 'node:test'
import { repositoryRoot } from '../graphql-smoke/support.mjs'
import { generateOrg, planOrg, readSampleBlueprints } from './org.mjs'
import {
  libraryDocument, missingComputedShare, mixedBulk, staleByBlueprint, writeTriplet,
} from './phase-writes.mjs'
import { createServerErrorLog } from './server-errors.mjs'

const root = repositoryRoot(new URL('./run.mjs', import.meta.url))
const org = generateOrg({ blueprints: readSampleBlueprints(root), plan: planOrg({ rungs: [300] }), seed: 'writes' })
const rung = { requested: 300 }

/** An in-memory entity API: POST 201 with an id, PUT and DELETE 204, 404 for an unknown id. */
function fakeSession({ failUpdateAfter } = {}) {
  const stored = new Map()
  let next = 1
  let updates = 0
  const calls = []
  return {
    stored,
    calls,
    request: async (path, { method, body }) => {
      calls.push(`${method} ${path}`)
      const reply = (status, payload) => ({ status, ms: 1, text: payload === undefined ? '' : JSON.stringify(payload), json: () => payload })
      if (method === 'POST') {
        const id = next++
        stored.set(id, body)
        return reply(201, { id })
      }
      const id = Number(path.split('/').at(-1))
      if (!stored.has(id)) return reply(404, { title: 'Not found' })
      if (method === 'PUT') {
        updates += 1
        if (failUpdateAfter !== undefined && updates > failUpdateAfter) throw new Error('connection lost')
        stored.set(id, body)
        return reply(204)
      }
      stored.delete(id)
      return reply(204)
    },
  }
}

test('a library document keeps the generator template shape under a new identifier and never an owner', () => {
  const document = libraryDocument(org, rung, 'cap-w-1', 3)
  assert.equal(document.blueprint, 'library')
  assert.equal(document.identifier, 'cap-w-1')
  assert.match(document.title, /r3$/)
  assert.equal('team' in document, false)
  assert.ok(document.properties.lifecycle && document.properties.repository, 'the required properties are there')
  const bare = libraryDocument({ entities: {} }, rung, 'x')
  assert.equal(bare.properties.lifecycle, 'experimental')
})

test('the triplet creates, updates and deletes twenty entities and leaves nothing behind', async () => {
  const session = fakeSession()
  const results = await writeTriplet({ ctx: { session, org, rung }, k: 5, tag: 'r300' })
  assert.deepEqual(results.map((result) => result.operation), ['create', 'update', 'delete'])
  for (const { cell } of results) {
    assert.equal(cell.samples.length, 20)
    assert.ok(cell.samples.every((sample) => sample.status === 201 || sample.status === 204))
  }
  assert.equal(session.stored.size, 0)
  const updated = session.calls.filter((call) => call.startsWith('PUT'))
  assert.equal(new Set(updated).size, 20, 'every created entity is updated once')
})

test('a failure in the middle still deletes what was created', async () => {
  const session = fakeSession({ failUpdateAfter: 3 })
  const results = await writeTriplet({ ctx: { session, org, rung }, k: 1, tag: 'r300' })
  assert.equal(results.find((result) => result.operation === 'update').cell.samples.filter((sample) => sample.status === 'ERR').length, 17)
  assert.equal(session.stored.size, 0, 'the created entities are deleted whatever happened to the updates')
})

test('the Errors report stale count ignores the report-only source and ownership rows', () => {
  const row = (blueprint, ...findings) => ({ blueprint, findings: findings.map(([code, field]) => ({ code, field, message: '' })) })
  const report = {
    entities: [
      row('service', ['MISSING_REQUIRED', 'properties.oncall_schedule']),
      row('service', ['SOURCE_MISSING', 'source']),
      row('service', ['MISSING_REQUIRED', 'properties.x'], ['SOURCE_MISSING', 'source']),
      row('workload', ['OWNERSHIP_UNRESOLVED', 'team']),
      row('api', ['ENUM_VALUE', 'properties.y']),
    ],
  }
  assert.deepEqual(staleByBlueprint(report), { service: 2, api: 1 })
  assert.deepEqual(staleByBlueprint({}), {})
})

test('the jq saturation share counts rows missing either computed property', () => {
  const items = [{ properties: { stack: 'a', risk: 'b' } }, { properties: { stack: 'a' } }, { properties: {} }, { properties: { stack: 'a', risk: 'b' } }]
  assert.equal(missingComputedShare(items), 0.5)
  assert.equal(missingComputedShare([]), 0)
})

test('B18 hands the 5xx answers of its read loop to the run\'s server-error log', async () => {
  const records = []
  const serverErrors = createServerErrorLog({ record: (type, data) => records.push({ type, ...data }) })
  const session = {
    serverErrors,
    token: async () => 't',
    get: async () => ({ json: () => ({ items: [{ id: 1, updatedAt: 1, identifier: 'w1' }], total: 1 }) }),
    request: async () => ({ status: 200, ms: 1, text: '{"results":[]}', json: () => ({ results: [] }) }),
  }
  const real = globalThis.fetch
  globalThis.fetch = async () => new Response('{"title":"An unexpected error occurred"}', { status: 500 })
  try {
    serverErrors.scope({ rung: 300, phase: 'writes' })
    const settings = { durationMs: 0, maxSamples: 4, minSamples: 4, hardStopMs: 20_000, warmups: 0 }
    await mixedBulk({ ctx: { session, baseUrl: () => 'http://127.0.0.1:1', truth: { anchors: {} } }, settings })
  } finally {
    globalThis.fetch = real
  }
  assert.equal(records.length, 4)
  assert.deepEqual(records[0].type, 'server-5xx')
  assert.equal(records[0].id, 'B18')
  assert.equal(records[0].operation, 'read')
  assert.equal(records[0].rung, 300)
  assert.equal(records[0].phase, 'writes')
  assert.equal(records[0].path, '/api/v1/entities', 'no query string')
  assert.match(records[0].body, /unexpected error/)
})
