import assert from 'node:assert/strict'
import test from 'node:test'
import {
  createLogScanner, MAX_TRACE_LINES, parseHeader, renderLogScan, scanLogText, unhandledRequest,
} from './app-log.mjs'

// The shape is what the OpenTelemetry `console` log exporter prints (SystemOutLogRecordExporter, otel 1.68; captured by running
// the exporter, not guessed): a header line, then the attribute map whose `exception.stacktrace` spans physical lines.
const TRACE = '0af7651916cd43dd8448eb211c80319c'
const info = "2026-12-04T10:00:00.100Z INFO 'Application started' : 00000000000000000000000000000000 0000000000000000 [scopeInfo: io.ktor.server.Application:] {}"
const unhandled = (at, path, extra = '') => [
  `${at} ERROR 'Unhandled exception while processing GET ${path}' : ${TRACE} b9c7c989f97918e1 [scopeInfo: io.ktor.server.Application:] {exception.stacktrace="java.lang.IllegalStateException: boom`,
  '\tat ch.nokillswit.entities.EntityService.list(EntityService.kt:10)',
  '\tat ch.nokillswit.entities.EntityRoutes$1.invokeSuspend(EntityRoutes.kt:20)',
  'Caused by: java.io.IOException: closed',
  '\t... 3 more", exception.type="java.lang.IllegalStateException"}',
  ...(extra ? [extra] : []),
]

test('a header line is parsed into time, severity, body and a real trace id', () => {
  const header = parseHeader(unhandled('2026-12-04T10:00:01.2345Z', '/api/v1/entities')[0])
  assert.deepEqual(header, {
    at: '2026-12-04T10:00:01.2345Z', severity: 'ERROR', body: 'Unhandled exception while processing GET /api/v1/entities', traceId: TRACE,
  })
  assert.equal(parseHeader(info).traceId, undefined, 'the all-zero trace id is no trace')
  assert.equal(parseHeader(info).severity, 'INFO')
  assert.equal(parseHeader('\tat a.b.C.d(C.kt:1)'), undefined)
  assert.equal(parseHeader('Caused by: x'), undefined)
  assert.equal(parseHeader("2026-12-04T10:00:00Z WARN 'no scope tail").body, 'no scope tail', 'a body without the exporter tail is kept whole')
})

test('the request of an unhandled-exception body is its method and path', () => {
  assert.deepEqual(unhandledRequest('Unhandled exception while processing POST /api/v1/entities/import'), { method: 'POST', path: '/api/v1/entities/import' })
  assert.equal(unhandledRequest('Something else'), undefined)
})

test('the scanner counts records, keeps the first unhandled trace whole and lists the requests', () => {
  const text = [
    info,
    ...unhandled('2026-12-04T10:00:01.000Z', '/api/v1/entities?x'),
    "2026-12-04T10:00:02.000Z WARN 'slow' : 00000000000000000000000000000000 0000000000000000 [scopeInfo: a:] {}",
    ...unhandled('2026-12-04T10:00:03.000Z', '/api/v1/entities/graph'),
    "2026-12-04T10:00:04.000Z ERROR 'Database failure' : 00000000000000000000000000000000 0000000000000000 [scopeInfo: a:] {exception.stacktrace=\"x.Y: z",
    '\tat q.R.s(R.kt:1)"}',
    'java.lang.OutOfMemoryError: Java heap space',
    '',
  ].join('\n')
  const scan = scanLogText(text)
  assert.equal(scan.records, 5)
  assert.deepEqual(scan.severities, { INFO: 1, ERROR: 3, WARN: 1 })
  assert.equal(scan.errorRecords, 3)
  assert.equal(scan.unhandled, 2)
  assert.equal(scan.memoryErrors, 1)
  assert.deepEqual(scan.unhandledRequests.map(({ at, method, path }) => [at, method, path]), [
    ['2026-12-04T10:00:01.000Z', 'GET', '/api/v1/entities?x'], ['2026-12-04T10:00:03.000Z', 'GET', '/api/v1/entities/graph'],
  ])
  assert.equal(scan.firstUnhandled.at, '2026-12-04T10:00:01.000Z')
  assert.equal(scan.firstUnhandled.lines.length, 5, 'the header and its four continuation lines, nothing of the next record')
  assert.equal(scan.firstUnhandled.lines[1], '\tat ch.nokillswit.entities.EntityService.list(EntityService.kt:10)')
  assert.equal(scan.firstUnhandled.lines[3], 'Caused by: java.io.IOException: closed')
  assert.equal(scan.firstUnhandled.truncated, false)
  assert.equal(scan.firstError.body, 'Database failure', 'the first ERROR that is not an unhandled exception')
  assert.equal(scan.firstError.lines[1], '\tat q.R.s(R.kt:1)"}')
  assert.equal(scan.firstError.lines[2], 'java.lang.OutOfMemoryError: Java heap space', 'lines after a record that are no header belong to it')
})

test('a long trace is cut at the cap and marked, and a very long line is clipped', () => {
  const frames = Array.from({ length: 200 }, (_, index) => `\tat a.B.c${index}(B.kt:${index})`)
  const lines = [unhandled('2026-12-04T10:00:01Z', '/x')[0], ...frames, `\tat ${'z'.repeat(5000)}`]
  const scan = scanLogText(lines.join('\n'))
  assert.equal(scan.firstUnhandled.lines.length, MAX_TRACE_LINES)
  assert.equal(scan.firstUnhandled.truncated, true)
  const small = scanLogText(lines.join('\n'), { maxTraceLines: 3 })
  assert.equal(small.firstUnhandled.lines.length, 3)
  const clipped = scanLogText([unhandled('2026-12-04T10:00:01Z', '/x')[0], `\tat ${'z'.repeat(5000)}`].join('\n'))
  assert.ok(clipped.firstUnhandled.lines[1].length <= 1001)
  assert.ok(clipped.firstUnhandled.lines[1].endsWith('…'))
})

test('the request list is capped but the count is not', () => {
  const scanner = createLogScanner({ maxRequests: 2 })
  for (let index = 0; index < 5; index += 1) for (const line of unhandled(`2026-12-04T10:00:0${index}Z`, `/r${index}`)) scanner.push(line)
  const scan = scanner.finish()
  assert.equal(scan.unhandled, 5)
  assert.equal(scan.unhandledRequests.length, 2)
  assert.equal(scan.firstUnhandled.lines.length, 5, 'only the first trace is kept')
})

test('Windows line endings and a log without a single error are handled', () => {
  const quiet = scanLogText(`${info}\r\n${info}\r\n`)
  assert.equal(quiet.records, 2)
  assert.equal(quiet.errorRecords, 0)
  assert.equal(quiet.firstUnhandled, undefined)
  assert.equal(quiet.firstError, undefined)
  assert.deepEqual(renderLogScan(quiet), [])
  assert.deepEqual(renderLogScan(undefined), [])
  const crlf = scanLogText(unhandled('2026-12-04T10:00:01Z', '/x').join('\r\n'))
  assert.ok(!crlf.firstUnhandled.lines[0].endsWith('\r'))
})

test('the rendering names the counts, every request with its trace id and the first trace in a fence', () => {
  const lines = renderLogScan(scanLogText(unhandled('2026-12-04T10:00:01Z', '/api/v1/entities').join('\n')))
  const text = lines.join('\n')
  assert.match(text, /^App log: 1 ERROR records, 1 "Unhandled exception" records\./)
  assert.match(text, /- 2026-12-04T10:00:01Z GET \/api\/v1\/entities \(trace 0af7651916cd43dd8448eb211c80319c\)/)
  assert.match(text, /First unhandled exception \(2026-12-04T10:00:01Z\):\n\n```\n2026-12-04T10:00:01Z ERROR 'Unhandled exception while processing GET[^\n]*\n\tat ch\.nokillswit\.entities\.EntityService\.list/)
  assert.match(text, /Caused by: java\.io\.IOException: closed/)
})

test('the exporter\'s optional event name, a zone suffix and noise before the first header are all tolerated', () => {
  const named = "2026-12-04T10:00:01.5Z ERROR [eventName: http.server.error] 'Unhandled exception while processing PUT /api/v1/x' : 00000000000000000000000000000000 0000000000000000 [scopeInfo: a:] {}"
  assert.deepEqual(parseHeader(named), { at: '2026-12-04T10:00:01.5Z', severity: 'ERROR', body: 'Unhandled exception while processing PUT /api/v1/x', traceId: undefined })
  assert.equal(parseHeader("2026-12-04T10:00:01Z ERROR [eventName:x] 'b' : 00 00 [scopeInfo: a:] {}").body, 'b', 'with no space after the colon')
  const zoned = parseHeader("2026-12-04T10:00:01.123Z[UTC] WARN 'slow' : 00 00 [scopeInfo: a:] {}")
  assert.equal(zoned.severity, 'WARN')
  assert.equal(zoned.at, '2026-12-04T10:00:01.123Z')
  const scan = scanLogText(['\tat stray.Frame(Frame.kt:1)', 'WARNING: JVM flag noise', '', named, '\tat a.B.c(B.kt:1)'].join('\n'))
  assert.equal(scan.records, 1)
  assert.equal(scan.unhandled, 1)
  assert.deepEqual(scan.firstUnhandled.lines, [named, '\tat a.B.c(B.kt:1)'], 'what precedes the first header belongs to no record')
})

test('FATAL and numbered error severities count as error records', () => {
  const record = (severity) => `2026-12-04T10:00:01Z ${severity} 'x' : 00 00 [scopeInfo: a:] {}`
  const scan = scanLogText([record('FATAL'), record('ERROR2'), record('WARN'), record('FATAL3')].join('\n'))
  assert.equal(scan.errorRecords, 3)
  assert.equal(scan.firstError.body, 'x')
})

test('a trace that logs backticks cannot end the rendered fence early', () => {
  const lines = [
    "2026-12-04T10:00:01Z ERROR 'Unhandled exception while processing GET /x' : 00 00 [scopeInfo: a:] {exception.message=\"```` and ```\"}",
    '```',
  ]
  const text = renderLogScan(scanLogText(lines.join('\n'))).join('\n')
  const fences = text.split('\n').filter((line) => /^`{5,}$/.test(line))
  assert.equal(fences.length, 2, 'the opening and the closing fence; the trace\'s own ``` line is inside')
  assert.equal(fences[0].length, 5, 'one longer than the longest run (4) in the trace')
  assert.equal(fences[0], fences[1])
  const plain = renderLogScan(scanLogText(unhandled('2026-12-04T10:00:01Z', '/x').join('\n'))).join('\n')
  assert.match(plain, /\n```\n2026/, 'three backticks when nothing in the trace needs more')
})
