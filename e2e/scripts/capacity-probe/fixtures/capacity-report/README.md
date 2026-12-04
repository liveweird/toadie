# Capacity report fixtures

Test input for `capacity-report.test.mjs`: two artefact directories in the shape `npm run probe:ontology` writes
(`events.jsonl` + `manifest.json`). The lines are real, trimmed records of the probe's own development runs on
2026-12-04 (no tokens, passwords or URLs; the artefacts never hold them):

- `run-a`: the R0 smoke (rung 300, every phase, `--quick`) plus the rung-1000 import, back-end and writes records of a full run
  and the rung-1000 browser phase, whose F4 "Show everything" fails with `layout-failed`. The rung-1000 lines come from separate
  runs merged into one directory, so it is a fixture, not one coherent run. It has no rung-1000 query records on purpose.
- `run-b`: a conformance-on run at rung 1000 with the query suite and no back-end or browser phase.

Raw `samples` arrays are cut to three entries (the report never reads them). Do not regenerate these from a newer run
without updating the expectations in the test.
