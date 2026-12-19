#!/usr/bin/env node
// How long CI takes, and whether it is growing (.claude/docs/testing.md "CI times").
//
//   node ci-times.mjs trend    reads the finished ci.yml runs of the last five weeks through the GitHub API (GITHUB_TOKEN with
//                              actions:read, GITHUB_REPOSITORY), prints one row per job and exits 1 when a job needs attention.
//                              GitHub keeps the run history, so nothing is stored here.
//   node ci-times.mjs tests    lists the slowest test classes of the JUnit XML reports under the given directories.
//
// Both write a markdown report to GITHUB_STEP_SUMMARY when it is set. No dependencies, so no install step.
import { appendFileSync, existsSync, readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

export const WEEKS = 5;
/** A job is slower when its median grew by more than this share AND by more than a minute (a short job's seconds are noise). */
export const GROWTH = 0.2;
export const GROWTH_MINUTES = 1;
/** A job is close to its limit when its slowest tenth of runs uses more than this share of `timeout-minutes`. */
export const LIMIT_SHARE = 0.8;
/** Fewer runs than this say nothing: the same commit varies by minutes between GitHub's machines. */
export const MIN_RUNS = 10;
/** A cancelled run this close to its limit was stopped by it (the recorded times are rounded), not by a newer push. */
const TIMED_OUT_SHARE = 0.95;
/** The newest runs of each week that are read: one page of the API. */
const RUNS_PER_WEEK = 100;
const ATTEMPTS = 4;
const PARALLEL_READS = 8;
const WEEK_MILLIS = 7 * 24 * 60 * 60 * 1000;

export function quantile(values, q) {
  if (values.length === 0) return null;
  const sorted = [...values].sort((a, b) => a - b);
  const position = (sorted.length - 1) * q;
  const low = Math.floor(position);
  const high = Math.ceil(position);
  return sorted[low] + (sorted[high] - sorted[low]) * (position - low);
}

/** `name:` -> `timeout-minutes:` of every job in a workflow file (two-space job keys, the repository's own layout). */
export function jobLimits(source) {
  const limits = new Map();
  const jobs = source.slice(source.search(/^jobs:/m));
  for (const block of jobs.split(/^ {2}(?=[\w-]+:\s*$)/m).slice(1)) {
    const name = /^ {4}name:\s*(.+?)\s*$/m.exec(block)?.[1] ?? /^([\w-]+):/.exec(block)[1];
    const limit = /^ {4}timeout-minutes:\s*(\d+)/m.exec(block)?.[1];
    if (limit) limits.set(name, Number(limit));
  }
  return limits;
}

/**
 * One row per job. `samples` are `{ job, minutes, startedAt, conclusion }`; a successful job counts, and so does one that ran into its
 * time limit (it reports `cancelled`), because leaving it out would hide exactly the runs this check exists for.
 */
export function trend(samples, limits, now) {
  const rows = [];
  for (const job of [...new Set(samples.map((sample) => sample.job))].sort()) {
    const limit = limits.get(job) ?? null;
    const weeks = Array.from({ length: WEEKS }, () => []);
    for (const sample of samples) {
      if (sample.job !== job) continue;
      const timedOut = sample.conclusion === "cancelled" && limit !== null && sample.minutes >= limit * TIMED_OUT_SHARE;
      if (sample.conclusion !== "success" && !timedOut) continue;
      const age = Math.floor((now - sample.startedAt) / WEEK_MILLIS);
      if (age >= 0 && age < WEEKS) weeks[WEEKS - 1 - age].push(sample.minutes);
    }
    const recent = weeks[WEEKS - 1];
    const before = weeks.slice(0, -1).flat();
    const median = quantile(recent, 0.5);
    const baseline = quantile(before, 0.5);
    const slow = quantile(recent, 0.9);
    const warnings = [];
    if (recent.length >= MIN_RUNS && before.length >= MIN_RUNS && median > baseline * (1 + GROWTH) && median - baseline > GROWTH_MINUTES) {
      warnings.push(`${Math.round((median / baseline - 1) * 100)}% slower than in the weeks before`);
    }
    if (recent.length >= MIN_RUNS && limit !== null && slow > limit * LIMIT_SHARE) {
      warnings.push(`its slowest runs use ${Math.round((slow / limit) * 100)}% of the ${limit}-minute limit`);
    }
    rows.push({ job, limit, weekly: weeks.map((week) => quantile(week, 0.5)), runs: recent.length, median, baseline, slow, warnings });
  }
  return rows;
}

/** Job names come from any branch's runs: none may break the table or start a workflow command of its own. */
export const plainName = (name) => name.replace(/[^\w ./()-]/g, "?");

/** The jobs worth a row (a known limit, a minute or more), so that every warning has its row. */
export const reported = (rows) => rows.filter((row) => row.limit !== null && (row.median ?? 0) >= 1);

const minutes = (value) => (value === null ? "-" : value.toFixed(1));

export function trendReport(rows) {
  const lines = [
    "## CI times",
    "",
    "Median minutes per week, oldest first. The last column of weeks is the past seven days.",
    "",
    `| Job | ${Array.from({ length: WEEKS }, (_, i) => (i === WEEKS - 1 ? "This week" : `${WEEKS - 1 - i} wk ago`)).join(" | ")} | Runs | Slowest tenth | Limit | |`,
    `|---|${"---:|".repeat(WEEKS + 3)}---|`,
    ...rows.map(
      (row) =>
        `| ${plainName(row.job)} | ${row.weekly.map(minutes).join(" | ")} | ${row.runs} | ${minutes(row.slow)} | ${row.limit ?? "-"} | ${row.warnings.join("; ")} |`,
    ),
  ];
  return `${lines.join("\n")}\n`;
}

/** The slowest classes of JUnit XML sources; reads the `<testsuite>` attributes only. */
export function testReport(sources, top = 15) {
  const classes = sources.flatMap((source) => {
    const suite = /<testsuite\s([^>]*)>/.exec(source)?.[1];
    if (!suite) return [];
    const attribute = (name) => new RegExp(`(?:^|\\s)${name}="([^"]*)"`).exec(suite)?.[1] ?? "";
    return [{ name: attribute("name").split(".").at(-1), tests: Number(attribute("tests")), seconds: Number(attribute("time")) }];
  });
  const total = classes.reduce((sum, suite) => sum + suite.seconds, 0);
  const tests = classes.reduce((sum, suite) => sum + suite.tests, 0);
  const slowest = [...classes].sort((a, b) => b.seconds - a.seconds).slice(0, top);
  return [
    "## Server test times",
    "",
    `${tests} tests in ${classes.length} classes, ${Math.round(total)} seconds of test time (the test processes run in parallel, so the job waits less).`,
    "",
    "| Class | Tests | Seconds | Share |",
    "|---|---:|---:|---:|",
    ...slowest.map(
      (suite) => `| ${suite.name} | ${suite.tests} | ${suite.seconds.toFixed(1)} | ${total > 0 ? Math.round((suite.seconds / total) * 100) : 0}% |`,
    ),
    "",
  ].join("\n");
}

async function api(path, attempt = 1) {
  const response = await fetch(`https://api.github.com/repos/${process.env.GITHUB_REPOSITORY}/${path}`, {
    headers: { accept: "application/vnd.github+json", authorization: `Bearer ${process.env.GITHUB_TOKEN}` },
    signal: AbortSignal.timeout(30_000),
  }).catch((failure) => ({ ok: false, status: failure.name }));
  // Hundreds of requests: one hiccup must not cost the whole report.
  if (!response.ok && attempt < ATTEMPTS) {
    await new Promise((done) => setTimeout(done, 2_000 * attempt ** 2));
    return api(path, attempt + 1);
  }
  if (!response.ok) throw new Error(`GitHub answered ${response.status} for ${path.split("?")[0]}`);
  return response.json();
}

async function readSamples(now) {
  const samples = [];
  for (let week = 0; week < WEEKS; week++) {
    const day = (millis) => new Date(millis).toISOString().slice(0, 19) + "Z";
    const created = `${day(now - (week + 1) * WEEK_MILLIS)}..${day(now - week * WEEK_MILLIS)}`;
    const { workflow_runs: runs } = await api(
      `actions/workflows/ci.yml/runs?status=completed&per_page=${RUNS_PER_WEEK}&created=${encodeURIComponent(created)}`,
    );
    const readJobs = async (run) => {
      // Every attempt, not only the last: a job that ran into its limit is usually run again, and passes.
      const { jobs } = await api(`actions/runs/${run.id}/jobs?per_page=100&filter=all`);
      for (const job of jobs) {
        if (!job.started_at || !job.completed_at) continue;
        const startedAt = Date.parse(job.started_at);
        samples.push({ job: job.name, startedAt, minutes: (Date.parse(job.completed_at) - startedAt) / 60_000, conclusion: job.conclusion });
      }
    };
    for (let first = 0; first < runs.length; first += PARALLEL_READS) {
      await Promise.all(runs.slice(first, first + PARALLEL_READS).map(readJobs));
    }
  }
  return samples;
}

function publish(report) {
  console.log(report);
  if (process.env.GITHUB_STEP_SUMMARY) appendFileSync(process.env.GITHUB_STEP_SUMMARY, `${report}\n`);
}

async function main([command, ...directories]) {
  if (command === "tests") {
    const files = directories.filter((directory) => existsSync(directory)).flatMap((directory) =>
      readdirSync(directory).filter((file) => file.endsWith(".xml")).map((file) => join(directory, file)),
    );
    publish(testReport(files.map((file) => readFileSync(file, "utf8"))));
    return;
  }
  if (command !== "trend") throw new Error("usage: ci-times.mjs trend | ci-times.mjs tests <directory>...");
  const workflows = join(fileURLToPath(new URL("..", import.meta.url)), "workflows");
  const limits = jobLimits(readFileSync(join(workflows, "ci.yml"), "utf8"));
  // A reusable workflow's job is listed as "<calling job> / <job>".
  for (const [job, limit] of jobLimits(readFileSync(join(workflows, "e2e.yml"), "utf8"))) limits.set(`Browser journeys / ${job}`, limit);
  const now = Date.now();
  let samples;
  try {
    samples = await readSamples(now);
  } catch (failure) {
    // Red as well, but never to be mistaken for a slow job.
    publish("## CI times\n\nThe run history could not be read from GitHub, so nothing was compared. Run this workflow again.\n");
    console.log(`::error title=CI times could not be read::${failure.message.replace(/[\r\n%]/g, " ")}`);
    process.exitCode = 2;
    return;
  }
  const rows = reported(trend(samples, limits, now));
  publish(trendReport(rows));
  const warnings = rows.flatMap((row) => row.warnings.map((warning) => `${plainName(row.job)}: ${warning}`));
  for (const warning of warnings) console.log(`::error title=CI times::${warning}`);
  if (warnings.length > 0) process.exitCode = 1;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) await main(process.argv.slice(2));
