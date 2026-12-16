# Guided tutorials

- **Spec**: [tests/tutorials.spec.ts](../tests/tutorials.spec.ts)
- **Actors**: the seed administrator (`admin@toadie.local`)
- **Owns** (exclusive server-side state): nothing — read-only

## Scenario: tutorials explain the app and both product worlds without changing workspace data

1. The admin signs in, narrows the browser to phone width, and opens **Tutorials** from the
   account menu.
   - *Expected*: Help, Search, and the account menu fit in that order at 320 px. The accessible
     **Tutorials** dialog fits the viewport and lists the quick app
     tour plus available guides under **Port**, **Backstage**, and **Administration**. Entity
     matrix and Hierarchy are present. Conformance may be listed when that deployment feature is
     enabled.
2. They start **Quick app tour** at phone width.
   - *Expected*: its first step is an accessible dialog, reports **Step 1 of 5**, and exposes the
     explicit navigation controls.
3. They go forward once and try the highlighted world switch, go back once, then walk to **Done**.
   - *Expected*: the phone sidebar opens, the switch is visible, and the step shows a diagram
     of the two product worlds. The spotlight blocks the switch, progress moves from 1 to 2 and
     back to 1, completion closes the tutorial, and the route stays where the overview began.
4. They reopen the library, replay the quick tour, and use **Exit tutorial** on its first step.
   - *Expected*: replay starts at step 1, the explicit exit closes it cleanly, and the route still
     does not move.
5. They return to desktop width, open the library from the Port world, and choose the Backstage
   **Hierarchy** guide.
   - *Expected*: the app waits through a held cold page download, spotlights the destination's
     **Hierarchy** heading when it loads, then runs the current feature tutorial through **Done**.
6. They open Files, use the question mark, and exit the guide.
   - *Expected*: the guide includes a named diagram of a saved lens and its filtered catalog slice.
7. They open `/entity-matrix` and use the question mark to the left of Search, labelled **How this page works**.
   - *Expected*: the multi-step Entity matrix tutorial starts on demand with its primary action
     focused. Escape closes it and returns focus to the launcher.
8. They immediately replay and finish that page tutorial.
   - *Expected*: it shows a miniature dependency matrix, completes through **Done**, and
     returns focus to the icon in the app header.
9. They open Changelog and use the question mark to the left of Search, then press Escape.
   - *Expected*: the icon opens the library and regains focus when it closes.
10. They open Entity matrix with the browser's saved language set to Polish and walk to the diagram.
   - *Expected*: the launcher, step controls, diagram legend, and accessible figure description read
     in Polish. The walkthroughs send no non-GET API requests other than a possible silent session refresh.

## Not covered here (and why)

- **Every tutorial's prose** — locale parity and the tutorial definition unit tests pin the
  complete bilingual catalogue. This black-box journey samples one feature in each product world.
- **Conformance's fixed visibility** — the navigation and its tutorial are deployment-gated, so
  the journey accepts either zero or one matching entry while still requiring any visible entry
  to live in the Port group.
