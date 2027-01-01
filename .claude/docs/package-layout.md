### Package layout

The map of `server/src/main/kotlin/`. Read it before adding, splitting or moving a server feature. Files sit flat under `<area>/` but declare `package ch.nokillswit.<area>` (no `ch/nokillswit` directory nesting; `config/detekt/detekt.yml` switches `InvalidPackageDeclaration` off for it). The domain (assets, links, classifications, sync) is in `.claude/docs/catalog-model.md`; the query language is in `.claude/docs/query-language.md`.

```
main.kt            delegates to Ktor's EngineMain; the app is wired in server/src/main/resources/application.yaml
plugins/           cross-cutting Ktor wiring, one configureXxx per concern: Http, JsonShapeLimit, SecurityHeaders,
                   Monitoring, Serialization, Security (JWT, fail-closed secret check), ErrorHandling (RFC 7807),
                   OpenTelemetry, AutoHeadResponse, Resources, Health (/healthz, /readyz), Routing (SPA catch-all),
                   RequestPath (the one normalized path form), ResponseEncoding
audit/             audit(event, fields...): AUDIT-marked structured logs (observability.md)
authz/             CallerPrincipal, requireAdmin / requireSelfOrAdmin / requireSelf / requireFeatureEnabled, the typed exceptions
                   the error handler maps to 401/403/404/409/429
auth/              login, refresh, logout, MFA by email, password reset, login/reset throttles, token blocklist
auth/sso/          optional OIDC sign-in, set by an administrator; its own bounded HTTP client lives in infra/fetch. `SsoGate` is
                   what the flow asks at every use (the row of the settings), `SsoOptionHint` what the sign-in page is told,
                   `SsoProviders` what is kept of each issuer. The settings an administrator sets: `SsoSettings`
                   (limits, what a value is held to, the seals), `SsoSettingsModels`, `SsoSettingsService` (the one row),
                   `SsoStart` (what a start does), `SsoSettingsTest` (the test sign-in), `SsoSettingsRoutes`. `SsoProtocol` holds the
                   two requests of the flow that a sign-in and a test share
mail/              the mail settings an administrator sets (`MailSettings` and the seal, `MailSettingsModels`, `MailSettingsService`,
                   `MailSettingsGate`: the gate over the row, `MailCheck`: the test mail, `MailStart`: what a start does, `MailRoutes`)
switches/          what an administrator turns on and off while the application runs (`AppSwitch` and its wire shapes in
                   `AppSwitchModels`, `AppSwitchService`: the rows of `app_switches`, read at every use, `AppSwitchGate`: what a
                   consumer asks, `AppSwitchRoutes`)
toadie/            reading the sister app Toadie: the connection an administrator sets (`ToadieConnection` and its seal,
                   `ToadieConnectionService`, `ToadieConnectionModels`, `ToadieConnectionCheck`: the test, `ToadieStart`: what a start
                   does for it) and the reader:
                   `ToadieSource` (the interface, a page at a time into a `ToadieSink`), `ToadieGraphqlSource` (paging, limits,
                   the one restart, the host check), `ToadieExchange` (the fixed queries, one request), `ToadieAnswers` (what is
                   judged before it is handed over). It calls Toadie through infra/fetch (`OperatorHttp.forToadie`). The copy of what it reads:
                   `ToadieRefresh` (one attempt and the status), `ToadieStore` (the claim, staging), `ToadiePublish` (staging into
                   the copy), `ToadieReferenceIds` (which entity each reference means), `ToadieOwnerTies` (the ties of owners through a publish, and the names they take) and `ToadieSearch` (the entities a person picks from);
                   `ToadieSchedule` (the wiring, the clock, "read now", a save taking effect, the audit of the outcomes) and `ToadieRoutes` (`/api/v1/toadie`)
savedfilters/      the filters of a page kept under a name: the model and service (SavedFilters) and the routes (SavedFilterRoutes).
                   Nothing here knows the parameters of a page; the page that opens them judges them
users/             accounts: ADMIN user management, own password and language, feature flags, SSO links
catalog/           the catalog domain, and the template for a new feature (below): databases, assets, links,
                   classifications, owners, references to Toadie (`ToadieReference*`, of which `ToadieReferenceCopy` reads them through the copy, and `ToadieBrowserUrl`: the address of its links), graph, where each person put its boxes (`GraphPositions`, `GraphPositionRoutes`), lineage (`Lineage*`: the picture's read, the rule of the results to check and the list of them across the catalog in `LineageChecks`, the decisions that a result does not need a classification in `LineageExemptions` with their routes in `LineageCheckRoutes`, those of them that say nothing now in `LineageSilentDecisions`, and the list of paths with its search), overview, duplicate candidates, metadata writes, ImportTimes (when a schedule's imports fall)
connectors/        read the STRUCTURE of a live database: PostgresConnector and MySqlConnector (JDBC; the latter
                   for MariaDB too), ClickHouseConnector (HTTP), RedisConnector (its own RESP2 client:
                   RedisSession, RedisProtocol; RedisKeyPatterns derives the key patterns),
                   the readers of view queries (*ViewColumns),
                   the engine-neutral SchemaSnapshot, TypeFacts, limits (SchemaLimits), and who vouches for a server's
                   certificate for all three (ServerTrust, the strict PEM reader CertificateText, PostgresTrustFactory)
suggestions/       what agents propose and a person decides: the model, the table, SuggestionService (suggest, list, listOwn and aboutAsset for an agent, reject, approve, approveOne), its writes,
                   its decisions (SuggestionDecisions: the lock/mark steps a decision shares, and the closing of a deleted database's rows;
                   SuggestionApproval: what an approval locks, judges and writes; SuggestionApproveOne: approveOne, the single approval
                   with an edit or over a newer value, whose `409`s are the skip reasons of the bulk one; SuggestionLinkWrites: what `suggest()`
                   does for links; SuggestionLinkApproval: how approved links are written; SuggestionReferenceWrites, SuggestionReferenceReads and
                   SuggestionReferenceApproval: the same for references to Toadie, with the owner that would follow), its reads and the one definition of a suggestion's
                   condition (SuggestionReads), SuggestionMemory (what a person rejected before: the SQL its readers and writers share),
                   the list, reject and approve routes and the list's filter, and the mail about waiting suggestions (SuggestionMail: the
                   schedule, the texts and `configureSuggestionMail`, its clock; SuggestionMailStore: its SQL, the claim and the counts);
                   SuggestionCounts (the counts route and the one condition the asset list's `hasWaitingSuggestions` filter is given);
                   SuggestedGraphLinks and SuggestionLinkScope (the graph's overlay of suggested lines, its route, and the list's link filter, which share one definition);
                   nothing outside it reads the table
sync/              schema imports: SyncService (runs, permits, the turn, timeouts), SyncMatch (which stored asset each imported one
                   continues), SyncPlan (pure diff of a snapshot against the stored catalog), SyncModel (what an import
                   brings and the structure it writes), SyncWrites (the one write transaction), SchemaDocument (validation
                   of an uploaded schema), SyncRuns (the run records), ImportSchedule (the clock that starts due imports,
                   `configureImportSchedule`) and ImportNotices (mail to whoever scheduled an import)
query/             the query language: lexer, parser, AST, binder, SQL compiler, vocabulary, suggestions,
                   QueryService (read-only run under a budget), saved queries
integration/       the machine API: MCP over HTTP at /integration/mcp, integration-client keys (admin routes under
                   /api/v1/integration-clients), per-client limits, body scan, the read and write tools, KeyCatalog
                   (their only way to the catalog) and McpSchemas (the builders of their JSON schemas)
telemetry/         the process's own vital signs (observability.md "Telemetry"): the sampler (TelemetrySampler, configureTelemetry),
                   its collectors (JvmProbe, CgroupProbe, LatencyCollector, PressureCollector, StorageCollectors/HeavyCollectors),
                   the store (TelemetryStore, the V19 tables, retention) and the ADMIN read API (TelemetryRoutes, TelemetryReads,
                   TelemetryCurrent, TelemetryHistory, TelemetryWire). The TOP layer: it reaches everything below through
                   attribute keys and nothing outside it imports it (TelemetryLayeringTest)
infra/Failures.kt  catchingFailures: the cancellation-safe catch
infra/RemovedVariables.kt
                   the one warning of a start about variables that are still set and no longer read
infra/db/          Flyway bootstrap, the R2DBC pool and composition root (Database.kt publishes every service into
                   Application.attributes), statement-timeout cache, response deadline, seed-admin bootstrap, Sql.kt /
                   SqlText.kt (query builders and folding helpers), InListQuantization, MultiRowInsert, JsonParams,
                   EventLog + EventChanges (history tables), Locking (lockingTransaction)
infra/crypto/      FieldCipher (AES-256-GCM for stored secrets), the key check at boot and the local keys development mode generates
infra/mail/        MailGate (asked at every use), Mailer (SMTP, and the log in development), the sign-in page's hint of mail, localized text
                   (`LocalizedText`, `CountedText` with the forms of Polish) and `withoutControls`
infra/paging/      PageRequest, parsePaging, PageResponse, strict query-parameter readers
infra/validation/  sanitizeSingleLine and friends, InvalidPayloadException, JsonShapeScan
infra/concurrency/ BoundedExecution (awaitBounded), BoundedTtlStore (instance-local TTL maps), KeptHint (an answer of the sign-in
                   page's options, kept 5 s: the one of mail and the one of single sign-on)
infra/fetch/       OperatorHttp (endpoints the operator names only: the SSO issuer and Toadie), JudgedAddress (their address rule),
                   CappedBody, DirectSocketFactory
```

Module order in `application.yaml` is load-bearing: base plugins, then infrastructure (crypto, Flyway, database, bootstrap), then health, then the feature route modules, then `RoutingKt.configureRouting` last (the SPA catch-all). A new cross-cutting concern is a `configureXxx()` extension under `plugins/` registered there, never called from `main.kt`. There is no DI framework: `infra/db/Database.kt` builds every service and publishes it under an `AttributeKey`; a route module reads it back from `attributes`.

### Feature template

Copy `catalog/` (classifications are the smallest complete example; links show an owned-by-the-creator write):

1. `<Feature>.kt`: request and response DTOs, `sanitized()`, and the `validateX` function. The service enforces it always; the route may call it too.
2. `<Feature>Routes.kt`: `@Resource` classes under `/api/v1/...` and `configureXRoutes()`. The guard comes first (`requireAdmin`, `authorization.md`), then the work, then `audit(...)` after success on every mutation, with its line in `observability.md`.
3. `<Feature>Service.kt`: the Exposed table or raw `SqlText` reads, `suspendTransaction`, a lock where a write must not meet an import (`persistence.md`), history events inside the same transaction where the thing has a history.
4. `V<n>__description.sql` in `server/src/main/resources/db/migration` (never edit an applied one) and the service registered in `Database.kt`.
5. The paths and schemas in `server/src/main/resources/openapi/documentation.yaml`, then `cd web && npm run gen:api` in the same commit.
6. A lazy page in `web/src/pages/`, its entry in `web/src/utils/navigation.ts`, EN and PL strings (`web/CLAUDE.md`).
7. A Playwright spec with its scenario file and coverage-map line (`e2e/README.md`).
8. Tests through `TestEnvironment.kt` (`testing.md`).

Extract a helper only when two copies are byte-identical; copy when the feature differs where the docs say it does.
