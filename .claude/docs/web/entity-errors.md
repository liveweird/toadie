# The Entity errors page (`web/`)

Part of the frontend guide; the rules every page shares are in [`web/CLAUDE.md`](../../../web/CLAUDE.md).

## Entity errors (`pages/EntityErrors.tsx`, v2.5.0)

The Port world's workspace-wide Errors report at `/ontology/errors` — `pages/Errors.tsx`'s twin
one level over, `GET /api/v1/entities/errors` in place of `GET /files/errors`, nav leaf right
after Entity matrix in `appShell.section.dataModel` (`utils/ontologyLinks.ts#ontologyErrorsPath`).
Five finding classes in ONE table, `utils/entityErrorClasses.ts#ENTITY_ERROR_CLASSES`: `stale`
(the same `EntityFindingCode`s a strict entity save already enforces — red, HARD on the
entity's next save), `ownership` (an Inherited entity's unresolved effective team, or a
blueprint whose `ownership.path` can never resolve — orange, report-only), `computed` (a
blueprint's mirror/aggregation/calculation property gone stale or uncompilable — orange,
report-only), `queries` (a visible saved entity query that no longer parses/validates —
orange, report-only), and `source` (2.9.1 — an entity or blueprint with no `sourceUrl` reference — gray, the
catalog Errors report's own `source` class one level down: an optional reference's absence, not
a defect, badged "No source"; the chip hides a blueprint row whose only finding is `SOURCE_MISSING`).
`classOfEntityCode` classifies every `EntityFinding.code` on
entity AND blueprint rows (they share ONE code vocabulary);
every saved-query row's diagnostics count as `queries` regardless of their own disjoint
`QueryDiagnostic` code. Since 2.46.0 a `checks` class (orange, report-only) holds every `CHECK_MATCHED`
finding: an entity an ADMIN-marked check query returned, labelled "Matched by a check" with the query's NAME
in the finding's field column (`classOfEntityCode` names the code — the default is the red `stale`, so a new
report-only code must be named there). The check's own saved-query row carries a violet "Check" badge
(`SavedQueryErrorRow.check`) and its evaluation refusals (`CHECK_NOT_EVALUATED`, `CHECK_TOO_BROAD`,
`DEADLINE_EXCEEDED`, …) as ordinary saved-query diagnostics, so they stay with the `queries` chip; the server
rules and the table are `.claude/docs/port-data-model.md` "Check queries on the Errors report". A stored class
filter written before 2.46.0 does not list `checks` and, having no record of the classes it knew, keeps it hidden:
such a user switches the Checks chip on once (the `rules` chip precedent; classes added from 2.68.0 on are shown,
below). Since 2.68.0 a `repository` class (orange, report-only, chip "Shared repository") holds every
`REPOSITORY_SHARED` finding: an entity whose canonical repository address another entity holds, labelled "Repository
address shared" with the `properties.<repository property>` field and a localized sentence (a monorepo may share an address
on purpose, so it is not worded as a mistake; the server's own message, naming the other holders, is the badge's tooltip only).
Under the sentence the row shows the address and the other holders (`SharedRepositoryDetail` in `pages/EntityErrors.tsx`), read from the
row's structured `sharedRepository` member (`{repository, others: ≤3 {id, blueprint, identifier}, more}`, REST only) and never parsed
out of the English message: each holder is an `EntityRefLink` (the identity-path `entityViewPath`, so the link survives a re-import)
behind a dim `blueprint/`, then "and N more" with Polish plural forms (`entityErrors.sharedRepository.more_*`). Every part wraps
(`overflowWrap: anywhere`) and sits in the row's flow, so a long address never widens the table and the virtualized row is measured with it.
The server sends it only while ADR conformance is on, so the chip is hidden otherwise (`EntityErrorsSummaryStrip`, the `rules`
chip's gate). **A class the stored filter does not know yet is shown** (2.68.0, `hooks/useEntityErrorClasses.ts`,
`effectiveEntityErrorClasses`): the shown list is stored beside a record of the classes it was written knowing
(`entityErrors.filter.knownClasses`), every chip change writes both, and a list with no record is taken to have known every class that existed
before 2.68.0, so existing choices are kept (a class hidden then stays hidden, `repository` appears) while a hidden `repository` survives a reload.
A later release that adds a class needs no migration for this to hold.

**REPORTED vs SHOWN, restated one level over.** The row-mode toolbar composes
`FilterPanel storageKey="entityErrors"` directly (no `CatalogToolbar`/`EntityGraphToolbar`
wrapper — this page needs neither header mode nor a Query section) with
`EntityGraphFilterControls` (Search + Team) inside and `BlueprintPills` as `trailing`, exactly
the Files/Errors row-mode shape one level down. `blueprint`/`q`/`team` narrow which entity AND
blueprint rows are REPORTED; reference/target resolution stays workspace-wide (`narrowTargets`),
so narrowing the report never manufactures a finding a wider view wouldn't also show. Saved
queries are NEVER narrowed by these three filters — only by the caller's own visibility (own +
everyone's PUBLIC) — so hiding every blueprint pill still reports every visible broken saved
query; `noBlueprints` (the shared blueprint-pills rule) requests a guaranteed-unknown
blueprint id so the server skips entity/blueprint materialization but still returns the
saved-query set in the SAME response. The page immediately masks previously loaded
entity/blueprint rows and counts while that request is pending. The class chips
(`components/EntityErrorsSummaryStrip.tsx`) filter individual findings/diagnostics
client-side, exactly like the Backstage Errors report's own class chips — a row with zero
findings left after the class filter is omitted entirely, mirroring the server's own
zero-findings-are-omitted rule.

**One shared summary-strip shape, two adapters.** `components/ReportSummaryStrip.tsx`
(extracted from `ErrorsSummaryStrip.tsx`, JSX verbatim so the Backstage Errors page's DOM and
tests stay unchanged) renders the stat tiles + class-chip row generically over a class type
parameter; `EntityErrorsSummaryStrip` is its Port adapter (tiles: entities checked, blueprints
checked, errors shown).

**Localized codes, not raw server text.** Every finding/diagnostic renders a colored `Badge`
carrying the LOCALIZED code label (`entityErrors.code.<CODE>`, `colorOfEntityClass` for the
color), a dimmed `field`, and a localized one-sentence explanation
(`entityErrors.explain.<CODE>`) — the server's own `message` rides the badge's native `title`
(hover) instead of the visible text, the REVERSE of the Backstage Errors report's convention
(there the STATIC explanation is the hover text and only `STRUCTURE_INVALID` shows the
server's message inline), since here the localized explanation is always worth showing and the
server message is often a raw jq compile error better kept as a tooltip. `entityErrors.json`
carries `code.`/`explain.` entries for the UNION of `EntityFindingCode` (27 values, since 2.9.1's `SOURCE_MISSING`) and
`QueryDiagnostic`'s parse/validate-and-evaluation codes (17 values) — two codes
(`UNKNOWN_PROPERTY`, `UNKNOWN_RELATION`) exist in BOTH vocabularies and deliberately share one
generic entry, since the wording ("isn't declared where it's used") reads correctly in either
context. `locales/entityErrorsCodes.test.ts` extracts both unions straight from `schema.ts`'s
raw text (the `locales/unusedKeys.test.ts` `import.meta.glob` idiom) and asserts every code has
both keys — a spec change that adds a code fails this test before it ever reaches review.

**Saved-query diagnostics reuse the query bar's own keys.** A saved-query row's diagnostics
render through the SAME `entityQuery.position`/`entityQuery.didYouMean` i18n keys the
`EntityQueryBar`'s CodeMirror gutter uses — one vocabulary for "line L, column C" and "Did you
mean `x`?" across both surfaces.

**Open in graph** (`entityErrors.openInGraph`) hands a broken saved query to the canvas the
way `components/EntityQueryPicker.tsx` does: it writes `entityQuery.account.<userId>.picked` (so the picker
shows it selected), calls `useEntityQuery().runText(row.query)` (setting the shared draft AND
applied text, opening the Query section), and navigates to the Entity graph — the graph then
answers its own `EntityQueryInvalid` `400` with the same diagnostics the report already showed,
and the bar becomes the live editing surface for fixing them.

**Query key.** `["entities", "errors", filters.values]`, the `useEntityGraphFilterState`
shape one level down from the Entity graph's `["entities", "graph", filters.values, ...]` — no
shared invalidation prefix with the entity list/graph queries exists yet (a future entity
mutation that should refresh this report invalidates `["entities"]` broadly, same as any other
`["entities", ...]`-keyed query).

**Windowed above 300 rows (2.20.1).** The entity, blueprint and saved-query rows are concatenated into ONE indexed list
(keys `entity-<id>` / `blueprint-<id>` / `savedQuery-<id>` preserved) and rendered through the same `useVirtualRows` +
`VirtualSpacerRow` + `VirtualTableFrame` trio as the catalog Errors table (see the Errors bullet in the list-page
template): sticky header, fixed layout with percentage `Th` widths, rows measured, spacers `aria-hidden`. The
held-request `status` spinner (`TableLoadingRow`) and `EmptyState` are untouched.
