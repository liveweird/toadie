-- 2.64.0: the review record of a source location (`.claude/docs/port-data-model.md` "Source locations", `persistence.md` "V63").
-- A location is DERIVED (the distinct `entities.source_url` among the active entities, no table), so "this file was reconciled
-- with the entities at time T, at repository revision R" has no per-entity home: an import writes only the rows that change,
-- and stamping a revision on every entity would force a write and a history event per entity. One small bookkeeping row per
-- location holds it. `source_key` is the lowercase hex SHA-256 of the exact `source_url` (UTF-8), the location's identity in
-- every URL; `reviewed_revision` is NULL when the repository revision was not known. No soft delete: it is a latest-wins
-- bookkeeping record, upserted by `PUT /api/v1/entity-sources/{key}/review`; an orphan row (its last entity gone) is harmless,
-- since the Source locations list reads from the entities' side.
CREATE TABLE entity_sources (
    source_key        CHAR(64)      PRIMARY KEY,
    source_url        VARCHAR(2048) NOT NULL,
    reviewed_at       BIGINT        NOT NULL,
    reviewed_revision VARCHAR(64)
);
