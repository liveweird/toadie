# ADR conformance (2.39.0 and on)

Toadie records which entities an architecture decision (ADR) applies to. **Hammurabi** (the ADR tool) owns the decision, its
lifecycle and its approvals; **Toadie** owns the assets. Hammurabi pushes a *rule* — a scope query plus an enforcement mode —
through a machine surface under `/integration/conformance/v1`; Toadie evaluates each ACTIVE rule's scope over the entity workspace
and keeps a *record* per entity that is in scope. Phase 1 (this release, "Applicability") is the rule mirror, the scope preview
and the record tables; the reconciler, the status derivation, the results, the waivers and the people endpoints arrive in later
releases. The shared design is the `ADR-CONFORMANCE-DESIGN.md` of the repository root (untracked, owned by the maintainer); this
page is the canonical home of what Toadie actually does. The wire shapes are pinned by the fixtures under
`server/src/test/resources/conformance-contract/v1/` (`ConformanceContractFixturesTest`).

## Enabling it

Off by default. `CONFORMANCE_ENABLED=true` registers the machine routes; it needs `INTEGRATION_ENABLED=true` as well (the routes
live in the integration module, behind its per-IP bucket, per-key allowance and admission limit). While either flag is false the
paths do not exist — the integration catch-all answers `404`; `CONFORMANCE_ENABLED=true` with the integration API off logs one boot
WARN saying the conformance routes are inactive. `conformance.*` is validated on EVERY boot, enabled or not
(`ConformanceConfig.kt`): `reconcileIntervalSeconds` 60..86400 (default 900, `CONFORMANCE_RECONCILE_INTERVAL_SECONDS`) and
`maxScope` 1..10000 (default 5000, `CONFORMANCE_MAX_SCOPE`; read by the reconciler of the next phase) and `maxRules` 1..10000 (default 1000,
`CONFORMANCE_MAX_RULES`; see "The mirror").

## Keys

- **Applies when:** a caller uses `/integration/conformance/v1/*`.
- **Requirement:** the key's scope is `rules` (Hammurabi's, one per deployment). Authentication comes first (the per-key allowance
  included), then `requireIntegrationScope`, then the admission permit and the body: a key of another scope is `403` whatever it
  sends, audited as `integration.scope_denied` with `surface=conformance`. A `rules` key is `403` on GraphQL and MCP (every
  surface now states the scopes it admits). `report` is the runner scope of a later phase: it can be minted through the API and
  stored, and admits nothing yet. Both new scopes need a paired service account like `write` (V42's CHECK covers them).
- **What a `rules` key can read:** through the scope preview it can read identifiers, titles and primary teams of entities across the
  whole workspace (the sample and the per-blueprint and per-team counts), and a `WHERE` predicate acts as a yes/no oracle on any stored
  property (a count of 0 or not). That is a strict subset of what a `read` key gets from GraphQL, which returns whole documents; it
  is why the key is Hammurabi's alone and the scope is its own value rather than a flag on `read`. The preview's evaluation is bounded
  like every query read (one `entity-query` permit, the ledger, the 2 s evaluation budget).
- **Reference:** `integration/Integration.kt` (`requireIntegrationScope`), `integration/ConformanceIntegration.kt`,
  `.claude/docs/integration-api.md` "Scopes".
- **Enforcement:** `ConformanceIntegrationTest` (every scope on every surface, 403 before 400, both flags), `IntegrationClientTest`.
- **Exception:** none.

## The surface (all JSON; problems are RFC 9457; declared in `documentation.yaml` under tag `conformance-integration`)

The test suite validates these interactions against the spec like `/api/` (`OpenApiConformance.kt`); GraphQL and MCP stay out.

- `POST /integration/conformance/v1/scope/preview` — `{query, sampleSize?}` (0..50, default 20). Evaluates the query over the whole
  active workspace through one permit and one read-ledger reservation (`entities/EntityScopeRead.kt`: one repeatable-read snapshot,
  the evaluation OUTSIDE the transaction on the `entity-query` pool, a fresh budget per rule). `200` always carries
  `{diagnostics, total, byBlueprint, byTeam, undetermined, sample, evaluatedAt}`; a query that fails the validator or its budget
  (`DEADLINE_EXCEEDED`, `BINDING_LIMIT`) or a workspace too large for the ledger on its own (`WORKSPACE_TOO_LARGE`) is answered in
  `diagnostics` with every count `0`. Contention (no free query permit, or other reads holding the ledger) is a plain `429`.
  `byTeam` buckets by the PRIMARY team — the first effective team value (Inherited ownership included); an unowned entity is the
  `null` bucket; sorted by count, then team. The sample is ordered by blueprint then identifier. Nothing is stored, audited or
  logged: query text never reaches a log.
- `PUT /integration/conformance/v1/rules/{key}` — Hammurabi's whole rule document (below). `200 {key, revision, applied, scopeHealth}`.
- `GET /integration/conformance/v1/rules/{key}` — the stored document, `deleted` always present, plus `scopeHealth` and
  `lastReconciledAt`; `404` when never pushed. A rule pushed as deleted stays readable.

## The mirror

The mirror is bounded (`ConformanceService.requireRoomFor`, under the table lock): at most `conformance.maxRules` rows
(default 1000, 1..10000, `CONFORMANCE_MAX_RULES`; a push of a NEW key beyond it is a `400`) and at most 64 MiB of stored `document` text in
total (`MAX_RULE_DOCUMENT_BYTES`; an update of an existing key is checked against this one only, its new document replacing its old). A
stale push is answered before either check.

- **Ordering:** last-writer-wins on `revision`. A push with `revision` at or below the stored one changes nothing and answers
  `applied: false` with the STORED revision (the same-revision resend of a deleted rule included), so a retry is safe.
- **Enforcing:** only `status == ACTIVE`. `status` is a token (`^[A-Z][A-Z0-9_]{0,31}$`), not a closed enum; anything else closes
  every open record (`left_at`) and clears the scope health. Records and results are never deleted.
- **Deleted (H-CR-1):** an optional boolean, absent = `false`, accepted as `true` only with status `WITHDRAWN` (else `400`); handled
  like any `WITHDRAWN` push and kept, so Hammurabi's soft delete is visible.
- **Scope health:** an ACTIVE rule whose scope query no longer validates is NOT a `400`: it is stored with `scopeHealth:
  SCOPE_INVALID` and keeps its membership. A push that is valid (or not ACTIVE) stores no health; the other codes
  (`SCOPE_EMPTY`, `SCOPE_TOO_LARGE`, `SCOPE_DROPPED`, `SCOPE_EVALUATION_FAILED`) are set by the reconciler of the next phase.
- **No entity writes:** conformance never touches `entities`, so it mints no entity history event and `EntityWriteSitesTest` is
  unchanged. Every push is audited as `conformance.rule_pushed` (`.claude/docs/observability.md`).
- **The writer lock:** a push takes `LOCK TABLE conformance_rules IN SHARE ROW EXCLUSIVE MODE` through `lockingTransaction`, and so
  will each rule's membership write. It does NOT join the blueprints-before-entities protocol of `persistence.md`: conformance
  never writes either table and evaluates a committed snapshot outside any transaction. The scope query is checked BEFORE the lock,
  never a transaction inside the locked write; a push already known stale skips the check.

## Rule bounds (every violation is a `400` naming the field)

The route (after the scope gate and the body read, nothing that must win over a 400 follows them) and
`ConformanceService.pushRule` both run `sanitizeRulePush` (`ConformanceRuleValidation.kt`, one test per bound in
`ConformanceRuleValidationTest`); the preview route and `previewScope` both run `requirePreviewRequest`: `key` `^ADR-\d{4,}$` ≤ 40 characters and equal to the path key; `adrId` ≥ 1; `revision` ≥ 0;
`name` 1–300 characters, one line; `status` a token; `deleted` only with `WITHDRAWN`; `url` absolute http(s), ≤ 2048, no userinfo;
`supersededBy` null or a valid key other than its own (any status; shown as a link, no records move); `scope.query` 1–2000
characters; `enforcement.complyBy` strict calendar `YYYY-MM-DD` or null (absent = null); `mode` decides which of `automated` /
`manual` is non-null (the other is null or absent); `checkId` `^[a-z0-9][a-z0-9._-]{0,63}$`; `freshnessDays` 1–365; `cadenceDays`
7–730; `instructions` ≤ 4000 characters (blank accepted); at most 200 `overrides`, each `{entity: {blueprint, identifier}, mode,
automated | manual}` (never `repository`), no entity twice (case-insensitive). Unknown members are a `400`. Bodies: 256 KiB for the
preview, 4 MiB for a push (`413` beyond); the body read and decode have the integration's five-second deadline (`408`, inside
admission, so a stalled body never holds a permit past it); the service call has its own 30-second deadline inside admission
(`CONFORMANCE_REQUEST_TIMEOUT_MILLIS` = MCP's `MCP_REQUEST_TIMEOUT_MILLIS`, the same `408`). A `Content-Type` that is not
`application/json`, or does not parse as a media type, is a `400` (GraphQL too); the header value is never logged.

## Undetermined entities

The preview counts them, and the summary of a later phase will: entities of the blueprints the scope query's FIRST `MATCH` labels
that are not in scope and leave at least one read property unset. The subject is the first node of the first pattern of the first
`MATCH` (it needs a variable and a label, taken from its first labelled mention); the reads are every property id the subject is
tested on in a plain `MATCH`'s `WHERE` (including the inner `WHERE` of `EXISTS { … }`) plus the keys of inline maps on its node
mentions — `$` metas, other variables and `OPTIONAL MATCH` conditions are not reads (`entityquery/QueryReads.kt`, `QueryReadsTest`).
A row counts when at least one read key its blueprint declares is absent or JSON `null`; `[]` is a value, so a determinate "no
frameworks". They are a count only, never a list, and get no record.

## Tables (V52)

`conformance_rules` (the mirror: one row per key, the scope/enforcement/overrides as one JSON text in `document`, the columns the
reconciler and the reads need beside it) and `conformance_records` (membership history: a row opens when an entity enters a
scope, `left_at` closes it, a re-entry is a NEW row; `team` is the effective team list as JSON text, refreshed while open). Both
are on `persistence.md`'s hard-delete exceptions list with their justification there; `uq_conformance_rules_key` and the partial
`uq_conformance_records_open` carry 409 wording in `plugins/ErrorHandling.kt`.

## Configuration summary

`CONFORMANCE_ENABLED` (false), `CONFORMANCE_RECONCILE_INTERVAL_SECONDS` (900), `CONFORMANCE_MAX_SCOPE` (5000), `CONFORMANCE_MAX_RULES` (1000); `docker-compose.yaml`
passes `CONFORMANCE_ENABLED` (default false). `CONFORMANCE_REPOSITORY_PROPERTY` arrives with the runner surface that needs it.
