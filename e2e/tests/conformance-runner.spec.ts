import { execFile } from "node:child_process";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import type { APIRequestContext } from "@playwright/test";
import { expect, lastIntegrationClientsPage, login, readyDialog, test, uniqueText, waitForApi } from "./helpers";

// ADR conformance, phase 3 "Automated" (2.41.0): a CI runner holding a `report`-scope key fetches its due work
// (`GET /integration/conformance/v1/due`) and reports PASS/FAIL/ERROR results (`POST .../results`); freshness drives the
// status, and any signed-in user can request a re-check. The runner is the REAL kit script `tools/conformance-report/report.sh`
// (POSIX sh + curl, so both must exist on the machine that runs this spec: they do on ubuntu-latest and on macOS), launched
// with Node's `execFile`; its key travels ONLY in the child's environment. Same gate as conformance.spec.ts: skips locally
// without CONFORMANCE_ENABLED, fails under CI. The strings below are the EN `conformance.*` values.
const RULES_BASE = "/integration/conformance/v1/rules";
const DUE_PATH = "/integration/conformance/v1/due";
const RECONCILE_TIMEOUT_MS = 90_000;
const POLL_INTERVAL_MS = 2_000;
const DAY_MS = 24 * 3600 * 1000;
const REPORT_SCRIPT = fileURLToPath(new URL("../../tools/conformance-report/report.sh", import.meta.url));
const run = promisify(execFile);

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
  overrides: never[];
  deleted?: boolean;
};

type DueItem = { rule: string; reason: string; entity: { id: number; identifier: string; repository: string | null } };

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

/**
 * Run the kit's `report.sh`. The key is handed to the child through its environment only (never an argument, never
 * logged); the exit code and the child's own output (which never holds the key) come back for the assertions.
 */
async function report(
  baseUrl: string,
  reportKey: string,
  args: string[],
): Promise<{ code: number; stdout: string; stderr: string }> {
  const env = { ...process.env, TOADIE_CONFORMANCE_KEY: reportKey, TOADIE_URL: baseUrl };
  try {
    const { stdout, stderr } = await run("sh", [REPORT_SCRIPT, ...args], { env, timeout: 30_000 });
    return { code: 0, stdout, stderr };
  } catch (error) {
    const failed = error as { code?: number | string; stdout?: string; stderr?: string };
    return { code: typeof failed.code === "number" ? failed.code : -1, stdout: failed.stdout ?? "", stderr: failed.stderr ?? "" };
  }
}

test("an automated rule gets runner results, goes stale and fresh again, and a re-check is requested and answered", async ({
  page,
  request,
}) => {
  test.slow();
  await login(page);
  const adminToken = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(adminToken !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const adminHeaders = { Authorization: `Bearer ${adminToken}` };
  const baseUrl = new URL(page.url()).origin;

  const status = await request.get("/api/v1/conformance/status", { headers: adminHeaders });
  const enabled = status.ok() && ((await status.json()) as { enabled: boolean }).enabled;
  if (process.env.CI) expect(enabled, "CI must run the stack with CONFORMANCE_ENABLED=true").toBe(true);
  test.skip(!enabled, "ADR conformance is not enabled on this stack (CONFORMANCE_ENABLED) — nothing is observable");

  const blueprintIdentifier = uniqueText("e2e-run");
  const repositoryOf = (suffix: string) => `https://git.example.com/e2e/${blueprintIdentifier}-${suffix}`;
  const inIdentifier = `${blueprintIdentifier}-in`;
  const twinAIdentifier = `${blueprintIdentifier}-twin-a`;
  const twinBIdentifier = `${blueprintIdentifier}-twin-b`;
  const outIdentifier = `${blueprintIdentifier}-out`;
  const scopeQuery = `MATCH (s:\`${blueprintIdentifier}\`) WHERE s.zone = 'in' RETURN s`;
  const ruleKey = uniqueAdrKey();
  const ruleName = `Runner rule ${blueprintIdentifier}`;
  const checkId = `chk-${blueprintIdentifier}`;
  const reportClientName = uniqueText("e2e-conf-report");
  const rule: RuleDocument = {
    key: ruleKey,
    adrId: 900_003,
    revision: 1,
    name: ruleName,
    status: "ACTIVE",
    url: "https://hammurabi.example.com/adrs/900003",
    supersededBy: null,
    scope: { query: scopeQuery },
    enforcement: { mode: "AUTOMATED", automated: { checkId, freshnessDays: 7 }, manual: null, complyBy: null },
    overrides: [],
  };
  // The report key's allowance is per key; ten calls over a minute stay far below it.
  const reportArgs = (verdict: string, runId: string, target: string[], more: string[] = []) => [
    "--rule", ruleKey, "--check", checkId, ...target, "--verdict", verdict, "--run-id", runId, ...more,
  ];

  let blueprintId: number | undefined;
  const entityIds: number[] = [];
  let inScopeId: number | undefined;
  const clientIds: number[] = [];
  let rulesKey: string | undefined;
  let reportKey: string | undefined;
  let pushed = false;

  try {
    // Setup through the API: this spec's subject is the runner journey, not curation.
    const blueprint = await request.post("/api/v1/blueprints", {
      headers: adminHeaders,
      data: {
        identifier: blueprintIdentifier,
        title: "E2E Conformance runner",
        schema: {
          properties: { zone: { type: "string", title: "Zone" }, repository: { type: "string", title: "Repository" } },
          required: [],
        },
      },
    });
    expect(blueprint.status()).toBe(201);
    blueprintId = ((await blueprint.json()) as { id: number }).id;

    // The entities exist BEFORE the push: its reconcile cycle also refreshes the repository index.
    for (const [identifier, zone, repository] of [
      [inIdentifier, "in", repositoryOf("in")],
      [twinAIdentifier, "in", repositoryOf("twins")],
      [twinBIdentifier, "in", repositoryOf("twins")],
      [outIdentifier, "out", repositoryOf("out")],
    ] as const) {
      const created = await request.post("/api/v1/entities", {
        headers: adminHeaders,
        data: { blueprint: blueprintIdentifier, identifier, title: `Entity ${identifier}`, properties: { zone, repository }, relations: {} },
      });
      expect(created.status()).toBe(201);
      const id = ((await created.json()) as { id: number }).id;
      entityIds.push(id);
      if (identifier === inIdentifier) inScopeId = id;
    }

    for (const [name, scope] of [
      [uniqueText("e2e-conf-rules"), "rules"],
      [reportClientName, "report"],
    ] as const) {
      // A `report` key is bound to its check ids at creation (2.45.0); the rules key takes none.
      const client = await request.post("/api/v1/integration-clients", {
        headers: adminHeaders,
        data: scope === "report" ? { name, scope, checkIds: [checkId] } : { name, scope },
      });
      expect(client.status()).toBe(201);
      const created = (await client.json()) as { client: { id: number; scope: string; checkIds?: string[] }; apiKey: string };
      expect(created.client.scope).toBe(scope);
      if (scope === "report") expect(created.client.checkIds).toEqual([checkId]);
      clientIds.push(created.client.id);
      if (scope === "rules") rulesKey = created.apiKey;
      else reportKey = created.apiKey;
    }
    if (rulesKey === undefined || reportKey === undefined) throw new Error("both integration keys must have been minted");
    const rulesHeaders = { Authorization: `Bearer ${rulesKey}` };
    const reportHeaders = { Authorization: `Bearer ${reportKey}` };

    // 1. Hammurabi pushes the AUTOMATED rule (no comply-by); wait (bounded) for the reconciler to have run over it.
    await pushRule(request, rulesKey, rule);
    pushed = true;
    await expect
      .poll(
        async () => {
          const read = await request.get(`${RULES_BASE}/${ruleKey}`, { headers: rulesHeaders });
          if (read.status() !== 200) return `HTTP ${read.status()}`;
          return ((await read.json()) as { lastReconciledAt: number | null }).lastReconciledAt === null ? "pending" : "reconciled";
        },
        { message: `${ruleKey} must be reconciled`, timeout: RECONCILE_TIMEOUT_MS, intervals: [POLL_INTERVAL_MS] },
      )
      .toBe("reconciled");

    const readDue = async (): Promise<DueItem[]> => {
      const due = await request.get(`${DUE_PATH}?checkId=${encodeURIComponent(checkId)}`, { headers: reportHeaders });
      expect(due.status(), "reading the runner's due work").toBe(200);
      return ((await due.json()) as { items: DueItem[] }).items;
    };

    // `lastReconciledAt` commits inside the rule's transaction, but the repository index (which `report.sh --repository`
    // resolves against) is refreshed only at the END of the cycle. Wait, bounded, until /due lists all three in-scope
    // entities and the in-scope entity's repository is the normalised address, so the first report never races the index.
    await expect
      .poll(
        async () => {
          const items = await readDue();
          const repository = items.find((item) => item.entity.identifier === inIdentifier)?.entity.repository;
          return items.length === 3 && repository === repositoryOf("in") ? "indexed" : `${items.length} due, repository ${repository ?? "absent"}`;
        },
        { message: `${ruleKey} must list its three entities with their repository`, timeout: RECONCILE_TIMEOUT_MS, intervals: [POLL_INTERVAL_MS] },
      )
      .toBe("indexed");

    // 2. The runner's due work: the three in-scope entities, none of them ever checked; the out-of-scope one is absent.
    const initialDue = await readDue();
    expect(initialDue.map((item) => item.entity.identifier).sort()).toEqual([inIdentifier, twinAIdentifier, twinBIdentifier].sort());
    for (const item of initialDue) {
      expect(item.rule).toBe(ruleKey);
      expect(item.reason).toBe("UNKNOWN");
    }
    expect(initialDue.find((item) => item.entity.identifier === inIdentifier)?.entity.repository).toBe(repositoryOf("in"));

    // 3. The browser: the in-scope entity's Rules row reads Unknown and "Not checked yet".
    await page.goto(`/entities/${inScopeId}/edit`);
    await expect(page.getByRole("heading", { name: "Rules", exact: true })).toBeVisible();
    const row = page.getByRole("row").filter({ hasText: ruleKey });
    await expect(row).toContainText(ruleName);
    await expect(row.getByText("Automated", { exact: true })).toBeVisible();
    await expect(row.getByText("Unknown", { exact: true })).toBeVisible();
    await expect(row.getByText("Not checked yet", { exact: true })).toBeVisible();

    // 4. A PASS checked 29 days ago (the oldest the API accepts is 30), by repository: stored, and already outside the
    // 7-day window, so the record reads Stale.
    const stale = await report(baseUrl, reportKey, reportArgs("pass", uniqueText("run-old"), ["--repository", repositoryOf("in")], [
      "--checked-at", String(Date.now() - 29 * DAY_MS),
    ]));
    expect(stale.code, `report.sh answered: ${stale.stdout}${stale.stderr}`).toBe(0);
    expect(stale.stdout).toContain(`${ruleKey} ${checkId}: ACCEPTED`);
    await page.reload();
    await expect(row.getByText("Stale", { exact: true })).toBeVisible();
    await expect(row.getByText(/Stale since/)).toBeVisible();

    // ... and a PASS now (a new run id), with evidence and a message: the record turns Compliant and fresh.
    const evidenceHost = "evidence.example.com";
    const evidenceUrl = `https://${evidenceHost}/${uniqueText("run")}`;
    const freshRunId = uniqueText("run-now");
    const freshArgs = reportArgs("pass", freshRunId, ["--repository", repositoryOf("in")], [
      "--evidence", evidenceUrl, "--message", "All good",
    ]);
    const fresh = await report(baseUrl, reportKey, freshArgs);
    expect(fresh.code, `report.sh answered: ${fresh.stdout}${fresh.stderr}`).toBe(0);
    expect(fresh.stdout).toContain(`${ruleKey} ${checkId}: ACCEPTED`);
    await page.reload();
    await expect(row.getByText("Compliant", { exact: true })).toBeVisible();
    await expect(row.getByText("Stale", { exact: true })).toHaveCount(0);
    await expect(row.getByText(/Fresh until/)).toBeVisible();
    await expect(row).toContainText(`by ${reportClientName}`);
    await expect(row.getByText("All good", { exact: true })).toBeVisible();
    const evidenceLink = row.getByRole("link", { name: `Evidence (${evidenceHost}), opens in a new tab` });
    await expect(evidenceLink).toHaveAttribute("href", evidenceUrl);

    // 5. The same run id again is a harmless duplicate; two entities sharing a repository are refused as ambiguous; an
    // entity outside the scope is not applicable (still exit 0).
    const duplicate = await report(baseUrl, reportKey, freshArgs);
    expect(duplicate.code, `report.sh answered: ${duplicate.stdout}${duplicate.stderr}`).toBe(0);
    expect(duplicate.stdout).toContain("DUPLICATE");
    const ambiguous = await report(baseUrl, reportKey, reportArgs("pass", uniqueText("run-twins"), ["--repository", repositoryOf("twins")]));
    expect(ambiguous.code, `report.sh answered: ${ambiguous.stdout}${ambiguous.stderr}`).toBe(2);
    expect(ambiguous.stdout).toContain("AMBIGUOUS_ENTITY");
    const outOfScope = await report(baseUrl, reportKey, reportArgs("pass", uniqueText("run-out"), ["--repository", repositoryOf("out")]));
    expect(outOfScope.code, `report.sh answered: ${outOfScope.stdout}${outOfScope.stderr}`).toBe(0);
    expect(outOfScope.stdout).toContain("NOT_IN_SCOPE");

    // 6. Request re-check on the fresh row: the POST (registered before the click) answers 200, the row reads
    // "Re-check requested", and the runner's due work lists the entity with the reason RECHECK.
    const [requested] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/entities/${inScopeId}/conformance/${ruleKey}/recheck` }),
      row.getByRole("button", { name: `Request re-check ${ruleKey}` }).click(),
    ]);
    expect(requested.status()).toBe(200);
    await expect(row.getByText(/Re-check requested/)).toBeVisible();
    await expect(row.getByRole("button", { name: `Request re-check ${ruleKey}` })).toHaveCount(0);
    const recheckDue = await readDue();
    expect(recheckDue.find((item) => item.entity.identifier === inIdentifier)?.reason).toBe("RECHECK");
    expect(recheckDue.filter((item) => item.reason === "UNKNOWN").map((item) => item.entity.identifier).sort()).toEqual(
      [twinAIdentifier, twinBIdentifier].sort(),
    );

    // A new PASS (a new run id) answers it and clears the flag. Its checkedAt sits 30 s ahead (the API allows 5 minutes) so
    // a small (up to 30 s) clock difference between this host and the stack never leaves it BEFORE the request instant.
    const answered = await report(
      baseUrl,
      reportKey,
      reportArgs("pass", uniqueText("run-recheck"), ["--repository", repositoryOf("in")], ["--checked-at", String(Date.now() + 30_000)]),
    );
    expect(answered.code, `report.sh answered: ${answered.stdout}${answered.stderr}`).toBe(0);
    expect(answered.stdout).toContain("ACCEPTED");
    expect((await readDue()).map((item) => item.entity.identifier)).not.toContain(inIdentifier);
    await page.reload();
    await expect(row.getByText("Compliant", { exact: true })).toBeVisible();
    await expect(row.getByText(/Re-check requested/)).toHaveCount(0);
    await expect(row.getByRole("button", { name: `Request re-check ${ruleKey}` })).toBeVisible();
  } finally {
    // Teardown: withdraw the rule, THEN revoke both keys, then the entities and the blueprint. Reported results stay with
    // their closed record by design (append-only evidence).
    if (pushed && rulesKey) {
      const withdrawn = await request.put(`${RULES_BASE}/${ruleKey}`, {
        headers: { Authorization: `Bearer ${rulesKey}` },
        data: { ...rule, revision: rule.revision + 1, status: "WITHDRAWN", deleted: true },
      });
      expect(withdrawn.status(), `withdrawing ${ruleKey}`).toBe(200);
    }
    for (const id of clientIds) {
      const revoked = await request.post(`/api/v1/integration-clients/${id}/revoke`, { headers: adminHeaders });
      expect([204, 409]).toContain(revoked.status());
    }
    for (const id of entityIds) {
      const removed = await request.delete(`/api/v1/entities/${id}`, { headers: adminHeaders });
      expect([204, 404]).toContain(removed.status());
    }
    if (blueprintId !== undefined) {
      const removed = await request.delete(`/api/v1/blueprints/${blueprintId}`, { headers: adminHeaders });
      expect([204, 404]).toContain(removed.status());
    }
  }
});

test("an administrator discounts a runner key's results and the record becomes due again", async ({ page, request }) => {
  test.slow();
  await login(page);
  const adminToken = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(adminToken !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const adminHeaders = { Authorization: `Bearer ${adminToken}` };
  const baseUrl = new URL(page.url()).origin;

  const status = await request.get("/api/v1/conformance/status", { headers: adminHeaders });
  const enabled = status.ok() && ((await status.json()) as { enabled: boolean }).enabled;
  if (process.env.CI) expect(enabled, "CI must run the stack with CONFORMANCE_ENABLED=true").toBe(true);
  test.skip(!enabled, "ADR conformance is not enabled on this stack (CONFORMANCE_ENABLED) — nothing is observable");

  const blueprintIdentifier = uniqueText("e2e-disc");
  const entityIdentifier = `${blueprintIdentifier}-in`;
  const repository = `https://git.example.com/e2e/${blueprintIdentifier}-in`;
  const ruleKey = uniqueAdrKey();
  const ruleName = `Discount rule ${blueprintIdentifier}`;
  const checkId = `chk-${blueprintIdentifier}`;
  const reportClientName = uniqueText("e2e-disc-report");
  const rule: RuleDocument = {
    key: ruleKey,
    adrId: 900_004,
    revision: 1,
    name: ruleName,
    status: "ACTIVE",
    url: "https://hammurabi.example.com/adrs/900004",
    supersededBy: null,
    scope: { query: `MATCH (s:\`${blueprintIdentifier}\`) RETURN s` },
    enforcement: { mode: "AUTOMATED", automated: { checkId, freshnessDays: 7 }, manual: null, complyBy: null },
    overrides: [],
  };

  let blueprintId: number | undefined;
  let entityId: number | undefined;
  const clientIds: number[] = [];
  let rulesKey: string | undefined;
  let reportKey: string | undefined;
  let pushed = false;

  try {
    const blueprint = await request.post("/api/v1/blueprints", {
      headers: adminHeaders,
      data: {
        identifier: blueprintIdentifier,
        title: "E2E Conformance discount",
        schema: { properties: { repository: { type: "string", title: "Repository" } }, required: [] },
      },
    });
    expect(blueprint.status()).toBe(201);
    blueprintId = ((await blueprint.json()) as { id: number }).id;
    const entity = await request.post("/api/v1/entities", {
      headers: adminHeaders,
      data: { blueprint: blueprintIdentifier, identifier: entityIdentifier, title: `Entity ${entityIdentifier}`, properties: { repository }, relations: {} },
    });
    expect(entity.status()).toBe(201);
    entityId = ((await entity.json()) as { id: number }).id;

    for (const [name, scope] of [
      [uniqueText("e2e-disc-rules"), "rules"],
      [reportClientName, "report"],
    ] as const) {
      const client = await request.post("/api/v1/integration-clients", {
        headers: adminHeaders,
        data: scope === "report" ? { name, scope, checkIds: [checkId] } : { name, scope },
      });
      expect(client.status()).toBe(201);
      const created = (await client.json()) as { client: { id: number }; apiKey: string };
      clientIds.push(created.client.id);
      if (scope === "rules") rulesKey = created.apiKey;
      else reportKey = created.apiKey;
    }
    if (rulesKey === undefined || reportKey === undefined) throw new Error("both integration keys must have been minted");
    const rulesHeaders = { Authorization: `Bearer ${rulesKey}` };
    const reportHeaders = { Authorization: `Bearer ${reportKey}` };

    await pushRule(request, rulesKey, rule);
    pushed = true;
    const readDue = async (): Promise<DueItem[]> => {
      const due = await request.get(`${DUE_PATH}?checkId=${encodeURIComponent(checkId)}`, { headers: reportHeaders });
      expect(due.status(), "reading the runner's due work").toBe(200);
      return ((await due.json()) as { items: DueItem[] }).items;
    };
    // Reconciled AND indexed (the repository index lands at the end of the cycle): the entity is due and carries its address.
    await expect
      .poll(
        async () => {
          const read = await request.get(`${RULES_BASE}/${ruleKey}`, { headers: rulesHeaders });
          if (read.status() !== 200) return `HTTP ${read.status()}`;
          const items = await readDue();
          return items.find((item) => item.entity.identifier === entityIdentifier)?.entity.repository === repository ? "indexed" : "pending";
        },
        { message: `${ruleKey} must be reconciled and indexed`, timeout: RECONCILE_TIMEOUT_MS, intervals: [POLL_INTERVAL_MS] },
      )
      .toBe("indexed");

    // 1. The key reports a PASS: the entity is Compliant and leaves the due work.
    const passed = await report(baseUrl, reportKey, [
      "--rule", ruleKey, "--check", checkId, "--repository", repository, "--verdict", "pass", "--run-id", uniqueText("run-disc"),
    ]);
    expect(passed.code, `report.sh answered: ${passed.stdout}${passed.stderr}`).toBe(0);
    expect(passed.stdout).toContain(`${ruleKey} ${checkId}: ACCEPTED`);
    expect((await readDue()).map((item) => item.entity.identifier)).not.toContain(entityIdentifier);
    await page.goto(`/entities/${entityId}/edit`);
    const row = page.getByRole("row").filter({ hasText: ruleKey });
    await expect(row.getByText("Compliant", { exact: true })).toBeVisible();
    await expect(row.getByText("Discounted result ignored")).toHaveCount(0);

    // 2. The administrator discounts the key's results from the Integration clients page.
    await page.goto("/integration-clients");
    await lastIntegrationClientsPage(page);
    const clientRow = page.getByRole("row").filter({ hasText: reportClientName });
    await expect(clientRow.getByText(checkId, { exact: true })).toBeVisible();
    await clientRow.getByRole("button", { name: `Operations for ${reportClientName}` }).click();
    await page.getByRole("menuitem", { name: `Discount the results of ${reportClientName}` }).click();
    const dialog = await readyDialog(page, "Discount this key's results?");
    const [discounted] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/integration-clients/${clientIds[1]}/results-discount` }),
      dialog.getByRole("button", { name: "Discount results", exact: true }).click(),
    ]);
    expect(discounted.status()).toBe(200);
    await expect(dialog).not.toBeVisible();
    await expect(clientRow.getByText("Results discounted", { exact: true })).toBeVisible();

    // 3. The PASS no longer counts: the record is due again and the entity's row says why.
    expect((await readDue()).find((item) => item.entity.identifier === entityIdentifier)?.reason).toBe("UNKNOWN");
    await page.goto(`/entities/${entityId}/edit`);
    await expect(row.getByText("Unknown", { exact: true })).toBeVisible();
    await expect(row.getByText("Discounted result ignored")).toBeVisible();

    // 4. Counting the results again restores the PASS: Compliant, off the due work, no badge.
    await page.goto("/integration-clients");
    await lastIntegrationClientsPage(page);
    await clientRow.getByRole("button", { name: `Operations for ${reportClientName}` }).click();
    await page.getByRole("menuitem", { name: `Count the results of ${reportClientName} again` }).click();
    const countDialog = await readyDialog(page, "Count this key's results again?");
    const [counted] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/integration-clients/${clientIds[1]}/results-discount` }),
      countDialog.getByRole("button", { name: "Count results again", exact: true }).click(),
    ]);
    expect(counted.status()).toBe(200);
    await expect(countDialog).not.toBeVisible();
    expect((await readDue()).map((item) => item.entity.identifier)).not.toContain(entityIdentifier);
    await page.goto(`/entities/${entityId}/edit`);
    await expect(row.getByText("Compliant", { exact: true })).toBeVisible();
    await expect(row.getByText("Discounted result ignored")).toHaveCount(0);
  } finally {
    if (pushed && rulesKey) {
      const withdrawn = await request.put(`${RULES_BASE}/${ruleKey}`, {
        headers: { Authorization: `Bearer ${rulesKey}` },
        data: { ...rule, revision: rule.revision + 1, status: "WITHDRAWN", deleted: true },
      });
      expect(withdrawn.status(), `withdrawing ${ruleKey}`).toBe(200);
    }
    for (const id of clientIds) {
      const revoked = await request.post(`/api/v1/integration-clients/${id}/revoke`, { headers: adminHeaders });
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

test("a runner's result history reads back in the Rules section", async ({ page, request }) => {
  test.slow();
  await login(page);
  const adminToken = await page.evaluate(() => localStorage.getItem("toadie.auth.token"));
  expect(adminToken !== null, "the admin login must provide setup/cleanup authorization").toBe(true);
  const adminHeaders = { Authorization: `Bearer ${adminToken}` };
  const baseUrl = new URL(page.url()).origin;

  const status = await request.get("/api/v1/conformance/status", { headers: adminHeaders });
  const enabled = status.ok() && ((await status.json()) as { enabled: boolean }).enabled;
  if (process.env.CI) expect(enabled, "CI must run the stack with CONFORMANCE_ENABLED=true").toBe(true);
  test.skip(!enabled, "ADR conformance is not enabled on this stack (CONFORMANCE_ENABLED) — nothing is observable");

  const blueprintIdentifier = uniqueText("e2e-hist");
  const entityIdentifier = `${blueprintIdentifier}-in`;
  const repository = `https://git.example.com/e2e/${blueprintIdentifier}-in`;
  const ruleKey = uniqueAdrKey();
  const checkId = `chk-${blueprintIdentifier}`;
  const rule: RuleDocument = {
    key: ruleKey,
    adrId: 900_005,
    revision: 1,
    name: `History rule ${blueprintIdentifier}`,
    status: "ACTIVE",
    url: "https://hammurabi.example.com/adrs/900005",
    supersededBy: null,
    scope: { query: `MATCH (s:\`${blueprintIdentifier}\`) RETURN s` },
    enforcement: { mode: "AUTOMATED", automated: { checkId, freshnessDays: 7 }, manual: null, complyBy: null },
    overrides: [],
  };
  const runIds = [uniqueText("run-hist-a"), uniqueText("run-hist-b"), uniqueText("run-hist-c")];

  let blueprintId: number | undefined;
  let entityId: number | undefined;
  const clientIds: number[] = [];
  let rulesKey: string | undefined;
  let reportKey: string | undefined;
  let pushed = false;

  try {
    const blueprint = await request.post("/api/v1/blueprints", {
      headers: adminHeaders,
      data: {
        identifier: blueprintIdentifier,
        title: "E2E Conformance result history",
        schema: { properties: { repository: { type: "string", title: "Repository" } }, required: [] },
      },
    });
    expect(blueprint.status()).toBe(201);
    blueprintId = ((await blueprint.json()) as { id: number }).id;
    const entity = await request.post("/api/v1/entities", {
      headers: adminHeaders,
      data: { blueprint: blueprintIdentifier, identifier: entityIdentifier, title: `Entity ${entityIdentifier}`, properties: { repository }, relations: {} },
    });
    expect(entity.status()).toBe(201);
    entityId = ((await entity.json()) as { id: number }).id;

    for (const [name, scope] of [
      [uniqueText("e2e-hist-rules"), "rules"],
      [uniqueText("e2e-hist-report"), "report"],
    ] as const) {
      const client = await request.post("/api/v1/integration-clients", {
        headers: adminHeaders,
        data: scope === "report" ? { name, scope, checkIds: [checkId] } : { name, scope },
      });
      expect(client.status()).toBe(201);
      const created = (await client.json()) as { client: { id: number }; apiKey: string };
      clientIds.push(created.client.id);
      if (scope === "rules") rulesKey = created.apiKey;
      else reportKey = created.apiKey;
    }
    if (rulesKey === undefined || reportKey === undefined) throw new Error("both integration keys must have been minted");
    const reportHeaders = { Authorization: `Bearer ${reportKey}` };

    await pushRule(request, rulesKey, rule);
    pushed = true;
    // Reconciled AND indexed (the repository index lands at the end of the cycle): the entity is due and carries its address.
    await expect
      .poll(
        async () => {
          const due = await request.get(`${DUE_PATH}?checkId=${encodeURIComponent(checkId)}`, { headers: reportHeaders });
          if (due.status() !== 200) return `HTTP ${due.status()}`;
          const items = ((await due.json()) as { items: DueItem[] }).items;
          return items.find((item) => item.entity.identifier === entityIdentifier)?.entity.repository === repository ? "indexed" : "pending";
        },
        { message: `${ruleKey} must be reconciled and indexed`, timeout: RECONCILE_TIMEOUT_MS, intervals: [POLL_INTERVAL_MS] },
      )
      .toBe("indexed");

    // 1. The runner reports a PASS, a FAIL with a message and a check error, in that order (three run ids).
    for (const [verdict, runId, more] of [
      ["pass", runIds[0], []],
      ["fail", runIds[1], ["--message", "two violations found"]],
      ["error", runIds[2], []],
    ] as const) {
      const reported = await report(baseUrl, reportKey, [
        "--rule", ruleKey, "--check", checkId, "--repository", repository, "--verdict", verdict, "--run-id", runId, ...more,
      ]);
      expect(reported.code, `report.sh answered: ${reported.stdout}${reported.stderr}`).toBe(0);
      expect(reported.stdout).toContain(`${ruleKey} ${checkId}: ACCEPTED`);
    }

    // 2. The entity's Rules section offers Result history on its AUTOMATED row.
    await page.goto(`/entities/${entityId}/edit`);
    const row = page.getByRole("row").filter({ hasText: ruleKey });
    await row.getByRole("button", { name: `Result history ${ruleKey}` }).click();
    const dialog = await readyDialog(page, `Result history ${ruleKey}`);

    // 3. The dialog lists every verdict newest first with its run id; the runner's message is shown.
    const rows = dialog.getByRole("row");
    await expect(rows).toHaveCount(4); // the header row and the three results
    await expect(rows.nth(1)).toContainText("Check error");
    await expect(rows.nth(1)).toContainText(runIds[2]);
    await expect(rows.nth(2)).toContainText("Failed");
    await expect(rows.nth(2)).toContainText(runIds[1]);
    await expect(rows.nth(2)).toContainText("two violations found");
    await expect(rows.nth(3)).toContainText("Passed");
    await expect(rows.nth(3)).toContainText(runIds[0]);
    await expect(dialog.getByText("Discounted result ignored")).toHaveCount(0);

    // 4. Escape closes it and focus returns to the row's own button.
    await page.keyboard.press("Escape");
    await expect(dialog).toBeHidden();
    await expect(row.getByRole("button", { name: `Result history ${ruleKey}` })).toBeFocused();
  } finally {
    if (pushed && rulesKey) {
      const withdrawn = await request.put(`${RULES_BASE}/${ruleKey}`, {
        headers: { Authorization: `Bearer ${rulesKey}` },
        data: { ...rule, revision: rule.revision + 1, status: "WITHDRAWN", deleted: true },
      });
      expect(withdrawn.status(), `withdrawing ${ruleKey}`).toBe(200);
    }
    for (const id of clientIds) {
      const revoked = await request.post(`/api/v1/integration-clients/${id}/revoke`, { headers: adminHeaders });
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
