import AxeBuilder from "@axe-core/playwright";
import {
  createTeamEntity,
  expect,
  login,
  openFilters,
  openPills,
  readyDialog,
  rowOperation,
  runHierarchy,
  seedEntityChain,
  test,
  uniqueText,
} from "./helpers";

// The Entity hierarchy (Port migration phase 3, + Phase 4 ownership v1.26.0; parallel
// hierarchies v1.32.0): the same kind of throwaway blueprint pair as entity-graph.spec.ts (a
// parent blueprint, a child blueprint whose single `parent` relation is flagged on BOTH the
// seeded `composition` entry and global-setup's own throwaway second hierarchy value, in its
// `hierarchyRelations`), with one parent entity carrying two children plus one ORPHAN child
// whose `parent` relation is left unset (a second root) AND whose `team` names a throwaway
// `_team` entity (a THIRD root — ownership never nests, even though `_team` also carries its
// own seeded `hierarchyRelations`). Every identifier shares one run marker so the tree can be
// narrowed to this run's own rows with `q` once `_team` (a workspace-wide blueprint other
// specs also write to) joins the blueprint filter. Entities carry no admin gate, so the whole
// journey runs as the seed admin. Owns only its own `e2e-eh-*` blueprints/entities and one
// `e2e-eh-*`-marked `_team` entity (never a foreign one); the second hierarchy value itself is
// global-setup/teardown's — this spec only ever READS it (`runHierarchy()`), never writing the
// shared `hierarchies` dictionary itself (that single-writer role stays with
// `hierarchies.spec.ts`).
test("the entity hierarchy nests by the hierarchy relation, pins a subtree, and blocks a referenced delete", async ({
  page,
}) => {
  await login(page);
  const adminToken = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(adminToken !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const authHeaders = { Authorization: `Bearer ${adminToken}` };

  const run = uniqueText("e2e-eh");
  const parentBp = `${run}-bp-parent`;
  const childBp = `${run}-bp-child`;
  const p1Id = `${run}-p1`;
  const c1Id = `${run}-c1`;
  const c2Id = `${run}-c2`;
  const c3Id = `${run}-c3`;
  const teamId = `${run}-team`;
  const p1Title = "E2E EH Parent One";
  const c1Title = "E2E EH Child One";
  const c2Title = "E2E EH Child Two";
  const c3Title = "E2E EH Orphan Child";
  const teamTitle = "E2E EH Team";

  let p1EntityId: number | undefined;
  let c1EntityId: number | undefined;
  let c2EntityId: number | undefined;
  let c3EntityId: number | undefined;
  let teamEntityId: number | undefined;
  let childBpId: number | undefined;
  let parentBpId: number | undefined;

  const secondHierarchy = runHierarchy();

  try {
    // 0. Seed the two throwaway blueprints via the API — the child's single `parent`
    // relation is flagged as BOTH the seeded `composition` entry and the run's own second
    // hierarchy value (global-setup's, read via `runHierarchy()`) in `hierarchyRelations`:
    // one relation may name several hierarchies at once, so both pickers show the identical
    // parent/child nesting (step 7 below switches between them).
    const parentBpResp = await page.request.post("/api/v1/blueprints", {
      headers: authHeaders,
      data: { identifier: parentBp, title: "E2E EH Parent Blueprint", schema: { properties: {}, required: [] } },
    });
    expect(parentBpResp.status()).toBe(201);
    parentBpId = (await parentBpResp.json()).id;

    const childBpResp = await page.request.post("/api/v1/blueprints", {
      headers: authHeaders,
      data: {
        identifier: childBp,
        title: "E2E EH Child Blueprint",
        schema: { properties: {}, required: [] },
        relations: {
          parent: { title: "Parent", target: parentBp, required: false, many: false },
        },
        hierarchyRelations: { composition: "parent", [secondHierarchy]: "parent" },
      },
    });
    expect(childBpResp.status()).toBe(201);
    childBpId = (await childBpResp.json()).id;

    // 1. Seed a throwaway `_team` entity — the orphan's ownership target, and a third root of
    // its own (ownership never nests, even though `_team` carries its own seeded
    // `hierarchyRelations`).
    // `createTeamEntity` satisfies whatever `_team`'s current schema requires, since an
    // environment carrying the sample ontology extension may add required properties beyond
    // the seeded base shape.
    teamEntityId = await createTeamEntity(page.request, adminToken!, teamId, teamTitle);

    // 2. Seed the entities: p1, two children pointing their `parent` relation at it, and one
    // orphan child whose `parent` relation is left unset (a second root) but whose `team`
    // names the throwaway team.
    const p1Resp = await page.request.post("/api/v1/entities", {
      headers: authHeaders,
      data: { blueprint: parentBp, identifier: p1Id, title: p1Title },
    });
    expect(p1Resp.status()).toBe(201);
    p1EntityId = (await p1Resp.json()).id;

    const c1Resp = await page.request.post("/api/v1/entities", {
      headers: authHeaders,
      data: { blueprint: childBp, identifier: c1Id, title: c1Title, relations: { parent: p1Id } },
    });
    expect(c1Resp.status()).toBe(201);
    c1EntityId = (await c1Resp.json()).id;

    const c2Resp = await page.request.post("/api/v1/entities", {
      headers: authHeaders,
      data: { blueprint: childBp, identifier: c2Id, title: c2Title, relations: { parent: p1Id } },
    });
    expect(c2Resp.status()).toBe(201);
    c2EntityId = (await c2Resp.json()).id;

    const c3Resp = await page.request.post("/api/v1/entities", {
      headers: authHeaders,
      data: { blueprint: childBp, identifier: c3Id, title: c3Title, team: [teamId] },
    });
    expect(c3Resp.status()).toBe(201);
    c3EntityId = (await c3Resp.json()).id;

    // 3. Open the Entity hierarchy and narrow it to this run's own rows with the search filter
    // (the run marker on every seeded identifier/title already isolates this run — the
    // Blueprints pill row, behind the Visibility toggle, starts every blueprint shown, so
    // nothing needs toggling to see the two throwaway blueprints plus `_team`). This page
    // persists its OWN filter state (`toadie.viewSettings.entityHierarchy.*`), independent of
    // the Entity graph page's, though both render through the same shared filter controls.
    await page.goto("/entity-hierarchy");
    await expect(page.getByRole("heading", { name: "Entity hierarchy" })).toBeVisible();
    await openFilters(page);
    await page.getByRole("textbox", { name: "Search" }).fill(run);
    await openPills(page);

    await expect(page.getByText(p1Title, { exact: true })).toBeVisible();
    await expect(page.getByText(c1Title, { exact: true })).toBeVisible();
    await expect(page.getByText(c2Title, { exact: true })).toBeVisible();
    await expect(page.getByText(c3Title, { exact: true })).toBeVisible();
    await expect(page.getByText(teamTitle, { exact: true })).toBeVisible();

    // 3b. Toggling the child blueprint's pill off (the Blueprints group, behind the Visibility
    // toggle opened above) hides its children without touching the parent, the orphan, or the
    // team; toggling it back on restores them. Other parallel specs' own blueprints may appear
    // as extra chips in this workspace-wide group, so the chip is located by its exact
    // identifier.
    const blueprintsGroup = page.getByRole("group", { name: "Blueprints" });
    const childChip = blueprintsGroup.getByText(childBp, { exact: true });
    await childChip.click();
    await expect(page.getByText(c1Title, { exact: true })).toHaveCount(0);
    await expect(page.getByText(c2Title, { exact: true })).toHaveCount(0);
    await expect(page.getByText(p1Title, { exact: true })).toBeVisible();
    await childChip.click();
    await expect(page.getByText(c1Title, { exact: true })).toBeVisible();
    await expect(page.getByText(c2Title, { exact: true })).toBeVisible();

    // 4. Collapsing p1's branch hides only its hierarchy-relation children; the orphan c3 and
    // the throwaway team (both roots of their own — the team owns c3, but ownership never
    // nests, even though `_team` carries its own seeded `hierarchyRelations`) are unaffected —
    // proving c1/c2 nest under p1 and neither c3 nor the team does.
    await page.getByRole("button", { name: `Toggle children of ${p1Title}` }).click();
    await expect(page.getByText(c1Title, { exact: true })).toHaveCount(0);
    await expect(page.getByText(c2Title, { exact: true })).toHaveCount(0);
    await expect(page.getByText(c3Title, { exact: true })).toBeVisible();
    await expect(page.getByText(teamTitle, { exact: true })).toBeVisible();
    await expect(page.getByText(p1Title, { exact: true })).toBeVisible();
    await page.getByRole("button", { name: `Toggle children of ${p1Title}` }).click();
    await expect(page.getByText(c1Title, { exact: true })).toBeVisible();
    await expect(page.getByText(c2Title, { exact: true })).toBeVisible();

    // 5. Pin p1: the tree narrows to it and its descendants — c3 (outside that subtree)
    // disappears; unpinning restores it. The window is made short first, so the long row menu fits
    // neither below nor above its row: every item, the first one included, must still be reachable.
    const viewport = page.viewportSize();
    await page.setViewportSize({ width: 1280, height: 520 });
    await rowOperation(page, p1Title, "Pin");
    if (viewport) await page.setViewportSize(viewport);
    await expect(page.getByText(`Pinned: ${p1Title}`)).toBeVisible();
    await expect(page.getByText(c1Title, { exact: true })).toBeVisible();
    await expect(page.getByText(c2Title, { exact: true })).toBeVisible();
    await expect(page.getByText(c3Title, { exact: true })).toHaveCount(0);
    await page.getByRole("button", { name: `Unpin ${p1Title}` }).click();
    await expect(page.getByText(`Pinned: ${p1Title}`)).toHaveCount(0);
    await expect(page.getByText(c3Title, { exact: true })).toBeVisible();

    // 6. Deleting p1 from its row menu is refused (409): it is still targeted by c1/c2's
    // `parent` relation, and the confirm dialog names that.
    await rowOperation(page, p1Title, "Delete");
    await readyDialog(page, "Delete entity?");
    const [blockedDelete] = await Promise.all([
      page.waitForResponse(
        (r) => r.url().endsWith(`/api/v1/entities/${p1EntityId}`) && r.request().method() === "DELETE",
      ),
      page.getByRole("dialog").getByRole("button", { name: "Delete", exact: true }).click(),
    ]);
    expect(blockedDelete.status()).toBe(409);
    await expect(
      page.getByRole("dialog").getByText("This entity is still targeted by another entity's relation."),
    ).toBeVisible();
    await page.getByRole("dialog").getByRole("button", { name: "Cancel", exact: true }).click();
    await expect(page.getByText(p1Title, { exact: true })).toBeVisible();

    // 7. A second parallel hierarchy (global-setup's throwaway value, flagged on the SAME
    // `parent` relation as `composition` — see step 0) reproduces the identical p1/c1/c2
    // nesting once the toolbar's Hierarchy picker switches to it: same relation, same tree.
    // Switching back restores the default `composition` view.
    const hierarchyPicker = page.getByRole("combobox", { name: "Hierarchy", exact: true });
    await expect(hierarchyPicker).toHaveValue("composition");
    await hierarchyPicker.click();
    await page.getByRole("option", { name: secondHierarchy, exact: true }).click();
    await expect(hierarchyPicker).toHaveValue(secondHierarchy);
    await expect(page.getByText(p1Title, { exact: true })).toBeVisible();
    await expect(page.getByText(c1Title, { exact: true })).toBeVisible();
    await expect(page.getByText(c2Title, { exact: true })).toBeVisible();
    await page.getByRole("button", { name: `Toggle children of ${p1Title}` }).click();
    await expect(page.getByText(c1Title, { exact: true })).toHaveCount(0);
    await expect(page.getByText(c2Title, { exact: true })).toHaveCount(0);
    await page.getByRole("button", { name: `Toggle children of ${p1Title}` }).click();
    await expect(page.getByText(c1Title, { exact: true })).toBeVisible();
    await expect(page.getByText(c2Title, { exact: true })).toBeVisible();

    await hierarchyPicker.click();
    await page.getByRole("option", { name: "composition", exact: true }).click();
    await expect(hierarchyPicker).toHaveValue("composition");
  } finally {
    // Cleanup: the children first (c1/c2 reference p1, c3 references the team), then p1, then
    // the team (now unreferenced), then the child blueprint (it targets the parent), then the
    // parent blueprint.
    for (const id of [c1EntityId, c2EntityId, c3EntityId]) {
      if (!id) continue;
      const deleted = await page.request.delete(`/api/v1/entities/${id}`, { headers: authHeaders });
      expect(deleted.status(), "cleanup: delete the referring entities before their targets").toBe(204);
    }
    if (p1EntityId) {
      const deleted = await page.request.delete(`/api/v1/entities/${p1EntityId}`, { headers: authHeaders });
      expect(deleted.status()).toBe(204);
    }
    if (teamEntityId) {
      const deleted = await page.request.delete(`/api/v1/entities/${teamEntityId}`, { headers: authHeaders });
      expect(deleted.status(), "cleanup: delete the team only after its owned entity is gone").toBe(204);
    }
    if (childBpId) {
      const deleted = await page.request.delete(`/api/v1/blueprints/${childBpId}`, { headers: authHeaders });
      expect(deleted.status(), "cleanup: delete the dependent blueprint before its target").toBe(204);
    }
    if (parentBpId) {
      const deleted = await page.request.delete(`/api/v1/blueprints/${parentBpId}`, { headers: authHeaders });
      expect(deleted.status()).toBe(204);
    }
  }
});

// The long-forest rendering (2.20.1): past 300 rows the Entity hierarchy mounts only the rows in
// view (window-scrolled, measured heights) instead of one DOM row per entity. Seeds 320 chained
// entities of one throwaway blueprint through the batched import (`seedEntityChain`), narrows
// the tree to this run with the search filter and expands everything, then proves the DOM stays
// small, the first row is on screen, scrolling the WINDOW to the bottom mounts a different row
// whose Operations menu still opens, and the windowed list passes the shared axe scan. Owns only
// its `e2e-eh-*` blueprint and entities (no `_team`, no second hierarchy value).
test("a 320-row Entity hierarchy renders only the rows in view", async ({ page }) => {
  test.slow();
  await login(page);
  const adminToken = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(adminToken !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const authHeaders = { Authorization: `Bearer ${adminToken}` };

  const run = uniqueText("e2e-eh");
  const blueprint = `${run}-bp-long`;
  const total = 320;
  const storedIds: number[] = [];
  let blueprintId: number | undefined;

  try {
    // 0. The blueprint (a single `parent` self-relation flagged as the `composition`
    // hierarchy) and its 320 chained entities: eight chains of 40, so rows nest 40 deep.
    const blueprintResp = await page.request.post("/api/v1/blueprints", {
      headers: authHeaders,
      data: {
        identifier: blueprint,
        title: "E2E EH Long Blueprint",
        schema: { properties: {}, required: [] },
        relations: { parent: { title: "Parent", target: blueprint, required: false, many: false } },
        hierarchyRelations: { composition: "parent" },
      },
    });
    expect(blueprintResp.status()).toBe(201);
    blueprintId = (await blueprintResp.json()).id;
    await seedEntityChain(page.request, adminToken!, blueprint, run, total, { chainLength: 40, created: storedIds });

    // 1. Open the hierarchy narrowed to this run, on the composition hierarchy, fully expanded.
    await page.goto("/entity-hierarchy");
    await expect(page.getByRole("heading", { name: "Entity hierarchy" })).toBeVisible();
    await openFilters(page);
    await page.getByRole("textbox", { name: "Search" }).fill(run);
    await page.getByRole("combobox", { name: "Hierarchy", exact: true }).click();
    await page.getByRole("option", { name: "composition", exact: true }).click();
    await page.getByRole("button", { name: "Expand all" }).click();

    // 2. 320 rows are over the threshold: the first row is on screen, but only a window of the
    // rows is in the DOM (a row's Operations kebab is its per-row marker).
    const operations = page.getByRole("button", { name: /^Operations for / });
    await expect(page.getByRole("button", { name: `Operations for ${run} 0`, exact: true })).toBeVisible();
    await expect.poll(() => operations.count()).toBeGreaterThan(5);
    expect(await operations.count()).toBeLessThan(total / 2);

    // 3. The windowed list is accessible (the accessibility spec's tags and colour-contrast waiver).
    const scan = await new AxeBuilder({ page })
      .withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"])
      .disableRules(["color-contrast"])
      .include("main")
      .analyze();
    expect(scan.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.target.join(" ")).join(", ")}`)).toEqual([]);

    // 4. Scrolling the window to the bottom mounts the other end of the list: the first row
    // unmounts, the last mounted row's Operations menu opens and closes. Re-scrolling inside
    // the retry absorbs the list growing as freshly mounted rows are measured.
    await expect(async () => {
      await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight));
      await expect(page.getByRole("button", { name: `Operations for ${run} 0`, exact: true })).toHaveCount(0, {
        timeout: 1_000,
      });
      await expect(operations.last()).toBeVisible({ timeout: 1_000 });
    }).toPass({ timeout: 20_000 });
    expect(await operations.count()).toBeLessThan(total / 2);
    await operations.last().click();
    await expect(page.getByRole("menuitem", { name: "Edit", exact: true })).toBeVisible();
    await page.keyboard.press("Escape");
    await expect(page.getByRole("menu")).toHaveCount(0);
  } finally {
    // Cleanup: every entity (a referrer before its target, so newest first), then the blueprint.
    for (const id of [...storedIds].reverse()) {
      const deleted = await page.request.delete(`/api/v1/entities/${id}`, { headers: authHeaders });
      expect(deleted.status(), "cleanup: delete the referring entity before its target").toBe(204);
    }
    if (blueprintId) {
      const deleted = await page.request.delete(`/api/v1/blueprints/${blueprintId}`, { headers: authHeaders });
      expect(deleted.status()).toBe(204);
    }
  }
});
