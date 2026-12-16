-- Ephemeral authentication state (hard-deleted when it expires or is consumed).

-- JWT blocklist for POST /api/v1/logout: revoked token ids kept until their natural expiry.
CREATE TABLE revoked_tokens (
    jti VARCHAR(36) PRIMARY KEY,
    expires_at BIGINT NOT NULL
);
CREATE INDEX idx_revoked_tokens_expires_at ON revoked_tokens (expires_at);

-- One row per signed-in session; logout deletes the whole family.
CREATE TABLE auth_sessions (
    id VARCHAR(36) PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    auth_version BIGINT NOT NULL,
    expires_at BIGINT NOT NULL,
    -- The raw ID token of an SSO session, presented as `id_token_hint` at the provider's end-session endpoint on logout.
    -- Never read by authentication, never logged, never returned except to the session's own logout.
    id_token TEXT NULL
);
CREATE INDEX idx_auth_sessions_expires_at ON auth_sessions (expires_at);
CREATE INDEX idx_auth_sessions_user_id ON auth_sessions (user_id);

-- Only SHA-256 digests of reset links are stored, never the bearer tokens.
CREATE TABLE password_reset_tokens (
    token_hash VARCHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    auth_version BIGINT NOT NULL,
    expires_at BIGINT NOT NULL
);
CREATE INDEX idx_password_reset_tokens_user_id ON password_reset_tokens (user_id);
CREATE INDEX idx_password_reset_tokens_expires_at ON password_reset_tokens (expires_at);
