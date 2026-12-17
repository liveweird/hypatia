-- A key's scope is read, write or trusted, in that order, and as immutable as the key. What holds from here on (V5 says what held before):
--   read    = the MCP read tools;
--   write   = additionally the MCP write tools, where what an agent enters about assets and links is only SUGGESTED (table suggestions,
--             V11) until a person approves it; importing a schema and creating a database apply at once;
--   trusted = the same tools, and what an agent enters applies at once, as a write key's did before.
-- V5 declared the scope's CHECK inline, so PostgreSQL named it integration_clients_scope_check (checked on a live database); it is
-- replaced by a named one over the three values, in one statement so that no moment has none. No row is rewritten: a key that was
-- `write` stays `write` and is reviewed from now on. ck_integration_clients_write_needs_service_user (V5) already asks every scope but
-- `read` for a service account.
ALTER TABLE integration_clients
    DROP CONSTRAINT integration_clients_scope_check,
    ADD CONSTRAINT ck_integration_clients_scope CHECK (scope IN ('read', 'write', 'trusted'));
