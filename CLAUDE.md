# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

**Where to read, by task:**

| Task | Read |
|---|---|
| Server feature | `.claude/docs/package-layout.md` + `.claude/docs/persistence.md` + `.claude/docs/authorization.md` |
| GraphQL integration | `.claude/docs/integration-api.md` + `api-guidelines/GRAPHQL-GUIDELINES.md` + committed `server/src/main/resources/graphql/schema.graphqls` |
| REST API change | `api-guidelines/API-GUIDELINES.md` + the "OpenAPI contract" section below |
| SPA (`web/`) | `web/CLAUDE.md`, then the page's file from its index (`.claude/docs/web/`) |
| List endpoint | `.claude/docs/list-endpoints.md` |
| Audit events, logging, tracing | `.claude/docs/observability.md` |
| Backstage <-> Port conversion mapping | `.claude/docs/conversion-mapping.md` + `.claude/docs/ontology.md` + `.claude/docs/package-layout.md` |
| ADR conformance (rules, scope, reconciler) | `.claude/docs/conformance.md` + `.claude/docs/integration-api.md` + `.claude/docs/web/conformance.md` |
| Any test | `.claude/docs/testing.md` |
| Anything security-sensitive | `.claude/docs/security.md` |
| Environment variables | `.claude/docs/configuration.md` |
| What a feature does, and since when | `.claude/docs/history.md` |
| E2E | `e2e/README.md` + `e2e/scenarios/README.md` |

**One canonical home per rule** — link to it, never restate it (the 2026-09 lock-description drift, fixed in this
change, is the precedent). This file and `web/CLAUDE.md` are loaded into whole sessions, so they hold only what every
such session needs, within a size budget; `web/src/test/docs.test.js` pins the budget, the line length, and that every
quoted section pointer resolves. New cross-cutting rules in `.claude/docs/*` use the structured shape
`Applies when / Requirement / Reference / Enforcement (named gate, or "manual review") / Exception`, with `Enforcement`
mandatory; apply it to NEW rules only, never retrofit an existing paragraph (`.claude/docs/testing.md`'s "E2E scenarios"
paragraph demonstrates it once, since this change touches that rule's enforcement).

## Commands

Gradle wrapper is at `./gradlew` (use `gradlew.bat` on Windows). JDK 21 toolchain is required (auto-provisioned via
foojay-resolver; the local dev JDK is pinned in `mise.toml`).

- Build everything: `./gradlew build`
- Run the server (Ktor + Netty on port 8081): `./gradlew :server:run`
- Run all tests: `./gradlew test`
- Run server tests only: `./gradlew :server:test` (needs a Docker daemon — Testcontainers)
- Run a single test: `./gradlew :server:test --tests "ch.nokillswit.ServerTest.security headers are set on responses"`
  (a `*SqlPlanTest` is excluded from `test`: run it with
  `./gradlew :server:planTest --tests "ch.nokillswit.ConformanceDueSqlPlanTest"`)
- PostgreSQL plan-shape tests (`*SqlPlanTest`, excluded from `:server:test`, part of `check`):
  `./gradlew :server:planTest [--tests ...]` — one JVM and one autovacuum-free PostgreSQL per class
  (`.claude/docs/testing.md` "SQL plan-shape tests").
- GraphQL compatibility: `./gradlew :server:checkGraphqlCompatibility` (also in `check`); baseline selection and
  breaking-change rules live in `api-guidelines/GRAPHQL-GUIDELINES.md`.
- Static analysis (detekt, both Kotlin modules): `./gradlew detekt` — rides `check`/`build`, zero-findings gate (no
  baseline file). Rule tuning lives in `config/detekt/detekt.yml` ONLY, one commented override per deliberate repo
  idiom; never add an uncommented `@Suppress`.
- Dependency locking AND checksum verification are ON: after ANY dependency change regenerate the lockfiles and
  `gradle/verification-metadata.xml` TOGETHER from an EMPTY Gradle home and commit the result — the exact command, the
  review rules, the advisory-floor rule and the Dependabot caveat live in `.claude/docs/dependency-reproducibility.md`.
  A "lock state" error means the lock is stale, a "dependency verification" error a missing/changed checksum —
  regenerate or investigate, never delete the file or run `--dependency-verification off|lenient`. Dependabot's Gradle
  PRs: wait for the `dependabot-gradle-fixup` run, then `.github/scripts/dependabot-gradle-fixup.sh apply <pr>`; the
  local fallback and the rule live in `.claude/docs/dependency-reproducibility.md`.
- The JDK is one Temurin build spelled three ways (`mise.toml`, `setup-java`, the Docker tag): change all three together
  (`.claude/docs/dependency-reproducibility.md` "One Temurin build, three spellings").
- Configuration is by environment variable, read through `server/src/main/resources/application.yaml`; a malformed value
  refuses to start. Database pool, entity versions, telemetry, source host tokens, SSO and ADR conformance:
  `.claude/docs/configuration.md`.
- Package the server for deployment: `./gradlew :server:installDist`. **Never use `:server:buildFatJar`** — the fat JAR
  breaks Flyway's `ServiceLoader` discovery and NPEs at startup.
- JVM memory flags are pre-tuned in `server/build.gradle.kts` (`applicationDefaultJvmArgs`) — the rationale is commented in place.
- **Run the whole stack with one command: `docker compose up --build`** (only Docker required). See "Running the full stack" below.
- Frontend: `cd web && npm install --legacy-peer-deps`, then
  `npm run dev|build|lint|test|test:watch|test:coverage|knip|gen:api|preview` (details in `web/CLAUDE.md`).
- Seeded GraphQL deployment smoke: see `e2e/README.md`; `cd e2e && npm run smoke:graphql -- compose` creates and cleans an isolated stack.
- E2E: `cd e2e && npm ci && npx playwright install chromium && npm test` (plus `npm run typecheck` and `npm run check:scenarios`).

## Automated verification

`.github/workflows/ci.yml` runs on pushes, PRs, merge queues, and manual dispatch. Its **Quality gate** requires backend
build/coverage (under strict dependency verification), frontend build/lint/knip/coverage + Spectral/schema-drift checks,
the Gradle advisory scan (Trivy over the committed lockfiles, HIGH/CRITICAL fail), the container image build
(amd64+arm64) and its OS-layer scan (Trivy over the amd64 image, fixed HIGH/CRITICAL fail), and the reusable E2E
workflow to succeed. **Quality gate** is required in the current GitHub ruleset; YAML alone cannot enforce merges. E2E
owns a disposable `toadie-ci` Compose project on a fresh hosted runner, collects diagnostics, and removes only that
project's volume even after setup failures. Local `npm test` preserves the development database. CI fails flaky browser
tests and missing Mailpit. See `.claude/docs/testing.md` and `e2e/README.md` for verification details; `BACKLOG.md` is
the single current backlog.

## Running the full stack

Compose publishes the app, PostgreSQL, and Mailpit on **127.0.0.1 only**. The demo JWT key, database password, and
captured reset/MFA mail must not be exposed on a LAN. Changing `MAIL_APP_URL` changes links, not bindings or production
security. Existing containers retain old bindings until recreated; keep their database volume.

`docker compose up --build` serves everything at `http://localhost:8081` (sign in as `admin@toadie.local` / `changeme`);
local dev is `docker compose up postgres` (host port **5433**) + `./gradlew :server:run` + `cd web && npm run dev` (Vite
on **5174**, proxying `/api` to :8081). The compose stack bundles **Mailpit** (`http://localhost:8026`) and wires the
app's password-reset and MFA email to it (`MAIL_TRANSPORT=smtp`). Ports deliberately avoid Lettuce's 8080/5432/5173/8025
so both stacks can run side by side. Kubernetes (OrbStack) deployment targets the dedicated `toadie` namespace — see
`k8s/templates/secret.yaml`'s header for the secret-creation command.

## Architecture

Toadie started as a Backstage `catalog-info.yaml` helper: people create catalog files visually, cross-check them, and
see them rendered together. It is moving to
[Port.io](https://docs.port.io/context-lake/data-model/configure-data-model/)'s ontology, where user-defined **blueprints**
replace the seven fixed kinds and **entities** are their instances. Both worlds are live, side by side, in the same app:
the `catalog/` world (files, registries, lenses, Graph, Errors) and the Port world (`blueprints/`, `entities/`,
`entityquery/`, `conformance/`, and the `/integration` machine APIs). What each can do, and which release brought it:
`.claude/docs/history.md`.

The architecture deliberately mirrors [Lettuce](https://github.com/liveweird/lettuce): when adding a capability Lettuce
already has (field encryption, notifications, teams/management chains…), port its implementation rather than inventing a
new one.

Multi-module Gradle build (Kotlin DSL) defined in `settings.gradle.kts` with two Kotlin modules plus a separate JS frontend in `web/`:

- **`core`** — Kotlin Multiplatform (JVM target only currently). Shared code consumed by `server`. Holds the
  OpenTelemetry SDK bootstrap (`getOpenTelemetry(serviceName)`).
- **`server`** — Kotlin/JVM. The Ktor application. Depends on `core`.
- **`web/`** — Vite + React + TypeScript SPA that consumes the server's HTTP API. Standalone npm workspace; Gradle does
  not touch it. Admins also get a hideable, ADMIN-only **telemetry panel** (the shell's right-hand aside,
  `TelemetryPanel.tsx`, in both worlds): Memory, Workspace, Pressure, Requests and JVM sections with current figures and
  a 24 h / 7 d / 90 d trend over `GET /api/v1/telemetry/{current,history}` — the lazy chart chunk (`@mantine/charts`) a
  non-admin never downloads (`.claude/docs/web/telemetry-panel.md` "Telemetry panel").
- **`e2e/`** — Playwright blackbox suite against the compose stack. Standalone npm workspace.
- **`tools/`** — the ADR conformance runner kit (`tools/conformance-report/`: `report.sh` in POSIX sh + curl, a
  composite GitHub Action and a README); not built by Gradle or npm, pinned by `web/src/test/infrastructure.test.js`.
- **`sample-data/`** — two independent commerce/payments demos, one per world; start with the
  [sample-data guide](sample-data/README.md). Neither is seeded: migrations insert no catalog files or entity instances,
  only the protected `_team`/`_user` blueprints (V31).

Group is `ch.nokillswit`, version `1.0.0-SNAPSHOT` (set in root `build.gradle.kts`). Dependency versions are centralized
in `gradle/libs.versions.toml`; Ktor itself comes from a separate version catalog (`ktorLibs`) loaded from
`io.ktor:ktor-version-catalog` in `settings.gradle.kts`.

### The Backstage descriptor format (the domain reference)

**`.claude/docs/backstage-descriptor-format.md` is the local offline reference for the `catalog-info.yaml` format**
Toadie exists to create, cross-check, and render — the envelope, metadata validation rules, all kinds and their spec
fields, entity-reference resolution defaults, substitutions, and well-known annotations. Consult it when designing any
catalog feature instead of browsing; the upstream source it snapshots is
<https://backstage.io/docs/features/software-catalog/descriptor-format/> — re-check upstream (and update the snapshot)
when adding a new validation rule.

### The Port data model (the direction of travel)

**`.claude/docs/entity-query-language.md` is the language reference** (grammar, semantics, caps, rejected features,
diagnostic codes). **`.claude/docs/port-data-model.md` is the local offline reference for Port's blueprint AND entity
rules** (every property type/format/colour, the relation/mirror/calculation/aggregation/ownership grammars,
meta-properties, the identifier-charset assumption, and — since phase 2 — the entity wire shape, its value-validation
rule table, and the lifecycle rules) — consult it when designing any blueprint/entity feature instead of browsing, and
update it when a rule is added. **`.claude/docs/conversion-mapping.md` is the Backstage <-> Port conversion mapping
reference** (the stored mapping document, its codecs and validator codes, the ADMIN `/api/v1/conversion-mappings`
registry, and the mapping-is-data rule). **`.claude/docs/ontology.md` is the baseline ontology itself** (v1.25.2): the
fifteen blueprints under `sample-data/port/commerce-payments/blueprints/`, their Backstage round-trip contract and the
design decisions — the model every future catalog feature assumes, pinned by `SampleBlueprintsTest`.

### API guidelines (the authoritative API standard)

**`api-guidelines/API-GUIDELINES.md` is the single authoritative rulebook for API style** — document shape, URLs,
versioning, list conventions, naming, data formats, status codes, errors, auth, caching, rate limiting, idempotency,
security, and OpenAPI/conformance practice. Every rule has a stable ID (`API-LIST-002`); cite IDs when discussing API
design. Validate spec changes with the `/api-review` skill (Spectral lint + LLM review checklist).

### Server bootstrap model

`server/src/main/kotlin/main.kt` just delegates to `io.ktor.server.netty.EngineMain`. The application is wired
declaratively in `server/src/main/resources/application.yaml` under `ktor.application.modules` — each entry is a
fully-qualified extension function on `Application` (e.g. `ch.nokillswit.plugins.HttpKt.configureHttp`). **Module order
is load-bearing**: plugins → infra (Mail → Flyway → Database → Bootstrap; Database is the composition root that
publishes every service into `Application.attributes` via `AttributeKey`s) → feature route modules →
`RoutingKt.configureRouting` strictly last (the SPA catch-all). To add a cross-cutting concern, create a
`configureXxx()` extension under `plugins/` and register it in `application.yaml`; do not call it from `main.kt`. There
is no DI framework — services travel via `attributes`. `WEB_STATIC_DIR` (`web.staticDir`) points the server at the built
SPA (static assets + the SPA fallback); empty in local dev (Vite serves it), `/app/web` inside the Docker image.

### Package layout

Source files sit flat under `server/src/main/kotlin/<area>/` but declare `package ch.nokillswit.<area>` (no
`ch/nokillswit` directory nesting — a deliberate idiom, protected by the `InvalidPackageDeclaration` detekt override).

The annotated per-package map — what each area owns, why, and which version shaped it — lives in
`.claude/docs/package-layout.md`; read it before adding, splitting, or relocating a server feature
(`ls server/src/main/kotlin` shows the areas).

**Feature template — copy `catalog/`**: `<feature>/<Entity>.kt` (request/response DTOs + `toResponse`) with the
`validateX` free function enforced by the SERVICE always, and by the route too (in the DTO file, or a sibling
`<Entity>Validation.kt` once the rules outgrow it — the catalog split), `<Entity>Routes.kt` (`@Resource` typed routes
under `/api/v1/...` + `configureXRoutes()` reading services from `attributes`, `audit(...)` on every mutation),
`<Entity>Service.kt` (Exposed `object` table nested inside the service, `suspendTransaction`, soft-delete via
`marked_as_deleted` + partial unique indexes, list = count + rows on one predicate), a `V<n>__description.sql`
migration, spec paths in `openapi/documentation.yaml`, `cd web && npm run gen:api` (same commit), lazy pages +
`NAV_SECTIONS` entries tagged with their `world` (`web/src/utils/navigation.ts`), and an e2e spec + scenario doc +
coverage-map line. Domain rules for catalog features come from `.claude/docs/backstage-descriptor-format.md`. Extract
when byte-identical (`validateAllowedKinds`, `lockingTransaction`, `requireNoDuplicates`, `useRegistryQuery`); copy when
the feature differs where the docs say it does (the tag-category lock, the lens visibility verdict, the dictionary
whole-document replace). A sixth registry does not warrant a CRUD base class until two of them are byte-identical end to
end. **The one exception to route-side validation**: where a verdict must resolve before any 400 can be honest — the
lens and saved-entity-query PUTs skip route-side sanitize AND validate so the ownership verdict (403/404) wins
(`.claude/docs/authorization.md`), and the blueprint, entity and conversion-mapping PUTs skip route-side validate so a
missing id answers 404 before 400 (`blueprints/BlueprintRoutes.kt`, `entities/EntityRoutes.kt`,
`conversion/ConversionMappingRoutes.kt`).

**Reference examples by task (pick the closest, don't invent a new shape):**

| Task | Working example | Tests | When it applies |
|---|---|---|---|
| Paginated list | `catalog/CatalogFileService.list` + `infra/paging` | — | any list endpoint; see `.claude/docs/list-endpoints.md` |
| Owned-resource mutation (verdict before validation) | `lenses/LensService.mutationVerdict` + `LensRoutes.kt` PUT | `LensTest` (403/404 before 400) | a per-user/creator-owned row whose PUT must not leak existence via a 400 |
| Atomic multi-table write with history | `catalog/CatalogFileService` update/sync + `catalog/CatalogFileEventService` | `CatalogFileAtomicHistoryTest`, `CatalogFileHistoryTest` | a mutation that must commit its row and its history event together |
| Bulk import (report-and-skip, dry-run parity) | `catalog/CatalogFileImport.kt`, `entities/EntityImport.kt` | `EntityImportPlanTest`, `EntityImportTest` | a per-document-transaction batch endpoint with a `/import/check` dry-run |
| Frontend server state (persistence lifecycle / query keys) | `web/src/hooks/useGraphLayout.ts`, `web/src/hooks/useEntityQuery.ts` | — | a hook coalescing saves against a debounced baseline; see the `["catalogFiles", …]` prefix rule in `web/CLAUDE.md` |

"Copy `catalog/`" stays the default for registry CRUD; reach for a row above only when the task matches it more closely.

### The OpenAPI contract

`server/src/main/resources/openapi/documentation.yaml` is hand-maintained and authoritative: every endpoint change edits
it in the same commit. The server test suite validates every test-client `/api/` interaction against it
(`OpenApiConformance.kt`, default `-Dopenapi.conformance=fail`); the frontend derives its request/response types from it
(`npm run gen:api` → committed `web/src/api/schema.ts` — regenerate in the same commit as a spec change). The file
declares **OpenAPI 3.0.3**, matching its `nullable:` semantics. Both tools consume it verbatim — never relabel it in
tests. `OpenApiSpecTest` pins the dialect and nullability; `cd web && npm run check:api` detects generated-type drift
without changing files, and `npm run lint:api` runs the pinned Spectral CLI against the contract and reference fixture.

### Cross-cutting conventions

The full rules, each with its enforcement gate, live in six docs that load on demand — read the one the table at the top
names before changing that area: `.claude/docs/persistence.md` (migrations, locks, soft delete, the read budget),
`.claude/docs/list-endpoints.md`, `.claude/docs/security.md`, `.claude/docs/authorization.md`,
`.claude/docs/observability.md` (the audit-event catalogue), `.claude/docs/testing.md`. The invariants below are the
ones every session must hold without opening them:

- **Applied migrations are byte-immutable, comments included.** `MigrationChecksumTest` pins every `V*.sql` checksum; a
  red pin means REVERT the edit (clarifications go into `persistence.md`), never update the pinned value. Schema comes
  from Flyway only — never `SchemaUtils.create`.
- **Every business entity soft-deletes** (`marked_as_deleted` + partial unique indexes over active rows); a hard-delete
  table needs its justification written into `persistence.md`'s exceptions list.
- **Ontology and tag-category writes go through `lockingTransaction` in the documented order** (every blueprint, entity,
  tag-category and HIERARCHY-dictionary write, `blueprints` before `entities`; `labels` and `annotation_keys` lock only
  their CREATE cap check — their update/delete are plain transactions, uniqueness being index-enforced) — never add a
  writer that bypasses the cooperating-writer protocol, and never open a second transaction from inside a service write.
- **A mutation and its history event commit in one transaction**, entity versions included; a failed history insert
  rolls the whole write back, a no-op save records nothing, a sync always records (`persistence.md`).
- **Stale writes are refused, never merged**: catalog writes honour `X-Expected-Revision`, entity writes their stamp,
  with a typed `409` that changes nothing (`persistence.md`).
- **Late work never crosses a login boundary**: a delayed response cannot restore a signed-out session, replay a
  mutation or clear a newer login (`security.md` "SPA session boundaries").
- **Guards run first, and 403 wins over 400**: each resource picks guard-before-read or read-before-guard consciously
  (`authorization.md`), and every 403 is a thrown `ForbiddenException`, never a hand-rolled response.
- **Whole-workspace content reads are admitted through the one process-wide `ReadLedger`**
  (`infra/concurrency/ReadLedger.kt`) — the rule and its gate live in `.claude/docs/security.md` ("Whole-workspace
  content reads are admitted through the one read ledger"); never add an unbudgeted whole-table content read.
- **Every security-relevant mutation and denial emits an `audit(...)` event** and gets its line in `observability.md` in
  the same change. Never log passwords, tokens, keys, query text, or document contents.
- **Outbound HTTP has two homes and no third.** A URL a user supplies goes only through `infra/fetch/UrlFetch.kt` (the
  SSRF guard, one bounded pool); an operator-configured endpoint (the SSO issuer) goes only through
  `infra/fetch/OperatorHttp.kt` (its own bounded pool, no address rule, never handed a request-derived URL;
  `.claude/docs/security.md` "Operator-configured outbound HTTP"). Never a third client, and never a widened address
  rule in `UrlFetch`. A source-host token (2.66.0) is a credential on the FIRST home, never a third: it rides only a
  token-bound `UrlFetcher` built in `infra/fetch/SourceTokens.kt` (`.claude/docs/security.md` "Source host tokens").
- **The production fail-closed checks stay closed** (JWT secret, seed password, `log` mail transport) and the demo stack stays bound to `127.0.0.1`.
- **A new or changed Playwright `test()` ships with its scenario file and coverage-map line** in the same commit (`cd e2e && npm run check:scenarios`).
- **Tests use the `TestEnvironment.kt` harness** (`jsonClient()`/`authedClient()` carry the OpenAPI conformance plugin)
  and mint unique fixtures — shared suite state (seed admin, registries, dictionaries) is never asserted absolutely.

### Frontend (`web/`)

See `web/CLAUDE.md` for the frontend conventions (flat directories, co-located tests, typed i18n with EN/PL parity, the transport layer, theming).
