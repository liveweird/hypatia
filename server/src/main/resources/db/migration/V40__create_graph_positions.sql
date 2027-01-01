-- Where a person put the boxes of the graph by hand (`.claude/docs/catalog-model.md` "Positions on the graph"): one row for each
-- person, level and asset. It is how that person looks at the catalog and no metadata of it: no history, no revision, no lock on the
-- database. `x` and `y` are whole pixels in the picture of the asset's own database at that level. A row is deleted for good: by the
-- person, with their account and with the database of its asset (`catalog/GraphPositions.kt`; `.claude/docs/persistence.md`).
-- `database_id` is the asset's, kept so that the rows of a database are found, and on purpose no foreign key: the check of one would
-- make the first save of a box wait for an import, which holds the database's row, and a database is only flagged, so it would keep
-- nothing out. Integer pixels cannot be NaN or endless, and the CHECKs leave no damaged row to read.
CREATE TABLE graph_positions (
    user_id     BIGINT      NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    level       VARCHAR(10) NOT NULL,
    asset_id    BIGINT      NOT NULL REFERENCES assets (id) ON DELETE RESTRICT,
    database_id BIGINT      NOT NULL,
    x           INTEGER     NOT NULL,
    y           INTEGER     NOT NULL,
    PRIMARY KEY (user_id, level, asset_id),
    CONSTRAINT ck_graph_positions_level CHECK (level IN ('SCHEMA', 'TABLE', 'COLUMN')),
    CONSTRAINT ck_graph_positions_range CHECK (x BETWEEN -1000000 AND 1000000 AND y BETWEEN -1000000 AND 1000000)
);
-- For the deletion of a database, which takes everybody's rows of it.
CREATE INDEX idx_graph_positions_database ON graph_positions (database_id);
