import { accountMenu, expect, login, readyDialog, test } from "./helpers";

const REFRESH_PATH = "/api/v1/refresh";

async function openTutorialLibrary(page: Parameters<typeof accountMenu>[0]) {
  await accountMenu(page).click();
  await page.getByRole("menuitem", { name: "Tutorials", exact: true }).click();
  return readyDialog(page, "Tutorials");
}

async function expectTutorialStep(page: Parameters<typeof accountMenu>[0], current: number, total: number) {
  const step = page.getByRole("dialog");
  await expect(step).toBeVisible();
  await expect(step).toHaveAccessibleName(/\S/);
  await expect(step.getByText(`Step ${current} of ${total}`, { exact: true })).toBeVisible();
  return step;
}

async function tutorialTotal(page: Parameters<typeof accountMenu>[0]) {
  const progress = page.getByRole("dialog").getByText(/^Step 1 of \d+$/);
  await expect(progress).toBeVisible();
  const match = (await progress.textContent())?.match(/of (\d+)$/);
  expect(match).not.toBeNull();
  return Number(match![1]);
}

async function finishTutorial(page: Parameters<typeof accountMenu>[0], expectedTotal?: number, illustratedStep?: number) {
  const total = expectedTotal ?? await tutorialTotal(page);
  for (let current = 1; current < total; current += 1) {
    const step = await expectTutorialStep(page, current, total);
    if (current === illustratedStep) await expect(step.getByRole("figure")).toBeVisible();
    await step.getByRole("button", { name: "Next", exact: true }).click();
  }
  const last = await expectTutorialStep(page, total, total);
  await last.getByRole("button", { name: "Done", exact: true }).click();
  await expect(page.getByRole("dialog")).toHaveCount(0);
}

// Tutorials are an on-demand, read-only explanation layer. This journey owns no server-side
// state and records every API mutation after sign-in to keep that product invariant black-boxed.
test("tutorials explain the app and both product worlds without changing workspace data", async ({ page }) => {
  await login(page);
  const writes: string[] = [];
  page.on("request", (request) => {
    const url = new URL(request.url());
    if (url.pathname.startsWith("/api/v1/") && request.method() !== "GET" && url.pathname !== REFRESH_PATH) {
      writes.push(`${request.method()} ${url.pathname}`);
    }
  });

  // The library stays usable at phone width and exposes the session's available tutorials in
  // product terms. Conformance is deployment-gated, so this journey only pins its absence or its
  // placement under Port, never one environment-specific value.
  await page.setViewportSize({ width: 320, height: 844 });
  const header = page.getByRole("banner");
  const help = header.getByRole("button", { name: "How this page works", exact: true });
  const search = header.getByRole("button", { name: "Search and jump to…", exact: true });
  await expect.poll(async () => {
    const [helpBox, searchBox, accountBox] = await Promise.all([
      help.boundingBox(), search.boundingBox(), accountMenu(page).boundingBox(),
    ]);
    return Boolean(helpBox && searchBox && accountBox &&
      helpBox.x + helpBox.width <= searchBox.x && searchBox.x + searchBox.width <= accountBox.x &&
      accountBox.x + accountBox.width <= 320);
  }).toBe(true);
  let library = await openTutorialLibrary(page);
  const portGroup = library.getByRole("heading", { name: "Port", exact: true }).locator("..");
  const backstageGroup = library.getByRole("heading", { name: "Backstage", exact: true }).locator("..");
  const administrationGroup = library.getByRole("heading", { name: "Administration", exact: true }).locator("..");
  await expect(portGroup).toBeVisible();
  await expect(backstageGroup).toBeVisible();
  await expect(administrationGroup).toBeVisible();
  await expect(library.getByRole("button", { name: "Quick app tour", exact: true })).toBeVisible();
  await expect(portGroup.getByRole("button", { name: "Entity matrix", exact: true })).toBeVisible();
  await expect(backstageGroup.getByRole("button", { name: "Hierarchy", exact: true })).toBeVisible();
  const conformance = portGroup.getByRole("button", { name: "Conformance", exact: true });
  expect([0, 1]).toContain(await conformance.count());
  expect(await library.getByRole("button", { name: "Conformance", exact: true }).count()).toBe(await conformance.count());
  await library.getByRole("button", { name: "Quick app tour", exact: true }).click();

  // The five-stop overview explains the shell in place. Back really revisits the prior stop,
  // completion closes it, and none of those steps changes the current route.
  const quickTourUrl = page.url();
  let quickStep = await expectTutorialStep(page, 1, 5);
  await quickStep.getByRole("button", { name: "Next", exact: true }).click();
  quickStep = await expectTutorialStep(page, 2, 5);
  await expect(quickStep.getByRole("figure")).toBeVisible();
  const worldSwitch = page.getByRole("radiogroup", { name: "Product world" });
  await expect(worldSwitch).toBeInViewport();
  await expect(page.getByTestId("spotlight").locator("path").nth(1)).toBeAttached();
  const backstageSwitch = await worldSwitch.getByText("Backstage", { exact: true }).boundingBox();
  expect(backstageSwitch).not.toBeNull();
  await page.mouse.click(backstageSwitch!.x + backstageSwitch!.width / 2, backstageSwitch!.y + backstageSwitch!.height / 2);
  expect(page.url()).toBe(quickTourUrl);
  await quickStep.getByRole("button", { name: "Back", exact: true }).click();
  await expectTutorialStep(page, 1, 5);
  await finishTutorial(page, 5);
  expect(page.url()).toBe(quickTourUrl);

  // A completed overview remains replayable. Escape is the explicit exit path and closes the
  // active step without navigation.
  library = await openTutorialLibrary(page);
  await library.getByRole("button", { name: "Quick app tour", exact: true }).click();
  quickStep = await expectTutorialStep(page, 1, 5);
  await expect(quickStep.getByRole("button", { name: "Exit tutorial", exact: true })).toBeVisible();
  await quickStep.getByRole("button", { name: "Exit tutorial", exact: true }).click();
  await expect(page.getByRole("dialog")).toHaveCount(0);
  expect(page.url()).toBe(quickTourUrl);

  // Launch a Backstage tutorial from the Port world. The library changes worlds, waits for the
  // lazy page, and only then presents the page's walkthrough.
  await page.setViewportSize({ width: 1280, height: 800 });
  library = await openTutorialLibrary(page);
  const hierarchyChunk = /\/assets\/Hierarchy-[\w-]+\.js$/;
  let releaseChunk!: () => void;
  const holdChunk = new Promise<void>((resolve) => { releaseChunk = resolve; });
  await page.route(hierarchyChunk, async (route) => {
    await holdChunk;
    await route.continue();
  }, { times: 1 });
  try {
    const request = page.waitForRequest(hierarchyChunk);
    await library.getByRole("button", { name: "Hierarchy", exact: true }).click();
    await request;
    await expect(page.getByRole("dialog")).toHaveCount(0);
  } finally {
    releaseChunk();
  }
  await expect(page).toHaveURL(/\/hierarchy$/);
  await expect(page.getByRole("heading", { name: "Hierarchy", exact: true })).toBeVisible();
  await expect(page.getByTestId("spotlight").locator("path").nth(1)).toBeAttached();
  await finishTutorial(page);

  await page.goto("/files");
  await help.click();
  const catalogGuide = page.getByRole("dialog", { name: "Catalog files", exact: true });
  await expect(catalogGuide.getByRole("figure", { name: /^Component and production filters/ })).toBeVisible();
  await catalogGuide.getByRole("button", { name: "Exit tutorial", exact: true }).click();
  await expect(catalogGuide).toHaveCount(0);

  // The help button in the shared app header opens the current guide. Exercise a representative
  // Port canvas, exit it, and verify focus returns to that launcher.
  await page.goto("/entity-matrix");
  await expect(page.getByRole("heading", { name: "Entity matrix", exact: true })).toBeVisible();
  const pageLauncher = header.getByRole("button", { name: "How this page works", exact: true });
  await pageLauncher.click();
  const matrixTotal = await tutorialTotal(page);
  expect(matrixTotal).toBeGreaterThan(1);
  const matrixStep = await expectTutorialStep(page, 1, matrixTotal);
  await expect(matrixStep.getByRole("button", { name: "Next", exact: true })).toBeFocused();
  await page.keyboard.press("Escape");
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await expect(pageLauncher).toBeFocused();

  // It can immediately be replayed and completed from the help button.
  await pageLauncher.click();
  await finishTutorial(page, matrixTotal, 3);
  await expect(pageLauncher).toBeFocused();

  await page.goto("/changelog");
  const libraryLauncher = header.getByRole("button", { name: "Tutorials", exact: true });
  await libraryLauncher.click();
  await readyDialog(page, "Tutorials");
  await page.keyboard.press("Escape");
  await expect(libraryLauncher).toBeFocused();

  // Use the browser's saved locale so translation coverage doesn't change the shared seed account.
  await page.evaluate(() => localStorage.setItem("toadie.lang", "pl"));
  await page.goto("/entity-matrix");
  await header.getByRole("button", { name: "Jak działa ta strona", exact: true }).click();
  const polishGuide = page.getByRole("dialog");
  for (const step of [1, 2]) {
    await expect(polishGuide.getByText(`Krok ${step} z ${matrixTotal}`, { exact: true })).toBeVisible();
    await polishGuide.getByRole("button", { name: "Dalej", exact: true }).click();
  }
  const polishDiagram = polishGuide.getByRole("figure", { name: /^Skierowana macierz trzech encji/ });
  await expect(polishDiagram).toBeVisible();
  await expect(polishDiagram.getByText("◆ Sprzężenie", { exact: true })).toBeVisible();
  expect(writes).toEqual([]);
});
