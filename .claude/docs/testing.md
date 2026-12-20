### Testing

#### Catalog history atomicity

Inject a real PostgreSQL failure at history insertion and assert
that create, replace, sync, and soft delete roll back their entire file state with the event.
Check content, source reference, timestamps, sync baseline, and deletion flag, not just the
response status. Imports retain per-document transactions: a failed row has ERROR/no fileId,
while adjacent successful rows and their import-origin events persist. Preserve no-op updates,
always-recorded syncs, required actor identity, and free-text redaction. Exercise same-file
overlap with an observed database lock barrier to verify the event diff's actual predecessor.
Fault injection belongs only in tests, scoped to uniquely owned fixtures, with cancellation-safe
cleanup; never add production timing/failure hooks or alter applied migrations.

#### Catalog optimistic concurrency

Exercise the optional `X-Expected-Revision` guard on PUT,
repo sync, and delete with real persisted revisions. Pin malformed/non-positive headers as
`400`, stale guards as `409` with type `urn:toadie:catalog-revision-conflict`, and verify the
losing request changes neither the row nor history. Cover document changes, source-only changes,
always-recorded matching syncs, stable no-op PUTs, and headerless legacy writes advancing the
revision. An overlap regression must hold the real PostgreSQL row lock, queue two guarded writers
with the same revision, then prove exactly one commits and one conflicts after observing the
winner's increment; do not use sleeps or an in-process mutex.

#### Tag-category concurrency

Exercise overlapping create/create, replace/replace, and
create/replace claims against real PostgreSQL connections. Use a held database lock and
observe blocked contenders before release, so the original check-then-write implementation
fails deterministically; repeated ungated async calls are not proof of contention. Assert one
successful claim and one conformant `409`, unchanged fields on a losing replacement, and
release of ownership after removal or soft deletion. Keep ordinary reads available while
writes wait, and verify rollback/failure releases locks. A cancelled blocked writer must
store nothing and leave later writes usable once the blocking lock is released; the current
R2DBC path does not guarantee immediate cancellation of a PostgreSQL lock wait. Use uniquely
owned fixtures and cancellation-safe lock cleanup in `finally`; capacity tests may
fill only free slots and remove only their fillers.
Do not add production timing hooks, sleep-based race assertions, or an in-process mutex.

#### Graph-layout persistence

Hook tests use deferred GET/PUT promises and controlled debounce
time to prove that edits wait for the full baseline, only one PUT is outstanding, and queued
changes collapse into the newest complete document. Pin unseen positions/collapsed ids,
same-turn functional updates, late GET responses, explicit retry after failure, and old
acknowledgements that must not mark newer edits saved. Include StrictMode, SPA unmount/remount,
and account/cache-clear boundaries; old work must not be sent using a new account's session.
Page tests expose the real layout-control/drag/fold contracts through the React Flow stub and
check loading, safe errors, and retry. Keep live drag frames separate from persisted positions.
The browser regression owns a throwaway user's layout and uses response gates to exercise
pending initialization and saves; it must never mutate the seed admin's layout. Response
predicates match the exact user path and method; assert status after receiving the response.
Match the saved document too when multiple writes overlap: a mode-only acknowledgement must
not satisfy a drag waiter. Confirm the request contains that node's position before reloading;
the checked Manual radio and moved canvas only prove local state, not completed persistence.
The stub's `onInit` hands the page a fake instance whose `fitView` records the node ids the stub holds at call time; the
`Graph`/`EntityGraph` re-fit cases assert the fit after an expand saw the re-added node (v2.2.1 — the fit must be keyed
off the live `nodes`, not `baseLayout`).

#### Graph layout worker (2.20.0)

- **Applies when:** changing `web/src/utils/graphLayout.ts`, the layout worker or its hook
  (`graphLayoutWorker.ts`, `useGraphLayoutWorker.ts`), the large-graph gate (`graphGate.ts`,
  `useLargeGraphGate.ts`), or either canvas's (`Graph.tsx`, `EntityGraph.tsx`) memo chain.
- **Requirement:** the layout runs only on structural inputs, a stale result is never reported,
  supersede and the deadline cancel by terminating the worker, a missing or dead worker falls
  back to a synchronous layout, and the large-graph gate's choices are never written to the
  layout document (details in the reference below). Tests use fake timers and
  `test/fakeWorker.ts` — no sleeps, no real `Worker`.
- **Reference:** `.claude/docs/web/graph.md` "Layout off the main thread (2.20.0)" and "The large-graph
  gate (2.20.0)" under "The Graph page".
- **Enforcement:** `useGraphLayoutWorker.test.tsx`, `graphLayoutWorker.test.ts`,
  `graphGate.test.ts`, `useLargeGraphGate.test.ts`, the "layout re-runs only on structural
  inputs" cases (spy on `layoutPositions`) and the worker/gate cases in `Graph.test.tsx` and
  `EntityGraph.layout.test.tsx`, plus the `entity-graph.spec.ts` large-graph journey.
- **Exception:** none.

#### Virtualized long lists (2.20.1)

- **Applies when:** changing the Hierarchy, Entity hierarchy or either Errors page
  (`Hierarchy.tsx`, `EntityHierarchy.tsx`, `Errors.tsx`, `EntityErrors.tsx`),
  `hooks/useVirtualRows.ts`, `utils/treeRows.ts`, or the `VirtualTreeList` / `VirtualTableFrame` /
  `VirtualSpacerRow` components.
- **Requirement:** one render path with the 300-row threshold: at or below it every row renders and
  tables are exactly the plain table (no spacers, no sticky header, no `data-index`/`aria-rowindex`) and tree rows
  differ from the pre-2.20.1 markup only by their flat `.treeLine` wrappers; above it only the
  rows in view plus overscan are mounted, with MEASURED heights, a size cache keyed by row identity (`getKey`, so a
  collapse above the window cannot leave a stale height on a shifted row), a scroll margin re-measured when content
  above grows, and the window as the scroller.
  Table rows stay `<tr>`s in flow between `aria-hidden` spacer rows; tree rows are flattened with
  the recursive renderer's `pathKey` chain, so collapse keys and the pin do not change. Unit
  tests stub the layout the way `test/virtualLayout.ts` does (happy-dom measures every element at
  0px, which would let the virtualizer mount everything). A spec asserting a row is ABSENT on a
  large list must narrow with a filter first: an unmounted row has count zero too, so
  `getByText(name)` + `toHaveCount(0)` false-passes.
- **Reference:** `.claude/docs/web/catalog-files.md` "The hierarchy view", "Entity graph & hierarchy", the Errors bullet
  in the list-page template and "Entity errors".
- **Enforcement:** `useVirtualRows.test.tsx` (incl. the index-shift and scroll-margin cases), `treeRows.test.ts`, the "long forest" / "long
  report" cases in `Hierarchy.test.tsx`, `EntityHierarchy.test.tsx`, `Errors.test.tsx` and
  `EntityErrors.test.tsx`, plus the `entity-hierarchy.spec.ts` 320-row journey.
- **Exception:** the Entities list is server-paged (its DOM is bounded by the page size) and is
  not virtualized.

#### Refresh crossing sign-out

Use held responses to exercise the shared transport after an
old protected request receives 401: hold refresh, perform the real best-effort logout with
its revoke request failing, then release refresh. The browser session must remain cleared
and the old mutation must not be replayed. Cover a new login before a delayed 401, refresh
success/rejection/body completion, and concurrent requests in the same/new families. Do not
print token values in diagnostics or replace the server's authentication checks with JWT decoding.

#### Bounded YAML diffs

`yamlDiff.test.ts` pins detailed-comparison budget boundaries,
asymmetric inputs, repeated short lines, long lines, and the exact reconstruction of both
inputs (including empty/trailing lines). Large API descriptors must remain valid through
the real canonical generator and strict parser, with `spec.definition` within its 100,000
character limit. Assert the fallback choice and skipped matrix allocation deterministically;
do not rely on a tight elapsed-time assertion or try to allocate the former quadratic matrix.
The shared view and both confirmation-modal regressions must cover complete fallback text,
bounded text-block count, accessible scroll regions, and unchanged full replacement payloads
(including `sourceUrl` for ordinary PUT). Identical large documents still disable confirmation.

#### Outbound-fetch destinations, deadlines, and cancellation

URL-fetch regressions use
local HTTP/TLS fixtures and held resolution to exercise the single total deadline,
pre-header/TLS/body stalls, caller cancellation and enclosing timeouts, truncated-body I/O,
exact-limit/oversize bodies, and the route's conformant 502 response. Use started/release
gates and generous outer bounds; never depend on a slow public server or assume cancelling
a coroutine proves the HTTP exchange closed. Observe connection closure too. Keep the
production HTTPS/public-host guard intact; only internal test target resolution may allow
loopback fixtures. TLS fixtures trust a test-only CA and must still reject a wrong hostname
or untrusted certificate. Verify the logical Host/SNI and physical destination separately.

Pinning regressions must reject mixed public/private answers, use the validated address
snapshot without a second resolver lookup, and prevent system proxies or cross-fetch pool
reuse from bypassing it. Exercise first-status rejection (including `503 Retry-After: 0`),
worker/queue saturation, cancellation during submission and while queued, and recovery after
held native resolution is released. Native DNS that ignores interruption must not hold the
caller past its deadline or initiate late HTTP. Its remaining bounded-worker limitation is
documented in `security.md`; cancellation does not forcibly terminate native work. Fixture
cleanup must retain ownership across coroutine dispatcher cancellation, including setup.
For early status rejection, observe EOF/reset on the fixture socket's read side; a finite
write loop may fit entirely into Linux socket buffers before cancellation and never throw.
The same buffer effect bit the held-headers/held-body cancellation case on CI (a 2 MiB fixed
write loop finished without an `IOException`, so the 2-second disconnect wait timed out):
`writeUntilDisconnected` now writes until the disconnect surfaces or a 10-second deadline
passes, and the disconnect waits are bounded by that deadline plus slack — a generous outer
bound around an observed event, never a sleep.
A raw incomplete chunked response makes the body stall independent of send-buffer capacity.

#### Hosted timing and loading regressions

Catalog editor save-flow fixtures use user-event
paste for complete text values; typing tests still exercise keystrokes. Do not spend the test
budget re-rendering the entire form/preview for every character of unrelated fixture setup.
Accessibility covers pending UI as well as completed pages: the Errors regression holds its
real report request, scans the named loading status, releases the request in `finally`, and
scans the completed report. This reproduced the previously intermittent `aria-prohibited-attr`
failure on the shared spinner without adding an axe waiver or accepting retries.
Mutation tests must wait for completed success UI (for example, the editor/confirmation
dialog closing), not just a fetch spy recording a request: the response callback may still
be updating modal state when the test otherwise tears down its DOM.

#### Dialog entrance readiness

A post-merge Lenses trace showed a click at y≈397 while the
confirm button slid toward y≈427; no second file DELETE was sent, and ~37 seconds remained.
`readyDialog(page, title)` in the E2E helpers waits for computed opacity one before callers
interact. Playwright visibility ignores opacity, and two stable frames can precede the deferred
entrance animation, so visibility/stability alone was insufficient. Never fix this with sleeps,
larger timeouts, repeated destructive clicks, or blanket animation suppression. The read-only
`dialog-readiness` journey holds a real unsaved lens editor transparent, verifies the helper
does not resolve, releases the hold in `finally`, then cancels. The Lenses journey additionally
matches exact resource URLs/methods, asserts status outside the response predicate (a failed
HTTP response must fail directly, not be ignored until timeout), and awaits completed UI.

#### Form-modal focus and keyboard-picked options

Two lost-input races found in parallel-run
traces (2026-10-25).

- **Applies when:** an E2E step interacts with a field inside a Mantine form modal, or picks an
  option of a searchable Select through the keyboard.
- **Requirement:** before the first field interaction in a form modal, wait with
  `readyFormDialog(page, title)` — `readyDialog` plus "focus is inside the dialog". The modal's
  focus trap moves focus to its first field a tick AFTER the entrance, undoing a dropdown opened
  or text typed in between (the registry edit steps' "Applies to kinds" option never appeared; a
  typed tag vanished with its Enter). Keyboard picks commit through `commitKeyboardOption`
  (`pickType`/`pickLifecycle`): wait for the filtered listbox to settle, ArrowDown, wait for
  `data-combobox-selected`, Enter, then require the dropdown to close. The bare
  fill/ArrowDown/Enter sequence lost about 11% of picks under 8 workers (Mantine indexes the
  keyboard-selected option into a listbox `fill` is still re-rendering) while `toHaveValue`
  passed on the TYPED text, so a Select assertion must prove the commit, not echo the input.
  Still no sleeps or retried keys.
- **Reference:** `e2e/tests/helpers.ts` (`readyFormDialog`, `commitKeyboardOption`).
- **Enforcement:** manual review; the CI fail-on-flaky policy surfaces a regression.
- **Exception:** none.

#### One-time password capture

The shared E2E `createUserViaUi` helper must wait for the
named "User created" dialog to finish entering and for the reveal control to expose
"Hide password" with `aria-pressed=true` before reading its code block. A successful
Playwright click is not proof that the UI changed. The PR #6 Types trace captured the
16-character mask while the control was still unrevealed, then submitted it and received
the correct 401. Do not hide that failure with login retries or increased timeouts.
`password-reveal-readiness.spec.ts` suppresses one real Show-password click and proves
the shared capture helper rejects the still-masked state on its existing assertion timeout.
A subsequent intentional reveal captures a credential that signs in successfully. This
models the confirmed trace without a timing guess; `dialog-readiness.spec.ts` separately
pins entrance readiness. Do not add fixed frame counts or relax assertion timeouts.
The test owns a unique throwaway user and removes only that user in `finally`; diagnostics
must compare credential relationships without printing the values.

#### Session lifecycle regressions (V25)

`AuthSessionServiceTest` injects a clock and tests
expiry, cross-instance revocation, stale-epoch issuance, competing credential writes, and
logout/renewal races. `SessionRevocationTest` checks current and superseded pairs, independent
logins, foreign-token logout bodies, account changes/deletion, and malformed family/identity
claims. MFA tests reject challenges predating a password change. No sleep is needed to cross
a JWT timestamp boundary: the account epoch is exact. Tests must never rely on a demoted
administrator's stale token to perform protected operations. The users browser journey checks
the required re-login after self password change, with its scenario/coverage-map entry updated.

#### Anonymous sweep (2.13.1)

`AnonymousAccessTest`'s spec-driven case parses
`openapi/documentation.yaml` with the same library `OpenApiConformance` already loads it with
(`OpenApiSpec.parsed`), computes every `/api/v1/` operation's EFFECTIVE security (the global
`security: [bearerAuth]` requirement unless an operation overrides it with an empty
`security: []`), and asserts the resulting PUBLIC set equals a hard-coded allowlist — the
CONSCIOUS public surface (`login`, `login/mfa`, `refresh`, `password-reset`,
`password-reset/confirm`). Adding a public operation to the spec means editing that allowlist
in the same change, never growing it silently. Every remaining operation is then hit with no
Authorization header, a substituted path parameter, and no body, proving the JWT challenge
answers a uniform 401 problem detail (`"Missing or invalid bearer token"`) BEFORE any
query/body decoding runs — the guard-before-receive rule holds for every route, not just the
ones with a named test. `IntegrationClientSecurityTest` complements it with the reverse
pair: a valid login JWT against `POST /integration/graphql` fails the integration key check
(audited `integration.auth_failed` `reason=missing_or_malformed` — a JWT never matches the
`toadie_int_...` grammar at all) and a valid integration key against `GET /api/v1/blueprints`
fails the ordinary JWT challenge — each credential opens exactly one door.

#### Automatic CI

`.github/workflows/ci.yml` runs every push/PR, merge group, and manual dispatch without path filters. Backend:
`./gradlew build :server:koverXmlReport :server:installDist --dependency-verification strict`, then a
`git diff --exit-code` tripwire over the lockfiles and `gradle/verification-metadata.xml`; the **Gradle advisory scan**
job (below); the **Container image** job (`.github/scripts/image-check.sh`: builds the Dockerfile for linux/amd64 and
linux/arm64 without pushing, then runs a blocking Trivy scan of the amd64 image's OS layer for fixed HIGH/CRITICAL
vulnerabilities, see `.claude/docs/dependency-reproducibility.md` "Rule: the image's OS layer"); frontend: locked
`npm ci --legacy-peer-deps`, `lint:api`, `check:api`, build, lint, knip, and coverage. The reusable E2E workflow runs
TypeScript/scenario parity and browser journeys. The aggregate **Quality gate** (backend, frontend, scan, image, E2E)
fails if any dependency fails, is cancelled, or is skipped; make it a required repository status after pushing
(repository settings, not something YAML activates). E2E owns a disposable `toadie-ci` project on a fresh GitHub-hosted
runner, waits for `/readyz` and Mailpit, collects diagnostics, and always removes only that project's volume. Never move
it to a shared self-hosted Docker daemon. Retries collect evidence but `failOnFlakyTests` keeps flaky tests red; missing
Mailpit fails CI instead of skipping MFA/reset coverage. `web/src/test/infrastructure.test.js` guards demo bindings and
CI wiring; this Node filesystem test stays JavaScript so it needs no Node globals in the SPA's TypeScript configuration.
A long browser journey that legitimately exceeds the 60s default `timeout` on the hosted runner is marked `test.slow()`
(`graph.spec.ts`'s ~200-action journey measured at 60.7s on CI vs 19.6s locally) — never given looser per-`expect`
timeouts. Throwaway rows created mid-journey are removed through the API in `finally`, not through UI round trips inside
the `try`, keeping teardown fast and reachable even when the journey fails partway through. The separate
`dependabot-gradle-fixup` workflow (Dependabot Gradle PRs and manual dispatch) is not a gate and not a **Quality gate**
dependency: it only computes locks and checksums for a maintainer to apply, see
`.claude/docs/dependency-reproducibility.md` "Rule: the Dependabot fix-up is computed without privilege and applied by a
person". The `anubis-reports` CI job is reporting only, likewise outside the **Quality gate**: it merges the backend's
Kover XML and JUnit XML with the frontend's `web/coverage/coverage-summary.json` (vitest's `json-summary` reporter) into
one artifact of that exact name, kept 14 days, which Anubis (the quality assessor) reads through the GitHub API.

#### Gradle advisory scan

The `gradle-vulnerability-scan` CI job runs Trivy (pinned by tag and digest) over all seven committed lockfiles and
fails on any HIGH/CRITICAL advisory, or on a lockfile missing from Trivy's scanned targets; it is part of the **Quality
gate**. The version-floor rule, the shaded-SCRAM exception, the local run and the regeneration command are in
`.claude/docs/dependency-reproducibility.md`; `web/src/test/infrastructure.test.js` pins the job, the digest and that
every `*gradle.lockfile` is in its copy list.

#### OrbStack discovery

If Docker CLI works but Testcontainers cannot find a daemon, set `DOCKER_HOST` to the endpoint printed by
`docker context inspect --format '{{.Endpoints.docker.Host}}'` for that invocation. The CLI's selected context is not
automatically inherited by Testcontainers. Never bake a developer's socket path into repository configuration.

Backend tests live flat in `server/src/test/kotlin/` (kotlin.test + `io.ktor.server.testing.testApplication`) and
override the `postgres.*` config keys via `MapApplicationConfig` to point at a Testcontainers
`PostgreSQLContainer("postgres:18-alpine")` started lazily by `PostgresTestSupport` and **shared by every class of the
same test JVM** (`:server:test` runs three forks by default, `-PtestForks=N`, so three containers; each `*SqlPlanTest`
gets one of its own; see "Parallel test forks"). Running tests requires a working Docker daemon (Docker Desktop,
OrbStack, etc.). The container runs **all** Flyway migrations, so the V3 seed admin (`admin@toadie.local`) is present —
tests scope their assertions with unique prefixes/filters (`uniqueEmail("marker")`) rather than asserting absolute
counts.

#### The `TestEnvironment.kt` harness

**The `TestEnvironment.kt` harness** — use it instead of hand-rolling setup:

- `configureApp(vararg overrides)` points the app at the shared container WITHOUT starting it — tests
  that assert startup behavior (the fail-closed checks) add their overrides and call `startApplication()` themselves;
  `usePostgresTestcontainer()` is the configure-and-start shorthand.
- `jsonClient()` / `authedClient(email, password)` — the standard HTTP clients; both go through
  `toadieTestClientDefaults()` (JSON + `application/problem+json` negotiation + the `OpenApiConformance` plugin), and
  `authedClient` logs in and attaches the bearer on every request.
- `LogCapture(loggerName)` + `hasKeyValue` — a Logback `ListAppender` for asserting the audit trail
  (`ch.nokillswit.audit`); `awaitEvent` polls for asynchronously produced events. Detach in a finally.
- `TestUsers.seed(email, password, name, role)` (bcrypt cost 4 for speed; defaults to ADMIN — pass `UserRole.USER` for a
  non-privileged caller) — every seeded user funnels through `UserService.create`, so they carry the inverted-default
  MFA-disabled row and log in single-step and `TestUsers.softDelete(id)` (direct table update, bypassing the delete
  endpoint's guards) and `TestUsers.withSoloAdmins(ids) { }` (temporarily parks every other active admin — the
  last-admin-protection pin). `seededClient(prefix, role)` is the one-line seed+login fixture.
  `TestCatalogFiles.service` for direct service access (contracts the routes can't reach, e.g. blank-filter rules);
  catalog fixtures (`componentFile`, `groupFile`, …, `createCatalogFile`) live in `CatalogFixtures.kt`.
- `postJson`/`putJson` (the JSON body ceremony) + `HttpClient.login` (the raw login POST), `withAuditCapture { }`
  (attach/detach on the audit logger), `withSeedRestored { }` and `assertStartupFails(part) { }` for
  bootstrap/fail-closed tests — use these instead of re-rolling the blocks they replaced.
- `TestNamespaces` — the namespaces dictionary is SHARED suite state (like the seed admin): `ensure(vararg values)`
  appends unique throwaway values via an append-preserving whole-document replace keeping every default flag (returning
  their ids), `remove(...)` drops them, `rawRows()` reads soft-deleted rows too (soft-delete-over-removal asserts),
  `snapshotValues()`/`replaceDocument()` back document-mutating tests' restore-in-finally, and
  `withDefaultNamespace(value) { }` temporarily flips the DEFAULT flag (blank-namespace resolution tests) and restores
  it. Everything else only ever appends unique values.
- `TestLabels` — the label registry is SHARED suite state too: `ensure(key, values, kinds)` (create-if-missing,
  update-in-place otherwise) → id, `remove(vararg keys)` (soft-deletes), `rawRows()` (soft-deleted rows included). Tests
  only ever mint UNIQUE keys — `uniqueLabel(prefix, values, kinds)` in `CatalogFixtures.kt` is the one-line mint used by
  catalog tests applying labels to files.
- `TestTagCategories` — the tag-category registry is SHARED suite state too, same shape as `TestLabels`:
  `ensure(name, tags, kinds)` → id, `remove(vararg names)`, `rawRows()`. Catalog tests applying tags mint through
  `uniqueTagCategory(prefix, tags, kinds)` + `uniqueTag(prefix)` in `CatalogFixtures.kt`.
- The younger registry fixtures follow the same shapes: `TestLifecycles` (`ensure`/`remove` — the LIFECYCLE-dictionary
  sibling of `TestNamespaces`, append-only), `TestAnnotationKeys` (`ensure(key, kinds)`/`remove`/`rawRows` +
  `uniqueAnnotationKey(prefix, kinds)` in `CatalogFixtures.kt`), and `TestEntityTypes` (`rawRows`/`current` +
  `withKindTypes(kind, types) { }` — the type dictionaries are seeded SINGLETONS, so tests mutate a kind's list only
  inside that restore-in-finally wrapper). `TestLenses` (`rawRows` only — the soft-delete-over-removal asserts; lens
  tests mint unique names per test), and `TestRefTargets.ensure()` (no-arg, JVM-once) seeds the standard resolvable
  reference targets, while `TestCatalogFiles.overwriteContent(...)` plants legacy-invalid content past the write-time
  validators.
- `TestBlueprints` (`service`/`rawRows`/`remove(vararg identifiers)`) — the blueprint registry is SHARED suite state
  like the labels: every test mints unique `bp-<uuid8>` identifiers and removes what it creates; there is no seed to
  protect. `remove` skips `_`-prefixed identifiers (the V31 system rows are never deleted) and the new
  `restoreSystemBlueprints()` PUTs `_team`/`_user` back to their seeded shape
  (`hierarchyRelations: {"composition": "parent"}` on `_team`, none on `_user`) — used in `finally` by any test that
  extends them. `remove` first removes the blueprint's own active ENTITIES (via `TestEntities`) before soft-deleting the
  blueprint itself — the V28 delete-with-entities `409` would otherwise fail teardown.
- `TestEntities` (`service`/`rawRows`/`remove(vararg ids)`) — the entity registry is SHARED suite state too, the
  `TestBlueprints` shape one level down: every test mints unique identifiers within its own throwaway blueprint(s) and
  removes what it creates; there is no seed to protect. Both also have a `removeInBulk(vararg identifiers)` for fixtures
  that load dozens of rows (the sample sets): one transaction soft-deletes the rows (and a blueprint's entities) matched
  case-insensitively by identifier across all blueprints (system `_` blueprints skipped), with no per-row referrer check
  (dangling references are tolerated) or history event, and bumps the ontology revision once when anything matched —
  `remove` runs the production delete per row, whose referrer scan decodes every candidate document, which made the
  sample tests' cleanup the bulk of their runtime. `TestEntities.seedBare(blueprint, identifiers, creatorId)` plants
  bare active rows in ONE transaction (valid only for a blueprint with no required property or relation), paired with
  `removeInBulk`, only for a test whose subject is a READ over many stored entities (`EntityTest`'s 200-target
  aggregation: 200 service creates and deletes cost 7.5–15 s on CI); a test about the write path still creates through
  the service or the routes.
- `TestSeedState.restoreSeedAccounts()` — bootstrap/production-mode tests rotate the seed admin's password in the SHARED
  container; call this afterwards so later tests (and re-runs) see the pristine V3 state. Production-mode boots must
  also override `"mail.transport" to "disabled"` — the dev-default `log` transport is refused in production
  (`MailTransportTest`).

#### Hung-database regressions

- **Applies when:** a test needs the database to stop ANSWERING (not refuse connections) —
  checking the pool's validation/creation bounds, `statement_timeout`, or `/readyz` behaviour.
- **Requirement:** freeze the database one of two ways only. (1) `FreezableRelay` (a TCP relay in
  front of the shared container that holds every byte while `frozen`) for anything that fits the
  shared suite container: point `postgres.r2dbcUrl` at `relay.relayed(PostgresTestSupport.r2dbcUrl)`
  and give the app its own `postgres.pool.applicationName`. (2) `docker pause` on a DEDICATED
  `PostgreSQLContainer` (image from `PostgresTestSupport.IMAGE`) started and stopped by the test
  itself, as `DatabaseHangTest` does — NEVER pause or stop the shared `PostgresTestSupport`
  container, the whole suite runs against it. Thaw (`relay.frozen = false` / unpause) in a
  `finally` that runs BEFORE the application stops, so disposing the pool does not wait on silent
  sockets; the dedicated container is unpaused again (best-effort) and stopped in an outer
  `finally`. Every wait is a bounded poll (`withTimeoutOrNull` + `delay(100)`), never a sleep, and a
  call against the frozen database is wrapped in an outer `withTimeout` so a regression fails the
  test instead of hanging the suite. A test that must act while an exchange is ON THE WIRE (a commit
  sent to the frozen server) polls `relay.held` (the chunks the relay is holding) instead of sleeping,
  and JOINS a coroutine whose commit is held under `withTimeout(responseTimeout + margin)` WHILE STILL
  FROZEN: the commit await is cancelled at once, Exposed's pre-rollback `validate(REMOTE)` is bounded by the
  response deadline and poisons the connection, so the coroutine ends within it — that join IS the pin (thaw only
  afterwards). Put the freeze-to-join stretch in a `try { } finally { relay.frozen = false }` so a failed assertion
  fails the test instead of hanging it. A freezing test also arms a thaw WATCHDOG (a coroutine that thaws or
  unpauses after ~15 s), because the non-cancellable rollback cannot be aborted by an outer `withTimeout` and a
  regression would otherwise hang the suite; it cancels the watchdog as soon as the frozen exchange has returned,
  so a late thaw can never fake a "still frozen" assertion. Use short bounds (`maxValidationTimeSeconds=1`,
  `maxCreateConnectionTimeSeconds=1..2`, `maxAcquireTimeSeconds=2..3`, and `responseTimeoutSeconds=2` over
  `statementTimeoutSeconds=1`, which the boot invariant requires to be non-zero and strictly smaller) and expect a few seconds per case
  (`DatabaseHangTest`, with `maxCreateConnectionTimeSeconds=2` and `maxAcquireTimeSeconds=2` (the `/readyz` probe's 2 s
  deadline against a 3 s acquire is pinned by `ConnectionPoolTest`), sends its request and the `/readyz` probe against
  the paused database
  at once instead of one after the other; its dedicated container starts in a `@BeforeClass`, so the in-flight statement's two-second response deadline and the
  schema migration of its fresh database are what is left of the testcase's cost; allow extra wall when the container image is not cached).
- **Reference:** `server/src/test/kotlin/FreezableRelay.kt`, `ConnectionPoolTest` (the relay cases),
  `DatabaseHangTest`, and `.claude/docs/persistence.md` "A hung database is bounded".
- **Enforcement:** manual review (no gate can tell a paused shared container from any other test
  side effect); a pause of the shared container would surface as every later test timing out.
- **Exception:** none.

#### Prepared-statement cache

`PreparedStatementCacheTest` runs on a ONE-connection pool (`postgres.pool.maxSize=1`) so `pg_prepared_statements`,
which is per session, shows everything the driver cached; it pins the bound, the LRU eviction order, `0` = off, the
shipped default and the startup range. `InListQuantizationTest` pins the `IN`-list padding (bucket sizes, Exposed text
count, same rows as the unpadded list). A new request-sized `IN` in `conformance/` pads with `quantizedForInList`
(`.claude/docs/persistence.md` "Prepared statements").

#### Coverage gates

Backend Kover enforces line- and branch-coverage floors in `server/build.gradle.kts` (`minBound(97)` line,
`minBound(79)` branch, wired into `check` via `koverVerify`). The floors sit just below current actuals — the convention
is to **re-measure and raise** them as coverage improves, never to lower them for new code: `check` runs only
`koverVerify`, so run `./gradlew :server:koverXmlReport` for fresh actuals. Frontend vitest enforces thresholds in
`web/vite.config.ts` (`test.coverage.thresholds`: 97 lines / 96 statements / 95 functions / 92 branches, same re-measure
convention — the current actuals are noted in a comment beside them); run `cd web && npm run test:coverage`. One
class-scoped Kover exclusion exists (`server/build.gradle.kts`, commented in place): the sixteen pure-data blueprint
DTOs in `blueprints/Blueprint.kt` (2.18.0 added `BlueprintTiers`; its rules live in `BlueprintTiers.kt` and stay
measured), the four logic-free entity DTOs in `entities/Entity.kt`, the six ontology-import DTOs, the four entity-query
wire DTOs in `entityquery/EntityQuery.kt` (`QueryDiagnostic`, `EntityQueryProblem`,
`EntityQueryCheckRequest`/`Response`), and the two findings-bearing problem bodies (`EntityInvalidProblem`,
`CatalogFileInvalidProblem`), whose compiler/kotlinx-serialization synthetic constructors carry one unreachable branch
per optional field — a logic-free @Serializable family is the ONLY thing that may join that list.

#### Static analysis (detekt)

`./gradlew detekt` runs detekt over `core` + `server` (plain rule sets, no type resolution) and rides `check`, so
`build` fails on any finding — the gate is zero findings with **no baseline file**. Repo tuning lives in
`config/detekt/detekt.yml`, layered on the bundled defaults; every override there carries a one-line comment naming the
deliberate idiom it protects (wildcard Ktor imports, the flat feature-package layout, declarative `*Routes.kt`
registrars, the validation-throw convention, guard-clause returns). Fix new findings in code first; extend the config
only for a genuinely deliberate idiom, and prefer a config override over `@Suppress` (a per-site `@Suppress` needs a
one-line justifying comment, on its line or directly above it — pinned by `SuppressCommentTest`) — with one deliberate
inversion: `TooGenericExceptionCaught` stays ACTIVE and each of the twelve best-effort boundaries across seven files
(import loops, URL fetch, mail sends, jq evaluation) carries its own justified `@Suppress`, so a new generic catch is a
finding until it earns one. Runs in seconds, no Docker — safe to run anytime, unlike the test suite.

#### Frontend static analysis (sonarjs + knip)

The SPA's counterpart, same zero-findings/no-baseline policy: `cd web && npm run lint` carries `eslint-plugin-sonarjs`
(recommended set) plus core size/complexity backstops tuned generously for React's one-function-per-page architecture
(`cognitive-complexity` 40, `complexity` 50 — backstops against future monsters, not targets); every override in
`web/eslint.config.js` carries the idiom comment. `cd web && npm run knip` is the dead-code gate (unused
files/exports/dependencies; test files count as entries, so a flagged export is unused even by tests) — the generated
`src/api/schema.ts` is excluded from eslint only (type-checked by `tsc`, not style-linted); knip traces it like any
module, and since knip 6.36 an export used only inside its own file counts as unused.

#### Frontend tests

Vitest + happy-dom + Testing Library, **co-located** next to the source (`Foo.test.tsx` beside `Foo.tsx`).
`src/test/setup.ts` imports `../i18n` and forces `en`, so text assertions match the English resources;
`src/test/render.tsx` is the shared wrapper and — like every file-local `MantineProvider` — must pass **`env="test"`**
(since Mantine 9.4 the Popover/Combobox dropdown is `display: none` until Floating UI sees a real bounding box, which
never happens in happy-dom, so Select-option clicks silently fail without it). `src/test/http.ts` holds the
fetch-stubbing helpers. `locales/parity.test.ts` enforces EN↔PL key parity for every shipped language (auto-discovers
language folders; also pins folders == `SUPPORTED_LANGUAGES`).

#### Runtime OpenAPI conformance

Every `/api/` interaction the server test suite produces is validated against `documentation.yaml` by the
`OpenApiConformance` Ktor client plugin (`server/src/test/kotlin/OpenApiConformance.kt`), installed via the shared
`toadieTestClientDefaults()` — so `jsonClient()`/`authedClient()` traffic is checked automatically and drift (undeclared
endpoint/method/status, response-schema or content-type mismatch) fails the exercising test with the validation report.
Response side is fully validated; request-side validation is ignored except unknown-path/method (tests deliberately send
malformed payloads and missing tokens). The published OpenAPI **3.0.3** spec is fed to the validator verbatim, exactly
as external consumers receive it; The validator injects `additionalProperties: false` into every schema (strictness: an
undeclared response member fails), which is why the three findings-bearing problem bodies REPEAT `ProblemDetail`'s
members instead of composing them: an `allOf` is validated per branch, so each branch rejects the other's members, and
the library's `withResolveCombinators(true)` merges branches but drops `nullable` (2.3.1 tried both — keep the copies).
`OpenApiSpecTest` pins the version, nullable-response validation, and that the document stays 3.0-compatible (use
`nullable:`, never `type: [..., "null"]`) plus static invariants (unique operationIds, 401/500 declared, paths under
`/api/v1/`). `-Dopenapi.conformance=warn|off` relaxes enforcement for drift triage only (default `fail`). A coverage
report (exercised vs. declared operation/status pairs) is written to
`server/build/reports/openapi-conformance/coverage.md` after each test run (each JVM writes its raw hits to
`raw/<task>/<worker>.txt` and re-renders the report from the union of every raw file under a file lock; each Test task
clears only its own raw directory when it starts) — a report, not a gate; the one gap class left deliberately
unexercised is every operation's declared `500` (the public API offers no honest way to force one — don't chase them).
Tests that use `testApplication`'s default `client` bypass the plugin — prefer `jsonClient()`. `NegativeIdTest`
GETs/DELETEs `-1` on every by-id operation so the pre-routing negative-id `400` stays declared on each (the conformance
plugin fails an undeclared status).

#### Production-mode HTTP posture

`ProductionHttpTest` boots the REAL Netty engine (`EngineMain.createServer` with `-P:` overrides,
`ktor.development=false`, `mail.transport=disabled`, rotated seed password + strong JWT secret) because Ktor's test
engine never surfaces the header-after-commit failure the HTTPS redirect used to hit: it pins the 301 with the security
headers, `X-Forwarded-Proto: https` skipping the redirect (the k8s probe contract, incl. `/healthz` + `/readyz`), and
that only `X-Forwarded-Host` may name the redirect target. `ForwardedHeadersTest` pins `http.proxyHops` (rate-limit
buckets key on the LAST `X-Forwarded-For` value, more hops than entries falls back to the last, an all-blank header
leaves the direct address, a junk `X-Forwarded-Port` is ignored) and `RawForwardedForLinesTest` — the ONLY test that
pins header-LINE folding, since ktor-client merges repeated `header()` calls into one wire line — the genuinely separate
lines via a raw socket; `HealthTest` the two probe endpoints in development mode. Restore the seed accounts in `finally`
(the production boot rotates the admin).

#### Sample catalogs

`SampleCatalogTest` loads
`sample-data/backstage/commerce-payments/catalog-info.yaml` through the real import API and pins
the 40 `CREATED` / 2 `CREATED_WITH_FINDINGS` result, the four intentional reference findings,
and the 42 report-only `SOURCE_MISSING` findings. The frontend's
`sampleCatalogImport.test.ts` parses the same moved fixture with the production YAML parser.

#### Conversion export (phase 2)

The Port -> Backstage engine is tested in four layers, none leaning on
the real ontology's names except the last: `CodecsTest` (each codec's export half and the `DocBuilder`
write rules, plus the drift guard that `specOf`/`specStrings`/`specLists` cover every field the
catalog's own `SPEC_SHAPES` declares), `BackstageExportTest` (the whole pure pipeline over the
`ExportFixtures` world: identities, target-namespace references, rule-order unions, the derive pass
over a filtered snapshot, `OWNER_TRUNCATED`/`TARGET_*` findings, the footprint merge preserving
unowned labels/tags/links/foreign `dependsOn` entries, `INVALID` rows kept out of `files`, an entity's properties decoded
once and only when its turn comes),
`ConversionRoutesTest` (the endpoint over a throwaway mapping: filters, `entityId`, `merge`, the 400
ordering (including 400 before 404), `404`, the `409` for a stale mapping, no audit, the ledger `400`/`429`
and the wait for room at the service seam, the proof that ONE reservation spans both reads — `peak(merge) == peak(no merge) +
the catalog read's own cost` — and that a narrow export reserves only the files it can merge over, no
`null` member on the wire) and
`SampleConversionTest` — **flagship test A**: the Port sample, loaded through the real APIs and
converted by the default mapping, equals the checked-in Backstage sample modulo an EXPLICIT deviation
list (the three hand-restored edits that carry the four reference findings; no wildcard tolerance, and a listed deviation
that stops differing fails too), with zero mapping findings/drift, SKIPPED rows exactly the Port-only
entity counts, the two `OWNER_TRUNCATED` rows, every row's `unmapped` inside the pair's declared
`lossy`, and a second export identical. `TOADIE_DUMP_BACKSTAGE_SAMPLE=<file>` makes that test write
the raw export response — the first step of regenerating the Backstage sample
(`sample-data/backstage/commerce-payments/README.md`).

#### Conversion import (phase 4)

The Backstage -> Port engine mirrors the export's layers, again on the
`ExportFixtures` world: `PortImportSafetyTest` (the never-lose-Port-data cases: a partly resolved many-valued relation,
two rules shadowing one field, unknown tags, `links: rest` item merging and claimed titles, inexpressible tag values,
shadowed and duplicated import targets, placeholder namespaces, the entity value rules keeping a document and its
referrers' relations out of the batch), `ImportCodecsTest` (each codec's import half and the `Leaf` verdict algebra,
plus
the property that `import(export(x)) == x` over a whole fixture workspace modulo the pairs' declared
lossy properties and the single-owner truncation), `PortImportTest` (selector pairs and the fallback,
`dependsOn` partitioned by the target's blueprint, dropped references and owners reported, namespace
skip, identity collisions refused for BOTH documents whatever their order, a shape-invalid document
INVALID alone while its referrers drop the reference, team containment, Port-only properties/relations/
icon preserved, `Absent` removing only a cleanly absent leaf and `Kept` never removing, INVALID rows
absent from `documents`), `ConversionImportRoutesTest` (the endpoint over a throwaway mapping: the
export-import-convert-again identity, no audit, `404`/`400`/`409`, the ledger `400`/`429` at the service
seam with every reservation released, no `null` member) and `SampleImportConversionTest` — **flagship test B**
(see `conversion-mapping.md`; a second test converts the sample OVER the loaded Port sample with `merge` and asserts
only the two unavoidable difference classes): each deviation is a `(identity, path, converted value, Port value)` record
whose
converted value is asserted before the Port side is consulted, with no wildcard and no field overwritten
wholesale.

#### Catalog import `replaceExisting`

`CatalogImportReplaceTest` pins: the flag off or omitted
behaves as before (`CONFLICT`, file untouched); `UPDATED` in place (same `fileId`, revision +1, the
UPDATED event with the field diff, dry-run `UPDATED` with a null `fileId` and nothing stored);
`UPDATED_WITH_FINDINGS` with the `catalog_file.updated` audit (`waivedFindings`, `import`,
`withFindings`); `UNCHANGED` without a batch URL (nothing written: no event, revision, stamp;
findings still reported) and its audit; under a batch URL the sync semantics (an editor-typed,
never-synced reference re-imported identically is `UNCHANGED` yet a recorded `SYNCED` event with
revision +1 and `updated_at == last_synced_at`, a matching re-sync doing the same again, equal to
`POST …/sync`); the `sourceUrl` keep / move / re-stamp rule; in-batch duplicates (including
case-variants) staying `CONFLICT`; replacing through a differently-cased name; a blank namespace
resolving to the default; a soft-deleted identity `CREATED` with a new id; the vanished-file create
fallback (via the `activeRowLookup` seam); and real-vs-dry-run row parity on a mixed batch.
Expected revisions (2.29.0) add: a matching token `UPDATED`/`UNCHANGED`; a stale one `STALE` with no
history event, no revision bump and no `catalog_file.updated` audit, the concurrent edit kept, the
real run naming the counterpart's `fileId` while the dry-run keeps it null; the stale no-op (an
identical document with a wrong token is `STALE`); `0` against an active twin `STALE`, creating
otherwise, and `CONFLICT` kept without `replaceExisting`; a soft-deleted identity and a counterpart
vanishing at the lookup seam `STALE` rather than resurrected; dry-run parity; and a malformed
`expected` `400` on both endpoints. The rule: `.claude/docs/persistence.md` "Import expectations
(entities and catalog files)".
`CatalogFileAtomicHistoryTest` adds the fault injection (a failing history insert rolls back that
replace whole, audits nothing for the row; adjacent rows still commit). Frontend:
`ImportCatalogFiles.test.tsx` (the switch reaches Check and Import, the three statuses and
summaries) and the two wire cases in `catalogFiles.test.ts`; e2e: the second scenario of
`round-trip.spec.ts`.

Entity history (V51) has four classes. `EntityEventsTest` is the pure diff: one case per rule of
`entities/EntityEvents.kt` (identical states change nothing, scalar from/to, list added/removed,
reorder = nothing, scalar-to-list reshape, per-key properties and relations, yaml/markdown/proto
and object/array-of-object/comma/over-long values named only, the `sourceUrl` pseudo-field, 41
fields = 40 + `more`, the shared 4,000-character value budget, param-name collisions impossible)
and the `replaceEvent` rule per write kind. `EntityHistoryTest` mints through the real service and
reads back via `TestEntityEvents` (a no-op PUT records nothing while `updatedAt` moves, a
sourceUrl-only change records, an unchanged sync still records SYNCED, a rename's own event plus
the cascade events across relations / team / format team|user, `origin=import` and pass two's
`import-deferred`, EXISTS/INVALID/STALE rows mint nothing, document text never reaches the stored
params — including the text of a property the blueprint has since dropped or that carries a `spec` —
DELETED outlives the entity, a bulk write's `origin=bulk` + `bulkId`). `EntityAtomicHistoryTest` ports `withFailingEventInsert` to
`entity_events` (a failed CREATED leaves no row; failed UPDATED/SYNCED/DELETED leave the entity
row byte-equal by `row_to_json`; a failed event at the end of a rename rolls back the rename and every cascaded referrer;
a failed import row is an ERROR while its neighbours keep rows and events, and so does a failed
pass two and a failed bulk-change row; two overlapping PUTs queued behind `EntityWriteBarrier` each diff from their committed
predecessor). `EntityWriteSitesTest` is the source grep (the `SsoConfigTest` idiom, whitespace-joined
and alias-aware, with a self-test on synthetic sources) pinning the five write sites of the
`entities` table and the single `replaceRow` caller, the Enforcement of `persistence.md` "Entity mutations and
product history"; `IntegrationMcpTest` pins the MCP origin and service-account attribution, and
`StorageCollectorsTest` the counted `entity_events` table. `TestEntities.remove` deletes as the
row's creator, because every delete now needs an acting user.

Each Port sample test explicitly provisions its required `composition`/`deployment` hierarchy
values and snapshots the prior dictionary, including entry IDs. Cleanup removes sample entity
and blueprint references before restoring that dictionary. Every case must pass independently
on a freshly migrated database; never rely on another sample test having added `deployment`.

#### Blueprints (V27)

`BlueprintValidationTest` is the pure rule table (one case per rule in
`.claude/docs/port-data-model.md`, no database); `BlueprintReferencesTest` pins the pure
target/rename helpers; `BlueprintTest` drives the routes with Port-shaped JSON bodies and pins
that a response carries NO `null` members (assert on the raw body, not a decoded DTO — the
feature-local `explicitNulls = false` serializer is what keeps the wire Port-native), the
unknown-key 400, the cascade rename observed on the dependent's GET, and the delete 409 naming
the referrers; `BlueprintConcurrencyTest` is the tag-category held-lock proof for a relation
create racing its target's delete (one wins, never a dangling target). `SampleBlueprintsTest`
is executable documentation for `sample-data/port/commerce-payments/blueprints/` — since
v1.25.3 the baseline
ontology in `.claude/docs/ontology.md`: it POSTs the fifteen files in dependency order, pins the
round trip, and asserts the model contracts — now every registry-mirroring enum
(per-kind types, lifecycles, label value lists, tag categories, the yes/no label booleans and
their kind applicability) is checked by ONE call: the default conversion mapping
(`sample-data/port/commerce-payments/mapping/backstage.json`) is POSTed to
`/api/v1/conversion-mappings` and must answer ZERO blocking findings AND ZERO drift (the test-side
`LABEL_PROPERTIES`/`BOOLEAN_LABEL_PROPERTIES`/`BACKSTAGE_KIND` tables are gone — the mapping is the
single source), and stays quiet on the Errors report; only the Port-only facts no mapping can state
(`dataset`'s lifecycle and flags, `_user.employment_type`, the Port-only `cluster.hosting_model` against
the `hosting-model` label, and `uniqueItems` on the tag-mapped `languages`/`frameworks` arrays) keep explicit assertions. The
`hierarchyRelations` map defines the `composition` and `deployment`
forests, direct and inherited ownership match the declared model, and the protected system
blueprints remain the seeded rows. (The
v1.23.1–v1.25.2 feature-showcase set and its union assertions were retired with it; the pure
rule tables carry that coverage.) `SampleEntitiesTest` is the same for
`sample-data/port/commerce-payments/entities/`
(76 entities, the catalog landscape re-told in the baseline ontology): it loads the blueprint
set, POSTs every entity in dependency order asserting `201` with ZERO findings on create and
re-GET, pins the `properties`/`relations` round trip, and asserts the coverage the README
promises — every property and relation of every blueprint used, every `type`/`lifecycle`
dictionary value used (a dictionary being one `(property, enum)` pair, so `lifecycle` counts
across service/library/api; the one exemption is `system.type`, a taxonomy wider than the
five-system sample, for which a non-empty subset is enough — `PARTIAL_DICTIONARIES`), both `team` shapes, a multi-element relation array, an explicit
`null` relation, and dependency-safe file numbering. `SampleQueriesTest` does the same for
`sample-data/port/commerce-payments/queries/` (thirteen PUBLIC saved entity queries): over the loaded blueprints
and the 76 entities it POSTs every file (`201`, then the `409` that `queries/load.sh` reports as "exists,
skipped"), requires an empty `POST /entities/query/check`, and pins each query's per-blueprint node counts
through `GET /entities/graph?query=` — a rename that strands a sample query fails here.

`SystemBlueprintTest` pins the V31 rows — present with `system: true` on a fresh database,
seeded definitions equal `SYSTEM_BLUEPRINT_BASES`, DELETE 409, PUT rename 400, PUT removing/retyping
`email` or removing/reshaping `_user.team` 400, PUT extending with a property + relation +
`hierarchyRelations` 204 and read back, POST `_foo` 400, and `blueprint.updated` carrying
`system: true`.

#### Entities (V28)

`EntityValidationTest` is the pure rule table (one case per row in
`.claude/docs/port-data-model.md` "Entities", no database); `EntityReferencesTest` pins the
pure target/rename helpers; `EntityWireNamesTest` pins the wire field names (the Port shape,
not Kotlin defaults); `EntityOwnershipTest` (v1.26.0, phase 4 — 19 cases) is the pure ownership
and format validation: Direct and Inherited team rules on write and read, string/array shapes,
`_team` rename cascade observed on GET (including `format: team` properties), delete `409` then
`204`, `format: user` validation, Inherited computation (following paths, absent on `many: true`,
beyond `MAX_OWNERSHIP_HOPS`), the stale `TEAM_NOT_ALLOWED` after switching blueprints, the `400`
response body's `findings` array, and `ownershipHops` (the static walk the `team` filter's SQL follows); `EntityTest` drives the routes end to end — a
USER (no admin needed) creates/reads/updates/deletes, list filter/`q`/sort/paging including an
unknown `blueprint` answering an empty page, **team filter** matching Direct stored values,
`_team` identifiers, AND — v1.30.0 — the effective team of Inherited entities through a two-hop
path, on list and graph, with `total`/paging agreeing and the match following a parent's team
change (`EntityTeamFilterTest`, 2.76.0: the SQL predicate against the in-memory walk on every read, documents `jsonb`
refuses included), unknown-property/
required-missing/relation-target-missing/`TEAM_TARGET_MISSING`/`USER_TARGET_MISSING` `400`s,
the per-blueprint identifier `409` (case-insensitive, but the same identifier is reusable
across different blueprints), PUT changing `blueprint` `400`, delete-with-referrer `409`
naming the referrer from all three sources (relations, `team`, format-properties), rename
cascade observed on the referrer's own GET (covering team and format rewrites), blueprint
delete with active entities `409` naming the count, and pins that a response carries NO `null`
members (the `blueprintJson` posture, assert on the raw body) — plus the STALE case: PUT the
owning blueprint to add a required property, then confirm the entity's GET/list `findings` go
non-empty and its own next PUT is refused `400` until the missing property is supplied.
`SqlHelpersTest` covers `jsonStringOrArrayContainsFolded` rendering. `EntityConcurrencyTest`
is the two-table held-lock proof from `.claude/docs/persistence.md` "Entity targets under
concurrency (V28)": a relation create racing its target's delete (one wins, never a dangling
target), a blueprint delete racing an entity create against it (no orphaned entity survives),
and a `_team` delete racing an entity create against it (same rule applied to ownership).

#### Computed properties (phase 5, v1.27.0)

`JqCalculationTest` is the pure jq-bridge suite
(`entities/JqCalculation.kt`, no database): a plain value, string interpolation, a JSON `null`
result → absent, `empty` → absent, the first-of-`.a, .b` win, `range(1e9)` aborting promptly
instead of iterating, a compile error / `error("x")` / a type error (`.a.b` on a number) →
absent, `def f: f; f` → absent, `env`/`$ENV` shadowed even though the real process environment
is non-empty (`System.getenv("PATH")` proving it), `include "x"; .` failing closed with no
module loader ever installed, one compile per distinct expression text regardless of how many
times it is evaluated, and an oversized result → absent, never truncated. `JqCalculationTest`
(v1.29.0) gains bounded-executor cases through `evaluateBounded` with an INJECTED executor —
**hold the executor with a latch, never run a slow jq expression**, so no test strands a real
worker or burns CPU: parity with the synchronous path through the real pool; a deadline miss →
absent and the expression quarantined; a quarantined text is never resubmitted while a
different text still runs; the quarantine WARN is logged once with the `<blueprint>.<propertyId>`
context and no input value; pool rejection → absent, never quarantined, ONE saturation WARN
across many rejections, reset after the next accepted submission; caller cancellation
propagates `CancellationException`, quarantines nothing, and removes the queued task; a deadline
miss while the task is still QUEUED (a 1-worker pool whose worker is latch-held) is absent but
NOT quarantined and logs the saturation WARN once; 200
concurrent coroutines over 8 expressions on the REAL pool yield correct values and
`cacheSize == 8`; and the cache clear-on-overflow case. Two more cases pin the 2026-09-12 CI
fix (compile-before-the-clock, builtins loaded at construction, `.claude/docs/security.md`
"Bounded executor and per-expression deadline"): `JqEvaluator()`'s `builtinsLoaded` seam is
already true immediately after construction, before this instance evaluates anything itself;
and `evaluateBounded` of a malformed expression against an executor that fails the test if
ever submitted to answers absent with `quarantinedCount == 0` — a compile error never reaches
the executor or the quarantine set. `UrlFetchTest` pins the shared
`infra/concurrency/BoundedExecution.kt` bridge (`Executor.awaitBounded`) unchanged now that it
is extracted and reused by the jq evaluator. A boot pin: `computed.jq.deadlineMillis = 0` fails
startup, the `security.passwordReset.tokenTtlSeconds` range-validation idiom.
`EntityComputedTest`
is the pure mirror-walk/orchestration suite (`entities/EntityComputed.kt`): single-hop,
two-hop, and `many`-hop mirrors, one-level flattening, structural dedupe, an empty-but-resolved
`[]`, every broken-hop give-up case, the hop budget, a computed terminal of the landed
blueprint answering absent (never recursed into), each `$meta` terminal including the landed
row's own EFFECTIVE `$team`, the fan-out cap, one coercion case per declared `type`,
`computedPathBlueprints`' snapshot widening (including Inherited target ownership paths),
evaluation order (mirror → calculation → aggregation, each in its own declaration order), and
the stale-stored-key collision (computed wins). `EntityAggregationTest`
(`entities/EntityAggregation.kt`) covers inbound/outbound/self-targeting DIRECT candidates,
forward AND reverse `pathFilter` walks (including the `workload → service → system` reverse
shape), a foreign `fromBlueprint`, a malformed `pathFilter` entry, `count` answering `0` as a
value, `average` per period with an injected `now`, and each `property/<func>` including the
Long-vs-Double integral-result rule. `AggregationQueryTest` (`entities/AggregationQuery.kt`)
covers one hit/miss/absent case per operator, both combinators, nested rules, the depth cap,
and the always-array `$team` lookup. `EntityComputedTest`'s calculation cases run under
`runBlocking` (v1.29.0 — evaluation went through the bounded executor and became `suspend`).

`EntityTest` gains the route-level phase 5 cases: computed values appear identically on
create/GET/list, follow a related entity's later change, and are ignored by `q` and by sort; a
computed property id sent on POST or PUT is still `400 COMPUTED_PROPERTY` (unchanged since
phase 2); the `201` create response already carries computed values; Entity graph nodes never
carry any (the `computed = false` snapshot); `entity.created`'s audited `properties` count is
the STORED count, matching `entity.updated`, never the larger computed-inclusive response
count; and a dedicated case aggregates across roughly 200 target entities to prove correctness
at that scale, without asserting on timing.

#### Entity graph (V29/V30)

`EntityGraphTest` is the pure builder (`entities/EntityGraph.kt`,
no database): the both-ends rule including a hidden or stale relation target dropped rather
than surfaced as a MISSING node, relation array-value expansion and edge dedupe, the
`hierarchies` list carrying exactly the ids whose entry in the SOURCE entity's blueprint's
`hierarchyRelations` equals the edge's `relation` (two ids when two hierarchies share the relation,
empty otherwise and on ownership edges), the `"<blueprint>|<identifier>"` node-id grammar, and pass-through of
every other field. `EntityTest` carries the route-level graph cases: no filter, `blueprint` as
an IN with two values, an all-unknown `blueprint` list answering an empty graph rather than
`400`, `q` folding (`"Żółw"`/`"zolw"`), `401` for an anonymous caller, and the edge's `hierarchies`
list observed end to end after PUTting a blueprint's `hierarchyRelations` — plus pins that the
response carries NO `null` members. Three cases join `BlueprintValidationTest`'s rule table for
`hierarchyRelations` itself: unset stays absent; each value must name a relation is `400`, and naming
a `many: true` relation is `400`. `EntityGraphLayoutTest` is the `GraphLayoutTest` twin over the
V30 table PLUS one dedicated case proving the two layout documents are independent — a save
through `/entity-graph-layout` never appears on `/graph-layout` for the same user, and vice
versa. On the frontend, `web/src/test/reactFlowStub.tsx` is the shared React Flow stub
(extracted from `Graph.test.tsx`) that both the Backstage `Graph`/`Hierarchy` page
tests and the new `EntityGraph`/`EntityHierarchy` page tests drive, so the canvas contract is
pinned once rather than duplicated per page.

#### Entity read budget (2.4.0, prepaid admission 2.19.0)

`EntityReadBudgetTest` is the pure suite
(no database): `estimatedHeapBytes` per shape (`JsonNull`, a scalar, an array, an object, nesting),
the write-cap pin (`MAX_WORKSPACE_DOCUMENT_BYTES x ENTITY_SKELETON_ROW_RATIO <= READ_BUDGET_BYTES`, one
invariant for the paged readers and, since 2.47.0, the graph/Errors scan: a whole-workspace read over a cap-sized workspace
always fits alone; and the per-row admission model: an ASCII workspace at the cap with 10,000 rows fits
`READ_BUDGET_BYTES` with its per-row objects and peeked row, a worst-case non-Latin-1 workspace's line is lower (12 MiB
fits, 14 MiB does not), and `peeks` prepays the largest SHOWN row or, for the scope read with nothing shown, the largest
row of all), and the calibration pin — the baseline ontology's sample documents AND three committed probe-shaped
fixtures (`server/src/test/resources/read-budget/{lean,typical,rich}.json`, ~200 entities each, emitted from the capacity probe's
`generateOrg` in `EntityRequest` shape) decode within `ENTITY_FULL_ROW_RATIO` and `ENTITY_SKELETON_ROW_RATIO` (workspace-level
sums; the ESTIMATOR's figures, not a heap measurement). `QueryReadsTest` pins `Query.propertyReads()` (none / named blueprints /
all, `OPTIONAL MATCH`, `EXISTS`, inline maps and `$fillTier` counted, the metas not; a later clause's label never
narrows an earlier clause's `WHERE` read) and `Query.propertyKeys()`. `QueryKeptPropertiesTest` (2.81.0) answers every query shape of
the language, the sample queries included, from rows holding every property and from rows keeping the named ones: equal answers, and
no read of a property the list does not name. A new way to read a property in the language gets its shape there. `EntityReadLineTest` pins the line itself on a
workspace between capacity / 8 and capacity / 3: the graph, a property-free query (also by `$identifier`) and the Errors report
answer, and so do the conversion export's read (2.75.0) and a query that reads a property (2.81.0), while a query whose own values
outgrow a private ledger sized for the others (an array of small numbers) is refused as too large, from the graph and from the export
(service level); over HTTP that query is the ordinary
429 beside a sibling that leaves exactly the others' room. It also pins that a UTF-16 document is admitted at
twice its characters (the same shape in ASCII and with one emoji differ by about their character count).
`ReadLedgerTest` is the pure ledger suite
(`infra/concurrency/ReadLedger.kt`): `reserve` admits its whole estimate at once and releases it
on close, an estimate that alone exceeds capacity is `ownRequest = true`, one that only fails
beside a SIBLING is `ownRequest = false` and leaves the sibling's room untouched, decode charges
draw the prepaid estimate down without moving the shared total (and only the excess is reserved),
estimates summing beyond capacity admit exactly the reads that fit and refuse the rest up front,
16 concurrent admissions on Dispatchers.Default admit exactly capacity / estimate (no timing —
every admitted reservation is held until each attempt has returned), `peak` tracks the highest
in-flight total without shrinking, and a non-positive charge is a no-op. `EntityQueryRouteTest`
adds route-level cases via `TestEntities.tunedService(readLedger = ReadLedger(capacity = 1))`
(the same private-service-injection idiom `queryService` already uses for the entity-query
deadline/permit seams) — a 1-byte capacity trips on the raw `octet_length` of even a bare
`{"properties":{},"relations":{}}` document, deterministically, with no timing: the plain graph
AND the query graph both refuse `EntityQueryInvalidException`/`WORKSPACE_TOO_LARGE`, and `list`
refuses `BadRequestException` once its blueprint has a SELF relation (so `narrowTargets` widens
to the blueprint's own active rows — a relation-less blueprint would widen only to `_team`/
`_user`, which may hold zero rows and never trip a tiny capacity). "A whole-workspace graph read
is decided entirely at admission" measures the unconstrained read's `peak` P, then pins that
capacity P admits it (peak still P, nothing in flight afterwards) and P - 1 refuses it with
`WORKSPACE_TOO_LARGE` (the `OntologyIntegrationFilterBudgetTest` idiom). Contention is pinned
without concurrency: a second reservation pre-reserves the shared ledger (`reserve(capacity - 1)`), so `list` and `graph`
answer `TooManyRequestsException` (never the own-request `400`) and succeed once it closes with
zero bytes left in flight; the writer exemption is pinned by `create`/`update` succeeding on a
capacity-1 ledger that refuses every read. 2.47.0 adds the response side: `ReadLedgerTest` pins `recycle()` (after it a
charge moves the shared total only past `held`, and a sibling still sees the room as occupied), `ChargedJsonBodyTest`
the chunked encoding (byte-identical to `blueprintJson.encodeToString` for ASCII and non-Latin-1 text and across chunk
boundaries, one 64 KiB charge per chunk, a refusal surfacing unchanged), and `EntityResponseBodyTest` the routes (same
bytes, `Content-Type`, `Content-Length`, gzip) and the refusals when the response outweighs the decode estimate (private
ledger capacity = the read's measured `peak`: `400` alone; a sibling leaving exactly that room on a roomy ledger: `429`;
over HTTP the app's ledger gets the sibling, the `429` is the response's and one chunk more room answers it). Existing
pins across `EntityTest`, `EntityQueryRouteTest`, `EntityGraphTest`, `QueryEvaluatorTest`,
`QueryEvaluatorScaleTest`, `QueryTckCasesTest`, and `EntityAggregationTest` stay GREEN unchanged
(the default-capacity ledger never trips at ordinary test-fixture scale) — `EntityGraphTest`'s
own fixtures were mechanically updated for `EntityGraphSource.relations` replacing `.document`.

#### Narrow list and read (2.60.0)

Five suites pin that a page or a single read fetches only the rows its answer consults (`.claude/docs/security.md` "A
page or single read fetches only the rows its answer consults"). `EntityNarrowReadParityTest` builds TWO service
instances over one database (`TestEntities.tunedService(narrowReads = false)`, exactly the 2.59.0 read, and the narrowed
one — the suite itself runs with the switch ON) and compares the encoded `EntityResponse` items, `total` and `revision`
as text, plus `abandons == 0` on every corpus (a fallback would answer correctly and hide the gap): the sample ontology
loaded through the import (every blueprint and the no-blueprint list, page sizes 1/20/100 over every page, three sorts,
`q`, `team` Direct and Inherited, `identifier`, a single read of every entity), 24 seeded randomized ontologies planted
VERBATIM beside `seedBare` (`TestBlueprints.plant`/`TestEntities.plant`, no validation, any document text: self
relations and cycles, mirror depth 0-3 with every terminal kind, Inherited chains whole and broken, every aggregation
shape, `format: team|user` values, and hostile references: dangling, case-variant, non-ASCII, soft-deleted twins, NUL,
over-long, an unpaired surrogate; every assertion message names its seed; no time-based `average` aggregation, `list`
reads the clock), and a fixed hostile-reference fixture. `EntityNarrowReadBudgetTest` pins the reservations with
`ReadLedger.peak`: a reference-free page answers on a one-byte ledger, the peak does not grow when unreferenced rows are
added to a target blueprint, the exact peak admits and one byte less is the own-request `400` with nothing in flight, a
sibling holding capacity minus one is a `429` and the read answers once it lets go, an aggregation page's peak follows
the source rows that name its entities only, each cap (injected `NarrowReadLimits`) returns the whole path's response, counts once and
never double-books, and a service page of 20 on the sample ontology prints its before/after peak.
`NarrowEntityIndexTest` (pure) pins demand recording, known absence, a blueprint outside the allowed set, a sealed miss,
an inbound question (a demand once, then exact, in id order; refused about a blueprint that is no source), the caps and `storable`; `EntityProbeCompletenessTest`
(pure, randomized) pins that every lookup `computedProperties`, the effective team and `entityFindings` make is one
`probeComputedLookups` makes, and asks inbound only about an `inboundAggregationBlueprints` blueprint;
`EntityIdentityProbeSqlPlanTest` and `EntityInboundProbeSqlPlanTest` pin the shipped probes' plans, and
`EntityRelationTargetsTest` that the V66 function names every identifier Kotlin reads from a stored document. A test that relied on list/read reserving whole target blueprints is updated by giving it
a real content demand (a mirror through the relation), never by weakening its assertion.

#### Narrow writes (2.69.0)

Three suites pin `.claude/docs/security.md` "A write judges a document against the rows it names, not the rows it might
name". `EntityWriteParityTest` builds two service instances over one database
(`TestEntities.tunedService(narrowReads = false)` is 2.68.0's write) and drives each through the SAME script in its OWN
universe (a private prefix on every blueprint and identifier, normalised before comparing): creates with responses
(mirrors, a calculation, an inbound aggregation, an Inherited team), a case variant, a soft-deleted target, NUL, a lone
surrogate, an empty and an over-long reference, a self reference, an undeclared relation and property, a duplicated
`many` value, missing teams and users, a missing required property, 3,000 and 5,000 references in one document, updates
with a self reference and a ghost, a rename that renames its own reference, cascading renames of a target and of a
`_team`, the lenient and the strict undeclared-key clear, an unlink, a source sync (refused, then applied) and a
two-pass import (a deferred cycle, a refused row, an existing row, a replace), and a create that a dangling reference
already names (its response's inbound count is non-zero); the transcript of outcomes, then every stored row and every
history event, is compared as text. One run uses the default bounds (exactly the 5,000-reference write falls back,
`abandons == 1`), one a one-identity bound (nearly every write falls back and still answers the same).
`EntityWriteStatementsTest` gives the service its own database handle whose connection factory records every statement
text the driver is asked to prepare: the import create and the public create execute the same statements in a workspace
of three targets and of 600 more, read no content row of a related blueprint except by its id, and the whole twin DOES
(the detector's own control); with the switch off an import create executes exactly the public create's statements; a
third test pins that a create on a blueprint with an inbound aggregation loads the response's rows whole ONCE before the
insert, probes only for its findings and fetches no content row by id (no rehearsal, no inbound evaluation under the
lock), with the response's inbound count equal to the whole twin's; it prints the lists. `EntityWriteCapsTest` plants
bare rows (one blueprint to 1,999, then the registry to 9,999) and crosses each boundary on the narrowed service while
both twins refuse with the same messages in the same order (registry, then blueprint, then bytes). A fourth case pins
the byte boundary to the byte: an active row with a team and a soft-deleted row with a large document and team leave
exactly `bytes(active documents + teams) + incoming` of room, which both twins accept, and one byte less, which both
refuse (dropping the team sum, or counting the deleted row, fails it). The existing `EntityImport*`,
`EntityAtomicHistory*`, `EntityBulk*`, `EntitySync*`, `EntitySourceSync*`, `EntityNarrow*`, `EntityTest`,
`EntityConcurrencyTest` and the blueprint cascade suites run unchanged.

#### Shared workspace (2.49.0)

`ReadLedgerSharedTest` is the pure suite of the ledger's `SharedHold`
(`infra/concurrency/ReadLedger.kt`, `.claude/docs/security.md` "A long-lived shared holder is charged to the read ledger and makes
way under pressure"): settling keeps what was charged and releases the unused estimate, a hold counts toward the in-flight total and
the interval peak, a read `beside` a hold it can never fit beside is its own request (one that fits later is contention), an idle
hold is evicted by a refused admission or a queued/waiting reader only when that admits it (never a leased hold, never for a
background reservation), the last lease released or a close leaving a waiter short evicts it, a retired hold takes no lease and is
freed by its last release, `adopt` moves charged bytes without moving the total (a retired hold adopts nothing), the eviction
callback runs once and never on retire, a second active hold is refused, an eviction whose freed room a lock-free reserve takes
first (made from the eviction callback, the one code that runs between the free and the booking) ends in one ordinary refusal with
nothing leaked, and a racing run (`Dispatchers.Default`) leaves nothing booked. An idle hold and a waiter its room would admit never
coexist (eviction grants the waiter first), so "retiring frees an idle hold at once and a leased one at its last release" queues its
waiter behind a leased hold — and the variant of that race where the taken room comes back before the retry has no deterministic
test (`admitByEviction`'s KDoc says why). `ReadLedgerWaitTest` adds a waiting read beside a hold and an
uncounted own-request refusal. `SharedWorkspaceTest` drives `entities/SharedWorkspace.kt` over a FAKE loader (no database, an
injected clock, one `runBlocking` thread, gates instead of sleeps): single-flight builds, the acceptance rule (revision, ticket,
age), retirement and eviction, contention and own-request refusals of the build (the latter uncounted and marking the revision
unshareable until it moves), the real rollover (a build that does not fit beside the retired-but-leased generation queues for room
and is granted when its last lease is released), a build that read an earlier revision than the reader's (published, answered as
null), the build-lock wait (no budget: refused at once; at most `SHARED_BUILD_MAX_WAITERS` waiting; a waiter cancelled in the queue
leaves it and the lock free), the build-lock refusal naming no bytes (inside a waiting reservation it is rethrown at once and
counted once, never a zero-byte wait), cancellation of a builder (nothing booked, lock free) and of a reader (lease released), the
background reader (never waits, yields to a queued reader), a generation that leaves room for a whole graph read but not for a
scope read (never published, its revision unshareable), giving a generation up (`giveWay`) and the room figures.
`SharedWorkspaceLoadTest` runs the loader against the database through
`TestEntities.tunedService(sharedWorkspace = true)`: the rows strictly in id order, the test's own decoded and present, no
soft-deleted row, every row's blueprint an active one (the shape of the shared database, never its absolute contents), one snapshot
even when a write commits between the revision read and the rows (the loader's `afterRevisionRead` seam), the held bytes rising by
exactly the added rows' figures, and the generation's own blueprints, hierarchies and query schema; each case ends with only the
generation booked (`inFlightBytes == sharedBytes`). `SharedWorkspaceSitesTest` pins the seven bump sites, the four `blueprints`
write sites (each reached from a function that bumps) and that only the shared workspace settles or adopts ledger bytes (the
`EntityWriteSitesTest` source-scan idiom). `OntologyRevisionTest` adds the 2.49.0 write paths (`.claude/docs/persistence.md` "A
write that changes what a whole-workspace read shows bumps the ontology revision in its own transaction"). The shared workspace is
OFF in the shared suite (`EntityReadSettings` defaults to off, and `TestEnvironment.configureApp` sets
`entityRead.sharedWorkspace=false` for every test application while `application.yaml` defaults it to `true`): fixtures write
`entities`/`blueprints` rows without a bump, every test service would decode the whole shared database once, and the 2.48.0 budget
suites (`EntityReadBudgetTest`, `EntityReadLineTest`, `EntityResponseBodyTest`, `EntityReadWaitTest`, `QueryReadsTest`) pin the
unshared admission arithmetic unchanged — left untouched, they are the proof that `ENTITY_SHARED_WORKSPACE=false` is 2.48.0. The
suites that turn it on (`tunedService(sharedWorkspace = true)` or `configureApp("entityRead.sharedWorkspace" to "true")`, and the
whole Playwright suite against the compose stack) create their fixtures through the services (which bump).
`SharedWorkspaceRefreshTest` (2.80.0) runs the refresh against the database: after a create, edit, rename with its cascade, sync,
import, bulk change, restore, review mark, hand-made SQL change and delete, the refreshed workspace equals a whole load field by field
and in booked bytes, fetched exactly the rows that write touched and holds the base's own instances of the others; a write committing
during the refresh is left to the next one; every base it must refuse; and the service's own choice between the two. The fake-loader
half is `SharedWorkspaceTest`'s (the base leased while it is read, the fallback to a whole load, cancellation and failure) and the
findings taken over are `SharedFindingsTest`'s.
`SharedFindingsTest` drives `entities/SharedFindings.kt` over a hand-made hold, no database: rows judged once however many readers
arrive, filled by what a read shows, their bytes on the hold and leaving with it, nothing kept without room beside the widest read
and a report of everything kept (in steps as in one go, declined once), without the lock in time, under contention (a later read keeps them) or after retirement, and never a counted refusal.
`SharedWorkspaceReadTest` drives the READERS (`entities/EntitySharedRead.kt`, `.claude/docs/security.md` "A shared read holds only
its own working set, beside the generation it leased"): parity with an unshared twin at one revision for the unfiltered, `blueprint`
and `q` graphs, a property-free and a property-reading query, a `$rules` query over a fake facts source, the Errors report with
saved queries and a scope with undetermined rows; unknown-blueprint filters; one build for several reads (concurrent readers wait
for the build in flight); read-after-write for entity, blueprint and HIERARCHY writes; `q` parity for mixed case, `%`, `_`, a
backslash and diacritics (graph, Errors, and `q` with a `query`), and the filtered graph and Errors bodies byte for byte; the `team`
filter over the shared generation, alone and with `blueprint`, `q` and a query (2.76.0); the kept findings (2.77.0: a narrow then wider reads of both readers equal
the twin's, every row judged once per generation, a blueprint write judged anew); the GraphQL/MCP `errors` (2.83.0) answering the twin's report over the shared generation with the same per-request budget charges, and refused at exactly the twin's raw and decoded limits; the own-request fallback (over a fake-loader generation: the lease is released
first and the unshared read evicts it, no refusal counted; through `graph()` and `errors()` beside a hold grown with `adopt`; and a
property-reading query at the least capacity that still publishes the generation, whose unshared `400` alone is counted); a scope
read giving a generation it cannot fit beside up (`giveWay`) and reading unshared, the reconciler's background read included; a
wait for room beside the generation, and a read cancelled while waiting for room or for the build lock (no lease left, nothing
booked); a query budget miss releasing its lease; the check results' lock taken within the request's wait (a request that misses it
evaluates and stores nothing); a rollover under a held lease; the Errors check phase
with and without a wait for a build in flight (a sibling reservation holding the whole ledger keeps the first build waiting under
the build lock); a reconcile cycle's lease and its background build refused while a reader waits; and the switch (off, on through
the routes, a malformed value refusing the boot). The byte cases measure a read's high-water mark as `snapshot().intervalPeak -
sharedBytes` after `endInterval()`, compare it with the room function evaluated on the generation itself plus what is charged on
top of it (the room is occupied at admission, so findings the generation does not keep, decoded `properties` past a query's property prepay and the `q` ids are
overflow, computed from the same rows), and size a sibling reservation from it so "fits" and "refused, nothing booked" are
deterministic. The Errors case measures the subject phase alone (`sharedOrUnshared` with `sharedErrorReport`): `errors()` runs the
check phase first, which any check-marked saved query elsewhere in the shared database would make the larger of the two.
`SharedGraphBodyTest` pins the unfiltered graph's kept body (`SharedGeneration.unfilteredGraphBody`, `.claude/docs/security.md`
"The response of a whole-workspace read is built inside its reservation"). Five cases run the real readers with the switch on: the
route answers the unshared response byte for byte (status, `Content-Type`, `Content-Length`; gzip when asked), encoded and then
cached; readers arriving together encode it once (`graphBodyBuilds`); a write between two reads answers the new graph; a
`blueprint` (also one naming every blueprint), `q`, `team` or `query` read never serves or fills it; and its `chargedBytes` ride
`sharedBytes` and leave with the generation (retired by a write, then evicted). Three drive one generation over a hand-made hold on
one `runBlocking` thread with a gate: a reader without the body lock in time builds its own and keeps nothing (a waiting one is
served the kept body), a body that leaves no room for the wider of a whole graph read and a scope read beside the generation
(`widestRoom`) is served and not kept, and a body
finished after its generation was retired is served and not kept.
The gzip variant (`SharedGeneration.keepGzipVariant`, `ChargedJsonBody.gzipVariant`) adds, over HTTP, that two gzip
requests and a mix of identity-only ones (`identity`, `gzip;q=0`, `br`) cost one compression (the variant carrying
exactly one `Vary` line) and answer the identity bytes under the plugin's own label (`identity`, or none), and a battery
of twenty `Accept-Encoding` values answered by the Compression plugin (the filtered graph) and by the kept variant (the
unfiltered one) must name the same `Content-Encoding` and `Vary` lines (and a body under the plugin's 200-byte floor is
answered identity) — the parity that pins `picksGzip` to Ktor's rule; and, on the service, one compression per revision
with its bytes on the hold and gone with it, plus the hand-made-hold cases (a body under 200 bytes gets no variant,
declined without room and not retried, a contention refusal keeps nothing and is retried, a retired hold drops it).

#### Bounded TTL store

`BoundedTtlStoreTest` is the pure suite of the bounded TTL primitive
(`infra/concurrency/BoundedTtlStore.kt`, injected clock, no database): `admit` reports `ADMITTED` then
`DUPLICATE` and re-admits a key after expiry, `REFUSE` at capacity answers `FULL`/null with live entries
untouched and expiry reopening admission (the sweep precedes the capacity decision), `EVICT_OLDEST`
never refuses, drops the eldest live entry and never evicts for a duplicate, the sweep drops an expired
entry queued behind a live one (the `SsoSeenStates` replay case a head-only purge would get wrong),
`issue` regenerates a colliding key and evicts nothing when its generator throws, `update` is an atomic
read-modify-write (absent sees null and inserts nothing, null removes, a replacement for an absent key
is an `IllegalStateException`) that sees expired entries, and `remove` hands a value out once even when
expired. Latch-synchronized contenders exercise the ceiling (32 issues into capacity 7 keep exactly 7),
single-use (32 removes, one winner), no lost increment (64 updates) and the evicting store settling at
exactly capacity; these are probabilistic races that a missing lock fails often, not on every run.
`MfaChallengesTest` races the policy too: 32 concurrent correct submissions give exactly one success,
and 32 concurrent wrong guesses under `maxAttempts = 5` give 4 `wrong_code`, 1 `too_many_attempts` and
27 `unknown_challenge`.

#### Catalog read budget (2.19.0)

`CatalogFileReadBudgetTest` drives a private service via
`TestCatalogFiles.tunedService(readLedger)` (the `TestEntities.tunedService` shape), no timing: a
capacity-1 ledger makes `graph`/`errors`/`export` answer `BadRequestException` (a unique fixture
file first, so the workspace is never empty); capacity 8 MiB with all but one byte pre-reserved by
a second reservation makes the same three answer `TooManyRequestsException`, and they succeed
once it closes with nothing in flight; "decided entirely at admission" measures an `export`'s
peak P and pins capacity P admits it (peak still P) while P - 1 refuses; and the paged list,
`read`, `check` and the `importCheck` dry-run succeed on a capacity-1 ledger without ever touching
it (`peak` 0). `ReadLedgerTest` and the entity suites are the shared mechanics (above).

#### Entity bulk change (2.38.0)

`EntityBulkPlanTest` is the pure planner (`entities/EntityBulk.kt` + `EntityBulkPlan.kt`, no database): the
request-level shape and field rules, `SET`/`CLEAR`/`ADD`/`REMOVE` semantics (set-like order-preserving ADD, a REMOVE that empties a list, a
bare-string `team` as a one-item list), then one case per classification step in its documented order (inactive -> `STALE`, other blueprint ->
`INVALID`, client stamp -> `STALE`, no recorded difference -> `UNCHANGED` even over an already-invalid entity, PUT shape, whole-document findings,
the running byte budget, `UPDATED`) plus the 2,000-character `valuesOmitted` cap and request-order results. `EntityBulkChangeTest` drives it:
401 before any body 400 on both endpoints, a plain USER allowed, every request-level 400 on both endpoints (and a negative body id), dry-run
parity row by row with nothing stored/recorded by the check, the audit line (`bulk`/`bulkId`/`field`, never the value) and the `origin=bulk`
history event, a stale client stamp and an edit landing under the write lock (a row trigger moves the next row's `updated_at`) each leaving the
foreign edit intact with no audit line and no event, list/relation/team fields end to end, and the read ledger's `400`/`429` through
`TestEntities.tunedService(readLedger = ...)` with every reservation released. The undeclared-key clear (2.46.0) adds:
the resolution rules, `requireStoredSomewhere`, `newFindings` and the stale-fields planner in `EntityBulkPlanTest`;
`EntityBulkChangeTest` plants stale documents straight in the table (`plantDocument`) for the row-by-row dry-run parity,
the null-valued and computed-shadowed key, the stored-by-none `400`, the strict gate under the lock
(`EntityService.update` with `EntityWriteIntent.BulkClear`: a pre-existing finding is left, a new one refused)
and the discovery endpoint with its ledger `400`/`429`; `EntityEventsTest` pins the always-a-change rule for a
disappearing undeclared key.

#### Ontology import (v1.28.0)

`BlueprintImportPlanTest` and `EntityImportPlanTest` are the pure
planners (`blueprints/BlueprintImport.kt`/`entities/EntityImport.kt`, no database): one case per
rule in `.claude/docs/port-data-model.md` "Import and export" — decode/validate failures, the
reserved-identifier and unknown-blueprint rules, in-batch duplicates (`CONFLICT`), `EXISTS` vs
`UPDATED` (including a system-blueprint extension accepted/rejected), unknown relation/
aggregation targets, the registry/entity caps (including a cap slot freed by an unrelated
rejection), Kahn ordering with ties, cycle deferral into a two-pass write (a 2-cycle
relation/aggregation for blueprints; an optional back-edge across all three entity reference
sources — relations, `team`, `format: team|user` properties — for entities), and a MANDATORY
entity reference cycle rejected outright (`INVALID` "Circular required reference '<field>'
within the batch") rather than deferred. `BlueprintImportTest`/`EntityImportTest` drive the
routes end to end: the ADMIN guard-before-receive on blueprints versus the any-authenticated
entities gate, anonymous `401`, the 200-document cap and a non-object batch element both `400`,
a mixed batch landing a forward aggregation/relation cycle via pass 2 (observed on GET), a
PUT-shaped blueprint change on an entity staying `INVALID`, and — the load-bearing pin — **dry-run
parity**: `/import/check` returns the identical row set the real run would produce (an `id` only
on `EXISTS`/`UPDATED` rows), storing and auditing nothing, while the real run's `CREATED`/
`UPDATED` rows carry `import: true` on their `blueprint.*`/`entity.*` audit events.
**Entity import expectations (2.29.0):** `EntityImportPlanTest` pins one case per cell of the
`expected` semantics table (`replaceExisting` on/off x matching/differing/vanished/`0` x counterpart
present/absent, EXISTS precedence, an unguarded row unchanged) plus the no-cascade property (a stale
updated row's referrers still resolve, a vanished one's go `INVALID`) and the unique-violation-to-`STALE`
mapping; `EntityImportTest` drives the routes with `withAuditCapture` — a matching token `UPDATED`, a PUT
in between `STALE` with the edit kept, no `entity.updated` audit and the row untouched, `E=0` against an
appeared counterpart and a deleted counterpart with `E>0` `STALE` (never resurrected), real-run/dry-run
parity row by row, a malformed `expected` `400` on both endpoints, and the pass-two pin (a trigger that
moves the pass-one row's `updated_at` between the passes -> pass-2 `ERROR` carrying the committed id,
`withEditBetweenPasses`); `SampleImportConversionTest` re-posts the pre-edit sample conversion with its
tokens (the two edited entities `STALE`, the rest `UPDATED`) and then a fresh conversion that imports
cleanly. The rule: `.claude/docs/persistence.md` "Import expectations (entities and catalog files)".

`SampleBlueprintsTest` and `SampleEntitiesTest` each gain one case proving the baseline ontology
sample sets are valid import BATCHES, not just the sequential POST/PUT scripts the earlier cases
pin: the fifteen blueprint files POSTed as ONE `/blueprints/import` batch with
`replaceExisting = true` answer `_team`/`_user` → `UPDATED` and the other thirteen → `CREATED`, with
every re-GET definition matching the two-pass `SampleData.loadBlueprints` shape; the 76 entity
files POSTed as ONE `/entities/import` batch answer all rows `CREATED` with empty `findings` on
re-GET, and an identical second run answers every row `EXISTS`.

#### Entity source sync (2.9.0)

`EntitySyncTest.kt` is the `SyncTest.kt` (catalog files) case
list retargeted one level up, no waiver: create with `sourceUrl` (response/list/`GET …/sync`
`lastSyncedAt 0`), invalid URLs `400` on POST/PUT, sync overwrites and stamps
`updatedAt == lastSyncedAt` from a baseline equal to the submitted request-shaped document
without `sourceUrl`, `entity.synced` audited, `400` without a reference, `400` on
`document.sourceUrl`, a findings-failing sync answering `400 EntityInvalidProblem` with the
row byte-identical afterward (no waiver — the load-bearing difference from the catalog's own
sync), a blueprint mismatch `400`, a rename via sync cascading with `renamedFrom`, a rename
onto a taken identifier `409`, an ordinary PUT changing/clearing/omitting the reference
resetting the stamp while an unchanged one keeps it, sorting `lastSyncedAt`/`-lastSyncedAt`,
and the import batch `sourceUrl` (D3 keep-vs-move, per-document `sourceUrl` `INVALID`, pass-2
restoration carrying the final baseline, `/import/check` parity). `UrlFetchTest` gains the
`POST /api/v1/entities/fetch` route through the same `UrlFetcherKey` seam (a fixture-server
200 audited `entity.fetched`, a loopback URL `400` audited `entity.fetch_blocked`) — proof
that `infra/fetch/UrlFetch.kt`'s relocation left the files route's own cases unchanged.
Frontend: `SyncEntityModal.test.tsx` (the `SyncCatalogFileModal.test.tsx` case list retargeted
plus envelope picking by identifier, computed-property stripping before compare, and a
pre-flight `INVALID` disabling the confirm button before any POST), `Entities.test.tsx` (the
Last-sync column states and the kebab's Sync item), `EditEntity.test.tsx` (the Source field
and the header Sync action), `ImportOntology.test.tsx` (the fetch-from-URL wiring),
`entitySync.test.ts`, `sourceUrl.test.ts`. E2E stays at the loopback-refusal posture only —
`entity-sync.spec.ts`, the `source-sync.spec.ts` twin: the fetch→diff→overwrite happy path is
deliberately server-/unit-tested, never run against external network.

#### Smart source sync (2.65.0)

`EntitySourceSyncTest` runs the real routes against real stored entities: the `401`/`404`/`400` order (unknown,
uppercase and short keys beat an invalid body; every request-level `400` of both bodies; a plain USER may call),
fourteen of the check's fifteen statuses on one stored set (`STALE` needs a row that vanishes mid-read and is pinned in
the pure plan test) (including the blueprint fill-in and the answer carrying no document), every apply action with its
stored effect (the take's baseline and `import`-origin event, the keep's baseline-only write with a `sync-kept-local`
SYNCED event and an unmoved `lastSyncedAt`, the unlink's cleared reference, the delete) and every result status, a
storage failure injected through a `BEFORE INSERT` trigger on `entity_events` leaving the neighbours stored, the
keep-local round trip (asked once, then `LOCAL_CHANGED`, asked again on a later remote change), ownership by location (a
`STALE` unlink/delete/keep of an entity linked elsewhere or nowhere, a take that re-links, the write-time guards called
directly), the moved-stamp/appeared-identity/vanished-entity cases, delete order (a referrer in the same set goes first;
mutual and outside referrers stay `REFERENCED` with the referrers named), create order, the review record's pruning, the
audit fields (`sourceSync`, `syncId`; never the address or a document) and the read ledger (`400` too large, `429`
contention with nothing stored, a waiting read that answers once the room frees, the write-set hold smaller than the
read peak, released after).

#### Entity review (2.72.0)

The review thresholds are one global row, so `EntityReviewPolicyTest` (server) and `entity-review.spec.ts`
(e2e) are the only tests that write it, and both put it back in a `finally`. Every other test uses dates that hold under any valid
thresholds: twenty years ago is overdue, just now is current.

#### Source locations (2.63.0)

`SourceReferenceTest` is a pure table (no Docker): GitHub blob/raw/`raw.githubusercontent.com`, `refs/heads|tags` refs,
pinned 40/64-hex commits, GitLab nested groups, every not-a-file page, the "Other" hosts (`http://`, port 8443,
userinfo, look-alike hosts such as `github.com.evil.test`, non-URIs), host case, query/fragment ignored,
percent-decoding, the refused segments (`..`, `.`, `//`, `%2F`, `%5C`, `%00`, bad UTF-8) and the key (the SHA-256 of
"abc" pinned). `EntitySourceListTest` runs the real routes: grouping and the counts of a shared address (two synced at
different moments, one never: newest, oldest, never-synced), a non-ASCII address whose Kotlin key finds its rows through
the SQL key on BOTH `GET …/entity-sources/{key}` and `GET /entities?sourceKey=`, the GitHub file and repository-page
references, the soft-deleted exclusion (a location of only deleted entities is a `404`), `q`, every sort in both
directions, paging that tiles the set against one total, `401` on both routes, `404` for an unknown or malformed
(uppercase, short, long, non-hex) key, the filter's `400` (shape, repetition) with blank = absent, and
`TestEntities.tunedService(narrowReads = false)` against the narrowed service answering the `sourceKey` filter
identically with zero abandons. Every address carries a per-test `esrc-` marker so the shared suite state is never
asserted absolutely.

#### Source host tokens (2.66.0)

The same fixture serves the token tests: `Seen` also records `Authorization`, `PRIVATE-TOKEN` (always absent: both
providers get `Authorization: Bearer`) and `Accept`, and `fixture.tokenFetcher(provider, token)` wraps the production
`tokenBinding(provider, token, port)` (only the origin port is the fixture's), so the interceptor under test is the real
one. `TestEnvironment.configureApp` blanks `sourceHosts.github.token` and `sourceHosts.gitlab.tokens`, so a variable
exported in the developer's shell can never reach a real provider from the suite. A GitHub contents reply in these tests
carries `Content-Type: application/vnd.github.raw+json`, as the real one does for a file. `SourceTokensTest` is
Docker-free; `SourceHostsConfigTest` is too except its one real-boot refusal (fake tokens such as
`fake-github-token-for-tests`, a movable clock and a captured `warn` sink for the once-per-window line);
`SourceTokenFetchRoutesTest` boots the app, publishes a fixture-backed `SourceTokens` through `SourceTokensKey` after
module load (the `UrlFetcherKey` idiom) and drives the three fetch routes. No test may use a realistic token or a real
provider.

#### Source remote state and review (2.64.0)

No test calls a real provider: `SourceProviderFixture` is one local `HttpsServer` on 127.0.0.1 whose certificate names
`api.github.com`, `gitlab.com` and `raw.githubusercontent.com`; the resolver seam rewrites ONLY the port (the address
rule is never widened) and `customizeClient` trusts the fixture's certificate. It records each request (host, path, raw
query), the peak number in flight and the answer a test scripts. `GitHostClientTest` (no Docker) pins both providers'
verified shapes — GitHub 200 with one item / `[]` for an unknown path / 404 for an unknown ref, GitLab 200 `[]` for both
unknowns and a zone offset in `committed_date` — the ref/path split order and its four-candidate bound, the rate-limit
header parsing (`Retry-After`, `X-RateLimit-*`, `RateLimit-*`, negatives ignored) and the provider block it sets,
`FORBIDDEN` against `RATE_LIMITED`, malformed answers as `UNAVAILABLE`, the two-call limit (peak in flight 2 over ten
concurrent lookups), a stuck provider bounded by the per-call budget while a plain fetch still completes, and
cancellation propagating unchanged. `SourceRemoteStatesTest` (no Docker, a controllable clock) pins the TTL per status,
retention of the last good commit, the per-location refresh spacing (a refresh within 30 seconds is answered from the
cache, not refused), the no-call addresses and `lookupForFetch`'s bound. `EntitySourceChangeTest` is the pure verdict
table (revision before date, the oldest-stamp anchor, `UNKNOWN` for a never-synced entity, `CHANGED` never softened).
`EntitySourceRemoteTest` runs the real routes: `401`/`404`/`400` order, the audit event only on an actual provider call
and never carrying the address, a review refused for a location with no active entity (`404`) before its body is judged
(`400`), the record shown on the location and the list, **a per-entity sync never writing a review and never marking the
location reconciled**, a page-sized burst held to two provider calls in flight, the `source` member of
`POST /entities/fetch` (present with the commit the content was downloaded at, never the branch address; absent when the
provider refuses the commit address, on a provider failure, a pinned commit or a stuck provider, and never delaying the
content), and the SPA-facing wire shapes against `OpenApiSpecTest`. `UrlFetchTest` is unchanged and passing — the new
`exchange` seam is the old ladder with the non-200 refusal returned instead of thrown.

#### Blueprint source sync (2.10.0)

`BlueprintSyncTest.kt` is the `EntitySyncTest.kt` case list
retargeted one level up, ADMIN via `seededClient`, no waiver: create with `sourceUrl` (`GET
…/sync` `lastSyncedAt 0`), invalid URLs `400` on POST/PUT, sync overwrites and stamps
`updatedAt == lastSyncedAt` from a baseline equal to the sanitized, merged submitted request
without `sourceUrl`, `blueprint.synced` audited, `400` without a reference, `400` on
`document.sourceUrl`, a validation-failing sync answering `400` with the row byte-identical
afterward (no waiver), the **`hierarchyRelations` trio** (a body omitting the map keeps the
stored one on GET and in the baseline; a present map replaces it; an omitting body whose remote
dropped the named relation is `400` naming `hierarchyRelations.<k>`), the **tiers regressions** (2.18.0, V44:
`BlueprintTest`'s "tiers change no logic" pin — an entity whose blueprint has an empty tier-1 property saves and reads
with NO findings; `BlueprintSyncTest`'s tiers trio plus an explicit `tiers: {}` — kept and pruned when absent or empty,
replaced when present, recorded in the baseline; `BlueprintImportTest`/`BlueprintImportPlanTest` — a deferred relation's
tier is dropped from pass 1 and restored by pass 2, `replaceExisting` without tiers clears them), `_team` extended via
sync
(`system=true` audited) and `_team` renamed via sync `400`, a rename via sync cascading with
`renamedFrom`, a rename onto a taken identifier `409`, USER `403` on `POST …/sync` and fetch (200
on `GET …/sync`), `404` on unknown ids (even with a structurally invalid document), and the
import batch `sourceUrl` (D3 keep-vs-move, per-document `sourceUrl` `INVALID`, pass-2 restoration
carrying the FINAL document, `/import/check` parity). `UrlFetchTest` gains the
`POST /api/v1/blueprints/fetch` route through the same `UrlFetcherKey` seam (a fixture-server 200
audited `blueprint.fetched`, a loopback URL `400` audited `blueprint.fetch_blocked`, USER `403`
before any fetch). `SampleBlueprintsTest` and `IntegrationOntologyParityTest` are re-pinned in the
SAME commit as the checker change (`.claude/docs/port-data-model.md` "Computed-property health").
Frontend: `SyncBlueprintModal.test.tsx` (the `SyncEntityModal.test.tsx` case list minus
computed/blueprint-mismatch, plus the hierarchy-kept sync and both `["blueprints"]`/`["entities"]`
invalidations), `Blueprints.test.tsx` (the kebab-driven Last-sync states and the Sync item's
disabled/enabled wiring), `EditBlueprint.test.tsx` (the Source field and the header Sync action).
E2E: `blueprint-sync.spec.ts` runs the loopback refusal AND, since the SSRF guard admits no fixture
server the suite could host, a success click-through (fetch→diff→overwrite→Last sync stamped→in
sync) against a REAL public file — `e2e/fixtures/blueprint-sync-source.json` at an immutable
raw.githubusercontent.com commit (`FIXTURE_COMMIT` in the spec). The guard is NOT widened for it
(no test allowlist, no loopback/private flag, no proxy bypass). It is the suite's one external
network dependency: an up-front probe has the APP fetch the pinned URL and compare it with the
checkout's fixture; no outbound https skips locally and fails in CI (the Mailpit policy), a 404 or
a different body always fails. After editing the fixture, commit/push it first, then bump the pin.
The import page's own fetch refusal is NOT duplicated (already covered by `entity-sync.spec.ts`).

#### Port sync source guard and confirm readiness

Applies when changing either Port sync
endpoint or modal. Requirement: backend regressions cover matching, changed, and cleared
`expectedSourceUrl` under the write transaction, with rejected requests leaving the document,
sync state, and audit unchanged; omitted guards retain `/api/v1` compatibility. Frontend
regressions hold detail, sync state, remote fetch, and pre-flight independently, and prove no
POST is possible until the comparison and matching pre-flight succeed. Test a stale opening
row, a changed source URL, an invalid/failed/empty pre-flight, and candidate changes while a
prior check is pending. Reference: `.claude/docs/persistence.md` "Source-bound sync" and
`.claude/docs/web/entity-sources.md` and `.claude/docs/web/blueprints.md`. Enforcement: `EntitySyncTest`, `BlueprintSyncTest`,
`SyncEntityModal.test.tsx`, `SyncBlueprintModal.test.tsx`. Exception: external network success
is covered at the route/unit boundary, not browser E2E — except the blueprint modal's
pinned-public-file journey above (`blueprint-sync.spec.ts`).

The entity modal must refresh the blueprint registry on open and wait for that request before
stripping computed properties or building the comparison. Pin a cached blueprint where a
computed property became a stored optional property, plus a fresh registry missing the entity's
blueprint; a cached success or background refetch must never authorize the old candidate.

#### Dependency locking

The Gradle build resolves against the committed lockfiles (`core/` + `server/gradle.lockfile`, the root
`gradle.lockfile`, `settings-` and `buildscript-gradle.lockfile`; enabled in the root `build.gradle.kts`, DEFAULT lock
mode): a transitive version outside the lock state fails resolution. After a dependency change regenerate the lockfiles
AND `gradle/verification-metadata.xml` together (the empty-`GRADLE_USER_HOME` command in
`.claude/docs/dependency-reproducibility.md`) and commit them; the Dockerfile copies the lockfiles and the `gradle/`
directory (verification metadata included) into the build stage, so a forgotten file also fails the image build.

#### Schemathesis (optional manual fuzz pass, not in CI)

Property-based fuzzing of the running stack from the spec: `docker compose up --build` (compose ships dev mode, so
`/openapi` is exposed), grab a token —
`TOKEN=$(curl -s -X POST localhost:8081/api/v1/login -H 'Content-Type: application/json' -d '{"email":"admin@toadie.local","password":"changeme"}' | jq -r .token)`
— then
`uvx schemathesis run -c all -H "Authorization: Bearer $TOKEN" --exclude-path /api/v1/logout http://localhost:8081/openapi/documentation.yaml --url http://localhost:8081`.
The `/logout` exclusion is load-bearing: fuzzing it **revokes the bearer token** (everything after 401s). Login fuzzing
also trips the per-account lockout for `admin@toadie.local` (the spec's example email) — in-memory, so
`docker compose restart app` clears it. Expect residual noise from stateful invariants the spec cannot express
(rate-limit 429s, TRACE probes); a **`Server error` count above zero is the real signal**. It complements, not replaces,
the suite-piggybacked conformance layer above; fuzz junk lives only in the compose volume (`docker compose down -v`
resets). Needs `uv` (or `pipx`); no Python dependency lives in the repo.

#### E2E scenarios (design artifacts)

The Playwright suite in `e2e/` is governed by `e2e/README.md` (run recipes, the parallel state-ownership rulebook, the
coverage map). Every spec has a **natural-language scenario file** in `e2e/scenarios/` — versioned, deliberately
non-executable design artifacts (actors, owned state, numbered user-level steps, expected outcomes; `## Scenario:`
headings equal the `test()` titles verbatim). `e2e/scenarios/README.md` holds the format and the **compiler contract** —
the house rules any human/agent/tool must satisfy when turning a scenario into spec code.

- **Applies when**: a new or behaviorally changed Playwright `test()` lands.
- **Requirement**: it ships, in the same commit, with its scenario file in `e2e/scenarios/` (headings matching its
  `test()` titles verbatim) and its one-line entry in `e2e/README.md`'s coverage map.
- **Reference**: `e2e/scenarios/README.md` (format + compiler contract).
- **Enforcement**: `cd e2e && npm run check:scenarios` (spec ↔ scenario-file existence and title/heading parity, both
  directions; spec ↔ coverage-map bullet, both directions, orphans included); `npm run typecheck` separately covers what
  Playwright's transpile-only TS handling never checks.
- **Exception**: `accessibility.spec.ts`'s parameterized titles are exempt from the title/heading parity check (the
  template-title skip in `scenarios/README.md`).

#### Entity query language (phase 7, v2.0.0)

The engine's suites are pure (no Docker):
`QueryLexerTest`, `QueryParserTest` (one case per production, EVERY `UNSUPPORTED` message, every
cap), `QueryValidatorTest` (each diagnostic code with position + suggestion, including the
title-based suggestion and the "targets `Y`, not `Z`" relation check), `SuggestionsTest`,
`QueryValuesTest` (the Kleene table, mixed types, `IN` both ways, `1 = 1.0`), `QueryEvaluatorTest`
over a hand-built `InMemoryQueryGraph` (direction, undirected, bare arrow incl. `$team`, `*`
bounds incl. `*0..` and the shortest-level case, hierarchy virtual edges across two blueprints
with DIFFERENT relation keys, ownership incl. an Inherited effective team, inline props, every
WHERE operator, multi-MATCH joins, OPTIONAL null-keeping incl. a chain through a null slot,
dedupe, LIMIT after dedupe, the binding cap, the deadline via an injected clock, caller
cancellation propagating unswallowed), `QueryEvaluatorScaleTest` (synthetic 10k rows / 10
blueprints — correct counts under a GENEROUS `withTimeout`, never a tight timing) and
`QueryTckCasesTest` (30 hand-transcribed openCypher TCK scenarios as a table over one fixture —
no `.feature` reader, the TCK uses `CREATE` + tabular results; four are existential) and
`QueryExistsScaleTest` (2.36.0: `EXISTS { … }` over 9 795 rows shaped like the sample — the four
sample-query shapes finish under 200 000 checkpoints on a TICKING clock charging 1 µs per read
(the deterministic "inside 2 s" proof, exact result counts), the real-clock run only LOGS elapsed
ms, an adversarial `*1..10` block is `DEADLINE_EXCEEDED` deterministically, an uncorrelated block
is refused before any evaluation, and every row refuses to decode its `properties` so a
per-candidate document decode fails loudly; `QueryParserTest`/`QueryValidatorTest`/`QueryValuesTest`/
`QueryEvaluatorTest` carry the `EXISTS` grammar, scoping, short-circuit, null-anchor and
budget-from-inside-a-block cases, `EntityQueryRouteTest` a `NOT EXISTS` graph read and an
uncorrelated `/query/check` with a 1-based position). Route level
(`EntityQueryRouteTest`): a
query narrowing the graph under the unchanged both-ends rule, a traversal THROUGH an entity the
`blueprint` filter hides (never drawn), `-[:$team]->` from an Inherited-team entity, a hierarchy
id as a virtual edge type across two blueprints, a mistyped label → `400 UNKNOWN_LABEL` with a
1-based position and the `suggestion`, `WITH` → `UNSUPPORTED`, a 2001-character query → a plain
`400` without `diagnostics`, `/query/check` answering the SAME diagnostics as the GET / `[]` for a
valid query / `401` anonymous / no audit event, a deterministic `BINDING_LIMIT` over a
chained many-relation fixture (never a timing assertion), and — via `TestEntities.queryService`,
a private `EntityService` with the `queryClock`/`queryPermits` seams injected — `DEADLINE_EXCEEDED`
on the first checkpoint past an injected clock, caller cancellation propagating as a
`CancellationException` (never the 400 mapping), and a one-permit instance answering
`TooManyRequestsException` while an evaluation is parked on its clock, then recovering.
`QueryValuesTest` pins the string-operator caps (UNKNOWN past 16 384/256 characters, TRUE at
them). `EntityQueryDeadlineConfigTest` pins
the boot range; `ProductionHttpTest` pins that a ~6 KB request line is parsed
(`maxInitialLineLength`). Frontend: the pure-module tests (`queryLanguage`, `queryCompletion` one
case per context, `queryDiagnostics` offset math incl. clamping and positionless diagnostics),
the `QueryEditor` smoke, and the page tests through a mocked editor — opening the toolbar's
collapsible Query section first (`getByRole("button", { name: /^Query/ })`, and since 2.4.2 the
Visibility section first for any pill-touching case) — for typing → the
debounced check, Run → `query=` on the graph request, a `400` with `diagnostics` rendered
without the generic load-failed alert, Clear, blueprint-pill toggling (2.4.1: fetch/no-fetch and
the empty state when every pill is off), and the draft shared across both canvases. E2E:
`entity-query.spec.ts`, whose `helpers.ts` `openQuery(page)` (the `openFilters`/`openPills` twin,
anchored `/^Query( |$)/` so it never matches "Saved query actions") opens the section before
touching the "Entity query" textbox or the "Saved query" combobox; `openPills(page)` (2.4.2, over
`/^Visibility/`) does the same for the Blueprints/Relations pills on both Port canvases AND the
Kind/relation pills on the Backstage Graph and Hierarchy pages, all four now folded behind one
Visibility toggle; a canvas context action needs no such call, since running it opens the Query
section itself. **Saved queries (v2.1.0):** `SavedEntityQueryTest` is `LensTest`'s case
list retargeted (401; CRUD + the visibility flip; the per-owner 409 freed by delete; private
invisible to others / public read-only; a multi-line text kept verbatim, a control character
`400`; a syntax-invalid text → the `EntityQueryProblem` 400 with positioned diagnostics on POST
and PUT; the PUT verdict before validation; the three audit events), `MigrationChecksumTest` pins
V35; frontend `EntityQueryPicker.test.tsx` is the `LensPicker.test.tsx` clone plus one bar
integration case; e2e `entity-queries.spec.ts`. **Canvas actions (v2.2.0):** `queryTemplates.test.ts` pins each
builder's text incl. backtick/escape cases; the `EntityGraph`/`EntityHierarchy` page tests drive the node context menu
(through the stub's `onNodeContextMenu`) and the row menu's Query group and assert the graph refetch's `query=` equals
the builder's text; e2e `entity-query.spec.ts` gains the "canvas context actions generate and run a query on both
canvases" journey.

#### Check queries (2.46.0)

`EntityQueryCheckFlagTest` pins the ADMIN flag endpoint (403 before 400/404 even for an unknown id, 404 for an unknown,
deleted or foreign-PRIVATE row, 409 for a PRIVATE one, a mark without `expectedUpdatedAt` a 400 and one of a row edited
since it was read a typed 409, an idempotent repeat with no audit, an ADMIN marking a foreign PUBLIC row, the cap by
filling only the free slots, two concurrent marks at one slot below the cap behind a `LOCK TABLE ... IN SHARE MODE`
barrier observed in `pg_locks`, and the mark racing the creator's PUT and DELETE on ONE row behind the same barrier —
mark queued first, creator second, both must answer 204; without the creator's `ROW EXCLUSIVE` lock first that
interleaving is a `40P01` deadlock); `SavedEntityQueryTest` the clear/keep rules of the creator's replace (a non-admin's
rename clears too) and delete and their `checkCleared`/`check` audit fields; `EntityErrorsQueryChecksTest` the Errors
report side — rows for a non-admin caller narrowed by the filters, a stale or `$rules`-reading check, each refusal row
forced through `TestEntities.tunedService` (the `queryClock` jump for the deadline and the phase budget,
`queryPermits = 1` held for no permit, a capacity-1 and a nearly-full `ReadLedger` for too large and contention, the
`maxEntities` parameter for too broad, a clock that throws inside the first check for the unexpected-failure row), the
`team` filter narrowing `CHECK_MATCHED`, eight concurrent `errors` calls on one service asserting
`errorChecksCache.evaluations == 1` (and a write, an edited check and a held permit each forcing another), the 11th
flagged row never loaded (`TestSavedEntityQueries.forceCheck`) and no check meaning no permit;
`TestSavedEntityQueries.remove` also clears the flag. The two checks of the e2e suite are one mark each
(`entity-queries.spec.ts`, `entity-errors.spec.ts`), so the workspace-wide cap of ten is never approached.

#### Shared repository addresses (2.68.0)

`EntityErrorsSharedRepositoryTest` pins `REPOSITORY_SHARED` (`.claude/docs/conformance.md` "The repository index"): an
`ssh` and an `https` spelling of one address both reported and naming each other (and the entity itself and a third save
staying clean), three holders naming the other two sorted and five naming three then `and 1 more` (created out of order;
a holder inside the first four and one outside), a deleted holder stopping at once and the last holder no longer shared,
the finding following the index (an edit shows only after `refreshRepositoryIndex`), conformance off reading and
reporting nothing (service and route), the route under the configured property name while enabled, a `blueprint`/`q`
filter hiding rows while the filtered-out holder is still named, the encoded body carrying it and equal across
`ENTITY_SHARED_WORKSPACE` true and false (every report case goes through `bothPaths`, which asserts the two services
answer identically), the bounded read (a count of six, four names, one group object shared by every holder), the
reservation charge (`ErrorInputs.charge`, refused on a tiny ledger, nothing booked while off; BOTH call sites pinned by
the peak of a private ledger exceeding the conformance-off peak, on the plain and the shared-workspace service, with a
ledger of the conformance-off peak refusing the read and one of the conformance-on peak answering it), the booked
estimate covering every finding and structured member built, holders outside the named four sharing one message and one
member instance, the member's ids, order and `more` for two, three and five holders, absent while conformance is off and
in the ontology-only shape (the GraphQL schema carries neither name), the response estimate counting it row by row, a
`team`-filtered read answering the same, the order within a row (own
findings, `SOURCE_MISSING`, `REPOSITORY_SHARED`, `CHECK_MATCHED`) and the pure message builder. No `*SqlPlanTest` and no
query-count test was added: the statement is one scan of a table capped at the entity cap joined by primary key, and no
neighbouring Errors read has either.

#### Entity errors report (2.5.0)

`EntityErrorsCheckTest` is the pure checker suite (no
database): one case per rule in `.claude/docs/port-data-model.md` "Computed-property health",
including the `OWNERSHIP_UNRESOLVED`/`OWNERSHIP_PATH_STALE` suppression matrix and both
`pathFilter` directions for `AGGREGATION_PATH_STALE`. `EntityErrorsTest` drives the route: `401`
anonymous, a USER role served (no admin gate); a stale entity surfacing via a blueprint PUT
adding a required property; unresolved ownership; `MIRROR_PATH_STALE`/`OWNERSHIP_PATH_STALE`
raised by editing the TARGET blueprint (the referencing blueprint stays untouched); a
compile-failed calculation; a quarantined calculation via `TestEntities.tunedService`'s `jq`
seam with a latch-held executor (the `JqCalculationTest` fixture, never a real stranded
worker); saved-query visibility (own PRIVATE, foreign PRIVATE excluded, foreign PUBLIC
included); the `blueprint`/`q`/`team` filters; no audit event; the read-budget `400`/`429`
pair via a capacity-1 `ReadLedger` (the `EntityQueryRouteTest` idiom); and (2.9.1) a
source-less entity reporting `SOURCE_MISSING` as its last finding, cleared once a `sourceUrl`
is set (`EntityErrorsCheckTest` additionally pins the ordering against a stale finding).
`JqCalculationTest`
gains the two `calculationVerdict` cases (`CompileFailed` cached and never submitted to a
fail-if-touched executor; `Quarantined` after a latch-held deadline miss). `SampleBlueprintsTest`
pins that the baseline ontology (`.claude/docs/ontology.md`) yields ZERO blueprint rows on the
report — since 2.10.2 every sample blueprint carries its public raw-GitHub `sourceUrl`
(`SampleData.loadBlueprints`' default), so a row's findings are always empty and the row itself
is omitted (`EntityErrorsReport`'s own zero-findings-are-omitted rule); any row at all is a
checker false positive. The same test also proves the source-less path still reports: clearing
one sample blueprint's `sourceUrl` via an ordinary PUT (`BlueprintResponse.asRequest()` carries
none) surfaces `SOURCE_MISSING` as that row's ONLY finding.

#### World switch (v2.3.0)

The four unit suites: `navigation.test.ts` pins the world model (worlds, `sectionsFor` filtering per world, `worldOf`
longest-prefix resolution), `hooks/useWorld.test.tsx` pins the storage key, `readStoredWorld` fallback, the route-driven
sidebar flip, and `switchTo` navigation, `components/WorldSwitch.test.tsx` pins the segment control + navigation,
`App.test.tsx` cases pin the route-to-world mapping and the redirects at `/`. E2E: `helpers.ts`
`switchWorld(page, "Backstage" | "Port")` switches the sidebar; a fresh Playwright context after sign-in lands on Port,
so a spec opening a Backstage leaf calls `switchWorld` first. `world-switch.spec.ts` journey "the world switch follows
the route, remembers the last world, and scopes the command palette" pins that deep-linking to a Backstage leaf flips
the sidebar, the switch's click navigates to the other world's home, and the palette's pages/actions change.
`accessibility.spec.ts`'s `AUTHED_PAGES` lists `/hierarchy` (never `/`) plus the Port pages, and both suite's headings
after sign-in are asserted with `exact: true` (the "Entity hierarchy" vs "Hierarchy" substring trap).

#### Quality-review regressions (2.3.2)

Throttle capacity/eviction cases in `LoginThrottleTest`/`PasswordResetThrottleTest` and the 255-character email 400s;
the entity rename + stale self-relation case in `EntityTest` and the catalog rename + stale `subcomponentOf` case in
`CatalogFileTest`; the relation-key/hierarchy-id collision cases in `QueryEvaluatorTest`; the reused-variable property
case in `QueryValidatorTest`; the pure pass-2 storage-failure classifier cases for both importers; the control-character
ordering cases in `LensTest`/`SavedEntityQueryTest`; the `roles: ["USER"]` 400 in `UserRoutesTest`; the held-lock
label/annotation-key create cases; and on the web side the auth-boundary cache clear, the ownership-aware logout in
`api.test.ts`, the world-switch write-sequence case in `useWorld.test.tsx` (spy on localStorage writes, never a sleep),
and the ontology-import redefinition case. None adds a production timing hook; the world-switch e2e journey stays as the
integration pin.

#### Conformance reconciler (2.39.0)

`ConformanceReconcilerTest` constructs a `ConformanceReconciler` directly with an injected clock and calls
`runCycle(setOf(key))` — or `turn()` for the loop's schedule (full-cycle deadline, retry backoff; `retryBaseMillis` is
the seam) — never the loop itself, never a sleep — restricted to its own unique `ADR-<digits>` keys (a shared-container
cycle over every rule would also touch other tests' rules); membership moves by editing entities or pushing the rule at
a higher revision with another query, and each test mints a unique `bp-cr-*` blueprint and purges its rules
(`TestConformance.purge`, records first) in `finally`. The failure paths use the entity service's own seams
(`TestEntities.tunedService`: a ticking `queryClock` for `SCOPE_EVALUATION_FAILED`, a one-byte `ReadLedger` for the
workspace-too-large case, `queryPermits = 1` held by the test for the skipped cycle); the
revision-bump-between-evaluation-and-write race is pinned by pushing from inside the injected query clock.
`ConformanceRecordsRoutesTest` drives the SAME application's reconciler by hand: it parks the loop in its first-cycle
delay with `ConformanceOverridesKey` (put from `application {}`, the `TelemetryOverridesKey` idiom) and calls `runCycle`
on the instance published as `ConformanceReconcilerKey`; only its push-wakes-the-loop test and
`ConformanceLifecycleTest` poll, because they are about the loop. A poll never goes through the per-key HTTP allowance
(120 per minute): read the service instead. **One clock (2.40.0):** the reconciler's `entered_at` AND the reads' `today`
come from `ConformanceOverrides.clock` (`Application.conformanceClock()` resolves it on every call), so
`ConformanceManualStatusTest` moves one `AtomicLong` and every date follows; results are written straight into
`conformance_results` by `TestConformance.result(...)` (the helper controls `checked_at`, the source and the reporter
name), and `TestConformance.purge` deletes a rule's results before its records. The registry-full `400` is asserted over
HTTP for the row cap (`conformance.maxRules` = rows held + 1) and at service level only for the byte cap.

#### Parallel test forks

- **Applies when:** changing `maxParallelForks` or `testForks` in `server/build.gradle.kts`, `PostgresTestSupport`, or a
  test that holds process-wide or on-disk state.
- **Requirement:** `:server:test` runs `maxParallelForks = 3` (measured on GitHub's four-core runners on 2026-12-19,
  same machine type: 3 forks finished in 11.5 min, 2 in 13.2 to 13.6, 4 in 12.7 to 12.8; `-PtestForks=N`;
  `-PtestForks=1` restores one JVM and is the first thing to try when a test fails only in CI). Every fork is its own
  JVM and so owns its own `PostgresTestSupport` container, so classes never share database state across forks; classes
  of one fork still run one after the other against it. A test therefore may not assume it sees ANOTHER class's rows, or
  the whole suite's: no assertion about a table's absolute contents, no fixed path under `build/` (use
  `Files.createTemp*`), no fixed port (`ServerSocket(0)`/`InetSocketAddress(.., 0)`; a port reserved and released before
  reuse, as `FlywayConnectRetriesTest` does, can in theory be taken by another fork between the two), and a time-bounded
  wait is sized for a loaded machine. The OpenAPI coverage report is merged across JVMs (see "Runtime OpenAPI
  conformance"). `planTest` keeps `forkEvery = 1` (its isolation) and runs `maxParallelForks = 2`: every class has a
  PostgreSQL of its own, so two at a time share nothing.
- **Reference:** `server/build.gradle.kts`, `PostgresTestSupport.kt`, `OpenApiConformance.kt`.
- **Enforcement:** the full `:server:test` in CI runs under the default forks (a cross-fork assumption fails there), and
  `PlanTestSourcePinTest` keeps the plan tests out of it; the rest is manual review.
- **Exception:** none.

#### Test database connections

- **Applies when:** a fixture or a test reaches the shared test database without going through the application.
- **Requirement:** use `sharedDatabaseForTests()`/`inTestTransaction`/the `Test*` helpers, which share ONE pooled
  `R2dbcDatabase`. Never add a plain `R2dbcDatabase.connect(url, user, password)` for ordinary work: unpooled, Exposed
  opens, authenticates and closes one PostgreSQL connection per TRANSACTION, which was more than half of the suite's
  test time until 2026-12-19 (830 s to 366 s locally). The test role is created with `scram_iterations=1`
  (`PostgresTestSupport.INITDB_ARGS`) because a throwaway database needs no slow login.
- **Reference:** `TestEnvironment.kt` (`sharedTestDatabase`), `PostgresTestSupport.kt`.
- **Enforcement:** manual review; a regression shows in the slowest-classes list and the weekly trend ("CI times").
- **Exception:** a test ABOUT connections (`ConnectionPoolTest`, `StatementTimeoutCacheTest`, `BlocklistOutageTest`, the
  recording factories) builds the one it needs.

#### CI times

- **Applies when:** a CI job gets slower, or a `timeout-minutes` is about to be raised.
- **Requirement:** look at the numbers first. The weekly `ci-times` workflow (Monday, or by hand) compares each job's
  median of the past seven days with the four weeks before and turns red when a job is more than 20% and more than a
  minute slower, or when its slowest tenth of runs uses more than 80% of its `timeout-minutes`; runs that hit the limit
  count, restarted ones included. It needs ten runs on both sides and reads the newest 100 of each week. A run titled
  "could not be read" means GitHub did not answer, not that a job is slow. It is never a gate. Every Backend run also
  lists its number of tests and its slowest classes on its summary page. The same commit varies by about 60% between
  GitHub's machine types (8.4 to 13.6 min for the same tests), so judge medians, never one run. Find the cause (a
  profile: `-XX:StartFlightRecording` through `jvmArgs`) before raising a limit, and never drop or weaken a test for
  time.
- **Reference:** `.github/scripts/ci-times.mjs` (`trend`, `tests`), `.github/workflows/ci-times.yml`, the "List the slowest server tests" step of `ci.yml`.
- **Enforcement:** `web/src/test/ciTimes.test.js` (the rules, the limits read from the workflows, read-only permissions, never a gate).
- **Exception:** none.

#### SQL plan-shape tests

- **Applies when:** adding or changing a test that asserts a PostgreSQL `EXPLAIN` plan (the `Conformance*SqlPlanTest`
  classes: `ConformanceDueSqlPlanTest`, `ConformanceLatestHeadSqlPlanTest`, `ConformanceQueryFactsSqlPlanTest`,
  `ConformanceHistorySqlPlanTest`, `ConformanceReopenSqlPlanTest`, and the entity read's
  `EntityIdentityProbeSqlPlanTest` and `EntityInboundProbeSqlPlanTest`). The pure planners (`EntityBulkPlanTest`, `EntityImportPlanTest`,
  `BlueprintImportPlanTest`) are not SQL plans and keep their names.
- **Requirement:** read the plan through `explainOverSeededData` (`PlanTestSupport.kt`): ONE transaction, rolled back at
  the end, that seeds rows the test created itself (never `SELECT ... FROM entities LIMIT n` over other tests' rows; the
  harness skips foreign-key triggers for the seed alone, `session_replication_role = replica`), runs
  `SET LOCAL default_statistics_target = 10000` (at the default target each `ANALYZE` samples at random and gives a
  different plan input per run; `ANALYZE` in a rolled-back transaction still leaves `pg_class.reltuples` behind, so the
  statistics must not depend on a SEPARATE transaction either), `ANALYZE`s every table the statement reads (the caller
  names them), and only then `EXPLAIN`s the shipped statement with its placeholders bound by `bindPlanLiterals`. A plan
  assertion is never weakened to fit a flaky plan: make the data or the statistics deterministic instead.
- **Reference:** `PlanTestSupport.kt`, the six classes above. Each class starts its PostgreSQL container and migrates it
  once in a `@BeforeClass` (`startPlanTestFixture`, one throwaway app boot), so the roughly ten seconds of per-class
  fixture are not charged to the first testcase; each test still boots its own app against that migrated container
  (Flyway then only validates).
- **Enforcement:** `PlanTestSourcePinTest` (every test source containing an `EXPLAIN` statement is a `*SqlPlanTest.kt`
  or `PlanTestSupport.kt`) and the Gradle `planTest` task (`server/build.gradle.kts`: runs exactly
  `**/*SqlPlanTest.class`, `forkEvery = 1` so each class gets its own JVM and its own PostgreSQL container started with
  `autovacuum=off` through the `toadie.test.postgres.autovacuum` property; `test` excludes them, `check` depends on it,
  Kover instruments both tasks so `:server:koverXmlReport` and `koverVerify` count its coverage;
  `-Dopenapi.coverage.report=off` keeps its JVMs from overwriting the main task's `coverage.md`).
  `./gradlew :server:planTest` runs them alone, and a single plan class is selected with
  `./gradlew :server:planTest --tests "ch.nokillswit.<Class>SqlPlanTest"` (`--tests` on `:server:test` finds nothing
  there: `test` excludes `*SqlPlanTest`). The pin matches the keyword in any case followed by whitespace.
- **Exception:** none.

#### Conformance history tests (2.46.0)

`ConformanceHistoryTest` (attestations across records and deleted twins, and a rename onto a deleted identifier adopting
its history), `ConformanceResultHistoryTest` (the runner result history: verdict order, run ids, the discounted flag,
the shared resolution) and `ConformanceHistorySqlPlanTest` (the shipped count and rows statements, `HISTORY_COUNT_SQL`
and `historyRowsSql`, reach the deleted twins through V61's `idx_entities_deleted_identity`, both EXPLAINed over 30,000
rolled-back deleted rows, the `ConformanceReopenSqlPlanTest` idiom, now `explainOverSeededData`) seed records and
results through `TestConformance` (raw rows where the test needs a closed record or a foreign blueprint's twin) and the
real routes (attest, `/results`, entity delete and re-create under another identifier case, a discounted key through
`IntegrationClientService.setResultsDiscount`); every identity is unique per test. The SPA half:
`ConformanceResultsModal.test.tsx` (every verdict, the runner's text as characters never HTML, the evidence host only,
the discounted badge and a discounted row's evidence as plain text with no link, the closed and deleted labels, paging,
Polish), `ConformanceAttestModal.test.tsx` (the labels, EN and PL) and `EntityRules.test.tsx` (the AUTOMATED-only button
and its focus return).

#### Conformance e2e (2.39.0, extended 2.40.0)

`e2e/tests/conformance.spec.ts` is the one browser journey: the HTTP half is a throwaway `rules`-scope integration
client (minted inline like `integration-clients.spec.ts`, its key never logged or put in an assertion message), two
rules under unique `ADR-<nine digits>` keys over a unique `e2e-conf-*` blueprint, and a BOUNDED `expect.poll` on the
rule `GET`'s `lastReconciledAt` (two-second interval, so two keys never approach the per-key 120-a-minute allowance)
instead of a sleep; the browser half asserts the entity editor's Rules section and the Conformance page, and (2.40.0)
ATTESTS the MANUAL rule as the admin: Attest opens the dialog (`readyFormDialog`), the passing verdict, a note and a
unique https evidence link are entered, the attestation `POST` is registered with `waitForApi` BEFORE the click and its
`201` asserted outside the predicate, then the row reads Compliant with the evidence link (typed `href`,
`target=_blank`, text `Evidence (host)`) and `Review due in \d+ days` (never an exact N: a run may cross UTC midnight),
the AUTOMATED row has no Attest button, and the rule's drill-down shows the Compliant tile at 1 and a Review column. One
attest per run stays far below the per-user `CONFORMANCE_ATTESTATIONS_PER_MINUTE` (30); attestations stay with their
closed records after the cleanup, by design. The stack must run with `CONFORMANCE_ENABLED=true` (and the integration
API): locally the test skips on `GET /api/v1/conformance/status` `{enabled:false}`, under `CI` it FAILS instead (the
`sso.spec.ts` idiom), and `.github/workflows/e2e.yml` sets the flag on "Start isolated stack" (`infrastructure.test.js`
pins it, with the optional k8s keys). Teardown pushes both rules as `WITHDRAWN` + `deleted:true` at the next revision
before revoking the client. Throwaway local check: a separate compose project (`-p`, its own ports) with both flags on —
never the long-lived stack.

#### Conformance S3 time travel (2.40.0, manual check, never in CI)

A MANUAL record goes STALE only when its newest result is older than the rule's cadence, which no e2e can wait for, so
the joint check BACK-DATES the stored rows instead. Run it against the DISPOSABLE database only: the container name is
the guard, `toadie-sandbox-postgres`, NEVER `toadie-postgres` (the long-lived stack). Use the rule's cadence plus one
for `days` (Hammurabi caches a summary for 60 seconds):

```sh
docker exec -i toadie-sandbox-postgres psql -U toadie -d toadie -v ON_ERROR_STOP=1 -v key=ADR-0042 -v days=8 <<'SQL'
BEGIN;
UPDATE conformance_results x
   SET checked_at = x.checked_at - :days * 86400000::bigint, created_at = x.created_at - :days * 86400000::bigint
  FROM conformance_records r JOIN conformance_rules u ON u.id = r.rule_id
 WHERE x.record_id = r.id AND u.key = :'key' AND r.left_at IS NULL;
UPDATE conformance_records r SET entered_at = r.entered_at - :days * 86400000::bigint
  FROM conformance_rules u WHERE u.id = r.rule_id AND u.key = :'key' AND r.left_at IS NULL;
COMMIT;
SQL
```

Sync points between the two applications follow the reconciler's schedule, so recreate ONLY the app container of the
disposable project with `CONFORMANCE_RECONCILE_INTERVAL_SECONDS=60` for the check and put it back afterwards
(`docker compose -p toadie-sandbox ... up -d app`). The Hammurabi disposable stack joins the `toadie-sandbox_default`
network and calls `http://toadie-sandbox-app:8081`. After `toadie-sandbox` is rebuilt on a new phase, check the backfill
on its real earlier rows with `SELECT key, mode, cadence_days FROM conformance_rules`.

#### Conformance runner e2e (2.41.0)

`e2e/tests/conformance-runner.spec.ts` is the second conformance journey: an AUTOMATED rule (unique check id,
`freshnessDays` 7, no `complyBy`) over a throwaway blueprint with string properties `zone` and `repository` and four
entities (one in scope, two in-scope twins sharing a repository, one out of scope), a `rules` key and a `report` key
minted inline (neither key is ever logged or put in a title or assertion message). The entities exist BEFORE the push,
so its reconcile cycle also refreshes the repository index, but that index lands at the END of the cycle, after
`lastReconciledAt` commits inside the rule's transaction: a bounded `expect.poll` on `lastReconciledAt` and then a
bounded `expect.poll` on `/due` (all three in-scope entities listed AND the in-scope entity's `repository` equal to its
normalised address) replace any sleep. The runner is the REAL kit script `tools/conformance-report/report.sh`, launched
with Node `execFile` (`sh <path>`, the path resolved from the spec file with `import.meta.url`) with the key ONLY in the
child's `env` (`TOADIE_CONFORMANCE_KEY`) and `TOADIE_URL` set to the Playwright origin, so the spec needs `sh` and
`curl` on the machine that drives the browser (present on `ubuntu-latest` and macOS). The journey:
`GET .../due?checkId=` lists the three in-scope entities as `UNKNOWN` and the Rules row reads Unknown and "Not checked
yet"; a PASS with `--checked-at` 29 days ago (the API accepts up to 30) makes the chip Stale ("Stale since"); a PASS now
with an evidence link flips it to Compliant ("Fresh until", the report client's name, the message and the evidence
link); the same run id exits 0 with `DUPLICATE`, the twins' repository exits 2 with `AMBIGUOUS_ENTITY`, the out-of-scope
repository exits 0 with `NOT_IN_SCOPE`; **Request re-check** (the `POST` registered before the click) shows "Re-check
requested", `/due` lists the entity as `RECHECK` and a new PASS (its `checkedAt` 30 s ahead, so a small (up to 30 s)
host/stack clock skew cannot place it before the request) removes it. Teardown withdraws the rule, revokes both clients,
then deletes the entities and the blueprint; reported results stay with the closed record by design. Skips without
`CONFORMANCE_ENABLED`, fails under `CI`; `.github/workflows/e2e.yml` already sets the flag. The kit's own contract
(exit-code matrix, key handling, the refusal matrix, the action's hostile-input run) is Docker-free and lives in the
"conformance runner kit" suite of `web/src/test/infrastructure.test.js` (`sh`, plus `dash` when installed, against a
loopback fake Toadie and a `curl` stub).

#### Conformance S4 time travel (2.41.0, manual check, never in CI)

An AUTOMATED record goes STALE when its newest decisive result is older than the rule's `freshnessDays`, which no e2e
can wait for (the runner spec reports a 29-day-old `checkedAt` instead, which is a real result, not a back-dated row).
To watch a record cross the line without a second result, BACK-DATE its stored results by `freshnessDays + 1` days with
the rule-scoped, `::bigint`-cast block of the S3 check above (the `-v days=` value is `freshnessDays + 1`; never an
inline `UPDATE` without the rule's `WHERE`, and the `::bigint` cast is what keeps `days * 86400000` from overflowing
int4), then re-read `GET /integration/conformance/v1/due` (the record is listed with `reason` `STALE`) and the entity's
Rules row ("Stale since"). **Only ever on a DISPOSABLE stack's database** (`toadie-sandbox-postgres` of the
`-p toadie-sandbox` project), NEVER on the long-lived `toadie-postgres`: the rows are the only evidence a runner
reported and cannot be reconstructed. A runner's next accepted result puts the record back.

#### Conformance not-applicable tests (2.52.0, A-CR-1)

`ConformanceStatusTest` pins the new branch (fresh, exactly at `freshUntil`, one millisecond after, grace period,
waiver, MANUAL refusal, severity order, `byStatus` order); `ConformanceNotApplicableTest` sends the two contract
fixtures `results-request-not-applicable.json` / `records-page-not-applicable.json` through the real endpoints with a
pinned clock and, over a mixed rule, the records order (between EXEMPT and COMPLIANT), the `status=NOT_APPLICABLE`
filter, the seven-key summary, due work (a fresh NOT_APPLICABLE is not due, a stale one is STALE), `$rules` versus
`$violations`, an older NOT_APPLICABLE behind a newer ERROR, and a re-check cleared only by a decisive result;
`ConformanceLatestHeadTest` pins the verdict literals of the reads against V62's index predicate and a NOT_APPLICABLE
winning a same-millisecond tie; the runner-head plan test seeds NOT_APPLICABLE rows under the same `Limit -> Index Scan`
pin; the attestation tests refuse `NOT_APPLICABLE` as a `400`. The SPA half: `utils/conformance.test.ts`,
`ConformanceRule.test.tsx`, `EntityRules.test.tsx`, and `infrastructure.test.js` for
`report.sh --verdict not-applicable`.

#### Conformance waivers e2e (2.42.0)

`e2e/tests/conformance-waivers.spec.ts` is the third conformance journey: an AUTOMATED rule (unique check id,
`freshnessDays` 7, no `complyBy`) with ONE override (entity B, MANUAL, `cadenceDays` 30, its own instructions) over a
throwaway blueprint with the string property `zone` and two in-scope entities (A for the waiver, B for the override) and
a `rules` key minted inline (never logged or put in a title or assertion message). A bounded `expect.poll` on
`lastReconciledAt` replaces any sleep; nothing else is polled, because every status the journey reads is derived when it
is read (a waiver needs no reconcile). The journey: A's Rules row reads Automated, Unknown and **Request re-check** with
no Attest; B's reads **Manual review**, Unknown and Attest, and the Attest dialog (`readyFormDialog`, the `POST`
registered with `waitForApi` before the click) shows the OVERRIDE's instructions, then a Fails verdict turns the row
Non-compliant; `PUT …/rules/{key}/waivers` for A at revision 1 (`until` thirty days out) answers
`{key, revision: 1, applied: true}` and the same revision again `applied: false`; A's row reads **Exempt** with "Waived
until", `\d+ days? left` (never an exact N: a run may cross UTC midnight), the reason, "Approved by" plus the name and
the link `Open waiver (host), opens in a new tab` (typed `href`, `target=_blank`); the rule page's tiles read In scope
2, Exempt 1, Non-compliant 1, the records table's Mode column reads Automated and Manual review, and the Status filter's
Exempt option keeps A and hides B; its **In scope** and **Violations** links (they write the account-scoped query state
and navigate, so the journey clicks them instead of typing a query) open the Entity graph on exactly 2 and then 1 nodes;
the scope preview of a query reading `$rules` answers `200` with an `UNSUPPORTED` diagnostic; `[]` at revision 2 puts A
back to Unknown. Teardown pushes `[]` at the next waiver revision, withdraws the rule with `deleted: true` and
`overrides: []`, revokes the key, then deletes the entities and the blueprint; B's attestation stays with its closed
record by design. Skips without `CONFORMANCE_ENABLED`, fails under `CI`. Expiry by elapsed time, the bounds and refusals
of the push and the override matrix are server-suite territory (`ConformanceWaiversTest`,
`ConformanceWaiverValidationTest`, `ConformanceOverridesTest`, `ConformanceStatusTest`); the MCP tools are pinned by
`IntegrationMcpConformanceTest`.

#### Conformance S5 time travel (2.42.0, manual check, never in CI)

A waiver ends the day after its `until` (UTC), which no e2e can wait for. The status is derived when it is read, so
BACK-DATING the stored waiver's `until` makes the row leave EXEMPT at once while the stored row stays; it is gone after
the next waiver push (Hammurabi's sweep) replaces the set. Run it against the DISPOSABLE database only: the container
name is the guard, `toadie-sandbox-postgres`, NEVER `toadie-postgres` (the long-lived stack), and never against any
database whose waivers cannot be re-pushed (Hammurabi re-sends the whole set on its next sync):

```sh
docker exec -i toadie-sandbox-postgres psql -U toadie -d toadie -v ON_ERROR_STOP=1 -v key=ADR-0101 <<'SQL'
UPDATE conformance_waivers w
   SET until = to_char((now() AT TIME ZONE 'UTC')::date - 1, 'YYYY-MM-DD')
  FROM conformance_rules u
 WHERE u.id = w.rule_id AND u.key = :'key';
SQL
```

Then re-read the rule's records page and the entity's Rules row (the row is back at its underlying status, `waiver`
null, `dueOn`/`freshUntil` present again) and, for an AUTOMATED rule, `GET /integration/conformance/v1/due` (the entity
is listed again with its own reason). After the Hammurabi side back-dates its own row and its sweep pushes,
`SELECT count(*) FROM conformance_waivers` shows the waiver gone. After `toadie-sandbox` is rebuilt on a phase that adds
a migration, check the backfill on its real earlier rows: `SELECT count(*) FROM conformance_overrides` and
`SELECT mode, count(*) FROM conformance_records WHERE left_at IS NULL GROUP BY mode` (no open record has a `NULL` mode).

#### SSO login (2.32.0 server)

The rules are in `security.md` "SSO login (OIDC)"; the harness idiom is `SsoStubIdp.kt`: an in-process `HttpsServer` on
127.0.0.1 (okhttp-tls `HeldCertificate`, shared RSA key pairs, a java-jwt RS256 minter) serving discovery, the JWKS and
a token endpoint that verifies `client_secret_basic`, the redirect URI, code single-use and the S256 PKCE verifier, so a
request mistake fails the exchange rather than a mock. It reaches the app through the `SsoHttpKey` attribute
(`OperatorHttp` with the stub's certificate trusted; production never sets it) and a movable clock through `SsoClockKey`
for JWKS age, hand-off expiry and rotation; the browser is a client with `followRedirects = false` that carries the
attempt cookie by hand (`toadie_sso` in development, `__Host-toadie_sso` in the production-mode case; so a test can
tamper, drop or swap it). That app-and-browser harness (`ssoApp`, `browser`,
`start`/`callback`/`exchange`/`signIn`/`signInAndExchange`, `assertRefused`, `stateOf`, `failureOf` and the path/cookie
constants) lives in `SsoTestSupport.kt` so every SSO test shares it. `SsoLoginTest` boots the real app per scenario and
`SsoUnlinkTest` (`DELETE /users/{id}/sso`: the status matrix, session revocation, re-link by email, the
callback-to-exchange race, the `409` for a passwordless ADMIN or MFA-enabled account, the soft-deleted row's release,
the route with SSO off, and the identity lookup's row lock/version read) drives the same harness; `SsoSignOutTest`
(provider sign-out: the `200 {endSessionUrl}` with the retained token as `id_token_hint` and no `state`, refresh keeping
the token, the configurable post-logout URI, absent/unusable `end_session_endpoint` as `204` + `unsupported` with one
field-only warning, the oversized token not retained, a password session unchanged, a stored token with SSO off,
revocation preceding the discovery read — the stub's `onDiscovery` hook counts the session rows at that instant over
JDBC — bounded-stale discovery still redirecting and an exhausted one `unavailable`, a hung provider ended at the
injectable `SsoSignOutDeadlineKey` deadline — the discovery handler blocks on a latch and the test asserts the response
arrived while it was still unanswered; inside the stale window it is a redirect with ONE `(deadline)` WARN, past it a
204 `unavailable` whose single WARN contains `(deadline)` and not `OperatorHttpException`, which is what discriminates
the deadline from `OperatorHttp`'s own 10 s timeout (also `unavailable`, but named by its exception) — the one leak-free
WARN on both `unavailable` paths, and no token or URL in any audit event; the clock seam moves discovery age, never a
sleep) also drives it; `IdTokenVerifierTest`, `SsoStoresTest` and `StaleServingCacheTest` (incl. a deadline-cancelled
leader counting as an attempt) are Docker-free (the stub's `jwksStatus`/`discoveryStatus`/`stopServing()` simulate an
issuer outage for the stale-serving rules; the stub owns one client pool, shut down with it); `SsoConfigTest` pins the
boot refusals and, as a source grep, that `OperatorHttp(` is constructed only under `auth/sso/`. The throttled-callback
case sends 1,000 cookie-less callbacks through a plain client (no conformance validation) before the 1,001st.

### Entity versions (2.70.0)

The version tests live in the `EntityVersion*` classes and follow "Entity versions" in `persistence.md`.
`TestEntityVersions` (in `TestEnvironment.kt`) reads `entity_versions` raw and `assertInvariants` is the one shared
check: numbers strictly increasing, at most `kept` stored, `changedFields` positive, and the NEWEST version equal to the
stored row (identifier/title/icon exactly, team and document as JSON values) — call it after every write a test makes.
`TestEntities.tunedService(versionsKept = n)` builds a service with a small window. `TestEntities.plant`/`seedBare`
bypass the service and so create no versions. The fault-injection idiom of `EntityAtomicHistoryTest` is repeated with a
BEFORE INSERT trigger on `entity_versions` (`EntityVersionAtomicTest`). The baseline is tested by replaying V64's seed
statement from the classpath inside a rolled-back transaction (`EntityVersionBaselineTest`, the
`ConformanceEnforcementBackfillTest` idiom). `EntityVersionRecordSqlPlanTest` is a `*SqlPlanTest` (run it with
`:server:planTest`).

#### Restoring a version (2.78.0)

`EntityRestoreTest` compares the dry run with the restore on the same entity (same changed-field count, content and
findings), calls `assertInvariants` after every restore, and proves each refusal left the row, versions and History as
they were. On the SPA side the restore cases of `EntityVersions.test.tsx` drive the dialog (preview, notes, refusal,
conflict, nothing to restore) and `EditEntity.test.tsx` the editor opened with `?restore=`.

#### Redacting a History entry (2.79.0)

`EntityEventRedactionTest` compares the whole History before and after (every other entry equal, the blanked one equal but for its
params) and pins the kept params against what `replaceEvent` mints, with an unknown param that must go: extend that test when an event
gains a param. `TestEntityEvents.plant` appends events for a history longer than one batch.

#### Field history (2.71.0)

`EntityVersionFieldHistoryTest` plants documents raw through `TestEntityVersions.plant`/`unstore` (a version row is
written or removed directly, because the recorder never writes a document PostgreSQL refuses) and asserts the wire per version: absent against explicit
`null`, an undeclared key, a computed id never present, `1` against `1.0`, `identifier`/`title`/`icon`, `team` as a string and as a list, relations, ids
with quotes, dots, braces, `$`, SQL text and unicode, the 2,000-character boundary (1998 characters of string = 2,000 JSON characters stays inline), the
unprojectable version, a page boundary and a deleted version in between ("changed" follows the nearest STORED older one), the `404` before the `400`
rule, and that only the REST events route fills `version` (`listForEntity` and the MCP item never do). Never assert the shared registry state
absolutely. `EntityVersionFieldSqlPlanTest` is a `*SqlPlanTest` (`:server:planTest`). On the SPA side `entityFieldHistory.test.ts` pins the pure
parse/choices/value rules, `EntityFieldHistory.test.tsx` the table (text only, never a link or Markdown, a gap row, paging) and `EntityVersions.test.tsx`
the address; the journeys are `e2e/tests/entity-versions.spec.ts` (4 and 5, plus the Polish assertions in 3).
`EntityVersionFieldLoadTest` adds the review fixes: a document holding every kind of escaped-backslash text (`\\ud83d`,
`[^\\u0000]`, an even run) keeps its OTHER properties readable, a raw unescaped NUL/surrogate (and a raw one in `team`)
answers `fieldUnreadable` with no claim on the version after it, an entity soft-deleted with its versions kept answers
nothing (`TestEntityVersions.markEntityDeletedKeepingVersions`), `fieldPermits = 1` held by the test gives the `429`
(`retryAfterSeconds` 1) at once and after a short wait, a place freed inside the wait is used and given back, and a
recording connection factory proves a History page resolves its versions in ONE statement however many entries it lists
(2 against 25).

### Conversion mappings

`MappingValidationTest` is the pure-validator suite: no database, a hand-built world (three
blueprints and a `RegistrySnapshot`) plus one fully valid baseline document; every case breaks the
baseline in exactly ONE way and pins the code AND the JSON-pointer path of the finding — one case per
blocking code (`SCHEMA` in its several forms incl. `null`, unknown members and the reserved `jq`
codec; `UNKNOWN_*`; `COMPUTED_PROPERTY`; `FIELD_NOT_ALLOWED`; `AMBIGUOUS_SELECTOR`;
`UNDECLARED_FIELD`; `CODEC_TYPE_MISMATCH` across the codec matrix, the valueMap bijection, the
export-only codecs, the Inherited-ownership team rule and `uniqueItems` tag arrays; `TARGET_UNMAPPED` and
`REF_KIND_MISMATCH` for a reference's far end; the three overlapping-selector `AMBIGUOUS_SELECTOR` shapes;
a required Port property/relation declared lossy; duplicate lossy entries and link titles; `REQUIRED_UNMAPPED`, incl. an
import-only rule not satisfying it and a constant
satisfying it) and per drift code (`VOCABULARY_DRIFT` for labels, lifecycles, namespaces, tag-category
unions and the per-kind `spec.type` union; `REGISTRY_KEY_MISSING`; `REGISTRY_KIND_MISMATCH`;
`BACKSTAGE_FIELD_UNMAPPED`). `ConversionMappingTest` is the HTTP suite (the OpenAPI-conformant
`jsonClient`): ADMIN CRUD with soft delete and name reuse, no `null` member on any response, USER
reads but every mutation is `403` BEFORE the body is read or the id looked up, the findings-bearing
`400` (and nothing stored), the not-an-object document and malformed body, PUT `404` before `400`,
case-insensitive `409` on create and rename, name validation, the 256 KiB gate (answered before the
document is judged), the 20-row cap, the audit events, and the stored-text rules (compact re-serialised JSON, a
duplicated key collapsing to its last value, a GET-then-PUT storing the same bytes) and recomputation — a mapping
created clean
becomes stale when its blueprint is removed (findings on `GET`, the list and the Errors report's
`mappings` rows) without its stored document changing. `AnonymousAccessTest`'s spec sweep covers the new
operations automatically; `MigrationChecksumTest` pins V45; `AuditCatalogTest` knows the
`conversion_mapping.` prefix. Frontend: the Errors page's mappings section (`EntityErrors.test.tsx`),
`entityErrorClasses.test.ts` (the `mappings` class) and the locale-parity test.

### Reset-link regressions (V26)

`PasswordResetServiceTest` uses an injected clock (no expiry sleeps) and separate service
instances over the same Testcontainers database to exercise digest-only storage, expiration,
same/sibling-token races, credential/identity changes, deletion, and self-password CAS races.
`PasswordResetTest` and `PasswordResetConfirmationTest` use conformant HTTP clients and await
recipient-scoped delivery/audit events to test no mutation before confirmation, replay,
session/MFA revocation, password policy, throttles, missing configuration, and mail failures.
Frontend tests assert fragment removal, no GET-side API call, no JWT/refresh on confirmation,
no token persistence, inline validation/errors, and success-only local session cleanup.
The Mailpit journey uses a throwaway account with cleanup in `finally`; isolated stacks can
set `E2E_MAILPIT_URL` alongside `E2E_BASE_URL`. Never apply V26 to a user's running database
merely to verify a changeset: use Testcontainers and a disposable Compose project/volume.

#### Quality-review regression boundaries (2.6.2)

- **Applies when:** changing account-bound browser state, login redirects, bootstrap/MFA
  admission, user audits, or ontology import restoration.
- **Requirement:** cover the actual boundary, not only a successful sequential call. Query
  account-switch journeys must use two real users and a PRIVATE saved query, sign out/in
  without clearing localStorage, verify server-side visibility and outgoing graph parameters,
  and preserve the original account's state. Pin full pathname/search/hash for password and
  MFA sign-in. Rerender localized editor props without replacing its document.
  Bootstrap tests reject burned/short/overlong values before an applicable seed rotation,
  but allow restarts with obsolete unused bootstrap configuration after rotation. MFA tests
  hold a fixed clock, fill live capacity, race admissions, recover after expiry, and assert
  capacity refusal queues no email. User audit tests hold real PostgreSQL writes and observe
  blocked contenders before release; assert actual predecessor deltas and promotion followed
  by demotion/deletion without false last-admin conflicts. Import tests use identifier-scoped
  database fault injection for zero-row/error restoration, retain committed IDs, inspect
  residual documents, and require exactly one pass-one audit. No production timing hooks.
- **Reference:** `UserAuditConcurrencyTest`, `BootstrapTest`, `MfaChallengesTest`, `MfaLoginTest`,
  `BlueprintImportTest`, `EntityImportTest`, both `*ImportPlanTest` classifiers,
  `useEntityQuery.test.tsx`, `Login.test.tsx`, `QueryEditor.test.tsx`, and
  `e2e/tests/query-account-boundary.spec.ts`.
- **Enforcement:** backend test/conformance gate, frontend coverage gate, E2E suite and
  spec/scenario/coverage-map parity check.
- **Exception:** the log audit sink is post-commit external output; these tests do not promise
  atomic delivery across a process crash or the database-commit/coroutine-return boundary.

### Integration checks

The committed SDL is checked independently of REST OpenAPI. Integration client management
still uses the ordinary conformance-checked HTTP clients. See
[integration-api.md](integration-api.md#required-regression-boundaries) for the required
authentication, revocation-race, scope, cost, cancellation, and one-time-reveal regressions.
Browser coverage lives in `e2e/scenarios/integration-clients.md`. The Docker-free
`:server:checkGraphqlCompatibility` gate compares SDL against the relevant Git baseline and
runs in `check`; see `api-guidelines/GRAPHQL-GUIDELINES.md` for selection and failure policy.

#### MCP endpoint (2.15.0)

`IntegrationMcpTest` drives `POST /integration/mcp` with raw JSON-RPC
2.0 bodies through `jsonClient()` (the conformance plugin ignores non-`/api/` paths; the SDK's
transport requires `Accept: application/json, text/event-stream`), one stateless POST per call:
disabled flag → 404; missing key / login JWT → 401 with `integration.auth_failed`; `initialize`
answers `serverInfo.name == "toadie"`; `tools/list` is the same twelve tools for every key,
regardless of scope (`IntegrationMcpConformanceTest` pins fifteen while `conformance.enabled`, plus the conformance
tools' happy paths with the EXEMPT waiver and no `null` member (and `list_rules`' paging against the REST list, no
`document`, `read`/`write` keys only), `NOT_FOUND`/`BAD_REQUEST`, one `integration.mcp_call` per call and `403` for
`rules`/`report` keys); each read tool once (summary vs `full`, `NOT_FOUND`, filters, REST parity for
`get_entity`, the dry-run storing nothing, the revision equal to `TestOntologyRevision.current()`);
the write tools end to end — `upsert_entity` CREATED with `created_by` equal to the client's
service account, the revision advancing by one and `entity.created` carrying that `byUserId` plus
`clientId`, then UPDATED, `sourceUrl` stamping `lastSyncedAt`, an invalid document as an `INVALID`
tool result with `findings`, a batch with one `INVALID` row, `delete_entity` then `NOT_FOUND`, and
the referrer `CONFLICT` naming `referrers`; a `read` key calling a write tool gets a `FORBIDDEN`
tool result audited `integration.scope_denied` and stores nothing; 2.46.0's `get_entity_history` (the REST events,
newest first, paged, case-insensitive identifier, `NOT_FOUND`) and `bulk_change_entities` (`FORBIDDEN` for a read key in
BOTH modes, `dryRun` required, the dry run storing nothing and minting no `bulkId`, the write attributed to the service
account with `origin=bulk`, `bulkId` and a `clientId` audit line, a stamp-guarded `STALE` row, the request-level
`BAD_REQUEST`s, one undeclared-key clear leaving the entity's other findings, and a non-finite number never running); a
JSON-RPC BATCH runs its calls
serially under one request lock and rate-charges the shared per-client bucket for every call after
the first, answering `RATE_LIMITED` once it is exhausted; a body over 4 MiB is 413; every call
audits `integration.mcp_call`, including a cancelled call (`ok=false`, the cancellation still rethrown — pinned in
`McpToolsTest`); the body caps (`integration/Mcp.kt`, `integration/McpBodyScan.kt`) are pinned by the pure
`McpBodyScanTest` (the 512-level depth cap with early stop, 64 vs 65 messages, early stop proven by a garbage tail, a
150 000-element `arguments` array, strings with structural characters, nested arrays counting as values, malformed input
passing), by `IntegrationMcpTest` — a batch of 65 `tools/call` messages is a `400` problem with NO
`integration.mcp_call` event (so no tool ran), exactly 64 `tools/list` is answered in full (pinning the replay), a
malformed JSON body is the transport's `400`, never a `500`, a body over 4 MiB is a `413` problem, a 4 MiB body within
the byte limit holding ~2M values is a `400` values-message problem, and a streaming body that writes 4 MiB + 1 byte and
then never completes still gets its `413` promptly (the pre-read never keeps buffering) — and by `McpToolsTest` (a
cancelled call audits `ok=false`, rethrows, and the same context serves the next call); since 2.15.1 the raw
`initialize`/`tools/list`/`tools/call`/batch bodies carry
NO `null` member (the TypeScript client rejects explicit nulls — `.claude/docs/integration-api.md`).
`McpToolsTest` also pins the request lock below the route (two concurrent `guarded` calls on one
`McpToolContext` run strictly in order — the first holds a `CompletableDeferred` latch while the
second is launched on the same single-parallelism dispatcher and given one `yield()`, so the
assertion that it has not started needs no sleep); the 30 s request deadline firing mid-import has
no deterministic hold on an import row, so it is covered by the cancelled-call case above rather
than a timing test. The pure `PagingHelpersTest` pins the in-memory pager and the 1..100 bound
check (`infra/paging/Paging.kt`) the MCP list tools and the GraphQL fetchers share, and
`CatalogRegistryReaderTest` reads `catalog/CatalogRegistryReader.kt` directly.
Fixtures are throwaway blueprints/entities removed in `finally`.

#### Ontology revision (2.12.0)

`OntologyRevisionTest` covers the V39 monotonic counter
(`.claude/docs/persistence.md` "Ontology revision (V39)", `.claude/docs/integration-api.md`
"Ontology revision") through `TestOntologyRevision.current()` (`TestEnvironment.kt`, a direct
query — the counter has no REST surface of its own): blueprint create/update/delete each bump
exactly once, including a byte-identical PUT (the "D2" posture — a write always bumps,
never diffed first); the same for entities, plus an entity-import batch with no deferrals
bumping exactly once per row; `POST /api/v1/entities/{id}/sync` and `POST /api/v1/blueprints/{id}/sync`
(the remote copy posted as the body, no fetch) bumping exactly once; a two-document import with a
mutual optional relation bumping once per stored row plus once for the pass-two restoration; MCP
`import_entities` bumping once per stored row and `delete_entity` once; a rejected blueprint/entity
write (409/400) never bumping; a NAMESPACE or LIFECYCLE dictionary replace never bumping while a
HIERARCHY replace adding a value bumps once;
the GraphQL `entities` page's `revision` matches a direct read and advances by exactly one after
a PUT; and the uncommitted-writer case — a raw JDBC connection holds the SAME `entities` SHARE
ROW EXCLUSIVE lock a real write would, performs both the row update and the counter bump, and
withholds its COMMIT, pinning that a concurrent GraphQL read answers the OLD rows with the OLD
revision until the commit and the NEW rows with the NEW revision after it (a plain read never
blocks behind SHARE ROW EXCLUSIVE and never observes an uncommitted transaction's writes, so no
lock-wait polling is needed). `OntologyPageSnapshotTest` covers the second boundary: it holds a
real read-only ontology transaction after consuming its first count/revision SELECTs, commits a
blueprint write on another connection, then verifies later count/revision SELECTs keep the first
snapshot and a fresh read sees the write. This fails under READ COMMITTED without relying on
timing or a production hook. `BlueprintService.listPage` and `EntityService.list` must keep their
full materialization inside the tested `ontologyReadTransaction` helper; that service wiring is
reviewed as code shape. The row SELECT's scalar revision column and the zero-row direct fallback
remain in that transaction. Sync is
not separately exercised with a live HTTP fixture: `BlueprintSync`/`EntitySync`'s
`syncFromSource` both call straight into the same `applyUpdate` the PUT cases already cover.

#### Seeded GraphQL deployment checks

- **Applies when:** changing integration deployment, service adapters, schema, or sample data.
- **Requirement:** preserve sample parity through the packaged app and actual PostgreSQL, with
  isolated run-owned resources; never accept the developer's existing database as a test target.
- **Reference:** `e2e/scripts/graphql-smoke/` and the commands in `e2e/README.md`.
- **Enforcement:** runner unit tests and the Compose smoke step in reusable E2E CI; Kubernetes
  is a manual local check against the explicit OrbStack context.
- **Exception:** pod-direct checks do not exercise ingress/TLS or make instance-local MFA and
  throttling suitable for a multi-replica production deployment.

### Telemetry

#### The suite starts no sampler

- **Applies when:** writing or changing a test that boots the application, or a test of `telemetry/`.
- **Requirement:** `configureApp` (`TestEnvironment.kt`) sets `telemetry.enabled=false`, so no test application samples into the
  one shared container. A telemetry test builds `TelemetrySampler` directly over `telemetryStore()` with a pinned clock and fake
  probes, or opts in with `configureApp("telemetry.enabled" to "true")` plus a `TelemetryOverridesKey` (clock, identity,
  `firstTickDelayMillis = 0`), as `TelemetryLifecycleTest` does. The two tables `telemetry_processes`/`telemetry_samples` belong to
  the telemetry tests: each empties them in a `@BeforeTest` (`wipeTelemetry`) and scopes its assertions by its own process ids,
  because the hourly rollup reads the tables globally. `testIdentity()` mints a unique process per call.
- **Reference:** `TelemetryFixtures.kt` (`telemetryStore`, `testIdentity`, `wipeTelemetry`, `samples`, `processId`, `processView`),
  `TelemetryRoutesFixtures.kt` (`rawRow`, `hourlyRow`, `put`, `seedProcess`) with `TelemetryRoutesTest` (the read API over rows
  seeded straight into the tables with the clock pinned through `TelemetryOverridesKey`; isolation comes from `wipeTelemetry` before
  each test and from test classes running serially, not from the pinned time), `TelemetryStoreTest`, `TelemetrySamplerTest`, `TelemetryLifecycleTest`.
- **Enforcement:** manual review (a stray `"telemetry.enabled" to "true"` outside the telemetry tests); `TelemetryLifecycleTest`
  pins that the default boot publishes no `TelemetrySamplerKey`.
- **Exception:** none.

The pure suites need no database: `JvmProbeTest` (fake `JvmSources`), `CgroupProbeTest` (fixture files under a temp dir, plus the
real probe never throwing on this host), `ProcessIdentityTest` (an injected environment that records what was asked),
`TelemetryConfigTest`/`MonitoringReporterConfigTest` (defaults, edges, refusal naming the key, boot refused with the sampler off),
`TelemetryMetricsTest`, `TelemetryRegistryTest` (the sliding window, the 5-minute cap, no JVM gauge sets, the `?`-name and
2,000-name bounds, and a flood of unrouted / 405 / rate-limited requests with varying query strings registering none) and
`TelemetryLayeringTest` (nothing outside `telemetry/` names the package). `TelemetryStoreTest` pins the rollup (n-weighted mean,
largest max, complete hours only, idempotent, forward-only), the strict prune boundaries and the cascade, the exclusive advisory lock,
the V46 CHECK and that `RAW_RESOLUTIONS` equals the widths it allows; `TelemetrySamplerTest` the tick, the failure isolation (one WARN
and one "recovered" per episode, a database failure logged by class and SQLSTATE only), the savepoint undo, the once-per-interval
cluster section across two samplers, the rollup + prune riding it (and no prune after a rollup that inserted nothing), the vanished
process row and the tick budget. `MigrationChecksumTest` pins V46; the `ConnectionPoolTest` metrics case pins
`pool.metrics`. The collectors: `LatencyCollectorTest`
(deltas, p50/p95, 5xx/429 over synthetic routes; the exclusions; unrouted requests registering nothing; every REAL rate-limited route
counting each 429 once (`observability.md` "Telemetry" says exactly which routes and query strings are driven); the
series names Ktor writes for Toadie's typed routes; and the `isLabelled`
rule against the real routing tree, which names the labelled routes (`observability.md` "Telemetry") so a new heavy route or a renamed one fails here),
`StorageCollectorsTest` (every `public` table but Flyway's history in exactly one group; counts against an independent `count(*)`,
soft-deleted rows excluded, a created event counted), `HeavyCollectorsTest` (storage claimed hourly, a failing heavy collector
claims its marker and is not retried this interval, a stuck one cancelled at its budget with one WARN), `PressureCollectorTest`
(each seam figure as a row, refusal deltas, no integration rows without the key, the keys the composition root publishes), `TelemetryCommitTest` (a
failed insert loses no interval: the next tick reports both intervals' 5xx, refusals and the ledger peak; a collector that threw is not
committed; a tick at or before the newest stored bucket, i.e. a clock step back, is skipped and its deltas roll
forward), `MultiRowInsertTest` (the multi-row insert equals `batchInsert` column for column, hostile `'`/`?`/`\` values,
chunking, NULLs, client defaults,
first-write-wins on conflicts, the contract refusals) and the seam cases added to `ReadLedgerTest`,
`IntegrationLimitsTest`, `JqCalculationTest`, `UrlFetchTest` and `EntityQueryRouteTest`.
`telemetryStore()` and `wipeTelemetry` migrate the shared container once per JVM (Flyway, idempotent), so a telemetry test class run
alone on a fresh container finds its tables.

#### The telemetry panel's web and e2e tests

- **Applies when:** writing or changing a test of the SPA's telemetry panel (`web/src/components/Telemetry*.tsx`, `FiguresDisclosure.tsx`,
  `hooks/useTelemetryPanel.ts`, `utils/telemetry*.ts`, `utils/chartColors.ts`) or of `e2e/tests/telemetry.spec.ts`.
- **Requirement:** (1) `vi.mock("@mantine/charts")` in every test that can reach the lazy chart chunk, with a stub `LineChart` that
  records its `series` (recharts has no layout under happy-dom); `src/test/telemetryFixtures.ts` holds the shared `current`/`history`
  answers. (2) Under the test provider Mantine's `Collapse` may mount a panel's body twice in its first render, so a test of "which
  history was requested" compares the SET of URLs (`new Set(calls)`), never a call count. (3) Colours are pinned from the theme:
  `chartColors.test.ts` recomputes the 3:1 contrast on all four chart surfaces and the neighbour distance (ΔE2000 >= 15) of the
  palette, and a new colour is run through the dataviz skill's `validate_palette.js` first. (4) E2E waits for the sampler THROUGH THE
  API, bounded (90 s, so the file sets `test.describe.configure({ timeout: 150_000 })`), for the first sample of the MOST RECENTLY
  STARTED live (non-stale) process AND the first workspace measurement, polling slowly (the read API shares a 30-per-minute per-user
  bucket with the panel), and scopes the Memory and Pressure tables by that instance's name (a stack rebuilt within the hour still
  lists the previous container: live for three sample intervals after it stopped, stale after). (5) The panel lives in the shell's `<aside>`, outside
  `<main>`, so its axe scan is `expectNoAccessibilityViolations(page, { include: ["main", "aside"] })`.
- **Reference:** `TelemetryPanel.test.tsx` (the set-of-URLs history test, fake-timer refresh tests), `TelemetryTrend.test.tsx`,
  `TelemetryTrendChart.test.tsx`, `chartColors.test.ts`, `App.test.tsx` ("the telemetry panel"), `e2e/tests/telemetry.spec.ts`.
- **Enforcement:** `cd web && npm run test:coverage` (the suite above, `unusedKeys`/`parity` included); `cd e2e && npm run typecheck && npm run check:scenarios`
  (the spec's scenario file and coverage-map line); the Playwright spec in the E2E workflow.
- **Exception:** none.

### 2.42.2 hardening regressions

- **Applies when:** touching the request-body ceiling and `Content-Encoding` handling, the JSON body scan, the raw-path
  decisions, the outbound address guard, entity/blueprint/layout/aggregation number validation, or the
  OpenTelemetry/Logback wiring.
- **Requirement:** keep the pins: `RequestDecompressionTest` (gzip and deflate bombs are a `413` on `POST /login` and
  `POST /files`, a 1 MiB one still decodes, `gzip, gzip` / truncated / non-gzip streams are the fixed `400` with no
  class name and no `500`, a gzip MCP or GraphQL body is refused), `JsonShapeLimitTest` (deep and wide bodies are a
  `400` on every entity, blueprint and conversion route and on catalog/lens/layout bodies, `//` and `%65` paths, UTF-16
  refused, 401/403 first, gzip scanned decoded, a 200-document import still accepted; the attestation `413`-first order
  stays in `ConformanceAttestationTest`), `NormalizedPathTest` (the negative-id `400`, `no-store` on password reset and
  SSO options, the CSP exemption: each with `//` and `%`-encoded paths), `UrlFetchTest` (unfolded `::ffff:` forms built
  with `Inet6Address.getByAddress(null, bytes, -1)`, never `getByName`, which folds; 6to4, Teredo, IPv4-compatible,
  SIIT, `64:ff9b:1::/48`, `0/8`, `240/4`, and the public v4/v6 neighbours), `EntityNonFiniteNumberTest` (`1e999`,
  `-1e999`, `NaN`, `Infinity` in an entity, an import row, a bulk-change value, a blueprint definition and a graph
  layout are `400`/`INVALID`; an aggregation overflowing to `Infinity` reads as absent), `KtorServerTelemetryTest` (a
  server span records `User-Agent` and no other request header, through the application's own
  `configureToadieTelemetry`) and `LogbackConfigTest` (no WARN/deprecation status while the OTel appender starts, and an
  `audit(...)` event's key/values and an MDC entry still reach the OTel log record).
- **Reference:** the test files above.
- **Enforcement:** `./gradlew :server:test` (rides `build`).
- **Exception:** none.

### Package direction

- **Applies when:** a file under `server/src/main/kotlin/<area>/` imports (or names, fully qualified as `ch.nokillswit.<area>.`) a
  class of another top-level area, or an area is added, split or removed.
- **Requirement:** the area -> area dependencies are a ratchet that only shrinks. `PackageDirectionTest` reads every import line (and every
  fully-qualified use outside a comment or a string literal) of the main sources, maps each file to its top-level directory and compares
  the edges with the committed `allowedEdges`: a NEW edge fails the test naming the file that adds it (reconsider the direction, or extend
  the list deliberately in the same change), and a listed edge that no longer exists fails it too (remove it). The area pairs that import
  each other today are listed apart in `mutualPairs` (35 today: `infra` with most features, `catalog` with its registries, `entities` with blueprints,
  conformance, conversion, entityquery and plugins, ...): they are cycles to untangle,
  never to extend, so a new mutual pair fails the test and a pair that stops being mutual must leave the list. The scan itself is tested on
  synthetic sources (a new edge, a vanished edge, a new cycle, comments and string literals ignored).
- **Reference:** `server/src/test/kotlin/PackageDirectionTest.kt`; the area map in `.claude/docs/package-layout.md`.
- **Enforcement:** `./gradlew :server:test --tests "ch.nokillswit.PackageDirectionTest"` (rides `build`/`check`).
- **Exception:** none; the edge lists are the exception list, and each entry is meant to be deleted.
