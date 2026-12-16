-- The schema catalog. Hypatia stores the STRUCTURE of catalogued databases and what people and agents know about it. It never
-- stores a row, a value or a statistic derived from values of a catalogued table (estimated row counts are the one size figure).

-- A catalogued database and, optionally, how to reach it. Without a connection its schema arrives as a document (REST or MCP).
CREATE TABLE databases (
    id                BIGSERIAL    PRIMARY KEY,
    name              VARCHAR(100) NOT NULL,
    engine            VARCHAR(20)  NOT NULL,
    -- The connection, all NULL when there is none. The password is encrypted at rest (infra/crypto/FieldCipher.kt).
    host              VARCHAR(255) NULL,
    port              INTEGER      NULL,
    database_name     VARCHAR(255) NULL,
    username          VARCHAR(255) NULL,
    password_enc      TEXT         NULL,
    tls               VARCHAR(12)  NULL,
    -- JSON array of schema names to import; '[]' = every non-system schema.
    schemas           TEXT         NOT NULL DEFAULT '[]',
    created_by        BIGINT       NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    created_at        BIGINT       NOT NULL,
    marked_as_deleted BOOLEAN      NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX uq_databases_name_active ON databases (LOWER(name)) WHERE NOT marked_as_deleted;

-- Every catalogued thing: one row per database, schema, table and column, in ONE table, so descriptions, classifications, links
-- and history attach to any level through one id space and the query language compiles to plain joins.
CREATE TABLE assets (
    id                 BIGSERIAL    PRIMARY KEY,
    kind               VARCHAR(10)  NOT NULL CHECK (kind IN ('DATABASE', 'SCHEMA', 'TABLE', 'COLUMN')),
    database_id        BIGINT       NOT NULL REFERENCES databases (id) ON DELETE RESTRICT,
    parent_id          BIGINT       NULL REFERENCES assets (id) ON DELETE RESTRICT,
    schema_id          BIGINT       NULL REFERENCES assets (id) ON DELETE RESTRICT,
    table_id           BIGINT       NULL REFERENCES assets (id) ON DELETE RESTRICT,
    name               VARCHAR(500) NOT NULL,
    position           INTEGER      NOT NULL DEFAULT 0,
    -- The engine's own stable identity (PostgreSQL oid / attnum, ClickHouse uuid): tells a rename from a drop plus an add.
    external_id        VARCHAR(100) NULL,
    -- ACTIVE; REMOVED = gone from the database at the last sync, metadata kept; DELETED = its database left the catalog.
    state              VARCHAR(10)  NOT NULL DEFAULT 'ACTIVE' CHECK (state IN ('ACTIVE', 'REMOVED', 'DELETED')),
    state_changed_at   BIGINT       NOT NULL,
    created_at         BIGINT       NOT NULL,

    -- Structure, owned by the sync. `db_comment` is the comment stored in the database itself.
    db_comment         TEXT         NULL,
    table_type         VARCHAR(30)  NULL,
    row_estimate       BIGINT       NULL,
    data_type          VARCHAR(500) NULL,
    type_name          VARCHAR(200) NULL,
    -- The most bytes one value of the type can take; NULL = unbounded or unknown.
    byte_length        BIGINT       NULL,
    char_length        INTEGER      NULL,
    numeric_precision  INTEGER      NULL,
    numeric_scale      INTEGER      NULL,
    nullable           BOOLEAN      NULL,
    default_expression TEXT         NULL,
    generated          BOOLEAN      NOT NULL DEFAULT FALSE,
    in_primary_key     BOOLEAN      NOT NULL DEFAULT FALSE,
    in_unique          BOOLEAN      NOT NULL DEFAULT FALSE,
    in_foreign_key     BOOLEAN      NOT NULL DEFAULT FALSE,
    in_index           BOOLEAN      NOT NULL DEFAULT FALSE,

    -- Curated metadata, owned by people and agents; a sync never touches it.
    description        TEXT         NULL,
    origin             VARCHAR(20)  NULL,
    origin_note        TEXT         NULL,
    annotated_by       BIGINT       NULL REFERENCES users (id) ON DELETE RESTRICT,
    annotated_at       BIGINT       NULL,
    revision           BIGINT       NOT NULL DEFAULT 0,

    CONSTRAINT ck_assets_levels CHECK (
        CASE kind
            WHEN 'DATABASE' THEN parent_id IS NULL AND schema_id IS NULL AND table_id IS NULL
            WHEN 'SCHEMA' THEN parent_id IS NOT NULL AND schema_id IS NULL AND table_id IS NULL
            WHEN 'TABLE' THEN schema_id IS NOT NULL AND parent_id = schema_id AND table_id IS NULL
            ELSE schema_id IS NOT NULL AND table_id IS NOT NULL AND parent_id = table_id
        END
    )
);
-- A removed asset keeps its row (and metadata) without blocking a new one of the same name.
CREATE UNIQUE INDEX uq_assets_name_active ON assets (parent_id, name) WHERE state = 'ACTIVE' AND parent_id IS NOT NULL;
CREATE UNIQUE INDEX uq_assets_database_root ON assets (database_id) WHERE kind = 'DATABASE';
CREATE INDEX idx_assets_parent ON assets (parent_id, position);
CREATE INDEX idx_assets_database_kind ON assets (database_id, kind);
CREATE INDEX idx_assets_schema_kind ON assets (schema_id, kind);
CREATE INDEX idx_assets_table ON assets (table_id);
CREATE INDEX idx_assets_kind_name ON assets (kind, LOWER(name)) WHERE state = 'ACTIVE';

-- Primary keys, unique constraints, checks and indexes of a table, replaced as a set when a sync finds them changed.
CREATE TABLE table_keys (
    id         BIGSERIAL    PRIMARY KEY,
    table_id   BIGINT       NOT NULL REFERENCES assets (id) ON DELETE CASCADE,
    kind       VARCHAR(20)  NOT NULL,
    name       VARCHAR(500) NOT NULL,
    columns    TEXT         NOT NULL, -- JSON array of column names, in key order
    definition TEXT         NULL
);
CREATE INDEX idx_table_keys_table ON table_keys (table_id);

-- A typed relationship between two assets of the same kind (column to column, or table to table):
--   REFERENCES    source refers to target: an imported foreign key, or one people know about that no constraint enforces
--   DERIVED_FROM  lineage: source is copied or computed from target
--   DUPLICATES    source and target hold the same data; symmetric, stored once with source_id < target_id
CREATE TABLE asset_links (
    id              BIGSERIAL    PRIMARY KEY,
    kind            VARCHAR(20)  NOT NULL CHECK (kind IN ('REFERENCES', 'DERIVED_FROM', 'DUPLICATES')),
    source_id       BIGINT       NOT NULL REFERENCES assets (id) ON DELETE RESTRICT,
    target_id       BIGINT       NOT NULL REFERENCES assets (id) ON DELETE RESTRICT,
    -- The endpoints lifted to their table (a table lifts to itself), so table-level questions need no extra join.
    source_table_id BIGINT       NOT NULL REFERENCES assets (id) ON DELETE RESTRICT,
    target_table_id BIGINT       NOT NULL REFERENCES assets (id) ON DELETE RESTRICT,
    -- DATABASE = imported and owned by the sync; USER and AGENT = entered through the UI and the MCP endpoint.
    provenance      VARCHAR(10)  NOT NULL CHECK (provenance IN ('DATABASE', 'USER', 'AGENT')),
    -- The foreign key's name and the column's place in it; '' for every link that is not an imported foreign key.
    constraint_name VARCHAR(500) NOT NULL DEFAULT '',
    position        INTEGER      NOT NULL DEFAULT 0,
    transformation  VARCHAR(20)  NULL,
    note            TEXT         NULL,
    created_by      BIGINT       NULL REFERENCES users (id) ON DELETE RESTRICT,
    created_at      BIGINT       NOT NULL,
    -- FALSE while either end is gone from its database; maintained by whatever changes the state of an asset.
    active          BOOLEAN      NOT NULL DEFAULT TRUE,
    CONSTRAINT ck_asset_links_distinct CHECK (source_id <> target_id),
    CONSTRAINT ck_asset_links_duplicates_ordered CHECK (kind <> 'DUPLICATES' OR source_id < target_id),
    CONSTRAINT ck_asset_links_author CHECK ((provenance = 'DATABASE') = (created_by IS NULL))
);
-- An imported link and an entered one may say the same thing: the sync owns only its own rows.
CREATE UNIQUE INDEX uq_asset_links_edge ON asset_links (kind, source_id, target_id, constraint_name, (provenance = 'DATABASE'));
CREATE INDEX idx_asset_links_target ON asset_links (target_id, kind);
CREATE INDEX idx_asset_links_source_table ON asset_links (source_table_id, kind);
CREATE INDEX idx_asset_links_target_table ON asset_links (target_table_id, kind);

-- The ADMIN-curated classification registry.
CREATE TABLE classifications (
    id                BIGSERIAL    PRIMARY KEY,
    key               VARCHAR(63)  NOT NULL, -- the stable handle used by the query language and the MCP tools
    name              VARCHAR(100) NOT NULL,
    category          VARCHAR(20)  NOT NULL, -- CONFIDENTIALITY | REGULATION | OTHER
    description       TEXT         NULL,
    color             VARCHAR(20)  NOT NULL,
    position          INTEGER      NOT NULL DEFAULT 0,
    marked_as_deleted BOOLEAN      NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX uq_classifications_key_active ON classifications (key) WHERE NOT marked_as_deleted;
CREATE UNIQUE INDEX uq_classifications_name_active ON classifications (LOWER(name)) WHERE NOT marked_as_deleted;

CREATE TABLE asset_classifications (
    asset_id          BIGINT NOT NULL REFERENCES assets (id) ON DELETE CASCADE,
    classification_id BIGINT NOT NULL REFERENCES classifications (id) ON DELETE RESTRICT,
    added_by          BIGINT NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    added_at          BIGINT NOT NULL,
    PRIMARY KEY (asset_id, classification_id)
);
CREATE INDEX idx_asset_classifications_classification ON asset_classifications (classification_id);

-- The history of one asset, stored STRUCTURALLY (event type + JSON params) so the SPA renders it in the viewer's language.
CREATE TABLE asset_events (
    id         BIGSERIAL   PRIMARY KEY,
    asset_id   BIGINT      NOT NULL REFERENCES assets (id) ON DELETE CASCADE,
    user_id    BIGINT      NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    created_at BIGINT      NOT NULL,
    event_type VARCHAR(40) NOT NULL,
    params     TEXT        NOT NULL
);
CREATE INDEX idx_asset_events_asset ON asset_events (asset_id, created_at DESC);

-- One row per import of a database's schema, from its connection or from a document.
CREATE TABLE sync_runs (
    id          BIGSERIAL   PRIMARY KEY,
    database_id BIGINT      NOT NULL REFERENCES databases (id) ON DELETE CASCADE,
    source      VARCHAR(12) NOT NULL, -- CONNECTION | DOCUMENT
    preview     BOOLEAN     NOT NULL DEFAULT FALSE, -- computed the changes, applied none
    status      VARCHAR(12) NOT NULL, -- RUNNING | SUCCEEDED | FAILED
    started_by  BIGINT      NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    started_at  BIGINT      NOT NULL,
    finished_at BIGINT      NULL,
    problem     VARCHAR(30) NULL, -- why it failed; never the driver's own text
    problem_detail TEXT     NULL,
    summary     TEXT        NOT NULL DEFAULT '{}', -- JSON counts
    changes     TEXT        NOT NULL DEFAULT '[]', -- JSON, the first changes of the run (bounded by the service)
    changes_total INTEGER   NOT NULL DEFAULT 0
);
CREATE INDEX idx_sync_runs_database ON sync_runs (database_id, started_at DESC);
-- One import of a database at a time, whatever the number of instances.
CREATE UNIQUE INDEX uq_sync_runs_running ON sync_runs (database_id) WHERE status = 'RUNNING';
