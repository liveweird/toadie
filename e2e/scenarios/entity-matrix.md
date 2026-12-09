# Entity matrix

- **Spec**: [tests/entity-matrix.spec.ts](../tests/entity-matrix.spec.ts)
- **Actors**: the seed administrator (`admin@toadie.local`) only. Blueprint creation is
  administrator-managed; every authenticated user can read the graph and matrix.
- **Owns** (exclusive server-side state): two `e2e-em-*` throwaway blueprints and eighteen
  `e2e-em-*` entities, created through the API and removed at the end. The second hierarchy
  value is owned by global setup/teardown and read through `runHierarchy()` so this spec does
  not race the whole-document Hierarchies writer.

## Scenario: the Entity matrix aggregates descendant relations by hierarchy and drills into a cell

1. The admin creates an axis blueprint with a many-valued `depends_on` self-relation and a
   child blueprint with `composition_parent`, `deployment_parent`, and many-valued `calls`
   relations. The first two relations map to `composition` and the run's second hierarchy.
   - *Expected*: both blueprint creations succeed (`201`).
2. They create axis entities A and B, plus sixteen child workloads. In
   composition, A-workload and B-workload sit under their same-letter axis entities. In the second
   hierarchy, A-workload and B-workload swap parents. The other workloads belong to A
   in both hierarchies. A-workload calls B-workload, and workload 4 calls sibling workload 3.
   - *Expected*: all eighteen entity creations succeed (`201`).
3. They open **Entity matrix** from the Port sidebar and choose the axis blueprint.
   - *Expected*: the route is `/entity-matrix`, the page has one Blueprint picker which starts
     unselected, and the same two entities label the matrix rows and columns. The hierarchy
     starts on `composition`; **Include descendant relations** starts enabled. Cells with counts
     of one and three use distinct orange coupling shades with readable counts in light and dark
     modes. The legend shows each category and both palettes meet text contrast requirements.
     The three-dependency cell shows three counted groups. Opening two groups and closing one
     keeps the other open.
4. They open **Relation types** and turn off the axis `Depends on` relation and both hierarchy
   relations, leaving only the child blueprint's `Calls` relation.
   - *Expected*: each relation type is independently named with its titles and qualified
     identifier. Containment relations remain ordinary, filterable dependencies.
5. In `composition`, they open the A -> B cell with one dependency.
   - *Expected*: the details drawer shows the `Calls` relationship and its concrete origin
     A-workload and target B-workload, even though the aggregate cell is A -> B. The wider drawer
     shows a collapsible group for each relation type and regroups by either concrete endpoint
     on demand. A sole group opens automatically.
     Expanding entity properties shows A-workload's `Payment consumer` value. Closing returns
     focus to the selected cell.
6. They switch to the run's second hierarchy.
   - *Expected*: the same concrete relation moves to B -> A with count 1; A -> B becomes 0.
7. They turn **Include descendant relations** off and on.
   - *Expected*: B -> A changes to 0 while off and returns to 1 while on.
8. They check **Hide empty rows and columns**, turn off the remaining `Calls` relation type, then
   uncheck **Hide empty rows and columns**.
   - *Expected*: only column A remains because both calls target A. With `Calls` off, the empty
     state is shown and the checkbox stays available. Unchecking it restores the zero-count cells.
9. They pick the workload blueprint, run the matrix through the accessibility smoke check,
   and narrow the viewport.
   - *Expected*: the parent A group spans its fifteen workloads on each axis, column labels are
     vertical, the call between siblings is green and marked as cohesion, and the full
     sixteen-by-sixteen matrix fits at 1440 × 1200 without either
     scrollbar. The scoped axe scan passes. At 375 px the matrix scrolls inside its own region
     with both row headers pinned. The details drawer and grouping picker fit the viewport.
10. Cleanup (API): delete relation sources before targets, then the child blueprint before the
   axis blueprint.

The Playwright report attaches a light-mode overview and the dark-mode dependency drawer.

## Not covered here (and why)

- Matrix calculation edge cases, hierarchy cycles, ownership omission, relation-key
  disambiguation, and count/detail parity are pure-model unit-test responsibilities.
- Loading, empty, and error states are page-test responsibilities.
- Larger axis windows are covered by page tests.
