// What the probe keeps of a 5xx answer so it can be matched with the app log after the stack is gone: the method, the
// path (no query string, the way the server logs it, and never the host), when it was answered, the status and the first
// 2 KiB of the body. One `ServerErrorLog` per run collects them from every request path (the session, the back-end and
// writes load drivers, the import) and records at most `MAX_SERVER_ERRORS` as `server-5xx` artefact lines, counting the rest.

/** How much of a 5xx answer's body is kept. */
export const FAILURE_BODY_BYTES = 2048
const MAX_FAILURE_PATH = 300
/** The most 5xx answers recorded per run (the total is counted beyond it). */
export const MAX_SERVER_ERRORS = 50

/** `buffer` is the raw body (an ArrayBuffer or a Uint8Array); `path` may carry a query string, which is dropped. */
export function serverFailure({ method, path, status, buffer, at = new Date() }) {
  const bytes = buffer instanceof Uint8Array ? buffer : new Uint8Array(buffer)
  return {
    method, path: path.split('?')[0].slice(0, MAX_FAILURE_PATH), at: at.toISOString(), status,
    body: Buffer.from(bytes.subarray(0, FAILURE_BODY_BYTES)).toString('utf8'), bodyBytes: bytes.byteLength,
  }
}

/**
 * The run's collector. `scope(base)` names where the run is (`{ rung, phase }`; it clears the detail), `detail(extra)` the cell
 * (`{ id, variant, k }`), `add(extra, failure)` records one answer with `extra` over both, `capture(failure)` with the
 * current scope only (the hook the session and the import call). `summary()` is `{ total, recorded }`.
 */
export function createServerErrorLog({ record = () => {}, log = () => {}, max = MAX_SERVER_ERRORS } = {}) {
  let base = {}
  let extra = {}
  let total = 0
  let recorded = 0
  const add = (more, failure) => {
    total += 1
    if (recorded >= max) {
      if (recorded === max) log(`  5xx: more than ${max} server errors; the rest are only counted`)
      recorded += 1
      return
    }
    recorded += 1
    const context = { ...base, ...extra, ...more }
    record('server-5xx', { ...context, ...failure })
    log(`    5xx: ${[context.phase, context.id, context.variant, context.k === undefined ? undefined : `K${context.k}`].filter(Boolean).join(' ')} ${failure.method} ${failure.path} answered ${failure.status} at ${failure.at}`)
  }
  return {
    scope(next) { base = next; extra = {} },
    detail(next) { extra = next },
    add,
    capture: (failure) => add({}, failure),
    summary: () => ({ total, recorded: Math.min(recorded, max) }),
  }
}
