# Entity versions (`web/`)

Part of the frontend guide; the rules every page shares are in [`web/CLAUDE.md`](../../../web/CLAUDE.md).

## Entity versions (`pages/EntityVersions.tsx`, 2.70.0)

An entity's stored versions and the comparison of any two — the second reader of what History records as text. Server
contract: `GET /api/v1/entities/{id}/versions`, `…/versions/{version}`, ADMIN `DELETE …/versions/{version}`
(`api/entityVersions.ts`; the spec's `EntityVersion*` schemas). Any authenticated user reads; only an ADMIN sees a
delete. A deleted entity's versions are refused by the server (404), so the page names the entity as not found.

- **Address (a rule).**
  - *Applies when*: `entityVersionsPath` (`utils/entityLinks.ts`) or the `entities/versions` route changes.
  - *Requirement*: `/entities/versions?blueprint=<b>&identifier=<i>[&from=<n>][&to=<m>][&field=<path>]` is a public
    contract (pasted links) and is never renamed. It is ONE query form (it carries every identity a path cannot), two
    segments, so it can collide with neither `/entities/:id/edit` nor `/entities/<blueprint>/<identifier>`; both of
    those, and `entityViewPath`, stay as they are. Neither number: the newest against the one before it; `to` alone:
    that version against the one before it; `from` alone: that version against the newest; both: that pair, swapped when
    reversed; a value that is not a positive whole number is ignored (`utils/entityVersions.ts#resolveComparison`). "The
    one before" is the next older STORED version, so a deleted number is skipped. Copy link writes BOTH resolved
    numbers, so a pasted link keeps meaning the same comparison after newer versions arrive.
  - *Reference*: `utils/entityLinks.ts`, `utils/entityVersions.ts`.
  - *Enforcement*: `utils/entityLinks.test.ts`, `utils/entityVersions.test.ts`, `App.test.tsx`, `pages/EntityVersions.test.tsx`.
  - *Exception*: none.
- **Page.** The entity is found by identity under the entity page's own key `["entities","identity",b,i]` (same triage
  as `ViewEntity`: an identity outside the charsets answers the generic not-found without a request), then every call
  goes by id. `useEntityVersionList` pools the whole timeline once (`listAllEntityVersions`, 100 per request — the
  server keeps at most 100), `useEntityVersion` reads one version (`staleTime: ENTITY_VERSION_STALE_MS`, 30 s: its
  content never changes but it can be DELETED, so an open comparison is fetched again on focus and a version someone
  else deleted becomes the "no longer stored" note instead of staying on screen). Keys
  `["entities","versions",id,"list"|"detail",n]` sit inside `["entities"]`, so every save, sync, import and bulk change
  refreshes the timeline. Entry points: a **Versions** button in the entity page and editor headers, and an item in
  `EntityLinkMenuItems` (Entities row menu, hierarchy row menu, graph node menu), after Open and Copy link.
- **Timeline** (`components/EntityVersionTimeline.tsx`, ten rows a page client-side): Version (a real link to its
  comparison with the one before; "Current" is a text badge) | Change | Origin | Who | When | row menu (compare with the
  one before, compare with the current one, ADMIN "Delete version…" — never on the current version, and no delete
  control at all for a non-admin). `utils/entityVersions.ts#timelineRows` spells a run of deleted numbers as its own
  text row ("Version 6 was permanently deleted") and a missing start as "Versions before N are no longer stored"; the
  server never renumbers, so a gap can only be a deletion. Origins render through a literal-key map (an unknown one
  reads raw).
- **Comparison** (`components/EntityVersionComparison.tsx`): URL-driven — the two pickers navigate, the address is
  always the comparison on screen; the heading takes focus after a navigation (never on first render or a refetch, and
  never when the navigation carries `KEEP_FOCUS`: a delete places focus itself, and on a slow machine the navigation
  commits after that) and the summary line is a polite live region. Fields | JSON switch, and a switch for the unchanged
  fields. The oldest stored version, or an entity with one, shows its own content in a Value column with the note that
  nothing earlier is stored. A number the address names that is not stored is a note ("Version N is no longer stored"),
  never a blank page; the comparison falls back to the default for that side.
- **Field model** (`utils/entityVersionDiff.ts#diffVersions`, pure): driven by the STORED VALUE's shape; the blueprint
  supplies only order, label, the text hint (`format` yaml/markdown/proto or a `spec`) and "declared or not", which is
  what keeps an old version readable after the blueprint changed (an undeclared key shows under its technical id with
  `entities.view.unknownProperty`). Equality is JSON value equality (object key order ignored, array order and a value's
  type significant); only absent and `null` are "not set" — never `isFilledProperty`, or a change the server counted
  would show nothing. Shapes: single-line scalar ≤ 200 characters → exact values; text (a line break, over 200
  characters, or the hint) → `diffLines`; a list of ≤ 100 scalars → members as a multiset then order ("Same values,
  different order"); an object, an array holding an object, a longer list, or different shapes → canonical JSON text by
  lines. Team and relations: a string beside a list is "Same value, written differently" only when the members really
  are equal. Groups: Basics, Properties, Relations, Team.
- **Stored values are TEXT.** Nothing here becomes an anchor, `href` or Markdown. Meaning never rests on colour: every
  row says Added/Removed/Changed/Unchanged, list members carry a visible + or − plus a visually hidden word, line diffs
  carry `YamlDiffView`'s prefixes. Line comparisons inherit the shared `diffLines` limits and fall back to two complete
  named panes; every table is a named `DataTable` (one per group) inside a `Table.ScrollContainer`.
- **Delete one version** (ADMIN): `useDeleteConfirm` + `ConfirmDeleteModal`. The dialog must stay honest about what it
  does not do — a lead sentence (the copy is removed for good, cannot be undone, and the value may still be readable
  elsewhere) and a short list: every OTHER stored version that holds the value still has it; History keeps short values
  (up to 200 characters, members of scalar lists included) in the entries that set and removed it, readable by every
  signed-in user and by integration keys; for an entity with a source link ONLY (`entity.sourceUrl != null`), the copy
  from the last sync (`synced_content`, shown by `GET /entities/{id}/sync`) keeps it until the entity is synced from a
  cleaned source or its source link is removed; and a password or token must be changed at its origin. A pasted secret
  is therefore removed from the entity first, then from each older version that holds it, and rotating it remains the
  real fix. After success: the detail query is removed, only the `list` key is invalidated, and the address drops
  `from`/`to` when it named the deleted version. A 404 (already gone) refreshes the list; a 409 (the newest version) is
  explained in the dialog. Strings: `entityVersions.*` (EN/PL, `locales/{en,pl}/entityVersions.json`); the telemetry
  panel names the new `entity_versions` table.
- **Restore one version (2.78.0, `hooks/useRestoreVersion.ts` + `components/RestoreVersionModal.tsx`).** "Restore version
  N…" in the timeline's row menu and, above the comparison, one button per compared version; never for the current one.
  Opening the dialog asks the server (`GET …/restore`) and compares the CURRENT version with the content the server says
  it would store, through the page's own `diffVersions`/`EntityVersionFieldDiff` (`columnLabels`: "Now: version N",
  "After the restore: version M"). Two notes appear only when they apply: the version had another identifier (the entity
  keeps its current one), the entity has a source link (a later sync may bring the file's values back). **Restore** is
  offered only once the comparison is on screen, and sends the `updatedAt` the dialog compared. A version with findings,
  from the check or from the restore itself, lists them instead of the notes and offers **Open in the editor**; a `409` offers
  **Compare again** (which refreshes the whole entity, so a source link added meanwhile gets its note), never a retry;
  nothing to change and a version no longer stored say so and only close, the latter refreshing the timeline. After
  success, BEFORE the caches are refreshed: the toast names both numbers, the address drops `from`/`to`, focus lands on
  the Timeline heading; a page the person left while the restore ran is never navigated back to.
- **The editor on an old version**: `editEntityFromVersionPath` = `/entities/:id/edit?restore=<n>`, an optional query on
  the unchanged route. `EditEntity` loads the same check and lays the version's values over the stored ones as an UNSAVED
  edit (the form is dirty, so "Mark as reviewed" waits), under a banner and with the check's findings painted; identifier
  and source link stay the entity's. Saving is an ordinary save (origin Edit). A malformed number is ignored, a version
  that cannot be read opens the stored entity and says so, and a sync drops the draft with its banner.
- **Tests:** `utils/entityVersionDiff.test.ts` (one case per rule above), `utils/entityVersions.test.ts`,
  `api/entityVersions.test.ts`, `components/EntityVersionFieldDiff.test.tsx`, `EntityVersionTimeline.test.tsx`,
  `EntityVersionComparison.test.tsx`, `pages/EntityVersions.test.tsx`, and the entry points in
  `EntityView`/`EditEntity`/`EntityLinkMenuItems` tests.

- **Field history (2.71.0, `components/EntityFieldHistory.tsx`, `utils/entityFieldHistory.ts`).** A second Paper under
  the comparison: a searchable, clearable, grouped **Field** `Select` (basics, properties, relations, team —
  `fieldChoices`: the blueprint's STORED properties and relations, never a computed one, plus the stored keys it no
  longer declares found in the two compared versions and the address's own field) and, once one is chosen, a named table
  of that field's value in every stored version, newest first (Version link — the comparison with the version before,
  keeping the field —, When, Who, Value, "Changed here"). **The field is the address's `field=`** (`parseFieldPath`
  mirrors the server's parser: the four envelope names or `properties.`/`relations.` plus an id of 1 to 200 characters,
  the id being everything after the FIRST dot; anything else reads as "unreadable" and sends NO request, the page says
  so); a pick navigates (`entityVersionsPath(..., { from, to, field })`, keeping the raw `from`/`to`), the timeline's
  links, the comparison pickers and the Copy link keep it, and a click that ASKS for the heading moves focus to the **Field
  history** heading EVERY time, also when the address already names that field: the link on a comparison row and a pick
  carry the navigation state `FIELD_HISTORY_FOCUS` (`utils/entityFieldHistory.ts`), and the heading's effect keys on
  `location.key` (never the first render, never a navigation without the state, such as a timeline link that keeps the
  field). The comparison's own focus effect moves focus only when the address names a pair that differs from the one on
  screen: the link's `from`/`to` merely fill in the shown pair, so the Comparison heading does not take focus. Every
  comparison row also links to its field's history (`historyTo` on `EntityVersionFieldDiff`; the link sits in the status
  cell, or in the value cell when a single version is shown, never in the row header, so the row header's accessible
  name stays the bare label; aria-labelled with the field), and the comparison always shows the row of the address's
  field (`pinnedPath`), also when it is unchanged and "Show unchanged" is off, so the "Open the comparison" link of a
  too-long value lands on it. Query key `["entities","versions",id,"field",path]` (inside `["entities"]`;
  `listAllEntityFieldHistory` pools pages of 100; a deleted version also invalidates the field prefix); rows paged ten
  at a time client-side with the same gap/start rows as the timeline. **Row semantics are the server's**:
  `fieldPresent=false` is a dash with the hidden words "Not set", an explicit JSON `null` the words "Empty value
  (null)", `fieldValueOmitted` the words "Too long to show here." plus a link to that version's comparison,
  `fieldUnreadable` the words "Cannot be shown here." (a stored document the database cannot read; its change cell and
  the next version's read "Not compared", a dash with those hidden words — `fieldChanged` is absent for both),
  `fieldChanged` the "Changed here" badge (the oldest stored version says "Oldest stored version" instead and never
  claims a change). One line under the table says that a change is a different stored value (`1` and `1.0` count as
  different here although the comparison shows them alike; an absent value and an explicit null are one "not set" in
  both). Values render as TEXT through the comparison's own `ScalarValue`/`TextBlock`/`ListValue` — never an anchor,
  `href` or Markdown — and a polite `role="status"` line, mounted from the first render and EMPTY until the rows are
  known (its text changes in place; a region that appears together with its text is often not announced), gives
  "{field}: changed in N of M stored versions" (EN one/other, PL one/few/many/other). **The History link (2.71.0):**
  `EntityHistory` shows "View changes" (`entities.history.viewChanges`, aria "View changes made in version N") on an
  entry only when the REST event carries `version` (the server resolves it for the page in one read and omits it once
  the version is no longer stored), through `EventTimeline`'s optional per-item `action` (absent = byte-identical
  catalog output); it opens `entityVersionsPath(blueprint, identifier, { to: version })`. Tests:
  `utils/entityFieldHistory.test.ts`, `components/EntityFieldHistory.test.tsx`, the field cases of
  `EntityVersions.test.tsx`, `EntityVersionFieldDiff.test.tsx`, `EntityHistory.test.tsx`, `EventTimeline.test.tsx`,
  `entityLinks.test.ts`, `api/entityVersions.test.ts`; e2e `entity-versions.spec.ts`.

Review rules of the page: stored text keeps its spaces and line breaks (`white-space: pre-wrap`) and a pair that differs
only at the edges or in line endings carries the "Differs only in spaces or line endings" note
(`FieldDiff.whitespaceOnly`); property and relation ids are read through own-member lookups only (a key named
`__proto__` or `constructor` is data); an unset value is a dash for the eye and "Not set" for a screen reader; after a
delete the list is updated before the address, the deleted version's cached copy is dropped only when nothing watches
it, and focus lands on the Timeline heading (`ConfirmDeleteModal`'s `returnFocus={false}`).
