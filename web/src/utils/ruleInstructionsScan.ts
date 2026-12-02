import { MAX_TREE_DEPTH } from "./ruleInstructionsTree";

/**
 * The pre-parse screen of the rule-instructions renderer (`components/RuleInstructions.tsx`): a cheap single pass over the
 * text, BEFORE react-markdown sees it, that says whether the document could nest deeper than `MAX_TREE_DEPTH`. The
 * plugin in `ruleInstructionsTree.ts` measures the PARSED tree, but by then micromark has already paid for the nesting —
 * 4000 characters of `-<TAB>` cost about 0.75 s of the main thread (3 s at 4x CPU throttle) before the depth check ran.
 * A document the screen flags is shown as plain pre-wrapped text without ever being parsed; the plugin's check stays as the
 * second wall for what the screen cannot see.
 *
 * It reads only each line's leading container markers (`>`, `-`, `+`, `*`, `1.`, `1)`, in any mix, the way Markdown nests
 * them) and, ahead of a list marker, the indentation that nests lists. Each marker is priced as the tree levels it adds:
 * a quote one, a list item two (the list and the item), indentation two per two columns. The estimate is an upper bound
 * that tracks the parser exactly for plain `- - -` and `>>>` chains, so a false positive (an indented code line that looks
 * like a deep list) only costs the document its formatting, never its text.
 */

/** Tree levels of any line's content: the root, then (below the containers) the paragraph and its text. */
const CONTENT_LEVELS = 2;
const QUOTE_LEVELS = 1;
const LIST_LEVELS = 2;
/** A tab in leading indentation counts as a tab stop of four columns. */
const TAB_STOP = 4;
/** An ordered marker is at most nine digits, then `.` or `)`. */
const MAX_DIGITS = 9;

const TAB = 9;
const LF = 10;
const CR = 13;
const SPACE = 32;

function isBlank(code: number): boolean {
  return code === SPACE || code === TAB;
}

function isLineEnd(code: number): boolean {
  return Number.isNaN(code) || code === LF || code === CR;
}

/** The length of a list marker starting at `i` (`-`, `+`, `*`, `12.`, `3)`), followed by a blank or the end of the line; 0 when there is none. */
function listMarker(text: string, i: number): number {
  const code = text.charCodeAt(i);
  if (code === 0x2d || code === 0x2b || code === 0x2a) {
    const next = text.charCodeAt(i + 1);
    return isBlank(next) || isLineEnd(next) ? 1 : 0;
  }
  let end = i;
  while (end - i < MAX_DIGITS + 1 && text.charCodeAt(end) >= 0x30 && text.charCodeAt(end) <= 0x39) end++;
  if (end === i || end - i > MAX_DIGITS) return 0;
  const dot = text.charCodeAt(end);
  const next = text.charCodeAt(end + 1);
  return (dot === 0x2e || dot === 0x29) && (isBlank(next) || isLineEnd(next)) ? end + 1 - i : 0;
}

/** True when some line's container prefix could nest the tree deeper than `MAX_TREE_DEPTH`. One pass, no allocation. */
export function exceedsNestingBudget(text: string): boolean {
  const n = text.length;
  let i = 0;
  while (i < n) {
    let column = 0;
    while (i < n && isBlank(text.charCodeAt(i))) {
      column += text.charCodeAt(i) === TAB ? TAB_STOP - (column % TAB_STOP) : 1;
      i++;
    }
    let levels = CONTENT_LEVELS;
    let listed = false;
    for (;;) {
      if (text.charCodeAt(i) === 0x3e) {
        levels += QUOTE_LEVELS;
        i++;
      } else {
        const width = listMarker(text, i);
        if (width === 0) break;
        // Indentation only nests when a list marker follows it (an indented line of text is a code block or a continuation).
        if (!listed) levels += LIST_LEVELS * Math.floor(column / 2);
        listed = true;
        levels += LIST_LEVELS;
        i += width;
      }
      if (levels > MAX_TREE_DEPTH) return true;
      while (i < n && isBlank(text.charCodeAt(i))) i++;
    }
    while (i < n && !isLineEnd(text.charCodeAt(i))) i++;
    // A CRLF is one line ending, a lone CR or LF one more: the next iteration starts at the first character after it.
    while (i < n && isLineEnd(text.charCodeAt(i))) i++;
  }
  return false;
}
