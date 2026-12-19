import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import { parse } from "yaml";
import { MIN_RUNS, WEEKS, jobLimits, plainName, quantile, reported, testReport, trend, trendReport } from "../../../.github/scripts/ci-times.mjs";

const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "../../..");
const workflow = (name) => readFileSync(resolve(repoRoot, ".github/workflows", name), "utf8");

const NOW = Date.parse("2026-12-19T12:00:00Z");
const DAY = 24 * 60 * 60 * 1000;
const LIMITS = new Map([["Backend", 20]]);
const runs = (count, daysAgo, minutes, conclusion = "success", job = "Backend") =>
  Array.from({ length: count }, () => ({ job, minutes, conclusion, startedAt: NOW - daysAgo * DAY }));
const backend = (samples) => trend(samples, LIMITS, NOW).find((row) => row.job === "Backend");

describe("the CI times check", () => {
  it("interpolates quantiles and has none without values", () => {
    expect(quantile([3, 1, 2], 0.5)).toBe(2);
    expect(quantile([1, 2], 0.5)).toBe(1.5);
    expect(quantile([], 0.5)).toBeNull();
  });

  it("reads every job's limit exactly as a YAML parser does", () => {
    for (const name of ["ci.yml", "e2e.yml"]) {
      const expected = Object.entries(parse(workflow(name)).jobs)
        .filter(([, job]) => job["timeout-minutes"])
        .map(([key, job]) => [job.name ?? key, job["timeout-minutes"]]);
      expect([...jobLimits(workflow(name))]).toEqual(expected);
      expect(expected.length).toBeGreaterThan(0);
    }
  });

  it("is quiet about a steady job", () => {
    const row = backend([...runs(12, 1, 10.5), ...runs(12, 10, 10)]);
    expect(row).toMatchObject({ runs: 12, median: 10.5, baseline: 10, warnings: [] });
    expect(row.weekly).toHaveLength(WEEKS);
    expect(row.weekly.slice(-2)).toEqual([10, 10.5]);
  });

  it("warns when the median grew by more than a fifth and more than a minute", () => {
    expect(backend([...runs(12, 1, 13), ...runs(12, 10, 10)]).warnings).toEqual(["30% slower than in the weeks before"]);
    // Half a minute on a short job is noise, whatever its share.
    expect(backend([...runs(12, 1, 1.5), ...runs(12, 10, 1)]).warnings).toEqual([]);
  });

  it("warns when the slowest runs come close to the limit, timed-out runs included", () => {
    expect(backend([...runs(12, 1, 17), ...runs(12, 10, 17)]).warnings).toEqual(["its slowest runs use 85% of the 20-minute limit"]);
    const timedOut = backend([...runs(12, 1, 12), ...runs(4, 1, 19.9, "cancelled"), ...runs(12, 10, 12)]);
    expect(timedOut.runs).toBe(16);
    expect(timedOut.warnings).toEqual(["its slowest runs use 99% of the 20-minute limit"]);
  });

  it("ignores failed, superseded and older runs, and says nothing about too few", () => {
    expect(backend([...runs(12, 1, 2, "failure"), ...runs(12, 1, 3, "cancelled"), ...runs(12, 50, 5), ...runs(1, 1, 10)]).runs).toBe(1);
    expect(backend([...runs(MIN_RUNS - 1, 1, 19), ...runs(MIN_RUNS, 10, 5)]).warnings).toEqual([]);
  });

  it("gives every warning a row, and keeps a job name from breaking the table or the log", () => {
    const rows = trend([...runs(MIN_RUNS, 1, 9, "success", "No limit"), ...runs(MIN_RUNS, 10, 5, "success", "No limit")], LIMITS, NOW);
    expect(rows[0].warnings).toHaveLength(1);
    expect(reported(rows)).toEqual([]);
    expect(plainName("Browser journeys / e2e")).toBe("Browser journeys / e2e");
    expect(plainName("a|b\n::error::c%0A")).toBe("a?b???error??c?0A");
  });

  it("prints one table row per job", () => {
    const report = trendReport(trend([...runs(12, 1, 13), ...runs(12, 10, 10)], LIMITS, NOW));
    expect(report).toContain("| Backend | - | - | - | 10.0 | 13.0 | 12 | 13.0 | 20 | 30% slower than in the weeks before |");
  });

  it("lists the slowest test classes from their reports", () => {
    const suite = (name, tests, time) => `<?xml version="1.0"?>\n<testsuite name="ch.nokillswit.${name}" tests="${tests}" time="${time}" timestamp="x">`;
    const report = testReport([suite("FastTest", 9, "1.0"), suite("SlowTest", 2, "3.0"), "<other/>"], 1);
    expect(report).toContain("11 tests in 2 classes, 4 seconds of test time");
    expect(report).toContain("| SlowTest | 2 | 3.0 | 75% |");
    expect(report).not.toContain("FastTest");
  });

  it("runs weekly, reads only, and never gates a merge", () => {
    const weekly = parse(workflow("ci-times.yml"));
    expect(Object.keys(weekly.on).sort()).toEqual(["schedule", "workflow_dispatch"]);
    expect(weekly.permissions).toEqual({ contents: "read", actions: "read" });
    const ci = parse(workflow("ci.yml"));
    const step = ci.jobs.backend.steps.find((candidate) => candidate.name === "List the slowest server tests");
    expect(step["continue-on-error"]).toBe(true);
    expect(step.if).toBe("${{ !cancelled() }}");
    expect(workflow("ci.yml")).not.toContain("ci-times.yml");
  });
});
