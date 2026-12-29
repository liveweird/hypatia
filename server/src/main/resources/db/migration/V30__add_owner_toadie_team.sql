-- An owner may be tied to a team of Toadie (`.claude/docs/catalog-model.md` "Owners"): to the `_team` entity, by Toadie's own id, so
-- that a renamed team is still that team. Three states, which the CHECK holds:
--   untied:     none of the four;
--   tied:       `toadie_team_id`;
--   set aside:  the three `toadie_team_last_*`: the team it meant, with the identifier and the title Hypatia knew it by. The title is
--               empty where the copy did not have it.
-- No foreign key, for the reason V27 gives at `asset_toadie_references.toadie_id`: an id that the copy does not have must neither stop
-- a reading from being published nor be forgotten. One team is one owner's among those that are not deleted; a set aside tie is in
-- nobody's way.
--
-- Locks and cost: ADD COLUMN, nullable and without a default, takes an ACCESS EXCLUSIVE lock on `owners` and rewrites no row; the
-- CHECK and the CREATE INDEX then read the table under it. It holds at most 500 owners that are not deleted, so this takes
-- milliseconds.
ALTER TABLE owners
    ADD COLUMN toadie_team_id BIGINT NULL,
    ADD COLUMN toadie_team_last_id BIGINT NULL,
    ADD COLUMN toadie_team_last_identifier VARCHAR(200) NULL,
    ADD COLUMN toadie_team_last_title VARCHAR(200) NULL,
    ADD CONSTRAINT ck_owners_toadie_team CHECK (
        num_nulls(toadie_team_last_id, toadie_team_last_identifier, toadie_team_last_title) IN (0, 3)
        AND num_nulls(toadie_team_id, toadie_team_last_id) >= 1
        AND COALESCE(toadie_team_id, toadie_team_last_id, 1) BETWEEN 1 AND 4294967295);
CREATE UNIQUE INDEX uq_owners_toadie_team ON owners (toadie_team_id)
    WHERE toadie_team_id IS NOT NULL AND NOT marked_as_deleted;
