import { describe, expect, test } from "vitest";
import { exceedsNestingBudget } from "./ruleInstructionsScan";
import { MAX_TREE_DEPTH } from "./ruleInstructionsTree";

// The parsed depth of N nested bullets is 2N + 2 (root, then list + item per level, then paragraph and text); N quotes is N + 2.
const MAX_BULLETS = (MAX_TREE_DEPTH - 2) / 2;

describe("exceedsNestingBudget", () => {
  test("tracks the parser exactly on plain chains: the cap itself passes, one more level is flagged", () => {
    expect(exceedsNestingBudget(`${"- ".repeat(MAX_BULLETS)}a`)).toBe(false);
    expect(exceedsNestingBudget(`${"- ".repeat(MAX_BULLETS + 1)}a`)).toBe(true);
    expect(exceedsNestingBudget(`${">".repeat(MAX_TREE_DEPTH - 2)}a`)).toBe(false);
    expect(exceedsNestingBudget(`${">".repeat(MAX_TREE_DEPTH - 1)}a`)).toBe(true);
  });

  test("every marker form counts: -, +, *, 1., 1), tabs and mixes", () => {
    for (const unit of ["- ", "+ ", "* ", "1. ", "7) ", "-\t", "> ", ">- ", "1.\t> "]) {
      expect(exceedsNestingBudget(`${unit.repeat(40)}a`)).toBe(true);
    }
  });

  test("indentation nests lists, but only ahead of a list marker", () => {
    expect(exceedsNestingBudget(`${" ".repeat(60)}- a`)).toBe(true);
    expect(exceedsNestingBudget(`${"\t".repeat(15)}- a`)).toBe(true);
    expect(exceedsNestingBudget(`${" ".repeat(3000)}plain text`)).toBe(false);
    expect(exceedsNestingBudget(`${" ".repeat(3000)}`)).toBe(false);
    expect(exceedsNestingBudget("- a\n  - b\n    - c\n      - d\n        - e")).toBe(false);
  });

  test("a deep prefix on any line counts, whatever the line ending", () => {
    const deep = "- ".repeat(30);
    expect(exceedsNestingBudget(`intro\n\n${deep}a`)).toBe(true);
    expect(exceedsNestingBudget(`intro\r\n${deep}a`)).toBe(true);
    expect(exceedsNestingBudget(`intro\r${deep}a`)).toBe(true);
  });

  test("things that only look like markers are not", () => {
    for (const text of ["", "-a -b -c", "--- --- ---", "*emphasis* **strong**", "1.5 2.3", "a > b > c", "-1 +2", "1234567890. ten digits", "a\n\n\n"]) {
      expect(exceedsNestingBudget(`${text}`)).toBe(false);
    }
    expect(exceedsNestingBudget(">".repeat(2) + "\n".repeat(10))).toBe(false);
  });

  test("a lone marker at the end of the input or of a line is a marker", () => {
    expect(exceedsNestingBudget(`${"-\n".repeat(50)}`)).toBe(false);
    expect(exceedsNestingBudget(`${"- ".repeat(30)}-`)).toBe(true);
  });
});
