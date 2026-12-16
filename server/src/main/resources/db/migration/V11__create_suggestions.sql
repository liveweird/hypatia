-- What an agent proposes about an asset, kept apart from the asset's metadata until a person approves it. ONE ROW IS ONE FACT about
-- one asset: a description, an origin, an origin note, one classification added or removed, one link added or removed. Nothing that
-- reads metadata reads this table; approving a row writes the ordinary metadata and history and marks the row, in one transaction.
-- The content of a row never changes (a correction replaces the row); only status, decided_by, decided_at, reason and edited do.
CREATE TABLE suggestions (
    id                BIGSERIAL    PRIMARY KEY,
    client_id         BIGINT       NOT NULL REFERENCES integration_clients (id) ON DELETE RESTRICT,
    suggested_by      BIGINT       NOT NULL REFERENCES users (id) ON DELETE RESTRICT,  -- the key's service account
    asset_id          BIGINT       NOT NULL REFERENCES assets (id) ON DELETE CASCADE,  -- for a link: its source
    asset_path        TEXT         NOT NULL,   -- where the asset was when this was suggested
    kind              VARCHAR(20)  NOT NULL,   -- DESCRIPTION | ORIGIN | ORIGIN_NOTE | CLASSIFICATION | LINK
    action            VARCHAR(10)  NOT NULL,   -- SET | CLEAR | ADD | REMOVE
    subject           VARCHAR(100) NOT NULL,   -- the fact: description | origin | originNote | classification:<id> | link:<KIND>:<target id> | unlink:<link id>
    text_value        TEXT         NULL,       -- the description, the origin note, or the note of a link
    origin            VARCHAR(20)  NULL,
    classification_id BIGINT       NULL REFERENCES classifications (id) ON DELETE RESTRICT,
    link_kind         VARCHAR(20)  NULL,
    target_id         BIGINT       NULL REFERENCES assets (id) ON DELETE CASCADE,
    target_path       TEXT         NULL,       -- for a link: where its other end was when this was suggested
    transformation    VARCHAR(20)  NULL,
    link_id           BIGINT       NULL,       -- the link to remove; no foreign key, links are deleted for good
    base_hash         VARCHAR(32)  NULL,       -- md5 of the text or origin this would replace, as it was when suggested; NULL for the other kinds
    status            VARCHAR(10)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'OBSOLETE')),  -- OBSOLETE = closed without a decision
    created_at        BIGINT       NOT NULL,
    decided_by        BIGINT       NULL REFERENCES users (id) ON DELETE RESTRICT,
    decided_at        BIGINT       NULL,
    reason            VARCHAR(500) NULL,       -- why a person rejected it
    edited            BOOLEAN      NOT NULL DEFAULT FALSE,  -- the person who approved it changed the suggested value first
    -- A row is decided exactly when it has a decision time.
    CONSTRAINT ck_suggestions_decided CHECK ((status = 'PENDING') = (decided_at IS NULL)),
    -- Whoever decides is never the service account that suggested. That no service account decides at all is the service's rule.
    CONSTRAINT ck_suggestions_decider CHECK (decided_by IS NULL OR (decided_at IS NOT NULL AND decided_by <> suggested_by)),
    -- An approval or a rejection is somebody's; an OBSOLETE row (closed without a decision) may or may not name who closed it.
    CONSTRAINT ck_suggestions_decider_present CHECK (status NOT IN ('APPROVED', 'REJECTED') OR decided_by IS NOT NULL)
);
-- One pending row per key and fact; also what counts a key's pending rows.
CREATE UNIQUE INDEX uq_suggestions_pending_fact ON suggestions (client_id, asset_id, subject) WHERE status = 'PENDING';
CREATE INDEX idx_suggestions_asset ON suggestions (asset_id, subject);
CREATE INDEX idx_suggestions_target ON suggestions (target_id) WHERE target_id IS NOT NULL;
CREATE INDEX idx_suggestions_status ON suggestions (status, id);
-- A key's own suggestions, whatever their status.
CREATE INDEX idx_suggestions_client ON suggestions (client_id, id);
