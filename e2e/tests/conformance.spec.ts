import type { APIRequestContext } from "@playwright/test";
import { expect, login, readyDialog, readyFormDialog, test, uniqueText, waitForApi } from "./helpers";

// ADR conformance, phase 1 "Applicability" (2.39.0) and phase 2 "Manual" (2.40.0): Hammurabi pushes rules through the machine
// surface (`/integration/conformance/v1`, a `rules`-scope key); the reconciler turns each ACTIVE
// rule's scope query into records; the SPA shows them; a person attests the MANUAL rule's record
// from the entity's Rules section. The stack must run with
// CONFORMANCE_ENABLED=true (and INTEGRATION_ENABLED=true); GET /api/v1/conformance/status says
// whether it does. Locally the journey skips itself on a stack without it; under CI it FAILS
// instead (the sso.spec.ts idiom), so a workflow that loses the flag cannot go green.
// The strings below are the EN `conformance.*` values.
const RULES_BASE = "/integration/conformance/v1/rules";
const RECONCILE_TIMEOUT_MS = 90_000;
// The per-key allowance is 120 requests a minute; two polls every 2 s stay far below it.
const POLL_INTERVAL_MS = 2_000;

type RuleDocument = {
  key: string;
  adrId: number;
  revision: number;
  name: string;
  status: string;
  url: string;
  supersededBy: null;
  scope: { query: string };
  enforcement: {
    mode: "AUTOMATED" | "MANUAL";
    automated: { checkId: string; freshnessDays: number } | null;
    manual: { cadenceDays: number; instructions: string } | null;
    complyBy: string | null;
  };
  overrides: never[];
  deleted?: boolean;
};

/** A collision-free Hammurabi key: `^ADR-\d{4,}$`, nine random digits so re-runs never collide. */
function uniqueAdrKey(): string {
  return `ADR-${Math.floor(100_000_000 + Math.random() * 900_000_000)}`;
}

async function pushRule(request: APIRequestContext, apiKey: string, document: RuleDocument): Promise<void> {
  const response = await request.put(`${RULES_BASE}/${document.key}`, {
    headers: { Authorization: `Bearer ${apiKey}` },
    data: document,
  });
  expect(response.status(), `pushing ${document.key} at revision ${document.revision}`).toBe(200);
  expect(((await response.json()) as { applied: boolean }).applied).toBe(true);
}

test("pushed ADR rules reconcile into the Rules section and the Conformance page, and a manual rule is attested", async ({
  page,
  request,
}) => {
  await login(page);
  const adminToken = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(adminToken !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const adminHeaders = { Authorization: `Bearer ${adminToken}` };

  const status = await request.get("/api/v1/conformance/status", { headers: adminHeaders });
  const enabled = status.ok() && ((await status.json()) as { enabled: boolean }).enabled;
  if (process.env.CI) expect(enabled, "CI must run the stack with CONFORMANCE_ENABLED=true").toBe(true);
  test.skip(!enabled, "ADR conformance is not enabled on this stack (CONFORMANCE_ENABLED) — nothing is observable");

  const blueprintIdentifier = uniqueText("e2e-conf");
  const inScopeIdentifier = `${blueprintIdentifier}-in`;
  const outOfScopeIdentifier = `${blueprintIdentifier}-out`;
  const scopeQuery = `MATCH (s:\`${blueprintIdentifier}\`) WHERE s.zone = 'in' RETURN s`;
  const adoptingKey = uniqueAdrKey();
  const unknownKey = uniqueAdrKey();
  const adoptingName = `Adopting rule ${blueprintIdentifier}`;
  const unknownName = `Unknown rule ${blueprintIdentifier}`;
  const comply = new Date(Date.now() + 365 * 24 * 3600 * 1000).toISOString().slice(0, 10);

  const adopting: RuleDocument = {
    key: adoptingKey,
    adrId: 900_001,
    revision: 1,
    name: adoptingName,
    status: "ACTIVE",
    url: "https://hammurabi.example.com/adrs/900001",
    supersededBy: null,
    scope: { query: scopeQuery },
    enforcement: {
      mode: "AUTOMATED",
      automated: { checkId: "e2e-check", freshnessDays: 7 },
      manual: null,
      complyBy: comply,
    },
    overrides: [],
  };
  const unknown: RuleDocument = {
    key: unknownKey,
    adrId: 900_002,
    revision: 1,
    name: unknownName,
    status: "ACTIVE",
    url: "https://hammurabi.example.com/adrs/900002",
    supersededBy: null,
    scope: { query: scopeQuery },
    enforcement: {
      mode: "MANUAL",
      automated: null,
      manual: { cadenceDays: 90, instructions: "Look at it." },
      complyBy: null,
    },
    overrides: [],
  };

  let blueprintId: number | undefined;
  let inScopeId: number | undefined;
  let outOfScopeId: number | undefined;
  let clientId: number | undefined;
  let apiKey: string | undefined;
  const pushed: RuleDocument[] = [];

  try {
    // Setup through the API: this spec's subject is the conformance journey, not curation.
    const blueprint = await request.post("/api/v1/blueprints", {
      headers: adminHeaders,
      data: {
        identifier: blueprintIdentifier,
        title: "E2E Conformance",
        schema: { properties: { zone: { type: "string", title: "Zone" } }, required: [] },
      },
    });
    expect(blueprint.status()).toBe(201);
    blueprintId = ((await blueprint.json()) as { id: number }).id;

    for (const [identifier, zone] of [
      [inScopeIdentifier, "in"],
      [outOfScopeIdentifier, "out"],
    ] as const) {
      const created = await request.post("/api/v1/entities", {
        headers: adminHeaders,
        data: { blueprint: blueprintIdentifier, identifier, title: `Entity ${zone}`, properties: { zone }, relations: {} },
      });
      expect(created.status()).toBe(201);
      const id = ((await created.json()) as { id: number }).id;
      if (zone === "in") inScopeId = id;
      else outOfScopeId = id;
    }

    const client = await request.post("/api/v1/integration-clients", {
      headers: adminHeaders,
      data: { name: uniqueText("e2e-conf-rules"), scope: "rules" },
    });
    expect(client.status()).toBe(201);
    const createdClient = (await client.json()) as { client: { id: number; scope: string }; apiKey: string };
    clientId = createdClient.client.id;
    apiKey = createdClient.apiKey;
    expect(createdClient.client.scope).toBe("rules");
    const keyHeaders = { Authorization: `Bearer ${apiKey}` };

    // 1. The scope preview answers before anything is pushed: exactly the in-scope entity.
    const preview = await request.post("/integration/conformance/v1/scope/preview", {
      headers: keyHeaders,
      data: { query: scopeQuery },
    });
    expect(preview.status()).toBe(200);
    const previewBody = (await preview.json()) as { diagnostics: unknown[]; total: number };
    expect(previewBody.diagnostics).toEqual([]);
    expect(previewBody.total).toBe(1);

    // 2. Hammurabi pushes the two rules; each wakes the reconciler for its key.
    await pushRule(request, apiKey, adopting);
    pushed.push(adopting);
    await pushRule(request, apiKey, unknown);
    pushed.push(unknown);

    // 3. Wait (bounded) for the reconciler to have run over both rules.
    for (const key of [adoptingKey, unknownKey]) {
      await expect
        .poll(
          async () => {
            const read = await request.get(`${RULES_BASE}/${key}`, { headers: keyHeaders });
            if (read.status() !== 200) return `HTTP ${read.status()}`;
            return ((await read.json()) as { lastReconciledAt: number | null }).lastReconciledAt === null
              ? "pending"
              : "reconciled";
          },
          { message: `${key} must be reconciled`, timeout: RECONCILE_TIMEOUT_MS, intervals: [POLL_INTERVAL_MS] },
        )
        .toBe("reconciled");
    }

    // 4. The in-scope entity's editor lists both rules with their derived statuses.
    await page.goto(`/entities/${inScopeId}/edit`);
    const rulesHeading = page.getByRole("heading", { name: "Rules", exact: true });
    await expect(rulesHeading).toBeVisible();
    const adoptingRow = page.getByRole("row").filter({ hasText: adoptingKey });
    await expect(adoptingRow).toBeVisible();
    await expect(adoptingRow).toContainText(adoptingName);
    await expect(adoptingRow.getByText("Adopting", { exact: true })).toBeVisible();
    await expect(adoptingRow.getByText("Automated", { exact: true })).toBeVisible();
    const unknownRow = page.getByRole("row").filter({ hasText: unknownKey });
    await expect(unknownRow).toBeVisible();
    await expect(unknownRow).toContainText(unknownName);
    await expect(unknownRow.getByText("Unknown", { exact: true })).toBeVisible();
    await expect(unknownRow.getByText("Manual review", { exact: true })).toBeVisible();

    // 4b. The AUTOMATED row offers no Attest button (only the re-check request); the MANUAL one does. The admin
    // attests it: the POST is registered BEFORE the click and its status asserted outside the predicate.
    await expect(adoptingRow.getByRole("button", { name: /^Attest/ })).toHaveCount(0);
    await expect(adoptingRow.getByRole("button", { name: `Request re-check ${adoptingKey}` })).toBeVisible();
    const evidenceHost = "evidence.example.com";
    const evidenceUrl = `https://${evidenceHost}/${uniqueText("review")}`;
    const reviewNote = `Checked ${blueprintIdentifier} by hand`;
    await unknownRow.getByRole("button", { name: `Attest ${unknownKey}` }).click();
    const attestDialog = await readyFormDialog(page, `Attest ${unknownKey}`);
    await expect(attestDialog.getByText("Look at it.", { exact: true })).toBeVisible();
    await attestDialog.getByRole("radio", { name: "Passes — the entity meets the rule" }).check();
    await attestDialog.getByRole("textbox", { name: /^Note/ }).fill(reviewNote);
    await attestDialog.getByRole("textbox", { name: /^Evidence link/ }).fill(evidenceUrl);
    const [attested] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/entities/${inScopeId}/conformance/${unknownKey}/attestations` }),
      attestDialog.getByRole("button", { name: "Submit review", exact: true }).click(),
    ]);
    expect(attested.status()).toBe(201);
    await expect(attestDialog).toBeHidden();
    await expect(unknownRow.getByText("Compliant", { exact: true })).toBeVisible();
    await expect(unknownRow.getByText("Unknown", { exact: true })).toHaveCount(0);
    const evidenceLink = unknownRow.getByRole("link", { name: `Evidence (${evidenceHost}), opens in a new tab` });
    await expect(evidenceLink).toHaveAttribute("href", evidenceUrl);
    await expect(evidenceLink).toHaveAttribute("target", "_blank");
    await expect(evidenceLink).toHaveText(`Evidence (${evidenceHost})`);
    // Never an exact N: a run may cross UTC midnight.
    await expect(unknownRow.getByText(/Review due in \d+ days/)).toBeVisible();
    await expect(adoptingRow.getByRole("button", { name: /^Attest/ })).toHaveCount(0);

    // 5. The out-of-scope entity shows the empty state, not a table.
    await page.goto(`/entities/${outOfScopeId}/edit`);
    await expect(page.getByRole("heading", { name: "Rules", exact: true })).toBeVisible();
    await expect(page.getByText("No ADR rule applies to this entity.")).toBeVisible();
    await expect(page.getByRole("row").filter({ hasText: adoptingKey })).toHaveCount(0);

    // 6. The Conformance page lists both rules with one entity in scope each ...
    await page.goto("/ontology/conformance");
    await expect(page.getByRole("heading", { name: "ADR conformance", exact: true })).toBeVisible();
    const listAdopting = page.getByRole("row").filter({ hasText: adoptingKey });
    await expect(listAdopting).toBeVisible();
    await expect(listAdopting).toContainText(adoptingName);
    await expect(page.getByRole("row").filter({ hasText: unknownKey })).toBeVisible();

    // 7. ... and drills down into one: the summary and the in-scope entity's record.
    await listAdopting.getByRole("link", { name: adoptingKey, exact: true }).click();
    await expect(page).toHaveURL(new RegExp(`/ontology/conformance/${adoptingKey}$`));
    await expect(page.locator('[data-tile="In scope"]')).toContainText("1");
    await expect(page.locator('[data-tile="Adopting"]')).toContainText("1");
    const record = page.getByRole("row").filter({ hasText: inScopeIdentifier });
    await expect(record).toBeVisible();
    await expect(record.getByText("Adopting", { exact: true })).toBeVisible();
    await expect(page.getByRole("row").filter({ hasText: outOfScopeIdentifier })).toHaveCount(0);

    // 8. The attested MANUAL rule's drill-down: the Compliant tile reads 1 and the records table
    // has a Review column carrying the attestation.
    await page.goto(`/ontology/conformance/${unknownKey}`);
    await expect(page.locator('[data-tile="Compliant"]')).toContainText("1");
    await expect(page.getByRole("columnheader", { name: "Review", exact: true })).toBeVisible();
    const manualRecord = page.getByRole("row").filter({ hasText: inScopeIdentifier });
    await expect(manualRecord.getByText("Compliant", { exact: true })).toBeVisible();
    await expect(manualRecord.getByText(/Review due in \d+ days/)).toBeVisible();
  } finally {
    // Teardown: withdraw (soft delete) every rule that was pushed, THEN revoke the key that
    // pushes them, then the entities and the blueprint.
    for (const rule of pushed) {
      if (!apiKey) break;
      const withdrawn = await request.put(`${RULES_BASE}/${rule.key}`, {
        headers: { Authorization: `Bearer ${apiKey}` },
        data: { ...rule, revision: rule.revision + 1, status: "WITHDRAWN", deleted: true },
      });
      expect(withdrawn.status(), `withdrawing ${rule.key}`).toBe(200);
    }
    if (clientId !== undefined) {
      const revoked = await request.post(`/api/v1/integration-clients/${clientId}/revoke`, { headers: adminHeaders });
      expect([204, 409]).toContain(revoked.status());
    }
    for (const id of [inScopeId, outOfScopeId]) {
      if (id === undefined) continue;
      const removed = await request.delete(`/api/v1/entities/${id}`, { headers: adminHeaders });
      expect([204, 404]).toContain(removed.status());
    }
    if (blueprintId !== undefined) {
      const removed = await request.delete(`/api/v1/blueprints/${blueprintId}`, { headers: adminHeaders });
      expect([204, 404]).toContain(removed.status());
    }
  }
});

test("hostile rule instructions render safely in the Attest dialog", async ({ page, request }) => {
  await login(page);
  const adminToken = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(adminToken !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const adminHeaders = { Authorization: `Bearer ${adminToken}` };

  const status = await request.get("/api/v1/conformance/status", { headers: adminHeaders });
  const enabled = status.ok() && ((await status.json()) as { enabled: boolean }).enabled;
  if (process.env.CI) expect(enabled, "CI must run the stack with CONFORMANCE_ENABLED=true").toBe(true);
  test.skip(!enabled, "ADR conformance is not enabled on this stack (CONFORMANCE_ENABLED) — nothing is observable");

  const blueprintIdentifier = uniqueText("e2e-conf-md");
  const entityIdentifier = `${blueprintIdentifier}-in`;
  const scopeQuery = `MATCH (s:\`${blueprintIdentifier}\`) RETURN s`;
  const deepKey = uniqueAdrKey();
  const linksKey = uniqueAdrKey();
  // Two rules, because a document deeper than the renderer's cap is shown as plain text WHOLE: the first pushes the
  // nesting bomb (1200 levels of block quote crash React's commit when rendered as Markdown), the second the link tricks.
  const deepInstructions = `Rotate the <service-name>-tls secret.\n\n${">".repeat(1200)}a`;
  // Raw bidirectional controls are refused on the push since 2.45.0 (T-CR-11), so the tricks arrive as Markdown character
  // references, which the parser decodes and the renderer strips: none of the controls may reach the page.
  const RLO = "&#x202E;";
  const RLM = "&rlm;";
  const linksInstructions = [
    "Rotate the <service-name>-tls secret.",
    `[Open the ADR${RLO}](https://moc.elpmaxe.ibarummah.evil.example/adr/7)&#8236;`,
    "[Open the ADR <https://hammurabi.example/adr/7>](https://evil.example/login)",
    "[Line one  \nline two<br>three](https://third.example/x)",
    // A right-to-left mark around two links makes the paragraph right-to-left: each host hint must still follow its OWN label.
    `${RLM}[Docs](https://hammurabi.example/docs) [Open the review form](https://evil.example/review)${RLM}`,
  ].join("\n\n");
  const rule = (key: string, adrId: number, instructions: string): RuleDocument => ({
    key,
    adrId,
    revision: 1,
    name: `Hostile text ${key}`,
    status: "ACTIVE",
    url: `https://hammurabi.example.com/adrs/${adrId}`,
    supersededBy: null,
    scope: { query: scopeQuery },
    enforcement: { mode: "MANUAL", automated: null, manual: { cadenceDays: 90, instructions }, complyBy: null },
    overrides: [],
  });
  const rules = [rule(deepKey, 900_005, deepInstructions), rule(linksKey, 900_006, linksInstructions)];

  let blueprintId: number | undefined;
  let entityId: number | undefined;
  let clientId: number | undefined;
  let apiKey: string | undefined;
  const pushed: RuleDocument[] = [];

  try {
    const blueprint = await request.post("/api/v1/blueprints", {
      headers: adminHeaders,
      data: { identifier: blueprintIdentifier, title: "E2E Conformance Markdown", schema: { properties: {}, required: [] } },
    });
    expect(blueprint.status()).toBe(201);
    blueprintId = ((await blueprint.json()) as { id: number }).id;
    const created = await request.post("/api/v1/entities", {
      headers: adminHeaders,
      data: { blueprint: blueprintIdentifier, identifier: entityIdentifier, title: "Entity", properties: {}, relations: {} },
    });
    expect(created.status()).toBe(201);
    entityId = ((await created.json()) as { id: number }).id;

    const client = await request.post("/api/v1/integration-clients", {
      headers: adminHeaders,
      data: { name: uniqueText("e2e-conf-md"), scope: "rules" },
    });
    expect(client.status()).toBe(201);
    const createdClient = (await client.json()) as { client: { id: number }; apiKey: string };
    clientId = createdClient.client.id;
    apiKey = createdClient.apiKey;
    const keyHeaders = { Authorization: `Bearer ${apiKey}` };

    for (const document of rules) {
      await pushRule(request, apiKey, document);
      pushed.push(document);
    }
    for (const { key } of rules) {
      await expect
        .poll(
          async () => {
            const read = await request.get(`${RULES_BASE}/${key}`, { headers: keyHeaders });
            if (read.status() !== 200) return `HTTP ${read.status()}`;
            return ((await read.json()) as { lastReconciledAt: number | null }).lastReconciledAt === null ? "pending" : "reconciled";
          },
          { message: `${key} must be reconciled`, timeout: RECONCILE_TIMEOUT_MS, intervals: [POLL_INTERVAL_MS] },
        )
        .toBe("reconciled");
    }

    await page.goto(`/entities/${entityId}/edit`);
    await expect(page.getByRole("heading", { name: "Rules", exact: true })).toBeVisible();

    // 1. The nesting bomb: the dialog opens, typing works, the text is shown plain and Cancel closes it (no crash).
    await page.getByRole("row").filter({ hasText: deepKey }).getByRole("button", { name: `Attest ${deepKey}` }).click();
    const deepDialog = await readyFormDialog(page, `Attest ${deepKey}`);
    const deepRegion = deepDialog.getByRole("region", { name: "Review instructions" });
    await expect(deepRegion).toContainText("Rotate the <service-name>-tls secret.");
    await expect(deepRegion).toContainText(">>>>>>>>>>");
    await expect(deepRegion.locator("blockquote")).toHaveCount(0);
    const deepNote = deepDialog.getByRole("textbox", { name: /^Note/ });
    await deepNote.fill("still responsive");
    await expect(deepNote).toHaveValue("still responsive");
    await deepDialog.getByRole("button", { name: "Cancel", exact: true }).click();
    await expect(deepDialog).toBeHidden();

    // 2. The link tricks: exactly one anchor per link, none nested, and every hint is the REAL host, isolated left-to-right.
    await page.getByRole("row").filter({ hasText: linksKey }).getByRole("button", { name: `Attest ${linksKey}` }).click();
    const linksDialog = await readyFormDialog(page, `Attest ${linksKey}`);
    const linksRegion = linksDialog.getByRole("region", { name: "Review instructions" });
    await expect(linksRegion).toContainText("Rotate the <service-name>-tls secret.");
    expect(await linksRegion.innerText(), "no decoded bidirectional control reaches the page").not.toMatch(
      /[\u061c\u200e\u200f\u2028\u2029\u202a-\u202e\u2066-\u2069]/,
    );
    const anchors = linksRegion.locator("a");
    await expect(anchors).toHaveCount(5);
    await expect(linksRegion.locator("a a")).toHaveCount(0);
    await expect(linksRegion.locator("br")).toHaveCount(0);
    const hints = linksRegion.locator("a bdi[dir='ltr']");
    await expect(hints).toHaveText(["(moc.elpmaxe.ibarummah.evil.example)", "(evil.example)", "(third.example)", "(hammurabi.example)", "(evil.example)"]);
    await expect(hints.first()).toHaveCSS("unicode-bidi", "isolate");
    await expect(anchors.nth(1)).toHaveAttribute("href", "https://evil.example/login");
    for (const index of [0, 1, 2, 3, 4]) {
      await expect(anchors.nth(index)).toHaveAttribute("dir", "ltr");
      await expect(anchors.nth(index)).toHaveAttribute("target", "_blank");
      await expect(anchors.nth(index)).toHaveAttribute("rel", /noopener/);
      await expect(anchors.nth(index)).toHaveAccessibleName(/, opens in a new tab$/);
    }
    // The right-to-left line: on screen each hint sits on its own label's line, directly to the right of that label.
    for (const index of [3, 4]) {
      const label = await anchors.nth(index).locator("bdi").first().boundingBox();
      const hint = await anchors.nth(index).locator("bdi[dir='ltr']").boundingBox();
      if (label === null || hint === null) throw new Error(`link ${index} has no painted label or hint`);
      expect(hint.x, `link ${index}: the hint starts after its label`).toBeGreaterThanOrEqual(label.x + label.width - 1);
      expect(hint.x - (label.x + label.width), `link ${index}: the hint is next to its label`).toBeLessThan(24);
      expect(Math.abs(hint.y + hint.height / 2 - (label.y + label.height / 2)), `link ${index}: the hint is on the label's line`).toBeLessThan(8);
    }
    const linksNote = linksDialog.getByRole("textbox", { name: /^Note/ });
    await linksNote.fill("typing works");
    await expect(linksNote).toHaveValue("typing works");
    await linksDialog.getByRole("button", { name: "Cancel", exact: true }).click();
    await expect(linksDialog).toBeHidden();
  } finally {
    for (const document of pushed) {
      if (!apiKey) break;
      const withdrawn = await request.put(`${RULES_BASE}/${document.key}`, {
        headers: { Authorization: `Bearer ${apiKey}` },
        data: { ...document, revision: document.revision + 1, status: "WITHDRAWN", deleted: true },
      });
      expect(withdrawn.status(), `withdrawing ${document.key}`).toBe(200);
    }
    if (clientId !== undefined) {
      const revoked = await request.post(`/api/v1/integration-clients/${clientId}/revoke`, { headers: adminHeaders });
      expect([204, 409]).toContain(revoked.status());
    }
    if (entityId !== undefined) {
      const removed = await request.delete(`/api/v1/entities/${entityId}`, { headers: adminHeaders });
      expect([204, 404]).toContain(removed.status());
    }
    if (blueprintId !== undefined) {
      const removed = await request.delete(`/api/v1/blueprints/${blueprintId}`, { headers: adminHeaders });
      expect([204, 404]).toContain(removed.status());
    }
  }
});

test("an administrator resets a rule stuck on a high revision, cancels the reset, and after a new reset the next push applies", async ({ page, request }) => {
  await login(page);
  const adminToken = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(adminToken !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const adminHeaders = { Authorization: `Bearer ${adminToken}` };

  const status = await request.get("/api/v1/conformance/status", { headers: adminHeaders });
  const enabled = status.ok() && ((await status.json()) as { enabled: boolean }).enabled;
  if (process.env.CI) expect(enabled, "CI must run the stack with CONFORMANCE_ENABLED=true").toBe(true);
  test.skip(!enabled, "ADR conformance is not enabled on this stack (CONFORMANCE_ENABLED) — nothing is observable");

  const blueprintIdentifier = uniqueText("e2e-conf-reset");
  const key = uniqueAdrKey();
  const rule = (revision: number, name: string): RuleDocument => ({
    key,
    adrId: 900_007,
    revision,
    name,
    status: "ACTIVE",
    url: "https://hammurabi.example.com/adrs/900007",
    supersededBy: null,
    scope: { query: `MATCH (s:\`${blueprintIdentifier}\`) RETURN s` },
    enforcement: { mode: "MANUAL", automated: null, manual: { cadenceDays: 90, instructions: "Look at it." }, complyBy: null },
    overrides: [],
  });

  let blueprintId: number | undefined;
  let clientId: number | undefined;
  let apiKey: string | undefined;
  let lastRevision = 0;

  /** A raw push: the answer's `applied` and the revision Toadie holds afterwards. */
  const push = async (document: RuleDocument) => {
    const response = await request.put(`${RULES_BASE}/${key}`, { headers: { Authorization: `Bearer ${apiKey}` }, data: document });
    expect(response.status(), `pushing ${key} at revision ${document.revision}`).toBe(200);
    return (await response.json()) as { applied: boolean; revision: number };
  };
  const storedRule = async () => {
    const read = await request.get(`${RULES_BASE}/${key}`, { headers: { Authorization: `Bearer ${apiKey}` } });
    expect(read.status()).toBe(200);
    return (await read.json()) as { revision: number; name: string };
  };

  try {
    const blueprint = await request.post("/api/v1/blueprints", {
      headers: adminHeaders,
      data: { identifier: blueprintIdentifier, title: "E2E Conformance reset", schema: { properties: {}, required: [] } },
    });
    expect(blueprint.status()).toBe(201);
    blueprintId = ((await blueprint.json()) as { id: number }).id;
    const client = await request.post("/api/v1/integration-clients", {
      headers: adminHeaders,
      data: { name: uniqueText("e2e-conf-reset"), scope: "rules" },
    });
    expect(client.status()).toBe(201);
    const created = (await client.json()) as { client: { id: number }; apiKey: string };
    clientId = created.client.id;
    apiKey = created.apiKey;

    // The rule is stuck: pushed once at revision 100, every lower revision after it is ignored.
    expect(await push(rule(100, "Stuck rule"))).toMatchObject({ applied: true, revision: 100 });
    lastRevision = 100;
    expect(await push(rule(5, "Ignored"))).toMatchObject({ applied: false, revision: 100 });

    // The admin resets only the rule floor from the rule's page (the default choice is both floors).
    await page.goto(`/ontology/conformance/${key}`);
    await expect(page.getByRole("heading", { level: 2, name: key })).toBeVisible();
    await expect(page.getByText("Revision reset — waiting for the next push")).toHaveCount(0);
    await expect(page.getByRole("button", { name: "Cancel reset", exact: true })).toHaveCount(0);
    await page.getByRole("button", { name: "Reset revision", exact: true }).click();
    const dialog = await readyDialog(page, `Reset the revision of ${key}`);
    await expect(dialog).toContainText("stored at revision 100");
    await expect(dialog.getByRole("radio", { name: "Rule and waivers" })).toBeChecked();
    await dialog.getByRole("radio", { name: "Rule only" }).check();
    const reset = waitForApi(page, { method: "POST", path: `/api/v1/conformance/rules/${key}/revision-reset` });
    await dialog.getByRole("button", { name: "Reset revision", exact: true }).click();
    const resetResponse = await reset;
    expect(resetResponse.status()).toBe(200);
    expect(resetResponse.request().postDataJSON()).toEqual({ floor: "RULE" });
    await expect(dialog).toBeHidden();
    await expect(page.getByText("Revision reset — waiting for the next push")).toBeVisible();
    // The stored rule is untouched until a push applies.
    expect(await storedRule()).toMatchObject({ revision: 100, name: "Stuck rule" });

    // Cancelling the waiting reset puts the floor back: a lower push is refused again.
    await page.getByRole("button", { name: "Cancel reset", exact: true }).click();
    const cancelDialog = await readyDialog(page, `Cancel the reset of ${key}`);
    const cancelled = waitForApi(page, { method: "DELETE", path: `/api/v1/conformance/rules/${key}/revision-reset` });
    await cancelDialog.getByRole("button", { name: "Cancel reset", exact: true }).click();
    expect((await cancelled).status()).toBe(204);
    await expect(cancelDialog).toBeHidden();
    await expect(page.getByText("Revision reset — waiting for the next push")).toHaveCount(0);
    await expect(page.getByRole("button", { name: "Cancel reset", exact: true })).toHaveCount(0);
    expect(await push(rule(5, "Refused after the cancel"))).toMatchObject({ applied: false, revision: 100 });
    const stateRead = waitForApi(page, { method: "GET", path: `/api/v1/conformance/rules/${key}/revision-reset` });
    await page.reload();
    expect((await stateRead).status()).toBe(200);
    await expect(page.getByRole("button", { name: "Reset revision", exact: true })).toBeVisible();
    await expect(page.getByText("Revision reset — waiting for the next push")).toHaveCount(0);

    // Resetting again (both floors, the default) lets the next push apply.
    await page.getByRole("button", { name: "Reset revision", exact: true }).click();
    const again = await readyDialog(page, `Reset the revision of ${key}`);
    const resetAgain = waitForApi(page, { method: "POST", path: `/api/v1/conformance/rules/${key}/revision-reset` });
    await again.getByRole("button", { name: "Reset revision", exact: true }).click();
    const againResponse = await resetAgain;
    expect(againResponse.status()).toBe(200);
    expect(againResponse.request().postDataJSON()).toEqual({ floor: "BOTH" });
    await expect(again).toBeHidden();
    await expect(page.getByText("Revision reset — waiting for the next push")).toBeVisible();

    // The next push applies whatever its revision, and the floor is back at that revision.
    expect(await push(rule(5, "After the reset"))).toMatchObject({ applied: true, revision: 5 });
    lastRevision = 5;
    expect(await storedRule()).toMatchObject({ revision: 5, name: "After the reset" });
    expect(await push(rule(4, "Below the new floor"))).toMatchObject({ applied: false, revision: 5 });

    await page.reload();
    await expect(page.getByText("After the reset")).toBeVisible();
    await expect(page.getByText("Revision reset — waiting for the next push")).toHaveCount(0);
  } finally {
    if (apiKey) {
      const withdrawn = await request.put(`${RULES_BASE}/${key}`, {
        headers: { Authorization: `Bearer ${apiKey}` },
        data: { ...rule(lastRevision + 1, "Withdrawn"), status: "WITHDRAWN", deleted: true },
      });
      expect(withdrawn.status(), `withdrawing ${key}`).toBe(200);
    }
    if (clientId !== undefined) {
      const revoked = await request.post(`/api/v1/integration-clients/${clientId}/revoke`, { headers: adminHeaders });
      expect([204, 409]).toContain(revoked.status());
    }
    if (blueprintId !== undefined) {
      const removed = await request.delete(`/api/v1/blueprints/${blueprintId}`, { headers: adminHeaders });
      expect([204, 404]).toContain(removed.status());
    }
  }
});

test("earlier reviews survive leaving and re-entering a rule's scope", async ({ page, request }) => {
  test.slow();
  await login(page);
  const adminToken = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(adminToken !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const adminHeaders = { Authorization: `Bearer ${adminToken}` };

  const status = await request.get("/api/v1/conformance/status", { headers: adminHeaders });
  const enabled = status.ok() && ((await status.json()) as { enabled: boolean }).enabled;
  if (process.env.CI) expect(enabled, "CI must run the stack with CONFORMANCE_ENABLED=true").toBe(true);
  test.skip(!enabled, "ADR conformance is not enabled on this stack (CONFORMANCE_ENABLED) — nothing is observable");

  const blueprintIdentifier = uniqueText("e2e-conf-hist");
  const entityIdentifier = `${blueprintIdentifier}-in`;
  const key = uniqueAdrKey();
  const rule: RuleDocument = {
    key,
    adrId: 900_008,
    revision: 1,
    name: `History rule ${blueprintIdentifier}`,
    status: "ACTIVE",
    url: "https://hammurabi.example.com/adrs/900008",
    supersededBy: null,
    scope: { query: `MATCH (s:\`${blueprintIdentifier}\`) WHERE s.zone = 'in' RETURN s` },
    enforcement: { mode: "MANUAL", automated: null, manual: { cadenceDays: 90, instructions: "Look at it." }, complyBy: null },
    overrides: [],
  };
  const firstNote = `First membership ${blueprintIdentifier}`;
  const secondNote = `Second membership ${blueprintIdentifier}`;

  let blueprintId: number | undefined;
  let entityId: number | undefined;
  let clientId: number | undefined;
  let apiKey: string | undefined;
  let pushed = false;

  /** The entity's rule rows (the editor's own read): bounded polls on it observe the reconciler's wake after an entity write. */
  const rowsInScope = async () => {
    const read = await request.get(`/api/v1/entities/${entityId}/conformance`, { headers: adminHeaders });
    expect(read.status()).toBe(200);
    return ((await read.json()) as { total: number }).total;
  };
  const putZone = async (zone: string) => {
    const edit = await request.put(`/api/v1/entities/${entityId}`, {
      headers: adminHeaders,
      data: { blueprint: blueprintIdentifier, identifier: entityIdentifier, title: `Entity ${entityIdentifier}`, properties: { zone }, relations: {} },
    });
    expect(edit.status()).toBe(204);
  };

  try {
    const blueprint = await request.post("/api/v1/blueprints", {
      headers: adminHeaders,
      data: {
        identifier: blueprintIdentifier,
        title: "E2E Conformance history",
        schema: { properties: { zone: { type: "string", title: "Zone" } }, required: [] },
      },
    });
    expect(blueprint.status()).toBe(201);
    blueprintId = ((await blueprint.json()) as { id: number }).id;
    const created = await request.post("/api/v1/entities", {
      headers: adminHeaders,
      data: { blueprint: blueprintIdentifier, identifier: entityIdentifier, title: `Entity ${entityIdentifier}`, properties: { zone: "in" }, relations: {} },
    });
    expect(created.status()).toBe(201);
    entityId = ((await created.json()) as { id: number }).id;
    const client = await request.post("/api/v1/integration-clients", {
      headers: adminHeaders,
      data: { name: uniqueText("e2e-conf-hist"), scope: "rules" },
    });
    expect(client.status()).toBe(201);
    const minted = (await client.json()) as { client: { id: number }; apiKey: string };
    clientId = minted.client.id;
    apiKey = minted.apiKey;

    await pushRule(request, apiKey, rule);
    pushed = true;
    await expect
      .poll(rowsInScope, { message: `${key} must put the entity in scope`, timeout: RECONCILE_TIMEOUT_MS, intervals: [POLL_INTERVAL_MS] })
      .toBe(1);

    // 1. The first review, through the API (the dialog's own flow is the first test's subject).
    const first = await request.post(`/api/v1/entities/${entityId}/conformance/${key}/attestations`, {
      headers: adminHeaders,
      data: { verdict: "PASS", note: firstNote },
    });
    expect(first.status()).toBe(201);

    // 2. The entity leaves the rule's scope and comes back: an entity write wakes the reconciler, so both moves are observable by a bounded poll.
    await putZone("out");
    await expect
      .poll(rowsInScope, { message: "the entity must leave the scope", timeout: RECONCILE_TIMEOUT_MS, intervals: [POLL_INTERVAL_MS] })
      .toBe(0);
    await putZone("in");
    await expect
      .poll(rowsInScope, { message: "the entity must re-enter the scope", timeout: RECONCILE_TIMEOUT_MS, intervals: [POLL_INTERVAL_MS] })
      .toBe(1);

    // 3. The Attest dialog still lists the first review, labelled as an earlier membership's.
    await page.goto(`/entities/${entityId}/edit`);
    const row = page.getByRole("row").filter({ hasText: key });
    await row.getByRole("button", { name: `Attest ${key}` }).click();
    const dialog = await readyFormDialog(page, `Attest ${key}`);
    const earlier = dialog.getByRole("list", { name: "Earlier reviews" });
    await expect(earlier.getByRole("listitem")).toHaveCount(1);
    await expect(earlier).toContainText(firstNote);
    await expect(earlier).toContainText("From an earlier membership, closed");

    // 4. A new review through the dialog; reopened, the list holds both, newest first, only the old one labelled.
    await dialog.getByRole("radio", { name: "Passes — the entity meets the rule" }).check();
    await dialog.getByRole("textbox", { name: /^Note/ }).fill(secondNote);
    const [attested] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/entities/${entityId}/conformance/${key}/attestations` }),
      dialog.getByRole("button", { name: "Submit review", exact: true }).click(),
    ]);
    expect(attested.status()).toBe(201);
    await expect(dialog).toBeHidden();
    await row.getByRole("button", { name: `Attest ${key}` }).click();
    const reopened = await readyFormDialog(page, `Attest ${key}`);
    const both = reopened.getByRole("list", { name: "Earlier reviews" }).getByRole("listitem");
    await expect(both).toHaveCount(2);
    await expect(both.nth(0)).toContainText(secondNote);
    await expect(both.nth(0)).not.toContainText("earlier membership");
    await expect(both.nth(1)).toContainText(firstNote);
    await expect(both.nth(1)).toContainText("From an earlier membership, closed");
  } finally {
    if (pushed && apiKey) {
      const withdrawn = await request.put(`${RULES_BASE}/${key}`, {
        headers: { Authorization: `Bearer ${apiKey}` },
        data: { ...rule, revision: rule.revision + 1, status: "WITHDRAWN", deleted: true },
      });
      expect(withdrawn.status(), `withdrawing ${key}`).toBe(200);
    }
    if (clientId !== undefined) {
      const revoked = await request.post(`/api/v1/integration-clients/${clientId}/revoke`, { headers: adminHeaders });
      expect([204, 409]).toContain(revoked.status());
    }
    if (entityId !== undefined) {
      const removed = await request.delete(`/api/v1/entities/${entityId}`, { headers: adminHeaders });
      expect([204, 404]).toContain(removed.status());
    }
    if (blueprintId !== undefined) {
      const removed = await request.delete(`/api/v1/blueprints/${blueprintId}`, { headers: adminHeaders });
      expect([204, 404]).toContain(removed.status());
    }
  }
});
