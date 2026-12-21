import { describe, expect, test } from "vitest";
import { compactTreePositions, type CompactRequest } from "./compactTreeLayout";

const SIZES = { nodeWidth: 200, nodeHeight: 64 };

const layout = (request: CompactRequest) => compactTreePositions(request, SIZES);
const nodes = (...ids: string[]) => ids.map((id) => ({ id }));
const edge = (child: string, parent: string) => ({ sourceId: child, targetId: parent });

/** No two node rectangles share any area. */
function overlaps(positions: Record<string, { x: number; y: number }>): string[] {
  const entries = Object.entries(positions).sort((a, b) => a[1].x - b[1].x);
  const found: string[] = [];
  for (let i = 0; i < entries.length; i++) {
    const [a, p] = entries[i];
    for (let j = i + 1; j < entries.length && entries[j][1].x < p.x + SIZES.nodeWidth; j++) {
      const [b, q] = entries[j];
      if (Math.abs(p.y - q.y) < SIZES.nodeHeight) found.push(`${a}/${b}`);
    }
  }
  return found;
}

function extent(positions: Record<string, { x: number; y: number }>) {
  const xs = Object.values(positions).map((p) => p.x);
  const ys = Object.values(positions).map((p) => p.y);
  return {
    width: Math.max(...xs) - Math.min(...xs) + SIZES.nodeWidth,
    height: Math.max(...ys) - Math.min(...ys) + SIZES.nodeHeight,
  };
}

describe("compactTreePositions", () => {
  test("an empty request places nothing", () => {
    expect(layout({ nodes: [], edges: [] })).toEqual({});
  });

  test("one loose node sits at the origin", () => {
    expect(layout({ nodes: nodes("a"), edges: [] })).toEqual({ a: { x: 0, y: 0 } });
  });

  test("loose nodes of one band form a near-square grid, not a column", () => {
    const ids = Array.from({ length: 400 }, (_, i) => `n${i}`);
    const positions = layout({ nodes: nodes(...ids), edges: [] });
    expect(Object.keys(positions)).toHaveLength(400);
    expect(overlaps(positions)).toEqual([]);
    const { width, height } = extent(positions);
    expect(width / height).toBeGreaterThan(0.8);
    expect(width / height).toBeLessThan(2.5);
    // Request order, row by row.
    expect(positions.n0).toEqual({ x: 0, y: 0 });
    expect(positions.n1.y).toBe(0);
    expect(positions.n1.x).toBeGreaterThan(positions.n0.x);
  });

  test("each band gets its own grid, and no grid mixes two bands", () => {
    const request: CompactRequest = {
      nodes: [
        ...Array.from({ length: 30 }, (_, i) => ({ id: `s${i}`, band: "service" })),
        ...Array.from({ length: 30 }, (_, i) => ({ id: `t${i}`, band: "team" })),
        ...Array.from({ length: 30 }, (_, i) => ({ id: `u${i}` })),
      ],
      edges: [],
    };
    const positions = layout(request);
    expect(overlaps(positions)).toEqual([]);
    const box = (prefix: string) => extentOf(positions, (id) => id.startsWith(prefix));
    const [s, t, u] = [box("s"), box("t"), box("u")];
    for (const [a, b] of [
      [s, t],
      [s, u],
      [t, u],
    ]) {
      const apart = a.right <= b.left || b.right <= a.left || a.bottom <= b.top || b.bottom <= a.top;
      expect(apart).toBe(true);
    }
  });

  test("a parent sits to the right of its children, top-aligned, and its leaves form a grid", () => {
    const leaves = Array.from({ length: 12 }, (_, i) => `leaf${i}`);
    const positions = layout({ nodes: nodes("root", ...leaves), edges: leaves.map((l) => edge(l, "root")) });
    expect(overlaps(positions)).toEqual([]);
    const leafBox = extentOf(positions, (id) => id.startsWith("leaf"));
    expect(positions.root.x).toBeGreaterThanOrEqual(leafBox.right);
    expect(positions.root.y).toBe(leafBox.top);
    // More than one row and more than one column.
    expect(new Set(leaves.map((l) => positions[l].y)).size).toBeGreaterThan(1);
    expect(new Set(leaves.map((l) => positions[l].x)).size).toBeGreaterThan(1);
  });

  test("a deep tree nests: every node lies right of its whole subtree", () => {
    const ids: string[] = ["root"];
    const edges: { sourceId: string; targetId: string }[] = [];
    for (let s = 0; s < 6; s++) {
      ids.push(`sys${s}`);
      edges.push(edge(`sys${s}`, "root"));
      for (let c = 0; c < 5; c++) {
        ids.push(`svc${s}.${c}`);
        edges.push(edge(`svc${s}.${c}`, `sys${s}`));
        for (let w = 0; w < (c % 3) + 1; w++) {
          ids.push(`wl${s}.${c}.${w}`);
          edges.push(edge(`wl${s}.${c}.${w}`, `svc${s}.${c}`));
        }
      }
    }
    const positions = layout({ nodes: nodes(...ids), edges });
    expect(Object.keys(positions).sort()).toEqual([...ids].sort());
    expect(overlaps(positions)).toEqual([]);
    for (let s = 0; s < 6; s++) {
      const sub = extentOf(positions, (id) => id.startsWith(`svc${s}.`) || id.startsWith(`wl${s}.`));
      expect(positions[`sys${s}`].x).toBeGreaterThanOrEqual(sub.right);
    }
    const all = extentOf(positions, (id) => id !== "root");
    expect(positions.root.x).toBeGreaterThanOrEqual(all.right);
  });

  test("trees and loose nodes share one canvas without overlap, closer to square than a column", () => {
    const ids: string[] = [];
    const edges: { sourceId: string; targetId: string }[] = [];
    for (let t = 0; t < 8; t++) {
      ids.push(`r${t}`);
      for (let k = 0; k < 40; k++) {
        ids.push(`r${t}k${k}`);
        edges.push(edge(`r${t}k${k}`, `r${t}`));
      }
    }
    const loose = Array.from({ length: 200 }, (_, i) => ({ id: `loose${i}`, band: i % 2 ? "a" : "b" }));
    const positions = layout({ nodes: [...nodes(...ids), ...loose], edges });
    expect(Object.keys(positions)).toHaveLength(ids.length + loose.length);
    expect(overlaps(positions)).toEqual([]);
    const { width, height } = extent(positions);
    expect(width / height).toBeGreaterThan(0.5);
    expect(width / height).toBeLessThan(3);
  });

  test("a node with two parents is placed once, under the first parent its edges name", () => {
    const positions = layout({
      nodes: nodes("p1", "p2", "shared", "a", "b"),
      edges: [edge("shared", "p1"), edge("shared", "p2"), edge("a", "p2"), edge("b", "p2")],
    });
    expect(Object.keys(positions).sort()).toEqual(["a", "b", "p1", "p2", "shared"]);
    expect(overlaps(positions)).toEqual([]);
    expect(positions.p1.x).toBeGreaterThan(positions.shared.x);
    expect(positions.p1.y).toBe(positions.shared.y);
  });

  test("a cycle is cut for placement and every node is still placed", () => {
    const positions = layout({
      nodes: nodes("a", "b", "c", "d"),
      edges: [edge("a", "b"), edge("b", "c"), edge("c", "a"), edge("d", "d")],
    });
    expect(Object.keys(positions).sort()).toEqual(["a", "b", "c", "d"]);
    expect(overlaps(positions)).toEqual([]);
  });

  test.each([
    ["a tail into a 2-cycle", [edge("a", "b"), edge("b", "c"), edge("c", "b")]],
    ["a plain 2-cycle", [edge("b", "c"), edge("c", "b")]],
    ["a tail into a 3-cycle, entered last", [edge("e", "a"), edge("a", "b"), edge("b", "c"), edge("c", "a")]],
  ])("%s: every node placed once, without overlap", (_, edges) => {
    const ids = [...new Set(edges.flatMap((e) => [e.sourceId, e.targetId]))];
    const positions = layout({ nodes: nodes(...ids), edges });
    expect(Object.keys(positions).sort()).toEqual([...ids].sort());
    expect(overlaps(positions)).toEqual([]);
  });

  test("band grids come in band order when equally tall, each in request order", () => {
    const zeta = Array.from({ length: 6 }, (_, i) => ({ id: `z${i}`, band: "zeta" }));
    const alpha = Array.from({ length: 6 }, (_, i) => ({ id: `a${i}`, band: "alpha" }));
    const positions = layout({ nodes: [...zeta, ...alpha], edges: [] });
    expect(overlaps(positions)).toEqual([]);
    // The alpha grid comes first, at the origin, in request order (row by row).
    expect(positions.a0).toEqual({ x: 0, y: 0 });
    expect(positions.a1.x).toBeGreaterThan(positions.a0.x);
    const a = extentOf(positions, (id) => id.startsWith("a"));
    const z = extentOf(positions, (id) => id.startsWith("z"));
    expect(z.left >= a.right || z.top >= a.bottom).toBe(true);
  });

  test("edges to unknown nodes are ignored", () => {
    const positions = layout({ nodes: nodes("a"), edges: [edge("a", "ghost"), edge("ghost", "a")] });
    expect(positions).toEqual({ a: { x: 0, y: 0 } });
  });

  test("a 20,000-long chain lays out without overflowing the stack", () => {
    const ids = Array.from({ length: 20_000 }, (_, i) => `c${i}`);
    const positions = layout({ nodes: nodes(...ids), edges: ids.slice(1).map((id, i) => edge(id, ids[i])) });
    expect(Object.keys(positions)).toHaveLength(20_000);
    expect(positions.c0.x).toBeGreaterThan(positions.c1.x);
  });

  test("the same request gives the same positions", () => {
    const request: CompactRequest = {
      nodes: [...nodes("r", "x", "y", "z"), { id: "l1", band: "b" }, { id: "l2", band: "a" }],
      edges: [edge("x", "r"), edge("y", "r"), edge("z", "x")],
    };
    expect(layout(request)).toEqual(layout(request));
    expect(JSON.stringify(layout(request))).toBe(JSON.stringify(layout(structuredClone(request))));
  });
});

function extentOf(positions: Record<string, { x: number; y: number }>, include: (id: string) => boolean) {
  const picked = Object.entries(positions).filter(([id]) => include(id));
  const left = Math.min(...picked.map(([, p]) => p.x));
  const top = Math.min(...picked.map(([, p]) => p.y));
  const right = Math.max(...picked.map(([, p]) => p.x)) + SIZES.nodeWidth;
  const bottom = Math.max(...picked.map(([, p]) => p.y)) + SIZES.nodeHeight;
  return { left, top, right, bottom };
}

describe("compactTreePositions with frames (2.86.0)", () => {
  test("a framed node keeps its frame's room around its subtree", () => {
    // Two parents of one leaf each, side by side; `a` framed (padding 16, header 20), `b` not.
    const framedSizes = { ...SIZES, framePadding: 16, frameHeader: 20 };
    const request: CompactRequest = {
      nodes: [{ id: "a", framed: true }, { id: "a1" }, { id: "b" }, { id: "b1" }],
      edges: [edge("a1", "a"), edge("b1", "b")],
    };
    const framed = compactTreePositions(request, framedSizes);
    const plain = compactTreePositions(request, SIZES);
    // Inside its frame the node still sits beside its leaf, top-aligned.
    expect(framed.a.x - framed.a1.x).toBe(plain.a.x - plain.a1.x);
    expect(framed.a.y).toBe(framed.a1.y);
    // The unframed tree is untouched relative to its own leaf.
    expect(framed.b.x - framed.b1.x).toBe(plain.b.x - plain.b1.x);
    expect(overlaps(framed)).toEqual([]);
    // The frame drawn around a's members (16 beside, 36 above, 16 below) clears b's subtree.
    const frame = {
      left: Math.min(framed.a.x, framed.a1.x) - 16,
      top: framed.a.y - 36,
      right: Math.max(framed.a.x, framed.a1.x) + SIZES.nodeWidth + 16,
      bottom: framed.a.y + SIZES.nodeHeight + 16,
    };
    for (const id of ["b", "b1"]) {
      const p = framed[id];
      const clear = p.x >= frame.right || p.x + SIZES.nodeWidth <= frame.left
        || p.y >= frame.bottom || p.y + SIZES.nodeHeight <= frame.top;
      expect(clear, id).toBe(true);
    }
    // And the frame starts inside the canvas: nothing is drawn above or left of the origin.
    expect(frame.left).toBeGreaterThanOrEqual(0);
    expect(frame.top).toBeGreaterThanOrEqual(0);
  });
});
