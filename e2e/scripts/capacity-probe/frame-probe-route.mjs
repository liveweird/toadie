// Only the probe's Playwright page receives these assets. Keep the graph's tree-only request
// and run the actual frame model, geometry, controls and renderer on its resulting positions.
const FRAME_GATE = /(?<layout>[\w$]+)=(?<treeOnly>[\w$]+)\?[\w$]+:(?<createFrames>[\w$]+\([\w$]+,[\w$]+\))(?=;return\{folded:[\w$]+,frameLayout:\k<layout>,selectedHierarchyEdges:[\w$]+,treeOnly:\k<treeOnly>,request:\k<treeOnly>\?)/g
const VIEWPORT_INIT = /onInit:(?<initialize>[\w$]+)(?=,onNodesChange:[\w$]+,onNodeDragStart:[\w$]+,onNodeDragStop:[\w$]+,[^{}]*onlyRenderVisibleElements:)/g
const GRAPH_ASSET = /^\/assets\/EntityGraph-[\w-]+\.js$/
const WORKER_ASSET = /^\/assets\/graphLayoutWorker-[\w-]+\.js$/

// Since 2.86.0 the app frames the tree-only layout itself: the frame model is built
// unconditionally, so there is no gate to lift and the asset is served as it is.
const NATIVE_FRAMES = /(?<layout>[\w$]+)=[\w$]+\([\w$]+,[\w$]+\)(?=;return\{folded:[\w$]+,frameLayout:\k<layout>,selectedHierarchyEdges:[\w$]+,treeOnly:[\w$]+,request:)/g

export function enableFrameLayout(script) {
  const gates = [...script.matchAll(FRAME_GATE)].length
  if (gates === 0 && [...script.matchAll(NATIVE_FRAMES)].length === 1) return script
  if (gates !== 1) throw new Error(`expected exactly one compiled frame-model gate, found ${gates} frame-model gates`)
  return script.replace(FRAME_GATE, '$<layout>=$<createFrames>')
}

function exposeFrameViewport(script) {
  const callbacks = [...script.matchAll(VIEWPORT_INIT)].length
  if (callbacks !== 1) throw new Error(`expected exactly one compiled graph viewport initializer, found ${callbacks}`)
  return script.replace(VIEWPORT_INIT, 'onInit:(instance)=>{globalThis.__capacityFrameFlow=instance;$<initialize>(instance)}')
}

// Measure compute inside the worker, separately from structured clone and message delivery.
const WORKER_TIMING = `{
  const starts = new Map();
  const send = self.postMessage.bind(self);
  self.addEventListener('message', ({ data }) => starts.set(data.id, performance.now()));
  self.postMessage = (reply) => {
    const start = starts.get(reply.id);
    starts.delete(reply.id);
    return send({ ...reply, __capacityLayoutMs: performance.now() - start });
  };
}\n`

function observeLayoutWorkers(assetPattern) {
  const asset = new RegExp(assetPattern)
  const runs = []
  globalThis.__capacityFrameWorkerRuns = runs
  const NativeWorker = globalThis.Worker
  globalThis.Worker = class extends NativeWorker {
    constructor(url, options) {
      super(url, options)
      if (!asset.test(new URL(url, location.href).pathname)) return
      const pending = new Map()
      const postMessage = this.postMessage.bind(this)
      this.postMessage = (message) => {
        pending.set(message.id, { nodes: message.request.nodes.length, start: performance.now() })
        return postMessage(message)
      }
      this.addEventListener('message', ({ data }) => {
        const request = pending.get(data.id)
        if (!request) return
        pending.delete(data.id)
        runs.push({
          nodes: request.nodes,
          ms: data.__capacityLayoutMs,
          roundTripMs: performance.now() - request.start,
          outcome: data.error ? 'failed' : 'complete',
        })
      })
    }
  }
}

export async function installFrameProbeRoute(page) {
  let patched = false
  let workerPatched = false
  let failure
  const origin = new URL(page.url()).origin
  await page.addInitScript(observeLayoutWorkers, WORKER_ASSET.source)
  await page.route((url) => url.origin === origin && (GRAPH_ASSET.test(url.pathname) || WORKER_ASSET.test(url.pathname)), async (route) => {
    try {
      const response = await route.fetch({ maxRedirects: 0 })
      if (!response.ok()) throw new Error(`frame probe asset returned HTTP ${response.status()}`)
      const script = await response.text()
      const headers = { ...response.headers() }
      delete headers['content-encoding']
      delete headers['content-length']
      delete headers.etag
      if (GRAPH_ASSET.test(new URL(route.request().url()).pathname)) {
        patched = true
        await route.fulfill({ response, headers, body: exposeFrameViewport(enableFrameLayout(script)) })
      } else {
        workerPatched = true
        await route.fulfill({ response, headers, body: WORKER_TIMING + script })
      }
    } catch (error) {
      failure = error
      await route.abort()
    }
  })
  return ({ includeWorker = false } = {}) => {
    if (failure) throw failure
    if (!patched) throw new Error('Entity graph frame probe did not load the patched production asset')
    if (includeWorker && !workerPatched) throw new Error('Entity graph frame probe did not load the instrumented layout worker asset')
  }
}
