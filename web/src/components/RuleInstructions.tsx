import { lazy, Suspense, useMemo } from "react";
import { Text } from "@mantine/core";
import { loadOptionalChunk } from "../utils/optionalChunk";
import { exceedsNestingBudget } from "../utils/ruleInstructionsScan";
import ErrorBoundary from "./ErrorBoundary";
import LoadingBlock from "./LoadingBlock";

/** The contract's bound on a MANUAL rule's instructions (`CONTRACT.md`): 4000 characters. */
const INSTRUCTIONS_MAX = 4000;

/**
 * The renderer is its own lazy chunk: only a view that shows instructions downloads the Markdown parser. It is an OPTIONAL
 * chunk (`loadOptionalChunk`): a tab loaded before a redeploy whose hashed file is gone does not trigger the global
 * reload-once recovery (that would throw away the open dialog), it shows the plain text below instead.
 */
const RuleInstructionsMarkdown = lazy(() => loadOptionalChunk(() => import("./RuleInstructionsMarkdown")));

/**
 * A MANUAL rule's `instructions`, rendered as hardened Markdown. The text is Markdown authored in Hammurabi, another
 * application: it is untrusted. This wrapper bounds it BEFORE anything parses it — at most 4000 characters (the
 * contract's bound; a well-behaved server never sends more), cut with a visible "…" — so the parse cost is bounded —
 * and screens it for nesting (`exceedsNestingBudget`, one cheap line scan): a document that could nest past the depth cap
 * is shown plain WITHOUT being parsed (micromark pays for hostile nesting before any depth check can run); the renderer (`RuleInstructionsMarkdown.tsx`) allow-lists the elements, shows raw HTML as literal text, bounds the
 * nesting depth and only ever shows `http(s)` links. Every place the SPA shows instructions renders this component and
 * no other. A renderer failure of any kind — the chunk not loading, a throw while rendering — lands in its own error
 * boundary, whose fallback is the old plain pre-wrapped text, so it can never take the dialog or the editor down with it.
 */
export default function RuleInstructions({ text }: { text: string }) {
  const bounded = truncate(text);
  const tooDeep = useMemo(() => exceedsNestingBudget(bounded), [bounded]);
  if (tooDeep) return <PlainInstructions text={bounded} />;
  return (
    <ErrorBoundary key={bounded} fallback={<PlainInstructions text={bounded} />}>
      <Suspense fallback={<LoadingBlock py="xs" />}>
        <RuleInstructionsMarkdown text={bounded} />
      </Suspense>
    </ErrorBoundary>
  );
}

/** The text exactly as written: pre-wrapped, wrapping anywhere, never interpreted. */
function PlainInstructions({ text }: { text: string }) {
  return (
    <Text size="sm" style={{ whiteSpace: "pre-wrap", overflowWrap: "anywhere" }}>
      {text}
    </Text>
  );
}

/** At most `INSTRUCTIONS_MAX` UTF-16 units plus an ellipsis, never splitting a surrogate pair. */
function truncate(text: string): string {
  if (text.length <= INSTRUCTIONS_MAX) return text;
  const cut = text.charCodeAt(INSTRUCTIONS_MAX - 1);
  const end = cut >= 0xd800 && cut <= 0xdbff ? INSTRUCTIONS_MAX - 1 : INSTRUCTIONS_MAX;
  return `${text.slice(0, end)}…`;
}
