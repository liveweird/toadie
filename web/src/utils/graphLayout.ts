import dagre from "@dagrejs/dagre";
import type { CSSProperties } from "react";
import type { Edge, Node } from "@xyflow/react";
import type { CatalogGraph, GraphNode } from "../api/catalogFiles";
import { compactTreePositions } from "./compactTreeLayout";
import { isContainmentField } from "./hierarchy";

/**
 * Pure graph-shaping shared by the Render page and the Entity graph page (v1.25.0): relation
 * filtering, the dagre left-to-right layout, and cluster frames — generalized over the node
 * payload type `N` via a `keyOf` accessor, so the Backstage catalog graph and the Port entity
 * graph share one implementation while each keeps its own clustering key (namespace vs.
 * blueprint) and node face component.
 */

export const RELATION_FAMILIES = [
  "dependsOn",
  "subcomponentOf",
  "apis",
  "owner",
  "system",
  "domain",
  "membership",
] as const;
export type RelationFamily = (typeof RELATION_FAMILIES)[number];

const FIELD_FAMILY: Record<string, RelationFamily> = {
  "spec.dependsOn": "dependsOn",
  "spec.dependencyOf": "dependsOn",
  "spec.subcomponentOf": "subcomponentOf",
  "spec.providesApis": "apis",
  "spec.consumesApis": "apis",
  "spec.owner": "owner",
  "spec.system": "system",
  "spec.domain": "domain",
  "spec.subdomainOf": "domain",
  "spec.parent": "membership",
  "spec.children": "membership",
  "spec.members": "membership",
  "spec.memberOf": "membership",
};

/**
 * Drops edges of disabled relation families, then prunes MISSING nodes no remaining edge
 * touches — a missing entity is known ONLY through a reference, so with that reference hidden
 * there is nothing left to draw. Stored nodes always stay: the server already sent exactly the
 * entities the filters select, and a relation chip governs relations, not which entities exist.
 */
export function filterGraph(graph: CatalogGraph, enabled: readonly RelationFamily[]): CatalogGraph {
  const enabledSet = new Set(enabled);
  const edges = graph.edges.filter((e) => {
    const family = FIELD_FAMILY[e.field];
    return family !== undefined && enabledSet.has(family);
  });
  const referenced = new Set(edges.flatMap((e) => [e.sourceId, e.targetId]));
  const nodes = graph.nodes.filter((n) => n.status === "STORED" || referenced.has(n.id));
  return { nodes, edges };
}

/** The fold affordance a node with drawn descendants carries (see utils/graphFold.ts). */
export interface NodeFold {
  collapsed: boolean;
  /** Its drawn containment descendants — the hidden count the collapsed pill shows. */
  descendants: number;
  disabled?: boolean;
  onToggle: () => void;
}

/** The node data carried into React Flow (and the custom node component), generic over the
 *  API payload `N` (`GraphNode` for the catalog graph, `EntityGraphNode` for the entity graph). */
type LaidOutNodeData<N> = { apiNode: N; fold?: NodeFold } & Record<string, unknown>;
export type LaidOutNode<N = GraphNode> = Node<LaidOutNodeData<N>>;

// Fixed footprint for layout; the custom node caps itself to the same box.
export const GRAPH_NODE_WIDTH = 200;
export const GRAPH_NODE_HEIGHT = 64;

// Status → border/background via Mantine CSS vars only, so light/dark both work untouched.
// Lives here (not in CatalogGraphNode) so the Graph page's legend can derive its swatches
// from the same borders the nodes draw — the legend cannot drift — without the component
// file exporting a non-component (the react-refresh rule).
export const STATUS_STYLE: Record<string, CSSProperties> = {
  STORED: {
    border: "1.5px solid var(--mantine-color-toadie-7)",
    background: "var(--mantine-color-body)",
  },
  MISSING: {
    border: "1.5px dashed var(--mantine-color-red-6)",
    background: "var(--mantine-color-body)",
  },
};

/**
 * The stacked-cards look of a COLLAPSED face: a second card peeking out behind the node, in
 * the status's own border colour, so "several things" reads at any zoom before the count
 * pill is legible. Keyed by status like [STATUS_STYLE] and consumed by the legend too.
 */
export const COLLAPSED_FACE_STYLE: Record<string, CSSProperties> = {
  STORED: {
    boxShadow: "4px 4px 0 -1.5px var(--mantine-color-body), 4px 4px 0 0 var(--mantine-color-toadie-7)",
  },
  MISSING: {
    boxShadow: "4px 4px 0 -1.5px var(--mantine-color-body), 4px 4px 0 0 var(--mantine-color-red-6)",
  },
};

/** A FOLDED edge — one standing in for a hidden node's relation — draws dashed. */
export const FOLDED_EDGE_STYLE: CSSProperties = { strokeDasharray: "6 4" };

/** What `layoutGraph` needs of an edge: source/target/field, plus the fold counters when folded. */
export interface LayoutEdge {
  sourceId: string;
  targetId: string;
  field: string;
  relations?: number;
  folded?: number;
}
type LayoutInput<N> = { nodes: N[]; edges: LayoutEdge[] };

/** An edge's label: the field without `spec.` (a no-op on fields that never carry the prefix,
 *  e.g. the entity graph's relation ids), and `×n` when it merges several relations. */
export function edgeLabel(edge: LayoutEdge): string {
  const base = edge.field.replace("spec.", "");
  return (edge.relations ?? 1) > 1 ? `${base} ×${edge.relations}` : base;
}

/** How a graph clusters its nodes for layout and framing: the optional grouping key per node
 *  (undefined leaves it outside every compound group), and the React Flow node `type`. */
export interface ClusterAccessor<N> {
  keyOf: (node: N) => string | undefined;
  nodeType: string;
}

/** The Render page's clustering: one cluster per namespace, rendered as `catalog` nodes. */
export const NAMESPACE_CLUSTER: ClusterAccessor<GraphNode> = {
  keyOf: (node) => node.namespace,
  nodeType: "catalog",
};

function clusterKeysOf(clusters: Iterable<string | undefined>): string[] {
  return [...new Set([...clusters].filter((cluster): cluster is string => cluster !== undefined))]
    .sort((a, b) => a.localeCompare(b));
}

/** The manual-mode position overlay: dragged positions by node id. */
export type GraphPositions = Record<string, { x: number; y: number }>;

/** The dagre knobs the pages choose (see [layoutOptions]); both default to dagre's own. */
export interface LayoutOptions {
  ranker?: "network-simplex" | "tight-tree";
  disableOptimalOrderHeuristic?: boolean;
}

/**
 * The drawn-node count above which a canvas stops laying out on its own and asks first (the
 * large-graph gate, `utils/graphGate.ts`). Measured on the Entity graph (dagre 3.1.1, the app's
 * own input): 300 nodes lay out in well under a second, 1,000 entities / 3,435 edges take
 * minutes on the default ranker — past this size the layout is both slow and unreadable.
 */
export const LARGE_GRAPH_NODES = 300;

/**
 * The canvases' minimum zoom (2.22.0; React Flow's own default is 0.5, which `fitView` silently
 * clamps to). A CONSTANT 0.05, not a per-graph fit scale: the large-graph gate's top-level
 * views need 0.07-0.14 to fit in one view (measured on 1,000 entities / 984 files), a
 * computed floor would make the zoom-out limit and the Controls' disabled state move with
 * every filter change, and the floor cannot rescue "Show everything" anyway (a 1,000-node
 * layout is about 75,000 px tall, so it would need 0.009 and fit to a sliver). It applies to
 * every canvas, graphs at or under the gate included.
 */
export const GRAPH_MIN_ZOOM = 0.05;

/**
 * Whether a canvas drawing [drawnNodes] nodes is VIRTUALIZED: React Flow then mounts only the
 * nodes and edges in view (`onlyRenderVisibleElements`). The same 300-node limit the gate uses, so
 * only a graph that needed "Show everything" ever is, and every smaller canvas keeps mounting all
 * of its nodes. Deliberately NOT paired with declared node sizes or `fitView` options — see the
 * "Virtualized canvas" rule in `.claude/docs/web/graph.md`.
 */
export function isVirtualized(drawnNodes: number): boolean {
  return drawnNodes > LARGE_GRAPH_NODES;
}

/**
 * The dagre options for a canvas drawing [drawnNodes] nodes. The ranker is ALWAYS `tight-tree`:
 * the default network simplex is insertion-order sensitive, and the same 1,000-entity graph took
 * 32 s in API payload order but 270-503 s in the order the app builds it, while `tight-tree`
 * took 3.9-6.5 s on the app's exact input. (`longest-path` is never an option: it throws on the
 * compound graph clustering builds.) The optimal-order crossing heuristic is dropped only when
 * the user chose "Show everything" above the large-graph gate — trading edge crossings for a
 * layout that finishes.
 */
export function layoutOptions(drawnNodes: number, showAll: boolean): LayoutOptions {
  return { ranker: "tight-tree", disableOptimalOrderHeuristic: showAll && drawnNodes > LARGE_GRAPH_NODES };
}

/**
 * Everything the dagre call needs, as plain structured-clone-able data — it crosses the
 * `postMessage` boundary to the layout worker (`graphLayoutWorker.ts`), so it carries node ids
 * and cluster keys only, never the page's node payloads.
 */
export interface LayoutRequest {
  /** `band`: the grid a node joins in a [compact] layout when no layout edge touches it (2.84.0);
   *  `framed`: a [compact] layout reserves a hierarchy frame's room around its subtree (2.86.0). */
  nodes: { id: string; cluster?: string; band?: string; framed?: boolean }[];
  edges: { sourceId: string; targetId: string }[];
  clusters?: { key: string; parent?: string }[];
  options?: LayoutOptions;
  /** The tree-only layout's compact placement (`utils/compactTreeLayout.ts`, 2.84.0) instead of one dagre run. */
  compact?: true;
}

/**
 * One dagre run: [LayoutRequest] → each node's TOP-LEFT position by id. It can THROW on a valid
 * graph, so everything but [layoutPositions] calls that instead.
 *
 * With two or more cluster keys on the canvas — or one key plus ungrouped nodes — the layout
 * runs as a COMPOUND dagre graph, one cluster per key, so members come out clumped instead of
 * scattered through the ranks (which is what makes [clusterFrames] worth drawing at all). A
 * single cluster containing every node groups nothing and keeps the non-compound path.
 *
 * Two dagre details are load-bearing. The graph must be built `{ compound: true }` (`setParent`
 * throws otherwise), and each cluster needs an explicit `setNode(id, {})`: `setParent` does
 * auto-create the node, but with the default `undefined` label, and dagre's `updateInputGraph`
 * skips label-less nodes. Never set `rankdir` on a cluster — that switches dagre onto its
 * `recursiveClusterLayout` path, which is a different and far less exercised algorithm.
 */
function runDagre(request: LayoutRequest): GraphPositions {
  const keys = clusterKeysOf([
    ...request.nodes.map((n) => n.cluster),
    ...(request.clusters?.flatMap((cluster) => [cluster.key, cluster.parent]) ?? []),
  ]);
  // One named group plus ungrouped nodes still conveys a real grouping. One group containing
  // the whole canvas does not, and keeps the original non-compound layout cost.
  const grouped = keys.length > 1 || (keys.length === 1 && request.nodes.some((n) => n.cluster === undefined));
  const g = new dagre.graphlib.Graph({ compound: grouped });
  // Clustering needs room for the frame chrome between neighbouring clusters: dagre's
  // cluster gap comes out at nodesep + 40, and a frame costs FRAME_PADDING below plus
  // FRAME_PADDING + FRAME_HEADER above, so 36 leaves the boxes visibly apart without
  // stretching the within-cluster spacing much (24 would leave them touching).
  g.setGraph({
    rankdir: "LR",
    nodesep: grouped ? 36 : 24,
    ranksep: 90,
    // dagre reads the ranker from the GRAPH label (not from layout()'s options).
    ...(request.options?.ranker ? { ranker: request.options.ranker } : {}),
  });
  g.setDefaultEdgeLabel(() => ({}));
  // Cluster ids are dagre-only nodes. Allocate them against the concrete request ids instead
  // of prefixing a user-controlled group key: both entity blueprint and identifier grammars
  // can contain punctuation, so no textual prefix is inherently collision-proof.
  const clusterNodeIds = new Map<string, string>();
  if (grouped) {
    const occupied = new Set(request.nodes.map((node) => node.id));
    let sequence = 0;
    for (const key of keys) {
      let id: string;
      do id = `__toadie_layout_cluster_${sequence++}`; while (occupied.has(id));
      occupied.add(id);
      clusterNodeIds.set(key, id);
      g.setNode(id, {});
    }
    for (const cluster of request.clusters ?? []) {
      const clusterId = clusterNodeIds.get(cluster.key);
      const parentId = cluster.parent && clusterNodeIds.get(cluster.parent);
      if (clusterId && parentId) g.setParent(clusterId, parentId);
    }
  }
  for (const n of request.nodes) {
    g.setNode(n.id, { width: GRAPH_NODE_WIDTH, height: GRAPH_NODE_HEIGHT });
    if (grouped && n.cluster !== undefined) {
      const parentId = clusterNodeIds.get(n.cluster);
      if (parentId) g.setParent(n.id, parentId);
    }
  }
  for (const e of request.edges) g.setEdge(e.sourceId, e.targetId);
  dagre.layout(g, request.options?.disableOptimalOrderHeuristic ? { disableOptimalOrderHeuristic: true } : undefined);

  const positions: GraphPositions = {};
  for (const n of request.nodes) {
    const pos = g.node(n.id);
    positions[n.id] = { x: pos.x - GRAPH_NODE_WIDTH / 2, y: pos.y - GRAPH_NODE_HEIGHT / 2 };
  }
  return positions;
}

/**
 * The other ways to ask dagre for the SAME graph, tried in order when a run throws. dagre's
 * crossing-reduction step can contradict itself on a compound graph with many edges between its
 * clusters, lose nodes and throw "Not possible to find intersection inside of the rectangle"
 * (dagrejs/dagre#537, still open on 2026-12-19; seen on 3.1.4 and 3.1.5). Whether it does depends on the ranks and on insertion
 * order, so another ranker or edge order usually gets through with the frames intact. Only the
 * last entry cannot hit it, because it skips that step: it always answers, but its frames overlap
 * badly, so it must stay last.
 *
 * Measured on sample graphs: a retry takes 0.1-0.25 s at 75 nodes and 1-2.3 s at 300, the most the
 * large-graph gate lets through.
 */
const LAYOUT_RETRIES: readonly ((request: LayoutRequest) => LayoutRequest)[] = [
  (r) => ({ ...r, options: { ...r.options, ranker: "network-simplex" } }),
  (r) => ({ ...r, edges: [...r.edges].reverse() }),
  (r) => ({ ...r, edges: [...r.edges].reverse(), options: { ...r.options, ranker: "network-simplex" } }),
  (r) => ({ ...r, options: { ...r.options, disableOptimalOrderHeuristic: true } }),
];

/** Past this, the remaining retries are skipped for the last one, which always answers — well inside
 *  the layout worker's 30 s deadline, where running out of time would hide it. */
const LAYOUT_RETRY_BUDGET_MS = 8_000;

/**
 * The layout alone: [LayoutRequest] → each node's TOP-LEFT position by id — the compact tree-only
 * placement (`utils/compactTreeLayout.ts`) for a [LayoutRequest.compact] request, the dagre
 * left-to-right layout for every other. Pure and synchronous — the worker, the no-Worker fallback
 * and [layoutGraph] all run exactly this. A dagre run that throws is retried through [LAYOUT_RETRIES]; a graph that lays out the first
 * time is never touched by them. A request that already skips crossing reduction ("Show
 * everything" above the large-graph gate) is not retried: the known crash cannot happen there,
 * and `network-simplex` on a graph that size takes minutes.
 */
export function layoutPositions(request: LayoutRequest): GraphPositions {
  if (request.compact) {
    return compactTreePositions(
      { nodes: request.nodes, edges: request.edges },
      {
        nodeWidth: GRAPH_NODE_WIDTH,
        nodeHeight: GRAPH_NODE_HEIGHT,
        framePadding: FRAME_PADDING,
        frameHeader: FRAME_HEADER,
      },
    );
  }
  const started = performance.now();
  try {
    return runDagre(request);
  } catch (error) {
    if (request.options?.disableOptimalOrderHeuristic) throw error;
    for (const [i, variant] of LAYOUT_RETRIES.entries()) {
      const last = i === LAYOUT_RETRIES.length - 1;
      if (!last && performance.now() - started > LAYOUT_RETRY_BUDGET_MS) continue;
      try {
        return runDagre(variant(request));
      } catch {
        // The next variant; when all fail, the FIRST error is the one worth reporting.
      }
    }
    throw error;
  }
}

/** The pure request for [layoutPositions] out of a page's (folded) graph and its clustering. */
export function toLayoutRequest<N extends { id: string }>(
  graph: LayoutInput<N>,
  cluster: ClusterAccessor<N>,
  options?: LayoutOptions,
): LayoutRequest {
  return {
    nodes: graph.nodes.map((n) => {
      const key = cluster.keyOf(n);
      return key === undefined ? { id: n.id } : { id: n.id, cluster: key };
    }),
    edges: graph.edges.map((e) => ({ sourceId: e.sourceId, targetId: e.targetId })),
    ...(options ? { options } : {}),
  };
}

/** The one cluster key of a tree-only layout request: a single key makes dagre's graph non-compound. */
const TREE_CLUSTER = "";

/**
 * The pure request of a tree-only layout ("Show everything" above the large-graph gate, both
 * pages): every node in ONE cluster (unframed) and only the edges [keep] accepts, in the
 * orientation they are drawn in, laid out COMPACTLY since 2.84.0 (`utils/compactTreeLayout.ts`:
 * each subtree nested beside its parent, one grid per [bandOf] for the nodes no kept edge touches,
 * all packed near square) instead of by dagre. Edges left out are still DRAWN by `materializeLayout`; they merely take no
 * part in the layout.
 */
export function toTreeRequest<N extends { id: string }, E extends { sourceId: string; targetId: string }>(
  graph: { nodes: readonly N[]; edges: readonly E[] },
  keep: (edge: E) => boolean,
  options?: LayoutOptions,
  bandOf?: (node: N) => string | undefined,
): LayoutRequest {
  return {
    nodes: graph.nodes.map((n) => {
      const band = bandOf?.(n);
      return band === undefined ? { id: n.id, cluster: TREE_CLUSTER } : { id: n.id, cluster: TREE_CLUSTER, band };
    }),
    edges: graph.edges.filter(keep).map((e) => ({ sourceId: e.sourceId, targetId: e.targetId })),
    ...(options ? { options } : {}),
    compact: true,
  };
}

/** Containment fields whose drawn edge points parent → child (the parent-declared side of a pair). */
const PARENT_DECLARED_FIELDS: ReadonlySet<string> = new Set(["spec.children", "spec.members"]);

/**
 * The Graph page's tree-only request (2.60.0): ONLY the containment edges — the Hierarchy view's
 * definition (`isContainmentField`) — reach dagre, every node in one cluster, so no namespace
 * frames. Unlike the drawn edges, the LAYOUT edges all point child → parent (as the Entity graph's
 * tree does): the parent-declared `spec.children`/`spec.members` edges are reversed, and identical
 * (source, target) pairs are sent once, so a Group's `spec.parent` plus the parent's `spec.children`
 * are one edge and never a two-node cycle. The drawn edges are untouched. The catalog twin of
 * `utils/entityHierarchyFrames.ts#framedTreeLayoutRequest`.
 */
export function toContainmentTreeLayoutRequest(
  graph: { nodes: readonly { id: string; kind?: string }[]; edges: readonly { sourceId: string; targetId: string; field: string }[] },
  options?: LayoutOptions,
): LayoutRequest {
  const seen = new Set<string>();
  const edges: { sourceId: string; targetId: string }[] = [];
  for (const e of graph.edges) {
    if (!isContainmentField(e.field)) continue;
    const reversed = PARENT_DECLARED_FIELDS.has(e.field);
    const sourceId = reversed ? e.targetId : e.sourceId;
    const targetId = reversed ? e.sourceId : e.targetId;
    const key = JSON.stringify([sourceId, targetId]);
    if (seen.has(key)) continue;
    seen.add(key);
    edges.push({ sourceId, targetId });
  }
  return toTreeRequest({ nodes: graph.nodes, edges }, () => true, options, (node) => node.kind);
}

/**
 * [positions] → React Flow's nodes/edges, generic over the node payload `N` via [cluster].
 * Output node order is the INPUT order (the pages and the tests rely on it).
 */
export function materializeLayout<N extends { id: string }>(
  graph: LayoutInput<N>,
  cluster: ClusterAccessor<N>,
  positions: GraphPositions,
): { nodes: LaidOutNode<N>[]; edges: Edge[] } {
  const nodes: LaidOutNode<N>[] = graph.nodes.map((n) => {
    const pos = positions[n.id] ?? { x: 0, y: 0 };
    return {
      id: n.id,
      type: cluster.nodeType,
      position: { x: pos.x, y: pos.y },
      data: { apiNode: n },
    };
  });
  // Ids stay `source->target:field` — unique, since the fold merges on exactly that key.
  // `field` also rides `data` (never parsed back out of the id — blueprint identifiers may
  // contain `:`), so a caller (the Entity graph page's ownership styling) can tell edges apart
  // by their own field rather than re-deriving it from the composite id string.
  const edges: Edge[] = graph.edges.map((e) => ({
    id: `${e.sourceId}->${e.targetId}:${e.field}`,
    source: e.sourceId,
    target: e.targetId,
    label: edgeLabel(e),
    data: { field: e.field },
    ...((e.folded ?? 0) > 0 ? { style: FOLDED_EDGE_STYLE } : {}),
  }));
  return { nodes, edges };
}

/**
 * dagre left-to-right auto-layout → React Flow's nodes/edges, generic over the node payload
 * `N` via [cluster] (defaulting to [NAMESPACE_CLUSTER] so every existing catalog-graph call
 * site keeps working unchanged): [layoutPositions] then [materializeLayout], composed for the
 * synchronous callers (tests, one-shot use). The pages run the two halves apart so the dagre
 * half can live in a worker.
 */
export function layoutGraph<N extends { id: string } = GraphNode>(
  graph: LayoutInput<N>,
  cluster: ClusterAccessor<N> = NAMESPACE_CLUSTER as unknown as ClusterAccessor<N>,
  options?: LayoutOptions,
): { nodes: LaidOutNode<N>[]; edges: Edge[] } {
  return materializeLayout(graph, cluster, layoutPositions(toLayoutRequest(graph, cluster, options)));
}

/**
 * Manual mode's overlay over the dagre output: nodes the user dragged take their stored
 * position, everything else keeps its dagre spot (so new entities appear laid out), and
 * stored positions for ids not in the graph are simply not consulted — never pruned.
 */
export function applyManualPositions<N>(nodes: LaidOutNode<N>[], positions: GraphPositions): LaidOutNode<N>[] {
  return nodes.map((n) => {
    const p = positions[n.id];
    return p ? { ...n, position: { x: p.x, y: p.y } } : n;
  });
}

/** One cluster's frame: a plain rectangle in canvas coordinates, plus its display label. */
export interface ClusterFrame {
  key: string;
  label: string;
  x: number;
  y: number;
  width: number;
  height: number;
  /** Nesting level for hierarchy frames. Flat namespace frames omit it. */
  depth?: number;
}

/** @deprecated shape kept only for [namespaceFrames]'s existing callers/tests. */
export interface NamespaceFrame {
  namespace: string;
  x: number;
  y: number;
  width: number;
  height: number;
}

// Frame chrome. Kept tight on purpose: every pixel here has to be paid for by the layout's
// cluster gap above (see the nodesep note), or neighbouring frames overlap in Auto mode.
/** Breathing room between a frame's edge and its outermost members. */
export const FRAME_PADDING = 16;
/** The strip above the members that carries the cluster's label. */
export const FRAME_HEADER = 20;

/**
 * The [frames] a viewport shows: [transform] is React Flow's `[x, y, zoom]`, [width] x [height]
 * the canvas in screen pixels. A frame that only CONTAINS the viewport still counts (its fill
 * is what is on screen). Half a screen of margin on every side keeps a pan from showing a frame
 * a moment late. Before the canvas is measured (no size yet) every frame is kept.
 */
export function framesInView(
  frames: ClusterFrame[],
  transform: readonly [number, number, number],
  width: number,
  height: number,
): ClusterFrame[] {
  const [tx, ty, zoom] = transform;
  if (width <= 0 || height <= 0 || zoom <= 0) return frames;
  const left = (-tx - width / 2) / zoom;
  const top = (-ty - height / 2) / zoom;
  const right = left + (width * 2) / zoom;
  const bottom = top + (height * 2) / zoom;
  return frames.filter((f) => f.x < right && f.x + f.width > left && f.y < bottom && f.y + f.height > top);
}

/**
 * The frames to draw behind [nodes] — one per cluster key, sized to the members' CURRENT
 * positions. Deriving them from live positions rather than from dagre's own cluster bounds is
 * what makes Manual mode work: drag a node and its frame stretches to keep containing it,
 * because a node's cluster key is DATA and no amount of dragging can change it (so frames may
 * legitimately end up overlapping). The frame's `label` defaults to the grouping key itself —
 * a caller wanting a different display label (e.g. a blueprint's title rather than its
 * identifier) maps over the result.
 *
 * Fewer than two clusters means no frames by default: a lone frame around the whole canvas
 * states nothing. A caller whose one group excludes ungrouped nodes may opt into that single
 * frame. Nodes for which [keyOf] returns undefined are never framed. Node status/kind is
 * irrelevant to clustering.
 */
export function clusterFrames<N>(
  nodes: readonly LaidOutNode<N>[],
  keyOf: (node: N, laidOutNode: LaidOutNode<N>) => string | undefined,
  options: { includeSingle?: boolean } = {},
): ClusterFrame[] {
  const byKey = new Map<string, LaidOutNode<N>[]>();
  for (const n of nodes) {
    const key = keyOf(n.data.apiNode, n);
    if (key === undefined) continue;
    const members = byKey.get(key);
    if (members) members.push(n);
    else byKey.set(key, [n]);
  }
  if (byKey.size === 0 || (byKey.size < 2 && !options.includeSingle)) return [];

  return [...byKey.entries()]
    .map(([key, members]) => {
      const left = Math.min(...members.map((n) => n.position.x));
      const top = Math.min(...members.map((n) => n.position.y));
      const right = Math.max(...members.map((n) => n.position.x)) + GRAPH_NODE_WIDTH;
      const bottom = Math.max(...members.map((n) => n.position.y)) + GRAPH_NODE_HEIGHT;
      return {
        key,
        label: key,
        x: left - FRAME_PADDING,
        y: top - FRAME_PADDING - FRAME_HEADER,
        width: right - left + FRAME_PADDING * 2,
        height: bottom - top + FRAME_PADDING * 2 + FRAME_HEADER,
      };
    })
    .sort((a, b) => a.label.localeCompare(b.label));
}

/** The Render page's original namespace-frame shape, kept as a thin wrapper over
 *  [clusterFrames] for its existing unit-test coverage; the page itself now renders
 *  [clusterFrames] directly through `components/ClusterFrames.tsx`. */
export function namespaceFrames(nodes: readonly LaidOutNode[]): NamespaceFrame[] {
  return clusterFrames(nodes, NAMESPACE_CLUSTER.keyOf).map((f) => ({
    namespace: f.label,
    x: f.x,
    y: f.y,
    width: f.width,
    height: f.height,
  }));
}
