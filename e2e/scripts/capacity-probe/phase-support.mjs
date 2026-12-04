// What the back-end and writes phases share: the cell settings of a run, anchor and list lookups through
// the session, and the bundle of server-side signals that runs for the length of a phase.

import { createTelemetryReader, startConnectionSampler, startStatsStream } from './signals.mjs'

/** Cell sizing (plan 3.4): 6 s or 400 samples, at least 20, three warm-ups; `--quick` runs 2-second cells. */
export function cellSettings(options) {
  return { durationMs: options.quick ? 2_000 : 6_000, maxSamples: 400, minSamples: 20, hardStopMs: 60_000, warmups: 3 }
}

/** `{ id, updatedAt }` of the stored entity with this identity, or undefined (the entity page's resolver). */
export async function identityOf(session, blueprint, identifier) {
  const path = `/api/v1/entities?blueprint=${encodeURIComponent(blueprint)}&identifier=${encodeURIComponent(identifier)}`
  const item = (await session.get(path)).json().items?.[0]
  return item ? { id: item.id, updatedAt: item.updatedAt } : undefined
}

/** The first `pages` pages (100 rows, identifier order) of one blueprint as `{ id, updatedAt, identifier }`. */
export async function storedRows(session, blueprint, pages = 2) {
  const rows = []
  for (let page = 1; page <= pages; page += 1) {
    const body = (await session.get(`/api/v1/entities?blueprint=${encodeURIComponent(blueprint)}&page=${page}&pageSize=100&sort=identifier`)).json()
    for (const item of body.items) rows.push({ id: item.id, updatedAt: item.updatedAt, identifier: item.identifier })
    if (page * 100 >= body.total) break
  }
  return rows
}

/** The signals that run alongside a phase: telemetry reader, `docker stats` stream, 1 Hz connection count. */
export function openSignals({ session, names }) {
  const telemetry = createTelemetryReader({ session })
  const stats = startStatsStream([names.app, names.postgres])
  const connections = startConnectionSampler(names.postgres)
  return {
    telemetry,
    stats,
    connections,
    /** Container CPU/memory and connection peaks since `from` (epoch ms). */
    window(from, poolMaxSize = 20) {
      return { containers: stats.window(from), connections: connections.window(from, Date.now(), poolMaxSize) }
    },
    async close() {
      await Promise.allSettled([stats.stop(), connections.stop()])
    },
  }
}

/** Rounds a duration in milliseconds for an artefact line. */
export const roundMs = (value) => (value === undefined ? undefined : Math.round(value))
