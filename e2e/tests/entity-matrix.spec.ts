import type { Locator } from "@playwright/test";
import { expect, expectNoAccessibilityViolations, login, readyDialog, runHierarchy, test, uniqueText } from "./helpers";

async function cellPalette(cell: Locator) {
  const { background, text } = await cell.evaluate((element) => {
    const canvas = document.createElement("canvas");
    canvas.width = canvas.height = 1;
    const context = canvas.getContext("2d")!;
    const rgb = (color: string) => {
      context.fillStyle = color;
      context.fillRect(0, 0, 1, 1);
      return [...context.getImageData(0, 0, 1, 1).data.slice(0, 3)];
    };
    const style = getComputedStyle(element);
    return { background: rgb(getComputedStyle(element.closest("td") ?? element).backgroundColor), text: rgb(style.color) };
  });
  const luminance = (rgb: number[]) => {
    const [r, g, b] = rgb.map((channel) => {
      const srgb = channel / 255;
      return srgb <= 0.04045 ? srgb / 12.92 : ((srgb + 0.055) / 1.055) ** 2.4;
    });
    return 0.2126 * r + 0.7152 * g + 0.0722 * b;
  };
  const [dark, light] = [luminance(background), luminance(text)].sort((a, b) => a - b);
  return { background, contrast: (light + 0.05) / (dark + 0.05) };
}

// Two throwaway blueprints form a 2x2 service matrix and a grouped workload matrix. The child blueprint maps its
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
    for (let index = 3; index <= 16; index += 1) {
      await createEntity({
        blueprint: childBlueprint,
        identifier: `${run}-workload-${index}`,
        title: `E2E EM Workload ${index}`,
        relations: {
          composition_parent: axisAIdentifier,
          deployment_parent: axisAIdentifier,
          ...(index === 4 ? { calls: [`${run}-workload-3`] } : {}),
        },
      });
    }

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
    await expect(strongCell).toHaveAccessibleDescription("Coupling · No shared parent");
    const heatLegend = page.getByRole("group", { name: "Dependencies per cell" });
    for (const scheme of ["light", "dark"] as const) {
      await page.emulateMedia({ colorScheme: scheme });
      await expect(page.locator("html")).toHaveAttribute("data-mantine-color-scheme", scheme);
      const strong = await cellPalette(strongCell);
      const weak = await cellPalette(weakCell);
      expect(weak.background).not.toEqual(strong.background);
      const strongest = await cellPalette(heatLegend.locator('[data-category="coupling"] [data-intensity="8"]'));
      for (const palette of [strong, weak, strongest]) {
        const [red, green, blue] = palette.background;
        expect(red).toBeGreaterThan(green);
        expect(green).toBeGreaterThan(blue);
        expect(palette.contrast).toBeGreaterThanOrEqual(4.5);
      }
      const cohesion = await cellPalette(heatLegend.locator('[data-category="cohesion"] [data-intensity="8"]'));
      const [red, green, blue] = cohesion.background;
      expect(green).toBeGreaterThan(red);
      expect(green).toBeGreaterThan(blue);
      expect(cohesion.contrast).toBeGreaterThanOrEqual(4.5);
      if (scheme === "light") {
        await testInfo.attach("entity-matrix-overview", {
          body: await page.screenshot({ animations: "disabled" }),
          contentType: "image/png",
        });
      }
    }

    await strongCell.click();
    const groupedDetails = await readyDialog(page, aToBLabel);
    const groupSummaries = groupedDetails.locator("summary");
    await expect(groupSummaries).toHaveCount(3);
    const callsGroup = groupSummaries.filter({ hasText: callsLabel });
    const directGroup = groupSummaries.filter({ hasText: "Depends on" });
    await expect(callsGroup).toContainText("1 dependency");
    await expect(callsGroup).toHaveAttribute("aria-expanded", "false");
    await callsGroup.focus();
    await page.keyboard.press("Enter");
    await expect(callsGroup).toHaveAttribute("aria-expanded", "true");
    await directGroup.click();
    await expect(directGroup).toHaveAttribute("aria-expanded", "true");
    await expect(callsGroup).toHaveAttribute("aria-expanded", "true");
    await expectNoAccessibilityViolations(page, { include: ['[role="dialog"]'] });
    await callsGroup.click();
    await expect(groupedDetails.getByText("A workload calls another workload")).toBeHidden();
    await expect(directGroup).toHaveAttribute("aria-expanded", "true");
    await groupedDetails.getByRole("button", { name: "Close" }).click();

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
    expect((await details.boundingBox())!.width).toBeGreaterThan(700);
    const grouping = details.getByRole("combobox", { name: "Group by" });
    await expect(grouping).toHaveValue("Relation type");
    await grouping.click();
    await page.getByRole("option", { name: "Source entity", exact: true }).click();
    await expect(details.locator("summary").filter({ hasText: childATitle })).toContainText("1 dependency");
    await grouping.click();
    await page.getByRole("option", { name: "Target entity", exact: true }).click();
    await expect(details.locator("summary").filter({ hasText: childBTitle })).toContainText("1 dependency");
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

    const hideEmpty = page.getByRole("checkbox", { name: "Hide empty rows and columns" });
    await hideEmpty.check();
    const sparseTable = page.getByRole("table", { name: "Entity dependencies" });
    await expect(sparseTable.locator('th[scope="row"]')).toHaveCount(2);
    await expect(sparseTable.locator('th[scope="col"]')).toHaveCount(1);
    await expect(sparseTable.locator('th[scope="col"]')).toContainText(axisATitle);

    await page.getByRole("button", { name: "Relation types", exact: true }).click();
    await page.getByRole("checkbox", { name: callsLabel }).uncheck();
    await page.keyboard.press("Escape");
    await expect(page.getByRole("status").filter({ hasText: "No dependencies match the current filters." })).toBeVisible();
    await hideEmpty.uncheck();
    await expect(page.getByRole("button", { name: `${bToALabel}: 0 dependencies` })).toBeVisible();

    // Workloads have actual parent entities in this hierarchy. One service groups fifteen
    // workloads on each axis, while the other service contains the remaining workload.
    await page.setViewportSize({ width: 1440, height: 1200 });
    await blueprintPicker.click();
    await page.getByRole("option", { name: `${childBlueprintTitle} (${childBlueprint})`, exact: true }).click();
    const matrixRegion = page.getByRole("region", { name: "Entity dependencies" });
    const cohesionCell = matrixRegion.getByRole("button", {
      name: `E2E EM Workload 4 (${run}-workload-4) → E2E EM Workload 3 (${run}-workload-3): 1 dependency`,
    });
    await expect(cohesionCell).toHaveAccessibleDescription("Cohesion · Shared parent");
    const [cohesionRed, cohesionGreen] = (await cellPalette(cohesionCell)).background;
    expect(cohesionGreen).toBeGreaterThan(cohesionRed);
    await expect(matrixRegion.locator('th[scope="colgroup"]').filter({ hasText: axisATitle })).toHaveAttribute("colspan", "15");
    await expect(matrixRegion.locator('th[scope="rowgroup"]').filter({ hasText: axisATitle })).toHaveAttribute("rowspan", "15");
    const column = matrixRegion.locator('th[scope="col"]').filter({ hasText: childATitle });
    await expect(column).toBeVisible();
    const heading = await column.evaluate((header) => ({
      width: header.getBoundingClientRect().width,
      writingMode: getComputedStyle(header.firstElementChild!).writingMode,
    }));
    expect(heading.width).toBeLessThan(72);
    expect(heading.writingMode).toBe("vertical-rl");
    await expect.poll(() => matrixRegion.evaluate((region) => ({
      horizontal: region.scrollWidth - region.clientWidth,
      vertical: region.scrollHeight - region.clientHeight,
      page: document.documentElement.scrollHeight - window.innerHeight,
    }))).toEqual({ horizontal: 0, vertical: 0, page: 0 });
    await expectNoAccessibilityViolations(page, { include: ['[role="region"][aria-label="Entity dependencies"]'] });

    await page.setViewportSize({ width: 1440, height: 390 });
    await expect.poll(() => matrixRegion.evaluate((region) => region.scrollHeight - region.clientHeight)).toBe(0);
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollHeight)).toBeGreaterThan(390);

    await page.setViewportSize({ width: 375, height: 740 });
    // Let the responsive sidebar finish moving before measuring the pinned headers.
    await expect.poll(() => matrixRegion.evaluate((region) => region.clientWidth)).toBeGreaterThan(300);
    await expect.poll(() => matrixRegion.evaluate((region) => region.scrollWidth > region.clientWidth)).toBe(true);
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(375);
    const sticky = await matrixRegion.evaluate((region) => {
      const headers = [region.querySelector('th[scope="rowgroup"]')!, region.querySelector('th[scope="row"]')!];
      region.scrollLeft = 1;
      const before = headers.map((header) => header.getBoundingClientRect().left);
      region.scrollLeft = region.scrollWidth;
      const after = headers.map((header) => header.getBoundingClientRect().left);
      const scrollLeft = region.scrollLeft;
      region.scrollLeft = 0;
      return { before, after, scrollLeft };
    });
    expect(sticky.scrollLeft).toBeGreaterThan(20);
    expect(sticky.after.every((left, i) => Math.abs(left - sticky.before[i]) <= 1)).toBe(true);

    await matrixRegion.getByRole("button", {
      name: `${childATitle} (${childAIdentifier}) → ${childBTitle} (${childBIdentifier}): 1 dependency`,
    }).click();
    const mobileDetails = await readyDialog(page, `${childATitle} (${childAIdentifier}) → ${childBTitle} (${childBIdentifier})`);
    await expect(mobileDetails.getByRole("combobox", { name: "Group by" })).toBeVisible();
    expect((await mobileDetails.boundingBox())!.width).toBeLessThanOrEqual(375);
    await mobileDetails.getByRole("button", { name: "Close" }).click();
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
