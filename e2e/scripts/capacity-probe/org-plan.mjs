// The size model of the generated org: which blueprint holds how many entities at each rung of the
// ladder. Pure and SEED-FREE on purpose (every per-service draw is a hash of its ordinal), so
// `--print-plan` shows the exact rung table without generating a document and the same shape
// gives the same table for every seed.

import { MAX_ENTITIES_PER_BLUEPRINT, MAX_ENTITIES_TOTAL } from './replicate.mjs'
import { hash01 } from './random.mjs'

/** Import order of the sample blueprints (their file order): a document only references what precedes it. */
export const BLUEPRINT_ORDER = ['_team', '_user', 'domain', 'product', 'system', 'environment', 'cluster', 'resource',
  'dataset', 'library', 'api', 'service', 'workload', 'api_adoption', 'dataset_adoption']

/** Free slots kept under the total cap at the top rung, for the write probes. */
export const RESERVED_SLOTS = 50

/**
 * The default organisation. Every ratio lives here so one JSON file (`--shape`) can override any of
 * them; the generator and the planner read nothing else. `weights` are enum weights per
 * `<blueprint>.<property>` (values must exist in the blueprint's enum); `defects` are the rates of
 * deliberate violations the drift and invalid-row machinery rely on.
 */
export const DEFAULT_SHAPE = {
  servicesPerSystem: 6,
  systemZipf: 0.7,
  domains: { base: 8, servicesPer: 60, topLevel: 4 },
  products: { base: 6, servicesPer: 30, topLevel: 3, platformShare: 0.35, noneShare: 0.15 },
  teams: { squadsPerService: 1 / 7, squadsPerUnit: 6, unitsPerDivision: 5, usersPerSquad: 4 },
  environments: [
    { identifier: 'production', type: 'production' },
    { identifier: 'staging', type: 'staging' },
    { identifier: 'test', type: 'test' },
    { identifier: 'development', type: 'development' },
    { identifier: 'development-2', type: 'development' },
  ],
  clusters: { perEnvironmentBase: 2, servicesPer: 250, perEnvironmentMax: 8 },
  ratios: { resource: 1.25, api: 0.7, dataset: 0.3, library: 0.2 },
  workloadPresence: { production: 0.95, staging: 0.8, test: 0.5, development: 0.12, 'development-2': 0.08 },
  edges: {
    consumesApis: { mean: 2, max: 12 },
    consumesDatasets: { mean: 0.5, max: 6 },
    dependsOn: { mean: 1.8, max: 10 },
    uses: { mean: 1.3, max: 8, ownSystemShare: 0.5 },
    usesLibraries: { mean: 1.5, max: 8 },
    subcomponentShare: 0.05,
    mutualDependsOnShare: 0.03,
    sharedResourceShare: 0.08,
    sharedResources: { base: 3, servicesPer: 400 },
  },
  adoption: { rate: 0.7, orphanShare: 0.05, environmentShare: 0.3 },
  defects: {
    unownedServices: 0.04, twoTeams: 0.1, contractors: 0.08, usersInTwoTeams: 0.1,
    oncallMissing: 0.05, definitionMissing: 0.08, contractMissing: 0.1, resourceGreyZone: 0.03,
    invalidRate: 0.005,
  },
  flags: { gdpr: 0.35, pci_dss: 0.12, banking_outsourcing: 0.08, cash_flow_impact: 0.2, dora_cif: 0.1 },
  weights: {
    'service.type': { service: 70, job: 12, 'data-pipeline': 10, website: 8 },
    'service.lifecycle': { production: 70, experimental: 12, sunsetting: 10, deprecated: 8 },
    'service.technology_status': { 'white-list': 80, 'black-list': 5, 'grey-zone': 15 },
    'api.type': { openapi: 60, asyncapi: 15, grpc: 15, graphql: 8, 'web-sockets': 2 },
    'api.lifecycle': { production: 70, experimental: 12, sunsetting: 10, deprecated: 8 },
    'dataset.lifecycle': { production: 70, experimental: 12, sunsetting: 10, deprecated: 8 },
    'library.lifecycle': { production: 70, experimental: 12, sunsetting: 10, deprecated: 8 },
    'resource.type': { database: 45, cache: 20, 'message-broker': 15, 'analytical-database': 10, 'transaction-log': 10 },
    'system.criticality': { critical: 25, 'non-critical': 75 },
    'workload.health': { healthy: 85, degraded: 10, unhealthy: 5 },
    'api_adoption.status': { current: 80, migrating: 12, retiring: 8 },
    'dataset_adoption.status': { current: 80, migrating: 12, retiring: 8 },
    'domain.type': { 'core-value': 40, auxiliary: 25, generic: 20, 'tech-foundations': 15 },
  },
}

/** Deep merge of a JSON override over the default shape; unknown keys and wrong types throw. */
export function mergeShape(override, base = DEFAULT_SHAPE, path = 'shape') {
  if (override === undefined) return structuredClone(base)
  if (Array.isArray(base)) {
    if (!Array.isArray(override)) throw new Error(`${path} must be an array`)
    return structuredClone(override)
  }
  if (base !== null && typeof base === 'object') {
    if (override === null || typeof override !== 'object' || Array.isArray(override)) throw new Error(`${path} must be an object`)
    const open = path.endsWith('.weights') || path.endsWith('.workloadPresence') || /\.weights\.[^.]+$/.test(path)
    const merged = {}
    for (const key of Object.keys(override)) {
      if (!open && !(key in base)) throw new Error(`${path}.${key} is not a shape setting`)
    }
    for (const key of new Set([...Object.keys(base), ...Object.keys(override)])) {
      merged[key] = key in override
        ? (key in base ? mergeShape(override[key], base[key], `${path}.${key}`) : structuredClone(override[key]))
        : structuredClone(base[key])
    }
    return merged
  }
  if (typeof override !== typeof base) throw new Error(`${path} must be a ${typeof base}`)
  if (typeof override === 'number' && !Number.isFinite(override)) throw new Error(`${path} must be finite`)
  return override
}

const geometricOf = (unit, mean, max) => {
  if (mean <= 0) return 0
  const p = 1 / (1 + mean)
  return Math.min(max, Math.floor(Math.log(1 - unit) / Math.log(1 - p)))
}

/** The squad/unit/division sequence of a team tree grown to `count` teams (the tree is always valid on every prefix). */
export function teamSequence(count, teams) {
  const types = []
  let divisions = 0
  let units = 0
  let squads = 0
  while (types.length < count) {
    if (squads >= teams.squadsPerUnit * units) {
      if (units >= teams.unitsPerDivision * divisions) {
        types.push('org-division')
        divisions += 1
      } else {
        types.push('org-unit')
        units += 1
      }
    } else {
      types.push('team')
      squads += 1
    }
  }
  return types
}

const teamCountFor = (services, teams) => {
  const squads = Math.max(1, Math.round(services * teams.squadsPerService))
  const units = Math.ceil(squads / teams.squadsPerUnit)
  return squads + units + Math.ceil(units / teams.unitsPerDivision)
}

/** Per-service, hash-driven draws: which environments host it, how many edges it consumes, which are declared. */
export function servicePlans(shape) {
  const cache = []
  const environments = shape.environments.map((environment) => environment.identifier)
  return (index) => {
    if (cache[index]) return cache[index]
    const apiEdges = geometricOf(hash01(`ca:${index}`), shape.edges.consumesApis.mean, shape.edges.consumesApis.max)
    const datasetEdges = geometricOf(hash01(`cd:${index}`), shape.edges.consumesDatasets.mean, shape.edges.consumesDatasets.max)
    cache[index] = {
      workloads: environments
        .map((environment, position) => ({ environment: position, v: hash01(`wl:${index}:${position}`) / (shape.workloadPresence[environment] ?? 0) }))
        .filter((entry) => entry.v < 1),
      apiEdges: Array.from({ length: apiEdges }, (_, edge) => ({ declared: hash01(`aa:${index}:${edge}`), orphan: hash01(`ao:${index}:${edge}`) })),
      datasetEdges: Array.from({ length: datasetEdges }, (_, edge) => ({ declared: hash01(`da:${index}:${edge}`), orphan: hash01(`do:${index}:${edge}`) })),
    }
    return cache[index]
  }
}

/** The derived entities (workloads and both adoption kinds) of the first `services` services at the given thinning scales. */
export function derivedLists(planAt, shape, services, scales) {
  const workloads = []
  const apiAdoptions = []
  const datasetAdoptions = []
  const rate = shape.adoption.rate
  const orphan = shape.adoption.orphanShare * rate
  const workloadEnds = new Int32Array(services + 1)
  const apiEnds = new Int32Array(services + 1)
  const datasetEnds = new Int32Array(services + 1)
  for (let service = 0; service < services; service += 1) {
    const plan = planAt(service)
    for (const entry of plan.workloads) if (entry.v < scales.workload) workloads.push({ service, environment: entry.environment })
    plan.apiEdges.forEach((edge, position) => {
      if (edge.declared < rate * scales.apiAdoption) apiAdoptions.push({ service, edge: position, orphan: false })
    })
    plan.apiEdges.forEach((edge, position) => {
      if (edge.orphan < orphan * scales.apiAdoption) apiAdoptions.push({ service, edge: position, orphan: true })
    })
    plan.datasetEdges.forEach((edge, position) => {
      if (edge.declared < rate * scales.datasetAdoption) datasetAdoptions.push({ service, edge: position, orphan: false })
    })
    plan.datasetEdges.forEach((edge, position) => {
      if (edge.orphan < orphan * scales.datasetAdoption) datasetAdoptions.push({ service, edge: position, orphan: true })
    })
    workloadEnds[service + 1] = workloads.length
    apiEnds[service + 1] = apiAdoptions.length
    datasetEnds[service + 1] = datasetAdoptions.length
  }
  return { workloads, apiAdoptions, datasetAdoptions, workloadEnds, apiEnds, datasetEnds }
}

/** Per-blueprint counts for the first `services` services. */
function countsFor(services, shape, derived) {
  const squadsOf = (teamTotal) => teamSequence(teamTotal, shape.teams).filter((type) => type === 'team').length
  const teamTotal = teamCountFor(services, shape.teams)
  const environments = shape.environments.length
  const clustersPer = Math.min(
    shape.clusters.perEnvironmentMax,
    shape.clusters.perEnvironmentBase + Math.floor(services / shape.clusters.servicesPer),
  )
  const atLeastOne = (value) => Math.max(1, Math.round(value))
  return {
    _team: teamTotal,
    _user: shape.teams.usersPerSquad * squadsOf(teamTotal),
    domain: shape.domains.base + Math.floor(services / shape.domains.servicesPer),
    product: shape.products.base + Math.floor(services / shape.products.servicesPer),
    system: atLeastOne(services / shape.servicesPerSystem),
    environment: environments,
    cluster: environments * clustersPer,
    resource: atLeastOne(services * shape.ratios.resource),
    dataset: atLeastOne(services * shape.ratios.dataset),
    library: atLeastOne(services * shape.ratios.library),
    api: atLeastOne(services * shape.ratios.api),
    service: services,
    workload: derived.workloadEnds[services],
    api_adoption: derived.apiEnds[services],
    dataset_adoption: derived.datasetEnds[services],
  }
}

const totalOf = (counts) => Object.values(counts).reduce((sum, value) => sum + value, 0)

/**
 * The scale (<= 1) that thins a derived blueprint just under `cap`. Thinning is a hash threshold,
 * so every smaller prefix stays consistent with the final one.
 */
function fitScale(count, cap) {
  let scale = 1
  while (count(scale) > cap) scale *= 0.995
  return scale
}

/**
 * Plans the ladder. `rungs` are target entity totals (ascending); the result gives, per rung, the
 * cumulative count of every blueprint, so that rung r is a valid smaller organisation of the same
 * shape and each wave is the difference of two neighbouring rungs.
 */
export function planOrg({
  rungs, shape = DEFAULT_SHAPE,
  caps = { total: MAX_ENTITIES_TOTAL, perBlueprint: MAX_ENTITIES_PER_BLUEPRINT, reserve: RESERVED_SLOTS },
}) {
  if (!Array.isArray(rungs) || rungs.length === 0) throw new Error('planOrg needs at least one rung')
  for (let index = 0; index < rungs.length; index += 1) {
    if (!Number.isInteger(rungs[index]) || rungs[index] < 100) throw new Error(`rung ${rungs[index]} must be an integer >= 100`)
    if (index > 0 && rungs[index] <= rungs[index - 1]) throw new Error('rungs must be strictly ascending')
  }
  const notes = []
  const ceiling = caps.total - caps.reserve
  const targets = rungs.map((rung) => {
    if (rung > ceiling) notes.push(`rung ${rung} exceeds the ${caps.total}-entity cap less ${caps.reserve} reserved slots; planned as ${ceiling}`)
    return Math.min(rung, ceiling)
  })
  for (let index = 1; index < targets.length; index += 1) {
    if (targets[index] <= targets[index - 1]) throw new Error(`rungs ${rungs[index - 1]} and ${rungs[index]} collapse onto one planned size`)
  }
  const planAt = servicePlans(shape)
  const top = targets[targets.length - 1]

  const evaluate = (services) => {
    const unscaled = derivedLists(planAt, shape, services, { workload: 1, apiAdoption: 1, datasetAdoption: 1 })
    const scales = {
      workload: fitScale((scale) => derivedLists(planAt, shape, services, { workload: scale, apiAdoption: 1, datasetAdoption: 1 }).workloads.length, caps.perBlueprint),
      apiAdoption: fitScale((scale) => derivedLists(planAt, shape, services, { workload: 1, apiAdoption: scale, datasetAdoption: 1 }).apiAdoptions.length, caps.perBlueprint),
      datasetAdoption: fitScale((scale) => derivedLists(planAt, shape, services, { workload: 1, apiAdoption: 1, datasetAdoption: scale }).datasetAdoptions.length, caps.perBlueprint),
    }
    const derived = (scales.workload === 1 && scales.apiAdoption === 1 && scales.datasetAdoption === 1)
      ? unscaled : derivedLists(planAt, shape, services, scales)
    return { scales, derived, counts: countsFor(services, shape, derived) }
  }
  const fits = (counts, target) => totalOf(counts) <= target && Object.values(counts).every((value) => value <= caps.perBlueprint)

  let low = 1
  let high = top
  while (low < high) {
    const middle = Math.ceil((low + high) / 2)
    if (fits(evaluate(middle).counts, top)) low = middle
    else high = middle - 1
  }
  const finalServices = low
  const finalEvaluation = evaluate(finalServices)
  if (!fits(finalEvaluation.counts, top)) notes.push(`even one service exceeds the top rung (${totalOf(finalEvaluation.counts)} entities)`)
  const { scales, derived: finalDerived } = finalEvaluation
  const serviceCounts = new Map()
  const countAt = (services) => {
    if (!serviceCounts.has(services)) serviceCounts.set(services, countsFor(services, shape, finalDerived))
    return serviceCounts.get(services)
  }

  let previous = 1
  const planned = targets.map((target, index) => {
    let lowK = previous
    let highK = finalServices
    while (lowK < highK) {
      const middle = Math.ceil((lowK + highK) / 2)
      if (fits(countAt(middle), target)) lowK = middle
      else highK = middle - 1
    }
    const counts = countAt(lowK)
    if (!fits(counts, target)) notes.push(`rung ${rungs[index]} is below the smallest organisation of this shape (${totalOf(counts)} entities)`)
    previous = lowK
    return { index, requested: rungs[index], target, services: lowK, total: totalOf(counts), counts: { ...counts } }
  })
  const cuts = Object.fromEntries(BLUEPRINT_ORDER.map((blueprint) => [blueprint, planned.map((rung) => rung.counts[blueprint])]))
  for (const [blueprint, values] of Object.entries(cuts)) {
    for (let index = 1; index < values.length; index += 1) {
      if (values[index] < values[index - 1]) throw new Error(`internal: ${blueprint} shrinks between rungs`)
    }
  }
  return { shape, caps, rungs: planned, cuts, scales, notes, planAt, derived: finalDerived, finalServices }
}

/** The rung table as markdown (what `--print-plan` shows; `extra` adds per-rung columns, e.g. the realised bytes). */
export function renderPlan(plan, extra = []) {
  const columns = [['Rung', (rung) => String(rung.requested)], ['Total', (rung) => String(rung.total)],
    ['services', (rung) => String(rung.counts.service)], ['systems', (rung) => String(rung.counts.system)],
    ['teams', (rung) => String(rung.counts._team)], ['users', (rung) => String(rung.counts._user)],
    ['apis', (rung) => String(rung.counts.api)], ['resources', (rung) => String(rung.counts.resource)],
    ['workloads', (rung) => String(rung.counts.workload)], ['api adoptions', (rung) => String(rung.counts.api_adoption)],
    ['dataset adoptions', (rung) => String(rung.counts.dataset_adoption)], ...extra]
  const lines = [`| ${columns.map(([name]) => name).join(' | ')} |`, `|${columns.map(() => '---:').join('|')}|`]
  for (const rung of plan.rungs) lines.push(`| ${columns.map(([, cell]) => cell(rung)).join(' | ')} |`)
  for (const note of plan.notes) lines.push('', `Note: ${note}`)
  const thinned = Object.entries(plan.scales).filter(([, scale]) => scale < 1)
  if (thinned.length > 0) {
    lines.push('', `Thinned to stay under the per-blueprint cap: ${thinned.map(([kind, scale]) => `${kind} x${scale.toFixed(2)}`).join(', ')}`)
  }
  return lines.join('\n')
}
