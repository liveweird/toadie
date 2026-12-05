import { describe, expect, test } from "vitest";
import { foldGraph } from "./graphFold";
import { groupFlatRoots, groupNodeId, isGroupId, type GroupSpec } from "./graphGroups";
import { topLevelFold } from "./graphGate";
import type { HierarchyNode } from "./hierarchy";

type N = { id: string; bp: string };
const node = (bp: string, i: number | string): N => ({ id: `${bp}|${i}`, bp });
const leaf = (n: N): HierarchyNode<N> => ({ node: n, children: [] });

const SPEC: GroupSpec<N> = {
  keyOf: (n) => n.bp,
  make: (key, members) => ({ id: groupNodeId(key), bp: `${key}:${members.length}` }),
};

/** One team with two services (the only tree), plus `users` / `apps` / one `lone` flat root. */
function workspace(users: number, apps: number) {
  const team = node("team", "t");
  const services = [node("service", "a"), node("service", "b")];
  const flat = [
    ...Array.from({ length: users }, (_, i) => node("user", i)),
    ...Array.from({ length: apps }, (_, i) => node("app", i)),
    node("lone", 0),
  ];
  const forest: HierarchyNode<N>[] = [
    { node: team, children: services.map(leaf) },
    ...flat.map(leaf),
  ];
  const graph = {
    nodes: [team, ...services, ...flat],
    edges: services.map((s) => ({ sourceId: s.id, targetId: team.id, field: "team" })),
  };
  const info = foldGraph(graph, forest, new Set()).info;
  return { graph, forest, info, team, flat };
}

describe("group ids", () => {
  test("a group id collides with neither node id grammar nor the cluster prefix", () => {
    expect(groupNodeId("user")).toBe("group:user");
    expect(isGroupId("group:user")).toBe(true);
    expect(isGroupId("user|group:x")).toBe(false);
    // A blueprint identifier may contain `:`: its entity nodes are ordinary, never groups.
    expect(isGroupId("group:squad|alice")).toBe(false);
    expect(isGroupId("cluster:user")).toBe(false);
  });
});

describe("groupFlatRoots", () => {
  test("one group per blueprint with two or more flat roots; a lone one and the trees stay", () => {
    const { graph, forest, info } = workspace(5, 3);
    const grouped = groupFlatRoots(graph, forest, info, SPEC);

    expect(grouped?.groupIds).toEqual(["group:app", "group:user"]);
    // The spec builds the node from the members: the counts are what the face shows.
    expect(grouped?.graph.nodes.filter((n) => isGroupId(n.id)).map((n) => n.bp)).toEqual(["app:3", "user:5"]);
    // The group roots come after the real roots; the moved nodes left the top level.
    expect(grouped?.forest.map((tree) => tree.node.id)).toEqual(["team|t", "lone|0", "group:app", "group:user"]);
    expect(grouped?.forest.find((tree) => tree.node.id === "group:user")?.children).toHaveLength(5);
  });

  test("the top-level fold of the grouped forest draws one node per group", () => {
    const { graph, forest, info } = workspace(400, 40);
    const grouped = groupFlatRoots(graph, forest, info, SPEC);
    expect(grouped).not.toBeNull();
    if (!grouped) return;

    const plain = foldGraph(graph, forest, new Set(topLevelFold(forest, info)));
    expect(plain.nodes).toHaveLength(1 + 441); // the team plus every flat root

    const ids = [...topLevelFold(forest, info), ...grouped.groupIds];
    const folded = foldGraph(grouped.graph, grouped.forest, new Set(ids));
    expect(folded.nodes.map((n) => n.id).sort()).toEqual(["group:app", "group:user", "lone|0", "team|t"]);
    expect(folded.info.get("group:user")).toEqual({ collapsed: true, descendants: 400 });
    expect(folded.info.get("group:app")).toEqual({ collapsed: true, descendants: 40 });
  });

  test("expanding a group brings its members back", () => {
    const { graph, forest, info } = workspace(4, 2);
    const grouped = groupFlatRoots(graph, forest, info, SPEC);
    if (!grouped) throw new Error("expected groups");
    const folded = foldGraph(grouped.graph, grouped.forest, new Set(["team|t", "group:app"]));
    expect(folded.nodes.filter((n) => n.bp === "user")).toHaveLength(4);
    expect(folded.nodes.filter((n) => n.bp === "app")).toHaveLength(0);
  });

  test("a relation of a grouped node is redrawn onto its group", () => {
    const { graph, forest, team, flat } = workspace(3, 0);
    const withEdge = { nodes: graph.nodes, edges: [...graph.edges, { sourceId: flat[0].id, targetId: team.id, field: "owner" }] };
    const grouped = groupFlatRoots(withEdge, forest, foldGraph(withEdge, forest, new Set()).info, SPEC);
    if (!grouped) throw new Error("expected groups");
    const folded = foldGraph(grouped.graph, grouped.forest, new Set(["team|t", ...grouped.groupIds]));
    expect(folded.edges).toContainEqual({ sourceId: "group:user", targetId: "team|t", field: "owner", relations: 1, folded: 1 });
  });

  test("no blueprint with two flat roots means no groups", () => {
    const { graph, forest, info } = workspace(1, 1);
    expect(groupFlatRoots(graph, forest, info, SPEC)).toBeNull();
  });

  test("a flat node under an undrawn ancestor is grouped; one under a drawn ancestor is not", () => {
    const hidden = node("team", "hidden");
    const kids = [node("user", 1), node("user", 2)];
    const parent = node("team", "p");
    const under = [node("user", 3), node("user", 4)];
    const forest: HierarchyNode<N>[] = [
      { node: hidden, children: kids.map(leaf) },
      { node: parent, children: under.map(leaf) },
    ];
    // `hidden` is filtered out of the drawn graph; `parent` is drawn with its two children.
    const graph = { nodes: [parent, ...kids, ...under], edges: [] };
    const info = foldGraph(graph, forest, new Set()).info;
    const grouped = groupFlatRoots(graph, forest, info, SPEC);

    expect(grouped?.forest.find((tree) => tree.node.id === "group:user")?.children.map((c) => c.node.id)).toEqual([
      "user|1",
      "user|2",
    ]);
    expect(grouped?.forest.find((tree) => tree.node.id === "team|p")?.children).toHaveLength(2);
  });
});
