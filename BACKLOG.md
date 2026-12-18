# Backlog

Open work only. What exists is described in [README.md](README.md), the [changelog](web/src/changelog/entries.ts) and `.claude/docs/`.

Every item opens with a tag: `[next]`, `[todo]` (confirmed), `[new]` (proposed, not confirmed), `[parked]` (waits for a trigger) or
`[blocked]`. Claude adds items as `[new]`; only the user promotes them.

## Integrations

- [new] **More of Toadie.** The links both ways exist. Not built: filtering and querying by them, agents reading or suggesting them, and
  reading Toadie itself (names in place of identifiers, renames, who uses a database according to Toadie, owners that follow its teams).
- [new] **GraphQL API** for other applications, as Toadie has.

## Importing

- [new] **Redis Cluster and Sentinel.** The connector reads one standalone server and says so when `INFO` reports another mode. A cluster
  needs `SCAN` on every primary and follows `MOVED`.
- [new] **Redis without a password.** The connector needs one, because `AUTH` is the only thing that gets the connection checked. A Redis
  on a private network with no `requirepass` cannot be catalogued yet.
- [new] **Field names of Redis streams.** Only hashes and RedisJSON documents have columns. A stream's field names need `XRANGE`, which
  returns values with them.
- [new] **Redis: known words only from connection imports.** On a scan that stops early a word the catalog already has stays
  literal; that should count only patterns a connection import made, not ones entered from a document, so guesses reveal nothing.
- [new] **More connectors**: SQL Server, Oracle, MongoDB.
- [new] **Column lineage of ClickHouse views.** They bring lineage between tables only: ClickHouse returns a view's query as it was
  typed, so reading its columns takes a real SQL parser.
- [new] **Computed columns of recursive queries.** What the further rounds of a recursive common table expression do to a value is not seen,
  so `n + 1` can show as copied as is.
- [new] **A certificate that is exactly the server's, whatever name it carries.** MySQL 8 makes itself one without the server's name; one
  that was pasted and is the one presented could do without the check of the name.
- [new] **Show which certificate a server presents**, so that an administrator compares it instead of fetching it by hand.
- [new] **Certificates that run out soon**: a mark on the list of databases and a mail before the import fails.
- [new] **A CA bundle for the deployment**, ported from Flow's `CaBundle.kt`, for an authority that many connections share. Today it is the
  trust store of the JVM, or the certificate pasted into each connection.
- [new] **A PostgreSQL with TLS in the compose stack**, so that the browser journeys show a verified connection.
- [new] **MySQL hosts with an underscore over TLS.** The driver cannot name such a host in the handshake, so the import ends as failed
  without saying that TLS is the reason, and its socket stays open until the garbage collector finds it.
- [new] **More versions in the tests.** MySQL is tested on 8.4 and MariaDB on 11.8 only.
- [new] **A limit on notices from PostgreSQL.** A hostile server can send any number of them, and the driver keeps them in memory.

## Metadata

- [new] **Deciding more suggestions at once**: everything a filter finds, or everything of one key, also when the key is revoked. Today a
  decision covers what was selected.
- [new] **Suggestions where people already look**: a marker and a filter on the lists of tables and columns, suggested links in the graph,
  and an email that says what waits.
- [new] **Taking a decision back**: an agent withdraws its suggestion, a person reopens one that was rejected.
- [new] **Who may approve.** Anybody who is signed in can; a right of its own would narrow it.
- [new] **Limits for keys**: which databases a key may see and change, and another scope without a new key.
- [new] **Remove old decided suggestions** after a time. They all stay, because a rejected one must not come back.
- [new] **Agents suggest an owner.** They read owners only. A `write` key would suggest one and a `trusted` key set it, as with descriptions.

## Finding things

- [new] **Saved and shareable filters** on the lists and the graph, like Toadie's lenses. Each page remembers its filters per person, but
  there is no link to send. Queries on the graph have one, and saved queries cover part of the rest.
- [new] **Positions on the graph** that a person arranged and that stay.
- [new] **Faster name search** with a trigram index, if a catalog grows beyond what a scan answers quickly.
- [new] **Faster duplicates page** with an index on the folded column name, for catalogs of a hundred thousand columns and more.
- [new] **One list of invisible characters** for the server and the web. It needs a decision on which of them a text may keep, because some
  languages need two of them.

## Operations

- [new] **Telemetry panel** for administrators, as Toadie has.
- [new] **Network policies** for Kubernetes: only the app reaches PostgreSQL, only the ingress reaches the app.
- [new] **One damaged row does not stop a search.** A database whose engine was overwritten with SQL is left out of the list, but a search
  or a graph that finds one of its tables fails. It can only be repaired with SQL.
- [new] **Remove deleted databases for good** after a time. Their rows stay, and a catalog that lost many large ones gets slower.
- [new] **Mail settings from the ConfigMap** in Kubernetes. An unset key would fall back to a transport that production refuses, so it
  needs a decision on the default.
- [new] **Restoring a backup as ready commands**, and whether the repository ships a scheduled backup for Kubernetes.
- [new] **A build survives a download that fails.** Now and then a GitHub machine does not get Gradle's plugins while it builds the image.
  The step that tries again does not help then: three tries on one machine failed, another machine was fine. The cause is not known yet;
  a cache of the plugins between runs would avoid the download.
- [new] **Known weaknesses in npm packages stop a build**, as for Gradle. It can turn a build red for reasons outside this repository.
- [new] **Who sees that an import is scheduled, and by whom.** Everybody who is signed in does today.
