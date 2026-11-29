// Shared typed fixture builders for hand-rolled API response literals in tests. Types come
// from the generated ./schema.ts via the aliases the api modules already export — never
// re-derive a schema path here. Each builder returns a fully-populated object with sensible
// defaults; pass `overrides` to change only what a test cares about.

import type { CatalogFileListItem, CatalogFileResponse } from "../api/catalogFiles";
import type { Blueprint } from "../api/blueprints";
import type { ConversionMapping } from "../api/conversionMappings";
import type { Entity, EntityErrorsReport } from "../api/entities";

const EPOCH = 1_700_000_000_000;

/** The `{items, page, pageSize, total}` list envelope every paged endpoint answers.
 *  `total` defaults to `items.length` — pass it explicitly to simulate a narrower page. */
export function pageOf<T>(
  items: T[],
  overrides: Partial<{ page: number; pageSize: number; total: number }> = {},
): { items: T[]; page: number; pageSize: number; total: number } {
  return {
    items,
    page: overrides.page ?? 1,
    pageSize: overrides.pageSize ?? 20,
    total: overrides.total ?? items.length,
  };
}

/** A `Blueprint` registry row — the Blueprints list/entity-graph-filter shape. */
export function blueprintResponse(overrides: Partial<Blueprint> = {}): Blueprint {
  return {
    id: 1,
    identifier: "service",
    title: "Service",
    schema: { properties: {}, required: [] },
    relations: {},
    mirrorProperties: {},
    calculationProperties: {},
    aggregationProperties: {},
    createdBy: 1,
    creatorName: "Alice Creator",
    creatorDeleted: false,
    createdAt: EPOCH,
    updatedAt: EPOCH,
    system: false,
    lastSyncedAt: 0,
    ...overrides,
  };
}

/** An `Entity` row — a `service` entity with no properties, relations or findings. */
export function entityResponse(overrides: Partial<Entity> = {}): Entity {
  return {
    id: 5,
    blueprint: "service",
    blueprintId: 1,
    identifier: "checkout",
    title: "Checkout",
    properties: {},
    relations: {},
    findings: [],
    createdBy: 1,
    creatorName: "Alice Creator",
    creatorDeleted: false,
    createdAt: EPOCH,
    updatedAt: EPOCH,
    lastSyncedAt: 0,
    ...overrides,
  };
}

/** A `ConversionMapping` registry row — a valid empty-pairs document, no findings, no drift. */
export function conversionMappingResponse(overrides: Partial<ConversionMapping> = {}): ConversionMapping {
  return {
    id: 1,
    name: "Default mapping",
    document: { schemaVersion: 1, apiVersion: "backstage.io/v1alpha1", pairs: [] },
    findings: [],
    drift: [],
    createdBy: 1,
    creatorName: "Alice Creator",
    creatorDeleted: false,
    createdAt: EPOCH,
    updatedAt: EPOCH,
    ...overrides,
  };
}

/** An `EntityErrorsReport` — the Port-world Errors report's `GET /api/v1/entities/errors`
 *  shape (v2.5.0). Defaults to an all-clear report; pass `overrides` for the rows a test
 *  cares about. */
export function entityErrorsReport(overrides: Partial<EntityErrorsReport> = {}): EntityErrorsReport {
  return {
    entities: [],
    blueprints: [],
    savedQueries: [],
    mappings: [],
    rules: [],
    checkedEntities: 0,
    checkedBlueprints: 0,
    checkedSavedQueries: 0,
    checkedMappings: 0,
    checkedRules: 0,
    ...overrides,
  };
}

/** A `CatalogFileListItem` row — the Files list/graph/drawer/history-header shape. */
export function catalogFileListItem(
  overrides: Partial<CatalogFileListItem> = {},
): CatalogFileListItem {
  return {
    id: 1,
    kind: "Component",
    name: "payments-svc",
    namespace: "default",
    title: null,
    type: "service",
    lifecycle: "production",
    owner: null,
    tags: [],
    creatorName: "Alice Creator",
    creatorDeleted: false,
    updatedAt: EPOCH,
    revision: 1,
    sourceUrl: null,
    lastSyncedAt: 0,
    ...overrides,
  };
}

/** A full `CatalogFileResponse` — the editor's `GET /files/{id}` shape. `metadata`/`spec`
 *  overrides merge shallowly onto the defaults rather than replacing the whole sub-object. */
export function catalogFileResponse(
  overrides: Partial<CatalogFileResponse> = {},
): CatalogFileResponse {
  const { metadata, spec, ...rest } = overrides;
  return {
    id: 1,
    kind: "Component",
    metadata: { name: "payments-svc", namespace: "default", ...metadata },
    spec: { type: "service", lifecycle: "production", owner: null, ...spec },
    createdBy: 1,
    creatorName: "Alice Creator",
    creatorDeleted: false,
    createdAt: EPOCH,
    updatedAt: EPOCH,
    revision: 1,
    sourceUrl: null,
    lastSyncedAt: 0,
    ...rest,
  };
}
