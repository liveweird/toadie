import { describe, expect, test } from "vitest";
import { blueprintResponse, entityVersion } from "../test/fixtures";
import {
  describeVersion,
  diffVersions,
  versionDocumentJson,
  type FieldDiff,
  type VersionContent,
} from "./entityVersionDiff";

const blueprint = blueprintResponse({
  schema: {
    properties: {
      tier: { type: "number", title: "Tier" },
      language: { type: "string", title: "Language", enum: ["kotlin", "go"] },
      notes: { type: "string", title: "Notes", format: "markdown" },
      tags: { type: "array", title: "Tags", items: { type: "string" } },
      links: { type: "object", title: "Links" },
      active: { type: "boolean", title: "Active" },
      oneLiner: { type: "string", title: "One liner" },
    },
    required: [],
  },
  relations: {
    domain: { target: "domain", title: "Domain", many: false, required: false },
    depends: { target: "service", title: "Depends on", many: true, required: false },
  },
});

function content(overrides: Partial<VersionContent> = {}): VersionContent {
  const { identifier, title, icon, team, properties, relations } = entityVersion();
  return { identifier, title, icon, team, properties, relations, ...overrides };
}

const field = (fields: FieldDiff[], path: string): FieldDiff => {
  const found = fields.find((f) => f.path === path);
  if (!found) throw new Error(`no row for ${path}`);
  return found;
};

describe("diffVersions: statuses", () => {
  test("identical content is all unchanged, and a field unset on both sides has no row", () => {
    const same = content({ properties: { tier: 1 } });
    const { fields, counts } = diffVersions(same, same, blueprint);
    expect(fields.map((f) => f.path)).toEqual(["identifier", "title", "properties.tier"]);
    expect(counts).toEqual({ added: 0, removed: 0, changed: 0, unchanged: 3 });
  });

  test("added, removed and changed, with only absent and null meaning not set", () => {
    const before = content({ icon: "box", properties: { tier: 1, active: false, notes: "" } });
    const after = content({ title: "Checkout 2", properties: { tier: 2, active: null, language: "go", notes: "x" } });
    const { fields } = diffVersions(before, after, blueprint);
    expect(field(fields, "title").status).toBe("changed");
    expect(field(fields, "icon").status).toBe("removed");
    expect(field(fields, "properties.tier").status).toBe("changed");
    // null is "not set": false (a value) became unset
    expect(field(fields, "properties.active").status).toBe("removed");
    expect(field(fields, "properties.language").status).toBe("added");
    // "" is a value, not unset
    expect(field(fields, "properties.notes").status).toBe("changed");
  });

  test("empty values are values: [] , {} , 0 and false count against absence", () => {
    const { fields } = diffVersions(
      content({ properties: {} }),
      content({ properties: { tags: [], links: {}, tier: 0, active: false } }),
      blueprint,
    );
    for (const id of ["tags", "links", "tier", "active"]) expect(field(fields, `properties.${id}`).status).toBe("added");
  });

  test("object key order is irrelevant, array order is not", () => {
    const a = content({ properties: { links: { a: 1, b: { c: 2, d: 3 } }, tags: ["x", "y"] } });
    const b = content({ properties: { links: { b: { d: 3, c: 2 }, a: 1 }, tags: ["y", "x"] } });
    const { fields } = diffVersions(a, b, blueprint);
    expect(field(fields, "properties.links").status).toBe("unchanged");
    expect(field(fields, "properties.tags").status).toBe("changed");
  });
});

describe("diffVersions: groups and order", () => {
  test("Basics, Properties in schema order, undeclared keys alphabetically after them, Relations, Team", () => {
    const a = content({
      properties: { zeta: 1, language: "go", tier: 1, alpha: 2 },
      relations: { depends: ["a"], old: "x", domain: "d" },
      team: "payments",
    });
    const { fields } = diffVersions(a, a, blueprint);
    expect(fields.map((f) => f.path)).toEqual([
      "identifier",
      "title",
      "properties.tier",
      "properties.language",
      "properties.alpha",
      "properties.zeta",
      "relations.domain",
      "relations.depends",
      "relations.old",
      "team",
    ]);
    expect(field(fields, "properties.alpha").declared).toBe(false);
    expect(field(fields, "properties.tier").declared).toBe(true);
    expect(field(fields, "relations.old").declared).toBe(false);
  });

  test("a key the blueprint no longer declares is still compared by its stored shape", () => {
    const { fields } = diffVersions(
      content({ properties: { legacy: { a: 1 } } }),
      content({ properties: { legacy: { a: 2 } } }),
      blueprint,
    );
    const legacy = field(fields, "properties.legacy");
    expect(legacy.declared).toBe(false);
    expect(legacy.status).toBe("changed");
    expect(legacy.presentation.kind).toBe("json");
  });
});

describe("diffVersions: how a value is shown", () => {
  test("a short single-line string, a number and a boolean are compared as exact values", () => {
    const { fields } = diffVersions(
      content({ properties: { language: "kotlin", tier: 1, active: true } }),
      content({ properties: { language: "go", tier: 2, active: false } }),
      blueprint,
    );
    expect(field(fields, "properties.language").presentation).toEqual({ kind: "scalar", before: "kotlin", after: "go" });
    expect(field(fields, "properties.tier").presentation).toEqual({ kind: "scalar", before: 1, after: 2 });
    expect(field(fields, "properties.active").presentation).toEqual({ kind: "scalar", before: true, after: false });
  });

  test("a string of another type than the number it replaced is not shown as the same text", () => {
    const { fields } = diffVersions(content({ properties: { tier: 1 } }), content({ properties: { tier: "1" } }), blueprint);
    expect(field(fields, "properties.tier").presentation.kind).toBe("json");
  });

  test("document text (a markdown format), a line break or over 200 characters is compared by lines", () => {
    const long = "x".repeat(201);
    const { fields } = diffVersions(
      content({ properties: { notes: "one", oneLiner: "a\nb", language: long } }),
      content({ properties: { notes: "two", oneLiner: "a\nc", language: `${long}y` } }),
      blueprint,
    );
    for (const id of ["notes", "oneLiner", "language"]) {
      const presentation = field(fields, `properties.${id}`).presentation;
      expect(presentation.kind).toBe("text");
    }
    const notes = field(fields, "properties.notes").presentation;
    expect(notes.kind === "text" && notes.diff?.kind).toBe("detailed");
    const oneLiner = field(fields, "properties.oneLiner").presentation;
    expect(oneLiner.kind === "text" && oneLiner.diff?.kind === "detailed" && oneLiner.diff.lines.map((l) => l.kind)).toEqual([
      "same",
      "removed",
      "added",
    ]);
  });

  test("a property with a spec is document text even when it is one short line", () => {
    const spec = blueprintResponse({
      schema: { properties: { definition: { type: "string", spec: "open-api" } }, required: [] },
    });
    const { fields } = diffVersions(
      content({ properties: { definition: "a" } }),
      content({ properties: { definition: "b" } }),
      spec,
    );
    expect(field(fields, "properties.definition").presentation.kind).toBe("text");
  });

  test("a list of scalars marks the removed members on the older side and the added on the newer", () => {
    const { fields } = diffVersions(
      content({ properties: { tags: ["a", "b", "c"] } }),
      content({ properties: { tags: ["c", "d", "a"] } }),
      blueprint,
    );
    const presentation = field(fields, "properties.tags").presentation;
    expect(presentation).toEqual({
      kind: "list",
      before: [
        { value: "a", marked: false },
        { value: "b", marked: true },
        { value: "c", marked: false },
      ],
      after: [
        { value: "c", marked: false },
        { value: "d", marked: true },
        { value: "a", marked: false },
      ],
      reorderOnly: false,
    });
  });

  test("a list holding the same members in another order says so", () => {
    const { fields } = diffVersions(
      content({ properties: { tags: ["a", "b"] } }),
      content({ properties: { tags: ["b", "a"] } }),
      blueprint,
    );
    const presentation = field(fields, "properties.tags").presentation;
    expect(presentation.kind === "list" && presentation.reorderOnly).toBe(true);
  });

  test("a list is a multiset: a duplicate counts", () => {
    const { fields } = diffVersions(
      content({ properties: { tags: ["a", "a"] } }),
      content({ properties: { tags: ["a"] } }),
      blueprint,
    );
    const presentation = field(fields, "properties.tags").presentation;
    expect(presentation.kind === "list" && presentation.before?.map((e) => e.marked)).toEqual([false, true]);
    expect(presentation.kind === "list" && presentation.reorderOnly).toBe(false);
  });

  test("an object, an array holding an object and a list above 100 items compare as canonical JSON text", () => {
    const many = Array.from({ length: 101 }, (_, i) => `t${i}`);
    const { fields } = diffVersions(
      content({ properties: { links: { b: 1, a: [1] }, tags: many } }),
      content({ properties: { links: { b: 2, a: [1] }, tags: [...many.slice(1), "z"] } }),
      blueprint,
    );
    const links = field(fields, "properties.links").presentation;
    expect(links.kind).toBe("json");
    expect(links.kind === "json" && links.before).toBe('{\n  "a": [\n    1\n  ],\n  "b": 1\n}');
    expect(field(fields, "properties.tags").presentation.kind).toBe("json");
    const objects = diffVersions(content({ properties: { tags: [{ a: 1 }] } }), content({ properties: { tags: [{ a: 2 }] } }), blueprint);
    expect(field(objects.fields, "properties.tags").presentation.kind).toBe("json");
  });

  test("different shapes on the two sides compare as JSON text", () => {
    const { fields } = diffVersions(content({ properties: { links: "x" } }), content({ properties: { links: { a: 1 } } }), blueprint);
    expect(field(fields, "properties.links").presentation.kind).toBe("json");
  });

  test("a value only on one side is shown by its own shape, with no line diff", () => {
    const { fields } = diffVersions(
      content({ properties: {} }),
      content({ properties: { notes: "text", tags: ["a"], links: { a: 1 } } }),
      blueprint,
    );
    expect(field(fields, "properties.notes").presentation).toEqual({ kind: "text", after: "text" });
    expect(field(fields, "properties.tags").presentation).toEqual({
      kind: "list",
      after: [{ value: "a", marked: false }],
      reorderOnly: false,
    });
    expect(field(fields, "properties.links").presentation.kind).toBe("json");
  });

  test("a document above the line-diff limits falls back to two complete panes", () => {
    const big = Array.from({ length: 2_100 }, (_, i) => `line ${i}`).join("\n");
    const { fields } = diffVersions(
      content({ properties: { notes: big } }),
      content({ properties: { notes: `${big}\nmore` } }),
      blueprint,
    );
    const notes = field(fields, "properties.notes").presentation;
    expect(notes.kind === "text" && notes.diff?.kind).toBe("fallback");
  });
});

describe("diffVersions: team and relations", () => {
  test("a string and a one-item list are the same value written differently, still a change", () => {
    const { fields } = diffVersions(content({ team: "payments" }), content({ team: ["payments"] }), blueprint);
    const team = field(fields, "team");
    expect(team.status).toBe("changed");
    expect(team.reshaped).toBe(true);
    expect(team.presentation.kind === "list" && team.presentation.reorderOnly).toBe(true);
  });

  test("a string against a list that also differs in members is a plain change, not 'written differently'", () => {
    const { fields } = diffVersions(content({ team: "payments" }), content({ team: ["payments", "billing"] }), blueprint);
    const team = field(fields, "team");
    expect(team.status).toBe("changed");
    expect(team.reshaped).toBe(false);
    expect(team.presentation.kind === "list" && team.presentation.reorderOnly).toBe(false);
  });

  test("a relation reshaped by a `many` flip reads the same way, and a real change shows the members", () => {
    const { fields } = diffVersions(
      content({ relations: { domain: "commerce", depends: ["a"] } }),
      content({ relations: { domain: ["commerce"], depends: ["a", "b"] } }),
      blueprint,
    );
    expect(field(fields, "relations.domain").reshaped).toBe(true);
    const depends = field(fields, "relations.depends");
    expect(depends.reshaped).toBe(false);
    expect(depends.presentation.kind === "list" && depends.presentation.after?.map((e) => e.marked)).toEqual([false, true]);
  });

  test("a string team that is replaced by another is a plain value change", () => {
    const { fields } = diffVersions(content({ team: "a" }), content({ team: "b" }), blueprint);
    expect(field(fields, "team").presentation).toEqual({ kind: "scalar", before: "a", after: "b" });
    expect(field(fields, "team").reshaped).toBe(false);
  });
});

describe("describeVersion and versionDocumentJson", () => {
  test("a single version lists its own set fields as unchanged rows", () => {
    const fields = describeVersion(content({ properties: { tier: 3 }, team: ["a", "b"] }), blueprint);
    expect(fields.map((f) => [f.path, f.status])).toEqual([
      ["identifier", "unchanged"],
      ["title", "unchanged"],
      ["properties.tier", "unchanged"],
      ["team", "unchanged"],
    ]);
    expect(field(fields, "properties.tier").presentation).toEqual({ kind: "scalar", before: 3, after: 3 });
  });

  test("the whole-entity JSON has a stable key order, sorted nested keys and no unset field", () => {
    const text = versionDocumentJson(content({ properties: { b: 1, a: { z: 1, y: 2 } }, relations: { r: "x" } }));
    expect(text).toBe(
      JSON.stringify(
        { identifier: "checkout", title: "Checkout", properties: { a: { y: 2, z: 1 }, b: 1 }, relations: { r: "x" } },
        null,
        2,
      ),
    );
    expect(versionDocumentJson(content({ icon: "box", team: "t" }))).toContain('"icon": "box"');
  });
});

describe("diffVersions: odd keys and look-alike text", () => {
  test("a property id such as constructor or __proto__ never reads an inherited value", () => {
    const odd = blueprintResponse({
      schema: { properties: { constructor: { type: "string" as const, title: "Constructor" }, toString: { type: "string" as const, title: "To string" } }, required: [] },
    });
    const { fields } = diffVersions(content({ properties: {} }), content({ properties: { constructor: "x" } }), odd);
    expect(field(fields, "properties.constructor").status).toBe("added");
    // toString is declared but set on neither side: no row, and no function leaks in as a value.
    expect(fields.some((f) => f.path === "properties.toString")).toBe(false);
  });

  test("a stored key named __proto__ is compared and shown like any other", () => {
    const before = content({ properties: JSON.parse('{"__proto__": "a"}') as Record<string, unknown> });
    const after = content({ properties: JSON.parse('{"__proto__": "b"}') as Record<string, unknown> });
    const { fields } = diffVersions(before, after, blueprint);
    expect(field(fields, "properties.__proto__")).toMatchObject({ status: "changed", declared: false });
    expect(versionDocumentJson(after)).toContain('"__proto__": "b"');
  });

  test("a difference only in edge spaces, tabs or line endings is flagged as look-alike", () => {
    const flagged = (a: Partial<VersionContent>, b: Partial<VersionContent>, path: string) =>
      field(diffVersions(content(a), content(b), blueprint).fields, path).whitespaceOnly;
    expect(flagged({ properties: { oneLiner: "x" } }, { properties: { oneLiner: "x " } }, "properties.oneLiner")).toBe(true);
    expect(flagged({ properties: { notes: "a\r\nb" } }, { properties: { notes: "a\nb" } }, "properties.notes")).toBe(true);
    expect(flagged({ properties: { tags: ["x"] } }, { properties: { tags: [" x"] } }, "properties.tags")).toBe(true);
    // A doubled space inside is visible, a different word is a real change, an unchanged field is not flagged.
    expect(flagged({ properties: { oneLiner: "a  b" } }, { properties: { oneLiner: "a b" } }, "properties.oneLiner")).toBe(false);
    expect(flagged({ properties: { oneLiner: "x" } }, { properties: { oneLiner: "y" } }, "properties.oneLiner")).toBe(false);
    expect(flagged({ properties: { tags: ["a", "b"] } }, { properties: { tags: ["b", "a"] } }, "properties.tags")).toBe(false);
  });
});
