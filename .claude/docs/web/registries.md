# The curated registries (`web/`)

Part of the frontend guide; the rules every page shares are in [`web/CLAUDE.md`](../../../web/CLAUDE.md).

## Namespaces (`pages/Namespaces.tsx`)

The namespaces dictionary at `/namespaces` (nav leaf visible to everyone): non-admins get the ordered read-only numbered
list, ADMINs the whole-document editor (the page branches on `isAdmin()` — no route gating; the server's PUT guard is
the backstop). The editor is Lettuce's dictionary-editor pattern (since v1.20.0 rendered as ONE bordered list —
`.listRows`/`.listRow` — with the Save/Cancel bar sticky via `.stickyActions`): a Mantine `useForm` list of drafts
carrying a local `key` (`utils/namespaceForm.ts` — stable React identity across reorders, distinct from the server `id`,
which id-less new rows lack), `components/RowControls.tsx` up/down/remove per row (payload order IS the stored order —
no reorder endpoint), and one Save that PUTs the document then **re-seeds from the server** (`setQueryData` +
`setInitialValues`/`resetDirty` — new rows need their minted ids so a resubmit renames instead of double-inserting); a
failed re-read freezes the editor behind a reload alert (`staleAfterSave`), and a dirty Cancel confirms through
`components/ConfirmActionModal.tsx`. Each row carries a **Default radio** (exactly one flagged — `markDefault` clears
the rest; removing the flagged row without re-flagging blocks the save via `missingDefault` + the
`namespaces.defaultRequired` alert), and the read-only view badges the flagged entry. Query key
`["dictionary", "namespaces"]` (shared with the catalog form's namespace options). Value rules mirror the server's
(`namespaceFormValidation` — the `NAMESPACE_RE` grammar from `catalogFileForm.ts`, folded, duplicates flagged on the
later row).

## Lifecycles (`pages/Lifecycles.tsx`)

The lifecycles dictionary at `/lifecycles` (nav leaf visible to everyone) — the Namespaces page's sibling minus the
Default radio (the LIFECYCLE dictionary has no default; the server rejects flagged items): non-admins the ordered
read-only numbered list, ADMINs the whole-document editor (drafts with local `key` in `utils/lifecycleForm.ts`,
`RowControls`, one Save → PUT `dictionaries/lifecycles` → re-seed-from-server, `staleAfterSave` freeze, dirty-Cancel
confirm). Query key `["dictionary", "lifecycles"]` (shared with the catalog form's Lifecycle Select). Value rules mirror
the server's shared dictionary grammar (`lifecycleFormValidation` — folded, `NAMESPACE_RE`, duplicates on the later
row). These entries are the ONLY spec.lifecycle values catalog writes accept, globally for every lifecycle-bearing kind.

## Hierarchies (`pages/Hierarchies.tsx`, Port Dictionaries)

The hierarchies dictionary at `/hierarchies` (nav leaf visible to everyone, Port world Dictionaries section, v2.3.0) — a
byte-for-byte sibling of the Lifecycles page, minus the Default radio (the HIERARCHY dictionary has no default; the
server rejects flagged items): non-admins the ordered read-only numbered list, ADMINs the whole-document editor (drafts
with local `key` in `utils/hierarchiesForm.ts`, `RowControls`, one Save → PUT `dictionaries/hierarchies` →
re-seed-from-server, `staleAfterSave` freeze, dirty-Cancel confirm). Query key `["dictionary", "hierarchies"]`. Value
rules mirror the server's shared dictionary grammar (`hierarchiesFormValidation` — folded, `NAMESPACE_RE`, duplicates on
the later row). These entries name the parallel entity hierarchies (composition, deployment, cost centre…) a blueprint
may point one of its single relations at, one per hierarchy, via `hierarchyRelations` (v1.32.0); the first entry is the
one the Entity hierarchy and Entity graph pages open on, and `hooks/useHierarchies.ts` (the `useRegistryQuery` one-liner
over the same key) feeds the blueprint editor's per-hierarchy Selects and both pages' `HierarchyPicker`. Removing a
value still named by a blueprint is refused by the server (409 naming the referrers), so the page's save error surfaces
that conflict verbatim.

## Labels (`pages/Labels.tsx`)

The label registry at `/labels` (nav leaf visible to everyone): non-admins get the read-only table (key, value badges,
kind badges), ADMINs additionally get per-label create/edit/delete — a modal per label (`LabelEditorModal`: key
`TextInput`, values `TagsInput`, kinds `MultiSelect` over `ENTITY_KINDS`), NOT the namespaces whole-document editor (a
label's nested key+values+kinds shape is per-entity CRUD server-side too). Deletes go through `useDeleteConfirm` +
`ConfirmDeleteModal`; saves invalidate the `["labels"]` query (shared with the editor's pickers via
`hooks/useLabels.ts`). Field rules mirror the server's in `utils/labelForm.ts` (`labelFormValidation` — the key/name
grammars re-used from `catalogFileForm.ts`; `labelSaveErrorMessage` maps the case-insensitive key 409 to
`labels.saveConflict`). These labels are the ONLY labels catalog-file writes accept (per kind, values from the closed
list — server-enforced, strict).

## Annotations (`pages/Annotations.tsx`)

The annotation-key registry at `/annotations` (nav leaf visible to everyone) — the Labels-page pattern minus the value
column: non-admins get the read-only table (key, kind badges), ADMINs per-key create/edit/delete in a modal
(`AnnotationKeyEditorModal`: key `TextInput`, kinds `MultiSelect`); deletes through `useDeleteConfirm` +
`ConfirmDeleteModal`; saves invalidate `["annotationKeys"]` (shared with the editor's key Select via
`hooks/useAnnotationKeys.ts`). Field rules mirror the server's in `utils/annotationKeyForm.ts` (the key grammar re-used
from `catalogFileForm.ts`; `annotationKeySaveErrorMessage` maps the case-insensitive key 409 to
`annotations.saveConflict`). These keys are the ONLY `metadata.annotations` keys catalog-file writes accept (per kind —
server-enforced, strict); annotation values stay free strings.

## Tags (`pages/Tags.tsx`)

The tag categories at `/tags` (nav leaf visible to everyone) — the Labels-page pattern verbatim (copy when the feature
differs where the docs say it does; extract only once two registries are byte-identical end to end — see CLAUDE.md's
"Feature template" paragraph): non-admins get the read-only table (category name, tag badges, kind badges), ADMINs
per-category create/edit/delete in a modal (`TagCategoryEditorModal`: name `TextInput`, tags `TagsInput`, kinds
`MultiSelect`); deletes through `useDeleteConfirm` + `ConfirmDeleteModal`; saves invalidate `["tagCategories"]` (shared
with the editor's grouped picker via `hooks/useTagCategories.ts`). Field rules mirror the server's in
`utils/tagCategoryForm.ts` (the `TAG_RE` grammar re-used from `catalogFileForm.ts`; `tagCategorySaveErrorMessage` maps
BOTH 409 causes — name taken, tag owned by another category — to the one combined `tags.saveConflict` message).
Categories are internal-only (never in the YAML); their tags are the ONLY tags catalog-file writes accept (per kind —
server-enforced, strict).

## Types (`pages/Types.tsx`)

The per-kind type dictionaries at `/types` (nav leaf visible to everyone) — the Labels/Tags-page pattern: non-admins get
the read-only table (kind badge, type badges), ADMINs per-dictionary create/edit/delete in a modal
(`EntityTypesEditorModal`: kind `Select` over `TYPE_BEARING_KINDS`, types `TagsInput`); deletes through
`useDeleteConfirm` + `ConfirmDeleteModal`; saves invalidate `["entityTypes"]` (shared with the editor's Type Select via
`hooks/useEntityTypes.ts`). Field rules mirror the server's in `utils/entityTypeForm.ts` (the spec.type single-word
rule; `entityTypesSaveErrorMessage` maps the one-dictionary-per-kind 409 to `types.saveConflict`). The dictionaries are
internal-only (never in the YAML) and INDEPENDENT per kind; their values are the ONLY spec.type values catalog-file
writes accept (server-enforced, strict).
