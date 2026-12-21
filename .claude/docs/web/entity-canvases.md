# The Entity graph, hierarchy, matrix and query bar (`web/`)

Part of the frontend guide; the rules every page shares are in [`web/CLAUDE.md`](../../../web/CLAUDE.md).

## Entity graph & hierarchy (`pages/EntityGraph.tsx`, `pages/EntityHierarchy.tsx`)

Port migration phase 3 (v1.25.0): the entity counterparts of the Graph/Hierarchy pages, over
`GET /api/v1/entities/graph` (blueprint/search filtered, both-ends-shown edges — the catalog graph's rule, enforced
server-side; there is no MISSING-node concept for entities) instead of `GET /files/graph`. Both pages share
`hooks/useEntityGraphFilterState.ts` (`(viewKey, activeBlueprints, registryLoading)`) — a Team select plus a
300ms-debounced `q` (the `EntityGraphFilterControls` panel) and, since 2.4.1, a blueprint-visibility PILL row replacing
the old Blueprints MultiSelect (always visible in 2.4.1, behind the Visibility toggle since 2.4.2): every registered
blueprint starts shown, `blueprintPills.{active,hidden,setHidden}` feeds `components/BlueprintPills.tsx`,
`values.blueprints` carries the visible set only while something is hidden, `noBlueprints` disables the page's query
exactly like the catalog Kind pills' `noKinds`, and `ready` defers the query while the registry is still resolving a
STORED hidden list (an empty/never-hidden state fires immediately, since it needs no registry to compute). Persisted per
view under `toadie.viewSettings.<viewKey>.filter.*` (**not** the URL — canvas views persist per view in localStorage
rather than the URL, per the D2 rule above) — rendered through `components/EntityGraphToolbar.tsx`, below.

**The whole header, collapsible (`components/EntityGraphToolbar.tsx`, a `components/CollapsibleHeader.tsx` composer
since 2.4.2).** `EntityGraphToolbar` renders `PageHeader` itself via `CollapsibleHeader`: the title row carries THREE
`components/ToolbarToggle.tsx` disclosure buttons — Filters (the active-`q`/`team` count badge,
`${viewKey}.filtersOpen`, `FilterPanel`'s own persisted key, reused rather than duplicated), **Visibility**
(`${viewKey}.pillsOpen`, collapsed by default like every other section — NEW since 2.4.2, folding what was a
permanently-visible second row through 2.4.1; its badge counts hidden ACTIVE blueprints plus the caller's
`hiddenRelationsCount`, so a collapsed section never hides state silently), and Query, labelled `entityQuery.toggle`
("Query") and carrying the "Applied · N" badge (`data-testid="entityQuery-applied"`, moved here from the bar itself) —
plus the view's own secondary controls (`children`: the graph's `HierarchyPicker` + layout controls, the hierarchy
page's `HierarchyPicker` + expand/collapse + pinned badge). The Visibility SECTION holds `BlueprintPills` (+ an optional
`pills` node — the graph's Relations group, its chips coloured gray since 2.4.2), and each open section —
Filters/Visibility/Query — appears as a row underneath, in that order, only once opened (Filters/Query keep the bordered
`Paper` styling `FilterPanel` uses; Visibility is a bare `Group`). `queryOpen`/`onQueryOpenChange` are the page's own
`useEntityQuery().open`/`setOpen` (shared across both canvases, so opening it on one keeps it open on the other);
`queryForcedOpen` (a refused run's diagnostics, `runDiagnostics.length > 0`) opens it via a one-way effect — it never
closes an explicit user Close. A first visit therefore shows exactly ONE row (the title) instead of the pre-2.4.1 five.

**Naming note (v2.3.1).** The Backstage Graph page was `RenderGraph`/`render.*` until 2.3.1 and is now `Graph`/`graph.*`
(route `/graph` unchanged, locally stored Graph filters reset once); deliberate splits that a checkup must NOT re-raise:
`entityQuery` (the bar/language) vs `entityQueries` (saved queries) across i18n/hooks/e2e; `/api/v1/entity-types` (the
Backstage `spec.type` dictionary) beside `/api/v1/entities` (Port) — API-breaking to rename, never shown as "entity" in
the UI; `EntitySpec` (the catalog descriptor superset) vs Port's `Entity`; the three unrelated version strings
(`APP_VERSION`, Gradle `1.0.0-SNAPSHOT`, placeholder `package.json` versions).

**Shared layout and frame geometry.** Both graph pages use the cluster request and live frame bounds in
`utils/graphLayout.ts`. The Backstage Graph page assigns namespace keys and draws frames when several namespaces are
visible (not in the tree-only Show everything layout). The Port Entity graph assigns keys from the selected hierarchy.
`components/ClusterFrames.tsx` renders the labels and bounds through React Flow's `ViewportPortal` so they follow the
canvas as it pans and zooms. `utils/hierarchy.ts#HierarchyNode<N>` (default `GraphNode`) and
`utils/graphFold.ts#foldGraph<N>` generalized the same way, so `utils/entityGraph.ts` builds its OWN forest
(`buildEntityHierarchy`, below) and edge shape and still folds through the IDENTICAL function the Graph page uses.
`components/GraphFoldToggle.tsx` (extracted from `CatalogGraphNode.tsx`) and the fold pill styling
(`STATUS_STYLE`/`COLLAPSED_FACE_STYLE`) are shared verbatim by `components/EntityGraphNode.tsx`.

**How `pages/EntityGraph.tsx` is cut.** The page is a composition; every piece below keeps the comments of the bugs
it fixed, and the effect ORDER across them (fold toggle, worker, review stamp, rebuild, refit) is load-bearing, pinned
by `EntityGraph.test.tsx` and `EntityGraph.layout.test.tsx`. Pure shaping, with its own `entityGraphCanvas.test.ts`, is
`utils/entityGraphCanvas.ts` (`foldableGraphOf` chips + Focus thinning, `structuralJob` the layout request,
`decorateEntityLayout` the `baseLayout` body, `styleEdges`, `withGroupFace`, `resolveCanvasView`,
`paintHierarchyFrames`, `ENTITY_GROUPS`). Hooks: `useEntityGraphQuery` (the query run and its diagnostics, shared with
`EntityHierarchy`), `useEntityGraphFoldToggle` (the one stable toggle, reached through a ref), `useEntityGraphCanvas`
(live nodes/edges, review stamp, rebuild and refit effects, frames), `useEntityGraphNodeEvents` (drag persistence, the
click guard, the node menu). Components: `EntityGraphCanvas` (the `ReactFlow` frame), `EntityGraphLayoutControls` +
`EntityGraphLegend` (the toolbar's layout row), `EntityGraphLayoutStatus` (the persistence strip),
`EntityGraphRelationChips`, `EntityGraphLayoutFailure`. The page keeps what ties them: the filter/hierarchy/gate chain,
the `baseLayout` and `structural` memos (their dependency arrays ARE the re-layout contract) and the status ladder
choosing what the body shows. The Backstage `Graph.tsx` still carries its own copies of the layout strip and drag
guards; they differ only in their `graph.*` strings.

**The forest is ONE named hierarchy of a blueprint's `hierarchyRelations`, not containment fields (v1.32.0).** A
blueprint maps hierarchy ids — the values of the admin-curated `hierarchies` dictionary — to one of its `many: false`
relations each, and every entity-graph edge carries `hierarchies: string[]`, the ids it is a parent link of (empty on
ordinary and ownership edges; one relation may serve several hierarchies, so an edge may list two).
`buildEntityHierarchy(graph, hierarchyId)` picks an entity's parent as the target of the FIRST shown edge in payload
order whose `hierarchies` includes the SELECTED id (a self-edge is ignored; a stale array value still surfacing several
such edges resolves to that first one); an entity with no shown edge for that id is a root, and cycles break exactly
like `buildHierarchy` — promote the sorted-first node of an unreached island to a root (sort key blueprint → title → id,
since entities carry no kind tier). Entity node ids use `"<blueprint>|<identifier>"`. Catalog node ids use
`kind:namespace/name`. **Which hierarchy is shown is the viewer's pick**: `components/HierarchyPicker.tsx` (a compact
Select over `useHierarchies()`, disabled with a hint while the dictionary is empty) sits in both pages' toolbars; the
pick persists PER VIEW in localStorage (`useStoredState("entityHierarchy.hierarchy")` / `("entityGraph.hierarchy")` —
the canvas posture: filters stay in localStorage, never the URL) and
`utils/entityGraph.ts#effectiveHierarchyId(stored, values)` resolves it — the stored id if it is still a dictionary
value, else the FIRST value, else `""` (every entity a root). On the Entity graph the fold containment AND the
thick-solid edge style follow the SELECTED hierarchy only; style the concrete edge's own `hierarchies` membership, not
its relation name (another blueprint may use the same name without mapping it to that hierarchy). Folded stand-in dashes
and ownership styling retain precedence; edges of other hierarchies draw as ordinary relation edges. The per-user layout
document's `collapsed` list stays ONE list applied along whichever hierarchy is selected — a node folded in one
hierarchy is folded in another wherever it has descendants there (deliberate: the document is view state keyed by node
id, not by hierarchy). Which relation feeds each hierarchy is admin-picked per blueprint:
`utils/blueprintFormModel.ts`'s `hierarchyRelations: Record<string, string>` (emitted by `blueprintFormMapping.ts`)
renders as one clearable Select PER dictionary entry in `BlueprintFormFields.tsx`'s `HierarchyFieldset` (options
restricted to `singleRelationIds` — non-blank, `many === false`; a stored key the dictionary no longer holds renders as
a warning row so the admin can clear it, since its PUT would otherwise 400) and follows the **"derive, don't clear"**
rule per entry — an entry is emitted only while it still names a current single relation, so flipping that relation to
`many` or removing it silently drops the entry from the request/preview, and the field is omitted entirely when no entry
survives. `utils/ontologyExport.ts` emits the map when non-empty. **The Entity hierarchy shares the Backstage
Hierarchy's flat, windowed rendering (2.20.1):** `flattenTree` (`utils/treeRows.ts`) turns the selected hierarchy's
visible forest into rows (the same `pathKey` chain, so Pin/Collapse all keys are unchanged) rendered through
`components/VirtualTreeList.tsx` — every row flows up to 300, only the rows in view are mounted above that; see "The
hierarchy view".

**Hierarchy frames.** Every expanded branch with visible children gets a frame labelled with the
parent entity's display name. In a domain → system → service tree, the domain frame wraps the
system frame, and the system frame wraps the system and its services. Collapsing the system removes
its frame and hides its descendants. Its node still belongs to the domain frame. Leaves, isolated
roots, and synthetic blueprint group nodes have no frame of their own. Each expanded frame's
parent card has a darker gray surface in light mode and a lighter charcoal surface in dark mode.
The tint disappears when the frame closes or its children are filtered out. The named frame and
fold control identify the parent.

**Frame levels and zoom (2.56.0).** The controls use the selected hierarchy's participating blueprint
levels. Options show the parent path, so System → Service and System → API are separate choices.
Recursive blueprint levels are marked as such. Frame level checks govern the frame and parent tint.
Toggling a check preserves the node positions, fold controls and relations. All levels start on.

**Zoom to level** opens the ancestors of the chosen type and folds the chosen entities, their
descendants and the other branches that have children. When a type recurs along one path, its
outermost occurrence anchors the fold. Each collapsed node represents its hidden descendants on
relation edges. Zoom selects only the chosen frame level. Its frames become visible as you expand
nodes at that level. Individual fold changes in this view are temporary. Clearing zoom restores
previous frame visibility and the underlying graph's fold. The large-graph gate still applies to
the zoomed view. **Show everything** above the gate uses the existing tree-only layout, placed compactly
since 2.84.0 and framed since 2.86.0 (`graph.md` "Group roots and the tree-only layout").

On the node card, the blueprint badge truncates long titles within its share of the row.
The entity identifier keeps its own space. The node tooltip and entity page show the full text.

The Entity graph derives both layout clusters and frames from the selected hierarchy and the
nodes drawn after folding. The layout worker limits compound clustering to the first three frame
levels to bound Dagre's work. Deeper visible branches still get frames, and automatic placement
spaces sibling frames apart. Relation chips control edges independently of containment. Switching
hierarchy recalculates both cluster layout and frame membership, which stays paired with the
layout result while the worker computes a replacement. Frames use live node positions so manual
drags resize the branch and its enclosing frames. **Show everything** above the large-graph gate
uses the compact tree-only layout, which since 2.86.0 reserves each frame's room around its branch,
so its frames need no separation; only the frames in view are mounted.

**Persistence.** The relation-family chips on both pages are deliberately UNPERSISTED plain `useState` (every relation
starts shown — the Graph page's own posture, restated here), a separate dimension from the persisted filter state above.
Layout (mode/positions/collapsed) is a SEPARATE per-user document from the Graph page's: `hooks/useGraphLayout.ts` now
takes a `view: "graph" | "entityGraph"` and looks up `LAYOUT_VIEWS[view]` for its query-cache controller key
(`graphLayoutController` / `entityGraphLayoutController`, one `GraphLayoutController` per `(view, userId)` pair) and its
`GET`/`PUT` pair (`getGraphLayout`/`setGraphLayout` vs. `getEntityGraphLayout`/`setEntityGraphLayout` in `api/users.ts`)
— the Graph page's existing call sites, key, and tests stay byte-identical since `view` defaults to `"graph"`.

**Entity page links (2.44.0).** A graph node click and the hierarchy row's identifier open the entity's read-only page
by identity (`entityViewPath(blueprint, identifier)` — see "Entities", "Entity page address"); the node context menu
(`EntityNodeContextMenu`, accessible name `entityGraph.nodeMenuAria` "Actions for {name}") and the hierarchy row's kebab
lead with the shared `components/EntityLinkMenuItems.tsx` (Open · Copy link) — the graph's menu adds an Edit item
(`editEntityPath`, which is why the menu target carries `entityId`) and a divider before the Query group, the
hierarchy's kebab keeps its Pin / Edit / Delete.

**Tests and access.** `src/test/reactFlowStub.tsx` (extracted from `Graph.test.tsx`) is now the ONE `@xyflow/react` mock
for all three page tests: a node's face text is `name ?? identifier` bracketing `status ?? blueprint`, so it renders
both the catalog `GraphNode` and the entity `EntityGraphNode` without touching the Graph page's existing text
assertions. Like every other entity feature, there is **no `isAdmin()` gate anywhere on these two pages** — entities are
the shared workspace the Entities section above describes, and Pin/Edit/Delete on the Entity hierarchy tree are
available to every authenticated user.

**Layout (2.20.0).** The Entity graph's layout runs in the same worker and behind the same large-graph gate as the Graph
page — see "Layout off the main thread (2.20.0)" and "The large-graph gate (2.20.0)" under "The Graph page"; the
hierarchy/ownership edge styles and tier dots are `baseLayout` decoration, and the selected hierarchy's edge keys and
frame membership ride the structural job so a result is decorated against the hierarchy it was laid out for.

**Tier Focus (2.18.0).** `useEntityGraphFilterState(viewKey, activeBlueprints, registryLoading, tierOf)` also owns a
stored `${viewKey}.filter.focusTier` (`hooks/useTierFocus`, exposed as `controls.focus`/`setFocus` and rendered by
`EntityGraphFilterControls` as a `TierFocusSelect` in the Filters panel — all three pages, graph, hierarchy and errors).
The pages pass `tierOf = blueprintTierLookup(blueprints)` from the loaded registry. A set Focus folds into the SAME
visible `blueprints` value: the pill-visible blueprints whose tier is within it (untiered excluded), sent as the
`blueprint` param whenever the Focus or a hidden pill actually narrows the set; `noBlueprints` covers an EMPTY
intersection (the pages already render the empty state / the Errors page's match-nothing scope for it), `ready` also
waits for the registry while a Focus is stored (a not-yet-loaded registry has no tiers), and an active Focus counts +1
into `activeFilterCount` (a Select, unlike the never-counted pills). `BlueprintPills` leads each chip with the
blueprint's `TierDot` and, while a Focus is active, DIMS the blueprints outside it (`data-out-of-focus` on the chip
root, `.outOfFocus` in `theme.module.css`, a native tooltip `common.tier.outOfFocus`) — still togglable, since the pills
are the user's own visibility set and the Focus never edits them. The Entity GRAPH additionally thins relation EDGES:
`filterEdgesByTierFocus(edges, nodes, blueprints, focus)` (`utils/entityGraph.ts`) keeps an edge only when its
relation's tier on the SOURCE node's blueprint is within the Focus (untiered relations drop; `$team` ownership edges
always stay), applied after the relation-chip filter and BEFORE the fold and dagre layout, while the containment forest
keeps reading the full payload so every node stays collapsible. The Hierarchy applies the node Focus only — dropping
parent edges would re-root its trees. `EntityGraphNode` and the hierarchy row's blueprint `Badge` lead with the
blueprint's dot (the graph page stamps `tier` on each node's data; the tree passes `tierOf` down). `useBlueprints()`
returns one stable empty list until the registry loads, because the graph's structural layout memo depends on it while a
Focus is set (a fresh `[]` per render looped the layout effect); with no Focus the memo ignores the registry entirely
(2.20.0).

## Entity matrix

Open **Entity matrix** under Port → Ontology (`/entity-matrix`). Pick one blueprint and one
hierarchy. Both axes list the same blueprint's entities, with identifiers to distinguish entities
that share a title. If any entity has an immediate parent in the picked hierarchy, both axes group
entities under those parents. Groups and their members sort by title, with parentless entities
together at the end. Changing the hierarchy updates the groups, including when you count direct
relations only. Parent headers, compact columns, and the grouped drawer are available from
2.57.0. Follow the row to the column to read a directed count.
For example, if a workload under Checkout calls a workload under Payments in Composition,
the **Checkout → Payments** cell counts that relation. The reverse cell counts relations in
the opposite direction. Switching to Deployment can move either workload into a different
subtree and change which cells count the original relation.

- **Include descendant relations** starts enabled. Each endpoint can be its axis entity or
  any descendant in the selected hierarchy, including descendants of other blueprints. When
  disabled, both endpoints must be the axis entities themselves. An empty hierarchy dictionary
  also gives direct-only counts. If one axis entity nests under another of the same blueprint,
  an edge may appear in both scopes, once in each matching cell. The diagonal counts relations
  inside one scope.
- **Relation types** lists the concrete relation types that can contribute anywhere in the
  current matrix. A switch applies to the source blueprint and its relation identifier. Types
  with the same identifier on different blueprints have independent switches. Declared parent
  relations count as dependencies and can be filtered. Hiding them from the counts preserves
  the hierarchy used to find descendants. Synthetic `$team` ownership edges are excluded.
- Each cell shows the exact count. Green **Cohesion** cells connect axis entities with the same
  immediate parent in the picked hierarchy. Orange **Coupling** cells have no shared parent,
  including when either entity is parentless. The category follows the axis entities even when
  the cell counts relations from descendants. Circles and diamonds repeat the legend's categories
  without relying on color. Both scales use fixed bands of 1, 2–3, 4–7, and 8 or more. Zero is neutral.
- **Hide empty rows and columns** starts off. Turn it on to remove rows with no outgoing dependencies
  and columns with no incoming dependencies under the active relation and descendant filters.
  The check uses the entire selected blueprint before paging, so a link outside the current window
  keeps its source row and target column. The axes can end up with different lengths.
- Vertical labels and flexible column widths keep the matrix compact.
  The matrix uses the space below its controls and scrolls inside its frame only along an
  axis that overflows. On short screens the page can scroll vertically to keep the controls
  and rows reachable. Column headers and both levels of row headers stay visible during
  matrix scrolling. A parent's header spans its members in the current window. Large
  blueprints show 16 entities per axis window. Page rows and columns independently to compare
  any pair.
- Click a cell to open its concrete relations, including each original source and target and
  the relation definition's identifier, description, cardinality, and requiredness. Port
  relation edges carry no instance properties. Expand **Show entity properties** on a relation
  to read its endpoints' properties, including metadata stored on relation entities such as
  an API adoption. Endpoint links open their read-only entity pages. **Group by** organizes
  concrete dependencies by relation type, source entity, or target entity. Each disclosure
  shows the group's total and can be expanded independently. A sole group opens by default.
  Relation types keep their source blueprint scope. The drawer fits narrow screens and shows up
  to 20 group summaries per page. Each expanded group pages its own dependencies in sets of 20,
  so a large group leaves its neighbors reachable. Properties expand for one dependency at a time.

`pages/EntityMatrix.tsx` persists the blueprint and hierarchy choices per view using
`useStoredState`. Relation switches and descendant inclusion start fresh on blueprint change
and route remount. The page uses the existing unfiltered `GET /api/v1/entities/graph` so a
blueprint pick cannot remove other blueprints' descendant endpoints. The graph's active,
resolved relation edges drive both counts and drill-down. `utils/entityMatrix.ts` shares
the hierarchy forest and its stable cycle handling with Entity graph and Entity hierarchy.
Counts and details apply the same filters. The drawer uses the existing entity read API
for properties on demand. Enforcement lives in `entityMatrix.test.ts`,
`EntityMatrix.test.tsx`, `EntityMatrixDetails.test.tsx`, and `e2e/tests/entity-matrix.spec.ts`.

## Entity query bar (v2.0.0, `components/EntityQueryBar.tsx`)

**One bar, two canvases, one account-scoped stored pair, collapsible since 2.4.1.** The Entity graph and Entity
hierarchy pages render the same `EntityQueryBar` inside `EntityGraphToolbar`'s Query SECTION — a
third toolbar row mounted only while `useEntityQuery().open` is true (persisted, shared, like the
draft/applied pair below), toggled from the title row's Query `ToolbarToggle`. `hooks/
useEntityQuery.ts` is deliberately NOT per view: `useEntityQueryStoredState("text")` is the
draft, `useEntityQueryStoredState("applied")` the query that actually narrows the graph request
(`getEntityGraph({...filters, query: applied || undefined})`, `applied` in the react-query key),
`useEntityQueryStoredState("open")` the section's own open flag — all three survive a page
switch and hit the cache for the same authenticated account. The picked saved-query id uses the
same account partition. Logout/account switches synchronously expose the new account's partition;
ownerless pre-partition `entityQuery.*` keys are discarded rather than guessed at or migrated.
**Invariant: a blank draft always derives an empty applied query** —
`applied` is `draft.trim() === "" ? "" : storedApplied`, an effect normalizes a legacy stale pair
on mount, and `setDraft("")` clears the stored value eagerly too — so erasing the editor text by
hand shows the full graph again immediately, with no Run/Clear needed. Running happens ONLY on
Run / Mod+Enter (both share the blank guard, `run()` itself now also a no-op on blank) — never
per keystroke — plus on load when an applied query is stored; `clear()` empties both; `runText
(text)` sets both at once AND opens the section (the saved-query pick and every canvas context
action land somewhere the user can see, even from a collapsed start). `EntityQueryBar` itself
carries no badge any more (that moved to the Query toggle, `data-testid="entityQuery-applied"`
kept) — its own Clear is `disabled={value === "" && applied === ""}`, so it stays available
whenever there is either a draft to erase or a still-narrowing applied query. **Diagnostics have
two sources with a precedence rule**: `hooks/useQueryDiagnostics.ts` debounces the DRAFT 300 ms
into `POST …/entities/query/check` (keyed by the text, so a stale response can never overwrite a
newer one; blank checks nothing), while a REFUSED run's `400` carries `diagnostics` read off the
transport error by `utils/queryDiagnostics.ts#queryProblemDiagnostics` (the `entitySaveFindings`
clone) — the run's diagnostics win only while `draft === applied`; the moment the user edits, the
live check takes over, since the run's positions describe text that no longer exists. A refused
run's diagnostics ALSO drive `EntityGraphToolbar`'s `queryForcedOpen`, reopening the section by
itself. When a graph error carries diagnostics the page suppresses its generic load-failed Alert
(the bar is the error surface).

**The editor.** `components/QueryEditor.tsx` wraps ONE CodeMirror 6 `EditorView` per mount
(`@codemirror/state|view|language|autocomplete|lint|commands`, `@lezer/highlight` — all MIT,
bundled same-origin under the unchanged CSP; their injected styles ride the existing
`style-src 'unsafe-inline'`; the `codemirror` `manualChunks` group in `vite.config.ts` is shared
by both lazy pages): `utils/queryLanguage.ts#cypherStream` is a `StreamLanguage` tokenizer (no
Lezer grammar build step) mapped to highlight tags; `utils/queryCompletion.ts#queryCompletions`
is a PURE, best-effort completion source over the text before the cursor — blueprints by title
after `(v:`/`|`, the left node's relation keys ∪ hierarchy ids ∪ `$team` in an edge body,
properties + the nine `$` metas after `v.` — plus `$rules`/`$violations` (`CONFORMANCE_METAS`, 2.42.0) only while
conformance is enabled (`QueryCompletionSchema.conformance`, which `EntityQueryBar` fills from the shell's CACHED
`useConformanceEnabled(false)` answer, never a fetch of its own) — (after an edge variable only `$tier`, single-hop
edges only),
a property's `enum` values after `v.prop =`/`IN [`,
clause keywords at clause starts, every name through `quoteIfNeeded` (bracket scanning skips
quoted runs, so a `(` inside a string is text); `toLintDiagnostics` maps 1-based/end-exclusive
server positions to clamped offsets (positionless → the whole doc). External `value` changes are
dispatched only when they differ from the doc; `onChange`/`onRun` live in refs so the view is
built once; compartments follow `useComputedColorScheme`, the localized placeholder, and localized
content attributes without replacing the document, selection, or undo state. The content element carries
`aria-label` (the `entityQuery.label` string — e2e's `getByRole("textbox", { name: "Entity query" })`)
and `aria-multiline`. `QueryEditor.test.tsx` mounts the REAL editor under happy-dom with two
shims (`document.createRange` + `ResizeObserver`); page and bar tests mock it as a `<textarea>`.
i18n namespace `entityQuery` (EN/PL, Polish plurals on `appliedCount`); the diagnostics list
renders the server's `message` verbatim plus "Did you mean `x`?" and "line L, column C".

**Guided query builder.** `components/EntityQueryBuilderModal.tsx`, opened from the shared bar,
uses the pure model/generator in `utils/queryBuilder.ts`. Its draft ownership, supported
subset, and required/optional connection semantics are defined in
`.claude/docs/entity-query-language.md` under "Guided query builder". Preserve the explicit
Use query → editor draft → Run sequence; do not parse hand-written text heuristically or
silently apply form edits. Keep EN/PL copy and the builder's focused tests synchronized.

**Saved queries (v2.1.0, `components/EntityQueryPicker.tsx`).** The `LensPicker` clone in the
bar's header row, on both canvases: `api/entityQueries.ts` + `hooks/useSavedEntityQueries.ts`
(`useRegistryQuery`, key `["entityQueries"]`) over `/api/v1/entity-queries`; the picker takes the
bar's `draft` and `onPick = query.runText`, so picking sets the editor text AND runs it; the
"Modified" badge means the draft drifted from the picked query's text; Save as / Save changes /
Rename-visibility / Delete are the lens actions with the same conflict (409) / forbidden (403,
a foreign public query) / gone (404) mappings, plus a `400` carrying `diagnostics` (the text no
longer parses) surfaced under the dialog's name field — the dialog always saves the CURRENT
draft, never a copy of its own. i18n namespace `entityQueries` (EN/PL). The picked id is stored under
`entityQuery.account.<userId>.picked` — shared by both canvases like the draft/applied pair, so the pick (and its
owner-only actions) survives the Entity graph ↔ Entity hierarchy switch. Clearing the select only
forgets the pick; it never clears the bar (that is the bar's own Clear).

**Check flag (2.46.0).** An ADMIN marks a PUBLIC saved query as a check (rules and caps:
`.claude/docs/entity-query-language.md` "Check queries"): `setSavedEntityQueryCheck` in
`api/entityQueries.ts` (`PUT …/{id}/check`; a mark sends `expectedUpdatedAt`, the picked row's `updatedAt`, so the
server binds the mark to the text the admin was looking at). The picker shows a violet "Check" badge beside the
Modified badge for any marked pick, and offers Mark/Unmark in the actions menu OUTSIDE the `owned`
block (any `isAdmin()` caller, any PUBLIC pick) — it invalidates `["entityQueries"]` and
`["entities","errors"]`, and its failures go through `saveErrorMessage` with the fixed
`entityQueries.check.error.*` vocabulary (403 forbidden, 409 not public, 400 registry full) plus the typed
`urn:toadie:entity-query-changed` `409` (`isEntityQueryChanged`: "the query changed since you reviewed it" — the list is
refetched so the next mark binds to the stored version). The
creator's flows mirror the server's clear rule (`clearsCheck`, toast only — the server decides):
Save changes / the editor toast says "its check mark was removed" when the write goes PRIVATE or
renames or changes the text as a non-admin; the editor modal carries a note for a check and the delete body
warns that its findings disappear.

**Canvas context actions (v2.2.0).** `utils/queryTemplates.ts` holds the pure query builders (`expandQuery(node, hops)`,
`ancestorsQuery`/`descendantsQuery(node, hierarchyId)`, `ownedByQuery(teamIdentifier)` — every name through
`quoteIfNeeded`/`stringLiteral`), and `components/EntityQueryActionItems.tsx` renders them as the "Query" group of
Mantine `Menu.Item`s shared by two surfaces: the Entity graph's node context menu
(`components/EntityNodeContextMenu.tsx` — a controlled `Menu` anchored to an invisible target at the pointer, opened by
React Flow's `onNodeContextMenu`, surfaced in `src/test/reactFlowStub.tsx`) and the Entity hierarchy's `RowActionsMenu`
after a divider. Ancestors/Descendants address the canvas's SELECTED hierarchy and are omitted when the dictionary is
empty; "Owned by this team" appears on `_team` nodes only. Each item calls `useEntityQuery().runText(text)`, so the
generated query lands in the shared bar (draft AND applied) and runs at once — nothing new is stored, and the
saved-query picker sees it as an ordinary modified draft.
