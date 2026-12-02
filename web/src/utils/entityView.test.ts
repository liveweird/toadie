import { describe, expect, test } from "vitest";
import type { PropertyDefinitionWire } from "./entityForm";
import { plainValueText, propertyDisplay, relationValuesOf, unknownPropertyIds } from "./entityView";

const def = (d: PropertyDefinitionWire) => d;

describe("propertyDisplay", () => {
  test.each([
    ["undefined", undefined],
    ["null", null],
    ["a blank string", "  "],
    ["an empty array", []],
    ["an empty object", {}],
  ])("%s is unset", (_name, value) => {
    expect(propertyDisplay(value, def({ type: "string" }))).toEqual({ kind: "unset" });
  });

  test("false and 0 are values, not unset", () => {
    expect(propertyDisplay(false, def({ type: "boolean" }))).toEqual({ kind: "plain", value: false, colors: undefined });
    expect(propertyDisplay(0, def({ type: "number" }))).toEqual({ kind: "plain", value: 0, colors: undefined });
  });

  test("a url string links only through httpLink, with the normalised href", () => {
    expect(propertyDisplay("https://docs.example/a b", def({ type: "string", format: "url" }))).toEqual({
      kind: "links",
      items: [{ text: "https://docs.example/a%20b", link: { href: "https://docs.example/a%20b", host: "docs.example" } }],
    });
  });

  test.each(["javascript:alert(1)", "data:text/html,x", "https:foo", "ftp://x.example/a", "https://u:p@x.example/"])(
    "the url value %s is text with no link",
    (value) => {
      expect(propertyDisplay(value, def({ type: "string", format: "url" }))).toEqual({
        kind: "links",
        items: [{ text: value, link: null }],
      });
    },
  );

  test("an array of urls is one item each, each judged on its own", () => {
    const display = propertyDisplay(
      ["https://a.example/", "javascript:alert(1)"],
      def({ type: "array", items: { type: "string", format: "url" } }),
    );
    expect(display).toMatchObject({ kind: "links" });
    if (display.kind !== "links") return;
    expect(display.items.map((item) => item.link?.href ?? null)).toEqual(["https://a.example/", null]);
  });

  test("a labeled-url shows its display text and links the url through httpLink", () => {
    expect(
      propertyDisplay({ url: "https://a.example/x", displayText: "Runbook" }, def({ type: "object", format: "labeled-url" })),
    ).toEqual({ kind: "links", items: [{ text: "Runbook", link: { href: "https://a.example/x", host: "a.example" } }] });
    expect(
      propertyDisplay({ url: "javascript:alert(1)", displayText: "Click" }, def({ type: "object", format: "labeled-url" })),
    ).toEqual({ kind: "links", items: [{ text: "Click", link: null }] });
  });

  test("a labeled-url of an unexpected shape stays plain", () => {
    expect(propertyDisplay({ nope: 1 }, def({ type: "object", format: "labeled-url" }))).toEqual({
      kind: "plain",
      value: { nope: 1 },
      colors: undefined,
    });
  });

  test("format team, scalar or array, is a list of team names; format user stays plain", () => {
    expect(propertyDisplay("payments", def({ type: "string", format: "team" }))).toEqual({ kind: "teams", values: ["payments"] });
    expect(propertyDisplay(["a", "b"], def({ type: "array", items: { type: "string", format: "team" } }))).toEqual({
      kind: "teams",
      values: ["a", "b"],
    });
    expect(propertyDisplay("ada", def({ type: "string", format: "user" }))).toMatchObject({ kind: "plain" });
  });

  test.each(["yaml", "markdown", "proto"])("format %s is a code block", (format) => {
    expect(propertyDisplay("# x", def({ type: "string", format }))).toEqual({ kind: "code", text: "# x" });
  });

  test("an enum's colours ride along for the badge", () => {
    expect(propertyDisplay("gold", def({ type: "string", enum: ["gold"], enumColors: { gold: "gold" } }))).toEqual({
      kind: "plain",
      value: "gold",
      colors: { gold: "gold" },
    });
  });

  test("a value of the wrong shape for its type falls back to plain", () => {
    expect(propertyDisplay(7, def({ type: "string", format: "url" }))).toMatchObject({ kind: "plain", value: 7 });
    expect(propertyDisplay("x", def({ type: "array", items: { type: "string", format: "url" } }))).toMatchObject({ kind: "plain" });
  });
});

describe("relationValuesOf", () => {
  test("a single relation is one value, a many relation its list, anything else none", () => {
    const entity = { relations: { one: "a", many: ["b", "c", 7, ""], blank: "", nothing: null } };
    expect(relationValuesOf(entity, "one")).toEqual(["a"]);
    expect(relationValuesOf(entity, "many")).toEqual(["b", "c"]);
    expect(relationValuesOf(entity, "blank")).toEqual([]);
    expect(relationValuesOf(entity, "nothing")).toEqual([]);
    expect(relationValuesOf(entity, "missing")).toEqual([]);
  });
});

describe("unknownPropertyIds", () => {
  test("lists stored keys the schema no longer declares, computed ids excluded", () => {
    expect(unknownPropertyIds({ properties: { a: 1, gone: 2, calc: 3 } }, ["a"], new Set(["calc"]))).toEqual(["gone"]);
  });
});

describe("plainValueText", () => {
  test("strings as written, everything else as JSON", () => {
    expect(plainValueText("x")).toBe("x");
    expect(plainValueText(["a", 1])).toBe('["a",1]');
  });
});
