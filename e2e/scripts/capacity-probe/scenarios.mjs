// The back-end request matrix B1-B16 of the capacity plan (3.4) as DATA: every scenario is a request
// shape built from the generated org's anchors, with a `core` flag and the concurrencies it runs at. The
// writes (B17, B18) live in phase-writes.mjs. Nothing here talks to a server: `lookup` answers the stored
// `{ id, updatedAt }` of an anchor, and a scenario whose anchor does not exist at the rung is reported as
// skipped with its reason instead of silently dropped.

/** Concurrencies of a full cell (K requests in flight) and of the core subset. */
export const FULL_KS = [1, 5, 20]
export const CORE_KS = [1, 5]

/** A common token (about one service in 24 carries it) for the `q` filter; the rare one is an identifier. */
export const COMMON_TOKEN = 'gateway'

export const ENTITIES = '/api/v1/entities'

/** `path?key=value&...` with repeated keys allowed (`[['blueprint','a'],['blueprint','b']]`); undefined values are dropped. */
export function withQuery(path, pairs) {
  const parts = pairs.filter(([, value]) => value !== undefined).map(([key, value]) => `${encodeURIComponent(key)}=${encodeURIComponent(value)}`)
  return parts.length === 0 ? path : `${path}?${parts.join('&')}`
}

const listPath = (pairs) => withQuery(ENTITIES, pairs)

/** The anchors a scenario reads one entity of (GET one, events), as `{ blueprint, identifier }`, without duplicates. */
export function anchorEntities(anchors) {
  const names = ['largestSystem', 'topProduct', 'mostConsumedApi', 'medianService', 'mostDependedOnService', 'orgDivision', 'productionEnvironment']
  const seen = new Set()
  const wanted = []
  for (const name of names) {
    const anchor = anchors?.[name]
    if (!anchor || seen.has(`${anchor.blueprint}/${anchor.identifier}`)) continue
    seen.add(`${anchor.blueprint}/${anchor.identifier}`)
    wanted.push({ blueprint: anchor.blueprint, identifier: anchor.identifier })
  }
  return wanted
}

/** The last page number of a list of `total` rows in pages of `pageSize` (at least 1). */
export const lastPage = (total, pageSize) => Math.max(1, Math.ceil(total / pageSize))

/**
 * Builds B1-B16. `counts` = the rung's per-blueprint counts (the generator's truth), `workloads` = stored
 * workloads as `{ id, updatedAt, identifier }` (B8's workload, B14's 200 targets), `documents` = `{ fresh, existing }`
 * import documents for B15 (`fresh` = identifiers the workspace does not hold, `existing` = rows it does),
 * `mappingId` = a conversion mapping without blocking findings (B13), `conformance` = whether conformance
 * is enabled (B9's second variant). Returns `{ scenarios, skipped }`.
 */
export function buildScenarios({
  anchors, lookup, counts = {}, workloads = [], documents = {}, mappingId, conformance = false,
}) {
  const scenarios = []
  const skipped = []
  const add = (scenario) => scenarios.push({ kind: 'cell', core: false, ks: FULL_KS, ...scenario })
  const skip = (id, variant, reason) => skipped.push({ id, variant, reason })
  const anchorOf = (name) => anchors?.[name]
  const stored = (name) => {
    const anchor = anchorOf(name)
    return anchor ? { anchor, ...(lookup(anchor.blueprint, anchor.identifier) ?? {}) } : undefined
  }
  const needs = (id, variant, name) => {
    const found = stored(name)
    if (!found) { skip(id, variant, `no ${name} anchor at this rung`); return undefined }
    if (found.id === undefined) { skip(id, variant, `${name} is not stored`); return undefined }
    return found
  }
  const get = (path) => ({ method: 'GET', path })

  // B1 - the first page of 20 rows of one blueprint (the environment list is the floor).
  for (const blueprint of ['service', 'workload', 'api_adoption', 'system', '_team', 'environment']) {
    add({ id: 'B1', variant: blueprint, name: `list page 1, 20 rows, ${blueprint}`, core: ['service', 'workload'].includes(blueprint),
      request: get(listPath([['blueprint', blueprint], ['page', 1], ['pageSize', 20]])) })
  }
  // B2 - the relation picker's page of 100, first and last page of `service`.
  const services = counts.service ?? 0
  add({ id: 'B2', variant: 'service-first', name: 'list service, 100 rows, first page', core: true,
    request: get(listPath([['blueprint', 'service'], ['page', 1], ['pageSize', 100]])) })
  if (lastPage(services, 100) > 1) {
    add({ id: 'B2', variant: 'service-last', name: 'list service, 100 rows, last page',
      request: get(listPath([['blueprint', 'service'], ['page', lastPage(services, 100)], ['pageSize', 100]])) })
  } else skip('B2', 'service-last', 'the rung holds a single page of services')
  // B3 - the free-text filter.
  const median = anchorOf('medianService')
  add({ id: 'B3', variant: 'common-token', name: `list service, q=${COMMON_TOKEN}`, core: true,
    request: get(listPath([['blueprint', 'service'], ['q', COMMON_TOKEN], ['page', 1], ['pageSize', 20]])) })
  if (median) {
    add({ id: 'B3', variant: 'rare-token', name: 'list service, q=one identifier',
      request: get(listPath([['blueprint', 'service'], ['q', median.identifier], ['page', 1], ['pageSize', 20]])) })
  } else skip('B3', 'rare-token', 'no medianService anchor at this rung')
  // B4 - the team filter: Direct on service, Inherited on workload, a whole org-unit.
  const squad = anchorOf('squad')
  const unit = anchorOf('orgUnit')
  if (squad) {
    add({ id: 'B4', variant: 'service-by-squad', name: 'list service by squad (Direct)',
      request: get(listPath([['blueprint', 'service'], ['team', squad.identifier], ['page', 1], ['pageSize', 20]])) })
    add({ id: 'B4', variant: 'workload-by-squad', name: 'list workload by squad (Inherited)', core: true,
      request: get(listPath([['blueprint', 'workload'], ['team', squad.identifier], ['page', 1], ['pageSize', 20]])) })
  } else { skip('B4', 'service-by-squad', 'no squad anchor at this rung'); skip('B4', 'workload-by-squad', 'no squad anchor at this rung') }
  if (unit) {
    add({ id: 'B4', variant: 'service-by-unit', name: 'list service by org-unit',
      request: get(listPath([['blueprint', 'service'], ['team', unit.identifier], ['page', 1], ['pageSize', 20]])) })
  } else skip('B4', 'service-by-unit', 'no orgUnit anchor at this rung')
  // B5 - sorted lists.
  for (const sort of ['title', '-updatedAt']) {
    add({ id: 'B5', variant: `sort-${sort}`, name: `list service sorted by ${sort}`,
      request: get(listPath([['blueprint', 'service'], ['sort', sort], ['page', 1], ['pageSize', 20]])) })
  }
  // B6 - the entity page's identity resolver.
  const hub = anchorOf('mostDependedOnService')
  if (hub) {
    add({ id: 'B6', variant: 'hub-service', name: 'identity lookup of the hub service', core: true,
      request: get(listPath([['blueprint', 'service'], ['identifier', hub.identifier]])) })
  } else skip('B6', 'hub-service', 'no mostDependedOnService anchor at this rung')
  // B7 - a list without a blueprint.
  for (const pageSize of [20, 100]) {
    add({ id: 'B7', variant: `all-${pageSize}`, name: `list without blueprint, ${pageSize} rows`,
      request: get(listPath([['page', 1], ['pageSize', pageSize]])) })
  }
  // B8 - one entity: the computed properties are the cost (aggregations, jq, mirrors).
  const one = [
    ['largest-system', 'largestSystem', true], ['top-product', 'topProduct', false], ['most-consumed-api', 'mostConsumedApi', false],
    ['median-service', 'medianService', true], ['org-division', 'orgDivision', false], ['environment', 'productionEnvironment', false],
  ]
  for (const [variant, name, core] of one) {
    const found = needs('B8', variant, name)
    if (found) add({ id: 'B8', variant, name: `GET one entity: ${variant}`, core, request: get(`${ENTITIES}/${found.id}`) })
  }
  if (workloads.length > 0) {
    add({ id: 'B8', variant: 'workload', name: 'GET one entity: workload (three mirrors, Inherited)',
      request: get(`${ENTITIES}/${workloads[Math.floor(workloads.length / 2)].id}`) })
  } else skip('B8', 'workload', 'no workload is stored')
  // B9 - the history page, and the conformance records with conformance on.
  const hubStored = needs('B9', 'events', 'mostDependedOnService')
  if (hubStored) {
    add({ id: 'B9', variant: 'events', name: 'history page 1 of the hub service', request: get(withQuery(`${ENTITIES}/${hubStored.id}/events`, [['page', 1], ['pageSize', 20]])) })
    if (conformance) {
      add({ id: 'B9', variant: 'conformance', name: 'conformance records of the hub service', request: get(withQuery(`${ENTITIES}/${hubStored.id}/conformance`, [['page', 1], ['pageSize', 20]])) })
    } else skip('B9', 'conformance', 'conformance is off')
  }
  // B10, B11 - the entity graph, whole and filtered.
  add({ id: 'B10', variant: 'whole', name: 'entity graph, no filter', core: true, request: get(`${ENTITIES}/graph`) })
  add({ id: 'B11', variant: 'service-api', name: 'entity graph, blueprints service + api',
    request: get(withQuery(`${ENTITIES}/graph`, [['blueprint', 'service'], ['blueprint', 'api']])) })
  if (unit) {
    add({ id: 'B11', variant: 'org-unit', name: 'entity graph, team = an org-unit',
      request: get(withQuery(`${ENTITIES}/graph`, [['team', unit.identifier]])) })
  } else skip('B11', 'org-unit', 'no orgUnit anchor at this rung')
  // B12 - the Errors report.
  add({ id: 'B12', variant: 'whole', name: 'Errors report, no filter', core: true, request: get(`${ENTITIES}/errors`) })
  add({ id: 'B12', variant: 'service', name: 'Errors report, blueprint service', request: get(withQuery(`${ENTITIES}/errors`, [['blueprint', 'service']])) })
  // B13 - the Port -> Backstage conversion export.
  if (mappingId !== undefined) {
    add({ id: 'B13', variant: 'catalog-documents', name: 'conversion export (catalog-documents)',
      request: get(`/api/v1/conversion-mappings/${mappingId}/catalog-documents`) })
  } else skip('B13', 'catalog-documents', 'no conversion mapping without blocking findings is stored')
  // B14 - the bulk-change dry run over 200 workloads.
  if (workloads.length > 0) {
    add({ id: 'B14', variant: 'workloads-200', name: 'bulk-change check, 200 workloads', core: true, request: {
      method: 'POST', path: `${ENTITIES}/bulk-change/check`, body: bulkChangeBody(workloads, 'degraded'),
    } })
  } else skip('B14', 'workloads-200', 'no workload is stored')
  // B15 - the import planner alone: 200 new documents, 200 existing ones.
  if ((documents.fresh ?? []).length > 0) {
    add({ id: 'B15', variant: 'all-new', name: 'import check, 200 new documents', request: { method: 'POST', path: `${ENTITIES}/import/check`, body: { documents: documents.fresh } } })
  } else skip('B15', 'all-new', 'no template document for new entities')
  if ((documents.existing ?? []).length > 0) {
    add({ id: 'B15', variant: 'all-existing', name: 'import check, existing documents', request: { method: 'POST', path: `${ENTITIES}/import/check`, body: { documents: documents.existing } } })
  } else skip('B15', 'all-existing', 'no existing document to re-submit')
  // B16 - a full paged extraction, one reader (sequences, not cells).
  const total = Object.values(counts).reduce((sum, value) => sum + value, 0)
  scenarios.push({ id: 'B16', variant: 'service-pages', name: 'extract every page of service, 100 rows', kind: 'sequence', core: false, ks: [1],
    pages: lastPage(services, 100), path: (page) => listPath([['blueprint', 'service'], ['page', page], ['pageSize', 100]]) })
  scenarios.push({ id: 'B16', variant: 'workspace-pages', name: 'extract the whole workspace, 100 rows a page', kind: 'sequence', core: false, ks: [1],
    pages: lastPage(total, 100), path: (page) => listPath([['page', page], ['pageSize', 100]]) })
  return { scenarios, skipped }
}

/** The request body of a bulk change of `health` over up to 200 stored workloads. */
export function bulkChangeBody(workloads, value) {
  return {
    blueprint: 'workload', field: 'properties.health', operation: 'SET', value,
    entities: workloads.slice(0, 200).map(({ id, updatedAt }) => ({ id, updatedAt })),
  }
}

/** What a run covers: `core` keeps the flagged scenarios at K 1 and 5; a quick run also shortens every cell. */
export function selectScenarios(scenarios, { core }) {
  return scenarios
    .filter((scenario) => !core || scenario.core)
    .map((scenario) => (core && scenario.ks.length > 1 ? { ...scenario, ks: scenario.ks.filter((k) => CORE_KS.includes(k)) } : scenario))
}

/** Import documents for B15: `count` copies of `templates` (cycled) under identifiers `prefix-1..count`, relations kept. */
export function freshDocuments(templates, count, prefix) {
  if (templates.length === 0) return []
  return Array.from({ length: count }, (_, index) => {
    const template = structuredClone(templates[index % templates.length])
    template.identifier = `${prefix}-${index + 1}`
    template.title = `${prefix} ${index + 1}`
    return template
  })
}
