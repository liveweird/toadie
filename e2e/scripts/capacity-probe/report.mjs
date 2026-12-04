// Pure result summarising and markdown rendering for the capacity probe.

/** `{ status, ms, bytes }` samples -> "200x8, 429x2" (numeric order, errors last). */
export function statusHistogram(samples) {
  const counts = new Map()
  for (const { status } of samples) counts.set(status, (counts.get(status) ?? 0) + 1)
  const rank = (status) => (typeof status === 'number' ? status : Number.POSITIVE_INFINITY)
  return [...counts.entries()]
    .sort(([a], [b]) => rank(a) - rank(b) || String(a).localeCompare(String(b)))
    .map(([status, count]) => `${status}x${count}`)
    .join(', ')
}

/** Nearest-rank percentile of a numeric list; `undefined` for an empty list. */
export function percentile(values, p) {
  if (values.length === 0) return undefined
  const sorted = [...values].sort((a, b) => a - b)
  return sorted[Math.min(sorted.length - 1, Math.max(0, Math.ceil(p * sorted.length) - 1))]
}

/** One table row's numbers: histogram, p50/max latency of every sample, KiB of the largest 200 body. */
export function summarize(samples) {
  const latencies = samples.map((sample) => sample.ms)
  const bodies = samples.filter((sample) => sample.status === 200).map((sample) => sample.bytes)
  return {
    statuses: statusHistogram(samples),
    p50: percentile(latencies, 0.5),
    max: latencies.length ? Math.max(...latencies) : undefined,
    kib: bodies.length ? Math.max(...bodies) / 1024 : undefined,
  }
}

/** Samples needed before a p99 means anything (plan 3.4). */
export const P99_MIN_SAMPLES = 200

const isSuccess = (status) => typeof status === 'number' && status >= 200 && status < 300
const rounded = (value) => (value === undefined ? undefined : Math.round(value * 10) / 10)

/**
 * One back-end cell (`runCell`'s `{ concurrency, samples, elapsedMs }`) in two views: what the first attempt
 * of each request saw (percentiles of first-try successes, the first-try status histogram and `429` share)
 * and what the user ends up with after the SPA's retries (failures, p95 of the time to success including the
 * waits). p99 only with 200 or more samples. `bytes` is the median decoded body of the answered successes.
 */
export function summarizeCell({ samples, elapsedMs, concurrency }) {
  const n = samples.length
  const firstOk = samples.filter((sample) => isSuccess(sample.firstStatus))
  const finalOk = samples.filter((sample) => isSuccess(sample.status))
  const firstMs = firstOk.map((sample) => sample.ms)
  const bodies = finalOk.map((sample) => sample.bytes)
  const encodings = [...new Set(finalOk.map((sample) => sample.encoding).filter(Boolean))]
  const failed = samples.filter((sample) => !isSuccess(sample.status))
  return {
    concurrency,
    n,
    firstTry: {
      statuses: statusHistogram(samples.map((sample) => ({ status: sample.firstStatus }))),
      ok: firstOk.length,
      share429: n ? samples.filter((sample) => sample.firstStatus === 429).length / n : 0,
      p50: rounded(percentile(firstMs, 0.5)),
      p95: rounded(percentile(firstMs, 0.95)),
      p99: n >= P99_MIN_SAMPLES ? rounded(percentile(firstMs, 0.99)) : undefined,
    },
    afterRetry: {
      statuses: statusHistogram(samples),
      failures: failed.length,
      failureShare: n ? failed.length / n : 0,
      retried: samples.filter((sample) => sample.retries > 0).length,
      timeToSuccessP95: rounded(percentile(finalOk.map((sample) => sample.totalMs), 0.95)),
    },
    requestsPerSecond: elapsedMs > 0 ? rounded((n / elapsedMs) * 1000) : undefined,
    bytes: bodies.length ? percentile(bodies, 0.5) : undefined,
    maxBytes: bodies.length ? Math.max(...bodies) : undefined,
    encoding: encodings.join(',') || 'identity',
    failureStatuses: [...new Set(failed.map((sample) => sample.status))],
  }
}

/** Extracts VmRSS / VmHWM (kB) from the text of /proc/<pid>/status. */
export function parseVmStatus(text) {
  const read = (key) => {
    const match = text.match(new RegExp(`^${key}:\\s+(\\d+)\\s*kB`, 'm'))
    return match ? Number(match[1]) : undefined
  }
  return { rssKb: read('VmRSS'), hwmKb: read('VmHWM') }
}

/** Lines of an app log naming a heap or Netty direct-buffer exhaustion. */
export function countMemoryErrors(text) {
  return text.split('\n').filter((line) => /OutOfMemoryError|OutOfDirectMemoryError/.test(line)).length
}

const mib = (kb) => (kb === undefined ? 'n/a' : `${(kb / 1024).toFixed(0)} MiB`)
const ms = (value) => (value === undefined ? 'n/a' : String(Math.round(value)))
const kib = (value) => (value === undefined ? 'n/a' : value.toFixed(0))

/**
 * Renders the whole probe result as markdown.
 * `cells`: [{ endpoint, concurrency, samples }]; `memory`: { before, after, restartCount, oomKilled }
 * (before/after are parseVmStatus results; `memoryErrors` is countMemoryErrors of the app log,
 * undefined when the log could not be read); `workspace`: { entities, files, notes } counts as reached.
 */
export function renderReport({ workspace, cells, memory }) {
  const lines = ['## Capacity probe', '']
  lines.push(`Workspace: ${workspace.entities} entities, ${workspace.files} catalog files.`)
  for (const note of workspace.notes ?? []) lines.push(`- ${note}`)
  lines.push('', '### Whole-workspace reads', '')
  lines.push('| Endpoint | Concurrency | Statuses | p50 ms | max ms | Payload KiB |')
  lines.push('|---|---:|---|---:|---:|---:|')
  for (const { endpoint, concurrency, samples } of cells) {
    const row = summarize(samples)
    lines.push(`| \`${endpoint}\` | ${concurrency} | ${row.statuses} | ${ms(row.p50)} | ${ms(row.max)} | ${kib(row.kib)} |`)
  }
  lines.push('', '### App process', '')
  lines.push('| | VmRSS | VmHWM |')
  lines.push('|---|---:|---:|')
  lines.push(`| before reads | ${mib(memory.before.rssKb)} | ${mib(memory.before.hwmKb)} |`)
  lines.push(`| after reads | ${mib(memory.after.rssKb)} | ${mib(memory.after.hwmKb)} |`)
  lines.push('', `Container restarts: ${memory.restartCount}${memory.oomKilled ? ' (OOM-killed)' : ''}`, '')
  lines.push(`App log lines with OutOfMemoryError / OutOfDirectMemoryError: ${memory.memoryErrors ?? 'n/a'}`, '')
  return lines.join('\n')
}
