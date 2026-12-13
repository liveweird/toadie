#!/usr/bin/env node
import { readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'
import YAML from 'yaml'
import { login } from '../graphql-smoke/api-check.mjs'
import { loadSamples } from '../graphql-smoke/orchestration.mjs'
import { activeTotal, importDocuments } from './load.mjs'
import { appLogScan, appMemory, containerState, measureEndpoints } from './measure.mjs'
import { renderReport } from './report.mjs'
import {
  catalogReplicator, entityReplicator, GROUP, planCatalogReplicas, planEntityReplicas,
} from './replicate.mjs'
import {
  errorMessage, FORBIDDEN_APP_ENV, isMain, parseAppEnv, probeId, withOwnedStack,
} from './stack.mjs'

export { FORBIDDEN_APP_ENV, probeId }

const DEFAULT_CONCURRENCY = [1, 2, 3, 5, 10]

export function usage() {
  return `Usage: npm run probe:capacity -- --entities N --files N [--concurrency 1,2,3,5,10] [--keep]

Provisions its own disposable Compose project (random name, loopback port chosen at runtime),
builds the current checkout, loads the 15 sample blueprints, replicates the Port entity sample
and the Backstage catalog sample up to the requested sizes (the server's entity caps apply:
2,000 per blueprint, 10,000 total), then fires K simultaneous whole-workspace reads for every K
in --concurrency and prints a markdown report. It never accepts an existing URL, project or
volume. --app-env (repeatable) adds environment variables to the probe's own app container
(e.g. JAVA_OPTS=... or MALLOC_ARENA_MAX=2) to compare runtime settings without rebuilding code.
The project and its volume are removed at the end; --keep leaves them up and prints
the exact removal command.`
}

export function parseArgs(argv) {
  if (argv.includes('--help') || argv.includes('-h')) return { help: true }
  const options = { entities: 1000, files: 1000, concurrency: DEFAULT_CONCURRENCY, keep: false, appEnv: Object.create(null) }
  const count = (name, value, minimum) => {
    const parsed = Number(value)
    if (!Number.isInteger(parsed) || parsed < minimum) throw new Error(`${name} needs an integer >= ${minimum}\n\n${usage()}`)
    return parsed
  }
  for (let index = 0; index < argv.length; index += 1) {
    const option = argv[index]
    const value = argv[index + 1]
    if (option === '--keep') options.keep = true
    else if (option === '--entities' && value !== undefined) options.entities = count(option, argv[++index], 0)
    else if (option === '--files' && value !== undefined) options.files = count(option, argv[++index], 0)
    else if (option === '--concurrency' && value !== undefined) {
      options.concurrency = argv[++index].split(',').map((item) => count(option, item, 1))
    } else if (option === '--app-env' && value !== undefined) {
      parseAppEnv(options.appEnv, argv[++index], usage)
    } else throw new Error(`Unknown or incomplete option: ${option}\n\n${usage()}`)
  }
  return options
}

const numbered = (directory) => readdirSync(directory).filter((file) => /^\d\d-.*\.json$/.test(file)).sort()
const readJson = (path) => JSON.parse(readFileSync(path, 'utf8'))

async function loadEntities({ baseUrl, token, root, entities }) {
  const port = join(root, 'sample-data/port/commerce-payments')
  const replicator = entityReplicator(
    numbered(join(port, 'blueprints')).map((file) => readJson(join(port, 'blueprints', file))),
    numbered(join(port, 'entities')).map((file) => readJson(join(port, 'entities', file))),
  )
  const plan = planEntityReplicas(replicator, entities)
  const notes = [`entities: ${plan.replicas} replicas planned (${plan.total} documents), planning stopped by ${plan.stoppedBy}`]
  for (let from = 0; from < plan.replicas; from += GROUP) {
    const result = await importDocuments({
      baseUrl, token, path: '/api/v1/entities/import', field: 'documents',
      documents: replicator.generate(from, Math.min(from + GROUP, plan.replicas)),
    })
    for (const failure of result.failures) notes.push(`entities: ${failure}`)
    if (result.refused) {
      notes.push(`entities: the server refused further creates (${result.refused})`)
      break
    }
  }
  return notes
}

async function loadFiles({ baseUrl, token, root, files }) {
  const source = readFileSync(join(root, 'sample-data/backstage/commerce-payments/catalog-info.yaml'), 'utf8')
  const replicator = catalogReplicator(YAML.parseAllDocuments(source).map((document) => document.toJS()).filter(Boolean))
  const plan = planCatalogReplicas(replicator, files)
  const notes = [`files: ${plan.replicas} replicas planned (${plan.total} documents)`]
  const result = await importDocuments({
    baseUrl, token, path: '/api/v1/files/import', field: 'files', documents: replicator.generate(0, plan.replicas),
  })
  for (const failure of result.failures) notes.push(`files: ${failure}`)
  if (result.refused) notes.push(`files: the server refused further creates (${result.refused})`)
  return notes
}

async function safely(read) {
  try {
    return await read()
  } catch {
    return {}
  }
}

async function main() {
  const options = parseArgs(process.argv.slice(2))
  if (options.help) {
    console.log(usage())
    return
  }
  await withOwnedStack({ appEnv: options.appEnv, keep: options.keep }, async ({ root, temp, names, deployment }) => {
    const [baseUrl] = await deployment.targets()
    console.log('Stage: loading the sample blueprints')
    await loadSamples({
      root, temp, baseUrl, password: deployment.password, areas: ['blueprints'], extraEnv: { TOADIE_SOURCE_BASE: '' },
    })
    const { value: token } = await login(baseUrl, deployment.password)

    const notes = []
    const appEnvKeys = Object.keys(options.appEnv)
    if (appEnvKeys.length > 0) notes.push(`app environment overrides: ${appEnvKeys.join(', ')}`)
    if (options.entities > 0) {
      console.log(`Stage: replicating up to ${options.entities} entities`)
      notes.push(...await loadEntities({ baseUrl, token, root, entities: options.entities }))
    }
    if (options.files > 0) {
      console.log(`Stage: replicating up to ${options.files} catalog files`)
      notes.push(...await loadFiles({ baseUrl, token, root, files: options.files }))
    }
    const workspace = {
      entities: await activeTotal(baseUrl, token, '/api/v1/entities'),
      files: await activeTotal(baseUrl, token, '/api/v1/files'),
      notes,
    }

    console.log(`Stage: measuring (concurrency ${options.concurrency.join(',')})`)
    const before = await safely(() => appMemory(names.app))
    const cells = await measureEndpoints({ baseUrl, token, concurrencies: options.concurrency })
    const after = await safely(() => appMemory(names.app))
    const state = await safely(() => containerState(names.app))
    const logScan = await safely(() => appLogScan(names.app))
    console.log(`\n${renderReport({
      workspace, cells, memory: { before, after, restartCount: state.restartCount ?? 'unknown', oomKilled: state.oomKilled,
        memoryErrors: logScan.memoryErrors, logScan: logScan.lines === undefined ? undefined : logScan,
      },
    })}`)
  })
}

if (isMain(import.meta.url)) {
  main().catch((error) => {
    console.error(errorMessage(error))
    if (!process.exitCode) process.exitCode = 1
  })
}
