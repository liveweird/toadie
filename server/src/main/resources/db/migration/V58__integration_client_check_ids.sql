-- 2.45.0. A `report` key names the check ids it may fetch work for and report on (the runner's blast radius).
--
-- `check_ids` is a sorted JSON array of 1..50 distinct check ids (`^[a-z0-9][a-z0-9._-]{0,63}$`, the push grammar),
-- written by the service only (create, and the ADMIN edit of a live key). It is NULL on every row but a `report` row
-- created from this migration on; on a `report` row NULL means UNRESTRICTED: the key was created before this
-- migration and keeps its old reach until an administrator binds it. The CHECK keeps the column meaningless for any
-- other scope (a `rules`, `read` or `write` key has no check ids).
ALTER TABLE integration_clients ADD COLUMN check_ids TEXT NULL;

ALTER TABLE integration_clients
    ADD CONSTRAINT ck_integration_clients_check_ids_report_only
        CHECK (check_ids IS NULL OR scope = 'report');
