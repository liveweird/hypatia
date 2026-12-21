-- An agent may suggest the owner of a database, schema or table: the suggestion kind OWNER, one fact per asset (subject 'owner'),
-- action SET (owner_id names the owner suggested) or CLEAR (owner_id is NULL: take the asset's own owner away). `kind` and `action`
-- have no CHECK (V11), so no value is added to a list; only the owner has to be stored, and the two rules below.
--
-- Locks and cost: ADD COLUMN takes an ACCESS EXCLUSIVE lock on `suggestions` and, for the foreign key, a SHARE ROW EXCLUSIVE lock on
-- `owners` (the referenced table, written only when an administrator edits the list); each ADD CONSTRAINT ... CHECK takes an ACCESS
-- EXCLUSIVE lock on `suggestions` and scans it once. Both tables are small (the queue of a person's reviews, at most a few thousand rows per key; at most 500 owners),
-- so the whole migration takes milliseconds. No row is rewritten: the new column is nullable with no default, and every existing row,
-- of every kind, has NULL in it and satisfies both rules.
--
-- owners are soft-deleted, so RESTRICT never fires: a suggestion for a deleted owner stays and reads as OWNER_GONE (it cannot be
-- approved). The identity of the owner the asset had when the suggestion was made is kept in `base_hash` as md5 of its id (md5 of the
-- empty text for "had none"; NULL stays "no base recorded" and counts as changed), so a renamed key does not make a suggestion stale.
ALTER TABLE suggestions
    ADD COLUMN owner_id BIGINT NULL REFERENCES owners (id) ON DELETE RESTRICT;  -- the owner suggested, for kind OWNER and action SET

-- Only an OWNER suggestion carries an owner, and an OWNER suggestion carries one exactly when it sets (CLEAR takes the asset's own owner away).
ALTER TABLE suggestions
    ADD CONSTRAINT ck_suggestions_owner_only_for_owner CHECK (owner_id IS NULL OR kind = 'OWNER'),
    ADD CONSTRAINT ck_suggestions_owner_sets_one CHECK (kind <> 'OWNER' OR (action = 'SET') = (owner_id IS NOT NULL));
