# ADR conformance (Hammurabi rules, scope, records and manual attestation, 2.39.0, 2.40.0; hostile instructions, 2.43.0; revision reset, 2.45.0; floor choice and cancel, 2.89.0)

- **Spec**: [tests/conformance.spec.ts](../tests/conformance.spec.ts)
- **Actors**: the seed administrator (`admin@toadie.local`) and one throwaway integration client of
  the **Rules** scope, standing in for Hammurabi (its key is never logged)
- **Owns** (exclusive server-side state): one throwaway blueprint `e2e-conf-…` (a string property
  "Zone") with two entities, one throwaway integration client, and two mirrored rules under
  unique `ADR-<nine digits>` keys — all created and removed (rules pushed as `WITHDRAWN` and
  `deleted`, the client revoked) by the one scenario. The one attestation the journey records stays
  with its (by then closed) record by design: the test deletes no attestation (the retention trim only acts beyond `CONFORMANCE_RESULTS_KEPT`, so the few it makes stay). Skips locally when the stack runs without
  `CONFORMANCE_ENABLED`; fails under `CI` (the workflow sets the flag), the `sso.spec.ts` idiom.

## Scenario: pushed ADR rules reconcile into the Rules section and the Conformance page, and a manual rule is attested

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
7. In the manual rule's row the admin clicks **Attest** (the automated row has no **Attest** button, only
   **Request re-check ADR-…**, which is not clicked),
   waits for the **Attest ADR-…** dialog, chooses **Passes — the entity meets the rule**, types a
   note and a unique `https` evidence link and submits (the `POST` is registered before the click).
   - *Expected*: the instructions ("Look at it.") are shown; `201`; the dialog closes; the row's
     chip reads **Compliant** (no longer Unknown); the evidence link carries the typed `href` and
     `target="_blank"` and reads **Evidence (evidence.example.com)**; the due text matches
     `Review due in N days` (never an exact N — a run may cross UTC midnight); the automated row
     still has no **Attest** button.
8. The admin opens the out-of-scope entity's editor.
   - *Expected*: the Rules section shows **"No ADR rule applies to this entity."** and neither rule.
9. The admin opens `/ontology/conformance`.
   - *Expected*: both rules are listed with their names.
10. They open the first rule's page from its key.
   - *Expected*: the summary's **In scope** and **Adopting** tiles read 1; the records table
     holds the in-scope entity with an **Adopting** chip and not the out-of-scope one.
11. They open the manual rule's page.
    - *Expected*: the **Compliant** tile reads 1; the records table has a **Review** column and the
      in-scope entity's row shows **Compliant** and the due text.
12. In a `finally` (so a failed assertion leaves nothing behind) the journey pushes both rules
    again as `WITHDRAWN` with `deleted: true` at the next revision, revokes the client, then
    deletes both entities and the blueprint.

## Scenario: hostile rule instructions render safely in the Attest dialog

A MANUAL rule's `instructions` are Markdown authored in another application (2.43.0: rendered through
`components/RuleInstructions.tsx`). Happy-dom cannot see the layout, bidi and stack-depth failures this
guards, so a real browser pins them. The journey uses its own throwaway blueprint `e2e-conf-md-…`, one
entity, one `rules`-scope integration client and TWO MANUAL rules under unique `ADR-<nine digits>` keys
(all removed in a `finally`, the rules pushed as `WITHDRAWN` and `deleted`); like the first scenario it
skips locally without `CONFORMANCE_ENABLED` and fails under `CI`.

1. The admin signs in, probes `GET /api/v1/conformance/status` and, through the API, creates the
   blueprint, the entity and the client; the key pushes the two rules and a bounded poll waits for the
   reconciler to have run over both.
   - *Expected*: `201`/`200` throughout; both rules reconciled.
2. The admin opens the entity's editor and clicks **Attest** on the first rule, whose instructions are
   `Rotate the <service-name>-tls secret.` followed by 1200 nested block quotes.
   - *Expected*: the dialog opens (no crash); the instructions region shows the text as written —
     the tag-shaped words intact, a run of `>` characters, no `blockquote` element; typing a note works;
     **Cancel** closes the dialog.
3. The admin clicks **Attest** on the second rule, whose instructions hold a link whose label ends in a
   right-to-left override over the address `https://moc.elpmaxe.ibarummah.evil.example/adr/7`, a
   link whose label contains an autolink (`https://hammurabi.example/adr/7`) over `https://evil.example/login`,
   a link whose label has a hard break and a `<br>`, and a line of two links
   (`Docs` over `https://hammurabi.example/docs`, `Open the review form` over `https://evil.example/review`)
   wrapped in right-to-left marks. Since 2.45.0 a push carrying a raw bidirectional control is a `400`
   (T-CR-11), so the override and the marks arrive as Markdown character references (`&#x202E;`, `&#8236;`,
   `&rlm;`), which the Markdown parser decodes.
   - *Expected*: the region's text holds none of the 14 bidirectional controls (the renderer strips the decoded
     ones); exactly five anchors and none nested; no `<br>` in the region; the five host hints read,
     in order, `(moc.elpmaxe.ibarummah.evil.example)`, `(evil.example)`, `(third.example)`, `(hammurabi.example)`
     and `(evil.example)` — the real hosts, each in a left-to-right `bdi` whose computed `unicode-bidi` is
     `isolate`; every anchor is `dir="ltr"`, opens a new tab (`target="_blank"`, `rel` with `noopener`) and its
     accessible name ends with "opens in a new tab"; on the right-to-left line each hint's bounding box starts
     at the right edge of its OWN label (within 24 px) and on its centre line, so "Open the review form" is
     never painted beside `(hammurabi.example)`; typing a note works and **Cancel** closes the dialog.
4. In a `finally` the journey withdraws both rules, revokes the client and deletes the entity and the blueprint.

## Scenario: an administrator resets a rule stuck on a high revision, cancels the reset, and after a new reset the next push applies

The mirror is last-writer-wins on `revision`, so a rule once pushed at a far-too-high revision ignores every later
push (2.45.0, V57). Since 2.89.0 the reset names the floor it lifts and a waiting reset can be cancelled. The journey
uses its own throwaway blueprint `e2e-conf-reset-…`, one `rules`-scope integration client and ONE rule under a unique
`ADR-<nine digits>` key; like the others it skips locally without `CONFORMANCE_ENABLED` and fails under `CI`.

1. The admin signs in, probes `GET /api/v1/conformance/status`, creates the blueprint and the client, and the
   key pushes the rule at revision 100, then again at revision 5.
   - *Expected*: `200`; the first push `applied: true` at revision 100; the second `applied: false` and still
     answering revision 100 (the rule is stuck).
2. The admin opens the rule's page `/ontology/conformance/{key}`.
   - *Expected*: the heading is the key; there is a **Reset revision** button, and neither a "Revision reset —
     waiting for the next push" badge nor a **Cancel reset** button.
3. The admin clicks **Reset revision**, waits for the **Reset the revision of {key}** dialog, picks **Rule only** and
   confirms (the `POST /api/v1/conformance/rules/{key}/revision-reset` is registered before the click).
   - *Expected*: the dialog names "stored at revision 100" and offers **Rule and waivers** checked by default; the
     `POST` is `200` and carries `{"floor":"RULE"}`; the dialog closes; the gray "Revision reset — waiting for the
     next push" badge shows; the machine read of the rule still answers revision 100 and the old name (the reset
     changes nothing stored).
4. The admin clicks **Cancel reset** beside the badge, waits for the **Cancel the reset of {key}** dialog and confirms
   (the `DELETE …/revision-reset` is registered before the click); the key pushes revision 5 again; the admin reloads.
   - *Expected*: the `DELETE` is `204`; the dialog closes; the badge and the **Cancel reset** button are gone; the
     push is `applied: false` and still answers revision 100 (the floor is back); after the reload there is still
     no badge.
5. The admin clicks **Reset revision** again and confirms with the default choice.
   - *Expected*: the `POST` is `200` and carries `{"floor":"BOTH"}`; the dialog closes; the badge shows again.
6. The key pushes revision 5 with a new name, then revision 4.
   - *Expected*: revision 5 is `applied: true` and the rule now reads revision 5 and the new name; revision 4 is
     `applied: false` and still answers 5 (the floor is back).
7. The admin reloads the page.
   - *Expected*: the new name is shown and the waiting badge is gone.
8. In a `finally` the journey withdraws the rule (`WITHDRAWN`, `deleted: true`, the next revision), revokes the
   client and deletes the blueprint.

## Scenario: earlier reviews survive leaving and re-entering a rule's scope

- **Owns**: one throwaway blueprint `e2e-conf-hist-…` (a string property "Zone") with one entity, one **Rules**
  integration client and one MANUAL rule scoped `Zone = 'in'`, all removed in a `finally` (the rule is pushed as
  `WITHDRAWN` and `deleted`). The two reviews stay with their records by design.

1. The admin signs in and probes `GET /api/v1/conformance/status` (CI must see `enabled: true`; locally a disabled
   stack skips).
2. Through the API the admin creates the blueprint, the entity (Zone `in`) and the client; the key pushes the rule
   and the journey polls (bounded) until the entity's `GET /api/v1/entities/{id}/conformance` has one row.
3. The admin records a first review through the API.
   - *Expected*: `201`.
4. The entity is edited to Zone `out`, then back to `in` (an entity write wakes the reconciler, so each move is
   observable by a bounded poll of the same read: 0 rows, then 1 row).
   - *Expected*: the entity left the scope (its record closed) and re-entered it (a NEW record).
5. The admin opens the entity editor and the **Attest** dialog of the rule.
   - *Expected*: **Earlier reviews** lists the first review (its note) with the dimmed line **From an earlier
     membership, closed …**.
6. The admin records a second review in the dialog (Passes, a note) and reopens it.
   - *Expected*: the `POST` is `201`; **Earlier reviews** lists two items, newest first: the second review with no
     label, the first one still labelled as an earlier membership's.
7. A `finally` withdraws the rule, revokes the client and deletes the entity and the blueprint.

## Not covered here (and why)

- **Stale, the attestation refusals (`404`/`409`/`400`/`413`/`429`) and
  the S3 time travel** — the status derivation is pinned by the server suite
  (`ConformanceManualStatusTest`, `ConformanceAttestationTest`), the dialog's states by its Vitest
  suite; a STALE record needs a cadence to elapse, so it is checked by hand
  (`.claude/docs/testing.md` "Conformance S3 time travel").
- **Ordering, bounds, scope health codes, the reconciler's schedule and retries, the status
  derivation, automated results and waivers (their own journeys: `conformance-runner.md`, `conformance-waivers.md`) and every `403`/`404`/`400` of the machine surface** —
  pinned by the server suite (`ConformanceIntegrationTest`, `ConformanceReconcilerTest`,
  `ConformanceStatusTest`, `ConformanceRoutesTest`, …) against owned fixtures; the SPA's states
  (failed loads, the flag off, paging, filters) by the co-located Vitest suites. E2E sticks to the
  one journey that proves push → reconcile → read wired end to end.
- **Other readers of the shared mirror.** A rule list is workspace-wide; the spec asserts only its
  own unique keys and never an absolute count.
