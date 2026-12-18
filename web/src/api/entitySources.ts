// Source locations API (2.63.0): the distinct `sourceUrl` values the active entities are linked to, one row per address
// (`.claude/docs/port-data-model.md` "Source locations"). Nothing here fetches the address: since 2.64.0 the SERVER may ask
// GitHub's or GitLab's public API when a repository file was last modified (`remote-state`) and records a location as reviewed
// (`review`, V63). A location is addressed by its KEY (the lowercase hex SHA-256 of the exact URL), never by the URL, which may
// carry query-string credentials and would reach trace spans from a path or a query string. Thin wrappers: transport in ./http,
// types from ./schema.

import { ALL_ENTITIES_MAX, ALL_ENTITIES_PAGE_SIZE, listEntities, type Entity, type EntityFinding } from "./entities";
import { buildQuery, jsonRequest } from "./http";
import type { components } from "./schema";

export type EntitySource = components["schemas"]["EntitySource"];
export type EntitySourcePage = components["schemas"]["EntitySourcePage"];
export type EntitySourceRemoteState = components["schemas"]["EntitySourceRemoteState"];

export type ListEntitySourcesQuery = {
  /** Substring of the address (case- and accent-insensitive). */
  q?: string;
  page: number;
  pageSize: number;
  /** `sourceUrl`, `entityCount` or `lastSyncedAt`, "-" prefix for desc; default `sourceUrl`. */
  sort?: string;
};

export async function listEntitySources(query: ListEntitySourcesQuery): Promise<EntitySourcePage> {
  return jsonRequest<EntitySourcePage>(`/api/v1/entity-sources?${buildQuery({ ...query })}`);
}

/** One location by key; a key no active entity hashes to is the typed 404. */
export async function getEntitySource(key: string): Promise<EntitySource> {
  return jsonRequest<EntitySource>(`/api/v1/entity-sources/${encodeURIComponent(key)}`);
}

/**
 * The remote file of a location (2.64.0): its last commit and whether it changed after the import. A provider failure is the
 * state's own `status`, never an HTTP error; `refresh` asks the provider again (at most once per 30 seconds per location — a
 * refresh asked sooner is answered from the server's cache).
 */
export async function getEntitySourceRemoteState(
  key: string,
  refresh = false,
  signal?: AbortSignal,
): Promise<EntitySourceRemoteState> {
  const query = refresh ? "?refresh=true" : "";
  return jsonRequest<EntitySourceRemoteState>(`/api/v1/entity-sources/${encodeURIComponent(key)}/remote-state${query}`, { signal });
}

/**
 * Records the location as reconciled with its file now (2.64.0, V63), against the repository `revision` the file was read at
 * when the client knows it. Called after a clean import from the URL; a single entity's sync never calls it.
 */
export async function reviewEntitySource(key: string, revision?: string): Promise<EntitySource> {
  return jsonRequest<EntitySource>(`/api/v1/entity-sources/${encodeURIComponent(key)}/review`, {
    method: "PUT",
    body: JSON.stringify(revision === undefined ? {} : { revision }),
  });
}

/** The location holds more entities than one export file may (`ALL_ENTITIES_MAX`): nothing is produced rather than a partial file. */
export class SourceExportTooLargeError extends Error {
  readonly total: number;
  constructor(total: number) {
    super(`A source location export is limited to ${ALL_ENTITIES_MAX} entities (this one has ${total})`);
    this.name = "SourceExportTooLargeError";
    this.total = total;
  }
}

/** The location changed while its pages were being read, so the pooled rows may miss or repeat an entity. */
export class SourceExportChangedError extends Error {
  constructor() {
    super("The source location changed while it was being exported");
    this.name = "SourceExportChangedError";
  }
}

/**
 * Every active entity linked to the location (the pool loop of `listAllEntities`, over the `sourceKey` filter), for the
 * client-side Export JSON. It REFUSES instead of truncating: a total above `ALL_ENTITIES_MAX` throws
 * `SourceExportTooLargeError`. Each page is its own read, so a row added or removed in between shifts the later pages: a total
 * that moves, a repeated row or a short pool throws `SourceExportChangedError` rather than yield a file with a hole.
 */
export async function listAllEntitiesOfSource(key: string): Promise<Entity[]> {
  const items = new Map<number, Entity>();
  let expected: number | null = null;
  for (let page = 1; ; page += 1) {
    const result = await listEntities({ sourceKey: key, page, pageSize: ALL_ENTITIES_PAGE_SIZE, sort: "identifier" });
    if (result.total > ALL_ENTITIES_MAX) throw new SourceExportTooLargeError(result.total);
    expected ??= result.total;
    for (const entity of result.items) {
      if (items.has(entity.id)) throw new SourceExportChangedError();
      items.set(entity.id, entity);
    }
    const complete = items.size === expected;
    if (result.total !== expected || items.size > expected || (result.items.length === 0 && !complete)) {
      throw new SourceExportChangedError();
    }
    if (complete) return [...items.values()];
  }
}

// -- Smart sync of one location (2.65.0). LOCAL types for the server contract (`POST …/{key}/sync/check` and `POST …/{key}/sync`)
// until the generated schema carries them; the key rides the path, the address never does.

export type EntitySourceSyncStatus =
  | "AMBIGUOUS"
  | "INVALID"
  | "DUPLICATE"
  | "IN_SYNC"
  | "REMOTE_CHANGED"
  | "LOCAL_CHANGED"
  | "CONFLICT"
  | "CONVERGED"
  | "UNTRACKED_SAME"
  | "UNTRACKED_DIFFERENT"
  | "NEW"
  | "MISSING"
  | "UNLINKED"
  | "LINKED_ELSEWHERE"
  | "STALE";

/** One row of the check: a document of the file (`index`, its position among the documents sent) or a linked entity the file no longer names. */
export type EntitySourceSyncCheckRow = {
  index?: number;
  id?: number;
  blueprint?: string;
  identifier?: string;
  status: EntitySourceSyncStatus;
  updatedAt?: number;
  linkedSourceUrl?: string;
  sameContent?: boolean;
  order?: number;
  message?: string;
  findings?: EntityFinding[];
};

export type EntitySourceSyncCheckResponse = { rows: EntitySourceSyncCheckRow[] };

type EntitySourceSyncAction = "TAKE_REMOTE" | "CREATE" | "KEEP_LOCAL" | "UNLINK" | "DELETE";

export type EntitySourceSyncApplyRow = {
  action: EntitySourceSyncAction;
  /** The file's document: written by TAKE_REMOTE and CREATE, recorded as the declined copy by KEEP_LOCAL. */
  document?: Record<string, unknown>;
  id?: number;
  /** The stamp the check returned: a changed entity comes back STALE instead of being overwritten. */
  expectedUpdatedAt?: number;
};

export type EntitySourceSyncResultStatus =
  | "CREATED"
  | "UPDATED"
  | "KEPT"
  | "UNLINKED"
  | "DELETED"
  | "UNCHANGED"
  | "INVALID"
  | "STALE"
  | "REFERENCED"
  | "CONFLICT"
  | "ERROR";

export type EntitySourceSyncResult = {
  /** The position in the request. */
  index: number;
  id?: number;
  blueprint?: string;
  identifier?: string;
  status: EntitySourceSyncResultStatus;
  message?: string;
  findings?: EntityFinding[];
  /** `blueprint/identifier` of the entities that still point at a REFERENCED one. */
  referrers?: string[];
};

export type EntitySourceSyncApplyResponse = { syncId: string; rows: EntitySourceSyncResult[] };

/** The most documents one check takes, and the most rows one apply takes. */
export const SOURCE_SYNC_MAX_DOCUMENTS = 2000;
export const SOURCE_SYNC_APPLY_CHUNK = 200;

/** Classifies the file's entity documents against what the location holds. Nothing is written; no document comes back. */
export async function checkEntitySourceSync(key: string, documents: readonly Record<string, unknown>[]): Promise<EntitySourceSyncCheckResponse> {
  return jsonRequest<EntitySourceSyncCheckResponse>(`/api/v1/entity-sources/${encodeURIComponent(key)}/sync/check`, {
    method: "POST",
    body: JSON.stringify({ documents }),
  });
}

/** Applies the user's decisions (1 to 200 rows). The result rows carry the request position as `index`. */
export async function applyEntitySourceSync(
  key: string,
  rows: readonly EntitySourceSyncApplyRow[],
): Promise<EntitySourceSyncApplyResponse> {
  return jsonRequest<EntitySourceSyncApplyResponse>(`/api/v1/entity-sources/${encodeURIComponent(key)}/sync`, {
    method: "POST",
    body: JSON.stringify({ rows }),
  });
}
