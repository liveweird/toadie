-- 2.46.0. One index, no data change.
--
-- The conformance history reads (`GET /api/v1/entities/{id}/conformance/{key}/attestations` and `.../results`) follow an
-- entity's IDENTITY: besides the live entity's own records they read the records of SOFT-DELETED entities that held the same
-- identity (the same blueprint row and `LOWER(identifier)`, the comparison V28's active-row unique index enforces), so the reviews
-- and runner results of a deleted-and-re-created entity are not lost. Every earlier index of `entities` over the identity covers
-- ACTIVE rows only (`uq_entities_blueprint_identifier_active`); the deleted rows are the bulk of the table's history and have none,
-- so without this one the twin lookup would scan the blueprint's rows once per history read.
CREATE INDEX idx_entities_deleted_identity
    ON entities(blueprint_id, LOWER(identifier)) WHERE marked_as_deleted;
