# Source locations (2.63.0, remote state 2.64.0, sync and delete 2.65.0)

- **Spec**: [tests/entity-sources.spec.ts](../tests/entity-sources.spec.ts)
- **Actors**: the seed administrator (`admin@toadie.local`) — an ordinary user here (reading the
  locations needs no role)
- **Owns** (exclusive server-side state): one throwaway blueprint named `e2e-esrc-…` and four
  entities of it, created and deleted within the scenario. Every address carries the blueprint's
  unique marker, so the list is narrowed to this scenario's rows through the Address filter and
  the shared database never matters.

## Scenario: source locations group entities by address, open to their entities, export them and disappear with the last entity

1. The admin signs in and, via the API, creates the throwaway blueprint and three entities: two
   share `https://example.test/<marker>/catalog.json`, the third carries the GitHub repository page
   `https://github.com/<marker>-org/catalog`, the fourth a GitHub file pinned to a commit id
   (`https://github.com/<marker>-pin/catalog/blob/<40 hex>/services.json`). Nothing ever requests
   any address, and the server calls no provider (no network in this suite).
2. They open **Source locations** from the Ontology navigation section and type the marker into the
   **Address** filter.
   - *Expected*: three rows (`3 total`). The shared address shows **2** entities, **Never synced**,
     **Not tracked (GitHub and GitLab only)** and an icon link out that opens in a new tab with
     `rel="noreferrer"`. The repository page shows the **GitHub** badge, **Not a file** and the
     hint to use a blob or raw link. The **Last modified in repository** column reads an em dash on
     both. The pinned file reads **Pinned to a commit**: the page asked the server for its remote
     state, and the server answered without any provider call. The browser made exactly ONE
     `remote-state` request — to a path ending in the 64-hex key, never the address — because the
     other two addresses are not repository files. **Check now** is absent from
     both Operations menus: neither answer can change. The page has no WCAG A/AA violations.
3. They open the shared address from its row.
   - *Expected*: the details page (`/ontology/sources/<64 hex>` — the key, never the address) is
     titled **Source location**, lists exactly the two linked entities, and has no WCAG A/AA
     violations.
4. They click **Export JSON**.
   - *Expected*: a file named `toadie-source-<12 hex>.json` downloads and parses as a bare array of
     the two entities' documents.
5. They return to the list and pick **Details** from the repository page's Operations menu.
   - *Expected*: its details page lists the third entity.
6. Through the API the third entity is deleted, and the details page is reloaded.
   - *Expected*: the page reads that the location **no longer exists** with a link back; the list,
     filtered by the marker, shows `2 total` and no repository-page row.
7. Cleanup deletes the remaining entities and the blueprint.

## Scenario: an entity joins a source in use from the editor, and its export and sync then offer the whole source

Owns one throwaway blueprint named `e2e-ejoin-…` and two entities of it. Nothing requests the address (2.91.0).

1. Via the API the admin creates the blueprint, one entity linked to `https://example.test/<marker>/catalog.json` and one without
   a source.
2. On the Entities list they pick **Export JSON** for the linked entity.
   - *Expected*: it is alone at its source, so its one-entity file downloads without a question.
3. They open the other entity in the editor, open **Source URL**, type the marker and pick the suggested address.
   - *Expected*: the field holds the address and the page says one entity already uses this source. No request carries what was
     typed in its URL. No WCAG A/AA violations. The entity saves.
4. They pick **Export JSON** for it.
   - *Expected*: a dialog asks what to export, **All 2 entities of this source** is selected, and confirming downloads one array
     with both entities.
5. They pick **Sync from source** for it.
   - *Expected*: a dialog asks what to sync, **Just this entity** is selected, and it says two entities use the source. They cancel.

## Scenario: syncing a source file asks about an entity changed in both places, keeps the Toadie version, and does not ask again

Owns the RESERVED blueprint `e2e_source_sync_fixture` and the identifiers `e2e-source-sync-…`; a leftover of a crashed run is
removed up front. The file is `e2e/fixtures/entity-source-sync.json`, which the app reads from GitHub at a pinned commit (edit the
fixture, push it, then move the pin). Without outbound network the journey is skipped locally and fails in CI.

1. Via the API the admin creates the blueprint and imports, with the file's address as the source, older versions of two of its
   three entities and one entity the file does not hold; then edits the second entity in Toadie and links a new entity to the file.
2. They open **Sync from source** from the location's Operations menu.
   - *Expected*: the groups **Needs your decision**, **Updates from the file**, **New in the file**, **No longer in the file** and **Not in the file yet**.
     The entity changed in both places has no choice selected, and the dialog says one entity is undecided. Its **Show differences** names the fields changed in Toadie and the fields changed in
     the file since the last sync. No WCAG A/AA violations.
3. They choose **Keep Toadie version** and click **Apply sync**.
   - *Expected*: the result table reads **Kept Toadie version**, **Added** and **Changed**. The kept entity still holds its own
     value, the updated and the added one hold the file's, and the entity that left the file is untouched.
4. They click **Check again**.
   - *Expected*: nothing needs a decision. The kept entity is under **Changed only in Toadie**, and the button reads **Keep them
     and finish**.
5. They open the kept entity.
   - *Expected*: its history says the Toadie version was kept.
6. They choose **Delete** for the location, leave **Unlink only** selected and confirm.
   - *Expected*: five entities read **Unlinked**; all five still exist and none has a source link.
7. Cleanup deletes the entities and the blueprint.

## Not covered here (and why)

- **Anything that needs a provider answer** — the last-modified date, **Changed in repository**,
  **Up to date**, **Cannot tell if it changed**, rate limiting, **Check now** with a real answer,
  and the review recorded after a clean URL import. The suite has no external network and the
  server calls only GitHub and GitLab; these are covered against a local TLS fixture by
  `GitHostClientTest`, `SourceRemoteStatesTest`, `EntitySourceChangeTest` and
  `EntitySourceRemoteTest` (server) and `EntitySources.test.tsx`, `EntitySource.test.tsx`,
  `ImportOntology.test.tsx` (web).

- **Last synced, oldest sync and never-synced counts with real stamps**, the **GitHub/GitLab file
  and non-file classification** and the **non-ASCII key parity** — server-tested
  (`EntitySourceListTest`, `SourceReferenceTest`): a synced stamp needs a successful remote fetch,
  which the suite's no-external-network rule rules out.
- **The over-2,000-entity export refusal** — unit-tested (`EntitySources.test.tsx`,
  `entitySources.test.ts`); seeding 2,001 entities would dwarf the journey.
- **Narrow-screen containment** — covered with the other lists in `responsive-layout.spec.ts`.
