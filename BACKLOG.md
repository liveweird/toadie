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
  (`entities/EntityService.kt`); the read ledger (`infra/concurrency/ReadLedger.kt`); the conformance reconciler's loop, pending-key set, conflated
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
  is throttled per user (`conformance.attestationsPerMinute`, 30 by default) but the table still only
  grows. Watch "conformance_results" in the telemetry Workspace section and decide on retention
  (newest N per record, or an age prune) only once there is data. Related: every attestation waits
  for the `conformance_rules` writer lock holding a pooled connection, so attests queued behind a
  long reconciler write each pin one connection; revisit if reconciliation of a large scope gets slow
  (a shorter lock, or a bounded queue for the write).

- [new] **An MCP `get_entity_history` tool.** 2.37.0 serves entity history over REST only
  (`GET /api/v1/entities/{id}/events`); the MCP catalogue is a fixed ten tools. Add a read-scope tool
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
  only SQL repairs it; revoking the key does not. Decide an audited ADMIN reset (or drop) of one rule
  key with its `/api/v1` twin, and whether Hammurabi needs a matching re-push. Found by the slice-1
  security audit.

- [new] **Render rule instructions as hardened Markdown.** The Attest dialog (2.40.0) shows a MANUAL
  rule's `instructions` as plain pre-wrapped text, because the text comes from another application
  (design decision D7). Hammurabi authors them as Markdown, so headings, lists, links and images are
  lost to the reviewer. Cross-application Markdown with links and images needs its own security
  pass first: an allow-list renderer, no raw HTML, link and image targets (scheme, `rel`, no remote
  image fetch) and a size bound, with tests and the CSP checked against it.
- [new] **Make the attestations of closed records reachable.** An attestation stays with the record
  it was written against. When an entity leaves a rule's scope and later re-enters, a new record opens
  and the earlier reviews stay with the closed one; no API reads them and the dialog's "Earlier
  reviews" list covers the current record only. Decide whether a read keyed by entity and rule across
  records (with its `/api/v1` and machine-surface twins) is wanted, and what it shows for a record
  closed by a deletion.

## Housekeeping

- [new] **Check request decompression against the body limit.** `plugins/Http.kt` installs
  `Compression` with Ktor's defaults: request bodies are decoded and `maxDecodedContentLength` is
  unlimited. Unverified whether the 10 MiB `RequestBodyLimit` counts compressed or decoded bytes; if
  compressed, a gzip body on any `call.receive` route (public login included) could expand far past
  it. The integration readers count what they buffer and are unaffected. Lead from the 2026-11-29
  conformance security audit, not reproduced.

- [new] **Re-check the MCP transport facts on the first MCP Kotlin SDK bump.** The SDK is pinned
  at 0.15.0; `integration/Mcp.kt` relies on its stateless mode needing no `initialize`, on the
  Accept-header pair and on unknown tools being tool results. Re-verify those with the real
  TypeScript MCP client before merging the bump.
