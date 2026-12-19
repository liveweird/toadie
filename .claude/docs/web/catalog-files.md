# Catalog files: sync, hierarchy, history (`web/`)

Part of the frontend guide; the rules every page shares are in [`web/CLAUDE.md`](../../../web/CLAUDE.md).

## Source references & repo sync (`components/SyncCatalogFileModal.tsx`)

**Bounded YAML comparison.** Repo sync and Overwrite with YAML share `utils/yamlDiff.ts`
and `components/YamlDiffView.tsx`. Detailed LCS is allowed only up to **200,000 combined
UTF-16 code units**, **2,000 combined lines**, and **250,000 matrix cells** (including
the sentinel row/column). Check character size before splitting and all limits before
allocating the matrix. These are presentation budgets, not catalog validation rules.
Above any limit, show a localized explanation and the **complete** stored/replacement
canonical YAML in two named, keyboard-scrollable panes, with one text block per document
instead of a DOM node per line. Never truncate the submitted document or imply that an
omitted detailed diff means equality. Canonical equality, side attribution, soft findings,
explicit confirmation, and overwrite's `sourceUrl` preservation keep their existing semantics.
This bounds detailed comparison and DOM row creation; parsing, canonical rendering, and
displaying the complete fallback text still scale with input size.

Each file may carry a `sourceUrl` (its repo copy's https URL) — envelope state beside the document, never in the
YAML/round-trip. `utils/sourceUrl.ts` (2.9.0) is the ONE shared home for the grammar: `sourceUrlProblem(value)` (the
inline validation rule, used by both the catalog and entity form validations) and `normalizeSourceUrl` (GitHub/GitLab
blob-link rewriting, moved here from `utils/catalogImport.ts` and reused by both import pages' fetch-from-URL fields).
The editor's `SourceFieldset` edits it — since 2.10.1 `components/SourceFieldset.tsx` is the ONE shared component (the
`TextInput` + `Fieldset`, `MAX_SOURCE_URL_LENGTH`, and the `BELOW_INPUT` char-count layout), taking
`legend`/`label`/`hint`/`placeholder` already translated by the caller plus
`inputProps = form.getInputProps("sourceUrl")` — never the form itself, so the component carries no per-feature
form-value type or i18n-namespace knowledge; `CatalogFileFormFields.tsx`, `EntityFormFields.tsx`, and
`BlueprintFormFields.tsx` are its three callers (`sourceUrl` in the form values; the pages share ONE strict-save →
Save-anyway flow, `hooks/useCatalogFileSave.ts`, sending `{ ...toCatalogFileRequest(values), sourceUrl }` while `/check`
keeps receiving the PURE document); the import page tracks `fetchedFrom` (set on a successful URL fetch, cleared by any
text change) and passes it to `importCatalogFiles` so fetched batches store referenced-and-synced. The Files list adds
the sortable **Last sync** column (`SyncStateCell`: "No source" / "Never synced" / `relativeTimeAgo`
(`utils/relativeTime.ts`, `Intl.RelativeTimeFormat` — the ONE relative-time util) + the orange "Local changes" badge via
`hasLocalChanges`, `utils/syncComparison.ts`) and passes `onSync` to `CatalogFileOperations` only for sourced rows (the
optional prop — Hierarchy never passes it). The modal loads the detail, `GET /files/{id}/sync` (the baseline), and the
repo copy via the existing `POST /files/fetch` + `parseCatalogYaml` + `pickRepoDocument` (`utils/catalogImport.ts` —
single-doc as-is, multi-doc by identity), compares everything through the CANONICAL `catalogInfoYaml` render (the pure
`compareSyncSides` in `utils/syncComparison.ts`: repo≠baseline = changed in repo; `hasLocalChanges` = changed in Toadie;
current=repo = in-sync, confirm disabled), renders a hand-rolled LCS line diff (`utils/yamlDiff.ts` — no diff
dependency) through `components/YamlDiffView.tsx` (a named `role="group"`, keyboard-focusable scroll region), warns via
`POST /files/check` findings, and confirms into `POST /files/{id}/sync` (server-side always-waive) — toast + close
FIRST, then the `["catalogFiles"]` invalidation (the modal's repo queries are keyed OUTSIDE that prefix so no outbound
re-fetch fires), with Esc/overlay blocked while the POST is in flight (the ConfirmActionModal busy-guard idiom). A
missing reference is the Errors report's `SOURCE_MISSING` class (`utils/errorClasses.ts` "source" pill).

**Catalog edit revisions.** The catalog detail/list/sync-state reads and stored graph nodes carry a
per-file `revision`. `api/catalogFiles.ts` requires it for every SPA replace, sync, and delete
call and sends `X-Expected-Revision`. The edit page pins the revision to the form's initial
document; background query refetches must not rebase a draft, and Save anyway reuses that same
revision. Only an explicit successful overwrite/sync followed by a detail reload reseeds both
form and revision. Overwrite and sync modals guard the revision of the copy they display; sync
fetches the URL from its loaded detail and refuses a detail/sync-state revision mismatch. List
and Hierarchy deletion use the revision captured with the confirmed row. A typed catalog
revision `409` keeps the draft/modal visible with localized reload guidance; it must not be
mistaken for an identity conflict or retried silently. Older API clients may omit the header
under the v1 compatibility rule, so they remain responsible for their own lost-update defense.
The conversion imports (Export to Backstage → `POST /files/import`) send per-file `expected` revisions
from the conversion rows; a changed file is a `STALE` row, never an overwrite.

## The hierarchy view (`pages/Hierarchy.tsx`)

The `/hierarchy` **Hierarchy** view (Backstage nav, v2.3.0): the workspace as collapsible containment trees over the
SAME `GET /files/graph` data (query key `["catalogFiles", "graph", filters.values]` — shared cache with the Graph page
while the two views' filter states match, refreshed by every catalog mutation), with `CatalogToolbar`'s HEADER mode
(2.4.2 — it renders the page's whole title row: Filters, Visibility and the lens picker, with Expand/Collapse all as
icon buttons and the Pinned badge riding `children` on that SAME row; see the list-page template — the filters select
which entities are SHOWN, so the tree nests only what is on screen: filtered to one kind, its rows sit FLAT at the root,
since a parent the filter hid takes its containment edge with it); rows are ~36px with a hover tint (`.treeRow`) and a
quiet branch guide per depth level (`.treeLine`, a repeating gradient over the depth × 35px indent). The pure shaping is
`utils/hierarchy.ts` (`buildHierarchy`): containment edges only
(`subcomponentOf`/`system`/`domain`/`subdomainOf`/`parent`+inverted `children`, and the multi-valued `memberOf`+inverted
`members`), MOST-SPECIFIC single placement (subcomponentOf beats system; group membership is the one multi-parent
exception), MISSING parents render as dimmed placeholder subtrees (containment-participants only — owner/dependsOn
virtual nodes stay out), and cycles break by promoting the sorted-first island node to a root. Rows are FLAT (2.20.1):
`utils/treeRows.ts#flattenTree` turns the visible forest (pin and folds applied) into `TreeRow`s
`{item, path, key, depth, hasChildren, collapsed}` using the same `pathKey` chain the old recursive renderer built, so
collapse keys, `branchKeys` (Collapse all), `findPlacement` and the pin are unchanged (collapse state is keyed by PATH,
so a User under two Groups folds independently; collapsed branches unmount rather than Mantine-`Collapse` — happy-dom
can't see through Collapse's accessibility hiding). `components/VirtualTreeList.tsx` wraps each row in a `.treeLine` div
carrying `--tree-depth` and renders the list through `hooks/useVirtualRows.ts`: up to 300 rows every row simply flows;
above that only the rows in view (+12 overscan) are mounted, absolutely positioned (`translateY`) inside a
`position: relative` box as tall as the whole list, with MEASURED heights (rows wrap) and the window — not an inner
scroller — as the scroll container. Tab order and the page's row menus therefore cover mounted rows only. The hook takes
a `getKey(index)` (the row's `TreeRow.key`, the same key React uses) so its measured-size cache follows a row when a
collapse or filter shifts its index, and it re-measures the list's top (the scroll margin) on every host render, on
scroll and on resizes of `<main>` — `document.body` never resizes in this shell. Below 48em both hierarchies use a 13px
indent step with the guide at 5px (the Entity hierarchy always did via `.treeBranch`'s media rule; the Backstage
Hierarchy previously kept ~36px because its inline style props beat the media rule). Destructure the hook's result at
the call site (the React-compiler lint treats an object with ref-used members as a ref). STORED rows carry the shared
`components/CatalogFileOperations.tsx` menu (also used by the Files list — Edit link, Export as YAML via
`useCatalogDownloads`, Overwrite with YAML, and the always-rendered Sync item, disabled here since graph nodes carry no
`sourceUrl`; Delete via `useDeleteConfirm`; the `common.table.operationsAria` shape is load-bearing for tests and the
e2e `rowOperation` helper); placeholders get status badges and no menu.

**Pin (v1.17.0)** — the menu's first item, above a divider because it acts on the VIEW while the rest act on the file:
pinning shows one entity and its descendants and nothing else, ON TOP of the filters (`pin?: PinOperation` — the
optional-prop idiom `sync` established, from the other side: only a view that NESTS rows has a subtree to focus, so the
flat Files list passes nothing and never shows the item). `findPlacement` (`utils/hierarchy.ts`, pure) locates the
subtree **and the path it hangs at**; rendering it at that path rather than re-rooting at `""` is what keeps the
collapse keys identical across pin and unpin, and Collapse all reads the same `visible`/`basePath` pair. The pinned id
persists per view (`toadie.viewSettings.hierarchy.pinnedNodeId`, `""` = none) — unlike the collapse state beside it,
because every row links into an editor and a pin that died on navigation would be re-set on each trip back. It **auto-unpins**
when its entity leaves the payload (narrowed filter, kind pill off, file deleted); the effect is guarded on DATA (firing
mid-load would discard a restored pin on every reload) and on `noKinds` (all pills off renders nothing by design — that
is not the entity being gone). A gray `Pinned: <name>` badge with a labelled clear button sits by Expand/Collapse all —
neutral state, not caution — and deliberately does NOT count into the FilterPanel's active-filter badge, which speaks
for what the collapsed panel hides. Group membership can place one node twice; the first placement wins, and since both
carry the same children the choice is invisible. MISSING placeholders have no menu, so a dangling parent cannot be
pinned — keeping that invariant beats the feature.

## File history (`components/CatalogFileHistory.tsx`)

Each server mutation commits its required history event in the same transaction as the file.
A history-insertion failure rolls back that file write; imports preserve this guarantee per
document and continue reporting independent row results. A no-op PUT still adds no entry, and
sync still records an entry even when the document matches. Failed responses can still occur
after commit (for example during response delivery), so avoid assuming every error proves no save.

The per-file change trail, rendered as a Mantine `Timeline` in a full-width **History** section below the editor's two
columns (`CatalogFileEditor`'s optional `history` prop — the `actions` precedent; the Create page passes nothing, an
unsaved document has no history). Deliberately NOT a `Tabs` strip: the document is the form directly above it, so a
"Document" tab would only name what is already on screen. The query keys under `["catalogFiles", "events", id, page]` —
inside the shared prefix, so every catalog mutation refreshes it — and paginates 10 at a time (a bare `Pagination`,
shown only past one page; the server orders newest-first and the client NEVER re-sorts).

Events arrive **structural** (`type` + a `params` string map, no rendered text — the server stores none), so the
component owns the whole rendering: `describeEvent` turns each into one localized sentence (`catalog.event.*`, with
i18next `context` picking `created_import`), and each changed field that carries VALUES gets a dimmed body line
(`common.history.change.fromTo`/`set`/`cleared`/`added`/`removed`/`addedRemoved`). Rules worth keeping:

- **A failed load is a red Alert, never the empty-history note** (Lettuce's hard-won v2.24.0 rule) — an errored history
  must not read as "nothing ever happened here".
- **Forward-compat**: an unknown event type renders its raw name and an unknown field path renders raw — a newer server
  must never blank a line out. `FIELD_LABELS` maps wire paths onto the labels the EDITOR already uses for the same
  fields (`catalog.field.*`), so the history names a field exactly as the form does;
  `metadata.labels.<key>`/`metadata.annotations.<key>` are matched by prefix and name the entry that moved.
- **A field recorded by name only gets no body line** — the sentence above already lists it, and free text (description,
  definition) has no value to show by design.
- The shell (named `status` spinner / error Alert / empty note / Timeline with the `who · when` line / bare Pagination,
  plus an optional `footer` node) is the shared `components/EventTimeline.tsx` — the Toadie counterpart of Lettuce's,
  taking finished `{key, title, lines, who, when}` items — and the body lines come from `utils/eventChanges.ts`
  (`changedPaths`, `changeLine`); the generic strings live under `common.history.*` (`title`, `empty`, `change.*`),
  while `describeEvent`, `FIELD_LABELS` and the `catalog.event.*`/`catalog.history.*` sentences stay with this
  component.
