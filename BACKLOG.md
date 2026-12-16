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

## Metadata

- [new] **Suggestions to confirm.** Let an agent's entries wait for a person's approval instead of applying at once.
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
