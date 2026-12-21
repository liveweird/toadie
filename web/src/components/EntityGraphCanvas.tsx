import type { ReactNode } from "react";
import { Paper, useComputedColorScheme } from "@mantine/core";
import { Background, Controls, ReactFlow, type Edge, type ReactFlowInstance } from "@xyflow/react";
import "@xyflow/react/dist/style.css";
import type { EntityGraphNode as EntityGraphNodeApi } from "../api/entities";
import type { EntityGraphNodeHandlers } from "../hooks/useEntityGraphNodeEvents";
import { GRAPH_MIN_ZOOM, isVirtualized, type ClusterFrame, type LaidOutNode } from "../utils/graphLayout";
import classes from "../theme.module.css";
import ClusterFrames from "./ClusterFrames";
import EntityGraphNode from "./EntityGraphNode";
import EntityGroupNode from "./EntityGroupNode";

const NODE_TYPES = { entity: EntityGraphNode, entityGroup: EntityGroupNode };

/** The Entity graph's React Flow canvas in its bordered frame; `children` ride inside the frame (the node menu). */
export default function EntityGraphCanvas({
  nodes,
  edges,
  frames,
  drawnCount,
  draggable,
  onInit,
  handlers,
  children,
}: {
  /** What to paint (the review overlay and frame filtering applied). */
  nodes: LaidOutNode<EntityGraphNodeApi>[];
  edges: Edge[];
  frames: ClusterFrame[];
  /** The full laid-out node count, which virtualization and the e2e read. */
  drawnCount: number;
  draggable: boolean;
  onInit: (instance: ReactFlowInstance<LaidOutNode<EntityGraphNodeApi>, Edge>) => void;
  handlers: EntityGraphNodeHandlers;
  children?: ReactNode;
}) {
  const colorScheme = useComputedColorScheme("light");
  return (
    <Paper withBorder radius="md" className={classes.fillPageCanvas}>
      <ReactFlow
        nodes={nodes}
        edges={edges}
        nodeTypes={NODE_TYPES}
        onInit={onInit}
        onNodesChange={handlers.onNodesChange}
        onNodeDragStart={handlers.onNodeDragStart}
        onNodeDragStop={handlers.onNodeDragStop}
        onNodeClick={handlers.onNodeClick}
        onNodeContextMenu={handlers.onNodeContextMenu}
        forceColorMode={colorScheme}
        fitView
        onlyRenderVisibleElements={isVirtualized(drawnCount)}
        // The drawn count straight from the store-bound array (React Flow forwards unknown props
        // to its wrapper): with virtualization the DOM holds only what is in view, so tests
        // read the full laid-out set here.
        data-drawn-nodes={drawnCount}
        minZoom={GRAPH_MIN_ZOOM}
        nodesDraggable={draggable}
        nodesConnectable={false}
        edgesFocusable={false}
        proOptions={{ hideAttribution: false }}
      >
        <ClusterFrames frames={frames} variant="hierarchy" cull={isVirtualized(drawnCount)} />
        <Background />
        <Controls showInteractive={false} />
      </ReactFlow>
      {children}
    </Paper>
  );
}
