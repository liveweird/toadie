import { describe, expect, test } from "vitest";
import { canonicalDocumentJson, canonicalValueJson } from "./canonicalJson";

describe("canonicalJson", () => {
  test("sorts keys at every depth and keeps array order", () => {
    expect(canonicalValueJson({ b: [{ z: 1, a: 2 }], a: 1 })).toBe(JSON.stringify({ a: 1, b: [{ a: 2, z: 1 }] }, null, 2));
  });

  test("a stored key named __proto__ survives as data, at any depth", () => {
    const value = JSON.parse('{"x": {"__proto__": {"deep": 1}}, "__proto__": "top"}') as unknown;
    const text = canonicalValueJson(value);
    expect(text).toContain('"__proto__": "top"');
    expect(text).toContain('"deep": 1');
    expect(JSON.parse(text)).toEqual(value);
  });

  test("a document keeps its identity fields first and a __proto__ key alongside", () => {
    const doc = JSON.parse('{"b": 1, "__proto__": 2, "a": 3}') as Record<string, unknown>;
    expect(canonicalDocumentJson(doc, ["a"])).toBe('{\n  "a": 3,\n  "__proto__": 2,\n  "b": 1\n}');
  });
});
