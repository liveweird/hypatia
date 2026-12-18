# Gradle dependency reproducibility

Two complementary, fail-closed controls plus an advisory scan:

- **Dependency locking** pins the selected module versions. Project classpaths: the root `gradle.lockfile` (the Kover configurations), `core/gradle.lockfile`, `server/gradle.lockfile`. Plugin classpaths: `buildscript-gradle.lockfile` in the root, `core/` and `server/` (each project's `buildscript` block activates locking for its own `classpath`). The imported Ktor version catalog: `settings-gradle.lockfile`.
- **Dependency verification** checks the SHA-256 of every resolved external artifact and its POM / module metadata against `gradle/verification-metadata.xml`. Gradle enables it whenever the file exists, so the Docker build's `./gradlew :server:installDist` is covered without a flag.
- **The Gradle advisory scan** (CI job `gradle-vulnerability-scan`, below) runs Trivy over every lockfile and fails on HIGH/CRITICAL.

Never run with `--dependency-verification lenient|off`, never add `trusted-artifacts`, `ignored-keys` or component exclusions to hide a mismatch, and never accept a changed checksum for an UNCHANGED coordinate as routine: treat it as a possible repository or cache integrity incident and verify the publisher's artifact (its `.asc` signature, with the key fetched by fingerprint from a keyserver, not from Maven Central).

## Rule: regenerate locks and checksums together

- **Applies when:** any change to `gradle/libs.versions.toml`, a `build.gradle.kts` dependency, constraint or plugin, or the Ktor catalog coordinate in `settings.gradle.kts`.
- **Requirement:** commit regenerated lockfiles AND `gradle/verification-metadata.xml` in the same change, produced by the command below from an EMPTY Gradle home.
- **Reference:** this document; `.github/workflows/ci.yml` (job `backend`).
- **Enforcement:** CI builds with `--dependency-verification strict` (a missing or mismatched checksum fails), and `web/src/test/infrastructure.test.js` pins that wiring and that every `*gradle.lockfile` is in the CI tripwire, the Trivy copy list and the Dockerfile `COPY`. The `git diff --exit-code` step after the build is only a tripwire (a plain build never writes locks or checksums); the strict build is the proof.
- **Exception:** none.

## Regenerating after a dependency change

Use an EMPTY Gradle home, so the metadata captures everything a fresh CI runner downloads (a warm `~/.gradle` hides parent POMs and BOMs), and name every task CI or the Docker build resolves (`build` for the compile, test, detekt and Kover classpaths, `:server:koverXmlReport` for the Kover reporter, `:server:installDist` for the Docker build):

```bash
# Testcontainers needs a Docker daemon; set DOCKER_HOST if it cannot find yours (CLAUDE.md "Commands").
GRADLE_USER_HOME=$(mktemp -d) ./gradlew --write-locks --write-verification-metadata sha256 \
  build :server:koverXmlReport :server:installDist --no-daemon
```

Then prove it from a second empty home, in strict mode, with no write flags:

```bash
GRADLE_USER_HOME=$(mktemp -d) ./gradlew --dependency-verification strict build :server:koverXmlReport :server:installDist --no-daemon
git diff --exit-code -- gradle/verification-metadata.xml gradle.lockfile settings-gradle.lockfile buildscript-gradle.lockfile core/gradle.lockfile core/buildscript-gradle.lockfile server/gradle.lockfile server/buildscript-gradle.lockfile
```

A clean pass there, not the generation run, is the proof that the metadata is complete. If a new resolvable configuration appears (a new subproject, plugin or task with its own classpath), add its resolving task to the command, or its artifacts never get a checksum and the first clean CI build fails.

Review the generated diff: lockfile changes match the requested bump; checksum additions are limited to the new coordinates; obsolete component entries are pruned in a focused review, not by recreating the file from a warm cache.

The Ktor Gradle plugin constrains `commons-lang3` to an open range. `server/build.gradle.kts`'s `buildscript` block pins it with `strictly(...)`; without that, the first upstream release after the recorded checksum would fail every cold resolution (Docker build, fresh clone, CI after its dynamic-version cache expires) under strict verification. Move that constraint deliberately, together with a regeneration.

## Rule: advisory floors, never gate exceptions

- **Applies when:** the Gradle advisory scan reports a HIGH or CRITICAL advisory. It runs on every push, PR and merge group and on `workflow_dispatch`; a newly published advisory can turn it red with no code change, which is the point.
- **Requirement:** a flagged module that Hypatia reaches only transitively gets a version FLOOR, never a gate exception: a `platform` or `constraints` entry in `server/build.gradle.kts` for the runtime and test classpaths (the `jackson-bom` platform, the `scram` and `guava` constraints, the `netty-bom` and `reactor-bom` platforms), or a literal `classpath(...)` constraint in a `buildscript` block for a plugin classpath (root: FreeMarker for Kover's reporter; `server/`: Jackson, plexus-utils, log4j and Guava for the Ktor plugin). Each carries a comment naming the advisory. `buildscript` blocks use literals because the version catalog does not exist there yet. Then regenerate as above.
- **Reference:** `.github/workflows/ci.yml` (`gradle-vulnerability-scan`), `gradle/libs.versions.toml` (the `jackson-bom`, `scram`, `guava`, `netty` and `reactor-bom` notes).
- **Enforcement:** the CI job (Trivy pinned by tag AND digest, `--include-dev-deps`) is part of the **Quality gate**; `infrastructure.test.js` pins that it scans every lockfile. `:server:checkDependencyAlignment` (in `check`) fails when a floor leaves a Netty, Jackson or Reactor family on several versions, because `platform()` only floors.
- **Exception:** the scan reads lockfile coordinates only, so a library a jar SHADES is invisible to it and to every floor. Today: the PostgreSQL JDBC driver (used by Flyway and by `connectors/PostgresConnector.kt`) bundles its own scram-client under `org/postgresql/shaded/`, older than the floor the R2DBC path gets (`gradle/libs.versions.toml` says so beside the driver). The exposure needs TLS to PostgreSQL. On every driver bump, look in the jar's `META-INF/licenses/com.ongres.scram/` folder and drop this note once it bundles the fixed version.

Run the scan locally with the CI image: copy the lockfiles into a temp tree (`gradle.lockfile`, `settings-gradle.lockfile`, `buildscript-gradle.lockfile`, and the `core/` and `server/` pairs) and run `docker run --rm -v <tree>:/scan:ro ghcr.io/aquasecurity/trivy:<tag>@sha256:<digest> fs --scanners vuln --include-dev-deps /scan` (tag and digest from `ci.yml`).

## Rule: the image's OS layer, never an ignore file

- **Applies when:** the CI job `image` ("Container image") reports a fixed HIGH or CRITICAL vulnerability in the OS packages of the amd64 runtime image. It runs on every push, PR and merge group and on `workflow_dispatch`; a newly published advisory can turn it red with no code change (the OS-layer twin of the rule above).
- **Requirement:** move the runtime stage to the newest CLEAN base image for the SAME Java update, a respin tag included: a new digest of the same tag is often not enough. Find candidates with `docker buildx imagetools inspect eclipse-temurin:<tag>-jre` (take the multi-arch INDEX digest) or the Docker Hub tag list, and re-scan the candidate locally with the script's Trivy flags before pinning it.
- **Requirement:** a later Java update is a `mise.toml` / toolchain decision first (the JDK stage, mise and CI move together), never a runtime-only jump. The JDK build stage stays on the mise/CI Java build; only the runtime JRE may run a same-update respin ahead of it.
- **Requirement:** never a `.trivyignore`, a severity downgrade or a skipped job.
- **Reference:** `.github/scripts/image-check.sh`, `.github/workflows/ci.yml` (`image`), the `Dockerfile`.
- **Enforcement:** the `image` job is part of the **Quality gate**; `infrastructure.test.js` pins that the script builds both platforms, scans with `--pkg-types os --ignore-unfixed --exit-code 1`, re-raises the scan's exit status, fails when the scan has no `os-pkgs` target or no report, never pushes, and uses the same Trivy pin as the Gradle advisory scan.
- **Exception:** the gap where the distribution has published a fix but no Temurin image carries it yet. `--ignore-unfixed` filters on the distro's fix status, not on what a Temurin digest contains, so every PR stays red until Temurin republishes: wait, then re-run the job. A temporary `apt-get install --only-upgrade <pkg>` in the runtime stage is allowed ONLY by the maintainer's explicit decision and is removed with the next clean base image. A failed Trivy DB download turns the job red with no report: re-run it. Only the OS layer is scanned; the application's Java dependencies are covered by the Gradle advisory scan over the lockfiles.

Hand-maintained pins: Dependabot bumps the Dockerfile's base images, the workflows' `uses:` actions (commit SHA plus tag comment), the k8s PostgreSQL (`docker` ecosystem over `/` and `/k8s`) and the compose and e2e-overlay images (the SSO stub identity provider and the e2e Redis, whose tag and digest move together with `RedisSourceFixture.kt`'s, which `infrastructure.test.js` compares; `docker-compose` ecosystem over `/` and `/e2e`), all tag@digest, but NOT images named inside `run:` steps or in `.github/scripts/image-check.sh`. Bump these three by hand, tag and digest together (the multi-arch index digest from `docker buildx imagetools inspect <image>:<tag>`): `ghcr.io/aquasecurity/trivy` (the same pin is in `ci.yml`'s Gradle advisory scan; `infrastructure.test.js` demands they match), `moby/buildkit` (the buildx builder) and `tonistiigi/binfmt` (the QEMU installer).

## Rule: the Dependabot fix-up is computed without privilege and applied by a person

- **Applies when:** a Dependabot PR on the `gradle` ecosystem (head branch `dependabot/gradle/...`) needs its lockfiles and `gradle/verification-metadata.xml` regenerated.
- **Requirement:** the `dependabot-gradle-fixup` workflow COMPUTES the regeneration and a maintainer APPLIES it; no workflow ever writes to a branch.
  - The workflow runs on `pull_request` (a Dependabot run gets a read-only token and no Actions secrets) and `workflow_dispatch` only, with `permissions: contents: read`, no cache and no write step. It checks out the PR head, runs the two-empty-home procedure above (generate, then the strict proof from a second home, then a `cmp` tripwire) and uploads ONLY the eight data files plus `manifest.json` as artifact `gradle-fixup-<head sha>` (7 days).
  - `.github/scripts/dependabot-gradle-fixup.sh apply <pr>` downloads the artifact for the PR's exact head SHA, validates it with `.github/scripts/gradle-fixup-validate.mjs` and commits it with the maintainer's own credentials by a plain fast-forward push (a rejected push means the head moved and the artifact is stale: re-run, never force). The artifact is untrusted data: the job ran the bumped dependency's build. `run <pr>` dispatches the workflow on the PR's branch.
  - The validator allows only the data files and `manifest.json`, metadata ADDITIONS only (the `<configuration>` block byte-identical, no trust/key/alternate-hash constructs, one `sha256` per artifact, no duplicates, the head's lines all still present) and lockfile grammar. It REFUSES an artifact that contradicts the spec: no lockfile resolves a bumped module's declared version, or an entry the artifact moved lands on an undeclared one (and `settings-gradle.lockfile` must pin the Ktor catalog coordinate `settings.gradle.kts` declares). Verdict `OK` applies; `REVIEW` applies only with `--accept-review` after a person read the listed changes; `REFUSED` never applies. REVIEW is everything the validator cannot explain from the spec diff: lockfile changes outside the requested bump, downgrades, configuration-only moves, and checksum additions outside the bump's groups that no lockfile line explains. It never prunes obsolete entries.
- **Reference:** `.github/workflows/dependabot-gradle-fixup.yml`, `.github/scripts/dependabot-gradle-fixup.sh`, `.github/scripts/gradle-fixup-validate.mjs`, `.github/dependabot.yml` (`rebase-strategy: disabled`: a Dependabot rebase would force-push over the fix-up commit; use `gh pr update-branch` or `@dependabot recreate`, then re-run the fix-up).
- **Enforcement:** `infrastructure.test.js` pins the workflow's triggers, read-only permissions, absence of secrets, write commands and caches, the job guards, the two distinct Gradle homes, the strict proof and the artifact retention, plus the script's syntax and the Dependabot setting; `web/src/test/gradleFixupValidate.test.js` pins each refusal. The workflow is NOT a required check and not a **Quality gate** dependency; the strict CI build on the applied commit remains the proof.
- **Exception:** a bump that needs a human decision (an advisory floor, paired versions such as the OpenTelemetry SDK and its Ktor instrumentation) is edited by hand first. A Gradle wrapper bump that changes the metadata schema line fails closed (REFUSED): use `local`, or regenerate by hand. The script's `local <pr>` mode is the fallback when the workflow cannot run: it runs the two documented commands above, each from its own empty Gradle home, in a detached worktree at the PR head, then takes the same validate, commit and push path. **`local` runs the bumped dependency's build on the maintainer's machine, with their credentials, SSH keys and Docker socket**; that build can tamper with the validator or the git configuration before validation, so the validator is no boundary in that mode. Use it only for a PR you trust.

## Dependabot

A Gradle PR edits `gradle/libs.versions.toml`, `settings.gradle.kts` (the Ktor catalog coordinate), the `"group:name:version"` literals in the kts scripts and the Gradle wrapper (with its `distributionSha256Sum` and `gradlew.bat`), and SOMETIMES `core/gradle.lockfile` and `server/gradle.lockfile`. It never edits `settings-gradle.lockfile`, any `buildscript-gradle.lockfile` or `gradle/verification-metadata.xml`, and a grouped PR normally also needs transitive lockfile deltas. Every Gradle bump PR therefore needs the regeneration above before the Quality gate can go green; the fix-up rule above is how it gets there. The Netty and Reactor families are excluded from the grouped PR (they must move together; `checkDependencyAlignment` fails otherwise). The OpenTelemetry SDK and its Ktor instrumentation have a group of their own: a new SDK alone breaks the start of the app, so leave that PR open until the instrumentation for it is out. npm is different: the committed `package-lock.json` plus `npm ci` governs, and Dependabot maintains it.
