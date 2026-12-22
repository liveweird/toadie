# Entities (`web/`)

Part of the frontend guide; the rules every page shares are in [`web/CLAUDE.md`](../../../web/CLAUDE.md).

## Entities (`pages/Entities.tsx`, `CreateEntity.tsx`, `EditEntity.tsx`)

Port migration phase 2 (v1.24.0): instances of a blueprint, under the same **Ontology** nav section right after
Blueprints (`appShell.section.dataModel`). `/entities` shows one blueprint's rows at a time — a blueprint `Select` bound
to `hooks/useBlueprintParam.ts` (the `useQuickViewParam` idiom over `?blueprint=`, junk/blank reading as "none chosen")
plus a `q` text filter, its debounced value also riding the URL (`?q=`, `useQParam` — the `?blueprint=`/`?team=` sibling
in the same file) — **the rule (D2): filters of a list view that is a deep-link target live in the URL (`?blueprint=`,
`?team=`, `?q=`); the graph/hierarchy canvases persist per view in localStorage, their catalog siblings' posture** —
and, unlike every registry page in this app, **there is no `isAdmin()` gate anywhere in this feature**: entities are a
shared workspace exactly like catalog files (creator recorded, everyone may create/edit/delete). **The list toolbar is
`components/FilterPanel.tsx`** (`storageKey="entities"`, v2.5.1 — the Files/Users idiom): the required Blueprint
`Select` rides the `aside` slot beside the Filters toggle (no visible label — `aria-label` only, so the header row stays
one line), while Team and Search fold into the drawer (persisted `entities.filtersOpen`); the badge counts only active
Team/Search filters — Blueprint is a required selector, not a narrowing filter, and never counts toward it. With no
blueprint picked the table renders its own "pick a blueprint" `EmptyState` and the list query itself stays
`enabled: false` (`hooks/useEntities.ts`, the CatalogFiles `noKinds` idiom — never fetch an unfiltered, meaningless
page); "New entity" is disabled the same way. Columns (compacted to ≈1140px minimum, so a 1440-wide viewport shows the
whole row — capped to THREE property previews since 2.9.0 to make room for Last sync) are identifier (a mono `Anchor` to
the entity's read-only PAGE by identity, `entityViewPath(blueprint, identifier)` — since 2.44.0; its accessible name is
the identifier itself, the editor stays in the row menu) with the title as a dimmed second line and a
`components/EntityFindingsBadge.tsx` beside it (orange count + tooltip of `field: code`, renders nothing at zero — the
Files name-cell idiom; `SortHeader`'s new `secondary` slot keeps Title sortable from that same header cell), Team, the
selected blueprint's first three string/number/boolean/computed properties at type-aware widths (boolean 110 / number
120 / closed string enum 130 / other string or untyped computed 170 — a read-only preview: booleans as a Badge,
everything else as text, a dash when unset), Updated (`relativeTimeAgo`, with the last review as a dimmed second line
and its own sort control — "Entity review" below), the sortable **Last sync** column (140, 2.9.0 —
`components/SyncStateText.tsx`, the same "No source"/"Never synced"/relative-time + "Local changes" cell the catalog
Files list uses), and the row's Operations kebab (`components/RowActionsMenu.tsx`: Open · Copy link (2.44.0,
`components/EntityLinkMenuItems.tsx`, shared with the graph's node menu and the hierarchy's row menu; Copy link is
omitted without the Clipboard API) · Edit · Export JSON · Sync from source (disabled without a `sourceUrl`) · Delete,
2.9.0) for every row regardless of role. `pages/Blueprints.tsx` rows gain a plain "Entities" link
(`entitiesPath(identifier)`, no count — computing one would mean an extra query per row).

**The editor is schema-driven and has no rows to add, move, or remove.** Unlike the Blueprint editor's foldable
`EditorRowList`s, an entity cannot invent new property/relation ids — the row set is exactly the blueprint's
`schema.properties` and `relations`, fixed for the entity's lifetime, so `components/EntityFormFields.tsx` just maps
over them (Identity / Properties / Relations `Fieldset`s, no add/remove UI at all — plus a trailing **Source**
`Fieldset`, 2.9.0, holding the `sourceUrl` no schema drives, since 2.91.0 with suggestions of the addresses in use). `components/EntityEditor.tsx` is the
`BlueprintEditor` shell (7/5 grid, sticky live JSON preview via `CodePreviewCard`, sticky Cancel/Save) plus one
addition: an orange findings `Alert` on the EDIT page when the loaded entity's stored `findings` are non-empty (the **stale**
surface below). Since 2.9.0 `EntityEditor` also accepts an optional `actions` node rendered in its `PageHeader`;
`EditEntity` fills it with `SyncStateText` plus a "Sync from source" `Button` (disabled without a `sourceUrl`) opening
`components/EntitySyncDialogs.tsx` (2.91.0: it asks first whether this entity or its whole source file is meant, see
[`entity-sources.md`](entity-sources.md) "This entity or the whole source"), whose `onCompleted` re-seeds the form from a fresh detail fetch
(`queryClient.fetchQuery` → `fromEntityResponse` → `setInitialValues`/`setValues`/`resetDirty` — the
`EditCatalogFile`-after-Overwrite-with-YAML idiom: re-seed through a callback, never a `useEffect` on server data).
`CreateEntity`/`EditEntity` each split into a thin resolver (loading/not-found triage) and a `*Form` child mounted ONLY
once its blueprint is known — `useForm`'s `validate` closes over the blueprint's schema and Mantine captures that config
on the form's first construction, so the form component must not exist yet while the blueprint is still loading (the
same reason `EditBlueprint`/`EditCatalogFile` guard their `form.initialize` call, taken one step further here since
VALIDATION itself, not just the initial values, depends on server data).

**Tiers on the Entities surfaces (2.18.0).** The list and the editor read the blueprint's fill-in tiers (see "Fill-in
tiers" above) and change nothing about what is stored or validated. *List*: the Blueprint `Select` renders each option
with its blueprint's `TierDot` (`renderOption`) and, while a Focus is set, narrows to the in-focus blueprints — the
CURRENT pick always stays an option, so an out-of-focus selection never blanks; a `TierFocusSelect` (persisted
`entities.filter.focusTier` through `useTierFocus`, deliberately localStorage like the canvases' Focus rather than a URL
param, since it shapes columns and not rows) sits in the Filters drawer and counts +1 into the badge. The preview
columns are ordered with `byTier` by PROPERTY tier BEFORE the three-column cap (tiered ascending, untiered keep schema
order, computed columns last because they carry no tier), narrowed to in-focus properties while a Focus is set (computed
columns drop out then, they are untiered), and each tiered header leads with its dot. *Editor*: `EntityFormFields`
renders a header only when the blueprint names a tiered property or relation (`fillTier` over the values
`toEntityRequest` would send, so the badge tracks the draft LIVE) — "Filled through tier N", or "Tier 1 incomplete" at 0
(teal at 4) — beside a `TierFocusSelect` (`entityEditor.focusTier`). With a Focus the Properties and Relations fieldsets
keep ONE stable tree in schema order: every field sits in its own wrapper at a fixed position, and out-of-focus wrappers
are hidden with `display: none` (so folded fields stay mounted, keep their draft value and are still part of the
request) behind a "Show {{count}} more field(s)" toggle (`aria-expanded`, `aria-controls` listing the folded wrappers'
ids) (`common.tier.moreFields`, plural forms EN one/other and PL one/few/many/other). A field stays in the visible group
when it is `required` in the schema, carries a finding, has a client validation error, or is a stored key the schema no
longer declares — and the pin is LATCHED for the editor session (cleared only by a Focus change or a remount), so a
field whose error clears while the user types never jumps back into the fold or loses focus; a blueprint WITHOUT tiered
fields ignores a stored Focus entirely (all its fields are untiered, so it would fold everything with no control to undo
it). Every field label leads with `components/TierLabel.tsx` — the dot is `aria-hidden` and contributes no text, so
accessible names and label-based locators are unchanged, and an untiered field renders its bare label.

**The entity page (2.44.0, `pages/ViewEntity.tsx`, `components/EntityView.tsx`).** A READ-ONLY page for one entity,
addressed by IDENTITY, not by numeric id: `/entities/<blueprint>/<identifier>` — or
`/entities/view?blueprint=…&identifier=…` for an identity a path cannot carry — resolved through
`GET /api/v1/entities?blueprint=&identifier=` (`findEntity`; the exact, case-insensitive `identifier` list filter,
`.claude/docs/list-endpoints.md`). Both routes mount the same lazy `ViewEntity`; `EntityView` is keyed by the entity id
because the path form reuses one element across navigations. The page shows the properties in schema order (stored keys
the schema no longer declares after them, `entities.view.unknownProperty`), the relations as `EntityRefLink`s to the
related entities' pages (built from identity alone, no lookup), the computed values
(`EntityComputedFieldset hint={false}`), a Details panel (blueprint, identifier, icon, team — Inherited ownership
read-only with its path —, source, last sync, updated), the orange findings Alert (`EntityFindingsAlert`, shared with
the editor), and — passed as slots exactly like the editor — the Rules section (`EntityRules`, only while ADR
conformance is on) and the History section. Edit opens `/entities/:id/edit`; Copy link (`hooks/useCopyEntityLink.ts`,
the one place a link reaches the clipboard: `null` and so no control without `navigator.clipboard`, a fixed
`entities.toast.linkCopied` toast on success, nothing on a refused write) writes `entityViewUrl` (this origin + the
path). A part outside the identifier charsets answers the generic `entities.notFound` WITHOUT a request or an echo of
the address; no match names the identity (`entities.view.notFound`); a bare `/entities/view` goes to the list (with only
a blueprint, to that blueprint's list). **Stored values become an anchor ONLY through `httpLink`**
(`utils/entityView.ts#propertyDisplay` decides, `EntityPropertyValue` renders: a `format: url`/`labeled-url` value that
`httpLink` refuses — `javascript:`, `data:`, credentials — is plain text, and a `labeled-url` whose display text is not
the address shows the real host beside it, so a label naming one site never hides a link to another; `format: team`
links to the team's page; `yaml`/`markdown`/`proto` are a code block, never rendered as Markdown); a field that carries
a finding shows its value as dimmed plain text plus the server's message, never a link. A link follows the identifier,
so renaming an entity changes its link (the id-based editor link is rename-proof); the entity-list, hierarchy and graph
identifiers, a graph node click, the command palette and a rule's records open this page, while the Errors report, the
bulk-change rows, the import results and the conversion rows keep linking to the editor.

**Entity page address (a rule, 2.44.0).**
- *Applies when*: a route under `/entities/` or `entityViewPath` (`utils/entityLinks.ts`) changes.
- *Requirement*: both addresses (`/entities/<blueprint>/<identifier>` and `/entities/view?blueprint=…&identifier=…`) are
  public contracts — pasted into chat, wikis and other tools — and are never renamed; `/entities/:id/edit` stays the
  only other three-segment route under `/entities/` (the builder falls back to the query form for the identifier `edit`
  in any case, a dot-segment part, and any part holding a slash or backslash, never writing `%2F` in a path, and writes
  a trailing dot of the identifier as `%2E`); the builder owns the fallback rule and every surface goes through it; a
  stored value becomes an `href` only through `httpLink`.
- *Reference*: `utils/entityLinks.ts`. Dev-only caveat: Vite may treat a hard reload of an identifier ending in
  `.js`/`.css` as a module request (the builder's `%2E` blunts it; production serves the SPA fallback).
- *Enforcement*: `App.test.tsx` (the literal-URL tests and the `test.each` builder round trip),
  `utils/entityLinks.test.ts`, `components/EntityPropertyValue.test.tsx`, e2e `entity-links.spec.ts`.
- *Exception*: none.

## Entity review (2.72.0)

Every Port entity is periodically either updated or confirmed unchanged: the server stores when and by whom it was last
reviewed (`lastReviewedAt`, 0 = never, and `reviewerName`/`reviewerDeleted`/`reviewerServiceAccount`, present together
or absent) and a global policy of two day counts (`.claude/docs/persistence.md` "V65: entity review"). **The client
never compares a date with a threshold**: the status (current, due, overdue) comes only from the overlay
`GET /api/v1/entities/review-status` (the ids of the due and the overdue entities) and from the server's `reviewStatus`
list filter, so the marker and the filter cannot drift. A creation, a content change (an edit, an import, a source sync,
an MCP write) and **Mark as reviewed** restart an entity's timer; a bulk change does not.

- **The marker.** `components/ReviewStatusIcon.tsx` renders nothing while current or while the status is unknown, a
  yellow clock when due and a red clock with an exclamation mark when overdue — a `role="img"` with an accessible name
  and a tooltip carrying the same words plus "last reviewed {date}" where the surface holds `lastReviewedAt` (colours:
  "The colour vocabulary" above). It sits beside the findings badge on the Entities list rows, right after the name on
  the entity page (`PageHeader`'s `titleMarker`, outside the heading so its accessible name stays the title) and in the
  editor's header actions (whose title is not the name). `hooks/useEntityReviewStatus.ts` is the one overlay read
  (`["entities", "reviewStatus"]`, 60 s stale, `retry: false`): a pending or FAILED overlay simply shows no marker, it
  never breaks the page that asked. Because the key sits under `["entities"]`, every entity mutation, mark and policy
  save refreshes it.
- **The marker on the other surfaces (2.74.0).** Each page calls `useEntityReviewStatus()` ONCE and hands `statusOf` (or
  the looked-up status) down — never a request per row or node — and reads it by the entity's numeric id: the **Entity
  hierarchy** rows (after the title, `node.entityId`), the **Entity matrix** row, column and parent headers
  (`EntityMatrixTable`'s `Identity`: a flex title line pinned to one text line, `block-size: 1lh`, with the slightly
  taller icon centred over it, so no row or column changes size; in the sideways column headers the glyph is turned back
  upright), the **Errors** entity rows (after the identifier), the **source location** page's member rows, the **conformance
  rule** page's records table, and the **Versions** page header (beside the identifier in the description, the heading
  stays "Versions"). The **Entity graph** stamps `data.review` on the nodes ALREADY on the canvas
  (`utils/entityGraph.ts#stampReviewStatus`, by `entityId`, entity-type nodes only — a synthetic group node gets none, a
  collapsed node shows its own status, never its hidden descendants') from an effect of its own, and the canvas rebuild
  reads the latest lookup through a ref: the overlay is never part of the layout job or of `baseLayout`, so a late or
  changed overlay (a mark) neither re-runs dagre, refits the view nor remounts a node (`EntityGraph.layout.test.tsx`
  pins those, and the stamps surviving a rebuild), and a stamped node keeps its own position and drag flags;
  `EntityGraphNode` shows it after the title, outside the details tooltip's target (the marker has a tooltip of its
  own). A marker adds its words to the accessible name of a node (like the findings badge) only while the entity is due
  or overdue; with no status the names the tests and e2e locators use are unchanged. Left out on purpose: reference
  pickers, `EntityRefLink` (identity only — it has no entity id, so the entity page's relation values, the matrix
  details drawer and the Errors report's shared-repository links carry none), import and conversion result rows and the
  command palette; the bulk-change page's target rows got theirs with bulk "Mark as reviewed" (2.73.0).
- **The Review status filter on the canvases (2.74.0).** The Entity graph, Entity hierarchy and Errors pages offer the
  list's `ReviewStatusSelect` in their Filters through the shared hook, opted in per page:
  `useEntityGraphFilterState(…, { review: true })` stores the choice per view (`<viewKey>.filter.review`, not the URL,
  like their other filters), sends it as `values.reviewStatus` (part of the query key; the server decides who matches)
  and counts it in the badge; without the option `controls.setReview` is absent and a stored value is ignored — the
  Backstage export, whose request knows no such filter. The canvases hand it to `BulkChangeButton` (`?reviewStatus=`).
  On Errors it narrows the entity rows, like `q`.
- **The Entities list.** The last review is a dimmed second line in the **Updated** cell ("Reviewed 3 months ago",
  "Never reviewed" for 0, the full date and reviewer in the native `title`) with its own sort control ("Reviewed",
  `lastReviewedAt`) in that header through `SortHeader`'s `secondary` slot — no extra column: the Updated column took 40
  px (180) from the identity, team and last-sync columns (240/160/130) so the table's minimum stays where it was and a
  1440-wide viewport still fits; a header with a secondary control may wrap (`white-space: normal`) instead of bleeding
  into its neighbour. The **Review status** filter (`components/ReviewStatusSelect.tsx`, in the Filters drawer, counted
  in the badge) is `?reviewStatus=overdue|due|due-or-overdue|current` (`useReviewStatusParam`, junk reads as no filter;
  `utils/reviewStatus.ts` maps a choice to the repeated server `reviewStatus` values) — URL-carried like `?team=`/`?q=`.
- **Mark as reviewed** (row menu, entity page header, editor header): `hooks/useMarkReviewed.ts` +
  `components/MarkReviewedModal.tsx` (the `useDeleteConfirm`/`ConfirmDeleteModal` split) confirm, then
  `POST /api/v1/entities/{id}/review` with the `updatedAt` of the copy the person was LOOKING at, toast, `["entities"]`
  invalidated. A `409 urn:toadie:entity-changed` (`isEntityChanged`) says the entity changed since it was opened and
  offers **Reload** — never a retry and never an unguarded mark. The editor sends the `updatedAt` its form was seeded
  from (a pinned `useState`, moved only by a re-seed: a sync or the 409's Reload, which re-reads the detail into the
  CLEAN form) and its button is disabled while the form has unsaved changes, so unsaved input is never touched.
- **History.** A `REVIEWED` event reads "Marked as reviewed." (`entities.event.reviewed`, with its actor like every
  entry; one row of a bulk mark carries `origin: bulk` and reads "…in a bulk action"); a mark stores no version, so it
  never links to a comparison.
- **Review policy page** (`pages/ReviewPolicy.tsx`, `/review-policy`, Port world, Dictionaries section, visible to
  everyone): non-admins read the two periods and who may change them, an ADMIN gets the two day inputs
  (`utils/reviewPolicyForm.ts` mirrors the server's `1 <= should < must <= 3650`; `403` before `400`) and one Save →
  `PUT /entity-review-policy`, which also invalidates `["entities"]` (every status moved at once). Query key
  `["entityReviewPolicy"]`.
- **Strings** live in the `entityReview` namespace (EN/PL) plus `entities.event.reviewed*`; the stripped-on-import keys
  (`lastReviewedAt`, `reviewer*`) are in `utils/ontologyImport.ts`'s `COMMON_STRIP_KEYS`.
- **Bulk mark as reviewed (2.73.0)** — the bulk page's (`pages/EntityBulkChange.tsx`) second action, **Mark as
  reviewed**, beside **Change a field** (called "Confirm" until 2.73.0), for the same selection (up to 200).
  `components/EntityBulkReviewModal.tsx`: ONE confirm that names the count (no preview step — a mark changes nothing in
  the entity), `POST /api/v1/entities/bulk-review` with the ids ONLY (the tree's Entity-graph nodes carry no
  `updatedAt`, so a bulk mark is unguarded; the single mark's `expectedUpdatedAt` is the guarded path), then
  `components/EntityBulkReviewResults.tsx` — a table in `EntityBulkResults`' shape (`BulkResultEntity` shared; REVIEWED
  teal, STALE "Skipped" and ERROR "Failed" red) with the server's message. Reviewed rows leave the selection, the
  skipped and failed ones stay for a retry; a 400 offers the confirm again; a timeout or 5xx is "result unknown" and is
  never retried from the dialog (the `["entities"]` prefix is invalidated on settle either way, like the bulk change). **The
  Entities list's Review status filter is carried to the page** (`BulkChangeButton` `reviewFilter` → `?reviewStatus=`,
  `utils/entityLinks.ts`): `useReviewStatusParam` reads it, `getEntityGraph` sends it as the repeated `reviewStatus`
  (part of the graph query key, so it refetches), the Filters drawer shows the same `ReviewStatusSelect` (counted in its
  badge), and a blue banner under the blueprint pills names the active filter with a one-click **Show all** — without it
  "Overdue" then Bulk change would silently list everything. The server applies it to ancestor context rows too, like
  `q`/`team`. Each target row carries the review marker from the overlay. Strings: `entityReview.bulk.*`.

## Users and teams (v1.26.0)

Phase 4 of the Port data-model move makes `team` real ownership instead of a free string.
`utils/systemBlueprints.ts` names the two seeded system blueprints (`TEAM_BLUEPRINT = "_team"`,
`USER_BLUEPRINT = "_user"`) and `referenceTargetOf(format)` maps `format: team`/`format: user`
onto them. `components/EntityOptionsSelect.tsx` is the target Select/MultiSelect extracted
from `EntityRelationField` (now a thin wrapper; its lazy loading is under "Entity reference pickers" above) and reused by `components/EntityTeamField.tsx`
(replacing the old free-text `TagsInput` in `EntityFormFields`'s Identity fieldset) and by
`EntityPropertyField`'s `ReferencePropertyField` helper (`format: team|user` properties, scalar
or array). `EntityTeamField` branches on the owning blueprint's `ownership`: Direct/absent
renders a MultiSelect over active `_team` entities (labelled by `ownership.title` when set);
Inherited renders read-only pills of the entity's own EFFECTIVE `team` (computed server-side at
read time, `utils/entityForm.ts#teamValuesOf`) plus a hint naming the `ownership.path` — no
fetch, since nothing here is editable. `utils/entityForm.ts#toEntityRequest` omits `team`
entirely on an Inherited blueprint, matching the server's `TEAM_NOT_ALLOWED` rule.

**Findings paint the fields, not just the Alert.** `utils/entityFieldFindings.ts` indexes an
entity's `findings` by their wire `field` (`team`, `properties.<id>`, `relations.<id>`) and
`entityFindingProps` spreads the same orange finding skin `utils/findingProps.tsx` uses for the
catalog editor (spread AFTER `getInputProps`, `hardError` always wins) — `TEAM_TARGET_MISSING`
gets a localized message, every other code shows the server's own. `EntityEditor` merges the
loaded entity's STALE findings with a just-rejected save's findings
(`api/entities.ts#entitySaveFindings`, read defensively off the 400 body's `findings` member via
`ApiError.body`) through `dedupeEntityFindings` (by `field`+`code`) for one Alert (title
`entities.rejectedTitle` when the save was the source, `entities.staleTitle` otherwise) and one
findings index threaded into `EntityFormFields`. `hooks/useEntitySave.ts` exposes `findings`
(cleared at the start of every submit) alongside the existing `error`/`submitting`.

**Team column and filter.** `pages/Entities.tsx` renders a Team column (gray light Badges,
`utils/entityForm.ts#teamValuesOf`) right after Title, and a Team filter Select fed by
`useEntityOptions(TEAM_BLUEPRINT)` bound to the URL's `?team=` (`hooks/useBlueprintParam.ts`'s
internal `useUrlParam` generalized to also export `useTeamParam` — the `?blueprint=` sibling);
`hooks/useEntities.ts` and `api/entities.ts#listEntities`/`getEntityGraph` thread `team` through
to the server's own EFFECTIVE-team-or-self-`_team`-match filter. Since v1.30.0 that server-side
match already covers Inherited ownership (the team computed along `ownership.path`, the same
value the Team chip shows), so neither this filter nor the Entity graph's own Team filter below
carries a caveat about Inherited rows going missing from a team-filtered list or graph.

## Computed properties (v1.27.0)

Phase 5 of the Port data-model move: the server now EVALUATES `mirrorProperties`,
`calculationProperties` and `aggregationProperties` at entity read time, so a GET/list/create
response's `properties` already carries their values alongside the stored ones — the SPA never
computes anything itself. `utils/computedProperties.ts` is the client-side vocabulary:
`computedDefinitions(blueprint)` flattens a blueprint's three definition maps into one list, in
mirror → calculation → aggregation order (Port's own document order); `computedPropertyIds`
is the id set (mirror/calculation/aggregation ids share ONE namespace with schema properties —
`utils/blueprintFormValidation.ts`'s `combinedPropertyIds` rule); `computedValuesOf(entity, blueprint)`
reads `entity.properties[id]` for every declared id (present-or-`undefined`, never omitted —
the fieldset renders one row per DEFINITION); `previewComputedColumns(blueprint)` is every
mirror/aggregation property plus only the string/number/boolean-typed calculations (their
output type is the one thing a definition states ahead of evaluation; array/object
calculations need a wider cell than a fixed-width preview column offers).

**Read-only, never form state.** `components/EntityComputedValue.tsx` renders one value —
absent (the server's evaluation-failure outcome, never `null` or a thrown error) as the dimmed
localized "Not available"; boolean as the list's True/False Badge; string/number as plain
`Text`, or a `Badge` tinted via `utils/portColors.ts#portColor(colors[String(value)])` when the
calculation is `colorized`; array as gray pills (an object item renders as inline JSON `Code`);
object as a pretty-printed JSON `Code` block. `components/EntityComputedFieldset.tsx` wraps it
in a `Fieldset legend="Computed"` (`role="group"` name "Computed" — e2e locates it that way),
one row per definition: title, a kind Badge (Mirror/Calculation/Aggregation, localized), the
value, and a fixed "not editable here" hint — the `EntityTeamField` Inherited-pills template
one level up. `EntityFormFields`'s optional `computed?: Record<string, unknown>` prop renders
the fieldset LAST, after Relations, only when a value map was supplied AND
`computedDefinitions(blueprint)` is non-empty; `EntityEditor` threads it through unchanged.
`EditEntity` passes `computedValuesOf(entity, blueprint)`; `CreateEntity` passes nothing (a
brand-new entity has no evaluated values yet), so its editor never renders the section at all.

**Strip on save.** `utils/entityForm.ts#fromEntityResponse` excludes computed ids from the
"stored key the schema no longer declares" fallback (never fabricates an `unknown: true` raw
JSON draft for one — there is nothing to re-edit), and `toEntityRequest` skips any computed-id
draft defensively before building the wire body — belt-and-braces around the server's own
`COMPUTED_PROPERTY` 400, which rejects a create/update that tries to send one back regardless.

**List columns.** `pages/Entities.tsx`'s preview columns are the blueprint's schema
string/number/boolean properties FIRST, then `previewComputedColumns(blueprint)`, the combined
list capped at the existing `MAX_COLUMN_PROPERTIES` (4) — a computed column can therefore push
a schema column out, or vice versa, depending on which comes first and how many of each a
blueprint declares. Computed cells render through the same `EntityComputedValue` the editor
uses; schema cells keep their pre-v1.27.0 inline rendering (`schemaPreviewCell`).

## Entity history (`components/EntityHistory.tsx`)

The catalog history's twin for Port entities (server: `GET /api/v1/entities/{id}/events`,
`api/entities.ts#listEntityEvents`), rendered in a full-width **History** section under the Edit page's two columns
(`EntityEditor`'s optional `history` prop; `CreateEntity` passes nothing). Same shell (`EventTimeline`) and body-line
vocabulary (`utils/eventChanges.ts`), own query, sentences and labels:

- **Query key** `["entities", "events", id, page]`, page size 10, newest-first and never re-sorted. It sits inside the
  `["entities"]` prefix, so the entity save (`useEntitySave`) and sync (`SyncEntityModal`) flows refresh it with no
  extra invalidation.
- **Sentences** go through LITERAL keys (`entities.event.*`: created, createdImport, updated, updatedImport,
  updatedImportDeferred, updatedCascade, updatedRestore (2.78.0, names `restoredVersion`), synced, syncedChanges, deleted) selected by `type` and `params.origin`
  (`import`, `import-deferred`, `cascade` — the cascade sentence names `causeBlueprint`/`causeFrom`/`causeTo` and falls
  back to plain "updated" without them); an unknown origin or event type degrades to the plain sentence / the raw type,
  never blank. Extra lines: `more` ("…and N more fields") and `cascaded` ("N referring entities updated"), both
  pluralized (`entities.history.*`, PL one/few/many/other).
- **Field labels**: the envelope fields reuse `entities.field.*`; `properties.<id>` / `relations.<id>` take the TITLE
  the blueprint gives them (what the form shows) and fall back to the raw id once the blueprint no longer declares it
  (the entity can outlive a property).
- **Actor suffix** (`common.history.actor.*`): "(integration client)", "(revoked integration client)" for a deleted
  service account, "(deleted)" for a deleted person. Applied ONLY here — the catalog history stays byte-identical.
- **Remove recorded values… (2.79.0, ADMIN; `hooks/useRedactEvent.ts` + `components/RedactEventModal.tsx`).** Shown on an
  entry that still records a value (`utils/eventChanges.ts#recordsValues`), beside "View changes"; a non-admin renders no
  control and no dialog. The dialog counts the entity's other entries with values for the same fields first (Confirm
  waits for it; a count that FAILS is said and still lets this one entry be cleaned), offers them as a tick box that
  starts unticked, and lists where the value may still be, the entity itself first: while it holds the value, the next
  change records it again. Success
  refreshes ONLY `["entities","events",id]` (the editor around it may hold unsaved input) and moves focus to the History
  group, because the opener is gone. A blanked entry keeps its sentence (a rename cascade's, which named both identifiers, becomes the plain "updated" one) and adds "Values removed by an administrator on …"
  from `params.redactedAt`; who did it is in the audit log only.
- **Pre-history footer** (`EventTimeline`'s `footer` slot): entities that predate the history carry no CREATED event, so
  on the LAST page, when its oldest event is not CREATED (or there are no events), a note names
  `entity.creatorName`/`createdAt` ("…before change history was recorded. Earlier changes are not shown."). Never on
  earlier pages, never on a failed load.
