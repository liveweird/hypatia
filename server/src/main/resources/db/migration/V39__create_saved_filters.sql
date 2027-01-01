-- Named filters of a page. PRIVATE ones are visible only to their creator; PUBLIC ones to every authenticated user, but stay
-- creator-only mutable. Those of a deleted account are visible to nobody, and the rows stay. `view` names the page (`FilterView` in
-- the code) and `params` is the JSON list of {name, value} pairs of its address; neither has a CHECK, so that a new page needs no
-- migration.
CREATE TABLE saved_filters (
    id                BIGSERIAL    PRIMARY KEY,
    name              VARCHAR(100) NOT NULL,
    visibility        VARCHAR(10)  NOT NULL,
    view              VARCHAR(20)  NOT NULL,
    params            TEXT         NOT NULL,
    created_by        BIGINT       NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    created_at        BIGINT       NOT NULL,
    updated_at        BIGINT       NOT NULL,
    marked_as_deleted BOOLEAN      NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX uq_saved_filters_owner_view_name_active ON saved_filters (created_by, view, LOWER(name)) WHERE NOT marked_as_deleted;
