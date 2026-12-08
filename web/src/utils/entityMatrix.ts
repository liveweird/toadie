import type { EntityGraph, EntityGraphEdge, EntityGraphNode } from "../api/entities";
import { buildEntityHierarchy, entityGraphEdgeKey } from "./entityGraph";
import type { HierarchyNode } from "./hierarchy";

type SubtreeRange = { start: number; end: number };

/**
 * Precomputed hierarchy and dependency data for one Entity matrix hierarchy selection.
 * The graph endpoint already bounds the workspace read and supplies concrete relation edges.
 */
export type MatrixIndex = {
  nodesById: ReadonlyMap<string, EntityGraphNode>;
  /** DFS preorder. Every subtree occupies one contiguous half-open range in this array. */
  hierarchyOrder: readonly string[];
  subtreeRanges: ReadonlyMap<string, SubtreeRange>;
  dependencies: readonly EntityGraphEdge[];
};

/** A relation switch is scoped by its source blueprint because several blueprints may declare
 * the same relation identifier with different meaning. JSON tuple encoding stays collision-safe. */
export function matrixRelationKey(blueprint: string, relation: string): string {
  return JSON.stringify([blueprint, relation]);
}

/** The entities used for both axes, with stable human-facing ordering. */
export function matrixEntities(graph: EntityGraph, blueprint: string): EntityGraphNode[] {
  return graph.nodes
    .filter((node) => node.blueprint === blueprint)
    .sort((a, b) => a.title.localeCompare(b.title) || a.identifier.localeCompare(b.identifier) || a.id.localeCompare(b.id));
}

function indexSubtreeRanges(roots: readonly HierarchyNode<EntityGraphNode>[]): {
  hierarchyOrder: string[];
  subtreeRanges: Map<string, SubtreeRange>;
} {
  const hierarchyOrder: string[] = [];
  const starts = new Map<string, number>();
  const subtreeRanges = new Map<string, SubtreeRange>();
  const stack: Array<{ tree: HierarchyNode<EntityGraphNode>; exit: boolean }> = roots
    .toReversed()
    .map((tree) => ({ tree, exit: false }));

  while (stack.length > 0) {
    const frame = stack.pop()!;
    const id = frame.tree.node.id;
    if (frame.exit) {
      subtreeRanges.set(id, { start: starts.get(id)!, end: hierarchyOrder.length });
      continue;
    }
    starts.set(id, hierarchyOrder.length);
    hierarchyOrder.push(id);
    stack.push({ tree: frame.tree, exit: true });
    for (let index = frame.tree.children.length - 1; index >= 0; index -= 1) {
      stack.push({ tree: frame.tree.children[index], exit: false });
    }
  }
  return { hierarchyOrder, subtreeRanges };
}

/**
 * Builds one reusable index from the unfiltered entity graph. Hierarchy placement deliberately
 * reuses the Entity graph/hierarchy renderer's first-parent and cycle-island rules, so all three
 * views agree about which entities are descendants in the selected hierarchy.
 */
export function buildMatrixIndex(graph: EntityGraph, hierarchyId: string): MatrixIndex {
  const nodesById = new Map(graph.nodes.map((node) => [node.id, node]));
  const hierarchy = indexSubtreeRanges(buildEntityHierarchy(graph, hierarchyId));

  const dependencies = new Map<string, EntityGraphEdge>();
  for (const edge of graph.edges) {
    if (edge.ownership) continue;
    if (!nodesById.has(edge.sourceId) || !nodesById.has(edge.targetId)) continue;
    const key = entityGraphEdgeKey(edge);
    if (!dependencies.has(key)) dependencies.set(key, edge);
  }

  return { nodesById, ...hierarchy, dependencies: [...dependencies.values()] };
}

function scopeRange(index: MatrixIndex, nodeId: string, includeDescendants: boolean): SubtreeRange | null {
  const range = index.subtreeRanges.get(nodeId);
  if (!range) return null;
  return includeDescendants ? range : { start: range.start, end: range.start + 1 };
}

function relationKeyOf(index: MatrixIndex, edge: EntityGraphEdge): string | null {
  const source = index.nodesById.get(edge.sourceId);
  return source ? matrixRelationKey(source.blueprint, edge.relation) : null;
}

function enabledDependencies(index: MatrixIndex, disabledRelations: ReadonlySet<string>): EntityGraphEdge[] {
  return index.dependencies.filter((edge) => {
    const relationKey = relationKeyOf(index, edge);
    return relationKey !== null && !disabledRelations.has(relationKey);
  });
}

function memberships(
  index: MatrixIndex,
  entities: readonly EntityGraphNode[],
  includeDescendants: boolean,
): readonly (readonly number[] | undefined)[] {
  const membershipsByPosition: Array<number[] | undefined> = new Array(index.hierarchyOrder.length);
  entities.forEach((entity, entityIndex) => {
    const range = scopeRange(index, entity.id, includeDescendants);
    if (!range) return;
    for (let position = range.start; position < range.end; position += 1) {
      const positions = membershipsByPosition[position] ?? [];
      positions.push(entityIndex);
      membershipsByPosition[position] = positions;
    }
  });
  return membershipsByPosition;
}

/**
 * Counts dependencies without retaining a detail array for every cell. Nested same-blueprint
 * entities can belong to several axis scopes, so one concrete edge may correctly contribute to
 * both a child cell and an ancestor's rolled-up cell.
 */
export function matrixCounts(
  index: MatrixIndex,
  rows: readonly EntityGraphNode[],
  columns: readonly EntityGraphNode[],
  includeDescendants: boolean,
  disabledRelations: ReadonlySet<string>,
): number[][] {
  const counts = rows.map(() => columns.map(() => 0));
  const rowMemberships = memberships(index, rows, includeDescendants);
  const columnMemberships = memberships(index, columns, includeDescendants);

  for (const edge of enabledDependencies(index, disabledRelations)) {
    const sourcePosition = index.subtreeRanges.get(edge.sourceId)?.start;
    const targetPosition = index.subtreeRanges.get(edge.targetId)?.start;
    if (sourcePosition === undefined || targetPosition === undefined) continue;
    const rowIndexes = rowMemberships[sourcePosition] ?? [];
    const columnIndexes = columnMemberships[targetPosition] ?? [];
    for (const rowIndex of rowIndexes) {
      for (const columnIndex of columnIndexes) counts[rowIndex][columnIndex] += 1;
    }
  }
  return counts;
}

/** Concrete relation edges behind one selected cell, in graph payload order. */
export function matrixDependencies(
  index: MatrixIndex,
  rowId: string,
  columnId: string,
  includeDescendants: boolean,
  disabledRelations: ReadonlySet<string>,
): EntityGraphEdge[] {
  const sourceRange = scopeRange(index, rowId, includeDescendants);
  const targetRange = scopeRange(index, columnId, includeDescendants);
  if (!sourceRange || !targetRange) return [];
  return enabledDependencies(index, disabledRelations).filter((edge) => {
    const source = index.subtreeRanges.get(edge.sourceId)?.start;
    const target = index.subtreeRanges.get(edge.targetId)?.start;
    return (
      source !== undefined &&
      target !== undefined &&
      source >= sourceRange.start &&
      source < sourceRange.end &&
      target >= targetRange.start &&
      target < targetRange.end
    );
  });
}

/** Relation switches relevant anywhere in the current square matrix. */
export function matrixRelationKeys(
  index: MatrixIndex,
  entities: readonly EntityGraphNode[],
  includeDescendants: boolean,
): string[] {
  const rangeDifference = new Int32Array(index.hierarchyOrder.length + 1);
  for (const entity of entities) {
    const range = scopeRange(index, entity.id, includeDescendants);
    if (!range) continue;
    rangeDifference[range.start] += 1;
    rangeDifference[range.end] -= 1;
  }
  const covered = new Uint8Array(index.hierarchyOrder.length);
  let activeRanges = 0;
  for (let position = 0; position < covered.length; position += 1) {
    activeRanges += rangeDifference[position];
    if (activeRanges > 0) covered[position] = 1;
  }
  const keys = new Set<string>();
  for (const edge of index.dependencies) {
    const source = index.subtreeRanges.get(edge.sourceId)?.start;
    const target = index.subtreeRanges.get(edge.targetId)?.start;
    if (source === undefined || target === undefined || !covered[source] || !covered[target]) continue;
    const key = relationKeyOf(index, edge);
    if (key !== null) keys.add(key);
  }
  return [...keys].sort((a, b) => a.localeCompare(b));
}
