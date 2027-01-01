# Hypatia

A catalog of your database schemas and of what they mean. Named after the scholar of Alexandria.

A schema says that a column is called `cust_eml` and holds text. It does not say that this is a customer's address under GDPR, that a
nightly job copies it from the CRM, or that three other tables hold the same thing. Hypatia imports what the schema says and keeps the rest
beside it.

- **Import and re-import.** PostgreSQL, MySQL, MariaDB, ClickHouse and Redis over a read-only connection (Redis as key patterns and field names, never a value), by hand or on a schedule; any other database from a JSON document.
  A later import adds what is new, marks what is gone and follows renames, and never touches what people added. Preview it first.
- **Metadata on every level** (database, schema, table, column): description, classifications (confidential, GDPR, PCI DSS, or your
  own), data origin, lineage, duplicates. Classify a schema and everything in it is covered.
- **Owners**: the team that answers for a database, schema or table. What is below inherits it, and what nobody answers for is easy to find.
- **Find things among thousands of tables.** An explorer tree, filters every page remembers, a graph at the level of schemas,
  tables or columns, a lineage screen that follows the data from its sources to the results down to one column, as a picture or
  as a list of paths (the picture opens one table at a time a step further from the one in focus, and is coloured by what
  happens to the data, by owner or by one classification, naming the results that lack it), one list of those results across the
  whole catalog, where each is marked too or said not to need the classification, suggestions of columns that look like
  duplicates, and a query language:

  ```cypher
  MATCH (c:Column) WHERE c.name =~ '.*_id' AND c.byteLength < 8 RETURN c
  MATCH (t:Table)-[:REFERENCES]->(:Table {name: 'customers'}) RETURN t
  MATCH (copy:Column)-[:DERIVED_FROM*]->(s:Column) WHERE s.classifications STARTS WITH 'gdpr' RETURN copy
  ```

- **Agents welcome.** An MCP endpoint lets Claude or another agent read the catalog and fill it in from your documentation and code. What an
  agent enters waits for a person's approval, unless you trust its key, and the history says who entered and who approved it.
- **No data, ever.** Hypatia shows and stores structure and metadata only. It never reads rows.

English and Polish, light and dark.

## Run it

You need Docker.

```sh
docker compose up --build
```

Open <http://localhost:8092> and sign in as `admin@hypatia.local` with `changeme`. Everything binds to 127.0.0.1 and runs in development mode on plain http, with the demo database and admin passwords and keys it generated for itself: this is not a production setup.

### Mail

Password reset, sign-in codes and notices go by mail, which an administrator sets in the app, never in the environment. Nothing is
preset. On the compose stack, fill in the mail form once, under **Settings → Outgoing mail → Set up mail**:

| Field | Value |
|---|---|
| How mail leaves | Mail server |
| Host | `mailpit` |
| Port | `1025` |
| Encryption | None |
| Username | empty |
| From address | `hypatia@localhost` |
| Public address | `http://localhost:8092` |

The mail then lands in Mailpit at <http://localhost:8032>. Until then the compose app writes each mail, sign-in codes and reset
links included, to its log (`docker compose logs app`); a production deployment sends none until the form is filled in.

**Locked out because no mail arrives.** Whoever signs in with a mailed code cannot sign in while mail is off or its settings are wrong. With access to the
database, switch the code off for one administrator, sign in with the password and repair the settings:

```sh
docker compose exec postgres psql -U hypatia -d hypatia -c \
  "INSERT INTO user_disabled_features (user_id, feature)
   SELECT id, 'MFA' FROM users WHERE email = 'admin@hypatia.local' AND NOT marked_as_deleted
   ON CONFLICT DO NOTHING"
```

`INSERT 0 1` says that it was done, `INSERT 0 0` that no such account was found or that its code was off already. Switch **Email
MFA** on again for the account afterwards, under **Users**. On Kubernetes the same statement goes through
`kubectl -n hypatia exec deploy/postgres -- psql -U <user> -d hypatia -c "…"`.

### The first database

**Databases → Add database**, enter a connection, test it, import. To try it on Hypatia's own database use host `postgres`, port
5432, database, user and password `hypatia`.

### What the database account needs

Only the right to connect. Hypatia reads PostgreSQL's system catalog, which every role may read, in a read-only transaction; give it a role
without any grant on your tables. For ClickHouse the user needs `SHOW` on the databases to import, for MySQL and MariaDB `REFERENCES`
(plus `SELECT` and `SHOW VIEW` on the views whose sources you want to see).

Hypatia sends a password only to a server whose certificate it checked (TLS `VERIFIED`), unless you allow it for that connection with
"Send the password to a server that was not verified", which lets whoever poses as that server read it. You need that for ClickHouse (it
gets the password with every request), for MySQL 8 and later with TLS `REQUIRED` when the account signs in with `caching_sha2_password` (its default; an account on
`mysql_native_password` does not need it), and for a PostgreSQL that asks for the password in clear text. Without it the import ends with
the message "Hypatia did not send the password".

A server with a certificate of its own, or of an authority of your own, is trusted by giving the connection that certificate (its trusted
certificates: PEM text, up to 8 certificates, the server's or its authority's, with TLS `VERIFIED`). The connection then accepts only a
server that one of them vouches for, and still checks the host name against it; the authorities the installation trusts by default no
longer count for that connection. Adding or replacing a certificate, or removing the last one, asks for the password again. Only the
certificate blocks are sent, not the text around them. The page of the database lists each one with its names, its fingerprint and how
long it is valid, and says in words when it has run out or will within 30 days. To trust
a company authority for every connection at once, put it into the JVM's own trust store instead (a copy of `cacerts` made with `keytool
-importcert`, used through `JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=<file>`): that is JVM-wide, so single sign-on and mail trust it
too.

### A database without a connector

Send its structure as a document, in the UI or over the API (`POST /api/v1/databases/{id}/schema-document`):

```json
{
  "complete": true,
  "schemas": [
    {
      "name": "db0",
      "tables": [
        {
          "name": "session:{id}",
          "type": "KEY_PATTERN",
          "comment": "One per signed-in browser",
          "columns": [{ "name": "user_id", "dataType": "string" }]
        }
      ]
    }
  ]
}
```

### Connect an agent

Agent access is off until an administrator turns it on under **Settings → Agent access (MCP)**, on the compose stack too. Turn it
on, create a key under **Integration clients**, and:

```sh
claude mcp add --transport http hypatia http://localhost:8092/integration/mcp --header "Authorization: Bearer <key>"
```

Then ask, for example: *read the docs in this repository and describe the tables of the shop database in Hypatia*.

Or: *read the code of this repository and record in Hypatia which columns its data comes from*. The agent asks Hypatia for the method
to follow. With a key that needs approval, what it enters waits until a person approves it. Run it again later and it sends only what
changed.

A key has one of three scopes:

- **Read**: the agent reads the catalog and changes nothing.
- **Write, with approval**: descriptions, origins, classifications, owners, links and references to Toadie wait on the **Suggestions** page until a person approves them.
- **Write, without approval**: they apply at once.

Both write scopes can import a schema, which applies at once and is not reviewed. With approval, an import brings the structure and the
foreign keys only: comments and lineage (`derivedFrom`) are left out and counted in the answer, so that the agent can suggest them.

## Configuration

Every setting is an environment variable with its default and reason in
[application.yaml](server/src/main/resources/application.yaml). A production deployment (`KTOR_DEVELOPMENT=false`) must set `POSTGRES_PASSWORD`,
`JWT_SECRET`, `DATA_ENCRYPTION_KEY` and `ADMIN_INITIAL_PASSWORD`, and refuses to start on a blank or demo value. Mail is set in the
app ("Mail" above), and so are
single sign-on over OpenID Connect and whether agent access and telemetry are on (**Settings**). Keep
`DATA_ENCRYPTION_KEY` with your backups: it encrypts the passwords of the catalogued databases, each sealed with the settings of its
connection, the key of Toadie, sealed with its server address, the password of the mail server and the two client secrets of single
sign-on (as entered and in use), each sealed with the settings it belongs to (on a local stack see "Keys" below). On a PostgreSQL of
your own set a `temp_file_limit`, so that a heavy query cannot fill its disk ([persistence.md](.claude/docs/persistence.md)
"Temporary files"). Kubernetes manifests are in `k8s/`; the rules of single sign-on are in
[security.md](.claude/docs/security.md) "SSO login (OIDC)".

Hypatia works with [Toadie](https://github.com/liveweird/toadie) without any setting of its deployment: an administrator sets the
connection in the app, under **Integration clients**, on the card **Reading Toadie**, and a change takes effect at once, without a
restart. Two things can be set there, together or each alone:

- **Address for links**: the address of Toadie that people's browsers reach, such as `https://toadie.example.com` (absolute http or
  https; a path prefix is fine; no user name, query or fragment). Where it is set, an asset page has a Toadie card: "this database,
  schema or table is the same as, or is used by, that entity of Toadie", each a link that opens the entity there. Hypatia only draws
  the link and never fetches that address. Without it the references are kept and served, and the page shows no card.
- **Reading Toadie**: Hypatia keeps its own copy of the names, teams and relations of its entities. It is off until connected. From
  that copy the card also says who uses what an asset is the same as, with their teams; **Relations that mean use**, in the same form,
  says which relations of Toadie count (`uses`, `produces_datasets` and `consumes_datasets` at first), and a change counts at once.

To connect:

1. In Toadie, switch its integration endpoint on (`INTEGRATION_ENABLED=true`) and create an integration key with the scope `read`, for
   Hypatia alone (Toadie limits requests per key).
2. In Hypatia, open **Integration clients** and choose **Connect Toadie**. Fill in the **Server address**, which is Toadie as the
   Hypatia server reaches it (with both in Docker on one machine `http://host.docker.internal:8081`; `https` in production, plain
   `http` is taken in development mode only), the **Address for links**, the **API key** from step 1, how often to read, and switch
   **Read Toadie** on.
3. Press **Test connection**, then **Save**.

The key is stored encrypted with `DATA_ENCRYPTION_KEY` and is never shown again: leave the field blank to keep it. A changed server
address asks for the key again ([security.md](.claude/docs/security.md) "Reading Toadie"). `GET /api/v1/toadie` then says when Toadie
was last read and what went wrong, and an administrator can ask for a reading at once (`POST /api/v1/toadie/refresh`). A Toadie at
another address than the one read before, or one that is older (restored from a backup), is held back until an administrator accepts it:
Hypatia then takes its data and looks for the entity of every reference again, by its number and the last names it knew. One that cannot
be told stays and reads as no longer in Toadie. When it is the same Toadie that only moved to another address, do not accept it: see
"Another source" in [persistence.md](.claude/docs/persistence.md).

The way back from Toadie is a page of Hypatia at `/toadie/<blueprint>/<identifier>`, a public and stable address. Toadie shows it on its
own entity pages as a calculated property: `<hypatia address>/toadie/resource/` followed by the entity's identifier percent-encoded as one
path segment (in a blueprint, `"https://hypatia.example.com/toadie/resource/" + (.identifier | @uri)`). Following it, a signed-in person
sees which databases, schemas and tables are said to be the same as, or used by, that entity, or that nothing is linked yet, and can link
one there; a person who is not signed in comes back to the same address after signing in.

### Keys

No key or secret is committed to this repository. On a local start (`docker compose up`, `./gradlew :server:run`; development mode)
Hypatia makes the `DATA_ENCRYPTION_KEY` and the `JWT_SECRET` that you leave blank, on its first start, and keeps each in a file that only
its owner can read: in the `app-keys` volume of the compose project (`/app/keys` in the container), or in `.local/keys` (git-ignored)
for `./gradlew :server:run`. Nothing to set up. A variable you set always wins, and a deployment (production mode) never generates
anything: it refuses to start without its own keys.

The data key encrypts the passwords of the catalogued databases, the key of Toadie, the password of the mail server and the client
secrets of single sign-on, so **a backup of the database needs it too**, and the database and its key go together: `docker compose
down -v` removes both. Copy the keys out of the volume, and put them back on a new machine (before its first start; the volume is
named `<project>_app-keys`, `hypatia_app-keys` for a clone called `hypatia`; Compose warns once that a volume made with `docker
volume create` was not made by Compose, which is harmless):

```sh
(umask 077; docker run --rm -v hypatia_app-keys:/keys:ro alpine tar -C /keys -cf - . > hypatia-keys.tar)                 # copy out
docker volume create hypatia_app-keys && docker run --rm -i -v hypatia_app-keys:/keys alpine sh -c \
  'tar -C /keys -xf - && chown -R 10001:10001 /keys && chmod 700 /keys && find /keys -type f -exec chmod 600 {} +' < hypatia-keys.tar            # put back
```

For `./gradlew :server:run` copy `.local/keys`. A restored database with another key keeps everything but the stored connection
passwords, the key of Toadie, the password of the mail server and the client secrets of single sign-on: each is entered again, and
single sign-on is tested again (the first start says which databases, in one warning).

**Two runners, one database.** The compose app and `./gradlew :server:run` each generate their own keys, so `:server:run` against the compose
PostgreSQL (port 5442) cannot read the connection passwords the app stored, and the other way round. Give `:server:run` the keys of the
compose volume (before its first start, or it replaces what that start made; the files stay 0600 in a 0700 directory, owned by you):

```sh
mkdir -p .local/keys && docker run --rm -v hypatia_app-keys:/keys:ro alpine tar -C /keys -cf - . | tar -C .local/keys --no-same-owner -xf - \
  && chmod 700 .local/keys && find .local/keys -type f -exec chmod 600 {} +
```

Hypatia refuses a key file that another user owns, that is a symbolic link or that others can write, and a directory that others can
write to and that it cannot make private: it says which, and never what the file holds.

**A local database made before keys were generated** was sealed with the key that used to be built in, and Hypatia no longer holds it.
It starts with the new key, one warning names the connections that cannot be read, and the old key moves them over, once, as a key
rotation: start again with it as `DATA_ENCRYPTION_KEY_PREVIOUS` (every password is re-encrypted under the generated key; then leave the
variable out again). The compose container of the old version still has its key, so before it is replaced:

```sh
old=$(docker inspect hypatia-app --format '{{range .Config.Env}}{{println .}}{{end}}' | sed -n 's/^DATA_ENCRYPTION_KEY=//p')
if [ -n "$old" ]; then DATA_ENCRYPTION_KEY_PREVIOUS=$old docker compose up -d --build   # once; the next `docker compose up` needs no variable
else echo "no old key found in the container: nothing started" >&2; fi; unset old
```

**If the compose container was already replaced** its old key is no longer in `docker inspect`, but it is in the history of
`docker-compose.yaml`, before the change that generates keys. This reads it straight into the variable, without printing it:

```sh
old=$(git show "$(git log -1 --diff-filter=A --format=%h -- server/src/main/kotlin/infra/crypto/LocalKeys.kt)^:docker-compose.yaml" \
  | sed -n 's/.*DATA_ENCRYPTION_KEY: "${DATA_ENCRYPTION_KEY:-\([0-9a-f]*\)}".*/\1/p')
if [ -n "$old" ]; then DATA_ENCRYPTION_KEY_PREVIOUS=$old docker compose up -d --build   # once
else echo "no old key found in the history: nothing started" >&2; fi; unset old
```

(`--diff-filter=A` finds the commit that added `LocalKeys.kt`, the one that removed the key from the compose file, however many commits came after.)

(For a `./gradlew :server:run` that used the default key, the old key is in the history of `application.yaml` in git, before this change.)
Everybody is signed out once, because the signing secret is new.

### Upgrading to 0.37.0

- **Save the mail settings once after the upgrade**, if mail goes to a mail server. The stored password is now tied to the sender and
  the public address too, and what an older version stored does not open any more. Until an administrator opens **Settings → Outgoing
  mail**, checks the values, enters the password again (where the server needs one) and saves, no mail is sent: password reset is
  unavailable, and **whoever signs in with a mailed code cannot sign in**. Where mail is off, the warning in the app about the stored
  settings stays until mail is switched on and saved.
- **Before upgrading**, make sure that one administrator can sign in without a mailed code (switch **Email MFA** off for the account
  under **Users**, or use single sign-on), and switch it on again afterwards. If it is too late for that, use the statement under "Mail"
  above.
- The migrations add two tables (saved filters, positions on the graph) and delete the decisions about results whose source database left
  the catalog before.
- **Going back to 0.36.0** works, and needs the mail settings saved once again there. Saved filters and positions stay in the database
  and are there again after the next upgrade.

### Upgrading to 0.36.0

- **Single sign-on is set in the app.** `SSO_ENABLED`, `SSO_LABEL`, `SSO_ISSUER`, `SSO_CLIENT_ID`, `SSO_CLIENT_SECRET`,
  `SSO_REDIRECT_URI`, `SSO_POST_LOGOUT_REDIRECT_URI`, `SSO_SCOPES` and `SSO_ALLOWED_EMAIL_DOMAINS` are no longer read, and nothing is
  copied from them. A start names those that are still set.
- **Single sign-on is off after the upgrade**, also where it was on. It comes back when an administrator who has a password fills in
  **Settings → Single sign-on**, presses **Test sign-in** and then switches it on. Until then people who have no password cannot sign
  in.
- **Before upgrading**, make sure that one administrator has a password and can sign in with it. Note the values of your variables, and
  have the client secret at hand (your identity provider shows it, or makes a new one).
- **Set the public address first** (**Settings → Outgoing mail**), the address people open Hypatia at. It works without a mail server.
  Register at your identity provider, exactly:
  - redirect address: `<public address>/api/v1/login/sso/callback`,
  - sign-out address: `<public address>/login`.
- **Accounts are no longer created at a first sign-in** unless you switch that on in the form, where it is off at first.
- **Going back to 0.35.1** works on the upgraded database, and that version reads the variables again. Keep them until single sign-on
  works in the app: they are the way back when nobody can sign in with a password. With them set, 0.35.1 offers single sign-on as they
  say, whatever was switched off or narrowed in the app, and creates an account at every first sign-in.
- **Delete the old values when single sign-on works in the app**, from your `.env` or compose override, the client secret above all. On
  Kubernetes, from the Secret and the ConfigMap (a key that is not there is left alone):

  ```sh
  kubectl -n hypatia patch secret hypatia-secrets --type merge -p '{"data":{"SSO_CLIENT_SECRET":null}}'
  kubectl -n hypatia patch configmap hypatia-config --type merge -p '{"data":{"SSO_ENABLED":null,"SSO_LABEL":null,"SSO_ISSUER":null,"SSO_CLIENT_ID":null,"SSO_REDIRECT_URI":null,"SSO_POST_LOGOUT_REDIRECT_URI":null,"SSO_SCOPES":null,"SSO_ALLOWED_EMAIL_DOMAINS":null}}'
  ```

### Upgrading to 0.35.0

- **Agent access and telemetry are switched in the app.** `INTEGRATION_ENABLED` and `TELEMETRY_ENABLED` are no longer read, and
  nothing is copied from them. A start names those that are still set.
- **Agent access is off after the upgrade, so agents stop** until an administrator turns it on once, under **Settings → Agent access
  (MCP)**. Their keys are kept.
- **Telemetry is on after the upgrade**, also where `TELEMETRY_ENABLED` was `false`: turn it off again under **Settings → Telemetry**.
- **Delete the old values** from your `.env` or compose override, and on Kubernetes from the ConfigMap, where they are there (a key
  that is not there makes the command fail and change nothing):

  ```sh
  kubectl -n hypatia patch configmap hypatia-config --type json -p '[{"op":"remove","path":"/data/INTEGRATION_ENABLED"}]'
  ```

### Upgrading to 0.34.0

- **Mail is set in the app.** `MAIL_TRANSPORT`, `MAIL_FROM`, `MAIL_APP_URL` and the `SMTP_…` variables are no longer read, and nothing
  is copied from them. Until an administrator fills in **Settings → Outgoing mail** ("Mail" above), a production deployment sends no
  mail: password reset is unavailable, and **whoever signs in with a mailed code cannot sign in**.
- **Before upgrading a production deployment**, make sure that one administrator can sign in without a mailed code (switch **Email
  MFA** off for the account under **Users**, or use single sign-on). Afterwards fill in the form, send the test mail, and switch it on
  again. If it is too late for that, use the statement under "Mail" above.
- **Delete the old values.** Nothing uses them any more, the password above all. On Kubernetes, where they are there (a key that is not
  there makes the command fail and change nothing, so leave it out):

  ```sh
  kubectl -n hypatia patch secret hypatia-secrets --type json \
    -p '[{"op":"remove","path":"/data/SMTP_USER"},{"op":"remove","path":"/data/SMTP_PASSWORD"}]'
  kubectl -n hypatia patch configmap hypatia-config --type json -p '[{"op":"remove","path":"/data/MAIL_APP_URL"}]'
  ```

### Upgrading to 0.28.1

- **The connection to Toadie is set in the app.** `TOADIE_BROWSER_URL`, `TOADIE_ENABLED`, `TOADIE_BASE_URL`,
  `TOADIE_API_KEY` and `TOADIE_REFRESH_SECONDS` are no longer read and can be removed. Until an administrator connects Toadie again
  (**Integration clients**, **Connect Toadie**), pages show nothing about it and it is not read; the copy and the references stay.
- **Delete the old key.** Nothing uses `TOADIE_API_KEY` any more: remove it from your `.env`, and on Kubernetes from the Secret
  `hypatia-secrets` if it is there:

  ```sh
  kubectl -n hypatia patch secret hypatia-secrets --type json -p '[{"op":"remove","path":"/data/TOADIE_API_KEY"}]'
  ```

### Upgrading to 0.25.1

- PostgreSQL gets a `temp_file_limit` from `docker-compose.yaml` and `k8s/postgres-deployment.yaml`, so its container has to be recreated
  from the new files (`docker compose up -d --build` does; the data stays in its volume). On a PostgreSQL of your own, set it once as a
  superuser: `ALTER ROLE <role> SET temp_file_limit = '512MB'`. Without it everything works as before, unprotected.

### Upgrading to 0.25.0

- **Take a backup first** (database and `DATA_ENCRYPTION_KEY`; [BACKUP-RESTORE.md](k8s/BACKUP-RESTORE.md)).
- Existing API keys go on seeing and changing every database, as before.
- **Before going back to an older version, revoke the keys that are limited to some databases.** An older version starts on the newer
  database and does not know the limits: without a word, such a key would again reach every database, and a `trusted` one would
  change them.

### Upgrading to 0.4.0

- **Take a backup first** (database and `DATA_ENCRYPTION_KEY`; [BACKUP-RESTORE.md](k8s/BACKUP-RESTORE.md)).
- **The stored passwords of connections have to be entered again.** From this version a password opens only with the settings it was
  stored with (engine, host, port, user, TLS mode, the certificates a connection trusts), and what an older version stored does not.
  Nothing is lost but the passwords, and the app starts as usual. An administrator sees which: the first start logs one warning with the
  number and the ids of the databases, and each such connection shows a red "has to be entered again" mark until its password is
  entered; a connection test or an import of it says so and connects to nobody. Before entering a password, check the engine, server,
  port, user, protection and certificates of the connection: it may have been changed outside Hypatia.
- **Going back to an older version needs the backup.** The older version can read neither the passwords entered after this upgrade,
  nor a run that this version stored as `PASSWORD_UNREADABLE`. Restoring the backup is the way back.
- `DATA_ENCRYPTION_KEY_PREVIOUS` is only for rotating the key, as before. It does not bring the old passwords back.

## Develop

Kotlin with Ktor, Exposed and PostgreSQL; React with Mantine. [CLAUDE.md](CLAUDE.md) has the commands, the architecture and a map of the
documentation. [BACKLOG.md](BACKLOG.md) lists what is open.

## Licence

See [LICENSE](LICENSE).
