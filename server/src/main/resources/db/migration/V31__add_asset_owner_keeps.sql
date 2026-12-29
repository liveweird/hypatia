-- A person's answer "keep ours" to the question which owner an asset has: the one set by hand on it, or another one that a team of
-- Toadie gives it (`.claude/docs/catalog-model.md` "Owners to decide"). The row is metadata of the asset: it is written under the
-- share lock of its database, the asset's row lock and the share locks of the two owners (`catalog/OwnerQuestions.kt`;
-- `.claude/docs/persistence.md`). One row per asset, a new answer replaces it. It names the two owners that the person chose between,
-- so it speaks only while the asset still has `owner_id` by hand and Toadie still gives it `toadie_owner_id`. It is deleted when the
-- hand-set owner of the asset changes, when `toadie_owner_id` is deleted, and with the database of the asset. RESTRICT, as
-- asset_links has it: an asset is never deleted and an owner is only flagged.
--
-- Locks and cost: CREATE TABLE with foreign keys takes a SHARE ROW EXCLUSIVE lock on `assets`, `owners` and `users` for the moment
-- it takes to make an empty table: writers of those wait, readers do not, and no row is read or rewritten.
CREATE TABLE asset_owner_keeps (
    asset_id        BIGINT NOT NULL PRIMARY KEY REFERENCES assets (id) ON DELETE RESTRICT,
    owner_id        BIGINT NOT NULL REFERENCES owners (id) ON DELETE RESTRICT, -- the hand-set owner that was kept
    toadie_owner_id BIGINT NOT NULL REFERENCES owners (id) ON DELETE RESTRICT, -- the one Toadie gave when it was
    created_by      BIGINT NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    created_at      BIGINT NOT NULL,
    CONSTRAINT ck_asset_owner_keeps_two_owners CHECK (owner_id <> toadie_owner_id)
);
-- For the deletion of an owner that Toadie gave.
CREATE INDEX idx_asset_owner_keeps_toadie_owner ON asset_owner_keeps (toadie_owner_id);
