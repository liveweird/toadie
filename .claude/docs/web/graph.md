# The Graph page (`web/`)

Part of the frontend guide; the rules every page shares are in [`web/CLAUDE.md`](../../../web/CLAUDE.md).

## The Graph page (`pages/Graph.tsx`)

`@xyflow/react` (React Flow 13) + `@dagrejs/dagre` draw `GET /api/v1/files/graph` (behind `CatalogToolbar`'s HEADER
mode, 2.4.2 — it renders the page's whole title row: Filters, Visibility (holding the kind pills AND the relation-family
chips, gray since 2.4.2, as its `pills` prop) and the lens picker, with the layout control, Reset layout/Expand all and
the **Legend** popover riding `children` on that SAME row; the relation-family chips themselves stay separate and
unpersisted, and the canvas fills the remaining viewport through the theme's `.fillPage`/`.fillPageCanvas` flex pair
sized from the AppShell's own CSS vars, never a page-local `calc`); both deps ride the lazy `/graph` chunk — keep them
out of eagerly-imported modules. The pure shaping lives in `utils/graphLayout.ts` (`filterGraph` relation-family
filtering + orphaned-MISSING-node pruning — stored nodes are the filter's own result and are never pruned by a relation
chip, `layoutGraph` dagre-LR → React Flow nodes/edges, `applyManualPositions` the manual-mode overlay) and carries the
unit-test coverage; **unit tests stub `@xyflow/react`** (happy-dom can't give it real DOM measurement — see
`Graph.test.tsx`'s `vi.mock`; the stub ignores unknown props, so every prop the page relies on must be surfaced in it
explicitly), and e2e exercises the real canvas. The custom node (`components/CatalogGraphNode.tsx`) styles by status
through Mantine CSS vars only, and the canvas `forceColorMode` follows `useComputedColorScheme` (13.x renamed
`colorMode`; its default is now the system scheme, which would ignore the in-app theme switch) — never hardcode colors
there. Its face is **name + `spec.type`** (the namespace deliberately does NOT ride the node — it says `default` for
almost every file; a kind with no type, i.e. User and every MISSING node, simply leaves the second line blank, so the
fixed `GRAPH_NODE_HEIGHT` box is unchanged). The name owns the WHOLE first line and the kind badge sits on the second
beside the type — the badge was previously `position: absolute` over the first line, so long names ran underneath it
instead of ellipsizing, and putting it merely *beside* the name is no better: a `2 COMPONENT` badge is over half the
200px box, which leaves room for about eight characters (`checkout-service` became `checko…`). On that second row the
type is `flex: 1` **with `minWidth: 0`** — without it a flex item never shrinks below its content width and `truncate`
silently no-ops. **Truncation must stay CSS `text-overflow`, never a JS slice** — `graph.spec.ts` locates nodes by
`getByText(name, { exact: true })` on long generated names, which needs the full string intact in one text node. The
name carries the app's ONLY Mantine `Tooltip` (themed in `theme.ts`; every other hover text is a native `title`
attribute, which cannot hold badges): name, namespace, title and tag badges, all fed by the graph payload — `GraphNode`
gained `type` and `tags` for exactly this, while `description` is deliberately kept OFF the wire (2000 chars per file,
and no list-style DTO carries it either). **Namespace frames**: when the visible graph spans TWO OR MORE namespaces,
each is drawn inside a labelled region behind its nodes. Two halves, both needed — a bounding box alone would be
meaningless, since the layout otherwise scatters a namespace through the ranks. (1) `layoutGraph` builds the compound
dagre graph and assigns each namespace member a layout-only parent. Parent ids are allocated against the request's real
node ids. Each parent needs an explicit `setNode(id, {})` (a `setParent`-created node has an `undefined` label and
dagre's `updateInputGraph` skips it), never a per-cluster `rankdir` (that switches dagre onto its far less exercised
`recursiveClusterLayout`), and `nodesep` widens to 36 while grouped because the cluster gap comes out at `nodesep + 40`
and the frame chrome has to fit in it. (2) `clusterFrames(nodes, NAMESPACE_CLUSTER.keyOf)` derives the rectangles from
the members' LIVE positions, so Manual-mode drags stretch a frame with no extra machinery — a node's namespace is DATA,
so dragging must never be constrained by a box, and overlapping frames are the honest result. The frames render through
`components/ClusterFrames.tsx` (renamed from `NamespaceFrames.tsx` in v1.25.0 when the shaping generalized — see "Entity
graph & hierarchy" below) into React Flow's **`ViewportPortal`** at `z-index: -1`, deliberately NOT as nodes: they must
not be selectable, hit-testable, or counted where nodes are counted (the empty-state check, the `.react-flow__node` e2e
locators), and making them React Flow PARENT nodes would be worse still — a parent turns its members' positions
parent-RELATIVE, silently reinterpreting every absolute position already stored in the per-user layout document. A
single-namespace graph gets no frame and no clustering: the layout is byte-identical to before. **Two layout modes** (a
`SegmentedControl`): **Auto** = the dagre layout; **Manual** = `nodesDraggable`, dragged positions overlaid via
`applyManualPositions` and persisted **server-side per user** as ONE document (`{mode, positions, collapsed}` keyed by
node id, `GET`/`PUT /users/{id}/graph-layout` — `getGraphLayout`/`setGraphLayout` in `api/users.ts`, lifecycle anchor
`["graphLayoutController", userId]` in the query cache). **React Flow owns the live node state**: the page holds
nodes/edges in `useNodesState`/`useEdgesState`, `onNodesChange` receives 13.x's `NodeChangeset` and applies it with
`changes.applyTo(current)` inside the state updater (drags stay fluent; iterating the set yields the individual
changes), and a sync effect rebuilds the arrays from the dagre `baseLayout` + saved positions ONLY when structure, mode,
or the SAVED positions change — **never write `positions` on a mid-drag frame** (that was the v1.7.1 flicker fix: a
mid-gesture wholesale node-array replacement resets RF's internal drag state and blanks the canvas). Persist only on a
`dragging === false` change, accumulated across the whole batch (a multi-select drag ends several nodes in ONE changes
array — last-write-wins would drop all but one), and keep the stable `EMPTY_POSITIONS` constant as the no-layout
fallback (a fresh `?? {}` in a dep chain retriggers the sync effect every render). The wire PUT is a **wholesale replace
and the client MERGES**: the page holds the full map from the GET and updates only dragged entries — never prune to the
currently filtered nodes. Persistence is owned by `hooks/useGraphLayout.ts` (see the lifecycle rules below): drag stops
are debounced 600 ms; mode switches and **Reset layout** — which clears the positions while staying manual — request an
immediate save. A drag must never navigate: the `draggedRef` guard swallows the `onNodeClick` that React Flow fires
after a drag gesture. The viewport REFITS when the node SET changes (the `structureKey` effect over the sorted ids — the
`fitView` prop fires only at init, so a later filter would otherwise leave the new layout off-canvas at the old
pan/zoom) but never on drags, mode switches, or Reset. The re-fit effect's `structureKey` is derived from the LIVE
`nodes` state, never from `baseLayout`: React Flow's `fitView()` is queued and resolves against the nodes ITS store
holds once all are measured, and `baseLayout` changes one render before the new set reaches the `nodes` prop — keying
off `baseLayout` let the fit resolve against the previous, already-measured set and leave a re-added node off-canvas
(v2.2.1; surfaced by the Mantine 9.6 bump on CI, `graph.spec.ts`).

**The ranker (2.20.0).** Both canvases lay out with dagre's `tight-tree` ranker, always (`layoutOptions` in
`utils/graphLayout.ts`; `longest-path` throws on the compound graph clustering builds). The default network simplex is
insertion-order sensitive: the same 1,000-entity graph took 32 s in API payload order but 270–503 s in the order the app
builds it, against 3.9–6.5 s for `tight-tree` on the app's exact input. The optimal-order crossing heuristic is switched
off only by "Show everything" above `LARGE_GRAPH_NODES`.

**Persistence lifecycle.** Editing layout state requires a successfully loaded complete baseline;
mode, fold, expand/reset, and dragging stay disabled while it loads or after a load failure.
The page shows a named loading status and a safe inline error with Retry. The hook updates the
latest local document synchronously through functional edits, sends only one full-document PUT
at a time, and coalesces queued edits into the newest document. An immediate edit supersedes a
pending drag debounce. A failed PUT retains the newest local state and pauses writes until
explicit Retry; an older successful response cannot clear newer unsaved edits. Pending work and
failure state survive ordinary SPA navigation, while account changes and session/cache teardown
invalidate old work. The graph derives user id and login family from the same access-token
value, so cross-tab storage events cannot pair a new token with an old stored user id; the
stored-id fallback is only for tokens without usable identity claims. Keep the transport shared; never capture a bearer and replay it after logout.
The canvas uses only mode/positions/collapsed as shaping inputs: persistence status updates must
not rebuild live nodes or refit the viewport. This is ordering within one running SPA; browser
termination can lose unsaved work and separate tabs/devices still use last-write-wins server
semantics. No server revision or cross-tab conflict resolution is implied.

**Folding (v1.18.0)** — collapsible nodes. The pure rewrite is `utils/graphFold.ts` (`foldGraph`), run BETWEEN
`filterGraph` and the layout (`layoutPositions`, in the worker — see "Layout off the main thread (2.20.0)" below): chips
first, fold second, so a MISSING child a chip pruned is neither counted nor hidden. Containment is the Hierarchy's,
literally — `buildHierarchy` over the FULL payload, never over the chip-filtered graph, so a System stays collapsible
with "Part of system" off and the two views can never disagree about what belongs to what. Collapsing HIDES every
containment descendant; a forest node stays visible while ANY of its placements is open (a User under two Groups
survives one collapse) and, once hidden, is represented by the topmost collapsed ancestor of EVERY closed placement.
Every edge is redrawn between representatives: an edge into one of its own end's stand-ins is INTERNAL and dropped (the
containment edge itself, anything inside one collapsed subtree, that User's membership in each of its collapsed Groups —
never redrawn as one Group being a member of the other); the rest merge on `source|target|field` in first-seen order,
counting `relations` (label `dependsOn ×3` via `edgeLabel`) and `folded` (any hidden end → `FOLDED_EDGE_STYLE`, dashed).
Nodes with a DRAWN descendant get `fold` in their node data (`NodeFold`: `collapsed`, `descendants`, a stable `onToggle`
reached through a ref so the dagre memo never depends on positions). **The toggle is a SIBLING of the face, never a
child**: the face is `role="button"` (it opens the editor), and a control nested inside an interactive role is an axe
`nested-interactive` failure the e2e accessibility scan catches on `/graph`; the root became a plain positioned wrapper
holding the Handles, the face, and the absolutely positioned toggle. The toggle carries React Flow's own `nodrag nopan`
classes (a Manual-mode click would otherwise start a drag) and stops click propagation (anything inside the node wrapper
fires the page's navigating `onNodeClick`). Collapsed = a filled pill with the hidden count plus the face's
stacked-cards `COLLAPSED_FACE_STYLE` shadow, keyed by status like `STATUS_STYLE` and consumed by the legend so the
swatch cannot drift; expanded = a subtle chevron. The collapsed ids live in the per-user layout document
(`{mode, positions, collapsed}`, V24): every PUT sends the whole triple, a toggle persists IMMEDIATELY (a mode switch,
not a drag), the list is never pruned client- or server-side (the positions posture — an id of a filtered-out node just
waits), **Expand all** clears the WHOLE list including stale ids and shows only while a drawn node is collapsed, and **Reset
layout** clears positions only. The page test's React Flow stub surfaces the toggle (a button named from `data.fold`)
and the edges (`edge:<id>` spans with the label) — page-level assertions ride those, the rule matrix rides
`graphFold.test.ts`.

**Layout off the main thread (2.20.0).** dagre runs in a dedicated Web Worker (`utils/graphLayoutWorker.ts`, a
same-origin ES-module chunk — `worker: { format: 'es' }` in `vite.config.ts`; never `?worker&inline`: the CSP blocks a
`blob:` worker, see `.claude/docs/security.md`). The pure halves live in `utils/graphLayout.ts`:
`layoutPositions(LayoutRequest)` (the dagre call — ids and cluster keys in, top-left positions out), `materializeLayout`
(positions → React Flow nodes/edges) and `layoutGraph` (the two composed, for tests and one-shot callers). Both canvases
split their memo chain in two: a `structural` memo (the relation-chip-filtered graph, the containment forest, the fold
and — on the Entity graph — the Focus-thinned edges, yielding the folded graph plus its `LayoutRequest`) is the ONLY
input of the layout, and `baseLayout` DECORATES the answer (fold toggles and their `disabled` state, tier dots,
hierarchy/ownership edge styles). `hooks/useGraphLayoutWorker.ts` reports back the SAME structural object it answered,
so a result is always decorated against the graph its positions were computed for, never a newer one still pending.
`layoutReady`, the layout document arriving (`hooks/useStableIdSet.ts` keeps the collapsed Set's identity while its
members are unchanged), the blueprint registry and tier lookups (the Entity graph reads the registry for edge thinning
only while a Focus is set — pass nothing otherwise) therefore cannot re-run dagre; `Graph.test.tsx` /
`EntityGraph.layout.test.tsx` pin this with a spy on `layoutPositions`. Hook rules: request ids only increase and only
the LATEST id's result is reported; one job runs and only the newest waits behind it; once the running job is older than
`SUPERSEDE_GRACE_MS` (300 ms) a waiting job TERMINATES and respawns the worker (termination is the only cancellation a
dagre run has); `LAYOUT_DEADLINE_MS` (30 s) terminates it and reports `timeout` with a Retry; unmount terminates; with
no `Worker` global (happy-dom), a throwing constructor, or a worker that later fires an `error` event (it failed to LOAD
— CSP block, 404, a stale hashed chunk) the layout runs synchronously on the calling thread for that hook instance,
re-running the job in flight — the path the page tests take; an empty request is answered in render without a worker.
The previous result stays on screen while a newer layout is pending; with none yet the page shows a named
`role="status"` text, and `timeout`/`error` a red Alert with Retry and a hint, each under its own title — a crash never
says it "did not finish" (`components/GraphLayoutGate.tsx`, strings under `common.graphLayout.*`). **dagre can throw on
a small, valid graph** (2.71.1; dagrejs/dagre#537, still open on 2026-12-19, seen on 3.1.4 and 3.1.5): its crossing reduction can
contradict itself on nested clusters with many edges between them, depending on edge order, so `layoutPositions` retries
the same graph through `LAYOUT_RETRIES` — `network-simplex`, reversed edges, both, and only last
`disableOptimalOrderHeuristic`, which never hits the bug but draws heavily overlapping frames (53 pairs on the 75-node
graph pinned in `test/layoutCrashGraph.json`, none with the first retry). Past 8 s the remaining retries are skipped for
that last one, so the 30 s deadline cannot hide it. Keep it last, and never retry a request that already sets it (a
"Show everything" layout; `network-simplex` takes minutes at that size). Tests drive the hook with `test/fakeWorker.ts`
(the `createWorker` injection, or `vi.stubGlobal("Worker", FakeWorker)` behind the pages' default spawn) and fake
timers, never sleeps.

**The large-graph gate (2.20.0; opens folded since 2.22.0).** A canvas that would DRAW more than `LARGE_GRAPH_NODES`
(300, counted after relation chips and the fold) is not laid out unasked. It OPENS on the **top-level view** by itself
when that view helps — the **Show top level** fold, an OVERLAY collapsing the topmost DRAWN node of every tree (usually
the root, the first drawn level when a filter hides the roots; `topLevelFold` in `utils/graphGate.ts`) — and "helps" is
exactly: the fold draws strictly fewer nodes AND at most `LARGE_GRAPH_NODES` (`topLevel.fits` in
`hooks/useLargeGraphGate.ts`; a top level that is itself over the limit, or a graph with no hierarchy, would still be
gated, so the panel is the better first screen). The default overlay is DERIVED, never stored, so it follows every
filter, hierarchy-picker and relation-chip change; the first fold toggle turns it into an explicit overlay. It opens
only once the saved fold is FINAL (`useLargeGraphGate`'s `ready` argument, `layout.phase !== "loading"` on both pages; a
failed load counts as ready): an empty `collapsed` while the layout document loads would flash the overlay, and run a
wasted top-level layout, for a graph the saved fold is about to bring under the limit — until then the panel shows, as
it did before 2.22.0. Otherwise, and after the user leaves the overlay (the badge's clear button, **Expand all**),
`GraphLayoutGate kind="large"` ("Large graph") offers **Show top level** (only when it draws fewer nodes), **Show
everything** (bypasses the gate; above the limit the layout also drops dagre's optimal crossing-order heuristic, and
lays out only the containment/hierarchy tree — see "Group roots and the tree-only layout" below) and a hint to narrow
the selection first — **Show everything is reached through the badge's clear button (its tooltip says so), then the
panel**: the second click is a deliberate speed bump before a layout of several seconds, and there is no one-click Show
everything. The panel offers **Show top level** whenever the overlay in force is not already the top level and the top
level fits the limit, so an expand that pushes an explicit overlay over 300 nodes is never a dead end. Leaving the
overlay is remembered (`dismissed`) until the graph is back under the limit, so the default does not snap back under the
user's hand. All choices are transient `useState` inside `hooks/useLargeGraphGate.ts`: never persisted, and never
written to the per-user layout document, whose `positions` and `collapsed` lists are each capped at 1,000 ids
server-side (`users/GraphLayout.kt`) — a large-graph fold must not reach it (the default overlay included; a saved
manual layout still overlays its positions on whatever the folded layout draws, as it does for any saved fold). While
the overlay is active every fold toggle edits the overlay (nothing is saved, and node toggles do not wait for the layout
document), a gray `components/TopLevelBadge.tsx` (the Pinned-badge idiom) with a clear button sits beside Expand all,
and Expand all, while the overlay is active, ONLY leaves it (exactly the badge's clear button: the saved fold is the
user's and the overlay hides it rather than replacing it, so nothing is cleared or PUT); with no overlay active it
clears the saved list if it holds anything. Every choice resets as soon as the graph under the SAVED fold is back at or
under the limit, so narrowing and then widening the filters starts from the default again (deliberate: "everything" was
a choice about that selection, so a later widening returns to the top-level view instead of silently starting a long
layout). Measured 2026-10-25 (GPU-raster Chromium, capacity probe data: 1,000 entities / 984 files, three runs each,
before then after): the Entity graph used to open on the panel (about 330 ms) and, after **Show top level**, drew 86
nodes in 419-436 ms at the clamped 0.2 zoom (a layout taller than the view); it now opens on those 86 nodes (233 edges,
3.1k DOM elements, no long task) fitted whole at 0.073 in 0.83-1.1 s; the Graph page opens on 47 nodes (86 edges) fitted
whole at 0.135 in 0.35-0.63 s. **Show everything** is unchanged in cost (4.6-4.9 s and 1.6 s, about 300-340 ms of long
tasks) but now fits at the 0.05 floor, a fifth of the layout in view (mounted nodes/edges/DOM 47/1,387/10.6k to
181/1,852/15.3k on the Entity graph, 52/736/6.2k to 205/1,081/10.5k on the Graph page). Render triage on both pages:
filters not ready or first load → `LoadingBlock`; gate `large` → the panel; layout failed → the Alert; layout pending
with nothing to show → the status text; the empty state only after all of those; otherwise the canvas.

**Group roots and the tree-only layout (Entity graph 2.51.0; Graph page 2.60.0).** Two fixes for what the 2026-12-04
capacity probe measured on a typical ontology; *group roots* are the Entity graph's alone (the Graph page passes no
groups and keeps its 2.22.0 behaviour), the *tree-only layout* is on both canvases. *Group roots*
(`utils/graphGroups.ts`, `components/EntityGroupNode.tsx`): a root with no hierarchy parent and nothing drawn beneath it
(users, orphans) has no fold info, so `topLevelFold` cannot collapse it and the "top level" still drew 86 / 206 / 414 /
814 nodes at 1,000 / 2,500 / 5,000 / 10,000 entities (the panel from 5,000). `useLargeGraphGate` therefore takes an
optional `GroupSpec` (`ENTITY_GROUPS` in `utils/entityGraphCanvas.ts`: key = blueprint) and, ONLY while the plain top level
would still exceed `LARGE_GRAPH_NODES` AND the grouped one fits, adds one synthetic root `group:<blueprint>` per
blueprint with at least TWO flat top-level nodes (a group id never contains `|` and a real node id always does — a
blueprint identifier may itself contain `:`, so `isGroupId` checks `group:` and the absent `|`), moves those nodes under
it in the forest and feeds both to the EXISTING `foldGraph`, so the top-level overlay collapses a group like any root
and redraws its members' relations as ordinary dashed stand-in edges (about 18 nodes at 5,000 entities, 21 at 10,000).
Groups exist ONLY in the overlay folds — the saved fold, the panel counts and Show everything draw the real nodes — and
are never persisted: the page ignores a group's position changes, the layout document and the saved `collapsed` list
never see a `group:` id, and a group is not draggable (`draggable: false`, node type `entityGroup`), not a link (no
navigation on click) and has no context menu or query actions. Its face is a `role="group"` named "<Blueprint title>
group, N entities" (`entityGraph.group.*`, plural forms in both languages) with the member count and the shared fold
toggle as a SIBLING (the axe `nested-interactive` rule); expanding it is an ordinary overlay toggle (an expanded group
stays drawn, beside its members with no edge to them, as the handle to collapse it again; its toggle is disabled
whenever the overlay is not active, and a toggle never writes a `group:` id into the saved list), so the first toggle
makes the overlay explicit, Expand all / the badge only leave it, and an expand over the limit re-gates with Show top
level offered again. *Tree-only layout*: dagre 3.1.4's `applyWithChunking` spreads chunks of up to 65,535 values into
`Math.max(...)`, and a compound graph (blueprint clusters) with `$team` edges passes the roughly 63.5k arguments a
Chromium worker accepts from about 970 entities (64,560 at 992 nodes), so **Show everything** above the gate threw a
`RangeError` and showed the layout-failed Alert at every rung from 2,500. Above the gate (`showAll` with more than 300
drawn nodes) `framedTreeLayoutRequest` (`utils/entityHierarchyFrames.ts`, 2.86.0; `toTreeLayoutRequest` before) lays
out ONLY the selected hierarchy's tree: every node in ONE cluster key (no dagre compound graph) and just the
child→parent edges of the frame tree (below) in their drawn orientation, while
every relation and `$team` edge is still DRAWN from the folded graph (`materializeLayout`); at or below the gate layout
is unchanged. *Compact placement (2.84.0, both canvases):* the tree-only request carries `compact: true` and a `band`
per node (the blueprint identifier on the Entity graph, the kind on the Graph page), and `layoutPositions` hands it to
`utils/compactTreeLayout.ts` instead of dagre. A layered left-to-right run stacked every node of a rank, and every node
the hierarchy does not reach, into ONE column (9,941 entities: 1,360 x 738,208 px with "composition", 200 x 874,784
with no hierarchy, the fit stuck at the 0.05 floor), and wrapping leaves inside the layered layout left the rank columns
7-16% full. The compact layout NESTS: each subtree is a box with its children's boxes packed in rows, tallest first, and
the node to their RIGHT, top-aligned (the child-left, parent-right orientation of a child→parent edge), so a parent of
leaves shows them as a grid beside it; a node with several parents sits under the first one its edges name and a link
closing a cycle is ignored for placement (both still drawn). The trees and one grid per band of the loose nodes are
then packed, tallest first, into rows about 1.6 times as wide as the canvas is tall. Same 9,941 entities: 35,356 x
28,288 px in 34 ms (was 1,606 ms) with "composition", 17,648 x 15,464 with "deployment", 17,648 x 15,584 with none. The
layout is pure, deterministic and iterative (a 20,000-long chain lays out), never runs dagre and never throws on size.
It does NOT fit 10,000 entities on screen: on a 1,440 x 900 window the fit stays at the 0.05 floor and shows about a
third of the canvas (the canvas zoom floor below). Measured in Chromium on the same data (three runs each): the first
draw takes about 8.4 s instead of 6.4 s, because about half the graph is now in view at the floor (2,970 nodes and
23,400 edges mounted, against 171 and 17,700 for the column), while a drag across the canvas blocks the page for
about 12 s instead of 42 s; accepted by the user on 2026-12-21. *Frames above the gate (2.86.0, Entity graph only):*
the tree-only layout is framed too. Its placement tree IS the frame tree (`hierarchyFrameLayout` over the folded
graph): each frame's direct members hang under its entity and each nested frame under its parent's, so placement and
frames can never disagree about a node with two parents. Each framed node is sent `framed: true`, and the compact
layout reserves the frame's padding (16 px) and header (20 px) around that subtree's box, so the frame drawn around the
members' live positions IS that box: frames nest inside their parent's and never overlap a sibling's, and the canvas
skips the pairwise frame separation (`separateHierarchyFrameNodes`, `framesSeparated`) that the dagre path needs. That
separation is what the F13 experiment had run on the pre-2.84.0 tree layout, pushing one Service root about 167
million px from the origin; it is O(n²) in a group's units and cumulative down the tree. Above the virtualization
threshold `ClusterFrames` mounts only the frames in view (`cull`, `framesInView` in `utils/graphLayout.ts`: half a
screen of margin, a frame around the whole view counts), the way `onlyRenderVisibleElements` mounts the nodes; frame
bounds are computed with loops, not a `Math.min(...)` spread a top frame's thousands of members would overflow.
Measured 2026-12-21 on a throwaway stack of 9,959 entities: with "composition" all 2,761 frames nest and none
overlap, the framed canvas is 36,562 x 30,728 px (31,276 x 25,608 unframed, so about a fifth larger each way) and the
layout plus frame model take 31 ms; "deployment" has 6 frames on 18,748 x 15,148 (18,684 x 14,992 unframed). In
Chromium (1,440 x 900, against 2.84.0 over the same database): the first draw is no slower (7.7-13.7 s against
8.1-14.6 s, three runs each), with 2,360 frame elements mounted at the 0.05 floor (memoised, culled to the view plus
half a screen); four zoom-in steps from the fit take about 18 s instead of about 14 s (13.7-21.6 s against 13.5-14.1
s on a quiet machine), with 796 frames and about 13,300 edges mounted after them against about 7,800 edges; and
turning a frame level off or on blocks the page for several seconds (about 5-10 s, against under 0.5-4 s without
frames), because the canvas repaints every node.
If the worker STILL fails (`error`, not `timeout`), the page shows
`GraphLayoutGate kind="tooLarge"`: the SAME Alert title as the generic failure
(`e2e/scripts/capacity-probe/browser-scenarios.mjs` matches it as `layout-failed`), the `common.graphLayout.tooLarge`
body, no Retry (it would fail identically) and a **Show top level** button (back to the overlay, or to the panel via
`leaveShowAll` when no top level fits); timeouts and every other failure keep the generic Alert with Retry.
`src/test/reactFlowStub.tsx` surfaces each node's `type` and `draggable` (`data-node-type`, `data-node-draggable`) for
the group assertions. Enforcement: `graphGroups.test.ts`, `useLargeGraphGate.test.ts` ("with groups"),
`entityHierarchyFrames.test.ts` (`framedTreeLayoutRequest`), `compactTreeLayout.test.ts`, `graphLayout.test.ts`
(`framesInView`), `EntityGroupNode.test.tsx`, `EntityGraph.layout.test.tsx` ("group roots
for flat entities") and e2e `entity-graph.spec.ts`. *The Graph page's twin (2.60.0).* `pages/Graph.tsx` applies the same
rule above the gate (`showAll` with more than 300 drawn nodes): `toContainmentTreeLayoutRequest`
(`utils/graphLayout.ts`, over the shared `toTreeRequest` that `entityHierarchyFrames.ts#framedTreeLayoutRequest` also
delegates to) lays out every node in ONE cluster with ONLY the drawn containment edges — those whose `field` passes
`isContainmentField` (`utils/hierarchy.ts`: the five single-parent fields plus
`spec.children`/`spec.memberOf`/`spec.members`, the Hierarchy view's definition) — ALL pointing child to parent, like
the Entity graph's tree (the parent-declared `spec.children`/`spec.members` edges, drawn parent to child, are REVERSED
for the layout request only, and identical (source, target) pairs are sent once, so a Group's `spec.memberOf` plus the
group's `spec.members` is one edge, never a two-node cycle); the drawn edges are untouched and every relation edge is
still drawn from the folded graph. **Namespace frames are not drawn in this mode** (one cluster, a flat unframed layout:
the page passes no frames while the laid-out job was tree-only, `baseLayout.treeOnly`; unlike the Entity graph's
hierarchy frames since 2.86.0); at or
below the gate the namespace clusters and frames are unchanged. A layout that still fails with `error` shows
`GraphLayoutGate kind="tooLarge"` (same title, `common.graphLayout.tooLarge` body, no Retry, **Show top level** or, with
no fitting top level, `leaveShowAll`); a timeout keeps the generic Alert with Retry. Enforcement: `graphLayout.test.ts`
(`toContainmentTreeLayoutRequest`, incl. a 3,000-node case), `hierarchy.test.ts` (`isContainmentField`),
`Graph.test.tsx` ("the large-graph gate"); no e2e spec drives the Graph page's Show everything.

**Canvas zoom floor (2.22.0).**
- **Applies when:** a graph canvas (`pages/Graph.tsx`, `pages/EntityGraph.tsx`) is rendered, whatever its size.
- **Requirement:** pass `minZoom={GRAPH_MIN_ZOOM}` (`utils/graphLayout.ts`, a CONSTANT 0.05; React Flow's own default is
  0.5, which `fitView` silently clamps to) and no per-graph value. The floor is lower than the pre-2.22.0 0.2 for EVERY
  canvas, graphs at or under the gate included: a tall layout (the top-level views of 1,000 entities / 984 files need
  0.073 / 0.135 to fit) now fits in one view instead of being clamped, and the Controls' zoom-out button stays enabled
  down to 0.05. A computed floor (`max(0.05, min(0.2, fitScale))`) was rejected: it would make the zoom-out limit move
  with every filter change and cannot rescue Show everything anyway (a 1,000-node layout is about 75,000 px tall and
  would need 0.009, a 35 px sliver). No simplified low-zoom node face exists: names are unreadable below roughly 0.3,
  which is accepted.
- **Reference:** `GRAPH_MIN_ZOOM` and its comment in `utils/graphLayout.ts`; `test/reactFlowStub.tsx` (`data-min-zoom`).
- **Enforcement:** `npm run test` (vitest): the `data-min-zoom` "0.05" assertion in the 300-node cases of `Graph.test.tsx` and `EntityGraph.layout.test.tsx`.
- **Exception:** none.

**Virtualized canvas (Show everything above the gate).**
- **Applies when:** a graph canvas (`pages/Graph.tsx`, `pages/EntityGraph.tsx`) draws more than `LARGE_GRAPH_NODES`
  nodes, i.e. only after **Show everything** (since 2.22.0 reached through the panel, as the canvas opens folded by
  default).
- **Requirement:** pass `onlyRenderVisibleElements={isVirtualized(nodes.length)}` (`utils/graphLayout.ts`) and nothing
  else: React Flow then mounts only the nodes and edges in view, and every canvas at or under the limit keeps mounting
  all of its nodes exactly as before. The canvas also forwards `data-drawn-nodes={nodes.length}` to React Flow's wrapper
  (the laid-out count, independent of what is mounted) so tests can assert the whole set. Do NOT pair virtualization
  with declared node `width`/`height`/`handles` to skip the first full mount: React Flow's `nodesInitialized` still
  needs every node MEASURED, so a `fitView()` (the node-set refit effect, Controls' Fit view button) never resolves,
  stays queued, and re-fits at the NEXT node measurement, which yanks the viewport back to the fit while the user pans;
  fit also counts measured nodes only (`includeHiddenNodes` would be needed). Cluster frames live in the
  `ViewportPortal` from the live node array, so all of them stay drawn; the fit still frames the whole graph (the first
  full mount measures every node once).
- **Reference:** `ClusterFrames.tsx`, the node-set refit effect in both pages, `test/reactFlowStub.tsx`
  (`data-virtualized`, `data-drawn-nodes`). Measured 2026-10-25 (headless Chromium, capacity probe data: 1,000 entities
  / 984 files, three runs each, before then after): Show-everything main-thread long-task time 850-960 ms to 585-670 ms
  (Entity graph) and 560-610 ms to 300-400 ms (Graph); DOM elements at the initial fit (`getElementsByTagName("*")`)
  35,565 to 10,607 (Entity graph) and 32,180 to 6,182 (Graph); JS heap used 134-156 MB to 95 MB (Entity graph) and
  121-163 MB to 102-104 MB (Graph); the initial fit transform is identical, and wheel zoom and drag-pan showed no new
  long tasks.
- **Enforcement:** `npm run test` (vitest): the `isVirtualized` boundary table in `utils/graphLayout.test.ts`, and the
  300 (not virtualized) and 301 (virtualized, `data-drawn-nodes` 301) cases in `Graph.test.tsx` and
  `EntityGraph.layout.test.tsx`; plus the e2e spec `e2e/tests/entity-graph.spec.ts` (320 drawn, a subset mounted).
- **Exception:** the Controls zoom buttons are NOT animated (React Flow 12.12 and 13.0 pass no `duration`, so a click is
  one immediate viewport jump). On a 1,000-node canvas a click costs about 30 ms with GPU raster (Chromium's new
  headless mode, ANGLE/Metal; 12 clicks 358-376 ms, worst click 57-67 ms) and about 0.5 s with SOFTWARE rasterization
  (Playwright's default headless shell; 12 clicks 2.3-2.7 s, worst click 375-557 ms). The 0.5 s is the CPU raster of
  about 1,200 stroked bezier edges (main-thread `LayerTreeHost::WaitForCommitCompletion`; JS, layout and style
  recalculation together are under 30 ms per click), not the node count, so virtualization does not touch it. Measured
  candidates (software, 12 clicks): straight edges 423-432 ms and step edges 520-524 ms (6x less; no change on GPU),
  hiding or removing edge labels, `interactionWidth: 0` and a simple bezier no effect, `will-change: transform` on the
  viewport 31 s (12x WORSE; never add it). Straight or step edges above the gate would only help software-raster
  browsers and change the look of large graphs, so they are not applied; bench with a GPU-capable Chromium
  (`channel: "chromium"`) before trusting a zoom number.
