-- 2.42.1. Two index changes, no data change.
--
-- 1. The reconciler REOPENS a closed record that holds no result instead of inserting a new row for a
--    returning entity (`ConformanceReconciler.REOPEN_RECORDS_SQL`): for one rule it reads the CLOSED
--    records of the joining entities and picks the newest per entity. Every earlier index of
--    `conformance_records` covers OPEN rows only (`uq_conformance_records_open`,
--    `idx_conformance_records_entity_open`, `idx_conformance_records_due`), so without this one the
--    probe scans the whole table (closed history is its bulk) once per rule write that has joiners.
-- 2. `idx_conformance_rules_check` (V54) has had no reader since V55 moved the due-work read onto the
--    record's own `check_id` (`idx_conformance_records_due`); every rule push paid for maintaining it.
CREATE INDEX idx_conformance_records_closed
    ON conformance_records(rule_id, entity_id, id) WHERE left_at IS NOT NULL;

DROP INDEX idx_conformance_rules_check;
