// Entities API (Port migration phase 2, v1.24.0) — instances of a blueprint: every entity
// belongs to one blueprint, carries `properties` typed by that blueprint's schema, and
// `relations` naming other entities of the target blueprints. Any authenticated user may
// mutate (a shared workspace, like catalog files — no admin gate anywhere in this feature).
// Thin endpoint wrappers: transport (authedFetch/ApiError) in ./http, types from ./schema.

import { ApiError, buildQuery, jsonRequest, voidRequest } from "./http";
import type { EntityReviewStatus } from "./entityReview";
import type { components, paths } from "./schema";

export type Entity =
  paths["/api/v1/entities"]["get"]["responses"]["200"]["content"]["application/json"]["items"][number];
export type EntityBody = paths["/api/v1/entities"]["post"]["requestBody"]["content"]["application/json"];
export type EntityPage = paths["/api/v1/entities"]["get"]["responses"]["200"]["content"]["application/json"];
export type EntityFinding = Entity["findings"][number];

export type ListEntitiesQuery = {
  /** Equality filter on the blueprint identifier; an unknown identifier answers 200 empty. */
  blueprint?: string;
  /** Phase 4 ownership: case-insensitive match against the entity's EFFECTIVE team, or the
   *  row itself being the `_team` entity named by this value. Blank/absent is no filter. */
  team?: string;
  /** Substring over identifier OR title. */
  q?: string;
  /** Exact, case-insensitive match against the entity identifier (2.44.0) — with `blueprint`,
   *  one entity's identity. */
  identifier?: string;
  /** The entities linked to ONE source location (2.63.0) — the location's key (`api/entitySources.ts`), 64 lowercase hex
   *  digits, never the URL. */
  sourceKey?: string;
  /** The entities whose review status (2.72.0) is ANY of these, against the thresholds in force —
   *  the server computes it; the client never compares a date. Empty/absent = no filter. */
  reviewStatus?: readonly EntityReviewStatus[];
  page: number;
  pageSize: number;
  /** Whitelist identifier/title/updatedAt/lastSyncedAt/lastReviewedAt, "-" prefix for desc; default identifier. */
  sort?: string;
};

export async function listEntities(q: ListEntitiesQuery): Promise<EntityPage> {
  const params = buildQuery({
    blueprint: q.blueprint,
    team: q.team,
    q: q.q,
    identifier: q.identifier,
    sourceKey: q.sourceKey,
    reviewStatus: q.reviewStatus,
    page: q.page,
    pageSize: q.pageSize,
    sort: q.sort,
  });
  return jsonRequest<EntityPage>(`/api/v1/entities?${params}`);
}

/**
 * The entity at an identity (2.44.0) — what an entity page's address (`/entities/<blueprint>/<identifier>`)
 * names. `null` when nothing matches: an unknown blueprint, a deleted entity and a changed identifier
 * all answer an empty page, never a 404.
 */
export async function findEntity(blueprint: string, identifier: string): Promise<Entity | null> {
  const page = await listEntities({ blueprint, identifier, page: 1, pageSize: 1 });
  return page.items[0] ?? null;
}

export const ALL_ENTITIES_PAGE_SIZE = 100;
/** No team filter or export needs more than this many rows — the server's
 *  MAX_ENTITIES_PER_BLUEPRINT cap (see `.claude/docs/persistence.md`); pooling stops early
 *  regardless of a larger stored total. A location's export (`api/entitySources.ts`) refuses
 *  above it rather than stop early. */
export const ALL_ENTITIES_MAX = 2000;

export type ListAllEntitiesQuery = { blueprint: string; team?: string; q?: string };

/**
 * Every active entity of one blueprint (optionally team/q-filtered), paging until the server
 * total is reached (the `listAllCatalogFiles`/`useEntityOptions` pool-loop idiom — there is no
 * dedicated options endpoint). Shared by the Team filters' pool (`useEntityOptions`) and the
 * Entities page's JSON export (`utils/ontologyExport.ts`); the entity editor's reference
 * pickers no longer pool (2.50.0, `useEntityOptionSearch`).
 */
export async function listAllEntities(query: ListAllEntitiesQuery): Promise<Entity[]> {
  const items: Entity[] = [];
  let page = 1;
  for (;;) {
    const result = await listEntities({ ...query, page, pageSize: ALL_ENTITIES_PAGE_SIZE, sort: "identifier" });
    items.push(...result.items);
    if (items.length >= result.total || result.items.length === 0 || items.length >= ALL_ENTITIES_MAX) {
      return items.slice(0, ALL_ENTITIES_MAX);
    }
    page += 1;
  }
}

/**
 * A create/replace `400`'s `findings` list (`EntityInvalidProblem`), read DEFENSIVELY off the
 * problem body via `ApiError`'s own public `body` field — the sanctioned access `ApiError`
 * offers beyond its typed `detail`/`instance` getters, since `findings` is specific to this
 * one response shape rather than a generic RFC 7807 member. Any other 400 (an unknown
 * blueprint, a malformed body) or non-400/network error answers an empty array, same as "no
 * findings to paint" — never throws.
 */
export function entitySaveFindings(err: unknown): EntityFinding[] {
  if (!(err instanceof ApiError) || err.status !== 400) return [];
  const body = err.body as { findings?: unknown } | null;
  return Array.isArray(body?.findings) ? (body.findings as EntityFinding[]) : [];
}

export async function getEntity(id: number): Promise<Entity> {
  return jsonRequest<Entity>(`/api/v1/entities/${id}`);
}

export async function createEntity(body: EntityBody): Promise<Entity> {
  return jsonRequest<Entity>("/api/v1/entities", { method: "POST", body: JSON.stringify(body) });
}

export async function updateEntity(id: number, body: EntityBody): Promise<void> {
  await voidRequest(`/api/v1/entities/${id}`, { method: "PUT", body: JSON.stringify(body) });
}

export async function deleteEntity(id: number): Promise<void> {
  await voidRequest(`/api/v1/entities/${id}`, { method: "DELETE" });
}

// -- Entity graph (Port migration phase 3, v1.25.0) --------------------------------------
// GET /api/v1/entities/graph?blueprint=<repeated>&q= — the rendered-together view over
// entities: nodes are shown entities (blueprint/search filtered), edges are relation values
// with both ends shown (the catalog graph's rule); `hierarchies` lists the hierarchy ids whose
// entry in the source blueprint's `hierarchyRelations` is this edge's relation. Node id grammar: `"<blueprint>|<identifier>"`.

export type EntityGraph =
  paths["/api/v1/entities/graph"]["get"]["responses"]["200"]["content"]["application/json"];
export type EntityGraphNode = EntityGraph["nodes"][number];
export type EntityGraphEdge = EntityGraph["edges"][number];

export type GetEntityGraphQuery = {
  /** Any-of over blueprint identifiers; an unknown identifier folds to an empty graph. */
  blueprints?: readonly string[];
  /** Same EFFECTIVE-team/self-`_team`-match rule as the list's `team` filter — keeps a
   *  team-filtered graph showing that team's own node and its ownership edges. */
  team?: string;
  /** Substring over identifier OR title. */
  q?: string;
  /** An entity query (phase 7, v2.0.0 — `.claude/docs/entity-query-language.md`), narrowing
   *  the shown set to the entities its `RETURN` variables bind to, intersected with the other
   *  filters. Blank/absent = no query. A refused query is the `EntityQueryInvalid` `400`. */
  query?: string;
  /** The entities whose review status (2.73.0) is ANY of these, decided by the server against the
   *  thresholds in force — the bulk page's carried filter. Empty/absent = no filter. */
  reviewStatus?: readonly EntityReviewStatus[];
};

export async function getEntityGraph(query: GetEntityGraphQuery = {}): Promise<EntityGraph> {
  const params = buildQuery({
    blueprint: query.blueprints,
    team: query.team,
    q: query.q,
    query: query.query,
    reviewStatus: query.reviewStatus,
  });
  return jsonRequest<EntityGraph>(`/api/v1/entities/graph${params ? `?${params}` : ""}`);
}

// -- Entity errors report (Port migration phase 8, v2.5.0 — `catalog/Errors.kt`'s Port-world
// twin) --------------------------------------------------------------------------------------
// GET /api/v1/entities/errors: a workspace-wide sweep over the active entity/blueprint/saved-
// query registries — stale entities, unresolved ownership, broken saved queries, and
// computed-property health, unpaged and never audited. `blueprint`/`q`/`team` narrow entity
// AND blueprint rows the same way the graph's filters narrow SHOWN nodes; saved queries are
// never narrowed (the caller's own + everyone's PUBLIC).

export type EntityErrorsReport =
  paths["/api/v1/entities/errors"]["get"]["responses"]["200"]["content"]["application/json"];
export type EntityErrorRow = EntityErrorsReport["entities"][number];
export type BlueprintErrorRow = EntityErrorsReport["blueprints"][number];
export type SavedQueryErrorRow = EntityErrorsReport["savedQueries"][number];
export type MappingErrorRow = EntityErrorsReport["mappings"][number];
export type RuleErrorRow = EntityErrorsReport["rules"][number];
/** A row's structured shared repository address (2.68.0): the address, up to three other holders, a count beyond them. */
export type SharedRepositoryRef = NonNullable<EntityErrorRow["sharedRepository"]>;

export type EntityErrorsQuery = Pick<GetEntityGraphQuery, "blueprints" | "team" | "q" | "reviewStatus">;

export async function getEntityErrors(query: EntityErrorsQuery = {}): Promise<EntityErrorsReport> {
  const params = buildQuery({
    blueprint: query.blueprints,
    team: query.team,
    q: query.q,
    reviewStatus: query.reviewStatus,
  });
  return jsonRequest<EntityErrorsReport>(`/api/v1/entities/errors${params ? `?${params}` : ""}`);
}

// -- Entity query check (phase 7, v2.0.0 — `.claude/docs/entity-query-language.md`) ----------
// POST /api/v1/entities/query/check: the editor's live diagnostics — parse + validate `query`
// against the current active blueprints/hierarchies without evaluating it, so the two
// evaluation-time codes (DEADLINE_EXCEEDED, BINDING_LIMIT) never appear here.

export type EntityQueryCheckResponse =
  paths["/api/v1/entities/query/check"]["post"]["responses"]["200"]["content"]["application/json"];
export type EntityQueryDiagnostic = EntityQueryCheckResponse["diagnostics"][number];

export async function checkEntityQuery(query: string): Promise<EntityQueryCheckResponse> {
  return jsonRequest<EntityQueryCheckResponse>("/api/v1/entities/query/check", {
    method: "POST",
    body: JSON.stringify({ query }),
  });
}

// -- Bulk import (Phase 6, v1.28.0 — .claude/docs/port-data-model.md "Import and export") ---
// POST /api/v1/entities/import(/check): per-row report-and-skip over a batch of Port-shaped
// entity documents, any-authenticated (no admin gate — the shared-workspace rule). The dry-run
// shares the row shape.

export type EntityImportResponse =
  paths["/api/v1/entities/import"]["post"]["responses"]["200"]["content"]["application/json"];

/** One per-document write-version expectation (2.29.0): `index` into the chunk's `documents`,
 *  `updatedAt` the stored counterpart's token from the conversion (0 = expect none). */
export type ExpectedEntityState = components["schemas"]["ExpectedEntityState"];

async function postEntityImportBatch(
  path: "import" | "import/check",
  documents: Record<string, unknown>[],
  replaceExisting: boolean,
  sourceUrl?: string,
  expected?: ExpectedEntityState[],
): Promise<EntityImportResponse> {
  return jsonRequest<EntityImportResponse>(`/api/v1/entities/${path}`, {
    method: "POST",
    // `expected` rides the wire only when non-empty, so a plain import's body is unchanged.
    body: JSON.stringify({ documents, replaceExisting, sourceUrl, expected: expected?.length ? expected : undefined }),
  });
}

/**
 * `sourceUrl` (2.9.0, the fetch-from-URL import flow, one level down from
 * `importCatalogFiles`): every CREATED/UPDATED row gets it as its source reference AND starts
 * synced. Omit for pasted/uploaded batches. `expected` (2.29.0, a conversion's guard) refuses a
 * document whose stored counterpart no longer carries the write-version it was converted over.
 */
export async function importEntities(
  documents: Record<string, unknown>[],
  replaceExisting: boolean,
  sourceUrl?: string,
  expected?: ExpectedEntityState[],
): Promise<EntityImportResponse> {
  return postEntityImportBatch("import", documents, replaceExisting, sourceUrl, expected);
}

/** The dry-run: identical row shape, nothing stored or audited. `sourceUrl` is validated exactly
 *  as `importEntities` validates it (an invalid one is the same 400) but never fetched or stamped. */
export async function checkEntityImport(
  documents: Record<string, unknown>[],
  replaceExisting: boolean,
  sourceUrl?: string,
  expected?: ExpectedEntityState[],
): Promise<EntityImportResponse> {
  return postEntityImportBatch("import/check", documents, replaceExisting, sourceUrl, expected);
}

// -- Bulk change (2.38.0 — .claude/docs/port-data-model.md "Bulk change") -----------------------
// POST /api/v1/entities/bulk-change(/check): ONE operation on ONE field of up to 200 entities of
// ONE blueprint, report-and-skip per row (any authenticated user, no admin gate). The dry-run
// shares the row shape; the real run mints a `bulkId` that only history events and audit lines
// carry — there is no bulk log.

export type EntityBulkChangeRequest = components["schemas"]["EntityBulkChangeRequest"];
export type EntityBulkChangeResponse = components["schemas"]["EntityBulkChangeResponse"];
export type EntityBulkResult = components["schemas"]["EntityBulkResult"];
export type EntityBulkStatus = components["schemas"]["EntityBulkStatus"];
export type EntityBulkOperation = EntityBulkChangeRequest["operation"];

/** The server's per-REQUEST cap on targets (`MAX_IMPORT_DOCUMENTS`): the chunk size of a bulk run, not a limit on the selection (2.85.0). */
export const MAX_BULK_CHANGE_ENTITIES = 200;

/** The dry-run: identical request rules and per-row classification, nothing stored or audited. */
export async function checkEntityBulkChange(body: EntityBulkChangeRequest): Promise<EntityBulkChangeResponse> {
  return jsonRequest<EntityBulkChangeResponse>("/api/v1/entities/bulk-change/check", {
    method: "POST",
    body: JSON.stringify(body),
  });
}

/** The real run: each changed entity is an ordinary strict write with its own history event. */
export async function applyEntityBulkChange(body: EntityBulkChangeRequest): Promise<EntityBulkChangeResponse> {
  return jsonRequest<EntityBulkChangeResponse>("/api/v1/entities/bulk-change", {
    method: "POST",
    body: JSON.stringify(body),
  });
}

export type EntityBulkStaleFieldsResponse = components["schemas"]["EntityBulkStaleFieldsResponse"];
export type EntityBulkStaleField = components["schemas"]["EntityBulkStaleField"];

/** The keys the selected entities of [blueprint] still store that it no longer declares (2.46.0) — each
 *  a valid `field` of a CLEAR; names and counts only. A pure read, any authenticated user. */
export async function fetchEntityBulkStaleFields(
  blueprint: string,
  entities: readonly number[],
): Promise<EntityBulkStaleFieldsResponse> {
  return jsonRequest<EntityBulkStaleFieldsResponse>("/api/v1/entities/bulk-change/stale-fields", {
    method: "POST",
    body: JSON.stringify({ blueprint, entities }),
  });
}

// -- Source references & HTTP re-sync (2.9.0) — the `api/catalogFiles.ts` twin, one level
// down: `POST /api/v1/entities/fetch` (SSRF-guarded, the shared `infra/fetch/UrlFetcher`) and
// `GET`/`POST /api/v1/entities/{id}/sync`. Unlike the catalog's repo sync, the entity sync
// NEVER waives: a fetched copy failing `entityFindings` is refused outright (`400`, the same
// `EntityInvalidProblem` a strict create/replace would answer).

export type EntitySyncState =
  paths["/api/v1/entities/{id}/sync"]["get"]["responses"]["200"]["content"]["application/json"];

export type FetchEntityUrlResult =
  paths["/api/v1/entities/fetch"]["post"]["responses"]["200"]["content"]["application/json"];

/** Server-side fetch of a URL (SSRF-guarded); returns the raw text — a catalog-info.yaml or a
 *  Port entity JSON document, parsing stays a client concern. The shared fetcher behind
 *  `POST /files/fetch`, one connection pool for both. */
export async function fetchEntityUrl(url: string): Promise<FetchEntityUrlResult> {
  return jsonRequest<FetchEntityUrlResult>("/api/v1/entities/fetch", {
    method: "POST",
    body: JSON.stringify({ url }),
  });
}

/** The entity's sync state: source URL, last-sync stamp, and the baseline document. */
export async function getEntitySyncState(id: number): Promise<EntitySyncState> {
  return jsonRequest<EntitySyncState>(`/api/v1/entities/${id}/sync`);
}

/**
 * The HTTP→DB sync: overwrites the stored document with `document` (the parsed remote copy)
 * and stamps the sync state. No waiver — a submitted document failing `entityFindings` is a
 * `400` carrying the full `findings` list, exactly like a strict create/replace.
 */
export async function syncEntity(id: number, document: EntityBody, expectedSourceUrl: string): Promise<void> {
  await voidRequest(`/api/v1/entities/${id}/sync`, {
    method: "POST",
    body: JSON.stringify({ document, expectedSourceUrl }),
  });
}

export type EntityEventPage =
  paths["/api/v1/entities/{id}/events"]["get"]["responses"]["200"]["content"]["application/json"];
export type EntityEvent = EntityEventPage["items"][number];

/**
 * The entity's change history, newest first (server-ordered — never re-sort it client-side).
 * Structural rows: the SPA renders `type` + `params` in the viewer's language.
 */
export async function listEntityEvents(id: number, page: number, pageSize: number): Promise<EntityEventPage> {
  return jsonRequest<EntityEventPage>(`/api/v1/entities/${id}/events?${buildQuery({ page, pageSize })}`);
}

type EventRedactionCheck =
  paths["/api/v1/entities/{id}/events/{eventId}/redact"]["get"]["responses"]["200"]["content"]["application/json"];
type EventRedactionRequest =
  paths["/api/v1/entities/{id}/events/{eventId}/redact"]["post"]["requestBody"]["content"]["application/json"];
type EventRedactionResult =
  paths["/api/v1/entities/{id}/events/{eventId}/redact"]["post"]["responses"]["200"]["content"]["application/json"];

/** ADMIN: how many OTHER history entries of the entity hold values for the fields this one names. */
export async function countRelatedEvents(id: number, eventId: number): Promise<number> {
  return (await jsonRequest<EventRedactionCheck>(`/api/v1/entities/${id}/events/${eventId}/redact`)).relatedEvents;
}

/** ADMIN: permanently removes the values the entry recorded (and its related entries'); answers how many entries lost theirs. */
export async function redactEntityEvent(id: number, eventId: number, includeRelated: boolean): Promise<number> {
  const body: EventRedactionRequest = { includeRelated };
  const result = await jsonRequest<EventRedactionResult>(`/api/v1/entities/${id}/events/${eventId}/redact`, {
    method: "POST",
    body: JSON.stringify(body),
  });
  return result.redactedEvents;
}
