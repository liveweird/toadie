// Source locations API (2.63.0): the distinct `sourceUrl` values the active entities are linked to, one row per address
// (`.claude/docs/port-data-model.md` "Source locations"). Read-only — nothing here writes, fetches the address or calls
// GitHub/GitLab. A location is addressed by its KEY (the lowercase hex SHA-256 of the exact URL), never by the URL, which may
// carry query-string credentials and would reach trace spans from a path or a query string. Thin wrappers: transport in ./http,
// types from ./schema.

import { ALL_ENTITIES_MAX, ALL_ENTITIES_PAGE_SIZE, listEntities, type Entity } from "./entities";
import { buildQuery, jsonRequest } from "./http";
import type { components } from "./schema";

export type EntitySource = components["schemas"]["EntitySource"];
export type EntitySourcePage = components["schemas"]["EntitySourcePage"];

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

/** The location holds more entities than one export file may (`ALL_ENTITIES_MAX`): nothing is produced rather than a partial file. */
export class SourceExportTooLargeError extends Error {
  readonly total: number;
  constructor(total: number) {
    super(`A source location export is limited to ${ALL_ENTITIES_MAX} entities (this one has ${total})`);
    this.name = "SourceExportTooLargeError";
    this.total = total;
  }
}

/**
 * Every active entity linked to the location (the pool loop of `listAllEntities`, over the `sourceKey` filter), for the
 * client-side Export JSON. It REFUSES instead of truncating: a total above `ALL_ENTITIES_MAX` — on the first page or on any
 * later one, should the location grow while it pages — throws `SourceExportTooLargeError` before any file is built, so an
 * export is always the whole location.
 */
export async function listAllEntitiesOfSource(key: string): Promise<Entity[]> {
  const items: Entity[] = [];
  for (let page = 1; ; page += 1) {
    const result = await listEntities({ sourceKey: key, page, pageSize: ALL_ENTITIES_PAGE_SIZE, sort: "identifier" });
    if (result.total > ALL_ENTITIES_MAX) throw new SourceExportTooLargeError(result.total);
    items.push(...result.items);
    if (items.length >= result.total || result.items.length === 0) return items;
  }
}
