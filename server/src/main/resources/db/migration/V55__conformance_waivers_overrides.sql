-- ADR conformance, phase 4 "Waivers & reach" (2.42.0): the per-entity overrides as rows, the enforcement
-- in force stored on every open record, and the waivers Hammurabi pushes (`.claude/docs/conformance.md`).
-- V52, V53 and V54 are untouched. This one file holds the WHOLE phase and is final once it ships: the
-- waiver tables and columns are here although a later slice of the phase is the first to write them.
-- Every CHECK is named so a later phase can drop it by name (V42's and V52's lesson). Its two data
-- rewrites are the override backfill and the record backfill below.

-- 1. Overrides as rows: a DERIVED mirror of `conformance_rules.document` -> `overrides`, replaced
-- wholesale by every applied rule push. `document` stays the source of truth (a read of the rule
-- decodes it); the rows exist so that the enforcement in force for a record is one indexed join and
-- never a JSON read. The identity is stored FOLDED (`blueprint_key`, `identifier_key`) by PostgreSQL's
-- own `lower(...)` and is compared with `lower(...)` of the entity's identity, which is exactly what
-- `findByIdentity` compares (section 6.2): the push folds with `lower(?)` in SQL and the backfill
-- below with `lower`, never with Kotlin's `lowercase()` (they differ for non-ASCII, e.g. a Greek final
-- sigma), so what is stored and what is compared can never disagree. 400 bounds the key because
-- lower-casing may lengthen a character. An override naming no entity is kept: it applies
-- when an entity of that identity enters the scope. `mode` decides which block is filled, as in the
-- document. It is on `persistence.md`'s hard-delete exceptions list: a derived mirror that can always
-- be rebuilt from `document`.
CREATE TABLE conformance_overrides (
    rule_id        INTEGER      NOT NULL REFERENCES conformance_rules(id) ON DELETE RESTRICT,
    blueprint_key  VARCHAR(100) NOT NULL,
    identifier_key VARCHAR(400) NOT NULL,
    mode           VARCHAR(10)  NOT NULL,
    check_id       VARCHAR(64)  NULL,
    freshness_days INTEGER      NULL,
    cadence_days   INTEGER      NULL,
    CONSTRAINT pk_conformance_overrides PRIMARY KEY (rule_id, blueprint_key, identifier_key),
    CONSTRAINT ck_conformance_overrides_mode CHECK (
        (mode = 'MANUAL'    AND cadence_days IS NOT NULL) OR
        (mode = 'AUTOMATED' AND check_id IS NOT NULL AND freshness_days IS NOT NULL))
);
-- The jsonb cast cannot meet a NUL escape (jsonb refuses \u0000), for the reason V53 and V54 give:
-- the document is written from the same producers, `instructions` go through sanitizeMultiLine, and an
-- override's identity and `checkId` are grammar-checked. An override's `automated`/`manual` block that
-- does not apply is absent (or null), so `#>>` yields NULL for it.
INSERT INTO conformance_overrides (rule_id, blueprint_key, identifier_key, mode, check_id, freshness_days, cadence_days)
SELECT u.id, lower(o.item #>> '{entity,blueprint}'), lower(o.item #>> '{entity,identifier}'), o.item ->> 'mode',
       o.item #>> '{automated,checkId}',
       CAST(o.item #>> '{automated,freshnessDays}' AS INTEGER),
       CAST(o.item #>> '{manual,cadenceDays}' AS INTEGER)
  FROM conformance_rules u
 CROSS JOIN LATERAL jsonb_array_elements(CAST(u.document AS jsonb) -> 'overrides') AS o(item)
ON CONFLICT DO NOTHING;

-- 2. The enforcement in force for a record: the rule's own, or the override's when one names the
-- entity (`overridden`). Kept on the OPEN record by the rule push (for records already open) and by
-- the reconciler (for an entity that enters the scope, or is renamed onto an override's identity); a
-- closed record keeps what it had. NULL only on a closed record (`ck_conformance_records_open_mode`).
-- Rewriting these columns of an open record is NOT a change of history: the record's rows of
-- `conformance_results` stay append-only. Until now a re-check request could only sit on a record whose
-- mode was the rule's AUTOMATED one, so the backfill drops the request of every record an override
-- turns MANUAL, exactly what `syncRecordEnforcement` does when a mode flips. `idx_conformance_records_due` is the due-work read's driver
-- (`GET .../due?checkId=`): both predicate terms are literals in its SQL, so a generic plan can prove
-- them.
ALTER TABLE conformance_records
    ADD COLUMN mode           VARCHAR(10) NULL,
    ADD COLUMN check_id       VARCHAR(64) NULL,
    ADD COLUMN freshness_days INTEGER     NULL,
    ADD COLUMN cadence_days   INTEGER     NULL,
    ADD COLUMN overridden     BOOLEAN     NOT NULL DEFAULT FALSE;
UPDATE conformance_records r
   SET mode = x.mode, check_id = x.check_id, freshness_days = x.freshness_days,
       cadence_days = x.cadence_days, overridden = x.overridden,
       recheck_requested_at = CASE WHEN x.mode <> 'AUTOMATED' THEN NULL ELSE r.recheck_requested_at END
  FROM (SELECT r2.id,
               COALESCE(o.mode, u.mode) AS mode,
               CASE WHEN o.rule_id IS NULL THEN u.check_id       ELSE o.check_id       END AS check_id,
               CASE WHEN o.rule_id IS NULL THEN u.freshness_days ELSE o.freshness_days END AS freshness_days,
               CASE WHEN o.rule_id IS NULL THEN u.cadence_days   ELSE o.cadence_days   END AS cadence_days,
               (o.rule_id IS NOT NULL) AS overridden
          FROM conformance_records r2
          JOIN conformance_rules u ON u.id = r2.rule_id
          JOIN entities e ON e.id = r2.entity_id
          JOIN blueprints b ON b.id = e.blueprint_id
          LEFT JOIN conformance_overrides o
                 ON o.rule_id = u.id AND o.blueprint_key = lower(b.identifier) AND o.identifier_key = lower(e.identifier)
         WHERE r2.left_at IS NULL) x
 WHERE r.id = x.id;
ALTER TABLE conformance_records
    ADD CONSTRAINT ck_conformance_records_open_mode CHECK (left_at IS NOT NULL OR mode IS NOT NULL),
    ADD CONSTRAINT ck_conformance_records_mode CHECK (
        mode IS NULL
        OR (mode = 'MANUAL'    AND cadence_days IS NOT NULL)
        OR (mode = 'AUTOMATED' AND check_id IS NOT NULL AND freshness_days IS NOT NULL));
CREATE INDEX idx_conformance_records_due
    ON conformance_records(check_id) WHERE left_at IS NULL AND mode = 'AUTOMATED';

-- 3. Waivers: the LATEST set Hammurabi pushed per rule, and its revision (`waivers_revision` NULL =
-- no set was ever pushed, so a first push of any revision applies). Neither table is a business
-- entity: a push replaces the rule's set wholesale and the request, the decision and the expiry are
-- Hammurabi's history, so `conformance_waivers` hard-deletes on replace (it is on `persistence.md`'s
-- exceptions list). The identity is stored as pushed (`blueprint`, `identifier`) and folded by
-- PostgreSQL's `lower` (`*_key`, matched like the overrides'); there is at most one waiver per entity in a rule
-- (`uq_conformance_waivers_entity`), and an entity not in the scope keeps its waiver, which applies
-- when it enters. `until` is the last exempt day, a UTC calendar date in the canonical shape (the CHECK
-- guarantees it, so SQL may compare it as text against today's date, like `comply_by`). `url` is only
-- ever stored and rendered, never fetched. The id is a BIGINT identity: every applied push deletes and re-inserts the rule's whole set
-- (up to 1000 rows), so an INTEGER sequence would run out within days at the per-key rate limit.
-- `waivers_bytes` is the running total of the stored waiver text of this rule (maintained by the push
-- that replaces the set), so the 64 MiB cap over every rule is a SUM over at most `maxRules` rule rows
-- under the lock, never a scan of every waiver.
ALTER TABLE conformance_rules
    ADD COLUMN waivers_revision   BIGINT NULL,
    ADD COLUMN waivers_updated_at BIGINT NULL,
    ADD COLUMN waivers_bytes      BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_conformance_rules_waivers_bytes CHECK (waivers_bytes >= 0);
CREATE TABLE conformance_waivers (
    id             BIGINT        GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    rule_id        INTEGER       NOT NULL REFERENCES conformance_rules(id) ON DELETE RESTRICT,
    waiver_id      INTEGER       NOT NULL,
    blueprint      VARCHAR(100)  NOT NULL,
    identifier     VARCHAR(200)  NOT NULL,
    blueprint_key  VARCHAR(100)  NOT NULL,
    identifier_key VARCHAR(400)  NOT NULL,
    until          VARCHAR(10)   NOT NULL,
    reason         VARCHAR(2000) NOT NULL,
    approved_by    VARCHAR(50)   NOT NULL,
    url            VARCHAR(2000) NOT NULL,
    CONSTRAINT ck_conformance_waivers_until CHECK (until ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$')
);
CREATE UNIQUE INDEX uq_conformance_waivers_entity ON conformance_waivers(rule_id, blueprint_key, identifier_key);
CREATE INDEX idx_conformance_waivers_identity ON conformance_waivers(blueprint_key, identifier_key);
