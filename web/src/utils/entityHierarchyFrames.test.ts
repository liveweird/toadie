import { describe, expect, test } from "vitest";
import type { EntityGraphNode } from "../api/entities";
import type { FoldedGraph } from "./graphFold";
import type { HierarchyNode } from "./hierarchy";
import {
  framedTreeLayoutRequest,
  hierarchyFrameLayout,
  hierarchyFrames,
  separateHierarchyFrameNodes,
} from "./entityHierarchyFrames";
import {
  GRAPH_NODE_HEIGHT,
  GRAPH_NODE_WIDTH,
  layoutOptions,
  layoutPositions,
  type ClusterFrame,
  type LaidOutNode,
} from "./graphLayout";

function node(id: string, title = id): EntityGraphNode {
  return {
    id,
    entityId: 1,
    identifier: id,
    title,
    blueprint: id,
    blueprintTitle: id,
    findings: 0,
  };
}

function tree(id: string, children: HierarchyNode<EntityGraphNode>[] = []): HierarchyNode<EntityGraphNode> {
  return { node: node(id, id.toUpperCase()), children };
}

function folded(ids: string[], collapsed: string[] = []): FoldedGraph<EntityGraphNode> {
  const collapsedSet = new Set(collapsed);
  return {
    nodes: ids.map((id) => node(id)),
    edges: [],
    info: new Map(ids.map((id) => [id, { collapsed: collapsedSet.has(id), descendants: 1 }])),
  };
}

function laid(id: string, x: number, y: number): LaidOutNode<EntityGraphNode> {
  return { id, type: "entity", position: { x, y }, data: { apiNode: node(id) } };
}

describe("hierarchyFrameLayout", () => {
  const forest = [tree("domain", [tree("system", [tree("service")]), tree("system-2", [tree("service-2")])]), tree("solo")];

  test("creates nested groups only for expanded visible parents", () => {
    const layout = hierarchyFrameLayout(forest, folded(["domain", "system", "service", "system-2", "service-2", "solo"]));

    expect(layout.groups).toEqual([
      { key: "domain", label: "DOMAIN", depth: 0, members: ["domain"] },
      { key: "system", label: "SYSTEM", depth: 1, parent: "domain", members: ["system", "service"] },
      { key: "system-2", label: "SYSTEM-2", depth: 1, parent: "domain", members: ["system-2", "service-2"] },
    ]);
  });

  test("a folded parent has no frame ownership", () => {
    const layout = hierarchyFrameLayout(forest, folded(["domain", "solo"], ["domain"]));

    expect(layout.groups).toEqual([]);
  });

  test("keeps every deep visual frame while bounding compound layout membership", () => {
    const deep = [
      tree("domain", [
        tree("system", [
          tree("service", [
            tree("component", [tree("resource")]),
          ]),
        ]),
      ]),
    ];
    const layout = hierarchyFrameLayout(deep, folded(["domain", "system", "service", "component", "resource"]));

    expect(layout.groups.map((group) => group.key)).toEqual(["domain", "system", "service", "component"]);
    expect(Object.fromEntries(layout.clusterByNode)).toEqual({
      domain: "domain",
      system: "system",
      service: "service",
      component: "service",
      resource: "service",
    });
  });
});

describe("hierarchyFrames", () => {
  test("sizes a parent outside nested child frame chrome and orders it behind the child", () => {
    const groups = [
      { key: "domain", label: "Domain", depth: 0, members: ["domain"] },
      { key: "system", label: "System", depth: 1, parent: "domain", members: ["system", "service"] },
    ];
    const frames = hierarchyFrames(
      [laid("domain", 400, 0), laid("system", 200, 120), laid("service", 0, 120)],
      groups,
    );

    expect(frames.map((frame) => frame.key)).toEqual(["domain", "system"]);
    const [domain, system] = frames;
    expect(domain.depth).toBe(0);
    expect(system.depth).toBe(1);
    expect(domain.x).toBeLessThan(system.x);
    expect(domain.y).toBeLessThan(system.y);
    expect(domain.x + domain.width).toBeGreaterThan(system.x + system.width);
    expect(domain.y + domain.height).toBeGreaterThan(system.y + system.height);
    expect(system.width).toBeGreaterThan(GRAPH_NODE_WIDTH * 2);
    expect(system.height).toBeGreaterThan(GRAPH_NODE_HEIGHT);
  });

  test("auto-separates deep sibling branches whose padded frames collide", () => {
    const groups = [
      { key: "domain", label: "Domain", depth: 0, members: ["domain"] },
      { key: "system", label: "System", depth: 1, parent: "domain", members: ["system"] },
      { key: "service", label: "Service", depth: 2, parent: "system", members: ["service"] },
      { key: "component-1", label: "Component 1", depth: 3, parent: "service", members: ["component-1", "resource-1"] },
      { key: "component-2", label: "Component 2", depth: 3, parent: "service", members: ["component-2", "resource-2"] },
    ];
    const nodes = [
      laid("domain", 800, 80),
      laid("system", 600, 80),
      laid("service", 400, 80),
      laid("component-1", 200, 32),
      laid("resource-1", 0, 32),
      laid("component-2", 200, 132),
      laid("resource-2", 0, 132),
    ];

    const separated = separateHierarchyFrameNodes(nodes, groups);
    const frames = hierarchyFrames(separated, groups);
    const first = frames.find((frame) => frame.key === "component-1");
    const second = frames.find((frame) => frame.key === "component-2");
    const service = frames.find((frame) => frame.key === "service");

    expect(first).toBeDefined();
    expect(second).toBeDefined();
    expect(service).toBeDefined();
    expect((first?.y ?? 0) + (first?.height ?? 0) + 8).toBeLessThanOrEqual(second?.y ?? 0);
    expect(service?.y).toBeLessThan(first?.y ?? 0);
    expect((service?.y ?? 0) + (service?.height ?? 0)).toBeGreaterThan(
      (second?.y ?? 0) + (second?.height ?? 0),
    );
  });
});

/** The laid-out nodes of [request]'s compact positions. */
function laidFrom(positions: Record<string, { x: number; y: number }>): LaidOutNode<EntityGraphNode>[] {
  return Object.entries(positions).map(([id, p]) => laid(id, p.x, p.y));
}

function overlap(a: ClusterFrame, b: ClusterFrame): boolean {
  return a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height;
}

function inside(inner: ClusterFrame, outer: ClusterFrame): boolean {
  return inner.x >= outer.x && inner.y >= outer.y
    && inner.x + inner.width <= outer.x + outer.width && inner.y + inner.height <= outer.y + outer.height;
}

/** Every frame inside its parent's, and no two frames that are not nested overlapping. */
function expectFramesNested(frames: ClusterFrame[], groups: readonly { key: string; parent?: string }[]) {
  const byKey = new Map(frames.map((frame) => [frame.key, frame]));
  const parentOf = new Map(groups.flatMap((group) => (group.parent ? [[group.key, group.parent] as const] : [])));
  const ancestors = (key: string) => {
    const found = new Set<string>();
    for (let at = parentOf.get(key); at !== undefined; at = parentOf.get(at)) found.add(at);
    return found;
  };
  for (const frame of frames) {
    const parent = parentOf.get(frame.key);
    if (parent) expect(inside(frame, byKey.get(parent) as ClusterFrame)).toBe(true);
  }
  for (let i = 0; i < frames.length; i += 1) {
    for (let j = i + 1; j < frames.length; j += 1) {
      const [a, b] = [frames[i], frames[j]];
      if (ancestors(a.key).has(b.key) || ancestors(b.key).has(a.key)) continue;
      expect(overlap(a, b), `${a.key} overlaps ${b.key}`).toBe(false);
    }
  }
}

describe("framedTreeLayoutRequest", () => {
  const forest = [tree("domain", [tree("system", [tree("service")]), tree("system-2", [tree("service-2")])]), tree("solo")];
  const ids = ["domain", "system", "service", "system-2", "service-2", "solo"];

  test("places every node under its frame and marks the framed entities", () => {
    const layout = hierarchyFrameLayout(forest, folded(ids));
    const request = framedTreeLayoutRequest(folded(ids).nodes, layout, { ranker: "tight-tree" });

    // Child -> parent, as the tree-only request always sent them: members under their frame's
    // entity, nested frames under their parent's; the loose `solo` has no edge.
    expect(request.edges).toEqual(expect.arrayContaining([
      { sourceId: "system", targetId: "domain" },
      { sourceId: "service", targetId: "system" },
      { sourceId: "system-2", targetId: "domain" },
      { sourceId: "service-2", targetId: "system-2" },
    ]));
    expect(request.edges).toHaveLength(4);
    expect(request.compact).toBe(true);
    expect(request.options).toEqual({ ranker: "tight-tree" });
    expect(new Set(request.nodes.map((n) => n.cluster)).size).toBe(1);
    expect(request.nodes.filter((n) => n.framed).map((n) => n.id)).toEqual(["domain", "system", "system-2"]);
    // Each node's blueprint is its loose grid (the fixture's blueprint is its id).
    expect(request.nodes.map((n) => n.band)).toEqual(ids);
  });

  test("a folded parent leaves its subtree unframed and loose", () => {
    const layout = hierarchyFrameLayout(forest, folded(["domain", "solo"], ["domain"]));
    const request = framedTreeLayoutRequest(folded(["domain", "solo"]).nodes, layout);
    expect(request.edges).toEqual([]);
    expect(request.nodes.some((n) => n.framed)).toBe(false);
  });

  test("the compact layout leaves the frames nested and apart, with nothing to separate", () => {
    const layout = hierarchyFrameLayout(forest, folded(ids));
    const nodes = laidFrom(layoutPositions(framedTreeLayoutRequest(folded(ids).nodes, layout)));
    const frames = hierarchyFrames(nodes, layout.groups);

    expect(frames).toHaveLength(3);
    expectFramesNested(frames, layout.groups);
    const separated = separateHierarchyFrameNodes(nodes, layout.groups);
    expect(separated.map((n) => n.position)).toEqual(nodes.map((n) => n.position));
  });

  test("each frame is exactly the room the layout reserved: 16 px beside, 36 above, 16 below", () => {
    const layout = hierarchyFrameLayout(forest, folded(ids));
    const positions = layoutPositions(framedTreeLayoutRequest(folded(ids).nodes, layout));
    const frames = new Map(hierarchyFrames(laidFrom(positions), layout.groups).map((f) => [f.key, f]));
    const domain = frames.get("domain") as ClusterFrame;
    const system = frames.get("system") as ClusterFrame;
    // A nested frame sits exactly one padding in from its parent's left and padding + header down.
    const nested = [system, frames.get("system-2") as ClusterFrame];
    expect(Math.min(...nested.map((f) => f.x)) - domain.x).toBe(16);
    expect(Math.min(...nested.map((f) => f.y)) - domain.y).toBe(36);
    // The frame's entity is its rightmost member, one padding inside the right edge, at the top.
    expect(domain.x + domain.width - (positions.domain.x + GRAPH_NODE_WIDTH)).toBe(16);
    expect(positions.domain.y - domain.y).toBe(36);
    // A frame of leaves: leaf, rank gap (90), its entity, padding on both sides.
    expect(system.width).toBe(GRAPH_NODE_WIDTH + 90 + GRAPH_NODE_WIDTH + 32);
    expect(system.height).toBe(36 + GRAPH_NODE_HEIGHT + 16);
    // And the outermost frames start at the canvas origin, where the layout put their boxes.
    expect(Math.min(...[...frames.values()].map((f) => f.x))).toBe(0);
    expect(Math.min(...[...frames.values()].map((f) => f.y))).toBe(0);
  });

  test("3,000 framed entities lay out nested, apart and near square", () => {
    // A domain -> system -> service -> leaf shape, the F13 Composition experiment in small.
    const leafCount = 2_000;
    const services = Array.from({ length: 160 }, (_, i) =>
      tree(`svc-${i}`, Array.from({ length: Math.floor(leafCount / 160) + (i % 3) }, (_, j) => tree(`leaf-${i}-${j}`))));
    const systems = Array.from({ length: 32 }, (_, i) => tree(`sys-${i}`, services.slice(i * 5, i * 5 + 5)));
    const domains = Array.from({ length: 8 }, (_, i) => tree(`dom-${i}`, systems.slice(i * 4, i * 4 + 4)));
    const loose = Array.from({ length: 600 }, (_, i) => tree(`loose-${i}`));
    const big = [...domains, ...loose];
    const all: string[] = [];
    const stack = [...big];
    while (stack.length > 0) {
      const item = stack.pop() as HierarchyNode<EntityGraphNode>;
      all.push(item.node.id);
      stack.push(...item.children);
    }
    expect(all.length).toBeGreaterThan(2_800);

    const layout = hierarchyFrameLayout(big, folded(all));
    expect(layout.groups).toHaveLength(8 + 32 + 160);
    const options = layoutOptions(all.length, true);
    const nodes = laidFrom(layoutPositions(framedTreeLayoutRequest(folded(all).nodes, layout, options)));
    expect(nodes).toHaveLength(all.length);
    const frames = hierarchyFrames(nodes, layout.groups);
    expectFramesNested(frames, layout.groups);

    // Bounded: the whole canvas, frames included, stays near square (F13 placed one root about
    // 167 million px from the origin before 2.86.0).
    const right = Math.max(...frames.map((f) => f.x + f.width), ...nodes.map((n) => n.position.x + GRAPH_NODE_WIDTH));
    const bottom = Math.max(...frames.map((f) => f.y + f.height), ...nodes.map((n) => n.position.y + GRAPH_NODE_HEIGHT));
    const left = Math.min(...frames.map((f) => f.x));
    const top = Math.min(...frames.map((f) => f.y));
    const ratio = (bottom - top) / (right - left);
    expect(ratio).toBeGreaterThan(0.2);
    expect(ratio).toBeLessThan(3);
  });
});
