-- ADR conformance, phase 3 (2.41.0): automated results. The runner's identity members on a result,
-- the check id and freshness window of an AUTOMATED rule as columns, a re-check request on a record,
-- and the index of entity repositories that a result reported by repository is resolved against
-- (`.claude/docs/conformance.md`). V52 and V53 are untouched; this file adds nullable columns, CHECK
-- constraints, one partial unique index, three partial indexes, one plain index and one table, and its
-- one data rewrite is the rule backfill below.
--
-- `conformance_results` stays append-only (V53). A RUNNER row carries what a person's attestation
-- does not:
--   `check_id`  the check that produced it (`^[a-z0-9][a-z0-9._-]{0,63}$`, so 64 is the bound).
--   `run_id`    the runner's own id for one run (1..128 printable ASCII, no whitespace), the retry key.
-- Both are NULL on every ATTESTATION and on every row written before this file; the CHECK keeps them
-- together. The `note` of a RUNNER row is the runner's message and `reporter_name` the SNAPSHOT of
-- the reporting client's name (up to 100, which is why V53 sized it so); `reporter_id` is the key's
-- service account.
--   `uq_conformance_results_run` is what makes a retry safe: one row per (reporter, run, record), so
--   the same key retrying a run stores it once, another key reusing the run id is not suppressed, and
--   a record that was re-opened after the entity re-entered the scope is a different record. It is a
--   partial index: an attestation has no run id.
--   The two `idx_conformance_results_runner_*` indexes serve the "newest result of a record for one
--   check" read of the status, once for the newest PASS/FAIL and once for the newest ERROR, so that a
--   flood of ERROR results (a `report` key is the least trusted credential) can never make the read
--   walk past them: each probe is an index-ordered top-1. Their predicates are written as literals in
--   the SQL text of the read (a bound parameter cannot prove a partial index's predicate); the Kotlin
--   constants and these literals must stay equal (`ConformanceLatestHeadTest` pins the plan).
ALTER TABLE conformance_results
    ADD COLUMN check_id VARCHAR(64)  NULL,
    ADD COLUMN run_id   VARCHAR(128) NULL,
    ADD CONSTRAINT ck_conformance_results_runner_members
        CHECK ((check_id IS NULL) = (run_id IS NULL));
CREATE UNIQUE INDEX uq_conformance_results_run
    ON conformance_results(reporter_id, run_id, record_id) WHERE run_id IS NOT NULL;
CREATE INDEX idx_conformance_results_runner_decisive
    ON conformance_results(record_id, check_id, checked_at DESC, id DESC)
    WHERE source = 'RUNNER' AND verdict IN ('PASS', 'FAIL');
CREATE INDEX idx_conformance_results_runner_error
    ON conformance_results(record_id, check_id, checked_at DESC, id DESC)
    WHERE source = 'RUNNER' AND verdict = 'ERROR';

-- An AUTOMATED rule's check id and freshness window, kept beside `document` like `mode`, `comply_by`
-- and V53's `cadence_days`: the status derivation and the runner's due-work read need them without
-- decoding the document. The backfill reads them out of the stored document of every AUTOMATED row,
-- because a same-revision resync never rewrites a row and a database holding earlier rules would
-- otherwise have AUTOMATED rules without them. The jsonb cast cannot meet a NUL escape (jsonb refuses
-- \u0000) for the reason V53 gives: `instructions` go through sanitizeMultiLine, which rejects control
-- characters, `checkId`, an override's identity and `complyBy` are grammar-checked, and
-- `scope.query` is written raw into `scope_query TEXT` in the same INSERT, so PostgreSQL refuses a
-- NUL there (22021) before any such document can be stored. A MANUAL rule keeps NULL in both.
ALTER TABLE conformance_rules
    ADD COLUMN check_id       VARCHAR(64) NULL,
    ADD COLUMN freshness_days INTEGER     NULL;
UPDATE conformance_rules
   SET check_id       = CAST(document AS jsonb) #>> '{enforcement,automated,checkId}',
       freshness_days = CAST(CAST(document AS jsonb) #>> '{enforcement,automated,freshnessDays}' AS INTEGER)
 WHERE mode = 'AUTOMATED';
-- Named so a later phase can drop it by name. A MANUAL rule keeps NULL.
ALTER TABLE conformance_rules ADD CONSTRAINT ck_conformance_rules_automated_check
    CHECK (mode <> 'AUTOMATED' OR (check_id IS NOT NULL AND freshness_days IS NOT NULL));
CREATE INDEX idx_conformance_rules_check ON conformance_rules(check_id) WHERE check_id IS NOT NULL;

-- A pending re-check request (epoch millis; NULL = none). It is cleared by an accepted PASS or FAIL
-- reported at or after it, never by an ERROR. No row is rewritten.
ALTER TABLE conformance_records ADD COLUMN recheck_requested_at BIGINT NULL;

-- The repository index: entity -> its normalised repository address, so that a result reported by
-- repository is resolved with an indexed lookup and the due-work read never touches an entity
-- document. It is a DERIVED table, not a business entity: the reconciler keeps it equal to the
-- entities' configured string property as of its last cycle (`CONFORMANCE_REPOSITORY_PROPERTY`),
-- replacing rows that changed and deleting those whose entity left, and a row dies with its entity
-- (CASCADE). It is on `persistence.md`'s hard-delete exceptions list with that justification. The
-- value is entity content and not unique: two entities may share a repository, which is what an
-- ambiguous report is.
CREATE TABLE conformance_repositories (
    entity_id  INTEGER      PRIMARY KEY REFERENCES entities(id) ON DELETE CASCADE,
    repository VARCHAR(500) NOT NULL
);
CREATE INDEX idx_conformance_repositories_repository ON conformance_repositories(repository);
