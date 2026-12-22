// The changelog is a build-time artifact: entries are authored here (newest first) and bundled
// into the SPA, so it can only change with a deploy — never at runtime. The newest entry's
// version must equal APP_VERSION in ./version.ts (the shell's eager import — this file stays
// out of the main bundle): a release adds the entry AND bumps that literal; entries.test.ts
// pins the pair. Bodies are markdown, one per language (content, not chrome — hence not in
// locales/); keep the phrases tests assert on in plain text runs, and follow the Polish style
// conventions (inclusive slash forms, active voice).
interface ChangelogEntry {
  version: string;
  /** Release date, YYYY-MM-DD. Keep the array strictly descending by date. */
  date: string;
  /** Markdown body, English. */
  en: string;
  /** Markdown body, Polish. */
  pl: string;
}

export const CHANGELOG: readonly ChangelogEntry[] = [
  {
    version: "2.91.1",
    date: "2026-12-22",
    en: `**Screen readers now announce the × button of every dialog as Close.** In most dialogs, in the green confirmation messages and in two alerts, that button had no name, so a screen reader said only "button". Nothing changes on screen.`,
    pl: `**Czytniki ekranu odczytują teraz przycisk × w każdym oknie dialogowym jako Zamknij.** W większości okien, w zielonych komunikatach potwierdzających i w dwóch alertach ten przycisk nie miał nazwy, więc czytnik mówił tylko „przycisk”. Na ekranie nic się nie zmienia.`,
  },
  {
    version: "2.91.0",
    date: "2026-12-22",
    en: `**Exporting or syncing one entity now asks whether you mean just that entity or everything in its source file.** Importing a file links all its entities to the same Source URL, but **Export JSON** on one of them gave you a file with only that one, and committing it over the original would have dropped the others. When other entities share the source, the export now offers all of them, preselected. **Sync from source** asks the same question; choosing all entities opens the whole-file sync, where you review each change before it is applied. In the entity editor, **Source URL** suggests addresses already in use, so a new entity can join an existing file. A whole-file sync lists such an entity as **Not in the file yet** instead of **No longer in the file**: export all entities of the source and commit the file to add it.`,
    pl: `**Eksport i synchronizacja jednej encji pytają teraz, czy chodzi tylko o nią, czy o wszystko z jej pliku źródłowego.** Import pliku wiąże wszystkie jego encje z tym samym adresem URL źródła, ale **Eksportuj JSON** przy jednej z nich dawał plik tylko z tą jedną, a zapisanie go w repozytorium zamiast oryginału usunęłoby z niego pozostałe. Gdy źródła używają też inne encje, eksport proponuje teraz wszystkie i to one są domyślnie wybrane. **Synchronizuj ze źródłem** zadaje to samo pytanie; wybór wszystkich encji otwiera synchronizację całego pliku, w której przeglądasz każdą zmianę, zanim ją zastosujesz. W edytorze encji **Adres URL źródła** podpowiada adresy, które są już w użyciu, więc nowa encja może dołączyć do istniejącego pliku. Synchronizacja całego pliku pokazuje taką encję jako **Jeszcze nie ma ich w pliku**, a nie **Nie ma ich już w pliku**: wyeksportuj wszystkie encje źródła i zapisz plik w repozytorium, żeby ją dodać.`,
  },
  {
    version: "2.90.0",
    date: "2026-12-21",
    en: `**Runner keys and rule pushes are held to tighter rules.** A runner key bound to its checks now gets the same answer for every rule that does not use the check it reports, whether or not that rule or entity exists, so a leaked key can no longer find out about rules that other checks serve. **With such a key, a pipeline step that reports a check its rule does not use now fails**; before, it could pass when the entity was out of scope or the rule was not active. Toadie also refuses an active rule whose scope query contains hidden characters that change the direction of text, because such a query can read differently from what it selects. The scope preview shows where the character is.`,
    pl: `**Klucze runnerów i przekazywane reguły podlegają ostrzejszym zasadom.** Klucz runnera powiązany ze swoimi sprawdzeniami dostaje teraz tę samą odpowiedź dla każdej reguły, która nie używa zgłaszanego sprawdzenia, niezależnie od tego, czy ta reguła lub encja istnieje, więc wykradziony klucz nie ujawni już niczego o regułach obsługiwanych przez inne sprawdzenia. **Krok pipeline'u z takim kluczem, który zgłasza sprawdzenie nieużywane przez regułę, teraz kończy się błędem**; wcześniej mógł przejść, gdy encja była poza zakresem albo reguła nie była aktywna. Toadie odrzuca też aktywną regułę, której zapytanie o zakres zawiera ukryte znaki zmieniające kierunek tekstu, bo takie zapytanie może wyglądać inaczej, niż działa. Podgląd zakresu pokazuje miejsce takiego znaku.`,
  },
  {
    version: "2.89.0",
    date: "2026-12-21",
    en: `**An administrator's revision reset can now lift just one floor, and a waiting reset can be cancelled.** On a rule's Conformance page, **Reset revision** asks which floor to lift: the rule's revision, the waiver set's revision, or both (as before). Lifting only the rule's floor keeps the waiver set's, so a late waiver push from Hammurabi can no longer bring back a revoked waiver. While a rule reset waits for its next push, **Cancel reset** puts the rule's floor back. A waiver set's floor that was lifted cannot be put back; the next waiver push sets it again.`,
    pl: `**Reset rewizji może teraz zdjąć tylko jeden próg, a oczekujący reset możesz anulować.** Na stronie zgodności reguły **Zresetuj rewizję** pyta, który próg zdjąć: rewizję reguły, rewizję zestawu zwolnień albo oba (jak dotąd). Gdy zdejmujesz tylko próg reguły, próg zestawu zwolnień zostaje, więc spóźnione przekazanie zwolnień z Hammurabi nie przywróci już cofniętego zwolnienia. Dopóki reset reguły czeka na następne przekazanie, **Anuluj reset** przywraca próg reguły. Zdjętego progu zestawu zwolnień nie przywrócisz; ustawi go ponownie następne przekazanie zwolnień.`,
  },
  {
    version: "2.88.0",
    date: "2026-12-21",
    en: `**History and conformance results stop growing without limit.** An entity's History and a Backstage file's history now keep their newest 200 entries, and a conformance record keeps its newest 50 results per source (manual and automated counted separately). The oldest go as new ones arrive. What a record's status depends on always stays — the newest result of every kind — so statuses, due dates and \`$rules\` queries answer exactly as before. An entity's creation entry and any entry a kept version points to also stay. Both limits are settings: \`HISTORY_ENTRIES_KEPT\` and \`CONFORMANCE_RESULTS_KEPT\`.`,
    pl: `**Historia i wyniki zgodności przestają rosnąć bez końca.** Historia encji i historia pliku Backstage zachowują teraz 200 najnowszych wpisów, a rekord zgodności — 50 najnowszych wyników na źródło (ręczne i automatyczne liczone osobno). Najstarsze znikają, gdy przybywają nowe. Zawsze zostaje to, od czego zależy status rekordu — najnowszy wynik każdego rodzaju — więc statusy, terminy i zapytania \`$rules\` odpowiadają dokładnie tak jak wcześniej. Zostaje też wpis o utworzeniu encji i każdy wpis, na który wskazuje zachowana wersja. Oba limity są ustawieniami: \`HISTORY_ENTRIES_KEPT\` i \`CONFORMANCE_RESULTS_KEPT\`.`,
  },
  {
    version: "2.87.0",
    date: "2026-12-21",
    en: `**Entity queries over \`$rules\` and \`$violations\` reach twice as far, and a query naming its rules is no longer refused.** A query that reads which ADR rules an entity is in scope of (\`s.$rules\`) or violates (\`s.$violations\`) used to be refused once the workspace held 100,000 conformance records, and a \`$violations\` query was in practice refused well before that. Now the limit is 200,000, the records are read one by one instead of all at once, and a query that names its rules (\`WHERE 'ADR-0042' IN s.$violations\`) reads only those rules' records, so it answers in a fraction of a second however many records the workspace holds. Measured with 10,000 entities and 200,000 records: a query over every rule takes under 2 seconds, and four at once still answer.`,
    pl: `**Zapytania o encje korzystające z \`$rules\` i \`$violations\` sięgają dwa razy dalej, a zapytanie, które wymienia swoje reguły, nie jest już odrzucane.** Zapytanie, które odczytuje, którym regułom ADR podlega encja (\`s.$rules\`) albo które z nich narusza (\`s.$violations\`), było odrzucane, gdy obszar roboczy miał 100 000 rekordów zgodności, a zapytanie o \`$violations\` w praktyce dużo wcześniej. Teraz limit wynosi 200 000, rekordy są czytane jeden po drugim, a nie wszystkie naraz, a zapytanie, które wymienia swoje reguły (\`WHERE 'ADR-0042' IN s.$violations\`), czyta tylko rekordy tych reguł, więc odpowiada w ułamku sekundy bez względu na to, ile rekordów ma obszar roboczy. Zmierzone przy 10 000 encji i 200 000 rekordów: zapytanie o wszystkie reguły trwa poniżej 2 sekund, a cztery naraz nadal dostają odpowiedź.`,
  },
  {
    version: "2.86.0",
    date: "2026-12-21",
    en: `**"Show everything" on a large Entity graph now shows the hierarchy frames.** Above 300 entities, Show everything used to drop the frames that outline each branch of the hierarchy (a domain around its systems, a system around its services). Now they are drawn there too, nested and never overlapping, because the layout leaves room for each frame around its branch. With 10,000 entities and the Composition hierarchy that is about 2,800 frames, and the canvas grows by about a fifth each way. Only the frames in view are drawn, so the graph opens as fast as before, but zooming such a graph is slower (four zoom-in steps take about 18 seconds instead of 14), and switching a frame level on or off takes several seconds. Smaller graphs are unchanged.`,
    pl: `**„Pokaż wszystko" na dużym grafie encji pokazuje teraz ramki hierarchii.** Powyżej 300 encji opcja Pokaż wszystko pomijała ramki, które obrysowują każdą gałąź hierarchii (domenę wokół jej systemów, system wokół jego serwisów). Teraz są rysowane także tam, zagnieżdżone i nigdy na siebie nie nachodzą, bo układ zostawia miejsce na ramkę wokół każdej gałęzi. Przy 10 000 encji i hierarchii Composition to około 2800 ramek, a płótno rośnie o mniej więcej jedną piątą w każdą stronę. Rysowane są tylko ramki w widoku, więc graf otwiera się tak samo szybko jak wcześniej, ale przybliżanie takiego grafu jest wolniejsze (cztery kroki przybliżenia trwają około 18 sekund zamiast 14), a włączenie lub wyłączenie poziomu ramek trwa kilka sekund. Mniejsze grafy się nie zmieniają.`,
  },
  {
    version: "2.85.0",
    date: "2026-12-21",
    en: `**Bulk change now works on any number of entities.** Until now a bulk change was limited to 200 selected entities and the button stayed off above that. Now you can select as many as you like. The preview and the change go out in requests of 200 entities, one after another, and the dialog shows how far it is ("Applying: 400 of 1,000 entities") with a **Stop** button that takes effect once the request in flight has finished. Entities that cannot be changed (invalid, edited meanwhile) are reported and never stop the run. If a request itself fails, the run stops there: the entities done keep their results, the ones in the failed request show "Result unknown" because some may already have been changed, and the rest show "Not sent". All of those stay selected so you can preview again and retry. Each request is recorded as its own change, so a large run shows up in the history under several change identifiers, and it is not atomic across requests. **Mark as reviewed** still takes at most 200 entities at a time.`,
    pl: `**Zmiana zbiorcza działa teraz na dowolnej liczbie encji.** Dotąd zmiana zbiorcza obejmowała najwyżej 200 zaznaczonych encji, a powyżej tej liczby przycisk pozostawał wyłączony. Teraz możesz zaznaczyć tyle encji, ile chcesz. Podgląd i zmiana są wysyłane w żądaniach po 200 encji, jedno po drugim, a okno pokazuje postęp („Stosowanie: 400 z 1000 encji") i przycisk **Zatrzymaj**, który działa po zakończeniu żądania w toku. Encje, których nie da się zmienić (niepoprawne, zmienione w międzyczasie), są raportowane i nigdy nie zatrzymują przebiegu. Jeśli samo żądanie się nie powiedzie, przebieg zatrzymuje się w tym miejscu: encje już zmienione zachowują swoje wyniki, te z nieudanego żądania mają status „Wynik nieznany”, bo część z nich mogła już zostać zmieniona, a pozostałe — „Nie wysłano”. Wszystkie te encje pozostają zaznaczone, więc możesz wykonać podgląd ponownie i spróbować jeszcze raz. Każde żądanie jest zapisywane jako osobna zmiana, więc duży przebieg widać w historii pod kilkoma identyfikatorami zmiany, a całość nie jest atomowa między żądaniami. Opcja **Oznacz jako przejrzane** nadal obejmuje najwyżej 200 encji naraz.`,
  },
  {
    version: "2.84.0",
    date: "2026-12-21",
    en: `**"Show everything" on a large graph is no longer one thin column.** Above 300 entities, Show everything used to draw one very tall, thin column: with 10,000 entities it was about 740,000 pixels tall and only 1,400 wide, so even fully zoomed out you saw a sliver. Now each parent sits to the right of its children, which are packed in rows beside it. Entities that belong to no tree form one grid per blueprint (per kind on the Graph page). The whole canvas comes out roughly square, about 35,000 pixels each way for the same 10,000 entities, so zoomed out you see about a third of it at once. Moving around it is much faster, while the first drawing takes about 2 seconds longer, because far more of the graph is in view. Every entity and every line is still drawn, and smaller graphs look the same as before.`,
    pl: `**„Pokaż wszystko" na dużym grafie to już nie jedna wąska kolumna.** Powyżej 300 encji opcja Pokaż wszystko rysowała jedną bardzo wysoką i wąską kolumnę: przy 10 000 encji miała około 740 000 pikseli wysokości i tylko 1400 szerokości, więc nawet po pełnym oddaleniu widać było wąski pasek. Teraz każdy rodzic stoi na prawo od swoich dzieci, ułożonych obok niego w rzędach. Encje spoza drzew tworzą osobną siatkę dla każdego blueprintu (na stronie Graf — dla każdego rodzaju). Całe płótno wychodzi mniej więcej kwadratowe, około 35 000 pikseli w każdą stronę dla tych samych 10 000 encji, więc po oddaleniu widać naraz około jednej trzeciej. Poruszanie się po nim jest dużo szybsze, a pierwsze rysowanie trwa około 2 sekundy dłużej, bo w widoku jest dużo większa część grafu. Każda encja i każda linia nadal są rysowane, a mniejsze grafy wyglądają tak samo jak wcześniej.`,
  },
  {
    version: "2.83.0",
    date: "2026-12-20",
    en: `**Integrations get the Errors report much faster on large workspaces.** The Errors report through GraphQL and the MCP tool \`ontology_errors\` used to read the whole workspace again for every request, so an agent paging through the report waited about 1.5 seconds per page with 10,000 entities. They now use the same copy of the workspace as the Errors page, and answer in about 0.05 seconds. The report and its limits stay the same.`,
    pl: `**Integracje dostają Raport błędów dużo szybciej w dużych przestrzeniach roboczych.** Raport błędów przez GraphQL i narzędzie MCP \`ontology_errors\` dotąd przy każdym zapytaniu wczytywały całą przestrzeń roboczą od nowa, więc agent przeglądający raport czekał około 1,5 sekundy na każdą stronę przy 10 000 encji. Teraz korzystają z tej samej kopii przestrzeni roboczej co strona Błędy i odpowiadają w około 0,05 sekundy. Raport i jego limity się nie zmieniają.`,
  },
  {
    version: "2.82.0",
    date: "2026-12-20",
    en: `**Pages that show counts open much faster on large workspaces.** A system, for example, shows how many services it has. To count them, Toadie used to load every service in the workspace. Now it loads only the ones that point at that system. The same goes for products, domains, teams, datasets and APIs, for lists of them, and for your own blueprints with such counts. With 10,000 entities and 20 people at once, the server answers an API in about 0.05 seconds instead of 1.3. Creating such an entity is faster too. The counts themselves stay the same.`,
    pl: `**Strony z licznikami otwierają się dużo szybciej w dużych przestrzeniach roboczych.** Na przykład system pokazuje, ile ma serwisów. Dotąd, żeby je policzyć, Toadie wczytywał wszystkie serwisy z przestrzeni roboczej. Teraz wczytuje tylko te, które wskazują na ten system. Dotyczy to także produktów, domen, zespołów, zbiorów danych i API, ich list oraz własnych blueprintów z takimi licznikami. Przy 10 000 encji i 20 osobach naraz serwer zwraca API w około 0,05 sekundy zamiast 1,3. Tworzenie takich encji też jest szybsze. Same liczby się nie zmieniają.`,
  },
  {
    version: "2.81.0",
    date: "2026-12-20",
    en: `**Queries that check a property now work on large workspaces.** With thousands of entities that hold long texts, a query such as the sample "Banking-outsourcing scope" was refused because the workspace was too large, even when it read a single yes/no property. Toadie now keeps only the properties a query names while it runs, so such queries answer. The same goes for queries on the fill tier, saved checks on the Port Errors report, conformance scopes and the export to Backstage. A query that would keep too much text is still refused, and answers to other queries stay the same.`,
    pl: `**Zapytania, które sprawdzają właściwość, działają teraz w dużych przestrzeniach roboczych.** Przy tysiącach encji z długimi tekstami zapytanie takie jak przykładowe „Banking-outsourcing scope” było odrzucane z powodu zbyt dużej przestrzeni roboczej, nawet gdy czytało jedną właściwość typu tak/nie. Teraz Toadie na czas zapytania zachowuje tylko te właściwości, które zapytanie wymienia, więc takie zapytania zwracają wynik. Dotyczy to także zapytań o poziom wypełnienia, sprawdzeń w Raporcie błędów w świecie Port, zakresów zgodności i eksportu do Backstage. Zapytanie, które zachowałoby zbyt dużo tekstu, nadal jest odrzucane, a wyniki pozostałych zapytań się nie zmieniają.`,
  },
  {
    version: "2.80.0",
    date: "2026-12-20",
    en: `**The Entity graph and the Port Errors report open faster after a change.** Until now, the first person to open them after any entity was saved waited while Toadie loaded the whole workspace again. Now it loads only the entities that changed. With 10,000 entities, the server answers the first graph more than three times faster and the first Errors report about eight times faster. What they show stays the same and is always up to date.`,
    pl: `**Graf encji i Raport błędów w świecie Port otwierają się szybciej po zmianie.** Dotąd pierwsza osoba, która otworzyła je po zapisaniu dowolnej encji, czekała, aż Toadie wczyta od nowa całą przestrzeń roboczą. Teraz Toadie wczytuje tylko zmienione encje. Przy 10 000 encji serwer odpowiada na pierwszy graf ponad trzy razy szybciej, a na pierwszy Raport błędów około ośmiu razy szybciej. Ich treść się nie zmienia i jest zawsze aktualna.`,
  },
  {
    version: "2.79.0",
    date: "2026-12-20",
    en: `**An administrator can remove values from an entity's History.** If someone pastes a password or other private text into an entity, first correct the entity, then pick "Remove recorded values…" on the History entry. The entry stays, with its date, author and the names of the changed fields, but its values are gone for good and the entry says so.

- A pasted value is usually in two entries: the one that added it and the one that removed it. Toadie tells you how many other entries of the entity record the same fields, and one tick box clears them too.
- Integrations that read History see the cleaned entry as well.
- Old versions are separate: delete those on the Versions page. A leaked password must still be changed where it comes from.`,
    pl: `**Administrator może usunąć wartości z Historii encji.** Gdy ktoś wklei do encji hasło albo inny prywatny tekst, najpierw popraw encję, a potem wybierz przy wpisie w Historii „Usuń zapisane wartości…”. Wpis zostaje, razem z datą, autorem/autorką i nazwami zmienionych pól, ale jego wartości znikają na stałe, a wpis o tym mówi.

- Wklejona wartość jest zwykle w dwóch wpisach: w tym, który ją dodał, i w tym, który ją usunął. Toadie podaje, ile innych wpisów tej encji zapisuje te same pola, a jedno pole wyboru czyści także je.
- Integracje, które czytają Historię, też widzą oczyszczony wpis.
- Stare wersje to osobna sprawa: usuń je na stronie Wersje. Hasło, które wyciekło, i tak trzeba zmienić tam, gdzie powstało.`,
  },
  {
    version: "2.78.0",
    date: "2026-12-20",
    en: `**You can restore an old version of an entity.** On an entity's Versions page, pick "Restore version…" in a version's menu or above the comparison. Toadie first shows what would change. The restored content is saved as a new version on top and the current state stays in the list, so you can undo it the same way.

- The entity keeps its current identifier and its link to the source.
- If the old version no longer fits, for example because it points at an entity that is gone, nothing changes. Toadie lists the problems and can open the old values in the editor, where you fix them and save.
- Restoring counts as a review, and the entity's History says which version came back.`,
    pl: `**Możesz przywrócić starą wersję encji.** Na stronie Wersje wybierz „Przywróć wersję…” w menu danej wersji albo nad porównaniem. Toadie najpierw pokazuje, co się zmieni. Przywrócona treść zapisuje się jako nowa wersja na górze listy, a obecny stan na niej zostaje, więc możesz to cofnąć w ten sam sposób.

- Encja zachowuje obecny identyfikator i powiązanie ze źródłem.
- Jeśli stara wersja już nie pasuje, na przykład wskazuje encję, której nie ma, nic się nie zmienia. Toadie wypisuje problemy i może otworzyć stare wartości w edytorze, gdzie je poprawisz i zapiszesz.
- Przywrócenie liczy się jako przegląd, a Historia encji mówi, która wersja wróciła.`,
  },
  {
    version: "2.77.0",
    date: "2026-12-20",
    en: `**The Errors report in the Port world is faster.** Toadie now checks each entity once after a change and remembers the result, instead of checking every entity again each time somebody opens the report. The difference is largest when several people open it at once. The Entity graph filtered by blueprint, search or team is faster for the same reason. What the report shows stays the same.`,
    pl: `**Raport błędów w świecie Port działa szybciej.** Toadie sprawdza teraz każdą encję raz po zmianie i zapamiętuje wynik, zamiast sprawdzać wszystkie encje od nowa przy każdym otwarciu raportu. Różnica jest największa, gdy kilka osób otwiera go jednocześnie. Z tego samego powodu szybciej działa też graf encji filtrowany po blueprincie, wyszukiwaniu lub zespole. Treść raportu się nie zmienia.`,
  },
  {
    version: "2.76.1",
    date: "2026-12-20",
    en: `**Small safeguards.** If someone edits a blueprint while an import is still finishing it, the edit now stays and the import reports that row as an error, instead of overwriting the edit. One person can open at most 120 graphs, Errors reports and exports a minute, so nobody can slow Toadie down for the others; ordinary work stays far below that. For administrators: a browser that closes a page early no longer leaves an error in the server log, and other sites that are allowed to call Toadie must use https.`,
    pl: `**Drobne zabezpieczenia.** Gdy ktoś zmieni blueprint, zanim import zdąży go dokończyć, zmiana teraz zostaje, a import zgłasza ten wiersz jako błąd, zamiast ją nadpisać. Jedna osoba może otworzyć najwyżej 120 grafów, raportów błędów i eksportów na minutę, więc nikt nie spowolni Toadie innym; zwykła praca mieści się daleko poniżej tej granicy. Dla osób administrujących: przeglądarka, która zamknie stronę przed czasem, nie zostawia już błędu w dzienniku serwera, a inne witryny, którym wolno wywoływać Toadie, muszą używać https.`,
  },
  {
    version: "2.76.0",
    date: "2026-12-20",
    en: `**Filtering by team is faster.** The Entity graph, the Errors report and the entity list answer sooner when you pick a team, most of all in large workspaces and when several people do it at once. The results are the same as before: entities that get their team from another entity are still included.`,
    pl: `**Filtrowanie po zespole działa szybciej.** Graf encji, raport błędów i lista encji odpowiadają szybciej po wybraniu zespołu, zwłaszcza w dużych przestrzeniach roboczych i gdy kilka osób robi to jednocześnie. Wyniki są takie same jak dotąd: encje, które dziedziczą zespół po innej encji, nadal są uwzględniane.`,
  },
  {
    version: "2.75.1",
    date: "2026-12-20",
    en: `**Tidying under the hood.** This version reorganizes code after the latest quality check and changes nothing you do in Toadie. One small help for administrators who run it: if a number in the settings is wrong, the startup error now names the setting.`,
    pl: `**Porządki pod maską.** Ta wersja porządkuje kod po ostatnim przeglądzie jakości i nie zmienia niczego w codziennej pracy z Toadie. Jedno drobne ułatwienie dla osób, które nim administrują: gdy liczba w ustawieniach jest błędna, komunikat przy starcie podaje teraz nazwę ustawienia.`,
  },
  {
    version: "2.75.0",
    date: "2026-12-20",
    en: `**Export to Backstage works on large workspaces.** Converting entities to Backstage files was refused when the workspace held a lot of text: with 10,000 entities and long descriptions it never worked. Toadie now converts one entity at a time, so the same export needs far less memory. If others are reading a lot at that moment, the export waits a few seconds for its turn instead of failing at once.`,
    pl: `**Eksport do Backstage działa w dużych przestrzeniach roboczych.** Zamiana encji na pliki Backstage była odrzucana, gdy przestrzeń robocza zawierała dużo tekstu: przy 10 000 encji z długimi opisami nie udawała się nigdy. Teraz Toadie zamienia encje po jednej, więc ten sam eksport potrzebuje znacznie mniej pamięci. Jeśli w tej chwili trwa wiele innych odczytów, eksport czeka kilka sekund na swoją kolej, zamiast od razu zgłaszać błąd.`,
  },
  {
    version: "2.74.5",
    date: "2026-12-20",
    en: `**More room for large workspaces.** Toadie’s memory limit is now 640 MB instead of 512 MB. A load test with 10,000 entities came close to the old limit, without any errors. Nothing changes on the pages themselves.`,
    pl: `**Więcej miejsca dla dużych przestrzeni roboczych.** Limit pamięci Toadie wynosi teraz 640 MB zamiast 512 MB. Test obciążenia z 10 000 encji zbliżył się do starego limitu, choć bez żadnych błędów. Na samych stronach nic się nie zmienia.`,
  },
  {
    version: "2.74.4",
    date: "2026-12-19",
    en: `**One bad row no longer stops an import.** If one entity or blueprint in an import had a line break in its title or identifier, the whole import was refused. Now only that row is marked as invalid, and the others are imported. The same goes for a sync from source. This version also updates the libraries Toadie is built on.`,
    pl: `**Jeden błędny wiersz nie zatrzymuje już importu.** Gdy jedna encja lub jeden blueprint w imporcie miały znak nowego wiersza w tytule albo identyfikatorze, cały import był odrzucany. Teraz tylko ten wiersz jest oznaczany jako niepoprawny, a pozostałe są importowane. To samo dotyczy synchronizacji ze źródła. Ta wersja aktualizuje też biblioteki, na których zbudowano Toadie.`,
  },
  {
    version: "2.74.3",
    date: "2026-12-19",
    en: `**A more accurate sync report, and clearer buttons for screen readers.** If a sync from source stopped halfway, its report could name the wrong entity as saved when two blueprints had an entity with the same identifier. It now always names the right one. A change sent by an AI assistant no longer starts if its request was cancelled while the change was waiting its turn. The page arrows under an entity’s history, versions and field history now have names that screen readers can read, and so does the loading sign in the matrix details.`,
    pl: `**Dokładniejszy raport synchronizacji i czytelniejsze przyciski dla czytników ekranu.** Gdy synchronizacja ze źródła zatrzymała się w połowie, jej raport mógł wskazać niewłaściwą encję jako zapisaną, jeśli dwa blueprinty miały encję o tym samym identyfikatorze. Teraz zawsze wskazuje właściwą. Zmiana wysłana przez asystenta AI nie rozpocznie się już, jeśli jej żądanie anulowano, gdy czekała na swoją kolej. Strzałki stron pod historią encji, wersjami i historią pola mają teraz nazwy odczytywane przez czytniki ekranu, podobnie jak znak ładowania w szczegółach macierzy.`,
  },
  {
    version: "2.74.2",
    date: "2026-12-19",
    en: `**Safer log entries and sign-in answers.** Text that someone types, such as an email address at sign-in, can no longer break or reorder a line of the security log. Browsers and proxies are now told never to store the answers that carry sign-in keys. A fetch from an address that brings nothing back is now recorded in the security log too.`,
    pl: `**Bezpieczniejsze wpisy w dzienniku i odpowiedzi logowania.** Tekst wpisany przez użytkownika, na przykład adres e-mail przy logowaniu, nie może już rozbić ani przestawić wiersza w dzienniku bezpieczeństwa. Przeglądarki i serwery pośredniczące dostają teraz polecenie, by nigdy nie zapisywać odpowiedzi zawierających klucze logowania. Pobranie spod adresu, które nic nie przyniosło, także trafia teraz do dziennika bezpieczeństwa.`,
  },
  {
    version: "2.74.1",
    date: "2026-12-19",
    en: `**Fewer rare errors when many people work at once.** Under heavy load, a page that reads a lot of data could now and then fail with an unexpected error, although nothing was wrong with the request. The cause was a fault in the component Toadie uses to talk to its database. Its new release fixes that fault, and Toadie now uses it.`,
    pl: `**Mniej sporadycznych błędów, gdy wiele osób pracuje naraz.** Przy dużym obciążeniu strona odczytująca dużo danych potrafiła od czasu do czasu zakończyć się nieoczekiwanym błędem, choć z samym żądaniem wszystko było w porządku. Przyczyną była usterka komponentu, przez który Toadie łączy się z bazą danych. Jego nowe wydanie usuwa tę usterkę i Toadie już z niego korzysta.`,
  },
  {
    version: "2.74.0",
    date: "2026-12-19",
    en: `**See what needs a review wherever you work.** The small clock that marks an entity as **due** or **overdue** for review now also appears beside its name on the **Entity graph**, in the **Entity hierarchy**, in the headers of the **Entity matrix**, on the **Errors** page, on a source location's page, among a conformance rule's records and on an entity's **Versions** page. A folded node on the graph shows its own status, not that of the entities hidden inside it.

The **Entity graph**, **Entity hierarchy** and **Errors** pages gained the **Review status** filter. On the graph and in the hierarchy it also follows you to **Bulk change**: show what is overdue, press **Bulk change** and mark it as reviewed.`,
    pl: `**Zobacz, co wymaga przeglądu, wszędzie tam, gdzie pracujesz.** Mały zegar oznaczający, że przegląd encji jest **potrzebny** lub **zaległy**, pojawia się teraz obok jej nazwy także na stronie **Graf encji**, w widoku **Hierarchia encji**, w nagłówkach strony **Macierz encji**, na stronie **Błędy**, na stronie lokalizacji źródłowej, wśród zapisów reguły zgodności i na stronie **Wersje** encji. Zwinięty węzeł grafu pokazuje własny status, a nie status ukrytych w nim encji.

Strony **Graf encji**, **Hierarchia encji** i **Błędy** dostały filtr **Status przeglądu**. Na grafie i w hierarchii przechodzi on z Tobą na stronę **Zmiana zbiorcza**: pokaż zaległe encje, kliknij **Zmiana zbiorcza** i oznacz je jako przejrzane.`,
  },
  {
    version: "2.73.0",
    date: "2026-12-19",
    en: `**Mark many entities as reviewed at once.** On the **Bulk change** page, tick entities and press **Mark as reviewed**. One confirmation names how many entities you are marking, then every one of them is listed as reviewed, skipped (it no longer exists) or failed, and the ones that were not marked stay selected so you can try again. Each marked entity gets its own entry in its **History**, with your name and a note that it was part of a bulk action. Unlike a bulk change of a field, a bulk mark counts as a review. The button that opens the bulk change itself is now called **Change a field** instead of **Confirm**.

The **Review status** filter of the **Entities** list now follows you to the **Bulk change** page: pick **Overdue**, press **Bulk change**, and the page lists the overdue entities. The page says which review filter applies, lets you clear it in one click, and shows the review marker beside each entity.`,
    pl: `**Oznacz wiele encji jako przejrzane naraz.** Na stronie **Zmiana zbiorcza** zaznacz encje i kliknij **Oznacz jako przejrzane**. Jedno potwierdzenie podaje, ile encji oznaczasz, a potem każda z nich jest wymieniona jako przejrzana, pominięta (już nie istnieje) lub z błędem; encje, których nie oznaczono, pozostają zaznaczone, więc możesz spróbować ponownie. Każda oznaczona encja dostaje własny wpis w **Historii**, z Twoim imieniem i nazwiskiem oraz adnotacją, że był to element akcji zbiorczej. W odróżnieniu od zmiany zbiorczej pola, oznaczenie zbiorcze liczy się jako przegląd. Przycisk otwierający samą zmianę zbiorczą nazywa się teraz **Zmień pole** zamiast **Zatwierdź**.

Filtr **Status przeglądu** z listy **Encje** przechodzi teraz na stronę **Zmiana zbiorcza**: wybierz **Zaległe**, kliknij **Zmiana zbiorcza**, a strona pokaże zaległe encje. Strona mówi, który filtr przeglądu obowiązuje, pozwala go wyczyścić jednym kliknięciem i pokazuje obok każdej encji znacznik przeglądu.`,
  },
  {
    version: "2.72.0",
    date: "2026-12-19",
    en: `**Review your entities from time to time.** Every entity now records when it was last reviewed and by whom. An entity counts as reviewed when it is created, when its content changes (in Toadie, by an import, a sync from its source or an integration) and when someone presses **Mark as reviewed**, which is new in an entity's page, its editor and its row menu. A bulk change does not count. The mark is recorded in the entity's **History** with the person's name, and it changes nothing else about the entity. If the entity changed since you opened it, Toadie says so and asks you to reload instead of marking it.

When an entity is **due** or **overdue** for review, a small clock appears beside its name, on the **Entities** list and on the entity's page and editor. The **Entities** list also gained a **Review status** filter, the last review as a second line in the **Updated** column, and a sort by it. A new **Review policy** page sets the two periods: by default a review is due after 90 days and overdue after 180. Everyone can read them; only administrators can change them, and the change applies to every entity at once. Entities that already exist start from the date they were created or last changed, so some of them may show as due or overdue right after this upgrade.

The menu at the end of a table row now always stays inside the window. A long one could open partly off-screen, with its first items out of reach.`,
    pl: `**Przeglądaj swoje encje co jakiś czas.** Każda encja zapisuje teraz, kiedy i przez kogo była ostatnio przeglądana. Encja uchodzi za przejrzaną, gdy zostanie utworzona, gdy zmieni się jej treść (w Toadie, przez import, synchronizację ze źródła lub integrację) oraz gdy ktoś kliknie **Oznacz jako przejrzaną**, co jest nowością na stronie encji, w jej edytorze i w menu wiersza. Zmiana zbiorcza się nie liczy. Oznaczenie trafia do **Historii** encji razem z imieniem i nazwiskiem osoby i nie zmienia w encji niczego więcej. Jeśli encja zmieniła się od chwili, gdy ją otwarto, Toadie mówi o tym i prosi o odświeżenie zamiast ją oznaczać.

Gdy przegląd encji jest **potrzebny** lub **zaległy**, obok jej nazwy pojawia się mały zegar: na liście **Encje**, na stronie encji i w jej edytorze. Lista **Encje** dostała też filtr **Status przeglądu**, ostatni przegląd jako drugi wiersz w kolumnie **Zaktualizowano** oraz sortowanie po nim. Nowa strona **Zasady przeglądu** ustawia dwa okresy: domyślnie przegląd jest potrzebny po 90 dniach i zaległy po 180. Każdy może je zobaczyć, a zmienić mogą tylko administratorzy/ki; zmiana obowiązuje od razu wszystkie encje. Encje, które już istnieją, zaczynają od daty utworzenia lub ostatniej zmiany, więc zaraz po tej aktualizacji część z nich może wymagać przeglądu lub być zaległa.

Menu na końcu wiersza tabeli zawsze mieści się teraz w oknie. Długie menu mogło otworzyć się częściowo poza ekranem, a jego pierwsze pozycje były wtedy nieosiągalne.`,
  },
  {
    version: "2.71.1",
    date: "2026-12-19",
    en: `**The Entity graph no longer fails on some small workspaces.** It could show "The graph layout did not finish" although there was little to draw: the layout step crashed on certain combinations of nested frames and relations, and trying again never helped. Toadie now arranges such a graph in another way by itself, and normally keeps its frames apart. The Graph page uses the same layout and gets the same fix. Graphs that already worked look the same. If a graph still cannot be laid out, the message now says so instead of suggesting that it ran out of time.`,
    pl: `**Graf encji nie zawodzi już w niektórych małych przestrzeniach roboczych.** Potrafił pokazać komunikat „Układanie grafu nie zostało ukończone”, choć do narysowania było niewiele: układanie kończyło się błędem przy pewnych połączeniach zagnieżdżonych ramek i relacji, a ponowna próba nigdy nie pomagała. Teraz Toadie samo układa taki graf w inny sposób i zwykle zachowuje rozdzielone ramki. Strona Graf korzysta z tego samego układania, więc poprawka działa także tam. Grafy, które działały wcześniej, wyglądają tak samo. Jeśli grafu nadal nie da się ułożyć, komunikat mówi o tym wprost, zamiast sugerować, że zabrakło czasu.`,
  },
  {
    version: "2.71.0",
    date: "2026-12-19",
    en: `**See the history of one field.** On an entity's **Versions** page, every row of a comparison now has a **History of this field** link, and below the comparison you can choose any field from the **Field history** list. It shows the field's value in each stored version, newest first, with who saved it and when, and marks where it changed. A value too long to show here links to the comparison of that version, and a version whose stored document cannot be read says so instead of guessing. In an entity's **History**, each entry that stored a version now has a **View changes** link that opens that version's comparison. Also fixed: a request cancelled at the wrong moment could leave the Entity graph and entity queries answering that the server is busy until a restart.`,
    pl: `**Zobacz historię jednego pola.** Na stronie **Wersje** encji każdy wiersz porównania ma teraz link **Historia tego pola**, a pod porównaniem można wybrać dowolne pole z listy **Historia pola**. Pokazuje ona wartość pola w każdej zapisanej wersji, od najnowszej, z informacją, kto ją zapisał i kiedy, oraz zaznacza, gdzie pole się zmieniło. Wartość zbyt długa, by ją tu pokazać, prowadzi do porównania tej wersji, a przy wersji, której zapisanego dokumentu nie da się odczytać, strona mówi o tym wprost. W **Historii** encji każdy wpis, który zapisał wersję, ma teraz link **Zobacz zmiany**, otwierający porównanie tej wersji. Naprawiono też błąd, przez który żądanie przerwane w niefortunnym momencie mogło sprawić, że Graf encji i zapytania o encje odpowiadały, że serwer jest zajęty, aż do restartu.`,
  },
  {
    version: "2.70.0",
    date: "2026-12-19",
    en: `**Compare the versions of an entity.** Every entity now has a **Versions** page, opened from its page, its editor and the row menus. It lists each stored version with who saved it, when, and whether it was an edit, an import, a sync or a bulk change. Pick a version to compare it with the one before it, or choose any two. Added, removed and changed values are marked field by field, long texts are compared line by line, and the whole entity can be compared as JSON. You can share a link to a comparison. Toadie keeps the newest 50 versions of each entity; for entities that already exist, version 1 is their state on the day of this upgrade. An administrator can permanently delete one old version, for example to remove a value saved by mistake; History entries stay and may still show short values. For operators: ENTITY_VERSIONS_KEPT sets how many versions are kept (2 to 100).`,
    pl: `**Porównaj wersje encji.** Każda encja ma teraz stronę **Wersje**, otwieraną z jej strony, z edytora i z menu wierszy. Pokazuje każdą zapisaną wersję: kto ją zapisał, kiedy i czy była to edycja, import, synchronizacja czy zmiana zbiorcza. Wybrana wersja jest porównywana z poprzednią, można też wskazać dowolne dwie. Dodane, usunięte i zmienione wartości są oznaczone pole po polu, długie teksty są porównywane wiersz po wierszu, a całą encję można porównać jako JSON. Link do porównania można udostępnić. Toadie przechowuje 50 najnowszych wersji każdej encji; dla już istniejących encji wersja 1 to ich stan z dnia tej aktualizacji. Administrator może trwale usunąć jedną starą wersję, na przykład żeby pozbyć się wartości zapisanej przez pomyłkę; wpisy w historii zostają i mogą nadal pokazywać krótkie wartości. Dla osób zarządzających serwerem: ENTITY_VERSIONS_KEPT określa liczbę przechowywanych wersji (od 2 do 100).`,
  },
  {
    version: "2.69.0",
    date: "2026-12-19",
    en: `**Faster entity imports.** Loading many entities used to get slower with every entity already stored, because Toadie read every related entity again for each new one, only to check that the references exist. Toadie now looks up just the entities a document names, with the same results, findings and history as before. Creating, editing and syncing entities benefits too. For operators: the setting ENTITY_NARROW_READS (on by default) also controls this; false restores the previous behavior.`,
    pl: `**Szybszy import encji.** Wczytywanie wielu encji zwalniało z każdą już zapisaną encją, bo przy każdej nowej Toadie odczytywało od nowa wszystkie powiązane encje tylko po to, by sprawdzić, czy odwołania istnieją. Teraz Toadie wyszukuje wyłącznie encje wskazane w dokumencie, a wyniki, uwagi i historia są takie same jak dotąd. Zyskuje na tym także tworzenie, edycja i synchronizacja encji. Dla osób zarządzających serwerem: tą zmianą steruje także ustawienie ENTITY_NARROW_READS (domyślnie włączone); wartość false przywraca poprzednie działanie.`,
  },
  {
    version: "2.68.0",
    date: "2026-12-19",
    en: `**See repository addresses shared by several entities.** When ADR conformance is on, the **Errors** page in the Port world now lists every entity whose repository address another entity also has, with links to the others. A conformance runner that reports by repository address cannot tell such entities apart, but it can name an entity by its identifier instead. Sharing an address can be intentional, for example in a monorepo, so this is something to check rather than a mistake. The list is updated at the next conformance reconciliation.`,
    pl: `**Zobacz adresy repozytoriów wspólne dla kilku encji.** Gdy zgodność z ADR jest włączona, strona **Błędy** w świecie Port pokazuje teraz każdą encję, której adres repozytorium ma też inna encja, i podaje linki do pozostałych. Narzędzie sprawdzające, które zgłasza wyniki po adresie repozytorium, nie odróżni takich encji, ale może wskazać encję po identyfikatorze. Wspólny adres bywa zamierzony, na przykład w monorepozytorium, więc to wskazówka do sprawdzenia, a nie zawsze błąd. Lista odświeża się przy najbliższym uzgodnieniu zgodności.`,
  },
  {
    version: "2.67.0",
    date: "2026-12-19",
    en: `**Type any link to a source file.** When you enter a GitHub or GitLab browser link as the source in the blueprint or catalog file editor, Toadie now saves the raw-file address, as it already did for entities, so one file stays one source location. A link you do not change stays as it was.

**Turn off checks against GitHub and GitLab.** Where Toadie cannot reach them, an operator can set \`SOURCE_CHECKS_ENABLED=false\`. Toadie then never asks when a file last changed, and **Source locations** says that checks are turned off. Importing from a URL still works.

**Up to 100 saved queries per person.** You can no longer save a 101st entity query until you delete one. Queries you already have are kept, and you can still edit and delete them.`,
    pl: `**Wpisz dowolny link do pliku źródłowego.** Gdy w edytorze blueprintu albo pliku katalogu podasz jako źródło link z przeglądarki do GitHuba lub GitLaba, Toadie zapisze teraz adres surowego pliku, tak jak dotąd w encjach, więc jeden plik to nadal jedna lokalizacja źródła. Link, którego nie zmienisz, zostaje taki, jaki był.

**Wyłącz sprawdzanie w GitHubie i GitLabie.** Tam, gdzie Toadie nie ma do nich dostępu, operator może ustawić \`SOURCE_CHECKS_ENABLED=false\`. Toadie nie pyta wtedy, kiedy plik ostatnio się zmienił, a strona **Lokalizacje źródeł** informuje, że sprawdzanie jest wyłączone. Import z adresu URL nadal działa.

**Do 100 zapisanych zapytań na osobę.** Sto pierwsze zapytanie o encje zapiszesz dopiero po usunięciu innego. Zapytania, które już masz, zostają, a Ty nadal możesz je edytować i usuwać.`,
  },
  {
    version: "2.66.0",
    date: "2026-12-19",
    en: `**Read private repositories for source locations and URL imports.** An operator can now give Toadie one read-only token for GitHub (\`SOURCE_GITHUB_TOKEN\`) and one for GitLab (\`SOURCE_GITLAB_TOKENS\`, as \`gitlab.com=<token>\`). With a token, the **Source locations** checks and imports from a URL can read files and last-commit dates in private repositories, and Toadie asks the provider again after 5 minutes instead of 30. Without a token, nothing changes. If a token is rejected or cannot read a file, Toadie falls back to the public address. **With a token, every signed-in user can read through Toadie whatever that token can read**, so give it only the repositories your catalog needs.`,
    pl: `**Czytaj prywatne repozytoria w lokalizacjach źródeł i importach z adresu URL.** Operator może teraz dać Toadie jeden token tylko do odczytu dla GitHuba (\`SOURCE_GITHUB_TOKEN\`) i jeden dla GitLaba (\`SOURCE_GITLAB_TOKENS\`, w postaci \`gitlab.com=<token>\`). Z tokenem sprawdzanie **Lokalizacji źródeł** i importy z adresu URL mogą czytać pliki i daty ostatnich zmian w prywatnych repozytoriach, a Toadie pyta dostawcę ponownie po 5 minutach zamiast po 30. Bez tokenu nic się nie zmienia. Jeśli token zostanie odrzucony albo nie może odczytać pliku, Toadie wraca do publicznego adresu. **Z tokenem każdy zalogowany użytkownik/każda zalogowana użytkowniczka może przez Toadie czytać wszystko, co ten token może czytać**, więc nadaj mu tylko repozytoria potrzebne katalogowi.`,
  },
  {
    version: "2.65.0",
    date: "2026-12-19",
    en: `**Sync a whole source file, without losing your changes.** In **Source locations**, choose **Sync from source** to compare the file with the entities in Toadie. Changes made only in the file are ready to apply, and changes made only in Toadie are kept. If an entity changed in both places, Toadie shows the difference and asks which version to keep; anything you leave undecided stays as it is. If an entity is no longer in the file, you choose whether to keep, unlink or delete it. **Delete** removes a source location: it unlinks its entities or, if you choose so, also deletes them.`,
    pl: `**Synchronizuj cały plik źródłowy bez utraty swoich zmian.** W **Lokalizacjach źródeł** wybierz **Synchronizuj ze źródła**, aby porównać plik z encjami w Toadie. Zmiany tylko w pliku są gotowe do zastosowania, a zmiany tylko w Toadie zostają. Jeśli encja zmieniła się w obu miejscach, Toadie pokazuje różnicę i pyta, którą wersję zostawić; to, czego nie rozstrzygniesz, zostaje bez zmian. Jeśli encji nie ma już w pliku, wybierasz, czy ją zostawić, odłączyć czy usunąć. **Usuń** usuwa lokalizację źródła: odłącza jej encje albo, jeśli tak wybierzesz, także je usuwa.`,
  },
  {
    version: "2.64.0",
    date: "2026-12-18",
    en: `**See when a source file changes.** For public GitHub and GitLab files, **Source locations** now shows when the file was last modified in its repository and whether it **changed in the repository** after you imported it. Toadie asks GitHub or GitLab when you open the page and remembers the answer for a while; choose **Check now** to ask again. After an import from a URL, Toadie remembers which version of the file it read, so it also notices a change that was committed earlier but merged later.

**Telemetry charts no longer cover the buttons below them.** A chart with many lines now makes room for its whole legend, so administrators can open the **Pressure** section again.`,
    pl: `**Zobacz, kiedy zmienia się plik źródłowy.** Dla publicznych plików z GitHuba i GitLaba strona **Lokalizacje źródeł** pokazuje teraz, kiedy plik ostatnio zmieniono w repozytorium i czy jest **zmieniony w repozytorium** po Twoim imporcie. Toadie pyta GitHuba lub GitLaba, gdy otwierasz stronę, i przez pewien czas pamięta odpowiedź; wybierz **Sprawdź teraz**, aby zapytać ponownie. Po imporcie z adresu URL Toadie zapamiętuje wczytaną wersję pliku, więc zauważa też zmianę, którą zatwierdzono wcześniej, a scalono później.

**Wykresy telemetrii nie zasłaniają już przycisków pod nimi.** Wykres z wieloma liniami robi teraz miejsce na całą legendę, więc administratorzy znów mogą otworzyć sekcję **Obciążenie**.`,
  },
  {
    version: "2.63.0",
    date: "2026-12-18",
    en: `**Source locations.** The new **Source locations** page in the Port world lists every address your entities are linked to, one row per address, with the number of entities and the date of the last sync. Open a location to see its entities, or choose **Export JSON** to download them as one file that the import accepts back. An address that points to a repository page instead of a file is marked **Not a file**.`,
    pl: `**Lokalizacje źródeł.** Nowa strona **Lokalizacje źródeł** w świecie Port pokazuje każdy adres, z którym są powiązane encje, po jednym wierszu na adres, wraz z liczbą encji i datą ostatniej synchronizacji. Otwórz lokalizację, aby zobaczyć jej encje, albo wybierz **Eksportuj JSON**, aby pobrać je jako jeden plik, który można ponownie zaimportować. Adres prowadzący do strony repozytorium zamiast do pliku ma oznaczenie **To nie jest plik**.`,
  },
  {
    version: "2.62.1",
    date: "2026-12-18",
    en: `**One file, one source address.** When you enter a GitHub or GitLab page link as an entity's **Source URL**, Toadie now saves the address of the raw file behind it, the same address an import from that link uses. Saving an entity without touching its Source URL leaves the address and the last synced date as they were.`,
    pl: `**Jeden plik, jeden adres źródła.** Gdy wpiszesz link do strony GitHuba lub GitLaba jako **Adres URL źródła** encji, Toadie zapisze teraz adres samego pliku, ten sam, którego używa import z tego linku. Zapisanie encji bez zmiany adresu źródła pozostawia bez zmian zarówno adres, jak i datę ostatniej synchronizacji.`,
  },
  {
    version: "2.62.0",
    date: "2026-12-18",
    en: `**Resources, datasets and services in the commerce-payments demo now link to their page in Hypatia.** Hypatia is Toadie's companion catalog of database schemas. Every resource, dataset and service in the demo gets a new computed *Hypatia schema* property, a link to the Hypatia page that lists the databases, schemas and tables linked to that entity, or says that none is linked yet. Toadie stores nothing about those links; it only builds the address. An administrator changes the Hypatia address for a deployment by editing the property's calculation in the Resource, Dataset and Service blueprints.

**Container security.** The Ubuntu runtime includes the shadow-utils fix for CVE-2026-150246.`,
    pl: `**Zasoby, zbiory danych i usługi w demo commerce-payments prowadzą teraz do swojej strony w Hypatii.** Hypatia to aplikacja towarzysząca Toadie, katalog schematów baz danych. Każdy zasób, zbiór danych i usługa w demo ma nową obliczaną właściwość *Hypatia schema*, czyli link do strony Hypatii, która wymienia bazy danych, schematy i tabele powiązane z tą encją albo informuje, że nic nie jest jeszcze powiązane. Toadie nie przechowuje żadnych danych o tych powiązaniach, tylko buduje adres. Administratorzy/ki zmieniają adres Hypatii dla danego wdrożenia, edytując obliczenie tej właściwości w blueprintach Resource, Dataset i Service.

**Bezpieczeństwo kontenera.** Obraz uruchomieniowy oparty na Ubuntu zawiera poprawkę shadow-utils usuwającą podatność CVE-2026-150246.`,
  },
  {
    version: "2.61.0",
    date: "2026-12-16",
    en: `**Guided tutorials.** Select the question mark to the left of Search for a guide to the current page. Open **Account menu → Tutorials** for the quick app tour and guides to Backstage, Port, and the administration pages you can access.

Diagrams illustrate saved catalog lenses, blueprint instances, nested hierarchy frames, directed dependencies, entity queries, and the import preview. The walkthroughs are replayable and available in English and Polish, including the diagram labels and descriptions.`,
    pl: `**Samouczki.** Wybierz znak zapytania po lewej stronie wyszukiwarki, aby otworzyć przewodnik po bieżącej stronie. Wybierz **Menu konta → Samouczki**, aby uruchomić krótką prezentację aplikacji lub przejrzeć przewodniki po Backstage, Port i dostępnych dla Ciebie stronach administracyjnych.

Diagramy przedstawiają zapisane soczewki katalogu, instancje blueprintów, zagnieżdżone ramki hierarchii, kierunek zależności, zapytania o encje i podgląd importu. Samouczki można powtarzać, a ich treść, etykiety i opisy diagramów są dostępne po angielsku i po polsku.`,
  },
  {
    version: "2.60.0",
    date: "2026-12-14",
    en: `**Faster entity lists and entity pages.** Opening a page of the Entities list, or a single entity, used to read every entity of every blueprint the page refers to, often thousands of rows for twenty shown. Toadie now reads only the related entities the page actually needs, with exactly the same results. On a 10,000-entity workspace a page of services opens in about 17 ms instead of about 185 ms, and up to ten times faster when many people browse at once. Pages of blueprints whose aggregations count entities pointing at them improve less, because those still read their source blueprints in full. The GraphQL and MCP entity reads get the same speed-up. For operators: ENTITY_NARROW_READS (default true; false restores the previous reads) turns it off.

**Show everything on the Graph page.** When the Backstage Graph page is too large to show at once and you choose Show everything, Toadie now arranges the entities by their containment hierarchy alone (systems, components, groups and their members) while still drawing every relation, as the Entity graph already does. If even that is too large to arrange, the page says so and offers the top-level view instead of a retry that cannot succeed.`,
    pl: `**Szybsze listy encji i strony encji.** Otwarcie strony listy encji albo pojedynczej encji odczytywało dotąd wszystkie encje każdego blueprintu, do którego odwołuje się strona, często tysiące wierszy dla dwudziestu wyświetlanych. Toadie odczytuje teraz tylko te powiązane encje, których strona faktycznie potrzebuje, z dokładnie tymi samymi wynikami. W przestrzeni z 10 000 encji strona usług otwiera się w około 17 ms zamiast około 185 ms, a gdy przegląda wiele osób naraz, nawet dziesięć razy szybciej. Strony blueprintów, których agregacje liczą wskazujące na nie encje, przyspieszają mniej, bo nadal odczytują swoje blueprinty źródłowe w całości. Odczyty encji przez GraphQL i MCP przyspieszają tak samo. Dla operatorów/operatorek: ENTITY_NARROW_READS (domyślnie true; false przywraca dotychczasowe odczyty) wyłącza tę zmianę.

**Pokaż wszystko na stronie grafu.** Gdy graf Backstage jest zbyt duży, by pokazać go w całości, i wybierzesz Pokaż wszystko, Toadie układa teraz encje wyłącznie według hierarchii zawierania (systemy, komponenty, grupy i ich członkowie), nadal rysując wszystkie relacje, tak jak już robi to graf encji. Jeśli nawet takiego grafu nie da się ułożyć, strona informuje o tym i proponuje widok najwyższego poziomu zamiast ponowienia, które nie może się udać.`,
  },
  {
    version: "2.59.0",
    date: "2026-12-14",
    en: `**The Backstage graph and Errors report wait instead of failing.** When several people open the Graph page or the Errors report at the same moment on a large catalog, Toadie now waits up to three seconds for the earlier requests to finish instead of asking you to try again at once, as the entity views already do. The YAML export still answers at once. For operators: CATALOG_READ_WAIT_MILLIS (default 3000, 0 restores the old behaviour) sets the wait.

**A faster Entity graph for gzip clients.** The full Entity graph of a large workspace is compressed once and reused, instead of being compressed again for every browser that opens it. On a 10,000-entity workspace that takes each response from about 44 ms of compression work to under 2 ms.

**Steadier database connections.** Each database connection now keeps at most 1,024 prepared statements, and the conformance queries reuse a small, fixed set of statement shapes, so a long-running server no longer accumulates them without limit. For operators: POSTGRES_PREPARED_STATEMENT_CACHE_QUERIES (default 1024, 0 turns the cache off) sets the limit.

**Telemetry.** For administrators: the Workspace section of the telemetry panel now also counts conformance records.`,
    pl: `**Graf Backstage i raport błędów czekają zamiast odmawiać.** Gdy kilka osób jednocześnie otwiera stronę grafu lub raport błędów w dużym katalogu, Toadie czeka teraz do trzech sekund, aż wcześniejsze żądania się zakończą, zamiast od razu prosić o ponowienie próby, tak jak już robią to widoki encji. Eksport YAML nadal odpowiada od razu. Dla operatorów/operatorek: CATALOG_READ_WAIT_MILLIS (domyślnie 3000, 0 przywraca dotychczasowe zachowanie) ustawia czas oczekiwania.

**Szybszy graf encji dla klientów obsługujących gzip.** Pełny graf encji dużej przestrzeni roboczej jest kompresowany raz i używany ponownie, zamiast być kompresowany od nowa dla każdej przeglądarki, która go otwiera. W przestrzeni z 10 000 encji skraca to pracę kompresji przy każdej odpowiedzi z około 44 ms do poniżej 2 ms.

**Stabilniejsze połączenia z bazą danych.** Każde połączenie z bazą danych przechowuje teraz najwyżej 1024 przygotowane zapytania, a zapytania zgodności korzystają z małego, stałego zestawu kształtów zapytań, więc długo działający serwer nie gromadzi ich już bez ograniczeń. Dla operatorów/operatorek: POSTGRES_PREPARED_STATEMENT_CACHE_QUERIES (domyślnie 1024, 0 wyłącza pamięć podręczną) ustawia ten limit.

**Telemetria.** Dla administratorów/administratorek: sekcja Obszar roboczy w panelu telemetrii liczy teraz także rekordy zgodności.`,
  },
  {
    version: "2.58.1",
    date: "2026-12-13",
    en: `**Security and library updates.** The server's network library, Netty, moves to 4.2.22, which fixes seven published advisories in its HTTP, HTTP/2, STOMP and OCSP handling, including an HTTP request-smuggling issue. The web app picks up this week's minor library updates, among them Mantine 9.9 and Vite 8.4.2. Nothing should look or behave differently.`,
    pl: `**Aktualizacje bezpieczeństwa i bibliotek.** Biblioteka sieciowa serwera, Netty, przechodzi na wersję 4.2.22, która usuwa siedem opublikowanych podatności w obsłudze HTTP, HTTP/2, STOMP i OCSP, w tym podatność na przemycanie żądań HTTP (request smuggling). Aplikacja webowa otrzymuje tegotygodniowe drobne aktualizacje bibliotek, m.in. Mantine 9.9 i Vite 8.4.2. Nic nie powinno wyglądać ani działać inaczej.`,
  },
  {
    version: "2.58.0",
    date: "2026-12-11",
    en: `**Cohesion and coupling in the Entity matrix.** Green cells with circles mark cohesion between entities with the same immediate parent in the selected hierarchy. Orange cells with diamonds mark coupling wherever there is no shared parent. Deeper shades show more dependencies, and the details drawer names the category. Choose **Hide empty rows and columns** to focus on entities with outgoing or incoming dependencies under the active filters, including dependencies on other pages.

**Container security.** The Ubuntu runtime includes the glibc fix for CVE-2026-136270.`,
    pl: `**Spójność i sprzężenie w Macierzy encji.** Zielone komórki z kółkami oznaczają spójność między encjami ze wspólną bezpośrednią encją nadrzędną w wybranej hierarchii. Pomarańczowe komórki z rombami oznaczają sprzężenie tam, gdzie brakuje wspólnej encji nadrzędnej. Ciemniejsze odcienie wskazują większą liczbę zależności, a panel szczegółów podaje nazwę kategorii. Zaznacz **Ukryj puste wiersze i kolumny**, aby skupić się na encjach z zależnościami wychodzącymi lub przychodzącymi przy bieżących filtrach, z uwzględnieniem zależności na innych stronach.

**Bezpieczeństwo kontenera.** Obraz uruchomieniowy oparty na Ubuntu zawiera poprawkę glibc usuwającą podatność CVE-2026-136270.`,
  },
  {
    version: "2.57.0",
    date: "2026-12-09",
    en: `**A more compact Entity matrix.** Vertical column labels and brown shading make it easier to scan dependency counts. Rows and columns group entities under their immediate parent in the selected hierarchy. The matrix uses the space below its controls and scrolls only where its contents overflow. The wider details drawer groups dependencies by relation type, source entity, or target entity. Each group shows its count and expands independently.`,
    pl: `**Bardziej kompaktowa Macierz encji.** Pionowe etykiety kolumn i brązowe odcienie ułatwiają odczytywanie liczby zależności. Wiersze i kolumny grupują encje według ich bezpośrednich encji nadrzędnych w wybranej hierarchii. Macierz wykorzystuje miejsce pod elementami sterującymi i przewija się tylko w kierunku, w którym zawartość się nie mieści. Szerszy panel szczegółów grupuje zależności według typu relacji, encji źródłowej lub encji docelowej. Każda grupa pokazuje liczbę zależności i rozwija się niezależnie.`,
  },
  {
    version: "2.56.0",
    date: "2026-12-08",
    en: `**Frame levels and zoom in the Entity graph.** Choose which levels show frames while keeping their nodes and fold controls available. Zoom to level shows full paths such as Domain → System → Service so you can pick a branch in the selected hierarchy. It opens the ancestors, folds the chosen level and its descendants, and represents their hidden relations on the visible nodes. Clearing zoom restores your previous folds and frame selection.`,
    pl: `**Poziomy ramek i przybliżanie w Grafie encji.** Wybierz poziomy, na których mają być widoczne ramki. Węzły na tych poziomach nadal można rozwijać i zwijać. Selektor przybliżenia pokazuje pełne ścieżki, np. Domena → System → Usługa, dzięki czemu możesz wybrać gałąź w bieżącej hierarchii. Przybliżenie rozwija przodków i zwija wybrany poziom wraz z potomkami, pokazując ich ukryte relacje na widocznych węzłach. Wyczyszczenie przybliżenia przywraca poprzednie zwinięcia i wybór ramek.`,
  },
  {
    version: "2.55.1",
    date: "2026-12-08",
    en: `**Clearer frame roots in the Entity graph.** The parent of an expanded frame now has a distinct card tint, including at nested levels. The tint clears when you collapse the branch or filter out its children.`,
    pl: `**Czytelniejsze korzenie ramek w Grafie encji.** Karta encji nadrzędnej rozwiniętej ramki wyróżnia się kolorem, także na zagnieżdżonych poziomach. Wyróżnienie znika po zwinięciu gałęzi lub odfiltrowaniu jej elementów podrzędnych.`,
  },
  {
    version: "2.55.0",
    date: "2026-12-08",
    en: `**Nested frames in the Entity graph.** In a domain → system → service hierarchy, the domain frame wraps the system frames, and each system frame encloses its services. Each expanded branch with visible children gets a frame named after its parent entity. Collapse a branch to hide its frame and descendants while keeping the parent node visible. The frames follow the selected hierarchy and resize as you move nodes in Manual mode. Entity identifiers stay visible beside long blueprint badges.`,
    pl: `**Zagnieżdżone ramki w Grafie encji.** W hierarchii domena → system → usługa ramka domeny otacza ramki systemów, a każda ramka systemu obejmuje jego usługi. Każda rozwinięta gałąź z widocznymi elementami podrzędnymi ma ramkę z nazwą encji nadrzędnej. Zwiń gałąź, aby ukryć jej ramkę i potomków oraz zachować widoczność węzła nadrzędnego. Ramki odzwierciedlają wybraną hierarchię i zmieniają rozmiar, gdy przesuwasz węzły w trybie ręcznym. Identyfikatory encji pozostają widoczne obok odznak z długimi nazwami schematów.`,
  },
  {
    version: "2.54.0",
    date: "2026-12-08",
    en: `**Entity matrix.** Open the new view under Port → Ontology to compare dependencies between entities of one blueprint. Each shaded cell counts relations from its row entity to its column entity. Choose a hierarchy to include descendants at either end, or switch descendant relations off to see direct dependencies. Filter individual relation types and open a cell to inspect the original endpoints, relation definition, and entity properties.`,
    pl: `**Macierz encji.** Otwórz nowy widok w sekcji Port → Ontologia, aby porównać zależności między encjami jednego schematu. Każda zacieniona komórka pokazuje liczbę relacji od encji w wierszu do encji w kolumnie. Wybierz hierarchię, aby uwzględnić potomków po obu stronach, lub wyłącz relacje potomków, aby zobaczyć zależności bezpośrednie. Filtruj poszczególne typy relacji i otwórz komórkę, aby sprawdzić rzeczywiste źródła i cele relacji, ich definicje oraz właściwości encji.`,
  },
  {
    version: "2.53.0",
    date: "2026-12-08",
    en: `**The Entity graph groups branches by the selected hierarchy.** Switching from Composition to Deployment can move a workload from its service's tree to its cluster's tree. Each shaded frame shows the root entity's name, and a **Root** badge identifies that node inside the frame. Use its fold button to hide or show descendants. Isolated entities sit outside the frames.`,
    pl: `**Graf encji grupuje gałęzie według wybranej hierarchii.** Gdy przełączysz hierarchię z kompozycji na wdrożeniową, instancja wdrożeniowa może przejść z drzewa swojej usługi do drzewa swojego klastra. Każda zacieniona ramka nosi nazwę encji głównej, a odznaka **Korzeń** wskazuje jej węzeł wewnątrz ramki. Przycisk zwijania przy tym węźle ukrywa lub odsłania jego potomków. Odizolowane encje są widoczne poza ramkami.`,
  },
  {
    version: "2.52.0",
    date: "2026-12-07",
    en: `**ADR conformance has a "Not applicable" status.** Some checks do not apply to every asset: a web-coverage check on a repository with no web module, for example. A runner can now report that instead of a pass or a fail, and the entity reads **Not applicable** on the Conformance page, in the entity's Rules section, in the summary tiles (a new tile beside Exempt) and in the status filter, sorted between Exempt and Compliant. It is not a waiver: nobody approved it and it has no end date. Like any result it goes Stale once the rule's freshness window passes, so the asset is checked again, and it stays Not applicable inside a rule's comply-by grace period instead of reading Adopting. It never counts as a violation, so entity queries reading \`$violations\` do not return it. Manual reviews are unchanged: a person still attests pass or fail. The runner kit accepts \`--verdict not-applicable\` (the GitHub Action's \`verdict\` input too), and the result history shows the verdict as "Not applicable".`,
    pl: `**Zgodność z ADR ma status „Nie dotyczy”.** Niektóre sprawdzenia nie dotyczą każdego zasobu: na przykład sprawdzenie pokrycia testami webowymi w repozytorium bez modułu webowego. Runner może teraz zgłosić to zamiast zaliczenia lub niezaliczenia, a encja ma wtedy status **Nie dotyczy** na stronie Zgodność, w sekcji Reguły encji, w kafelkach podsumowania (nowy kafelek obok „Zwolniona”) i w filtrze statusu, posortowany między „Zwolniona” a „Zgodna”. To nie jest zwolnienie: nikt go nie zatwierdzał i nie ma daty końca. Jak każdy wynik, po upływie okna aktualności reguły staje się nieaktualny, więc zasób jest sprawdzany ponownie, a w okresie karencji reguły (data „Zgodność do”) pozostaje „Nie dotyczy”, zamiast być „Wdrażana”. Nigdy nie liczy się jako naruszenie, więc zapytania o encje czytające \`$violations\` go nie zwracają. Przeglądy ręczne bez zmian: osoba nadal poświadcza zaliczenie lub niezaliczenie. Zestaw dla runnerów przyjmuje \`--verdict not-applicable\` (podobnie pole \`verdict\` akcji GitHub), a historia wyników pokazuje werdykt jako „Nie dotyczy”.`,
  },
  {
    version: "2.51.1",
    date: "2026-12-06",
    en: `**The graph canvases run on React Flow 13.** The Graph and Entity graph pages now use the new major version of the library that draws them, along with this week's other library updates. Nothing should look or behave differently: nodes, edges, namespace and blueprint frames, dragging in Manual layout, opening a node, the light and dark themes and the initial fit all work as before.`,
    pl: `**Kanwy grafów działają na React Flow 13.** Strony Graf i Graf encji używają teraz nowej głównej wersji biblioteki, która je rysuje, razem z pozostałymi aktualizacjami bibliotek z tego tygodnia. Nic nie powinno wyglądać ani działać inaczej: węzły, krawędzie, ramki przestrzeni nazw i blueprintów, przeciąganie w układzie ręcznym, otwieranie węzła, jasny i ciemny motyw oraz początkowe dopasowanie widoku działają jak dotąd.`,
  },
  {
    version: "2.51.0",
    date: "2026-12-05",
    en: `**The Entity graph opens on a readable overview, and "Show everything" works on large workspaces.** In a large workspace the Entity graph used to open on a "Large graph" panel, because entities with no parent (users, orphans and whole flat blueprints) kept the top-level view over 300 nodes. Those entities are now folded under one group node per blueprint, labelled with the blueprint's name and how many entities it holds, so the graph opens on a handful of nodes (about 20 at 10,000 entities) and a group's chevron shows its entities when you want them. A group is only an overview: you cannot open it, drag it or right-click it, and it is never saved with your layout. **Show everything** also works again from about 1,000 entities, where it used to end with "The graph layout did not finish": it now lays out the selected hierarchy as a tree (so it draws no blueprint frames there, and a workspace with no hierarchy comes out as one long column), while every relation and ownership edge is still drawn. If a graph is still too large to lay out, you are told so and offered **Show top level**. Nothing changes for graphs of up to 300 nodes, or on the Graph page.`,
    pl: `**Graf encji otwiera się czytelnym przeglądem, a „Pokaż wszystko” działa w dużych przestrzeniach roboczych.** W dużej przestrzeni roboczej graf encji otwierał się dotąd na panelu „Duży graf”, bo encje bez rodzica (użytkownicy/użytkowniczki, osierocone encje i całe płaskie blueprinty) utrzymywały widok najwyższego poziomu powyżej 300 węzłów. Takie encje są teraz zwinięte pod jednym węzłem grupy na blueprint, opisanym nazwą blueprintu i liczbą encji, więc graf otwiera się na kilku węzłach (około 20 przy 10 000 encji), a strzałka grupy pokazuje jej encje, gdy ich potrzebujesz. Grupa to tylko przegląd: nie można jej otworzyć, przeciągnąć ani kliknąć prawym przyciskiem i nigdy nie jest zapisywana w układzie. **Pokaż wszystko** znów działa od około 1000 encji, gdzie wcześniej kończyło się komunikatem „Układanie grafu nie zostało ukończone”: układa teraz wybraną hierarchię jako drzewo (nie rysuje wtedy ramek blueprintów, a przestrzeń bez hierarchii wychodzi jako jedna długa kolumna), a każda relacja i krawędź własności nadal jest rysowana. Jeśli graf jest nadal zbyt duży do ułożenia, zobaczysz o tym informację i przycisk **Pokaż najwyższy poziom**. Nic się nie zmienia dla grafów do 300 węzłów ani na stronie Graf.`,
  },
  {
    version: "2.50.0",
    date: "2026-12-05",
    en: `**The entity editor opens without loading every possible target.** Creating or editing an entity used to fetch every entity its relation, team and user pickers could point to before the form was ready, which took seconds at 10,000 entities. Now the editor opens at once, and a picker loads its matches only when you open it: it shows the first 50 and says so ("First 50 of N — type to search"), and as you type it searches on the server, so any entity is one search away, however many there are. A value already chosen shows its identifier until a search result carries its full name. The same pickers appear in bulk change and load the same way. Nothing else changes in how Toadie looks.`,
    pl: `**Edytor encji otwiera się bez wczytywania wszystkich możliwych celów.** Tworzenie lub edycja encji pobierały dotąd wszystkie encje, na które mogły wskazywać pola relacji, zespołu i użytkownika, zanim formularz był gotowy, co przy 10 000 encji trwało kilka sekund. Teraz edytor otwiera się od razu, a pole wyboru wczytuje pasujące pozycje dopiero po otwarciu go: pokazuje pierwsze 50 i informuje o tym („Pierwsze 50 z N — wpisz, aby wyszukać”), a podczas pisania wyszukuje na serwerze, więc każda encja jest o jedno wyszukiwanie dalej, niezależnie od tego, ile ich jest. Już wybrana wartość pokazuje swój identyfikator, dopóki jakiś wynik wyszukiwania nie zawiera jej pełnej nazwy. Te same pola wyboru występują w zmianie zbiorczej i wczytują się tak samo. Poza tym wygląd Toadie się nie zmienia.`,
  },
  {
    version: "2.49.0",
    date: "2026-12-04",
    en: `**Heavy views share one copy of the workspace.** The Entity graph, the Entity hierarchy, the Ontology Errors report, entity queries and ADR conformance used to load and decode the whole workspace for every request. Toadie now keeps one decoded copy per version of the ontology and all of them read it; a change to an entity, a blueprint or a hierarchy is visible to the very next read. With 10,000 entities many more people can open these views at once without waiting, and the unfiltered Entity graph is answered from a prepared response. For administrators: the telemetry panel (Pressure) shows how much of the read memory budget the shared copy holds. For operators: ENTITY_SHARED_WORKSPACE=false restores the previous behaviour.`,
    pl: `**Ciężkie widoki współdzielą jedną kopię przestrzeni roboczej.** Graf encji, hierarchia encji, raport błędów ontologii, zapytania o encje i zgodność z ADR-ami dotąd wczytywały i dekodowały całą przestrzeń roboczą przy każdym żądaniu. Toadie trzyma teraz jedną zdekodowaną kopię na wersję ontologii i wszystkie te widoki z niej czytają; zmiana encji, blueprintu lub hierarchii jest widoczna już przy następnym odczycie. Przy 10 000 encji znacznie więcej osób może jednocześnie otworzyć te widoki bez czekania, a graf encji bez filtrów jest zwracany z przygotowanej odpowiedzi. Dla administratorów/administratorek: panel telemetrii (Obciążenie) pokazuje, ile budżetu pamięci odczytów zajmuje wspólna kopia. Dla operatorów/operatorek: ENTITY_SHARED_WORKSPACE=false przywraca dotychczasowe zachowanie.`,
  },
  {
    version: "2.48.0",
    date: "2026-12-04",
    en: `**Busy moments wait instead of failing.** When several people open the Entity graph, the Entity hierarchy, the Ontology Errors report or the Entities list at the same moment on a large workspace, Toadie now waits up to three seconds for the earlier requests to finish instead of asking you to try again at once. The same goes for entity queries when four are already running. AI assistants and integrations connected over GraphQL or MCP, and Hammurabi's scope preview, wait up to two seconds. For administrators: the telemetry panel shows how many reads had to wait. For operators: ENTITY_READ_WAIT_MILLIS (default 3000, 0 restores the old behaviour) and INTEGRATION_READ_WAIT_MILLIS (default 2000, at most 2000) set the waits.`,
    pl: `**W chwilach dużego ruchu Toadie czeka zamiast odmawiać.** Gdy kilka osób jednocześnie otwiera graf encji, hierarchię encji, raport błędów ontologii lub listę encji w dużej przestrzeni roboczej, Toadie czeka teraz do trzech sekund, aż wcześniejsze żądania się zakończą, zamiast od razu prosić o ponowienie próby. To samo dotyczy zapytań o encje, gdy działają już cztery. Asystenci AI i integracje połączone przez GraphQL lub MCP oraz podgląd zakresu w Hammurabim czekają do dwóch sekund. Dla administratorów/administratorek: panel telemetrii pokazuje, ile odczytów musiało czekać. Dla operatorów/operatorek: ENTITY_READ_WAIT_MILLIS (domyślnie 3000, 0 przywraca dotychczasowe zachowanie) i INTEGRATION_READ_WAIT_MILLIS (domyślnie 2000, najwyżej 2000) ustawiają czas oczekiwania.`,
  },
  {
    version: "2.47.0",
    date: "2026-12-04",
    en: `**Large workspaces stay readable.** The Entity graph, the Entity hierarchy, the Ontology Errors report and entity queries now need about a third of the memory per request they needed before. A workspace whose entities carry many or long properties no longer stops showing them at around 7,000 entities: such a workspace now opens at the full 10,000-entity limit. With typical entities, more people can open the graph or the Errors report at the same moment before anyone is asked to try again. The Backstage export and queries that compare entity properties keep the previous budget. Nothing changes in how Toadie looks.`,
    pl: `**Duże przestrzenie robocze pozostają czytelne.** Graf encji, hierarchia encji, raport błędów ontologii i zapytania o encje potrzebują teraz na każde żądanie około jednej trzeciej pamięci, której potrzebowały wcześniej. Przestrzeń robocza z encjami o wielu lub długich właściwościach nie przestaje ich pokazywać w okolicach 7000 encji: taka przestrzeń otwiera się teraz aż do pełnego limitu 10 000 encji. Przy typowych encjach więcej osób może jednocześnie otworzyć graf lub raport błędów, zanim ktokolwiek zostanie poproszony o ponowienie próby. Eksport do Backstage i zapytania porównujące właściwości encji korzystają z dotychczasowego budżetu. Wygląd Toadie się nie zmienia.`,
  },
  {
    version: "2.46.0",
    date: "2026-12-04",
    en: `**Checks on the Errors report, review history and cleaner bulk changes.** An administrator can now mark up to ten public saved queries as checks: every entity a check finds shows up on the Ontology Errors report under the check's name, so a consistency rule such as "every API adoption has its consuming relation" becomes a list of things to fix. A check is tied to the text the administrator reviewed: if its owner renames it or changes its text, the mark is removed. In the Rules section, a rule's earlier reviews now include those written before the entity left and re-entered the rule's scope, and those of an entity that was deleted and re-created with the same identifier, each labelled; a new Result history button lists every result a CI runner reported, with discounted results marked. Bulk change can now clear a property or relation the blueprint no longer declares, offered under "No longer declared" in its field list; such a clear is refused only if it would add a new problem to the entity. AI assistants connected over MCP can now read an entity's change history and make bulk changes, always with a preview first. Adding or removing many values at once is faster and capped at 1,000 items. For operators: this release adds two database migrations (V60–V61).`,
    pl: `**Sprawdzenia w raporcie błędów, historia przeglądów i czystsze zmiany zbiorcze.** Administrator lub administratorka może teraz oznaczyć do dziesięciu publicznych zapisanych zapytań jako sprawdzenia: każda encja znaleziona przez sprawdzenie pojawia się w raporcie błędów ontologii pod nazwą sprawdzenia, więc reguła spójności, np. "każde przyjęcie API ma swoją relację użycia", staje się listą rzeczy do poprawienia. Sprawdzenie jest powiązane z tekstem, który administrator lub administratorka przejrzał(a): jeśli właściciel zmieni jego nazwę lub tekst, oznaczenie zostaje zdjęte. W sekcji Reguły wcześniejsze przeglądy reguły obejmują teraz także te zapisane, zanim encja opuściła zakres reguły i do niego wróciła, oraz te dotyczące encji usuniętej i utworzonej ponownie z tym samym identyfikatorem, każdy z oznaczeniem; nowy przycisk Historia wyników pokazuje każdy wynik zgłoszony przez runner CI, z oznaczeniem wyników pominiętych. Zmiana zbiorcza może teraz wyczyścić właściwość lub relację, której blueprint już nie deklaruje, dostępną w grupie "Już niezadeklarowane" listy pól; takie czyszczenie jest odrzucane tylko wtedy, gdy dodałoby encji nowy problem. Asystenci AI połączeni przez MCP mogą teraz czytać historię zmian encji i wykonywać zmiany zbiorcze, zawsze najpierw z podglądem. Dodawanie lub usuwanie wielu wartości naraz jest szybsze i ograniczone do 1000 elementów. Dla administratorów/administratorek: to wydanie dodaje dwie migracje bazy danych (V60–V61).`,
  },
  {
    version: "2.45.0",
    date: "2026-12-04",
    en: `**ADR conformance, hardened.** An administrator can now limit each runner's Report key to the check ids it runs: the key's other checks are refused, so a leaked CI secret can no longer read or report any other check. Keys created before this release keep working for every check and show an Unrestricted badge on Integration clients until an administrator binds them; a new Report key must name at least one check id. An administrator can also discount a Report key's results, for example after revoking a leaked key: its results stop counting toward any status, the affected records show "Discounted result ignored" and become due again, and counting them again restores them. Revoking a Report key offers the same choice. A rule that got stuck because Hammurabi once sent a much higher revision can now be reset by an administrator from the rule's page, so Hammurabi's next push applies again. A runner may now name an entity by its Toadie id, which survives renames and repository changes (the runner kit gains --entity-id), and a repository address written in SSH form (git@github.com:acme/app.git) or with http:// now matches the same entity as its https:// form. Rule names, instructions and links that contain invisible text-direction characters are now refused, as review notes and waivers already were. Opening the Attest dialog no longer downloads the whole rule document every time, and that download now counts toward the server's read budget. Elsewhere, the team filter and the entity import now compare identifiers containing letters such as a Greek final sigma or a dotted capital I exactly the way the database does, so two such identifiers are never confused with each other. For operators: this release adds three database migrations (V57–V59).`,
    pl: `**Zgodność z ADR, wzmocniona.** Administrator lub administratorka może teraz ograniczyć klucz Raport każdego runnera do identyfikatorów sprawdzeń, które ten runner wykonuje: pozostałe sprawdzenia są dla klucza odrzucane, więc wyciek sekretu z CI nie pozwala już czytać ani zgłaszać żadnego innego sprawdzenia. Klucze utworzone przed tym wydaniem działają nadal dla każdego sprawdzenia i mają odznakę Bez ograniczeń na stronie Klienci integracyjni, dopóki administrator lub administratorka ich nie powiąże; nowy klucz Raport musi wskazać co najmniej jeden identyfikator sprawdzenia. Można też pominąć wyniki klucza Raport, na przykład po unieważnieniu klucza, który wyciekł: jego wyniki przestają wpływać na jakikolwiek status, dotknięte rekordy pokazują „Pominięty wynik nie jest uwzględniany” i znów czekają na sprawdzenie, a ponowne uwzględnienie wyników je przywraca. Unieważnienie klucza Raport oferuje ten sam wybór. Regułę, która utknęła, bo Hammurabi wysłał kiedyś znacznie wyższą rewizję, administrator lub administratorka może teraz zresetować ze strony reguły, więc następne przesłanie z Hammurabi znów zostaje zastosowane. Runner może teraz wskazać encję jej identyfikatorem liczbowym w Toadie, który przetrwa zmianę nazwy i adresu repozytorium (zestaw runnera zyskuje --entity-id), a adres repozytorium zapisany w formie SSH (git@github.com:acme/app.git) lub z http:// pasuje teraz do tej samej encji co jego forma https://. Nazwy, instrukcje i linki reguł zawierające niewidoczne znaki kierunku tekstu są teraz odrzucane, tak jak już były notatki z przeglądów i zwolnienia. Otwarcie okna Poświadcz nie pobiera już za każdym razem całego dokumentu reguły, a to pobranie wlicza się teraz do budżetu odczytów serwera. Poza tym filtr zespołu i import encji porównują teraz identyfikatory zawierające litery takie jak grecka końcowa sigma czy wielkie I z kropką dokładnie tak jak baza danych, więc dwa takie identyfikatory nigdy nie są ze sobą mylone. Dla administratorów/administratorek: to wydanie dodaje trzy migracje bazy danych (V57–V59).`,
  },
  {
    version: "2.44.1",
    date: "2026-12-02",
    en: `**Java update.** Toadie now builds, tests and runs its server on Temurin 21.0.13.1, Adoptium's November respin of the October Java update. Nothing changes in how Toadie looks or behaves.`,
    pl: `**Aktualizacja Javy.** Toadie kompiluje, testuje i uruchamia serwer na Temurin 21.0.13.1, listopadowym wydaniu poprawkowym październikowej aktualizacji Javy od Adoptium. Wygląd i działanie Toadie się nie zmieniają.`,
  },
  {
    version: "2.44.0",
    date: "2026-12-02",
    en: `**Entity pages and shareable links.** Every entity now has its own read-only page: its properties, computed ones included, its relations as links to the related entities' pages, its team, its source and last sync, any findings, the Rules section while ADR conformance is on, and its history. Edit opens the editor as before. The page's address is built from the blueprint and the entity's identifier, for example /entities/service/payments-api, so a link survives deleting and re-importing the entity and points to the same entity on another Toadie instance. Copy link, on the page and in the menus of the Entities list, the Entity graph and the Entity hierarchy, puts that address on the clipboard: paste it anywhere, and whoever opens it lands on the entity, signing in first when needed. Clicking an entity in the Entities list, the Entity graph, the Entity hierarchy, a rule's records or the search palette now opens this page instead of the editor; older links ending in /edit keep opening the editor. A link follows the identifier, so renaming an entity changes its link. An identifier that contains a slash gets a longer address of the form /entities/view?blueprint=…&identifier=…. For integrations: GET /api/v1/entities accepts an exact, case-insensitive identifier filter.`,
    pl: `**Strony encji i linki do udostępniania.** Każda encja ma teraz własną stronę tylko do odczytu: jej właściwości, także obliczone, relacje jako linki do stron powiązanych encji, zespół, źródło i ostatnią synchronizację, ustalenia, sekcję Reguły, gdy zgodność z ADR jest włączona, oraz historię. Edytuj otwiera edytor jak dotychczas. Adres strony powstaje z blueprintu i identyfikatora encji, na przykład /entities/service/payments-api, więc link przetrwa usunięcie i ponowny import encji i wskazuje tę samą encję w innej instancji Toadie. Skopiuj link, na stronie oraz w menu listy Encje, grafu encji i hierarchii encji, umieszcza ten adres w schowku: wklej go gdziekolwiek, a każda osoba, która go otworzy, trafi na encję, w razie potrzeby po zalogowaniu. Kliknięcie encji na liście Encje, w grafie encji, w hierarchii encji, w rekordach reguły lub w palecie wyszukiwania otwiera teraz tę stronę zamiast edytora; starsze linki zakończone na /edit nadal otwierają edytor. Link podąża za identyfikatorem, więc zmiana identyfikatora encji zmienia jej link. Identyfikator zawierający ukośnik dostaje dłuższy adres w postaci /entities/view?blueprint=…&identifier=…. Dla integracji: GET /api/v1/entities przyjmuje dokładny filtr identifier, niewrażliwy na wielkość liter.`,
  },
  {
    version: "2.43.0",
    date: "2026-12-02",
    en: `**ADR conformance, smoother.** A manual rule's review instructions now appear in the Attest dialog as formatted text — headings, lists, emphasis, code and links — instead of one plain block. Because the text comes from another application, it is shown with strict limits: no embedded HTML, links only to web addresses (each opening in a new tab with its site shown), and images appear as a link and are never loaded. Editing an entity or a blueprint now updates conformance within seconds instead of at the next scheduled check, so a newly added repository address or an entity entering a rule's scope shows up almost at once. Large workspaces with many rules are checked in fair turns, so one slow rule can no longer hold up the others, and a rule whose scope keeps failing is retried less and less often until it is fixed. For AI agents, the MCP server gains a \`list_rules\` tool that lists the ADR rules Toadie knows about. Signing in with SSO no longer fails with a server error when the browser sends a garbled sign-in cookie: it is treated like any other invalid attempt.`,
    pl: `**Zgodność z ADR, sprawniej.** Instrukcje przeglądu reguły ręcznej są teraz pokazywane w oknie potwierdzenia jako sformatowany tekst — nagłówki, listy, wyróżnienia, kod i odnośniki — zamiast jednego zwykłego bloku. Ponieważ tekst pochodzi z innej aplikacji, jest wyświetlany z surowymi ograniczeniami: bez osadzonego HTML, odnośniki tylko do adresów WWW (każdy otwiera się w nowej karcie z widoczną nazwą witryny), a obrazy pojawiają się jako odnośnik i nigdy nie są wczytywane. Edycja encji lub schematu aktualizuje teraz zgodność w ciągu kilku sekund zamiast przy następnym zaplanowanym sprawdzeniu, więc nowo dodany adres repozytorium albo encja wchodząca w zakres reguły pojawia się niemal od razu. Duże przestrzenie robocze z wieloma regułami są sprawdzane po kolei i sprawiedliwie, więc jedna wolna reguła nie wstrzymuje już pozostałych, a reguła, której zakres stale zawodzi, jest ponawiana coraz rzadziej, dopóki nie zostanie poprawiona. Dla agentów AI serwer MCP zyskuje narzędzie \`list_rules\`, które wyświetla reguły ADR znane Toadie. Logowanie przez SSO nie kończy się już błędem serwera, gdy przeglądarka wyśle zniekształcone ciasteczko logowania: jest ono traktowane jak każda inna nieprawidłowa próba.`,
  },
  {
    version: "2.42.2",
    date: "2026-12-02",
    en: `**Hardening.** A compressed request body is now held to the same 10 MiB limit as any other once it is unpacked, only one layer of compression is accepted, and a broken or truncated compressed upload now gets a plain "could not be read" error instead of a server error. The machine-to-machine API (GraphQL, MCP and the conformance endpoints) no longer accepts compressed requests at all. Every JSON request is now checked for absurd nesting or an enormous number of values before it is read in full and is refused with a clear error, whatever its address, and a JSON body in an encoding other than UTF-8 is refused. One consequence: a request body may hold at most 200,000 values in total (and 128 levels), so a very large import is now refused as a whole, with a message naming the limit, instead of being processed; split it into several requests. Likewise an entity nested more than about 125 levels deep (stored before this release, or through the MCP import tool) can no longer be saved or re-imported through the web API. A number such as 1e999, which cannot be stored, is now refused with a clear error in entity properties, bulk changes, blueprint definitions and graph layouts, and a sum or average that overflows is left blank instead of making the whole entity fail to load. Fetching a source reference now also refuses addresses that point at a private or reserved network in disguise: IPv4 addresses written in IPv6 form (mapped, compatible or translated), the 6to4 and Teredo tunnel ranges, the local NAT64 prefix, and the IPv4 ranges 0.0.0.0/8 and 240.0.0.0/4. Paths written with a doubled slash or percent-encoded letters now get the same security headers, cache rules and checks as the plain path. Behind the scenes, the telemetry and logging settings moved off options that the instrumentation libraries are retiring; the same data is recorded.`,
    pl: `**Wzmocnienia.** Skompresowane ciało żądania po rozpakowaniu podlega teraz temu samemu limitowi 10 MiB co każde inne, akceptowana jest tylko jedna warstwa kompresji, a uszkodzony lub ucięty skompresowany plik kończy się teraz zwykłym komunikatem „nie można odczytać” zamiast błędu serwera. Interfejs maszynowy (GraphQL, MCP i punkty końcowe zgodności) w ogóle nie przyjmuje już skompresowanych żądań. Każde żądanie JSON jest teraz sprawdzane pod kątem absurdalnie głębokiego zagnieżdżenia lub ogromnej liczby wartości, zanim zostanie wczytane w całości, i jest odrzucane z czytelnym błędem, niezależnie od adresu, a ciało JSON w kodowaniu innym niż UTF-8 jest odrzucane. Jedna z konsekwencji: ciało żądania może zawierać łącznie najwyżej 200 000 wartości (i 128 poziomów), więc bardzo duży import jest teraz odrzucany w całości, z komunikatem wskazującym limit, zamiast być przetwarzany; należy podzielić go na kilka żądań. Podobnie encja zagnieżdżona głębiej niż około 125 poziomów (zapisana przed tym wydaniem lub przez narzędzie importu MCP) nie może już być zapisana ani ponownie zaimportowana przez interfejs webowy. Liczba taka jak 1e999, której nie da się zapisać, jest teraz odrzucana z czytelnym błędem we właściwościach encji, zmianach zbiorczych, definicjach schematów i układach grafu, a suma lub średnia, która się przepełnia, jest pozostawiana pusta, zamiast sprawiać, że cała encja przestaje się wczytywać. Pobieranie odwołania do źródła odrzuca też adresy, które w przebraniu wskazują sieć prywatną lub zarezerwowaną: adresy IPv4 zapisane w postaci IPv6 (mapowane, zgodne lub tłumaczone), zakresy tuneli 6to4 i Teredo, lokalny prefiks NAT64 oraz zakresy IPv4 0.0.0.0/8 i 240.0.0.0/4. Ścieżki zapisane z podwójnym ukośnikiem lub zakodowanymi procentowo literami dostają teraz te same nagłówki bezpieczeństwa, reguły pamięci podręcznej i kontrole co zwykła ścieżka. Od strony technicznej ustawienia telemetrii i logowania przeszły z opcji, które biblioteki instrumentacji wycofują; rejestrowane są te same dane.`,
  },
  {
    version: "2.42.1",
    date: "2026-12-01",
    en: `**ADR conformance fixes.** A runner's result is now matched to an entity by its identifier exactly the way waivers, overrides and the MCP lookup already match it, so entities whose names contain non-Latin letters, such as a Greek capital sigma at the end of a word, are found and never confused with another entity whose name is spelled almost the same way. An entity that leaves a rule's scope and comes back reuses its empty record instead of adding a new one each time, so a rule that is switched on and off no longer grows the database; a record that already holds a result stays in the history, as before. The background reconciler now carries on after a fatal error, such as running out of memory, instead of stopping until the server is restarted. The Open ADR link now shows the host it points to. In the runner kit, report.sh refuses to downgrade an https address to plain http.`,
    pl: `**Poprawki zgodności z ADR.** Wynik zgłoszony przez runner jest teraz dopasowywany do encji po identyfikatorze dokładnie tak, jak robią to zwolnienia, nadpisania i wyszukiwanie przez MCP, więc encje, których nazwy zawierają litery spoza alfabetu łacińskiego, na przykład grecką wielką sigmę na końcu wyrazu, są znajdowane i nigdy nie są mylone z inną encją o niemal identycznej pisowni nazwy. Encja, która opuszcza zakres reguły i do niego wraca, używa ponownie swojego pustego rekordu zamiast dodawać nowy za każdym razem, więc reguła włączana i wyłączana nie powiększa już bazy danych; rekord, który ma już wynik, zostaje w historii jak dotychczas. Uzgadniacz działający w tle kontynuuje teraz pracę po błędzie krytycznym, takim jak brak pamięci, zamiast zatrzymywać się do ponownego uruchomienia serwera. Link Otwórz ADR pokazuje teraz host, na który prowadzi. W zestawie dla runnera report.sh nie zamienia adresu https na zwykły http.`,
  },
  {
    version: "2.42.0",
    date: "2026-12-01",
    en: `**ADR conformance, phase 4: waivers and overrides.** A waiver that Hammurabi approves for an entity is now mirrored in Toadie: while it is in force the entity shows Exempt in its Rules section and on the rule's page, with the last exempt day, how many days are left, the reason, who approved it and a link to the waiver. An Exempt entity is left out of the runner's due checks unless someone presses Request re-check, and it goes back to its own status the day after its last exempt day, or as soon as Hammurabi stops sending it. Per-entity overrides are honoured too: one entity can be reviewed by hand under an automated rule, or checked under its own check id, review cadence or freshness window, and the Attest dialog shows that entity's own instructions. Overrides that Toadie already held take effect with this release, without a new push. The rule page gains a Mode column, an Overrides count and two links, In scope and Violations, that open the Entity graph on exactly those entities. The entity query language reads two new fields, $rules and $violations (WHERE 'ADR-0042' IN s.$violations); a rule's own scope query cannot use them. Two new MCP read tools, rules_for_entity and rule_summary, are available while conformance is enabled. For operators: this release adds a database migration (V55), and rolling back to 2.41.x afterwards is not supported. Still off by default, behind CONFORMANCE_ENABLED.`,
    pl: `**Zgodność z ADR, faza 4: zwolnienia i nadpisania.** Toadie odwzorowuje teraz zwolnienie, które Hammurabi zatwierdza dla encji: dopóki obowiązuje, encja ma status Zwolniona w sekcji Reguły i na stronie reguły, wraz z ostatnim dniem zwolnienia, liczbą pozostałych dni, powodem, informacją, kto je zatwierdził, i linkiem do zwolnienia. Zwolniona encja nie trafia na listę sprawdzeń do wykonania przez runner, chyba że ktoś naciśnie Poproś o ponowne sprawdzenie, a dzień po ostatnim dniu zwolnienia albo gdy tylko Hammurabi przestanie je przysyłać, wraca do własnego statusu. Toadie uwzględnia też nadpisania dla pojedynczych encji: jedną encję można przeglądać ręcznie przy regule automatycznej albo sprawdzać z własnym identyfikatorem sprawdzenia, cyklem przeglądów lub okresem aktualności, a okno Poświadcz pokazuje instrukcję tej encji. Nadpisania, które Toadie już przechowywało, zaczynają działać wraz z tym wydaniem, bez ponownego przesyłania. Strona reguły zyskuje kolumnę Tryb, liczbę Nadpisań i dwa linki, W zakresie i Naruszenia, które otwierają graf encji dokładnie na tych encjach. Język zapytań o encje czyta dwa nowe pola, $rules i $violations (WHERE 'ADR-0042' IN s.$violations); zapytanie zakresu samej reguły nie może ich używać. Dwa nowe narzędzia MCP tylko do odczytu, rules_for_entity i rule_summary, są dostępne, gdy zgodność jest włączona. Dla administratorów/administratorek: to wydanie dodaje migrację bazy danych (V55), a Toadie nie obsługuje powrotu do wersji 2.41.x po jej wykonaniu. Domyślnie wyłączone, za flagą CONFORMANCE_ENABLED.`,
  },
  {
    version: "2.41.0",
    date: "2026-11-30",
    en: `**ADR conformance, phase 3: automated checks.** A rule that Hammurabi marks as automated now gets its results from a CI runner. The runner polls Toadie for the entities that are due a check and reports Passed, Failed or Check error for each, using a new Report scope for integration clients (an administrator creates one per runner on Integration clients; the key is shown once). A Passed result makes an entity Compliant and a Failed one Non-compliant, but only for the rule's freshness window: once it has passed without a new result the entity turns Stale. A Check error means the check itself could not run, so it never makes an entity Compliant or Non-compliant and never replaces an older Passed or Failed result. Each row in an entity's Rules section shows the newest result, who reported it, the runner's message, an evidence link and "Fresh until" or "Stale since"; an entity never checked says "Not checked yet". Anyone signed in can press Request re-check on an automated rule, which adds the entity to the runner's next list of due checks; Toadie never calls the runner itself. A small kit in tools/conformance-report/ (a shell script and a GitHub Action) reports a result in one step. Report keys have a per-key limit on rows a minute and a day (CONFORMANCE_RESULT_ROWS_PER_MINUTE, CONFORMANCE_RESULT_ROWS_PER_DAY). Still off by default, behind CONFORMANCE_ENABLED.`,
    pl: `**Zgodność z ADR, faza 3: sprawdzenia automatyczne.** Regułę, którą Hammurabi oznaczy jako automatyczną, obsługuje teraz runner w CI, który dostarcza jej wyniki. Runner pyta Toadie o encje czekające na sprawdzenie i zgłasza dla każdej Zaliczono, Nie zaliczono lub Błąd sprawdzenia, uwierzytelniając się nowym zakresem Raport klientów integracyjnych (administrator lub administratorka tworzy po jednym na każdy runner na stronie Klienci integracyjni; klucz jest pokazywany tylko raz). Wynik Zaliczono czyni encję Zgodną, a Nie zaliczono Niezgodną, ale tylko na okres aktualności wyznaczony przez regułę: gdy upłynie bez nowego wyniku, encja staje się Nieaktualna. Błąd sprawdzenia oznacza, że samego sprawdzenia nie dało się wykonać, więc nigdy nie czyni encji Zgodną ani Niezgodną i nigdy nie zastępuje starszego wyniku Zaliczono lub Nie zaliczono. Każdy wiersz w sekcji Reguły encji pokazuje najnowszy wynik, kto go zgłosił, komunikat runnera, link do dowodu oraz „Aktualne do” albo „Nieaktualne od”; encja, której jeszcze nie sprawdzano, ma napis „Jeszcze nie sprawdzano”. Każda zalogowana osoba może nacisnąć Poproś o ponowne sprawdzenie przy regule automatycznej, co dodaje encję do następnej listy sprawdzeń do wykonania, o którą zapyta runner; Toadie samo nigdy nie wywołuje runnera. Niewielki zestaw w tools/conformance-report/ (skrypt powłoki i akcja GitHub Action) zgłasza wynik jednym krokiem. Klucze Raport mają limit wierszy na minutę i na dobę dla każdego klucza (CONFORMANCE_RESULT_ROWS_PER_MINUTE, CONFORMANCE_RESULT_ROWS_PER_DAY). Domyślnie wyłączone, za flagą CONFORMANCE_ENABLED.`,
  },
  {
    version: "2.40.0",
    date: "2026-11-29",
    en: `**ADR conformance, phase 2: manual reviews.** A rule that Hammurabi marks as a manual review can now be attested in Toadie. In an entity's Rules section, Attest opens a dialog with the rule's instructions: pick Passes or Fails, write what you checked, and optionally add an evidence link. Evidence must be a plain https address; it is shown by its host and never fetched. A passing review makes the entity Compliant, a failing one Non-compliant, and once the rule's review cadence has passed without a new review it turns Stale. Every row says when the next review is due ("Review due in N days"), and the dialog lists the earlier reviews of that entity, so the Conformance page and the rule's drill-down show the same review column. Anyone signed in may record a review; each person is limited to a number per minute (CONFORMANCE_ATTESTATIONS_PER_MINUTE, 30 by default). For administrators: when the rule registry is full, the integration push now says so with a distinct error instead of a generic one. Still off by default, behind CONFORMANCE_ENABLED.`,
    pl: `**Zgodność z ADR, faza 2: przeglądy ręczne.** Regułę, którą Hammurabi oznaczy jako przegląd ręczny, można teraz poświadczyć w Toadie. W sekcji Reguły encji przycisk Poświadcz otwiera okno z instrukcją reguły: wybierz Zaliczone lub Niezaliczone, opisz, co sprawdzono, i opcjonalnie dodaj link do dowodu. Dowód musi być zwykłym adresem https; jest pokazywany jako host i nigdy nie jest pobierany. Zaliczony przegląd czyni encję Zgodną, niezaliczony Niezgodną, a gdy od ostatniego przeglądu upłynie okres wyznaczony przez regułę, encja staje się Nieaktualna. Każdy wiersz podaje termin następnego przeglądu („Przegląd za N dni”), a okno wylicza wcześniejsze przeglądy tej encji, więc strona Zgodność z ADR i szczegóły reguły pokazują tę samą kolumnę Przegląd. Przegląd może zapisać każda zalogowana osoba; na osobę obowiązuje limit na minutę (CONFORMANCE_ATTESTATIONS_PER_MINUTE, domyślnie 30). Dla administratorów/administratorek: gdy rejestr reguł jest pełny, wysyłanie przez integrację zgłasza to teraz osobnym błędem zamiast ogólnego. Domyślnie wyłączone, za flagą CONFORMANCE_ENABLED.`,
  },
  {
    version: "2.39.0",
    date: "2026-11-29",
    en: `**ADR conformance, phase 1: which entities does a decision apply to?** Hammurabi, the architecture decision tool, can now push each ADR to Toadie as a rule: a scope query written in the entity query language (which entities the decision concerns) plus how it is enforced and an optional comply-by date. Toadie previews a scope before it is saved, mirrors the rule, and a background reconciler keeps a record for every entity that is in scope, re-checking as the workspace changes. A new Conformance page in the Ontology section lists the rules and drills into one: how many entities are in scope, counts by status and team, and the entities themselves. The entity editor gains a read-only Rules section showing every ADR that applies to it, as Adopting while the comply-by date is ahead and Unknown otherwise; results, waivers and attestations arrive in later releases. The Errors report adds scope-health rows for a rule whose query no longer validates, matches nothing, or shrank sharply. Hammurabi authenticates with a new Rules scope for integration clients. Off by default: an administrator turns it on with CONFORMANCE_ENABLED next to the machine API.`,
    pl: `**Zgodność z ADR, faza 1: do których encji odnosi się decyzja?** Hammurabi, narzędzie do decyzji architektonicznych, może teraz przesyłać do Toadie każdy ADR jako regułę: zapytanie zakresu zapisane w języku zapytań o encje (których encji dotyczy decyzja), sposób egzekwowania i opcjonalny termin zgodności. Toadie pokazuje podgląd zakresu przed zapisem, odwzorowuje regułę, a działający w tle uzgadniacz utrzymuje rekord dla każdej encji objętej zakresem i sprawdza go ponownie, gdy zmienia się przestrzeń robocza. Nowa strona Zgodność z ADR w sekcji Ontologia wylicza reguły i pozwala wejść w szczegóły jednej z nich: ile encji obejmuje zakres, liczby według statusu i zespołu oraz same encje. Edytor encji zyskuje sekcję Reguły tylko do odczytu, pokazującą każdy ADR, który jej dotyczy: jako Wdrażana, dopóki termin zgodności jest przed nami, a w przeciwnym razie jako Nieznana; wyniki, zwolnienia i poświadczenia pojawią się w kolejnych wydaniach. Raport błędów dodaje wiersze kondycji zakresu dla reguły, której zapytanie przestało być poprawne, nic nie dopasowuje albo gwałtownie się skurczyło. Hammurabi uwierzytelnia się nowym zakresem Reguły klientów integracyjnych. Domyślnie wyłączone: administrator/administratorka włącza je zmienną CONFORMANCE_ENABLED obok API maszynowego.`,
  },
  {
    version: "2.38.0",
    date: "2026-11-17",
    en: `**Change one field across many entities at once.** A new Bulk change button on Entities, Entity graph and Entity hierarchy opens a view of one blueprint's entities in its hierarchy, with a checkbox on every row; ticking a parent selects every entity of that blueprint beneath it. Pick a property, a relation or the owning team, then set it, clear it, or add or remove list items. Before anything is saved you see a preview of every entity: what will change from what to what, what already has that value, and what cannot be changed and why. Applying saves each entity on its own with the usual checks and its own History entry ("updated by a bulk change"); an entity someone edited after the preview is skipped, never overwritten. Up to 200 entities per change.`,
    pl: `**Zmiana jednego pola w wielu encjach naraz.** Nowy przycisk Zmiana zbiorcza w widokach Encje, Graf encji i Hierarchia encji otwiera widok encji jednego blueprintu w jego hierarchii, z polem wyboru przy każdym wierszu; zaznaczenie rodzica wybiera wszystkie encje tego blueprintu pod nim. Wybierz właściwość, relację lub zespół-właściciela, a następnie ustaw wartość, wyczyść ją albo dodaj lub usuń elementy listy. Zanim cokolwiek zostanie zapisane, zobaczysz podgląd każdej encji: co zmieni się z czego na co, co już ma tę wartość i czego nie da się zmienić, z podaniem powodu. Zastosowanie zapisuje każdą encję osobno, ze zwykłymi kontrolami i własnym wpisem w Historii („zaktualizowano zmianą zbiorczą”); encja zmieniona przez kogoś po podglądzie jest pomijana, nigdy nadpisywana. Do 200 encji w jednej zmianie.`,
  },
  {
    version: "2.37.0",
    date: "2026-11-16",
    en: `**Every entity keeps its history.** The entity editor gains a History section that lists every change to the entity: who made it, when, and which fields changed, with each value's old and new state (Title: Storefront Web → Storefront Web (shop)) and the items a list gained or lost. Edits, imports, MCP writes and syncs from the source are all recorded; renaming an entity also records the change on every entity that referred to it, naming the rename that caused it. Writes by an integration client carry its name. Document text (Markdown, YAML, proto) and inline API definitions are recorded only as the fact that they changed, never their content, and a save that changes nothing records nothing. History starts with this release: an older entity shows when it was created and that earlier changes were not recorded.`,
    pl: `**Każda encja ma swoją historię.** Edytor encji zyskuje sekcję Historia, która pokazuje każdą zmianę encji: kto ją wprowadził, kiedy i które pola się zmieniły, wraz z poprzednią i nową wartością (Tytuł: Storefront Web → Storefront Web (shop)) oraz elementami dodanymi do listy lub z niej usuniętymi. Zapisywane są edycje, importy, zapisy przez MCP i synchronizacje ze źródła; zmiana identyfikatora encji zapisuje też zmianę w każdej encji, która się do niej odwoływała, z informacją, która zmiana nazwy ją spowodowała. Zapisy klienta integracyjnego są podpisane jego nazwą. Tekst dokumentów (Markdown, YAML, proto) i osadzone definicje API są zapisywane tylko jako fakt zmiany, nigdy ich treść, a zapis, który niczego nie zmienia, nie trafia do historii. Historia zaczyna się od tego wydania: starsza encja pokazuje, kiedy ją utworzono, i że wcześniejszych zmian nie zapisano.`,
  },
  {
    version: "2.36.1",
    date: "2026-11-16",
    en: `**Java security update.** Toadie now builds, tests and runs its server on Temurin 21.0.13, the October Java update, and its runtime image carries Ubuntu's fixed apt package (CVE-2026-109518). Nothing changes in how Toadie looks or behaves.`,
    pl: `**Aktualizacja bezpieczeństwa Javy.** Toadie kompiluje, testuje i uruchamia serwer na Temurin 21.0.13, październikowej aktualizacji Javy, a jego obraz uruchomieniowy zawiera poprawiony pakiet apt z Ubuntu (CVE-2026-109518). Wygląd i działanie Toadie się nie zmieniają.`,
  },
  {
    version: "2.36.0",
    date: "2026-10-31",
    en: `**Find the missing link.** The entity query language gains the existential predicate: WHERE NOT EXISTS { (s)<-[:consumer]-(:api_adoption)-[:api]->(a) } keeps a match only when no such pattern exists, and EXISTS { … } works the other way round. The block must reuse a variable the query already bound, may carry its own WHERE, and runs under the same two-second budget as the rest of the query. Four new sample saved queries use it to cross-check declared adoptions against the consumes relations in both directions; the sample now carries two retiring declarations whose consumer no longer lists the API or dataset, so each query shows something. EXISTS is now a reserved word, so a variable can no longer be named exists; put the name in backticks to keep using it.`,
    pl: `**Znajdź brakujące ogniwo.** Język zapytań o encje zyskuje predykat egzystencjalny: WHERE NOT EXISTS { (s)<-[:consumer]-(:api_adoption)-[:api]->(a) } zostawia dopasowanie tylko wtedy, gdy taki wzorzec nie istnieje, a EXISTS { … } działa odwrotnie. Blok musi użyć zmiennej związanej już w zapytaniu, może mieć własne WHERE i działa w tym samym dwusekundowym budżecie co reszta zapytania. Cztery nowe przykładowe zapisane zapytania sprawdzają nim spójność zadeklarowanych adopcji z relacjami consumes w obie strony; przykładowe dane mają teraz dwie wycofywane deklaracje, których konsument nie wymienia już danego API ani zbioru danych, więc każde zapytanie coś pokazuje. EXISTS jest teraz słowem zastrzeżonym, więc zmienna nie może już nazywać się exists; ujmij nazwę w odwrotne apostrofy, aby dalej jej używać.`,
  },
  {
    version: "2.35.0",
    date: "2026-10-31",
    en: `**The commerce/payments sample ontology, revised.** Teams carry a Teams channel instead of Slack; systems are typed on a six-value taxonomy (value-creation, shared-service, integration, data-and-reporting, infrastructure-and-platform, external) and the Backstage System type list is re-seeded to match, so a System file still typed product or capability shows a soft finding until it is edited; products are payment or non-payment; APIs no longer store an inline definition (the Backstage export writes a placeholder); services get an on-call link beside their cron schedule; adoptions declare a contract version; and every sample blueprint ships with fill-in tiers, aligned so that one property has one tier everywhere. A domain's critical-systems count now includes its sub-domains, a new saved query finds workloads running outside their cluster's environment, and in the Backstage world the Resource kind moves to tier 2.`,
    pl: `**Przykładowa ontologia commerce/payments po rewizji.** Zespoły mają kanał Teams zamiast Slacka; systemy są typowane sześciowartościową taksonomią (value-creation, shared-service, integration, data-and-reporting, infrastructure-and-platform, external), a lista typów System w świecie Backstage została zasiana tak samo, więc plik System nadal typowany product lub capability pokazuje miękkie ostrzeżenie, dopóki ktoś go nie poprawi; produkty są płatnicze lub niepłatnicze; API nie przechowują już definicji inline (eksport do Backstage zapisuje zastępczy tekst); usługi dostają link do grafiku dyżurów obok harmonogramu cron; adopcje deklarują wersję kontraktu; a każdy przykładowy blueprint ma priorytety wypełniania, uzgodnione tak, by ta sama właściwość miała wszędzie ten sam poziom. Licznik krytycznych systemów domeny obejmuje teraz jej poddomeny, nowe zapisane zapytanie znajduje workloady działające poza środowiskiem swojego klastra, a w świecie Backstage rodzaj Resource przechodzi na poziom 2.`,
  },
  {
    version: "2.34.2",
    date: "2026-10-30",
    en: `**One Java build throughout.** Toadie now builds, tests and runs its server on the same Temurin 21.0.12.1 Java build; until now only the runtime image used it. Nothing changes in how Toadie looks or behaves.`,
    pl: `**Jedno wydanie Javy od budowania po uruchomienie.** Toadie kompiluje, testuje i uruchamia serwer na tym samym wydaniu Javy Temurin 21.0.12.1; dotąd korzystał z niego tylko obraz uruchomieniowy. Wygląd i działanie Toadie się nie zmieniają.`,
  },
  {
    version: "2.34.1",
    date: "2026-10-29",
    en: `**Tighter sign-in input checks.** The email-code and Okta sign-in steps now refuse values longer than any code the server hands out, before doing any work with them. Signing in works exactly as before. The container image also moves to a rebuilt Java runtime base that carries the latest Ubuntu security fix (Brotli).`,
    pl: `**Ściślejsza kontrola danych logowania.** Kroki logowania kodem z e-maila i przez Okta odrzucają teraz wartości dłuższe niż jakikolwiek kod wydawany przez serwer, zanim cokolwiek z nimi zrobią. Logowanie działa tak samo jak wcześniej. Obraz kontenera przechodzi też na przebudowany obraz bazowy środowiska Java z najnowszą poprawką bezpieczeństwa Ubuntu (Brotli).`,
  },
  {
    version: "2.34.0",
    date: "2026-10-28",
    en: `**Signing out ends the Okta session too.** After an Okta sign-in, Sign out also signs you out of Okta, so the next "Sign in with Okta" asks who you are instead of letting you straight back in. Password sign-ins are unchanged. Operators register the app's sign-in page as a sign-out redirect URI in Okta.`,
    pl: `**Wylogowanie kończy też sesję Okta.** Po zalogowaniu przez Okta przycisk Wyloguj wylogowuje także z Okta, więc następne „Zaloguj przez Okta” pyta, kim jesteś, zamiast od razu wpuszczać. Logowanie hasłem działa bez zmian. Administratorzy/administratorki rejestrują w Okta stronę logowania aplikacji jako adres przekierowania po wylogowaniu.`,
  },
  {
    version: "2.33.0",
    date: "2026-10-28",
    en: `**Unlink an Okta identity.** Administrators can unlink a user's Okta sign-in from the Users list: the user is signed out everywhere, and their next Okta sign-in links the account again by email. This moves an account to a new Okta identity, and also re-admits an Okta identity whose account was deleted. An administrator or MFA-enabled account without a password needs one set first.`,
    pl: `**Odłączanie tożsamości Okta.** Administratorzy/administratorki mogą odłączyć logowanie przez Okta od konta na liście Użytkowników: osoba zostaje wylogowana ze wszystkich sesji, a jej następne logowanie przez Okta ponownie łączy konto po adresie e-mail. Pozwala to przenieść konto na nową tożsamość Okta, a także ponownie dopuścić tożsamość Okta, której konto usunięto. Konto administratora/administratorki lub konto z MFA bez hasła wymaga najpierw ustawienia hasła.`,
  },
  {
    version: "2.32.5",
    date: "2026-10-28",
    en: `**Sign-in internals, consolidated.** Under the hood only: the stores behind email codes and Okta sign-in now share one tested building block, which prepares the ground for running more than one server.`,
    pl: `**Uporządkowane mechanizmy logowania.** Tylko pod maską: magazyny kodów e-mail i logowania przez Okta korzystają teraz z jednego przetestowanego elementu, co przygotowuje grunt pod uruchamianie więcej niż jednego serwera.`,
  },
  {
    version: "2.32.4",
    date: "2026-10-28",
    en: `**Pinned container images.** The demo stack's PostgreSQL and Mailpit, the Kubernetes PostgreSQL and the test identity provider now run exact image builds, kept current by Dependabot. The bundled PostgreSQL moves from 18.4 to 18.6.`,
    pl: `**Przypięte obrazy kontenerów.** PostgreSQL i Mailpit w stosie demo, PostgreSQL w Kubernetes oraz testowy dostawca tożsamości działają teraz na dokładnie określonych buildach obrazów, aktualizowanych przez Dependabota. Dołączony PostgreSQL przechodzi z wersji 18.4 na 18.6.`,
  },
  {
    version: "2.32.3",
    date: "2026-10-27",
    en: `**Check-up upkeep, part three.** Under the hood only: the blueprint editor's form logic is split into smaller modules, the build pins every GitHub Action to an exact commit, and the docs explain what happens to running requests when the app shuts down.`,
    pl: `**Porządki po przeglądzie, część trzecia.** Tylko pod maską: logika formularza edytora blueprintów jest podzielona na mniejsze moduły, build przypina każdą akcję GitHub do konkretnego commita, a dokumentacja wyjaśnia, co dzieje się z trwającymi żądaniami, gdy aplikacja się zamyka.`,
  },
  {
    version: "2.32.2",
    date: "2026-10-27",
    en: `**Check-up upkeep, part two.** The Users list marks accounts without a password, the theme switch is announced to screen readers, the bundled PostgreSQL runs as a non-root user on Kubernetes, and duplicate SSO identities or integration keys get a clear error message.`,
    pl: `**Porządki po przeglądzie, część druga.** Lista użytkowników oznacza konta bez hasła, przełącznik motywu jest odczytywany czytnikom ekranu, dołączony PostgreSQL działa w Kubernetes jako użytkownik bez uprawnień roota, a zduplikowane tożsamości SSO i klucze integracji dostają czytelny komunikat o błędzie.`,
  },
  {
    version: "2.32.1",
    date: "2026-10-27",
    en: `**Check-up upkeep.** From the October check-up: the container's own health check now really checks the database, a stricter test pins the security policy, and the docs say how to keep administrator access when Okta is unavailable.`,
    pl: `**Porządki po przeglądzie.** Po październikowym przeglądzie: własna kontrola stanu kontenera naprawdę sprawdza teraz bazę danych, ostrzejszy test przypina politykę bezpieczeństwa, a dokumentacja podpowiada, jak zachować dostęp administratora, gdy Okta jest niedostępna.`,
  },
  {
    version: "2.32.0",
    date: "2026-10-27",
    en: `**Sign in with Okta.** Toadie can now sign you in through Okta (any OpenID Connect provider). It is off by default; an administrator turns it on with \`SSO_ENABLED\`. The sign-in page leads with “Sign in with Okta” and keeps the password form. Your first Okta sign-in creates your account, or links it to an existing one with the same email — except administrator accounts and accounts with email MFA, which keep signing in with their password. Accounts created through Okta have no password, so *Change password* is hidden for them, and the Users list marks SSO accounts with a badge.`,
    pl: `**Logowanie przez Okta.** Toadie potrafi teraz zalogować Cię przez Okta (lub innego dostawcę OpenID Connect). Funkcja jest domyślnie wyłączona; administrator włącza ją zmienną \`SSO_ENABLED\`. Strona logowania zaczyna się od przycisku „Zaloguj przez Okta” i nadal zawiera formularz z hasłem. Pierwsze logowanie przez Okta tworzy Twoje konto albo łączy je z istniejącym kontem o tym samym adresie e-mail — z wyjątkiem kont administratorskich i kont z uwierzytelnianiem e-mailem (MFA), które nadal logują się hasłem. Konta utworzone przez Okta nie mają hasła, więc pozycja *Zmiana hasła* jest dla nich ukryta, a lista użytkowników oznacza konta SSO plakietką.`,
  },
  {
    version: "2.31.1",
    date: "2026-10-27",
    en: `**Blueprint sync ignores another empty section.** *Sync from source* no longer reports a difference when the repository copy of a blueprint leaves out an empty list of required properties, or an empty property list. Empty and missing now count as the same here too, so the dialog says the blueprint is in sync.`,
    pl: `**Synchronizacja blueprintu pomija kolejną pustą sekcję.** *Synchronizuj ze źródłem* nie zgłasza już różnicy, gdy kopia blueprintu w repozytorium pomija pustą listę wymaganych właściwości albo pustą listę właściwości. Tu również puste i brakujące sekcje są traktowane jednakowo, więc okno informuje, że blueprint jest zsynchronizowany.`,
  },
  {
    version: "2.31.0",
    date: "2026-10-27",
    en: `**API definition URLs now travel to Backstage and back.** The default conversion mapping writes an API's *Definition* URL as Backstage's \`backstage.io/definition-at-location\` annotation (\`url:<address>\`), and a Backstage import fills the URL back in; the annotation key is now registered for APIs. The inline definition is carried as before. Two things to know: a workspace keeps its stored mapping until you replace it (for the demo, run \`mapping/load.sh --delete\` and then \`mapping/load.sh\`), and once it is replaced the mapping manages that annotation, so exporting over an existing catalog file replaces or removes it, and importing an older Backstage file that lacks it, with merging on, clears the stored URL. Export to Backstage first if your catalog files predate this release.`,
    pl: `**Adresy URL definicji API trafiają teraz do Backstage i z powrotem.** Domyślne mapowanie konwersji zapisuje adres URL *Definicji* API jako adnotację Backstage \`backstage.io/definition-at-location\` (\`url:<adres>\`), a import z Backstage odtwarza ten adres; klucz adnotacji jest teraz zarejestrowany dla API. Definicja wbudowana jest przenoszona jak dotąd. Warto wiedzieć dwie rzeczy: obszar roboczy zachowuje zapisane mapowanie, dopóki go nie zastąpisz (w demo uruchom \`mapping/load.sh --delete\`, a potem \`mapping/load.sh\`), a po zastąpieniu mapowanie zarządza tą adnotacją, więc eksport do istniejącego pliku katalogu ją zastępuje lub usuwa, a import starszego pliku Backstage bez niej przy włączonym scalaniu czyści zapisany adres. Jeśli Twoje pliki katalogu powstały przed tym wydaniem, najpierw wykonaj eksport do Backstage.`,
  },
  {
    version: "2.30.1",
    date: "2026-10-27",
    en: `**Blueprint sync no longer reports a difference that isn't there.** After a blueprint was synced from its repository copy, reopening *Sync from source* still showed a difference and kept *Overwrite stored copy* enabled whenever the copy left out empty relations, mirror, calculation or aggregation sections. Empty and missing sections now count as the same, so the dialog says the blueprint is in sync.`,
    pl: `**Synchronizacja blueprintu nie zgłasza już nieistniejącej różnicy.** Po zsynchronizowaniu blueprintu z kopią w repozytorium ponowne otwarcie *Synchronizuj ze źródłem* nadal pokazywało różnicę i pozostawiało włączone *Nadpisz zapisaną kopię*, gdy kopia pomijała puste sekcje relacji, odbić, obliczeń lub agregacji. Puste i brakujące sekcje są teraz traktowane jednakowo, więc okno informuje, że blueprint jest zsynchronizowany.`,
  },
  {
    version: "2.30.0",
    date: "2026-10-27",
    en: `**APIs and datasets in the commerce-payments demo now link to their contract in Covenant.** Covenant is Toadie's companion contract-management app. Every API and dataset in the demo gets a new computed *Covenant contract* property, a link that opens whatever contract or contracts Covenant has linked to that entity. Toadie stores nothing about those contracts; it only builds the address. An administrator changes the Covenant address for a deployment by editing the property's calculation in the API or Dataset blueprint.`,
    pl: `**API i zbiory danych w demo commerce-payments prowadzą teraz do swojego kontraktu w Covenant.** Covenant to aplikacja towarzysząca Toadie, służąca do zarządzania kontraktami API i danych. Każde API i każdy zbiór danych w demo ma nową obliczaną właściwość *Covenant contract*, czyli link, który otwiera kontrakt lub kontrakty powiązane z tą encją w Covenant. Toadie nie przechowuje żadnych danych o tych kontraktach, tylko buduje adres. Administratorzy/ki zmieniają adres Covenant dla danego wdrożenia, edytując obliczenie tej właściwości w blueprincie API lub Dataset.`,
  },
  {
    version: "2.29.0",
    date: "2026-10-27",
    en: `**Conversion imports no longer overwrite changes made meanwhile.** When you import a Backstage catalog into Port, or create catalog files with Export to Backstage, the confirmation now imports exactly the preview you checked instead of converting again. If an entity or catalog file was edited, created or removed after the preview was made, that row is reported as "Changed meanwhile" and left as it is, and the rest of the batch goes ahead. Convert again to pick up the latest data. Export to Backstage now also links each entity to its existing catalog file when merging is off.`,
    pl: `**Importy z konwersji nie nadpisują już zmian wprowadzonych w międzyczasie.** Gdy importujesz katalog Backstage do Port albo tworzysz pliki katalogu przez Eksport do Backstage, potwierdzenie importuje teraz dokładnie sprawdzony podgląd, zamiast konwertować ponownie. Jeśli encja lub plik katalogu zostały zmienione, utworzone lub usunięte po przygotowaniu podglądu, ten wiersz jest zgłaszany jako „Zmienione w międzyczasie” i pozostaje bez zmian, a reszta partii jest importowana. Aby uwzględnić najnowsze dane, przekonwertuj ponownie. Eksport do Backstage łączy teraz także każdą encję z jej istniejącym plikiem katalogu, gdy scalanie jest wyłączone.`,
  },
  {
    version: "2.28.1",
    date: "2026-10-26",
    en: `**Denied requests no longer record search text in the audit log.** When a request is refused for lack of permission, the audit log now records only the page address, not the search terms or filters that came with it, such as an email address typed into the Users filter.`,
    pl: `**Odrzucone żądania nie zapisują już tekstu wyszukiwania w dzienniku audytu.** Gdy żądanie zostaje odrzucone z braku uprawnień, dziennik audytu zapisuje teraz tylko adres strony, bez towarzyszących mu wyszukiwanych fraz ani filtrów, takich jak adres e-mail wpisany w filtr Użytkowników.`,
  },
  {
    version: "2.28.0",
    date: "2026-10-26",
    en: `**Telemetry panel.** Administrators can open a telemetry panel beside any page, in both worlds, from the account menu or the command palette. It shows Toadie's own vital signs, with the current figures refreshed every minute: Memory (the working set as a share of the container limit, marked High from 80 % and Critical from 90 %), Workspace (the size of the database and of each group of tables, and how many catalog files, history events, blueprints, entities, mappings, lenses and saved queries it holds), Pressure (how busy the read budget, entity queries, calculations, outbound fetches and the integration API are, and whether anything was refused), Requests (counts, typical and slow response times, and errors overall and for the heaviest operations, such as graphs, imports and the integration API) and JVM (processor, threads, garbage collection and database connections). Each section has a 24-hour, 7-day or 90-day trend chart, and every chart's figures can be shown as a table. Toadie samples itself every five minutes and keeps the detail for 7 days and hourly figures for 90 days.`,
    pl: `**Panel telemetrii.** Administratorzy mogą otworzyć panel telemetrii obok dowolnej strony, w obu światach, z menu konta lub z palety poleceń. Pokazuje on parametry życiowe samego Toadie, a bieżące wartości odświeża co minutę: Pamięć (working set jako część limitu kontenera, oznaczony jako Wysoki od 80 % i Krytyczny od 90 %), Obszar roboczy (rozmiar bazy danych i każdej grupy tabel oraz liczbę plików katalogu, zdarzeń historii, blueprintów, encji, mapowań, soczewek i zapisanych zapytań), Obciążenie (jak zajęte są budżet odczytów, zapytania o encje, obliczenia, pobrania zewnętrzne i API integracji oraz czy coś zostało odrzucone), Żądania (liczby, typowe i wolne czasy odpowiedzi oraz błędy łącznie i dla najcięższych operacji, takich jak grafy, importy i API integracji) i JVM (procesor, wątki, odśmiecanie pamięci i połączenia z bazą danych). Każda sekcja ma wykres trendu z 24 godzin, 7 dni lub 90 dni, a wartości z każdego wykresu można wyświetlić jako tabelę. Toadie próbkuje się co pięć minut i przechowuje szczegóły przez 7 dni, a dane godzinowe przez 90 dni.`,
  },
  {
    version: "2.27.0",
    date: "2026-10-26",
    en: `**Convert between Port and Backstage.** Three new pages in the Port world's Ontology section complete the two-way conversion. *Conversion mappings* lists the stored mappings and their health; administrators create and edit them, with every problem pointed out in place. *Export to Backstage* turns the entities you select into Backstage catalog files — preview them, download the YAML, or create and update the catalog files after a dry run, without losing labels, tags, links or references the mapping does not manage. The *Import* page gains a Backstage catalog source: paste, upload or fetch a catalog-info.yaml, preview the conversion, and import it into Port after a confirmation that converts again at the last moment, so existing Port data the mapping does not cover is kept.`,
    pl: `**Konwersja między Port a Backstage.** Trzy nowe strony w sekcji Ontologia świata Port domykają dwukierunkową konwersję. *Mapowania konwersji* wymieniają zapisane mapowania i ich stan; administratorzy je tworzą i edytują, a każdy problem jest wskazany na miejscu. *Eksport do Backstage* zamienia wybrane encje w pliki katalogu Backstage — można je obejrzeć, pobrać YAML albo utworzyć i zaktualizować pliki katalogu po próbnym przebiegu, bez utraty etykiet, tagów, linków czy odwołań, którymi mapowanie nie zarządza. Strona *Import* zyskuje źródło katalogu Backstage: wklej, wgraj lub pobierz catalog-info.yaml, obejrzyj konwersję i zaimportuj ją do Port po potwierdzeniu, które w ostatniej chwili konwertuje ponownie, więc istniejące dane Port, których mapowanie nie obejmuje, zostają zachowane.`,
  },
  {
    version: "2.26.0",
    date: "2026-10-26",
    en: `**Import Backstage catalog files as Port entities.** A stored conversion mapping can now turn Backstage catalog files into Port entities, ready for the entity import: references to entities that cannot be found are dropped and reported rather than failing the import, and merging over existing entities never removes data that Backstage cannot express — extra teams, icons, relations or properties the mapping does not manage, or links and tags it cannot carry. The page to run conversions from follows in a later release.`,
    pl: `**Import plików katalogu Backstage jako encji Port.** Zapisane mapowanie konwersji może teraz zamieniać pliki katalogu Backstage w encje Port gotowe do importu encji: odwołania do encji, których nie da się znaleźć, są pomijane i zgłaszane zamiast przerywać import, a scalanie z istniejącymi encjami nigdy nie usuwa danych, których Backstage nie potrafi wyrazić — dodatkowych zespołów, ikon, relacji ani właściwości, którymi mapowanie nie zarządza, ani linków i tagów, których nie da się przenieść. Strona do uruchamiania konwersji pojawi się w późniejszym wydaniu.`,
  },
  {
    version: "2.25.0",
    date: "2026-10-26",
    en: `**Export Port entities as Backstage catalog files.** A stored conversion mapping can now turn Port entities into Backstage catalog files: the result shows, per entity, the catalog file it becomes and anything that could not be carried over, and it can be merged with the catalog files you already have without losing labels, tags, links or references the mapping does not manage. The commerce-payments Backstage demo is now generated from the Port demo this way and has grown to 42 files. The page to run this from follows in a later release.`,
    pl: `**Eksport encji Port jako plików katalogu Backstage.** Zapisane mapowanie konwersji może teraz zamieniać encje Port w pliki katalogu Backstage: wynik pokazuje dla każdej encji plik katalogu, którym się staje, oraz wszystko, czego nie dało się przenieść, i można go scalić z istniejącymi plikami katalogu bez utraty etykiet, tagów, linków czy odwołań, którymi mapowanie nie zarządza. Demo Backstage commerce-payments jest teraz generowane w ten sposób z demo Port i rozrosło się do 42 plików. Strona do uruchamiania eksportu pojawi się w późniejszym wydaniu.`,
  },
  {
    version: "2.24.0",
    date: "2026-10-26",
    en: `**Conversion mappings (groundwork).** Administrators can now store mapping documents that describe how Port blueprints correspond to Backstage kinds — which property becomes which label, tag, annotation or field, and which relations become references. Toadie checks every mapping against the current blueprints and registries, and the Port Errors report lists any mapping a later change has broken. The commerce-payments demo ships a ready-made mapping. Converting entities and catalog files with it follows in a later release.`,
    pl: `**Mapowania konwersji (podstawy).** Administratorzy mogą teraz zapisywać dokumenty mapowania, które opisują, jak blueprinty Port odpowiadają rodzajom Backstage — która właściwość staje się którą etykietą, tagiem, adnotacją lub polem, a które relacje stają się odwołaniami. Toadie sprawdza każde mapowanie względem bieżących blueprintów i rejestrów, a raport Błędy Port wymienia mapowania zepsute przez późniejszą zmianę. Demo commerce-payments zawiera gotowe mapowanie. Konwersja encji i plików katalogu z jego użyciem pojawi się w późniejszym wydaniu.`,
  },
  {
    version: "2.23.0",
    date: "2026-10-26",
    en: `**Re-import updates existing files.** The Import files page has a new "Replace existing files" switch: when it is on, a file whose kind, namespace and name already exist is updated in place instead of being reported as a conflict, with its change recorded in the file's History. Files that already match are reported as unchanged. A batch imported from a URL re-stamps each file's source reference as synced.`,
    pl: `**Ponowny import aktualizuje istniejące pliki.** Strona Importu plików ma nowy przełącznik „Zastąp istniejące pliki”: gdy jest włączony, plik o tym samym rodzaju, przestrzeni nazw i nazwie jest aktualizowany w miejscu zamiast zgłaszania konfliktu, a zmiana trafia do Historii pliku. Pliki, które już się zgadzają, są zgłaszane jako niezmienione. Partia zaimportowana z adresu URL oznacza źródło każdego pliku jako zsynchronizowane.`,
  },
  {
    version: "2.22.1",
    date: "2026-10-26",
    en: `**Import checks match the import.** When an import batch carries a source address, the Check step on the Import files and Ontology import pages now rejects an invalid address exactly as the import itself would, instead of reporting the batch as fine and failing only on Import.`,
    pl: `**Sprawdzenie importu zgadza się z importem.** Gdy partia importu ma adres źródła, krok Sprawdź na stronach Importu plików i Importu ontologii odrzuca teraz nieprawidłowy adres dokładnie tak, jak zrobiłby to sam import, zamiast zgłaszać partię jako poprawną i kończyć się błędem dopiero przy imporcie.`,
  },
  {
    version: "2.22.0",
    date: "2026-10-25",
    en: `**Very large graphs open on their top level.** When the Graph or Entity graph page would show more than 300 nodes and the graph has a hierarchy, it now opens folded to its top level, fitted whole on screen, instead of asking first: a 1,000-entity graph opens in about a second. Leave the top-level view (the button beside its badge) to choose Show everything. Both graph pages can also zoom out further than before.`,
    pl: `**Bardzo duże grafy otwierają się na najwyższym poziomie.** Gdy strona Graf lub Graf encji pokazałaby ponad 300 węzłów, a graf ma hierarchię, otwiera się teraz zwinięta do najwyższego poziomu i w całości mieści się na ekranie, zamiast najpierw pytać: graf z 1000 encji otwiera się w około sekundę. Opuść widok najwyższego poziomu (przycisk obok jego plakietki), aby wybrać Pokaż wszystko. Obie strony grafów pozwalają też oddalać widok bardziej niż dotąd.`,
  },
  {
    version: "2.21.5",
    date: "2026-10-25",
    en: `**Updated server runtime.** The Toadie server image now runs on the Temurin 21.0.12.1 Java runtime, whose system libraries carry the latest security fixes for curl and OpenSSL, and it builds for both Intel/AMD and ARM servers. Every change is now checked for fixable high-severity vulnerabilities in the image before it ships.`,
    pl: `**Zaktualizowane środowisko serwera.** Obraz serwera Toadie działa teraz na środowisku Java Temurin 21.0.12.1, którego biblioteki systemowe zawierają najnowsze poprawki bezpieczeństwa dla curl i OpenSSL, i jest budowany zarówno dla serwerów Intel/AMD, jak i ARM. Każda zmiana jest teraz sprawdzana pod kątem możliwych do usunięcia poważnych podatności w obrazie, zanim zostanie wydana.`,
  },
  {
    version: "2.21.4",
    date: "2026-10-25",
    en: `**A database that freezes mid-request no longer ties up a connection.** If the database stops answering while a request is already waiting on it, Toadie now gives up after 45 seconds, reports an error and replaces the connection, instead of holding it until the database recovers. A save that times out this way may still be applied once the database answers again; reload before retrying.`,
    pl: `**Baza danych zawieszona w trakcie żądania nie blokuje już połączenia.** Jeśli baza danych przestaje odpowiadać, gdy żądanie już na nią czeka, Toadie po 45 sekundach rezygnuje, zgłasza błąd i zastępuje połączenie, zamiast trzymać je do czasu, aż baza wróci. Zapis przerwany w ten sposób może jednak zostać zastosowany, gdy baza znów odpowie; przed ponowną próbą odśwież stronę.`,
  },
  {
    version: "2.21.3",
    date: "2026-10-25",
    en: `**Very large graphs open faster.** When you show more than 300 nodes on the Graph or Entity graph page, only the nodes on screen are drawn, so "Show everything" on a 1,000-node graph blocks the page for about a third less time and uses noticeably less memory. Panning and zooming bring the rest into view as before.`,
    pl: `**Bardzo duże grafy otwierają się szybciej.** Gdy na stronie Graf lub Graf encji widać ponad 300 węzłów, rysowane są tylko węzły na ekranie, więc „Pokaż wszystko” na grafie z 1000 węzłów blokuje stronę o około jedną trzecią krócej i zużywa wyraźnie mniej pamięci. Przesuwanie i powiększanie pokazuje resztę tak jak dotąd.`,
  },
  {
    version: "2.21.2",
    date: "2026-10-25",
    en: `**A fresh deployment starts cleanly.** On a new Kubernetes deployment Toadie now waits for its database to finish starting instead of restarting until it is ready. A wrong database password is now reported after about a minute rather than at once.`,
    pl: `**Nowe wdrożenie startuje bez restartów.** W nowym wdrożeniu Kubernetes Toadie czeka teraz, aż baza danych zakończy uruchamianie, zamiast restartować się, dopóki nie będzie gotowa. Błędne hasło do bazy danych jest teraz zgłaszane po około minucie, a nie od razu.`,
  },
  {
    version: "2.21.1",
    date: "2026-10-25",
    en: `**Fewer database round trips.** Toadie no longer re-sends the database statement time limit before every query when it is already in place, so a typical page load makes 20–27% fewer database calls and answers slightly faster, more so when the database is on another machine.`,
    pl: `**Mniej odwołań do bazy danych.** Toadie nie wysyła już ponownie limitu czasu polecenia przed każdym zapytaniem, gdy limit jest już ustawiony, więc typowe załadowanie strony wykonuje o 20–27% mniej wywołań bazy danych i odpowiada nieco szybciej, tym bardziej gdy baza działa na innej maszynie.`,
  },
  {
    version: "2.21.0",
    date: "2026-10-25",
    en: `**Sample saved queries for the Port demo.** The commerce-payments demo now ships eight public saved queries — who consumes which API or dataset, adoptions being migrated or retired, products and the systems behind them, dataset ownership and lineage, and the PCI-DSS, DORA and banking-outsourcing scopes — loaded with a third script after the blueprints and entities, and ready to pick on the Entity graph and Entity hierarchy.`,
    pl: `**Przykładowe zapisane zapytania dla demo Port.** Demo commerce-payments zawiera teraz osiem publicznych zapisanych zapytań — kto korzysta z którego API lub zbioru danych, adopcje w trakcie migracji lub wycofywania, produkty i dostarczające je systemy, własność i pochodzenie zbiorów danych oraz zakresy PCI-DSS, DORA i outsourcingu bankowego — ładowanych trzecim skryptem po blueprintach i encjach i gotowych do wyboru na Grafie encji i w Hierarchii encji.`,
  },
  {
    version: "2.20.3",
    date: "2026-10-25",
    en: `**More memory headroom under heavy load.** The server's memory allocator now keeps fewer idle memory pools, so under many simultaneous large reads Toadie peaks about 100 MiB lower and stays well inside its container's limit, with no change in speed.`,
    pl: `**Więcej zapasu pamięci pod dużym obciążeniem.** Alokator pamięci serwera utrzymuje teraz mniej bezczynnych pul pamięci, więc przy wielu jednoczesnych dużych odczytach Toadie zużywa w szczycie około 100 MiB mniej i mieści się z zapasem w limicie kontenera, bez zmiany szybkości.`,
  },
  {
    version: "2.20.2",
    date: "2026-10-25",
    en: `**A stalled database no longer leaves pages loading.** When the database stops answering, Toadie now reports an error within about 20 seconds instead of waiting indefinitely, and recovers by itself once the database answers again; a connection the database dropped is replaced before a request uses it. A database statement is now stopped after 30 seconds. Error logs no longer include database messages or request query strings.`,
    pl: `**Zawieszona baza danych nie zostawia już stron w ładowaniu.** Gdy baza danych przestaje odpowiadać, Toadie zgłasza błąd w ciągu około 20 sekund zamiast czekać bez końca i sam wraca do pracy, gdy baza znów odpowiada; połączenie zerwane przez bazę jest zastępowane, zanim użyje go żądanie. Pojedyncze polecenie bazy danych jest teraz przerywane po 30 sekundach. Dzienniki błędów nie zawierają już komunikatów bazy danych ani parametrów zapytań w adresach żądań.`,
  },
  {
    version: "2.20.1",
    date: "2026-10-25",
    en: `**Long lists stay quick.** The Hierarchy, Entity hierarchy and both Errors pages now draw only the rows on screen once a list passes 300 rows, so a 10,000-row workspace opens and scrolls without pauses; the Errors tables keep their column headers in view while you scroll. On narrow screens both hierarchies now indent deeper levels less, so deep trees fit a phone.`,
    pl: `**Długie listy działają szybko.** Strony Hierarchia, Hierarchia encji oraz obie strony Błędy rysują teraz tylko wiersze widoczne na ekranie, gdy lista przekracza 300 wierszy, więc przestrzeń robocza z 10 000 wierszy otwiera się i przewija bez przestojów; tabele błędów zachowują nagłówki kolumn w widoku podczas przewijania. Na wąskich ekranach obie hierarchie mniej wcinają głębsze poziomy, więc głębokie drzewa mieszczą się na telefonie.`,
  },
  {
    version: "2.20.0",
    date: "2026-10-25",
    en: `**Large graphs no longer freeze the page.** The Graph and Entity graph pages now lay out in the background, so the page stays responsive while a big graph is arranged, and a faster layout method arranges a 1,000-entity graph in seconds instead of minutes — automatic layouts may look slightly different once. A selection of more than 300 nodes opens on a choice: show only the top level, show everything, or narrow the view with filters. A layout save that hits the limit on stored positions now says so.`,
    pl: `**Duże grafy nie zawieszają już strony.** Strony Graf i Graf encji układają węzły w tle, więc strona reaguje, gdy duży graf jest porządkowany, a szybsza metoda układania porządkuje graf z 1000 encji w kilka sekund zamiast minut — automatyczne układy mogą jednorazowo wyglądać nieco inaczej. Wybór obejmujący ponad 300 węzłów otwiera się od wyboru: pokaż tylko najwyższy poziom, pokaż wszystko albo zawęź widok filtrami. Zapis układu, który przekracza limit zapisanych pozycji, teraz to komunikuje.`,
  },
  {
    version: "2.19.0",
    date: "2026-10-25",
    en: `**Steadier under very large workspaces.** When several people open the Graph, Hierarchy or Errors views of a very large workspace at once, Toadie now admits as many of those reads as fit in memory and asks the others to retry a moment later — instead of refusing all of them or running out of memory; the browser retries such a refusal by itself. The Backstage catalog's graph, errors and export reads now share the same memory budget as the Port ontology's.`,
    pl: `**Stabilniej przy bardzo dużych przestrzeniach roboczych.** Gdy kilka osób naraz otwiera widoki Graf, Hierarchia lub Błędy bardzo dużej przestrzeni roboczej, Toadie wpuszcza tyle z tych odczytów, ile mieści się w pamięci, a pozostałe prosi o ponowienie za chwilę — zamiast odrzucać wszystkie albo wyczerpywać pamięć; przeglądarka sama ponawia taką odmowę. Odczyty grafu, błędów i eksportu katalogu Backstage dzielą teraz ten sam budżet pamięci co ontologia Port.`,
  },
  {
    version: "2.18.4",
    date: "2026-10-24",
    en: `**Clearer buttons for screen readers.** The header's search button is now announced by the text it shows, the account menu button by your name, and graph nodes by what is written on them, so what you hear matches what you see. Dependencies were also updated.`,
    pl: `**Czytelniejsze przyciski dla czytników ekranu.** Przycisk wyszukiwania w nagłówku jest teraz odczytywany tekstem, który wyświetla, przycisk menu konta Twoim imieniem i nazwiskiem, a węzły grafu tym, co jest na nich napisane, więc to, co słyszysz, zgadza się z tym, co widzisz. Zaktualizowano też zależności.`,
  },
  {
    version: "2.18.3",
    date: "2026-10-14",
    en: `**Checked dependencies.** Every build now verifies each downloaded library against a recorded checksum and fails on a known high or critical vulnerability. The libraries that carried such advisories were raised to fixed versions. No change to how you use Toadie.`,
    pl: `**Sprawdzone zależności.** Każda kompilacja sprawdza teraz każdą pobraną bibliotekę z zapisaną sumą kontrolną i kończy się błędem przy znanej podatności o wysokiej lub krytycznej wadze. Biblioteki, których dotyczyły takie ostrzeżenia, podniesiono do poprawionych wersji. Sposób korzystania z Toadie się nie zmienia.`,
  },
  {
    version: "2.18.2",
    date: "2026-10-14",
    en: `**Safer sign-in checks.** When Toadie cannot reach its database to check whether your session is still valid, it now reports a server error instead of signing you out as if the session had expired. Behind a reverse proxy, the client address used for rate limiting can no longer be spoofed with an extra header line, and connection details and invalid tokens no longer reach the server log.`,
    pl: `**Bezpieczniejsze sprawdzanie sesji.** Gdy Toadie nie może połączyć się z bazą danych, aby sprawdzić, czy Twoja sesja jest nadal ważna, zgłasza teraz błąd serwera zamiast wylogowywać Cię tak, jakby sesja wygasła. Za odwrotnym proxy adresu klienta używanego do ograniczania liczby żądań nie da się już podrobić dodatkowym wierszem nagłówka, a szczegóły połączenia i nieprawidłowe tokeny nie trafiają już do logu serwera.`,
  },
  {
    version: "2.18.1",
    date: "2026-10-14",
    en: `**Steadier runtime.** Toadie's build now runs on Node 26, its container image reports its own health, OpenTelemetry telemetry is flushed cleanly when the server shuts down, and database connections are recycled after 30 minutes. No change to how you use Toadie.`,
    pl: `**Stabilniejsze środowisko uruchomieniowe.** Kompilacja Toadie działa teraz na Node 26, obraz kontenera sam raportuje swój stan zdrowia, telemetria OpenTelemetry jest poprawnie opróżniana przy zatrzymaniu serwera, a połączenia z bazą danych są odnawiane po 30 minutach. Sposób korzystania z Toadie się nie zmienia.`,
  },
  {
    version: "2.18.0",
    date: "2026-10-07",
    en: `**Tiers show what to fill in first.** An administrator can give a blueprint, each of its properties and each of its relations a tier from 1 to 4 in the blueprint editor. Tiers are only a hint and never change validation. A small numbered dot marks them on the Blueprints list, the blueprint pills, the Entity graph and hierarchy, the Entities columns and the entity editor's fields. A Focus picker on those views narrows them to tier 1, tiers 1–2 and so on. The entity editor shows how far an entity is filled in and folds the fields outside the focus. Queries can use the tiers too: \`n.$tier\` is the blueprint's tier, \`n.$fillTier\` the highest tier whose fields are all filled, and \`r.$tier\` a relation's tier.`,
    pl: `**Poziomy pokazują, co wypełnić najpierw.** Administrator/ka może nadać blueprintowi, każdej jego właściwości i każdej relacji poziom od 1 do 4 w edytorze blueprintu. Poziomy są tylko wskazówką i nigdy nie zmieniają walidacji. Mała numerowana kropka oznacza je na liście blueprintów, w pigułkach blueprintów, na grafie i w hierarchii encji, w kolumnach listy encji oraz przy polach edytora encji. Wybór zakresu w tych widokach zawęża je do poziomu 1, poziomów 1–2 i tak dalej. Edytor encji pokazuje, jak daleko encja jest wypełniona, i zwija pola spoza zakresu. Poziomów można też używać w zapytaniach: \`n.$tier\` to poziom blueprintu, \`n.$fillTier\` najwyższy poziom, którego pola są w pełni wypełnione, a \`r.$tier\` poziom relacji.`,
  },
  {
    version: "2.17.0",
    date: "2026-10-07",
    en: `**Regulatory flags join the baseline ontology.** The Port sample now records, on every service, API, resource and dataset, whether it processes personal data under GDPR, handles cardholder data under PCI DSS and falls under the outsourcing of banking activities; services also say whether they can move money or change what is charged, and whether they support a DORA critical or important function. Systems count their DORA and cash-flow services. The label registry gains the matching yes/no labels for Components, APIs and Resources, the Backstage sample carries them, and both sample users state their employment type.`,
    pl: `**Flagi regulacyjne dołączają do bazowej ontologii.** Przykład Port zapisuje teraz dla każdego serwisu, API, zasobu i zbioru danych, czy przetwarza dane osobowe w rozumieniu RODO, czy obsługuje dane kart pod PCI DSS i czy podlega outsourcingowi czynności bankowych; serwisy mówią też, czy mogą przesuwać pieniądze lub zmieniać to, co jest naliczane, oraz czy wspierają krytyczną lub istotną funkcję w rozumieniu DORA. Systemy zliczają swoje serwisy DORA i serwisy wpływające na przepływy pieniężne. Rejestr etykiet zyskuje odpowiadające etykiety tak/nie dla komponentów, API i zasobów, przykład Backstage je nosi, a oboje przykładowych użytkowników podają formę zatrudnienia.`,
  },
  {
    version: "2.16.1",
    date: "2026-10-06",
    en: `**Every data table announces its name.** Screen readers now hear which list a table holds on all fourteen table pages. Under the hood this release pins more of the documented behaviour with tests (the ontology revision counter on sync, deferred import and MCP writes; the catalog registry reader), shares the paging and audit helpers between the GraphQL and MCP adapters, and brings the reference docs, the sample MCP configuration and the API description up to date with the integration surface.`,
    pl: `**Każda tabela danych ogłasza swoją nazwę.** Czytniki ekranu słyszą teraz, jaką listę zawiera tabela, na wszystkich czternastu stronach z tabelami. Pod maską to wydanie przypina testami więcej udokumentowanych zachowań (licznik rewizji ontologii przy synchronizacji, odroczonym imporcie i zapisach MCP; czytnik rejestru katalogu), współdzieli pomocniki stronicowania i audytu między adapterami GraphQL i MCP oraz uzgadnia dokumentację referencyjną, przykładową konfigurację MCP i opis API z powierzchnią integracyjną.`,
  },
  {
    version: "2.16.0",
    date: "2026-10-06",
    en: `**The integration API resists unauthenticated floods.** Requests to the GraphQL and MCP endpoints are now authenticated before they take one of the server's integration slots, so a caller without a valid key can no longer crowd out real clients, and every client address gets its own request allowance (300 per minute by default, configurable).`,
    pl: `**API integracyjne odpiera nieuwierzytelnione zalewy żądań.** Żądania do punktów końcowych GraphQL i MCP przechodzą teraz uwierzytelnienie, zanim zajmą jeden ze slotów integracyjnych serwera, więc wywołujący bez ważnego klucza nie wypiera już prawdziwych klientów, a każdy adres klienta dostaje własny limit żądań (domyślnie 300 na minutę, konfigurowalny).`,
  },
  {
    version: "2.15.2",
    date: "2026-10-06",
    en: `**MCP requests are bounded per batch.** One JSON-RPC request may now carry at most 64 messages; a larger batch is refused before anything runs, closing a way for any integration key to exhaust the server's memory. The audit trail now also records a tool call that the request deadline cancelled.`,
    pl: `**Żądania MCP mają ograniczony rozmiar partii.** Jedno żądanie JSON-RPC może teraz zawierać najwyżej 64 wiadomości; większą partię serwer odrzuca, zanim cokolwiek się wykona, co zamyka możliwość wyczerpania pamięci serwera dowolnym kluczem integracji. Ślad audytu odnotowuje teraz także wywołanie narzędzia, które przerwał limit czasu żądania.`,
  },
  {
    version: "2.15.1",
    date: "2026-09-30",
    en: `**MCP clients can connect again.** The /integration/mcp endpoint answered every response with explicit null members, which the official TypeScript MCP client — and therefore Claude Code and Claude Desktop — rejected before the first tool call. Responses now omit unset fields, as the protocol expects.`,
    pl: `**Klienci MCP znów mogą się połączyć.** Punkt końcowy /integration/mcp zwracał każdą odpowiedź z jawnymi wartościami null, które oficjalny klient MCP w TypeScript — a więc także Claude Code i Claude Desktop — odrzucał jeszcze przed pierwszym wywołaniem narzędzia. Odpowiedzi pomijają teraz nieustawione pola, tak jak oczekuje tego protokół.`,
  },
  {
    version: "2.15.0",
    date: "2026-09-25",
    en: `**AI agents can write to the Port ontology through MCP.** A new /integration/mcp endpoint lets an agent list blueprints, read and check entities, and — with a write-scope key — create, replace and delete entities keyed by blueprint and identifier, with the same validation findings the editor shows. Integration clients now carry a read or write scope and act through their own service account, so every change is attributed to the client that made it. Existing keys stay read-only.`,
    pl: `**Agenty AI mogą zapisywać ontologię Port przez MCP.** Nowy punkt końcowy /integration/mcp pozwala agentowi listować blueprinty, czytać i sprawdzać encje, a z kluczem o zakresie zapisu — tworzyć, zastępować i usuwać encje identyfikowane przez blueprint i identyfikator, z tymi samymi ustaleniami walidacji, które pokazuje edytor. Klienci integracji mają teraz zakres odczytu lub zapisu i działają przez własne konto usługowe, więc każda zmiana jest przypisana klientowi, który ją wykonał. Istniejące klucze pozostają tylko do odczytu.`,
  },
  {
    version: "2.14.3",
    date: "2026-09-24",
    en: `**Clearer Port diagnostics and hierarchy graph.** The Errors page keeps broken saved queries visible when every blueprint is hidden. In the Entity Graph, hierarchy emphasis now follows the actual parent links for the selected hierarchy, so an unrelated relation with the same name no longer appears as a hierarchy edge.`,
    pl: `**Czytelniejsze błędy i graf hierarchii w Port.** Strona Błędy pokazuje nieprawidłowe zapisane zapytania także wtedy, gdy wszystkie blueprinty są ukryte. W Grafie encji wyróżnienie hierarchii obejmuje teraz rzeczywiste powiązania nadrzędne wybranej hierarchii, więc niezwiązana relacja o tej samej nazwie nie wygląda już jak krawędź hierarchii.`,
  },
  {
    version: "2.14.2",
    date: "2026-09-24",
    en: `**Safer Port source sync.** Blueprint and entity sync now refuse to overwrite a record when its source reference changed after the remote copy was fetched. The sync dialog waits for the current record, the remote copy, and a matching validation result before offering Overwrite. Entity sync also refreshes blueprint definitions so a stale cached schema cannot silently discard source properties.`,
    pl: `**Bezpieczniejsza synchronizacja ze źródła w Port.** Synchronizacja blueprintów i encji odmawia teraz nadpisania rekordu, gdy jego adres źródłowy zmienił się po pobraniu zdalnej kopii. Okno synchronizacji czeka na aktualny rekord, zdalną kopię i pasujący wynik walidacji, zanim udostępni nadpisanie. Synchronizacja encji odświeża też definicje blueprintów, aby nieaktualny schemat z pamięci podręcznej nie usuwał po cichu właściwości ze źródła.`,
  },
  {
    version: "2.14.1",
    date: "2026-09-23",
    en: `**Consistent ontology pages for integrations.** Blueprint and entity pages now read their totals, definitions, rows, and ontology revision from one database snapshot. A concurrent edit can no longer make equal revisions describe different page contents.`,
    pl: `**Spójne strony ontologii dla integracji.** Strony blueprintów i encji odczytują teraz liczniki, definicje, wiersze i wersję ontologii z jednego obrazu bazy danych. Równoległa edycja nie może już sprawić, że ta sama wersja będzie opisywać różną zawartość stron.`,
  },
  {
    version: "2.14.0",
    date: "2026-09-23",
    en: `**Safer catalog editing and a tested recovery path.** Catalog file edits, YAML overwrite, source sync, and deletion now check the revision you saw before changing a file. If another editor has saved first, Toadie keeps your draft and asks you to reload instead of silently overwriting their work. New Kubernetes PostgreSQL claims start at 10 GiB, with a documented backup and restore procedure and an isolated restore drill.`,
    pl: `**Bezpieczniejsza edycja katalogu i sprawdzona ścieżka odtwarzania.** Edycja pliku katalogu, nadpisanie YAML-em, synchronizacja ze źródła i usunięcie sprawdzają teraz wersję widzianą przed zmianą pliku. Jeśli inna osoba zapisze wcześniej, Toadie zachowuje szkic i prosi o ponowne wczytanie zamiast po cichu nadpisać cudzą pracę. Nowe wolumeny PostgreSQL w Kubernetes zaczynają od 10 GiB; dostępne są też instrukcja tworzenia i odtwarzania kopii oraz odizolowany test odtwarzania.`,
  },
  {
    version: "2.13.1",
    date: "2026-09-20",
    en: `**Tidier sync internals, a stricter sign-in sweep, and a locked-down pod.** The three fetch routes, the two source-reference writers and the two sourceUrl guards now share one implementation each, the sync modals read one shared set of strings, and a test that used to sleep on a timer now flushes the microtask queue instead. A new test walks every operation in the API contract without credentials and proves each answers 401, and confirms a login token opens no integration door and an integration key opens no REST door. The Kubernetes pod runs as a non-root user on a read-only filesystem with every capability dropped and only /tmp writable.`,
    pl: `**Porządek w mechanice synchronizacji, surowszy przegląd logowania i zamknięty pod.** Trzy trasy pobierania, dwa zapisy odniesień źródłowych i dwie kontrole sourceUrl mają teraz po jednej wspólnej implementacji, okna synchronizacji czytają jeden wspólny zestaw tekstów, a test, który dotąd czekał na zegar, opróżnia teraz kolejkę mikrozadań. Nowy test przechodzi każdą operację kontraktu API bez poświadczeń i dowodzi, że każda odpowiada 401, oraz potwierdza, że token logowania nie otwiera drzwi integracji, a klucz integracji nie otwiera drzwi REST. Pod Kubernetes działa jako użytkownik bez uprawnień roota na systemie plików tylko do odczytu, z odrzuconymi wszystkimi uprawnieniami i zapisem wyłącznie w /tmp.`,
  },
  {
    version: "2.13.0",
    date: "2026-09-20",
    en: `**Datasets and declared usage join the baseline ontology.** The Port sample gains three blueprints. A dataset is the data-side contract surface the way an API is the request-side one: its type, lifecycle, classification, personal-data flag, freshness, retention and the link to its published data contract, stored in a resource and produced or consumed by services, which now list their datasets beside their APIs. Two relation entities record declared usage: an API adoption says which major line a service consumes an API on, a dataset adoption which contract version — each with who declared it, when it was verified and its migration status, owned through the consuming service. APIs and datasets count their adopters; datasets count producers and consumers. The demo now loads 15 blueprints and 76 entities.`,
    pl: `**Zbiory danych i zadeklarowane użycie dołączają do bazowej ontologii.** Przykład Port zyskuje trzy blueprinty. Zbiór danych (dataset) jest kontraktową powierzchnią po stronie danych, tak jak API po stronie żądań: typ, cykl życia, klasyfikacja, flaga danych osobowych, świeżość, retencja i link do opublikowanego kontraktu danych; przechowywany w zasobie, produkowany i konsumowany przez serwisy, które wymieniają teraz swoje zbiory obok swoich API. Dwie encje relacyjne zapisują zadeklarowane użycie: adopcja API mówi, na której linii głównej serwis konsumuje API, adopcja zbioru — którą wersję kontraktu; każda z autorem deklaracji, datą weryfikacji i statusem migracji, a właściciel wynika z konsumującego serwisu. API i zbiory zliczają swoich adoptujących, zbiory także producentów i konsumentów. Demo wczytuje teraz 15 blueprintów i 76 encji.`,
  },
  {
    version: "2.12.0",
    date: "2026-09-20",
    en: `**Integrations can tell when the ontology changed.** Every page of blueprints and entities the integration API returns now carries the ontology revision, a counter that moves with every blueprint, entity and hierarchy change. A client reading several pages compares the revision across them and simply restarts when it moved, so an assembled graph is never a mix of two states. Nothing is stored per client and existing queries are unchanged.`,
    pl: `**Integracje wiedzą, kiedy ontologia się zmieniła.** Każda strona blueprintów i encji zwracana przez API integracyjne niesie teraz rewizję ontologii — licznik rosnący przy każdej zmianie blueprintu, encji lub hierarchii. Klient czytający kilka stron porównuje rewizję między nimi i po prostu zaczyna od nowa, gdy się zmieniła, więc złożony graf nigdy nie miesza dwóch stanów. Nic nie jest przechowywane per klient, a dotychczasowe zapytania działają bez zmian.`,
  },
  {
    version: "2.11.2",
    date: "2026-09-20",
    en: `**Bounded database connections.** The server now keeps a fixed-size pool of PostgreSQL connections (20 by default, POSTGRES_POOL_MAX_SIZE) instead of opening a fresh one for every request — a burst of traffic can no longer exhaust the database's connection limit, and a saturated pool fails a request after one acquire deadline instead of three.`,
    pl: `**Ograniczona liczba połączeń z bazą.** Serwer utrzymuje teraz pulę połączeń z PostgreSQL o stałym rozmiarze (domyślnie 20, POSTGRES_POOL_MAX_SIZE) zamiast otwierać nowe dla każdego żądania — nagły ruch nie wyczerpie już limitu połączeń bazy, a przy pełnej puli żądanie kończy się po jednym limicie oczekiwania zamiast trzech.`,
  },
  {
    version: "2.11.1",
    date: "2026-09-20",
    en: `**September checkup fixes.** The Kubernetes rollout now recreates the single app instance instead of briefly running two, the migration log no longer echoes the database URL, a malformed sign-out body is no longer logged, and the reference docs caught up with the last eight releases.`,
    pl: `**Poprawki z wrześniowego przeglądu.** Wdrożenie w Kubernetes odtwarza teraz pojedynczą instancję aplikacji zamiast na chwilę uruchamiać dwie, log migracji nie wypisuje już adresu bazy, niepoprawne ciało wylogowania nie trafia do logu, a dokumentacja referencyjna nadrobiła ostatnie osiem wydań.`,
  },
  {
    version: "2.11.0",
    date: "2026-09-20",
    en: `**Products join the baseline ontology.** The Port sample gains a twelfth blueprint, product — the commercial offering a SaaS company sells: its type (application, platform, API product, add-on, internal tool), commercial stage from discovery to retired, customer segments, delivery and pricing model, SLA, regions, launch date, product manager and the roadmap, status-page and marketing links. Systems now say which products they deliver (a shared platform lists several), products form suites through a parent product and add-ons name the products they depend on, and each product counts its systems, critical systems and services. Five sample products join the demo, which now loads 12 blueprints and 64 entities.`,
    pl: `**Produkty dołączają do bazowej ontologii.** Przykład Port zyskuje dwunasty blueprint, product — ofertę handlową, którą sprzedaje firma SaaS: jej typ (aplikacja, platforma, produkt API, dodatek, narzędzie wewnętrzne), etap komercyjny od odkrywania po wycofanie, segmenty klientów, model dostarczania i cennika, SLA, regiony, datę premiery, product managera oraz linki do roadmapy, strony statusu i strony marketingowej. Systemy mówią teraz, które produkty dostarczają (wspólna platforma wymienia kilka), produkty tworzą pakiety przez produkt nadrzędny, a dodatki wskazują produkty, od których zależą; każdy produkt zlicza swoje systemy, systemy krytyczne i serwisy. Do demo dołącza pięć przykładowych produktów, które wczytuje się teraz jako 12 blueprintów i 64 encje.`,
  },
  {
    version: "2.10.2",
    date: "2026-09-20",
    en: `**Sample data arrives linked to its source.** The Port demo's blueprints and entities now carry the public address of their file on GitHub, so a fresh load shows a clean Errors report and Sync from source works right away; set TOADIE_SOURCE_BASE to point the loaders at a fork, or to an empty value to load without references.`,
    pl: `**Dane przykładowe przychodzą powiązane ze źródłem.** Blueprinty i encje demo Port mają teraz publiczny adres swojego pliku na GitHubie, więc świeżo wczytany zestaw pokazuje pusty raport Błędy, a Synchronizuj ze źródła działa od razu; ustaw TOADIE_SOURCE_BASE, aby wskazać loaderom fork, albo pustą wartość, aby wczytać bez odwołań.`,
  },
  {
    version: "2.10.1",
    date: "2026-09-20",
    en: `**Sync wording aligned across catalog files, entities and blueprints.** The blueprint sync dialog now has its own texts, the "sync refused" explanation reads the same for entities and blueprints, and the Errors reports label a missing source the same way in both worlds.`,
    pl: `**Ujednolicone teksty synchronizacji dla plików katalogu, encji i blueprintów.** Okno synchronizacji blueprintu ma teraz własne teksty, wyjaśnienie odmowy synchronizacji brzmi tak samo dla encji i blueprintów, a raporty Błędy w obu światach tak samo oznaczają brak źródła.`,
  },
  {
    version: "2.10.0",
    date: "2026-09-20",
    en: `**Blueprints as sync targets.** A blueprint can now carry the https address of its canonical copy — set it in the blueprint editor's Source section, or fetch a file from a URL on the Import page so every imported blueprint starts linked and synced, exactly like entities since 2.9.0. Sync from source, in the Blueprints list's row menu and in the editor, shows what changed at the source and in Toadie side by side before overwriting the stored definition; a copy that breaks the blueprint rules is refused, never stored, and the Toadie-only hierarchy relations are kept when the source document does not carry them. The Blueprints list gains a Last sync column, and the Port Errors report lists source-less blueprints under the gray Source class.`,
    pl: `**Blueprinty jako cele synchronizacji.** Blueprint może teraz mieć adres https swojej kanonicznej kopii — ustaw go w sekcji Źródło w edytorze blueprintu albo pobierz plik z adresu URL na stronie Import, aby każdy zaimportowany blueprint od razu był powiązany i zsynchronizowany, dokładnie tak jak encje od wersji 2.9.0. Synchronizuj ze źródła, w menu wiersza na liście Blueprinty i w edytorze, pokazuje obok siebie, co zmieniło się w źródle i w Toadie, zanim nadpisze zapisaną definicję; kopia, która łamie reguły blueprintów, jest odrzucana i nigdy nie zapisywana, a relacje hierarchii (rozszerzenie Toadie) zostają zachowane, gdy dokument źródłowy ich nie zawiera. Lista Blueprinty zyskuje kolumnę Ostatnia synchronizacja, a raport Błędy w świecie Port wymienia blueprinty bez źródła w szarej klasie Źródło.`,
  },
  {
    version: "2.9.1",
    date: "2026-09-20",
    en: `**Source-less entities on the Errors report.** The Port Errors report now lists entities that have no source reference under a new gray Source class — report-only, like the Backstage report's own: a source is optional, but without one an entity cannot be re-synced. Switch the Source chip off to hide these rows.`,
    pl: `**Encje bez źródła w raporcie Błędy.** Raport Błędy w świecie Port wymienia teraz encje bez odwołania do źródła w nowej szarej klasie Źródło — tylko informacyjnie, tak jak w raporcie Backstage: źródło jest opcjonalne, ale bez niego encji nie da się ponownie zsynchronizować. Wyłącz odznakę Źródło, aby ukryć te wiersze.`,
  },
  {
    version: "2.9.0",
    date: "2026-09-19",
    en: `**Link entities to their source and re-sync them.** An entity can now carry the https address of its canonical copy in Port's JSON format — set it in the editor's Source section, or fetch a file from a URL on the Import page so every imported entity starts linked and synced. Sync from source, on the Entities list and in the editor, shows what changed at the source and in Toadie side by side before overwriting the stored copy; a copy that no longer satisfies the blueprint is refused, never stored. The new Last sync column shows how long ago each entity was synced and flags local changes since.`,
    pl: `**Powiąż encje z ich źródłem i synchronizuj je ponownie.** Encja może teraz mieć adres https swojej kanonicznej kopii w formacie JSON Port — ustaw go w sekcji Źródło w edytorze albo pobierz plik z adresu URL na stronie Import, aby każda zaimportowana encja od razu była powiązana i zsynchronizowana. Synchronizuj ze źródła, na liście Encje i w edytorze, pokazuje obok siebie, co zmieniło się w źródle i w Toadie, zanim nadpisze zapisaną kopię; kopia, która nie spełnia już reguł blueprintu, jest odrzucana i nigdy nie zapisywana. Nowa kolumna Ostatnia synchronizacja pokazuje, jak dawno zsynchronizowano każdą encję, i oznacza lokalne zmiany wprowadzone od tego czasu.`,
  },
  {
    version: "2.8.1",
    date: "2026-09-19",
    en: `**Entities fit the screen.** The Entities list is about a third narrower: each row shows the title under the identifier with its findings badge beside it, property columns take only the width their type needs, and the Team, Updated and actions columns are trimmed — so a laptop screen shows the whole row without sideways scrolling. Title stays sortable from the identifier header.`,
    pl: `**Encje mieszczą się na ekranie.** Lista Encje jest o około jedną trzecią węższa: każdy wiersz pokazuje tytuł pod identyfikatorem, a obok niego odznakę ustaleń, kolumny właściwości zajmują tylko tyle miejsca, ile wymaga ich typ, a kolumny Zespół, Zaktualizowano i akcji zostały zwężone — dzięki temu ekran laptopa pokazuje cały wiersz bez przewijania w bok. Tytuł nadal można sortować z nagłówka identyfikatora.`,
  },
  {
    version: "2.8.0",
    date: "2026-09-19",
    en: `**Export one entity for Port.** The Entities list's row menu now exports a single chosen entity as a JSON document that Port's create-entity API accepts as-is, and that Toadie's Import accepts back unchanged. The previous export of every entity of a blueprint is gone; the Blueprints export is unchanged.`,
    pl: `**Eksport pojedynczej encji do Port.** Menu wiersza na liście Encje eksportuje teraz jedną wybraną encję jako dokument JSON, który API Port do tworzenia encji przyjmuje bez zmian i który import w Toadie przyjmuje z powrotem w niezmienionej postaci. Poprzedni eksport wszystkich encji blueprintu został usunięty; eksport blueprintów pozostaje bez zmian.`,
  },
  {
    version: "2.7.0",
    date: "2026-09-18",
    en: `**A dedicated GraphQL API for integrations.** Other applications can read Port blueprints, entities, and ontology findings through a separate, bounded GraphQL API. Administrators manage integration clients with keys revealed once and revocable at any time. The API includes computed properties and inherited ownership, publishes its schema, and keeps private saved queries outside its scope.`,
    pl: `**Osobne API GraphQL dla integracji.** Inne aplikacje mogą odczytywać blueprinty Port, encje i ustalenia dotyczące ontologii przez osobne API GraphQL z limitami zapytań. Administratorzy i administratorki zarządzają klientami integracji za pomocą kluczy ujawnianych tylko raz, które można odwołać w dowolnej chwili. API uwzględnia obliczane właściwości i dziedziczone właścicielstwo, udostępnia schemat i nie ujawnia prywatnych zapisanych zapytań.`,
  },
  {
    version: "2.6.2",
    date: "2026-09-18",
    en: `**Safer account switching and more reliable changes.** Entity query drafts and saved-query selections now stay with their account, and signing in preserves the full destination link. The query editor updates its accessible label and placeholder when you change language. Bootstrap passwords and pending MFA challenges have stronger safeguards. Concurrent user changes record accurate audit details, and ontology imports report failed restoration and retain audits for changes already stored. The import documentation now states which metadata must be removed.`,
    pl: `**Bezpieczniejsze przełączanie kont i bardziej niezawodne zmiany.** Szkice zapytań o encje i wybór zapisanych zapytań pozostają teraz przypisane do konta, a logowanie zachowuje pełny link docelowy. Edytor zapytań aktualizuje etykietę dostępności i tekst podpowiedzi po zmianie języka. Hasła początkowe i oczekujące wyzwania MFA mają dodatkowe zabezpieczenia. Równoczesne zmiany użytkowników zapisują poprawne szczegóły audytu, a import ontologii zgłasza nieudane odtworzenie odroczonych powiązań i zachowuje audyt już zapisanych zmian. Dokumentacja importu wyjaśnia teraz, które metadane należy usunąć.`,
  },
  {
    version: "2.6.1",
    date: "2026-09-16",
    en: `**More room for data, usable layouts on small screens.** Blueprint and registry tables now fill the available desktop width. Wide tables scroll within their own area on smaller screens, and entity columns keep enough room for their contents. Deep entity hierarchies keep row actions reachable, query buttons move below the editor on narrow screens, and long changelog text wraps without widening the page.`,
    pl: `**Więcej miejsca na dane i wygodniejsze układy na małych ekranach.** Tabele blueprintów i rejestrów wykorzystują teraz całą dostępną szerokość na komputerze. Na mniejszych ekranach szerokie tabele przewijają się we własnym obszarze, a kolumny encji zachowują miejsce na swoją zawartość. Akcje wierszy pozostają dostępne w głębokich hierarchiach encji, przyciski zapytań trafiają pod edytor na wąskich ekranach, a długie teksty historii zmian zawijają się bez poszerzania strony.`,
  },
  {
    version: "2.6.0",
    date: "2026-09-16",
    en: `**Build entity queries without memorizing syntax.** Entity graph and Entity hierarchy now offer a guided query builder: choose an entity type, add typed property conditions, and follow a relation, ownership link, or named hierarchy. Select which entities to display, preview the generated query, and use it as an editable draft before running or saving it. The builder preserves hand-written queries until you choose Use query and supports narrow screens.`,
    pl: `**Twórz zapytania o encje bez zapamiętywania składni.** Graf encji i Hierarchia encji oferują teraz kreator zapytań: wybierz typ encji, dodaj warunki właściwości dopasowane do ich typów i przejdź przez relację, powiązanie własności lub nazwaną hierarchię. Wybierz encje do wyświetlenia, sprawdź podgląd wygenerowanego zapytania i przenieś je do edytora przed uruchomieniem lub zapisaniem. Kreator zachowuje ręcznie wpisane zapytanie do chwili wybrania przycisku Użyj zapytania i obsługuje wąskie ekrany.`,
  },
  {
    version: "2.5.1",
    date: "2026-09-15",
    en: `**Entities toolbar, one row.** The Port Entities list now uses the shared Filters drawer: the required Blueprint selector stays beside the Filters toggle, while Team and Search fold into the drawer with an active-filter badge, the same layout as the Files and Users pages.`,
    pl: `**Pasek narzędzi Encji w jednym wierszu.** Lista Encji w świecie Port korzysta teraz ze wspólnej szuflady Filtrów: wymagany wybór blueprintu pozostaje obok przełącznika Filtry, a Zespół i Szukaj chowają się w szufladzie ze znacznikiem liczby aktywnych filtrów, tak samo jak na stronach Plików i Użytkowników.`,
  },
  {
    version: "2.5.0",
    date: "2026-09-14",
    en: `**A Port-world Errors report.** The Ontology section gains an Errors page at \`/ontology/errors\`: every entity whose stored document no longer satisfies its blueprint and would be refused on its next save, every entity with inherited ownership whose team cannot be resolved, every saved query the current blueprints refuse, and every blueprint whose calculation does not compile or is quarantined, whose mirror or aggregation path a later blueprint edit broke, or whose ownership path no longer leads to a team. The same blueprint, team and search filters as the Entity graph narrow what is reported, class pills (Stale, Ownership, Saved queries, Computed properties) focus the list, and a broken saved query opens straight in the Entity graph with its diagnostics.`,
    pl: `**Raport błędów w świecie Port.** Sekcja Ontologia zyskuje stronę Błędy pod \`/ontology/errors\`: każda encja, której zapisany dokument nie spełnia już swojego blueprintu i zostałaby odrzucona przy następnym zapisie, każda encja z dziedziczoną własnością, której zespołu nie da się ustalić, każde zapisane zapytanie odrzucane przez bieżące blueprinty oraz każdy blueprint, którego kalkulacja się nie kompiluje lub jest w kwarantannie, którego ścieżka lustrzana lub agregacji została przerwana późniejszą edycją blueprintu, albo którego ścieżka własności nie prowadzi już do zespołu. Te same filtry blueprintu, zespołu i wyszukiwania co w Grafie encji zawężają raport, pigułki klas (Nieaktualne, Własność, Zapisane zapytania, Właściwości obliczane) skupiają listę, a uszkodzone zapisane zapytanie otwiera się od razu w Grafie encji ze swoją diagnostyką.`,
  },
  {
    version: "2.4.2",
    date: "2026-09-14",
    en: `**A collapsible Visibility toggle for every canvas's pills, and one merged title row for Graph and Hierarchy.**

- The Blueprints/Relations pills on the Entity graph and Entity hierarchy now fold behind a new Visibility toggle, collapsed on a first visit — its badge counts what is hidden, so nothing hides silently.
- The Backstage Graph and Hierarchy pages get the same treatment: Filters, the new Visibility toggle, and the lens picker now share the title row, next to the layout controls or Expand/Collapse all.
- Relation chips are gray so they read apart from the amber blueprint and kind pills next to them.`,
    pl: `**Zwijany przełącznik Widoczności dla chipów na każdym widoku, oraz jeden połączony wiersz tytułu dla Grafu i Hierarchii.**

- Chipy Blueprintów/Relacji na Grafie encji i Hierarchii encji zwijają się teraz za nowym przełącznikiem Widoczności, domyślnie zwiniętym przy pierwszej wizycie — jego odznaka liczy to, co jest ukryte, więc nic nie znika po cichu.
- Strony Graf i Hierarchia w świecie Backstage otrzymują to samo traktowanie: Filtry, nowy przełącznik Widoczności i wybór soczewki dzielą teraz wiersz tytułu obok sterowania układem lub przycisków Rozwiń/Zwiń wszystko.
- Chipy relacji są szare, dzięki czemu odróżniają się od bursztynowych chipów blueprintów i rodzajów obok nich.`,
  },
  {
    version: "2.4.1",
    date: "2026-09-13",
    en: `**A more compact Entity graph and Entity hierarchy toolbar.**

- Blueprint pills replace the Blueprints filter on both Port canvases: every blueprint starts shown, toggling one off hides its entities, and the choice is remembered per page — an earlier Blueprints filter selection resets once.
- The toolbar now lives on the title row: Filters and Query are collapsible toggles, and the Query toggle carries its own "Applied · N" badge, reopening by itself when a run is refused.
- Erasing the query text by hand now shows everything again immediately, and Clear stays available.`,
    pl: `**Bardziej kompaktowy pasek narzędzi Grafu encji i Hierarchii encji.**

- Chipy blueprintów zastępują filtr Blueprintów na obu widokach Port: każdy blueprint startuje jako widoczny, wyłączenie jednego ukrywa jego encje, a wybór jest zapamiętywany dla każdej strony — wcześniejszy wybór filtra Blueprintów resetuje się jednorazowo.
- Pasek narzędzi mieszka teraz w wierszu tytułu: Filtry i Zapytanie to zwijane przełączniki, a przełącznik Zapytania niesie własną odznakę "Zastosowano · N", otwierając się samoczynnie, gdy uruchomienie zostanie odrzucone.
- Ręczne usunięcie tekstu zapytania natychmiast pokazuje wszystko ponownie, a przycisk Wyczyść pozostaje dostępny.`,
  },
  {
    version: "2.4.0",
    date: "2026-09-13",
    en: `**Entity reads are now memory-bounded.**

- The ontology workspace is capped at 16 MiB of stored entity documents: a create, replace or import that would exceed it is refused, and the import dry-run predicts the refusal.
- Every entity graph, list and read is charged against a 64 MiB read budget — a graph read that cannot fit answers a WORKSPACE_TOO_LARGE diagnostic and a list or single read a plain 400, instead of exhausting memory; a busy instance answers 429 so the request can be retried.
- The entity graph now reads the workspace once instead of twice, and a query that only traverses relations never decodes property values.`,
    pl: `**Odczyty encji są teraz ograniczone pamięcią.**

- Obszar roboczy ontologii jest ograniczony do 16 MiB przechowywanych dokumentów encji: zapis, zastąpienie lub import, który by go przekroczył, są odrzucane, a podgląd importu (dry-run) przewiduje odmowę.
- Każdy graf encji, lista i odczyt są naliczane względem budżetu odczytu 64 MiB — odczyt grafu, który się nie zmieści, odpowiada diagnostyką WORKSPACE_TOO_LARGE, a lista lub pojedynczy odczyt zwykłym 400, zamiast wyczerpywać pamięć; zajęta instancja odpowiada 429, aby żądanie mogło być ponowione.
- Graf encji teraz odczytuje obszar roboczy raz zamiast dwa razy, a zapytanie, które przemierza wyłącznie relacje, nigdy nie dekoduje wartości właściwości.`,
  },
  {
    version: "2.3.2",
    date: "2026-09-13",
    en: `**External quality review fixes.**

- Signing out — including the automatic sign-out after an expired session — now clears every cached list, so another account signing in on the same browser never sees the previous account's private lenses or saved queries, and a slow sign-out can no longer wipe a newer sign-in.
- Oversized login emails are refused up front and the login/password-reset throttles are capacity-bounded.
- Renaming an entity rewrites its own references to the old identifier; renaming a catalog file now flags a reference to its old name.
- Ontology import no longer strips a property that a replaced blueprint turned from computed into stored.
- A relation named like a hierarchy now traverses in both directions of an entity query, and a reused query variable is validated against its bound blueprint.
- The world switch no longer forgets a just-made choice on an immediate reload.
- Ontology import's second pass reports storage failures per row instead of failing the batch.
- Lens/saved-query edits decide ownership before any input check; the user \`roles\` field rejects the baseline role; label/annotation-key limits are enforced atomically.`,
    pl: `**Poprawki z przeglądu jakości.**

- Wylogowanie — w tym automatyczne wylogowanie po wygaśnięciu sesji — teraz czyści każdą listę w pamięci podręcznej, więc inne konto logujące się na tej samej przeglądarce nigdy nie widzi prywatnych soczewek/zapisanych zapytań poprzedniego konta, a wolne wylogowanie nie może już wytrzeć nowszego logowania.
- Zbyt długie wiadomości e-mail dotyczące logowania są odrzucane z góry, a przepustnice logowania/resetowania hasła są ograniczone pojemnością.
- Zmiana nazwy encji przepisuje jej własne odniesienia do starej nazwy; zmiana nazwy pliku katalogu teraz sygnalizuje odniesienie do starej nazwy.
- Import ontologii nie powoduje już pominięcia właściwości, którą zastąpiony plan zmienił z obliczanej na przechowywaną.
- Relacja nazwana jak hierarchia teraz przechodzi w obu kierunkach zapytania encji, a zmienna zapytania jest weryfikowana względem powiązanego blueprintu.
- Przełącznik świata nie zapomina już o niedawno dokonanym wyborze na bezpośrednim przeładowaniu.
- Drugi przebieg importu ontologii raportuje błędy magazynowania dla poszczególnych wierszy zamiast unieważniać całą partię.
- Edycja soczewek/zapisanych zapytań podejmuje decyzję o właścicielu przed jakąkolwiek kontrolą wejścia; pole \`roles\` użytkownika odrzuca rolę bazową; limity etykiet/kluczy adnotacji są egzekwowane atomowo.`,
  },
  {
    version: "2.3.1",
    date: "2026-09-13",
    en: `**Consistency pass.**

- The Graph page's internal name now matches its title (it was "render" in code, translations and stored settings): locally stored Graph filters reset once; the server-side layout is untouched.
- The API contract declares the negative-id \`400\` on every by-id operation, shares one \`Visibility\` enum between lenses and saved queries, and composes the three findings-bearing problem bodies from the common problem detail — no change on the wire.
- Docs caught up with the world switch and now list every configuration variable.`,
    pl: `**Przegląd spójności.**

- Wewnętrzna nazwa strony Graf odpowiada teraz jej tytułowi (w kodzie, tłumaczeniach i zapisanych ustawieniach była to „render"): lokalnie zapisane filtry Grafu zerują się jednorazowo; układ po stronie serwera pozostaje bez zmian.
- Kontrakt API deklaruje \`400\` dla ujemnego identyfikatora na każdej operacji po identyfikatorze, współdzieli jedno wyliczenie \`Visibility\` między soczewkami a zapisanymi zapytaniami i składa trzy ciała problemów z ustaleniami ze wspólnego opisu problemu — bez zmian na łączu.
- Dokumentacja nadążyła za przełącznikiem światów i wymienia teraz każdą zmienną konfiguracyjną.`,
  },
  {
    version: "2.3.0",
    date: "2026-09-13",
    en: `**Backstage | Port world switch.**

- The sidebar shows one world at a time: a Backstage | Port switch at its top. The world follows the page you open (a deep link into the other world flips the sidebar), the switch jumps to that world's home — the Hierarchy at \`/hierarchy\` for Backstage, the Entity hierarchy for Port — and account or administration pages keep the last world. \`/\` and the Toadie brand open the last used world's home; a first visit lands on Port.
- The command palette follows: its pages, actions and search are the current world's — catalog files by name in Backstage, entities by identifier or title in Port.`,
    pl: `**Przełącznik światów Backstage | Port.**

- Pasek boczny pokazuje jeden świat naraz: u góry przełącznik Backstage | Port. Świat podąża za otwartą stroną (głęboki link do drugiego świata przełącza pasek), przełącznik przenosi do strony głównej danego świata — Hierarchii pod \`/hierarchy\` w Backstage i Hierarchii encji w Port — a strony konta i administracji zachowują ostatni świat. \`/\` oraz marka Toadie otwierają stronę główną ostatnio używanego świata; pierwsza wizyta trafia do Port.
- Paleta poleceń podąża za tym: jej strony, akcje i wyszukiwanie należą do bieżącego świata — pliki katalogu po nazwie w Backstage, encje po identyfikatorze lub tytule w Port.`,
  },
  {
    version: "2.2.1",
    date: "2026-09-13",
    en: `**Graph re-fit after expanding.**

- On the Graph and Entity graph canvases, expanding a collapsed node (or "Expand all") could re-fit the viewport to the previous node set and leave the re-added node off-canvas — a timing race between the layout and React Flow's queued fit, exposed by a dependency update. The re-fit now waits for the new node set to reach the canvas.`,
    pl: `**Dopasowanie widoku po rozwinięciu.**

- Na widokach Graf i Graf encji rozwinięcie zwiniętego węzła (lub „Rozwiń wszystko") mogło dopasować widok do poprzedniego zbioru węzłów i zostawić przywrócony węzeł poza kanwą — wyścig czasowy między układem a kolejkowanym dopasowaniem React Flow, ujawniony przez aktualizację zależności. Dopasowanie czeka teraz, aż nowy zbiór węzłów trafi na kanwę.`,
  },
  {
    version: "2.2.0",
    date: "2026-09-13",
    en: `**Canvas context actions.**

- Right-click a node on the Entity graph, or open a row's operations menu on the Entity hierarchy, to generate a query from it: Expand 1, 2 or 3 hops (everything within that many relation or ownership hops), Ancestors or Descendants in the selected hierarchy, and — on a team — Owned by this team. The generated query lands in the query bar and runs at once, so it can be read, edited and saved like one you typed.`,
    pl: `**Akcje kontekstowe na kanwie.**

- Kliknij prawym przyciskiem węzeł na Grafie encji lub otwórz menu operacji wiersza w Hierarchii encji, by wygenerować z niego zapytanie: Rozwiń o 1, 2 lub 3 kroki (wszystko w tylu krokach po relacjach lub własności), Przodkowie lub Potomkowie w wybranej hierarchii, a na zespole — Własność tego zespołu. Wygenerowane zapytanie trafia do paska zapytań i od razu się uruchamia, więc można je czytać, edytować i zapisać jak własne.`,
  },
  {
    version: "2.1.0",
    date: "2026-09-13",
    en: `**Saved entity queries.**

- The query bar on the Entity graph and Entity hierarchy gains a Saved query picker: save the current query under a name as Private (only you) or Public (everyone can apply it, only you can change it), pick a saved query to run it on either canvas, and Save changes, Rename / visibility or Delete your own — the same model as Lenses. A "Modified" badge shows when the editor drifted from the picked query.
- A saved query must parse, but it does not have to match today's blueprints: if a blueprint changes underneath it, the query stays and shows its diagnostics when applied.
- API: \`GET/POST /api/v1/entity-queries\` and \`PUT/DELETE /api/v1/entity-queries/{id}\` (any authenticated user, creator-only changes).`,
    pl: `**Zapisane zapytania o encje.**

- Pasek zapytań na stronach Graf encji i Hierarchia encji zyskuje wybór Zapisane zapytanie: zapisz bieżące zapytanie pod nazwą jako Prywatne (tylko Ty) lub Publiczne (każdy może je zastosować, tylko Ty możesz je zmienić), wybierz zapisane zapytanie, by uruchomić je na dowolnym z widoków, i zapisuj zmiany, zmieniaj nazwę/widoczność lub usuwaj własne — ten sam model co Soczewki. Odznaka „Zmienione” pokazuje, że edytor odszedł od wybranego zapytania.
- Zapisane zapytanie musi się parsować, ale nie musi pasować do dzisiejszych schematów: gdy schemat się pod nim zmieni, zapytanie zostaje i pokazuje swoją diagnostykę przy zastosowaniu.
- API: \`GET/POST /api/v1/entity-queries\` oraz \`PUT/DELETE /api/v1/entity-queries/{id}\` (każdy zalogowany użytkownik/użytkowniczka, zmiany tylko dla twórcy/twórczyni).`,
  },
  {
    version: "2.0.0",
    date: "2026-09-13",
    en: `**Entity query language.**

- A query bar on the Entity graph and Entity hierarchy accepts an openCypher-shaped, read-only subset — \`MATCH (s:service)-[:owned_by]->(t:_team) WHERE t.$identifier = 'platform' RETURN s, t\` — with syntax highlighting, schema-aware autocomplete (blueprints, relations, hierarchies, properties, enum values) and live diagnostics that point at the offending position and suggest the nearest known name. Run it with the button or Ctrl/⌘+Enter; the draft and the applied query are shared by both canvases.
- The entities the query returns become the shown set, on top of the existing blueprint, search and team filters; the query itself walks the whole workspace, so a path may pass through entities the filters hide. Variable-length hops up to 10 (\`-[:depends_on*1..3]->\`), hierarchy identifiers as virtual edge types (\`-[:composition*]->\`), \`$team\` as the ownership edge, \`WHERE\` over stored properties and the \`$\` meta-properties, \`OPTIONAL MATCH\` and \`LIMIT\`. Queries run under a 2-second budget; one that exceeds it, or whose join grows past 100 000 rows, is refused with a clear message.
- API: \`GET /api/v1/entities/graph\` gains the optional \`query\` parameter (up to 2000 characters; a refused query is a \`400\` carrying \`diagnostics\`), and \`POST /api/v1/entities/query/check\` validates a query without running it. No existing request or response changes — the major version marks the size of the feature, not a breaking change.`,
    pl: `**Język zapytań o encje.**

- Pasek zapytań na stronach Graf encji i Hierarchia encji przyjmuje podzbiór składni openCypher, wyłącznie do odczytu — \`MATCH (s:service)-[:owned_by]->(t:_team) WHERE t.$identifier = 'platform' RETURN s, t\` — z podświetlaniem składni, podpowiedziami znającymi schemat (schematy, relacje, hierarchie, właściwości, wartości enum) i diagnostyką na żywo, która wskazuje miejsce błędu i podpowiada najbliższą znaną nazwę. Uruchamiasz przyciskiem lub Ctrl/⌘+Enter; szkic i zastosowane zapytanie są wspólne dla obu widoków.
- Encje zwrócone przez zapytanie stają się zbiorem pokazywanym, ponad istniejącymi filtrami schematu, wyszukiwania i zespołu; samo zapytanie przechodzi całą przestrzeń roboczą, więc ścieżka może wieść przez encje ukryte przez filtry. Skoki o zmiennej długości do 10 (\`-[:depends_on*1..3]->\`), identyfikatory hierarchii jako wirtualne typy krawędzi (\`-[:composition*]->\`), \`$team\` jako krawędź własności, \`WHERE\` po zapisanych właściwościach i metawłaściwościach \`$\`, \`OPTIONAL MATCH\` i \`LIMIT\`. Zapytania działają w budżecie 2 sekund; takie, które go przekroczy lub którego złączenie urośnie ponad 100 000 wierszy, jest odrzucane z czytelnym komunikatem.
- API: \`GET /api/v1/entities/graph\` zyskuje opcjonalny parametr \`query\` (do 2000 znaków; odrzucone zapytanie to \`400\` z \`diagnostics\`), a \`POST /api/v1/entities/query/check\` sprawdza zapytanie bez uruchamiania. Żadne istniejące żądanie ani odpowiedź się nie zmienia — numer wersji głównej oznacza rozmiar funkcji, nie zmianę łamiącą.`,
  },
  {
    version: "1.32.0",
    date: "2026-09-12",
    en: `**Parallel entity hierarchies.**

- A workspace can now hold several hierarchies over the same entities — composition (what consists of what), deployment (what runs where), cost centres, whatever the organisation needs. Administrators name them on the new Hierarchies page (Registries); the order there is the order every picker offers them.
- A blueprint marks, per hierarchy, which of its single relations points at the parent — one Select per hierarchy in the blueprint editor's Hierarchy section, and one relation may serve several hierarchies. A hierarchy still named by a blueprint cannot be removed or renamed from the dictionary until the blueprint stops using it.
- The Entity hierarchy and Entity graph pages gain a Hierarchy picker: the containment tree, the fold controls and the emphasised edges follow the chosen hierarchy; the choice is remembered per view.
- The sample ontology ships two hierarchies: \`composition\` (the org and architecture trees) and \`deployment\` (workload → cluster → environment).
- **Breaking API change:** the blueprint field \`hierarchyRelation\` is replaced by the \`hierarchyRelations\` map (hierarchy → relation) and the entity graph edge's \`hierarchy\` flag by a \`hierarchies\` list; existing pointers are migrated under \`composition\`. Ontology exports taken before this release must have \`hierarchyRelation\` rewritten before they import.`,
    pl: `**Równoległe hierarchie encji.**

- Przestrzeń robocza może teraz mieć kilka hierarchii nad tymi samymi encjami — kompozycja (co składa się z czego), wdrożenie (co działa gdzie), centra kosztów, cokolwiek potrzebuje organizacja. Administratorzy/administratorki nazywają je na nowej stronie Hierarchie (Rejestry); kolejność tam to kolejność w każdym wyborze.
- Schemat wskazuje, per hierarchia, która z jego pojedynczych relacji prowadzi do rodzica — jeden wybór na hierarchię w sekcji Hierarchia edytora schematu; jedna relacja może obsługiwać kilka hierarchii. Hierarchii wciąż wskazywanej przez schemat nie da się usunąć ani przemianować w słowniku, dopóki schemat z niej korzysta.
- Strony Hierarchia encji i Graf encji zyskują wybór hierarchii: drzewo zawierania, zwijanie i wyróżnione krawędzie podążają za wybraną hierarchią; wybór jest pamiętany per widok.
- Przykładowa ontologia niesie dwie hierarchie: \`composition\` (drzewa organizacji i architektury) oraz \`deployment\` (workload → cluster → environment).
- **Zmiana łamiąca API:** pole schematu \`hierarchyRelation\` zastępuje mapa \`hierarchyRelations\` (hierarchia → relacja), a flagę \`hierarchy\` krawędzi grafu encji — lista \`hierarchies\`; istniejące wskazania są migrowane pod \`composition\`. Eksporty ontologii sprzed tego wydania wymagają przepisania \`hierarchyRelation\` przed importem.`,
  },
  {
    version: "1.31.1",
    date: "2026-09-12",
    en: `**Calculation properties no longer get quarantined by a cold start.**

- The jq deadline now measures only the evaluation of an already-compiled expression: the jq built-ins load once when the server starts and each expression is compiled before the clock starts. Previously the very first calculation on a freshly started server could pay that warm-up inside its 500 ms budget and be quarantined until edited or restarted, so a perfectly good property showed as unavailable on every read.`,
    pl: `**Właściwości obliczane nie trafiają już do kwarantanny przez zimny start.**

- Limit czasu jq mierzy teraz wyłącznie wykonanie już skompilowanego wyrażenia: wbudowane funkcje jq ładują się raz przy starcie serwera, a każde wyrażenie jest kompilowane przed uruchomieniem zegara. Wcześniej pierwsze obliczenie na świeżo uruchomionym serwerze mogło zapłacić za to rozgrzewanie w ramach swojego budżetu 500 ms i trafić do kwarantanny aż do edycji lub restartu, przez co poprawna właściwość była niedostępna przy każdym odczycie.`,
  },
  {
    version: "1.31.0",
    date: "2026-09-12",
    en: `**Save-anyway without the round trip; entity list filters in the address bar.**

- A catalog file's strict save that is refused for soft findings now answers with the findings themselves, so the editor opens Save anyway straight from the rejection instead of asking the server a second time. API: the create and replace operations' \`400\` body gains a \`findings\` array (\`CatalogFileInvalidProblem\`); the message text is unchanged.
- The Entities list keeps its search text in the URL beside the blueprint and team, so a filtered list is a shareable address and survives a reload; the Entity graph and hierarchy keep remembering their filters per view.
- Dependency updates are now proposed weekly by Dependabot for the SPA, the browser suite, Gradle, GitHub Actions and the base images.`,
    pl: `**Zapisz mimo wszystko bez dodatkowego zapytania; filtry listy encji w pasku adresu.**

- Ścisły zapis pliku katalogu odrzucony z powodu miękkich ustaleń odpowiada teraz samymi ustaleniami, więc edytor otwiera Zapisz mimo wszystko wprost z odmowy, zamiast pytać serwer po raz drugi. API: treść \`400\` operacji tworzenia i zastępowania zyskuje tablicę \`findings\` (\`CatalogFileInvalidProblem\`); tekst komunikatu bez zmian.
- Lista encji trzyma tekst wyszukiwania w adresie URL obok schematu i zespołu, więc przefiltrowana lista jest adresem do udostępnienia i przeżywa przeładowanie; graf i hierarchia encji nadal pamiętają swoje filtry per widok.
- Aktualizacje zależności proponuje co tydzień Dependabot — dla SPA, zestawu przeglądarkowego, Gradle, GitHub Actions i obrazów bazowych.`,
  },
  {
    version: "1.30.3",
    date: "2026-09-12",
    en: `**Checkup refactors.**

- Saving a user's feature flags twice at once (the bulk Feature flags screen does this) can no longer collide and fail; the last save wins cleanly.
- Label keys, annotation keys and type values reject control characters with the same message every other field uses.
- The entity delete confirmation is now phrased as a question like its siblings.
- The app container runs as a non-root user, pins its Java base image to the exact toolchain version, and reports its own health to Compose.
- Under the hood: shared lock, validation and query helpers replace copy-pasted ones on the server and in the SPA; stricter static-analysis rules; browser-journey response waits go through one helper.`,
    pl: `**Refaktoryzacje po przeglądzie.**

- Dwukrotny równoczesny zapis flag funkcji użytkownika/użytkowniczki (robi to zbiorczy ekran Flagi funkcji) nie może już kolidować i kończyć się błędem; ostatni zapis wygrywa.
- Klucze etykiet, klucze adnotacji i wartości typów odrzucają znaki sterujące tym samym komunikatem, co każde inne pole.
- Potwierdzenie usunięcia encji jest teraz pytaniem, tak jak u sąsiednich ekranów.
- Kontener aplikacji działa jako użytkownik nie-root, przypina obraz bazowy Javy do dokładnej wersji narzędzi i raportuje własny stan zdrowia do Compose.
- Pod maską: wspólne pomocniki blokad, walidacji i zapytań zastępują skopiowane fragmenty na serwerze i w SPA; ostrzejsze reguły analizy statycznej; oczekiwanie na odpowiedzi w scenariuszach przeglądarkowych idzie przez jeden pomocnik.`,
  },
  {
    version: "1.30.2",
    date: "2026-09-12",
    en: `**Checkup fixes.**

- A failed MFA e-mail delivery no longer writes the mail provider's error text to the log (it could carry the message body, code included); only the error class is recorded, as the password-reset path already did.
- The sync-from-repo and overwrite-with-YAML dialogs announce their loading spinner as a named status for assistive technology.
- The documented audit-event catalog matches the code again (four events were missing, two were never emitted), and a test now keeps the two in sync; a second test flags translation keys nothing uses.
- Stale measurements in comments, two unused translation keys and three orphan screenshots are cleaned up.`,
    pl: `**Poprawki po przeglądzie.**

- Nieudana wysyłka e-maila MFA nie zapisuje już w logu treści błędu dostawcy poczty (mogła zawierać treść wiadomości, w tym kod); zapisywana jest tylko klasa błędu, tak jak dotychczas przy resecie hasła.
- Okna synchronizacji z repozytorium i nadpisywania YAML-em ogłaszają swój wskaźnik ładowania jako nazwany status dla technologii wspomagających.
- Udokumentowany katalog zdarzeń audytowych znów zgadza się z kodem (brakowało czterech zdarzeń, dwa nigdy nie były emitowane), a test pilnuje odtąd ich zgodności; drugi test wskazuje nieużywane klucze tłumaczeń.
- Uporządkowane nieaktualne pomiary w komentarzach, dwa nieużywane klucze tłumaczeń i trzy osierocone zrzuty ekranu.`,
  },
  {
    version: "1.30.1",
    date: "2026-09-12",
    en: `**Housekeeping.**

- \`kotlin\` joins the seeded Languages tag category (a new migration appends it to an existing, active category and never resurrects a removed one); the sample \`service\`/\`library\` blueprints and the Toadie sample service follow.
- The sample catalog README's graph counts are corrected.
- Five intermittent test failures are made deterministic: the graph-layout hook test, the overwrite-with-YAML modal test, the catalog editor's Type/Lifecycle pick in the browser journeys, the render journey's budget and cleanup, and the outbound-fetch cancellation case.`,
    pl: `**Porządki.**

- \`kotlin\` dołącza do wbudowanej kategorii tagów Languages (nowa migracja dopisuje go do istniejącej, aktywnej kategorii i nigdy nie przywraca usuniętej); przykładowe schematy \`service\`/\`library\` i przykładowa usługa Toadie idą w ślad.
- Poprawione liczby grafu w README przykładowego katalogu.
- Pięć niestabilnych testów jest teraz deterministycznych: test hooka układu grafu, test okna nadpisywania YAML-em, wybór Typu/Cyklu życia w edytorze katalogu w scenariuszach przeglądarkowych, budżet i porządkowanie scenariusza renderowania grafu oraz przypadek anulowania pobierania z adresu URL.`,
  },
  {
    version: "1.30.0",
    date: "2026-09-12",
    en: `**The Team filter now follows inherited ownership.**

- The Team filter on the Entities list and the Entity graph now matches entities whose team is inherited along the ownership path — the same team the Team chip shows — not only entities with a directly assigned team.`,
    pl: `**Filtr Zespół uwzględnia teraz dziedziczoną własność.**

- Filtr Zespół na liście encji i w grafie encji dopasowuje teraz także encje, których zespół jest dziedziczony wzdłuż ścieżki własności — ten sam zespół, który pokazuje etykieta Zespół — a nie tylko encje z bezpośrednio przypisanym zespołem.`,
  },
  {
    version: "1.29.0",
    date: "2026-09-12",
    en: `**Bounded jq worker pool for calculation properties.**

- Calculation properties now run on a bounded worker pool with a per-expression deadline (default 500 ms, \`JQ_DEADLINE_MILLIS\`); an expression that exceeds it is left out of the entity and stays out until it is edited, so one runaway jq expression can no longer slow every entity read.`,
    pl: `**Ograniczona pula wątków jq dla właściwości obliczanych.**

- Właściwości obliczane (jq) działają teraz na ograniczonej puli wątków z limitem czasu na wyrażenie (domyślnie 500 ms, \`JQ_DEADLINE_MILLIS\`); wyrażenie, które go przekroczy, jest pomijane w encji aż do jego edycji, więc jedno rozbiegane wyrażenie jq nie spowalnia już każdego odczytu encji.`,
  },
  {
    version: "1.28.0",
    date: "2026-09-12",
    en: `**Ontology import and export.**

- A new Import page under Port Ontology loads blueprints and entities from pasted or uploaded JSON, Port API exports included: read-only keys are stripped, documents are ordered by their references, forward references land in a second pass, and every document gets its own result row.
- Check previews the outcome without storing anything; the Replace existing definitions switch turns existing rows into updates, otherwise they are reported as already existing and left untouched.
- Export JSON on the Blueprints and Entities pages downloads a file the import accepts unchanged, so an ontology can be moved between workspaces.`,
    pl: `**Import i eksport ontologii.**

- Nowa strona Import w sekcji Ontologia Port wczytuje blueprinty i encje z wklejonego lub wgranego JSON-a, w tym eksporty z API Port: klucze tylko do odczytu są pomijane, dokumenty są porządkowane według odwołań, odwołania w przód trafiają w drugim przebiegu, a każdy dokument dostaje własny wiersz wyniku.
- Sprawdź pokazuje wynik bez zapisywania czegokolwiek; przełącznik Zastąp istniejące definicje zamienia istniejące wiersze w aktualizacje, w przeciwnym razie są zgłaszane jako już istniejące i pozostają nietknięte.
- Eksportuj JSON na stronach Blueprinty i Encje pobiera plik, który import przyjmuje bez zmian, dzięki czemu ontologię można przenieść między obszarami roboczymi.`,
  },
  {
    version: "1.27.0",
    date: "2026-09-11",
    en: `**Computed properties.**

- Mirror, calculation and aggregation properties defined on a blueprint are now evaluated whenever entities are read: the values appear in a read-only **Computed** section of the entity editor and as preview columns on the Entities list.
- Calculations run real jq expressions; aggregations count or sum related entities, optionally along a path filter and a query.
- Computed values are never stored and cannot be edited, searched or filtered.`,
    pl: `**Właściwości obliczane.**

- Właściwości lustrzane, obliczane i agregujące zdefiniowane w blueprincie są teraz wyliczane przy każdym odczycie encji: wartości pojawiają się w sekcji „Obliczone" (tylko do odczytu) w edytorze encji oraz jako kolumny podglądu na liście encji.
- Obliczenia wykonują prawdziwe wyrażenia jq; agregacje zliczają lub sumują powiązane encje, opcjonalnie wzdłuż filtra ścieżki i zapytania.
- Wartości obliczone nie są zapisywane i nie można ich edytować, wyszukiwać ani filtrować.`,
  },
  {
    version: "1.26.0",
    date: "2026-09-11",
    en: `**Users and teams — the fourth step toward Port compatibility.**

- Two **system blueprints**, \`_team\` and \`_user\`, now exist in every workspace: protected (cannot be deleted, identifier fixed, seeded fields kept) but extendable by an admin. Teams and people are ordinary entities of them, editable by any signed-in user.
- An entity's **team** is real ownership: on a blueprint with Direct ownership the editor offers the workspace's teams to pick from and a team that no longer exists is flagged; on an Inherited blueprint the team is computed from the related entity and shown read-only. Properties in the user/team format pick from people and teams too.
- The Entities list shows a Team column and a Team filter; the Entity graph draws dotted **ownership edges** to the team nodes, filters by team, and explains them in its legend.
- The sample data speaks the new model: the two system blueprints are extended, every sample entity carries its team, and workloads inherit theirs from the service.`,
    pl: `**Użytkownicy/użytkowniczki i zespoły — czwarty krok w stronę zgodności z Port.**

- W każdym obszarze roboczym istnieją teraz dwa **blueprinty systemowe**, \`_team\` i \`_user\`: chronione (nie da się ich usunąć, identyfikator jest stały, wbudowane pola zostają), ale rozszerzalne przez administratora/administratorkę. Zespoły i osoby to zwykłe encje tych blueprintów, edytowalne przez każdą zalogowaną osobę.
- **Zespół** encji jest prawdziwą własnością: dla blueprintu z własnością bezpośrednią edytor podpowiada zespoły obszaru roboczego, a zespół, który już nie istnieje, jest oznaczany; dla blueprintu z własnością dziedziczoną zespół jest wyliczany z powiązanej encji i pokazywany tylko do odczytu. Właściwości w formacie użytkownik/zespół również wybierają spośród osób i zespołów.
- Lista encji ma kolumnę i filtr Zespół; graf encji rysuje kropkowane **relacje własności** do węzłów zespołów, filtruje po zespole i objaśnia je w legendzie.
- Dane przykładowe mówią nowym modelem: dwa blueprinty systemowe są rozszerzone, każda przykładowa encja ma swój zespół, a workloady dziedziczą go z serwisu.`,
  },
  {
    version: "1.25.3",
    date: "2026-09-10",
    en: `**The baseline ontology is now the sample data.**

- \`sample-data/blueprints/\` holds the eleven baseline blueprints (the feature-showcase set is retired), and \`sample-data/entities/\` a new 59-entity sample written against them — the same storefront/payments landscape as the catalog sample, as Port entities.
- Fixed: an entity property typed as an array of objects (Port's \`links\`) rejected every element; objects are now accepted and only primitives are checked against enum and format rules.`,
    pl: `**Bazowa ontologia jest teraz danymi przykładowymi.**

- \`sample-data/blueprints/\` zawiera jedenaście bazowych blueprintów (zestaw pokazowy został wycofany), a \`sample-data/entities/\` nowy przykład 59 encji napisany pod nie — ten sam krajobraz sklepu/płatności co przykładowy katalog, jako encje Port.
- Poprawka: właściwość encji typu tablica obiektów (\`links\` w Port) odrzucała każdy element; obiekty są teraz akceptowane, a tylko wartości proste sprawdzane są względem reguł enum i formatu.`,
  },
  {
    version: "1.25.2",
    date: "2026-09-10",
    en: `**Baseline ontology.**

- A baseline set of eleven Port blueprints — team, user, domain, system, service, library, API, resource, environment, cluster, workload — designed as the model the catalog is built on: Backstage-convertible, speaking the seeded labels/tags/types/lifecycles, covering an on-premise Kubernetes platform. Loaded by hand with \`sample-data/ontology/load.sh\`.`,
    pl: `**Bazowa ontologia.**

- Bazowy zestaw jedenastu blueprintów Port — zespół, użytkownik, domena, system, serwis, biblioteka, API, zasób, środowisko, klaster, workload — zaprojektowany jako model, na którym budowany jest katalog: konwertowalny do Backstage, używający wgranych etykiet/tagów/typów/cykli życia, obejmujący platformę Kubernetes on-premise. Wczytywany ręcznie za pomocą \`sample-data/ontology/load.sh\`.`,
  },
  {
    version: "1.25.1",
    date: "2026-09-10",
    en: `**Sample blueprints carry hierarchy relations, so the sample entities form a tree on the Entity hierarchy page.**`,
    pl: `**Przykładowe blueprinty mają relacje hierarchii, więc przykładowe encje tworzą drzewo na stronie hierarchii encji.**`,
  },
  {
    version: "1.25.0",
    date: "2026-09-10",
    en: `**Entity graph & hierarchy — the third step toward Port compatibility.**

- Two new pages under **Port Ontology**: **Entity graph** renders entities and their relations as an interactive diagram (blueprint frames, folding, manual layout), and **Entity hierarchy** shows the same entities as a collapsible tree.
- Blueprints can now name one relation as their **hierarchy relation** — a Toadie-only extension that decides an entity's place in the tree/graph's containment.
- Both pages get their own per-user saved layout, filters (blueprint + search), and a legend explaining hierarchy and folded edges.`,
    pl: `**Graf i hierarchia encji — trzeci krok w stronę zgodności z Port.**

- Dwa nowe ekrany w **Ontologii Port**: **Graf encji** renderuje encje i ich relacje jako interaktywny diagram (ramki blueprintów, zwijanie, ręczny układ), a **Hierarchia encji** pokazuje te same encje jako zwijane drzewo.
- Blueprinty mogą teraz wskazać jedną relację jako **relację hierarchii** — rozszerzenie właściwe tylko Toadie, decydujące o miejscu encji w drzewie/grafie.
- Obie strony mają własny, zapisywany per użytkownika układ, filtry (blueprint + wyszukiwanie) i legendę wyjaśniającą relacje hierarchii i zwinięte relacje.`,
  },
  {
    version: "1.24.1",
    date: "2026-09-09",
    en: `**Sample entities.**

- Sample entities: a dependency-ordered set of ~30 Port entities for the sample blueprints, loaded by hand with \`sample-data/entities/load.sh\`.`,
    pl: `**Przykładowe encje.**

- Przykładowe encje: uporządkowany według zależności zestaw ~30 encji Port dla przykładowych blueprintów, wczytywany ręcznie za pomocą \`sample-data/entities/load.sh\`.`,
  },
  {
    version: "1.24.0",
    date: "2026-09-09",
    en: `**Entities — the second step toward Port compatibility.**

- Blueprints now have instances: create, edit, and delete **entities** of any blueprint under the new **Port Ontology → Entities** screen, with a schema-driven editor built straight from the blueprint's properties and relations.
- Every field gets the right widget for its type — text, number, boolean, enum, array, object, and relation pickers to other entities — and strict validation before save.
- A blueprint can change after entities already exist. When that happens, an affected entity is flagged **stale**: the list and editor show its findings, and a strict save is blocked until they're fixed.
- Entities are a shared workspace, like catalog files — any signed-in user can create, edit, and delete them.`,
    pl: `**Encje — drugi krok w stronę zgodności z Port.**

- Blueprinty mają teraz instancje: twórz, edytuj i usuwaj **encje** dowolnego blueprintu w nowym ekranie **Ontologia Port → Encje**, z edytorem prowadzonym wprost właściwościami i relacjami blueprintu.
- Każde pole otrzymuje odpowiedni widżet dla swojego typu — tekst, liczba, wartość logiczna, enum, tablica, obiekt oraz selektory relacji do innych encji — wraz ze ścisłą walidacją przed zapisem.
- Blueprint może zmienić się już po utworzeniu encji. Wtedy dotknięta encja jest oznaczana jako **nieaktualna**: lista i edytor pokazują jej ustalenia, a ścisły zapis jest zablokowany, dopóki nie zostaną poprawione.
- Encje są współdzielonym obszarem roboczym, podobnie jak pliki katalogu — każdy zalogowany użytkownik/każda zalogowana użytkowniczka może je tworzyć, edytować i usuwać.`,
  },
  {
    version: "1.23.3",
    date: "2026-09-09",
    en: `**Sidebar sections renamed.**

- The navigation now names the two models side by side while the Port migration is under way: **Backstage System Model** (Hierarchy, Files, Errors, Graph), **Port Ontology** (Blueprints) and **Dictionaries** (namespaces, types, lifecycles, labels, tags, annotations). Nothing moved — only the captions changed.`,
    pl: `**Zmienione nazwy sekcji paska bocznego.**

- Nawigacja nazywa teraz oba modele obok siebie, dopóki trwa migracja do Port: **Model systemowy Backstage** (Hierarchia, Pliki, Błędy, Graf), **Ontologia Port** (Blueprinty) i **Słowniki** (przestrzenie nazw, typy, cykle życia, etykiety, tagi, adnotacje). Nic się nie przesunęło — zmieniły się tylko podpisy.`,
  },
  {
    version: "1.23.2",
    date: "2026-09-08",
    en: `**Blueprint editor: rows you can fold and jump to.**

- Every blueprint row list — properties, relations, mirror/calculation/aggregation properties — now renders as delimited, collapsible headers instead of one long unbroken form, so a blueprint with many rows (the sample \`service\` blueprint's 19 properties) stays scannable.
- The first row of each list starts open on load, the rest collapsed; adding a row opens and scrolls to it; a blocked save re-opens every row carrying an error so its reason is never hidden.
- Each section gets a searchable "Jump to…" picker plus Expand all / Collapse all.`,
    pl: `**Edytor blueprintów: wiersze, które można zwijać i do których można przejść.**

- Każda lista wierszy blueprintu — właściwości, relacje, właściwości lustrzane/obliczane/agregowane — jest teraz renderowana jako wyraźnie oddzielone, zwijane nagłówki zamiast jednego długiego formularza, dzięki czemu blueprint z wieloma wierszami (przykładowy blueprint \`service\` z 19 właściwościami) pozostaje czytelny.
- Pierwszy wiersz każdej listy jest domyślnie rozwinięty po wczytaniu, pozostałe są zwinięte; dodanie wiersza rozwija go i przewija do niego widok; zablokowany zapis ponownie rozwija każdy wiersz zawierający błąd, więc jego powód nigdy nie jest ukryty.
- Każda sekcja zyskuje przeszukiwalny wybór „Przejdź do…” oraz przyciski Rozwiń wszystko / Zwiń wszystko.`,
  },
  {
    version: "1.23.1",
    date: "2026-09-08",
    en: `**A sample blueprint set to load.**

- \`sample-data/blueprints/\` ships eight Port-style blueprints — team/domain/environment/service/workload/deployment/incident/organization — covering every property type, format, relation shape and ownership mode, ready to browse under **Data model**.
- Load them with \`sample-data/blueprints/load.sh\` (re-runnable, and \`--delete\` to remove the set again). Deliberately not seeded, like the rest of \`sample-data/\`.`,
    pl: `**Przykładowy zestaw blueprintów do wczytania.**

- \`sample-data/blueprints/\` zawiera osiem blueprintów w stylu Port — team/domain/environment/service/workload/deployment/incident/organization — obejmujących każdy typ i format właściwości, kształt relacji oraz tryb własności, gotowych do przejrzenia w sekcji **Model danych**.
- Wczytaj je poleceniem \`sample-data/blueprints/load.sh\` (można uruchamiać wielokrotnie, a \`--delete\` usuwa cały zestaw). Podobnie jak reszta \`sample-data/\`, celowo nie są zaseedowane.`,
  },
  {
    version: "1.23.0",
    date: "2026-09-08",
    en: `**Blueprints — the first step toward Port compatibility.**

- Define your own entity kinds under the new **Data model** section: typed properties, relations, mirror/calculation/aggregation properties, and ownership.
- A full-page editor shows a live JSON preview as you build a blueprint.
- Blueprints are administrator-curated and readable by everyone, alongside the existing registries.`,
    pl: `**Blueprinty — pierwszy krok w stronę zgodności z Port.**

- Zdefiniuj własne rodzaje encji w nowej sekcji **Model danych**: typowane właściwości, relacje, właściwości lustrzane/obliczane/agregowane oraz własność.
- Pełnoekranowy edytor pokazuje na bieżąco podgląd JSON podczas tworzenia blueprintu.
- Blueprinty są kuratorowane przez administratorów/ki i dostępne do odczytu dla wszystkich, obok istniejących rejestrów.`,
  },
  {
    version: "1.22.1",
    date: "2026-09-06",
    en: `**More reliable catalog fetching.**

- Fetching a catalog from a URL now has one ten-second limit covering validation, connection, and the complete response body. Stalled or interrupted responses fail cleanly instead of leaving the request waiting.
- The existing public-HTTPS checks, redirect refusal, and 1 MB file limit remain unchanged.`,
    pl: `**Pewniejsze pobieranie katalogów.**

- Gdy pobierasz katalog z adresu URL, jeden limit dziesięciu sekund obejmuje walidację, połączenie i całą treść odpowiedzi. Gdy źródło przestaje odpowiadać lub połączenie się urywa, otrzymasz błąd zamiast czekać bez końca.
- Nadal obowiązują publiczne adresy HTTPS, brak obsługi przekierowań i limit pliku 1 MB.`,
  },
  {
    version: "1.22.0",
    date: "2026-09-05",
    en: `**Deployment readiness: the Kubernetes flow now works in production mode.**

- The app answers dedicated **health endpoints** — \`/healthz\` (is the process up) and \`/readyz\` (can it reach the database) — and the Kubernetes probes use them, so a pod no longer restarts in a loop because its probe was redirected to HTTPS, and a database outage takes the pod out of service without restarting it.
- A **TLS front door**: the manifests ship an Ingress template with a self-signed certificate recipe, the public address that emails link to comes from a ConfigMap, and the placeholder Secret and TLS templates moved out of the applied directory so re-deploying can never overwrite real credentials.
- Behind the proxy only the canonical forwarded headers are trusted, and the client address is read from the proxy's end of the list — a client can no longer spoof its address or the redirect target.
- Builds are reproducible: Gradle dependencies are locked, the Gradle distribution is checksum-verified, and one Java version runs everywhere.`,
    pl: `**Gotowość wdrożeniowa: przepływ Kubernetes działa teraz w trybie produkcyjnym.**

- Aplikacja odpowiada na dedykowane **punkty zdrowia** — \`/healthz\` (czy proces działa) i \`/readyz\` (czy dosięga bazy danych) — a sondy Kubernetes z nich korzystają, więc pod nie restartuje się już w pętli przez sondę przekierowaną na HTTPS, a awaria bazy wyłącza go z ruchu bez restartu.
- **Frontowe drzwi TLS**: manifesty zawierają szablon Ingress z przepisem na certyfikat self-signed, publiczny adres w linkach e-maili pochodzi z ConfigMap, a szablony Secret i TLS z wartościami zastępczymi przeniesiono poza katalog stosowany przy wdrożeniu, więc ponowne wdrożenie nigdy nie nadpisze prawdziwych poświadczeń.
- Za proxy zaufanie mają tylko kanoniczne nagłówki forwarded, a adres klienta jest czytany od strony proxy — klient nie może już podszyć się pod inny adres ani cel przekierowania.
- Buildy są powtarzalne: zależności Gradle są zablokowane, dystrybucja Gradle jest weryfikowana sumą kontrolną, a wszędzie działa jedna wersja Javy.`,
  },
  {
    version: "1.21.0",
    date: "2026-09-03",
    en: `**Quick view: read a file without leaving the list.**

- Every row's menu on the Files list and the Hierarchy now offers **Quick view**: a drawer slides in from the right with the file's summary — namespace, title, description, owner, type, lifecycle, tags, labels, source and sync state, who created it and when — its live **Findings**, and its **YAML**.
- From the drawer you can **Export**, **Overwrite with YAML**, **Sync from source** (when the file has one), or jump to **Edit**. Deleting stays in the row menu, next to its confirmation.
- The drawer is part of the address (\`?file=…\`): reload and it is still open, share the link and it opens for whoever follows it, press Back after editing and you are looking at it again.`,
    pl: `**Szybki podgląd: przeczytaj plik bez opuszczania listy.**

- Menu każdego wiersza na liście Plików i w Hierarchii oferuje teraz **Szybki podgląd**: z prawej wsuwa się szuflada z podsumowaniem pliku — przestrzeń nazw, tytuł, opis, właściciel, typ, cykl życia, tagi, etykiety, źródło i stan synchronizacji, kto i kiedy go utworzył/a — jego bieżącymi **Ustaleniami** i jego **YAML-em**.
- Z szuflady możesz **Eksportować**, **Nadpisać YAML-em**, **Zsynchronizować ze źródłem** (gdy plik je ma) albo przejść do **Edycji**. Usuwanie zostaje w menu wiersza, obok swojego potwierdzenia.
- Szuflada jest częścią adresu (\`?file=…\`): odśwież stronę, a nadal jest otwarta; udostępnij link, a otworzy się każdemu, kto go kliknie; naciśnij Wstecz po edycji, a znów na nią patrzysz.`,
  },
  {
    version: "1.20.0",
    date: "2026-09-03",
    en: `**Every page uses its space better: one toolbar row, denser lists, a grouped Errors report, and an editor whose Save never scrolls away.**

- The Files, Hierarchy, Graph and Errors views share one toolbar row — filters, lens and the kind pills side by side — so the content starts a hundred pixels higher; on the Graph the relations, layout and a **Legend** button share a second row and the canvas fills the rest of the window.
- The Files list stacks each file's title under its name, shows **Updated** as "3 days ago" (hover for the exact time), and keeps its columns at a sensible width on wide screens.
- The Hierarchy's rows are tighter, with a hover highlight and quieter guide lines; Expand all / Collapse all are two icon buttons in the toolbar.
- The Errors report opens with three counters — files checked, references checked, errors — and the error-class chips now carry counts. Findings are grouped **per file**: one row per file, one compact line per finding, with the explanation on hover instead of repeated in every row.
- The catalog editor's title and whole-file operations moved into the page header, the sections are flat headings instead of boxes, and **Cancel / Save** stay pinned to the bottom of the window while you scroll. The Import page groups its inputs in one card.
- The namespaces and lifecycles editors are one bordered list with a pinned Save bar; the feature-flags bulk actions sit in the page header.`,
    pl: `**Każda strona lepiej wykorzystuje miejsce: jeden wiersz narzędzi, gęstsze listy, pogrupowany raport Błędów i edytor, którego Zapisz nigdy nie ucieka z ekranu.**

- Widoki Pliki, Hierarchia, Graf i Błędy dzielą jeden wiersz narzędzi — filtry, soczewka i żetony rodzajów obok siebie — więc treść zaczyna się sto pikseli wyżej; na Grafie relacje, układ i przycisk **Legenda** dzielą drugi wiersz, a płótno wypełnia resztę okna.
- Lista Plików pokazuje tytuł pliku pod jego nazwą, kolumnę **Zaktualizowano** jako „3 dni temu" (dokładny czas po najechaniu) i utrzymuje rozsądną szerokość kolumn na szerokich ekranach.
- Wiersze Hierarchii są ciaśniejsze, z podświetleniem po najechaniu i spokojniejszymi liniami prowadzącymi; Rozwiń wszystko / Zwiń wszystko to dwa przyciski-ikony w pasku narzędzi.
- Raport Błędów otwierają trzy liczniki — sprawdzone pliki, sprawdzone odwołania, błędy — a żetony klas błędów pokazują liczby. Ustalenia są pogrupowane **per plik**: jeden wiersz na plik, jedna zwięzła linia na ustalenie, z wyjaśnieniem po najechaniu zamiast powtarzania go w każdym wierszu.
- Tytuł edytora katalogu i operacje na całym pliku przeniosły się do nagłówka strony, sekcje to płaskie nagłówki zamiast ramek, a **Anuluj / Zapisz** pozostają przypięte do dołu okna podczas przewijania. Strona Importu grupuje swoje pola w jednej karcie.
- Edytory przestrzeni nazw i cykli życia to jedna obramowana lista z przypiętym paskiem Zapisz; akcje zbiorcze flag funkcji siedzą w nagłówku strony.`,
  },
  {
    version: "1.19.0",
    date: "2026-09-03",
    en: `**A refreshed workspace: a calmer look, denser tables, an account menu, and a command palette.**

- The brand amber now marks only what you can act on — primary buttons, the current page, focus. Links are plain text that underline on hover, filter chips are light toggles instead of solid buttons, and every kind badge wears the same quiet tint with its tier dot.
- The sidebar is three labelled sections — **Catalog**, **Registries**, and (for administrators) **Administration** — with every page one click away; nothing folds any more.
- Your account has a home: the avatar at the top right opens a menu with your name, email and role, the **language**, the **theme** (light, dark or system), **Change password**, the **Changelog** (with the what's-new marker), and **Sign out**.
- Every page starts with its title and its primary action on the same row — **New catalog file**, **Import**, **New user**, **New label** and friends no longer hide at the bottom of a table.
- Tables are denser (about 40 px a row) and every row's actions sit under one **⋮** menu named after the row, on the Files list, the Hierarchy and the Users list alike.
- Press **⌘K** (Ctrl K) — or click the search box in the header — to jump to any page or open a catalog file by typing part of its name.`,
    pl: `**Odświeżone środowisko pracy: spokojniejszy wygląd, gęstsze tabele, menu konta i paleta poleceń.**

- Bursztynowy kolor marki oznacza teraz tylko to, na czym możesz działać — główne przyciski, bieżącą stronę, fokus. Linki są zwykłym tekstem podkreślanym po najechaniu, żetony filtrów to lekkie przełączniki zamiast pełnych przycisków, a każda odznaka rodzaju nosi tę samą stonowaną barwę ze swoją kropką poziomu.
- Pasek boczny to trzy podpisane sekcje — **Katalog**, **Rejestry** i (dla administratorów/administratorek) **Administracja** — z każdą stroną na jedno kliknięcie; nic się już nie zwija.
- Twoje konto ma swoje miejsce: awatar w prawym górnym rogu otwiera menu z Twoim imieniem, adresem e-mail i rolą, **językiem**, **motywem** (jasny, ciemny lub systemowy), **Zmianą hasła**, **Dziennikiem zmian** (ze znacznikiem nowości) i **Wylogowaniem**.
- Każda strona zaczyna się od tytułu i głównej akcji w tym samym wierszu — **Nowy plik katalogu**, **Import**, **Nowy użytkownik**, **Nowa etykieta** i podobne nie chowają się już pod tabelą.
- Tabele są gęstsze (około 40 px na wiersz), a akcje każdego wiersza kryją się pod jednym menu **⋮** nazwanym od wiersza — na liście Plików, w Hierarchii i na liście Użytkowników tak samo.
- Naciśnij **⌘K** (Ctrl K) — lub kliknij pole wyszukiwania w nagłówku — aby przejść do dowolnej strony albo otworzyć plik katalogu, wpisując fragment jego nazwy.`,
  },
  {
    version: "1.18.0",
    date: "2026-09-02",
    en: `**Collapse a node on the Graph — its contents fold into it, and their relations stay visible.**

- Every node with something beneath it — the same containment the Hierarchy shows: a Domain over its Systems, a System over its components, a Group over its members — now carries a small chevron. Click it to **collapse** the node: everything inside disappears from the canvas until you expand it again.
- A collapsed node is unmistakable: it reads as a stack of cards and wears a filled pill with the number of entities hidden inside.
- Nothing the hidden entities said is lost. A relation between a hidden entity and the rest of the world is drawn as a relation of the collapsed node instead — **dashed**, so you can tell it stands in for something folded away — and several such relations of one kind merge into one edge with a count, like \`dependsOn ×3\`.
- Which relations are drawn is still the chips' business; collapsing works on what belongs to what, so a System folds even with **Part of system** switched off.
- What you collapsed is saved with your layout, per user: it follows you across reloads and devices, and **Expand all** puts everything back at once. Reset layout straightens positions only and leaves your folds alone.`,
    pl: `**Zwiń węzeł na Grafie — jego zawartość chowa się do środka, a jej relacje pozostają widoczne.**

- Każdy węzeł, pod którym coś jest — dokładnie to zawieranie, które pokazuje Hierarchia: Domena nad swoimi Systemami, System nad komponentami, Grupa nad członkami — ma teraz mały szewron. Kliknij go, żeby **zwinąć** węzeł: wszystko w środku znika z płótna, dopóki go znów nie rozwiniesz.
- Zwinięty węzeł jest nie do pomylenia: wygląda jak stos kart i nosi wypełnioną plakietkę z liczbą ukrytych w nim encji.
- Nic, co mówiły ukryte encje, nie ginie. Relacja między ukrytą encją a resztą świata jest rysowana jako relacja zwiniętego węzła — **przerywana**, żeby było widać, że zastępuje coś zwiniętego — a kilka takich relacji jednego rodzaju łączy się w jedną krawędź z licznikiem, np. \`dependsOn ×3\`.
- Które relacje są rysowane, nadal decydują pigułki; zwijanie działa na tym, co do czego należy, więc System zwija się nawet przy wyłączonej pigułce **Należy do systemu**.
- To, co zwiniesz, zapisuje się razem z Twoim układem, per użytkownik/użytkowniczka: wraca po przeładowaniu i na innym urządzeniu, a **Rozwiń wszystko** przywraca wszystko naraz. Resetuj układ prostuje tylko pozycje i nie rusza Twoich zwinięć.`,
  },
  {
    version: "1.17.0",
    date: "2026-09-02",
    en: `**Pin an entity on the Hierarchy to work on just its part of the tree.**

- Every row's **Operations** menu opens with **Pin**. Pinning keeps your filters exactly as they are and additionally narrows the tree to that entity and everything nested under it — pin a System and you see that System and its components, and nothing else.
- **Unpin** from the same menu, or from the **Pinned** badge that appears above the tree.
- The pin stays put while you work: open a file's editor from a row, come back, and you are still focused on the same subtree — it survives a reload too.
- If the pinned entity ever leaves the view — you narrow a filter, switch its kind pill off, or delete it — the pin lets go by itself and the ordinary tree comes back.`,
    pl: `**Przypnij encję w Hierarchii, żeby pracować tylko na jej fragmencie drzewa.**

- Menu **Operacje** w każdym wierszu zaczyna się teraz od **Przypnij**. Przypięcie zachowuje Twoje filtry bez zmian i dodatkowo zawęża drzewo do tej encji oraz wszystkiego, co jest pod nią zagnieżdżone — przypnij System, a zobaczysz ten System i jego komponenty, i nic więcej.
- **Odepnij** z tego samego menu albo z plakietki **Przypięte**, która pojawia się nad drzewem.
- Przypięcie zostaje na czas pracy: otwórz edytor pliku z wiersza, wróć — nadal jesteś skupiony/a na tym samym poddrzewie; przetrwa też przeładowanie strony.
- Jeśli przypięta encja zniknie z widoku — zawęzisz filtr, wyłączysz pigułkę jej rodzaju albo ją usuniesz — przypięcie zwalnia się samo i wraca zwykłe drzewo.`,
  },
  {
    version: "1.16.0",
    date: "2026-09-01",
    en: `**The filters now decide what you see — on Files, Hierarchy and the Graph alike.**

- Filtering the Graph or the Hierarchy to one kind used to draw the neighbours those entities pointed at as well: pick **Domain** and the owning Groups came along. Now the pills and filters select **which entities are shown**, and the Graph shows exactly the entities the Files list would return for the same query.
- A relation is drawn only when **both of its ends are shown**, so hiding a kind takes its edges with it. The relation chips still govern relations only — switching one off never removes an entity.
- The Hierarchy follows the same rule: with a container's kind filtered out, its children sit flat at the root rather than nesting under something you asked not to see.
- A referenced entity that does not exist (a **missing** node) is judged the same way — by kind, namespace and name — so it appears when you are looking at its kind, and stays out when you are not.
- One thing is no longer drawn at all: references to kinds Toadie does not store, such as a Backstage Template. No kind pill can select them, so they cannot honestly be shown as part of a filtered view.`,
    pl: `**To filtry decydują teraz o tym, co widzisz — tak samo na Plikach, Hierarchii i Grafie.**

- Zawężenie Grafu albo Hierarchii do jednego rodzaju rysowało dotąd również sąsiadów, na które te encje wskazywały: po wybraniu **Domeny** dołączały do niej Grupy będące właścicielami. Teraz pigułki i filtry wybierają, **które encje są pokazywane**, a Graf pokazuje dokładnie te encje, które lista Plików zwróciłaby dla tego samego zapytania.
- Relacja jest rysowana tylko wtedy, gdy **oba jej końce są pokazywane**, więc ukrycie rodzaju zabiera ze sobą jego krawędzie. Pigułki relacji nadal rządzą wyłącznie relacjami — wyłączenie którejś nigdy nie usuwa encji.
- Hierarchia działa tak samo: gdy rodzaj kontenera jest odfiltrowany, jego dzieci stoją płasko w korzeniu, zamiast zagnieżdżać się pod czymś, czego nie chcesz widzieć.
- Encja, do której istnieje odwołanie, ale która nie istnieje (węzeł **brakujący**), jest oceniana tak samo — po rodzaju, przestrzeni nazw i nazwie — więc pojawia się, gdy patrzysz na jej rodzaj, i nie pojawia się, gdy nie patrzysz.
- Jedno przestało być rysowane zupełnie: odwołania do rodzajów, których Toadie nie przechowuje, na przykład do szablonu Backstage. Żadna pigułka rodzaju ich nie obejmuje, więc nie da się ich uczciwie pokazać jako części odfiltrowanego widoku.`,
  },
  {
    version: "1.15.0",
    date: "2026-09-01",
    en: `**Every catalog file now keeps a history of its own changes.**

- Open a file's editor and you will find a **History** section under the form: who changed what, and when — one entry per creation, edit, repo sync and deletion, newest first.
- The history is **field by field**. An entry names the fields the save touched, and each one that has values to show gets its own line: an owner reads \`group:default/platform -> group:default/payments\`, tags read \`+billing -legacy\`. Labels and annotations name the exact entry that moved.
- Long free text — a description or an API definition — is recorded as the bare fact that it changed, never as its content, so the trail stays readable and small.
- A save that changed nothing records nothing. A sync is recorded even when the repo copy turned out to match, because pulling it is itself an event worth seeing.`,
    pl: `**Każdy plik katalogu ma teraz własną historię zmian.**

- Po otwarciu edytora pliku pod formularzem znajdziesz sekcję **Historia**: kto co zmienił i kiedy — po jednym wpisie na utworzenie, edycję, synchronizację z repozytorium i usunięcie, od najnowszych.
- Historia jest **pole po polu**. Wpis wymienia pola, których dotyczył zapis, a każde, które ma co pokazać, dostaje własną linię: właściciel to \`group:default/platform -> group:default/payments\`, tagi to \`+billing -legacy\`. Etykiety i adnotacje wskazują dokładnie ten wpis, który się zmienił.
- Długi tekst — opis albo definicja API — jest zapisywany wyłącznie jako sam fakt zmiany, nigdy jako treść, więc historia zostaje czytelna i lekka.
- Zapis, który niczego nie zmienił, nie zostawia wpisu. Synchronizacja zostawia go zawsze, nawet gdy kopia z repozytorium okazała się identyczna — samo jej pobranie warto widzieć.`,
  },
  {
    version: "1.14.3",
    date: "2026-09-01",
    en: `**A consistency pass across the whole app.**

- **Colours now say one thing everywhere**: red means blocked or destructive, orange means "saves after confirming", gray is neutral. The Errors report no longer paints every row red — waivable findings are orange, and a missing source reference (which blocks nothing) is gray. The Sync and Overwrite confirmations turned red: they overwrite the stored copy.
- **The import report links stored rows** to their editors — the "Created with findings" ones are exactly the files you go on to fix — and on **Feature flags** a user's name opens their features editor.
- Sortable table headers announce their sort direction to assistive technology, counts read naturally ("1 file checked", not "1 files"), and a duplicate key typed into a registry dialog is now flagged on the field itself.`,
    pl: `**Przegląd spójności całej aplikacji.**

- **Kolory mówią wszędzie to samo**: czerwony znaczy zablokowane lub nieodwracalne, pomarańczowy — "zapisze się po potwierdzeniu", szary jest neutralny. Raport Błędów nie maluje już każdego wiersza na czerwono — ustalenia do zatwierdzenia są pomarańczowe, a brak odniesienia do źródła (który niczego nie blokuje) jest szary. Potwierdzenia Synchronizacji i Nadpisania zrobiły się czerwone: nadpisują zapisaną kopię.
- **Raport importu linkuje zapisane wiersze** do ich edytorów — te "Utworzone z ustaleniami" to dokładnie pliki, które zaraz poprawisz — a na **Flagach funkcji** nazwa osoby otwiera jej edytor funkcji.
- Sortowalne nagłówki tabel ogłaszają kierunek sortowania technologiom asystującym, liczebniki odmieniają się naturalnie, a zduplikowany klucz wpisany w okno rejestru jest teraz oznaczany na samym polu.`,
  },
  {
    version: "1.14.2",
    date: "2026-08-31",
    en: `**Click a name to open the file.**

- On **Files** and **Hierarchy** an entity's name now opens its editor, the way it already did on the Graph and the Errors report. The Operations menu still gets you there too.
- It is an ordinary link, so it opens in a new tab with cmd/ctrl-click or the middle mouse button, and it is reachable from the keyboard.
- In the tree, placeholders for entities that are only referenced — never stored — stay plain: there is nothing to open.`,
    pl: `**Kliknij nazwę, żeby otworzyć plik.**

- Na **Plikach** i w **Hierarchii** nazwa encji otwiera teraz jej edytor — tak jak już działo się to na Grafie i w raporcie Błędów. Menu Operacje nadal też tam prowadzi.
- To zwykły odnośnik, więc otworzysz go w nowej karcie przez cmd/ctrl-kliknięcie albo środkowy przycisk myszy, i dosięgniesz go z klawiatury.
- W drzewie zastępniki encji, które są tylko przywoływane — nigdy zapisane — pozostają zwykłym tekstem: nie ma czego otwierać.`,
  },
  {
    version: "1.14.1",
    date: "2026-08-31",
    en: `**In fields that hold several values, the bad entry is now marked itself.**

- **Depends on**, **Provides APIs**, **Tags** and their siblings show each value as a pill. Until now a problem with one of them tinted the whole field, and you had to read the message underneath to work out which pill it meant.
- The offending pill is now tinted too — **orange** when it is a finding (the file still saves, after confirming), **red** when it breaks the rules and blocks the save. Hover it for the reason.
- When a field is blocked, **every** malformed entry is marked, not only the first one the message happens to name.`,
    pl: `**W polach z wieloma wartościami błędny wpis jest teraz oznaczony sam.**

- **Zależy od**, **Udostępnia API**, **Tagi** i pokrewne pokazują każdą wartość jako pigułkę. Do tej pory problem z jedną z nich barwił całe pole i trzeba było czytać komunikat pod spodem, żeby ustalić, o którą pigułkę chodzi.
- Teraz barwiona jest też sama pigułka — **pomarańczowa**, gdy to ustalenie (plik i tak się zapisze, po potwierdzeniu), **czerwona**, gdy łamie reguły i blokuje zapis. Najedź na nią, żeby poznać powód.
- Gdy pole jest zablokowane, oznaczone są **wszystkie** błędne wpisy, a nie tylko ten pierwszy, który akurat wymienia komunikat.`,
  },
  {
    version: "1.14.0",
    date: "2026-08-31",
    en: `**Problems now show on the field, not just in the list.**

- Every finding the editor reports — a reference that resolves to nothing, a tag or label the registry doesn't allow, a type outside its dictionary — is marked **on the control that caused it**, while the Findings panel keeps the full list.
- **Two colours, two meanings.** Red means the save is blocked (a required field left empty, a name that breaks the rules). Orange means the file still saves, after confirming — that is the same orange used elsewhere for "stored, with findings".
- Required fields are flagged **when you leave them**, instead of staying silent until you press Save.`,
    pl: `**Problemy widać teraz przy polu, nie tylko na liście.**

- Każde ustalenie zgłaszane przez edytor — odwołanie, które donikąd nie prowadzi, tag lub etykieta niedozwolona przez rejestr, typ spoza słownika — jest oznaczone **przy kontrolce, która je wywołała**, a panel Ustaleń nadal pokazuje pełną listę.
- **Dwa kolory, dwa znaczenia.** Czerwony oznacza, że zapis jest zablokowany (puste pole wymagane, nazwa łamiąca reguły). Pomarańczowy — że plik i tak się zapisze, po potwierdzeniu; to ten sam pomarańczowy, którego używamy dla „zapisane, z ustaleniami".
- Pola wymagane są oznaczane **w chwili opuszczenia pola**, zamiast milczeć aż do naciśnięcia Zapisz.`,
  },
  {
    version: "1.13.1",
    date: "2026-08-31",
    en: `**Fix: the editor now refreshes after Overwrite or Sync.**

- Overwriting a file with a YAML — or syncing it from its source — while its editor was open left the form showing the OLD content.
- Worse, and now fixed too: pressing **Save** afterwards wrote that old content back, silently undoing what you had just done.`,
    pl: `**Poprawka: edytor odświeża się po Nadpisaniu lub Synchronizacji.**

- Nadpisanie pliku YAML-em — albo zsynchronizowanie go ze źródłem — przy otwartym edytorze zostawiało w formularzu STARĄ treść.
- Gorzej, i to też jest naprawione: naciśnięcie **Zapisz** zapisywało wtedy tę starą treść z powrotem, po cichu cofając to, co przed chwilą zrobiłeś/zrobiłaś.`,
  },
  {
    version: "1.13.0",
    date: "2026-08-31",
    en: `**Actions that say what they act on** — and a new way to replace one file.

- **Overwrite with YAML** (new): replace a single file's content by pasting or picking a YAML. You see a line-by-line diff against the stored copy before confirming, and the file's source reference is kept.
- **Download** is now **Export as YAML**, since that is what it produces.
- **Import YAML** is now **Import new YAML** — it only ever adds files, and never overwrites an existing one.
- **Sync from repo** is now **Sync from source**, and it no longer disappears on a file without a source: it is greyed out instead, so you can see the option exists and what it needs.
- **The editor gained the same three actions**, plus a line telling you when the file was last synced and whether it has changed since.
- The bottom **Export YAML** button is gone. It exported the whole workspace rather than a file, which the label never said; per-file export now lives in the row's Operations menu.`,
    pl: `**Akcje, które mówią, na czym działają** — i nowy sposób na podmianę pojedynczego pliku.

- **Nadpisz plikiem YAML** (nowość): zastąp treść jednego pliku, wklejając YAML lub wybierając plik. Przed potwierdzeniem widzisz różnice linia po linii wobec zapisanej kopii, a odwołanie do źródła zostaje zachowane.
- **Pobierz** to teraz **Eksportuj jako YAML** — bo dokładnie to robi.
- **Importuj YAML** to teraz **Importuj nowy YAML** — import wyłącznie dodaje pliki i nigdy nie nadpisuje istniejącego.
- **Synchronizuj z repozytorium** to teraz **Synchronizuj ze źródłem** i nie znika już przy pliku bez źródła: jest wyszarzone, więc widzisz, że opcja istnieje i czego wymaga.
- **Edytor dostał te same trzy akcje**, a do tego informację, kiedy plik był ostatnio synchronizowany i czy od tego czasu się zmienił.
- Dolny przycisk **Eksportuj YAML** zniknął. Eksportował cały obszar roboczy, a nie plik — czego etykieta nie mówiła; eksport pojedynczego pliku jest teraz w menu Operacje w wierszu.`,
  },
  {
    version: "1.12.0",
    date: "2026-08-31",
    en: `**Namespaces on the graph** — the Graph page now shows where one namespace ends and the next begins.

- When the graph spans **more than one namespace**, each is drawn inside its own labelled frame.
- The automatic layout **keeps a namespace's entities together**, so the frames are readable instead of overlapping boxes drawn around scattered nodes.
- In **Manual** layout, a frame follows what you do: drag an entity anywhere and its namespace's frame stretches to keep containing it. Dragging never changes which namespace something belongs to — that comes from the file itself.
- A workspace using a single namespace looks exactly as before: one frame around everything would say nothing, so none is drawn.`,
    pl: `**Przestrzenie nazw na grafie** — strona Graf pokazuje teraz, gdzie kończy się jedna przestrzeń nazw, a zaczyna kolejna.

- Kiedy graf obejmuje **więcej niż jedną przestrzeń nazw**, każda jest rysowana we własnej, opisanej ramce.
- Automatyczny układ **trzyma encje jednej przestrzeni nazw razem**, dzięki czemu ramki są czytelne, zamiast obejmować rozrzucone węzły.
- W układzie **Ręcznym** ramka podąża za Tobą: przeciągnij encję gdziekolwiek, a ramka jej przestrzeni nazw rozciągnie się, żeby ją objąć. Przeciąganie nigdy nie zmienia przynależności — ta wynika z samego pliku.
- Obszar roboczy z jedną przestrzenią nazw wygląda dokładnie jak dotąd: ramka wokół wszystkiego nic by nie mówiła, więc jej nie ma.`,
  },
  {
    version: "1.11.3",
    date: "2026-08-31",
    en: `**Clearer graph nodes** — the boxes on the Graph page say something useful now.

- Each node shows its **type** (service, database, openapi…) where the kind has one, instead of the namespace — which read "default" on almost every file.
- **Long names no longer disappear under the kind badge.** The name now shortens with an ellipsis and stops where the badge begins.
- **Hover a node's name** for the full picture: name, namespace, title and tags.`,
    pl: `**Czytelniejsze węzły grafu** — prostokąty na stronie Graf wreszcie coś mówią.

- Każdy węzeł pokazuje swój **typ** (service, database, openapi…) tam, gdzie dany rodzaj go ma, zamiast przestrzeni nazw — która przy niemal każdym pliku brzmiała „default".
- **Długie nazwy nie chowają się już pod odznaką rodzaju.** Nazwa skraca się wielokropkiem i kończy tam, gdzie zaczyna się odznaka.
- **Najedź na nazwę węzła**, żeby zobaczyć całość: nazwę, przestrzeń nazw, tytuł i tagi.`,
  },
  {
    version: "1.11.2",
    date: "2026-08-31",
    en: `**A vocabulary out of the box** — new environments no longer start with empty registries.

- **Labels, tags and annotation keys ship filled in.** Until now all three started empty, which meant no file could carry a label, a tag or an annotation until an administrator defined one. There are now eight label keys (exposure, hosting model, data classification, GDPR, PCI DSS, criticality tier, support mode, technology status), four tag categories (Languages, Framework, Database, Events) and four \`backstage.io\` annotation keys.
- **Types and lifecycles are curated.** Each kind's type list is tuned to a real landscape, and **sunsetting** joins the lifecycles, which now read in order: experimental → production → sunsetting → deprecated.
- **A second namespace, \`external\`**, for the systems you depend on but do not own. \`default\` stays the default.
- **A sample landscape to load.** \`sample-data/catalog-info.yaml\` holds 34 entities across all seven kinds, speaking only the seeded vocabulary — import it to see the Files list, Graph, Hierarchy and Errors report with something real in them.
- Administrators keep full control: every seeded entry is an ordinary row that can be edited, reordered or removed.`,
    pl: `**Słownictwo od razu po instalacji** — nowe środowiska nie startują już z pustymi rejestrami.

- **Etykiety, tagi i klucze adnotacji są od razu wypełnione.** Dotąd wszystkie trzy startowały puste, więc żaden plik nie mógł nieść etykiety, tagu ani adnotacji, dopóki administrator czegoś nie zdefiniował. Teraz jest osiem kluczy etykiet (ekspozycja, model hostingu, klasyfikacja danych, RODO, PCI DSS, poziom krytyczności, tryb wsparcia, status technologii), cztery kategorie tagów (Languages, Framework, Database, Events) i cztery klucze adnotacji \`backstage.io\`.
- **Typy i cykle życia są wykuratorowane.** Lista typów każdego rodzaju jest dopasowana do realnego krajobrazu, a do cykli życia dołącza **sunsetting** — kolejność czyta się teraz jako: experimental → production → sunsetting → deprecated.
- **Druga przestrzeń nazw, \`external\`**, dla systemów, od których zależysz, ale ich nie posiadasz. \`default\` pozostaje domyślna.
- **Przykładowy krajobraz do wczytania.** \`sample-data/catalog-info.yaml\` zawiera 34 encje wszystkich siedmiu rodzajów, mówiące wyłącznie zasianym słownictwem — zaimportuj go, żeby zobaczyć listę Plików, Graf, Hierarchię i raport Błędów z realną zawartością.
- Administratorzy zachowują pełną kontrolę: każdy zasiany wpis to zwykły wiersz, który można edytować, przestawić lub usunąć.`,
  },
  {
    version: "1.11.1",
    date: "2026-08-30",
    en: `**Quality pass** — a full check-up of the new sync feature and its surroundings.

- The Sync-from-repo dialog can no longer be dismissed mid-sync (Esc or a click outside used to lose the result), confirms faster, and reads better with a keyboard and screen reader (the diff pane is focusable and announced).
- Clearer wording: the dialog now says "stored copy" and "Toadie" instead of "DB", and finding counts read naturally in both languages.
- Timestamp columns on the Files list are consistent: both Updated and Last sync show the precise date and time on hover.
- Behind the scenes: a successful fetch from a repository URL is now audit-logged like a blocked one, and the audit trail uses one consistent field for waived findings.`,
    pl: `**Przegląd jakości** — pełna kontrola nowej synchronizacji i jej otoczenia.

- Okna Synchronizacji z repozytorium nie da się już zamknąć w trakcie synchronizacji (Esc lub kliknięcie obok potrafiło zgubić wynik), potwierdzenie działa szybciej, a obsługa klawiaturą i czytnikiem ekranu jest lepsza (panel różnic da się sfokusować i jest odczytywany).
- Czytelniejsze teksty: okno mówi teraz o „zapisanej kopii" i „Toadie" zamiast o „bazie", a liczby ustaleń odmieniają się naturalnie w obu językach.
- Kolumny z datami na liście Plików są spójne: zarówno Zaktualizowano, jak i Ostatnia synchronizacja pokazują dokładną datę i godzinę po najechaniu.
- Od zaplecza: udane pobranie z adresu repozytorium trafia teraz do dziennika audytu tak samo jak zablokowane, a dziennik używa jednego spójnego pola dla pominiętych ustaleń.`,
  },
  {
    version: "1.11.0",
    date: "2026-08-30",
    en: `**Source references & repo sync** — tie each file to its copy in a Git repository.

- Every file can carry a **source file URL** (its copy in a GitLab/GitHub repo): set it in the editor's new Source section, or import from a URL — imported files get the reference automatically and start synced.
- The Files list shows a new **Last sync** column (sortable): no source, never synced, or how long ago — with a "Local changes" marker when the DB copy moved since.
- **Sync from repo** in the row's Operations menu fetches the repo copy, shows which side changed (repo, DB, or both) and a line-by-line diff, and — after your confirmation — overwrites the DB copy. Syncing the other way (DB → repo) stays in your hands.
- A file without a source reference shows up on the Errors report as **No source reference** (its own filter pill).`,
    pl: `**Odnośniki do źródeł i synchronizacja z repozytorium** — powiąż każdy plik z jego kopią w repozytorium Git.

- Każdy plik może mieć **adres URL pliku źródłowego** (jego kopii w repozytorium GitLab/GitHub): ustaw go w nowej sekcji Źródło w edytorze albo zaimportuj plik z adresu URL — zaimportowane pliki dostają odnośnik automatycznie i są od razu zsynchronizowane.
- Lista Plików ma nową kolumnę **Ostatnia synchronizacja** (z sortowaniem): brak źródła, nigdy nie zsynchronizowano albo jak dawno temu — ze znacznikiem „Zmiany lokalne", gdy kopia w bazie zmieniła się od tego czasu.
- **Synchronizuj z repozytorium** w menu Operacje wiersza pobiera kopię z repozytorium, pokazuje, po której stronie są zmiany (repozytorium, baza lub obie) oraz różnice linia po linii, a po Twoim potwierdzeniu nadpisuje kopię w bazie. Synchronizację w drugą stronę (baza → repozytorium) wykonujesz samodzielnie.
- Plik bez odnośnika do źródła pojawia się w raporcie błędów jako **Brak odnośnika do źródła** (z własną pigułką filtra).`,
  },
  {
    version: "1.10.0",
    date: "2026-08-30",
    en: `**Kind tiers** — every kind now shows its fill-in priority.

- The model is big; you won't fill everything at once. Tiers say where to start: **tier 1** — Domain, System, Group; **tier 2** — Component; **tier 3** — Resource, API; **tier 4** — User.
- A small numbered dot before every kind name marks its tier — on the kind pills, the Files, Hierarchy, Graph, Errors, and import views, the editor's Kind picker, and the registry pages. Hover it for a reminder.
- Purely visual: nothing about validation or saving changes — lower tiers first is a recommendation, not a rule.`,
    pl: `**Poziomy rodzajów** — każdy rodzaj pokazuje teraz swój priorytet uzupełniania.

- Model jest duży; nie uzupełnisz wszystkiego naraz. Poziomy podpowiadają, od czego zacząć: **poziom 1** — Domain, System, Group; **poziom 2** — Component; **poziom 3** — Resource, API; **poziom 4** — User.
- Mała numerowana kropka przed nazwą rodzaju oznacza jego poziom — na pigułkach rodzajów, w widokach Plików, Hierarchii, Grafu, Błędów i importu, w wyborze rodzaju w edytorze oraz na stronach rejestrów. Najedź na nią, by zobaczyć przypomnienie.
- Zmiana czysto wizualna: walidacja i zapisywanie działają bez zmian — „najpierw niższe poziomy" to zalecenie, nie reguła.`,
  },
  {
    version: "1.9.0",
    date: "2026-08-30",
    en: `**Lenses** — save your filters, name them, share them.

- A lens is a saved snapshot of the filter set (name, namespace, kind pills, type, lifecycle, owner, tag, label) — pick one from the new combo box next to the Filter button on the Hierarchy, Files, Graph, and Errors views, and the filters apply instantly.
- Lenses are shared between those views: save one on Hierarchy, apply it on Files or Graph.
- Each lens is **private** (only you see it) or **public** (everyone sees it, grouped and labeled in the picker; only its creator can change it).
- Overwrite a lens with your current filters, rename it, flip its visibility, or delete it from the actions menu; a "Modified" badge shows when your filters have drifted from the selected lens.`,
    pl: `**Soczewki** — zapisuj filtry, nazywaj je i udostępniaj.

- Soczewka to zapisany zestaw filtrów (nazwa, przestrzeń nazw, pigułki rodzajów, typ, cykl życia, właściciel/właścicielka, tag, etykieta) — wybierz ją z nowego pola wyboru obok przycisku Filtry w widokach Hierarchii, Plików, Grafu i Błędów, a filtry zastosują się od razu.
- Soczewki są wspólne dla tych widoków: zapisz na Hierarchii, zastosuj na Plikach lub Grafie.
- Każda soczewka jest **prywatna** (widzisz ją tylko Ty) lub **publiczna** (widzą ją wszyscy, pogrupowaną i oznaczoną w polu wyboru; zmieniać może ją tylko osoba, która ją utworzyła).
- Z menu akcji nadpiszesz soczewkę bieżącymi filtrami, zmienisz jej nazwę i widoczność albo ją usuniesz; plakietka „Zmieniona" pokazuje, że filtry odbiegły od wybranej soczewki.`,
  },
  {
    version: "1.8.0",
    date: "2026-08-30",
    en: `The Cross-check page is now **Errors** — and it catches everything.

- The page (now at /errors) reports every error class in your files: unresolved/wrong/self references, registry violations (labels, annotations, tags, types, lifecycles), and two new classes — files whose stored structure no longer passes validation, and files whose namespace was removed from the dictionary.
- The same filters as the Files and Hierarchy views (name, namespace, kind pills, type, lifecycle, owner, tag, label) narrow the report.
- New **Error types** pills let you show or hide whole error classes at a glance.`,
    pl: `Strona Weryfikacji to teraz **Błędy** — i wychwytuje wszystko.

- Strona (teraz pod /errors) raportuje każdą klasę błędów w plikach: nierozwiązane/błędne/własne odwołania, naruszenia rejestrów (etykiety, adnotacje, tagi, typy, cykle życia) oraz dwie nowe klasy — pliki, których zapisana struktura nie przechodzi już walidacji, i pliki, których przestrzeń nazw została usunięta ze słownika.
- Te same filtry co w widokach Plików i Hierarchii (nazwa, przestrzeń nazw, pigułki rodzajów, typ, cykl życia, właściciel/właścicielka, tag, etykieta) zawężają raport.
- Nowe pigułki **Rodzaje błędów** pozwalają jednym kliknięciem pokazać lub ukryć całe klasy błędów.`,
  },
  {
    version: "1.7.1",
    date: "2026-08-30",
    en: `Manual graph dragging is now fluent.

- Dragging a node in the Graph page's **Manual** mode no longer makes the canvas flicker or disappear mid-drag — nodes follow the pointer smoothly and stay visible the whole time.`,
    pl: `Ręczne przeciąganie w grafie jest teraz płynne.

- Przeciąganie węzła w trybie **Ręcznym** strony Grafu nie powoduje już migotania ani znikania obszaru roboczego w trakcie ruchu — węzły płynnie podążają za wskaźnikiem i pozostają cały czas widoczne.`,
  },
  {
    version: "1.7.0",
    date: "2026-08-30",
    en: `Arrange the graph your way.

- The Graph page now has two layout modes: **Auto** (the computed layout, as before) and **Manual** — drag nodes wherever you like and they stay put.
- Your arrangement is saved to your account, so it follows you across browsers and devices; **Reset layout** starts you over from the computed layout.`,
    pl: `Ułóż graf po swojemu.

- Strona Grafu ma teraz dwa tryby układu: **Automatyczny** (wyliczany układ, jak dotychczas) i **Ręczny** — przeciągnij węzły, gdzie chcesz, a zostaną na miejscu.
- Twój układ zapisuje się na koncie, więc podąża za Tobą między przeglądarkami i urządzeniami; **Resetuj układ** zaczyna od nowa od wyliczonego układu.`,
  },
  {
    version: "1.6.0",
    date: "2026-08-30",
    en: `Try an import before committing.

- The import page gains a **Check** button: the same per-document report the real import gives — would be created, would carry findings, already exists, invalid — computed without storing anything.
- Happy with the preview? Import follows with one click on the same batch.`,
    pl: `Wypróbuj import, zanim się zdecydujesz.

- Strona importu zyskuje przycisk **Sprawdź**: ten sam raport dla każdego dokumentu, który daje prawdziwy import — zostałby utworzony, miałby zastrzeżenia, już istnieje, nieprawidłowy — policzony bez zapisywania czegokolwiek.
- Podgląd się zgadza? Import robisz jednym kliknięciem na tej samej partii.`,
  },
  {
    version: "1.5.0",
    date: "2026-08-30",
    en: `Toadie speaks your language.

- Your language is now a saved preference: pick it once in the header menu and every device you sign in on comes up in it.
- Every email Toadie sends — the password reset, the sign-in code — arrives in your language too.
- Admins can set a language when creating a user and fix it later in the user editor.`,
    pl: `Toadie mówi w Twoim języku.

- Język jest teraz zapisanym ustawieniem: wybierz go raz w menu nagłówka, a każde urządzenie, na którym się logujesz, uruchomi się w nim.
- Każdy e-mail od Toadie — reset hasła, kod logowania — również przychodzi w Twoim języku.
- Administratorzy/ki mogą ustawić język przy zakładaniu konta i poprawić go później w edytorze użytkownika/czki.`,
  },
  {
    version: "1.4.0",
    date: "2026-08-29",
    en: `Kind pills, always at hand.

- The **Kind** pills moved out of the collapsible filter panel — they now sit right above the Files list, the Hierarchy tree, and the Graph canvas, always visible.
- They work as a visibility switch: every kind starts ON, each view remembers your choice, and with all pills off the view simply shows nothing.`,
    pl: `Pigułki rodzajów zawsze pod ręką.

- Pigułki **Rodzaj** wyprowadziły się ze zwijanego panelu filtrów — siedzą teraz tuż nad listą Plików, drzewem Hierarchii i płótnem Grafu, zawsze widoczne.
- Działają jak przełącznik widoczności: każdy rodzaj startuje włączony, każdy widok pamięta Twój wybór, a przy wszystkich pigułkach wyłączonych widok po prostu nic nie pokazuje.`,
  },
  {
    version: "1.3.0",
    date: "2026-08-29",
    en: `Tidier filters, lists, and menu.

- The **Kind** filter is a row of pills now — pick any combination of kinds at once (Files, Hierarchy, and Graph alike).
- The **Type** filter groups its options by kind, the way tags group by category.
- The Files table drops its Tags column — tags stay a filter, the rows get the width back.
- The Graph page's relation pills carry a caption and speak in relationships ("Owned by", "Part of system") instead of entity names, and the page moved to */graph*.
- The side menu is grouped: **Dictionaries** (Namespaces, Types, Lifecycles) and **Metadata** (Labels, Tags, Annotations).`,
    pl: `Porządek w filtrach, listach i menu.

- Filtr **Rodzaj** to teraz rząd pigułek — wybierasz dowolną kombinację rodzajów naraz (Pliki, Hierarchia i Graf tak samo).
- Filtr **Typ** grupuje opcje według rodzaju, tak jak tagi grupują się według kategorii.
- Tabela Plików traci kolumnę tagów — tagi pozostają filtrem, a wiersze odzyskują szerokość.
- Pigułki relacji na stronie Grafu mają podpis i mówią relacjami („Własność", „Należy do systemu") zamiast nazwami encji, a strona przeniosła się pod */graph*.
- Menu boczne jest pogrupowane: **Słowniki** (Przestrzenie nazw, Typy, Cykle życia) i **Metadane** (Etykiety, Tagi, Adnotacje).`,
  },
  {
    version: "1.2.0",
    date: "2026-08-29",
    en: `Find your files faster.

- The Files list gains **type**, **lifecycle**, **owner**, and **label** filters beside the existing name, namespace, kind, and tag ones — the owner picker understands every way a file may spell its owner, and a label can be filtered by key alone or by chosen values.
- The **Hierarchy** and **Graph** views carry the same full filter panel now, narrowing which files are expanded while everything they reference stays visible.
- Shorter addresses: the app now lives under */files* (the API moved to */api/v1/files* with it).`,
    pl: `Szybciej znajduj swoje pliki.

- Lista Pliki zyskuje filtry **typu**, **cyklu życia**, **właściciela/ki** i **etykiet** obok dotychczasowych: nazwy, przestrzeni nazw, rodzaju i tagu — wybór właściciela/ki rozumie każdy zapis odwołania, a etykietę można filtrować samym kluczem albo wybranymi wartościami.
- Widoki **Hierarchia** i **Graf** mają teraz ten sam pełny panel filtrów, zawężający rozwijane pliki, podczas gdy wszystko, do czego się odwołują, pozostaje widoczne.
- Krótsze adresy: aplikacja mieszka teraz pod */files* (API przeniosło się razem z nią pod */api/v1/files*).`,
  },
  {
    version: "1.1.0",
    date: "2026-08-29",
    en: `Saving with findings, and this very page.

- A save that fails the reference or registry checks now asks for confirmation instead of refusing outright — *Save anyway* stores the file, and the Cross-check page tracks every waived finding until you fix it.
- Import always stores flawed documents ("Created with findings"), so a big batch can land first and be repaired incrementally.
- Cross-check now covers the label, annotation, tag, type, and lifecycle rules too — one workspace health report.
- The changelog you are reading, with the what's-new dot on the version stamp.`,
    pl: `Zapisywanie z zastrzeżeniami — oraz ta właśnie strona.

- Zapis, który nie przechodzi kontroli odwołań lub rejestrów, prosi teraz o potwierdzenie zamiast odmawiać — *Zapisz mimo to* zachowuje plik, a strona Weryfikacja śledzi każde zastrzeżenie, dopóki go nie poprawisz.
- Import zawsze zapisuje wadliwe dokumenty („Utworzono z zastrzeżeniami"), więc duża partia może najpierw trafić do środka, a poprawki robisz stopniowo.
- Weryfikacja obejmuje teraz także reguły etykiet, adnotacji, tagów, typów i cykli życia — jeden raport zdrowia przestrzeni roboczej.
- Historia zmian, którą właśnie czytasz, z kropką nowości na stemplu wersji.`,
  },
  {
    version: "1.0.0",
    date: "2026-08-29",
    en: `The 1.0 milestone.

- The new **Hierarchy** view at the root: the workspace as collapsible containment trees (systems holding components, components holding subcomponents, groups holding members) with the full file operations on every row.
- Clearer navigation: *Files*, *Graph*, and *Hierarchy*.
- A security and consistency check-up across the whole stack: request size limits, hardened login timing, stricter token rules, and uniform error hints.`,
    pl: `Kamień milowy 1.0.

- Nowy widok **Hierarchia** na stronie głównej: przestrzeń robocza jako zwijane drzewa zawierania (systemy z komponentami, komponenty z podkomponentami, grupy z członkiniami/członkami) z pełnymi operacjami na plikach w każdym wierszu.
- Czytelniejsza nawigacja: *Pliki*, *Graf* i *Hierarchia*.
- Przegląd bezpieczeństwa i spójności całego stosu: limity wielkości żądań, utwardzone czasy logowania, ostrzejsze reguły tokenów i ujednolicone podpowiedzi błędów.`,
  },
  {
    version: "0.9.0",
    date: "2026-08-29",
    en: `The last three registries, and list polish.

- Per-kind **type** dictionaries, the global **lifecycles** list, and the **annotation key** registry — every constrained field now has its admin page.
- No entity may reference itself any more.
- The Files list shows titles and tags, filters by tag, and bundles row actions under one Operations menu.`,
    pl: `Trzy ostatnie rejestry i szlif listy.

- Słowniki **typów** per rodzaj, globalna lista **cykli życia** i rejestr **kluczy adnotacji** — każde ograniczone pole ma teraz swoją stronę administracyjną.
- Żadna encja nie może już odwoływać się do samej siebie.
- Lista Pliki pokazuje tytuły i tagi, filtruje po tagu i zbiera akcje wiersza w jednym menu Operacje.`,
  },
  {
    version: "0.8.0",
    date: "2026-08-28",
    en: `Per-user feature flags and a second factor.

- Administrators can enable or disable features per user, singly or in bulk.
- Opt-in email MFA: with the flag on, signing in asks for a 6-digit code delivered to your inbox.`,
    pl: `Flagi funkcji per użytkowniczka/użytkownik i drugi składnik.

- Administratorki/administratorzy mogą włączać i wyłączać funkcje pojedynczo lub hurtowo.
- Opcjonalne MFA e-mailem: z włączoną flagą logowanie prosi o 6-cyfrowy kod dostarczony na skrzynkę.`,
  },
  {
    version: "0.7.0",
    date: "2026-08-28",
    en: `Tags, strict references, and email.

- Admin-curated **tag categories**: files may carry only registered tags allowed for their kind.
- Every entity reference must now resolve to a stored entity of an allowed kind, and the pickers insert full identities.
- Outbound email arrived, and with it self-service password reset from the sign-in page.`,
    pl: `Tagi, ścisłe odwołania i e-mail.

- **Kategorie tagów** pod opieką administracji: pliki mogą nosić tylko zarejestrowane tagi dozwolone dla ich rodzaju.
- Każde odwołanie do encji musi teraz rozwiązywać się do zapisanej encji dozwolonego rodzaju, a wybieraki wstawiają pełne tożsamości.
- Pojawił się e-mail wychodzący, a wraz z nim samodzielny reset hasła ze strony logowania.`,
  },
  {
    version: "0.6.0",
    date: "2026-08-27",
    en: `Namespaces and labels get their registries.

- The **namespaces** dictionary: catalog files live only in admin-defined namespaces, with one flagged as the default for blank entries.
- The **label** registry: each label is a key with a closed value list and the kinds it applies to.`,
    pl: `Przestrzenie nazw i etykiety dostają rejestry.

- Słownik **przestrzeni nazw**: pliki katalogu żyją tylko w przestrzeniach zdefiniowanych przez administrację, z jedną oznaczoną jako domyślna dla pustych wpisów.
- Rejestr **etykiet**: każda etykieta to klucz z zamkniętą listą wartości i rodzajami, których dotyczy.`,
  },
  {
    version: "0.5.0",
    date: "2026-08-23",
    en: `The YAML round trip.

- Import a multi-document catalog-info.yaml — each document reports its own result row.
- Export the whole workspace (or one namespace) as a single YAML file.
- Fetch a catalog file straight from a public URL, with the server guarding the request.`,
    pl: `Podróż YAML w obie strony.

- Import wielodokumentowego catalog-info.yaml — każdy dokument raportuje własny wiersz wyniku.
- Eksport całej przestrzeni roboczej (albo jednej przestrzeni nazw) jako pojedynczy plik YAML.
- Pobieranie pliku katalogu wprost z publicznego adresu URL, z żądaniem chronionym po stronie serwera.`,
  },
  {
    version: "0.4.0",
    date: "2026-08-23",
    en: `All seven kinds, and people management.

- The editor speaks every landscape kind: Component, API, System, Domain, Resource, Group, and User, with per-kind fields and rules.
- Reference fields suggest the stored entities they may point at.
- User management for administrators, with client-generated one-time-reveal passwords.`,
    pl: `Wszystkie siedem rodzajów i zarządzanie ludźmi.

- Edytor zna każdy rodzaj krajobrazu: Component, API, System, Domain, Resource, Group i User, z polami i regułami per rodzaj.
- Pola odwołań podpowiadają zapisane encje, na które mogą wskazywać.
- Zarządzanie użytkowniczkami/użytkownikami dla administracji, z hasłami generowanymi po stronie klienta i pokazywanymi jednorazowo.`,
  },
  {
    version: "0.3.0",
    date: "2026-08-23",
    en: `Cross-checking and the graph.

- The Cross-check report resolves every reference in the workspace, and the editor gained a live findings panel.
- The relationship graph draws the whole workspace as nodes and reference edges.`,
    pl: `Weryfikacja i graf.

- Raport Weryfikacja rozwiązuje każde odwołanie w przestrzeni roboczej, a edytor zyskał panel zastrzeżeń na żywo.
- Graf relacji rysuje całą przestrzeń roboczą jako węzły i krawędzie odwołań.`,
  },
  {
    version: "0.2.0",
    date: "2026-08-23",
    en: `The visual catalog editor.

- Create Backstage Component files in a form with a live YAML preview, browse them in a filterable list, and download the rendered catalog-info.yaml.`,
    pl: `Wizualny edytor katalogu.

- Tworzenie plików Component Backstage w formularzu z podglądem YAML na żywo, przeglądanie ich na filtrowanej liście i pobieranie wyrenderowanego catalog-info.yaml.`,
  },
  {
    version: "0.1.0",
    date: "2026-08-22",
    en: `The skeleton.

- The full stack: a Kotlin/Ktor server, a React SPA, sign-in with token refresh, a bootstrap administrator, quality gates on every layer, and a one-command Docker Compose stack.`,
    pl: `Szkielet.

- Pełny stos: serwer Kotlin/Ktor, SPA w React, logowanie z odświeżaniem tokenów, startowe konto administracyjne, bramki jakości na każdej warstwie i stos Docker Compose na jedną komendę.`,
  },
];
