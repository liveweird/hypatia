-- What a person says about one flow of data between two columns that is otherwise "to check" (`.claude/docs/catalog-model.md`
-- "Results to check"): the RESULT rightly lacks a classification that its SOURCE carries. The row is metadata of the result and
-- belongs to its database: it is written under that database's share lock, the result's row lock and the classification's share lock,
-- with a line in the history of the result (`catalog/LineageExemptions.kt`; `.claude/docs/persistence.md`). It names two columns by id,
-- so it follows a rename and outlives a link that is taken away: while nothing is to check for the flow it says nothing. It is deleted
-- by a person, with the database of its result, or with its classification. RESTRICT, as asset_links has it: an asset is never
-- deleted, and a classification is only flagged. The note is free text on the row alone: in no history line, log or agent's answer.
-- That both are columns the service judges, which a CHECK cannot see.
CREATE TABLE lineage_exemptions (
    id                BIGSERIAL PRIMARY KEY,
    to_id             BIGINT NOT NULL REFERENCES assets (id) ON DELETE RESTRICT,          -- the RESULT column
    from_id           BIGINT NOT NULL REFERENCES assets (id) ON DELETE RESTRICT,          -- the SOURCE column of the flow
    classification_id BIGINT NOT NULL REFERENCES classifications (id) ON DELETE RESTRICT,
    note              TEXT   NULL,
    created_by        BIGINT NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    created_at        BIGINT NOT NULL,
    CONSTRAINT ck_lineage_exemptions_two_columns CHECK (to_id <> from_id)
);
-- One decision for a flow. Its first column is also what finds the decisions of a database that leaves the catalog.
CREATE UNIQUE INDEX uq_lineage_exemptions_flow ON lineage_exemptions (to_id, from_id, classification_id);
-- For the deletion of a classification.
CREATE INDEX idx_lineage_exemptions_classification ON lineage_exemptions (classification_id);
