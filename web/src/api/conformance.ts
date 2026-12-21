// ADR conformance API (2.39.0) — Hammurabi pushes rules through the machine surface; the SPA only
// READS them through the `/api/v1/conformance` twins and an entity's own records, plus (2.40.0) the
// one write a person makes: an attestation against a MANUAL rule. Thin wrappers:
// transport in ./http, types from ./schema. Every call but `status` answers a typed 404 while the
// feature is off (`.claude/docs/conformance.md` "The people reads").

import { buildQuery, jsonRequest, voidRequest } from "./http";
import type { components, paths } from "./schema";

export type ConformanceStatus = components["schemas"]["ConformanceStatus"];
export type ConformanceRecordStatus = components["schemas"]["ConformanceRecordStatus"];
export type ConformanceRuleListPage = components["schemas"]["ConformanceRuleListPage"];
export type ConformanceRuleListItem = components["schemas"]["ConformanceRuleListItem"];
export type ConformanceRule = components["schemas"]["ConformanceRule"];
export type ConformanceRuleSummary = components["schemas"]["ConformanceRuleSummary"];
// The people's records route answers Toadie's own row (the machine 6.7 row plus `discounted`, 2.45.0).
export type ConformanceRecordPage = components["schemas"]["ConformanceRuleRecordPage"];
export type ConformanceRecord = ConformanceRecordPage["items"][number];
export type EntityConformancePage = components["schemas"]["EntityConformancePage"];
export type EntityConformanceRow = EntityConformancePage["items"][number];
export type ConformanceWaiver = components["schemas"]["ConformanceWaiver"];
export type ConformanceLatest = components["schemas"]["ConformanceLatest"];
export type ConformanceAttestation = components["schemas"]["ConformanceAttestation"];
export type ConformanceAttestationPage = components["schemas"]["ConformanceAttestationPage"];
export type ConformanceRunnerResult = components["schemas"]["ConformanceRunnerResult"];
export type ConformanceRunnerResultPage = components["schemas"]["ConformanceRunnerResultPage"];
export type ConformanceAttestationRequest = components["schemas"]["ConformanceAttestationRequest"];
type ConformanceRecheckResponse = components["schemas"]["ConformanceRecheckResponse"];
export type ConformanceRevisionReset = components["schemas"]["ConformanceRevisionReset"];
export type ConformanceRevisionResetDone = components["schemas"]["ConformanceRevisionResetDone"];
export type ConformanceRevisionFloor = NonNullable<components["schemas"]["ConformanceRevisionResetRequest"]["floor"]>;
export type ConformanceRulesQuery = NonNullable<paths["/api/v1/conformance/rules"]["get"]["parameters"]["query"]>;

const BASE = "/api/v1/conformance";
const ruleBase = (key: string) => `${BASE}/rules/${encodeURIComponent(key)}`;

export async function getConformanceStatus(): Promise<ConformanceStatus> {
  return jsonRequest<ConformanceStatus>(`${BASE}/status`);
}

export async function listConformanceRules(query: ConformanceRulesQuery): Promise<ConformanceRuleListPage> {
  return jsonRequest<ConformanceRuleListPage>(`${BASE}/rules?${buildQuery(query)}`);
}

export async function getConformanceRule(key: string): Promise<ConformanceRule> {
  return jsonRequest<ConformanceRule>(ruleBase(key));
}

export async function getConformanceSummary(key: string): Promise<ConformanceRuleSummary> {
  return jsonRequest<ConformanceRuleSummary>(`${ruleBase(key)}/summary`);
}

export type ConformanceRecordsQuery = {
  status?: ConformanceRecordStatus;
  team?: string;
  page: number;
  pageSize: number;
};

export async function listConformanceRecords(key: string, query: ConformanceRecordsQuery): Promise<ConformanceRecordPage> {
  return jsonRequest<ConformanceRecordPage>(`${ruleBase(key)}/records?${buildQuery(query)}`);
}

export async function listEntityConformance(entityId: number, page: number, pageSize: number): Promise<EntityConformancePage> {
  return jsonRequest<EntityConformancePage>(`/api/v1/entities/${entityId}/conformance?${buildQuery({ page, pageSize })}`);
}

const attestationsPath = (entityId: number, key: string) =>
  `/api/v1/entities/${entityId}/conformance/${encodeURIComponent(key)}/attestations`;

/**
 * The entity's attestations against one rule, newest first, across ALL of its records (2.46.0): the open record's, the closed
 * ones' (`recordClosedAt`) and those of a deleted entity with the same identity (`entityDeleted`).
 */
export async function listEntityConformanceAttestations(
  entityId: number,
  key: string,
  page: number,
  pageSize: number,
): Promise<ConformanceAttestationPage> {
  return jsonRequest<ConformanceAttestationPage>(`${attestationsPath(entityId, key)}?${buildQuery({ page, pageSize })}`);
}

/**
 * The runner's results for the entity against one rule, newest first, across the same records as the attestation history
 * (2.46.0). A discounted key's rows are listed and flagged `discounted`, never hidden.
 */
export async function listEntityConformanceResults(
  entityId: number,
  key: string,
  page: number,
  pageSize: number,
): Promise<ConformanceRunnerResultPage> {
  return jsonRequest<ConformanceRunnerResultPage>(
    `/api/v1/entities/${entityId}/conformance/${encodeURIComponent(key)}/results?${buildQuery({ page, pageSize })}`,
  );
}

/**
 * A person's request that an AUTOMATED record be checked again (2.41.0): no body, `200` with the pending request's
 * instant (the original one when a request was already pending). It stores no result — the runner picks it up.
 */
export async function requestEntityConformanceRecheck(entityId: number, key: string): Promise<ConformanceRecheckResponse> {
  return jsonRequest<ConformanceRecheckResponse>(
    `/api/v1/entities/${entityId}/conformance/${encodeURIComponent(key)}/recheck`,
    { method: "POST" },
  );
}

/** A person's review of an entity against a MANUAL rule (`201` with the stored attestation). */
export async function createEntityConformanceAttestation(
  entityId: number,
  key: string,
  body: ConformanceAttestationRequest,
): Promise<ConformanceAttestation> {
  return jsonRequest<ConformanceAttestation>(attestationsPath(entityId, key), {
    method: "POST",
    body: JSON.stringify(body),
  });
}

/** ADMIN: whether a reset of the rule's revision floors waits for its next push (`resetAt` non-null). */
export async function getConformanceRevisionReset(key: string): Promise<ConformanceRevisionReset> {
  return jsonRequest<ConformanceRevisionReset>(`${ruleBase(key)}/revision-reset`);
}

/**
 * ADMIN (2.45.0): lifts a revision floor of the rule until the next push applies; audited. `floor` (2.89.0) names which one: `RULE`,
 * `WAIVERS` or `BOTH`. Omitted, no body is sent and the server's default (`BOTH`) applies.
 */
export async function resetConformanceRevision(key: string, floor?: ConformanceRevisionFloor): Promise<ConformanceRevisionResetDone> {
  return jsonRequest<ConformanceRevisionResetDone>(`${ruleBase(key)}/revision-reset`, {
    method: "POST",
    ...(floor ? { body: JSON.stringify({ floor }) } : {}),
  });
}

/** ADMIN (2.89.0): withdraws a rule reset that is still waiting for its push (`204`; idempotent). A cleared waiver floor stays cleared. */
export async function cancelConformanceRevisionReset(key: string): Promise<void> {
  return voidRequest(`${ruleBase(key)}/revision-reset`, { method: "DELETE" });
}
