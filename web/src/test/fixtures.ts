// Shared typed fixture builders for hand-rolled API response literals in tests. Types come
// from the generated ./schema.ts via the aliases the api modules already export — never
// re-derive a schema path here. Each builder returns a fully-populated object with sensible
// defaults; pass `overrides` to change only what a test cares about.

import type { CatalogFileListItem, CatalogFileResponse } from "../api/catalogFiles";
import type { Blueprint } from "../api/blueprints";
import type {
  ConformanceAttestation,
  ConformanceLatest,
  ConformanceRecord,
  ConformanceRule,
  ConformanceRuleListItem,
  ConformanceRuleSummary,
  ConformanceRunnerResult,
  EntityConformanceRow,
} from "../api/conformance";
import type { ConversionMapping } from "../api/conversionMappings";
import type { Entity, EntityErrorsReport } from "../api/entities";
import type { EntitySource, EntitySourceRemoteState } from "../api/entitySources";
import type { EntityVersion, EntityVersionSummary } from "../api/entityVersions";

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
    lastReviewedAt: EPOCH,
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
    checkedChecks: 0,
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

/** A `ConformanceRuleListItem` — an ACTIVE, healthy ADR rule as the rules list answers it. */
export function conformanceRuleListItem(overrides: Partial<ConformanceRuleListItem> = {}): ConformanceRuleListItem {
  return {
    key: "ADR-0042",
    name: "Services expose a health endpoint",
    status: "ACTIVE",
    url: "https://hammurabi.example/adr/42",
    supersededBy: null,
    scopeHealth: null,
    lastReconciledAt: EPOCH,
    recordCount: 3,
    ...overrides,
  };
}

/** A full `ConformanceRule` — the drill-down header's `GET /conformance/rules/{key}` shape. */
export function conformanceRule(overrides: Partial<ConformanceRule> = {}): ConformanceRule {
  return {
    key: "ADR-0042",
    adrId: 42,
    revision: 1,
    name: "Services expose a health endpoint",
    status: "ACTIVE",
    deleted: false,
    url: "https://hammurabi.example/adr/42",
    supersededBy: null,
    scope: { query: "MATCH (s:service) RETURN s" },
    enforcement: { mode: "AUTOMATED", automated: { checkId: "health", freshnessDays: 30 }, manual: null, complyBy: null },
    overrides: [],
    scopeHealth: null,
    lastReconciledAt: EPOCH,
    ...overrides,
  };
}

/** A `ConformanceRuleSummary` — two entities in scope (one adopting, one unknown), one team. */
export function conformanceSummary(overrides: Partial<ConformanceRuleSummary> = {}): ConformanceRuleSummary {
  return {
    key: "ADR-0042",
    revision: 1,
    scopeHealth: null,
    lastReconciledAt: EPOCH,
    total: 2,
    byStatus: { COMPLIANT: 0, NON_COMPLIANT: 0, ADOPTING: 1, EXEMPT: 0, NOT_APPLICABLE: 0, UNKNOWN: 1, STALE: 0 },
    byTeam: [{ team: "platform", total: 2, byStatus: { ADOPTING: 1, UNKNOWN: 1 } }],
    undetermined: 0,
    ...overrides,
  };
}

/** A `ConformanceRecord` — an ADOPTING entity record; `entity` merges shallowly onto the defaults. */
export function conformanceRecord(overrides: Partial<Omit<ConformanceRecord, "entity">> & { entity?: Partial<ConformanceRecord["entity"]> } = {}): ConformanceRecord {
  const { entity, ...rest } = overrides;
  return {
    entity: { id: 5, blueprint: "service", identifier: "checkout", title: "Checkout", team: "platform", ...entity },
    status: "ADOPTING",
    mode: "AUTOMATED",
    enteredAt: EPOCH,
    latest: null,
    freshUntil: null,
    dueOn: null,
    waiver: null,
    discounted: null,
    ...rest,
  };
}

/** An `EntityConformanceRow` — one rule an entity is in scope of, as the editor's Rules section lists it. */
export function entityConformanceRow(overrides: Partial<EntityConformanceRow> = {}): EntityConformanceRow {
  return {
    key: "ADR-0042",
    name: "Services expose a health endpoint",
    url: "https://hammurabi.example/adr/42",
    status: "ADOPTING",
    mode: "AUTOMATED",
    overridden: false,
    latest: null,
    dueOn: null,
    freshUntil: null,
    message: null,
    recheckRequestedAt: null,
    waiver: null,
    discounted: null,
    ...overrides,
  };
}

/** A `ConformanceLatest` — a passing attestation by Ada, no evidence link. */
export function conformanceLatest(overrides: Partial<ConformanceLatest> = {}): ConformanceLatest {
  return { verdict: "PASS", checkedAt: EPOCH, evidenceUrl: null, reporter: "Ada Reviewer", ...overrides };
}

/** A `ConformanceAttestation` — the history read's row (a `ConformanceLatest` plus its id and note). */
export function conformanceAttestation(overrides: Partial<ConformanceAttestation> = {}): ConformanceAttestation {
  return {
    id: 1,
    note: "Checked the runbook.",
    verdict: "PASS",
    checkedAt: EPOCH,
    evidenceUrl: null,
    reporter: "Ada Reviewer",
    recordClosedAt: null,
    entityDeleted: false,
    ...overrides,
  };
}

/** A `ConformanceRunnerResult` — one row of the runner result history. */
export function conformanceRunnerResult(overrides: Partial<ConformanceRunnerResult> = {}): ConformanceRunnerResult {
  return {
    id: 1,
    verdict: "PASS",
    checkedAt: EPOCH,
    receivedAt: EPOCH + 1_000,
    checkId: "archunit-di",
    runId: "run-1",
    message: null,
    evidenceUrl: null,
    reporter: "ci-archunit",
    discounted: false,
    recordClosedAt: null,
    entityDeleted: false,
    ...overrides,
  };
}

/** An `EntitySource` row (2.63.0) — one never-synced, single-entity location at an address on an unknown host. */
export function entitySourceResponse(overrides: Partial<EntitySource> = {}): EntitySource {
  return {
    key: "a".repeat(64),
    sourceUrl: "https://example.test/catalog/services.json",
    entityCount: 1,
    lastSyncedAt: 0,
    oldestSyncedAt: 0,
    neverSyncedCount: 1,
    reference: { provider: "OTHER", file: false },
    ...overrides,
  };
}

/** An `EntitySourceRemoteState` (2.64.0) — a repository file read a minute ago whose last commit is older than its import. */
export function entitySourceRemoteStateResponse(overrides: Partial<EntitySourceRemoteState> = {}): EntitySourceRemoteState {
  return {
    status: "OK",
    committedAt: Date.now() - 86_400_000,
    revision: "0123456789abcdef0123456789abcdef01234567",
    checkedAt: Date.now() - 60_000,
    retryAt: null,
    change: "UNCHANGED",
    changeBasis: "REVISION",
    ...overrides,
  };
}

/** One timeline row of an entity's versions: version 2, an edit by Alice that changed one field. */
export function entityVersionSummary(overrides: Partial<EntityVersionSummary> = {}): EntityVersionSummary {
  return {
    version: 2,
    createdAt: EPOCH,
    origin: "EDIT",
    changedFields: 1,
    eventId: 40,
    userId: 1,
    userName: "Alice Creator",
    userDeleted: false,
    userServiceAccount: false,
    ...overrides,
  };
}

/** One stored version with its content: the `service` entity "checkout", no properties or relations. */
export function entityVersion(overrides: Partial<EntityVersion> = {}): EntityVersion {
  return {
    ...entityVersionSummary(),
    identifier: "checkout",
    title: "Checkout",
    properties: {},
    relations: {},
    ...overrides,
  };
}
