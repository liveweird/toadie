import assert from 'node:assert/strict'
import test from 'node:test'
import { composeNames, composeOverride } from '../graphql-smoke/orchestration.mjs'
import { assertOwnedProject, FORBIDDEN_APP_ENV, OWNED_PROJECT, parseAppEnv, probeId } from './stack.mjs'

const names = composeNames('toadie-cap-abc-0123abcd')

test('only a probe-owned project name passes the ownership gate', () => {
  const own = probeId()
  assert.equal(assertOwnedProject(own), own)
  for (const foreign of ['toadie', 'toadie-sandbox', 'toadie-cap-', 'toadie-cap-abc', 'toadie-cap-abc-0123abcg', 'x-toadie-cap-abc-0123abcd', '', undefined, 8081]) {
    assert.throws(() => assertOwnedProject(foreign), /does not own/, String(foreign))
  }
  assert.match(probeId(1_000, 'deadbeef'), OWNED_PROJECT)
})

test('a probe name never equals the long-lived projects and every name derived from it carries it', () => {
  const id = probeId()
  for (const value of Object.values(composeNames(id))) assert.ok(value.startsWith(id))
  assert.notEqual(id, 'toadie')
  assert.notEqual(id, 'toadie-sandbox')
})

test('the override gives the app a loopback-only port and its own names, and a cpu limit only when asked', () => {
  const plain = composeOverride({ names, image: names.image })
  assert.match(plain, /container_name: toadie-cap-abc-0123abcd-app/)
  assert.match(plain, /ports: !override\n\s+- "127\.0\.0\.1::8081"/)
  assert.doesNotMatch(plain, /cpus:/)
  assert.doesNotMatch(plain, /8081:8081|toadie-app|toadie-postgres|toadie-mailpit|18081/)
  const limited = composeOverride({ names, image: names.image, cpus: 2 })
  assert.match(limited, /\n {4}cpus: 2\n {4}environment:/)
  assert.equal(limited.replace('    cpus: 2\n', ''), plain)
  for (const bad of [0, -1, 65, Number.NaN, '2', null]) assert.throws(() => composeOverride({ names, image: names.image, cpus: bad }), /cpus must be/, String(bad))
})

test('app environment is carried into the override, quoted, with the same scalars as before', () => {
  assert.match(composeOverride({ names, image: names.image, appEnv: { JAVA_OPTS: '-Xmx64m' } }), /\n {6}JAVA_OPTS: "-Xmx64m"\n {4}ports:/)
})

test('the shared --app-env parser refuses database, mail, URL and exporter settings', () => {
  const usage = () => 'usage'
  const target = Object.create(null)
  parseAppEnv(target, 'MALLOC_ARENA_MAX=2', usage)
  assert.equal(target.MALLOC_ARENA_MAX, '2')
  for (const key of ['POSTGRES_PASSWORD', 'SMTP_HOST', 'MAIL_APP_URL', 'OTEL_EXPORTER_OTLP_ENDPOINT', 'ANY_URL']) {
    assert.throws(() => parseAppEnv(Object.create(null), `${key}=x`, usage), /is refused/, key)
    assert.match(key, FORBIDDEN_APP_ENV)
  }
  assert.throws(() => parseAppEnv(target, 'MALLOC_ARENA_MAX=3', usage), /twice/)
  assert.throws(() => parseAppEnv(target, 'no equals', usage), /needs KEY=VALUE/)
})
