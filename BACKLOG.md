# Backlog

Open work only. What exists is described in [README.md](README.md), the [changelog](web/src/changelog/entries.ts) and `.claude/docs/`.

Every item opens with a tag: `[next]`, `[todo]` (confirmed), `[new]` (proposed, not confirmed), `[parked]` (waits for a trigger) or
`[blocked]`. Claude adds items as `[new]`; only the user promotes them.

## Integrations

- [next] **Filter and query by links to Toadie**, on the lists, the graph and in the query language: what is linked to an entity, and what
  is linked to none.
- [new] **More of Toadie.** Agents reading or suggesting the links, and reading Toadie itself (names in place of identifiers, renames, who
  uses a database according to Toadie, owners that follow its teams).
- [new] **GraphQL API** for other applications, as Toadie has.

## Importing

- [new] **Redis Cluster and Sentinel.** The connector reads one standalone server and says so when `INFO` reports another mode. A cluster
  needs `SCAN` on every primary and follows `MOVED`.
- [next] **Redis without a password.** The connector needs one, because `AUTH` is the only thing that gets the connection checked. A Redis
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
- [new] **A CA bundle for the deployment**, ported from Flow's `CaBundle.kt`, for an authority that many connections share. Today it is the
  trust store of the JVM, or the certificate pasted into each connection.
- [new] **MySQL hosts with an underscore over TLS.** The driver cannot name such a host in the handshake, so the import ends as failed
  without saying that TLS is the reason, and its socket stays open until the garbage collector finds it.
- [new] **Import mails that can come twice.** A mail server that takes a mail and answers too late counts as a failure, so the notice about
  a certificate goes out again with the next import. The mail about suggestions already tells the two apart (`Mailer.sendOnce`).
- [new] **More versions in the tests.** MySQL is tested on 8.4 and MariaDB on 11.8 only.
- [next] **A PostgreSQL server cannot fill the driver's type cache.** The guard should refuse a RowDescription with a non-text format or a
  type oid outside those the connector's selects return (pinned against a real PostgreSQL), so a hostile server cannot make the
  driver's `TypeInfoCache` keep names of its choosing.
- [next] **The heap of an import that plans while two hostile connections flood.** Measure it, then bound it: by the figures in `security.md`
  it is some 233 to 261 MiB of 256, and a connection test shares the pool of the readers but takes no import permit.
- [new] **Fewer round trips for view rules.** At `RULES_AT_ONCE` 3 they cost about three times as many; fetch short rules in larger
  batches and only the long ones three at a time.

## Metadata

- [next] **Suggested links on the graph.** The lists mark and filter what waits, and an email says how much; the graph shows confirmed
  links only.
- [new] **Taking a decision back**: an agent withdraws its suggestion, a person reopens one that was rejected.
- [new] **Who may approve.** Anybody who is signed in can; a right of its own would narrow it.
- [new] **Limits for keys**: which databases a key may see and change, and another scope without a new key.
- [new] **Remove old decided suggestions** after a time. They all stay, because a rejected one must not come back.
- [next] **Agents suggest an owner.** They read owners only. A `write` key would suggest one and a `trusted` key set it, as with descriptions.

## Finding things

- [next] **Shareable filters**: the filters of a list and the graph in the address of the page, so that a view can be bookmarked or sent.
- [new] **Saved filters with a name**, like Toadie's lenses. Saved queries cover part of it.
- [new] **Positions on the graph** that a person arranged and that stay.
- [new] **One list of invisible characters** for the server and the web. It needs a decision on which of them a text may keep, because some
  languages need two of them.

## Operations

- [new] **Remove deleted databases for good** after a time. Their rows stay, and a catalog that lost many large ones gets slower.
- [new] **Mail settings from the ConfigMap** in Kubernetes. An unset key would fall back to a transport that production refuses, so it
  needs a decision on the default.
- [new] **Restoring a backup as ready commands**, and whether the repository ships a scheduled backup for Kubernetes.
- [new] **A build survives a download that fails.** Now and then a GitHub machine does not get Gradle's plugins while it builds the image.
  The step that tries again does not help then: three tries on one machine failed, another machine was fine. The cause is not known yet;
  a cache of the plugins between runs would avoid the download.
- [new] **Known weaknesses in npm packages stop a build**, as for Gradle. It can turn a build red for reasons outside this repository.
- [new] **Who sees that an import is scheduled, and by whom.** Everybody who is signed in does today.
