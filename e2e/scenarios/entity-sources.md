# Source locations (2.63.0)

- **Spec**: [tests/entity-sources.spec.ts](../tests/entity-sources.spec.ts)
- **Actors**: the seed administrator (`admin@toadie.local`) — an ordinary user here (reading the
  locations needs no role)
- **Owns** (exclusive server-side state): one throwaway blueprint named `e2e-esrc-…` and three
  entities of it, created and deleted within the scenario. Every address carries the blueprint's
  unique marker, so the list is narrowed to this scenario's rows through the Address filter and
  the shared database never matters.

## Scenario: source locations group entities by address, open to their entities, export them and disappear with the last entity

1. The admin signs in and, via the API, creates the throwaway blueprint and three entities: two
   share `https://example.test/<marker>/catalog.json`, the third carries the GitHub repository page
   `https://github.com/<marker>-org/catalog`. Nothing ever requests either address.
2. They open **Source locations** from the Ontology navigation section and type the marker into the
   **Address** filter.
   - *Expected*: two rows (`2 total`). The shared address shows **2** entities, **Never synced**,
     **Not tracked (GitHub and GitLab only)** and an icon link out that opens in a new tab with
     `rel="noreferrer"`. The repository page shows the **GitHub** badge, **Not a file** and the
     hint to use a blob or raw link. The page has no WCAG A/AA violations.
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
     filtered by the marker, shows `1 total` and no repository-page row.
7. Cleanup deletes the remaining entities and the blueprint.

## Not covered here (and why)

- **Last synced, oldest sync and never-synced counts with real stamps**, the **GitHub/GitLab file
  and non-file classification** and the **non-ASCII key parity** — server-tested
  (`EntitySourceListTest`, `SourceReferenceTest`): a synced stamp needs a successful remote fetch,
  which the suite's no-external-network rule rules out.
- **The over-2,000-entity export refusal** — unit-tested (`EntitySources.test.tsx`,
  `entitySources.test.ts`); seeding 2,001 entities would dwarf the journey.
- **Narrow-screen containment** — covered with the other lists in `responsive-layout.spec.ts`.
