# Current backlog

This is Toadie's single actionable backlog. It contains open work only; completed changes live in
Git history, release notes, tests, and the current reference docs. The API guideline
[known-gaps register](api-guidelines/API-GUIDELINES.md#appendix-known-gaps-register) is the
canonical record of accepted API deviations, not a second implementation plan. Promote a gap
here when it becomes scheduled work, and remove its register entry only when it is resolved.

Each top-level item carries one status tag: `[next]`, `[todo]`, `[new]` (proposed, not yet
confirmed), `[parked]` or `[blocked]`. A proposed item enters as `[new]`; only the maintainer
promotes it. A finished item is removed, not ticked.

## Deployment

- [new] **Replace the ingress-nginx reference with a maintained Traefik deployment.** Inventory
  other workloads using the current controller before cutover. Verify TLS, HTTP-to-HTTPS
  redirects, HSTS, forwarded-header trust and client IPs, rate limits, body limits, health
  probes, and rollback against the replacement. Set the public `MAIL_APP_URL`, configure
  production SMTP if reset/MFA email is needed, and test email links through that origin.
  Update `k8s/templates/app-ingress.yaml` and the run-stack guide together; do not retire a
  controller used by another application.
- [parked] **Deploy an immutable application image.** Publish each release to a registry the target
  cluster can reach, deploy by digest instead of `toadie-app:latest`, and document the update
  and rollback procedure. Verify that the running pod's digest is the reviewed release. Parked
  2026-10-25 until a real (non-laptop) cluster is planned: on compose/OrbStack the shared local image
  store makes it overhead. The multi-arch build and the image OS-layer scan already ship in the
  Quality gate; a plan exists (GHCR, release-only write-once tags, attested provenance, Lettuce's
  fail-closed digest renderer ported into `k8s/templates/`, a DEPLOY-ROLLBACK runbook).
- [new] **Set production recovery targets and capacity from real measurements.** An operator must
  choose RPO/RTO, monitor PostgreSQL size and growth, set alerts, and confirm the backup
  schedule and retention against those targets. The 10 GiB initial claim and isolated restore
  drill are already implemented; the procedure is in [k8s/BACKUP-RESTORE.md](k8s/BACKUP-RESTORE.md).

## Scaling constraint

- [new] **Remove instance-local state before allowing multiple app replicas.** Every one of these
  is per-process: MFA challenges; login/reset throttles; the token-blocklist cache (it can delay
  cross-instance revocation); the `IntegrationLimits` admission semaphore, per-client buckets and
  the retained-value ledger (`integration/IntegrationLimits.kt`); the Ktor per-IP buckets
  (login, refresh, password-reset, MFA, integration and SSO) and the per-user `telemetry` bucket
  (`TELEMETRY_RATE_LIMIT`, `auth/AuthRoutes.kt`); the jq quarantine set and compile cache
  (`entities/JqCalculation.kt`); the entity-query admission semaphore `querySlots`
  (`entities/EntityService.kt`); the conformance result-row windows, minute AND day (`IntegrationLimits.resultRowWindows`/`resultRowDayWindows` — with N replicas a `report` key's allowance is N times its configured one); the read ledger (`infra/concurrency/ReadLedger.kt`); the conformance reconciler's loop, pending-key set, conflated
  wake-up channel and cycle mutex (`conformance/ConformanceReconciler.kt`, 2.39.0: with two replicas every instance would run its own cycle and
  contend on the `conformance_rules` table lock, and a push would wake only the instance that served it); and, in
  `auth/sso/`, the SSO hand-off store (`SsoHandoffs`), seen-state set (`SsoSeenStates`) and the
  discovery/JWKS `StaleServingCache` copies (`SsoDiscovery`, `IdTokenVerifier`). Move or
  redesign those stores (`MfaChallenges`, `SsoHandoffs` and `SsoSeenStates` are thin policies
  over `infra/concurrency/BoundedTtlStore`, so a shared backend implements that one class; the
  two throttles — `LoginThrottle`, `PasswordResetThrottle` — are per-principal recency maps and
  a separate, smaller seam),
  test cross-replica behavior, and only then change `k8s/app-deployment.yaml`
  from one replica and `Recreate`. Until then, one replica is an intentional deployment rule, not a broken rollout.

## Ontology

- [new] **Adoption/relation consistency as Errors-report rows.** 2.36.0 ships the check as four PUBLIC sample saved queries (NOT EXISTS over the consumes_* relation and the adoption pair, both directions). What remains is surfacing a saved query's non-empty result on Port Errors without naming the ontology — which means EVALUATING chosen saved queries inside the report, against its never-evaluates rule and the entity-query budget/permits. Decide the mechanism (a "check" flag on saved queries + a per-report evaluation cap) before promoting.

- [new] **Review entity history growth with real numbers.** 2.37.0 keeps `entity_events` forever
  (immutable, like `catalog_file_events`): every event is bounded (40 paths, 4,000 characters of
  values) and a no-op save mints nothing, but a write loop that really changes values, repeated syncs
  and team renames (one event per referrer) all add rows. Watch "Entity history events" in the
  telemetry Workspace section and decide on retention (newest N per entity, or an age prune) only
  once there is data.

- [new] **Review conformance_results growth and retention.** 2.40.0 keeps `conformance_results`
  forever (append-only evidence, like `entity_events`) with no per-record cap; the attestation write
  is throttled per user (`conformance.attestationsPerMinute`, 30 by default) and, since 2.41.0, runner
  traffic is bounded per `report` key by BOTH a per-minute and a per-day row budget
  (`conformance.resultRowsPerMinute`, `conformance.resultRowsPerDay`), but the table still only
  grows and retention is still open. Watch "conformance_results" in the telemetry Workspace section and decide on retention
  (newest N per record, or an age prune) only once there is data. Related: every attestation waits
  for the `conformance_rules` writer lock holding a pooled connection, so attests queued behind a
  long reconciler write each pin one connection; revisit if reconciliation of a large scope gets slow
  (a shorter lock, or a bounded queue for the write).

- [new] **Bind a `report` key to its check ids.** 2.41.0's `GET …/conformance/v1/due` lists, for ANY
  check id, the due entities' ids, identities and indexed repository addresses with their rule keys,
  and `POST …/results` answers whether an identity or repository exists, is ambiguous or is in a
  rule's scope. A runner's key is the least trusted credential (a CI secret), so tie each `report`
  key to the check ids it may poll and report (a column or a table beside `integration_clients`),
  and refuse the rest with `403`. See also "An ADMIN switch that discounts a revoked (or chosen)
  `report` key's results from status" below, which handles a key's results once they are written.

- [new] **An ADMIN switch that discounts a revoked (or chosen) `report` key's results from status.**
  A revoked `report` key writes nothing more, but the rows it already stored keep deciding statuses
  until a fresher result arrives or the freshness window passes, and an administrator has no way to
  distrust one runner's results short of waiting (2.41.0's accepted risk, `.claude/docs/security.md`).
  Add an ADMIN action that excludes a chosen client's (or every revoked client's) `RUNNER` rows from
  the status head reads (`reporter_id` is already on every row), with a visible flag on the affected
  records. Distinct from "Bind a `report` key to its check ids" above, which limits what a key may
  write in the first place; together they close the leaked-runner-key case.

- [new] **Unify the SSH and HTTPS forms of one repository address.** `normalizeRepository` compares
  `git@github.com:acme/app` and `https://github.com/acme/app` as different repositories, so a
  runner that names the SSH form never matches an entity that holds the HTTPS form (and the reverse).
  Decide the canonical form (host plus path, scheme dropped?) and re-index; the index is rebuilt by
  every reconcile cycle, so no migration is needed.

- [new] **A history read for runner results.** The entity's Rules row shows only the newest result
  of a record (a person's attestations have a history list; a runner's `RUNNER` rows do not).
  Add a paged `GET /api/v1/entities/{id}/conformance/{key}/results` (or fold runner rows into the
  existing attestation history) and a list in the Rules section, so a flapping check, its run
  ids, messages and evidence links can be read back. Bounded by the retention decision in "Review
  conformance_results growth and retention" above.

- [new] **Wake the conformance reconciler after an entity write.** The reconciler runs on its
  interval (`CONFORMANCE_RECONCILE_INTERVAL_SECONDS`, 900) and when a rule is pushed, so an entity
  whose `repository` property (or scope-relevant property) was just edited is matched by a runner's
  repository address only after the next cycle, and a new in-scope entity is absent from `/due`
  until then. Wake it for the entity writes that can change a scope or a repository address
  (conflated, like the push wake), without making the entity write wait for it.

- [new] **`ConformanceIntegrationTest`'s "full mirror" test needs a migrated database.** It calls
  `TestConformance.ruleCount()` BEFORE `startApplication()` (the migrations), so the class run alone
  on a fresh container fails with `relation "conformance_rules" does not exist`; it only passes
  because another class migrated the shared container first. Start the application first, then count.

- [new] **An MCP `get_entity_history` tool.** 2.37.0 serves entity history over REST only
  (`GET /api/v1/entities/{id}/events`); the MCP catalogue is ten tools (twelve while conformance is enabled). Add a read-scope tool
  returning the same paged events when an agent needs to ask who changed what.

- [new] **Bulk change over more than 200 entities.** 2.38.0 caps one bulk change at 200
  entities in one request (the import's cap) and disables Confirm above it. Larger selections would
  need client-side chunking into 200-entity requests with progress and partial-failure reporting.

- [new] **An MCP bulk-change tool.** 2.38.0 serves bulk change over REST only. The service
  function takes a caller id, so a write-scope tool beside `import_entities` would be thin.

- [new] **Bulk-clear a key the blueprint no longer declares.** 2.38.0 offers only currently declared
  properties and relations; a stale stored key (an entity left behind by a blueprint edit) can only be
  cleared entity by entity in the editor.

- [new] **An ADMIN reset for a conformance rule stuck on a high revision.** The rule mirror
  (2.39.0) is last-writer-wins on Hammurabi's `revision`, with no ceiling and no reset. One push at a
  huge revision, or a Hammurabi restored from backup reusing lower revisions, makes every later push
  answer `applied: false`, which Hammurabi reads as delivered, while Toadie keeps the old rule. Today
  only SQL repairs it; revoking the key does not. Since 2.42.0 the same holds for the waiver set:
  `conformance_rules.waivers_revision` is last-writer-wins on its own Hammurabi revision, so one
  waiver push at a huge revision (or a restored Hammurabi reusing lower ones) leaves every later
  set `applied: false` and the waivers stale. Decide an audited ADMIN reset (or drop) of one rule
  key AND of its waiver-set revision, with its `/api/v1` twin, and whether Hammurabi needs a
  matching re-push. Found by the slice-1 security audit.

- [new] **Raise the `$rules`/`$violations` cap.** 2.42.0 refuses a query reading either field when
  the workspace holds more than 100,000 current records across ACTIVE rules (a
  `WORKSPACE_TOO_LARGE` diagnostic), because the facts are loaded whole for every record. Either
  narrow the read to the rule keys the query names (a pure AST walk already finds the `IN`
  operands) or stream the facts instead of holding them, and measure the ledger charge and the
  statement time at the new ceiling before raising it.

- [new] **An MCP `list_rules` tool.** 2.42.0 adds `rules_for_entity` and `rule_summary`, which both
  need a rule key or an entity; an agent cannot ask which ADR rules exist. Add a paged read-scope
  tool beside them returning the REST rule list's rows (key, name, status, mode, scope health),
  without `document`, under the same `readBounded` limits.

- [new] **Render rule instructions as hardened Markdown.** The Attest dialog (2.40.0) shows a MANUAL
  rule's `instructions` as plain pre-wrapped text, because the text comes from another application
  (contract decision D7). Hammurabi authors them as Markdown, so headings, lists, links and images are
  lost to the reviewer. Cross-application Markdown with links and images needs its own security
  pass first: an allow-list renderer, no raw HTML, link and image targets (scheme, `rel`, no remote
  image fetch) and a size bound, with tests and the CSP checked against it.
- [new] **Make the attestations of closed records reachable.** An attestation stays with the record
  it was written against. When an entity leaves a rule's scope and later re-enters, a new record opens
  and the earlier reviews stay with the closed one; no API reads them and the dialog's "Earlier
  reviews" list covers the current record only. Decide whether a read keyed by entity and rule across
  records (with its `/api/v1` and machine-surface twins) is wanted, and what it shows for a record
  closed by a deletion.

- [new] **Give a conformance reconcile cycle a wall-clock budget and make its writes cheaper.** A cycle
  has no overall deadline: each rule's evaluation may take up to 2 s and each rule's write holds
  the `conformance_rules` table lock, so the hold time of one cycle grows with the ACTIVE rules
  (about `maxRules` x 2 s). Add a wall-clock budget per cycle, back off rules stuck on
  `SCOPE_EVALUATION_FAILED` (they are re-evaluated every cycle), coalesce push-triggered wakes, and
  make the per-member `team` refresh set-based (a `_team` rename by any user triggers one `UPDATE`
  per member under the table lock). `ConformanceReconciler.kt` `runCycle`/`applyMembership` (the
  stayers' loop), `requestReconcile`/`start`.

- [new] **Stop `GET /api/v1/conformance/rules/{key}` decoding the whole stored rule document unbudgeted.**
  The route reads and decodes the stored document (up to about 2.4 MiB: 201 x 4000-character
  instructions) with no permit or ledger reservation, and the SPA fetches it on every Attest dialog
  open. Cap the stored document (for example 256 KiB, a contract change request to Hammurabi) or
  serve the SPA a slim projection. `ConformanceService.kt` `readRule` (~332-354),
  `ConformanceRoutes.kt` (~155-159), `ConformanceAttestModal.tsx` (~65).

- [new] **Let runners report by `entity.id`.** `/due` already returns each entity's `id`, but
  `POST …/results` accepts only `blueprint` + `identifier` or a repository address, and the kit's
  action reports by repository by default, so a repository address set on ANOTHER entity can jam a
  runner (`AMBIGUOUS_ENTITY`) or, by swapping addresses, redirect its result to the wrong entity
  (`.claude/docs/conformance.md` accepted risk). Accept the id (contract 6.9 change request) and
  make the action use it. `ConformanceReportWrite.kt` (~120-131, 204-227),
  `tools/conformance-report/action.yml` (~27).

- [new] **Refuse Unicode bidirectional controls in a rule's `name`, `instructions` and `url`.**
  Notes and waiver texts already refuse them (`ConformanceAttestation.kt` ~24-25); the rule texts
  Hammurabi pushes do not (`ConformanceRuleValidation.kt` ~41, 68, 89, 157), and the SPA shows them
  to every user. Contract 6.4 change request, then the same check in the validator.

- [new] **A row-count series for `conformance_records` in telemetry.** `telemetry/StorageCollectors.kt`
  counts `conformance_results` only; since 2.42.1 the records table is bounded by rules x entities
  plus the evidence-bearing rows, and a series would show whether that holds in practice.

- [new] **Fold identities in PostgreSQL in the remaining Kotlin-lowercased entity paths.** The
  conformance paths and `findByIdentity` fold both sides with `lower()` since 2.42.1, but these still
  fold the request side with Kotlin's `lowercase()` against the `LOWER(identifier)` unique index (V28),
  so a Greek final sigma or a dotted capital I mismatches: `entities/EntityFilter.kt` (~47-68, the
  team filter), `entities/EntityImport.kt` (~108-133, 226: dedupe and resolution),
  `entityquery/QueryGraph.kt` (~125).

## Housekeeping

- [new] **A number like `1e999` in an entity property fails at encode instead of validating.** It passes
  `entityFindings` (`entities/EntityValidation.kt` ~109-110) and then kotlinx refuses the non-finite
  double when the document is encoded: an unmapped 500 instead of a 400. Not reproduced.

- [new] **Close two gaps in the outbound address guard (`isBlockedAddress`, `infra/fetch/UrlFetch.kt` ~130).**
  From Flow's 2026-10-31 audit of its port of the guard (Flow's fix: `infra/outbound/OutboundGuard.kt`
  `isBlockedForm` + `OutboundGuardTest` on its `security/gitlab-outbound` branch). (a) An unfolded
  IPv4-mapped IPv6 address, a raw 16-byte `Inet6Address` (from `Inet6Address.getByAddress(host, bytes,
  scope)` or a custom resolver) with bytes 0-9 zero and 10-11 `0xFF`, is judged public
  (`::ffff:127.0.0.1`, `::ffff:169.254.169.254`): unwrap bytes 12-15 to IPv4 first and test that, building
  the address with `Inet6Address.getByAddress(null, bytes, -1)` (not `getByName`, which folds). (b) Block
  6to4 `2002::/16` and Teredo `2001:0::/32`, which embed an IPv4 target (theoretical: it needs a tunnel
  interface). Low severity, but it is the outbound guard: security-review the fix.

- [new] **Move off the deprecated OpenTelemetry Ktor and logback-appender options.** `plugins/OpenTelemetry.kt`
  calls `capturedRequestHeaders(HttpHeaders.UserAgent)`, deprecated in opentelemetry-ktor-3.0
  2.34.0-alpha ("may be removed in the next minor release") in favour of
  `requestHeaders(IncludeExclude)`. Port it, keeping only `User-Agent` captured, before the next
  instrumentation minor, together with `logback.xml`'s OTel appender settings
  `captureMdcAttributes`/`captureKeyValuePairAttributes` (deprecated in the same release for
  `mdcAttributesIncluded`/`keyValuePairAttributesIncluded`; logback prints the warning at boot). The
  compile also warns on `Mcp.kt` `readRemaining`, `AuthRoutes.kt`
  `receiveNullable` and Gradle's `registering` (deprecated since 9.6).

- [new] **Bound r2dbc-postgresql's prepared-statement cache (`preparedStatementCacheQueries`, default
  unbounded).** Every request-shaped SQL text stays cached as a named prepared statement per pooled
  connection for its whole life (30 minutes), so the quantization rule (`infra/db/MultiRowInsert.kt`,
  `foldIdentities`' one text) is the only guard against a caller minting one cached statement per
  size. Set a bound in `infra/db/Database.kt` and measure the re-prepare cost before shipping it.
  The conformance `IN (?,…)` statements vary in text with the list size: the worst case is
  `latestHeadsOf`/`latestRunnerHeadsOf` (up to `maxRules` texts each), then the page-bounded `inList`
  reads (at most 100) and the 1000-chunk remainders; quantise them as `foldIdentities` was.

- [new] **Check request decompression against the body limit.** `plugins/Http.kt` installs
  `Compression` with Ktor's defaults: request bodies are decoded and `maxDecodedContentLength` is
  unlimited. Unverified whether the 10 MiB `RequestBodyLimit` counts compressed or decoded bytes; if
  compressed, a gzip body on any `call.receive` route (public login included) could expand far past
  it. The integration readers count what they buffer and are unaffected. Lead from the 2026-11-29
  conformance security audit, not reproduced.

- [new] **Give the `/api/v1` entity bodies the integration bodies' structural scan.** The entity
  routes decode `JsonObject` bodies (properties, relations, imports) through plain `call.receive`
  under only the global 10 MiB cap, so a body of a million `0` literals builds a tree of tens of
  MiB per request and a deeply nested one is a stack-depth question. The integration readers
  (`scanMcpBody`, `scanJsonShape`) cap nesting depth and value count over the raw text before any
  tree exists; review the authenticated `/api/v1` write routes for the same bound.
