# Entity graph (Port migration phase 3)

- **Spec**: [tests/entity-graph.spec.ts](../tests/entity-graph.spec.ts)
- **Actors**: the seed administrator (`admin@toadie.local`) seeds the throwaway registry state
  and user; one throwaway regular user owns every layout interaction
- **Owns** (exclusive server-side state): two throwaway blueprints (`e2e-eg-*-bp-parent`, a
  `peer` MANY self-relation; `e2e-eg-*-bp-child`, a single `parent` relation to the first
  flagged as the `composition` entry of its `hierarchyRelations`) created via the API, their
  four `e2e-eg-*` entities
  (two parents, two children, one parent Direct-owned by the throwaway team below), one
  throwaway `e2e-eg-*`-marked `_team` entity (never a foreign `_team`/`_user` row — that
  system blueprint is shared workspace-wide state this spec only ever adds its own row to),
  and one throwaway user who owns `/users/{id}/entity-graph-layout` — never the seed admin's
  layout. All removed at the end. Every identifier shares one run marker
  (`uniqueText("e2e-eg")`) so the graph can be narrowed to this run's own rows with the `q`
  filter once `_team` — a workspace-wide blueprint other specs also write to — joins the
  blueprint filter. The large-graph journey (second scenario) additionally owns one more
  throwaway `e2e-eg-*-bp-large` blueprint (a single self-`parent` relation flagged as the
  `composition` entry of its `hierarchyRelations`) and its 320 chained `e2e-eg-*` entities,
  and runs as the seed admin, whose own layout document it only READS (a PUT of it fails the
  journey). The flat-entity journey (third scenario, 2.51.0) owns one more `e2e-eg-*-bp-flat`
  blueprint of the same shape and 320 root `e2e-eg-*` entities, under the same admin read-only rule.

## Scenario: the entity graph filters by blueprint, folds hierarchy, and persists a manual layout

1. The admin signs in and seeds two throwaway blueprints via the API: a parent blueprint with
   a `peer` many self-relation, and a child blueprint with a single `parent` relation to the
   parent blueprint flagged as the `composition` entry of its `hierarchyRelations`.
   - *Expected*: both creations succeed (`201`).
2. The admin seeds five entities via the API: a throwaway `_team` entity, two parents (p1, p2,
   with p1's `peer` relation naming p2 and its `team` naming the throwaway team), and two
   children (c1, c2, both with `parent` naming p1).
   - *Expected*: all five creations succeed (`201`).
3. A throwaway user is created and signs in, then opens **Entity graph** from the nav's Port
   Ontology section.
   - *Expected*: the page renders its own heading.
4. They expand the filter panel, set the search filter to the run's own marker, and open the
   Visibility section from its title-row toggle (the Blueprints pill row it holds starts every
   blueprint shown, so the two throwaway blueprints plus `_team` need no picking — the run's
   own search marker is what isolates this run from other specs' blueprints/entities/teams
   running in parallel).
   - *Expected*: exactly the four seeded entities' identifiers plus the throwaway team's are
     visible. One hierarchy frame crosses the blueprint boundary around p1 and its two child-
     blueprint descendants and is labelled with p1's entity title. Only p1 has a **Root** badge.
     The singleton p2 and team roots sit outside the frame.
5. They toggle the child blueprint's pill off, then back on, in the Blueprints group, opened
   from the title-row Visibility toggle.
   - *Expected*: the two child entities disappear while off (the parent and team stay), and
     reappear once the pill is back on.
6. They toggle the `peer` relation chip off, then back on.
   - *Expected*: the graph's edge count drops from four (p1--peer-->p2, c1--parent-->p1,
     c2--parent-->p1, and the ownership edge p1--$team-->team) to three while the chip is off,
     and returns to four once it is back on; the five nodes themselves are unaffected — a
     relation chip governs edges, not entities.
7. They toggle the `$team` relation chip off, then back on.
   - *Expected*: the same drop from four edges to three and back, this time removing only the
     ownership edge.
8. They set the toolbar's Team filter to the throwaway team.
   - *Expected*: p1 (the entity it owns) and the team entity itself (the server's
     self-match rule) both stay visible; they clear the filter afterwards.
9. They collapse p1 via its own fold toggle, then expand it again.
   - *Expected*: collapsing hides c1 and c2 (p1's hierarchy-relation descendants — the
     admin-picked `parent` relation) and the pill names the hidden count (2); the throwaway
     team stays visible throughout (ownership never nests). The **Root** badge stays clear of
     the collapsed count button on p1. While collapsed, with the pill on
     screen, an axe scan of the page's `<main>` (WCAG A/AA, the accessibility spec's colour-
     contrast waiver) reports zero violations — the pill's accessible name carries the visible
     count outside any parenthetical; expanding restores c1/c2.
10. They switch the layout to Manual and drag p1 to a new canvas position.
    - *Expected*: the drag produces exactly one `PUT /api/v1/users/{id}/entity-graph-layout`
      whose body's `positions` map contains the node id `<parent-blueprint>|<p1 identifier>`,
      asserted `204` outside the response predicate.
11. They reload the page.
    - *Expected*: Manual stays selected and p1's dragged position is restored — both from the
      re-fetched server document, confirmed via the node's canvas transform and the raw GET
      response.
12. Cleanup (API): the two children, then p1, then p2 (p1 is the referrer, deleted before its
    own peer target), then the throwaway team (now unreferenced), then the child blueprint,
    then the parent blueprint, then the throwaway user.

## Scenario: a large entity graph opens folded to its top level and shows everything on request

1. The admin signs in and seeds one throwaway blueprint via the API (a single self-`parent`
   relation flagged as the `composition` entry of its `hierarchyRelations`), then imports 320
   entities of it through `POST /api/v1/entities/import` in two batches of at most 200: eight
   chains of forty, each entity's `parent` naming the previous one except the chain's root.
   - *Expected*: the blueprint creation succeeds (`201`) and every import row is `CREATED`.
2. They open **Entity graph**, expand the filter panel and set the search filter to the run's
   own marker.
   - *Expected*: 320 nodes are over the large-graph gate's 300, so the canvas opens on the
     top-level overlay by itself (2.22.0): the canvas wrapper reports eight drawn nodes (the
     chain roots, all mounted), a "Top level" badge is shown, and neither the "Large graph"
     panel nor the empty state appears. The roots show collapsed fold pills, and an axe scan of
     `<main>` (as above) reports zero violations over exactly that state.
3. They clear the "Top level" badge.
   - *Expected*: the "Large graph" panel returns and names the selection (320 nodes); no canvas
     node is drawn.
4. They click **Show everything**.
   - *Expected*: all 320 nodes are laid out (the dagre layout ran off the main thread; the
     canvas wrapper reports 320 drawn nodes) and only those in view are mounted (at least
     one) — above the gate's 300-node limit React Flow mounts just the visible nodes. The
     panel and the badge are gone.
   - *Expected (whole journey)*: no `PUT` of `entity-graph-layout` was ever sent — the gate's
     choices, the default overlay included, are transient view state, never persisted.
5. Cleanup (API): every entity newest first (a referrer before its target), then the blueprint.

## Scenario: a flat entity graph opens folded under one group per blueprint

1. The admin signs in and seeds one throwaway blueprint via the API (a single self-`parent`
   relation flagged as the `composition` entry of its `hierarchyRelations`), then imports 320
   entities of it through `POST /api/v1/entities/import` in two batches of at most 200 — every
   one a root: none names a `parent`.
   - *Expected*: the blueprint creation succeeds (`201`) and every import row is `CREATED`.
2. They open **Entity graph**, expand the filter panel and set the search filter to the run's
   own marker.
   - *Expected*: 320 flat nodes are over the large-graph gate's 300 and no tree can fold them,
     so (2.51.0) the canvas opens on the top-level view by itself with ONE synthetic group
     node: the canvas wrapper reports one drawn node, a "Top level" badge is shown, and neither
     the "Large graph" panel nor the empty state appears. The group is a `group` named "E2E EG
     Flat Blueprint group, 320 entities", shows the blueprint's title and "320 entities", and
     carries the fold pill "Expand E2E EG Flat Blueprint group, 320 hidden"; an axe scan of
     `<main>` (as above) reports zero violations over exactly that state.
3. They click the group's face.
   - *Expected*: nothing happens — the page stays on `/entity-graph` (a group is not a link).
4. They click the group's fold pill.
   - *Expected*: the group and its 320 members would be 321 nodes, over the limit again, so the
     "Large graph" panel names "Nodes: 321". Clicking **Show top level** in it returns to the one
     group node.
5. They clear the "Top level" badge and click **Show everything**.
   - *Expected*: the panel names the real selection ("Nodes: 320", no group node); Show
     everything lays all 320 out as the hierarchy tree (no hierarchy edges exist, so one column;
     the canvas wrapper reports 320 drawn nodes) and "The graph layout did not finish" never
     appears.
   - *Expected (whole journey)*: no `PUT` of `entity-graph-layout` was ever sent — the groups and
     the gate's choices are transient view state, never persisted.
6. Cleanup (API): every entity newest first, then the blueprint.

## Not covered here (and why)

- **Switching between two hierarchy selections and re-framing the same entities** — pinned by
  `EntityGraph.test.tsx`; this journey avoids replacing the workspace-wide `HIERARCHY`
  dictionary and instead proves the selected `composition` membership across two blueprints,
  including unframed singleton roots.
- **The full filter/graph-endpoint rule table** (the `q` substring filter, unknown-identifier
  folding to an empty graph, stale/dropped relation targets) — pinned by `EntityGraphTest` and
  `EntityTest`; the journey proves the blueprint pills narrow the shown workspace.
- **The layout persistence lifecycle** (loading/error/retry states, debounced vs immediate
  saves, coalesced queued edits) — pinned by `graph-persistence.spec.ts`'s equivalent journey
  over the Backstage Graph page's twin document and by `useGraphLayout.test.ts`; this journey
  proves one real drag→save→reload round trip on the Entity graph's OWN document/endpoint.
- **The fold rule matrix** (multi-placement forests, folded/merged edge counting and labels) —
  pinned by `graphFold.test.ts` and `entityGraph.test.ts`; the journey proves one collapse/
  expand cycle end to end.
- **The gate's rule matrix and the layout worker's lifecycle** (the 300-node boundary on both
  sides, the top-level fold's root selection, stale-result dropping, supersede/deadline by
  termination, the synchronous fallback, the 400 layout-cap message) — pinned by
  `graphGate.test.ts`, `useLargeGraphGate.test.ts`, `useGraphLayoutWorker.test.tsx` and the
  page tests; the journey proves the one real round trip with a real worker under the
  production CSP.
- **Inherited ownership and the `TEAM_TARGET_MISSING`/`TEAM_NOT_ALLOWED` findings** — pinned by
  `EntityOwnershipTest`; this journey proves one Direct-owned entity's ownership edge end to
  end.
