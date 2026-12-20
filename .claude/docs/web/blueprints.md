# Blueprints (`web/`)

Part of the frontend guide; the rules every page shares are in [`web/CLAUDE.md`](../../../web/CLAUDE.md).

## Blueprints (`pages/Blueprints.tsx`, `CreateBlueprint.tsx`, `EditBlueprint.tsx`)

The Port.io-style blueprint registry (v1.23.0 — the first step toward Port compatibility; the rules are in
`.claude/docs/port-data-model.md`), under the Port world's **Ontology** nav section (`appShell.section.dataModel`; since
v2.3.0 the sidebar shows one world at a time). `/blueprints` is the Labels-page shape (everyone gets the read-only table
— identifier mono, title, property/relation counts, and, since 2.10.0, a non-sortable **Last sync** column,
`components/SyncStateText.tsx`, the same "No source"/"Never synced"/relative-time cell the Entities list uses; ADMINs
additionally get **New blueprint** in `PageHeader.actions` and, since 2.10.0, a per-row `components/RowActionsMenu.tsx`
kebab (Edit · Sync from source, disabled without a `sourceUrl` · a divider · Delete, disabled for a system blueprint
with a tooltip) — replacing the former button-pair `RowEditDelete` — while Export stays the header action, unchanged;
delete still goes through `useDeleteConfirm` + `ConfirmDeleteModal` whose 409 maps to `blueprints.deleteConflict` — a
targeted blueprint cannot be deleted); the page mounts `components/SyncBlueprintModal.tsx` once, targeted per row like
the Entities list's own sync modal. The editor is NOT a modal but the catalog editor's full-page split:
`components/BlueprintEditor.tsx` (`PageHeader` + `Grid` md=7 form beside a sticky md=5 **live JSON preview** of exactly
the Port-native request the form would send, `.stickyActions` Cancel/Save, no tabs; since 2.10.0 an optional `actions`
node rendered beside the header title, the `EntityEditor` idiom) at `/blueprints/new` and `/blueprints/:id/edit`
(`utils/blueprintLinks.ts` is the ONE place the route family is spelled out; the editor pages `Navigate` non-admins back
to the list — the Users-page backstop). `EditBlueprint` fills that header `actions` slot with `SyncStateText` plus a
"Sync from source" `Button` (disabled without a `sourceUrl`), opening `SyncBlueprintModal` and re-seeding the form on
completion — see "Blueprint source & sync" below; `CreateBlueprint` needs nothing there. Saves go through
`hooks/useBlueprintSave.ts` (create/edit share one submit → `invalidateQueries(["blueprints"])` → toast → the list) — no
Save-anyway flow: blueprints have no soft findings, the server's 400/409 is final. `components/CodePreviewCard.tsx` is
the preview card, extracted from `YamlPreviewCard` (now a thin wrapper) when the JSON preview became its second use.

**The form is flat per-row drafts** (the namespaceForm local-`key` idiom; split by seam into
`utils/blueprintFormModel.ts` — the draft/value types, field vocabularies, `TYPE_FIELDS`, `empty*` constructors,
`ROW_FAMILIES`/`rowsWithErrors`, `singleRelationIds` — `utils/blueprintFormMapping.ts` —
`toBlueprintRequest`/`fromBlueprintResponse`/`safeJsonParse` — and `utils/blueprintFormValidation.ts` — the rule
factory, `combinedPropertyIds`, the save/delete error mappers; imports run model <- mapping <- validation, there is no
barrel): every property row holds EVERY Port field as a string/array/record regardless of its current `type` — numbers
as strings (Mantine `NumberInput` emits `number | string`; never `Number("")`), the enum as `enumValues` + `enumColors`,
the array items as `itemsType`/`itemsFormat`, the open object sub-schema and the calculation `colors`/aggregation
`query`/`pathFilter` as raw-JSON textareas (the ONLY places JSON is typed — exactly the sub-trees the server also stores
verbatim), and the default as one slot per widget (`defaultText`/`defaultBool`/`defaultList`). `TYPE_FIELDS` +
`propertyFieldApplies(type, field)` is the `KIND_FIELDS` idiom: every per-row rule no-ops for a field the row's type
does not carry (a type switch leaves no stale error) and `toBlueprintRequest` strips type-foreign fields, derives
`schema.required` from the rows' `required` flags, coerces enum/default by type and parses the raw slots with
`safeJsonParse` (the preview must never throw mid-typing; validation blocks the submit). `fromBlueprintResponse`
reverses it and `blueprintFormMapping.test.ts` pins the round trip. Client rules mirror the server's table (grammar,
duplicates flagged on the later row across the four property families, min≤max pairs, `new RegExp` in try,
`required && many`, the mirror path's first segment ∈ relations, the aggregation `calculationBy`/`func` matrix,
ownership Inherited needs a path) — grammar only, the server is the gate. `components/BlueprintFormFields.tsx` renders
the identity fields and one unstyled `Fieldset` per family (Properties / Relations / Mirror / Calculation / Aggregation
/ Ownership); a relation or aggregation `target` is a `Select` over `hooks/useBlueprints.ts` identifiers plus the form's
own identifier labelled "(this blueprint)", a stale stored value appended (the registry-Select idiom).
`components/BlueprintPropertyRow.tsx` is one property's BODY: id / type / title / required on the first line, then the
type-specific block (string: format, date_format, pattern, min/max length, spec + specAuthentication; number: the four
bounds; array: items type/format, min/max items, unique; object: format/spec + the raw sub-schema) — which is also where
the enum editor (`TagsInput` + a colour `Select` per value with a `ColorSwatch`) and the per-type default editor live
(boolean = a tri-state `Select`, since "unset" must stay expressible) — and an **Advanced** fieldset for the two fields
every type carries, description and icon; the other four families' bodies are their own sibling `Blueprint*Row.tsx`
files (`BlueprintRelationRow`/`BlueprintMirrorRow`/`BlueprintCalculationRow`/`BlueprintAggregationRow`), and
`components/BlueprintTargetSelect.tsx` is the relation/aggregation target picker extracted out from under all of them.
Removal/reordering lives one level up, in `RowControls` — no row renders its own trash icon. The
type/format/spec/colour/func Selects deliberately show the LITERAL Port tokens (`date-time`, `embedded-url`, `darkGray`,
`Inherited`) as their option labels in every language — they are wire values an admin will meet again in the JSON
preview and in Port, so translating them would hide the thing being chosen.

**Foldable rows with jump-to (v1.23.2).** Every row family (all but Ownership, which has no list) renders through the
one generic `components/EditorRowList.tsx` (no blueprint imports — `family`, `rows: {key, id, title}[]`,
`errors: FormErrors`, an `expansion` contract, `badge(row)`/`isRequired?(row)`/`renderBody(row, index)`,
`onAdd`/`onMove`/`onRemove`, translated `controlLabels` for `RowControls`): each row is a delimited `.listRow` (the
Namespaces ordered-list frame) with a collapsible `.rowHeader` — an `UnstyledButton` toggle (`type="button"`,
`aria-expanded`, `aria-controls` only while the body is mounted, `aria-label` "Toggle {{name}}") holding a chevron, the
mono id (or the family's "New …" placeholder), a neutral gray summary badge, a "Required" outline badge, and the dimmed
truncating title — with `RowControls` BESIDE it, never inside (no nested-interactive; the e2e a11y scan runs on
`/blueprints/new`). The body UNMOUNTS while collapsed (never Mantine `Collapse` — happy-dom can't see through it, the
Hierarchy `TreeItem` idiom), and a section with ≥2 rows gets a searchable "Jump to…" Select (options `id — title`) plus
Expand all/Collapse all. `rowDomId(family, key)` (exported from `EditorRowList.tsx`) is the one string used as the DOM
id, the expansion-state key, the jump value, and the header's ref-map key. `hooks/useBlueprintRowExpansion.ts` owns the
one `ReadonlySet<string>` shared by all five lists on the page (`BlueprintEditor` constructs it and threads it through
`BlueprintFormFields`, a required prop): the first row of every non-empty family starts expanded (a fresh Create page
has nothing to expand); `reveal(id)` (a jump pick or an added row) expands and queues a post-commit scroll+focus of the
header; `form.onSubmit(onSubmit, (errors) => expansion.revealErrors(errors))` expands every row an error touches on a
blocked submit and focuses the first, in family-then-index order (`utils/blueprintFormModel.ts`'s `rowsWithErrors`,
matched against `ROW_FAMILIES`). Per-family neutral badge text comes from `utils/blueprintRowSummary.ts`
(`propertyBadge`/`relationBadge`/`mirrorBadge`/`calculationBadge`/`aggregationBadge` — literal Port tokens joined with "
· "). A collapsed row's error dot (`role="img"`, `.rowErrorDot`, red) shows only while collapsed — an expanded row
already shows its own field errors. Row testids are `${family}-row-${index}` (`properties-row-0`, `relations-row-0`, …).

**Fill-in tiers (2.18.0).** A Toadie-only visual priority hint (1 = fill first … 4; unset = no tier), stored beside the
Port document at three levels — the blueprint, each schema property, each relation — and changing no validation, finding
or computed value. `utils/tiers.ts` is the ONE client home: `Tier`/`TIERS`/`isTier`/`asTier`,
`blueprintTier`/`propertyTier`/`relationTier` (read the response's `tiers`), `withinFocus(tier, focus)` (no focus keeps
everything; a focus keeps tier <= N and EXCLUDES untiered), the `byTier` comparator (tiered ascending, untiered last,
stable), `blueprintTierLookup(blueprints)`, and `isFilledProperty`/`isFilledRelation`/`fillTier` mirroring
`server/.../entityquery/QueryTiers.kt` exactly (Kotlin is canonical; `tiers.test.ts` copies `QueryTiersTest.kt`'s case
table). `components/TierDot.tsx` is the marker (`aria-hidden`, CSS-numeral, native `title`; nothing for a
missing/out-of-range tier). **Editing**: `components/TierSelect.tsx` (No tier / Tier 1–4, each with its dot) sits in the
first line of `BlueprintPropertyRow` and `BlueprintRelationRow` (visible label "Tier", `aria-label` "Tier for {id}",
falling back to the "New property/relation" row label while the id is blank) and, as "Fill-in tier", in the identity
block of `BlueprintFormFields` — writing the drafts' `tier` fields (`blueprintFormMapping.ts` carries them to `tiers`);
`EditorRowList` takes an optional `tier(row)` prop that shows the dot in the ALWAYS-VISIBLE row header (properties and
relations only; mirror/calculation/aggregation rows carry no tier and pass nothing); system blueprints' locked rows keep
an editable tier. **Focus**: `components/TierFocusSelect.tsx` is the one clearable "Focus: up to tier N" picker
(placeholder "All tiers", options Tier 1 / Tiers 1–2 / 1–3 / 1–4 with the bound's dot; the value is a `Tier | null`),
persisted by `hooks/useTierFocus(storageKey)` (`useStoredState` with a 1–4-or-null validator; junk falls back to all
tiers). The Blueprints list puts it in `PageHeader`'s toolbar (`blueprints.focusTier`), leads each identifier with the
blueprint's dot, and filters its rows client-side (a Focus matching nothing shows `blueprints.emptyFocus`, not the
empty-registry state); the Export button keeps exporting the whole registry.

## Blueprint source & sync (`components/SyncBlueprintModal.tsx`, 2.10.0)

The catalog file's source reference & repo-sync feature (above), ported one level up to Port blueprints: an optional
`sourceUrl` on the blueprint (the editor's Source fieldset) and re-sync from it via `SyncBlueprintModal.tsx` (the
`SyncCatalogFileModal.tsx` shell/body split, busy guard, `data-autofocus` Cancel, red confirm) — reachable from the
Blueprints list kebab's "Sync from source" item (disabled without a `sourceUrl`) and the editor's header Sync button.
`utils/blueprintSync.ts` builds the shape: `BlueprintSyncTarget` carries the blueprint's envelope state (id, identifier,
sourceUrl, updatedAt, lastSyncedAt, system), `canonicalBlueprintDocumentJson` renders the document with
`BLUEPRINT_TOP_LEVEL_KEY_ORDER` (identifier, title, description, icon, schema, relations, mirrorProperties,
calculationProperties, aggregationProperties, ownership, hierarchyRelations, tiers) for comparison, with an EMPTY
`relations`/`mirrorProperties`/`calculationProperties`/`aggregationProperties` map dropped on every side (current,
source, baseline) so it compares equal to an absent one — the server always stores and renders them, so a source that
omits them reads "in sync"; and, likewise, an empty `schema.properties`/`schema.required` (2.31.1 — the server's
`BlueprintSchema` defaults and always renders both); dropped rather than filled so the diff shows no phantom `{}`/`[]`
lines, and only inside the comparison rendering, never in the sync payload or the page export — extracted out of the
shared `utils/canonicalJson.ts#canonicalDocumentJson` mechanism so entity/blueprint/catalog sync all render identically
through one canonical machinery. `pickSourceBlueprintDocument` mirrors the entity rule one level down: a single document
is taken as-is, multiple documents matched by identifier (case-insensitively), else `noMatch` error; the picked document
is sanitized (`sanitizeDocument(…, "blueprint")` removes response-only keys and server-written columns), and
`hierarchyRelations` and `tiers` are the two Toadie extensions — `hierarchyRelations`: when the picked document carries
no non-empty map and the stored blueprint has one (the LIVE definition from the detail fetch — never the sync baseline,
since a map cleared by an ordinary PUT is ABSENT on the wire and a baseline fallback would resurrect it), the stored map
is copied onto it (`hierarchyKept` reported) so the diff shows it unchanged rather than "removed", mirroring the
server's own keep-when-absent merge rule. `tiers` (2.18.0) follows the same keep-when-absent rule except that the stored
tiers are PRUNED to the picked document's own property/relation keys (`tiersKept` reported, the
`blueprints.sync.tiersKept` hint under the diff), and the picked document's own `tiers` is normalized to the stored
shape first (missing `properties`/`relations` become `{}`, an all-empty object is dropped) so a partial or empty remote
value never reads as a spurious diff; blueprints have no computed properties to strip, unlike entities. **Pre-flight via
`checkBlueprintImport([doc], true)`** (dry-run: an `INVALID` row's `message` carries the blueprint-import-specific
rejection, read off the response body), confirm → `syncBlueprint` → toast → invalidate BOTH `["blueprints"]` and
`["entities"]` (a hierarchy-relation change affects the Entity graph/hierarchy shaping) → `onCompleted`. Query keys
`["blueprints", "detail", id]` and `["blueprints", "syncState", id]` (charged to the detail/syncState fetches), plus two
keyed OUTSIDE the `["blueprints"]` prefix with `staleTime`/`gcTime` 0 — `["blueprintSourceCopy", id, sourceUrl]` for the
fetched remote copy and `["blueprintSourceCheck", id, sourceUrl, document]` for the pre-flight check, so neither is
invalidated by a blueprint mutation. Fetch uses the current detail's stored source reference, and confirm sends it as
`expectedSourceUrl`; a concurrent reference change is a `409`. Detail, sync state, remote fetch, comparison, and
matching pre-flight must succeed before confirm enables; pending, failed, empty, or `INVALID` pre-flight blocks it.
`SyncStateText.tsx` exports the shared `syncStateSource` that both the Entities and Blueprints lists and editors use.
The fetch/pick/pre-flight/compare/apply flow is the entity modal's, shared through `hooks/useSourceSync.ts`
(`entity-sources.md` "Entity source & sync"); this modal supplies its own queries, picker, strings and load-error order.
