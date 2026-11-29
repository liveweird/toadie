-- ADR conformance, phase 1 (2.39.0): the mirror of Hammurabi's rules and the membership history of
-- the entities in each rule's scope (`.claude/docs/conformance.md`). Two integration key scopes join
-- read/write: `rules` (Hammurabi pushes and reads rules) and `report` (a runner reports results, a
-- later phase). V42's `ck_integration_clients_write_needs_service_user` already demands a service
-- user for every scope other than read, so it covers both new values unchanged. The constraint
-- name below is PostgreSQL's auto-generated one for V42's inline column CHECK, verified against a
-- real server. No existing row is rewritten.
ALTER TABLE integration_clients DROP CONSTRAINT integration_clients_scope_check;
ALTER TABLE integration_clients ADD CONSTRAINT integration_clients_scope_check
    CHECK (scope IN ('read', 'write', 'rules', 'report'));

-- The mirror: one row per Hammurabi rule key, last-writer-wins on `revision`. Hammurabi's soft
-- delete arrives as `deleted` (with status WITHDRAWN), so this table never soft-deletes or
-- hard-deletes (persistence.md exceptions list). `document` is the whole pushed rule as JSON text
-- (scope, enforcement, overrides); the other columns are the ones read without decoding it.
-- `scope_health`/`undetermined_count`/`last_reconciled_at` are written by the reconciler.
CREATE TABLE conformance_rules (
    id                 SERIAL        PRIMARY KEY,
    key                VARCHAR(40)   NOT NULL,
    adr_id             BIGINT        NOT NULL,
    revision           BIGINT        NOT NULL,
    name               VARCHAR(300)  NOT NULL,
    status             VARCHAR(32)   NOT NULL,
    deleted            BOOLEAN       NOT NULL DEFAULT FALSE,
    url                VARCHAR(2048) NOT NULL,
    superseded_by      VARCHAR(40)   NULL,
    scope_query        TEXT          NOT NULL,
    mode               VARCHAR(10)   NOT NULL,
    comply_by          VARCHAR(10)   NULL,
    document           TEXT          NOT NULL,
    scope_health       VARCHAR(30)   NULL,
    undetermined_count INTEGER       NOT NULL DEFAULT 0,
    last_reconciled_at BIGINT        NULL,
    pushed_by          BIGINT        NOT NULL REFERENCES users(id) ON DELETE RESTRICT,
    created_at         BIGINT        NOT NULL,
    updated_at         BIGINT        NOT NULL
);
CREATE UNIQUE INDEX uq_conformance_rules_key ON conformance_rules(key);

-- Membership history: a row opens when an entity enters a rule's scope and is closed by `left_at`
-- when it leaves (or the rule stops being ACTIVE); a re-entry is a NEW row. Never deleted
-- (persistence.md exceptions list). `team` is the entity's effective team list as JSON text.
CREATE TABLE conformance_records (
    id         SERIAL  PRIMARY KEY,
    rule_id    INTEGER NOT NULL REFERENCES conformance_rules(id) ON DELETE RESTRICT,
    entity_id  INTEGER NOT NULL REFERENCES entities(id) ON DELETE RESTRICT,
    entered_at BIGINT  NOT NULL,
    left_at    BIGINT  NULL,
    team       TEXT    NOT NULL DEFAULT '[]'
);
CREATE UNIQUE INDEX uq_conformance_records_open
    ON conformance_records(rule_id, entity_id) WHERE left_at IS NULL;
CREATE INDEX idx_conformance_records_entity_open
    ON conformance_records(entity_id) WHERE left_at IS NULL;
