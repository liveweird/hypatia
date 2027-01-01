# End-to-end tests

Playwright drives a real browser against the full stack (SPA, server, PostgreSQL, Mailpit) at `http://localhost:8092`.
Each spec is one person's journey through Hypatia; its steps and expectations are written down in
[`scenarios/`](scenarios/README.md).

## Run

```sh
export DOCKER_HOST=unix://$HOME/.orbstack/run/docker.sock   # OrbStack only
cd e2e
npm ci
npx playwright install chromium
npm test                    # starts the stack if nothing answers on :8092, removes it afterwards
npm run typecheck
npm run check:scenarios
node --test scripts/backup-restore/*.test.mjs
```

- **The stack.** `global-setup.ts` reuses an app that already answers at `E2E_BASE_URL` (default `http://localhost:8092`) and
  otherwise runs `docker compose up -d --build` for the Compose project `hypatia-e2e` (override with `E2E_COMPOSE_PROJECT`; a
  stack that is already running is used under the project that owns it). Only a stack that this very run
  started is taken down afterwards, with its volume (`down -v`) unless the project had one before; one that an interrupted run left
  keeps running, and the next run uses it and leaves it. A project that has containers while nothing answers is somebody's (just
  started, or without its app): the suite waits two minutes for it and then stops with a message, and never starts or removes it. A project named `hypatia` is stopped the same way but keeps its volume (no `-v`).
  The app makes its own keys on the first start into the `app-keys` volume of the project (no setup step), so `down -v` removes
  them with the database and a kept `hypatia` volume keeps both.
- **The source databases.** The journeys catalogue real schemas. `stack.ts` creates a database `e2e_shop` inside the stack's own
  PostgreSQL (through `docker compose exec`) and, per journey, a schema of its own from `fixtures/shop.sql` under a unique name.
  The app reaches it at the Compose-internal host `postgres`. Every journey drops its schema and deletes its catalogued database
  in `finally`, so a run does not depend on the leftovers of another.
- **The Redis.** `redis.spec.ts` catalogues a Redis. It is one more service of the stack's own Compose project, `redis` in
  `compose.redis.yaml` (an e2e-only overlay: no published port, no volume, a throwaway password, the image of the server tests' Redis by
  digest), and `redis-open`, the same server with no password, for the journey that catalogues a Redis without one. `global-setup.ts`
  starts each next to whatever stack answers (`startRedisSource` in `stack.ts`, `docker compose -f
  docker-compose.yaml -f e2e/compose.redis.yaml up -d --wait redis`, and the same for `redis-open`), the journeys fill a logical database of their own through
  `docker compose exec` (`seedRedis`, `seedRedisOpen`) and flush it in `finally`, and the app reaches them at the Compose-internal hosts `redis` and `redis-open`. A stack
  the suite starts takes them down with everything else; for one that was already running the teardown removes only the Redis service
  that the suite itself started (one marker file for each and for each project, with the id of the container the suite made, so a stack that had `redis` already keeps it and loses only `redis-open`, and
  a service that an interrupted run left goes with the next run on that project).
- **The PostgreSQL with TLS.** `postgres-tls.spec.ts` catalogues a PostgreSQL that serves TLS, so that the browser shows a verified
  connection. It is one more service of the stack's own project, `postgres-tls` in `compose.pg-tls.yaml` (an e2e-only overlay: the image
  of the stack's own PostgreSQL by tag and digest, no published port, no volume, a throwaway password, the `e2e_shop` database).
  `global-setup.ts` first makes the certificates of the run with `openssl` (`makePgTlsCertificates` in `stack.ts`: a CA whose key is
  deleted at once, and a server certificate issued by it whose name is the service name the app uses; both valid from a day ago, so a Docker VM whose clock runs behind never finds them not yet valid), into `e2e/.playwright/pg-tls/`, which
  git ignores: no key is committed. Then it starts the service next to whatever stack answers (`docker compose -f docker-compose.yaml -f
  e2e/compose.pg-tls.yaml up -d --wait --force-recreate postgres-tls`, every run, so that the service never keeps the certificates of another; only the server's key and certificate are mounted, read-only). The journey pastes
  `ca.pem` as a trusted certificate of the connection (`pgTlsCaCertificate`), seeds the shop in a schema of its own
  (`createPgTlsShopSchema`) and drops it in `finally`; the app reaches the service at `postgres-tls`. It needs `openssl` on the machine
  that runs the suite. Teardown works as for the Redis: with a stack the suite started everything goes, otherwise only this service (always the suite's).
- **Agent access** is a switch of the app, off until an administrator turns it on, and the journeys of agents need it on.
  `global-setup.ts` turns it on through the API (`turnOnAgentAccess` in `tests/agentAccessSetup.ts`), only on a stack that is the
  suite's to set (as for Toadie, below), and leaves it on. On a stack it leaves alone, turn it on yourself (**Settings → Agent access
  (MCP)**) or those journeys fail. The journeys that turn it off are [apart](#the-switches).
- **Mailpit** at `E2E_MAILPIT_URL` (default `http://localhost:8032`) holds the password-reset and MFA mail the journeys read.
  Mail is set in the app, so `global-setup.ts` saves it through the API (`connectMail` in `tests/mailSetup.ts`): host `mailpit`,
  port 1025, no encryption, no sign-in, from `hypatia@localhost`, the public address the origin of `E2E_BASE_URL`. It saves only
  on a stack that is the suite's to set (as for Toadie, below), only where the settings differ and only where Mailpit answers, and
  it stops the run rather than replace another mail server. On a stack it leaves alone, set the mail form yourself (README, "Run
  it") or the journeys that read mail fail.
- `E2E_WORKERS` (default 4) sets how many spec files run in parallel. `CI` turns on two retries and fails a flaky test anyway.
- **Single sign-on** is set in the app, and `sso.spec.ts` needs it on against the stub identity provider. The journeys that change
  its settings (`sso-settings.spec.ts`) are [apart](#the-switches). Start the stack with the
  overlay, from the repository root, and name it to the suite:

  ```sh
  docker compose -p hypatia-e2e -f docker-compose.yaml -f e2e/compose.sso.yaml up -d --build
  cd e2e && E2E_COMPOSE_PROJECT=hypatia-e2e npm test
  ```

  The overlay gives the app no setting. `global-setup.ts` sets it through the API, once for all workers, after the mail settings,
  whose public address makes the redirect address (`connectSso` in `tests/ssoSetup.ts`): it saves the stub's values, runs one test
  sign-in through the stub without a browser and switches single sign-on on, with an account for whoever signs in first. It saves
  only on a stack that is the suite's to set (as for Toadie, below), only where the project runs the `stub-idp` service (it waits
  for the stub, which the app does not) and only where the settings differ, and it stops the run rather than replace another
  identity provider. Without it the journeys skip locally and fail under `CI`. For a stack on other ports set
  `STUB_IDP_POST_LOGOUT_REDIRECT_URIS` to `<E2E_BASE_URL>/login` when starting it; another port of the stub is `STUB_IDP_PORT`,
  told to the suite with `E2E_SSO_STUB_URL`.
- **Toadie.** The connection to Toadie is set in the app, so `global-setup.ts` sets it through the API, once for all workers
  (`connectToadie` in `tests/toadieStub.ts`). It saves only on a stack that is the suite's to set: one the run started itself, or one
  named by `E2E_BASE_URL`, or by `E2E_COMPOSE_PROJECT` where a container of that project publishes the address. On any other (a stack found at the default `:8092`, which may be your own
  installation) it saves nothing, says so, and the journeys that need the connection skip. The journeys on references check links that
  start at the address for links and follow none: a stack that has none gets a host that does not exist, one that has one keeps it.
- **Reading Toadie** needs the [stand-in Toadie](#the-stand-in-toadie): start the stack with its overlay. Without it those journeys skip
  locally and fail under `CI`.

## The switches

Agent access and telemetry are one switch each for the whole stack, and single sign-on is one set of settings for it, while
journeys need agents allowed, read the telemetry panel and sign in through the identity provider. A journey that turns a switch
belongs in `tests/switches.spec.ts`, one that changes single sign-on in `tests/sso-settings.spec.ts`: both files are the Playwright
project `switches`, which runs after `chromium`, one test at a time. Each journey puts back in `afterEach` what it changed: a switch
as it found it, single sign-on as the global setup leaves it (`putBackSso` in `tests/ssoSetup.ts`). The project may run beside
`toadie-failing`, whose journeys therefore use neither agents, the telemetry panel nor single sign-on. On a stack that is not the
suite's to set (as for Toadie, below) these journeys skip, and under `CI` they fail; those of single sign-on do the same without the
stub. Naming a file runs `chromium` first; to run these journeys alone, on a stack of the suite's own:

```sh
cd e2e && E2E_COMPOSE_PROJECT=hypatia-e2e npx playwright test --project=switches --no-deps
```

## The stand-in Toadie

`stub-toadie/server.mjs` answers the three queries Hypatia sends to Toadie over a small fictional ontology (its header lists the
endpoints and the seed is in the file). `compose.toadie.yaml` adds it and gives the app no setting. Where the stand-in answers,
`global-setup.ts` connects the app to it (its address in the stack, its test key, a refresh of one second), waits until it has been
read and accepts a hold that an interrupted run left; a stack that is connected already is saved the same way again, and one connected to another server stops the run, since that
connection's key could not be put back. From the repository root (add `-f e2e/compose.sso.yaml` for SSO as well):

```sh
docker compose -p hypatia-e2e -f docker-compose.yaml -f e2e/compose.toadie.yaml up -d --build
cd e2e && E2E_COMPOSE_PROJECT=hypatia-e2e npm test   # names the stack, so that the suite may connect it
```

The suite then reuses that stack and leaves it running; remove it with the same `-p` and `-f`, and `down -v`. The stub is published on
`127.0.0.1:18091` (`STUB_TOADIE_PORT`; tell the suite with `E2E_TOADIE_STUB_URL`). Logs, one line per request:
`docker compose -p hypatia-e2e -f docker-compose.yaml -f e2e/compose.toadie.yaml logs stub-toadie`.

A journey uses `tests/toadieStub.ts`:

- `needsToadieStub(request)` first: it skips without the overlay, or where the stack is not the suite's to set, and fails under `CI`.
- **Own what you add.** `addToadieEntity` with identifiers under the journey's own prefix (they must start with `e2e-`), change or delete
  by the returned id, and `removeToadieEntities(request, prefix)` in `finally`. A journey on teams adds its own `_team`.
- **The seed is read-only and shared.** Read it freely, but never assert who uses a seeded entity absolutely: another journey's service
  may name it too. A journey about who uses something adds its own resource.
- **A change arrives with Hypatia's next reading**, not at once: wait for what the page or the API shows, never a fixed time.
- **Failing is global.** Hypatia has one reading for everybody, so `failToadie`, `setToadieDown` and `lowerToadieRevision` delay, mark or
  hold back every journey that reads Toadie, and accepting a held reading makes Hypatia find every reference's entity again by name. The
  same holds for a save of the connection that changes it (switching reading off takes titles away from everybody, another choice of
  the relations that mean use changes who every page says uses what). Such a
  journey belongs in `tests/toadie-failing.spec.ts`, the Playwright project `toadie-failing`, which runs after `chromium`, one test at
  a time; it ends the failure and settles the reading (`settleReading`) in `finally`. The same holds for `POST /control/reset`, which drops
  what every journey added. Because the project depends on the rest, a failure there means it does not run, and naming the file runs the
  whole suite first: `npx playwright test toadie-failing --no-deps` runs it alone (with no other file, which would then run beside it).
- **One asking in 10 s.** "Read now" and "Accept" answer `429` to whoever asks too soon after another: a journey presses again.
- `toadieStubState(request).violations` lists what Hypatia asked for and never may (`properties`, `_user`, entities without a blueprint,
  any other query text): expect it empty. A changed query in `ToadieExchange.kt` is changed in the stub too.

## Recovery drill

`npm run drill:backup-restore` creates a throwaway PostgreSQL pair under a random `hypatia-backup-drill-*` project, backs one up,
restores it into the other and compares a content fingerprint (`k8s/BACKUP-RESTORE.md`). Its unit tests run with
`node --test scripts/backup-restore/*.test.mjs`.

## Rules for a spec

- **One file, one journey owner.** Files run in parallel, tests inside a file in order. A file owns exactly what its scenario's
  **Owns** line lists: throwaway databases named `e2e-<topic>-…`, a source schema of its own (or a logical database of the Redis, or a schema of the PostgreSQL with TLS),
  throwaway users and keys, all removed at the end. Never assert shared state absolutely (the seed admin, the seeded classifications, workspace-wide
  counts); scope a query or list to the journey's own database.
- **Locators by role and label**, the English labels of `web/src/locales/en`. A Mantine dialog is entered with `readyDialog` /
  `readyFormDialog` (it waits for the entrance transition); no sleeps, no click retries, no disabled animations.
- **Assert a status outside the wait.** `waitForApi` matches method and exact path; the test then checks the status.
- **Seeding by API, the journey itself through the UI.** `tests/catalog.ts` creates and imports a sample database for the
  journeys that start from one; the journeys about adding or importing do it in the browser.
- **Cleanup that survives a timeout** uses `withOwnApi` / `shop.cleanup()`, which open an API client of their own.
- A new or changed `test()` comes with its `## Scenario:` section (title verbatim) and a coverage-map line below, in the same
  commit; `npm run check:scenarios` enforces both.

## Coverage map

- [`auth.spec.ts`](scenarios/auth.md): sign in and out, invalid credentials, a guarded deep link returns after sign-in.
- [`mfa.spec.ts`](scenarios/mfa.md): e-mail MFA: the code at sign-in, and the feature-flag surfaces.
- [`password-reset.spec.ts`](scenarios/password-reset.md): reset by mailed link, single use, no account enumeration.
- [`password-reveal-readiness.spec.ts`](scenarios/password-reveal-readiness.md): the one-time password is captured only once its dialog is ready.
- [`users.spec.ts`](scenarios/users.md): an administrator manages users; a regular user has no management surface.
- [`mail-settings.spec.ts`](scenarios/mail-settings.md): an administrator tests the typed mail settings, which arrive at their own address, saves another from address with no question and the next password reset carries it; a server that cannot be reached is said in words and asked about before a save, and going back saves nothing; no entry and no page for anybody else; the page and the dialog in Polish.
- [`switches.spec.ts`](scenarios/switches.md): runs after the `chromium` project: an administrator turns agent access off after a question that says how many keys stop, a cancel changing nothing; a key that worked gets `404`, Integration clients says why and leads back to Settings, and turned on again, after a question that says how many keys work at once, the same key works; telemetry turned off is said by the panel, which leads to Settings, and turned on again the panel says neither that it is off nor that a process stopped reporting.
- [`sso.spec.ts`](scenarios/sso.md): single sign-on through the stub identity provider (needs the overlay): a first sign-in creates an account, a matching one is linked, unlinked and linked again, sign-out ends the provider's session, a cancel and an administrator's refusal are said.
- [`sso-settings.spec.ts`](scenarios/sso-settings.md): runs after the `chromium` project: an administrator sees on the Settings page what single sign-on is on with, opens the form, which holds the stored values without the secret and shows the addresses to register; changed scopes wait for a test sign-in while people sign in as before, and the test comes back passed, with no account made and nobody signed in; a cancelled sign-in and a wrong secret are said in words and change nothing in use; with no accounts made at a first sign-in a stranger is refused and somebody with an account gets in; switching off and on asks first and the sign-in page follows; the card and the form in Polish on a narrow phone (needs the overlay).
- [`i18n.spec.ts`](scenarios/i18n.md): the language choice persists across reload and a fresh device.
- [`integration-clients.spec.ts`](scenarios/integration-clients.md): an MCP key is created, used, hidden from non-admins and revoked, and a revoked key still leads to its waiting suggestions; a key that sees one of two databases finds that one only, with a link into the other as a number, and the same key follows each change an administrator makes to its scope and lists, a save over a change made meanwhile writing nothing.
- [`changelog.spec.ts`](scenarios/changelog.md): the what's-new dot leads to the changelog and clears.
- [`command-palette.spec.ts`](scenarios/command-palette.md): Ctrl K jumps to pages and offers the administrator's quick action.
- [`telemetry.spec.ts`](scenarios/telemetry.md): the ADMIN telemetry panel (Hypatia's own vital signs): opened from the account menu, it reads memory against the container limit, the catalog's size and the import permits, survives a reload, and never shows to a regular user.
- [`dialog-readiness.spec.ts`](scenarios/dialog-readiness.md): `readyDialog` waits for the entrance transition, `readyCollapse` for a panel to finish opening.
- [`accessibility.spec.ts`](scenarios/accessibility.md): axe scans of every page, empty and populated; classifications of every colour in both colour schemes.
- [`responsive-layout.spec.ts`](scenarios/responsive-layout.md): lists, tree, graph and query editor stay usable at 390 px; every page fits a phone and passes axe there, in both languages.
- [`query-account-boundary.spec.ts`](scenarios/query-account-boundary.md): a private saved query stays with its author, a public one is read-only for others.
- [`databases.spec.ts`](scenarios/databases.md): add a PostgreSQL database, test, preview and import; rename and drop a column and re-import; read-only for non-admins; a Redis by schema document; a scheduled import at a chosen time and its email; an administrator adds a server's certificate to a connection and sees whom it trusts.
- [`redis.spec.ts`](scenarios/redis.md): an administrator adds a Redis (ACL user, logical databases, scan limits, the word for an unverified server), imports key patterns and a hash's field names, sees a cut-short scan called sampled, and no key name reaches a page; adds a Redis that has no password by saying so, and the form never lets one be left out by accident; an edit that leaves the password field alone keeps the stored password.
- [`postgres-tls.spec.ts`](scenarios/postgres-tls.md): an administrator adds a PostgreSQL with TLS and pastes the certificate of its authority, tests the connection, imports it and sees the connection verified; without that certificate the test says nobody vouches for the server's certificate; the test shows the certificate the server presents, and trusting it from there, with the password again, lets the connection in.
- [`explorer-and-lists.spec.ts`](scenarios/explorer-and-lists.md): the tree and its search, list filters that survive a reload, bulk classification.
- [`asset-page.spec.ts`](scenarios/asset-page.md): description, origin, classifications and inheritance; lineage and duplicate links; history; edit conflicts; unsaved text.
- [`graph.spec.ts`](scenarios/graph.md): levels, filters, focus and depth, following a node to its page; hiding and showing each kind of link and keeping only what is linked, from above the canvas.
- [`graph-positions.spec.ts`](scenarios/graph-positions.md): a person drags a table on the graph and finds the database as they left it after a reload and in another browser, while another person still sees the automatic layout; a click stays a click; a box moves by keyboard and by the buttons of its panel; a table that an import adds is put beside the arranged ones; the picture around one table stays automatic; one button, after a question, puts the database back to automatic.
- [`lineage.spec.ts`](scenarios/lineage.md): the flows of a database from source to result with their starting and end points, a table in focus with a depth for each side, the whole path of a column lit from an address, what a line says about the data, and the paths as a list: every starting point with its end point, the note a person wrote on a link under its step, where a column ends up from its page at both levels, a table or a column found in the whole catalog, a path shown in the picture, the paths that lead to a result to check, with the step it is at and the way to the list, narrowed to those alone by a switch, read again once the result is marked, and the picture coloured by what happens to the data, by owner and by one classification, with the results that lack it, the colouring chosen last remembered and left alone by a link that says another, a person who is no administrator marking one of them from the picture, which stays where it was, or saying with a reason that it does not need the classification and taking that back, and one table going a step further on its own, from its box and from its panel, and back.
- [`lineage-method.spec.ts`](scenarios/lineage-method.md): the person's side of lineage an agent read from code: a suggested link is approved, the agent's correction of its note and transformation shows from what to what while the catalog still says the old, and is approved under the same link; a suggested removal is rejected with a reason the agent reads.
- [`results-to-check.spec.ts`](scenarios/results-to-check.md): a person who is no administrator goes from the picture to the list of results to check of the whole catalog, marks one, says with a reason that another does not need the classification, takes that back, and goes back to the picture; several results are marked at once from the list, one request for each classification, and several are said not to need it, with one reason; a decision that no longer applies is listed with why and cleared, and one that applies again while its clearing is being confirmed is kept; the page of a column says what it is to check for, where it is decided, taken back and marked, and the page of its source says which results made from it are to check, where one is marked.
- [`suggested-links-graph.spec.ts`](scenarios/suggested-links-graph.md): the graph draws the links agents suggested only behind a switch that is off at first and remembered, lists them as links, leads to exactly the suggestions behind a line, and shows the link as confirmed once a person approves them.
- [`query.spec.ts`](scenarios/query.md): the product-brief questions, marked mistakes, saved queries, a question built in a form.
- [`duplicates.spec.ts`](scenarios/duplicates.md): candidate groups are confirmed and leave the list.
- [`classifications.spec.ts`](scenarios/classifications.md): create, apply, rename and delete a classification; what a regular user may do.
- [`owner-questions.spec.ts`](scenarios/owner-questions.md): from the menu to the list of the owners to decide, narrowed to one database; two assets whose owner set by hand differs from Toadie's, where following both is asked about and cancelled, then one is kept and one follows Toadie, and the kept one is found under Kept, where only following is offered (needs the overlay).
- [`owners.spec.ts`](scenarios/owners.md): add, edit and delete an owner; what a regular user may do; an owner on a schema, inherited by its table, replaced and cleared; tables found by an inherited owner or by having none, owners set in bulk, the query for tables nobody answers for; an owner tied to a team of Toadie (needs the overlay), named after it through a rename, not deleted until untied, and given through a linked entity to a schema and its table, which the list finds by it; an owner set by hand that differs from Toadie's, kept and then given up to follow Toadie, both told by the history (needs the overlay).
- [`toadie-references.spec.ts`](scenarios/toadie-references.md): a table is said to be the same as, or used by, an entity of Toadie by a pasted link or by typing it; the links open Toadie in a new tab; the schema's reference shows on its table and column; removing asks first; the Tables list is filtered by what is said about Toadie (used by, same as, not linked), a schema's reference counting for its tables.
- [`toadie-entity.spec.ts`](scenarios/toadie-entity.md): the page Toadie opens (`/toadie/<blueprint>/<identifier>`, a public address): what is linked to an entity in two groups, with classifications and owners, never redirecting; nothing linked yet, then a table linked from there; the sign-in round trip with an encoded slash, and a hard load.
- [`toadie-reading.spec.ts`](scenarios/toadie-reading.md): what Hypatia reads of Toadie (needs the overlay): an entity found by searching is linked and followed through a rename, on the page as it stands after "Read now", with the page Toadie opens under the new identifier, the card saying why no owner follows (its team tied to none, then two teams); a deleted entity reads as gone with no link, and one made again under its name is linked beside it; a name Toadie does not have is not found until an entity of it appears; an ordinary person sees the state of the reading without its buttons, and a title of 200 characters fits a phone and passes axe.
- [`toadie-agents.spec.ts`](scenarios/toadie-agents.md): what agents say about Toadie (needs the overlay): a write key's reference waits, the person sees the entity, the note and the owner that would follow and approves it, and the table has that owner; an unknown entity and a team are refused; the note of a suggested reference is rewritten while it is approved, and an owner other than the one Toadie names is approved after a warning and then waits for a decision; a suggested reference follows its entity through a rename, and approved together with another owner it says which one Toadie will name; a trusted key adds one at once, marked as an agent's, and removes it again.
- [`toadie-failing.spec.ts`](scenarios/toadie-failing.md): runs after the `chromium` project: a refused key, then a Toadie that is away, each said in words with the last good names kept, and the recovery; an older Toadie is held back, seen by an ordinary person without the button, and accepted by an administrator; an administrator edits the connection in the app, where a wrong key fails its test, another address asks for the key, switching reading off and on acts at once and the key is in no answer, while an ordinary person is refused; a linked database shows who uses it with their team, and the list goes and comes back as the relations that mean use are changed, without a new reading.
- [`overview.spec.ts`](scenarios/overview.md): the overview's tiles and classification counts lead to the filtered lists.
- [`suggestions.spec.ts`](scenarios/suggestions.md): a write key's suggestions wait and look unconfirmed, are approved in bulk, rejected from the keyboard with a reason the agent reads, approved over a change by hand or edited, decided by a regular user; approving over one reason is refused when another came up while the dialog was open, until the person looks again; everything the filters find is counted and decided in one go; a trusted key applies at once and a write key's import leaves comments out; the Tables and Columns lists badge and filter what waits and lead to exactly those suggestions; an agent's owner for a table that has one waits as "from one to the other" and is approved as it is or with another owner picked; a person reopens a rejected suggestion, which waits again under its id, and the agent takes back another of its own; one that was rejected again while its reopening was being confirmed stays rejected, with the newer reason.
- [`suggestion-mail.spec.ts`](scenarios/suggestion-mail.md): a person switches on the mail about waiting suggestions for themselves on the Suggestions page, it saves at once and survives a reload, an administrator cannot change it for them, and it fits a phone.
- [`shareable-filters.spec.ts`](scenarios/shareable-filters.md): a filtered Columns view is copied with "Copy link", opened by another person who signs in first, and what that person remembers on the page is still theirs afterwards.
- [`saved-filters.spec.ts`](scenarios/saved-filters.md): filters of Columns are saved under a name from the keyboard, changed and saved again, opened after a reload, shared and opened read-only by another person whose own remembered filters stay theirs; a private one stays with its maker; a database that is gone is left out with a note; the picker fits a phone.
- [`mcp.spec.ts`](scenarios/mcp.md): an agent with a trusted key annotates, links and imports; a read key cannot; the page shows the agent; a write key only suggests, and no key approves.
