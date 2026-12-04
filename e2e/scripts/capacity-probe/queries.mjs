// The entity-query texts of the capacity probe (plan 3.5), built from the generated org's anchors and the shapes of the
// canvas templates (`web/src/utils/queryTemplates.ts`, copied, never imported) and the thirteen sample saved queries
// (`sample-data/port/commerce-payments/queries/*.json`, read at run time). Pure: no Docker, no network.
//
// Every text stays below the language's 2,000-character cap and is deterministic for one org and rung.

import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'

export const MAX_QUERY_LENGTH = 2000
export const MAX_QUERY_NODE_PATTERNS = 32
const MAX_HOPS = 10

/** A name written bare when it is a plain identifier, backticked otherwise (`queryLanguage.ts`'s `quoteIfNeeded`). */
export function quoteIfNeeded(name) {
  return /^[A-Za-z_][A-Za-z0-9_]*$/.test(name) ? name : `\`${name.replaceAll('`', '``')}\``
}

/** A single-quoted string literal with the language's escapes. */
export function stringLiteral(value) {
  return `'${String(value).replaceAll('\\', '\\\\').replaceAll("'", "\\'").replaceAll('\n', '\\n').replaceAll('\t', '\\t').replaceAll('\r', '\\r')}'`
}

const anchor = (variable, node) => `MATCH (${variable}:${quoteIfNeeded(node.blueprint)} {$identifier: ${stringLiteral(node.identifier)}})`

/** The entity plus everything within `hops` undirected hops over any relation or `$team` edge. */
export const expandQuery = (node, hops) => `${anchor('n', node)} OPTIONAL MATCH (n)-[*1..${hops}]-(m) RETURN n, m`
/** The entity plus its whole parent chain in one hierarchy. */
export const ancestorsQuery = (node, hierarchy) => `${anchor('n', node)} OPTIONAL MATCH (n)-[:${quoteIfNeeded(hierarchy)}*1..${MAX_HOPS}]->(a) RETURN n, a`
/** The entity plus every descendant in one hierarchy. */
export const descendantsQuery = (node, hierarchy) => `${anchor('n', node)} OPTIONAL MATCH (n)<-[:${quoteIfNeeded(hierarchy)}*1..${MAX_HOPS}]-(d) RETURN n, d`
/** A `_team` entity plus everything whose effective team it is. */
export const ownedByQuery = (team) => `MATCH (t:_team {$identifier: ${stringLiteral(team)}}) OPTIONAL MATCH (e)-[:$team]->(t) RETURN t, e`
/** Every entity in the scope of one ADR rule (`$rules`, 2.42.0). */
export const ruleScopeQuery = (key) => `MATCH (n) WHERE ${stringLiteral(key)} IN n.$rules RETURN n`
/** Every entity violating one ADR rule (`$violations`, 2.42.0). */
export const ruleViolationsQuery = (key) => `MATCH (n) WHERE ${stringLiteral(key)} IN n.$violations RETURN n`

/** The sample saved queries by their file number: `{ '01': 'MATCH ...' }`, read from the committed JSON files. */
export function readSampleQueries(root) {
  const directory = join(root, 'sample-data/port/commerce-payments/queries')
  const queries = {}
  for (const file of readdirSync(directory).filter((name) => /^\d\d-.*\.json$/.test(name)).sort()) {
    queries[file.slice(0, 2)] = JSON.parse(readFileSync(join(directory, file), 'utf8')).query
  }
  return queries
}

/** Documents (`{blueprint, identifier, title}`) of the waves a rung has imported, deliberately invalid rows left out. */
export function documentsUpTo(org, rungIndex) {
  const documents = []
  for (const wave of org.waves.slice(0, rungIndex + 1)) {
    for (const batch of wave.batches) {
      batch.documents.forEach((document, index) => {
        if (batch.expect[index] === 'CREATED') documents.push(document)
      })
    }
  }
  return documents
}

/** Word tokens of a title that are plain letters (at least four of them), lower-cased with their first spelling kept. */
function titleWords(title) {
  return String(title ?? '').split(/[^A-Za-z]+/).filter((word) => word.length >= 4)
}

/**
 * The anchors a rung's queries hang on: the generator's own (largest system, most-depended-on service, a squad ...) plus a
 * median workload and the most and least common words of the service titles (for the string predicate).
 */
export function deriveAnchors({ truth, org, rungIndex }) {
  const documents = documentsUpTo(org, rungIndex)
  const workloads = documents.filter((document) => document.blueprint === 'workload')
  const workload = workloads.length === 0 ? undefined
    : { blueprint: 'workload', identifier: workloads[Math.floor((workloads.length - 1) / 2)].identifier }
  const counts = new Map()
  for (const document of documents) {
    if (document.blueprint !== 'service') continue
    for (const word of new Set(titleWords(document.title))) counts.set(word, (counts.get(word) ?? 0) + 1)
  }
  const ranked = [...counts.entries()].sort(([a, x], [b, y]) => y - x || a.localeCompare(b))
  return {
    ...truth.anchors,
    workload,
    commonToken: ranked[0]?.[0],
    rareToken: ranked.at(-1)?.[0],
  }
}

/**
 * One query of 32 node patterns (the cap) and about 2,000 characters: the stress text of the check endpoint. A comment pads
 * it to the length so the parse and the validation see the longest accepted request.
 */
export function maximalQuery() {
  const relations = [['depends_on', 'service'], ['uses', 'resource'], ['uses_libraries', 'library'], ['provides_apis', 'api'],
    ['consumes_apis', 'api'], ['produces_datasets', 'dataset'], ['consumes_datasets', 'dataset'], ['subcomponent_of', 'service']]
  const optional = []
  const variables = ['s', 'sys']
  for (let index = 0; index < 15; index += 1) {
    const [relation, label] = relations[index % relations.length]
    const variable = `x${index + 1}`
    variables.push(variable)
    optional.push(`OPTIONAL MATCH (s)-[:${relation}]->(${variable}:${label})`)
  }
  const head = `MATCH (s:service)-[:system]->(sys:system)\n${optional.join('\n')}\nRETURN ${variables.join(', ')}`
  const padding = MAX_QUERY_LENGTH - head.length - 5
  return `${head}\n/*${'-'.repeat(Math.max(0, padding))}*/`
}

/** A query whose label is misspelled: the validator answers UNKNOWN_LABEL with a suggestion (the "did you mean" path). */
export const MISSPELLED_QUERY = 'MATCH (s:servise) RETURN s'

/**
 * The query templates of one rung (plan 3.5), in the plan's order. Each is `{ id, name, text, core, group, mayBeRejected? }`.
 * `conformance` is `{ scopeRule, violationRule }` (rule keys) when the run has conformance on; Q21/Q22 exist only then.
 */
export function buildTemplates({ anchors, samples, conformance }) {
  const required = ['medianService', 'mostDependedOnService', 'workload', 'topDomain', 'productionEnvironment', 'squad', 'orgUnit']
  for (const name of required) if (anchors[name] === undefined) throw new Error(`the rung has no ${name} anchor`)
  for (const number of ['01', '03', '06', '08', '09', '10', '11', '12', '13']) {
    if (typeof samples[number] !== 'string') throw new Error(`sample query ${number} is missing`)
  }
  const templates = [
    { id: 'Q1', name: 'Expand 1 hop, median service', group: 'canvas', core: true, text: expandQuery(anchors.medianService, 1) },
    { id: 'Q2', name: 'Expand 3 hops, most-depended-on service', group: 'canvas', core: true, text: expandQuery(anchors.mostDependedOnService, 3) },
    { id: 'Q3', name: 'Ancestors (composition), a workload', group: 'canvas', core: true, text: ancestorsQuery(anchors.workload, 'composition') },
    { id: 'Q4', name: 'Descendants (composition), top domain', group: 'canvas', core: true, text: descendantsQuery(anchors.topDomain, 'composition') },
    { id: 'Q5', name: 'Descendants (deployment), production', group: 'canvas', core: false, text: descendantsQuery(anchors.productionEnvironment, 'deployment') },
    { id: 'Q6', name: 'Owned by a squad', group: 'canvas', core: true, text: ownedByQuery(anchors.squad.identifier) },
    { id: 'Q7', name: 'Owned by an org-unit', group: 'canvas', core: false, text: ownedByQuery(anchors.orgUnit.identifier) },
    { id: 'Q8', name: 'Sample 01, API consumption', group: 'sample', core: true, text: samples['01'] },
    { id: 'Q9', name: 'Sample 09, workloads outside the cluster environment', group: 'sample', core: false, text: samples['09'] },
    { id: 'Q10', name: 'Sample 03, adoptions in flight', group: 'sample', core: true, text: samples['03'] },
    { id: 'Q11', name: 'Sample 06, PCI-DSS scope', group: 'sample', core: false, text: samples['06'] },
    { id: 'Q12', name: 'Sample 08, banking outsourcing', group: 'sample', core: false, text: samples['08'] },
  ]
  if (anchors.commonToken !== undefined) {
    templates.push({
      id: 'Q13', name: 'String predicate over every node', group: 'predicate', core: false,
      text: `MATCH (n) WHERE n.$title CONTAINS ${stringLiteral(anchors.commonToken)} RETURN n`,
    })
  }
  templates.push(
    {
      id: 'Q14', name: 'EXISTS form of sample 01', group: 'exists', core: false,
      text: 'MATCH (ad:api_adoption)-[:consumer]->(s:service)\nWHERE EXISTS { (s)-[:consumes_apis]->(a:api)<-[:api]-(ad) }\nRETURN ad, s',
    },
    { id: 'Q15', name: 'Sample 10, consumption without adoption', group: 'not-exists', core: true, text: samples['10'] },
    { id: 'Q16', name: 'Sample 11, adoption without consumption', group: 'not-exists', core: false, text: samples['11'] },
    { id: 'Q17', name: 'Sample 12, dataset consumption without adoption', group: 'not-exists', core: false, text: samples['12'] },
    { id: 'Q18', name: 'Sample 13, dataset adoption without consumption', group: 'not-exists', core: false, text: samples['13'] },
    {
      id: 'Q19', name: 'Unanchored variable-length pattern, 1..10 hops', group: 'guard', core: false, mayBeRejected: true,
      text: `MATCH (a)-[*1..${MAX_HOPS}]-(b) RETURN a, b`,
    },
    { id: 'Q20', name: 'Every node', group: 'fixed-cost', core: true, text: 'MATCH (n) RETURN n' },
  )
  if (conformance) {
    templates.push(
      { id: 'Q21', name: 'Conformance: rule scope ($rules)', group: 'conformance', core: true, text: ruleScopeQuery(conformance.scopeRule) },
      { id: 'Q22', name: 'Conformance: rule violations ($violations)', group: 'conformance', core: true, text: ruleViolationsQuery(conformance.violationRule) },
    )
  }
  return templates
}

/** The texts the check endpoint is measured on: every template, the 32-pattern maximum and the misspelled label. */
export function checkTexts(templates) {
  return [
    ...templates.map((template) => ({ id: template.id, text: template.text, core: template.id === 'Q1' })),
    { id: 'MAX', text: maximalQuery(), core: true },
    { id: 'TYPO', text: MISSPELLED_QUERY, core: true },
  ]
}
