import assert from 'node:assert/strict'
import test from 'node:test'
import { repositoryRoot } from '../graphql-smoke/support.mjs'
import { prepare } from './ontology.mjs'
import {
  ancestorsQuery, buildTemplates, checkTexts, deriveAnchors, descendantsQuery, expandQuery, MAX_QUERY_LENGTH, MAX_QUERY_NODE_PATTERNS,
  maximalQuery, ownedByQuery, quoteIfNeeded, readSampleQueries, ruleScopeQuery, ruleViolationsQuery, stringLiteral,
} from './queries.mjs'

const root = repositoryRoot(new URL('./run.mjs', import.meta.url))
const prepared = prepare({ rungs: [300, 600], seed: 'queries', profile: 'typical', sources: 'mixed', fillerBlueprints: 0 }, root)
const samples = readSampleQueries(root)

test('the canvas builders reproduce the shapes of web/src/utils/queryTemplates.ts', () => {
  const node = { blueprint: 'service', identifier: 'harbor-ingest-54' }
  assert.equal(expandQuery(node, 3), "MATCH (n:service {$identifier: 'harbor-ingest-54'}) OPTIONAL MATCH (n)-[*1..3]-(m) RETURN n, m")
  assert.equal(ancestorsQuery(node, 'composition'), "MATCH (n:service {$identifier: 'harbor-ingest-54'}) OPTIONAL MATCH (n)-[:composition*1..10]->(a) RETURN n, a")
  assert.equal(descendantsQuery(node, 'deployment'), "MATCH (n:service {$identifier: 'harbor-ingest-54'}) OPTIONAL MATCH (n)<-[:deployment*1..10]-(d) RETURN n, d")
  assert.equal(ownedByQuery('squad-1'), "MATCH (t:_team {$identifier: 'squad-1'}) OPTIONAL MATCH (e)-[:$team]->(t) RETURN t, e")
  assert.equal(ruleScopeQuery('ADR-9001'), "MATCH (n) WHERE 'ADR-9001' IN n.$rules RETURN n")
  assert.equal(ruleViolationsQuery('ADR-9001'), "MATCH (n) WHERE 'ADR-9001' IN n.$violations RETURN n")
})

test('names and literals are quoted the way the language expects', () => {
  assert.equal(quoteIfNeeded('_team'), '_team')
  assert.equal(quoteIfNeeded('web-service'), '`web-service`')
  assert.equal(quoteIfNeeded('a`b'), '`a``b`')
  assert.equal(stringLiteral("it's"), "'it\\'s'")
  assert.equal(stringLiteral('a\\b'), "'a\\\\b'")
})

test('the thirteen sample queries are read from the committed files', () => {
  assert.deepEqual(Object.keys(samples).sort(), ['01', '02', '03', '04', '05', '06', '07', '08', '09', '10', '11', '12', '13'])
  for (const text of Object.values(samples)) assert.match(text, /^MATCH /)
})

test('the anchors of a rung exist in the generated org, and the same seed gives the same ones', () => {
  const again = deriveAnchors({ truth: prepared.org.truth.rungs[1], org: prepared.org, rungIndex: 1 })
  const anchors = deriveAnchors({ truth: prepared.org.truth.rungs[1], org: prepared.org, rungIndex: 1 })
  assert.deepEqual(anchors, again)
  const stored = new Set(prepared.org.waves.flatMap((wave) => wave.batches.flatMap((batch) => batch.documents.map((document) => `${document.blueprint}/${document.identifier}`))))
  for (const name of ['medianService', 'mostDependedOnService', 'workload', 'topDomain', 'squad', 'orgUnit', 'productionEnvironment']) {
    assert.ok(stored.has(`${anchors[name].blueprint}/${anchors[name].identifier}`), name)
  }
  assert.match(anchors.commonToken, /^[A-Za-z]{4,}$/)
  assert.match(anchors.rareToken, /^[A-Za-z]{4,}$/)
})

test('every template is deterministic, at most 2,000 characters and one statement', () => {
  const build = () => buildTemplates({
    anchors: deriveAnchors({ truth: prepared.org.truth.rungs[0], org: prepared.org, rungIndex: 0 }), samples,
    conformance: { scopeRule: 'ADR-9001', violationRule: 'ADR-9001' },
  })
  const templates = build()
  assert.deepEqual(templates, build())
  assert.deepEqual(templates.map((template) => template.id), [...Array.from({ length: 22 }, (_, index) => `Q${index + 1}`)])
  for (const template of templates) {
    assert.ok(template.text.length > 0 && template.text.length <= MAX_QUERY_LENGTH, template.id)
    assert.match(template.text, /\bRETURN\b/, template.id)
  }
  assert.deepEqual(templates.filter((template) => template.mayBeRejected).map((template) => template.id), ['Q19'])
  assert.deepEqual(templates.filter((template) => template.core).map((template) => template.id), ['Q1', 'Q2', 'Q3', 'Q4', 'Q6', 'Q8', 'Q10', 'Q15', 'Q20', 'Q21', 'Q22'])
})

test('without conformance the two rule templates are absent', () => {
  const anchors = deriveAnchors({ truth: prepared.org.truth.rungs[0], org: prepared.org, rungIndex: 0 })
  const ids = buildTemplates({ anchors, samples }).map((template) => template.id)
  assert.equal(ids.length, 20)
  assert.ok(!ids.includes('Q21') && !ids.includes('Q22'))
})

test('a missing anchor or sample is an error, never a silent gap', () => {
  const anchors = deriveAnchors({ truth: prepared.org.truth.rungs[0], org: prepared.org, rungIndex: 0 })
  assert.throws(() => buildTemplates({ anchors: { ...anchors, squad: undefined }, samples }), /squad anchor/)
  assert.throws(() => buildTemplates({ anchors, samples: { ...samples, 10: undefined } }), /sample query 10/)
})

test('the stress text sits at the 32-pattern cap and the 2,000-character cap', () => {
  const text = maximalQuery()
  assert.equal(text.length, MAX_QUERY_LENGTH)
  const nodes = text.match(/\((?:[A-Za-z_][A-Za-z0-9_]*)?(?::[A-Za-z_|]+)?\)/g) ?? []
  assert.equal(nodes.length, MAX_QUERY_NODE_PATTERNS)
  assert.equal(maximalQuery(), text)
})

test('the check endpoint is measured on every template, the maximum and the typo', () => {
  const anchors = deriveAnchors({ truth: prepared.org.truth.rungs[0], org: prepared.org, rungIndex: 0 })
  const texts = checkTexts(buildTemplates({ anchors, samples }))
  assert.deepEqual(texts.slice(-2).map((item) => item.id), ['MAX', 'TYPO'])
  assert.equal(texts.length, 22)
  assert.deepEqual(texts.filter((item) => item.core).map((item) => item.id), ['Q1', 'MAX', 'TYPO'])
})
