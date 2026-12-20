import type { CSSProperties } from "react";
import type { EntityGraph, EntityGraphEdge, EntityGraphNode } from "../api/entities";
import type { Blueprint } from "../api/blueprints";
import { toTreeRequest, type LayoutOptions, type LayoutRequest } from "./graphLayout";
import type { HierarchyNode } from "./hierarchy";
import { relationTier, withinFocus, type Tier } from "./tiers";

/**
 * Pure shaping for the Entity graph/hierarchy pages (Port migration phase 3, v1.25.0; Phase 4
 * ownership edges, v1.26.0) — the entity-graph counterparts of `utils/graphLayout.ts`'s
 * `filterGraph` and `utils/hierarchy.ts`'s `buildHierarchy`. The wire graph
 * (`GET /api/v1/entities/graph`) already carries only shown nodes and edges whose both ends
 * are shown (the catalog graph's rule, enforced server-side — there is no MISSING-node concept
 * for entities), so nothing here prunes nodes.
 */

/** The Phase 4 ownership edge's dotted-gray style (drawn by `utils/entityGraphCanvas.ts#styleEdges` for the
 *  `$team` field) — never carries a hierarchy id (the server never flags one both ways) and
 *  folds like any other relation (`toFoldable` below carries `ownership` edges through
 *  unchanged). */
export const OWNERSHIP_EDGE_STYLE: CSSProperties = {
  strokeDasharray: "2 3",
  stroke: "var(--mantine-color-gray-6)",
};

/** Drops edges of relation ids the caller disabled (a relation CHIP off) — nodes stay: the
 *  server already sent exactly the entities the blueprint/search filters select, and a
 *  relation chip governs relations, not which entities exist. */
export function filterEntityGraph(graph: EntityGraph, disabledRelations: ReadonlySet<string>): EntityGraph {
  return { nodes: graph.nodes, edges: graph.edges.filter((e) => !disabledRelations.has(e.relation)) };
}

/**
 * The tier Focus applied to relation EDGES (2.18.0, Entity graph only): with a Focus set, an
 * edge survives when its relation's tier on the SOURCE node's blueprint is within it (untiered
 * relations are excluded, like every untiered item). `$team` ownership edges are not blueprint
 * relations and are always kept; nodes are untouched here (the hook already narrows the shown
 * blueprints). No Focus returns [edges] unchanged. The Hierarchy deliberately skips this:
 * dropping a parent link would re-root its trees.
 */
export function filterEdgesByTierFocus(
  edges: readonly EntityGraphEdge[],
  nodes: readonly EntityGraphNode[],
  blueprints: readonly Pick<Blueprint, "identifier" | "tiers">[],
  focus: Tier | null,
): EntityGraphEdge[] {
  if (focus === null) return [...edges];
  const blueprintOf = new Map(nodes.map((node) => [node.id, node.blueprint]));
  const byIdentifier = new Map(blueprints.map((blueprint) => [blueprint.identifier, blueprint]));
  return edges.filter((edge) => {
    if (edge.ownership) return true;
    const source = byIdentifier.get(blueprintOf.get(edge.sourceId) ?? "");
    return withinFocus(relationTier(source, edge.relation), focus);
  });
}

/** The distinct relation identifiers present in the graph, sorted — the relation chips'
 *  source (assumption A3: the payload carries no relation titles, so chips key on the id). */
export function relationsOf(graph: EntityGraph): string[] {
  return [...new Set(graph.edges.map((e) => e.relation))].sort((a, b) => a.localeCompare(b));
}

/** Collision-safe identity for one concrete entity relation edge. Hierarchy membership belongs
 *  to this full edge (and therefore its source blueprint), not to the relation id globally: two
 *  blueprints may both declare `parent` while only one maps it to the selected hierarchy. */
export function entityGraphEdgeKey(edge: {
  sourceId: string;
  targetId: string;
  relation: string;
}): string {
  return JSON.stringify([edge.sourceId, edge.targetId, edge.relation]);
}

/** The concrete, non-ownership edges that belong to the selected hierarchy. */
export function hierarchyEdgeKeys(graph: EntityGraph, hierarchyId: string): ReadonlySet<string> {
  return new Set(
    graph.edges
      .filter((edge) => !edge.ownership && edge.hierarchies.includes(hierarchyId))
      .map(entityGraphEdgeKey),
  );
}

/**
 * The layout request of "Show everything" above the large-graph gate (2.51.0): ONLY the selected
 * hierarchy's tree reaches dagre — every node in ONE cluster (so no compound graph and no blueprint
 * frames), and just the child→parent hierarchy edges, in the orientation they are drawn in. Every
 * relation and `$team` edge is still DRAWN (`materializeLayout` takes the full folded graph); they
 * merely do not take part in the layout. dagre 3.1.4 spreads chunks of up to 65,535 values into
 * `Math.max(...)`, which a Chromium worker's argument limit (about 63.5k) refuses once the
 * compound graph's internal node count passes it (a `RangeError` at about 990 entities with
 * blueprint clusters and `$team` edges); one cluster keeps the internal graph under twice the entities.
 */
export function toTreeLayoutRequest(
  graph: {
    nodes: readonly { id: string; blueprint?: string }[];
    edges: readonly { sourceId: string; targetId: string; field: string }[];
  },
  hierarchyEdges: ReadonlySet<string>,
  options?: LayoutOptions,
): LayoutRequest {
  return toTreeRequest(
    graph,
    (e) => hierarchyEdges.has(entityGraphEdgeKey({ sourceId: e.sourceId, targetId: e.targetId, relation: e.field })),
    options,
    // The loose entities' grids: one per blueprint (by identifier, so two blueprints sharing a
    // title never share a grid).
    (node) => node.blueprint,
  );
}

/** The entity graph's edges as `utils/graphFold.ts#foldGraph`'s generic shape — `relation`
 *  mapped onto `field`, so the fold's merge key and info stay byte-identical to the catalog
 *  graph's. */
export function toFoldable(graph: EntityGraph): { nodes: EntityGraphNode[]; edges: { sourceId: string; targetId: string; field: string }[] } {
  return {
    nodes: graph.nodes,
    edges: graph.edges.map((e) => ({ sourceId: e.sourceId, targetId: e.targetId, field: e.relation })),
  };
}

/**
 * Resolves the EFFECTIVE hierarchy id from a per-view stored choice against the current
 * `hierarchies` dictionary values (in payload order): the stored id when it is still among
 * them, else the FIRST dictionary value, else `""` (an empty dictionary — every entity is
 * then a root of the returned "hierarchy", see `buildEntityHierarchy`). Shared by
 * `pages/EntityHierarchy.tsx` and `pages/EntityGraph.tsx` so a removed/renamed hierarchy
 * falls back identically on both.
 */
export function effectiveHierarchyId(stored: string, values: readonly string[]): string {
  if (values.includes(stored)) return stored;
  return values[0] ?? "";
}

function compareEntityNodes(a: EntityGraphNode, b: EntityGraphNode): number {
  return (
    a.blueprint.localeCompare(b.blueprint) ||
    a.title.localeCompare(b.title) ||
    a.id.localeCompare(b.id)
  );
}

/**
 * Builds the containment forest of ONE named hierarchy (an id from the admin-curated
 * `hierarchies` dictionary, `hooks/useHierarchies.ts`): an entity's parent is the target of
 * the FIRST shown edge whose `hierarchies` array includes `hierarchyId`, in payload order (a
 * self-edge is ignored, and assumption A2 — a stale array value on a now-single relation can
 * still surface several parent-candidate edges for the same hierarchy — is resolved by taking
 * that first one); one relation may carry several hierarchy ids at once (a shared containment
 * link), and an entity with no shown edge naming `hierarchyId` is a root of THAT hierarchy —
 * including every entity when `hierarchyId` names no edge at all. Cycles (storable, since the
 * relation is just data) break exactly like `utils/hierarchy.ts#buildHierarchy`: promote the
 * sorted-first node of the unreached island to a root. Sort order is blueprint → title → id,
 * since entities carry no kind tier.
 */
export function buildEntityHierarchy(graph: EntityGraph, hierarchyId: string): HierarchyNode<EntityGraphNode>[] {
  const nodesById = new Map(graph.nodes.map((n) => [n.id, n]));

  const parentOf = new Map<string, string>();
  for (const edge of graph.edges) {
    // An ownership edge is never a parent link, even if it were somehow also flagged as a
    // hierarchy parent link (the server never sends both) — ownership never nests.
    if (edge.ownership) continue;
    if (!edge.hierarchies.includes(hierarchyId)) continue;
    if (edge.sourceId === edge.targetId) continue;
    if (parentOf.has(edge.sourceId)) continue;
    if (!nodesById.has(edge.targetId)) continue;
    parentOf.set(edge.sourceId, edge.targetId);
  }

  const childrenOf = new Map<string, EntityGraphNode[]>();
  for (const [childId, parentId] of parentOf) {
    const child = nodesById.get(childId);
    if (!child) continue;
    const siblings = childrenOf.get(parentId) ?? [];
    siblings.push(child);
    childrenOf.set(parentId, siblings);
  }
  const placed = new Set<string>();
  for (const children of childrenOf.values()) children.sort(compareEntityNodes);

  /** Iterative DFS keeps legal deep hierarchies stack-safe. `parentOf` gives every node at most
   * one parent, so only a cycle island can revisit the active path; skip that closing edge in
   * the same place the former recursive builder did. */
  const build = (root: EntityGraphNode): HierarchyNode<EntityGraphNode> => {
    const tree: HierarchyNode<EntityGraphNode> = { node: root, children: [] };
    const path = new Set([root.id]);
    placed.add(root.id);
    const stack: Array<{
      node: EntityGraphNode;
      tree: HierarchyNode<EntityGraphNode>;
      nextChild: number;
    }> = [{ node: root, tree, nextChild: 0 }];

    while (stack.length > 0) {
      const current = stack[stack.length - 1];
      const children = childrenOf.get(current.node.id) ?? [];
      const child = children[current.nextChild];
      if (!child) {
        path.delete(current.node.id);
        stack.pop();
        continue;
      }
      current.nextChild += 1;
      if (path.has(child.id)) continue;

      const childTree: HierarchyNode<EntityGraphNode> = { node: child, children: [] };
      current.tree.children.push(childTree);
      placed.add(child.id);
      path.add(child.id);
      stack.push({ node: child, tree: childTree, nextChild: 0 });
    }
    return tree;
  };

  const roots = graph.nodes
    .filter((node) => !parentOf.has(node.id))
    .sort(compareEntityNodes)
    .map(build);

  // Cycle islands: every parent chain loops, so nothing above reached them — promote the
  // sorted-first unplaced node to a root and keep going until everything renders once.
  const orphans = graph.nodes.filter((node) => !placed.has(node.id)).sort(compareEntityNodes);
  for (const orphan of orphans) {
    if (placed.has(orphan.id)) continue;
    roots.push(build(orphan));
  }

  return roots;
}

/**
 * Stamps the review overlay (2.74.0) on the drawn ENTITY nodes' data, by their own entity id: a
 * synthetic group node (type `entityGroup`) is no entity and gets nothing, and a collapsed node
 * shows its own status, never its hidden descendants'. Pure decoration — it runs on the nodes
 * already on the canvas, never on the layout job, so a status that arrives late or moves (a mark,
 * a policy change) can neither re-run dagre nor refit the view; only the nodes whose status
 * differs get a new object (the rest, their positions and a drag in flight, are untouched), and
 * the SAME array comes back when nothing differs, so the state setter bails out.
 */
export function stampReviewStatus<T extends { type?: string; data: { apiNode: { entityId: number }; review?: unknown } }>(
  nodes: T[],
  statusOf: (entityId: number) => string | undefined,
): T[] {
  let changed = false;
  const next = nodes.map((n) => {
    if (n.type !== "entity") return n;
    const status = statusOf(n.data.apiNode.entityId);
    if (n.data.review === status) return n;
    changed = true;
    return { ...n, data: { ...n.data, review: status } };
  });
  return changed ? next : nodes;
}
