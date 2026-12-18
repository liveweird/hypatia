# Databases: adding, testing, importing and re-importing

- **Spec**: [tests/databases.spec.ts](../tests/databases.spec.ts)
- **Actors**: the seed administrator; one throwaway regular user in the read-only journey
- **Owns** (exclusive server-side state): the throwaway databases of its journeys (`e2e-db-…`,
  `e2e-readonly-…`, `e2e-evolve-…`, `e2e-cert-…`, `e2e-redis-…`), the source schemas they read in the stack's `e2e_shop`
  PostgreSQL database (each created from `fixtures/shop.sql` under a unique name and dropped in `finally`) and the
  one throwaway user. Everything is removed in `finally`.

## Scenario: an administrator adds a PostgreSQL database, tests the connection, previews and runs the import, and sees the result

1. The administrator opens **Databases**, chooses **New database**, names it and fills the connection
   (host `postgres`, the source database, user, password, TLS **Off**, and the source schema under
   **Schemas to import**), then **Create**.
   - *Expected*: `201`; the list shows the database as **Never imported** with its connection address and no
     password; its page says the password is stored and shows no schemas, tables or columns yet.
2. They press **Test connection**.
   - *Expected*: a **Connected** result with the server version and the one schema that can be imported.
3. They press **Preview changes**.
   - *Expected*: the Import drawer says it is a preview and nothing was changed, the summary counts six added
     tables and the changes list the new schema; after closing it the database still has no content.
4. They press **Import now**.
   - *Expected*: the same summary is shown as applied (succeeded, 26 added columns); the page counts one schema,
     six tables and 26 columns; the import history lists both runs, the preview marked as such; the Databases
     list shows the outcome and the table count.

## Scenario: a renamed column keeps its description and a dropped column is shown as removed after the schema changes and is imported again

1. A database is seeded from the sample shop and two columns get a description. A developer then renames
   `customers.full_name` and drops `customers.country` in the source database. The administrator opens the database
   and presses **Import now**.
   - *Expected*: the changes list a **Renamed** row for the new name (naming the old one) and a **Removed** row for
     the dropped column.
2. They open the renamed column's page.
   - *Expected*: the same asset: its description is still there and its history says "Renamed from full_name to
     display_name".
3. They open the dropped column's page.
   - *Expected*: it is marked **Gone from the database** and still shows what people wrote about it.
4. They filter **Columns** to this database and to **Gone from the database**.
   - *Expected*: the dropped column is listed and the renamed one is not.

## Scenario: a regular user sees the databases but cannot add, change, test or import one

1. A regular user opens **Databases**, filters to a seeded database and opens its page.
   - *Expected*: there is no **New database** button or row menu; the page has no Edit, schema document, test or
     import action; it says a connection is set and that only administrators see its details, and does not show
     the host.
2. The journey makes the same attempts over the API as that user.
   - *Expected*: adding a database and starting an import are `403`; reading the database shows no connection.

## Scenario: a database without a connection takes its schema from a document, here the key patterns of a Redis

1. The administrator creates a database with the engine **Redis** and switches off **Read the schema over a connection**.
   - *Expected*: the form has no connection fields; the database page says it has no connection and offers no
     **Import now**.
2. They open **Import a schema document** and type something that is not JSON.
   - *Expected*: the form says it is not a schema document and **Import** stays disabled.
3. They paste a document with one logical database `db0` holding two key patterns and import it.
   - *Expected*: the run is shown as coming from a schema document with the new schema as an added change; the
     page counts one schema, two tables and three columns.
4. They open **Tables** filtered to the database.
   - *Expected*: the key patterns are listed with the type **Key pattern** and the comment from the document.

## Scenario: a scheduled import runs by itself and mails whoever scheduled it what changed

Needs Mailpit; skipped without it, except in CI. The journey moves the due time in the stack's database instead of waiting a day.

1. An administrator opens an imported database. Its **Imports** are "Only by hand". They edit it, choose **Every day** and set
   **Next import** to 23 hours from now (the field is in the zone of their browser and says which).
   - *Expected*: the email is switched on by itself; after saving the page says when the next import runs and who scheduled it, and
     the API holds the moment they chose and the zone of their browser.
2. The source schema gains a column and the import falls due.
   - *Expected*: within about a minute an email says that the schema changed, how many columns were added, and where to look. It names
     no column.
3. They reload the page.
   - *Expected*: the latest import is marked as scheduled and the new column is in the catalog.

## Scenario: an administrator adds a server's certificate to a connection and sees whom it trusts

The stack's PostgreSQL has no TLS, so this journey is the form and the page; the handshakes are the server tests'. The certificate is
`fixtures/server-certificate.pem`, made for the purpose (self-signed, for `postgres`, valid from a year ago for 20 years); its private key was deleted.

1. The administrator opens an imported database whose connection has TLS **Off**.
   - *Expected*: the page has no **Trusted certificates** row; in **Edit**, there is no field for them.
2. They choose TLS **Encrypted, certificate and host name checked** and paste a private key into **Trusted certificates**.
   - *Expected*: the field says that it holds a private key and that nothing was sent, it is marked invalid, **Save** is disabled, pressing
     Enter in another field sends nothing: no request has left the page.
3. They paste the certificate instead.
   - *Expected*: the error is gone; the form asks for the password again (a certificate is added) and **Save** stays disabled until it is
     entered.
4. They enter the password and save.
   - *Expected*: `204`, one request in all; the page lists one trusted certificate with its subject, the names it carries
     (`postgres`, `db.e2e.internal`), when it is valid until, no "authority" mark and its SHA-256 fingerprint; the API gives the
     same fingerprint and TLS `VERIFIED`.
5. They open **Edit** again.
   - *Expected*: the field holds the stored certificate and the form keeps the stored password.
6. They clear the field.
   - *Expected*: the form asks for the password again and **Save** is disabled.
7. They paste the same certificate again and save.
   - *Expected*: the stored password is kept, no password is asked for; `204`; the page still lists the one certificate.

## Not covered here (and why)

- A failed connection naming the certificate, and a certificate that is expired or about to expire: they need a database with TLS, which
  the compose stack has none of. The server tests make the handshakes; the page and form tests cover the words and the colours.
