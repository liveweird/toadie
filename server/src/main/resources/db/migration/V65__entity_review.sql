-- 2.72.0: the entity review process (`.claude/docs/persistence.md` "V65: entity review"). Every entity carries WHEN it was last
-- reviewed and BY WHOM: a review is a create, a change of a stored field (a PUT, an import, a source sync), a decision to keep the
-- Toadie version of a source sync, or an explicit "mark as reviewed". Status (current / due / overdue) is never stored: it is
-- computed from `last_reviewed_at` against the thresholds below at read time.
--
-- `last_reviewed_at` is epoch millis, 0 = never (the V37 `last_synced_at` idiom). `last_reviewed_by` is nullable so a row written
-- without it (a direct INSERT of a test fixture) still reads as "never reviewed", which is overdue under any policy. The reviewer is
-- the acting user of the writing request, a service account for an MCP write (users soft-delete, so RESTRICT is a backstop).
ALTER TABLE entities
    ADD COLUMN last_reviewed_at BIGINT  NOT NULL DEFAULT 0,
    ADD COLUMN last_reviewed_by INTEGER REFERENCES users(id) ON DELETE RESTRICT;

CREATE INDEX idx_entities_last_reviewed_by ON entities(last_reviewed_by);

-- Backfill, first pass: the newest history event that would count as a review today supplies the date and the actor. CREATED counts,
-- an UPDATED does not when it is a bulk change, a cascade rewrite of a referrer or a change of the source reference alone, and a
-- SYNCED counts when it carries a change or keeps the Toadie version (a sync that matched the stored entity does not). The params
-- are matched as text, never cast to jsonb: a stored value may hold an escape that jsonb refuses. The compact encoding escapes every
-- quote inside a value, so these patterns can only match real keys and values.
UPDATE entities e
   SET last_reviewed_at = q.created_at, last_reviewed_by = q.user_id
  FROM (SELECT DISTINCT ON (ev.entity_id) ev.entity_id, ev.created_at, ev.user_id
          FROM entity_events ev
         WHERE ev.event_type = 'CREATED'
            OR (ev.event_type = 'UPDATED'
                AND ev.params NOT LIKE '%"origin":"bulk"%'
                AND ev.params NOT LIKE '%"origin":"cascade"%'
                AND ev.params NOT LIKE '%"changed":"sourceUrl"%')
            OR (ev.event_type = 'SYNCED'
                AND (ev.params LIKE '%"origin":"sync-kept-local"%'
                     OR (ev.params LIKE '%"changed":"%' AND ev.params NOT LIKE '%"changed":"sourceUrl"%')))
         ORDER BY ev.entity_id, ev.created_at DESC, ev.id DESC) q
 WHERE q.entity_id = e.id;

-- Backfill, second pass: an entity with no qualifying event (older than V51, which has no events) counts from its creation.
UPDATE entities SET last_reviewed_at = created_at, last_reviewed_by = created_by WHERE last_reviewed_at = 0;

-- The review thresholds: after `should_review_after_days` an entity is due, after `must_review_after_days` it is overdue. One global
-- row, UPDATEd in place by an administrator (the V39 `ontology_revision` exception class: a settings row, not a business entity,
-- with nothing to soft-delete). A change of it moves no entity and no ontology revision, because status is computed per request.
CREATE TABLE entity_review_policy (
    id                       SMALLINT PRIMARY KEY CHECK (id = 1),
    should_review_after_days INTEGER  NOT NULL,
    must_review_after_days   INTEGER  NOT NULL,
    updated_at               BIGINT   NOT NULL,
    updated_by               INTEGER  REFERENCES users(id) ON DELETE RESTRICT,
    CONSTRAINT ck_entity_review_policy_days CHECK (
        should_review_after_days >= 1
        AND must_review_after_days > should_review_after_days
        AND must_review_after_days <= 3650
    )
);

INSERT INTO entity_review_policy (id, should_review_after_days, must_review_after_days, updated_at, updated_by)
VALUES (1, 90, 180, 0, NULL);
