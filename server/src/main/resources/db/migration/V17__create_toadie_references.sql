-- What a person says ties a database, schema or table to an entity of Toadie: "the same as" it, or "used by" it. Hypatia stores the
-- address of the entity (its blueprint and identifier, always two values) and never reads Toadie. On a database, schema or table only
-- (the service refuses a column, which a CHECK cannot see). RESTRICT, as asset_links has it: the rows of a database that leaves
-- the catalog are deleted with it, and an asset is never deleted.
CREATE TABLE asset_toadie_references (
    id         BIGSERIAL    PRIMARY KEY,
    asset_id   BIGINT       NOT NULL REFERENCES assets (id) ON DELETE RESTRICT,
    kind       VARCHAR(10)  NOT NULL CHECK (kind IN ('SAME', 'USED_BY')),
    blueprint  VARCHAR(100) NOT NULL CHECK (blueprint <> ''), -- Toadie's longest blueprint identifier
    identifier VARCHAR(200) NOT NULL CHECK (identifier <> ''), -- Toadie's longest entity identifier
    note       TEXT         NULL,
    created_by BIGINT       NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    created_at BIGINT       NOT NULL
);
-- Both compare without case, as Toadie's own unique index on its entities does (LOWER(identifier), PostgreSQL's fold); what was typed is kept.
CREATE UNIQUE INDEX uq_asset_toadie_references_entity ON asset_toadie_references (asset_id, kind, LOWER(blueprint), LOWER(identifier));
-- For the lookup by entity, which the page that Toadie opens will make.
CREATE INDEX idx_asset_toadie_references_entity ON asset_toadie_references (LOWER(blueprint), LOWER(identifier));
