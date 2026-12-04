-- 2.45.0. An administrator may DISCOUNT a `report` key's results: the instant it was marked, or NULL (counted).
--
-- A discounted key's runner rows are still stored and still answered `ACCEPTED`, but the record heads and the due
-- work list skip them (the newest counted PASS/FAIL runner result decides), and a discounted PASS/FAIL never clears
-- a re-check request. Result rows are never updated or deleted, so clearing the flag counts them again. Valid on a
-- live or a revoked key: a revoked key's past results are what the flag is about. The CHECK keeps the column
-- meaningless for any other scope.
ALTER TABLE integration_clients ADD COLUMN results_discounted_at BIGINT NULL;

ALTER TABLE integration_clients
    ADD CONSTRAINT ck_integration_clients_results_discount_report_only
        CHECK (results_discounted_at IS NULL OR scope = 'report');
