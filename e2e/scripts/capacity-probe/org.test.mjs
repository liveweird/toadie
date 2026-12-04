import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import test from 'node:test'
import { repositoryRoot } from '../graphql-smoke/support.mjs'
import {
  BATCH_LIMIT, BLUEPRINT_ORDER, DEFAULT_SHAPE, driftEdits, fillerBlueprints, generateOrg, HAND_MAINTAINED, mergeShape,
  planOrg, PROFILES, readSampleBlueprints, renderPlan,
} from './org.mjs'
import { entityProblems, orgProblems } from './org-validate.mjs'
import { Pool } from './org-support.mjs'
import { createRandom } from './random.mjs'
import { MAX_ENTITIES_PER_BLUEPRINT, MAX_ENTITIES_TOTAL } from './replicate.mjs'

const root = repositoryRoot(new URL('./run.mjs', import.meta.url))
const blueprints = readSampleBlueprints(root)
const LADDER = [1000, 2500, 5000, 7500, 10000]
const ladderPlan = planOrg({ rungs: LADDER })
const orgs = new Map()
const orgFor = (profile = 'typical', sources = 'mixed', seed = 'unit') => {
  const key = `${profile}/${sources}/${seed}`
  if (!orgs.has(key)) orgs.set(key, generateOrg({ blueprints, plan: ladderPlan, seed, profile, sources }))
  return orgs.get(key)
}

// Pinned: the digest of a 300-entity typical org from seed 'toadie-pin'. It moves when the sample
// blueprints or the generator change: re-pin it deliberately (print it with `npm run probe:ontology --
// --print-plan --rungs 300 --seed toadie-pin`) after checking the diff is intended.
const PINNED_DIGEST = '60da2fdc24fcb10bf83172fa26d11985b8a6b3c4ee6e9a5943c7ce74473afb01'

test('the plan stays under every cap on every rung and prints the same table twice', () => {
  assert.equal(ladderPlan.rungs.length, 5)
  for (const rung of ladderPlan.rungs) {
    assert.ok(rung.total <= rung.target, `${rung.requested}: ${rung.total} > ${rung.target}`)
    assert.ok(rung.total > rung.target * 0.97, `${rung.requested}: ${rung.total} leaves too much room`)
    for (const [blueprint, count] of Object.entries(rung.counts)) assert.ok(count <= MAX_ENTITIES_PER_BLUEPRINT, `${blueprint} ${count}`)
  }
  assert.ok(ladderPlan.rungs.at(-1).total <= MAX_ENTITIES_TOTAL - 50)
  assert.equal(ladderPlan.rungs.at(-1).counts.workload > 1900, true, 'workloads reach their cap')
  assert.equal(renderPlan(planOrg({ rungs: LADDER })), renderPlan(ladderPlan))
  for (const blueprint of BLUEPRINT_ORDER) {
    const cuts = ladderPlan.cuts[blueprint]
    for (let index = 1; index < cuts.length; index += 1) assert.ok(cuts[index] >= cuts[index - 1], `${blueprint} shrinks`)
  }
})

test('the plan rejects rungs that are not a ladder', () => {
  assert.throws(() => planOrg({ rungs: [] }), /at least one rung/)
  assert.throws(() => planOrg({ rungs: [500, 400] }), /ascending/)
  assert.throws(() => planOrg({ rungs: [50] }), />= 100/)
  assert.ok(planOrg({ rungs: [300, 20000] }).notes.some((note) => /exceeds the 10000-entity cap/.test(note)))
})

test('a shape file overrides ratios and refuses unknown or mistyped settings', () => {
  assert.equal(mergeShape({ ratios: { api: 1.5 } }).ratios.api, 1.5)
  assert.equal(mergeShape({ ratios: { api: 1.5 } }).ratios.resource, DEFAULT_SHAPE.ratios.resource)
  assert.equal(mergeShape({ weights: { 'service.type': { service: 1, job: 1 } } }).weights['service.type'].job, 1)
  assert.throws(() => mergeShape({ ratio: {} }), /not a shape setting/)
  assert.throws(() => mergeShape({ ratios: { api: 'many' } }), /must be a number/)
  assert.throws(() => mergeShape({ domains: 3 }), /must be an object/)
  const heavier = planOrg({ rungs: [1000], shape: mergeShape({ servicesPerSystem: 3 }) })
  assert.ok(heavier.rungs[0].counts.system > planOrg({ rungs: [1000] }).rungs[0].counts.system)
})

test('the same seed gives the same digest, another seed another, and a small org is pinned', () => {
  const small = (seed) => generateOrg({ blueprints, plan: planOrg({ rungs: [300] }), seed })
  assert.equal(small('toadie-pin').digest, small('toadie-pin').digest)
  assert.notEqual(small('toadie-pin').digest, small('another').digest)
  assert.equal(small('toadie-pin').stats.entities > 250, true)
  assert.equal(small('toadie-pin').digest, PINNED_DIGEST)
  assert.equal(orgFor().digest, generateOrg({ blueprints, plan: ladderPlan, seed: 'unit' }).digest)
})

test('every document is valid against the sample blueprints and every reference resolves earlier or in its batch', () => {
  for (const profile of Object.keys(PROFILES)) {
    const org = orgFor(profile)
    const { problems, unexpectedValid } = orgProblems(org, blueprints)
    assert.deepEqual(problems.slice(0, 5), [], `${profile}: ${problems.length} problems`)
    assert.deepEqual(unexpectedValid, [], 'a deliberately invalid row would pass validation')
  }
})

test('batches hold at most 200 documents, one source class each, and mutual pairs stay together', () => {
  for (const sources of ['none', 'mixed', 'all']) {
    const org = orgFor('typical', sources)
    for (const wave of org.waves) {
      for (const batch of wave.batches) {
        assert.ok(batch.documents.length <= BATCH_LIMIT, `batch ${batch.index} has ${batch.documents.length}`)
        assert.equal(batch.documents.length, batch.expect.length)
        const sourced = batch.documents.filter((_, index) => batch.expect[index] === 'CREATED')
          .map((document) => sources === 'all' || (sources === 'mixed' && HAND_MAINTAINED.has(document.blueprint)))
        assert.equal(new Set(sourced).size, 1, `batch ${batch.index} mixes source classes`)
        assert.equal(batch.sourceUrl !== undefined, sourced[0] && sources !== 'none')
        if (batch.sourceUrl) assert.match(batch.sourceUrl, /^https:\/\/git\.example\.com\//)
      }
    }
  }
  const org = orgFor()
  assert.ok(org.mutualPairs.length > 10)
  const batchOf = new Map()
  for (const wave of org.waves) for (const batch of wave.batches) for (const document of batch.documents) batchOf.set(`${document.blueprint}/${document.identifier}`, batch.index)
  for (const pair of org.mutualPairs) {
    const low = org.entities.service[pair.low].identifier
    const high = org.entities.service[pair.high].identifier
    assert.equal(batchOf.get(`service/${low}`), batchOf.get(`service/${high}`), `${low} and ${high} are split`)
  }
})

test('the caps hold at every rung, per blueprint and in total, and counts match the plan', () => {
  const org = orgFor()
  const created = {}
  org.waves.forEach((wave, index) => {
    for (const batch of wave.batches) {
      batch.documents.forEach((document, position) => {
        if (batch.expect[position] === 'CREATED') created[document.blueprint] = (created[document.blueprint] ?? 0) + 1
      })
    }
    const total = Object.values(created).reduce((sum, value) => sum + value, 0)
    assert.ok(total <= MAX_ENTITIES_TOTAL - 50, `rung ${index}: ${total}`)
    for (const [blueprint, count] of Object.entries(created)) {
      assert.ok(count <= MAX_ENTITIES_PER_BLUEPRINT, `${blueprint} ${count}`)
      assert.equal(count, ladderPlan.rungs[index].counts[blueprint], `${blueprint} at rung ${index}`)
    }
    assert.equal(org.truth.rungs[index].total, total)
  })
})

test('the org is heavy-tailed where reality is', () => {
  const org = orgFor()
  const consumers = new Map()
  const dependents = new Map()
  for (const service of org.entities.service) {
    for (const api of service.document.relations.consumes_apis ?? []) consumers.set(api, (consumers.get(api) ?? 0) + 1)
    for (const target of service.document.relations.depends_on ?? []) dependents.set(target, (dependents.get(target) ?? 0) + 1)
  }
  const counts = [...consumers.values()].sort((a, b) => a - b)
  const median = counts[Math.floor(counts.length / 2)]
  assert.ok(counts.at(-1) >= 10 * Math.max(1, median), `top ${counts.at(-1)} against median ${median}`)
  assert.ok(Math.max(...dependents.values()) >= 20)
  const perSystem = new Map()
  for (const service of org.entities.service) perSystem.set(service.document.relations.system, (perSystem.get(service.document.relations.system) ?? 0) + 1)
  const share = Math.max(...perSystem.values()) / org.entities.service.length
  assert.ok(share > 0.07 && share < 0.12, `largest system holds ${share}`)
  const shared = org.entities.resource.map((resource) => org.entities.service.filter((service) => service.document.relations.uses?.includes(resource.identifier)).length)
  assert.ok(Math.max(...shared) >= 100, 'some resource is shared by 100+ services')
})

test('payload profiles land in their byte bands and are ordered', () => {
  const average = Object.fromEntries(Object.keys(PROFILES).map((profile) => [profile, orgFor(profile).stats.averageBytes]))
  assert.ok(average.lean > 280 && average.lean < 420, JSON.stringify(average))
  assert.ok(average.typical > 440 && average.typical < 600, JSON.stringify(average))
  assert.ok(average.rich > 950 && average.rich < 1300, JSON.stringify(average))
  const typical = orgFor('typical').truth.rungs
  assert.ok(typical.at(-1).bytes / 1048576 < 6 && typical.at(-1).bytes / 1048576 > 3.5)
  assert.ok(orgFor('rich').truth.rungs.at(-1).bytes / 1048576 > 8)
})

test('the drift edits tighten four blueprints, reverse exactly, and the stale entities match the truth table', () => {
  const org = orgFor()
  const drift = org.drift
  assert.deepEqual(drift.on.map((edit) => edit.identifier), ['service', 'api', 'dataset', 'resource'])
  assert.deepEqual(drift.off.map((edit) => edit.document), drift.on.map((edit) => blueprints.find((blueprint) => blueprint.identifier === edit.identifier)))
  const tightened = Object.fromEntries(blueprints.map((blueprint) => [blueprint.identifier, blueprint]))
  for (const edit of drift.on) tightened[edit.identifier] = edit.document
  assert.ok(tightened.service.schema.required.includes('oncall_schedule'))
  assert.ok(!tightened.resource.schema.properties.technology_status.enum.includes('grey-zone'))
  const known = () => true
  org.truth.rungs.forEach((rung, index) => {
    let stale = 0
    for (const entity of org.allEntities) {
      if (entity.wave <= index && entityProblems(entity.document, tightened, known).length > 0) stale += 1
    }
    assert.equal(stale, rung.stale.total, `rung ${index}`)
  })
  const final = org.truth.rungs.at(-1).stale
  assert.ok(final.service / org.entities.service.length > 0.03 && final.service / org.entities.service.length < 0.07)
  assert.ok(final.resource > 0 && final.api > 0 && final.dataset > 0)
  // the originals accept every entity
  for (const entity of org.allEntities) assert.deepEqual(entityProblems(entity.document, Object.fromEntries(blueprints.map((blueprint) => [blueprint.identifier, blueprint])), known), [])
  assert.deepEqual(driftEdits(blueprints).on, drift.on)
})

test('the deliberately invalid rows are counted, expected to fail, and spread over every kind', () => {
  const org = orgFor()
  const flagged = org.waves.flatMap((wave) => wave.batches.flatMap((batch) => batch.expect.filter((expect) => expect !== 'CREATED')))
  assert.equal(flagged.length, org.invalid.length)
  assert.equal(org.truth.invalid.total, org.invalid.length)
  const rate = org.invalid.length / org.allEntities.length
  assert.ok(rate > 0.003 && rate < 0.007, String(rate))
  for (const kind of ['unknown-enum', 'missing-required', 'unknown-target', 'duplicate', 'unknown-blueprint']) {
    assert.ok((org.truth.invalid.byKind[kind] ?? 0) > 0, `no ${kind} row`)
  }
  for (const wave of org.waves) {
    for (const batch of wave.batches) {
      batch.documents.forEach((document, index) => {
        if (batch.expect[index] !== 'CONFLICT') return
        const first = batch.documents.findIndex((candidate) => candidate.blueprint === document.blueprint && candidate.identifier === document.identifier)
        assert.ok(first < index, 'a duplicate comes after its original')
      })
    }
  }
})

test('anchors exist and the aggregation truth equals a recount from the documents', () => {
  const org = orgFor()
  org.truth.rungs.forEach((rung, index) => {
    for (const [name, anchor] of Object.entries(rung.anchors)) {
      assert.ok(anchor, `${name} missing at rung ${index}`)
      const entity = org.entities[anchor.blueprint].find((candidate) => candidate.identifier === anchor.identifier)
      assert.ok(entity && entity.wave <= index, `${name} ${anchor.identifier} is not present at rung ${index}`)
    }
    const services = org.entities.service.filter((service) => service.wave <= index)
    const adoptions = org.entities.api_adoption.filter((adoption) => adoption.wave <= index)
    const users = org.entities._user.filter((user) => user.wave <= index)
    for (const aggregation of rung.aggregations) {
      let counted
      if (aggregation.blueprint === 'system') {
        const mine = services.filter((service) => service.document.relations.system === aggregation.identifier)
        counted = { service_count: mine.length, cif_services: mine.filter((service) => service.document.properties.dora_cif === true).length,
          cash_flow_services: mine.filter((service) => service.document.properties.cash_flow_impact === true).length }[aggregation.property]
      } else if (aggregation.blueprint === 'api') {
        counted = adoptions.filter((adoption) => adoption.document.relations.api === aggregation.identifier).length
      } else if (aggregation.blueprint === '_team') {
        counted = users.filter((user) => user.document.relations.team.includes(aggregation.identifier)).length
      } else if (aggregation.property === 'service_count') {
        const systems = new Set(org.entities.system.filter((system) => system.wave <= index && (system.document.relations.products ?? []).includes(aggregation.identifier)).map((system) => system.identifier))
        counted = services.filter((service) => systems.has(service.document.relations.system)).length
      } else {
        counted = org.entities.system.filter((system) => system.wave <= index && (system.document.relations.products ?? []).includes(aggregation.identifier)).length
      }
      assert.equal(counted, aggregation.expected, `${aggregation.blueprint}/${aggregation.identifier}.${aggregation.property} at rung ${index}`)
    }
  })
})

test('ownership, regulatory flags and source modes follow the shape', () => {
  const org = orgFor()
  const services = org.entities.service
  const unowned = services.filter((service) => service.document.team === undefined).length / services.length
  assert.ok(unowned > 0.02 && unowned < 0.06, String(unowned))
  const two = services.filter((service) => Array.isArray(service.document.team)).length / services.length
  assert.ok(two > 0.05 && two < 0.15, String(two))
  const rate = (key) => services.filter((service) => service.document.properties[key] === true).length / services.length
  assert.ok(rate('gdpr') > 0.15 && rate('gdpr') < 0.55)
  assert.ok(rate('pci_dss') > 0.03 && rate('pci_dss') < 0.25)
  for (const workload of org.entities.workload) assert.equal(workload.document.team, undefined)
  const unresolved = org.truth.rungs.at(-1).unresolvedOwnership
  assert.ok(unresolved > 0)
  for (const mode of ['none', 'mixed', 'all']) assert.equal(orgFor('typical', mode).digest === orgFor('typical', 'mixed').digest, mode === 'mixed')
})

test('no clock and no Math.random anywhere in a generated document', () => {
  const text = JSON.stringify(orgFor().waves)
  assert.doesNotMatch(text, new RegExp(String(new Date().getUTCFullYear() + 1)))
  const source = ['org.mjs', 'org-plan.mjs', 'org-support.mjs', 'random.mjs'].map((file) => readFileSync(join(root, 'e2e/scripts/capacity-probe', file), 'utf8')).join('\n')
  assert.doesNotMatch(source.replace(/\/\/.*$/gm, ''), /Math\.random|Date\.now|new Date\(\)/)
})

test('filler blueprints are deterministic, in range and aimed at core blueprints', () => {
  const first = fillerBlueprints(40, blueprints, 'seed')
  assert.deepEqual(first, fillerBlueprints(40, blueprints, 'seed'))
  assert.notDeepEqual(first, fillerBlueprints(40, blueprints, 'other'))
  assert.equal(first.blueprints.length, 40)
  assert.equal(new Set(first.blueprints.map((blueprint) => blueprint.identifier)).size, 40)
  const core = new Set(['service', 'system', 'domain', 'api', 'resource'])
  for (const blueprint of first.blueprints) {
    const count = Object.keys(blueprint.schema.properties).length
    assert.ok(count >= 12 && count <= 30, `${blueprint.identifier} has ${count} properties`)
    const relations = Object.values(blueprint.relations)
    assert.ok(relations.length >= 2 && relations.length <= 4)
    for (const relation of relations) assert.ok(core.has(relation.target))
    for (const required of blueprint.schema.required) assert.ok(required in blueprint.schema.properties)
  }
  assert.ok(first.blueprints.some((blueprint) => blueprint.mirrorProperties))
  const perBlueprint = new Map()
  for (const entity of first.entities) perBlueprint.set(entity.blueprint, (perBlueprint.get(entity.blueprint) ?? 0) + 1)
  assert.ok([...perBlueprint.values()].every((count) => count <= 10))
  const definitions = Object.fromEntries(first.blueprints.map((blueprint) => [blueprint.identifier, blueprint]))
  for (const entity of first.entities) assert.deepEqual(entityProblems(entity, definitions, () => true), [])
})

test('the sampling pool honours its limit and its weights', () => {
  const pool = new Pool()
  for (let ordinal = 0; ordinal < 10; ordinal += 1) pool.push(ordinal * 2, ordinal === 3 ? 50 : 1)
  const random = createRandom('pool')
  const counts = new Map()
  for (let draw = 0; draw < 4_000; draw += 1) {
    const value = pool.sample(random, 12)
    assert.ok(value < 12 && value % 2 === 0)
    counts.set(value, (counts.get(value) ?? 0) + 1)
  }
  assert.ok(counts.get(6) > 3_000)
  assert.equal(pool.sample(random, 0), undefined)
  pool.add(0, 400)
  const after = new Map()
  for (let draw = 0; draw < 2_000; draw += 1) after.set(pool.sample(random, 12), (after.get(pool.sample(random, 12)) ?? 0) + 1)
  assert.ok(after.get(0) > after.get(6))
})

test('other seeds, small ladders and other shapes stay valid and closed under references', () => {
  const cases = [
    { rungs: [300], seed: 'a', profile: 'lean', sources: 'none' },
    { rungs: [300, 600, 1200], seed: 'b', profile: 'rich', sources: 'all' },
    { rungs: [500, 4000], seed: 'c', profile: 'typical', sources: 'mixed', shape: mergeShape({ servicesPerSystem: 4, ratios: { api: 1.1 } }) },
  ]
  for (const { rungs, seed, profile, sources, shape } of cases) {
    const plan = planOrg({ rungs, shape })
    const org = generateOrg({ blueprints, plan, seed, profile, sources })
    const { problems } = orgProblems(org, blueprints)
    assert.deepEqual(problems.slice(0, 3), [], `${seed}: ${problems.length} problems`)
    assert.equal(org.waves.length, rungs.length)
    assert.equal(org.truth.rungs.at(-1).total, plan.rungs.at(-1).total)
  }
})
