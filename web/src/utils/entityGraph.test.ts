import { describe, expect, test } from "vitest";
import type { EntityGraph, EntityGraphEdge, EntityGraphNode } from "../api/entities";
import { blueprintResponse } from "../test/fixtures";
import { foldGraph } from "./graphFold";
import {
  buildEntityHierarchy,
  effectiveHierarchyId,
  entityGraphEdgeKey,
  filterEdgesByTierFocus,
  filterEntityGraph,
  hierarchyEdgeKeys,
  relationsOf,
  stampReviewStatus,
  toFoldable,
  toTreeLayoutRequest,
} from "./entityGraph";
import { layoutOptions, layoutPositions } from "./graphLayout";

let nextEntityId = 1;
function node(blueprint: string, identifier: string, title = identifier, findings = 0): EntityGraphNode {
  return {
    id: `${blueprint}|${identifier}`,
    entityId: nextEntityId++,
    blueprint,
    blueprintTitle: blueprint,
    identifier,
    title,
    findings,
  } as EntityGraphNode;
}

function edge(sourceId: string, targetId: string, relation: string, hierarchies: string[] = [], ownership = false): EntityGraphEdge {
  return { sourceId, targetId, relation, hierarchies, ownership };
}

describe("filterEntityGraph", () => {
  test("drops only the disabled relation's edges — nodes always stay", () => {
    const graph: EntityGraph = {
      nodes: [node("team", "a"), node("team", "b")],
      edges: [edge("team|a", "team|b", "peer"), edge("team|a", "team|b", "parent")],
    };
    const out = filterEntityGraph(graph, new Set(["peer"]));
    expect(out.nodes).toBe(graph.nodes);
    expect(out.edges).toEqual([edge("team|a", "team|b", "parent")]);
  });

  test("an empty disabled set keeps everything", () => {
    const graph: EntityGraph = {
      nodes: [node("team", "a")],
      edges: [edge("team|a", "team|a", "self")],
    };
    expect(filterEntityGraph(graph, new Set()).edges).toEqual(graph.edges);
  });
});

describe("filterEdgesByTierFocus", () => {
  const blueprints = [
    blueprintResponse({ identifier: "service", tiers: { relations: { system: 1, owner: 3 } } }),
    blueprintResponse({ identifier: "system", tiers: { relations: { domain: 2 } } }),
    blueprintResponse({ identifier: "bare" }),
  ];
  const nodes = [node("service", "a"), node("system", "s"), node("bare", "b")];
  const edges = [
    edge("service|a", "system|s", "system"),
    edge("service|a", "system|s", "owner"),
    edge("service|a", "system|s", "untiered"),
    edge("system|s", "service|a", "domain"),
    edge("bare|b", "service|a", "system"),
    edge("service|a", "system|s", "$team", [], true),
  ];
  const summary = (list: EntityGraphEdge[]) => list.map((e) => `${e.sourceId}:${e.relation}`);

  test("no focus returns every edge", () => {
    expect(filterEdgesByTierFocus(edges, nodes, blueprints, null)).toEqual(edges);
  });

  test("keeps edges whose relation tier on the SOURCE blueprint is within the focus; untiered ones drop", () => {
    expect(summary(filterEdgesByTierFocus(edges, nodes, blueprints, 1))).toEqual([
      "service|a:system",
      "service|a:$team",
    ]);
    expect(summary(filterEdgesByTierFocus(edges, nodes, blueprints, 2))).toEqual([
      "service|a:system",
      "system|s:domain",
      "service|a:$team",
    ]);
    expect(summary(filterEdgesByTierFocus(edges, nodes, blueprints, 3))).toEqual([
      "service|a:system",
      "service|a:owner",
      "system|s:domain",
      "service|a:$team",
    ]);
  });

  test("ownership edges are always kept, even when the source blueprint is unknown", () => {
    const ownership = edge("ghost|x", "team|t", "$team", [], true);
    expect(filterEdgesByTierFocus([ownership], nodes, blueprints, 1)).toEqual([ownership]);
  });

  test("an edge whose source node or blueprint is unknown is dropped under a focus", () => {
    expect(filterEdgesByTierFocus([edge("ghost|x", "service|a", "system")], nodes, blueprints, 4)).toEqual([]);
  });
});

describe("relationsOf", () => {
  test("distinct relation identifiers, sorted", () => {
    const graph: EntityGraph = {
      nodes: [],
      edges: [edge("a", "b", "owns"), edge("b", "c", "parent"), edge("a", "c", "owns")],
    };
    expect(relationsOf(graph)).toEqual(["owns", "parent"]);
  });

  test("no edges means no chips", () => {
    expect(relationsOf({ nodes: [], edges: [] })).toEqual([]);
  });
});

describe("hierarchyEdgeKeys", () => {
  test("selects the concrete hierarchy edge, not an ordinary same-named relation from another blueprint", () => {
    const compositionParent = edge("component|checkout", "system|commerce", "parent", ["composition"]);
    const ordinaryParent = edge("cost-center|payments", "cost-center|finance", "parent");
    const ownershipParent = edge("component|checkout", "team|platform", "parent", ["composition"], true);
    const graph: EntityGraph = {
      nodes: [],
      edges: [compositionParent, ordinaryParent, ownershipParent],
    };

    const selected = hierarchyEdgeKeys(graph, "composition");

    expect(selected).toEqual(new Set([entityGraphEdgeKey(compositionParent)]));
    expect(selected.has(entityGraphEdgeKey(ordinaryParent))).toBe(false);
    expect(selected.has(entityGraphEdgeKey(ownershipParent))).toBe(false);
  });

  test("the identity cannot collide when delimiters occur inside entity or relation ids", () => {
    expect(entityGraphEdgeKey({ sourceId: "a", targetId: "b|c", relation: "d" })).not.toBe(
      entityGraphEdgeKey({ sourceId: "a|b", targetId: "c", relation: "d" }),
    );
  });
});

describe("toFoldable", () => {
  test("maps relation onto field, keeping nodes untouched", () => {
    const graph: EntityGraph = {
      nodes: [node("team", "a")],
      edges: [edge("team|a", "team|b", "parent", ["composition"])],
    };
    const out = toFoldable(graph);
    expect(out.nodes).toBe(graph.nodes);
    expect(out.edges).toEqual([{ sourceId: "team|a", targetId: "team|b", field: "parent" }]);
  });
});

describe.each(["composition", "cost-center"])("buildEntityHierarchy (hierarchy=%s)", (hierarchyId) => {
  test("a hierarchy edge places the child under its target; a non-hierarchy edge is ignored", () => {
    const parent = node("service", "checkout");
    const child = node("workload", "checkout-api");
    const graph: EntityGraph = {
      nodes: [parent, child],
      edges: [
        edge(child.id, parent.id, "service", [hierarchyId]),
        edge(child.id, parent.id, "peer", []),
      ],
    };
    const roots = buildEntityHierarchy(graph, hierarchyId);
    expect(roots.map((r) => r.node.id)).toEqual([parent.id]);
    expect(roots[0].children.map((c) => c.node.id)).toEqual([child.id]);
  });

  test("no shown hierarchy edge means every node is a root, sorted blueprint then title then id", () => {
    const a = node("b-kind", "z");
    const b = node("a-kind", "z");
    const c = node("a-kind", "a");
    const graph: EntityGraph = { nodes: [a, b, c], edges: [] };
    expect(buildEntityHierarchy(graph, hierarchyId).map((r) => r.node.id)).toEqual([c.id, b.id, a.id]);
  });

  test("a self hierarchy edge is ignored — the node still roots", () => {
    const self = node("team", "solo");
    const graph: EntityGraph = { nodes: [self], edges: [edge(self.id, self.id, "parent", [hierarchyId])] };
    const roots = buildEntityHierarchy(graph, hierarchyId);
    expect(roots).toHaveLength(1);
    expect(roots[0].children).toHaveLength(0);
  });

  test("only the FIRST shown hierarchy edge in payload order wins (a stale multi-value relation)", () => {
    const child = node("workload", "svc");
    const first = node("service", "first");
    const second = node("service", "second");
    const graph: EntityGraph = {
      nodes: [child, first, second],
      edges: [
        edge(child.id, first.id, "service", [hierarchyId]),
        edge(child.id, second.id, "service", [hierarchyId]),
      ],
    };
    const roots = buildEntityHierarchy(graph, hierarchyId);
    const firstRoot = roots.find((r) => r.node.id === first.id)!;
    expect(firstRoot.children.map((c) => c.node.id)).toEqual([child.id]);
    const secondRoot = roots.find((r) => r.node.id === second.id)!;
    expect(secondRoot.children).toHaveLength(0);
  });

  test("a hierarchy edge targeting a node not in the graph is dropped — the source still roots", () => {
    const child = node("workload", "svc");
    const graph: EntityGraph = {
      nodes: [child],
      edges: [edge(child.id, "service|gone", "service", [hierarchyId])],
    };
    expect(buildEntityHierarchy(graph, hierarchyId).map((r) => r.node.id)).toEqual([child.id]);
  });

  test("an ownership edge is never a parent link, even if it carries a hierarchy id", () => {
    const child = node("workload", "svc");
    const team = node("team", "platform");
    const graph: EntityGraph = {
      nodes: [child, team],
      // The server never actually sends a hierarchy id on an ownership edge, but ownership
      // must never nest even in that case.
      edges: [edge(child.id, team.id, "$team", [hierarchyId], true)],
    };
    const roots = buildEntityHierarchy(graph, hierarchyId);
    expect(roots.map((r) => r.node.id).sort()).toEqual([child.id, team.id].sort());
    expect(roots.flatMap((r) => r.children)).toHaveLength(0);
  });

  test("a cycle breaks by promoting the sorted-first island node to a root", () => {
    const a = node("team", "a");
    const b = node("team", "b");
    const graph: EntityGraph = {
      nodes: [a, b],
      edges: [edge(a.id, b.id, "parent", [hierarchyId]), edge(b.id, a.id, "parent", [hierarchyId])],
    };
    const roots = buildEntityHierarchy(graph, hierarchyId);
    // Every node renders exactly once; the sorted-first (a) is promoted to root.
    expect(roots.map((r) => r.node.id)).toEqual([a.id]);
    expect(roots[0].children.map((c) => c.node.id)).toEqual([b.id]);
  });
});

describe("buildEntityHierarchy depth", () => {
  test("builds a deep legal hierarchy without exhausting the call stack", () => {
    const nodes = Array.from({ length: 10_000 }, (_, index) => node("service", `service-${index}`));
    const edges = nodes.slice(1).map((child, index) => edge(child.id, nodes[index].id, "parent", ["composition"]));

    const roots = buildEntityHierarchy({ nodes, edges }, "composition");

    expect(roots).toHaveLength(1);
    let current = roots[0];
    let depth = 1;
    while (current.children.length > 0) {
      expect(current.children).toHaveLength(1);
      current = current.children[0];
      depth += 1;
    }
    expect(depth).toBe(nodes.length);
  });
});

describe("buildEntityHierarchy — multi-hierarchy edges", () => {
  test("an edge listing two hierarchy ids is a parent link in BOTH", () => {
    const parent = node("service", "checkout");
    const child = node("workload", "checkout-api");
    const graph: EntityGraph = {
      nodes: [parent, child],
      edges: [edge(child.id, parent.id, "service", ["composition", "cost-center"])],
    };
    for (const hierarchyId of ["composition", "cost-center"]) {
      const roots = buildEntityHierarchy(graph, hierarchyId);
      expect(roots.map((r) => r.node.id)).toEqual([parent.id]);
      expect(roots[0].children.map((c) => c.node.id)).toEqual([child.id]);
    }
  });

  test("a hierarchy id no edge carries yields all roots", () => {
    const parent = node("service", "checkout");
    const child = node("workload", "checkout-api");
    const graph: EntityGraph = {
      nodes: [parent, child],
      edges: [edge(child.id, parent.id, "service", ["composition"])],
    };
    const roots = buildEntityHierarchy(graph, "unknown-hierarchy");
    expect(roots.map((r) => r.node.id).sort()).toEqual([child.id, parent.id].sort());
    expect(roots.flatMap((r) => r.children)).toHaveLength(0);
  });
});

describe("effectiveHierarchyId", () => {
  test("keeps the stored id when it is still a dictionary value", () => {
    expect(effectiveHierarchyId("cost-center", ["composition", "cost-center"])).toBe("cost-center");
  });

  test("falls back to the first dictionary value when the stored id is stale", () => {
    expect(effectiveHierarchyId("gone", ["composition", "cost-center"])).toBe("composition");
  });

  test("falls back to the first dictionary value when nothing was stored yet", () => {
    expect(effectiveHierarchyId("", ["composition", "cost-center"])).toBe("composition");
  });

  test("an empty dictionary resolves to the empty string", () => {
    expect(effectiveHierarchyId("composition", [])).toBe("");
  });
});

describe("ownership edges fold like other relations", () => {
  test("collapsing a hidden owner's ancestor redraws its $team edge from the collapsed node", () => {
    const parent = node("service", "checkout");
    const child = node("workload", "checkout-api");
    const team = node("team", "platform");
    const graph: EntityGraph = {
      nodes: [parent, child, team],
      edges: [
        edge(child.id, parent.id, "service", ["composition"]),
        edge(child.id, team.id, "$team", [], true),
      ],
    };
    const forest = buildEntityHierarchy(graph, "composition");
    const folded = foldGraph(toFoldable(graph), forest, new Set([parent.id]));
    // child is hidden under the collapsed parent; its ownership edge stands in as one FROM
    // the parent — never dropped just because it carries `ownership` rather than a plain
    // declared relation.
    expect(folded.edges).toContainEqual({
      sourceId: parent.id,
      targetId: team.id,
      field: "$team",
      relations: 1,
      folded: 1,
    });
  });
});

describe("toTreeLayoutRequest", () => {
  const team = node("team", "t");
  const a = node("service", "a");
  const b = node("service", "b");
  const graph: EntityGraph = {
    nodes: [team, a, b],
    edges: [
      edge(a.id, team.id, "team", ["composition"]),
      edge(b.id, a.id, "parent", ["composition"]),
      edge(a.id, b.id, "peer"),
      edge(a.id, team.id, "$team", [], true),
    ],
  };

  test("keeps the nodes in ONE cluster and only the selected hierarchy's child-to-parent edges", () => {
    const request = toTreeLayoutRequest(toFoldable(graph), hierarchyEdgeKeys(graph, "composition"), { ranker: "tight-tree" });
    expect(new Set(request.nodes.map((n) => n.cluster)).size).toBe(1);
    expect(request.nodes.map((n) => n.id)).toEqual([team.id, a.id, b.id]);
    // Drawn orientation: the child is the source, the parent the target.
    expect(request.edges).toEqual([
      { sourceId: a.id, targetId: team.id },
      { sourceId: b.id, targetId: a.id },
    ]);
    expect(request.options).toEqual({ ranker: "tight-tree" });
    // The compact placement (2.84.0), with each node's blueprint as its grid.
    expect(request.compact).toBe(true);
    expect(request.nodes.map((n) => n.band)).toEqual(["team", "service", "service"]);
  });

  test("another hierarchy, or none, leaves no layout edge at all", () => {
    expect(toTreeLayoutRequest(toFoldable(graph), hierarchyEdgeKeys(graph, "cost-center")).edges).toEqual([]);
    expect(toTreeLayoutRequest(toFoldable(graph), hierarchyEdgeKeys(graph, "")).edges).toEqual([]);
  });

  test("a 3,000-node tree with $team and relation edges lays out as the tree", () => {
    const root = node("team", "root");
    const kids = Array.from({ length: 2999 }, (_, i) => node(i % 2 === 0 ? "service" : "user", `k${i}`));
    const big: EntityGraph = {
      nodes: [root, ...kids],
      edges: kids.flatMap((k, i) => [
        edge(k.id, i < 50 ? root.id : kids[Math.floor(i / 3)].id, "parent", ["composition"]),
        edge(k.id, root.id, "$team", [], true),
        edge(k.id, kids[(i * 7) % kids.length].id, "peer"),
      ]),
    };
    // The options EntityGraph.tsx sends on this path: the tree-only request is used only by Show
    // everything above the gate, where layoutOptions drops the crossing-order heuristic.
    const options = layoutOptions(big.nodes.length, true);
    expect(options.disableOptimalOrderHeuristic).toBe(true);
    const positions = layoutPositions(toTreeLayoutRequest(toFoldable(big), hierarchyEdgeKeys(big, "composition"), options));
    expect(Object.keys(positions)).toHaveLength(3000);
    // Compact, not the pre-2.84.0 column: near square.
    const xs = Object.values(positions).map((p) => p.x);
    const ys = Object.values(positions).map((p) => p.y);
    const ratio = (Math.max(...ys) - Math.min(...ys) + 64) / (Math.max(...xs) - Math.min(...xs) + 200);
    expect(ratio).toBeGreaterThan(0.2);
    expect(ratio).toBeLessThan(3);
  });
});


describe("stampReviewStatus", () => {
  type StubNode = { id: string; type: string; data: { apiNode: { entityId: number }; review?: unknown } };
  const entity = (id: string, entityId: number, review?: unknown): StubNode => ({
    id,
    type: "entity",
    data: { apiNode: { entityId }, ...(review === undefined ? {} : { review }) },
  });
  const statuses: Record<number, string> = { 1: "OVERDUE", 2: "DUE" };
  const statusOf = (id: number) => statuses[id];

  test("stamps each entity node by its own entity id and leaves a current one unstamped", () => {
    const stamped = stampReviewStatus([entity("a", 1), entity("b", 2), entity("c", 3)], statusOf);
    expect(stamped.map((n) => n.data.review)).toEqual(["OVERDUE", "DUE", undefined]);
  });

  test("a synthetic group node is no entity and is never stamped, even under entity id 0", () => {
    const group: StubNode = { id: "group:x", type: "entityGroup", data: { apiNode: { entityId: 1 } } };
    const stamped = stampReviewStatus([group], statusOf);
    expect(stamped[0]).toBe(group);
    expect(stamped[0].data.review).toBeUndefined();
  });

  test("returns the SAME array and node objects when nothing differs, and renews only the nodes that moved", () => {
    const nodes = [entity("a", 1, "OVERDUE"), entity("b", 2, "DUE"), entity("c", 3)];
    expect(stampReviewStatus(nodes, statusOf)).toBe(nodes);

    const moved = stampReviewStatus(nodes, (id) => (id === 2 ? undefined : statusOf(id)));
    expect(moved).not.toBe(nodes);
    expect(moved[0]).toBe(nodes[0]);
    expect(moved[2]).toBe(nodes[2]);
    expect(moved[1].data.review).toBeUndefined();
    // The rest of the node (its position and the like) is carried over untouched.
    expect(moved[1].id).toBe("b");
  });
});
