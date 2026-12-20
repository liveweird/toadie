import type { CatalogGraph, GraphNode } from "../api/catalogFiles";
import type { EntityKind } from "./catalogFileForm";

/**
 * The Hierarchy page's pure shaping: the graph endpoint's nodes/edges become a forest of
 * containment trees. Containment relations only — ownership, dependencies, and API
 * provide/consume edges never nest anything here (the Graph page draws those). The Graph
 * page's FOLD (`utils/graphFold.ts`) reuses `buildHierarchy` as its definition of what a
 * collapsed node hides, so the two views can never disagree about what belongs to what.
 *
 * Placement rules (user-chosen):
 * - MOST SPECIFIC single parent: an entity nests in ONE place, picked by field priority
 *   (subcomponentOf beats system — a subcomponent renders under its parent component,
 *   not beside it under the system). The exception is group membership: memberOf/members
 *   are multi-valued, so a User (or a missing member) appears under EVERY containing Group.
 * - MISSING nodes render as placeholders ONLY when they participate in
 *   a containment relation — a deleted System keeps its ex-children nested under a dashed
 *   placeholder, while a virtual node reachable only through owner/dependsOn edges stays
 *   out of the tree entirely.
 * - Cycles (storable: A subcomponentOf B, B subcomponentOf A) are broken by promoting the
 *   first node of the unreached island to a root; the in-path repeat edge is dropped.
 *
 * `HierarchyNode<N>` is generic over the node payload (default `GraphNode`, the catalog
 * graph's) so the Entity graph/hierarchy pages (`utils/entityGraph.ts`, v1.25.0) can build
 * their OWN forest — via the hierarchy relation, not these Backstage containment fields — and
 * still reuse `findPlacement`'s pin lookup below over their own `EntityGraphNode` forest.
 */
export interface HierarchyNode<N = GraphNode> {
  node: N;
  children: HierarchyNode<N>[];
}

type GraphEdge = CatalogGraph["edges"][number];

/** Child→parent fields, most specific first — index order IS the placement priority. */
const SINGLE_PARENT_PRIORITY = [
  "spec.subcomponentOf",
  "spec.system",
  "spec.subdomainOf",
  "spec.domain",
  "spec.parent",
] as const;

/**
 * Whether a drawn graph edge's `field` is one of the containment relations the forest nests by —
 * the five single-parent fields plus the parent/children and memberOf/members pairs (either
 * orientation). The Graph page's tree-only "Show everything" layout (`toContainmentTreeLayoutRequest`)
 * lays out by exactly these edges.
 */
export function isContainmentField(field: string): boolean {
  return (
    (SINGLE_PARENT_PRIORITY as readonly string[]).includes(field) ||
    field === "spec.children" ||
    field === "spec.memberOf" ||
    field === "spec.members"
  );
}

// The CONTAINMENT nesting rank (containers before their contents) — deliberately NOT
// ENTITY_KINDS' display order, and lowercase because the graph endpoint spells kinds so.
// `satisfies` pins every entry to a real kind; a NEW kind missing from this list is not
// caught by types and would silently sort last — extend it when the kind set grows.
const CONTAINMENT_KIND_ORDER = [
  "domain",
  "system",
  "component",
  "api",
  "resource",
  "group",
  "user",
] as const satisfies readonly Lowercase<EntityKind>[];

function kindRank(kind: string): number {
  const rank = (CONTAINMENT_KIND_ORDER as readonly string[]).indexOf(kind);
  return rank === -1 ? CONTAINMENT_KIND_ORDER.length : rank;
}

function compareNodes(a: GraphNode, b: GraphNode): number {
  return kindRank(a.kind) - kindRank(b.kind) || a.name.localeCompare(b.name) || a.id.localeCompare(b.id);
}

/** child id → (field → parent id) for the single-parent fields (`spec.children` inverted onto `spec.parent`). */
function singleParentCandidates(edges: GraphEdge[]): Map<string, Map<string, string>> {
  const byChild = new Map<string, Map<string, string>>();
  const record = (childId: string, field: string, parentId: string) => {
    if (childId === parentId) return;
    const fields = byChild.get(childId) ?? new Map<string, string>();
    fields.set(field, parentId);
    byChild.set(childId, fields);
  };
  for (const edge of edges) {
    if ((SINGLE_PARENT_PRIORITY as readonly string[]).includes(edge.field)) {
      record(edge.sourceId, edge.field, edge.targetId);
    } else if (edge.field === "spec.children") {
      // The parent-declared side of the parent/children pair — same relation, inverted.
      record(edge.targetId, "spec.parent", edge.sourceId);
    }
  }
  return byChild;
}

/** child id → parent ids for the multi-valued membership pair (memberOf ∪ inverted members, deduped). */
function membershipParents(edges: GraphEdge[]): Map<string, Set<string>> {
  const byChild = new Map<string, Set<string>>();
  const record = (childId: string, parentId: string) => {
    if (childId === parentId) return;
    const parents = byChild.get(childId) ?? new Set<string>();
    parents.add(parentId);
    byChild.set(childId, parents);
  };
  for (const edge of edges) {
    if (edge.field === "spec.memberOf") record(edge.sourceId, edge.targetId);
    else if (edge.field === "spec.members") record(edge.targetId, edge.sourceId);
  }
  return byChild;
}

export function buildHierarchy(graph: CatalogGraph): HierarchyNode[] {
  const nodesById = new Map(graph.nodes.map((node) => [node.id, node]));

  // Resolve each node's parent set: membership wins (multi), else the priority pick.
  const singles = singleParentCandidates(graph.edges);
  const memberships = membershipParents(graph.edges);
  const parentsOf = new Map<string, string[]>();
  const childrenOf = new Map<string, GraphNode[]>();
  const inContainment = new Set<string>();
  for (const node of graph.nodes) {
    let parents: string[] = [];
    const membership = memberships.get(node.id);
    if (membership && membership.size > 0) {
      parents = [...membership];
    } else {
      const fields = singles.get(node.id);
      const pick = fields && SINGLE_PARENT_PRIORITY.find((field) => fields.has(field));
      if (fields && pick) parents = [fields.get(pick) as string];
    }
    const known = parents.filter((parentId) => nodesById.has(parentId));
    if (known.length > 0) {
      parentsOf.set(node.id, known);
      inContainment.add(node.id);
      for (const parentId of known) {
        inContainment.add(parentId);
        const siblings = childrenOf.get(parentId) ?? [];
        siblings.push(node);
        childrenOf.set(parentId, siblings);
      }
    }
  }

  // A virtual node earns a place only through containment; stored nodes always render.
  const included = graph.nodes.filter((node) => node.status === "STORED" || inContainment.has(node.id));
  const includedIds = new Set(included.map((node) => node.id));

  const build = (node: GraphNode, path: Set<string>): HierarchyNode => {
    const nested = new Set(path).add(node.id);
    const children = (childrenOf.get(node.id) ?? [])
      .filter((child) => includedIds.has(child.id) && !nested.has(child.id))
      .sort(compareNodes)
      .map((child) => build(child, nested));
    return { node, children };
  };
  const placed = new Set<string>();
  const collectIds = (tree: HierarchyNode) => {
    placed.add(tree.node.id);
    tree.children.forEach(collectIds);
  };

  const roots = included
    .filter((node) => !parentsOf.has(node.id))
    .sort(compareNodes)
    .map((node) => {
      const tree = build(node, new Set());
      collectIds(tree);
      return tree;
    });

  // Cycle islands: every parent chain loops, so nothing above reached them — promote the
  // sorted-first unplaced node to a root and keep going until everything renders once.
  let orphans = included.filter((node) => !placed.has(node.id)).sort(compareNodes);
  while (orphans.length > 0) {
    const tree = build(orphans[0], new Set());
    collectIds(tree);
    roots.push(tree);
    orphans = orphans.filter((node) => !placed.has(node.id));
  }

  return roots;
}

/** A node's position in a built forest: the subtree itself, plus the path it hangs at. */
export interface HierarchyPlacement<N = GraphNode> {
  item: HierarchyNode<N>;
  /**
   * The path of the subtree's PARENT — what `TreeItem` would have passed down. Rendering a
   * pinned subtree with this instead of `""` keeps the page's collapse keys (`<path>/<id>`)
   * identical pinned and unpinned, so pinning never silently unfolds a collapsed branch.
   */
  path: string;
}

/**
 * Finds where [id] renders in [roots] — the Hierarchy page's pin, which shows one entity and
 * its descendants and nothing else. Null when the id is not in the forest (the entity left
 * the filtered set, or was deleted), which is what the page's auto-unpin keys off. Generic
 * over the node payload so the Entity hierarchy page's pin reuses this unchanged.
 *
 * Group membership places the same node under EVERY containing Group, so an id can have
 * several placements; the first in document order wins. Both carry the same children, so
 * which one is picked is invisible — not worth machinery.
 */
export function findPlacement<N extends { id: string }>(
  roots: HierarchyNode<N>[],
  id: string,
  path = "",
): HierarchyPlacement<N> | null {
  for (const item of roots) {
    if (item.node.id === id) return { item, path };
    const nested = findPlacement(item.children, id, `${path}/${item.node.id}`);
    if (nested) return nested;
  }
  return null;
}
