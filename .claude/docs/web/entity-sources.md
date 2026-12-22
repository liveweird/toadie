# Entity sources and locations (`web/`)

Part of the frontend guide; the rules every page shares are in [`web/CLAUDE.md`](../../../web/CLAUDE.md).

## Entity source & sync (`components/SyncEntityModal.tsx`, 2.9.0)

`useEntitySave`, `useBlueprintSave` and `useCatalogFileSave` (2.67.0) store a newly entered
GitHub/GitLab browser link in its raw spelling through ONE helper, `utils/sourceUrl.ts#sourceUrlToStore`
(`normalizeSourceUrl`), the spelling an import from a URL stores, so one file is one source location. An
UNTOUCHED reference is sent back verbatim (`storedSourceUrl`, the stored value the edit page passes in):
respelling it would count as a new reference and reset the sync state. The catalog hook fixes the value
once per submit, so the Save-anyway retry sends the same reference.

The catalog file's source reference & repo-sync feature (above), ported one level up to Port
entities (`.claude/docs/persistence.md` "V37", `.claude/docs/port-data-model.md` "Toadie
extensions"): an optional `sourceUrl` on the entity (the editor's Source fieldset) and re-sync
from it via `SyncEntityModal.tsx` (the `SyncCatalogFileModal.tsx` shell/body split, busy guard,
`data-autofocus` Cancel, red confirm) — reachable from the Entities list kebab's "Sync from
source" item and the editor's header Sync button, after the question below. `utils/entitySync.ts` builds the CANONICAL
comparison JSON (`canonicalEntityDocumentJson` — fixed top-level key order, nested keys sorted,
2-space indent — the entity twin of `catalogInfoYaml`'s canonical render) for the current,
remote, and baseline sides, reused verbatim by `compareSyncSides`. **Picker rules**: the fetched
document may be a single Port entity object OR one of the ontology import's envelope shapes
(`{ok, entity}`, `{ok, entities:[…]}`, `{entities:[…]}`, a bare array). With ONE document: a
`blueprint` that disagrees with the target's is a mismatch error, an ABSENT `blueprint` is
filled in with the target's own, and `identifier` may legitimately differ (a source-side
rename, the catalog rule). With SEVERAL documents: the target's `identifier` is matched
case-insensitively among them (`blueprint` absent or equal), else a "no matching document"
error. The picked document is then run through
`stripComputedProperties`/`buildComputedIdsByBlueprint` exactly like an ontology import, since a
GET-shaped remote document may itself carry evaluated mirror/calculation/aggregation values that
would 400 on the way back in. The modal forces a fresh blueprint-registry read on open and
waits for it to settle before picking or stripping; a five-minute cached definition can be
wrong about whether a property is computed or stored. A missing current blueprint or failed
refresh blocks confirmation with an inline error. **Pre-flight, not a new endpoint**: before
the confirm button
enables, the modal runs the picked document through `POST /api/v1/entities/import/check` with
`replaceExisting: true` — an `INVALID` row's `findings` are EXACTLY what the real sync would
refuse with, rendered as the same red Alert the catalog modal shows for a refused fetch,
confirm disabled. The modal reads current detail and sync state before comparing, fetches the
detail's stored `sourceUrl` (never the opening row's snapshot), and sends that stored value as
`expectedSourceUrl` with the sync body. The server rejects a source-reference change between
fetch and write with `409`. Confirm enables only after detail, sync state, remote fetch, diff,
and pre-flight for that exact picked document succeed. Pending or failed pre-flight is a
visible blocking state, as is `INVALID`. Query keys for the remote copy (id + stored source URL)
and the pre-flight check (id + source URL + candidate document) live OUTSIDE the `["entities"]`
prefix (`staleTime`/`gcTime` 0) so neither is invalidated — or accidentally reused — by an
ordinary entity mutation elsewhere in the app. `YamlDiffView.tsx` gained an
optional `fallbackLabels` prop (2.9.0) so the modal's over-budget fallback names its panes
"stored"/"remote" rather than hard-coding "YAML" — the catalog modal keeps the default labels.
Unlike the catalog's sync, entities have **no waiver**: a `POST …/{id}/sync` whose document
fails `entityFindings` is refused `400` and stores nothing, so the pre-flight check is the ONLY
thing standing between a confusing late 400 and an informative one.

The flow this modal shares with `SyncBlueprintModal.tsx` lives in ONE hook, `hooks/useSourceSync.ts`: the fetch bound to
the loaded detail's source reference, the picked document, the pre-flight query, the stored/remote/baseline comparison
and the apply step (toast, close, then the list refreshes, then `onCompleted`; a failure keeps the dialog open). Each
modal keeps its own queries, strings, readiness gates, load-error order and markup (the 2.10.1 rule: a modal owns its
strings) — the hook takes the picker as a stable callback and the modal's extra gates (`checkReady`), and never renders.

### This entity or the whole source (2.91.0)

A source file usually holds several entities, so the actions on ONE entity say which of the two they mean.
`components/SourceScopeModal.tsx` is the one question (a radio group: just this entity, all entities of the source); the
caller owns the words, the preselected answer and what follows. What "all" covers comes from `GET /entities/{id}/sync`
(`sourceKey`, `sourceEntityCount`); when that read fails, "all" is disabled with the reason and the single action stays
usable.

- **Export JSON** (`hooks/useEntityExport.ts`, `ExportEntityModal.tsx`; the Entities row menu): no source, or alone at
  it = the one document downloads at once, as before. Shared = the question, with **all** preselected, because a
  one-entity file committed over a shared file drops the rest. "All" is the location export (`useEntitySourceExport`),
  its 2,000-entity refusal included, shown inside the open dialog.
- **Sync from source** (`EntitySyncDialogs.tsx`; the Entities row menu and the editor's header): always asks, with
  **just this entity** preselected, because the file may hold entities Toadie does not know. It then opens
  `SyncEntityModal` or the location's `SyncEntitySourceModal`, by key. In the editor a whole-file sync re-seeds the form
  only when it changed THIS entity or nothing is being typed (`changedEntityIds`): unsaved input survives a sync that
  left the entity alone. A sync that deletes the edited entity keeps the editor, and so its results, until the dialog
  closes; only then does the page say the entity is gone.
- **No rename guess at a shared source.** A file with ONE document under another identifier is a source-side rename only
  when no other entity uses the source; otherwise it holds one of the others and the single sync refuses it
  (`otherEntity`).
- **Source URL suggestions** (`EntitySourceFieldset.tsx`, the entity editor only): the addresses in use with their
  entity counts, most used first, at most 500, loaded when the field is first opened. They are filtered in the BROWSER
  and never through `q`: typed text may be an address with a token in it, and a query string reaches logs and traces.
  Any other address may still be typed. An address already in use is stored exactly as its other entities have it
  (`sourceUrlToStore`'s `inUse`), never respelled into a second location. Joining a source says how many entities use it
  and that the file still has to be exported and committed: Toadie never writes to a repository.
- **Tests:** `EntitySyncDialogs.test.tsx`, `useEntityExport.test.tsx`, `EntitySourceFieldset.test.tsx`; e2e
  `entity-sources.spec.ts`, `entity-sync.spec.ts`.

**Index-addressed drafts, never id-keyed records** (`utils/entityForm.ts`, the blueprintForm rule restated): property
and relation ids may contain `.`, which Mantine form paths split on, so `EntityFormValues.properties`/`relations` are
arrays addressed by row index, never `Record<id, …>`. Every property row is ONE shape regardless of its type —
`{ id, text, bool, list, json, unknown }` — text carries string/number/enum values (kept as a string so `NumberInput`'s
`number | string` output and a blank field never collide with `Number("")`), bool is the boolean tri-state ("" = unset —
a Select, since "not set" must stay expressible, the blueprint default-editor's own idiom), list carries
array-of-string/number/enum-item values, and json carries object values AND array-of-object values (including
`format: labeled-url`, edited as two `TextInput`s that read/write the SAME json slot as a `{url, displayText?}` literal
— there is no separate fifth slot for it). A relation row is `{ id, single, many }`, single vs many picked by the
blueprint's own `many` flag. **Stored keys the schema no longer declares survive** `fromEntityResponse` as extra
`unknown: true` rows (raw JSON, no coercion — we don't know their type any more) so a stale entity's actual content
stays editable and the server's 400 can still name the field; this is deliberately property-only, not extended to
relations (an orphaned relation key is simply dropped on next save, which is exactly what clears its `UNKNOWN_RELATION`
finding). Blank-is-absent: a blank text/`""` bool/empty list/blank json/blank-trimmed relation value never reaches the
wire as an explicit `null` — the key is OMITTED, so `toEntityRequest` and the server's own "absent or null = unset" rule
agree by construction. `emptyEntityForm(blueprint)` seeds one draft per schema property/relation in schema order with
the property's declared `default` prefilled (a brand-new entity starts where Port would); `fromEntityResponse` seeds
from the STORED value instead (blank when genuinely unset, never the schema default — showing a default the entity
doesn't actually carry would misrepresent what's saved). `entityFormValidation(t, blueprint)` mirrors the server's rule
table per type/format (minLength/maxLength/pattern/enum, url/email/date-time/timer/ipv4 formats, number bounds incl.
exclusive, array min/max/unique/enum items, the `labeled-url` object shape) — grammar only, exactly like every other
client validator in this app; reference/target resolution stays server-side.

**The widget table** (`components/EntityPropertyField.tsx`, keyed on the blueprint's `PropertyDefinition`, the same wire
shape `utils/blueprintFormMapping.ts` already types structurally): string → `TextInput` (`Textarea` mono for
`yaml`/`markdown`/`proto`, `Select` for `enum`, an ISO-8601 hint for `date-time`/`timer`); number → `NumberInput`
(`Select` for `enum`); boolean → the tri-state `Select`; array → `TagsInput` for plain string/number items,
`MultiSelect` for `items.enum`, a JSON `Textarea` for `items.type === "object"`; object → a JSON `Textarea`, or the
two-`TextInput` pair for `format: labeled-url`. A property the blueprint no longer declares (`draft.unknown`) always
renders as a raw JSON `Textarea` regardless of what it used to be. `components/EntityRelationField.tsx` is a thin
wrapper over `components/EntityOptionsSelect.tsx` — see **Entity reference pickers** below for how its options load.

**Entity reference pickers (2.50.0).** `EntityOptionsSelect` (the one Select/MultiSelect behind `EntityRelationField`,
`EntityTeamField`, `EntityPropertyField`'s `format: team|user` fields and, through those, the bulk-change value editor)
is LAZY: nothing is requested until its dropdown is first opened (Mantine's `onDropdownOpen`), so the editor opens
without pooling any target (the eager pool cost 51 requests / 5.6 MiB / 3.5 s at 10,000 entities).
`hooks/useEntityOptionSearch.ts` then makes ONE
`listEntities({ blueprint, q, page: 1, pageSize: 50, sort: "identifier" })` call — the server's `q` is the
identifier-or-title substring — with the search text debounced 250 ms, cached 60 s under
`["entities", "options", blueprint, "search", q]`, `keepPreviousData` within one blueprint so typing never flashes
empty. The label is `identifier — title`, remembered across searches inside the component; the current value(s) are
always in `data` (a value no loaded result has carried yet shows its bare identifier, until a search result includes
it), so a stale value keeps displaying and stays deselectable; the client never re-filters the server's rows (the
`filter` only keeps the dropdown to the current result set). Single mode never sends the selection's own label as `q`:
Mantine writes the selected option's label into the search box (and re-writes it whenever the label changes), so a box
holding EXACTLY the value's displayed label (`identifier — title`, or the bare identifier while no title is known) is no
search — typing the bare identifier of a value whose full label is shown IS one — and that displayed label stays FROZEN
while a query is non-empty (a result that upgrades it would otherwise make Mantine overwrite the typed text); it follows
the freshest label only while the box holds no query. Hints go in the field's `description` beside any explicit one: the
failed hint on an error, the empty hint when an opened, UNSEARCHED target has no entities (`unfiltered`), and, when the
server's total exceeds the page, "First {{shown}} of {{total}} — type to search" for an unsearched list
(`entities.field.optionsTruncated`) or "First {{shown}} of {{total}} matches — refine the search" for a searched one
(`entities.field.optionsTruncatedSearch`). The eager whole-pool `hooks/useEntityOptions.ts` (`listAllEntities`, 100 per
page, capped at 2000, 5-minute cache under `["entities", "options", blueprint]`) stays ONLY for the Team filters
(`pages/Entities.tsx`, `EntityGraphFilterControls.tsx`); the JSON export calls `listAllEntities` directly.

**The stale surface.** A blueprint's schema/relations can change after entities already exist (edits go through; nothing
re-validates existing rows at write time). Every `GET`/list response carries the entity's CURRENT `findings` — computed
fresh against the live blueprint, never stored — so `EntityFindingsBadge` on the list and the orange `Alert` on the edit
page are always accurate, and a strict save stays blocked until the entity's rows genuinely satisfy the current schema
(no waiver flow for entities, unlike the catalog's Save-anyway: this is Port's constraint, not a registry soft-check,
and the plan does not model one).

## Source locations (`pages/EntitySources.tsx`, `pages/EntitySource.tsx`, 2.63.0)

The Port world's **Source locations** leaf (Ontology section, `/ontology/sources`, just before Import;
`entitySourcesPath`/`entitySourcePath(key)` in `utils/ontologyLinks.ts`) lists the distinct addresses active entities
are linked to — `GET /api/v1/entity-sources` (`.claude/docs/port-data-model.md` "Source locations");
`/ontology/sources/:key` is one location and its entities. The BROWSER never calls the address, GitHub or GitLab; since
2.64.0 the page asks OUR server (`GET …/{key}/remote-state`) when each repository file was last modified, and the server
asks the provider.

- **The key, never the address, rides every URL.** A location is addressed by the 64-hex SHA-256 key the server computes
  (`EntitySource.key`); the SPA puts the key in the route, in `GET /entity-sources/{key}` and in the entity list's
  `sourceKey` filter (`ListEntitiesQuery.sourceKey`), and names the export file after its first 12 characters. The
  address is only ever DISPLAYED.
- **The address becomes a link only through `httpLink`** (`utils/conformance.ts`), the same helper every other stored
  URL goes through (`EntitySourceAddress`): the text itself links to the details by key, a separate icon link
  (`rel="noreferrer"`, `target="_blank"`) goes out only when `httpLink` accepts it, and a `javascript:` or otherwise odd
  stored value stays plain text. GitHub/GitLab addresses carry a provider badge.
- **The status of an address that is not one repository file reads the address, not the remote** (`EntitySourceStatus`,
  all neutral gray — none is a defect): "Not a file" with the hint to use a blob or raw link (a GitHub/GitLab repository
  or tree page), "Not tracked (GitHub and GitLab only)" (any other host). A repository FILE shows its remote verdict
  instead (below). "Last synced" is the newest stamp among the location's entities ("Never synced" at 0, with the
  never-synced count beside it when only some were); the details page adds the oldest stamp and the never-synced count.
- **Remote state (2.64.0)** — `EntitySourceRow` owns one `useEntitySourceRemote(source)` per row
  (`hooks/useEntitySources.ts`): a query that is ENABLED only for `reference.file`, so only repository-file rows ask,
  once each when shown (`staleTime` 30 s, `retry: false` — the server already bounds provider calls to two at a time and
  answers repeats from its cache), and a `checkNow` mutation (`refresh=true`) that replaces the cached answer. Its key
  `["entitySourceRemote", key]` sits OUTSIDE `["entities"]` on purpose: an entity save must not refetch every row's
  remote state. Cells: "Last modified in repository" (`EntitySourceModified` — relative time with the absolute title,
  the short commit id beneath, an em dash when none was read, dimmed with "Read <when>" when the last check failed and
  the remembered commit is shown) and the status (`EntitySourceRemoteStatus`): orange "Changed in repository" (with "By
  commit date" when `changeBasis` is `DATE`), gray "Up to date" / "Up to date (by commit date)" / "Cannot tell if it
  changed" (with its reason) / "Pinned to a commit" / "Rate limit reached, next check <when>" / "Could not check the
  repository", red "Not found, or no access" — the meaning is always in the words, never the colour alone. A transport
  failure of the check is a worded gray state, never a thrown error; a failed Check now says so inline and keeps the
  earlier answer. **Check now** is in the row menu and the details header for repository files only (`remote.canCheck`)
  — and, since 2.67.0, not when the answer is `DISABLED` (the operator turned provider checks off with
  `SOURCE_CHECKS_ENABLED=false`): the status cell then reads "Checks are turned off" with "The administrator turned off
  the checks against GitHub and GitLab." beneath, and the query's `staleTime` becomes 5 minutes
  (`REMOTE_DISABLED_STALE_MS`, not the ordinary 30 seconds), so a focus or remount does not ask again but a tab left
  open notices an administrator switching the checks back on. A file pinned to a commit (`PINNED`) offers no Check now
  either: it cannot change and the server never calls the provider for it. The details page adds "Reconciled with the
  file" (`reviewedAt`, "Never" when null). The import page (`ImportOntology.tsx`) keeps `fetched.source` (key +
  revision) beside `fetchedFrom`, drops it with it whenever the text or files change, and after a CLEAN `import` (mode
  import, every row `CREATED`/`UPDATED`, `allStoredClean`) calls `reviewEntitySource(key, revision)` best-effort — a
  failed review never fails or alters the import. A single entity's sync never reviews the location.
- **Keys sit inside the `["entities"]` prefix** (`hooks/useEntitySources.ts`:
  `["entities", "sources", "list"|"detail"|"members"|"known", …]`), so every entity save, sync, delete or import — all of which
  invalidate `["entities"]` — refreshes the list and the open location; a location whose last entity was deleted reads
  "no longer exists" (the typed 404, not an error alert) with the way back.
- **Export JSON is client-side** (`hooks/useEntitySourceExport.ts`, shared by the row menu and the details page):
  `listAllEntitiesOfSource` pools the location's entities through the `sourceKey` filter, `utils/entitySourceExport.ts`
  shapes each with the page's own `entityExportDocument` and the blueprint registry (`useBlueprints`) into ONE bare JSON
  array — the shape `/ontology/import` accepts back — and `downloadJson` saves `toadie-source-<key12>.json`. **It
  refuses rather than truncates**: a total above `ALL_ENTITIES_MAX` (2000, the one shared cap) throws
  `SourceExportTooLargeError` before any file is built, an entity whose blueprint is not loaded refuses the whole
  export, and either failure is the inline red Alert (`EntitySourceExportAlert`, never a toast) with no download. One
  export runs at a time.
- **Sync from source and Delete (2.65.0)** — both in the row menu and the details header (Sync is disabled for an
  address that is not `https:`; it is offered for ANY https address, repository file or not, and the server's fetch
  decides). The server contract (`POST …/{key}/sync/check` and `…/sync`, `PUT …/review`) is typed from the generated
  schema in `api/entitySources.ts`.
  - **`components/SyncEntitySourceModal.tsx`** (shell/body split, busy guard, Cancel focused once the rows show; a first
    request the server refuses keeps every decision): `POST /entities/fetch` of `normalizeSourceUrl(address)` (the
    address rides only that body), `utils/entitySourceSync.ts#prepareSourceFile` (the ontology import's
    `parseOntologySources` with `forSync`: a document without a `blueprint` is sent to the check unless it carries a
    `schema`, and only the registry says what is computed; a syntax error or a non-object item refuses the WHOLE file,
    since a dropped document would make its linked entity look "no longer in the file"; blueprint documents are ignored
    with a note, blueprints-only and no-entities files and more than 2,000 entities have their own message), then
    `checkEntitySourceSync(key, documents)`. The run is a query keyed OUTSIDE `["entities"]` (a write's invalidation
    never re-fetches the file). The revision is used only when `fetched.source.key` is THIS location's key.
  - **Groups** (`components/EntitySourceSyncGroups.tsx`, each a named `role="group"` and an
    `aria-expanded`/`aria-controls` disclosure, rows 20 at a time with "Show more", all open in a file of 30 rows or
    fewer, otherwise only "Needs your decision"; "Unchanged" is a count): Needs your decision (changed in both places,
    or differs and was never synced) · Updates from the file (preselected: take) · New in the file (preselected: add) ·
    Changed only in Toadie (kept; "Take version from file" offered) · No longer in the file (preselected: keep; Unlink
    or Delete offered) · Not in the file yet (2.91.0: linked in Toadie, never synced with this file; the same choices)
    · In Toadie, not linked to this file (left alone; "Overwrite and link/move to this file" offered)
    · Cannot be synced (findings). Each entity with a choice has a radio group named
    `Decision for <blueprint/identifier>`; NOTHING is preselected for a decision row (no radio stands checked, "Not
    decided yet" in words, a "Decide later" button takes a decision back, Keep all / Take all act on the whole group),
    and Apply says how many are undecided — those are left alone and asked again next time. A row's differences (Toadie
    version against the file's, `diffLines`/`additionDiff`, within the shared diff limits) load only when it is opened
    (`GET /entities/{id}`).
  - **Apply** (`utils/entitySourceSync.ts`: `planWrites`, `applyWrites`): 200 rows per request in the order of the
    check's `order` (dependencies first; rows without one keep the order returned), deletes last, referenced deletes
    retried while a pass deleted something, progress as a live status, a result table in the `EntityBulkResults` shape
    (`EntitySourceSyncResults`, referrers named). Each decision carries the check's `updatedAt` (`STALE` is never an
    overwrite). The button is red when something is overwritten or deleted. **An apply that fails stops the run**; a
    timeout, network failure or 5xx (`isOutcomeUnknown`) says some changes may be saved, and either way Apply is
    replaced by "Check again" (a fresh fetch and check), so an old stamp is never re-sent. After any write
    `["entities"]` and `ENTITY_SOURCE_REMOTE` are invalidated.
  - **Review record**: `PUT …/review` (with the revision only when the fetch named this location's) after an apply only
    when nothing is left open (`leavesNothingOpen`: no undecided conflict, no invalid/ambiguous/duplicate document, no
    change in the file left untaken — a skipped update or new entity; keeping an entity that left the file IS a
    decision, and when nothing else remains the button reads "Keep them and finish" and records without an apply — and
    no failed, stale or never-sent row), and straight after a check that found nothing to do (`isAlreadyReconciled`:
    every row up to date or changed only in Toadie). Best effort, like the import's: a failed review never alters the
    sync.
  - **`components/DeleteEntitySourceModal.tsx`**: a location has no row of its own, so Delete reads the location's
    entities ONCE, when it opens (`listAllEntitiesOfSource`; refuses above `ALL_ENTITIES_MAX`), shows that count and
    acts on exactly those entities with those stamps (one linked later stays, one edited since comes back as changed)
    and sends UNLINK (preselected "Unlink only") or DELETE for each through the same apply; refused (still referenced)
    entities are listed afterwards with their referrers. The details page keeps both dialogs at one position in every
    return so a result survives the page switching to "no longer exists".
  - **History**: a SYNCED event with `origin` `sync-kept-local` reads "Kept the Toadie version; the change in the source
    file was not applied." (`entities.event.syncedKeptLocal`). Strings: `entitySources.sync.*`/`entitySources.delete.*`
    (literal-key maps in `utils/entitySourceSyncLabels.ts`; plain wording, never "baseline"/"converged"/"untracked").
    Tests: `utils/entitySourceSync.test.ts`, `SyncEntitySourceModal.test.tsx`, `DeleteEntitySourceModal.test.tsx`, the
    page tests, `EntityHistory.test.tsx`.
- **Tutorial and parity:** the leaf has its feature tutorial (`tutorials.features.entitySources`, three steps, the first
  on `page-heading`); every string lives in `locales/{en,pl}/entitySources.json` plus the `appShell.nav.entitySources`
  label. Tests: `EntitySources.test.tsx` (incl. the remote state describe), `EntitySource.test.tsx`,
  `api/entitySources.test.ts`, `ImportOntology.test.tsx` (the review after a clean URL import),
  `utils/entitySourceExport.test.ts`; e2e `entity-sources.spec.ts`, plus both pages in `accessibility.spec.ts` and the
  list in `responsive-layout.spec.ts`.
