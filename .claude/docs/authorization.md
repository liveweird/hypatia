### Authorization model

Layered RBAC in `server/src/main/kotlin/authz/` (`Guards.kt`, `Principal.kt`, `Exceptions.kt`). The domain
(databases, assets, links, classifications): [catalog-model.md](catalog-model.md); the query language:
[query-language.md](query-language.md).

- **Global roles are an additive set.** Every user is implicitly a regular user; `UserRole` (`users/User.kt`) is `ADMIN` or
  `USER`, and only additional roles travel on the wire: the `roles` array of the JWT, `LoginResponse` and `UserResponse`
  (`[]` = regular user). `isAdmin()` = `ADMIN` in `roles`. Storage is the single `users.role` column with a CHECK (V1);
  because the wire shape is already a set, a second role never changes issued tokens or clients. A request that names
  `USER` in `roles` is a `400` (`validateRoles`). ADMIN is the management role: it owns user management, the connections
  of databases, the classification registry, the list of owners, imports and integration keys. It gets no special access to anyone's content: the
  catalog is a shared workspace, and there an admin is an ordinary user.
- **Guards** are plain function calls at the top of a route handler, not a Ktor plugin: `call.caller()` parses the JWT
  claims into a `CallerPrincipal` (a missing or unknown claim is a `401`), then `requireAdmin(caller)`,
  `requireSelfOrAdmin(caller, targetUserId)` or `requireFeatureEnabled(caller, feature)`. New guards join `Guards.kt`, so the
  whole policy stays in one place.
- **Guards run first, and 403 wins over 400.** A guarded `POST` runs the guard before `call.receive`, so a non-admin's malformed
  body is a `403`, not the converter's `400`. Every `403` is a thrown `ForbiddenException`; the handler in
  `plugins/ErrorHandling.kt` emits the `authz.denied` audit event (method, path without query, `byUserId`), so route code never
  hand-rolls a `403`.
- **Existence disclosure (403 vs 404): pick one idiom per resource, on purpose.**
  - Guard-before-read: a forbidden caller gets a uniform `403` whether or not the id exists. Used where existence is
    sensitive: `GET /users/{id}`, every admin-only route, `GET`/`POST /integration-clients`.
  - Read-before-guard: missing is `404`, existing but forbidden is `403`. Acceptable where existence is no secret.
  - Hybrid, for a row whose existence is itself private: saved queries and saved filters. Someone else's PRIVATE one is a `404` on read and on
    mutation; someone else's PUBLIC one, which everybody lists anyway, is an honest `403` on mutation. The verdict is decided
    before the body is read (`requireChangeable`) and again inside the mutation's transaction, before the payload is sanitized or
    validated (`requireCreator`), so `403`/`404` win over `400`; the `PUT` route therefore does not sanitize or validate itself.
    Saved filters judge the same way (a changed `view` is a `400`, after the verdict), and add one rule: those of a deleted account
    are not found by anybody, on every route, while the rows are kept. Saved queries of a deleted account stay listed.
  - `403` means the caller may not act (self-delete); `409` means the state forbids it (the last administrator, the last one
    with a password ([security.md](security.md) "Accounts are admin-managed"), a link the database owns). Do not mix them.

#### Routes

Everything below needs a signed-in user unless the table says it is public. Every `/api/v1` operation not on the public list
answers a uniform `401` without a bearer.

| Route | Who |
|---|---|
| `GET /api/v1/databases`, `GET …/{id}` | any user; the `connection` object (host, port, database, user, schemas, TLS, schedule, trusted certificates) is returned to ADMIN only (`withoutConnection()` for everyone else; `hasConnection` stays visible). A failed import may name a selected schema it did not find |
| `POST`, `PUT`, `DELETE /api/v1/databases[/{id}]` | ADMIN |
| `POST …/databases/{id}/connection-test`, `POST …/sync-runs`, `POST …/schema-document` | ADMIN (they reach out to the database or rewrite its structure) |
| `GET …/databases/{id}/sync-runs`, `GET …/sync-runs/{runId}` | any user; the problem `PASSWORD_NOT_SET` (a named Redis takes connections without a password) is read as `AUTHENTICATION_FAILED` by everybody but an ADMIN, in these, in `lastSync` of the databases and in the recent imports of `GET /api/v1/overview` (`SyncRunResponse.forReader`) |
| `GET /api/v1/classifications[/{id}]` | any user |
| `POST`, `PUT`, `DELETE /api/v1/classifications[/{id}]` | ADMIN, guard before body and before id lookup |
| `GET /api/v1/owners[/{id}]` | any user |
| `POST`, `PUT`, `DELETE /api/v1/owners[/{id}]`, `PUT`, `DELETE …/owners/{id}/toadie-team` | ADMIN, guard before body and before id lookup. What an owner says of its team of Toadie is read by any user, with the list |
| `GET /api/v1/assets`, `…/{id}`, `…/{id}/links`, `…/{id}/events`, `…/{id}/duplicate-candidates`, `…/{id}/lineage-checks`, `GET /api/v1/duplicate-candidates` | any user |
| `PUT …/assets/{id}/metadata`, `POST …/assets/metadata` (bulk) | any user: the descriptions, classifications and owner of an asset belong to everyone (the list of owners is the administrators'); each edit is a history event |
| `GET`/`POST …/assets/{id}/toadie-references`, `GET`/`DELETE /api/v1/toadie-references/{id}`, `GET /api/v1/toadie` (the address of Toadie's pages and the state of reading it, never the address the server reads), `GET /api/v1/toadie-references?blueprint=&identifier=` (what is linked to one entity, for the page Toadie opens), `GET /api/v1/toadie/entities` (search the copy of Toadie's entities: blueprint, identifier and title only). The references of an asset also say who uses their entity according to Toadie: blueprint, identifier, title, teams and relation names of those users | any user, as links: what people say about an asset and an entity of Toadie belongs to everyone, and deleting one is deleting what anybody may enter. There is no update. A reference on a column is `400`; nothing here calls Toadie |
| `POST /api/v1/toadie/refresh` | ADMIN: it makes the server call Toadie, and with `accept` it replaces the copy with what another or an older Toadie says. The guard is first, so `403` wins over the `409` of a server that does not read Toadie and over the `400` of the body; then `409` for a hold that does not stand, then `429` (`toadie/ToadieRoutes.kt`, `ToadieSchedule.kt`). An integration key never reaches it |
| `GET`/`PUT /api/v1/toadie/connection`, `POST /api/v1/toadie/connection-test`, `GET /api/v1/toadie/relations` | ADMIN: where the server reads Toadie, with which key and which of its relations mean use, the call that tries it, and the relation names of the copy. The guard is first, so `403` wins over every `400`. The key is write-only: no answer holds it. An integration key never reaches them |
| `GET`/`PUT /api/v1/mail/settings`, `POST /api/v1/mail/settings-test` | ADMIN: how and where the server sends mail, and the test mail. The guard is first, so `403` wins over every `400`. The password is write-only: no answer holds it. The test mail goes to the caller's own address as the database has it, never to one of the request. An integration key never reaches them |
| `GET`/`PUT /api/v1/sso/settings`, `POST /api/v1/sso/settings-test` | ADMIN: with which provider, and how, people sign in through single sign-on, and the start of a test sign-in with the saved settings. The guard is first, so `403` wins over every `400`. The client secret is write-only: no answer holds it. An integration key never reaches them. The test ends at the public sign-in callback, where the signed attempt cookie stands for the starter, whose account is read again: the same active administrator with the same credential epoch, still signed in to the session the test was started in, else nothing is sent or changed (`security.md` "SSO login (OIDC)") |
| `GET /api/v1/switches`, `PUT /api/v1/switches/{name}` | ADMIN, reads included: what is turned on and off (agent access, telemetry). The guard is first, so `403` wins over the `404` of an unknown name and every `400`. An integration key never reaches them |
| `POST /api/v1/links`, `GET`/`PUT`/`DELETE …/links/{id}` | any user. A link imported from a database (`DATABASE` provenance) is `409` on change or delete: change it in the database and import again |
| `POST /api/v1/query`, `…/query/check`, `GET …/query/vocabulary` | any user (read-only; see [query-language.md](query-language.md)) |
| `/api/v1/saved-queries` | any user, per-user content as above: the list holds the caller's own queries plus everyone's PUBLIC ones; `PUT`/`DELETE` are creator-only; the name is unique per owner, case-insensitively (`409`) |
| `/api/v1/saved-filters` | any user, per-user content as above: the list (of one page, `view`) holds the caller's own plus everyone's PUBLIC ones; `PUT`/`DELETE` are creator-only, an ADMIN included; the name is unique per owner and page, case-insensitively (`409`), and one person keeps at most 50 on a page (`409`). Those of a deleted account are left out of the list and `404` by id, by a condition of the read: deleting the account writes nothing here. An integration key never reaches them (`authenticate` takes login tokens only) |
| `GET`/`POST`/`DELETE /api/v1/graph/positions` (where a person put the boxes of the graph) | any user, for themselves alone: every statement is narrowed to the caller's own rows, and no path or body names a person or a position, so nobody can ask for another's, an ADMIN included. There is no role guard and no `403`: `401` comes before `400`, and `DELETE` is `404` when the caller keeps nothing there. An integration key never reaches them |
| `GET /api/v1/graph`, `GET /api/v1/lineage`, `GET /api/v1/lineage/paths`, `GET /api/v1/lineage/checks`, `GET /api/v1/overview` | any user |
| `GET /api/v1/owner-questions`, `POST …/assets/{id}/owner-question/keep` and `…/follow` (which owner counts) | any user, as metadata edits: Follow takes an owner away, which everybody may do, and Keep changes none. There is no role guard, so `401` comes before `400`; an integration key never reaches these routes |
| `POST /api/v1/lineage/exemptions`, `GET`/`DELETE …/lineage/exemptions/{id}` (a result does not need a classification of its source) | any user, as metadata edits: removing the classification from the source, which silences more, is open to everybody too. Taking another person's decision back is the same act as anybody may make. There is no role guard, so `401` comes before `400`; an integration key never reaches these routes |
| `GET /api/v1/suggestions` | any user: what an agent suggested is read like the catalog it is about. Every signed-in user therefore sees the key's name and id, the names of those who decided and their reasons; on purpose, as the history of an asset already names keys ("via an agent"). An integration key never reaches it (`authenticate` takes login tokens only) |
| `POST /api/v1/graph/suggested-links` | any user, as `GET /graph`: where waiting link suggestions run between the nodes on screen, their kind, add or remove, and how many, never what (no text, note or key). A read sent as a POST. An integration key never reaches it |
| `GET /api/v1/suggestions/counts` | any user, as the list it leads to: only how many wait about a table or column, never what. An integration key never reaches it |
| `POST /api/v1/suggestions/reject` | any user: rejecting is judging, as approving is, and any signed-in person may edit the metadata it concerns. The service refuses a service account for whoever calls it (`requireHumanDecider`, first in the service, so `403` wins over what the service judges as `400`; the route decodes the body before that, so a body that cannot be decoded is a `400` for whoever sent it, and only people send it: an integration key never reaches the route). The reason is shown to every signed-in user who reads the list, to the key whose suggestion it was (`list_suggestions`, never another key's), and to the agent that suggests the same again (`refused`) |
| `POST /api/v1/suggestions/approve` | any user: approving a description is the same act as typing it, which any signed-in person may do. The approver, not the agent, is the author of what is entered (`annotated_by`, `added_by`, a link's `created_by` with provenance `USER`, a reference's `created_by`, the event's user), and the history names the key (`suggestedBy`). Adding or removing a link is the same act as through `/api/v1/links`, and a reference to Toadie as through `/api/v1/assets/{id}/toadie-references` and `/api/v1/toadie-references/{id}`, which any signed-in person may do. The service refuses a service account for whoever calls it (`requireHumanDecider`, first in the service, so `403` wins over what the service judges as `400`; the route decodes the body before that); an integration key never reaches the route |
| `POST /api/v1/suggestions/{id}/approve` | any user, as the bulk approval, whose guard it has (`requireHumanDecider` first in the service, the route having decoded the body before; no route for a key). A person may change the value while approving it, and may approve over a newer value with `force` and the revision they saw: both are things they could have typed by hand, so neither needs more than a signed-in person |
| `POST /api/v1/suggestions/{id}/reopen` | any user, as rejecting: taking a rejection back is the same judgement, also of another person's. `requireHumanDecider` first in the service, the route having decoded the body before; no route for a key |
| `/api/v1/users` list, create, `PUT`/`DELETE {id}`, `DELETE {id}/sso`, `PUT {id}/features` | ADMIN, reads included |
| `GET /api/v1/users/{id}`, `PUT {id}/password`, `PUT {id}/language` | the target user or ADMIN (`requireSelfOrAdmin`, guard before read) |
| `PUT /api/v1/users/{id}/suggestion-mail` | the target user ONLY (`requireSelf`): an administrator is refused like anybody else, because nobody may sign somebody else up for mail. Guard before the body (`403` over `400`), idempotent; `503` when turning it on where the deployment sends no mail (turning it off always works); an integration key never reaches it |
| `/api/v1/integration-clients` (list, create, `GET {id}`, `PUT {id}/access`, `POST {id}/revoke`) | ADMIN, reads included; the guard runs before any body is read. `PUT {id}/access` changes what a live key may do and reach |
| `GET /api/v1/telemetry/current`, `GET /api/v1/telemetry/history?group=&range=` | ADMIN, reads included (operational data: process sizes, container limits, pressure and storage figures): `requireAdmin(call.caller())` is the FIRST statement, before any query parameter is read, so a non-ADMIN gets `403` for any query and 403 outranks the history's `400`. Read-only: no audit event of their own, a denial is the generic `authz.denied`. Per-user rate limit (`security.md` "Telemetry"); shapes and the stale-process rule in `observability.md` "Telemetry". `TelemetryRoutesTest` |
| `/integration/mcp` | an integration key, never a login JWT ([integration-api.md](integration-api.md)). A `write` or `trusted` key may do two things a USER may not: create a database without a connection and import a schema document into one, at once. An ADMIN decides that by minting the key. What a `write` key enters through `annotate_assets`, `add_links`, `update_links` and `remove_link` is only suggested, and no key of any scope can approve or reject it (the routes take login tokens only). Its imports are not suggestions: they apply at once and unreviewed, but bring the structure only (names, types, default expressions, allowed values, keys, foreign keys): its comments and `derivedFrom` lineage are left out and counted (`leftOut`), since they wait for a person everywhere else. A `trusted` key's import brings those too (comments shown as the description where there is none; the links cannot be removed by hand). Every text that is structure (names, type texts, default expressions, allowed values, key definitions, constraint names), and a `trusted` key's comments, reach other agents as they are. Whether a `write` key may keep doing that is a decision of the product, not a property of the guard |
| `login`, `login/mfa`, `login/options`, `login/sso/start`, `login/sso/callback`, `login/sso/exchange`, `refresh`, `password-reset`, `password-reset/confirm` | public; their rate limits, and the one route without, are in `.claude/docs/security.md`; `/healthz` and `/readyz` are public too |
| `POST /api/v1/logout` | the signed-in principal, its own session family only |

Why the split: reading the catalog and curating what is known about it is a shared job, so any user may write descriptions,
classifications and links. Whatever makes the server reach outside (a connection, an import) or defines shared vocabulary
(classifications, owners) is an administrator's decision. A person who can edit a connection could otherwise point it at a server
of their own and read the stored password there, so changing the host, port or user of a connection requires the password again
(`DatabaseService.passwordFor`). The engine of a database never changes.

#### Users and sessions

- **Last administrator.** Deleting or demoting the last active ADMIN is `409` (decided in the same transaction as the write, so
  two concurrent requests cannot both pass). So is the last one with a password
  ([security.md](security.md) "Accounts are admin-managed"). Deleting your own account is `403`, checked before any read: it is a
  lockout, not management. `DELETE /users/{id}/sso` on yourself is `403` for the same reason.
- **Passwords.** At least 10 characters (`MIN_PASSWORD_LENGTH`) and at most 71 UTF-8 bytes (`MAX_PASSWORD_BYTES`, the bcrypt
  ceiling), else `400`. A self-change, an admin's included, requires a correct `currentPassword` (else `403`, audited
  `password.change_denied`), checked BEFORE the length validation. An admin setting another user's password does not. Passwords
  are generated client-side and stored only as bcrypt hashes; no response carries plaintext.
- **Credential epoch.** `users.auth_version` is advanced in the same transaction by every password change, role change, e-mail change and SSO
  unlink. Login registers a session family (`auth_sessions`, shared `sid` in both tokens) against the epoch read while verifying
  the password. The bearer verifier requires a live family and the user's current `auth_version` on EVERY request, besides
  signature, issuer, audience, expiry, token type and blocklist. `POST /refresh` renews the same family under a user-row lock;
  `POST /logout` deletes the principal's family, which revokes every token of that login on every instance. A request already
  authorized may finish.
- **Reset-link capability.** `password-reset` and `password-reset/confirm` have no JWT guard. A live, single-use grant authorizes
  one thing: replacing the password of its bound active account. Confirmation checks the grant before validating the password,
  then rechecks expiry and the epoch under a user-row lock while consuming it. Invalid, expired, replayed and deleted-account
  grants all answer the same `401`. Confirming ends all earlier sessions and pending MFA challenges; signing in (with MFA when
  on) is still needed. Storage, throttling and delivery: `.claude/docs/security.md`.
- **Outage is never `401`.** If the revocation or session lookup inside token validation throws, the answer is the catch-all
  `500` (`plugins/Security.kt`): see `.claude/docs/security.md` "An outage reads as 500, never 401".

#### Feature flags

`Feature` (`users/User.kt`) holds the closed set of per-user flags, stored as the DISABLED set in `user_disabled_features` (no
row = enabled), so a new flag needs no migration. Today there is one, `MFA`, inverted: every user starts with the row present
(the V3 seed and `UserService.create`), so email MFA is opt-in, and it gates the login flow only. No route calls
`requireFeatureEnabled`; the first feature-gated area must run it as its first guard, before any read, so a disabled caller gets a
uniform `403`.

`PUT /users/{id}/features` is ADMIN only, self allowed (an admin can always restore their own flags), replaces the whole set
(an array without `MFA`, an empty one included, ENABLES the second factor), is idempotent, and audits `user.features_changed`
only on a real change. The set rides both tokens as the `disabledFeatures` claim (a missing claim means empty, an unknown value
is `401`), so a change reaches the target at the next refresh or login. The users list filters on `feature` plus
`featureEnabled`, which must come together (else `400`).

`PUT /users/{id}/language` changes the one per-user language (the UI at sign-in and every email); an unsupported code is `400`
after the guard. The whole-user `PUT` never touches it.

`PUT /users/{id}/suggestion-mail` is the one `/users/{id}` write that is **self only**, `requireSelf` (`Guards.kt`): it chooses the mail about waiting
suggestions (`catalog-model.md` "Suggestions"), and an administrator has no more say over it than anybody else. The choice is read in
`UserResponse.suggestionMail` (the person or an administrator reads it with `GET /users/{id}`), the whole-user `PUT` never touches it, and a
service account cannot have it (CHECK `ck_users_suggestion_mail_human`).

#### Service accounts

- **Applies when:** reading, listing, mutating or authenticating a `users` row with `service_account = TRUE`.
- **Requirement:** a service account never authenticates and is never managed as a person. Login and the password-reset request
  resolve accounts through `UserService.findWithIdByEmail`, which excludes it; session and reset-grant code add
  `service_account = FALSE` to their row locks; the `/api/v1/users` surface reads through `UserService.human()` (active and not
  a service account), so it answers a uniform `404` on every `{id}` operation and is never listed. A CHECK forbids
  `role = 'ADMIN'` on it and an SSO link on it. Its email is in the reserved domain `SERVICE_ACCOUNT_EMAIL_DOMAIN`
  (`users/Validation.kt`): a human create or update naming it is `400`, and SSO refuses it (`domain_not_allowed`). Rows are
  inserted only by `IntegrationClientService` through `insertServiceAccountInTransaction`, one per integration client, and
  soft-deleted when that client is revoked; the row stays so `created_by` attribution survives.
- **Reference:** `users/UserService.kt`, `auth/AuthSessionService.kt`, `auth/PasswordResetService.kt`, `V1__init.sql`.
- **Enforcement:** `UserRoutesTest`, `LoginTest`, `PasswordResetTest`, `AuthSessionServiceTest`, `PasswordResetServiceTest`.
- **Exception:** none; no route creates or edits a service account directly.

#### SSO accounts

- **Applies when:** an account is created, linked or signed in through the OIDC flow (`auth/sso/`).
- **Requirement:** the identity provider proves WHO signs in and nothing else. Role, feature flags and language stay the
  application's. Resolution (`SsoAccounts`): a matching (issuer, subject) is that user, and a deleted one is refused
  (`account_deleted`) until an ADMIN releases the link; otherwise an active account with the same email is linked, except an
  ADMIN or an MFA-enabled one (`link_refused`) or one already linked to another identity (`subject_conflict`); otherwise a plain
  `USER` with no password is created where an administrator has switched on accounts at a first sign-in, and refused
  (`account_missing`) where not. An email from a claim is never written over a stored one. `DELETE /users/{id}/sso`
  (ADMIN, registered whether or not SSO is on) clears the link under the row lock and advances `auth_version` in the same
  transaction. Order of answers: `requireAdmin`, self check `403`, uniform `404` for an unknown id, a service account or a
  deleted row without a link, `404` for an unlinked active row, `409` (`urn:hypatia:password-not-set`) for an active
  passwordless ADMIN or MFA-enabled account (it would never re-link and could not sign in). It is the one `/users/{id}` operation
  that also reaches a soft-deleted human row, because that row's retained link is what blocks the identity at sign-in.
- **Reference:** `auth/sso/SsoAccounts.kt`, `users/UserService.kt` (`resolveSsoIdentity`, `unlinkSso`), `.claude/docs/security.md` "SSO login (OIDC)".
- **Enforcement:** `SsoLoginTest`, `SsoUnlinkTest`, `PasswordlessAccountTest`.
- **Exception:** none.

#### Machine clients

Integration keys authenticate only `/integration/*`; a login JWT cannot, and a key cannot call `/api/v1`. A key has a
`read`, `write` or `trusted` scope, ranked in that order, and a reach: the databases it sees and, among them, those it may change. An
ADMIN sets both when the key is made and may change them later, the key staying the same
([integration-api.md](integration-api.md) "Keys and clients" and "What a key reaches"). A key whose scope ranks below what a tool needs gets the tool result `FORBIDDEN`
(audited `integration.scope_denied`, with the tool and the scope it `needs`; all eight write tools need `write`). A `write` key's entries through
`annotate_assets`, `add_links`, `update_links`, `remove_link`, `add_toadie_references` and `remove_toadie_reference` are suggestions that a person approves, a `trusted` key's apply at once; an agent never
approves. A `write` key's `import_schema` applies at once and unreviewed but brings the structure and foreign keys only (comments and `derivedFrom` lineage are left out); a `trusted` key's brings those too, as an administrator's document over REST and an import over a connection do.
Writes made through a key are attributed to the client's service account. Key management is ADMIN-only and works while the
endpoint is disabled. Details: [integration-api.md](integration-api.md).

#### Errors

`UnauthorizedException` (401), `ForbiddenException` (403), `NotFoundException` (404), `ConflictException` (409) and
`TooManyRequestsException` (429) live in `authz/Exceptions.kt` and are mapped in `plugins/ErrorHandling.kt`; bodies are RFC 7807
`application/problem+json` (`respondProblem`). A `null` read becomes `orNotFound("<Resource>")`, never a hand-rolled response.
Caller-specific `429`s (the login lockout) must be thrown as `TooManyRequestsException`: the status handler rewrites any other
`429` into a generic body. Rule IDs: `api-guidelines/API-GUIDELINES.md` (API-ERR-*).

#### Enforcement

`GuardsTest` (the guard matrix); `AdminRouteOrderTest` (403 and 401 before an unreadable body and a missing id, on every admin
write of the catalog); `AnonymousAccessTest` (the bearer challenge shape and a sweep over every non-public operation
of the committed spec, asserting the public set equals a conscious allowlist); `NegativeIdTest` (a negative id segment is `400`);
`UserRoutesTest`, `PasswordChangeTest`, `FeatureFlagsTest`, `UserLanguageTest`, `SessionRevocationTest` (users and sessions);
`IntegrationClientSecurityTest` (a login JWT fails the integration surface and a key fails `/api/v1`); `AuditTest` (denial and
mutation events). A new route ships with its guard-order test: 401 without a token, 403 for a non-admin on an admin route
(a new admin write joins the list in `AdminRouteOrderTest`), and 404 after the guard.
