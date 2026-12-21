# Configuration by environment variable

What an operator can set beyond the defaults, by area. `server/src/main/resources/application.yaml` maps every variable
to its key and default; a new variable gets its line here, and its rule in the document each entry names.

## Database connections

- Database connections go through one bounded R2DBC pool (`postgres.pool.*` in `application.yaml`:
  `POSTGRES_POOL_MAX_SIZE` 20, `POSTGRES_POOL_INITIAL_SIZE`, `POSTGRES_POOL_MAX_ACQUIRE_SECONDS`,
  `POSTGRES_POOL_MAX_IDLE_SECONDS`, `POSTGRES_POOL_MAX_LIFE_SECONDS` 1800,
  `POSTGRES_POOL_IDLE_IN_TRANSACTION_TIMEOUT_SECONDS` 300; the hung-database bounds
  `POSTGRES_POOL_MAX_VALIDATION_SECONDS` 5 and `POSTGRES_POOL_MAX_CREATE_SECONDS` 10; and, one level up under
  `postgres.*` (not `postgres.pool.*`), `POSTGRES_CONNECT_TIMEOUT_SECONDS` 10 (`postgres.connectTimeoutSeconds`) and
  `POSTGRES_STATEMENT_TIMEOUT_SECONDS` 30 (`postgres.statementTimeoutSeconds`) and `POSTGRES_RESPONSE_TIMEOUT_SECONDS`
  45 (`postgres.responseTimeoutSeconds`, 0 = off; boot-checked against the statement timeout); and
  `POSTGRES_PREPARED_STATEMENT_CACHE_QUERIES` 1024 (`postgres.preparedStatementCacheQueries`, 0..10000, 0 = no cache;
  the driver's per-connection LRU of named prepared statements, unbounded by default in the driver); Flyway's boot
  connect retries `POSTGRES_CONNECT_RETRIES` 10 times (`postgres.connectRetries`, 0..15) so a fresh Kubernetes deploy
  waits for PostgreSQL instead of crash-looping — a wrong database password also waits ~63 s before failing; every
  connection tagged `application_name = toadie`) — see `.claude/docs/persistence.md` "Connection pool", "Prepared
  statements", "Response deadline: every exchange below the pool" and "Cold start: Flyway waits for PostgreSQL".

## Entity versions

- Entity versions (2.70.0, V64): every entity write that changes a stored field also stores the whole entity as a new
  version, in the same transaction; `ENTITY_VERSIONS_KEPT` (`entityVersions.kept`, default 50, 2..100, anything else
  refuses to start) is how many of an entity's newest versions stay — `.claude/docs/persistence.md` "Entity versions".

## History and conformance results kept

- `HISTORY_ENTRIES_KEPT` (`history.kept`, 2.88.0, default 200, 50..10000, anything else refuses to start naming the key): how many of
  an entity's newest History entries and of a Backstage file's newest history entries stay — one setting for both. The record's
  creation entry (`CREATED`) and, for an entity, any entry a stored version points to are never removed.
  Each write reads about this many index entries of its own owner, so raising it toward 10,000 makes every entity write (and a bulk
  change, per entity) proportionally more expensive.
- `CONFORMANCE_RESULTS_KEPT` (`conformance.resultsKept`, default 50, 10..1000, anything else refuses to start naming the key): how
  many of a conformance record's newest results stay, per source (manual attestations and automated runner results counted
  separately); the newest result of every check id, verdict and reporter also stays, so no status changes.
- Each write trims its own record in its own transaction; a LOWERED value applies per record at its next write (nothing is swept at
  boot, a record never written again keeps its rows) and a raised one restores nothing. One INFO line at boot names both values —
  `.claude/docs/persistence.md` "Event logs and conformance results keep the newest N" (with the one-off SQL to reclaim at once).

## Limit on heavy reads

- `HEAVY_READ_RATE_LIMIT_PER_MINUTE` (`security.rateLimit.heavyReadsPerMinute`): how many whole-workspace reads (graph,
  Errors, exports) one user may start a minute; blank is 120 in production and 100,000 in development, below 1 refuses to
  start — `.claude/docs/security.md` "Per-user bucket on the heavy reads".

## Telemetry

- Telemetry environment: `TELEMETRY_ENABLED`, `TELEMETRY_SAMPLE_INTERVAL_SECONDS`, `TELEMETRY_STORAGE_INTERVAL_SECONDS`,
  `METRICS_REPORT_INTERVAL_SECONDS` (defaults, bounds and the build args: `.claude/docs/observability.md`
  "Observability" and "Telemetry").

## Source host tokens and provider checks

- Source host tokens are OFF by default: `SOURCE_GITHUB_TOKEN` and `SOURCE_GITLAB_TOKENS` (`gitlab.com=<token>`) — an
  optional read-only token each for github.com and gitlab.com, so Toadie can read files and last-commit facts in the
  private repositories the token can read and the provider's larger request allowance applies; every signed-in user can
  then read any file the token can read, so create it read-only and limited to the catalog repositories. A malformed
  value refuses to start (the key is named, never the value). Rule, minimal scopes and enforcement:
  `.claude/docs/security.md` "Source host tokens". `SOURCE_CHECKS_ENABLED=false` (2.67.0, default `true`, anything but
  true/false refuses to start) is the operator switch that stops every provider last-commit lookup (the Source locations
  checks and the fetch-time lookup), whatever tokens are set; content fetches still work.

## SSO sign-in

- SSO (OIDC) sign-in is OFF by default: `SSO_ENABLED=true` plus `SSO_ISSUER`, `SSO_CLIENT_ID`, `SSO_CLIENT_SECRET` (and
  `SSO_REDIRECT_URI`, or `MAIL_APP_URL`; optional `SSO_LABEL`, `SSO_SCOPES`, `SSO_ALLOWED_EMAIL_DOMAINS`,
  `SSO_POST_LOGOUT_REDIRECT_URI`); the app refuses to start on an incomplete or (in production) non-https configuration
  — see `.claude/docs/security.md` "SSO login (OIDC)".

## ADR conformance

- ADR conformance is OFF by default: `CONFORMANCE_ENABLED=true` (plus `INTEGRATION_ENABLED=true`; compose passes the
  flag through), tuned by `CONFORMANCE_RECONCILE_INTERVAL_SECONDS` (900), `CONFORMANCE_MAX_SCOPE` (5000),
  `CONFORMANCE_MAX_RULES` (1000), `CONFORMANCE_ATTESTATIONS_PER_MINUTE` (30, per user; the re-check request shares it),
  `CONFORMANCE_REPOSITORY_PROPERTY` (`repository`; the entity property a runner's repository address is matched
  against), `CONFORMANCE_RESULT_ROWS_PER_MINUTE` (1200, 200..24000, per `report` key) and
  `CONFORMANCE_RESULT_ROWS_PER_DAY` (20000, 1000..1000000, never below the minute value) — bounds and behaviour:
  `.claude/docs/conformance.md` "Enabling it". The e2e workflow sets it on its stack.

## Entity read switches and their exit rule

- Two switches keep the earlier whole-workspace reads alive beside the newer ones; both default to `true`, anything but
  true/false refuses to start: `ENTITY_SHARED_WORKSPACE` (`entityRead.sharedWorkspace`, 2.49.0) and `ENTITY_NARROW_READS`
  (`entityRead.narrowReads`, 2.60.0, also an entity write's validation read since 2.69.0). What each does:
  `.claude/docs/security.md` "A shared read holds only its own working set, beside the generation it leased" and "A page
  or single read fetches only the rows its answer consults". Neither is meant to stay; the rule below says when each goes.
- **`ENTITY_NARROW_READS`.** Applies when: someone proposes deleting the `false` branch. Requirement: it goes once the
  narrowed list, read and write have been the only paths in use for a full release cycle (no stack sets it `false`; the
  abandon counters, `NarrowReads.abandons`, show only the bound-driven fallbacks) and the seven test classes that use it
  as the 2.59.0/2.68.0 comparison twin (`EntityNarrowReadParityTest`, `EntityNarrowReadBudgetTest`, `EntityWriteParityTest`,
  `EntityWriteCapsTest`, `EntityWriteStatementsTest`, `EntitySourceListTest`, `SharedWorkspaceReadTest`'s boot case) are
  re-pointed: the read twin becomes a `NarrowReadLimits` set so low that every read abandons to the whole path, and the
  write twin, which has no other home, is retired with its test. What goes with it: `readNarrowReadsSwitch`, the key in
  `application.yaml`, `EntityReadSettings.narrowReads`, `NarrowReads.enabled` and its branches (`createStored`'s import
  create, `checkCaps`/`checkCapsOneByOne`, `judgeByIdentity`, `withNarrowFallback`'s first line; about 20 lines). What
  stays: the whole-read path itself (`loadReadSet`), because `withNarrowFallback` abandons to it whenever a bound is
  crossed, so it is the mandatory fallback and not removable with the switch. Reference: `entities/EntityNarrowRead.kt`.
  Enforcement: manual review. Exception: none.
- **`ENTITY_SHARED_WORKSPACE`.** Applies when: someone proposes deleting the `false` branch or flipping the test default.
  Requirement: `entityRead.sharedWorkspace=false` is the default of every test application
  (`TestEnvironment.kt`; `EntityReadSettings.sharedWorkspace` defaults to `false`), the suites that need the shared
  path opt in. Since 2.83.0 the GraphQL and MCP `errors` read is shared too (`readErrorReport`, its per-request
  ontology budget charged what the unshared decode would), so the switch can go once the
  suites that rely on the unshared default (the 2.48.0 budget suites `EntityReadBudgetTest`, `EntityReadLineTest`,
  `EntityResponseBodyTest`, `EntityReadWaitTest`, `QueryReadsTest`; `.claude/docs/testing.md`) are rewritten for the shared
  path. What goes with it: `readSharedWorkspaceSwitch`, the key in
  `application.yaml`, `EntityReadSettings.sharedWorkspace`, the nullable `EntityService.sharedWorkspace` with every
  `sharedWorkspace ?:` fallback (`sharedOrUnshared`, `errorCheckOutcomes`, `EntityScopeRead.kt`) and the unshared
  admission arithmetic `.claude/docs/security.md` pins. Reference: `entities/EntitySharedRead.kt`. Enforcement: manual
  review. Exception: none.
