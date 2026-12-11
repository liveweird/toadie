// The page scenarios of the browser phase (plan 3.6). Each is data plus small drivers:
//   url(env)        where to navigate (a full navigation: it starts the clock)
//   setup({page, env}) optional: prepare the authenticated page before navigation and timing
//   ready(tools)    resolves `{ marker, readyAt?, details? }` when the page is usable; `readyAt` is in
//                   milliseconds since navigation start (the page's own clock), default "now"
//   actions[]       `{ name, run(tools) }` -> `{ ms?, details?, skipped? }` run in order after load; an
//                   action that cannot find its control reports `skipped`, never fails the scenario
//   before(env)     optional: start background load, resolve `{ stop() -> details }`
//   after(tools)    optional: extra figures once the page is quiet
// Selectors are the ones the existing specs use (entity-graph, entity-hierarchy, entity-bulk-change,
// entity-errors, entities); the SPA gained no `data-*` attribute for this. Nothing is ever confirmed or saved:
// the bulk change stops at Preview, and the graph's pills and folds are filters and view state.

import { isEntityListRequest, quietAfter, READY_TIMEOUT_MS, summarizeRequests, visible } from './browser.mjs'
import { ENTITY_MATRIX_SCENARIO } from './browser-matrix.mjs'
import { DEPLOYMENT_FRAME_SCENARIO, FRAME_SCENARIO } from './browser-frames.mjs'

const GRAPH_LAYOUT_FAILED = 'The graph layout did not finish'
const GRAPH_LOAD_FAILED = 'Failed to load the entity graph'
const SHOW_EVERYTHING_TIMEOUT_MS = 60_000

const frames = (page) => page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve))))
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

/** Waits until a request matching `predicate` has finished since `since` (ms since navigation); returns its record. */
async function nextFinished({ watcher }, predicate, since, timeout = 30_000) {
  const deadline = Date.now() + timeout
  for (;;) {
    const found = watcher.finished((record) => record.start >= since && predicate(record))[0]
    if (found) return found
    if (Date.now() > deadline) throw new Error('no matching request finished in time')
    await sleep(50)
  }
}

/** Triggers something, waits for the list request it causes and two frames after it. */
async function listAction(tools, trigger) {
  const from = tools.now()
  await trigger()
  await nextFinished(tools, isEntityListRequest, from)
  await frames(tools.page)
  return { ms: tools.now() - from }
}

async function openToggle(page, name) {
  const toggle = page.getByRole('button', { name })
  await toggle.waitFor()
  if ((await toggle.getAttribute('aria-expanded')) !== 'true') await toggle.click()
}

async function scrollToBottomInSteps(page, steps = 5) {
  const from = Date.now()
  for (let step = 1; step <= steps; step += 1) {
    await page.evaluate((fraction) => window.scrollTo(0, document.documentElement.scrollHeight * fraction), step / steps)
    await frames(page)
  }
  await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight))
  await frames(page)
  return { ms: Date.now() - from }
}

// ---- the entity graph: a marker race over the canvas, the large-graph gate and the failure Alerts ----------

/**
 * Resolves with the first state the graph canvas settles in. `drawn` = `data-drawn-nodes` above zero and
 * unchanged for 500 ms (`since` is when it last changed, on the page's clock); `gate` = the Large-graph panel;
 * `layout-failed` / `load-failed` = the Alerts; `empty` = nothing to render. When `above` is given, a drawn
 * count must also differ from it (the canvas moved on from what it showed).
 */
async function graphState(page, { above = 0, timeout = READY_TIMEOUT_MS, ignoreGate = false } = {}) {
  try {
    const handle = await page.waitForFunction(({ minimum, skipGate, failed, loadFailed }) => {
      const text = document.querySelector('main')?.innerText ?? ''
      const wrapper = document.querySelector('[data-testid="rf__wrapper"]')
      const drawn = Number(wrapper?.getAttribute('data-drawn-nodes') ?? 0)
      const state = (window.__capGraph ??= { drawn: 0, since: 0 })
      const now = performance.now()
      if (drawn !== state.drawn) {
        state.drawn = drawn
        state.since = now
      }
      if (text.includes(failed)) return { marker: 'layout-failed', readyAt: now, drawn }
      if (text.includes(loadFailed)) return { marker: 'load-failed', readyAt: now, drawn }
      if (drawn > 0 && drawn !== minimum && now - state.since >= 500) return { marker: 'drawn', readyAt: state.since, drawn }
      if (!skipGate && text.includes('Large graph') && drawn === 0) return { marker: 'gate', readyAt: now, drawn }
      if (text.includes('Nothing to render')) return { marker: 'empty', readyAt: now, drawn }
      return false
    }, { minimum: above, skipGate: ignoreGate, failed: GRAPH_LAYOUT_FAILED, loadFailed: GRAPH_LOAD_FAILED }, { polling: 100, timeout })
    return await handle.jsonValue()
  } catch {
    return { marker: 'timeout', readyAt: undefined, drawn: undefined }
  }
}

async function drawnNodes(page) {
  const value = await page.getByTestId('rf__wrapper').getAttribute('data-drawn-nodes', { timeout: 1000 }).catch(() => null)
  return value === null ? undefined : Number(value)
}

const graphReady = async ({ page }) => {
  const state = await graphState(page)
  return { marker: state.marker, readyAt: state.readyAt, details: { drawn: state.drawn } }
}

async function pillToggle(page, blueprint) {
  await openToggle(page, /^Visibility/)
  const chip = page.getByRole('group', { name: 'Blueprints' }).getByText(blueprint, { exact: true })
  if ((await chip.count()) === 0) return { skipped: `no ${blueprint} pill` }
  return chip
}

const graphActions = [
  {
    name: 'blueprint pill off, then on',
    async run(tools) {
      const { page, now } = tools
      const before = await drawnNodes(page)
      if (before === undefined) return { skipped: 'no canvas' }
      const chip = await pillToggle(page, 'service')
      if (chip.skipped) return chip
      // The drawn count may not change (a pill can hide nodes that were folded away), so "done" is two frames after
      // the click or the moment the count last changed and held for 500 ms, whichever is later.
      const toggle = async () => {
        const from = now()
        await chip.click()
        await frames(page)
        const framed = now()
        const state = await graphState(page, { above: -1, timeout: 10_000, ignoreGate: true })
        return { state, ms: Math.max(framed, state.readyAt ?? framed) - from }
      }
      const off = await toggle()
      const on = await toggle()
      return { ms: off.ms + on.ms, details: { before, off: off.state.drawn, on: on.state.drawn, offMs: off.ms, onMs: on.ms, marker: `${off.state.marker}/${on.state.marker}` } }
    },
  },
  {
    name: 'Show everything',
    async run(tools) {
      const { page, now } = tools
      const badge = page.getByRole('button', { name: 'Leave the top-level view' })
      if ((await badge.count()) > 0) await badge.click()
      const gate = page.getByRole('region', { name: 'Large graph' })
      try {
        await gate.waitFor({ timeout: 5000 })
      } catch {
        return { skipped: 'no large-graph gate (the graph is under the limit or already shown)' }
      }
      const nodesText = (await gate.innerText()).match(/Nodes: (\d+)/)
      const total = nodesText ? Number(nodesText[1]) : undefined
      const from = now()
      await gate.getByRole('button', { name: 'Show everything' }).click()
      const state = await graphState(page, { timeout: SHOW_EVERYTHING_TIMEOUT_MS, ignoreGate: true })
      const readyAt = state.readyAt ?? now()
      return {
        ms: readyAt - from,
        details: { outcome: state.marker, drawn: state.drawn, total, layoutFailed: state.marker === 'layout-failed', timedOut: state.marker === 'timeout' },
      }
    },
  },
  {
    name: 'zoom out once',
    async run(tools) {
      const { page, now } = tools
      const button = page.getByRole('button', { name: /zoom out/i })
      if ((await button.count()) === 0) return { skipped: 'no canvas to zoom' }
      // React Flow disables Zoom out at minZoom, which fitView reaches on a wide graph; a click would
      // then wait out the action timeout.
      if (!(await button.first().isEnabled())) return { skipped: 'already at the minimum zoom' }
      const from = now()
      await button.first().click()
      await frames(page)
      return { ms: now() - from }
    },
  },
]

// ---- scenario definitions ---------------------------------------------------------------------------------

const F1 = {
  id: 'F1',
  title: 'Entities list (service)',
  core: true,
  url: () => '/entities?blueprint=service',
  ready: async ({ page }) => {
    // The footer's "<n> total" only reads above zero once the rows are in.
    await visible(page.getByText(/^[1-9][\d,.]* total$/))
    return { marker: 'rows and total' }
  },
  actions: [
    { name: 'next page', run: (tools) => listAction(tools, () => tools.page.getByRole('button', { name: 'Next page' }).click()) },
    { name: 'sort by Updated', run: (tools) => listAction(tools, () => tools.page.getByRole('button', { name: /^Updated/ }).first().click()) },
    {
      name: 'type a search',
      async run(tools) {
        const token = tools.env.anchors.token
        if (!token) return { skipped: 'no search token' }
        await openToggle(tools.page, 'Filters')
        return listAction(tools, () => tools.page.getByRole('textbox', { name: 'Search' }).fill(token))
      },
    },
    {
      name: '60 rows per page',
      run: (tools) => listAction(tools, async () => {
        await tools.page.getByLabel('Rows per page').first().click()
        await tools.page.getByRole('option', { name: '60 / page' }).click()
      }),
    },
  ],
}

/** An entity page is ready when its History section has loaded (and the Rules section with conformance on). */
async function entityPageReady({ page, watcher }, identifier) {
  await visible(page.getByText(identifier, { exact: false }).first())
  await visible(page.getByRole('heading', { name: 'History' }))
  const deadline = Date.now() + READY_TIMEOUT_MS
  while (watcher.finished((record) => /\/events$/.test(record.path)).length === 0) {
    if (Date.now() > deadline) throw new Error('the history request never finished')
    await sleep(50)
  }
  return { marker: 'history' }
}

const F2 = {
  id: 'F2',
  title: 'Entity page (hub service, then a workload)',
  core: true,
  needsAnchors: ['hub'],
  url: ({ anchors }) => `/entities/service/${encodeURIComponent(anchors.hub.identifier)}`,
  ready: (tools) => entityPageReady(tools, tools.env.anchors.hub.identifier),
  actions: [
    {
      name: 'open a workload (client-side navigation)',
      async run(tools) {
        const workload = tools.env.anchors.hubWorkload
        if (!workload) return { skipped: 'no workload of the hub service' }
        const from = tools.now()
        await tools.page.evaluate((path) => {
          window.history.pushState({}, '', path)
          window.dispatchEvent(new PopStateEvent('popstate'))
        }, `/entities/workload/${encodeURIComponent(workload.identifier)}`)
        await visible(tools.page.getByText(workload.identifier, { exact: false }).first())
        await nextFinished(tools, (record) => /\/events$/.test(record.path), from)
        await frames(tools.page)
        return { ms: tools.now() - from }
      },
    },
  ],
}

const F3 = {
  id: 'F3',
  title: 'Entity editor (median service), pickers ready',
  core: true,
  needsAnchors: ['median'],
  url: ({ anchors }) => `/entities/${anchors.median.id}/edit`,
  async ready({ page, watcher, now }) {
    await visible(page.getByRole('heading', { name: 'Edit entity' }))
    await visible(page.getByRole('textbox', { name: /^Identifier/ }))
    const formAt = now()
    // "Pickers ready" = no entity-list request pending for 500 ms after the form rendered (every relation target's pool).
    const deadline = Date.now() + READY_TIMEOUT_MS
    for (;;) {
      const lists = watcher.records.filter(isEntityListRequest)
      const settledAt = quietAfter(lists.map((record) => ({ start: record.start, end: record.end })), formAt)
      if (Number.isFinite(settledAt) && now() - settledAt >= 500) return { marker: 'form', readyAt: formAt, details: { pickersReadyAt: settledAt } }
      if (Date.now() > deadline) return { marker: 'pickers-timeout', readyAt: formAt, details: { pickersReadyAt: undefined } }
      await sleep(100)
    }
  },
  async after({ watcher }, repetition) {
    await watcher.settled()
    const lists = watcher.records.filter(isEntityListRequest)
    return { listRequests: summarizeRequests(lists), pickersReadyAfterFormMs: repetition.marker === 'form' ? undefined : null }
  },
  actions: [],
}

const F4 = {
  id: 'F4',
  title: 'Entity graph (no filter)',
  core: true,
  url: () => '/entity-graph',
  ready: graphReady,
  actions: graphActions,
}

const F5 = {
  id: 'F5',
  title: 'Entity graph (service + api pills only)',
  core: false,
  url: () => '/entity-graph',
  ready: graphReady,
  actions: [
    {
      name: 'switch every pill off except service and api',
      async run(tools) {
        const { page, now } = tools
        await openToggle(page, /^Visibility/)
        const group = page.getByRole('group', { name: 'Blueprints' })
        const names = (await group.getByRole('checkbox').evaluateAll((boxes) => boxes.map((box) => ({ name: box.labels?.[0]?.innerText ?? '', checked: box.checked }))))
        const from = now()
        for (const { name, checked } of names) if (checked && name !== 'service' && name !== 'api') await group.getByText(name, { exact: true }).click()
        await frames(page)
        const framed = now()
        const state = await graphState(page, { above: -1, timeout: 30_000 })
        return { ms: Math.max(framed, state.readyAt ?? framed) - from, details: { outcome: state.marker, drawn: state.drawn } }
      },
    },
  ],
}

const F6 = {
  id: 'F6',
  title: 'Entity hierarchy',
  core: true,
  url: () => '/entity-hierarchy',
  ready: async ({ page }) => {
    await visible(page.getByRole('button', { name: /^Operations for / }).first())
    return { marker: 'first row' }
  },
  actions: [
    {
      name: 'expand all',
      async run({ page, now }) {
        const from = now()
        await page.getByRole('button', { name: 'Expand all' }).click()
        await frames(page)
        return { ms: now() - from, details: { rows: await page.getByRole('button', { name: /^Operations for / }).count() } }
      },
    },
    { name: 'scroll the window to the bottom in steps', run: ({ page }) => scrollToBottomInSteps(page) },
    {
      name: 'pin a domain (or the first row)',
      async run({ page, env, now }) {
        await page.evaluate(() => window.scrollTo(0, 0))
        await frames(page)
        const domain = env.anchors.domain
        const named = domain ? page.getByRole('button', { name: `Operations for ${domain.title}`, exact: true }) : undefined
        const useDomain = named && (await named.count()) > 0
        const from = now()
        await (useDomain ? named : page.getByRole('button', { name: /^Operations for / }).first()).click()
        await page.getByRole('menuitem', { name: 'Pin' }).click()
        await visible(page.getByText(/^Pinned: /))
        await frames(page)
        return { ms: now() - from, details: { pinned: useDomain ? 'domain' : 'first row' } }
      },
    },
  ],
}

const F7 = {
  id: 'F7',
  title: 'Errors report',
  core: true,
  url: () => '/ontology/errors',
  ready: async ({ page }) => {
    await visible(page.getByText('Entities checked', { exact: true }))
    await visible(page.getByLabel(/^Edit /).first())
    return { marker: 'summary and first row' }
  },
  actions: [
    { name: 'scroll to the bottom in steps', run: ({ page }) => scrollToBottomInSteps(page) },
    {
      name: 'toggle the Source class chip',
      async run({ page, now }) {
        const chip = page.getByRole('group', { name: 'Error types' }).getByText('Source').first()
        if ((await chip.count()) === 0) return { skipped: 'no Source chip' }
        const from = now()
        await chip.click()
        await frames(page)
        return { ms: now() - from }
      },
    },
  ],
}

const F8 = {
  id: 'F8',
  title: 'Bulk change (workload), preview',
  core: false,
  url: () => '/entities/bulk-change?blueprint=workload',
  ready: async ({ page }) => {
    await visible(page.getByText(/^Entities shown: /))
    return { marker: 'tree' }
  },
  actions: [
    {
      name: 'select up to 200, set Health, Preview (never Confirm)',
      async run({ page, now }) {
        const from = now()
        // Expand the whole tree. Select-all is used when the targets fit the 200 cap; otherwise group ("branch") boxes
        // are ticked one at a time, each undone when it would push the selection over the cap (the tree is windowed,
        // so only the mounted boxes can be reached; the figure actually selected is reported).
        await page.getByRole('button', { name: 'Expand all' }).click()
        await frames(page)
        const selectedCount = async () => Number(/\d+/.exec(await page.getByText(/^Selected: /).first().innerText())[0])
        const all = page.getByRole('checkbox', { name: /^Select all \d+ entities$/ })
        const available = (await all.count()) > 0 ? Number(/\d+/.exec(await all.first().getAttribute('aria-label'))[0]) : 0
        let selected = 0
        if (available > 0 && available <= 200) {
          await all.first().check()
          selected = available
        } else {
          const boxes = page.getByRole('checkbox', { name: /^Select (all \d+ entities in the branch of |(?!all ))/ })
          const total = await boxes.count()
          for (let index = 0; index < total && selected < 200; index += 1) {
            const box = boxes.nth(index)
            if (await box.isChecked()) continue
            await box.click()
            const now = await selectedCount()
            if (now > 200) await box.click()
            else selected = now
          }
        }
        if (selected === 0) return { skipped: 'no selectable rows' }
        await page.getByRole('button', { name: 'Confirm', exact: true }).click()
        const dialog = page.getByRole('dialog', { name: 'Bulk change', exact: true })
        await visible(dialog)
        const previewFrom = now()
        await dialog.getByRole('combobox', { name: 'Field to change' }).click()
        await page.getByRole('option', { name: 'Health', exact: true }).click()
        await dialog.getByRole('combobox', { name: 'Health', exact: true }).click()
        await page.getByRole('option', { name: 'degraded', exact: true }).click()
        const previewClickAt = now()
        await dialog.getByRole('button', { name: 'Preview', exact: true }).click()
        const summary = dialog.getByText(/^Will be updated: /)
        await visible(summary, { timeout: 60_000 })
        return {
          ms: now() - from,
          details: { selected, previewMs: now() - previewClickAt, dialogSteps: previewClickAt - previewFrom, summary: await summary.innerText() },
        }
      },
    },
  ],
}

const F9 = {
  id: 'F9',
  title: 'Conformance page and one rule',
  core: false,
  needs: 'conformance',
  url: () => '/ontology/conformance',
  ready: async ({ page }) => {
    await visible(page.getByRole('table').first())
    await visible(page.locator('tbody a').first())
    return { marker: 'table' }
  },
  actions: [
    {
      name: 'open the first rule',
      async run({ page, now }) {
        const from = now()
        await page.locator('tbody a').first().click()
        await page.waitForURL(/\/ontology\/conformance\/[^/]+$/)
        await visible(page.getByRole('heading').first())
        await page.getByRole('table').first().waitFor().catch(() => {})
        await frames(page)
        return { ms: now() - from }
      },
    },
  ],
}

const F10 = {
  id: 'F10',
  title: 'Blueprints page',
  core: false,
  needs: 'fillers',
  url: () => '/blueprints',
  ready: async ({ page }) => {
    await visible(page.getByLabel(/^Edit /).first())
    return { marker: 'table' }
  },
  actions: [],
}

const F11 = {
  id: 'F11',
  title: 'Entity graph while three API graph reads loop',
  core: false,
  url: () => '/entity-graph',
  async before(env) {
    const statuses = {}
    let stopped = false
    const loops = Array.from({ length: 3 }, async () => {
      while (!stopped) {
        try {
          const { status } = await env.session.get('/api/v1/entities/graph', { expected: [200, 400, 429, 500, 503] })
          statuses[status] = (statuses[status] ?? 0) + 1
          if (status !== 200) await sleep(200)
        } catch {
          statuses.failed = (statuses.failed ?? 0) + 1
          await sleep(500)
        }
      }
    })
    return { async stop() { stopped = true; await Promise.all(loops); return { backgroundStatuses: statuses } } }
  },
  ready: graphReady,
  actions: [],
}

export const SCENARIOS = [F1, F2, F3, F4, F5, F6, F7, F8, F9, F10, F11, ENTITY_MATRIX_SCENARIO, FRAME_SCENARIO, DEPLOYMENT_FRAME_SCENARIO]

/** The identifiers the scenarios need, resolved through the API: id, identifier and title of each anchor. */
export async function resolveAnchors(session, truthAnchors) {
  const lookup = async (blueprint, identifier) => {
    if (!blueprint || !identifier) return undefined
    const response = await session.get(`/api/v1/entities?blueprint=${encodeURIComponent(blueprint)}&identifier=${encodeURIComponent(identifier)}&pageSize=1`)
    const item = response.json().items?.[0]
    return item ? { id: item.id, identifier: item.identifier, title: item.title ?? item.identifier } : undefined
  }
  const median = await lookup(truthAnchors.medianService?.blueprint, truthAnchors.medianService?.identifier)
  const hub = await lookup(truthAnchors.mostDependedOnService?.blueprint, truthAnchors.mostDependedOnService?.identifier)
  const hubWorkload = hub ? await lookup('workload', `${hub.identifier}-production`) : undefined
  const domain = await lookup(truthAnchors.topDomain?.blueprint, truthAnchors.topDomain?.identifier)
  return { median, hub, hubWorkload, domain, token: median?.identifier.split('-')[0] }
}
