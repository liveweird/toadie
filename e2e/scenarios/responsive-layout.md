# Responsive lists and Port canvases

- **Spec**: [tests/responsive-layout.spec.ts](../tests/responsive-layout.spec.ts)
- **Actors**: seeded administrator, with unchanged account preferences
- **Owns** (exclusive server-side state): one uniquely named `e2e-layout-*` blueprint and
  six entities forming a parent chain; for the versions journey a second `e2e-layout-*`
  blueprint with one entity of two stored versions (deleted with its blueprint in `finally`). The existing composition hierarchy is read-only.
  Delete children before parents and then the blueprint in `finally`. All other screens
  are read-only; query/filter state belongs only to this browser context.

## Scenario: data lists fill the desktop canvas and contain scrolling on narrow screens

1. Sign in and visit Blueprints, Labels, Tags, Types, and Annotations at 1920px width.
   - Expected: each loaded table fills the content canvas after sidebar and padding.
2. Resize each screen to 390px and scroll its first row action (the Edit link, or the Operations menu on Blueprints) into view.
   - Expected: the action remains reachable and the document does not scroll horizontally.
3. Visit Users, Feature flags, both Errors reports, Source locations, and Changelog at 390px.
   - Expected: loaded content remains inside the viewport, including older changelog text.

## Scenario: populated entity lists, deep hierarchy rows and query controls remain usable on mobile

1. Create an owned blueprint with three stored preview properties, a computed parent identifier, a long property
   heading, a single parent relation, and
   six nested entities with long identifiers and titles.
2. At 390px, open that blueprint's Entities list.
   - Expected: all eight headers and populated cells fit within their columns; horizontal
     table scrolling reveals the edit action without making the document overflow.
3. Filter Entity hierarchy to the owned records and select composition.
   - Expected: the deepest entity's action menu can be reached and opened without document
     overflow.
4. Open Query on Entity graph and Entity hierarchy and enter a valid draft.
   - Expected: the editor is wider than 280px, enabled Run sits beneath it, and the page
     remains within the viewport. No query is saved and no graph layout is changed.

## Scenario: the entity versions page keeps its timeline and comparison inside a narrow screen

1. Create an owned blueprint with a plain string and a markdown property, and one entity with a
   60-character suffix in its identifier; give it a second stored version whose label is a single
   150-character token and whose notes are a single 300-character token (through the API).
2. At 390px, open that entity's Versions page.
   - Expected: the heading, the timeline and the comparison summary
     (**"Comparing version 1 with version 2: 2 fields differ"**) show, and the document does not
     scroll horizontally.
3. Scroll the first row's Operations menu into view.
   - Expected: it is in the viewport and the document still does not overflow.
4. Scroll the comparison's Properties table sideways to its end.
   - Expected: the table is wider than the screen and scrolls inside its own container; scrolled to
     its end, the diff region's right edge is on screen, and the document still does not overflow.

## Not covered here (and why)

Import-result variants and every form/modal are not exhaustively exercised by this journey;
their functional scenarios remain separate. The layout assertions target regressions observed
in real-browser auditing and supplement the existing accessibility and query-builder journeys.

## Desktop reference captures

Cropped to the two protected system-blueprint rows at a 1920px viewport:
[before](assets/responsive-layout-before.png) and
[after](assets/responsive-layout-after.png).
