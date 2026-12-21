-- 2.88.0: the indexes of the History retention trim (`infra/db/EventLog.kt`) and of the foreign key action it fires.
--
-- From 2.88.0 every History write (`entity_events`, `catalog_file_events`) also removes the owner's entries beyond the newest N, in the
-- same statement as the insert. Its candidates are "this owner's rows, newest id first, skipping N" (an `OFFSET` with no `LIMIT`, so it
-- reads every row of the owner either way: in steady state about N plus the protected rows). With the owner index alone that is a read of
-- the owner's rows plus a sort of them. A composite (owner, id) index lets the read be an index-only backwards scan with no sort while the
-- visibility map is fresh; otherwise the planner may pick a bitmap scan and a sort of about N ids, which is cheap too. It also serves every
-- query the single-column indexes served, because each filters on the owner first (the paged list, the redaction walk
-- `entity_id = ? AND id > ?`, the cascade of an owner's deletion), so the single-column ones are dropped.
CREATE INDEX idx_entity_events_entity_id ON entity_events(entity_id, id);
DROP INDEX idx_entity_events_entity;
CREATE INDEX idx_catalog_file_events_file_id ON catalog_file_events(catalog_file_id, id);
DROP INDEX idx_catalog_file_events_file;

-- The foreign key action of `entity_versions.event_id` (V64: `REFERENCES entity_events(id) ON DELETE SET NULL`). Every History entry the
-- trim deletes fires `UPDATE entity_versions SET event_id = NULL WHERE event_id = <deleted id>`, and with no index on `event_id` that
-- read the whole of `entity_versions` once per deleted row. The index is partial: most versions of a trimmed entity still name their
-- entry, but a version that lost it (or a BASELINE one) holds NULL, which the action never looks for.
CREATE INDEX idx_entity_versions_event ON entity_versions(event_id) WHERE event_id IS NOT NULL;
