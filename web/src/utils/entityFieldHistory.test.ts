import { describe, expect, test } from "vitest";
import { blueprintResponse, entityVersion, entityVersionSummary } from "../test/fixtures";
import { fieldChangeCounts, fieldChoices, fieldOf, fieldValueView, hasUnreadableField, parseFieldPath, undeclaredFieldPaths, wantsFieldHistoryFocus, FIELD_HISTORY_FOCUS } from "./entityFieldHistory";

const blueprint = blueprintResponse({
  schema: { properties: { language: { type: "string" }, tier: { type: "number" } }, required: [] },
  relations: { owner: { title: "Owner", target: "team", many: false, required: false } },
});

describe("parseFieldPath", () => {
  test("accepts the four envelope fields and properties./relations. with an id, keeping the id whole", () => {
    for (const ok of ["identifier", "title", "icon", "team", "properties.tier", "relations.owner", "properties.a.b.c", "properties.a\"b'{x}ü", "properties. "]) {
      expect(parseFieldPath(ok)).toBe(ok);
    }
    expect(parseFieldPath(`properties.${"a".repeat(200)}`)).not.toBeNull();
  });

  test("refuses everything the server refuses, so no such address sends a request", () => {
    for (const bad of [
      null, "", "foo", "properties", "properties.", "relations.", ".x", "sourceUrl", "Properties.x", "team.x", "identifier.x", "document",
      `properties.${"a".repeat(201)}`, "properties.a\u0000b",
    ]) {
      expect(parseFieldPath(bad)).toBeNull();
    }
  });

  test("fieldOf reads the address and hasUnreadableField tells a bad value from none", () => {
    expect(fieldOf(new URLSearchParams("field=properties.tier&from=1"))).toBe("properties.tier");
    expect(fieldOf(new URLSearchParams("field=nope"))).toBeNull();
    expect(fieldOf(new URLSearchParams(""))).toBeNull();
    expect(hasUnreadableField(new URLSearchParams("field=nope"))).toBe(true);
    expect(hasUnreadableField(new URLSearchParams("field="))).toBe(false);
    expect(hasUnreadableField(new URLSearchParams("from=1"))).toBe(false);
    expect(hasUnreadableField(new URLSearchParams("field=title"))).toBe(false);
  });
});

describe("fieldChoices", () => {
  test("lists the envelope fields, the declared properties and relations, then team, in that order", () => {
    expect(fieldChoices(blueprint, [], null).map((c) => c.path)).toEqual([
      "identifier", "title", "icon", "properties.language", "properties.tier", "relations.owner", "team",
    ]);
  });

  test("adds stored keys the blueprint no longer declares, sorted, and the chosen field when nothing else holds it", () => {
    const choices = fieldChoices(blueprint, ["relations.zeta", "properties.old", "properties.tier"], "properties.gone");
    expect(choices.map((c) => c.path).slice(-4)).toEqual(["team", "properties.old", "relations.zeta", "properties.gone"]);
    expect(choices.filter((c) => c.path === "properties.tier")).toHaveLength(1);
    expect(choices.find((c) => c.path === "relations.zeta")?.group).toBe("relations");
    expect(fieldChoices(blueprint, [], "team").filter((c) => c.path === "team")).toHaveLength(1);
  });

  test("never offers a computed property: only the schema's stored ones", () => {
    const withComputed = blueprintResponse({
      schema: { properties: { tier: { type: "number" } }, required: [] },
      calculationProperties: { double: { title: "Double", type: "number", calculation: ".properties.tier * 2" } },
    });
    expect(fieldChoices(withComputed, [], null).map((c) => c.path)).not.toContain("properties.double");
  });
});

describe("undeclaredFieldPaths", () => {
  test("finds stored keys outside the blueprint across the given versions, own members only", () => {
    const a = entityVersion({ properties: { language: "go", legacy: 1 }, relations: { owner: "t", old: "x" } });
    const b = entityVersion({ properties: { constructor: 1 }, relations: {} });
    expect(undeclaredFieldPaths(blueprint, [a, undefined, b]).sort()).toEqual(["properties.constructor", "properties.legacy", "relations.old"]);
  });
});

describe("fieldValueView", () => {
  const row = (over: Parameters<typeof entityVersionSummary>[0]) => fieldValueView(entityVersionSummary(over));

  test("a version the server could not read is its own view, never 'too long' and never absent", () => {
    expect(row({ fieldUnreadable: true })).toEqual({ kind: "unreadable" });
    expect(row({ fieldUnreadable: true, fieldPresent: true, fieldValueOmitted: true })).toEqual({ kind: "unreadable" });
  });

  test("absent, null, omitted and present are four different things", () => {
    expect(row({ fieldPresent: false })).toEqual({ kind: "absent" });
    expect(row({ fieldPresent: undefined })).toEqual({ kind: "absent" });
    expect(row({ fieldPresent: true, fieldValue: null })).toEqual({ kind: "null" });
    expect(row({ fieldPresent: true, fieldValueOmitted: true })).toEqual({ kind: "omitted" });
    expect(row({ fieldPresent: true, fieldValue: 0 })).toEqual({ kind: "scalar", value: 0 });
    expect(row({ fieldPresent: true, fieldValue: false })).toEqual({ kind: "scalar", value: false });
    expect(row({ fieldPresent: true, fieldValue: "" })).toEqual({ kind: "scalar", value: "" });
  });

  test("text with a line break or over 200 characters is a block; short text a scalar", () => {
    expect(row({ fieldPresent: true, fieldValue: "a\nb" })).toEqual({ kind: "text", text: "a\nb" });
    expect(row({ fieldPresent: true, fieldValue: "x".repeat(201) }).kind).toBe("text");
    expect(row({ fieldPresent: true, fieldValue: "x".repeat(200) }).kind).toBe("scalar");
  });

  test("lists of scalars are members, anything else canonical JSON text", () => {
    expect(row({ fieldPresent: true, fieldValue: ["b", "a"] })).toEqual({ kind: "list", entries: ["b", "a"] });
    expect(row({ fieldPresent: true, fieldValue: { z: 1, a: [2] } })).toEqual({ kind: "json", text: '{\n  "a": [\n    2\n  ],\n  "z": 1\n}' });
    expect(row({ fieldPresent: true, fieldValue: [{ a: 1 }] }).kind).toBe("json");
    expect(row({ fieldPresent: true, fieldValue: Array.from({ length: 101 }, (_, i) => i) }).kind).toBe("json");
  });
});

test("fieldChangeCounts counts only the versions the server marked as changed", () => {
  expect(fieldChangeCounts([{ fieldChanged: true }, { fieldChanged: false }, { fieldChanged: undefined }, { fieldChanged: true }])).toEqual({
    changed: 2,
    total: 4,
    unknown: 1,
  });
  // the oldest version has nothing before it: an unreadable one is not a comparison that failed
  expect(fieldChangeCounts([{ fieldChanged: false }, { fieldChanged: undefined }]).unknown).toBe(0);
});

describe("wantsFieldHistoryFocus", () => {
  test("only the navigation state of an asking click counts", () => {
    expect(wantsFieldHistoryFocus(FIELD_HISTORY_FOCUS)).toBe(true);
    for (const other of [null, undefined, "x", 3, {}, { focusFieldHistory: "yes" }]) expect(wantsFieldHistoryFocus(other)).toBe(false);
  });
});
