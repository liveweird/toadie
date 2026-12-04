/**
 * The local remark plugin behind the rule-instructions renderer (`components/RuleInstructionsMarkdown.tsx`): our code, run
 * on the PARSED tree before `mdast-util-to-hast` and React ever see it, so it can bound what they would otherwise recurse
 * through. The instructions are untrusted Markdown from another application, capped at 4000 characters — enough for
 * thousands of nested containers (`>>>>…`, `- - - …`), which crash React's commit with a stack overflow.
 *
 * It does five things, all with explicit stacks (never recursion — the point is that a hostile depth cannot overflow ours):
 *  1. measures the depth of the tree and, above `MAX_TREE_DEPTH`, replaces the whole document with ONE paragraph of the
 *     original text, byte for byte (the old plain pre-wrapped rendering, marked `PLAIN_MARK`; `RuleInstructions.tsx` runs
 *     a cheap line scan BEFORE parsing, `utils/ruleInstructionsScan.ts`, so this is the second wall);
 *  2. turns every raw `html` node into literal text (inert, and visible: `Rotate the <service-name>-tls secret` reads as
 *     written instead of losing its tags), as a paragraph when the HTML stood at block level;
 *  3. clamps every image's alt text to `MAX_LABEL` characters with "…", and inside a link label turns hard breaks into
 *     spaces and clamps the label (images counted by what they render: "Image: alt", or "Image") to `MAX_LABEL`
 *     characters with "…", so the DOM and the accessible name stay short whatever the author wrote;
 *  5. removes the bidirectional control characters (`BIDI_CONTROLS`, the very set the server refuses in a rule's text) that the
 *     Markdown parser DECODES out of character references (`&#x202E;`, `&#8238;`, `&rlm;`): the server cannot see them in the
 *     raw text it validates, and a decoded one would reorder what follows it on screen.
 */

/** The deepest tree rendered as Markdown. Real instructions nest a handful of levels (a four-level list is 11 nodes deep); failures start near 900. */
export const MAX_TREE_DEPTH = 24;

/** The longest link label shown, in characters: the label is the author's, the host hint after it is ours. */
export const MAX_LABEL = 120;

/** The `className` the plugin puts on the paragraph that carries the plain-text fallback. */
export const PLAIN_MARK = "ri-plain";

/** The slice of an mdast node this file reads and writes (structural: the real types live in a transitive package). */
interface TreeNode {
  type: string;
  value?: string;
  alt?: string | null;
  title?: string | null;
  url?: string;
  children?: TreeNode[];
  data?: { hProperties?: Record<string, unknown>; hChildren?: TreeNode[] };
}

/** Parents whose children are inline: raw HTML inside them is a text run, anywhere else it is a block of its own. */
const PHRASING_PARENTS = new Set(["paragraph", "heading", "emphasis", "strong", "delete", "link", "linkReference", "tableCell"]);

/**
 * One paragraph of exactly `text`. The mdast `text` node would be trimmed line by line on its way to hast (indentation
 * under a deep quote lost), so the paragraph carries its hast child itself (`data.hChildren`), which is taken verbatim.
 */
function plainParagraph(text: string): TreeNode {
  return {
    type: "paragraph",
    children: [],
    data: { hProperties: { className: [PLAIN_MARK] }, hChildren: [{ type: "text", value: text }] },
  };
}

interface Walked {
  maxDepth: number;
  /** Every node visited, for the text sweep. */
  all: TreeNode[];
  htmls: Array<{ node: TreeNode; parent: TreeNode }>;
  links: TreeNode[];
  images: TreeNode[];
}

/** One iterative pass: the depth, and the nodes to rewrite. Stops as soon as the depth cap is passed. */
function walk(root: TreeNode): Walked {
  const walked: Walked = { maxDepth: 0, all: [], htmls: [], links: [], images: [] };
  const stack: Array<{ node: TreeNode; parent: TreeNode | null; depth: number }> = [{ node: root, parent: null, depth: 0 }];
  for (let item = stack.pop(); item !== undefined; item = stack.pop()) {
    const { node, parent, depth } = item;
    walked.maxDepth = Math.max(walked.maxDepth, depth);
    if (walked.maxDepth > MAX_TREE_DEPTH) break;
    walked.all.push(node);
    if (node.type === "html" && parent !== null) walked.htmls.push({ node, parent });
    else if (node.type === "link" || node.type === "linkReference") walked.links.push(node);
    else if (node.type === "image" || node.type === "imageReference") walked.images.push(node);
    for (const child of node.children ?? []) stack.push({ node: child, parent: node, depth: depth + 1 });
  }
  return walked;
}

/** Every descendant of `node` in document order (iteratively), `node` itself excluded. */
function descendants(node: TreeNode): TreeNode[] {
  const out: TreeNode[] = [];
  const stack = [...(node.children ?? [])].reverse();
  for (let next = stack.pop(); next !== undefined; next = stack.pop()) {
    out.push(next);
    const kids = next.children ?? [];
    for (let i = kids.length - 1; i >= 0; i--) stack.push(kids[i] as TreeNode);
  }
  return out;
}

/** What an image renders as in the SPA's English strings ("Image: alt" / "Image"): the length a label is measured by. */
const IMAGE_PREFIX = "Image: ".length;
const IMAGE_PLACEHOLDER = "Image".length;

/** At most `max` UTF-16 units plus an ellipsis, never splitting a surrogate pair; shorter text is returned as it is. */
function clamp(text: string, max: number): string {
  if (text.length <= max) return text;
  const cut = text.charCodeAt(max - 1);
  const end = cut >= 0xd800 && cut <= 0xdbff ? max - 1 : max;
  return `${text.slice(0, end)}…`;
}

function isImage(node: TreeNode): boolean {
  return node.type === "image" || node.type === "imageReference";
}

/** The label's text, images contributing their alt (already clamped). */
function labelText(nodes: TreeNode[]): string {
  return nodes.map((n) => (n.type === "text" || n.type === "inlineCode" ? (n.value ?? "") : isImage(n) ? (n.alt ?? "") : "")).join("");
}

/** The label's length as rendered: an image is "Image: alt", or "Image" with no alt, so a stack of empty images counts too. */
function labelLength(nodes: TreeNode[]): number {
  let length = 0;
  for (const n of nodes) {
    if (n.type === "text" || n.type === "inlineCode") length += (n.value ?? "").length;
    else if (isImage(n)) length += (n.alt ?? "").trim() === "" ? IMAGE_PLACEHOLDER : IMAGE_PREFIX + (n.alt ?? "").length;
  }
  return length;
}

/** A link label on one short line: hard breaks become spaces, and a long label is flattened to plain text and cut. */
function tidyLabel(link: TreeNode): void {
  const inside = descendants(link);
  for (const node of inside) {
    if (node.type === "break") {
      node.type = "text";
      node.value = " ";
    }
  }
  if (labelLength(inside) > MAX_LABEL) {
    const text = labelText(inside);
    link.children = [{ type: "text", value: text.length > MAX_LABEL ? clamp(text, MAX_LABEL) : `${text}…` }];
  }
}

/** Raw HTML becomes literal text: a text run inside inline content, a paragraph at block level. */
function literalHtml({ node, parent }: { node: TreeNode; parent: TreeNode }): void {
  const value = node.value ?? "";
  if (PHRASING_PARENTS.has(parent.type)) {
    node.type = "text";
  } else {
    node.type = "paragraph";
    node.children = [{ type: "text", value }];
    delete node.value;
  }
}

/**
 * The 14 bidirectional control code points a rule's text must not carry (`hasBidiControl` on the server, `BIDI_CONTROLS`): the
 * Arabic letter mark U+061C, the two directional marks U+200E/U+200F, the line and paragraph separators U+2028/U+2029, the
 * embeddings and overrides U+202A–U+202E and the isolates U+2066–U+2069.
 */
const BIDI_CONTROLS = /[\u061C\u200E\u200F\u2028\u2029\u202A-\u202E\u2066-\u2069]/g;

/** `text` without its bidirectional controls. */
function stripBidi(text: string): string {
  return text.replace(BIDI_CONTROLS, "");
}

/** Strips every string a node can render or link to (its text, alt, title and url): the decoded form of a character reference. */
function stripNodeBidi(node: TreeNode): void {
  if (typeof node.value === "string") node.value = stripBidi(node.value);
  if (typeof node.alt === "string") node.alt = stripBidi(node.alt);
  if (typeof node.title === "string") node.title = stripBidi(node.title);
  if (typeof node.url === "string") node.url = stripBidi(node.url);
}

/** The remark plugin: `remarkPlugins={[ruleInstructionsPlugin]}`. */
export function ruleInstructionsPlugin() {
  return (tree: TreeNode, file: unknown): void => {
    const walked = walk(tree);
    if (walked.maxDepth > MAX_TREE_DEPTH) {
      tree.children = [plainParagraph(stripBidi(String(file)))];
      return;
    }
    // First, before any rewrite measures or copies a text: what is decoded here is what the reader would see.
    walked.all.forEach(stripNodeBidi);
    walked.htmls.forEach(literalHtml);
    // Images first: a link label is measured with its images' (already clamped) alts.
    for (const image of walked.images) if (typeof image.alt === "string") image.alt = clamp(image.alt, MAX_LABEL);
    walked.links.forEach(tidyLabel);
  };
}
