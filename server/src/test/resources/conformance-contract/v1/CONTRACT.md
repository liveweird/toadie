# The Hammurabi–Toadie conformance contract (`conformance/v1`)

**Status:** implemented by Hammurabi 1.7.0 and Toadie 2.42.0 (2026-12-01). Every joint check (S1–S6) passed against the real services,
S6's security reviews of both sides included (Toadie's fixes shipped in 2.42.1, with no contract change). **Contract version:** `conformance/v1`, with these agreed change requests:
- H-CR-1 (`deleted` on the rule push), T-CR-1 (OpenAPI coverage of the integration paths) and T-CR-2 (the records page wrapper);
- CR-A (the entity identity grammar, 6.2), CR-B (the registry-full problem type, 6.4) and T-CR-3 (the MANUAL records fixture, 6.11);
- H-CR-2 (deep links, 6.12, documentation only), T-CR-4 (an optional `detail` on refused result rows, 6.9) and T-CR-5 (`DUPLICATE` is per
  reporting key, 6.9);
- H-CR-3 (the stored revision in the 6.5 answer), CR-C (the 6.5 bounds), T-CR-6 (the non-null `waiver` on a 6.7 row) and T-CR-7 (the 6.5 size
  caps);
- T-CR-8 (one canonical repository address for the HTTPS, HTTP and SSH forms, 6.2), T-CR-9 (a `report` key bound to its check ids,
  6.1), T-CR-10 (a result row may name its entity by `id`, 6.2 and 6.9) and T-CR-11 (no bidirectional control characters in a rule's
  `name`, `url` and `instructions`, 6.4). Toadie implements them in 2.45.0. T-CR-8 to T-CR-10 change nothing Hammurabi sends or
  reads; T-CR-11 narrows what a rule push may carry.
- T-CR-12 (a bounded wait before the contention `429` of 6.3, which then carries `Retry-After`). Toadie implements it in 2.48.0. It changes
  nothing Hammurabi sends and no body it reads.
- A-CR-1 (a `NOT_APPLICABLE` verdict on a runner's result, deriving a seventh current status; 5.4, 6.6–6.11). Hammurabi accepts it in
  1.9.3 and Toadie stores, derives and serves it in 2.52.0 (2026-12-07); a runner sends it only once both have shipped.
- T-CR-13 (one answer for every rule outside a bound `report` key's reach, 6.9) and T-CR-14 (no raw bidirectional control characters in
  an `ACTIVE` rule's `scope.query`, 6.3 and 6.4). Toadie implements them in 2.90.0. T-CR-13 changes nothing Hammurabi sends or reads;
  T-CR-14 narrows what a rule push may carry.

**Mirrored byte-for-byte.** This file sits beside the contract fixtures in BOTH repositories, at
`server/src/test/resources/conformance-contract/v1/CONTRACT.md` in `~/Sources/hammurabi` and in `~/Sources/toadie`, and the two copies are
identical (`cmp`).

**Changing the contract.**
- The contract is frozen. A change starts as a change request (what, why, its impact on the other side) that the user approves.
- Both repositories then change this file and the affected fixtures together, byte-identical.
- A change that breaks compatibility starts `conformance/v2`; it never edits v1 in place.
- Each repository's own `CLAUDE.md`, docs and conventions apply in full. Each repository's docs describe how its side implements this contract.

**Where this came from.** This file is extracted from the design that planned the work (`ADR-CONFORMANCE-DESIGN.md`, retired once both sides
shipped). The section numbers are the design's, kept so the code's references (`CONTRACT.md` 6.5 and so on) still resolve. Sections 1, 4 and
7–11 are not carried over: the goals, the architecture, each repository's work plan, the phases and the parallel-development rules.

---

## 2. Vocabulary

| Term | Meaning |
|---|---|
| **Rule** | An ADR that carries an *Applies to* section. Its key is the ADR key (`ADR-0042`). |
| **Scope query** | The Toadie entity query in the ADR's *Applies to* section. Its `RETURN` set is the rule's scope. |
| **Scope** | The set of active Toadie entities the scope query returns right now. |
| **Enforcement** | The ADR's policy: the mode (`AUTOMATED` or `MANUAL`) plus its parameters, and the optional *comply-by* date. |
| **Conformance record** | One (rule × entity) pair while the entity is in scope. It holds the membership dates, results and attestations. |
| **Result** | One verdict for a record: `PASS`, `FAIL` or `ERROR`. It comes from a runner (automated) or a person (manual attestation). |
| **Runner** | An external process (a CI job, a scanner, a script) holding a Toadie integration key with the `report` scope. |
| **Waiver** | A decision, approved in Hammurabi, that exempts one entity from one rule until a date. |
| **Status** | The derived current state of a record (section 5.4). It is never stored. |

## 3. Ownership split

| Concern | System of record | Read by |
|---|---|---|
| Rule text, scope query, enforcement policy, per-asset mode overrides | **Hammurabi** (part of the ADR, reviewed and historied) | Toadie (a read-only mirror) |
| Waivers (request, decision, expiry) | **Hammurabi** (a decision, made by the ADR's Approver) | Toadie (a mirror) |
| Evaluating the scope query, scope membership, results, attestations, the derived status | **Toadie** (the query engine and the assets live there) | Hammurabi (summaries, through the API) |
| Asset ownership (`$team`) | **Toadie** | both |

**Dependency direction: Hammurabi → Toadie only.**
- Hammurabi pushes rules and waivers, previews scope queries and reads summaries.
- Toadie never calls Hammurabi. It stores each rule's `url` and links to it.
- So Toadie gains **no outbound HTTP** (its "two homes for outbound HTTP" invariant is unchanged).
- Hammurabi gains its **first** server-initiated HTTP call, to an operator-configured Toadie base URL (Hammurabi: `security.md` "Outbound HTTP calls").

## 5. Domain model

### 5.1 The rule (in Hammurabi, on the ADR)

Two new, optional parts of the ADR. **An ADR without *Applies to* is an ordinary ADR**, and nothing is pushed for it.

- **Applies to**
  - `scopeQuery`: Toadie query text, 1–2000 characters (Toadie's `MAX_QUERY_LENGTH`).
  - It must pass Toadie's check (section 6.3) before the ADR may enter `IN_REVIEW`.
  - It is stored **as text inside the ADR, never as a reference to a Toadie saved query**. A saved query can be edited by its
    creator, and that would silently change a rule's scope outside review.
- **Enforcement**
  - `mode`: `AUTOMATED` or `MANUAL`.
  - For `AUTOMATED`:
    - `checkId`: `^[a-z0-9][a-z0-9._-]{0,63}$`, the name runners report under;
    - `freshnessDays`: 1–365. A result older than this is stale.
  - For `MANUAL`:
    - `cadenceDays`: 7–730;
    - `instructions`: Markdown, ≤ 4000 characters — what the reviewer checks.
  - `complyBy`: an optional date. Until it passes, a record that is not `PASS` shows `ADOPTING`, not `NON_COMPLIANT`.
- **Overrides**
  - At most 200. Each is `{entity: {blueprint, identifier}, mode, automated? | manual?}`.
  - An override changes one asset's mode, for example a legacy service reviewed by hand under an otherwise automated rule.

**Editing rules** (Hammurabi decides the details in its own `adr-model.md`; this is the requirement):
- *Applies to*, *Enforcement* and *Overrides* follow the **content freeze**: they are freely editable while the ADR is pre-active.
- Once the ADR is `ACTIVE`, the **Approver or ADMIN** may amend them, with a required reason. Each amendment is recorded as a
  history event. This lets a scope broken by a blueprint rename be fixed without a successor ADR. Open decision D3.

### 5.2 The mirror (in Toadie)

Toadie stores the latest pushed rule document (section 6.4) and the latest waiver set (section 6.5) per rule key.
- **Ordering:** a push carrying a Hammurabi `revision` ≤ the stored one changes nothing. The mirror is last-writer-wins on `revision`.
- **Enforcing:** only a rule whose mirrored `status` is `ACTIVE` is enforced.
- **Closing:** a rule pushed as `EXPIRED`, `WITHDRAWN` or `SUPERSEDED` closes all its records. The records and results stay, read-only.

### 5.3 Conformance records

**Reconciliation.**
- **When it runs:** periodically (default every 15 minutes, `CONFORMANCE_RECONCILE_INTERVAL_SECONDS`), at once after a rule push,
  and on demand.
- **How it evaluates:** each active rule's scope query is evaluated against **one workspace snapshot per cycle**. All rules share
  the snapshot, so a cycle reads the workspace once. That read goes through the read ledger, as the existing query reads do.
- **Entering scope:** an entity newly in scope gets a record (`enteredAt`).
- **Leaving scope:** an entity that left scope has its record closed (`leftAt`).
- **Returning:** an entity that re-enters scope gets a **new** record. History is never rewritten.

Scope health is reported per rule, not as records:

| Code | Meaning |
|---|---|
| `SCOPE_INVALID` | The query no longer validates, for example a property was renamed. |
| `SCOPE_EMPTY` | An active rule's scope has no entities. |
| `SCOPE_TOO_LARGE` | The scope exceeds 5000 entities (cap, open decision D5). The previous membership is kept. |
| `SCOPE_DROPPED` | The scope shrank by more than 50% in one cycle (informational). |
| `SCOPE_EVALUATION_FAILED` | The deadline or the binding limit was hit. The previous membership is kept. |

A failed evaluation **never** empties a scope.

**Undetermined entities** are entities of the blueprints the scope query's **first** `MATCH` labels that are not in scope **and**
leave unset at least one property the `WHERE` reads. Example: a `service` with no `frameworks` value, under the Quarkus rule.
They are counted and listed (in the preview and the summary) so the data gap is visible. They get no record.

### 5.4 Status derivation (one pure function, used everywhere)

```
status(record, rule, overrideFor(entity), latestWaiver, results, today):
  if record.leftAt != null or rule.status != ACTIVE         → CLOSED          (history only, never in current views)
  if latestWaiver != null and latestWaiver.until >= today   → EXEMPT
  mode   = override?.mode ?: rule.enforcement.mode
  grace  = rule.enforcement.complyBy != null and today <= complyBy
  latest = the newest result of this record from the matching source
           (AUTOMATED: runner results for the effective checkId; MANUAL: attestations),
           ignoring ERROR results when an older decisive result exists
  AUTOMATED:
    latest == null                                → grace ? ADOPTING : UNKNOWN
    latest.verdict == ERROR                       → UNKNOWN
    latest.checkedAt + freshnessDays < now        → STALE
    PASS                                          → COMPLIANT
    FAIL                                          → grace ? ADOPTING : NON_COMPLIANT
    NOT_APPLICABLE                                → NOT_APPLICABLE  (A-CR-1; also within grace)
  MANUAL:
    dueOn  = latest == null ? (complyBy != null ? max(complyBy, record.enteredAt + cadenceDays)    -- first review
                                                : record.enteredAt + cadenceDays)
                            : latest.checkedAt + cadenceDays
    latest == null                                → today > dueOn ? STALE : (grace ? ADOPTING : UNKNOWN)
    today > dueOn                                 → STALE   (overdue review)
    PASS                                          → COMPLIANT
    FAIL                                          → grace ? ADOPTING : NON_COMPLIANT
```

- A **decisive result** is one whose verdict is `PASS`, `FAIL` or `NOT_APPLICABLE` (A-CR-1); `ERROR` is the one verdict that is not.
  6.7's `freshUntil` and 6.10's re-check flag use the same term.
- The current statuses are `COMPLIANT`, `NON_COMPLIANT`, `ADOPTING`, `EXEMPT`, `NOT_APPLICABLE`, `UNKNOWN` and `STALE`. `CLOSED` appears only in history.
- `NOT_APPLICABLE` (A-CR-1) means the runner found that its check does not apply to the asset (for example a web-coverage check on a
  repository with no web module). It is not a waiver: nobody approved it and it has no end date. It goes `STALE` after `freshnessDays`
  like any result, so the asset is checked again. Only a runner reports it; a manual attestation stays `PASS` or `FAIL` (6.10).
- **Status is derived at read time and never stored.** No job is needed to flip a status when a date passes.
- `dueOn` (manual) and `freshUntil` (automated) are served with each record, so a UI can say "review due in 12 days".

## 6. The contract (`conformance/v1`)

This is what both agents build against. All bodies are JSON. Timestamps are epoch milliseconds and dates are `YYYY-MM-DD` (UTC),
like the rest of both apps. Errors are RFC 9457 problem documents, as both apps already serve. Toadie's OpenAPI contract
(`server/src/main/resources/openapi/documentation.yaml`) declares every endpoint below, and Hammurabi's declares its proxies.

### 6.1 Authentication and scopes (Toadie integration keys)

Toadie's `integration_clients.scope` today is `read` or `write`. Two values are added. Each needs a service user, the way `write`
does, because writes are attributed to it.

| Scope | Holder | May call |
|---|---|---|
| `rules` | Hammurabi (one key per deployment) | 6.3–6.7 |
| `report` | each runner (one key per runner, so results are attributable and revocable) | 6.8–6.9, for the check ids the key is bound to |

- A `read` or `write` key calling a conformance endpoint gets `403`. A `rules` or `report` key never sees the MCP or GraphQL write paths.
- A `report` key is bound to a list of check ids (T-CR-9): 1–50 ids of the `checkId` grammar (`^[a-z0-9][a-z0-9._-]{0,63}$`), named
  by a Toadie administrator when the key is created and editable afterwards. A bound key gets `403`:
  - from 6.8 when `checkId` is not in its list, whether or not the value is well-formed (a missing `checkId` stays a `400`);
  - from 6.9 when any row names a `checkId` that is not in its list. The whole request is refused: no row is judged or stored.

  A key created before Toadie 2.45.0 is unbound (any check id) until an administrator binds it.
- The scope value names are open decision D6.
- The paths are under `/integration/conformance/v1/` and answer `404` while `INTEGRATION_ENABLED` is false, as the other integration paths do.

### 6.2 Identifying an entity

Everywhere an entity is named, it is **one of** these:
```json
{ "blueprint": "service", "identifier": "payments-api" }
{ "repository": "https://github.com/acme/payments-api" }
{ "id": 311 }
```
- **By identity:** `blueprint` + `identifier` is Toadie's identity, matched case-insensitively like `findByIdentity`.
  Both follow Toadie's entity-write grammar (CR-A); in a rule push (6.4) a value outside it is a `400`:
  - `blueprint`: `^[A-Za-z0-9@_.:/=-]{1,100}$` (ASCII only);
  - `identifier`: `^[\p{L}0-9@_.+:\\/='-]{1,200}$`, where `\p{L}` is any Unicode letter, digits are ASCII `0-9` and `\\` is one
    literal backslash; `.` and `..` are refused;
  - lengths count UTF-16 code units, so a letter outside the Basic Multilingual Plane counts as 2.
- **By repository:** for runners that know only their repository. Toadie matches it against the property named in
  `CONFORMANCE_REPOSITORY_PROPERTY` (default `repository`; the sample `service` blueprint has it as a `url`). Matching rules:
  - both sides are normalised to one canonical form, `https://host/path` (T-CR-8): lowercased scheme and host, no trailing `/`, no
    trailing `.git`;
  - `http://host/path` is read as `https://host/path`;
  - the SSH forms are read as `https://host/path` too, with the user and the SSH port dropped: `ssh://[user@]host[:port]/path` and
    the scp form `[user@]host:path` (`git@github.com:acme/payments-api.git` is `https://github.com/acme/payments-api`);
  - a value in another scheme (`git://`, `file://`, …) keeps its scheme, and a value that is not a URL or an scp form is compared
    as written;
  - the canonical form is an identity for matching, not necessarily an address that can be fetched;
  - zero matches → `UNKNOWN_ENTITY`;
  - more than one match → `AMBIGUOUS_ENTITY`;
  - the match must also be in the rule's scope, otherwise `NOT_IN_SCOPE`.
- **By id (T-CR-10):** `id` is Toadie's numeric entity id, the one 6.8 and every response carry: an integer from 1 to 2147483647.
  Only a result row (6.9) may use it. Wherever this contract names an entity by `blueprint` + `identifier` with no `repository`
  (6.4 overrides, 6.5 waivers), `id` is not allowed either. An id that is not an active entity is `UNKNOWN_ENTITY`; the scope and
  mode checks are those of the other forms. An id does not change when the entity is renamed or its repository address changes,
  so a runner that got it from 6.8 should report with it. A row that names its entity by id echoes the resolved `entity` only when
  it is `ACCEPTED` or `DUPLICATE`; every other status answers `entity: null`, so an id never reveals an entity the key could not
  report on.
- **Responses** always carry the resolved `{id, blueprint, identifier, title}`, except the 6.8 and 6.9 entity objects, which carry no
  `title` (their fixtures are authoritative).

### 6.3 Scope check and preview (Hammurabi → Toadie, key scope `rules`)

`POST /integration/conformance/v1/scope/preview`
```json
{ "query": "MATCH (s:service) WHERE 'java' IN s.languages AND 'quarkus' IN s.frameworks RETURN s", "sampleSize": 20 }
```
`200` (also for a query that fails validation; see `diagnostics`):
```json
{
  "diagnostics": [],
  "total": 140,
  "byBlueprint": [ { "blueprint": "service", "count": 140 } ],
  "byTeam": [ { "team": "payments", "count": 12 }, { "team": null, "count": 3 } ],
  "undetermined": 9,
  "sample": [ { "id": 311, "blueprint": "service", "identifier": "payments-api", "title": "Payments API", "team": "payments" } ],
  "evaluatedAt": 1795996800000
}
```
- `diagnostics` is Toadie's `QueryDiagnostic[]` unchanged (`code`, `message`, `line`, `column`, `endLine`, `endColumn`, `suggestion`).
  When it is non-empty, every count is `0` and `sample` is `[]`.
- `sampleSize` is 0–50 (default 20).
- `DEADLINE_EXCEEDED`, `BINDING_LIMIT` and `WORKSPACE_TOO_LARGE` come back as diagnostics.
- Contention (no free query permit, or the ledger) is a plain `429` with `Retry-After` in whole seconds. Toadie may first hold the request
  for at most two seconds while it waits for a permit or for room (T-CR-12). The scope query language's caps all apply.
- Nothing is stored, audited or logged, query text included.
- A query with one of the characters T-CR-14 refuses (6.4) comes back as a `SYNTAX` diagnostic at that character's position. The message
  does not repeat the character.

### 6.4 Push a rule (Hammurabi → Toadie, `rules`)

`PUT /integration/conformance/v1/rules/{key}`. `key` matches `^ADR-\d{4,}$` and must equal the body's `key`.
```json
{
  "key": "ADR-0042",
  "adrId": 42,
  "revision": 7,
  "name": "Constructor injection in Quarkus services",
  "status": "ACTIVE",
  "url": "https://hammurabi.example.com/adrs/42",
  "supersededBy": null,
  "scope": { "query": "MATCH (s:service) WHERE 'java' IN s.languages AND 'quarkus' IN s.frameworks RETURN s" },
  "enforcement": {
    "mode": "AUTOMATED",
    "automated": { "checkId": "archunit-constructor-injection", "freshnessDays": 7 },
    "manual": null,
    "complyBy": "2027-03-31"
  },
  "overrides": [
    { "entity": { "blueprint": "service", "identifier": "legacy-billing" },
      "mode": "MANUAL", "manual": { "cadenceDays": 90, "instructions": "Check the DI configuration by hand; ArchUnit cannot load this module." } }
  ]
}
```

**Field rules**
- `status`: one of Hammurabi's ADR statuses. Only `ACTIVE` enforces.
- **When Hammurabi pushes:**
  - on entering `ACTIVE`;
  - on every amendment while `ACTIVE`;
  - on entering `EXPIRED`, `WITHDRAWN` or `SUPERSEDED`;
  - on soft delete, as `status: "WITHDRAWN"` plus `"deleted": true`;
  - in the periodic full resync.
- **What it never pushes:** pre-active ADRs. Previews are stateless.
- `supersededBy`: the successor's key or `null`. Toadie shows it as a link and does **not** move records. The successor is its own
  rule with its own scope.
- `mode` decides which of `automated` and `manual` must be non-null. The other is `null`.
- `overrides[].entity` must use `blueprint` + `identifier` (6.2 grammar). `repository` is not allowed here. At most 200 overrides;
  two naming the same entity (case-insensitively) are a `400`. Every override is validated on every push, closing pushes included,
  so Hammurabi sends `overrides: []` on every terminal or deleted push.
- `name`, `url` and every `instructions` (the rule's and each override's) must be free of Unicode bidirectional control characters
  (T-CR-11): U+061C, U+200E, U+200F, U+2028, U+2029, U+202A–U+202E and U+2066–U+2069, the set a waiver's texts are held to (6.5).
  A push that carries one is a `400` with the default problem type, closing pushes included, so Hammurabi keeps them out of what
  it sends. A rule stored before Toadie 2.45.0 keeps its text until its next push.
- `scope.query` must be free of the same characters, written raw (T-CR-14). A push of an `ACTIVE` rule that carries one is a `400` with
  the default problem type: it is not stored and not a `SCOPE_INVALID`. A closing push (any other status, `deleted` included) is not
  judged on this, so a rule can always be closed. The escaped form (`\u200E` inside a string literal) is allowed, because a reviewer can
  see it. A rule stored earlier keeps its query until its next push, the periodic resync included.
- `deleted`: optional boolean, default `false` (H-CR-1).
  - Absent and `false` mean the same. Hammurabi leaves the field out unless it is `true`.
  - `true` is sent only on the soft-delete push, together with `status: "WITHDRAWN"`. Toadie handles it like any `WITHDRAWN` push
    (last-writer-wins on `revision`, then every record closes) and keeps the flag, so the rule can be shown as deleted in Hammurabi.
  - `true` with any other status is a `400`.
  - Re-sending a deleted rule's document with the same revision is `200 applied: false`, like any push.

**Responses**
- `200`:
  ```json
  { "key": "ADR-0042", "revision": 7, "applied": true, "scopeHealth": null }
  ```
  `applied: false` means the stored revision was already ≥ 7 and nothing changed. That makes the push idempotent and safe to retry.
- `400`: the body's shape or bounds are wrong, or the key mismatches. A scope query that fails validation is **not** a `400`:
  - it is stored;
  - it reports `scopeHealth: "SCOPE_INVALID"`;
  - it keeps the previous membership.

  Hammurabi validates before review, so this only happens when the ontology changed later.
- `400` with problem `type` `urn:toadie:conformance-registry-full` (CR-B): the mirror is full. It holds at most 1000 rules
  (`CONFORMANCE_MAX_RULES`), checked for a push of a NEW key whatever its status, and at most 64 MiB of stored rule documents in
  total. `detail` names the cap. This is a deployment alarm, not a fault in the document; every other `400` keeps the default type.
- `401` / `403`: the usual integration answers.

A push triggers reconciliation of that rule asynchronously, so the `200` does not wait for it.

`GET /integration/conformance/v1/rules/{key}` → the stored document (always with `deleted`, `false` included) + `scopeHealth` +
`lastReconciledAt`. `404` if never pushed.

### 6.5 Replace a rule's waivers (Hammurabi → Toadie, `rules`)

`PUT /integration/conformance/v1/rules/{key}/waivers`. This is a whole-set replace: Hammurabi sends every **approved, unexpired** waiver.
```json
{
  "revision": 12,
  "waivers": [
    { "waiverId": 5, "entity": { "blueprint": "service", "identifier": "legacy-billing" },
      "until": "2027-06-30", "reason": "Replaced by billing-v2 in Q2", "approvedBy": "Ada Lovelace",
      "url": "https://hammurabi.example.com/adrs/42/waivers/5" }
  ]
}
```
- `revision` is Hammurabi's per-ADR waiver-set revision. It is monotonic, and the same last-writer-wins rule applies.
- At most 1000 waivers, at most one per entity (identity matched case-insensitively). `until` must be a real date. Hammurabi sends
  only waivers ending today or later; Toadie accepts one that has already ended and ignores it (it never makes a record `EXEMPT`),
  so a set that crosses midnight UTC in flight is never refused for it (CR-C).
- Field bounds (CR-C): `waiverId` 1 to 2^31−1; `entity` is `blueprint` + `identifier` (6.2 grammar, no `repository`); `reason`
  1–2000 UTF-16 units and `approvedBy` 1–50, each on one line, already trimmed and free of control and bidirectional characters;
  `url` absolute http(s), at most 2000 characters, with a host and no userinfo. An unknown member is a `400`. `[]` is valid:
  Hammurabi sends it when the ADR leaves `ACTIVE` or is deleted.
- `200 { "key": "ADR-0042", "revision": 12, "applied": true | false }` (H-CR-3): `revision` is the waiver-set revision Toadie holds
  after the call, so with `applied: false` it is the higher stored one. `404` only when no rule was ever pushed under the key: a
  rule pushed as deleted keeps its row, so the closing `[]` is a `200` (CR-C).
- A waiver for an entity not in scope is kept. It applies if the entity enters scope before `until`.
- Size caps (T-CR-7): the request body is at most 4 MiB (`413`), so a set at the field maximums (1000 waivers with 2000-unit reasons
  and URLs) does not fit; the per-push limit is 1000 waivers within 4 MiB. Toadie stores at most 64 MiB of waiver text across all
  rules; a push past it is a `400` with problem `type` `urn:toadie:conformance-registry-full` (CR-B), `detail` naming the cap.

### 6.6 Rule summary (Hammurabi → Toadie, `rules`)

`GET /integration/conformance/v1/rules/{key}/summary`
```json
{
  "key": "ADR-0042", "revision": 7, "scopeHealth": null, "lastReconciledAt": 1795996800000,
  "total": 140,
  "byStatus": { "COMPLIANT": 112, "NON_COMPLIANT": 9, "ADOPTING": 0, "EXEMPT": 3, "NOT_APPLICABLE": 0, "UNKNOWN": 10, "STALE": 6 },
  "byTeam": [ { "team": "payments", "total": 12, "byStatus": { "COMPLIANT": 10, "NON_COMPLIANT": 2 } } ],
  "undetermined": 9
}
```
`byStatus` always carries all seven keys (`NOT_APPLICABLE` since A-CR-1), and `byTeam` omits zero counts.

### 6.7 Rule records (Hammurabi → Toadie, `rules`; Toadie SPA uses the `/api/v1` twin in 6.10)

`GET /integration/conformance/v1/rules/{key}/records?status=NON_COMPLIANT&team=payments&page=1&pageSize=50`

This is a paged list in Toadie's list conventions (`.claude/docs/list-endpoints.md`), `pageSize` ≤ 100, sorted by status severity
(`NON_COMPLIANT`, `STALE`, `UNKNOWN`, `ADOPTING`, `EXEMPT`, `NOT_APPLICABLE`, `COMPLIANT`) and then by identifier. The `status` filter
accepts any of the seven current statuses. The response is Toadie's page
wrapper `{items, page, pageSize, total}`: `page` is 1-based and `total` counts the matching records across all pages (T-CR-2).
Each row in `items`:
```json
{
  "entity": { "id": 311, "blueprint": "service", "identifier": "payments-api", "title": "Payments API", "team": "payments" },
  "status": "NON_COMPLIANT", "mode": "AUTOMATED", "enteredAt": 1790000000000,
  "latest": { "verdict": "FAIL", "checkedAt": 1795900000000, "evidenceUrl": "https://ci.example.com/runs/991", "reporter": "ci-archunit" },
  "freshUntil": 1796504800000, "dueOn": null, "waiver": null
}
```
- `enteredAt` is when the entity entered the rule's scope (the record's start), not when it reached its current status.
- `latest` is `null` until a result exists. `latest.evidenceUrl` may be `null` (evidence is optional on an attestation).
  `latest.reporter` is the runner's client name for an automated result, and the attesting person's display name, as it was at
  attest time, for an attestation.
- `freshUntil` (epoch ms) is set only for `AUTOMATED` rows, and `dueOn` (a `YYYY-MM-DD` string, UTC) only for `MANUAL` rows.
  The other one is `null`. `freshUntil` is the newest decisive result's (5.4) `checkedAt` plus `freshnessDays` days, an instant
  (not a UTC day); it stays `null` until a decisive result exists. `latest.verdict` may be `ERROR` when only errors were reported,
  and `NOT_APPLICABLE` (A-CR-1).
- `waiver` (T-CR-6) is non-null exactly when `status` is `EXEMPT`: `{ "waiverId", "until", "reason", "approvedBy", "url" }`, the
  members of the 6.5 waiver in force without its `entity`. On an `EXEMPT` row `freshUntil` and `dueOn` are `null`, while `mode`
  and `latest` stay the underlying ones.

### 6.8 Due work (runner → Toadie, `report`)

`GET /integration/conformance/v1/due?checkId=archunit-constructor-injection&limit=100`

This returns the records of **active** rules whose effective mode is `AUTOMATED` with that `checkId`, and whose status is
`UNKNOWN`, `STALE` or `ADOPTING` without a fresh result, plus any record a person flagged for a re-check (section 6.10).
The order is oldest result first. `limit` ≤ 200.
```json
{ "items": [ { "rule": "ADR-0042", "entity": { "id": 311, "blueprint": "service", "identifier": "payments-api", "repository": "https://github.com/acme/payments-api" },
               "reason": "STALE" } ] }
```
- `reason` is the record's status (`UNKNOWN`, `ADOPTING` or `STALE`), or `RECHECK` for a record due only because of a re-check flag.
  A fresh `NOT_APPLICABLE` record is not due (A-CR-1); once stale it is due as `STALE`.
- `entity.repository` is the entity's repository address in the canonical form of 6.2 (an SSH or `http://` address is answered as
  its `https://host/path` form), or `null` when it has none. `entity.id` is the id a 6.9 row may report with.
- A key bound to check ids (6.1) gets `403` for a `checkId` outside its list.

Polling this endpoint is the **only** way Toadie "triggers" a check. Toadie never calls out to a runner.

### 6.9 Report results (runner → Toadie, `report`)

`POST /integration/conformance/v1/results`. This is a batch of 1–200 rows that **reports and skips** per row, following the
entity import's idiom.
```json
{
  "runId": "gha-acme-payments-api-991",
  "results": [
    { "rule": "ADR-0042", "checkId": "archunit-constructor-injection",
      "entity": { "repository": "https://github.com/acme/payments-api" },
      "verdict": "FAIL", "checkedAt": 1795900000000,
      "evidenceUrl": "https://ci.example.com/runs/991", "message": "3 classes use field injection" }
  ]
}
```
`200`, with the results in request order:
```json
{ "results": [ { "index": 0, "status": "ACCEPTED", "entity": { "id": 311, "blueprint": "service", "identifier": "payments-api" } } ] }
```

**Row statuses**

| Status | Meaning |
|---|---|
| `ACCEPTED` | The result was stored. |
| `DUPLICATE` | The same reporting key already stored a result with this `runId` on the entity's current record for the rule (T-CR-5). Nothing is written, so a retry is safe. Another key may reuse a run id; after the entity re-enters scope, a retry lands on the new record. |
| `UNKNOWN_RULE` | No rule with that key has been pushed. Only an unbound key gets it (T-CR-13). |
| `RULE_NOT_ACTIVE` | The rule is not `ACTIVE`. |
| `UNKNOWN_ENTITY` | No active entity matches the identity, the repository address or the id. |
| `AMBIGUOUS_ENTITY` | More than one entity matches the repository. |
| `NOT_IN_SCOPE` | The entity is not in the rule's scope. |
| `MODE_MISMATCH` | The entity's effective mode is `MANUAL`, or `checkId` differs from the effective one; or, for a bound key, the rule is outside its reach (T-CR-13). |
| `INVALID` | The row's bounds or shape are wrong. |

A row that is not `ACCEPTED` may carry `detail`: one fixed sentence naming the broken bound or the reason, never echoing a submitted
value. `ACCEPTED` rows omit it (T-CR-4).

**Rules outside a bound key's reach (T-CR-13).** For a key bound to check ids (6.1), a rule is within reach of a row when the row's
`checkId` is the rule's own automated `checkId`, that of any override in its stored document, or the `checkId` of any record Toadie holds
for that rule, closed records included. A valid row whose rule is not within reach, a rule that was never pushed included, is always
`MODE_MISMATCH`, with no `entity` and the `detail` "No rule with that key uses this check id." The answer is the same whether or not the
rule or the entity exists. It is judged after `INVALID` and before every other status. Rows within reach, and every row of an unbound
key, are judged as before.

**Bounds**
- `verdict`: `PASS`, `FAIL`, `ERROR` or `NOT_APPLICABLE` (A-CR-1; say why in `message`).
- `checkedAt`: ≤ now + 5 minutes and ≥ now − 30 days.
- `evidenceUrl`: optional; https, ASCII, no credentials, ≤ 2000 characters. It is stored as text and **never fetched**.
- `message`: optional; ≤ 500 characters, single line, sanitised.
- `runId`: 1–128 printable ASCII characters, no whitespace.
- `entity`: exactly one form: the 6.2 identity, `repository` (≤ 500 characters) or `id` (an integer from 1 to 2147483647; T-CR-10).
  Matching by repository is as of the last reconciliation, and every active entity whose blueprint declares the repository
  property counts toward `AMBIGUOUS_ENTITY`. Matching by id is as of the request.

A request-level `400` is returned for 0 or more than 200 rows, or for a malformed body. A request-level `403` is returned to a key
bound to check ids (6.1) when any row names a `checkId` outside its list; it comes before the row-count `400`, and a body that
cannot be read is still a `400`.

### 6.10 People endpoints in Toadie (JWT, `/api/v1`; Toadie-internal, listed so Hammurabi knows they exist)

**Reads**
- `GET /api/v1/entities/{id}/conformance`: the entity's records across rules, each with the rule's `key`, `name`, `url`,
  `status`, `mode` and its latest result or attestation.
- `GET /api/v1/conformance/rules` and `/{key}`, `/{key}/summary`, `/{key}/records`: the 6.4–6.7 reads for the SPA.

**Writes**
- `POST /api/v1/entities/{id}/conformance/{key}/attestations {verdict: PASS|FAIL, note, evidenceUrl?}`: a manual attestation.
  - Any authenticated user may attest, under Toadie's shared-workspace rule (open decision D2). The user is recorded.
  - `409` when the effective mode is `AUTOMATED`.
- `POST /api/v1/entities/{id}/conformance/{key}/recheck`: flags an automated record as due (6.8). It is idempotent and stores no result.
  Any authenticated user may request it (the attestation rule, sharing its per-user limit); `409` when the effective mode is `MANUAL`.
  The flag clears when a decisive result (5.4) checked at or after it is accepted; an `ERROR` never clears it.

### 6.11 Contract fixtures

Each repository copies the JSON examples of 6.3–6.9 **verbatim** into its test resources, under `conformance-contract/v1/`:

| File | Example |
|---|---|
| `preview-request.json` / `preview-response.json` | 6.3 |
| `rule.json` / `rule-response.json` | 6.4 |
| `rule-deleted.json` | 6.4 (the soft-delete push: `rule.json` with `"status": "WITHDRAWN"`, `"deleted": true`, `"revision": 8`; H-CR-1) |
| `waivers.json` | 6.5 |
| `waivers-response.json` | 6.5 (H-CR-3): `{ "key": "ADR-0042", "revision": 12, "applied": true }` |
| `summary.json` | 6.6 |
| `records-page.json` | 6.7 (the row inside Toadie's page wrapper: `items` = [the row], `page` 1, `pageSize` 50, `total` 1; T-CR-2) |
| `records-page-exempt.json` | 6.7 for an `EXEMPT` row (T-CR-6): the same wrapper around one row of `legacy-billing` (id 312, title "Legacy Billing", team "payments") with `status` `EXEMPT`, `mode` `MANUAL`, `enteredAt` 1790000000000, `latest` `null`, `freshUntil` and `dueOn` `null`, and `waiver` = the `waivers.json` entry without `entity` |
| `records-page-manual.json` | 6.7 for a `MANUAL` row (T-CR-3): the same wrapper around one `COMPLIANT` row with `latest.evidenceUrl` `null`, a person as `latest.reporter`, `freshUntil` `null` and `dueOn` `"2027-02-26"` (its `checkedAt` day + a 90-day cadence) |
| `records-page-not-applicable.json` | 6.7 for a `NOT_APPLICABLE` row (A-CR-1): `records-page.json` with `status` `NOT_APPLICABLE`, `latest.verdict` `NOT_APPLICABLE`, `latest.evidenceUrl` `null` and `latest.reporter` `"anubis"` |
| `due.json` | 6.8 |
| `results-request.json` / `results-response.json` | 6.9 |
| `results-request-not-applicable.json` | 6.9 (A-CR-1): `results-request.json` with `"verdict": "NOT_APPLICABLE"`, no `evidenceUrl` and `"message": "The check does not apply: no web module"`; answered by `results-response.json` |

- **Toadie** asserts that its server accepts every request fixture and answers in the fixture's shape. Toadie declares the
  `/integration/conformance/v1/*` paths in `documentation.yaml` and widens its test-time OpenAPI conformance check to that prefix
  (GraphQL and MCP stay outside), so the shapes are enforced for test traffic (T-CR-1).
- **Hammurabi** asserts that its client produces the request fixtures and parses the response fixtures, against an in-process fake Toadie.
- A fixture change is a contract change (see "Changing the contract" above).

### 6.12 Deep links into Toadie's SPA (H-CR-2)

Two SPA routes are stable for `conformance/v1`, so Hammurabi may link to them:
- `{origin}/entities/{id}/edit` opens the entity, whose Rules section is where a review is attested;
- `{origin}/ontology/conformance/{key}` opens the rule's page.

`id` is 6.2's resolved entity id (`entity.id` in 6.7) and `key` is the rule key. Hammurabi builds both from its own optional
`TOADIE_BROWSER_URL` (unset means no links) and never takes a URL from Toadie. Toadie pins both routes with a test; renaming either
is a contract change (see "Changing the contract" above).

## 12. Decisions (settled by the user, 2026-11-29)

The user accepted every recommended default. Changing one is a change request (see "Changing the contract" above).

| # | Decision | Decided |
|---|---|---|
| D1 | Scope stored as query text in the ADR (not a reference to a Toadie saved query) | Text in the ADR |
| D2 | Who may attest a manual review in Toadie | Any authenticated user, recorded by name (Toadie's shared-workspace rule; Toadie logins are not linked to `_user`/`_team` entities) |
| D3 | Amending scope or enforcement on an `ACTIVE` ADR | Approver or ADMIN, with a required reason, recorded in history (no successor needed) |
| D4 | Non-compliance on Toadie's Errors report | No: Errors shows scope health only; non-compliance lives on the Conformance page |
| D5 | Maximum scope size per rule | 5000 entities (`CONFORMANCE_MAX_SCOPE`) |
| D6 | Key scope names | `rules` (Hammurabi) and `report` (runners) |
| D7 | Notifying asset owners about overdue reviews | v1: no push to owners (Toadie has no notification system; owners see it in Toadie); Driver and Approver get Hammurabi's weekly digest. Revisit with shared identity. |
| D8 | Identity across the apps | v1: none required (names are displayed, not linked). Later: the same SSO in both and an email mapping. |
| D9 | The scope pushed for a superseded rule | Closed, never moved to the successor (the successor carries its own scope) |
| D10 | Hammurabi's outbound HTTP client | Ktor client core + OkHttp (Flow's pair) may be added to Hammurabi's server runtime |
| D11 | Hammurabi's CI e2e without a Toadie | A fixture-backed fake Toadie in the throwaway e2e stack; the real joint journey is S6 |

## 13. Risks

- **Catalog data quality decides scope quality.** Missing `languages` or `frameworks` values silently shrink a scope. The
  undetermined count makes this visible; it does not fix it.
- **Query cost.** Many rules mean many evaluations. One snapshot per cycle and one permit per cycle bound this, but a large
  workspace can still hit the read ledger. Then `SCOPE_EVALUATION_FAILED` keeps the previous membership. Measure on the joint
  stack at S2 with the sample data plus generated entities.
- **Single replica.** The reconciler, Hammurabi's outbox sweep and both apps' caches assume one process. They are recorded in
  each app's scaling notes.
- **Ontology drift.** A blueprint edit can break every scope that reads a renamed property. Mitigated by `SCOPE_INVALID` and kept
  membership, and fixed by an amendment (D3).
- **Key handling.** Hammurabi holds a Toadie key and runners hold keys. Scopes are narrow, keys are per holder, revocation is
  Toadie's existing client deletion, and keys never appear in logs or the browser.
