-- 2.90.0 (T-CR-13). One index, no data change.
--
-- A BOUND `report` key's result row names a check id, and the rule it names is "in reach" only when that check id is the rule's own, an
-- override's, or the `check_id` of any record of the rule, open or closed (`ConformanceReportReach.kt`). The closed side of that probe is
-- "does this rule hold a CLOSED record with this check id", asked up to 200 times per batch, while the batch holds the conformance rules
-- lock. A rule can
-- hold many thousands of closed records (closed history is the table's bulk), and the only index that reaches them by rule is
-- `idx_conformance_records_closed` (V56: rule, entity, id), which does not carry `check_id`: a probe through it would read every closed
-- record of the rule and fetch each heap row to look at the check id. This index makes the probe ONE index descent per pair, however many
-- closed records the rule holds. It is an index descent, not an index-only answer: PostgreSQL still visits the heap for an entry on a page
-- that is not all-visible, normally one row per pair.
--
-- Partial over CLOSED rows on purpose: a closed record is rarely rewritten, so the pushes and reconciler writes that update OPEN records
-- (the enforcement sync, the team refresh, a re-check request) do not pay for it, and a record pays one entry when it closes. The open
-- side needs no index: an open record's `check_id` is always the rule's own or an override's (`syncRecordEnforcement`), both of which
-- the probe reads another way.
CREATE INDEX idx_conformance_records_closed_check
    ON conformance_records(check_id, rule_id) WHERE left_at IS NOT NULL;
