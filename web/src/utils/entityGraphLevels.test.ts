import { describe, expect, test } from "vitest";
import type { Blueprint } from "../api/blueprints";
import type { EntityGraphNode } from "../api/entities";
import { blueprintResponse } from "../test/fixtures";
import type { HierarchyNode } from "./hierarchy";
import { entityGraphLevelOptions, foldAtEntityGraphLevel } from "./entityGraphLevels";

let nextEntityId = 1;

function node(blueprint: string, identifier: string, blueprintTitle = blueprint): EntityGraphNode {
  return {
    id: `${blueprint}|${identifier}`,
    entityId: nextEntityId++,
    identifier,
    title: identifier,
    blueprint,
    blueprintTitle,
    findings: 0,
  };
}

function tree(
  blueprint: string,
  identifier: string,
  children: HierarchyNode<EntityGraphNode>[] = [],
  blueprintTitle = blueprint,
): HierarchyNode<EntityGraphNode> {
  return { node: node(blueprint, identifier, blueprintTitle), children };
}

function blueprint(
  identifier: string,
  title: string,
  parent?: string,
  hierarchyId = "composition",
): Blueprint {
  return blueprintResponse({
    id: nextEntityId++,
    identifier,
    title,
    relations: parent ? { parent: { title: "Parent", target: parent, required: false, many: false } } : {},
    hierarchyRelations: parent ? { [hierarchyId]: "parent" } : undefined,
  });
}

describe("entityGraphLevelOptions", () => {
  test("preserves forked schema paths, includes participating orphans, and excludes unrelated roots", () => {
    const blueprints = [
      blueprint("domain", "Domain", "domain"),
      blueprint("system", "System", "domain"),
      blueprint("service", "Service", "system"),
      blueprint("api", "API", "system"),
      blueprint("user", "User"),
    ];
    const forest = [
      tree("domain", "commerce", [
        tree("system", "payments", [
          tree("service", "checkout"),
          tree("api", "payments-api"),
        ]),
      ]),
      tree("service", "orphan-service"),
      tree("user", "unrelated-user"),
    ];

    expect(entityGraphLevelOptions(forest, blueprints, "composition")).toEqual([
      { value: "domain", title: "Domain", path: ["Domain"], recursive: true },
      { value: "system", title: "System", path: ["Domain", "System"], recursive: false },
      { value: "api", title: "API", path: ["Domain", "System", "API"], recursive: false },
      { value: "service", title: "Service", path: ["Domain", "System", "Service"], recursive: false },
    ]);
  });

  test("uses concrete hierarchy edges only as a deterministic fallback for missing definitions", () => {
    const forest = [
      tree("portfolio", "banking", [
        tree("product", "cards"),
        tree("capability", "payments"),
      ], "Portfolio"),
      tree("noise", "flat", [], "Noise"),
    ];

    expect(entityGraphLevelOptions(forest, [], "composition")).toEqual([
      { value: "portfolio", title: "Portfolio", path: ["Portfolio"], recursive: false },
      { value: "capability", title: "capability", path: ["Portfolio", "capability"], recursive: false },
      { value: "product", title: "product", path: ["Portfolio", "product"], recursive: false },
    ]);
  });

  test("marks self and cross-blueprint schema cycles without looping", () => {
    const blueprints = [
      blueprint("domain", "Domain", "domain"),
      blueprint("application", "Application", "platform"),
      blueprint("platform", "Platform", "application"),
      blueprint("leaf", "Leaf", "application"),
      blueprint("unmapped", "Unmapped"),
    ];
    const forest = [
      tree("domain", "root", [tree("domain", "child")]),
      tree("application", "app", [tree("platform", "platform", [tree("leaf", "leaf")])]),
      tree("unmapped", "unmapped"),
    ];

    const options = entityGraphLevelOptions(forest, blueprints, "composition");
    expect(options).toContainEqual({
      value: "domain",
      title: "Domain",
      path: ["Domain"],
      recursive: true,
    });
    expect(options.find((option) => option.value === "application")).toEqual({
      value: "application",
      title: "Application",
      path: ["Platform", "Application"],
      recursive: true,
    });
    expect(options.find((option) => option.value === "leaf")).toEqual({
      value: "leaf",
      title: "Leaf",
      path: ["Platform", "Application", "Leaf"],
      recursive: false,
    });
    expect(options.some((option) => option.value === "unmapped")).toBe(false);
  });

  test("an undefined hierarchy produces no levels", () => {
    const service = blueprint("service", "Service", "system");
    expect(entityGraphLevelOptions([tree("service", "checkout")], [service], "")).toEqual([]);
  });
});

describe("foldAtEntityGraphLevel", () => {
  test("opens matching paths and folds the selected level, descendants, and off-path branches", () => {
    const forest = [
      tree("domain", "commerce", [
        tree("system", "payments", [
          tree("service", "checkout", [tree("workload", "checkout-prod", [tree("pod", "checkout-1")])]),
          tree("api", "payments-api", [tree("resource", "payments-schema")]),
        ]),
        tree("system", "identity", [tree("api", "identity-api")]),
      ]),
      tree("service", "orphan-service"),
    ];

    expect([...foldAtEntityGraphLevel(forest, "service")].sort()).toEqual([
      "api|payments-api",
      "service|checkout",
      "system|identity",
      "workload|checkout-prod",
    ]);
    const folded = foldAtEntityGraphLevel(forest, "service");
    expect(folded.has("domain|commerce")).toBe(false);
    expect(folded.has("system|payments")).toBe(false);
    expect(folded.has("service|orphan-service")).toBe(false);
  });

  test("stops at the first repeated selected type while keeping ancestors expanded", () => {
    const forest = [
      tree("domain", "commerce", [
        tree("service", "parent", [
          tree("component", "part", [
            tree("service", "nested", [tree("workload", "prod")]),
          ]),
        ]),
      ]),
    ];

    const folded = foldAtEntityGraphLevel(forest, "service");
    expect([...folded].sort()).toEqual([
      "component|part",
      "service|nested",
      "service|parent",
    ]);
    expect(folded.has("domain|commerce")).toBe(false);
  });

  test("returns no fold when the selected blueprint is absent", () => {
    expect(foldAtEntityGraphLevel([tree("domain", "commerce", [tree("system", "payments")])], "service")).toEqual(new Set());
  });

  test("is stack-safe for a 10,000-node hierarchy", () => {
    let root = tree("service", "9999");
    for (let index = 9_998; index >= 0; index -= 1) root = tree("component", String(index), [root]);

    const folded = foldAtEntityGraphLevel([root], "service");

    expect(folded.size).toBe(0);
  });
});
