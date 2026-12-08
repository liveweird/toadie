import { expect, expectNoAccessibilityViolations, login, readyDialog, runHierarchy, test, uniqueText } from "./helpers";

// Two throwaway blueprints and four entities form a 2x2 matrix. The child blueprint maps its
// rows to opposite axis parents in `composition` and the run's second hierarchy, so its one
// `calls` edge changes aggregate direction when the hierarchy changes.
test("the Entity matrix aggregates descendant relations by hierarchy and drills into a cell", async ({ page }, testInfo) => {
  await login(page);
  const adminToken = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(adminToken !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const authHeaders = { Authorization: `Bearer ${adminToken}` };

  const run = uniqueText("e2e-em");
  const axisBlueprint = `${run}-axis`;
  const childBlueprint = `${run}-child`;
  const axisBlueprintTitle = "E2E EM Services";
  const childBlueprintTitle = "E2E EM Workloads";
  const axisAIdentifier = `${run}-service-a`;
  const axisBIdentifier = `${run}-service-b`;
  const childAIdentifier = `${run}-workload-a`;
  const childBIdentifier = `${run}-workload-b`;
  const axisATitle = "E2E EM Service A";
  const axisBTitle = "E2E EM Service B";
  const childATitle = "E2E EM Workload A";
  const childBTitle = "E2E EM Workload B";
  const aToBLabel = `${axisATitle} (${axisAIdentifier}) → ${axisBTitle} (${axisBIdentifier})`;
  const bToALabel = `${axisBTitle} (${axisBIdentifier}) → ${axisATitle} (${axisAIdentifier})`;
  const callsLabel = `${childBlueprintTitle} · Calls (${childBlueprint} / calls)`;
  const secondHierarchy = runHierarchy();

  const entityIds: number[] = [];
  let childBlueprintId: number | undefined;
  let axisBlueprintId: number | undefined;

  const createEntity = async (data: Record<string, unknown>) => {
    const response = await page.request.post("/api/v1/entities", { headers: authHeaders, data });
    expect(response.status()).toBe(201);
    entityIds.push((await response.json()).id);
  };

  try {
    const axisResponse = await page.request.post("/api/v1/blueprints", {
      headers: authHeaders,
      data: {
        identifier: axisBlueprint,
        title: axisBlueprintTitle,
        schema: { properties: {}, required: [] },
        relations: {
          depends_on: {
            title: "Depends on",
            description: "A direct dependency between services",
            target: axisBlueprint,
            required: false,
            many: true,
          },
        },
      },
    });
    expect(axisResponse.status()).toBe(201);
    axisBlueprintId = (await axisResponse.json()).id;

    const childResponse = await page.request.post("/api/v1/blueprints", {
      headers: authHeaders,
      data: {
        identifier: childBlueprint,
        title: childBlueprintTitle,
        schema: { properties: { workload_role: { type: "string", title: "Workload role" } }, required: [] },
        relations: {
          composition_parent: {
            title: "Composition parent",
            target: axisBlueprint,
            required: false,
            many: false,
          },
          deployment_parent: {
            title: "Deployment parent",
            target: axisBlueprint,
            required: false,
            many: false,
          },
          calls: {
            title: "Calls",
            description: "A workload calls another workload",
            target: childBlueprint,
            required: false,
            many: true,
          },
        },
        hierarchyRelations: {
          composition: "composition_parent",
          [secondHierarchy]: "deployment_parent",
        },
      },
    });
    expect(childResponse.status()).toBe(201);
    childBlueprintId = (await childResponse.json()).id;

    await createEntity({ blueprint: axisBlueprint, identifier: axisBIdentifier, title: axisBTitle });
    await createEntity({
      blueprint: axisBlueprint,
      identifier: axisAIdentifier,
      title: axisATitle,
      relations: { depends_on: [axisBIdentifier] },
    });
    await createEntity({
      blueprint: childBlueprint,
      identifier: childBIdentifier,
      title: childBTitle,
      relations: {
        composition_parent: axisBIdentifier,
        deployment_parent: axisAIdentifier,
      },
    });
    await createEntity({
      blueprint: childBlueprint,
      identifier: childAIdentifier,
      title: childATitle,
      properties: { workload_role: "Payment consumer" },
      relations: {
        composition_parent: axisAIdentifier,
        deployment_parent: axisBIdentifier,
        calls: [childBIdentifier],
      },
    });

    await page.goto("/entity-hierarchy");
    await page.getByRole("link", { name: "Entity matrix", exact: true }).click();
    await expect(page).toHaveURL(/\/entity-matrix$/);
    await expect(page.getByRole("heading", { name: "Entity matrix" })).toBeVisible();

    const blueprintPicker = page.getByRole("combobox", { name: "Blueprint", exact: true });
    await expect(blueprintPicker).toHaveValue("");
    await blueprintPicker.click();
    await page.getByRole("option", { name: `${axisBlueprintTitle} (${axisBlueprint})`, exact: true }).click();

    const hierarchyPicker = page.getByRole("combobox", { name: "Hierarchy", exact: true });
    await expect(hierarchyPicker).toHaveValue("composition");
    await expect(page.getByRole("switch", { name: "Include descendant relations" })).toBeChecked();

    const strongCell = page.getByRole("button", { name: `${aToBLabel}: 3 dependencies` });
    const weakCell = page.getByRole("button", { name: `${bToALabel}: 1 dependency` });
    for (const scheme of ["light", "dark"] as const) {
      await page.emulateMedia({ colorScheme: scheme });
      await expect(page.locator("html")).toHaveAttribute("data-mantine-color-scheme", scheme);
      const strongColor = await strongCell.evaluate((cell) => getComputedStyle(cell).backgroundColor);
      expect(await weakCell.evaluate((cell) => getComputedStyle(cell).backgroundColor)).not.toBe(strongColor);
      if (scheme === "light") {
        await testInfo.attach("entity-matrix-overview", {
          body: await page.screenshot({ animations: "disabled" }),
          contentType: "image/png",
        });
      }
    }

    // Keep only `calls`. Containment links and the direct axis dependency are concrete,
    // independently filterable relations, so the control lists them as well.
    await page.getByRole("button", { name: "Relation types", exact: true }).click();
    await page.getByRole("checkbox", { name: `${axisBlueprintTitle} · Depends on (${axisBlueprint} / depends_on)` }).uncheck();
    await page.getByRole("checkbox", { name: `${childBlueprintTitle} · Composition parent (${childBlueprint} / composition_parent)` }).uncheck();
    await page.getByRole("checkbox", { name: `${childBlueprintTitle} · Deployment parent (${childBlueprint} / deployment_parent)` }).uncheck();
    await page.keyboard.press("Escape");

    const aToB = page.getByRole("button", { name: `${aToBLabel}: 1 dependency` });
    await expect(aToB).toBeVisible();
    await aToB.click();
    const details = await readyDialog(page, aToBLabel);
    await expect(details.getByText("Calls", { exact: true })).toBeVisible();
    await expect(details.getByText(childATitle, { exact: true })).toBeVisible();
    await expect(details.getByText(childBTitle, { exact: true })).toBeVisible();
    await expect(details.getByText("A workload calls another workload")).toBeVisible();
    await details.getByRole("button", { name: "Show entity properties" }).click();
    await expect(details.getByText("Payment consumer")).toBeVisible();
    await testInfo.attach("entity-matrix-dependency-details", {
      body: await page.screenshot({ animations: "disabled" }),
      contentType: "image/png",
    });
    await details.getByRole("button", { name: "Close" }).click();
    await expect(aToB).toBeFocused();

    // The concrete calls edge moves to the opposite aggregate cell in the second hierarchy.
    await hierarchyPicker.click();
    await page.getByRole("option", { name: secondHierarchy, exact: true }).click();
    await expect(page.getByRole("button", { name: `${bToALabel}: 1 dependency` })).toBeVisible();
    await expect(page.getByRole("button", { name: `${aToBLabel}: 0 dependencies` })).toBeVisible();

    await page.getByRole("switch", { name: "Include descendant relations" }).uncheck();
    await expect(page.getByRole("button", { name: `${bToALabel}: 0 dependencies` })).toBeVisible();
    await page.getByRole("switch", { name: "Include descendant relations" }).check();
    await expect(page.getByRole("button", { name: `${bToALabel}: 1 dependency` })).toBeVisible();

    await page.getByRole("button", { name: "Relation types", exact: true }).click();
    await page.getByRole("checkbox", { name: callsLabel }).uncheck();
    await page.keyboard.press("Escape");
    await expect(page.getByRole("button", { name: `${bToALabel}: 0 dependencies` })).toBeVisible();

    const matrixRegion = page.getByRole("region", { name: "Entity dependencies" });
    await expectNoAccessibilityViolations(page, { include: ['[role="region"][aria-label="Entity dependencies"]'] });

    await page.setViewportSize({ width: 375, height: 740 });
    await expect.poll(() => matrixRegion.evaluate((region) => region.scrollWidth > region.clientWidth)).toBe(true);
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(375);
  } finally {
    // Sources precede their targets, then the dependent blueprint precedes its target.
    for (const id of [...entityIds].reverse()) {
      const deleted = await page.request.delete(`/api/v1/entities/${id}`, { headers: authHeaders });
      expect(deleted.status(), "cleanup: delete relation sources before their targets").toBe(204);
    }
    if (childBlueprintId) {
      const deleted = await page.request.delete(`/api/v1/blueprints/${childBlueprintId}`, { headers: authHeaders });
      expect(deleted.status(), "cleanup: delete the dependent blueprint before its target").toBe(204);
    }
    if (axisBlueprintId) {
      const deleted = await page.request.delete(`/api/v1/blueprints/${axisBlueprintId}`, { headers: authHeaders });
      expect(deleted.status()).toBe(204);
    }
  }
});
