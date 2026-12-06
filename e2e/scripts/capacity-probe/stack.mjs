// The owned, disposable Compose stack of the capacity probes (extracted from run.mjs): one random
// `toadie-cap-*` project with its own image tag, volume and loopback port, removed on success and on
// any failure. Nothing here accepts a URL, project, namespace or volume from the caller, and every
// docker command that changes anything names the owned project or image.

import { randomBytes } from 'node:crypto'
import { fileURLToPath } from 'node:url'
import {
  buildImage, composeNames, removeImage, startCompose,
} from '../graphql-smoke/orchestration.mjs'
import {
  cleanupStack, command, privateTempDir, removeTemp, repositoryRoot, setCommandSignal,
} from '../graphql-smoke/support.mjs'

// Variables that make the probe's app talk to something other than its own disposable Postgres and
// Mailpit: the database, SMTP, mail-link and telemetry-exporter settings of the base compose app service
// (docker-compose.yaml), plus any other name that reads as a host or URL.
export const FORBIDDEN_APP_ENV = /^(POSTGRES_|SMTP_|MAIL_|OTEL_EXPORTER_)|(_URL|_URI|_HOST|_HOSTS|_ENDPOINT)$/

/** The compose project every probe owns: `toadie-cap-<base36 time>-<8 hex>`. */
export const OWNED_PROJECT = /^toadie-cap-[a-z0-9]+-[a-f0-9]{8}$/

export function probeId(now = Date.now(), random = randomBytes(4).toString('hex')) {
  return `toadie-cap-${now.toString(36)}-${random}`
}

/** Throws unless `id` is a probe-owned project name: the one gate every docker call below passes through. */
export function assertOwnedProject(id) {
  if (typeof id !== 'string' || !OWNED_PROJECT.test(id)) throw new Error('refusing to act on a project this probe does not own')
  return id
}

export function errorMessage(error) {
  if (error instanceof AggregateError) return error.errors.map((cause) => cause.message).join('; ')
  return error.message
}

/** `--app-env KEY=VALUE` parsing shared by the probes: a shell-style name, never a database/mail/URL setting. */
export function parseAppEnv(target, argument, usage) {
  const [, key, setting] = /^([A-Za-z_][A-Za-z0-9_]*)=(.*)$/s.exec(argument ?? '') ?? []
  if (key === undefined) throw new Error(`--app-env needs KEY=VALUE (KEY a shell-style name)\n\n${usage()}`)
  if (FORBIDDEN_APP_ENV.test(key)) {
    throw new Error(`--app-env ${key} is refused: the probe's app may only use its own disposable database and mail catcher\n\n${usage()}`)
  }
  if (key in target) throw new Error(`--app-env ${key} was given twice\n\n${usage()}`)
  target[key] = setting
}

// The long-lived stacks, observed read-only (never touched): their start times must not change while a probe runs.
const LONG_LIVED = ['toadie-app', 'toadie-postgres', 'toadie-mailpit', 'toadie-sandbox-app', 'toadie-sandbox-postgres', 'toadie-sandbox-mailpit']

/** `{ name: StartedAt }` of the long-lived containers that exist (a read-only `docker inspect`). */
export async function longLivedStarts() {
  const result = {}
  for (const name of LONG_LIVED) {
    try {
      const { stdout } = await command('docker', ['inspect', '--format', '{{.State.StartedAt}}', name], { timeout: 15_000 })
      result[name] = stdout.trim()
    } catch {
      // not running here: nothing to compare
    }
  }
  return result
}

/** The docker `--memory` limit of the owned app container, in bytes (0 = none). */
export async function appMemoryLimit(container) {
  const { stdout } = await command('docker', ['inspect', '--format', '{{.HostConfig.Memory}}', container], { timeout: 15_000 })
  return Number(stdout.trim())
}

/**
 * Builds (or, with `useImage`, re-tags) the image, starts the owned project and runs `body(stack)`;
 * then removes the project, its volume and its image. `--keep` spares them only after a fully
 * successful run, so a half-started stack is never left behind. `stack` = `{ id, names, root, temp,
 * deployment, password, log, memoryBytes, startsBefore }`; the app's base URL comes from
 * `await stack.deployment.targets()` (Docker may publish a different port after a restart).
 *
 * `useImage` is a local image reference built from THIS checkout (for example the compose-built
 * `toadie-app:latest`): it is only tagged `<id>:local`, so the run owns that tag and removing it
 * never removes the original image.
 */
export async function withOwnedStack({
  appEnv = {}, cpus, keep = false, useImage, log = console.log,
}, body) {
  const root = repositoryRoot(import.meta.url)
  const temp = await privateTempDir()
  const cleanup = cleanupStack()
  cleanup.add(() => removeTemp(temp))
  const id = assertOwnedProject(probeId())
  const names = composeNames(id)
  const abortController = new AbortController()
  setCommandSignal(abortController.signal)
  let interrupted = false
  const onSignal = (signal) => {
    if (interrupted) return
    interrupted = true
    process.exitCode = signal === 'SIGINT' ? 130 : 143
    abortController.abort(new Error(`Interrupted by ${signal}`))
  }
  process.once('SIGINT', onSignal)
  process.once('SIGTERM', onSignal)

  const stack = cleanupStack()
  let succeeded = false
  cleanup.add(async () => {
    if (!(keep && succeeded)) await stack.run()
  })
  let primaryFailure
  try {
    log(`Owned capacity probe resources: Compose project ${id}; image ${names.image}`)
    const startsBefore = await longLivedStarts()
    stack.add(() => removeImage(names.image))
    if (useImage) {
      log('Stage: tagging the supplied local image for this run')
      await command('docker', ['image', 'tag', useImage, names.image], { timeout: 30_000 })
    } else {
      log('Stage: building image')
      await buildImage({ root, image: names.image })
    }
    const deployment = await startCompose({ root, temp, id, image: names.image, cleanup: stack, appEnv, cpus })
    const memoryBytes = await appMemoryLimit(names.app)
    if (memoryBytes !== 512 * 1024 * 1024) {
      throw new Error(`the app container's memory limit is ${memoryBytes} bytes, not the compose file's 512 MiB; refusing to measure a different envelope`)
    }
    log('Stage: deployment ready')
    const result = await body({
      id, names, root, temp, deployment, password: deployment.password, log, memoryBytes, startsBefore, cpus,
    })
    succeeded = true
    if (keep) {
      log(`Kept ${id} (--keep). Remove it with:\n  docker compose -p ${id} down -v --remove-orphans\n  docker image rm ${names.image}`)
    }
    return result
  } catch (error) {
    primaryFailure = error
    throw error
  } finally {
    process.removeListener('SIGINT', onSignal)
    process.removeListener('SIGTERM', onSignal)
    log(keep && succeeded ? 'Stage: cleaning temporary files only' : `Stage: cleaning owned run ${id}`)
    try {
      await cleanup.run()
    } catch (cleanupFailure) {
      if (!primaryFailure) throw cleanupFailure
      console.error(`Cleanup for owned run ${id} also failed: ${errorMessage(cleanupFailure)}`)
    }
  }
}

export const isMain = (metaUrl) => Boolean(process.argv[1]) && fileURLToPath(metaUrl) === process.argv[1]
