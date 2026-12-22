# Import, export and conversion (`web/`)

Part of the frontend guide; the rules every page shares are in [`web/CLAUDE.md`](../../../web/CLAUDE.md).

## Ontology import & export (v1.28.0)

Phase 6 of the Port data-model move: a thin Import page under the Port world's Ontology section
(`pages/ImportOntology.tsx`, route `/ontology/import`, nav leaf LAST in `appShell.section.dataModel`) accepting pasted
or uploaded JSON — including a Port API export verbatim — over the new bulk endpoints
`POST /api/v1/blueprints/import(/check)` (ADMIN) and `POST /api/v1/entities/import(/check)` (any authenticated), plus
client-side JSON export from the Blueprints and Entities pages whose output the import accepts back unchanged.

**The sources model.** `utils/ontologyImport.ts`'s `ImportSource = { label, text }` covers both the pasted textarea
(label `"Pasted text"`, only present while non-blank) and every `FileButton multiple` pick
(`{ label: file.name, text }`, rendered as a removable `Pill` chip); the page combines them into one ordered list before
parsing. `parseOntologySources(sources, registryBlueprints?)` is the pure pipeline: per-source `JSON.parse` (one syntax
error per source, never per document), `unwrapEnvelope` flattens the Port/Toadie envelope shapes
(`{blueprints, entities}`, `{ok, blueprint}`, `{ok, blueprints}`, a bare object/array — `ok` is always ignored),
`detectKind` (a string `blueprint` member marks an entity), and `sanitizeDocument` drops the common
read-only/response-only keys (`id`, `organization`, `createdAt`, `createdBy`, `updatedAt`, `updatedBy`, `system`,
`creatorName`, `creatorDeleted`, `findings`, `blueprintId`, `scorecards`), every `_`-prefixed key, and — blueprints only
— `teamInheritance`/`changelogDestination`. Every parsed document gets a GLOBAL sequential `index` (across every source,
in source-then-in-source order) — the id result rows are matched back onto after chunked, reordered server calls.

**Computed-property stripping.** An entity document's `properties` is additionally run through `stripComputedProperties`
against `buildComputedIdsByBlueprint`, a map built from BOTH the batch's own blueprint documents (`rawDefinitionIds` — a
raw reader over the three definition maps' keys, since a batch blueprint is parsed JSON, not a typed `Blueprint`) and
the already-stored registry blueprints (`computedPropertyIds`, `utils/computedProperties.ts`) for identifiers the batch
doesn't redefine — an entity GET response's evaluated mirror/calculation/aggregation values would otherwise always
bounce off the server's `COMPUTED_PROPERTY` 400 on the way back in.

**Chunking and the orchestrator.** `chunked(docs, IMPORT_CHUNK_SIZE)` (200, the server's `MAX_IMPORT_DOCUMENTS`) splits
the blueprint half and the entity half of a batch independently — a 201-document mix of both kinds still fits one
request each. `runImportBatch` (kept out of the page for the sonarjs complexity backstops) sends blueprint chunks first,
then entity chunks, through INJECTED caller functions
(`importBlueprints`/`checkBlueprintImport`/`importEntities`/`checkEntityImport` from
`api/blueprints.ts`/`api/entities.ts`) so the pure orchestration module carries no dependency on the generated schema
types those wrappers use; it reports progress and the FULL accumulated row set after every chunk (`onRows`) so a later
chunk's failure still leaves earlier rows visible. **A cross-chunk forward reference in a >200-document batch is a
documented limitation** — the server orders and defers WITHIN one request, never across two.

**`FORBIDDEN` is the one client-only status.** The server's `OntologyImportStatus`
(`CREATED`/`UPDATED`/`EXISTS`/`INVALID`/`CONFLICT`/`ERROR`) never includes it: when the caller isn't `isAdmin()`, every
blueprint document is marked `FORBIDDEN` and the blueprint endpoint is never called at all (no gratuitous
403/`authz.denied` noise) — entities still import, since the entity endpoints have no admin gate. A REAL 403 mid-call (a
role changed mid-session) maps onto the same `FORBIDDEN` rows for that chunk's documents. `EXISTS` renders gray (nothing
stored BY DESIGN under the switch being off), every other non-success status red — the app-wide colour vocabulary, not a
page-local pick.

**The page** (`pages/ImportOntology.tsx`): a JSON `Textarea` (debounced 300 ms parse) plus
`FileButton multiple accept=".json,application/json"`, the "Replace existing definitions" `Switch` (off = existing rows
report `EXISTS` untouched; on = a full PUT reported `UPDATED` — the only way to reach `_team`/`_user`, which stay Port
SYSTEM blueprints otherwise), the ready/error summary line, the stripped-keys note (`summarizeStripped`), the non-admin
notice when blueprint documents are present, and right-aligned Check/Import buttons driving `runImportBatch` in
`check`/`import` mode. Results render through `components/OntologyImportResults.tsx` (kind Badge, identifier — entities
as dimmed `blueprint /` + identifier, linking a stored/existing row to its editor via
`editBlueprintPath`/`editEntityPath` — a Source column only when more than one source is present, the status Badge, and
a Detail cell with a findings toggle for rejected entity rows). Editing the text or changing file sources clears any
prior results; a successful import with at least one stored row invalidates both `["blueprints"]` and `["entities"]`.

**Check on a mixed batch is two dry-runs, not one.** The blueprint and entity halves are separate requests, so the
entity check resolves `blueprint` against the STORED registry: an entity whose blueprint is still pending in the same
paste shows "Invalid — Unknown blueprint" on Check and becomes Created only on Import, once the blueprint half has
stored (the page sends blueprints first for that reason). Documented limitation, pinned by the e2e journey.

**Fetch from URL (2.9.0).** A "Fetch from URL" `TextInput` + "Fetch" `Button` sit above the
textarea, sharing the catalog import's own SSRF-guarded `POST …/entities/fetch` (`infra/fetch/
UrlFetch.kt`, one shared pool) through `api/entities.ts#fetchEntityUrl` and the shared
`utils/sourceUrl.ts#normalizeSourceUrl`. A successful fetch replaces the textarea's text, clears
any picked files, and sets `fetchedFrom` to the normalized URL; the invariant `fetchedFrom !=
null ⇒ no files AND the textarea holds the untouched fetched text` holds exactly like the
catalog import page's own `fetchedFrom` — any subsequent edit or file pick clears it. While set,
a dimmed hint (`ontology.import.sourceHint`) explains that every fetched document will carry the
URL as its source and start synced (since 2.10.0, the batch `sourceUrl` reaches blueprint
chunks as well as entity chunks). A refused URL shows the same fixed public-https
Alert the catalog import page shows (`FETCH_URL_ERROR_KEYS`). `runImportBatch` forwards
`sourceUrl` to both blueprint and entity chunks in both Check and Import modes.

**Export is client-side and round-trips.** `utils/ontologyExport.ts`'s `blueprintExportDocument`/`entityExportDocument`
emit EXACTLY what `parseOntologySources` accepts back with zero stripped keys — omitting every response-only field
export never needed to include in the first place, rather than relying on the import side to strip it back out. `team`
is included only when the blueprint's `ownership?.type !== "Inherited"` (the server's `TEAM_NOT_ALLOWED` rule), and
`properties` excludes `computedPropertyIds` (an entity's evaluated mirror/calculation/aggregation values).
`downloadJson` delegates to `utils/download.ts#downloadTextFile` (the Blob+anchor body extracted out of
`catalogYaml.ts#downloadYaml`, which is now a one-line delegate). `pages/Blueprints.tsx` gets an "Import" link
(everyone) and an "Export JSON" button (everyone, disabled while loading/empty) exporting the WHOLE registry as
`toadie-blueprints.json`. **Since 2.8.0**, `pages/Entities.tsx` exports per-ROW instead of per-blueprint: the header
keeps only the "Import" link, and each row's Operations kebab gets an "Export JSON" item
(`entityExportJson`/`entityExportFileName`) downloading that ONE entity as a BARE document — Port's single create-entity
body plus `blueprint`, no envelope — as `toadie-entity-<blueprint>-<identifier>.json`; the document needs no fetch,
since the list row already carries it. Since 2.91.0 a row whose source other entities share first asks whether to export
all of them ([`entity-sources.md`](entity-sources.md) "This entity or the whole source"). This retired the whole-blueprint `{entities: [...]}` export the header
button used to produce; a bare object is one of `unwrapEnvelope`'s accepted import shapes.

## Conversion mappings, Export to Backstage and the Backstage import (phase 5)

The SPA over `.claude/docs/conversion-mapping.md` (Port world only; rules and engines live there and on the server, the
SPA computes nothing). Three Ontology-section nav leaves, in this order after the Errors report — **Conversion
mappings** (`/ontology/mappings`, `+/new`, `+/:id/edit`), **Export to Backstage** (`/ontology/export-backstage`) — and
the existing **Import** (still LAST), whose page gained a source switch. `utils/conversionLinks.ts` is the one place the
routes are spelled out.

- **Mappings (`pages/ConversionMappings.tsx`, `CreateConversionMapping.tsx`, `EditConversionMapping.tsx`,
  `components/ConversionMappingEditor.tsx`).** The Blueprints-page shape: everyone reads the list (name, pair count from
  the open document, status chips — teal Valid, red N blocking findings, orange N drift — creator, updated; a link to
  the Port Errors report, which carries the same mapping rows and, for an ADMIN, links each row's name to the editor);
  an ADMIN additionally gets New mapping and per-row Edit/Delete (`RowEditDelete`, `useDeleteConfirm` +
  `ConfirmDeleteModal`); both editor pages `Navigate` non-admins back to the list. The editor is the catalog editor's
  7/5 split with the aside holding the findings instead of a preview: a name `TextInput` and the document as a monospace
  JSON `Textarea` (the document is an OPEN object on the wire, so there is no form model —
  `utils/conversionMappingForm.ts` validates grammar only: name 1–100, the document parses to a JSON object). A refused
  save (`400` with positioned `findings`, read defensively by `api/conversionMappings.ts#mappingSaveFindings`) keeps the
  user on the page and lists them in `components/MappingFindingsPanel.tsx` — code label from
  `entityErrors.mapping.code.*` (ONE vocabulary with the Errors report), JSON pointer, the server's message; on edit the
  panel shows the stored mapping's recomputed findings (red) and non-blocking drift (orange) until a refused save
  supersedes them. `409` name clash, `404` and a finding-less `400` (size cap / registry full) map to fixed strings.
  Query keys `["conversionMappings"]` (list, shared with both consumers' pickers via `hooks/useConversionMappings.ts`)
  and `["conversionMappings","detail",id]`; every mapping mutation also invalidates `["entities","errors"]`.
- **Export to Backstage (`pages/ExportToBackstage.tsx`).** Reuses the Entity graph's whole filter surface under the view
  key `backstageExport`: `EntityGraphToolbar` (Filters, Visibility pills, the shared account-scoped Query section with
  `EntityQueryBar` — Convert uses the APPLIED query, which is shared with the Entity graph/hierarchy, and the page says
  so), `useEntityGraphFilterState`. The mapping `Select` defaults to the only mapping (several: the user picks; a
  mapping with blocking findings is flagged "(stale)" and blocks Convert), the merge `Switch` defaults on, and **Convert
  is explicit** (a `useMutation` over `GET …/catalog-documents` whose variables carry the selection key; it reads the
  DEBOUNCED `q`, the applied query and the visible blueprints; a refused query's diagnostics land in the bar). A result
  belongs to the selection that produced it: changing the mapping, merge or any filter afterwards drops it. The result
  is `components/ConversionRowsTable.tsx` (status chip, source, destination — a link to the stored counterpart the merge
  read —, findings with their localized `conversion.rows.findingCode.*` label, the count of fields no rule converted;
  above 300 rows it is WINDOWED like the Errors tables — `useVirtualRows` + `VirtualSpacerRow` + `VirtualTableFrame`,
  `aria-rowcount` — and its `bounded` mode, for dialogs that cannot window against the page scroll, lists non-CONVERTED
  rows first and caps at 300 with an announced note), a YAML preview of `files` (`catalogInfoMultiYaml` beside
  `catalogInfoYaml` in `utils/catalogYaml.ts`, the `---` stream the Files import parses back; `CodePreviewCard`) with **Download
  YAML**, a chunk note above 200 files (a reference between files of different 200-chunks surfaces as a finding on the
  later file), and **Create / update catalog files**. **Pinned preview (catalog direction, 2.29.0):** the merge reads
  the stored catalog at Convert time, and `components/CatalogFilesBatchModal.tsx` does NOT trust the page's snapshot —
  it converts ONCE when it opens (the `convert` prop, bound to the selection that produced the result, returning
  `{files, expected}` where `expected` is `utils/catalogBatches.ts#expectedFileStates(rows, files.length)`: each
  document-bearing row's `{revision: existingRevision, fileId: existingId}`, or `{revision: 0}` without a counterpart —
  the id pins WHICH file the revision belongs to, since revisions restart at 1 per file; a length mismatch throws),
  dry-runs `POST /files/import/check` with `replaceExisting` and `expected` on that batch (`runCatalogFileBatches`,
  chunks of 200, rows re-indexed, expectations rebased to the chunk; a `useQuery` keyed OUTSIDE `["catalogFiles"]` with
  no caching), shows the predicted rows, and Confirm imports EXACTLY that previewed batch with its expectations — it
  never converts again. A file whose stored counterpart changed since the preview comes back as a red `STALE` "Changed
  meanwhile" row, untouched, and the user converts again (reopens the dialog) to import it; the server rule is
  `.claude/docs/persistence.md` "Import expectations (entities and catalog files)". A chunk failing part-way throws a
  `CatalogBatchError` carrying the rows of the chunks that stored: the dialog then shows those STORED rows with a
  "stopped after N of M files" notice, hides the predictions, and invalidates `["catalogFiles"]` regardless. The
  dialog's row list is bounded (problem rows first, 300 cap, announced).
- **Backstage catalog source on `/ontology/import` (`components/BackstageCatalogImport.tsx`).**
  `pages/ImportOntology.tsx` renders the page header and a `SegmentedControl` ("Import source": Port JSON, the unchanged
  original, now `PortJsonImport`; Backstage catalog (YAML)). The Backstage source takes paste / file / fetch-from-URL
  (the Files import's `parseCatalogYaml`, `fetchCatalogUrl`, `normalizeSourceUrl`, its parse-error list and
  `catalog.import.*` strings), a mapping `Select` and a merge `Switch` (default on); every input is disabled while a
  conversion or check is in flight. **Convert** previews the per-file report (`POST …/entity-documents` in chunks of 200
  via `utils/conversionBatches.ts#convertCatalogFiles`; a reference between files in different chunks resolves only
  against what is already stored — the documented chunk limitation, hinted above 200 documents). **Check** is a fresh
  conversion (`convertForImport`) plus the entity dry run (`importConverted(…, "check")`). **Import never fires from a
  bare click** — `replaceExisting` is implicit, so it opens `components/BackstageImportConfirmModal.tsx`: opening
  converts ONCE and dry-runs `POST /entities/import/check` (the conversion report and the predicted rows are shown; with
  Merge off the dialog states that each converted document replaces its Port entity wholesale), and Confirm imports
  EXACTLY that previewed batch (`importConverted(check.data.converted, "import")`) — never converting again. Every
  document travels with its `expected` token (`utils/conversionBatches.ts#expectedEntityStates`: each document-bearing
  row's `existingUpdatedAt ?? 0`, a length mismatch throws a convert-phase `ImportPhaseError`;
  `OntologyDocument.expectedUpdatedAt` carries it into `runImportBatch`, which builds the chunk-local `expected` list),
  so an entity edited in Port since the preview comes back as a red `STALE` "Changed meanwhile" row, untouched, and the
  user converts again to import it (`.claude/docs/conversion-mapping.md` "Read-then-write guard"; the rule itself is in
  `persistence.md`). The page's Check and the dialog both go through `utils/conversionBatches.ts#convertForImport`
  (convert + pair) and `importConverted` (the existing `runImportBatch` underneath), whose failures are tagged by phase
  (`ImportPhaseError` in `utils/conversionErrors.ts`): a conversion-phase failure uses the conversion wording (409 stale
  / 404 gone / 429 busy / a direction-specific 400), an import-phase one the IMPORT's own strings
  (`ontology.import.failedTitle/failedStatus`), plus the rows of the chunks that completed and "stopped after N of M
  chunks"; the cached entities are invalidated whenever any chunk stored (`anyStored`), also after a failure —
  `PortJsonImport` follows the same `finally` rule.
