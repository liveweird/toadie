import { describe, expect, test } from "vitest";
import type { EntityGraphNode } from "../api/entities";
import type { FoldedGraph } from "./graphFold";
import type { HierarchyNode } from "./hierarchy";
import { hierarchyFrameLayout, hierarchyFrames, separateHierarchyFrameNodes } from "./entityHierarchyFrames";
import { GRAPH_NODE_HEIGHT, GRAPH_NODE_WIDTH, type LaidOutNode } from "./graphLayout";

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
    expect(layout.rootIds).toEqual(new Set(["domain"]));
  });

  test("a folded parent keeps its root identity but has no frame", () => {
    const layout = hierarchyFrameLayout(forest, folded(["domain", "solo"], ["domain"]));

    expect(layout.groups).toEqual([]);
    expect(layout.rootIds).toEqual(new Set(["domain"]));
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
