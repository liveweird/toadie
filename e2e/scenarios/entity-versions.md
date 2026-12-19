# Entity versions (the stored states of an entity and their comparison, 2.70.0)

- **Spec**: [tests/entity-versions.spec.ts](../tests/entity-versions.spec.ts)
- **Actors**: the seed administrator (`admin@toadie.local`) — an ordinary reader of versions
  (whoever may read an entity may read its versions) who is also the only role that may delete
  one; for the shared-link journey a second, signed-out browser context that signs in as the same
  account through the guard. The seed administrator's stored language is never changed: the Polish
  journey sets the browser's own `toadie.lang` preference only.
- **Owns** (exclusive server-side state): per scenario, one throwaway blueprint named
  `e2e-evers-…` and its entities (the first scenario's main entity also has a target entity of
  the same blueprint), created through the API and deleted in `finally` (entities first, then the
  blueprint). An entity's versions belong to that entity alone, so nothing a scenario asserts can
  be reached by another run; the stored versions go with the entity.

## Scenario: an entity's versions list each change and compare any two field by field

1. The admin signs in and, via the API, creates a blueprint (an enum "Stage", a markdown "Notes", a
   list of strings "Tags", a string "Label", and a "Depends on" relation to itself), a target
   entity, and a main entity that is then replaced twice: version 2 changes Stage, Notes, Tags and
   the relation, version 3 only adds a trailing space to the Label.
2. They open the entity's page and follow **Versions**.
   - *Expected*: the URL is `/entities/versions?blueprint=…&identifier=…` and the heading reads
     **Versions**.
3. They read the timeline.
   - *Expected*: three rows, newest first — version 3 with the **Current** badge and
     **"1 field changed"**, version 2 with **"4 fields changed"**, version 1 **"Created"**.
4. They read the default comparison (the two newest versions).
   - *Expected*: the live line **"Comparing version 2 with version 3: 1 field differs"**, and the
     Label row is **Changed** with the note **"Differs only in spaces or line endings"** (the two
     values look identical, so the page says so).
5. They follow the timeline link **"Compare version 2 with version 1"**.
   - *Expected*: the URL ends in `to=2`; **"Comparing version 1 with version 2: 4 fields differ"**;
     the Properties table has columns **"Older: version 1"** and **"Newer: version 2"**; the Stage
     row is **Changed** (alpha, beta); the Notes line diff shows **"- second line"** and
     **"+ rewritten line"** in its own named region; the Tags row names the member **removed: b**
     and **added: c**; the Relations table lists **Depends on** as **Added** with the target.
6. They switch on **Show N unchanged fields**.
   - *Expected*: a Basics table appears whose Identifier row is **Unchanged**.
7. They switch the view to **JSON** and back to **Fields**.
   - *Expected*: JSON shows the whole entity as a line comparison (`"stage": "beta"`) and no field
     tables; Fields brings the tables back.
8. From version 1's row menu they pick **"Compare version 1 with the current version (3)"**.
   - *Expected*: the URL ends in `from=1&to=3` and the line reads
     **"Comparing version 1 with version 3: 5 fields differ"**.
   - *Expected*: the page has no WCAG A/AA violations with the comparison open.
9. The spec deletes the entities and the blueprint (in a `finally`).

## Scenario: a shared versions link opens the same comparison and an administrator deletes one stored version

1. The admin creates (API) a blueprint with an enum Stage and one entity whose stage goes
   alpha, beta, gamma over three versions, and opens its Versions page.
   - *Expected*: header plus three rows.
2. They follow **"Compare version 2 with version 1"** and press **Copy link**.
   - *Expected*: **"Comparing version 1 with version 2: 1 field differs"**, a **Link copied**
     toast, and the clipboard holds the absolute address
     `…/entities/versions?blueprint=…&identifier=…&from=1&to=2`.
3. A second, signed-out browser context opens that address, signs in, and lands on it.
   - *Expected*: the URL is the copied address and the same comparison shows (Stage alpha → beta).
4. Back on the admin's page, they open the newest version's row menu.
   - *Expected*: it offers **"Compare version 3 with version 2"** and no **Delete version…** item.
5. They delete version 2 (the one on screen) from its row menu; the dialog **"Delete version 2?"**
   is awaited until fully shown.
   - *Expected*: the dialog says the stored copy is **permanently removed**, that this **cannot be
     undone** and lists what may still hold the value: **every other stored version**, **History**
     (short values, up to 200 characters, list members included) and the advice that **a password
     or token must be changed where it comes from**; the entity has no source link, so the line
     about the copy from the last sync is absent; **Delete** answers `204` on
     `DELETE …/versions/2`; the dialog closes and the toast **Version deleted** shows.
6. They look at the page after the delete.
   - *Expected*: the timeline shows **"Version 2 was permanently deleted"** as a row of its own
     (header, version 3, the gap, version 1); `from`/`to` are gone from the URL; the comparison is
     the default **"Comparing version 1 with version 3: 1 field differs"**; keyboard focus rests on
     the **Timeline** heading.
7. The second context reloads the old address.
   - *Expected*: **"Version 2 is no longer stored."** and the timeline's gap row.
8. The spec closes the second context and deletes the entity and the blueprint (in a `finally`).

## Scenario: the versions page reads in Polish

1. The admin signs in and, via the API, creates a blueprint with five string properties (Alfa …
   Epsilon) and one entity with five versions: 1 created; 2 changes one field; 3 changes two;
   4 changes all five; 5 is a replace-existing import (`POST /entities/import`, `UPDATED`) that
   changes one.
2. They set the browser's `toadie.lang` to `pl` (never the account's stored language) and open the
   entity's Versions page.
   - *Expected*: the heading reads **Wersje**.
3. They read the timeline (**"Zapisane wersje tej encji"**).
   - *Expected*: one row per version with the right plural of "fields changed": **"Zmieniono 1
     pole"**, **"Zmieniono 2 pola"**, **"Zmieniono 5 pól"**; the import row shows the origin
     **"Import lub synchronizacja źródła"** and **Bieżąca**; version 4 shows **Edycja**; version 1
     **Utworzenie**.
4. They read the default comparison.
   - *Expected*: **"Porównanie wersji 4 i 5: różnica w 1 polu"**; the Properties table is named
     **"Właściwości: pola wersji 4 w porównaniu z wersją 5"** with columns **"Starsza: wersja 4"**
     and **"Nowsza: wersja 5"**; the Alfa row is **Zmieniono**; the switch reads
     **"Pokaż 6 pól bez zmian"**.
5. They follow **"Porównaj wersję 4 z wersją 3"** and then **"Porównaj wersję 3 z wersją 2"**.
   - *Expected*: **"Porównanie wersji 3 i 4: różnice w 5 polach"** with the switch
     **"Pokaż 2 pola bez zmian"**, then **"Porównanie wersji 2 i 3: różnice w 2 polach"**.
6. They delete version 2 from its row menu (**"Operacje dla wersji 2"**, **"Usuń wersję 2…"**).
   - *Expected*: the dialog **"Usunąć wersję 2?"** says the copy **"zostanie trwale usunięta"** and
     that it **"nie będzie można tego cofnąć"**, and the last item reads **"Hasło lub token trzeba
     zmienić tam, gdzie powstały."**; after **Usuń** the toast **Usunięto wersję** and
     the gap row **"Wersję 2 trwale usunięto"** show.
7. The spec deletes the entity and the blueprint (in a `finally`).

## Not covered here (and why)

- **The 404 of a version already gone, Cancel, no clipboard, the live region of the one-version
  case, the focus ring and every hostile-key case** — pinned by `EntityVersions.test.tsx` and the
  component tests with stubbed responses; the journeys prove the wiring against the real server.
- **Retention (`ENTITY_VERSIONS_KEPT`), the baseline version, the cascade/bulk/sync origins, the
  409 on the newest version and the 403 for a non-administrator** — server rules, pinned by the
  `EntityVersion*Test` classes against owned fixtures.
- **A non-administrator's view of the page** — the unit tests assert that no delete control
  exists for them; the Polish and shared-link journeys run as the one seeded administrator.
- **The narrow-screen containment of this page** — see the responsive scenario
  [responsive-layout.md](responsive-layout.md).
