// Entity versions API (2.70.0) — the stored states of one entity, read through three endpoints:
// the timeline (summaries without content), one version with its content, and an ADMIN's
// permanent delete of one old version. The comparison of two versions is the SPA's own work
// (`utils/entityVersionDiff.ts`); there is no server-side diff. Thin endpoint wrappers:
// transport (authedFetch/ApiError) in ./http, types from ./schema.

import { buildQuery, jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

export type EntityVersionSummary = components["schemas"]["EntityVersionSummary"];
export type EntityVersion = components["schemas"]["EntityVersion"];
type EntityVersionPage = components["schemas"]["EntityVersionPage"];

/** The server's own page ceiling (the shared `pageSize` maximum), and the most versions an entity keeps (`ENTITY_VERSIONS_KEPT` ≤ 100). */
const VERSIONS_PAGE_SIZE = 100;
/** Bounds the pooling loop even against a server that keeps answering full pages. */
const MAX_VERSION_PAGES = 5;

/** One page of an entity's stored versions, newest first (server-ordered: `version` descending). */
async function listEntityVersions(id: number, page: number, pageSize: number): Promise<EntityVersionPage> {
  return jsonRequest<EntityVersionPage>(`/api/v1/entities/${id}/versions?${buildQuery({ page, pageSize })}`);
}

/**
 * Every stored version of an entity, newest first. The server keeps at most 100 per entity, so
 * this is one request in practice; it loops while the answer is short of `total` (the
 * `listAllEntities` idiom) so a larger setting never silently truncates the timeline.
 */
export async function listAllEntityVersions(id: number): Promise<EntityVersionSummary[]> {
  const items: EntityVersionSummary[] = [];
  for (let page = 1; page <= MAX_VERSION_PAGES; page++) {
    const answer = await listEntityVersions(id, page, VERSIONS_PAGE_SIZE);
    items.push(...answer.items);
    if (answer.items.length === 0 || items.length >= answer.total) break;
  }
  return items;
}

/**
 * Every stored version of an entity with ONE field's value in each (2.71.0, `GET …/versions?field=`), newest first: the server
 * projects the field inside the database, at most 2,000 characters per version, and marks a longer value `fieldValueOmitted`.
 * Pooled like [listAllEntityVersions]; `field` is `identifier`, `title`, `icon`, `team`, `properties.<id>` or `relations.<id>`.
 */
export async function listAllEntityFieldHistory(id: number, field: string): Promise<EntityVersionSummary[]> {
  const items: EntityVersionSummary[] = [];
  for (let page = 1; page <= MAX_VERSION_PAGES; page++) {
    const answer = await jsonRequest<EntityVersionPage>(
      `/api/v1/entities/${id}/versions?${buildQuery({ page, pageSize: VERSIONS_PAGE_SIZE, field })}`,
    );
    items.push(...answer.items);
    if (answer.items.length === 0 || items.length >= answer.total) break;
  }
  return items;
}

/** One stored version with its content (stored properties and relations only — never computed values). */
export async function getEntityVersion(id: number, version: number): Promise<EntityVersion> {
  return jsonRequest<EntityVersion>(`/api/v1/entities/${id}/versions/${version}`);
}

/** ADMIN only: permanently removes one OLD version (the newest answers 409). 204 once, then 404. */
export async function deleteEntityVersion(id: number, version: number): Promise<void> {
  await voidRequest(`/api/v1/entities/${id}/versions/${version}`, { method: "DELETE" });
}

/** What restoring a version would do now (2.78.0): the content it would store and why it would be refused. Nothing is written. */
export type EntityRestoreCheck = components["schemas"]["EntityRestoreCheckResponse"];

export async function checkEntityRestore(id: number, version: number): Promise<EntityRestoreCheck> {
  return jsonRequest<EntityRestoreCheck>(`/api/v1/entities/${id}/versions/${version}/restore`);
}

/**
 * Makes an old version's content current again, as a NEW version on top. `expectedUpdatedAt` is the check's `updatedAt`: an entity
 * changed since answers 409. Resolves to the new version's number, or undefined when the entity already held the content.
 */
export async function restoreEntityVersion(id: number, version: number, expectedUpdatedAt: number): Promise<number | undefined> {
  const answer = await jsonRequest<components["schemas"]["EntityRestoreResponse"]>(
    `/api/v1/entities/${id}/versions/${version}/restore`,
    { method: "POST", body: JSON.stringify({ expectedUpdatedAt }) },
  );
  return answer.version;
}
