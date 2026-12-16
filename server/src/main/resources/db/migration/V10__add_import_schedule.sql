-- A schedule of imports over the connection: every so many hours, next at `next_import_at`. All NULL without one.
-- `import_set_by` switched it on: the imports run in that person's name, and the notices go to them.
-- `import_retry_at`: when to try again what was due. Set the moment an import is taken, so one that a crash cuts off is not lost.
-- `import_failure_mailed`: they know that it fails, and hear no more until an import has succeeded.
ALTER TABLE databases
    ADD COLUMN import_every_hours    INTEGER NULL,
    ADD COLUMN import_mail           BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN import_set_by         BIGINT  NULL REFERENCES users (id) ON DELETE RESTRICT,
    ADD COLUMN next_import_at        BIGINT  NULL,
    ADD COLUMN import_retry_at       BIGINT  NULL,
    ADD COLUMN import_failure_mailed BOOLEAN NOT NULL DEFAULT FALSE;

-- Started by the schedule rather than by hand.
ALTER TABLE sync_runs ADD COLUMN scheduled BOOLEAN NOT NULL DEFAULT FALSE;
