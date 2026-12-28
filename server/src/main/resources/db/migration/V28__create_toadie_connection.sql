-- The connection to Toadie, which an administrator sets in the application (`.claude/docs/security.md` "Reading Toadie"): where the
-- server reads it from, where links into it start, the key and how often it is read. One row, made here; `id` can only be 1.
--
-- Locks and cost: the new table has one row. Its foreign key takes a SHARE ROW EXCLUSIVE lock on `users` while it is added, which
-- holds up writes to users for that moment, and reads none of them (the row is made with no `updated_by`). The one change to a table
-- in use is to `toadie_status`, one row: ADD COLUMN with a constant default takes an ACCESS EXCLUSIVE lock and rewrites no row.
CREATE TABLE toadie_connection (
    id              SMALLINT      PRIMARY KEY CHECK (id = 1),
    base_url        VARCHAR(2048) NULL,  -- Toadie as the server reaches it
    browser_url     VARCHAR(2048) NULL,  -- where links into Toadie start; only ever drawn
    api_key_enc     TEXT          NULL,  -- the key, encrypted by the application and sealed to the server address
    enabled         BOOLEAN       NOT NULL DEFAULT FALSE,
    refresh_seconds INTEGER       NOT NULL DEFAULT 300 CHECK (refresh_seconds BETWEEN 1 AND 3600),
    revision        BIGINT        NOT NULL DEFAULT 0 CHECK (revision >= 0),  -- one more with every save; 0: never saved
    updated_at      BIGINT        NULL,
    updated_by      BIGINT        NULL REFERENCES users (id) ON DELETE RESTRICT,
    CONSTRAINT ck_toadie_connection_enabled CHECK (NOT enabled OR (base_url IS NOT NULL AND api_key_enc IS NOT NULL)),
    CONSTRAINT ck_toadie_connection_key CHECK (api_key_enc IS NULL OR base_url IS NOT NULL)
);
INSERT INTO toadie_connection (id) VALUES (1);

-- The revision of the connection that may claim a reading: a claim names the revision it was built from, in the same UPDATE.
ALTER TABLE toadie_status
    ADD COLUMN connection_revision BIGINT NOT NULL DEFAULT 0;
