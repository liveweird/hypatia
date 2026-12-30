-- How Hypatia sends mail, which an administrator sets in the application (`.claude/docs/persistence.md` "Encrypted columns"): the
-- server, the sign-in, the sender and the public address that links in mails start with. One row, made here; `id` can only be 1.
--
-- `transport` NULL says that nobody has chosen one: the application log in development mode, off in production. Switching mail off
-- keeps the other columns. `transport` and `encryption` carry no CHECK of their words, as V1 says of closed vocabularies.
--
-- Locks and cost: the new table has one row. Its foreign key takes a SHARE ROW EXCLUSIVE lock on `users` while it is added, which
-- holds up writes to users for that moment, and reads none of them (the row is made with no `updated_by`). No table in use changes.
CREATE TABLE mail_settings (
    id           SMALLINT      PRIMARY KEY CHECK (id = 1),
    transport    VARCHAR(10)   NULL,  -- OFF, SMTP or LOG
    host         VARCHAR(253)  NULL,
    port         INTEGER       NULL CHECK (port BETWEEN 1 AND 65535),
    encryption   VARCHAR(10)   NULL,  -- NONE, STARTTLS or TLS
    username     VARCHAR(320)  NULL,  -- NULL: no sign-in
    password_enc TEXT          NULL,  -- encrypted by the application and sealed to host, port, encryption and username
    from_address VARCHAR(254)  NULL,
    public_url   VARCHAR(2048) NULL,  -- where people reach Hypatia, for the links in mails
    revision     BIGINT        NOT NULL DEFAULT 0 CHECK (revision >= 0),  -- one more with every save; 0: never saved
    updated_at   BIGINT        NULL,
    updated_by   BIGINT        NULL REFERENCES users (id) ON DELETE RESTRICT,
    -- SMTP without a sign-in holds the empty text, sealed: a row whose server was changed outside the application sends nothing.
    CONSTRAINT ck_mail_settings_smtp CHECK (transport IS DISTINCT FROM 'SMTP' OR (host IS NOT NULL AND port IS NOT NULL
        AND encryption IS NOT NULL AND password_enc IS NOT NULL AND from_address IS NOT NULL))
);
INSERT INTO mail_settings (id) VALUES (1);
