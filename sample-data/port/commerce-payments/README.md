# Commerce and payments: Port ontology

This standalone Port demo models a commerce and payments platform as two dependent sets:

- [`blueprints/`](blueprints/) contains fifteen numbered blueprint definitions.
- [`entities/`](entities/) contains fifteen numbered files with 76 entity instances.

A third, optional set, [`queries/`](queries/), holds thirteen public saved entity queries that
focus the Entity graph and Entity hierarchy canvases on the adoption, product, dataset and
regulatory-flag and deployment models. It is loaded after the entities.

A fourth, optional file, [`mapping/backstage.json`](mapping/backstage.json), is the default
[Backstage conversion mapping](#backstage-conversion-mapping): the data that says how these
blueprints correspond to Backstage's seven kinds. It is loaded after the blueprints.

The numbering is dependency order. Load all blueprint definitions before any entity instances.
The related Backstage demo uses the same broad business vocabulary, but neither sample depends on
the other.

The first two definitions extend the protected `_team` and `_user` system blueprints seeded by
V31. The remaining thirteen are ordinary sample blueprints. The model uses two named hierarchies
in parallel: `composition` for organisation and architecture containment, and `deployment` for
workload → cluster → environment placement. A relation may participate in both.

| # | Blueprint | Role | `composition` parent | `deployment` parent |
|---:|---|---|---|---|
| 01 | `_team` | organisation | `parent` | — |
| 02 | `_user` | people | — | — |
| 03 | `domain` | business domain | `parent_domain` | — |
| 04 | `product` | commercial offering | `parent_product` | — |
| 05 | `system` | software system | `domain` | — |
| 06 | `environment` | runtime environment | — | — |
| 07 | `cluster` | runtime cluster | `environment` | `environment` |
| 08 | `resource` | data/infrastructure resource | `system` | — |
| 09 | `dataset` | data contract surface | `system` | — |
| 10 | `library` | shared component | `system` | — |
| 11 | `api` | API or event contract | `system` | — |
| 12 | `service` | service, site, job, or pipeline | `system` | — |
| 13 | `workload` | deployed service instance | `service` | `cluster` |
| 14 | `api_adoption` | declared API usage | `consumer` | — |
| 15 | `dataset_adoption` | declared dataset usage | `consumer` | — |

Every blueprint has instances, every declared property and relation is used at least once, and
every entity validates without findings. The entity set covers every value of the mirrored type
and lifecycle dictionaries (bar the System types: the five sample systems exercise three of the
six values of that taxonomy, a deliberate exemption in `SampleEntitiesTest`), direct and inherited ownership, relation arrays, and an explicit
null relation.

Since 2.17.0 every service, API, resource and dataset carries the regulatory flags (`gdpr`,
`pci_dss`, `banking_outsourcing`; services additionally `cash_flow_impact` and `dora_cif`, which
the `system` blueprint counts), and both users carry an `employment_type`. Since 2.35.0 every
blueprint also ships fill-in `tiers`, aligned so that one property has one tier everywhere, and the
sample ontology is revised: teams carry a `teams_channel`, systems a six-value `type` (third parties
are the type `external`), products are payment or non-payment, APIs store no inline definition,
services get an `oncall_schedule` link, and the adoptions declare a `contract_version`.

## Load with the scripts

The scripts need `bash`, `curl`, and `jq`. They log in with the seed admin by default; override
`TOADIE_URL`, `TOADIE_EMAIL`, or `TOADIE_PASSWORD` when needed.

```bash
sample-data/port/commerce-payments/blueprints/load.sh
sample-data/port/commerce-payments/entities/load.sh
sample-data/port/commerce-payments/queries/load.sh   # optional: the saved queries below
sample-data/port/commerce-payments/mapping/load.sh   # optional: the Backstage conversion mapping below
```

The blueprint loader ensures both `composition` and `deployment` exist in the `hierarchies`
dictionary. It then loads definitions in two passes: first without forward-targeting aggregation
properties, then PUTs the complete definitions after all targets exist. `_team` and `_user` are
extended; thirteen definitions are created. The entity loader creates all 76 instances in
dependency order.

Both loaders are safe to rerun. Existing ordinary blueprints and entities are reported as skipped;
the protected system blueprints are PUT again to the sample definition, and definitions with
aggregation properties receive their second-pass PUT.

## Source references

By default both loaders stamp every blueprint and entity they create or extend with the public
raw-GitHub address of its own sample file: `sourceUrl = $TOADIE_SOURCE_BASE/blueprints/<file>` or
`$TOADIE_SOURCE_BASE/entities/<file>` (an entity's `sourceUrl` names the ARRAY file it came from,
since the sync picker matches an entity by identifier inside one). A freshly loaded workspace
therefore shows a clean Port Errors report (while ADR conformance is on, `storefront-web` and `storefront-bff` deliberately share one
repository address, so two orange `REPOSITORY_SHARED` findings, one on each, are expected after the first conformance
reconciliation), and **Sync from source** — in the Blueprints and
Entities row menus and editors — works right away, provided the app has outbound https access to
`raw.githubusercontent.com`. Set `TOADIE_SOURCE_BASE` to point the loaders at a fork or branch's
own checkout, or to an empty string to load completely without source references. With sources, every row
starts "Never synced" until its first Sync from source; without them, every row reads "No source"
and the Port Errors report lists 91 gray `SOURCE_MISSING` findings — one per blueprint and
entity — until sources are set by hand. `--delete` is unaffected either way: it
resolves rows by their stored identifiers, not by their source references.

## Load through the Port UI

The UI requires one dictionary step that the blueprint loader performs automatically:

1. Open **Port → Hierarchies** at `/hierarchies` and add `deployment`. Keep the seeded
   `composition` value.
2. Open **Port → Import** at `/ontology/import`, select all fifteen `blueprints/*.json` files,
   and turn **Replace existing definitions** on. Check the batch, then import it. `_team` and
   `_user` report `UPDATED`; the other thirteen report `CREATED` on a fresh workspace.
3. On the same Port import page, select all fifteen `entities/*.json` files. Check the batch, then
   import it. A fresh workspace reports 76 `CREATED` rows with no findings.

The replacement switch is required for the definition batch because `_team` and `_user` already
exist. Without it their sample extensions remain unapplied and the team/user entity documents
fail on their added fields. Reimporting unchanged definitions with replacement enabled updates
the matching definitions; reimporting unchanged entities with replacement disabled reports 76
`EXISTS` rows and stores nothing.

## What the entity files contain

| Blueprint | Count and examples |
|---|---|
| `_team` | 4: tribes and squads |
| `_user` | 2: `anna.kowalska`, `marek.nowak` |
| `domain` | 5, including `commerce`, `payments`, and `back-office` |
| `product` | 5: `commerce-suite`, `shop`, `pay`, `invoicing`, `dev-portal` |
| `system` | 5, including `storefront`, `payments`, and `developer-portal`, each delivering one or more products |
| `environment` | 4: production, staging, test, development |
| `cluster` | 4 Kubernetes clusters |
| `resource` | 8 databases, event stores, and caches |
| `dataset` | 5: `product-catalog`, `orders`, `payments-ledger`, `settlements-daily`, `catalog-search-index` |
| `library` | 2: `acme-commons`, `payments-sdk` |
| `api` | 6 API and event contracts |
| `service` | 10 services, sites, jobs, and pipelines |
| `workload` | 9 runtime deployments |
| `api_adoption` | 4 declared API consumptions, one contract-version-less |
| `dataset_adoption` | 3 declared dataset consumptions, one contract-version-less |

Eleven blueprints define twenty-four computed properties evaluated on reads:

| Blueprint | Computed properties |
|---|---|
| `_team` | aggregation `member_count` |
| `domain` | aggregation `critical_systems` (the domain's own critical systems plus its direct sub-domains') |
| `product` | aggregations `system_count`, `critical_systems`, `service_count` (a shared system's services count once per product) |
| `system` | aggregations `service_count`, `cif_services`, `cash_flow_services` |
| `resource` | calculation `hypatia_schema` |
| `dataset` | aggregations `producer_count`, `adoption_count`; calculations `covenant_contract`, `hypatia_schema` |
| `api` | aggregation `adoption_count`; calculation `covenant_contract` |
| `service` | mirror `domain_title`; calculations `stack`, `risk`, `hypatia_schema` |
| `workload` | mirrors `service_lifecycle`, `env_type`, `languages` |
| `api_adoption` | mirror `api_lifecycle` |
| `dataset_adoption` | mirror `dataset_lifecycle` |

Computed values are merged into response properties and are never accepted as write input.
Unresolvable computed values are absent rather than
findings. Ownership is direct on domain, product, system, service, library, API, resource,
cluster, and dataset; workload ownership is inherited through its `service` relation, and
`api_adoption`/`dataset_adoption` ownership is inherited through their `consumer` relation.

## Saved queries

Each file in [`queries/`](queries/) is one `POST /api/v1/entity-queries` body (`name`,
`visibility`, `query`). All are `PUBLIC`, so every user finds them in the query bar's picker on
the Entity graph and Entity hierarchy pages; picking one runs it. Their names start with
`Sample:`. The counts are over the full 76-entity sample (`SampleQueriesTest` pins them).

| Query | Shows | Nodes |
|---|---|---:|
| API consumption (who uses which API) | each `api_adoption` with its consuming service and the API it declares | 11 |
| Dataset consumption (who reads which dataset) | the same for `dataset_adoption` | 8 |
| Adoptions in flight (migrating or retiring) | API and dataset adoptions whose `status` is `migrating` or `retiring`, with consumer and target | 11 |
| Products and the systems that deliver them | every `product` with the systems whose `products` relation names it | 10 |
| Dataset ownership and lineage | every `dataset` with its owning team, producing services and consuming services | 14 |
| PCI-DSS services and what they touch | services with `pci_dss: true`, their system, and everything they use, consume, produce or depend on | 11 |
| DORA critical functions and their footprint | services with `dora_cif: true`, their system, resources and owning teams | 9 |
| Banking-outsourcing scope across blueprints | services, APIs, resources and datasets with `banking_outsourcing` true, with their system | 12 |
| Workloads outside their cluster's environment | workloads whose environment differs from their cluster's (a shared non-prod cluster hosting a test workload) | 4 |
| API consumption without a declared adoption | each `consumes_apis` pair that has no `api_adoption` naming both the service and the API (`NOT EXISTS`) | 10 |
| API adoptions whose consumer does not list the API | each `api_adoption` whose consumer's `consumes_apis` lacks the API it declares | 3 |
| Dataset consumption without a declared adoption | the `consumes_datasets` twin of the first | 6 |
| Dataset adoptions whose consumer does not list the dataset | the `consumes_datasets` twin of the second | 3 |

The last four use the `NOT EXISTS { … }` predicate (2.36.0) to cross-check the double bookkeeping
of relation and adoption in both directions. They are deliberately non-empty: eight consumptions
have no declared adoption, and two `retiring` declarations (`checkout-service` → `acquirer-rest`,
`settlement-pipeline` → `orders`) name a consumer that no longer lists the API or dataset.

`queries/load.sh` takes its environment variables from its own header. A query is parsed when saved but only checked against the blueprints when applied, so load the
blueprints and entities first. Rows are owned by the loading user and a name is unique per
owner: a rerun reports `exists, skipped` for every query and never overwrites an edited row.

**Checks (2.46.0, opt-in).** `queries/load.sh --checks` loads the files as above and then marks the
caller's own rows of files 10-13 as **checks** (`PUT /api/v1/entity-queries/{id}/check`, ADMIN only —
the default admin account can; any other user sees "needs an administrator" and the load still
succeeds; the mark is bound to the stored text, so a row whose text differs from the sample file is left unmarked). The Port **Errors** report then evaluates the four queries and lists every entity each one
returns, named after the query, as a report-only `CHECK_MATCHED` finding: 10, 3, 6 and 3 entities
(`SampleQueriesTest` pins them), so a marked sample workspace shows 22 `CHECK_MATCHED` findings (one per entity per
check) beside its otherwise clean report (bar the two expected `REPOSITORY_SHARED` findings while conformance is on). That is why marking is not the default: the default load keeps a freshly loaded
workspace's Errors report clean (bar those two). A check loses its mark when a non-admin renames it or edits its text, when it goes
private, or when it is deleted; `--delete` needs nothing extra.

## Backstage conversion mapping

[`mapping/backstage.json`](mapping/backstage.json) is a conversion mapping document
(`schemaVersion` 1): the stored DATA — never server code — that says which Port blueprint is which
Backstage kind and which property, relation or title field becomes which label, tag category,
annotation, link or spec field. It holds eight pairs and 119 rules: `_team` → Group, `_user` →
User, `domain` → Domain, `system` → System, `service` and `library` → Component (the library pair
is selected by `spec.type: library` and writes that type as a constant), `api` → API and
`resource` → Resource. `product`, `dataset`, `environment`, `cluster`, `workload`, `api_adoption`
and `dataset_adoption` are Port-only and have no pair. What a pair deliberately does not carry is
declared under its `lossy` member, on both sides (Port properties and relations, and Backstage
fields such as `spec.dependencyOf`). The wire format is the `ConversionMappingDocument` schema
in the OpenAPI contract; `.claude/docs/ontology.md` ("Backstage export mapping") has the
design notes.

The server validates the document against the CURRENT blueprints and registries when it is stored
and again on every read: blocking findings refuse the write, drift (an enum that is no longer the
registry's list, a label key that was deleted) is reported but never blocks. `SampleBlueprintsTest`
stores this file and requires zero findings and zero drift, so a blueprint enum or a registry that
changes without the other fails the build. Load it with `mapping/load.sh` (after the blueprints;
`TOADIE_MAPPING_NAME` renames it; a rerun reports `exists, skipped`), review it on the Port Errors
report, and read it back with `GET /api/v1/conversion-mappings`.

The mapping also drives the Port → Backstage export: `GET /api/v1/conversion-mappings/{id}/catalog-documents`
converts the stored entities of the eight mapped blueprints into catalog documents (optionally filtered
like the Entity graph, and merged over matching stored catalog files). The checked-in Backstage sample
[`catalog-info.yaml`](../../backstage/commerce-payments/catalog-info.yaml) is that export of THIS sample,
bar three hand-restored edits that carry its four deliberate findings — `SampleConversionTest` keeps the two in step, so a change
to a mapped blueprint or entity here means regenerating the Backstage file (see its README). The 34
entities of the Port-only blueprints come back as `SKIPPED` rows. The eight mapped blueprints each carry
a `description` property (Backstage `metadata.description`); the two entities with several `team` values
(`domain` `payments`, `service` `payments-gateway`) keep their FIRST team as the Backstage owner and the
export reports `OWNER_TRUNCATED`, so the primary team is listed first. The import engine is a later phase.

## Remove the demo

Delete the mapping and saved queries first (optional), then entity instances before definitions:

```bash
sample-data/port/commerce-payments/mapping/load.sh --delete
sample-data/port/commerce-payments/queries/load.sh --delete
sample-data/port/commerce-payments/entities/load.sh --delete
sample-data/port/commerce-payments/blueprints/load.sh --delete
```

The entity loader deletes in reverse dependency order. The blueprint loader first removes
forward-targeting aggregations and then deletes the thirteen ordinary definitions in reverse
order. A reference from outside the sample causes a `409` and is reported rather than forced.

Cleanup deliberately keeps the protected `_team` and `_user` rows and keeps both hierarchy
dictionary entries. Because the loader extended the system blueprints, `--delete` does not restore
their fresh V31 definitions; rerunning the loader reapplies the sample extensions. Cleanup affects
only records described by this demo and preserves unrelated local data.
