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

- [new] **Measure Entity matrix interactions on dense ontologies.** Add a browser scenario to
  the capacity probe for a blueprint with many relations and overlapping descendant scopes.
  At the 10,000-entity rung, measure initial render, hierarchy changes, relation filters,
  axis paging, and opening and paging large dependency groups. The deep-hierarchy regression
  verifies counts and traversal at that size. The matrix browser journey covers grouped headers,
  disclosures, and viewport fit on a 16-by-16 window.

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

- [new] **Bulk change over more than 200 entities.** 2.38.0 caps one bulk change at 200
  entities in one request (the import's cap) and disables Confirm above it. Larger selections would
  need client-side chunking into 200-entity requests with progress and partial-failure reporting.

- [new] **Raise the `$rules`/`$violations` cap.** 2.42.0 refuses a query reading either field when
  the workspace holds more than 100,000 current records across ACTIVE rules (a
  `WORKSPACE_TOO_LARGE` diagnostic), because the facts are loaded whole for every record. Either
  narrow the read to the rule keys the query names (a pure AST walk already finds the `IN`
  operands) or stream the facts instead of holding them, and measure the ledger charge and the
  statement time at the new ceiling before raising it.

- [new] **A row-count series for `conformance_records` in telemetry.** `telemetry/StorageCollectors.kt`
  counts `conformance_results` only; since 2.42.1 the records table is bounded by rules x entities
  plus the evidence-bearing rows, and a series would show whether that holds in practice.

- [new] **Answer a bound `report` key's out-of-reach rows uniformly.** Since 2.45.0 a key bound to its
  check ids is refused for any other check id, but a row naming its OWN check id against any rule key
  is still judged `UNKNOWN_RULE`, `UNKNOWN_ENTITY` or `NOT_IN_SCOPE` before `MODE_MISMATCH`, so the key
  can still learn which rules exist and which entities are in their scope (accepted risk in
  `.claude/docs/security.md`). Judge `MODE_MISMATCH` (the check id against the rule's effective one)
  first, or answer every row outside the key's own rules with one status; a contract change request.

- [new] **Cap saved entity queries per user.** Nothing limits how many PUBLIC saved queries one user
  can create, and since 2.5.0 the Port Errors report loads, parses and validates every saved query its
  caller can see on every request (it never evaluates them; only the ten ADMIN-marked checks of 2.46.0
  are evaluated). A per-user cap on active saved queries would bound that work (2.46.0 security audit, L10).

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

## Capacity (2026-12-04 load test)

Measured with the capacity probe (`e2e/README.md`, "Capacity probe") on owned stacks at 512 MiB,
up to the 10,000-entity cap: typical payloads (~517 B per entity), rich (~1.1 KB), conformance
on, 2 CPUs, and sources none and all. Each item quotes the probe figure that confirmed it.

- [new] **Team-filtered reads decode their own workspace.** Since 2.49.0 the Entity graph, Errors
  report, queries and scope reads share one decoded workspace per ontology revision, but a `team`
  filter (graph and Errors) still takes the 2.48.0 path: its Inherited-ownership prologue is a
  database read with database-side case folding. Match it in memory over the shared generation
  (a folded team map built with it, parity-tested against the SQL predicate).

- [new] **Entity findings are computed per read.** The shared workspace keeps relations and team
  decoded, but every Errors read and graph read still decodes each entity's properties to count its
  findings (about 17.7 MiB of short-lived garbage per typical 10,000-entity Errors read). Compute
  findings once per revision and keep them with the generation.

- [new] **List and read lookups load their targets from the database.** The entity list and read
  resolve relation targets with their own queries; serve them from the shared workspace when one
  is held.

- [new] **GraphQL and MCP `errors` read their own workspace.** They stay on the 2.48.0 path because
  their per-request document budget charges blueprint definitions and findings; move them onto the
  shared workspace with the same budget verdicts.

- [new] **The cached unfiltered graph body is gzipped per request.** The Compression plugin
  compresses the ~7.3 MiB body (10,000 entities) on every response; keep a gzip variant beside it.

- [new] **Stream the conversion export entity by entity.** Since 2.47.0 the Entity graph, the Errors
  report and property-free queries are admitted at 3x the workspace, but the conversion export keeps
  every exported row's properties and stays at 8x: it is refused above ~8 MiB of exported rows
  (probe cell B13, rich payloads from ~7,300 entities). Encode and release one entity at a time.

- [new] **Let the catalog graph, Errors and export wait like the entity reads.** The Backstage-world
  whole-workspace reads (`catalog/CatalogFileService.kt`) keep refusing at once when the ledger is
  full; once the entity reads wait (2.48.0), give the catalog reads the same bounded wait.

- [new] **Import gets slower per document as the workspace grows.** 9.3 ms per document at ~500
  entities, 57 ms at ~8,700 (6.2x; services 7.2x), 17 documents/s at 10,000, about six minutes
  for a full load. Profile the planner and the per-document re-reads; batch the existence checks.

- [new] **List and single-GET cost grows with the blueprint, not the page.** B1 service K=1 p95
  went from 34 ms (998 entities) to 174 ms (9,941), 707 ms at 20 in flight, and B7 all-100 to 2.8 s
  at 20 in flight. Load only the rows a page or a GET needs (relation targets by id).

- [new] **The Graph page's "Show everything" keeps its full compound layout.** 2.51.0 lays the
  Entity graph's Show everything out as the hierarchy tree alone (one cluster, hierarchy edges) and
  shows a "too large to lay out" message if even that fails; the Backstage Graph page still sends
  dagre its namespace clusters and every edge, and only gets the generic failure Alert. Apply the
  same tree-only layout (containment edges, one cluster) and message there.

- [new] **Evaluate hierarchy frames on the Entity graph's large canvas.** Show everything above
  300 drawn nodes uses the tree-only layout, including after Zoom to level. Measure virtualized
  frame rendering on the capacity probe's deep and wide hierarchies with all frame levels visible
  and with one level selected. Track frame count, worker time, and pan and zoom responsiveness
  before extending frames to this view.

- [new] **A workspace with no `hierarchyRelations` lays "Show everything" out as one column.** The
  tree-only layout (2.51.0) sends dagre only the selected hierarchy's edges; with none, every entity
  is a root and the canvas is a single tall column. Fall back to a cheap grid/blueprint-banded
  placement, or to a bounded subset of relation edges.

- [new] **The Inherited team filter costs up to 6x a plain list.** B4 workload-by-squad against B1
  workload at the same rung. Precompute effective teams per ontology revision, or index them.

- [new] **Memory headroom at 10,000 entities.** VmHWM peaked at 456–471 MiB of 512 (89–92%) from
  5,000 entities, heap 214 of 256 MiB; no OOM kill. Revisit the container limit or the per-read
  reservations together with the read-line item above.

- [new] **The jq pool queued under rich payloads.** `jq.queued` peaked at 4 at 1,000 rich
  entities (R2), with no value missing; the typical runs never queued. Watch it in telemetry before
  sizing the pool or caching a calculation per entity revision.

- [new] **Reproduce the rare HTTP 500s under 20 in flight.** At 2,500 entities and 20 in flight one
  B6 hub-service GET answered 500 with nothing in the app log (2.46.0). The 2.49.0 RC's rich 10k run
  (2026-12-04, PR #251 comment) had two more, both on unshared readers: one B3 `q=gateway` list of
  106 (before any shared generation existed) and one B13 export of 221 (the rest the expected 400).
  A `--keep` rerun and 6,000 mixed requests at 20 in flight (half under an entity rewrite every
  0.5 s, 99 generation builds) gave none. The probe removes its stack before anyone reads the app
  log and its log scan does not count "Unhandled exception" lines: count them (and keep the first
  stack trace) in the probe's `logs` summary, then re-run rich 10k until one is captured.

## Housekeeping

- [new] **The runner-key discount e2e test fails on a reused stack.** `conformance-runner.spec.ts`
  "an administrator discounts a runner key's results…" looks for its fresh `report` key on the first
  page of `/integration-clients` (20 rows). On a stack that kept earlier runs' clients (125 on
  `toadie-check`, 2026-12-05) the key can land on page 2 and the row is not found (1 of 3 repeats).
  The test deletes its own clients; the others were left by other specs and runs. Filter the list
  by the key's name (or page to it) instead of relying on page 1.

- [new] **Bound r2dbc-postgresql's prepared-statement cache (`preparedStatementCacheQueries`, default
  unbounded).** Every request-shaped SQL text stays cached as a named prepared statement per pooled
  connection for its whole life (30 minutes), so the quantization rule (`infra/db/MultiRowInsert.kt`,
  `foldIdentities`' one text) is the only guard against a caller minting one cached statement per
  size. Set a bound in `infra/db/Database.kt` and measure the re-prepare cost before shipping it.
  The conformance `IN (?,…)` statements vary in text with the list size: the worst case is
  `latestHeadsOf`/`latestRunnerHeadsOf` (up to `maxRules` texts each), then the page-bounded `inList`
  reads (at most 100) and the 1000-chunk remainders; quantise them as `foldIdentities` was.
