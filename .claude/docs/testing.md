### Testing

Backend tests live flat in `server/src/test/kotlin/` (kotlin.test plus `io.ktor.server.testing.testApplication`). They point the
app at a Testcontainers `PostgreSQLContainer(PostgresTestSupport.IMAGE)` that `PostgresTestSupport` starts lazily and that every
class of the same test JVM shares. The container runs all Flyway migrations, so the V3 seed admin (`admin@hypatia.local`) exists.
Running them needs a Docker daemon. If the Docker CLI works but Testcontainers finds no daemon (OrbStack), set `DOCKER_HOST` to the
endpoint printed by `docker context inspect --format '{{.Endpoints.docker.Host}}'` for that invocation; never bake a socket path into
the repository.

**Shared state rule.** The suite shares one database, so a test mints unique fixtures (`uniqueEmail(prefix)`, a UUID suffix on names)
and never asserts absolute counts or the whole content of a shared table (seed admin, classifications, any registry). A test that
changes shared state restores it in `finally` (`withSeedRestored`, `TestSeedState.restoreSeedAccounts()`).

#### The harness: `TestEnvironment.kt`

Use it instead of hand-rolling setup.
- `configureApp(vararg overrides)` points the app at the shared container (CSRF off) without starting it; a later duplicate key
  wins. Tests of startup behaviour add overrides and call `startApplication()` themselves; `usePostgresTestcontainer()` is the
  configure-and-start shorthand. `assertStartupFails(part) { }` is the fail-closed idiom (JWT secret, seed password,
  encryption key, database password).
- Outgoing mail: a consumer asks `mail().now()` at every use. `configureApp` puts a fixed gate in place (the log transport with
  `TEST_PUBLIC_URL`), so that no test depends on the row of the mail settings in the shared database, which nobody writes.
  `mailOff()` sends nothing, `mailThrough(mailer, publicUrl)` sends through a mailer of the test's, `mailGate { }` changes its
  answer while the application runs (`MailGateTest`); all come before `startApplication()`. A schedule built directly takes
  `fixedMail(mailer)`. A test of the stored settings takes a database of its own (`MailSettingsDatabase`) and, to have the
  application ask it, `storedMail()` after `configureApp` (`MailTransportTest`). `mailEnabled` is a hint kept 5 s: a test that
  changes the gate moves its clock (`MailHintClockKey`).
- Switches: a consumer asks `appSwitchGate()` at every use. `configureApp` puts a fixed answer in place (`fixedSwitches()`:
  agent access on, telemetry off), so that no test depends on the rows of `app_switches` in the shared database, which nobody
  writes. `agentAccessOff()` switches agent access off, `switchGate(gate)` changes the answer; both come before
  `startApplication()`. A test of the stored switches takes a database of its own (`AppSwitchDatabase`,
  `AppSwitchServiceTest.kt`) and, to have the application ask it, `storedSwitches()` after `configureApp` (`AgentAccessTest`).
  A test of what counts from the time of a change overrides `AppSwitchGate.current` as well (`TelemetryRoutesTest`).
- `jsonClient()` and `authedClient(email, password)` are the standard HTTP clients; both install `hypatiaTestClientDefaults()`
  (JSON, `application/problem+json`, and the OpenAPI conformance plugin). `authedClient` logs in and attaches the bearer.
  `seededClient(prefix, role)` is seed plus login in one line (default role `USER`). `postJson`/`putJson`/`HttpClient.login` are
  the request ceremony.
- `LogCapture(loggerName)` with `hasKeyValue` and `awaitEvent` asserts the audit trail (`ch.nokillswit.audit`); `withAuditCapture {}`
  attaches and detaches it. Audit fields are SLF4J key/values, not message text.
- `TestUsers` seeds accounts through `UserService.create` (bcrypt cost 4; default role `ADMIN`, pass `UserRole.USER` for a
  non-privileged caller), plus `seedServiceAccount`, `seedPasswordless`, `forceSsoIdentity`, `softDelete`, `forcePromoteToAdmin`, and
  `withSoloAdmins(ids) { }`, which parks every other admin so a last-administrator `409` can be pinned in the shared container.
  `TestIntegrationClients` and `TestSeedState` do the same for keys and the seed admin.
- `newAuthSessionService(clock)`, `newTokenBlocklistService(clock)`, `newPasswordResetService(ttl, clock)` build a service over the
  shared database with an injected clock.

#### Waiting, time and flakes

- **Time limits** (`TestLimits.kt`): a test ends after one minute under `CI=true` and after three on a person's computer, which runs other
  things too. Use `testApplication` of this package (no import; detekt refuses Ktor's, whose minute is fixed), and
  `withTimeout(EVENT_LIMIT)` to wait for something about to happen (20 s, three times that locally). A limit that a test asserts (how
  fast an answer has to be) is never stretched: write it out.
- No sleeps. Wait on an observed event with a bounded poll (`awaitEvent`, `withTimeoutOrNull` plus `delay`), and put a generous outer
  bound around it so a regression fails instead of hanging the suite. Cross a time boundary with an injected clock, never by waiting
  (`AuthSessionServiceTest`, `PasswordResetServiceTest`, `MfaChallengesTest`; a wait the application owns is shortened through a seam
  attribute, as `ImportBusyTest` does with `SyncTestPatienceKey`); the credential epoch is exact, so no sleep is needed to
  cross a JWT timestamp.
- Race tests hold real PostgreSQL work with started/release gates (a latch, a held lock) and observe the blocked contender before they
  release it (`UserAuditConcurrencyTest`); a test never relies on timing luck. A probabilistic race (32 contenders on a ceiling) must
  fail often when the lock is missing.
- Never print a token, key, password or one-time code in a test diagnostic; compare relationships, not values.
- A flaky test is a bug: CI keeps `failOnFlakyTests` for the browser suite, and a server test that only fails in CI is first re-run
  with `-PtestForks=1`.

#### Parallel test forks

- **Applies when:** changing `maxParallelForks` or `testForks` in `server/build.gradle.kts`, `PostgresTestSupport`, or a test that holds
  process-wide or on-disk state.
- **Requirement:** `:server:test` runs two forks by default (`-PtestForks=N`; `-PtestForks=1` restores one JVM and is the first thing
  to try when a test fails only in CI). Each fork is its own JVM with its own `PostgresTestSupport` container; classes of one fork run
  one after another against it. A test therefore may not assume it sees another class's rows or the suite's: no assertion about a
  table's absolute content, no fixed path under `build/` (use `Files.createTemp*`), no fixed port (`ServerSocket(0)`; one where nobody answers is `CLOSED_PORT`, never one that was free a moment ago), and a bounded
  wait is sized for a loaded machine. The OpenAPI coverage report is merged across JVMs.
- **Reference:** `server/build.gradle.kts`, `PostgresTestSupport.kt`, `OpenApiConformance.kt`.
- **On GitHub** the jobs of the server tests ask for four (`ci.yml`), as many as a machine has processors. Alone it gained little (15 to 20
  minutes, after 16 to 24 with two forks): every fork shares those processors with its own PostgreSQL. So the suite is split, below.
- **Enforcement:** the full `:server:test` in CI runs with four forks, so a cross-fork assumption fails there; the rest is manual review.
- **Exception:** none.

#### Parts of the suite

- **Applies when:** changing the job `server-tests` or `backend` of `ci.yml`, or `testPart` and `coverageFrom` in `server/build.gradle.kts`.
- **Requirement:** on GitHub the suite runs as two jobs side by side, `-PtestPart=1/2` and `-PtestPart=2/2`. The part of a class follows
  from its name, so a new class is in exactly one without being listed. Each job leaves its coverage (`test.ic`), and the job
  `Backend` after them runs everything else of `build` with `-PcoverageFrom=<directory>`: nothing is tested there, and the floors of Kover
  are held by both parts together. Another number of parts is the matrix, the two numbers in the commands and the count of the reports.
- **Locally** nothing changes: without the properties `:server:test` is the whole suite. To repeat what a job ran, give it the same `testPart`.
- **Enforcement:** `web/src/test/infrastructure.test.js` ("runs the server tests in parts"); a part that is missing fails the job before the build.
- **Exception:** none.

#### Heap budget tests

- **Applies when:** adding a test that starts a child JVM with the flags of the server and measures its heap (`PostgresServiceHeapTest`), or changing the heap, a limit it measures or `security.md` "Heap layout".
- **Requirement:** a test that takes minutes is in the JUnit 4 category `HeapBudget` (`@Category(HeapBudget::class)`): `:server:test` leaves the category out and `:server:heapTest` (one JVM, no forks) runs only it, in the CI job "Heap budget", which the Quality gate needs. `PostgresHeapTest` takes seconds and stays in `:server:test`. The harness measures what the heap pools hold right after a full collection (`MemoryPoolMXBean.collectionUsage`, not the free memory, which the threads move by several MiB while they allocate), and the ceilings are fixed figures, not derived from the limits. It also fails a run in which two imports were inside their read at once.
- **Reference:** `PostgresServiceHeapTest.kt`, `PostgresServiceHeapHarness.kt` (`-Dheap.histogram=<file>` writes what a peak is made of), `LargeSchema.kt`, `ToadieAtCaps.kt`, `server/build.gradle.kts`.
- **Enforcement:** `infrastructure.test.js` pins the job, its place in the Quality gate and the category seam.
- **Exception:** none.

#### Runtime OpenAPI conformance

Every `/api/` interaction made through `jsonClient()`/`authedClient()` is validated against `documentation.yaml` by
`OpenApiConformance` (default `-Dopenapi.conformance=fail`; `warn` and `off` are for one-shot drift triage). The response side is
validated fully: undeclared endpoints, methods and status codes, bodies that miss their schema, wrong content types. Request bodies are
not (tests send malformed payloads and missing bearers on purpose), but the error responses they provoke are checked against
`ProblemDetail`. Non-`/api/` paths (the SPA, `/integration/mcp`) are skipped. A test built on `testApplication`'s default `client`
bypasses the plugin, so use the shared factories. The spec is OpenAPI 3.0.3 and is consumed verbatim by the validator and the
frontend generator; never relabel it for a tool. `OpenApiSpecTest` pins the dialect, nullability, unique operation ids, a success
status and a `500` on every operation, and a `401` on every secured one. `build/reports/openapi-conformance/coverage.md` reports which
operations tests exercised; it is a report, not a gate.

#### Hung-database regressions

- **Applies when:** a test needs the database to stop ANSWERING (not refuse connections): the pool's validation and creation bounds,
  `statement_timeout`, the response deadline, or `/readyz`.
- **Requirement:** freeze the database one of two ways only. (1) `FreezableRelay`, a TCP relay in front of the shared container that
  holds every byte while `frozen`: point `postgres.r2dbcUrl` at `relay.relayed(PostgresTestSupport.r2dbcUrl)` and give the app its own
  `postgres.pool.applicationName`. (2) `docker pause` on a DEDICATED `PostgreSQLContainer` (image `PostgresTestSupport.IMAGE`) that
  the test starts and stops itself, as `DatabaseHangTest` does. Never pause or stop the shared container: the whole suite runs
  against it. Thaw (`relay.frozen = false`, unpause) in a `finally` that runs BEFORE the application stops, so disposing the pool does
  not wait on silent sockets. Every wait is a bounded poll, and a call against the frozen database sits in an outer `withTimeout`. A
  test that must act while an exchange is on the wire polls `relay.held` instead of sleeping, and joins the coroutine whose commit is
  held under `withTimeout(responseTimeout + margin)` while still frozen: that join is the pin. A freezing test also arms a thaw
  watchdog (about 15 s), because a non-cancellable rollback cannot be aborted by an outer timeout; it cancels the watchdog as soon as
  the frozen exchange returned, so a late thaw cannot fake a "still frozen" result. Use short bounds (`maxValidationTimeSeconds=1`,
  `maxCreateConnectionTimeSeconds=1..2`, `maxAcquireTimeSeconds=2..3`, `responseTimeoutSeconds=2` over `statementTimeoutSeconds=1`; the
  boot check requires the response deadline to be strictly larger than a non-zero statement timeout).
- **Reference:** `FreezableRelay.kt`, `ConnectionPoolTest` (the relay cases), `DatabaseHangTest`, `.claude/docs/persistence.md` "A hung database is bounded".
- **Enforcement:** manual review (no gate can tell a paused shared container from another side effect; one would show up as every
  later test timing out).
- **Exception:** none.

#### Database access regressions

`PreparedStatementCacheTest` runs on a one-connection pool, so `pg_prepared_statements` (per session) shows everything the driver
cached: the bound, the LRU eviction order, `0` = off, the default, the range. `InListQuantizationTest` pins the `IN`-list padding
(`.claude/docs/persistence.md` "Prepared statements"). `StatementTimeoutCacheTest` and `StatementTimeoutCachingConnectionTest` pin the
per-connection statement-timeout cache; `ResponseDeadlineConnectionTest` the client-side deadline; `FlywayConnectRetriesTest` the
cold-start wait (a relay that comes up late); `DatabaseFailureLogTest` that a database failure never logs bound values;
`FlywayLogTest` that only `host:port/db` is logged; `MultiRowInsertTest` and `SqlHelpersTest` the SQL helpers;
`DamagedRowsTest` pins the shared reader of a damaged row (what is told, once, and never the stored text); `DamagedRowTest` damages each
enum column that has no CHECK with SQL and asks the list, the search, the graph, the lineage read, the paths read, the query language, the overview, the asset page and the
MCP tools (restore every damaged row in `finally`, call `DamagedRows.forget()` after damaging, name things with a tag, never assert
an absolute count: the container is shared); `DamagedRowWritesTest` the writes that name a row by id, the suggestions' six names and
the counts. `SearchIndexTest` pins that the planner uses V21's indexes for the name search and the duplicates page (20,000 rows inserted and rolled back in one transaction, `EXPLAIN`); `LineageTest` does the same for the lineage walk and the two table indexes of `asset_links`, with tables named and without, and pins the text of the statement that names none; its other cases pin the lineage read itself, the tables named to go a step further, the owners in effect, what a table and a column carry (against the asset page's own and inherited classifications) and the cap of marks included. `MigrationChecksumTest` pins the byte checksum of every applied migration. A red checksum means revert the edit (clarifications go into
`persistence.md`), never update the pin; a new migration adds one line.

#### Authentication and sessions

- `AuthSessionServiceTest` (injected clock: expiry, cross-instance revocation, stale-epoch issuance, competing credential writes,
  logout/renewal races), `SessionRevocationTest` (current and superseded pairs, independent logins, foreign-token logout, account
  changes and deletion, malformed claims), `LoginTest`, `LoginLockoutTest`, `LoginThrottleTest`, `RefreshTest`, `LogoutTest`,
  `PasswordChangeTest`, `BlocklistOutageTest` (an unreachable store answers `500`, never `401`).
- Reset links: `PasswordResetServiceTest` runs separate service instances over one database to pin digest-only storage, expiry,
  sibling-token races, credential changes, deletion and self-password compare-and-set; `PasswordResetTest`,
  `PasswordResetConfirmationTest` and `PasswordResetThrottleTest` cover the HTTP side: no change before confirmation, replay,
  session and MFA revocation, policy, throttles, mail failure. Never apply a migration to a developer's running database to verify
  it: use Testcontainers or a disposable Compose project and volume.
- MFA: `MfaChallengesTest`, `MfaLoginTest`; `BootstrapTest` (seed rotation, fail-closed production boot); `CryptoBootTest`,
  `FieldCipherTest` (the encryption key and the envelope); `SecurityConfigTest`.
- **The anonymous sweep.** `AnonymousAccessTest` parses the committed spec, computes each `/api/v1` operation's effective security,
  asserts the public set equals a hard-coded allowlist, and hits every other operation with no bearer, a substituted path parameter
  and no body, expecting the uniform `401` before any decoding. Adding a public operation means editing the allowlist in the same
  change. `IntegrationClientSecurityTest` adds the reverse pair: a login JWT fails the integration surface and an integration key fails
  `/api/v1`.
- **SSO.** The harness is `SsoStubIdp.kt`: an in-process `HttpsServer` on 127.0.0.1 (a test CA from okhttp-tls, a java-jwt RS256
  minter) serving discovery, the JWKS and a token endpoint that checks `client_secret_basic`, the redirect URI, single-use codes and
  the S256 verifier, so a request mistake fails the exchange rather than a mock. `ssoApp` publishes the settings in effect as a
  `TestSsoGate` under `SsoGateOverrideKey`, which a test may change between two requests. The stub reaches the app through the
  `SsoHttpKey` attribute (`OperatorHttp` trusting the stub's certificate; production never sets it) and a movable clock through
  `SsoClockKey`. The browser is a client with `followRedirects = false` that carries the attempt cookie by hand (`hypatia_sso`;
  `__Host-hypatia_sso` in a production-mode case), so a test can tamper with, drop or swap it. The shared helpers (`ssoApp`,
  `browser`, `signIn`, `assertRefused`, ...) are in `SsoTestSupport.kt`. Without that override the application reads the row of
  `sso_settings`, which the shared database never has in use: a test that needs the stored gate runs on a database of its own
  (`SsoSettingsTestFlowTest`), and moves the sign-in page's 5 s hint with `SsoHintClockKey`. Tests: `SsoLoginTest`, `SsoUnlinkTest`, `SsoSignOutTest`, `SsoSettingsRulesTest`, `SsoStoresTest`,
  `SsoGateTest`, `SsoProvidersTest`, `SsoSettingsServiceTest` (the row, a second gate over it, the lines of a start),
  `IdTokenVerifierTest`, `PasswordlessAccountTest`. The test sign-in is `SsoSettingsTestFlowTest`; it
  calls through a client of its own (`SsoTestHttpKey`) and counts its limit by a time of its own (`SsoTestTimeKey`).
- **Bounded stores.** `BoundedTtlStoreTest` is the pure suite of `infra/concurrency/BoundedTtlStore.kt` (injected clock): admit and
  duplicate, refuse versus evict-oldest at capacity, a sweep that drops an expired entry queued behind a live one, atomic `update`,
  single-use `remove`; latch-synchronized contenders pin the ceiling, single use and no lost increment.

#### Request boundary regressions

Keep these pins when touching body limits, `Content-Encoding`, the JSON shape scan, path handling or error mapping:
`RequestDecompressionTest` (gzip and deflate bombs are `413`, a chained or malformed encoding is a fixed `400` with no class name,
a compressed MCP body is refused), `JsonShapeLimitTest` (deep and wide bodies are `400` on every route that decodes a document, a
non-canonical path reaches the same scan, a non-UTF-8 charset is refused, guards run first, a legitimate large body passes),
`NormalizedPathTest` and `MalformedEscapeTest` (a malformed escape or negative id is a fixed `400`, never a `500`; `//` and
`%`-encoded paths reach the same handlers; `no-store` and the CSP exemption), `NegativeIdTest`, `CatchingFailuresTest`,
`ForwardedHeadersTest`, `RawForwardedForLinesTest`, `ProductionHttpTest` (the real Netty engine
in production mode: redirect, security headers, `X-Forwarded-Proto`), `ResponseEncodingTest`, `RateLimitResponseTest`.
`ClientDisconnectTest` pins a browser that leaves mid-answer on the real Netty engine (a raw socket closing with RST or FIN): a DEBUG line,
no ERROR and no answer attempt; an outbound failure or a Ktor channel exception with the client still connected stays a logged 500.

**Outbound HTTP.** `OperatorHttpTest` runs against local HTTP and TLS fixtures: the single total deadline, a stalled server, caller
cancellation, the exact body cap and one byte more (declared and chunked), a full worker pool and queue, no redirect following, no
proxy, an isolated connection per call, and that logs never carry the path, query or credentials. Use started/release gates and
generous outer bounds, never a slow public server, and do not assume cancelling a coroutine closed the exchange: observe the
connection closing (EOF or reset on the fixture's read side; a finite write loop can fit in socket buffers and never throw, so write
until the disconnect shows or a deadline passes). TLS fixtures trust a test-only CA and must still reject a wrong host name or an
untrusted certificate.

**Audit catalogue.** `AuditCatalogTest` reads `.claude/docs/observability.md`: every `audit("...")` literal in code must appear in
backticks in the doc, and every event-shaped token in the doc's "Emitted today:" list (up to "**Not audit events.**") must be emitted
in code. Keep both markers verbatim. An event ships with its line in the same change.

#### Static analysis and coverage

- **detekt.** `./gradlew detekt` runs over `core` and `server` (plain rule sets, no type resolution) with `config/detekt/detekt.yml`
  and rides `check`. It is a zero-findings gate with no baseline file: fix the code, or add one commented override for a deliberate
  idiom to the config; never an uncommented `@Suppress`.
- **Kover.** `server/build.gradle.kts` sets a line floor of 97 and a branch floor of 78, wired into `check` through `koverVerify`. The
  floors sit just below the actuals: re-measure with `./gradlew :server:koverXmlReport` and raise them as coverage improves; new code
  is never a reason to lower them.
- **Dependency alignment.** `checkDependencyAlignment` (rides `check`) fails when a dependency family that must move together
  resolves to several versions.
- **Frontend.** `cd web && npm run lint` (ESLint with sonarjs, zero findings), `npm run knip` (dead code), `npm run build` (`tsc -b`),
  and `npm run test:coverage`, whose thresholds are in `web/vite.config.ts` (`test.coverage.thresholds`, same re-measure rule).
  `npm run lint:api` runs the pinned Spectral CLI over the contract and `api-guidelines/examples/conformant.yaml`; `npm run check:api`
  fails on generated-type drift.

#### Frontend tests

Vitest with happy-dom and Testing Library, co-located (`Foo.test.tsx` next to `Foo.tsx`); shared helpers in `web/src/test/`
(`render.tsx` `renderWithProviders`, `setup.ts`, fixtures, `fakeWorker.ts`, `virtualLayout.ts`, `reactFlowStub.tsx`). `setup.ts` answers
the reduced-motion media query so Mantine transitions complete synchronously. Rules:
- A mutation test waits for the completed success UI (a dialog closing), not only for a fetch spy; the response callback may still be
  updating modal state when the test tears down the DOM. Heavy form fixtures use paste events, and typing tests keep real keystrokes.
- Loading states must be named: a spinner exposes a `status` role with a name, never an `aria-label` on a generic span (axe flags
  `aria-prohibited-attr`). The accessibility journeys scan pending UI as well as completed pages.
- **Refresh crossing sign-out** (`api/api.test.ts`): hold the refresh, perform the real best-effort logout with its revoke failing,
  then release the refresh. The session must stay cleared and the old mutation must not replay. Also cover a new login before a
  delayed `401`, and concurrent requests in the same and in a new family. Do not replace the server's checks with JWT decoding.
- Layout and virtualization (`hooks/useGraphLayoutWorker.test.tsx`, `utils/graphLayoutWorker.test.ts`, `hooks/useVirtualRows.test.tsx`,
  `utils/treeRows.test.ts`): fake timers and `test/fakeWorker.ts`, never a real `Worker` or a sleep; happy-dom measures every
  element at 0 px, so virtual-list tests stub the layout (`test/virtualLayout.ts`). A browser assertion that a row is ABSENT from a
  large list must narrow with a filter first: an unmounted row also has count zero.
- The i18n parity and unused-key tests, `infrastructure.test.js` (a Node filesystem test guarding compose, Kubernetes, Dockerfile
  and CI wiring) and the lockfile helpers are part of `npm test`.

#### End-to-end

`e2e/README.md` and `e2e/scenarios/README.md` own the Playwright suite (run recipes, parallel state ownership, scenario files, the
coverage map); `cd e2e && npm run check:scenarios` enforces that every `test()` has its scenario file and map line. Rules that hold for
every journey:
- **Dialog entrance readiness.** Wait for a Mantine dialog with `readyDialog(page, title)` before interacting: it waits for computed
  opacity one, because Playwright visibility ignores opacity and a deferred slide can start after two stable frames. For a form
  modal use `readyFormDialog`, which adds "focus is inside the dialog": the focus trap moves focus a tick after the entrance and would
  undo a dropdown opened or text typed in between. `dialog-readiness.spec.ts` holds a real editor's entrance to pin the distinction.
  Never fix it with sleeps, larger timeouts, repeated destructive clicks or disabled animations.
- **Assert status OUTSIDE the predicate** so a failed response fails directly instead of timing out. `waitForApi` matches a response by exact path and method but does not put a status check
  into the predicate: a `waitForResponse` predicate requiring `r.ok()` keeps waiting past an error response, which then surfaces as a
  timeout. Assert the status after the response arrives.
- **One-time password capture.** After creating a user, wait for the named creation dialog to finish entering and for the reveal
  control to be `aria-pressed=true` before reading the code block; a successful click is not proof that the UI changed
  (`password-reveal-readiness.spec.ts` pins it). A journey owns a unique throwaway user and removes only that user in `finally`.
- CI fails flaky browser tests (`failOnFlakyTests`, two retries to collect evidence) and a missing Mailpit; a long journey that
  legitimately needs more than the 60 s default timeout is marked `test.slow()`.

#### Continuous integration

`.github/workflows/ci.yml` runs on every push, pull request, merge group and manual dispatch, without path filters. Jobs:
- **Backend:** `./gradlew build :server:koverXmlReport :server:installDist --dependency-verification strict`, then a `git diff --exit-code`
  tripwire over the lockfiles and `gradle/verification-metadata.xml`.
- **Frontend and contracts:** locked `npm ci --legacy-peer-deps`, `lint:api`, `check:api`, build, lint, knip, coverage.
- **Gradle advisory scan** (below), **Container image** (`.github/scripts/image-check.sh`: builds the Dockerfile for amd64 and arm64
  without pushing, then a blocking Trivy scan of the amd64 OS layer for fixed HIGH/CRITICAL findings; see
  `.claude/docs/dependency-reproducibility.md` "Rule: the image's OS layer") and the reusable E2E workflow (a disposable Compose
  project on a fresh hosted runner; it waits for `/readyz`, Mailpit and the stub identity provider and removes only its own volume; never move it to a shared
  Docker daemon).
- **MySQL and MariaDB versions** (`versions`, below): `./gradlew :server:versionTest --dependency-verification strict --no-daemon`.
- **Quality gate** needs all of them to succeed (a skipped or cancelled dependency fails it); it is a required status only if the
  repository ruleset says so, which YAML cannot enforce.

#### MySQL and MariaDB versions

- **Applies when:** changing `MySqlConnector`, the images in `MySqlTestImages.kt`, `MySqlVersionsTest.kt` or the `versionTest` task, or when upstream ends
  a release or ships a new one (re-check `https://endoflife.date/api/mysql.json` and `mariadb.json`).
- **Requirement:** `MySqlVersionsTest` runs the connector's `test()` and `read()` against every release upstream still supports, one
  container at a time, over a schema of what differs between them (generated, invisible and JSON columns, checks, descending, hidden and
  expression indexes, partitions, system versioning, sequences, views, foreign keys across schemas, comments, the way an account signs in
  and which plugin the server has). `:server:test` excludes it (eight containers in turn would be most of its time) and `:server:versionTest`
  runs it, with one fork (`MYSQL_VERSIONS="8.4,MariaDB 11"` in the environment narrows it to the versions whose label has one of the
  words; `--rerun` when only the environment changed). The images are `MySqlTestImages.kt`'s, each by the digest of its tag's multi-arch
  index, with tag and support end in its comment: Dependabot does not read Kotlin, so a bump is by hand (`docker buildx imagetools inspect
  mysql:<tag>`). `-Dmysql.image=…` and `-Dmariadb.image=…` change the two servers of the ordinary suite (default `mysql:8.4` and
  `mariadb:11.8`); `MySqlSource.MYSQL` still sets `--mysql-native-password=ON`, which only 8.4 knows, so another MySQL there is for a look
  and not for a run of the whole suite. A server's comments are kept in three bytes a character and a character of four becomes `?` in the
  server, so no test of a comment uses one. Its coverage is not counted (`kover` is off for the task): it is for the versions, not for the floors.
- **Reference:** `server/build.gradle.kts` (`versionTest`), `MySqlTestImages.kt`, `MySqlSourceFixture.kt`, `.github/workflows/ci.yml` (`versions`).
- **Enforcement:** the `versions` job is part of the **Quality gate**, and `infrastructure.test.js` pins it (the task, the gate, the digests of
  the images).
- **Exception:** none; a version the connector cannot read is a defect to fix or, if upstream's, a refusal with a clear problem, never a skipped version.

#### Telemetry

- **Applies when:** writing or changing a test that boots the application, or a test of `telemetry/`.
- **Requirement:** no test application samples into the shared container: every one starts the sampler, and the fixed switches of `configureApp` (`TestEnvironment.kt`) have telemetry off, so its ticks write nothing. A telemetry test builds `TelemetrySampler` directly over `telemetryStore()` with a pinned clock and fake probes, or turns the switch on for its application with `switchGate(fixedSwitches(telemetry = true))` plus a `TelemetryOverridesKey` (clock, identity, `firstTickDelayMillis`: `0` to let the loop tick, a huge one to tick by hand), as `TelemetryLifecycleTest` does. A test that turns it on for another reason than sampling puts the first tick off the same way (`TelemetryRoutesTest`). The two tables `telemetry_processes`/`telemetry_samples` belong to the telemetry tests: each empties them in a `@BeforeTest` (`wipeTelemetry`) and scopes its assertions by its own process ids, because the hourly rollup reads the tables globally. `testIdentity()` mints a unique process per call.
- **Reference:** `TelemetryFixtures.kt` (`telemetryStore`, `testIdentity`, `wipeTelemetry`), `TelemetryRoutesFixtures.kt` (`rawRow`, `hourlyRow`, `put`, `seedProcess`) with `TelemetryRoutesTest` (the read API over rows seeded straight into the tables, the clock pinned through `TelemetryOverridesKey`), `TelemetryStoreTest`, `TelemetrySamplerTest`, `TelemetryLifecycleTest`, `TelemetryCommitTest`, `TelemetrySwitchTest` (off and on again, nothing of a pause counted, a switch that cannot be read; over one running application with a database of its own).
- **Enforcement:** manual review (a stray `telemetry = true` outside the telemetry tests); `TelemetryLifecycleTest` pins that a boot with telemetry off writes nothing.
- **Exception:** none.

The pure suites need no database: `JvmProbeTest`, `CgroupProbeTest`, `ProcessIdentityTest`, `TelemetryConfigTest`, `TelemetryMetricsTest` and `TelemetryLayeringTest`. `TelemetryStoreTest` pins the rollup, the strict prune boundaries and cascade, the exclusive advisory lock, the V19 CHECK and that `RAW_RESOLUTIONS` equals the widths it allows; `TelemetrySamplerTest` the tick, the failure isolation, the savepoint undo, the once-per-interval cluster section and the tick budget. The collectors: `LatencyCollectorTest` (deltas, p50/p95, 5xx/429 over synthetic routes, the exclusions, every real rate-limited route counting each 429 once, and the `isLabelled` rule against the real routing tree, which names the labelled routes so a new heavy route fails here), `StorageCollectorsTest` (every `public` table but Flyway's history in exactly one group, counts against an independent `count(*)`), `HeavyCollectorsTest`, `PressureCollectorTest` (with `ImportBusyTest` for the import refusals) and `TelemetryCommitTest` (a failed insert loses no interval). `MigrationChecksumTest` pins V19.

**The telemetry panel's web and e2e tests.**

- **Applies when:** writing or changing a test of the SPA's telemetry panel (`web/src/components/Telemetry*.tsx`, `FiguresDisclosure.tsx`, `hooks/useTelemetryPanel.ts`, `utils/telemetry*.ts`, `utils/chartColors.ts`) or of `e2e/tests/telemetry.spec.ts`.
- **Requirement:** (1) `vi.mock("@mantine/charts")` in every test that can reach the lazy chart chunk, with a stub `LineChart` that records its `series` (recharts has no layout under happy-dom); `src/test/telemetryFixtures.ts` holds the shared `current`/`history` answers. (2) Under the test provider Mantine's `Collapse` may mount a panel's body twice in its first render, so a test of "which history was requested" compares the SET of URLs, never a call count. (3) Colours are pinned from the theme: `chartColors.test.ts` recomputes the contrast on the chart surfaces and the distance between neighbouring colours. (4) E2E waits for the sampler THROUGH THE API, bounded (the file sets a longer timeout), for the first sample of the most recently started live process AND the first catalog measurement, polling slowly (the read API shares a 30-per-minute per-user bucket with the panel). (5) The panel lives in the shell's `<aside>`, outside `<main>`, so its axe scan includes both.
- **Reference:** `TelemetryPanel.test.tsx`, `TelemetryTrend.test.tsx`, `TelemetryTrendChart.test.tsx`, `chartColors.test.ts`, `App.test.tsx` ("the telemetry panel"), `e2e/tests/telemetry.spec.ts`.
- **Enforcement:** `cd web && npm run test:coverage` (`unusedKeys` and `parity` included); `cd e2e && npm run typecheck && npm run check:scenarios`.
- **Exception:** none.

#### Gradle advisory scan

The `gradle-vulnerability-scan` CI job runs Trivy (pinned by tag and digest) over every committed Gradle lockfile and fails on any
HIGH/CRITICAL advisory or on a lockfile missing from Trivy's scanned targets; it is part of the Quality gate. The version-floor rule,
the shaded-SCRAM exception, the local run and the regeneration command are in `.claude/docs/dependency-reproducibility.md`;
`web/src/test/infrastructure.test.js` pins the job, the digest and that every `*gradle.lockfile` is in its copy list.

#### Testing the domain

Requirements for the tests of the catalog, the sync and the query language (the domain: [catalog-model.md](catalog-model.md),
[query-language.md](query-language.md)). Each rule says what a test must prove; follow the harness above.

- **Fixtures.** A test mints its own database (a unique name, `POSTGRESQL` or a document-only engine) and the schema under it through
  the service or the schema-document route; it never relies on another test's assets. Shared vocabulary (the seeded classifications)
  is read, not rewritten; a test that needs a classification creates one with a unique key. Removing a fixture soft-deletes the
  database, which marks its assets `DELETED`.
- **Fake connector.** `SyncService` takes its `SchemaConnector`s as a map keyed by engine and requires one for every connectable
  engine. Sync tests pass a fake connector that returns a chosen `SchemaSnapshot` list or throws a `ConnectorException` with a chosen
  `ConnectionProblem`, so no live database is needed. The real `PostgresConnector` is exercised against the Testcontainers PostgreSQL
  itself (read-only transaction, `pg_catalog` only, size limits in `SchemaLimits` refuse the whole import); `ClickHouseConnector`
  against a local HTTP fixture; `MySqlConnector` against a MySQL and a MariaDB container, started by the first test that needs them
  (`MySqlSourceFixture.kt`), and against a server that answers as none should (`FakeMySqlServer.kt`, which also offers TLS with a certificate nobody vouches for, so that a server which asks for the password itself can be played inside it, once without and once with the administrator's word: the second is the canary that shows the test sees a leak; PostgreSQL and ClickHouse have the same pair); `RedisConnector` against a Redis 8 container with RedisJSON, pinned by digest and started by the first test that needs it (`RedisSourceFixture.kt`: seeded with made-up personal data in key names and values, which `FORBIDDEN` lists and which must be found nowhere Hypatia keeps), and against a scripted RESP server (`FakeRedisServer.kt`, with TLS, for `RedisHostileServerTest`; the pattern rule is a pure function with its own `RedisKeyPatternsTest`; `RedisProtocolTest` pins the reader's limits, and `RedisPatternMemoryTest` derives the patterns of the most keys that may be scanned in a child JVM with a heap of 80 MiB, so that a growth of what a scan holds is a red test and not an out-of-memory error in production). PostgreSQL's hostile server is `FakePostgresServer.kt`: it signs anybody in, over TLS when it is given a context, floods a message of the test's making (`PostgresHostileServerTest`, `PostgresWrongMomentTest` for every kind of message at a moment where PostgreSQL sends none, `PostgresHostileCellsTest` for a cell that is no number, no boolean or null, and `PostgresDriverReadsTest` for the source: no cell of the PostgreSQL connector goes through the driver's own conversion) or answers a statement with the rows and notices a test asks for (`PostgresHeapTest` runs two connections at once in a child JVM at `-Xmx256m` with `-XX:+ExitOnOutOfMemoryError`, each sent two fetches of the most the guard allows, and checks the live heap it printed; a growth of the limits of `ServerMessageGuard` is a red test). `PostgresLimitsTest` ties those limits to what the connector asks (the batches of view rules among them: `PostgresRuleBatchPlanTest` is how they are divided, `PostgresRuleBatchTest` counts the round trips of an import of 1,500 short views and three long ones against a real PostgreSQL, through a relay that counts the server's `ReadyForQuery`), and `PostgresTypesTest` pins the types of the columns the guard allows (`ALLOWED_FIELD_TYPES`) to what a real PostgreSQL describes for every select (it runs on the pinned image; against another version, which a PostgreSQL that is read in production may well be: `./gradlew :server:test --tests ch.nokillswit.PostgresTypesTest -Dpostgres.image=postgres:15-alpine`, which makes the shared container of that run the image `PostgresTestSupport.IMAGE` names: only for this class, the rest of the suite proves nothing on another version; it was green on 13, 14, 15, 16, 17 and 18; `PostgresHostileTypeTest` plays a server that declares others; `FakePostgresServer.described` takes the type and format of each column, and `fields` gives them as PostgreSQL does, `text` in text form). A connector test pins that no statement touches a user table and that failures map to the closed
  `ConnectionProblem` vocabulary with no driver text.
- **Certificates.** `TlsTestSupport.kt` has what a test of who vouches for a server needs: `TestCertificates` (authorities, intermediates and server certificates for chosen names and dates, so expired and not-yet-valid ones are real), `FakeTlsServer` (does TLS, and for PostgreSQL the request for it, with a given certificate, and records per connection what arrived before TLS and inside it: the canary that tells that nothing of an account went to a server whose certificate was refused) and `withJvmTrust` (the JVM's trust store property for the length of a block, and what it was is what it is again afterwards; tests of one fork run one after another). `TestNameResolver.kt` (found by the JDK through `META-INF/services/java.net.spi.InetAddressResolverProvider`) makes a few host names mean this machine, for every test of the process and for no other name: an underscore name and `localhost.` cannot be relied on to resolve, and a hosts file would replace the lookup of every name. `WeakSignatureCertificates.kt` makes a certificate that only the JDK's algorithm constraints refuse (SHA224withRSA) and one with names the JDK cannot parse. A test of `ServerTrust` or of a connector with `VERIFIED` is a real handshake, never a mock of the trust manager, and every certificate the JDK would take by itself has a control that says so, so that a JDK that changes is seen there.
- **Sync plan purity.** `planSync(stored, snapshots, complete, engine, brings)` (`brings` has no default: say `ImportContent.EVERYTHING`, or `STRUCTURE` for what a write key brings) is a pure function: test it without a database, one case per
  action (`ADDED`, `REMOVED`, `RESTORED`, `RENAMED`, `CHANGED`), a rename told from a drop plus an add by the engine's external id, a
  partial import that removes nothing, and that curated metadata (description, origin, classifications, owner, links entered by people or
  agents) is never in the plan. A preview run computes the same plan and writes nothing.
- **Sync writes and runs.** An import writes in one transaction that also closes its run, so a run that says `SUCCEEDED` is exactly
  what is stored; a failing import leaves a `FAILED` run with a problem code and no partial structure; the history it writes is what the plan says, however many statements it takes (`SyncHistoryChunksTest`: thousands of events through several statements, compared with the plan's own). Test the one-running-import
  index (second start is `409`), the process-wide permits (`429`), the turn (imports are read and written one at a time, held reads in `SyncServiceTest`; a connection test takes it and a permit, both or neither, so nothing connects beside it; a test or a document that does not get it in time is `429`, and the document leaves no run), the boot sweep that fails interrupted runs, and that
  document-import limits answer `400` with a bounded detail.
- **Lock protocol.** An import holds the `databases` row `FOR UPDATE`; every metadata and link write holds it `FOR SHARE`, taken first
  and in id order (`catalog/MetadataWrites.kt`). Tests hold real locks and observe the blocked contender: a metadata edit waits for an
  import and proceeds after it; two edits proceed side by side; two writers on overlapping assets do not deadlock; deleting a database
  during a running import is refused. Never reorder lock acquisition to make a test pass.
- **Optimistic revision.** A metadata write with a stale `revision` is `409` and changes nothing and records no history; a no-op write
  records no event and does not bump the revision.
- **History atomicity.** An asset's change and its event commit together: inject a real PostgreSQL failure at the event insert and
  assert the asset row is unchanged. Events are structural (type plus JSON params), never rendered text.
- **Connection secrets.** A password is encrypted before it is stored (`enc:v1:` envelope), never appears in a response (only
  `hasPassword`), a log line or an audit event, and is returned to ADMIN callers as part of `connection` without the secret. Key
  rotation: with `security.encryption.previousKey` set, boot re-encrypts every stored password under the current key (also under a key development mode generated, `LocalKeysBootTest`); a wrong key
  stops the start, and a single password that does not open is reported, never skipped silently. Changing the host, port or username without a new password is `400`.
- **Query language.** The parser, binder and SQL builder are pure: test each diagnostic code (`QueryCode`) with its position, every
  cap (`MAX_QUERY_LENGTH`, `MAX_QUERY_NODE_PATTERNS`, `MAX_QUERY_VARIABLES`, `MAX_QUERY_HOPS`, `MAX_QUERY_LIMIT`), and that a refused
  query is refused whole. Execution tests use the database: a query runs in a read-only transaction under the 5 s budget (a slow one is
  the `TIMEOUT` diagnostic, one without room for its temporary files `TOO_MUCH_SPACE`, neither a `500`), at most four run at once (the fifth is `429`), and an invalid regular expression is refused
  before it runs. A query can never write: pin that no construct reaches a data-changing statement.
- **Authorization.** Each route of the domain ships the guard-order test described in [authorization.md](authorization.md): `401`
  without a token, `403` before `400` for a non-admin on an admin route, `404` after the guard, and the saved-query hybrid
  (private row of another user is `404`, public row is `403`).
- **MCP tools.** Each tool test pins its scope (a `read` key is `FORBIDDEN` on a write tool; a test that applies an entry mints a `trusted` key, a `write` key suggests), that a write is attributed to the
  service account, its all-or-none behaviour and its audit events ([integration-api.md](integration-api.md)).
  What a key reaches: a new tool gets a case in `McpReachTest` (which fails without one), where no answer may hold a text of a database
  the key does not see, and one that writes gets its refusals in the way of `McpChangeReachTest`: `NOT_FOUND` for hidden, in the same
  words as for missing, then `FORBIDDEN` for what the key may not change. `McpDoorTest` keeps the tools behind `KeyCatalog`.
- **Contract.** A route change edits `documentation.yaml` and regenerates `web/src/api/schema.ts` in the same commit; the conformance
  plugin fails the test that exercises a route the contract does not describe.
