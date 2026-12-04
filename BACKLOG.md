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

- [next] **Adoption/relation consistency as Errors-report rows.** 2.36.0 ships the check as four PUBLIC sample saved queries (NOT EXISTS over the consumes_* relation and the adoption pair, both directions). What remains is surfacing a saved query's non-empty result on Port Errors without naming the ontology — which means EVALUATING chosen saved queries inside the report, against its never-evaluates rule and the entity-query budget/permits. Decide the mechanism (a "check" flag on saved queries + a per-report evaluation cap) before promoting.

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

- [next] **A history read for runner results.** The entity's Rules row shows only the newest result
  of a record (a person's attestations have a history list; a runner's `RUNNER` rows do not).
  Add a paged `GET /api/v1/entities/{id}/conformance/{key}/results` (or fold runner rows into the
  existing attestation history) and a list in the Rules section, so a flapping check, its run
  ids, messages and evidence links can be read back. Bounded by the retention decision in "Review
  conformance_results growth and retention" above.

- [next] **An MCP `get_entity_history` tool.** 2.37.0 serves entity history over REST only
  (`GET /api/v1/entities/{id}/events`); the MCP catalogue is ten tools (thirteen while conformance is enabled). Add a read-scope tool
  returning the same paged events when an agent needs to ask who changed what.

- [new] **Bulk change over more than 200 entities.** 2.38.0 caps one bulk change at 200
  entities in one request (the import's cap) and disables Confirm above it. Larger selections would
  need client-side chunking into 200-entity requests with progress and partial-failure reporting.

- [next] **An MCP bulk-change tool.** 2.38.0 serves bulk change over REST only. The service
  function takes a caller id, so a write-scope tool beside `import_entities` would be thin.

- [next] **Bulk-clear a key the blueprint no longer declares.** 2.38.0 offers only currently declared
  properties and relations; a stale stored key (an entity left behind by a blueprint edit) can only be
  cleared entity by entity in the editor.

- [new] **Raise the `$rules`/`$violations` cap.** 2.42.0 refuses a query reading either field when
  the workspace holds more than 100,000 current records across ACTIVE rules (a
  `WORKSPACE_TOO_LARGE` diagnostic), because the facts are loaded whole for every record. Either
  narrow the read to the rule keys the query names (a pure AST walk already finds the `IN`
  operands) or stream the facts instead of holding them, and measure the ledger charge and the
  statement time at the new ceiling before raising it.

- [next] **Make the attestations of closed records reachable.** An attestation stays with the record
  it was written against. When an entity leaves a rule's scope and later re-enters, a new record opens
  and the earlier reviews stay with the closed one; no API reads them and the dialog's "Earlier
  reviews" list covers the current record only. Decide whether a read keyed by entity and rule across
  records (with its `/api/v1` and machine-surface twins) is wanted, and what it shows for a record
  closed by a deletion.

- [new] **A row-count series for `conformance_records` in telemetry.** `telemetry/StorageCollectors.kt`
  counts `conformance_results` only; since 2.42.1 the records table is bounded by rules x entities
  plus the evidence-bearing rows, and a series would show whether that holds in practice.

- [new] **Answer a bound `report` key's out-of-reach rows uniformly.** Since 2.45.0 a key bound to its
  check ids is refused for any other check id, but a row naming its OWN check id against any rule key
  is still judged `UNKNOWN_RULE`, `UNKNOWN_ENTITY` or `NOT_IN_SCOPE` before `MODE_MISMATCH`, so the key
  can still learn which rules exist and which entities are in their scope (accepted risk in
  `.claude/docs/security.md`). Judge `MODE_MISMATCH` (the check id against the rule's effective one)
  first, or answer every row outside the key's own rules with one status; a contract change request.

- [new] **Refuse bidirectional marks in a rule's scope query (a contract CR).** T-CR-11 (2.45.0) refuses the
  bidi controls in a rule's `name`, `url` and `instructions`, but `scope.query` (6.3/6.4) still accepts U+061C,
  U+200E and U+200F inside comments, string literals and backtick identifiers, where a mark can make a query
  display differently to a reviewer (`< ` rendered as `>`). Hammurabi 1.9.1 refuses them on its own write, so
  only another `rules`-key client could still send them. Refusing them in Toadie is a conformance/v1 change
  and needs the user's approval and Hammurabi's copy of CONTRACT.md.

- [new] **Show a repository address held by more than one entity.** Since 2.45.0 SSH, scp, `http://` and
  differently cased spellings fold to one canonical `https://host/path`, so any signed-in user can jam a
  runner that reports by repository (`AMBIGUOUS_ENTITY`) with a spelling that no longer looks like the
  victim's, and nothing in the product lists such a collision (accepted risk in `.claude/docs/conformance.md`
  "The repository index"). A report-only Port Errors row for a canonical address shared by two live entities
  would make it visible.

- [new] **Let the revision reset name the floor it lifts.** 2.45.0's ADMIN reset always lifts BOTH the
  rule's revision floor and its waiver-set floor, and a pending reset never expires or can be cancelled.
  With only the rule floor stuck, a stale waiver push still in Hammurabi's retry queue can re-apply a
  revoked waiver once. Let the POST name `rule`, `waivers` or both, and consider cancelling a pending reset.

## Housekeeping

- [new] **Bound r2dbc-postgresql's prepared-statement cache (`preparedStatementCacheQueries`, default
  unbounded).** Every request-shaped SQL text stays cached as a named prepared statement per pooled
  connection for its whole life (30 minutes), so the quantization rule (`infra/db/MultiRowInsert.kt`,
  `foldIdentities`' one text) is the only guard against a caller minting one cached statement per
  size. Set a bound in `infra/db/Database.kt` and measure the re-prepare cost before shipping it.
  The conformance `IN (?,…)` statements vary in text with the list size: the worst case is
  `latestHeadsOf`/`latestRunnerHeadsOf` (up to `maxRules` texts each), then the page-bounded `inList`
  reads (at most 100) and the 1000-chunk remainders; quantise them as `foldIdentities` was.
