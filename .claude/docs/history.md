# How Toadie got here

The feature inventory and the release story, moved out of the root `CLAUDE.md` on 2026-12-19 so they load on demand.
Each topic's rules live in the document it names; when the two differ, that document is right. A release that changes
how the product works adds a short entry here, never to `CLAUDE.md`.

## The Backstage catalog: what it does

Toadie is a Backstage `catalog-info.yaml` helper (visual creation with validation, cross-file reference checks, combined
rendering). **All three product pillars are implemented on top of the full stack + tooling + auth: visual creation of
catalog files across the seven landscape kinds — Component, API, System, Domain, Resource, Group, User, each visually
marked with its TIER (the fill-in priority 1–4: Domain/System/Group, Component/Resource, API, User — `KIND_TIERS` +
`KindTierDot` in `web/`, a purely visual marker, never enforced) — (stored server-side, per-kind validation, full CRUD +
list — filterable by name/namespace/kind/tag/type/lifecycle/owner/label, the same filter panel riding the Hierarchy,
Graph, and Errors views — where the filters select what is SHOWN on Files/Hierarchy/Graph (the graph's stored nodes ARE
the list's rows, and an edge is drawn only when both of its ends are shown) and what is REPORTED on Errors (whose
references keep resolving workspace-wide), saveable as named **Lenses** — per-user filter snapshots with PRIVATE/PUBLIC
visibility, applicable from any of the four views (`lenses/`) — live YAML preview/download) with namespaces constrained
to the ADMIN-curated `namespaces` dictionary (the `/namespaces` page; strict server-side enforcement on every write,
blank/omitted resolving to the entry flagged as DEFAULT) and labels constrained to the ADMIN-curated label registry (the
`/labels` page; each label = a key + a CLOSED value list + the kinds it applies to, seeded by V22, strictly enforced on
every write) and annotation KEYS constrained to the ADMIN-curated annotation-key registry (the `/annotations` page; each
key + the kinds it applies to — values stay free strings, seeded by V22, strictly enforced on every write) and tags
constrained to the ADMIN-curated tag categories (the `/tags` page; an internal grouping concept — each category = a name +
its tags, each tag in exactly ONE category + the kinds they apply to, seeded by V22, strictly enforced on every write),
and `spec.type` constrained to the ADMIN-curated per-kind type dictionaries (the `/types` page; one independent list per
type-bearing kind — User has none — seeded by V15 and re-curated by V22, strictly enforced on every write), and
`spec.lifecycle` constrained to the ADMIN-curated GLOBAL lifecycles dictionary (the `/lifecycles` page; one shared list
for every lifecycle-bearing kind, seeded experimental/production/sunsetting/deprecated in that progression order,
strictly enforced on every write), and entity references strictly enforced on every write (each reference —
`spec.owner`, `spec.system`, `spec.dependsOn`, … — must RESOLVE to a stored entity of a kind the field allows, e.g.
owner → Group/User, and never to the entity ITSELF; unresolved, wrong-kind, or self references are a `400`) — **all of
these registry/reference rules are SOFT: strict by default, but `allowInvalid=true` on create/replace waives them and
stores the document anyway (the editor's Save-anyway modal; import ALWAYS waives, reporting `CREATED_WITH_FINDINGS` rows
— and, under `replaceExisting`, `UPDATED_WITH_FINDINGS`/`UNCHANGED` ones, see `.claude/docs/persistence.md` "Catalog
import"), while the structural descriptor rules and namespace resolution stay hard** — cross-checking (the **Errors**
report at `/errors` — EVERY error class in the stored files: references AND the registry checks, plus the report-only
`STRUCTURE_INVALID`/`NAMESPACE_NOT_ALLOWED` verdicts over stored content whose rules stay HARD on writes; the shared
filter set narrows what's reported and error-type pills filter client-side — + the live findings panel in the editor —
which since v1.14 also paints the verdicts onto the fields and pills themselves: red for hard validation, orange for
soft findings; soft findings arise from waived saves, deletions — dangling references appear that way by design — and
registry rows removed after the fact, and every soft finding blocks the file's next STRICT save), rendering-together
(the `/graph` relationship graph — React Flow + dagre over `GET …/graph`, nodes faced name + type with a hover tooltip
and, when the visible graph spans several namespaces, clustered per namespace inside labelled frames, and since v1.18.0 **collapsible**:
a node folds its containment descendants (the Hierarchy's definition, `buildHierarchy` reused) out of view and stands in
for their relations as dashed, counted edges, the collapsed set persisted in the per-user layout document
`{mode, positions, collapsed}` — nav label "Graph", plus the `/hierarchy` **Hierarchy** view: the same graph data as
collapsible containment trees with the Files operations per row — including **Pin**, which narrows the tree to one
entity and its descendants on top of the filters until it is unpinned (persisted per view, dropping itself when its
entity leaves the filtered set) — shaped client-side in `web/src/utils/hierarchy.ts`), plus the YAML round-trip
(client-parsed multi-document import with per-row report-&-skip results at `/files/import`, one-file export, and the
per-file **Overwrite with YAML** action — the sync modal's diff-and-confirm shape over pasted/picked YAML, writing
through the ordinary PUT), **and source references & repo sync (v1.11.0): an optional per-file `sourceUrl` — the https
address of the file's canonical copy in a GitLab/GitHub repo, envelope row state that never enters the document/export —
set in the editor's Source fieldset or stamped automatically (synced, with baseline) by a fetch-from-URL import; the
Files list's sortable Last-sync column (`lastSyncedAt`, 0 = never; DB-side drift = `updatedAt > lastSyncedAt`), the
Sync-from-repo modal (Operations dropdown — fetch via the SSRF-guarded `POST …/fetch`, client-side YAML parse,
side-attributed line diff against the stored `synced_content` baseline, confirm-required overwrite via
`POST …/{id}/sync` which ALWAYS waives soft findings, the import posture); a missing reference is the report-only
`SOURCE_MISSING` Errors finding, and DB→repo sync deliberately does not exist.** **and per-file change history
(v1.15.0): every catalog mutation appends an immutable, STRUCTURAL event (`catalog_file_events`, Lettuce's
`EventLogTable` machinery ported into `infra/db/EventLog.kt`) — created (the import loop marks its origin) / updated /
synced / deleted, each UPDATED and SYNCED event carrying the FIELD-LEVEL diff of the document as `changed` plus
`<path>.from/.to/.added/.removed` params; no rendered string is ever stored, and free text (`metadata.description`,
`spec.definition`) is recorded as the bare FACT that it changed. Read back through the paged `GET …/{id}/events` (any
authenticated user — whoever reads the file reads its history) and rendered in the viewer's language as the editor's
History section (`components/CatalogFileHistory.tsx`); a no-op save records nothing, a sync records even when the repo
copy matched, and the deletion event outlives the soft-deleted file it belongs to.** The architecture deliberately
mirrors [Lettuce](https://github.com/liveweird/lettuce) — when adding another capability Lettuce already has (field
encryption, notifications, teams/management chains…), port Lettuce's implementation rather than inventing a new one.

## The Port data model, release by release

**Toadie is moving from Backstage's fixed System Model to
[Port.io](https://docs.port.io/context-lake/data-model/configure-data-model/)'s ontology in phases** — user-definable **blueprints**
(typed properties, relations, mirror/calculation/aggregation properties, ownership) replace the seven predefined kinds,
and **entities** are instances attached to a blueprint.

Phase 1 (v1.23.0) is the `blueprints/` registry: create/edit/list/delete blueprint definitions in Port's native JSON
shape, ADMIN-curated and readable by everyone, with nothing in the catalog/kinds machinery changed yet.

Phase 2 (v1.24.0) is the `entities/` package: instances of blueprints — any authenticated user may
create/read/update/delete any entity (the catalog-file shared-workspace rule, no admin gate), `properties` typed by the
owning blueprint's `schema`, `relations` naming other entities of the target blueprints, and strict per-write validation
(`entityFindings`) reused unchanged by every GET/list `findings` field so an entity left stale by a later blueprint edit
is visibly flagged without a background job; `catalog/` itself is untouched by this phase.

Phase 3 (v1.25.0): the Entity graph and Entity hierarchy pages in the Port world's Ontology section, driven by the
Toadie-only `hierarchyRelations` (plural, v1.32.0) — a map of hierarchy identifier (active `HIERARCHY` dictionary value)
to relation key, naming zero or more of the blueprint's own `many: false` relations as the parents for each hierarchy's
tree; stored beside the Port document, so the Port document itself stays untouched; `GET /api/v1/entities/graph` renders
entities and their relations together the way `catalog/Graph.kt` does one level down, with its own per-user layout
persistence (V30) independent of the Backstage Graph page's.

Phase 4 (v1.26.0): users and teams — Port's `_team`/`_user` SYSTEM blueprints seeded by V31 (protected, extendable) and
`$team` ownership on every entity (the `team` field validated against `_team`, Inherited ownership computed from
`ownership.path`, a `team` filter on the entity list/graph (since v1.30.0 matching the EFFECTIVE team, Inherited
ownership included) and `$team` edges on the Entity graph); login accounts stay separate from `_user` entities, and
ownership is informational — it never gates permissions.

Phase 5 (v1.27.0): computed properties — `mirrorProperties`, `calculationProperties` (real jq 1.6 via
`net.thisptr:jackson-jq` 1.3.0) and `aggregationProperties` are evaluated at entity READ time and merged into every
GET/list/create response's `properties` (computed wins over a stale stored key; an unresolvable value is simply absent,
never a finding), while `POST`/`PUT` still reject a computed property id as write input (`COMPUTED_PROPERTY`, unchanged
since phase 2); evaluation runs OUTSIDE the database transaction (`entities/JqCalculation.kt`, `EntityComputed.kt`,
`EntityAggregation.kt`, `AggregationQuery.kt`) so a pathological expression or a wide aggregation fan-out never pins a
pooled connection or the entity write lock; since v1.29.0 each jq expression additionally runs on a bounded `entity-jq`
worker pool under a per-expression deadline (default 500 ms), and an expression that misses it is quarantined until
edited.

Phase 6 (v1.28.0): ontology import and export — `POST /api/v1/blueprints/import`+`/import/check` (ADMIN) and
`POST /api/v1/entities/import`+`/import/check` (any authenticated) accept a batch of up to 200 raw Port-shaped JSON
documents, report-and-skip per row with ONE shared classification for the real run and its dry-run; a pure planner
topologically orders each batch over its own sibling relation/aggregation/`team`/format-property references and defers
what a document's first write cannot yet resolve into a second pass (an entity's MANDATORY reference cycle is rejected
outright instead), and a `replaceExisting` switch turns an `EXISTS` row into a full `UPDATED` PUT (extending
`_team`/`_user` too); the `/ontology/import` page (the Port world's Ontology nav) and a client-side JSON export (the
whole blueprint registry from the Blueprints page; one chosen entity as Port's create-entity body from the Entities row
menu, 2.8.0) completes the round trip — the exported shapes are exactly what the import accepts back unchanged.

Phase 7 (v2.0.0): the **entity query language** — a read-only, openCypher-shaped subset (`MATCH`+, trailing
`OPTIONAL MATCH`*, `WHERE`, `RETURN` of node variables, `LIMIT`) typed into the CodeMirror query bar the Entity graph
and Entity hierarchy canvases share, sent as `query` on `GET /api/v1/entities/graph` and evaluated IN MEMORY over the
whole active workspace (`entityquery/` — hand-written parser, validator with "did you mean" suggestions, level-set BFS
evaluator under a cooperative 2-second budget, run OUTSIDE the read transactions on a dedicated bounded pool); the
entities its `RETURN` binds become the shown set, intersected with the `blueprint`/`q`/`team` filters; a refused query
is a `400` carrying positioned `diagnostics`, and `POST /api/v1/entities/query/check` is the editor's live check; since
v2.1.0 a query can be SAVED (`/api/v1/entity-queries`, V35 — the Lenses model one level over: named, PRIVATE/PUBLIC,
creator-only mutable, picked from the bar's header row on both canvases); since v2.2.0 the canvases GENERATE queries — a
node's context menu on the Entity graph and the row menu's Query group on the Entity hierarchy emit
Expand/Ancestors/Descendants/Owned-by templates (`web/src/utils/queryTemplates.ts`) into the bar, plus, since 2.36.0,
the correlated existential predicate `EXISTS { pattern }` in WHERE (`NOT EXISTS` finds a missing link).

Phase 8 (v2.5.0): the Port-world **Errors report** (`GET /api/v1/entities/errors`, `/ontology/errors`) — the
`catalog/Errors.kt` counterpart one level up, reporting stale entities, unresolved ownership, broken saved queries,
computed-property health (a blueprint's mirror/aggregation/ownership reference into another blueprint gone stale, or a
`calculationProperties` jq expression that fails to compile or sits quarantined on this instance), and, since 2.9.1
(entities) and 2.10.0 (blueprints), source-less entities and blueprints (`SOURCE_MISSING`, report-only) in one
workspace-wide, report-only pass — see `.claude/docs/port-data-model.md` "Computed-property health".

Since 2.9.0 entities carry the catalog's source reference & HTTP re-sync twin: an optional `sourceUrl` envelope column,
`GET`/`POST /api/v1/entities/{id}/sync`, `POST /api/v1/entities/fetch`, and a batch `sourceUrl` on the entity import
that stamps every stored row synced — strict, a copy failing `entityFindings` is refused and never stored.

Since 2.10.0 blueprints gain the same envelope one level up — `sourceUrl`, `GET`/`POST /api/v1/blueprints/{id}/sync`
(ADMIN), `POST /api/v1/blueprints/fetch` (ADMIN), and a batch `sourceUrl` on the blueprint import — with one difference:
a sync that omits `hierarchyRelations` KEEPS the stored map rather than clearing it, since the Toadie-only extension has
no Port-native representation to omit-by-absence against.

Since 2.37.0 every entity write mints an immutable, structural change-history event in its own transaction
(`entity_events`, V51 — the catalog-file history one level up: created/updated/synced/deleted, field-level `changed` +
`<path>.from/.to/.added/.removed`, `origin` import/import-deferred/cascade, document text and `spec` definitions
recorded by name only), read through `GET /api/v1/entities/{id}/events` into the entity editor's History section; see
`.claude/docs/persistence.md` "Entity mutations and product history".

Since 2.38.0 a **bulk change** sets, clears, adds to or removes from ONE field (`properties.<id>`, `relations.<id>` or
`team`) across up to 200 entities of one blueprint (`POST /api/v1/entities/bulk-change` + `/check`,
`entities/EntityBulk*.kt`, the `/entities/bulk-change` view): one pure planner for preview and apply, each row the
ordinary strict stamp-guarded `update` (STALE, never an overwrite; UNCHANGED not written; since 2.46.0 the one exception
is clearing a key the blueprint no longer declares, which refuses a row only for findings the stored document did not
already have) with its own `origin=bulk` + `bulkId` history event — see `.claude/docs/port-data-model.md` "Bulk change".

Since 2.39.0, behind `CONFORMANCE_ENABLED` (off by default), **ADR conformance phase 1 ("Applicability")**: Hammurabi
pushes ADRs as rules — a dynamic scope query plus an enforcement mode — through the `rules`-scope machine surface
`/integration/conformance/v1` (rule mirror, scope preview), a background reconciler keeps a record per in-scope entity,
and the SPA shows them on the Port-world Conformance page, the entity editor's read-only Rules section and scope-health
rows on the Errors report; automated results and waivers are later phases; since 2.40.0 phase 2 ("Manual"): attestations
on MANUAL rules — any authenticated user records PASS/FAIL with a note and an optional https evidence link, which drives
COMPLIANT / NON_COMPLIANT / STALE and the review `dueOn`; since 2.41.0 phase 3 ("Automated"): a runner with a `report`
key fetches due work and reports PASS/FAIL/ERROR results, freshness drives COMPLIANT / NON_COMPLIANT / STALE, any user
can request a re-check, and `tools/conformance-report/` is the runner kit; since 2.42.0 phase 4 ("Waivers & reach",
V55): Hammurabi mirrors its approved waivers through `PUT …/rules/{key}/waivers` and an entity under one reads EXEMPT,
per-entity overrides are honoured (the enforcement in force is stored on each open record), the query language reads the
node metas `$rules`/`$violations` (never in a scope), and three MCP read tools `list_rules`
(2.43.0)/`rules_for_entity`/`rule_summary` exist while the flag is on — see `.claude/docs/conformance.md`; since 2.43.0
a committed entity or blueprint write wakes the reconciler (conflated, spaced), a cycle has a wall-clock budget with
carry-over and a failing rule a backoff ("Reconciliation"). Since 2.87.0 the query metas stream their facts record by record (16 ledger bytes per kept key, 256
per entity), a query whose every `$rules`/`$violations` mention is an `IN` against a string literal reads only the named
rules' records, and the cap is 200,000 current records (was 100,000; `.claude/docs/entity-query-language.md`).

Since 2.88.0 history stops growing without limit: an entity's History and a Backstage file's history keep their newest
`HISTORY_ENTRIES_KEPT` entries (200, 50..10000; the creation entry and, for an entity, any entry a kept version points to also
stay), and a conformance record keeps its newest `CONFORMANCE_RESULTS_KEPT` results per source (50, 10..1000; manual and automated
counted apart, plus the newest result of every check id, verdict and reporter, so a status, a due date and a `$rules` answer are
unchanged). Each write trims its own record in its own transaction, nothing is swept at boot and no audit event is emitted;
V67 adds the `(owner, id)` indexes the trim reads through (replacing the single-column ones) and the index its foreign-key action needs — `.claude/docs/persistence.md` "Event logs and conformance results keep
the newest N", `.claude/docs/configuration.md` "History and conformance results kept".

Since 2.89.0 the ADMIN revision reset names the floor it lifts (`floor`: `RULE`, `WAIVERS` or `BOTH`, the default and the
2.45.0 behaviour), so lifting a stuck rule revision no longer clears the waiver set's floor and lets a stale waiver push
re-apply a revoked waiver; a rule reset waiting for its push can be cancelled (`DELETE …/revision-reset`, audited
`conformance.rule_revision_reset_cancelled`); a cleared waiver floor cannot be restored. Toadie-only: CONTRACT.md does not
cover the reset. `.claude/docs/conformance.md` "Revision reset (V57, 2.45.0)".

Since 2.90.0 a runner key bound to its check ids gets one answer (`MODE_MISMATCH`, no entity) for every rule that does not
use the check it reports, whether or not the rule or the entity exists (T-CR-13), and a push of an ACTIVE rule whose scope query
holds a raw bidirectional control character is a `400`, a closing push excepted (T-CR-14). `.claude/docs/conformance.md`
"Reporting results", "Rule bounds".

Since 2.46.0 an ADMIN marks up to ten PUBLIC saved entity queries as **checks** (V60) whose matched entities the Port
Errors report lists as `CHECK_MATCHED` rows (one shared, cached evaluation; a failing check is a row of its own), the
Attest dialog's earlier reviews and a new runner result history (`GET …/conformance/{key}/results`) read every record of
an entity and rule, closed ones and a deleted-and-re-created identity's included (V61), a bulk change can clear a key
the blueprint no longer declares (offered by `POST …/bulk-change/stale-fields`), and MCP gains `get_entity_history` and
`bulk_change_entities` (see `.claude/docs/entity-query-language.md` "Check queries", `conformance.md` "The history
follows the identity", `port-data-model.md` "Bulk change", `integration-api.md`).

Since 2.47.0 whole-workspace reads that keep no properties (the Entity graph, the Errors report, property-free queries,
scope reads) are admitted at 3x raw instead of 8x — properties are decoded in passing and the graph/Errors response is
built inside the reservation — so the read line (about 18 MiB at 10,000 entities, about 13.5 MiB for a predominantly
non-Latin-1 workspace) is above the 16 MiB write cap for ASCII data; the bulk change and import merge
keep 8x, and since 2.81.0 a query reading properties keeps only those it names (`.claude/docs/security.md` "Entity read memory budget"). Since 2.75.0 the conversion export is
admitted at 3x as well: it converts and encodes one entity at a time inside its reservation, and it waits for room like
the Entity graph instead of refusing at once.

Since 2.48.0 a whole-workspace read refused for contention (no free query permit, or no ledger room) WAITS, queued,
before its `429`: `ENTITY_READ_WAIT_MILLIS` (3000, 0..10000, 0 = refuse at once) for the Entity graph, Errors, list and
read on `/api/v1`, `INTEGRATION_READ_WAIT_MILLIS` (2000, 0..2000) for the GraphQL/MCP entity reads and the conformance
scope preview (CONTRACT.md T-CR-12); since 2.59.0 the Backstage-world graph and Errors too (`CATALOG_READ_WAIT_MILLIS`,
same default and bounds, not the export); a read-contention `429` carries `Retry-After: 1` (`.claude/docs/security.md`
"Heavy reads wait briefly before a 429").

Since 2.49.0 the Entity graph, the REST Errors report, entity queries and the conformance scope reads share ONE
decoded workspace per V39 ontology revision, booked in the read ledger and evicted under pressure, each read holding
only its own working set beside it (`ENTITY_SHARED_WORKSPACE`, default `true`; `false` = the 2.48.0 reads;
`team`-filtered graph and Errors reads included since 2.76.0, when the team filter became one SQL predicate; since
2.77.0 that copy also keeps each entity's findings, judged once per revision for the Errors report and the graph; since
2.80.0 the copy of a new revision takes over the unchanged rows, and their findings, from the copy before it;
since 2.83.0 the GraphQL `errors` field and the MCP `ontology_errors` tool read it too, with their per-request budget charged
as before; list/read, export, bulk change, import merge and the GraphQL/MCP entity reads stay unshared — `.claude/docs/security.md` "A
shared read holds only its own working set, beside the generation it leased").

Since 2.85.0 the bulk change accepts any number of selected entities: the SPA sends the preview, the "no longer declared"
discovery and the real run as consecutive requests of at most 200 (the server's cap, unchanged), with "N of M entities"
progress, a Stop between requests and a partial-failure report (done, failed, result unknown, not sent); each request is a
run of its own with its own `bulkId` — `.claude/docs/web/bulk-change.md` "Chunked runs". Mark as reviewed keeps its
200-entity cap.

Since 2.50.0 the entity editor's reference pickers (relation, team, `format: team|user`, and the bulk-change value
editor) load lazily: nothing is requested until a picker is opened, then one server-searched page of 50 (`q`, debounced)
— `.claude/docs/web/entity-sources.md` "Entity reference pickers".

Since 2.51.0 the Entity graph opens on its top-level view even when flat roots (users, orphans) would keep it over the
large-graph limit — one synthetic, never-persisted group node per blueprint folds them — and "Show everything" above the
gate lays out only the hierarchy tree (one cluster, hierarchy edges; every edge still drawn), with a clear "too large to
lay out" message if that still fails — `.claude/docs/web/graph.md` "Group roots and the tree-only layout". Since
2.84.0 that layout, on both canvases, nests each subtree beside its parent and packs the trees and one grid per
blueprint (or kind) of the unlinked nodes into a near-square canvas instead of one tall column. Since 2.86.0 the
Entity graph's tree-only layout is framed too: the compact layout reserves each hierarchy frame's room around its
branch, so frames nest and never overlap without separation, and only the frames in view are mounted.

Since 2.60.0 an entity list page and a single read fetch (and reserve) only the rows their answer consults — the
findings' existence checks, the effective team's ownership hops, mirror landings and forward aggregation candidates,
found by running the response's own functions against a recording index and resolved by identity
(`entities/EntityNarrowRead.kt`, `ENTITY_NARROW_READS` default `true`, `false` = the 2.59.0 read; responses
byte-identical, any cap falls back to the whole path) — see `.claude/docs/security.md` "A page or single read fetches
only the rows its answer consults". Since 2.82.0 that includes the entities an aggregation counts because they point at the
one shown (before, their whole blueprints were loaded): an index names them (`.claude/docs/persistence.md` "V66: entity
relation targets"), for a page, a single read and a create's response.

Since 2.69.0 a write judges its document the same way — create, update, sync, bulk and source-sync rows and both import
passes probe exactly the (blueprint, identifier) pairs `entityFindings` named by identity inside their V28-locked
transaction instead of loading every row of every related blueprint, the import's create keeps only the id and stamp (no
read-back, no response), and the create caps are one aggregate statement; a bound or `ENTITY_NARROW_READS=false` is 2.68.0's whole write — see
`.claude/docs/security.md` "A write judges a document against the rows it names, not the rows it might name".

Since 2.52.0 a runner may report the verdict `NOT_APPLICABLE` (its check does not apply to the asset; contract change
request A-CR-1, V62), which derives a seventh current conformance status `NOT_APPLICABLE` — decisive like PASS/FAIL,
held inside the grace period, stale after the freshness window, never a waiver or a `$violations` entry; attestations
stay PASS/FAIL (`.claude/docs/conformance.md` "Not applicable").

Since 2.45.0 a `report` key can be bound to its check ids (pre-2.45.0 keys stay unrestricted and flagged), an ADMIN can
discount a key's runner results (they stop counting toward status) and reset a rule stuck on a high revision, a runner
may name an entity by `id`, SSH and `http://` repository addresses fold to one canonical `https://host/path`, and rule
texts refuse bidi controls (CONTRACT.md T-CR-8..T-CR-11; "Keys", "Discounted results", "Revision reset").

Since 2.44.0 every entity has a read-only **page** addressed by identity — `/entities/<blueprint>/<identifier>`, or
`/entities/view?blueprint=…&identifier=…` for an identity a path cannot carry — resolved through a new exact,
case-insensitive `identifier` filter on `GET /api/v1/entities`, with a **Copy link** action on the page and in the
Entities, Entity graph and Entity hierarchy menus and the SPA's entity links opening it; `/entities/:id/edit` stays the
editor and Hammurabi's address (`.claude/docs/web/entities.md` "Entity page address").

Since 2.18.0 blueprints carry Toadie-only fill-in **tiers** (1–4 on the blueprint, its properties and relations) stored
beside the Port document like `hierarchyRelations` — a visual hint that never changes validation, surfaced as tier dots,
per-view Focus filters and the `$tier`/`$fillTier`/`r.$tier` query reads; see `.claude/docs/port-data-model.md` "Tiers".

Since 2.64.0 the Source locations page shows when each GitHub/GitLab file was last modified in its repository and
whether that is after the import or sync (`GET /api/v1/entity-sources/{key}/remote-state`, V63 `entity_sources` review
rows, `PUT …/{key}/review`, a `source` member on `POST /entities/fetch`): the server reads the provider's PUBLIC API
through `UrlFetcher` only, two calls at a time, cached and rate-limit aware, never with a token —
`.claude/docs/port-data-model.md` "Source locations" and `security.md` "Provider metadata calls".

Since 2.65.0 a source location can be **synced and removed as a whole** (`POST …/entity-sources/{key}/sync/check` +
`…/sync`, `entities/EntitySourceSync*.kt`): every document is compared with the stored entity AND its last synced
version, a row changed on both sides is never preselected, "keep the Toadie version" records the declined copy as the
new baseline, and every write is guarded by the entity's stamp and its link to the location —
`.claude/docs/persistence.md` "Smart source sync of a location" and `.claude/docs/web/entity-sources.md` "Sync from
source and Delete". Port source-sync correctness and its `/api/v1` compatibility guard are specified in
`.claude/docs/persistence.md` ("Source-bound sync") and the modal sections of `.claude/docs/web/entity-sources.md` and
`.claude/docs/web/blueprints.md`.

Since 2.91.0 a single entity's Export JSON and Sync from source ask whether **just this entity or all entities of its
source** are meant, the entity editor suggests source URLs already in use, and a whole-file sync tells an entity the file
does not hold *yet* (`NOT_YET_IN_FILE`) from one it lost — `.claude/docs/web/entity-sources.md` "This entity or the whole
source".

Since 2.63.0 the Port world's **Source locations** page (`/ontology/sources`; `GET /api/v1/entity-sources`, `…/{key}`,
and a `sourceKey` filter on the entity list) lists the distinct `sourceUrl` addresses of the active entities — derived,
no table or migration, a location addressed by the SHA-256 key of its address so the address never reaches a path or a
log, with a client-side Export JSON that refuses above 2,000 entities rather than truncate — see
`.claude/docs/port-data-model.md` "Source locations".

## The sample data

- **`sample-data/`** — two independent commerce/payments demos. Start with the
  [sample-data guide](../../sample-data/README.md) for prerequisites, loading instructions, expected results, and
  cleanup. `sample-data/backstage/commerce-payments/catalog-info.yaml` is a 42-document Backstage catalog loaded through
  `/files/import`, generated from the Port sample through the default conversion mapping (`SampleConversionTest` pins
  it, bar three hand-restored edits that carry its four deliberate reference findings); its shapes and registry
  vocabulary are valid, while four intentional soft reference findings in two rows produce 40 `CREATED` and 2
  `CREATED_WITH_FINDINGS`. `sample-data/port/commerce-payments/` is the Port demo: fifteen dependency-ordered baseline
  blueprints and 76 entities, loaded by its two `load.sh` scripts or `/ontology/import` (plus public saved queries via
  `queries/load.sh`, and the default Backstage conversion mapping `mapping/backstage.json` via `mapping/load.sh` —
  validated by `SampleBlueprintsTest`, see its README), loaded with their public raw-GitHub source references by default
  (2.10.2 — `TOADIE_SOURCE_BASE`, empty for a source-less load). The Port model demonstrates the parallel `composition`
  and `deployment` hierarchies, and since 2.11.0 the `product` blueprint (the commercial offering, linked from systems
  via `system.products`), and since 2.13.0 the `dataset` blueprint plus the `api_adoption`/`dataset_adoption` relation
  entities (declared usage, the `workload` pattern), twenty-four computed properties, and since 2.17.0 the regulatory
  flags (`gdpr`/`pci_dss`/`banking_outsourcing` on service, api, resource and dataset; `cash_flow_impact`/`dora_cif` on
  service — yes/no labels in the registry since V43). Neither demo is seeded: migrations insert no catalog files or
  entity instances; V31 seeds only the protected `_team`/`_user` blueprints, which the Port sample extends.

## Regression stories behind the rules

User audit deltas come from the locked mutation transaction, including overlapping reversals.
Ontology imports audit committed pass-one writes independently of final restoration verdicts.
Keep bootstrap validation conditional on an applicable seed rotation, bound live MFA challenges,
and partition private query browser state per account. The exact invariants and regression
checks live in `.claude/docs/{persistence,security,testing}.md` and `web/CLAUDE.md`.

Catalog mutations and their structural history events commit in one transaction. Keep event
insertion inside the service write, with a required actor; routes emit security audit logs only
after success. Entity writes follow the same rule at exactly five sites (`entity_events`, V51 —
`.claude/docs/persistence.md` "Entity mutations and product history"). Since 2.70.0 each of those that changes a stored
field also stores a VERSION of the entity in the same transaction (`entity_versions`, V64; `ENTITY_VERSIONS_KEPT` 50,
2..100 — `.claude/docs/persistence.md` "Entity versions"), and a failure to store one rolls the whole write back. Since
2.71.0 `GET /api/v1/entities/{id}/versions?field=` reads ONE field's value in every stored version (projected in
PostgreSQL, bound ids, an unreadable stored document reported as `fieldUnreadable` and never as a change, at most two at
once and then a `429` — `.claude/docs/security.md` "Field history"), the REST History entries name the version they
stored, and the Versions page shows the field history. Since 2.72.0 the fifth site is the review mark (V65): every
entity records when and by whom it was last reviewed, and the mark stores no version and bumps no ontology revision —
`.claude/docs/persistence.md` "V65: entity review". Since 2.73.0 the Bulk change page can mark up to 200 selected
entities as reviewed in one go (`POST /api/v1/entities/bulk-review`, one REVIEWED event per row, a bulk mark counts as a
review while a bulk change does not), and the graph and Errors reads take the list's `reviewStatus` filter, decided in
SQL and never from the shared workspace or the cached graph body — `.claude/docs/port-data-model.md` "Bulk mark as
reviewed". Since 2.74.0 the review marker sits beside the entity's name on the Entity graph, hierarchy, matrix, Errors,
source-location, conformance-rule and Versions pages (one overlay request per page, never part of the graph's layout
input) and the graph, hierarchy and Errors pages offer the Review status filter — `.claude/docs/web/entities.md` "Entity
review". Since 2.78.0 an old version can be made current again (`GET`/`POST
/api/v1/entities/{id}/versions/{version}/restore`, dry run and restore): an ordinary strict replace that keeps the
identifier and the source link and stores a new version with the origin `RESTORE`; a version that no longer fits is
refused with its findings and opens in the editor instead — `.claude/docs/persistence.md` "Entity versions". Since
2.79.0 an ADMIN can permanently remove the values a History entry recorded, and those of the entity's other entries for
the same fields (`GET`/`POST /api/v1/entities/{id}/events/{eventId}/redact`); the entry stays and says so —
`.claude/docs/security.md` "Redacting a History entry". Imports retain one transaction per document. Fault-injection tests must prove
history failures roll back the full file state and leave adjacent successful import rows intact.
Preserve no-op PUT suppression, always-recorded syncs, redaction, and truthful concurrent diffs.

Catalog file writes support an optional `X-Expected-Revision` guard in `/api/v1`: the SPA sends
the revision paired with its original detail/list/graph/sync-state read on replace, sync, and
delete. A stale revision gives a typed `409` without changing the file or history; headerless
legacy writes remain accepted and advance the revision. Follow `.claude/docs/persistence.md`
for the atomic service rule and `.claude/docs/web/catalog-files.md` for draft/reseed handling.

Tag-category create, replace, and soft-delete serialize in PostgreSQL before reading registry
state. The ownership check and mutation share one transaction, so overlapping claims cannot
assign a tag to different active categories. Preserve the complete losing category on `409`,
the concurrent 200-category limit, and existing authorization/validation/404 precedence.
See `.claude/docs/persistence.md` and `.claude/docs/testing.md` for locking and regression rules.

Graph-layout writes must wait for a successful baseline load and preserve the complete
`{mode, positions, collapsed}` document, including filtered-out node ids. The dedicated
persistence hook serializes saves, coalesces queued edits, and retains failed local changes
for explicit retry. Preserve ordinary SPA navigation, account isolation, and React Flow's
live drag state; see `.claude/docs/web/graph.md` and `.claude/docs/testing.md` for the lifecycle rules.
Shared HTTP refresh must also respect login boundaries: late responses cannot restore a
signed-out session, replay an old mutation, or clear a newer login.

YAML comparisons in repo sync and Overwrite with YAML must bound both detailed LCS work
and rendered row count. Large inputs fall back to complete stored/replacement YAML panes,
with no truncation or change to confirmation payloads. Limits and regression expectations
are documented in `.claude/docs/web/catalog-files.md` and `.claude/docs/testing.md`.

Outbound catalog fetches have one 10-second deadline across validation/DNS, connection,
headers, and the complete bounded body. Caller cancellation must propagate unchanged;
only the fetch's own deadline and upstream failures become safe 502 problems. Resolve once,
reject any non-public address, and pin direct connections to that validated address snapshot
while retaining the URL hostname for TLS verification. Each fetch owns its connection pool;
proxies, redirects, and connection reuse between fetches must not bypass validation. The whole
exchange uses a bounded worker pool/queue. Native DNS can still ignore interruption and hold
one of those workers until the OS returns; cancellation must prevent a late HTTP request.
See `.claude/docs/security.md` and the regressions in `.claude/docs/testing.md` before changing
this path.

CI regressions include the Errors page with its real report request held pending: loading
spinners must expose a named `status`, not an `aria-label` on a generic span. Heavy catalog
save-flow test fixtures use paste events; keyboard behavior keeps real typing. Preserve the
existing timeouts, coverage floors, and fail-on-flaky policy (see `.claude/docs/testing.md`).

For entering Mantine dialogs, e2e uses `readyDialog(page, title)` to wait for computed opacity
one before interacting: DOM visibility alone can pass before a deferred slide starts. The
Lenses cleanup regression matches mutations to exact resource IDs, asserts their status, and
waits for modal/row disappearance before continuing. `dialog-readiness.spec.ts` holds a real
editor's entrance to pin that distinction without sleeps, click retries, or disabling animations.

One-time password capture also waits for the named creation dialog's entrance and the
reveal control's `aria-pressed=true` state before reading the code block. PR #6's Types
trace showed a completed click followed by capture of the mask and a correct login 401;
the shared helper's suppressed-click regression prevents this without changing authentication.
