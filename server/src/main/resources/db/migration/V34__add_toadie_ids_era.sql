-- The era of the ids in the copy of Toadie: one more with every accepted reading, since another Toadie, or a restored one, may give an
-- id of before to another entity. A waiting suggestion keeps the id of its entity with the era it took it in (V33).
--
-- A migration of its own and not part of V33: that one holds an ACCESS EXCLUSIVE lock on `suggestions` to its commit, and asking for
-- one on `toadie_status` in the same transaction can deadlock with a server of before that is still running.
--
-- Locks and cost: ADD COLUMN with a constant default on a table of one row: an ACCESS EXCLUSIVE lock and no rewrite.
ALTER TABLE toadie_status
    ADD COLUMN ids_era INTEGER NOT NULL DEFAULT 1;
