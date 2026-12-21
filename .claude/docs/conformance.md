# ADR conformance (2.39.0 and on)

Toadie records which entities an architecture decision (ADR) applies to. **Hammurabi** (the ADR tool) owns the decision, its
lifecycle and its approvals; **Toadie** owns the assets. Hammurabi pushes a *rule* — a scope query plus an enforcement mode —
through a machine surface under `/integration/conformance/v1`; Toadie evaluates each ACTIVE rule's scope over the entity workspace
and keeps a *record* per entity that is in scope. Phase 1 ("Applicability", 2.39.0) is the rule mirror, the scope preview,
the reconciler that keeps the records, the status derivation and the summary and records reads; the `/api/v1` reads for the SPA
("The people reads"). Phase 2 ("Manual", 2.40.0) adds the results table (V53), the MANUAL status with its review clock
and `dueOn`, the attestation write and its history read. Phase 3 ("Automated", 2.41.0) adds the runner's side: V54 (the runner members of a
result, the check id and freshness window of an AUTOMATED rule, a re-check flag, the repository index), the AUTOMATED
status with its freshness instant and the reconciler's
repository index, and the `report` surface — a runner's due work and its result report ("Due work", "Reporting results")
— with a person's re-check request ("Re-check"). Phase 4 ("Waivers & reach", 2.42.0) adds V55: the per-entity overrides
are HONOURED ("Overrides") and Hammurabi's waivers are mirrored — a record whose entity has a waiver in force reads
`EXEMPT` ("Waivers") — and it reaches further: the entity query language reads `$rules`/`$violations` ("Query metas")
and three MCP read tools (`list_rules` since 2.43.0, `rules_for_entity`, `rule_summary`) serve conformance to agents
(`.claude/docs/integration-api.md` "MCP endpoint"). The cross-repository contract is
`server/src/test/resources/conformance-contract/v1/CONTRACT.md` (vocabulary, ownership, domain model, the wire contract,
decisions and risks — kept byte-identical with Hammurabi's copy; a change is a change request the users approve, applied to
both copies and the fixtures together, its "Changing the contract"), where "section 6.x" in this page points; this
page is the canonical home of what Toadie actually does. The wire shapes are pinned by the fixtures under
`server/src/test/resources/conformance-contract/v1/` (`ConformanceContractFixturesTest`).

## Enabling it

Off by default. `CONFORMANCE_ENABLED=true` registers the machine routes; it needs `INTEGRATION_ENABLED=true` as well (the routes
live in the integration module, behind its per-IP bucket, per-key allowance and admission limit). While either flag is false the
paths do not exist — the integration catch-all answers `404`; `CONFORMANCE_ENABLED=true` with the integration API off logs one boot
WARN saying the conformance routes are inactive. `conformance.*` is validated on EVERY boot, enabled or not
(`ConformanceConfig.kt`): `reconcileIntervalSeconds` 60..86400 (default 900, `CONFORMANCE_RECONCILE_INTERVAL_SECONDS`) and
`maxScope` 1..10000 (default 5000, `CONFORMANCE_MAX_SCOPE`; the reconciler's cap) and `maxRules` 1..10000 (default 1000,
`CONFORMANCE_MAX_RULES`; see "The mirror") and `attestationsPerMinute` 1..600 (default 30, `CONFORMANCE_ATTESTATIONS_PER_MINUTE`; the per-user
ceiling on the attestation write, see "The attestation write") and `repositoryProperty` (default `repository`,
`CONFORMANCE_REPOSITORY_PROPERTY`; the entity string
property the repository index reads, `[A-Za-z0-9_]{1,100}` so it is a legal JSON path segment, see "The repository
index") and `resultRowsPerMinute` 200..24000 (default 1200,
`CONFORMANCE_RESULT_ROWS_PER_MINUTE`; the per-`report`-key row budget per minute) and `resultRowsPerDay` 1000..1000000
(default 20000, `CONFORMANCE_RESULT_ROWS_PER_DAY`; the per-key budget per 24 hours, never below the per-minute value,
see "Reporting results").

## Keys

- **Applies when:** a caller uses `/integration/conformance/v1/*`.
- **Requirement:** every route names ONE scope and no other key may call it. The rule routes (scope preview, rule push
  and read, the waiver push, summary, records) need
  `rules` (Hammurabi's, one per deployment); `GET …/due` and `POST …/results` need `report` (a CI runner's, one per runner so a result is attributable and
  a runner revocable). Authentication comes first (the per-key allowance included), then `requireIntegrationScope`, then the parameters (`due`) or the
  admission permit and the body: a key of another scope is `403` whatever it sends, audited as `integration.scope_denied` with `surface=conformance`. A
  `rules` or `report` key is `403` on GraphQL and MCP (every surface states the scopes it admits), a `read`/`write` key is `403` on every conformance route,
  and a `rules` key is `403` on the runner routes as a `report` key is on the rule routes. Both new scopes need a paired service account like `write` (V42's
  CHECK covers them); the runner's results are attributed to it (`reporter_id`) and the client's name is snapshotted
  into `reporter_name`. **A `report` key is BOUND to its check ids (2.45.0, V58):**
  a new key is created with 1-50 distinct check ids (`checkIds`, the push grammar, stored sorted in
  `integration_clients.check_ids`; none or more is a `400`), an administrator may replace the list of a live key
  (`PUT /api/v1/integration-clients/{id}/check-ids`, the key and its scope stay immutable), and a key created before V58
  has `check_ids` NULL = UNRESTRICTED until an administrator binds it (the Integration page flags it "Unrestricted").
  After the scope gate, `requireBoundCheckIds` (`integration/Integration.kt`) refuses a bound key that names a check id
  outside its list with a `403` (`integration.check_denied`, the route and a COUNT, never a value): on `due` over every
  `checkId` query value, before the parameter validation (so even a malformed value is a
  `403` for a bound key, while a missing one stays the ordinary `400`) and before the runner slot; on `results` over
  every row's string `checkId`, after the body is read and BEFORE the request-level `400`s and the row-budget spend, so
  ONE unbound row refuses the whole batch with nothing stored and no row budget spent (a row without a string `checkId`
  stays that row's `INVALID`). The key's own rows can therefore never reach a rule of another check.
- **What a `rules` key can read:** through the scope preview it can read identifiers, titles and primary teams of entities across the
  whole workspace (the sample and the per-blueprint and per-team counts), and a `WHERE` predicate acts as a yes/no oracle on any stored
  property (a count of 0 or not). That is a strict subset of what a `read` key gets from GraphQL, which returns whole documents; it
  is why the key is Hammurabi's alone and the scope is its own value rather than a flag on `read`. The preview's evaluation is bounded
  like every query read (one `entity-query` permit, the ledger, the 2 s evaluation budget).
- **What a `report` key can read and write:** for the check ids it is BOUND to (any check id while it is unrestricted, a
  key created before 2.45.0), `due` lists the due entities' ids, identities and indexed repository addresses with their
  rule
  keys (a work list across every AUTOMATED rule of that check), and `results` answers, per row, whether
  an identity or a repository address exists, is ambiguous, is in a rule's scope and which of the rule's modes applies.
  It writes result rows, bounded
  by the per-key request allowance and the per-key ROW budgets (`conformance.resultRowsPerMinute` and
  `conformance.resultRowsPerDay`), so runner traffic is bounded in both windows; the stored rows are bounded per record and source
  by `CONFORMANCE_RESULTS_KEPT` (2.88.0, "Results are trimmed").
  **Accepted risk: a `report` key's authority over statuses (2.41.0, decided by the user; narrowed in 2.45.0).** A
  `report` key may report a result for any AUTOMATED rule OF ITS OWN CHECK IDS (binding, above; an unrestricted key
  still any); its results stay in force after the key is revoked (a revoked key writes nothing more, but its stored rows
  keep deciding statuses until a fresher result arrives or the freshness window passes, unless an administrator
  DISCOUNTS the key: "Discounted results"); and a `checkedAt` up to 5 minutes ahead of the server clock ranks above
  honest results of the same moment. Since 2.90.0 a bound key gets one answer for every rule outside its reach (T-CR-13,
  "Reporting results"); within its own rules it still tells an unknown entity from one out of scope, which stays
  accepted (`security.md`). The mitigation stays operational: ONE key per runner, so a result is
  attributable, a bound list that is as short as the runner's checks, and prompt revocation (or discounting) of a leaked
  or retired key.
  A runner's evidence link and message are stored and shown to every signed-in Toadie user and to Hammurabi ("Reporting results").
- **Reference:** `integration/Integration.kt` (`requireIntegrationScope`), `integration/ConformanceIntegration.kt`,
  `.claude/docs/integration-api.md` "Scopes".
- **Enforcement:** `ConformanceIntegrationTest` (the per-operation sweep: 401 without a key and 403 for every scope but
  the operation's own; 403 before 400 on every
  route; both flags), `IntegrationClientTest`.
- **Exception:** none.

## The surface (all JSON; problems are RFC 9457; declared in `documentation.yaml` under tag `conformance-integration`)

The test suite validates these interactions against the spec like `/api/` (`OpenApiConformance.kt`); GraphQL and MCP stay out.

- `POST /integration/conformance/v1/scope/preview` — `{query, sampleSize?}` (0..50, default 20). Evaluates the query over the whole
  active workspace through one permit and one read-ledger reservation (`entities/EntityScopeRead.kt`: one repeatable-read snapshot,
  the evaluation OUTSIDE the transaction on the `entity-query` pool, a fresh budget per rule). `200` always carries
  `{diagnostics, total, byBlueprint, byTeam, undetermined, sample, evaluatedAt}`; a query that fails the validator or its budget
  (`DEADLINE_EXCEEDED`, `BINDING_LIMIT`) or a workspace too large for the ledger on its own (`WORKSPACE_TOO_LARGE`) is answered in
  `diagnostics` with every count `0`. Contention (no free query permit, or other reads holding the ledger) is a plain `429`.
  `byTeam` buckets by the PRIMARY team — the first effective team value (Inherited ownership included); an unowned entity is the
  `null` bucket; sorted by count, then team. The sample is ordered by blueprint then identifier. Nothing is stored, audited or
  logged: query text never reaches a log.
- `PUT /integration/conformance/v1/rules/{key}` — Hammurabi's whole rule document (below). `200 {key, revision, applied, scopeHealth}`.
- `GET /integration/conformance/v1/rules/{key}` — the stored document, `deleted` always present, plus `scopeHealth` and
  `lastReconciledAt`; `404` when never pushed. A rule pushed as deleted stays readable.
- `PUT /integration/conformance/v1/rules/{key}/waivers` (6.5, 2.42.0) — Hammurabi's whole approved, unexpired waiver set for the rule, `{revision, waivers}`;
  `200 {key, revision, applied}`. See "Waivers".
- `GET /integration/conformance/v1/rules/{key}/summary` (6.6) and `…/records` (6.7) — see "Summary and records". Both keep the scope
  gate (`rules` only, 403 before any parameter is read), the integration's admission permit and the same 30-second deadline
  (`respondWithin`, `408`) as the three above, and answer `404` for a key that was never pushed.

- `GET /integration/conformance/v1/due?checkId=&limit=` (6.8, scope `report`) and
  `POST /integration/conformance/v1/results` (6.9, scope `report`) — see "Due work"
  and "Reporting results". Admission, the 5 s body deadline and the 30 s service deadline are the rule routes'; `results` has its own 2 MiB body cap (`413`).

## The mirror

The mirror is bounded (`ConformanceService.requireRoomFor`, under the table lock): at most `conformance.maxRules` rows
(default 1000, 1..10000, `CONFORMANCE_MAX_RULES`; a push of a NEW key beyond it is a `400`) and at most 64 MiB of stored `document` text in
total (`MAX_RULE_DOCUMENT_BYTES`; an update of an existing key is checked against this one only, its new document replacing its old). A
stale push is answered before either check. **Either miss throws `ConformanceRegistryFullException`** (a `BadRequestException` subtype,
CR-B) that `plugins/ErrorHandling.kt` answers as a `400` with the problem `type` `urn:toadie:conformance-registry-full` and a `detail`
naming the cap: a deployment alarm Hammurabi can tell from a malformed document, whose `400`s keep `about:blank`. Declared as the
`ConformanceRulePushBadRequest` response of `pushConformanceRule`. `ConformanceServiceTest` (both caps at service level — the byte cap
is asserted there only, 64 MiB over HTTP needing a dev-only seam) and `ConformanceIntegrationTest` (the row cap over the wire).

- **Ordering:** last-writer-wins on `revision`. A push with `revision` at or below the stored one changes nothing and answers
  `applied: false` with the STORED revision (the same-revision resend of a deleted rule included), so a retry is safe.
- **Enforcing:** only `status == ACTIVE`. `status` is a token (`^[A-Z][A-Z0-9_]{0,31}$`), not a closed enum; anything else closes
  every open record (`left_at`) and clears the scope health. Records are never deleted, and a record's results only by the newest-N trim ("Results are trimmed").
- **Deleted (H-CR-1):** an optional boolean, absent = `false`, accepted as `true` only with status `WITHDRAWN` (else `400`); handled
  like any `WITHDRAWN` push and kept, so Hammurabi's soft delete is visible.
- **Scope health:** an ACTIVE rule whose scope query no longer validates is NOT a `400`: it is stored with `scopeHealth:
  SCOPE_INVALID` and keeps its membership. The one exception is a raw bidirectional control in the query (T-CR-14, "Rule
  bounds"), a `400`. A push that is not ACTIVE stores no health. The other codes
  (`SCOPE_EMPTY`, `SCOPE_TOO_LARGE`, `SCOPE_DROPPED`, `SCOPE_EVALUATION_FAILED`) are the reconciler's ("Reconciliation").
- **Amending a scope:** an applied ACTIVE push that changes `scope.query` (or reactivates a rule whose records were all closed)
  resets `last_reconciled_at` to null and `undetermined_count` to 0 and clears a stale health other than `SCOPE_INVALID`, so a read
  never reports the PREVIOUS scope's reconciliation or health (a poller waiting for `lastReconciledAt` waits for the new scope). Any
  other applied push (a rename, a new `complyBy`, a changed mode) keeps what the reconciler found. Every applied push, of any
  kind, asks the reconciler for a cycle over that key (`requestReconcile`).
- **No entity writes:** conformance never touches `entities`, so it mints no entity history event and `EntityWriteSitesTest` is
  unchanged. Every push is audited as `conformance.rule_pushed` (`.claude/docs/observability.md`).
- **The writer lock:** a push takes `LOCK TABLE conformance_rules IN SHARE ROW EXCLUSIVE MODE` through `lockingTransaction`, and so
  will each rule's membership write. It does NOT join the blueprints-before-entities protocol of `persistence.md`: conformance
  never writes either table and evaluates a committed snapshot outside any transaction. The scope query is checked BEFORE the lock,
  never a transaction inside the locked write; a push already known stale skips the check.

## Rule bounds (every violation is a `400` naming the field)

The route (after the scope gate and the body read, nothing that must win over a 400 follows them) and
`ConformanceService.pushRule` both run `sanitizeRulePush` (`ConformanceRuleValidation.kt`, one test per bound in
`ConformanceRuleValidationTest`); the preview route and `previewScope` both run `requirePreviewRequest`: `key`
`^ADR-\d{4,}$` ≤ 40 characters and equal to the path key; `adrId` ≥ 1; `revision` ≥ 0;
`name` 1–300 characters, one line; `status` a token; `deleted` only with `WITHDRAWN`; `url` absolute http(s), ≤ 2048, no userinfo;
`supersededBy` null or a valid key other than its own (any status; shown as a link, no records move); `scope.query` 1–2000
characters; `enforcement.complyBy` strict calendar `YYYY-MM-DD` or null (absent = null); `mode` decides which of `automated` /
`manual` is non-null (the other is null or absent; a MANUAL rule's `cadenceDays` is also stored in the `cadence_days` column, cleared when
a later push turns the rule AUTOMATED); `checkId` `^[a-z0-9][a-z0-9._-]{0,63}$`; `freshnessDays` 1–365; `cadenceDays`
7–730; `instructions` ≤ 4000 characters (blank accepted); at most 200 `overrides`, each `{entity: {blueprint, identifier}, mode,
automated | manual}` (never `repository`). "No entity twice" (case-insensitive) is a `400` too, but judged by
`ConformanceService.pushRule` through the DATABASE's `lower()` before the lock (`requireDistinctEntities`, "Overrides"),
not by this pure pass. Unknown members are a `400`. **Bidirectional controls (2.45.0):** `name`, `url` and every
`instructions` block (the rule's and each override's) refuse the Unicode `Bidi_Control` set and the line and paragraph
separators (`hasBidiControl`, the attestation note's check): `400` "<field> must not contain bidirectional control
characters" (a `url` holding a separator is refused by the URL parser first, as a `400` naming `url`), the default
problem type, nothing stored, a closing (`deleted`) push included (`ConformanceRuleValidationTest`,
`ConformanceIntegrationTest`). **Upgrade edge:** a rule stored before 2.45.0 keeps its text until it is pushed again,
and that re-push is now a `400` if the text holds such a character; Hammurabi must clean the text first.
**`scope.query` (T-CR-14, 2.90.0)** refuses the same set, written raw, on a push with status `ACTIVE` only: a `400`,
nothing stored, never a `SCOPE_INVALID`. A closing push (any other status, `deleted` included) is not judged on it, because
Hammurabi sends the stored query as it is and a rule must always be closable. The escape (`\u200E` typed inside a string
literal) stays legal: a reviewer can see it. The check runs in `sanitizeRulePush`, before the stale-revision answer, so
the periodic resync of a rule stored earlier is a `400` too, until the query is amended; the stored rule itself is not
re-judged and keeps reconciling. The preview answers `200` with one `SYNTAX` diagnostic at the first such character,
without repeating it. Only the scope path refuses them: people's, GraphQL and MCP entity queries do not. Bodies: 256 KiB
for the
preview, 4 MiB for a push (`413` beyond); the body read and decode have the integration's five-second deadline (`408`, inside
admission, so a stalled body never holds a permit past it); the service call has its own 30-second deadline inside admission
(`CONFORMANCE_REQUEST_TIMEOUT_MILLIS` = MCP's `MCP_REQUEST_TIMEOUT_MILLIS`, the same `408`). A `Content-Type` that is not
`application/json`, or does not parse as a media type, is a `400` (GraphQL too); the header value is never logged.

## Revision reset (V57, 2.45.0)

The mirror is last-writer-wins on `revision`, and the waiver set on its own `revision`: a rule once pushed at a
far-too-high revision (a typo, a counter reset at the source) ignores every later, correct push for ever, and so does a
waiver set. The way out is an **ADMIN-only, audited action on the rule's Conformance page**
(`/api/v1/conformance/rules/{key}/revision-reset`): `POST` resets the floor its body names (2.89.0, "Naming the floor"
below), `GET` reads whether a reset is waiting, `DELETE` cancels one (2.89.0, "Cancelling" below). Order of answers (all
three): `401`, `403` (not an admin — before the disabled `404`, like every admin route), `404` while conformance is not
enabled, `400` for a malformed path key, (POST only) the body `400`/`413`, `404` for a key that was never pushed. Any stored rule qualifies, a
deleted or closed one included.

- **What it does** (`ConformanceService.resetRevisionFloors`, one `LOCK_CONFORMANCE_RULES` transaction, so it orders
  against a push): for `RULE` stamps `conformance_rules.revision_reset_at` with the clock, for `WAIVERS` sets
  `waivers_revision` to NULL, for `BOTH` (the default, and the only action before 2.89.0) does both. Nothing else is
  touched: the stored rule, its records, overrides, waivers and results stay exactly as they were, and
  `GET /integration/conformance/v1/rules/{key}` keeps answering the STORED revision (the high one) until a push applies.
- **The rule floor:** both floor checks of `pushRule` (the pre-lock stale answer and the one under the lock) hold only
  while `revision_reset_at` is NULL (`StoredRuleHead.holds`). The next push of ANY revision applies, and every applied
  push writes `revision_reset_at = NULL`: the floor is back, at the revision that push carried. A push that does not
  apply never clears the marker.
- **The waiver floor:** `waivers_revision = NULL` already means "no set was ever pushed, so a first push of any revision
  applies" (V55, `WaiverHead.supersedes`), so `replaceWaivers` needs no change; the set pushed after a reset sets the
  new floor.
- **Answers:** the POST answers (`ConformanceRevisionResetDone`)
  `{key, revision (kept), waiversRevision (the one a WAIVERS/BOTH reset CLEARED, null when there was none; the current
  one after RULE), resetAt, floor}`; the GET `{key, revision, waiversRevision (current), resetAt}` with `resetAt`
  non-null exactly while a rule reset waits for its push. A second `RULE`/`BOTH` reset while one is pending re-stamps
  `resetAt`. Audited as `conformance.rule_revision_reset` (`byUserId`, `key`, `revision`, `waiversRevision`, `floor`),
  once per POST that FOUND the rule (an unknown key answers `404`
  and is not audited).
- **Operating it:** stop the source of the high revision first (fix Hammurabi's counter), then reset, then let the next
  push land. A stale in-flight push that was already on the wire may apply ONCE after the reset; the next higher
  revision then corrects it. Nothing here deletes history.
- **The page:** `ConformanceRule.tsx` shows a default-variant "Reset revision" button to admins only, behind a confirm
  dialog that names the stored revision, and a gray "Revision reset - waiting for the next push" badge while `resetAt`
  is set (`.claude/docs/web/conformance.md` "Conformance").
- **Tests:** `ConformanceServiceTest` (stuck at 100, reset, push 5 applies and clears the marker, push 4 no longer
  applies; the waiver set likewise; unknown key; a deleted rule; a second reset), `ConformanceRoutesTest` (403/404/400,
  the audit event), `AnonymousAccessTest`, `MigrationChecksumTest`, the e2e journey in `conformance.spec.ts`.
- **Naming the floor (2.89.0):** the POST takes an optional JSON body `{"floor": "RULE" | "WAIVERS" | "BOTH"}`
  (`ConformanceRevisionResetRequest`; no body, an empty or blank one, or an omitted member = `BOTH`, exactly the 2.45.0
  action).
  `RULE` only stamps `revision_reset_at` (the waiver floor stays, so a stale waiver push in Hammurabi's retry queue is
  still refused); `WAIVERS` only sets `waivers_revision` to NULL and leaves `resetAt` as it was (a pending `RULE` reset
  included); `BOTH` does both. A non-empty body must be `application/json` and decode strictly: an unknown `floor`, an
  unknown member or malformed JSON is a `400` with a fixed message that never echoes the body, and a body over 1 KiB is a
  `413` (read before the content type is checked). Order: `401`, `403`, the disabled `404`, the path-key `400`, the body `400`/`413`, then the unknown-key `404`
  (the attestation POST's order: no existence read before the body is valid). The answer
  (its own schema, `ConformanceRevisionResetDone`, `floor` required) adds `floor`; its `waiversRevision` is the one a `WAIVERS`/`BOTH` reset cleared and the
  current one after `RULE`; the GET keeps its 2.45.0 shape with no `floor` member at all. The audit event gains `floor`.
- **Cancelling (2.89.0):** `DELETE …/revision-reset` (`ConformanceService.cancelRevisionReset`, the same lock) clears a
  pending `revision_reset_at`, so the rule floor is back at the stored revision and a push at or below it is refused
  again. It answers `204` whether or not a reset was waiting (same guard order as the GET; unknown key `404`; deleted and
  closed rules qualify) and is audited as `conformance.rule_revision_reset_cancelled` only when one was. A cleared waiver
  floor cannot be put back: its old revision is gone, and the next waiver-set push sets the new floor. There is no
  expiry; cancel is the way out of a forgotten reset. Tests: the floor and cancel cases of `ConformanceServiceTest` and
  `ConformanceRoutesTest` (exact JSON of the POST and GET answers), and the extended e2e journey.

## Reconciliation

`ConformanceReconciler` (`conformance/ConformanceReconciler.kt`) keeps one OPEN record per entity in an ACTIVE rule's scope. It starts
on `ApplicationStarted` when `CONFORMANCE_ENABLED` (its own `SupervisorJob` scope, cancelled with a bounded join on
`ApplicationStopping`, the telemetry sampler's idiom; `ConformanceReconcilerKey` publishes it, `ConformanceOverridesKey` is the test
seam for the clock, the interval, the first-cycle delay, the retry base and the wake spacing) and turns whenever a push
or an entity write wakes it or a deadline passes. The
first cycle waits 10 seconds so boot's own work is not competing with a workspace read.

- **Schedule (`turn`):** a turn runs the FULL cycle (every ACTIVE rule) when the full-cycle deadline has passed, however the loop was woken, and
  otherwise a keyed cycle over the rules pushes named. The deadline (`reconcileIntervalSeconds` after the last full cycle that COMPLETED) never
  restarts on a keyed turn, so pushes arriving faster than the interval cannot starve the periodic cycle.
- **Entity-write wake (2.43.0):** a COMMITTED entity write (`EntityService.writeTransaction`, the one place create, update, sync, delete and so every
  import row, bulk-change row, MCP write and `_team`/`_user` write pass through) or blueprint write (`BlueprintService.writeTransaction`: a blueprint edit can
  invalidate a scope query or move ownership) calls `ConformanceReconciler.requestReconcileAll()` AFTER its transaction, never inside it and never awaited
  (`onWriteCommitted`, wired in `Database.kt` only while `CONFORMANCE_ENABLED`; off, no hook exists and a write pays nothing). It sets ONE flag and sends one
  conflated wake token, so a batch shorter than the spacing (a 200-row import or bulk change) makes one cycle, plus one more when a write committed while that
  cycle ran (the flag is taken BEFORE the cycle, so such a write re-arms it); a longer batch makes about one cycle per spacing while it runs. The hook is
  `wakeAfterCommit` (`infra/db/Locking.kt`): a refusal (it rolled back) and a `404` answered as `affected = 0` wake nothing, a `CancellationException` after the
  commit still wakes (the row is written, a spurious wake is harmless), and a no-op PUT wakes (it bumps `updatedAt`, so
  it is a write). The next turn runs a FULL cycle (an edit can move any rule's scope), but never sooner than
  `DEFAULT_WAKE_SPACING_MILLIS` = 5 s after the previous cycle ENDED (the retry base: a refused cycle waits as long), so a stream of single edits is at most one
  workspace read per gap plus the cycle's own duration. A wake never runs a full cycle early while a FAILED or SKIPPED
  full cycle is backing off (or has given up
  until the next interval): `fullRetryBlocked` holds the wake until a full cycle completes, so the retry backoff and its
  attempt cap stay in force. A wake cycle that completes restarts the full-cycle deadline like any full cycle, so the
  periodic cycle
  is the safety net, not the freshness mechanism: an entity edited or created with a `repository` is in `/due`, the records and the repository index within
  seconds. The test seam is `ConformanceOverrides.wakeSpacingMillis`; `ConformanceWakeTest` pins the end-to-end wake (the periodic interval stays 900 s), the
  conflation, the spacing and the mid-cycle re-arm.
- **Cycle budget (2.43.0):** a cycle evaluates its rules in order until `cycleBudgetMillis` of wall-clock time has passed since the first rule started, derived
  from the interval, not configured: `min(interval / 2, 30 s)` (`cycleBudgetFor`, `CYCLE_BUDGET_CEILING_MILLIS`; the 30
  s ceiling is fifteen worst-case evaluations at
  the 2 s query deadline, and the snapshot, the permit and the ledger reservation are held for the workspace load, plus
  the budget, plus the rule in hand when it runs out). The first rule always runs, the rule in hand
  always finishes, and the rules NOT reached are carried over: the next cycle evaluates them first, in the order they
  were first skipped (a round robin; a rule the database order always puts first, such as a never-stamped
  `SCOPE_INVALID` one, cannot hog the front), and the loop schedules them as a keyed cycle after the
  retry base (`continueCarriedOver`, not at once: the workspace is re-read), so a slow or failing rule cannot starve the rest. A cut cycle ends `COMPLETED`.
  Only a COMPLETED cycle schedules a continuation, it never lowers a retry already pending (the carried keys ride it), and a rule that is backed off leaves the
  carry-over (the backoff governs it), so a carried rule cannot keep a keyed cycle running for ever.
  The budget comes from the CONFIGURED interval even when a test shortens the loop's (`ConformanceOverrides.intervalMillis`).
- **Failure backoff (2.43.0):** a rule whose evaluation ended `SCOPE_EVALUATION_FAILED` is not evaluated again until a backoff has passed: the retry base,
  doubling per consecutive failure, capped at the interval, in memory per instance. Its stored health stays visible and unchanged while it is skipped. A push
  resets it (`requestReconcile(key)` clears the entry, and a new revision never matches the revision that failed), and any non-failed evaluation (members, or
  `SCOPE_INVALID`, which is deterministic and cheap) clears it. When every active rule is backed off the cycle reads no workspace but still refreshes the
  repository index. Known trade-off: a mid-cycle ledger refusal (other reads holding the ledger) is also
  `SCOPE_EVALUATION_FAILED` and so also backs the rule off,
  although it is contention, not a property of the rule; the backoff is at most the interval and a push clears it.
  `ConformanceReconcileBudgetTest` pins the budget, the carry-over, the backoff and its reset.
- **Retries:** a keyed cycle that is skipped (no permit, ledger contention) or fails puts its keys back and retries them after a bounded
  backoff: 5 s, doubling per attempt, capped at 60 s, at most 5 attempts (a wake-up before the retry is due does not run it early); after
  the last the keys are left to the next full cycle, which covers every rule. A skipped or failed FULL cycle is retried the same way.
  The base is the `retryBaseMillis` override, so tests drive the whole schedule with an injected clock and `turn()`, no sleeps.

- **One snapshot per cycle:** the only whole-workspace read is `withScopeWorkspace` — ONE `entity-query` permit and ONE ledger
  reservation however many rules are ACTIVE (`security.md` "Whole-workspace content reads are admitted through the one read ledger").
  Each rule is compiled and evaluated over that snapshot OUTSIDE any transaction, on the query pool, under a fresh budget. The rule
  heads (key, revision, query — never `document`) are read first, the least recently reconciled first. Since 2.49.0 (`ENTITY_SHARED_WORKSPACE`, on
  by default) that snapshot is the SHARED workspace generation of the current ontology revision (`security.md` "A shared read holds only its own
  working set, beside the generation it leased"): the cycle holds ONE lease on it for its whole budget, its reservation is a background one
  opened beside the generation (1 KiB a row, `queryRoom`), a cycle never waits for a build another reader has in flight (that is contention: SKIPPED)
  and builds one itself as a background reservation, refused like any background admission while a user's read waits for room. The lease is released
  when the cycle's block ends; a generation that leaves no room for the cycle beside it is not used (the cycle loads its own snapshot as before).
  The scope preview and the Errors report's check phase read the same generation (the preview within its integration wait, the check phase
  within the Errors request's wait, for a build in flight only).
- **One short locked write per rule:** `lockingTransaction` on `conformance_rules` ("The writer lock" above), which RE-READS the rule
  and skips the write if its revision or status changed since the cycle read it (a newer push owns the rule; the next cycle sees it).
  Within it: leavers get `left_at`, joiners a record carrying the rule's own enforcement — **the newest closed record of
  the same `(rule, entity)` that holds NO `conformance_results` row is REOPENED** (2.42.1: ONE constant-text
  `UPDATE … RETURNING` over a jsonb array of the joiners, resetting `left_at`, `entered_at`, `team`, the rule's own
  `mode`/`check_id`/`freshness_days`/`cadence_days`, `overridden = false` and `recheck_requested_at = NULL`, exactly
  what a fresh insert gets), and only the joiners not reopened are inserted (`insertRowsIgnoringConflicts`); a closed
  record that HOLDS a result (an attestation or a runner result) stays closed history and its returning entity gets a
  NEW record. Without the reopening a rule flipping ACTIVE/WITHDRAWN, or users flipping a scope property, would add one
  empty row per flip for ever (records are never deleted); with it the rows are bounded by rules x entities plus the
  rows that hold evidence. Every read path filters `left_at IS NULL`, so no surface shows a closed record. The probe
  reads the rule's closed records of the joining entities through
  `idx_conformance_records_closed (rule_id, entity_id, id) WHERE left_at IS NOT NULL` (V56, 2.42.1;
  `ConformanceReopenSqlPlanTest` pins that the plan never scans the table), stayers
  have their `team` list refreshed (2.43.0: ONE constant-text `UPDATE` over a jsonb array of the changed stayers, `REFRESH_TEAMS_SQL`/`refreshStayerTeams`, the
  `REOPEN_RECORDS_SQL` shape, instead of one `UPDATE` per member under the table lock; the team is the stored JSON text,
  compared verbatim with `IS DISTINCT FROM`, and never
  case-folded: the PostgreSQL `lower()` rule is for identity keys), the record columns of the enforcement in force are
  synced when the rule has overrides ("Overrides"), and the rule gets `last_reconciled_at`, `undetermined_count` and its
  health.
- **Health:** `SCOPE_EMPTY` when nothing is in scope (an evaluated empty scope is a real answer: the records close); else
  `SCOPE_DROPPED` when `2 x new < previous` open records (informational: the membership still changes; the next unchanged cycle
  clears it); else none. More than `maxScope` entities is `SCOPE_TOO_LARGE` with the membership untouched. A query that no longer
  parses or validates is `SCOPE_INVALID`, a missed evaluation deadline or binding limit or a ledger refusal mid-cycle is
  `SCOPE_EVALUATION_FAILED`: both change the health only and **never empty a scope**, and neither stamps `last_reconciled_at`.
- **Contention skips, never fails:** no free permit, or other reads holding the ledger while the workspace loads, skips the cycle
  without touching any state (a DEBUG line; the loop retries, above); a workspace too large for the ledger on its own fails every rule's
  evaluation. These background refusals are NOT counted in the telemetry pressure figures (`queryRefusals`, the ledger's `refusals`):
  `withScopeWorkspace(background = true)` and `ReadLedger.open(countRefusals = false)` keep them out, so the panel shows user traffic only.
- **Failures** are logged per rule (WARN, the rule key and `safeForLog()` only — never a query text) and do not stop the other rules or the
  loop. A JVM `Error` (an `OutOfMemoryError` while the workspace loads) is not an `Exception`, so `catchingFailures`
  lets it through: the loop's cycle boundary (`guardedCycle`) catches
  `Throwable` too (2.42.1), rethrows cancellation, logs the CLASS NAME only at ERROR, ends that cycle `FAILED` (retried
  after the backoff like any failed one) and the loop carries on —
  it never ends for the life of the process. Cycles never overlap (one `Mutex`); the state (pending-key set, conflated
  wake-up channel, mutex) is per instance, an item of
  `BACKLOG.md`'s scaling constraint.
- **The repository index is refreshed after the rules:** every cycle that has an ACTIVE rule and is ADMITTED (it got its
  `entity-query` permit and its ledger room; a cycle
  whose every rule is backed off reads no workspace, "Failure backoff", but still refreshes the index) refreshes
  `conformance_repositories` once the rules are reconciled and the permit and reservation are released ("The repository
  index"); a cycle with no ACTIVE rule, or one
  that is skipped under contention, projects nothing, so a retry never repeats the whole-workspace projection. A failed
  refresh is logged (WARN, `safeForLog()` only),
  the rules are still reconciled, and the cycle ends `FAILED` so the loop retries it.
- **Primary team:** a multi-team entity is shown, bucketed and filtered by its FIRST effective team value; the record stores the whole
  list as JSON (`team`), refreshed while the record is open.
- **Enforcement:** `ConformanceReconcilerTest` (injected clock, `runCycle` called directly; the loop surviving a fatal
  `Error` through the `cycleFault` seam, and one inside the workspace block through `workspaceFault`: the permit and the
  cycle lock are free for the next turn), `ConformanceRecordReopenTest` (a returning entity reopens its evidence-free
  record, a record holding a result is never reopened, three ACTIVE/WITHDRAWN flips never grow the rows, an override and
  a waiver at the reopening cycle, and every reset column — mode and check, an override dropped while closed, the team —
  pinned), `ConformanceReopenSqlPlanTest` (the V56 index serves the probe), `ConformanceLifecycleTest`,
  `ConformanceRecordsRoutesTest` (the push wakes the loop).

## Summary and records

Both reads (6.6 and 6.7) are in-memory over a rule's CURRENT records — its open records of live entities, none unless the rule is ACTIVE —
read in one repeatable-read, read-only transaction (`ontologyReadTransaction`, so the rule row and its records are one snapshot) that selects
scalar columns only: the rule's, never its `document`, and the join of `conformance_records` to `entities` and `blueprints` on identity columns
(no document column, so no ledger reservation; at most `maxScope` rows). The push's stale-check and locked read select
only the columns they use too. The status is derived per row at read time (`conformanceStatus`, below) and never stored.

- `summary`: `{key, revision, scopeHealth, lastReconciledAt, total, byStatus, byTeam, undetermined}`; `byStatus` always carries all seven
  statuses (the contract's order), `byTeam` has one entry per PRIMARY team (`null` = unowned), the biggest first, with zero counts omitted
  from each entry's own `byStatus` too.
- `records`: the standard `PageResponse` `{items, page, pageSize, total}` (`pageSize` 1..100, default 20), sorted worst status first
  (`NON_COMPLIANT`, `STALE`, `UNKNOWN`, `ADOPTING`, `EXEMPT`, `NOT_APPLICABLE`, `COMPLIANT`) and then by identifier (blueprint and id break ties). There is no
  `sort` parameter (any value is a `400`). `status` is one of the seven (`NOT_APPLICABLE` since 2.52.0; `CLOSED` and
  anything else is a `400`); `team` matches the PRIMARY team
  case-insensitively. Every row carries `latest`, `freshUntil`, `dueOn` and `waiver`, explicit `null`s when they do not apply, and `mode` is the
  RECORD's (its mode in force: the rule's, or the entity's override's, "Overrides"). `total` counts the matching records across all pages. Since 2.40.0:
  `latest` is `{verdict, checkedAt, evidenceUrl, reporter}` — the record's newest result of its mode in force or `null` until one exists: the newest
  ATTESTATION of a MANUAL record (`evidenceUrl` null without evidence, `reporter` the attesting person's name as it was at attest time), the runner's
  newest decisive result (PASS, FAIL or, since 2.52.0, NOT_APPLICABLE) of an AUTOMATED record's check id in force
  (`reporter` the runner's client name), or, since 2.41.0 and only when that record has no decisive result,
  its newest `ERROR` (`verdict` `ERROR`; the record is then UNKNOWN); `dueOn` is a `YYYY-MM-DD` UTC date string on a MANUAL row
  (it was typed as an integer in 2.39.0, where it was always `null`, so no client could have depended on it); `freshUntil` is the INSTANT an AUTOMATED
  row's newest decisive result stops being fresh (`checkedAt` plus the freshness window in force, in days, times 86 400
  000; `null` until a decisive result exists and on a MANUAL row); `waiver` is `null`
  unless the row is `EXEMPT`, when it is the waiver in force (T-CR-6, "Waivers"). The rows are pinned by the fixtures
  `records-page` (AUTOMATED), `records-page-manual` (MANUAL, T-CR-3) and
  `records-page-exempt` (EXEMPT, T-CR-6).
- **The latest result:** two statements select it, each the ONE place for its mode (`ConformanceResults.kt`), in the SAME repeatable-read snapshot as the
  rule and its records and outside the ledger (small tuples, at most `maxScope`). `newestAttestationSql` (callers `latestHeadsOfOpenRecords` and
  `latestHeadsOf`) serves every MANUAL rule's open records: for each record, an index-ordered top-1 of its `ATTESTATION` rows whose verdict is PASS or FAIL
  (`ATTESTATION_VERDICTS`, pinned to those two: an `ERROR` or a `NOT_APPLICABLE` is a runner's verdict and is never an attestation's)
  (`CROSS JOIN LATERAL (… ORDER BY checked_at DESC, id DESC LIMIT 1)`, so O(records) whatever the number of results; the full text is in "The
  attestation write"). `newestRunnerHeadSql` (callers `latestRunnerHeadsOfOpenRecords` and `latestRunnerHeadsOf`) serves every AUTOMATED rule's: two lateral
  top-1 probes per record over the RECORD's own `check_id` in force (`y.check_id = r.check_id`, V55: the rule's current
  one, or the entity's override's, kept on the open
  record, so an amended check id resets the status while the old results are kept and ignored, and the statement joins
  no rule) and `source = 'RUNNER'`, the newest decisive result first (V54's `idx_conformance_results_runner_decisive`,
  re-created by V62 over `'PASS', 'FAIL', 'NOT_APPLICABLE'`) and the newest `ERROR`
  only when there is none (`idx_conformance_results_runner_error`, a one-time filter on the first probe's miss). An `ERROR` therefore ranks behind an older
  decisive result without any scan of the errors, however many a `report` key (the least trusted credential) wrote; the literals `'RUNNER'`, `'ERROR'`
  and the decisive verdicts `'PASS'`, `'FAIL'`, `'NOT_APPLICABLE'` are in the SQL text, never bound parameters, because
  a generic plan cannot prove a partial index's predicate from a parameter.
  `ConformanceLatestHeadSqlPlanTest` pins the attestation statement's plan (a `Limit` over an index scan of
  `idx_conformance_results_record`, no sequential scan; the shipped open-records
  predicates `OPEN_MANUAL_RECORDS` / `OPEN_AUTOMATED_RECORDS`) and, on skewed
  data after `ANALYZE` (20,000 results on one record), the runner statement's: both
  `idx_conformance_results_runner_decisive` and `idx_conformance_results_runner_error` are
  index-scanned, with no `Sort`, no sequential scan of `conformance_results` and no `conformance_rules` in the plan
  (sequential scans disabled for the probe, so the pin is about the plan shape the query allows).
  Newest means greatest `checked_at`, the greater id breaking a tie; a result of another `source` or check id, and a
  verdict this build does not know, is ignored.
  The evidence URL (up to 2000 characters) and the reporter name are loaded by
  `latestDetails`, by result id, for the page's rows only; `note` and `document` are never selected, except the runner's
  `message` (`note`, an AUTOMATED row's) for the
  ONE page of an entity's Rules section (`runnerMessages`). The summary needs only the heads.

## The people reads

Section 6.10's read half: `/api/v1`, any authenticated user (bare `call.caller()`), pure reads, never audited, declared under tag `conformance`
(`conformance/ConformanceRoutes.kt`).

- **Applies when:** the SPA (or anyone signed in) reads the feature flag, the rule mirror or an entity's records.
- **Requirement:** the routes are ALWAYS registered inside `authenticate {}` — the anonymous sweep (`AnonymousAccessTest`) walks every `/api/v1`
  operation and needs its `401`. While `CONFORMANCE_ENABLED` is false a signed-in caller gets a typed `404` `Conformance is not enabled` from
  every one of them but `/status` (decided right after `caller()`, before any query parameter is read), and `/status` answers `{enabled:false}`.
  `GET /api/v1/conformance/status` → `{enabled}` is how the SPA learns the flag.
- **Reference:** `ConformanceRoutes.kt`, `ConformanceReads.kt`, `.claude/docs/authorization.md`, `.claude/docs/list-endpoints.md`.
- **Enforcement:** `ConformanceRoutesTest` (disabled and enabled, the list's paging and sort, the twins against the integration answers, the
  entity rows), `AnonymousAccessTest` (the `401` sweep), `NegativeIdTest`.
- **Exception:** none.

- `GET /api/v1/conformance/rules` — the standard paged list over the mirror (`parsePaging`, SQL paging): deleted rules excluded, each item
  `{key, name, status, url, supersededBy, scopeHealth, lastReconciledAt, recordCount}` where `recordCount` is the rule's CURRENT records (open, of live
  entities; `0` unless ACTIVE). Sortable `key`, `name`, `status`, `lastReconciledAt` (and `id`), default `key` ascending. No `document` column is read.
- `GET /api/v1/conformance/rules/{key}`, `…/summary`, `…/records` answer exactly what their integration counterparts answer: the same
  `ConformanceService` calls, the same `$ref` schemas, so `ConformanceRoutesTest` compares the two bodies for equality (errors included).
- `GET /api/v1/entities/{id}/conformance` — the entity's CURRENT records across rules in the page envelope, worst status first then rule key (no `sort`
  parameter, any value is a `400`):
  `{key, name, url, status, mode, overridden, latest, dueOn, freshUntil, message, recheckRequestedAt, waiver}`, `status`
  derived exactly like a record row's (`conformanceStatus`), `mode` the
  mode in force for THIS entity (the rule's, or its override's, "Overrides") and `overridden` (Toadie's own member)
  whether it is the override's, `latest` the newest result of that mode or `null`, (2.40.0) `dueOn` the same date string
  as a record row's (`null` for an AUTOMATED rule)
  (2.41.0) `freshUntil` the same instant as a record row's, (2.42.0) `waiver` the same object as a record row's
  (non-null exactly when `status` is `EXEMPT`). `message` (Toadie's own member; 6.7's `latest` has none) is the runner's
  message of `latest`
  and `recheckRequestedAt` the instant of a pending re-check request: both only on an AUTOMATED row, `null` otherwise
  and when absent. An unknown or soft-deleted entity is a `404`; an entity in no scope is an empty page. It is its
  own `@Resource` in this package so `entities/` does not import it.
- `GET /api/v1/entities/{id}/conformance/{key}/results` (2.46.0) — the runner's result history, "The result history".
  Same `@Resource` family as the attestations route, any authenticated user, a pure read, never audited.
- **Bounds:** unlike the integration routes the `/api/v1` twins take no admission permit and have no 30-second request deadline; they are bounded
  by the connection pool and the 45-second response deadline (`persistence.md` "Response deadline"), and each
  materializes scalar rows only: at most `maxScope` for a rule's summary and records, at most `maxRules` for an entity's
  rows, one page plus its grouped counts for the rule list. The one rule-document read,
  `GET /api/v1/conformance/rules/{key}` (the Attest dialog reads it on every open; the stored document can reach 4 MiB),
  is admitted through the read ledger
  like every whole-content read (`ConformanceService.readRuleBody`, 2.45.0): its size is read as a scalar first, 8x it
  is reserved, the response is encoded inside the reservation, and a full ledger is the usual `429` (`security.md`
  "Whole-workspace content reads are admitted through the one read ledger").
  The two history reads (`…/attestations`, `…/results`, 2.46.0) are bounded by the page-size ceiling, not by the
  workspace: one count and one page of at most 100 scalar rows per request, the record resolution and the twin lookup
  riding inside those two statements as subqueries ("The history follows the identity"), so no id list grows with the
  history; `…/results` adds one constant read of the discounted reporters. They take no ledger reservation.
- **Errors report:** the Port-world Errors report (`GET /api/v1/entities/errors`) gains `rules` and `checkedRules`: one report-only row per non-deleted rule
  whose `scopeHealth` is set (`ConformanceErrors.kt`, REST only, never narrowed by the filters), passed the flag by the route so a health left behind by a
  later-disabled feature is never reported. Non-compliance is NOT a row (decision D4).

## The attestation write

Section 6.10's write half: a person's review of an entity against a MANUAL rule, plus its history read
(`conformance/ConformanceAttestation.kt`, `ConformanceResults.kt`, `ConformanceRoutes.kt`), declared under tag `conformance`
(`createEntityConformanceAttestation`, `listEntityConformanceAttestations`).

- **Applies when:** adding or changing a way a person (never a key) writes a result, or anything that reads or writes `conformance_results` on a
  person's behalf.
- **Requirement:** `POST /api/v1/entities/{id}/conformance/{key}/attestations` `{verdict, note, evidenceUrl?}` is open to ANY authenticated user (design
  decision D2: the shared-workspace rule; the user is recorded, never gated). **The answers, in this order and no other** (this list is the ONE home
  of the order; `authorization.md` and `list-endpoints.md` link here):
  1. `400` for a malformed `{id}` (non-numeric, overflowing, negative) — even signed out: the resource decode and the pre-routing negative-id
     interceptor run before authentication (the P1 caveat of `authorization.md`);
  2. `401`;
  3. `429` — the per-user bucket (below), before everything that follows;
  4. `404 Conformance is not enabled`;
  5. `400` for the path key's grammar, then the body: a content type other than `application/json` (checked first), then a body larger than
     64 KiB, which is a `413` while it streams (the integration routes' cap, `receiveBoundedBody`), then malformed JSON,
     an unknown or missing member, a verdict other than `PASS`/`FAIL`
     (`ERROR` included), a missing or blank `note`, a `note` over 2000 characters after the trim, with a control character other than line breaks and
     tabs, or with a bidirectional control or line separator (the full set of 14: U+061C, U+200E, U+200F, U+2028,
     U+2029, U+202A-U+202E, U+2066-U+2069; `hasBidiControl`), an `evidenceUrl` that is not an absolute ASCII `https` URL
     of at most 2000
     characters without credentials (empty userinfo, an oversized port and a blank value included; the length is checked before the URL is parsed;
     an internationalised host must be written in punycode);
  6. `404` for an unknown or soft-deleted entity (its blueprint soft-deleted included), then for a key never pushed;
  7. `409` for a rule that is not `ACTIVE`, then an entity not in the rule's scope (no OPEN record), then an entity whose mode in force is `AUTOMATED`
     (the rule's own mode, or the entity's override's, "Overrides");
  8. `201` with `Location` = the attestations collection (there is no member read) and `{id, verdict, checkedAt, note, evidenceUrl, reporter}`.

  **The bucket** (H): `conformance.attestationsPerMinute` (1..600, default 30, `CONFORMANCE_ATTESTATIONS_PER_MINUTE`, validated on every boot) is a
  Ktor `RateLimit` token bucket named `conformance-attest`, registered in `auth/RateLimits.kt` beside the others (the plugin installs once) and
  mounted on the POST ONLY, inside `authenticate`, keyed by the verified `userId` claim — never the address. A route interceptor runs before its
  handler, so the bucket answers right after the `401` and before the disabled `404` and the `400`s: every POST of the caller counts, a refused
  one included, which also bounds a flood of malformed requests, and a disabled deployment throttles too (harmless). Over the limit: `429`, a
  `Retry-After` of 1..60 seconds and the repo's usual problem body. The module runs after `configureRateLimits`, as every route
  module does (`application.yaml`). The history GET is never limited.

  The bounds are `sanitizeAttestation`, enforced by the route AND the service (`attest` re-runs it BEFORE taking the lock, so an invalid body never
  waits for it), and the evidence URL goes through the package's one `requireWebUrl` (also the rule `url`'s check). `checkedAt` is the feature clock at
  the write (never client-supplied), `reporter` the user's `users.name` read in the SAME transaction as a snapshot, the row stores `reporter_id`
  beside it. `resolveRecord` (a sealed `RecordResolution`) does the 404/409 reads inside `lockingTransaction(LOCK_CONFORMANCE_RULES)`, so a push, a
  withdrawal or the reconciler's close that committed before the write is seen exactly; entity liveness is the direct join of `entityRecords`, never
  `EntityService.exists` (a second transaction). A refused write stores nothing and is not audited; a repeat is a second attestation (no
  idempotency key, API-IDEM-001 is a registered gap). Success is audited as `conformance.attested` (`observability.md`).
  **The newest result stays O(records)** — `newestAttestationSql` is an index-ordered top-1 PER RECORD (`CROSS JOIN LATERAL … ORDER BY checked_at
  DESC, id DESC LIMIT 1` over V53's index, bound parameters, raw SQL because the DSL has no `LATERAL`), never a `DISTINCT ON` that reads every
  result: however many attestations a record holds, the summary, records and entity reads probe the index once per record.
  **The history** `GET …/attestations` is the page envelope over the `ATTESTATION` rows of EVERY record of the entity
  and the rule (2.46.0, "The history follows the
  identity" below), a runner row never listed, SQL-paged in one repeatable-read snapshot with the resolution; sortable `checkedAt` and `id`, default
  `-checkedAt,-id` (`list-endpoints.md` "Sub-collections"). Each item also carries `recordClosedAt` (the instant the record it belongs to closed, null for the
  open record's rows and on the write's `201`) and `entityDeleted` (true for a row of a soft-deleted entity of the same
  identity, false on the `201`). It answers
  the same `404`s as the write (disabled, unknown entity, never-pushed rule), `400` for the key grammar, and lists the records' attestations WHATEVER the
  rule's mode now is — a rule amended to AUTOMATED keeps them (kept, ignored by the status, counted again if the rule returns to MANUAL). A rule that is not
  `ACTIVE`, or an entity out of scope, is NOT a refusal and not an empty page (before 2.46.0 it was): it answers its
  closed records' rows, an empty page only when
  there are none. It is the one read that returns the `note` (the status reads never select it).

  **The history follows the identity (2.46.0, decision D1):**
  - **Applies when:** anything lists an entity's results against a rule: the attestation history, the runner result
    history ("The result history"), a future twin of either.
  - **Requirement:** the records a history covers come from ONE statement pair, `HISTORY_COUNT_SQL` and `historyRowsSql`
    over the shared `HISTORY_FROM_SQL` (`ConformanceHistory.kt`), run after the
    rungs `resolveEntityRule` shares with `resolveRecord` (an unknown or soft-deleted entity, then a never-pushed rule:
    both `404`). The statements READ every result of the read's source whose
    record is of the rule and belongs to the live entity, open or closed, PLUS the records of SOFT-DELETED entities with
    the same blueprint row and the same `lower(identifier)` (PostgreSQL's own
    `lower()` on both sides, never Kotlin's `lowercase()`), flagged `entityDeleted`. Both the record resolution and the
    twin lookup (`HISTORY_TWIN_ENTITIES_SQL`, through V61's partial index
    `idx_entities_deleted_identity ON entities(blueprint_id, LOWER(identifier)) WHERE marked_as_deleted`) are SUBQUERIES
    of those two statements: no record-id list or twin list is read into
    Kotlin and bound back, so the statement text and its bind count never grow with the evidence, and `left_at` and the
    record's entity are read, through the join, for the page's at most 100 rows only. A record of another
    rule, another blueprint, another identifier or a live entity is never covered; a record that holds no result of the
    source contributes no row. Count and rows run in the one `ontologyReadTransaction`; a page is at
    most 100 rows of scalar columns, so the read needs no ledger reservation.
  - **Rename adopts too:** the identity is all the twin lookup compares, so RENAMING a live entity (a `PUT` with another
    `identifier`) onto the identifier of a soft-deleted entity of the same blueprint (case-folded) adopts that
    entity's history exactly as a re-creation does, labelled `entityDeleted`; an entity renamed AWAY keeps no history of
    the old name (its own records stay its own). It is the same audience as before the deletion (see Disclosure), and
    pinned by a test rather than prevented: a rename is a deliberate act of someone who may write the entity.
  - **Disclosure:** the attestations of a deleted entity become readable again, by anyone who can read the entity, once
    that identity is re-created (the same audience that read
    them before the deletion: every signed-in user). Deleting an entity never erased its history; it only made it unreachable until now.
  - **Reference:** `persistence.md` "V61", `list-endpoints.md` "Sub-collections", `security.md` ("Stored evidence URLs").
  - **Enforcement:** `ConformanceHistoryTest` (the records of both memberships, the deleted twin across a case-changed
    re-creation, another blueprint's and another identity's rows never listed, paging and sort over the union, a
    withdrawn rule and an out-of-scope entity answering their closed rows), `ConformanceAttestationTest`,
    `ConformanceResultHistoryTest` (the same resolution for the runner), `ConformanceHistorySqlPlanTest` (the SHIPPED
    count and rows statements reach the deleted twins through `idx_entities_deleted_identity`, never a read of the
    blueprint's rows, and the rule's records through V52's open and V56's closed partial indexes over 33,000 other
    records, never a scan: the tautology `left_at IS NULL OR left_at IS NOT NULL` in `HISTORY_FROM_SQL` is what lets the
    planner prove each partial index), the rename case of `ConformanceHistoryTest`, `MigrationChecksumTest`.
  - **Exception:** none.
- **Reference:** `persistence.md` (the cooperating-writer protocol, never a second transaction), `observability.md` (`conformance.attested`),
  `authorization.md`, `list-endpoints.md`, `security.md` ("Stored evidence URLs"). The runner's side of the same table is "Reporting results".
- **Enforcement:** `ConformanceAttestationValidationTest` (each bound, the URL matrix), `ConformanceAttestationTest` (the ladder in order with nothing
  stored, the row and the name snapshot, the audit without the note or the URL, history paging and sort, the disabled `404`s, credentials that are not
  an access token, the body cap, the in-process S3 loop through the real routes), `ConformanceAttestationRateLimitTest` (the bucket),
  `ConformanceAttestationConcurrencyTest` (the held rule lock: the write is observed waiting, a record closed meanwhile is the not-in-scope `409`
  with no row; an invalid body never waits), `ConformanceLatestHeadTest` (5000 results),
  `ConformanceLatestHeadSqlPlanTest` (the plan shape), `ConformanceConfigTest`, `NegativeIdTest`,
  `ConformanceRoutesTest` (disabled list), `AnonymousAccessTest` (the `401` sweep), `AuditCatalogTest`.
- **Exception:** none. Attestations of a record that is no longer open are not WRITABLE (the write needs the open
  record, `409` otherwise) but, since 2.46.0, they are listed.

## The result history

`GET /api/v1/entities/{id}/conformance/{key}/results` (2.46.0, `conformance/ConformanceHistory.kt`, operation
`listEntityConformanceResults`, tag `conformance`): what the runners
reported for an entity against a rule, the people's counterpart of the runner's own report.

- **Applies when:** anything reads the `RUNNER` rows of `conformance_results` for people, or changes what a discount shows.
- **Requirement:** a standard SQL-paged list (`{items, page, pageSize, total}`, `pageSize` 1..100, sortable `checkedAt`
  and `id`, default `-checkedAt,-id`) over the same `HISTORY_FROM_SQL` statement pair with `SOURCE_RUNNER` — the SAME
  record resolution as the attestation history ("The history follows the identity"), so closed memberships and a deleted
  twin's records are covered and labelled with the same two members. Each item:
  `{id, verdict (PASS|FAIL|ERROR), checkedAt (the runner's clock), receivedAt (`created_at`, the server's), checkId, runId, message (the runner's `note`), evidenceUrl, reporter (the client's name as it was), discounted, recordClosedAt, entityDeleted}`
  — every verdict, every check id (a result of a check id since amended is kept data and listed with its own `checkId`),
  attestations never. Answers, in order: the malformed `{id}` `400` (even signed out), `401`,
  `404 Conformance is not enabled`, `400` for the key grammar and the paging parameters, `404` unknown or soft-deleted
  entity then never-pushed rule; no rate limit (a pure read), no audit event.
- **Discounted rows are shown, never hidden:** `discounted` is true when the row's `reporter_id` is a service account of
  a DISCOUNTED `report` key (V59), read through the ONE spelling of that predicate, `DISCOUNTED_REPORTERS_SQL` (a single
  constant statement over the integration clients, run once per page that has rows), so it can never drift from what the
  status reads skip. The history is the audit view of what a runner wrote; the people's views already mark a discounted
  result ("Discounted result ignored"), and the SPA reuses that vocabulary and the gray badge. Counting the key again
  clears the flag everywhere at once (no row is ever updated).
- **Why not folded into the attestations read:** a runner row differs in vocabulary (`ERROR`, `runId`, `checkId`,
  `receivedAt`, a discount), in volume (a runner reports on every cycle, a person rarely) and in trust (a `report` key
  is the least trusted credential: its text is shown as plain text only), so one envelope would make every attestation
  item carry members that are empty for it.
- **Cost:** two statements besides the resolution: the page's count and rows over
  `idx_conformance_results_record (record_id, source, checked_at DESC, id DESC)`, and the discounted reporters; the page
  is at most 100 scalar rows (`note` 500 characters and `evidence_url` 2000 at most each), so no ledger reservation.
- **Reference:** "The attestation write" (the shared resolution), "Discounted results", "Reporting results",
  `list-endpoints.md`, `authorization.md`, `security.md` ("Stored evidence URLs").
- **Enforcement:** `ConformanceResultHistoryTest` (three verdicts newest first with their run ids and messages,
  attestations excluded both ways, a discounted key's rows listed and flagged and counted again, paging, sort, the
  `404`/`400`/`401` ladder, closed records and a deleted twin), `ConformanceRoutesTest` (the disabled `404`),
  `NegativeIdTest`, `AnonymousAccessTest` (the spec sweep's `401`),
  `web/src/components/ConformanceResultsModal.test.tsx`.
- **Exception:** none.

## Due work

`GET /integration/conformance/v1/due?checkId=<id>&limit=<1..200>` (6.8, `conformance/ConformanceDue.kt`, operation `listConformanceDueWork`, scope `report`).

- **Applies when:** a runner asks what to check, or anything changes what makes a record due.
- **Requirement:** the answer is `{items: [{rule, entity: {id, blueprint, identifier, repository}, reason}]}` — an
  unpaged list bounded by `limit` (1..200, default 100; a value
  outside the range, a repeated parameter or a non-number is a `400`, never clamped), with no cursor (a runner polls
  again after reporting). `checkId` is required and follows
  the push grammar (`^[a-z0-9][a-z0-9._-]{0,63}$`); an unknown check id is a `200` with no items, never a `404`. **Which
  records:** the OPEN records of live entities of the
  ACTIVE, non-deleted rules whose enforcement IN FORCE for the entity (the rule's own, or its override's: "Overrides",
  stored on the record since V55) is AUTOMATED with a
  `check_id` equal to `checkId`, that are due by status (no decisive result of the record's check id in force, or the newest one has
  `checked_at + freshness_days` days before now — the status function's STALE test, the same instant arithmetic) or
  flagged by a re-check request. **A record whose entity has a waiver in force
  (`conformance_waivers.until` today or later, UTC; the status function's EXEMPT) is NOT due by status**: the SQL
  predicate leaves it out unless a person flagged it (then its `reason` is `RECHECK`), in the WHERE so an exempt record
  can
  never take a place of `limit` (6.8 has no cursor); the waiver is a LEFT JOIN on the unique index
  `uq_conformance_waivers_entity`, and `ConformanceWaiversTest` proves the predicate and the status function agree. A
  DISCOUNTED reporter's rows are skipped by both probes ("Discounted results"): a record whose only decisive result came
  from a discounted key is due again. A bound key (2.45.0) may name only its own check ids: any `checkId` outside its
  list is a `403` before the parameter validation ("Keys"); a MALFORMED value is outside the list too, and so is an
  EMPTY one (`/due?checkId=`): all are a `403` for a bound key, while a MISSING parameter stays a `400` (an unbound key
  gets the `400`s of the grammar). A record whose mode in force is MANUAL, a rule that is
  not ACTIVE, another check id (an override's own check id lists its entity under THAT id only), a closed record and a
  soft-deleted entity or blueprint are never listed. **`reason`** is the record's status (`UNKNOWN`, `ADOPTING`,
  `STALE`,
  derived through `conformanceStatus`, the one status function) when it is due by status, else `RECHECK` (a record with
  a fresh result due only because of the flag, a fresh
  FAIL inside the grace period included). **The order** is the record whose newest attempt of ANY verdict (an `ERROR`
  too) is OLDEST first, never-attempted first, the record
  id breaking a tie: a record whose check keeps erroring therefore rotates to the back instead of starving the rest.
  `entity.repository` is the index's NORMALISED address (as of
  the last reconciliation) or an explicit `null`; a document is never read. **Cost:** one read-only repeatable-read
  snapshot, the records found by ONE partial index
  (`idx_conformance_records_due ON (check_id) WHERE left_at IS NULL AND mode = 'AUTOMATED'`,
  V55; `r.check_id = ?` and the two literals in the SQL so a generic plan can prove the predicate), then two
  index-ordered top-1 probes per such record (V54's two partial
  indexes, `'RUNNER'`/`'PASS'`/`'FAIL'`/`'ERROR'` literals) and a top-N sort: results written by a `report` key never
  lengthen it (a DISCOUNTED key's newer rows are walked per record until an honest result arrives: "Discounted
  results"). **Order of answers:** `401`, the per-key `429`, `403` scope, `403` check id, `400`, the runner-slot `429`,
  the admission `429`, the service `408`, `200`. The read is never audited and takes no ledger reservation (small
  tuples, never content). Polling is the ONLY way Toadie triggers a check; it never calls a runner.
- **Reference:** "Status" (the freshness instant), "The repository index", `integration-api.md`, `list-endpoints.md` (not a paged list).
- **Enforcement:** `ConformanceDueTest` (each inclusion and exclusion, the reasons against the rule's own records read,
  the order and the rotation, `limit` and the parameter `400`s,
  the grace period and the one-millisecond freshness edge, both plans under a flood of one verdict AND over skewed,
  analysed record data, driven by `idx_conformance_records_due`),
  `ConformanceOverridesTest` (an override's check id), `ConformanceReportValidationTest` (the parameter grammar),
  `ConformanceIntegrationTest` (the scope sweep and `due.json` against the real server with a pinned clock),
  `ConformanceCheckBindingTest` (a bound key's `403` before the `400`s and before the runner slot),
  `ConformanceDiscountTest` (a discounted result leaves the record due) and the discount filter in both plans of
  `ConformanceDueSqlPlanTest`.
- **Exception:** none.

## Reporting results

`POST /integration/conformance/v1/results` (6.9, `conformance/ConformanceReport.kt` and `ConformanceReportWrite.kt`,
operation `reportConformanceResults`, scope `report`).

- **Applies when:** a runner reports check results, or anything reads or writes the runner rows of `conformance_results`.
- **Requirement:** a batch `{runId, results: [1..200 rows]}` that REPORTS AND SKIPS per row (the entity import's idiom);
  `200` answers every row in request order as
  `{index, status, entity, detail?}`. **Request-level `400`s are only:** a malformed body or content type, an unknown or
  missing top-level member, a `runId` outside 1-128
  printable ASCII characters without whitespace, and 0 or more than 200 rows; every fault inside a row is that row's
  `INVALID` (rows are decoded one at a time). **Row bounds**
  (`sanitizeResultRow`, pure; the first broken bound in the contract's member order wins): `rule` the key grammar,
  `checkId` the push grammar, `entity` EXACTLY one form
  (`{blueprint, identifier}` by the entity-write grammar, `{repository}` of 1-500 characters AS WRITTEN that normalises:
  not a `user:password@` shape, a readable host for a URL, printable ASCII without whitespace or control characters, no
  leading `-`; "The repository index", or, since 2.45.0, `{id}`: Toadie's id of the entity — the `entity.id` of "Due
  work" — as a JSON NUMBER literal matching `^[1-9][0-9]{0,9}$` and at most 2147483647, so a string, a fraction, an
  exponent, a leading zero or an object is `INVALID` with `ResultDetail.ENTITY_ID`; an explicit `null` member reads as
  absent, and any mixture of forms is the form sentence), `verdict`
  `PASS`/`FAIL`/`ERROR`, `checkedAt` required, from 30 days before to 5 minutes after the feature clock (inclusive),
  `evidenceUrl` optional (the attestation's evidence rule:
  an absolute ASCII `https` URL of at most 2000 characters without credentials; trimmed), `message` optional (at most
  500 characters, one line, no control or bidirectional
  character, blank = none — the single-line and bidirectional check is the shared `Bidi_Control` set (U+061C, U+200E,
  U+200F, U+202A-U+202E, U+2066-U+2069) plus U+2028/U+2029, which the attestation note uses too; stored in `note`, shown
  as plain text). **The body is structurally scanned first** (at most 8 levels and 10,000 JSON values,
  `integration-api.md`): a breach is a request-level `400` before any tree is built.

  **Row statuses, in the order they are judged** (the first that applies wins): `INVALID`, `UNKNOWN_RULE` (never
  pushed; an unbound key only), `RULE_NOT_ACTIVE`, `UNKNOWN_ENTITY`, `AMBIGUOUS_ENTITY`
  (a repository naming more than one live entity of ANY blueprint declaring the property, in scope or not),
  `NOT_IN_SCOPE` (no OPEN record of the rule), `MODE_MISMATCH` (the rule
  is MANUAL for the entity, or `checkId` is not the check id in force for it — the rule's current one, or its
  override's: "Overrides"), `DUPLICATE`, `ACCEPTED`. **DUPLICATE is per `(reporter, runId, record)`** (T-CR-5, V54's
  partial unique
  index): the same key already stored a result with this run id on the entity's CURRENT record of the rule, so a
  whole-batch retry is safe; another key may reuse a run id; after
  the entity re-enters scope the retry lands on the new record; of two rows of one batch naming one record the first
  that can be accepted is, the later is a DUPLICATE (a row
  refused for another reason never claims the record). **Rules outside a bound key's reach (T-CR-13, 2.90.0):** for a key
  bound to check ids, a valid row is first asked whether its rule uses the row's `checkId`: as the rule's own automated
  check id, as an override's, or as the check id of any record of the rule, open or closed. If not, the answer is always
  `MODE_MISMATCH`, `entity` null, "No rule with that key uses this check id.", whether or not the rule or the entity
  exists. Overrides count because an override whose entity has no record yet appears nowhere else; closed records count
  because a closing push carries `overrides: []`, and without them an override's runner would go from `RULE_NOT_ACTIVE`
  (kit exit `0`) to `MODE_MISMATCH` (exit `2`) when the rule is withdrawn. That change of answer remains only for an override
  whose entity never had a record under it (none at all, or only ones that closed before the override was added). A row within reach, and every row of an unbound key, is judged
  by the ladder above. The lookup (`ConformanceReportReach.kt`, `CHECK_IDS_IN_REACH_SQL`) is ONE constant-text statement per
  batch, skipped when every row names its rule's own check id; a never-pushed rule is asked for too (under id 0), so the
  number of statements does not tell whether a rule exists. It probes overrides and closed records only (V68), because
  `syncRecordEnforcement` keeps an open record's check id equal to one of the other two. Tests: `ConformanceReachTest`,
  `ConformanceReachSqlPlanTest`; for T-CR-14 `ConformanceScopeBidiTest`. `entity` is `{id, blueprint, identifier}` in STORED spelling
  whenever the row's reference resolves to exactly one live entity,
  whatever the status of a row that passed its own bounds, else an explicit `null` — **except a row outside a bound key's
  reach (above), and except a row naming its entity by
  `{id}`, which echoes it only when `ACCEPTED` or `DUPLICATE`** (2.45.0, CONTRACT.md 6.2): ids are sequential, so
  echoing a refused id row would let any `report` key page the entity directory; **an `INVALID` row ALWAYS has
  `entity: null`** (it is never resolved). **`detail`** (T-CR-4) is present on every row that is not `ACCEPTED` and
  absent on an `ACCEPTED` one
  (`@EncodeDefault(NEVER)`: the server's JSON encodes defaults): ONE fixed sentence naming the broken bound or the
  reason, never a submitted value. The sentences are the constants of
  `ResultDetail` (INVALID: one per member — the shape, `rule`, `checkId`, the entity form, `entity.blueprint`,
  `entity.identifier`, `entity.repository`, `entity.id`, `verdict`, `checkedAt`,
  `evidenceUrl`, `message`; the others: no rule pushed, the rule is not active, no active entity matches, more than one
  entity matches this repository address, the entity is
  not in the rule's scope, the rule is MANUAL for this entity, `checkId` differs from the check id in force for this
  entity, the key already stored this run id on the current
  record, an earlier row of this batch already reports it).

  **Writing:** the batch checks every row's own bounds BEFORE the lock (a batch of invalid rows never takes it), then
  runs ONE `lockingTransaction(LOCK_CONFORMANCE_RULES)` (never a second
  transaction inside it): the rules by key, the identity targets folded by the database's `lower(...)`
  (`foldIdentities`, ONE constant statement inside the same transaction — never Kotlin's `lowercase()`, which differs
  for a Greek final sigma or a dotted capital I), the entities by identity (ONE query
  over those folded `(blueprint, identifier)` pairs against the database's own `lower(...)` of the stored side, exactly
  what `findByIdentity` compares since 2.42.1 — never 200
  per-row lookups), by repository (the index joined to live entities) and, only when a row names one, by id
  (`entitiesById`: ONE `IN` list over the active entities of active blueprints, three scalar columns; an unknown id, a
  soft-deleted entity and the entity of a soft-deleted blueprint are all no match, so `UNKNOWN_ENTITY`, and the rest of
  the ladder is the other forms' unchanged), the open records of the (rule, entity) pairs, the stored results of this
  key's run id, ONE multi-row insert (`insertRows`)
  of the accepted rows (a plain insert, never `ON CONFLICT DO NOTHING`: under the lock a conflict cannot happen and must
  fail loudly rather than report `ACCEPTED` for a row that was
  not stored), and the re-check flag's read and clear — a CONSTANT number of statements whatever the batch size (six
  reads, one more when a row names an id and one more for a bound key's reach lookup, at most seven insert chunks — `insertRows`, the binary decomposition of at most
  200 rows — and two flag statements; never one per row; `ConformanceReportTest` pins the chunk bound). The repository
  read resolves at most TWO entities per address (a window function) and the identity and record reads are exact
  row-value `IN` lists (no cross product), every list chunked at 1000. A rule withdrawn, or a record closed, while the
  batch
  waited for the lock is seen: every row is judged against the state the batch found. An accepted row is a `RUNNER`
  result: `reporter_id` the key's service account,
  `reporter_name` the client's name (a snapshot), `check_id`, `run_id`, `checked_at` the runner's, `created_at` the
  server's clock, `note` the message, `evidence_url`. A `PASS` or `FAIL` clears the
  record's pending re-check request when its `checkedAt` is at or after it; an `ERROR` never does, and never judges a
  record (UNKNOWN, or behind an older decisive result, "Status").

  **Limits (the machine surface's, plus two):** ONE admitted runner request in flight per `report` key (a second is a
  `429`, `Retry-After: 5`, `integration.rate_limited` with `budget=runner_concurrency`; taken after the scope gate,
  before admission and the body, on `due` and `results` only), the integration admission permit, the 2 MiB body cap
  (`413`, streamed), the 5 s body deadline and the 30 s service deadline (`408`),
  the per-key request allowance, and **the per-key ROW budgets**, `conformance.resultRowsPerMinute` (200..24000, default 1200)
  and `conformance.resultRowsPerDay` (1000..1000000, default 20000, never below the minute value — a boot refusal naming
  both keys): the batch's row count (INVALID rows included) is spent from
  the key's one-minute AND 24-hour windows ALL OR NOTHING across the two (both are checked, the day first, and only then
  both taken) after the body is decoded and BEFORE any database work; a batch over the remainder of either is a
  whole-batch `429` with `Retry-After` (1..60 for the minute, up to 86400 for the day), spends none
  of either and is audited as `integration.rate_limited` with `budget=result_rows` (the minute) or
  `budget=result_rows_day` (a refusal counts into the telemetry refusals figure). `ClientBudget` serves both windows
  (one class, a window length); each window map is bounded (1024 keys, LRU) and
  **per process, like the minute's** (several instances multiply the day's allowance by their number: the `BACKLOG.md`
  scaling constraint). **Order of answers:** `401`, the per-key `429`, `403` scope, the runner-slot and admission `429`,
  the non-identity `Content-Encoding` `400`, the body `408`/`413`/`400`, `403` check id (a bound key naming a check id
  outside its list in ANY row, 2.45.0: "Keys"), the request-level `400`, the row-budget `429`, the service `408`, `200`.
  **A bound key's residual oracle (accepted; narrowed in 2.90.0):** a rule outside the key's reach answers one way
  (T-CR-13, above), but against a rule within it the key still tells `UNKNOWN_ENTITY` from `NOT_IN_SCOPE`, which a runner
  needs to spot a typo; the per-key request and row budgets bound how fast, and `security.md` records the decision. **A
  discounted key** is judged and stored like any other (`ACCEPTED`, the same statements) but never clears a re-check
  request ("Discounted results").
  **Audit:** one `conformance.results_reported` per batch that reaches the service, emitted in a `finally` (counts only
  — never a run id, a URL, a message or an entity), so a service deadline or disconnect that cancels the call around the
  commit still leaves the event, with `completed=false` and no counts; a body that misses its five-second deadline
  leaves `integration.request_timed_out` with the client id.
- **Reference:** `observability.md` (the two events), `security.md` ("Stored evidence URLs", "A `report` key's authority
  over statuses"), and "Keys" above (what a `report` key can read and write), `persistence.md` "V54 — conformance
  runner".
- **Enforcement:** `ConformanceReportValidationTest` (every bound, both entity forms, the URL matrix, no echo),
  `ConformanceReportTest` (each status by identity and by repository, the
  precedence, the retry key, in-batch duplicates, the stored row, the ERROR ranking, the flag, the audit, the
  request-level `400`s, `413`, `408`, the row budget), `ConformanceCheckBindingTest` (one unbound row refuses the batch,
  201 rows with one unbound are a `403` not a `400`, no row budget is spent, a row without a string `checkId` stays
  `INVALID`), `ConformanceReportConcurrencyTest`
  (the batch observed waiting; a record closed or a rule withdrawn meanwhile; an invalid batch never waits),
  `ClientBudgetTest`, `IntegrationLimitsTest` (unchanged), `ConformanceIntegrationTest`
  (`results-request.json`/`results-response.json` against the real server with a pinned clock), `ConformanceConfigTest`.
- **Exception:** none. The evidence link is shown to every signed-in user and to Hammurabi; a runner must not put a
  secret in it or in the message. **Accepted risk** (a `report` key may report for any AUTOMATED rule of its bound check
  ids, or any while unrestricted; its results outlive its revocation until a fresher result, the freshness window or a
  discount; a `checkedAt` up to 5 minutes ahead outranks honest results; a bound key's residual oracle; mitigation: one
  key per runner, a short bound list, prompt revocation or discounting): "Keys", `security.md`.

## Discounted results

- **Applies when:** an administrator discounts (or counts again) a `report` key's results
  (`PUT /api/v1/integration-clients/{id}/results-discount`, ADMIN, `integration_client.results_discounted` /
  `integration_client.results_counted`), or anything reads the runner heads or the due list.
- **Requirement:** the flag is `integration_clients.results_discounted_at` (V59; NULL = counted; a CHECK keeps it NULL
  off a `report` key) and is valid on a LIVE or a REVOKED key, so a leaked or retired key's stored rows can be switched
  off. **The flag is read UNDER the write lock:** a result batch reads the reporting key's `results_discounted_at`
  inside its `LOCK_CONFORMANCE_RULES` transaction (`isDiscountedReporter`, one constant statement, only when the batch
  holds a decisive result), never from the authentication that preceded the lock, and `setResultsDiscount` runs under
  the same lock, so a batch either committed before the discount or sees the flag. Setting the flag also re-stamps
  `recheck_requested_at = now` (`restampRechecksClearedBy`, one set-based `UPDATE`, same transaction) on every OPEN
  AUTOMATED record whose request is clear and whose newest decisive result runner result, ignoring the discount, is that
  key's: the discounted result no longer answers the request the key had cleared (a record whose newest result is
  another key's is untouched; a record that never had a request cannot be told apart, and is simply due again, which it
  is). The stamp is the discount's own instant (the same value as `results_discounted_at`), so **counting the key again
  withdraws exactly those requests** (`withdrawRechecksStampedBy`, same lock and transaction): a record whose request
  still carries that instant and whose newest decisive result is still the key's gets its request cleared again, while a
  person's request made during the discount (a later instant) and a record another key has answered since are kept. **Result
  rows are never updated or deleted:** the flag is applied at READ time, so counting a key again restores every row at
  once.
  A discounted key is still judged and stored exactly like any other (`ACCEPTED`, the same statements and the same row
  budgets): only (a) every record head (`newestRunnerHeadSql`, the people's views, `$violations`, the MCP tools, the
  machine records) and the due work list (`dueSql`) skip its rows — both probes carry
  `y.reporter_id NOT IN (DISCOUNTED_REPORTERS_SQL)`, one constant uncorrelated subquery over the service accounts of the
  discounted keys, planned as a hashed set so the probe stays an index scan under its `LIMIT` — and (b) a decisive
  result of it never clears a record's re-check request. A record whose only decisive result came from a discounted key
  reads as if it had none (UNKNOWN or ADOPTING) and is due again; a discounted ERROR row is skipped without any flag.
  **The marker:** the people's views only (`GET /api/v1/conformance/rules/{key}/records`, whose rows are
  `ConformanceRuleRecordRow`, and an entity's `GET …/conformance`) read the heads with `withDiscountMarker`: a third
  probe takes the newest decisive result ignoring the discount and `discounted: true` says that newest result came from
  a discounted key and is ignored (the head, if any, is an older honest result). The Rules section and the rule's
  records page show a gray "Discounted result ignored" badge; the Integration page shows "Results discounted" on the
  key. The machine surface (`ConformanceRecordRow`, the 6.7 contract and every fixture), the summary, `$violations` and
  the MCP tools never learn of a discount; the machine shape has nothing new.
  **Cost (accepted):** the filter rides the existing index scan, so the only added work is walking a discounted key's
  NEWER rows per record until an honest result arrives (nothing, for a key nobody discounted), bounded by that key's
  per-key row budgets; the plan tests pin `Limit` over `idx_conformance_results_runner_decisive`/`_error` with the
  filter on the reporter.
- **Reference:** `security.md` ("Keys"), `observability.md`, `persistence.md` (V59), `authorization.md`, "Status", "Due work".
- **Enforcement:** `ConformanceLatestHeadTest` (the plain and the marker heads, clearing the flag restores every row),
  `ConformanceLatestHeadSqlPlanTest` and `ConformanceDueSqlPlanTest` (both plans keep the index probes with the filter),
  `ConformanceDiscountTest` (the whole loop over the real routes: stored and `ACCEPTED`, status unchanged, due again,
  the re-check kept, counted again; the re-stamp of a cleared re-check and the untouched record of another key; revoke
  then discount; the summary and `$violations` on the plain head), `IntegrationMcpConformanceTest` (`rules_for_entity`
  has no `discounted` member), `IntegrationClientBindingTest` (the PUT's order of answers and audit),
  `MigrationChecksumTest`.
- **Exception:** none.

## Overrides

A rule may name up to 200 entities by identity (`overrides`, "Rule bounds") whose enforcement differs from the rule's:
another mode, or the same mode with its own check id, freshness
window or cadence. They have been validated and stored in the rule document since 2.39.0; since 2.42.0 (V55) they are HONOURED.

- **Applies when:** anything reads or decides the mode, check id, freshness window or cadence of a record — the status,
  the summary and records reads, an entity's Rules rows, the due-work
  read, a result report, the attestation write, the re-check request — or writes a record or a rule.
- **Requirement:** the enforcement IN FORCE for a record is stored ON the open record (`mode`, `check_id`,
  `freshness_days`, `cadence_days`, `overridden`) and every consumer reads it from
  there, never from the rule: the status function is built per record (`RuleFacts`), the two head statements probe
  `y.check_id = r.check_id` and the open-records reads filter `r.mode`,
  `resolveRecord` answers the record's mode (so the `409`s of attest and re-check follow it), the result batch judges
  `MODE_MISMATCH` against the record's mode and check id
  (`ResultDetail.CHECK_ID_DIFFERS`: "checkId differs from the check id in force for this entity."), and `/due` is driven
  by `idx_conformance_records_due`. **What an override replaces:**
  the rule's mode AND its mode's own block (a MANUAL override brings its `cadenceDays`, an AUTOMATED one its `checkId`
  and `freshnessDays`); an override with the rule's own mode is honoured for
  its parameters; `complyBy` and the rule's status are never replaced. The overrides are mirrored as rows
  (`conformance_overrides`, the identity FOLDED by PostgreSQL `lower()` and compared with
  `lower(...)` of the entity's, `findByIdentity`'s comparison — both sides folded by the database since 2.42.1; the
  result report and the MCP `rules_for_entity` lookup folded the request side with Kotlin's `lowercase()` before then,
  so a capital final sigma never matched) and replaced wholesale by every applied push; `document` stays the source of
  truth, and an override naming no
  entity is kept (it applies when an entity of that identity enters). **Two writers keep the record columns right, both
  through `syncRecordEnforcement(ruleId)` (ONE
  statement, `conformance/ConformanceEnforcement.kt`, only rows that differ are written):** an applied ACTIVE push of an
  existing rule, in its locked transaction (records already open change AT
  the push), and the reconciler's write for the rule, which inserts a joiner with the rule's own enforcement and syncs,
  in EVERY outcome (a membership write, and a scope that is `SCOPE_INVALID`,
  `SCOPE_TOO_LARGE` or `SCOPE_EVALUATION_FAILED` too, since those keep their open records), when the rule has at least
  one override row (an entity that enters the scope,
  or is renamed onto an override's identity, takes it at the NEXT reconciliation, the same staleness membership has). A
  record whose mode changes loses its pending re-check request (a rename that flips the mode too). A closed
  record keeps what it had. `mode` on a record row and on an entity row is the record's; the entity row (Toadie's own
  member) also carries `overridden`. Overrides stored before 2.42.0 take
  effect at the upgrade (V55's backfill), without a re-push.
- **Identity keys are folded by PostgreSQL `lower()`, never by Kotlin.** A stored identity key (an override's, a waiver's) is computed by `lower(?)` in the
  SQL that folds it (`foldIdentities`) and compared with `lower(...)` of the entity's own, so what is stored and what is compared are the same function
  (Kotlin's `lowercase()` differs for non-ASCII: a Greek final sigma, a dotted capital I). **One statement of ONE text,
  whatever the size:** the identities travel as a single JSON text
  parameter (`FOLD_IDENTITIES_SQL`, `jsonb_array_elements(...) WITH ORDINALITY`), because r2dbc-postgresql caches every
  distinct SQL text as a named prepared statement for the life of the pooled
  connection (the cache is bounded by `postgres.preparedStatementCacheQueries`, `.claude/docs/persistence.md` "Prepared
  statements") and a `VALUES` list of N rows would let a caller mint one cached statement per N;
  `ConformanceWaiversTest` pins that sizes 1, 7 and 1000
  share one text. Two spellings Kotlin keeps apart but `lower()` folds together are ONE key, and for BOTH overrides and
  waivers ("no entity twice") a `400` duplicate, judged by that folding
  (`requireDistinctEntities`, before the lock; the overrides' insert keeps `ON CONFLICT DO NOTHING` only as a guard). A
  push is never a `409` the contract does not have. V55's backfill folds with `lower` too.
- **Accepted risk: waivers and overrides bind by identity (2.42.0).** A waiver or an override names an entity by
  `blueprint` + `identifier`, so any signed-in user who creates an entity, or renames
  one, onto an identity a waiver or override already names inherits it (the contract's identity model: a waiver "applies
  if the entity enters scope", 6.5), and any signed-in user can already attest
  on MANUAL records. Nothing in the code prevents it: the takeover is VISIBLE, as an audited entity create or rename in
  the entity's history (`entity_events`, `entity.*` audit events) and as an
  `EXEMPT` (or re-moded) row Hammurabi's panel reads back, and the waiver itself is Hammurabi's, approved and expiring there.
  **The repository property is the same angle for runner results.** Any signed-in user can set a victim's repository
  address on ANOTHER entity (the `conformance.repositoryProperty` value, indexed
  at the next cycle): a runner reporting BY REPOSITORY then gets `AMBIGUOUS_ENTITY` for that address (a jam), or, by
  swapping addresses between two entities, has its result land on the wrong entity.
  Since 2.45.0 differently spelled addresses fold to one (`https://host/path`), so a jam needs no exact copy of the
  victim's spelling; since 2.68.0 the Port Errors report lists every address two or more entities hold
  (`REPOSITORY_SHARED`, "The repository index"). Both are visible (the entity's history and the audit events) and
  neither is prevented; the mitigation is for runners to report by the entity's id (`entity.id` is returned by `/due`;
  the `{id}` entity form, 2.45.0, `report.sh --entity-id`, the action's `entity-id` input), which no address swap can
  redirect, or by identity.
- **Reference:** `persistence.md` "V55 — conformance waivers and overrides (2.42.0)" (the tables, the backfill, the
  exceptions list), "Status", "Due work", "Reporting results", "Re-check".
- **Enforcement:** `ConformanceOverridesTest` (every consumer against the same records, a push at once, a re-check
  dropped only where the mode changed, a joiner and a rename at the next cycle,
  an override naming no entity kept, the lower-cased rows), `ConformanceEnforcementBackfillTest` (both V55 statements
  verbatim over wrong sentinels, the named CHECKs), `ConformanceLatestHeadSqlPlanTest`
  and `ConformanceDueSqlPlanTest` (the plan pins), `MigrationChecksumTest`.
- **Exception:** none.

## Waivers

`PUT /integration/conformance/v1/rules/{key}/waivers` (6.5, `conformance/ConformanceWaivers.kt`, operation
`replaceConformanceRuleWaivers`, scope `rules`). Hammurabi sends every approved, unexpired waiver of an ADR as one
whole set; Toadie mirrors the latest set per rule (`conformance_waivers`, V55) and the status function turns a record
whose entity is named by a waiver in force into `EXEMPT`.

- **Applies when:** Hammurabi pushes a waiver set, or anything derives a record's status, lists due work or reads an entity's rules.
- **Requirement:** the body is
  `{revision, waivers: [{waiverId, entity: {blueprint, identifier}, until, reason, approvedBy, url}]}` and the answer
  `200 {key, revision, applied}` (`waivers-response.json`), `revision` being the waiver-set revision
  Toadie HOLDS after the call. **Order of answers:** `401`, the per-key `429`, `403`, the admission `429`, the
  non-identity `Content-Encoding` `400`, the body `408`/`413`/`400`, the service `408`, `404`, `200` — a malformed body
  is a `400` BEFORE the rule is looked up, and `404` means only that no
  rule was ever pushed under the key (a rule pushed as deleted keeps its row, so Hammurabi's closing `[]` is a `200`). **Bounds**
  (`sanitizeWaiverSet`, run by the route and the service): the path key's grammar; `revision` >= 0; at most 1000
  waivers; `waiverId` 1..2^31-1 (it need not be unique in a set); `entity` by the 6.2 grammar (no `repository`); `until`
  a real calendar date (a past one is accepted and is inert); `reason` 1..2000 and `approvedBy` 1..50 UTF-16 units after
  the trim,
  one line, no control and no bidirectional character; `url` an absolute http(s) address with a host, no userinfo and at
  most 2000 characters (stored and rendered, NEVER fetched; the rule `url`'s check, `requireWebUrl`); unknown members
  are
  the decoder's `400`. Strings are TRIMMED, not refused, when they arrive untrimmed. The body is at most 4 MiB (`413`; a
  set at the field maximums does not fit: the per-push limit is 1000 waivers within 4 MiB), scanned structurally at 8
  levels and 12,000
  values over the raw bytes before any String or tree is built (`receiveJsonBody` scans first, the MCP pre-read's
  order), under the five-second body deadline and the 30-second service deadline (all the other conformance routes'
  machinery). **One waiver per entity** is judged by the DATABASE's `lower(...)` (`foldIdentities`, "Overrides"):
  two waivers whose folded identity keys are equal (`Foo`/`foo`, but also two spellings Kotlin's `lowercase()` keeps
  apart) are a `400`, never the unique index's `409`; the check runs before the `404` and before the revision rule, in
  the one short read
  transaction that also reads the head. **Last-writer-wins on `waivers_revision`** (a column on the rule row,
  independent of the rule's own revision; NULL = no set was ever pushed, so a first push of any revision, 0 included,
  applies): a revision at or
  below the stored one answers `applied: false` with the STORED revision from that pre-lock head read and NEVER takes
  the lock (the full resync sends every set every six hours); otherwise ONE `LOCK_CONFORMANCE_RULES` transaction
  re-reads the head,
  checks the cap, deletes the rule's rows, inserts the new set (`insertRows`, the loud variant) and stamps
  `waivers_revision`, `waivers_updated_at` and `waivers_bytes`. **The cap** (D3, CR-B extended to 6.5): at most 64 MiB
  of stored waiver text across every rule,
  measured by `waiverBytes` (the UTF-8 octet length of the six pushed text members `blueprint`, `identifier`, `until`,
  `reason`, `approvedBy`, `url`; the numeric `waiverId` and the two derived keys are not counted), checked under the
  lock as
  `SUM(waivers_bytes)` of the OTHER rules' rows plus this set's; a miss is `ConformanceRegistryFullException`, the `400`
  with the problem `type` `urn:toadie:conformance-registry-full` and a `detail` naming the cap. A set pushed for a rule
  that is not ACTIVE is stored and
  has no effect; the push writes no record and wakes no reconciler (the status is read through the waiver, "Status"). **A
  waiver for an entity not in scope is kept** and applies the moment the entity enters before `until`. Every push that
  reaches the service, applied
  or stale, is audited as `conformance.waivers_replaced` (`key`, the pushed `revision`, `count`, `applied`, `clientId`,
  `byUserId`; never a reason, an approver, a URL or an entity); a `400` or `404` emits nothing.
- **What a row carries:** `waiver` on a 6.7 row and on an entity's row is `{waiverId, until, reason, approvedBy, url}`
  (the pushed members without `entity`), non-null exactly when `status` is `EXEMPT`, which has `dueOn` and `freshUntil`
  null while `mode` and `latest`
  stay the underlying ones (T-CR-6, `records-page-exempt.json`). The status read joins the waiver by identity in the
  database (`lower(...)` against the stored keys), selects its row id and `until` for every record and loads `reason`,
  `approvedBy` and `url` for the
  page's EXEMPT rows only. Attestations, re-check requests and runner results are still ACCEPTED on an exempt record (no
  new refusal), so the record has an underlying status when the waiver ends.
- **Reference:** "Status" (the EXEMPT branch), "Due work", "Overrides" (the identity folding), `persistence.md` "V55 —
  conformance waivers and overrides (2.42.0)", `observability.md` (the audit line), `security.md` "Stored evidence
  URLs".
- **Enforcement:** `ConformanceWaiverValidationTest` (every bound, both edges of each length, the date matrix),
  `ConformanceWaiversTest` (the order of answers, the revision rule, the folded duplicate `400`, the cap, the audit
  event, EXEMPT through the `until` day and
  not the day after, the twins, the due work), `ConformanceWaiverConcurrencyTest` (the lock, observed waiting, and a
  stale push that never waits), `ConformanceStatusTest` (the branch), `ConformanceIntegrationTest` (`waivers.json`
  answers `waivers-response.json`; the
  records row equals `records-page-exempt.json`), `ConformanceContractFixturesTest`, `AuditCatalogTest`.
- **Exception:** none.

## Re-check

`POST /api/v1/entities/{id}/conformance/{key}/recheck` (6.10, `conformance/ConformanceRecheck.kt`, operation
`requestEntityConformanceRecheck`, tag `conformance`).

- **Applies when:** a person asks for an automated record to be checked again.
- **Requirement:** ANY authenticated user (the shared-workspace rule, as for attestations), no body; the route sits in
  the attestation bucket's `rateLimit` block, so it SHARES the per-user
  `conformance.attestationsPerMinute` bucket and the attestation's order of answers up to the body: `400` for a
  malformed `{id}` (even signed out), `401`, `429`, `404 Conformance is not
  enabled`, `400` for the path key, `404` (entity, then rule), `409` for a rule that is not `ACTIVE`, an entity not in
  scope, then an entity whose mode in force is MANUAL (the rule's, or its override's; the answer names that it is
  not automated), then `200 {recheckRequestedAt}`. One `lockingTransaction(LOCK_CONFORMANCE_RULES)` resolves the record (`resolveRecord`) and sets
  `conformance_records.recheck_requested_at` to the feature clock. **Idempotent:** while a request is pending a repeat
  writes nothing, audits nothing and answers the ORIGINAL instant. The
  flag is read by `GET …/due` (reason `RECHECK`, or the record's status when it is due anyway), shown as
  `recheckRequestedAt` on the entity's Rules row, and cleared when a `PASS` or `FAIL`
  checked at or after it is accepted ("Reporting results"); an `ERROR` never clears it. It stores no result and Toadie
  never calls a runner. A push that CHANGES the mode in force of a record (the rule's mode AUTOMATED to MANUAL and back,
  or an override's arrival or removal) drops that record's pending request in the push's own transaction
  (`syncRecordEnforcement`, per record: a record whose mode did not change keeps its request); the reconciler's sync
  drops it too when a rename flips a record's mode, so an old request never revives. Audited as
  `conformance.recheck_requested`
  (`byUserId`, `key`, `entityId`) only when the request set the flag.
- **Reference:** "The attestation write" (the bucket and the ladder), `observability.md`, `authorization.md`.
- **Enforcement:** `ConformanceRecheckTest` (the ladder in order with nothing flagged, idempotence and the audit only on
  change, the instant on `due` and the entity read, the shared bucket, the
  disabled `404`), `NegativeIdTest`, `AnonymousAccessTest`, `ConformanceReportTest` (the clearing rule).
- **Exception:** none.

## Runner kit

`tools/conformance-report/` is the CI side of "Reporting results": `report.sh` (POSIX `sh` plus `curl`, no other
dependency), a composite GitHub Action `action.yml` that wraps it, and a README (the user-facing how-to, including the
two-job Actions shape and "Keeping the key safe"). It is not built by Gradle or npm.

- **Applies when:** editing anything under `tools/conformance-report/`, or changing the results or due contract it speaks.
- **Requirement:** the key is read from `TOADIE_CONFORMANCE_KEY` only and reaches `curl` on stdin as a config line
  (never an argument, never curl's environment, never printed or traced); the URL is `https`, plus `http` for
  `localhost` and `127.0.0.1` only, with no proxy for those hosts; redirects are never followed and the response is
  size-capped; inputs are printable ASCII and every option may be given once. Exit codes: `0` stored or not applicable
  (`ACCEPTED`, `DUPLICATE`, `NOT_IN_SCOPE`, `RULE_NOT_ACTIVE`), `2` the row was refused (`INVALID`, `UNKNOWN_RULE`,
  `UNKNOWN_ENTITY`, `AMBIGUOUS_ENTITY`, `MODE_MISMATCH`), `3` misconfiguration (bad arguments, URL or key, HTTP
  `400`/`401`/`403`/`404`/`413`), `4` transport or server trouble (curl failure, `408`, `429` with `Retry-After`, `5xx`,
  an unreadable answer, an unknown status). The action passes every input through the environment, quoted, to
  `sh report.sh`. The entity is named by exactly one of `--entity-id` (2.45.0: digits, no leading zero, at most
  2147483647, sent as the JSON number `{"id":N}`; the action's `entity-id` input, which, like `blueprint` and
  `identifier`, replaces the action's repository default), `--repository`, or `--blueprint` with `--identifier`; two
  forms are exit `3`.
- **Reference:** `tools/conformance-report/README.md`; the key rule in `security.md` ("Report-key handling in the runner kit").
- **Enforcement:** the "conformance runner kit" suite in `web/src/test/infrastructure.test.js`: static pins (first
  commands `set +x` and `set -eu`, a whole-line allow-list for every line naming the key, no `-L`/`--location`, quoted
  `"$@"` and `$INPUT_*` in the action, no `eval`) and BEHAVIOURAL tests that run the real script under `sh` (and `dash`
  when present) against a loopback fake Toadie (every answer's exit code, one bearer header, the JSON body with
  quote/backslash escaping), a `curl` stub on `PATH` (the key only on stdin, absent from argv and environment) and a
  refusal matrix where `curl` must never run, plus the action's `run:` block with hostile input and with an entity id
  replacing the repository default. The end-to-end journey is `e2e/tests/conformance-runner.spec.ts`.
- **Exception:** none.

## The SPA

`.claude/docs/web/conformance.md` is the SPA's canonical home (the Attest dialog, the Review cell and column and the invalidation rules are
described there, not here). In short: the SPA learns the
flag from `GET /api/v1/conformance/status` (`hooks/useConformanceEnabled.ts`, hidden while loading and after an error) and shows, only while
enabled, the Port-world **Conformance** nav leaf, the rules list `/ontology/conformance`, the rule drill-down `/ontology/conformance/:key`
(summary plus the paged, status- and team-filterable records, each with a **Review** column; since 2.45.0 an admin also
gets a **Reset revision** button there, "Revision reset"), a **Rules** section in the entity editor and, since 2.44.0,
on the read-only entity page (`/entities/<blueprint>/<identifier>`; above History, key
`["entities","conformance",id]`) whose MANUAL rows carry an **Attest** button opening the Attest dialog (verdict, note, optional https evidence link, the
earlier reviews of the entity across its records, those of a closed membership or a deleted entity labelled (2.46.0); a
refusal shows inline) and whose AUTOMATED rows show the runner's newest result (verdict chip, the freshness line, its
message) with a
**Request re-check** button (or "Re-check requested {time}" while one is pending; the `404`/`409`/`429` refusals show
inline) and, since 2.46.0, a **Result history** button opening a read-only dialog of every runner result ("The result
history"), `rules` rows on the Port Errors report and
**Rules** and **Report** options on the Integration clients create form. Values from Hammurabi, a runner or typed by people (`name`, `url`, keys, team names,
notes, reporters, a runner's `message`) are plain text, never Markdown or `<Trans>`; the ONE exception is a MANUAL
rule's `instructions` (Markdown by the contract), which
the Attest dialog renders through `components/RuleInstructions.tsx` only — the hardened renderer described in
`.claude/docs/web/conformance.md` "Attest dialog" and `security.md`'s XSS posture (2.43.0: no third-party plugin,
literal HTML, bounded depth and label, isolated host hints, plain-text fallback);
a `url` and an evidence link are only ever an anchor's `href`, only when http(s) / https (the evidence anchor shows its host, never the address).

- **Applies when:** a route of the SPA changes, is renamed or is removed — in particular `/entities/:id/edit` (the
  entity editor, whose **Rules** section is what Hammurabi's
  entity links open) and `/ontology/conformance/:key` (the rule's drill-down page).
- **Requirement:** these two addresses are a contract with Hammurabi, which links to them: renaming either route is a
  contract change (contract 6.12, H-CR-2) and needs its
  own decision and a migration (an alias or a redirect), never a quiet edit. Rename the route and its link builder
  (`utils/conformanceLinks.ts`, `utils/entityLinks.ts` `editEntityPath`) together
  only through that decision.
- **Reference:** `web/src/App.tsx` (the two `<Route>`s), `.claude/docs/web/conformance.md` "Conformance".
- **Enforcement:** the two literal-URL tests of `web/src/App.test.tsx` ("ADR conformance"): each renders `<App />` at
  the literal address (never through a link builder, so a
  route and its builder renamed together still fail), asserts the page's own heading and the page's own read
  (`GET /api/v1/entities/311`, `GET /api/v1/conformance/rules/ADR-0042`)
  and that the not-found page is absent.
- **Exception:** none.

## Not applicable (2.52.0, contract change request A-CR-1)

A runner may report the verdict `NOT_APPLICABLE` ("the check does not apply to this asset": a web-coverage check on a
repository with no web module; say why in `message`), and the record derives the seventh current status
`NOT_APPLICABLE`. Contract 5.4 and 6.6-6.11 are the source; this section is what Toadie does.

- **A decisive result** is a runner result whose verdict is PASS, FAIL or NOT_APPLICABLE (`DECISIVE_VERDICTS` in
  `ConformanceStatus.kt`, one constant every SQL literal list derives from through `decisiveVerdictSqlList()`); `ERROR`
  is the only non-decisive verdict. "Newest PASS/FAIL" in the older sections of this page now reads "newest decisive
  result": the record head, `freshUntil`, due work, the re-check clear and the discount ("Discounted results") all use
  it.
- **Status:** a fresh NOT_APPLICABLE head is `NOT_APPLICABLE`, grace period included (never ADOPTING); once
  `checkedAt + freshnessDays < now` (the same instant rule as PASS/FAIL) it is `STALE`. It is not a waiver: nobody
  approved it, it has no end date and no note, and a waiver still wins (EXEMPT before everything). A later `ERROR` never
  hides an older NOT_APPLICABLE (the head is the newest decisive result), and `freshUntil` is that result's `checkedAt`
  plus the window.
- **Order and counts:** `ConformanceStatus` is declared NON_COMPLIANT, STALE, UNKNOWN, ADOPTING, EXEMPT, NOT_APPLICABLE,
  COMPLIANT, CLOSED (the records sort); `byStatus` always carries all seven keys in the fixture's order
  (`SUMMARY_STATUS_ORDER`); the `status` filter accepts `NOT_APPLICABLE`.
- **Due work:** a fresh NOT_APPLICABLE record is not due; a stale one is due as `STALE` (the SQL predicate is the
  decisive head's staleness, unchanged apart from the literal list).
- **Reporting:** `verdict` accepts `NOT_APPLICABLE` (the INVALID detail names all four verdicts); a decisive
  NOT_APPLICABLE checked at or after a re-check request clears it, an ERROR never does.
- **Attestations stay PASS/FAIL:** `ATTESTABLE_VERDICTS` and `ATTESTATION_VERDICTS` are unchanged, so an attestation
  with `NOT_APPLICABLE` is a `400` and `reviewed()` treats it as a programming error like `ERROR`.
- **Queries:** `$violations` stays NON_COMPLIANT and STALE (`ConformanceQueryFacts.VIOLATING_STATUSES`): a fresh
  NOT_APPLICABLE is in `$rules` and never in `$violations`.
- **Storage:** V62 ("Tables"). **Runner kit:** `report.sh --verdict not-applicable` (any case, hyphen or underscore). **SPA:**
  the seventh status chip (`dark`), the summary tile, the status filter and the verdict chip "Not applicable"
  (`.claude/docs/web/conformance.md` "Conformance").
- **Enforcement:** `ConformanceStatusTest` (every branch), `ConformanceNotApplicableTest` (the contract fixtures
  `records-page-not-applicable.json` and `results-request-not-applicable.json` through the real endpoints, ordering,
  filter, summary, due work, `$rules`/`$violations`, re-check), `ConformanceLatestHeadTest` and the plan tests (the head
  through the V62 index).

## Status

`conformanceStatus(record, rule, latest, now)` (`ConformanceStatus.kt`) is the one pure function of section 5.4 and answers a
`ConformanceStanding(status, dueOn, freshUntil)`. `now` is the instant of **the one feature clock**: `Application.conformanceClock()` (`Conformance.kt`)
resolves `ConformanceOverrides.clock` on every call, so the service the reads use (`Database.kt`) and the reconciler (`entered_at`) share a
clock a test can move; every conformance DATE (`today`, `dueOn`, `complyBy`) is a UTC calendar date (`utcDate(now)`),
while `freshUntil` is an instant. Branches, in order:

- **CLOSED** — the record left scope, or its rule is not ACTIVE (history, never in a current view). `dueOn` null.
- **AUTOMATED** — judged by the runner's newest DECISIVE result (PASS, FAIL or NOT_APPLICABLE, "Not applicable") of the
  record's check id in force and its freshness window (the rule's `freshnessDays`, or its override's), ignoring the rows
  of a DISCOUNTED reporter ("Discounted results"); it never reads an attestation, `dueOn`
  null. With no result at all: `ADOPTING` while `today <= complyBy` (the day itself included), else `UNKNOWN`. With ONLY
  `ERROR` results (the check never produced a
  verdict): `UNKNOWN`, the grace period included, and `freshUntil` null. Otherwise
  `freshUntil = checkedAt + freshnessDays x 86 400 000` is an INSTANT (not a UTC
  date like `dueOn`) and the row is `STALE` when `freshUntil < now` (exactly at it is still fresh, one millisecond later
  is not), a stale FAIL inside the grace period
  included; fresh, a PASS is `COMPLIANT`, a FAIL `ADOPTING` inside the grace period and `NON_COMPLIANT` outside it, and
  a NOT_APPLICABLE is `NOT_APPLICABLE` grace period included. A rule without a freshness window is a
  programming error (`IllegalStateException`; V54's CHECK keeps the column filled).
- **MANUAL** — judged by its newest attestation and a review clock in UTC days: `dueOn` is `max(complyBy, enteredAt + cadenceDays)` until the
  first review (`enteredAt + cadenceDays` without a `complyBy`) and `checkedAt + cadenceDays` after it. `today > dueOn` is `STALE` (the due day
  is on time; STALE starts at 00:00 UTC the next day, a late PASS inside the grace period included); otherwise no review is `ADOPTING` inside the
  grace period and `UNKNOWN` outside it, a PASS is `COMPLIANT`, a FAIL `ADOPTING` inside the grace period and `NON_COMPLIANT` outside it.
  A MANUAL rule without a cadence is a programming error (`IllegalStateException`; V53's CHECK keeps the column filled), and so is an `ERROR` attestation: the
  verdict `when` is exhaustive on purpose (adding a verdict is a compile error where it matters, never a silent FAIL).

- **EXEMPT** (2.42.0) — the record's entity has a waiver whose `until` is today or later (`RecordFacts.exemptUntil`,
  "Waivers"): the standing is `EXEMPT` with `dueOn` and `freshUntil` null, whatever the results say and
  inside the grace period too; it sits right after CLOSED (a closed record or a rule that is not ACTIVE is never
  exempt). The `until` day itself is still exempt (UTC, the feature clock) and the row flips at 00:00 UTC the next day
  with no push. An ended
  waiver is inert.

Overrides need no branch of their own: the status function is handed the enforcement in force PER RECORD ("Overrides"),
so a MANUAL override under an AUTOMATED rule runs the MANUAL branch with the override's cadence. `ConformanceStatusTest`
pins every branch (the AUTOMATED ones table-driven, at the instant boundary and at both freshness bounds) and the
UTC-midnight
edges; `ConformanceManualStatusTest` runs the whole loop (UNKNOWN, attest, COMPLIANT/NON_COMPLIANT, the due day, STALE, re-attest) over real rows
with a moved clock and compares the `/api/v1` twins with the integration answers, and `ConformanceAutomatedStatusTest` does the same for the runner's results
(fresh, exactly at `freshUntil`, one millisecond after, renewed, an amended check id, MANUAL to AUTOMATED to MANUAL, the
contract fixture's key sets). Re-entry into a scope opens a NEW record when the earlier one holds a result (since 2.42.1
an evidence-free earlier record is REOPENED instead, "Reconciliation"), so its review clock
restarts either way and an earlier record's attestations stay with it; `dueOn` is derived from the CURRENT cadence, so
an amendment moves every due date. A rule that goes MANUAL, then AUTOMATED, then MANUAL again revives its open records'
earlier attestations: they set the verdict and `dueOn` again (an attestation is kept and ignored, never deleted by the rule being AUTOMATED;
the newest-N trim keeps the newest of each kind, "Results are trimmed").

## Query metas (2.42.0)

The entity query language reads conformance through two query-only metas, `n.$rules` and `n.$violations`. The rules live in ONE place,
`entity-query-language.md` "Conformance metas (2.42.0)": what they mean, where the facts come from, the cap and the ledger charge, and the
refusal of a scope that reads them.

- **Applies when:** a query reads either meta, or a rule's scope query is validated.
- **Requirement:** see `entity-query-language.md` "Conformance metas (2.42.0)".
- **Reference:** `entity-query-language.md`, `security.md` "Whole-workspace content reads are admitted through the one read ledger".
- **Enforcement:** `ConformanceQueryFactsTest` (equal to the records pages), `ConformanceQueryFactsSqlPlanTest` (the one
  facts statement's plan under the default planner), `ConformanceScopeMetasTest` (the three refusal
  layers and the source pin), `QueryConformanceTest`.
- **Exception:** none.

## Undetermined entities

The preview counts them, and so does the summary (the reconciler stores the count of its last cycle in
`undetermined_count`): entities of the blueprints the scope query's FIRST `MATCH` labels
that are not in scope and leave at least one read property unset. The subject is the first node of the first pattern of the first
`MATCH` (it needs a variable and a label, taken from its first labelled mention); the reads are every property id the subject is
tested on in a plain `MATCH`'s `WHERE` (including the inner `WHERE` of `EXISTS { … }`) plus the keys of inline maps on its node
mentions — `$` metas, other variables and `OPTIONAL MATCH` conditions are not reads (`entityquery/QueryReads.kt`, `QueryReadsTest`).
A row counts when at least one read key its blueprint declares is absent or JSON `null`; `[]` is a value, so a determinate "no
frameworks". They are a count only, never a list, and get no record.

## The repository index

- **Applies when:** a result is reported by repository address instead of `(blueprint, identifier)` (`POST …/results`), or anything reads or writes
  `conformance_repositories`.
- **Requirement:** `conformance_repositories` (V54) maps every ACTIVE entity whose blueprint declares the configured string property
  (`conformance.repositoryProperty`, default `repository`) to its NORMALISED address, so a report by repository is an indexed lookup and the due-work read never
  touches an entity document. The reconciler keeps it: every admitted cycle that has an ACTIVE rule reads the property for the whole workspace through
  `EntityService.stringPropertyValues` (`entities/EntityPropertyProjection.kt`), then, in ONE `lockingTransaction(LOCK_CONFORMANCE_RULES)` (never a second
  transaction inside the write), deletes the rows whose entity is gone or whose address changed and inserts the new and changed ones (`refreshRepositoryIndex`,
  `ConformanceRepository.kt`). The index is therefore as fresh as the last reconciliation, exactly like scope
  membership. The projection reads only JSON STRING values
  (`jsonb_typeof = 'string'`: a stale entity's number, object or array is not indexed) and never casts a document that
  holds a `\u0000` or a surrogate escape, which
  `jsonb` refuses (22P05): entity property values are not control-character sanitised, so ONE such entity, which any
  user can create, would otherwise fail every refresh;
  it is simply not indexed (the guard sits in the `CASE` of the SELECT list, evaluated in order, not in the `WHERE`). `normalizeRepository` (pure):
  a value longer than 500 characters as written, or blank, is not matchable (not indexed); `scheme://authority…` has its
  scheme and host lowercased and its userinfo
  DROPPED (a credential in an address is never stored or served), the query and the fragment DROPPED too (a token placed
  there is never stored or served), the path as written; then on the whole string a trailing `/` and a trailing `.git`
  are stripped REPEATEDLY until neither is left (`x.git.git` and `x.git/.git` both end as `x`, so normalising is
  idempotent). **The normalised value never has an `@` in its authority**: an `@` inside the authority (the text up to
  the first `/`, `?` or `#`)
  ends the userinfo at the LAST one, and an empty host after it is refused; an `@` only AFTER the authority is read as
  part of a path or query when the authority is a
  plain host with an optional numeric port (`https://github.com/@scope/pkg` is matchable) and is otherwise refused, because a userinfo holding `/`, `?` or `#`
  (`https://ci:pa/ss@host/x`) is indistinguishable from a host followed by such a path; an empty host (`https:///x`) and
  a non-URL value containing `://` are refused.
  A refused value is simply not indexed. **One repository, one address (2.45.0): the canonical form is
  `https://host/path`.** `http://` folds to `https://` (a port is kept); `ssh://[user@]host[:port]/path` folds to it too
  (the user and a numeric port are dropped, and a non-numeric "port" as in `ssh://git@host:acme/app` is the scp path
  `acme/app`); the scp form `[user@]host:path` (git's rule: no `/` before the first `:`; the host a plain name or a
  bracketed IPv6 address; the path non-empty, its leading `/` stripped) folds to it with `?` and `#` cut like a URL's,
  and `host:2222/x` is the path `2222/x`, never a port. Any other value (a bare name) is compared as an opaque trimmed
  string with the same clean-up. A rewritten scp value is eight characters longer than it was written, so a value within
  eight characters of the 500 limit can stop being matchable (pinned in `ConformanceRepositoryTest`). **Deploy window:**
  there is no migration; the first reconcile cycle after the upgrade rewrites every stored row (`refreshRepositoryIndex`
  replaces the rows whose address changed), so until it ends a runner naming a repository by its `ssh` or `git@` address
  meets the old row, and `/due`'s `entity.repository` still shows the old form. **A URL-shaped value's query and
  fragment are DROPPED** from the indexed and served form (a token placed there is never stored or served; the path is
  kept as written), an opaque value with a `:` before its first `@` (`ci:pw@acme`: a `user:password@` shape) is refused,
  and the result must be printable ASCII without whitespace or any control character (a NUL would make PostgreSQL refuse
  the statement and fail a whole result batch) and must not start with `-`: a repository address must still never carry
  a secret in its path.
- **Shared addresses are reported (2.68.0).** A canonical address held by more than one ACTIVE entity is what a runner
  reporting by repository answers `AMBIGUOUS_ENTITY` for, so
  the Port Errors report (`GET /api/v1/entities/errors`, the Port world's Errors page) carries a report-only entity finding `REPOSITORY_SHARED` (field
  `properties.<conformance.repositoryProperty>`; the REST row also carries the structured `sharedRepository` member —
  the address, up to three other holders as `{id, blueprint, identifier}` and a `more` count, shared by every holder
  outside a group's named four like the message, REST only) on EVERY holder, never on a save, `entityFindings` or a
  list/read `findings`, exactly like `SOURCE_MISSING`. The source is
  the index table itself, because that is what the runner is resolved against: ONE bounded SQL read
  (`loadSharedRepositories`, `conformance/ConformanceSharedRepositories.kt`) of
  `conformance_repositories` joined to ACTIVE entities and ACTIVE blueprints (the join `entitiesByRepository` resolves a
  runner by), the addresses with a count above one, a
  window over the address ordered by `blueprint`, `identifier` (`COLLATE "C"`, one order whatever the locale) and a
  `LIMIT` of the 10,000-entity cap that can never bind. A holder
  row is numbers only (`dense_rank` group, rank, the group's count, the entity id); the address is sent once per group
  and the labels only for each group's first four holders, so
  any holder's up-to-three OTHER holders are among them and ten thousand holders of one address cost ten thousand small
  rows, never ten thousand addresses. Because it follows the index it is exactly as fresh as the
  last reconcile (an entity edit shows at the next cycle, like scope membership; a DELETED holder stops counting at
  once, the join excludes it), and it is read only while
  `conformance.enabled` (the route passes `ErrorConformance(repositoryProperty)`, null while off, the rule scope-health
  gate), so an index left by a later-disabled feature is
  never reported. Sharing is judged workspace-wide: the `blueprint`/`q`/`team` filters choose only the rows SHOWN and
  the other holders' names appear even when they are
  filtered out. The message names the canonical address and up to three other holders as `blueprint/identifier`
  (sorted), then `and N more`, and states the consequence in one
  plain sentence (a runner that reports by repository address cannot tell them apart; it can name the entity by
  identifier instead): a monorepo can share an address on
  purpose, so it never calls it a mistake. Memory: no entity document is read; the groups AND the findings built from
  them (`SharedRepositories.estimatedBytes(property)`, an upper bound per holder) are CHARGED to the report's
  reservation BEFORE any message is built (`ErrorInputs.charge`) on both the unshared and the shared-workspace path,
  holders outside a group's named four share one message instance, and the
  added findings, like `CHECK_MATCHED`, are charged again as part of the DTO by `errorsResponseEstimate` before encoding
  (an entity row that had no finding before now appears in the report);
  `security.md` "Whole-workspace content reads are admitted through the one read ledger" has the exact figures. The
  ontology-only shape (GraphQL `errors`, MCP `ontology_errors`) carries none
  of it, and there is no GraphQL schema or CONTRACT.md change.
- **Reference:** `persistence.md` "V54 — conformance runner" (the table, a derived index on the hard-delete exceptions
  list), `security.md` (the projection is on the
  read ledger rule's exception list), `port-data-model.md` "Computed-property health" (the Errors report).
- **Enforcement:** `ConformanceRepositoryTest` (the normaliser table, the refresh's insert/replace/delete, only
  declaring blueprints are indexed, a failing refresh
  still reconciles the rules and ends FAILED), `EntityErrorsSharedRepositoryTest` (`REPOSITORY_SHARED`: ssh and https
  spellings naming each other, three and five holders, a deleted holder, the index lag, conformance off, the route,
  filters hiding rows but not names, both workspace paths and the encoded body equal, the bounded read, the reservation
  charge), `ConformanceConfigTest` (the property's grammar), `StorageCollectorsTest` (the table is in a storage group).
- **Exception:** none. The index is entity content visible to a `report` key only through the due-work and results
  answers of "Due work" and "Reporting results" (a row naming its entity by `{id}` echoes it only when `ACCEPTED` or
  `DUPLICATE`, so an id never reveals an entity the key could not report on). A result reported by repository applies
  the SAME
  `normalizeRepository` to the request value (bounded at 500 characters before the trim) that the index applied to the
  entity's, so lookup and index agree; a value that does not normalise is `INVALID`.

## Tables (V52, V53, V54, V55, V57, V61, V62)

V62 (2.52.0, final) widens `conformance_results.verdict` from `VARCHAR(10)` to `VARCHAR(16)` and re-creates
`idx_conformance_results_runner_decisive` UNDER THE SAME NAME with the predicate
`source = 'RUNNER' AND verdict IN ('PASS', 'FAIL', 'NOT_APPLICABLE')` (an index predicate cannot be altered; the index
is dropped, the column widened, the index created again). No data is rewritten; V53 and V54 are untouched. The Kotlin
literals of the reads (`decisiveVerdictSqlList()`) and this predicate must stay equal (`ConformanceLatestHeadTest`; the
plan tests pin the index scans). `idx_conformance_results_runner_error` is unchanged.

V61 (2.46.0, final) adds
`idx_entities_deleted_identity ON entities(blueprint_id, LOWER(identifier)) WHERE marked_as_deleted` on the ENTITIES
table, for the history reads' deleted-twin lookup ("The attestation write"); no conformance table changes.

V57 (2.45.0, final) adds `conformance_rules.revision_reset_at` (BIGINT NULL: NULL = the revision floor is in force; set
= an ADMIN reset waiting for its next push, "Revision reset").

V55 (2.42.0, the whole of phase 4 in one file, final) adds `conformance_overrides` (a derived mirror of the rule
documents' `overrides`, "Overrides"), the enforcement in force on `conformance_records`
(`mode`, `check_id`, `freshness_days`, `cadence_days`, `overridden`, NULL only on a record that closed before V55, with
`idx_conformance_records_due`) and the waiver tables (`conformance_waivers`, written by the waiver push, and
`conformance_rules.waivers_revision` /
`waivers_updated_at` / `waivers_bytes`, "Waivers"). Its backfills run verbatim in `ConformanceEnforcementBackfillTest`.

`conformance_results` (V53, 2.40.0) is the evidence of a record, appended to and, since 2.88.0, trimmed to the newest N (the next paragraph): `record_id`, `source` (`ATTESTATION` or `RUNNER` — no
CHECK, the Kotlin constant is the whitelist), `verdict` (`PASS`/`FAIL`, and `ERROR` or, since V62, `NOT_APPLICABLE` for
a runner; `VARCHAR(16)` since V62; no CHECK), `checked_at`, `evidence_url`, `note` (an attestation's text, a
runner's message),
`reporter_id` and the `reporter_name` SNAPSHOT, `created_at`. Never updated, no soft delete, both foreign keys RESTRICT, kept with
its record after the record closes (`persistence.md` exceptions list, "V53"). V54 (2.41.0) adds the runner members `check_id` and `run_id` (both set on a runner
result, both null otherwise: `ck_conformance_results_runner_members`), the partial unique `uq_conformance_results_run
(reporter_id, run_id, record_id) WHERE run_id IS NOT
NULL` (one row per reporter, run and record: the same key retrying a run stores it once, another key reusing the run id
is not suppressed, and a record that left scope with results and came back is a different record (an evidence-free one
is reopened since 2.42.1, so it keeps its identity, and a reopened record has no results to collide with); its `409`
wording is in `plugins/ErrorHandling.kt`) and the two partial head indexes above;
`conformance_rules.check_id`/`freshness_days` (an AUTOMATED rule's, written by every push — a push that turns the rule
MANUAL clears them — and backfilled from the stored
document, with the named `ck_conformance_rules_automated_check`; `ConformanceRunnerBackfillTest` runs the migration's own UPDATE over wrong sentinels);
`conformance_records.recheck_requested_at` (a pending re-check request: set by "Re-check", cleared by "Reporting
results"); and `conformance_repositories` ("The repository
index"). V53 also adds
`conformance_rules.cadence_days` (a MANUAL rule's cadence beside `document`, backfilled from the stored documents, with the named CHECK
`ck_conformance_rules_manual_cadence`: a MANUAL rule has one). `ConformanceCadenceBackfillTest` runs the migration's own UPDATE over wrong
sentinels.

**Results are trimmed (2.88.0).** `CONFORMANCE_RESULTS_KEPT` (`conformance.resultsKept`, default 50, 10..1000) is how many of the newest
results of ONE record and ONE source (manual attestation or automated runner, counted separately) stay; every attestation and every runner
report batch trims the `(record, source)` pairs it wrote, in its own transaction (`conformance/ConformanceResultsTrim.kt`). What a status
depends on is never removed: the newest result, by `checked_at DESC, id DESC`, of every `(check id, verdict, reporter)` group, so every
status, due date and `$rules` answer is exactly what it was, and a record always keeps at least one result (the reconciler's
reopen-without-evidence rule is unchanged). The rows a write has just stored are never trimmed by that same write (an attestation's row, a
runner batch's ACCEPTED rows, found by `(reporter, run id)`), so `ACCEPTED` (CONTRACT.md: "the result was stored") and a retry's `DUPLICATE`
hold for the batch itself, also for a back-dated `checkedAt` that ranks beyond the window. The rule and its settings:
`.claude/docs/persistence.md` "Event logs and conformance results keep the newest N". **Two accepted edges.** A back-dated result
that ranks beyond the window may be trimmed by a LATER write (it is ranked by `checked_at`), after which a retry of that run is judged
new, not `DUPLICATE`, and stores its rows again; the same holds for a run whose rows were pushed out by newer results. A result that is the
head of a read and is superseded and trimmed between two statements of that one read shows without its details for that request. The
contract's rule that history is never rewritten is read as: a record's verdicts are never edited, and the kept ones are not.

`conformance_rules` (the mirror: one row per key, the scope/enforcement/overrides as one JSON text in `document`, the columns the
reconciler and the reads need beside it) and `conformance_records` (membership history, kept by the reconciler: a row opens when an entity enters a
scope, `left_at` closes it; a re-entry REOPENS the newest closed record that holds no result since 2.42.1 and is a NEW
row only when every closed one holds evidence (V56 indexes that probe); `team` is the effective team list as JSON text,
refreshed while open). Both
are on `persistence.md`'s hard-delete exceptions list with their justification there; `uq_conformance_rules_key` and the partial
`uq_conformance_records_open` carry 409 wording in `plugins/ErrorHandling.kt`.

## Configuration summary

`CONFORMANCE_ENABLED` (false), `CONFORMANCE_RECONCILE_INTERVAL_SECONDS` (900), `CONFORMANCE_MAX_SCOPE` (5000),
`CONFORMANCE_MAX_RULES` (1000), `CONFORMANCE_ATTESTATIONS_PER_MINUTE` (30; the re-check shares it),
`CONFORMANCE_REPOSITORY_PROPERTY` (`repository`), `CONFORMANCE_RESULT_ROWS_PER_MINUTE` (1200, per `report` key),
`CONFORMANCE_RESULT_ROWS_PER_DAY` (20000, per `report` key, never below the minute value), `CONFORMANCE_RESULTS_KEPT` (50, per record and
source, 10..1000); `docker-compose.yaml`
passes `CONFORMANCE_ENABLED` (default false), `k8s/app-deployment.yaml` reads all nine keys as optional `toadie-config`
ConfigMap entries (`web/src/test/infrastructure.test.js` pins the list) and `.github/workflows/e2e.yml` turns the flag
on for `e2e/tests/conformance.spec.ts` (`testing.md` "Conformance e2e").
