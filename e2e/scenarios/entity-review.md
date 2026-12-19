# Entity review (the review marker, filter, mark action and policy, 2.72.0; bulk mark 2.73.0; canvases 2.74.0)

- **Spec**: [tests/entity-review.spec.ts](../tests/entity-review.spec.ts)
- **Actors**: the seed administrator (`admin@toadie.local`) — an ordinary user for entities (no
  admin gate on them) and the one role that may change the review policy
- **Owns** (exclusive server-side state): uniquely named `e2e-erev-…` blueprints with their
  entities, each created and deleted by the one scenario that uses it, and **the global review
  policy** (`/api/v1/entity-review-policy`) — this spec is its only in-run writer; the policy
  scenario changes the overdue period by one day and restores both original values in a `finally`,
  so no other spec's statuses move. A review stamp and its history events belong to the entity
  that carries them, so nothing one run asserts can be reached by another.

## Scenario: an administrator changes the review policy and a reload reads it back

1. The admin signs in and, via the API, reads the current policy.
2. They open `/review-policy`.
   - *Expected*: the **Review policy** heading, the two day fields holding the stored values,
     Save disabled while nothing changed, and no accessibility violations.
3. They enter an overdue period that is not longer than the due one and press Save.
   - *Expected*: "Must be longer than the due period" appears and no request is sent.
4. They enter a valid overdue period (one day more) and save.
   - *Expected*: `PUT /entity-review-policy` answers `204`, the toast "Review policy saved" shows.
5. They reload the page.
   - *Expected*: both fields show the saved values.
6. A `finally` puts the original two values back through the API.

## Scenario: marking an entity as reviewed records who did it in its history and changes nothing else

1. The admin creates a throwaway blueprint and one entity through the API.
   - *Expected*: the entity already counts as reviewed (its creation restarted the timer).
2. They open the entity's page, press **Mark as reviewed** and confirm in the dialog.
   - *Expected*: `POST /entities/{id}/review` answers `204` and the toast "Marked as reviewed" shows.
3. They read the stored entity through the API.
   - *Expected*: `updatedAt` is unchanged (a mark writes no content), the reviewer is the admin,
     and the page's Last reviewed line ends with "by <that name>".
4. They open the editor.
   - *Expected*: the History section holds **"Marked as reviewed."** with the admin's name, and the
     events API lists exactly one `REVIEWED` event by the same person.
5. They type into the Title field.
   - *Expected*: the editor's **Mark as reviewed** button is disabled while the form has unsaved input.

## Scenario: a mark on an entity that changed since it was opened asks for a reload instead of marking it

1. The admin opens an entity's page.
2. Through the API, the entity is replaced with a new title.
3. They press **Mark as reviewed** and confirm.
   - *Expected*: the server answers `409`; the dialog says the entity changed since it was opened,
     offers **Reload** and no longer offers the confirm button — nothing was marked.
4. They press **Reload**.
   - *Expected*: the page shows the new title; marking it now answers `204`.

## Scenario: the Entities list shows the review marker by shape, filters by review status and sorts by last review

1. At a 1440 px viewport the admin seeds a blueprint with three entities through the API and stubs
   the review-status overlay (`GET /entities/review-status`) to name one as due and one as overdue.
2. They open `/entities?blueprint=<blueprint>`.
   - *Expected*: the due row wears an image named "Review due", the overdue row one named "Review
     overdue", the third nothing; the two icons differ in shape, not only in colour.
   - *Expected*: every row carries "Reviewed …" as the dimmed second line of its Updated cell, and
     the page has no horizontal scroll.
3. They open Filters and choose **Review status → Overdue**.
   - *Expected*: the URL gains `reviewStatus=overdue`; the real server, which has all three entities
     current, lists none of them. Choosing **Current** lists them again.
4. They press **Reviewed** in the Updated header.
   - *Expected*: the list request sorts by `lastReviewedAt` and the control reads as pressed.
5. They open the row menu and pick **Mark … as reviewed**, then Cancel the dialog; they open the
   due entity's page.
   - *Expected*: the dialog opens and closes without a request; the page wears the "Review due"
     marker too.

## Scenario: bulk-marking a selection as reviewed records each entity in its history and skips the one that is gone

1. The admin seeds a blueprint with three entities through the API and, on the Entities list for
   it, picks **Review status → Overdue** in the Filters.
   - *Expected*: the **Bulk change** link's address carries both `blueprint=` and
     `reviewStatus=overdue`.
2. They follow the link.
   - *Expected*: a banner "Showing only entities with review status: Overdue" with a **Show all**
     button; the real server holds every fresh entity as current, so the tree says nothing matches.
3. They press **Show all**.
   - *Expected*: the banner goes, `reviewStatus` leaves the URL and "Entities shown: 3" appears.
4. They select all three; one of them is then deleted through the API; they press **Mark as
   reviewed** and read the dialog.
   - *Expected*: ONE dialog that says "Mark 3 entities as reviewed?" with a "Mark 3 as reviewed" button.
5. They confirm.
   - *Expected*: `POST /entities/bulk-review` answers `200` with the two live entities `REVIEWED`
     and the deleted one `STALE`, in request order; the dialog reads "Reviewed: 2, not reviewed:
     1." and the deleted entity's row says **Skipped**.
6. They read the two marked entities through the API and open one in the editor.
   - *Expected*: each keeps its `updatedAt`, names the admin as reviewer, and has exactly ONE
     `REVIEWED` event by the admin whose params are `origin: bulk` and the response's `bulkId`;
     the editor's History shows "Marked as reviewed in a bulk action."

## Scenario: the Entity graph and the Entity hierarchy wear the review marker beside the name and filter by review status

1. The admin seeds a blueprint with three entities through the API and stubs the review-status
   overlay (`GET /entities/review-status`) to name one as due and one as overdue.
2. They open `/entity-graph` and narrow it to the run with the Search filter.
   - *Expected*: the due node wears an image named "Review due", the overdue node one named "Review
     overdue", the third node nothing; each node still shows its title and identifier.
3. They open `/entity-hierarchy` and narrow it the same way.
   - *Expected*: the due and overdue rows wear the same two markers beside the title, the current
     row nothing, and the row's operations button keeps its name.
4. In the hierarchy's Filters they set **Review status** to **Overdue**, then to **Current** (the
   real server answers: three entities created a moment ago are all current).
   - *Expected*: Overdue hides all three and the **Bulk change** link carries the choice; Current
     brings them back.
5. They go back to the Entity graph, set **Overdue** there, then **Current**.
   - *Expected*: the graph remembers its own filters, the nodes disappear and come back.

## Not covered here (and why)

- **Thresholds against dates** (the due and overdue boundaries, the overlay, the filter statuses,
  what counts as a review) — pinned by the server suites (`EntityReviewTest`,
  `EntityReviewPolicyTest`, `EntityReviewResetTest`); the browser stubs the overlay precisely so no
  test depends on the clock.
- **A non-admin reading the policy read-only, the 403/400 save errors, Polish wording and every
  rendering branch** — pinned by `ReviewPolicy.test.tsx`, `Entities.review.test.tsx`,
  `ViewEntity.test.tsx` and `EditEntity.test.tsx`.
- **The bulk dialog's failure branches** (a refused request, a result of unknown outcome, the
  singular wording, the polished Polish text) and **a bulk mark of entities that are really due or
  overdue** — pinned by `EntityBulkReviewModal.test.tsx` and `EntityBulkChange.test.tsx`; the
  server's per-row rules (a moved stamp is skipped, a failing row never stops its neighbours,
  the events and audit lines) by `EntityBulkReviewTest` and `EntityAtomicHistoryTest`.
- **The marker on the matrix headers, the Errors rows, the source-location members, the rule's
  records and the Versions header** — pinned by their page tests (`EntityMatrix.test.tsx`,
  `EntityErrors.test.tsx`, `EntitySource.test.tsx`, `ConformanceRule.test.tsx`,
  `EntityVersions.test.tsx`); the browser journey covers the two canvases, where the marker
  is part of a React Flow node and of a virtualised tree row.
- **The review filter on the Errors page** — pinned by `EntityErrors.test.tsx` and the server's
  `EntityReviewGraphFilterTest`.
