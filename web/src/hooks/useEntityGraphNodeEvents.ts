import { useRef, useState, type Dispatch, type MouseEvent, type SetStateAction } from "react";
import { useNavigate } from "react-router-dom";
import type { NodeChangeset } from "@xyflow/react";
import type { EntityGraphNode as EntityGraphNodeApi } from "../api/entities";
import type { EntityNodeContextMenuTarget } from "../components/EntityNodeContextMenu";
import { entityViewPath } from "../utils/entityLinks";
import { isGroupId } from "../utils/graphGroups";
import type { GraphPositions, LaidOutNode } from "../utils/graphLayout";
import type { useGraphLayout } from "./useGraphLayout";

type EntityNode = LaidOutNode<EntityGraphNodeApi>;

/** The handlers `EntityGraphCanvas` hands to React Flow. */
export interface EntityGraphNodeHandlers {
  onNodesChange: (changes: NodeChangeset<EntityNode>) => void;
  onNodeDragStart: () => void;
  onNodeDragStop: () => void;
  onNodeClick: (event: MouseEvent, node: EntityNode) => void;
  onNodeContextMenu: (event: MouseEvent, node: EntityNode) => void;
}

/**
 * What a user does TO a node on the Entity graph: drag it (persisting only a drag END, in Manual
 * mode), click it (navigates to the entity, never right after a drag) and right-click it (opens
 * the query-action menu). Synthetic group roots take part in none of it.
 */
export function useEntityGraphNodeEvents({
  mode,
  layoutReady,
  setNodes,
  updateLayout,
}: {
  mode: "auto" | "manual";
  layoutReady: boolean;
  setNodes: Dispatch<SetStateAction<EntityNode[]>>;
  updateLayout: ReturnType<typeof useGraphLayout>["update"];
}) {
  const navigate = useNavigate();

  // Live drag: the change set applied to the live nodes keeps the gesture fluent — mid-drag frames
  // never touch `positions` (writing them re-ran dagre and wholesale-replaced the node array
  // mid-gesture, blanking the canvas). Only a drag end persists, accumulated across the whole
  // batch: a multi-select drag ends several nodes in ONE changes array.
  function onNodesChange(changes: NodeChangeset<EntityNode>) {
    setNodes((current) => changes.applyTo(current));
    if (mode !== "manual" || !layoutReady) return;
    const endedPositions: GraphPositions = {};
    let dragEnded = false;
    for (const change of changes) {
      // Group roots are synthetic: never part of the persisted positions.
      if (change.type !== "position" || isGroupId(change.id)) continue;
      if (change.position) endedPositions[change.id] = { x: change.position.x, y: change.position.y };
      if (change.dragging === false) dragEnded = true;
    }
    if (dragEnded) {
      updateLayout((current) => ({
        ...current,
        positions: { ...current.positions, ...endedPositions },
      }), true);
    }
  }

  // A drag must never navigate — React Flow can fire onNodeClick after a drag, so the ref
  // swallows the click that belongs to a drag gesture.
  const draggedRef = useRef(false);
  function onNodeDragStart() {
    draggedRef.current = true;
  }
  function onNodeDragStop() {
    window.setTimeout(() => {
      draggedRef.current = false;
    }, 0);
  }

  function onNodeClick(_event: MouseEvent, node: EntityNode) {
    if (draggedRef.current || isGroupId(node.id)) return;
    navigate(entityViewPath(node.data.apiNode.blueprint, node.data.apiNode.identifier));
  }

  const [menuTarget, setMenuTarget] = useState<EntityNodeContextMenuTarget | null>(null);
  function onNodeContextMenu(event: MouseEvent, node: EntityNode) {
    event.preventDefault();
    // A group root is no entity: no menu, no query actions.
    if (isGroupId(node.id)) return;
    const apiNode = node.data.apiNode;
    setMenuTarget({
      node: { blueprint: apiNode.blueprint, identifier: apiNode.identifier },
      entityId: apiNode.entityId,
      name: apiNode.title,
      x: event.clientX,
      y: event.clientY,
    });
  }

  const handlers: EntityGraphNodeHandlers = {
    onNodesChange,
    onNodeDragStart,
    onNodeDragStop,
    onNodeClick,
    onNodeContextMenu,
  };
  return { handlers, menuTarget, closeMenu: () => setMenuTarget(null) };
}
