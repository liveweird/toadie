import { describe, expect, test } from "vitest";
import type { EntityGraph, EntityGraphEdge, EntityGraphNode } from "../api/entities";
import {
  buildMatrixIndex,
  matrixCounts,
  matrixDependencies,
  matrixEntities,
  matrixRelationKey,
  matrixRelationKeys,
} from "./entityMatrix";

let nextEntityId = 1;

function node(blueprint: string, identifier: string, title = identifier): EntityGraphNode {
  return {
    id: `${blueprint}|${identifier}`,
    entityId: nextEntityId++,
    blueprint,
    blueprintTitle: blueprint,
    identifier,
    title,
    findings: 0,
  } as EntityGraphNode;
}

function edge(
  sourceId: string,
  targetId: string,
  relation: string,
  hierarchies: string[] = [],
  ownership = false,
): EntityGraphEdge {
  return { sourceId, targetId, relation, hierarchies, ownership };
}

function graph(nodes: EntityGraphNode[], edges: EntityGraphEdge[]): EntityGraph {
  return { nodes, edges };
}

describe("matrixEntities", () => {
  test("keeps only the selected blueprint and sorts by title, identifier, then id", () => {
    const z = node("service", "z", "Same");
    const a = node("service", "a", "Same");
    const first = node("service", "first", "Alpha");
    const workload = node("workload", "alpha", "Alpha");

    expect(matrixEntities(graph([z, workload, a, first], []), "service").map((item) => item.id)).toEqual([
      first.id,
      a.id,
      z.id,
    ]);
  });
});

describe("Entity matrix dependencies", () => {
  test("counts directed relations and keeps concrete details consistent with the count", () => {
    const source = node("service", "checkout");
    const target = node("service", "payments");
    const forward = edge(source.id, target.id, "depends_on");
    const reverse = edge(target.id, source.id, "calls");
    const index = buildMatrixIndex(graph([source, target], [forward, reverse]), "composition");

    expect(matrixCounts(index, [source], [target], false, new Set())).toEqual([[1]]);
    expect(matrixDependencies(index, source.id, target.id, false, new Set())).toEqual([forward]);
    expect(matrixDependencies(index, target.id, source.id, false, new Set())).toEqual([reverse]);
  });

  test("counts a repeated wire edge once", () => {
    const source = node("service", "checkout");
    const target = node("service", "payments");
    const dependency = edge(source.id, target.id, "depends_on");
    const index = buildMatrixIndex(graph([source, target], [dependency, { ...dependency }]), "composition");

    expect(matrixCounts(index, [source], [target], false, new Set())).toEqual([[1]]);
    expect(matrixDependencies(index, source.id, target.id, false, new Set())).toEqual([dependency]);
  });

  test("aggregates relations from descendants at both endpoints in the selected hierarchy", () => {
    const source = node("service", "checkout");
    const target = node("service", "payments");
    const sourceChild = node("workload", "checkout-api");
    const targetChild = node("workload", "payments-api");
    const nestedService = node("service", "checkout-worker");
    const sourceParent = edge(sourceChild.id, source.id, "service", ["composition"]);
    const targetParent = edge(targetChild.id, target.id, "service", ["composition"]);
    const nestedParent = edge(nestedService.id, sourceChild.id, "parent", ["composition"]);
    const concrete = edge(sourceChild.id, targetChild.id, "calls");
    const nested = edge(nestedService.id, targetChild.id, "publishes");
    const index = buildMatrixIndex(
      graph(
        [source, target, sourceChild, targetChild, nestedService],
        [sourceParent, targetParent, nestedParent, concrete, nested],
      ),
      "composition",
    );

    expect(matrixCounts(index, [source, nestedService], [target], true, new Set())).toEqual([[2], [1]]);
    expect(matrixDependencies(index, source.id, target.id, true, new Set())).toEqual([concrete, nested]);
    expect(matrixCounts(index, [source], [target], false, new Set())).toEqual([[0]]);
  });

  test("changing hierarchy changes which descendant relations roll up", () => {
    const source = node("service", "checkout");
    const target = node("service", "payments");
    const workload = node("workload", "worker");
    const composition = edge(workload.id, source.id, "service", ["composition"]);
    const deployment = edge(workload.id, target.id, "cluster", ["deployment"]);
    const dependency = edge(workload.id, target.id, "calls");
    const value = graph([source, target, workload], [composition, deployment, dependency]);

    const compositionIndex = buildMatrixIndex(value, "composition");
    const deploymentIndex = buildMatrixIndex(value, "deployment");

    expect(matrixCounts(compositionIndex, [source], [target], true, new Set())).toEqual([[2]]);
    expect(matrixCounts(deploymentIndex, [source], [target], true, new Set())).toEqual([[0]]);
  });

  test("includes hierarchy relations as filterable dependencies and excludes ownership", () => {
    const parent = node("service", "parent");
    const child = node("service", "child");
    const hierarchy = edge(child.id, parent.id, "parent", ["composition"]);
    const ownership = edge(child.id, parent.id, "$team", [], true);
    const index = buildMatrixIndex(graph([parent, child], [hierarchy, ownership]), "composition");

    expect(matrixCounts(index, [child], [parent], false, new Set())).toEqual([[1]]);
    expect(matrixCounts(index, [child], [parent], false, new Set([matrixRelationKey("service", "parent")]))).toEqual([[0]]);
    expect(matrixDependencies(index, child.id, parent.id, false, new Set())).toEqual([hierarchy]);
  });

  test("relation filters are scoped to the source blueprint when identifiers match", () => {
    const service = node("service", "checkout");
    const workload = node("workload", "checkout-api");
    const target = node("service", "payments");
    const serviceEdge = edge(service.id, target.id, "depends_on");
    const workloadEdge = edge(workload.id, target.id, "depends_on");
    const index = buildMatrixIndex(graph([service, workload, target], [serviceEdge, workloadEdge]), "composition");

    expect(matrixRelationKey("a|b", "c")).not.toBe(matrixRelationKey("a", "b|c"));
    expect(
      matrixDependencies(
        index,
        service.id,
        target.id,
        false,
        new Set([matrixRelationKey("workload", "depends_on")]),
      ),
    ).toEqual([serviceEdge]);
  });

  test("lists only relation switches whose endpoints are covered by the matrix axes", () => {
    const service = node("service", "checkout");
    const other = node("service", "payments");
    const child = node("workload", "checkout-api");
    const external = node("team", "platform");
    const parent = edge(child.id, service.id, "service", ["composition"]);
    const childDependency = edge(child.id, other.id, "calls");
    const outside = edge(service.id, external.id, "owned_by");
    const index = buildMatrixIndex(graph([service, other, child, external], [parent, childDependency, outside]), "composition");

    expect(matrixRelationKeys(index, [service, other], false)).toEqual([]);
    expect(matrixRelationKeys(index, [service, other], true)).toEqual([
      matrixRelationKey("workload", "calls"),
      matrixRelationKey("workload", "service"),
    ]);
  });

  test("cycle islands use the hierarchy renderer's promoted-root descendants", () => {
    const a = node("service", "a");
    const b = node("service", "b");
    const target = node("service", "target");
    const aParent = edge(a.id, b.id, "parent", ["composition"]);
    const bParent = edge(b.id, a.id, "parent", ["composition"]);
    const dependency = edge(b.id, target.id, "calls");
    const index = buildMatrixIndex(graph([a, b, target], [aParent, bParent, dependency]), "composition");

    expect(matrixDependencies(index, a.id, target.id, true, new Set())).toEqual([dependency]);
    expect(matrixDependencies(index, b.id, target.id, true, new Set())).toEqual([dependency]);
  });

  test("indexes a deep hierarchy with one range per node", () => {
    const nodes = Array.from({ length: 10_000 }, (_, index) => node("service", `service-${index}`));
    const edges = nodes.slice(1).map((child, index) => edge(child.id, nodes[index].id, "parent", ["composition"]));

    const index = buildMatrixIndex(graph(nodes, edges), "composition");

    expect(index.subtreeRanges.size).toBe(nodes.length);
    expect(matrixDependencies(index, nodes[0].id, nodes.at(-1)!.id, true, new Set())).toEqual([]);
    expect(matrixRelationKeys(index, nodes, true)).toEqual([matrixRelationKey("service", "parent")]);
  });
});
