-- When the imports of a schedule fall: `import_anchor_at` is the first, then one every `import_every_hours` counted on the wall clock
-- of `import_time_zone` (an IANA name), so that a time of day stays where it is when the clocks change. `next_import_at` is the one of
-- those times that the schedule waits for: it stays, past or not, until its import is taken, which moves it to the next. All NULL
-- without a schedule.
ALTER TABLE databases
    ADD COLUMN import_anchor_at BIGINT      NULL,
    ADD COLUMN import_time_zone VARCHAR(64) NULL;

-- A schedule that exists goes on as it was: from its next import, in UTC, whose clock never changes.
UPDATE databases SET import_anchor_at = next_import_at, import_time_zone = 'UTC' WHERE import_every_hours IS NOT NULL;
