// Reads the app container's log for the one thing the probe must not lose when it removes its stack: the
// server errors. The app's logs go through the OpenTelemetry `console` exporter (`otel.logs.exporter`,
// core/OpenTelemetry.kt), whose record is
//   <ISO-8601 UTC> <SEVERITY> '<body>' : <traceId> <spanId> [scopeInfo: <scope>:<version>] {<attributes>}
// and the attributes carry `exception.stacktrace="…"` with the raw, multi-line stack trace, so a record spans
// several physical lines: the header line, then the `\tat` / `Caused by` continuation lines. A line that is not a
// header belongs to the record before it. The catch-all 500 handler (plugins/ErrorHandling.kt
// `respondInternalError`) logs the body `Unhandled exception while processing <METHOD> <path>` at ERROR.
// Pure parsing only; the docker call is `appLogScan` in measure.mjs.

/** The body prefix of the catch-all 500's log record (plugins/ErrorHandling.kt `respondInternalError`). */
export const UNHANDLED_PREFIX = 'Unhandled exception while processing '

/** The most physical lines kept of a record (the header and the stack trace), and of one line. */
export const MAX_TRACE_LINES = 80
export const MAX_LINE_CHARS = 1000
/** The most unhandled-exception requests listed. */
export const MAX_UNHANDLED_REQUESTS = 50

// The time is ISO_DATE_TIME in UTC (`…Z`, tolerated with a `[UTC]`-style zone suffix); the exporter puts ` [eventName: X]` between the severity and the body when the record has one.
const HEADER = /^(\d{4}-\d\d-\d\dT\d\d:\d\d(?::\d\d(?:\.\d+)?)?Z)(?:\[[A-Za-z0-9/_+-]+\])? ([A-Z][A-Z0-9]*)(?: \[eventName: ?[^\]]*\])? '/
const BODY_END = /^(.*?)' : ([0-9a-f]+) ([0-9a-f]+) \[scopeInfo: /
const ERROR_SEVERITY = /^(ERROR|FATAL)\d*$/
const MEMORY_ERROR = /OutOfMemoryError|OutOfDirectMemoryError/

/** `{ at, severity, body, traceId }` of a record's first line, or undefined for a continuation line. */
export function parseHeader(line) {
  const head = HEADER.exec(line)
  if (!head) return undefined
  const rest = line.slice(head[0].length)
  const end = BODY_END.exec(rest)
  return {
    at: head[1], severity: head[2], body: end ? end[1] : rest, traceId: end && /[1-9a-f]/.test(end[2]) ? end[2] : undefined,
  }
}

/** `{ method, path }` of an `Unhandled exception while processing GET /api/…` body, or undefined. */
export function unhandledRequest(body) {
  if (!body.startsWith(UNHANDLED_PREFIX)) return undefined
  const [method, ...path] = body.slice(UNHANDLED_PREFIX.length).split(' ')
  return { method, path: path.join(' ') }
}

const clip = (line) => (line.length > MAX_LINE_CHARS ? `${line.slice(0, MAX_LINE_CHARS)}…` : line)

/**
 * A line-at-a-time scanner: `push(line)` for every physical line, `finish()` for the summary
 *   { lines, records, severities, errorRecords, unhandled, unhandledRequests, memoryErrors, firstUnhandled, firstError }
 * where `firstUnhandled` is the first `Unhandled exception` record and `firstError` the first other ERROR record,
 * each `{ at, severity, body, traceId, lines, truncated }` (`lines`: the header and its continuation lines,
 * at most `maxTraceLines`; `truncated`: more followed). Nothing but those two records is retained.
 */
export function createLogScanner({ maxTraceLines = MAX_TRACE_LINES, maxRequests = MAX_UNHANDLED_REQUESTS } = {}) {
  const severities = {}
  const unhandledRequests = []
  let lines = 0
  let records = 0
  let errorRecords = 0
  let unhandled = 0
  let memoryErrors = 0
  let firstUnhandled
  let firstError
  let capturing // the record whose lines are still being kept

  const push = (raw) => {
    lines += 1
    if (MEMORY_ERROR.test(raw)) memoryErrors += 1
    const header = parseHeader(raw)
    if (header) {
      capturing = undefined
      records += 1
      severities[header.severity] = (severities[header.severity] ?? 0) + 1
      const request = unhandledRequest(header.body)
      if (request) {
        unhandled += 1
        if (unhandledRequests.length < maxRequests) unhandledRequests.push({ at: header.at, ...request, traceId: header.traceId })
      }
      const isError = ERROR_SEVERITY.test(header.severity)
      if (isError) errorRecords += 1
      const wanted = request ? (firstUnhandled === undefined ? 'unhandled' : undefined) : (isError && firstError === undefined ? 'error' : undefined)
      if (wanted) {
        capturing = { ...header, lines: [], truncated: false }
        if (wanted === 'unhandled') firstUnhandled = capturing
        else firstError = capturing
      }
    }
    if (capturing) {
      if (capturing.lines.length < maxTraceLines) capturing.lines.push(clip(raw))
      else capturing.truncated = true
    }
  }

  const finish = () => ({
    lines, records, severities: { ...severities }, errorRecords, unhandled, unhandledRequests, memoryErrors, firstUnhandled, firstError,
  })
  return { push, finish }
}

/** The scanner over a whole log text (the unit tests' and the fixtures' entry point). */
export function scanLogText(text, options) {
  const scanner = createLogScanner(options)
  for (const line of text.split('\n')) scanner.push(line.endsWith('\r') ? line.slice(0, -1) : line)
  return scanner.finish()
}

/** The markdown lines for a scan's findings: counts, the correlating requests and the first stack trace; empty when there is nothing. */
export function renderLogScan(scan) {
  if (!scan || (scan.unhandled === 0 && scan.errorRecords === 0)) return []
  const out = [`App log: ${scan.errorRecords} ERROR records, ${scan.unhandled} "Unhandled exception" records.`]
  for (const request of scan.unhandledRequests) out.push(`- ${request.at} ${request.method} ${request.path}${request.traceId ? ` (trace ${request.traceId})` : ''}`)
  for (const [label, record] of [['First unhandled exception', scan.firstUnhandled], ['First other ERROR record', scan.firstError]]) {
    if (!record) continue
    // A fence longer than any backtick run in the trace, so a logged message cannot end the block early.
    const longest = Math.max(0, ...record.lines.flatMap((line) => (line.match(/`+/g) ?? []).map((run) => run.length)))
    const fence = '`'.repeat(Math.max(3, longest + 1))
    out.push('', `${label} (${record.at}${record.truncated ? `, cut after ${record.lines.length} lines` : ''}):`, '', fence, ...record.lines, fence)
  }
  return out
}
