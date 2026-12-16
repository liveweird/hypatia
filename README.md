# Hypatia

A catalog of your database schemas and of what they mean. Named after the scholar of Alexandria.

A schema says that a column is called `cust_eml` and holds text. It does not say that this is a customer's address under GDPR, that a
nightly job copies it from the CRM, or that three other tables hold the same thing. Hypatia imports what the schema says and keeps the rest
beside it.

- **Import and re-import.** PostgreSQL, MySQL, MariaDB and ClickHouse over a read-only connection, by hand or on a schedule; any other database, such as Redis, from a JSON document.
  A later import adds what is new, marks what is gone and follows renames, and never touches what people added. Preview it first.
- **Metadata on every level** (database, schema, table, column): description, classifications (confidential, GDPR, PCI DSS, or your
  own), data origin, lineage, duplicates. Classify a schema and everything in it is covered.
- **Find things among thousands of tables.** An explorer tree, filters every page remembers, a graph at the level of schemas,
  tables or columns, suggestions of columns that look like duplicates, and a query language:

  ```cypher
  MATCH (c:Column) WHERE c.name =~ '.*_id' AND c.byteLength < 8 RETURN c
  MATCH (t:Table)-[:REFERENCES]->(:Table {name: 'customers'}) RETURN t
  MATCH (copy:Column)-[:DERIVED_FROM*]->(s:Column) WHERE s.classifications STARTS WITH 'gdpr' RETURN copy
  ```

- **Agents welcome.** An MCP endpoint lets Claude or another agent read the catalog and fill it in from your documentation and code. What an
  agent enters is marked as such, next to a full history of who changed what.
- **No data, ever.** Hypatia shows and stores structure and metadata only. It never reads rows.

English and Polish, light and dark.

## Run it

You need Docker.

```sh
docker compose up --build
```

Open <http://localhost:8092> and sign in as `admin@hypatia.local` with `changeme`. Mail the app sends lands in Mailpit at
<http://localhost:8032>. Everything binds to 127.0.0.1 and uses demo keys: this is not a production setup.

Then: **Databases → Add database**, enter a connection, test it, import. To try it on Hypatia's own database use host `postgres`, port
5432, database, user and password `hypatia`.

### What the database account needs

Only the right to connect. Hypatia reads PostgreSQL's system catalog, which every role may read, in a read-only transaction; give it a role
without any grant on your tables. For ClickHouse the user needs `SHOW` on the databases to import, for MySQL and MariaDB `REFERENCES`
(plus `SELECT` and `SHOW VIEW` on the views whose sources you want to see).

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

Set `INTEGRATION_ENABLED=true` (the compose stack does), create a key under **Integration clients**, and:

```sh
claude mcp add --transport http hypatia http://localhost:8092/integration/mcp --header "Authorization: Bearer <key>"
```

Then ask, for example: *read the docs in this repository and describe the tables of the shop database in Hypatia*.

A key is **Read**, **Write, with approval** (what the agent enters about assets and links through descriptions, origins, classifications and links waits until a person approves it) or **Write, without approval** (it applies at once). Importing a schema works with either write key and is never reviewed: it applies at once. With **Write, with approval** it brings the structure and the foreign keys only (what it writes there, names and type texts included, is not reviewed); its comments and lineage (`derivedFrom`) are left out, and the answer says how many, so that the agent suggests them. With **Write, without approval** it brings the comments and the lineage too.

## Configuration

Every setting is an environment variable with its default and reason in
[application.yaml](server/src/main/resources/application.yaml). A production deployment (`KTOR_DEVELOPMENT=false`) must set `POSTGRES_PASSWORD`,
`JWT_SECRET`, `DATA_ENCRYPTION_KEY`, `ADMIN_INITIAL_PASSWORD` and a mail transport, and refuses to start on the demo values. Keep
`DATA_ENCRYPTION_KEY` with your backups: it encrypts the passwords of the catalogued databases. Kubernetes manifests are in `k8s/`, single
sign-on over OpenID Connect is described in [security.md](.claude/docs/security.md).

## Develop

Kotlin with Ktor, Exposed and PostgreSQL; React with Mantine. [CLAUDE.md](CLAUDE.md) has the commands, the architecture and a map of the
documentation. [BACKLOG.md](BACKLOG.md) lists what is open.

## Licence

See [LICENSE](LICENSE).
