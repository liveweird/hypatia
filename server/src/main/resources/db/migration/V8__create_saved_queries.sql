-- Named catalog queries. PRIVATE ones are visible only to their creator; PUBLIC ones to every authenticated user, but stay
-- creator-only mutable.
CREATE TABLE saved_queries (
    id                BIGSERIAL    PRIMARY KEY,
    name              VARCHAR(100) NOT NULL,
    visibility        VARCHAR(10)  NOT NULL,
    query             TEXT         NOT NULL,
    created_by        BIGINT       NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    created_at        BIGINT       NOT NULL,
    updated_at        BIGINT       NOT NULL,
    marked_as_deleted BOOLEAN      NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX uq_saved_queries_owner_name_active ON saved_queries (created_by, LOWER(name)) WHERE NOT marked_as_deleted;
