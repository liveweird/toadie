import type { EntityGraphNode } from "../api/entities";
import type { FoldedGraph } from "./graphFold";
import {
  FRAME_HEADER,
  FRAME_PADDING,
  GRAPH_NODE_HEIGHT,
  GRAPH_NODE_WIDTH,
  toTreeRequest,
  type ClusterFrame,
  type LaidOutNode,
  type LayoutOptions,
  type LayoutRequest,
} from "./graphLayout";
import type { HierarchyNode } from "./hierarchy";

/** One expanded hierarchy entity's visual group. Members belong directly to this frame; nested
 * child frames carry their own members and are folded into their parent's bounds bottom-up. */
export interface HierarchyFrameGroup {
  key: string;
  label: string;
  depth: number;
  parent?: string;
  members: string[];
}

export interface HierarchyFrameLayout {
  groups: HierarchyFrameGroup[];
  clusterByNode: ReadonlyMap<string, string>;
}

/** Dagre's nested compound layout grows sharply with depth. Three levels cover the ordinary
 * domain → system → service shape; deeper visual frames remain complete but share the deepest
 * bounded layout cluster. */
const HIERARCHY_LAYOUT_CLUSTER_DEPTH = 3;

/**
 * Builds the nested frame tree over the exact folded graph that is being laid out. Every visible,
 * expanded entity with a visible child owns a frame. Its node and unframed descendants belong
 * directly to it; a framed child becomes a nested compound cluster. The traversal is iterative,
 * and each visible node is assigned once, keeping deep legal hierarchies stack-safe and linear.
 */
export function hierarchyFrameLayout(
  forest: readonly HierarchyNode<EntityGraphNode>[],
  folded: FoldedGraph<EntityGraphNode>,
): HierarchyFrameLayout {
  const visible = new Set(folded.nodes.map((node) => node.id));
  const groups: HierarchyFrameGroup[] = [];
  const groupByKey = new Map<string, HierarchyFrameGroup>();
  const clusterByNode = new Map<string, string>();
  const pending = forest
    .slice()
    .reverse()
    .map((item) => ({
      item,
      parent: undefined as string | undefined,
      layoutParent: undefined as string | undefined,
      depth: 0,
    }));

  while (pending.length > 0) {
    const current = pending.pop();
    if (!current || !visible.has(current.item.node.id)) continue;

    const id = current.item.node.id;
    const expanded = folded.info.get(id)?.collapsed !== true;
    const ownsFrame = expanded && current.item.children.some((child) => visible.has(child.node.id));
    let childParent = current.parent;
    let childLayoutParent = current.layoutParent;
    let childDepth = current.depth;

    if (ownsFrame) {
      const group: HierarchyFrameGroup = {
        key: id,
        label: current.item.node.title || current.item.node.identifier,
        depth: current.depth,
        ...(current.parent ? { parent: current.parent } : {}),
        members: [id],
      };
      groups.push(group);
      groupByKey.set(id, group);
      if (current.depth < HIERARCHY_LAYOUT_CLUSTER_DEPTH) childLayoutParent = id;
      childParent = id;
      childDepth = current.depth + 1;
    } else if (current.parent) {
      groupByKey.get(current.parent)?.members.push(id);
    }
    if (childLayoutParent) clusterByNode.set(id, childLayoutParent);

    for (let index = current.item.children.length - 1; index >= 0; index -= 1) {
      pending.push({
        item: current.item.children[index],
        parent: childParent,
        layoutParent: childLayoutParent,
        depth: childDepth,
      });
    }
  }

  return { groups, clusterByNode };
}

/**
 * "Show everything" above the large-graph gate WITH frames (2.86.0): the compact tree-only request
 * whose placement tree IS the frame tree. Each frame's direct members hang under its entity and
 * each nested frame under its parent's, so the compact layout nests every frame's subtree in one
 * box and reserves the frame's room around it (`utils/compactTreeLayout.ts`, point 4); a visible
 * node in no frame is loose and joins its blueprint's grid. Taking the edges from the frame
 * tree, not from the hierarchy edges, keeps placement and frames from ever disagreeing about a
 * node with two parents.
 */
export function framedTreeLayoutRequest(
  nodes: readonly { id: string; blueprint?: string }[],
  layout: HierarchyFrameLayout,
  options?: LayoutOptions,
): LayoutRequest {
  const edges: { sourceId: string; targetId: string }[] = [];
  for (const group of layout.groups) {
    for (const member of group.members) {
      if (member !== group.key) edges.push({ sourceId: member, targetId: group.key });
    }
    if (group.parent) edges.push({ sourceId: group.key, targetId: group.parent });
  }
  const framed = new Set(layout.groups.map((group) => group.key));
  const request = toTreeRequest({ nodes, edges }, () => true, options, (node) => node.blueprint);
  return {
    ...request,
    nodes: request.nodes.map((node) => (framed.has(node.id) ? { ...node, framed: true } : node)),
  };
}

interface Bounds {
  left: number;
  top: number;
  right: number;
  bottom: number;
}
const FRAME_GAP = 8;
interface FrameUnit {
  key: string;
  bounds: Bounds;
  nodeId?: string;
  groupKey?: string;
}

function boxesOverlapHorizontally(a: Bounds, b: Bounds): boolean {
  return a.left < b.right && b.left < a.right;
}

function nodeBounds(node: LaidOutNode<EntityGraphNode>): Bounds {
  return {
    left: node.position.x,
    top: node.position.y,
    right: node.position.x + GRAPH_NODE_WIDTH,
    bottom: node.position.y + GRAPH_NODE_HEIGHT,
  };
}

function frameAround(group: HierarchyFrameGroup, bounds: readonly Bounds[]): ClusterFrame | undefined {
  if (bounds.length === 0) return undefined;
  // A loop, not `Math.min(...)`: a top frame on the large canvas can hold more members than a
  // spread call takes arguments.
  let { left, top, right, bottom } = bounds[0];
  for (const bound of bounds) {
    left = Math.min(left, bound.left);
    top = Math.min(top, bound.top);
    right = Math.max(right, bound.right);
    bottom = Math.max(bottom, bound.bottom);
  }
  return {
    key: group.key,
    label: group.label,
    depth: group.depth,
    x: left - FRAME_PADDING,
    y: top - FRAME_PADDING - FRAME_HEADER,
    width: right - left + FRAME_PADDING * 2,
    height: bottom - top + FRAME_PADDING * 2 + FRAME_HEADER,
  };
}

function separateUnits(units: FrameUnit[], enabled: boolean): Array<FrameUnit & { dy: number }> {
  if (!enabled) return units.map((unit) => ({ ...unit, dy: 0 }));
  const placed: Bounds[] = [];
  const result: Array<FrameUnit & { dy: number }> = [];
  units.sort((a, b) => a.bounds.top - b.bounds.top || a.bounds.left - b.bounds.left || a.key.localeCompare(b.key));
  for (const unit of units) {
    let delta = 0;
    for (const earlier of placed) {
      if (boxesOverlapHorizontally(unit.bounds, earlier)) {
        delta = Math.max(delta, earlier.bottom + FRAME_GAP - unit.bounds.top);
      }
    }
    const bounds = { ...unit.bounds, top: unit.bounds.top + delta, bottom: unit.bounds.bottom + delta };
    placed.push(bounds);
    result.push({ ...unit, bounds, dy: delta });
  }
  return result;
}

function frameGeometry(
  nodes: readonly LaidOutNode<EntityGraphNode>[],
  groups: readonly HierarchyFrameGroup[],
  separate: boolean,
): { frames: ClusterFrame[]; offsets: ReadonlyMap<string, number> } {
  const nodesById = new Map(nodes.map((node) => [node.id, node]));
  const unitsByGroup = new Map(groups.map((group) => [group.key, [] as FrameUnit[]]));
  const directNodeIds = new Set<string>();
  for (const group of groups) {
    const units = unitsByGroup.get(group.key) as FrameUnit[];
    for (const id of group.members) {
      directNodeIds.add(id);
      const node = nodesById.get(id);
      if (node) units.push({ key: `node:${id}`, bounds: nodeBounds(node), nodeId: id });
    }
  }

  const frames = new Map<string, ClusterFrame>();
  const nodeOffsets = new Map<string, number>();
  const groupOffsets = new Map<string, number>();
  for (const group of groups.slice().reverse()) {
    const separated = separateUnits(unitsByGroup.get(group.key) ?? [], separate);
    for (const unit of separated) {
      if (unit.nodeId && unit.dy > 0) nodeOffsets.set(unit.nodeId, unit.dy);
      if (unit.groupKey && unit.dy > 0) groupOffsets.set(unit.groupKey, unit.dy);
    }
    const frame = frameAround(group, separated.map((unit) => unit.bounds));
    if (!frame) continue;
    frames.set(group.key, frame);
    if (group.parent) {
      unitsByGroup.get(group.parent)?.push({
        key: `frame:${group.key}`,
        bounds: { left: frame.x, top: frame.y, right: frame.x + frame.width, bottom: frame.y + frame.height },
        groupKey: group.key,
      });
    }
  }
  if (!separate) {
    return { frames: groups.flatMap((group) => frames.get(group.key) ?? []), offsets: nodeOffsets };
  }

  const topUnits: FrameUnit[] = groups
    .filter((group) => !group.parent)
    .flatMap((group) => {
      const frame = frames.get(group.key);
      return frame ? [{
        key: `frame:${group.key}`,
        bounds: { left: frame.x, top: frame.y, right: frame.x + frame.width, bottom: frame.y + frame.height },
        groupKey: group.key,
      }] : [];
    });
  for (const node of nodes) {
    if (directNodeIds.has(node.id)) continue;
    topUnits.push({
      key: `node:${node.id}`,
      bounds: nodeBounds(node),
      nodeId: node.id,
    });
  }
  for (const unit of separateUnits(topUnits, separate)) {
    if (unit.nodeId && unit.dy > 0) nodeOffsets.set(unit.nodeId, unit.dy);
    if (unit.groupKey && unit.dy > 0) groupOffsets.set(unit.groupKey, unit.dy);
  }

  const accumulatedGroupOffsets = new Map<string, number>();
  for (const group of groups) {
    const inherited = group.parent ? (accumulatedGroupOffsets.get(group.parent) ?? 0) : 0;
    const accumulated = inherited + (groupOffsets.get(group.key) ?? 0);
    accumulatedGroupOffsets.set(group.key, accumulated);
    for (const id of group.members) {
      nodeOffsets.set(id, (nodeOffsets.get(id) ?? 0) + accumulated);
    }
  }

  return { frames: groups.flatMap((group) => frames.get(group.key) ?? []), offsets: nodeOffsets };
}

/** Live node positions plus the snapshot's group tree become nested frame rectangles. */
export function hierarchyFrames(
  nodes: readonly LaidOutNode<EntityGraphNode>[],
  groups: readonly HierarchyFrameGroup[],
): ClusterFrame[] {
  if (groups.length === 0) return [];
  return frameGeometry(nodes, groups, false).frames;
}

/** Clears Auto-mode collisions left below Dagre's bounded compound depth. */
export function separateHierarchyFrameNodes(
  nodes: readonly LaidOutNode<EntityGraphNode>[],
  groups: readonly HierarchyFrameGroup[],
): LaidOutNode<EntityGraphNode>[] {
  if (groups.length === 0) return nodes.slice();
  const offsets = frameGeometry(nodes, groups, true).offsets;
  return nodes.map((node) => ({
    ...node,
    position: { ...node.position, y: node.position.y + (offsets.get(node.id) ?? 0) },
  }));
}
