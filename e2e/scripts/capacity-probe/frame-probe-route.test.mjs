import assert from 'node:assert/strict'
import test from 'node:test'
import { enableFrameLayout, installFrameProbeRoute } from './frame-probe-route.mjs'

const graph = 'c=s?Z:mt(n,e);return{folded:e,frameLayout:c,selectedHierarchyEdges:a,treeOnly:s,request:s?$e(e,a,o):other}'

test('the frame probe replaces only the frame-model gate and keeps the tree layout request', () => {
  assert.equal(enableFrameLayout(graph), 'c=mt(n,e);return{folded:e,frameLayout:c,selectedHierarchyEdges:a,treeOnly:s,request:s?$e(e,a,o):other}')
})

test('the frame probe refuses an unrecognized or ambiguous compiled asset', () => {
  assert.throws(() => enableFrameLayout('c=s?Z:mt(n,e)'), /found 0 frame-model gates/)
  // 2.86.0 builds the frame model unconditionally: served unchanged, but only when unambiguous.
  const native = 'c=mt(n,e);return{folded:e,frameLayout:c,selectedHierarchyEdges:a,treeOnly:s,request:s?ft(e.nodes,c,o):other}'
  assert.equal(enableFrameLayout(native), native)
  assert.throws(() => enableFrameLayout(`${native}\n${native}`), /found 0 frame-model gates/)
  assert.throws(() => enableFrameLayout(`${graph}\n${graph}`), /found 2 frame-model gates/)
})

test('the frame probe routes only same-origin hashed assets and verifies the worker patch separately', async () => {
  const origin = 'http://127.0.0.1:8081'
  const graphUrl = new URL('/assets/EntityGraph-12345.js', origin)
  const workerUrl = new URL('/assets/graphLayoutWorker-abcde.js', origin)
  let matches, handleRoute
  const validate = await installFrameProbeRoute({
    url: () => `${origin}/entity-hierarchy`,
    addInitScript: async () => {},
    route: async (match, handler) => { matches = match; handleRoute = handler },
  })
  assert.equal(matches(graphUrl), true)
  assert.equal(matches(workerUrl), true)
  assert.equal(matches(new URL(graphUrl.pathname, 'http://127.0.0.1:9999')), false)
  assert.equal(matches(new URL('/api/v1/entities/graph', origin)), false)
  assert.throws(() => validate(), /did not load the patched production asset/)

  async function intercept(url, script) {
    let resolved
    await handleRoute({
      request: () => ({ url: () => url.href }),
      fetch: async (options) => {
        assert.deepEqual(options, { maxRedirects: 0 })
        return { ok: () => true, text: async () => script, headers: () => ({ 'content-encoding': 'gzip', 'content-length': '10' }) }
      },
      fulfill: async (result) => { resolved = result },
      abort: async () => assert.fail('known asset should be served'),
    })
    return resolved
  }

  const viewport = 'onInit:Rt,onNodesChange:Wt,onNodeDragStart:Kt,onNodeDragStop:qt,forceColorMode:n,onlyRenderVisibleElements:Ae(n)'
  const patchedGraph = await intercept(graphUrl, `${graph}\n${viewport}`)
  assert.ok(patchedGraph.body.startsWith(enableFrameLayout(graph)))
  assert.match(patchedGraph.body, /globalThis\.__capacityFrameFlow=instance;Rt\(instance\)/)
  assert.doesNotThrow(() => validate())
  assert.throws(() => validate({ includeWorker: true }), /did not load the instrumented layout worker/)
  const worker = await intercept(workerUrl, '// Layout worker')
  assert.match(worker.body, /__capacityLayoutMs/)
  assert.deepEqual(worker.headers, {})
  assert.doesNotThrow(() => validate({ includeWorker: true }))
})
