-- 2.52.0, contract change request A-CR-1 (`.claude/docs/conformance.md` "Not applicable"). A runner may now report the verdict
-- `NOT_APPLICABLE`: its check does not apply to the asset (a web-coverage check on a repository with no web module). It is a DECISIVE
-- result like PASS and FAIL (contract 5.4: only `ERROR` is not), so it can be the newest result of a record's check and derives the
-- seventh current status `NOT_APPLICABLE`. No data is rewritten; V53 and V54 are untouched.
--
-- (1) `conformance_results.verdict` was sized for PASS | FAIL | ERROR (V53: VARCHAR(10)); 'NOT_APPLICABLE' is 14 characters, so the
--     column is widened to 16. There is no CHECK on the column (V53: the Kotlin whitelist is the constraint), no view and no function
--     over it, and no other table stores a verdict, so the widening touches nothing else. Raising a VARCHAR length is a
--     binary-coercible change: PostgreSQL rewrites neither the table nor the indexes over the column (`idx_conformance_results_runner_error`,
--     which tests `verdict = 'ERROR'`, stays as it is).
-- (2) The runner head's "newest decisive result" probe reads `idx_conformance_results_runner_decisive` (V54), whose partial predicate
--     named PASS and FAIL: a NOT_APPLICABLE row would fall outside it and the planner could no longer prove the predicate from the
--     SQL text's literals, so the head read would stop being an index-ordered top-1. A partial index's predicate cannot be altered in place:
--     the index is dropped and created again UNDER THE SAME NAME (the plan tests and `conformance.md` name it) with the three verdicts. The
--     literal list in the SQL text of the reads (`decisiveVerdictSqlList()` in `ConformanceStatus.kt`) and this predicate must stay
--     equal (`ConformanceLatestHeadTest` pins it). The `idx_conformance_results_runner_error` index is unchanged: ERROR stays the
--     one non-decisive verdict.
DROP INDEX idx_conformance_results_runner_decisive;
ALTER TABLE conformance_results ALTER COLUMN verdict TYPE VARCHAR(16);
CREATE INDEX idx_conformance_results_runner_decisive
    ON conformance_results(record_id, check_id, checked_at DESC, id DESC)
    WHERE source = 'RUNNER' AND verdict IN ('PASS', 'FAIL', 'NOT_APPLICABLE');
