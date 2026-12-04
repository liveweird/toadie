// The `browser` phase of the ontology ladder: a stub until step S5 lands. A phase module exports
// `run(ctx)`; `ctx` carries the owned stack's session, the generated org, the current rung and `record(type, data)`
// for the artefact stream.

export const name = 'browser'

export async function run(ctx) {
  ctx.record('phase', { phase: name, rung: ctx.rung.requested, status: 'not-implemented', step: 'S5' })
  ctx.log(`  phase ${name}: not implemented yet (step S5)`)
  return { status: 'not-implemented' }
}
