import { createContext, memo, useContext, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { Anchor, Box, Text, VisuallyHidden } from "@mantine/core";
import { IconExternalLink } from "@tabler/icons-react";
import ReactMarkdown, { type Components } from "react-markdown";
import { useTranslation } from "react-i18next";
import { httpLink } from "../utils/conformance";
import { PLAIN_MARK, ruleInstructionsPlugin } from "../utils/ruleInstructionsTree";
import classes from "../theme.module.css";

/**
 * The hardened Markdown renderer behind `RuleInstructions` (lazy chunk). The only plugin is OUR OWN
 * (`utils/ruleInstructionsTree.ts`), which runs on the parsed tree: it bounds the nesting depth (above the cap the text is
 * shown plain), shows raw HTML as literal text (so no HTML ever becomes an element or an attribute, and tag-shaped words
 * stay readable), and keeps link labels short and single-line. No third-party plugin is used (no `remark-gfm`, no
 * `rehype-raw`), so the parser only ever yields the CommonMark elements below; `skipHtml` stays as a second wall (the
 * plugin leaves no raw node for it to drop), and `allowedElements` + `unwrapDisallowed` keep an unexpected element's text and
 * drop its tag. `img` is in the list ONLY so it reaches the `img` component below, which never emits an `<img>`: an image
 * is a link or text, so nothing is ever fetched. The components set constant inline styles (Mantine style props) but no
 * inline script, `eval` or `dangerouslySetInnerHTML` is involved: react-markdown builds React elements from the syntax tree.
 */
const ALLOWED_ELEMENTS = [
  "p",
  "br",
  "em",
  "strong",
  "code",
  "pre",
  "blockquote",
  "ul",
  "ol",
  "li",
  "h1",
  "h2",
  "h3",
  "h4",
  "h5",
  "h6",
  "a",
  "hr",
  "img",
];

/** A stable list, so a re-render of the parent never builds a new processor's plugin set. */
const REMARK_PLUGINS = [ruleInstructionsPlugin];

/**
 * The only URLs that survive: absolute `http:`/`https:` without credentials, in the parser's normalised form (`httpLink`,
 * the same gate as the ADR link). Everything else — `javascript:`, `data:`, `file:`, `mailto:`, relative and
 * protocol-relative addresses, a leading space or control character — becomes `null`, i.e. no `href`/`src` at all.
 * This runs on the already entity-decoded destination, so an encoded scheme is judged by what it decodes to.
 */
function urlTransform(url: string): string | null {
  return httpLink(url)?.href ?? null;
}

/** Set inside an anchor: a link or an image inside a link's label is its text only, never a second (nested) anchor. */
const InsideLink = createContext(false);

/**
 * Headings sit under the dialog's own title (an `h2`): `#` is an `h3`, and the scale is small and fixed. A hairline under
 * each one keeps `## Verdict` from passing for dialog chrome (the dialog's own labels are plain medium-weight text).
 */
const HEADING_SIZE = { 3: "md", 4: "sm", 5: "sm", 6: "xs" } as const;
function heading(level: 1 | 2 | 3 | 4 | 5 | 6): Components["h1"] {
  const rendered = Math.min(level + 2, 6) as keyof typeof HEADING_SIZE;
  return function Heading({ children }) {
    return (
      <Text
        component={`h${rendered}`}
        fz={HEADING_SIZE[rendered]}
        fw={600}
        mt="xs"
        mb={4}
        pb={2}
        style={{ borderBottom: "1px solid var(--mantine-color-default-border)" }}
      >
        {children}
      </Text>
    );
  };
}

/**
 * An `http(s)` link: new tab, no opener/referrer, and the real host shown after the author's label. The anchor is
 * `dir="ltr"` (it has no direction of its own, so a right-to-left context around it — a U+200F mark, an override, Hebrew
 * letters — would otherwise reorder its label, hint and icon, and even the order of two links), the label is its own
 * inline-block box (`classes.ruleLinkLabel`: a separate bidi paragraph, so nothing inside the label — a stray U+2069, U+2029
 * or unbalanced U+2066 included — can reach the hint; one line, ellipsised, so a long label cannot push the hint out of
 * view), and the host hint is its own `<bdi dir="ltr">` (the waiver note's idiom), so the real host is always painted after
 * the label, left to right, whatever the label holds.
 */
function OutLink({ href, children }: { href: string; children: ReactNode }) {
  const { t } = useTranslation();
  const insideLink = useContext(InsideLink);
  const link = httpLink(href);
  if (link === null || insideLink) return <bdi>{children}</bdi>;
  return (
    <Anchor href={link.href} target="_blank" rel="noopener noreferrer nofollow" dir="ltr" size="sm" style={{ overflowWrap: "anywhere" }}>
      <bdi className={classes.ruleLinkLabel}>
        <InsideLink.Provider value>{children}</InsideLink.Provider>
      </bdi>{" "}
      <Text span size="xs" c="dimmed">
        <bdi dir="ltr">({link.host})</bdi>
      </Text>
      <IconExternalLink size={12} aria-hidden="true" style={{ marginInlineStart: 2 }} />
      <VisuallyHidden>, {t("conformance.instructions.opensInNewTab")}</VisuallyHidden>
    </Anchor>
  );
}

/** Never an `<img>`: a link labelled "Image: alt" when the address passes the link rule, otherwise that label as text. */
function Image({ src, alt }: { src?: string | Blob; alt?: string }) {
  const { t } = useTranslation();
  const label = alt && alt.trim() !== "" ? t("conformance.instructions.image", { alt }) : t("conformance.instructions.imageNoAlt");
  return typeof src === "string" ? <OutLink href={src}>{label}</OutLink> : <bdi>{label}</bdi>;
}

/** The paragraph the plugin marks `PLAIN_MARK`: the plain-text fallback for a too-deep document (its text is byte-exact). */
function Paragraph({ className, children }: { className?: string; children?: ReactNode }) {
  const plain = className?.includes(PLAIN_MARK) === true;
  return (
    <Text component="p" size="sm" my={4} style={{ overflowWrap: "anywhere", ...(plain ? { whiteSpace: "pre-wrap" } : {}) }}>
      {children}
    </Text>
  );
}

const COMPONENTS: Components = {
  h1: heading(1),
  h2: heading(2),
  h3: heading(3),
  h4: heading(4),
  h5: heading(5),
  h6: heading(6),
  p: Paragraph,
  ul: ({ children }) => (
    <Box component="ul" pl="lg" my={4} fz="sm">
      {children}
    </Box>
  ),
  ol: ({ children, start }) => (
    <Box component="ol" start={start} pl="lg" my={4} fz="sm">
      {children}
    </Box>
  ),
  blockquote: ({ children }) => (
    <Box component="blockquote" my={4} mx={0} pl="sm" fz="sm" c="dimmed" style={{ borderInlineStart: "3px solid var(--mantine-color-default-border)" }}>
      {children}
    </Box>
  ),
  pre: ({ children }) => (
    <Box component="pre" my={4} p="xs" fz="xs" bg="var(--mantine-color-default-hover)" style={{ overflowX: "auto", borderRadius: "var(--mantine-radius-sm)" }}>
      {children}
    </Box>
  ),
  code: ({ children }) => (
    <Box component="code" ff="monospace" style={{ overflowWrap: "anywhere" }}>
      {children}
    </Box>
  ),
  hr: () => <Box component="hr" my="xs" style={{ border: 0, borderTop: "1px solid var(--mantine-color-default-border)" }} />,
  a: ({ href, children }) => (href === undefined ? <>{children}</> : <OutLink href={href}>{children}</OutLink>),
  img: ({ src, alt }) => <Image src={src} alt={alt} />,
};

/** No visible text: nothing, whitespace, or only zero-width / default-ignorable characters (`[](x)`, a lone `#`, `>` or `-`). */
const INVISIBLE = /[\p{White_Space}\p{Default_Ignorable_Code_Point}]/gu;

/**
 * Memoised on `text`: a keystroke in the dialog's note re-renders the dialog, never re-parses the instructions. A document
 * whose rendered output has no visible text reads "no instructions" (a definition-only document, `[](x)`, a lone `#`).
 */
export default memo(function RuleInstructionsMarkdown({ text }: { text: string }) {
  const { t } = useTranslation();
  const host = useRef<HTMLDivElement>(null);
  const [empty, setEmpty] = useState(false);
  // One element per text, so the state change below re-renders this wrapper without parsing again.
  const rendered = useMemo(
    () => (
      <ReactMarkdown skipHtml remarkPlugins={REMARK_PLUGINS} allowedElements={ALLOWED_ELEMENTS} unwrapDisallowed urlTransform={urlTransform} components={COMPONENTS}>
        {text}
      </ReactMarkdown>
    ),
    [text],
  );
  useLayoutEffect(() => {
    setEmpty((host.current?.textContent ?? "").replace(INVISIBLE, "") === "");
  }, [rendered]);
  // The host stays mounted (hidden) while the note shows, so the next text is measured again.
  return (
    <>
      {empty && (
        <Text size="sm" c="dimmed">
          {t("conformance.attest.noInstructions")}
        </Text>
      )}
      <section ref={host} hidden={empty}>
        {rendered}
      </section>
    </>
  );
});
