/**
 * The compact tree-only layout (2.84.0): what "Show everything" above the large-graph gate draws
 * on both canvases. One left-to-right dagre run over a shallow, wide hierarchy stacked every node
 * of a rank — and every node no hierarchy edge touches — into ONE column: on 9,941 entities the
 * canvas measured 1,360 x 738,208 px with the "composition" hierarchy and 200 x 874,784 px with
 * none. Wrapping leaves inside a layered layout does not fix that (measured: the rank columns
 * grow as wide as their widest block and stay 7-16% full), so this layout NESTS instead:
 *
 * 1. Every subtree is a box: its children's boxes packed in rows (tallest first), the node itself
 *    to the RIGHT of them, top-aligned — the child-left, parent-right orientation a dagre run gives
 *    a child -> parent edge. A parent of leaves therefore shows them as a grid beside it.
 * 2. A node with several parents sits under the first one its edges name; a link that would close
 *    a cycle is ignored for placement. Every edge is still DRAWN by the caller (`materializeLayout`).
 * 3. The trees and one grid per band (blueprint or kind) of the LOOSE nodes — those no layout edge
 *    touches — are packed the same way, tallest first, into the canvas.
 *
 * 4. A FRAMED node (2.86.0: an expanded hierarchy entity with a visible child) gets its frame's
 *    padding and header reserved around its subtree's box, so the frame drawn around its members'
 *    live positions (`utils/entityHierarchyFrames.ts#hierarchyFrames`) is exactly that box: frames
 *    nest inside their parent's and never overlap a sibling's, with nothing to push apart after.
 *
 * Every packing aims at rows [PACK_ASPECT] times as wide as the result is tall. Pure,
 * deterministic and iterative (no recursion, so a long chain cannot overflow the stack).
 */

interface CompactNode {
  id: string;
  /** The grid a loose node joins; nodes without one share a single unnamed grid. */
  band?: string;
  /** Its subtree is drawn inside a frame (see the file comment, point 4). */
  framed?: boolean;
}

export interface CompactRequest {
  nodes: readonly CompactNode[];
  /** Child → parent, as the tree-only request sends them. */
  edges: readonly { sourceId: string; targetId: string }[];
}

interface CompactSizes {
  nodeWidth: number;
  nodeHeight: number;
  /** A frame's room beside its members on every side, and above them for its label. */
  framePadding?: number;
  frameHeader?: number;
}

type Point = { x: number; y: number };
type Positions = Record<string, Point>;

interface Box {
  width: number;
  height: number;
}

/** Space between the cells of a grid of leaves (dagre's `nodesep` elsewhere in the app). */
const CELL_GAP = 24;
/** Space between sibling subtrees, so the nesting reads. */
const NEST_GAP = 48;
/** Space between a node and the children packed to its left (dagre's `ranksep` elsewhere). */
const RANK_GAP = 90;
/** Space between the packed trees and grids of the whole canvas. */
const PACK_GAP = 240;
/** Width : height every packing aims for — a screen is wider than it is tall. */
const PACK_ASPECT = 1.6;

/** Shelf-packs [boxes] in the order given; answers each one's offset and the bounding box. */
function shelf(boxes: readonly Box[], gap: number, sizes: CompactSizes): { offsets: Point[]; box: Box } {
  const area = boxes.reduce((sum, b) => sum + (b.width + gap) * (b.height + gap), 0);
  const widest = boxes.reduce((max, b) => Math.max(max, b.width), sizes.nodeWidth);
  const rowWidth = Math.max(widest, Math.sqrt(area * PACK_ASPECT));
  const offsets: Point[] = [];
  let x = 0;
  let y = 0;
  let rowHeight = 0;
  let width = 0;
  for (const b of boxes) {
    if (x > 0 && x + b.width > rowWidth) {
      x = 0;
      y += rowHeight + gap;
      rowHeight = 0;
    }
    offsets.push({ x, y });
    width = Math.max(width, x + b.width);
    x += b.width + gap;
    rowHeight = Math.max(rowHeight, b.height);
  }
  return { offsets, box: { width, height: y + rowHeight } };
}

/** Tallest first, then widest; `Array.prototype.sort` is stable, so ties keep their order. */
function bySize<T extends { box: Box }>(items: T[]): T[] {
  return items.sort((a, b) => b.box.height - a.box.height || b.box.width - a.box.width);
}

/** The placement parent of every linked node: the first parent its edges name, cycles cut. */
function placementParents(request: CompactRequest): Map<string, string> {
  const ids = new Set(request.nodes.map((n) => n.id));
  const parentOf = new Map<string, string>();
  for (const e of request.edges) {
    if (e.sourceId === e.targetId || !ids.has(e.sourceId) || !ids.has(e.targetId) || parentOf.has(e.sourceId)) continue;
    parentOf.set(e.sourceId, e.targetId);
  }
  // Walk up from every node; coming back to the walk's own path closes a cycle, so the last node
  // walked drops its parent link and becomes that cycle's root.
  const settled = new Set<string>();
  for (const { id } of request.nodes) {
    const path: string[] = [];
    const onPath = new Set<string>();
    let at: string | undefined = id;
    while (at !== undefined && !settled.has(at) && !onPath.has(at)) {
      path.push(at);
      onPath.add(at);
      at = parentOf.get(at);
    }
    if (at !== undefined && onPath.has(at)) parentOf.delete(path[path.length - 1]);
    for (const p of path) settled.add(p);
  }
  return parentOf;
}

/** Each subtree's box, bottom-up: its size, the node's x inside it, its children's offsets. */
function subtreeBoxes(
  roots: readonly string[],
  childrenOf: ReadonlyMap<string, string[]>,
  framed: ReadonlySet<string>,
  sizes: CompactSizes,
) {
  const box = new Map<string, Box>();
  const self = new Map<string, Point>();
  const childOffset = new Map<string, Point>();
  const padding = sizes.framePadding ?? 0;
  const header = sizes.frameHeader ?? 0;
  for (const root of roots) {
    const stack: { id: string; expanded: boolean }[] = [{ id: root, expanded: false }];
    while (stack.length > 0) {
      const top = stack[stack.length - 1];
      const kids = childrenOf.get(top.id) ?? [];
      if (!top.expanded && kids.length > 0) {
        top.expanded = true;
        for (const kid of kids) stack.push({ id: kid, expanded: false });
        continue;
      }
      stack.pop();
      if (kids.length === 0) {
        box.set(top.id, { width: sizes.nodeWidth, height: sizes.nodeHeight });
        continue;
      }
      const items = bySize(kids.map((id) => ({ id, box: box.get(id) ?? { width: 0, height: 0 } })));
      const allLeaves = kids.every((id) => !childrenOf.has(id));
      const packed = shelf(
        items.map((item) => item.box),
        allLeaves ? CELL_GAP : NEST_GAP,
        sizes,
      );
      // The frame's room: the members start `padding` in from its left and `padding + header` down.
      const isFramed = framed.has(top.id);
      const inset = isFramed ? { x: padding, y: padding + header } : { x: 0, y: 0 };
      const below = isFramed ? padding : 0;
      items.forEach((item, i) =>
        childOffset.set(item.id, { x: inset.x + packed.offsets[i].x, y: inset.y + packed.offsets[i].y }));
      self.set(top.id, { x: inset.x + packed.box.width + RANK_GAP, y: inset.y });
      box.set(top.id, {
        width: inset.x * 2 + packed.box.width + RANK_GAP + sizes.nodeWidth,
        height: inset.y + Math.max(packed.box.height, sizes.nodeHeight) + below,
      });
    }
  }
  return { box, self, childOffset };
}

/** One packed piece of the canvas: a tree (its root) or a band's grid (its cells' offsets). */
type Piece = { box: Box } & ({ root: string } | { cells: string[]; offsets: Point[] });

/** [value] appended to the list [map] holds under [key], creating the list on first use. */
function push<K, V>(map: Map<K, V[]>, key: K, value: V): void {
  const list = map.get(key);
  if (list) list.push(value);
  else map.set(key, [value]);
}

/** The compact tree-only layout of [request] (see the file comment): every node's TOP-LEFT position. */
export function compactTreePositions(request: CompactRequest, sizes: CompactSizes): Positions {
  const parentOf = placementParents(request);
  const childrenOf = new Map<string, string[]>();
  for (const { id } of request.nodes) {
    const parent = parentOf.get(id);
    if (parent !== undefined) push(childrenOf, parent, id);
  }
  const roots = request.nodes.filter((n) => !parentOf.has(n.id) && childrenOf.has(n.id)).map((n) => n.id);
  const framed = new Set(request.nodes.filter((n) => n.framed).map((n) => n.id));
  const { box, self, childOffset } = subtreeBoxes(roots, childrenOf, framed, sizes);

  const pieces: Piece[] = roots.map((root) => ({ root, box: box.get(root) ?? { width: 0, height: 0 } }));
  const bands = new Map<string, string[]>();
  for (const node of request.nodes) {
    if (parentOf.has(node.id) || childrenOf.has(node.id)) continue;
    push(bands, node.band ?? "", node.id);
  }
  for (const band of [...bands.keys()].sort((a, b) => (a < b ? -1 : a > b ? 1 : 0))) {
    const cells = bands.get(band) ?? [];
    const grid = shelf(
      cells.map(() => ({ width: sizes.nodeWidth, height: sizes.nodeHeight })),
      CELL_GAP,
      sizes,
    );
    pieces.push({ cells, offsets: grid.offsets, box: grid.box });
  }
  const sorted = bySize(pieces);
  const canvas = shelf(
    sorted.map((piece) => piece.box),
    PACK_GAP,
    sizes,
  );

  // Top-down: absolute positions.
  const positions: Positions = {};
  sorted.forEach((piece, i) => {
    const at = canvas.offsets[i];
    if ("cells" in piece) {
      piece.cells.forEach((id, j) => (positions[id] = { x: at.x + piece.offsets[j].x, y: at.y + piece.offsets[j].y }));
      return;
    }
    const stack: { id: string; origin: Point }[] = [{ id: piece.root, origin: at }];
    while (stack.length > 0) {
      const { id, origin } = stack.pop() as { id: string; origin: Point };
      const at = self.get(id) ?? { x: 0, y: 0 };
      positions[id] = { x: origin.x + at.x, y: origin.y + at.y };
      for (const kid of childrenOf.get(id) ?? []) {
        const offset = childOffset.get(kid) ?? { x: 0, y: 0 };
        stack.push({ id: kid, origin: { x: origin.x + offset.x, y: origin.y + offset.y } });
      }
    }
  });
  return positions;
}
