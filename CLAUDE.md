# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Product

Hypatia is a catalog of database schemas. It imports the structure of real databases (PostgreSQL, ClickHouse, MySQL and MariaDB over a
connection, Redis and anything else as a document), keeps it in step with them, and adds what a schema cannot say about itself:

- what the data means (descriptions) and what rules apply to it (**classifications**: confidential, GDPR, PCI DSS, …),
- where it comes from (**origin**: manual input, API import, calculated, …) and from which other columns or tables (**lineage**),
- which columns hold the same data (**duplicates**).

People enter this in the UI, agents over MCP. Both go through the same services and leave the same history.

**Hypatia never shows or stores the data itself**, only structure and metadata. No feature may read rows, sample values, or keep them in a
log, a comment or an error message. A default expression or a check constraint is structure; a row is not.

Brand: Tyrian purple (the `hypatia` tuple in `web/src/theme.ts`). The logo is the head of a young Greek woman in the manner of a
red-figure amphora (`web/public/logo-*.svg`, `favicon.svg`).

## Where to read, by task

| Task | Read |
|---|---|
| Anything about databases, assets, links, classifications, imports | `.claude/docs/catalog-model.md` |
| The query language | `.claude/docs/query-language.md` |
| MCP tools, integration keys | `.claude/docs/integration-api.md` |
| Where server code lives, adding a feature | `.claude/docs/package-layout.md` |
| Migrations, locks, the connection pool | `.claude/docs/persistence.md` |
| REST API | `api-guidelines/API-GUIDELINES.md`, "The OpenAPI contract" below, `.claude/docs/list-endpoints.md` for lists |
| Who may do what | `.claude/docs/authorization.md` |
| Sign-in, secrets, connections to other systems | `.claude/docs/security.md` |
| Audit events, logs, metrics | `.claude/docs/observability.md` |
| Any test | `.claude/docs/testing.md` |
| The SPA | `web/CLAUDE.md`, whose table names the document of each topic (`.claude/docs/web/`) |
| End-to-end tests | `e2e/README.md`, `e2e/scenarios/README.md` |
| Dependencies | `.claude/docs/dependency-reproducibility.md` |

**One home per rule**: link to it, never restate it. When a document and the executable configuration disagree, the configuration wins and
the document is fixed in the same change.

## Commands

The Gradle wrapper is `./gradlew`. JDK 21 comes through foojay; the local JDK and Node are pinned in `mise.toml`.

- Build everything: `./gradlew build`
- Run the server (port 8092): `./gradlew :server:run`
- Server tests: `./gradlew :server:test` (needs Docker for Testcontainers; with OrbStack
  `export DOCKER_HOST=unix://$HOME/.orbstack/run/docker.sock`)
- Heap budget (child JVMs with the server's flags, minutes; not in `:server:test`, a CI job of its own): `./gradlew :server:heapTest`
- One test: `./gradlew :server:test --tests "ch.nokillswit.ServerTest.security headers are set on responses"`
- Static analysis: `./gradlew detekt`. Zero findings and no baseline; rules are tuned in `config/detekt/detekt.yml` only.
- Package: `./gradlew :server:installDist`. **Never `:server:buildFatJar`**: a fat JAR breaks Flyway's `ServiceLoader` discovery.
- Frontend: `cd web && npm install --legacy-peer-deps`, then `npm run dev|build|lint|test|test:coverage|knip|gen:api|check:api|lint:api`
- End to end: `cd e2e && npm ci && npx playwright install chromium && npm test`, plus `npm run typecheck` and `npm run check:scenarios`
- Locked and checksummed dependencies: after any dependency change regenerate the lockfiles and `gradle/verification-metadata.xml`
  together, as `.claude/docs/dependency-reproducibility.md` says. Never delete that file or switch verification off.

## Running the full stack

`docker compose up --build` serves everything at `http://localhost:8092` (sign in as `admin@hypatia.local` / `changeme`). No mail is preset: the app writes it to its log until an administrator fills in the mail settings (Mailpit: host `mailpit`, port 1025, no encryption, address `http://localhost:8092`; `README.md` "Run it"). Agent access is off too until turned on under Settings. For development:
`docker compose up postgres mailpit`, `./gradlew :server:run` and `cd web && npm run dev` (Vite on 5183, proxying `/api`).

| | Host port |
|---|---|
| App | 8092 |
| PostgreSQL | 5442 |
| Vite | 5183 |
| Mailpit | 8032 |

The ports leave room for the sister apps and bind to 127.0.0.1 only: the demo passwords and the keys the stack generates must not be reachable from a network.
Kubernetes (OrbStack, namespace `hypatia`): `.claude/skills/run-stack/SKILL.md`.

Settings are environment variables read in `server/src/main/resources/application.yaml`, each with its default and reason. The ones a
deployment must set: `POSTGRES_PASSWORD`, `JWT_SECRET`, `DATA_ENCRYPTION_KEY` (encrypts the passwords of catalogued databases, the key of Toadie, the password of the mail server and the client secrets of single sign-on; rotate it with
`DATA_ENCRYPTION_KEY_PREVIOUS`), `ADMIN_INITIAL_PASSWORD`. Mail and single sign-on are not among them: an administrator sets them in the app (`.claude/docs/security.md` "Outbound email", "SSO login (OIDC)"). Production mode refuses to start on a blank or demo value of any of
them. No key is committed: in development mode (compose, `:server:run`) a blank `DATA_ENCRYPTION_KEY` and `JWT_SECRET` are generated on the first
start and kept in a volume or `.local/keys` (`.claude/docs/security.md` "Local keys"). Agent access (the MCP endpoint) and telemetry are not set here: an administrator switches them in the app, under Settings (agent access starts off, telemetry on). `SUGGESTION_MAIL_TICK_SECONDS` (default 300) is how often Hypatia looks whom to mail about waiting suggestions; `0` leaves that to another instance (`.claude/docs/catalog-model.md` "Suggestions"). `TELEMETRY_SAMPLE_INTERVAL_SECONDS` and `TELEMETRY_STORAGE_INTERVAL_SECONDS` set how often the figures of the administrator's telemetry panel are taken (`.claude/docs/observability.md` "Telemetry").

## Architecture

- **`core`**: Kotlin Multiplatform (JVM only so far). The OpenTelemetry bootstrap.
- **`server`**: Ktor on Netty, Exposed over R2DBC, Flyway, PostgreSQL.
- **`web`**: Vite, React, TypeScript and Mantine. Its own npm workspace.
- **`e2e`**: Playwright against the compose stack. Its own npm workspace.

`server/src/main/kotlin/main.kt` only starts Netty. The app is the list of `configureXxx` functions in `application.yaml`, and **their order
matters**: plugins, infrastructure (Database publishes every service into `Application.attributes`), features, and the SPA catch-all last.
There is no DI framework.

The foundation (accounts, SSO, MFA, mail, HTTP, database access, MCP transport, UI shell) was ported from
[Toadie](https://github.com/liveweird/toadie), which shares it with Lettuce, Flow and the other sister apps. **Port, don't reinvent**:
when Hypatia needs something a sister app has, take that implementation.

## Invariants

- **Applied migrations never change**, comments included. `MigrationChecksumTest` pins every file; a red pin means revert the edit. Schema
  comes from Flyway only.
- **An import owns structure, people and agents own metadata.** An import never touches descriptions, origins, classifications, owners,
  references to Toadie, links somebody added or decisions about results to check, and nothing else writes names, types or foreign keys.
  The owner that a team of Toadie gives is worked out when it is read and never written (`.claude/docs/catalog-model.md` "Owners").
- **Nothing known is thrown away because a database changed.** What disappears from a database becomes REMOVED and keeps its metadata;
  what is renamed keeps its identity.
- **Every change goes through the lock on its database** (`.claude/docs/catalog-model.md` "Locks") and writes its history in the same
  transaction.
- **A suggestion is not metadata**: nothing that reads confirmed metadata reads `suggestions`, and only a person's approval turns one into metadata.
  Two named exceptions, both for a person and none for a key:
  (1) a person's list of tables or columns may be narrowed to those with a suggestion waiting (`hasWaitingSuggestions`) and
  told how many (`GET /api/v1/suggestions/counts`), never what was suggested;
  (2) the graph may draw, behind a switch, the lines that waiting LINK suggestions make between the nodes on screen
  (`POST /api/v1/graph/suggested-links`: the two ends, the kind, add or remove, and how many, never a text, a note or a key), a read of its own that
  `GET /api/v1/graph` knows nothing of; a click leads to the suggestions list narrowed to that line (`linkFromId`, `linkToId`, `linkKind`,
  `linkAction`), whose total equals the number on the line, and nothing is decided on the graph.
  Neither goes through `GET /api/v1/graph`, the query language, a saved query or a key's tools (a key cannot search, filter or enumerate by what waits, nor read the overlay; only the per-asset number `suggestionsOfOthers` of `get_asset` exists).
  What a `write` key enters through `annotate_assets`, `add_links`, `update_links`, `remove_link`, `add_toadie_references` and `remove_toadie_reference` is only suggested; no key of any scope approves. A `trusted` key's reference to Toadie applies at once and, where it says `SAME`, may change the owner that Toadie gives the asset and everything below it.
  `import_schema` applies at once for both and is not reviewed, but what it brings depends on the key: a `trusted` key's brings everything
  (comments, shown as the description where there is none, foreign keys and `derivedFrom` lineage, which nobody can remove by hand), a
  `write` key's only the structure, foreign keys included; its comments and lineage need a person, so the answer counts them as `leftOut`.
- **Stored connection passwords never leave the server**: not in a response, log, audit event, history entry or error message.
- **403 wins over 400**: guards run before the body is judged.
- **`KeyCatalog` hands every service the key's `Reach`**; the services judge it, and what a key changes is judged before the write and again under its lock. A parameter of type `Reach` never has a default.
- **Every mutation and denial a security review would ask about emits an `audit(...)` event** and has its line in `observability.md`.
- **The query language is compiled to bound parameters.** No text of a query ever becomes SQL.
- **A changed endpoint changes the contract in the same commit**, and with it `web/src/api/schema.ts`.
- **A new or changed Playwright `test()` comes with its scenario and coverage-map line.**
- **English and Polish together**: every UI string in both, and the tests pin parity.

## The OpenAPI contract

`server/src/main/resources/openapi/documentation.yaml` is written by hand and authoritative. The server tests check every `/api/` call
against it (`OpenApiConformance.kt`), and the frontend generates its types from it (`npm run gen:api`). It is OpenAPI 3.0.3 because of its
`nullable`. API style is `api-guidelines/API-GUIDELINES.md`; cite its rule ids. `/api-review` checks a contract change against it.

## Backlog

`BACKLOG.md` is the one list of open work.
