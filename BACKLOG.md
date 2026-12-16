# Backlog

Open work only. What exists is described in [README.md](README.md), the [changelog](web/src/changelog/entries.ts) and `.claude/docs/`.

Every item opens with a tag: `[next]`, `[todo]` (confirmed), `[new]` (proposed, not confirmed), `[parked]` (waits for a trigger) or
`[blocked]`. Claude adds items as `[new]`; only the user promotes them.

## Integrations

- [new] **Toadie.** References both ways between a catalogued database or schema and the entities of Toadie that use it. Planned by the user
  for one of the next releases; needs a decision on which side stores the reference.
- [new] **GraphQL API** for other applications, as Toadie has.

## Importing

- [new] **Scheduled re-import.** A connection is imported on demand only. An interval per database, and a notice when an import finds
  changes.
- [new] **Redis connector.** Derive key patterns and types by scanning keys. Keys can hold personal data, so it needs a decision on what may be
  read and kept. Until then Redis comes in as a document.
- [new] **More connectors**: MySQL or MariaDB, SQL Server, Oracle, MongoDB.
- [new] **Column lineage of views.** Views bring lineage between tables; the columns would have to come from the view's query.
- [new] **Values of enum types**, as part of the structure.

## Metadata

- [new] **Suggestions to confirm.** Let an agent's entries wait for a person's approval instead of applying at once.
- [new] **Owner or team** of a database, schema or table.
- [new] **Ask before leaving an unsaved description.** Closing the tab asks, a click on a link in the app does not: that needs React
  Router's data router, as Lettuce has (`DiscardGuard`).

## Finding things

- [new] **Saved and shareable filters** on the lists and the graph, like Toadie's lenses. Each page remembers its filters per person, but
  there is no link to send. Queries on the graph have one, and saved queries cover part of the rest.
- [new] **Positions on the graph** that a person arranged and that stay.
- [new] **Faster name search** with a trigram index, if a catalog grows beyond what a scan answers quickly.

## Operations

- [new] **Telemetry panel** for administrators, as Toadie has.
- [new] **A fair share of queries.** Four run at once in the whole process, so one person or one agent can take them all.
- [new] **Network policies** for Kubernetes: only the app reaches PostgreSQL, only the ingress reaches the app.
- [new] **Remove deleted databases for good** after a time. Their rows stay, and a catalog that lost many large ones gets slower.
