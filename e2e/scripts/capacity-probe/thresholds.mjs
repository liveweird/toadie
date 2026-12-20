// The capacity thresholds of the ontology probe (plan 3.8) as data, and `classify(metric, value)`. One file, so a
// reviewer who disagrees with a line edits a number here and re-renders the report from the same artefacts.
//
// Every metric has an `ok` bound and a `watch` bound. For a lower-is-better metric a value up to `ok` is "ok", up to
// `watch` is "watch" and anything above is "breaks"; `strictOk` / `strictWatch` make a bound exclusive (below, not up to),
// the way the server-memory line reads ("under 80%", "90% or more breaks"). A higher-is-better metric (the import rate) mirrors it.
// A value that is missing (`undefined`, `null`, NaN) is "unknown": a cell nobody measured is never silently "ok".

/** @typedef {'ok' | 'watch' | 'breaks'} Verdict */

export const VERDICTS = ['ok', 'watch', 'breaks']

/**
 * `surface` names the row of the plan's table, `unit` is for the reader, `direction` is 'lower' or 'higher' (which way is
 * good), `ok` / `watch` the two bounds. Where the plan's text leaves a gap (a failure share between 0 and 1%, the first-try
 * 429 share above 20%), `note` says how the gap was closed.
 */
export const THRESHOLDS = {
  'list.p95Ms': {
    surface: 'List page, single GET, check endpoints', unit: 'ms', direction: 'lower', ok: 300, watch: 1000,
  },
  'failureShare': {
    surface: 'Any request surface', unit: 'share', direction: 'lower', ok: 0, watch: 0.01,
    note: 'the plan breaks above 1% user-visible failures; any failure at all, up to 1%, is a watch',
  },
  'heavy.p95Ms': {
    surface: 'Graph, Errors, export', unit: 'ms', direction: 'lower', ok: 500, watch: 2000,
  },
  'heavy.share429': {
    surface: 'Graph, Errors, export', unit: 'share', direction: 'lower', ok: 0, watch: 0.2,
    note: 'first-try 429 that the two retries absorb: up to 20% is a watch; more than that is read as broken',
  },
  'query.p95Ms': {
    surface: 'Query', unit: 'ms', direction: 'lower', ok: 500, watch: 2000,
  },
  'query.budgetHitRate': {
    surface: 'Query', unit: 'share', direction: 'lower', ok: 0, watch: 0.01, strictWatch: true,
    note: 'deadline hits under 1% are a watch (the watch bound is exclusive: 1% or more breaks)',
  },
  'query.canvasBudgetHit': {
    surface: 'Query (canvas templates Q1-Q7 at K=1)', unit: 'share', direction: 'lower', ok: 0, watch: 0,
    note: 'a canvas template that ends in DEADLINE_EXCEEDED or BINDING_LIMIT at K=1 is broken',
  },
  'import.docsPerSecond': {
    surface: 'Import', unit: 'documents/s', direction: 'higher', ok: 20, watch: 5,
  },
  'import.batchSeconds': {
    surface: 'Import (one 200-document batch)', unit: 's', direction: 'lower', ok: 60, watch: 60,
    note: 'only a batch over 60 s is named in the plan, and it is broken',
  },
  'write.p95Ms': {
    surface: 'Single write', unit: 'ms', direction: 'lower', ok: 300, watch: 1000,
  },
  'page.readyMs': {
    surface: 'Page ready (F1-F3, F6-F9, F4 open)', unit: 'ms', direction: 'lower', ok: 1500, watch: 4000,
  },
  'showEverything.ms': {
    surface: 'Show everything (F4)', unit: 'ms', direction: 'lower', ok: 5000, watch: 15000,
  },
  'main.longestTaskMs': {
    surface: 'Main thread', unit: 'ms', direction: 'lower', ok: 200, watch: 1000,
  },
  'browser.heapMb': {
    surface: 'Browser memory', unit: 'MB', direction: 'lower', ok: 150, watch: 400,
  },
  'server.memoryShare': {
    surface: 'Server memory (VmHWM against the container limit)', unit: 'share', direction: 'lower', ok: 0.8, watch: 0.9, strictOk: true, strictWatch: true,
  },
  'server.gcShare': {
    surface: 'GC', unit: 'share of the window', direction: 'lower', ok: 0.05, watch: 0.1, strictOk: true,
    note: 'under 5% is ok, 5-10% a watch, above 10% broken',
  },
  'server.poolPending': {
    surface: 'Pool', unit: 'connections waiting', direction: 'lower', ok: 0, watch: Number.POSITIVE_INFINITY,
    note: 'a sampled pool.pending above 0 is a watch; an acquire timeout is a count and breaks (server.acquireTimeouts)',
  },
  'server.acquireTimeouts': {
    surface: 'Pool', unit: 'log lines', direction: 'lower', ok: 0, watch: 0,
  },
  'server.jqQuarantined': {
    surface: 'jq', unit: 'expressions', direction: 'lower', ok: 0, watch: Number.POSITIVE_INFINITY,
  },
}

const known = (value) => typeof value === 'number' && Number.isFinite(value)

/**
 * `'ok' | 'watch' | 'breaks'` of one measured value against the named metric, or `'unknown'` when the value is missing.
 * An unknown metric name is a programming error and throws.
 */
export function classify(metric, value) {
  const rule = THRESHOLDS[metric]
  if (!rule) throw new Error(`unknown threshold metric: ${metric}`)
  if (!known(value)) return 'unknown'
  const within = (bound, strict) => {
    if (rule.direction === 'higher') return strict ? value > bound : value >= bound
    return strict ? value < bound : value <= bound
  }
  if (within(rule.ok, rule.strictOk === true)) return 'ok'
  if (within(rule.watch, rule.strictWatch === true)) return 'watch'
  return 'breaks'
}

const RANK = { ok: 0, unknown: 0, watch: 1, breaks: 2 }

/** The worst of several verdicts; `unknown` never outranks a measured one, and nothing at all is `unknown`. */
export function worst(...verdicts) {
  const measured = verdicts.flat().filter(Boolean)
  if (measured.length === 0) return 'unknown'
  const real = measured.filter((verdict) => verdict !== 'unknown')
  if (real.length === 0) return 'unknown'
  return real.reduce((best, verdict) => (RANK[verdict] > RANK[best] ? verdict : best))
}

/** Is `candidate` strictly worse than `current`? (`watch` is worse than `ok`, `breaks` than `watch`.) */
export const isWorse = (candidate, current) => RANK[candidate] > RANK[current]
