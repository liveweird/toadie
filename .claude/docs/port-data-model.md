# Port data model — blueprints (offline reference)

**This is the local reference for Port.io's data model as far as Toadie implements it.** Toadie
is moving from Backstage's fixed System Model to Port's ontology in phases; phase 1 (v1.23.0) is
the **Blueprints** feature — user-definable entity kinds — as a standalone registry. Consult this
file when designing any blueprint/entity feature instead of browsing; the upstream pages it
snapshots are listed at the end — re-check upstream (and update this file) when adding a rule.

Where Port's documentation states no explicit rule, the assumption Toadie made is marked
**(assumption)** so the next phase can revisit it consciously.

## Vocabulary

- **Blueprint** — "the basic building block of your data model": the schema of one asset class
  (a microservice, a Kubernetes cluster, a cloud account). Port's equivalent of a Backstage
  `kind`, except users define them.
- **Property** — a typed field of a blueprint holding ingested data.
- **Relation** — a logical, directed connection between two blueprints ("a service *depends on*
  a package"). Relations, mirror properties and aggregation properties together are the
  "ontology" layer: descriptions and semantic relation titles are what give the schema meaning.
- **Entity** — an instance of a blueprint (phase 2, v1.24.0 — the `entities/` package; see
  "Entities" below).
- **Tiers (Toadie, 2.18.0)** — an optional per-blueprint 1–4 fill-in priority for the blueprint, its properties and its relations
  (a visual hint only; see "Toadie extensions" below).
- **Hierarchy relations (Toadie, v1.32.0)** — an optional per-blueprint map of hierarchy identifiers (active `HIERARCHY`
  dictionary values) to keys of this blueprint's own
  `many: false` relations, naming the entity hierarchy's parent link (phase 3, v1.25.0 — not a
  Port concept; see "Toadie extensions" below).
- **Meta-properties** — attributes every entity carries automatically, `$`-prefixed:
  `$identifier`, `$title`, `$team` (the entity's computed or direct ownership, real since
  v1.26.0), `$icon`, `$blueprint`, `$createdAt`, `$updatedAt`, `$createdBy`, `$updatedBy`. The
  `$` prefix is reserved: no user-defined property or relation identifier may start with it; a
  mirror-property path may END in one.

## The blueprint JSON

```json
{
  "identifier": "microservice",
  "title": "Microservice",
  "description": "A deployable unit of software owned by a team.",
  "icon": "Microservice",
  "schema": {
    "properties": {
      "language":   { "type": "string", "title": "Language" },
      "repository": { "type": "string", "format": "url", "title": "Repository" }
    },
    "required": ["language"]
  },
  "relations": {},
  "mirrorProperties": {},
  "calculationProperties": {},
  "aggregationProperties": {},
  "ownership": {}
}
```

| Field | Required | Rule |
| --- | --- | --- |
| `identifier` | yes | ≤ 100 chars. Charset `[A-Za-z0-9@_.:/=-]` **(assumption — Port's UI states it; no regex is documented)**. Unique among Toadie's active blueprints, case-insensitively (Toadie's partial-index convention); relation targets are byte-exact. |
| `title` | yes | ≤ 100 chars. |
| `description` | no | Tooltip text; ≤ 2000 in Toadie **(assumption)**. Write it "as if explaining to a new team member". |
| `icon` | no | The NAME of one of Port's 300+ built-in icons (`Microservice`, `Service`, `Kubernetes`, `GitHub`, …); a free string in Toadie, ≤ 100. |
| `schema.properties` | yes (may be empty) | `{ <propertyIdentifier>: PropertyDefinition }` — see below. |
| `schema.required` | yes (may be empty) | Property identifiers that entities must fill; every entry must name a key of `schema.properties`. |
| `relations` | no | `{ <relationIdentifier>: RelationDefinition }`. |
| `mirrorProperties` | no | `{ <id>: { title, path } }`. |
| `calculationProperties` | no | `{ <id>: { title, type, format?, spec?, calculation, colorized?, colors? } }`. |
| `aggregationProperties` | no | `{ <id>: { title, target, calculationSpec, query?, pathFilter? } }`. |
| `ownership` | no | `{ type: Direct \| Inherited, title?, path? }`. |
| `teamInheritance`, `changelogDestination` | — | Port platform features (enterprise team inheritance; webhook/Kafka change destinations). **Not modeled by Toadie** — a request carrying them is rejected as an unknown key. |

Property, mirror, calculation and aggregation identifiers share ONE namespace (Port entities
expose them all under `properties`); relation identifiers are a separate namespace. All follow
the identifier charset, ≤ 100 chars, and never start with `$`.

## Property definitions

Every property: `type` (required) ∈ `string | number | boolean | array | object`, plus optional
`title`, `description`, `icon`, `default` (a JSON value that must match the type, and the enum
when one is set). Unset fields are ABSENT, never `null`.

### string

```json
{ "type": "string", "title": "…", "format": "url", "default": "https://example.com",
  "minLength": 1, "maxLength": 32, "pattern": "^[a-z-]+$",
  "enum": ["a", "b"], "enumColors": { "a": "red", "b": "green" } }
```

- `format` ∈ `url | email | idn-email | user | team | date-time | timer | yaml | markdown | proto
  | ipv4 | ipv6`. `user`/`team` hold a Port user email / team identifier; `date-time` and
  `timer` hold ISO 8601 (`2022-04-18T11:44:15.345Z`; a timer fires `TIMER_EXPIRED` when it
  passes); `yaml`/`markdown`/`proto` hold document text.
- `date_format` (only with `format: date-time`) ∈ `relative | 12-hour | 24-hour |
  YYYY-MM-DD HH:mm` — display only.
- Validation: `minLength`, `maxLength` (`0 ≤ min ≤ max`), `pattern` (a regex — Toadie requires
  it to compile and caps it at 500 chars **(assumption)**).
- `spec` ∈ `open-api | async-api | embedded-url` turns the property into a viewer: Swagger UI
  over a URL/YAML, or an embedded page (`spec: embedded-url` with `format: url`); a protected
  embed adds `specAuthentication: { authorizationUrl, tokenUrl, clientId, authorizationScope[] }`.

### number

```json
{ "type": "number", "default": 7, "minimum": 0, "maximum": 50,
  "exclusiveMinimum": 0, "exclusiveMaximum": 100, "enum": [1, 2, 3], "enumColors": { "1": "red" } }
```

`minimum ≤ maximum`, `exclusiveMinimum < exclusiveMaximum`; Toadie rejects an inclusive and an
exclusive bound on the same side **(assumption — JSON Schema allows it, Port's UI does not)**.

### boolean

`{ "type": "boolean", "default": true }` — nothing else.

### array

```json
{ "type": "array", "items": { "type": "string", "format": "url" },
  "minItems": 0, "maxItems": 5, "uniqueItems": false, "default": ["https://example.com"] }
```

`items.type` ∈ `string | number | boolean | object`; `items.format`/`items.enum`/
`items.enumColors` follow the string/number rules. `minItems`/`maxItems` are not supported on
Port's API-only `union` arrays (Toadie does not model `union`).

### object

```json
{ "type": "object", "format": "labeled-url", "default": { "url": "…", "displayText": "…" },
  "properties": { "myKey": { "type": "number" } },
  "patternProperties": { "^S_": { "type": "string" } },
  "additionalProperties": true }
```

`format: labeled-url` = a `{ url, displayText? }` object; `spec` ∈ `open-api | async-api`
(an inline API definition). `properties`, `patternProperties` and `additionalProperties` are
open JSON-Schema sub-trees — Toadie stores them verbatim and checks only their shape (objects of
objects; `additionalProperties` a boolean or an object) and size.

### enum and enumColors

`enum` (string or number, and inside `items`) lists the closed value set; `enumColors` maps a
subset of those values (stringified) to one of Port's 14 colours:

`blue turquoise orange purple pink yellow green red darkGray lightGray bronze gold silver paleBlue`

The single-vs-list choice (`string` vs `array`) is permanent in Port once entities exist.

## Relations

```json
{ "relations": { "owningTeam": {
    "title": "Owned by", "description": "…", "target": "team", "required": false, "many": false } } }
```

- `target` names an existing blueprint (a blueprint may relate to itself). Deleting a targeted
  blueprint is refused by Toadie (409 naming the referrers) — Port's behaviour is comparable;
  renaming a blueprint's identifier rewrites every relation/aggregation target in place.
- `many: true` allows several target entities; `required: true` makes the relation mandatory on
  every entity. **`required` and `many` cannot both be true.**
- Give relations semantic titles (`Owned by`, `Runs in`, `Depends on` — not `team`, `env`).

## Mirror properties

`{ "mirrorProperties": { "ownerDomain": { "title": "Domain", "path": "system.domain.$title" } } }`

`path` chains relation identifiers and ends in a property of the final blueprint or a
meta-property (`$title`, `$identifier`, `$team`, `$createdAt`, `$updatedAt`). Toadie checks the
first segment is a relation of THIS blueprint and caps the chain at 10 segments **(assumption)**;
deeper segments are other blueprints' relations and are not resolved at WRITE time — Toadie
never validates a `path`'s later segments when the blueprint is saved. They ARE resolved at READ
time (phase 5, v1.27.0): each hop but the last is followed as a relation of the CURRENT
blueprint (single value, or every value of a `many` relation), landing on the target rows; the
final segment is read off every landed row. See "Computed properties" below for the full walk,
fan-out cap, and absent/shape rules.

## Calculation properties

```json
{ "calculationProperties": { "status": {
    "title": "Status", "type": "string", "calculation": ".properties.rawStatus",
    "colorized": true, "colors": { "OK": "green", "WARNING": "yellow", "CRITICAL": "red" } } } }
```

`type` ∈ the five property types; `format`/`spec` as for properties; `calculation` is a **jq**
expression over the entity (`.properties.x`, `.identifier`, `.relations.r`) — Toadie stores it
as text (1–10 000 chars, not parsed); `colors` values are the 14 colours. Evaluated at READ time
(phase 5, v1.27.0) with real jq 1.6 semantics (`net.thisptr:jackson-jq` 1.3.0): the first value
the expression emits wins, then is checked STRICTLY against the declared `type` — a mismatch,
or any evaluation failure, is simply ABSENT. See "Computed properties" below for the jq input
shape and `.claude/docs/security.md` "Computed-property evaluation (jq)" for the sandboxing
posture.

## Aggregation properties

```json
{ "aggregationProperties": { "openIssues": {
    "title": "Open issues", "target": "jiraIssue",
    "calculationSpec": { "calculationBy": "entities", "func": "count" },
    "query": { "combinator": "and", "rules": [ { "property": "status", "operator": "!=", "value": "Done" } ] },
    "pathFilter": [] } } }
```

- `target` names an existing blueprint; `calculationBy` ∈ `entities | property`.
- `entities` → `func` ∈ `count | average` (`average` takes `averageOf` ∈ `hour | day | week |
  month | total` and `measureTimeBy` — `$createdAt`, `$updatedAt` or a date property).
- `property` → `property` (a numeric property of the target) and `func` ∈ `average | sum | min |
  max | median`.
- `query` is Port's search-rule syntax (`combinator` + `rules`); `pathFilter` steers multi-hop
  traversal. Toadie stores both verbatim, checking only that rules/filters are objects.

Evaluated at READ time (phase 5, v1.27.0): the TARGET blueprint's active rows related to the
subject are found via direct relations or a `pathFilter` chain (in either direction), filtered
by `query`, then reduced by `calculationSpec`. See "Computed properties" below for the full
candidate-resolution, query-operator, and calculation rules.

## Ownership

`{ "ownership": { "type": "Direct", "title": "Owning team" } }` — entities MUST carry a `team`
value (string or array) naming one or more ACTIVE entities of the `_team` system blueprint
(v1.26.0, phase 4 — see "System blueprints" below). `{ "type": "Inherited", "path": "service.owningTeam" }` —
ownership is computed at read time by walking the `path` over single-valued relations to a
blueprint with Direct ownership; `path` is a dot-chain of relation identifiers (first must be
this blueprint's), and the final `team` is never stored (the column stays NULL). Absent = no
ownership constraint. **Ownership is informational only — it never gates permissions.** Any
authenticated user may read/modify any entity regardless of its ownership. The entity list/graph
`team` filter (v1.30.0) follows this SAME `path` walk to match against the effective team it
displays — an Inherited entity whose path does not resolve has no team and never matches.
Phase 8's Errors report (v2.5.0, see "Computed-property health" below) names the two ways this
can go silently wrong: `OWNERSHIP_UNRESOLVED` (entity, report-only) when an Inherited entity's
effective team comes back empty, and `OWNERSHIP_PATH_STALE` (blueprint, report-only) when the
`path` itself no longer walks — a hop naming a relation the blueprint has since lost or turned
`many`, or a target that went inactive. `OWNERSHIP_PATH_STALE` on a blueprint suppresses that
blueprint's own `OWNERSHIP_UNRESOLVED` entity rows: a broken path is reported once, at its
source, not once per orphaned entity.

## Entities (phase 2, v1.24.0)

Phase 2 adds **entities** — instances of a blueprint — as the new `entities/` package beside
the untouched Backstage `catalog/`. Every entity belongs to one blueprint, carries `properties`
typed by that blueprint's `schema`, and `relations` naming other entities of the target
blueprints. Any authenticated user may create/read/update/delete any entity (the catalog-file
shared-workspace rule, no `isAdmin` gate). Templates: `blueprints/*.kt` for the service/route
shape, `catalog/CatalogFileService.list`/`CatalogFileFilter.kt` for the paged list.

### The entity wire shape (from Port's public OpenAPI)

```json
{ "identifier": "checkout", "title": "Checkout", "icon": "Microservice", "team": ["payments"],
  "properties": { "language": "kotlin", "tier": 1, "ports": [8080] },
  "relations": { "domain": "commerce", "depends_on": ["catalog", "pricing"] } }
```

Responses add `blueprint` (the owning blueprint's identifier) + `blueprintId` + Toadie's usual
`id`/`createdBy`/`creatorName`/`creatorDeleted`/`createdAt`/`updatedAt` + `findings` (below).
Unset optionals are ABSENT, never `null` — the `blueprintJson` convention, reused verbatim.

| Field | Required | Rule |
| --- | --- | --- |
| `identifier` | yes | Port pattern `^(?!\.{1,2}$)[\p{L}0-9@_.+:\\/='-]+$` — unicode letters plus `+`, `'`, `\`, WIDER than the blueprint charset; Port caps it at 1000, Toadie at **200 (assumption)**. Unique PER BLUEPRINT, case-insensitively (the partial-index convention); the same identifier may be reused across different blueprints. |
| `title` | yes | ≤ 200 chars **(assumption)**; must not be blank. |
| `icon` | no | ≤ 100 chars — a Port icon NAME, free string (the blueprint convention). |
| `team` | no | `string \| string[]` (≤ 50 entries, each ≤ 100 chars **(assumption)**), stored and returned EXACTLY as sent. See "Ownership" above: the rule depends on the blueprint's `ownership` (Direct/absent → validated against `_team` entities; Inherited → server-computed at read time, never stored, supplied value rejected; see `entityFindings` table below). Absent when unset. |
| `properties` | no | `{ <propertyId>: JSON value }`, keyed by the blueprint's declared property ids; defaults to empty. |
| `relations` | no | `{ <relationId>: string \| string[] \| null }` — single vs many follows the blueprint relation's `many`; `null` means unset (never an error by itself). Defaults to empty. |

**Review (2.72.0, V65).** A response also carries `lastReviewedAt` (epoch millis, 0 = never reviewed; always present) and, when a reviewer is
recorded, `reviewerName` plus the flags `reviewerDeleted` / `reviewerServiceAccount` (the History actor shape: the three facts ride together
or are all absent). They are envelope state like `updatedAt`: never part of the Port document, never accepted on a write, never exported
(the SPA's export and import strip them). The status (`CURRENT` / `DUE` / `OVERDUE`) is NOT on the entity: it is derived from
`lastReviewedAt` and the two global thresholds (`GET /api/v1/entity-review-policy`, ADMIN-replaced, default 90 / 180 days) in one SQL
predicate, so a threshold change moves every status without touching a row. A write counts as a review of the entity it writes when it
changes a stored field (a create always, a kept-local source sync always); a bulk change, an unlink, a rename's rewrite of a referrer, a
no-op save and a `sourceUrl`-only change do not; "Mark as reviewed" (`POST /api/v1/entities/{id}/review`) is the explicit review and
changes nothing else, and "Bulk mark as reviewed" (2.73.0, below) does it for up to 200 entities at once. Rules and
enforcement: `persistence.md` "V65: entity review"; the status is not readable from the entity query language.

### Validation — `entityFindings`, a PURE function

Two layers, the phase-1 shape: `validateEntityRequest` enforces the blueprint-FREE shape rules
above (identifier grammar/length, title, `team` shape, key grammar, a 256 KiB per-entity
document+team byte cap via `documentByteSize` — the SAME function the workspace-wide budget
below measures with) as an ordinary `400`. `entityFindings(document, definition, targetExists)` is the
BLUEPRINT-DEPENDENT rule table below — it never throws, so the exact same list backs both the
strict-save `400` (non-empty → one aggregated failure) and the `findings` field every GET/list
response carries (see "Lifecycle rules" below). `EntityFinding{code, field, message}`, `field` =
`properties.<id>` or `relations.<id>`.

| Case | Rule | Finding code |
| --- | --- | --- |
| property key ∉ `schema.properties` | rejected | `UNKNOWN_PROPERTY` |
| property key ∈ mirror/calculation/aggregation ids | COMPUTED in Port, never accepted as input | `COMPUTED_PROPERTY` |
| `schema.required` key absent or `null` | a non-required `null` = unset (stored as absent) | `REQUIRED_MISSING` |
| any `properties`/`relations` key with an explicit JSON `null` value | `toDocument()` drops every explicit null uniformly BEFORE `entityFindings` ever sees the document, so a `null` against an unrecognized key (e.g. `{"properties": {"unknownKey": null}}`) is stored as absent and never raises `UNKNOWN_PROPERTY`/`UNKNOWN_RELATION` either | (none — key silently unset) |
| string value | JSON string; `minLength`/`maxLength` by code points; `pattern` unanchored `containsMatchIn` (JSON-Schema semantics); `enum`; formats: `url` → `isAbsoluteUrl`; `email`/`idn-email` → non-empty local@domain on the LAST `@`; `date-time`/`timer` → `OffsetDateTime`/`Instant` parse; `ipv4` → four octets; `ipv6` → hex/colon literal via `InetAddress` (never DNS); `user`/`team`/`yaml`/`markdown`/`proto` → free text | `TYPE_MISMATCH` / `ENUM_MISMATCH` / `FORMAT_INVALID` / `LENGTH_OUT_OF_RANGE` / `PATTERN_MISMATCH` |
| number value | JSON number, FINITE (`1e999`/`NaN`/`Infinity` are refused as a `400` before the findings, `.claude/docs/security.md` "Non-finite numbers"); `minimum`/`maximum` inclusive, `exclusive*` strict; `enum` numeric | `TYPE_MISMATCH` / `RANGE_OUT_OF_BOUNDS` / `ENUM_MISMATCH` |
| boolean value | JSON boolean | `TYPE_MISMATCH` |
| array value | JSON array; each element matches `items.type`/`items.enum`/`items.format`; `minItems`/`maxItems`; `uniqueItems` by structural equality | `TYPE_MISMATCH` / `ARRAY_SIZE` / `ARRAY_NOT_UNIQUE` |
| object value | JSON object; `format: labeled-url` → exactly `{url: absolute, displayText?}`; else verbatim — NO JSON-Schema evaluation of `properties`/`patternProperties`/`additionalProperties` (documented, matches the blueprint's own storage-only posture on those sub-trees) | `TYPE_MISMATCH` / `OBJECT_SHAPE` |
| relation key ∉ `relations` | rejected | `UNKNOWN_RELATION` |
| relation shape | `many: false` → string or null; `many: true` → array of distinct strings or null; else rejected | `RELATION_SHAPE` |
| `required: true` relation | non-null and (arrays) non-empty, else rejected | `RELATION_REQUIRED` |
| each relation target | `targetExists(targetBlueprint, targetIdentifier)` over ACTIVE entities of the relation's target blueprint, byte-exact (self allowed — Port allows self-relations) | `RELATION_TARGET_MISSING` |
| `team` field | Direct/absent ownership: each value (if supplied) must name an ACTIVE `_team` entity, case-insensitive; Inherited ownership: stored value (`null`) is absent and server-computed at read time; a supplied write value is rejected | `TEAM_TARGET_MISSING` / `TEAM_NOT_ALLOWED` |
| `properties.<id>` with `format: team` | each string/array-item value must name an ACTIVE `_team` entity, case-insensitive | `TEAM_TARGET_MISSING` |
| `properties.<id>` with `format: user` | each string/array-item value must name an ACTIVE `_user` entity, case-insensitive (email or identifier) | `USER_TARGET_MISSING` |

### Not modeled in phase 2

- Port's `upsert`/`merge`/`validation_only`/`create_missing_related_entities` write params —
  Toadie's POST/PUT are plain creates/replacements.
- The search-query relation form (naming a target by a Port search rule instead of an
  identifier) and `delete_dependents` (cascading deletes) — a relation target is always a
  byte-exact identifier, and DELETE never cascades past the referrer check below. An unknown
  top-level key on the request is `400` via the strict `DefaultJson` (the blueprint precedent).

### Computed properties (phase 5, v1.27.0)

`mirrorProperties`, `calculationProperties` and `aggregationProperties` are evaluated at READ
time by `entities/EntityComputed.kt` (orchestrator + mirror walk), `entities/EntityAggregation.kt`
(aggregation candidates + `calculationSpec`) and `entities/AggregationQuery.kt` (the `query`
rule engine) — pure, DB-free code running over the `EntityIndex` snapshot `EntityService`
already loaded for validation (`.claude/docs/persistence.md`). This reverses the phase-2
statement above: Toadie now computes their values on every `GET`/list/create.

**Wire shape.** Computed values live INSIDE the ordinary `properties` object of every
GET/list/create response — Port's own shape, never a sibling field: response
`properties = document.properties` (stored) merged with the computed values ON TOP, so a
computed id COLLIDES with and WINS OVER a stale stored key of the same name. `findings` is
unchanged: computed only over the STORED document, never the merged response — a stale stored
key keeps surfacing as a `COMPUTED_PROPERTY` finding (see the table above) until the entity's
next save strips it (the SPA does this before submitting). An unresolvable computed value is
simply ABSENT from `properties` — never `null`, never a finding of its own; only `entityFindings`
(write-time) can fail a save. `POST`/`PUT` sending a computed property id is UNCHANGED: still
`400` `COMPUTED_PROPERTY` — Toadie never accepts a computed value as input, only ever produces
one.

**Mirror walk.** `mirrorValue` walks every segment but the last of `path` as a relation of the
CURRENT blueprint, starting at the subject's own row: a `many: false` hop follows the single
target identifier, a `many: true` hop fans out over every value (capped at
`MAX_MIRROR_FANOUT = 1000` landed rows per hop) — up to `MAX_COMPUTED_HOPS = 10` hops (the same
budget `EntityOwnership.kt`'s Inherited walk uses one layer up). An unknown relation, an unknown
target blueprint, or a chain over the hop budget makes the WHOLE value absent; an individual
unresolved relation VALUE along the way is simply skipped, never a give-up. The terminal segment
is then read off every row the walk landed on: a `$`-prefixed terminal resolves one of
`$identifier`, `$title`, `$icon`, `$blueprint`, `$team` (the landed row's EFFECTIVE team,
resolved the same way as the entity's own), `$createdAt`, `$updatedAt` (epoch millis —
**assumption**) — any other meta-property, including `$createdBy`/`$updatedBy`, is absent;
otherwise the terminal must name a key of the landed blueprint's OWN `schema.properties`, read
from its STORED document — a terminal naming a COMPUTED id of the landed blueprint is absent
(never recursed into, so a mirror chain cannot chain into another mirror/calculation/
aggregation). Shape: no `many` hop anywhere in the chain → the single landed value (or absent if
nothing landed); any `many` hop → a `JsonArray` of every landed value, one level flattened when
a landed value is itself an array, structurally deduped in walk order (`[]` is a valid result
when the chain resolved but nothing landed — distinct from absent).

**Calculation.** `calculationValue` runs `calculation` as a real jq 1.6 expression (via
`net.thisptr:jackson-jq` 1.3.0, `gradle/libs.versions.toml`) over a JSON object shaped
`{identifier, title, blueprint, icon?, team?, properties, relations}` — the entity's STORED
`properties`/`relations` and its EFFECTIVE `team` (**assumption**: no `id` or timestamps in the
jq input, matching Port's own `.identifier`/`.properties.x`/`.relations.r` calculation
examples). The FIRST value the expression emits wins (`1, 2` yields `1`; `range(1e9)` yields
`0` instead of iterating); a JSON `null` output, no output at all, a compile/runtime error, or a
runaway recursion (`StackOverflowError`, e.g. `def f: f; f`) all mean absent, never a thrown
error. The winning output is then checked STRICTLY against the declared `type` (the same
structural check [`jsonMatchesType`] `entityFindings` itself uses): a shape mismatch is absent,
never coerced — `tostring`/`tonumber` are the admin's own tools to fix a mismatched expression.
A calculation whose evaluation exceeds the server's per-expression deadline (default 500 ms) is
likewise absent, and stays absent until its expression text is changed (v1.29.0 — see
`.claude/docs/security.md` "Computed-property evaluation (jq)"). See that section for the
sandboxing posture, `env`/`$ENV` shadowing, and the output-size cap.

**Aggregation.** `relatedEntities` finds every ACTIVE row of `target` related to the subject:
with NO `pathFilter`, DIRECT relations in EITHER direction — every entity of `target` naming the
subject (via `EntityIndex.inbound`) UNION every entity the subject's OWN relations name that
happens to be of blueprint `target` (a self-targeting aggregation counts both sides, documented);
each `pathFilter` entry `{fromBlueprint, path}` narrows to ONE direction instead:
`fromBlueprint == <subject's own blueprint>` walks FORWARD from the subject (fanning out on
`many`, ≤ `MAX_COMPUTED_HOPS` hops, the LAST relation must target `target`); `fromBlueprint ==
target` statically resolves `target --r1--> … --rn--> <subject's blueprint>` and then walks
BACKWARDS from the subject through `EntityIndex.inbound`, one hop at a time, matching each
step's expected source blueprint and relation id — the REVERSE direction, needed when the
relation is declared on `target` rather than the subject (e.g. a `product`'s `service_count`
reading `service → system → products`); any other `fromBlueprint`, or a malformed entry,
contributes nothing (**assumption**). Direct-relation aggregation candidates (no `pathFilter`)
are capped at `MAX_MIRROR_FANOUT`, the same bound the `pathFilter` walks already apply.
Candidates are deduped by identifier, then filtered by
`query` (Port's `combinator`+`rules` search syntax, `entities/AggregationQuery.kt`): `null`
matches everything; `and` requires every rule (empty → true), `or` requires at least one
(empty → false), any other combinator → false; a nested rule (`combinator`+`rules`, no
`property`) recurses up to `MAX_QUERY_DEPTH = 10`; a leaf rule looks up `$identifier`/`$title`/
`$blueprint`/`$icon`/`$createdAt`/`$updatedAt`, `$team` (always an ARRAY — **assumption**), or a
STORED property, and evaluates one operator:

| Operator | Rule |
| --- | --- |
| `=` / `!=` | structural equality; an absent actual is never `=` anything (including an explicit `null` rule value), so `!=` against an absent actual is `true` |
| `>` `<` `>=` `<=` | numeric when both sides are JSON numbers, else lexicographic when both are strings, else `false` |
| `contains` / `doesNotContain` | array element match or string substring |
| `in` / `notIn` | `expected` must be an array; membership by structural equality |
| `isEmpty` / `isNotEmpty` | absent, `null`, `""`, `[]`, `{}` count as empty |
| `containsAny` | scalars treated as singleton lists, any shared element (**interpretation** — Port's docs do not spell out the multi-value shape) |
| anything else | `false` |

Matching candidates are reduced by `calculationSpec` (`applyCalculationSpec`):
`calculationBy: "entities"` → `func: "count"` is the row count (`0` is a value, not absent);
`func: "average"` (choice 3, **assumption**) = matched count ÷
`max(1, ceil((now − earliest measured timestamp) / period))`, where `period` is
`averageOf: hour|day|week|month` = `3600 s | 86 400 s | 7 × 86 400 s | 30 × 86 400 s`, and
`averageOf: total` is a plain count; `measureTimeBy` is `$createdAt`, `$updatedAt`, or an ISO
8601 date-time property (unparseable/missing timestamps are skipped; nothing measurable is
absent). `calculationBy: "property"` → `func: sum|min|max|average|median` over the JSON-number
values of `property` (non-numeric values skipped; none → absent). An integral result is emitted
as a JSON integer (`16`, never `16.0`).

**Scope.** Computed values are NOT stored (`.claude/docs/persistence.md`), so they are never
filterable, sortable, or matched by `q` on the entity list (`.claude/docs/list-endpoints.md`),
and they never appear on Entity graph nodes (`GET …/entities/graph` — a graph node carries only
`findings` as a count, never `properties`; the snapshot behind `update`/`graph` never widens for
or evaluates computed properties at all, see `.claude/docs/persistence.md`).

### Computed-property health (2.5.0)

- **Applies when**: a blueprint's `mirrorProperties`, `aggregationProperties`,
  `calculationProperties`, or `ownership.path` references another blueprint's relation/property
  keys, or a `calculationProperties` expression — none of which the write path re-checks once
  the OTHER blueprint changes (`.claude/docs/persistence.md` "Blueprint targets under
  concurrency (V27)" only guarantees a relation/aggregation `target` blueprint still EXISTS,
  never that the keys a definition reaches INTO it still do).
- **Requirement**: the Errors report (`GET /api/v1/entities/errors`, phase 8, v2.5.0) statically
  re-walks every blueprint's computed-property definitions and reports five report-only codes,
  each `blueprint · <field>`:
  - `MIRROR_PATH_STALE` (`mirrorProperties.<id>`) — split like `mirrorValue`'s own read-time
    walk: a hop's relation unknown or its target inactive, a terminal `$meta` outside the seven
    `mirrorValue` handles, a terminal naming a COMPUTED id of the landed blueprint, a terminal
    not a `schema.properties` key of the landed blueprint (a 1-segment path walks no hop, so its terminal is checked
    against the blueprint's OWN schema — a relation and a same-named property make a working self-mirror, never a
    finding).
  - `AGGREGATION_PATH_STALE` (`aggregationProperties.<id>`) — per `pathFilter` entry: a missing
    `fromBlueprint`/`path`, a `fromBlueprint` that is neither the blueprint's own nor `target`, a
    chain over `MAX_COMPUTED_HOPS`, a broken forward chain or one whose last hop does not reach
    `target`, or a broken reverse chain or one that does not end back at the blueprint itself.
    `target`'s own existence is deliberately NOT reported — V27 already guarantees it at write
    time.
  - `AGGREGATION_PROPERTY_STALE` (`aggregationProperties.<id>`) — `calculationBy: "property"`
    naming a `property` that is not a `type: number` property of `target`, or a `measureTimeBy`
    that is neither `$createdAt`/`$updatedAt` nor a property of `target`. `query.rules` is
    deliberately NOT checked — it is open JSON, the same storage-only posture the blueprint
    write path already takes on it.
  - `CALCULATION_COMPILE_FAILED` (`calculationProperties.<id>`) — the expression fails
    `JsonQuery.compile`; the finding's message is jackson-jq's own compile message.
  - `CALCULATION_QUARANTINED` (`calculationProperties.<id>`) — the expression text is a member
    of THIS instance's jq quarantine set (`.claude/docs/security.md` "Computed-property
    evaluation (jq)"); mutually exclusive with `CALCULATION_COMPILE_FAILED` (a quarantined
    expression already compiled once, or it would never have been submitted for evaluation).

  A blueprint landing early on `ownership: { type: Direct }` is fine — the walk simply stops
  there; see "Ownership" above for `OWNERSHIP_UNRESOLVED`/`OWNERSHIP_PATH_STALE`, the two
  report-only codes covering ownership's own drift.

  A fifth report-only class joined in 2.9.1: `SOURCE_MISSING` (field `source`) flags a row with
  no `sourceUrl` — an entity row since 2.9.1, and, since 2.10.0, a blueprint row too (`_team`/
  `_user` included, no special case: a fresh install shows both gray Source rows until an admin
  sets a reference) — the `catalog/Errors.kt` `SOURCE_MISSING` twin one level over (2.9.0 gave
  entities, 2.10.0 gave blueprints, the same source reference/re-sync machinery the catalog
  already had).

  Since 2.39.0 the REST report also carries `rules` (and `checkedRules`): one report-only row per
  non-deleted ADR conformance rule whose `scopeHealth` is set (`SCOPE_INVALID`, `SCOPE_EMPTY`,
  `SCOPE_TOO_LARGE`, `SCOPE_DROPPED`, `SCOPE_EVALUATION_FAILED` — `.claude/docs/conformance.md`
  "Reconciliation"), read by `conformance/ConformanceErrors.kt` inside the report's transaction (the
  `loadStoredMappings()` idiom: scalar columns, never the rule document) and workspace-wide like
  mappings and saved queries — never narrowed by the filters, absent from the ontology-only shape the
  machine clients get. `EntityRoutes` passes `conformance.enabled` into `EntityService.errors`: while the
  feature is off the loader is not called, so a health left behind by a later-disabled feature is never
  reported and `checkedRules` is `0`. Non-compliance is NOT a row (decision D4: it lives on the
  Conformance page), so the class never blocks and never grows with the workspace.

  Since 2.68.0, under the same gate, a ninth class: `REPOSITORY_SHARED` (field `properties.<conformance.repositoryProperty>`)
  on every ACTIVE entity whose canonical repository address another active entity holds — a conformance runner
  that reports by repository address cannot tell them apart (`AMBIGUOUS_ENTITY`). Report-only like `SOURCE_MISSING`
  (never a save blocker, never in `entityFindings` or a list/read `findings`), read from the repository index
  (`conformance_repositories`, so it follows the last reconcile; `conformance/ConformanceSharedRepositories.kt`), judged
  workspace-wide (the filters choose only the rows shown; the other holders' names appear even when filtered out) and
  absent from the ontology-only shape. The REST row also carries an optional structured `sharedRepository` member
  (`{repository, others: ≤3 {id, blueprint, identifier}, more}`, absent when the entity shares nothing; REST only, never in
  GraphQL or MCP) that the SPA links the other holders from, so no client parses the English message. The rules and the
  memory accounting are `.claude/docs/conformance.md` "The repository index".
- **Reference**: `entities/EntityErrorFindings.kt` (the checkers), `EntityErrorsCheckTest` (one case
  per rule above).
- **Enforcement**: `SampleBlueprintsTest`'s pin that the fifteen baseline blueprints report ZERO
  rows — since 2.10.2 the sample carries its public raw-GitHub `sourceUrl` on every blueprint
  (`SampleData.loadBlueprints`' default), so any row at all is a checker false positive — plus a
  dedicated case proving `SOURCE_MISSING` still fires once a blueprint's `sourceUrl` is cleared,
  and `EntityErrorsCheckTest`; report-only — never blocks a blueprint write. The conformance `rules`
  rows: `EntityErrorsTest` (a row while enabled, none for a healthy or deleted rule, none at all while
  disabled with a stale health sitting in `conformance_rules`); `REPOSITORY_SHARED`: `EntityErrorsSharedRepositoryTest`.
- **Exception**: `CALCULATION_QUARANTINED` is instance-local (the deadline quarantine's own
  caveat, `.claude/docs/security.md`) — a second instance may not agree.

### Check queries on the Errors report (2.46.0)

- **Applies when**: an ADMIN has marked a PUBLIC saved entity query as a check (`PUT
  /api/v1/entity-queries/{id}/check`; the flag's own rules and the cap of 10 live in
  `.claude/docs/entity-query-language.md` "Check queries") and `GET /api/v1/entities/errors` is read.
- **Requirement**: the report evaluates the checks BEFORE its own read, never inside that read's reservation
  (`EntityService.errors`: `loadErrorChecks` -> `ErrorChecksCache.outcomes` over `evaluateErrorChecks` -> `readErrorReport`). One `entity-query`
  permit and ONE ledger reservation cover the whole phase (`withScopeWorkspace`, the conformance scope read), each
  check runs under a FRESH query budget (`evaluateScope`), and the first check always runs while no further one is
  started once 5 s of the phase's clock (`queryClock`) have passed. The outcomes are SHARED between requests
  (`ErrorChecksCache`, SA-M2): one single-flight per (the checks' ids and `updatedAt`, the V39 ontology revision read
  before the evaluation), a result served for at most 30 s, never stored while it holds a `CHECK_NOT_EVALUATED` row,
  so concurrent and repeated reports cost ONE evaluation. Every entity a check returns gets a report-only
  `CHECK_MATCHED` finding whose `field` is the check's NAME, on that entity's row — only for SHOWN entities, so
  `blueprint`/`q`/`team` narrow them like any entity finding. A check's own saved-query row (`check: true`) carries
  what stopped it, as `QueryDiagnostic`s; the evaluation NEVER fails the report. The ontology-only shape, GraphQL
  `errors` and MCP `ontology_errors` stay check-free. The table:

  | Situation | Result |
  |---|---|
  | no check marked | nothing read, no permit taken |
  | its text no longer parses or validates | nothing added; the saved-query pass reports it |
  | it reads `$rules` or `$violations` | its row, `UNSUPPORTED` (a scope-style evaluation has no conformance facts) |
  | its own deadline or binding limit | its row, `DEADLINE_EXCEEDED` / `BINDING_LIMIT` |
  | the workspace is too large on its own | every check's row, `WORKSPACE_TOO_LARGE` |
  | no permit, ledger contention, the 5 s phase used up, or an unexpected failure inside that check | its row, `CHECK_NOT_EVALUATED` |
  | it returned more than 1000 entities | its row, `CHECK_TOO_BROAD`; no entity row |
  | otherwise | each returned entity: `CHECK_MATCHED` |
- **Reference**: `entities/EntityErrorChecks.kt`, `entities/EntityErrors.kt` (the pure merge), `entities/EntityScopeRead.kt`
  (the shared read), `.claude/docs/security.md` "Whole-workspace content reads are admitted through the one read ledger"
  (the new reader), `getEntityErrors` class 8 in the OpenAPI spec.
- **Enforcement**: `EntityErrorsQueryChecksTest` (rows for a non-admin caller, narrowing, each table row forced through
  the clock/permit/ledger seams, the 11th never loaded, the `team` filter narrowing `CHECK_MATCHED`, an injected
  failure inside one check, and eight concurrent reports sharing one evaluation; its "no check marked" case is the
  pin that an unmarked query leaves the report unchanged and takes no permit), `EntityErrorsCheckTest` (the pure
  merge), `SampleQueriesTest` (sample files 10-13 marked as checks, their four per-check counts).
- **Exception**: a check result is up to one ontology revision (and 30 s) old by design, never older than the last
  committed write the V39 counter saw. The CHECK PHASE degrades to `CHECK_NOT_EVALUATED` instead of answering `429`,
  but the report's OWN read is admitted like every other whole-workspace read and can still answer `429` (contention)
  or `400` (too large on its own); a check phase that does run holds one `entity-query` permit and a workspace-size
  reservation for the workspace load plus at most the 5 s budget plus one query deadline (`security.md`).

### Lifecycle rules

- **Blueprint delete with active entities is `409`**, naming the count — checked under the same
  `blueprints` table lock phase 1 already uses, before the existing referrer check.
- **Blueprint schema/relation EDITS go through unopposed** — entities are NOT re-validated at
  edit time (no grandfathering enforcement on write, the phase-1 posture). Instead, every
  `EntityService.list`/`read` re-runs `entityFindings` against the blueprint's CURRENT
  definition on every read, so an entity a blueprint edit left non-conformant shows up STALE —
  non-empty `findings` in its GET/list response — without any background job. Its next save
  (PUT) re-validates and is refused (`400`) until the findings clear. Phase 8's Errors report
  (`GET /api/v1/entities/errors`, `entities/EntityErrors.kt`, v2.5.0) surfaces this same
  staleness workspace-wide in one read, without paging through every entity's GET/list response
  — see "Computed-property health" below.
- **A relation target must exist** at write time (`RELATION_TARGET_MISSING`, `400`); an entity
  that is the TARGET of another active entity's relation cannot be deleted (`409`, naming the
  referrers as `blueprint/identifier` — the phase-1 blueprint-target idiom, one level down).
- **Identifier rename cascades**: a PUT that changes `identifier` rewrites every OTHER active
  entity's `relations` naming the old identifier, in the same locked transaction (audited
  `cascaded`/`renamedFrom`, the phase-1 shape). Additionally, renaming a `_team` or `_user`
  entity cascades into the `team` column of every entity carrying a Direct/absent ownership,
  and into every property value with `format: team|user` across all entities. The rename also
  rewrites the SAME entity's own self-referencing relations/team/format-properties from the old
  identifier to the new one before the write, so a client that renames an entity without
  updating its own self-reference is corrected automatically rather than left with a stale
  reference.
- **Ownership targets cannot be deleted**: deleting a `_team` entity that is named by ANY
  active entity's `team` field or `format: team` property, or deleting a `_user` entity named
  by any `format: user` property, is `409` naming the referrers (the phase-1 blueprint-target
  idiom, expressed as `blueprint/identifier` — the referrer's location — from all three
  sources: `team` field, `format: team` properties, and `format: user` properties).

**Workspace budget (2.4.0).** Beside the per-entity 256 KiB document+team cap above, the
WORKSPACE-WIDE total of `octet_length(document) + octet_length(team)` over every active entity
is capped at `MAX_WORKSPACE_DOCUMENT_BYTES` (16 MiB, `entities/Entity.kt`) — a `400` "The
entity workspace is full (… bytes of documents)" from `create`, `replace`, and the import
planner alike when a write would push the total over budget. A replace is charged only the
DELTA against the row's own current size (already loaded under the same lock), so a shrinking
edit can free room for a later create; see `.claude/docs/persistence.md` "Entity targets under
concurrency (V28)" for the lock the aggregate is read under.

## Toadie extensions (not Port)

Phase 3 (v1.25.0) adds one Toadie-only field that has no equivalent in Port's own model (the
**Hierarchy relations** bullet), phase 7 (v2.0.0) one Toadie-only READ surface over the model (the
**Entity graph** bullet and its successors), and 2.18.0 the fill-in `tiers` (the **Tiers** bullet,
after the entity hierarchies):

- **Entity versions (2.70.0).** The whole stored state of an entity (identifier, title, icon, team, `properties`,
  `relations` — never `sourceUrl`, never a computed value) as it stood after each write that changed it, newest 50 per
  entity (`ENTITY_VERSIONS_KEPT`), read at `GET /api/v1/entities/{id}/versions[/{version}]` and compared client-side; an
  ADMIN may delete one old version permanently. Version 1 of an entity that existed at the upgrade is its state on
  upgrade day (`BASELINE`). The rule, the origins and the retention window are `persistence.md` "Entity versions". Since
  2.71.0 one field's value in every stored version can be read (`?field=`, `persistence.md` "Entity versions") and each
  REST History entry carries the number of the version it created while that version is still stored; stored values
  only, never a computed property. Entities only: no blueprint, Backstage file, GraphQL or MCP surface has versions.
- **Hierarchy relations** — `Blueprint.hierarchyRelations: Map<String, String>?`, an optional
  map of hierarchy identifiers to relation keys. The keys are active values from the `HIERARCHY`
  dictionary (e.g. `"composition"`, `"deployment"`); the values are KEYs of the blueprint's own
  `relations` entries. The rule: each value must be a KEY of `relations`, and that relation
  must have `many: false` (a hierarchy parent is singular by definition) — naming an unknown
  hierarchy id, unknown relation, or a `many: true` relation is `400`. It is stored BESIDE the
  Port document, in its own column (V29, replaced by V34 map migration), never inside
  `definition`/`schema`/`relations` — so `toDefinition()`'s emitted Port JSON stays
  byte-identical to what phase 1 already produced, and any future Port export simply drops the
  column rather than needing to strip anything out of the document. Wire shape follows the
  blueprint convention: optional, NOT `nullable`, ABSENT when unset (never `null`);
  renaming/removing a named relation is not cross-checked (the same no-grandfathering-on-edit
  posture as the schema/relations themselves — see "Lifecycle rules" above).

  The **entity hierarchies** derive from it, purely: for each hierarchy identifier H in the
  blueprint's `hierarchyRelations` map, that hierarchy's tree is built from the relation key
  the map names — an entity's parent in hierarchy H is the target of its OWN blueprint's
  relation value for that key (a `many: false` relation, so at most one target per hierarchy);
  blueprints that name no relation key for hierarchy H in their `hierarchyRelations` are H's
  roots, and so is any entity whose relation value is unset or does not resolve. The entity
  graph (below) flags the edges that carry a relation matching a blueprint's `hierarchyRelations`
  value with `hierarchies: [<hierarchy-ids-that-name-this-relation>]`, so each hierarchy tree
  and the general relation graph are two views over the same data, never separately stored
  parent pointers.

- **Tiers (2.18.0, V44)** — `Blueprint.tiers: BlueprintTiers?`, an optional Toadie-only object
  `{blueprint?: 1..4, properties?: {<schema property key>: 1..4}, relations?: {<relation key>: 1..4}}`:
  the fill-in PRIORITY of the blueprint, each of its schema properties and each of its
  relations (1 = fill first; the Backstage world's per-kind `KIND_TIERS` idea, per field). A
  visual hint only — tiers change NO logic: no validation, finding, computed value or
  ownership rule ever reads them. Stored BESIDE the Port document in its own `tiers` TEXT
  column (`'{}'` = none, the `hierarchy_relations` idiom), so `definition` and any Port export
  stay byte-identical; ABSENT on the wire when empty (an all-empty object sanitizes to `null`).
  Rules (`blueprints/BlueprintTiers.kt`): every value an integer 1..4; `tiers.properties` keys
  must be keys of the SAME request's `schema.properties` (mirror/calculation/aggregation ids
  are rejected — nobody fills a computed value in); `tiers.relations` keys must be keys of its
  `relations`; a violation is `400`, as for `hierarchyRelations`. Maps the SERVER carries over
  are pruned silently instead, so a stored tier can never make a write fail: a sync whose
  document omits `tiers` keeps the stored ones pruned to the synced document's keys (so the
  sync baseline records the merged, pruned map), and import pass 1 drops a deferred relation's
  tier while pass 2 writes the full map. A PUT or a `replaceExisting` import without `tiers`
  clears them (ordinary full-replace). Free on the `_team`/`_user` system blueprints. Surfaced
  by `GET` blueprint, the MCP blueprint tools and the GraphQL `Blueprint.tiers: JSON`; the SPA
  carries them on the form rows (a rename carries, a delete drops) and in the JSON export.
  The entity query language reads them through the query-only metas `n.$tier` (the blueprint
  tier), `n.$fillTier` (the highest tier an entity has fully filled) and `r.$tier` (a relation's
  tier on a single-hop edge variable) — see `.claude/docs/entity-query-language.md` "Tier metas";
  aggregation rules and mirror terminals never see them.

- **Entity graph** — `GET /api/v1/entities/graph` renders entities and their relations together
  (`entities/EntityGraph.kt`, the `catalog/Graph.kt` counterpart one level down). Each node's id
  follows the grammar `"<blueprint>|<identifier>"` (`|` appears in neither the blueprint nor the
  entity identifier charset, so exactly one `|` per id and the split is unambiguous). Unlike the
  catalog graph, there are no virtual/MISSING nodes: an edge is emitted only when BOTH its ends
  are among the entities the `blueprint`/`q` filters selected, so a relation value naming a
  filtered-out or no-longer-resolving target simply contributes no edge — never a placeholder
  node. Each node carries `findings` as a plain COUNT (not the detailed list `GET`/list return)
  of the same `entityFindings` computation — the stale marker, condensed for a graph face.

  **Hierarchy and ownership edges** (v1.32.0, hierarchies; v1.26.0 phase 4, ownership): a
  relation edge carries `hierarchies: [<ids>]` (an array of hierarchy identifiers from the
  SOURCE blueprint's `hierarchyRelations` that name this relation key) and `ownership: false`
  when it is a regular entity-to-entity relation; it carries `hierarchies: []` and
  `ownership: true` when it is an entity-to-`_team` node via the entity's EFFECTIVE team
  value. When an entity carries an EFFECTIVE team value and that node is shown in the graph,
  one ownership edge is emitted per team value to the corresponding `_team|<id>` node (if also
  shown). A `_team` node also matches a `team` filter (single value, case-insensitive), so a
  team-filtered graph retains the team nodes to close ownership relations — since v1.30.0 the
  `team` filter matches an Inherited entity's EFFECTIVE team too (the same `ownership.path`
  walk the list uses), so it can appear in a team-filtered graph; a renamed or deleted `_team`
  affects inherited entities' stale findings AND their graph presence (an unresolvable path
  has no team and is dropped from a team-filtered graph).

- **Entity queries (v2.0.0)** — `GET /api/v1/entities/graph?query=…` and
  `POST /api/v1/entities/query/check` accept a read-only, openCypher-shaped query
  (`.claude/docs/entity-query-language.md`) whose labels are blueprint identifiers (case-folded),
  whose edge types are relation KEYS (byte-exact), hierarchy identifiers (the virtual
  child → parent edge each blueprint's `hierarchyRelations` names for that hierarchy) or the
  `$team` ownership pseudo-edge (entity → its EFFECTIVE `_team`), and whose `WHERE` sees the
  STORED `properties` plus the seven meta-properties `$identifier`/`$title`/`$blueprint`/`$team`/
  `$icon`/`$createdAt`/`$updatedAt` and, since 2.18.0, the query-only tier metas `$tier`/
  `$fillTier` (and `r.$tier` on a single-hop edge variable — the "Tiers" entry above) — never a
  mirror/calculation/aggregation value (those are
  computed per response and never stored, so they are unsearchable everywhere). Nothing about the
  stored Port document or the wire shapes changes: a query is a filter over instances, not a model
  feature, and Port has no equivalent.

- **Source reference & HTTP re-sync (2.9.0)** — the catalog file's own `sourceUrl`/re-sync
  feature, one level up: three envelope columns beside `document` (`.claude/docs/persistence.md`
  "V37") — `sourceUrl` (an optional https URL, absent on the wire when unset), `lastSyncedAt`
  (epoch millis, `0` = never), and a private `syncedContent` baseline never exposed on the wire.
  Wire members: `EntityRequest.sourceUrl` (optional, row state for the whole request — never a
  document member, `document.sourceUrl` is `400`) and `EntityResponse.sourceUrl`/`lastSyncedAt`.
  Accepted remote shapes are exactly the ontology import's own envelopes (a bare entity document
  or `{ok, entity}`/`{ok, entities:[…]}`/`{entities:[…]}`/an array) — the same
  `unwrapEnvelope`/`sanitizeDocument`/computed-property-stripping pipeline the ontology import
  page already runs, since a synced copy is validated exactly like an imported or PUT one. The
  export (`entityExportDocument`) never carries `sourceUrl`/`lastSyncedAt` — Toadie provenance,
  not a Port field, and reimporting an export must not accidentally graft someone else's
  reference onto a fresh row.

- **Source reference & HTTP re-sync (2.10.0)** — the entity's own `sourceUrl`/re-sync feature,
  one level up again: three envelope columns beside `definition` (`.claude/docs/persistence.md`
  "Blueprint source references (V38)") — `sourceUrl` (an optional https URL, absent on the wire
  when unset), `lastSyncedAt` (epoch millis, `0` = never), and a private `syncedContent` baseline
  never exposed on the wire. Wire members: `BlueprintRequest.sourceUrl` (optional, row state for
  the whole request — never a document member, `document.sourceUrl` is `400`) and
  `BlueprintResponse.sourceUrl`/`lastSyncedAt`. The stored baseline is the request-shaped
  `BlueprintRequest`, INCLUDING the request's merged `hierarchyRelations` — a Toadie-only field
  the source Port document never carries, so a sync that OMITS it KEEPS the stored map rather
  than clearing it (the one point where a blueprint sync diverges from the entity sync's plain
  full-replace; a present, non-empty map still replaces the stored one, and clearing the map
  stays an ordinary editor PUT). The export (`blueprintExportDocument`) never carries
  `sourceUrl`/`lastSyncedAt` — the same provenance-is-not-a-Port-field rule as the entity export
  above.

For both Port sync endpoints, the optional `expectedSourceUrl` sync-envelope member binds a
fetched document to the source reference observed before fetching. The SPA supplies the stored
reference, including when its fetch URL is normalized to a raw-file URL. If another write
changes or clears the reference before sync obtains its write lock, sync refuses with a typed
`409` and stores nothing. Omission remains accepted for existing `/api/v1` clients; this guard
does not authenticate the submitted document's provenance or prevent unrelated concurrent
document edits.

- **Entity change history (2.37.0, V51)** — every write to an entity appends a structural
  event, immutable except that an ADMIN can remove its recorded values (2.79.0) (`entity_events`: CREATED / UPDATED / SYNCED / DELETED, the catalog file history one level
  up), served by the paged `GET /api/v1/entities/{id}/events` to any authenticated user. The diff
  covers STORED fields only — `identifier`, `title`, `icon`, `team`, `properties.<id>`,
  `relations.<id>` and the `sourceUrl` pseudo-field, never computed values — with document text
  (`yaml`/`markdown`/`proto` formats, an inline `spec`, a property the blueprint no longer declares)
  recorded as the bare fact of a change. A rename's cascade rewrites mint one UPDATED
  (`origin=cascade`) per referrer. Only the newest `HISTORY_ENTRIES_KEPT` (200) entries stay, besides the first and any a kept version points to (2.88.0).
  Rules and bounds: `persistence.md` V51, "Event logs and conformance results keep the newest N" and "Entity mutations and
  product history"; the wire shape is `EntityEventResponse` in `documentation.yaml`.

## System blueprints (V31)

Toadie seeds exactly two system blueprints — `_team` and `_user` — flagged `system: true` on the
wire and protected against deletion and base-shape removal (v1.26.0, phase 4 of the Port
data-model move, see `.claude/docs/persistence.md` "V31"). **Base shapes**: `_team` has a single
optional self-relation `parent` (the composition hierarchy's parent link, named in the
`hierarchyRelations` map under the `"composition"` key) and no properties; `_user` has a
required `email` string property (format: email) and a many-valued optional relation
`team → _team`. ADMIN may extend both with extra properties/relations, set or change
`hierarchyRelations`, or add `ownership`; identifier rename, removal of a base property/relation,
or dropping a base `required` is rejected `400` (`validateSystemExtension`). Identifiers starting
with `_` are reserved: `POST` creating any `_*` blueprint is `400`. DELETE on a system blueprint
is `409` ("a property of the row"). The other Port system blueprints (`_scorecard`, `_rule`,
`_rule_result`, `_ai_*`, `_mcp_server`, `_workflow`) are still NOT modeled. Snapshot date
2026-09-11 — re-check <https://docs.port.io/context-lake/data-model/setup-blueprint/default-blueprints/>
when adding another system blueprint.

## Import and export (phase 6, v1.28.0)

Bulk import lands server-side for both registries: `POST /api/v1/blueprints/import` +
`/import/check` (ADMIN, `blueprints/BlueprintImport.kt`) and `POST /api/v1/entities/import` +
`/import/check` (any authenticated user, `entities/EntityImport.kt`) — the
`catalog/CatalogFileImport.kt` report-and-skip precedent, one level up. A request carries
`documents: List<JsonObject>` (up to 200) plus `replaceExisting: Boolean` (default `false`);
each document is decoded and classified INDEPENDENTLY — the strict `blueprintJson` decode
(`explicitNulls = false`, `ignoreUnknownKeys = false`). Unknown members, including upstream
read-only metadata such as `createdAt` or `organization`, are rejected, not silently ignored.
Toadie's own exports omit response metadata and remain importable unchanged. Since 2.8.0 the
Entities page's client-side export is a single entity's bare document — Port's own
`POST /v1/blueprints/{blueprint}/entities` create-entity body plus `blueprint` (Port declares
`additionalProperties: true` on that request, so the extra key round-trips through Port
unchanged too) — which this bare-document import shape accepts back verbatim. Thus one malformed document is that row's
`INVALID` with a fixed message (`Document does not match the expected schema`, never the raw
kotlinx exception text), never a whole-request `400`; only a non-`JsonObject` array element (a
string, a number, `null`) fails to decode into `JsonObject` at all and IS a request-level `400`,
thrown by ContentNegotiation before either planner runs. `POST …/import/check` runs the
IDENTICAL classification against the current registry, storing nothing — the same
`{real run, dry-run} share one classification` promise `catalog/CatalogFileImport.kt` makes for
catalog files. One consequence for a MIXED batch: the two endpoints are separate requests, so an
entity dry-run resolves `blueprint` against the STORED registry only — an entity whose blueprint
is itself still pending in the same paste checks as `INVALID` "Unknown blueprint" and lands as
`CREATED` only on the real Import, after the blueprint half has stored (documented limitation;
the page sends blueprints first for exactly this reason).

**Per-row statuses** (`OntologyImportStatus`, shared by both endpoints): `CREATED` (stored as a
new row), `UPDATED` (an existing row replaced in place — only reachable with
`replaceExisting: true`; the only way an import PUTs `_team`/`_user`, `validateSystemExtension`
still applies), `EXISTS` (an existing row found with the flag off — nothing stored, `id` names
it; renders gray in the SPA, not red — nothing failed), `INVALID` (shape/registry/reference
validation failure, an unresolvable target, a registry cap, or a cycle through a MANDATORY
reference — see below), `CONFLICT` (an in-batch duplicate identifier, case-insensitive; the
later document loses), `ERROR` (an unexpected storage failure, or a pass-2 residual — see
below), `STALE` (2.29.0, ENTITY imports only — blueprints never emit it: the request's `expected`
write-version for this document no longer holds because its counterpart changed, vanished or
appeared since it was converted; nothing stored, `id` names the counterpart when one exists, rendered
red as "Changed meanwhile"; see "Entity import expectations" below). The response is `200` even when every document
failed. The status vocabulary is deliberately NOT the catalog import's
(`CREATED`/`CREATED_WITH_FINDINGS`/`UPDATED`/`UPDATED_WITH_FINDINGS`/`UNCHANGED`/`INVALID`/`CONFLICT`/`ERROR`): a
catalog import always waives soft findings and replaces only under its own `replaceExisting`
(`.claude/docs/persistence.md` "Catalog import"), while an ontology import reports an untouched existing row (`EXISTS`)
and a replaced one always as `UPDATED`.

**Entity import expectations (2.29.0).** `EntityImportRequest.expected` is an optional list of
`{index, updatedAt}`: the write-version each guarded document expects of its stored counterpart
(`entities.updated_at` — a conversion row's `existingUpdatedAt`; `0` = "expect no counterpart"; an
index without an entry = unguarded). The token never rides inside a document (the
`requireNoDocumentSourceUrl` rule). A `STALE` row is classified where `EXISTS` is, before findings,
so it takes no part in the findings fixpoint: an updated-but-stale entity still exists for its
referrers, a vanished one does not (they fail `RELATION_TARGET_MISSING`). The semantics table, the
under-the-lock comparison, pass two and the residuals live in ONE place: `.claude/docs/persistence.md`
"Import expectations (entities and catalog files)".

**Batch body shape (2.42.2).** Every import, import/check and bulk-change body passes the JSON structural scan before it is decoded
(`.claude/docs/security.md` "Request body ceiling"). The limits are AGGREGATE per body, not per document: a batch body holds at most
128 nesting levels and 200,000 JSON values IN TOTAL (a batch of 200 entities with a 1,001-element array each is over it), so a
larger import is split into several requests. The `400` names the limit hit (depth or values) in fixed text. One over-deep or
over-wide body therefore refuses the whole batch with that `400` (it is not an `INVALID` row, and its siblings are not reported).
Entities stored before 2.42.2, or through MCP `import_entities` (512 levels), that nest more than about 125 levels can no longer be
PUT, synced or re-imported through REST. A non-finite number (`1e999`, `NaN`) in a document is a per-row `INVALID` (the document's own
`400`), not a batch refusal.

**Entity import source references (2.9.0).** `EntityImportRequest.sourceUrl` is an optional
batch-level https URL — the catalog import's own fetch-from-URL rule, one level up: every
`CREATED`/`UPDATED` row this batch produces is stamped referenced-and-synced (the pass-2
restoration of a deferred row is stamped too, so a row's FINAL baseline is always its complete,
fully-resolved document — see `.claude/docs/persistence.md` "V37"). A `replaceExisting` batch
submitted WITHOUT a `sourceUrl` KEEPS an existing row's own reference untouched rather than
clearing it — only a batch that itself carries a URL moves or re-stamps one. A per-document
`sourceUrl` inside an individual entity document is always `INVALID` (`requireNoDocumentSourceUrl`
— the same rule the ordinary create/sync routes enforce): the reference is a property of the
BATCH REQUEST, never a document member, so it cannot ride inside one row while a sibling row
gets a different value.

**Blueprint import source references (2.10.0).** `BlueprintImportRequest.sourceUrl` is the
identical batch-level https URL, one level up: every `CREATED`/`UPDATED` row this batch produces
is stamped referenced-and-synced (the pass-2 restoration of a deferred row is stamped too, so a
row's FINAL baseline is always its complete, fully-resolved document — see
`.claude/docs/persistence.md` "Blueprint source references (V38)"). A `replaceExisting` batch
submitted WITHOUT a `sourceUrl` KEEPS an existing row's own reference untouched rather than
clearing it — the same D3 rule as the entity import. A per-document `sourceUrl` inside an
individual blueprint document is always `INVALID` (the same `requireNoDocumentSourceUrl` rule),
for the same reason: the reference is a property of the BATCH REQUEST, never a document member.

**Ordering and deferral, one mechanism for forward references and cycles.** Both planners
topologically order the batch (Kahn's algorithm, ties broken by the document's 0-based batch
index) over the sibling references each document's OWN definition names: for a blueprint,
`relations`/`aggregationProperties` targets; for an entity, relation targets
(`entities/EntityReferences.kt#entityTargets`), `team` values (always against `_team`), and
`format: team|user` property values (`formatTargets`) — the same three sources
"Lifecycle rules" below enumerates for the rename cascade. Only edges to a sibling that is
ITSELF a batch CREATE matter — a target already active in the registry, or one being replaced
in place, needs no ordering, since it already resolves. A plain forward reference (a document
naming a sibling declared LATER in the same batch) is resolved by REORDERING alone: Kahn places
the target before its referrer, so the first write already carries the reference — nothing is
ever deferred for an acyclic batch. A genuine CYCLE stalls Kahn; at a stall the LOWEST-index
remaining document is emitted anyway, with every one of its references to a sibling not yet
placed DEFERRED — stripped from its first write (`pass1`), restored by a second full write
(`update`) once every sibling exists. For a blueprint, stripping a relation also strips any
mirror property whose path starts with it, an Inherited `ownership.path` starting with it, and
a `hierarchyRelations` map naming it (`BlueprintValidation.kt`'s own dependency rules, applied in
reverse). For an entity, a dropped SCALAR reference (a `many: false` relation, `team` string, or
scalar `format` property) removes the key entirely (the `null`-means-absent convention already
in place); a dropped ARRAY reference removes only the unresolved element(s), keeping the rest.

**The required-reference exception (entities only).** A blueprint has no field that is mandatory
at create time — every schema field, relation, and Toadie's own `hierarchyRelations` are optional
on a bare `BlueprintRequest` — so a blueprint cycle is ALWAYS storable in two writes. An entity's
`schema.required` and a relation's `required: true` are not: a cycle running through a
`required: true` relation, or a `format: team|user` property named in `schema.required`, cannot
be deferred (dropping it would immediately violate the very rule that made it mandatory) and is
`INVALID` instead — "Circular required reference '<field>' within the batch". Rejecting that
document can itself change what OTHER documents resolve against (their own reference to the
now-gone document goes missing), so the entity planner re-runs its findings/cap fixpoint after
every such rejection until a full pass changes nothing.

**The pre-flight fixpoint.** Before ordering, both planners iterate their remaining candidates
to a fixpoint: a blueprint's unresolved relation/aggregation target (checked against
`registry ∪ will-store identifiers`, `blueprintTargets`) or an entity's `entityFindings` against
`registry ∪ will-store keys` rejects the document; the registry cap (`MAX_BLUEPRINTS`,
`MAX_ENTITIES_TOTAL`/`MAX_ENTITIES_PER_BLUEPRINT`, counted over CREATE rows only, in submission
order) rejects any create past the limit, and for entities the workspace document+team byte
budget (`MAX_WORKSPACE_DOCUMENT_BYTES`, above) rejects any Store candidate — CREATE or UPDATED
alike — whose running byte delta over the snapshot's current total, counted over CREATE rows
and UPDATED deltas in submission order, would overflow it. Removing a document for one reason can free a cap slot
or resolve an unknown-target rejection for another (an earlier document's own removal shrinks the
create count another document is measured against), so the iteration repeats until a full pass
rejects nothing further — this is what makes the dry-run's prediction match the real run's
eventual pass-2 outcome: both compute their verdicts against the SAME "what the batch will look
like once it all resolves" snapshot, never against submission order alone.

**The pass-2 residual.** A restoration can fail because a sibling or the stored row itself
was changed/deleted after planning, or because of a storage failure. A zero-row update or
restoration exception reports `ERROR` with the pass-one committed `id`; entity validation
failures also carry `findings`. The message starts "Stored without its deferred
targets/references: …". The id identifies the earlier write, not a guarantee that the row
still exists. Inspect current state before re-importing or repairing. Every successful
pass-one write is audited immediately after the service returns, independently of its final
verdict; pass two emits no duplicate audit. See `persistence.md` for the transaction and
post-commit logging boundary.

**Reads are plain, uncoordinated snapshots.** `BlueprintService.list()` (already used by the
registry GET) and the new `EntityService.importSnapshot()` (active blueprint definitions plus
every active entity's `(blueprintId, identifier) → id`, one committed transaction, no lock) are
the ONLY reads either planner needs; see `.claude/docs/persistence.md` "Ontology import" for why
every actual write still goes through the ordinary V27/V28 lock per row regardless.

## Bulk change (2.38.0)

`POST /api/v1/entities/bulk-change` (+ `/check`, the dry-run) changes ONE field of up to 200 entities of ONE blueprint in a single
request (a larger selection is the SPA's concern since 2.85.0: it sends consecutive requests of at most 200, each a run of its
own with its own `bulkId`, stopping at the first failed request — `.claude/docs/web/bulk-change.md` "Chunked runs"; the server
is unchanged) — any authenticated user, no admin gate (`.claude/docs/authorization.md`). Files: `entities/EntityBulk.kt` (wire types, the
request-level rules, the operation semantics), `entities/EntityBulkPlan.kt` (the PURE per-row planner, the `classifyOne` of the import)
and `entities/EntityBulkService.kt` (the `EntityService.bulkChange`/`bulkChangeCheck` extensions: the read ledger and the writes).

- **Request:** `{blueprint, field, operation, value?, entities: [{id, updatedAt?}]}`. `field` is `properties.<id>` (a DECLARED,
  non-computed property), `relations.<id>` (a declared relation) or `team` (not on an Inherited-ownership blueprint); `identifier`,
  `title`, `icon`, `sourceUrl` and computed properties are never changeable. A field must be declared NOW, with ONE exception (2.46.0,
  below): a `CLEAR` of a key the blueprint no longer declares. `operation`: `SET` (needs `value`), `CLEAR` (no `value`), `ADD`/`REMOVE` (list fields
  only — an `array` property, a `many` relation, `team` — with a non-empty array `value`). `ADD` is set-like and order-preserving
  and leaves a field with nothing to add untouched; a `REMOVE` that empties a list, and `CLEAR`, drop the key (`team`: the column
  becomes absent); a bare-string `team` counts as the one-item list it is. Request-level `400`s (after `caller()`/`receive`, so `401`
  wins): no or more than 200 targets, a repeated id, a negative `updatedAt`, an unknown blueprint, a `blueprint` over 100 characters
  or a `field` over 111 characters / outside the `team` | `properties.<id>` | `relations.<id>` grammar (refused BEFORE the workspace
  identity read, with a fixed message that never echoes the offending text, so a malformed request costs nothing), an undeclared /
  computed / Inherited-`team` field, an operation not fitting the field or its `value`, a `value` over `MAX_ENTITY_DOCUMENT_BYTES`, an
  `ADD`/`REMOVE` `value` of more than `MAX_BULK_ITEMS` (1000) items, a `value` nested deeper than 127 levels (`security.md` "Bulk change
  values on the machine surface"; `ADD`/`REMOVE` membership is hash-set based, so the planner is linear).
  A well-formed request naming an unknown blueprint still pays the one identity read (the same snapshot every valid request needs).
  A `SET` whose value only REORDERS a list of scalars diffs to nothing under the history's rule (a pure reorder records nothing,
  `persistence.md` "Entity mutations and product history"), so that row is `UNCHANGED` and is not stored — to reorder a list, change its
  contents in the same write.
- **One classification, per row, in this order** (`planEntityBulkChange`, shared by both endpoints; the first that applies decides):
  1 no longer an active entity -> `STALE`; 2 an entity of another blueprint -> `INVALID`; 3 the client's `updatedAt` differs from
  the stamp read with the document -> `STALE`; 4 the operation changes nothing `entityChanges` (the history diff) would record ->
  `UNCHANGED`, **no write** (a PUT always moves `updated_at`, so an unchanged row is never PUT); 5 `validateEntityRequest` on the
  after-document fails -> `INVALID`; 6 `entityFindings` over the WHOLE after-document -> `INVALID` with `findings` (a bulk write is an
  ordinary strict write, so an entity already stale for an unrelated reason is refused unless the change fixes it — except for the
  undeclared-key clear below); 7 the running
  workspace byte budget (the import planner's running-delta idiom) -> `INVALID`; 8 otherwise `UPDATED`. Results are in request order;
  `before`/`after` show the field (each capped at 2,000 encoded characters, beyond that both are withheld and `valuesOmitted` is `true`).
- **The real run** reads the targets' STORED documents (`readStoredEntities`, never the computed view) under one read-ledger
  reservation that is released once the plan exists, re-reserves only the planned writes' after-documents for the write loop
  (`security.md` "Whole-workspace content reads are admitted through the one read ledger"), then writes each `UPDATED`
  row sequentially through `EntityService.update(…, EntityWriteIntent.Bulk(bulkId), expectedUpdatedAt =
  the stamp read with the document)` — its own transaction under the V28 lock, so an edit landing
  between the classification and the write is `STALE` (checked atomically; nothing stored), a refused write `INVALID`, a failed
  history insert or any other failure `ERROR` (one WARN on `ch.nokillswit.entities.EntityBulk` naming only the entity id, the run id and
  the exception class; `onCommitted`, hence the audit line, never fires for it); a write-time `STALE` row reports the entity's
  CURRENT stored `updatedAt` (so a retry with `result.updatedAt` is not stale again; absent only when the stamp cannot be read), or —
  when the entity vanished in between — no `identifier`/`title`/`updatedAt` at all; one row never fails its siblings and
  nothing is rolled back across rows. A source-bound
  entity keeps its source reference and sync baseline and therefore reads as locally changed afterwards.
- **Trail:** the server mints a `bulkId` (UUID) per real run. It rides each written row's history event (`origin: bulk`, `bulkId`;
  `persistence.md` "Entity mutations and product history") and its `entity.updated` audit line (`bulk: true`, `bulkId`, `field` —
  never the value; `observability.md`). There is no bulk-log table and no undo. The same change is reachable from the
  MCP `bulk_change_entities` tool (2.46.0, write scope, a REQUIRED `dryRun` flag — `integration-api.md` "MCP"): the SAME
  planner (`bulkChangeCheck` / `bulkChange`), the service account as the actor, `origin=bulk` events and audit lines
  carrying the client id; the MCP history read is `get_entity_history`.
- **Clearing a key the blueprint no longer declares (2.46.0, D2).** A blueprint edit leaves entities storing keys it no longer
  declares (`UNKNOWN_PROPERTY` / `UNKNOWN_RELATION`; a stored key shadowed by a computed property's id is `COMPUTED_PROPERTY`), and a
  strict write refuses such an entity until the key is gone. So `CLEAR` — and only `CLEAR`; every other operation on such a key keeps
  the `400` of an undeclared field — resolves a `properties.<id>` / `relations.<id>` the blueprint does not declare (a computed id
  included) to a field flagged `undeclared`. It must be STORED (key present, any value, an explicit `null` and `[]` included) by at
  least one selected entity of the blueprint, else it is the same request-level `400` as today (no oracle for a key nobody holds).
  The row is classified and written under `EntityWriteKind.BULK_CLEAR_UNDECLARED` (history origin still `bulk` + `bulkId`): the
  ONE documented exception to "every entity write is strict" below.
  - **Applies when:** a bulk change `CLEAR`s a key the blueprint no longer declares (`ResolvedBulkField.undeclared`); no other write.
  - **Requirement:** the row is refused (`INVALID`, with `findings`) only for findings the STORED document did not already have —
    `newFindings(after, stored)`, computed over the same blueprint and reference snapshot, in the planner AND again in
    `EntityService.applyUpdate` under the write lock (so a concurrent edit cannot widen it); the entity's other pre-existing findings
    stay exactly as they were, and a clear that would ADD a finding (a `required` id the key stood for) is refused. The exception is
    confined by the SERVICE, not by its caller: the write names its key (`UndeclaredClear`, passed with the kind — the kind without a
    key, or a key without the kind, is refused), under the lock the request must be exactly the STORED row minus that key
    (`requirePureClear`: identifier, title, icon, team and every other key and value — anything else is refused, per row `INVALID`),
    and the lenient verdict applies only while the key is still undeclared in the CURRENT blueprint definition: a key a blueprint edit
    re-declared between the plan and the write is judged strictly, like the CLEAR of a declared field. A row of such a clear shows
    neither `before` nor `after` in the preview or the result (`valuesOmitted: true`) — the stored value of a key nothing validates
    any more is never echoed.
  - **Reference:** `entities/EntityBulk.kt` (`resolveBulkField`, `requireStoredSomewhere`), `entities/EntityBulkPlan.kt` (`newFindings`),
    `entities/EntityService.kt` (`strictFindings`, `applyUpdate`), `entities/EntityEvents.kt` (`EntityWriteKind`).
  - **Enforcement:** `EntityBulkPlanTest`, `EntityBulkChangeTest` (the gate under the lock through `EntityService.update`: the pure-clear
    refusals, the re-declared key judged strictly, the HTTP-level `STALE` of an edited row, the values never echoed), `EntityEventsTest`.
  - **Exception:** none. The history of such a key is by NAME only (an undeclared property fails closed in `withheldProperty`; an
    undeclared relation rides its identifiers), and an undeclared key that disappears is always a change — by name when the value walk
    sees none (`null`, `[]`) — so the clear never classifies as `UNCHANGED` while the stored key is there (`keyedChanges`).
- **Discovery.** `POST /api/v1/entities/bulk-change/stale-fields` `{blueprint, entities: [ids]}` (any authenticated user, a pure read, no
  audit) answers `{fields: [{field, entities}]}` — the undeclared keys the selected entities of the blueprint store with how many store
  each, sorted, at most 100 (`truncated: true` when there are more — the list is then the first 100 by name), names and
  counts only: the same target rules as the change, `importSnapshot()` and ONE ledger reservation
  around `readStoredEntities` (`EntityService.bulkStaleFields`).
- **Tests:** `EntityBulkPlanTest` (pure: the request rules, each operation, one case per classification step), `EntityBulkChangeTest`
  (HTTP + the real service), plus the bulk cases in `EntityEventsTest`, `EntityHistoryTest` and `EntityAtomicHistoryTest`.

## Bulk mark as reviewed (2.73.0)

The review counterpart of the bulk change above (2.38.0), and the one operation that restarts many entities' review timers at once
(`persistence.md` "V65: entity review": the rule, the write site and the enforcement live there; this section is the contract).

- `POST /api/v1/entities/bulk-review`, any authenticated user (the shared-workspace rule, no admin gate), body `{entities: [{id,
  updatedAt?}]}`: 1 to 200 DISTINCT ids of any blueprints (the bulk change's `EntityBulkTarget` and batch rules; no blueprint member, no
  negative stamp), answer `200 {bulkId, results}` with one `{id, identifier?, title?, status, message?, updatedAt?}` per target in request
  order. Status: `REVIEWED` (marked), `STALE` (no longer an active entity, or `updatedAt` was sent and the stored stamp differs — nothing
  written, and the row carries the CURRENT stamp so a retry is not stale again) or `ERROR` (a storage failure on that row, nothing written).
- **A mark is a review, a bulk change is not.** Each marked row stamps `last_reviewed_at`/`last_reviewed_by` with the caller and mints its
  own `REVIEWED` history event (`origin=bulk`, the run's server-minted `bulkId`), in its own transaction; it moves no `updatedAt`, stores
  no version, bumps no ontology revision, and emits one `entity.reviewed` audit line with `bulk: true` and `bulkId` (`observability.md`).
  One row failing never fails its siblings; nothing is rolled back across rows; there is no bulk log and no undo.
- **No dry run.** One confirm that names the count, then a result per row: a mark changes nothing in the entity, so there is nothing to
  preview. The ONE guard against marking an entity that changed since it was looked at is the per-target `updatedAt`, which the SPA's
  bulk page does not send (its tree comes from the Entity graph, whose nodes carry no stamp); the single mark's `expectedUpdatedAt` is the
  guarded path.
- **Filtering what a bulk action reaches.** `GET /api/v1/entities/graph` and `/errors` take the list's repeatable `reviewStatus`
  (2.73.0), so the bulk page can show exactly the overdue (or due, or current) entities and carry the Entities list's choice
  (`?reviewStatus=overdue` on `/entities/bulk-change`). The conversion export never takes it.
- **Reference:** `entities/EntityBulkReview.kt`, `EntityReviewMark.kt`, `EntityRoutes.kt`, `web/src/components/EntityBulkReviewModal.tsx`.
- **Tests:** `EntityBulkReviewTest` (HTTP), `EntityAtomicHistoryTest` (a failed row), `EntityReviewGraphFilterTest`.

## Source locations (2.63.0, remote state 2.64.0)

The entity `sourceUrl` envelope (V37) is the one reference an imported file leaves behind: every entity of a Port JSON
import carries the SAME address. A **source location** is that address seen from the other side — the distinct
`source_url` values among the ACTIVE entities, with how many entities share each. Toadie-only (Port has no such notion)
and **derived**: a location exists exactly as long as one active entity carries its address, so an entity save, sync,
unlink or delete changes the list the next time it is read. The one stored fact beside it (2.64.0, V63 `entity_sources`)
is the **review** — see below.

- **Identity: the key.** `key` = the lowercase hex SHA-256 of the exact stored address in UTF-8. The address may carry
  credentials (a query-string token on a raw link), and a path or a query string reaches access logs and trace spans, so
  the key is the only identifier a route accepts. Kotlin computes it (`sourceLocationKey`,
  `infra/fetch/SourceReference.kt`) and PostgreSQL computes the same bytes
  (`encode(sha256(convert_to(source_url, 'UTF8')), 'hex')`, `SOURCE_KEY_SQL` in `entities/EntitySource.kt`), so a key
  resolves the same rows from either side — non-ASCII addresses included (`EntitySourceListTest`). Two spellings of one
  file (a trailing slash, a different case) are two locations: the stored text is the identity, it is never normalised.
- **Routes** (any authenticated user; `list-endpoints.md` "Source locations", `authorization.md`):
  `GET /api/v1/entity-sources` (`q`, `sort` ∈ `sourceUrl`/`entityCount`/`lastSyncedAt`, paging),
  `GET /api/v1/entity-sources/{key}`, and the `sourceKey` filter on `GET /api/v1/entities` (the location's entities).
  Each response row: `key`, `sourceUrl`, `entityCount`, `lastSyncedAt` (the NEWEST stamp among its entities, 0 = none
  ever synced), `oldestSyncedAt` (the oldest stamp among the entities that WERE synced, 0 when none), `neverSyncedCount`
  (entities with stamp 0) and `reference`.
- **`reference`: what the address is, read from its text alone** (`parseSourceReference`, pure, no I/O — it never
  resolves or requests anything): `provider` `GITHUB`, `GITLAB` or `OTHER`, and `file`. A GitHub `blob`/`raw` link, a
  `raw.githubusercontent.com` link, and a GitLab `…/-/blob/…` or `…/-/raw/…` link (nested groups included; the hosts are
  `github.com`, `raw.githubusercontent.com`, `gitlab.com`) name ONE file (`file: true`); any other address ON those
  hosts — a repository, tree, issue or malformed page — is `file: false` ("Not a file", with the hint to use the blob or
  raw link); every other host, and anything that is not an https address on the default port without credentials, is
  `OTHER` ("Not tracked"). A segment the parser refuses (empty, `.`/`..`, an encoded or literal slash or backslash, a
  control character, a bad percent escape) makes the address not a file rather than guessing. A pinned ref (a 40/64-hex
  commit) is recorded for the later change check.
- **Scope.** 2.63.0 listed and opened locations (`/ontology/sources`, `/ontology/sources/:key`,
  `.claude/docs/web/entity-sources.md` "Source locations") and exported a location's entities client-side as one bare
  JSON array — refused above the 2,000-entity export cap rather than truncated. 2.64.0 adds the remote state and the
  review below. 2.65.0 adds sync-from-source and delete for a whole location, 2.66.0 optional tokens for github.com and
  gitlab.com. A self-managed GitLab is not supported (`BACKLOG.md`).
- **Remote state (2.64.0).** `GET /api/v1/entity-sources/{key}/remote-state[?refresh=true|false]` tells when the
  repository file was last modified and whether that is AFTER the location was imported or synced. For a GitHub/GitLab
  FILE the SERVER (never the browser) asks the provider's PUBLIC API for the last commit that touched the path at the
  ref — GitHub `GET api.github.com/repos/{o}/{r}/commits?sha={ref}&path={path}&per_page=1`, GitLab
  `GET gitlab.com/api/v4/projects/{url-encoded project}/repository/commits?ref_name={ref}&path={path}&per_page=1` —
  which carries both the commit id and its committer date in one call (`infra/fetch/GitHostClient.kt`; never the file's
  content; no token unless the operator configured a source-host token for that provider (2.66.0, `security.md` "Source
  host tokens") — without one, private repositories and self-hosted GitLab answer `NOT_FOUND`/`FORBIDDEN`). A URL does
  not say where a branch name ends, so up to four ref/path splits are tried, shortest ref first; a 404 or an empty list
  means "try the next", `NOT_FOUND` only after the last. Response: `status` (`OK`, `PINNED`, `NOT_A_FILE`,
  `UNSUPPORTED_HOST`, `NOT_FOUND`, `FORBIDDEN`, `RATE_LIMITED` + `retryAt`, `UNAVAILABLE`, and since 2.67.0 `DISABLED` —
  the operator turned provider checks off with `SOURCE_CHECKS_ENABLED=false`: no call, no commit, `change` `UNKNOWN`,
  never cached, not audited, and `POST /entities/fetch` makes no lookup either, see `security.md` "Provider checks
  switch"; the SPA says "Checks are turned off" and offers no Check now), `committedAt`, `revision`, `checkedAt` (when
  those two were read — after a failed check they are the last GOOD ones, so the page can show the date with its age),
  `change` and `changeBasis`. A provider failure is the state's own `status` with a `200`, never a 5xx. An address that
  is not one repository file, and a file pinned to a commit id (it cannot change), are answered from the text alone,
  with no call. Order: `401`, `404` (unknown or malformed key), then `400` for a `refresh` that is not `true`/`false`.
- **The change verdict** (`entities/EntitySourceRemote.kt`, pure; `EntitySourceChangeTest`). Strongest evidence first:
  (1) a review recorded WITH a revision against the remote commit id — differing = `CHANGED`, equal = `UNCHANGED`, basis
  `REVISION` (identity, not a date: a merge landing on the branch can carry an older committer date than the import);
  (2) otherwise the remote commit date against the review time, or — with no review — against the OLDEST entity sync
  stamp (the newest would let one entity's own sync clear the whole file's badge), basis `DATE`, which the SPA words "by
  commit date" — leaning five minutes towards `CHANGED` (`CACHE_MARGIN_MILLIS`), because without a commit id the content
  may have come from the provider's cache; (3) `UNKNOWN` when an entity of the location was never synced and nothing
  vouches for it, or when no commit was read. `CHANGED` is never softened to `UNKNOWN`.
- **Smart sync (2.65.0).** `POST /api/v1/entity-sources/{key}/sync/check` takes `{documents}` (at most 2,000, the
  location's file parsed client-side) and answers `{rows}` — one row per document, then one `MISSING` per linked entity
  no document names, never a document: `status` (`AMBIGUOUS`, `INVALID`, `DUPLICATE`, `IN_SYNC`, `REMOTE_CHANGED`,
  `LOCAL_CHANGED`, `CONFLICT`, `CONVERGED`, `UNTRACKED_SAME`, `UNTRACKED_DIFFERENT`, `NEW`, `MISSING`,
  `NOT_YET_IN_FILE`, `UNLINKED`, `LINKED_ELSEWHERE`, `STALE`), `id`, `updatedAt` (the stamp the apply must send back),
  `linkedSourceUrl`,
  `sameContent`, `order`, `message`, `findings`. `POST …/sync` takes `{rows}` (1–200, each
  `{action, document?, id?, expectedUpdatedAt?}` with `action` ∈ `TAKE_REMOTE`/`CREATE`/`KEEP_LOCAL`/`UNLINK`/`DELETE`)
  and answers `{syncId, rows}` with a result per row in request order (`CREATED`, `UPDATED`, `KEPT`, `UNLINKED`,
  `DELETED`, `UNCHANGED`, `INVALID`, `STALE`, `REFERENCED` + `referrers`, `CONFLICT`, `ERROR`). The classification
  table, the keep-local baseline rule, the write order and the ownership guards are `persistence.md` "Smart source sync
  of a location". Order for both: `401`, `404` (unknown or malformed key), `400` (body). Any authenticated user.
- **Named by the file, or not yet (2.91.0).** A linked entity no document names is `MISSING` when it has a baseline (it was
  synced with this file, so the file lost it) and `NOT_YET_IN_FILE` when it has no usable one: it was linked in Toadie and waits for
  somebody to commit it. Both offer keep (default), unlink and delete, and neither keeps the location from being recorded as
  reconciled.
- **One entity's view of its location (2.91.0).** `GET /api/v1/entities/{id}/sync` also answers `sourceKey` (the location's key)
  and `sourceEntityCount` (the active entities with that exact address, itself included), both absent without a source. They sit
  there, not on the entity response, so no list pays for a count. The SPA asks before a single entity's export or sync whether
  the rest of the file is meant (`.claude/docs/web/entity-sources.md` "This entity or the whole source").
- **The review** (V63). `PUT /api/v1/entity-sources/{key}/review` with `{revision?}` (a FULL lowercase hex id, 40 or 64
  — the verdict compares for equality) records the location as reconciled with its file NOW: one row per location key
  (`entity_sources`: `source_key`, `source_url`, `reviewed_at`, `reviewed_revision`), upserted. `404` when the location
  has no active entity (a review of nothing is refused), `400` for a bad revision only after that. The SPA calls it,
  best-effort, after a CLEAN import from a URL (mode import, every row `CREATED`/`UPDATED`) with the commit the content
  was read at, when the server knew it (`POST /entities/fetch`'s `source`). `EntitySource.reviewedAt` (null = never) is
  merged into the list and the location; `lastSyncedAt` keeps meaning "the newest entity stamp" and its sort is
  unchanged. **A single entity's sync (`POST /entities/{id}/sync`) never writes a review** — it must not mark the whole
  location reconciled — so after syncing one entity of three the badge keeps asking its question until a review is
  recorded; this is deliberately conservative. An orphan review row (its last entity deleted) is harmless and ignored by
  every read; since 2.65.0 the sync apply prunes the review of a location it emptied (`persistence.md` "V63").
- **`POST /api/v1/entities/fetch` `source`** (2.64.0): for a repository FILE (not pinned) whose last commit could be
  read, the response gains `source: {key, provider, revision?, committedAt?}` and the content is downloaded AT that
  commit (`GitHostClient.contentUrl`), because a branch address may still serve the previous version from the provider's
  cache (GitHub's raw host caches for five minutes) — recording the new commit against the old content would hide the
  change for good. When the commit could not be read, or its address cannot be, the given URL is fetched and `source` is
  `{key, provider}` alone: the import is then recorded without a revision and judged by date, instead of leaving an
  older recorded revision to say "changed" after a good re-import. The lookup is sequential (first), a fresh read (cache
  bypassed, result cached), bounded at 3 seconds including the wait for a provider slot, and never fails the fetch; a
  commit address that cannot be read costs one more bounded download. For a non-file address or a pinned commit the
  member is ABSENT (the body is then byte-identical to the 2.63.0 one). The files and blueprints fetch twins are
  unchanged.
- **Limits and cache** (`infra/fetch/SourceRemoteStates.kt`): at most TWO lookups in flight in the process (a suspending
  semaphore; a token-bearing download has one permit of its own since 2.67.0, together below the shared `url-fetch`
  pool's four workers, so a slow provider cannot starve a user's content fetch — a page of rows queues instead of
  bursting), each bounded at 5 seconds; a per-provider "blocked until" instant from `Retry-After` / `X-RateLimit-*` /
  `RateLimit-*` (clamped 1 s – 1 h, 60 s when only the status said so) stops every call to a provider whose allowance is
  spent. Answers live in one `BoundedTtlStore` (2,000 entries, oldest evicted) keyed by provider + project +
  ref-and-path: `OK` is believed 30 minutes — or 5 minutes when a source-host token gave the answer (2.66.0,
  `security.md` "Source host tokens": the allowance is far larger, so the answer may be believed for less time) —
  (without a token about thirty files fit the 60-per-hour unauthenticated GitHub limit, which is ONE pool shared by
  every user of the instance and anything else behind its address; a user's fetch-time lookups, which always read fresh,
  stop at 30 unauthenticated calls an hour — and, with a token, 300 token-bearing calls — after which a fetch goes on
  without a commit; page checks have 300 of their own (2.67.0), after which a check whose answer is no longer fresh
  reads `UNAVAILABLE` with the last good commit and its age), `NOT_FOUND`/`FORBIDDEN` 60 (such a file costs up to four
  calls each time; a `FORBIDDEN` given only because the token is rejected lasts the 10-minute rejected window, a
  negative answer read without a token that is in use one minute), `UNAVAILABLE` 1, `RATE_LIMITED` until the reset; they
  are retained 24 h so a failure can still show the last good commit. `refresh=true` bypasses freshness at most once per
  30 seconds per file (a sooner one is answered from the cache, not refused). Identical checks at the same moment queue
  on a striped lock and share one provider answer, and a check waits at most 20 seconds before answering `UNAVAILABLE`;
  the page asks four rows at a time and drops the rest when it is left (`web/src/utils/limitConcurrency.ts`). A change
  already known stays on the page when a later check fails. The cache is instance-local (BACKLOG "Remove instance-local
  state before allowing multiple app replicas").
- **Audit.** `entity_source.remote_checked` only when a provider was ACTUALLY called, `entity_source.reviewed` on a
  recorded review — host, provider and project, never the address, ref or path (`observability.md`).
- **Reads and budget.** One grouped aggregate (`entities/EntitySourceService.kt`) over the active rows with a non-null
  address, plus one keyed read of `entity_sources` for the page's keys; neither selects a `document`/`content` column,
  so they reserve nothing in the read ledger (`security.md`, the exception list of "Whole-workspace content reads are
  admitted through the one read ledger"). The list and location reads emit no audit event.
- **Tests:** `GitHostClientTest` (both providers' verified shapes, ref splits, rate-limit headers, the two-call limit,
  the per-call bound, cancellation), `SourceRemoteStatesTest` (TTLs, retention, refresh spacing, no-call addresses),
  `EntitySourceChangeTest` (the pure verdict table), `EntitySourceRemoteTest` (the routes, the review rules, a
  per-entity sync never reviewing, a page burst held to two in flight, the fetch `source`, a stuck provider), all
  against a local TLS fixture (`SourceProviderFixture`) — never a real provider. Beside them: `SourceReferenceTest`
  (pure table: hosts, shapes, refused segments, the key), `EntitySourceListTest` (grouping, counts, stamps, `q`, sort,
  paging, the soft-delete exclusion, the Kotlin/SQL key parity on a non-ASCII address, 401/404/400, the narrowed and
  whole entity reads answering `sourceKey` identically), `OpenApiSpecTest`.

## Upstream pages snapshotted (2026-09-08)

- <https://docs.port.io/context-lake/data-model/configure-data-model/>
- <https://docs.port.io/context-lake/data-model/setup-blueprint/overview/>
- <https://docs.port.io/context-lake/data-model/setup-blueprint/properties/overview/> and its
  per-type pages (`string`, `number`, `boolean`, `array`, `object`, `enum`, `url`, `email`,
  `user`, `team`, `datetime`, `timer`, `yaml`, `markdown`, `proto`, `labeled-url-object`,
  `embedded-url`, `swagger`, `mirror-property`, `calculation-property`, `aggregation-property`,
  `meta-properties`)
- <https://docs.port.io/context-lake/data-model/setup-blueprint/relate-blueprints/>
- <https://docs.port.io/context-lake/data-model/setup-blueprint/default-blueprints/>
- <https://docs.port.io/context-lake/data-model/define-your-ontology/>
- <https://docs.port.io/context-lake/business-context/ownership/>

Added 2026-09-09 (phase 2, entities):

- <https://docs.port.io/api-reference/create-an-entity/>
- <https://api.getport.io/swagger/json> — Port's public OpenAPI document; the source of the
  entity wire shape above.

### External GraphQL reads (2.7.0)

The separate [integration API](integration-api.md) exposes active blueprint/entity responses
and ontology-only findings through existing services. No Port storage format changes.
GraphQL IDs are decimal strings; dynamic JSON retains Port value/absence semantics and exact
numbers, while explicitly selected absent GraphQL fields return null. Saved queries are excluded.
