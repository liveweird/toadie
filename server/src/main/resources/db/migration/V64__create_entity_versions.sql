-- 2.70.0: entity versions — the whole stored state of an entity as it stood after each write that changed it, kept so two
-- recent states of one entity can be compared field by field (`.claude/docs/persistence.md` "V64: entity versions"). History
-- (`entity_events`, V51) stays the immutable, structural record of WHAT changed; a version is the full copy, bounded.
--
-- One row per (entity, version number). The number is per entity, starts at 1, is never renumbered and never reused (the newest
-- version of an active entity is never removed, so MAX + 1 cannot hand a number out twice; the primary key is the backstop).
-- The content columns are a byte copy of the entity's own columns (identifier, title, icon, team, document), written by one
-- INSERT ... SELECT from the row just written, in the SAME transaction as that write, so the newest version always equals the
-- stored row AS JSON VALUES (a PUT that only reorders the keys of an object stores no version, so the row's own text may then
-- differ from the newest version's in key order). `source_url` (envelope row state, never part of the document) and computed
-- values are NOT stored. TEXT, not JSONB: the repo stores JSON as TEXT, and jsonb refuses documents `entities.document`
-- accepts (\u0000, lone surrogates).
--
-- `event_id` links the version to the History entry of the same write; NULL for the BASELINE below and for a change History
-- does not list: a pure reorder of a list of scalars, or an empty list replacing an absent value on a declared property (or
-- the reverse). `changed_fields` counts the stored fields the write changed, computed when it was written (NULL = a first
-- recorded state: a creation, or the BASELINE). `origin` is not constrained here: the Kotlin EntityVersionOrigin enum is the
-- whitelist (the V12/V18/V20/V23/V51 idiom).
--
-- A hard-delete table (justification in persistence.md's exceptions list): rows are bulky copies kept to compare recent states
-- of an ACTIVE entity. They go in three places, all by design: the retention window inside each write (the newest
-- ENTITY_VERSIONS_KEPT numbers stay, default 50), an ADMIN's permanent deletion of one old version, and the entity's own
-- deletion. The CASCADE below is vestigial (entities soft-delete), as in V51. No index beyond the primary key: it serves the
-- timeline, one version, MAX(version), the prune range and the delete.
--
-- The BASELINE seeds version 1 of every ACTIVE entity with its state at upgrade day: origin BASELINE, no actor, no event, one
-- identical time (the migration instant). It is a single INSERT ... SELECT and rewrites no existing row. Soft-deleted entities
-- get none. Earlier changes stay in History as text, because exact old versions cannot be rebuilt.
CREATE TABLE entity_versions (
    entity_id      INTEGER      NOT NULL REFERENCES entities(id) ON DELETE CASCADE,
    version        INTEGER      NOT NULL,
    event_id       INTEGER      NULL REFERENCES entity_events(id) ON DELETE SET NULL,
    created_by     INTEGER      NULL REFERENCES users(id) ON DELETE RESTRICT,
    created_at     BIGINT       NOT NULL,
    origin         VARCHAR(20)  NOT NULL,
    changed_fields INTEGER      NULL,
    identifier     VARCHAR(200) NOT NULL,
    title          VARCHAR(200) NOT NULL,
    icon           VARCHAR(100) NULL,
    team           TEXT         NULL,
    document       TEXT         NOT NULL,
    CONSTRAINT pk_entity_versions PRIMARY KEY (entity_id, version),
    CONSTRAINT ck_entity_versions_version CHECK (version >= 1),
    CONSTRAINT ck_entity_versions_changed_fields CHECK (changed_fields IS NULL OR changed_fields >= 1),
    CONSTRAINT ck_entity_versions_baseline_actor CHECK ((origin = 'BASELINE') = (created_by IS NULL))
);

INSERT INTO entity_versions (entity_id, version, event_id, created_by, created_at, origin, changed_fields,
                             identifier, title, icon, team, document)
SELECT id, 1, NULL, NULL, (EXTRACT(EPOCH FROM now()) * 1000)::BIGINT, 'BASELINE', NULL,
       identifier, title, icon, team, document
  FROM entities
 WHERE NOT marked_as_deleted;
