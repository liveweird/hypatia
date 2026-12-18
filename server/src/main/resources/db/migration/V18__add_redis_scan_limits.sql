-- How much one import of a Redis connection may scan: at most this many keys and this many seconds, whichever comes first. NULL is the
-- default of the code (100,000 keys, 60 seconds); a connection of any other engine has both NULL. Nothing is carried over.
ALTER TABLE databases ADD COLUMN scan_max_keys INTEGER NULL CHECK (scan_max_keys BETWEEN 1 AND 250000);
ALTER TABLE databases ADD COLUMN scan_max_seconds INTEGER NULL CHECK (scan_max_seconds BETWEEN 1 AND 300);
