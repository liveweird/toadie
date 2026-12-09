import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { mkdtemp, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'
import { repositoryRoot } from '../graphql-smoke/support.mjs'
import { DEFAULT_RUNGS, parseArgs, PHASE_NAMES, prepare, renderPrepared } from './ontology.mjs'
import { FORBIDDEN_APP_ENV } from './stack.mjs'

const root = repositoryRoot(new URL('./run.mjs', import.meta.url))

test('defaults describe the full ladder and every phase', () => {
  const options = parseArgs([])
  assert.deepEqual(options.rungs, DEFAULT_RUNGS)
  assert.deepEqual(options.phases, PHASE_NAMES)
  assert.deepEqual({ profile: options.profile, sources: options.sources, conformance: options.conformance, quick: options.quick, keep: options.keep },
    { profile: 'typical', sources: 'mixed', conformance: false, quick: false, keep: false })
  assert.equal(parseArgs(['--help']).help, true)
})

test('options parse sizes, lists and switches', () => {
  const options = parseArgs(['--rungs', '300,600', '--seed', 'abc', '--profile', 'rich', '--sources', 'none', '--conformance', 'on', '--rules', '90',
    '--filler-blueprints', '35', '--phases', 'backend,writes', '--quick', '--cpus', '2', '--headed', '--out', 'x', '--keep', '--print-plan',
    '--use-image', 'toadie-app:latest', '--shape', 'shape.json', '--app-env', 'MALLOC_ARENA_MAX=2'])
  assert.deepEqual({ ...options, appEnv: { ...options.appEnv } }, {
    rungs: [300, 600], seed: 'abc', profile: 'rich', sources: 'none', shape: 'shape.json', conformance: true, rules: 90, fillerBlueprints: 35,
    phases: ['backend', 'writes'], quick: true, cpus: 2, headed: true, out: 'x', keep: true, appEnv: { MALLOC_ARENA_MAX: '2' },
    useImage: 'toadie-app:latest', printPlan: true,
  })
})

test('the run cannot be pointed at an existing deployment, project, namespace, volume or image build', () => {
  for (const option of ['--base-url', '--url', '--project', '--namespace', '--volume', '--compose-project', '--container', '--host', '--port', '--context']) {
    assert.throws(() => parseArgs([option, 'toadie']), /Unknown or incomplete option/, option)
  }
  assert.throws(() => parseArgs(['--seed']), /Unknown or incomplete option/)
})

test('invalid values are refused with the usage', () => {
  assert.throws(() => parseArgs(['--rungs', '1000,500']), /ascending/)
  assert.throws(() => parseArgs(['--rungs', '50']), /integer between 100/)
  assert.throws(() => parseArgs(['--profile', 'huge']), /--profile must be one of/)
  assert.throws(() => parseArgs(['--sources', 'some']), /--sources must be one of/)
  assert.throws(() => parseArgs(['--conformance', 'yes']), /on or off/)
  assert.throws(() => parseArgs(['--phases', 'backend,load']), /--phases names/)
  assert.throws(() => parseArgs(['--cpus', '0']), /--cpus needs/)
  assert.throws(() => parseArgs(['--filler-blueprints', '186']), /between 0 and 185/)
  assert.throws(() => parseArgs(['--use-image', 'bad ref; rm -rf']), /local image reference/)
  assert.throws(() => parseArgs(['--seed', '']), /non-empty/)
  assert.throws(() => parseArgs(['--browser-scenarios', 'F12,']), /comma-separated scenario IDs/)
  assert.throws(() => parseArgs(['--browser-scenarios', 'F12', '--phases', 'backend']), /requires the browser phase/)
})

test('the browser phase allows a targeted scenario list', () => {
  assert.deepEqual(parseArgs(['--phases', 'browser', '--browser-scenarios', 'F12,F13']).browserScenarios, ['F12', 'F13'])
})

test('--app-env cannot reach an existing database, mail server, URL or exporter', () => {
  for (const key of ['POSTGRES_R2DBC_URL', 'SMTP_HOST', 'MAIL_APP_URL', 'OTEL_EXPORTER_OTLP_ENDPOINT', 'PEER_HOST']) {
    assert.throws(() => parseArgs(['--app-env', `${key}=x`]), /is refused/, key)
    assert.match(key, FORBIDDEN_APP_ENV)
  }
  assert.doesNotThrow(() => parseArgs(['--app-env', 'JAVA_OPTS=-Xmx200m']))
})

test('--print-plan data is deterministic, within every cap and free of Docker', () => {
  const options = parseArgs(['--rungs', '1000,2500,5000,7500,10000', '--print-plan'])
  const first = prepare(options, root)
  const second = prepare(options, root)
  assert.equal(first.org.digest, second.org.digest)
  const text = renderPrepared(first, options)
  assert.equal(text, renderPrepared(second, options))
  assert.match(text, new RegExp(first.org.digest))
  for (const rung of first.plan.rungs) {
    assert.ok(rung.total <= 9_950)
    for (const count of Object.values(rung.counts)) assert.ok(count <= 2_000)
  }
  assert.notEqual(prepare(parseArgs(['--rungs', '1000', '--seed', 'other']), root).org.digest, prepare(parseArgs(['--rungs', '1000']), root).org.digest)
})

test('filler blueprints come with their entities, and a shape file overrides the default org', async () => {
  const plain = prepare(parseArgs(['--rungs', '1000,2000']), root)
  const filled = prepare(parseArgs(['--rungs', '1000,2000', '--filler-blueprints', '20']), root)
  assert.equal(filled.fillers.blueprints.length, 20)
  assert.ok(filled.fillers.entities.length > 0)
  assert.equal(plain.fillers.blueprints.length, 0)
  const directory = await mkdtemp(join(tmpdir(), 'shape-'))
  try {
    const file = join(directory, 'shape.json')
    await writeFile(file, JSON.stringify({ servicesPerSystem: 3 }))
    const shaped = prepare(parseArgs(['--rungs', '1000', '--shape', file]), root)
    assert.ok(shaped.plan.rungs[0].counts.system > plain.plan.rungs[0].counts.system)
    await writeFile(file, JSON.stringify({ unknownSetting: 1 }))
    assert.throws(() => prepare(parseArgs(['--rungs', '1000', '--shape', file]), root), /not a shape setting/)
  } finally {
    await rm(directory, { recursive: true, force: true })
  }
})

test('the entry point is wired as an npm script and the results directory is ignored by git', () => {
  const pkg = JSON.parse(readFileSync(join(root, 'e2e/package.json'), 'utf8'))
  assert.equal(pkg.scripts['probe:ontology'], 'node scripts/capacity-probe/ontology.mjs')
  assert.match(readFileSync(join(root, 'e2e/.gitignore'), 'utf8'), /^capacity-results\/$/m)
})
