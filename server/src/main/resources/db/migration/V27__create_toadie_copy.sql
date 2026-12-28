-- Hypatia's own copy of what it reads from Toadie (entities, their teams and their relations) and the state of the reading. All of it
-- can be read again from Toadie, so its rows are hard-deleted (persistence.md "Exceptions"). Never a row of a catalogued database,
-- never a `_user` entity and never an entity's `properties`: there is no column for them. The lengths are Toadie's own.
--
-- Locks and cost: the new tables are empty and refer to nothing that exists. The one change to a table in use is to
-- `asset_toadie_references`, at the end so that its lock is held shortest: ADD COLUMN, nullable and without a default, takes an ACCESS
-- EXCLUSIVE lock and rewrites no row; the CHECK and each CREATE INDEX then scan the table and DROP INDEX removes one, all under that
-- lock. It holds what people entered (at most 50 per asset), so this takes milliseconds.

-- One row, made here; `id` can only be 1.
CREATE TABLE toadie_status (
    id              SMALLINT    PRIMARY KEY CHECK (id = 1),
    last_success_at BIGINT      NULL,  -- when the copy was last known to be current (published, or Toadie's revision unchanged)
    last_attempt_at BIGINT      NULL,
    problem         VARCHAR(30) NULL,  -- why the last attempt failed, a code of the application's; NULL when it did not
    -- What waits for a person before anything is published again: a code of the application's, which outlives later failures.
    held_back       VARCHAR(30) NULL,
    -- TRUE: under `held_back` there is also a revision that went back, which nobody has accepted yet.
    revision_hold_covered BOOLEAN NOT NULL DEFAULT FALSE,
    revision        BIGINT      NULL CHECK (revision >= 0),  -- Toadie's ontology revision of the stored copy
    -- Which Toadie the stored copy came from: SHA-256 (hex) of its normalised base address. Ids and revisions mean nothing elsewhere.
    source_address_sha256 VARCHAR(64) NULL CHECK (source_address_sha256 ~ '^[0-9a-f]{64}$'),
    entity_count    INTEGER     NOT NULL DEFAULT 0 CHECK (entity_count >= 0),  -- entities of the copy that are still in Toadie
    -- One instance reads at a time. A claim is one UPDATE that takes the next number in `reading` and sets `claimed_until`; whoever
    -- publishes or records a failure names that number, so a reading that was overtaken changes nothing.
    reading         BIGINT      NOT NULL DEFAULT 0,
    claimed_until   BIGINT      NULL,  -- NULL: nobody is reading; a time that has passed: that reading was cut off
    next_reading_at BIGINT      NOT NULL DEFAULT 0
);
INSERT INTO toadie_status (id) VALUES (1);

-- `id` is Toadie's own: an unsigned number that it sends as decimal text. An entity that a reading no longer finds gets `gone_since`.
CREATE TABLE toadie_entities (
    id         BIGINT       PRIMARY KEY CHECK (id BETWEEN 1 AND 4294967295),
    blueprint  VARCHAR(100) NOT NULL CHECK (blueprint <> ''),
    identifier VARCHAR(200) NOT NULL CHECK (identifier <> ''),
    title      VARCHAR(200) NOT NULL,
    gone_since BIGINT       NULL
);
-- For finding an entity that is still there by its names, without case (PostgreSQL's `lower`, the fold of `asset_toadie_references`).
-- Not unique: Toadie's own database may fold less than this one and hold two names that are one here.
CREATE INDEX idx_toadie_entities_present ON toadie_entities (LOWER(blueprint), LOWER(identifier)) WHERE gone_since IS NULL;

-- A team is what Toadie's `team` names: the identifier of a `_team` entity, not its id, and it may name one that does not exist.
CREATE TABLE toadie_entity_teams (
    entity_id BIGINT       NOT NULL REFERENCES toadie_entities (id) ON DELETE CASCADE,
    team      VARCHAR(200) NOT NULL CHECK (team <> ''),
    PRIMARY KEY (entity_id, team)
);
CREATE INDEX idx_toadie_entity_teams_team ON toadie_entity_teams (team);

-- Every relation of every entity, whatever it is called. Read from the source by the primary key, from the target by the index.
CREATE TABLE toadie_relations (
    from_id  BIGINT       NOT NULL REFERENCES toadie_entities (id) ON DELETE CASCADE,
    relation VARCHAR(100) NOT NULL CHECK (relation <> ''),
    to_id    BIGINT       NOT NULL REFERENCES toadie_entities (id) ON DELETE CASCADE,
    PRIMARY KEY (from_id, relation, to_id)
);
CREATE INDEX idx_toadie_relations_to ON toadie_relations (to_id, relation);

-- A reading is written here page by page and moved into the tables above in one transaction. A row carries the number of the claim
-- that wrote it, so what an abandoned reading left is never published, and the next claim removes it. Neither table takes Toadie's
-- `_user` blueprint (in any case), so that no person's identifier stays behind after a crash.
CREATE TABLE toadie_staged_entities (
    reading    BIGINT       NOT NULL,
    id         BIGINT       NOT NULL CHECK (id BETWEEN 1 AND 4294967295),
    blueprint  VARCHAR(100) NOT NULL CHECK (blueprint <> '' AND LOWER(blueprint) <> '_user'),
    identifier VARCHAR(200) NOT NULL CHECK (identifier <> ''),
    title      VARCHAR(200) NOT NULL,
    teams      TEXT[]       NOT NULL DEFAULT '{}',
    PRIMARY KEY (reading, id)  -- one entity twice in a reading is refused
);
-- Toadie names the target of a relation by its identifier, under the blueprint that the source's blueprint says. The id is looked up
-- when the reading is published, when every entity is there.
CREATE TABLE toadie_staged_relations (
    reading           BIGINT       NOT NULL,
    from_id           BIGINT       NOT NULL,
    relation          VARCHAR(100) NOT NULL CHECK (relation <> ''),
    target_blueprint  VARCHAR(100) NOT NULL CHECK (LOWER(target_blueprint) <> '_user'),
    target_identifier VARCHAR(200) NOT NULL
);

-- Which entity a reference means, so that it follows a rename. Three states, which the CHECK holds:
--   never found:  none of the four; it is looked for by the names a person typed;
--   found:        `toadie_id`;
--   set aside:    the four `toadie_last_*`: the entity it meant, with the names and the title Hypatia knew it by. Either it cannot be
--                 told now, or the asset already refers to it. The title is empty where the copy did not have it.
-- No foreign key: an id that the copy does not have must neither stop a reading from being published nor be forgotten.
ALTER TABLE asset_toadie_references
    ADD COLUMN toadie_id BIGINT NULL,
    ADD COLUMN toadie_last_id BIGINT NULL,
    ADD COLUMN toadie_last_blueprint VARCHAR(100) NULL,
    ADD COLUMN toadie_last_identifier VARCHAR(200) NULL,
    ADD COLUMN toadie_last_title VARCHAR(200) NULL,
    ADD CONSTRAINT ck_asset_toadie_references_state CHECK (
        num_nulls(toadie_last_id, toadie_last_blueprint, toadie_last_identifier, toadie_last_title) IN (0, 4)
        AND num_nulls(toadie_id, toadie_last_id) >= 1
        AND COALESCE(toadie_id, toadie_last_id, 1) BETWEEN 1 AND 4294967295);
CREATE INDEX idx_asset_toadie_references_toadie_id ON asset_toadie_references (toadie_id) WHERE toadie_id IS NOT NULL;
-- For a lookup by the names of a set aside reference.
CREATE INDEX idx_asset_toadie_references_last_names
    ON asset_toadie_references (LOWER(toadie_last_blueprint), LOWER(toadie_last_identifier)) WHERE toadie_last_id IS NOT NULL;
-- V17 held one reference per asset, kind and names. A reference that follows its entity by id keeps the names a person typed, and
-- after a rename another entity may have them. So the typed names decide only while it was never found, the id while it is found,
-- and a set aside one is in nobody's way.
CREATE UNIQUE INDEX uq_asset_toadie_references_names
    ON asset_toadie_references (asset_id, kind, LOWER(blueprint), LOWER(identifier)) WHERE toadie_id IS NULL AND toadie_last_id IS NULL;
CREATE UNIQUE INDEX uq_asset_toadie_references_ids
    ON asset_toadie_references (asset_id, kind, toadie_id) WHERE toadie_id IS NOT NULL;
-- The dropped index was also how the references of one asset were found, and a partial one cannot do that.
CREATE INDEX idx_asset_toadie_references_asset ON asset_toadie_references (asset_id);
DROP INDEX uq_asset_toadie_references_entity;
