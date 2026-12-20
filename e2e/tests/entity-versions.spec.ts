import type { APIRequestContext, Page } from "@playwright/test";
import {
  ADMIN,
  expect,
  expectNoAccessibilityViolations,
  login,
  readyDialog,
  rowOperation,
  test,
  uniqueText,
  waitForApi,
} from "./helpers";

// Entity versions (2.70.0): the Versions page at `/entities/versions?blueprint=&identifier=[&from=&to=]`,
// the timeline of an entity's stored versions and the comparison of any two. Every journey owns one
// throwaway `e2e-evers-*` blueprint and its entities, seeded and cleaned through the API (the journeys
// are about the page, not about blueprint or entity curation), and one entity's versions are its own:
// nothing another run does can reach them. The versions are made by real writes (a create, then full
// replaces and, in the Polish journey, one replace-existing import), so every number, count and origin
// the page shows comes from the server, never from a stub.

const PASSWORD = "changeme";

type Headers = { Authorization: string };
type Seed = { blueprintId?: number; entityIds: number[] };

async function adminHeaders(page: Page): Promise<Headers> {
  const token = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(token !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  return { Authorization: `Bearer ${token}` };
}

async function createBlueprint(
  request: APIRequestContext,
  headers: Headers,
  seed: Seed,
  data: Record<string, unknown>,
): Promise<void> {
  const response = await request.post("/api/v1/blueprints", { headers, data });
  expect(response.status()).toBe(201);
  seed.blueprintId = (await response.json()).id;
}

async function createEntity(
  request: APIRequestContext,
  headers: Headers,
  seed: Seed,
  data: Record<string, unknown>,
): Promise<number> {
  const response = await request.post("/api/v1/entities", { headers, data });
  expect(response.status()).toBe(201);
  const id: number = (await response.json()).id;
  seed.entityIds.push(id);
  return id;
}

/** A full replace: one more stored version when it changes anything. */
async function replaceEntity(
  request: APIRequestContext,
  headers: Headers,
  id: number,
  data: Record<string, unknown>,
): Promise<void> {
  const response = await request.put(`/api/v1/entities/${id}`, { headers, data });
  expect(response.status()).toBe(204);
}

/** Entities first (a relation target blocks its own deletion), then the blueprint: leaves nothing behind. */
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

/** Fill the sign-in form the way a visitor bounced from a deep link does (never `login()`, which resets to /login and would drop the return address). */
async function signInFromGuard(page: Page): Promise<void> {
  await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
  await page.getByRole("textbox", { name: "Email" }).fill(ADMIN);
  await page.getByRole("textbox", { name: "Password" }).fill(PASSWORD);
  await page.getByRole("button", { name: "Sign in", exact: true }).click();
}

/**
 * `rowOperation`'s own recipe for a menu whose trigger is not named "Operations for …" (the Polish
 * journey): make sure THIS trigger's menu is open (a previous menu's fading dropdown swallows the
 * first click), then pick the item from the dropdown the trigger controls.
 */
async function pickMenuItem(page: Page, triggerName: string, itemName: string): Promise<void> {
  const trigger = page.getByRole("button", { name: triggerName, exact: true });
  await expect(async () => {
    if ((await trigger.getAttribute("aria-expanded")) !== "true") await trigger.click();
    expect(await trigger.getAttribute("aria-expanded")).toBe("true");
  }).toPass();
  const dropdownId = await trigger.getAttribute("aria-controls");
  await page.locator(`[id="${dropdownId}"]`).getByRole("menuitem", { name: itemName, exact: true }).click();
}

test("an entity's versions list each change and compare any two field by field", async ({ page }) => {
  await login(page);
  const headers = await adminHeaders(page);
  const seed: Seed = { entityIds: [] };

  const marker = uniqueText("e2e-evers");
  const mainIdentifier = `${marker}-m`;
  const targetIdentifier = `${marker}-t`;
  const mainTitle = "E2E Versions Main";

  try {
    // Seed: a blueprint with an enum, a markdown text, a list of strings, a plain string and a
    // self relation; a target entity; and a main entity changed twice after its creation.
    //   v1 created (stage alpha, two note lines, tags a+b, label "steady")
    //   v2 four fields: stage, notes, tags and the relation to the target
    //   v3 one field: the label gains a trailing space (looks the same on screen)
    await createBlueprint(page.request, headers, seed, {
      identifier: marker,
      title: "E2E Entity Versions",
      schema: {
        properties: {
          stage: { type: "string", title: "Stage", enum: ["alpha", "beta"] },
          notes: { type: "string", title: "Notes", format: "markdown" },
          tags: { type: "array", title: "Tags", items: { type: "string" } },
          label: { type: "string", title: "Label" },
        },
        required: [],
      },
      relations: { depends_on: { title: "Depends on", target: marker, required: false, many: false } },
    });
    await createEntity(page.request, headers, seed, {
      blueprint: marker,
      identifier: targetIdentifier,
      title: "E2E Versions Target",
      properties: {},
      relations: {},
    });
    const mainId = await createEntity(page.request, headers, seed, {
      blueprint: marker,
      identifier: mainIdentifier,
      title: mainTitle,
      properties: { stage: "alpha", notes: "# Notes\nfirst line\nsecond line", tags: ["a", "b"], label: "steady" },
      relations: {},
    });
    await replaceEntity(page.request, headers, mainId, {
      blueprint: marker,
      identifier: mainIdentifier,
      title: mainTitle,
      properties: { stage: "beta", notes: "# Notes\nfirst line\nrewritten line", tags: ["a", "c"], label: "steady" },
      relations: { depends_on: targetIdentifier },
    });
    await replaceEntity(page.request, headers, mainId, {
      blueprint: marker,
      identifier: mainIdentifier,
      title: mainTitle,
      properties: { stage: "beta", notes: "# Notes\nfirst line\nrewritten line", tags: ["a", "c"], label: "steady " },
      relations: { depends_on: targetIdentifier },
    });

    // 1. The entity's page leads to its versions.
    await page.goto(`/entities/${marker}/${mainIdentifier}`);
    await expect(page.getByRole("heading", { level: 2, name: mainTitle, exact: true })).toBeVisible();
    await page.getByRole("link", { name: "Versions", exact: true }).click();
    await expect(page).toHaveURL(new RegExp(`/entities/versions\\?blueprint=${marker}&identifier=${mainIdentifier}$`));
    await expect(page.getByRole("heading", { level: 2, name: "Versions", exact: true })).toBeVisible();

    // 2. One row per stored version, newest first, each with its own summary.
    const timeline = page.getByRole("table", { name: "Stored versions of this entity" });
    await expect(timeline.getByRole("row")).toHaveCount(4);
    const versionRow = (version: number) =>
      timeline.getByRole("row").filter({
        has: page.getByRole("link", {
          name: version === 1 ? "Show version 1" : `Compare version ${version} with version ${version - 1}`,
        }),
      });
    await expect(versionRow(3)).toContainText("Version 3");
    await expect(versionRow(3)).toContainText("Current");
    await expect(versionRow(3)).toContainText("1 field changed");
    await expect(versionRow(2)).toContainText("4 fields changed");
    await expect(versionRow(1)).toContainText("Created");

    // 3. The default comparison is the two newest versions. They differ only by a trailing
    // space: the row says so instead of showing two identical-looking values.
    await expect(page.getByText("Comparing version 2 with version 3: 1 field differs", { exact: true })).toBeVisible();
    const newest = page.getByRole("table", { name: "Properties: fields of version 2 compared with version 3" });
    const labelRow = newest.getByRole("row").filter({ hasText: "Label" });
    await expect(labelRow).toContainText("Changed");
    await expect(labelRow).toContainText("Differs only in spaces or line endings");

    // 4. A timeline link compares that version with the one before it, field by field.
    await timeline.getByRole("link", { name: "Compare version 2 with version 1" }).click();
    await expect(page).toHaveURL(/[?&]to=2$/);
    await expect(page.getByText("Comparing version 1 with version 2: 4 fields differ", { exact: true })).toBeVisible();
    const first = page.getByRole("table", { name: "Properties: fields of version 1 compared with version 2" });
    await expect(first.getByRole("columnheader", { name: "Older: version 1" })).toBeVisible();
    await expect(first.getByRole("columnheader", { name: "Newer: version 2" })).toBeVisible();
    const stageRow = first.getByRole("row").filter({ hasText: "Stage" });
    await expect(stageRow).toContainText("Changed");
    await expect(stageRow).toContainText("alpha");
    await expect(stageRow).toContainText("beta");
    // The markdown text is a line comparison in its own named region.
    const notes = page.getByRole("group", { name: "Notes: version 1 compared with version 2" });
    await expect(notes).toContainText("- second line");
    await expect(notes).toContainText("+ rewritten line");
    // List members carry a sign and a word, never colour alone.
    const tagsRow = first.getByRole("row").filter({ hasText: "Tags" });
    await expect(tagsRow).toContainText(/removed:\s*b/);
    await expect(tagsRow).toContainText(/added:\s*c/);
    const relations = page.getByRole("table", { name: "Relations: fields of version 1 compared with version 2" });
    const relationRow = relations.getByRole("row").filter({ hasText: "Depends on" });
    await expect(relationRow).toContainText("Added");
    await expect(relationRow).toContainText(targetIdentifier);

    // 5. Unchanged fields are listed on request.
    await expect(page.getByRole("table", { name: /^Basics: / })).toHaveCount(0);
    await page.getByRole("switch", { name: /^Show \d+ unchanged fields?$/ }).check();
    const basics = page.getByRole("table", { name: "Basics: fields of version 1 compared with version 2" });
    await expect(basics.getByRole("row").filter({ hasText: "Identifier" })).toContainText("Unchanged");

    // 6. The whole entity as JSON is a line comparison too, and the Fields view comes back.
    const view = page.getByRole("radiogroup", { name: "View" });
    await expect(view).toHaveAttribute("data-initialized", "true");
    await view.getByText("JSON", { exact: true }).click();
    const json = page.getByRole("group", { name: "The whole entity as JSON: version 1 compared with version 2" });
    await expect(json).toContainText('"stage": "beta"');
    await expect(page.getByRole("table", { name: /^Properties: / })).toHaveCount(0);
    await view.getByText("Fields", { exact: true }).click();
    await expect(first).toBeVisible();

    // 7. The oldest version compared with the current one, from its row menu.
    await rowOperation(page, "version 1", "Compare version 1 with the current version (3)");
    await expect(page).toHaveURL(/[?&]from=1&to=3$/);
    await expect(page.getByText("Comparing version 1 with version 3: 5 fields differ", { exact: true })).toBeVisible();
    await expect(
      page.getByRole("table", { name: "Properties: fields of version 1 compared with version 3" }),
    ).toBeVisible();

    await expectNoAccessibilityViolations(page);
  } finally {
    await cleanUp(page.request, headers, seed);
  }
});

test("a shared versions link opens the same comparison and an administrator deletes one stored version", async ({
  page,
  browser,
}) => {
  await login(page);
  await page.context().grantPermissions(["clipboard-read", "clipboard-write"]);
  const headers = await adminHeaders(page);
  const seed: Seed = { entityIds: [] };

  const marker = uniqueText("e2e-evers");
  const identifier = `${marker}-m`;
  const title = "E2E Versions Shared";
  const origin = new URL(page.url()).origin;
  let otherContext: Awaited<ReturnType<typeof browser.newContext>> | undefined;

  try {
    // Seed: three versions, each a different stage (alpha, beta, gamma).
    await createBlueprint(page.request, headers, seed, {
      identifier: marker,
      title: "E2E Entity Versions Shared",
      schema: { properties: { stage: { type: "string", title: "Stage", enum: ["alpha", "beta", "gamma"] } }, required: [] },
    });
    const entityId = await createEntity(page.request, headers, seed, {
      blueprint: marker,
      identifier,
      title,
      properties: { stage: "alpha" },
      relations: {},
    });
    for (const stage of ["beta", "gamma"]) {
      await replaceEntity(page.request, headers, entityId, {
        blueprint: marker,
        identifier,
        title,
        properties: { stage },
        relations: {},
      });
    }

    // 1. The administrator picks the older pair from the timeline and copies the address.
    await page.goto(`/entities/versions?blueprint=${marker}&identifier=${identifier}`);
    const timeline = page.getByRole("table", { name: "Stored versions of this entity" });
    await expect(timeline.getByRole("row")).toHaveCount(4);
    await timeline.getByRole("link", { name: "Compare version 2 with version 1" }).click();
    await expect(page.getByText("Comparing version 1 with version 2: 1 field differs", { exact: true })).toBeVisible();
    await page.getByRole("button", { name: "Copy link", exact: true }).click();
    await expect(page.getByText("Link copied")).toBeVisible();
    const link = await page.evaluate(() => navigator.clipboard.readText());
    expect(link).toBe(`${origin}/entities/versions?blueprint=${marker}&identifier=${identifier}&from=1&to=2`);

    // 2. Someone signed out opens it: sign-in first, then the very same comparison.
    otherContext = await browser.newContext();
    const other = await otherContext.newPage();
    await other.goto(link);
    await signInFromGuard(other);
    await expect(other).toHaveURL(link);
    await expect(other.getByText("Comparing version 1 with version 2: 1 field differs", { exact: true })).toBeVisible();
    const shared = other.getByRole("table", { name: "Properties: fields of version 1 compared with version 2" });
    await expect(shared.getByRole("row").filter({ hasText: "Stage" })).toContainText("alpha");
    await expect(shared.getByRole("row").filter({ hasText: "Stage" })).toContainText("beta");

    // 3. The newest version can be compared but never deleted.
    const newestMenu = page.getByRole("button", { name: "Operations for version 3" });
    await newestMenu.click();
    await expect(page.getByRole("menuitem", { name: "Compare version 3 with version 2" })).toBeVisible();
    await expect(page.getByRole("menuitem", { name: /^Delete version/ })).toHaveCount(0);
    await page.keyboard.press("Escape");
    await expect(page.getByRole("menuitem", { name: "Compare version 3 with version 2" })).toHaveCount(0);

    // 4. Version 2, the one on screen, is deleted through its dialog, which says what it does.
    await rowOperation(page, "version 2", "Delete version 2…");
    const dialog = await readyDialog(page, "Delete version 2?");
    await expect(dialog).toContainText("permanently removes the stored copy of version 2");
    await expect(dialog).toContainText("cannot be undone");
    await expect(dialog).toContainText("Every other stored version that holds the value still has it.");
    await expect(dialog).toContainText("History keeps short values (up to 200 characters, list members included)");
    await expect(dialog).toContainText("A password or token must be changed where it comes from.");
    // The fixture entity has no source link, so the line about the copy from the last sync is absent.
    await expect(dialog).not.toContainText("last sync");
    const [deleted] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/entities/${entityId}/versions/2` }),
      dialog.getByRole("button", { name: "Delete", exact: true }).click(),
    ]);
    expect(deleted.status()).toBe(204);
    await expect(page.getByRole("dialog")).toHaveCount(0);
    await expect(page.getByText("Version deleted", { exact: true })).toBeVisible();

    // 5. The timeline shows the gap, the comparison that named the version went back to the
    // default one, and focus rests on the timeline's heading (the row that held the menu is gone).
    await expect(timeline.getByText("Version 2 was permanently deleted", { exact: true })).toBeVisible();
    await expect(page).not.toHaveURL(/[?&](from|to)=/);
    await expect(page.getByText("Comparing version 1 with version 3: 1 field differs", { exact: true })).toBeVisible();
    await expect(page.getByRole("heading", { level: 3, name: "Timeline", exact: true })).toBeFocused();
    await expect(timeline.getByRole("row")).toHaveCount(4);

    // 6. The old link now says that version is no longer stored.
    await other.goto(link);
    await expect(other.getByText("Version 2 is no longer stored.").first()).toBeVisible();
    await expect(other.getByRole("table", { name: "Stored versions of this entity" }).getByText("Version 2 was permanently deleted", { exact: true })).toBeVisible();
  } finally {
    await otherContext?.close();
    await cleanUp(page.request, headers, seed);
  }
});

test("the versions page reads in Polish", async ({ page }) => {
  await login(page);
  const headers = await adminHeaders(page);
  const seed: Seed = { entityIds: [] };

  const marker = uniqueText("e2e-evers");
  const identifier = `${marker}-m`;
  const title = "E2E Wersje";
  const ids = ["a", "b", "c", "d", "e"] as const;
  const values = (n: Record<(typeof ids)[number], number>) =>
    Object.fromEntries(ids.map((id) => [id, `${id}${n[id]}`]));
  const document = (properties: Record<string, string>) => ({ blueprint: marker, identifier, title, properties, relations: {} });

  try {
    // Seed: five string properties and five versions whose changes read in every Polish plural
    // form of "fields": 1 (one), 2 (few), 5 (many); the last version is a replace-existing import.
    await createBlueprint(page.request, headers, seed, {
      identifier: marker,
      title: "E2E Entity Versions PL",
      schema: {
        properties: Object.fromEntries(
          ids.map((id, index) => [id, { type: "string", title: ["Alfa", "Beta", "Gamma", "Delta", "Epsilon"][index] }]),
        ),
        required: [],
      },
    });
    const entityId = await createEntity(page.request, headers, seed, {
      ...document(values({ a: 1, b: 1, c: 1, d: 1, e: 1 })),
    });
    await replaceEntity(page.request, headers, entityId, document(values({ a: 2, b: 1, c: 1, d: 1, e: 1 })));
    await replaceEntity(page.request, headers, entityId, document(values({ a: 3, b: 2, c: 1, d: 1, e: 1 })));
    await replaceEntity(page.request, headers, entityId, document(values({ a: 4, b: 3, c: 2, d: 2, e: 2 })));
    const imported = await page.request.post("/api/v1/entities/import", {
      headers,
      data: { documents: [document(values({ a: 5, b: 3, c: 2, d: 2, e: 2 }))], replaceExisting: true },
    });
    expect(imported.status()).toBe(200);
    expect(((await imported.json()).results as { status: string }[])[0].status).toBe("UPDATED");

    // The language is the browser's own preference (the tutorials.spec.ts idiom): the seed
    // administrator's stored language stays English for every other spec.
    await page.evaluate(() => localStorage.setItem("toadie.lang", "pl"));
    await page.goto(`/entities/versions?blueprint=${marker}&identifier=${identifier}`);
    await expect(page.getByRole("heading", { level: 2, name: "Wersje", exact: true })).toBeVisible();

    // 1. The timeline: every plural form of "fields changed", the origin of the import row.
    const timeline = page.getByRole("table", { name: "Zapisane wersje tej encji" });
    await expect(timeline.getByRole("row")).toHaveCount(6);
    const versionRow = (version: number) =>
      timeline.getByRole("row").filter({
        has: page.getByRole("link", {
          name: version === 1 ? "Pokaż wersję 1" : `Porównaj wersję ${version} z wersją ${version - 1}`,
        }),
      });
    await expect(versionRow(5)).toContainText("Bieżąca");
    await expect(versionRow(5)).toContainText("Zmieniono 1 pole");
    await expect(versionRow(5)).toContainText("Import lub synchronizacja źródła");
    await expect(versionRow(4)).toContainText("Zmieniono 5 pól");
    await expect(versionRow(4)).toContainText("Edycja");
    await expect(versionRow(3)).toContainText("Zmieniono 2 pola");
    await expect(versionRow(2)).toContainText("Zmieniono 1 pole");
    await expect(versionRow(1)).toContainText("Utworzenie");

    // 2. The default comparison and its summary line (one), with the Polish status and column names.
    await expect(page.getByText("Porównanie wersji 4 i 5: różnica w 1 polu", { exact: true })).toBeVisible();
    const newest = page.getByRole("table", { name: "Właściwości: pola wersji 4 w porównaniu z wersją 5" });
    await expect(newest.getByRole("columnheader", { name: "Starsza: wersja 4" })).toBeVisible();
    await expect(newest.getByRole("columnheader", { name: "Nowsza: wersja 5" })).toBeVisible();
    await expect(newest.getByRole("row").filter({ hasText: "Alfa" })).toContainText("Zmieniono");
    await expect(page.getByRole("switch", { name: "Pokaż 6 pól bez zmian" })).toBeVisible();

    // 3. The other plural forms of the summary line and of the unchanged-fields switch.
    await timeline.getByRole("link", { name: "Porównaj wersję 4 z wersją 3" }).click();
    await expect(page.getByText("Porównanie wersji 3 i 4: różnice w 5 polach", { exact: true })).toBeVisible();
    await expect(page.getByRole("switch", { name: "Pokaż 2 pola bez zmian" })).toBeVisible();
    await timeline.getByRole("link", { name: "Porównaj wersję 3 z wersją 2" }).click();
    await expect(page.getByText("Porównanie wersji 2 i 3: różnice w 2 polach", { exact: true })).toBeVisible();

    // 3b. The field history reads in Polish too: its picker, table, plural summary and marks (2.71.0).
    await page.getByRole("link", { name: "Historia tego pola: Alfa" }).click();
    await expect(page).toHaveURL(/field=properties\.a$/);
    await expect(page.getByRole("heading", { level: 3, name: "Historia pola", exact: true })).toBeFocused();
    const alfa = page.getByRole("table", { name: "Historia pola Alfa" });
    await expect(alfa.getByRole("row")).toHaveCount(6);
    await expect(page.getByRole("status").filter({ hasText: "Alfa: zmieniono w 4 z 5 zapisanych wersji" })).toBeVisible();
    await expect(alfa.getByRole("columnheader", { name: "Zmienione tutaj" })).toBeVisible();
    await expect(alfa.getByRole("row").filter({ hasText: "a5" })).toContainText("Zmienione tutaj");
    await expect(alfa.getByRole("row").filter({ hasText: "a1" })).toContainText("Najstarsza zapisana wersja");

    // 4. The delete dialog reads in Polish and states what it does.
    await pickMenuItem(page, "Operacje dla wersji 2", "Usuń wersję 2…");
    const dialog = await readyDialog(page, "Usunąć wersję 2?");
    await expect(dialog).toContainText("zostanie trwale usunięta");
    await expect(dialog).toContainText("nie będzie można tego cofnąć");
    await expect(dialog).toContainText("Hasło lub token trzeba zmienić tam, gdzie powstały.");
    await dialog.getByRole("button", { name: "Usuń", exact: true }).click();
    await expect(page.getByRole("dialog")).toHaveCount(0);
    await expect(page.getByText("Usunięto wersję", { exact: true })).toBeVisible();
    await expect(timeline.getByText("Wersję 2 trwale usunięto", { exact: true })).toBeVisible();
  } finally {
    await cleanUp(page.request, headers, seed);
  }
});

test("a field's history shows its value in each version", async ({ page }) => {
  await login(page);
  const headers = await adminHeaders(page);
  const seed: Seed = { entityIds: [] };

  const marker = uniqueText("e2e-evers");
  const identifier = `${marker}-m`;
  const document = (title: string, stage: string) => ({
    blueprint: marker,
    identifier,
    title,
    properties: { stage },
    relations: {},
  });

  try {
    // Seed: one string property "Stage" and four versions of one entity.
    //   v1 created: stage alpha        v2 stage beta        v3 the TITLE only (stage stays beta)
    //   v4 stage gamma
    await createBlueprint(page.request, headers, seed, {
      identifier: marker,
      title: "E2E Field History",
      schema: { properties: { stage: { type: "string", title: "Stage" } }, required: [] },
    });
    const entityId = await createEntity(page.request, headers, seed, document("E2E Field One", "alpha"));
    await replaceEntity(page.request, headers, entityId, document("E2E Field One", "beta"));
    await replaceEntity(page.request, headers, entityId, document("E2E Field Two", "beta"));
    await replaceEntity(page.request, headers, entityId, document("E2E Field Two", "gamma"));

    // 1. A comparison row links to its field's history, keeping the compared pair.
    await page.goto(`/entities/versions?blueprint=${marker}&identifier=${identifier}&from=3&to=4`);
    await expect(page.getByText("Comparing version 3 with version 4: 1 field differs", { exact: true })).toBeVisible();
    await page.getByRole("link", { name: "History of this field: Stage" }).click();
    await expect(page).toHaveURL(/from=3&to=4&field=properties\.stage$/);
    await expect(page.getByRole("heading", { level: 3, name: "Field history", exact: true })).toBeFocused();
    // the comparison on screen did not change
    await expect(page.getByText("Comparing version 3 with version 4: 1 field differs", { exact: true })).toBeVisible();

    // 2. Its value in each stored version, newest first, with the change marked only where it happened.
    const history = page.getByRole("table", { name: "History of the field Stage" });
    await expect(history.getByRole("row")).toHaveCount(5);
    const rowOf = (version: number) =>
      history.getByRole("row").filter({
        has: page.getByRole("link", {
          name: version === 1 ? "Show version 1" : `Compare version ${version} with version ${version - 1}`,
        }),
      });
    await expect(rowOf(4)).toContainText("Current");
    await expect(rowOf(4)).toContainText("gamma");
    await expect(rowOf(4)).toContainText("Changed here");
    await expect(rowOf(3)).toContainText("beta");
    await expect(rowOf(3)).toContainText("Not changed here");
    await expect(rowOf(2)).toContainText("Changed here");
    await expect(rowOf(1)).toContainText("alpha");
    await expect(rowOf(1)).toContainText("Oldest stored version");
    await expect(page.getByRole("status").filter({ hasText: "Stage: changed in 2 of 4 stored versions" })).toBeVisible();
    await expectNoAccessibilityViolations(page);

    // 3. Choosing another field from the picker changes the address and keeps the pair.
    await page.getByRole("combobox", { name: "Field", exact: true }).click();
    await page.getByRole("option", { name: "Title", exact: true }).click();
    await expect(page).toHaveURL(/from=3&to=4&field=title$/);
    const titleHistory = page.getByRole("table", { name: "History of the field Title" });
    await expect(titleHistory.getByRole("row")).toHaveCount(5);
    // a string `hasText` is a case-insensitive substring match, so "Changed here" would also match the hidden "Not changed here":
    // the regular expression is case-sensitive and anchored on the capital C
    const titleRows = titleHistory.getByRole("row");
    await expect(titleRows.filter({ hasText: "E2E Field Two" }).filter({ hasText: /Changed here/ })).toHaveCount(1);
    await expect(titleRows.filter({ hasText: "E2E Field Two" }).filter({ hasText: /Not changed here/ })).toHaveCount(1);
    await expect(titleRows.filter({ hasText: "E2E Field One" }).filter({ hasText: /Changed here/ })).toHaveCount(0);

    // 4. The address alone reproduces it (a shared link), and a field that does not exist is explained.
    await page.goto(`/entities/versions?blueprint=${marker}&identifier=${identifier}&field=properties.stage`);
    await expect(page.getByRole("table", { name: "History of the field Stage" })).toBeVisible();
    await page.goto(`/entities/versions?blueprint=${marker}&identifier=${identifier}&field=sourceUrl`);
    await expect(
      page.getByText("The address names a field that does not exist, so none is chosen.", { exact: true }),
    ).toBeVisible();
    await expect(page.getByRole("table", { name: /^History of the field/ })).toHaveCount(0);
  } finally {
    await cleanUp(page.request, headers, seed);
  }
});

test("a History entry opens the comparison of its change", async ({ page }) => {
  await login(page);
  const headers = await adminHeaders(page);
  const seed: Seed = { entityIds: [] };

  const marker = uniqueText("e2e-evers");
  const identifier = `${marker}-m`;
  const document = (stage: string) => ({
    blueprint: marker,
    identifier,
    title: "E2E History Link",
    properties: { stage },
    relations: {},
  });

  try {
    // Seed: three versions (alpha, beta, gamma); the History section lists one entry per write.
    await createBlueprint(page.request, headers, seed, {
      identifier: marker,
      title: "E2E History Link",
      schema: { properties: { stage: { type: "string", title: "Stage" } }, required: [] },
    });
    const entityId = await createEntity(page.request, headers, seed, document("alpha"));
    await replaceEntity(page.request, headers, entityId, document("beta"));
    await replaceEntity(page.request, headers, entityId, document("gamma"));

    // 1. Each stored version is reachable from the entry that created it.
    await page.goto(`/entities/${marker}/${identifier}`);
    const link = page.getByRole("link", { name: "View changes made in version 2", exact: true });
    await expect(link).toBeVisible();
    await expect(page.getByRole("link", { name: /^View changes made in version/ })).toHaveCount(3);
    await link.click();
    await expect(page).toHaveURL(/\/entities\/versions\?.*to=2$/);
    await expect(page.getByText("Comparing version 1 with version 2: 1 field differs", { exact: true })).toBeVisible();
    const stage = page.getByRole("table", { name: "Properties: fields of version 1 compared with version 2" });
    await expect(stage.getByRole("row").filter({ hasText: "Stage" })).toContainText("alpha");
    await expect(stage.getByRole("row").filter({ hasText: "Stage" })).toContainText("beta");

    // 2. Once an administrator deletes that version, its entry no longer offers a link.
    const deleted = await page.request.delete(`/api/v1/entities/${entityId}/versions/2`, { headers });
    expect(deleted.status()).toBe(204);
    await page.goto(`/entities/${marker}/${identifier}`);
    await expect(page.getByRole("link", { name: "View changes made in version 3", exact: true })).toBeVisible();
    await expect(page.getByRole("link", { name: "View changes made in version 1", exact: true })).toBeVisible();
    await expect(page.getByRole("link", { name: "View changes made in version 2", exact: true })).toHaveCount(0);
  } finally {
    await cleanUp(page.request, headers, seed);
  }
});

test("an old version is restored as a new one, and one that no longer fits goes to the editor", async ({ page }) => {
  await login(page);
  const headers = await adminHeaders(page);
  const seed: Seed = { entityIds: [] };

  const marker = uniqueText("e2e-evers");
  const identifier = `${marker}-m`;
  const targetIdentifier = `${marker}-t`;
  const versionsUrl = `/entities/versions?blueprint=${marker}&identifier=${identifier}`;

  try {
    await createBlueprint(page.request, headers, seed, {
      identifier: marker,
      title: "E2E Entity Versions Restore",
      schema: { properties: { stage: { type: "string", title: "Stage", enum: ["alpha", "beta"] } }, required: [] },
    });
    // The relation targets its own blueprint, so it is added once the blueprint exists.
    const related = await page.request.put(`/api/v1/blueprints/${seed.blueprintId}`, {
      headers,
      data: {
        identifier: marker,
        title: "E2E Entity Versions Restore",
        schema: { properties: { stage: { type: "string", title: "Stage", enum: ["alpha", "beta"] } }, required: [] },
        relations: { depends_on: { title: "Depends on", target: marker, required: false, many: false } },
      },
    });
    expect(related.status()).toBe(204);
    const targetId = await createEntity(page.request, headers, seed, {
      blueprint: marker,
      identifier: targetIdentifier,
      title: "E2E Restore Target",
    });
    // Version 1 points at the target; version 2 has another title and stage and no relation.
    const entityId = await createEntity(page.request, headers, seed, {
      blueprint: marker,
      identifier,
      title: "E2E Restore One",
      properties: { stage: "alpha" },
      relations: { depends_on: targetIdentifier },
    });
    const second = { blueprint: marker, identifier, title: "E2E Restore Two", properties: { stage: "beta" } };
    await replaceEntity(page.request, headers, entityId, second);

    // 1. The dialog shows what changes from now to the restored state, before anything is written.
    await page.goto(versionsUrl);
    const timeline = page.getByRole("table", { name: "Stored versions of this entity" });
    await expect(timeline.getByRole("row")).toHaveCount(3);
    await rowOperation(page, "version 1", "Restore version 1…");
    let dialog = await readyDialog(page, "Restore version 1?");
    await expect(dialog.getByText("3 fields will change:", { exact: true })).toBeVisible();
    const properties = dialog.getByRole("table", { name: "Properties: fields of version 2 compared with version 1" });
    const stageRow = properties.getByRole("row").filter({ hasText: "Stage" });
    await expect(stageRow).toContainText("beta");
    await expect(stageRow).toContainText("alpha");
    await expectNoAccessibilityViolations(page);

    // 2. Restoring adds version 3 on top; focus lands on the timeline it appeared in.
    const restored = waitForApi(page, { method: "POST", path: `/api/v1/entities/${entityId}/versions/1/restore` });
    await dialog.getByRole("button", { name: "Restore", exact: true }).click();
    expect((await restored).status()).toBe(200);
    await expect(page.getByText("Version 1 restored as version 3", { exact: true })).toBeVisible();
    await expect(timeline.getByRole("row")).toHaveCount(4);
    const newest = timeline.getByRole("row").nth(1);
    await expect(newest).toContainText("Restored version");
    await expect(newest).toContainText("Current");
    await expect(page.getByRole("heading", { name: "Timeline" })).toBeFocused();
    const stored = await (await page.request.get(`/api/v1/entities/${entityId}`, { headers })).json();
    expect(stored).toMatchObject({
      identifier,
      title: "E2E Restore One",
      properties: { stage: "alpha" },
      relations: { depends_on: targetIdentifier },
    });

    // 3. The target goes away (nothing may point at it first), so version 1 no longer fits.
    await replaceEntity(page.request, headers, entityId, second);
    expect((await page.request.delete(`/api/v1/entities/${targetId}`, { headers })).status()).toBe(204);
    seed.entityIds = seed.entityIds.filter((id) => id !== targetId);
    await page.reload();
    await expect(timeline.getByRole("row")).toHaveCount(5);
    await rowOperation(page, "version 1", "Restore version 1…");
    dialog = await readyDialog(page, "Restore version 1?");
    await expect(dialog.getByText("Version 1 no longer fits", { exact: true })).toBeVisible();
    await expect(dialog.getByText(/^relations\.depends_on: /)).toBeVisible();
    await expect(dialog.getByRole("button", { name: "Restore", exact: true })).toHaveCount(0);

    // 4. The editor opens on the old values, unsaved; the relation is removed there and the entity saved.
    await dialog.getByRole("link", { name: "Open in the editor" }).click();
    await expect(page.getByText("You are editing the values of version 1", { exact: true })).toBeVisible();
    await expect(page).toHaveURL(new RegExp(`/entities/${entityId}/edit\\?restore=1$`));
    await expect(page.getByRole("textbox", { name: /^Title/ })).toHaveValue("E2E Restore One");
    const relations = page.getByRole("group", { name: "Relations" });
    await expect(relations.getByRole("combobox", { name: "Depends on" })).toHaveValue(targetIdentifier);
    // Mantine renders the Select's clear button aria-hidden (mouse-only); it is the group's one button.
    await relations.locator("button").click();
    await expect(relations.getByRole("combobox", { name: "Depends on" })).toHaveValue("");
    const saved = waitForApi(page, { method: "PUT", path: `/api/v1/entities/${entityId}` });
    await page.getByRole("button", { name: "Save", exact: true }).click();
    expect((await saved).status()).toBe(204);

    // 5. History names the restore.
    await page.goto(`/entities/${entityId}/edit`);
    await expect(page.getByText(/^Version 1 restored: /)).toBeVisible();
    await expect(page.getByRole("textbox", { name: /^Title/ })).toHaveValue("E2E Restore One");
  } finally {
    await cleanUp(page.request, headers, seed);
  }
});
