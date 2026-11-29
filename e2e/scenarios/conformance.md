# ADR conformance (Hammurabi rules, scope and records, 2.39.0)

- **Spec**: [tests/conformance.spec.ts](../tests/conformance.spec.ts)
- **Actors**: the seed administrator (`admin@toadie.local`) and one throwaway integration client of
  the **Rules** scope, standing in for Hammurabi (its key is never logged)
- **Owns** (exclusive server-side state): one throwaway blueprint `e2e-conf-…` (a string property
  "Zone") with two entities, one throwaway integration client, and two mirrored rules under
  unique `ADR-<nine digits>` keys — all created and removed (rules pushed as `WITHDRAWN` and
  `deleted`, the client revoked) by the one scenario. Skips locally when the stack runs without
  `CONFORMANCE_ENABLED`; fails under `CI` (the workflow sets the flag), the `sso.spec.ts` idiom.

## Scenario: pushed ADR rules reconcile into the in-scope entity's Rules section and the Conformance page

1. The admin signs in and probes `GET /api/v1/conformance/status`.
   - *Expected*: in CI it must be `{enabled: true}`; locally a disabled stack skips the test.
2. Through the API the admin creates the blueprint, an entity with Zone `in` and one with Zone
   `out`, and an integration client with scope `rules`.
   - *Expected*: `201` for each; the client carries `scope: "rules"`.
3. With the key, the journey previews the scope query `Zone = 'in'` over the throwaway blueprint.
   - *Expected*: `200`, no diagnostics, `total` 1.
4. The journey pushes two ACTIVE rules over `PUT /integration/conformance/v1/rules/{key}`: one
   automated with a `complyBy` a year ahead, one manual with none, both with the same scope.
   - *Expected*: `200` and `applied: true` for each.
5. It polls each rule's `GET` (a bounded poll, every two seconds) until `lastReconciledAt` is set.
   - *Expected*: the reconciler has run over both rules.
6. The admin opens the in-scope entity's editor.
   - *Expected*: the **Rules** section lists both rules (key, name, mode) — the first with an
     **Adopting** chip, the second with an **Unknown** chip.
7. The admin opens the out-of-scope entity's editor.
   - *Expected*: the Rules section shows **"No ADR rule applies to this entity."** and neither rule.
8. The admin opens `/ontology/conformance`.
   - *Expected*: both rules are listed with their names.
9. They open the first rule's page from its key.
   - *Expected*: the summary's **In scope** and **Adopting** tiles read 1; the records table
     holds the in-scope entity with an **Adopting** chip and not the out-of-scope one.
10. In a `finally` (so a failed assertion leaves nothing behind) the journey pushes both rules
    again as `WITHDRAWN` with `deleted: true` at the next revision, revokes the client, then
    deletes both entities and the blueprint.

## Not covered here (and why)

- **Ordering, bounds, scope health codes, the reconciler's schedule and retries, the status
  derivation, waivers/results (later phases) and every `403`/`404`/`400` of the machine surface** —
  pinned by the server suite (`ConformanceIntegrationTest`, `ConformanceReconcilerTest`,
  `ConformanceStatusTest`, `ConformanceRoutesTest`, …) against owned fixtures; the SPA's states
  (failed loads, the flag off, paging, filters) by the co-located Vitest suites. E2E sticks to the
  one journey that proves push → reconcile → read wired end to end.
- **Other readers of the shared mirror.** A rule list is workspace-wide; the spec asserts only its
  own unique keys and never an absolute count.
