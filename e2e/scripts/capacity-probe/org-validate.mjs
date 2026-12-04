// A small model of the server's strict entity rules (`.claude/docs/port-data-model.md` "entityFindings"),
// used by the generator's tests to prove every generated document would be accepted: the same table,
// without a server. Returns a list of problem strings; empty means valid.

const IDENTIFIER = /^(?!\.{1,2}$)[\p{L}0-9@_.+:\\/='-]+$/u

const isAbsoluteUrl = (value) => {
  try {
    return Boolean(new URL(value).protocol)
  } catch {
    return false
  }
}

/**
 * `known(blueprint, identifier)` says whether an entity is already visible to this document (stored
 * earlier or in the same batch). `blueprints` are the definitions to validate against (pass the
 * drifted ones to find the stale entities).
 */
export function entityProblems(document, blueprints, known) {
  const definition = blueprints[document.blueprint]
  if (!definition) return [`unknown blueprint ${document.blueprint}`]
  const problems = []
  if (typeof document.identifier !== 'string' || document.identifier.length === 0 || document.identifier.length > 200
    || !IDENTIFIER.test(document.identifier)) problems.push(`bad identifier ${document.identifier}`)
  if (typeof document.title !== 'string' || document.title.trim() === '' || document.title.length > 200) problems.push('bad title')
  const computed = new Set([...Object.keys(definition.mirrorProperties ?? {}), ...Object.keys(definition.calculationProperties ?? {}),
    ...Object.keys(definition.aggregationProperties ?? {})])
  const inherited = definition.ownership?.type === 'Inherited'
  if (document.team !== undefined) {
    if (inherited) problems.push('team on an Inherited blueprint')
    for (const team of [].concat(document.team)) if (!known('_team', team)) problems.push(`unknown team ${team}`)
  }
  const properties = document.properties ?? {}
  for (const required of definition.schema.required ?? []) if (properties[required] === undefined) problems.push(`required ${required} missing`)
  for (const [key, value] of Object.entries(properties)) {
    const property = definition.schema.properties?.[key]
    if (computed.has(key)) problems.push(`computed ${key} written`)
    else if (!property) problems.push(`unknown property ${key}`)
    else problems.push(...valueProblems(key, value, property, known))
  }
  const relations = document.relations ?? {}
  for (const [key, relation] of Object.entries(definition.relations ?? {})) {
    if (relation.required && (relations[key] === undefined || (Array.isArray(relations[key]) && relations[key].length === 0))) {
      problems.push(`required relation ${key} missing`)
    }
  }
  for (const [key, value] of Object.entries(relations)) {
    const relation = definition.relations?.[key]
    if (!relation) { problems.push(`unknown relation ${key}`); continue }
    if (relation.many) {
      if (!Array.isArray(value) || new Set(value).size !== value.length || value.some((item) => typeof item !== 'string')) {
        problems.push(`relation ${key} must be a list of distinct strings`)
        continue
      }
    } else if (typeof value !== 'string') { problems.push(`relation ${key} must be a string`); continue }
    for (const target of [].concat(value)) if (!known(relation.target, target)) problems.push(`relation ${key} -> ${target} unresolved`)
  }
  return problems
}

function valueProblems(key, value, property, known) {
  const mismatch = (type) => [`${key} is not a ${type}`]
  switch (property.type) {
    case 'string':
      if (typeof value !== 'string') return mismatch('string')
      if (property.enum && !property.enum.includes(value)) return [`${key} not in enum`]
      if (property.format === 'url' && !isAbsoluteUrl(value)) return [`${key} not a url`]
      if (property.format === 'email' && !/^[^@]+@[^@]+$/.test(value)) return [`${key} not an email`]
      if (property.format === 'date-time' && Number.isNaN(Date.parse(value))) return [`${key} not a date-time`]
      if (property.format === 'user' && !known('_user', value)) return [`${key} names no user`]
      return []
    case 'number':
      if (typeof value !== 'number' || !Number.isFinite(value)) return mismatch('number')
      if (property.enum && !property.enum.includes(value)) return [`${key} not in enum`]
      if (property.minimum !== undefined && value < property.minimum) return [`${key} below minimum`]
      return []
    case 'boolean':
      return typeof value === 'boolean' ? [] : mismatch('boolean')
    case 'array': {
      if (!Array.isArray(value)) return mismatch('array')
      const problems = []
      for (const item of value) {
        if (property.items?.type === 'string' && typeof item !== 'string') problems.push(`${key} item not a string`)
        if (property.items?.enum && !property.items.enum.includes(item)) problems.push(`${key} item not in enum`)
        if (property.items?.type === 'object' && (item === null || typeof item !== 'object')) problems.push(`${key} item not an object`)
      }
      if (property.uniqueItems && new Set(value.map((item) => JSON.stringify(item))).size !== value.length) problems.push(`${key} not unique`)
      return problems
    }
    case 'object':
      return value !== null && typeof value === 'object' && !Array.isArray(value) ? [] : mismatch('object')
    default:
      return []
  }
}

/** Walks the ladder in import order; returns every problem with its wave/batch, tracking what each document can see. */
export function orgProblems(org, blueprintList) {
  const blueprints = Object.fromEntries(blueprintList.map((blueprint) => [blueprint.identifier, blueprint]))
  const seen = new Map()
  const problems = []
  const unexpectedValid = []
  for (const wave of org.waves) {
    for (const batch of wave.batches) {
      const inBatch = new Set(batch.documents.filter((_, index) => batch.expect[index] === 'CREATED')
        .map((document) => `${document.blueprint}/${document.identifier.toLowerCase()}`))
      const known = (blueprint, identifier) => seen.has(`${blueprint}/${identifier}`) || inBatch.has(`${blueprint}/${String(identifier).toLowerCase()}`)
      batch.documents.forEach((document, index) => {
        const found = entityProblems(document, blueprints, known)
        if (batch.expect[index] === 'CREATED') {
          for (const problem of found) problems.push(`wave ${wave.index} batch ${batch.index} ${document.blueprint}/${document.identifier}: ${problem}`)
        } else if (found.length === 0 && batch.expect[index] === 'INVALID') {
          unexpectedValid.push(`${document.blueprint}/${document.identifier}`)
        }
      })
      batch.documents.forEach((document, index) => {
        if (batch.expect[index] !== 'CREATED') return
        const key = `${document.blueprint}/${document.identifier}`
        if (seen.has(key.toLowerCase())) problems.push(`duplicate identifier ${key}`)
        seen.set(key, wave.index)
        seen.set(key.toLowerCase(), wave.index)
      })
    }
  }
  return { problems, unexpectedValid, seen }
}
