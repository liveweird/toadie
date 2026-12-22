import type { APIRequestContext, Page } from "@playwright/test";
import {
  expect,
  expectNoAccessibilityViolations,
  login,
  openFilters,
  readyDialog,
  rowOperation,
  test,
  uniqueText,
  waitForApi,
} from "./helpers";

// Entity review (2.72.0): the review marker, the Review status filter, the last review on the
// Entities list, the "Mark as reviewed" action with the actor in History, and the admin Review
// policy page; since 2.73.0 the bulk mark on the Bulk change page and the Review status filter the
// Entities list carries there. Every journey owns one throwaway `e2e-erev-*` blueprint and its entities, seeded and
// cleaned through the API (the journeys are about review, not about blueprint or entity curation).
// The review policy is ONE global document: this file is its only in-run writer, changes it by a
// single day at most, and restores the original values in a `finally`. Statuses come from the
// server, so the marker journey stubs ONLY the overlay response (`route.fulfill`) to make due and
// overdue deterministic; the filter, the mark and the history run against the real server.

type Headers = { Authorization: string };
type Seed = { blueprintId?: number; entityIds: number[] };
type Policy = { shouldReviewAfterDays: number; mustReviewAfterDays: number };

async function adminHeaders(page: Page): Promise<Headers> {
  const token = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(token !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  return { Authorization: `Bearer ${token}` };
}

async function createBlueprint(request: APIRequestContext, headers: Headers, seed: Seed, identifier: string): Promise<void> {
  const response = await request.post("/api/v1/blueprints", {
    headers,
    data: {
      identifier,
      title: "E2E Entity Review",
      schema: { properties: { stage: { type: "string", title: "Stage" } }, required: [] },
    },
  });
  expect(response.status()).toBe(201);
  seed.blueprintId = (await response.json()).id;
}

async function createEntity(
  request: APIRequestContext,
  headers: Headers,
  seed: Seed,
  blueprint: string,
  identifier: string,
  title: string,
): Promise<number> {
  const response = await request.post("/api/v1/entities", {
    headers,
    data: { blueprint, identifier, title, properties: { stage: "alpha" }, relations: {} },
  });
  expect(response.status()).toBe(201);
  const id: number = (await response.json()).id;
  seed.entityIds.push(id);
  return id;
}

/** Entities first, then the blueprint: leaves nothing behind. */
async function cleanUp(request: APIRequestContext, headers: Headers, seed: Seed): Promise<void> {
  for (const id of [...seed.entityIds].reverse()) {
    const deleted = await request.delete(`/api/v1/entities/${id}`, { headers });
    expect(deleted.status()).toBe(204);
  }
  if (seed.blueprintId) {
    const deleted = await request.delete(`/api/v1/blueprints/${seed.blueprintId}`, { headers });
    expect(deleted.status()).toBe(204);
  }
}

async function readEntity(request: APIRequestContext, headers: Headers, id: number) {
  const response = await request.get(`/api/v1/entities/${id}`, { headers });
  expect(response.status()).toBe(200);
  return (await response.json()) as {
    updatedAt: number;
    lastReviewedAt: number;
    reviewerName?: string;
  };
}

test("an administrator changes the review policy and a reload reads it back", async ({ page }) => {
  await login(page);
  const headers = await adminHeaders(page);
  const original = (await (await page.request.get("/api/v1/entity-review-policy", { headers })).json()) as Policy;
  expect(original.shouldReviewAfterDays).toBeGreaterThan(0);
  expect(original.mustReviewAfterDays).toBeGreaterThan(original.shouldReviewAfterDays);

  // A one-day change keeps every other journey's statuses where they were and the bounds intact.
  const changed: Policy = {
    shouldReviewAfterDays: original.shouldReviewAfterDays,
    mustReviewAfterDays: original.mustReviewAfterDays < 3650 ? original.mustReviewAfterDays + 1 : original.mustReviewAfterDays - 1,
  };

  try {
    await page.goto("/review-policy");
    await expect(page.getByRole("heading", { level: 2, name: "Review policy", exact: true })).toBeVisible();
    const should = page.getByRole("textbox", { name: "Review due after" });
    const must = page.getByRole("textbox", { name: "Review overdue after" });
    await expect(should).toHaveValue(String(original.shouldReviewAfterDays));
    await expect(must).toHaveValue(String(original.mustReviewAfterDays));
    await expect(page.getByRole("button", { name: "Save", exact: true })).toBeDisabled();
    await expectNoAccessibilityViolations(page);

    // An overdue period that is not longer than the due one is refused before any request.
    await must.fill(String(original.shouldReviewAfterDays));
    await page.getByRole("button", { name: "Save", exact: true }).click();
    await expect(page.getByText("Must be longer than the due period", { exact: true })).toBeVisible();

    await must.fill(String(changed.mustReviewAfterDays));
    const [saved] = await Promise.all([
      waitForApi(page, { method: "PUT", path: "/api/v1/entity-review-policy" }),
      page.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(saved.status()).toBe(204);
    await expect(page.getByText("Review policy saved", { exact: true })).toBeVisible();

    await page.reload();
    await expect(page.getByRole("textbox", { name: "Review overdue after" })).toHaveValue(String(changed.mustReviewAfterDays));
    await expect(page.getByRole("textbox", { name: "Review due after" })).toHaveValue(String(changed.shouldReviewAfterDays));
  } finally {
    const restored = await page.request.put("/api/v1/entity-review-policy", {
      headers,
      data: { shouldReviewAfterDays: original.shouldReviewAfterDays, mustReviewAfterDays: original.mustReviewAfterDays },
    });
    expect(restored.status()).toBe(204);
  }
});

test("marking an entity as reviewed records who did it in its history and changes nothing else", async ({ page }) => {
  await login(page);
  const headers = await adminHeaders(page);
  const seed: Seed = { entityIds: [] };
  const marker = uniqueText("e2e-erev");
  const identifier = `${marker}-m`;

  try {
    await createBlueprint(page.request, headers, seed, marker);
    const id = await createEntity(page.request, headers, seed, marker, identifier, "E2E Review Mark");
    const before = await readEntity(page.request, headers, id);
    expect(before.lastReviewedAt, "a created entity counts as reviewed").toBeGreaterThan(0);

    // 1. The entity's page names the last review, then the action confirms and records it.
    await page.goto(`/entities/${marker}/${identifier}`);
    await expect(page.getByRole("heading", { level: 2, name: "E2E Review Mark", exact: true })).toBeVisible();
    await expect(page.getByText("Last reviewed", { exact: true })).toBeVisible();
    await page.getByRole("button", { name: "Mark as reviewed", exact: true }).click();
    const dialog = await readyDialog(page, "Mark as reviewed?");
    const [marked] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/entities/${id}/review` }),
      dialog.getByRole("button", { name: "Mark as reviewed", exact: true }).click(),
    ]);
    expect(marked.status()).toBe(204);
    await expect(page.getByText("Marked as reviewed", { exact: true })).toBeVisible();
    await expect(dialog).toBeHidden();

    // 2. The stored entity: the review moved forward and names the admin; nothing else changed.
    const after = await readEntity(page.request, headers, id);
    expect(after.lastReviewedAt).toBeGreaterThanOrEqual(before.lastReviewedAt);
    expect(after.updatedAt, "a mark never writes updatedAt").toBe(before.updatedAt);
    expect(after.reviewerName, "the reviewer is recorded").toBeTruthy();
    await expect(page.getByText(new RegExp(` by ${after.reviewerName}$`))).toBeVisible();

    // 3. The history on the editor carries a plain sentence and the same person.
    await page.goto(`/entities/${id}/edit`);
    const historyHeading = page.getByRole("heading", { name: "History", exact: true });
    await expect(historyHeading).toBeVisible();
    const history = page.locator("div").filter({ has: historyHeading }).last();
    await expect(history.getByText("Marked as reviewed.", { exact: true })).toBeVisible();
    await expect(history.getByText(`${after.reviewerName} ·`, { exact: false }).first()).toBeVisible();
    const events = await page.request.get(`/api/v1/entities/${id}/events?page=1&pageSize=10`, { headers });
    const items = (await events.json()).items as { type: string; userName: string }[];
    expect(items.filter((event) => event.type === "REVIEWED").map((event) => event.userName)).toEqual([after.reviewerName]);

    // 4. The editor's own button is the same action, and it is off while the form has unsaved input.
    const mark = page.getByRole("button", { name: "Mark as reviewed", exact: true });
    await expect(mark).toBeEnabled();
    await page.getByRole("textbox", { name: "Title", exact: true }).fill("E2E Review Mark (edited)");
    await expect(mark).toBeDisabled();
  } finally {
    await cleanUp(page.request, headers, seed);
  }
});

test("a mark on an entity that changed since it was opened asks for a reload instead of marking it", async ({ page }) => {
  await login(page);
  const headers = await adminHeaders(page);
  const seed: Seed = { entityIds: [] };
  const marker = uniqueText("e2e-erev");
  const identifier = `${marker}-c`;

  try {
    await createBlueprint(page.request, headers, seed, marker);
    const id = await createEntity(page.request, headers, seed, marker, identifier, "E2E Review Original");

    await page.goto(`/entities/${marker}/${identifier}`);
    await expect(page.getByRole("heading", { level: 2, name: "E2E Review Original", exact: true })).toBeVisible();

    // Someone else saves the entity while this page is open.
    const replaced = await page.request.put(`/api/v1/entities/${id}`, {
      headers,
      data: { blueprint: marker, identifier, title: "E2E Review Changed", properties: { stage: "beta" }, relations: {} },
    });
    expect(replaced.status()).toBe(204);

    await page.getByRole("button", { name: "Mark as reviewed", exact: true }).click();
    const dialog = await readyDialog(page, "Mark as reviewed?");
    const [refused] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/entities/${id}/review` }),
      dialog.getByRole("button", { name: "Mark as reviewed", exact: true }).click(),
    ]);
    expect(refused.status()).toBe(409);
    await expect(dialog.getByText(/This entity changed since you opened it/)).toBeVisible();
    await expect(dialog.getByRole("button", { name: "Mark as reviewed", exact: true })).toHaveCount(0);

    // Reload shows the current copy; marking it then works.
    await dialog.getByRole("button", { name: "Reload", exact: true }).click();
    await expect(page.getByRole("heading", { level: 2, name: "E2E Review Changed", exact: true })).toBeVisible();
    await page.getByRole("button", { name: "Mark as reviewed", exact: true }).click();
    const second = await readyDialog(page, "Mark as reviewed?");
    const [marked] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/entities/${id}/review` }),
      second.getByRole("button", { name: "Mark as reviewed", exact: true }).click(),
    ]);
    expect(marked.status()).toBe(204);
  } finally {
    await cleanUp(page.request, headers, seed);
  }
});

test("the Entities list shows the review marker by shape, filters by review status and sorts by last review", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await login(page);
  const headers = await adminHeaders(page);
  const seed: Seed = { entityIds: [] };
  const marker = uniqueText("e2e-erev");
  const dueIdentifier = `${marker}-due`;
  const overdueIdentifier = `${marker}-over`;
  const currentIdentifier = `${marker}-cur`;

  try {
    await createBlueprint(page.request, headers, seed, marker);
    const dueId = await createEntity(page.request, headers, seed, marker, dueIdentifier, "E2E Review Due");
    const overdueId = await createEntity(page.request, headers, seed, marker, overdueIdentifier, "E2E Review Overdue");
    await createEntity(page.request, headers, seed, marker, currentIdentifier, "E2E Review Current");

    // The overlay is stubbed so the statuses are deterministic; the list and the filter stay real.
    await page.route("**/api/v1/entities/review-status", (route) =>
      route.fulfill({ json: { generatedAt: Date.now(), due: [dueId], overdue: [overdueId] } }),
    );

    await page.goto(`/entities?blueprint=${marker}`);
    const row = (identifier: string) => page.getByRole("row").filter({ has: page.getByRole("link", { name: identifier, exact: true }) });
    await expect(row(dueIdentifier)).toBeVisible();

    // 1. Due and overdue differ by their accessible name and tooltip; a current entity wears nothing.
    await expect(row(dueIdentifier).getByRole("img", { name: /^Review due/ })).toBeVisible();
    await expect(row(overdueIdentifier).getByRole("img", { name: /^Review overdue/ })).toBeVisible();
    await expect(row(currentIdentifier).getByRole("img", { name: /^Review/ })).toHaveCount(0);
    // The two markers are different shapes, not only different colours.
    const dueShape = await row(dueIdentifier).getByRole("img", { name: /^Review due/ }).locator("svg").innerHTML();
    const overdueShape = await row(overdueIdentifier).getByRole("img", { name: /^Review overdue/ }).locator("svg").innerHTML();
    expect(dueShape).not.toBe(overdueShape);

    // 2. The last review is the second line of the Updated cell, and the table does not scroll sideways.
    await expect(row(currentIdentifier)).toContainText(/Reviewed /);
    const sideways = await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth);
    expect(sideways, "the Entities list must fit a 1440 px viewport").toBe(false);

    // 3. The Review status filter rides the URL and narrows to what the server says (real data: all current).
    await openFilters(page);
    const filter = page.getByRole("combobox", { name: "Review status" });
    await filter.click();
    await page.getByRole("option", { name: "Overdue", exact: true }).click();
    await expect(page).toHaveURL(/reviewStatus=overdue/);
    await expect(page.getByRole("link", { name: currentIdentifier, exact: true })).toHaveCount(0);
    await filter.click();
    await page.getByRole("option", { name: "Current", exact: true }).click();
    await expect(page).toHaveURL(/reviewStatus=current/);
    await expect(page.getByRole("link", { name: currentIdentifier, exact: true })).toBeVisible();

    // 4. The Updated header's own sort control sorts by last review.
    const [sorted] = await Promise.all([
      page.waitForResponse((r) => new URL(r.url()).pathname === "/api/v1/entities" && r.url().includes("lastReviewedAt")),
      page.getByRole("button", { name: "Reviewed", exact: true }).click(),
    ]);
    expect(sorted.status()).toBe(200);
    await expect(page.getByRole("button", { name: "Reviewed", exact: true })).toHaveAttribute("aria-pressed", "true");

    // 5. The row menu carries the action; the entity page wears the same marker.
    await rowOperation(page, currentIdentifier, `Mark as reviewed: ${currentIdentifier}`);
    const dialog = await readyDialog(page, "Mark as reviewed?");
    await dialog.getByRole("button", { name: "Cancel", exact: true }).click();
    await expect(dialog).toBeHidden();
    await page.goto(`/entities/${marker}/${dueIdentifier}`);
    await expect(page.getByRole("img", { name: /^Review due/ })).toBeVisible();
  } finally {
    await cleanUp(page.request, headers, seed);
  }
});

test("bulk-marking a selection as reviewed records each entity in its history and skips the one that is gone", async ({ page }) => {
  await login(page);
  const headers = await adminHeaders(page);
  const seed: Seed = { entityIds: [] };
  const marker = uniqueText("e2e-erev");
  const identifiers = [`${marker}-a`, `${marker}-b`, `${marker}-c`];

  try {
    await createBlueprint(page.request, headers, seed, marker);
    const ids: number[] = [];
    for (const identifier of identifiers) {
      ids.push(await createEntity(page.request, headers, seed, marker, identifier, `E2E Bulk Review ${identifier.slice(-1)}`));
    }
    const before = await Promise.all(ids.map((id) => readEntity(page.request, headers, id)));

    // 1. The Entities list's Review status choice travels with the Bulk change link; the real server holds
    // every fresh entity as current, so "Overdue" shows nothing and the banner says why.
    await page.goto(`/entities?blueprint=${marker}`);
    await openFilters(page);
    await page.getByRole("combobox", { name: "Review status" }).click();
    await page.getByRole("option", { name: "Overdue", exact: true }).click();
    await expect(page).toHaveURL(/reviewStatus=overdue/);
    const bulkLink = page.getByRole("link", { name: "Bulk change", exact: true });
    await expect(bulkLink).toHaveAttribute("href", new RegExp(`blueprint=${marker}.*reviewStatus=overdue`));
    await bulkLink.click();
    await expect(page).toHaveURL(/\/entities\/bulk-change\?/);
    const banner = page.getByRole("alert").filter({ hasText: "Showing only entities with review status: Overdue" });
    await expect(banner).toBeVisible();
    await expect(page.getByText("Nothing to show — no entities of this blueprint match.")).toBeVisible();

    // 2. One click clears it: the filter leaves the URL and the three entities are listed.
    await banner.getByRole("button", { name: "Show all", exact: true }).click();
    await expect(banner).toHaveCount(0);
    await expect(page).not.toHaveURL(/reviewStatus/);
    await expect(page.getByText("Entities shown: 3", { exact: true })).toBeVisible();

    // 3. Select all three, then one of them is deleted behind the page's back before the mark.
    await page.getByRole("checkbox", { name: "Select all 3 entities" }).check();
    await expect(page.getByText("Selected: 3", { exact: true })).toBeVisible();
    const gone = ids[2];
    const deleted = await page.request.delete(`/api/v1/entities/${gone}`, { headers });
    expect(deleted.status()).toBe(204);
    seed.entityIds = seed.entityIds.filter((id) => id !== gone);

    // 4. ONE confirm names the count; the result lists a row per entity.
    await page.getByRole("button", { name: "Mark as reviewed", exact: true }).click();
    const dialog = await readyDialog(page, "Mark as reviewed");
    await expect(dialog.getByText("Mark 3 entities as reviewed?")).toBeVisible();
    const [marked] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/entities/bulk-review" }),
      dialog.getByRole("button", { name: "Mark 3 as reviewed", exact: true }).click(),
    ]);
    expect(marked.status()).toBe(200);
    const body = (await marked.json()) as { bulkId: string; results: { id: number; status: string }[] };
    expect(body.results.map((row) => [row.id, row.status])).toEqual([
      [ids[0], "REVIEWED"],
      [ids[1], "REVIEWED"],
      [gone, "STALE"],
    ]);
    await expect(dialog.getByText("Reviewed: 2, not reviewed: 1.")).toBeVisible();
    await expect(dialog.getByText("Skipped", { exact: true })).toBeVisible();
    await dialog.getByRole("button", { name: "Close", exact: true }).last().click();
    await expect(dialog).toBeHidden();

    // 5. Each marked entity: the reviewer is the admin, its content stamp is untouched, and its History holds ONE bulk entry
    // carrying the run's id.
    for (const [index, id] of [ids[0], ids[1]].entries()) {
      const after = await readEntity(page.request, headers, id);
      expect(after.updatedAt, "a mark never writes updatedAt").toBe(before[index].updatedAt);
      expect(after.lastReviewedAt).toBeGreaterThanOrEqual(before[index].lastReviewedAt);
      expect(after.reviewerName, "the reviewer is recorded").toBeTruthy();
      const events = await page.request.get(`/api/v1/entities/${id}/events?page=1&pageSize=10`, { headers });
      const reviewed = ((await events.json()).items as { type: string; userName: string; params: Record<string, string> }[]).filter(
        (event) => event.type === "REVIEWED",
      );
      expect(reviewed.map((event) => event.userName)).toEqual([after.reviewerName]);
      expect(reviewed[0].params).toEqual({ origin: "bulk", bulkId: body.bulkId });
    }
    await page.goto(`/entities/${ids[0]}/edit`);
    await expect(page.getByText("Marked as reviewed in a bulk action.", { exact: true })).toBeVisible();
  } finally {
    await cleanUp(page.request, headers, seed);
  }
});

test("the Entity graph and the Entity hierarchy wear the review marker beside the name and filter by review status", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await login(page);
  const headers = await adminHeaders(page);
  const seed: Seed = { entityIds: [] };
  const marker = uniqueText("e2e-erev");
  const dueIdentifier = `${marker}-due`;
  const overdueIdentifier = `${marker}-over`;
  const currentIdentifier = `${marker}-cur`;
  // The run's marker in each title: the rows are found by title, and parallel specs seed alike ones.
  const dueTitle = `E2E Review Due ${marker}`;
  const overdueTitle = `E2E Review Overdue ${marker}`;
  const currentTitle = `E2E Review Current ${marker}`;

  try {
    await createBlueprint(page.request, headers, seed, marker);
    const dueId = await createEntity(page.request, headers, seed, marker, dueIdentifier, dueTitle);
    const overdueId = await createEntity(page.request, headers, seed, marker, overdueIdentifier, overdueTitle);
    await createEntity(page.request, headers, seed, marker, currentIdentifier, currentTitle);

    // Both canvases read the SAME overlay, once each; stubbing it makes the statuses deterministic
    // while the graph itself stays real.
    await page.route("**/api/v1/entities/review-status", (route) =>
      route.fulfill({ json: { generatedAt: Date.now(), due: [dueId], overdue: [overdueId] } }),
    );

    // 1. The Entity graph: a node wears the marker next to its title; a current one wears nothing.
    await page.goto("/entity-graph");
    await expect(page.getByRole("heading", { name: "Entity graph" })).toBeVisible();
    await openFilters(page);
    await page.getByRole("textbox", { name: "Search" }).fill(marker);
    const node = (identifier: string) =>
      page.locator(".react-flow__node").filter({ has: page.getByText(identifier, { exact: true }) });
    await expect(node(dueIdentifier)).toBeVisible();
    await expect(node(dueIdentifier).getByRole("img", { name: /^Review due/ })).toBeVisible();
    await expect(node(overdueIdentifier).getByRole("img", { name: /^Review overdue/ })).toBeVisible();
    await expect(node(currentIdentifier).getByRole("img", { name: /^Review/ })).toHaveCount(0);
    // The node keeps its title and identifier text beside the marker.
    await expect(node(dueIdentifier).getByText(dueTitle, { exact: true })).toBeVisible();

    // 2. The Entity hierarchy: the row's identity wears the marker beside the title.
    await page.goto("/entity-hierarchy");
    await expect(page.getByRole("heading", { name: "Entity hierarchy" })).toBeVisible();
    await openFilters(page);
    await page.getByRole("textbox", { name: "Search" }).fill(marker);
    const identity = (title: string) => page.getByText(title, { exact: true }).locator("..");
    await expect(page.getByText(currentTitle, { exact: true })).toBeVisible();
    await expect(identity(dueTitle).getByRole("img", { name: /^Review due/ })).toBeVisible();
    await expect(identity(overdueTitle).getByRole("img", { name: /^Review overdue/ })).toBeVisible();
    await expect(identity(currentTitle).getByRole("img", { name: /^Review/ })).toHaveCount(0);
    // The row's controls keep their names.
    await expect(page.getByRole("button", { name: `Operations for ${dueTitle}` })).toBeVisible();

    // 3. The Review status filter asks the REAL server, for which three fresh entities are current:
    // "Overdue" hides them all, "Current" brings them back, and the choice rides the Bulk change link.
    const reviewStatus = page.getByRole("combobox", { name: "Review status" });
    await reviewStatus.click();
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/entities/graph?") && r.url().includes("reviewStatus=OVERDUE") && r.ok()),
      page.getByRole("option", { name: "Overdue", exact: true }).click(),
    ]);
    await expect(page.getByText(currentTitle, { exact: true })).toHaveCount(0);
    await expect(page.getByRole("link", { name: "Bulk change" })).toHaveAttribute("href", /reviewStatus=overdue/);
    await reviewStatus.click();
    await page.getByRole("option", { name: "Current", exact: true }).click();
    await expect(page.getByText(currentTitle, { exact: true })).toBeVisible();

    // 4. The Entity graph keeps its own choice (filters are stored per view) and narrows the same way.
    await page.goto("/entity-graph");
    await expect(node(currentIdentifier)).toBeVisible();
    await page.getByRole("combobox", { name: "Review status" }).click();
    await page.getByRole("option", { name: "Overdue", exact: true }).click();
    await expect(node(currentIdentifier)).toHaveCount(0);
    await page.getByRole("combobox", { name: "Review status" }).click();
    await page.getByRole("option", { name: "Current", exact: true }).click();
    await expect(node(currentIdentifier)).toBeVisible();
  } finally {
    await cleanUp(page.request, headers, seed);
  }
});
