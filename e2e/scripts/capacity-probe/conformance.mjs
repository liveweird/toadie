// ADR conformance for the capacity ladder (plan 3.7, behind `--conformance on`): a pack of ACTIVE rules pushed through
// `/integration/conformance/v1` with a `rules`-scope key the probe mints on its OWN stack, and runner results posted with a
// `report`-scope key bound to the pack's check ids. Keys live in memory only, are never printed or recorded, and are revoked
// when the run ends. The pack builder and the result-row builder are pure; the HTTP side is `startConformance`.

import { setTimeout as sleep } from 'node:timers/promises'
import { operationSignal } from '../graphql-smoke/support.mjs'
import { hash01 } from './random.mjs'
import { stringLiteral } from './queries.mjs'

export const STANDARD_RULES = 24
export const FAIL_SHARE = 0.15 // the plan: about 15% of the reported records FAIL
export const RESULT_ROWS_PER_RUNG = 2000
export const QUICK_RESULT_ROWS = 400
const RULE_PUSH_INTERVAL_MS = 600 // the per-key allowance is 120 requests a minute
const RESULT_ROWS_PER_MINUTE = 1000 // under the default 1,200-row minute window
const RECONCILE_TIMEOUT_MS = 180_000
const HEADERS = { 'Content-Type': 'application/json', Accept: 'application/json', 'X-Forwarded-Proto': 'https' }
const ADR_BASE = 9000
const HEALTHS_THAT_NEVER_STAMP = ['SCOPE_INVALID', 'SCOPE_TOO_LARGE', 'SCOPE_EVALUATION_FAILED']

const adrKey = (ordinal) => `ADR-${String(ADR_BASE + ordinal).padStart(4, '0')}`

/** The standard pack, in priority order (the first rules are the ones a small `--rules` keeps). `scope` may use anchors. */
function standardDefinitions(anchors) {
  const squad = anchors?.squad?.identifier
  const unit = anchors?.orgUnit?.identifier
  const owned = (team) => `MATCH (e)-[:$team]->(t:_team {$identifier: ${stringLiteral(team)}}) RETURN e`
  const definitions = [
    { slug: 'service-all', scope: 'MATCH (s:service) RETURN s', mode: 'AUTOMATED', check: 'cap-service', wide: true },
    { slug: 'every-node', scope: 'MATCH (n) RETURN n', mode: 'MANUAL', broad: true },
    { slug: 'five-blueprints', scope: 'MATCH (e:service|api|resource|dataset|workload) RETURN e', mode: 'AUTOMATED', check: 'cap-broad', broad: true },
    { slug: 'api-all', scope: 'MATCH (a:api) RETURN a', mode: 'AUTOMATED', check: 'cap-api' },
    { slug: 'resource-all', scope: 'MATCH (r:resource) RETURN r', mode: 'AUTOMATED', check: 'cap-resource' },
    { slug: 'dataset-all', scope: 'MATCH (d:dataset) RETURN d', mode: 'MANUAL' },
    { slug: 'workload-all', scope: 'MATCH (w:workload) RETURN w', mode: 'AUTOMATED', check: 'cap-workload' },
    { slug: 'flag-pci-dss', scope: 'MATCH (s:service {pci_dss: true}) RETURN s', mode: 'AUTOMATED', check: 'cap-service' },
    { slug: 'flag-gdpr', scope: 'MATCH (s:service) WHERE s.gdpr = true RETURN s', mode: 'MANUAL' },
    { slug: 'flag-dora-cif', scope: 'MATCH (s:service {dora_cif: true}) RETURN s', mode: 'AUTOMATED', check: 'cap-service' },
    { slug: 'lifecycle-production', scope: "MATCH (s:service {lifecycle: 'production'}) RETURN s", mode: 'AUTOMATED', check: 'cap-service' },
    { slug: 'lifecycle-ending', scope: "MATCH (s:service) WHERE s.lifecycle IN ['sunsetting', 'deprecated'] RETURN s", mode: 'MANUAL' },
    { slug: 'api-deprecated', scope: "MATCH (a:api) WHERE a.lifecycle = 'deprecated' RETURN a", mode: 'AUTOMATED', check: 'cap-api' },
    ...(squad ? [{ slug: 'team-squad', scope: owned(squad), mode: 'AUTOMATED', check: 'cap-owned' }] : []),
    ...(unit ? [{ slug: 'team-unit', scope: owned(unit), mode: 'MANUAL' }] : []),
    { slug: 'pattern-consumes-api', scope: 'MATCH (s:service)-[:consumes_apis]->(a:api) RETURN s', mode: 'AUTOMATED', check: 'cap-service' },
    { slug: 'pattern-pci-workloads', scope: 'MATCH (w:workload)-[:service]->(s:service {pci_dss: true}) RETURN w', mode: 'AUTOMATED', check: 'cap-workload' },
    { slug: 'pattern-depends-on', scope: 'MATCH (s:service)-[:depends_on]->(d:service) RETURN s', mode: 'MANUAL' },
    {
      slug: 'exists-no-adoption', mode: 'AUTOMATED', check: 'cap-service',
      scope: 'MATCH (s:service)-[:consumes_apis]->(a:api)\nWHERE NOT EXISTS { (s)<-[:consumer]-(:api_adoption)-[:api]->(a) }\nRETURN s',
    },
    { slug: 'exists-provides-api', scope: 'MATCH (s:service) WHERE EXISTS { (s)-[:provides_apis]->(:api) } RETURN s', mode: 'MANUAL' },
    { slug: 'adoptions-in-flight', scope: "MATCH (ad:api_adoption) WHERE ad.status IN ['migrating', 'retiring'] RETURN ad", mode: 'AUTOMATED', check: 'cap-adoption' },
    { slug: 'library-all', scope: 'MATCH (l:library) RETURN l', mode: 'MANUAL' },
    { slug: 'system-all', scope: 'MATCH (s:system) RETURN s', mode: 'AUTOMATED', check: 'cap-system' },
    { slug: 'dataset-adoption-all', scope: 'MATCH (ad:dataset_adoption) RETURN ad', mode: 'MANUAL' },
  ]
  return definitions
}

/** One rule document in Hammurabi's shape (`conformance.md` "Rule bounds"); example addresses only. */
export function ruleDocument({ ordinal, slug, scope, mode, check, revision = 1 }) {
  const adrId = ADR_BASE + ordinal
  return {
    key: adrKey(ordinal),
    adrId,
    revision,
    name: `Capacity ${slug}`,
    status: 'ACTIVE',
    url: `https://hammurabi.example.com/adrs/${adrId}`,
    supersededBy: null,
    scope: { query: scope },
    enforcement: {
      mode,
      automated: mode === 'AUTOMATED' ? { checkId: check, freshnessDays: 30 } : null,
      manual: mode === 'MANUAL' ? { cadenceDays: 90, instructions: 'Capacity probe: nothing to review.' } : null,
      complyBy: null,
    },
    overrides: [],
  }
}

/**
 * The rules of a run. `count` rules from the standard 24 (priority order: the service-wide automated rule first, then the two
 * broad ones). Above 24 the rest are SERVICE-WIDE automated rules (`MATCH (s:service) RETURN s`, one record per service each),
 * the stress pack: at 90 rules about 80 of them cover every service, so about 100,000 records at the top rung.
 * Returns `{ rules, meta }`; `meta` names the rules and check ids later phases use.
 */
export function buildRulePack({ count = STANDARD_RULES, anchors } = {}) {
  if (!Number.isInteger(count) || count < 0 || count > 1000) throw new Error('the rule count must be an integer between 0 and 1000')
  const definitions = standardDefinitions(anchors)
  const rules = []
  definitions.slice(0, Math.min(count, STANDARD_RULES)).forEach((definition, index) => {
    rules.push({ document: ruleDocument({ ordinal: index + 1, ...definition }), definition })
  })
  for (let ordinal = rules.length + 1; ordinal <= count; ordinal += 1) {
    const definition = { slug: `service-wide-${ordinal}`, scope: 'MATCH (s:service) RETURN s', mode: 'AUTOMATED', check: 'cap-service', wide: true }
    rules.push({ document: ruleDocument({ ordinal, ...definition }), definition })
  }
  const documents = rules.map((rule) => rule.document)
  const automated = rules.filter((rule) => rule.definition.mode === 'AUTOMATED')
  const checkIds = [...new Set(automated.map((rule) => rule.definition.check))].sort()
  const first = automated.find((rule) => rule.definition.wide) ?? automated[0]
  return {
    rules: documents,
    meta: {
      checkIds,
      automated: automated.length,
      manual: rules.length - automated.length,
      serviceWide: rules.filter((rule) => rule.definition.wide).length,
      broadRules: rules.filter((rule) => rule.definition.broad).map((rule) => rule.document.key),
      everyNodeRule: rules.find((rule) => rule.definition.slug === 'every-node')?.document.key,
      // Q21/Q22 read this rule: it is automated, it covers every service and it gets FAIL results.
      scopeRule: first?.document.key,
      violationRule: first?.document.key,
    },
  }
}

/** The "every node" rule with its label-less scope replaced by the alternation of every blueprint label (the plan's fallback). */
export function everyLabelScope(identifiers) {
  const labels = identifiers.map((identifier) => (/^[A-Za-z_][A-Za-z0-9_]*$/.test(identifier) ? identifier : `\`${identifier.replaceAll('`', '``')}\``))
  return `MATCH (n:${labels.join('|')}) RETURN n`
}

/**
 * The result rows for a batch of due work (`GET …/due` items): one PASS or FAIL per record, FAIL for about `failShare` of them,
 * chosen by a hash of the rule and entity so the same records fail on every run. Entities are named by id (2.45.0).
 */
export function resultRows(items, { checkedAt, failShare = FAIL_SHARE }) {
  return items.map((item) => ({
    rule: item.rule,
    checkId: item.checkId,
    entity: { id: item.entity.id },
    verdict: hash01(`${item.rule}|${item.entity.id}`) < failShare ? 'FAIL' : 'PASS',
    checkedAt,
  }))
}

/** The check id of the rule with this key in a list of rule documents. */
export function checkOf(rules, key) {
  return rules.find((rule) => rule.key === key)?.enforcement.automated?.checkId
}

/**
 * How many result rows each check id gets of `rows`: the focus check (the one the Q22 rule reports on) 40%, the others an even
 * share of the rest. Entries come back in order, the focus first, ready to be marked `idle` when a check has no due work.
 */
export function allocateRows(checkIds, rows, focus) {
  const ordered = focus && checkIds.includes(focus) ? [focus, ...checkIds.filter((id) => id !== focus)] : [...checkIds]
  const focusShare = ordered[0] === focus && ordered.length > 1 ? Math.ceil(rows * 0.4) : 0
  const others = ordered.length - (focusShare > 0 ? 1 : 0)
  const share = others === 0 ? 0 : Math.ceil((rows - focusShare) / others)
  return ordered.map((checkId, index) => ({ checkId, allowance: index === 0 && focusShare > 0 ? focusShare : share, idle: false }))
}

/** True when every rule that can stamp a reconciliation has one at or after `since` (the rules that never stamp are settled by their health). */
export function reconciledSince(rules, since) {
  return rules.every((rule) => HEALTHS_THAT_NEVER_STAMP.includes(rule.scopeHealth) || (rule.lastReconciledAt ?? 0) >= since)
}

/** A paced client of the machine surface: one request per `intervalMs`, a 429 waits its Retry-After (bounded) and tries again. */
export function machineClient({ baseUrl, key, intervalMs, wait = sleep, now = () => Date.now(), request = fetch }) {
  let last = 0
  return async function call(path, { method = 'GET', body, expected = [200] } = {}) {
    for (let attempt = 0; ; attempt += 1) {
      const delay = last + intervalMs - now()
      if (delay > 0) await wait(delay)
      last = now()
      const started = performance.now()
      const response = await request(`${baseUrl()}${path}`, {
        method,
        headers: { ...HEADERS, Authorization: `Bearer ${key}` },
        body: body === undefined ? undefined : JSON.stringify(body),
        signal: operationSignal(120_000),
      })
      const text = await response.text()
      if (response.status === 429 && attempt < 4) {
        const retryAfter = Number(response.headers.get('retry-after'))
        await wait(Math.min(65, Number.isFinite(retryAfter) && retryAfter > 0 ? retryAfter : 5) * 1000)
        continue
      }
      if (!expected.includes(response.status)) throw new Error(`${method} ${path.split('?')[0]} returned ${response.status}: ${text.slice(0, 200)}`)
      return { status: response.status, ms: performance.now() - started, json: () => (text ? JSON.parse(text) : undefined) }
    }
  }
}

async function mintKey(session, body) {
  const created = (await session.post('/api/v1/integration-clients', body)).json()
  return { id: created.client.id, key: created.apiKey }
}

/**
 * Sets conformance up on the owned stack (before the first wave): checks the flag, mints the two keys, pushes the pack and settles
 * the label-less scope question. Returns the handle the ladder calls `afterRestart` on for every rung, and `finish` at the end.
 */
export async function startConformance({ session, options, prepared, record, log, baseUrl, quick = false }) {
  const status = (await session.get('/api/v1/conformance/status')).json()
  if (!status.enabled) throw new Error('conformance is not enabled on the probe stack (CONFORMANCE_ENABLED)')
  const anchors = prepared.org.truth.rungs[0].anchors
  const identifiers = [...prepared.blueprints, ...prepared.fillers.blueprints].map((blueprint) => blueprint.identifier)
  const standard = buildRulePack({ count: Math.min(options.rules, STANDARD_RULES), anchors })
  const full = buildRulePack({ count: options.rules, anchors })
  const checkIds = full.meta.checkIds
  const clients = []
  let rulesCall
  let reportCall
  if (options.rules > 0) {
    const rules = await mintKey(session, { name: 'capacity-probe-rules', scope: 'rules' })
    clients.push(rules.id)
    rulesCall = machineClient({ baseUrl, key: rules.key, intervalMs: RULE_PUSH_INTERVAL_MS })
    const report = await mintKey(session, { name: 'capacity-probe-report', scope: 'report', checkIds })
    clients.push(report.id)
    reportCall = machineClient({ baseUrl, key: report.key, intervalMs: RULE_PUSH_INTERVAL_MS })
  }

  const health = {}
  const push = async (document, label) => {
    const answer = (await rulesCall(`/integration/conformance/v1/rules/${document.key}`, { method: 'PUT', body: document })).json()
    health[document.key] = answer.scopeHealth ?? null
    if (!answer.applied) throw new Error(`rule ${document.key} was not applied (${label})`)
    return answer
  }
  const pushAll = async (documents, label) => {
    const started = performance.now()
    const tally = {}
    for (const document of documents) {
      const answer = await push(document, label)
      tally[answer.scopeHealth ?? 'healthy'] = (tally[answer.scopeHealth ?? 'healthy'] ?? 0) + 1
      // Settles "is a label-less scope accepted": when the every-node rule is refused, it becomes the alternation of every label.
      if (document.key === standard.meta.everyNodeRule && answer.scopeHealth === 'SCOPE_INVALID') {
        const fallback = { ...document, revision: document.revision + 1, scope: { query: everyLabelScope(identifiers) } }
        const retried = await push(fallback, 'every-node fallback')
        record('conformance-label-less', { accepted: false, fallbackHealth: retried.scopeHealth ?? null })
        log('  conformance: the label-less every-node scope was REFUSED; using the alternation of every label')
      } else if (document.key === standard.meta.everyNodeRule) {
        record('conformance-label-less', { accepted: true, health: answer.scopeHealth ?? null })
      }
    }
    record('setup-conformance', { label, rules: documents.length, seconds: Number(((performance.now() - started) / 1000).toFixed(1)), health: tally, ...standard.meta, rulesTotal: full.rules.length })
    log(`  conformance rules (${label}): ${documents.length} pushed, health ${JSON.stringify(tally)}`)
  }
  if (options.rules > 0) await pushAll(standard.rules, 'standard')

  async function waitForReconcile(since) {
    const started = performance.now()
    for (;;) {
      const page = (await session.get('/api/v1/conformance/rules?pageSize=100')).json()
      const rules = page.items.filter((rule) => rule.status === 'ACTIVE')
      if (reconciledSince(rules, since)) {
        return { seconds: Number(((performance.now() - started) / 1000).toFixed(1)), rules: rules.length, health: tallyHealth(rules), records: rules.reduce((sum, rule) => sum + rule.recordCount, 0) }
      }
      if (performance.now() - started > RECONCILE_TIMEOUT_MS) {
        return { seconds: Number(((performance.now() - started) / 1000).toFixed(1)), timedOut: true, pending: rules.filter((rule) => !reconciledSince([rule], since)).length, health: tallyHealth(rules) }
      }
      await sleep(2_000)
    }
  }

  async function reportResults(rung, rows) {
    const posted = { rows: 0, statuses: {}, verdicts: {}, batches: 0 }
    const started = performance.now()
    const plan = allocateRows(checkIds, rows, full.meta.scopeRule ? checkOf(full.rules, full.meta.scopeRule) : undefined)
    let remaining = rows
    // Round 0 gives every check its allowance (the Q22 rule's check first); round 1 hands what is left to the checks that still have due work.
    for (let round = 0; remaining > 0 && round < 2; round += 1) {
      for (const entry of plan) {
        if (entry.idle) continue
        let want = Math.min(remaining, round === 0 ? entry.allowance : remaining)
        while (want > 0) {
          const items = (await reportCall(`/integration/conformance/v1/due?checkId=${encodeURIComponent(entry.checkId)}&limit=${Math.min(200, want)}`)).json().items
          if (items.length === 0) {
            entry.idle = true
            break
          }
          const batch = resultRows(items.map((item) => ({ ...item, checkId: entry.checkId })), { checkedAt: Date.now() })
          const answer = (await reportCall('/integration/conformance/v1/results', {
            method: 'POST', body: { runId: `cap-${rung.requested}-${posted.batches + 1}`, results: batch },
          })).json()
          for (const row of answer.results) posted.statuses[row.status] = (posted.statuses[row.status] ?? 0) + 1
          for (const row of batch) posted.verdicts[row.verdict] = (posted.verdicts[row.verdict] ?? 0) + 1
          posted.rows += batch.length
          posted.batches += 1
          want -= batch.length
          remaining -= batch.length
          await sleep(batch.length * 60_000 / RESULT_ROWS_PER_MINUTE) // stay under the per-key row window
        }
      }
    }
    return { ...posted, seconds: Number(((performance.now() - started) / 1000).toFixed(1)) }
  }

  return {
    queryRules: standard.meta.scopeRule ? { scopeRule: standard.meta.scopeRule, violationRule: standard.meta.violationRule } : undefined,
    rulePack: { ...full.meta, rules: full.rules.length },
    /** After the rung's restart: the stress rules at the last rung, the first reconcile cycle, then the runner results. */
    async afterRestart({ rung, last, startedAt = Date.now() }) {
      if (last && full.rules.length > standard.rules.length) await pushAll(full.rules.slice(standard.rules.length), 'stress')
      const reconcile = await waitForReconcile(startedAt - 5_000)
      record('conformance-reconcile', { rung: rung.requested, ...reconcile })
      log(`  conformance: ${reconcile.rules ?? '?'} rules reconciled in ${reconcile.seconds} s${reconcile.timedOut ? ' (TIMED OUT)' : ''}, ${reconcile.records ?? '?'} records, health ${JSON.stringify(reconcile.health)}`)
      if (reportCall) {
        const reported = await reportResults(rung, quick ? QUICK_RESULT_ROWS : RESULT_ROWS_PER_RUNG)
        record('conformance-results', { rung: rung.requested, ...reported })
        log(`  conformance: ${reported.rows} results posted in ${reported.seconds} s ${JSON.stringify(reported.statuses)}, verdicts ${JSON.stringify(reported.verdicts)}`)
      }
    },
    /** Revokes both keys (the stack is disposable, a kept one must not keep working keys). */
    async finish() {
      for (const id of clients) {
        try {
          await session.post(`/api/v1/integration-clients/${id}/revoke`, {}, { expected: [204, 409] })
        } catch {
          // best effort
        }
      }
    },
  }
}

function tallyHealth(rules) {
  const counts = {}
  for (const rule of rules) counts[rule.scopeHealth ?? 'healthy'] = (counts[rule.scopeHealth ?? 'healthy'] ?? 0) + 1
  return counts
}
