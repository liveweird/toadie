// Building blocks of the ontology generator (org.mjs): a weighted append-only sampling pool,
// deterministic names and prose, and the generic schema-driven property writer. Pure: no I/O.

/**
 * Weighted sampling over items appended in ascending ordinal order (a Fenwick tree that grows).
 * `sample(rng, limit)` draws among the items whose ordinal is below `limit`, which is how a
 * document is kept from referencing anything that a smaller rung has not imported yet.
 */
export class Pool {
  constructor() {
    this.ordinals = []
    this.tree = [0]
  }

  get size() { return this.ordinals.length }

  push(ordinal, weight = 1) {
    this.ordinals.push(ordinal)
    const index = this.ordinals.length
    let sum = weight
    const low = index & -index
    for (let step = 1; step < low; step <<= 1) sum += this.tree[index - step]
    this.tree[index] = sum
  }

  /** Items whose ordinal is below `limit`. */
  countBelow(limit) {
    let low = 0
    let high = this.ordinals.length
    while (low < high) {
      const middle = (low + high) >> 1
      if (this.ordinals[middle] < limit) low = middle + 1
      else high = middle
    }
    return low
  }

  indexOf(ordinal) {
    const index = this.countBelow(ordinal)
    return this.ordinals[index] === ordinal ? index : -1
  }

  add(ordinal, delta = 1) {
    const position = this.indexOf(ordinal)
    if (position < 0) return
    for (let index = position + 1; index < this.tree.length; index += index & -index) this.tree[index] += delta
  }

  prefix(count) {
    let sum = 0
    for (let index = count; index > 0; index -= index & -index) sum += this.tree[index]
    return sum
  }

  /** An ordinal below `limit` with probability proportional to its weight; undefined when there is none. */
  sample(rng, limit = Number.POSITIVE_INFINITY) {
    const count = this.countBelow(limit)
    if (count === 0) return undefined
    const total = this.prefix(count)
    if (!(total > 0)) return this.ordinals[rng.int(count)]
    let target = rng.next() * total
    let position = 0
    let step = 1
    while (step * 2 <= this.tree.length - 1) step *= 2
    for (; step > 0; step >>= 1) {
      const next = position + step
      if (next < this.tree.length && this.tree[next] <= target) {
        position = next
        target -= this.tree[next]
      }
    }
    return this.ordinals[Math.min(position, count - 1)]
  }
}

const ADJECTIVES = ['amber', 'brisk', 'cobalt', 'delta', 'ember', 'fjord', 'granite', 'harbor', 'indigo', 'juniper',
  'kepler', 'lumen', 'mosaic', 'nimbus', 'onyx', 'prism', 'quartz', 'raven', 'solstice', 'tundra', 'umber', 'vertex',
  'willow', 'zenith']
const NOUNS = ['gateway', 'ledger', 'router', 'catalog', 'billing', 'checkout', 'inventory', 'pricing', 'settlement',
  'scoring', 'notifier', 'scheduler', 'reporting', 'identity', 'profile', 'session', 'search', 'ingest', 'exporter',
  'reconciler', 'onboarding', 'payout', 'refund', 'dispute']
const FIRST_NAMES = ['anna', 'marek', 'ola', 'piotr', 'kasia', 'tomek', 'ewa', 'jan', 'zofia', 'adam', 'maria', 'pawel']
const LAST_NAMES = ['kowalska', 'nowak', 'wisniewski', 'wojcik', 'kaminski', 'lewandowski', 'zielinska', 'szymanski']
const WORDS = ['handles', 'the', 'customer', 'payment', 'flow', 'from', 'checkout', 'to', 'settlement', 'and', 'keeps',
  'a', 'ledger', 'of', 'every', 'transaction', 'for', 'audit', 'owned', 'by', 'one', 'squad', 'with', 'retries',
  'idempotent', 'writes', 'batch', 'exports', 'nightly', 'reconciliation', 'against', 'the', 'acquirer', 'reports',
  'limits', 'per', 'merchant', 'risk', 'rules', 'refund', 'window', 'is', 'configurable', 'events', 'are', 'published',
  'on', 'success', 'failure', 'dead', 'letter', 'queue', 'drains', 'hourly']

const titleCase = (word) => word.charAt(0).toUpperCase() + word.slice(1)

/** A stable, unique-per-ordinal `{ identifier, title }`; `suffix` is the blueprint's flavour word. */
export function nameFor(rng, ordinal, suffix = '') {
  const adjective = rng.pick(ADJECTIVES)
  const noun = rng.pick(NOUNS)
  const tail = suffix ? `-${suffix}` : ''
  return {
    identifier: `${adjective}-${noun}${tail}-${ordinal + 1}`,
    title: `${titleCase(adjective)} ${titleCase(noun)}${suffix ? ` ${titleCase(suffix)}` : ''} ${ordinal + 1}`,
  }
}

export function personFor(rng, ordinal) {
  const first = rng.pick(FIRST_NAMES)
  const last = rng.pick(LAST_NAMES)
  return { identifier: `${first}.${last}${ordinal + 1}`, title: `${titleCase(first)} ${titleCase(last)} ${ordinal + 1}` }
}

/** Prose-like text of `length` characters (compressible, like real descriptions). */
export function prose(rng, length) {
  let text = ''
  while (text.length < length) text += `${text ? ' ' : ''}${rng.pick(WORDS)}`
  text = text.slice(0, Math.max(1, length - 1)).trimEnd()
  return `${titleCase(text)}.`
}

/** A fixed epoch: no clock ever enters a generated document. */
export const EPOCH_MS = Date.UTC(2026, 0, 1)
export const isoAfter = (offsetMinutes) => new Date(EPOCH_MS + offsetMinutes * 60_000).toISOString().replace('.000Z', 'Z')

const hostFor = (key) => `${key.replaceAll('_', '-')}.example.com`

/**
 * One property value from its schema definition. Domain-specific values (enum weights, users) arrive
 * through `context`; everything else follows the definition: enums, formats, numeric bounds.
 */
export function generateValue({ blueprint, key, definition, rng, profile, identifier, context }) {
  const weights = context.weights?.[`${blueprint}.${key}`]
  if (definition.type === 'array') return generateArray({ blueprint, key, definition, rng, profile, identifier, context })
  if (definition.enum) return weights ? rng.weighted(weights) : rng.pick(definition.enum)
  if (definition.type === 'boolean') return rng.chance(context.flagRate?.(key) ?? 0.3)
  if (definition.type === 'number') {
    const low = definition.minimum ?? 0
    const high = definition.maximum ?? low + (key === 'replicas' ? 11 : 80)
    return rng.range(Math.ceil(low) + (key === 'replicas' ? 1 : 0), Math.floor(high))
  }
  if (definition.type === 'object') return {}
  switch (definition.format) {
    case 'url': return `https://${hostFor(key)}/${blueprint}/${identifier}`
    case 'email': return `${identifier}@toadie.example`
    case 'date-time': return isoAfter(rng.range(0, 60 * 24 * 330))
    case 'user': return context.pickUser(rng)
    case 'markdown': return prose(rng, rng.range(profile.noteLength[0], profile.noteLength[1]))
    default:
  }
  switch (key) {
    case 'description': return prose(rng, rng.range(profile.descriptionLength[0], profile.descriptionLength[1]))
    case 'version': return `${rng.range(1, 9)}.${rng.range(0, 30)}.${rng.range(0, 20)}`
    case 'datacenter': return `dc-${rng.range(1, 5)}`
    case 'artifact': return `com.acme:${identifier}`
    case 'contract_version': return `v${rng.range(1, 4)}`
    case 'schedule': return `${rng.range(0, 59)} ${rng.range(0, 23)} * * *`
    case 'kubernetes_namespace': return identifier.split('-').slice(0, 2).join('-')
    case 'kubernetes_label_selector': return `app=${identifier}`
    default: return `${key.replaceAll('_', '-')}-${rng.range(1, 9999)}`
  }
}

const SEGMENTS = ['smb', 'mid-market', 'enterprise', 'marketplace']

function generateArray({ blueprint, key, definition, rng, profile, identifier, context }) {
  const items = definition.items ?? {}
  if (items.enum) {
    const count = rng.range(1, Math.min(3, items.enum.length))
    return rng.shuffle([...items.enum]).slice(0, count)
  }
  if (items.type === 'object') return generateLinks(rng, profile, blueprint, identifier)
  if (items.type === 'string' && key === 'segment') return rng.shuffle([...SEGMENTS]).slice(0, rng.range(1, 3))
  if (items.type === 'string' && items.format === 'user') return [context.pickUser(rng)]
  if (items.type === 'string') return [`${key}-${rng.range(1, 99)}`]
  return []
}

export function generateLinks(rng, profile, blueprint, identifier) {
  const count = rng.range(profile.links[0], profile.links[1])
  const titles = ['Wiki', 'Runbook', 'Dashboard', 'Roadmap', 'Chat channel', 'Architecture notes']
  return Array.from({ length: count }, (_, index) => ({
    title: titles[index % titles.length],
    url: `https://wiki.example.com/${blueprint}/${identifier}/${titles[index % titles.length].toLowerCase().replaceAll(' ', '-')}`,
  }))
}

/**
 * The properties of one entity. Required properties are always written; the keys in `always` too
 * (regulatory flags, the properties a drift edit makes mandatory); every other optional property
 * with the profile's fill probability. `forced` pins values (`undefined` skips the property).
 */
export function buildProperties({ blueprint, definition, rng, profile, identifier, context, forced = {}, always = new Set() }) {
  const required = new Set(definition.schema.required ?? [])
  const properties = {}
  for (const [key, property] of Object.entries(definition.schema.properties ?? {})) {
    if (key in forced) {
      if (forced[key] !== undefined) properties[key] = forced[key]
      continue
    }
    let write = required.has(key) || always.has(key)
    if (!write) {
      if (key === 'description') write = rng.chance(profile.descriptionChance)
      else if (key === 'notes') write = rng.chance(profile.notesChance)
      else if (key === 'links') write = profile.links[1] > 0 && rng.chance(profile.fill + 0.1)
      else write = rng.chance(profile.fill)
    }
    if (!write) continue
    const value = generateValue({ blueprint, key, definition: property, rng, profile, identifier, context })
    if (Array.isArray(value) && value.length === 0) continue
    properties[key] = value
  }
  return properties
}

