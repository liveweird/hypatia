-- An agent may suggest a reference to Toadie on a database, schema or table: the suggestion kind REFERENCE, action ADD (the asset is
-- the entity these names mean, or is used by it) or REMOVE (take away the reference `reference_id`). The note of the reference is
-- `text_value`. `kind` and `action` have no CHECK (V11), so no value is added to a list, and `toadie_kind` has none either: the code
-- judges the names of a suggestion. New are only the names, the reference and the two rules below.
--
-- `base_hash` of an ADD is md5 of Toadie's id of the entity the names meant when this was suggested (md5 of the empty text when they
-- meant none), so that names which mean another entity by the time a person looks can be told. A REMOVE has none: it names the reference.
--
-- Locks and cost: ADD COLUMN and ADD CONSTRAINT ... CHECK take an ACCESS EXCLUSIVE lock on `suggestions`, and the second statement
-- scans the table once. No other table is locked: there is no foreign key. At most 2,000 suggestions wait per key; those that were
-- decided are kept, so the table grows with what people have reviewed, and the scan reads it once without its long texts. No row is
-- rewritten: the new columns are nullable with no default, and every existing row, of every kind, has NULL in them and satisfies both
-- rules.
--
-- No index: a suggestion is looked up by its asset and fact (V11), and a reference by its own primary key.
ALTER TABLE suggestions
    ADD COLUMN toadie_kind       VARCHAR(10)  NULL,  -- SAME | USED_BY, as asset_toadie_references.kind
    ADD COLUMN toadie_blueprint  VARCHAR(100) NULL,  -- these two name the entity: for ADD as the agent wrote them,
    ADD COLUMN toadie_identifier VARCHAR(200) NULL,  -- for REMOVE as the reference read when this was suggested
    ADD COLUMN reference_id      BIGINT       NULL;  -- the reference to remove; no foreign key, references are deleted for good

-- Only a REFERENCE suggestion carries any of the four, and it always names the entity; it carries a reference exactly when it removes one.
ALTER TABLE suggestions
    ADD CONSTRAINT ck_suggestions_reference_only CHECK (
        kind = 'REFERENCE'
        OR (toadie_kind IS NULL AND toadie_blueprint IS NULL AND toadie_identifier IS NULL AND reference_id IS NULL)
    ),
    ADD CONSTRAINT ck_suggestions_reference_shape CHECK (
        kind <> 'REFERENCE'
        OR (
            toadie_kind IS NOT NULL AND toadie_blueprint IS NOT NULL AND toadie_identifier IS NOT NULL
            AND (action = 'REMOVE') = (reference_id IS NOT NULL)
        )
    );
