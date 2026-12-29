# Backlog

Open work only. What exists is described in [README.md](README.md), the [changelog](web/src/changelog/entries.ts) and `.claude/docs/`.

Every item opens with a tag: `[next]`, `[todo]` (confirmed), `[new]` (proposed, not confirmed), `[parked]` (waits for a trigger) or
`[blocked]`. Claude adds items as `[new]`; only the user promotes them.

## Integrations

- [new] **A suggested reference to Toadie follows a rename.** One that waits keeps the names the agent gave. When the entity is renamed in
  Toadie meanwhile, it reads "Changed since", and the agent has to suggest it again.
- [new] **Edit the note of a suggested reference to Toadie while approving it**, as a description can be edited. Today it is approved as it
  is or rejected.
- [new] **Names of Toadie read out by a limited key.** `get_asset` tells a key that sees only some databases how many use an entity, not
  who, but `toadieUsers` in `run_query` with `STARTS WITH` or `=~` gives the names letter by letter. Allow such a key whole names only.
- [new] **"Approve anyway" passes a condition that arose while the dialog was open.** A person who opened it for one reason and presses it
  also passes another that came up meanwhile, of any kind of suggestion: a reference to Toadie or a link that somebody took off in those
  seconds comes back. The request could say which condition was seen.
- [new] **How many owners wait for a decision**, on the overview and beside the menu entry, as for suggestions.
- [new] **A word before approving a suggested owner that differs from Toadie's.** The approval makes a new question today, and the dialog
  does not say so.
- [new] **At most about 20 mentions of an owner in one query.** Each keeps a copy of the map of Toadie's owners in PostgreSQL until the query
  ends: a query of the greatest length takes 170 MB with 5,000 links to Toadie and 340 MB with 20,000, and four may run at once.
- [new] **A reference added while Toadie is away.** It takes the entity that had the name at the last reading. When that entity was renamed
  since and another took its name, a pasted address meant the other one. The picker of the search could send the entity it picked, and typed
  or pasted names could wait for the next reading.
- [new] **Two references of one asset that turn out to mean one entity.** The later one reads "No longer in Toadie", though the entity is
  there and the other reference shows it. It deserves words of its own, and could come back as soon as the other one is removed.
- [new] **"It is the same Toadie at a new address" in the connection's form**, instead of the SQL statement of
  `.claude/docs/persistence.md` "Toadie copy (V27)": a changed server address is held back as another source today.
- [new] **The sign-in exchange with the identity provider can be sent twice.** Its HTTP client repeats a POST after a `503` with `Retry-After: 0`, although "no retries" is documented; the same host gets it. `OperatorHttp.postJson` already sends once; `postForm` should too.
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
- [new] **Remove old decided suggestions** after a time. They all stay, because a rejected one must not come back.
- [new] **The note of a link that an ordinary approval removes.** The list, a bulk approval and the keyboard do not show it, only the dialog
  does, and "Link removed" in the history does not carry it, so it can be lost without anybody having seen it.

## Finding things

- [new] **Decisions whose source left the catalog with its database.** They can never apply again and no list shows them. Delete them with that
  database (the decision would then share both databases, as a link does), or show them by path.
- [new] **Clear several decisions that no longer apply at once**, as results are settled together.
- [new] **Paths with something to check beyond the 500 listed.** The switch narrows the listed paths; a search that judges before it lists needs
  limits of its own.
- [new] **Classifications on flows that name no columns.** They are not checked today, because nothing says which column went.
- [new] **A path alone in the picture**: "Show in the picture" opens the tables of the path one by one, and not every table within its steps.
- [new] **The notes of a path on a table with more than 1,000 links**: one may be missing there, and the screen says so. It needs a read of its own.
- [new] **One picker for the link form and the Toadie dialog**: both carry a copy of what `SearchPicker` does.
- [new] **Saved filters with a name**, like Toadie's lenses. Saved queries cover part of it.
- [new] **Positions on the graph** that a person arranged and that stay.
- [new] **One list of invisible characters** for the server and the web. It needs a decision on which of them a text may keep, because some
  languages need two of them.
  Variation selectors (U+FE00 to U+FE0F, U+E0100 to U+E01EF and a few Mongolian ones) belong in that decision: they are neither
  refused nor marked, so an agent can hide text in a note or send a rejected note again that looks the same; but U+FE0F is part of
  ordinary emoji.

## Operations

- [new] **Mail, single sign-on and the switches set in the app**, by an administrator, as the connection to Toadie is: first outgoing mail with a
  test mail, then agent access over MCP and telemetry, then single sign-on, where a wrong value can keep people from signing in. The
  database's own access, `DATA_ENCRYPTION_KEY`, `JWT_SECRET` and what the process needs to start stay outside the database.
- [new] **An interrupted browser test run can make the next one stop a stack it did not start.** `e2e/global-teardown.ts` goes by a marker file
  that an interrupted run leaves behind, and would then run `docker compose down` on whatever is there (the volume of the project
  `hypatia` is kept). What this run started should decide.
- [new] **The list of results to check with millions of them.** One classification that reaches 2 million results takes 8 to 12 s to a page and is
  answered `400`.
- [new] **Pin the memory of four lineage reads at the cap** in the heap tests: the figures behind the limit come from a temporary test.
- [blocked] **OpenTelemetry 1.69 with its Ktor instrumentation.** Waits for opentelemetry-java-instrumentation 2.35.0 on Maven Central; then bump the
  SDK, `opentelemetry-ktor` and semconv together and regenerate the locks and checksums. The SDK alone breaks startup (Dependabot #7, closed; #16, open).
- [new] **A fair share of the agents' requests.** All keys together have four at once, so one busy key can keep the others waiting without
  passing its own limit. And only `run_query` and `list_links` stop
  their work in the database after 5 s; the other reads may go on for 30 s and answer only then.
- [new] **Deleting a database while another one is being imported** can still wait 30 seconds and fail with a general error: both settle links
  between databases under one lock (`hypatia.asset_links`).
- [new] **Remove deleted databases for good** after a time. Their rows stay, and a catalog that lost many large ones gets slower.
- [new] **Mail settings from the ConfigMap** in Kubernetes. An unset key would fall back to a transport that production refuses, so it
  needs a decision on the default.
- [new] **Restoring a backup as ready commands**, and whether the repository ships a scheduled backup for Kubernetes.
- [new] **Known weaknesses in npm packages stop a build**, as for Gradle. It can turn a build red for reasons outside this repository.
- [new] **Who sees that an import is scheduled, and by whom.** Everybody who is signed in does today.
- [new] **The server tests on GitHub take 16 to 18 minutes**, 13 at 0.29.0, and a slow machine needed more than 20. The build could run them in
  two processes there, as `-PtestForks` does here.
