# ADR conformance, automated rules (runner results, freshness, re-check, 2.41.0)

- **Spec**: [tests/conformance-runner.spec.ts](../tests/conformance-runner.spec.ts)
- **Actors**: the seed administrator (`admin@toadie.local`), one throwaway integration client of the
  **Rules** scope standing in for Hammurabi, and one of the **Report** scope standing in for a CI runner
  (its key is passed ONLY in the environment of the `report.sh` child process and never logged)
- **Owns** (exclusive server-side state): one throwaway blueprint `e2e-run-…` (string properties "Zone"
  and "Repository") with four entities (one in scope, two in-scope twins sharing a repository, one out of
  scope), two throwaway integration clients and one AUTOMATED rule under a unique `ADR-<nine digits>` key
  with a unique check id — all created and removed (the rule pushed as `WITHDRAWN` and `deleted`, both
  clients revoked) by the one scenario. The runner results the journey reports stay with their (by then
  closed) record by design: the test deletes no result (the retention trim only acts beyond `CONFORMANCE_RESULTS_KEPT`, so the few it makes stay). Skips locally when
  the stack runs without `CONFORMANCE_ENABLED`; fails under `CI` (the workflow sets the flag).
- **Runs the real kit**: `tools/conformance-report/report.sh` (POSIX `sh` plus `curl`) through Node's
  `execFile`, with `TOADIE_URL` set to the Playwright origin. The spec runs on the machine that drives
  the browser, not inside the stack, so `sh` and `curl` must exist there: both are on the
  `ubuntu-latest` runner `.github/workflows/e2e.yml` uses, and on a developer machine.

## Scenario: an automated rule gets runner results, goes stale and fresh again, and a re-check is requested and answered

1. The admin signs in and probes `GET /api/v1/conformance/status`.
   - *Expected*: in CI it must be `{enabled: true}`; locally a disabled stack skips the test.
2. Through the API the admin creates the blueprint, the four entities (before the push, so the
   reconcile cycle also refreshes the repository index) and the two integration clients.
   - *Expected*: `201` for each; the clients carry the scopes `rules` and `report`; the report client is
     created bound to the rule's check id (a `report` key must name 1-50 check ids since 2.45.0) and echoes it.
3. With the rules key the journey pushes one ACTIVE AUTOMATED rule (freshness window 7 days, no
   `complyBy`) and polls its `GET` (bounded, every two seconds) until `lastReconciledAt` is set.
   - *Expected*: `200` and `applied: true`; the reconciler has run over the rule.
   - The repository index lands at the END of the cycle, after `lastReconciledAt` commits, so the journey
     then polls the due work (bounded) until all three in-scope entities are listed and the in-scope
     entity's `repository` equals its normalised address.
4. With the report key the journey reads `GET /integration/conformance/v1/due?checkId=…`.
   - *Expected*: `200`; exactly the three in-scope entities, each with the reason `UNKNOWN`, and the
     in-scope entity's normalised repository address; the out-of-scope entity is not listed.
5. The admin opens the in-scope entity's editor.
   - *Expected*: the **Rules** row shows the rule's name, **Automated**, the **Unknown** chip and
     **Not checked yet**.
6. The journey runs `report.sh` with a PASS checked 29 days ago, naming the entity by repository.
   - *Expected*: exit code 0 and `ADR-… <check>: ACCEPTED`; after a reload the chip reads **Stale**
     with a **Stale since …** line.
7. It runs `report.sh` again with a PASS now (a new run id), an evidence link and a message.
   - *Expected*: exit 0, `ACCEPTED`; after a reload the chip reads **Compliant** (no longer Stale),
     **Fresh until …**, `by <the report client's name>`, the message, and the evidence link with the
     typed `href`.
8. It repeats the previous command with the same run id, then reports for the twins' shared
   repository, then for the out-of-scope entity's repository.
   - *Expected*: the repeat exits 0 with `DUPLICATE`; the twins exit 2 with `AMBIGUOUS_ENTITY`; the
     out-of-scope entity exits 0 with `NOT_IN_SCOPE`.
9. In the entity's Rules row the admin clicks **Request re-check ADR-…** (the `POST` is registered
   before the click).
   - *Expected*: `200`; the row reads **Re-check requested …** and the button is gone; the due work now
     lists the entity with the reason `RECHECK` (the two twins stay `UNKNOWN`).
10. The journey runs `report.sh` with a new PASS (a new run id; `checkedAt` 30 seconds ahead so a small
    clock difference between this host and the stack cannot place it before the request).
    - *Expected*: exit 0, `ACCEPTED`; the entity leaves the due work; after a reload the row is
      **Compliant**, without the pending text, and offers **Request re-check** again.
11. In a `finally` (so a failed assertion leaves nothing behind) the journey pushes the rule again as
    `WITHDRAWN` with `deleted: true` at the next revision, revokes both clients, then deletes the four
    entities and the blueprint.

## Scenario: an administrator discounts a runner key's results and the record becomes due again

- **Owns**: one throwaway blueprint `e2e-disc-…` with one entity, one **Rules** and one **Report**
  (bound to the rule's check id) integration client and one AUTOMATED rule, all removed in a `finally`.
  Skips locally without `CONFORMANCE_ENABLED`; fails under `CI`.

1. Through the API the admin creates the blueprint, the entity (with its repository address) and the two
   clients; the rules key pushes an ACTIVE AUTOMATED rule scoping every entity of the blueprint. The
   journey polls (bounded) until the rule is reconciled and the due work carries the entity's address.
2. `report.sh` reports a PASS for the entity by repository.
   - *Expected*: exit 0, `ACCEPTED`; the entity leaves the due work; its **Rules** row reads
     **Compliant** with no discount badge.
3. The admin opens **Integration clients**, finds the report key (its **Check ids** column shows the
   bound id) and chooses **Discount the results of …** from the row menu, then confirms.
   - *Expected*: the `PUT …/results-discount` answers `200`; the row's status shows **Results
     discounted**.
4. The journey reads the due work again and the admin reloads the entity editor.
   - *Expected*: the entity is due again with the reason `UNKNOWN`; its Rules row reads **Unknown**
     with the **Discounted result ignored** badge.
5. The admin chooses **Count the results of … again** and confirms.
   - *Expected*: `200`; the entity leaves the due work, and its Rules row reads **Compliant** with the
     badge gone (the result was never deleted, only ignored).
6. A `finally` withdraws the rule, revokes both clients and deletes the entity and the blueprint.

## Scenario: a runner's result history reads back in the Rules section

- **Owns**: one throwaway blueprint `e2e-hist-…` (a string property "Repository") with one entity, one **Rules** and
  one **Report** (bound to the rule's check id) integration client and one AUTOMATED rule, all removed in a
  `finally`. The three results the journey reports stay with their record by design. Skips locally without
  `CONFORMANCE_ENABLED`; fails under `CI`.

1. Through the API the admin creates the blueprint, the entity (with its repository address) and the two clients;
   the rules key pushes the rule and the journey polls (bounded) until the due work carries the entity's address.
2. `report.sh` reports a PASS, then a FAIL with the message "two violations found", then an ERROR, each with its own run id.
   - *Expected*: exit 0 and `ACCEPTED` for each.
3. The admin opens the entity editor and presses **Result history {key}** on the AUTOMATED row.
   - *Expected*: the **Result history {key}** dialog lists three rows, newest first: **Check error** (third run id),
     **Failed** (second run id and the message), **Passed** (first run id); no "Discounted result ignored" badge.
4. The admin presses Escape.
   - *Expected*: the dialog closes and focus returns to the row's own **Result history** button.
5. A `finally` withdraws the rule, revokes both clients and deletes the entity and the blueprint.

## Not covered here (and why)

- **The `report.sh` argument and exit-code matrix, key handling and the action's script-injection resistance** —
  covered Docker-free by the behavioural tests of the "conformance runner kit" suite in
  `web/src/test/infrastructure.test.js`: the real script under `sh` (and `dash`) against a loopback fake
  Toadie for every answer's exit code (0, 2, 3, 4, including `408`, `413` and `429` with `Retry-After`), the
  single bearer header and the JSON body; a `curl` stub proving the key is only on its stdin; the refusal
  matrix where `curl` never runs (non-local `http`, a bad key, both entity forms, a repeated option, a bad
  `--checked-at`); and the action's `run:` block with hostile input. Not covered by either layer: the
  Actions runtime itself (a workflow using the action is not executed here).
- **The server's side of the refusals** — the HTTP refusals of `/due` and `/results`
  (`400`/`401`/`403`/`404`/`408`/`413`/`429`, the row budgets), the row statuses `INVALID`, `UNKNOWN_RULE`,
  `UNKNOWN_ENTITY`, `MODE_MISMATCH`, `RULE_NOT_ACTIVE`, an `ERROR` verdict and a FAIL's Non-compliant
  status are pinned by the server suite (`ConformanceReportTest`, `ConformanceReportValidationTest`,
  `ConformanceDueTest`, `ConformanceRecheckTest`, `ConformanceAutomatedStatusTest`); the SPA's cells by
  their Vitest suites. E2E sticks to the one journey that proves runner → results → freshness → re-check
  wired end to end through the real script.
- **Staleness by elapsed time** — a result goes stale because its `checkedAt` is old (the journey
  reports one 29 days back); waiting out a window is covered by the manual "Conformance S4 time travel"
  check in `.claude/docs/testing.md`.
- **Other readers of the shared mirror.** The spec asserts only its own unique keys, check id and
  entities, never an absolute count.
