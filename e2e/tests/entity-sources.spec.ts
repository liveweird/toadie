import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { readFile } from "node:fs/promises";
import { expect, expectNoAccessibilityViolations, login, openFilters, readyDialog, rowOperation, test, uniqueText } from "./helpers";

// The Source locations journey (2.63.0, remote state 2.64.0) on one throwaway blueprint and four entities, with NO external
// network: two entities share one never-fetched address on an unknown host (a "Not tracked" location with a count of 2), the
// third carries a GitHub repository page (a "Not a file" location with the hint), the fourth a GitHub file pinned to a commit
// id. Nothing here calls any address, and the server calls no provider either: only the pinned file asks for its remote state,
// and the server answers a pinned commit without a provider call. The unique marker rides every address and narrows the list
// through the Address filter, so the shared database never matters.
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
  const pinned = `https://github.com/${marker}-pin/catalog/blob/${"a".repeat(40)}/services.json`;
  const identifiers = { a: `${marker}-a`, b: `${marker}-b`, c: `${marker}-c`, d: `${marker}-d` };
  const remoteStateRequests: string[] = [];
  page.on("request", (request) => {
    if (request.url().includes("/remote-state")) remoteStateRequests.push(request.url());
  });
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
    await createEntity(identifiers.d, pinned);

    // 1. The list has its own nav leaf and one row per address.
    await page.goto("/entities");
    await page.getByRole("link", { name: "Source locations", exact: true }).click();
    await expect(page).toHaveURL(/\/ontology\/sources$/);
    await expect(page.getByRole("heading", { name: "Source locations", exact: true })).toBeVisible();
    await openFilters(page);
    await page.getByRole("textbox", { name: "Address" }).fill(marker);
    await expect(page.getByText("3 total")).toBeVisible();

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

    // 1b. Remote state (2.64.0): only the repository FILE asks, and a pinned commit is answered without a provider call.
    const pinnedRow = page.getByRole("row").filter({ hasText: pinned });
    await expect(pinnedRow.getByText("Pinned to a commit", { exact: true })).toBeVisible();
    for (const row of [sharedRow, repoRow]) await expect(row.getByText("—", { exact: true })).toBeVisible();
    await expect(page.getByRole("columnheader", { name: "Last modified in repository" })).toBeVisible();
    // Judged by this run's own location keys: the unfiltered first page may show (and ask for) other rows of a shared database.
    const asked = (address: string) => {
      const key = createHash("sha256").update(address).digest("hex");
      return remoteStateRequests.filter((url) => url.endsWith(`/api/v1/entity-sources/${key}/remote-state`)).length;
    };
    expect(asked(pinned)).toBe(1);
    expect(asked(shared)).toBe(0);
    expect(asked(repoPage)).toBe(0);
    expect(remoteStateRequests.filter((url) => url.includes(marker))).toEqual([]);
    // "Check now" is offered neither for an address that is not a file nor for a pinned commit, which cannot change (2.67.0).
    for (const row of [repoRow, pinnedRow]) {
      await row.getByRole("button", { name: /^Operations for / }).click();
      await expect(page.getByRole("menuitem", { name: "Details" })).toBeVisible();
      await expect(page.getByRole("menuitem", { name: "Check now" })).toHaveCount(0);
      await page.keyboard.press("Escape");
      await expect(page.getByRole("menuitem", { name: "Details" })).toHaveCount(0);
    }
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
    entityIds.splice(2, 1);
    await page.goto(detailsUrl);
    await expect(page.getByRole("heading", { name: "Source location", exact: true })).toBeVisible();
    await expect(page.getByText(/no longer exists/)).toBeVisible();
    await page.getByRole("link", { name: "Back to source locations" }).click();
    await openFilters(page);
    await page.getByRole("textbox", { name: "Address" }).fill(marker);
    await expect(page.getByText("2 total")).toBeVisible();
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

// This entity or the whole source (2.91.0), with no network: the address is on a reserved host and nothing here fetches it.
test("an entity joins a source in use from the editor, and its export and sync then offer the whole source", async ({ page }) => {
  await login(page);
  const token = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(token !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const headers = { Authorization: `Bearer ${token}` };
  const marker = uniqueText("e2e-ejoin");
  const shared = `https://example.test/${marker}/catalog.json`;
  const [member, joining] = [`${marker}-a`, `${marker}-b`];
  const entityIds: number[] = [];
  let blueprintId: number | undefined;

  try {
    const blueprint = await page.request.post("/api/v1/blueprints", {
      headers,
      data: { identifier: marker, title: "E2E Shared Source", schema: { properties: {}, required: [] } },
    });
    expect(blueprint.status()).toBe(201);
    blueprintId = (await blueprint.json()).id;
    for (const [identifier, sourceUrl] of [[member, shared], [joining, undefined]] as const) {
      const created = await page.request.post("/api/v1/entities", {
        headers,
        data: { blueprint: marker, identifier, title: `Title ${identifier}`, properties: {}, relations: {}, sourceUrl },
      });
      expect(created.status()).toBe(201);
      entityIds.push((await created.json()).id);
    }

    // 1. Alone at its source, an entity exports at once.
    await page.goto(`/entities?blueprint=${encodeURIComponent(marker)}`);
    await expect(page.getByRole("link", { name: member, exact: true })).toBeVisible();
    const [single] = await Promise.all([page.waitForEvent("download"), rowOperation(page, member, `Export ${member} as JSON`)]);
    expect(single.suggestedFilename()).toBe(`toadie-entity-${marker}-${member}.json`);

    // 2. The other entity picks the same address from the ones in use; what is typed never reaches a URL.
    const listed: string[] = [];
    page.on("request", (request) => {
      if (request.url().includes("/api/v1/entity-sources")) listed.push(request.url());
    });
    await page.goto(`/entities/${entityIds[1]}/edit`);
    const field = page.getByRole("combobox", { name: "Source URL" });
    await field.click();
    await field.fill(marker);
    await page.getByRole("option", { name: new RegExp(marker) }).click();
    await expect(field).toHaveValue(shared);
    await expect(page.getByText(/1 entity already uses this source/)).toBeVisible();
    expect(listed.length).toBeGreaterThan(0);
    expect(listed.filter((url) => url.includes(marker))).toEqual([]);
    await expectNoAccessibilityViolations(page);
    await page.getByRole("button", { name: "Save" }).click();
    await expect(page).toHaveURL(/\/entities\?blueprint=.+$/);

    // 3. Now its export asks, with the whole source preselected, and downloads both entities as one array.
    await rowOperation(page, joining, `Export ${joining} as JSON`);
    const question = await readyDialog(page, `Export JSON — ${joining}`);
    await expect(question.getByRole("radio", { name: "All 2 entities of this source" })).toBeChecked();
    await expectNoAccessibilityViolations(page, { include: ["[role=dialog]"] });
    const [all] = await Promise.all([page.waitForEvent("download"), question.getByRole("button", { name: "Export JSON" }).click()]);
    const exported = JSON.parse(await readFile((await all.path())!, "utf8")) as Array<{ identifier: string }>;
    expect(exported.map((document) => document.identifier).sort()).toEqual([member, joining]);
    await expect(page.getByRole("dialog")).toBeHidden();

    // 4. Its sync asks too, with just this entity preselected.
    await rowOperation(page, joining, `Sync ${joining} from source`);
    const sync = await readyDialog(page, `Sync from source — ${joining}`);
    await expect(sync.getByRole("radio", { name: "Just this entity" })).toBeChecked();
    await expect(sync.getByText(/In Toadie 2 entities use it/)).toBeVisible();
    await sync.getByRole("button", { name: "Cancel" }).click();
    await expect(page.getByRole("dialog")).toBeHidden();
  } finally {
    for (const id of entityIds) {
      expect((await page.request.delete(`/api/v1/entities/${id}`, { headers })).status()).toBe(204);
    }
    if (blueprintId) expect((await page.request.delete(`/api/v1/blueprints/${blueprintId}`, { headers })).status()).toBe(204);
  }
});

// Smart sync (2.65.0) against a REAL public file: `e2e/fixtures/entity-source-sync.json`, read from raw.githubusercontent.com at an
// immutable COMMIT by the app container, the `blueprint-sync.spec.ts` idiom and its pin rule: after ANY edit of the fixture,
// commit and push it FIRST, then set FIXTURE_COMMIT. The blueprint and identifiers are RESERVED for this journey; a leftover of a
// crashed run is removed up front.
const FIXTURE_REPO_PATH = "e2e/fixtures/entity-source-sync.json";
const FIXTURE_COMMIT = "12fe09b45dc2b54006679fe400285e170dec0e55";
const FIXTURE_SOURCE_URL = `https://raw.githubusercontent.com/liveweird/toadie/${FIXTURE_COMMIT}/${FIXTURE_REPO_PATH}`;
const FIXTURE_BLUEPRINT = "e2e_source_sync_fixture";

test("syncing a source file asks about an entity changed in both places, keeps the Toadie version, and does not ask again", async ({
  page,
}) => {
  await login(page);
  const token = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(token !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const headers = { Authorization: `Bearer ${token}` };
  type FixtureDocument = { blueprint: string; identifier: string; title: string; properties: Record<string, string> };
  const fixture = JSON.parse(readFileSync(new URL("../fixtures/entity-source-sync.json", import.meta.url), "utf8")) as FixtureDocument[];

  const entities = async () => {
    const response = await page.request.get(`/api/v1/entities?blueprint=${FIXTURE_BLUEPRINT}&pageSize=100`, { headers });
    expect(response.status()).toBe(200);
    return (await response.json()).items as Array<{ id: number; identifier: string; title: string; updatedAt: number; sourceUrl?: string }>;
  };
  const cleanUp = async () => {
    for (const entity of await entities()) {
      expect((await page.request.delete(`/api/v1/entities/${entity.id}`, { headers })).status()).toBe(204);
    }
    const listed = await page.request.get("/api/v1/blueprints?pageSize=100", { headers });
    const blueprint = ((await listed.json()).items as Array<{ id: number; identifier: string }>).find((b) => b.identifier === FIXTURE_BLUEPRINT);
    if (blueprint) expect((await page.request.delete(`/api/v1/blueprints/${blueprint.id}`, { headers })).status()).toBe(204);
  };

  // The app, not the runner, must be able to read the file: missing outbound network skips locally and fails in CI.
  const probe = await page.request.post("/api/v1/entities/fetch", { headers, data: { url: FIXTURE_SOURCE_URL } });
  if (probe.status() !== 200) {
    const detail = ((await probe.json().catch(() => ({}))) as { detail?: string }).detail ?? "";
    const offline = !/HTTP \d+/.test(detail);
    test.skip(offline && !process.env.CI, `the app cannot reach the pinned source file: ${detail}`);
    expect(probe.status(), `the pinned source ${FIXTURE_SOURCE_URL} must be readable: ${detail}`).toBe(200);
  }
  expect(JSON.parse((await probe.json()).content), "the pinned source must equal the fixture in this checkout").toEqual(fixture);

  await cleanUp();
  try {
    const blueprint = await page.request.post("/api/v1/blueprints", {
      headers,
      data: {
        identifier: FIXTURE_BLUEPRINT,
        title: "E2E Source Sync",
        schema: { properties: { label: { type: "string", title: "Label" } }, required: [] },
      },
    });
    expect(blueprint.status()).toBe(201);

    // An earlier import of "the file": two entities in an older version, plus one the file no longer holds. The third is new.
    const older = (document: FixtureDocument) => ({ ...document, properties: { label: "older" } });
    const left = { ...older(fixture[0]), identifier: "e2e-source-sync-left", title: "Left the file" };
    const seeded = await page.request.post("/api/v1/entities/import", {
      headers,
      data: { documents: [older(fixture[0]), older(fixture[1]), left], sourceUrl: FIXTURE_SOURCE_URL },
    });
    expect(seeded.status()).toBe(200);
    // Then somebody edits one of them in Toadie.
    const conflict = (await entities()).find((entity) => entity.identifier === fixture[1].identifier)!;
    const edited = await page.request.put(`/api/v1/entities/${conflict.id}`, {
      headers,
      data: { ...older(fixture[1]), properties: { label: "edited in Toadie" }, sourceUrl: FIXTURE_SOURCE_URL },
    });
    expect(edited.status()).toBe(204);

    // And somebody links a new entity to the file, which does not hold it yet (2.91.0).
    const linked = await page.request.post("/api/v1/entities", {
      headers,
      data: { ...older(fixture[0]), identifier: "e2e-source-sync-added", title: "Added in Toadie", relations: {}, sourceUrl: FIXTURE_SOURCE_URL },
    });
    expect(linked.status()).toBe(201);

    // 1. The dialog sorts the file's entities by what happened to them, and decides nothing for the conflict.
    await page.goto("/ontology/sources");
    await openFilters(page);
    await page.getByRole("textbox", { name: "Address" }).fill(FIXTURE_COMMIT);
    await rowOperation(page, FIXTURE_SOURCE_URL, "Sync from source");
    let dialog = await readyDialog(page, "Sync from source");
    const decision = dialog.getByRole("radiogroup", { name: new RegExp(`Decision for .*${fixture[1].identifier}`) });
    await expect(decision).toBeVisible();
    await expect(decision.getByRole("radio", { checked: true })).toHaveCount(0);
    for (const group of ["Needs your decision", "Updates from the file", "New in the file", "No longer in the file", "Not in the file yet"]) {
      await expect(dialog.getByRole("group", { name: group })).toBeVisible();
    }
    await expect(dialog.getByText(/1 entity is still undecided/)).toBeVisible();
    // The differences say whose change is whose: both sides moved away from the version of the last sync.
    await dialog.getByRole("group", { name: "Needs your decision" }).getByRole("button", { name: "Show differences" }).click();
    await expect(dialog.getByText("Changed in Toadie since the last sync: properties.label")).toBeVisible();
    await expect(dialog.getByText("Changed in the file since the last sync: properties.label")).toBeVisible();
    await expectNoAccessibilityViolations(page);

    // 2. Keep the Toadie version and apply.
    await decision.getByRole("radio", { name: "Keep Toadie version" }).check();
    await expect(dialog.getByText(/still undecided/)).toHaveCount(0);
    await dialog.getByRole("button", { name: "Apply sync" }).click();
    await expect(dialog.getByRole("table", { name: "Sync results" })).toBeVisible();
    await expect(dialog.getByText("Kept Toadie version", { exact: true })).toBeVisible();
    await expect(dialog.getByText("Added", { exact: true })).toBeVisible();
    await expect(dialog.getByText("Changed", { exact: true })).toBeVisible();

    const label = async (identifier: string) => {
      const entity = (await entities()).find((item) => item.identifier === identifier)!;
      const detail = await page.request.get(`/api/v1/entities/${entity.id}`, { headers });
      return ((await detail.json()).properties as Record<string, string>).label;
    };
    expect(await label(fixture[0].identifier)).toBe("from the file");
    expect(await label(fixture[1].identifier)).toBe("edited in Toadie");
    expect(await label(fixture[2].identifier)).toBe("from the file");
    expect(await label(left.identifier)).toBe("older");

    // 3. The same file asks nothing about that entity again: only the two entities the file does not hold remain.
    await dialog.getByRole("button", { name: "Check again" }).click();
    await expect(dialog.getByRole("button", { name: "Keep them and finish" })).toBeVisible();
    await expect(dialog.getByRole("group", { name: "Needs your decision" })).toHaveCount(0);
    await expect(dialog.getByRole("group", { name: "Changed only in Toadie" })).toBeVisible();
    await dialog.getByRole("button", { name: "Cancel" }).click();
    await expect(page.getByRole("dialog")).toBeHidden();

    // 4. The entity's history says what was decided.
    await page.goto(`/entities/${conflict.id}/edit`);
    await expect(page.getByText(/Kept the Toadie version/)).toBeVisible();

    // 5. Delete with "Unlink only": the entities stay, the location goes.
    await page.goto("/ontology/sources");
    await openFilters(page);
    await page.getByRole("textbox", { name: "Address" }).fill(FIXTURE_COMMIT);
    await rowOperation(page, FIXTURE_SOURCE_URL, "Delete");
    dialog = await readyDialog(page, "Remove this source location?");
    await expect(dialog.getByRole("radio", { name: /Unlink only/ })).toBeChecked();
    await dialog.getByRole("button", { name: "Unlink entities" }).click();
    await expect(dialog.getByText("Unlinked", { exact: true })).toHaveCount(5);
    const remaining = await entities();
    expect(remaining).toHaveLength(5);
    expect(remaining.every((entity) => !entity.sourceUrl)).toBe(true);
  } finally {
    await cleanUp();
  }
});
