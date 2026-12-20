# Entity versions (the stored states of an entity, their comparison, a field's history and restoring one, 2.70.0 to 2.78.0)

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
6. They follow the Alfa row's **"Historia tego pola: Alfa"** link (2.71.0).
   - *Expected*: the heading **"Historia pola"** takes focus; the table **"Historia pola Alfa"**
     has a row per version; the live line reads **"Alfa: zmieniono w 4 z 5 zapisanych wersji"**
     (the "many" form); the column **"Zmienione tutaj"** marks version 5 and the oldest row says
     **"Najstarsza zapisana wersja"**.
7. They delete version 2 from its row menu (**"Operacje dla wersji 2"**, **"Usuń wersję 2…"**).
   - *Expected*: the dialog **"Usunąć wersję 2?"** says the copy **"zostanie trwale usunięta"** and
     that it **"nie będzie można tego cofnąć"**, and the last item reads **"Hasło lub token trzeba
     zmienić tam, gdzie powstały."**; after **Usuń** the toast **Usunięto wersję** and
     the gap row **"Wersję 2 trwale usunięto"** show.
8. The spec deletes the entity and the blueprint (in a `finally`).

## Scenario: a field's history shows its value in each version

1. The admin creates (API) a blueprint with one string property **Stage** and one entity changed
   three times: version 1 stage alpha, version 2 beta, version 3 only the **title** changes (stage
   stays beta), version 4 gamma.
2. They open `/entities/versions?…&from=3&to=4` and follow the comparison row's **"History of this
   field: Stage"** link.
   - *Expected*: the URL ends in `from=3&to=4&field=properties.stage`; the heading **"Field
     history"** takes focus; the comparison on screen is unchanged.
3. They read the table **"History of the field Stage"**.
   - *Expected*: header plus four rows, newest first. Version 4 is **Current**, shows **gamma** and
     is marked **Changed here**; version 3 shows **beta** and **Not changed here** (visually a
     dash); version 2 is **Changed here**; version 1 shows **alpha** and **Oldest stored version**.
     The live line reads **"Stage: changed in 2 of 4 stored versions"**, and the page has no WCAG
     A/AA violations.
4. They pick **Title** in the **Field** picker.
   - *Expected*: the URL ends in `from=3&to=4&field=title` (the pair is kept); the table **"History
     of the field Title"** has four rows; of the two rows showing **E2E Field Two**, exactly one is
     marked **Changed here** and the other **Not changed here** (the check is case-sensitive, so the
     hidden "Not changed here" is never counted as a change), and no row showing **E2E Field One** is
     marked **Changed here**.
5. They open the address with only `field=properties.stage`, then one with `field=sourceUrl`.
   - *Expected*: the first reproduces the table; the second says **"The address names a field that
     does not exist, so none is chosen."** and shows no field table (and sends no request for one).
6. The spec deletes the entity and the blueprint (in a `finally`).

## Scenario: a History entry opens the comparison of its change

1. The admin creates (API) a blueprint with one string property **Stage** and one entity written
   three times (alpha, beta, gamma), and opens the entity's page.
   - *Expected*: its History section offers **"View changes made in version N"** links for versions
     1, 2 and 3.
2. They follow **"View changes made in version 2"**.
   - *Expected*: the URL is the versions page ending in `to=2`; **"Comparing version 1 with version
     2: 1 field differs"**; the Stage row shows **alpha** and **beta**.
3. The admin deletes version 2 through the API (`DELETE …/versions/2`, `204`) and the entity page
   is reloaded.
   - *Expected*: the links for versions 1 and 3 remain, and there is no link for version 2 (the
     entry stays, only its link goes — the version is no longer stored).
4. The spec deletes the entity and the blueprint (in a `finally`).

## Scenario: an old version is restored as a new one, and one that no longer fits goes to the editor

1. The admin creates (API) a blueprint with one enum property **Stage** and a relation **Depends on**
   to the blueprint itself, a target entity, and the main entity: version 1 (title E2E Restore One,
   stage alpha, depends on the target), then version 2 (title E2E Restore Two, stage beta, no
   relation). They open the Versions page and pick **"Restore version 1…"** in version 1's row menu.
   - *Expected*: the dialog **"Restore version 1?"** says **"3 fields will change:"** and its
     Properties table shows the Stage row with **beta** (now) and **alpha** (after the restore); the
     page has no WCAG A/AA violations; nothing has been written.
2. They press **Restore**.
   - *Expected*: `POST …/versions/1/restore` answers `200`; the toast **"Version 1 restored as version
     3"** shows; the timeline gains a row on top with the origin **Restored version** and
     **Current**; keyboard
     focus rests on the **Timeline** heading; the stored entity has version 1's title, stage and
     relation under its own identifier.
3. Through the API the entity goes back to the second content and the target entity is deleted. They
   reload and ask to restore version 1 again.
   - *Expected*: the dialog says **"Version 1 no longer fits"**, names `relations.depends_on`, and
     offers **Open in the editor** but no **Restore** button.
4. They follow **Open in the editor**, clear **Depends on** and save.
   - *Expected*: the address is `/entities/<id>/edit?restore=1`; the banner **"You are editing the
     values of version 1"** shows; the title field holds **E2E Restore One** although nothing is
     stored yet; the save answers `204`.
5. They open the entity's editor again.
   - *Expected*: its History has an entry starting **"Version 1 restored:"**, and the title is **E2E
     Restore One**.
6. The spec deletes the entity and the blueprint (in a `finally`).

## Not covered here (and why)

- **Restoring after a rename, a concurrent change (the 409 and "Compare again"), nothing to restore,
  a deleted version, a linked entity's note and the Polish strings** — pinned by `EntityRestoreTest`
  (server rules) and the restore cases of `EntityVersions.test.tsx` and `EditEntity.test.tsx`.

- **Values over 2,000 characters (omitted, with a link to that version's comparison), a version the
  server could not project, ids with quotes/dots/braces, the 100-version paging of the pooled
  read and a team stored as a list** — pinned by `EntityVersionFieldHistoryTest`,
  `EntityFieldHistory.test.tsx` and `entityFieldHistory.test.ts` against owned fixtures.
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
