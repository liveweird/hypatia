# Backlog

Open work only. What exists is described in [README.md](README.md), the [changelog](web/src/changelog/entries.ts) and `.claude/docs/`.

Every item opens with a tag: `[next]`, `[todo]` (confirmed), `[new]` (proposed, not confirmed), `[parked]` (waits for a trigger) or
`[blocked]`. Claude adds items as `[new]`; only the user promotes them.

## Integrations

- [new] **Toadie.** References both ways between a catalogued database or schema and the entities of Toadie that use it. Planned by the user
  for one of the next releases; needs a decision on which side stores the reference.
- [new] **GraphQL API** for other applications, as Toadie has.

## Importing

- [new] **Redis connector.** Derive key patterns and types by scanning keys. Keys can hold personal data, so it needs a decision on what may be
  read and kept. Until then Redis comes in as a document.
- [new] **More connectors**: SQL Server, Oracle, MongoDB.
- [new] **Column lineage of ClickHouse views.** They bring lineage between tables only: ClickHouse returns a view's query as it was
  typed, so reading its columns takes a real SQL parser.
- [new] **Computed columns of recursive queries.** What the further rounds of a recursive common table expression do to a value is not seen,
  so `n + 1` can show as copied as is.
- [todo] **MySQL passwords over unverified TLS.** With `caching_sha2_password` and a certificate that is not verified, an impostor of the
  server can get the password. Decide whether to refuse it or to warn in the form.
- [new] **MySQL hosts with an underscore over TLS.** The driver cannot name such a host in the handshake, so the import ends as failed
  without saying that TLS is the reason, and its socket stays open until the garbage collector finds it.
- [new] **A line in the release notes of 0.3.0 about MySQL and MariaDB.** A verified connection to an IP address now needs the address among
  the certificate's alternative names; the common name no longer does, and such an import ends with a TLS failure.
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
- [new] **Owner or team** of a database, schema or table.

## Finding things

- [new] **Saved and shareable filters** on the lists and the graph, like Toadie's lenses. Each page remembers its filters per person, but
  there is no link to send. Queries on the graph have one, and saved queries cover part of the rest.
- [new] **Positions on the graph** that a person arranged and that stay.
- [new] **Faster name search** with a trigram index, if a catalog grows beyond what a scan answers quickly.

## Operations

- [new] **Telemetry panel** for administrators, as Toadie has.
- [new] **Network policies** for Kubernetes: only the app reaches PostgreSQL, only the ingress reaches the app.
- [new] **Remove deleted databases for good** after a time. Their rows stay, and a catalog that lost many large ones gets slower.
