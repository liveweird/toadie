import assert from 'node:assert/strict'
import test from 'node:test'
import { importDocuments } from './load.mjs'

async function withFetch(handler, body) {
  const original = globalThis.fetch
  const calls = []
  globalThis.fetch = async (url, init) => {
    const parsed = init?.body ? JSON.parse(init.body) : undefined
    calls.push({ url: String(url), body: parsed, headers: init?.headers })
    const { status = 200, json } = handler(parsed, calls.length)
    return new Response(JSON.stringify(json), { status })
  }
  try {
    return await body(calls)
  } finally {
    globalThis.fetch = original
  }
}

const rowsFor = (statuses) => ({ results: statuses.map((status, index) => ({ index, status, message: status === 'INVALID' ? 'bad' : undefined })) })
const base = { baseUrl: 'http://127.0.0.1:1', token: 't', path: '/api/v1/entities/import', field: 'documents' }

test('batch-level options reach the request body and the check variant posts to /import/check', async () => {
  await withFetch(() => ({ json: rowsFor(['CREATED', 'CREATED']) }), async (calls) => {
    await importDocuments({ ...base, documents: [{}, {}], sourceUrl: 'https://git.example.com/x.json', replaceExisting: true })
    await importDocuments({ ...base, documents: [{}, {}], check: true })
    assert.equal(calls[0].url, 'http://127.0.0.1:1/api/v1/entities/import')
    assert.deepEqual(Object.keys(calls[0].body).sort(), ['documents', 'replaceExisting', 'sourceUrl'])
    assert.equal(calls[1].url, 'http://127.0.0.1:1/api/v1/entities/import/check')
    assert.deepEqual(Object.keys(calls[1].body), ['documents'])
    assert.equal(calls[0].headers['X-Forwarded-Proto'], 'https')
  })
})

test('documents are cut into batches of 200 and onBatch sees each answered batch', async () => {
  await withFetch((body) => ({ json: rowsFor(body.documents.map(() => 'CREATED')) }), async (calls) => {
    const seen = []
    const result = await importDocuments({ ...base, documents: Array.from({ length: 450 }, () => ({})), onBatch: (info) => seen.push(info) })
    assert.deepEqual(calls.map((call) => call.body.documents.length), [200, 200, 50])
    assert.deepEqual(seen.map((info) => [info.index, info.documents, info.statuses]), [[0, 200, { CREATED: 200 }], [1, 200, { CREATED: 200 }], [2, 50, { CREATED: 50 }]])
    assert.ok(seen.every((info) => info.ms >= 0 && info.retries === 0))
    assert.deepEqual(result.counts, { CREATED: 450 })
    assert.equal(result.unexpected, 0)
  })
})

test('deliberately invalid rows that get their expected verdict are tallied apart from failures', async () => {
  await withFetch(() => ({ json: rowsFor(['CREATED', 'INVALID', 'CONFLICT', 'CREATED', 'INVALID']) }), async () => {
    const result = await importDocuments({
      ...base, documents: [{}, {}, {}, {}, {}], expected: ['CREATED', 'INVALID', 'CONFLICT', 'CREATED', 'CREATED'],
    })
    assert.deepEqual(result.deliberate, { INVALID: 1, CONFLICT: 1 })
    assert.equal(result.unexpected, 1)
    assert.match(result.failures[0], /INVALID \(wanted CREATED\)/)
  })
})

test('without expectations only the accepted statuses are fine, and a cap refusal stops the loop', async () => {
  await withFetch(() => ({ json: { results: [{ index: 0, status: 'INVALID', message: 'Blueprint x is full (2000 entities)' }, { index: 1, status: 'ERROR', message: 'boom' }] } }), async (calls) => {
    const result = await importDocuments({ ...base, documents: Array.from({ length: 500 }, () => ({})) })
    assert.equal(calls.length, 1)
    assert.match(result.refused, /is full/)
    assert.equal(result.unexpected, 1)
    assert.deepEqual(Object.keys(result).sort(), ['counts', 'deliberate', 'failures', 'refused', 'unexpected'])
  })
})

test('a non-200 answer throws with the status', async () => {
  await withFetch(() => ({ status: 400, json: { title: 'bad' } }), async () => {
    await assert.rejects(importDocuments({ ...base, documents: [{}] }), /returned 400/)
  })
})
