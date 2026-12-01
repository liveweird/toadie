import type { APIRequestContext } from "@playwright/test";
import { expect, login, readyFormDialog, test, uniqueText, waitForApi } from "./helpers";

// ADR conformance, phase 4 "Waivers & reach" (2.42.0): Hammurabi mirrors the waivers it approved through
// `PUT /integration/conformance/v1/rules/{key}/waivers` (a `rules`-scope key), and an entity with one in force reads EXEMPT;
// a per-entity OVERRIDE of the rule's enforcement is honoured (one entity reviewed by hand under an AUTOMATED rule); the rule
// page links into the Entity graph with `$rules` / `$violations` queries. The stack must run with CONFORMANCE_ENABLED=true
// (and INTEGRATION_ENABLED=true). Same gate as conformance.spec.ts: skips locally without the flag, FAILS under CI. The
// strings below are the EN `conformance.*` values.
const RULES_BASE = "/integration/conformance/v1/rules";
const PREVIEW_PATH = "/integration/conformance/v1/scope/preview";
const RECONCILE_TIMEOUT_MS = 90_000;
// The per-key allowance is 120 requests a minute; a poll every 2 s stays far below it.
const POLL_INTERVAL_MS = 2_000;
const DAY_MS = 24 * 3600 * 1000;
const WAIVER_URL = "https://hammurabi.example.com/adrs/900004/waivers/5";
const WAIVER_HOST = "hammurabi.example.com";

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
    mode: "AUTOMATED";
    automated: { checkId: string; freshnessDays: number };
    manual: null;
    complyBy: null;
  };
  overrides: {
    entity: { blueprint: string; identifier: string };
    mode: "MANUAL";
    manual: { cadenceDays: number; instructions: string };
  }[];
  deleted?: boolean;
};

type WaiverEntry = {
  waiverId: number;
  entity: { blueprint: string; identifier: string };
  until: string;
  reason: string;
  approvedBy: string;
  url: string;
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

async function pushWaivers(
  request: APIRequestContext,
  apiKey: string,
  key: string,
  revision: number,
  waivers: WaiverEntry[],
): Promise<{ status: number; body: { key: string; revision: number; applied: boolean } }> {
  const response = await request.put(`${RULES_BASE}/${key}/waivers`, {
    headers: { Authorization: `Bearer ${apiKey}` },
    data: { revision, waivers },
  });
  return { status: response.status(), body: (await response.json()) as { key: string; revision: number; applied: boolean } };
}

test("a pushed waiver turns an entity Exempt, an override is honoured, and the rule page opens its entities in the Entity graph", async ({
  page,
  request,
}) => {
  test.slow();
  await login(page);
  const adminToken = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(adminToken !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const adminHeaders = { Authorization: `Bearer ${adminToken}` };

  const status = await request.get("/api/v1/conformance/status", { headers: adminHeaders });
  const enabled = status.ok() && ((await status.json()) as { enabled: boolean }).enabled;
  if (process.env.CI) expect(enabled, "CI must run the stack with CONFORMANCE_ENABLED=true").toBe(true);
  test.skip(!enabled, "ADR conformance is not enabled on this stack (CONFORMANCE_ENABLED) — nothing is observable");

  const blueprintIdentifier = uniqueText("e2e-waiv");
  const wavedIdentifier = `${blueprintIdentifier}-a`;
  const overriddenIdentifier = `${blueprintIdentifier}-b`;
  const scopeQuery = `MATCH (s:\`${blueprintIdentifier}\`) WHERE s.zone = 'in' RETURN s`;
  const ruleKey = uniqueAdrKey();
  const ruleName = `Waiver rule ${blueprintIdentifier}`;
  const overrideInstructions = `Check ${blueprintIdentifier}-b by hand: the runner cannot load it.`;
  const rule: RuleDocument = {
    key: ruleKey,
    adrId: 900_004,
    revision: 1,
    name: ruleName,
    status: "ACTIVE",
    url: "https://hammurabi.example.com/adrs/900004",
    supersededBy: null,
    scope: { query: scopeQuery },
    enforcement: {
      mode: "AUTOMATED",
      automated: { checkId: `chk-${blueprintIdentifier}`, freshnessDays: 7 },
      manual: null,
      complyBy: null,
    },
    overrides: [
      {
        entity: { blueprint: blueprintIdentifier, identifier: overriddenIdentifier },
        mode: "MANUAL",
        manual: { cadenceDays: 30, instructions: overrideInstructions },
      },
    ],
  };
  const until = new Date(Date.now() + 30 * DAY_MS).toISOString().slice(0, 10);
  const reason = `Replaced by billing-v2 (${blueprintIdentifier})`;
  const approver = "Ada Lovelace";
  const waiver: WaiverEntry = {
    waiverId: 5,
    entity: { blueprint: blueprintIdentifier, identifier: wavedIdentifier },
    until,
    reason,
    approvedBy: approver,
    url: WAIVER_URL,
  };

  let blueprintId: number | undefined;
  let wavedId: number | undefined;
  let overriddenId: number | undefined;
  let clientId: number | undefined;
  let apiKey: string | undefined;
  let rulePushed = false;
  // The highest waiver-set revision sent; the teardown's closing `[]` goes one above it.
  let waiversRevision = 0;

  try {
    // Setup through the API: this spec's subject is the waiver journey, not curation.
    const blueprint = await request.post("/api/v1/blueprints", {
      headers: adminHeaders,
      data: {
        identifier: blueprintIdentifier,
        title: "E2E Conformance waivers",
        schema: { properties: { zone: { type: "string", title: "Zone" } }, required: [] },
      },
    });
    expect(blueprint.status()).toBe(201);
    blueprintId = ((await blueprint.json()) as { id: number }).id;

    for (const identifier of [wavedIdentifier, overriddenIdentifier]) {
      const created = await request.post("/api/v1/entities", {
        headers: adminHeaders,
        data: { blueprint: blueprintIdentifier, identifier, title: `Entity ${identifier}`, properties: { zone: "in" }, relations: {} },
      });
      expect(created.status()).toBe(201);
      const id = ((await created.json()) as { id: number }).id;
      if (identifier === wavedIdentifier) wavedId = id;
      else overriddenId = id;
    }

    const client = await request.post("/api/v1/integration-clients", {
      headers: adminHeaders,
      data: { name: uniqueText("e2e-conf-waivers"), scope: "rules" },
    });
    expect(client.status()).toBe(201);
    const createdClient = (await client.json()) as { client: { id: number; scope: string }; apiKey: string };
    clientId = createdClient.client.id;
    apiKey = createdClient.apiKey;
    expect(createdClient.client.scope).toBe("rules");
    const keyHeaders = { Authorization: `Bearer ${apiKey}` };

    // 1. Hammurabi pushes the AUTOMATED rule with one override (B is reviewed by hand); wait (bounded) for the reconciler.
    // Flag before the push: a PUT that lands but whose answer fails the helper's checks must still be withdrawn.
    rulePushed = true;
    await pushRule(request, apiKey, rule);
    await expect
      .poll(
        async () => {
          const read = await request.get(`${RULES_BASE}/${ruleKey}`, { headers: keyHeaders });
          if (read.status() !== 200) return `HTTP ${read.status()}`;
          return ((await read.json()) as { lastReconciledAt: number | null }).lastReconciledAt === null ? "pending" : "reconciled";
        },
        { message: `${ruleKey} must be reconciled`, timeout: RECONCILE_TIMEOUT_MS, intervals: [POLL_INTERVAL_MS] },
      )
      .toBe("reconciled");

    // 2. A reads Automated with a re-check request; B reads Manual review with Attest, and its dialog shows the OVERRIDE's
    // instructions. The admin attests B as failing: the row reads Non-compliant.
    await page.goto(`/entities/${wavedId}/edit`);
    await expect(page.getByRole("heading", { name: "Rules", exact: true })).toBeVisible();
    const wavedRow = page.getByRole("row").filter({ hasText: ruleKey });
    await expect(wavedRow).toContainText(ruleName);
    await expect(wavedRow.getByText("Automated", { exact: true })).toBeVisible();
    await expect(wavedRow.getByText("Unknown", { exact: true })).toBeVisible();
    await expect(wavedRow.getByRole("button", { name: `Request re-check ${ruleKey}` })).toBeVisible();
    await expect(wavedRow.getByRole("button", { name: /^Attest/ })).toHaveCount(0);

    await page.goto(`/entities/${overriddenId}/edit`);
    await expect(page.getByRole("heading", { name: "Rules", exact: true })).toBeVisible();
    const overriddenRow = page.getByRole("row").filter({ hasText: ruleKey });
    await expect(overriddenRow.getByText("Manual review", { exact: true })).toBeVisible();
    await expect(overriddenRow.getByText("Unknown", { exact: true })).toBeVisible();
    await expect(overriddenRow.getByRole("button", { name: `Request re-check ${ruleKey}` })).toHaveCount(0);
    await overriddenRow.getByRole("button", { name: `Attest ${ruleKey}` }).click();
    const attestDialog = await readyFormDialog(page, `Attest ${ruleKey}`);
    await expect(attestDialog.getByText(overrideInstructions, { exact: true })).toBeVisible();
    await attestDialog.getByRole("radio", { name: "Fails — the entity does not meet the rule" }).check();
    await attestDialog.getByRole("textbox", { name: /^Note/ }).fill(`Checked ${blueprintIdentifier}-b by hand`);
    const [attested] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/entities/${overriddenId}/conformance/${ruleKey}/attestations` }),
      attestDialog.getByRole("button", { name: "Submit review", exact: true }).click(),
    ]);
    expect(attested.status()).toBe(201);
    await expect(attestDialog).toBeHidden();
    await expect(overriddenRow.getByText("Non-compliant", { exact: true })).toBeVisible();

    // 3. Hammurabi pushes the waiver for A: applied; the same revision again changes nothing and answers the held revision.
    waiversRevision = 1;
    const first = await pushWaivers(request, apiKey, ruleKey, waiversRevision, [waiver]);
    expect(first.status, "pushing the waiver set").toBe(200);
    expect(first.body).toEqual({ key: ruleKey, revision: 1, applied: true });
    const repeated = await pushWaivers(request, apiKey, ruleKey, waiversRevision, [waiver]);
    expect(repeated.status, "pushing the same waiver revision again").toBe(200);
    expect(repeated.body).toEqual({ key: ruleKey, revision: 1, applied: false });

    // 4. A reads Exempt with its waiver (the status is derived at read time: no reconcile is waited for) ...
    await page.goto(`/entities/${wavedId}/edit`);
    await expect(page.getByRole("heading", { name: "Rules", exact: true })).toBeVisible();
    await expect(wavedRow.getByText("Exempt", { exact: true })).toBeVisible();
    await expect(wavedRow.getByText("Unknown", { exact: true })).toHaveCount(0);
    await expect(wavedRow.getByText(/^Waived until /)).toBeVisible();
    // Never an exact N: a run may cross UTC midnight.
    await expect(wavedRow.getByText(/^\d+ days? left$/)).toBeVisible();
    await expect(wavedRow.getByText(reason, { exact: true })).toBeVisible();
    await expect(wavedRow).toContainText(`Approved by ${approver}`);
    const waiverLink = wavedRow.getByRole("link", { name: `Open waiver (${WAIVER_HOST}), opens in a new tab` });
    await expect(waiverLink).toHaveAttribute("href", WAIVER_URL);
    await expect(waiverLink).toHaveAttribute("target", "_blank");
    await expect(waiverLink).toHaveText(`Open waiver (${WAIVER_HOST})`);

    // ... and the rule page counts it: the Exempt tile reads 1 and the Exempt filter lists A, not B.
    await page.goto(`/ontology/conformance/${ruleKey}`);
    await expect(page.locator('[data-tile="In scope"]')).toContainText("2");
    await expect(page.locator('[data-tile="Exempt"]')).toContainText("1");
    await expect(page.locator('[data-tile="Non-compliant"]')).toContainText("1");
    await expect(page.getByRole("columnheader", { name: "Mode", exact: true })).toBeVisible();
    const overriddenRecord = page.getByRole("row").filter({ hasText: overriddenIdentifier });
    await expect(overriddenRecord.getByText("Manual review", { exact: true })).toBeVisible();
    const wavedRecord = page.getByRole("row").filter({ hasText: wavedIdentifier });
    await expect(wavedRecord.getByText("Automated", { exact: true })).toBeVisible();
    await page.getByRole("combobox", { name: "Status", exact: true }).click();
    await page.getByRole("option", { name: "Exempt", exact: true }).click();
    await expect(wavedRecord).toBeVisible();
    await expect(wavedRecord.getByText("Exempt", { exact: true })).toBeVisible();
    await expect(wavedRecord).toContainText(reason);
    await expect(overriddenRecord).toHaveCount(0);

    // 5. The rule page's links run `$rules` / `$violations` queries in the Entity graph: both entities are in scope (the
    // waived one included), only B violates the rule (an Exempt record never does). The queries name this rule's key, so
    // only this run's entities can match.
    await page.getByRole("link", { name: `In scope of ${ruleKey}, shown in the Entity graph` }).click();
    await expect(page).toHaveURL(/\/entity-graph$/);
    await expect(page.getByRole("heading", { name: "Entity graph" })).toBeVisible();
    await expect(page.locator(".react-flow__node")).toHaveCount(2);
    await expect(page.locator(".react-flow__node", { hasText: wavedIdentifier })).toBeVisible();
    await expect(page.locator(".react-flow__node", { hasText: overriddenIdentifier })).toBeVisible();

    await page.goto(`/ontology/conformance/${ruleKey}`);
    await page.getByRole("link", { name: `Violations of ${ruleKey}, shown in the Entity graph` }).click();
    await expect(page).toHaveURL(/\/entity-graph$/);
    await expect(page.getByRole("heading", { name: "Entity graph" })).toBeVisible();
    await expect(page.locator(".react-flow__node")).toHaveCount(1);
    await expect(page.locator(".react-flow__node", { hasText: overriddenIdentifier })).toBeVisible();
    await expect(page.locator(".react-flow__node", { hasText: wavedIdentifier })).toHaveCount(0);

    // 6. A scope query reading `$rules` is refused: the preview answers an UNSUPPORTED diagnostic in its 200.
    const preview = await request.post(PREVIEW_PATH, {
      headers: keyHeaders,
      data: { query: `MATCH (s:\`${blueprintIdentifier}\`) WHERE '${ruleKey}' IN s.$rules RETURN s` },
    });
    expect(preview.status()).toBe(200);
    const previewBody = (await preview.json()) as { diagnostics: { code: string }[] };
    expect(previewBody.diagnostics.map((diagnostic) => diagnostic.code)).toContain("UNSUPPORTED");

    // 7. Hammurabi pushes the empty set at the next revision (the waiver is revoked): A is back to its underlying status.
    waiversRevision = 2;
    const revoked = await pushWaivers(request, apiKey, ruleKey, waiversRevision, []);
    expect(revoked.status, "pushing the empty waiver set").toBe(200);
    expect(revoked.body).toEqual({ key: ruleKey, revision: 2, applied: true });
    await page.goto(`/entities/${wavedId}/edit`);
    await expect(page.getByRole("heading", { name: "Rules", exact: true })).toBeVisible();
    await expect(wavedRow.getByText("Unknown", { exact: true })).toBeVisible();
    await expect(wavedRow.getByText("Exempt", { exact: true })).toHaveCount(0);
    await expect(wavedRow.getByText(/^Waived until /)).toHaveCount(0);
  } finally {
    // Teardown: empty the waiver set, withdraw (soft delete) the rule with no overrides, THEN revoke the key that pushes
    // them, then the entities and the blueprint. Attestations stay with their closed record by design (append-only evidence).
    // Every step runs even when an earlier one answers badly; the statuses are asserted once all cleanup has run.
    const teardown: { step: string; status: number; allowed: number[] }[] = [];
    if (rulePushed && apiKey) {
      const emptied = await pushWaivers(request, apiKey, ruleKey, waiversRevision + 1, []);
      teardown.push({ step: `emptying the waivers of ${ruleKey}`, status: emptied.status, allowed: [200] });
      const withdrawn = await request.put(`${RULES_BASE}/${ruleKey}`, {
        headers: { Authorization: `Bearer ${apiKey}` },
        data: { ...rule, revision: rule.revision + 1, status: "WITHDRAWN", deleted: true, overrides: [] },
      });
      teardown.push({ step: `withdrawing ${ruleKey}`, status: withdrawn.status(), allowed: [200] });
    }
    if (clientId !== undefined) {
      const revoked = await request.post(`/api/v1/integration-clients/${clientId}/revoke`, { headers: adminHeaders });
      teardown.push({ step: "revoking the rules key", status: revoked.status(), allowed: [204, 409] });
    }
    for (const id of [wavedId, overriddenId]) {
      if (id === undefined) continue;
      const removed = await request.delete(`/api/v1/entities/${id}`, { headers: adminHeaders });
      teardown.push({ step: `deleting entity ${id}`, status: removed.status(), allowed: [204, 404] });
    }
    if (blueprintId !== undefined) {
      const removed = await request.delete(`/api/v1/blueprints/${blueprintId}`, { headers: adminHeaders });
      teardown.push({ step: "deleting the blueprint", status: removed.status(), allowed: [204, 404] });
    }
    for (const { step, status, allowed } of teardown) {
      expect(allowed, step).toContain(status);
    }
  }
});
