# ADR conformance, waivers and overrides (Exempt, per-entity enforcement, graph links, 2.42.0)

- **Spec**: [tests/conformance-waivers.spec.ts](../tests/conformance-waivers.spec.ts)
- **Actors**: the seed administrator (`admin@toadie.local`) and one throwaway integration client of the
  **Rules** scope standing in for Hammurabi (its key never appears in a title, a log or an assertion message)
- **Owns** (exclusive server-side state): one throwaway blueprint `e2e-waiv-…` (string property "Zone") with
  two in-scope entities (A, which gets the waiver, and B, which the rule overrides), one throwaway
  integration client and one AUTOMATED rule under a unique `ADR-<nine digits>` key with a unique check id
  and one override (B, MANUAL, with its own instructions) — all created and removed (the waiver set pushed
  as `[]`, the rule pushed as `WITHDRAWN` and `deleted` with `overrides: []`, the client revoked) by the one
  scenario. B's attestation stays with its (by then closed) record by design: the test deletes no attestation (the retention trim only acts beyond `CONFORMANCE_RESULTS_KEPT`, so the few it makes stay). Skips locally when the stack runs without `CONFORMANCE_ENABLED`; fails
  under `CI` (the workflow sets the flag).

## Scenario: a pushed waiver turns an entity Exempt, an override is honoured, and the rule page opens its entities in the Entity graph

1. The admin signs in and probes `GET /api/v1/conformance/status`.
   - *Expected*: in CI it must be `{enabled: true}`; locally a disabled stack skips the test.
2. Through the API the admin creates the blueprint, the two entities and the `rules` integration client.
   - *Expected*: `201` for each; the client carries the scope `rules`.
3. With the rules key the journey pushes the ACTIVE AUTOMATED rule (freshness window 7 days, no `complyBy`)
   whose `overrides` make B a MANUAL review with its own instructions, and polls its `GET` (bounded, every
   two seconds) until `lastReconciledAt` is set.
   - *Expected*: `200` and `applied: true`; the reconciler has run over the rule.
4. The admin opens A's editor.
   - *Expected*: the **Rules** row shows **Automated**, **Unknown** and **Request re-check**, and no **Attest**.
5. The admin opens B's editor and clicks **Attest ADR-…**.
   - *Expected*: the row shows **Manual review** and **Unknown**, with no re-check button; the dialog shows
     the OVERRIDE's instructions (not the rule's, which has none). The admin chooses **Fails**, writes a
     note and submits (the `POST` registered before the click): `201`, the dialog closes and the row reads
     **Non-compliant**.
6. With the rules key the journey pushes a waiver set for A (`until` thirty days ahead) at revision 1, then
   the same revision again.
   - *Expected*: `200 {key, revision: 1, applied: true}`, then `200 {key, revision: 1, applied: false}`.
7. The admin reloads A's editor.
   - *Expected*: the row reads **Exempt** (no longer Unknown) with **Waived until …**, "N days left", the
     reason, **Approved by** and the approver's name, and the link **Open waiver (host)** whose `href` is
     the pushed address, `target=_blank` and whose accessible name ends "opens in a new tab". No reconcile
     is waited for: the status is derived when it is read.
8. The admin opens the rule's page.
   - *Expected*: the **In scope** tile reads 2, **Exempt** 1 and **Non-compliant** 1; the records table has a
     **Mode** column (A **Automated**, B **Manual review**); choosing **Exempt** in the Status filter keeps
     A (with its waiver note) and hides B.
9. The admin clicks the page's **In scope** link, then (from the rule page again) **Violations**.
   - *Expected*: each opens the Entity graph with its `$rules` / `$violations` query run: the first shows
     both entities, the second only B (an Exempt record is never a violation).
10. With the rules key the journey previews a scope that reads `$rules`.
    - *Expected*: `200` and an `UNSUPPORTED` diagnostic (a scope may not read the conformance fields).
11. It pushes the empty waiver set at revision 2 and the admin reloads A's editor.
    - *Expected*: `200 applied: true`; the row reads **Unknown** again, with no **Exempt** chip and no
      waiver note.
12. In a `finally` (so a failed assertion leaves nothing behind) the journey pushes `[]` at the next waiver
    revision, pushes the rule as `WITHDRAWN` with `deleted: true` and `overrides: []` at the next revision,
    revokes the client, then deletes the entities and the blueprint.

## Not covered here (and why)

- **Waiver bounds and refusals** (one waiver per entity, dates, text limits, the 4 MiB body, the stored-text
  cap's typed `400`, `404` for a key never pushed, a stale revision) — pinned by the server suite
  (`ConformanceWaiverValidationTest`, `ConformanceWaiversTest`, `ConformanceWaiverConcurrencyTest`,
  `ConformanceIntegrationTest` against the contract fixtures).
- **Expiry by elapsed time** — a waiver ends the day after its `until`, which no e2e can wait for; the
  server suite moves the feature clock, and the manual "Conformance S5" check in
  `.claude/docs/testing.md` back-dates a stored waiver on a disposable stack.
- **MCP tools** `list_rules`, `rules_for_entity` and `rule_summary` — pinned by `IntegrationMcpConformanceTest`.
- **Override matrix** (same-mode overrides, a check id of its own, a renamed entity following at the next
  cycle, `/due` and `MODE_MISMATCH` under an override) — `ConformanceOverridesTest` and its neighbours.
- **Other readers of the shared mirror.** The spec asserts only its own unique keys and entities, never an
  absolute count.
