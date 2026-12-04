-- 2.45.0. One nullable column, no data change.
--
-- An ADMIN-only action resets one rule's REVISION FLOORS: the rule mirror is last-writer-wins on `revision` (a push at or below the
-- stored one changes nothing), so a rule that was ever pushed at a far-too-high revision (a typo, a counter that was reset at the source)
-- would ignore every later correct push for ever. `revision_reset_at` is the marker of a reset waiting for its next push:
--   NULL      = the floor is in force (every row that exists today, and every row after a push applied);
--   non-NULL  = reset at that instant (epoch millis): the next rule push of ANY revision applies and writes NULL back.
-- The stored rule content stays as it is. The waiver set's own floor is reset through `waivers_revision = NULL`, which already means
-- "no set was ever pushed, so a first push of any revision applies" (V55) — no second column.
ALTER TABLE conformance_rules ADD COLUMN revision_reset_at BIGINT NULL;
