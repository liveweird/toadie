import { describe, expect, test } from "vitest";
import { entityVersionSummary } from "../test/fixtures";
import { resolveComparison, timelineRows, versionRangeOf } from "./entityVersions";

const none = { from: null, to: null };

describe("versionRangeOf", () => {
  test("reads positive whole numbers and ignores everything else", () => {
    expect(versionRangeOf(new URLSearchParams("from=3&to=7"))).toEqual({ from: 3, to: 7 });
    expect(versionRangeOf(new URLSearchParams("from=0&to=-2"))).toEqual(none);
    expect(versionRangeOf(new URLSearchParams("from=1.5&to=abc"))).toEqual(none);
    expect(versionRangeOf(new URLSearchParams("from=03&to= 4"))).toEqual(none);
    expect(versionRangeOf(new URLSearchParams("from=1e3&to=99999999999"))).toEqual(none);
    expect(versionRangeOf(new URLSearchParams("from=2147483647"))).toEqual({ from: 2147483647, to: null });
    expect(versionRangeOf(new URLSearchParams("from=2147483648"))).toEqual(none);
    expect(versionRangeOf(new URLSearchParams(""))).toEqual(none);
  });
});

describe("resolveComparison", () => {
  const stored = [7, 6, 4, 3, 1];

  test("no numbers: the newest against the one before it, skipping a gap", () => {
    expect(resolveComparison(stored, none)).toEqual({ older: 6, newer: 7, missing: [] });
    expect(resolveComparison([9, 7], none)).toEqual({ older: 7, newer: 9, missing: [] });
  });

  test("to alone: that version against the one before it", () => {
    expect(resolveComparison(stored, { from: null, to: 4 })).toEqual({ older: 3, newer: 4, missing: [] });
    expect(resolveComparison(stored, { from: null, to: 1 })).toEqual({ older: null, newer: 1, missing: [] });
  });

  test("from alone: that version against the newest", () => {
    expect(resolveComparison(stored, { from: 3, to: null })).toEqual({ older: 3, newer: 7, missing: [] });
    // from the newest itself falls back to the default comparison
    expect(resolveComparison(stored, { from: 7, to: null })).toEqual({ older: 6, newer: 7, missing: [] });
  });

  test("both: that pair, swapped when reversed, equal numbers read as to alone", () => {
    expect(resolveComparison(stored, { from: 1, to: 6 })).toEqual({ older: 1, newer: 6, missing: [] });
    expect(resolveComparison(stored, { from: 6, to: 1 })).toEqual({ older: 1, newer: 6, missing: [] });
    expect(resolveComparison(stored, { from: 4, to: 4 })).toEqual({ older: 3, newer: 4, missing: [] });
  });

  test("a number that is not stored is reported and replaced by its side's default", () => {
    expect(resolveComparison(stored, { from: null, to: 5 })).toEqual({ older: 6, newer: 7, missing: [5] });
    expect(resolveComparison(stored, { from: 2, to: 4 })).toEqual({ older: 3, newer: 4, missing: [2] });
    expect(resolveComparison(stored, { from: 2, to: 5 })).toEqual({ older: 6, newer: 7, missing: [2, 5] });
    expect(resolveComparison(stored, { from: 5, to: null })).toEqual({ older: 6, newer: 7, missing: [5] });
  });

  test("one stored version has nothing to compare with; none stored answers nothing", () => {
    expect(resolveComparison([1], none)).toEqual({ older: null, newer: 1, missing: [] });
    expect(resolveComparison([], { from: 2, to: 3 })).toEqual({ older: null, newer: null, missing: [2, 3] });
  });
});

describe("timelineRows", () => {
  const summary = (version: number) => entityVersionSummary({ version });

  test("lists the versions newest first and marks only the newest as current", () => {
    const rows = timelineRows([summary(1), summary(3), summary(2)]);
    expect(rows.map((r) => (r.kind === "version" ? [r.summary.version, r.current, r.previous] : r.kind))).toEqual([
      [3, true, 2],
      [2, false, 1],
      [1, false, null],
    ]);
  });

  test("spells out a deleted run of numbers between two stored versions", () => {
    const rows = timelineRows([summary(7), summary(6), summary(3), summary(2), summary(1)]);
    expect(rows.map((r) => (r.kind === "version" ? r.summary.version : r.kind === "gap" ? `gap ${r.from}-${r.to}` : r.kind))).toEqual([
      7,
      6,
      "gap 4-5",
      3,
      2,
      1,
    ]);
    const single = timelineRows([summary(5), summary(3)]);
    expect(single[1]).toEqual({ kind: "gap", from: 4, to: 4 });
  });

  test("says that versions before the oldest stored one are not stored", () => {
    const rows = timelineRows([summary(12), summary(11)]);
    expect(rows.at(-1)).toEqual({ kind: "start", oldest: 11 });
    expect(timelineRows([summary(2), summary(1)]).some((r) => r.kind === "start")).toBe(false);
  });

  test("an empty list has no rows", () => {
    expect(timelineRows([])).toEqual([]);
  });
});
