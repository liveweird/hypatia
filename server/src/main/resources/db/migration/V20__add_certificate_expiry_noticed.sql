-- The trusted certificates of a connection whose approaching end its schedule's owner was already told of by mail, as SHA-256
-- fingerprints (lower case hex) joined by commas, so that each certificate is written about once, when it comes within a month of its
-- end. Public data, never a secret. NULL: nobody was told. Nothing is carried over: every connection starts without any.
ALTER TABLE databases ADD COLUMN certificate_expiry_noticed TEXT NULL;
