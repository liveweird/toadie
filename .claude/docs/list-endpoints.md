### List endpoint conventions

> **Ported.** `server/src/main/kotlin/infra/paging/` (`Paging.kt` + `QueryParams.kt` +
> `PageResponse.kt` — `PageRequest`, `parsePaging`, `applyPaging`, `toPage`, the strict
> `singleValue` param reader and the `optionalString/Boolean/Enum` parsers — Lettuce's
> `optionalUInt`/`optionalLong` return with their first Toadie consumer) is
> Lettuce's implementation, ported with the first list endpoint (`GET /api/v1/files` —
> the reference implementation). Lettuce's view-scoped helpers (`optionalIncludeIndirect`,
> `uintOnlyForView`) were deliberately left behind; re-port them with their first consumer.
> The conventions below are the contract the package enforces.

**The generic list rules are owned by `api-guidelines/API-GUIDELINES.md`** (cite the rule IDs) — summary:

- Offset pagination `page`/`pageSize` (1-based, default 20, max 100; out-of-range → `400`) in the
  `{items, page, pageSize, total}` envelope; `total` is computed after filters, before pagination, with count + page
  rows in the **same `suspendTransaction`**; cursor paging is a documented per-endpoint opt-in [API-LIST-001/002,
  API-STRUCT-004].
- Sorting: `sort=field`/`-field`, comma-separated multi-field, validated against a per-endpoint whitelist → `400`; `id`
  asc always appended as tiebreaker; default `id` asc documented [API-LIST-003].
- Filtering: whitelisted equality filters on the field's own name plus `field[gte|gt|lte|lt]` bracket operators only
  where needed; strict `true`/`false` booleans; enums by string name; repeated key reserved for `IN` — the params with
  documented `IN` semantics today are the catalog list/graph's `kind` (any-of over the supported kinds), `labelValue`
  (any-of over the selected label's value), and the entity graph's `blueprint` (any-of over blueprint identifiers,
  case-insensitive, unknown identifiers ignored rather than `400` — an all-unknown list answers an empty graph), all
  three read via `repeatedValues`; on every other scalar key repetition stays a `400` (Lettuce's `singleValue` rule —
  never silent first-value-wins; unknown parameter *names* stay ignored by deliberate leniency) [API-LIST-004].
- Free text: `q` first, per-column substring only when a UI requires it [API-LIST-005].
- Naming: camelCase params; reusable `Page`/`PageSize`/`Sort` under `#/components/parameters` `$ref`'d from each list
  path; one `*Page` envelope schema per resource; sortable/filterable whitelists documented per path
  [API-NAME-001..004].

**Implementation shape:** `ApplicationCall.parsePaging(sortable = setOf(...))` parses `page`/`pageSize`/`sort` from the
query string against the per-endpoint whitelist into a `PageRequest` (appending the `id`-asc tiebreaker);
`Query.applyPaging(req, columns)` applies `.orderBy(...)` + `.limit(...).offset(...)` to an Exposed `Query` via the
service's file-level `SORTABLE_COLUMNS` map (the two whitelists must agree — a missing column is an `error()`, i.e. a
500-grade invariant violation). Validation failures throw `BadRequestException` → `400` + `ProblemDetail`. The service
runs `count()` + the page rows against ONE shared predicate in ONE `suspendTransaction` and returns an
`XListResult(items, total)`; the route responds `paging.toPage(items, total)` and the DTO file declares
`typealias XPageResponse = PageResponse<XResponse>`. New list endpoints copy `catalog/` (service `list` + routes
`get<X>` + the OpenAPI `$ref`s to the shared `Page`/`PageSize`/`Sort` parameters and a per-resource `*Page` schema)
rather than re-parsing params.

**Second paged consumer.** `GET /api/v1/entities` (Phase 2 of the Port data-model move — see
`.claude/docs/port-data-model.md` "Entities") is the second endpoint built on this package
after the catalog files list: sortable-field whitelist `identifier`, `title`, `updatedAt`
(default `identifier` ascending, `id` tiebreaker appended), the `blueprint` equality filter
(exact, case-insensitive match against the blueprint identifier), the `team` equality filter
(v1.26.0 — exact, case-insensitive match against the entity's EFFECTIVE team: the stored value
for Direct/absent ownership via `jsonStringOrArrayContainsFolded`, or — v1.30.0 —
`entities/EntityFilter.kt`'s `inheritedTeamMatches` (an extension on `EntityService`) resolves the matching ids for Inherited ownership from the
same committed read — comparing the filter and every distinct effective team value through ONE `lowerByDatabase`
statement in that same transaction since 2.45.0, so
both halves fold by PostgreSQL `lower()`, never Kotlin's (`persistence.md` "Identity folding") — and folds them into the
ONE SQL predicate as `id IN (…)`, so `total`/paging
stay in SQL; no extra query runs when no Inherited blueprint is in scope), and `q` — the
free-text filter over `identifier` OR `title` via `containsNormalized`, and — list-only —
`identifier` (2.44.0): the EXACT, case-insensitive identity lookup behind the entity page's
address (`/entities/<blueprint>/<identifier>`), both sides folded by PostgreSQL `lower()` (the V28
unique index's own expression, never Kotlin `lowercase()`), combined with `q` and `blueprint`
into the same count+rows predicate (`EntityFilter.rowPredicate`); blank is absent, repetition or
more than 200 characters is `400`, no match is an empty page. The graph, errors and export filters
do not take it. Computed
properties (phase 5, v1.27.0 — `mirrorProperties`/`calculationProperties`/`aggregationProperties`)
are evaluated only in the response body and are never stored, so `q`, sort, and every filter
above see the entity's STORED fields only — a computed value can never be searched, sorted, or
filtered on.

**The entity graph's `query` (phase 7, v2.0.0).** `GET /api/v1/entities/graph` stays unpaged; its
`query` parameter (`maxLength` 2000, blank = absent, repetition `400` — the `singleValue` rule) is
one more filter, evaluated in memory over the whole active workspace and intersected with the
`blueprint`/`q`/`team` set (`.claude/docs/entity-query-language.md`). Like `q`, sort and every
other filter it sees the entity's STORED fields only — `WHERE` addresses stored `properties` and
the seven `$` meta-properties (plus, since 2.18.0, the query-only tier metas `$tier`/`$fillTier`), never
a computed value. Its `LIMIT` caps the returned node SET
(1..`MAX_ENTITIES_TOTAL`), a query-language construct rather than paging: there is no `page`/
`pageSize`, and the graph's node count is bounded by the workspace cap.

**Saved entity queries (v2.1.0).** `GET /api/v1/entity-queries` answers the unpaged `{items}` wrapper like
`GET /api/v1/lenses` — own plus PUBLIC rows, a personal-plus-curated scale, name-ordered case-insensitively — not a
standard list endpoint.

**Review status and `lastReviewedAt` (2.72.0).** `GET /api/v1/entities` sorts by `lastReviewedAt` (a whitelist entry
beside `identifier`/`title`/`updatedAt`; 0 = never reviewed sorts first ascending, the `id` tiebreaker unchanged) and
filters by `reviewStatus`, repeatable, values `CURRENT` / `DUE` / `OVERDUE` (an unknown value is a `400`; absent or all
three = no filter; ANDed with the other filters and applied as a row-local SQL predicate before the narrowed read, so
`ENTITY_NARROW_READS` makes no difference). The status is computed per request from the two global thresholds, never
stored: OVERDUE at or past the "must" age, DUE between "should" and "must", CURRENT otherwise (`persistence.md` "V65:
entity review"). `GET /api/v1/entities/review-status` is the OVERLAY for views that show entities without the list (the
Entity graph, the hierarchy, saved-query results): two id arrays, `due` and `overdue`, workspace-wide, identity only (no
content column, so it reserves nothing); an id in neither is current. The static path is registered before `{id}`. Since
2.73.0 the unpaged `GET /api/v1/entities/graph` and `/errors` take the same repeatable `reviewStatus` (an unknown value
is a `400`, applied to the SHOWN entity rows in SQL like `q`, never to the kept unfiltered graph body — `persistence.md`
"V65: entity review").

**Source locations (2.63.0, `reviewedAt` 2.64.0).** `GET /api/v1/entity-sources` is a standard SQL-paged list of a
derived set — one row per distinct `entities.source_url` among the ACTIVE entities (`GROUP BY source_url`, no table of
its own): `q` (a case- and accent-insensitive substring of the address, no length cap, like the entity list's own `q`),
sort whitelist `sourceUrl` (the default, and the tiebreaker the shared `id` maps to), `entityCount` and `lastSyncedAt`,
`pageSize` 1..100; the count and the page run over one grouped predicate. `GET /api/v1/entity-sources/{key}` is one row
by its key — the lowercase hex SHA-256 of the exact stored address (the address itself never goes into a path, a query
string or a log: it can carry credentials), and a key of any other shape is a `404` that reads nothing. The entities of
a location are the ordinary entity list with the new `sourceKey` filter (`GET /api/v1/entities?sourceKey=<key>`, 64
lowercase hex or a `400`; blank is absent; ANDed with the other filters, a row-local predicate applied before the
narrowed read, so `ENTITY_NARROW_READS` makes no difference to it). `port-data-model.md` "Source locations". Since
2.64.0 each row also carries `reviewedAt` (null = never reviewed), merged from `entity_sources` (V63) by the page's keys
only — the grouped predicate, the count, the sort whitelist and the page are unchanged, and the remote state is NOT part
of the list (it is a separate per-key read the SPA asks lazily for the rows on the page).

**The entity errors report (2.5.0).** `GET /api/v1/entities/errors` answers an unpaged report bounded by the workspace
cap, the `GET /api/v1/files/errors` posture one level up — not a list endpoint either.

**Sub-collections.** A record's own collection is paged like any other when it is unbounded: the catalog file's change
history (`GET /api/v1/files/{id}/events`) and the entity's (`GET /api/v1/entities/{id}/events`, 2.37.0 — the same
machinery, wrapped in `EntityEventService.listForEntity`) ride the shared machinery through `EventLog.listFor` with its
own `-timestamp,-id` default sort and a `{timestamp, id}` whitelist. This is a deliberate deviation from Lettuce, whose
seven `*_events` endpoints answer an unpaged `{items}`: their per-record counts are intrinsically tiny, while a synced
catalog file mints an event per sync run. The entity's stored versions (`GET /api/v1/entities/{id}/versions`, 2.70.0;
since 2.71.0 an optional `field` (`identifier`, `title`, `icon`, `team`, `properties.<id>` or `relations.<id>`, bound,
never concatenated) adds `fieldPresent`/`fieldChanged`/`fieldValue`/`fieldValueOmitted` to each row, same paging and
sort — `persistence.md` "Entity versions") are the third such sub-collection: bounded by `ENTITY_VERSIONS_KEPT` (at most 100)
yet paged, because the envelope is the one shape every consumer reads; one sortable field, `version` (`id`, the appended
tiebreaker, is the same number and is dropped), default `-version`, a rows-and-count read on one predicate with the
actor LEFT JOINed and no content column selected (`EntityVersionService.list`). Reserve the plain `{items}` wrapper for
genuinely bounded sets (the registries, at most a few dozen rows).

**Conformance records (2.39.0).** `GET /integration/conformance/v1/rules/{key}/records` (and its
`/api/v1/conformance/rules/{key}/records` twin, same service call) is a standard
paged list — `{items, page, pageSize, total}`, `pageSize` 1..100 — with two deviations: its rows are derived in memory (a record's status is computed at read
time and never stored, so there is no SQL `ORDER BY` to push down; `inMemoryPage` over at most `conformance.maxScope` rows) and its order is FIXED by the
contract (worst status first, then identifier), so `sort` is not offered and any value is a `400`. The `status` filter
takes the seven current statuses (`NOT_APPLICABLE` between `EXEMPT` and `COMPLIANT`)
(unknown value or `CLOSED` is a `400`) and `team` matches the primary team case-insensitively. The sibling `…/summary` is a single document, not a list.

**The runner's due work and result report (2.41.0).** `GET /integration/conformance/v1/due` answers an unpaged `{items}`
bounded by its own `limit` (1..200, default 100, a value outside the range is a `400`, never clamped; no `page`, `sort`
or cursor: the order is fixed, oldest attempt first, and a runner polls again after reporting) and
`POST /integration/conformance/v1/results` answers an unpaged `{results}` per-row report, one row per submitted row (at
most 200), the ontology import's shape — neither is a list endpoint (`.claude/docs/conformance.md` "Due work",
"Reporting results").

**An entity's attestations (2.40.0).** `GET /api/v1/entities/{id}/conformance/{key}/attestations` is the
"Sub-collections" shape — a standard SQL-paged list, sortable `checkedAt` and `id`, default `-checkedAt,-id`; its
refusals and empty-page rule live in `.claude/docs/conformance.md` "The attestation write". Since 2.46.0 it pages over
EVERY record of the entity and the rule (closed memberships and the records of a soft-deleted entity of the same
identity, "The history follows the identity"), and its twin **`GET /api/v1/entities/{id}/conformance/{key}/results`**
(the runner's result history, `.claude/docs/conformance.md` "The result history") is the same shape: SQL-paged, sortable
`checkedAt` and `id`, default `-checkedAt,-id`, `pageSize` 1..100, one repeatable-read snapshot with the record
resolution, scalar columns only (a page needs no read-ledger reservation).

**Conformance rule list and an entity's conformance (2.39.0).** `GET /api/v1/conformance/rules` is the standard SQL-paged list over `conformance_rules`
(`applyPaging`, count and rows plus the page's per-rule record counts in ONE repeatable-read transaction; deleted rules excluded; it never selects the
`document` column): sortable `key`, `name`, `status`, `lastReconciledAt` (and `id`, the always-appended tiebreaker), default `key` ascending, no filters.
`GET /api/v1/entities/{id}/conformance` is a standard envelope over at most `conformance.maxRules` rows, so the page is cut in memory (`inMemoryPage`); like
the records list its order is fixed (worst status first, then rule key) and `sort` is not offered (any value is a `400`).

**Ontology import responses are not list endpoints.** `POST /api/v1/blueprints/import` and
`POST /api/v1/entities/import` (plus their `/import/check` dry-runs, v1.28.0) answer an unpaged
`{results: [...]}` per-row report, one row per submitted document, bounded by the
200-document `MAX_IMPORT_DOCUMENTS` cap rather than by paging — the `catalog/CatalogFileImport.kt`
report-and-skip shape, one level up.

**The conversion export is not a list endpoint (conversion phase 2).**
`GET /api/v1/conversion-mappings/{id}/catalog-documents` answers an unpaged `{files, rows}` — one
document and one report row per SELECTED entity, bounded by the workspace cap and admitted through
the read ledger like the Entity graph it shares its filter set with (`blueprint` any-of, `q`, `team`,
`query`, plus `entityId` and `merge`) — a report-style computation, the `entities/errors` posture.
Its phase-4 twin `POST /api/v1/conversion-mappings/{id}/entity-documents` (Backstage -> Port) answers an unpaged
`{documents, rows}` — one report row per submitted file in request order, bounded by the 200-document
`MAX_IMPORT_DOCUMENTS` cap of its body rather than by paging.

**Substring filters:** every per-column substring filter must be case- AND accent-insensitive — use `containsNormalized`
(`infra/db/Sql.kt`, rendering `LOWER(public.unaccent(col)) LIKE LOWER(public.unaccent(?))`, extension enabled in V4);
never hand-roll `lowerCase() like containsPattern(...)`, and keep unaccent-before-LOWER (the reverse breaks
uppercase-diacritic input under a C-locale database). The SPA mirrors the rule client-side via the theme-level
`foldedOptionsFilter` (`web/src/utils/text.ts`, wired as the Select/MultiSelect/TagsInput default filter in `theme.ts`).
