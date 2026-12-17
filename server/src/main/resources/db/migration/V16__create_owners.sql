-- The ADMIN-curated list of owners: the team that answers for a database, schema or table. It informs and never limits who may edit.
CREATE TABLE owners (
    id                BIGSERIAL    PRIMARY KEY,
    key               VARCHAR(63)  NOT NULL, -- the stable handle, as a classification's
    name              VARCHAR(100) NOT NULL,
    contact           VARCHAR(200) NULL,     -- one line: a mailbox or a channel
    description       TEXT         NULL,
    marked_as_deleted BOOLEAN      NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX uq_owners_key_active ON owners (key) WHERE NOT marked_as_deleted;
CREATE UNIQUE INDEX uq_owners_name_active ON owners (LOWER(name)) WHERE NOT marked_as_deleted;

-- At most one owner of its own on a database, schema or table; a column has none. RESTRICT: an owner in use is not deleted.
ALTER TABLE assets
    ADD COLUMN owner_id BIGINT NULL REFERENCES owners (id) ON DELETE RESTRICT,
    ADD CONSTRAINT ck_assets_owner_not_column CHECK (kind <> 'COLUMN' OR owner_id IS NULL);
CREATE INDEX idx_assets_owner ON assets (owner_id) WHERE owner_id IS NOT NULL;
