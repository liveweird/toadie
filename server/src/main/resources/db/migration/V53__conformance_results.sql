-- ADR conformance, phase 2 (2.40.0): the results of a record and the manual-review cadence
-- (`.claude/docs/conformance.md`). Nothing here rewrites a conformance_records row.
--
-- `conformance_results` is the append-only evidence of who judged what and when: one row per
-- attestation now, one per runner result in the next phase. It is never updated and never deleted,
-- has no `marked_as_deleted` and no retention, and stays with its record after the record closes
-- (the `entity_events` class: it IS the history; `persistence.md` exceptions list). Both foreign
-- keys are RESTRICT, so neither a record nor a user can disappear under a result.
--   `source`   ATTESTATION (a person, this phase) | RUNNER (a later phase). No CHECK: the Kotlin
--              constant is the whitelist, so the next phase adds a value without a constraint swap.
--   `verdict`  PASS | FAIL now (ERROR joins with the runner). No CHECK, for the same reason.
--   `note`     the attester's free text now; a runner's message in the next phase.
--   `reporter_name` is a SNAPSHOT (users.name, at most 50, or a runner client name, at most 100):
--              the answer shows the name as it was when the result was written.
-- The runner-only members (`check_id`, `run_id`, the unique (run_id, record_id)) arrive with the
-- migration that needs them; nullable columns and a partial index are cheap to add later.
CREATE TABLE conformance_results (
    id            SERIAL        PRIMARY KEY,
    record_id     INTEGER       NOT NULL REFERENCES conformance_records(id) ON DELETE RESTRICT,
    source        VARCHAR(12)   NOT NULL,
    verdict       VARCHAR(10)   NOT NULL,
    checked_at    BIGINT        NOT NULL,
    evidence_url  VARCHAR(2000) NULL,
    note          VARCHAR(2000) NULL,
    reporter_id   BIGINT        NOT NULL REFERENCES users(id) ON DELETE RESTRICT,
    reporter_name VARCHAR(100)  NOT NULL,
    created_at    BIGINT        NOT NULL
);
-- The "newest result of a record from one source" read: (record, source), newest first, id as the
-- tiebreaker for two results of the same millisecond.
CREATE INDEX idx_conformance_results_record
    ON conformance_results(record_id, source, checked_at DESC, id DESC);

-- A manual rule's review cadence, kept beside `document` like `mode` and `comply_by` (the reads
-- need it without decoding the document). The backfill reads it out of the stored document of every
-- MANUAL row: a same-revision resync never rewrites a row, so a P1 database would otherwise hold
-- MANUAL rules without a cadence. The jsonb cast cannot meet a NUL escape (jsonb refuses \u0000):
-- `instructions` go through sanitizeMultiLine, which rejects control characters; `checkId`, an
-- override's identity and `complyBy` are grammar-checked; and `scope.query` is written raw into
-- `scope_query TEXT` in the same INSERT, so PostgreSQL refuses a NUL there (22021) before any such
-- document can be stored.
ALTER TABLE conformance_rules ADD COLUMN cadence_days INTEGER NULL;
UPDATE conformance_rules
   SET cadence_days = CAST(CAST(document AS jsonb) #>> '{enforcement,manual,cadenceDays}' AS INTEGER)
 WHERE mode = 'MANUAL';
-- Named so a later phase can drop it by name. An AUTOMATED rule keeps NULL.
ALTER TABLE conformance_rules ADD CONSTRAINT ck_conformance_rules_manual_cadence
    CHECK (mode <> 'MANUAL' OR cadence_days IS NOT NULL);
