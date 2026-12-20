-- 2.82.0: "who points at this entity", answered by an index (`.claude/docs/persistence.md` "V66: entity relation targets").
--
-- entity_relation_targets(document) is the set of identifiers the relations of a stored entity name: every string (or string entry of
-- an array) under `relations`, whatever relation it belongs to. It is the key of a SUPERSET question: a reader asks for the entities
-- whose set overlaps the wanted identifiers and decides exactly, relation by relation, from the rows it gets back. So the set may hold
-- too much but must never miss an identifier:
--   * a value that cannot be an entity identifier (empty, or longer than the 200 characters of entities.identifier) is left out, which
--     also keeps every key below the size a GIN index accepts;
--   * a document jsonb refuses (an escaped NUL or unpaired surrogate, a number out of range, nesting too deep) answers the empty string,
--     which no identifier is and every reader asks for as well. A save never fails because of this index.
-- IMMUTABLE holds: the answer depends on the text alone. WHEN OTHERS does not catch a cancelled statement.
CREATE FUNCTION entity_relation_targets(document TEXT) RETURNS TEXT[]
    LANGUAGE plpgsql IMMUTABLE STRICT AS $$
BEGIN
    RETURN ARRAY(
        SELECT DISTINCT target
          FROM (SELECT value #>> '{}' AS target
                  FROM jsonb_path_query(CAST(document AS jsonb), 'lax $.relations.*[*] ? (@.type() == "string")') AS value) named
         WHERE char_length(target) BETWEEN 1 AND 200);
EXCEPTION WHEN OTHERS THEN
    RETURN ARRAY[''];
END
$$;

-- fastupdate off: a probe never walks a list of pending entries, so its time does not depend on when the table was last vacuumed.
CREATE INDEX idx_entities_relation_targets ON entities USING gin (entity_relation_targets(document))
    WITH (fastupdate = off) WHERE NOT marked_as_deleted;
