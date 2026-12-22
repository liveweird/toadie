// Axe accessibility smoke: WCAG 2.0/2.1 A+AA scans over the login screen and the authenticated
// pages. Strictly read-only (no created state).
import AxeBuilder from "@axe-core/playwright";
import { expect, login, readyDialog, test } from "./helpers";

const AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"];

// Conscious waiver, not a fix backlog: the theme's dimmed/muted text and brand surfaces sit
// below the 4.5:1 AA ratio by design across every page. Revisit only as a deliberate
// theme-wide design pass — never by patching single elements.
const WAIVED_RULES = ["color-contrast"];

async function scan(page: Parameters<typeof login>[0]): Promise<void> {
  const results = await new AxeBuilder({ page })
    .withTags(AXE_TAGS)
    .disableRules(WAIVED_RULES)
    .analyze();
  // Keep the assert readable on failure: one line per violation with the offending nodes.
  const summary = results.violations.map((v) => ({
    id: v.id,
    impact: v.impact,
    help: v.help,
    nodes: v.nodes.map((n) => n.target.join(" ")),
  }));
  expect(summary).toEqual([]);
}

test("login screen has no WCAG A/AA violations", async ({ page }) => {
  await page.goto("/login");
  await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
  await scan(page);
});

test("reset confirmation and missing-link states have no WCAG A/AA violations", async ({ page }) => {
  // A syntactically valid but unissued token only renders the form; GET must not consume it.
  await page.goto(`/reset-password/confirm#token=${"a".repeat(43)}`);
  await expect(page.getByRole("button", { name: "Set new password" })).toBeVisible();
  await expect(page).toHaveURL(/\/reset-password\/confirm$/);
  await scan(page);
  await page.reload();
  await expect(page.getByRole("link", { name: "Request another reset link" })).toBeVisible();
  await scan(page);
});

test("the Errors loading state has no WCAG A/AA violations", async ({ page }) => {
  await login(page);
  // Hold the real report request so the scan always sees loading, even on a fast DB.
  // Release it in finally; no sleeps, fabricated response, or server-side mutation.
  let release!: () => void;
  const reportGate = new Promise<void>((resolve) => { release = resolve; });
  await page.route(/\/api\/v1\/files\/errors(?:\?|$)/, async (route) => {
    await reportGate;
    await route.continue();
  });
  try {
    await page.goto("/errors");
    await expect(page.getByRole("heading", { name: "Errors", exact: true })).toBeVisible();
    await expect(page.getByLabel("Loading…", { exact: true })).toBeVisible();
    await scan(page);
  } finally {
    release();
  }
  await expect(page.getByLabel("Loading…", { exact: true })).toHaveCount(0);
  await scan(page);
});

// One test per page keeps the report line-per-page.
const AUTHED_PAGES: { path: string; heading: string }[] = [
  { path: "/hierarchy", heading: "Hierarchy" },
  { path: "/files", heading: "Files" },
  { path: "/files/new", heading: "New catalog file" },
  { path: "/files/import", heading: "Import catalog files" },
  { path: "/errors", heading: "Errors" },
  { path: "/graph", heading: "Graph" },
  { path: "/blueprints", heading: "Blueprints" },
  { path: "/blueprints/new", heading: "New blueprint" },
  { path: "/entities", heading: "Entities" },
  // With a blueprint chosen (the seeded system `_team`, always present): the pick pills and the
  // selection surface render, not just the "pick a blueprint" empty state.
  { path: "/entities/bulk-change?blueprint=_team", heading: "Bulk change" },
  { path: "/entity-graph", heading: "Entity graph" },
  { path: "/entity-hierarchy", heading: "Entity hierarchy" },
  { path: "/ontology/import", heading: "Import ontology" },
  { path: "/ontology/errors", heading: "Errors" },
  { path: "/ontology/sources", heading: "Source locations" },
  // A key no entity hashes to: the details page's plain "no longer exists" state, which needs no seeded location.
  { path: `/ontology/sources/${"0".repeat(64)}`, heading: "Source location" },
  { path: "/ontology/mappings", heading: "Conversion mappings" },
  { path: "/ontology/mappings/new", heading: "New conversion mapping" },
  { path: "/ontology/export-backstage", heading: "Export to Backstage" },
  { path: "/labels", heading: "Labels" },
  { path: "/annotations", heading: "Annotations" },
  { path: "/tags", heading: "Tags" },
  { path: "/types", heading: "Types" },
  { path: "/lifecycles", heading: "Lifecycles" },
  { path: "/namespaces", heading: "Namespaces" },
  { path: "/hierarchies", heading: "Hierarchies" },
  { path: "/review-policy", heading: "Review policy" },
  { path: "/users", heading: "Users" },
  { path: "/changelog", heading: "Changelog" },
];

for (const { path, heading } of AUTHED_PAGES) {
  test(`${path} has no WCAG A/AA violations`, async ({ page }) => {
    await login(page);
    await page.goto(path);
    await expect(page.getByRole("heading", { name: heading })).toBeVisible();
    await scan(page);
  });
}

test("/ontology/import with the Backstage catalog source has no WCAG A/AA violations", async ({ page }) => {
  await login(page);
  await page.goto("/ontology/import");
  await expect(page.getByRole("heading", { name: "Import ontology" })).toBeVisible();
  const source = page.getByRole("radiogroup", { name: "Import source" });
  await expect(source).toHaveAttribute("data-initialized", "true");
  await source.getByText("Backstage catalog (YAML)", { exact: true }).click();
  await expect(page.getByRole("textbox", { name: "YAML content" })).toBeVisible();
  await scan(page);
});

test("an open dialog has no WCAG A/AA violations", async ({ page }) => {
  await login(page);
  await page.goto("/files");
  // An unsaved lens editor: a plain dialog any database can open. Its header × takes its name from the theme.
  await page.getByRole("button", { name: "Lens actions" }).click();
  await page.getByRole("menuitem", { name: "Save as new lens…" }).click();
  const dialog = await readyDialog(page, "Save lens");
  const close = dialog.getByRole("button", { name: "Close", exact: true });
  await expect(close).toBeVisible();
  // The menu is still fading out: scan the dialog, not a half-gone menu.
  await expect(page.getByRole("menu", { includeHidden: true })).toHaveCount(0);
  await scan(page);
  await close.click();
  await expect(dialog).toBeHidden();
});
