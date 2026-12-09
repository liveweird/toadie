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
  /** Immediate parents in the rendered forest, after first-parent selection and cycle promotion. */
  parentIds: ReadonlyMap<string, string>;
  dependencies: readonly EntityGraphEdge[];
};

export type MatrixAxisGroup = {
  parent: EntityGraphNode | null;
  entities: readonly EntityGraphNode[];
};

export type MatrixCellCategory = "cohesion" | "coupling";

/** A relation switch is scoped by its source blueprint because several blueprints may declare
 * the same relation identifier with different meaning. JSON tuple encoding stays collision-safe. */
export function matrixRelationKey(blueprint: string, relation: string): string {
  return JSON.stringify([blueprint, relation]);
}

function compareAxisEntities(a: EntityGraphNode, b: EntityGraphNode): number {
  return a.title.localeCompare(b.title) || a.identifier.localeCompare(b.identifier) || a.id.localeCompare(b.id);
}

/** The entities used for both axes, with stable human-facing ordering. */
export function matrixEntities(graph: EntityGraph, blueprint: string): EntityGraphNode[] {
  return graph.nodes
    .filter((node) => node.blueprint === blueprint)
    .sort(compareAxisEntities);
}

function indexSubtreeRanges(roots: readonly HierarchyNode<EntityGraphNode>[]): {
  hierarchyOrder: string[];
  subtreeRanges: Map<string, SubtreeRange>;
  parentIds: Map<string, string>;
} {
  const hierarchyOrder: string[] = [];
  const starts = new Map<string, number>();
  const subtreeRanges = new Map<string, SubtreeRange>();
  const parentIds = new Map<string, string>();
  const stack: Array<{ tree: HierarchyNode<EntityGraphNode>; exit: boolean; parentId: string | null }> = roots
    .toReversed()
    .map((tree) => ({ tree, exit: false, parentId: null }));

  while (stack.length > 0) {
    const frame = stack.pop()!;
    const id = frame.tree.node.id;
    if (frame.exit) {
      subtreeRanges.set(id, { start: starts.get(id)!, end: hierarchyOrder.length });
      continue;
    }
    if (frame.parentId !== null) parentIds.set(id, frame.parentId);
    starts.set(id, hierarchyOrder.length);
    hierarchyOrder.push(id);
    stack.push({ tree: frame.tree, exit: true, parentId: frame.parentId });
    for (let index = frame.tree.children.length - 1; index >= 0; index -= 1) {
      stack.push({ tree: frame.tree.children[index], exit: false, parentId: id });
    }
  }
  return { hierarchyOrder, subtreeRanges, parentIds };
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

/**
 * Groups the title-ordered matrix entities by their immediate rendered hierarchy parent.
 * Parent groups use the same stable identity ordering, with hierarchy roots together last.
 */
export function matrixAxisGroups(
  index: MatrixIndex,
  entities: readonly EntityGraphNode[],
): MatrixAxisGroup[] {
  const byParent = new Map<string | null, EntityGraphNode[]>();
  for (const entity of entities) {
    const parentId = index.parentIds.get(entity.id) ?? null;
    const group = byParent.get(parentId) ?? [];
    group.push(entity);
    byParent.set(parentId, group);
  }

  return [...byParent.entries()]
    .map(([parentId, groupedEntities]) => ({
      parent: parentId === null ? null : index.nodesById.get(parentId) ?? null,
      entities: groupedEntities,
    }))
    .sort((a, b) => {
      if (a.parent === null) return b.parent === null ? 0 : 1;
      if (b.parent === null) return -1;
      return compareAxisEntities(a.parent, b.parent);
    });
}

/** Slices one independently paged axis without losing group boundaries inside the page. */
export function matrixAxisWindow(
  groups: readonly MatrixAxisGroup[],
  offset: number,
  size: number,
): MatrixAxisGroup[] {
  if (size <= 0) return [];
  const windowStart = Math.max(0, offset);
  const windowEnd = windowStart + size;
  const window: MatrixAxisGroup[] = [];
  let groupStart = 0;
  for (const group of groups) {
    const groupEnd = groupStart + group.entities.length;
    const sliceStart = Math.max(windowStart, groupStart) - groupStart;
    const sliceEnd = Math.min(windowEnd, groupEnd) - groupStart;
    if (sliceStart < sliceEnd) {
      window.push({ parent: group.parent, entities: group.entities.slice(sliceStart, sliceEnd) });
    }
    if (groupEnd >= windowEnd) break;
    groupStart = groupEnd;
  }
  return window;
}

/** Cohesion requires both axis entities to have the same immediate parent in the selected
 * hierarchy. Roots and orphans have no shared ownership boundary, so they remain coupling. */
export function matrixCellCategory(
  index: MatrixIndex,
  rowId: string,
  columnId: string,
): MatrixCellCategory {
  const rowParent = index.parentIds.get(rowId);
  return rowParent !== undefined && rowParent === index.parentIds.get(columnId) ? "cohesion" : "coupling";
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

function coveredPositions(
  index: MatrixIndex,
  entities: readonly EntityGraphNode[],
  includeDescendants: boolean,
): Uint8Array {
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
  return covered;
}

function markedPrefix(marked: Uint8Array): Uint32Array {
  const prefix = new Uint32Array(marked.length + 1);
  for (let position = 0; position < marked.length; position += 1) {
    prefix[position + 1] = prefix[position] + marked[position];
  }
  return prefix;
}

function entitiesContainingMarkedPosition(
  index: MatrixIndex,
  entities: readonly EntityGraphNode[],
  includeDescendants: boolean,
  marked: Uint8Array,
): EntityGraphNode[] {
  const prefix = markedPrefix(marked);
  return entities.filter((entity) => {
    const range = scopeRange(index, entity.id, includeDescendants);
    return range !== null && prefix[range.end] > prefix[range.start];
  });
}

/** Finds independently non-empty row and column axes across the complete filtered square.
 * Range coverage and prefix markers avoid allocating a dense entities-by-entities matrix. */
export function matrixNonEmptyAxes(
  index: MatrixIndex,
  entities: readonly EntityGraphNode[],
  includeDescendants: boolean,
  disabledRelations: ReadonlySet<string>,
): { rows: EntityGraphNode[]; columns: EntityGraphNode[] } {
  const covered = coveredPositions(index, entities, includeDescendants);
  const sources = new Uint8Array(index.hierarchyOrder.length);
  const targets = new Uint8Array(index.hierarchyOrder.length);
  for (const edge of enabledDependencies(index, disabledRelations)) {
    const source = index.subtreeRanges.get(edge.sourceId)?.start;
    const target = index.subtreeRanges.get(edge.targetId)?.start;
    if (source === undefined || target === undefined || !covered[source] || !covered[target]) continue;
    sources[source] = 1;
    targets[target] = 1;
  }
  return {
    rows: entitiesContainingMarkedPosition(index, entities, includeDescendants, sources),
    columns: entitiesContainingMarkedPosition(index, entities, includeDescendants, targets),
  };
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
  const covered = coveredPositions(index, entities, includeDescendants);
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
