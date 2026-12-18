# PostgreSQL with TLS: an administrator catalogues a server whose certificate is checked

- **Spec**: [tests/postgres-tls.spec.ts](../tests/postgres-tls.spec.ts)
- **Actors**: the seed administrator.
- **Owns** (exclusive server-side state): the throwaway databases `e2e-pgtls-…` and a source schema of each in the `e2e_shop` database
  of the stack's own PostgreSQL with TLS (`compose.pg-tls.yaml`, started by global setup with a CA and a server certificate made for
  the run, git-ignored), which the journeys fill with the sample shop and drop at the end.

## Scenario: an administrator adds a PostgreSQL with TLS and the certificate of its authority, tests the connection, imports it and sees the connection verified

1. The administrator opens **New database**, names it, and fills in the host `postgres-tls`, the database, the user, the password and the
   schema of the sample shop.
2. They choose TLS **Encrypted, certificate and host name checked** and paste the certificate of the run's authority (the CA, never a key)
   into **Trusted certificates**, then create the database.
   - *Expected*: the request carries `tls: VERIFIED`; the database is created.
3. They open the database.
   - *Expected*: the page says **Encrypted, certificate and host name checked**; **Trusted certificates** lists one certificate, the
     authority, with its name and its SHA-256 fingerprint; the API holds `VERIFIED` and not the switch that sends the password to a server
     that was not verified, and the page shows no mark of it.
4. They test the connection.
   - *Expected*: **Connected**, with the server version and the one schema that can be imported.
5. They import.
   - *Expected*: the import succeeds; the page counts the six tables and 26 columns of the shop and still says the connection is verified.

## Scenario: without the certificate of its authority, the connection test says that nobody vouches for the server's certificate

1. The same server is catalogued with TLS checked and no trusted certificate (created through the API).
   - *Expected*: the page says the connection is checked and lists no trusted certificates.
2. The administrator tests the connection.
   - *Expected*: **The connection failed**, saying that nobody the connection trusts vouches for the server's certificate; no **Connected**.
