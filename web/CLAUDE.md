# Frontend (`web/`)

Vite + React 19 + TypeScript SPA: the shell + auth plus the full feature surface (catalog CRUD, import/export and repo
sync, the Hierarchy and Graph views, the Errors report, lenses, the namespace/label/annotation/tag/type/lifecycle
registries, user/feature management, MFA, password reset, and the changelog). Routes are lazy. New capability that
Lettuce already has? Port Lettuce's building blocks (see "Not yet ported" at the bottom) rather than inventing new ones.

- Dev server: `cd web && npm run dev` (port **5174** — not Vite's 5173 default, so Toadie can run beside Lettuce). The
  SPA's REST routes live under `/api/`, and Vite proxies that subtree → `http://localhost:8081`. External integration
  endpoints such as `/integration/graphql` are called directly on Ktor's `http://localhost:8081` origin in development;
  they are not part of the Vite proxy. Any other Vite path is served as `index.html` so React Router owns the SPA URL
  space and browser reloads don't collide with REST routes.
- Production build: `cd web && npm run build` → static files in `web/dist`. In the Docker image these are baked in and
  served by the Ktor server itself (via `WEB_STATIC_DIR`; see `plugins/Routing.kt`), so production is single-origin and
  there is no Vite proxy — the SPA and `/api` share `http://localhost:8081`.
- Regenerate API types: `cd web && npm run gen:api`. Reads `server/src/main/resources/openapi/documentation.yaml`
  directly (no server needed) and writes `web/src/api/schema.ts`. Run this after editing the OpenAPI spec; commit the
  regenerated `schema.ts` in the same change. The contract declares **OpenAPI 3.0.3** (no test-time relabeling).
  `npm run check:api` generates in memory and fails on drift without overwriting the file; `npm run lint:api` uses the
  lockfile-pinned Spectral CLI on the contract and conformant fixture. Both run automatically in CI alongside
  build/lint/knip/coverage.
- **Quality gates (the frontend counterpart of the backend's detekt)**: `npm run lint` carries `eslint-plugin-sonarjs`
  (recommended) plus core size/complexity backstops — zero-findings gate; rule tuning lives in `eslint.config.js` ONLY,
  one commented override per deliberate idiom, and any inline `eslint-disable` needs a justifying comment.
  `npm run knip` is the dead-code gate (unused files/exports/dependencies — the generated `schema.ts` needs no knip
  exclusion, every export of it is consumed; since knip 6.36 an export used only inside its own file counts as unused,
  and a redundant ignore pattern is itself a finding) — keep exports that only the declaring file uses un-exported, and
  delete what knip flags rather than ignoring it.
- **Build version stamp**: `vite.config.ts` injects `__APP_COMMIT__` (short sha, `+dirty` when the worktree has
  uncommitted changes) and `__APP_COMMIT_TIME__` (commit ISO timestamp) via `define`, declared in `src/vite-env.d.ts`.
  Env vars `GIT_SHA`/`GIT_COMMIT_TIME` override the local-git lookup — the Dockerfile's SPA stage sets them explicitly
  (its worktree never matches the index, so the dirty check would false-positive), and CI can do the same when building
  without `.git`. `src/components/VersionStamp.tsx` renders `v<APP_VERSION> · <sha> · <time>` at the bottom of the
  navbar (`App.tsx`) and under the login card (`components/AuthCard.tsx`).

## Page by page: read the one you are changing

This file holds what every page shares. The sections below load on demand; a new page gets its section there and a row here, never a section in this file.

| Section | File |
|---|---|
| Sign in with SSO, User management, Feature flags | [`.claude/docs/web/sign-in-and-accounts.md`](../.claude/docs/web/sign-in-and-accounts.md) |
| Namespaces, Lifecycles, Hierarchies, Labels, Annotations, Tags, Types | [`.claude/docs/web/registries.md`](../.claude/docs/web/registries.md) |
| Source references & repo sync, The hierarchy view, File history | [`.claude/docs/web/catalog-files.md`](../.claude/docs/web/catalog-files.md) |
| The Graph page | [`.claude/docs/web/graph.md`](../.claude/docs/web/graph.md) |
| Blueprints, Blueprint source & sync | [`.claude/docs/web/blueprints.md`](../.claude/docs/web/blueprints.md) |
| Entities, Entity review, Users and teams, Computed properties, Entity history | [`.claude/docs/web/entities.md`](../.claude/docs/web/entities.md) |
| Entity source & sync, Source locations | [`.claude/docs/web/entity-sources.md`](../.claude/docs/web/entity-sources.md) |
| Entity graph & hierarchy, Entity matrix, Entity query bar | [`.claude/docs/web/entity-canvases.md`](../.claude/docs/web/entity-canvases.md) |
| Entity errors | [`.claude/docs/web/entity-errors.md`](../.claude/docs/web/entity-errors.md) |
| Ontology import & export, Conversion mappings | [`.claude/docs/web/import-export.md`](../.claude/docs/web/import-export.md) |
| Entity versions | [`.claude/docs/web/entity-versions.md`](../.claude/docs/web/entity-versions.md) |
| Bulk change | [`.claude/docs/web/bulk-change.md`](../.claude/docs/web/bulk-change.md) |
| Conformance | [`.claude/docs/web/conformance.md`](../.claude/docs/web/conformance.md) |
| Telemetry panel | [`.claude/docs/web/telemetry-panel.md`](../.claude/docs/web/telemetry-panel.md) |

## Layout conventions

- Heavy editor test fixtures use user-event click + paste for preconditions whose intermediate keystrokes are irrelevant
  (save flows and row operations). Keep real typing for keyboard/preview behavior. Each character re-renders the full
  catalog editor and live preview; unnecessary fixture typing exhausted the unchanged five-second test budget on hosted
  coverage runners.
- **Flat directories**: `pages/`, `components/`, `hooks/`, `utils/`, `api/`, `changelog/`, `locales/{en,pl}/`, `test/` —
  no deeper nesting, no per-feature folders (a feature contributes files into these).
- **Default exports for components/pages**, named exports for everything else; **no path aliases** — relative imports only.
- **Co-located tests**: `Foo.test.tsx` sits beside `Foo.tsx`; shared test scaffolding lives in `src/test/` (`setup.ts`
  forces `en`, `render.tsx` is the provider wrapper — it and every file-local `MantineProvider` must pass `env="test"`,
  or Select/Popover interaction silently fails under happy-dom, AND `respectReducedMotion: true` (`TEST_THEME` — paired
  with `setup.ts`'s `window.matchMedia` wrapper, which answers the `prefers-reduced-motion` query Mantine's REAL
  `useReducedMotion` reads, every Mantine Transition completes synchronously; without it a Button loader's or Modal's
  150 ms timer fires after cleanup as a "window is not defined" vitest Unhandled Error, the CI race PRs #26/#40/#38/#63
  each hit in a different file. The `vi.mock` of `@mantine/hooks` beside it never reached `@mantine/core` — an external
  module vitest does not transform — which is why the race survived the first mitigation;
  `src/test/reducedMotion.test.tsx` pins zero pending transition timers after a mount flip); `http.ts` holds the fetch
  stubs — `jsonResponse` and `mockFetch(routes)`, a method+path route table that throws on an unmatched request;
  `fixtures.ts` holds the typed response builders `catalogFileListItem`/`catalogFileResponse` and the `pageOf` envelope
  (add a `blueprintResponse`/`entityResponse` twin WITH its first consumer — knip flags an export no test uses) — build
  fixtures from them instead of hand-rolling response literals).
- **CSS modules only where the theme can't express it**: styling belongs in `src/theme.ts` (Mantine `createTheme` —
  component `extend`s, defaultProps) with `src/theme.module.css` for the class-level parts; a per-component
  `*.module.css` is the exception, not the pattern.
- Pages are **lazy** (`React.lazy` in `App.tsx`); new routes register above the `path="*"` NotFound catch-all (LAST
  child, never feature-gated). **The nav model lives in `utils/navigation.ts`** (v1.19.0), shared by the sidebar and the
  command palette: `type World = "backstage" | "port"`, `WORLDS`, `DEFAULT_WORLD = "port"` (a first-ever visit lands on
  Port), `isWorld`, `hierarchyPath = "/hierarchy"`, `WORLD_INFO` (label/home/icon per world), `homeOf(world)`,
  `NAV_SECTIONS` — each `NavSection` tagged with its `world: World | "global"`; Backstage sections = "Catalog" and
  "Dictionaries" (namespaces, types, lifecycles, labels, tags, annotations); Port sections = "Ontology" and
  "Dictionaries" (hierarchies); Administration is global; `sectionsFor(world, admin)` filters to one world + global,
  dropping empty sections — plus `ACCOUNT_NAV` (Change password, Changelog), which the header `UserMenu` and the palette
  render and the sidebar never does. `worldOf(pathname)` resolves a route to its world (longest-prefix over every leaf;
  null for global pages `/users*`, `/feature-flags`, `/change-password`, `/changelog`, and for `/` and unknown paths).
  Sections are static captions (`role="group"` + `aria-label`), never toggles: every leaf is always in the DOM, so tests
  and e2e address the links directly; leaf clicks close the mobile drawer. **`hooks/useWorld.ts`** (v2.3.0):
  `WORLD_STORAGE_KEY`, `readStoredWorld()`, `useWorld()` — the world is DERIVED from the route when the page belongs to
  one (a deep link flips the sidebar), else the remembered one; an effect rewrites memory whenever the route names a
  world; a pending explicit switch suppresses that rewrite until the route reaches the chosen world (2.3.2 — React
  Router 7 navigates in a transition, so the old route rendered once against the new choice and wrote it back);
  `switchTo` navigates to the world's home. ONE owner (the shell) passes `world` down. **`components/WorldSwitch.tsx`**
  is a `SegmentedControl` at the sidebar's top; **`components/HomeRedirect.tsx`** at `/` navigates to
  `homeOf(readStoredWorld())`; the brand "Toadie" is a link to the current world's home.
- **The shell header (v1.19.0)** is 48px: brand, the `CommandPalette` trigger, and the `UserMenu` (avatar → identity
  from `GET /users/{id}` under the `["user", id]` key, language, theme as a three-state SegmentedControl, Change
  password, Changelog with the what's-new badge, for an ADMIN the **Telemetry panel** toggle (a check mark and
  `aria-current` while it is on; see `../.claude/docs/web/telemetry-panel.md`), Sign out). The version stamp stays in
  the sidebar footer. **`components/CommandPalette.tsx`** wraps `@mantine/spotlight` (pinned to the core version — keep
  every `@mantine/*` on one version) over a module-level store (`utils/commandPalette.ts`), scoped by `world` (v2.3.0):
  pages and actions per world (Backstage: New catalog file / Import catalog files; Port: New entity → the Entities list,
  Import ontology; an ADMIN's palette also holds a Show/Hide telemetry panel action in the same group, in both worlds,
  found by its keywords too), catalog files by name via `listCatalogFiles` under `["catalogFiles","palette",q]` in
  Backstage, entities by identifier/title via `listEntities` under `["entities","palette",q]` in Port, both debounced ≥2
  chars; placeholder per world via a literal-key `Record<World, ParseKeys>` (`unusedKeys.test.ts`). No `highlightQuery`
  — it splits labels into `<mark>` fragments that role/name locators cannot match.
- **Page chrome (v1.19.0)**: every page is a `Stack gap="md"` on the canvas starting with `components/PageHeader.tsx`
  (`title` → the `order={2}` heading tests locate, `description?`, `backTo?`, right-aligned `actions?` — the ONE place a
  page's primary "New …" button lives — and a `toolbar?` row). No `Container` and no page-wrapping `Paper`; widths come
  from `utils/layout.ts`: full-width data lists (including registry tables), `Box maw={CONTENT_MAX_WIDTH}` for prose
  such as the changelog, `Paper withBorder p="xl" maw={FORM_MAX_WIDTH}` (left-aligned) for the simple field forms and
  the dictionary editors. The one spinner is `components/LoadingBlock.tsx` (`TableLoadingRow` wraps it); `EmptyState`
  takes the Tabler icon COMPONENT and sizes it itself. **`components/ToolbarToggle.tsx`** (2.4.1, extracted verbatim
  from `FilterPanel.tsx`, which now delegates to it) is the one collapsible-section disclosure button — icon, label, a
  circular active-count badge, an optional caller-supplied `extra` badge, and a rotating chevron, with
  `aria-expanded`/`aria-controls` (the latter only while the section is mounted). **`components/CollapsibleHeader.tsx`**
  (2.4.2) is the one collapsible-HEADER renderer built on it: given `title` + an ordered `sections: HeaderSection[]`
  (each `{id, icon, label, open, onOpenChange, count?, extra?, frame: "paper" | "plain", content}`), it renders
  `PageHeader` itself — one `ToolbarToggle` per section on the title row, plus `aside`/`children` — and stacks the OPEN
  sections underneath in the same order (`frame: "paper"` the bordered Filters/Query drawer, `frame: "plain"` a bare
  `Group` for a pills row), rendering no toolbar row at all while every section is collapsed. `FilterPanel`'s own
  Filters toggle stays a direct `ToolbarToggle` consumer (it is not itself a whole header); `EntityGraphToolbar` and
  `CatalogToolbar`'s header mode (below) are `CollapsibleHeader`'s two composers, so a page's own `PageHeader` never has
  to hand-compose that shape.
- **Charts (the telemetry panel's trends are the app's first).**
  - **Applies when:** adding or changing a chart (`@mantine/charts` over recharts).
  - **Requirement:** a chart is a **lazy chunk only** (`lazy(() => import("./XChart"))` behind a `Suspense` with
    `LoadingBlock`; recharts and the charts stylesheet must never enter the entry bundle) and **imports
    `@mantine/charts/styles.layer.css` itself** (the layered file, matching how `main.tsx` loads Mantine's own CSS). **One
    axis, one unit per chart** — a section with two units draws two charts, never a dual axis. A **legend only from two
    lines up**. Colours come from `utils/chartColors.ts` (`CATEGORY_PALETTE`/`lineStyle`: seven Mantine shades in a
    fixed, validated order — 3:1 on every chart surface, adjacent ΔE >= 15, none of the app's semantic
    red/orange/teal/amber; run a new colour through the dataviz skill's `validate_palette.js` first) and **colour is
    never the only carrier of meaning**: each line past the first also wears its own dash pattern, the legend and
    tooltip name every line, and **every chart's numbers are available in a table** behind
    `components/FiguresDisclosure.tsx` (an `aria-expanded`/`aria-controls` button, the body unmounted while closed, the
    table in a named, focusable scroll region). A chart never draws more lines than the palette has colours (the rest
    stay in the table). The chart wrapper carries `role="group"` + an aria label. Dependency: `@mantine/charts` is
    pinned exactly like `@mantine/spotlight` (keep every `@mantine/*` on one version); `recharts` is its peer.
  - **Reference:** `components/TelemetryTrendChart.tsx`, `components/TelemetryTrend.tsx`, `components/FiguresDisclosure.tsx`, `utils/chartColors.ts`.
  - **Enforcement:** `chartColors.test.ts` (contrast, neighbour distance, dash patterns), the `TelemetryTrend*.test.tsx`
    suites (lazy chart, table behind the disclosure, line cap); tests mock `@mantine/charts`; the entry-bundle size is
    read off `npm run build` (the chart chunk is its own `TelemetryTrendChart-*.js` + `.css`).
  - **Exception:** none.
- **Integration clients**: `/integration-clients` is an ADMIN management page in the global
  Administration section. Its create response is the only time an API key is visible; render it
  masked in `RevealablePassword`, remount the reveal for each created client, and clear it if that
  client is revoked or the login family changes. Guard pending mutation completions with
  `sessionBoundary`/`ownsCurrentSession`; show a created key before awaiting any list refresh.
  Long secrets wrap in the shared display and the reveal/copy controls stay reachable on narrow
  screens; an Alert containing it needs a shrinkable body. The list uses the shared paging footer
  and revoked rows have no mutation action. Since 2.15.0 the create form carries a Scope `Select`
  (Read default, Write) beside the name field — Read grants GraphQL + the MCP read tools, Write
  additionally unlocks the MCP entity write tools — and the list shows the immutable per-client
  scope as a Scope column badge; the `integration.scope*` i18n keys hold its labels and hint. Since 2.39.0 the form also offers
  **Rules** (Hammurabi's key, the ADR conformance machine surface only) and, since 2.41.0, **Report** (a conformance runner's key:
  the due-work and result endpoints only — one key per runner), both only while conformance is enabled (the same gate), and the
  badge covers all four stored scopes (see `../.claude/docs/web/conformance.md`). `integration.scopeHint` names all four.

### Responsive data layouts

- **Applies when:** adding or changing a table, hierarchy, query editor, or prose screen.
- **Requirement:** data tables use the available canvas width, including registry tables. Keep
  narrow-screen horizontal scrolling inside `Table.ScrollContainer`, with a minimum width that
  preserves readable columns and reachable row actions. Dynamic entity columns contribute to
  the table minimum width; cell text must wrap or truncate within its column, never overlap its
  neighbour. Keep simple forms and prose left-aligned at their existing readability limits.
  Hierarchy rows wrap identity text and retain accessible actions at deep nesting; extreme
  depth scrolls inside the tree. On narrow screens, query buttons sit below the full-width
  editor. Prose and inline code wrap long tokens; fenced code blocks scroll locally. Fixed
  columns are sized to their content (type-aware preview widths); the Entities list fits a
  1440-wide viewport without horizontal scroll.
- **Reference:** `pages/Entities.tsx`, `pages/Blueprints.tsx`, `pages/EntityHierarchy.tsx`,
  `components/EntityQueryBar.tsx`, and their styles in `theme.module.css`.
- **Enforcement:** `e2e/tests/responsive-layout.spec.ts` checks wide desktop table use, narrow
  viewport containment, populated entity cell boundaries, deep tree actions, and query-editor
  space; normal frontend and E2E gates apply. Review additional populated import/error states
  manually when changing those surfaces; an empty table does not prove responsive behaviour.
- **Exception:** graph canvases intentionally pan/zoom inside their viewport; this does not
  permit horizontal overflow of the document itself. Do not hide document overflow to mask a
  component sizing problem.

## The typed API layer (`src/api/`)

The OpenAPI spec at `server/src/main/resources/openapi/documentation.yaml` is the contract between backend and frontend
— hand-maintained, not auto-generated from routes. Swagger UI is at `http://localhost:8081/openapi` (dev). The layer is
small hand-written modules:

- **`http.ts`** (transport): `authedFetch()` with the **single-flighted silent refresh** — on a 401 it exchanges the
  stored refresh token once (concurrent 401s share one in-flight `/refresh` call) and retries once; a DEFINITIVE
  rejection (no refresh token, or 401/403 from the server) clears the session and signs out, while a TRANSIENT failure
  (network/timeout/5xx/429/malformed body) keeps the session so a later retry can succeed — **never collapse the two**
  (a network blip must not erase a valid session). `ApiError` (status + parsed body; read RFC 7807 fields via the
  `type`/`detail`/`instance` getters, never hand-cast `err.body`), and the two standard wrapper shapes **`jsonRequest<T>()`/`voidRequest()`**
  every ordinary endpoint wrapper uses, plus **`buildQuery()`** — the query-string builder behind the list/graph/export
  wrappers (skips null/undefined/""; `false` and `0` ARE sent, so an omit-when-false param is passed as
  `value || undefined` at the call site). Reach for the raw `authedFetch`/`safeJson` primitives only when a wrapper
  genuinely inspects the Response. Every transport fetch carries `timeoutSignal()` (30 s, feature-detected for
  happy-dom) — a hung request rejects with a `TimeoutError` DOMException instead of pending forever; new `fetch` call
  sites in `api/` must attach it. A caller-supplied `init.signal` COMPOSES with the deadline via `anySignal()` (native
  `AbortSignal.any` where available, else a manual fallback for happy-dom) rather than replacing it — either signal
  aborting the fetch.
- **`session.ts`**: token/roles/userId storage under the `toadie.auth.*` localStorage keys, written by
  `persistSession(LoginResponse)` on login/refresh, and the render-time accessors (`isAdmin()`, `getUserId()`, …) —
  plain reads, no reactive store.
- **`auth.ts`**: login + the MFA exchange, the SSO calls (`../.claude/docs/web/sign-in-and-accounts.md` "Sign in with
  SSO"), self-service password reset, and logout (`logout()` resolves the SSO end-session URL or null — see "Sign out"
  there; it is best-effort — the revoke POST may fail, and ownership-aware (2.3.2): it clears the local session only if
  the login that started it still owns it, so a late completion never wipes a newer sign-in, and `clearSession()` always
  runs, the function never throws).
- The types come from the generated `schema.ts`; a new endpoint's wrapper goes into its feature's module (a new feature
  area gets a new module — never a catch-all file). Avoid heavyweight client generators (Orval/Kiota) — the lightweight
  pairing of `openapi-typescript` (types only) + hand-written fetch is intentional.

`openapi-typescript` is installed with `--legacy-peer-deps` because its declared peer is TS `^5` while the scaffold uses
TS 6; the generated output is compatible. If you re-`npm install` from scratch, use `npm install --legacy-peer-deps`.

The pinned `ajv` 8 development dependency supplies Spectral's runtime peers (`ajv-errors`, `ajv-draft-04`, and
`better-ajv-errors`); legacy peer resolution would otherwise hoist ESLint's incompatible AJV 6. It is deliberately
listed in `knip.json`'s `ignoreDependencies` because the CLI, not application code, consumes it. Keep the clean-install
`lint:api` check when changing these dependencies.

## Error handling

Shared HTTP refresh is scoped to the login that started it. Late responses after sign-out or
another login must not repopulate credentials, retry old mutations, or clear the new session.
A same-family token refresh preserves local work; `sid` decoding is only a client lifecycle
identifier, never authentication validation. Regression expectations live in
`.claude/docs/testing.md`; server authentication and revocation rules are unchanged.

Every auth boundary — explicit sign-out, the transport's definitive refresh rejection, a new login, a cross-tab session
change — clears the shared `QueryClient` through `bindQueryCacheToAuthBoundary` (`auth.tsx`, bound once in `main.tsx`,
2.3.2), so one account's cached private lenses or saved queries can never be served to the next.
Protected-route login restoration carries the complete root-relative internal location
(`pathname + search + hash`) through both password-only and MFA completion; reject protocol-relative
or otherwise non-internal return targets.

**Session revocation (V25):** password, email, and role changes invalidate
all existing sessions of the affected account; logout invalidates every refresh generation
of the current login. Old pre-V25 tokens require sign-in again. The self ChangePassword page
clears tokens and the query cache on its successful 204, shows the localized sign-in-again
toast, navigates to `/login`, and notifies the auth boundary. Failed changes retain the session.
Other revocations use the existing single-flight refresh/definitive-401 handling; do not add
a parallel transport implementation. MFA remains login-scoped.

**Reset links (V26):** `/reset-password` requests a link without changing credentials;
`/reset-password/confirm#token=…` lets the recipient choose/confirm a new password. Both routes
are public even when already signed in. `ConfirmPasswordReset` removes the fragment/query from
history immediately and retains the grant only in component memory (never browser storage).
Reloading the stripped URL requires reopening the email link. No API call happens on GET.
The public `confirmPasswordReset` transport never sends a JWT or attempts session refresh.
Only successful confirmation clears the local session/query cache; it shows a sign-in-again
confirmation, not an authenticated session. Invalid/expired/used links offer another request;
429/network failures allow retry. Shared `passwordFieldsValidation` keeps this and ChangePassword
aligned (10 characters minimum, 71 UTF-8 bytes maximum, matching confirmation). Existing AuthCard,
amber actions, teal confirmations, red inline errors, and EN/PL translations remain authoritative.

- **ErrorBoundary** (`components/ErrorBoundary.tsx`): a page render crash must never white-screen the app.
  `RouteErrorBoundary` wraps the `<Outlet />` inside `AppShell.Main` (header/nav survive; keyed by `location.pathname`,
  so navigating anywhere recovers), and a plain `ErrorBoundary` in `main.tsx` is the last resort for shell crashes.
  Don't add per-page boundaries — the two mounts are the model.
- **Catch-all 404**: `pages/NotFound.tsx` is the LAST `path="*"` child of the Shell route. New routes go above it.
- **Chunk-load recovery**: `main.tsx` listens for `vite:preloadError` (a redeploy 404s the old hashed chunks) and
  reloads once, rate-limited via sessionStorage (`toadie.chunkReloadedAt`, max one reload/minute) so a genuinely missing
  chunk falls through to the ErrorBoundary instead of looping.
- **Query retry policy**: the `QueryClient` in `main.tsx` uses `shouldRetryQuery` (`api/http.ts`) — NEVER retry a 4xx
  (the answer won't change; retrying only delays the error UI) EXCEPT a `429` — the server's read-memory-budget
  contention answer for a whole-workspace read, which clears as the sibling reads finish (`.claude/docs/security.md`
  "Entity read memory budget"; since 2.48.0 the server has already waited up to 3 s for room before it answers, and
  sends `Retry-After: 1`, which the SPA does not read); the per-user bucket on those reads answers `429` too, and can
  outlast the retries — at most two retries for transient failures and 429s. Mutations
  and auth flows never retry.
- **Messages**: never render `error.message` (it's the internal `API <status>` / the browser's "Failed to fetch") — map
  statuses to i18n keys via the shared mappers in `utils/saveError.ts`: `saveErrorMessage(err, t, keys)` for mutations
  (per-status keys + a `failed` fallback) and `loadErrorMessage(err, t)` for list loads. Errors render inline as
  `color="red" variant="light"` Alerts — never as toasts.
- The `@mantine/notifications` host is mounted in `main.tsx` (top-center, autoClose 2500, limit 3 — deliberately not in
  App, so unit tests never mount it). **Success toasts only, with fixed vocabulary only**
  (`showSuccessToast(t("<area>.toast.*"))` in `utils/toast.tsx` — teal, never user-entered values; errors stay inline).

## Shared list-page building blocks (the CatalogFiles.tsx template)

Every list page composes the same ported Lettuce blocks — copy `pages/CatalogFiles.tsx`, don't re-derive:

- **State**: filters in `useStoredState` (persisted under `toadie.viewSettings.<viewKey>.filter.*`, text filters
  debounced 300 ms — the DEBOUNCED value goes into the query key, and actions like the list's Export read the DEBOUNCED
  value too, so a click never operates on a slice the table isn't showing), sort/page/pageSize from
  `usePagedSort(initialSort, filterDeps, { key, sortFields })` with `SORT_FIELDS ... as const`. Every catalog-derived
  query (the list, the identities pool, the Errors report, the graph, the editor's live check) keys under the
  `["catalogFiles", …]` prefix, so one `invalidateQueries(["catalogFiles"])` after any catalog mutation refreshes them
  all.
- **Query**: `useQuery({ queryKey: ["<area>", page, pageSize, sortParam, ...filters], queryFn: list<Area>(...), placeholderData: keepPreviousData })`.
- **Chrome**: `FilterPanel` (collapsed by default, persisted, active-count badge) + `ClearableTextInput` for freetext
  filters (debounced) and dictionary-backed Selects for closed value spaces (`NamespaceFilterSelect` over the namespaces
  dictionary; grouped/searchable Selects over the registries — all undebounced: Select changes are discrete);
  `SortHeader` renders its OWN `Table.Th` (so the sort state lands as `aria-sort` on the header cell — don't wrap it in
  another Th; an optional `secondary` field renders a second, smaller sort button in the same header cell — the Entities
  identifier/title header, 2.8.1); `TableLoadingRow` (`isLoading && !data`) / rows / `EmptyState` (`!isError`) triage in
  the tbody; a `color="red" variant="light"` Alert with `loadErrorMessage` ABOVE the table on error; `PaginationBar`
  below. **The catalog-file filter set is a shared surface**: `hooks/useCatalogFileFilterState.ts` (nine
  per-view-persisted slots, normalized `values` for query keys/params, `deps` for `usePagedSort`, the label→labelValue
  reset) + `components/CatalogFileFilterControls.tsx` (the controls with their option sources and the
  stale-persisted-value appends; the Type Select groups options by kind with kind-PREFIXED option values, since the same
  type may be allowed for several kinds and Mantine needs unique values) — rendered inside `FilterPanel` by the Files
  list, Hierarchy, the Graph page, AND the Errors report, matching the server's identical list/graph/errors filter
  params. **One filter set, two readings, both deliberate**: on the Files list, Hierarchy and Graph the filters select
  which entities are SHOWN (the graph's stored nodes are exactly the list's rows, and an edge is drawn only when both of
  its ends are shown — the Graph may then FOLD what it received client-side: a collapsed node stands in for its hidden
  descendants' relations), while on the Errors report they narrow which files are REPORTED — references there keep
  resolving against the whole workspace, so narrowing a report never manufactures a MISSING finding. **The Kind pills
  live OUTSIDE the panel** (`components/CatalogKindPills.tsx`, caption-less: the group's `aria-label` names it) and are
  a VISIBLE-kinds set, not a filter. `components/CatalogToolbar.tsx` has TWO modes (2.4.2): **row mode** (no `title`,
  Files and Errors) keeps the pills ALWAYS visible — at the END of `FilterPanel`'s header row through its `trailing`
  slot, alongside `FilterPanel` + `LensPicker` aside + a view's secondary controls as `children` on a second row,
  rendered in `PageHeader`'s toolbar slot, byte-identical since v1.20.0; **header mode** (`title` given, Graph and
  Hierarchy) instead renders the page's WHOLE `PageHeader` via `components/CollapsibleHeader.tsx`, folding the pills
  behind a collapsed-by-default **Visibility** toggle (`catalog.visibilityToggle`) whose badge counts hidden kinds plus
  the caller's `hiddenRelationsCount` — so a first visit is one row, and nothing is hidden silently once the badge shows
  a count. **The captioned Port twin (2.4.1, folded the same way since 2.4.2)**: the Entity graph/hierarchy canvases'
  `components/BlueprintPills.tsx` (+ the graph's Relations `Chip.Group`) are the SAME idiom with one deliberate
  divergence — `components/CaptionedChipGroup.tsx` adds a VISIBLE dimmed caption beside the `role="group"`/`aria-label`,
  since these pills sit inside their own Visibility section with nothing else nearby to say what they are (the Backstage
  pills, by contrast, ride the end of a header row/section already full of other controls). Never backport the caption
  onto `CatalogKindPills` — the two groups read differently on purpose. **Relation chips are gray, kind/blueprint pills
  stay amber** (both worlds, since 2.4.2) — kinds/blueprints are the primary lens, relations the secondary, and gray is
  the app's neutral colour (never blue/green). all kinds start ON (`visibleKinds` slot, per-view persisted, junk falls
  back to all-on), all-on sends NO `kind` param, a subset rides the server's any-of `kind` IN param, and NONE on means
  show nothing — the hook's `noKinds` flag disables the page's query and the page renders empty itself (the API cannot
  express match-nothing; `keepPreviousData` would otherwise keep stale rows). The pills never count into the
  FilterPanel's active-filter badge. A new catalog filter extends the hook + controls (and both endpoints), never one
  page. **Kind tiers are a purely VISUAL marker**: `KIND_TIERS`/`kindTier` beside `ENTITY_KINDS`
  (`utils/catalogFileForm.ts` — the fill-in priority: 1 Domain/System/Group, 2 Component/Resource, 3 API, 4 User; the
  lookup folds case because the graph endpoint spells kinds lowercase) rendered by `components/KindTierDot.tsx` — a thin
  wrapper over the shared `components/TierDot.tsx` (2.18.0, also the Port blueprint tiers' marker): an `aria-hidden`
  circled numeral with a native-`title` tooltip (`common.tier.tooltip`), styled by `theme.module.css` `[data-tier]`
  variants — before the kind name on every kind surface (pills, the Files/Hierarchy/Graph/Errors/import kind badges via
  `leftSection`, the registry pages' applies-to badges, and the kind Selects/MultiSelects via the shared
  `renderKindOption`); `aria-hidden` is load-bearing, and so is the numeral being CSS `::before` content rather than a
  DOM text node: tests and e2e locate pills/badges by the bare kind name (getByText exact included), so the dot must
  contribute NO text. Nothing behavioral hangs off tiers. **Lenses ride this surface**: `components/LensPicker.tsx` (one
  shared component, rendered through `FilterPanel`'s `aside` slot — the header row beside the toggle, reachable with the
  panel collapsed) on the Hierarchy, Files, Graph, AND Errors views — a Select over `hooks/useLenses.ts` (query key
  `["lenses"]`, invalidated after every lens mutation) grouped Private/Public (foreign public lenses labeled
  `name — creator`), whose pick bulk-applies the lens payload via the hook's `applyValues` (the one bulk setter — absent
  kind = all pills on); the selection is sticky `useState`, deliberately unpersisted, with a "Modified" badge when the
  current filters diverge (`utils/lensFilters.ts` — the canonicalized values⇄payload mapping + equality); the actions
  Menu holds Save-as (modal: name + visibility radios), and — creator-only — Save changes (overwrites the payload with
  the CURRENT filters), Rename/visibility (keeps the STORED payload), and Delete.
- **The Files table (v1.20.0)** is `layout="fixed"` inside a `Table.ScrollContainer minWidth={760}`: every column but
  Name carries a `SortHeader width`, so Name is the only wide one at 1920 and the table degrades to a horizontal scroll
  under ~760px. The title rides the Name cell as a dimmed line (it was never sortable); **Updated** is `relativeTimeAgo`
  with `formatDateTime` as the native `title` (the `SyncStateText` idiom — `utils/relativeTime.ts` has no date-only
  formatter any more).
- **The quick-view drawer (v1.21.0)** — `components/CatalogFileDrawer.tsx`, mounted once by the Files list and the
  Hierarchy and opened from `CatalogFileOperations`' optional `onQuickView` item ("Quick view", first in the file
  group): a Mantine `Drawer` (right, 520px, a `dialog` named by the KindBadge + name) showing the file's summary, its
  live findings (`useDocumentCheck` → `ReferenceCheckPanel embedded`), and its YAML (`YamlPreviewCard embedded` — the
  `aria-label="YAML preview"` stays unique: no page renders the editor and the drawer together), with
  Export/Overwrite/Sync acting in place (Sync disabled without a source — the drawer knows the source state) and Edit
  handing over to the editor; Delete stays in the row menu beside its confirm. **Addressed by `?file=<id>` — the app's
  first URL-carried view state** (`hooks/useQuickViewParam.ts` over react-router's `useSearchParams`: `open` pushes so
  Back closes, `close` replaces, junk reads as closed), orthogonal to the localStorage `toadie.viewSettings.*` filters:
  a reload restores filters from storage and the drawer from the URL, and a shared link opens for anyone because the
  drawer fetches `GET /files/{id}` itself under the editor's `["catalogFiles", "detail", id]` key (so every catalog
  mutation refreshes it). **Two dialogs**: the drawer is a `dialog`, so a spec that opens a confirm
  (delete/sync/overwrite) while the drawer is open must scope `getByRole("dialog")` by name or close the drawer first.
- **Whole-file operations** live in one place, `components/CatalogFileOperations.tsx` (the Files list AND the Hierarchy
  tree), and are mirrored as buttons on the EDITOR: **Export as YAML** (one file, via `useCatalogDownloads`), **Overwrite
  with YAML**, and **Sync from source**. The Sync item is ALWAYS rendered and merely `disabled` without a source
  reference — vanishing read as "this file can never be synced" rather than "set a source first" — which is why the prop
  is `sync?: {onSync, enabled}`: a caller either knows the file's source state or passes nothing at all (the Hierarchy
  passes nothing, since graph nodes carry no `sourceUrl`). **`components/OverwriteWithYamlModal.tsx`** is the Sync modal
  with the repo fetch swapped for a pasted/picked YAML: same `parseCatalogYaml` + `pickRepoDocument` + `YamlDiffView` +
  confirm shape, but it writes through the ordinary **PUT, never `syncCatalogFile`** (the sync endpoint stamps
  `lastSyncedAt` and the baseline, which would claim the file is in sync with a repo it never touched) and it **passes
  the stored `sourceUrl` back** (PUT is a full replace — omitting it silently unlinks the file from its repo).
  `components/SyncStateText.tsx` renders the No-source/Never-synced/relative-time + Local-changes strip for the list
  column and the editor alike. **Whole-workspace export is API-only** (`GET /api/v1/files/export`): the bottom-bar
  button was removed for saying "Export YAML" without saying what it exported.
- **The editor RE-SEEDS after a whole-file operation** (v1.13.1). Mantine's `form.initialize` is a one-shot latched on a
  ref, and the edit page's guarded-initialize line only ever fires once — so Overwrite/Sync replacing the stored
  document left the fields AND their dirty baseline showing the old one, which meant a later Save wrote the old document
  back over what just landed. Both modals therefore take an optional `onCompleted` fired only on a SUCCESSFUL write
  (`onClose` cannot tell a Cancel from a completion), and the edit page re-seeds with `setInitialValues` → `setValues` →
  `resetDirty` (the Namespaces re-seed-after-save idiom; there is no supported way to re-run `initialize`). Two rules:
  the re-read goes THROUGH `queryClient.fetchQuery` on the page's own detail key, so a failure lands in that query's
  error state and the editor degrades to its load-error branch instead of leaving a live Save over a stale form; and it
  is **callback-driven, never an effect on `data`** — the detail query also refetches in the background (window focus),
  and re-seeding on any data change would discard whatever the user is typing.
- **The Errors report (v1.20.0)** opens with `components/ErrorsSummaryStrip.tsx` — three stat tiles (files checked /
  references checked / errors shown, `data-tile` = the label for tests) and the error-CLASS chips with per-class counts
  from the UNFILTERED report (`countByClass`, the count `aria-hidden` so the chip's name stays the bare class) — and its
  table is grouped PER FILE (`utils/errorGroups.ts` `groupFindingsByFile`, pure so the page stays a renderer): one row
  per file, one compact line per finding (status badge with the static explanation as its native `title`, the field, the
  `Code` reference, and the validator's own message inline for `STRUCTURE_INVALID` only). Deliberately client-side and
  unpaged: rows are bounded by files-with-findings, an order of magnitude fewer than findings. **Windowed above 300 rows
  (2.20.1):** the table then mounts only the rows in view through `hooks/useVirtualRows.ts` (window scroll, measured row
  heights, `<tr>`s stay in flow between two `aria-hidden` `components/VirtualSpacerRow.tsx` rows that stand in for the
  unmounted ones), gains `stickyHeader` (`stickyHeaderOffset={48}`, the shell header) and `layout="fixed"` with explicit
  `Th` widths so columns do not reflow as rows mount; below 300 the table is byte-for-byte the plain one.
  `components/VirtualTableFrame.tsx` swaps `Table.ScrollContainer` for a plain div while windowed (a sticky `thead`
  sticks to its nearest overflow ancestor, and the scroll container is not the page); that div scrolls horizontally
  itself only below 75em, where the header then simply scrolls with the rows. Windowed tables also carry `aria-rowcount`
  (rows + the header row) and `aria-rowindex` (header 1, row `index + 2`) so assistive technology hears the true size;
  none of the three attributes exists at 300 rows or fewer. Mantine puts `data-sticky` on the `thead`, not the table
  root.
- **The colour vocabulary is app-wide, not per-page**: red = hard/blocking (validation errors, destructive confirm
  buttons — delete, sync-overwrite, overwrite-with-YAML — and import rows where nothing stored: INVALID, CONFLICT,
  ERROR), orange = a soft finding that saves through a waiver (Save-anyway, `CREATED_WITH_FINDINGS`,
  `UPDATED_WITH_FINDINGS`, the local-changes badge), teal = success (`CREATED`, `UPDATED`), gray = neutral state (the
  LensPicker's Modified badge, `SOURCE_MISSING` — an optional reference's absence, not a defect; the catalog import's
  `UNCHANGED`, a file that already matched under Replace existing files, like the ontology import's `EXISTS`). The
  Errors report colours its status badges by class through `colorOfStatus` (`utils/errorClasses.ts`): red only for the
  report-only verdicts on rules that are HARD on writes (structure, namespace), orange for the waivable soft classes,
  gray for source. A new status colour goes through that vocabulary, not a page-local pick. The entity **review marker**
  (2.72.0) is the one icon-not-badge entry: a yellow clock = review due, a red clock with an exclamation mark = overdue
  — two SHAPES as well as two colours (`.reviewDue`/`.reviewOverdue` in `theme.module.css`, 3:1 graphic contrast in both
  schemes), never a tier dot (circled numeral) and never the orange findings badge.
- **Two kinds of field problem, two colours (v1.14.0).** Hard client validation BLOCKS the save and stays Mantine's red;
  a live-check FINDING does not block it (it routes through Save-anyway), so it shows ORANGE — the same orange as the
  Save-anyway button, `CREATED_WITH_FINDINGS` rows and the local-changes badge. Painting a finding red would make a
  legitimately saveable file (an imported-with-findings one) look broken. A hard error always wins on a field that has
  both. `utils/fieldFindings.ts` routes the wire finding to its control: `spec.X` → the form path `X` (the form's value
  names mirror the spec names exactly), `metadata.tags` → `tags`, and — the awkward one — labels arrive as the bare
  `metadata.labels` for every row, identified only by `reference`, which is `key` when the KEY is rejected and
  `key=value` when the value is off its closed list, so **split on the first `=`** (a label key cannot contain one).
  Annotations always name a key; a multi-valued ref field emits one finding PER bad entry, and those name the entry in
  the message (single-valued fields don't — the input already shows the value). `utils/findingProps.tsx` returns the
  props to spread **after** `getInputProps` (later props win, and `getInputProps` returns a plain object). Findings are **presentational
  only, never `form.setFieldError`**: Mantine replaces the whole error map on every submit and clears a field's error as
  you type, so a form-state finding would flicker away — and form state must stay the sole province of the rules that
  actually block saving. The check runs ONCE in `CatalogFileEditor` (`hooks/useDocumentCheck.ts`) and feeds both the
  panel and the fields. Both editor pages set `validateInputOnBlur: true`; the registry Selects therefore spread
  `getInputProps` FIRST and override `value`/`onChange` after, or they would receive no `onBlur` and silently skip blur
  validation.
- **The same two colours per PILL (v1.14.1).** On the multi-value controls — the relation `TagsInput`s and the tags
  `MultiSelect`, the only pill-bearing fields that can carry findings — the box tint cannot say WHICH of six entries is
  at fault, so the offending pill is tinted too (`.findingPill`/`.invalidPill` in `theme.module.css`). Mechanism:
  Mantine's **`renderPill`** prop (`components/FindingPill.tsx`, a render-callback factory beside its component like
  `renderKindOption`) — not a `Combobox`+`PillsInput` rewrite and not `nth-child` guessing. It re-renders the pill
  wholesale, which is safe because neither component styles its pills (both pass `classes: {}` to `useStyles`) and
  `Pill` takes size/variant from the surrounding contexts, so an unmarked pill is byte-identical to before; `Pill`'s
  remove button is `color: inherit`, so tinting the text carries the `×`. Matching a finding to a pill is an **exact
  string compare** against `reference` — the server echoes the stored value verbatim (`checkDocument`/`tagFindings`), so
  nothing needs normalizing, and an entry edited since the debounced check answered simply stops matching until the next
  one lands. The verdict itself is the pure `pillVerdict` in `utils/fieldFindings.ts`, and it applies `findingProps`'
  precedence at entry granularity — **the pills follow the field, one class of problem at a time**: while the field
  carries a hard error only grammar-invalid entries are marked (red), otherwise only flagged ones (orange). Red is gated
  on the field's `hardError` rather than on the predicate alone so a half-typed reference does not flash red under
  `validateInputOnBlur`; once validation HAS run, every offending entry lights up, not just the first one the rule's
  message names. Each call site passes its own entry predicate-with-reason — `isValidEntityRef` / `isValidTag`, both
  exported from `utils/catalogFileForm.ts` and shared with the form rules so the grammar has one definition. The
  entry-naming field messages **stay**: the pill says which, the message says why, and colour is never the only carrier.
- **Delete**: `useDeleteConfirm` + `ConfirmDeleteModal` — the hook owns modal state and the success toast, the page owns `invalidateQueries`.
- **A file's NAME is the way into its editor** — `components/CatalogFileNameLink.tsx` (a `RouterLink` `Anchor` over
  `editCatalogFilePath`, accessible name `common.action.editAria` = "Edit {{name}}", which is what tests and e2e locate)
  on the Files list, the Hierarchy tree, the Errors report AND the import result rows (there only when `fileId` is set —
  a dry-run/skipped row stored nothing), so the surfaces cannot drift. A real link, not an onClick: cmd/middle-click
  opens a tab and it takes keyboard focus. The Hierarchy's MISSING placeholders are the deliberate exception —
  `node.fileId` is null there (`fileId != null` ⇔ `status === "STORED"`; `storedNode()` is the only place the server
  sets it), so they stay dimmed italic `Text`, the same test the row's Operations menu applies. The Graph reaches the
  same route through `onNodeClick` instead — a canvas node cannot be an anchor.
- Row action buttons carry interpolated aria-labels (`<area>.editAria` etc.) — unit tests and e2e locate by them; table
  tests query cells by **text**, not `cell` role names. **Row actions (v1.19.0)**: a row with more than two actions
  bundles them under `components/RowActionsMenu.tsx` — an icon-only kebab whose accessible name is
  `common.table.operationsAria` ("Operations for {{name}}"; items are plain `menuitem`s, only one row's menu is open at
  a time, and the e2e `rowOperation`/`deleteUserRow` helpers drive it by that name and the trigger's `aria-controls`) —
  the Files list and the Hierarchy (`CatalogFileOperations`), the Users list, and (2.8.0) the Entities list; the
  Blueprints list (ADMIN only, 2.10.0) also uses it — Edit · Sync from source · Delete — while Export stays a header
  action. Two always-available actions (the registries' `RowEditDelete`) stay visible as neutral `ActionIcon`s with
  tooltips; a per-row `Switch` (Feature flags) is state, not an action.

## Forms (the CreateCatalogFile/EditCatalogFile template)

- Shared vocabulary in `utils/<area>Form.ts`: the `<Area>FormValues` type, length constants mirroring the server's, a
  `<area>FormValidation(t)` factory (rules identical to the server's — keep them in sync), and
  `toRequest`/`fromResponse` mappers. The catalog form is **kind-aware**: `KIND_FIELDS`/`KIND_REQUIRED` mirror the
  server's per-kind tables, every rule no-ops for non-applicable fields (a kind switch leaves no stale errors), and
  `toCatalogFileRequest` strips fields foreign to the submitted kind while keeping Group `children` / User `memberOf`
  present-and-empty. The field composer lives in `components/CatalogFileFormFields.tsx`; its label and annotation
  registry pickers live in `components/CatalogRegistryFieldsets.tsx` and receive findings explicitly. The pages own
  submit/error/navigation. **The five registry-picker hooks**
  (`useLabels`/`useTagCategories`/`useAnnotationKeys`/`useEntityTypes`/`useLenses`) are thin call-throughs into
  `hooks/useRegistryQuery.ts` — one `useQuery` factory over a fixed key/fetcher/items-property-name, so each hook file
  stays a few lines while keeping its own query key and return-shape property name. **Reference pickers**: every ref
  field is an Autocomplete/TagsInput fed by `hooks/useCatalogIdentities.ts` (the pool loop over the list endpoint, 5-min
  cache, refreshed by `["catalogFiles", …]` invalidations) through the pure `utils/refSuggestions.ts` (per-field target
  kinds; every suggestion is the FULL identity `kind:namespace/name` — unambiguous regardless of default kind or current
  namespace). Free text stays legal in the WIDGET (typed short forms still resolve), and the pickers EXCLUDE the current
  identity from their options (an entity may not reference itself). **Resolution is a SOFT concern — the client no
  longer blocks on it**: `catalogFileFormValidation(t)` validates grammar and per-kind rules only, the pages attempt a
  STRICT save, and on a 400 they ask `softRejectionFindings` (`api/catalogFiles.ts` — since v1.31.0 a synchronous read
  of the 400 body's own `findings` member, `CatalogFileInvalidProblem`, the same item shape `POST …/check` reports; no
  round-trip) whether the rejection was soft; findings open the shared `SaveAnywayModal` (Cancel / **Save anyway**,
  which retries the same request with `{ allowInvalid: true }` → the `?allowInvalid=true` query param), while a
  finding-less 400 falls through to the ordinary inline `catalog.validationError` Alert. This one flow covers
  unresolved/wrong-kind/kind-less/self references AND registry findings the client cannot see (legacy or
  imported-with-findings values) — which is what keeps imported-invalid files editable. The editor's live
  `ReferenceCheckPanel` shows the same `/check` findings (references + registry checks) as the advisory surface; its
  findings mean "a strict save will ask for confirmation". **The namespace field is a Select** over the namespaces
  dictionary (`hooks/useNamespaceOptions.ts`, sharing the `["dictionary", "namespaces"]` key with the `/namespaces`
  page; also surfaces `defaultNamespace`, the entry flagged DEFAULT; a stored value no longer in the dictionary is
  appended so it keeps displaying) — catalog writes accept ONLY defined namespaces (server-enforced, strict). Blank
  means the FLAGGED default: the submit path sends it blank (the server resolves authoritatively) while the editor's
  preview/check mapping passes `defaultNamespace` into `toCatalogFileRequest(values, defaultNamespace)` so the YAML
  preview shows the concrete namespace that will be stored; a failed options load shows its own hint while leaving the
  field enabled, and an empty dictionary the `noNamespacesDefined` hint — the sibling pickers' presentation (the server
  is the actual gate). **The labels section is registry-constrained pickers**, not free key/value inputs: each row is
  two Selects fed by `hooks/useLabels.ts` (the `["labels"]` key, shared with the `/labels` page) — the key Select offers
  only ADMIN-registered labels allowed for the document's kind (minus keys other rows hold), the value Select that
  label's closed list; picking a key resets the row's value, a stored-but-no-longer-offered key/value is appended to its
  own row's options so it keeps displaying (the server's strict 400 then names the problem), zero labels for the kind
  disables Add behind a hint, and a failed registry load keeps existing rows rendered. **The annotations section gates
  its KEYS through the registry** (`AnnotationsFieldset`): each row's key is a Select fed by
  `hooks/useAnnotationKeys.ts` (the `["annotationKeys"]` key, shared with the `/annotations` page) offering only
  ADMIN-registered keys allowed for the document's kind (minus keys other rows hold; a stored-but-no-longer-offered key
  is appended to its own row's options), while the VALUE stays a free `TextInput` (values are not registry-checked);
  zero keys for the kind disables Add behind a hint, and a failed registry load keeps existing rows rendered. **The tags
  field is a grouped `MultiSelect`** (`TagsMultiSelect`, fed by `hooks/useTagCategories.ts` — the `["tagCategories"]`
  key, shared with the `/tags` page): options are the tags of ADMIN-defined categories whose kinds include the
  document's kind, grouped under each category's name; stored tags no longer offered are appended under the
  `catalog.staleTagsGroup` group so files keep rendering, zero categories for the kind shows the `noTagsForKind` hint,
  and a failed registry load the `tagOptionsFailed` hint — the field stays rendered either way. **The Type field is a
  registry Select** (`TypeSelect` in `CatalogFileFormFields.tsx`, fed by `hooks/useEntityTypes.ts` — the
  `["entityTypes"]` key, shared with the `/types` page): options are the document's kind's ADMIN-defined type dictionary
  (V15 seeds the well-known Backstage values), a stored value no longer offered is appended so it keeps displaying, a
  kind with no dictionary shows the `noTypesForKind` hint, and a failed load the `typeOptionsFailed` hint; the field is
  clearable exactly when the kind's type is optional (System/Domain). **The Lifecycle field is a registry Select too**
  (`LifecycleSelect`, fed by `hooks/useLifecycleOptions.ts` — the `["dictionary", "lifecycles"]` key, shared with the
  `/lifecycles` page): options are the GLOBAL lifecycles dictionary (V16 seeds the well-known values), stale stored
  values appended, never clearable (every kind rendering it requires it); hints
  `noLifecyclesDefined`/`lifecycleOptionsFailed`.
- Edit prefills via **`form.initialize(...)` guarded by `!form.initialized` during render** — never a `useEffect`.
  Submit is a plain async fn with local `submitting`/`error` state wrapped by `form.onSubmit`; success →
  `invalidateQueries` (list + detail) → `showSuccessToast` → `navigate(list, { replace: true })`; failure →
  `saveErrorMessage` into an inline Alert.
- **Widths**: `Paper withBorder p="xl" maw={FORM_MAX_WIDTH}` under a `PageHeader` (with `backTo` to the list) for simple
  field forms — left-aligned, never a centred `Container` (v1.19.0). The catalog editor is the sanctioned deviation: a
  document screen rendered as a `PageHeader` (title, back link, the whole-file operations as its `actions`, an optional
  `banner`) over a full-width `Grid` — form (`md=7`) beside a sticky live-preview column (`md=5`,
  `components/YamlPreviewCard.tsx` + `ReferenceCheckPanel`, both taking `embedded` for a host that supplies its own
  surface; the column sticks via the theme's `.stickyAside`, offset from the AppShell's own CSS vars). **The form's
  Cancel/Save bar is sticky** (`.stickyActions`, v1.20.0) so a long document never hides its Save, and the eight
  sections are `Fieldset variant="unstyled"` by theme default (`.formSection`/`.formSectionLegend`: flat blocks under a
  small-caps legend on a hairline — fieldset/legend semantics kept, boxes gone). **No tabs and no anchor rail**: a tab
  would hide the field-level finding marks and strand a blocked submit on a hidden tab; a rail would rob the 7/5 grid at 1440.
  Reuse that split for future document editors.
- `utils/catalogYaml.ts` owns catalog-info.yaml rendering (canonical key order, empties omitted, `default` namespace
  implicit; `catalogInfoMultiYaml` joins documents with `---` for the export) + the `downloadYaml` Blob helper —
  client-side by design: even the round-trip kept YAML out of the server (export ships structured documents, import
  receives them). **`utils/catalogImport.ts` is the generator's STRICT mirror** — `parseCatalogYaml` maps a
  multi-document YAML back to `CatalogFileRequest`s with per-document error indexes, rejecting unknown keys by name
  (`apiVersion` is the one accepted-and-ignored key; an ABSENT `metadata.namespace` maps to blank — resolved server-side
  to the flagged default, so an exported literal-`default` file re-imports identically unless an admin flipped the flag
  away from `default`) — when the document shape grows a field, extend generator and parser in the same commit (the
  round-trip property test in `catalogImport.test.ts` catches a one-sided change). The import page
  (`pages/ImportCatalogFiles.tsx`, `/files/import`) posts only cleanly parsed batches and renders the server's per-row
  report — the **Check** button runs the same batch through `POST /files/import/check` (the dry-run: identical rows as
  PREDICTIONS, "Would be created" labels via the `catalog.import.checkStatus.*` keys, no invalidation — nothing stored);
  import always waives the soft checks, so soft-flawed documents STORE as orange `CREATED_WITH_FINDINGS` rows (message =
  the findings; both created statuses count into the summary), and only structural/namespace failures surface as INVALID
  rows, not parse errors. Its fetch-from-URL field goes through `utils/sourceUrl.ts#normalizeSourceUrl` (2.9.0 — GitHub
  `/blob/` and GitLab `/-/blob/` browser links rewritten to their raw form; moved out of this file so the Ontology
  import page's own fetch field can share it) before the server-side `POST /files/fetch` (SSRF-guarded; the guard's
  uniform 400 maps to the fixed public-https message).

## Guided tutorials

**Account menu → Tutorials** opens a library grouped by Backstage, Port, and available
administration pages. The quick app tour covers both worlds, navigation, command search, and
the account menu while staying on the current page. The question mark to the left of Search
(`TutorialButton`) opens the current guide where available and the tutorial library elsewhere.
Picking a feature from the library opens its landing page before the guide starts. Every guide
starts on demand and can be replayed. Walk through with Back and Next, or exit with Done, the close button, or
Escape. Exiting returns keyboard focus to the launcher when it is still mounted.

The authenticated `TutorialProvider` uses `sectionsFor` so the library and contextual launcher share
the sidebar's administrator and deployment-feature gates. `tutorials/definitions.ts` describes
the app tour and the feature steps keyed by their real landing routes. Add a guide when adding
a navigation leaf, and update the English and Polish `tutorials.json` resources together.
`TutorialRunner` loads React Joyride only when a guide starts. Use stable `data-tour` anchors on
page chrome and controls. Center explanations of result tables, record actions, and other
data-dependent UI so the guide works on a fresh installation. Set `illustration` on a step to
show a localized example from `TutorialIllustration`. Diagrams use sample values and fit
inside the walkthrough on narrow screens. On phones the app tour opens the sidebar to highlight
the world switch and navigation. A feature guide waits briefly for the
destination page heading and centers any stop whose anchor is absent or out of view. A route
change closes the guide unless it is the launch navigation to the feature's landing page. Each
launch starts at step one.

The spotlight blocks pointer interaction with its target. Steps describe the interface and use
the ordinary landing routes. `tutorials/definitions.test.ts` pins navigation coverage and translation
keys. The [browser journey](../e2e/scenarios/tutorials.md) covers both header entry points,
cross-world navigation, replay, focus, the read-only request contract, and the matrix diagram in Polish.

## Internationalization (i18n)

The SPA is **N-language by architecture** via react-i18next (`src/i18n.ts`); the shipped bundles are English (THE
default and fallback everywhere) and Polish. All user-facing strings go through `const { t } = useTranslation()` /
`<Trans>` — **no hardcoded UI text**. Conventions:

- **Resources** live in `src/locales/{en,pl}/<area>.json`, one file per area (`annotations`, `appShell`, `auth`,
  `blueprints`, `catalog`, `changelog`, `common`, `entities`, `entityBulk`, `entityErrors`, `entityGraph`,
  `entityHierarchy`, `entityQueries`, `entityQuery`, `errors`, `graph`, `hierarchies`, `hierarchy`, `integration`,
  `labels`, `lenses`, `lifecycles`, `namespaces`, `ontology`, `sync`, `tags`, `telemetry`, `tutorials`, `types`, `users`
  today); `i18n.ts` merges them into a single `translation` namespace, so keys read `area.key` (e.g.
  `t("auth.signIn")`). Only EN is statically imported — its typed `en` tree is the key canon AND the runtime fallback;
  every other language is auto-discovered from `locales/<lang>/` via `import.meta.glob`. Bundles are eager on purpose;
  move non-EN to lazy loading when a 3rd language ships or a bundle grows large. **`sync` (2.13.1)** is the one
  cross-cutting area born from three near-identical twins: the catalog file/entity/blueprint source-sync modals shared
  14 byte-identical EN+PL strings (`sync.action`, `sync.confirm`, …) that moved here from
  `catalog.sync.*`/`entities.sync.*`/`blueprints.sync.*`; a key moves to a shared area ONLY when its value is identical,
  EN and PL both, in every area that carries it — a plausible-looking twin that differs even by one word
  (`catalog.sync.inSync`'s "repo" vs the other two's "source") stays put, verified with a script rather than trusted by
  eye.
- **Keys are typed**: `src/i18next.d.ts` augments i18next's `CustomTypeOptions` with `typeof en` from `i18n.ts` (the
  `@public`-tagged export — knip can't trace the d.ts consumer), so every `t()` call and `i18nKey` is compile-checked
  against the EN tree — a typo or removed key fails `tsc`/`npm run build`. Fields holding a key are typed `ParseKeys`
  (from `i18next`), never `string` (the `NavLeaf` `label` pattern in `utils/navigation.ts`); functions taking a
  translator take `TFunction`, never a hand-written `(key: string) => string`.
- **`common.*` is the shared source**: actions, field labels, shared vocabulary. Reuse it instead of duplicating; build
  Mantine `Select` option labels from `t()` at render so they translate.
- **Keep key parity vs EN for every shipped language** — a shipped bundle is all-or-nothing: every English key must
  exist in each `locales/<lang>/` (language-specific plural variants are expected), enforced by `locales/parity.test.ts`
  (auto-discovers language folders; also pins folders == `SUPPORTED_LANGUAGES`). Use i18next interpolation (`{{name}}`)
  and plural keys rather than string concatenation.
- **Adding a language** = a complete `locales/<lang>/` folder (every area file, parity-gated) + one code in
  `SUPPORTED_LANGUAGES` (`i18n.ts`) + one `NATIVE_LANGUAGE_NAMES` line — the Record type and the parity test each fail
  loudly on a missed step. Server-side, the `LocalizedText(en, pl)` constructor arity is the parity gate for email texts
  (a new language means a new parameter — every email text becomes a compile error until translated), and
  `dictionaries/Languages.kt` mirrors `SUPPORTED_LANGUAGES`.
- **Vocabulary**: mutation toast sub-keys are `created`/`saved`/`deleted` — `saved` is the norm for a successful PUT
  (never `updated`); delete-confirm areas carry a `deleteTitle` (the modal title, always ending in "?") + `deleteBody`
  (the specific, usually interpolated confirmation sentence) pair, never `deleteModalTitle`.
- **Polish voice convention** (inherited from Lettuce): inclusive slash forms, active/direct voice, same tense and
  meaning as the English; spell out irregular feminines in full. No impersonal/passive dodges.
- The language switcher is the Language section of `components/UserMenu.tsx` (the header account menu, v1.19.0) —
  `Menu.Item`s of NATIVE language names (`NATIVE_LANGUAGE_NAMES`, deliberate constants: readable before switching, and
  `Intl.DisplayNames` yields lowercase forms); choice persists in `localStorage` (`toadie.lang`) and updates
  `<html lang>` (the `languageChanged` hook in `i18n.ts`). **The user language is ONE synced property since V18**: the
  switcher also fire-and-forget saves it server-side (`setUserLanguage` — it drives every email sent to the user), and
  `persistSession` applies the login/refresh response's `language` to the UI — signing in restores the user's language
  on any device, and an admin change propagates at the ≤15-min silent refresh. Emails render in the RECIPIENT'S stored
  language (`LocalizedText(en, pl)` in `infra/mail/`, EN fallback).
- **Tests render English**: `src/test/setup.ts` imports `../i18n` and forces `en`, so text-based assertions match the EN resources.

## Theming

Loading states are accessible UI too: `LoadingBlock` gives the Mantine spinner `role="status"`
with its localized name. Mantine's default oval is a plain span, where `aria-label` alone is
prohibited. Keep the held-request Errors accessibility regression; do not hide this defect by
waiting for spinners to disappear before every scan.

**The design language is theme-owned** (Lettuce's "clean enterprise SaaS" posture) — `src/theme.ts` + `src/theme.module.css` are the single source:

- The brand is the 10-stop **`toadie` amber tuple** (warm amber/brown toad scale) with
  `primaryShade: { light: 7, dark: 8 }` — deep, calm CTAs — and `autoContrast: true`. **Restrained since v1.19.0**: the
  amber marks only primary CTAs, the active nav item (a light tint + a 3px accent bar) and focus. Everything else is
  neutral BY THEME DEFAULT — `Anchor` is text-coloured with a hover underline, `Chip` is `variant="light"`, `Badge` is
  `variant="light"`, `ActionIcon` is `variant="subtle" color="gray"` (destructive ones pass `color="red"`), `Menu` is
  bottom-end in a portal, tables are `verticalSpacing="xs"` (≈40px rows). Pages never pass those props back. **`components/KindBadge.tsx`
  is THE kind surface**: one neutral gray tint (`.kindBadge`, sentence case) with the tier dot as the only coloured
  element, `status="MISSING"` = a red outline — every list, tree, report, import row, registry cell and graph node
  renders it, never a hand-coloured Badge. Teal stays the SUCCESS colour (an in-sync badge, a reset-sent alert), never a
  kind or role marker; the ADMIN role badge is `variant="outline" color="gray"`. **Never reintroduce `color="blue"`
  actions**, and never stock `green` (which would impersonate a brand color).
- `theme.module.css` is scheme-aware **via `light-dark()`** throughout (tables card-framed on a quiet tinted canvas,
  white header/navbar surfaces, hairline borders) — new surface styling follows that pattern, not
  `[data-mantine-color-scheme]` selectors. Every `Table` inherits the card frame + hoverable rows + neutral compact
  header from the theme's `Table.extend` — don't add per-table frames. **Every data table's root is
  `components/DataTable.tsx`** (Mantine's `Table` with a REQUIRED `label` → `aria-label`, fed by the page's own heading
  key; `Table.Thead`/`Tr`/… still come from Mantine); `src/test/tableNames.test.tsx` fails on a bare `<Table>` root, and
  each table page's test asserts `getByRole("table", { name })`.
- **Close buttons are named by the theme** (2.91.1): Mantine's × has no accessible name, so `theme.ts` gives every `Modal`,
  `Drawer`, toast and `Alert` one the translated Close through function `defaultProps`; never pass `closeButtonProps` or
  `closeButtonLabel` for that. A dialog with a footer Close then has TWO buttons of that name, × first: unit tests use
  `footerClose` (`src/test/render.tsx`), e2e `.last()`. Pinned by `src/test/closeButtons.test.tsx` and an axe scan.
- Soft diffuse `shadows` scale; tightened heading sizes (pages title themselves with `order={2}`).
- Inter is bundled (`@fontsource-variable/inter`, imported in `main.tsx`) so it loads same-origin and satisfies the CSP
  `font-src 'self'`; the system stack is the fallback.
- The logo SVGs (`public/logo-*.svg`, rendered by `components/BrandLogo.tsx`) are the brand mark. Restyle rule: keep
  aria-labels, roles, and real semantic elements stable — e2e and unit tests locate by role/name.

## Changelog & app versioning

The user-facing changelog is a **build-time artifact** — no DB, no API, changes only with a deploy.
`src/changelog/entries.ts` holds `ChangelogEntry` rows (`version`, `date` `YYYY-MM-DD`, `en`/`pl` **markdown** bodies),
newest first; the app's only human-readable version is `APP_VERSION` in **`src/changelog/version.ts`** — its own tiny
module so the shell's eager imports (VersionStamp, the what's-new dot) never pull the bilingual entries into the main
bundle (the entries ride the lazy Changelog chunk only). **A release = the new entry at the top of entries.ts + the bump
of that one literal** (the Gradle `1.0.0-SNAPSHOT` is unrelated); `entries.test.ts` pins
`CHANGELOG[0].version === APP_VERSION`, so forgetting either half fails the suite. Release convention:

- Write both language bodies by hand (or LLM) — never derive them from commit messages. Bodies are *content*, so they
  live in the data file, not `locales/`; the PL body follows the Polish voice conventions (inclusive slash forms, active
  voice).
- Keep dates descending (same-day releases are fine — newest stays on top), versions unique, and both bodies non-empty —
  pinned by `src/changelog/entries.test.ts`.
- Keep phrases that tests assert on in plain text runs: markdown formatting splits text nodes, and testing-library's `getByText` matches direct text nodes only.

Rendering & UI wiring:

- `pages/Changelog.tsx` (`/changelog`, authenticated, lazy) renders the entries as a Mantine `Timeline` with
  `MarkdownView` bodies in the viewer's language, and calls `markChangelogSeen()` on mount. **Bodies are authored EN+PL
  only, by policy** — a new shipped UI language does NOT add changelog fields; non-authored languages read the English
  body (`AUTHORED_LANGUAGES` in the page). `components/MarkdownView.tsx` (Typography + react-markdown +
  remark-gfm/gemoji, all lazy-chunk-only deps) is the one markdown renderer — reuse it for future markdown content.
- `components/VersionStamp.tsx` shows `v<APP_VERSION> · <sha> · <time>`; its optional `to` prop renders it as a router
  link — the navbar footer instance links to `/changelog` (no dot on it any more), the Login/AuthCard instance
  deliberately stays plain (the route is behind auth). The "Changelog" entry is an `ACCOUNT_NAV` leaf rendered by the
  `UserMenu` and the command palette, not a sidebar item.
- The **"what's new" dot** is a red Mantine `Indicator` around the header `UserMenu` trigger (v1.19.0 — it carries the
  `title="What's new"` e2e locates; the Changelog menu item shows a text badge instead of a second title, which would
  trip strict-mode locators while the menu is open), shown while localStorage `toadie.changelog` (`{seenVersion}`)
  differs from `APP_VERSION`. It's driven by `hooks/useChangelogSeen.ts` via `useSyncExternalStore` over a module-level
  listener set — do **not** replace that with a plain localStorage read in state: the shell renders before the page's
  mark-seen effect, so the dot would only clear on the next navigation. The seen-state is device-level (survives logout,
  like `toadie.lang`) and hand-rolls its guarded read/write, not `useStoredState` (that hook owns the
  `toadie.viewSettings.*` namespace).
- Tests: `pages/Changelog.test.tsx`, `changelog/entries.test.ts`, the dot/nav cases in `App.test.tsx`, the link/prefix
  cases in `components/VersionStamp.test.tsx`, and the e2e `changelog.spec.ts` (device-local state only — owns nothing
  server-side).

## Not yet ported from Lettuce (port, don't reinvent)

When a feature needs one of these, port Lettuce's `web/` implementation and its `web/CLAUDE.md` section wholesale:

- The `safeBackParam` open-redirect guard for any future `?back=` param. (Lettuce's link builders arrived with the
  `/files` rename: `utils/catalogFileLinks.ts` is the ONE place the route family is spelled out — never hand-assemble a
  catalog URL, and give the next multi-surface screen its own `utils/*Links.ts`.)
