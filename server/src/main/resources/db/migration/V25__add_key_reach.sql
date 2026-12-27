-- What an integration key reaches (`catalog/Reach.kt`): the databases it sees and, among them, those it may change. Each of the two
-- is a mode of its own, "all" or "chosen", so a chosen list that is emptied stays chosen and reaches nothing. Every key that exists
-- gets all and all. A constant default rewrites no row. `access_revision` counts the changes of a key's access, so that a change made
-- from a stale reading can be told.
ALTER TABLE integration_clients
    ADD COLUMN sees_all BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN changes_all BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN access_revision BIGINT NOT NULL DEFAULT 0;
-- One list for both, so what a key may change is part of what it sees: a row means "sees" while `sees_all` is false, and `may_change`
-- means "changes" while `changes_all` is false (it is stored TRUE only then).
CREATE TABLE integration_client_databases (
    client_id BIGINT NOT NULL REFERENCES integration_clients (id) ON DELETE RESTRICT,
    database_id BIGINT NOT NULL REFERENCES databases (id) ON DELETE RESTRICT,
    may_change BOOLEAN NOT NULL,
    PRIMARY KEY (client_id, database_id));
-- For the removal of a database from every list.
CREATE INDEX idx_integration_client_databases_database ON integration_client_databases (database_id);
