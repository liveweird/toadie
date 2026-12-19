# Bulk change (`web/`)

Part of the frontend guide; the rules every page shares are in [`web/CLAUDE.md`](../../../web/CLAUDE.md).

## Bulk change (`pages/EntityBulkChange.tsx`, 2.38.0)

One operation on ONE field of up to 200 entities of ONE blueprint, over `POST /api/v1/entities/bulk-change` (+ `/check`,
the dry-run) — server rules in `.claude/docs/port-data-model.md` "Bulk change". Any authenticated user (no `isAdmin()`
gate, like every entity feature); no bulk log and no undo; computed properties, `identifier`, `title`, `icon`,
`sourceUrl` and an Inherited blueprint's `team` are never offered.

- **Route and entry.** `/entities/bulk-change` (lazy page, registered beside the entity routes, no sidebar leaf —
  `worldOf` resolves it under Entities by the `/entities` prefix).
  `utils/entityLinks.ts#entityBulkChangePath({blueprint, q, team})` is the one spelling;
  `components/BulkChangeButton.tsx` (a router link) rides the Entities header (carries `?blueprint=&q=&team=`) and the
  Entity graph / Entity hierarchy toolbars (the ONE visible blueprint when exactly one pill is shown —
  `utils/entityBulk.ts#singleVisibleBlueprint` — plus the canvas's `q` and `team`). State lives in the URL
  (`useBlueprintParam`/`useQParam`/`useTeamParam`, the D2 rule); the query bar is the canvases' shared `useEntityQuery`.
- **Header.** `CollapsibleHeader` with Filters (`EntityGraphFilterControls showFocus={false}` — one blueprint is picked,
  so no tier Focus) and Query sections, the `HierarchyPicker` (own stored `entityBulk.hierarchy`) and Expand/Collapse
  all. Below it the always-visible single-choice `components/BlueprintPickPills.tsx` (radios in the `BlueprintPills`
  shape and caption style). No blueprint picked (or an unknown one) = a "pick a blueprint" `EmptyState` and no graph
  request.
- **Tree.** `getEntityGraph({blueprints: [target, ...ancestors], q, team, query})` under
  `["entities","graph","bulk",target,…]` (a placeholder is kept only within the same blueprint), `buildEntityHierarchy`
  for the selected hierarchy, then `pruneToBlueprint` keeps the target blueprint's entities plus the ancestors that have
  a target beneath them (`ancestorBlueprints` follows `hierarchyRelations[hierarchy]` → relation target upward,
  loop-safe) and `flattenTree` + `VirtualTreeList` render it. **Deliberate:** `q`, `team` and the query filter the
  ancestor context rows too (they ride the one graph request), so a target whose ancestor is filtered out shows as a
  ROOT rather than under it — the selection arithmetic is unaffected (a context row only ever stands for the targets
  beneath it that are shown). A **target** row's checkbox selects the entity; a **context** row (an ancestor, never
  changed) carries a **tri-state** checkbox over every target in its WHOLE subtree, collapsed or not
  (`checkState`/`withSelection`); the header checkbox selects all shown targets. The selection is a Set of entity ids
  owned by `BulkSelection`, mounted with `key={blueprint}` (a pill switch starts empty); what counts is selected ∩ shown
  targets, DERIVED each render, never an effect. `BulkSelection` stays mounted through the loading and empty states
  (they render INSIDE it), so the selection — and an open dialog with its result — survive the tree going empty (a
  no-match search, a transient load error, a refetch after the change emptied a filter or query) and come back with it.
  The sticky `.stickyActions` bar (inside a padded `Paper`, outside the `overflow-x` tree surface) shows "Selected: N", **Mark
  as reviewed** and **Change a field**, both disabled at 0 or above 200 (`MAX_BULK_CHANGE_ENTITIES`) with a red hint.
- **Modal** (`components/EntityBulkChangeModal.tsx`, mounted only while open with a snapshot of the targets). Step 1:
  the field `Select` (properties, relations, Team — grouped, plus, since 2.46.0, a "No longer declared" group: the keys
  `POST …/bulk-change/stale-fields` found on the selection — `fetchEntityBulkStaleFields` under
  `["entities","bulk","staleFields",blueprint,ids]`, `undeclaredBulkFields` — each labelled with how many selected
  entities store it; picking one selects Clear, the only operation it enables (`BulkField.undeclared`), a discovery cut
  at its 100-key cap (`truncated`) adds one dimmed note, and a failed discovery is one dimmed note while the declared
  fields keep working; a Clear row of such a key shows no values — `valuesOmitted`, its note reads "too long, or the key
  is no longer declared"), the operation `SegmentedControl` (Set / Clear / Add items / Remove items; Clear disabled for
  a required field, Add/Remove only on a list field — `bulkFields`/`operationsFor`), and the value through the editor's
  OWN `EntityPropertyField`/`EntityRelationField`/`EntityTeamField` over a throwaway `useForm` seeded by
  `blankEntityForm` (no declared defaults prefilled); the wire value is `toEntityRequest` → `bulkValueOf`. The throwaway
  form has NO `validate` rules and no blur validation (Mantine captures a rule set once, and the ADD/REMOVE rules
  differ): **Preview validates the picked field itself** with `utils/entityForm.ts#entityFieldError` over `valuePaths`,
  setting errors with `form.setFieldError`. For **ADD/REMOVE** the typed list is a DELTA, so only the per-item rules
  apply (`itemsOnly`: item type/enum/number/boolean, object shape) and the whole-array minItems/maxItems/uniqueItems are
  skipped — the server judges the AFTER document; a SET keeps the whole-array rules. **CLEAR skips validation entirely**
  (its value widget is unmounted) and switching the operation clears the form's errors. A blank value never previews — **blank
  is never an implicit clear**, CLEAR is its own operation. Step 2: the dry-run preview table. Step 3: the result table
  (`components/EntityBulkResults.tsx`, the `OntologyImportResults` shape: UPDATED teal, UNCHANGED gray,
  INVALID/STALE/ERROR red; before → after; the server's message verbatim, `valuesOmitted` as a note). The **check**
  request carries no stamps (graph nodes have none); the **apply** sends EVERY selected entity with the `updatedAt` the
  preview returned for it (none when the preview returned none), so an entity edited after the preview comes back
  `STALE` instead of being overwritten (pinned in the modal test). Apply is disabled when the preview predicts no
  `UPDATED` row but stays enabled when some rows fail (the summary states both counts). Request-level failures are fixed
  vocabulary (`utils/entityBulk.ts#bulkErrorMessage`: 400 / 429 / generic). **An apply whose outcome is unknown**
  (`isOutcomeUnknown`: a timeout, a network failure or a 5xx — the writes are per-row transactions, so some rows may be
  saved; any 4xx was refused before the first write) shows "the result is unknown… go back and preview again" and **disables
  Apply**, so the old preview's stamps are never re-sent; Back and a fresh Preview re-arm it. While a check or apply is
  in flight Esc, the overlay and the X are ignored.
- **After the run** `["entities"]` is invalidated (list, graph, options, history) from the apply mutation's OWN
  `onSettled` (success AND failure, so it survives the dialog unmounting; toast and `onApplied` stay success-only) and
  the page keeps ONLY the not-done rows selected (everything but UPDATED/UNCHANGED), so the failed ones can be retried;
  a success toast shows when anything was updated. A source-bound entity reads as locally changed afterwards (the server
  keeps its source reference). History shows the change as `entities.event.updatedBulk` (origin `bulk`,
  `EntityHistory.tsx`).
- **i18n** area `entityBulk` (EN/PL, literal keys incl. the status/operation `Record<…, ParseKeys>` maps; Polish plurals
  one/few/many/other on the count-bearing keys). **Tests**: co-located for `utils/entityBulk.ts`, `BlueprintPickPills`,
  `EntityBulkResults`, `EntityBulkChangeModal`, `BulkChangeButton`, the page, and the three entry surfaces.
