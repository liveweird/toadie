import { execFileSync } from "node:child_process";
import { existsSync, readFileSync, statSync } from "node:fs";
import { basename, dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";

// The project documentation is read by people AND loaded into every coding session, so its size is a cost: CLAUDE.md is paid by
// every session, web/CLAUDE.md by every session that touches the SPA. Text that only some tasks need belongs in .claude/docs/.
// AGENTS.md has a hard limit instead: Codex reads the first 32 KiB of it by default, so whatever is past that is silently never read.
const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "../../..");
const read = (file) => readFileSync(resolve(repoRoot, file), "utf8");
const tracked = execFileSync("git", ["ls-files", "-co", "--exclude-standard"], { cwd: repoRoot, encoding: "utf8", maxBuffer: 16 * 1024 * 1024 })
  .split("\n")
  .filter(Boolean);

const BUDGETS = { "CLAUDE.md": 24 * 1024, "web/CLAUDE.md": 76 * 1024, "AGENTS.md": 32 * 1024 };
const MAX_LINE = 400;
const projectDocs = tracked.filter((file) => file in BUDGETS || /^\.claude\/docs\/.*\.md$/.test(file));

const normalized = (text) => text.replaceAll("`", "").replace(/\s+/g, " ").trim().toLowerCase();

/** What a pointer may name: a heading, or a rule's bold lead. */
function titlesOf(file) {
  const text = read(file);
  const bold = [...text.matchAll(/\*\*([^*]+)\*\*/g)].map((match) => match[1]);
  return [...text.matchAll(/^#+ (.*)$/gm)].map((match) => match[1]).concat(bold).map(normalized);
}

// `persistence.md` "Entity versions", .claude/docs/security.md "Telemetry", with the comment's line breaks in between.
// The lookbehind starts a match only at the beginning of a path-like run: without it every character of a long token retried the whole run (quadratic, ~2 s).
const POINTER = /(?<![\w./-])(?<doc>[\w./-]*[\w-]\.md)`?\)?,?\s*(?:—\s*)?"(?<title>[\w`$][^"\n]{2,140})"/g;
const FROZEN = [/\/db\/migration\//, /conformance-contract\//, /^web\/src\/changelog\//, /^web\/src\/test\/docs\.test\.js$/];
const SOURCES = /\.(md|kt|kts|ts|tsx|js|mjs|yml|yaml|sh|toml)$/;

// "Bulk change" in `web/CLAUDE.md`, the "Attest dialog" rule of ...
const REVERSED = /"(?<title>[\w`$][^"\n]{2,140})"(?: rule| section)? (?:in|of) `?(?<doc>[\w./-]*[\w-]+\.md)/g;
function pointersIn(file) {
  const text = read(file).replace(/\n[ \t]*(?:\*(?!\*)|\/\/+|#+(?= )|│)?[ \t]*/g, " ");
  return [...text.matchAll(POINTER), ...text.matchAll(REVERSED)].map((match) => match.groups);
}

describe("the project documentation", () => {
  it.each(Object.entries(BUDGETS))("keeps %s within %i bytes: move what only some tasks need to .claude/docs/", (file, budget) => {
    expect(statSync(resolve(repoRoot, file)).size).toBeLessThanOrEqual(budget);
  });

  it("keeps every line short enough to read, to diff and to search", () => {
    const long = [];
    for (const file of projectDocs) {
      let fenced = false;
      for (const [index, line] of read(file).split("\n").entries()) {
        if (line.trimStart().startsWith("```")) fenced = !fenced;
        else if (!fenced && line.length > MAX_LINE && !line.trimStart().startsWith("|")) long.push(`${file}:${index + 1} (${line.length})`);
      }
    }
    expect(projectDocs.length).toBeGreaterThan(20);
    expect(long).toEqual([]);
  });

  it("lists every page file of the frontend guide in its index", () => {
    const index = read("web/CLAUDE.md");
    const pages = tracked.filter((file) => /^\.claude\/docs\/web\/.*\.md$/.test(file));
    expect(pages.length).toBeGreaterThan(0);
    for (const page of pages) expect(index, page).toContain(`(../${page})`);
  });

  it("resolves every relative link, its anchor included", () => {
    // GitHub's anchor: lower case, punctuation dropped, every space a dash.
    const slug = (title) => title.replace(/\[([^\]]*)\]\([^)]*\)/g, "$1").toLowerCase().replace(/[^\p{L}\p{N}\p{M}_ -]/gu, "").trim().replaceAll(" ", "-");
    const dead = [];
    let checked = 0;
    for (const file of tracked.filter((name) => name.endsWith(".md") && !name.startsWith(".claude/skills/") && !FROZEN.some((pattern) => pattern.test(name)))) {
      const text = read(file).replace(/^ *```[\s\S]*?^ *```/gm, "").replace(/`[^`\n]*`(?!\])/g, "");
      for (const [, link] of text.matchAll(/\]\(([^()\s]+)\)/g)) {
        if (/^[a-z]+:/i.test(link)) continue;
        const [path, anchor] = link.split("#");
        const target = path ? resolve(repoRoot, dirname(file), decodeURIComponent(path)) : resolve(repoRoot, file);
        checked += 1;
        const anchors = () => [...readFileSync(target, "utf8").matchAll(/^#+ (.*)$/gm)].map((match) => slug(match[1]));
        if (!existsSync(target) || (anchor && target.endsWith(".md") && !anchors().includes(anchor))) dead.push(`${file}: ${link}`);
      }
    }
    expect(checked).toBeGreaterThan(50);
    expect(dead).toEqual([]);
  });

  it("resolves every pointer that names a document's section", () => {
    const titles = new Map();
    const dead = [];
    let checked = 0;
    for (const file of tracked.filter((name) => SOURCES.test(name) && !FROZEN.some((pattern) => pattern.test(name)))) {
      for (const { doc, title } of pointersIn(file)) {
        const named = doc.replace(/^(\.\.?\/)+/, "");
        const targets = tracked.filter((name) => (named.includes("/") ? name.endsWith(named) : name === named || (basename(name) === named && (name.startsWith(".claude/docs/") || !named.startsWith("CLAUDE")))));
        const wanted = normalized(title).replace(/[.…]+$/, "");
        checked += 1;
        const found = targets.some((target) => {
          if (!titles.has(target)) titles.set(target, titlesOf(target));
          return titles.get(target).some((candidate) => candidate.includes(wanted));
        });
        if (!found) dead.push(`${file}: ${doc} "${title}"`);
      }
    }
    expect(checked).toBeGreaterThan(300);
    expect(dead).toEqual([]);
  });
});
