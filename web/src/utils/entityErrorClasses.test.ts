import { describe, expect, test } from "vitest";
import { entityErrorsReport } from "../test/fixtures";
import {
  classOfEntityCode,
  colorOfEntityClass,
  countByEntityClass,
  effectiveEntityErrorClasses,
  ENTITY_ERROR_CLASSES,
} from "./entityErrorClasses";

describe("classOfEntityCode", () => {
  test("every ownership code maps to ownership", () => {
    expect(classOfEntityCode("OWNERSHIP_UNRESOLVED")).toBe("ownership");
    expect(classOfEntityCode("OWNERSHIP_PATH_STALE")).toBe("ownership");
  });

  test("every computed-property code maps to computed", () => {
    for (const code of [
      "MIRROR_PATH_STALE",
      "AGGREGATION_PATH_STALE",
      "AGGREGATION_PROPERTY_STALE",
      "CALCULATION_COMPILE_FAILED",
      "CALCULATION_QUARANTINED",
    ] as const) {
      expect(classOfEntityCode(code)).toBe("computed");
    }
  });

  test("SOURCE_MISSING maps to source", () => {
    expect(classOfEntityCode("SOURCE_MISSING")).toBe("source");
  });

  test("CHECK_MATCHED maps to checks, never to the red hard stale default", () => {
    expect(classOfEntityCode("CHECK_MATCHED")).toBe("checks");
    expect(colorOfEntityClass(classOfEntityCode("CHECK_MATCHED"))).toBe("orange");
  });

  test("REPOSITORY_SHARED maps to repository, orange, never to the red hard stale default", () => {
    expect(classOfEntityCode("REPOSITORY_SHARED")).toBe("repository");
    expect(colorOfEntityClass(classOfEntityCode("REPOSITORY_SHARED"))).toBe("orange");
  });

  test("every other EntityFindingCode (the 19 strict-save codes) maps to stale", () => {
    for (const code of [
      "UNKNOWN_PROPERTY",
      "COMPUTED_PROPERTY",
      "REQUIRED_MISSING",
      "TYPE_MISMATCH",
      "ENUM_MISMATCH",
      "FORMAT_INVALID",
      "LENGTH_OUT_OF_RANGE",
      "PATTERN_MISMATCH",
      "RANGE_OUT_OF_BOUNDS",
      "ARRAY_SIZE",
      "ARRAY_NOT_UNIQUE",
      "OBJECT_SHAPE",
      "UNKNOWN_RELATION",
      "RELATION_SHAPE",
      "RELATION_REQUIRED",
      "RELATION_TARGET_MISSING",
      "TEAM_TARGET_MISSING",
      "TEAM_NOT_ALLOWED",
      "USER_TARGET_MISSING",
    ] as const) {
      expect(classOfEntityCode(code)).toBe("stale");
    }
  });
});

describe("colorOfEntityClass", () => {
  test("stale is red (HARD on the entity's next save); every soft report-only class is orange", () => {
    expect(colorOfEntityClass("stale")).toBe("red");
    for (const entityClass of ENTITY_ERROR_CLASSES.filter((c) => c !== "stale" && c !== "source")) {
      expect(colorOfEntityClass(entityClass)).toBe("orange");
    }
  });

  test("source is gray (an optional reference's absence, not a defect)", () => {
    expect(colorOfEntityClass("source")).toBe("gray");
  });
});

describe("countByEntityClass", () => {
  test("classifies entity and blueprint findings, counts every saved-query diagnostic as queries, every mapping finding or drift as mappings and every rule row as rules", () => {
    const report = entityErrorsReport({
      entities: [
        {
          id: 1,
          blueprintId: 1,
          blueprint: "service",
          blueprintTitle: "Service",
          identifier: "checkout",
          title: "Checkout",
          team: [],
          findings: [
            { code: "REQUIRED_MISSING", field: "properties.name", message: "m" },
            { code: "OWNERSHIP_UNRESOLVED", field: "team", message: "m" },
            { code: "SOURCE_MISSING", field: "source", message: "m" },
            { code: "CHECK_MATCHED", field: "A check", message: "m" },
            { code: "REPOSITORY_SHARED", field: "properties.repository", message: "m" },
          ],
        },
      ],
      blueprints: [
        {
          id: 2,
          identifier: "team",
          title: "Team",
          findings: [{ code: "CALCULATION_COMPILE_FAILED", field: "calculationProperties.cost", message: "m" }],
        },
      ],
      savedQueries: [
        {
          id: 3,
          name: "q1",
          visibility: "PRIVATE",
          createdBy: 1,
          check: false,
          query: "MATCH (n) RETURN n",
          diagnostics: [
            { code: "UNKNOWN_LABEL", message: "m" },
            { code: "SYNTAX", message: "m" },
          ],
        },
      ],
      mappings: [
        {
          id: 4,
          name: "m1",
          findings: [{ code: "UNKNOWN_BLUEPRINT", path: "/pairs/0/blueprint", message: "m" }],
          drift: [
            { code: "VOCABULARY_DRIFT", path: "/pairs/0/rules/1", message: "m" },
            { code: "REGISTRY_KEY_MISSING", path: "/pairs/0/rules/2/backstage/label", message: "m" },
          ],
        },
      ],
      rules: [
        { key: "ADR-0001", name: "n", status: "ACTIVE", url: "https://adr.example/1", scopeHealth: "SCOPE_EMPTY" },
        { key: "ADR-0002", name: "n", status: "ACTIVE", url: "https://adr.example/2", scopeHealth: "SCOPE_INVALID" },
      ],
    });

    expect(countByEntityClass(report)).toEqual({
      stale: 1,
      ownership: 1,
      computed: 1,
      queries: 2,
      source: 1,
      mappings: 3,
      rules: 2,
      checks: 1,
      repository: 1,
    });
  });

  test("an all-clear report counts zero in every class", () => {
    expect(countByEntityClass(entityErrorsReport())).toEqual({
      stale: 0,
      ownership: 0,
      computed: 0,
      queries: 0,
      source: 0,
      mappings: 0,
      rules: 0,
      checks: 0,
      repository: 0,
    });
  });
});

describe("effectiveEntityErrorClasses", () => {
  const before = ENTITY_ERROR_CLASSES.filter((c) => c !== "repository");

  test("a list with no record of known classes knew every class before 2.68.0: the new one is shown, a hidden one stays hidden", () => {
    const shown = before.filter((c) => c !== "source");
    expect(effectiveEntityErrorClasses(shown, null)).toEqual([...shown, "repository"]);
  });

  test("a list that records every class it knew keeps a hidden class hidden, the new one included", () => {
    const shown = before.filter((c) => c !== "source");
    expect(effectiveEntityErrorClasses(shown, [...ENTITY_ERROR_CLASSES])).toEqual(shown);
  });

  test("an unknown class already in the list is not added twice", () => {
    expect(effectiveEntityErrorClasses([...ENTITY_ERROR_CLASSES], null)).toEqual([...ENTITY_ERROR_CLASSES]);
  });
});
