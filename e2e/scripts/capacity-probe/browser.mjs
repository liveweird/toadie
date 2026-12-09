// The browser side of the ontology ladder (plan 3.6): pure reducers over what a page reports (long
// tasks, requests, renderer strings), and the measurement engine that drives one scenario repetition in a
// fresh Chromium context. The scenarios themselves (F1-F11) live in browser-scenarios.mjs.
//
// This is a standalone script on the Playwright LIBRARY (`chromium` from `@playwright/test`), never a
// Playwright `test()`: it lives outside e2e/tests, so `check:scenarios`, the coverage map and CI's browser
// suite never see it. Selectors come from the existing specs; no `data-*` attribute was added to the SPA.
//
// Every time in a record is milliseconds since the page's navigation start (`performance.timeOrigin`), so
// the page's own long-task clock and the harness's request/marker clock line up.

export const VIEWPORT = { width: 1440, height: 900 }
export const LONG_TASK_MS = 50 // a task longer than this is "long" (the platform's definition)
export const QUIET_GAP_MS = 500 // "quiet" = this long without a long task
export const READY_TIMEOUT_MS = 60_000
export const SETTLE_CAP_MS = 20_000 // the longest the harness waits for quiet before reporting what it saw
export const CPU_THROTTLE = 4

// ---- pure reducers ---------------------------------------------------------------------------------------

export function median(values) {
  const numbers = values.filter((value) => typeof value === 'number' && Number.isFinite(value)).sort((a, b) => a - b)
  if (numbers.length === 0) return undefined
  const middle = Math.floor(numbers.length / 2)
  return numbers.length % 2 === 1 ? numbers[middle] : (numbers[middle - 1] + numbers[middle]) / 2
}

/** Long-task statistics of the tasks that START inside [from, to]: count, longest, total blocking time (the part of each task over 50 ms), busy time. */
export function summarizeTasks(tasks, from = 0, to = Number.POSITIVE_INFINITY) {
  const inside = tasks.filter((task) => task.start >= from && task.start <= to)
  return {
    count: inside.length,
    longest: inside.reduce((best, task) => Math.max(best, task.duration), 0),
    blocking: inside.reduce((sum, task) => sum + Math.max(0, task.duration - LONG_TASK_MS), 0),
    busy: inside.reduce((sum, task) => sum + task.duration, 0),
  }
}

/**
 * The moment the page settled after `readyAt`: the end of the last long task of the chain that began
 * within `gap` of the previous end (starting at `readyAt`). No long task near it = `readyAt` itself.
 */
export function settleTime(tasks, readyAt, gap = QUIET_GAP_MS) {
  let cursor = readyAt
  for (const task of [...tasks].sort((a, b) => a.start - b.start)) {
    const end = task.start + task.duration
    if (end <= cursor) continue
    if (task.start - cursor >= gap) break
    cursor = end
  }
  return cursor
}

/**
 * The moment the relation pickers stopped loading: the end of the last request of the chain of
 * list requests that began within `gap` of the previous end, starting when the form rendered.
 * Intervals are `{ start, end }`; a request that never finished counts as ending at `Infinity`.
 */
export function quietAfter(intervals, from, gap = QUIET_GAP_MS) {
  let cursor = from
  for (const interval of [...intervals].sort((a, b) => a.start - b.start)) {
    const end = interval.end ?? Number.POSITIVE_INFINITY
    if (end <= cursor) continue
    if (interval.start - cursor >= gap) break
    cursor = end
  }
  return cursor
}

/** Is this an entity list request (`GET /api/v1/entities?...`, the relation picker's and the list page's call)? */
export function isEntityListRequest(request) {
  return request.method === 'GET' && request.path === '/api/v1/entities'
}

/** Request totals: count, wire and decoded bytes, the largest response, and the status histogram. */
export function summarizeRequests(requests) {
  const statuses = {}
  let largest
  let wire = 0
  let decoded = 0
  for (const request of requests) {
    statuses[request.status ?? 'failed'] = (statuses[request.status ?? 'failed'] ?? 0) + 1
    wire += request.wire ?? 0
    decoded += request.decoded ?? 0
    if (!largest || (request.decoded ?? 0) > (largest.decoded ?? 0)) largest = request
  }
  return {
    count: requests.length,
    wireBytes: wire,
    decodedBytes: decoded,
    statuses,
    largest: largest ? { path: largest.path, status: largest.status, wire: largest.wire ?? 0, decoded: largest.decoded ?? 0 } : undefined,
  }
}

/** `{ gpu, label }`: does the WebGL renderer string name a software rasteriser? */
export function classifyRenderer(renderer) {
  if (typeof renderer !== 'string' || renderer === '' || renderer === 'none') return { gpu: false, label: 'no WebGL renderer reported' }
  if (/swiftshader|llvmpipe|softpipe|software|mesa offscreen/i.test(renderer)) return { gpu: false, label: `software rasteriser (${renderer})` }
  return { gpu: true, label: renderer }
}

/** The fields of a repetition that are numbers worth aggregating, as `[label, selector]`. */
export const REPETITION_FIELDS = [
  ['ready', (rep) => rep.ready],
  ['quiet', (rep) => rep.quiet],
  ['longest', (rep) => rep.load?.longest],
  ['blocking', (rep) => rep.load?.blocking],
  ['heapMb', (rep) => rep.heapMb],
  ['dom', (rep) => rep.dom],
  ['requests', (rep) => rep.requests?.count],
  ['wireKb', (rep) => (rep.requests ? rep.requests.wireBytes / 1024 : undefined)],
]

/** A scenario's repetitions -> first (cold) repetition, the median over all, the worst, and how many failed. */
export function summarizeRepetitions(repetitions) {
  const good = repetitions.filter((rep) => !rep.error)
  const summary = { repetitions: repetitions.length, failed: repetitions.length - good.length, first: good[0] ?? repetitions[0], fields: {} }
  for (const [label, select] of REPETITION_FIELDS) {
    const values = good.map(select).filter((value) => typeof value === 'number')
    if (values.length === 0) continue
    summary.fields[label] = { first: select(good[0]), median: median(values), max: Math.max(...values) }
  }
  return summary
}

/** Ordinary runs use the configured prerequisites and quick-mode core. Experiments need an explicit ID. */
export function selectScenarios(scenarios, { quick = false, conformance = false, fillers = false, ids } = {}) {
  if (ids) {
    for (const id of ids) {
      const scenario = scenarios.find((entry) => entry.id === id)
      if (!scenario) throw new Error(`Unknown browser scenario ${id}`)
      if (scenario.needs === 'conformance' && !conformance) throw new Error(`${id} requires --conformance on`)
      if (scenario.needs === 'fillers' && !fillers) throw new Error(`${id} requires --filler-blueprints`)
    }
    return scenarios.filter(({ id }) => ids.includes(id))
  }
  return scenarios.filter((scenario) => {
    if (scenario.optIn) return false
    if (scenario.needs === 'conformance' && !conformance) return false
    if (scenario.needs === 'fillers' && !fillers) return false
    return quick ? scenario.core === true : true
  })
}

const kib = (bytes) => `${(bytes / 1024).toFixed(0)} KiB`
const seconds = (ms) => (ms === undefined ? 'n/a' : `${Math.round(ms)} ms`)

/** One log line for a scenario: ready, quiet, longest task, blocking time, heap, DOM, requests. */
export function describeScenario(scenario, summary) {
  const first = summary.first
  if (!first || first.error) return `  ${scenario.id} ${scenario.title}: FAILED (${(first?.error ?? 'no repetition').slice(0, 160)})`
  const ready = summary.fields.ready
  const parts = [
    `ready ${seconds(ready?.median)} (cold ${seconds(ready?.first)}, worst ${seconds(ready?.max)})`,
    `quiet ${seconds(summary.fields.quiet?.median)}`,
    `longest task ${seconds(summary.fields.longest?.median)}`,
    `blocking ${seconds(summary.fields.blocking?.median)}`,
    `heap ${summary.fields.heapMb ? summary.fields.heapMb.median.toFixed(0) : 'n/a'} MB`,
    `DOM ${summary.fields.dom ? summary.fields.dom.median : 'n/a'}`,
    `${first.requests?.count ?? 0} requests / ${kib(first.requests?.wireBytes ?? 0)} wire`,
  ]
  const failed = summary.failed > 0 ? `, ${summary.failed} of ${summary.repetitions} repetitions FAILED` : ''
  return `  ${scenario.id} ${scenario.title}: ${parts.join(', ')}${failed}`
}

// ---- the measurement engine ------------------------------------------------------------------------------

/** Installed in every document before its own scripts run: collects long tasks into window.__capLong. */
export const INIT_SCRIPT = `
window.__capLong = []
try {
  new PerformanceObserver((list) => {
    for (const entry of list.getEntries()) window.__capLong.push([entry.startTime, entry.duration])
  }).observe({ type: 'longtask', buffered: true })
} catch {}
`

export async function launchChromium({ headed = false } = {}) {
  const { chromium } = await import('@playwright/test')
  // channel "chromium" is the new headless mode with a real GPU path (ANGLE); the default headless shell
  // rasterises in software and misreports zoom (web/CLAUDE.md "bench with a GPU-capable Chromium").
  return chromium.launch({ channel: 'chromium', headless: !headed })
}

/** The browser build, the user agent and the WebGL renderer: the evidence of whether a GPU was used. */
export async function describeBrowser(browser, baseUrl) {
  const context = await browser.newContext({ baseURL: baseUrl, viewport: VIEWPORT })
  try {
    const page = await context.newPage()
    await page.goto('/login', { waitUntil: 'domcontentloaded' })
    const facts = await page.evaluate(() => {
      const canvas = document.createElement('canvas')
      const gl = canvas.getContext('webgl')
      const info = gl && gl.getExtension('WEBGL_debug_renderer_info')
      return { userAgent: navigator.userAgent, renderer: info ? gl.getParameter(info.UNMASKED_RENDERER_WEBGL) : 'none', webgl: Boolean(gl) }
    })
    return { version: browser.version(), ...facts, ...classifyRenderer(facts.renderer) }
  } finally {
    await context.close()
  }
}

/**
 * Resolves as soon as the locator's first match is visible, polling every `interval` ms. Playwright's own
 * `locator.waitFor()` backs off to 500 ms between polls, which would quantise every "ready" figure; a time
 * to ready must not carry half a second of polling slack.
 */
export async function visible(locator, { timeout = READY_TIMEOUT_MS, interval = 25 } = {}) {
  const target = locator.first()
  const deadline = Date.now() + timeout
  while (!(await target.isVisible())) {
    if (Date.now() > deadline) throw new Error(`not visible within ${timeout} ms: ${String(locator)}`)
    await new Promise((resolve) => setTimeout(resolve, interval))
  }
}

/** Sign in through the real form (the e2e helper's flow and gotchas: clear toadie.auth.* first, textbox roles). */
export async function signIn(page, email, password) {
  await page.goto('/login', { waitUntil: 'domcontentloaded' })
  await page.evaluate(() => {
    for (const key of Object.keys(localStorage)) if (key.startsWith('toadie.auth.')) localStorage.removeItem(key)
  })
  await page.goto('/login', { waitUntil: 'domcontentloaded' })
  await page.getByRole('textbox', { name: 'Email' }).fill(email)
  await page.getByRole('textbox', { name: 'Password' }).fill(password)
  await page.getByRole('button', { name: 'Sign in', exact: true }).click()
  await page.getByRole('button', { name: /Account menu$/ }).waitFor({ timeout: 30_000 })
}

/**
 * Records every /api/ request of the page: when it started and ended (ms since navigation start), its
 * status and wire and decoded sizes. `inflight()` and `lastEnd()` serve "no pending list request for
 * 500 ms"; `settled()` awaits the size lookups so a summary never races them.
 */
export function watchRequests(page, origin) {
  const records = []
  const pending = []
  const byRequest = new Map()
  const at = () => Date.now() - origin()
  page.on('request', (request) => {
    const url = new URL(request.url())
    if (!url.pathname.startsWith('/api/')) return
    const record = { method: request.method(), path: url.pathname, search: url.search, start: at(), end: undefined, status: undefined }
    byRequest.set(request, record)
    records.push(record)
  })
  page.on('requestfinished', (request) => {
    const record = byRequest.get(request)
    if (!record) return
    record.end = at()
    pending.push((async () => {
      try {
        const response = await request.response()
        record.status = response?.status()
        const sizes = await request.sizes()
        record.wire = sizes.responseBodySize + sizes.responseHeadersSize
        record.decoded = (await response.body()).length
      } catch {
        // a body evicted by navigation: the sizes simply stay unknown
      }
    })())
  })
  page.on('requestfailed', (request) => {
    const record = byRequest.get(request)
    if (record) {
      record.end = at()
      record.failed = true
    }
  })
  return {
    records,
    inflight: (predicate = () => true) => records.filter((record) => record.end === undefined && predicate(record)).length,
    async settled() {
      await Promise.all(pending)
      return records
    },
    finished: (predicate) => records.filter((record) => record.end !== undefined && predicate(record)),
  }
}

async function chromeMetrics(client) {
  await client.send('HeapProfiler.collectGarbage')
  const { metrics } = await client.send('Performance.getMetrics')
  const byName = Object.fromEntries(metrics.map((metric) => [metric.name, metric.value]))
  return { heapMb: byName.JSHeapUsedSize / 1048576, dom: byName.Nodes }
}

/**
 * One repetition of one scenario in a fresh context: sign in (not measured), then navigate to the
 * scenario's URL, wait for its ready marker, wait for quiet, take the heap and DOM figures, run each
 * action the same way, and read everything back. A failure is a record with `error`, never a throw.
 */
export async function runRepetition(browser, scenario, env, { throttle = 1 } = {}) {
  const context = await browser.newContext({ baseURL: env.baseUrl, viewport: VIEWPORT, deviceScaleFactor: 1 })
  await context.addInitScript(INIT_SCRIPT)
  const page = await context.newPage()
  page.setDefaultTimeout(15_000)
  const repetition = { throttle, steps: [] }
  let background
  try {
    await signIn(page, env.email, env.password)
    await scenario.setup?.({ page, env })
    const client = await context.newCDPSession(page)
    await client.send('Performance.enable')
    await client.send('HeapProfiler.enable')
    if (throttle > 1) await client.send('Emulation.setCPUThrottlingRate', { rate: throttle })

    let origin = Date.now()
    const watcher = watchRequests(page, () => origin)
    const tasks = async () => (await page.evaluate(() => window.__capLong)).map(([start, duration]) => ({ start, duration }))
    const now = () => Date.now() - origin
    const settle = async (readyAt) => {
      const deadline = Date.now() + SETTLE_CAP_MS
      for (;;) {
        await page.waitForTimeout(QUIET_GAP_MS)
        const quiet = settleTime(await tasks(), readyAt)
        if (now() - quiet >= QUIET_GAP_MS || Date.now() > deadline) return quiet
      }
    }

    background = await scenario.before?.(env)
    origin = Date.now()
    await page.goto(scenario.url(env), { waitUntil: 'domcontentloaded' })
    origin = await page.evaluate(() => performance.timeOrigin)
    const tools = { page, env, watcher, now, settle, tasks }
    const marker = await scenario.ready(tools)
    repetition.ready = marker?.readyAt ?? now()
    repetition.marker = marker?.marker
    repetition.extra = { ...marker?.details }
    repetition.quiet = await settle(repetition.ready)
    Object.assign(repetition, await chromeMetrics(client))
    repetition.load = summarizeTasks(await tasks(), 0, repetition.quiet)
    const loadRequests = (await watcher.settled()).filter((record) => record.start <= repetition.quiet)
    repetition.requests = summarizeRequests(loadRequests)
    if (scenario.after) Object.assign(repetition.extra, await scenario.after(tools, repetition))

    for (const action of scenario.actions ?? []) {
      const from = now()
      const step = { name: action.name }
      try {
        const outcome = await action.run(tools)
        if (outcome?.skipped) {
          step.skipped = outcome.skipped
        } else {
          step.ms = outcome?.ms ?? now() - from
          const quiet = await settle(from + step.ms)
          step.quiet = quiet - from
          Object.assign(step, summarizeTasks(await tasks(), from, quiet), outcome?.details ?? {})
        }
      } catch (error) {
        step.error = String(error?.message ?? error).split('\n')[0].slice(0, 200)
      }
      repetition.steps.push(step)
    }
    const final = await chromeMetrics(client)
    repetition.final = { heapMb: final.heapMb, dom: final.dom }
    repetition.totalRequests = summarizeRequests(await watcher.settled())
    repetition.long = summarizeTasks(await tasks())
    if (background) Object.assign(repetition.extra, await background.stop())
    background = undefined
  } catch (error) {
    repetition.error = String(error?.message ?? error).split('\n')[0].slice(0, 300)
  } finally {
    await background?.stop().catch(() => {})
    await context.close().catch(() => {})
  }
  return repetition
}
