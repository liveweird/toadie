### User mutation snapshots and administrator locks

- **Applies when:** changing user identity/role, language, disabled features, or deleting a user.
- **Requirement:** read the active target under `FOR UPDATE` and return the mutation's actual
  predecessor from the same transaction. Build audit deltas from that result after success.
  A demotion or deletion first locks active administrators in ID order, then the target;
  promotion and other writes lock only their target. Decide last-admin protection by whether
  a locked **other** administrator survives, not a count that assumes the target was already
  an administrator in the earlier snapshot. Feature writers share the user-row lock.
- **Reference:** `users/UserService.kt`, `users/UserRoutes.kt`.
- **Enforcement:** `UserAuditConcurrencyTest`, `UserRoutesTest`, `FeatureFlagsTest`, `AuditTest`.
- **Exception:** test-only fixture writes may bypass these paths; production callers may not.

### Persistence

PostgreSQL is the only database. Connection settings come from the `postgres:` block in `application.yaml`
(env-overridable via `POSTGRES_JDBC_URL`, `POSTGRES_R2DBC_URL`, `POSTGRES_USER`, `POSTGRES_PASSWORD`); defaults match
the `docker compose up postgres` service (host port **5433** — Lettuce may occupy 5432 on the same machine; in-network
consumers use `postgres:5432`). There is one persistence stack:

- **Flyway** (`infra/db/Flyway.kt`) — runs schema migrations from `server/src/main/resources/db/migration/` at startup
  via the Java API, opening a short-lived JDBC connection that retries a refused connect while PostgreSQL starts ("Cold
  start: Flyway waits for PostgreSQL" below). Migrations are the single source of truth for schema; do not call
  `SchemaUtils.create` anywhere. **An applied migration's bytes are immutable — comments included**: Flyway validates
  stored checksums at startup, so any edit to an existing `V*.sql` makes every long-lived database refuse to boot (a
  failure no fresh-container CI run can see). `MigrationChecksumTest` pins every file's checksum; a new migration adds
  one manifest line, and a red pin means REVERT the edit (clarifications go into this doc), never update the pinned
  value.
- **Exposed + R2DBC** (`infra/db/Database.kt` + the feature services) — runtime DB access. `Database.kt` connects the
  `R2dbcDatabase` and is the composition root: it constructs the services and publishes them into
  `Application.attributes` (`UserServiceKey`, `GraphLayoutServiceKey`, `EntityGraphLayoutServiceKey`,
  `TokenBlocklistServiceKey`, `CatalogFileServiceKey`, `CatalogFileEventServiceKey`, `DictionaryServiceKey`,
  `LabelServiceKey`, `AnnotationKeyServiceKey`, `TagCategoryServiceKey`, `EntityTypesServiceKey`, `LensServiceKey`,
  `BlueprintServiceKey`, `ConversionMappingServiceKey`, `ConversionExportServiceKey`, `EntityServiceKey`,
  `SavedEntityQueryServiceKey`, `IntegrationClientServiceKey`, `AuthSessionServiceKey`, `PasswordResetServiceKey`) plus
  `DatabaseKey` (the `R2dbcDatabase` itself); each service itself lives next to the feature it serves
  (`users/UserService.kt`, `users/GraphLayoutService.kt` — the second `EntityGraphLayoutServiceKey` instance is the SAME
  class over a second table, see V30 below —, `auth/TokenBlocklistService.kt`, `catalog/CatalogFileService.kt`,
  `catalog/CatalogFileEventService.kt`, `dictionaries/DictionaryService.kt`, `labels/LabelService.kt`,
  `annotations/AnnotationKeyService.kt`, `tags/TagCategoryService.kt`, `types/EntityTypesService.kt`,
  `lenses/LensService.kt`, `blueprints/BlueprintService.kt`, `conversion/ConversionMappingService.kt`,
  `conversion/ConversionExportService.kt`, `entities/EntityService.kt`, `entityquery/SavedEntityQueryService.kt`,
  `integration/IntegrationClientService.kt`, `auth/AuthSessionService.kt`, `auth/PasswordResetService.kt`). The Exposed
  table `object`s (e.g. `UserService.Users`, nested inside their service) are used for queries only, not DDL. Ids are
  `UIntIdTable` — unsigned end-to-end (the spec declares `minimum: 0`, and `ErrorHandling.kt` 400s negative path
  segments before kotlinx's `UInt` decoding can silently wrap them); one wrinkle: V1 created `users.id` as `BIGSERIAL`
  (64-bit in SQL, 32-bit everywhere above it) while V5 uses `SERIAL` — harmless at this scale, documented so nobody
  "fixes" one to match the other without a migration.

The `org.postgresql:postgresql` JDBC driver is on the classpath solely for Flyway; runtime queries go through R2DBC.

### Connection pool

- **Applies when:** touching `infra/db/Database.kt`'s connect call, the `postgres.pool.*`
  configuration, or reasoning about how many PostgreSQL backends one Toadie instance can hold.
- **Requirement:** Exposed connects through ONE bounded `io.r2dbc:r2dbc-pool` `ConnectionPool`
  (2.11.1) wrapping the plain PostgreSQL R2DBC factory — never a raw `r2dbc:postgresql://`
  connect, which opens one backend per `suspendTransaction` with nothing capping concurrency
  (measured 2026-09-20 on the compose stack: 120 parallel graph reads → 81 concurrent backends
  against PostgreSQL's default `max_connections = 100`). Bounds come from `application.yaml`'s
  `postgres.pool` block, each boot-validated (startup fails outside the range, the
  `security.passwordReset.tokenTtlSeconds` idiom): `maxSize` (`POSTGRES_POOL_MAX_SIZE`, default
  20, 1..1000), `initialSize` (`POSTGRES_POOL_INITIAL_SIZE`, default 2, 0..maxSize),
  `maxAcquireTimeSeconds` (`POSTGRES_POOL_MAX_ACQUIRE_SECONDS`, default 10, 1..600) and
  `maxIdleTimeSeconds` (`POSTGRES_POOL_MAX_IDLE_SECONDS`, default 600, 1..86400) and
  `maxLifeTimeSeconds` (`POSTGRES_POOL_MAX_LIFE_SECONDS`, default 1800, 1..86400 — a connection is not
  reused past it). Every pooled connection carries `application_name = toadie` (`postgres.pool.applicationName`), so operators
  count this instance's backends with `SELECT count(*) FROM pg_stat_activity WHERE
  application_name = 'toadie'`. Size it as `maxSize × replicas + 1` (Flyway's short-lived JDBC
  connection) well under the server's `max_connections`. A caller that waits past the acquire
  deadline fails with the pool's timeout exception, which `plugins/ErrorHandling.kt`'s catch-all
  renders as a logged `500` — deliberately NOT a new declared status, since the OpenAPI
  conformance gate would need it on every operation. The pool is disposed on
  `ApplicationStopped`, so every `testApplication` the suite boots releases its connections.
  Exposed's `R2dbcDatabase.connect(connectionFactory, databaseConfig)` derives the dialect from
  `databaseConfig.connectionFactoryOptions` alone, so the parsed options (still `driver=postgresql`)
  are threaded into the config unchanged while traffic goes through the pool. The same config pins
  `defaultMaxAttempts = 1`: Exposed would otherwise retry ANY `R2dbcException` three times, and the
  pool's acquire timeout is one — a saturated pool would cost 3 × the acquire budget per request
  and re-enter the acquire queue each time; Toadie's writes serialize on table locks, never on
  serialization failures, so no code path relied on the retry.
- **Reference:** `infra/db/Database.kt` (`connectPooled`, `readPoolBounds`), `application.yaml`
  `postgres.pool`.
- **Enforcement:** `ConnectionPoolTest` — concurrent transactions never exceed `maxSize` in
  `pg_stat_activity`, a saturated pool times out an acquire instead of hanging, the pool releases
  every connection when the application stops, out-of-range bounds fail startup, and a connection
  older than `maxLifeTimeSeconds` is replaced (a different backend pid), and an idle one past it is closed by the background
  sweep alone, with no further acquire. The hung-database bounds below add their own cases to the
  same class.
- **Exception:** none beyond the one in "A hung database is bounded" (Exception (ii)): every acquire
  validates with a bounded round trip (`ValidationDepth.REMOTE`), so a single connection killed
  server-side between uses (restart, failover, an idle killer or proxy) is replaced at acquire instead
  of being handed to a request; after a PostgreSQL restart a request whose two picks are both dead still
  fails fast until the pool has refreshed. No connection is reused past `maxLifeTimeSeconds` either; an expired idle one
  is closed by the background sweep within a minute. r2dbc-pool 1.0.2 (verified from its bytecode)
  evaluates the idle/lifetime eviction predicate on acquire and release, and also in a background
  sweep whose `backgroundEvictionInterval` defaults to `maxIdleTime`; `Database.kt` pins that sweep
  to `min(60 s, maxIdle, maxLife)` so an expired idle connection is released promptly. Lettuce
  ported the pool in v3.16.1 and added the hung-database bounds in v4.7.1; 2.20.2 ports them
  back.

### Prepared statements

- **Applies when:** touching `postgres.preparedStatementCacheQueries` or the `PREPARED_STATEMENT_CACHE_QUERIES` option in
  `infra/db/Database.kt`, upgrading r2dbc-postgresql, or writing any statement whose SQL TEXT varies with the request (an `IN (?, ...)`
  list, a multi-row `VALUES`, a spliced column list).
- **Requirement:** r2dbc-postgresql 1.1.4 (verified from its bytecode: `StatementCache.fromPreparedStatementCacheQueries`) keeps every
  parametrised statement's SQL text, keyed with its parameter types, as a NAMED server-side prepared statement per physical connection
  (`S_<n>`; a statement with no parameter runs as a simple query and is never cached). Its default `-1` is UNBOUNDED (an
  `IndefiniteStatementCache`), `0` disables the cache, and `N > 0` is a `BoundedStatementCache`: an access-ordered `LinkedHashMap`
  (an LRU) that sends `Close` for the eldest statement as soon as it holds more than N. Toadie always sets the bound:
  `postgres.preparedStatementCacheQueries` (`POSTGRES_PREPARED_STATEMENT_CACHE_QUERIES`, default 1024, boot-validated
  `0..10000`; `0` = no cache; the driver's `-1` is not offered; the configured value wins over a `?preparedStatementCacheQueries=` in
  the R2DBC URL). It is per POOLED CONNECTION, so the server holds at most `maxSize x bound` statements. Two rules keep the bound from
  mattering: (1) a statement's text must not depend on the request's SIZE except through a quantized shape: multi-row inserts use
  power-of-two chunks (`chunkSizes`, `MultiRowInsert.kt`), the identity fold is one JSON parameter (`foldIdentities`),
  the narrow read's identity probe is one JSON parameter too (`ENTITY_IDENTITY_PROBE_SQL`, 2.60.0;
  `NarrowEntityIndexTest` pins that its text never depends on the number of identities), and an `IN` list is
  padded to a power-of-two size by repeating its LAST element (`quantizedForInList`, `infra/db/InListQuantization.kt`; a full
  `IN_CHUNK` of 1000 keeps its size as the top bucket), so a list of any size from 1 to 1000 is at most eleven texts (1, 2, 4, ... 512, 1000).
  The conformance package does this at every `IN` it builds (the head reads `latestHeadsOf`/`latestRunnerHeadsOf`/`markedRunnerHeadsOf`,
  the report write's chunks, the reconciler's, the repository index's, the page-bounded reads, and the rule ids of a query that names
  its rules — `ConformanceQueryFacts`'s `rule_id IN (…)` in its membership read, its bounded count and its status statement, at most
  one text per bucket up to the number of ACTIVE rules, `maxRules` at the most); other packages' `inList` over a
  request- or workspace-sized list (the sites named under "Why" below, the user feature lookups) are not padded and rely on the bound. (2) The default must
  exceed the distinct parametrised texts a connection sees in steady state, so normal traffic never evicts.
  **Measured cost of an eviction** (2026-12-14, PostgreSQL 18 in a local container, one connection, two statements alternating, 7 rounds of
  1500 executions, median): a cached execution of the conformance newest-attestation read took 778 us, with the cache bound to 1 (every
  execution Parse + Bind + Execute + the eldest's Close) 1114 us (+0.34 ms), with the cache off 1500 us (+0.72 ms); a wide
  entities x blueprints page read 639, 894 (+0.26 ms) and 1119 us (+0.48 ms). A trivial `SELECT $1 + 1` is round-trip noise at this scale. So an
  eviction costs about one extra round-trip-sized planning step (roughly 0.3 ms here, more with a remote database), paid only by a statement
  that fell out of the cache: a miss is cheap, an unbounded cache's cost is memory that grows with the number of distinct texts for the connection's
  30-minute life.
  **Why 1024** (census 2026-12-14: the whole `:server:test` suite, every route and filter permutation plus its fixtures, ran with the driver's
  `QUERY` logger collected): 697 distinct parametrised SQL texts (576 once IN-list and multi-row sizes are folded together; the rest vary by
  the entity list/graph filter combination and by the number of bound filters), and the padded `IN` families show only power-of-two sizes
  (`conformance_repositories ... IN` appears at 1, 2, 4, 8 parameters). That is the UNION over all connections of a whole suite; one pooled
  connection in production sees a subset, so 1024 (about 1.5x the union) is expected not to evict in normal traffic. The
  census is a test suite's, not a production workload's, and
  it cannot show the lists sized by WORKSPACE data rather than by the request, which are NOT padded and so can mint many texts in a large
  workspace: `entities/EntityService.kt` (~857 and ~897, the
  blueprint-id lists), `entities/EntityMergeRead.kt` (~64), `entities/EntityErrors.kt` (~340) and `catalog/CatalogFileService.kt` (~582-585, the
  identity lists). Under the bound they can churn the LRU, each miss costing about 0.3 ms (benign: a re-prepare, never an error); padding them
  is a possible follow-up. The bound is a ceiling on server memory (`maxSize x 1024` statements at the very most; not
  measured), where the driver's default had none. Lower it only knowing the re-prepare cost above.
- **Reference:** `infra/db/Database.kt` (`readPoolBounds`, `connectPooled`), `infra/db/InListQuantization.kt`,
  `infra/db/MultiRowInsert.kt` (`chunkSizes`), `conformance/ConformanceEnforcement.kt` (`foldIdentities`), `application.yaml`
  `postgres.preparedStatementCacheQueries`.
- **Enforcement:** `PreparedStatementCacheTest` (on a one-connection pool, `pg_prepared_statements` never exceeds the bound after more
  distinct texts than it, the eldest is the one evicted, `0` leaves nothing prepared, the shipped default keeps 100 distinct texts, an
  out-of-range value fails startup); `InListQuantizationTest` (the bucket sizes, the cap, the Exposed `IN` text count for every size 1..1000
  is at most eleven, a padded list matches exactly the rows the unpadded one does); `ConformanceLatestHeadTest` (the head reads answer
  identically at every bucket boundary and wherever the real ids sit, and the text count of the shared predicate). A NEW request-sized
  `IN` in the conformance package is reviewed manually against rule (1).
- **Exception:** pad ONLY a membership test (`IN`, `= ANY`): a repeated value would be counted twice in a `VALUES` join, a `UNNEST` or an
  aggregate, so those keep their exact size (and are quantized by chunking or one JSON parameter instead).

### Cold start: Flyway waits for PostgreSQL

- **Applies when:** touching `infra/db/Flyway.kt`, `postgres.connectRetries`, the boot order of
  `application.yaml`'s modules, `ktor.application.startupTimeoutMillis`, or the app's
  `startupProbe` in `k8s/app-deployment.yaml`. This section is the one home of the numbers below;
  every other file points here.
- **Requirement:** Flyway is the first database contact at boot, so it retries its JDBC connect
  (`postgres.connectRetries` / `POSTGRES_CONNECT_RETRIES`, default 10, boot-validated 0..15; waits
  double 1, 2, 4, 8 s and stay capped at 8 s, `CONNECT_RETRY_MAX_INTERVAL_SECONDS`) instead of
  failing on the first refused connection and crash-looping the pod until PostgreSQL has
  initialised its volume (the 2026-10-25 OrbStack smoke on an empty namespace restarted the app
  twice). The sleeps total 63 s at 10 retries and 103 s at the maximum 15; a REFUSED connect (a
  Kubernetes Service with no ready endpoints, a port nobody listens on) costs nothing on top. After
  the retries are spent the ORIGINAL connection error is raised and the process exits as before; `0`
  restores fail-fast.
  **Ktor's startup timeout is why `ktor.application.startupTimeoutMillis` is 140 000.** Ktor wraps
  module loading in `withTimeout(startupTimeoutMillis)` (default 10 s). `migrate()` is a blocking call
  (`Thread.sleep` back-off), so the timeout cannot interrupt the wait; it fires at the next suspension
  point AFTER Flyway has returned and fails a boot whose database had in fact come up. Measured
  once through the real module chain (a database up after 8 s, so Flyway returned at about 15 s):
  with the 10 s default the boot dies with `TimeoutCancellationException`
  ("Timed out waiting for 10000 ms after 16824 ms"); with 140 000 it boots. 140 s outlasts the 103 s
  maximum wait plus boot. It is NOT a hard bound on the wait (see the Exception) and it must stay
  below the `startupProbe` (30 x 5 s = 150 s), pinned by `web/src/test/infrastructure.test.js`.
  **Flyway 13.11.1 retries EVERY `SQLException` from `getConnection`** (read from `JdbcUtils.openConnection`;
  its specific-exception short-circuit covers SQL Server / untrusted-certificate cases only), so a
  wrong password or a missing database also fails, but only after the retries are spent (63 s at the
  default) — a misconfigured Secret takes about a minute to surface instead of seconds.
- **Reference:** `infra/db/Flyway.kt` (`readFlywayConnectRetries`, `buildFlyway`), ported from Flow's
  `readFlywayConnectRetries`; `application.yaml` (`postgres.connectRetries`,
  `startupTimeoutMillis`); `k8s/app-deployment.yaml` (the `startupProbe`).
- **Enforcement:** `FlywayConnectRetriesTest` — range validation (startup refuses 16), the configured
  value reaches the Flyway `configureFlyway` builds (the `(connect retries: N)` log line), a wrong
  password is retried then fails, a REAL boot under the shipped configuration waits for a database
  that is down at Flyway's first attempt (the test drops that attempt and hands the port to the
  Testcontainer, so the boot waits one 1 s back-off instead of the 15 s of the original measurement),
  the same boot with `ktor.application.startupTimeoutMillis` cut to 500 ms fails with
  `TimeoutCancellationException` (the key is what lets a boot wait), and the shipped timeout covers
  the 103 s maximum wait + 20 s (the value is pinned, not lived through);
  `web/src/test/infrastructure.test.js` — the `startupProbe` budget exceeds `startupTimeoutMillis`.
- **Exception:** only Flyway's connect FAILURES are retried (a frozen database at boot still hangs, see
  "A hung database is bounded"). The wait is not bounded by Ktor's timeout, and an address that
  silently drops packets costs pgjdbc's default `connectTimeout` (10 s, verified in `PGProperty` of the
  locked 42.7.15) per attempt on top of the sleeps: 11 x 10 s + 63 s = 173 s at the default retries.
  The startupProbe (about 145-150 s from container start, JVM start included) then kills and restarts
  the pod mid-Flyway, exactly the pre-change behaviour for that network shape. The R2DBC pool opens
  lazily after Flyway succeeded; a database that goes away mid-run is the pool's concern.

### A hung database is bounded

- **Applies when:** touching the pool's validation/creation bounds, `defaultQueryTimeout`, the
  `postgres.connectTimeoutSeconds` / `postgres.statementTimeoutSeconds` /
  `postgres.responseTimeoutSeconds` keys, `infra/db/ResponseDeadline.kt`, any
  `queryTimeout` on a transaction, or anything that could `SET statement_timeout`.
- **Requirement:** the R2DBC driver has no socket read timeout, so a database that accepts or
  holds connections but never answers (a paused container, a network black hole, a frozen VM)
  must be bounded by the client. Against it only a CLIENT-side deadline on an exchange can fire:
  the kernel still ACKs, so TCP keepalive and the server-side timeouts cannot. `r2dbc-pool` offers
  exactly three such deadlines, and all are set, plus a fourth of Toadie's own below the pool for an
  exchange already on the wire (`postgres.responseTimeoutSeconds`, `POSTGRES_RESPONSE_TIMEOUT_SECONDS`, default 45,
  0..3600, 0 = off; "Response deadline: every exchange below the pool" below). All are boot-validated, the same
  `.also { require(..) }` idiom as the other bounds: `postgres.pool.maxValidationTimeSeconds`
  (`POSTGRES_POOL_MAX_VALIDATION_SECONDS`, default 5, 1..60) together with
  `ValidationDepth.REMOTE` (every acquire runs a `SELECT 1`; a validation timeout invalidates the
  connection; the pool returns its slot before the driver's `close()`, which is local, so a frozen
  connection costs no slot (its socket lingers until the thaw)),
  `postgres.pool.maxCreateConnectionTimeSeconds` (`POSTGRES_POOL_MAX_CREATE_SECONDS`, default 10,
  1..600; TCP connect plus startup/auth) and the existing `maxAcquireTimeSeconds`. The TCP connect
  alone is `postgres.connectTimeoutSeconds` (`POSTGRES_CONNECT_TIMEOUT_SECONDS`, default 10,
  1..600), with TCP keepalive on. PostgreSQL's `statement_timeout` is
  `postgres.statementTimeoutSeconds` (`POSTGRES_STATEMENT_TIMEOUT_SECONDS`, default 30, 0..3600,
  0 = off; boot then requires the response deadline off too), set ONLY through Exposed's `defaultQueryTimeout` (beside `defaultMaxAttempts = 1`):
  Exposed asks the driver to apply the transaction's `queryTimeout` before every statement, so a
  driver startup option or a post-allocate `SET` would be overwritten with 0 and nothing else may
  `SET statement_timeout` (the driver turns each ask into a `SET`; "Statement timeouts: the
  per-connection cache" below sends it only when the connection's value differs). It applies to
  every pooled statement, lock waits included (`LOCK TABLE`, `FOR UPDATE`); Toadie's per-document
  transaction holds are ~100 ms. A live
  server cancels a long statement itself (SQLSTATE 57014, Exposed rolls back, the connection stays
  valid). No coroutine `withTimeout` around the pool: it cannot cancel the driver handshake and
  leaves rollback/release in limbo (Lettuce dropped it in v4.5.2). The promise: a request against a
  hung database fails within about 2 x `maxAcquireTimeSeconds` (r2dbc-pool retries a timed-out
  acquire once) with the catch-all 500, and `/readyz` answers 503 within its own deadline; an exchange
  already on the wire fails within `postgres.responseTimeoutSeconds` and its slot comes back while the
  server is still frozen. Cost:
  one `SELECT 1` round trip per acquire (Lettuce measured +0.3 ms mean / +0.7 ms p95 per request).
  Flyway (its own short-lived JDBC connection: a frozen database at boot hangs until the
  startupProbe restarts the pod; only its connect FAILURES are retried, "Cold start" above) and `pg_dump` are out of scope.
  **Releasing the slot survives a cancelled coroutine, by construction.** r2dbc-pool 1.0.2's
  `PooledConnection.close()` is `validate(LOCAL)`, then, only while the connection is flagged in a
  transaction, `rollbackTransaction()`, then `ref.release()`. A subscription cancel that arrives while
  that rollback waits on a frozen server stops the chain before the release and strands the slot for
  good (reproduced against a bare pool on a frozen relay, 2026-10-25: `acquiredSize` stays 1 and the
  next acquire times out). Through Exposed 1.6.0 R2DBC that cannot happen, for two reasons read from
  the bytecode of the locked jars:
  (1) `PooledConnection.commitTransaction()` and `rollbackTransaction()` clear the `inTransaction` flag
  when they are SUBSCRIBED (`doOnSubscribe`), and Exposed always subscribes one of them before it
  closes, so `close()` skips its own rollback; what is left is `validate(LOCAL)` (a synchronous
  `Mono.fromSupplier(client::isConnected)`) and `ref.release()`, which finish during the subscription.
  (2) The close itself is not cancellable: `NonCancellable` sits on `rollbackLoggingException`, on the
  three `withContext(NonCancellable) { closeStatementsAndConnection }` calls in
  `inTopLevelSuspendTransaction` and on `R2dbcConnectionImpl.releaseConnection`. It is NOT on the
  statements or the commit (`withConnection` makes only the pool ACQUIRE non-cancellable), so cancelling
  a coroutine whose commit is on the wire to a frozen server ends the commit await at once; the rollback
  and close that follow run to the end, but Exposed 1.6.0's rollback first asks `isClosed()`, which runs
  `validate(LOCAL)` and then `validate(REMOTE)` (read from the bytecode). On a frozen server that pre-rollback
  `validate(REMOTE)` is the exchange bounded by the response deadline: it times out after `responseTimeoutSeconds`
  (the WARN says "validation") and poisons the connection, `isClosed()` then answers true and the rollback is
  skipped, and the close invalidates the connection and returns the slot, so the coroutine ends within the
  deadline even while the server is still frozen.
  Re-verify both on every Exposed or r2dbc-pool upgrade. If either stops holding, the fix is a
  `ConnectionFactory` decorator above the pool whose `Connection.close()` subscribes the pool's release
  eagerly and independently of the downstream cancel.
  As a server-side backstop for a session whose client stopped talking to it with a transaction
  open, every pooled connection also carries PostgreSQL's `idle_in_transaction_session_timeout`
  (`postgres.pool.idleInTransactionTimeoutSeconds`, `POSTGRES_POOL_IDLE_IN_TRANSACTION_TIMEOUT_SECONDS`,
  default 300, 0..86400, 0 = off), sent as a startup parameter through the driver's `options`
  (`withIdleInTransactionTimeout`; an `options=` already in the r2dbc URL wins) and never `SET`.
  Toadie's longest transaction is ~0.5 s, so 300 s is a wide margin. It ends only an IDLE session; a
  statement stuck `active` is `statement_timeout`'s job. Ported from Flow (without its
  `LeakedSocketGuard`; its `StatementTimeoutCache` is ported too, see below).
- **Reference:** `infra/db/Database.kt` (`readPoolBounds`, `connectPooled`), `application.yaml`
  `postgres`; Lettuce `infra/db/Database.kt` and its `persistence-details.md`
  (a hung database is bounded, v4.7.1).
- **Enforcement:** `ConnectionPoolTest` — a hung database (`FreezableRelay`, a TCP relay that goes
  silent) fails an authenticated request with the 500 problem body and `/readyz` with 503 within
  the bounds and heals when it answers again, a server-killed connection is replaced at acquire,
  `statementTimeoutSeconds` cancels a long statement and the server reports the configured value,
  and every bound (the idle-in-transaction one included) is range-checked at boot, the timeout
  reaches the server (`SHOW idle_in_transaction_session_timeout`: `5min` by default, `0` when off) and
  the startup-option merge keeps an operator's own value; `DatabaseHangTest` replays the incident against a
  really paused dedicated container (`.claude/docs/testing.md` "Hung-database regressions"):
  bounded 500 and `/readyz` 503, a statement already in flight when the pause lands failing with the response
  deadline, then recovery with a replaced backend, the invalidated backend
  closed and a table-locking transaction completing. The released slot is pinned by `ConnectionPoolTest`
  as an OUTCOME (a transaction cancelled while its commit is held by the frozen relay, joined WHILE FROZEN
  within the response deadline, and one cancelled inside its body, both still give a `maxSize = 1` pool back);
  the tests do not assert the mechanism, so a change in Exposed's or r2dbc-pool's close path is caught only if it
  actually strands the slot. The in-flight cases are in the same class: a statement already on the wire, and a
  commit held with no cancel at all, each fail with the response deadline in under 6 s and the pool's
  `acquiredSize()` and `allocatedSize()` reach 0 (invalidated, not just released) WHILE THE RELAY IS STILL FROZEN
  (`ConnectionPoolKey`; the test's thaw watchdog is cancelled before it can fake that), the old backend ends after
  the thaw; on a live server a `statement_timeout` cancel (57014) still wins and the same backend answers
  afterwards; the boot invariant (`responseTimeoutSeconds` is `0` or greater than a NON-ZERO
  `statementTimeoutSeconds`, naming both keys), the range and `0` = off are boot-checked.
  `ResponseDeadlineConnectionTest` pins the decorator against a fake connection
  (no database).
- **Exception:** (i) a discarded connection is only discarded locally: its socket lingers until the thaw,
  and its backend, with its locks, until the server reads the `Terminate` the destroy queued (which also
  aborts the transaction the skipped rollback would have ended). A COMMIT that times out is IN DOUBT: the
  thawed server executes it before it reads that `Terminate`, so the transaction may have committed although
  the caller saw `DatabaseResponseTimeoutException`. Routes emit `audit(...)` only after success, so such a
  commit that applies at the thaw leaves a committed security-relevant mutation (an admin role change, say, that
  answered 500) with NO audit line; catalog and entity history is unaffected because it commits in the same
  transaction. And a true black hole with a full kernel send buffer could
  stall the `Terminate` write itself: that holds the requesting coroutine, never the pool slot. (ii) After a
  PostgreSQL restart every idle connection dies at once; each acquire
  gets two validation attempts (`acquireRetry = 1`), so a request whose two picks are both dead still
  fails fast until the pool has refreshed.

### Response deadline: every exchange below the pool

- **Applies when:** touching `infra/db/ResponseDeadline.kt`, `postgres.responseTimeoutSeconds`, the factory
  stack in `Database.kt` (`ResponseDeadlineConnectionFactory` over `StatementTimeoutCachingConnectionFactory`
  over the driver), or upgrading r2dbc-pool, r2dbc-postgresql, r2dbc-spi or Exposed (a new SPI method on
  `Connection`, `Statement`, `Batch` or `Result`, or a new pool release path).
- **Requirement:** every exchange with the database has a CLIENT-side deadline, because the driver has no read
  timeout and a frozen server's kernel keeps ACKing. `ResponseDeadlineConnection` (sits below the pool) bounds
  with reactor `timeout`: each Mono exchange (`beginTransaction`, `commitTransaction`, `rollbackTransaction`,
  `rollbackTransactionToSavepoint`, `createSavepoint`, `releaseSavepoint`, `setAutoCommit`, `setLockWaitTimeout`,
  `setStatementTimeout`, `setTransactionIsolationLevel`, `validate(REMOTE)`) as a whole, and each stream (`Statement.execute()`,
  `Batch.execute()`, `Result.getRowsUpdated`/`map`/`flatMap`, and a `filter`ed `Result`) per GAP, i.e. from the
  subscription to the first signal and between consecutive signals. NOT bounded, on purpose: `close()` (local; the
  destroy path must run after a poison) and `validate(LOCAL)` (a synchronous flag read). Statements, batches and
  results are wrapped explicitly and every fluent method returns the WRAPPER (Kotlin delegation would return the
  inner object and let `execute()` escape). Boot invariant, checked in `readPoolBounds` (startup fails otherwise,
  naming both keys): `responseTimeoutSeconds` is `0` (off: the factory returns the inner connection unwrapped), or
  `statementTimeoutSeconds` is non-zero AND the response deadline is strictly greater than it, so on a live server
  the server's own 57014 always arrives first. A non-zero deadline with `statement_timeout` off is refused: a LIVE
  lock wait longer than the deadline would be poisoned and discarded while its backend keeps waiting (PostgreSQL does
  not notice the client is gone without `client_connection_check_interval`), the freed slot would open another
  backend, and a lock convoy would pile backends past `maxSize` toward `max_connections`. A timeout POISONS the connection once and for good:
  `validate(any depth)` answers `false` without asking the driver (r2dbc-pool's release then invalidates it, and the
  driver's `close()` is local, so the slot is free at once), every other exchange fails with
  `DatabaseResponseTimeoutException` (`R2dbcTimeoutException`, SQLSTATE `08006`, never `57014`) without touching the
  driver, a rollback completes EMPTY (defensive: through Exposed 1.6.0 the rollback is already skipped by its
  `isClosed()` pre-check, so this covers savepoint rollbacks and the pool's release rollback; nothing is sent to a
  server that is not reading, and the destroy's `Terminate` aborts the transaction at the thaw), and `close()`
  delegates unchanged. A poisoned connection is never reused: a
  cancelled conversation is drained silently by the driver, so its protocol state is unknown. A CANCEL is not a
  timeout and never poisons. The first poisoner logs ONE WARN on `ch.nokillswit.infra.db` (kind of exchange and
  bound only, never SQL or parameters). COMMIT is bounded too and a timed-out COMMIT is in doubt (Exception of
  "A hung database is bounded"). Cost: one parallel-scheduler timer task per exchange (and per streamed signal),
  disposed on completion or cancel.
- **Reference:** `infra/db/ResponseDeadline.kt`, `infra/db/Database.kt` (`readPoolBounds`, `connectPooled`,
  `ConnectionPoolKey`), `application.yaml` `postgres.responseTimeoutSeconds`.
- **Enforcement:** `ResponseDeadlineConnectionTest` (fake connection: every SPI method delegates while healthy; each
  Mono exchange and each stream read times out and poisons; a stall mid-stream; refusal after the poison; no escape
  through a fluent `Statement`/`Batch` method or `Result.filter`; cancel never poisons and no timer is left behind;
  one WARN without SQL; `0` = unwrapped). Two set-equality sweeps catch SPI growth: the Publisher-returning
  `Connection` methods (but `close`) must equal the set of bounded exchanges, and the synchronous ones must equal the
  classified set, so a new `Connection` method fails the test (`Connection by delegate` would otherwise pass it through
  unbounded); every method of `Statement`, `Batch` and `Result`, default methods included, must be overridden by its
  wrapper, so a new default method fails the test too (a new abstract one also fails the compile, the wrappers do not
  use `by`). The frozen-relay and paused-container cases are listed in the Enforcement of "A hung database is bounded".
- **Exception:** the streaming gap is measured between signals, not against downstream demand, and the outer
  `execute()` stream's second gap spans the WHOLE row consumption (driver 1.1.4 builds it with `windowUntil`). CPU
  work in a consumer counts, not just suspension, and PostgreSQL does not act on a query cancel (`statement_timeout`)
  while it is blocked writing to a client that is not reading. So the rule: keep per-statement row consumption well
  under `responseTimeoutSeconds - statementTimeoutSeconds`. Today rows are `.toList()`ed inside the transaction, and
  decoding, jq and query evaluation run outside it, so there is no realistic live false positive; re-check that before
  adding a suspending or heavy row consumer inside a transaction. The `Lifecycle` interface stays hidden from the
  pool, as for the statement-timeout cache.

### Shutdown: in-flight requests on SIGTERM

- **Applies when:** setting `ktor.deployment.shutdownGracePeriod`/`shutdownTimeout` in `application.yaml`, setting
  `terminationGracePeriodSeconds` or a `preStop` hook on `k8s/app-deployment.yaml`, or raising the database
  deadlines above.
- **Requirement:** neither Ktor key is set, so `EngineMain`'s shutdown hook stops Netty with Ktor 3.6.0's
  defaults: a 1 s quiet period inside a 5 s overall ceiling for in-flight calls. The pod keeps Kubernetes' default
  30 s `terminationGracePeriodSeconds`, which must stay above Ktor's shutdown timeout so the JVM exits on its
  own rather than by SIGKILL. A call still running at that point (one waiting near the 30 s statement timeout or
  the 45 s response deadline) is cut off. This is accepted: with one replica and `Recreate` (the "Scaling
  constraint" item in `BACKLOG.md`) a rollout is already an outage, and raising the shutdown timeout to cover the
  45 s deadline would only lengthen it. Revisit this together with multiple replicas, where draining matters.
- **Reference:** `server/src/main/resources/application.yaml` (`ktor.deployment`), `k8s/app-deployment.yaml`.
- **Enforcement:** `web/src/test/infrastructure.test.js` ("keeps the pod's termination grace above Ktor's
  shutdown timeout").
- **Exception:** none.

### Statement timeouts: the per-connection cache

- **Applies when:** touching `infra/db/StatementTimeoutCache.kt`, the factory wrapping in
  `Database.kt`, `defaultQueryTimeout`, any transaction's `queryTimeout`, upgrading r2dbc-pool,
  r2dbc-postgresql or Exposed (a driver that implements `io.r2dbc.spi.Lifecycle` would have its
  `postAllocate`/`preRelease` hidden from `PooledConnection` by the decorator), or adding anything
  that could change `statement_timeout` (`SET`, `SET LOCAL`, `set_config`, `RESET`, `DISCARD`) on a
  pooled connection.
- **Requirement:** Exposed's R2DBC executor asks the driver for the transaction's `queryTimeout`
  before EVERY statement and r2dbc-postgresql answers each ask with its own
  `SET STATEMENT_TIMEOUT = <ms>` simple query that Exposed awaits.
  `StatementTimeoutCachingConnectionFactory` (ported from Flow) wraps the unpooled factory, BELOW
  the pool, so each physical connection remembers the value the server last confirmed and the
  driver call is sent only when the requested value differs. Measured 2026-10-25 against a
  dedicated PostgreSQL 18 container (`log_statement=all`, loopback, warm pool, 300 requests per
  path): statements per authenticated request `GET /api/v1/files` 15 to 12, `/api/v1/entities`
  30 to 22, `/entities/graph` 21 to 16, `/blueprints` 12 to 10, i.e. every `SET` gone (3, 8, 5, 2
  per request); mean latency 3.85 to 3.50 ms, 4.84 to 3.99 ms, 3.22 to 2.74 ms and 2.57 to
  2.15 ms (a single run each; the gain grows with the network round-trip time, ~0 on loopback).
  No reset on release is needed: Exposed states its value before every statement, so a borrower
  with another value simply differs from the remembered one and is sent. The one trap is that
  PostgreSQL reverts a session-level `SET` issued INSIDE a transaction when that transaction rolls
  back (also to a savepoint), and a statement cancelled by the timeout (SQLSTATE 57014) aborts its
  transaction. The remembered value is therefore forgotten on every rollback, on a failed or
  cancelled commit and on `setAutoCommit(true)`; forgotten BEFORE a `SET` goes out; and remembered
  only once the `SET` completed under an unchanged generation (a `SET` whose reply was cancelled or
  failed, or that outlived a rollback, is never remembered). It is kept across a successful commit,
  which is where the gain is. The skip is decided at subscription, not when the publisher is
  assembled. A fresh or replaced physical connection (pool eviction, `maxLifeTime`, a failed
  validation, a killed backend) is a new decorator with nothing remembered, so its first statement
  always sends the value; `defaultQueryTimeout = 0` is an ordinary value (sent once per connection,
  then skipped).
  **ONLY the transaction's `queryTimeout` may set the statement timeout.** A hand-rolled `SET`,
  `SET LOCAL`, `set_config(.., false)`, `RESET` or `DISCARD` on a pooled connection desyncs the
  cache from the backend (the next statement sees the requested value as unchanged and skips it).
  Nothing in `server/src/main` does any of these (grep, 2026-10-25), and neither r2dbc-pool 1.0.2
  nor r2dbc-postgresql 1.1.4 issues a `RESET`/`DISCARD` on release or checkout (checked in the
  bytecode). Deployment assumption: one client connection is one server session; a
  transaction-mode PgBouncer in front of PostgreSQL would break the cache (none today).
- **Reference:** `infra/db/StatementTimeoutCache.kt`, `infra/db/Database.kt` (`connectPooled`),
  Flow `infra/db/StatementTimeoutCache.kt` and its `persistence.md`.
- **Enforcement:** `StatementTimeoutCachingConnectionTest` (a recording fake `Connection`, no
  database) pins the skip, the generation guard, forgetting on rollback, savepoint rollback,
  `setAutoCommit(true)` and a failed or cancelled commit, and that every other SPI method
  delegates; `StatementTimeoutCacheTest` (each case on its own one-connection pool built like
  `Database.kt`'s) pins convergence of every borrower to its own value including 0, the rolled-back
  `SET`, the aborted-transaction canary (the driver's ROLLBACK-tag exception plus Exposed's
  rollback after a failed commit), a budget enforced again after a cancelled statement (57014), a
  killed backend replaced and given the value again, and the skip with its limit; and
  `ConnectionPoolTest`'s statement-timeout cases pin the same through the application wiring. The
  rule that nothing else may set the timeout is enforced by manual review (a grep gate is not
  worth its false positives: `SET` and `RESET` are ordinary words in this codebase).
- **Exception:** none.

#### Cross-feature table reads (the service-layer rule, inherited from Lettuce)

A feature service MAY query another feature's Exposed table objects directly when the read must run **inside its own
transaction** (SQL joins, atomic snapshots) — calling the other feature's *service* would open a second transaction and
break atomicity. Route handlers never touch tables (services only). The reads in place: `BlueprintService`'s read of the
active `HIERARCHY` rows in `DictionaryService.Entries` (every `hierarchyRelations` key must be one, inside the V27
locked write) and `DictionaryService.replace`'s read of `BlueprintService.Blueprints` (the hierarchy referrer check,
under the same lock — V34), `CatalogFileService.joined()`, `LensService.joined()`, and `EntityService.joined()` (catalog
list/read, the lens list, and the entity list/read join `UserService.Users` for the creator's display fields),
`EntityService.errors`'s read of `SavedEntityQueryService.EntityQueries` via the extracted
`savedQueriesVisibleTo(callerId)` predicate (2.5.0 — inside the errors report's own read transaction, the `joined()`
idiom above), `EntityService`'s `narrowTargets`/`loadReadSet` (`entities/EntityWorkspaceRead.kt`, 2.4.0) — the per-call
read of active rows from `BlueprintService.Blueprints`, the `_team`/`_user` system blueprints (if they exist), and the
set of blueprints named by any Inherited `ownership.path` (rows raw inside the transaction, decoded outside it under the
read ledger), used to validate relation targets and compute inherited teams (since 2.10.0,
`EntityService.loadActiveBlueprints` — the shared `ActiveBlueprint` read behind `list`/`graph`/`errors` alike — also
carries each blueprint's `source_url`, so the errors report can decide the blueprint-row `SOURCE_MISSING` finding
without a second query). The definition each entity's `entityFindings` is checked against, and every map
(`(blueprintId, identifier)` pairs for relations, `(blueprintId, teamId)` for ownership, and the blueprint-graph for
path-following) are read inside the calling write/list/read transaction so an entity is never validated against
definitions mid-change — see the V28 lock protocol below, `CatalogRegistryReader.resolveNamespace()` (every catalog
write resolves its namespace against the active `NAMESPACE` dictionary entries inside the write's own transaction: blank
→ the ADMIN-flagged default entry, none flagged → 400; a concrete value must be an active entry — STRICT, no
grandfathering: a stored file whose namespace was since removed cannot be saved until it is re-added or changed. The
stored row AND content JSON always carry the resolved concrete value), and `CatalogRegistryReader.loadSnapshot()` (one
snapshot of the five soft-check registries — active labels with kinds+closed value lists, annotation keys with kinds,
tag categories, per-kind `entity_types` dictionaries, and the GLOBAL `LIFECYCLE` dictionary entries — plus the active
`NAMESPACE` dictionary values (feeding ONLY the Errors report's report-only namespace check, never the soft checks) —
read inside the calling write/report transaction; the soft rules themselves are the PURE `registryFindings` in
`catalog/Errors.kt`: label key registered + kind allowed + value in the closed list, annotation KEY registered + kind
allowed with values staying free, tag registered in a category whose kinds allow the file's kind, non-blank `spec.type`
in the kind's active dictionary — no dictionary allows no types — and non-blank `spec.lifecycle` an active entry,
byte-exact against the lowercase-folded stored values; empty registries allow nothing). These are the write path's SOFT
checks (`CatalogFileService.softFindings` adds reference resolution): strict by default with the same no-grandfathering
rule — a stored file whose registry row was since removed cannot be strict-saved until fixed — but waivable per write
via `allowInvalid=true` (see `.claude/docs/authorization.md`), and the same snapshot feeds the Errors report
(`GET …/errors` — which adds the report-only `STRUCTURE_INVALID`/`NAMESPACE_NOT_ALLOWED` checks over stored content,
rules that stay HARD on writes) and `POST …/check`.

#### Tag-category ownership under concurrency

`TagCategoryService` takes a transaction-scoped
PostgreSQL `SHARE ROW EXCLUSIVE` lock on `tag_categories` before the first registry read in
create/replace/delete. The lock serializes these small, infrequent admin writes across service
instances, even when the registry is empty, while ordinary catalog/registry reads continue.
The ownership scan, active-category capacity check, target-existence check, and mutation stay
in the same read-committed transaction: after a lock wait, checks see the preceding commit.
Acquire the lock before row locks or reads that influence a write; locking only current rows
would miss new categories. Commit/rollback releases it. The JSON storage and soft-delete
model are unchanged, and conflicts retain the existing `409` response. This is a cooperating
writer protocol, not a unique constraint over array members: direct SQL writers and old
application versions must not bypass it. Deploy all tag writers with this protocol before
relying on the guarantee. Existing duplicate ownership is not silently repaired. Concurrent
full replacements of one category still use last-write-wins semantics. `LabelService.create`
and `AnnotationKeyService.create` now run their count-then-insert `MAX_LABELS`/
`MAX_ANNOTATION_KEYS` cap check under the same `lockingTransaction` `SHARE ROW EXCLUSIVE`
table-lock pattern (over `labels`/`annotation_keys` respectively), closing the identical
overshoot race for those two registries.

The current R2DBC path may finish cancellation only after a blocking database lock is
released. A cancelled write then rolls back; this protocol does not add a lock-wait deadline
or promise immediate database-query cancellation.

#### Entity read memory budget and the consolidated read set (2.4.0)

`entities/
EntityWorkspaceRead.kt` replaces the pre-2.4.0 trio (`loadSnapshot`, `loadWorkspaceSnapshot`, and
`graph`'s own raw row `SELECT`) with ONE function, `loadReadSet(shownPredicate,
targetIdentifiers, blueprintsByIdentifier, reservation)`, called by `list`/`read`/`create`/
`update`/`graph` alike (see `.claude/docs/security.md` "Entity read memory budget" for the
budget/refusal semantics). Inside ONE transaction it: (1) resolves which ids match
`shownPredicate` alone (`list`/`read`/`create`/`update` pass `Op.FALSE` — nothing of THEIRS is
"shown" via this path, only validation/computed-property lookup TARGETS, computed by the pure
`narrowTargets` helper exactly as `loadSnapshot` used to inline: relation targets, `_team`/
`_user`, Inherited `ownership.path` blueprints, and — when `computed`, i.e. `list`/`read`/
`create` — every `computedPathBlueprints` target; `graph` passes the real `blueprint`/`q`/`team`
filter as `shownPredicate`, since a plain graph read genuinely IS this budget's target: it is
unpaged); (2) when `reservation` is non-null, RESERVES (all-or-nothing, 2.19.0) the whole
admission estimate — per row of the COMBINED (shown ∪ targets) set, in PostgreSQL,
`octet_length(document) + octet_length(team)` weighted by the reader's `ReadAdmission` (2.47.0: a shown row
at `shownRatio` — a REQUIRED parameter: `ENTITY_SKELETON_ROW_RATIO` = 3 for the graph/Errors scans
and, since 2.75.0, the conversion export — plus the
largest peeked row (`ReadAdmission.peeks`: the shown rows of the graph and Errors, every row of the scope read and the export) at 8 for
the one row a scan decodes in passing; every row also carries its raw string at JVM heap (`2 x char_length` for a
non-Latin-1 document) and a per-row object overhead, `security.md` "Entity read memory budget"; what a `query` keeps
of the rows it reads properties of, `ReadAdmission.keeps`, on top (2.81.0); a target-only row at `targetRatio`, `ENTITY_TARGET_ADMISSION_RATIO` = 1 by default and 3 for
the scope read, the conversion export and a graph `query`) — before a single document crosses the wire; (3) selects
the combined row set into `WorkspaceRow`s — raw, undecoded, tagged `shown = id ∈ shownIds`. `EntitySnapshot` (also in
`EntityWorkspaceRead.kt`) wraps the resulting rows exactly as before (`targetExists`,
`rowLookup`, the lazily-built `inbound` index), but each row's `EntityRowView` (`entities/
EntityComputed.kt`) decodes and charges lazily: `WorkspaceRow.skeleton()` (relations + team) and
`WorkspaceRow.full()` (adds `properties`) each decode and charge the SAME reservation ONCE,
memoized — the charge DRAWS DOWN the prepaid estimate and only an overrun moves the shared
ledger (`.claude/docs/security.md` "Entity read memory budget") — so an aggregation that only counts inbound relations (`EntityIndex.inbound`, built
from `skeleton()`) never touches — or charges for — a target row's `properties` at all. A
reader that only SCANS the properties once (the graph's and the Errors report's `entityFindings`
count, the conformance scope read's undetermined count) calls `WorkspaceRow.peekFull()` instead:
the memoized `full()` row if a query evaluation already paid for it, otherwise a fresh decode that
is neither stored on the row nor charged — the properties are garbage once counted, and relations,
team and the effective team come from the one `skeleton()` pass.
`reservation = null` exempts `create`/`update` (writers, already serialized by the V28 lock)
from both the admission check and the later decode charges — `narrowTargets`/`loadReadSet` are
otherwise identical for reads and writes. Since 2.69.0 a write calls `loadReadSet` only to validate when a bound is crossed or
`ENTITY_NARROW_READS=false`, and the public create still calls it (through `loadResponseIndex`, before the insert) for a blueprint with an
inbound aggregation, whose source rows its response needs whole ("A write reads what it judges" below).

#### Catalog whole-workspace reads (2.19.0)

`CatalogFileService.errors`/`graph`/`export` (the
three reads that decode every active `content` row — `activeSources()` and the export loop) run
through the private `readWorkspace(predicate) { … }`: it opens a `ReadLedger` reservation, and
INSIDE the read transaction, before the content `SELECT`, reserves `SUM(octet_length(content))`
over the same predicate x `CATALOG_READ_FOOTPRINT_RATIO` (x `CATALOG_EXPORT_FOOTPRINT_RATIO` for
the export) (`octetLength`, `infra/db/Sql.kt`),
mapping a `ReadBudgetExceeded` to the `400`/`429` pair via `throwReadBudgetHttp(…, "catalog")`.
The paged list, single read, `check` and the import dry-run (identity columns / one row at a time)
stay unbudgeted. The semantics, the ledger's capacity and the rule live in
`.claude/docs/security.md` "Entity read memory budget"; one `ReadLedger` is built in `infra/db/
Database.kt` and passed to both `CatalogFileService` and `EntityService`.

#### Narrow list and read (2.60.0)

`EntityService.list`/`read` no longer hand `loadReadSet` the whole `narrowTargets` set: `entities/EntityNarrowRead.kt`'s
`loadResponseIndex` (`ENTITY_NARROW_READS` / `entityRead.narrowReads`, default `true`; `false` = the 2.59.0 read
exactly) discovers the rows the answer consults inside the read transaction and loads no blueprint whole. The
page's own pure functions run against a recording `NarrowEntityIndex` (`computedSubjectOf` for the effective team,
`entityFindings` on the first pass only, `probeComputedLookups`: the mirror hop walk and `$team` terminals, and every
aggregation's `relatedEntities` plus each candidate's effective team) until a pass asks nothing new; each round then
resolves the keys it asked about with ONE constant-text identity probe (`ENTITY_IDENTITY_PROBE_SQL`: one JSON parameter,
`jsonb_array_elements ... WITH ORDINALITY` joined LATERAL to `entities` through
`uq_entities_blueprint_identifier_active`, `lower()` on both sides in PostgreSQL, no content column; the stored lengths
only for the keys whose content is wanted), compares the returned identifier EXACTLY in Kotlin, reserves the content
rows' `TARGETS_ONLY_ADMISSION` estimate in one all-or-nothing `reserve` BEFORE fetching them by id (`loadRowsById`: the
columns `toWorkspaceRow` reads, `id IN (...)` padded by `quantizedForInList`, at most 200 per statement so no result
reaches a 256-message r2dbc batch). An aggregation's INBOUND question ("who points at this entity", asked only about the
blueprints `inboundAggregationBlueprints` names) is a demand like any other since 2.82.0: one constant-text probe through the
V66 index answers the ids and lengths of every row that MAY name the identifier ("V66: entity relation targets"), those
rows join the round's one reservation and fetch, and the answer is read by an `EntitySnapshot` over all loaded rows in id
order, which keeps exactly the rows, the order and the repeats the whole snapshot's index holds. `loadReadSet`, `narrowTargets`, `EntitySnapshot` and every
other reader (graph, Errors, scope, export, merge, the shared workspace) are untouched; the writers' own narrowing is
the next paragraph. A cap or an unanticipated lookup abandons the attempt (an internal `NarrowReadAbandoned`, which
propagates through `withWaitingReservation` and so closes the reservation) and the read re-runs once on the whole path
under the same `ReadWait` with a fresh `OntologyReadBudget` attempt: `NarrowReads.abandons` is the counter. `read` moved
from a plain `suspendTransaction` to `ontologyReadTransaction`, so the row, the definitions and the consulted rows are
ONE REPEATABLE READ snapshot, as `list` has been since V39. The rules live in `.claude/docs/security.md` "A page or
single read fetches only the rows its answer consults".

#### Entity graph reads

`EntityService.graph(EntityGraphFilter)` (Phase 3, v1.25.0) is a plain
read transaction, not a write path: `materializeGraph` calls `loadReadSet` with the `blueprint`/
`q`/`team` filter as `shownPredicate` (the catalog graph's rule, one level down — an edge needs
BOTH ends shown, so a row the filter hid contributes neither a node nor an edge, never a virtual/
MISSING one) and, without a `query`, `narrowTargets` of the shown blueprints as the target set
(computed = false: a plain graph never evaluates computed properties). Each SHOWN
row is decoded in ONE pass (2.47.0): `skeleton()` (relations + stored team, retained and charged) feeds the graph source and the
effective team, and the properties are decoded in passing by `peekFull()` only to compute the returned row's `findings`, condensed
to a count — `EntityGraphSource` itself carries only `relations`, never `properties`, and a scan keeps no decoded properties.
Admission is therefore at the skeleton ratio (3), not the full one (8). No lock is taken — a plain committed read, like the
entity list.

#### A query keeps only the properties it names (2.81.0)

- **Applies when:** the entity query evaluator (the graph, the conversion export, the Errors checks, the conformance preview and
  reconciler) reads `properties` of a row, or the language gains a way to read one.
- **Requirement:** the evaluator asks a row for a stored value only through `QueryRow.property(key)`. The first such read decodes the
  document once and the row keeps, and is charged for, the values of `Query.propertyKeys()` alone
  (`LazyWorkspaceRow.keptProperties`); the rest is garbage at once. `propertyKeys()` must name every property the text can read, in
  any clause, inline map or `EXISTS` block. A key it misses is answered from the whole document decoded in passing, never as absent:
  slow, not wrong. `$fillTier` keeps its number, not the properties it was judged by. One whole document is held at a time
  (`PassingDocument`), so a tier and a property of one row take one decode. Several queries over one `ScopeWorkspace` name their
  properties first (`ScopeWorkspace.keep`), so a row they share is decoded once; the undetermined count reads what they kept
  (`peekNamed`).
- **Admission:** `KeptProperties.room`: per row of the blueprints read 64 B and 256 B a named property, plus the largest such row
  decoded in passing (occupied at once), and never more than keeping every property would take ((8 - 3) x octets). Longer values are
  charged as they are kept, so a query over long texts meets contention while it runs, and can still be refused (`security.md` "Entity read memory budget").
- **Enforcement:** `QueryKeptPropertiesTest` (every query shape, the sample queries included, answered from the named values and from
  whole documents, with no read of a property the list misses), `WorkspaceRowTest`, `EntityReadBudgetTest`, `EntityReadLineTest`.
- **Exception:** computed properties (`EntityRowView.properties`) still read and keep the whole object.

#### Entity query reads (phase 7, v2.0.0)

With a `query` (`.claude/docs/entity-query-language.md`)
`EntityService.graph` runs TWO short read transactions with the CPU work between and after them:
the first (`loadQuerySchema`) reads the active blueprints plus the active `HIERARCHY` dictionary
values from `DictionaryService.Entries` — a sanctioned cross-feature table read, the
`BlueprintService` precedent — and closes; the query is parsed and validated against that
committed schema OUTSIDE any transaction (a refused query never reads an entity row, and the
Levenshtein suggestion scan never holds a pooled connection); the second is `materializeGraph`'s
own `loadReadSet` call, this time with `targetIdentifiers` widened to EVERY active blueprint
identifier — rather than the shown blueprints' targets only, since a traversal may pass through
entities the `blueprint`/`q`/`team` filters hide — admission-charged like the plain graph
above (skeleton ratio), over the full workspace — plus what the query keeps of every row, shown or target, of the blueprints it reads
`properties` of (`Query.propertyReads()`, `entityquery/QueryReads.kt`: a non-meta property operand or inline key, `$fillTier`; a
variable's blueprints are its introducing clause's labels only — first mentioned unlabelled means all blueprints):
the values it names and nothing else ("A query keeps only the properties it names" below). After that transaction
closes, `evaluateEntityQuery` (still on
the request-handling coroutine, then moved to the dedicated `entity-query` pool) walks every
`WorkspaceRow` calling `budget.checkpoint()` then `row.skeleton()` — decoding/charging relations +
team for the WHOLE workspace under the cooperative deadline BEFORE `InMemoryQueryGraph` is built,
so its own (unbudgeted) index-building loops never do uninterruptible work; `properties` stays
undecoded and uncharged unless a WHERE actually reads one (`QueryRow.property`). `InMemoryQueryExecutor` then runs on that pool under the same `QueryBudget` (the
phase-5 rule: a wide join never pins a pooled R2DBC connection or the entity lock); the shown
rows are intersected with the returned `(blueprint, identifier)` set and handed to the unchanged
`buildEntityGraph`. The two reads are independent committed snapshots: a blueprint changed
between them is validated against the first and evaluated against the second, which the
evaluator tolerates (an unknown label or relation simply matches nothing). Both are plain reads,
no lock; in-flight evaluations are bounded by `MAX_CONCURRENT_ENTITY_QUERIES` permits taken
after validation, before the second read (`429` when none is free; a refused query costs no
permit); a `429` also covers OTHER in-flight reads holding the read-memory-budget room (a
[`ReadBudgetExceeded`] whose `ownRequest` is false). Since 2.49.0 one decoded copy of the
workspace per ontology revision can be shared between reads (`entities/SharedWorkspace.kt`, "Ontology
revision (V39)" below, behind `EntityReadSettings.sharedWorkspace`). `checkQuery` is the first
transaction alone, validation after it, no entity rows at all.

#### Entity errors reads (2.5.0)

`EntityService.errors` (`.claude/docs/port-data-model.md`
"Computed-property health") runs ONE read transaction: active blueprints plus the active
`HIERARCHY` dictionary values (the sanctioned `DictionaryService.Entries` read, the query-reads
precedent above), `shownScope` (the `blueprint`/`q`/`team` filter predicate extracted out of
`materializeGraph` and shared with it), `narrowTargets(computed = false)`, then `loadReadSet`
with the ledger reservation open — the same up-front `octet_length` admission charge as the
plain graph. Each SHOWN row is decoded once via `full()` for `entityFindings` and its effective
team; `loadVisibleSavedQueries(callerId)` reads the saved-query rows described above. After that
transaction closes, the PURE report runs OUTSIDE it — the `checkQuery` posture: jq expressions
compile on the caller (never the `entity-jq` executor), every visible saved query is parsed and
validated, and nothing is evaluated — so no pool, no permit, and no CPU work pins the connection
or lock the read transaction held. A plain committed read, no lock; readers never wait.

#### Blueprint targets under concurrency (V27)

`BlueprintService` takes the same
transaction-scoped `SHARE ROW EXCLUSIVE` lock on `blueprints` before the first read in
create/update/delete: every relation/aggregation `target` inside a definition is a byte-exact
blueprint identifier held in JSON, not a foreign key, so the "target exists", "rename cascades
into the referrers" and "a targeted blueprint cannot be deleted" rules are cooperating-writer
rules over ≤200 rows loaded once under the lock. Since V34 `DictionaryService.replace` takes the
SAME `SHARE ROW EXCLUSIVE` lock on `blueprints` — for the `HIERARCHY` dictionary only — before its
referrer check (a value being removed or renamed must not be named by any active blueprint's
`hierarchy_relations`, else 409 naming the referrers), so a concurrent blueprint write waits and
then validates its keys against the COMMITTED dictionary; blueprint writers read
`DictionaryService.Entries` under their own lock for the same reason (`DictionaryConcurrencyTest`
pins the race). `infra/db/Locking.kt`'s `lockingTransaction`
is the shared helper behind this lock (and `TagCategoryService`'s and `EntityService`'s below) —
one `LOCK TABLE …` per statement, in the order given, inside a READ COMMITTED transaction. The
same caveats apply verbatim: direct SQL writers bypass it, readers never wait, cancellation may
land only after the lock releases.

#### A write reads what it judges (2.69.0)

Every entity write that judges a document — `create`, `update`, a source sync, a bulk-change row, a source-sync row and
both import passes, all of which share `EntityService.createRow` (`entities/EntityCreate.kt`) and `applyUpdate` — used
to call `loadReadSet` over `narrowTargets`, loading every active row, content included, of every blueprint the document
might name, only so the pure `entityFindings` could ask whether a few named targets exist: the cost of an import
document grew with the size of the workspace (9.3 ms per document at about 500 entities, 57 ms at about 8,700). The
write now runs its OWN pure judge — `entityFindings`, or `strictFindings` over the new and the stored side — against the
recording `NarrowEntityIndex` (`entities/EntityWriteRead.kt` `judgeByIdentity`, the read's index with nothing whole),
probes exactly the (blueprint, identifier) pairs it asked about with the constant-text `ENTITY_IDENTITY_PROBE_SQL`
(exact, case-sensitive identifier; `storable`; chunks of 200; no content column), and runs the judge again on the
answers. A pass that asks nothing new is the result, so every lookup was answered by the database INSIDE the same
V28-locked transaction (the lock order, the one transaction per document, the history event and the single
ontology-revision bump are unchanged). A document that names nothing storable (an `UNLINK`, a kept-local review, a write
with no references) executes no probe. A bound (`NarrowReadLimits`: 4,096 identities, 262,144 identifier characters, 24
rounds, 200,000 lookups) or a lookup nobody asked before abandons the attempt, is counted in `NarrowReads.abandons` and
logged like a read's, and the write runs 2.68.0's whole `loadReadSet` instead: a bound only ever chooses the path. The
findings, in the same order, are the whole snapshot's for the rename self-match (checked before the index, so it is
never probed), `strictFindings`' stored side for `BULK_CLEAR_UNDECLARED`, `team` and `format: team|user` values,
`_team`/`_user`, unknown and soft-deleted targets.

The import's create (`EntityService.createStored`) writes the row, its event and the revision bump and returns the id
and the `updatedAt` stamp — the two things `writeEntityRow` keeps — without reading the row back or computing a
response; with `ENTITY_NARROW_READS=false` it IS 2.68.0's import create (the public create, response and all, of which
the import keeps the stamp). The public create (`EntityService.create`, the REST route) still returns what it always
returned: inside the write transaction, BEFORE the insert (as 2.68.0's snapshot was), it loads the index its response
consults (no reservation — writers are exempt): the read's narrowed discovery (`loadResponseIndex` over the row about to
be stored), for a blueprint with an INBOUND aggregation too since 2.82.0 (the rows that already name the new identifier
are found through the V66 index; before, its source blueprints were loaded whole under the lock). If the response ever asks for a key its discovery did not (never expected;
`EntityProbeCompletenessTest` guards it), the committed row is answered by the ordinary `read`, waiting for room like
any user's read.

The create caps are ONE aggregate (`readWorkspaceTotals`: `COUNT(id)`,
`SUM(CASE WHEN blueprint_id = ? THEN 1 ELSE 0 END)`, `SUM(octet_length(document))`, `SUM(octet_length(team))` over the
active rows) refused in 2.68.0's order with its messages: the workspace count, the blueprint's, then the byte budget. An
update still checks the byte budget with its own `SUM` statement (it has no count cap). `ENTITY_NARROW_READS=false` is
2.68.0's write exactly — the three caps statements, `loadReadSet` for the findings and the whole `narrowTargets`
snapshot (computed paths included) for the response — so the two can be compared on one database
(`EntityWriteParityTest`). Not narrowed: the blueprint definitions are still read and decoded per write
(`loadActiveBlueprints`; a cache would have to live across transactions and be keyed by the ontology revision, and it
saves only a decode), a rename's cascade still scans the referrer blueprints' rows, and the caps still scan the active
rows once (an aggregate over the table is the only way without a counter column).

#### Entity targets under concurrency (V28)

Entity create/update/delete run under a TWO-table
lock protocol, in one fixed global order (deadlock-free): `LOCK TABLE blueprints IN SHARE MODE`
first, then `LOCK TABLE entities IN SHARE ROW EXCLUSIVE MODE`, both inside the write's ordinary
READ COMMITTED transaction. `SHARE` is self-compatible, so entity writers only serialize against
EACH OTHER on `entities` (via the `SHARE ROW EXCLUSIVE` half) — but `SHARE` on `blueprints`
conflicts with the blueprint writers' `SHARE ROW EXCLUSIVE` (the V27 lock above), so an entity is
never validated against a blueprint definition mid-change, nor attached to (or left orphaned by)
a blueprint being deleted. `BlueprintService.delete` needs no second lock: holding its own `SHARE
ROW EXCLUSIVE` already excludes every entity writer, so it counts `entities WHERE blueprint_id =
? AND NOT marked_as_deleted` — a sanctioned cross-feature table read of `EntityService.Entities`
— before its existing referrer check, and throws `409` naming the active entity count. Blueprint
schema/relation PUTs need nothing new: entities are not re-validated at edit time, they go stale
(re-checked, and re-blocked on their own next save) — see `.claude/docs/port-data-model.md`
"Entities" → "Lifecycle rules". Entity/`_team` rename cascades (v1.26.0, phase 4) and referrer
checks for all three target sources — relations, `team` field, and `format: team|user` properties
— run under the same lock protocol; the three sources are checked in one referrer sweep on
delete. **The workspace document+team byte budget (2.4.0)** — `SUM(octet_length(document)) +
SUM(octet_length(team))` over active rows (`infra/db/Sql.kt`'s `octetLength`) — is read inside
the SAME two-table-locked write as the entity-count caps, both in `create` and in `update`
(charged only the delta against the row's own already-loaded current size), so the aggregate a
write is checked against is never stale mid-write; the bulk-import planner mirrors this with a
per-row `EntityImportSnapshot.bytesFor` read once, outside any lock (the same plain-read posture
as its entity-count counterpart), so a concurrent write can still make its byte prediction stale
— reported the same way an unexpected pass-2 storage failure is, never silently wrong. The
`_team` delete-vs-entity-create race is pinned in `EntityConcurrencyTest`. The same
caveats as V27 apply: direct SQL writers bypass the protocol, readers never wait, and cancellation
may land only after a held lock releases.

The lock-mode compatibility and transaction lifetime follow the
[PostgreSQL explicit-locking rules](https://www.postgresql.org/docs/18/explicit-locking.html).

#### Advisory lock (V46 telemetry)

- **Applies when:** a piece of work must run on exactly one process per interval and there is no row to lock until it has been done.
- **Requirement:** take `pg_try_advisory_xact_lock(<bigint>)` (the TRY form: a loser skips, never waits; transaction-scoped, so
  commit or rollback releases it and a crashed holder never strands it) at the top of the one transaction that does the work.
  The telemetry cluster section is the only user: `TELEMETRY_LOCK_KEY` = the ASCII bytes of "ToadTele" = `0x546F616454656C65`
  (`telemetry/TelemetryStore.kt`). A new advisory lock needs its own constant, distinct from every other, and a line here. A row lock
  cannot do this job (nothing exists to lock until the first process has written its marker), and the table-lock protocols above
  do not apply: the cluster transaction touches only `telemetry_processes`/`telemetry_samples`, so it never interacts with the
  `blueprints` -> `entities` order.
- **Reference:** `TelemetryStore.clusterSection`, `TelemetrySampler.runClusterSection`.
- **Enforcement:** `TelemetryStoreTest` (the lock is exclusive while held and free after), `TelemetrySamplerTest` (two samplers on
  one database run the section once per interval).
- **Exception:** none. With the single replica of `k8s/app-deployment.yaml` the lock is uncontended; it is what keeps telemetry
  off the BACKLOG "Scaling constraint" list.

#### Ownership storage rule (v1.26.0, phase 4)

An entity's `entities.team` column is NULL when
the blueprint has `ownership: { type: Inherited }` (the computed `team` is never stored) and
MUST carry a value when Direct/absent (the stored `team` field). The rule is enforced during
entity write validation. This storage rule is unchanged by the v1.30.0 read-side `team` filter:
`entities/EntityFilter.kt`'s `teamPredicate` resolves Inherited teams in SQL since 2.76.0 (the rule below).

**The team filter is one SQL predicate** (2.76.0).
- **Applies when:** changing how `team` narrows entities, or adding a reader that takes the entity filter set.
- **Requirement:** every reader (list, graph and Errors on both their paths, conversion export, GraphQL and MCP) uses
  `teamPredicate`: the stored column, the `_team` self-match, and per Inherited candidate blueprint the ownership walk run
  backwards as nested uncorrelated subqueries, one per hop. The hops come from the definitions alone (`ownershipHops`, the
  static twin of `inheritedTeam`; null when no row can inherit a team, and then nothing is added). No entity row is read
  into memory to answer the filter, so it needs no ledger room. A relation value is compared as `jsonb`
  (`entities/EntityRelationSql.kt`), exact in type and bytes. A document holding an escape `jsonb` refuses (a NUL or an unpaired
  surrogate in a property value, which any user can save) is cast with that escape replaced by a space, so it neither fails
  the read nor drops out of it.
- **Reference:** `entities/EntityFilter.kt`, `entities/EntityOwnership.kt`, `entities/EntityRelationSql.kt`. At 9,941 entities
  the predicate over the whole workspace takes about 19 ms in PostgreSQL 18, and about 7 ms over 1,987 `workload` rows.
- **Enforcement:** `EntityTeamFilterTest` (the rows kept are exactly those whose answered `team` contains the value, on every
  read; every short sequence of escapes is castable after the repair, judged by `pg_input_is_valid`), `EntityOwnershipTest` (`ownershipHops`), `EntityTest` (the fold), `OntologyIntegrationFilterBudgetTest` (no room).
- **Exception:** a stale `team` still stored on a blueprint that became Inherited matches by the stored half, as it always has.

**Computed-property evaluation and the widened target set (phase 5, v1.27.0; read-set model
since 2.4.0).** `narrowTargets(definitions, definitionsByIdentifier, computed)` — the pure set
computation `entities/EntityWorkspaceRead.kt` extracted from the pre-2.4.0 `loadSnapshot` —
widens `loadReadSet`'s target set with every blueprint a mirror path, an aggregation `target`, or
a `pathFilter` chain (in either direction) might touch, plus the Inherited ownership path
blueprints of each of THOSE — `entities/EntityComputed.kt`'s `computedPathBlueprints`, the
static twin of `ownershipPathBlueprints` — so mirror/aggregation evaluation never issues a fresh
query mid-walk. The widening runs only when `computed = true`: `list`, `read`, and `create`
request it (their responses evaluate computed properties); `update` (a `204`, no body) and
`graph` (nodes carry no `properties` at all) pass `computed = false` and never pay for it — the
`WorkspaceRow.full()`/`EntitySnapshot.inbound` machinery below is built or not per call, not per
feature. Each `WorkspaceRow` decodes its relations/team ONCE via `skeleton()` and its properties
ONCE (additionally) via `full()`, regardless of how many computed properties or findings ask for
either (both memoized; before phase 5 `rowLookup` re-decoded on every call), and the
reverse-lookup index aggregation candidates need (`EntitySnapshot.inbound`, `EntityIndex.inbound`,
keyed by `(target blueprint, relation value)` over every row's relations via `skeleton()` alone —
never `properties`) is itself `by lazy` — built only the first time a computed property actually
asks "who points at this entity", so an `update`/`graph` snapshot never constructs it at all, and
even when it IS built (e.g. a `list` request's inbound-count aggregation) the target rows'
`properties` stay undecoded and uncharged unless something ELSE also asks for them.

Evaluation itself runs OUTSIDE the transaction that built the snapshot: `list`/`read`/`create`
materialize their rows (as an in-memory `RawEntity`) plus the `EntitySnapshot` INSIDE
`suspendTransaction`/`writeTransaction` exactly as before, then map them through
`EntityService.toResponse` — a plain function over that in-memory data, no query inside it —
AFTER the transaction closes. A pathological jq expression or a wide aggregation fan-out then
pins a request-handling coroutine, never a pooled R2DBC connection or a database lock (see
`.claude/docs/security.md` "Computed-property evaluation (jq)" for why that boundary is load-
bearing). `update` and `graph` never evaluate computed properties at all, so this ordering
concern does not apply to them. Since v1.29.0 `EntityService.toResponse` is itself a `suspend`
function: each calculation is submitted to the bounded `entity-jq` worker pool
(`.claude/docs/security.md`) and awaited on the request-handling coroutine, still entirely
after the transaction above has closed — the transaction boundary itself is unchanged.

#### The one exception (2.60.0, and since 2.69.0 the writes too): narrowed discovery runs inside the transaction

`list`/`read` — and the writers, whose findings are judged by identity inside the V28-locked transaction and whose
public create discovers its response index there — run the response's own PURE lookup functions (`computedSubjectOf`,
`entityFindings`, `probeComputedLookups`) against a recording `NarrowEntityIndex` inside `ontologyReadTransaction`, so a
pass holds a pooled connection while it walks relation values — including an aggregation's `relatedEntities` and each
candidate's effective team, and the lazy inbound index over the rows loaded so far. That work is bounded
and jq-free and decodes no `properties`: every answer the index gives, each inbound candidate included, counts against `NarrowReadLimits.maxLookups` (200,000), and a page row whose pass noted no demand is not
rehearsed again; over the cap the read falls back to the 2.59.0 path, whose evaluation runs outside the transaction as
described above. jq calculations and the `toResponse` build still run after the transaction closes. See
`.claude/docs/security.md` "A page or single read fetches only the rows its answer consults".

Since 2.60.0 `list`/`read` evaluate over a `NarrowEntityIndex` (an `EntityLookupIndex`, the interface `EntitySnapshot`
also implements) instead of the whole-target `EntitySnapshot`:
`EntityIndex.inboundFrom(blueprint, identifier, sourceBlueprint, relationId)` is the one inbound question an aggregation
asks (a default over `inbound` for every other index), and `landMirrorPath` is the mirror walk shared by `mirrorValue`
and the narrow read's `probeComputedLookups`. See "Narrow list and read (2.60.0)" above.

#### Ontology import (phase 6, v1.28.0)

`blueprints/BlueprintImport.kt`'s and
`entities/EntityImport.kt`'s effectful `import`/`importCheck` extensions add NO new locking
protocol: each row's pass-1 and pass-2 write is an ordinary call into
`BlueprintService.create`/`update` or `EntityService.create`/`update`, so it runs under that
service's own V27 (`blueprints`) or V28 (`blueprints` then `entities`) table lock exactly as a
single-document API call would — a 200-document batch takes the lock up to 400 times (pass 1 +
pass 2 per deferred row), never once for the whole batch. The registry snapshot each planner
reads before writing (`BlueprintService.list()`, the new `EntityService.importSnapshot()` — one
plain, lock-free transaction reading active blueprint definitions plus every active entity's
`(blueprintId, identifier) → id`) is a single committed read, the same posture as the catalog
import's `batchIdentities`/`withImportSnapshot` and the entity graph's plain read: it can go
stale the instant a concurrent writer commits, which is exactly why a pass-2 failure is possible
and is reported `ERROR` naming the row's `id` rather than silently left `CREATED`/`UPDATED` — a
concurrent-change residual, not a bug in the ordering. `planBlueprintImport`/`planEntityImport`
themselves touch no table at all: pure functions over the snapshot and the batch, so the two
planner test files run without Docker. Pass-2 writes share the SAME per-document
storage-failure helper as pass one, but retain the committed id and report ERROR for any
restoration failure, including zero affected rows and unique conflicts. Only a pass-one
unique race with no committed id is EXISTS. Cancellation propagates. Immediately after each
successful pass-one service return, a required synchronous committed-mutation callback emits
that row's create/update audit before another row or pass two begins. Final ERROR verdicts or
later cancellation cannot erase this event; pass two emits no duplicate. Audit logs remain
post-commit external output, not an atomic database outbox or a process-crash delivery guarantee.

Current migrations are `V1`–`V51` (V39–V42 are described in their own sections below the catalog; V43, a data-only seed
re-curation, sits beside V32; V47, a data-only annotation-key seed, follows V43's paragraph; V50, a data-only
System-type re-curation, follows V47's; V48, the SSO identity columns, follows V50's; V49, the session's ID token
column, follows V48's; V51, the entity history table, follows V49's; V44, an additive column, follows V51's; V45, a new
registry table, follows V44's; V46, the telemetry tables, has its own section at the end of this file, "Telemetry
(V46)") — small enough that this section is the catalog (Lettuce splits it into `.claude/docs/features/migrations.md`;
introduce that file when the count warrants it):

- `V1__init` — the `users` table: `name` (≤50), `email` (≤254), `password_hash`, `role` with
  `CHECK ("role" IN ('ADMIN', 'USER'))` (single-column role storage; the wire shape stays a `roles` set, see
  `.claude/docs/authorization.md`), `password_changed_at` (epoch millis, 0 = never — retained as a timestamp; V25's
  monotonic `auth_version` supersedes timestamp-based token invalidation), `marked_as_deleted`; plus the partial unique
  index `uq_users_email_active` over active rows.
- `V2__create_revoked_tokens` — the JWT blocklist for `/logout`: `jti` PK + `expires_at`, with an index on `expires_at`
  (the revoke path prunes expired rows opportunistically, so the table stays tiny).
- `V3__seed_admin` — the bootstrap administrator `admin@toadie.local` / `changeme`, idempotent via
  `ON CONFLICT DO NOTHING`; production neutralizes it at startup (see "Default admin" in `.claude/docs/security.md`).
- `V4__enable_unaccent_extension` — Lettuce's unaccent migration, backing every `containsNormalized` substring filter (see `infra/db/Sql.kt`).
- `V5__create_catalog_files` — stored catalog-info.yaml documents (one row = one entity; structured JSON in `content`,
  identity columns `kind`/`name`/`namespace` denormalized), `created_by` FK to `users`, epoch-millis
  `created_at`/`updated_at`, and the partial unique index `uq_catalog_files_entity_active` over
  `(kind, namespace, LOWER(name))` — Backstage's case-insensitive identity, active rows only.
- `V6__widen_catalog_kinds` — the kind CHECK grows from Component-only to the seven landscape kinds (API, System,
  Domain, Resource, Group, User join; Location/Template deliberately out).
- `V7__create_dictionary_entries` — Lettuce's shared dictionaries table (single-valued): enum-name discriminator
  `dictionary` (the Kotlin `Dictionary` enum is the whitelist — no CHECK), `position` (rewritten from payload order on
  every save; soft-deleted rows keep stale positions — reads filter active and order by `position, id`), `value` ≤63
  (stored lowercase-folded), soft-delete, plus the partial unique index `uq_dictionary_entries_value_active` over
  `(dictionary, value)` active rows.
- `V8__seed_namespaces` — seeds the `NAMESPACE` dictionary with Backstage's `default` namespace (idempotent,
  `ON CONFLICT … DO NOTHING` against V7's partial index). An ordinary entry — admins may reorder or remove it like any
  other.
- `V9__default_namespace_flag` — `is_default` on `dictionary_entries` (flagging the active seeded `default`), plus the
  at-most-one backstop `uq_dictionary_entries_default_active` over `(dictionary)` active flagged rows; the EXACTLY-one
  rule for non-empty documents lives in `validateDictionaryUpdate`, and `DictionaryService.replace` clears every active
  flag before its upserts so moving the flag in one save never trips the index. Blank/omitted catalog-file namespaces
  resolve to the flagged entry at write time.
- `V10__create_labels` — the ADMIN-curated label registry: one row = one allowed `metadata.labels` key with its closed
  value list and applicable kinds (both JSON arrays in TEXT — the `catalog_files.content` precedent, no child tables),
  soft-delete, plus the partial unique index `uq_labels_key_active` over `LOWER(key)` active rows (no case-twin keys; a
  soft-deleted label frees its key). No seed — an empty registry means no file may carry labels until an admin defines
  some (`V22` later seeds the reference set).
- `V11__create_tag_categories` — the ADMIN-curated tag categories (an INTERNAL Toadie concept): one row = one category
  with its display `name` (≤63, not Backstage grammar), tag list, and applicable kinds (JSON arrays in TEXT),
  soft-delete, plus the partial unique index `uq_tag_categories_name_active` over `LOWER(name)` active rows. **The
  one-category-per-tag invariant is enforced service-side in the serialized write transaction** (tags remain JSON
  arrays; the locking protocol is described above). No seed — an empty registry means no file may carry tags (`V22`
  later seeds the reference set).

- `V12__user_disabled_features` — Lettuce's per-user feature flags (the DISABLED set — no row = enabled, so the empty
  table needs no backfill): `(user_id, feature)` PK, `ON DELETE CASCADE`, no CHECK on feature (the Kotlin `Feature` enum
  is the whitelist), plus the feature index behind the users-list `feature`/`featureEnabled` filter pair.

- `V13__seed_mfa_disabled_flags` — MFA joins the flags with an INVERTED default (opt-in): every pre-existing user gets
  the `MFA` disabled row (`ON CONFLICT DO NOTHING`); `UserService.create` inserts the same row for every later user.

- `V14__create_entity_types` — the ADMIN-curated per-kind type dictionaries (an INTERNAL Toadie constraint on the open
  `spec.type` field): one row = one type-bearing kind (canonical casing, no CHECK — the Kotlin `TYPE_BEARING_KINDS` list
  is the whitelist; User excluded, its spec has no type) with its allowed types (JSON array in TEXT), soft-delete, plus
  the partial unique index `uq_entity_types_kind_active` over `(kind)` active rows (no LOWER — kinds are stored
  canonical). The dictionaries are INDEPENDENT: no cross-row uniqueness (unlike tags' one-category-per-tag rule).

- `V15__seed_entity_types` — seeds all six dictionaries with the descriptor reference's well-known values (Component
  service/website/library, API openapi/asyncapi/graphql/grpc, System product/service/feature-set, Domain
  product-area/product-group/bundle, Resource database/s3-bucket/kubernetes-cluster, Group
  team/business-unit/product-area/root), idempotent against V14's partial index (the V8 idiom). Ordinary rows — admins
  may edit or delete them; a kind left without a dictionary allows NO types (required-type kinds then cannot save).

- `V16__seed_lifecycles` — seeds the `LIFECYCLE` dictionary (V7's table, second `Dictionary` enum value) with the
  well-known values experimental/production/deprecated (positions 0–2, the V8 conflict idiom). NO default flag —
  `Dictionary.usesDefault` is false for LIFECYCLE, and `validateDictionaryUpdate` rejects flagged items on it (the
  per-dictionary branch). The GLOBAL allowlist every catalog write's non-blank `spec.lifecycle` must be in.

- `V17__create_annotation_keys` — the ADMIN-curated annotation-key registry (the V10 labels shape minus `allowed_values`
  — annotation VALUES stay free): one row = one allowed `metadata.annotations` KEY with its applicable kinds (JSON array
  in TEXT), soft-delete, plus the partial unique index `uq_annotation_keys_key_active` over `LOWER(key)` active rows. No
  seed — an empty registry means no file may carry annotations until an admin registers keys (the labels posture; `V22`
  later seeds the reference set). The server-written `backstage.io/*` keys cannot be registered.

- `V18__add_users_language` — the per-user language (Lettuce's V61): `users.language VARCHAR(10) NOT NULL DEFAULT 'en'`
  — no index, no CHECK (`SUPPORTED_LANGUAGES` in `dictionaries/Languages.kt` is the whitelist, the V12 idiom). Drives
  the UI at sign-in and every server-composed email's language; set at create, changed only via
  `PUT /users/{id}/language` (see `.claude/docs/authorization.md`).

- `V19__create_graph_layouts` — the per-user Graph-page layout (`graph_layouts`, one row per user, `user_id` PK/FK
  `ON DELETE CASCADE`): `mode VARCHAR(10)` (`auto`/`manual` — no CHECK, `GRAPH_LAYOUT_MODES` in `users/GraphLayout.kt`
  is the whitelist) + the manually dragged node positions as ONE JSON object in TEXT keyed by node id
  `kind:namespace/name` (the `catalog_files.content` precedent) + `updated_at` (+ the collapsed node ids since `V24`,
  below). A **hard-delete table** (the `user_disabled_features` exception class): a pure per-user settings row whose PUT
  is a wholesale replace — no history worth keeping. Read/replaced only via GET/PUT `/users/{id}/graph-layout`
  (`users/GraphLayoutService.kt`, upsert — a drag stop and a mode switch may race from one client). `V30` gives the
  Entity graph page an independent twin table, `entity_graph_layouts`, behind its own `/users/{id}/entity-graph-layout`
  pair (below).

- `V20__create_lenses` — saved filter sets (`lenses`, the labels CRUD shape + V5's creator column): `name` (≤100),
  `visibility VARCHAR(10)` (`PRIVATE`/`PUBLIC` — no CHECK, the Kotlin `LensVisibility` enum is the whitelist, the
  V12/V18 idiom), the nine shared filter slots as ONE JSON object in TEXT (`filters` — the `catalog_files.content`
  precedent), `created_by` FK (`ON DELETE RESTRICT`, the V5 shape), epoch-millis timestamps, soft-delete, plus the
  partial unique index `uq_lenses_owner_name_active` over `(created_by, LOWER(name))` active rows — names are unique PER
  OWNER only (public lenses from different creators may share one; the picker disambiguates by creator name). PRIVATE
  rows are visible only to their creator; PUBLIC rows to everyone, both creator-only mutable (see
  `.claude/docs/authorization.md`).

- `V21__catalog_file_source` — source references & repo sync: three envelope columns on `catalog_files` —
  `source_url VARCHAR(2048) NULL` (the https URL of the file's canonical repo copy; NULL = none, the report-only
  `SOURCE_MISSING` Errors finding), `last_synced_at BIGINT NOT NULL DEFAULT 0` (epoch millis of the last repo→DB sync; 0
  = never — the `password_changed_at` idiom, and the sortable `lastSyncedAt` field: 0 sorts most-stale-first), and
  `synced_content TEXT NULL` (the document JSON snapshot at sync time — the baseline attributing later changes to a
  side). The stored `content` stays a PURE Backstage document — the reference never enters it, the export, or the import
  parser. Invariants live in `CatalogFileService`: a sync (and a fetch-from-URL import row) stamps
  `updated_at = last_synced_at` and `synced_content` = the stored JSON, so — while `last_synced_at > 0` —
  `updated_at > last_synced_at` means "modified in the DB since the sync" (a changed/cleared reference resets
  `last_synced_at` to 0, where the bare predicate carries no drift meaning); an update bumps `updated_at` ONLY on a
  content change, and a changed/cleared `source_url` resets the sync state.

- `V22__seed_registries` — seeds all six ADMIN-curated registries with the reference workspace's curation, so a freshly
  built environment starts with the vocabulary an admin would otherwise re-enter by hand: the `external` namespace joins
  V8's `default` (unflagged — the default stays where V9 put it), `sunsetting` joins V16's lifecycles with the positions
  rewritten to the real progression experimental → production → sunsetting → deprecated, every type-bearing kind's
  `entity_types` list is replaced with the curated one (V15's well-known values were never this workspace's), and
  `labels` (8 rows), `tag_categories` (4) and `annotation_keys` (4) get their FIRST seed — V10/V11/V17 deliberately
  shipped none, so those registries were empty and no file could carry a label, tag or annotation at all. Every
  statement is an idempotent upsert whose conflict target names the table's partial unique index with that index's own
  predicate spelling (plus the `LOWER(...)` expression for the three case-insensitive ones); the three registries
  V8/V15/V16 already seeded take `DO UPDATE` — a seed declares the intended STATE and those rows exist, so the `VALUES`
  list IS the curation — while the three that had no seed at all take `DO NOTHING`, keeping an admin's pre-upgrade
  curation. Surviving an upgrade: an admin's own extra ROWS everywhere, and every edit to labels/tag
  categories/annotation keys. Not surviving: a re-ordering of the seeded namespaces/lifecycles, and — the one with teeth
  — extra TYPES added inside a seeded kind's row, since that list is replaced wholesale (files carrying such a type go
  strict-invalid on their next save, exactly as if an admin had removed the value by hand). One more caveat with teeth: **an
  admin's soft-DELETION of a seeded row does not survive either** — every conflict target is the partial active-rows
  index, so a soft-deleted twin does not conflict and the INSERT half creates a fresh ACTIVE row (V9's never-resurrect
  rule holds for dictionary saves, not for this seed); a deliberately removed seeded value comes back selectable after
  the upgrade, with no audit event. Accepted for a one-time seed — but the next seed migration should decide this
  consciously (a `NOT EXISTS` over ALL rows keeps deletions). Ordinary rows throughout — no special-case protection, the
  V15/V16 posture. Constraints the SQL respects because no index backs them: the seeded tag lists are DISJOINT
  (one-category-per-tag is service-side only) and no server-written `backstage.io/*` key is registered. V43 later widens
  `gdpr`/`pci-dss` to Component/API and adds three keys (see below).

- `V23__create_catalog_file_events` — the FIRST `EventLogTable` clone (Lettuce's `V15` shape in Toadie's dialect:
  `SERIAL`/`INTEGER` like V20, not `BIGSERIAL`): `catalog_file_events`, the immutable per-file change trail behind the
  editor's History section — `catalog_file_id` (CASCADE), `user_id` (RESTRICT, so an actor is never hard-removed out
  from under the history), epoch-millis `created_at`, `event_type VARCHAR(40)` (no CHECK — the Kotlin
  `CatalogFileEventType` enum is the whitelist, the V12/V18/V20 idiom), and `params TEXT` holding the structured JSON
  map the SPA localizes (an UPDATED/SYNCED event's field-level diff: `changed` plus the per-field
  `<path>.from`/`.to`/`.added`/`.removed` companions — never free text), plus the owner-FK index. A **hard-delete
  table** whose CASCADE is vestigial: `catalog_files` soft-deletes, so a file's events outlive it and the DELETED event
  lands in a history the API can no longer reach (deliberate — kept for the record). Its entity twin is V51 (below). Since 2.88.0 only a file's newest
  `HISTORY_ENTRIES_KEPT` entries stay ("Event logs and conformance results keep the newest N").

- `V24__graph_layout_collapsed` — the Graph's collapsed nodes join V19's per-user layout document:
  `graph_layouts.collapsed TEXT NOT NULL DEFAULT '[]'`, the node ids the user folded as ONE JSON array in TEXT (the
  `positions` column's own idiom, the same `kind:namespace/name` keys). Existing rows fold nothing. Like positions it is
  replaced wholesale on every save and never pruned server-side — an id of a node outside the user's current filter
  simply waits — and held to the same ceiling and key grammar (`validateGraphLayout`, one `requireNodeKey` for both).

#### V26 — password reset grants

`password_reset_tokens` stores a SHA-256 digest primary key,
`user_id`, captured `auth_version`, and epoch-millisecond `expires_at`, with user/expiry indexes.
Raw 256-bit tokens exist only in delivery/confirmation memory. These are ephemeral credentials,
not business/history records: consumed grants and siblings hard-delete, expired grants prune
on issuance, and failed delivery revokes its grant. Issuance/confirmation lock the active user
before touching grants; expiry cleanup runs separately to preserve lock ordering. Confirmation
uses `users.updatePasswordInTransaction` inside the SAME transaction as consumption — never
compose two independent service transactions. Concurrent same/sibling confirmations have one
winner; epoch checks also invalidate links after email/role/password changes or deletion.
Migration checksums, including V26, are pinned in `MigrationChecksumTest`.

#### V27 — blueprints

`blueprints` (Port.io-style user-definable entity kinds, v1.23.0):
identity columns denormalized for listing and uniqueness — `identifier` (≤100, the Port charset)
, `title` (≤100), nullable `description` (≤2000) and `icon` (a Port icon NAME) — plus ONE
`definition` TEXT holding the rest of the Port document (`schema`, `relations`,
`mirrorProperties`, `calculationProperties`, `aggregationProperties`, `ownership`) as JSON
encoded with `explicitNulls = false` (the `catalog_files.content`/`lenses.filters` precedent,
replaced whole on every save), `created_by` FK (`ON DELETE RESTRICT`, the V5/V20 shape),
epoch-millis timestamps, soft-delete, the partial unique index `uq_blueprints_identifier_active`
over `LOWER(identifier)` active rows (no case twins; a soft-deleted blueprint frees its
identifier — its `UNIQUE_CONSTRAINT_DETAILS` entry names the clash), and the created_by /
marked_as_deleted indexes. Relation and aggregation targets inside definitions are byte-exact
identifiers cascaded on rename by the service under the table lock (above). No content seed —
the two Port SYSTEM blueprints `_team`/`_user` arrive with V31 (below), as schema. V38 (2.10.0,
below) adds the `source_url`/`last_synced_at`/`synced_content` envelope to this same table,
written under this same lock.
Migration checksums, including V27, are pinned in `MigrationChecksumTest`.

#### V28 — entities

`entities` (instances of a blueprint, Phase 2 of the Port data-model move,
v1.24.0 — see `.claude/docs/port-data-model.md` "Entities"): `blueprint_id INTEGER NOT NULL
REFERENCES blueprints(id) ON DELETE RESTRICT` — a FOREIGN KEY to the blueprint's `id`, not its
identifier, so a blueprint RENAME never touches entities (relation targets stay byte-exact
identifiers inside `document`, the blueprint-target precedent); identity columns denormalized
for listing — `identifier` (≤200, Port's wider entity charset), `title` (≤200), nullable `icon`
(≤100) — plus `team TEXT NULL` holding the `team` value EXACTLY as sent (`"x"` or `["x","y"]`;
`NULL` = absent) and ONE `document TEXT NOT NULL` holding `{properties, relations}` via
`blueprintJson` (the same explicit-nulls-off encoding as `blueprints.definition`, replaced whole
on every save), `created_by` FK (`ON DELETE RESTRICT`, the V5/V20/V27 shape), epoch-millis
timestamps, soft-delete, the partial unique index `uq_entities_blueprint_identifier_active` over
`(blueprint_id, LOWER(identifier))` active rows (no case twins WITHIN one blueprint; the same
identifier is reusable across different blueprints since the index is scoped by `blueprint_id`;
a soft-deleted entity frees its identifier — its `UNIQUE_CONSTRAINT_DETAILS` entry names the
clash), and the `blueprint_id` / `created_by` / `marked_as_deleted` indexes. Relation targets
inside `document` are byte-exact `(blueprintIdentifier, entityIdentifier)` pairs cascaded on
identifier rename by the service under the two-table lock (above). No seed — the registry starts
EMPTY, like blueprints. Migration checksums, including V28, are pinned in
`MigrationChecksumTest`.

#### V29 — hierarchy relation

`ALTER TABLE blueprints ADD COLUMN hierarchy_relation
VARCHAR(100) NULL` (Phase 3 of the Port data-model move, v1.25.0 — see
`.claude/docs/port-data-model.md` "Toadie extensions"): an identity column beside
`definition`, so the stored Port document (`toDefinition()`'s output) stays byte-identical —
a future Port export drops the column rather than stripping anything out of the JSON. No
index, no CHECK: `BlueprintValidation.kt` enforces that a non-null value names a KEY of the
same row's `relations` with `many == false`; no cascade on relation rename, since the column
names a relation KEY of its OWN row, not another blueprint's identity. Read/written alongside
`definition` in `BlueprintService.insertRow`/`update`/`toResponse`, under the same V27 table
lock (a relation the value points at may be renamed/removed in the very definition being
saved). **Replaced by V34 (v1.32.0, phase 3 enhancement)**: this single-string column is
migrated to a JSON map supporting multiple hierarchies; see V34 below. Migration checksums,
including V29, are pinned in `MigrationChecksumTest`.

#### V30 — the Entity graph's own layout

`CREATE TABLE entity_graph_layouts`, a byte-copy of
V19+V24's `graph_layouts` shape (`user_id PK/FK ON DELETE CASCADE`, `mode`, `positions TEXT`,
`collapsed TEXT`, `updated_at`) behind the Entity graph page's own
GET/PUT `/api/v1/users/{id}/entity-graph-layout`. It is a SEPARATE table, not a shared row
with `graph_layouts`: the Backstage Graph page and the Entity graph page persist independent
documents, keyed by a different node-id grammar (`kind:namespace/name` vs.
`<blueprint>|<identifier>`), so one page's manual layout/fold state never leaks into the
other's. `users/GraphLayoutService.kt` is generalized to `GraphLayoutService(database, table:
GraphLayoutTable)` over an `abstract class GraphLayoutTable(name)`, with `GraphLayouts` and
`EntityGraphLayouts` as its two concrete Exposed table objects — `Database.kt` constructs and
publishes two independent service instances, one per table, both under the
`GraphLayoutServiceKey`/`EntityGraphLayoutServiceKey` pair. A **hard-delete table**, the same
exception class as V19 (`graph_layouts`) and `user_disabled_features`: a pure per-user
settings row whose PUT is a wholesale replace, no history worth keeping. Migration checksums,
including V30, are pinned in `MigrationChecksumTest`.

#### V31 — system blueprints

`ALTER TABLE blueprints ADD COLUMN is_system BOOLEAN NOT NULL
DEFAULT FALSE` (Phase 4 of the Port data-model move, v1.26.0 — see `.claude/docs/port-data-model.md`
"System blueprints"): a flag marking Port's seeded SCHEMA blueprints `_team` and `_user`. The two
rows are inserted idempotent via `ON CONFLICT (LOWER(identifier)) WHERE NOT marked_as_deleted DO
UPDATE SET is_system = TRUE`, adopting a pre-existing user-made `_team`/`_user` by flag only (the
definition is untouched; its next PUT must then include the base shape). **This is the ONE
documented exception to "no migration seeds blueprints"**: these two rows are SCHEMA (the V22
registry-seed posture), not workspace content; they count toward `MAX_BLUEPRINTS`. `created_by`
is `(SELECT MIN(id) FROM users)` — the V3 seed admin is the first-ever `users` row and users never
hard-delete, so it survives a renamed seed email (a subselect by email would return NULL and fail
the NOT NULL FK, refusing boot). `definition` is stored in `blueprintJson`'s canonical form
(schema/relations/mirrorProperties/calculationProperties/aggregationProperties in that order;
unset optionals ABSENT, never null) so a later service write is byte-identical — `_team`'s base
is `{schema: {}, relations: {parent → _team, single, optional}, hierarchyRelations: {"composition": "parent"}}`
and `_user`'s is `{schema: {email → string required}, relations: {team → _team, many, optional},
no hierarchyRelations}`. Protections live in `BlueprintService` under the V27 lock: delete is `409`
("a system blueprint"), identifier immutable and base shape not removable/reshapable (the
`validateSystemExtension` function, `400`), identifiers starting with `_` reserved on create
(`400`); ADMIN may extend (add properties/relations, set `hierarchyRelations`, add `ownership`).
Migration checksums, including V31, are pinned in `MigrationChecksumTest`.

#### V32 — Languages gains kotlin

A pure DATA adjustment to V22's seeded "Languages" tag
category (`tag_categories.tags`, one JSON array in TEXT — see V11 above): appends `"kotlin"`
via `tags::jsonb || '["kotlin"]'::jsonb`, never a wholesale replace, so an admin's own
additions/removals to that list otherwise survive. This is the conscious decision V22's own
paragraph asked the next seed migration to make, taken in the OPPOSITE direction of V22's
INSERT half: the predicate requires an ACTIVE `Languages` row (`NOT marked_as_deleted`), so an
admin's soft-deletion of the category is **not** undone and the row is **not** re-created; and
it skips entirely if any OTHER active category already holds `kotlin` (`NOT EXISTS … o.tags::jsonb
? 'kotlin'`), respecting an admin who moved the tag elsewhere under the one-category-per-tag
invariant (service-side only, no database backstop — the V11/V22 posture). Idempotent via the
same `? 'kotlin'` containment check on `Languages` itself. `tags` is read back exclusively
through `Json.decodeFromString` (`TagCategoryService.kt`) and never string-compared, so
PostgreSQL's `jsonb` round-trip re-serializing the array with spaces is immaterial. Migration
checksums, including V32, are pinned in `MigrationChecksumTest`.

#### V43 — regulatory-flag labels (2.17.0)

A pure DATA re-curation of V22's seeded `labels`
rows (V22's bytes stay immutable): it WIDENS `gdpr` and `pci-dss` from Resource-only to
Component + API + Resource, and INSERTS `banking-outsourcing` (Component/API/Resource),
`cash-flow-impact` (Component) and `dora-cif` (Component), each with the closed values
`["yes","no"]`. Two conscious decisions, in V32's direction: the widening touches ACTIVE rows
only (`NOT marked_as_deleted`) and REBUILDS `allowed_kinds` as existing ∪ new in canonical
`SUPPORTED_KINDS` order, so an admin's extra kinds and values survive and a soft-deleted
`gdpr`/`pci-dss` is never resurrected; each INSERT is guarded by `NOT EXISTS` over ALL rows
with that `LOWER(key)`, soft-deleted included, so a key an admin created, edited or deleted
stays as it is (the posture V22's paragraph recommended). Idempotent: the widening skips a
row already holding both kinds (`?&`), the INSERT skips an existing key. `allowed_kinds` is
read back exclusively through `Json.decodeFromString` (`LabelService.kt`,
`CatalogRegistryReader.kt`) and never string-compared, so PostgreSQL's `jsonb` round-trip
re-serializing the array with spaces is immaterial. Migration checksums, including V43, are
pinned in `MigrationChecksumTest`; `LabelTest` pins the widened kinds and the eleven keys.

#### V47 — `backstage.io/definition-at-location` annotation key (2.31.0)

A pure DATA seed of
V17's `annotation_keys` (V22's bytes stay immutable): it registers the well-known
`backstage.io/definition-at-location` key for the API kind only, so the default conversion
mapping's `definition_url` rule (`copy` codec, `url:` prefix) can write it on an exported API
without every export landing as a registry finding. V43's posture, not V22's: the INSERT is
guarded by `NOT EXISTS` over ALL rows with that `LOWER(key)`, soft-deleted included, so a key an
admin registered by hand (with whatever kinds), edited or deliberately deleted stays exactly as
it is and is never resurrected (V22's `ON CONFLICT DO NOTHING` targets the partial active-rows
index, so a soft-deleted twin did not conflict there). Idempotent: a second run inserts nothing.
`allowed_kinds` is read back exclusively through `Json.decodeFromString`. The key is not one of
the server-written `backstage.io/*` keys the registry refuses. The checksum is pinned in
`MigrationChecksumTest`; `AnnotationKeyTest` checks that the five seeded keys are present.

#### V50 — System type taxonomy (2.35.0)

A pure DATA re-curation of V22's seeded `entity_types`
row for `System` (V22's bytes stay immutable): the list moves from `product`/`capability` to the
six-value taxonomy `value-creation`, `shared-service`, `integration`, `data-and-reporting`,
`infrastructure-and-platform`, `external`, the same list the sample ontology's `system.type` and the
default conversion mapping's `copy` rule carry (a mismatch is `VOCABULARY_DRIFT` on every read of the
mapping). V22's idiom, not V43's: `ON CONFLICT (kind) WHERE NOT marked_as_deleted DO UPDATE` replaces
the ACTIVE row's list wholesale once, when V50 applies to a database, an admin's additions included (the UI is a
whole-document replace too), and the INSERT half covers a kind whose row an admin soft-deleted. Only
`System` changes. A stored catalog file still typed `product`/`capability` keeps its document and
shows a soft `TYPE_NOT_ALLOWED` finding on the Errors report until it is edited (registry rules are
soft on read, strict on the next strict save). The checksum is pinned in `MigrationChecksumTest`.

#### V48 — SSO identity and passwordless accounts

Three changes on `users`, no data rewrite and no
backfill (every existing row keeps its hash and reads as "no SSO link"). `password_hash` DROP NOT
NULL: a NULL hash is a PASSWORDLESS account, reachable only through its SSO link until an admin sets
a password (`security.md` "Passwordless accounts (V48)"). `sso_issuer VARCHAR(512)` and
`sso_subject VARCHAR(255)`, both nullable and bound by `ck_users_sso_identity_pair` (both set or both
NULL, `(sso_issuer IS NULL) = (sso_subject IS NULL)`); `ck_users_service_account_no_sso` forbids a
service account (V41) from carrying a link. The identity index `uq_users_sso_identity` over
`(sso_issuer, sso_subject)` is a FULL unique index, **the deliberate exception to the partial-index
idiom of "Freeing a unique business field on delete"**: a soft-deleted user keeps its link, so
deleting an account really revokes its SSO access and the same external identity cannot recreate it
unless an ADMIN releases the link (only `DELETE /users/{id}/sso` NULLs the pair, deleted rows included
— a data update that leaves the index and both CHECKs untouched). NULL pairs (every password-only account) never collide. Exposed: `Users.passwordHash` is
`.nullable()` and `ssoIssuer`/`ssoSubject` are new nullable columns; `User.passwordHash` is `String?`
with derived `sso`/`hasPassword` flags, surfaced on `UserResponse` and (`hasPassword`) `LoginResponse`.
`rotatePasswordIfHashMatches`/`countActiveWithPasswordHash` compare against a concrete hash, which a
NULL never equals, so the bootstrap seed checks are unchanged. The checksum is pinned in
`MigrationChecksumTest`; `PasswordlessAccountTest` pins the constraints and the index.

#### V49 — the SSO ID token with the session (provider sign-out)

One additive column,
`auth_sessions.id_token TEXT NULL`: the raw OIDC ID token the provider issued at the SSO sign-in,
kept so `POST /logout` can present it as `id_token_hint` to the provider's end-session endpoint
(`security.md` "SSO login (OIDC)", Sign-out). NULL for a password session, for a token over
`MAX_RETAINED_ID_TOKEN_CHARS` (8192) and for every pre-V49 row — those sign out locally only. No
backfill, no index, no CHECK, no data rewrite. It adds no table and no new hard-delete exception: the
token lives and dies with its `auth_sessions` row (logout `revoke` selects it `FOR UPDATE` and deletes
the row in the same transaction, so overlapping logouts hand it to exactly one; the login-time
expiry prune also deletes it). A user's `auth_version` bump makes the session unusable but does NOT
delete the row: the row, and its token, stay until its expiry and the next login-time prune. Refresh (`renew`) is an
UPDATE of `expires_at` only and keeps it. Only `AuthSessionService.revoke` ever selects the column.
The checksum is pinned in `MigrationChecksumTest`; `AuthSessionServiceTest` pins the single hand-out.

#### V51 — entity change history (2.37.0)

One new table, `entity_events`, the column-for-column twin of V23's `catalog_file_events` one
level up the ontology: `id SERIAL`, `entity_id INTEGER NOT NULL REFERENCES entities(id) ON DELETE CASCADE`, `user_id INTEGER NOT NULL
REFERENCES users(id) ON DELETE RESTRICT`, epoch-millis `created_at BIGINT`, `event_type VARCHAR(40)` (no CHECK — the Kotlin
`EntityEventType` enum `CREATED`/`UPDATED`/`SYNCED`/`DELETED` is the whitelist), `params TEXT` (the structured JSON map) and
`idx_entity_events_entity` (replaced by V67's `(entity_id, id)`). Declared as `object EntityEvents : EventLogTable("entity_events", "entity_id", EntityService.Entities)`
(`entities/EntityEventService.kt`), minted through `entities/EntityEvents.kt`. A **hard-delete table** like V23's, with the same vestigial
CASCADE (entities soft-delete, so a DELETED event outlives its entity); **only the newest `HISTORY_ENTRIES_KEPT` entries
of an entity stay** (2.88.0, "Event logs and conformance results keep the newest N"), the rest is immutable, except that an ADMIN can remove the recorded VALUES of an entry (2.79.0,
`security.md` "Redacting a History entry"; `redactedAt=<epoch millis>` marks it, the row stays). No backfill: an entity that predates V51 simply has no CREATED event. The params vocabulary:
`origin` (`import` for the import pipeline — REST import, the conversion import and every MCP write all go through `EntityImport.kt` —
`import-deferred` for pass two's restoration of the references pass one withheld, `restore` with
`restoredVersion=<n>` for a restored version (2.78.0), `cascade` for a referrer rewritten by a rename), the
cascade's `causeEntityId`/`causeBlueprint`/`causeFrom`/`causeTo`, the renamed entity's `cascaded=<n>`, CREATED's `blueprint`, and an
UPDATED/SYNCED event's field diff (`changed` — at most 40 paths, the rest counted in `more=<n>` — plus `<path>.from`/`.to`/`.added`/
`.removed`). The diff walks STORED fields only (`identifier`, `title`, `icon`, `team`, `properties.<id>`, `relations.<id>` and the
`sourceUrl` pseudo-field), never computed properties, `updated_at` or the sync stamp/baseline, per key: scalars carry `from`/`to`, lists of
scalars `added`/`removed` (a pure reorder records nothing); an object, an array of objects, a list item containing a comma, a value over 200
characters and every property whose CURRENT blueprint definition is document text — format `yaml`/`markdown`/`proto` (or list items of such a
format) or an inline `spec` — are reported by NAME only, and so is a property the current definition no longer declares (fail closed: it may
once have been document text); the value companions of one event share a 4,000-character budget in document order. The check uses the
current definition only, so a property that was document text under an EARLIER definition may have its old value recorded once, on the
first edit after its format was changed away from yaml/markdown/proto. A stored value that changed by more than ordering yet has no
added/removed/from/to (a duplicate dropped from a list, a stale one-to-one `"a"` becoming `["a"]`) is named too. See
"Entity mutations and product history" below.

#### V52 — ADR conformance (2.39.0)

Two new tables and one widened CHECK (`.claude/docs/conformance.md`). `integration_clients`'
scope CHECK (PostgreSQL's auto-generated `integration_clients_scope_check`, verified against a real server — it is NOT named in V42) is
dropped and re-added as `IN ('read', 'write', 'rules', 'report')`; V42's `ck_integration_clients_write_needs_service_user` already demands
a service user for every non-read scope, so it covers both new values unchanged and no row is rewritten. `conformance_rules` is the
mirror of Hammurabi's rules: `id SERIAL`, `key VARCHAR(40)` (unique, `uq_conformance_rules_key`), `adr_id`/`revision BIGINT`, `name`,
`status VARCHAR(32)` (a token, no CHECK), `deleted BOOLEAN`, `url`, `superseded_by`, `scope_query TEXT`, `mode`, `comply_by`, the whole
scope/enforcement/overrides as `document TEXT` (no JSONB in the Exposed setup), the reconciler's `scope_health`/`undetermined_count`/
`last_reconciled_at`, `pushed_by BIGINT REFERENCES users(id) ON DELETE RESTRICT` (the key's service account, matching `users.id`'s
`BIGSERIAL`) and the epoch-millis `created_at`/`updated_at`. `conformance_records` is the membership history: `rule_id INTEGER
REFERENCES conformance_rules(id)` and `entity_id INTEGER REFERENCES entities(id)` (both `ON DELETE RESTRICT`, matching the `SERIAL`
ids), `entered_at`, `left_at` (null = open), `team TEXT` (the effective team list as JSON), the partial unique
`uq_conformance_records_open (rule_id, entity_id) WHERE left_at IS NULL` (one open record per pair; since 2.42.1 a
re-entry REOPENS the newest closed record of the pair that holds no `conformance_results` row — V52's comment "a
re-entry is a NEW row" describes 2.39–2.42.0 and the migration is byte-immutable — and inserts a NEW row only when every
closed record holds a result) and
`idx_conformance_records_entity_open (entity_id) WHERE left_at IS NULL`. **Both are on the hard-delete exceptions list:** the rules
table is a MIRROR whose soft delete is Hammurabi's own `deleted` flag (a `WITHDRAWN` push), kept and never removed; the records table
is append-only membership HISTORY closed by `left_at` and never deleted, so a re-entering entity's earlier record
survives when it holds evidence (an evidence-free closed record is reused by the reopening, which is what bounds the
table at rules x entities plus the evidence-bearing rows; the reopen is ONE constant-text statement in the rule's locked
write and rewrites no row of `conformance_results`, the only table that references a record) — neither
has a `marked_as_deleted`. **The conformance writer lock:** every write to `conformance_rules` (a push, and each rule's membership
write in the reconciler) AND, since 2.41.0, the reconciler's refresh of the repository index (`refreshRepositoryIndex`,
which writes `conformance_repositories` only) AND, since 2.40.0, each attestation write (`ConformanceService.attest`,
which inserts one `conformance_results` row and writes
`conformance_rules` not at all, but resolves entity, rule and open record INSIDE the lock so its three `409` verdicts are exact against a concurrent
push, withdrawal or reconciler close — the first lock a conformance writer takes, so no cycle exists) AND, since 2.41.0,
each runner result batch (`ConformanceService.reportResults`, ONE locked transaction per batch with a constant number of
set-based statements whatever the batch size — six reads (the identity fold is one of them), the multi-row `insertRows`
(at most seven chunks) and up to three flag statements (the reporting key's discount flag, then the re-check read and
clear), never one per row — opened only when a row passed its own bounds) AND each re-check request (`requestRecheck`,
which sets `conformance_records.recheck_requested_at`; the batch's accepted PASS/FAIL clears it inside the same locked
transaction, and, since 2.42.0, a push or a reconciler write that changes a record's mode in force drops that record's
pending request in `syncRecordEnforcement`, in the writer's own transaction) AND, since 2.42.0, the override mirror (a
push replaces the rule's `conformance_overrides` rows and syncs its open records' enforcement in the same locked
transaction; the reconciler syncs them in its membership write) AND the waiver push
(`ConformanceService.replaceWaivers`: the head and the identity keys are read outside the lock and a stale push is
answered there, otherwise it re-reads the head, checks the 64 MiB cap, replaces the rule's `conformance_waivers` rows
and stamps the rule's `waivers_*` columns in ONE locked transaction) runs under
`lockingTransaction(database, "LOCK TABLE conformance_rules IN SHARE ROW EXCLUSIVE MODE")`. It does
NOT join the blueprints-before-entities protocol: conformance never writes `blueprints` or `entities`, and a scope is evaluated over a
committed snapshot OUTSIDE any transaction. The query check that precedes a push runs before the lock, never inside it. The checksum
is pinned in `MigrationChecksumTest`.

#### V53 — conformance results (2.40.0)

`conformance_results` is the evidence (appended to, and trimmed to the newest N since 2.88.0) of who judged what and when: `id SERIAL`, `record_id
INTEGER REFERENCES conformance_records(id) ON DELETE RESTRICT`, `source VARCHAR(12)` (`ATTESTATION`; `RUNNER` in a later phase) and `verdict
VARCHAR(10)` (`PASS`/`FAIL`) — neither with a CHECK, the Kotlin constants are the whitelist so a later phase adds a value without a constraint
swap — `checked_at BIGINT`, `evidence_url`/`note VARCHAR(2000) NULL`, `reporter_id BIGINT REFERENCES users(id) ON DELETE RESTRICT`,
`reporter_name VARCHAR(100)` (a SNAPSHOT of `users.name` at write time) and `created_at`, with `idx_conformance_results_record (record_id,
source, checked_at DESC, id DESC)` for the "newest result of a record from one source" read. **It is on the hard-delete exceptions list** with
the `entity_events` justification: rows are never updated (the redaction of 2.79.0 is `entity_events`' alone), it has no `marked_as_deleted`, and since 2.88.0 the newest
`CONFORMANCE_RESULTS_KEPT` per record and source stay, with what every status read needs ("Event logs and conformance results keep the newest N"). A result stays with its record
after the record closes — it IS the history. The runner-only members (`check_id`, `run_id`, the
unique `(run_id, record_id)`) are deliberately NOT here: they arrive with the migration of the phase that exercises them. The same file adds
`conformance_rules.cadence_days INTEGER NULL`, backfilled from `document` (`enforcement.manual.cadenceDays`, for MANUAL rows only — a
same-revision resync never rewrites a row, so a database holding phase-1 rules needs it) and guarded by the named
`ck_conformance_rules_manual_cadence CHECK (mode <> 'MANUAL' OR cadence_days IS NOT NULL)` (named so a later phase can drop it by name, V42's
lesson). No `conformance_records` row is rewritten. The checksum is pinned in `MigrationChecksumTest`.

#### V54 — conformance runner (2.41.0)

The runner's side of the results (`.claude/docs/conformance.md`). `conformance_results` gains `check_id VARCHAR(64) NULL` and
`run_id VARCHAR(128) NULL` (a runner result sets both, every attestation and every earlier row neither:
`ck_conformance_results_runner_members CHECK ((check_id IS NULL) =
(run_id IS NULL))`), the partial unique `uq_conformance_results_run (reporter_id, run_id, record_id) WHERE run_id IS NOT
NULL` (the retry key: one row per reporter, run and
record) and two partial head indexes `idx_conformance_results_runner_decisive` / `idx_conformance_results_runner_error`
over `(record_id, check_id, checked_at DESC, id DESC)`
`WHERE source = 'RUNNER'` and `verdict IN ('PASS', 'FAIL')` / `verdict = 'ERROR'` (the read's literal predicate is the
same text, so the probe stays exact whatever a writer admits), so that the newest PASS/FAIL and the newest ERROR of a
record for one check are each an index-ordered
top-1 (the SQL carries `'RUNNER'`, `'ERROR'`, `'PASS'`, `'FAIL'` as LITERALS: a bound parameter cannot prove a partial
index's predicate; `ConformanceLatestHeadSqlPlanTest` pins the
plans). `conformance_rules` gains `check_id VARCHAR(64) NULL` and `freshness_days INTEGER NULL`, backfilled from
`document` for AUTOMATED rows only (the V53 `cadence_days`
precedent and its jsonb-cast safety argument), with the named `ck_conformance_rules_automated_check CHECK (mode <>
'AUTOMATED' OR (check_id IS NOT NULL AND freshness_days IS
NOT NULL))` and `idx_conformance_rules_check (check_id) WHERE check_id IS NOT NULL`; every push writes both columns from
the rule's `automated` block and clears them on a
MANUAL push. `conformance_records` gains `recheck_requested_at BIGINT NULL`. And a new table `conformance_repositories
(entity_id INTEGER PRIMARY KEY REFERENCES entities(id)
ON DELETE CASCADE, repository VARCHAR(500) NOT NULL)` with `idx_conformance_repositories_repository`: **it is on the
hard-delete exceptions list as a DERIVED index, not a
business entity** — the reconciler replaces its rows in every admitted cycle that has an ACTIVE rule to equal the
entities' configured string property as of that cycle (so a changed value is deleted and
inserted, a soft-deleted entity's row is deleted, and a row dies with its entity), it is never edited by a request, and
it carries no history worth keeping. Its refresh is a
conformance writer: it reads the projection first, in its own read transaction, then writes under
`lockingTransaction(database, "LOCK TABLE conformance_rules IN SHARE ROW
EXCLUSIVE MODE")`, the same lock order as every other conformance writer (the first lock it takes, so no cycle exists).
No existing row is rewritten but the rule backfill. The
checksum is pinned in `MigrationChecksumTest`.

#### V55 — conformance waivers and overrides (2.42.0)

One file holds the WHOLE of phase 4 and is final after the slice that ships it (the waiver tables exist from the first
slice, the waiver push of the second writes them).
`conformance_overrides (rule_id INTEGER REFERENCES conformance_rules(id) ON DELETE RESTRICT, blueprint_key VARCHAR(100), identifier_key VARCHAR(400), mode VARCHAR(10), check_id VARCHAR(64) NULL, freshness_days INTEGER NULL, cadence_days INTEGER NULL)`,
the primary key `pk_conformance_overrides (rule_id, blueprint_key, identifier_key)` and the named
`ck_conformance_overrides_mode` (a MANUAL row has its cadence, an AUTOMATED one its check id and window), is a DERIVED
mirror of `conformance_rules.document` -> `overrides` (`document` stays the source of truth): the identity is stored
FOLDED by PostgreSQL `lower()` (400 because lower-casing may lengthen a character) and compared with
`lower(blueprints.identifier)` / `lower(entities.identifier)`, `findByIdentity`'s comparison (both sides folded by the
database since 2.42.1); the push folds with `lower(?)` in SQL (never Kotlin's `lowercase()`, which differs for
non-ASCII) and drops a second spelling that folds to the same key (`ON CONFLICT DO NOTHING`), the migration's backfill
folds with `lower` too, and the backfill reads the stored documents through the same `CAST(document AS jsonb)` V53 and
V54 argue is safe. `conformance_records` gains `mode`, `check_id`, `freshness_days`, `cadence_days` (all NULL) and
`overridden BOOLEAN NOT NULL DEFAULT FALSE` — the enforcement IN FORCE for the record, kept by `syncRecordEnforcement`
(a rule push and the reconciler's membership write) — with the named
`ck_conformance_records_open_mode CHECK (left_at IS NOT NULL OR mode IS NOT NULL)` (an open record always has its mode;
a record that closed before V55 keeps NULLs), `ck_conformance_records_mode` (each mode has its own block) and
`idx_conformance_records_due (check_id) WHERE left_at IS NULL AND mode = 'AUTOMATED'`, the due-work read's driver (both
terms are literals in its SQL). **Upgrade edge (2.42.1):** a pre-2.42 stored document whose two overrides PostgreSQL
`lower()` folds into ONE key (spellings Kotlin's `lowercase()` kept apart: a word-final capital `Σ` against an ordinary
small `σ`, `xΣ` against `xσ`) kept only the FIRST as a row at the backfill (`ON CONFLICT DO NOTHING`) while its
`document` still lists both; the mirror therefore holds one of them, and a re-push of that document is now a `400`
"overrides must not name an entity twice" until the duplicate is removed. The migration rewrites every open record (its
backfill is the one statement `syncRecordEnforcement` runs, written out, including the dropped re-check request of a
record an override turns MANUAL): `conformance_records` stays append-only HISTORY, and rewriting the enforcement columns
of an OPEN record is not a change of that history (`conformance_results` is untouched). `conformance_rules` gains
`waivers_revision BIGINT NULL` (NULL = no set was ever pushed, so a first push of any revision applies),
`waivers_updated_at BIGINT NULL` and `waivers_bytes BIGINT NOT NULL DEFAULT 0` with the named
`ck_conformance_rules_waivers_bytes CHECK (waivers_bytes >= 0)` (the running total of the rule's stored waiver text,
maintained by the push that replaces its set, so the 64 MiB total cap is a SUM over at most `maxRules` rule rows under
the lock and never a scan of every waiver), and
`conformance_waivers (id BIGINT GENERATED ALWAYS AS IDENTITY, rule_id, waiver_id, blueprint, identifier, blueprint_key, identifier_key, until VARCHAR(10), reason VARCHAR(2000), approved_by VARCHAR(50), url VARCHAR(2000))`
holds the latest set with the named `ck_conformance_waivers_until` (the canonical `YYYY-MM-DD` shape), the unique
`uq_conformance_waivers_entity (rule_id, blueprint_key, identifier_key)` (at most one waiver per entity in a rule; its
`409` wording is in `plugins/ErrorHandling.kt`) and `idx_conformance_waivers_identity (blueprint_key, identifier_key)`. **The
waiver byte measure (`waiverBytes`, defined once in `ConformanceWaivers.kt`):** the UTF-8 octet length (PostgreSQL's
`octet_length`) of the six text members a push stores for a waiver — `blueprint`, `identifier`, `until`, `reason`,
`approved_by`, `url`; the numeric `waiver_id` and the two derived `*_key` columns are not counted.
`conformance_rules.waivers_bytes` is the sum over the rule's set, written by the push that replaces it in the same
transaction, and the D3 cap (64 MiB of waiver text across all rules, the typed `urn:toadie:conformance-registry-full`
`400`) is checked under `LOCK_CONFORMANCE_RULES` as `SUM(waivers_bytes)` of the OTHER rules' rows (at most `maxRules`
rows) plus the new set's, so this rule's old value is replaced, not added to. The waiver identity keys are folded by
PostgreSQL `lower(?)` exactly like the overrides' (`foldIdentities`), and two spellings that fold together are a `400`
duplicate (the contract's "at most one waiver per entity"), judged before the unique index could ever answer a `409`. **The
waiver `id` is a BIGINT identity, not SERIAL:** every applied push deletes and re-inserts the rule's whole set (up to
1000 rows), so an int4 sequence would be exhausted within days at the per-key rate limit and every later non-empty push
would answer 500 (V55 was edited for this before it was ever applied to a persistent database; its pin was re-taken). **Both
new tables are on the hard-delete exceptions list:** `conformance_overrides` is a derived mirror that can always be
rebuilt from `document`, and `conformance_waivers` is the LATEST pushed set whose PUT is a wholesale replace (the
request, the decision and the expiry are Hammurabi's history), so neither carries `marked_as_deleted` nor history worth
keeping. Both are in the `ontology` storage group (`StorageCollectorsTest`). The checksum is pinned in
`MigrationChecksumTest`; `ConformanceEnforcementBackfillTest` runs both backfill statements verbatim from the classpath
over wrong sentinels.

#### V56 — the closed-records index (2.42.1)

No table or data change. `idx_conformance_records_closed (rule_id, entity_id, id) WHERE left_at IS NOT NULL` serves the
reconciler's reopen probe (`ConformanceReconciler.REOPEN_RECORDS_SQL`: for ONE rule, the newest closed record without a
result of each joining entity — "Conformance" above): every other index of `conformance_records` covers OPEN rows only,
and closed history is the bulk of the table, so without it every rule write that has joiners (up to `maxRules` of them
in the first cycle, each under the writer lock) would scan the whole table. The same migration drops V54's
`idx_conformance_rules_check (check_id) WHERE check_id IS NOT NULL`: nothing has read it since V55 moved the due-work
read onto the record's own `check_id` (`idx_conformance_records_due`), so every push only paid to maintain it (V54
itself is byte-immutable and keeps creating it). `ConformanceReopenSqlPlanTest` pins the plan under the default planner
settings over skewed data (300 rules x 6 entities x 40 closed rows): the probe reaches the closed rows through the index
and never sequentially scans the table. The checksum is pinned in `MigrationChecksumTest`.

#### V68 — closed records by check id (2.90.0)

`idx_conformance_records_closed_check ON conformance_records(check_id, rule_id) WHERE left_at IS NOT NULL` serves the reach
lookup of a bound `report` key's batch (T-CR-13, `conformance.md` "Reporting results"): "does this rule hold a closed
record with this check id", asked for up to 200 pairs in one statement under `LOCK_CONFORMANCE_RULES`. V56's index
finds a rule's closed records but does not carry `check_id`, so the probe would read all of them. Partial over closed
rows, so updates of open records do not pay for it. No table and no data change. `ConformanceReachSqlPlanTest` pins the plan.

#### V57 — the conformance revision reset (2.45.0)

One nullable column, no data change: `conformance_rules.revision_reset_at BIGINT NULL`. NULL = the rule's revision floor
is in force (every row that exists before it and every row after an applied push); non-NULL = an ADMIN reset at that
instant waits for its next push, which applies whatever its revision and writes NULL back
(`ConformanceService.pushRule`, "Revision reset" in `.claude/docs/conformance.md`). The waiver set's floor is reset
through `waivers_revision = NULL`, which V55 already reads as "no set was ever pushed, so a first push of any revision
applies" — **`waivers_revision` NULL therefore means "none pushed OR reset"**. The stored rule content is never touched
by the reset. The checksum is pinned in `MigrationChecksumTest`.

#### V58 — a report key's check ids (2.45.0)

One additive column, `integration_clients.check_ids TEXT NULL`: the SORTED, distinct JSON array of 1-50 check ids a
`report` key may name (the push grammar `^[a-z0-9][a-z0-9._-]{0,63}$`), validated by the application
(`validatedClientCheckIds`) and stored as text like the table's other small documents. `NULL` on a `report` row means
UNRESTRICTED — every row that exists when the migration runs stays that way, and an admin binds it later; the
application refuses to CREATE a report key without ids. The named
`ck_integration_clients_check_ids_report_only CHECK (check_ids IS NULL OR scope = 'report')` keeps any other scope from
carrying a list. No index: it is read once per authenticated request with the client row. The checksum is pinned in
`MigrationChecksumTest`.

#### V59 — discounting a report key's results (2.45.0)

One additive column, `integration_clients.results_discounted_at BIGINT NULL` (epoch millis; `NULL` = the key's results
count) with the named
`ck_integration_clients_results_discount_report_only CHECK (results_discounted_at IS NULL OR scope = 'report')`. The
discount works at READ time and writes nothing to `conformance_results`: the four runner-head probes (the two of
`newestRunnerHeadSql` and the two of the due-work SQL) filter
`y.reporter_id NOT IN (SELECT service_user_id FROM integration_clients WHERE results_discounted_at IS NOT NULL)`, an
UNCORRELATED subquery PostgreSQL plans as a hashed SubPlan beside the existing index conditions —
`ConformanceLatestHeadSqlPlanTest` and `ConformanceDueSqlPlanTest` EXPLAIN both shapes and assert the
`Limit -> Index Scan` under a flood of discounted rows survives (no Seq Scan, no Sort inside the probe). The discount
may be set and cleared on a REVOKED key (a leaked key's rows are exactly what it is for). Setting it runs in
`lockingTransaction(database, LOCK_CONFORMANCE_RULES)` (the first lock, then the client row's `FOR UPDATE`; a result
batch takes the rules lock only, so no cycle exists) and re-stamps `conformance_records.recheck_requested_at` on the
open AUTOMATED records whose newest PASS/FAIL runner result is the key's (`restampRechecksClearedBy`); a result batch
reads the flag under the same lock. The checksum is pinned in `MigrationChecksumTest`.

#### V60 — the saved-query check flag (2.46.0)

One column and one index, no data change: `entity_queries.is_check BOOLEAN NOT NULL DEFAULT FALSE`, the named
`ck_entity_queries_check_public CHECK (NOT is_check OR visibility = 'PUBLIC')` (a PRIVATE row can never carry the flag —
`visibility` has no CHECK of its own since V35, so this one ties the two columns together behind the service) and the
partial `idx_entity_queries_active_checks (id) WHERE is_check AND NOT marked_as_deleted`, which the Errors report's
`ORDER BY id LIMIT 10` reads. The flag has ONE writer, `SavedEntityQueryService.setCheck` (ADMIN, PUBLIC rows only),
plus the clear-with-the-write rules of `update`/`delete` ("Check queries" in `.claude/docs/entity-query-language.md`). **The
flag write holds a table lock, and the creator's PUT/DELETE take the conflicting one FIRST:** `setCheck` runs in
`lockingTransaction(database, "LOCK TABLE entity_queries IN SHARE ROW EXCLUSIVE MODE")` (the `ConversionMappingService`
cap idiom) so two concurrent marks cannot both pass the count against `MAX_ERROR_CHECKS` (10), and it reads the row
`FOR UPDATE`. The creator's `update`/`delete` read the same row `FOR UPDATE` too, but inside
`lockingTransaction(database, "LOCK TABLE entity_queries IN ROW EXCLUSIVE MODE")` — `ROW EXCLUSIVE` conflicts with
`SHARE ROW EXCLUSIVE`, so the two sides queue BEFORE either holds a row. (Reading the row first and then updating
deadlocked: the creator held the row lock and waited on its UPDATE's `ROW EXCLUSIVE` behind the mark's table lock while
the mark waited for the row — `40P01`, a `500`, fixed in 2.46.0 and pinned by the two `pg_locks`-barrier races in
`EntityQueryCheckFlagTest`.) The row lock still orders a flag write against a visibility flip to PRIVATE, so the table
CHECK can never fire. **The per-user cap rides the same lock (2.67.0):** `SavedEntityQueryService.create` runs in
`lockingTransaction(database, "LOCK TABLE entity_queries IN SHARE ROW EXCLUSIVE MODE")` — the first statement, before
any row lock, so it follows the order above (it conflicts with a creator's `ROW EXCLUSIVE` and with the flag write
before either holds a row) — then counts the caller's ACTIVE rows (`created_by = caller AND NOT marked_as_deleted`)
against `MAX_SAVED_ENTITY_QUERIES_PER_USER` (100) and inserts; two parallel creates at 99 therefore give one `201` and
one `400` (`EntityQueryCapTest`). The refusal is the typed `400` `urn:toadie:saved-query-limit`; **at the cap a
duplicate active name of the caller (case-folded, the unique index's own comparison) is still the `409`** — the insert
is attempted and the index answers — because the sample loader relies on it. Only the create is refused: `update` and
`delete` never count, so a user above the cap (rows from before it) keeps, edits and deletes theirs, and a soft delete
frees a place. No migration: the count reads the existing `created_by` index. The Errors report's own reads and the list
take no table lock. The checksum is pinned in `MigrationChecksumTest`.

#### V61 — the deleted-identity index (2.46.0)

One index, no data change:
`idx_entities_deleted_identity ON entities(blueprint_id, LOWER(identifier)) WHERE marked_as_deleted`. The conformance
history reads follow an entity's IDENTITY (`.claude/docs/conformance.md` "The history follows the identity"): besides
the live entity's own records they read the records of SOFT-DELETED entities with the same blueprint row and
`lower(identifier)`, the comparison V28's `uq_entities_blueprint_identifier_active` enforces for active rows. That index
covers active rows only and a soft-deleted entity keeps its row for ever, so without this partial one the twin lookup
would read the blueprint's whole history of deleted entities per read. `ConformanceHistorySqlPlanTest` EXPLAINs the
shipped count and rows statements (`HISTORY_COUNT_SQL`, `historyRowsSql`, which carry `HISTORY_TWIN_ENTITIES_SQL` as a
subquery) over 30,000 deleted rows and pins the index in both. The predicate is the bare column, so the statement's
`e.marked_as_deleted` proves it. Nothing here widens a write: the history reads are pure reads, and soft delete, the
cooperating-writer protocol and the exceptions list are unchanged. The checksum is pinned in `MigrationChecksumTest`.

#### V62 — `NOT_APPLICABLE` (2.52.0, contract change request A-CR-1)

No data is rewritten. `conformance_results.verdict` (V53: `VARCHAR(10)`, no CHECK, no view or function over it, and no
other table stores a verdict) is widened to `VARCHAR(16)` because `'NOT_APPLICABLE'` is 14 characters, and the partial
index `idx_conformance_results_runner_decisive` (V54), whose predicate named PASS and FAIL, is dropped and created again
UNDER THE SAME NAME over `source = 'RUNNER' AND verdict IN ('PASS', 'FAIL', 'NOT_APPLICABLE')` (a partial index's
predicate cannot be altered in place, so the index is dropped and created again; the plan tests and `conformance.md`
name the index; the VARCHAR widening itself is binary-coercible and rewrites neither the table nor
`idx_conformance_results_runner_error`, which tests `verdict = 'ERROR'` and stays as it is).
`idx_conformance_results_runner_error` is unchanged: ERROR stays the one non-decisive verdict. V62 rebuilds the decisive
index inside one migration transaction whose `DROP INDEX` and `ALTER TABLE` hold an exclusive lock on the append-only
`conformance_results`, so writes block for the build time at deploy, which is acceptable under the Recreate rollout. The
reads carry the literal verdict list from the one constant `decisiveVerdictSqlList()` (a bound parameter cannot prove a
partial index's predicate), and `ConformanceLatestHeadTest` pins the list against V62's predicate. The checksum is
pinned in `MigrationChecksumTest`.

#### V63 — source reviews (2.64.0)

One additive table,
`entity_sources (source_key CHAR(64) PRIMARY KEY, source_url VARCHAR(2048) NOT NULL, reviewed_at BIGINT NOT NULL, reviewed_revision VARCHAR(64) NULL)`:
one row per Source location (`port-data-model.md` "Source locations"), keyed by the lowercase hex SHA-256 of the exact
address, recording the last moment a location was reconciled with its file and — when the client knew it — the
repository commit id the file was read at. It is NOT a copy of the location: the list stays derived, a location exists
only while an active entity carries its address, and the row is read only by the keys of the page being served
(`inList`). `source_url` is stored beside the key so a row can be matched back to its address without the entities
(never exposed, never logged); `reviewed_revision` is `NULL` when only a time is known. Written by exactly one statement
— `EntitySourceService.review`'s `upsert` inside one transaction that first locates an ACTIVE entity of the key — so a
review of nothing is refused. No entity write path touches it (a per-entity sync never reviews; `EntityWriteSitesTest`
passes unedited), it takes no lock of the cooperating-writer protocol (a single-row upsert on its own primary key), and
it is **on the hard-delete exceptions list**: a pure state row whose PUT is a wholesale replace (the `graph_layouts`
class), nothing in it is a business record or history worth keeping, and an orphan row — its last entity deleted — is
harmless (no read joins it to anything it does not match by key). Since 2.65.0 the source sync's apply prunes it: after
a run, `EntitySourceService.pruneReview` deletes the row of the location the run touched (the address itself, and the
address a re-linked entity moved away from) in ONE statement guarded by `NOT EXISTS` over the active entities carrying
the address — so a review is never removed while an entity still needs it, an entity linked in the very same instant at
worst loses an advisory record (the badge then falls back to the entities' own stamps), and a failing prune is logged
and never fails the run. A later re-link of the same address therefore never reads "changed" against a review nobody
could see. Unlinking or deleting through the single-entity routes still leaves an orphan, harmless as before. In the
`ontology` storage group (`StorageCollectorsTest`). The checksum is pinned in `MigrationChecksumTest`.

#### V64 — entity versions (2.70.0)

One new table, `entity_versions (entity_id INTEGER NOT NULL → entities ON DELETE CASCADE, version INTEGER NOT NULL,
event_id INTEGER NULL → entity_events ON DELETE SET NULL, created_by INTEGER NULL → users ON DELETE RESTRICT, created_at
BIGINT NOT NULL, origin VARCHAR(20) NOT NULL, changed_fields INTEGER NULL, identifier VARCHAR(200), title VARCHAR(200),
icon VARCHAR(100) NULL, team TEXT NULL, document TEXT NOT NULL, PRIMARY KEY (entity_id, version))` with three CHECKs
(`version >= 1`; `changed_fields IS NULL OR >= 1`; `(origin = 'BASELINE') = (created_by IS NULL)`) and NO other index —
the primary key serves the timeline, one version, `MAX(version)`, the prune range and the delete. The content columns
are a byte copy of the entity's own (`sourceUrl` and every computed value are deliberately NOT stored); TEXT rather than
`jsonb`, which refuses `\u0000` and lone-surrogate escapes that `entities.document` accepts. `origin` has no CHECK (the
Kotlin `EntityVersionOrigin` enum is the whitelist, the V51 idiom). **The baseline:** the migration's one `INSERT ...
SELECT` gives every ACTIVE entity version 1 — origin `BASELINE`, no actor, no History entry, `created_at` = the
migration instant — and rewrites no existing row (soft-deleted entities get none); it runs at boot before the app
serves, under the single-replica Recreate rollout, so nothing waits on it. Its running time is read from
`flyway_schema_history.execution_time` (`WHERE version = '64'`); it is a single insert bounded by the 16 MiB
active-workspace cap (at most 10,000 rows). `EntityVersionBaselineTest` replays the seed statement verbatim from the
classpath inside a rolled-back transaction. In the `ontology` storage group; `ws.rows` counts every row
(`StorageCollectorsTest`). The checksum is pinned in `MigrationChecksumTest`. The rule, the retention window and the
operator knobs are "Entity versions" below. Measured 2026-12-19 on a disposable stack with 9,941 entities
(`probe:ontology`, one run each): V64 took 66 ms (`flyway_schema_history.execution_time`) and wrote 6.4 MB; importing
9,990 documents took 48.3 s against 46.3 s on 2.69.0; renaming a `_team` with 245 referrers took 369 to 500 ms against
317 to 376 ms.

#### V44 — blueprint tiers (2.18.0)

One additive column, `blueprints.tiers TEXT NOT NULL DEFAULT
'{}'` — the `hierarchy_relations` (V34) idiom: a Toadie-only JSON object stored BESIDE the Port
`definition`, never inside it (`{"blueprint":n,"properties":{..},"relations":{..}}`, see
`port-data-model.md` "Tiers"). No existing row changes (every row reads as "no tiers"), no
backfill, no index, and no CHECK: the 1..4 range and the key-existence rules are
request-validation (`blueprints/BlueprintTiers.kt`), the registry-is-the-whitelist posture.
The column is written by exactly the paths that write `hierarchy_relations` — `insertRow` and
`BlueprintSync.replaceRow`, under the V27 lock — and read by `toResponse`, `activeRows` and
`EntityService.loadActiveBlueprints` (for the query engine); it is never part of the V39
ontology-revision inputs beyond the bump every blueprint write already does. Decoded
exclusively through `blueprintJson.decodeFromString`, never string-compared. The checksum is
pinned in `MigrationChecksumTest`.

#### V45 — conversion mappings

One new registry table, `conversion_mappings`: `id`,
`name VARCHAR(100)`, `document TEXT` (the mapping document RE-SERIALISED as compact JSON, `schemaVersion` 1 —
`conversion/MappingDocument.kt`; not the bytes the admin sent: whitespace is dropped, escapes are
normalised, and a duplicated key collapses to its LAST value because the JSON reader cannot report
duplicates), `created_by` (FK `users`), `created_at`/
`updated_at` (epoch-millis `BIGINT`, the V27/V35 idiom — not `TIMESTAMPTZ`), `marked_as_deleted`;
the partial unique index `uq_conversion_mappings_name_active` over `LOWER(name)` for active rows
(a soft-deleted mapping frees its name; its 409 wording is in `plugins/ErrorHandling.kt`'s
`UNIQUE_CONSTRAINT_DETAILS`). **No row is seeded**: the default mapping is
`sample-data/port/commerce-payments/mapping/backstage.json`, loaded by `mapping/load.sh`, never by a
migration. No CHECK constraints — the caps (20 active rows, 256 KiB per document, 100 characters per
name) are service rules. Stored-JSON rules: the column holds only what the strict parser accepted
(no `null` member anywhere, no unknown member), and from the first save on it round-trips
byte-identically (`GET`, then `PUT` of the same document, stores the same text); `schemaVersion` is part of the
document, not a column — a stored document whose version the
running server does not support (a future downgrade) still reads, with a `SCHEMA` finding at
`/schemaVersion`, and is never rewritten. The service writes under a `SHARE ROW EXCLUSIVE` lock on
`conversion_mappings` only for `create`'s cap check (the `labels` precedent); its validation reads
(`BlueprintService.activeRows`, `CatalogRegistryReader.loadSnapshot`) run inside the write's own
transaction WITHOUT any lock — a mapping stores names the validator re-checks on every read, so a
concurrent blueprint or registry edit surfaces as a recomputed finding (like a stale entity), never
as a failed write. The registry is capped at 20 rows, so its reads (and the snapshots the validator
needs) sit outside the whole-workspace read ledger. The Port Errors report reads the table directly
inside its own read transaction (`conversion/MappingErrors.kt` `loadStoredMappings`, the
`loadVisibleSavedQueries` idiom); since 2.39.0 it reads `conformance_rules`' scalar columns (never `document`; at most `conformance.maxRules` rows)
the same way, only while conformance is enabled (`conformance/ConformanceErrors.kt` `loadStoredRuleHealth`); since
2.68.0 it also reads `conformance_repositories` joined to active entities and blueprints (scalar columns only,
`conformance/ConformanceSharedRepositories.kt` `loadSharedRepositories`) for the addresses more than one entity holds,
under the same gate. The checksum is pinned in `MigrationChecksumTest`.

- `V33__seed_hierarchies` — seeds the new `HIERARCHY` dictionary (V7's table, a third `Dictionary`
  enum value) with the single value `composition` (position 0, the V8/V16 conflict idiom). NO
  default flag — `Dictionary.usesDefault` is false for HIERARCHY, and `validateDictionaryUpdate`
  rejects flagged items on it (the LIFECYCLE branch). `composition` is the one entity hierarchy
  the pre-1.32 single blueprint `hierarchyRelation` always described; V34 (below) backfills every
  existing pointer into this seeded map entry. Since V34 every blueprint write's `hierarchyRelations`
  keys must be ACTIVE entries here, and `DictionaryService.replace` refuses (409, naming the
  referrers) to remove or rename a value an active blueprint still names — see "Blueprint targets
  under concurrency (V27)" for the lock it takes to make that check hold.

#### V34 — hierarchy relations map

`ALTER TABLE blueprints ADD COLUMN hierarchy_relations TEXT NOT
NULL DEFAULT '{}'` (v1.32.0 — parallel entity hierarchies, see `.claude/docs/port-data-model.md`
"Toadie extensions"): ONE JSON object in TEXT (the `catalog_files.content`/`lenses.filters`
precedent, replaced whole on every save) mapping a hierarchy identifier — an ACTIVE value of the V33
`HIERARCHY` dictionary — to the relation key that is the entity's parent link in THAT hierarchy;
`{}` = the blueprint takes part in no hierarchy (ABSENT on the wire). The migration then backfills
`json_build_object('composition', hierarchy_relation)` into every row whose V29 pointer is set
(soft-deleted rows included — harmless, the column is replaced whole on the next save) and DROPS
`hierarchy_relation`. V31's INSERT still names the dropped column: it runs earlier on a fresh
database, so it stays valid and `_team` lands as `{"composition":"parent"}` through the backfill —
`SystemBlueprintTest` pins that. Still beside `definition`, never inside it, so the stored Port
document stays byte-identical (a Port export drops the column). No index, no CHECK: the key/value
rules live in `BlueprintValidation.kt` (value = a `many: false` relation KEY of the same row) and
`BlueprintService` (key = an active dictionary value, read inside the V27 locked transaction —
a sanctioned cross-feature table read of `DictionaryService.Entries`). One relation may serve
several hierarchies. Migration checksums, including V34, are pinned in `MigrationChecksumTest`.

#### V35 — saved entity queries

`entity_queries` (phase 7, v2.1.0 — `.claude/docs/entity-query-language.md`
"Saved queries"): V20's `lenses` shape VERBATIM with the nine filter slots replaced by ONE
`query TEXT NOT NULL` — the entity-query text as typed (trimmed, multi-line allowed, ≤ 2000
characters enforced by the service, syntax-valid at save time via `parseEntityQuery`, schema
validity deliberately NOT required so a query survives a blueprint edit and shows its
diagnostics when applied); `name` (≤100), `visibility VARCHAR(10)` (`PRIVATE`/`PUBLIC` — no
CHECK, the Kotlin `SavedEntityQueryVisibility` enum is the whitelist), `created_by` FK
(`ON DELETE RESTRICT`), epoch-millis timestamps, soft-delete, the partial unique index
`uq_entity_queries_owner_name_active` over `(created_by, LOWER(name))` active rows (names unique
PER OWNER; a soft-deleted row frees its name; its `UNIQUE_CONSTRAINT_DETAILS` entry names the
clash) and the `created_by`/`marked_as_deleted` indexes. PRIVATE rows visible only to their
creator, PUBLIC rows to everyone, both creator-only mutable — the lens verdict, decided in the
mutation's transaction before validation (`entityquery/SavedEntityQueryService.kt`, a
`LensService` clone). Migration checksums, including V35, are pinned in `MigrationChecksumTest`.

### Soft delete (convention)

#### V25 — authentication sessions

`users.auth_version BIGINT NOT NULL DEFAULT 0` is the
monotonic credential/identity epoch, incremented atomically by password writes (including
bootstrap rotation) and email/role changes. Cosmetic and no-op profile writes preserve it. `auth_sessions` has a UUID-string
primary key, `user_id`, the captured epoch, and `expires_at`; the user/expiry indexes support
lookup and cleanup. It is ephemeral security state, not a soft-deleted business entity:
logout deletes a family and login prunes expired families. Ordinary acceptance joins the
session to the active user in one fresh database query. Registration/renewal lock the user
before touching the session and reject a stale epoch. Cleanup uses its own transaction to
avoid reversing that lock order. Renewal updates only an existing live family and never
shortens its expiry. No runtime DDL; prior migration checksums remain untouched.

`users`, `catalog_files`, `dictionary_entries`, `labels`, `annotation_keys`, `tag_categories`, `entity_types`, `lenses`,
`blueprints`, `entities`, `entity_queries`, and `conversion_mappings` (V45) are **soft-deleted** — rows are flagged,
never physically removed; every future business entity follows the same convention (except V31's two system blueprints,
schema not content). Only join/audit/detail tables (today: `password_reset_tokens` (V26, expiring single-use
credentials), `auth_sessions` (V25, expiring login families deleted at logout and pruned on login; since V49 an SSO
family also carries its raw ID token, which dies with the row), `revoked_tokens`, a pure token registry,
`user_disabled_features`, a pure flag join whose PUT is a wholesale replace, `graph_layouts` (V19) and its V30 twin
`entity_graph_layouts`, both pure per-user settings rows whose PUT is a wholesale replace, `entity_sources` (V63), one
latest-wins review record per source location, `entity_review_policy` (V65, the one-row settings table of the entity
review thresholds, UPDATEd in place by an ADMIN like `ontology_revision`: not a business entity, nothing to
soft-delete), `catalog_file_events` (V23) and its entity twin `entity_events` (V51), the audit trails
themselves (immutable but for the redaction of an entity entry's values, 2.79.0, and the newest-N trim of 2.88.0: "Event logs and conformance results keep the newest N"), `entity_versions` (V64, bulky copies kept only to compare the recent states of an ACTIVE entity: they leave
in exactly three places, all by design — the retention window inside each version-making write, an ADMIN's permanent
deletion of one old version, and the entity's own deletion; a soft-deleted copy would defeat the second, and the
record of a change stays `entity_events`, which keeps its newest `HISTORY_ENTRIES_KEPT` and every entry a kept version points to), `conformance_rules` (V52, the mirror of
Hammurabi's rules — its soft delete is the pushed `deleted` flag, the row is kept) and `conformance_records` (V52,
membership history closed by `left_at`: a closed row holding results is never rewritten, but one holding NO evidence is
REOPENED by a returning entity since 2.42.1, which rewrites its `left_at`/`entered_at`/`team` and enforcement columns,
so only evidence-bearing history is immutable — see "V56"), `conformance_results` (V53, the results of a record, the `entity_events` class:
trimmed to the newest N since 2.88.0), `conformance_repositories` (V54, a DERIVED index the reconciler keeps equal to the entities'
configured repository property, its rows dying with their entity — see "V54"), `conformance_overrides` (V55, a DERIVED
mirror of the rule documents' `overrides`, replaced wholesale by every applied push) and `conformance_waivers` (V55, the
LATEST waiver set Hammurabi pushed per rule, replaced wholesale by a push; its history is Hammurabi's — see "V55"),
`telemetry_processes`/`telemetry_samples` (V46 — regenerated, high-volume observations with no reader once old: raw
samples after 7 days, hourly rollups after 90, processes unseen for 90 with their samples cascading; pruned inside the
telemetry cluster transaction, a row exactly at its cutoff stays — "Telemetry (V46)" below), `ontology_revision` (V39, a
single row forever UPDATEd in place — a pure counter, not a business entity, with nothing to soft-delete), and
`integration_clients` (V36 — NOT a hard delete at all, but the one table outside the `marked_as_deleted` convention: a
terminal `revoked_at` marks the row, which is kept for administrator inspection and can never be re-enabled — justified
in "Integration identities (V36)" below) — none carry history worth keeping, or ARE the history) hard-delete — a new
hard-delete table needs a documented justification, exactly like Lettuce's exceptions list. To add soft-delete to a new
entity, follow the established pattern (reference implementations: `users/UserService.kt`,
`catalog/CatalogFileService.kt` — the latter shows the full CRUD shape incl. the delete route):

1. **Migration** — `marked_as_deleted BOOLEAN NOT NULL DEFAULT FALSE` in the CREATE (a retrofit adds the column plus
   `CREATE INDEX idx_<t>_marked_as_deleted ON <t>(marked_as_deleted);`).
2. **Exposed table** — add `val markedAsDeleted = bool("marked_as_deleted").default(false)` and a private helper
   `fun active(): Op<Boolean> = <T>.markedAsDeleted eq false`.
3. **Filter every read** — `read`, `list`, `count`, and any lookup (e.g. `findWithIdByEmail`) get `… and active()`.
   Apply it in the shared list predicate so the `count()` (total) and the row select stay consistent.
4. **`delete` flips the flag** — `update({ (id eq id) and (markedAsDeleted eq false) }) { it[markedAsDeleted] = true }`,
   returning the affected-row `Int`; guard `update` mutations the same way. The route maps `0 → 404` (the `orNotFound`
   helper), so a missing-or-already-deleted row is `404` (not `204`) and delete stays idempotent in effect —
   `CatalogFileService.delete` + its route show the full shape; `UserService.deleteGuarded` adds the last-admin check
   inside the same transaction.
5. **Routes need no special-casing** — they key `404`/`204`/`NoContent` off the row-count and the `active()`-filtered `read`.

#### Freeing a unique business field on delete

To let a value be reused once its holder is soft-deleted, use a **partial unique index** over active rows instead of a
global `UNIQUE`: `CREATE UNIQUE INDEX uq_<t>_<col>_active ON <t>(<col>) WHERE NOT marked_as_deleted;`. Skip the Exposed
`.uniqueIndex()` on that column (Exposed defs are query-only — the DB enforces it). A clash with an **active** row still
raises `23505 → 409` (mapped centrally in `plugins/ErrorHandling.kt`, which names WHAT clashed per constraint — extend
`UNIQUE_CONSTRAINT_DETAILS` when adding a partial unique index). In place today: `users.email` (`uq_users_email_active`,
`V1`), the catalog-file identity (`uq_catalog_files_entity_active`, `V5` — an expression index over `LOWER(name)`, so
identity is case-insensitive like Backstage's), the dictionary value (`uq_dictionary_entries_value_active`, `V7` — the
whole-document replace soft-deletes omitted entries FIRST, so remove+re-add works in one save; the documented limitation
is that swapping two values in one save trips the index → 409), the label key (`uq_labels_key_active`, `V10` — an
expression index over `LOWER(key)`, so no case-twin keys), the tag-category name (`uq_tag_categories_name_active`, `V11`
— same `LOWER(name)` shape; a category's TAGS are freed by soft-delete too, but through the service-side check, not an
index), and the type-dictionary kind (`uq_entity_types_kind_active`, `V14` — plain `kind`, stored canonical; a
soft-deleted dictionary frees its kind for a new one), and the annotation key (`uq_annotation_keys_key_active`, `V17` —
the `LOWER(key)` labels shape), and the per-owner lens name (`uq_lenses_owner_name_active`, `V20` —
`(created_by, LOWER(name))`, so uniqueness is scoped to the creator), its saved-entity-query twin
(`uq_entity_queries_owner_name_active`, `V35` — the same shape), and the per-blueprint entity identifier
(`uq_entities_blueprint_identifier_active`, `V28` — `(blueprint_id, LOWER(identifier))`, so uniqueness is scoped to the
owning blueprint and a soft-deleted entity frees its identifier within it; its `UNIQUE_CONSTRAINT_DETAILS` entry names
the clash). **The one deliberate FULL unique index over a soft-deletable table is `uq_users_sso_identity` (`V48`)**: a
deleted user keeps its `(sso_issuer, sso_subject)` link on purpose, so deletion revokes SSO access and the identity
cannot recreate the account (see "V48" above); a clash has its own `UNIQUE_CONSTRAINT_DETAILS` entry, as do the two
integration-client unique indexes (`uq_integration_clients_key_hash` V36, `uq_integration_clients_service_user` V42),
and `UniqueConstraintDetailsTest` pins them without a database. (V9's `uq_dictionary_entries_default_active` is a
partial unique index too — the at-most-one default backstop, not a freed business field — and has its own
`UNIQUE_CONSTRAINT_DETAILS` entry.)

#### `infra/db/Sql.kt`

**`infra/db/Sql.kt`** (ported from Lettuce with the first list endpoint): `containsNormalized` — the case- AND
accent-insensitive substring filter over `public.unaccent` (V4); every per-column substring filter MUST use it. Also
`jsonArrayContains` (parameter-bound `jsonb_exists` over a JSON TEXT column — the catalog list's tag filter),
`jsonStringOrArrayContainsFolded` (v1.26.0 — case-insensitive match of a scalar value against a JSON string OR array
column, e.g. entity `team` filter matching the stored value exactly; used only when the column value matches the exact
search term, not for substring), and `orVanished` (post-commit read-back guard → 500, used by the catalog create), and
`octetLength` (2.4.0 — a `bigint`-decoded `CustomFunction` over PostgreSQL's `octet_length(col)`, which reads a TEXT
value's stored byte length from its varlena header without detoasting it; a NULL column extracts to SQL NULL, read back
via `ResultRow.getOrNull` and folded to `0` — backs `EntityService`'s workspace document+team byte budget and its
import-planner snapshot, summed via Exposed's `Sum`). Lettuce's `requireValidReferences` (client-supplied-FK failures → 400)
was dropped as unused — re-port it with the first route that takes a client-supplied foreign key.

#### `infra/db/EventLog.kt` + `JsonParams.kt`

**`infra/db/EventLog.kt` + `JsonParams.kt`** (ported from Lettuce with the first history trail, v1.15.0): the shared
per-record audit-event machinery. A feature declares `object XEvents : EventLogTable("x_events", "x_id", XTable)` — an
FK to the owning record, the acting `user_id`, a server-set `created_at`, `event_type VARCHAR(40)` (no CHECK — the
Kotlin enum is the whitelist) and a `params TEXT` JSON `Map<String,String>` — and keeps only its typed
`create`/`listFor` wrapper (`catalog/CatalogFileEventService.kt` is the first and so far only one). The field-diff
vocabulary those events carry (`FieldChange`, the `changed`/`<path>.from`/`.to`/`.added`/`.removed` params encoding, the
value bounds) lives in `infra/db/EventChanges.kt`, shared so entity history can reuse it. **Events are stored
STRUCTURALLY so the SPA localizes them: no rendered string is ever stored.** Two deliberate departures from Lettuce's
copy: its opt-in `commentColumn` hook (an encrypted free-text column on `goal_events`) was left behind — Toadie's events
store no free text at all, recording only the FACT that a free-text field changed — and `listFor` is PAGED
(`EventLogPage`), because a catalog file's event count is large (capped per record since 2.88.0) while Lettuce's per-record counts are intrinsically
tiny (see `.claude/docs/list-endpoints.md`). Rows are IMMUTABLE: minted as a side-effect of the mutations, with no
create/update/delete API; since 2.88.0 the writes that mint them also trim a record's oldest ones ("Event logs and conformance results keep the newest N").

#### Atomic catalog mutations and product history

Every catalog create, replacement, repo
sync, and soft delete appends its required structural history event inside the mutation's
own database transaction. The shared event insertion helper must use the caller's transaction;
never open another transaction or defer the event to the route. The actor is required for every
write. Failed event insertion rolls back the entire file write, including source reference,
sync baseline, timestamps, and deletion flag. A no-op replacement has no history event; a sync
always has one, and missing/deleted targets produce none. Existing structural params and
free-text redaction remain unchanged.

Replacement and sync lock the current file row before deriving the before/after diff, so
concurrent writes describe the state they actually replace. Keep these transactions short;
URL fetching stays outside them.

#### Identity folding (2.45.0)

- **Applies when:** comparing, deduplicating or looking up an ENTITY identifier case-insensitively — a SQL filter, the
  team filter's Inherited half, the import planner's duplicate and existing-row checks, any new lookup by identity.
- **Requirement:** the fold is PostgreSQL's `lower()` (the V28 unique index's own expression), never Kotlin's
  `lowercase()`, which differs for non-ASCII (a Greek capital sigma folds to the final sigma in Kotlin and to the
  ordinary one in PostgreSQL; a dotted capital I is folded differently again, per database locale). In SQL, wrap BOTH
  sides in `lower()` (`identifierPredicate`, `teamSelfMatch`, `jsonStringOrArrayContainsFolded` all bind the RAW value).
  In Kotlin, fold in the database: `infra/db/Sql.kt`'s `lowerByDatabase(values)` is ONE constant statement over a JSON
  array parameter (`WITH ORDINALITY`; no statement per size, no statement for an empty list), run in the caller's
  transaction on strings without U+0000. The entity import pre-folds the batch's identifiers there
  (`EntityService.importSnapshot(requestIdentifiers)`, with the stored side selected as `lower(identifier)` in the same
  read) and `EntityImportSnapshot` resolves an identifier in this order: byte-exact against a stored one; the pre-folded
  key; for an ASCII-only string an ASCII fold (identical in every locale). A non-ASCII string nobody pre-folded matches
  only byte-exactly; no `lowercase()` remains in that class. The team filter folds in SQL on all its halves
  (`teamPredicate`). Conformance identity keys keep
  their own earlier twin (`foldIdentities`, `ConformanceEnforcement.kt`).
- **Reference:** `entities/EntityFilter.kt`, `entities/EntityImport.kt` (`EntityImportSnapshot`),
  `entities/EntityService.kt` (`importSnapshot`), `infra/db/Sql.kt`, `conformance/ConformanceRecords.kt`
  (`teamsFolding`, the rule records' `team` filter); `.claude/docs/list-endpoints.md` (the `team` and `identifier`
  filters).
- **Enforcement:** `EntityTest` (the `team` filter over a Direct member, the `_team` self-match and an Inherited row, a
  capital final sigma and a dotted capital I, every expectation derived from `TestConformance.dbLower`),
  `EntityImportTest` (one batch, a stored and an imported spelling, the dry-run answering the same rows),
  `EntityImportPlanTest` (the resolution order), `QueryEvaluatorTest` (entity identifiers are byte-exact in the
  evaluator), `SqlHelpersTest`; manual review for any new lookup.
- **Exception:** keys that are ASCII BY GRAMMAR — blueprint identifiers, relation ids, hierarchy ids, the conversion
  import's identifiers (the descriptor grammar) — still fold with Kotlin `lowercase()`, which agrees with `lower()` on
  ASCII; `entityquery/QueryGraph.kt` keys entity identifiers byte-exact and folds only blueprint identifiers.

#### Catalog optimistic concurrency (V40)

- **Applies when:** A caller replaces, repo-syncs, or soft-deletes a catalog file.
- **Requirement:** `catalog_files.revision BIGINT NOT NULL DEFAULT 1` is returned by detail,
  list, sync-state, and graph stored-node reads. A supplied `X-Expected-Revision` is compared
  with the current row after the existing `FOR UPDATE` lock is acquired; mismatch throws the
  typed `urn:toadie:catalog-revision-conflict` `409` before changing the row or history. Every
  content/source change, every sync, and every delete increments the revision in the same
  transaction as its history event; a no-op PUT keeps it stable. The header remains optional
  for `/api/v1` compatibility, so an omitted header is an unguarded last-write-wins mutation,
  but it still increments the revision for guarded clients. Creates/imports start at revision 1.
- **Reference:** `CatalogFileService`, `CatalogFileRoutes`, `V40__catalog_file_revision.sql`.
- **Enforcement:** `CatalogFileConcurrencyTest` and `MigrationChecksumTest`.
- **Exception:** The optional header preserves released v1 clients; the SPA always supplies it
  for interactive PUT, sync, and delete flows.

Import remains report-and-skip with one transaction per document. Each successful row commits
its file and CREATED event (`origin=import`) together (a `replaceExisting` row: its file and the
ordinary UPDATED event, below). An unexpected storage/history failure
rolls back that row and returns ERROR without a fileId; other rows proceed, and earlier successful
rows remain committed. Cancellation stops further work without undoing completed rows. The
batch itself is not an all-or-nothing transaction, and sibling identities may still refer to a
row that later fails to store (the existing Errors-report residual).

#### Catalog import: `replaceExisting`

- **Applies when:** `POST /files/import` or `/files/import/check` carries `replaceExisting: true` (default `false` — the
  request is then byte-identical to before), or when changing `CatalogFileImport.kt` / `CatalogFileService.update`'s
  `sourceWrite` handling.
- **Requirement:** an identity (kind + namespace + case-insensitive name, the namespace resolved exactly as for a
  create) held by an ACTIVE file is replaced IN PLACE through the ordinary `CatalogFileService.update` — its own
  per-document transaction with the history event inside it; never a delete-and-create — instead of `CONFLICT`. Soft
  findings are waived as always (hard structural rules stay hard). Rows: `UPDATED` (replaced), `UPDATED_WITH_FINDINGS`
  (`message` lists the waived findings), `UNCHANGED` (the replace records no field change; `message` still lists the
  findings the file carries; `fileId` is the file) — decided identically in both runs by the structural
  `documentChanges` check (plus the reference's pseudo-field). The ontology imports have no such status (their
  `replaceExisting` reports a no-op PUT as `UPDATED`); the catalog can say so because it suppresses no-op history
  events. **Source reference (the D3 rule of "Entity source references (V37)")**: a batch WITHOUT `sourceUrl` is
  `SourceWrite.Keep` — the reference and sync state are untouched, and an `UNCHANGED` row writes NOTHING (no event, no
  revision bump, no stamp change). A batch WITH one is `SourceWrite.Synced` — an import from a URL IS a repo sync, so
  the write follows `syncFromRepo` exactly: `updated_at`, `last_synced_at` and the `synced_content` baseline are stamped
  together, the revision always bumps, and a history event is always recorded (the field-diff `UPDATED` event when the
  document or the reference changed — the row then reads `UPDATED` — else the empty `SYNCED` event a matching sync
  records, the row still reading `UNCHANGED`: the document did not change, the sync is still recorded). A soft-deleted
  file with the same identity is invisible to the lookup (the partial unique index covers active rows only), so that
  document is `CREATED`. A repeat of an identity the batch already stored or replaced is `CONFLICT`, tracked per batch
  in the real run (a replace, unlike a create, has no 23505 to catch it) and by the dry-run's seen-set, checked before
  any replace prediction. Should the matched file vanish between the lookup and the locked update, an unguarded document
  is created. Import-replace is guarded WHEN REQUESTED (2.29.0): it never sends the `X-Expected-Revision` header (a
  batch has no single revision to carry), but the request's optional per-file `expected` list makes `update` compare the
  revision under the row lock — see "Import expectations (entities and catalog files)"; an entry-less file is unguarded,
  last-write-wins as before, and a concurrent editor still gets its `409` on its own guarded save. The dry-run predicts
  the same rows through the same `replacedRow` classification, reading only the matched file's `content`/`source_url`
  (one single-row read per replaced identity, never a workspace content read); its `fileId` stays null. The route audits
  every replaced row as `catalog_file.updated` (`import: true`, `waivedFindings` count, `withFindings` on
  `UPDATED_WITH_FINDINGS`) — also `UNCHANGED`, as a no-op PUT is audited.
- **Reference:** `CatalogFileImport.kt`, `CatalogFileService.update`/`activeRowOf`/`predictReplace`, `syncFromRepo` (the semantics mirrored).
- **Enforcement:** `CatalogImportReplaceTest`; the replace case of `CatalogFileAtomicHistoryTest` (a failed history
  insert rolls back that replace and leaves adjacent rows intact).
- **Exception:** none.

Security `audit(...)` logs stay route-side after successful service returns; they are separate
from the transactional product history and are not an atomic external-delivery guarantee.
The create response's post-commit read-back can also fail after both file and event committed;
atomic storage does not promise that every failed HTTP response means nothing was committed.
This whole-feature convention deliberately supersedes Lettuce's split mutation/event shape.

### Not yet ported from Lettuce

- **Notifications**: port Lettuce's feature when it arrives, while retaining the atomic catalog mutation/history
  boundary above. External notification delivery needs its own explicit consistency decision.

### Integration identities (V36)

`integration_clients` stores separate machine identities and SHA-256 key digests.
Terminal `revoked_at` is the documented removal exception to `marked_as_deleted`: rows remain
for administrator inspection and cannot be re-enabled. No ontology columns or data change.
See [integration-api.md](integration-api.md) for transaction/authentication invariants.

#### Service accounts (V41)

`ALTER TABLE users ADD COLUMN service_account BOOLEAN NOT NULL
DEFAULT FALSE` plus the CHECK `ck_users_service_account_never_admin` (`NOT (service_account AND
"role" = 'ADMIN')`) and `idx_users_service_account` (2.15.0). A service account is a `users` row
that can never authenticate — no login, reset link, session, role change, or admin password set
(`.claude/docs/authorization.md` "Service accounts (V41)") — and exists only so entity writes made
by an integration client through the MCP endpoint carry an ordinary `created_by`. `UserService`
reads the management surface through `human()` (`active() AND service_account = FALSE`);
`rotatePasswordIfHashMatches` and `countActiveWithPasswordHash` keep `active()`, since they look
for the seed admin's hash, which a service account can never carry (`seedNeedsRotation` goes
through `findWithIdByEmail` and therefore `human()` — harmless, the seed admin is human). Rows
are inserted by `insertServiceAccountInTransaction` inside the integration client's own create
transaction (V42, below) and soft-deleted when that client is revoked — never hard-deleted, so
`entities.created_by` keeps joining and the entity's `creatorDeleted` becomes the honest signal.
Migration checksums, including V41, are pinned in `MigrationChecksumTest`.

#### V42 — key scope and the paired service account (2.15.0)

`ALTER TABLE integration_clients ADD
COLUMN scope VARCHAR(10) NOT NULL DEFAULT 'read' CHECK (scope IN ('read','write')), ADD COLUMN
service_user_id BIGINT NULL REFERENCES users(id) ON DELETE RESTRICT, ADD CONSTRAINT
ck_integration_clients_write_needs_service_user CHECK (scope = 'read' OR service_user_id IS NOT
NULL)` plus the partial unique index `uq_integration_clients_service_user` over non-null
`service_user_id`. No backfill: pre-existing rows keep `read` and `NULL`, which the CHECK permits.
`IntegrationClientService.create` runs ONE transaction — insert the client, insert its service
account (`insertServiceAccountInTransaction`, V41), link it — and `revoke` soft-deletes the
service account in the same transaction as the terminal `revoked_at` stamp, so an entity the
client wrote keeps its `created_by` join and reports `creatorDeleted`. Migration checksums,
including V42, are pinned in `MigrationChecksumTest`.

### Entity mutations and product history

- **Applies when:** adding or changing ANY code path that writes the `entities` table (insert, update, soft delete), or the
  `entity_events` vocabulary.
- **Requirement:** every write to `entities` mints its history event in the SAME transaction (`EntityEventService.recordInTransaction`
  on the write's own `writeTransaction`) and never from a route, never in a second transaction: the insert (CREATED), the replace in
  `EntitySync.replaceRow` shared by `update`, `syncFromSource` and both import passes (UPDATED / SYNCED per `replaceEvent`: the entity's
  own sync is ALWAYS recorded, an import that stamps a sync is UPDATED when it changed something and SYNCED otherwise, every other
  write only when something changed — a no-op PUT records nothing although `updated_at` moves), the rename cascade's rewrite of each
  referrer (one UPDATED with `origin=cascade` per rewritten row, attributed to the renaming actor) and the soft delete (DELETED). The
  acting user is REQUIRED on every entry point (`update`, `delete`, `syncFromSource`, `create`); the write kind (`EntityWriteKind`) only
  chooses the `origin` (`import`, `import-deferred`, `cascade`, and — 2.38.0 — `bulk`: one row of the bulk change of a single field across
  one blueprint's entities, `entities/EntityBulk*.kt`, which writes ONLY through `EntityService.update` with `EntityWriteIntent.Bulk` (`BulkClear` for an undeclared key; both keep the source
  columns as stored), the stamp it read as `expectedUpdatedAt` and the run's server-minted `bulkId`, which rides that event as a param and nowhere else — there
  is no bulk-log table; a bulk row the history would record nothing for is never written at all, a PUT moving
  `updated_at` regardless; the CLEAR of a key the blueprint no longer declares, 2.46.0, writes under its own kind
  `BULK_CLEAR_UNDECLARED` — same `bulk` origin, its strict findings gate judging only the findings the stored document
  did not already have, `port-data-model.md` "Bulk change" — and, 2.65.0, the two document-untouched kinds of the source
  sync, `SYNC_KEPT_LOCAL` (origin `sync-kept-local`, always a SYNCED event) and `UNLINK` (an UPDATED event through the
  ordinary `sourceUrl` change, no origin), which "Smart source sync (write path)" in "Entity source references (V37)"
  describes). The lock order, the V28 protocol and the one-transaction-per-write rule are unchanged; a failed event
  insert
  rolls the whole write back (and, in an import, makes that row an ERROR while its neighbours keep their rows and events).
- **Reference:** `entities/EntityService.kt` (`create`, `applyUpdate`, `cascadeRename`, `delete`), `entities/EntitySync.kt`
  (`replaceRow`), `entities/EntityEvents.kt`, `catalog/CatalogFileService.kt` (the same rule for catalog files).
- **Enforcement:** `EntityWriteSitesTest` (a source grep pinning the five write sites — a sixth writer fails it; the fifth, 2.72.0's "mark as reviewed",
  stores two review columns and mints a REVIEWED event, "V65: entity review") and
  `EntityAtomicHistoryTest` (forced event-insert failures roll back create, update, sync, delete, a cascade and an import row);
  `EntityHistoryTest` and `EntityEventsTest` pin what each write kind records (the bulk origin and `bulkId` included; an
  undeclared key that disappears is always a named change), and
  `EntityAtomicHistoryTest` pins that a failed bulk-row event makes that row an ERROR while its neighbours keep their rows and events.
- **Exception:** none; `TestEntities.remove` deletes through `EntityService.delete`, acting as the row's creator.

### Entity versions

- **Applies when:** adding or changing ANY code path that writes the `entities` table, the `entity_versions` table (V64), or the
  `entityVersions.kept` setting.
- **Requirement:** a write stores a version if and only if it changes at least one STORED field — identifier, title, icon, team, any
  `properties` key, any `relations` key — compared as JSON values (`versionChangedFields`, `entities/EntityVersions.kt`: object key order
  ignored, array order and number spelling significant, `[]` / `null` / absent three different states; `sourceUrl` ignored). A create
  always stores one (no changed-field count); a no-op PUT, a pure reorder of object keys, a `sourceUrl`-only change, a matching sync, a
  kept-local review and an unlink store none. The version is recorded in the write's OWN transaction by
  `EntityVersionService.recordInTransaction` at exactly the three sites that mint a history event (`storeCreated`, `applyUpdate`, the
  `cascadeRename` rewrite of each referrer — origin `CASCADE`, attributed to the renaming actor), right after the event so it carries the event's
  id (`event_id` is NULL for a change History does not list: a pure reorder of a scalar list, or an empty list replacing
  an absent value on a declared property, or the reverse), and the soft delete PURGES the entity's
  versions in its transaction instead (`purgeInTransaction`; they are unreachable once the entity is, the History 404 rule). A failure to store
  a version rolls the whole write back (an import or bulk row becomes an `ERROR`, its neighbours keep their rows, events and versions). One
  constant-text statement per version (`RECORD_ENTITY_VERSION_SQL`): `INSERT ... SELECT` from the row just written (no document crosses the
  wire a second time; the newest version always EQUALS the stored row as JSON values) with `MAX(version) + 1`, plus the prune in the same
  statement as a second data-modifying CTE — a number window, `version <= newest - kept`, an index range on the primary key, never a scan of the
  table. The number is per entity, never renumbered, never reused (the newest version of an active entity is never removed; writers are
  serialized by the V28 lock). Origins: `EDIT`, `RESTORE` (2.78.0), `IMPORT`, `IMPORT_DEFERRED` (pass two stores a SECOND version: it is its own transaction with
  its own event), `SYNC`, `BULK`, `CASCADE`, and `BASELINE` (V64 only).
- **Retention:** `ENTITY_VERSIONS_KEPT` (`entityVersions.kept`, default 50, 2..100, boot-checked by `readEntityVersionsKept`, naming the key): the
  newest `kept` NUMBERS stay. A lowered limit applies per entity at its NEXT version-making write (nothing is swept at boot); a raised one
  restores nothing. To reclaim at once an operator may run `DELETE FROM entity_versions v USING (SELECT entity_id, max(version) AS newest FROM
  entity_versions GROUP BY entity_id) m WHERE v.entity_id = m.entity_id AND v.version <= m.newest - <kept>`. An ADMIN may permanently delete ONE
  old version (`DELETE /api/v1/entities/{id}/versions/{version}`, "Entity versions" in `security.md` for the pasted-secret procedure): a plain
  transaction, no table lock, no ontology-revision bump, no reconciler wake, the newest refused with `409`.
- **Restoring a version (2.78.0):** `POST …/versions/{version}/restore` (`entities/EntityRestore.kt#restoreVersion`) is NOT a new write site:
  in one `writeTransaction` it reads the stored version, builds an ordinary `EntityRequest` from its title, icon, team, properties and
  relations, and calls `applyUpdate` under `EntityWriteIntent.RestoreVersion` (kind `RESTORE`). So the strict findings gate judges it as any
  save (no waiver: an unresolved relation, also one whose target was only renamed since, an undeclared key, a value off its enum refuse it with
  the typed `400`), it stores a NEW version on top (the state it replaces stays as the version before, so a restore is undone by a restore;
  the prune runs as after any save and may take the oldest, the restored one included), mints one UPDATED event (`origin=restore`, `restoredVersion=<n>`) and counts
  as a review (a restore that only reorders a scalar list stores its version and mints no entry, the ordinary rule). **Two things are not restored:** the identifier (the entity keeps its current one, so a restore never renames or cascades;
  the version's references to the entity itself, under the identifier it had then, follow it through `withOwnIdentifierRenamed`, while its
  references to ANOTHER entity whose identifier this one has taken since are findings, `RestorePlan.hijacked`, never a silent self-reference)
  and the source
  columns (a version holds none; `SourceWrite.Keep`). `expectedUpdatedAt` is compared under the lock before anything is judged: `404`, the
  typed `409` `urn:toadie:entity-changed`, then "nothing differs" (a `200` without `version`; no row, version, event, revision bump or
  audit line), then the findings. `GET` on the same path is the dry run: one read snapshot through the same `restorePlan` and `judgeReplace`,
  so what it predicts is what the restore does, the workspace's byte limit excepted; being a read, it admits the whole target
  snapshot of the judging fallback (`judgeTargets`' `reservation`) that a writer takes unbudgeted. Enforcement: `EntityRestoreTest`.
- **Reads:** the timeline selects no `team` and no `document` column (no reservation); one version is admitted through the one read ledger
  (`ENTITY_VERSION_READ_RATIO` 8, the `readRuleBody` shape) and its response is encoded inside the reservation. Storage: about 550 bytes per
  version at a 400-byte document; the ceiling of normal use (10,000 entities each changed 50 times) is about 290 MB. Not bounded by the 16 MiB
  workspace cap, which covers current rows only: an entity can hold `kept` x 256 KiB of old states, and an entity's History is bounded by count in the same way (`HISTORY_ENTRIES_KEPT`, "Event logs and conformance results keep the newest N").
- **Downgrade:** a build older than 2.70.0 that writes entities stores no version, so the newest version of such an entity differs from its
  row until its next change under 2.70.0; no boot repair exists. An entity an older build SOFT-DELETES keeps its versions (only 2.70.0's delete
  purges them): they are unreachable, because both reads join the entity and require it active, and an operator removes them with
  `DELETE FROM entity_versions v USING entities e WHERE e.id = v.entity_id AND e.marked_as_deleted`. A version a NEWER build stored with an
  origin this build does not know is reported as `EDIT` (the contract's enum is closed; `EDIT` is the one origin that claims nothing about an
  import, a sync or a cascade) and logged by ids only; it never fails the timeline.
- **Migrations:** a migration that rewrites `entities.document` (or `identifier`, `title`, `icon`, `team`) MUST rewrite the same columns of
  `entity_versions` in the same migration, or the old versions keep the old shape. A stored version that no longer decodes fails that one read
  with a `500` carrying the entity id, the version and the exception class only (`EntityVersionUnreadableException`, `security.md` "Entity
  versions"); the timeline reads no content and keeps working. V64 itself rewrites nothing.
- **Reference:** `entities/EntityVersionService.kt`, `entities/EntityVersions.kt`, `entities/EntityService.kt` (the three record sites and the
  purge), `V64__create_entity_versions.sql`.
- **Field history (2.71.0):** `GET …/versions?field=` projects ONE field of every stored version in SQL (`entities/EntityVersionFieldHistory.kt`; no migration,
  `pk_entity_versions` serves it). *Present* is a stored value (an explicit JSON `null` counts), *absent* is SQL NULL; `fieldChanged` compares the
  value's jsonb text with the nearest older STORED version (a `LAG` over all versions before the page's `LIMIT`, so a page boundary or a deleted version
  in between changes nothing) and the oldest stored version never claims a change; absent and an explicit `null` compare as one "not set",
  `1` and `1.0` differ, key order inside an object does not. PostgreSQL reads and parses every stored version of the entity whatever the page size;
  the entity itself must be ACTIVE. Computed properties are never stored, so they are never present. A version whose document jsonb refuses (an
  unescaped NUL or lone-surrogate escape) is `fieldUnreadable` and claims nothing, nor does the version after it.
  Values over 2,000 characters are marked `fieldValueOmitted`. The ids are bound; two field histories run at once, the next waits, then `429`
  (`security.md` "Field history").
- **Enforcement:** `EntityWriteSitesTest` (every event site but the delete has a version site, the delete purges, and `entity_versions` is written
  only by `EntityVersionService`), `EntityVersionWriteTest` (one case per writer plus a seeded run of mixed writes asserting, after every write,
  that a version exists exactly when the stored row changed and that the newest version equals the stored row as JSON values), `EntityVersionAtomicTest` (a
  failed version insert rolls back create, update, sync, a rename with its referrers, an import row and a bulk row), `EntityVersionPruneTest`,
  `EntityVersionRecordSqlPlanTest` (`planTest`: the recorder uses `pk_entity_versions`, never a sequential scan), `EntityVersionBaselineTest`,
  `EntityVersionRoutesTest`, and for the field history `EntityVersionFieldHistoryTest` and `EntityVersionFieldSqlPlanTest` (`planTest`).
- **Exception:** none; `TestEntities.plant`/`seedBare`/`removeInBulk` write entity rows directly and so create no versions (a planted
  entity's first write stores version 1).

### Event logs and conformance results keep the newest N (V67)

**Three tables used to grow without limit; since 2.88.0 each keeps a bounded window, and the trim never removes what a read depends on.**
- **Applies when:** adding or changing ANY code path that inserts into `entity_events`, `catalog_file_events` or `conformance_results`, a read
  that ranks or counts them, the `history.kept` or `conformance.resultsKept` setting, or a foreign key that points at an event.
- **Requirement:**
  - **History** (`infra/db/EventLog.kt`, one statement for both event tables): every write that mints an event trims its OWNER in the SAME
    statement, under the owner's write lock (V28 for an entity, the catalog row lock for a file), so a failed write rolls the trim back and
    a no-op save, which mints nothing, trims nothing. `EventLog.appendSql` is one constant-text `WITH ins AS (INSERT ... RETURNING id),
    trimmed AS (DELETE ...) SELECT id FROM ins` (the shape of `RECORD_ENTITY_VERSION_SQL`: one round trip, one prepared statement). A
    data-modifying CTE sees the snapshot from BEFORE the statement, so the `DELETE` cannot see the new row: its candidates are the owner's
    OLD entries beyond `OFFSET kept - 1` by `id` (the order History reads in), the new entry being the `kept`-th. They are read as a
    backwards index(-only) scan on V67's `(owner, id)` index (`idx_entity_events_entity_id`, `idx_catalog_file_events_file_id`): no sort when
    the visibility map is fresh, otherwise a bitmap scan and a sort of about `kept` ids. An `OFFSET` with no `LIMIT` reads every entry of the
    owner (about `kept` plus the protected ones) either way, so each write costs about `kept` index entries of its owner.
    **Never removed:** the owner's `CREATED` entry (the only entry the code protects by type) and, for `entity_events` only, any entry a
    row of `entity_versions` points to (`event_id`, `ON DELETE SET NULL`: removing it would silently unlink "the History entry this version
    came from"). An entity therefore holds at most `kept` + 1 + `ENTITY_VERSIONS_KEPT` entries. A version-linked entry leaves one write
    later than its version does (the trim runs before that write's version prune).
  - **Conformance results** (`conformance/ConformanceResultsTrim.kt`, `trimResultsInTransaction`): after every attestation and after every
    runner report batch, in the write's own transaction under `LOCK_CONFORMANCE_RULES`, ONE constant statement over the batch's distinct
    `(record, source)` pairs reads, per pair, the rows beyond the newest `kept` (`checked_at DESC, id DESC`, the order every status read
    ranks by; manual and automated count separately) through `idx_conformance_results_record` in index order (a `LATERAL ... OFFSET`, no
    sort, no window function), and deletes one only if it is not this write's own row and a NEWER row of the same `(record_id, source,
    check_id, verdict, reporter_id)` group exists. **Never removed:** the newest row of every such group, and the rows the write itself
    just stored (an attestation's id, a runner batch's `(reporter, run id)`, exact by V54's unique index) — so `ACCEPTED` ("the result was
    stored") and a retry's `DUPLICATE` hold for the batch itself, also for a back-dated `checkedAt` beyond the window. Every status read is
    "the newest row of a record and source, filtered by a check id, a verdict set and, through the discount, the reporter" (the newest
    attestation and runner heads, the discounted-reporter probe, the due probes, the three probes of the `$rules` facts), and the newest
    row matching such a filter is the newest of some group — so a status, a due date and a `$rules` answer are EXACTLY what they were. A
    record always keeps at least one result, so the reconciler's reopen-without-evidence rule is unchanged.
  - **Settings:** `HISTORY_ENTRIES_KEPT` (`history.kept`, default 200, 50..10000) bounds BOTH event tables; `CONFORMANCE_RESULTS_KEPT`
    (`conformance.resultsKept`, default 50, 10..1000) bounds results per record and source. Both are boot-checked
    (`readHistoryEntriesKept`, `ConformanceConfig`) and refuse to start naming the key; ONE INFO line at boot names both values and nothing is
    logged per trim. A lowered value applies per owner at its NEXT write, nothing is swept at boot, and a raised one restores nothing; an
    owner never written again keeps its rows.
  - **Before upgrading an owner with a very large pre-2.88 history, reclaim it first.** The first write after the upgrade deletes the owner's
    WHOLE backlog inside that user's write, under the entity table lock and the statement timeout, so for an owner with tens of thousands
    of entries or results run the reclaim SQL below (stop the app or pick a quiet moment; replace `<kept>`) BEFORE upgrading or before that
    owner's first write: `DELETE FROM entity_events ev USING (SELECT id, row_number() OVER (PARTITION BY entity_id ORDER BY id DESC) AS rn
    FROM entity_events) r WHERE ev.id = r.id AND r.rn > <kept> AND ev.event_type <> 'CREATED' AND NOT EXISTS (SELECT 1 FROM
    entity_versions v WHERE v.entity_id = ev.entity_id AND v.event_id = ev.id)` (the `entity_versions` probe rides `pk_entity_versions`
    or, from V67, `idx_entity_versions_event`) — the same for `catalog_file_events` with `catalog_file_id` and without the `NOT EXISTS` —
    and for results `DELETE FROM conformance_results r USING (SELECT id FROM (SELECT id, row_number() OVER (PARTITION BY record_id,
    source ORDER BY checked_at DESC, id DESC) AS pair_rank, row_number() OVER (PARTITION BY record_id, source, check_id, verdict,
    reporter_id ORDER BY checked_at DESC, id DESC) AS group_rank FROM conformance_results) x WHERE pair_rank > <kept> AND group_rank > 1)
    d WHERE r.id = d.id` (it keeps the `CREATED` and version-linked entries and every group's newest, like the write's trim). The
    statements are independent of the V67 index changes and work on the pre-V67 schema too.
  - **A policy, not an action:** a trim emits no `audit(...)` event (it is no user's act and mints nothing to trim again).
  - **Accepted edges** (`conformance.md` "Results are trimmed"): a back-dated result that ranks beyond the window may be trimmed by a LATER
    write (the trim ranks by `checked_at`), after which a retry of that run is judged new, not `DUPLICATE`, and stores its rows again; a head
    superseded and trimmed between two statements of one read shows without its details for that request.
- **Migration (V67, `V67__history_retention_indexes.sql`):** no table, no data change. `idx_entity_events_entity_id ON
  entity_events(entity_id, id)` and `idx_catalog_file_events_file_id ON catalog_file_events(catalog_file_id, id)` REPLACE V51's
  `idx_entity_events_entity` and V23's `idx_catalog_file_events_file` (dropped in the same migration): the candidate read of the trim is
  "this owner's rows, newest id first, skipping N", an index-only backwards scan with no sort on the composite while the visibility map is fresh (otherwise a bitmap scan
  and a sort of about `kept` ids), where the owner index alone read the owner's rows and sorted them. The read is an `OFFSET` with no
  `LIMIT`, so it touches every entry of the owner either way. The composite serves every query the single-column ones served, because each filters on the owner first (the paged
  `listFor`, the redaction walk `entity_id = ? AND id > ? ORDER BY id`, `activeEventParams`'s id + owner lookup, the cascade of an owner's
  delete, V65's one-off backfill); telemetry only counts rows. `idx_entity_versions_event ON entity_versions(event_id) WHERE event_id IS NOT
  NULL`: the `ON DELETE SET NULL` action of V64's foreign key runs `UPDATE entity_versions SET event_id = NULL WHERE event_id = <deleted
  id>` for every entry the trim deletes, and without an index it read the whole of `entity_versions` once per deleted entry (partial: a
  version that lost its entry, or a BASELINE one, holds NULL, which the action never looks for). The checksum is pinned in
  `MigrationChecksumTest`. `entity_events`, `catalog_file_events` and `conformance_results` stay on the hard-delete exceptions list; their
  justification now reads "audit trail trimmed to the newest N".
- **Reference:** `infra/db/EventLog.kt`, `entities/EntityEventService.kt`, `catalog/CatalogFileEventService.kt`,
  `conformance/ConformanceResultsTrim.kt`, `infra/db/Database.kt` (`readHistoryEntriesKept`, the boot line), `V67__history_retention_indexes.sql`,
  `configuration.md` "History and conformance results kept".
- **Enforcement:** `HistoryRetentionTest` (N + 5 writes keep N plus `CREATED`, a version-linked entry survives, a catalog file trims the same
  way, a failed write rolls the trim back, the boot check), `ConformanceResultsRetentionTest` (a `COMPLIANT` survives 60 runner
  `ERROR`s and every read answers as before, a discounted key keeps its last counted result, a changed check id keeps the old check's newest row
  (same verdict and reporter, so only the check id separates the groups), a back-dated ACCEPTED row survives its own batch and its retry is
  `DUPLICATE`, the sources count apart, a batch trims only the records it stored), `ConformanceConfigTest` (the boot check), `EventLogTrimSqlPlanTest` and
  `ConformanceResultsTrimSqlPlanTest` (`planTest`: each trim reads its candidates in index order, no `Sort`/`WindowAgg`, no sequential scan,
  over tables marked vacuumed, as a live table is, `PlanSession.markVacuumed`: the best case; a second EXPLAIN of each History statement
  without it pins the realistic floor, no sequential scan and the owner index used, bitmap or index scans accepted), `MigrationChecksumTest`.
- **Exception:** none; tests seed a window directly (a plain insert into the events table) and let ONE real write trim it, because the floor of
  `history.kept` is deliberately not lowered for tests.

### V65: entity review

- **Applies when:** adding or changing ANY code path that writes the `entities` table, the review columns `last_reviewed_at` /
  `last_reviewed_by`, the `entity_review_policy` row, or a read that shows an entity's review status.
- **Requirement:** every entity carries WHEN it was last reviewed (`last_reviewed_at`, epoch millis, 0 = never, the V37 `last_synced_at`
  idiom) and BY WHOM (`last_reviewed_by`, nullable so a row inserted without one reads as "never reviewed"). A write is a review of the
  entity it writes by the rule `EntityWriteKind.resetsReview(changed)` in `entities/EntityReview.kt` — one exhaustive `when`, so a new
  write kind does not compile until it is classified — fed whether HISTORY records a change of the entity itself (`entityChanges` with
  `sourceUrl` left out), NOT the version rule's count, so every review has a History entry naming the reviewer: a create
  always; a PUT, a restored version (2.78.0), an entity sync, an import row (pass one and pass two alike) and a
  source-sync take only when it changed the entity; a kept-local sync (`SYNC_KEPT_LOCAL`) always. NOT reviews: a bulk change of any kind
  (`BULK`, `BULK_CLEAR_UNDECLARED`), an unlink, the rename cascade's rewrite of a referrer, a no-op PUT, a reorder (of
  object keys or of a list of scalars, which stores a version and no entry), a `sourceUrl`-only
  change and a sync whose copy matched. The reviewer is the acting user of the write — for an MCP write the client's service account.
  `applyUpdate` computes the diff before `replaceRow` and passes `reviewedBy` into the ONE existing UPDATE (`EntitySync.kt`);
  `insertRow` always stamps the creator; no write gains a statement, and a qualifying write mints no extra event (its own History entry
  names the reviewer).
- **Mark as reviewed:** `POST /api/v1/entities/{id}/review` (`entities/EntityReviewMark.kt`, `markReviewed`) is the FIFTH write site of
  `entities` and the smallest: inside the ordinary `writeTransaction` (the documented lock order) it stamps the two review columns and
  mints one `REVIEWED` event — and nothing else. It never writes `updated_at`, the document, `synced_content`, `last_synced_at` or
  `source_url`, so an open editor, a bulk-change stamp, an import stamp and every source-sync comparison behave as before; it stores NO
  version (nothing a version holds changed); it bumps NO ontology revision and wakes NO conformance reconciler (`EntityService.wroteNothing`
  counts its result type). `expectedUpdatedAt` is compared with the row under the lock after the existence check: 404, then the typed `409`
  `urn:toadie:entity-changed` (`EntityChangedException`, a `ConflictException`, never `EntityStaleException`, which does not reach a route).
- **Bulk mark as reviewed (2.73.0):** `POST /api/v1/entities/bulk-review` (`entities/EntityBulkReview.kt`, `bulkReview`) is NOT a sixth write
  site: it calls the one `markReviewed` once per row, each in its OWN `writeTransaction` (so each row takes the documented lock order and
  mints its own REVIEWED event with `origin=bulk` and the run's `bulkId`; a failed event rolls only that row back, `EntityAtomicHistoryTest`),
  with the bulk change's catch ladder: cancellation propagates, a gone row or a row whose stamp moved is STALE, anything else ERROR, and a
  failing audit callback after the commit never turns a marked row into an error. It reuses `EntityBulkTarget` and the batch rules
  (`requireBulkIds`: 1..200 distinct ids; `requireBulkReviewShape` adds no negative stamp) but takes no blueprint (a run
  may span blueprints) and has no dry run. A target's
  `updatedAt`, when sent, is compared under the lock (a changed entity is skipped, never silently confirmed); the SPA's bulk page sends none,
  because its tree is the Entity graph, whose nodes carry no stamp and must not (the kept graph body is keyed by the ontology revision, which
  a mark never bumps), so a bulk page mark is unguarded. A bulk MARK is a review; a bulk CHANGE is not.
- **Status filter on the graph and Errors reads (2.73.0):** `reviewStatus` (repeatable, the list's values) narrows the SHOWN rows in SQL by
  the same `ReviewScope.predicate` the list uses (`shownScope`), so the unshared and the shared-workspace reads answer alike: the shared
  read asks the database for the matching ids the way it does for `q` (`sharedMatches`, charged per id), and never reads status from the
  generation, which holds no review data. The graph and Errors ROUTES attach the resolved scope to `EntityGraphFilter.review`
  (`entityGraphFilter()` itself never parses it, because the conversion export's route reads that too, so the export is never narrowed and
  never refuses an unknown value). A review-filtered graph is not the unfiltered one: it is neither served from nor written to the kept
  graph body (`isUnfiltered` requires no review filter), so the unfiltered graph keeps its cached path and cost, and a mark is visible in
  the very next filtered read of the same generation. Errors narrows entity rows only, like `q`/`team`.
- **Status is never stored:** `CURRENT` / `DUE` / `OVERDUE` come from `last_reviewed_at` and the two global thresholds in ONE SQL predicate
  (`ReviewScope.predicate`, `entities/EntityReview.kt`), shared by the `reviewStatus` list filter and the overlay `GET
  /api/v1/entities/review-status`, with the cutoffs computed per request (`now - days * 86,400,000`; a day is 24 hours on the server clock):
  OVERDUE when `last_reviewed_at <= overdueBefore`, DUE when `<= dueBefore` and not overdue, CURRENT otherwise. The route reads the policy
  and hands the resolved `ReviewScope` to the filter; `EntityService` takes no new constructor parameter. A threshold change therefore
  invalidates nothing.
- **Thresholds:** `entity_review_policy`, one row (`id = 1`), seeded 90 / 180 days, `CHECK (1 <= should < must <= 3650)`, replaced by an
  ADMIN (`PUT /api/v1/entity-review-policy`). A hard-update settings table of the V39 `ontology_revision` class (a row UPDATEd in place,
  nothing to soft-delete), in the `ontology` storage group of `StorageCollectors`. Its change touches no entity, no version and no
  ontology revision.
- **No revision bump, written down:** the rule above ("A write that changes what a whole-workspace read shows bumps the ontology revision")
  is deliberately NOT applied to the mark: no cached whole-workspace read, graph body (or its gzip variant), GraphQL read, query or
  conformance scope carries the review columns, so a mark changes nothing a revision-keyed read shows. The coupling is the reason the
  columns stay out of `SharedWorkspace.kt`, `EntityWorkspaceRead.kt` and the graph mapping (pinned below): if the query language or the
  shared graph ever reads review data, the mark must bump the revision and wake the reconciler in the same change.
- **Migration V65:** adds the two columns and `idx_entities_last_reviewed_by`, creates and seeds the policy, and backfills in two passes:
  the newest history event that counts as a review today (CREATED; an UPDATED that is not `origin=bulk`, not `origin=cascade` and not a
  `changed=sourceUrl`-only; a SYNCED that is `origin=sync-kept-local` or carries a `changed` other than `sourceUrl` alone) supplies the date
  and the actor, else the entity's creation (`created_at`, `created_by`) — which also covers every entity older than V51, which has no
  events. The `params` are matched as TEXT, never cast to jsonb (a stored value may hold an escape jsonb refuses); the compact encoding
  escapes every quote inside a value, so the patterns can only match real keys. Versions are not consulted (pruning and BASELINE rows
  are irrelevant). Known limits: a past net-identical two-pass import counts as a change (errs toward "reviewed"), and an edit
  made before V51 has no event, so that entity counts from its creation (errs toward due or overdue; `updated_at` is no better stand-in,
  no-op saves and cascades move it too). At release time on real data the due and overdue counts under 90 / 180
  are worth measuring before announcing.
- **Rollback:** `EntityEventService.listForEntity` decodes the type with `EntityEventType.valueOf`, so a build older than 2.72.0 fails one
  entity's History read once a `REVIEWED` row exists; fix forward. The SPA already tolerates unknown types.
- **Reference:** `entities/EntityReview.kt`, `EntityReviewMark.kt`, `EntityBulkReview.kt`, `EntityReviewPolicyService.kt`, `EntityReviewRoutes.kt`,
  `EntityService.kt` (`applyUpdate`, `insertRow`, `joined` — the reviewer is a LEFT JOIN of `users` through an alias), `EntitySync.kt`
  (`replaceRow`), `V65__entity_review.sql`.
- **Enforcement:** `EntityBulkReviewTest` (the mixed run, the batch rules, per-row events and audit lines, no stamp or revision movement),
  `EntityReviewGraphFilterTest` (shared against unshared for every status set, a mark visible without a rebuild, the kept body untouched),
  `EntityReviewResetTest` (every row of the rule, including REST and MCP writes and bulk), `EntityReviewBackfillTest` (the
  two backfill statements run verbatim from the classpath over planted events, rolled back), `EntityReviewTest` (the mark, the filter, the
  sort, the overlay), `EntityReviewPolicyTest` (the thresholds; the ONLY class that writes the policy), `EntityWriteSitesTest` (exactly five
  write sites, the mark's single event and absent version and bump, the review columns absent from every cached read and the review filter
  reaching the graph and Errors only through their routes' scope),
  `OntologyRevisionTest` (a mark never bumps), `EntityAtomicHistoryTest` (a failed REVIEWED event rolls the mark back),
  `MigrationChecksumTest`, `StorageCollectorsTest`.
- **Exception:** the mark bumps no ontology revision (above); `TestEntities.seedBare`/`plant` write rows directly with a review date of 0.

### V66: entity relation targets

**"Who points at this entity" is an index question, and the index may say too much but never too little** (2.82.0).
- **Applies when:** changing how `relations` are stored in `entities.document`, the identifier grammar or its length, the function
  `entity_relation_targets`, or a read that asks the index.
- **Requirement:** `entity_relation_targets(document)` (plpgsql, `IMMUTABLE`) answers every string a stored document holds under
  `relations`, one value or an array entry, of any relation; `idx_entities_relation_targets` is the partial GIN index on it over the
  active rows. A reader asks for the rows whose set OVERLAPS the wanted identifiers (`ENTITY_INBOUND_PROBE_SQL`) and decides exactly,
  by relation and target blueprint, from the rows it loads: two blueprints may hold the same identifier, and the index does not tell
  them apart. Two things are left out or marked, so a save never fails on the index: a value no entity can be stored under (empty, or over
  200 characters, which also keeps a key under GIN's limit) is skipped, and a document `jsonb` refuses (an escaped NUL or lone
  surrogate, a number out of range, nesting too deep) answers the EMPTY string, which every probe asks for as well, so such a row is
  always loaded and judged in Kotlin. Raising the identifier length needs a new function and index.
- **Cost:** built in under 0.3 s over 9,941 entities, 536 kB. `fastupdate = off`, so a probe never walks a pending list; a save that
  changes the document pays for the index. Imports measured between 9 % faster and 6 % slower with it.
- **Restore and rollback:** the function names only `pg_catalog` objects, so `pg_dump`/`pg_restore` rebuild the index. A build older than
  2.82.0 ignores both.
- **Reference:** `V66__entity_relation_targets.sql`, `entities/EntityNarrowRead.kt` (`inboundProbeStatement`).
- **Enforcement:** `EntityRelationTargetsTest` (randomized documents against what Kotlin reads, the refused ones),
  `EntityInboundProbeSqlPlanTest` (the shipped probe uses the index), `EntityNarrowReadParityTest` (same responses as the whole read).

### Entity source references (V37)

`ALTER TABLE entities ADD COLUMN source_url VARCHAR(2048) NULL, ADD COLUMN last_synced_at BIGINT
NOT NULL DEFAULT 0, ADD COLUMN synced_content TEXT NULL` — the `V21` (`catalog_files`) twin, one
level up the Port migration: the same three-column envelope (an optional https reference, an
epoch-millis "last re-synced" stamp, 0 = never, and the request-shaped JSON snapshot at sync
time), stored BESIDE `document`, never inside it, so the Port document itself stays untouched
and a future export never needs to strip anything out. `syncFromSource` (`entities/
EntityService.kt`) is an ORDINARY replace under the entity's existing V28 two-table lock — it
takes no new lock — that stamps `updated_at = last_synced_at` from one clock read, so a
successful sync always leaves `updatedAt == lastSyncedAt` byte-exact. `synced_content` is the
baseline an entity's sync diffs against: the SUBMITTED request re-encoded through
`blueprintJson` (request-shaped, null-dropped fields absent, `sourceUrl` itself never inside
it) — never the server's response shape, which may carry computed properties the stored
document does not. A changed or cleared `sourceUrl` on an ordinary PUT resets `last_synced_at`
to `0` and `synced_content` to `null` (the reference and its sync history travel together);
`updatedAt` bumps on every entity PUT REGARDLESS of whether the document changed (D2 — unlike
the catalog, which only bumps on an actual content change), so the SPA's "Local changes" badge
means "saved in Toadie since the sync", not "the document differs from the baseline" — and, since 2.29.0,
the same stamp doubles as the write-version token a conversion row reports (`existingUpdatedAt`) and an
entity import can expect (see "Import expectations (entities and catalog files)"). Import-
from-URL (a batch `sourceUrl` on `POST …/entities/import`) stamps the reference and the sync
baseline on BOTH the pass-one write and, for a row deferred through the two-pass ontology-import
protocol (`.claude/docs/port-data-model.md` "Import and export"), the pass-two restoration —
the row's FINAL baseline is always the complete, fully-resolved document, never the
pass-one-stripped intermediate one. A `replaceExisting` import batch submitted WITHOUT a
`sourceUrl` KEEPS an existing row's reference untouched (D3) — only a batch that itself carries
a URL moves or re-stamps one; a per-document `sourceUrl` inside an individual entity document is
refused `400` (`requireNoDocumentSourceUrl`) on both create and sync, since the reference is row
state for the whole request, never a document member. There is no waiver for entities: a sync
whose fetched copy fails `entityFindings` is refused `400` with the findings, exactly like an
ordinary strict save — entities have no `allowInvalid` escape hatch (unlike the catalog's
sync, which always waives). `EntitySync.kt`'s `replaceRow` resolves these three columns via the
shared, pure `infra/fetch/SourceWrite.kt` `resolveSourceColumns` (2.13.1 — extracted once
verified byte-identical to the blueprint dispatch below). Migration checksums, including V37,
are pinned in `MigrationChecksumTest`.

#### Which writes keep the reference

An editor save with the reference untouched, a bulk change, an
import without a batch `sourceUrl` and the rename cascade from another entity all keep `source_url`,
`last_synced_at` and `synced_content` together. Only changing or clearing the reference itself resets
the sync state, and only a REST `PUT` that omits or blanks `sourceUrl` clears it (full replace,
API-RES-004). Pinned by `EntitySyncTest`.

#### Smart source sync (write path, 2.65.0)

Two further writes go through `EntityService.update` (so through `replaceRow`, the single entity-update call site
`EntityWriteSitesTest` pins) and write NO document. `EntityWriteIntent.KeepLocal(sourceUrl, baseline)` (kind
`SYNC_KEPT_LOCAL`, source write `SourceWrite.Reviewed`) is "keep the Toadie version": the document and the reference stay as stored (a
reference that is no longer `sourceUrl` is `SourceReferenceConflictException`, a `409`), `last_synced_at` does NOT move,
`updated_at` does (the list keeps its "local changes" badge) and `synced_content` becomes the declined remote document,
so the same conflict is not asked again while a LATER remote change is. `EntityWriteIntent.Unlink(location)` (kind `UNLINK`) is the ordinary
`FromRequest` reset (`sourceUrl` null, stamp 0, baseline dropped). For exactly those two kinds the request must, under
the write lock, be the stored row (`requireUnchangedDocument`: identifier, title, icon, team, properties and relations,
an absent member and an explicit `null` equal at any depth, key order irrelevant), and the strict findings gate and the
workspace byte budget are skipped — a stale entity can be kept or unlinked without being repaired, and neither kind can
change a document whatever its caller sends. `update`'s optional `expectedUpdatedAt` guards both; `delete` takes one too
(compared before the referrer scan). "Local changed" is always decided by content against the baseline
(`entities/EntitySourceSyncPlan.kt`), never by `updated_at`. Pinned by `EntitySourceWriteTest`,
`EntitySourceSyncPlanTest`, `EntityAtomicHistoryTest`.

#### Source-bound sync (entities and blueprints)

Applies when a client fetches a remote Port
document, then submits it through either `POST …/{id}/sync`. Requirement: send the stored
`sourceUrl` observed before the fetch as optional `expectedSourceUrl` alongside `document`.
The sync service compares it with the current source reference inside the existing write
transaction and lock, before domain validation or mutation. If the reference changed or was
cleared, sync answers `409` without altering the row, baseline, timestamp, cascade, or audit
trail. A missing guard retains the released `/api/v1` behavior for legacy clients
(API-VER-002); the SPA always sends the guard. Reference: `EntitySync.kt`, `BlueprintSync.kt`,
and the sync request schemas in OpenAPI.
Enforcement: `EntitySyncTest` and `BlueprintSyncTest`; frontend modal regressions. Exception:
batch imports stamp their own source reference and do not use this sync guard.

#### Smart source sync of a location (entities, 2.65.0)

`POST /api/v1/entity-sources/{key}/sync/check`
reads and classifies, `POST …/sync` applies the user's decisions (`entities/EntitySourceSync*.kt`; the pure
classification is `EntitySourceSyncPlan.kt`). Both read the STORED documents (never the computed view) with
`source_url` and `synced_content` of every entity linked to the location plus every entity a document resolves
to, through `EntityService.userReadWait()`'s waiting reservation at `ENTITY_FULL_ROW_RATIO` over the entities'
AND the baselines' stored sizes (the identities come first from scalar columns, no content). The apply then
holds a SECOND, smaller reservation — only the stored documents of the rows that still write by `KEEP_LOCAL`
or `UNLINK` — booked before the first write, so a refusal answers `400`/`429` with nothing stored. It writes in
this order: (1) `TAKE_REMOTE` and `CREATE` rows in ONE `EntityService.import` (`replaceExisting`, the location as
`sourceUrl`, the row's `expected` write-version, `0` for a create; dependency order, strict findings and the byte
budget are the import's own, and its "convert again" advice is stripped), (2) `KEEP_LOCAL`
(`EntityWriteIntent.KeepLocal`) and `UNLINK` (`EntityWriteIntent.Unlink`) rows, (3)
`DELETE` rows LAST, each pass retrying what answered `REFERENCED` while the previous pass deleted something. Ownership
is decided under the write lock, never from the plan: `update` (through `EntityWriteIntent.Unlink`) and `delete` take an
`expectedSourceUrl` (the location) beside `expectedUpdatedAt`, so an entity moved to another file or re-linked since the check is `STALE`
even when a millisecond stamp coincides; `TAKE_REMOTE` re-links by design. Every row that names an existing
entity requires `expectedUpdatedAt`; a `CREATE` of an identity that appeared meanwhile is `STALE`, never an
overwrite; one row's failure never touches its neighbours (the per-row catch ladder of the bulk change) and an
unexpected failure of one phase never hides what an earlier phase committed (a failing import reports the
rows its commit callback saw as written, each matched by blueprint AND identifier — an identifier is unique per
blueprint only). Audit: `observability.md`. Enforcement: `EntitySourceSyncTest`,
`EntitySourceSyncPlanTest`, `EntitySourceWriteTest`, `EntityAtomicHistoryTest`.

#### Import expectations (entities and catalog files)

- **Applies when:** a client imports documents it converted earlier (Backstage -> Port through
  `POST …/entity-documents` then `POST /entities/import`; Port -> Backstage through
  `GET …/catalog-documents` then `POST /files/import`) and must not overwrite an edit made
  between the read and the write.
- **Requirement:** the import request may carry `expected`, one entry per guarded document by
  `documents` index: entities `{index, updatedAt}` (the token is `entities.updated_at`, no
  migration; the conversion row's `existingUpdatedAt`), catalog files `{index, revision}`
  (`catalog_files.revision`, V40; the row's `existingRevision`), plus an optional `fileId` (the row's
  `existingId`; a `400` beside revision `0`) because a revision restarts at 1 per row — a file
  deleted and re-created, or renamed into the identity, at an equal revision is another file and
  `STALE` (the entity `updated_at` is a millisecond stamp, so a re-created entity cannot equal the
  old one and needs no id). A positive value is the counterpart's token, `0` means "expect no stored
  counterpart"; an entry-less document is unguarded exactly as
  before. The planner/`checkOne` classify from the snapshot (so the dry-run agrees), and the real
  write compares the expectation against the row read under the existing write lock (the V28
  two-table lock / the catalog `FOR UPDATE`), via `EntityService.update(expectedUpdatedAt)` /
  `CatalogFileService.update(expectedRevision)`: for entities BEFORE validation and mutation; for
  catalog files under the row lock before any mutation, after the document's own validation,
  namespace resolution and `requireOrWaive` (a guarded file whose namespace was removed meanwhile
  reads `INVALID`; nothing is written either way). The located counterpart's id is what the update
  targets, so a delete-and-recreate swap between the lookup and the lock lands on a soft-deleted row
  and reads `STALE` (vanished), never a create. A
  counterpart that changed, vanished or appeared is the per-row `STALE` status (report-and-skip
  inside the per-document transaction; nothing written: no history event, no revision bump, no
  audit event, no new problem type — `EntityStaleException` never escapes a route). With
  `replaceExisting` off an existing counterpart stays `EXISTS`/`CONFLICT`; only a vanished one
  (positive token, no row) is `STALE`, so a create never resurrects what the conversion merged
  over. A unique-violation race on a row that expected no counterpart (`E=0`) reports `STALE` in
  both imports, with `replaceExisting` on or off. A multi-pass entity import expects, in pass two, the stamp pass one left: an edit between
  the passes becomes the existing "Stored without its deferred references" `ERROR` with the committed
  id. A malformed list (index outside `0..documents-1`, a repeated index, a negative value) is a
  `400` for the whole batch on the real run and the check alike (`requireExpectedStates`, inside
  `ontologyImportPreflight` / the catalog preflight, after the batch-size cap and before the
  `sourceUrl` guards). A stale row is refused before its findings run; computed values never move
  `updated_at`, so a blueprint edit never makes an entity `STALE`; a batch `sourceUrl` composes.
- **Reference:** `infra/importing/ImportBatch.kt` (`OntologyImportStatus.STALE`,
  `requireExpectedStates`), `entities/EntityImport.kt` (`staleReason`, `writeEntityRow`,
  `pass2Entity`), `entities/EntityService.kt` (`applyUpdate`), `catalog/Import.kt`
  (`ExpectedFileState` with its optional `fileId`, `ImportResultStatus.STALE`), `catalog/CatalogFileImport.kt` (`staleReason`,
  `importOne`, `checkOne`), `catalog/CatalogFileService.kt` (`update`'s `requireExpectedRevision`,
  `activeRowOf`); `.claude/docs/conversion-mapping.md` (the tokens on the conversion rows).
- **Enforcement:** `EntityImportPlanTest` (one case per cell of the semantics table, EXISTS
  precedence, no cascade), `EntityImportTest` (match, edit in between, appeared/vanished, dry-run
  parity, malformed `expected`, the pass-two pin), `SampleImportConversionTest` (stale re-post),
  and, for catalog files, `CatalogImportReplaceTest` (match, stale with no event / revision bump /
  `catalog_file.updated` audit, the stale no-op, `0` against an active twin, a soft-deleted or
  seam-vanished counterpart never resurrected, a delete-and-recreate at an equal revision, the
  under-the-lock check via the lookup seam, duplicates after a STALE, dry-run parity, malformed
  `expected`); `EntityImportTest` also pins the under-the-lock check (a trigger moving a guarded row's
  `updated_at` after the plan).
- **Exception:** legacy clients, the sample `load.sh` scripts and the MCP import tools send no
  `expected` and behave exactly as before; blueprint imports never carry it (their second pass does compare the stamp its own first pass left, since 2.76.1:
  `BlueprintStaleException`, reported as `ERROR`; `BlueprintImportTest`). Residuals: a write
  landing between a conversion's snapshot and its merge read leaves the token older than the merged
  document (a spurious, safe `STALE`); the planner's snapshot can go stale before the lock (a
  predicted `UPDATED` becomes `STALE`); the write lock serialises writers but does not force distinct
  stamps, so two entity writes within the same millisecond can share an `updated_at` — a stale token
  can then pass, only for a write landing within the same millisecond as the conversion's read; a case-only identifier rename inside a deferral-bearing batch
  bumps referrers through the rename cascade, which pass two then reports as `ERROR`.

#### Import dry-run preflight (files, blueprints, entities)

Applies when a `POST …/import` and its
`POST …/import/check` dry-run accept a batch-level `sourceUrl`. Requirement: both run ONE route-side
preflight, after the route's own guard and `receive` (so 401/403 win over any 400) and before any
service call: the batch-size cap, the optional `expected` list ("Import expectations", entities and
catalog files), then the `sourceUrl`'s static guards (`sanitizedSourceUrl`, the one home of those rules). An invalid value is therefore the same
`400` problem on both; a valid one changes no row prediction. The check validates and never fetches;
only the real run stamps the reference and the synced baseline. Reference:
`infra/importing/ontologyImportPreflight` (blueprints, entities), `catalogImportPreflight` in
`catalog/CatalogFileRoutes.kt`. Enforcement: `ImportSourceUrlPreflightTest`. Exception: none.

### Blueprint source references (V38)

`ALTER TABLE blueprints ADD COLUMN source_url VARCHAR(2048) NULL, ADD COLUMN last_synced_at BIGINT
NOT NULL DEFAULT 0, ADD COLUMN synced_content TEXT NULL` (2.10.0) — the V37 (`entities`) twin, one
level up: the same three-column envelope, stored BESIDE `definition`, never inside it, so the
stored Port document stays byte-identical and a future export never needs to strip anything out.
`syncFromSource` (`blueprints/BlueprintSync.kt`) is an ORDINARY replace under the blueprint's
existing V27 table lock — it takes no new lock — that stamps `updated_at = last_synced_at` from
one clock read, so a successful sync always leaves `updatedAt == lastSyncedAt` byte-exact.
`updatedAt` bumps on every blueprint PUT REGARDLESS of whether the document changed (D2 — as for
entities, unlike the catalog, which only bumps on an actual content change), so the SPA's "Local
changes" badge means "saved in Toadie since the sync", not "the document differs from the
baseline". `synced_content` is the baseline a blueprint's sync diffs against: the submitted
`BlueprintRequest` re-encoded through `blueprintJson` (request-shaped, `sourceUrl` itself never
inside it), INCLUDING the request's merged `hierarchyRelations` and `tiers` — the maps actually stored, never
whatever the remote document happened to carry. **The two deliberate departures from V37's rule**
(both Toadie-only extensions with no Port-native representation to omit-by-absence against):
when the synced request omits `hierarchyRelations`, `syncFromSource` merges in the CURRENTLY
stored map before validation rather than treating absence as "clear it" (entities' own rule) —
the Toadie-only extension has no Port-native representation to omit-by-absence against, so
syncing from a genuine Port export (which never carries `hierarchyRelations` at all) would
otherwise silently wipe it on every sync. A present, non-empty `hierarchyRelations` in the synced
request still REPLACES the stored map; clearing the map remains an ordinary editor PUT action — a
sync can never clear it. The second departure is `tiers` (2.18.0, V44): an omitted or empty
`tiers` keeps the stored ones, but PRUNED to the synced document's own property/relation keys
rather than refused (a tier is only a hint, so a remote that dropped a tiered field never fails
the sync) — see `port-data-model.md` "Tiers". A changed or cleared `sourceUrl` on an ordinary PUT resets
`last_synced_at` to `0` and `synced_content` to `null`, exactly like V37. Import-from-URL (a batch
`sourceUrl` on `POST …/blueprints/import`) stamps the reference and the sync baseline on BOTH the
pass-one write and, for a row deferred through the two-pass ontology-import protocol, the
pass-two restoration — the row's FINAL baseline is always the complete, fully-resolved document.
A `replaceExisting` import batch submitted WITHOUT a `sourceUrl` KEEPS an existing row's reference
untouched (D3, the V37 rule); a per-document `sourceUrl` inside an individual blueprint document
is refused `400` (`requireNoDocumentSourceUrl`) on both create and sync. There is no waiver for
blueprints, same as entities: a sync whose fetched copy fails validation is refused `400` with
the findings and nothing is stored — the ordinary strict-save posture, `validateSystemExtension`
included, so `_team`/`_user` are syncable exactly as they are PUTtable. Entities of a synced
blueprint are NOT re-validated at sync time — they go stale and are re-checked (and re-blocked)
on their own next save, the same as after any other blueprint PUT
(`.claude/docs/port-data-model.md` "Lifecycle rules"). `BlueprintSync.kt`'s `replaceRow` resolves
these three columns via the SAME shared `resolveSourceColumns` (2.13.1) as `EntitySync.kt`
above — `catalog/CatalogFileService.kt`'s own repo sync predates that extraction, always waives,
and stays the older, inline copy rather than a third consumer; the import's `replaceExisting` replace
(`CatalogFileService.update`) selects `Keep`/`Synced` directly and, for `Synced`, mirrors that sync's writes ("Catalog
import: `replaceExisting`" above).
Migration checksums, including V38, are pinned in `MigrationChecksumTest`.

### Ontology revision (V39)

`CREATE TABLE ontology_revision (id SMALLINT PRIMARY KEY CHECK (id = 1), revision BIGINT NOT NULL)`
(2.12.0) — a single row, seeded `(1, 0)`, backing the GraphQL integration API's monotonic
change-detection counter (`.claude/docs/integration-api.md` "Ontology revision"). A **hard-update
table** (a new hard-delete-adjacent exception, listed below): a pure counter, not a soft-deletable
business entity, so there is nothing to soft-delete and no history worth keeping — the row is
UPDATEd in place forever, never inserted again and never flagged. `infra/db/OntologyRevision.kt`
owns it: `bumpOntologyRevision()` (`UPDATE ontology_revision SET revision = revision + 1 WHERE id
= 1`) is called from inside the CALLER's own already-open V27/V28-locked transaction, immediately
after that transaction's row write succeeds — it takes **no lock of its own**, because every
ontology writer already serializes through the `blueprints` (V27) or `blueprints`-then-`entities`
(V28) table lock before reaching this call, so two concurrent bumps can never race. Bump sites:
`BlueprintService.create`/`applyUpdate`/`delete` (`applyUpdate` is shared by `update` and
`BlueprintSync.kt`'s `syncFromSource`, so a sync bumps through the same call), the same three on
`EntityService`, and `DictionaryService.replace`'s `HIERARCHY`-only branch (the one dictionary a
blueprint's `hierarchyRelations` can reference, already locked under V27 for its referrer check —
`NAMESPACE`/`LIFECYCLE` replaces never bump). **A blueprint/entity PUT always bumps, even a
byte-identical resubmission**: `updatedAt` already bumps on every PUT regardless of whether the
document changed (the V37/V38 "D2" rule above), and this counter follows the SAME posture — it
answers "did an ontology WRITE commit", never "did the ontology CHANGE". A rejected write (400/
409) never reaches the bump call: either the transaction never got that far, or it rolls back and
takes the bump with it. `BlueprintService.listPage` and `EntityService.list` materialize each
page in a read-only REPEATABLE READ transaction. Count, blueprint definitions, inherited-team
matches, page rows, computed-property dependencies, and revision therefore see one PostgreSQL
snapshot, including when another ontology write commits between their SELECT statements. This
is scoped to those readers; the cooperating-writer lock protocol stays READ COMMITTED.
`ontologyRevisionExpression()` remains a scalar subquery
(`(SELECT revision FROM ontology_revision WHERE id = 1)`) alongside nonempty page rows; a
zero-row page reads `currentOntologyRevision()` directly in the same transaction and thus the
same snapshot. `EntityService.errors`
(behind the GraphQL `errors` root) issues several statements to gather its subjects, so it reads
the counter as the FIRST statement in its one transaction instead of riding a row select — the
earliest snapshot the rest of the report could have seen, not a promise it also matches the
report's last statement. Migration checksums, including V39, are pinned in
`MigrationChecksumTest`.

Since 2.60.0 the single entity `read` runs in `ontologyReadTransaction` like `list`: its revision-bearing snapshot also
covers the rows the narrowed read fetches in later rounds.

#### The shared workspace's validity key and consistency model (2.49.0)

`entities/SharedWorkspace.kt`
keeps ONE decoded, immutable copy of the active workspace per revision (a "generation": every active
entity row in id order with its relations and team decoded, the active blueprints, the `HIERARCHY`
values and the lookups derived from them), booked on the read ledger as its `SharedHold`
(`.claude/docs/security.md` "A long-lived shared holder is charged to the read ledger and makes way
under pressure"); since 2.77.0 it also keeps each row's `entityFindings`, judged when a read first shows the row
(`entities/SharedFindings.kt`): they depend only on the row, its blueprint and the identities that exist, all
covered by the revision — a finding that depends on anything else (a clock, a conformance table) must never be
kept there. The bump rule above is what makes it correct: bumping transactions serialize on the
counter's row lock, so revision order is commit order and a snapshot that reads revision n sees
exactly the first n committed ontology writes — **equal revision means identical `entities`,
`blueprints` and `HIERARCHY` content**. A generation is built in its own read-only REPEATABLE READ
snapshot (T2, `loadSharedWorkspace`) whose FIRST statement is `currentOntologyRevision()`, then the
stamps, the blueprints, the `HIERARCHY` values, the lengths, the admission and the raw rows; decoding happens
after T2 closed (since 2.80.0 usually from the generation before it: "The next generation is refreshed from the one before it"). A shared read R reads the revision as the FIRST statement of its own short
REPEATABLE READ snapshot (T1, which also holds the per-request parts the revision does not cover —
saved queries, conversion mappings, the catalog registry snapshot, conformance rule health, shared repository addresses) and
closes it before it leases. A generation G of revision g is accepted for R's revision r when it is
not retired, younger than `SHARED_WORKSPACE_MAX_AGE_NANOS` (60 s), and either `g == r`, or `g > r`
and G's revision statement started after R's T1 started — decided by TICKETS, not a clock: one
`AtomicLong`, taken by R just before T1 and by the loader just before its revision read; every
imprecision of that order errs toward a rebuild (a `g > r` read BEFORE R's check means the counter
moved backwards, a restore). Otherwise a new generation is built from the old one, or whole after the old one is retired,
single-flight (readers arriving meanwhile wait for that build within their own read wait, at most
`SHARED_BUILD_MAX_WAITERS` = 64 of them; with no wait left it is a contention `429`; the reconciler
never waits). What that gives: `g == r` is one exact snapshot of rows, blueprints, hierarchies and
per-request parts (stronger than the several READ COMMITTED statements of the unshared graph and
Errors reads); `g > r` serves rows NEWER than the per-request parts — the transient skew an unshared
read already has between its statements — and never rows older than T1; a write that committed
before T1 began has revision `<= r <= g`, so it is in G (read-your-writes, no time-based staleness);
a read that began before a write committed may answer the older state, as any snapshot read does.
Changes the counter cannot see — manual SQL without a bump, a restore — are visible after at most
60 s, or at once after the next service write; the price of that ceiling is one refresh a minute of
an unchanged workspace while it is being read. A query's conformance facts (`$rules`/`$violations`)
are read in their own short transaction after the lease, read-committed against the workspace
(`.claude/docs/entity-query-language.md`), and so are the ids a `q` filter matches (by the unshared
read's own SQL predicate, charged to the read as they arrive). Several instances need no signal: each read checks the
database counter itself. One request never holds two database connections (T1 closes before T2 or
the facts or `q` read opens), nor a connection while it waits for a build, a lock, a permit or room. A
workspace too large to share (its build refused as its own request, or a generation that leaves no
room for a whole graph read or a scope read beside it) marks its revision unshareable until the revision moves, and
its readers keep the unshared path.

#### The next generation is refreshed from the one before it (2.80.0)

**A generation takes over every row whose stored version is unchanged, and fetches only the others.**
- **Applies when:** a reader finds the current generation outdated or past its maximum age
  (`entities/SharedWorkspaceLoad.kt`, `refreshSharedWorkspace`).
- **Requirement:** what it publishes equals a whole load of the same snapshot: rows, order, blueprints and booked bytes. A row is
  unchanged when its `xmin` (the transaction that stored it) is: every UPDATE, whoever makes it, stores a new version, and one
  transaction leaves at most one visible version of an id. The base is refused, and the generation loaded whole, when the active
  blueprints' ids and `xmin`s or the `HIERARCHY` values differ; when `pg_postmaster_start_time()` differs (a database restored or
  promoted to an earlier state can give an old `xmin` to a new row, and neither happens without a restart); when the revision moved
  backwards; when more than `SHARED_REFRESH_MAX_ROWS` (1,000) rows changed; when the read ledger has no room for it; or when the
  refresh fails for any other reason (a WARN: a faster way to the same answer must never break the reads). The kept findings are taken over with their rows only while the two generations hold the same identities in the
  same places, because a finding depends on which entities exist. A new column of a `SharedRow` must come from the entity's own row: a
  value joined in from another table would not move the row's `xmin`.
- **Reference:** nearly all of a whole load is moving every row through the driver, so the stamps and the lengths each come back as
  one aggregated value.
- **Enforcement:** `SharedWorkspaceRefreshTest` (after each kind of write, a refresh equals a whole load and fetched only the rows
  that write touched; every refused base), `SharedWorkspaceTest`, `SharedFindingsTest`.
- **Exception:** none; `ENTITY_SHARED_WORKSPACE=false` has no generation at all.

#### A write that changes what a whole-workspace read shows bumps the ontology revision in its own transaction

**A write that changes what a whole-workspace read shows bumps the ontology revision in its own transaction** (2.49.0).
- **Applies when:** code inserts, updates or soft-deletes `entities` or `blueprints` rows, or replaces the `HIERARCHY` dictionary.
- **Requirement:** `bumpOntologyRevision()` runs in the same transaction, after the write. Since 2.49.0 the revision is the shared
  workspace's validity key: a write without it is served stale until the generation's 60-second ceiling. A new write site updates the
  pins below and adds an `OntologyRevisionTest` case. A write to any other table does not bump (it would rebuild the generation for
  nothing): conformance, saved queries, lenses and conversion mappings never do.
- **Reference:** `infra/db/OntologyRevision.kt`, `entities/SharedWorkspace.kt`; the bump sites are listed at the top of this section.
- **Enforcement:** `OntologyRevisionTest` (every write path, the rename cascades, the bulk change per written row, the system
  blueprints' entities, a source-only PUT, a tiers- or hierarchy-only blueprint PUT, a HIERARCHY rename or removal, MCP bulk change,
  and the writes that never bump), `SharedWorkspaceSitesTest` (exactly seven bump sites; `blueprints` written at exactly four sites,
  each reached from a function that bumps), `EntityWriteSitesTest` (the `entities` table's five sites; the fifth,
  2.72.0's review mark, is the one written exception: it bumps nothing and
  no cached read carries what it writes, "V65: entity review").
- **Exception:** test fixtures that write rows directly (the shared suite runs with the shared workspace off,
  `.claude/docs/testing.md`); manual SQL in operations is visible after at most 60 s or after the next service write.

### Telemetry (V46)

`telemetry_processes` and `telemetry_samples` (both in `public`, `SERIAL`/`INTEGER` ids, epoch-millis `BIGINT`) back the in-app
telemetry sampler (`.claude/docs/observability.md` "Telemetry"): the process writes its OWN figures — numbers and labels, never
project data. `telemetry_processes` is one row per process run, unique on `(instance, started_at)` (`instance` = `HOSTNAME`, the
pod or container name), carrying the sizing facts (`processors`, `heap_max_bytes`, `container_limit_bytes`), the optional build
identity (`build_version`/`build_commit`, from the `TOADIE_BUILD_*` image variables, null when unset) and `last_seen`, stamped every
tick. `telemetry_samples` is ONE narrow table for every metric — `(resolution, ts, process_id, metric, label, n, avg, max)` with the
primary key `(resolution, metric, ts, process_id, label)`; the metric names, kinds and units live in
`telemetry/TelemetryMetrics.kt`, so a new metric needs no migration. `resolution` is the sample width in seconds: a RAW row stores
the sampler's real interval (60..1800 and a divisor of 3600; the CHECK is `resolution BETWEEN 60 AND 3600 AND 3600 % resolution =
0`), kept 7 days; 3600 is an HOURLY rollup (`n` = the samples folded, `avg` their n-weighted mean, `max` the largest max, so a
five-minute peak survives), kept 90 days.

- **Hard deletes, justified.** Both tables are on the hard-delete exceptions list above: regenerated, high-volume observations
  with no reader once old. The prune (`pruneTelemetry`) runs inside the cluster transaction and only after a rollup that INSERTED
  hourly rows (`rollupHourly` returns false when there was nothing to fold, and a failing rollup throws before the prune, so raw rows
  are never pruned while the rollup fails): raw rows older than 7 days, hourly rows older than 90, processes whose `last_seen` is
  older than 90 days (their samples cascade, `ON DELETE CASCADE`). A row exactly at its cutoff stays.
- **Raw-tier predicates are equality lists.** Every raw-tier read — the marker lookups, the rollup source, the prune — filters
  `resolution IN (RAW_RESOLUTIONS)`, never `resolution < 3600`, so the primary key gets equality prefixes; `TelemetryStoreTest` pins
  the list against the CHECK.
- **Writes.** Parameterized multi-row `INSERT ... ON CONFLICT DO NOTHING` statements, one per power-of-two chunk, all in the
  tick's one transaction (`infra/db/MultiRowInsert.kt`, never values interpolated into the SQL): at most ~100 rows per tick, so
  98 rows go out as 64 + 32 + 2 (a duplicate keeps the first), after the tick's collectors ran. No statement carries a
  per-transaction `queryTimeout`; the global `postgres.statementTimeoutSeconds`
  (30 s) and the 45 s response deadline bound every one, and the tick's own `interval / 2` budget bounds the whole tick.
- **Cluster section.** One short transaction under the advisory lock ("Advisory lock (V46 telemetry)" above): it skips when the
  `telemetry.cluster_ms` marker already sits at this bucket, otherwise runs the retention (rollup, then prune) in a savepoint and
  commits the marker with it. Applied V46 is byte-immutable like every migration; its checksum is pinned in `MigrationChecksumTest`.
- **The storage collector reads the catalog and counts, never content.** The heavy phase (`telemetry/StorageCollectors.kt`, claimed
  by the `telemetry.storage_ms` marker row in the cluster transaction, run AFTER it) issues `pg_database_size`, one `pg_class`/
  `pg_namespace` query for `pg_total_relation_size` of the `public` relations and one `SELECT count(*)` per counted table (`WHERE
  NOT marked_as_deleted` for the soft-deleting ones, every row for `catalog_file_events`/`entity_events`), each in a short transaction of its own.
  The only interpolated identifiers are the fixed `COUNTED_TABLES` names (a plain-name check guards them; the group
  names are map keys only); no content column is selected, so these are identity-only
  reads outside the read ledger (`security.md` ledger rule, Exception). A table added by a later migration must be assigned to a
  group (`StorageCollectorsTest`).
