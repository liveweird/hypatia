-- Single sign-on, which an administrator sets in the application (`.claude/docs/persistence.md` "Encrypted columns"). One row, made
-- here; `id` can only be 1. The row holds two copies of what a provider is called with: the settings as entered (the form) and the
-- settings in use, which a test sign-in wrote once it had passed with them. Sign-in reads the copy in use only, so that a save never
-- changes what people sign in with.
--
-- `label`, `allowed_email_domains`, `auto_provision` and `enabled` need no test and count at the save. `allowed_email_domains` is a
-- comma-separated list in lower case, empty for any domain.
--
-- Locks and cost: the new table has one row. Its two foreign keys take a SHARE ROW EXCLUSIVE lock on `users` while they are added,
-- which holds up writes to users for that moment, and read none of them (the row is made with no `tested_by` and no `updated_by`). No
-- table in use changes.
CREATE TABLE sso_settings (
    id                     SMALLINT      PRIMARY KEY CHECK (id = 1),
    enabled                BOOLEAN       NOT NULL DEFAULT FALSE,
    label                  VARCHAR(50)   NOT NULL DEFAULT 'Okta',  -- the provider's name on the sign-in button
    auto_provision         BOOLEAN       NOT NULL DEFAULT FALSE,   -- an account is made at the first sign-in
    allowed_email_domains  TEXT          NOT NULL DEFAULT '',
    -- As entered.
    issuer                 VARCHAR(512)  NULL,  -- the width of `users.sso_issuer`
    client_id              VARCHAR(255)  NULL,
    client_secret_enc      TEXT          NULL,  -- encrypted by the application and sealed to issuer and client ID
    scopes                 VARCHAR(500)  NOT NULL DEFAULT 'openid email profile',
    -- In use: all of them or none.
    used_issuer            VARCHAR(512)  NULL,
    used_client_id         VARCHAR(255)  NULL,
    used_client_secret_enc TEXT          NULL,  -- sealed to issuer, client ID, scopes and redirect address
    used_scopes            VARCHAR(500)  NULL,
    used_redirect_uri      VARCHAR(2048) NULL,
    tested_at              BIGINT        NULL,
    tested_by              BIGINT        NULL REFERENCES users (id) ON DELETE RESTRICT,
    revision               BIGINT        NOT NULL DEFAULT 0 CHECK (revision >= 0),  -- one more with every save and passed test
    updated_at             BIGINT        NULL,  -- the last save
    updated_by             BIGINT        NULL REFERENCES users (id) ON DELETE RESTRICT,
    CONSTRAINT ck_sso_settings_in_use CHECK (num_nulls(used_issuer, used_client_id, used_client_secret_enc, used_scopes,
        used_redirect_uri, tested_at, tested_by) IN (0, 7)),
    -- Single sign-on is on only with settings that a test sign-in has passed with.
    CONSTRAINT ck_sso_settings_enabled CHECK (NOT enabled OR used_issuer IS NOT NULL)
);
INSERT INTO sso_settings (id) VALUES (1);
