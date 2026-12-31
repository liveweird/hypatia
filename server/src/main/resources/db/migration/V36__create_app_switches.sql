-- The switches an administrator sets in the application: agent access (the MCP endpoint) and telemetry. One row for each, made here.
-- A switch is one boolean, so there is no revision: a save says the whole of it, and the last one stands.
--
-- Agent access starts off, also where the environment variable had it on; telemetry starts on. `name` carries no CHECK of its words,
-- as V1 says of closed vocabularies. A switch with no row is off.
--
-- Locks and cost: the new table has two rows. Its foreign key takes a SHARE ROW EXCLUSIVE lock on `users` while it is added, which
-- holds up writes to users for that moment, and reads none of them (the rows are made with no `updated_by`). No table in use changes.
CREATE TABLE app_switches (
    name       VARCHAR(40) PRIMARY KEY,  -- AGENT_ACCESS or TELEMETRY
    enabled    BOOLEAN     NOT NULL,
    updated_at BIGINT      NULL,         -- NULL: never changed
    updated_by BIGINT      NULL REFERENCES users (id) ON DELETE RESTRICT
);
INSERT INTO app_switches (name, enabled) VALUES ('AGENT_ACCESS', FALSE), ('TELEMETRY', TRUE);
