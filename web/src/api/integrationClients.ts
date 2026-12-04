// Integration clients API — admin key management for the GraphQL integration API and its
// scoped MCP tools (read = GraphQL + MCP read tools; write = additionally MCP entity writes).
// Thin endpoint wrappers: transport and session-bound refresh live in ./http.

import { buildQuery, jsonRequest, voidRequest } from "./http";
import type { paths } from "./schema";

export type IntegrationClientPage =
  paths["/api/v1/integration-clients"]["get"]["responses"]["200"]["content"]["application/json"];
export type IntegrationClient = IntegrationClientPage["items"][number];
export type IntegrationClientCreated =
  paths["/api/v1/integration-clients"]["post"]["responses"]["201"]["content"]["application/json"];
type IntegrationClientCreateBody =
  paths["/api/v1/integration-clients"]["post"]["requestBody"]["content"]["application/json"];
export type IntegrationScope = NonNullable<IntegrationClientCreateBody["scope"]>;

export async function listIntegrationClients(page: number, pageSize: number): Promise<IntegrationClientPage> {
  const query = buildQuery({ page, pageSize });
  return jsonRequest<IntegrationClientPage>(`/api/v1/integration-clients?${query}`);
}

/** `checkIds` is required (1-50) for a `report` key and refused for any other scope: pass it for `report` only. */
export async function createIntegrationClient(
  name: string,
  scope: IntegrationScope,
  checkIds?: string[],
): Promise<IntegrationClientCreated> {
  const body: IntegrationClientCreateBody = checkIds === undefined ? { name, scope } : { name, scope, checkIds };
  return jsonRequest<IntegrationClientCreated>("/api/v1/integration-clients", {
    method: "POST",
    body: JSON.stringify(body),
  });
}

export async function revokeIntegrationClient(id: number): Promise<void> {
  await voidRequest(`/api/v1/integration-clients/${id}/revoke`, { method: "POST" });
}

/** Replaces a live `report` key's check ids (2.45.0); binding an unrestricted key is the same call. */
export async function setIntegrationClientCheckIds(id: number, checkIds: string[]): Promise<IntegrationClient> {
  const body: paths["/api/v1/integration-clients/{id}/check-ids"]["put"]["requestBody"]["content"]["application/json"] = { checkIds };
  return jsonRequest<IntegrationClient>(`/api/v1/integration-clients/${id}/check-ids`, {
    method: "PUT",
    body: JSON.stringify(body),
  });
}

/** Discounts (true) or counts again (false) a `report` key's results (2.45.0); valid on a revoked key too. */
export async function setIntegrationClientResultsDiscount(id: number, discounted: boolean): Promise<IntegrationClient> {
  const body: paths["/api/v1/integration-clients/{id}/results-discount"]["put"]["requestBody"]["content"]["application/json"] = { discounted };
  return jsonRequest<IntegrationClient>(`/api/v1/integration-clients/${id}/results-discount`, {
    method: "PUT",
    body: JSON.stringify(body),
  });
}
