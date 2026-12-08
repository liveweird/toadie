import type { Blueprint } from "../api/blueprints";
import type { EntityGraphNode } from "../api/entities";
import type { HierarchyNode } from "./hierarchy";

/** One branch-aware hierarchy level offered by the Entity graph controls. */
export interface EntityGraphLevelOption {
  /** Blueprint identifier — level identity follows the ontology, not one entity path. */
  value: string;
  title: string;
  /** Blueprint-title path shown once per type, even when the hierarchy returns to that type. */
  path: readonly string[];
  /** Whether this blueprint participates in a cycle in the selected hierarchy. */
  recursive: boolean;
}

function compareIdentifiers(a: string, b: string, titleOf: (identifier: string) => string): number {
  return titleOf(a).localeCompare(titleOf(b)) || a.localeCompare(b);
}

function comparePaths(a: EntityGraphLevelOption, b: EntityGraphLevelOption): number {
  const shared = Math.min(a.path.length, b.path.length);
  for (let index = 0; index < shared; index += 1) {
    const compared = a.path[index].localeCompare(b.path[index]);
    if (compared !== 0) return compared;
  }
  return a.path.length - b.path.length || a.value.localeCompare(b.value);
}

/**
 * Returns the blueprint levels which actually participate in the selected hierarchy and are
 * present in the rendered forest. Schema relations retain orphan levels; concrete forest edges
 * retain useful levels when a blueprint definition is temporarily unavailable. Unrelated flat
 * roots (users, synthetic groups, and other non-hierarchy entities) are deliberately absent.
 */
export function entityGraphLevelOptions(
  forest: readonly HierarchyNode<EntityGraphNode>[],
  blueprints: readonly Blueprint[],
  hierarchyId: string,
): EntityGraphLevelOption[] {
  if (!hierarchyId) return [];

  const present = new Set<string>();
  const observedTitles = new Map<string, string>();
  const actualParents = new Map<string, Set<string>>();
  const stack = [...forest];

  while (stack.length > 0) {
    const item = stack.pop() as HierarchyNode<EntityGraphNode>;
    present.add(item.node.blueprint);
    if (!observedTitles.has(item.node.blueprint)) {
      observedTitles.set(item.node.blueprint, item.node.blueprintTitle || item.node.blueprint);
    }
    for (const child of item.children) {
      const parents = actualParents.get(child.node.blueprint) ?? new Set<string>();
      parents.add(item.node.blueprint);
      actualParents.set(child.node.blueprint, parents);
      stack.push(child);
    }
  }

  const blueprintByIdentifier = new Map(blueprints.map((blueprint) => [blueprint.identifier, blueprint]));
  const titleOf = (identifier: string): string =>
    blueprintByIdentifier.get(identifier)?.title ?? observedTitles.get(identifier) ?? identifier;
  const schemaParents = new Map<string, string>();

  for (const blueprint of blueprints) {
    const relationId = blueprint.hierarchyRelations?.[hierarchyId];
    const target = relationId ? blueprint.relations[relationId]?.target : undefined;
    if (target) schemaParents.set(blueprint.identifier, target);
  }

  const participating = new Set<string>();
  for (const [child, parents] of actualParents) {
    if (present.has(child)) participating.add(child);
    for (const parent of parents) if (present.has(parent)) participating.add(parent);
  }
  for (const [child, parent] of schemaParents) {
    if (present.has(child)) participating.add(child);
    if (present.has(parent)) participating.add(parent);
  }

  const parentOf = new Map(schemaParents);
  for (const [child, parents] of actualParents) {
    if (parentOf.has(child)) continue;
    const parent = [...parents].sort((a, b) => compareIdentifiers(a, b, titleOf))[0];
    if (parent) parentOf.set(child, parent);
  }

  const resolvePath = (start: string): { ids: string[]; recursive: boolean } => {
    // Blueprint count is capped at 200. A direct iterative walk is both bounded and easier to
    // audit than sharing reconstructed paths between branches.
    const trail: string[] = [];
    const seen = new Set<string>();
    let current = start;

    while (true) {
      // Stop at the first repeat. A recursive ancestor does not make its other
      // descendant types recursive or add a repeated title to their breadcrumbs.
      if (seen.has(current)) return { ids: trail.reverse(), recursive: current === start };
      seen.add(current);
      trail.push(current);
      const parent = parentOf.get(current);
      if (!parent) return { ids: trail.reverse(), recursive: false };
      current = parent;
    }
  };

  return [...participating]
    .map((identifier) => {
      const resolved = resolvePath(identifier);
      return {
        value: identifier,
        title: titleOf(identifier),
        path: resolved.ids.map(titleOf),
        recursive: resolved.recursive,
      };
    })
    .sort(comparePaths);
}

/**
 * Computes the transient fold needed to zoom to one blueprint level. Paths leading to the first
 * matching node stay expanded; matches and everything below them fold, as do the heads of sibling
 * branches which cannot reach that level. Only nodes with children need a collapsed entry.
 */
export function foldAtEntityGraphLevel(
  forest: readonly HierarchyNode<EntityGraphNode>[],
  blueprint: string,
): ReadonlySet<string> {
  if (!blueprint) return new Set();

  const containsMatch = new Map<HierarchyNode<EntityGraphNode>, boolean>();
  const postOrder: Array<{ item: HierarchyNode<EntityGraphNode>; visited: boolean }> = forest.map((item) => ({
    item,
    visited: false,
  }));

  while (postOrder.length > 0) {
    const entry = postOrder.pop() as { item: HierarchyNode<EntityGraphNode>; visited: boolean };
    if (!entry.visited) {
      postOrder.push({ item: entry.item, visited: true });
      for (const child of entry.item.children) postOrder.push({ item: child, visited: false });
      continue;
    }
    containsMatch.set(
      entry.item,
      entry.item.node.blueprint === blueprint || entry.item.children.some((child) => containsMatch.get(child)),
    );
  }

  if (!forest.some((root) => containsMatch.get(root))) return new Set();

  const collapsed = new Set<string>();
  const visit = forest.map((item) => ({ item, ancestorFolded: false }));
  while (visit.length > 0) {
    const { item, ancestorFolded } = visit.pop() as {
      item: HierarchyNode<EntityGraphNode>;
      ancestorFolded: boolean;
    };
    const matches = item.node.blueprint === blueprint;
    const shouldFold = ancestorFolded || matches || !containsMatch.get(item);
    if (shouldFold && item.children.length > 0) collapsed.add(item.node.id);

    for (const child of item.children) {
      visit.push({ item: child, ancestorFolded: shouldFold });
    }
  }

  return collapsed;
}
