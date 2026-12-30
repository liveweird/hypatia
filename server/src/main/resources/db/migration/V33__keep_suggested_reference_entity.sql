-- A waiting suggestion to add a reference to Toadie keeps the entity its names meant, so that it goes on meaning that entity through a
-- rename: `toadie_id` is the entity and `toadie_ids_era` says of which ids it is one. An id counts only while the era is the copy's
-- own (`toadie_status.ids_era`, V34, one more with every accepted reading): another Toadie, or a restored one, may give an id of before to
-- another entity. A row has both or neither, and only a suggestion to add a reference has them. No foreign key: an entity that is gone
-- is pruned from the copy. Nothing is filled in: a suggestion that already waits has neither and goes on being judged by its names.
--
-- Locks and cost: ADD COLUMN and ADD CONSTRAINT ... CHECK take an ACCESS EXCLUSIVE lock on `suggestions`, and the second statement
-- scans the table once, reading no long text; no row is rewritten, since the new columns are nullable with no default, and every
-- existing row has NULL in both. Nothing here touches another table: see V34.
--
-- The index is for what a person said no to: it is looked for by the asset and the fact (V11) or, for a row with an entity, by the asset
-- and that entity, and without it the second of those would read every decided row. CREATE INDEX reads the table once under the lock
-- that is already held; no row of before has an entity, so the index starts empty.
ALTER TABLE suggestions
    ADD COLUMN toadie_id      BIGINT  NULL,  -- as toadie_entities.id
    ADD COLUMN toadie_ids_era INTEGER NULL;

ALTER TABLE suggestions
    ADD CONSTRAINT ck_suggestions_reference_entity CHECK (
        (toadie_id IS NULL AND toadie_ids_era IS NULL)
        OR (toadie_id IS NOT NULL AND toadie_ids_era IS NOT NULL AND kind = 'REFERENCE' AND action = 'ADD')
    );

CREATE INDEX idx_suggestions_entity ON suggestions (asset_id, toadie_id) WHERE toadie_id IS NOT NULL;
