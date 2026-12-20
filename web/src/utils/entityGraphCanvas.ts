import type { Edge } from "@xyflow/react";
import type { Blueprint } from "../api/blueprints";
import type { EntityGraph, EntityGraphNode as EntityGraphNodeApi } from "../api/entities";
import type { useEntityGraphLevelView } from "../hooks/useEntityGraphLevelView";
import type { LayoutResult } from "../hooks/useGraphLayoutWorker";
import type { useLargeGraphGate } from "../hooks/useLargeGraphGate";
import {
  hierarchyFrameLayout,
  type HierarchyFrameGroup,
  type HierarchyFrameLayout,
} from "./entityHierarchyFrames";
import {
  buildEntityHierarchy,
  entityGraphEdgeKey,
  filterEdgesByTierFocus,
  filterEntityGraph,
  hierarchyEdgeKeys,
  OWNERSHIP_EDGE_STYLE,
  toFoldable,
  toTreeLayoutRequest,
} from "./entityGraph";
import type { FoldedGraph } from "./graphFold";
import { groupNodeId, isGroupId, type GroupSpec } from "./graphGroups";
import {
  layoutOptions,
  materializeLayout,
  LARGE_GRAPH_NODES,
  toLayoutRequest,
  type ClusterAccessor,
  type ClusterFrame,
  type LaidOutNode,
} from "./graphLayout";
import { OWNERSHIP_RELATION } from "./systemBlueprints";
import type { Tier } from "./tiers";

/** Entity nodes share the common materializer; hierarchy grouping is supplied per layout job. */
const ENTITY_NODE: ClusterAccessor<EntityGraphNodeApi> = {
  keyOf: () => undefined,
  nodeType: "entity",
};

/** The top-level view's group roots (2.51.0): one synthetic node per blueprint whose flat roots the
 *  plain top level cannot fold (`utils/graphGroups.ts`). It wears the blueprint's title; the page
 *  never navigates from, drags or saves it. */
export const ENTITY_GROUPS: GroupSpec<EntityGraphNodeApi> = {
  keyOf: (n) => n.blueprint,
  make: (key, members) => ({
    id: groupNodeId(key),
    entityId: 0,
    blueprint: key,
    blueprintTitle: members[0]?.blueprintTitle ?? key,
    identifier: groupNodeId(key),
    title: members[0]?.blueprintTitle ?? key,
    findings: 0,
  }),
};

export function toggleCollapsed(current: { collapsed: string[] }, id: string) {
  return current.collapsed.includes(id)
    ? current.collapsed.filter((entry) => entry !== id)
    : [...current.collapsed, id];
}

/**
 * Relation chips, then the Focus's edge thinning — BEFORE the fold and dagre, so a hidden
 * edge neither stands in for a collapsed subtree nor takes part in the layout.
 */
export function foldableGraphOf(
  graph: EntityGraph,
  disabledRelations: ReadonlySet<string>,
  focus: Tier | null,
  focusBlueprints: readonly Blueprint[],
) {
  const chipFiltered = filterEntityGraph(graph, disabledRelations);
  // The tier Focus also thins relation edges (by the relation's tier on its source
  // blueprint). The containment forest above still reads the full payload, so an entity
  // stays collapsible under any Focus.
  return toFoldable(
    focus === null
      ? chipFiltered
      : {
          nodes: chipFiltered.nodes,
          edges: filterEdgesByTierFocus(chipFiltered.edges, chipFiltered.nodes, focusBlueprints, focus),
        },
  );
}

/**
 * Hierarchy edges draw solid and thicker, labelled by relation id — folding can still dash one
 * that stands in for a hidden relation, so the fold's own style wins when both apply. Ownership
 * ($team) edges draw dotted gray — the fold's own dash still wins when an ownership edge is ALSO
 * a stand-in for a hidden relation (`e.style` spread last).
 */
export function styleEdges(edges: Edge[], selectedHierarchyEdges: ReadonlySet<string>): Edge[] {
  return edges
    .map((e) =>
      selectedHierarchyEdges.has(entityGraphEdgeKey({
        sourceId: e.source,
        targetId: e.target,
        relation: (e.data as { field?: string } | undefined)?.field ?? "",
      })) && !e.style
        ? { ...e, style: { strokeWidth: 2 } }
        : e,
    )
    .map((e) =>
      (e.data as { field?: string } | undefined)?.field === OWNERSHIP_RELATION
        ? { ...e, style: { ...OWNERSHIP_EDGE_STYLE, ...(e.style ?? {}) } }
        : e,
    );
}

const EMPTY_HIERARCHY_FRAME_GROUPS: HierarchyFrameGroup[] = [];
const EMPTY_HIERARCHY_FRAME_LAYOUT: HierarchyFrameLayout = {
  groups: EMPTY_HIERARCHY_FRAME_GROUPS,
  clusterByNode: new Map<string, string>(),
};

export function hierarchyFrameGroupsOf(
  nodes: readonly LaidOutNode<EntityGraphNodeApi>[],
): readonly HierarchyFrameGroup[] {
  return (nodes[0]?.data.hierarchyFrameGroups as readonly HierarchyFrameGroup[] | undefined)
    ?? EMPTY_HIERARCHY_FRAME_GROUPS;
}

/** A synthetic group root is no entity: it wears its own face and is never dragged. */
export function withGroupFace(
  n: LaidOutNode<EntityGraphNodeApi>,
  overlayActive: boolean,
): LaidOutNode<EntityGraphNodeApi> {
  if (!isGroupId(n.id)) return n;
  // A group's toggle edits the transient overlay only: with the overlay gone (a stale canvas kept
  // on screen while a newer layout computes) it must not act.
  const fold = n.data.fold && { ...n.data.fold, disabled: n.data.fold.disabled || !overlayActive };
  return { ...n, type: "entityGroup", draggable: false, data: fold ? { ...n.data, fold } : n.data };
}

/**
 * The layout job of one folded graph (the layout runs on exactly its `request`; tier dots, hierarchy
 * emphasis, ownership dashes and the fold toggles are decoration applied later).
 */
export function structuralJob(
  folded: FoldedGraph<EntityGraphNodeApi>,
  graph: EntityGraph,
  forest: ReturnType<typeof buildEntityHierarchy>,
  hierarchyId: string,
  showAll: boolean,
) {
  // Carried with the job so a result is always decorated against the hierarchy it was
  // laid out for, even while a newer layout is pending.
  const selectedHierarchyEdges = hierarchyEdgeKeys(graph, hierarchyId);
  const options = layoutOptions(folded.nodes.length, showAll);
  // "Show everything" above the gate lays out the selected hierarchy's TREE only (one cluster, no
  // frames, hierarchy edges alone); every edge is still drawn from `folded` by `materializeLayout`.
  const treeOnly = showAll && folded.nodes.length > LARGE_GRAPH_NODES;
  // The capacity escape hatch is deliberately unframed, so do not walk a potentially 10,000-
  // entity forest just to discard its memberships after layout.
  const frameLayout = treeOnly ? EMPTY_HIERARCHY_FRAME_LAYOUT : hierarchyFrameLayout(forest, folded);
  const hierarchyCluster: ClusterAccessor<EntityGraphNodeApi> = {
    keyOf: (node) => frameLayout.clusterByNode.get(node.id),
    nodeType: "entity",
  };
  return {
    folded,
    frameLayout,
    selectedHierarchyEdges,
    treeOnly,
    request: treeOnly
      ? toTreeLayoutRequest(folded, selectedHierarchyEdges, options)
      : {
          ...toLayoutRequest(folded, hierarchyCluster, options),
          clusters: frameLayout.groups
            .filter((group) => frameLayout.clusterByNode.get(group.key) === group.key)
            .map((group) => ({
            key: group.key,
            ...(group.parent ? { parent: group.parent } : {}),
            })),
        },
  };
}

export type EntityStructuralJob = ReturnType<typeof structuralJob>;

/** What `decorateEntityLayout` reads besides the worker's answer. */
export interface EntityLayoutDecoration {
  /** The newest structural job, which may still be pending in the worker. */
  structural: EntityStructuralJob | null;
  temporaryFold: boolean;
  layoutReady: boolean;
  topLevelActive: boolean;
  tierOf: (blueprint: string) => Tier | null;
  /** The stable fold toggle (`useEntityGraphFoldToggle`). */
  onToggle: (id: string) => void;
}

/**
 * Decorates the worker's answer into the canvas arrays: fold toggles and their `disabled` state,
 * tier dots, hierarchy/ownership edge styles and frame ownership. Pure, so the `baseLayout` memo
 * in the page is the only thing that decides when it re-runs.
 */
export function decorateEntityLayout(
  laid: LayoutResult<EntityStructuralJob> | null,
  { structural, temporaryFold, layoutReady, topLevelActive, tierOf, onToggle }: EntityLayoutDecoration,
) {
  if (!laid) {
    return {
      nodes: [] as LaidOutNode<EntityGraphNodeApi>[],
      edges: [] as Edge[],
      anyCollapsed: false,
    };
  }
  // The folded graph the positions were computed FOR (not the newest one, which may be pending).
  const { folded, frameLayout, selectedHierarchyEdges } = laid.source;
  // The retained canvas may belong to a different fold view while the worker is busy.
  const foldDisabled = laid.source !== structural || (!temporaryFold && !layoutReady);
  const laidOut = materializeLayout(folded, ENTITY_NODE, laid.positions);
  const edges = styleEdges(laidOut.edges, selectedHierarchyEdges);
  // Frame ownership comes from the same completed layout snapshot as the frames themselves.
  // This includes nested expanded branches and excludes folded, leaf, isolated, synthetic, and
  // tree-only nodes because none of those has an entry in this snapshot's groups.
  const frameRootIds = new Set(frameLayout.groups.map((group) => group.key));
  const nodes = laidOut.nodes
    .map((n) => {
      const info = folded.info.get(n.id);
      const tiered = {
        ...n.data,
        tier: tierOf(n.data.apiNode.blueprint),
        frameRoot: frameRootIds.has(n.id),
        hierarchyFrameGroups: frameLayout.groups,
      };
      return {
        ...n,
        data: info
          ? { ...tiered, fold: { ...info, disabled: foldDisabled, onToggle: () => onToggle(n.id) } }
          : tiered,
      };
    })
    .map((n) => withGroupFace(n, topLevelActive));
  const anyCollapsed = [...folded.info.values()].some((info) => info.collapsed);
  return { nodes, edges, anyCollapsed };
}

/** Which fold the canvas draws: the Zoom level's preset view when one is chosen, else the large-graph gate's. */
export function resolveCanvasView(
  gate: ReturnType<typeof useLargeGraphGate<EntityGraphNodeApi>>,
  levels: ReturnType<typeof useEntityGraphLevelView>,
) {
  if (levels.focus) {
    const clearZoom = () => levels.selectZoom(null);
    return {
      ...gate,
      ...levels.focus,
      overlay: null,
      canShowTopLevel: false,
      toggleTemporary: levels.toggleZoomNode,
      onLargeFailure: clearZoom,
    };
  }
  return {
    ...gate,
    toggleTemporary: gate.overlay ? gate.toggle : null,
    onLargeFailure: gate.canShowTopLevel ? gate.showTopLevel : gate.leaveShowAll,
  };
}

/** Filter paint without changing live positions, worker inputs, or any of the frame bounds. */
export function paintHierarchyFrames(
  nodes: LaidOutNode<EntityGraphNodeApi>[],
  frames: ClusterFrame[],
  visible: ReadonlySet<string> | null,
) {
  if (visible === null || frames.length === 0) return { nodes, frames };
  const hidden = new Set(nodes
    .filter((node) => node.data.frameRoot === true && !visible.has(node.data.apiNode.blueprint))
    .map((node) => node.id));
  return {
    nodes: nodes.map((node) => hidden.has(node.id) ? { ...node, data: { ...node.data, frameRoot: false } } : node),
    frames: frames.filter((frame) => !hidden.has(frame.key)),
  };
}
