-- Machine identities for the MCP endpoint. Keys are shown once; only SHA-256 digests persist. Terminal revocation is the removal
-- (not soft deletion); revoked rows stay visible to administrators.
CREATE TABLE integration_clients (
    id              BIGSERIAL    PRIMARY KEY,
    name            VARCHAR(100) NOT NULL,
    key_hash        VARCHAR(64)  NOT NULL,
    created_by      BIGINT       NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    created_at      BIGINT       NOT NULL,
    last_used_at    BIGINT       NULL,
    revoked_at      BIGINT       NULL,
    -- read = the MCP read tools; write = additionally the MCP write tools. Immutable, like the key itself.
    scope           VARCHAR(10)  NOT NULL DEFAULT 'read' CHECK (scope IN ('read', 'write')),
    -- The service account this client's writes are attributed to.
    service_user_id BIGINT       NULL REFERENCES users (id) ON DELETE RESTRICT,
    CONSTRAINT ck_integration_clients_write_needs_service_user CHECK (scope = 'read' OR service_user_id IS NOT NULL)
);
CREATE UNIQUE INDEX uq_integration_clients_key_hash ON integration_clients (key_hash);
CREATE UNIQUE INDEX uq_integration_clients_service_user ON integration_clients (service_user_id) WHERE service_user_id IS NOT NULL;
