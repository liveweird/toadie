import assert from 'node:assert/strict'
import test from 'node:test'
import { createSession } from './session.mjs'

test('a session signs in once, reuses the token, and signs in again before it can lapse', async () => {
  let clock = 0
  const calls = []
  const session = createSession({
    baseUrl: 'http://127.0.0.1:1', password: 'never-printed', now: () => clock, lifetime: 600_000,
    signIn: async (url, password) => { calls.push([url, password]); return { kind: 'Bearer', value: `t${calls.length}` } },
  })
  assert.equal(await session.token(), 't1')
  clock = 599_999
  assert.equal(await session.token(), 't1')
  clock = 600_000
  assert.equal(await session.token(), 't2')
  assert.equal(calls.length, 2)
  session.forget()
  assert.equal(await session.token(), 't3')
})

test('the base URL is read per sign-in so a restarted app on another port is followed', async () => {
  let base = 'http://127.0.0.1:1'
  const seen = []
  const session = createSession({
    baseUrl: () => base, password: 'x', signIn: async (url) => { seen.push(url); return { value: 't' } },
  })
  await session.token()
  base = 'http://127.0.0.1:2'
  session.forget()
  await session.token()
  assert.deepEqual(seen, ['http://127.0.0.1:1', 'http://127.0.0.1:2'])
})

test('a 5xx answer is captured whether the caller accepts it or the request throws, and a 2xx or 4xx is not', async () => {
  const real = globalThis.fetch
  const answers = { '/ok': [200, 'fine'], '/accepted': [500, '{"title":"x"}'], '/thrown': [503, 'down'], '/refused': [404, 'nope'] }
  globalThis.fetch = async (url) => {
    const [status, text] = answers[new URL(url).pathname]
    return new Response(text, { status })
  }
  try {
    const seen = []
    const session = createSession({
      baseUrl: 'http://127.0.0.1:1', password: 'p', signIn: async () => ({ value: 't' }),
      serverErrors: { capture: (failure) => seen.push(failure) },
    })
    await session.get('/ok')
    await session.get('/accepted?q=secret', { expected: [500] })
    await assert.rejects(session.post('/thrown', {}), /returned 503/)
    await assert.rejects(session.get('/refused'), /returned 404/)
    assert.deepEqual(seen.map((failure) => [failure.method, failure.path, failure.status, failure.body]), [
      ['GET', '/accepted', 500, '{"title":"x"}'], ['POST', '/thrown', 503, 'down'],
    ])
    assert.equal(session.serverErrors.capture.length, 1)
  } finally {
    globalThis.fetch = real
  }
})
