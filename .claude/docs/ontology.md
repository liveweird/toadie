### The baseline ontology (Port blueprints)

**`sample-data/port/commerce-payments/blueprints/` is the fifteen-blueprint model the platform catalog is built on**
(the baseline ontology, v1.25.2; the sample set itself since v1.25.3, when it replaced the
feature-showcase set), and `sample-data/port/commerce-payments/entities/` is the landscape that
`sample-data/backstage/commerce-payments/catalog-info.yaml` describes as Backstage documents — since
conversion phase 2 the Backstage file is GENERATED from the Port entities through the default mapping
(bar three hand-restored edits carrying the four deliberate reference findings; `SampleConversionTest` pins it), which is what
the Backstage round trip below is about. `sample-data/port/commerce-payments/queries/` holds the public saved queries
(see `sample-data/port/commerce-payments/README.md` "Saved queries"; pinned by `SampleQueriesTest`).
The design decisions, taken 2026-09-10: `service` + `library` rather than one `component` or a
five-way split (a Port relation targets ONE blueprint, so every extra blueprint multiplies the
dependency relations); the full runtime layer `environment` + `cluster` + `workload`; Kafka topics
are `api` of type `asyncapi`; a minimal `user`; `product` (2.11.0, 2026-09-20): the commercial offering as its own blueprint rather than a `system.type` value — linked from the system side (`system.products`, many) so a shared platform lists every product it serves, suites via `parent_product`, add-ons via `depends_on`, Port-only since Backstage has no Product kind (its `type` is `payment-product|non-payment-product` since 2.35.0); `system.type` was `product|capability` and is a six-value taxonomy since 2.35.0 (below); `dataset`, `api_adoption`,
`dataset_adoption` (2.13.0, 2026-09-20): the data-side contract surface and declared usage join
the model — `dataset` is the data-side interface surface the way `api` is the request-side one
(`resource` says a store exists, not WHICH datasets it holds or who produces/consumes them), so
its edges live on the SERVICE side (`service.produces_datasets`/`consumes_datasets`, the
`provides_apis`/`consumes_apis` twin) rather than the dataset side — one place to read a
service's interfaces, and the same mapping shape downstream consumers already understand;
`api_adoption`/`dataset_adoption` are relation ENTITIES, not properties on a relation (Port
relations carry none — the `workload` precedent, service × environment × cluster), each
Inherited ownership via `consumer` and composition under `consumer` (the `workload` posture);
both are declared, never observed — `declared_by` (format `user`) + `verified_at` only, no
runtime-evidence fields, since Toadie observes nothing, so an absent
`contract_version` (both adoptions carry it since 2.35.0; `api_adoption` called it `major_line` before) is a valid "undeclared" adoption; `dataset.contract_url` points at the
published contract rather than a `data_contract` blueprint, since contract documents live in
contract-management tools and Toadie only records that one exists (the calculated `covenant_contract` on `api`/`dataset`, 2.30.0, is the separate Covenant PAGE for that entity, not the ODCS document `contract_url` points at); an adoption coexisting with
the consumer's own `consumes_apis`/`consumes_datasets` is a convention, never validated at write time (cross-checked on demand, below).
**Double bookkeeping (2.35.0) is deliberate**: the relation says THAT a service consumes an API/dataset, the adoption says WHICH contract version and with what status; the blueprint descriptions say so and the two are cross-checked on demand, in both directions, by the four `Sample: … without …` saved queries (`NOT EXISTS`, 2.36.0; `queries/10`–`13`) — the sample carries two deliberate `retiring` declarations (`checkout-service-acquirer-rest`, `settlement-pipeline-orders`) whose consumer no longer lists the API or dataset, so each reverse-direction query shows a row (`dataset.consumer_count`, which counted the relation, was dropped — `adoption_count` counts the declarations). Surfacing that check as Errors-report rows is parked in `BACKLOG.md` ("Ontology").
`SampleBlueprintsTest` pins everything below that is
mechanical, and `SampleEntitiesTest` proves the entity sample saves with zero findings (`.claude/docs/testing.md`).

**Four constraints the set satisfies.** (1) Every blueprint maps to one of the seven Backstage
kinds or is a documented Port-only extra an export drops — the round trip is the contract below.
(2) Every enum that mirrors a V22-seeded registry (per-kind types, lifecycles, the labels' closed
value lists, the tag categories) carries the registry's values **verbatim**, so export = copy;
extending a vocabulary means editing BOTH the blueprint enum and the registry (the test fails
when one forgets the other). (3) It covers the platform it describes: on-premise + virtualised
Kubernetes, Java services, sync APIs and Kafka, SPAs and server-rendered UIs, jobs and pipelines,
PostgreSQL/ClickHouse/Redis, few environments, team ownership, external links. (4) It is Port's own
default shape (service / environment / workload / `_team` / `_user`) with the usual layering.

| Layer | Blueprint | Backstage kind | `hierarchyRelations` (parent) |
|---|---|---|---|
| A organisation | `_team` | Group (type `team`/`org-unit`/`org-division`), Port system blueprint | composition: `parent` → team |
| | `_user` | User, Port system blueprint | none (team relation, many; `employment_type` Port-only, 2.17.0) |
| | `domain` | Domain | composition: `parent_domain` → domain |
| | `product` | — Port-only (the commercial offering; Backstage has no Product kind), dropped on export | composition: `parent_product` → product |
| | `system` | System | composition: `domain` → domain |
| B software | `service` | Component (type `service`/`website`/`job`/`data-pipeline`) | composition: `system` → system |
| | `library` | Component (type `library`) | composition: `system` → system |
| | `api` | API (type incl. `asyncapi` = a Kafka topic) | composition: `system` → system |
| | `resource` | Resource | composition: `system` → system |
| | `dataset` | — Port-only (the data-side surface; Backstage has no Dataset kind), dropped on export | composition: `system` → system |
| C runtime | `environment` | — Port default, dropped on export | none |
| | `cluster` | — Port-only (Resource `kubernetes-cluster` if ever exported) | composition: `environment` → environment; deployment: `environment` → environment |
| | `workload` | — Port's "running service", dropped on export | composition: `service` → service; deployment: `cluster` → cluster |
| | `api_adoption` | — Port-only relation entity (the `workload` pattern), dropped on export | composition: `consumer` → service |
| | `dataset_adoption` | — Port-only relation entity (the `workload` pattern), dropped on export | composition: `consumer` → service |

Load order = file order (a relation target must exist): _team, _user, domain, product, system, environment,
cluster, resource, dataset, library, api, service, workload, api_adoption, dataset_adoption.
There is deliberately NO `api.provided_by`:
it would make `api` ↔ `service` a cycle no load order satisfies, and Backstage's own direction is
`providesApis` on the component. Under the `composition` hierarchy (v1.32.0: the `hierarchies`
dictionary's seeded value, the one the pre-1.32 single `hierarchyRelation` always described) the
Entity hierarchy page shows three trees — the org tree (teams), the product tree (suite → products, since 2.11.0) and the architecture tree (domain →
system → service/library/api/resource/dataset → workload, with `api_adoption`/`dataset_adoption`
hanging under their consumer service and cluster → environment beside it) — datasets and
adoptions (2.13.0) join the SAME architecture tree rather than adding a fourth one, since their
composition parents (`system`, `consumer` → service) already sit in it; an orphan
(a service without a system) surfaces as a root, which is the intended nudge rather than an error —
`system` is optional everywhere Backstage makes `spec.system` optional.
A second, PARALLEL
hierarchy, `deployment`, runs workload → cluster → environment over the same existing relations
(`workload.cluster`, `cluster.environment` — the latter serving BOTH hierarchies, the
one-relation-several-hierarchies case), so the picker on the Entity hierarchy/graph pages
demonstrates what parallel hierarchies are for; `load.sh` appends `deployment` to the dictionary
before loading. Ownership is deliberately NOT a hierarchy here: Port models it as the entity's
`$team` field, not a relation, and a hierarchy link is always a relation key.

**The deployment hierarchy's limit (2.35.0).** A hierarchy link is a SINGLE-valued relation, and
`cluster.environment` serves both hierarchies, so a cluster names exactly ONE environment: a shared
non-production cluster (`staging-k8s`, which also hosts `live-cart-gateway`'s test workload) sits
under `staging`, and a workload of another environment running on it is not visible as a
deployment-tree anomaly. The public saved query "Workloads outside their cluster's environment"
(`queries/09-workloads-outside-cluster-environment.json`) finds them. `workload.cluster` is optional,
so a workload without a cluster floats as a ROOT of the deployment tree — the intended nudge, as for
an orphan service in the architecture tree.

**Conventions.** Property names `snake_case`. Ownership is Port's `$team` (arrived with Phase 4,
v1.26.0, V31): each blueprint declares `ownership: {type: Direct}` (domain, product, system, service,
library, api, resource, dataset, cluster) or `ownership: {type: Inherited, path: service}`
(workload) — plus `{type: Inherited, path: consumer}` (`api_adoption`, `dataset_adoption`,
2.13.0). On entities, the top-level `team`
field IS the ownership — for Direct blueprints it must name an active `_team` entity (string or
array; validated on write, `TEAM_TARGET_MISSING` finding on read; renaming a `_team` cascades,
deleting a referenced one is `409`), for Inherited blueprints it is read-only and computed from
the `ownership.path`. `_user.team` (many, optional) is membership, a relation to `_team` entities.
Required relations are always single (Port forbids `required` + `many`). Every blueprint except the
two adoption relation entities (`api_adoption`/`dataset_adoption`, 2.13.0 — a declaration, not a
thing with pages of its own) carries `links` (`array` of `object`, ↔ `metadata.links`) plus named
link properties where the link has one meaning (`repository`, `docs`, `ci_pipeline`, `dashboard`, `logs`, `runbook`, `oncall_schedule`, `teams_channel`). Third parties are the `system.type` value `external` (2.35.0); there is no `external` boolean on `system`/`api` and no namespace rule — an export lands every document in the default namespace. `product_manager` (format: `user`) is the first `format: user` property — validated against `_user` entities on write, `USER_TARGET_MISSING` finding on read, renaming a `_user` cascades. `declared_by`
(`api_adoption`/`dataset_adoption`, 2.13.0) is the second `format: user` property, validated the
same way; `notes` (the same two blueprints) is the first `format: markdown` property — free
text, no further validation. **Regulatory flags (2.17.0)** are plain `boolean` properties, never yes/no enums: `gdpr`/`pci_dss`/`banking_outsourcing` on `service`, `api`, `resource` and `dataset` (on the first three ↔ the `yes`/`no` labels `gdpr`/`pci-dss`/`banking-outsourcing` on Component/API/Resource — widened from Resource-only by V43; `dataset` is Port-only, no label) and `cash_flow_impact`/`dora_cif` on `service` (↔ `cash-flow-impact`/`dora-cif` on Component). **Types (2.35.0).** `system.type` is a six-value taxonomy — `value-creation` (realises a customer-facing offering on its own), `shared-service` (a building block several products share), `integration` (communication and real-time information exchange), `data-and-reporting`, `infrastructure-and-platform` and `external` (provided by a third party) — matching the V50 re-curation of the Backstage System type dictionary (the conversion mapping copies `system.type` onto `spec.type` verbatim, so the two lists must agree or the mapping reports drift); the five sample systems use three of the six (`SampleEntitiesTest` exempts this one dictionary from the exercised-in-full rule). `product.type` is `payment-product|non-payment-product`. **Fill-in tiers (2.18.0, shipped in the sample since 2.35.0).** Every sample blueprint carries `tiers`, aligned by one rule: the same property has the SAME tier on every blueprint that declares it (`description`/`repository` 1, `lifecycle` 2, `exposure`/`hosting_model`/the regulatory flags 3, and so on), and every required property or relation is tiered. `BlueprintSync` carries `tiers` when the synced document has them.
`_user.employment_type` (`employee`/`contractor`) is a Port-only enum — Backstage User has no twin. No secrets,
connection strings or hostnames as properties, ever.

**Computed properties (phase 5, v1.27.0).** Twenty-four mirror/calculation/aggregation properties
across eleven blueprints, evaluated at entity read time (`.claude/docs/port-data-model.md`
"Computed properties"); `SampleEntitiesTest` derives every expected value from the sample
entity files rather than hardcoding them.

| Blueprint | id | kind | definition |
|---|---|---|---|
| `_team` | `member_count` | aggregation | target `_user`, `entities/count` — direct, via `_user`'s own `team` relation |
| `domain` | `critical_systems` | aggregation | target `system`, `entities/count`, query `criticality = critical`, `pathFilter` with two entries (a UNION, 2.35.0): `[{fromBlueprint: system, path: [domain]}, {fromBlueprint: system, path: [domain, parent_domain]}]` — the domain's own critical systems plus those of its direct sub-domains |
| `product` | `system_count` | aggregation | target `system`, `entities/count` — direct, inbound via `system.products` |
| `product` | `critical_systems` | aggregation | target `system`, `entities/count`, query `criticality = critical` — direct, inbound via `system.products` |
| `product` | `service_count` | aggregation | target `service`, `entities/count`, `pathFilter [{fromBlueprint: service, path: [system, products]}]` (reverse: service → system → product — `fromBlueprint` is the target). It over-counts on purpose: a system shared by several products counts its services for each of them, so the sum over products exceeds the number of services |
| `system` | `service_count` | aggregation | target `service`, `entities/count` — direct, via `service.system` |
| `system` | `cif_services` | aggregation (2.17.0) | target `service`, `entities/count`, query `dora_cif = true` — direct, via `service.system` |
| `system` | `cash_flow_services` | aggregation (2.17.0) | target `service`, `entities/count`, query `cash_flow_impact = true` — direct, via `service.system` |
| `dataset` | `producer_count` | aggregation (2.13.0) | target `service`, `entities/count`, `pathFilter [{fromBlueprint: service, path: [produces_datasets]}]` — reverse, one hop |
| `dataset` | `adoption_count` | aggregation (2.13.0) | target `dataset_adoption`, `entities/count` — direct, inbound via `dataset_adoption.dataset` |
| `api` | `adoption_count` | aggregation (2.13.0) | target `api_adoption`, `entities/count` — direct, inbound via `api_adoption.api` |
| `dataset` | `covenant_contract` | calculation (2.30.0), `format: url` | `"http://localhost:8082/toadie/dataset/" + (.identifier \| @uri)` — the Covenant resolver page for the dataset's contract(s); the base URL is edited per deployment in the blueprint's calculation; `contract_url` stays the stored link to the ODCS document itself |
| `api` | `covenant_contract` | calculation (2.30.0), `format: url` | `"http://localhost:8082/toadie/api/" + (.identifier \| @uri)` — same shape, `/toadie/api/`; Covenant (the companion contract-management app) owns the link and resolves it to the linked contract(s), Toadie stores nothing about it; `@uri` percent-encodes the identifier as ONE path segment (jq 1.6 set — pinned in `JqCalculationTest`); no `description` key, a calculation property carries none |
| `resource`, `dataset`, `service` | `hypatia_schema` | calculation (2.62.0), `format: url` | `"http://localhost:8092/toadie/<blueprint>/" + (.identifier \| @uri)` — the page of Hypatia (the companion catalog of database schemas) that lists the databases, schemas and tables linked to this entity, or says none is yet; Hypatia owns the links and Toadie stores nothing about them; the base URL is edited per deployment in the calculation of each of the three blueprints, as `covenant_contract`'s is |
| `service` | `domain_title` | mirror | `system.domain.$title` |
| `service` | `stack` | calculation | `((.properties.languages // []) + (.properties.frameworks // [])) \| join(", ")` |
| `service` | `risk` | calculation, colorized | `technology_status`/`lifecycle` black-list/deprecated → `high` (red), grey-zone/sunsetting → `medium` (yellow), else `low` (green) |
| `workload` | `service_lifecycle`, `env_type`, `languages` | mirror | `service.lifecycle`, `environment.type`, `service.languages` |
| `api_adoption` | `api_lifecycle` | mirror (2.13.0) | `api.lifecycle` — so a `deprecated` line shows on the adoption row |
| `dataset_adoption` | `dataset_lifecycle` | mirror (2.13.0) | `dataset.lifecycle` — so a `deprecated` contract shows on the adoption row |

An unresolvable value (a dangling relation, a jq failure, a type mismatch) is simply ABSENT —
never a finding, never a save blocker; `01-team.json`'s `member_count` is the one SYSTEM
blueprint extension (`_team` may add aggregation properties like any other field). Because an
aggregation's `target` must already be an ACTIVE blueprint, `domain.critical_systems`, `product`'s three aggregations,
`dataset`'s two aggregations (`producer_count` targets `service`,
`adoption_count` targets `dataset_adoption`), `api.adoption_count` (target `api_adoption`), and
`system`'s three aggregations name a blueprint that loads LATER in the numbered set — the
loader (`sample-data/port/commerce-payments/blueprints/load.sh`, `SampleData.loadBlueprints`) applies these in TWO
passes: every file first, with `aggregationProperties` stripped, then a second pass PUTs the
full file back onto every blueprint that declares one, once every target exists.

**Backstage mapping (the round-trip contract).** The contract that used to be prose and
test-side tables here is now DATA with one canonical home:
[`sample-data/port/commerce-payments/mapping/backstage.json`](../../sample-data/port/commerce-payments/mapping/backstage.json),
a conversion mapping document (`.claude/docs/conversion-mapping.md` has the format) — eight pairs
and 119 rules saying which property is which label, tag category, annotation, link or spec field,
which blueprint is which kind (`library` is Component selected by `spec.type: library`), how
ownership (`$team` -> `spec.owner`) and the
relations map, and which Group fields (`children`/`members`) are derived from the reverse side. It is
validated against the sample blueprints and the seeded registries (V22, V43, V47, V50) by `SampleBlueprintsTest`
(zero blocking findings, zero drift); do not restate its contents here. What stays prose:

- **Port-only (no pair, dropped on export)**: `product`, `dataset`, `api_adoption`,
  `dataset_adoption`, `environment`, `cluster`, `workload` — and, inside mapped blueprints, the
  properties and relations each pair lists under `lossy`: `_user.employment_type`, `system.products`,
  `service.schedule`/`produces_datasets`/`consumes_datasets`, `library.artifact`,
  `resource.hosted_on`. No registry change is needed for the baseline; `kubernetes-cluster` joins the
  Resource types only if clusters are ever exported.
- **Backstage-side fields the baseline does not carry yet**, declared under `lossy.backstage` so the
  mapping shows zero drift today: `spec.dependencyOf` (the inverse of `dependsOn`), `profile.picture`
  on Group, and on `library` `spec.providesApis`/`consumesApis`. They leave the list when the
  blueprints grow the matching properties. (Conversion phase 2 closed the other two: every mapped
  blueprint now has a `description` string property — Backstage `metadata.description` — and
  `library` has `subcomponent_of`, a `many: false` relation to ANOTHER LIBRARY: it cannot target
  `service`, which already references `library` through `uses_libraries`, and a relation target must
  exist when the blueprint is created, so the two cannot point at each other.)
- **`api` definitions** (2.35.0): the Port `api` stores NO inline definition document — the blueprint
  has no `definition` property. The mapping writes `spec.definition` with a `constant` rule
  (`# no definition recorded`; Backstage requires the field), which is export-only: an import
  discards `spec.definition` whatever it holds, and the placeholder appears on every exported API.
  The document itself lives where the `definition_url` points; that property is an independent leaf
  (since 2.31.0): a `copy` rule with the `url:` prefix writes it as the
  `backstage.io/definition-at-location` annotation (registered for API by V47), so an API with
  a URL gets the annotation next to the placeholder `spec.definition`, and one without a URL just
  the placeholder. On import the `url:` prefix is stripped; a value
  without it is `VALUE_UNMAPPED` and kept. A Backstage `$text` substitution is an OBJECT
  (`{$text: <url>}`), not a string, and resolving it would change the catalog's document model,
  so the mapping deliberately does not emit it. Upstream lists the annotation as deprecated in
  favour of `$text` (`.claude/docs/backstage-descriptor-format.md`); it is used here because it
  is the one string-valued carrier. The annotation is now a managed leaf of the `api` pair's
  footprint (`conversion/FootprintMerge.kt`): exporting over a stored file replaces or removes it,
  so a hand-set `backstage.io/definition-at-location` on such a file is no longer preserved. The
  import side is symmetric: a Backstage → Port conversion with merge over an API whose catalog
  document carries no annotation (any document exported before 2.31.0) clears the stored
  `definition_url` — re-export to Backstage first. A workspace keeps its stored mapping until it
  is replaced (`mapping/load.sh --delete && mapping/load.sh`, or a PUT), so these rules apply only
  after that.
- **Links**: `links` (array of `{title, url}`) <-> `metadata.links`; the named link properties
  (`ci_pipeline`, `dashboard`, `logs`, `runbook`, `oncall_schedule` with the title "On-call", `teams_channel`) are `link` rules with a fixed title.
- Ownership: the entity `team` field (string for single, array for multiple) is `spec.owner`; it is
  read-only on Inherited blueprints, computed from the ownership path.

**Deliberately out.** `deployment` and `incident` (Port defaults) — event-like records that only
make sense fed by CI/CD or the incident tool; add them with the first integration. An
`organization` root (single company; the top-level domains and teams are the roots). Per-environment
resource instances (a `resource` is the logical store, `orders-db`, one entity across environments),
VM/hypervisor/host inventory (a CMDB, not an architecture map — `cluster.virtualization` +
`hosting_model` + `datacenter` say what the map needs), scorecards (unsupported), secrets.
