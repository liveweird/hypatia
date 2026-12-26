# syntax=docker/dockerfile:1

# ── Stage 1: build the React SPA ──────────────────────────────────────────────
# Both build stages run on the BUILD platform (--platform=$BUILDPLATFORM) because they produce
# platform-independent artifacts: web/dist (static assets) and the installDist JARs. A multi-arch
# build (linux/amd64 + linux/arm64) therefore compiles each once, natively; only the runtime stage's
# RUN instructions can need emulation.
FROM --platform=$BUILDPLATFORM node:26-alpine@sha256:5f34ae846dc28d3666d2929d94301a3cf79ca946c36f467525ee869dfb171e33 AS web
RUN apk add --no-cache git
WORKDIR /web
# Install deps first for layer caching. --legacy-peer-deps per web/ README
# (openapi-typescript declares TS ^5 while the scaffold uses TS 6).
COPY web/package.json web/package-lock.json ./
RUN npm ci --legacy-peer-deps
COPY web/ ./
# .git is copied last so a new commit only busts the build layer, and the version
# stamp is computed explicitly here: the vite config's `git status` dirty check
# would always be a false positive in this stage (the worktree is just web/).
COPY .git .git
# schema.ts is committed, so `vite build` needs no running server / gen:api.
RUN GIT_SHA=$(git rev-parse --short HEAD) \
    GIT_COMMIT_TIME=$(git log -1 --format=%cI) \
    npm run build

# ── Stage 2: build the server distribution ────────────────────────────────────
# Pinned to the mise.toml build (temurin-21.0.13.1+2.0.LTS → the Docker Hub tag 21.0.13.1_2), not a
# floating "21-jdk" tag that can drift between pulls.
# The runtime-stage JRE below must stay on the same 21.0.13 update (infrastructure.test.js), but may
# run a later respin ahead.
# Every FROM is also pinned by multi-arch index digest (tag@sha256:...): the tag stays readable
# and Dependabot's docker ecosystem bumps tag and digest together.
FROM --platform=$BUILDPLATFORM eclipse-temurin:21.0.13.1_2-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d AS server
WORKDIR /src
# Gradle's downloaded plugins and dependencies, handed in by a machine that already has them: CI copies them from the runner's
# cache with .github/scripts/gradle-seed.sh, because a GitHub machine now and then cannot reach the plugin server from inside a
# build. Without a seed the directory holds only its .gitkeep and everything is downloaded here, as in a plain
# `docker compose up --build`. Nothing in it is trusted: dependency verification is on in every step below, so an artifact that is
# not the one gradle/verification-metadata.xml names fails the build, and what the seed lacks is downloaded as usual. The Gradle
# distribution is never in it: the wrapper downloads it and checks distributionSha256Sum. Only this build stage has the seed.
COPY docker/gradle-seed/ /root/.gradle/
# Copy build scripts + wrapper first so the Gradle distribution download caches.
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle/ gradle/
RUN ./gradlew --version --no-daemon
# Module build files + the dependency lockfiles (locking is ON — a missing lockfile fails the
# resolution, which is the point), then sources.
COPY gradle.lockfile settings-gradle.lockfile buildscript-gradle.lockfile ./
COPY core/build.gradle.kts core/gradle.lockfile core/buildscript-gradle.lockfile core/
COPY server/build.gradle.kts server/gradle.lockfile server/buildscript-gradle.lockfile server/
# The plugins of the build, in a layer of their own. Gradle's plugin server now and then does not answer, and one refused download
# ended a whole build: this step alone tries again. Nothing of ours is compiled here, so no error of ours is hidden, and what
# arrives is held to gradle/verification-metadata.xml as everywhere.
RUN for wait in 15 45 0; do \
        ./gradlew help --quiet --no-daemon && exit 0; \
        [ "$wait" = 0 ] || { echo "The build plugins did not load, trying again in ${wait}s" >&2; sleep "$wait"; }; \
    done; exit 1
COPY core/src/ core/src/
COPY server/src/ server/src/
# installDist keeps every dependency as its own JAR, so Flyway's ServiceLoader
# plugin discovery works exactly as under `:server:run` (a fat JAR collapses the
# duplicate META-INF/services descriptors and breaks Flyway at startup).
RUN ./gradlew :server:installDist --no-daemon

# ── Stage 3: runtime ──────────────────────────────────────────────────────────
# Same Temurin build as the JDK stage (mise.toml and jvmToolchain(21)), tag-and-digest-pinned. When
# the OS-layer scan goes red, move to the newest clean base for this update (a new digest or a later
# respin tag, which may run ahead of the JDK stage), never a runtime-only jump to a later update,
# never an ignore file.
FROM eclipse-temurin:21.0.13.1_2-jre@sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b AS runtime
# Ubuntu USN-9730-1 fixes CVE-2026-136270 (libc6 and its companions), and login.defs and passwd fix CVE-2026-150246. The archive keeps
# only the newest build of a package: when the build says "Version ... was not found", take the one `apt-cache policy` names.
# Remove this layer when a clean Temurin base ships.
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends --only-upgrade \
        libc6=2.43-2ubuntu2.9 libc-bin=2.43-2ubuntu2.9 \
        libc-gconv-modules-extra=2.43-2ubuntu2.9 locales=2.43-2ubuntu2.9 \
        login.defs=1:4.17.4-2ubuntu3.2 passwd=1:4.17.4-2ubuntu3.2 \
    && rm -rf /var/lib/apt/lists/*
# Non-root runtime user: the base image's default user is root, and the application never
# needs to bind a privileged port (8092) or write outside its own install directory. Created
# BEFORE the COPYs so `--chown` sets ownership in the copy layers themselves — a trailing
# `chown -R` would duplicate the whole install into one more layer under overlay2.
RUN useradd --uid 10001 --user-group --home-dir /app --no-create-home --shell /usr/sbin/nologin app
WORKDIR /app
# The directory development mode keeps its generated keys in when docker-compose.yaml mounts a named volume here (LOCAL_KEYS_DIR): a new
# volume takes over the owner and the mode of the image's directory, so the non-root user can write and nobody else can read it. In the
# shipped production mode nothing is ever written to it.
RUN install -d -o app -g app -m 0700 /app/keys
COPY --chown=app:app --from=server /src/server/build/install/server/ ./
COPY --chown=app:app --from=web /web/dist web
USER app
ENV WEB_STATIC_DIR=/app/web
# The shipped image runs in production mode: the JWT-secret and seed-password fail-closed
# checks are active, and HSTS + HTTPS redirect are on. Local demos (docker-compose.yaml)
# explicitly override this back to true.
ENV KTOR_DEVELOPMENT=false
# No outbound email unless the deployment opts in: a real deployment sets
# MAIL_TRANSPORT=smtp with real SMTP_* settings (production mode refuses `log`).
ENV MAIL_TRANSPORT=disabled
# glibc malloc otherwise keeps up to 8 x cores arenas, and each of the ~100 JVM threads pins its own
# 2 MiB; two arenas bound that native memory inside the container's memory limit.
ENV MALLOC_ARENA_MAX=2
# The build identity the telemetry sampler records beside the process (`telemetry_processes.build_version`/`build_commit`,
# observability.md "Telemetry"). Empty by default (a plain `docker build` or `docker compose up --build` leaves them unset and the
# columns null); pass `--build-arg HYPATIA_BUILD_VERSION=... --build-arg HYPATIA_BUILD_COMMIT=...` to stamp them. Declared after
# every COPY and RUN of the stage on purpose: an ARG value change only invalidates the layers after it, never the COPY layers above.
ARG HYPATIA_BUILD_VERSION=""
ARG HYPATIA_BUILD_COMMIT=""
ENV HYPATIA_BUILD_VERSION=$HYPATIA_BUILD_VERSION \
    HYPATIA_BUILD_COMMIT=$HYPATIA_BUILD_COMMIT
EXPOSE 8092
# Plain `docker run` gets a health status too. docker-compose.yaml keeps its explicit copy of this
# check (development mode, no redirect); Kubernetes ignores HEALTHCHECK and uses the probes in
# k8s/app-deployment.yaml. The -jre base ships curl.
# The image runs production mode, where HttpsRedirect answers a plain-HTTP request with a 301 and
# `curl --fail` treats a 3xx as success, so a bare probe would stay green whatever the database
# does. X-Forwarded-Proto: https marks the probe as already secure, but the app honours it ONLY
# with HTTP_BEHIND_PROXY=true (plugins/Http.kt) - which any real deployment behind its TLS
# terminator sets. So the check demands exactly 200: without that setting the 301 makes the
# container unhealthy (it cannot serve a browser either), and with it /readyz's DB round-trip
# decides (503 while PostgreSQL is away).
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=12 CMD test "$(curl --silent --max-time 2 --output /dev/null --write-out '%{http_code}' --header 'X-Forwarded-Proto: https' http://localhost:8092/readyz)" = 200 || exit 1
ENTRYPOINT ["/app/bin/server"]
