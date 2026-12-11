// The `browser` phase of the ontology ladder (plan 3.6): real Chromium (the Playwright library, never a
// Playwright test) walks the production SPA the probe's own app serves, scenario by scenario (F1-F11), in a
// fresh context per repetition. A phase module exports `run(ctx)`; `ctx` carries the owned stack's session, the
// generated org, the current rung and `record(type, data)` for the artefact stream.
//
// Full run: three repetitions per scenario (the first, cold one is reported separately) and one more at 4x CPU
// throttling (main thread only: the layout worker is not throttled). `--quick`: the core scenarios, one repetition,
// no throttled one. `--headed` shows the window. F9 needs `--conformance on`, F10 `--filler-blueprints`.

import { describeBrowser, describeScenario, launchChromium, CPU_THROTTLE, runRepetition, selectScenarios, summarizeRepetitions } from './browser.mjs'
import { resolveAnchors, SCENARIOS } from './browser-scenarios.mjs'

export const name = 'browser'

const ADMIN_EMAIL = 'admin@toadie.local' // the seeded administrator (the same account the probe's session signs in as)
const FULL_REPETITIONS = 3

function requestedScenarios(options) {
  return selectScenarios(SCENARIOS, {
    quick: options.quick, conformance: options.conformance, fillers: options.fillerBlueprints > 0, ids: options.browserScenarios,
  })
}

export function validateOptions(options) {
  requestedScenarios(options)
}

/** The figures a step reports beyond time: outcome, drawn nodes, selection, rows. */
function stepNote(step) {
  const notes = []
  for (const key of ['outcome', 'marker', 'drawn', 'total', 'before', 'off', 'on', 'selected', 'previewMs', 'rows', 'pinned']) {
    if (step[key] !== undefined) notes.push(`${key} ${step[key]}`)
  }
  return notes.length > 0 ? ` (${notes.join(', ')})` : ''
}

export async function run(ctx) {
  const { record, log, options, quick } = ctx
  const rung = ctx.rung.requested
  const browser = await launchChromium({ headed: options.headed })
  try {
    const baseUrl = ctx.baseUrl()
    const facts = await describeBrowser(browser, baseUrl)
    record('browser-environment', { rung, channel: 'chromium', headless: !options.headed, viewport: '1440x900', ...facts })
    log(`  browser: Chromium ${facts.version}, renderer ${facts.label}${facts.gpu ? ' (GPU)' : ' (NO GPU)'}`)

    const anchors = await resolveAnchors(ctx.session, ctx.truth.anchors)
    const env = {
      baseUrl, email: ADMIN_EMAIL, password: ctx.stack.password, anchors, session: ctx.session, rung,
    }
    const scenarios = requestedScenarios(options)
    const repetitions = quick ? 1 : FULL_REPETITIONS
    const outcomes = []
    for (const scenario of scenarios) {
      const missing = (scenario.needsAnchors ?? []).filter((anchor) => !anchors[anchor])
      if (missing.length > 0) {
        record('browser-scenario', { rung, id: scenario.id, title: scenario.title, status: 'skipped', reason: `anchor not found: ${missing.join(', ')}` })
        log(`  ${scenario.id} ${scenario.title}: skipped (anchor not found: ${missing.join(', ')})`)
        continue
      }
      const reps = []
      for (let index = 0; index < repetitions; index += 1) reps.push(await runRepetition(browser, scenario, env))
      const summary = summarizeRepetitions(reps)
      record('browser-scenario', { rung, id: scenario.id, title: scenario.title, status: summary.failed === reps.length ? 'failed' : 'measured', summary: summary.fields, repetitions: reps })
      log(describeScenario(scenario, summary))
      for (const step of summary.first?.steps ?? []) {
        const detail = step.skipped ? `skipped (${step.skipped})` : step.error ? `FAILED (${step.error})` : `${Math.round(step.ms)} ms, longest task ${Math.round(step.longest)} ms${step.outcome ? `, ${step.outcome}` : ''}`
        log(`      - ${step.name}: ${detail}`)
      }
      if (!quick) {
        const throttled = await runRepetition(browser, scenario, env, { throttle: CPU_THROTTLE })
        record('browser-scenario-throttled', { rung, id: scenario.id, throttle: CPU_THROTTLE, repetition: throttled })
        log(`      at ${CPU_THROTTLE}x CPU: ${throttled.error ? `FAILED (${throttled.error})` : `ready ${Math.round(throttled.ready)} ms, longest task ${Math.round(throttled.load?.longest ?? 0)} ms`}`)
      }
      outcomes.push({ id: scenario.id, status: summary.failed === reps.length ? 'failed' : 'measured' })
    }
    return { status: 'done', outcomes }
  } finally {
    await browser.close().catch(() => {})
  }
}
