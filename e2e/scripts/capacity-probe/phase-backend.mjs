// The `backend` phase of the ontology ladder: a stub until step S3 lands. A phase module exports
// `run(ctx)`; `ctx` carries the owned stack's session, the generated org, the current rung and `record(type, data)`
// for the artefact stream.

export const name = 'backend'

export async function run(ctx) {
  ctx.record('phase', { phase: name, rung: ctx.rung.requested, status: 'not-implemented', step: 'S3' })
  ctx.log(`  phase ${name}: not implemented yet (step S3)`)
  return { status: 'not-implemented' }
}
