-- An administrator's word that the password of this connection may be handed to a server whose certificate was not checked: one reached
-- without TLS, or with TLS that does not verify it. Without it, such a server only ever gets a proof that the password is known.
-- Nothing is carried over: a connection that needs it fails with its own message until an administrator decides.
ALTER TABLE databases ADD COLUMN password_to_unverified BOOLEAN NOT NULL DEFAULT FALSE;
