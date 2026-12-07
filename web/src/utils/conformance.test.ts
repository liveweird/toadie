import { describe, expect, test } from "vitest";
import i18n from "../i18n";
import {
  CONFORMANCE_STATUSES,
  daysUntilDue,
  formatUtcDate,
  freshnessLine,
  httpLink,
  httpsHost,
  isEvidenceUrl,
  overrideInstructions,
  reviewDue,
  scopeHealthText,
  STATUS_COLORS,
  STATUS_LABEL_KEYS,
  TILE_NOT_APPLICABLE_COLOR,
  tileColor,
  verdictChip,
} from "./conformance";

describe("conformance helpers", () => {
  test("every record status has a label, a colour and a place in the worst-first order", () => {
    expect([...CONFORMANCE_STATUSES].sort()).toEqual(Object.keys(STATUS_LABEL_KEYS).sort());
    expect(Object.keys(STATUS_COLORS).sort()).toEqual([...CONFORMANCE_STATUSES].sort());
    expect(CONFORMANCE_STATUSES[0]).toBe("NON_COMPLIANT");
    expect(CONFORMANCE_STATUSES[CONFORMANCE_STATUSES.length - 1]).toBe("COMPLIANT");
  });

  test("NOT_APPLICABLE is the seventh status: between EXEMPT and COMPLIANT in the severity order, dark, in both languages (A-CR-1)", () => {
    const pl = i18n.getFixedT("pl");
    expect(CONFORMANCE_STATUSES).toEqual(["NON_COMPLIANT", "STALE", "UNKNOWN", "ADOPTING", "EXEMPT", "NOT_APPLICABLE", "COMPLIANT"]);
    expect(STATUS_COLORS.NOT_APPLICABLE).toBe("dark");
    expect([i18n.t(STATUS_LABEL_KEYS.NOT_APPLICABLE), pl(STATUS_LABEL_KEYS.NOT_APPLICABLE)]).toEqual(["Not applicable", "Nie dotyczy"]);
  });

  test("a summary tile paints NOT_APPLICABLE with a theme-aware pair, never the badge's dark; the other statuses keep their badge colour", () => {
    expect(tileColor("NOT_APPLICABLE")).toBe(TILE_NOT_APPLICABLE_COLOR);
    expect(TILE_NOT_APPLICABLE_COLOR).toBe("light-dark(var(--mantine-color-dark-6), var(--mantine-color-dark-0))");
    expect(tileColor("NOT_APPLICABLE")).not.toBe(STATUS_COLORS.NOT_APPLICABLE);
    for (const status of CONFORMANCE_STATUSES.filter((s) => s !== "NOT_APPLICABLE")) {
      expect(tileColor(status)).toBe(STATUS_COLORS[status]);
    }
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

  test("the three result statuses read and colour as the vocabulary says, in both languages", () => {
    const pl = i18n.getFixedT("pl");
    expect([STATUS_COLORS.COMPLIANT, STATUS_COLORS.NON_COMPLIANT, STATUS_COLORS.STALE]).toEqual(["teal", "red", "orange"]);
    expect(
      (["COMPLIANT", "NON_COMPLIANT", "STALE"] as const).map((status) => [i18n.t(STATUS_LABEL_KEYS[status]), pl(STATUS_LABEL_KEYS[status])]),
    ).toEqual([
      ["Compliant", "Zgodna"],
      ["Non-compliant", "Niezgodna"],
      ["Stale", "Nieaktualna"],
    ]);
    expect([i18n.t("conformance.mode.MANUAL"), pl("conformance.mode.MANUAL")]).toEqual(["Manual review", "Przegląd ręczny"]);
  });

  test("every verdict reads and colours literally, in both languages; an unknown one reads as itself in gray", () => {
    const pl = i18n.getFixedT("pl");
    expect(verdictChip("PASS", i18n.t)).toEqual({ label: "Passed", color: "teal" });
    expect(verdictChip("FAIL", i18n.t)).toEqual({ label: "Failed", color: "red" });
    expect(verdictChip("NOT_APPLICABLE", i18n.t)).toEqual({ label: "Not applicable", color: "dark" });
    expect(verdictChip("NOT_APPLICABLE", pl as never)).toEqual({ label: "Nie dotyczy", color: "dark" });
    expect(verdictChip("ERROR", i18n.t)).toEqual({ label: "Check error", color: "orange" });
    expect(verdictChip("ERROR", pl as never)).toEqual({ label: "Błąd sprawdzenia", color: "orange" });
    expect(verdictChip("SKIPPED", i18n.t)).toEqual({ label: "SKIPPED", color: "gray" });
    for (const verdict of ["constructor", "__proto__", "toString"]) {
      expect(verdictChip(verdict, i18n.t)).toEqual({ label: verdict, color: "gray" });
    }
  });

  test("an evidence address links only as https without credentials, and shows only its host", () => {
    expect(httpsHost("https://docs.example.com/a/b?token=x")).toBe("docs.example.com");
    expect(httpsHost("https://docs.example.com:8443/a")).toBe("docs.example.com:8443");
    for (const bad of ["http://a.example", "javascript:alert(1)", "https://u:p@a.example", "https://u@a.example", "//a.example", "", "not a url", "https:foo", "https:/foo", "https:example.com/x"]) {
      expect(httpsHost(bad)).toBeNull();
    }
  });

  test("a waiver address links only when the RAW text starts http:// or https://, and only the host is ever shown", () => {
    expect(httpLink("https://hammurabi.example/waivers/7?x=1")).toEqual({ href: "https://hammurabi.example/waivers/7?x=1", host: "hammurabi.example" });
    expect(httpLink("HTTP://hammurabi.example:8080/w")).toEqual({ href: "http://hammurabi.example:8080/w", host: "hammurabi.example:8080" });
    // A bare `new URL` accepts the scheme without slashes (a same-origin relative link as an href): the raw-prefix gate refuses it.
    for (const bad of ["https:foo", "http:/foo", "https:example.com/x", "//a.example", "javascript:alert(1)", " https://a.example", "\u200bhttps://a.example", "https://u:p@a.example", "https://u@a.example", "ftp://a.example", "https://", "", "not a url"]) {
      expect(httpLink(bad), bad).toBeNull();
    }
  });

  test("an invisible character in a waiver address never reaches the href", () => {
    const link = httpLink("https://hammurabi.example/w\u200b/\u202e7");
    expect(link?.host).toBe("hammurabi.example");
    expect(link?.href).toMatch(/^[\x21-\x7e]+$/);
  });

  test("a UTC date renders without a time-zone shift, and anything else reads as itself", () => {
    expect(formatUtcDate("2026-03-10", "en")).toBe("Mar 10, 2026");
    expect(formatUtcDate("2026-03-10", "pl")).toBe("10 mar 2026");
    expect(formatUtcDate("2026-02-30", "en")).toBe("2026-02-30");
    expect(formatUtcDate("soon", "en")).toBe("soon");
  });

  describe("overrideInstructions", () => {
    const rule = {
      overrides: [
        { entity: { blueprint: "Service", identifier: "Checkout" }, mode: "MANUAL" as const, automated: null, manual: { cadenceDays: 30, instructions: "Ask." } },
        { entity: { blueprint: "service", identifier: "billing" }, mode: "AUTOMATED" as const, automated: { checkId: "c", freshnessDays: 3 }, manual: null },
      ],
    };

    test("matches blueprint and identifier case-insensitively", () => {
      expect(overrideInstructions(rule, { blueprint: "SERVICE", identifier: "checkout" })).toBe("Ask.");
    });

    test("folds per code point like PostgreSQL lower(): no contextual final sigma, a dotted capital I is a plain i", () => {
      const named = (blueprint: string, identifier: string) => ({
        overrides: [{ entity: { blueprint, identifier }, mode: "MANUAL" as const, automated: null, manual: { cadenceDays: 1, instructions: "Hit." } }],
      });
      // V8's toLowerCase turns the final capital sigma of ΟΔΟΣ into ς (and so "οδος"); PostgreSQL gives σ ("οδοσ").
      expect(overrideInstructions(named("service", "οδοσ"), { blueprint: "service", identifier: "ΟΔΟΣ" })).toBe("Hit.");
      expect(overrideInstructions(named("service", "ΟΔΟΣ"), { blueprint: "service", identifier: "οδοσ" })).toBe("Hit.");
      expect(overrideInstructions(named("service", "οδος"), { blueprint: "service", identifier: "ΟΔΟΣ" })).toBeNull();
      // `İ` (U+0130) lower-cases to "i" plus a combining dot in JS; the libc fold is a plain "i".
      expect(overrideInstructions(named("service", "istanbul"), { blueprint: "service", identifier: "İSTANBUL" })).toBe("Hit.");
      expect(overrideInstructions(named("service", "İSTANBUL"), { blueprint: "service", identifier: "istanbul" })).toBe("Hit.");
    });

    test("null for an entity no override names, a non-MANUAL override, or a different blueprint", () => {
      expect(overrideInstructions(rule, { blueprint: "service", identifier: "other" })).toBeNull();
      expect(overrideInstructions(rule, { blueprint: "service", identifier: "billing" })).toBeNull();
      expect(overrideInstructions(rule, { blueprint: "api", identifier: "checkout" })).toBeNull();
      expect(overrideInstructions({ overrides: [] }, { blueprint: "service", identifier: "checkout" })).toBeNull();
    });
  });

  test("the form's evidence check mirrors the server: https, plain ASCII, no credentials, at most 2000 characters", () => {
    expect(isEvidenceUrl("https://a.example/x")).toBe(true);
    expect(isEvidenceUrl("http://a.example/x")).toBe(false);
    expect(isEvidenceUrl("https://a.example/zażółć")).toBe(false);
    expect(isEvidenceUrl("https://a.example/a b")).toBe(false);
    expect(isEvidenceUrl("https://u:p@a.example/")).toBe(false);
    expect(isEvidenceUrl(`https://a.example/${"x".repeat(1980)}`)).toBe(true);
    expect(isEvidenceUrl(`https://a.example/${"x".repeat(1990)}`)).toBe(false);
  });

  describe("review due", () => {
    const at = (iso: string) => Date.parse(iso);

    test("daysUntilDue counts UTC calendar days and flips at 00:00 UTC, whatever the viewer's zone", () => {
      expect(daysUntilDue("2026-03-10", at("2026-03-10T00:00:00Z"))).toBe(0);
      expect(daysUntilDue("2026-03-10", at("2026-03-10T23:59:59.999Z"))).toBe(0);
      expect(daysUntilDue("2026-03-10", at("2026-03-11T00:00:00Z"))).toBe(-1);
      expect(daysUntilDue("2026-03-10", at("2026-03-09T23:59:59.999Z"))).toBe(1);
      expect(daysUntilDue("2026-03-10", at("2026-03-01T12:00:00Z"))).toBe(9);
      // Across a month, a leap day and a year end.
      expect(daysUntilDue("2028-03-01", at("2028-02-28T10:00:00Z"))).toBe(2);
      expect(daysUntilDue("2027-01-01", at("2026-12-31T23:00:00Z"))).toBe(1);
    });

    test("daysUntilDue refuses anything that is not a real UTC date", () => {
      for (const bad of ["", "2026-3-10", "2026-02-30", "2026-13-01", "10/03/2026", "2026-03-10T00:00:00Z"]) {
        expect(daysUntilDue(bad, at("2026-03-10T00:00:00Z"))).toBeNull();
      }
    });

    test("the status picks the line first: a STALE row is never 'due today', a fresh one never 'overdue'", () => {
      const t = i18n.t.bind(i18n);
      const now = at("2026-03-10T08:00:00Z");
      expect(reviewDue("STALE", "2026-03-09", t, now)).toEqual({ text: "Review overdue by 1 day", overdue: true });
      expect(reviewDue("STALE", "2026-03-01", t, now)).toEqual({ text: "Review overdue by 9 days", overdue: true });
      // The server's STALE and the viewer's date disagree at the boundary: no count, never "due today".
      expect(reviewDue("STALE", "2026-03-10", t, now)).toEqual({ text: "Review overdue", overdue: true });
      expect(reviewDue("STALE", "2026-03-20", t, now)).toEqual({ text: "Review overdue", overdue: true });
      expect(reviewDue("COMPLIANT", "2026-03-10", t, now)).toEqual({ text: "Review due today", overdue: false });
      expect(reviewDue("COMPLIANT", "2026-03-11", t, now)).toEqual({ text: "Review due in 1 day", overdue: false });
      expect(reviewDue("UNKNOWN", "2026-03-20", t, now)).toEqual({ text: "Review due in 10 days", overdue: false });
      // A clock that runs ahead of the server never turns a non-stale row overdue.
      expect(reviewDue("COMPLIANT", "2026-03-09", t, now)).toEqual({ text: "Review due today", overdue: false });
    });

    test("nothing is said without a due date, for an exempt row or a malformed date", () => {
      const t = i18n.t.bind(i18n);
      expect(reviewDue("UNKNOWN", null, t)).toBeNull();
      expect(reviewDue("EXEMPT", "2026-03-10", t)).toBeNull();
      expect(reviewDue("UNKNOWN", "soon", t)).toBeNull();
    });

    test("the freshness line is chosen by the status first, at and around the instant boundary", () => {
      const t = i18n.t.bind(i18n);
      const now = at("2026-03-10T08:00:00Z");
      const format = (instant: number) => `@${instant - now}`;
      // freshUntil == now is NOT stale (the server's `freshUntil < now` test); one millisecond before it is.
      expect(freshnessLine("COMPLIANT", now, t, format)).toEqual({ text: "Fresh until @0", stale: false });
      expect(freshnessLine("STALE", now - 1, t, format)).toEqual({ text: "Stale since @-1", stale: true });
      // The viewer's clock never flips a row: the status decides, whichever side of `now` the instant is.
      expect(freshnessLine("COMPLIANT", now - 1, t, format)).toEqual({ text: "Fresh until @-1", stale: false });
      expect(freshnessLine("STALE", now + 1, t, format)).toEqual({ text: "Stale since @1", stale: true });
      for (const status of ["NON_COMPLIANT", "ADOPTING", "UNKNOWN"] as const) {
        expect(freshnessLine(status, now, t, format)?.stale).toBe(false);
      }
    });

    test("no freshness line without an instant (nothing has passed or failed yet)", () => {
      const t = i18n.t.bind(i18n);
      expect(freshnessLine("UNKNOWN", null, t, String)).toBeNull();
      expect(freshnessLine("STALE", null, t, String)).toBeNull();
    });

    test("the freshness lines read in Polish", () => {
      const pl = i18n.getFixedT("pl");
      expect(freshnessLine("COMPLIANT", 1, pl as never, () => "X")?.text).toBe("Aktualne do X");
      expect(freshnessLine("STALE", 1, pl as never, () => "X")?.text).toBe("Nieaktualne od X");
    });

    test("the Polish plural forms follow one / few / many", () => {
      const pl = i18n.getFixedT("pl");
      const now = at("2026-03-10T08:00:00Z");
      const text = (due: string) => reviewDue("COMPLIANT", due, pl as never, now)?.text;
      expect(text("2026-03-11")).toBe("Przegląd za 1 dzień");
      expect(text("2026-03-13")).toBe("Przegląd za 3 dni");
      expect(text("2026-03-20")).toBe("Przegląd za 10 dni");
      expect(text("2026-04-01")).toBe("Przegląd za 22 dni");
      expect(text("2026-03-10")).toBe("Przegląd do wykonania dziś");
      expect(reviewDue("STALE", "2026-03-08", pl as never, now)?.text).toBe("Przegląd spóźniony o 2 dni");
    });
  });
});
