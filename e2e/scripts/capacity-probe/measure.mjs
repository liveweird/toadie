import { spawn } from 'node:child_process'
import { createInterface } from 'node:readline'
import { setTimeout as delay } from 'node:timers/promises'
import { command, operationSignal } from '../graphql-smoke/support.mjs'
import { createLogScanner } from './app-log.mjs'
import { parseVmStatus } from './report.mjs'
import { serverFailure } from './server-errors.mjs'

/** The whole-workspace reads: every one materialises the full workspace in the app. */
export const ENDPOINTS = [
  '/api/v1/entities/graph',
  '/api/v1/entities/errors',
  '/api/v1/files/graph',
  '/api/v1/files/errors',
  '/api/v1/files/export',
]

async function timedGet(baseUrl, path, token) {
  const started = performance.now()
  try {
    const response = await fetch(`${baseUrl}${path}`, {
      headers: { Authorization: `Bearer ${token}`, 'X-Forwarded-Proto': 'https' },
      signal: operationSignal(180_000),
    })
    const body = await response.arrayBuffer()
    const sample = { status: response.status, ms: performance.now() - started, bytes: body.byteLength }
    if (response.status >= 500) sample.failure = serverFailure({ method: 'GET', path, status: response.status, buffer: body })
    return sample
  } catch {
    return { status: 'ERR', ms: performance.now() - started, bytes: 0 }
  }
}

/**
 * For each endpoint and concurrency K: K simultaneous GETs with the same token, one round.
 * One sequential, unrecorded request per endpoint first so a cold JIT/cache does not decide K=1.
 */
export async function measureEndpoints({ baseUrl, token, concurrencies, endpoints = ENDPOINTS, onCell = () => {} }) {
  const cells = []
  for (const endpoint of endpoints) {
    await timedGet(baseUrl, endpoint, token)
    for (const concurrency of concurrencies) {
      const samples = await Promise.all(Array.from({ length: concurrency }, () => timedGet(baseUrl, endpoint, token)))
      const cell = { endpoint, concurrency, samples }
      cells.push(cell)
      onCell(cell)
    }
  }
  return cells
}

/** The SPA's own 429 policy (`web/src/api/http.ts`): two retries, after 1 s and after 2 s, then the user sees the failure. */
export const SPA_RETRY_DELAYS_MS = [1_000, 2_000]

const isSuccess = (status) => typeof status === 'number' && status >= 200 && status < 300

/** Times one `send()`: a thrown transport failure is status `ERR`. */
async function attemptOf(send, now) {
  const started = now()
  try {
    const answer = await send()
    const attempt = { status: answer.status, ms: now() - started, bytes: answer.bytes ?? 0, encoding: answer.encoding ?? '' }
    if (answer.failure) attempt.failure = answer.failure
    return attempt
  } catch {
    return { status: 'ERR', ms: now() - started, bytes: 0, encoding: '' }
  }
}

/** One sample: the first attempt, then the SPA's retries while the answer is a `429`. */
async function sampleOf(send, { retryDelays, now, sleep }) {
  const first = await attemptOf(send, now)
  const begin = now() - first.ms
  let last = first
  let retries = 0
  const serverErrors = first.failure ? [first.failure] : []
  while (last.status === 429 && retries < retryDelays.length) {
    await sleep(retryDelays[retries])
    retries += 1
    last = await attemptOf(send, now)
    if (last.failure) serverErrors.push(last.failure)
  }
  const sample = {
    firstStatus: first.status, status: last.status, ms: first.ms, totalMs: now() - begin,
    bytes: last.bytes, encoding: last.encoding || first.encoding, retries,
  }
  // Every 5xx attempt of the sample (see `httpSender`), kept so the load driver can name each one.
  if (serverErrors.length > 0) sample.serverErrors = serverErrors
  return sample
}

/**
 * One closed-loop cell of the back-end matrix (plan 3.4): `warmups` unrecorded sequential requests, then
 * `concurrency` virtual users each sending the next request as soon as the previous one is answered, until
 * `durationMs` has passed AND `minSamples` requests were started, or `maxSamples` were started, whichever
 * comes first (a hard stop at `hardStopMs` outranks the minimum). A `429` is retried the way the SPA does it
 * (`retryDelays`), so a sample records the first attempt (`firstStatus`, `ms`) apart from what the user ends
 * up with (`status`, `totalMs` including the waits); `at` is the sample's start in ms after the cell began. `send()` answers `{ status, bytes?, encoding? }` and
 * may throw (a transport failure is status `ERR`). `now`/`sleep` are injectable for the unit tests.
 */
export async function runCell({
  concurrency, send, durationMs = 6_000, maxSamples = 400, minSamples = 20, hardStopMs = 60_000, warmups = 3,
  retryDelays = SPA_RETRY_DELAYS_MS, now = () => performance.now(), sleep = (ms) => delay(ms),
}) {
  for (let index = 0; index < warmups; index += 1) await attemptOf(send, now)
  const begin = now()
  const samples = []
  let started = 0
  const mayStart = () => {
    const elapsed = now() - begin
    if (started >= maxSamples || elapsed >= hardStopMs) return false
    return elapsed < durationMs || started < minSamples
  }
  const user = async () => {
    while (mayStart()) {
      started += 1
      const at = now() - begin
      samples.push({ ...(await sampleOf(send, { retryDelays, now, sleep })), at })
    }
  }
  await Promise.all(Array.from({ length: concurrency }, user))
  const elapsedMs = now() - begin
  const stopped = started >= maxSamples ? 'samples' : elapsedMs >= hardStopMs ? 'hard-stop' : 'time'
  return { concurrency, samples, elapsedMs, stopped, warmups }
}

/** A sequential extraction (B16): `sendPage(1..pages)` one after the other, each with the SPA's 429 policy; one sample per page. */
export async function runSequence({
  pages, sendPage, retryDelays = SPA_RETRY_DELAYS_MS, now = () => performance.now(), sleep = (ms) => delay(ms),
}) {
  const begin = now()
  const samples = []
  for (let page = 1; page <= pages; page += 1) samples.push(await sampleOf(() => sendPage(page), { retryDelays, now, sleep }))
  return { concurrency: 1, samples, elapsedMs: now() - begin, stopped: 'complete', warmups: 0 }
}

/**
 * A `send` for `runCell`: one request with the session's bearer (`token()` re-signs in when due) and the
 * demo stack's https marker. The body is drained so the latency includes the transfer; `bytes` are the
 * decoded bytes and `encoding` the response's `content-encoding`. `baseUrl` is a function because Docker
 * may publish another port after the app restarts.
 */
export function httpSender({ baseUrl, token, method = 'GET', path, body, timeout = 120_000 }) {
  return async () => {
    const headers = { Authorization: `Bearer ${await token()}`, 'X-Forwarded-Proto': 'https' }
    if (body !== undefined) headers['Content-Type'] = 'application/json'
    const response = await fetch(`${baseUrl()}${path}`, {
      method, headers, body: body === undefined ? undefined : JSON.stringify(body), signal: operationSignal(timeout),
    })
    const buffer = await response.arrayBuffer()
    const answer = { status: response.status, bytes: buffer.byteLength, encoding: response.headers.get('content-encoding') ?? '' }
    if (response.status >= 500) answer.failure = serverFailure({ method, path, status: response.status, buffer })
    return answer
  }
}

// The image's start script execs the JVM, but find it by command line rather than assume PID 1.
const FIND_JAVA = 'for d in /proc/[0-9]*; do if tr "\\0" " " < "$d/cmdline" 2>/dev/null | grep -q java; then cat "$d/status"; break; fi; done'

/** VmRSS/VmHWM of the app container's java process. */
export async function appMemory(container) {
  const { stdout } = await command('docker', ['exec', container, 'sh', '-c', FIND_JAVA], { timeout: 30_000 })
  return parseVmStatus(stdout)
}

/** Restart count and OOM flag as the container runtime recorded them. */
export async function containerState(container) {
  const { stdout } = await command('docker', [
    'inspect', '--format', '{{.RestartCount}} {{.State.OOMKilled}}', container,
  ], { timeout: 30_000 })
  const [restartCount, oomKilled] = stdout.trim().split(' ')
  return { restartCount: Number(restartCount), oomKilled: oomKilled === 'true' }
}

/**
 * One pass over the app container's whole log (stdout and stderr, streamed line by line so a large log never sits in
 * memory): the `createLogScanner` summary, i.e. the memory-exhaustion lines, the ERROR and "Unhandled exception"
 * records, the requests they name and the first stack trace of each kind. `spawnLogs` is injectable for the tests.
 */
export function appLogScan(container, { timeoutMs = 120_000, spawnLogs = (name) => spawn('sh', ['-c', 'docker logs "$1" 2>&1', 'sh', name], { stdio: ['ignore', 'pipe', 'ignore'] }) } = {}) {
  return new Promise((resolve, reject) => {
    const child = spawnLogs(container)
    const scanner = createLogScanner()
    const timer = setTimeout(() => { child.kill(); reject(new Error('reading the app log timed out')) }, timeoutMs)
    createInterface({ input: child.stdout, crlfDelay: Infinity }).on('line', (line) => scanner.push(line))
    child.once('error', (error) => { clearTimeout(timer); reject(error) })
    child.once('close', (code) => {
      clearTimeout(timer)
      if (code === 0) resolve(scanner.finish())
      else reject(new Error(`docker logs exited with ${code}`))
    })
  })
}
