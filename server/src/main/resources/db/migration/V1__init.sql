-- Accounts. Conventions carried across the schema:
--   * soft delete via marked_as_deleted: rows are never hard-deleted, and uniqueness is enforced by PARTIAL unique indexes over
--     active rows only, so a deleted user frees their email;
--   * closed vocabularies owned by the application (features, languages, engines, event types) carry no CHECK: the Kotlin enum
--     or constant is the whitelist, so a new value needs no migration. The role CHECK is the deliberate exception.
--   * epoch milliseconds (BIGINT) for every timestamp.
CREATE TABLE users (
    id BIGSERIAL PRIMARY KEY,
    "name" VARCHAR(50) NOT NULL,
    email VARCHAR(254) NOT NULL,
    -- NULL = a PASSWORDLESS account (single sign-on only): every verify path still pays the bcrypt equalizer and fails.
    password_hash VARCHAR(255) NULL,
    "role" VARCHAR(20) NOT NULL DEFAULT 'USER' CHECK ("role" IN ('ADMIN', 'USER')),
    -- Epoch millis of the last password change (0 = never); /refresh rejects older tokens.
    password_changed_at BIGINT NOT NULL DEFAULT 0,
    -- Drives the UI at sign-in and the language of every server-composed email.
    language VARCHAR(10) NOT NULL DEFAULT 'en',
    -- Advanced by every credential or identity change; sessions minted under an older version are rejected.
    auth_version BIGINT NOT NULL DEFAULT 0,
    -- The actor row behind an integration client: it can never authenticate and is hidden from user management.
    service_account BOOLEAN NOT NULL DEFAULT FALSE,
    -- The stable external identity of an SSO-linked account: both halves or neither.
    sso_issuer VARCHAR(512) NULL,
    sso_subject VARCHAR(255) NULL,
    marked_as_deleted BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT ck_users_service_account_never_admin CHECK (NOT (service_account AND "role" = 'ADMIN')),
    CONSTRAINT ck_users_sso_identity_pair CHECK ((sso_issuer IS NULL) = (sso_subject IS NULL)),
    CONSTRAINT ck_users_service_account_no_sso CHECK (NOT (service_account AND sso_subject IS NOT NULL))
);

CREATE UNIQUE INDEX uq_users_email_active ON users (email) WHERE NOT marked_as_deleted;
CREATE INDEX idx_users_service_account ON users (service_account);
-- Deliberately NOT partial over active rows: a soft-deleted user keeps its link, so deleting an account really revokes its SSO
-- access and the same external identity cannot silently recreate it. NULL pairs never collide.
CREATE UNIQUE INDEX uq_users_sso_identity ON users (sso_issuer, sso_subject);

-- Per-user feature flags as the DISABLED set: no row = feature enabled.
CREATE TABLE user_disabled_features (
    user_id BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    feature VARCHAR(30) NOT NULL,
    PRIMARY KEY (user_id, feature)
);
CREATE INDEX idx_user_disabled_features_feature ON user_disabled_features (feature);
