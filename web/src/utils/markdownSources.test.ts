import { describe, expect, test } from "vitest";
import packageJson from "../../package.json?raw";

// Source scan (the locales/unusedKeys.test.ts idiom: `import.meta.glob` with `?raw`): cross-application Markdown has ONE
// hardened home, so the parser is imported from exactly two places and raw HTML is never switched on anywhere.
const SOURCES = import.meta.glob("../**/*.{ts,tsx}", { eager: true, query: "?raw", import: "default" }) as Record<string, string>;
const PRODUCTION = Object.entries(SOURCES).filter(([path]) => !/\.test\.tsx?$/.test(path) && !path.includes("/test/"));

const importersOf = (pkg: string) => PRODUCTION.filter(([, text]) => new RegExp(`from\\s+["']${pkg}["']`).test(text)).map(([path]) => path.replace("../", ""));

describe("Markdown rendering stays in its two homes", () => {
  test("react-markdown is imported only by MarkdownView (the changelog) and RuleInstructionsMarkdown (rule instructions)", () => {
    expect(importersOf("react-markdown").sort()).toEqual(["components/MarkdownView.tsx", "components/RuleInstructionsMarkdown.tsx"]);
  });

  test("rehype-raw is nowhere: not imported, not a dependency", () => {
    expect(importersOf("rehype-raw")).toEqual([]);
    expect(PRODUCTION.some(([, text]) => /rehypeRaw/.test(text))).toBe(false);
    expect(packageJson).not.toContain("rehype-raw");
  });

  test("the rule-instructions renderer uses no third-party plugin and no HTML sink", () => {
    const source = SOURCES["../components/RuleInstructionsMarkdown.tsx"] ?? "";
    expect(source).not.toMatch(/from\s+["']remark-/);
    expect(source).not.toMatch(/from\s+["']rehype-/);
    expect(source).not.toMatch(/allowDangerousHtml\s*[:=]/);
    expect(source).not.toMatch(/dangerouslySetInnerHTML\s*=/);
    expect(source).toContain("skipHtml");
  });

  test("every place that shows a rule's instructions goes through RuleInstructions", () => {
    const rendering = PRODUCTION.filter(([, text]) => /\.manual\??\.instructions|manual\.instructions|overrideInstructions\(/.test(text)).map(([path]) =>
      path.replace("../", ""),
    );
    // Only the Attest dialog shows them; it must use the one renderer.
    expect(rendering).toContain("components/ConformanceAttestModal.tsx");
    for (const [path, text] of PRODUCTION) {
      if (rendering.includes(path.replace("../", "")) && path.endsWith(".tsx")) expect(text, path).toContain("<RuleInstructions");
    }
  });
});
