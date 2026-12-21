import { useEffect, useMemo, useRef, useState } from "react";
import { useEdgesState, useNodesState, type Edge, type ReactFlowInstance } from "@xyflow/react";
import type { EntityGraphNode as EntityGraphNodeApi } from "../api/entities";
import { hierarchyFrameGroupsOf, paintHierarchyFrames } from "../utils/entityGraphCanvas";
import { hierarchyFrames, separateHierarchyFrameNodes } from "../utils/entityHierarchyFrames";
import { stampReviewStatus } from "../utils/entityGraph";
import { applyManualPositions, type GraphPositions, type LaidOutNode } from "../utils/graphLayout";
import { useEntityReviewStatus } from "./useEntityReviewStatus";

type EntityNode = LaidOutNode<EntityGraphNodeApi>;

/**
 * The Entity graph's LIVE canvas: React Flow owns the node state (drags stay fluent), this hook
 * rebuilds it from the decorated layout and keeps the viewport, the frames and the review overlay
 * in step. Effect order is load-bearing — review stamp, rebuild, refit — and unchanged.
 */
export function useEntityGraphCanvas({
  baseLayout,
  mode,
  positions,
  visibleFrameLevels,
}: {
  /** The decorated layout; its IDENTITY is the rebuild trigger, so the page memoises it.
   *  `framesSeparated`: the layout already keeps every frame clear (the compact tree-only one). */
  baseLayout: { nodes: EntityNode[]; edges: Edge[]; framesSeparated?: boolean };
  mode: "auto" | "manual";
  /** The SAVED positions (a stable constant while there is no layout document). */
  positions: GraphPositions;
  visibleFrameLevels: ReadonlySet<string> | null;
}) {
  const [nodes, setNodes] = useNodesState<EntityNode>([]);
  const [edges, setEdges] = useEdgesState<Edge>([]);

  // The review overlay (2.74.0) is stamped on the nodes ALREADY on the canvas, never on the layout
  // job or `baseLayout`: a status that arrives late or moves (a mark) must not re-run dagre, refit
  // the view or reset a drag in flight. One request for the page; the ref keeps a rebuilt canvas
  // (below) stamped without making the rebuild depend on the overlay.
  const { statusOf } = useEntityReviewStatus();
  const statusRef = useRef(statusOf);
  useEffect(() => {
    statusRef.current = statusOf;
    setNodes((current) => stampReviewStatus(current, statusOf));
  }, [statusOf, setNodes]);

  // Rebuild the canvas only when the graph structure (baseLayout), the layout mode, or the
  // SAVED positions change — never on every drag frame (mid-drag movement lives inside
  // useNodesState via the change set; rebuilding here mid-gesture was the flicker).
  useEffect(() => {
    // The compact layout reserved every frame's room already; separating its thousands of units
    // pairwise would only cost time (2.86.0).
    const separated = baseLayout.framesSeparated
      ? baseLayout.nodes
      : separateHierarchyFrameNodes(baseLayout.nodes, hierarchyFrameGroupsOf(baseLayout.nodes));
    setNodes(
      stampReviewStatus(
        mode === "manual"
          ? applyManualPositions(separated, positions)
          : separated,
        statusRef.current,
      ),
    );
    setEdges(baseLayout.edges);
  }, [mode, baseLayout, positions, setNodes, setEdges]);

  const [rfInstance, setRfInstance] = useState<ReactFlowInstance<EntityNode, Edge> | null>(null);
  const liveFrameGroups = hierarchyFrameGroupsOf(nodes);
  // Keyed off the LIVE node array, not `baseLayout`: React Flow's `fitView()` is queued and
  // resolves against the nodes ITS store holds once every one of them is measured. `baseLayout`
  // changes one render before the new set reaches the `nodes` prop, so a fit queued from it
  // could resolve against the previous (already measured) set — the Mantine 9.6 bump exposed
  // exactly that race after "Expand all" (an unmeasured re-added node, a fit to the old three,
  // the fourth left off-canvas). Deriving the key from `nodes` runs this effect in the commit
  // whose child `StoreUpdater` effect has already handed the new set to the store.
  const structureKey = useMemo(
    () => nodes
      .map((n) => n.id)
      .sort((a, b) => a.localeCompare(b))
      .concat(liveFrameGroups.map((group) => JSON.stringify([group.key, group.parent ?? "", group.members])))
      .join("|"),
    [nodes, liveFrameGroups],
  );
  useEffect(() => {
    void rfInstance?.fitView();
  }, [rfInstance, structureKey]);

  const frames = useMemo(
    () => hierarchyFrames(nodes, liveFrameGroups),
    [nodes, liveFrameGroups],
  );
  const paint = useMemo(
    () => paintHierarchyFrames(nodes, frames, visibleFrameLevels),
    [nodes, frames, visibleFrameLevels],
  );

  return { nodes, edges, setNodes, setRfInstance, paint };
}
