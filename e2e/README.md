# E2E (Playwright, blackbox)

Browser end-to-end tests that treat the app as a **blackbox**: they drive a real Chromium against
the whole stack (SPA + server + Flyway + Postgres) served single-origin at `http://localhost:8081`
by `docker compose`. This package is fully isolated from `web/` — it imports none of the app source
and only speaks HTTP/DOM.

## Run

```bash
cd e2e
npm install
npm run install:browsers      # one-time: download Chromium
npm test                      # brings the stack up (docker compose), runs specs, tears it down
npm run test:headed           # headed browser — real Chromium window, helps visualize failures
npm run test:ui               # Playwright Inspector UI mode for debugging
```

- `global-setup.ts` starts `docker compose up -d --build` and waits for `:8081` — **unless a stack
  is already running there**, which it reuses (fast local iteration: keep `docker compose up` or a
  local `WEB_STATIC_DIR=… ./gradlew :server:run` going and just run `npm test`).
  `global-teardown.ts` only runs `docker compose down` if setup started the stack — the
  postgres volume is deliberately kept, so the local database (your own demo files included)
  survives e2e runs; `docker compose down -v` manually when you want a pristine one.
- Requires Docker. Override the target with `E2E_BASE_URL`. (8081, not 8080 — probing 8080 could
  happily "reuse" a running Lettuce.)

Two Docker-free static gates ride every spec change — run both before merging, like the web
package's lint/knip:

```bash
npm run typecheck             # tsc --noEmit — Playwright only TRANSPILES TS, it never checks it
npm run check:scenarios       # spec ↔ scenario ↔ coverage-map parity
```

`check:scenarios` enforces the same-commit rule below mechanically: every spec has a scenario
file and a coverage-map bullet below (both directions, orphan files/bullets included), and every
spec's `test()` titles equal its scenario's `## Scenario:` headings verbatim; `accessibility.spec.ts`
is its one registered skip from the title-parity check — the parameterized-title carve-out in
[`scenarios/README.md`](scenarios/README.md).

## Automatic CI

The reusable `.github/workflows/e2e.yml` runs from the push/PR/merge-queue
quality workflow and can still be dispatched manually. It owns the explicit `toadie-ci`
Compose project on a fresh hosted runner, waits for API readiness and Mailpit, runs static
checks and journeys, retains diagnostics, and always removes only that disposable project's
containers/network/volume. Never move it to a shared self-hosted Docker daemon. Local
setup/teardown behavior above is unchanged.

With `CI` set, `failOnFlakyTests` means a passing retry still fails the gate. Missing Mailpit
fails reset/MFA journeys rather than skipping them; local log-only development may still skip
those two mail-dependent journeys. The workflow also starts the stack with the SSO overlay
(`-f docker-compose.yaml -f e2e/compose.sso.yaml`, a Node stub OpenID Connect provider on
`127.0.0.1:18090` with SSO switched on for the app) and waits for the stub; `sso.spec.ts` fails in CI
without it and skips locally on a stack without SSO. The overlay is e2e/CI only (see its header for
the path and port rules); to run the journeys locally, bring a disposable project up with it as
shown in `.claude/skills/run-stack/SKILL.md` "Enable Okta SSO". The stub remembers a signed-in
identity (session cookie) and Toadie's sign-out ends it through its `/logout`, which accepts only
the registered post-logout redirect URI: a stack on other ports sets `SSO_POST_LOGOUT_REDIRECT_URI`
(e.g. `http://localhost:18081/login`) beside `SSO_REDIRECT_URI`.

For a separate local verification stack, set both `E2E_BASE_URL` (the SPA/API origin) and
`E2E_MAILPIT_URL` (the matching catcher, default `http://localhost:8026`). Its `MAIL_APP_URL`
must match `E2E_BASE_URL` so the email journey stays on that isolated stack. Use a distinct
Compose project, container names, ports, and database volume; never reuse the user's volume.

## Seeded GraphQL deployment smoke test

```bash
cd e2e
npm run test:smoke
npm run smoke:graphql -- compose
npm run smoke:graphql -- kubernetes --context orbstack
```

The smoke runner builds the current checkout and creates its own randomly named deployment and
PostgreSQL volume. It never accepts an existing application URL, project, or namespace. Compose
uses loopback ports chosen at runtime. The Kubernetes target is explicitly limited to OrbStack,
whose cluster shares Docker's local image store; it uses two production-mode app replicas in a
new namespace. Requirements: Node 26, Docker/Compose, bash, curl, jq; Kubernetes also needs kubectl
and the running OrbStack cluster.

It loads the existing Port sample with the normal loaders (fifteen blueprints, 76 entities),
compares REST and GraphQL values including computed properties and ownership, checks the SDL and
ontology findings, and verifies that writes and revocation are visible across replicas. It
restarts the app without reseeding and repeats the persistence checks. Only resources created
by this run are cleaned up, including its disposable database, on success or failure. Interrupted
runs attempt the same cleanup; an uncatchable process/host termination may need manual cleanup
of the exact run name printed at startup.

The Compose target runs in the reusable E2E workflow and contributes to **Quality gate**.
Kubernetes remains an explicit local check; this test does not certify external ingress/TLS or
multi-replica MFA/throttling support. Browser journeys and their scenario map remain separate.

## PostgreSQL recovery drill

`npm run drill:backup-restore` creates two disposable PostgreSQL 18 volumes, backs up a
synthetic source database, restores into the second volume, compares fingerprints, and cleans
up its own Compose project. It never connects to the development database. `npm run test:smoke`
also runs the drill's isolation and interruption tests, but does not run the live Docker drill.
See [`k8s/BACKUP-RESTORE.md`](../k8s/BACKUP-RESTORE.md) for sizing and real backup/recovery steps.

## Capacity probe

```bash
cd e2e
npm run probe:capacity -- --entities 1000 --files 1000 --concurrency 1,2,3,5,10
```

The probe answers "what do the whole-workspace reads cost at this size?". It builds the current
checkout, starts its **own disposable Compose project** (random `toadie-cap-*` name, loopback
port chosen at runtime, its own database volume), loads the fifteen sample blueprints without
source references, and replicates the Port entity sample and the Backstage catalog sample up to
`--entities` / `--files` (whole replicas, so the reached counts are slightly under the request;
the server's entity caps of 2,000 per blueprint and 10,000 total stop it, and the report says
so). Domains, environments, clusters, the two tribes (and Backstage Groups, Users, Domains) are
shared; squads and users are copied once per five replicas; everything else per replica with its
references remapped. It then fires K simultaneous GETs of `/api/v1/entities/graph`,
`/entities/errors`, `/files/graph`, `/files/errors` and `/files/export` for every K in
`--concurrency` (default `1,2,3,5,10`).

It is **disposable-only**: there is no option to point it at an existing URL, project, or
volume, and it never touches the long-lived `toadie` Compose project. The project, its volume
and its image are removed at the end, on success or failure. `--keep` leaves the stack up after
a successful run and prints the exact `docker compose -p <id> down -v` command to remove it.
Requirements as for the GraphQL smoke (Node 26, Docker/Compose, bash, curl, jq); on OrbStack,
export `DOCKER_HOST=unix://$HOME/.orbstack/run/docker.sock`. The password is the demo stack's
default, passed through the environment of the loader and never printed.

The output is markdown: one table row per endpoint and concurrency (status histogram such as
`200x8, 429x2`, p50 and max latency over that round's requests, payload KiB of the largest `200`
body), then the app's java `VmRSS`/`VmHWM` before and after the reads and the container's restart
count (flagged when OOM-killed) and the number of app-log lines naming an `OutOfMemoryError` /
`OutOfDirectMemoryError`. One round per cell, so treat small differences as noise.

To compare runtime settings without rebuilding code, add `--app-env KEY=VALUE` (repeatable) —
it sets that variable on the probe's OWN app container only (the report lists the keys, never
the values), e.g. `--app-env MALLOC_ARENA_MAX=4 --app-env 'JAVA_OPTS=-XX:MaxDirectMemorySize=64m'`.
Run configurations back to back, one probe at a time, and repeat one to see the noise. Since 2.49.0,
`--app-env ENTITY_SHARED_WORKSPACE=false` runs the whole-workspace reads on the unshared 2.48.0 path,
so the same probe against `true` (the default) compares the shared workspace with per-request reads;
the telemetry's `ledgerSharedBytes` (the report's "Shared workspace peak" column) is the
generation's part of the ledger. Likewise, since 2.60.0, `--app-env ENTITY_NARROW_READS=false` runs the entity list page and single read on the
2.59.0 whole-blueprint path (and, since 2.69.0, an entity write on the 2.68.0 one: whole-target loads and three separate caps statements), so
the same probe against `true` (the default) is the A/B of the narrowed read and write.
`npm run test:smoke` covers the pure replication and report modules; the live run is manual and
adds no Playwright scenario.

### Ontology ladder (`probe:ontology`)

```bash
cd e2e
npm run probe:ontology -- --print-plan --rungs 1000,2500,5000,7500,10000   # no Docker: rung table, bytes, digest
export DOCKER_HOST=unix://$HOME/.orbstack/run/docker.sock                  # OrbStack
npm run probe:ontology -- --rungs 1000 --phases ''                         # the S2 smoke: import + drift only
```

The capacity question for the Port ontology ("how many blueprints, entities and relations can it
hold, and where does it hurt?") is answered by a second entry point beside `probe:capacity`. It
grows **one** owned stack through the rungs with a seeded, realistic organisation instead of
replicating the sample uniformly. The generator (`org.mjs`, `org-plan.mjs`, `org-support.mjs`,
`random.mjs`) reads the fifteen sample blueprints at run time and builds services, systems,
domains, products, a three-level team tree, users, environments, clusters, resources, datasets,
libraries, APIs, workloads and both adoption kinds, with heavy-tailed `consumes_apis` and
`depends_on`, domain locality, preferential attachment, a few mutual dependencies, regulatory
flags that follow the domain, and three payload profiles (`--profile lean|typical|rich`, about
330 / 520 / 1,150 bytes per entity). Every ratio lives in one overridable file (`--shape file.json`,
merged over `DEFAULT_SHAPE` in `org-plan.mjs`; an unknown key is refused). The same seed gives the
same documents byte for byte (the digest is printed and written to the manifest); a rung is a prefix
of the ladder, so every rung is a valid smaller organisation, and the caps (2,000 per blueprint,
10,000 total less 50 slots kept for the write probes) hold on every rung.

What one rung does (the measuring phases are modules in `phase-*.mjs`; `backend`, `writes`, `query` and `browser` are described below):
dry-run the wave's first batch with `/import/check`, import the wave through the real API in batches
of at most 200 (timed per batch; about 0.5% deliberately invalid rows, which must be refused with
their expected `INVALID`/`CONFLICT` and are counted apart from failures; `--sources` stamps
hand-maintained blueprints with a batch `sourceUrl` under `git.example.com`, which is never fetched),
re-import one batch twice for the `EXISTS` and `UPDATED` paths, switch the **drift** on (four
blueprint PUTs: `service.oncall_schedule`, `api.definition_url` and `dataset.contract_url` become
required, `resource.technology_status` loses `grey-zone`, which leaves a known 3-7% of those
entities stale; they are PUT back before the next wave), restart the app for a cold JVM, snapshot W
(the workspace bytes the server budgets, read in the probe's own PostgreSQL) and the java
`VmRSS`/`VmHWM`, and check the stale count through the list's `findings` against the generator's.

**Back-end phase and writes (S3).** `--phases backend` runs the latency matrix B1-B16 of the capacity
plan against the rung's workspace (`scenarios.mjs`: list pages, `q`, `team` and sort variants, the
identity lookup, single GETs of the aggregation, jq and mirror hubs, history, the entity graph, the
Errors report, the Port to Backstage conversion export, the bulk-change and import dry runs, and two
full paged extractions) plus the harness floor `/readyz` (B0). One cell is one request shape at K = 1,
5 and 20 requests in flight in a closed loop: three unrecorded warm-ups, then 6 s or 400 samples,
whichever comes first, at least 20 samples, a hard stop at 60 s (`runCell` in `measure.mjs`). A `429` is
retried as the SPA retries it (after 1 s and 2 s), so every cell keeps two views: what the first attempt
saw (p50 / p95 / p99 of first-try successes, the first-try status histogram and `429` share; p99 only
from 200 samples) and what the user ends up with (failures after the retries, p95 of the time to
success including the waits), plus requests per second, the median decoded body and the
`content-encoding` (`summarizeCell` in `report.mjs`). `--quick` keeps the scenarios flagged `core` at
K = 1 and 5 in 2-second cells; a scenario with no anchor at the rung is recorded as skipped with its reason.

Server-side signals run for the length of the phase (`signals.mjs`): the ADMIN telemetry reader
(`/current` after every B group and at the phase edges, `/history` for the memory, pressure, requests
and JVM groups at the end, paced under the 30-a-minute allowance and reading the newest live process
after the restart; a full run waits one 60 s sample interval so the last bucket exists, a quick run does
not), a `docker stats` stream of the app and PostgreSQL containers (mean and peak CPU % and memory per
scenario), a 1 Hz count of the app's PostgreSQL connections by state (the pool-wait evidence: there is no
server-side pool-wait timer, so look for a plateau at the pool size), java `VmRSS`/`VmHWM` after every
scenario, PostgreSQL's W, the sync-baseline bytes and the eight largest tables, and per-phase log counts
(out-of-memory, pool acquire timeout, statement timeout, response deadline, "Unhandled exception" records and
ERROR records, counted inside a shell pipe). Artefact lines: `backend-start`, `backend-skipped`,
`backend-cell` (summary plus the raw samples as `[firstStatus, status, firstMs, totalMs, bytes]`),
`backend-scenario`, `backend-group`, `backend-history`, `backend-end`.

**The 5xx evidence.** The stack is removed when the run ends, so the probe keeps what a 500 needs to be explained.
- *Answers.* Every 5xx answer the probe sees becomes a `server-5xx` artefact line: method, path (WITHOUT its query
  string, the way the server logs it, and never the host), time, status, the first 2 KiB of the body, and where it
  happened (`rung`, `phase`, and for the matrix and writes phases the scenario id, variant, K and operation). Covered:
  every session request (setup, drift, the stale-count reads, the writes phase's create/update/delete and bulk change,
  the query phase, telemetry), the backend phase's and B18's read loops, and the entity/blueprint imports. Not covered:
  the Playwright browser phase's own requests and the conformance runner kit. At most 50 are recorded per run; a
  `server-5xx-total` line gives the real count.
- *App log.* The whole container log is streamed once (`app-log.mjs`) after every rung (`snapshot`, `when: after-phases`,
  field `logScan`) and once more, whatever happens, before the stack is removed (`log-scan`, `when: final`; it covers
  setup, every rung and the closing steps because it sits in a `finally`). **The artefacts therefore contain log text:
  the first "Unhandled exception" record and the first other ERROR/FATAL record, each with its stack trace (at most 80
  lines of at most 1,000 characters), and the method, path, time and trace id of up to 50 unhandled-exception
  records.** Nothing else of the log is stored; the counts (`logs` in `backend-end`: out-of-memory, pool timeout,
  statement timeout, response deadline, ERROR records, "Unhandled exception" records) are taken in a shell pipe.
- *Report.* `probe:report` prints both under "Server errors" so a 500 can be matched with its log record by time, method
  and path. The `probe:capacity` report does the same for its own 500s. A 500 with no "Unhandled exception" record is
  a real finding: the answer did not come from the catch-all handler.

`--phases writes` is B17 (create, update and delete 20 `library` entities at K = 1 and 5, each operation
its own cell, everything deleted again), B18 (a real bulk change of 200 workloads while five virtual
users read a service list page and one service, reads inside and outside the bulk window summarised
apart) and the known-answer checks, reported and never fatal: the Errors report's stale count against
the generator's, the hub aggregations against the truth (a mismatch above 1,000 exposes the silent
fan-out cap), and the share of service rows missing `stack`/`risk` at K = 20 against K = 1 (jq saturation).
The writes leave 200 workloads with an `updatedAt` newer than the generator's, so run them last (the
default phase order).

**Query phase** (`--phases query`, `phase-query.mjs`, texts in `queries.mjs`, the closed loop in `query-cell.mjs`).
Per rung it sends every query text through `POST /api/v1/entities/query/check` first (a text refused for any reason aborts the
phase with its diagnostic codes, except Q19, the unanchored 1..10-hop pattern, which is dropped and reported), then measures
`GET /api/v1/entities/graph?query=` for twenty templates: the canvas Expand/Ancestors/Descendants/Owned-by shapes on the
generated anchors (copied from `web/src/utils/queryTemplates.ts`, never imported), the sample saved queries
(`sample-data/port/commerce-payments/queries/*.json`, read at run time), a string predicate, an `EXISTS` form, the four
`NOT EXISTS` bookkeeping checks, Q19 and `MATCH (n) RETURN n` (Q20, the fixed cost of the query path). A cell is K virtual
users in a closed loop (K = 1, 5, 20; core templates only K = 1, 5) for 6 s or 400 samples, at least 20, hard stop 60 s, with
the SPA's 429 policy (two retries after 1 s and 2 s); `--quick` runs core templates in 2-second cells. Each cell records the
first-try and after-retry outcome histograms, p50/p95/p99 of first-try successes (p99 only from 200 samples), the budget hit
rate (`DEADLINE_EXCEEDED`), the near-budget share (1.5 s or more), the shown nodes and the payload. The check endpoint is
measured on its own: every template, a 32-pattern 2,000-character query and a misspelled label.

**Conformance** (`--conformance on [--rules N]`, `conformance.mjs`) starts the stack with `CONFORMANCE_ENABLED=true`, mints a
`rules` key and a `report` key bound to the pack's check ids on the probe's own stack (in memory only, never printed, revoked at
the end) and pushes the pack through `/integration/conformance/v1/rules/{key}` BEFORE the first wave is imported, so every
import wakes the reconciler. The pack is 24 mixed rules (by blueprint, flag, lifecycle, owning team, relation pattern, `EXISTS`;
automated and manual) including two deliberately broad ones (`MATCH (n) RETURN n` and the five-blueprint rule; if the label-less
scope were refused the first becomes the alternation of every label); `--rules N` above 24 adds service-wide automated rules at
the LAST rung (the stress pack: about 100,000 records at 90 rules). After each restart the run waits for the first reconcile
cycle (read from the people's rules list) and posts runner results for due work (2,000 rows a rung, 400 with `--quick`, about
15% FAIL, paced under the key's row window) so `$violations` is not empty. With conformance on, the query suite adds Q21 and Q22
(`$rules` / `$violations` of the first rule).

**Browser phase (`--phases browser`, S5).** Real Chromium, driven by the Playwright *library* from a
standalone script (`browser.mjs`, `browser-scenarios.mjs`, `phase-browser.mjs`; no `test()`, nothing
under `tests/`, so `check:scenarios` and CI's browser suite never see it), walks the production SPA
the probe's own app serves. It uses `channel: "chromium"` (the new headless mode, which gets the GPU
path; the default headless shell rasterises in software and misreports zoom), a 1440 x 900 viewport,
and records the user agent and the WebGL renderer string (`browser-environment` in `events.jsonl`) so
a software rasteriser is visible in the artefacts. Every repetition is a fresh context that signs in
through the real form (not measured) and then navigates with a full page load. Scenarios: F1 Entities
list (next page, sort, a search, 60 rows), F2 entity page (hub service, then a workload by client-side
navigation), F3 entity editor with pickers-ready and the list-request count and bytes, F4 Entity graph
(blueprint pill off and on, **Show everything** through the badge's clear button and the gate panel,
one zoom-out click), F5 graph with only the service and api pills, F6 Entity hierarchy (expand all,
scroll in steps, pin), F7 Errors report (scroll, class chip), F8 bulk change up to the Preview (never
Confirm: it ticks whole branches until just under the 200 cap, and only the mounted rows can be
reached, so the figure actually selected is recorded), F9 conformance page and one rule (needs
`--conformance on`), F10 Blueprints page (needs `--filler-blueprints`), F11 graph while three API
graph reads loop, and F12 Entity matrix on the dense ontology. `--quick` runs the core scenarios
(F1-F4, F6, F7), one repetition; otherwise three
repetitions (the first, cold one reported apart) plus one at 4x CPU throttling (the main thread
only: the layout worker is not throttled). Per repetition: time to ready (navigation start to the
scenario's marker), time to quiet (the end of the last long task of the chain that starts within 500 ms
of the previous end), long tasks (count, longest, blocking time over 50 ms), JS heap after a forced GC
and DOM node count (CDP `Performance.getMetrics`), API requests (count, wire and decoded bytes, the
largest response), and per action step its time, long tasks and outcome. A failed step, an Alert or a
layout that does not finish is a recorded outcome (`layout-failed`, `timeout`), never a thrown error.
`--headed` shows the window. Pass `--browser-scenarios F12` to select specific scenarios and
override the default or core list. With `--quick` the selected scenarios still run once.

F12 times the first Service matrix, independent paging of both axes, the relation and descendant
filters, hiding empty axes, the Workload hierarchy switch, and opening and paging a dense Domain
dependency group. It also pages to a Domain window containing overlapping ancestor and descendant
scopes. The `browser-scenario` records include the row and column windows, nonempty cells,
and dependency group size so the timings can be compared on the same workload.

F13 and F14 are opt-in Entity graph experiments for Composition and Deployment, each in a fresh
Chromium context. Before 2.86.0 the app omitted frames above 300 nodes, and the probe enabled frame
generation in each experiment's context while retaining the same worker request and the real frame
controls and renderer; since 2.86.0 the app frames that layout itself, and the probe serves the asset
unchanged. It refuses to run against an asset in which it can locate neither one compiled frame gate
nor one unconditional frame model. Compare mounted
and viewport-intersecting frames, worker compute and round-trip time, and pan and zoom with all
frame levels and with one. Each experiment centers both samples on the same Service or Cluster
frame root. Pan and zoom are matched, unanimated viewport changes timed inside Chromium
through two animation-frame callbacks. A sample records when it cannot reach those callbacks
within the observation window. Frame elements mount in React Flow's viewport portal; before 2.86.0
that included ones outside the viewport, since 2.86.0 only those in view (with half a screen of margin).

```bash
cd e2e
npm run probe:ontology -- --rungs 10000 --phases browser --browser-scenarios F12,F13,F14
```

#### Browser capacity baseline, 2026-12-09

One unthrottled Chromium sample at 1440 × 900 on Apple M5 Max, with the typical profile
and the default seed. The 10,000 rung stored 9,941 entities, including 1,279 services and
1,987 workloads. The ladder reserves room for write probes and keeps each blueprint under
its own cap. Interaction timings include browser automation and the paint wait.

| Entity matrix interaction | Measured time |
| --- | ---: |
| First Service matrix, including the graph fetch | 728 ms |
| Page source rows / target columns | 69 / 76 ms |
| Toggle one relation type / descendant inclusion | 65–66 / 41–54 ms |
| Hide empty axes for direct Service dependencies | 75 ms |
| Switch Workload hierarchy from Composition to Deployment | 133 ms |
| Open the dense Domain cell / open its largest group / page the group | 47 / 85 / 68 ms |

The sparse Service view went from 1,279 × 1,279 to 845 source rows × 575 target columns.
The final Domain windows shared two ancestor scopes on both axes. The largest visible cell
held 5,990 dependencies, and the probe advanced from page one to page two of a 742-relation
group. Chromium reported no main-thread task over 50 ms during the matrix scenario.

With experimental Composition frames on the same 9,941-node graph, the worker took 691 ms
and **Show everything** reached the full canvas in 3.8 s. The benchmark centered both samples
on the same Service frame at 0.65× zoom. All levels mounted 1,517 frames, four in view. The
Service-only setting mounted 1,231 frames, one in view. At all levels, both viewport changes
exceeded the 500 ms paint observation window. At the Service level, pan took 64 ms and zoom
283 ms. One Service frame root was about 167 million layout pixels from the origin.
Deployment's worker took 335 ms and **Show everything** reached the full canvas in 3.5 s.
It mounted 40 frames (two in view) with all levels and 35 (one in view) with only Cluster.
Both settings exceeded the 500 ms paint observation window. The placement and paint costs
were addressed by 2.84.0 and 2.86.0 (`.claude/docs/history.md`).

Artefacts: append-only `events.jsonl` plus `manifest.json` under `--out`, default
`capacity-results/<id>/` (git-ignored), flushed after every record so a failed run keeps what it
measured. They list environment KEYS only, never values, tokens or passwords.

Safety is the same as the first probe and stricter in the entry point: the run creates and removes
only its own `toadie-cap-<time>-<random>` Compose project, image tag and volume (a name that does not
match that pattern is refused before any docker command), publishes only a loopback port Docker
chooses, takes no URL, project, namespace or volume option, keeps the compose file's 640 MiB limit
(asserted at start and recorded), and prints/records the long-lived `toadie` and `toadie-sandbox`
containers' start times before and after (read-only `docker inspect`) so an untouched stack is
visible. `--cpus N` adds a CPU limit to the owned app only. `--use-image REF` tags an already built
local image of this checkout (for example the one `docker compose build` produced) as the run's own
tag instead of building; removing the run removes that tag only. One probe at a time, and no Gradle or
e2e run beside it. The live run is manual; `npm run test:smoke` covers the generator, the planner,
the override file, the import options and the argument rules, and adds no Playwright scenario.

### Runs, artefacts and the capacity report (S6)

The question is answered by a fixed set of runs, one at a time, each into its own artefact directory, and one report over them.
A single invocation takes ONE `--profile`, `--sources`, `--conformance`, `--phases`, `--quick` and `--cpus` setting for every
rung it climbs, so the plan's "full at 1,000/5,000/10,000, core at 2,500/7,500" is two invocations; the report takes several
directories and sets them side by side. Durations are the plan's estimates, not measurements.

| Run | What it answers | Command (from `e2e/`, after `export DOCKER_HOST=...` on OrbStack) | Estimate |
|---|---|---|---|
| R0 smoke | the pipeline works end to end; settles what the plan assumed (drift is accepted with entities present, a label-less scope, GPU Chromium, Q19) | `npm run probe:ontology -- --rungs 300 --quick --out capacity-results/R0` | 10-15 min |
| R1 baseline | the capacity curve, `typical` payload, mixed sources, conformance off | `npm run probe:ontology -- --rungs 1000,5000,10000 --out capacity-results/R1` and `npm run probe:ontology -- --rungs 2500,7500 --quick --out capacity-results/R1b` | 2-2.5 h |
| R2 payload | where the byte budget binds (P1, P2): `rich` payload (about 1,150 bytes per entity) | `npm run probe:ontology -- --profile rich --rungs 1000,5000,7500,10000 --phases backend,query,writes --out capacity-results/R2` and the browser at 5,000 only: `npm run probe:ontology -- --profile rich --rungs 5000 --phases browser --out capacity-results/R2b` | 1.5 h |
| R3 conformance | reconciler cost, `$rules` / `$violations`, the 5,000 scope cap (the 90-rule stress pack lands on the last rung) | `npm run probe:ontology -- --conformance on --rules 90 --rungs 1000,5000,10000 --out capacity-results/R3` | 2 h |
| R4 sources | the sync-baseline cost (O3) and the Errors row count (O14): the same 10,000 rung with `none`, then `all` | `npm run probe:ontology -- --sources none --rungs 10000 --phases backend --out capacity-results/R4-none` then `--sources all ... --out capacity-results/R4-all` | 2 x 20 min |
| R5 blueprints | the blueprint axis (O18): 15, 50, 100 and 200 blueprints at 5,000 entities (15 sample blueprints + `--filler-blueprints` 0, 35, 85, 185) | `npm run probe:ontology -- --rungs 5000 --filler-blueprints 185 --phases backend,writes --out capacity-results/R5-200` (and 0, 35, 85) | 40 min |
| R6 cpu | CPU sensitivity: the 10,000 rung with a 2-CPU limit on the probe's own app container | `npm run probe:ontology -- --cpus 2 --rungs 10000 --phases backend,query --out capacity-results/R6` | 35 min |
| R7 continuity | the first probe, unchanged, to compare with the 2026-10-24 numbers | `npm run probe:capacity -- --entities 10000 --files 0` | 15 min |

Minimum useful answer: R0 + R1 (about 3 hours of machine time); R0-R3 is about 6.5 hours, everything about 9, almost all unattended.
`--print-plan` (no Docker) prints the rung table, the realised bytes and the digest of the generated documents first.

Requirements for the live runs: Node 26, Docker with Compose (on OrbStack `export
DOCKER_HOST=unix://$HOME/.orbstack/run/docker.sock`), bash, curl and jq (the sample loaders), `npx playwright install chromium`
for the browser phase (a GPU-capable Chromium: the artefacts record the renderer string, and a software rasteriser is flagged in
the report), and a quiet machine: one probe at a time, no Gradle build or e2e run
beside it, the load generator and the browser share the host with the stack. The report itself needs only Node and the artefact
directories.

**Disposable-only, for every entry point.** `probe:ontology` (like `probe:capacity`) creates and removes only its own
`toadie-cap-<time>-<random>` Compose project, image tag and volume, takes no URL, project, namespace or volume option, publishes
only a loopback port Docker chooses, never calls `/fetch` or `/sync` (the `sourceUrl` values sit under a reserved example domain
and are never resolved), and records the long-lived `toadie` and `toadie-sandbox` containers' start times before and after. The
live run never touches the long-lived stacks and is never part of CI: `npm run test:smoke` is hermetic (no Docker, no network).
`probe:report` is a pure reader: it opens `events.jsonl` and `manifest.json` in the directories it is given, starts nothing,
calls no Docker command and no URL, and writes one markdown file.

**Where the artefacts go.** Each run writes append-only `events.jsonl` (flushed after every record, so a run that dies keeps what
it measured) and `manifest.json` under `--out`; the default is `e2e/capacity-results/<project id>/` (git-ignored). Give every run
of the table an explicit `--out capacity-results/<name>` so the report command stays readable. The files list environment KEYS
only, never values, tokens, passwords or keys. A directory that already holds a `manifest.json` is refused (pick another name).

**Rendering the report.**

```bash
cd e2e
npm run probe:report -- capacity-results/R0                                   # one run: writes capacity-results/R0/capacity-report.md
npm run probe:report -- capacity-results/R1,capacity-results/R1b,capacity-results/R3 --out ../capacity-report.md
npm run probe:report -- capacity-results/R1 --out -                            # print instead of writing
```

The report follows the plan's section 6: the verdict in five lines, the setup and its caveats, the workspace, the ingest, the
back end, query language and front end per rung (a verdict of `ok` / `watch` / `breaks` per cell against the thresholds in
`scripts/capacity-probe/thresholds.mjs`, the plan's table 3.8, one file to edit if you disagree with a number), conformance on
against off, server resources, **where it breaks first** (every `breaks`, ordered by rung and surface, with the limit behind it),
which cap binds where, the capacity statement per profile and concurrency, the extrapolation beyond the shipped caps, the
predictions P1-P8 (held or corrected) and the optimisation candidates O1-O19 (confirmed, dismissed or inconclusive, each with its
evidence and a next step). The same artefacts always render the same text. A cell the runs did not produce is written
`not measured`; a read the server refused is `refused (...)`; a Show-everything layout failure in the browser is a `**breaks**`
cell with its failure class (`layout-failed`, and whether the worker failed at once or the 30-second deadline elapsed), never a
missing number. A prediction or candidate that needs a rung or a second run the artefacts do not hold says which one (for
example O3 needs a `--sources none` and a `--sources all` run at the same rung). Several directories are matched by rung and
profile (conformance on against off, sources `none` against `all`, with and without `JAVA_OPTS`, different filler counts).

## Parallel execution

The suite runs on **4 workers by default** (`E2E_WORKERS` overrides; `E2E_WORKERS=1` restores
fully-serial behavior). The serial unit is the **spec file** (`fullyParallel: false` — a file's
tests may be order-dependent); different files run concurrently. That is only sound because
**every spec file owns its server-side state exclusively** — the standing rulebook, inherited
from Lettuce, that any new or edited spec must satisfy:

- Each spec's scenario file declares its **Owns** line (exclusive server-side state; "nothing —
  read-only" when applicable). Today: `auth`, `accessibility`, `url-import`, and `changelog`
  (device-local localStorage only) are read-only;
  `dialog-readiness` opens and cancels an unsaved editor (browser-only entrance hold, no stored state);
  `password-reveal-readiness` owns its throwaway user;
  `catalog-files`, `errors`, and `source-sync` own throwaway files (unique names in `default`); `kinds`,
  `graph`, `round-trip`, and `hierarchy` own throwaway files in this RUN's namespaces (below); `users` owns
  its throwaway accounts; `i18n` owns its throwaway user (and ONLY that user's language —
  **seeded accounts must stay English**: every login applies the stored language to that
  session's UI, so a Polish seed admin would flip parallel specs mid-run);
  `namespaces` owns its throwaway dictionary entries and user;
  `lenses` owns its throwaway lenses, files, and users (see its own bullet below);
  `blueprints` owns its two throwaway `e2e-bp-*` blueprints and its user;
  `blueprint-sync` owns one throwaway `e2e-bpsync-*` blueprint and one throwaway blueprint with the
  reserved identifier `e2e-bpsync-source` (the success journey's fixture identifier);
  `entities` owns its two throwaway `e2e-ent-bp-*` blueprints (plus the `e2e-ent-lazy-*` pair of its
  2.50.0 lazy-picker journey), their `e2e-ent-*` entities, and
  one throwaway `e2e-ent-team-*` `_team` entity (together with `blueprints`, one of the
  blueprint registry's four in-run writers — see the dedicated bullet below); its Phase 5
  (v1.27.0) computed-property PUTs mutate only its own two throwaway blueprints; `finally`
  strips the target blueprint's calculation/aggregation properties first (an aggregation target
  blocks deletion like a relation target), and the dependent's mirror goes with the dependent;
  `entity-graph` owns its two throwaway `e2e-eg-*` blueprints and entities (plus, for its
  large-graph journey, a third `e2e-eg-*` blueprint and 320 chained entities imported in two
  batches, and for its flat-entity journey a fourth with 320 root entities), one throwaway
  `e2e-eg-*`-marked `_team` entity, plus its throwaway user's `entity-graph-layout` document
  (see its own bullet below, alongside `graph-persistence`/`graph`); `entity-links` owns one
  throwaway self-related `e2e-elink-*` blueprint and its two entities (the first spec to use the
  clipboard — the copying context is granted its permissions); `entity-hierarchy` owns
  its two throwaway `e2e-eh-*` blueprints and entities plus one throwaway `e2e-eh-*`-marked
  `_team` entity (run as the seed admin — entities carry no admin gate), and, for its
  long-forest journey, a third `e2e-eh-*` blueprint with 320 chained entities imported in two
  batches; `entity-query` owns
  its two throwaway `e2e-eq-*` blueprints and three entities (run as the seed admin; the
  shared, account-scoped `entityQuery.*` draft/applied state lives in the browser context's own
  localStorage, never on the server);
  `query-account-boundary` owns its two throwaway regular users and user A's private saved query,
  and deliberately changes accounts in one browser without the login helper's localStorage cleanup;
  `entity-queries` owns its two throwaway `e2e-eqs-*` blueprints and three entities, its one
  throwaway `e2e-eqs-*`-named saved entity query (deleted mid-journey), and one throwaway
  regular user (run as the seed admin, with a second browser context signed in as that
  throwaway user for the foreign-public-query half), plus (2.46.0) the check-flag test's own
  throwaway user, that user's one public saved query and one empty `e2e-eqc-*` blueprint (the
  check registry is workspace-wide and capped at ten, so each writer holds at most one mark);
  `entity-bulk-change` owns, per journey, one throwaway `e2e-ebulk-*` parent blueprint with one
  entity and one child blueprint (an enum property and a `parent` relation mapped in
  `hierarchyRelations` to the dictionary's first hierarchy, which it only READS) with three
  entities (run as the seed admin — entities carry no admin gate);
  `responsive-layout` owns one throwaway `e2e-layout-*` blueprint and six entities in a parent
  chain and, for its versions journey (2.70.0), a second `e2e-layout-*` blueprint with one entity of
  two versions; its other screen checks are read-only;
  `entity-versions` owns, per journey, one throwaway `e2e-evers-*` blueprint and its entities (the
  first journey's blueprint relates to itself, with a target entity beside the main one), seeded and
  deleted through the API (run as the seed admin; the shared-link journey also opens a second,
  signed-out browser context, and the Polish journey sets only the browser's own `toadie.lang`,
  never the account's stored language); an entity's versions go with the entity;
  `entity-errors` owns one throwaway `e2e-ee-*` blueprint, its one `e2e-ee-*` entity, and its
  one throwaway `e2e-ee-*`-named saved entity query (run as the seed admin — entities and
  saved queries carry no admin gate), plus (2.46.0) the check-query test's own `e2e-ec-*` blueprint,
  two entities and one public saved query it marks as a check and unmarks — the check registry is
  workspace-wide and capped at ten, so this spec and `entity-queries` (one mark each, the latter on
  an empty blueprint) are its only e2e writers and never hold more than one mark apiece;
  `conversion-mappings` owns its one throwaway `e2e-cm-*` conversion mapping (the mapping registry
  is shared run-state — unique names, at most 20 active mappings — and no spec edits or deletes a
  foreign mapping); `backstage-export` owns its two throwaway `e2e-be-*` blueprints, their two
  entities, one `e2e-be-*` mapping and the two catalog files it creates (default namespace, names
  carrying the run marker); `backstage-import` owns its two throwaway `e2e-bi-*` blueprints, one
  `e2e-bi-*` mapping and the two entities its import creates (the first two are ordinary
  blueprint-registry writers, see the dedicated bullet below);
  `labels` owns its throwaway label, the one file carrying it, and its user; `annotations`
  owns its throwaway annotation key, the one file carrying it, and its user; `tags` owns its
  throwaway tag category, the one file carrying a tag, and its user; `types` owns the one
  value it appends to the Domain type dictionary, the one Domain file carrying it, and its
  user; `lifecycles` owns the one value it appends to the lifecycles dictionary, the one
  Component file carrying it, and its user; `password-reset` owns
  its throwaway account (its reset requests use unique per-run emails against the in-memory
  per-email throttle; development uses the 100/min request bucket, confirmation stays 10/min);
  `mfa` owns its throwaway accounts and toggles ONLY their MFA flags (the seed admin's MFA
  flag is never touched — enabling it would make every spec's login demand a code); `sso` owns
  its throwaway accounts (created through the UI or by the SSO sign-in itself) — all
  deleted by their own spec.
- **The namespaces dictionary is single-writer state.** Catalog writes accept only
  dictionary-defined namespaces, and the dictionary PUT is a whole-document replace — two
  parallel writers silently drop each other's entries. The writers are: **global-setup**
  (registers the four per-run namespaces `e2e-kns-*`/`e2e-rns-*`/`e2e-rtns-*`/`e2e-hns-*` before any
  worker starts and exposes them via `runNamespace()` in `helpers.ts`; global-teardown removes
  them) and **`namespaces.spec.ts`** (the ONLY in-run writer — it appends/removes its own
  unique entries through the real editor). A new spec needing a throwaway namespace adds a
  key to global-setup's minted set — it must NOT write the dictionary from a worker. The
  DEFAULT flag is doubly shared-critical: blank-namespace creates resolve against it, so no
  spec may flip which entry is flagged (`namespaces.spec` only asserts it; flipping is pinned
  server-/unit-side).
- **The lifecycles dictionary is single-writer state the same way** (a whole-document PUT):
  **global-setup does not touch it** — the V16/V22 seed provides the four values every
  spec's `pickLifecycle` relies on — and **`lifecycles.spec.ts` is the ONLY in-run writer**,
  appending and removing only its own unique `e2e-lc-*` value; no spec may remove or rename
  a seeded lifecycle.
- **The hierarchies dictionary is single-writer state the same way, with a second value
  minted OUTSIDE the parallel run.** `hierarchies.spec.ts` is the dictionary's ONLY in-run
  WRITER, appending and removing only its own unique `e2e-hier-*` value; no spec may remove
  or rename the seeded `composition` entry. `entity-hierarchy.spec.ts` needs a SECOND
  hierarchy id (to prove a blueprint's `hierarchyRelations` may name several at once) but
  never writes the dictionary itself — a second in-run writer racing `hierarchies.spec.ts`'s
  whole-document PUT would drop whichever entry landed second, the same hazard the namespaces
  bullet above describes. Instead **global-setup** mints ONE throwaway value (also prefixed
  `e2e-hier-*`, coincidentally the same prefix `hierarchies.spec.ts` mints for its own
  unrelated entry — harmless, since `uniqueText`-style suffixes never collide) before any
  worker starts and exposes it via `runHierarchy()` in `helpers.ts`; global-teardown removes
  it after every worker finishes, by which point `entity-hierarchy.spec.ts`'s own `finally`
  has already deleted the blueprint that referenced it (the server refuses to remove a
  hierarchy a blueprint still references). `entity-hierarchy.spec.ts` only ever READS this
  value, flagging it (alongside `composition`) on its own throwaway child blueprint's
  `hierarchyRelations` and switching the toolbar's Hierarchy picker to it.
- **The label registry is single-writer state too.** Catalog writes accept only registered
  labels, so a concurrently deleted/edited label breaks parallel specs' saves —
  **`labels.spec.ts` is the registry's ONLY in-run writer**, and it only ever creates and
  deletes its own unique `e2e-lbl-*` key. No other spec may apply labels to files without
  first moving label registration into global-setup (the run-namespace pattern). V22 seeds
  eight curated keys — no spec may edit or delete those either.
- **The blueprint registry also requires exclusive ownership of each fixture.**
  Blueprint identifiers are unique and relation targets name other blueprints, so a
  concurrently deleted or renamed blueprint breaks a parallel spec's saves — **each spec
  owns its own uniquely named blueprints and entities and never edits or deletes a foreign
  row**: `blueprints.spec.ts` (`e2e-bp-*`), `entities.spec.ts` (`e2e-ent-bp-*`),
  `entity-graph.spec.ts` (`e2e-eg-*`), `entity-hierarchy.spec.ts` (`e2e-eh-*`),
  `ontology-import.spec.ts` (`e2e-oi-bp-*`, `e2e-oi-ent-*` — Phase 6, v1.28.0),
  `entity-query.spec.ts` (`e2e-eq-*` — phase 7, v2.0.0),
  `entity-query-builder.spec.ts` (`e2e-query-builder-*`),
  `responsive-layout.spec.ts` (`e2e-layout-*`; one self-related blueprint and six entities),
  `entity-queries.spec.ts` (`e2e-eqs-*` — phase 7, v2.1.0, saved entity queries),
  `entity-errors.spec.ts` (`e2e-ee-*` — the Ontology Errors report, v2.5.0), and
  `entity-sync.spec.ts` (`e2e-esync-*` — entity source references & re-sync, 2.9.0),
  `entity-history.spec.ts` (`e2e-ehist-*` — the per-entity change trail, 2.37.0),
  `entity-links.spec.ts` (`e2e-elink-*` — entity pages and shareable links, 2.44.0),
  `entity-versions.spec.ts` (`e2e-evers-*` — entity versions and their comparison, 2.70.0),
  `entity-review.spec.ts` (`e2e-erev-*` — entity review, 2.72.0, bulk mark 2.73.0; it is also the ONLY in-run writer of the
  global review policy, `PUT /api/v1/entity-review-policy`, and restores it in a `finally`),
  `entity-bulk-change.spec.ts` (`e2e-ebulk-*` — bulk change of one field, 2.38.0), and
  `tiers.spec.ts` (`e2e-tier-*` — fill-in tiers, 2.18.0), `backstage-export.spec.ts` (`e2e-be-*` —
  conversion phase 5b), and `backstage-import.spec.ts` (`e2e-bi-*` — conversion phase 5c); the
  registry has no seed to protect. Identifier uniqueness plus never touching a foreign row is
  what makes their concurrent creates safe — the same rule the other registries' single
  writers rely on. **The entity store follows the same per-spec-ownership rule**: every entity
  a spec creates carries its own unique marker (`e2e-ent-*`, `e2e-eg-*`, `e2e-eh-*`,
  `e2e-oi-ent-*`, `e2e-eq-*`, `e2e-query-builder-*`, `e2e-layout-*`, `e2e-eqs-*`, `e2e-ee-*`,
  `e2e-esync-*`, `e2e-ehist-*`, `e2e-elink-*`, `e2e-evers-*`, `e2e-ebulk-*`, `e2e-be-*`, `e2e-bi-*` today) and is removed by that same spec
  before it returns, so a future entity-creating spec can join safely as long as it never
  touches another spec's rows.
  `ontology-import.spec.ts`'s **Export JSON** step additionally downloads the WHOLE blueprint
  registry (the Blueprints page's only export mode, unchanged) and, since 2.8.0, ONE entity via
  its row's Operations menu on the Entities page (the whole-blueprint `{entities: [...]}` export
  retired that release), re-importing both as part of its round-trip check — safe under
  concurrent writers because it always sends `replaceExisting: false` there, so every foreign row
  it did not create reports Already Exists, untouched, and its own assertions only ever check its
  own two identifiers.
- **`_team`/`_user` (Phase 4, v1.26.0) are SEEDED, PROTECTED system blueprints — no spec ever
  edits or deletes either row** (the server itself refuses both: rename/base-shape changes are
  `400`, delete is `409`). A spec needing ownership fixtures creates only its OWN uniquely
  named `_team`/`_user` ENTITIES (today: `entities.spec.ts` mints `e2e-ent-team-*`,
  `entity-graph.spec.ts` mints `e2e-eg-*`-marked ones, `entity-hierarchy.spec.ts` mints
  `e2e-eh-*`-marked ones) and removes them in `finally`, the same per-spec-ownership rule as
  every other entity above. Because `_team` is workspace-wide state every ownership-aware spec
  may add rows to, **never assert node/row counts over an unfiltered `_team` view** — narrow
  the blueprint/hierarchy filter with the spec's own run marker via the `q` search filter
  first (`entity-graph.spec.ts`/`entity-hierarchy.spec.ts` both do this), the same isolation
  idiom the labels/tags/annotation-key registries' single writers rely on, applied here to a
  registry every ownership-aware spec may append to rather than one writer alone.
- **The lens store is per-run unique-name state.** Lenses are per-user content (private by
  default) and names are only unique per owner, so parallel specs cannot clash as long as
  every lens a spec saves carries a run-unique `e2e-lens-*` name and is deleted by its own
  spec — `lenses.spec.ts` follows exactly that and is the store's only writer.
- **The annotation-key registry follows the same rule.** Catalog writes accept only
  registered annotation keys — **`annotations.spec.ts` is that registry's ONLY in-run
  writer**, creating and deleting only its own unique `e2e-ann-*` key. No other spec may
  put annotations on files without first moving key registration into global-setup. V22
  seeds four `backstage.io/*` keys — no spec may edit or delete those either.
- **The tag-category registry follows the same rule.** Catalog writes accept only tags from
  registered categories — **`tags.spec.ts` is that registry's ONLY in-run writer**, creating
  and deleting only its own unique `e2e-tagcat-*` category. No other spec may put tags on
  files without first moving category registration into global-setup. V22 seeds four
  categories (Languages/Framework/Database/Events) — no spec may edit or delete those, and
  a new spec's tags must avoid theirs (one tag belongs to exactly one category).
- **The type registry follows it doubly.** Catalog writes accept only spec.type values from
  the file's kind's dictionary, and the dictionaries are per-kind SINGLETONS every spec's
  forms read (the V15/V22-seeded curated lists back every `pickType` call) —
  **`types.spec.ts` is the registry's ONLY in-run writer**, and even it only APPENDS its one
  unique `e2e-type-*` value to the Domain dictionary and removes it again; no spec may
  delete or replace a seeded dictionary.
- **The `group:default/platform` owner Group is a persistent test seed.** Catalog writes
  enforce reference RESOLUTION, so the shared `owner: group:default/platform` the specs'
  Component fixtures use must be stored — global-setup seeds it idempotently (201 or 409)
  and no spec may delete or rename it. It deliberately carries no `e2e` marker: it must
  survive runs (the volume's own demo files may reference it).
- Seeded accounts are never mutated. The seed admin (`admin@toadie.local`) is a shared
  read-mostly actor: specs sign in as it but must not change its password, roles, or state — a
  future spec that needs a mutated account creates a throwaway.
- `graph.spec.ts` creates one throwaway user and exclusively owns that user's graph LAYOUT
  document, restores its pristine default, and deletes the user with retained admin authorization.
- `graph-persistence.spec.ts` creates one throwaway user and exclusively owns that user's graph
  layout document. It retains the unrevoked admin login only for `finally` cleanup, deletes the
  user through the normal API, and never reads or writes the seed admin's layout or catalog data.
- `entity-graph.spec.ts` creates one throwaway user and exclusively owns that user's SEPARATE
  `entity-graph-layout` document (its own table/endpoint, independent of `graph-layout` above) —
  never the seed admin's. It seeds its throwaway blueprints/entities, PLUS one throwaway
  `_team` entity carrying the run's own marker, as the admin first (the registry writer role
  above), then signs in as the throwaway user for the filter/fold/drag journey, and deletes
  everything (entities, the team, blueprints, the user) via the retained admin authorization in
  `finally`. Its large-graph journey runs as the seed admin instead and only READS the admin's
  layout document — the gate's choices are transient and the journey fails on any
  `entity-graph-layout` PUT.
- E2e-created entities carry a sweepable marker — every e2e-created file's name/namespace and
  every e2e-created user's email contains `e2e`, and nothing that must SURVIVE runs is ever
  named that way. Each spec deletes its own state, so the rule is currently satisfied by
  self-cleanup; port Lettuce's `sweep-residue` global-setup pass if aborted runs start leaving
  residue that self-cleanup misses.
- Artifacts must be unique-named and list asserts filter- or sort-anchored — never bare page-1
  assumptions. A future spec minting globally-visible state (banners, org-wide notifications)
  runs in its own dependent project phase, not in the parallel pool.

## Waiting for responses

**Register every awaited response before the action that triggers it.** A `page.waitForResponse`
registered after a `Promise.all([waitForResponse(...), click()])` has resolved misses any response
that already arrived in between — a second request the same click fires lands tens of milliseconds
after the first once the server pools its database connections, so "wait for A, click, then wait
for B" hangs until the test timeout while the page shows the completed result. Put every wait the
click will satisfy INTO the same `Promise.all`, before the click (the 2026-09-20 pool stall:
`ontology-import.spec.ts`'s check/import pairs stalled 12 of 12 attempts on CI and never locally).

## What's covered

**Each spec's full design lives in its scenario file under [`scenarios/`](scenarios/README.md)** —
versioned natural-language test-design artifacts (actors, owned state, numbered steps, expected
outcomes). **A new or behaviorally changed test lands with its scenario file and its line below in
the same commit** — this list is the coverage map, the scenario file is the design.

- [`accessibility.spec.ts`](scenarios/accessibility.md) — axe WCAG A/AA smoke: login + the
  authenticated pages (`/hierarchy`, `/files`, `/files/new`, `/files/import`, `/errors`,
  `/graph`, `/blueprints`, `/blueprints/new`, `/entities`, `/entities/bulk-change?blueprint=_team`, `/entity-graph`,
  `/entity-hierarchy`, `/ontology/import`, `/ontology/sources` and one location, `/labels`, `/annotations`, `/tags`, `/types`,
  `/lifecycles`, `/namespaces`, `/hierarchies`, `/users`, `/changelog`), plus an explicitly
  held Errors loading state and its completed report, plus reset confirmation/missing-link
  recovery, plus an open dialog; `color-contrast` consciously waived theme-wide.
- [`auth.spec.ts`](scenarios/auth.md) — login / logout / invalid credentials / guarded deep link.
- [`dialog-readiness.spec.ts`](scenarios/dialog-readiness.md) — hold a real modal entering,
  prove the shared readiness helper waits despite DOM visibility, release it, and cancel.
- [`annotations.spec.ts`](scenarios/annotations.md) — the annotation-key registry: modal
  validation → register a key (kinds only — values stay free) → edit → the regular user's
  read-only view → the editor's registry key Select with a free-text value on a new
  Component → cleanup; the registry's only in-run writer.
- [`catalog-files.spec.ts`](scenarios/catalog-files.md) — the visual creator's CRUD journey:
  create with live YAML preview → filtered list (name, the type/owner dropdown filters with
  owner-reference resolution, and the always-visible Kind pills as a visibility switch) →
  edit → Overwrite with YAML (diff, confirm, and the editor re-seeding so a later Save keeps
  the overwritten document) → download `catalog-info.yaml` → delete; a second journey opens
  two editors and proves a stale save preserves the losing draft and stored winner.
- [`command-palette.spec.ts`](scenarios/command-palette.md) — Ctrl K opens the palette:
  a page name jumps there, a file name searches the catalog and opens the editor (owns one
  throwaway System in the `graph` run namespace).
- [`tutorials.spec.ts`](scenarios/tutorials.md) — the account-menu tutorial library at phone
  width, the replayable five-step app overview, cross-world launch into Backstage Hierarchy,
  the contextual help icon in the shared header, and the localized matrix diagram in Polish.
  The sampled guides preserve workspace data and restore focus.
- [`quick-view.spec.ts`](scenarios/quick-view.md) — the quick-view drawer opens from a
  row menu, is addressed by `?file=`, survives a reload, scans clean, and hands over to the
  editor (owns one throwaway System in the `graph` run namespace).
- [`blueprint-sync.spec.ts`](scenarios/blueprint-sync.md) — blueprint source references &
  re-sync (2.10.0, the Blueprints-registry twin of `entity-sync.spec.ts`): a throwaway blueprint
  created source-less shows "No source" on the Last sync column and a disabled Sync-from-source
  kebab item, setting the URL in the blueprint editor's Source fieldset turns the column to
  "Never synced", and the sync modal shows the SSRF guard's public-https error against a
  loopback URL with the overwrite disabled — sync/fetch are ADMIN-only for blueprints, so the
  whole journey runs as the admin, and the import page's own loopback-fetch refusal is not
  duplicated here (already covered by `entity-sync.spec.ts`). A second journey completes a
  SUCCESSFUL sync (diff → confirm → Last sync stamped → in sync) from a pinned public file,
  [`fixtures/blueprint-sync-source.json`](fixtures/blueprint-sync-source.json) at an immutable
  raw.githubusercontent.com commit, which the unchanged SSRF guard accepts — **the suite's one
  external-network dependency**: the app container needs outbound https; missing network skips
  locally and fails in CI (the Mailpit policy); the throwaway blueprint owns the reserved
  identifier `e2e-bpsync-source`.
- [`telemetry.spec.ts`](scenarios/telemetry.md) — the ADMIN telemetry panel (Toadie's own vital signs): after the
  sampler's first sample and workspace measurement (awaited through the API) the admin opens it from the account menu
  and reads Memory (the compose app's 640 MB container limit and the share of it), Workspace (database and table-group
  sizes, row counts) and Pressure (the read memory budget "of 64 MB"); the open panel and its expanded sections survive
  a reload and close with their own button; a regular user has no menu item and a hand-stored open flag shows nothing;
  an axe scan of `<main>` and the panel's `<aside>` with every section open (read-only apart from its one throwaway user).
- [`backstage-export.spec.ts`](scenarios/backstage-export.md) — Export to Backstage (conversion
  phase 5b): an API-seeded team + service world and mapping; the admin picks the mapping, narrows
  the selection with an entity query, converts, reads the two report rows and the YAML preview,
  creates the two catalog files through the dry-run-then-confirm dialog (one conversion on open,
  Confirm imports the previewed batch), and converts again to see the merge find the stored files
  (the dry run predicts "Would stay unchanged"; a Group file edited through the API while the
  dialog is open comes back "Changed meanwhile", the Component "Unchanged"); the blueprint
  registry's writer for its own `e2e-be-*` rows.
- [`backstage-import.spec.ts`](scenarios/backstage-import.md) — the Backstage catalog source of the
  Ontology import (conversion phase 5c): the admin switches the import source, pastes a Group + a
  Component it owns, picks the API-seeded mapping, previews the conversion, runs Check (would be
  created), imports through the confirm dialog (one conversion + dry run, then Confirm imports that
  batch: created, the owner relation resolved inside the batch) and imports again (updated,
  replace-existing implicit; the team edited through the API while the dialog is open comes back
  "Changed meanwhile", and a re-opened dialog predicts both as updated); the blueprint registry's writer for its own `e2e-bi-*` rows.
- [`conversion-mappings.spec.ts`](scenarios/conversion-mappings.md) — the conversion-mapping
  registry (conversion phase 5a): a document naming an unknown blueprint is refused with its
  positioned finding beside the editor and nothing is stored, the minimal valid document is created
  (Valid chip), renamed through the editor and deleted through the confirm dialog; owns only its
  `e2e-cm-*` mapping.
- [`blueprints.spec.ts`](scenarios/blueprints.md) — the blueprint registry (Port
  compatibility, phase 1; + Phase 4 system-blueprint protections, v1.26.0): the seeded `_team`
  system row's System badge/disabled Delete and its editor's read-only identifier + locked
  seeded relation → editor validation → create a blueprint with an enum string property
  and a required number property, watching the JSON preview → a second blueprint relating to
  it → the blocked delete of a targeted blueprint → a rename that cascades into the dependent's
  relation target → the regular user's read-only view (System badge included) and the
  editor-route bounce → cleanup; one of the registry's two in-run writers, alongside
  `entities.spec.ts`.
- [`entities.spec.ts`](scenarios/entities.md) — instances of a blueprint (Port compatibility,
  phase 2; + Phase 4 ownership, v1.26.0; + Phase 5 computed properties, v1.27.0): two throwaway
  blueprints seeded via the API (a target with typed properties and Direct ownership, a
  dependent with a required relation to it) and one throwaway `_team` entity → the Entities
  list's blueprint picker and New entity's validation → create an entity with an
  enum/number/boolean property and a team picked in the "Owned by" MultiSelect, watching the
  JSON preview → the row's Team chip, the toolbar Team filter (`?team=`), the owned team's
  blocked (`409`, naming the referrer) then unblocked (`204`, after unlinking in the editor)
  delete → a second entity relating to the first → the blocked delete of the targeted entity
  naming the referrer → editing the target blueprint to add a required property turns the
  entity stale (the list's findings badge) → the editor's stale alert names the missing field,
  fixed and saved, clears it → via the API, the target blueprint gains a colorized calculation
  mirroring its own tier property and an aggregation counting the dependent's entities, and the
  dependent blueprint gains a mirror reading the target's tier through its existing relation →
  the dependent's list preview column and its editor's read-only "Computed" section show the
  mirrored value with the Mirror badge → the target entity's editor shows the calculation and
  aggregation count, its JSON preview strips all three computed ids, and its save still
  succeeds → cleanup (the target blueprint's computed properties removed first to break the
  aggregation-created delete cycle, then entities, then blueprints); a second journey (2.50.0)
  opens a dependent blueprint's New entity editor over a throwaway target with two entities and
  proves no list request for the picker targets (the target blueprint, `_team`) goes out on open,
  that opening the relation picker loads the target's first page (`pageSize=50`) and that typing
  searches the server (`q=`), offering only the match; the blueprint registry's other in-run
  writer, alongside `blueprints.spec.ts`.
- [`entity-graph.spec.ts`](scenarios/entity-graph.md) — the Entity graph (Port migration phase
  3; + Phase 4 ownership edges, v1.26.0; parallel hierarchies, v1.32.0). A throwaway user
  narrows the graph to five seeded entities across three blueprints and their owning team.
  The journey verifies nested `composition` frame bounds, labels, and folding at both levels.
  The root tint follows expansion at both levels in light and dark mode. The journey hides a
  frame level without changing its nodes or edges, then zooms to that level and clears zoom to
  recover the prior view. Relation chips hide
  edges while hierarchy frames stay visible, and blueprint and Team filters narrow the shown
  entities. An axe scan covers the collapsed pill. A manual drag's PUT is awaited by exact
  node id and confirmed
  after a reload → cleanup. A second journey (2.20.0) seeds one more throwaway blueprint and
  320 chained entities through the batched entity import (`seedEntityChain` in `helpers.ts`)
  and opens the canvas as the seed admin: the over-the-gate graph opens folded by itself (2.22.0)
  — the canvas reports the eight chain roots under a "Top level" badge, with their collapsed
  fold pills axe-scanned in place. Opening one chain draws frames down to its deepest branch.
  Clearing the badge brings back the gate. Show everything lays out all 320 without frames
  and mounts only the nodes in view (`onlyRenderVisibleElements`). No `entity-graph-layout`
  PUT is sent. A third journey (2.51.0) seeds 320 flat entities of one more throwaway blueprint
  (`seedEntityChain` with `chainLength: 1`) and opens the canvas as the seed admin: no tree can
  fold them, so it opens on the top-level view with one group node (named "<blueprint> group,
  320 entities", axe-scanned in place, not a link), expanding it re-gates at 321 nodes and Show
  top level returns, Show everything lays the real 320 out without the layout-failed Alert, and
  no `entity-graph-layout` PUT is ever sent → cleanup.
- [`entity-hierarchy.spec.ts`](scenarios/entity-hierarchy.md) — the Entity hierarchy (Port
  migration phase 3; + Phase 4 ownership, v1.26.0; parallel hierarchies, v1.32.0): the same
  throwaway blueprint pair with one parent, two children, one orphan child Direct-owned by a
  throwaway `_team` entity, all under one shared run marker → narrowed to this run with the
  search filter and the Visibility section opened (the Blueprints pill row it holds starts
  every blueprint shown; the child blueprint's pill is also toggled off and back on), the
  tree nests the children under
  the parent via the `composition` hierarchy while the orphan AND the owning team both stay
  roots beside it (ownership never nests), Pin narrows the tree to the parent's subtree,
  deleting the parent
  is refused (`409`) naming the referring children, and switching the toolbar's Hierarchy
  picker to global-setup's own second hierarchy value — flagged on the SAME `parent` relation
  — reproduces the identical nesting before switching back → cleanup. A second journey (2.20.1)
  seeds one more throwaway blueprint and 320 chained entities (`seedEntityChain`) and, as the
  seed admin, expands the whole forest under the `composition` hierarchy: only a window of the
  rows is in the DOM with the first row on screen, the shared axe scan passes, scrolling the
  window to the bottom unmounts the first row and mounts the last (whose Operations menu
  opens and closes) → cleanup.
- [`entity-matrix.spec.ts`](scenarios/entity-matrix.md) — the Entity matrix: two throwaway
  blueprints form a two-by-two service matrix whose one child `Calls` edge
  aggregates from A → B in `composition` and B → A in the run's second hierarchy → the
  relation-type filters isolate that edge, the wider drawer shows independently collapsible
  groups with dependency counts,
  the descendants switch removes/restores it, and disabling `Calls` clears it. The workload
  axes then group under their service parents, with compact vertical columns, brown shading
  in both schemes, a complete desktop window without scrollbars, and local scrolling on
  narrow screens → cleanup.
- [`responsive-layout.spec.ts`](scenarios/responsive-layout.md) — full-width desktop registries,
  locally scrolling mobile tables, readable dynamic entity columns, deep hierarchy actions,
  query-editor space, the Source locations list at 390px, changelog wrapping, and (2.70.0) the
  entity Versions page's timeline, long-token values and line-diff region at 390px.
- [`entity-query-builder.spec.ts`](scenarios/entity-query-builder.md) — guided schema-aware
  query creation: cancelling preserves hand-written text, Use query changes only the draft,
  Run evaluates a generated relation/property query through the real server, reserved names
  are quoted, and the applied query/results carry to Entity hierarchy. Owns two uniquely
  marked blueprints and three entities, removed in dependency order.
- [`entity-query.spec.ts`](scenarios/entity-query.md) — the entity query bar (Port migration
  phase 7, entity query language; + canvas context actions, v2.2.0): two throwaway blueprints
  (a parent, a child with a `parent` relation flagged as `composition`) and three entities (p1,
  c1 -> p1, orphan c2) seeded via the API → a MATCH query typed into the shared "Entity query"
  editor and run on the Entity graph narrows it to c1/p1 with an "Applied" badge → the Entity
  hierarchy page shows the same account-scoped draft/applied query and nesting from its own
  localStorage-shared state → a mistyped label's debounced live check on the graph page suggests
  the real blueprint identifier → Clear drops the badge and the `query` param → cleanup; a second, independently
  fixtured journey right-clicks Entity graph nodes to run "Ancestors in composition" and
  "Descendants in composition" from the node context menu, then opens the Entity hierarchy row
  menu's own "Query" group to run "Expand 1 hop", each narrowing the graph via a generated
  `query` param → cleanup.
- [`query-account-boundary.spec.ts`](scenarios/query-account-boundary.md) — account-partitioned
  entity-query draft/applied/picked state: user A selects their real PRIVATE saved query, user B's
  same-browser login excludes it from the backend list and sends a graph request without that query,
  then returning to A restores A's editor/picker/request state; ownerless legacy keys are discarded
  → query and two-user cleanup.
- [`entity-queries.spec.ts`](scenarios/entity-queries.md) — saved entity queries (Port migration
  phase 7, v2.1.0): the same throwaway blueprint pair and three entities as `entity-query.spec.ts`
  under their own `e2e-eqs-*` marker → a MATCH query run on the Entity graph is saved as a new
  private saved query, then edited (Modified badge) → picked on the Entity hierarchy page,
  narrowing it identically → renamed and flipped to Public → a second browser context signed in
  as a throwaway regular user picks the now-public query (labelled with the creator's name),
  sees the two matching nodes and the titled hierarchy frame, and confirms the actions menu
  offers no Save changes/Rename/Delete for a foreign public query (the `LensPicker` disclosure
  split, restated for saved queries) → the
  admin deletes it → cleanup. A second test (2.46.0, the ADMIN check flag): the admin picks a
  throwaway user's public saved query (naming one empty throwaway blueprint) and marks it as a
  check (the Check badge) → the owner's text change through the API removes the mark → the badge
  is gone after a reload → cleanup.
- [`entity-errors.spec.ts`](scenarios/entity-errors.md) — the Ontology Errors report (Port
  migration phase 8, v2.5.0): one throwaway blueprint (a `name` property plus a
  `calculationProperties` entry whose jq expression never compiles) and one entity of it,
  seeded clean and then made stale by a full-replace PUT requiring `name`, plus one throwaway
  PRIVATE saved entity query naming a blueprint identifier that never exists → the report shows
  the entity's Required-missing finding, the blueprint's Calculation-does-not-compile finding,
  and the saved query's Unknown-blueprint finding, each with its localized label → the Stale
  class chip hides and restores the entity's row without touching the other two → hiding every
  blueprint pill removes entity/blueprint rows but retains the broken saved query → Open in graph
  on the saved-query row hands its text to the Entity graph's shared query bar, which reports
  the identical missing-blueprint diagnostic → cleanup. A second test (2.46.0, check queries):
  a throwaway blueprint with two entities and a public saved query matching it → no rows before
  the mark → marked as a check through the API, both entities are rows labelled "Matched by a
  check" with the query's name, the Checks class chip hides and restores them → unmarked, the rows
  are gone → cleanup.
- [`entity-sync.spec.ts`](scenarios/entity-sync.md) — entity source references & re-sync
  (2.9.0, the Port twin of `source-sync.spec.ts`): a throwaway blueprint and entity created
  source-less show "No source" on the Last sync column and a disabled Sync-from-source kebab
  item, setting the URL in the entity editor's Source fieldset turns the column to "Never
  synced", and Sync first asks what to sync (2.91.0), then the sync modal shows the SSRF guard's public-https error against a loopback URL
  with the overwrite disabled; a second, unowned journey refuses a loopback fetch on the
  ontology import page with the same message (the fetch→overwrite happy path deliberately
  stays server-/unit-tested).
- [`entity-sources.spec.ts`](scenarios/entity-sources.md) — Source locations (2.63.0, remote state
  2.64.0): a throwaway blueprint with four entities, two sharing one never-fetched address, one
  carrying a GitHub repository page and one a GitHub file pinned to a commit; the list shows one row
  per address (the entity count, "Never synced", "Not tracked" for an unknown host, the GitHub badge
  with "Not a file" and its hint for the repository page, "Pinned to a commit" for the pinned file —
  the only row that asks for a remote state, by key, with "Check now" offered for it alone — an
  icon link out with `rel="noreferrer"`), the details page opens by the 64-hex key and lists
  exactly the linked entities, Export JSON downloads their bare array, the row menu's Details item
  reaches a location, and deleting a location's last entity turns its page into the "no longer
  exists" state; both pages are axe-scanned. Since 2.91.0 another journey picks a source in use in the
  entity editor and finds that entity's export (all entities preselected) and sync (just this entity
  preselected) asking whether the whole source is meant. Since 2.65.0 a second journey syncs a pinned public
  fixture file: an entity changed in both places waits for a decision, keeping the Toadie version is
  not asked about again and shows in its history, and Delete with "Unlink only" keeps the entities.
- [`changelog.spec.ts`](scenarios/changelog.md) — the what's-new dot on a fresh device
  leads to the changelog via the version stamp and clears once read (no language switching
  — it runs as the seed admin; see `i18n.spec.ts`).
- [`errors.spec.ts`](scenarios/errors.md) — an unresolved reference opens the
  Save-anyway modal (cancel and confirm paths); the waived save's finding shows on the
  Errors page and is repaired in the editor; deleting a referenced target creates a finding
  (hidden/restored by the References error-type pill), which recreating the target clears.
- [`graph-persistence.spec.ts`](scenarios/graph-persistence.md) — a throwaway user's Graph
  layout waits for its complete baseline before enabling mutations; deterministic response
  gates prove load retry, serialized and coalesced full-document PUTs, retained off-screen
  fields, visible save failure, explicit retry of the latest state, and reload persistence.
- [`history.spec.ts`](scenarios/history.md) — a file's change history on the editor: the
  creation entry, then an edit whose sentence names both changed fields while only the
  scalar gets a before/after line (free text is recorded as the bare fact).
- [`entity-history.spec.ts`](scenarios/entity-history.md) — an entity's change history on its
  editor (2.37.0, the Port twin of `history.spec.ts`): the creation entry, then an edit whose
  sentence names the changed envelope field and both properties by their blueprint titles
  while only the valued ones (title, enum) get a from → to line — the markdown property is
  recorded by name only and its text never reaches the section; and an administrator removing a
  pasted value from both entries that recorded it (2.79.0).
- [`entity-links.spec.ts`](scenarios/entity-links.md) — entity pages and shareable links
  (2.44.0): an API-seeded self-related blueprint with a main entity and a target whose identifier
  is deliberately hostile → Copy link in the Entities row menu puts the absolute address on the
  clipboard, a signed-out context opens it through sign-in onto the entity's page (properties,
  link value, no accessibility violations), the relation link opens the target on the query-form
  address whose own Copy link matches the browser's URL, a sign-out/sign-in round trip returns the
  hostile address byte for byte, Edit opens the id-based editor whose own address is unchanged;
  a link matching nothing names its identity and a bare `/entities/view` lands on the list.
- [`entity-review.spec.ts`](scenarios/entity-review.md) — entity review (2.72.0; bulk mark 2.73.0; canvases 2.74.0), six journeys on
  API-seeded `e2e-erev-*` blueprints: an admin changes the Review policy by a day, reloads and
  restores it; marking an entity as reviewed records the admin in its History and leaves its
  content stamp alone, the editor's button is off while the form is dirty; a mark on an entity
  changed since it was opened gets the typed `409` and a Reload; the Entities list shows the due
  and overdue markers (stubbed overlay) by shape, filters by review status, sorts by last review
  and fits 1440 px; a bulk mark from the Bulk change page (the Entities list's review filter
  carried there and cleared with Show all) reviews the selection in one confirm, skips an entity
  deleted meanwhile and leaves one bulk History entry per entity; the Entity graph nodes and the
  Entity hierarchy rows wear the same markers and both canvases filter by review status.
- [`entity-versions.spec.ts`](scenarios/entity-versions.md) — entity versions (2.70.0, field history 2.71.0, restore 2.78.0), six
  journeys on API-seeded `e2e-evers-*` blueprints: an entity changed twice after its creation
  lists three versions newest first with their summaries and compares the two newest (a change
  that differs only in a trailing space carries its "differs only in spaces or line endings"
  note), any older pair by a timeline link (labelled older/newer columns, a line diff of the
  markdown, list members with a sign and a word, an added relation), the unchanged fields on
  request, the whole entity as JSON, and version 1 against the current one from its row menu
  with no accessibility violations; a copied versions link opens the same comparison for a
  signed-out visitor through sign-in, the newest version offers no delete, the administrator
  deletes the version on screen through its dialog (gap row, back to the default comparison,
  focus on the timeline, the old link says it is no longer stored); and the page read in
  Polish (the browser's own language preference) with every plural form of "fields changed",
  the import origin label, the comparison summary and the delete dialog. Since 2.71.0 two more
  journeys and Polish checks: a comparison row's "History of this field" link opens the field's
  history (focus on its heading, the pair kept in the address), whose table shows the value in
  each stored version newest first with "Changed here" only where it changed, "Oldest stored
  version" on the first, a plural summary line, no accessibility violations, the picker keeping
  the pair, the address reproducing it and an unreadable `field=` explained; a History entry's
  "View changes" link opens the comparison of the version it created and disappears once an
  administrator deletes that version. Since 2.78.0 a sixth journey restores version 1 from its row
  menu: the dialog compares now with the restored state (no accessibility violations), the restore
  adds version 3 with the origin "Restored version" and puts focus on the timeline; once the entity that
  version 1 points at is gone the dialog names the relation and offers the editor instead, which
  opens on version 1's values and saves them without the relation; History names the restore. Its
  narrow-screen containment is the third scenario of `responsive-layout`.
- [`entity-bulk-change.spec.ts`](scenarios/entity-bulk-change.md) — bulk change of one field across
  a blueprint's entities (2.38.0, `/entities/bulk-change`): an API-seeded parent with three
  children (an enum Stage, two at alpha, one at beta) → from the Entities page the Bulk change
  link carries the picked child blueprint to the view, the parent's group checkbox selects its
  three children, the modal sets Stage to beta and its preview predicts 2 updates and 1 unchanged,
  Apply reports 2 updated and the finished rows leave the selection, and an updated child's editor
  History names the bulk change with a "Stage: alpha → beta" line; a second journey edits one of
  the to-be-updated children through the API between the preview and the apply: that row comes back
  Stale and stays selected, its API edit is kept, the other updates; a third journey (2.46.0) drops a
  property from a blueprint whose two entities still store it → the field picker lists it under "No
  longer declared" with its count, picking it selects Clear (the only operation), the preview and the
  apply update both entities and the stored key is gone → cleanup. Owns only its own
  `e2e-ebulk-*` rows.
- [`i18n.spec.ts`](scenarios/i18n.md) — the synced per-user language: a throwaway user
  switches to Polish, the choice survives a reload AND a wiped-device re-login (served from
  the stored value), and the admin's English flips it back; seeded accounts stay English.
- [`kinds.spec.ts`](scenarios/kinds.md) — the multi-kind editor journey: a Group (empty
  children), an API (pasted definition), and a Component whose owner/API references resolve
  live; kind badges on the list.
- [`hierarchy.spec.ts`](scenarios/hierarchy.md) — the Hierarchy view at `/hierarchy` (the
  Backstage world's Catalog section): a
  System ⊃ Component ⊃ subcomponent chain nests by most-specific placement, the Files
  filter panel selects what is SHOWN (a filtered-out container stops nesting its children,
  which fall flat to the root), a row's Pin narrows the tree to that entity and its
  descendants until it is unpinned, branches collapse/expand, the tree rows carry the Files Operations menu (download, delete), and a
  deleted parent becomes a MISSING placeholder; throwaway files in this run's namespace.
- [`labels.spec.ts`](scenarios/labels.md) — the label registry: modal validation → create a
  label (values + kinds) → edit → the regular user's read-only view → the editor's
  registry-constrained label pickers on a new Component → the list's label/label-value
  filters (key presence, any-of values) → cleanup; the registry's only in-run writer.
- [`lenses.spec.ts`](scenarios/lenses.md) — Lenses: filter the Files list, save it as a
  named private lens, watch the Modified badge on divergence, apply the same lens on
  Hierarchy, Graph, and Errors, rename it public, delete it; throwaway unique-named files
  and lenses. Dialog actions await entrance completion; mutations match the exact resource
  and status, then wait for the completed UI before continuing or cleaning the next file.
- [`lifecycles.spec.ts`](scenarios/lifecycles.md) — the lifecycles dictionary: seeded values
  → inline grammar validation → append a unique value → the regular user's read-only view →
  the editor's Lifecycle Select on a new Component → removal; the dictionary's only in-run
  writer (append-and-remove, the seeds survive).
- [`hierarchies.spec.ts`](scenarios/hierarchies.md) — the hierarchies dictionary: seeded values
  → inline grammar validation → append a unique value → the regular user's read-only view →
  removal; the dictionary's only in-run writer (append-and-remove, the seed survives).
- [`mfa.spec.ts`](scenarios/mfa.md) — email MFA + the flags surfaces: the /feature-flags
  row switch and per-user editor round-trip a throwaway user's MFA flag; an MFA-enabled
  account signs in through the emailed 6-digit code via Mailpit (local-only skip without it;
  missing Mailpit fails CI).
- [`namespaces.spec.ts`](scenarios/namespaces.md) — the namespaces dictionary: inline grammar
  validation → append two entries → reorder → the regular user's read-only view → removal;
  append-only against the shared document.
- [`ontology-import.spec.ts`](scenarios/ontology-import.md) — bulk ontology import (Phase 6,
  v1.28.0): a mixed batch with a genuine two-blueprint relation/aggregation/mirror cycle (a
  forward aggregation and a forward relation, resolved by the two-pass deferral trick) and two
  out-of-order entities, plus a document naming an unknown blueprint → Check (dry run,
  nothing stored) → Import (real, the cycle lands) → re-import reports Already exists → an
  edit with Replace-existing on reports Updated → Export JSON from both the Blueprints and
  Entities pages → pasting one export and picking the other round-trips as Already exists;
  the blueprint registry's fifth in-run writer.
- [`password-reset.spec.ts`](scenarios/password-reset.md) — the forgot-password flow:
  neutral confirmation + per-email throttle for unknown addresses; the full email roundtrip
  through Mailpit (old credentials survive request/GET; confirmation revokes sessions, enables
  the chosen password, and rejects replay — local-only skip
  without Mailpit; missing Mailpit fails CI).
- [`password-reveal-readiness.spec.ts`](scenarios/password-reveal-readiness.md) — suppress one
  real Show-password click, prove the helper rejects instead of returning the mask, then reveal
  normally, sign in, and delete the throwaway user with retained admin authorization.
- [`graph.spec.ts`](scenarios/graph.md) — the relationship graph draws stored and
  (deletion-orphaned) missing nodes for one per-attempt name stem, faced name + type, with the
  two-namespace canvas clustered inside labelled namespace frames and the unmatched shared
  owner group left out; toggling a relation family (behind the title row's Visibility toggle
  since 2.4.2) prunes the missing nodes it strands;
  collapsing the System hides its component and re-attributes the component's relations to
  the System as dashed edges (the collapsed Expand pill is axe-scanned in place), survives a
  reload (server-side per user), and Expand all undoes it; a throwaway user's Manual layout mode drags a node, separately acknowledges the mode-only
  and exact position-bearing saves, then verifies the position survives a reload; Reset + Auto
  restore the pristine layout document before the user is deleted.
- [`conformance.spec.ts`](scenarios/conformance.md) — ADR conformance (2.39.0, 2.40.0): a throwaway blueprint
  with an in-scope and an out-of-scope entity and a `rules`-scope integration client; the scope
  preview counts the one in-scope entity, two pushed rules (one with a future comply-by, one
  without) reconcile (a bounded poll on `lastReconciledAt`), the in-scope entity's editor lists both
  in its Rules section as Adopting and Unknown while the other shows the empty state, and the
  Conformance page lists them and drills into one; the admin attests the manual rule from the
  entity's Rules section (Passes, a note, a unique https evidence link: `201`, the Compliant chip,
  the evidence link by host, "Review due in N days", no Attest button on the automated row) and the
  rule's drill-down shows the Compliant tile at 1 and a Review column; rules are withdrawn and the
  client revoked in a `finally`. Skips locally without `CONFORMANCE_ENABLED`; fails in CI (the workflow sets it).
  A second test (2.43.0) pushes two hostile MANUAL rules and opens their Attest dialogs in a real browser: 1200
  nested block quotes read as plain text and the dialog stays responsive (typing, Cancel), while link tricks (a
  right-to-left override in a label, an autolink inside a link, a hard break and `<br>` in a label) give exactly
  one anchor per link, none nested, and host hints that are the real hosts in an isolated left-to-right `bdi`.
  A third test (2.45.0, extended 2.89.0): a rule pushed at revision 100 ignores a push at revision 5 (`applied: false`); the admin opens its page,
  **Reset revision** with the choice **Rule only** (`POST …/revision-reset` `200` with body `{floor: "RULE"}`, the waiting badge, the stored rule
  still at 100), **Cancel reset** (`DELETE …/revision-reset` `204`, the badge gone, a push at 5 refused again, still gone after a reload), a second
  reset with the default choice (body `{floor: "BOTH"}`), then the next push at revision 5 applies and a push at 4 does not (the floor is back),
  a reload drops the badge; the rule is withdrawn, the client revoked and the blueprint deleted in a `finally`.
  A fourth test (2.46.0): an attestation made, the entity edited out of the rule's scope and back (observed by bounded polls of its conformance
  rows), the Attest dialog still lists the first review labelled "From an earlier membership, closed" and, after a second review, both newest first.
- [`conformance-runner.spec.ts`](scenarios/conformance-runner.md) — ADR conformance, automated rules (2.41.0): a throwaway
  blueprint with an in-scope entity, two in-scope twins sharing a repository and an out-of-scope one, a `rules` and a
  `report` integration client and one AUTOMATED rule; the runner's due work lists the three in-scope entities as UNKNOWN,
  the REAL `tools/conformance-report/report.sh` (run through Node `execFile`, its key only in the child's environment;
  needs `sh` and `curl` on the machine that runs the spec, as on `ubuntu-latest`) reports a 29-day-old PASS (the row reads
  Stale), then a fresh PASS with evidence (Compliant, "Fresh until", the reporter, the evidence link), a repeated run id
  (DUPLICATE), the twins' repository (AMBIGUOUS_ENTITY, exit 2) and the out-of-scope one (NOT_IN_SCOPE); **Request re-check**
  shows "Re-check requested", the due work lists the entity as RECHECK and a new PASS answers it. The report key is created
  bound to the rule's check id (2.45.0). A second test (2.45.0) has an administrator discount that key's results from the
  Integration clients page: its earlier PASS no longer counts, the entity is due again as UNKNOWN and its Rules row reads
  Unknown with "Discounted result ignored"; counting the results again restores Compliant. Rule withdrawn, clients
  revoked in a `finally`. Skips locally without `CONFORMANCE_ENABLED`; fails in CI.
  A third test (2.46.0): `report.sh` reports a PASS, a FAIL with a message and an ERROR; the entity's Rules row **Result history** button
  opens a dialog listing the three results newest first with their run ids and the message, and Escape returns focus to the button.
- [`conformance-waivers.spec.ts`](scenarios/conformance-waivers.md) — ADR conformance, waivers and overrides (2.42.0): a
  throwaway blueprint with two in-scope entities, a `rules` integration client and one AUTOMATED rule whose override makes one
  entity a manual review; its Rules row reads Manual review with Attest and the dialog shows the override's own instructions
  (the admin attests a failure: Non-compliant) while the other reads Automated with Request re-check; a pushed waiver (`200`
  applied, the same revision again not applied) turns that entity's row Exempt with "Waived until", the days left, the
  reason, the approver and the waiver link, the rule page's Exempt tile reads 1 and the Exempt filter lists it, its **In
  scope** and **Violations** links open the Entity graph on 2 and then 1 entities, the scope preview of a `$rules` query
  answers an `UNSUPPORTED` diagnostic, and an empty waiver set puts the row back to Unknown. Waiver set emptied, rule
  withdrawn and client revoked in a `finally`. Skips locally without `CONFORMANCE_ENABLED`; fails in CI.
- [`integration-clients.spec.ts`](scenarios/integration-clients.md) — an administrator creates an
  integration client with the **Write** scope and captures its one-time API key, with full
  key/reveal/copy access on a narrow screen; the key reads the paged blueprint
  collection through GraphQL, a regular user cannot see or open the management page, and revoking
  the key makes the same GraphQL request return 401; disposable user and client are cleaned up.
  A second test (2.45.0, needs `CONFORMANCE_ENABLED`) creates a **Report** key with a check id (the button waits for one),
  proves its due-work request answers 200 for the bound id and 403 for another, adds a second id through **Edit check ids**
  and sees the key accepted for it; the client is revoked in a `finally`.
- [`round-trip.spec.ts`](scenarios/round-trip.md) — the YAML round-trip: two pasted documents
  dry-run as Would-be-created (the Check button, nothing stored), import as Created, export
  downloads them as one `---`-separated file, and re-importing the export reports every row
  Already exists (nothing overwritten); and, with **Replace existing files**, a changed
  document re-imports as Updated (dry-run: Would be updated), an identical one as Unchanged,
  and the file's History shows the import creation plus one field-level update.
- [`source-sync.spec.ts`](scenarios/source-sync.md) — source references: a file created
  source-less is flagged on the Errors report (No source), setting the URL in the
  editor's Source section clears the flag and turns on the Last-sync column + the Sync
  operation, and the sync modal shows the SSRF guard's public-https error against a
  loopback URL with the overwrite disabled (the fetch→overwrite happy path deliberately
  stays server-/unit-tested).
- [`tags.spec.ts`](scenarios/tags.md) — the tag categories: modal validation → create a
  category (tags + kinds) → edit → the regular user's read-only view → the editor's grouped
  tags picker on a new Component → cleanup; the tag-category registry's only in-run writer.
- [`tiers.spec.ts`](scenarios/tiers.md) — fill-in tiers (2.18.0): two throwaway blueprints and one
  entity each seeded via the API → the blueprint editor's Fill-in tier and "Tier for alpha"
  Selects tier one of them (the JSON preview shows `tiers`) → the Blueprints list's dot and
  Focus "Tier 1" hiding the untiered row → the entity editor's field dots, "Tier 1 incomplete"
  badge and live "Filled through tier 4", and the Focus folding the untiered field behind "Show
  1 more field" → the Entity graph's `$fillTier < 1` query and graph Focus leaving only the
  tiered blueprint's node → cleanup; owns only its own `e2e-tier-*` rows.
- [`sso.spec.ts`](scenarios/sso.md) — single sign-on through the stub identity provider
  (`e2e/stub-idp`, the `e2e/compose.sso.yaml` overlay): a new email signs in from a deep link and
  gets a passwordless account the admin sees badged SSO; the same email as a password account is
  linked and keeps its password; an administrator unlinks an SSO account from its Users row
  and its next SSO sign-in links it again; signing out of Toadie also ends the stub's session
  (silent re-sign-in first, then the form again after the sign-out); cancelling at the provider
  shows the alert; an administrator account is refused. Skips when `/api/v1/login/options` has no SSO locally; fails in CI.
- [`types.spec.ts`](scenarios/types.md) — the per-kind type dictionaries: seeded rows → modal
  validation → append a unique type to the Domain dictionary → the regular user's read-only
  view → the editor's Type Select on a new Domain file → restore; the type registry's only
  in-run writer (append-and-remove, the singletons themselves survive).
- [`url-import.spec.ts`](scenarios/url-import.md) — fetch-from-URL through the real SSRF
  guard: a loopback URL is refused with the uniform public-https error (the happy network
  path deliberately stays server-tested, no external dependency in CI).
- [`users.spec.ts`](scenarios/users.md) — the account lifecycle: create via the one-time
  password reveal → the new user's limited view + self password change → required re-login → promotion →
  deletion → the dead login; own-row protections on the admin's row.
- [`world-switch.spec.ts`](scenarios/world-switch.md) — the sidebar's product world switch
  (v2.3.0): a fresh context lands on Port, checking Backstage navigates to `/hierarchy` and
  swaps the nav leaves, a deep link into the other world flips the radio without an explicit
  switch, a global page (`/changelog`) keeps the last-derived world, `/` redirects to the
  remembered world's home and follows a later switch, the Toadie brand link opens the current
  world's home, and the command palette's actions/placeholder rescope with the world; read-only.

Specs log in with the seeded admin (`admin@toadie.local`, password `changeme`), and use unique
content where they create any — so they don't depend on a clean database or absolute counts.

### Logging in

`helpers.login()` drives the **real login form** (clearing any leftover `toadie.auth.*`
localStorage session first — while one exists, `RedirectIfAuthed` bounces `/login` away and the
form never renders). Development stacks lift the per-IP login bucket
(`security.rateLimit.loginPerMinute`, 1000/min in development vs 10/min in production), so
form-driven logins aren't throttled. When the suite grows enough that per-spec form logins
dominate runtime, port Lettuce's API-minted-session fast path (write the `toadie.auth.*` keys the
SPA itself persists, falling back to the real form) — keep specs whose subject *is* a credential
on the real form driver.

## Deliberately not covered

- **Login lockout (429)** — five failed logins would lock the seed admin for 15 minutes in the
  shared database and poison the rest of the run. Covered by `LoginThrottleTest` /
  `LoginLockoutTest` (server).
- **Token refresh / expiry (clock-driven)** — real expiry needs clock control; covered by server
  tests (`RefreshTest`) and the `web/src/api/api.test.ts` unit tests. (Lettuce additionally
  covers the browser-side refresh behavior via `page.route` fault injection — port
  `error-handling.spec.ts` when the SPA grows surfaces worth failing.)
- **The authz matrix** — covered by the server tests (`GuardsTest`, `AnonymousAccessTest`); E2E
  asserts only user-visible consequences.
- **Dark-mode rendering** — the palette is theme-owned (`web/src/theme.ts`); no e2e asserts
  colors, and there is no visual-regression suite.
- **Responsive / cross-browser / visual automation** — the suite deliberately runs a single
  **Desktop Chrome (chromium) project** only, with no mobile project or screenshot comparison;
  layout relies on Mantine semantics plus the role/label-based locators every spec uses.
  Accessibility gets the `accessibility.spec.ts` axe smoke (structural rules only, with
  `color-contrast` consciously waived).

Reports/artifacts land in `playwright-report/` and `test-results/` (git-ignored).
