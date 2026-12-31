---
name: run-stack
description: How to run, package, and deploy the hypatia stack — docker compose, local dev (gradle + vite), local Kubernetes (OrbStack), installDist packaging, JVM memory tuning, and enabling SSO.
---

# Running, packaging, and deploying the hypatia stack

## Packaging

Package the server with `./gradlew :server:installDist` (output under `server/build/install/server/`, launcher `bin/server`). **Never use `:server:buildFatJar`**: it collapses the duplicate `META-INF/services/org.flywaydb.core.extensibility.Plugin` descriptors and the fat JAR fails at startup inside Flyway. `installDist` keeps each JAR separate, so Flyway's `ServiceLoader` discovery works as under `:server:run`.

## JVM memory

`applicationDefaultJvmArgs` in `server/build.gradle.kts` sets `-XX:+UseSerialGC -Xmx256m -XX:TieredStopAtLevel=1`. They apply to `bin/server` (and so the Docker image) and `:server:run`, not to the Gradle `test` task. SerialGC avoids G1's per-heap overhead, `-Xmx256m` caps a heap that holds no large caches, C1-only trims code-cache and compiler memory at the cost of peak CPU throughput (remove that flag if the service ever runs hot). `JAVA_OPTS` and `SERVER_OPTS` override per deploy. The container ceilings match: `mem_limit: 512m` in `docker-compose.yaml`, requests/limits `320Mi`/`512Mi` in `k8s/app-deployment.yaml`. The image also caps native memory (`MALLOC_ARENA_MAX`, see `.claude/docs/security.md` "Heap layout").

## Running the full stack

Compose publishes the app, PostgreSQL and Mailpit on **127.0.0.1 only**. That is a security boundary: the demo database and admin passwords and the captured reset/MFA mail must not be reachable from a LAN. Recreate existing containers to apply changed bindings; keep their volume.

- **One command:** `docker compose up --build` builds the SPA and the server, starts PostgreSQL and Mailpit, runs Flyway on boot and serves everything at `http://localhost:8092` (Swagger UI at `/openapi`; sign in as `admin@hypatia.local` / `changeme`). Mailpit is at `http://localhost:8032`. No mail is preset: the app writes it to its log (`docker compose logs app`) until an administrator fills in the mail settings (host `mailpit`, port 1025, no encryption, no username, from `hypatia@localhost`, public address `http://localhost:8092`; `README.md` "Mail"). `docker compose down` stops it; `-v` also drops the database volume and the `app-keys` volume (and the stored connection passwords with them).
- **Local development:** `docker compose up postgres` (host port **5442**) + `./gradlew :server:run` + `cd web && npm run dev` (Vite on **5183**, proxying `/api` to 8092). The ports avoid Lettuce's (8080, 5432, 5173, 8025), so both stacks can run side by side. `POSTGRES_CONNECT_RETRIES=0 ./gradlew :server:run` without PostgreSQL up fails at once instead of waiting.
- **CI:** `.github/workflows/e2e.yml` owns a disposable `hypatia-ci` Compose project on a fresh runner (with the SSO overlay), collects diagnostics and removes only that project's volume. Never point it at a shared daemon.

The demo compose file runs in development mode (`KTOR_DEVELOPMENT=true`) with no key committed: the app generates `DATA_ENCRYPTION_KEY` and `JWT_SECRET` on its first start and keeps them in the `app-keys` volume (`./gradlew :server:run`: `.local/keys`), so no setup step is needed. **A local backup needs those keys too** (copy-out and put-back commands: `README.md` "Keys", `k8s/BACKUP-RESTORE.md` "A local compose stack"); `docker compose down -v` removes them with the database, and a new key on an old database means that the stored connection passwords, the key of Toadie, the mail password and the client secrets of single sign-on are entered again (single sign-on is then tested again). **`:server:run` against the compose PostgreSQL needs the compose app's keys**, or each runner cannot read the passwords the other stored: copy the volume's two files into `.local/keys` (one-liner in `README.md` "Keys", "Two runners, one database"). A stack made before keys were generated is moved over by starting it once with the old key as `DATA_ENCRYPTION_KEY_PREVIOUS` (README "Keys") before its container is replaced. Any real deployment runs the image as shipped (`KTOR_DEVELOPMENT=false`), which refuses blank and published keys and the seed password (`.claude/docs/security.md`). Agent access (MCP) starts off everywhere, on the compose stack too: an administrator turns it on under **Settings → Agent access (MCP)**.

### Local Kubernetes (OrbStack)

The manifests in `k8s/` are the local-proof reference for a TLS-terminating ingress-nginx. The community ingress-nginx controller is retired, so a real deployment needs a maintained controller or the Gateway API; re-check the proxy contract then (`HTTP_PROXY_HOPS`, the narrowed forwarded-header list, `ProductionHttpTest`).

1. `docker build -t hypatia-app:latest .` (OrbStack's cluster shares the Docker image store; `imagePullPolicy: IfNotPresent`).
2. Install an ingress controller once and read its LoadBalancer address; pick the host `hypatia.<that-ip>.nip.io`.
3. `kubectl create namespace hypatia`, then create the out-of-band config BEFORE applying: the Secret `hypatia-secrets` (command in `k8s/templates/secret.yaml`: `JWT_SECRET`, `DATA_ENCRYPTION_KEY`, `POSTGRES_USER`/`POSTGRES_PASSWORD`, `ADMIN_INITIAL_PASSWORD`), the TLS Secret `hypatia-tls` (recipe in `k8s/templates/tls-secret.yaml`), and the ConfigMap `hypatia-config` for the optional settings, empty at first: `kubectl -n hypatia create configmap hypatia-config`. Mail has no setting here: an administrator sets it in the app after the first start (public address `https://$HOST`); until then none is sent.
4. `kubectl apply -f k8s/` (non-recursive on purpose: `k8s/templates/` must never be applied, because `kubectl apply` over an existing Secret replaces its values and would swap the real keys for placeholders). Then the Ingress from its template: `sed "s#hypatia.example.com#$HOST#g" k8s/templates/app-ingress.yaml | kubectl apply -f -`.
   `k8s/network-policies.yaml` comes with it: only the app reaches PostgreSQL, only the `ingress-nginx` controller (namespace and pod labels) reaches the app. Another controller needs both selectors changed first; OrbStack's built-in Kubernetes may not enforce NetworkPolicies without a plugin that does (Calico, Cilium). The rules and the check: `.claude/docs/security.md` "Network policies".
5. After rebuilding the image: `kubectl -n hypatia rollout restart deployment/app`.

The Ingress host (twice), the public address in the app's mail settings and the certificate SAN must agree; where single sign-on is on, a new host also takes a new test sign-in and the new addresses at the identity provider. The Deployment runs production mode with `HTTP_BEHIND_PROXY=true` and `HTTP_PROXY_HOPS=1`. Probes use `/healthz` (liveness, never touches the database) and `/readyz` (readiness: `SELECT 1`, bounded to 2 s, `plugins/Health.kt`), and every probe sends `X-Forwarded-Proto: https`, because production mode answers a plain-HTTP request with a redirect the kubelet would follow into a refused port. The `startupProbe` (30 x 5 s) must stay above Ktor's startup timeout, which covers Flyway waiting for PostgreSQL (`.claude/docs/persistence.md` "Cold start: Flyway waits for PostgreSQL"; pinned by `web/src/test/infrastructure.test.js`). For pod-direct API checks send `-H 'X-Forwarded-Proto: https'`.

- The database password lives inside PostgreSQL once the volume is initialised. Rotate it in both places (`ALTER ROLE` + new Secret + restart), never by deleting the volume.
- `DATA_ENCRYPTION_KEY` must be kept: without it the stored connection passwords, the key of Toadie, the mail password and the client secrets of single sign-on cannot be decrypted (`k8s/BACKUP-RESTORE.md`).
- Teardown: `kubectl delete -f k8s/` removes the workloads and the database volume. To stop but keep the data: `kubectl -n hypatia scale deployment app postgres --replicas=0`.
- Agent access (MCP), telemetry and single sign-on have no setting in the ConfigMap: an administrator sets them in the app, under **Settings**, without a restart (agent access and single sign-on start off; agents: `.claude/docs/integration-api.md`; single sign-on: "Enable Okta SSO" below).
- Growing an existing claim: before re-applying `k8s/` to a claim created with a smaller request, follow `k8s/BACKUP-RESTORE.md`, confirm the StorageClass allows expansion and take a verified backup.

### Image

The root `Dockerfile` has three stages: Node builds `web/dist`; a JDK stage runs `:server:installDist` (the committed lockfiles are copied in, so a missing lockfile fails the build; `docker/gradle-seed/` is copied into its Gradle home first: empty on your machine, so everything is downloaded, and in CI the runner's cached artifacts (`caches/modules-2` only, never the Gradle distribution), which `.github/scripts/gradle-seed.sh` puts there, so the plugins are not downloaded from inside Docker. Verification stays on either way, `.claude/docs/dependency-reproducibility.md` "Rule: the image build does not download what the runner already has"); a JRE runtime stage bundles the install image and the SPA, sets `WEB_STATIC_DIR=/app/web` and `KTOR_DEVELOPMENT=false`, runs as a non-root user and exposes 8092. `.git` is copied on purpose: the SPA stage derives the commit hash and time from it (`GIT_SHA`, `GIT_COMMIT_TIME`) for the version stamp (`web/CLAUDE.md` "Build version stamp"). PostgreSQL 18 images keep data in a versioned subdirectory, so the compose volume mounts `/var/lib/postgresql`.

## Enable Okta SSO

Single sign-on is set in the app, not in the deployment: an administrator fills in a form, tests it and switches it on. No variable, no ConfigMap key and no restart. It starts off; while on, "Sign in with <label>" stands above the password form, and password login keeps working. The server contract and the accepted risks are in `.claude/docs/security.md` "SSO login (OIDC)": read it before changing anything below.

**1. Before.** The public address (**Settings → Outgoing mail**, with or without a mail server) is the address people open Hypatia at: the redirect address is made from it. Production needs https; plain http only with `KTOR_DEVELOPMENT=true`. Switching on needs an administrator who has a password.

**2. Okta admin console.** Applications > Create App Integration > OIDC > Web Application.

- Grant type: Authorization Code. Enable **Require PKCE** (the server always sends S256).
- Sign-in redirect URI: `https://<host>/api/v1/login/sso/callback`, exactly.
- Sign-out redirect URI: `https://<host>/login`. Sign-out sends the browser to Okta's end-session endpoint; an unregistered URI shows an Okta error page there. The form shows both addresses, to copy.
- Assignments decide who can sign in at all. With **Create an account at the first sign-in** on, any admitted user gets an account: assign deliberately and list the admitted e-mail domains in the form (none = any domain, a warning at each start).
- Copy the client id and secret from the General tab.

**3. The form** (**Settings → Single sign-on**, administrators only).

- Issuer: `https://<org>.okta.com/oauth2/default` or `https://<org>.okta.com`; it must equal the `issuer` in `<issuer>/.well-known/openid-configuration` byte for byte.
- Client ID and client secret (the secret is never shown again; leave it blank to keep it).
- Label (`Okta`), scopes (`openid email profile`), admitted e-mail domains, and whether an account is created at the first sign-in (off at first: somebody without an account is then refused).
- Save, press **Test sign-in**, and then switch it on. The test goes through Okta, signs nobody in and creates no account; the values that pass it are the ones people sign in with. A later change of the issuer, client ID, secret, scopes or public address waits for a new test, and people go on signing in with what passed last.

**4. Verify.** `curl -s https://<host>/api/v1/login/options` answers `{"sso":{"label":"Okta"}}` when on and `{"sso":null}` when off (another instance may answer 5 s late). An ADMIN account, and an account with email MFA, is never linked to an Okta email: it keeps password login. The last administrator with a password can be neither deleted nor demoted, so admin access survives an Okta outage as long as that password is known.

**Sign-out check (manual, against the real tenant; the stub cannot prove Okta's behaviour).** With the sign-out redirect URI registered:
1. Sign in through Okta, sign out: you land on `/login` with the signed-out banner, and the next "Sign in with Okta" asks for credentials.
2. The same after the ID token expired (Okta ID tokens live one hour): Okta must still honour the expired `id_token_hint`.
3. Signing out after the Okta session already ended elsewhere lands on `/login` with no Okta error page.
4. With a different Okta user signed in in that browser, note what Okta shows; the sign-out must still end on `/login` or a page from which sign-in works.

**Unlinking an identity.** The Users list's Operations menu has **Unlink SSO identity** (not on your own row). It clears the stored subject and ends the account's sessions.
- New Okta subject, same email: unlink; the next sign-in links by email again.
- Detach for good: first enable email MFA on the account (or unassign the person in Okta), then unlink; otherwise the next sign-in re-links it. A passwordless ADMIN or MFA account cannot be unlinked until it has a password (`409`).
- Re-admit an identity blocked by deleting its user: find the refused attempt's `login.sso_failure` event (`reason=account_deleted`, with `userId`) in the log, then `curl -X DELETE -H "Authorization: Bearer <admin access token>" https://<host>/api/v1/users/<userId>/sso` (204). The next sign-in creates a fresh account where accounts are created at a first sign-in.

**Local proof without Okta.** `e2e/compose.sso.yaml` adds a stub OIDC provider (`e2e/stub-idp/server.mjs`, port 18090) and gives the app no setting. The suite's global setup sets the stack to it through the API (`e2e/tests/ssoSetup.ts`). Use it on a disposable project from the repo root:

```bash
docker compose -p hypatia-sandbox -f docker-compose.yaml -f e2e/compose.sso.yaml up -d --build --wait
(cd e2e && E2E_COMPOSE_PROJECT=hypatia-sandbox npx playwright test tests/sso.spec.ts)
docker compose -p hypatia-sandbox -f docker-compose.yaml -f e2e/compose.sso.yaml down --volumes --remove-orphans
```

By hand instead: public address `http://localhost:8092`, issuer `http://stub-idp:18090`, client ID `hypatia-e2e`, client secret `e2e-only-not-a-secret`.

`sso.spec.ts` skips itself when SSO is off and fails under `CI`. The base file's fixed container names and ports mean a second project cannot run beside the long-lived stack unchanged: add an untracked override that renames the containers and shifts the ports, set `E2E_BASE_URL`, `E2E_MAILPIT_URL` and `STUB_IDP_POST_LOGOUT_REDIRECT_URIS` (`<E2E_BASE_URL>/login`) to match (for another port of the stub also `STUB_IDP_PORT` and `E2E_SSO_STUB_URL`), and never `down -v` the default project.

## Reproducibility: what is pinned

Pinned: direct dependency versions (`gradle/libs.versions.toml`; `web/package.json` + `package-lock.json` installed with `npm ci`), the transitive Gradle graph (locking), the checksum of every resolved Gradle artifact (`gradle/verification-metadata.xml`), the Gradle distribution checksum, the toolchains (`mise.toml`), the Dockerfile, compose and k8s PostgreSQL images (tag and multi-arch digest) and every GitHub Action (full commit SHA). The rules, the regeneration command and the hand-maintained pins are in `.claude/docs/dependency-reproducibility.md`. Two `postgres:18-alpine` references stay tag-only on purpose, both throwaway test databases (Testcontainers in `PostgresTestSupport`, the backup drill in `e2e/scripts/backup-restore/drill.mjs`). The OrbStack shared image store and `hypatia-app:latest` are only the local path; there is no registry publishing yet. Builds without `.git` are not supported: `web/vite.config.ts` accepts `GIT_SHA` and `GIT_COMMIT_TIME` from the environment if that is ever needed.
