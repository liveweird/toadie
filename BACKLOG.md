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

- [new] **Remove the temporary OS upgrades from the runtime image.** The layer pins six exact Ubuntu package versions:
  glibc and its companions (CVE-2026-136270) and, since December 2026, `login.defs` and `passwd` (CVE-2026-150246). Once a
  clean Temurin base for the same Java update includes both fixes, repin its multi-arch index digest, remove the layer from
  the Dockerfile, and verify the Container image check. An image build that cannot find one of the six versions probably means Ubuntu
  replaced it: look for the clean base first, then move the pin.
  Follow the [OS-layer rule](.claude/docs/dependency-reproducibility.md#rule-the-images-os-layer-never-an-ignore-file).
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

- [parked] **Read source files from a self-managed GitLab on a private network.** Parked on 2026-12-19: it needs an
  operator-only exception to the "never a widened address rule in `UrlFetch`" rule (`.claude/docs/security.md`
  "Operator-configured outbound HTTP"), which was not approved, and a reachable host to test against. Until then such files
  are imported by paste or upload, without change status or sync.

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
  discovery/JWKS `StaleServingCache` copies (`SsoDiscovery`, `IdTokenVerifier`); the Source
  locations remote-state cache, its per-location refresh spacing and the per-provider rate-limit
  block plus the two-call semaphore (`infra/fetch/SourceRemoteStates.kt`, `GitHostClient.kt`,
  2.64.0: with N replicas a provider sees N times the calls and each replica keeps its own block); the source call budgets
  (`infra/fetch/SourceCallBudgets.kt`) and the source-token rejection windows; the field-history read permits
  (`entities/EntityVersionService.kt`); the shared decoded workspace with its cached graph body
  (`entities/SharedWorkspace.kt`) and the check-query cache (`entities/EntityErrorChecks.kt`).
  Move or
  redesign those stores (`MfaChallenges`, `SsoHandoffs` and `SsoSeenStates` are thin policies
  over `infra/concurrency/BoundedTtlStore`, so a shared backend implements that one class; the
  two throttles — `LoginThrottle`, `PasswordResetThrottle` — are per-principal recency maps and
  a separate, smaller seam),
  test cross-replica behavior, and only then change `k8s/app-deployment.yaml`
  from one replica and `Recreate`. Until then, one replica is an intentional deployment rule, not a broken rollout.

## Ontology

- [new] **Decide how long history, versions and results are kept.** Three tables only grow, and one retention decision should
  cover them, once the telemetry Workspace section shows real numbers. `entity_events` (2.37.0) is kept forever: every event is
  bounded (40 paths, 4,000 characters of values) and a no-op save mints nothing, but write loops, repeated syncs and team
  renames (one event per referrer) add rows. `entity_versions` (2.70.0) is bounded by COUNT only (the newest
  `ENTITY_VERSIONS_KEPT` per entity, 50 by default): 10,000 entities changed 50 times each reach about 290 MB, outside the
  16 MiB workspace cap. `conformance_results` (2.40.0) is append-only evidence, throttled per user and per `report` key but
  never pruned. Options: the newest N per entity or record, an age prune, a byte budget, or only a telemetry warning.
  Related: every attestation waits for the `conformance_rules` writer lock holding a pooled connection, so attests queued
  behind a long reconciler write each pin one; revisit if reconciliation of a large scope gets slow.
- [new] **Let an ADMIN redact the values of one History entry.** 2.70.0 lets an ADMIN delete one old
  VERSION permanently, but a short scalar value (up to 200 characters) pasted into an entity by
  mistake also stays in the `<path>.from`/`.to`/`.added`/`.removed` params of the History entries of
  the paste and of its removal, and History is immutable. Add an audited ADMIN action that blanks
  the recorded values of one entry (keeping the entry and the fact that the path changed), and say
  in `.claude/docs/security.md` "Entity versions" that the residual is closed.

- [new] **Restore an old version.** 2.70.0 compares versions but cannot make an old one current
  (the user's deferred decision). A restore would be its own release: an ordinary strict, stamp-guarded
  PUT of the old content (so a registry or reference that moved since is refused or waived the usual
  way), its own origin, and an answer for what a restore does to relations that now point nowhere.

- [new] **Bulk change over more than 200 entities.** 2.38.0 caps one bulk change at 200
  entities in one request (the import's cap) and disables Confirm above it. Larger selections would
  need client-side chunking into 200-entity requests with progress and partial-failure reporting.

- [new] **Raise the `$rules`/`$violations` cap.** 2.42.0 refuses a query reading either field when
  the workspace holds more than 100,000 current records across ACTIVE rules (a
  `WORKSPACE_TOO_LARGE` diagnostic), because the facts are loaded whole for every record. Either
  narrow the read to the rule keys the query names (a pure AST walk already finds the `IN`
  operands) or stream the facts instead of holding them, and measure the ledger charge and the
  statement time at the new ceiling before raising it.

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

- [new] **Let the revision reset name the floor it lifts.** 2.45.0's ADMIN reset always lifts BOTH the
  rule's revision floor and its waiver-set floor, and a pending reset never expires or can be cancelled.
  With only the rule floor stuck, a stale waiver push still in Hammurabi's retry queue can re-apply a
  revoked waiver once. Let the POST name `rule`, `waivers` or both, and consider cancelling a pending reset.

## Capacity (2026-12-04 load test)

Measured with the capacity probe (`e2e/README.md`, "Capacity probe") on owned stacks at 512 MiB,
up to the 10,000-entity cap: typical payloads (~517 B per entity), rich (~1.1 KB), conformance
on, 2 CPUs, and sources none and all. Each item quotes the probe figure that confirmed it.
Measured again on 2026-12-19 with 2.74.4 (typical and rich, reads, queries and writes; no browser
phase, conformance off): no server error. The limit is 640 MiB since 2.74.5.

- [new] **Give team filters one effective-team map per revision.** Since 2.49.0 the Entity graph, Errors report, queries and
  scope reads share one decoded workspace per ontology revision, but a `team` filter (graph and Errors) still takes the
  2.48.0 path, because its Inherited-ownership prologue is a database read with database-side case folding; and on the
  entity list the same prologue (`inheritedTeamMatches`) makes the filter cost up to 6x a plain list (B4 workload-by-squad
  against B1 workload at the same rung). Keep a folded effective-team map with the shared generation, parity-tested against
  the SQL predicate, and match in memory. With an inbound index beside it, it would also serve the narrowed list's
  inbound-aggregation source blueprints (2.60.0). On 2.74.4 at 10,000 entities the graph of one org unit took 3.9 s (p95) with 20
  requests at once, and with rich payloads 7 of 26 were still refused after the retries.
- [new] **Entity findings are computed per read.** The shared workspace keeps relations and team
  decoded, but every Errors read and graph read still decodes each entity's properties to count its
  findings (about 17.7 MiB of short-lived garbage per typical 10,000-entity Errors read). Compute
  findings once per revision and keep them with the generation. On 2.74.4 the report with 20 requests at once swung between
  0.7 and 3.5 s (p95) at 10,000 entities; 2.60.0, measured in turns with it, did the same.

- [new] **GraphQL and MCP `errors` read their own workspace.** They stay on the 2.48.0 path because
  their per-request document budget charges blueprint definitions and findings; move them onto the
  shared workspace with the same budget verdicts.

- [new] **Stream the conversion export entity by entity.** Since 2.47.0 the Entity graph, the Errors
  report and property-free queries are admitted at 3x the workspace, but the conversion export keeps
  every exported row's properties and stays at 8x: it is refused above ~8 MiB of exported rows
  (probe cell B13, rich payloads from ~7,300 entities). Encode and release one entity at a time. On 2.74.4 at 10,000
  entities every rich export was refused, and with typical payloads 5 of 20 at 5 at once, after the retries.

- [new] **A query that reads properties is refused on a large workspace with long texts.** The rows of every blueprint whose
  properties a query reads are admitted at 8x, so sample query 08 (banking outsourcing) answers `WORKSPACE_TOO_LARGE` at 10,000
  rich entities (2.74.4) while it takes 0.1 s with typical ones. Decode only the properties the query names, or one row at a time.

- [new] **A browser that leaves before its answer is logged as a server error.** Ktor raises `CancellationException: Response was
  cancelled` while writing to a closed connection, and the catch-all (`plugins/ErrorHandling.kt`, `respondInternalError`) logs it at ERROR as
  an unhandled exception. Nobody sees a failure, but it hides real errors in the log. Log it at DEBUG, only when the connection is gone.

- [new] **Aggregation pages still load their source blueprints whole.** Since 2.60.0 a list page or a
  GET fetches only the rows its answer consults, but an aggregation that can look inbound (no
  `pathFilter`, or an entry starting at its own target) asks "who points at this entity", which has no
  identity to ask by: its source blueprints (`inboundAggregationBlueprints`) are loaded whole and
  admitted up front. A `system` page with `service_count` still reads every `service`. Options: an
  SQL inbound probe (a relations index over the JSON documents, or a `JOIN` over
  `jsonb_array_elements` of the relation values) or a relations table kept beside the documents. On 2.74.4 at 10,000 entities
  one such entity took up to 0.7 s (p95, typical) and 3.2 s (rich) with 20 requests at once.

- [new] **Bound hierarchy frame placement on the Entity graph's large canvas.** The F13
  experiment at 9,941 nodes mounted 1,517 Composition frames and placed one Service root about
  167 million layout pixels from the origin. With all levels on, the matched viewport changes
  exceeded the paint observation window. Profile frame separation and off-screen frame mounting,
  then repeat F13 and F14 before enabling frames above the current 300-node gate.

- [new] **A workspace with no `hierarchyRelations` lays "Show everything" out as one column.** The
  tree-only layout (2.51.0) sends dagre only the selected hierarchy's edges; with none, every entity
  is a root and the canvas is a single tall column. Fall back to a cheap grid/blueprint-banded
  placement, or to a bounded subset of relation edges.
