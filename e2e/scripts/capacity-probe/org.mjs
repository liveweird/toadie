// The seeded, realistic Port ontology generator for the capacity probe (plan 3.2). Pure: blueprints
// in, waves of import batches out. Enums, required lists, relation targets and formats are read from
// the blueprints handed in (the fifteen samples), never hard-coded; only the SHAPE of the
// organisation (who owns what, who depends on whom) is this module's own.
//
// The rung ladder is one growing organisation: every entity has an ordinal inside its blueprint, a
// wave is the slice of ordinals a rung adds, and a document only references ordinals its own wave
// can already see, so every prefix of waves is a valid smaller org.

import { createHash } from 'node:crypto'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { createRandom, hash01, zipfSampler } from './random.mjs'
import { BLUEPRINT_ORDER, DEFAULT_SHAPE, mergeShape, planOrg, renderPlan, teamSequence } from './org-plan.mjs'
import {
  buildProperties, generateLinks, isoAfter, nameFor, personFor, Pool, prose,
} from './org-support.mjs'
import { MAX_ENTITIES_PER_BLUEPRINT, MAX_ENTITIES_TOTAL } from './replicate.mjs'

export { BLUEPRINT_ORDER, DEFAULT_SHAPE, mergeShape, planOrg, renderPlan }

/** Payload profiles: how much optional content an entity carries, which decides the bytes per entity. */
export const PROFILES = {
  lean: {
    fill: 0.3, descriptionChance: 0.3, descriptionLength: [30, 80], links: [0, 1], notesChance: 0.1, noteLength: [20, 60], iconChance: 0.2,
  },
  typical: {
    fill: 0.6, descriptionChance: 0.8, descriptionLength: [60, 160], links: [1, 2], notesChance: 0.2, noteLength: [40, 120], iconChance: 0.5,
  },
  rich: {
    fill: 0.9, descriptionChance: 0.98, descriptionLength: [300, 1000], links: [3, 5], notesChance: 0.6, noteLength: [200, 600], iconChance: 1,
  },
}

/** Hand-maintained blueprints get a source reference in `--sources mixed`; machine-reported ones stay source-less. */
export const HAND_MAINTAINED = new Set(['service', 'api', 'library', 'system', 'domain', 'product', 'resource', 'dataset',
  '_team', 'cluster', 'environment'])

export const SOURCE_MODES = ['none', 'mixed', 'all']
export const INVALID_KINDS = ['unknown-enum', 'missing-required', 'unknown-target', 'duplicate', 'unknown-blueprint']
export const BATCH_LIMIT = 200
const MUTUAL_REACH = 20

/** The sample blueprints, parsed, in import order. */
export function readSampleBlueprints(root) {
  const directory = join(root, 'sample-data/port/commerce-payments/blueprints')
  return readdirSync(directory).filter((file) => /^\d\d-.*\.json$/.test(file)).sort()
    .map((file) => JSON.parse(readFileSync(join(directory, file), 'utf8')))
}

/** Stable JSON: object keys sorted, so a digest never depends on property insertion order. */
export function canonicalJson(value) {
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(',')}]`
  if (value !== null && typeof value === 'object') {
    return `{${Object.keys(value).sort().filter((key) => value[key] !== undefined)
      .map((key) => `${JSON.stringify(key)}:${canonicalJson(value[key])}`).join(',')}}`
  }
  return JSON.stringify(value)
}

const sha256 = (text) => createHash('sha256').update(text).digest('hex')
const bytesOf = (document) => Buffer.byteLength(JSON.stringify({ properties: document.properties, relations: document.relations }))
  + (document.team === undefined ? 0 : Buffer.byteLength(JSON.stringify(document.team)))

/**
 * The four deliberate blueprint tightenings and their reversal (plan 3.2 "Defects"). Documents are
 * the complete blueprint JSON, ready to PUT (the caller adds the source reference it stamped).
 */
export function driftEdits(blueprints) {
  const byIdentifier = Object.fromEntries(blueprints.map((blueprint) => [blueprint.identifier, blueprint]))
  const need = (identifier) => {
    if (!byIdentifier[identifier]) throw new Error(`drift needs the ${identifier} blueprint`)
    return byIdentifier[identifier]
  }
  const edits = [
    ['service', (document) => { document.schema.required = [...new Set([...(document.schema.required ?? []), 'oncall_schedule'])] }],
    ['api', (document) => { document.schema.required = [...new Set([...(document.schema.required ?? []), 'definition_url'])] }],
    ['dataset', (document) => { document.schema.required = [...new Set([...(document.schema.required ?? []), 'contract_url'])] }],
    ['resource', (document) => {
      const property = document.schema.properties.technology_status
      property.enum = property.enum.filter((value) => value !== 'grey-zone')
      if (property.enumColors) delete property.enumColors['grey-zone']
    }],
  ]
  return {
    on: edits.map(([identifier, change]) => {
      const document = structuredClone(need(identifier))
      change(document)
      return { identifier, document }
    }),
    off: edits.map(([identifier]) => ({ identifier, document: structuredClone(need(identifier)) })),
    violations: {
      service: 'oncall_schedule missing', api: 'definition_url missing', dataset: 'contract_url missing', resource: 'technology_status = grey-zone',
    },
  }
}

const teamValue = (identifiers) => (identifiers.length === 1 ? identifiers[0] : identifiers)

/**
 * Generates the whole ladder. Returns `{ waves, invalid, drift, truth, digest, entities, stats, ... }`:
 * `waves[w].batches[b]` = `{ documents, expect, sourceUrl?, cls }` (`expect` is the status the import must
 * report per document: `CREATED`, or the deliberate `INVALID`/`CONFLICT`).
 */
export function generateOrg({
  blueprints, plan, seed = 'toadie-capacity', profile = 'typical', sources = 'mixed',
}) {
  const profileDefinition = PROFILES[profile]
  if (!profileDefinition) throw new Error(`profile must be one of ${Object.keys(PROFILES).join(', ')}`)
  if (!SOURCE_MODES.includes(sources)) throw new Error(`sources must be one of ${SOURCE_MODES.join(', ')}`)
  const definitions = Object.fromEntries(blueprints.map((blueprint) => [blueprint.identifier, blueprint]))
  for (const identifier of BLUEPRINT_ORDER) if (!definitions[identifier]) throw new Error(`the ${identifier} blueprint is missing`)

  const { shape, cuts } = plan
  const waveCount = plan.rungs.length
  const root = createRandom(`${seed}`)
  const cutOf = (blueprint, wave) => cuts[blueprint][wave]
  const startOf = (blueprint, wave) => (wave === 0 ? 0 : cuts[blueprint][wave - 1])
  const finalCount = Object.fromEntries(BLUEPRINT_ORDER.map((blueprint) => [blueprint, cuts[blueprint][waveCount - 1]]))
  const waveOfOrdinal = (blueprint, ordinal) => cuts[blueprint].findIndex((cut) => ordinal < cut)
  const zipfSystems = zipfSampler(Math.max(1, finalCount.system), shape.systemZipf)
  const rngOf = (blueprint, ordinal, label = '') => root.fork(`${blueprint}/${ordinal}/${label}`)

  // ---- identities: every entity's name is known up front, so a document can name a later sibling (mutual pairs).
  const entities = Object.fromEntries(BLUEPRINT_ORDER.map((blueprint) => [blueprint, []]))
  const teamTypes = teamSequence(finalCount._team, shape.teams)
  const flavour = {
    _team: (ordinal) => ({ team: 'squad', 'org-unit': 'unit', 'org-division': 'division' }[teamTypes[ordinal]] ?? 'squad'),
    domain: () => 'domain', product: () => 'product', system: () => 'suite', cluster: () => 'cluster', resource: () => 'store',
    dataset: () => 'data', library: () => 'lib', api: () => 'api', service: () => '',
  }
  const identities = {}
  for (const blueprint of BLUEPRINT_ORDER) {
    identities[blueprint] = []
    for (let ordinal = 0; ordinal < finalCount[blueprint]; ordinal += 1) {
      if (blueprint === '_user') identities[blueprint].push(personFor(rngOf(blueprint, ordinal, 'name'), ordinal))
      else if (blueprint === 'environment') {
        const { identifier } = shape.environments[ordinal]
        identities[blueprint].push({ identifier, title: identifier.charAt(0).toUpperCase() + identifier.slice(1).replaceAll('-', ' ') })
      } else if (blueprint === 'cluster') {
        const environment = shape.environments[ordinal % shape.environments.length].identifier
        const identifier = `${environment}-cluster-${Math.floor(ordinal / shape.environments.length) + 1}`
        identities[blueprint].push({ identifier, title: `${environment} cluster ${Math.floor(ordinal / shape.environments.length) + 1}` })
      } else if (flavour[blueprint]) identities[blueprint].push(nameFor(rngOf(blueprint, ordinal, 'name'), ordinal, flavour[blueprint](ordinal)))
    }
  }
  const identifierOf = (blueprint, ordinal) => identities[blueprint][ordinal].identifier

  // ---- structure decided before any document: who a service belongs to, who provides an API or dataset.
  const serviceSystem = []
  for (let ordinal = 0; ordinal < finalCount.service; ordinal += 1) {
    const wave = waveOfOrdinal('service', ordinal)
    serviceSystem.push(zipfSystems(rngOf('service', ordinal, 'system').next(), cutOf('system', wave)))
  }
  const providerOf = (blueprint) => {
    const providers = []
    const provided = new Map()
    for (let ordinal = 0; ordinal < finalCount[blueprint]; ordinal += 1) {
      const wave = waveOfOrdinal(blueprint, ordinal)
      const first = startOf('service', wave)
      const last = cutOf('service', wave)
      const provider = last > first ? first + rngOf(blueprint, ordinal, 'provider').int(last - first) : undefined
      providers.push(provider)
      if (provider !== undefined) provided.set(provider, [...(provided.get(provider) ?? []), ordinal])
    }
    return { providers, provided }
  }
  const apiProviders = providerOf('api')
  const datasetProviders = providerOf('dataset')

  // ---- shared state of the main loop.
  const pools = {
    squad: new Pool(), unit: new Pool(), division: new Pool(), domain: new Pool(), library: new Pool(),
    resourceUses: new Pool(), service: new Pool(), api: new Pool(), dataset: new Pool(),
  }
  const servicePoolByDomain = new Map()
  const apiPoolByDomain = new Map()
  const domainPool = (map, domain) => {
    if (!map.has(domain)) map.set(domain, new Pool())
    return map.get(domain)
  }
  const info = {
    team: [], domain: [], system: [], resource: [], service: [], api: [],
  }
  const resourcesBySystem = new Map()
  const clustersByEnvironment = shape.environments.map(() => [])
  const mutualPending = new Map()
  // a handful of shared brokers and caches that most services use (the platform's own)
  const sharedBudget = shape.edges.sharedResources.base + Math.floor(finalCount.service / shape.edges.sharedResources.servicesPer)
  let sharedResources = 0
  const mutualPairs = []
  const usedIdentifiers = new Set()
  const track = {
    servicesBySystem: new Map(), cifBySystem: new Map(), cashBySystem: new Map(), productServices: new Map(),
    productSystems: new Map(), apiAdoptions: new Map(), consumedBy: new Map(), dependedBy: new Map(), members: new Map(),
    counts: {}, bytes: 0, relationValues: 0, graphEdges: 0, stale: { service: 0, api: 0, dataset: 0, resource: 0 },
    unowned: 0, unresolvedOwnership: 0,
  }
  const bump = (map, key) => map.set(key, (map.get(key) ?? 0) + 1)
  const snapshots = []

  const weights = shape.weights
  const baseContext = {
    weights,
    pickUser: (rng) => identifierOf('_user', rng.int(Math.max(1, currentLimit._user))),
  }
  const currentLimit = {}
  const flagContext = (factor) => ({ ...baseContext, flagRate: (key) => Math.min(0.95, (shape.flags[key] ?? 0.3) * factor) })

  const sourceClassOf = (blueprint) => (sources === 'all' || (sources === 'mixed' && HAND_MAINTAINED.has(blueprint)) ? 'sourced' : 'source-less')

  function finish(blueprint, ordinal, wave, { team, properties, relations }) {
    const identity = identities[blueprint]?.[ordinal] ?? undefined
    const rng = rngOf(blueprint, ordinal, 'icon')
    const document = { blueprint, identifier: identity.identifier, title: identity.title }
    if (definitions[blueprint].icon && rng.chance(profileDefinition.iconChance)) document.icon = definitions[blueprint].icon
    if (team !== undefined) document.team = team
    document.properties = properties
    const compact = {}
    for (const [key, value] of Object.entries(relations)) {
      if (value === undefined || value === null || (Array.isArray(value) && value.length === 0)) continue
      compact[key] = value
      track.relationValues += Array.isArray(value) ? value.length : 1
    }
    document.relations = compact
    const entity = { blueprint, ordinal, wave, identifier: identity.identifier, title: identity.title, document, bytes: bytesOf(document) }
    entities[blueprint][ordinal] = entity
    track.counts[blueprint] = (track.counts[blueprint] ?? 0) + 1
    track.bytes += entity.bytes
    if (team !== undefined) track.graphEdges += Array.isArray(team) ? team.length : 1
    return entity
  }

  const props = (blueprint, ordinal, { forced = {}, always = new Set(), context = baseContext } = {}) => buildProperties({
    blueprint, definition: definitions[blueprint], rng: rngOf(blueprint, ordinal, 'properties'), profile: profileDefinition,
    identifier: identities[blueprint][ordinal].identifier, context, forced, always,
  })
  const samplePool = (pool, rng, limit) => pool.sample(rng, limit)
  const distinct = (rng, count, draw) => {
    const picked = []
    for (let attempt = 0; picked.length < count && attempt < count * 5 + 5; attempt += 1) {
      const value = draw()
      if (value !== undefined && !picked.includes(value)) picked.push(value)
    }
    return picked
  }
  const ownerPick = (rng, pool, wave) => pool.sample(rng, cutOf('_team', wave))

  const generators = {
    _team(ordinal, wave) {
      const rng = rngOf('_team', ordinal, 'rel')
      const type = teamTypes[ordinal]
      const relations = {}
      let kidPool
      if (type === 'org-unit') kidPool = pools.division
      else if (type === 'team') kidPool = pools.unit
      if (kidPool) {
        const parent = kidPool.sample(rng, ordinal)
        relations.parent = identifierOf('_team', parent)
        kidPool.add(parent, -0.5) // spreads the children across parents
      }
      const identifier = identifierOf('_team', ordinal)
      const properties = props('_team', ordinal, { forced: { type, email: `${identifier}@toadie.example` } })
      const pool = { team: pools.squad, 'org-unit': pools.unit, 'org-division': pools.division }[type]
      pool.push(ordinal, type === 'team' ? 2 + rngOf('_team', ordinal, 'size').int(8) : 6)
      info.team[ordinal] = { type }
      return finish('_team', ordinal, wave, { properties, relations })
    },

    _user(ordinal, wave) {
      const rng = rngOf('_user', ordinal, 'rel')
      const limit = cutOf('_team', wave)
      const squads = [pools.squad.sample(rng, limit)]
      if (rng.chance(shape.defects.usersInTwoTeams)) squads.push(pools.squad.sample(rng, limit))
      const teams = [...new Set(squads.filter((value) => value !== undefined))]
      for (const team of teams) bump(track.members, team)
      const identifier = identifierOf('_user', ordinal)
      const properties = props('_user', ordinal, {
        forced: { email: `${identifier}@toadie.example`, employment_type: rng.chance(shape.defects.contractors) ? 'contractor' : 'employee' },
      })
      return finish('_user', ordinal, wave, { properties, relations: { team: teams.map((team) => identifierOf('_team', team)) } })
    },

    domain(ordinal, wave) {
      const rng = rngOf('domain', ordinal, 'rel')
      const top = Math.min(shape.domains.topLevel, finalCount.domain)
      const relations = {}
      if (ordinal >= top) relations.parent_domain = identifierOf('domain', rng.int(top))
      const factor = ordinal === 0 ? 0.3 : rng.weighted([[0.3, 3], [1, 4], [2.5, 3]])
      info.domain[ordinal] = { factor }
      pools.domain.push(ordinal, ordinal === 0 ? 2 : 1)
      const owner = (rng.chance(0.5) ? pools.division : pools.unit).sample(rng, cutOf('_team', wave))
      const forced = ordinal === 0 ? { type: 'tech-foundations' } : {}
      return finish('domain', ordinal, wave, {
        team: owner === undefined ? undefined : identifierOf('_team', owner),
        properties: props('domain', ordinal, { forced }), relations,
      })
    },

    product(ordinal, wave) {
      const rng = rngOf('product', ordinal, 'rel')
      const top = Math.min(shape.products.topLevel, finalCount.product)
      const relations = {}
      if (ordinal >= top) relations.parent_product = identifierOf('product', rng.int(top))
      if (ordinal > 0) {
        const dependencies = distinct(rng, rng.geometric(1, 3), () => rng.int(ordinal))
        relations.depends_on = dependencies.map((target) => identifierOf('product', target))
      }
      const owner = (rng.chance(0.5) ? pools.unit : pools.squad).sample(rng, cutOf('_team', wave))
      return finish('product', ordinal, wave, {
        team: owner === undefined ? undefined : identifierOf('_team', owner),
        properties: props('product', ordinal), relations,
      })
    },

    system(ordinal, wave) {
      const rng = rngOf('system', ordinal, 'rel')
      const domain = pools.domain.sample(rng, cutOf('domain', wave)) ?? 0
      const products = []
      if (!rng.chance(shape.products.noneShare)) {
        if (rng.chance(shape.products.platformShare / (1 - shape.products.noneShare))) products.push(0)
        const extra = rng.int(Math.max(1, cutOf('product', wave)))
        if (!products.includes(extra)) products.push(extra)
        if (rng.chance(0.3)) {
          const another = rng.int(Math.max(1, cutOf('product', wave)))
          if (!products.includes(another)) products.push(another)
        }
      }
      for (const product of products) {
        bump(track.productSystems, product)
      }
      const owner = pools.squad.sample(rng, cutOf('_team', wave))
      info.system[ordinal] = { domain, owner, products }
      const forced = ordinal <= 1 ? { type: 'infrastructure-and-platform' } : {}
      return finish('system', ordinal, wave, {
        team: owner === undefined ? undefined : identifierOf('_team', owner),
        properties: props('system', ordinal, { forced }),
        relations: { domain: identifierOf('domain', domain), products: products.map((product) => identifierOf('product', product)) },
      })
    },

    environment(ordinal, wave) {
      const { type } = shape.environments[ordinal]
      return finish('environment', ordinal, wave, {
        properties: props('environment', ordinal, { forced: { type, is_locked: type === 'production' } }), relations: {},
      })
    },

    cluster(ordinal, wave) {
      const rng = rngOf('cluster', ordinal, 'rel')
      const environment = ordinal % shape.environments.length
      clustersByEnvironment[environment].push(ordinal)
      const owner = pools.squad.sample(rng, cutOf('_team', wave))
      return finish('cluster', ordinal, wave, {
        team: owner === undefined ? undefined : identifierOf('_team', owner),
        properties: props('cluster', ordinal), relations: { environment: identifierOf('environment', environment) },
      })
    },

    resource(ordinal, wave) {
      const rng = rngOf('resource', ordinal, 'rel')
      const type = rng.weighted(weights['resource.type'])
      const shared = ['cache', 'message-broker'].includes(type) && sharedResources < sharedBudget && rng.chance(shape.edges.sharedResourceShare * 4)
      if (shared) sharedResources += 1
      const systemLimit = cutOf('system', wave)
      const system = shared ? Math.min(1, systemLimit - 1) : zipfSystems(rng.next(), systemLimit)
      const domainFactor = info.domain[info.system[system].domain]?.factor ?? 1
      const relations = { system: identifierOf('system', system) }
      if (ordinal > 0 && rng.chance(0.3)) relations.depends_on = [identifierOf('resource', rng.int(ordinal))]
      if (rng.chance(0.6)) relations.hosted_on = identifierOf('cluster', rng.int(cutOf('cluster', wave)))
      const grey = rng.chance(shape.defects.resourceGreyZone)
      if (grey) track.stale.resource += 1
      const status = grey ? 'grey-zone' : rng.weighted([['white-list', 90], ['black-list', 10]])
      const owner = rng.chance(0.8) ? info.system[system].owner : pools.squad.sample(rng, cutOf('_team', wave))
      const engines = { database: ['postgresql'], cache: ['redis'], 'message-broker': ['kafka', 'rabbitmq', 'activemq'], 'analytical-database': ['clickhouse'], 'transaction-log': ['kafka'] }
      const engine = rng.pick(engines[type] ?? ['postgresql'])
      const forced = { type, technology_status: status }
      if (definitions.resource.schema.properties.engine?.enum?.includes(engine)) forced.engine = engine
      info.resource[ordinal] = { system, shared }
      resourcesBySystem.set(system, [...(resourcesBySystem.get(system) ?? []), ordinal])
      pools.resourceUses.push(ordinal, shared ? 4000 : 1)
      return finish('resource', ordinal, wave, {
        team: owner === undefined ? undefined : identifierOf('_team', owner),
        properties: props('resource', ordinal, { forced, always: new Set(Object.keys(shape.flags)), context: flagContext(domainFactor) }),
        relations,
      })
    },

    dataset(ordinal, wave) {
      const rng = rngOf('dataset', ordinal, 'rel')
      const provider = datasetProviders.providers[ordinal]
      const system = provider === undefined ? zipfSystems(rng.next(), cutOf('system', wave)) : serviceSystem[provider]
      const own = (resourcesBySystem.get(system) ?? []).filter((resource) => resource < cutOf('resource', wave))
      const relations = { system: identifierOf('system', system) }
      relations.stored_in = identifierOf('resource', own.length > 0 && rng.chance(0.7) ? rng.pick(own) : rng.int(cutOf('resource', wave)))
      const missing = rng.chance(shape.defects.contractMissing)
      if (missing) track.stale.dataset += 1
      const owner = rng.chance(0.8) ? info.system[system].owner : pools.squad.sample(rng, cutOf('_team', wave))
      const factor = info.domain[info.system[system].domain]?.factor ?? 1
      pools.dataset.push(ordinal, 1)
      return finish('dataset', ordinal, wave, {
        team: owner === undefined ? undefined : identifierOf('_team', owner),
        properties: props('dataset', ordinal, {
          forced: missing ? { contract_url: undefined } : {},
          always: new Set([...Object.keys(shape.flags), ...(missing ? [] : ['contract_url'])]), context: flagContext(factor),
        }),
        relations,
      })
    },

    library(ordinal, wave) {
      const rng = rngOf('library', ordinal, 'rel')
      const relations = {}
      if (rng.chance(0.8)) relations.system = identifierOf('system', zipfSystems(rng.next(), cutOf('system', wave)))
      if (ordinal > 0 && rng.chance(shape.edges.subcomponentShare)) relations.subcomponent_of = identifierOf('library', rng.int(ordinal))
      if (ordinal > 0) {
        relations.depends_on = distinct(rng, rng.geometric(1, 4), () => rng.int(ordinal)).map((target) => identifierOf('library', target))
      }
      const owner = pools.squad.sample(rng, cutOf('_team', wave))
      pools.library.push(ordinal, 100 / (ordinal + 1) ** 1.1)
      return finish('library', ordinal, wave, {
        team: owner === undefined ? undefined : identifierOf('_team', owner),
        properties: props('library', ordinal), relations,
      })
    },

    api(ordinal, wave) {
      const rng = rngOf('api', ordinal, 'rel')
      const provider = apiProviders.providers[ordinal]
      const system = provider === undefined ? zipfSystems(rng.next(), cutOf('system', wave)) : serviceSystem[provider]
      const domain = info.system[system].domain
      const missing = rng.chance(shape.defects.definitionMissing)
      if (missing) track.stale.api += 1
      const owner = rng.chance(0.8) ? info.system[system].owner : pools.squad.sample(rng, cutOf('_team', wave))
      info.api[ordinal] = { system, domain, provider }
      pools.api.push(ordinal, 1)
      domainPool(apiPoolByDomain, domain).push(ordinal, 1)
      return finish('api', ordinal, wave, {
        team: owner === undefined ? undefined : identifierOf('_team', owner),
        properties: props('api', ordinal, {
          forced: missing ? { definition_url: undefined } : {},
          always: new Set([...Object.keys(shape.flags), ...(missing ? [] : ['definition_url'])]), context: flagContext(info.domain[domain]?.factor ?? 1),
        }),
        relations: { system: identifierOf('system', system) },
      })
    },

    service(ordinal, wave) {
      const rng = rngOf('service', ordinal, 'rel')
      const system = serviceSystem[ordinal]
      const domain = info.system[system].domain
      const factor = info.domain[domain]?.factor ?? 1
      const teamLimit = cutOf('_team', wave)
      const plan1 = plan.planAt(ordinal)
      let team
      if (rng.chance(shape.defects.unownedServices)) track.unowned += 1
      else {
        const first = rng.chance(0.7) && info.system[system].owner !== undefined ? info.system[system].owner : pools.squad.sample(rng, teamLimit)
        const owners = first === undefined ? [] : [first]
        if (first !== undefined && rng.chance(shape.defects.twoTeams)) {
          const second = pools.squad.sample(rng, teamLimit)
          if (second !== undefined && second !== first) owners.push(second)
        }
        if (owners.length > 0) team = teamValue(owners.map((owner) => identifierOf('_team', owner)))
      }
      const relations = { system: identifierOf('system', system) }

      // depends_on: preferential attachment with locality, to lower ordinals only; a few mutual pairs.
      const dependencies = distinct(rng, rng.geometric(shape.edges.dependsOn.mean, shape.edges.dependsOn.max), () => {
        const roll = rng.next()
        const local = roll < 0.5 ? servicePoolByDomain.get(domain) : roll < 0.8 ? servicePoolByDomain.get(0) : pools.service
        return (local ?? pools.service).sample(rng, ordinal) ?? pools.service.sample(rng, ordinal)
      })
      for (const target of dependencies) {
        pools.service.add(target, 1)
        const targetPool = servicePoolByDomain.get(info.service[target].domain)
        targetPool?.add(target, 1)
        bump(track.dependedBy, target)
      }
      const dependsOn = dependencies.map((target) => identifierOf('service', target))
      const pending = mutualPending.get(ordinal)
      if (pending !== undefined && !dependencies.includes(pending)) {
        dependsOn.push(identifierOf('service', pending))
        bump(track.dependedBy, pending)
      }
      const partner = ordinal + 1 + rng.int(MUTUAL_REACH)
      if (rng.chance(shape.edges.mutualDependsOnShare * shape.edges.dependsOn.mean)
        && partner < cutOf('service', wave) && !mutualPending.has(partner)) {
        mutualPending.set(partner, ordinal)
        dependsOn.push(identifierOf('service', partner))
        mutualPairs.push({ wave, blueprint: 'service', low: ordinal, high: partner })
      }
      relations.depends_on = dependsOn
      if (ordinal > 0 && rng.chance(shape.edges.subcomponentShare)) relations.subcomponent_of = identifierOf('service', rng.int(ordinal))

      // consumes_apis: the count is the planned one (adoptions are derived from it); targets by popularity and locality.
      const apiLimit = cutOf('api', wave)
      const apis = distinct(rng, plan1.apiEdges.length, () => {
        const roll = rng.next()
        const local = roll < 0.5 ? apiPoolByDomain.get(domain) : roll < 0.8 ? apiPoolByDomain.get(0) : pools.api
        const picked = (local ?? pools.api).sample(rng, apiLimit) ?? pools.api.sample(rng, apiLimit)
        return picked !== undefined && info.api[picked].provider === ordinal ? undefined : picked
      })
      for (const api of apis) {
        pools.api.add(api, 1)
        apiPoolByDomain.get(info.api[api].domain)?.add(api, 1)
        bump(track.consumedBy, api)
      }
      relations.consumes_apis = apis.map((api) => identifierOf('api', api))
      relations.provides_apis = (apiProviders.provided.get(ordinal) ?? []).map((api) => identifierOf('api', api))
      relations.produces_datasets = (datasetProviders.provided.get(ordinal) ?? []).map((dataset) => identifierOf('dataset', dataset))
      const datasets = distinct(rng, plan1.datasetEdges.length, () => pools.dataset.sample(rng, cutOf('dataset', wave)))
      relations.consumes_datasets = datasets.map((dataset) => identifierOf('dataset', dataset))

      const own = (resourcesBySystem.get(system) ?? []).filter((resource) => resource < cutOf('resource', wave))
      relations.uses = distinct(rng, rng.geometric(shape.edges.uses.mean, shape.edges.uses.max), () => (
        own.length > 0 && rng.chance(shape.edges.uses.ownSystemShare) ? rng.pick(own) : pools.resourceUses.sample(rng, cutOf('resource', wave))
      )).map((resource) => identifierOf('resource', resource))
      relations.uses_libraries = distinct(rng, rng.geometric(shape.edges.usesLibraries.mean, shape.edges.usesLibraries.max),
        () => pools.library.sample(rng, cutOf('library', wave))).map((library) => identifierOf('library', library))

      const missing = rng.chance(shape.defects.oncallMissing)
      if (missing) track.stale.service += 1
      const flagged = flagContext(factor)
      const forced = missing ? { oncall_schedule: undefined } : {}
      const document = finish('service', ordinal, wave, {
        team,
        properties: props('service', ordinal, {
          forced, always: new Set([...Object.keys(shape.flags), ...(missing ? [] : ['oncall_schedule'])]), context: flagged,
        }),
        relations,
      })
      const written = document.document.properties
      bump(track.servicesBySystem, system)
      if (written.dora_cif) bump(track.cifBySystem, system)
      if (written.cash_flow_impact) bump(track.cashBySystem, system)
      for (const product of info.system[system].products) bump(track.productServices, product)
      info.service[ordinal] = { domain, system, owned: team !== undefined, apis, datasets, identifier: document.identifier }
      pools.service.push(ordinal, 1)
      domainPool(servicePoolByDomain, domain).push(ordinal, 1)
      return document
    },

    workload(ordinal, wave) {
      const entry = plan.derived.workloads[ordinal]
      const rng = rngOf('workload', ordinal, 'rel')
      const service = entities.service[entry.service]
      const environment = entry.environment
      const clusters = clustersByEnvironment[environment].filter((cluster) => cluster < cutOf('cluster', wave))
      const relations = { service: service.identifier, environment: identifierOf('environment', environment) }
      if (clusters.length > 0 && rng.chance(0.9)) relations.cluster = identifierOf('cluster', rng.pick(clusters))
      if (!info.service[entry.service].owned) track.unresolvedOwnership += 1
      const environmentId = shape.environments[environment].identifier
      identities.workload[ordinal] = { identifier: `${service.identifier}-${environmentId}`, title: `${service.title} · ${environmentId}` }
      return finish('workload', ordinal, wave, { properties: props('workload', ordinal), relations })
    },

    api_adoption: (ordinal, wave) => generators.adoption('api_adoption', 'api', ordinal, wave),
    dataset_adoption: (ordinal, wave) => generators.adoption('dataset_adoption', 'dataset', ordinal, wave),

    adoption(blueprint, targetBlueprint, ordinal, wave) {
      const entry = plan.derived[blueprint === 'api_adoption' ? 'apiAdoptions' : 'datasetAdoptions'][ordinal]
      const rng = rngOf(blueprint, ordinal, 'rel')
      const service = entities.service[entry.service]
      const own = info.service[entry.service][targetBlueprint === 'api' ? 'apis' : 'datasets']
      let target = !entry.orphan ? own[entry.edge] : undefined
      for (let attempt = 0; target === undefined || (entry.orphan && own.includes(target)); attempt += 1) {
        target = rng.int(cutOf(targetBlueprint, wave))
        if (attempt > 8) break
      }
      if (target === undefined) target = 0
      const relations = { consumer: service.identifier, [targetBlueprint]: identifierOf(targetBlueprint, target) }
      if (rng.chance(shape.adoption.environmentShare)) relations.environment = identifierOf('environment', rng.int(cutOf('environment', wave)))
      if (!info.service[entry.service].owned) track.unresolvedOwnership += 1
      if (blueprint === 'api_adoption') bump(track.apiAdoptions, target)
      let identifier = `${service.identifier}-${identifierOf(targetBlueprint, target)}`.slice(0, 190)
      if (usedIdentifiers.has(`${blueprint}/${identifier}`)) identifier = `${identifier}-${ordinal + 1}`
      usedIdentifiers.add(`${blueprint}/${identifier}`)
      identities[blueprint][ordinal] = {
        identifier,
        title: `${service.identifier} → ${identifierOf(targetBlueprint, target)}`,
      }
      return finish(blueprint, ordinal, wave, { properties: props(blueprint, ordinal), relations })
    },
  }
  for (const blueprint of ['workload', 'api_adoption', 'dataset_adoption']) identities[blueprint] = []

  // ---- the main loop: wave-major, blueprints in import order, ordinals ascending.
  const waveEntities = []
  for (let wave = 0; wave < waveCount; wave += 1) {
    for (const blueprint of BLUEPRINT_ORDER) currentLimit[blueprint] = cutOf(blueprint, wave)
    const created = []
    for (const blueprint of BLUEPRINT_ORDER) {
      for (let ordinal = startOf(blueprint, wave); ordinal < cutOf(blueprint, wave); ordinal += 1) {
        const entity = generators[blueprint](ordinal, wave)
        created.push(entity)
      }
    }
    waveEntities.push(created)
    snapshots.push(snapshot(wave))
  }

  function snapshot(wave) {
    const top = (map, within) => {
      let best
      let bestCount = -1
      for (const [key, value] of map) if ((!within || within(key)) && value > bestCount) { best = key; bestCount = value }
      return best
    }
    const present = (blueprint) => cutOf(blueprint, wave)
    const squadWithMembers = top(track.members, (team) => info.team[team]?.type === 'team')
    const unitOrdinal = teamTypes.findIndex((type, ordinal) => type === 'org-unit' && ordinal < present('_team'))
    const divisionOrdinal = teamTypes.findIndex((type, ordinal) => type === 'org-division' && ordinal < present('_team'))
    const largestSystem = top(track.servicesBySystem, (system) => system < present('system')) ?? 0
    const mostConsumed = top(track.consumedBy, (api) => api < present('api')) ?? 0
    const mostDepended = top(track.dependedBy, (service) => service < present('service')) ?? 0
    const anchor = (blueprint, ordinal) => (ordinal === undefined || ordinal < 0 ? undefined : { blueprint, identifier: identifierOf(blueprint, ordinal) })
    const count = (map, key) => map.get(key) ?? 0
    const aggregations = [
      ...['service_count', 'cif_services', 'cash_flow_services'].map((property) => ({
        blueprint: 'system', identifier: identifierOf('system', largestSystem), property,
        expected: count({ service_count: track.servicesBySystem, cif_services: track.cifBySystem, cash_flow_services: track.cashBySystem }[property], largestSystem),
      })),
      { blueprint: 'product', identifier: identifierOf('product', 0), property: 'service_count', expected: count(track.productServices, 0) },
      { blueprint: 'product', identifier: identifierOf('product', 0), property: 'system_count', expected: count(track.productSystems, 0) },
      { blueprint: 'api', identifier: identifierOf('api', mostConsumed), property: 'adoption_count', expected: count(track.apiAdoptions, mostConsumed) },
    ]
    if (squadWithMembers !== undefined) {
      aggregations.push({ blueprint: '_team', identifier: identifierOf('_team', squadWithMembers), property: 'member_count', expected: count(track.members, squadWithMembers) })
    }
    if (divisionOrdinal >= 0) {
      aggregations.push({ blueprint: '_team', identifier: identifierOf('_team', divisionOrdinal), property: 'member_count', expected: count(track.members, divisionOrdinal) })
    }
    const services = present('service')
    return {
      rung: plan.rungs[wave].requested,
      total: Object.values(track.counts).reduce((sum, value) => sum + value, 0),
      counts: { ...track.counts },
      bytes: track.bytes,
      relationValues: track.relationValues,
      graphEdges: track.graphEdges + track.relationValues,
      stale: { ...track.stale, total: Object.values(track.stale).reduce((sum, value) => sum + value, 0) },
      unownedServices: track.unowned,
      unresolvedOwnership: track.unresolvedOwnership,
      anchors: {
        largestSystem: anchor('system', largestSystem),
        topProduct: anchor('product', 0),
        mostConsumedApi: anchor('api', mostConsumed),
        medianService: anchor('service', Math.floor((services - 1) / 2)),
        mostDependedOnService: anchor('service', mostDepended),
        squad: anchor('_team', squadWithMembers),
        orgUnit: anchor('_team', unitOrdinal),
        orgDivision: anchor('_team', divisionOrdinal),
        topDomain: anchor('domain', 0),
        productionEnvironment: anchor('environment', 0),
      },
      aggregations,
    }
  }

  // ---- batches: cut each wave into import batches (class-homogeneous, mutual pairs kept whole), shuffle inside.
  const invalid = []
  const waves = []
  let invalidCounter = 0
  let batchNumber = 0
  let invalidCarry = 0
  for (let wave = 0; wave < waveCount; wave += 1) {
    const docs = waveEntities[wave]
    const position = new Map(docs.map((entity, index) => [`${entity.blueprint}/${entity.ordinal}`, index]))
    const pairs = mutualPairs.filter((pair) => pair.wave === wave)
      .map((pair) => [position.get(`service/${pair.low}`), position.get(`service/${pair.high}`)])
    const cutsAt = []
    let start = 0
    while (start < docs.length) {
      let end = Math.min(start + BATCH_LIMIT - 1, docs.length)
      const cls = sourceClassOf(docs[start].blueprint)
      for (let index = start + 1; index < end; index += 1) {
        if (sourceClassOf(docs[index].blueprint) !== cls) { end = index; break }
      }
      for (let changed = true; changed;) {
        changed = false
        for (const [low, high] of pairs) {
          if (low >= start && low < end && high >= end) {
            end = low
            changed = true
          }
        }
      }
      if (end <= start) end = Math.max(...pairs.filter(([low]) => low === start).map(([, high]) => high + 1), start + 1)
      cutsAt.push([start, end])
      start = end
    }
    const batches = cutsAt.map(([from, to]) => {
      const batchRng = root.fork(`batch/${batchNumber}`)
      const slice = docs.slice(from, to)
      const cls = sourceClassOf(slice[0].blueprint)
      const entries = batchRng.shuffle(slice.map((entity) => ({ document: entity.document, expect: 'CREATED' })))
      invalidCarry += slice.length * shape.defects.invalidRate
      while (invalidCarry >= 1) {
        invalidCarry -= 1
        const kind = INVALID_KINDS[invalidCounter % INVALID_KINDS.length]
        insertInvalid({ entries, slice, kind, wave, rng: batchRng, number: invalidCounter })
        invalidCounter += 1
      }
      const batch = { index: batchNumber, wave, cls, documents: entries.map((entry) => entry.document), expect: entries.map((entry) => entry.expect) }
      if (cls === 'sourced') {
        batch.sourceUrl = `https://git.example.com/acme/catalog/blob/main/ontology/${slice[0].blueprint.replace(/^_/, '')}/w${wave + 1}-b${batchNumber + 1}.json`
      }
      batchNumber += 1
      return batch
    })
    waves.push({ index: wave, rung: plan.rungs[wave].requested, entities: docs.length, batches })
  }

  function insertInvalid({ entries, slice, kind, wave, rng, number }) {
    const template = rng.pick(slice)
    const definition = definitions[template.blueprint]
    const make = (change) => {
      const document = structuredClone(template.document)
      document.identifier = `invalid-${wave + 1}-${number + 1}`
      return change(document) ? document : undefined
    }
    const attempts = {
      'unknown-enum': () => make((document) => {
        const key = Object.keys(document.properties).find((candidate) => typeof document.properties[candidate] === 'string' && definition.schema.properties[candidate]?.enum)
        if (key === undefined) return false
        document.properties[key] = 'not-a-real-value'
        return true
      }),
      'missing-required': () => make((document) => {
        const key = (definition.schema.required ?? []).find((candidate) => candidate in document.properties)
        if (key === undefined) return false
        delete document.properties[key]
        return true
      }),
      'unknown-target': () => make((document) => {
        const key = Object.keys(definition.relations ?? {})[0]
        if (key === undefined) return false
        document.relations[key] = definition.relations[key].many ? ['no-such-entity'] : 'no-such-entity'
        return true
      }),
      duplicate: () => structuredClone(template.document),
      'unknown-blueprint': () => make((document) => { document.blueprint = 'no_such_blueprint'; return true }),
    }
    let used = kind
    let document = attempts[kind]()
    if (document === undefined) {
      used = 'unknown-blueprint'
      document = attempts[used]()
    }
    const expect = used === 'duplicate' ? 'CONFLICT' : 'INVALID'
    if (used === 'duplicate') {
      const original = entries.findIndex((entry) => entry.document === template.document)
      entries.splice(original + 1 + rng.int(entries.length - original), 0, { document, expect })
    } else entries.splice(rng.int(entries.length + 1), 0, { document, expect })
    invalid.push({ wave, kind: used, expect, identifier: document.identifier, blueprint: document.blueprint })
  }

  // ---- drift, truth and the digest.
  const stream = waves.map((wave) => wave.batches.map((batch) => ({ sourceUrl: batch.sourceUrl, documents: batch.documents, expect: batch.expect })))
  const digest = sha256(canonicalJson(stream))
  const allEntities = BLUEPRINT_ORDER.flatMap((blueprint) => entities[blueprint])
  const invalidByKind = {}
  for (const row of invalid) invalidByKind[row.kind] = (invalidByKind[row.kind] ?? 0) + 1
  const bytesByBlueprint = {}
  for (const entity of allEntities) bytesByBlueprint[entity.blueprint] = (bytesByBlueprint[entity.blueprint] ?? 0) + entity.bytes

  return {
    seed: String(seed), profile, sources, plan, digest, waves, invalid, entities, allEntities,
    drift: driftEdits(blueprints),
    mutualPairs,
    truth: {
      rungs: snapshots,
      invalid: { total: invalid.length, byKind: invalidByKind },
    },
    stats: {
      entities: allEntities.length,
      averageBytes: allEntities.length ? track.bytes / allEntities.length : 0,
      workspaceBytes: track.bytes,
      bytesByBlueprint,
      relationValues: track.relationValues,
      graphEdges: track.graphEdges + track.relationValues,
      batches: batchNumber,
      mutualPairs: mutualPairs.length,
      caps: { perBlueprint: MAX_ENTITIES_PER_BLUEPRINT, total: MAX_ENTITIES_TOTAL },
    },
  }
}

/**
 * `count` synthetic blueprints cloned from rotating sample shapes (plan 3.2 "The blueprint axis"):
 * 12-30 properties, 2-4 relations to core blueprints, a mirror on 30%, a jq calculation on 10%, an
 * aggregation on 10%, and 0-10 entities each. Returns `{ blueprints, entities }` as import documents.
 */
export function fillerBlueprints(count, blueprints, seed = 'toadie-capacity') {
  const root = createRandom(`${seed}/filler`)
  const base = blueprints.filter((blueprint) => !blueprint.identifier.startsWith('_'))
  const core = ['service', 'system', 'domain', 'api', 'resource'].filter((identifier) => blueprints.some((blueprint) => blueprint.identifier === identifier))
  const documents = []
  const entities = []
  for (let index = 0; index < count; index += 1) {
    const rng = root.fork(String(index))
    const source = base[index % base.length]
    const identifier = `filler_${String(index + 1).padStart(3, '0')}_${source.identifier}`
    const properties = structuredClone(source.schema.properties ?? {})
    const wanted = rng.range(12, 30)
    for (let extra = Object.keys(properties).length; extra < wanted; extra += 1) {
      const kind = ['string', 'number', 'boolean'][extra % 3]
      properties[`extra_${extra}`] = { type: kind, title: `Extra ${extra}`, ...(kind === 'number' ? { minimum: 0 } : {}) }
    }
    for (const key of Object.keys(properties).slice(wanted)) delete properties[key]
    const required = (source.schema.required ?? []).filter((key) => key in properties)
    const relations = {}
    const relationCount = rng.range(2, 4)
    for (let position = 0; position < relationCount; position += 1) {
      relations[`rel_${position + 1}`] = {
        title: `Related ${position + 1}`, target: core[(index + position) % core.length], required: false, many: position % 2 === 1,
      }
    }
    const document = {
      identifier, title: `Filler ${index + 1} (${source.identifier})`, description: `Synthetic blueprint cloned from ${source.identifier}.`,
      icon: source.icon, schema: { properties, required }, relations,
    }
    if (rng.chance(0.3)) document.mirrorProperties = { related_title: { title: 'Related title', path: 'rel_1.$title' } }
    const stringKey = Object.keys(properties).find((key) => properties[key].type === 'string' && !properties[key].enum && !properties[key].format)
    if (rng.chance(0.1) && stringKey) {
      document.calculationProperties = {
        shout: { title: 'Shout', type: 'string', calculation: `(.properties.${stringKey} // "n/a") | ascii_upcase` },
      }
    }
    if (rng.chance(0.1)) {
      document.aggregationProperties = {
        related_count: { title: 'Related count', target: core[index % core.length], calculationSpec: { calculationBy: 'entities', func: 'count' } },
      }
    }
    documents.push(document)
    const entityCount = rng.range(0, 10)
    for (let position = 0; position < entityCount; position += 1) {
      const entityRng = rng.fork(`entity/${position}`)
      const written = {}
      for (const [key, definition] of Object.entries(properties)) {
        if (!required.includes(key) && !entityRng.chance(0.5)) continue
        if (definition.enum) written[key] = entityRng.pick(definition.enum)
        else if (definition.type === 'boolean') written[key] = entityRng.chance(0.5)
        else if (definition.type === 'number') written[key] = entityRng.range(0, 99)
        else if (definition.type === 'array') continue
        else if (definition.type === 'object') continue
        else if (definition.format === 'url') written[key] = `https://filler.example.com/${identifier}/${position}/${key}`
        else if (definition.format === 'email') written[key] = `filler-${position}@toadie.example`
        else if (definition.format === 'date-time') written[key] = isoAfter(entityRng.range(0, 100_000))
        else if (definition.format === 'user') continue
        else written[key] = prose(entityRng, 30)
      }
      entities.push({ blueprint: identifier, identifier: `${identifier}-${position + 1}`, title: `Filler entity ${position + 1}`, properties: written, relations: {} })
    }
  }
  return { blueprints: documents, entities }
}

export { generateLinks, hash01 }
