-- Saved-entity-query CHECK flag (2.46.0): an ADMIN marks a PUBLIC saved entity query as a
-- "check" - the Port-world Errors report then evaluates it and lists every entity it returns
-- as a report-only finding named after the query (`.claude/docs/entity-query-language.md`
-- "Check queries"). The flag is set and cleared only by the dedicated ADMIN endpoint and by
-- the service itself when its preconditions stop holding (the row goes PRIVATE, a non-admin
-- edits the text, the row is deleted); the cap (at most 10 marked rows) is enforced by the
-- service under a table lock, not by a constraint.
ALTER TABLE entity_queries ADD COLUMN is_check BOOLEAN NOT NULL DEFAULT FALSE;

-- A check is always PUBLIC: the report is workspace-wide and every reader sees its rows, so a
-- PRIVATE query may never carry the flag. visibility has no CHECK of its own (V35), so this one
-- ties the two columns together as the last line of defence behind the service.
ALTER TABLE entity_queries ADD CONSTRAINT ck_entity_queries_check_public CHECK (NOT is_check OR visibility = 'PUBLIC');

-- The Errors report reads the active checks (`ORDER BY id LIMIT 10`) on every report.
CREATE INDEX idx_entity_queries_active_checks ON entity_queries(id) WHERE is_check AND NOT marked_as_deleted;
