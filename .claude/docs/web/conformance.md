# Conformance (`web/`)

Part of the frontend guide; the rules every page shares are in [`web/CLAUDE.md`](../../../web/CLAUDE.md).

## Conformance (`pages/ConformanceRules.tsx`, `pages/ConformanceRule.tsx`, `components/EntityRules.tsx`, `components/ConformanceAttestModal.tsx`, `components/ConformanceWaiverNote.tsx`, 2.39.0, 2.40.0, 2.41.0, 2.42.0)

The SPA half of ADR conformance — server rules, the wire and the statuses in `.claude/docs/conformance.md` "The people
reads". Rules, records and the rule pages stay read-only (they arrive from Hammurabi); since 2.40.0 a person writes an **attestation**
against a MANUAL rule, and since 2.41.0 a **re-check request** against an AUTOMATED one — both from the Rules section,
which the entity editor and, since 2.44.0, the read-only entity page (`/entities/<blueprint>/<identifier>`) both carry
(`EntityRules`, unchanged; below). **Deep links (design 6.12, H-CR-2): `/entities/:id/edit` and
`/ontology/conformance/:key` are a contract — Hammurabi links to them; the rule and its enforcement are in
`.claude/docs/conformance.md` "The SPA".** Every string that comes from the rule (`name`, `url`, `key`, team names) is
rendered as plain text through React; the `url` is used ONLY as the `href` of an anchor (`components/AdrLink.tsx`:
`<Anchor href target="_blank" rel="noreferrer">`, and only when `httpLink` accepts it: the raw text starts `http://` or
`https://`, no credentials, a host; the anchor shows a fixed "Open ADR ({host})" label, never the address, and its
`aria-label` starts with that visible text, "Open ADR ({host}): {key}, opens in a new tab" (WCAG 2.5.3) — an address
`httpLink` refuses renders NOTHING, not even dimmed text, the waiver link's posture).

- **The flag.** `hooks/useConformanceEnabled.ts`: `useConformanceStatus()` → `{enabled, loading}` and
  `useConformanceEnabled()` → boolean, one `useQuery(["conformance","status"])` over `GET /api/v1/conformance/status`
  (`staleTime` 5 min). `enabled` is true only on a successful `{enabled: true}`, so the feature is HIDDEN while the
  probe loads and after it fails. Every piece of conformance UI hangs off it; the `["conformance", …]` prefix (`status`,
  `rules`, `rule`, `summary`, `records`) is refreshed only by an attestation (`summary` and `records` of its rule), and
  the auth boundary's cache clear empties it.
- **Navigation.** `NavLeaf` has an optional `feature` tag (`NavFeature`, today `"conformance"`) and
  `sectionsFor(world, admin, features)` keeps a tagged leaf only when its feature is in the set (default: none).
  `hooks/useNavFeatures.ts` builds the set; the shell sidebar AND `CommandPalette` both pass it, so the Port **Ontology**
  section's "Conformance" leaf (`/ontology/conformance`, after Errors) shows and hides in both at once. `worldOf` is
  feature-agnostic, so a deep link still resolves to the Port world.
- **Pages** (lazy, registered beside the ontology routes, each wrapped in `components/ConformanceGate.tsx` — a named
  loading status while the probe runs, a plain "not enabled" note when off or failed, so a deep link never fires failing
  requests). `utils/conformanceLinks.ts` is the one spelling of the routes.
  - `/ontology/conformance`: the paged rules list (`usePagedSort`, sort whitelist
    `key`/`name`/`status`/`lastReconciledAt`, the shared `PaginationBar`): key (link to the drill-down), name + ADR link +
    `supersededBy` link, the status TOKEN as sent (Hammurabi's, not a closed enum — never translated), scope health,
    last reconciled (or "Not reconciled yet"), record count; an empty state and a red Alert for a failed load.
  - `/ontology/conformance/:key`: the rule header (ADR link, status token, scope health, mode, comply-by, successor),
    the summary (total, the seven `byStatus` tiles, the undetermined tile with its hint, the `byTeam` table with the
    `null` bucket as "Unowned") and the paged records (status and team `Select` filters — the team options are the
    summary's non-null `byTeam` teams — that reset the page; each entity links to its editor via `editEntityPath`). A
    `404` on the rule is a plain not-found note; a failed summary or records load is its own named Alert, never an empty
    table. **Since 2.42.0:** the header also shows an **Overrides** count (`rule.overrides.length`, from the rule read
    the page already has); the records table gains a **Mode** column (a record's `mode` is the one in force for ITS
    entity, which an override may change, so rows can differ from the header); an `EXEMPT` record's Review cell carries
    the **waiver note** (below); and two links in the header's own `role="group"` ("Show in the Entity graph"), **In
    scope** and **Violations**, shown only for an ACTIVE rule (only ACTIVE rules have records), run
    `ruleScopeQuery(key)` / `ruleViolationsQuery(key)` (`utils/queryTemplates.ts`:
    `MATCH (n) WHERE 'ADR-0042' IN n.$rules RETURN n`, `…n.$violations…`; the key through `stringLiteral`) through the
    shared query bar and open the Entity graph. They are ordinary `RouterLink`s to `entityGraphPath` (`/entity-graph`)
    whose `onClick` (and, for a middle click, `onAuxClick` with `button === 1`) calls `useEntityQuery().runText` BEFORE
    the navigation: the graph reads the account-scoped stored draft/applied/open state on mount, so there is no URL
    parameter. A plain, ctrl/cmd and middle click all run the query, but the context menu's "Open in new tab" opens the
    graph with whatever query was stored BEFORE (no click event reaches the link). Like every canvas context action, a
    click replaces whatever draft the bar held, and the graph's own stored blueprint, text and team filters still narrow
    the result. There is no rule-level waiver list: the records table's **Exempt** status filter is the list.
- **Entity editor.** `components/EntityRules.tsx` is the **Rules** section (`EntityEditor`'s optional `rules` slot, a
  sibling ABOVE `history`; `EditEntity` passes it only while `useConformanceEnabled()`, `CreateEntity` never). Query key
  `["entities","conformance",id,page]` — inside the `["entities"]` prefix, so the entity save and sync flows refresh it
  like the history. One row per rule: the key (link to its page) and name, the status chip, the **Review** cell (an
  `EXEMPT` row's carries its waiver note under it), the mode (the entity's, which an override may have changed), the ADR
  link; a bare `Pagination` past 10 rows; an empty note; a failed load is a red Alert, never the empty note. A MANUAL
  row's Review cell also carries an **Attest** button (`aria-label` "Attest {key}"; AUTOMATED rows never get one — the
  rows are the entity's CURRENT records, so there is no closed row to hide). Since 2.41.0 an AUTOMATED row's Review cell
  instead carries **Request re-check** (`aria-label` "Request re-check {key}", visible text first — WCAG 2.5.3) or,
  while `recheckRequestedAt` is set, the text "Re-check requested {relative time}" (absolute time on hover). **The
  re-check mutation lives in `EntityRules` itself, outside the list's loading/failed/empty branches** (as the Attest
  dialog does): its `onSettled` invalidates exactly `["entities","conformance",entityId]` — never the `["entities"]`
  prefix; a fixed success toast fires from `onSuccess`; a refusal is an inline red `Alert` above the list through
  `saveErrorMessage` (404 entity/rule/record gone or conformance off, 409 not automated / not in scope, 429 the per-user
  bucket SHARED with attestations, other statuses, network), cleared by the next attempt. Focus moves to the labelled
  `role="group"` section when the button is replaced (on success, and on a 404/409 — the row is gone or changed); after
  a 429 or another failure the button stays for a retry. The component owns the dialog's open state OUTSIDE the list's
  loading/failed/empty branches, so the refresh an attest triggers can never unmount the dialog and its inline error. **Result
  history (2.46.0):** an AUTOMATED row's Review cell also carries a subtle **Result history** button (`aria-label`
  "Result history {key}", `data-results-key`) opening `components/ConformanceResultsModal.tsx`; its open state
  (`viewingResults`) is held here beside `attesting`, and closing returns focus to the row's own button.
- **Not applicable (2.52.0, A-CR-1).** `NOT_APPLICABLE` is the SEVENTH current status (between `EXEMPT` and `COMPLIANT`
  in `CONFORMANCE_STATUSES`; chip colour `dark` — the neutral that is neither UNKNOWN's gray nor a good/bad signal) and
  a fourth verdict (`NOT_APPLICABLE` in `VERDICT_LABEL_KEYS`, shown "Not applicable"/"Nie dotyczy"): a runner found its
  check does not apply to the asset. It is NOT a waiver (no note, no end date): it carries the ordinary freshness line
  and goes STALE after the freshness window; the summary tiles, the status filter, the entity's Rules rows and the
  result history read it from the generated `ConformanceRecordStatus`/verdict types, so every `Record<…>` over them must
  carry it. Attestations stay PASS/FAIL (the Attest dialog is untouched).
- **Waiver note** (`components/ConformanceWaiverNote.tsx`, 2.42.0; used by the entity's Rules rows and the rule page's
  records rows whenever `waiver` is set, i.e. exactly when the status is `EXEMPT`): "Waived until {date}"
  (`formatUtcDate`: the UTC date for the viewer's language, no time-zone shift) with the days left from `daysUntilDue`
  ("{n} days left", Polish `one/few/many/other`; "ends today" on the last exempt day, nothing once the viewer's clock is
  past it), the reason, "Approved by" + the name and an **Open waiver ({host})** anchor. `reason` and `approvedBy` are
  third-party text: plain React text, each inside a `<bdi>` (a U+202E in it cannot reorder the translated words around
  it; the reason pre-wrapped), **never `<Trans>`, `dangerouslySetInnerHTML` or Markdown**. The `url` is only ever an
  anchor's `href`, and only when `httpLink` accepts it: the RAW text starts `http://` or `https://` (a bare `new URL`
  check also accepts `https:foo`, which as an `href` is a same-origin relative link), no credentials, a host; the `href`
  is the URL parser's normalised ASCII form (an invisible character is percent-encoded), the anchor shows a fixed label
  plus the HOST — the raw address is never printed — with `target="_blank" rel="noreferrer"` and an `aria-label` that
  starts with its visible text (WCAG 2.5.3). A waiver address that fails the check shows no link. `freshnessLine` and
  `reviewDue` are untouched: the server sends `dueOn` and `freshUntil` null on an EXEMPT row, so neither line appears.
- **Review cell** (`components/ConformanceReviewCell.tsx`, also the Review column of the rule drill-down — which never
  offers Attest): the newest result's verdict chip (Passed/Failed/Not applicable/Check error — `verdictChip` in
  `utils/conformance.ts`: a literal map, teal PASS, red FAIL, dark NOT_APPLICABLE, orange ERROR, and a verdict this
  build does not know reads as itself in gray; an `ERROR` is the runner's "the check could not run", not a verdict on
  the entity), "by {reporter}, {relative time}", the evidence anchor and the due line. Since 2.41.0 it takes optional
  `mode`, `freshUntil` and `message`: an AUTOMATED row (the runner's name is the reporter) adds the **freshness line**
  (`freshnessLine`, chosen by STATUS first like `reviewDue` — STALE reads "Stale since {when}", any other status "Fresh
  until {when}", the instant formatted for the viewer, nothing while `freshUntil` is null, i.e. until a decisive result
  — PASS, FAIL or NOT_APPLICABLE — exists) and the runner's `message` (the entity's Rules section only; the rule
  drill-down passes no message and has no button), and reads "Not checked yet" while it has no result; without `mode` a
  result-less, due-less row is still a dash. `reporter`, `message` and `note` are people's and runners' words: plain
  React text, the note and message pre-wrapped, **never through `<Trans>`** (`escapeValue` is off). The evidence address
  is only an anchor `href` (`httpsHost`: the raw text starts `https://`, no credentials — tighter than `httpLink`, which
  the ADR and waiver links use; the anchor's `aria-label` starts with its visible text, WCAG 2.5.3) with
  `target="_blank" rel="noreferrer"`, shown as a fixed label plus the HOST, never the raw URL; anything else is not
  shown at all. The due line is chosen by STATUS first (`reviewDue` in `utils/conformance.ts`): STALE is always
  "overdue" (a day count once `daysUntilDue` — whole UTC calendar days, so it flips at 00:00 UTC exactly when the server
  turns the row STALE — shows it), any other status reads "due today" / "due in N days", EXEMPT or a malformed date says
  nothing, so a STALE chip never sits beside "due today".
- **Revision reset** (2.45.0, the local `RevisionReset` component of `pages/ConformanceRule.tsx`): an ADMIN-only "Reset
  revision" header action opening `ConfirmActionModal`, whose body names the stored revision; the POST answer is written
  back with `setQueryData` to `["conformance","revisionReset",key]` (read with `enabled: isAdmin()` and `retry: false`),
  which drives a gray "waiting for the next push" badge while `resetAt` is set; success toast, refusals inline through
  `saveErrorMessage`; keys `conformance.reset.*`. Since 2.89.0 the dialog asks which floor to lift (a `Radio.Group`:
  rule and waivers, the default and reset on every open; rule only; waivers only) and names the stored waiver revision
  (or that there is none), and the UI always sends `{floor}`; the cached state's `waiversRevision` is set to null after a
  `WAIVERS`/`BOTH` reset (the POST answers the CLEARED one). While a reset waits, the local `CancelRevisionReset` puts a
  "Cancel reset" button beside the badge: `ConfirmActionModal` → `DELETE` → `setQueryData` with `resetAt: null`, then
  invalidates the reset state and the rule (a cancel that lost the race to an applied push is a no-op `204`, so the
  page refetches the real stored revision), success toast, refusals inline. `ConfirmActionModal`'s message wrapper is a `div` so a form control can sit inside it. Tests:
  the revision-reset block of `ConformanceRule.test.tsx`, `api/conformance.test.ts`, and the third test of
  `e2e/tests/conformance.spec.ts` (rule-only reset, cancel, then a default reset).
- **Attest dialog** (`components/ConformanceAttestModal.tsx`, mounted only while open): title "Attest {key}"; its **Earlier
  reviews** list (2.46.0) is the newest five of ALL the entity's records of the rule: a review of a closed membership or
  of a deleted entity with the same identifier carries a dimmed `ConformanceRecordOrigin` line ("From an earlier
  membership, closed {time}" / "Of a deleted entity with the same identifier"), the open record's own reviews none; the
  rule's `enforcement.manual.instructions` as HARDENED Markdown (2.43.0) in a focusable named region —
  `components/RuleInstructions.tsx` is the one renderer every instructions display uses (the dialog is the only one
  today: the rule page and the entity Rules rows never show the text; `utils/markdownSources.test.ts` pins that
  `react-markdown` is imported only by `MarkdownView.tsx` and `RuleInstructionsMarkdown.tsx` and that `rehype-raw`
  appears nowhere). It is a lazy wrapper over `RuleInstructionsMarkdown.tsx` (`react-markdown` in the shared `markdown`
  chunk, memoised on `text` so a keystroke in the note never re-parses) inside its OWN `ErrorBoundary` whose fallback is
  the old plain pre-wrapped text, and its import goes through `loadOptionalChunk` (`utils/optionalChunk.ts`), which
  `main.tsx`'s `vite:preloadError` reload stands aside for — a missing chunk or a renderer throw shows plain text, never
  a reload or a dead dialog. **Known limitation:** the exemption is a global in-flight counter, not scoped to the
  optional chunk's URL — `vite:preloadError`'s `payload` is only the browser's Error, whose message carries the failing
  URL in Chromium alone (Firefox and Safari word it differently), so there is nothing reliable to match; while an
  optional chunk is hanging, an ordinary lazy chunk that fails in that window loses its reload-once recovery (it falls
  through to the route `ErrorBoundary` and a manual reload recovers). The text is cut at 4000 characters (the contract's
  bound) with a visible "…" BEFORE parsing. The only plugin is OUR remark plugin `utils/ruleInstructionsTree.ts` (no
  `remark-gfm`/`rehype-raw`/any third party), which works iteratively on the parsed tree: above `MAX_TREE_DEPTH` (24 — a
  four-level list is 11 deep, failures start near 900) the whole document becomes ONE plain pre-wrapped paragraph, byte
  for byte (set through `data.hChildren`, since an mdast text node would be trimmed line by line); every raw HTML node
  becomes LITERAL text (`Rotate the <service-name>-tls secret` reads as written; no element or attribute is ever created
  from it; `skipHtml` stays as a second wall); every image and `imageReference` alt is clamped to `MAX_LABEL` (120)
  characters with "…"; inside a link label hard breaks become spaces and a label over `MAX_LABEL` characters (counting
  images as rendered: "Image: alt", or "Image" for an empty alt, so a stack of `![]()` counts) is flattened to text and
  cut with "…". **Before any of that** `RuleInstructions.tsx` runs the pre-parse screen `exceedsNestingBudget`
  (`utils/ruleInstructionsScan.ts`, one pass, no allocation): per line it counts the leading container markers (`>` one
  tree level; `-`, `+`, `*`, `1.`, `1)` two — exactly the parser's depth for plain chains — and, ahead of a list marker,
  the indentation that nests lists), and a document that could nest past the cap is rendered as the plain pre-wrapped
  text WITHOUT being parsed at all (the parse of 4000 characters of `-<TAB>` cost 0.75 s at 1x CPU, 3 s at 4x; now ~2
  ms) — a false positive (a deeply indented code line that looks like a list) only costs the document its formatting,
  never its text; the plugin's post-parse check stays as the second wall. A document whose RENDERED output has no
  visible text (a definition-only document, `[](x)`, a lone `#`, `>` or `-`, zero-width or default-ignorable characters
  only; checked on the rendered `textContent` in a layout effect, the result element memoised so the check never
  re-parses) shows "no instructions". `allowedElements` + `unwrapDisallowed` keep a fixed element set (p, br, em,
  strong, code, pre, blockquote, ul/ol/li — `ol` honours `start` —, h1-h6, a, hr; `img` is listed only to reach the
  component that never emits an `<img>`); headings shift to h3-h6 on a small fixed scale with a hairline under them (the
  dialog title is the h2, and a heading must not pass for the dialog's own labels); only absolute `http(s)` URLs without
  credentials survive `urlTransform` (`httpLink`, the ADR link's gate) and render as
  `target="_blank" rel="noopener noreferrer nofollow"` anchors that are `dir="ltr"` (the anchor has no direction of its
  own, so a right-to-left context around it — U+200F marks, an override, Hebrew letters — would otherwise reorder label,
  hint and icon, even across two links), whose label is its own inline-block box (`.ruleLinkLabel` in
  `theme.module.css`: a separate bidi paragraph, so a stray U+2069/U+2029 or unbalanced U+2066 inside the label cannot
  reach the hint; single line with an ellipsis, so no label length or stack of image alts pushes the hint out of view —
  a label as wide as the region leaves the hint directly under it) and whose `(host)` hint is a `<bdi dir="ltr">` (the
  waiver note's idiom); they name themselves ", opens in a new tab"; a link or image inside a link's label is its text
  only (never a nested anchor, one hint); every other destination (`javascript:`, `data:`, `file:`, `mailto:`, relative,
  `//host`, a leading space or control character, an entity-encoded scheme) leaves the label as plain text; an image is
  a link or text "Image: alt" and never loads (no `<img>`, no request). Never add a plugin, a second renderer or
  `dangerouslySetInnerHTML` here; `RuleInstructions*.test.tsx`, `utils/ruleInstructionsScan.test.ts` and the second
  `conformance.spec.ts` journey (which compares bounding boxes on a U+200F-wrapped two-link line) pin each rule (read
  from `["conformance","rule",key]`, a failed load does not block the review (since 2.45.0 that query drops
  `retry: false` — the rule read is ledger-admitted and its 429 is retried by the shared `shouldRetryQuery` — and keeps
  the document for `staleTime: 5 * 60_000`)). **For an `overridden` row (2.42.0)** the instructions are the matching
  override's: `EditEntity` passes the entity's `blueprint` and `identifier` to `EntityRules`, which hands them and the
  row's `overridden` flag to the dialog (`entity` prop), and `overrideInstructions(rule, entity)`
  (`utils/conformance.ts`) picks the entry of `rule.overrides` case-insensitively; an override REPLACES the rule's mode
  block, so with no matching MANUAL override the dialog shows the existing "instructions could not be loaded" text and
  never the rule's own instructions (a blank override text reads "no instructions"). A row that is not overridden keeps
  the rule's; a verdict `Radio.Group` with NO default; a required note with a live trimmed-length counter against 2000;
  an optional https evidence link whose hint warns that it is visible to everyone who can read the entity and to
  Hammurabi (`isEvidenceUrl` mirrors the server: https, ASCII, no credentials, <= 2000 — a refusal is the server's, this
  is the first line); the earlier reviews (page 1 of the history read, key
  `["entities","conformance",id,"attestations",key,1]` — under the same prefix as the rows — newest first, the rest as a
  count). The mutation is the `EntityBulkChangeModal` idiom: the refresh lives in the mutation's OWN `onSettled`
  (success AND failure) and invalidates exactly `["entities","conformance",id]` (rows + history, by prefix),
  `["conformance","summary",key]` and `["conformance","records",key]` — NEVER the whole `["entities"]` prefix (nothing
  in the entity changed and its detail read is ledger-budgeted); the fixed success toast fires from the mutation's own
  `onSuccess`. After a SUCCESS the history key is left out of that invalidation (the dialog is closing; the next open
  reads it afresh), after a failure it refreshes with the rest. Closing (X, Escape, Cancel) is ignored while saving, and
  the dialog does not return focus itself (`returnFocus={false}`): `EntityRules` focuses the row's Attest button, or its
  labelled `role="group"` section when a refusal removed the row, never the body. The note counter is a visible count in
  the field's description plus a visually hidden `aria-live="polite"` region that speaks only from 1800 characters; over
  2000 is an error immediately. A failed client-side check focuses the first invalid field (verdict, note, link) and any
  edit after a refusal clears its alert. Refusals are inline through `saveErrorMessage` plus a `413` branch: 400 (not
  accepted — check the note and the link), 404 (entity or rule gone), 409 (not active / left scope / automated — still
  shown inline), 413, 429 ("Too many attestations — wait a moment"), other statuses and the network. i18n keys
  `conformance.attest.*`, `conformance.review.*` (PL `one/few/many/other` for the day counts).
- **Result history dialog** (`components/ConformanceResultsModal.tsx`, 2.46.0, mounted only while open): a read-only,
  paged (10 rows) table of `GET …/results` — verdict chip (Passed/Failed/Check error through `verdictChip`), checked
  time and "received {time}", run id over the check id, reporter, then the runner's message and the evidence anchor.
  Query key `["entities","conformance",entityId,"results",ruleKey,page]` (inside the entity's conformance prefix, so an
  attest or re-check refreshes it), `keepPreviousData`, `retry: false`; an empty history reads "No runner has reported a
  result…", a failed load is a red Alert, never the empty note. **A DISCOUNTED key's row is listed with the gray
  "Discounted result ignored" badge** (the same label as the Review cell's, its own
  `conformance.results.discountedHint`: the history never hides what a runner wrote, it marks what no longer counts) **and
  its evidence is the host as plain text, never an anchor** (`security.md` "Stored evidence URLs"). Everything the
  runner wrote (`runId`, `checkId`, `reporter`, `message`) is plain React text inside a `<bdi>`, never `<Trans>` or
  HTML; on a counted row the evidence address is only an anchor `href` through `httpsHost` and shows its host. Rows of a
  closed record or a deleted twin carry the shared `ConformanceRecordOrigin` lines (`conformance.history.*`). i18n
  `conformance.results.*`. Tests: `ConformanceResultsModal.test.tsx`, the `EntityRules` result-history case,
  `api/conformance.test.ts`.
- **Statuses and health** live in `utils/conformance.ts`: `CONFORMANCE_STATUSES` (worst first, the server's order),
  literal `Record<…, ParseKeys>` label maps and colours (teal COMPLIANT, red NON_COMPLIANT, orange STALE, gray UNKNOWN,
  blue ADOPTING, violet EXEMPT, dark NOT_APPLICABLE on the badges — its summary TILE count uses `tileColor`'s explicit
  `light-dark(dark-6, dark-0)` pair instead, because `c="dark"` is dark-4 text, nearly invisible on the dark body and no
  different from the default text in light mode; since 2.40.0 a MANUAL rule's attestations produce COMPLIANT,
  NON_COMPLIANT and STALE too; since 2.42.0 a waiver in force produces EXEMPT) and `scopeHealthText(code, t)` (a code
  this build does not know reads as itself). `ConformanceStatusBadge` and `ScopeHealthBadge` (teal "Healthy" for `null`,
  orange otherwise, explanation on hover) render them.
- **Errors report.** `utils/entityErrorClasses.ts` gains the `rules` class (`countByEntityClass` counts one per
  `RuleErrorRow`); `pages/EntityErrors.tsx` renders `rule-<key>` rows (key links to the rule's Conformance page, the
  rule name in the blueprint column, the localized scope-health code — orange, report-only — its explanation and the ADR
  link); `EntityErrorsSummaryStrip` shows the "ADR rules" chip only while conformance is enabled (the server sends no
  rows otherwise). A user whose stored class filter predates the class sees the chip unchecked until they toggle it.
- **Integration clients.** `pages/IntegrationClients.tsx` writes through four TanStack `useMutation`s (create, revoke, edit
  check ids, discount): the pending flag and the inline error are the mutation's own, each write carries the session it was
  asked under in its variables; its success path re-checks `ownsCurrentSession` after every await, while its failure path relies on
  the auth lifecycle `reset()`, which detaches an in-flight write so a late error never renders. A synchronous in-flight guard
  (a ref, cleared in `onSettled` and on that reset) stops a second click in the tick before `isPending` reaches the page.
  The create mutation resolves with NOTHING — the response holding the one-time API key goes straight to component state, so
  the key never sits in the mutation cache. The page also carries a `Record<IntegrationScope, {label, color}>` for the
  Scope column over ALL four scopes (before 2.39.0 a ternary rendered any non-write scope as "Read"), and the create
  form offers Read and Write, plus **Rules** and (since 2.41.0) **Report** while conformance is enabled. Since 2.45.0 a **Report**
  key is created with its **check ids** (a `TagsInput` that appears for Report only; **Add client** stays disabled until
  1-50 ids of the push grammar are entered, `CHECK_ID_PATTERN` mirrors the server's), the table has a **Check ids**
  column (gray id badges; an orange **Unrestricted** badge with a title for a Report key created before the binding
  existed, `checkIds` null), the row kebab offers **Edit check ids** on LIVE Report keys (a modal PUTting the whole
  list) and **Discount results** / **Count results again** on every Report key including a revoked one (a confirm modal
  PUTting the flag, invalidating `["conformance"]` too, because every status may have moved), the Status column adds an
  orange **Results discounted** badge, and the revoke dialog of a not-yet-discounted Report key offers **Also discount
  the results this key reported** (the revoke FIRST, then the discount PUT: the server allows it on a revoked key, so a
  failed revoke discounts nothing, and a failed discount shows a page-level red notice that the key IS revoked but its
  results are still counted, pointing at the row's "Discount results" item; the registry and both `["conformance"]` and
  `["entities","conformance"]` prefixes are invalidated whatever the outcome once the revoke committed, and a login
  change between the two calls sends no discount under the new login but still shows the notice). The records the
  discount hides carry `discounted: true` on the people's rows (`EntityConformanceRow`, `ConformanceRuleRecord`), which
  `ConformanceReviewCell` draws as a gray **Discounted result ignored** badge (title explains it) beside whatever else
  the cell holds; `listConformanceRecords` is typed from `ConformanceRuleRecordPage`, the machine row plus that one
  member.
- **i18n** area `conformance` (EN/PL) plus keys in `integration`, `entityErrors` and `appShell`; the status, mode and
  scope-health labels go through literal maps, never template keys. **Tests**: co-located for the hook,
  `useNavFeatures`, the gate, `AdrLink`, `utils/conformance.ts`, the API wrappers, both pages, `EntityRules`, and the
  touched `App`, `CommandPalette`, `navigation`, `EditEntity`, `EntityErrors`, `entityErrorClasses` and
  `IntegrationClients` suites. Since 2.40.0 also `ConformanceAttestModal`, `ConformanceReviewCell`,
  `ConformanceStatusBadge` (the three result chips, EN + PL) and the due-text boundary cases in
  `utils/conformance.test.ts`; since 2.41.0 also the verdict map, the freshness line (status-first, around the instant
  boundary), the re-check wrapper, the `EntityRules` re-check cases (button, pending text, each refusal, the exact
  invalidation key, focus), the AUTOMATED Review cell (three verdicts, both freshness lines, "Not checked yet", EN + PL)
  and the two literal-URL deep-link tests in `App.test.tsx`; since 2.42.0 also `ConformanceWaiverNote` (in force, last
  day, past, every refused address form, EN + PL day counts), `httpLink`/`formatUtcDate`/`overrideInstructions` (folded
  per code point like PostgreSQL `lower()`: no contextual final sigma, `İ` is `i`), the waiver note under a UTC-8 `TZ`
  (the last day and the next 30 minutes), the two query templates, the rule page's Overrides count, Mode column, exempt
  row and both graph links (the stored draft and applied text, the `/entity-graph` navigation, no links for an inactive
  rule), the `EntityRules` exempt row and overridden Attest, and the Attest dialog's override cases. The admin telemetry
  panel's Workspace section names the new `conformance_results` table through `utils/telemetryNames.ts`
  (`telemetry.workspace.table.conformance_results`).
