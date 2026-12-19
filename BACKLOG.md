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

- [new] **Remove the temporary glibc upgrade from the runtime image.** Once a clean Temurin base
  for the same Java update includes the fix for CVE-2026-136270, repin its multi-arch index digest,
  remove the pinned apt upgrade from the Dockerfile, and verify the Container image check.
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

- [new] **Read source files from a self-managed GitLab on a private network.** Parked on 2026-12-19: it needs an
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
  2.64.0: with N replicas a provider sees N times the calls and each replica keeps its own block).
  Move or
  redesign those stores (`MfaChallenges`, `SsoHandoffs` and `SsoSeenStates` are thin policies
  over `infra/concurrency/BoundedTtlStore`, so a shared backend implements that one class; the
  two throttles — `LoginThrottle`, `PasswordResetThrottle` — are per-principal recency maps and
  a separate, smaller seam),
  test cross-replica behavior, and only then change `k8s/app-deployment.yaml`
  from one replica and `Recreate`. Until then, one replica is an intentional deployment rule, not a broken rollout.

## Ontology

- [new] **Review entity history growth with real numbers.** 2.37.0 keeps `entity_events` forever
  (immutable, like `catalog_file_events`): every event is bounded (40 paths, 4,000 characters of
  values) and a no-op save mints nothing, but a write loop that really changes values, repeated syncs
  and team renames (one event per referrer) all add rows. Watch "Entity history events" in the
  telemetry Workspace section and decide on retention (newest N per entity, or an age prune) only
  once there is data.

- [new] **Let an ADMIN redact the values of one History entry.** 2.70.0 lets an ADMIN delete one old
  VERSION permanently, but a short scalar value (up to 200 characters) pasted into an entity by
  mistake also stays in the `<path>.from`/`.to`/`.added`/`.removed` params of the History entries of
  the paste and of its removal, and History is immutable. Add an audited ADMIN action that blanks
  the recorded values of one entry (keeping the entry and the fact that the path changed), and say
  in `.claude/docs/security.md` "Entity versions" that the residual is closed.

- [new] **A byte budget or a warning for `entity_versions`.** 2.70.0 bounds the table by COUNT only
  (the newest `ENTITY_VERSIONS_KEPT` versions per entity, 50 by default): the 16 MiB workspace cap
  covers current rows, so an entity can hold `kept` x 256 KiB of old states, and 10,000 entities
  changed 50 times each reach about 290 MB. Decide from the "entity_versions" series in the
  telemetry Workspace section whether to add a byte budget per entity or only a telemetry warning.

- [new] **Restore an old version.** 2.70.0 compares versions but cannot make an old one current
  (the user's deferred decision). A restore would be its own release: an ordinary strict, stamp-guarded
  PUT of the old content (so a registry or reference that moved since is refused or waived the usual
  way), its own origin, and an answer for what a restore does to relations that now point nowhere.

- [new] **One statement for all version inserts of a large rename cascade.** A `_team` or `_user`
  rename rewrites every referrer and 2.70.0 stores each one's version with its own recorder
  statement (one per referrer, in the rename's transaction). If a big rename proves slow, insert
  the versions of one cascade in one `INSERT ... SELECT` over the rewritten ids and prune in a second.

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

- [new] **Team-filtered reads decode their own workspace.** Since 2.49.0 the Entity graph, Errors
  report, queries and scope reads share one decoded workspace per ontology revision, but a `team`
  filter (graph and Errors) still takes the 2.48.0 path: its Inherited-ownership prologue is a
  database read with database-side case folding. Match it in memory over the shared generation
  (a folded team map built with it, parity-tested against the SQL predicate). The same generation-held
  effective-team map and inbound index would also serve the narrowed list's team filter and its
  inbound-aggregation source blueprints (2.60.0).

- [new] **Entity findings are computed per read.** The shared workspace keeps relations and team
  decoded, but every Errors read and graph read still decodes each entity's properties to count its
  findings (about 17.7 MiB of short-lived garbage per typical 10,000-entity Errors read). Compute
  findings once per revision and keep them with the generation.

- [new] **GraphQL and MCP `errors` read their own workspace.** They stay on the 2.48.0 path because
  their per-request document budget charges blueprint definitions and findings; move them onto the
  shared workspace with the same budget verdicts.

- [new] **Stream the conversion export entity by entity.** Since 2.47.0 the Entity graph, the Errors
  report and property-free queries are admitted at 3x the workspace, but the conversion export keeps
  every exported row's properties and stays at 8x: it is refused above ~8 MiB of exported rows
  (probe cell B13, rich payloads from ~7,300 entities). Encode and release one entity at a time.

- [new] **A browser that leaves before its answer is logged as a server error.** Ktor raises `CancellationException: Response was
  cancelled` while writing to a closed connection, and the catch-all (`plugins/ErrorHandling.kt`, `respondInternalError`) logs it at ERROR as
  an unhandled exception. Nobody sees a failure, but it hides real errors in the log. Log it at DEBUG, only when the connection is gone.

- [new] **Import still does some O(workspace) work per document.** 2.69.0 removed the whole-blueprint loads from every entity write.
  Measured 2026-12-19 (`probe:ontology`, one run per path, 9,990 documents): 47 s instead of 6 min 49 s, and 4.1 ms per document
  in the first 1,000 entities against 5.1 ms between 5,000 and 10,000 (before: 9.2 and 57.2). What is left per document: one scan of the
  active rows for the caps' counts and byte sum, every blueprint definition read and decoded (`loadActiveBlueprints`), and a rename's scan of
  its referrer blueprints; a public create on a blueprint with an inbound aggregation still loads its source rows whole. Candidates only if
  it ever matters: a counter row for the caps (a migration) and a definitions cache keyed by the ontology revision.

- [new] **Aggregation pages still load their source blueprints whole.** Since 2.60.0 a list page or a
  GET fetches only the rows its answer consults, but an aggregation that can look inbound (no
  `pathFilter`, or an entry starting at its own target) asks "who points at this entity", which has no
  identity to ask by: its source blueprints (`inboundAggregationBlueprints`) are loaded whole and
  admitted up front. A `system` page with `service_count` still reads every `service`. Options: an
  SQL inbound probe (a relations index over the JSON documents, or a `JOIN` over
  `jsonb_array_elements` of the relation values) or a relations table kept beside the documents.

- [new] **Bound hierarchy frame placement on the Entity graph's large canvas.** The F13
  experiment at 9,941 nodes mounted 1,517 Composition frames and placed one Service root about
  167 million layout pixels from the origin. With all levels on, the matched viewport changes
  exceeded the paint observation window. Profile frame separation and off-screen frame mounting,
  then repeat F13 and F14 before enabling frames above the current 300-node gate.

- [new] **A workspace with no `hierarchyRelations` lays "Show everything" out as one column.** The
  tree-only layout (2.51.0) sends dagre only the selected hierarchy's edges; with none, every entity
  is a root and the canvas is a single tall column. Fall back to a cheap grid/blueprint-banded
  placement, or to a bounded subset of relation edges.

- [new] **The Inherited team filter costs up to 6x a plain list.** B4 workload-by-squad against B1
  workload at the same rung. Precompute effective teams per ontology revision, or index them. Since 2.60.0
  the page itself is narrowed; what remains of the 6x is the filter's whole-candidate-blueprint prologue
  (`inheritedTeamMatches`), which a generation-held effective-team map would replace.

- [new] **Memory headroom at 10,000 entities.** VmHWM peaked at 456–471 MiB of 512 (89–92%) from
  5,000 entities, heap 214 of 256 MiB; no OOM kill. Revisit the container limit or the per-read
  reservations together with the read-line item above.

- [new] **The jq pool queued under rich payloads.** `jq.queued` peaked at 4 at 1,000 rich
  entities (R2), with no value missing; the typical runs never queued. Watch it in telemetry before
  sizing the pool or caching a calculation per entity revision.

- [new] **Upgrade r2dbc-postgresql to 1.1.4.RELEASE once it is on Maven Central.** The rare 500s
  under 20 in flight are a driver race, captured 2026-12-14 by the probe's 500 capture (rich 10k, one
  B3 `q=gateway` list at K=20): `ResponseQueueException: Response queue is full` (SQLSTATE 08006,
  pgjdbc/r2dbc-postgresql#761) when a result longer than one 256-message batch is consumed off the
  event loop under CPU contention, which fails every conversation on that connection; #759 then
  leaves the backend `idle in transaction` until the 300 s timeout. Both are fixed for 1.1.4.RELEASE
  (release tracked by #767; 1.1.3 is the newest on Central). Bump it with the lockfiles and
  verification metadata regenerated together (`.claude/docs/dependency-reproducibility.md`), keep the
  reactor-netty/Netty pin, and re-run rich 10k. Until then, options needing a decision: a one-shot
  retry of read-only transactions on that cause chain. Since 2.60.0 the entity list and read no longer stream
  whole target blueprints (a 20-row `service` page was 5,608 rows / 8.75 MB), which shrinks the exposure of
  the race but does not remove it: the Entity graph, Errors and an inbound-aggregation page still read
  long results.