import assert from 'node:assert/strict'
import test from 'node:test'
import { repositoryRoot } from '../graphql-smoke/support.mjs'
import {
  allocateRows, buildRulePack, checkOf, everyLabelScope, FAIL_SHARE, machineClient, reconciledSince, resultRows, ruleDocument, STANDARD_RULES,
} from './conformance.mjs'
import { MAX_QUERY_LENGTH } from './queries.mjs'
import { prepare } from './ontology.mjs'

const root = repositoryRoot(new URL('./run.mjs', import.meta.url))
const anchors = prepare({ rungs: [300], seed: 'pack', profile: 'typical', sources: 'mixed', fillerBlueprints: 0 }, root).org.truth.rungs[0].anchors

test('the standard pack has 24 distinct, valid, deterministic rules', () => {
  const { rules, meta } = buildRulePack({ anchors })
  assert.equal(rules.length, STANDARD_RULES)
  assert.deepEqual(buildRulePack({ anchors }), { rules, meta })
  assert.equal(new Set(rules.map((rule) => rule.key)).size, 24)
  for (const rule of rules) {
    assert.match(rule.key, /^ADR-\d{4,}$/)
    assert.ok(rule.name.length > 0 && rule.name.length <= 300)
    assert.ok(rule.scope.query.length > 0 && rule.scope.query.length <= MAX_QUERY_LENGTH)
    assert.equal(rule.status, 'ACTIVE')
    assert.match(rule.url, /^https:\/\/hammurabi\.example\.com\/adrs\/\d+$/)
    assert.equal(rule.enforcement.complyBy, null)
    if (rule.enforcement.mode === 'AUTOMATED') {
      assert.equal(rule.enforcement.manual, null)
      assert.match(rule.enforcement.automated.checkId, /^[a-z0-9][a-z0-9._-]{0,63}$/)
      assert.ok(rule.enforcement.automated.freshnessDays >= 1 && rule.enforcement.automated.freshnessDays <= 365)
    } else {
      assert.equal(rule.enforcement.automated, null)
      assert.ok(rule.enforcement.manual.cadenceDays >= 7 && rule.enforcement.manual.cadenceDays <= 730)
    }
  }
  assert.ok(meta.checkIds.length >= 1 && meta.checkIds.length <= 50)
  assert.equal(meta.automated + meta.manual, 24)
})

test('the pack covers the planned families, the two broad rules among them', () => {
  const { rules, meta } = buildRulePack({ anchors })
  const queries = rules.map((rule) => rule.scope.query)
  for (const blueprint of ['service', 'api', 'resource', 'dataset', 'workload']) assert.ok(queries.some((query) => query.includes(`:${blueprint})`)), blueprint)
  for (const flag of ['pci_dss', 'gdpr', 'dora_cif']) assert.ok(queries.some((query) => query.includes(flag)), flag)
  assert.ok(queries.some((query) => query.includes('lifecycle')))
  assert.ok(queries.some((query) => query.includes('$team')))
  assert.ok(queries.some((query) => query.includes('NOT EXISTS')) && queries.some((query) => /\bEXISTS \{/.test(query)))
  assert.ok(rules.some((rule) => rule.enforcement.mode === 'MANUAL') && rules.some((rule) => rule.enforcement.mode === 'AUTOMATED'))
  assert.equal(meta.broadRules.length, 2)
  assert.ok(queries.includes('MATCH (n) RETURN n'), 'the label-less every-node scope')
  assert.ok(queries.includes('MATCH (e:service|api|resource|dataset|workload) RETURN e'))
})

test('the scope and violation rule of the Q21/Q22 templates is an automated service-wide rule', () => {
  const { rules, meta } = buildRulePack({ anchors })
  const rule = rules.find((candidate) => candidate.key === meta.scopeRule)
  assert.equal(rule.scope.query, 'MATCH (s:service) RETURN s')
  assert.equal(rule.enforcement.mode, 'AUTOMATED')
  assert.ok(meta.checkIds.includes(rule.enforcement.automated.checkId))
  assert.equal(meta.violationRule, meta.scopeRule)
})

test('a small count keeps the first rules, and the stress pack adds service-wide rules', () => {
  const small = buildRulePack({ count: 3, anchors })
  assert.deepEqual(small.rules.map((rule) => rule.scope.query), ['MATCH (s:service) RETURN s', 'MATCH (n) RETURN n', 'MATCH (e:service|api|resource|dataset|workload) RETURN e'])
  assert.equal(buildRulePack({ count: 0, anchors }).rules.length, 0)
  const stress = buildRulePack({ count: 90, anchors })
  assert.equal(stress.rules.length, 90)
  assert.equal(new Set(stress.rules.map((rule) => rule.key)).size, 90)
  assert.deepEqual(stress.rules.slice(0, 24), buildRulePack({ anchors }).rules)
  assert.ok(stress.meta.serviceWide >= 67, String(stress.meta.serviceWide))
  assert.ok(stress.meta.checkIds.length <= 50)
  assert.throws(() => buildRulePack({ count: -1 }), /integer/)
})

test('a rule document has the members the push validates, and nothing else', () => {
  const document = ruleDocument({ ordinal: 5, slug: 'x', scope: 'MATCH (n) RETURN n', mode: 'MANUAL' })
  assert.deepEqual(Object.keys(document).sort(), ['adrId', 'enforcement', 'key', 'name', 'overrides', 'revision', 'scope', 'status', 'supersededBy', 'url'])
  assert.equal(document.key, 'ADR-9005')
  assert.equal(document.revision, 1)
})

test('the every-label alternation names every blueprint and quotes the odd ones', () => {
  assert.equal(everyLabelScope(['service', '_team', 'web-service']), 'MATCH (n:service|_team|`web-service`) RETURN n')
})

test('result rows name the entity by id, FAIL a stable share and never repeat a verdict by chance', () => {
  const items = Array.from({ length: 2000 }, (_, index) => ({ rule: 'ADR-9001', checkId: 'cap-service', entity: { id: index + 1, blueprint: 'service', identifier: `s${index}` } }))
  const rows = resultRows(items, { checkedAt: 1_700_000_000_000 })
  assert.deepEqual(rows, resultRows(items, { checkedAt: 1_700_000_000_000 }))
  assert.deepEqual(rows[0], { rule: 'ADR-9001', checkId: 'cap-service', entity: { id: 1 }, verdict: rows[0].verdict, checkedAt: 1_700_000_000_000 })
  const fails = rows.filter((row) => row.verdict === 'FAIL').length / rows.length
  assert.ok(Math.abs(fails - FAIL_SHARE) < 0.04, String(fails))
  assert.ok(rows.every((row) => ['PASS', 'FAIL'].includes(row.verdict)))
})

test('a rule that can stamp must be reconciled since the restart; one that never stamps is settled by its health', () => {
  const since = 1000
  assert.equal(reconciledSince([{ scopeHealth: null, lastReconciledAt: 1500 }], since), true)
  assert.equal(reconciledSince([{ scopeHealth: null, lastReconciledAt: 900 }], since), false)
  assert.equal(reconciledSince([{ scopeHealth: null, lastReconciledAt: null }], since), false)
  assert.equal(reconciledSince([{ scopeHealth: 'SCOPE_TOO_LARGE', lastReconciledAt: null }, { scopeHealth: 'SCOPE_INVALID', lastReconciledAt: null }], since), true)
  assert.equal(reconciledSince([], since), true)
})

test('the machine client paces requests, honours Retry-After on a 429 and never echoes the key', async () => {
  const clock = { now: 0 }
  const waits = []
  const calls = []
  const answers = [{ status: 429, headers: { 'retry-after': '7' }, text: '' }, { status: 200, headers: {}, text: '{"applied":true}' }, { status: 500, headers: {}, text: 'boom' }]
  const call = machineClient({
    baseUrl: () => 'http://127.0.0.1:1', key: 'toadie_int_SECRET', intervalMs: 600, now: () => clock.now,
    wait: async (ms) => { waits.push(ms); clock.now += ms },
    request: async (url, init) => {
      calls.push({ url, authorization: init.headers.Authorization })
      const answer = answers.shift()
      return { status: answer.status, text: async () => answer.text, headers: { get: (name) => answer.headers[name] ?? null } }
    },
  })
  assert.deepEqual((await call('/x', { method: 'PUT', body: {} })).json(), { applied: true })
  assert.deepEqual(waits, [600, 7000], 'the pacing gap of the first request, then the Retry-After wait (the retry is already past its gap)')
  assert.equal(calls.length, 2)
  await assert.rejects(call('/y?secret=1'), (error) => /returned 500: boom/.test(error.message) && !error.message.includes('SECRET') && !error.message.includes('secret=1'))
})

test('result rows are shared out with the focus check first, so the violation rule always gets FAIL rows', () => {
  const checks = ['cap-adoption', 'cap-api', 'cap-service', 'cap-workload']
  const plan = allocateRows(checks, 400, 'cap-service')
  assert.deepEqual(plan.map((entry) => entry.checkId), ['cap-service', 'cap-adoption', 'cap-api', 'cap-workload'])
  assert.equal(plan[0].allowance, 160)
  assert.deepEqual(plan.slice(1).map((entry) => entry.allowance), [80, 80, 80])
  assert.ok(plan.every((entry) => entry.idle === false))
  assert.deepEqual(allocateRows(['a', 'b'], 10, undefined).map((entry) => entry.allowance), [5, 5])
  assert.deepEqual(allocateRows(['a'], 10, 'a').map((entry) => entry.allowance), [10])
  const { rules, meta } = buildRulePack({ anchors })
  assert.equal(checkOf(rules, meta.violationRule), 'cap-service')
  assert.equal(checkOf(rules, 'ADR-0000'), undefined)
})
