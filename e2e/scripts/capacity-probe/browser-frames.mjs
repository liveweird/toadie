// Capacity-only measurement of the hierarchy frames that the shipped large-canvas gate omits.
// The fail-closed route helper changes that one gate in the production asset, so this scenario
// exercises the real model, geometry, controls and React Flow renderer.

import { READY_TIMEOUT_MS } from './browser.mjs'
import { installFrameProbeRoute } from './frame-probe-route.mjs'

const validators = new WeakMap()
const LARGE_GRAPH_NODES = 300
export const fullCanvasOutcome = (total) => total > LARGE_GRAPH_NODES ? 'already-full' : 'under-gate'
const twoFrames = (page) => page.evaluate(() => new Promise((resolve) => {
  const timeout = setTimeout(() => resolve('timeout'), 250)
  requestAnimationFrame(() => requestAnimationFrame(() => {
    clearTimeout(timeout)
    resolve('frames')
  }))
}))

async function stage(name, run) {
  try {
    return await run()
  } catch (error) {
    throw new Error(`${name}: ${error?.message ?? error}`)
  }
}

async function frameStats(page, modeled) {
  return page.evaluate((modelCount) => {
    const wrapper = document.querySelector('[data-testid="rf__wrapper"]')?.getBoundingClientRect()
    const frames = [...document.querySelectorAll('.react-flow__viewport-portal > div')]
    const depthCounts = {}
    for (const frame of frames) {
      const depth = frame.getAttribute('data-depth') ?? 'unknown'
      depthCounts[depth] = (depthCounts[depth] ?? 0) + 1
    }
    if (!wrapper) return { modeled: modelCount ?? frames.length, mounted: frames.length, visible: 0, depthCounts }
    const visible = frames.filter((frame) => {
      const box = frame.getBoundingClientRect()
      return box.right > wrapper.left && box.left < wrapper.right && box.bottom > wrapper.top && box.top < wrapper.bottom
    }).length
    // ClusterFrames maps every model frame to one ViewportPortal child. Unlike the entities and
    // edges, those decoration elements are not virtualized, so model and mount counts are equal.
    return { modeled: modelCount ?? frames.length, mounted: frames.length, visible, depthCounts }
  }, modeled)
}

const frameSignature = (page) => page.locator('.react-flow__viewport-portal').evaluate((portal) => (
  [...portal.children].map((frame) => `${frame.getAttribute('data-depth')}:${frame.textContent}`).join('|')
))

async function frameAnchor(page, hierarchy) {
  const blueprint = hierarchy === 'composition' ? 'service' : 'cluster'
  return page.evaluate((wanted) => {
    const flow = globalThis.__capacityFrameFlow
    const distance = ({ position }) => Math.abs(position.x) + Math.abs(position.y)
    const roots = flow?.getNodes().filter((candidate) => (
      candidate.data.frameRoot && candidate.data.apiNode.blueprint === wanted
    )) ?? []
    const node = roots.reduce((nearest, candidate) => (
      !nearest || distance(candidate) < distance(nearest) ? candidate : nearest
    ), undefined)
    if (!node) return null
    const width = node.measured?.width ?? node.width ?? 0
    const height = node.measured?.height ?? node.height ?? 0
    return {
      blueprint: wanted,
      id: node.id,
      x: node.position.x + width / 2,
      y: node.position.y + height / 2,
      farthestRoot: roots.reduce((farthest, root) => Math.max(farthest, distance(root)), 0),
    }
  }, blueprint)
}

async function centerOnAnchor(page, anchor) {
  const accepted = await page.evaluate(async ({ x, y }) => (
    globalThis.__capacityFrameFlow?.setCenter(x, y, { zoom: 0.65, duration: 0 }) ?? false
  ), anchor)
  const paint = await twoFrames(page)
  return {
    outcome: accepted === false ? 'rejected' : 'centered',
    paint,
    transform: await page.locator('.react-flow__viewport').getAttribute('style'),
  }
}

async function interactionTimings(page) {
  return page.evaluate(async () => {
    const flow = globalThis.__capacityFrameFlow
    if (!flow) throw new Error('graph viewport is unavailable')
    const paint = () => new Promise((resolve) => {
      const deadline = setTimeout(() => resolve('timeout'), 500)
      requestAnimationFrame(() => requestAnimationFrame(() => {
        clearTimeout(deadline)
        resolve('frames')
      }))
    })

    // Time identical viewport changes on the real renderer, excluding automation input latency.
    const beforeZoom = flow.getViewport()
    const zoomFrom = performance.now()
    await flow.zoomIn({ duration: 0 })
    const zoomPaint = await paint()
    const zoomMs = performance.now() - zoomFrom
    const beforePan = flow.getViewport()
    if (beforePan.zoom === beforeZoom.zoom) throw new Error('zoom did not move the graph viewport')

    const panFrom = performance.now()
    await flow.setViewport({ ...beforePan, x: beforePan.x + 64, y: beforePan.y + 32 }, { duration: 0 })
    const panPaint = await paint()
    const panMs = performance.now() - panFrom
    const afterPan = flow.getViewport()
    if (afterPan.x === beforePan.x && afterPan.y === beforePan.y) throw new Error('pan did not move the graph viewport')
    return { outcome: 'measured', panMs, panPaint, zoomMs, zoomPaint }
  })
}

/** The Alert titles of a layout that timed out and (since 2.71.1) of one that crashed. */
export const GRAPH_LAYOUT_FAILED = ['The graph layout did not finish', 'The graph could not be laid out']

async function showLargeCanvas(page, now, total) {
  const leave = page.getByRole('button', { name: 'Leave the top-level view' })
  if ((await leave.count()) > 0) await leave.click()
  const initial = await page.waitForFunction(({ expected, failed }) => {
    const drawn = Number(document.querySelector('[data-testid="rf__wrapper"]')?.getAttribute('data-drawn-nodes') ?? 0)
    const text = document.querySelector('main')?.textContent ?? ''
    if (drawn === expected) return { outcome: 'full', drawn }
    const gate = [...document.querySelectorAll('[role="region"]')].some((region) => {
      const title = region.getAttribute('aria-labelledby')
      return region.getAttribute('aria-label') === 'Large graph'
        || (title && document.getElementById(title)?.textContent?.trim() === 'Large graph')
    })
    if (gate) return { outcome: 'gate', drawn }
    if (failed.some((title) => text.includes(title))) return { outcome: 'failed', drawn }
    return false
  }, { expected: total, failed: GRAPH_LAYOUT_FAILED }, { polling: 50, timeout: 10_000 }).then((handle) => handle.jsonValue())
  if (initial.outcome === 'full') {
    return { outcome: fullCanvasOutcome(total), drawn: initial.drawn, ms: 0 }
  }
  if (initial.outcome === 'failed') return { ...initial, ms: 0 }
  const gate = page.getByRole('region', { name: 'Large graph' })
  const from = now()
  await gate.getByRole('button', { name: 'Show everything' }).click()
  const handle = await page.waitForFunction(({ expected, failed }) => {
    const drawn = Number(document.querySelector('[data-testid="rf__wrapper"]')?.getAttribute('data-drawn-nodes') ?? 0)
    const text = document.querySelector('main')?.textContent ?? ''
    if (drawn === expected) return { outcome: 'drawn', drawn }
    if (failed.some((title) => text.includes(title))) return { outcome: 'failed', drawn }
    return false
  }, { expected: total, failed: GRAPH_LAYOUT_FAILED }, { polling: 50, timeout: 65_000 })
  const state = await handle.jsonValue()
  await twoFrames(page)
  return { ...state, ms: now() - from }
}

async function openFrameLevels(page) {
  const trigger = page.getByRole('button', { name: /^Frame levels/ })
  if ((await trigger.getAttribute('aria-expanded')) !== 'true') await trigger.evaluate((button) => button.click())
  const controlled = await trigger.getAttribute('aria-controls')
  const dropdown = controlled
    ? page.locator(`[id="${controlled}"]`)
    : page.locator('.mantine-Popover-dropdown:visible').last()
  const checkboxes = dropdown.getByRole('checkbox')
  await checkboxes.first().waitFor({ state: 'visible' })
  return checkboxes
}

async function closeFrameLevels(page) {
  const trigger = page.getByRole('button', { name: /^Frame levels/ })
  if ((await trigger.getAttribute('aria-expanded')) === 'true') await trigger.evaluate((button) => button.click())
}

async function keepOnlyRepresentativeLevel(page, hierarchy) {
  const checkboxes = await openFrameLevels(page)
  const wanted = hierarchy === 'composition' ? 'Service' : 'Cluster'
  const selected = await checkboxes.evaluateAll((inputs, target) => {
    const choices = inputs.map((input) => ({
      input,
      label: (input.labels?.[0]?.textContent ?? '').trim(),
    }))
    const choice = choices.find(({ label }) => label === target || label.endsWith(` › ${target}`))
    if (!choice) return { wanted: target, labels: choices.map(({ label }) => label) }
    for (const candidate of choices) {
      const keep = candidate === choice
      if (candidate.input.checked !== keep) candidate.input.click()
    }
    return { label: choice.label }
  }, wanted)
  if (!selected.label) throw new Error(`frame level ${wanted} not found among ${selected.labels.join(', ')}`)
  await checkboxes.first().evaluate((input) => {
    const dropdown = input.closest('.mantine-Popover-dropdown')
    const checked = [...dropdown.querySelectorAll('input[type="checkbox"]:checked')]
    if (checked.length !== 1) throw new Error(`expected one selected frame level, found ${checked.length}`)
  })
  await closeFrameLevels(page)
  await twoFrames(page)
  return selected
}

async function showAllFrameLevels(page) {
  const checkboxes = await openFrameLevels(page)
  const count = await checkboxes.count()
  if (count === 0) throw new Error('the selected hierarchy exposes no frame levels')
  await checkboxes.evaluateAll((inputs) => {
    for (const input of inputs) if (!input.checked) input.click()
  })
  await closeFrameLevels(page)
  await twoFrames(page)
  return count
}

export function verifiedWorker(worker) {
  if (!worker) throw new Error('no matching layout worker result was observed')
  if (worker.outcome !== 'complete' || !Number.isFinite(worker.ms) || !Number.isFinite(worker.roundTripMs)) {
    throw new Error(`invalid layout worker result ${JSON.stringify(worker)}`)
  }
  return worker
}

async function measureHierarchy(page, hierarchy, nodes, rung) {
  const runs = await page.evaluate(() => globalThis.__capacityFrameWorkerRuns ?? [])
  const worker = await stage(`${hierarchy} worker result`, () => verifiedWorker(runs.findLast((run) => run.nodes === nodes)))
  const levelCount = await stage(`${hierarchy} all-level reset`, () => showAllFrameLevels(page))
  const signature = await stage(`${hierarchy} frame signature`, () => frameSignature(page))
  if (!signature) throw new Error(`${hierarchy} frame signature: no rendered frames`)
  const allCount = (await frameStats(page)).mounted
  const selectedLevel = await stage(
    `${hierarchy} representative-level selection`,
    () => keepOnlyRepresentativeLevel(page, hierarchy),
  )
  const anchor = await stage(`${hierarchy} selected frame-root anchor`, () => frameAnchor(page, hierarchy))
  if (!anchor) throw new Error(`${hierarchy} selected frame-root anchor: no expanded root at ${selectedLevel.label}`)
  const selectedPose = await stage(`${hierarchy} selected-level pose`, () => centerOnAnchor(page, anchor))
  // Frame filtering changes paint only: the modeled frame count remains the all-level count while
  // the portal mounts only the chosen level. Keeping both numbers makes that distinction explicit.
  const selectedStats = await frameStats(page, allCount)
  if (selectedStats.visible === 0) throw new Error(`${hierarchy} selected-level pose: no frame intersects the viewport (${selectedStats.mounted} mounted; ${selectedPose.transform})`)
  const selected = {
    ...selectedStats,
    pose: selectedPose,
    ...await stage(`${hierarchy} selected-level pan/zoom`, () => interactionTimings(page)),
  }
  await stage(`${hierarchy} restore all frame levels`, () => showAllFrameLevels(page))
  const allPose = await stage(`${hierarchy} all-level pose`, () => centerOnAnchor(page, anchor))
  const allStats = await frameStats(page)
  if (allStats.visible === 0) throw new Error(`${hierarchy} all-level pose: no frame intersects the viewport`)
  const all = { ...allStats, pose: allPose, ...await stage(`${hierarchy} all-level pan/zoom`, () => interactionTimings(page)) }
  const reducedMounted = selected.mounted < all.mounted
  if (rung >= 10_000 && !reducedMounted) {
    throw new Error(`${hierarchy} representative-level filter did not reduce mounted frames (${all.mounted} to ${selected.mounted})`)
  }
  const depths = Object.entries(allStats.depthCounts).filter(([depth]) => depth !== 'unknown')
  const deepestFrameDepth = Math.max(-1, ...depths.map(([depth]) => Number(depth)))
  const widestFrameDepth = [...depths]
    .sort(([aDepth, aCount], [bDepth, bCount]) => bCount - aCount || Number(aDepth) - Number(bDepth))[0]?.[0]
  return {
    hierarchy,
    levels: levelCount,
    deepestFrameDepth,
    widestFrameDepth: widestFrameDepth === undefined ? undefined : Number(widestFrameDepth),
    workerObserved: true,
    worker,
    anchor,
    all,
    selectedLevel,
    reducedMounted,
    selected,
  }
}

async function measureFrameScenario({ page, env, now }, hierarchy) {
  const graph = (await env.session.get('/api/v1/entities/graph')).json()
  const nodes = graph.nodes.length
  const edges = graph.edges.length
  const picker = page.getByRole('combobox', { name: 'Hierarchy', exact: true })
  if ((await picker.inputValue()).toLowerCase() !== hierarchy) throw new Error(`Expected ${hierarchy} hierarchy`)
  const from = now()
  const canvas = await stage(`${hierarchy} large-canvas gate`, () => showLargeCanvas(page, now, nodes))
  if (!['drawn', 'already-full', 'under-gate'].includes(canvas.outcome)) {
    return { ms: canvas.ms, details: { nodes, edges, canvas } }
  }
  await stage(`${hierarchy} worker asset validation`, () => validators.get(page)({ includeWorker: true }))
  const measurement = await measureHierarchy(page, hierarchy, nodes, env.rung)
  return { ms: now() - from, details: { nodes, edges, canvas, ...measurement } }
}

function frameScenario(id, title, actionName, hierarchy) {
  return {
    id,
    title,
    core: false,
    optIn: true,
    url: () => '/entity-graph',
    async setup({ page }) {
      validators.set(page, await installFrameProbeRoute(page))
      await page.addInitScript((value) => {
        localStorage.setItem('toadie.viewSettings.entityGraph.hierarchy', JSON.stringify(value))
      }, hierarchy)
    },
    async ready({ page }) {
      const handle = await page.waitForFunction(() => {
        const drawn = Number(document.querySelector('[data-testid="rf__wrapper"]')?.getAttribute('data-drawn-nodes') ?? 0)
        const gate = (document.querySelector('main')?.textContent ?? '').includes('Large graph')
        return drawn > 0 || gate ? { drawn, marker: drawn > 0 ? 'canvas' : 'gate' } : false
      }, undefined, { polling: 50, timeout: READY_TIMEOUT_MS })
      const state = await handle.jsonValue()
      validators.get(page)()
      return { marker: state.marker, details: { drawn: state.drawn } }
    },
    actions: [{ name: actionName, run: (tools) => measureFrameScenario(tools, hierarchy) }],
  }
}

export const FRAME_SCENARIO = frameScenario('F13', 'Entity graph Composition frames', 'measure deep composition frames', 'composition')
export const DEPLOYMENT_FRAME_SCENARIO = frameScenario('F14', 'Entity graph Deployment frames', 'measure wide deployment frames', 'deployment')
