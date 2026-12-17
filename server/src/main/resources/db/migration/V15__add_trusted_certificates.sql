-- The certificates an administrator trusts for this connection, as PEM text that Hypatia wrote itself (public data, not a secret).
-- With them, a connection that checks the certificate accepts only a server that one of them vouches for; without them the JVM's
-- trust store decides. NULL: none. Nothing is carried over: every connection starts without any.
ALTER TABLE databases ADD COLUMN trusted_certificates TEXT;
