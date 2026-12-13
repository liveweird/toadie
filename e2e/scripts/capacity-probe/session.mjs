// An authenticated HTTP session against the probe's OWN app: signs in as the seeded admin, signs in
// again before the access token (15 minutes) can lapse, and always speaks as if behind the demo
// stack's https proxy. The base URL is read through a function because Docker may publish a
// different port after the app container restarts.

import { login } from '../graphql-smoke/api-check.mjs'
import { operationSignal } from '../graphql-smoke/support.mjs'
import { createServerErrorLog, serverFailure } from './server-errors.mjs'

export const TOKEN_LIFETIME_MS = 10 * 60_000 // re-login well inside the 900 s access-token life
const HEADERS = { 'Content-Type': 'application/json', 'X-Forwarded-Proto': 'https' }

export function createSession({
  baseUrl, password, now = () => Date.now(), signIn = login, lifetime = TOKEN_LIFETIME_MS, serverErrors = createServerErrorLog(),
}) {
  const resolveBase = typeof baseUrl === 'function' ? baseUrl : () => baseUrl
  let token
  let issuedAt = Number.NEGATIVE_INFINITY

  async function bearer() {
    if (token === undefined || now() - issuedAt >= lifetime) {
      const signedIn = await signIn(resolveBase(), password)
      token = signedIn.value
      issuedAt = now()
    }
    return token
  }

  /** One request; `expected` (default any 2xx) lists the statuses that are not an error. Never logs a body. */
  async function request(path, { method, body, headers, expected, timeout = 120_000 } = {}) {
    const verb = method ?? (body === undefined ? 'GET' : 'POST')
    const started = performance.now()
    const response = await fetch(`${resolveBase()}${path}`, {
      method: verb,
      headers: { ...HEADERS, Authorization: `Bearer ${await bearer()}`, ...headers },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: operationSignal(timeout),
    })
    const text = await response.text()
    // Whatever the caller accepts, a 5xx is kept for the run's server-error record (method, path, time, status, body prefix).
    if (response.status >= 500) serverErrors.capture(serverFailure({ method: verb, path, status: response.status, buffer: new TextEncoder().encode(text) }))
    const result = { status: response.status, ms: performance.now() - started, text, headers: response.headers }
    const accepted = expected ? expected.includes(response.status) : response.status >= 200 && response.status < 300
    if (!accepted) throw new Error(`${verb} ${path} returned ${response.status}: ${text.slice(0, 300)}`)
    return { ...result, json: () => (text ? JSON.parse(text) : undefined) }
  }

  return {
    request,
    serverErrors,
    token: bearer,
    get: (path, options) => request(path, { ...options, method: 'GET' }),
    post: (path, body, options) => request(path, { ...options, method: 'POST', body: body ?? {} }),
    put: (path, body, options) => request(path, { ...options, method: 'PUT', body }),
    /** Forces the next request to sign in again (after an app restart the tokens are still valid, but a test may want this). */
    forget() { token = undefined },
  }
}
