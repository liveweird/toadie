# Entity pages and shareable links (the read-only entity page, 2.44.0)

- **Spec**: [tests/entity-links.spec.ts](../tests/entity-links.spec.ts)
- **Actors**: the seed administrator (`admin@toadie.local`) in two independent browser contexts —
  one that copies the link, one that is signed out and opens it. Entities carry no admin gate, so
  any signed-in user would do
- **Owns** (exclusive server-side state): one throwaway self-related blueprint named
  `e2e-elink-…` (an enum "Stage", a url "Docs", a `depends_on` relation to itself) and two
  entities of it — a main one and a target whose identifier is deliberately hostile — all
  created and deleted by the first scenario. The second scenario owns nothing (it only visits
  addresses that match nothing)
- **Note**: the first use of the clipboard in the suite — the copying context is granted the
  `clipboard-read` and `clipboard-write` permissions

## Scenario: a copied entity link opens the entity's page, through sign-in when needed

1. The admin signs in and, via the API, creates the blueprint, the target entity (identifier
   `<marker>-t/ż'+=:@\x.` — a slash, a backslash, an apostrophe, a plus, a non-ASCII letter and a
   trailing dot) and the main entity (`<marker>-m`, Stage `alpha`, a Docs url, `depends_on` the
   target).
2. They open the Entities list for the blueprint and choose **Copy link** in the main entity's
   row menu.
   - *Expected*: the toast "Link copied" appears, and the clipboard holds this origin plus
     `/entities/<marker>/<marker>-m`.
3. A second, signed-out browser context opens that link.
   - *Expected*: the sign-in form. After signing in the address is the link itself, the level-2
     heading is the main entity's title, **Properties** shows "alpha" and the Docs value as a
     link to its address, and the page has no accessibility violations.
4. They click the relation link to the target.
   - *Expected*: the heading is the target's title; the address is the query form
     `/entities/view?blueprint=<marker>&identifier=<target identifier>` (the identity holds a
     slash, which a path cannot carry); the page's **Copy link** puts exactly the browser's
     current address on the clipboard.
5. They sign out, open the copied target link and sign in again.
   - *Expected*: the address comes back byte for byte and the heading is the target's title —
     the hostile identity survives the round trip.
6. They open the main link again and click **Edit**.
   - *Expected*: the address is `/entities/<id>/edit` and the heading is "Edit entity".
7. They open `/entities/<id>/edit` directly.
   - *Expected*: the editor opens ("Edit entity") — the editor's address, Hammurabi's deep link,
     is unchanged.
8. The spec deletes both entities, then the blueprint (in a `finally`).

## Scenario: an entity link that matches nothing says so

1. The admin signs in and opens `/entities/<blueprint>/<identifier>` for an identity nothing
   answers to.
   - *Expected*: the sentence `No entity "<identifier>" in blueprint "<blueprint>".` and a
     **Back to entities** link; not the "Page not found" page.
2. They open `/entities/view` with no parameters.
   - *Expected*: they land on the Entities list (`/entities`, heading "Entities").

## Not covered here (and why)

- **Every address the link builder can produce** (the blueprint names `.`, `..`, `new`, `view`,
  `bulk-change`, an identifier `edit` in any case, a backslash, a trailing dot) and the exact
  encoding — pinned by `entityLinks.test.ts` and the round-trip `App.test.tsx` cases against the
  real router; the browser journey here carries the one hostile identity end to end.
- **Link safety, findings, computed values, Rules and History on the page** — pinned by
  `ViewEntity.test.tsx`, `EntityPropertyValue.test.tsx` and `entityView.test.ts` (including that a
  `javascript:` value is never an anchor). The server's exact, case-insensitive `identifier`
  filter is pinned by `EntityTest`.
- **The Entity graph and Entity hierarchy menus** — their Open / Copy link items are pinned by
  `EntityGraph.test.tsx` and `EntityHierarchy.test.tsx`; the shared items by
  `EntityLinkMenuItems.test.tsx`.
