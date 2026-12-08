import type { FoldableGraph } from "./graphFold";
import type { HierarchyNode } from "./hierarchy";

/**
 * Synthetic GROUP roots for the Entity graph's top-level view (2.51.0).
 *
 * Roots with no hierarchy parent and nothing drawn beneath them (users, orphans, whole flat
 * blueprints) cannot be folded by [topLevelFold]: it collapses only nodes that have fold info.
 * At 5,000 entities the "top level" therefore still drew 414 nodes and the canvas opened on the
 * large-graph panel. A group is one extra forest ROOT per blueprint whose children are that
 * blueprint's flat top-level nodes, so the EXISTING `foldGraph` collapses them like any other
 * root and redraws their relations as its ordinary stand-in edges.
 *
 * Pure shaping only; `hooks/useLargeGraphGate.ts` decides WHEN to apply it (only while the plain
 * top-level view would still exceed the large-graph limit).
 */

/**
 * A group id is `group:<blueprint>` and NEVER contains `|`; a real entity node id is always
 * `<blueprint>|<identifier>` and `|` is in no identifier charset. A blueprint identifier may
 * itself contain `:` (a blueprint `group:squad` has nodes `group:squad|alice`), so the prefix alone
 * does not tell them apart — `isGroupId` checks both. Dagre's separate internal grouping nodes
 * are allocated around real ids by `graphLayout.ts` and never use this persisted identity test.
 */
const GROUP_ID_PREFIX = "group:";

export function groupNodeId(key: string): string {
  return `${GROUP_ID_PREFIX}${key}`;
}

/** Group nodes are never persisted, dragged, opened or given a context menu — the pages ask this. */
export function isGroupId(id: string): boolean {
  return id.startsWith(GROUP_ID_PREFIX) && !id.includes("|");
}

/** How a page groups: the key a flat node belongs to, and the node standing in for one group. */
export interface GroupSpec<N extends { id: string }> {
  keyOf: (node: N) => string;
  /** The synthetic node for [key]; its `id` MUST be `groupNodeId(key)`. */
  make: (key: string, members: readonly N[]) => N;
}

interface GroupedGraph<N extends { id: string }> {
  /** The graph plus one node per group. */
  graph: FoldableGraph<N>;
  /** The forest with the grouped nodes moved under their group roots. */
  forest: HierarchyNode<N>[];
  /** The group ids, in blueprint-key order. */
  groupIds: string[];
}

/**
 * The drawn nodes the top-level view cannot fold: walking [forest] exactly like [topLevelFold],
 * a drawn node WITHOUT fold info (no drawn descendant) is flat; a node with info ends the walk
 * (the top-level fold collapses it); an undrawn node is walked through.
 */
function flatTopLevel<N extends { id: string }>(
  forest: readonly HierarchyNode<N>[],
  info: ReadonlyMap<string, unknown>,
  drawn: ReadonlySet<string>,
): N[] {
  const flat: N[] = [];
  const visited = new Set<string>();
  const visit = (item: HierarchyNode<N>) => {
    const id = item.node.id;
    if (visited.has(id) || info.has(id)) return;
    visited.add(id);
    if (drawn.has(id)) flat.push(item.node);
    else item.children.forEach(visit);
  };
  forest.forEach(visit);
  return flat;
}

function prune<N extends { id: string }>(forest: readonly HierarchyNode<N>[], moved: ReadonlySet<string>): HierarchyNode<N>[] {
  return forest
    .filter((item) => !moved.has(item.node.id))
    .map((item) => ({ node: item.node, children: prune(item.children, moved) }));
}

/**
 * Adds one group per key that has at least TWO flat top-level nodes (a lone node is no
 * saving), or returns null when no key qualifies. [info] is the fold info of the graph under
 * its SAVED fold — the same map the top-level fold reads.
 */
export function groupFlatRoots<N extends { id: string }>(
  graph: FoldableGraph<N>,
  forest: readonly HierarchyNode<N>[],
  info: ReadonlyMap<string, unknown>,
  spec: GroupSpec<N>,
): GroupedGraph<N> | null {
  const drawn = new Set(graph.nodes.map((n) => n.id));
  const byKey = new Map<string, N[]>();
  for (const node of flatTopLevel(forest, info, drawn)) {
    const key = spec.keyOf(node);
    const members = byKey.get(key);
    if (members) members.push(node);
    else byKey.set(key, [node]);
  }
  const keys = [...byKey.keys()].filter((key) => (byKey.get(key)?.length ?? 0) >= 2).sort((a, b) => a.localeCompare(b));
  if (keys.length === 0) return null;

  const moved = new Set<string>();
  const roots: HierarchyNode<N>[] = [];
  for (const key of keys) {
    const members = byKey.get(key) ?? [];
    members.forEach((m) => moved.add(m.id));
    roots.push({ node: spec.make(key, members), children: members.map((node) => ({ node, children: [] })) });
  }
  return {
    graph: { nodes: [...graph.nodes, ...roots.map((r) => r.node)], edges: graph.edges },
    forest: [...prune(forest, moved), ...roots],
    groupIds: roots.map((r) => r.node.id),
  };
}
