import { useState } from "react";
import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import RuleInstructions from "./RuleInstructions";
import { MAX_LABEL, MAX_TREE_DEPTH, ruleInstructionsPlugin } from "../utils/ruleInstructionsTree";
import { exceedsNestingBudget } from "../utils/ruleInstructionsScan";
import classes from "../theme.module.css";
import { renderWithProviders, screen } from "../test/render";

// The attacher runs once per parse, so its call count is the number of times the instructions were parsed.
vi.mock("../utils/ruleInstructionsTree", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../utils/ruleInstructionsTree")>();
  return { ...actual, ruleInstructionsPlugin: vi.fn(actual.ruleInstructionsPlugin) };
});

// The pre-parse screen is wrapped the same way, so one test can switch it off and reach the plugin's own depth wall.
vi.mock("../utils/ruleInstructionsScan", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../utils/ruleInstructionsScan")>();
  return { ...actual, exceedsNestingBudget: vi.fn(actual.exceedsNestingBudget) };
});

/** Renders and waits for the lazy renderer chunk to land (a sentinel paragraph follows every input). */
async function show(markdown: string, { raw = false }: { raw?: boolean } = {}) {
  // Mantine injects its own <style> into the render container: everything asserted on lives under this wrapper.
  renderWithProviders(
    <div data-testid="out">
      <RuleInstructions text={raw ? markdown : `${markdown}\n\nsentinel-end`} />
    </div>,
  );
  if (!raw) await screen.findByText("sentinel-end");
  return { container: screen.getByTestId("out") };
}

/** Everything that could execute or load: scripts, frames, embeds, images, handlers and non-http(s) addresses. */
function expectNothingActive(container: HTMLElement) {
  expect(container.querySelectorAll("script, iframe, object, embed, img, form, style, link, base, input, button")).toHaveLength(0);
  for (const el of Array.from(container.querySelectorAll("*"))) {
    for (const attr of Array.from(el.attributes)) expect(attr.name.toLowerCase().startsWith("on")).toBe(false);
    expect(el.hasAttribute("src")).toBe(false);
    expect(el.hasAttribute("style") && /url\(/i.test(el.getAttribute("style") ?? "")).toBe(false);
  }
  // The only svg is the decorative external-link icon inside an anchor.
  for (const svg of Array.from(container.querySelectorAll("svg"))) {
    expect(svg.closest("a")).not.toBeNull();
    expect(svg).toHaveAttribute("aria-hidden", "true");
  }
  for (const a of Array.from(container.querySelectorAll("a"))) expect(a.getAttribute("href") ?? "").toMatch(/^https?:\/\//);
}

afterEach(() => {
  vi.unstubAllGlobals();
  vi.mocked(ruleInstructionsPlugin).mockClear();
});

describe("RuleInstructions", () => {
  describe("the element allow-list", () => {
    test("renders paragraphs, breaks, emphasis, strong, code, quotes, lists, headings and rules", async () => {
      const { container } = await show(
        [
          "# One",
          "",
          "## Two",
          "",
          "Some *emphasis*, **strong** and `inline` text,  ",
          "after a hard break.",
          "",
          "> quoted",
          "",
          "- first",
          "- second",
          "",
          "1. one",
          "2. two",
          "",
          "```",
          "block code",
          "```",
          "",
          "---",
        ].join("\n"),
      );
      expect(container.querySelector("em")).toHaveTextContent("emphasis");
      expect(container.querySelector("strong")).toHaveTextContent("strong");
      expect(container.querySelector("p code")).toHaveTextContent("inline");
      expect(container.querySelector("br")).not.toBeNull();
      expect(container.querySelector("blockquote")).toHaveTextContent("quoted");
      expect(container.querySelector("ul")?.querySelectorAll("li")).toHaveLength(2);
      expect(container.querySelector("ol")?.querySelectorAll("li")).toHaveLength(2);
      expect(container.querySelector("pre code")).toHaveTextContent("block code");
      expect(container.querySelector("hr")).not.toBeNull();
    });

    test("headings are shifted below the dialog title (an h2) onto a small fixed scale", async () => {
      const { container } = await show("# a\n\n## b\n\n### c\n\n#### d\n\n##### e\n\n###### f");
      const levels = Array.from(container.querySelectorAll("h1, h2, h3, h4, h5, h6")).map((h) => `${h.tagName}:${h.textContent}`);
      expect(levels).toEqual(["H3:a", "H4:b", "H5:c", "H6:d", "H6:e", "H6:f"]);
      expect(container.querySelector("h1, h2")).toBeNull();
    });

    test("headings carry a hairline under them, so they cannot pass for the dialog's own labels", async () => {
      const { container } = await show("## Verdict");
      expect((container.querySelector("h4") as HTMLElement).style.borderBottom).toContain("default-border");
    });

    test("nested lists render as nested lists", async () => {
      const { container } = await show("- a\n  - b\n    - c");
      expect(container.querySelectorAll("li")).toHaveLength(3);
      expect(container.querySelectorAll("ul ul ul")).toHaveLength(1);
    });

    test("an ordered list keeps its start number", async () => {
      const { container } = await show("7. seven\n8. eight");
      expect(container.querySelector("ol")).toHaveAttribute("start", "7");
    });

    test("a document that renders nothing reads as no instructions", async () => {
      renderWithProviders(<RuleInstructions text="[x]: https://ref.example/unused" />);
      expect(await screen.findByText("This rule has no instructions.")).toBeInTheDocument();
    });

    test.each([
      ["an empty link label with a refused address", "[](x)"],
      ["a lone heading mark", "#"],
      ["a lone quote mark", ">"],
      ["a lone list dash", "-"],
      ["zero-width characters only", "\u200b\u200d\ufeff\u2060"],
      ["an empty text", ""],
      ["a horizontal rule", "---"],
    ])("%s reads as no instructions", async (_name, markdown) => {
      renderWithProviders(<RuleInstructions text={markdown} />);
      expect(await screen.findByText("This rule has no instructions.")).toBeInTheDocument();
    });

    test("text after an empty document shows again (the check re-runs on a new text)", async () => {
      function Harness() {
        const [text, setText] = useState("#");
        return (
          <div>
            <button onClick={() => setText("Real **steps**")}>fill</button>
            <RuleInstructions text={text} />
          </div>
        );
      }
      const user = userEvent.setup();
      renderWithProviders(<Harness />);
      expect(await screen.findByText("This rule has no instructions.")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "fill" }));
      expect(await screen.findByText("steps")).toBeVisible();
      expect(screen.queryByText("This rule has no instructions.")).not.toBeInTheDocument();
    });

    test("a link whose label is empty still shows its host, so it is not 'no instructions'", async () => {
      await show("[](https://x.example/)", { raw: true });
      expect(await screen.findByText("(x.example)")).toBeInTheDocument();
      expect(screen.queryByText("This rule has no instructions.")).not.toBeInTheDocument();
    });
  });

  describe("raw HTML is shown as literal text, never as markup", () => {
    const HTML = [
      "before",
      "",
      "<script>alert(1)</script>",
      "",
      "<img src=x onerror=alert(1)>",
      "",
      "<iframe src=https://evil.example/></iframe>",
      "",
      '<a href="javascript:alert(1)" onclick="alert(2)">html link</a>',
      "",
      "inline <b onmouseover=alert(3)>bold</b> and <svg onload=alert(4)></svg> text",
      "",
      '<div style="background:url(https://evil.example/x)">styled</div>',
    ].join("\n");

    test("script, img, iframe, anchors and handlers written as HTML become text: no element, no attribute", async () => {
      const { container } = await show(HTML);
      expectNothingActive(container);
      expect(container.querySelectorAll("a")).toHaveLength(0);
      expect(container.querySelector("[style*='evil']")).toBeNull();
      expect(container.querySelector("b, div, svg")).toBeNull();
      // Inert, and visible as written.
      expect(container).toHaveTextContent("before");
      expect(container).toHaveTextContent("<script>alert(1)</script>");
      expect(container).toHaveTextContent("<img src=x onerror=alert(1)>");
      expect(container).toHaveTextContent("<iframe src=https://evil.example/></iframe>");
      expect(container).toHaveTextContent('<a href="javascript:alert(1)" onclick="alert(2)">html link</a>');
      expect(container).toHaveTextContent("inline <b onmouseover=alert(3)>bold</b> and <svg onload=alert(4)></svg> text");
    });

    test("tag-shaped words are not deleted", async () => {
      const { container } = await show("Rotate the <service-name>-tls secret\n\nA List<String> of items\n\n<div>boxed</div>");
      expect(container).toHaveTextContent("Rotate the <service-name>-tls secret");
      expect(container).toHaveTextContent("A List<String> of items");
      expect(container).toHaveTextContent("<div>boxed</div>");
      expect(container.querySelector("div div")).toBeNull();
    });

    test("HTML inside a list item, a quote and a link label is text too", async () => {
      const { container } = await show("- <script>x</script>\n\n> <iframe></iframe>\n\n[<b>label</b>](https://ok.example/)");
      expectNothingActive(container);
      expect(container.querySelector("li")).toHaveTextContent("<script>x</script>");
      expect(container.querySelector("blockquote")).toHaveTextContent("<iframe></iframe>");
      expect(container.querySelector("a")).toHaveTextContent("<b>label</b>");
    });

    test("nothing runs or is requested while rendering it", async () => {
      const fetchSpy = vi.fn();
      vi.stubGlobal("fetch", fetchSpy);
      const alertSpy = vi.fn();
      vi.stubGlobal("alert", alertSpy);
      await show(HTML);
      expect(alertSpy).not.toHaveBeenCalled();
      expect(fetchSpy).not.toHaveBeenCalled();
    });
  });

  describe("links", () => {
    test("an http(s) link becomes a new-tab anchor with rel, the real host and an accessible 'opens in a new tab'", async () => {
      await show("See [the **policy**](https://wiki.example.com/policy?a=1#top) now.");
      const link = screen.getByRole("link", { name: /the policy.*wiki\.example\.com.*opens in a new tab/ });
      expect(link).toHaveAttribute("href", "https://wiki.example.com/policy?a=1#top");
      expect(link).toHaveAttribute("target", "_blank");
      expect(link.getAttribute("rel")?.split(" ").sort()).toEqual(["nofollow", "noopener", "noreferrer"]);
      expect(link).toHaveTextContent("(wiki.example.com)");
      expect(link.querySelector("strong")).toHaveTextContent("policy");
    });

    test("a plain http link is allowed too, and a lying label still shows the real host", async () => {
      await show("[https://bank.example](http://evil.example/login)");
      const link = screen.getByRole("link", { name: /evil\.example/ });
      expect(link).toHaveAttribute("href", "http://evil.example/login");
      expect(link).toHaveTextContent("(evil.example)");
    });

    test("an autolink and a reference-style link are links as well", async () => {
      await show("<https://auto.example/x> and [ref][1]\n\n[1]: https://ref.example/y");
      expect(screen.getByRole("link", { name: /auto\.example/ })).toHaveAttribute("href", "https://auto.example/x");
      expect(screen.getByRole("link", { name: /ref\.example/ })).toHaveAttribute("href", "https://ref.example/y");
    });

    const REFUSED: Array<[string, string]> = [
      ["javascript:", "[x](javascript:alert(1))"],
      ["mixed-case javascript:", "[x](JaVaScRiPt:alert(1))"],
      ["decimal entity-encoded scheme", "[x](&#106;avascript:alert(1))"],
      ["hex entity-encoded scheme", "[x](&#x6A;avascript:alert(1))"],
      ["data:", "[x](data:text/html,<script>alert(1)</script>)"],
      ["data: base64", "[x](data:text/html;base64,PHNjcmlwdD5hbGVydCgxKTwvc2NyaXB0Pg==)"],
      ["vbscript:", "[x](vbscript:msgbox(1))"],
      ["file:", "[x](file:///etc/passwd)"],
      ["mailto:", "[x](mailto:someone@example.com)"],
      ["a relative path", "[x](/api/v1/users)"],
      ["a protocol-relative address", "[x](//evil.example/x)"],
      ["a scheme without slashes", "[x](https:evil.example)"],
      ["credentials in the address", "[x](https://user:pass@evil.example/)"],
      ["a leading space (angle form)", "[x](< javascript:alert(1)>)"],
      ["a leading space before https (angle form)", "[x](< https://evil.example/>)"],
      ["a leading tab", "[x](<\tjavascript:alert(1)>)"],
      ["a leading control character", "[x](<\u0001javascript:alert(1)>)"],
      ["a control character inside the scheme", "[x](<java\u0000script:alert(1)>)"],
      ["a newline-split scheme (entity)", "[x](java&#10;script:alert(1))"],
    ];

    test.each(REFUSED)("%s renders as plain text, never an anchor", async (_name, markdown) => {
      const { container } = await show(markdown);
      expect(container.querySelectorAll("a")).toHaveLength(0);
      expect(screen.queryByRole("link")).not.toBeInTheDocument();
      expect(container.querySelector("[href]")).toBeNull();
      expectNothingActive(container);
      // The label survives as text.
      expect(container).toHaveTextContent("x");
    });
  });

  describe("a link cannot hide where it goes", () => {
    const RLO = "‮";
    const PDF = "‬";

    // The tree pass strips every bidirectional control (below), so the three tests that feed raw ones switch it off for their one
    // parse: the renderer's own isolation is the defence left behind it.
    const withoutTreePass = () => vi.mocked(ruleInstructionsPlugin).mockImplementationOnce(() => () => undefined);

    test("a right-to-left override in the label is isolated from the host hint, which is forced left-to-right", async () => {
      withoutTreePass();
      // Without isolation the override paints the host reversed: "(elpmaxe.live.hammurabi.example.com)".
      const { container } = await show(`[Open the ADR${RLO}](https://moc.elpmaxe.ibarummah.evil.example/adr/7)${PDF}`);
      const link = screen.getByRole("link");
      const [label, hint] = Array.from(link.querySelectorAll("bdi"));
      expect(label).toHaveTextContent(`Open the ADR${RLO}`);
      expect(hint).toHaveAttribute("dir", "ltr");
      expect(hint).toHaveTextContent("(moc.elpmaxe.ibarummah.evil.example)");
      expect(label?.contains(hint ?? null)).toBe(false);
      expect(container.querySelectorAll("a")).toHaveLength(1);
    });

    test("the anchor is left-to-right and its label is its own box, so a right-to-left context cannot reorder label, hint or icon", async () => {
      await show("[Docs](https://hammurabi.example/a) [Open the review form](https://evil.example/y)");
      for (const link of screen.getAllByRole("link")) {
        expect(link).toHaveAttribute("dir", "ltr");
        const [label, hint] = Array.from(link.querySelectorAll("bdi"));
        expect(label).toHaveClass(classes.ruleLinkLabel);
        expect(hint).toHaveAttribute("dir", "ltr");
        expect(hint).not.toHaveClass(classes.ruleLinkLabel);
      }
    });

    test.each([
      ["U+2069 (pop directional isolate)", "\u2069"],
      ["U+2029 (paragraph separator)", "\u2029"],
      ["U+2066 (unbalanced left-to-right isolate)", "\u2066"],
      ["U+202E (right-to-left override)", "\u202e"],
      ["U+200F (right-to-left mark)", "\u200f"],
    ])("%s inside a label stays inside the label element, never in the hint", async (_name, mark) => {
      withoutTreePass();
      await show(`[Docs ${mark} more](https://hammurabi.example/a) [Open](https://evil.example/y)`);
      const links = screen.getAllByRole("link");
      expect(links).toHaveLength(2);
      const [label, hint] = Array.from(links[0]!.querySelectorAll("bdi"));
      expect(label?.textContent).toBe(`Docs ${mark} more`);
      expect(label?.contains(hint ?? null)).toBe(false);
      expect(hint).toHaveTextContent("(hammurabi.example)");
      expect(links[1]!.querySelector("bdi")).toHaveTextContent("Open");
      expect(links[1]!.querySelector("bdi")).not.toHaveTextContent(mark);
    });

    test("an image link label is isolated the same way", async () => {
      withoutTreePass();
      await show(`![Logo${RLO}](https://img.example/x.png)`);
      const [label, hint] = Array.from(screen.getByRole("link").querySelectorAll("bdi"));
      expect(label).toHaveTextContent(`Image: Logo${RLO}`);
      expect(hint).toHaveAttribute("dir", "ltr");
    });

    test("an autolink inside a link label is label text: one anchor, one hint, and it is the real host", async () => {
      const { container } = await show("[Open the ADR <https://hammurabi.example/adr/7>](https://evil.example/login)");
      expect(container.querySelectorAll("a")).toHaveLength(1);
      expect(container.querySelector("a a")).toBeNull();
      expect(screen.getByRole("link")).toHaveAttribute("href", "https://evil.example/login");
      expect(container.querySelectorAll("bdi[dir='ltr']")).toHaveLength(1);
      expect(container.querySelector("bdi[dir='ltr']")).toHaveTextContent("(evil.example)");
      expect(container).toHaveTextContent("https://hammurabi.example/adr/7");
    });

    test("a reference link inside a link label never nests either", async () => {
      const { container } = await show("[a [b][1] c](https://evil.example/)\n\n[1]: https://inner.example/");
      expect(container.querySelector("a a")).toBeNull();
    });

    test("hard breaks in a label become spaces, so the host hint stays on the label's line", async () => {
      const { container } = await show("[Open  \nthe\\\nADR<br>now](https://evil.example/x)");
      const link = screen.getByRole("link");
      expect(link.querySelector("br")).toBeNull();
      expect(container.querySelectorAll("br")).toHaveLength(0);
      expect(link.querySelector("bdi")?.textContent).toBe("Open the ADR<br>now");
      expect(link.querySelector("bdi[dir='ltr']")).toHaveTextContent("(evil.example)");
    });

    test(`a label over ${MAX_LABEL} characters is cut with an ellipsis, and the real host still follows it`, async () => {
      await show(`[${"x".repeat(MAX_LABEL + 80)}](https://evil.example/x)`);
      const link = screen.getByRole("link");
      expect(link.querySelector("bdi")?.textContent).toBe(`${"x".repeat(MAX_LABEL)}…`);
      expect(link.querySelector("bdi[dir='ltr']")).toHaveTextContent("(evil.example)");
    });

    test("a label of exactly the limit is left alone", async () => {
      await show(`[${"x".repeat(MAX_LABEL)}](https://ok.example/x)`);
      expect(screen.getByRole("link").querySelector("bdi")?.textContent).toBe("x".repeat(MAX_LABEL));
    });
  });

  describe("images are never loaded", () => {
    test("an image with an http(s) address is a link labelled 'Image: alt'; no img element, no request", async () => {
      const fetchSpy = vi.fn();
      vi.stubGlobal("fetch", fetchSpy);
      const { container } = await show("![A diagram](https://img.example/d.png)");
      expect(container.querySelector("img")).toBeNull();
      const link = screen.getByRole("link", { name: /Image: A diagram.*img\.example.*opens in a new tab/ });
      expect(link).toHaveAttribute("href", "https://img.example/d.png");
      expect(link).toHaveAttribute("target", "_blank");
      expectNothingActive(container);
      expect(fetchSpy).not.toHaveBeenCalled();
    });

    test("an image with any other address is text, and a missing alt reads 'Image'", async () => {
      const { container } = await show("![Tracking](data:image/gif;base64,R0lGOD)\n\n![](javascript:alert(1))\n\n![Local](/x.png)");
      expect(container.querySelector("img")).toBeNull();
      expect(screen.queryByRole("link")).not.toBeInTheDocument();
      expect(container).toHaveTextContent("Image: Tracking");
      expect(container).toHaveTextContent("Image: Local");
      expect(screen.getByText("Image")).toBeInTheDocument();
      expectNothingActive(container);
    });

    test(`an image's alt is cut at ${MAX_LABEL} characters with an ellipsis, so the DOM and the accessible name stay short`, async () => {
      await show(`![${"a".repeat(3800)}](https://img.example/d.png)`);
      const label = screen.getByRole("link").querySelector("bdi");
      expect(label?.textContent).toBe(`Image: ${"a".repeat(MAX_LABEL)}…`);
    });

    test("a reference-style image's alt is cut too, inside a link label as well", async () => {
      await show(`[Docs ![${"b".repeat(3800)}][r]](https://evil.example/x)\n\n[r]: https://img.example/i.png`);
      const link = screen.getByRole("link");
      // The label (text + image) is over the limit: flattened to its text and cut, one hint, the real host.
      expect(link.querySelector("bdi")?.textContent?.length).toBeLessThanOrEqual(MAX_LABEL + 1);
      expect(link.querySelector("bdi")?.textContent?.endsWith("…")).toBe(true);
      expect(link.querySelector("bdi[dir='ltr']")).toHaveTextContent("(evil.example)");
      expect(link.getAttribute("href")).toBe("https://evil.example/x");
    });

    test("the 'Image' placeholder repeated inside a label counts toward the label limit", async () => {
      await show(`[Open ${"![]()".repeat(700)}](https://evil.example/x)`);
      const link = screen.getByRole("link");
      const label = link.querySelector("bdi");
      expect(label?.textContent?.length).toBeLessThanOrEqual(MAX_LABEL + 1);
      expect(label?.querySelectorAll("a")).toHaveLength(0);
      expect(link.querySelector("bdi[dir='ltr']")).toHaveTextContent("(evil.example)");
    });

    test("an image inside a link never nests a second anchor", async () => {
      const { container } = await show("[![Badge](https://img.example/b.svg)](https://target.example/)");
      expect(container.querySelectorAll("a")).toHaveLength(1);
      expect(container.querySelector("a a")).toBeNull();
      expect(container.querySelector("a")).toHaveAttribute("href", "https://target.example/");
      expect(container).toHaveTextContent("Image: Badge");
      expect(container.querySelector("img")).toBeNull();
    });
  });

  describe("nesting depth is bounded", () => {
    const BOMBS: Array<[string, string]> = [
      ["900 nested quotes", `${">".repeat(900)}a`],
      ["1750 nested quotes", `${">".repeat(1750)}a`],
      ["2000 nested bullets", `${"- ".repeat(2000)}a`],
      ["900 nested bullets", `${"- ".repeat(900)}a`],
      ["1300 quote+bullet levels", `${">- ".repeat(1300)}a`],
      ["4000 quote marks", ">".repeat(4000)],
    ];

    test.each(BOMBS)("%s is shown as plain text, and the dialog stays alive through a re-render", async (_name, bomb) => {
      const user = userEvent.setup();
      const shown = bomb.length > 4000 ? `${bomb.slice(0, 4000)}…` : bomb;
      function Harness() {
        const [n, setN] = useState(0);
        return (
          <div data-testid="out">
            <button onClick={() => setN(n + 1)}>typed {n}</button>
            <RuleInstructions text={bomb} />
          </div>
        );
      }
      renderWithProviders(<Harness />);
      const out = await screen.findByTestId("out");
      await screen.findByText((_content, el) => el?.tagName === "P" && el.textContent === shown);
      expect(out.querySelector("blockquote, ul, ol, li")).toBeNull();
      // The state change that used to throw a RangeError out of React's commit (the root then never updated again).
      await user.click(screen.getByRole("button", { name: /typed/ }));
      expect(screen.getByRole("button", { name: "typed 1" })).toBeInTheDocument();
      expect(out.querySelector("p")).toHaveStyle({ whiteSpace: "pre-wrap" });
    });

    test("the plain fallback keeps the instructions exactly as written, line breaks included", async () => {
      const text = `${">".repeat(MAX_TREE_DEPTH + 1)} first\nsecond  line`;
      const { container } = await show(text, { raw: true });
      await screen.findByText(/second line/);
      expect(container.querySelector("p")?.textContent).toBe(text);
    });

    describe("the pre-parse screen", () => {
      const blank = (unit: string, depth: number) => {
        const head = `${unit.repeat(depth)}a`;
        return head + "\n".repeat(4000 - head.length);
      };
      const WORST: Array<[string, string]> = [
        ["`- ` x1000 with newlines", blank("- ", 1000)],
        ["`-<TAB>` x1400 with newlines", blank("-\t", 1400)],
        ["`* ` x1400 with newlines", blank("* ", 1400)],
        ["`> ` x1500", `${"> ".repeat(1500)}a`],
        ["`1. ` x700", `${"1. ".repeat(700)}a`],
      ];

      test.each(WORST)("%s goes straight to plain text: the markdown parser is never called, and it is fast", async (_name, bomb) => {
        const t0 = performance.now();
        expect(exceedsNestingBudget(bomb)).toBe(true);
        // Generous: the scan is a single pass over 4000 characters (the parse it replaces took 750 ms at 1x CPU).
        expect(performance.now() - t0).toBeLessThan(50);
        vi.mocked(ruleInstructionsPlugin).mockClear();
        renderWithProviders(<RuleInstructions text={bomb} />);
        // Synchronous: no lazy chunk, no parse.
        expect(screen.getByText((_c, el) => el?.tagName === "P" && el.textContent === bomb)).toBeInTheDocument();
        expect(ruleInstructionsPlugin).not.toHaveBeenCalled();
        expect(screen.queryByRole("status")).not.toBeInTheDocument();
      });

      test("an indented line under a deep quote keeps its indentation in the plain fallback (screen path)", async () => {
        const text = `${">".repeat(MAX_TREE_DEPTH + 1)} first\n      indented\n\ttabbed  \n  `;
        renderWithProviders(<RuleInstructions text={text} />);
        const shown = screen.getByText((_c, el) => el?.tagName === "P" && el.textContent === text);
        expect(shown).toHaveStyle({ whiteSpace: "pre-wrap" });
      });

      test("the plugin's own depth wall is byte-exact too: indentation under a deep quote is kept", async () => {
        vi.mocked(exceedsNestingBudget).mockReturnValueOnce(false);
        const text = `${">".repeat(MAX_TREE_DEPTH + 1)} first\n      indented\n\ttabbed  \nlast`;
        const { container } = await show(text, { raw: true });
        await screen.findByText(/last$/);
        expect(ruleInstructionsPlugin).toHaveBeenCalled();
        expect(container.querySelector("p")?.textContent).toBe(text);
        expect(container.querySelector("blockquote")).toBeNull();
      });

      test("realistic documents are not flagged: nested lists, quoted lists, ordered lists, a rule of dashes", async () => {
        for (const text of [
          "- l1\n  - l2\n    - l3\n      - l4\n        - l5\n          - l6",
          "> - quoted\n>   - nested",
          "1. one\n   1. two\n      1. three",
          "* * *\n\n---\n\n- - -",
          "a - b > c * d 1. e",
          "Step 1) restart\n2) verify",
        ]) {
          expect(exceedsNestingBudget(text)).toBe(false);
        }
      });
    });

    test("raw HTML in a too-deep document is still only text", async () => {
      const text = `${">".repeat(MAX_TREE_DEPTH + 5)} <script>alert(1)</script> [x](javascript:alert(1))`;
      const { container } = await show(text, { raw: true });
      await screen.findByText(/alert\(1\)/);
      expectNothingActive(container);
      expect(container.querySelectorAll("a, script")).toHaveLength(0);
    });

    test("realistic nesting still renders as Markdown: five list levels and quoted lists", async () => {
      const lines = ["- l1", "  - l2", "    - l3", "      - l4", "        - l5", "", "> - quoted", ">   - nested"];
      const { container } = await show(lines.join("\n"));
      expect(container.querySelectorAll("li")).toHaveLength(7);
      expect(container.querySelector("blockquote ul ul")).not.toBeNull();
    });
  });

  describe("re-renders do not re-parse", () => {
    test("typing in the host dialog re-renders it without parsing the instructions again", async () => {
      const user = userEvent.setup();
      function Harness() {
        const [note, setNote] = useState("");
        return (
          <div>
            <input aria-label="note" value={note} onChange={(event) => setNote(event.currentTarget.value)} />
            <RuleInstructions text={"Check *it*.\n\nsentinel-end"} />
          </div>
        );
      }
      renderWithProviders(<Harness />);
      await screen.findByText("sentinel-end");
      const parsed = vi.mocked(ruleInstructionsPlugin).mock.calls.length;
      expect(parsed).toBeGreaterThan(0);
      await user.type(screen.getByRole("textbox", { name: "note" }), "abc");
      expect(screen.getByRole("textbox", { name: "note" })).toHaveValue("abc");
      expect(vi.mocked(ruleInstructionsPlugin).mock.calls).toHaveLength(parsed);
    });
  });

  describe("the size bound", () => {
    test("input within 4000 characters is shown in full, without an ellipsis", async () => {
      const text = "a".repeat(4000);
      const { container } = await show(text, { raw: true });
      await screen.findByText(text);
      expect(container.textContent).toBe(text);
    });

    test("longer input is cut at 4000 characters with a visible ellipsis before it is parsed", async () => {
      const { container } = await show(`${"a".repeat(4000)}${"b".repeat(1000)}`, { raw: true });
      await screen.findByText(/^a+…$/);
      expect(container.textContent).toBe(`${"a".repeat(4000)}…`);
      expect(container.textContent).not.toContain("b");
    });

    test("the cut never splits a surrogate pair", async () => {
      const { container } = await show(`${"a".repeat(3999)}😀tail`, { raw: true });
      await screen.findByText(/…$/);
      expect(container.textContent).toBe(`${"a".repeat(3999)}…`);
    });

    test("a long unbroken token does not widen the layout (it wraps inside its paragraph)", async () => {
      const { container } = await show("x".repeat(3000), { raw: true });
      await screen.findByText(/^x+$/);
      expect(container.querySelector("p")).toHaveStyle({ overflowWrap: "anywhere" });
    });
  });
  describe("bidirectional controls decoded from character references", () => {
    /** The 14 code points the server refuses in a rule's text. */
    const BIDI = [
      0x061c, 0x200e, 0x200f, 0x2028, 0x2029, 0x202a, 0x202b, 0x202c, 0x202d, 0x202e, 0x2066, 0x2067, 0x2068, 0x2069,
    ];
    const BIDI_PATTERN = /[\u061C\u200E\u200F\u2028\u2029\u202A-\u202E\u2066-\u2069]/;

    test.each([
      ["hex", BIDI.map((cp) => `&#x${cp.toString(16)};`)],
      ["decimal", BIDI.map((cp) => `&#${cp};`)],
    ])("a %s reference to any of the 14 never reaches the DOM", async (_name, references) => {
      const { container } = await show(`before ${references.join("")} after`);
      expect(container.textContent).toContain("before  after");
      expect(container.textContent).not.toMatch(BIDI_PATTERN);
    });

    test("the named references (&lrm; &rlm;) are stripped too, in text, code-adjacent text, link labels, alt text and titles", async () => {
      const { container } = await show(
        [
          "left&lrm;right and &rlm;mark `inline&#x202E;code`",
          "",
          "[the &#8238;label](https://example.com/&#x202E;x \"ti&#x2066;tle\")",
          "",
          "![al&#x202E;t](https://example.com/p.png)",
        ].join("\n"),
      );
      expect(container.textContent).toContain("leftright and mark");
      expect(container.innerHTML).not.toMatch(BIDI_PATTERN);
      for (const el of Array.from(container.querySelectorAll("*"))) {
        for (const attr of Array.from(el.attributes)) expect(attr.value).not.toMatch(BIDI_PATTERN);
      }
    });

    test("the plugin's plain fallback of an over-deep document carries none either", async () => {
      vi.mocked(exceedsNestingBudget).mockReturnValueOnce(false);
      const text = `${">".repeat(MAX_TREE_DEPTH + 1)} bidi \u202Ehere`;
      const { container } = await show(text, { raw: true });
      await screen.findByText(/here$/);
      expect(container.querySelector("p")?.textContent).toBe(`${">".repeat(MAX_TREE_DEPTH + 1)} bidi here`);
    });
  });
});
