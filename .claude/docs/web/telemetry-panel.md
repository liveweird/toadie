# The telemetry panel (`web/`)

Part of the frontend guide; the rules every page shares are in [`web/CLAUDE.md`](../../../web/CLAUDE.md).

## Telemetry panel (`components/TelemetryPanel.tsx`)

The ADMIN-only, hideable panel showing Toadie's own vital signs (the server side: `.claude/docs/observability.md`
"Telemetry"; the wire: `GET /api/v1/telemetry/current` and `/history`, `api/telemetry.ts`). A port of Flow's panel;
Workspace and Pressure are Toadie's own sections.

- **The aside.** `App.tsx` `Shell` gives `AppShell`
  `aside={{ width: 420, breakpoint: "lg", collapsed: { desktop: !showPanel, mobile: !showPanel } }}` — beside the
  content from 1200 px up, and below it covering the page edge to edge (a pushed 420 px next to the 240 px navbar left a
  sliver). The panel renders in **both worlds** (it is shell chrome, not a nav leaf) as
  `<AppShell.Aside aria-label={t("telemetry.title")}>` wrapping its OWN `ErrorBoundary`
  (`fallback={<TelemetryPanelCrash onClose=… />}` — the open flag survives a reload, so a render crash would otherwise
  loop; `ErrorBoundary` gained the optional `fallback` prop) and a `Suspense` around the **lazy** `TelemetryPanel`
  chunk. `showPanel = isAdmin() && useTelemetryPanelOpen()`: a stored `true` never shows anything to a non-admin and
  requests nothing.
- **The toggle** is `hooks/useTelemetryPanel.ts` — `useSyncExternalStore` over `readStoredJson("telemetry.panelOpen")`
  (device key `toadie.viewSettings.telemetry.panelOpen`, default closed) with a module-level listener set (the
  `useChangelogSeen` idiom), three writers through `setTelemetryPanelOpen`: the `UserMenu` ADMIN-only item, the
  ADMIN-only palette action, and the panel's own close X. Closing moves focus to `#main-content`.
- **Queries.** One `useQuery(["telemetry","current"])` with `refetchInterval` 60 s,
  `refetchIntervalInBackground: false`, `staleTime` 30 s (the panel is mounted only while open, so the poll stops with
  it); a failed first load is a red `Alert` (`loadErrorMessage`, never `error.message` — `TelemetryLoadError`), a failed
  refresh over existing figures keeps them under a titled "may be out of date" Alert, an orange `Alert` per stale
  process. Each section's trend is its own `useQuery(["telemetry","history",group,range])` (`staleTime` 5 min,
  `placeholderData: keepPreviousData` shown dimmed with `aria-busy`, **`enabled: active`** — only an expanded section
  requests its history). Keep the `["telemetry", …]` prefix: no mutation invalidates it, and the auth-boundary cache
  clear already empties it.
- **The panel** — header (h2 title, "Sampled at …" with `formatDateTime(ts, i18n.language)`, the close `ActionIcon`, a
  24 h / 7 days / 90 days `SegmentedControl`) and an `Accordion multiple order={3}` of **Memory · Workspace · Pressure ·
  Requests · JVM**. The range (`telemetry.range`) and the expanded sections (`telemetry.sections`, default `["memory"]`)
  are `useStoredState` with `isOneOf`/a list validator, so corrupt stored state falls back. A section body renders once
  opened (`opened` set) so it can finish its close transition; its history runs only while `active`. Labels go through
  literal `Record<…, ParseKeys>` maps (`SECTION_LABELS`, `RANGE_LABELS`, and `utils/telemetryNames.ts` for the server's
  table-group and table names — an unknown name reads as itself), never template keys (`unusedKeys.test.ts`).
  - **Memory**: per process the container limit (or "No limit"), working set, the share of the limit with a TEXT badge
    ("High" from 80 % orange, "Critical" from 90 % red — never colour alone), container peak, heap, old-gen peak,
    non-heap, direct, RSS; trend = the share of the limit when a limit is known, else bytes, else the heap.
  - **Workspace**: the database and per-group sizes, the row counts, "measured at"; **two** trend sets from ONE
    `group=workspace` request (bytes: database + groups; counts: the counted tables), each with its own chart and table.
  - **Pressure**: per process "n of N" rows against `current.limits` (read memory budget in use / interval peak / the
    shared workspace's part of it (2.49.0, `ledgerSharedBytes`) / refusals, entity queries, jq quarantined / busy /
    waiting, outbound fetches, integration — "Integration API off" when disabled), a red badge on any refusal count
    above zero, orange on jq quarantined; trend = the three refusal series (the gauge peaks sit in the table, the shared
    workspace's peak right after the read budget peak).
  - **Requests**: the window note (counts window and `percentileWindowSeconds`), a table of `*` plus the heavy routes —
    count, p50, p95, a red 5xx and an orange 429 badge — in `TelemetryScrollRegion` (a native `Table.ScrollContainer`
    that is itself a named, `tabIndex={0}` `role="group"`: axe `scrollable-region-focusable`); trend = p50/p95 of `*`.
  - **JVM**: CPU, threads, GC of the last interval, the connection pool "n of `poolMaxSize`"; trend = CPU.
- **The trend** (`TelemetryTrend.tsx`): the section passes `sets(series, t) → TrendSet[]` (the pure column builders in
  `utils/telemetryTrend.ts`: `memoryColumns`, `workspaceSets`, `pressureColumns`, `requestsColumns`, `jvmColumns`,
  `oneSet`, `trendTimes`, `chartRows`); each set is one lazy `TelemetryTrendChart` (a `LineChart`, `h=180`, no dots,
  gaps for missing buckets, ticks and the tooltip stamp in the viewer's language and local time via
  `Intl.DateTimeFormat`, X dataKey the bucket start) plus its figures table behind `FiguresDisclosure`. Notes: "History
  starts <date>" when `historyFrom > from`, "More lines matched than are listed" when `truncated`. See "Charts" above
  for the chart rules.
- **Formatting** (`utils/telemetryFormat.ts`): deterministic and language-neutral symbols (binary B/KB/MB/GB so the
  compose `mem_limit: 512m` reads "512 MB", ms/s/min/h/d, counts with a no-break space between thousands,
  `memoryLevel`); "n of N" is `usageOf` in `utils/telemetryNames.ts`.
- **Tests**: co-located; `src/test/telemetryFixtures.ts` holds the shared `current`/`history` answers;
  `vi.mock("@mantine/charts")` everywhere; the panel's test rules (the chart mock, the Collapse double-mount set-of-URLs
  comparison, the e2e wait) live in `.claude/docs/testing.md` "Telemetry". `App.test.tsx` pins the aside (admin opens it
  from the menu, closes it and focus returns to the page; a stored flag never shows it to a regular user; the crash
  fallback), `UserMenu.test.tsx`, `CommandPalette.test.tsx`, `ErrorBoundary.test.tsx` (`fallback`) their parts; the e2e
  spec is `e2e/tests/telemetry.spec.ts`.
