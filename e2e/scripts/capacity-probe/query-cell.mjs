// One measured cell of the query suite (plan 3.4 load model, applied to 3.5): K virtual users in a closed loop on one
// request shape, with the SPA's 429 policy (two retries after 1 s and 2 s, `web/src/api/http.ts`). The request itself is
// injected (`attempt()` answers `{ status, outcome, ms, bytes }`), so the loop and the summary are testable without a server.

import { setTimeout as sleep } from 'node:timers/promises'
import { percentile } from './report.mjs'

/** The plan's cell policy: three warm-ups, then 6 s or 400 samples, at least 20 samples, a hard stop at 60 s. `--quick` shortens it. */
export function cellPolicy({ quick = false } = {}) {
  return quick
    ? { warmups: 1, seconds: 2, maxSamples: 400, minSamples: 5, hardStopSeconds: 15, retryDelaysMs: [1000, 2000] }
    : { warmups: 3, seconds: 6, maxSamples: 400, minSamples: 20, hardStopSeconds: 60, retryDelaysMs: [1000, 2000] }
}

/**
 * The outcome label of one answer: `OK` for a 200, the first diagnostic code of a query `400` (`DEADLINE_EXCEEDED`,
 * `BINDING_LIMIT`, `WORKSPACE_TOO_LARGE`, a syntax code ...), `RATE_LIMITED` for a 429, `HTTP_<status>` for anything else.
 */
export function outcomeOf(status, text) {
  if (status === 200) return 'OK'
  if (status === 429) return 'RATE_LIMITED'
  if (status === 400) {
    try {
      const code = JSON.parse(text)?.diagnostics?.[0]?.code
      if (typeof code === 'string') return code
    } catch {
      // a plain problem body
    }
    return 'HTTP_400'
  }
  return typeof status === 'number' ? `HTTP_${status}` : 'ERROR'
}

/** `{ OK: 8, RATE_LIMITED: 2 }` of a list of labels. */
export function tally(labels) {
  const counts = {}
  for (const label of labels) counts[label] = (counts[label] ?? 0) + 1
  return counts
}

/**
 * Runs one cell. `attempt()` is one HTTP exchange. Workers loop until the time budget or the sample cap is reached (never
 * before `minSamples`, never past the hard stop); a 429 is retried after the policy's delays, and what the user would see
 * is the answer after the retries. `capture` is called once with the body of the first 200 (for the shown-node count).
 */
export async function runCell({ attempt, concurrency, policy, capture = () => {}, now = () => performance.now(), wait = sleep }) {
  for (let index = 0; index < policy.warmups; index += 1) await attempt()
  const samples = []
  let captured = false
  const started = now()
  const elapsedSeconds = () => (now() - started) / 1000
  const done = () => {
    if (elapsedSeconds() >= policy.hardStopSeconds) return true
    if (samples.length < policy.minSamples) return false
    return samples.length >= policy.maxSamples || elapsedSeconds() >= policy.seconds
  }
  async function worker() {
    while (!done()) {
      const sampleStart = now()
      let answer = await attempt()
      const first = answer
      let retries = 0
      while (answer.status === 429 && retries < policy.retryDelaysMs.length) {
        await wait(policy.retryDelaysMs[retries])
        retries += 1
        answer = await attempt()
      }
      if (!captured && answer.status === 200 && answer.body !== undefined) {
        captured = true
        capture(answer.body)
      }
      samples.push({
        firstStatus: first.status, firstOutcome: first.outcome, firstMs: first.ms, outcome: answer.outcome, status: answer.status,
        retries, totalMs: now() - sampleStart, bytes: answer.bytes ?? 0, encoding: answer.encoding,
      })
    }
  }
  await Promise.all(Array.from({ length: concurrency }, () => worker()))
  return summarizeCell(samples, elapsedSeconds(), concurrency)
}

const round = (value) => (value === undefined ? undefined : Number(value.toFixed(1)))

/**
 * One cell's numbers: the first-try outcome histogram and the one after retries, p50/p95/p99 of the first-try successes (p99 only
 * with 200 or more of them), p95 of time to success including retries, requests per second, payload, the budget hit rate (share of
 * answers that ended in `DEADLINE_EXCEEDED`) and the near-budget share (first-try answers of 1.5 s or more).
 */
export function summarizeCell(samples, seconds, concurrency) {
  const ok = samples.filter((sample) => sample.firstOutcome === 'OK')
  const first = ok.map((sample) => sample.firstMs)
  const success = samples.filter((sample) => sample.outcome === 'OK').map((sample) => sample.totalMs)
  const share = (count) => (samples.length === 0 ? 0 : Number((count / samples.length).toFixed(4)))
  return {
    concurrency,
    samples: samples.length,
    seconds: round(seconds),
    requestsPerSecond: seconds > 0 ? round(samples.length / seconds) : undefined,
    firstTry: tally(samples.map((sample) => sample.firstOutcome)),
    afterRetries: tally(samples.map((sample) => sample.outcome)),
    p50: round(percentile(first, 0.5)),
    p95: round(percentile(first, 0.95)),
    p99: first.length >= 200 ? round(percentile(first, 0.99)) : undefined,
    successP95: round(percentile(success, 0.95)),
    firstTry429Share: share(samples.filter((sample) => sample.firstOutcome === 'RATE_LIMITED').length),
    failureShare: share(samples.filter((sample) => sample.outcome !== 'OK').length),
    budgetHitRate: share(samples.filter((sample) => sample.outcome === 'DEADLINE_EXCEEDED').length),
    nearBudgetShare: share(samples.filter((sample) => sample.firstMs >= 1500).length),
    bytes: ok.length > 0 ? Math.max(...ok.map((sample) => sample.bytes)) : undefined,
    encoding: samples.find((sample) => sample.encoding)?.encoding,
  }
}
