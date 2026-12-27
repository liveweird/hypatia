# Backlog

Open work only. What exists is described in [README.md](README.md), the [changelog](web/src/changelog/entries.ts) and `.claude/docs/`.

Every item opens with a tag: `[next]`, `[todo]` (confirmed), `[new]` (proposed, not confirmed), `[parked]` (waits for a trigger) or
`[blocked]`. Claude adds items as `[new]`; only the user promotes them.

## Integrations

- [new] **More of Toadie.** Agents reading or suggesting the links, and reading Toadie itself (names in place of identifiers, renames, who
  uses a database according to Toadie, owners that follow its teams).
- [parked] **GraphQL API** for other applications, as Toadie has.

## Importing

- [parked] **Redis Cluster and Sentinel.** The connector reads one standalone server and says so when `INFO` reports another mode. A cluster
  needs `SCAN` on every primary and follows `MOVED`.
- [new] **Field names of Redis streams.** Only hashes and RedisJSON documents have columns. A stream's field names need `XRANGE`, which
  returns values with them.
- [parked] **More connectors**: SQL Server, Oracle, MongoDB.
- [new] **Column lineage of ClickHouse views.** They bring lineage between tables only: ClickHouse returns a view's query as it was
  typed, so reading its columns takes a real SQL parser.
- [new] **Computed columns of recursive queries.** What the further rounds of a recursive common table expression do to a value is not seen,
  so `n + 1` can show as copied as is.
- [new] **A certificate that is exactly the server's, whatever name it carries.** MySQL 8 makes itself one without the server's name; one
  that was pasted and is the one presented could do without the check of the name.
- [new] **A CA bundle for the deployment**, ported from Flow's `CaBundle.kt`, for an authority that many connections share. Today it is the
  trust store of the JVM, or the certificate pasted into each connection.
- [next] **A connection test beside the largest import.** A test of a server that floods it, while the largest database `SchemaLimits`
  allows is imported, takes the heap to 232 to 240 MiB, above the 216 MiB line, though the server survives (`security.md` "Heap
  layout"). Choose: a test takes its turn too, as imports do, or smaller limits.
- [next] **Two people about one rejection.** Reopening does not notice that somebody reopened and rejected the suggestion again meanwhile: the
  newer reason is lost. The same holds for clearing a decision that applies again. The request would name what the person saw.
- [todo] **Who may approve.** Anybody who is signed in can; a right of its own would narrow it.
- [todo] **Limits for keys**: which databases a key may see and change, and another scope without a new key.
- [new] **Remove old decided suggestions** after a time. They all stay, because a rejected one must not come back.

## Finding things

- [new] **Decisions whose source left the catalog with its database.** They can never apply again and no list shows them. Delete them with that
  database (the decision would then share both databases, as a link does), or show them by path.
- [new] **Clear several decisions that no longer apply at once**, as results are settled together.
- [new] **Paths with something to check beyond the 500 listed.** The switch narrows the listed paths; a search that judges before it lists needs
  limits of its own.
- [new] **What a column is a source of, on its page**: the results that are to check because of it. The page shows it as a result only.
- [new] **Classifications on flows that name no columns.** They are not checked today, because nothing says which column went.
- [new] **A path alone in the picture**: "Show in the picture" opens the tables of the path one by one, and not every table within its steps.
- [new] **The notes of a path on a table with more than 1,000 links**: one may be missing there, and the screen says so. It needs a read of its own.
- [new] **One picker for the link form and the Toadie dialog**: both carry a copy of what `SearchPicker` does.
- [new] **Lineage that an application makes.** A database only declares that of its views. An agent reads the application's code and suggests
  the rest over MCP, starting with Lettuce.
- [new] **Saved filters with a name**, like Toadie's lenses. Saved queries cover part of it.
- [new] **Positions on the graph** that a person arranged and that stay.
- [new] **One list of invisible characters** for the server and the web. It needs a decision on which of them a text may keep, because some
  languages need two of them.

## Operations

- [next] **Long lists of ids in statements.** `bindAnyId` casts the list for every row it filters: 14.6 s against 0.7 s, measured on one statement
  with 1,250 ids over 400,000 rows. The paths read avoids it; `LineageService.among` and others may pay the same.
- [new] **The list of results to check with millions of them.** One classification that reaches 2 million results takes 8 to 12 s to a page and is
  answered `400`.
- [next] **"Rightly lacks" in the server's words.** The contract, the docs and two server messages still say it; the screen says "does not need".
- [next] **`web/CLAUDE.md` split by topic.** It is 119 KB, and an agent that needs one paragraph reads all of it. A short guide that links to a document
  for each topic, as `.claude/docs` does for the server.
- [new] **Pin the memory of four lineage reads at the cap** in the heap tests: the figures behind the limit come from a temporary test.
- [blocked] **OpenTelemetry 1.69 with its Ktor instrumentation.** Waits for opentelemetry-java-instrumentation 2.35.0 on Maven Central; then bump the
  SDK, `opentelemetry-ktor` and semconv together and regenerate the locks and checksums. The SDK alone breaks startup (Dependabot #7, closed; #16, open).
- [new] **Remove deleted databases for good** after a time. Their rows stay, and a catalog that lost many large ones gets slower.
- [new] **Mail settings from the ConfigMap** in Kubernetes. An unset key would fall back to a transport that production refuses, so it
  needs a decision on the default.
- [new] **Restoring a backup as ready commands**, and whether the repository ships a scheduled backup for Kubernetes.
- [new] **Known weaknesses in npm packages stop a build**, as for Gradle. It can turn a build red for reasons outside this repository.
- [new] **Who sees that an import is scheduled, and by whom.** Everybody who is signed in does today.
