import { setTimeout as sleep } from 'node:timers/promises'
import { operationSignal } from '../graphql-smoke/support.mjs'
import { serverFailure } from './server-errors.mjs'

const BATCH = 200 // the import endpoints' document cap
const HEADERS = { 'Content-Type': 'application/json', 'X-Forwarded-Proto': 'https' }

/** One POST with the server's own 429 courtesy (wait and resend); `ms` times the attempt that was answered. */
async function post(baseUrl, path, token, body, onServerError) {
  for (let attempt = 0; ; attempt += 1) {
    const started = performance.now()
    const response = await fetch(`${baseUrl}${path}`, {
      method: 'POST',
      headers: { ...HEADERS, Authorization: `Bearer ${token}` },
      body: JSON.stringify(body),
      signal: operationSignal(120_000),
    })
    const text = await response.text()
    const ms = performance.now() - started
    // A 429 is the server asking for a moment, not a refusal of the batch: wait and resend.
    if (response.status === 429 && attempt < 8) {
      await sleep(1_000 * (attempt + 1))
      continue
    }
    if (response.status >= 500) onServerError?.(serverFailure({ method: 'POST', path, status: response.status, buffer: new TextEncoder().encode(text) }))
    if (response.status !== 200) throw new Error(`${path} returned ${response.status}: ${text.slice(0, 300)}`)
    return { json: JSON.parse(text), ms, retries: attempt }
  }
}

// The server's cap refusals are INVALID rows worded "... is full (N entities)".
const isCapRefusal = (row) => row.status === 'INVALID' && /\bfull\b/i.test(row.message ?? '')
const ACCEPTED = ['CREATED', 'CREATED_WITH_FINDINGS', 'EXISTS']

/**
 * Posts `documents` in batches of 200 to an import endpoint and tallies the per-row statuses.
 * Stops at the first batch containing a cap refusal and says so; other failures are counted and
 * the first few sampled, never fatal (the probe measures whatever workspace did land).
 *
 * Optional, for the ontology ladder: `sourceUrl` (batch-level source reference), `replaceExisting`,
 * `check` (the planner-only `/import/check` dry-run), `expected` (the status each document is meant
 * to get, aligned with `documents`; a deliberately invalid row that gets its expected verdict is
 * tallied in `deliberate`, never in `failures`) and `onBatch({ index, documents, ms, retries,
 * statuses })`, called after each answered batch, and `onServerError(failure)` for a 5xx answer (see server-errors.mjs).
 */
export async function importDocuments({
  baseUrl, token, path, field, documents, sourceUrl, replaceExisting, check = false, expected, onBatch = () => {}, onServerError,
}) {
  const counts = {}
  const deliberate = {}
  const failures = []
  let unexpected = 0
  let refused
  let batches = 0
  for (let index = 0; index < documents.length && !refused; index += BATCH) {
    const slice = documents.slice(index, index + BATCH)
    const body = { [field]: slice }
    if (sourceUrl) body.sourceUrl = sourceUrl
    if (replaceExisting) body.replaceExisting = true
    const { json: report, ms, retries } = await post(baseUrl, check ? `${path}/check` : path, token, body, onServerError)
    const statuses = {}
    for (const row of report.results ?? []) {
      statuses[row.status] = (statuses[row.status] ?? 0) + 1
      counts[row.status] = (counts[row.status] ?? 0) + 1
      const want = expected?.[index + row.index]
      if (isCapRefusal(row)) refused ??= row.message
      else if (want !== undefined && want !== 'CREATED' && row.status === want) deliberate[want] = (deliberate[want] ?? 0) + 1
      else if (want !== undefined ? row.status !== want : !ACCEPTED.includes(row.status)) {
        if (failures.length < 3) failures.push(`${row.status}${want ? ` (wanted ${want})` : ''}: ${String(row.message ?? '').slice(0, 160)}`)
        unexpected += 1
      }
    }
    onBatch({ index: batches, documents: slice.length, ms, retries, statuses })
    batches += 1
  }
  return { counts, failures, refused, deliberate, unexpected }
}

/** The server's own active count for a list endpoint (`GET <path>?pageSize=1` -> `total`). */
export async function activeTotal(baseUrl, token, path) {
  const response = await fetch(`${baseUrl}${path}?pageSize=1`, {
    headers: { ...HEADERS, Authorization: `Bearer ${token}` },
    signal: operationSignal(30_000),
  })
  if (response.status !== 200) throw new Error(`${path} returned ${response.status}`)
  return (await response.json()).total
}
