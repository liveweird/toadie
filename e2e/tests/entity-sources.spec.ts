import { readFile } from "node:fs/promises";
import { expect, expectNoAccessibilityViolations, login, openFilters, rowOperation, test, uniqueText } from "./helpers";

// The Source locations journey (2.63.0) on one throwaway blueprint and three entities, with NO external network: two
// entities share one never-fetched address on an unknown host (a "Not tracked" location with a count of 2), the third
// carries a GitHub repository page (a "Not a file" location with the hint). Nothing here calls either address — the pages
// only read the stored addresses. The unique marker rides every address and narrows the list through the Address filter, so
// the shared database never matters.
test("source locations group entities by address, open to their entities, export them and disappear with the last entity", async ({
  page,
}) => {
  await login(page);
  const token = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(token !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const headers = { Authorization: `Bearer ${token}` };

  const marker = uniqueText("e2e-esrc");
  const shared = `https://example.test/${marker}/catalog.json`;
  const repoPage = `https://github.com/${marker}-org/catalog`;
  const identifiers = { a: `${marker}-a`, b: `${marker}-b`, c: `${marker}-c` };
  const entityIds: number[] = [];
  let blueprintId: number | undefined;

  const createEntity = async (identifier: string, sourceUrl: string) => {
    const response = await page.request.post("/api/v1/entities", {
      headers,
      data: { blueprint: marker, identifier, title: `Title ${identifier}`, properties: {}, relations: {}, sourceUrl },
    });
    expect(response.status()).toBe(201);
    entityIds.push((await response.json()).id);
  };

  try {
    const blueprint = await page.request.post("/api/v1/blueprints", {
      headers,
      data: { identifier: marker, title: "E2E Source Locations", schema: { properties: {}, required: [] } },
    });
    expect(blueprint.status()).toBe(201);
    blueprintId = (await blueprint.json()).id;
    await createEntity(identifiers.a, shared);
    await createEntity(identifiers.b, shared);
    await createEntity(identifiers.c, repoPage);

    // 1. The list has its own nav leaf and one row per address.
    await page.goto("/entities");
    await page.getByRole("link", { name: "Source locations", exact: true }).click();
    await expect(page).toHaveURL(/\/ontology\/sources$/);
    await expect(page.getByRole("heading", { name: "Source locations", exact: true })).toBeVisible();
    await openFilters(page);
    await page.getByRole("textbox", { name: "Address" }).fill(marker);
    await expect(page.getByText("2 total")).toBeVisible();

    const sharedRow = page.getByRole("row").filter({ hasText: shared });
    await expect(sharedRow.getByRole("cell", { name: "2", exact: true })).toBeVisible();
    await expect(sharedRow.getByText("Never synced", { exact: true })).toBeVisible();
    await expect(sharedRow.getByText("Not tracked (GitHub and GitLab only)")).toBeVisible();
    // The address is a link out (httpLink accepts https) that opens a new tab without an opener.
    await expect(sharedRow.getByRole("link", { name: /Open the address on example\.test/ })).toHaveAttribute("rel", "noreferrer");

    const repoRow = page.getByRole("row").filter({ hasText: repoPage });
    await expect(repoRow.getByText("GitHub", { exact: true })).toBeVisible();
    await expect(repoRow.getByText("Not a file", { exact: true })).toBeVisible();
    await expect(repoRow.getByText(/blob or raw link/)).toBeVisible();
    await expectNoAccessibilityViolations(page);

    // 2. A location opens by key: its facts and the entities linked to it.
    await sharedRow.getByRole("link", { name: shared }).click();
    await expect(page).toHaveURL(/\/ontology\/sources\/[0-9a-f]{64}$/);
    await expect(page.getByRole("heading", { name: "Source location", exact: true })).toBeVisible();
    await expect(page.getByRole("link", { name: identifiers.a })).toBeVisible();
    await expect(page.getByRole("link", { name: identifiers.b })).toBeVisible();
    await expect(page.getByRole("link", { name: identifiers.c })).toHaveCount(0);
    expect(page.url()).not.toContain("example.test");
    await expectNoAccessibilityViolations(page);

    // 3. Export JSON downloads one bare array of the location's two entities, named by the key.
    const [download] = await Promise.all([
      page.waitForEvent("download"),
      page.getByRole("button", { name: "Export JSON" }).click(),
    ]);
    expect(download.suggestedFilename()).toMatch(/^toadie-source-[0-9a-f]{12}\.json$/);
    const exported = JSON.parse(await readFile((await download.path())!, "utf8")) as Array<{ identifier: string }>;
    expect(exported.map((document) => document.identifier).sort()).toEqual([identifiers.a, identifiers.b]);

    // 4. The row menu's Details item reaches the same page from the list.
    await page.goto("/ontology/sources");
    await openFilters(page);
    await page.getByRole("textbox", { name: "Address" }).fill(marker);
    await rowOperation(page, repoPage, "Details");
    await expect(page.getByRole("link", { name: identifiers.c })).toBeVisible();
    const detailsUrl = page.url();

    // 5. A location lives while an active entity carries its address: deleting the last one leaves the page's plain "gone" state.
    const removed = await page.request.delete(`/api/v1/entities/${entityIds[2]}`, { headers });
    expect(removed.status()).toBe(204);
    entityIds.pop();
    await page.goto(detailsUrl);
    await expect(page.getByRole("heading", { name: "Source location", exact: true })).toBeVisible();
    await expect(page.getByText(/no longer exists/)).toBeVisible();
    await page.getByRole("link", { name: "Back to source locations" }).click();
    await openFilters(page);
    await page.getByRole("textbox", { name: "Address" }).fill(marker);
    await expect(page.getByText("1 total")).toBeVisible();
    await expect(page.getByRole("row").filter({ hasText: repoPage })).toHaveCount(0);
  } finally {
    for (const id of entityIds) {
      const deleted = await page.request.delete(`/api/v1/entities/${id}`, { headers });
      expect(deleted.status()).toBe(204);
    }
    if (blueprintId) {
      const deleted = await page.request.delete(`/api/v1/blueprints/${blueprintId}`, { headers });
      expect(deleted.status()).toBe(204);
    }
  }
});
