import dagre from "@dagrejs/dagre";
import { afterEach, describe, expect, test, vi } from "vitest";
import type { CatalogGraph } from "../api/catalogFiles";
import layoutCrashGraph from "../test/layoutCrashGraph.json";
import {
  applyManualPositions,
  clusterFrames,
  edgeLabel,
  filterGraph,
  FOLDED_EDGE_STYLE,
  framesInView,
  GRAPH_NODE_HEIGHT,
  GRAPH_NODE_WIDTH,
  isVirtualized,
  LARGE_GRAPH_NODES,
  layoutGraph,
  layoutOptions,
  layoutPositions,
  materializeLayout,
  namespaceFrames,
  toContainmentTreeLayoutRequest,
  toLayoutRequest,
  RELATION_FAMILIES,
  type ClusterAccessor,
  type GraphPositions,
  type LayoutRequest,
} from "./graphLayout";

const GRAPH: CatalogGraph = {
  nodes: [
    { id: "component:default/a", kind: "component", namespace: "default", name: "a", title: null, fileId: 1, status: "STORED" },
    { id: "component:default/b", kind: "component", namespace: "default", name: "b", title: "B", fileId: 2, status: "STORED" },
    { id: "component:default/ghost", kind: "component", namespace: "default", name: "ghost", title: null, fileId: null, status: "MISSING" },
    { id: "group:default/team-x", kind: "group", namespace: "default", name: "team-x", title: null, fileId: null, status: "MISSING" },
  ],
  edges: [
    { sourceId: "component:default/a", targetId: "component:default/b", field: "spec.dependsOn" },
    { sourceId: "component:default/a", targetId: "component:default/ghost", field: "spec.subcomponentOf" },
    { sourceId: "component:default/a", targetId: "group:default/team-x", field: "spec.owner" },
  ],
};

describe("filterGraph", () => {
  test("keeps everything when all families are enabled", () => {
    const filtered = filterGraph(GRAPH, RELATION_FAMILIES);
    expect(filtered.nodes).toHaveLength(4);
    expect(filtered.edges).toHaveLength(3);
  });

  test("drops disabled families' edges and prunes orphaned virtual nodes", () => {
    const filtered = filterGraph(GRAPH, ["dependsOn"]);
    expect(filtered.edges).toEqual([GRAPH.edges[0]]);
    // ghost and team-x (both MISSING) lost their only edge → pruned; stored nodes stay.
    expect(filtered.nodes.map((n) => n.name)).toEqual(["a", "b"]);
  });

  test("the new families map their fields: domain and membership", () => {
    const graph = {
      nodes: [
        { id: "system:default/pay", kind: "system", namespace: "default", name: "pay", title: null, fileId: 1, status: "STORED" },
        { id: "domain:default/commerce", kind: "domain", namespace: "default", name: "commerce", title: null, fileId: null, status: "MISSING" },
        { id: "group:default/team", kind: "group", namespace: "default", name: "team", title: null, fileId: 2, status: "STORED" },
        { id: "user:default/jdoe", kind: "user", namespace: "default", name: "jdoe", title: null, fileId: null, status: "MISSING" },
      ],
      edges: [
        { sourceId: "system:default/pay", targetId: "domain:default/commerce", field: "spec.domain" },
        { sourceId: "group:default/team", targetId: "user:default/jdoe", field: "spec.members" },
      ],
    } as CatalogGraph;
    const domainOnly = filterGraph(graph, ["domain"]);
    expect(domainOnly.edges).toHaveLength(1);
    expect(domainOnly.nodes.map((n) => n.name)).toEqual(["pay", "commerce", "team"]);
    const membershipOnly = filterGraph(graph, ["membership"]);
    expect(membershipOnly.edges[0].field).toBe("spec.members");
    expect(membershipOnly.nodes.map((n) => n.name)).toEqual(["pay", "team", "jdoe"]);
  });

  test("stored nodes survive even with every family disabled", () => {
    // The server already sent exactly the entities the filters select, so a relation chip
    // must never remove one — it governs relations, not which entities are shown.
    const filtered = filterGraph(GRAPH, []);
    expect(filtered.edges).toHaveLength(0);
    expect(filtered.nodes.map((n) => n.status)).toEqual(["STORED", "STORED"]);
  });
});

describe("layoutGraph", () => {
  test("produces positioned React Flow nodes and labeled edges", () => {
    const { nodes, edges } = layoutGraph(GRAPH);
    expect(nodes).toHaveLength(4);
    expect(nodes.every((n) => n.type === "catalog")).toBe(true);
    expect(nodes.every((n) => Number.isFinite(n.position.x) && Number.isFinite(n.position.y))).toBe(true);
    // The layout separates nodes — no two share a position.
    const positions = new Set(nodes.map((n) => `${n.position.x},${n.position.y}`));
    expect(positions.size).toBe(nodes.length);
    // Left-to-right: a source sits left of its target.
    const byId = new Map(nodes.map((n) => [n.id, n]));
    expect(byId.get("component:default/a")!.position.x).toBeLessThan(
      byId.get("component:default/b")!.position.x,
    );

    expect(edges).toHaveLength(3);
    expect(edges[0]).toMatchObject({
      source: "component:default/a",
      target: "component:default/b",
      label: "dependsOn",
    });
    // Edge ids are unique even for parallel edges over different fields.
    expect(new Set(edges.map((e) => e.id)).size).toBe(3);
    // `field` also rides `data` — a caller must never parse it back out of the composite id
    // (blueprint identifiers may contain `:`).
    expect(edges[0].data).toEqual({ field: "spec.dependsOn" });
  });

  test("carries the API node through as data for the custom node", () => {
    const { nodes } = layoutGraph(GRAPH);
    expect(nodes.find((n) => n.id === "component:default/ghost")!.data.apiNode.status).toBe("MISSING");
  });
});

describe("applyManualPositions", () => {
  test("overrides stored ids, keeps dagre spots for the rest, ignores unknown ids", () => {
    const { nodes } = layoutGraph(GRAPH);
    const dagreB = nodes.find((n) => n.id === "component:default/b")!.position;
    const overlaid = applyManualPositions(nodes, {
      "component:default/a": { x: 42, y: -7 },
      // An id not in the graph (renamed/filtered entity) is simply not consulted.
      "component:default/gone": { x: 1, y: 1 },
    });
    expect(overlaid).toHaveLength(nodes.length);
    expect(overlaid.find((n) => n.id === "component:default/a")!.position).toEqual({ x: 42, y: -7 });
    expect(overlaid.find((n) => n.id === "component:default/b")!.position).toEqual(dagreB);
  });

  test("an empty map returns every node at its dagre position", () => {
    const { nodes } = layoutGraph(GRAPH);
    expect(applyManualPositions(nodes, {}).map((n) => n.position)).toEqual(nodes.map((n) => n.position));
  });
});

describe("namespaceFrames", () => {
  const laidOut = (
    id: string,
    namespace: string,
    x: number,
    y: number,
    status: "STORED" | "MISSING" = "STORED",
  ) => ({
    id,
    type: "catalog" as const,
    position: { x, y },
    data: {
      apiNode: {
        id,
        kind: "component",
        namespace,
        name: id,
        title: null,
        fileId: status === "STORED" ? 1 : null,
        status,
      },
    },
  });

  test("a single namespace gets no frame — a box round everything states nothing", () => {
    expect(namespaceFrames([laidOut("a", "default", 0, 0), laidOut("b", "default", 300, 0)])).toEqual([]);
  });

  test("one frame per namespace, each enclosing its members with padding", () => {
    const frames = namespaceFrames([
      laidOut("a", "default", 0, 0),
      laidOut("b", "default", 300, 200),
      laidOut("x", "external", 900, 0),
    ]);
    expect(frames.map((f) => f.namespace)).toEqual(["default", "external"]);

    const [def, ext] = frames;
    // The box contains both `default` members and neither of them touches its edge.
    expect(def.x).toBeLessThan(0);
    expect(def.y).toBeLessThan(0);
    expect(def.x + def.width).toBeGreaterThan(300 + GRAPH_NODE_WIDTH);
    expect(def.y + def.height).toBeGreaterThan(200 + GRAPH_NODE_HEIGHT);
    // A one-member namespace still gets a real box.
    expect(ext.width).toBeGreaterThan(GRAPH_NODE_WIDTH);
    expect(ext.height).toBeGreaterThan(GRAPH_NODE_HEIGHT);
  });

  test("virtual nodes are framed by namespace like any other", () => {
    const ghost = laidOut("ghost", "external", 900, 0, "MISSING");
    const frames = namespaceFrames([laidOut("a", "default", 0, 0), ghost]);
    expect(frames.map((f) => f.namespace)).toEqual(["default", "external"]);
  });

  test("a member dragged away stretches its frame to keep containing it", () => {
    const tight = namespaceFrames([laidOut("a", "default", 0, 0), laidOut("x", "external", 900, 0)]);
    const dragged = namespaceFrames([laidOut("a", "default", 0, 0), laidOut("x", "external", 900, 4000)]);
    // `external`'s single member moved far down — the box follows it, it does not clip.
    const before = tight.find((f) => f.namespace === "external")!;
    const after = dragged.find((f) => f.namespace === "external")!;
    expect(after.y).toBeGreaterThan(before.y);
    expect(after.height).toBe(before.height);
  });
});

describe("layoutGraph namespace clustering", () => {
  const twoNamespaces: CatalogGraph = {
    nodes: [
      ...GRAPH.nodes,
      { id: "system:external/acq", kind: "system", namespace: "external", name: "acq", title: null, fileId: 9, status: "STORED" },
      { id: "api:external/acq-rest", kind: "api", namespace: "external", name: "acq-rest", title: null, fileId: 10, status: "STORED" },
    ],
    edges: [
      ...GRAPH.edges,
      { sourceId: "api:external/acq-rest", targetId: "system:external/acq", field: "spec.system" },
      { sourceId: "component:default/a", targetId: "api:external/acq-rest", field: "spec.consumesApis" },
    ],
  };

  test("nodes of one namespace are clumped, so the frames do not overlap", () => {
    const { nodes } = layoutGraph(twoNamespaces);
    const frames = namespaceFrames(nodes);
    expect(frames).toHaveLength(2);
    const [a, b] = frames;
    // Separated on at least one axis — that is what makes a frame readable.
    const apart = a.x + a.width <= b.x || b.x + b.width <= a.x || a.y + a.height <= b.y || b.y + b.height <= a.y;
    expect(apart).toBe(true);
  });

  test("a single-namespace graph is laid out exactly as before — no clustering cost", () => {
    const { nodes } = layoutGraph(GRAPH);
    expect(nodes).toHaveLength(4);
    expect(namespaceFrames(nodes)).toEqual([]);
  });
});

describe("layoutGraph folded edges", () => {
  const folded = {
    nodes: GRAPH.nodes.slice(0, 2),
    edges: [
      { sourceId: "component:default/a", targetId: "component:default/b", field: "spec.dependsOn", relations: 3, folded: 3 },
      { sourceId: "component:default/b", targetId: "component:default/a", field: "spec.owner", relations: 2, folded: 1 },
      { sourceId: "component:default/a", targetId: "component:default/b", field: "spec.system", relations: 1, folded: 0 },
    ],
  };

  test("a plain edge keeps its field label; a merged one counts its relations", () => {
    expect(edgeLabel({ sourceId: "x", targetId: "y", field: "spec.dependsOn" })).toBe("dependsOn");
    expect(edgeLabel(folded.edges[0])).toBe("dependsOn ×3");
    expect(edgeLabel(folded.edges[2])).toBe("system");
  });

  test("an edge standing in for ANY hidden relation draws dashed; a direct one does not", () => {
    const { edges } = layoutGraph(folded);
    expect(edges.map((e) => e.label)).toEqual(["dependsOn ×3", "owner ×2", "system"]);
    expect(edges[0].style).toEqual(FOLDED_EDGE_STYLE);
    // Two relations, one of them folded: the edge is partly a stand-in, so it reads dashed.
    expect(edges[1].style).toEqual(FOLDED_EDGE_STYLE);
    expect(edges[2].style).toBeUndefined();
    // Ids stay the fold's own merge key, so React Flow sees one edge per merged pair+field.
    expect(edges[0].id).toBe("component:default/a->component:default/b:spec.dependsOn");
  });
});

// The Entity graph page's clustering key (blueprint, not namespace) — a minimal stand-in
// payload proving [layoutGraph]/[clusterFrames] generalize over ANY `ClusterAccessor<N>`,
// not just [NAMESPACE_CLUSTER].
interface FakeNode {
  id: string;
  group: string;
}
const CUSTOM_CLUSTER: ClusterAccessor<FakeNode> = { keyOf: (n) => n.group, nodeType: "fake" };

describe("layoutGraph with a custom cluster accessor", () => {
  test("two cluster keys compound-layout the nodes, clumped apart per key", () => {
    const graph = {
      nodes: [
        { id: "a", group: "alpha" },
        { id: "b", group: "alpha" },
        { id: "x", group: "beta" },
      ],
      edges: [],
    };
    const { nodes } = layoutGraph(graph, CUSTOM_CLUSTER);
    expect(nodes.every((n) => n.type === "fake")).toBe(true);
    const frames = clusterFrames(nodes, CUSTOM_CLUSTER.keyOf);
    expect(frames.map((f) => f.key)).toEqual(["alpha", "beta"]);
    const [alpha, beta] = frames;
    const apart =
      alpha.x + alpha.width <= beta.x ||
      beta.x + beta.width <= alpha.x ||
      alpha.y + alpha.height <= beta.y ||
      beta.y + beta.height <= alpha.y;
    expect(apart).toBe(true);
  });

  test("a single cluster key never clusters — no frame is drawn", () => {
    const graph = {
      nodes: [
        { id: "a", group: "only" },
        { id: "b", group: "only" },
      ],
      edges: [],
    };
    const { nodes } = layoutGraph(graph, CUSTOM_CLUSTER);
    expect(clusterFrames(nodes, CUSTOM_CLUSTER.keyOf)).toEqual([]);
  });

  test("dagre's internal grouping nodes never leak into the output", () => {
    const graph = {
      nodes: [
        { id: "a", group: "alpha" },
        { id: "b", group: "alpha" },
        { id: "x", group: "beta" },
      ],
      edges: [],
    };
    const { nodes } = layoutGraph(graph, CUSTOM_CLUSTER);
    // Exactly the three real nodes come back — dagre's allocated grouping nodes are an internal
    // layout detail, never returned as if they were graph entities.
    expect(nodes.map((n) => n.id)).toEqual(["a", "b", "x"]);
  });
});

describe("clusterFrames with a custom keyOf", () => {
  const laidOutFake = (id: string, group: string, x: number, y: number) => ({
    id,
    type: "fake" as const,
    position: { x, y },
    data: { apiNode: { id, group } },
  });

  test("labels each frame by the accessor's own key (not a hardcoded 'namespace' field)", () => {
    const frames = clusterFrames(
      [laidOutFake("a", "alpha", 0, 0), laidOutFake("b", "beta", 900, 0)],
      (n: FakeNode) => n.group,
    );
    expect(frames.map((f) => ({ key: f.key, label: f.label }))).toEqual([
      { key: "alpha", label: "alpha" },
      { key: "beta", label: "beta" },
    ]);
  });

  test("fewer than two keys draws no frame", () => {
    const frames = clusterFrames(
      [laidOutFake("a", "alpha", 0, 0), laidOutFake("b", "alpha", 300, 0)],
      (n: FakeNode) => n.group,
    );
    expect(frames).toEqual([]);
  });

  test("an opted-in single group is framed while ungrouped nodes stay outside it", () => {
    const frames = clusterFrames(
      [laidOutFake("a", "tree", 0, 0), laidOutFake("b", "tree", 300, 0), laidOutFake("solo", "none", 900, 0)],
      (node: FakeNode) => node.group === "none" ? undefined : node.group,
      { includeSingle: true },
    );
    expect(frames.map((frame) => frame.key)).toEqual(["tree"]);
    expect(frames[0].x + frames[0].width).toBeLessThan(900);
  });
});

describe("layoutPositions with optional clusters", () => {
  test("compound-layouts one real group beside an ungrouped node", () => {
    const positions = layoutPositions({
      nodes: [{ id: "root", cluster: "root" }, { id: "child", cluster: "root" }, { id: "solo" }],
      edges: [{ sourceId: "child", targetId: "root" }],
    });
    expect(Object.keys(positions).sort()).toEqual(["child", "root", "solo"]);
    expect(Object.values(positions).every((position) => Number.isFinite(position.x) && Number.isFinite(position.y))).toBe(true);
  });

  test("allocates dagre's internal group ids without colliding with real entity ids", () => {
    const positions = layoutPositions({
      nodes: [
        { id: "system|commerce", cluster: "system|commerce" },
        { id: "service|checkout", cluster: "system|commerce" },
        // This was the old synthetic id for the hierarchy-root key above, but is also a valid
        // entity id (blueprint `cluster:system`, identifier `commerce`).
        { id: "cluster:system|commerce" },
        // Also occupy the allocator's preferred generated id: it must probe to the next free id.
        { id: "__toadie_layout_cluster_0" },
      ],
      edges: [{ sourceId: "service|checkout", targetId: "system|commerce" }],
    });
    expect(Object.keys(positions).sort()).toEqual([
      "__toadie_layout_cluster_0",
      "cluster:system|commerce",
      "service|checkout",
      "system|commerce",
    ]);
    expect(Object.values(positions).every((position) => Number.isFinite(position.x) && Number.isFinite(position.y))).toBe(true);
    const boxesAreApart = (leftId: string, rightId: string) => {
      const left = positions[leftId];
      const right = positions[rightId];
      return (
        left.x + GRAPH_NODE_WIDTH <= right.x ||
        right.x + GRAPH_NODE_WIDTH <= left.x ||
        left.y + GRAPH_NODE_HEIGHT <= right.y ||
        right.y + GRAPH_NODE_HEIGHT <= left.y
      );
    };
    for (const realUngrouped of ["cluster:system|commerce", "__toadie_layout_cluster_0"]) {
      expect(boxesAreApart(realUngrouped, "system|commerce")).toBe(true);
      expect(boxesAreApart(realUngrouped, "service|checkout")).toBe(true);
    }
  });
});

describe("layoutPositions / materializeLayout split", () => {
  const graph = {
    nodes: [
      { id: "a", group: "alpha" },
      { id: "b", group: "alpha" },
      { id: "x", group: "beta" },
    ],
    edges: [
      { sourceId: "a", targetId: "b", field: "next" },
      { sourceId: "b", targetId: "x", field: "next" },
    ],
  };

  test("layoutPositions on a two-cluster input gives finite, distinct positions for every node", () => {
    const positions = layoutPositions(toLayoutRequest(graph, CUSTOM_CLUSTER));
    expect(Object.keys(positions).sort()).toEqual(["a", "b", "x"]);
    for (const p of Object.values(positions)) {
      expect(Number.isFinite(p.x)).toBe(true);
      expect(Number.isFinite(p.y)).toBe(true);
    }
    const spots = new Set(Object.values(positions).map((p) => `${p.x}|${p.y}`));
    expect(spots.size).toBe(3);
  });

  test("the request carries only ids and cluster keys, so it survives structured clone", () => {
    const request = toLayoutRequest(graph, CUSTOM_CLUSTER, { ranker: "tight-tree" });
    expect(request.nodes).toEqual([
      { id: "a", cluster: "alpha" },
      { id: "b", cluster: "alpha" },
      { id: "x", cluster: "beta" },
    ]);
    expect(request.edges).toEqual([
      { sourceId: "a", targetId: "b" },
      { sourceId: "b", targetId: "x" },
    ]);
    expect(structuredClone(request)).toEqual(request);
  });

  test("materializeLayout over layoutPositions equals layoutGraph, in input node order", () => {
    const positions = layoutPositions(toLayoutRequest(graph, CUSTOM_CLUSTER));
    const composed = materializeLayout(graph, CUSTOM_CLUSTER, positions);
    expect(composed).toEqual(layoutGraph(graph, CUSTOM_CLUSTER));
    expect(composed.nodes.map((n) => n.id)).toEqual(["a", "b", "x"]);
  });

  test("the tight-tree ranker and the heuristic switch lay out a compound graph without throwing", () => {
    const positions = layoutPositions(
      toLayoutRequest(graph, CUSTOM_CLUSTER, { ranker: "tight-tree", disableOptimalOrderHeuristic: true }),
    );
    expect(Object.keys(positions)).toHaveLength(3);
  });
});

describe("isVirtualized", () => {
  test.each([
    [0, false],
    [LARGE_GRAPH_NODES, false],
    [LARGE_GRAPH_NODES + 1, true],
    [5000, true],
  ])("%i drawn nodes -> %s", (nodes, expected) => {
    expect(isVirtualized(nodes)).toBe(expected);
  });
});

describe("layoutOptions", () => {
  test.each([
    [0, false],
    [1, true],
    [LARGE_GRAPH_NODES, false],
    [LARGE_GRAPH_NODES, true],
    [LARGE_GRAPH_NODES + 1, false],
    [5000, false],
  ])("always tight-tree, never the longest-path ranker, no heuristic switch (%i nodes, showAll %s)", (nodes, showAll) => {
    const options = layoutOptions(nodes, showAll);
    expect(options.ranker).toBe("tight-tree");
    expect(options.disableOptimalOrderHeuristic).toBe(false);
  });

  test("the crossing heuristic is dropped only for Show everything above the gate", () => {
    expect(layoutOptions(LARGE_GRAPH_NODES + 1, true).disableOptimalOrderHeuristic).toBe(true);
    expect(layoutOptions(LARGE_GRAPH_NODES, true).disableOptimalOrderHeuristic).toBe(false);
  });
});

describe("layoutPositions on a compact request", () => {
  test("a node's kind is its band, and 400 unlinked nodes form near-square grids, not a column", () => {
    const nodes = Array.from({ length: 400 }, (_, i) => ({ id: `component:default/n${i}`, kind: i % 2 ? "Component" : "API" }));
    const request = toContainmentTreeLayoutRequest({ nodes, edges: [] });
    expect(request.nodes.slice(0, 2).map((n) => n.band)).toEqual(["API", "Component"]);
    const positions = layoutPositions(request);
    expect(Object.keys(positions)).toHaveLength(400);
    const xs = Object.values(positions).map((p) => p.x);
    const ys = Object.values(positions).map((p) => p.y);
    const width = Math.max(...xs) - Math.min(...xs) + GRAPH_NODE_WIDTH;
    const height = Math.max(...ys) - Math.min(...ys) + GRAPH_NODE_HEIGHT;
    expect(height / width).toBeLessThan(2);
    expect(width / height).toBeLessThan(4);
  });
});

describe("toContainmentTreeLayoutRequest", () => {
  const nodes = ["a", "b", "c", "d"].map((name) => ({
    id: `component:${name === "d" ? "other" : "default"}/${name}`,
  }));
  const [a, b, c, d] = nodes.map((n) => n.id);
  const graph = {
    nodes,
    edges: [
      { sourceId: a, targetId: b, field: "spec.system" },
      { sourceId: c, targetId: b, field: "spec.subcomponentOf" },
      // The parent-declared side is drawn parent to child.
      { sourceId: b, targetId: d, field: "spec.children" },
      { sourceId: a, targetId: c, field: "spec.dependsOn" },
      { sourceId: a, targetId: d, field: "spec.owner" },
    ],
  };

  test("keeps every node in ONE cluster (no namespace frames) and only the containment edges, all child to parent", () => {
    const request = toContainmentTreeLayoutRequest(graph, { ranker: "tight-tree" });
    // The namespaces differ, yet a single cluster key reaches dagre.
    expect(new Set(request.nodes.map((n) => n.cluster)).size).toBe(1);
    expect(request.nodes.map((n) => n.id)).toEqual([a, b, c, d]);
    expect(request.edges).toEqual([
      { sourceId: a, targetId: b },
      { sourceId: c, targetId: b },
      // `spec.children` b -> d arrives reversed: the child d points at its parent b.
      { sourceId: d, targetId: b },
    ]);
    expect(request.options).toEqual({ ranker: "tight-tree" });
    expect(request.clusters).toBeUndefined();
    expect(request.compact).toBe(true);
  });

  test("a parent's spec.children plus the child's spec.parent (or members plus memberOf) is ONE edge, never a cycle", () => {
    const edges = [
      { sourceId: a, targetId: b, field: "spec.parent" },
      { sourceId: b, targetId: a, field: "spec.children" },
      { sourceId: c, targetId: d, field: "spec.memberOf" },
      { sourceId: d, targetId: c, field: "spec.members" },
      { sourceId: c, targetId: d, field: "spec.memberOf" },
    ];
    const request = toContainmentTreeLayoutRequest({ nodes, edges });
    expect(request.edges).toEqual([
      { sourceId: a, targetId: b },
      { sourceId: c, targetId: d },
    ]);
    // Nothing points both ways.
    const pairs = new Set(request.edges.map((e) => `${e.sourceId}>${e.targetId}`));
    expect(request.edges.some((e) => pairs.has(`${e.targetId}>${e.sourceId}`))).toBe(false);
  });

  test("the drawn edges are left untouched", () => {
    const before = JSON.stringify(graph.edges);
    toContainmentTreeLayoutRequest(graph);
    expect(JSON.stringify(graph.edges)).toBe(before);
  });

  test("a graph without containment edges lays out with none", () => {
    expect(toContainmentTreeLayoutRequest({ nodes, edges: graph.edges.slice(3) }).edges).toEqual([]);
  });

  test("a 3,000-node graph with namespaces and relation edges lays out as the tree", () => {
    const root = { id: "system:ns0/root" };
    const kids = Array.from({ length: 2999 }, (_, i) => ({ id: `component:ns${i % 7}/k${i}` }));
    const big = {
      nodes: [root, ...kids],
      edges: kids.flatMap((k, i) => [
        { sourceId: k.id, targetId: i < 50 ? root.id : kids[Math.floor(i / 3)].id, field: "spec.system" },
        { sourceId: k.id, targetId: root.id, field: "spec.owner" },
        { sourceId: k.id, targetId: kids[(i * 7) % kids.length].id, field: "spec.dependsOn" },
      ]),
    };
    // The options Graph.tsx sends on this path: Show everything above the gate.
    const options = layoutOptions(big.nodes.length, true);
    expect(options.disableOptimalOrderHeuristic).toBe(true);
    const request = toContainmentTreeLayoutRequest(big, options);
    expect(request.edges).toHaveLength(2999);
    expect(Object.keys(layoutPositions(request))).toHaveLength(3000);
  });
});

describe("layoutPositions when dagre crashes", () => {
  // The Entity graph's own request for the commerce-payments sample after a few edits (2026-12-19).
  // dagre 3.1.5 lays out the original; one entity fewer crashes it again, like 184 of 600 random variations (3.1.4: 286).
  const CRASHING: LayoutRequest = { ...layoutCrashGraph, options: layoutOptions(layoutCrashGraph.nodes.length, false) };

  /** The frame of every cluster (its own and its nested clusters' nodes), as the canvas draws it. */
  function overlappingFrames(request: LayoutRequest, positions: GraphPositions): string[] {
    const parentOf = new Map(request.clusters?.map((c) => [c.key, c.parent]));
    const ancestry = (key: string | undefined): string[] => (key === undefined ? [] : [key, ...ancestry(parentOf.get(key))]);
    const boxes = new Map<string, { left: number; top: number; right: number; bottom: number }>();
    for (const n of request.nodes) {
      const { x, y } = positions[n.id];
      for (const key of ancestry(n.cluster)) {
        const b = boxes.get(key) ?? { left: Infinity, top: Infinity, right: -Infinity, bottom: -Infinity };
        boxes.set(key, {
          left: Math.min(b.left, x),
          top: Math.min(b.top, y),
          right: Math.max(b.right, x + GRAPH_NODE_WIDTH),
          bottom: Math.max(b.bottom, y + GRAPH_NODE_HEIGHT),
        });
      }
    }
    const keys = [...boxes.keys()];
    return keys.flatMap((a, i) =>
      keys.slice(i + 1).flatMap((b) => {
        if (ancestry(a).includes(b) || ancestry(b).includes(a)) return [];
        const [p, q] = [boxes.get(a)!, boxes.get(b)!];
        return p.left < q.right && q.left < p.right && p.top < q.bottom && q.top < p.bottom ? [`${a} / ${b}`] : [];
      }),
    );
  }

  afterEach(() => vi.restoreAllMocks());

  test("a graph dagre throws on is laid out on the first retry, every node placed and no frames overlapping", () => {
    const layout = vi.spyOn(dagre, "layout");
    const positions = layoutPositions(CRASHING);

    // The first run really threw. If a dagre upgrade makes this fail, try variations of the graph before
    // concluding that dagrejs/dagre#537 is fixed and the retries can go.
    expect(layout.mock.results.map((r) => r.type)).toEqual(["throw", "return"]);
    expect(Object.keys(positions)).toHaveLength(CRASHING.nodes.length);
    expect(Object.values(positions).every((p) => Number.isFinite(p.x) && Number.isFinite(p.y))).toBe(true);
    expect(overlappingFrames(CRASHING, positions)).toEqual([]);
  });

  test("crossing reduction is given up only as the last retry", () => {
    const real = dagre.layout;
    const layout = vi.spyOn(dagre, "layout").mockImplementation((g, options) => {
      if (!options?.disableOptimalOrderHeuristic) throw new Error("dagre crashed");
      return real(g, options);
    });

    expect(Object.keys(layoutPositions(CRASHING))).toHaveLength(CRASHING.nodes.length);
    expect(layout.mock.results.map((r) => r.type)).toEqual(["throw", "throw", "throw", "throw", "return"]);
  });

  test("slow retries are skipped for the one that always answers", () => {
    const real = dagre.layout;
    let now = 0;
    vi.spyOn(performance, "now").mockImplementation(() => now);
    const layout = vi.spyOn(dagre, "layout").mockImplementation((g, options) => {
      now += 5_000;
      if (!options?.disableOptimalOrderHeuristic) throw new Error("dagre crashed");
      return real(g, options);
    });

    expect(Object.keys(layoutPositions(CRASHING))).toHaveLength(CRASHING.nodes.length);
    // 5 s for the first run, 10 s after the first retry: past the budget, straight to the last one.
    expect(layout.mock.results.map((r) => r.type)).toEqual(["throw", "throw", "return"]);
  });

  test("a graph that lays out the first time runs dagre once", () => {
    const layout = vi.spyOn(dagre, "layout");
    layoutPositions({ ...CRASHING, nodes: CRASHING.nodes.map((n) => ({ id: n.id })), clusters: [] });
    expect(layout).toHaveBeenCalledTimes(1);
  });

  test("when every run throws, the first error is reported", () => {
    let run = 0;
    vi.spyOn(dagre, "layout").mockImplementation(() => {
      throw new Error(`run ${++run}`);
    });
    expect(() => layoutPositions(CRASHING)).toThrow("run 1");
    expect(run).toBe(5);
  });

  test("a request that already skips crossing reduction is not retried", () => {
    const layout = vi.spyOn(dagre, "layout").mockImplementation(() => {
      throw new Error("too large");
    });
    expect(() => layoutPositions({ ...CRASHING, options: layoutOptions(LARGE_GRAPH_NODES + 1, true) })).toThrow("too large");
    expect(layout).toHaveBeenCalledTimes(1);
  });
});

describe("framesInView", () => {
  const frame = (key: string, x: number, y: number, width = 100, height = 100) => ({ key, label: key, x, y, width, height });
  const frames = [frame("near", 0, 0), frame("far", 10_000, 10_000), frame("around", -5_000, -5_000, 20_000, 20_000)];

  test("keeps the frames in view, with half a screen of margin, and those around the view", () => {
    // A 1,000 x 500 canvas at zoom 1 showing flow (0,0)-(1000,500): with margin (-500,-250)-(1500,750).
    expect(framesInView(frames, [0, 0, 1], 1000, 500).map((f) => f.key)).toEqual(["near", "around"]);
    expect(framesInView([frame("margin", 1_400, 700)], [0, 0, 1], 1000, 500)).toHaveLength(1);
    expect(framesInView([frame("beyond", 1_600, 0)], [0, 0, 1], 1000, 500)).toHaveLength(0);
  });

  test("follows the pan and the zoom", () => {
    // Panned so flow (10000,10000) is the top-left corner at zoom 0.1: 10,000 x 5,000 of flow.
    expect(framesInView(frames, [-1_000, -1_000, 0.1], 1000, 500).map((f) => f.key)).toEqual(["far", "around"]);
  });

  test("keeps every frame before the canvas is measured", () => {
    expect(framesInView(frames, [0, 0, 1], 0, 0)).toBe(frames);
  });
});

