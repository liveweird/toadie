import assert from 'node:assert/strict'
import test from 'node:test'
import { createServerErrorLog, FAILURE_BODY_BYTES, MAX_SERVER_ERRORS, serverFailure } from './server-errors.mjs'

const failure = (index = 0) => ({ method: 'GET', path: `/p${index}`, at: 'T', status: 500, body: '', bodyBytes: 0 })

test('a failure keeps method, path without its query, status, time and a body prefix', () => {
  const body = new TextEncoder().encode('é'.repeat(3000))
  const kept = serverFailure({ method: 'POST', path: '/api/v1/entities?q=gateway&x=1', status: 503, buffer: body, at: new Date(0) })
  assert.equal(kept.path, '/api/v1/entities', 'the query string can carry user data; the server logs the path only')
  assert.equal(kept.at, '1970-01-01T00:00:00.000Z')
  assert.equal(kept.bodyBytes, 6000)
  assert.ok(Buffer.byteLength(kept.body) <= FAILURE_BODY_BYTES + 3)
  assert.equal(serverFailure({ method: 'GET', path: `/p${'a'.repeat(500)}`, status: 500, buffer: new ArrayBuffer(0) }).path.length, 300)
})

test('the log merges scope, detail and the call, clears the detail with a new scope, and caps the records at 50 with a total', () => {
  const records = []
  const lines = []
  const errors = createServerErrorLog({ record: (type, data) => records.push({ type, ...data }), log: (line) => lines.push(line) })
  errors.scope({ rung: 1000, phase: 'writes' })
  errors.detail({ id: 'B17', k: 5 })
  errors.capture(failure(1))
  errors.add({ id: 'B18' }, failure(2))
  assert.deepEqual(records.map((entry) => [entry.type, entry.rung, entry.phase, entry.id, entry.k, entry.path]), [
    ['server-5xx', 1000, 'writes', 'B17', 5, '/p1'], ['server-5xx', 1000, 'writes', 'B18', 5, '/p2'],
  ])
  errors.scope({ rung: 1000, phase: 'query' })
  errors.capture(failure(3))
  assert.equal(records[2].id, undefined)
  for (let index = 4; index < 200; index += 1) errors.capture(failure(index))
  assert.equal(records.length, MAX_SERVER_ERRORS)
  assert.deepEqual(errors.summary(), { total: 199, recorded: MAX_SERVER_ERRORS })
  assert.equal(lines.filter((line) => line.includes('are only counted')).length, 1, 'the cap is announced once')
  assert.equal(lines.length, MAX_SERVER_ERRORS + 1)
})
