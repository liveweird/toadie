import type { APIRequestContext } from "@playwright/test";
import { expect, login, readyFormDialog, test, uniqueText, waitForApi } from "./helpers";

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
