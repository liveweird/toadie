import type { Page } from "@playwright/test";
import { ADMIN, expect, expectNoAccessibilityViolations, login, rowOperation, signOut, test, uniqueText } from "./helpers";

// Entity pages and shareable links (2.44.0): the read-only page at `/entities/<blueprint>/<identifier>`
// (or `/entities/view?blueprint=&identifier=` for an identity a path cannot carry), Copy link, and the
// round trip through sign-in. The fixture is one self-related blueprint with a hostile target identity
// (a slash, a backslash, an apostrophe, a plus, a non-ASCII letter and a trailing dot) so the whole
// path from the clipboard back to the page is exercised on the identity that breaks naive links.
// Clipboard permissions are granted on each context that copies (the suite's first clipboard use).

const PASSWORD = "changeme";

/** Fill the sign-in form the way a visitor bounced from a deep link does (never `login()`, which resets to /login and would drop the return address). */
async function signInFromGuard(page: Page): Promise<void> {
  await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
  await page.getByRole("textbox", { name: "Email" }).fill(ADMIN);
  await page.getByRole("textbox", { name: "Password" }).fill(PASSWORD);
  await page.getByRole("button", { name: "Sign in", exact: true }).click();
}

test("a copied entity link opens the entity's page, through sign-in when needed", async ({ page, browser }) => {
  await login(page);
  await page.context().grantPermissions(["clipboard-read", "clipboard-write"]);
  const adminToken = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(adminToken !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const authHeaders = { Authorization: `Bearer ${adminToken}` };

  const marker = uniqueText("e2e-elink");
  const mainIdentifier = `${marker}-m`;
  const targetIdentifier = `${marker}-t/ż'+=:@\\x.`;
  const mainTitle = "E2E Link Main";
  const targetTitle = "E2E Link Target";
  const origin = new URL(page.url()).origin;

  let blueprintId: number | undefined;
  let mainId: number | undefined;
  let targetId: number | undefined;
  let otherContext: Awaited<ReturnType<typeof browser.newContext>> | undefined;

  try {
    // Seed: a self-related blueprint (an enum, a url property, a depends_on relation), the target
    // with the hostile identity, and a main entity relating to it. The API is the setup; the
    // journey is the links.
    const blueprintResp = await page.request.post("/api/v1/blueprints", {
      headers: authHeaders,
      data: {
        identifier: marker,
        title: "E2E Entity Links",
        schema: {
          properties: {
            stage: { type: "string", title: "Stage", enum: ["alpha", "beta"] },
            docs: { type: "string", title: "Docs", format: "url" },
          },
          required: [],
        },
        relations: { depends_on: { title: "Depends on", target: marker, required: false, many: false } },
      },
    });
    expect(blueprintResp.status()).toBe(201);
    blueprintId = (await blueprintResp.json()).id;

    const targetResp = await page.request.post("/api/v1/entities", {
      headers: authHeaders,
      data: { blueprint: marker, identifier: targetIdentifier, title: targetTitle, properties: {}, relations: {} },
    });
    expect(targetResp.status()).toBe(201);
    targetId = (await targetResp.json()).id;

    const mainResp = await page.request.post("/api/v1/entities", {
      headers: authHeaders,
      data: {
        blueprint: marker,
        identifier: mainIdentifier,
        title: mainTitle,
        properties: { stage: "alpha", docs: "https://docs.example.test/elink" },
        relations: { depends_on: targetIdentifier },
      },
    });
    expect(mainResp.status()).toBe(201);
    mainId = (await mainResp.json()).id;

    // 1. Copy link from the Entities list's row menu puts the absolute identity address on the
    // clipboard and confirms with a toast.
    await page.goto(`/entities?blueprint=${marker}`);
    await rowOperation(page, mainIdentifier, "Copy link");
    await expect(page.getByText("Link copied")).toBeVisible();
    const mainLink = await page.evaluate(() => navigator.clipboard.readText());
    expect(mainLink).toBe(`${origin}/entities/${marker}/${mainIdentifier}`);

    // 2. Someone signed out opens it: sign-in first, then the link itself — the entity's page.
    otherContext = await browser.newContext();
    await otherContext.grantPermissions(["clipboard-read", "clipboard-write"]);
    const other = await otherContext.newPage();
    await other.goto(mainLink);
    await signInFromGuard(other);
    await expect(other).toHaveURL(mainLink);
    await expect(other.getByRole("heading", { level: 2, name: mainTitle, exact: true })).toBeVisible();
    const properties = other.getByRole("group", { name: "Properties" });
    await expect(properties.getByText("alpha", { exact: true })).toBeVisible();
    await expect(properties.getByRole("link", { name: /docs\.example\.test/ })).toHaveAttribute(
      "href",
      "https://docs.example.test/elink",
    );
    await expectNoAccessibilityViolations(other);

    // 3. The relation is a link to the target's page. The target's identity cannot ride a path
    // (a slash and a backslash), so its address is the query form — and its Copy link writes
    // exactly the address the browser is on.
    await other.getByRole("group", { name: "Relations" }).getByRole("link", { name: targetIdentifier, exact: true }).click();
    await expect(other.getByRole("heading", { level: 2, name: targetTitle, exact: true })).toBeVisible();
    const targetUrl = new URL(other.url());
    expect(targetUrl.pathname).toBe("/entities/view");
    expect(targetUrl.searchParams.get("blueprint")).toBe(marker);
    expect(targetUrl.searchParams.get("identifier")).toBe(targetIdentifier);
    await other.getByRole("button", { name: "Copy link" }).click();
    await expect(other.getByText("Link copied")).toBeVisible();
    const targetLink = await other.evaluate(() => navigator.clipboard.readText());
    expect(targetLink).toBe(other.url());

    // 4. The hostile identity survives a full sign-out / sign-in round trip: the copied link
    // comes back byte for byte and lands on the same entity.
    await signOut(other);
    await other.goto(targetLink);
    await signInFromGuard(other);
    await expect(other).toHaveURL(targetLink);
    await expect(other.getByRole("heading", { level: 2, name: targetTitle, exact: true })).toBeVisible();

    // 5. The page's Edit opens the id-based editor.
    await other.goto(mainLink);
    await other.getByRole("link", { name: "Edit", exact: true }).click();
    await expect(other).toHaveURL(new RegExp(`/entities/${mainId}/edit$`));
    await expect(other.getByRole("heading", { level: 2, name: "Edit entity", exact: true })).toBeVisible();

    // 6. The editor's own address is unchanged: Hammurabi's deep link still opens it.
    await other.goto(`/entities/${mainId}/edit`);
    await expect(other.getByRole("heading", { level: 2, name: "Edit entity", exact: true })).toBeVisible();
  } finally {
    await otherContext?.close();
    for (const id of [mainId, targetId]) {
      if (id) {
        const deleted = await page.request.delete(`/api/v1/entities/${id}`, { headers: authHeaders });
        expect(deleted.status()).toBe(204);
      }
    }
    if (blueprintId) {
      const deleted = await page.request.delete(`/api/v1/blueprints/${blueprintId}`, { headers: authHeaders });
      expect(deleted.status()).toBe(204);
    }
  }
});

test("an entity link that matches nothing says so", async ({ page }) => {
  await login(page);
  const blueprint = uniqueText("e2e-elink-none");
  const identifier = uniqueText("ghost");

  // An identity nothing answers to names itself and offers the way back — never the not-found page.
  await page.goto(`/entities/${blueprint}/${identifier}`);
  await expect(page.getByText(`No entity "${identifier}" in blueprint "${blueprint}".`, { exact: false })).toBeVisible();
  await expect(page.getByRole("link", { name: "Back to entities" }).first()).toBeVisible();
  await expect(page.getByRole("heading", { name: "Page not found" })).toHaveCount(0);

  // A query-form address without its identity goes to the Entities list.
  await page.goto("/entities/view");
  await expect(page).toHaveURL(/\/entities$/);
  await expect(page.getByRole("heading", { level: 2, name: "Entities", exact: true })).toBeVisible();
});
