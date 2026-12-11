import { describe, expect, test } from "vitest";
import type { EntityGraph, EntityGraphEdge, EntityGraphNode } from "../api/entities";
import {
  buildMatrixIndex,
  matrixAxisGroups,
  matrixAxisWindow,
  matrixCellCategory,
  matrixCounts,
  matrixDependencies,
  matrixEntities,
  matrixNonEmptyAxes,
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

describe("matrixAxisGroups", () => {
  test("groups the shared axis by the immediate parent in the selected hierarchy", () => {
    const systemA = node("system", "a", "Alpha system");
    const systemB = node("system", "b", "Beta system");
    const cluster = node("cluster", "primary", "Primary cluster");
    const checkout = node("service", "checkout", "Checkout");
    const payments = node("service", "payments", "Payments");
    const value = graph(
      [payments, systemB, checkout, cluster, systemA],
      [
        edge(checkout.id, systemB.id, "system", ["composition"]),
        edge(checkout.id, systemA.id, "fallback-system", ["composition"]),
        edge(payments.id, systemA.id, "system", ["composition"]),
        edge(checkout.id, cluster.id, "cluster", ["deployment"]),
      ],
    );
    const entities = matrixEntities(value, "service");

    expect(matrixAxisGroups(buildMatrixIndex(value, "composition"), entities)).toEqual([
      { parent: systemA, entities: [payments] },
      { parent: systemB, entities: [checkout] },
    ]);
    expect(matrixAxisGroups(buildMatrixIndex(value, "deployment"), entities)).toEqual([
      { parent: cluster, entities: [checkout] },
      { parent: null, entities: [payments] },
    ]);
  });

  test("uses one ungrouped axis when the selected entities have no hierarchy parent", () => {
    const checkout = node("service", "checkout", "Checkout");
    const payments = node("service", "payments", "Payments");
    const value = graph([payments, checkout], []);

    expect(matrixAxisGroups(buildMatrixIndex(value, "composition"), matrixEntities(value, "service"))).toEqual([
      { parent: null, entities: [checkout, payments] },
    ]);
  });

  test("sorts parents and entities by stable identity and keeps orphans last", () => {
    const parentZ = node("system", "z", "Same parent");
    const parentA = node("system", "a", "Same parent");
    const childZ = node("service", "z", "Same service");
    const childA = node("service", "a", "Same service");
    const childB = node("service", "b", "Alpha service");
    const orphan = node("service", "orphan", "Aardvark orphan");
    const value = graph(
      [orphan, childZ, parentZ, childB, parentA, childA],
      [
        edge(childZ.id, parentA.id, "system", ["composition"]),
        edge(childA.id, parentA.id, "system", ["composition"]),
        edge(childB.id, parentZ.id, "system", ["composition"]),
      ],
    );

    expect(matrixAxisGroups(buildMatrixIndex(value, "composition"), matrixEntities(value, "service"))).toEqual([
      { parent: parentA, entities: [childA, childZ] },
      { parent: parentZ, entities: [childB] },
      { parent: null, entities: [orphan] },
    ]);
  });

  test("uses the promoted cycle root as ungrouped and its rendered child as grouped", () => {
    const a = node("service", "a", "Alpha");
    const b = node("service", "b", "Beta");
    const value = graph(
      [b, a],
      [
        edge(a.id, b.id, "parent", ["composition"]),
        edge(b.id, a.id, "parent", ["composition"]),
      ],
    );

    expect(matrixAxisGroups(buildMatrixIndex(value, "composition"), matrixEntities(value, "service"))).toEqual([
      { parent: a, entities: [b] },
      { parent: null, entities: [a] },
    ]);
  });

  test("windows grouped axes without changing the entity order used for counts", () => {
    const parentA = node("system", "a", "Alpha");
    const parentB = node("system", "b", "Beta");
    const services = Array.from({ length: 18 }, (_, index) => node("service", `service-${index.toString().padStart(2, "0")}`));
    const value = graph(
      [parentA, parentB, ...services],
      services.map((service, index) => edge(service.id, index < 10 ? parentA.id : parentB.id, "system", ["composition"])),
    );
    const groups = matrixAxisGroups(buildMatrixIndex(value, "composition"), matrixEntities(value, "service"));

    const firstPage = matrixAxisWindow(groups, 0, 16);
    const secondPage = matrixAxisWindow(groups, 16, 16);

    expect(firstPage.flatMap((group) => group.entities)).toEqual(services.slice(0, 16));
    expect(firstPage.map((group) => group.entities.length)).toEqual([10, 6]);
    expect(secondPage.flatMap((group) => group.entities)).toEqual(services.slice(16));
    expect(secondPage).toEqual([{ parent: parentB, entities: services.slice(16) }]);
  });
});

describe("Entity matrix dependencies", () => {
  test("classifies cells with one shared immediate parent as cohesion", () => {
    const parent = node("system", "checkout");
    const otherParent = node("system", "payments");
    const source = node("service", "checkout-api");
    const sibling = node("service", "checkout-worker");
    const external = node("service", "payments-api");
    const orphan = node("service", "orphan");
    const index = buildMatrixIndex(graph(
      [parent, otherParent, source, sibling, external, orphan],
      [
        edge(source.id, parent.id, "system", ["composition"]),
        edge(sibling.id, parent.id, "system", ["composition"]),
        edge(external.id, otherParent.id, "system", ["composition"]),
      ],
    ), "composition");

    expect(matrixCellCategory(index, source.id, sibling.id)).toBe("cohesion");
    expect(matrixCellCategory(index, source.id, external.id)).toBe("coupling");
    expect(matrixCellCategory(index, source.id, orphan.id)).toBe("coupling");
    expect(matrixCellCategory(index, orphan.id, orphan.id)).toBe("coupling");
  });

  test("finds non-empty axes across the whole filtered matrix before paging", () => {
    const source = node("service", "checkout");
    const target = node("service", "payments");
    const filteredSource = node("service", "search");
    const empty = node("service", "empty");
    const sourceChild = node("workload", "checkout-api");
    const targetChild = node("workload", "payments-api");
    const filteredChild = node("workload", "search-api");
    const outside = node("team", "platform");
    const dependency = edge(sourceChild.id, targetChild.id, "calls");
    const ignored = edge(filteredChild.id, targetChild.id, "publishes");
    const value = graph(
      [source, target, filteredSource, empty, sourceChild, targetChild, filteredChild, outside],
      [
        edge(sourceChild.id, source.id, "service", ["composition"]),
        edge(targetChild.id, target.id, "service", ["composition"]),
        edge(filteredChild.id, filteredSource.id, "service", ["composition"]),
        dependency,
        ignored,
        edge(source.id, outside.id, "owned_by"),
        edge(outside.id, target.id, "supports"),
      ],
    );
    const index = buildMatrixIndex(value, "composition");
    const entities = matrixEntities(value, "service");
    const disabled = new Set([
      matrixRelationKey("workload", "service"),
      matrixRelationKey("workload", "publishes"),
    ]);

    expect(matrixNonEmptyAxes(index, entities, true, disabled)).toEqual({
      rows: [source],
      columns: [target],
    });
    expect(matrixNonEmptyAxes(index, entities, false, disabled)).toEqual({ rows: [], columns: [] });
  });

  test("keeps every overlapping axis scope that contains a dependency endpoint", () => {
    const source = node("service", "checkout");
    const nestedSource = node("service", "checkout-worker");
    const target = node("service", "payments");
    const dependency = edge(nestedSource.id, target.id, "calls");
    const value = graph(
      [source, nestedSource, target],
      [
        edge(nestedSource.id, source.id, "parent", ["composition"]),
        dependency,
      ],
    );
    const index = buildMatrixIndex(value, "composition");
    const entities = matrixEntities(value, "service");

    expect(matrixNonEmptyAxes(
      index,
      entities,
      true,
      new Set([matrixRelationKey("service", "parent")]),
    )).toEqual({ rows: [source, nestedSource], columns: [target] });
  });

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
    const nonEmpty = matrixNonEmptyAxes(index, nodes, true, new Set());
    expect(nonEmpty.rows).toHaveLength(nodes.length);
    expect(nonEmpty.columns).toHaveLength(nodes.length - 1);
  });
});
