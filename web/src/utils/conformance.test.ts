import { describe, expect, test } from "vitest";
import i18n from "../i18n";
import { CONFORMANCE_STATUSES, isHttpUrl, scopeHealthText, STATUS_COLORS, STATUS_LABEL_KEYS } from "./conformance";

describe("conformance helpers", () => {
  test("every record status has a label, a colour and a place in the worst-first order", () => {
    expect([...CONFORMANCE_STATUSES].sort()).toEqual(Object.keys(STATUS_LABEL_KEYS).sort());
    expect(Object.keys(STATUS_COLORS).sort()).toEqual([...CONFORMANCE_STATUSES].sort());
    expect(CONFORMANCE_STATUSES[0]).toBe("NON_COMPLIANT");
    expect(CONFORMANCE_STATUSES[CONFORMANCE_STATUSES.length - 1]).toBe("COMPLIANT");
  });

  test("every server scope-health code reads localized, with its explanation", () => {
    for (const code of ["SCOPE_INVALID", "SCOPE_EMPTY", "SCOPE_TOO_LARGE", "SCOPE_DROPPED", "SCOPE_EVALUATION_FAILED"]) {
      const { label, explain } = scopeHealthText(code, i18n.t);
      expect(label).not.toBe(code);
      expect(explain.length).toBeGreaterThan(0);
    }
  });

  test("a scope-health code this build does not know reads as itself", () => {
    expect(scopeHealthText("SCOPE_FUTURE", i18n.t)).toEqual({ label: "SCOPE_FUTURE", explain: "" });
  });

  test("a scope-health code that names an inherited object member reads as itself", () => {
    for (const code of ["constructor", "__proto__", "toString", "hasOwnProperty"]) {
      expect(scopeHealthText(code, i18n.t)).toEqual({ label: code, explain: "" });
    }
  });

  test("isHttpUrl admits only absolute http(s) addresses", () => {
    expect(isHttpUrl("https://a.example/x")).toBe(true);
    expect(isHttpUrl("http://a.example")).toBe(true);
    expect(isHttpUrl("javascript:alert(1)")).toBe(false);
    expect(isHttpUrl("ftp://a.example")).toBe(false);
    expect(isHttpUrl("//a.example")).toBe(false);
    expect(isHttpUrl("")).toBe(false);
    // Credentials in the address are refused, as the server refuses them.
    expect(isHttpUrl("https://user@a.example/x")).toBe(false);
    expect(isHttpUrl("https://user:secret@a.example/x")).toBe(false);
    expect(isHttpUrl("https://:secret@a.example/x")).toBe(false);
  });
});
