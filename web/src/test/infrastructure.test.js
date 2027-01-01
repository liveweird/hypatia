import { execFileSync, spawn, spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { fileURLToPath } from "node:url";
import { delimiter, dirname, join, resolve } from "node:path";
import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { parse, parseAllDocuments } from "yaml";
import { lockfiles } from "./repoLockfiles.js";

// Read repository configuration as test data without exposing it through Vite's dev server.
const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "../../..");
const composeSource = readFileSync(resolve(repoRoot, "docker-compose.yaml"), "utf8");
const ssoOverlaySource = readFileSync(resolve(repoRoot, "e2e/compose.sso.yaml"), "utf8");
const toadieOverlaySource = readFileSync(resolve(repoRoot, "e2e/compose.toadie.yaml"), "utf8");
const redisOverlaySource = readFileSync(resolve(repoRoot, "e2e/compose.redis.yaml"), "utf8");
const pgTlsOverlaySource = readFileSync(resolve(repoRoot, "e2e/compose.pg-tls.yaml"), "utf8");
const e2eStackSource = readFileSync(resolve(repoRoot, "e2e/stack.ts"), "utf8");
const ciSource = readFileSync(resolve(repoRoot, ".github/workflows/ci.yml"), "utf8");
const imageCheckPath = resolve(repoRoot, ".github/scripts/image-check.sh");
const imageCheckSource = readFileSync(imageCheckPath, "utf8");
const gradleSeedPath = resolve(repoRoot, ".github/scripts/gradle-seed.sh");
const gradleSeedSource = readFileSync(gradleSeedPath, "utf8");
const e2eSource = readFileSync(resolve(repoRoot, ".github/workflows/e2e.yml"), "utf8");
const toolchainSource = readFileSync(resolve(repoRoot, "mise.toml"), "utf8");
const dockerfileSource = readFileSync(resolve(repoRoot, "Dockerfile"), "utf8");
const dependabotSource = readFileSync(resolve(repoRoot, ".github/dependabot.yml"), "utf8");
const appDeploymentSource = readFileSync(resolve(repoRoot, "k8s/app-deployment.yaml"), "utf8");
const applicationYamlSource = readFileSync(resolve(repoRoot, "server/src/main/resources/application.yaml"), "utf8");
const removedVariablesSource = readFileSync(resolve(repoRoot, "server/src/main/kotlin/infra/RemovedVariables.kt"), "utf8");
const e2eSsoSetupSource = readFileSync(resolve(repoRoot, "e2e/tests/ssoSetup.ts"), "utf8");
const openTelemetrySource = readFileSync(resolve(repoRoot, "core/src/commonMain/kotlin/OpenTelemetry.kt"), "utf8");
const postgresDeploymentSource = readFileSync(resolve(repoRoot, "k8s/postgres-deployment.yaml"), "utf8");
const appServiceSource = readFileSync(resolve(repoRoot, "k8s/app-service.yaml"), "utf8");
const postgresServiceSource = readFileSync(resolve(repoRoot, "k8s/postgres-service.yaml"), "utf8");
const networkPoliciesSource = readFileSync(resolve(repoRoot, "k8s/network-policies.yaml"), "utf8");
const secretTemplateSource = readFileSync(resolve(repoRoot, "k8s/templates/secret.yaml"), "utf8");
const appIngressSource = readFileSync(resolve(repoRoot, "k8s/templates/app-ingress.yaml"), "utf8");
const cryptoSource = readFileSync(resolve(repoRoot, "server/src/main/kotlin/infra/crypto/Crypto.kt"), "utf8");
const fixupWorkflowSource = readFileSync(resolve(repoRoot, ".github/workflows/dependabot-gradle-fixup.yml"), "utf8");
const serverBuildSource = readFileSync(resolve(repoRoot, "server/build.gradle.kts"), "utf8");
const viteConfigSource = readFileSync(resolve(repoRoot, "web/vite.config.ts"), "utf8");
const fixupValidatorPath = resolve(repoRoot, ".github/scripts/gradle-fixup-validate.mjs");
const fixupCliPath = resolve(repoRoot, ".github/scripts/dependabot-gradle-fixup.sh");

// Whole whitespace-delimited tokens of a text (quotes stripped): a plain substring check would let
// "gradle.lockfile" hide inside "settings-gradle.lockfile".
const tokens = (text) => new Set(text.split(/\s+/).map((token) => token.replace(/^["']|["']$/g, "")));

// A runtime tag follows the toolchain tag ("21.0.12_8" or the respin "21.0.12.1_1") when it is the
// same feature/update line, optionally as a respin ("21.0.12.N_M"); a different update (21.0.13_9)
// must fail.
function runtimeFollowsToolchain(runtimeTag, toolchainTag) {
  const base = toolchainTag.split("_")[0].split(".").slice(0, 3).join(".");
  return new RegExp(`^${base.replaceAll(".", "\\.")}(\\.\\d+)?_\\d+$`).test(runtimeTag);
}

// One Temurin build has three spellings. mise.toml names it like Adoptium's release ("21.0.13+9.0.LTS",
// a respin "21.0.13.1+2.0.LTS"); setup-java needs Adoptium's SEMVER, which folds a respin into the build
// number — "21.0.12+101.0.LTS" for 21.0.12.1+1 (patch*100+build) but "21.0.13+100000002.0.LTS" for
// 21.0.13.1+2 (patch*100000000+build): Adoptium changed the encoding between the two respins, so both
// are decoded; and Docker Hub's eclipse-temurin tag spells it "21.0.13.1_2" (underscore, suffix dropped).
function temurinBuildOf(version) {
  const [, update, respin, build] = version.match(/^(\d+\.\d+\.\d+)(?:\.(\d+))?\+(\d+)\.\d+\.LTS$/) ?? [];
  if (!update) throw new Error(`unrecognised Temurin version ${version}`);
  const number = Number(build);
  if (respin !== undefined) return { update, respin: Number(respin), build: number };
  if (number >= 100_000_000) return { update, respin: Math.floor(number / 100_000_000), build: number % 100_000_000 };
  if (number >= 100) return { update, respin: Math.floor(number / 100), build: number % 100 };
  return { update, respin: 0, build: number };
}

function dockerTagOf(version) {
  const { update, respin, build } = temurinBuildOf(version);
  return respin > 0 ? `${update}.${respin}_${build}` : `${update}_${build}`;
}

const GATE_JOBS = ["server-tests", "backend", "frontend", "gradle-vulnerability-scan", "image", "e2e", "versions", "heap"];

describe("deployment and verification safety defaults", () => {
  it("uses the full Temurin version from the local toolchain in CI", () => {
    const ci = parse(ciSource);
    const javaSetup = ci.jobs.backend.steps.find((step) => step.uses?.startsWith("actions/setup-java@"));
    const localVersion = toolchainSource.match(/^java = "temurin-([^"]+)"$/m)?.[1];
    expect(localVersion).toBeTruthy();
    expect(javaSetup.with.distribution).toBe("temurin");
    // The SAME build, each in its own spelling (CI takes Adoptium semver, mise its release name).
    expect(temurinBuildOf(javaSetup.with["java-version"])).toEqual(temurinBuildOf(localVersion));
  });

  it("publishes every demo service on loopback, never on the LAN", () => {
    const compose = parse(composeSource);
    const ports = Object.values(compose.services).flatMap((service) => service.ports ?? []);
    expect(ports).toHaveLength(3);
    for (const port of ports) expect(port).toMatch(/^127\.0\.0\.1:\d+:\d+$/);
  });

  it("publishes the app on 8092, PostgreSQL on host port 5442 and the Mailpit UI on 8032, with SMTP kept internal", () => {
    const { services } = parse(composeSource);
    expect(services.app.ports).toEqual(["127.0.0.1:8092:8092"]);
    expect(services.postgres.ports).toEqual(["127.0.0.1:5442:5432"]);
    expect(services.mailpit.ports).toEqual(["127.0.0.1:8032:8025"]);
    expect(applicationYamlSource).toContain("jdbc:postgresql://localhost:5442/hypatia");
  });

  it("limits the temporary files of PostgreSQL alike in compose and in k8s", () => {
    const limit = (words) => words.find((word) => word.startsWith("temp_file_limit="));
    const inCompose = limit(parse(composeSource).services.postgres.command);
    const inK8s = limit(parse(postgresDeploymentSource).spec.template.spec.containers[0].args);

    expect(inCompose).toMatch(/^temp_file_limit=\d+MB$/);
    expect(inK8s).toBe(inCompose);
  });

  it("names every compose and k8s resource hypatia*", () => {
    const { services, volumes } = parse(composeSource);
    for (const service of Object.values(services)) expect(service.container_name).toMatch(/^hypatia-/);
    expect(Object.keys(volumes)).toEqual(["postgres-data", "app-keys"]);
    for (const source of [appDeploymentSource, postgresDeploymentSource]) expect(parse(source).metadata.namespace).toBe("hypatia");
    expect(parse(secretTemplateSource).metadata).toMatchObject({ name: "hypatia-secrets", namespace: "hypatia" });
  });

  it("sets only environment variables the server reads, in compose and in the k8s Deployment", () => {
    // application.yaml is the truth for which variables exist ("$NAME:default"); OTEL_* belong to the OpenTelemetry SDK.
    const read = new Set([...applicationYamlSource.matchAll(/"\$([A-Z0-9_]+):/g)].map((match) => match[1]));
    const names = [
      ...Object.keys(parse(composeSource).services.app.environment),
      ...parse(appDeploymentSource).spec.template.spec.containers[0].env.map((entry) => entry.name),
    ];
    for (const name of names) {
      if (name.startsWith("OTEL_")) continue;
      expect(read.has(name), `${name} is not read by application.yaml`).toBe(true);
    }
  });

  it("leaves agent access and telemetry to the Settings page: no environment variable switches them", () => {
    // With the server reading neither, the test above keeps them out of compose and the k8s Deployment too.
    expect(applicationYamlSource).not.toMatch(/INTEGRATION_ENABLED|TELEMETRY_ENABLED/);
  });

  it("commits no key: compose leaves both blank and keeps what the app generates in a volume the image prepares for the app user", () => {
    const compose = parse(composeSource);
    const environment = compose.services.app.environment;
    // Blank, so that development mode makes the key on its first start (infra/crypto/LocalKeys.kt) with no setup step.
    expect(environment.DATA_ENCRYPTION_KEY).toBe("${DATA_ENCRYPTION_KEY:-}");
    expect(environment.JWT_SECRET).toBe("${JWT_SECRET:-}");
    expect(environment.KTOR_DEVELOPMENT).toBe("true");
    // The keys directory is a named volume at the path the Dockerfile creates, owned by the non-root user and closed to others, so
    // that a new volume takes over exactly that and the app can write to it.
    expect(compose.services.app.volumes).toEqual([`app-keys:${environment.LOCAL_KEYS_DIR}`]);
    const runtimeStage = dockerfileSource.slice(dockerfileSource.indexOf("AS runtime"));
    expect(runtimeStage).toContain(`RUN install -d -o app -g app -m 0700 ${environment.LOCAL_KEYS_DIR}`);
    expect(applicationYamlSource).toMatch(/localKeys:\s+dir: "\$LOCAL_KEYS_DIR:"/);
    // application.yaml has no default for either key.
    expect(applicationYamlSource).toContain('key: "$DATA_ENCRYPTION_KEY:"');
    expect(applicationYamlSource).toContain('secret: "$JWT_SECRET:"');
  });

  it("holds no published key or secret in any file of the repository: they are known by their fingerprints only", () => {
    const securitySource = readFileSync(resolve(repoRoot, "server/src/main/kotlin/plugins/Security.kt"), "utf8");
    const fingerprints = new Set(
      [cryptoSource, securitySource].flatMap((source) => [...source.matchAll(/"([0-9a-f]{64})"/g)].map((match) => match[1])),
    );
    // Two data keys and one JWT secret; each is listed as the SHA-256 of what it was.
    expect(fingerprints.size).toBe(3);
    const sha256 = (text) => createHash("sha256").update(text).digest("hex");
    const candidatesOf = (text) => [
      ...(text.match(/[0-9A-Za-z][0-9A-Za-z_-]{19,}/g) ?? []), // a word, however it is delimited
      ...(text.match(/[0-9a-fA-F]{64}/g) ?? []), // a key inside a longer word
      ...(text.match(/dev-only-[0-9a-f]{64}/g) ?? []),
    ];
    // Every file git knows of, so that a key cannot hide in a manifest, a script or a document. Lockfiles hold only checksums of
    // other people's artifacts, and a file with a NUL in it is not text.
    const files = execFileSync("git", ["ls-files", "-z"], { cwd: repoRoot, encoding: "utf8", maxBuffer: 64 * 1024 * 1024 })
      .split("\0")
      .filter((name) => name && !/(^|\/)(package-lock\.json|[^/]*\.lockfile|verification-metadata\.xml)$/.test(name))
      .filter((name) => !name.includes("node_modules/") && existsSync(resolve(repoRoot, name)));
    expect(files.length).toBeGreaterThan(100); // the scan really covers the repository
    const found = [];
    for (const name of files) {
      const bytes = readFileSync(resolve(repoRoot, name));
      if (bytes.subarray(0, 8000).includes(0)) continue;
      for (const token of new Set(candidatesOf(bytes.toString("utf8")))) {
        if (fingerprints.has(sha256(token)) || fingerprints.has(sha256(token.toLowerCase()))) found.push(name);
      }
    }
    expect(found, "a published key or secret is in these files").toEqual([]);
  });

  it("gives k8s a Secret-held key", () => {
    // k8s: required (not optional) and from the Secret like the JWT key; the template documents and stubs it.
    const env = parse(appDeploymentSource).spec.template.spec.containers[0].env;
    const key = env.find((entry) => entry.name === "DATA_ENCRYPTION_KEY");
    expect(key.valueFrom.secretKeyRef).toEqual({ name: "hypatia-secrets", key: "DATA_ENCRYPTION_KEY" });
    expect(env.find((entry) => entry.name === "JWT_SECRET").valueFrom.secretKeyRef.optional).toBeUndefined();
    expect(secretTemplateSource).toContain('--from-literal=DATA_ENCRYPTION_KEY="$(openssl rand -hex 32)"');
    expect(parse(secretTemplateSource).stringData).toHaveProperty("DATA_ENCRYPTION_KEY");
  });

  it("lets the k8s Deployment carry the previous field-encryption key for a rotation, optional so that no rotation leaves it unset", () => {
    // Without this entry the key reaches the pod only by editing the manifest, and a rotation boots with every password unreadable.
    const env = parse(appDeploymentSource).spec.template.spec.containers[0].env;
    const previous = env.find((entry) => entry.name === "DATA_ENCRYPTION_KEY_PREVIOUS");
    expect(previous?.valueFrom.secretKeyRef).toEqual({
      name: "hypatia-secrets",
      key: "DATA_ENCRYPTION_KEY_PREVIOUS",
      optional: true,
    });
  });

  it("runs every quality gate on pushes, pull requests, and merge queues", () => {
    const ci = parse(ciSource);
    for (const event of ["push", "pull_request", "merge_group"]) {
      expect(ci.on).toHaveProperty(event, null); // no path/branch skips on a required gate
    }
    expect(ci.permissions).toEqual({ contents: "read" });
    expect(ci.jobs["quality-gate"].needs).toEqual(GATE_JOBS);
    expect(ci.jobs["quality-gate"].if).toBe("${{ always() }}");
    const gate = ci.jobs["quality-gate"].steps?.[0].run;
    for (const job of ["SERVER_TESTS", "BACKEND", "FRONTEND", "GRADLE_SCAN", "IMAGE", "E2E", "VERSIONS", "HEAP"]) expect(gate).toContain(`test "$${job}" = success`);
    expect(ci.jobs.e2e.uses).toBe("./.github/workflows/e2e.yml");
  });

  it("keeps backend, frontend, and contract checks in the automatic workflow", () => {
    const ci = parse(ciSource);
    const backend = ci.jobs.backend.steps?.map((step) => step.run ?? "").join("\n");
    const frontend = ci.jobs.frontend.steps?.map((step) => step.run ?? "").join("\n");
    expect(backend).toContain("./gradlew build :server:koverXmlReport");
    // Strict dependency verification: a missing or mismatched artifact checksum fails the build.
    expect(backend).toContain("--dependency-verification strict");
    expect(backend).toContain("git diff --exit-code -- gradle/verification-metadata.xml");
    for (const script of ["lint:api", "check:api", "build", "lint", "knip", "test:coverage"]) {
      expect(frontend).toContain(`npm run ${script}`);
    }
  });

  it("scans every Gradle lockfile for HIGH/CRITICAL advisories with a digest-pinned Trivy", () => {
    const ci = parse(ciSource);
    const scan = ci.jobs["gradle-vulnerability-scan"].steps.map((step) => step.run ?? "").join("\n");
    expect(scan).toMatch(/ghcr\.io\/aquasecurity\/trivy:[\d.]+@sha256:[0-9a-f]{64}/);
    expect(scan).toContain('row[0] in ("HIGH", "CRITICAL")');
    expect(scan).toContain("Lockfiles missing from the scan");
    expect(existsSync(resolve(repoRoot, "gradle/verification-metadata.xml"))).toBe(true);

    // A lockfile is only covered when it appears as a WHOLE whitespace-delimited token (`tokens`). The
    // lockfiles are globbed from the repository, so a newly added one is demanded automatically.
    const copied = tokens(scan.split("\n").filter((line) => line.trim().startsWith("cp ")).join("\n"));
    const backend = ci.jobs.backend.steps.map((step) => step.run ?? "").find((run) => run.includes("git diff --exit-code"));
    const tripwire = tokens(backend ?? "");
    const dockerCopies = tokens(dockerfileSource.split("\n").filter((line) => line.startsWith("COPY ")).join("\n"));
    const locks = lockfiles(repoRoot);
    expect(locks).toContain("gradle.lockfile");
    expect(locks).toContain("server/buildscript-gradle.lockfile");
    for (const lock of locks) {
      expect(copied, `Trivy cp lines miss ${lock}`).toContain(lock);
      expect(tripwire, `CI git diff list misses ${lock}`).toContain(lock);
      expect(dockerCopies, `Dockerfile COPY lines miss ${lock}`).toContain(lock);
    }
    expect(tripwire).toContain("gradle/verification-metadata.xml");
  });

  it("publishes one anubis-reports artifact outside the Quality gate", () => {
    const ci = parse(ciSource);
    const job = ci.jobs["anubis-reports"];
    expect(job.needs).toEqual(["backend", "frontend"]);
    expect(job.if).toBe("${{ !cancelled() }}");
    expect(ci.jobs["quality-gate"].needs).not.toContain("anubis-reports");
    const merge = job.steps.find((step) => step.uses?.startsWith("actions/upload-artifact/merge@"));
    expect(merge.with).toMatchObject({ name: "anubis-reports", pattern: "anubis-reports-*", "retention-days": 14 });
    const halves = ["backend", "frontend"].map((name) =>
      ci.jobs[name].steps.find((step) => step.with?.name === `anubis-reports-${name}`),
    );
    for (const half of halves) expect(half.if).toBe("${{ !cancelled() }}");
    expect(halves[0].with.path).toBe("server/build/reports/kover/report.xml");
    const times = ci.jobs["server-tests"].steps.find((step) => step.with?.name === "anubis-reports-server-tests-${{ matrix.part }}");
    expect(times.if).toBe("${{ !cancelled() }}");
    expect(times.with.path).toBe("server/build/test-results/**/*.xml");
    expect(halves[1].with.path).toBe("web/coverage/coverage-summary.json");
    expect(viteConfigSource).toMatch(/reporter:\s*\[[^\]]*'json-summary'/);
  });

  it("runs the server tests in parts that leave no class out, and judges their coverage as one", () => {
    const ci = parse(ciSource);
    const tests = ci.jobs["server-tests"];
    expect(tests.if).toBeUndefined(); // every event, like the other gate jobs
    const parts = tests.strategy.matrix.part;
    expect(parts).toEqual(parts.map((_, index) => index + 1)); // 1, 2, … without a gap
    const count = parts.length;
    const run = tests.steps.map((step) => step.run ?? "").join("\n");
    expect(run).toContain(`./gradlew :server:test -PtestPart=\${{ matrix.part }}/${count} `);
    expect(run).toContain("--dependency-verification strict");
    expect(tests.strategy["fail-fast"]).toBe(false); // what fails in the other part is told too
    const coverage = tests.steps.find((step) => step.with?.name === "server-coverage-${{ matrix.part }}");
    expect(coverage.with["if-no-files-found"]).toBe("error");

    const backend = ci.jobs.backend;
    expect(backend.needs).toEqual(["server-tests"]);
    const steps = backend.steps.map((step) => step.run ?? "");
    const required = steps.findIndex((step) => step.includes("-name '*.ic' | wc -l)\" -eq " + count));
    const build = steps.findIndex((step) => step.startsWith("./gradlew build"));
    expect(required).toBeGreaterThanOrEqual(0);
    expect(required).toBeLessThan(build);
    expect(steps[build]).toContain("-PcoverageFrom=server-coverage ");
    // The same JDK, and only the backend job saves the Gradle cache.
    const javaOf = (job) => job.steps.find((step) => step.uses?.startsWith("actions/setup-java@")).with;
    expect(javaOf(tests)["java-version"]).toBe(javaOf(backend)["java-version"]);
    expect(javaOf(tests)["cache-read-only"]).toBe(true);
    for (const step of [...tests.steps, ...backend.steps].filter((each) => each.uses)) expect(step.uses).toMatch(/@[0-9a-f]{40}$/);
    // Without the property the suite is whole, and the floors stand.
    expect(serverBuildSource).toContain("enabled = coverageFrom == null");
    expect(serverBuildSource).toContain("minBound(97)");
  });

  it("pulls the test PostgreSQL image before the server tests, so no test is charged the download", () => {
    const testImage = readFileSync(resolve(repoRoot, "server/src/test/kotlin/PostgresTestSupport.kt"), "utf8")
      .match(/const val PINNED_IMAGE = "([^"]+)"/)[1];
    const steps = parse(ciSource).jobs["server-tests"].steps;
    const pull = steps.findIndex((step) => step.run === `docker pull ${testImage}`);
    const build = steps.findIndex((step) => step.run?.startsWith("./gradlew :server:test"));
    expect(pull).toBeGreaterThanOrEqual(0);
    expect(pull).toBeLessThan(build);
  });

  it("tests the connector on every supported MySQL and MariaDB version in a job of its own that the Quality gate needs", () => {
    const versions = parse(ciSource).jobs.versions;
    expect(versions.if).toBeUndefined(); // every event, like the other gate jobs
    expect(versions.needs).toBeUndefined(); // self-contained: nothing another job builds
    const run = versions.steps.map((step) => step.run ?? "").join("\n");
    expect(run).toContain("./gradlew :server:versionTest --dependency-verification strict");
    // Only the backend job saves the Gradle cache; this one's smaller cache saved first would leave the others with less.
    const setup = versions.steps.find((step) => step.uses?.startsWith("actions/setup-java@"));
    expect(setup.with["cache-read-only"]).toBe(true);
    expect(versions.steps.find((step) => step.uses?.startsWith("actions/checkout@")).with["persist-credentials"]).toBe(false);
    // The ordinary suite leaves the matrix out, the task runs it alone and without coverage floors to meet.
    const build = readFileSync(resolve(repoRoot, "server/build.gradle.kts"), "utf8");
    expect(build).toContain('exclude("**/MySqlVersionsTest*")');
    expect(build).toContain('includeTestsMatching("ch.nokillswit.MySqlVersionsTest")');
    expect(build).toContain("disabledForTestTasks.add(versionTest.name)");
  });

  it("starts the MySQL and MariaDB test servers by digest, one pin per supported version", () => {
    const images = readFileSync(resolve(repoRoot, "server/src/test/kotlin/MySqlTestImages.kt"), "utf8");
    const pins = [...images.matchAll(/const val (\w+) = "((?:mysql|mariadb)@sha256:[0-9a-f]{64})"/g)];
    expect(pins.map((pin) => pin[1])).toEqual([
      "MYSQL_8_4", "MYSQL_9_7", "MYSQL_26_10", "MARIADB_10_11", "MARIADB_11_4", "MARIADB_11_8", "MARIADB_12_3", "MARIADB_13_1",
    ]);
    expect(new Set(pins.map((pin) => pin[2])).size).toBe(pins.length);
    // Each is in the matrix.
    for (const [, name] of pins) expect(images).toMatch(new RegExp(`Version\\("[^"]+", ${name},`));
  });

  it("runs the heap tests as a job of their own, which the backend's test leaves out", () => {
    const ci = parse(ciSource);
    const heap = ci.jobs.heap;
    const steps = heap.steps;
    const run = steps.findIndex((step) => step.run?.startsWith("./gradlew :server:heapTest"));
    expect(run).toBeGreaterThanOrEqual(0);
    expect(steps[run].run).toContain("--dependency-verification strict");
    expect(heap.if).toBeUndefined(); // every event, like the other gate jobs
    expect(heap["timeout-minutes"]).toBeGreaterThan(ci.jobs.backend["timeout-minutes"] - 1);
    const pull = steps.findIndex((step) => step.run === "docker pull postgres:18-alpine");
    expect(pull).toBeGreaterThanOrEqual(0);
    expect(pull).toBeLessThan(run);
    // The same JDK as the backend's, and every action pinned by commit.
    const javaOf = (job) => job.steps.find((step) => step.uses?.startsWith("actions/setup-java@")).with["java-version"];
    expect(javaOf(heap)).toBe(javaOf(ci.jobs.backend));
    // Only the backend job saves the Gradle cache.
    expect(heap.steps.find((step) => step.uses?.startsWith("actions/setup-java@")).with["cache-read-only"]).toBe(true);
    for (const step of steps.filter((candidate) => candidate.uses)) expect(step.uses).toMatch(/@[0-9a-f]{40}$/);
    const checkout = steps.find((step) => step.uses?.startsWith("actions/checkout@"));
    expect(checkout.with["persist-credentials"]).toBe(false);
    // The tag is the one seam: the backend's test excludes it and the task of the job includes only it.
    expect(serverBuildSource).toContain("useJUnit { excludeCategories(HEAP_CATEGORY) }");
    expect(serverBuildSource).toContain("useJUnit { includeCategories(HEAP_CATEGORY) }");
    expect(serverBuildSource).toContain('val HEAP_CATEGORY = "ch.nokillswit.HeapBudget"');
    expect(readFileSync(resolve(repoRoot, "server/src/test/kotlin/PostgresServiceHeapTest.kt"), "utf8")).toContain(
      "@Category(HeapBudget::class)",
    );
  });

  it("builds both architectures and scans the image OS layer on every run", () => {
    const ci = parse(ciSource);
    const image = ci.jobs.image;
    expect(image.name).toBe("Container image");
    expect(image["timeout-minutes"]).toBe(30);
    expect(image.if).toBeUndefined(); // every event, like the other gate jobs
    expect(image.steps.some((step) => step.run === "bash .github/scripts/image-check.sh")).toBe(true);
    const checkout = image.steps.find((step) => step.uses?.startsWith("actions/checkout@"));
    expect(checkout.with["persist-credentials"]).toBe(false);
    const upload = image.steps.find((step) => step.uses?.startsWith("actions/upload-artifact@"));
    expect(upload.if).toBe("${{ always() }}");
    expect(upload.with["retention-days"]).toBe(7);
    // No secrets or write token reach this job: it never publishes (registry publishing is parked).
    expect(ciSource).not.toMatch(/\bsecrets\./);
    expect(ci.permissions).toEqual({ contents: "read" });

    // The script is syntactically valid bash (execFileSync throws on a non-zero exit).
    execFileSync("bash", ["-n", imageCheckPath]);
    // The fix-up validator and CLI parse too (the validator is Node-only, the CLI plain bash).
    execFileSync(process.execPath, ["--check", fixupValidatorPath]);
    execFileSync("bash", ["-n", fixupCliPath]);

    // Comments cannot satisfy a flag: match the code only, with line continuations joined.
    const code = imageCheckSource
      .split("\n")
      .filter((line) => !/^\s*#/.test(line))
      .join("\n")
      .replace(/\\\n/g, " ");
    expect(code).toContain("--platform linux/amd64,linux/arm64");
    expect(code).toContain("--install arm64");
    const trivyScan = code.split("\n").find((line) => line.includes("image --input"));
    expect(trivyScan).toBeTruthy();
    for (const flag of ["--scanners vuln", "--pkg-types os", "--ignore-unfixed", "--severity HIGH,CRITICAL", "--exit-code 1"]) {
      expect(trivyScan).toContain(flag);
    }
    // The blocking property: Trivy's exit status is captured, and the script exits with it after
    // the report guards; a clean exit with a missing report or without an os-pkgs target still fails.
    expect(code).toContain("|| scan_status=$?");
    expect(code).toContain('exit "$scan_status"');
    expect(code).toContain('"os-pkgs"');
    expect(code).toContain("no OS-package target");
    expect(code).toMatch(/elif \[ "\$scan_status" -eq 0 \]; then[\s\S]*?exit 1/);

    // Every image the script runs is pinned by tag AND digest.
    expect(imageCheckSource).toMatch(/moby\/buildkit:v[\d.]+@sha256:[0-9a-f]{64}/);
    expect(imageCheckSource).toMatch(/tonistiigi\/binfmt:qemu-v[\d.]+-\d+@sha256:[0-9a-f]{64}/);
    const trivyPin = /ghcr\.io\/aquasecurity\/trivy:[\d.]+@sha256:[0-9a-f]{64}/;
    const scriptTrivy = imageCheckSource.match(trivyPin)?.[0];
    const advisoryScan = ci.jobs["gradle-vulnerability-scan"].steps.map((step) => step.run ?? "").join("\n");
    expect(scriptTrivy).toBeTruthy();
    expect(advisoryScan.match(trivyPin)?.[0]).toBe(scriptTrivy); // one Trivy version for both scans

    // Nothing is published.
    expect(code).not.toMatch(/push|type=registry|type=image|docker login/);
    expect(code).toMatch(/--output "type=docker,dest=/); // the only output: a local tar
  });

  it("hands the runner's Gradle cache to the image builds, with verification still on and a plain local build still working", () => {
    // The plugins are not downloaded from inside Docker when the runner already has them (BACKLOG: a build survives a download that
    // fails). The seed is only a place to copy downloads from: the build verifies every artifact as before.
    const lines = dockerfileSource.split("\n");
    const seedCopy = lines.findIndex((line) => line === "COPY docker/gradle-seed/ /root/.gradle/");
    const serverStage = lines.findIndex((line) => / AS server$/.test(line));
    const firstGradle = lines.findIndex((line, index) => index > serverStage && line.startsWith("RUN ./gradlew"));
    expect(seedCopy).toBeGreaterThan(serverStage);
    expect(seedCopy).toBeLessThan(firstGradle); // before the distribution and the plugins are looked for
    // A checkout with no seed must still build: the folder exists in git with its placeholder, and only its contents are ignored.
    expect(existsSync(resolve(repoRoot, "docker/gradle-seed/.gitkeep"))).toBe(true);
    const gitignore = readFileSync(resolve(repoRoot, ".gitignore"), "utf8").split("\n");
    expect(gitignore).toContain("/docker/gradle-seed/*");
    expect(gitignore).toContain("!/docker/gradle-seed/.gitkeep");
    // The context ignore list names `build/` folders, which the cache may have: the seed is let through after it.
    const ignored = readFileSync(resolve(repoRoot, ".dockerignore"), "utf8").split("\n");
    expect(ignored.indexOf("!docker/gradle-seed/**")).toBeGreaterThan(ignored.indexOf("**/build/"));

    // Only the build stage has the seed: the runtime image (the last stage) never names it nor the build's Gradle home.
    const lastFrom = lines.map((line, index) => (/^FROM\s/.test(line) ? index : -1)).filter((index) => index >= 0).pop();
    expect(lines[lastFrom]).toMatch(/ AS runtime$/);
    const runtimeStage = lines.slice(lastFrom).join("\n");
    expect(runtimeStage).not.toMatch(/gradle-seed|\/root\/\.gradle/);

    // The script copies caches/modules-2 and nothing else, and is valid bash. The wrapper's distribution is never copied: the wrapper
    // trusts an extracted distribution it finds and checks distributionSha256Sum only when it downloads one.
    execFileSync("bash", ["-n", gradleSeedPath]);
    const seedCode = gradleSeedSource.split("\n").filter((line) => !/^\s*#/.test(line)).join("\n");
    expect(seedCode).toContain('cp -a "$home/caches/modules-2" "$seed/caches/modules-2"');
    expect(seedCode.match(/\bcp\b/g)).toHaveLength(1);
    expect(seedCode).not.toMatch(/wrapper|dists|verification-metadata|\.lockfile/); // nor the checksums the build is held to

    // Both jobs that build the Dockerfile restore the same cache as the backend job (the same action and the same key: setup-java's key
    // is the runner, the architecture and a hash of the build files, no Java version), read-only, and copy it before the build. They
    // ask for the runner's own Temurin 21 (`21`, no check-latest): setup-java takes a preinstalled one from the tool cache without
    // a download, where the backend's exact build is probably not preinstalled and would be downloaded, one more thing that can fail.
    const backendSetup = parse(ciSource).jobs.backend.steps.find((step) => step.uses?.startsWith("actions/setup-java@"));
    for (const [name, steps, build] of [
      ["image", parse(ciSource).jobs.image.steps, "bash .github/scripts/image-check.sh"],
      [
        "e2e",
        parse(e2eSource).jobs.e2e.steps,
        "docker compose -p hypatia-ci -f docker-compose.yaml -f e2e/compose.sso.yaml -f e2e/compose.toadie.yaml up -d --build",
      ],
    ]) {
      const setup = steps.findIndex((step) => step.uses?.startsWith("actions/setup-java@"));
      const copy = steps.findIndex((step) => step.run === "bash .github/scripts/gradle-seed.sh");
      const built = steps.findIndex((step) => step.run === build);
      expect(setup, `${name} restores the Gradle cache`).toBeGreaterThanOrEqual(0);
      expect(steps[setup].uses).toBe(backendSetup.uses);
      expect(steps[setup].with, name).toEqual({
        distribution: "temurin",
        "java-version": toolchainSource.match(/^java = "temurin-(\d+)\./m)[1],
        cache: "gradle",
        "cache-read-only": true,
      });
      expect(steps[setup].with["java-version"], name).toMatch(/^\d+$/); // a major only: any preinstalled 21 does
      expect(copy, name).toBeGreaterThan(setup);
      expect(built, name).toBeGreaterThan(copy);
    }

    // Nothing weakens the verification of what the build downloads or copies.
    for (const source of [dockerfileSource, ciSource, e2eSource, gradleSeedSource, imageCheckSource]) {
      expect(source).not.toMatch(/--dependency-verification\s+(off|lenient)|verification-mode|--offline/);
    }
  });

  it("fails the API lint on warnings for both the contract and the conformant fixture", () => {
    const lintApi = JSON.parse(readFileSync(resolve(repoRoot, "web/package.json"), "utf8")).scripts["lint:api"];
    expect(lintApi).toContain("--fail-severity=warn");
    const invocations = lintApi.split("&&").map((part) => part.trim());
    expect(invocations).toHaveLength(2); // the contract and the fixture
    for (const invocation of invocations) expect(invocation).toContain("--fail-severity=warn");
  });

  it("cleans only the explicit disposable CI project even after setup failure", () => {
    const workflow = parse(e2eSource);
    expect(workflow.on).toHaveProperty("workflow_call");
    const steps = workflow.jobs.e2e.steps ?? [];
    // Every compose call carries the SSO and the Toadie overlay, so the stub identity provider and the stand-in Toadie are started,
    // logged and removed too. The suite's setup adds the Redis service and the PostgreSQL with TLS of the e2e overlays to the project,
    // so what reads or removes the project names those files as well.
    const files = "-f docker-compose.yaml -f e2e/compose.sso.yaml -f e2e/compose.toadie.yaml";
    const allFiles = `${files} -f e2e/compose.redis.yaml -f e2e/compose.pg-tls.yaml`;
    expect(steps.some((step) => step.run === `docker compose -p hypatia-ci ${files} up -d --build`)).toBe(true);
    const cleanup = steps.find((step) => step.run?.includes("down --volumes"));
    expect(cleanup?.if).toBe("${{ always() }}");
    expect(cleanup?.run).toBe(`docker compose -p hypatia-ci ${allFiles} down --volumes --remove-orphans`);
    const logs = steps.find((step) => step.run?.includes("logs --no-color"));
    expect(logs?.run).toBe(`docker compose -p hypatia-ci ${allFiles} logs --no-color > e2e/stack.log`);
    const wait = steps.find((step) => step.run?.includes("/readyz"));
    expect(wait?.run).toContain("http://localhost:18090/healthz");
    expect(wait?.run).toContain("http://localhost:18091/healthz");
    expect(steps.some((step) => step.run?.includes("npm run typecheck && npm run check:scenarios"))).toBe(true);
    // The restore drill's own unit tests run from the workflow, and the path they name must exist.
    const drillTests = steps.find((step) => step.run?.includes("node --test scripts/backup-restore/*.test.mjs"));
    expect(drillTests?.["working-directory"]).toBe("e2e");
    expect(readdirSync(resolve(repoRoot, "e2e/scripts/backup-restore")).some((file) => file.endsWith(".test.mjs"))).toBe(true);
    // No compose invocation of the project may omit the overlays.
    for (const step of steps) if (step.run?.includes("docker compose")) expect(step.run).toContain(files);
  });

  it("keeps the SSO e2e overlay to the stub identity provider on the Dockerfile's Node major, with no fixed container name", () => {
    const overlay = parse(ssoOverlaySource);
    // Digest-pinned with its own digest (Dependabot's docker-compose ecosystem bumps it), on the same Node major as the
    // Dockerfile's SPA build stage; only the major is compared, so a Dockerfile-only bump never turns this red.
    const dockerfileNode = dockerfileSource.match(/^FROM (?:--platform=\$BUILDPLATFORM )?node:(\d+)-alpine@sha256:[0-9a-f]{64} AS web$/m)?.[1];
    expect(dockerfileNode).toBeTruthy();
    expect(overlay.services["stub-idp"].image).toMatch(new RegExp(`^node:${dockerfileNode}-alpine@sha256:[0-9a-f]{64}$`));
    // The overlay adds the stub and gives the app no setting and no dependency: the suite connects the stack through the API.
    expect(Object.keys(overlay.services)).toEqual(["stub-idp"]);
    for (const service of Object.values(overlay.services)) expect(service).not.toHaveProperty("container_name");
    // Loopback only, like every demo service.
    for (const port of overlay.services["stub-idp"].ports) expect(port).toMatch(/^127\.0\.0\.1:/);
    // What the suite saves in the settings is what the stub serves: the issuer under the stub's service name at its port, and
    // the one client. The setup finds the stub by its service name and waits for it, since the app does not.
    const stub = overlay.services["stub-idp"].environment;
    expect(stub.STUB_IDP_ISSUER).toBe("http://stub-idp:${STUB_IDP_PORT:-18090}");
    expect(e2eSsoSetupSource).toContain('`http://stub-idp:${new URL(SSO_STUB).port || "18090"}`');
    expect(e2eSsoSetupSource).toContain(`const SSO_CLIENT_ID = "${stub.STUB_IDP_CLIENT_ID}";`);
    expect(e2eSsoSetupSource).toContain(`const SSO_CLIENT_SECRET = "${stub.STUB_IDP_CLIENT_SECRET}";`);
    expect(e2eSsoSetupSource).toContain('projectRunsService("stub-idp")');
    // The stub's registered sign-out addresses have a variable of their own, for a stack on other ports.
    expect(stub.STUB_IDP_POST_LOGOUT_REDIRECT_URIS).toBe("${STUB_IDP_POST_LOGOUT_REDIRECT_URIS:-http://localhost:8092/login}");
    // The healthcheck names the IPv4 loopback: alpine's `localhost` is ::1 first and busybox wget never falls back.
    expect(overlay.services["stub-idp"].healthcheck.test.join(" ")).toContain("http://127.0.0.1:");
    // The overlay relies on the base file running the app in development mode (the only mode accepting an http issuer).
    expect(parse(composeSource).services.app.environment.KTOR_DEVELOPMENT).toBe("true");
  });

  it("keeps the e2e Redis servers to two services of their own: pinned like the server tests' Redis, no name, no port, no volume, one with a password and one without", () => {
    const overlay = parse(redisOverlaySource);
    expect(Object.keys(overlay.services)).toEqual(["redis", "redis-open"]);
    const redis = overlay.services.redis;
    // The Redis without a password is the same image and as bare as the other; its journey says that it has none, and nothing sets one.
    const open = overlay.services["redis-open"];
    expect(open.image).toBe(redis.image);
    for (const key of ["container_name", "ports", "volumes"]) expect(open).not.toHaveProperty(key);
    expect(open.command).not.toContain("--requirepass");
    expect(e2eStackSource).toContain('host: "redis-open"');
    // Tag AND digest (Dependabot's docker-compose ecosystem over /e2e bumps the pair), and the digest of the server tests' fixture.
    expect(redis.image).toMatch(/^redis:[\w.-]+@sha256:[0-9a-f]{64}$/);
    const fixture = readFileSync(resolve(repoRoot, "server/src/test/kotlin/RedisSourceFixture.kt"), "utf8");
    expect(fixture).toContain(`"redis@${redis.image.split("@")[1]}"`);
    // Nothing is published, named or kept: the suite seeds it through `docker compose exec`, and a name would collide between projects.
    for (const key of ["container_name", "ports", "volumes"]) expect(redis).not.toHaveProperty(key);
    // The suite's constant is the password the server with one is started with.
    const password = redis.command[redis.command.indexOf("--requirepass") + 1];
    expect(password).toBeTruthy();
    expect(e2eStackSource).toContain(`password: "${password}"`);
    expect(redis.healthcheck.test).toContain(password);
  });

  it("keeps the e2e PostgreSQL with TLS to one service of its own: the stack's image, TLS on, a key that is never in the repository, no name, no port, no volume", () => {
    const overlay = parse(pgTlsOverlaySource);
    expect(Object.keys(overlay.services)).toEqual(["postgres-tls"]);
    const server = overlay.services["postgres-tls"];
    // The very image of the stack's own PostgreSQL, tag and digest (Dependabot bumps both files; a bump of only one is a red test).
    expect(server.image).toMatch(/^postgres:[\w.-]+@sha256:[0-9a-f]{64}$/);
    expect(server.image).toBe(parse(composeSource).services.postgres.image);
    // Nothing is published, named or kept: the suite seeds it through `docker compose exec`, and a name would collide between projects.
    for (const key of ["container_name", "ports"]) expect(server).not.toHaveProperty(key);
    expect(server.tmpfs).toContain("/var/lib/postgresql");
    // TLS is on, with the key and certificate the suite makes for the run into the git-ignored directory, mounted read-only and by nothing else.
    const startup = server.entrypoint.join("\n");
    expect(startup).toContain("-c ssl=on");
    expect(server.volumes).toEqual(["./e2e/.playwright/pg-tls:/tls-src:ro"]);
    expect(readFileSync(resolve(repoRoot, "e2e/.gitignore"), "utf8")).toMatch(/^\.playwright\/$/m);
    expect(readdirSync(resolve(repoRoot, "e2e")).filter((file) => /\.(pem|key|crt)$/.test(file))).toEqual([]);
    // The password is the one the suite's constants name, and the name of the service is the one of the certificate it makes.
    expect(e2eStackSource).toContain(`password: "${server.environment.POSTGRES_PASSWORD}"`);
    expect(e2eStackSource).toContain(`host: "postgres-tls"`);
    expect(server.healthcheck.test.join(" ")).toContain("-h 127.0.0.1");
  });

  it("runs the container as a non-root user", () => {
    const runtimeStage = dockerfileSource.slice(dockerfileSource.indexOf("AS runtime"));
    const userLine = runtimeStage.match(/^USER\s+(\S+)$/m)?.[1];
    expect(userLine).toBeTruthy();
    expect(userLine).not.toBe("root");
  });

  it("bakes MALLOC_ARENA_MAX=2 into the runtime stage so compose and k8s both inherit it", () => {
    // Native-memory bound (.claude/docs/security.md "Heap layout"): without it
    // glibc keeps 8 x cores malloc arenas, ~2 MiB resident per JVM thread.
    const runtimeStage = dockerfileSource.slice(dockerfileSource.indexOf("AS runtime"));
    expect(runtimeStage).toMatch(/^ENV MALLOC_ARENA_MAX=2$/m);
    // Neither deployment descriptor may override it with a looser value.
    expect(composeSource).not.toContain("MALLOC_ARENA_MAX");
    expect(appDeploymentSource).not.toContain("MALLOC_ARENA_MAX");
  });

  it("pins the Temurin build stage to the local toolchain's exact patch and the runtime to the same update", () => {
    const localVersion = toolchainSource.match(/^java = "temurin-([^"]+)"$/m)?.[1];
    expect(localVersion).toBeTruthy();
    const dockerTag = dockerTagOf(localVersion);
    const tags = (kind) => [...dockerfileSource.matchAll(new RegExp(`eclipse-temurin:(\\S+?)-${kind}(?:@sha256:[0-9a-f]{64})?\\b`, "g"))].map((m) => m[1]);
    // The build JDK must match mise/CI exactly; the runtime JRE may run a respin ahead (below).
    expect(tags("jdk")).toEqual([dockerTag]);
    expect(tags("jre")).toHaveLength(1);
    expect(runtimeFollowsToolchain(tags("jre")[0], dockerTag)).toBe(true);
  });

  it("lets the runtime JRE run a respin of the toolchain's update, never a different update", () => {
    expect(runtimeFollowsToolchain("21.0.12_8", "21.0.12_8")).toBe(true);
    expect(runtimeFollowsToolchain("21.0.12.1_1", "21.0.12_8")).toBe(true);
    expect(runtimeFollowsToolchain("21.0.12.2_3", "21.0.12_8")).toBe(true);
    expect(runtimeFollowsToolchain("21.0.13_9", "21.0.12_8")).toBe(false);
    expect(runtimeFollowsToolchain("21.0.13.1_1", "21.0.12_8")).toBe(false);
    expect(runtimeFollowsToolchain("21.0.120_8", "21.0.12_8")).toBe(false);
    expect(runtimeFollowsToolchain("17.0.12_8", "21.0.12_8")).toBe(false);
    expect(runtimeFollowsToolchain("21.0.12.1", "21.0.12_8")).toBe(false);
    expect(runtimeFollowsToolchain("21.0.12.1_1", "21.0.12.1_1")).toBe(true);
    expect(runtimeFollowsToolchain("21.0.12.2_1", "21.0.12.1_1")).toBe(true);
    expect(runtimeFollowsToolchain("21.0.13_9", "21.0.12.1_1")).toBe(false);
  });

  it("maps mise release names and Adoptium semver, respins included, to the Docker Hub tag", () => {
    expect(dockerTagOf("21.0.11+10.0.LTS")).toBe("21.0.11_10");
    expect(dockerTagOf("21.0.12+8.0.LTS")).toBe("21.0.12_8");
    expect(dockerTagOf("21.0.12+101.0.LTS")).toBe("21.0.12.1_1");
    expect(dockerTagOf("21.0.12+203.0.LTS")).toBe("21.0.12.2_3");
    expect(dockerTagOf("21.0.13.1+2.0.LTS")).toBe("21.0.13.1_2");
    expect(dockerTagOf("21.0.13+100000002.0.LTS")).toBe("21.0.13.1_2");
    expect(() => dockerTagOf("21.0.12+8")).toThrow();
  });

  it("reads mise's release name and Adoptium's semver of one respin as the same build", () => {
    expect(temurinBuildOf("21.0.13.1+2.0.LTS")).toEqual(temurinBuildOf("21.0.13+100000002.0.LTS"));
    expect(temurinBuildOf("21.0.12.1+1.0.LTS")).toEqual(temurinBuildOf("21.0.12+101.0.LTS"));
    expect(temurinBuildOf("21.0.13+9.0.LTS")).not.toEqual(temurinBuildOf("21.0.13.1+2.0.LTS"));
    expect(temurinBuildOf("21.0.13+9.0.LTS")).toEqual({ update: "21.0.13", respin: 0, build: 9 });
  });

  it("pins every Dockerfile base image by sha256 digest", () => {
    const froms = dockerfileSource.split("\n").filter((line) => /^FROM\s/.test(line));
    expect(froms).toHaveLength(3);
    for (const line of froms) expect(line).toMatch(/^FROM\s+(--platform=\$BUILDPLATFORM\s+)?\S+@sha256:[0-9a-f]{64}(\s+AS\s+\S+)?$/);
  });

  it("pins every remote GitHub Action by full commit SHA with its release tag as a comment", () => {
    // A tag can be moved; a commit cannot. Dependabot's github-actions ecosystem bumps the SHA and the comment together.
    for (const source of [ciSource, e2eSource, fixupWorkflowSource]) {
      const uses = source.split("\n").filter((line) => /^\s*(- )?uses:\s/.test(line));
      expect(uses.length).toBeGreaterThan(0);
      for (const line of uses) {
        if (/uses:\s+\.\//.test(line)) continue;
        expect(line).toMatch(/uses:\s+[\w.-]+\/[\w.-]+(\/[\w.-]+)*@[0-9a-f]{40} # v\d+\.\d+\.\d+$/); // a sub-action (upload-artifact/merge) included
      }
    }
  });

  it("keeps every node_modules tree and the e2e outputs out of the Docker build context", () => {
    const ignored = readFileSync(resolve(repoRoot, ".dockerignore"), "utf8").split("\n");
    for (const entry of ["**/node_modules/", "e2e/test-results/", "e2e/playwright-report/"]) expect(ignored).toContain(entry);
  });

  it("groups only manual e2e dispatches per ref, never sharing a group with the calling CI run", () => {
    const { concurrency } = parse(e2eSource);
    expect(concurrency["cancel-in-progress"]).toBe(false);
    expect(concurrency.group).toBe(
      "${{ github.workflow == 'e2e' && format('e2e-dispatch-{0}', github.ref) || format('e2e-call-{0}', github.run_id) }}",
    );
    expect(parse(e2eSource).name).toBe("e2e");
  });

  it("pins every compose and k8s image by tag and multi-arch digest, with one PostgreSQL tag across both", () => {
    const pinned = /^[\w./-]+:[\w.-]+@sha256:[0-9a-f]{64}$/;
    const composeImages = Object.values(parse(composeSource).services).flatMap((service) => service.image ?? []);
    expect(composeImages).toHaveLength(2);
    for (const image of composeImages) expect(image).toMatch(pinned);
    const k8sImage = parse(postgresDeploymentSource).spec.template.spec.containers[0].image;
    expect(k8sImage).toMatch(pinned);
    const tagOf = (image) => image.split("@")[0];
    expect(tagOf(k8sImage)).toBe(tagOf(parse(composeSource).services.postgres.image));
  });

  it("cross-builds: the two build stages run on the build platform, only the runtime stage is per-platform", () => {
    // web/dist and the installDist JARs are platform-independent, so a multi-arch build compiles them
    // once; the runtime stage (and its emulated useradd) is the only stage that follows the target.
    const froms = dockerfileSource.split("\n").filter((line) => /^FROM\s/.test(line));
    const stage = (name) => froms.find((line) => line.endsWith(` AS ${name}`));
    expect(stage("web")).toMatch(/^FROM --platform=\$BUILDPLATFORM node:/);
    expect(stage("server")).toMatch(/^FROM --platform=\$BUILDPLATFORM eclipse-temurin:/);
    expect(stage("runtime")).not.toContain("--platform");
  });

  it("keeps the Node major identical across mise.toml, the Dockerfile and both workflows", () => {
    const miseMajor = toolchainSource.match(/^node = "(\d+)/m)?.[1];
    expect(miseMajor).toBeTruthy();
    expect(dockerfileSource.match(/^FROM (?:--platform=\$BUILDPLATFORM )?node:(\d+)-alpine/m)?.[1]).toBe(miseMajor);
    const setupNodeVersions = (source) =>
      Object.values(parse(source).jobs)
        .flatMap((job) => job.steps ?? [])
        .filter((step) => step.uses?.startsWith("actions/setup-node@"))
        .map((step) => String(step.with["node-version"]));
    for (const source of [ciSource, e2eSource]) {
      const versions = setupNodeVersions(source);
      expect(versions.length).toBeGreaterThan(0);
      for (const version of versions) expect(version).toBe(miseMajor);
    }
  });

  it("gives the image its own HEALTHCHECK probing /readyz", () => {
    const runtimeStage = dockerfileSource.slice(dockerfileSource.indexOf("AS runtime"));
    const healthcheck = runtimeStage.match(/^HEALTHCHECK\s.*$/m)?.[0];
    expect(healthcheck).toBeTruthy();
    expect(healthcheck).toContain("CMD");
    expect(healthcheck).toContain("/readyz");
  });

  it("makes the image HEALTHCHECK a real check in production mode: the forwarded-proto header and an exact 200", () => {
    // The image runs KTOR_DEVELOPMENT=false, where HttpsRedirect answers a plain-HTTP /readyz with a 301.
    // `curl --fail` passes on a 3xx, so a bare probe stays green whatever the database does. The app honours
    // X-Forwarded-Proto only behind HTTP_BEHIND_PROXY=true (plugins/Http.kt), which the k8s Deployment sets too.
    const runtimeStage = dockerfileSource.slice(dockerfileSource.indexOf("AS runtime"));
    expect(runtimeStage).toMatch(/^ENV KTOR_DEVELOPMENT=false$/m);
    const healthcheck = runtimeStage.match(/^HEALTHCHECK\s.*$/m)[0];
    expect(healthcheck).toMatch(/X-Forwarded-Proto: https/);
    expect(healthcheck).toContain("%{http_code}");
    expect(healthcheck).toMatch(/= 200\b/);
    expect(healthcheck).not.toContain("--fail");
    const readiness = parse(appDeploymentSource).spec.template.spec.containers[0].readinessProbe.httpGet;
    expect(readiness.httpHeaders).toContainEqual({ name: "X-Forwarded-Proto", value: "https" });
  });

  it("passes the OpenTelemetry exporter selectors through compose and the k8s Deployment with the code's defaults, and no endpoint", () => {
    // The defaults are parsed from the code, never restated here.
    const defaults = Object.fromEntries(
      [...openTelemetrySource.matchAll(/"otel\.(\w+)\.exporter"\s+to\s+"([^"]+)"/g)].map(([, signal, value]) => [signal, value]),
    );
    expect(Object.keys(defaults).sort()).toEqual(["logs", "metrics", "traces"]);

    const environment = parse(composeSource).services.app.environment;
    const env = parse(appDeploymentSource).spec.template.spec.containers[0].env;
    for (const [signal, value] of Object.entries(defaults)) {
      const name = `OTEL_${signal.toUpperCase()}_EXPORTER`;
      expect(environment[name]).toBe(`\${${name}:-${value}}`);
      expect(env.find((entry) => entry.name === name)?.value).toBe(value);
    }

    // A default endpoint is not neutral for gRPC, so the operator adds it.
    expect(environment).not.toHaveProperty("OTEL_EXPORTER_OTLP_ENDPOINT");
    expect(env.find((entry) => entry.name === "OTEL_EXPORTER_OTLP_ENDPOINT")).toBeUndefined();
  });

  it("sets single sign-on in the app, not in the deployment", () => {
    // The nine names are the server's list of what it no longer reads. None is in anything a deployment or CI is made of,
    // comments included.
    const names = [...removedVariablesSource.matchAll(/"(SSO_[A-Z_]+)"/g)].map(([, name]) => name);
    expect(names).toHaveLength(9);
    const removed = new RegExp(`(?<![A-Z_])(${names.join("|")})(?![A-Z_])`);
    const overlays = [ssoOverlaySource, toadieOverlaySource, redisOverlaySource, pgTlsOverlaySource];
    const kubernetes = [appDeploymentSource, secretTemplateSource, appIngressSource];
    for (const source of [composeSource, ...overlays, ...kubernetes, e2eSource, dockerfileSource, applicationYamlSource]) {
      expect(source).not.toMatch(removed);
    }
  });

  it("sets mail in the app, not in the deployment", () => {
    // No mail setting in anything a deployment or CI is made of, comments included: a server that reads none of them must not
    // be given one.
    const overlays = [ssoOverlaySource, toadieOverlaySource, redisOverlaySource, pgTlsOverlaySource];
    const deployment = [composeSource, ...overlays, appDeploymentSource, secretTemplateSource, e2eSource];
    for (const source of [...deployment, dockerfileSource, applicationYamlSource]) {
      expect(source).not.toMatch(/(?<![A-Z_])(MAIL_TRANSPORT|SMTP_[A-Z]+|MAIL_FROM|MAIL_APP_URL)(?![A-Z_])/);
    }
    // The stack still has the catcher an administrator can name.
    expect(parse(composeSource).services).toHaveProperty("mailpit");
  });

  it("connects Toadie in the app, not in the deployment", () => {
    // No setting of Toadie in anything a deployment or CI is made of, comments included.
    for (const source of [composeSource, appDeploymentSource, secretTemplateSource, e2eSource, toadieOverlaySource]) {
      expect(source).not.toMatch(/(?<!STUB_)TOADIE_(ENABLED|BASE_URL|BROWSER_URL|API_KEY|REFRESH_SECONDS)(?!\w)/);
    }
    // The e2e overlay adds the stand-in and gives the app no setting: the suite connects the stack through the API.
    const overlay = parse(toadieOverlaySource);
    expect(Object.keys(overlay.services.app)).toEqual(["depends_on"]);
    expect(overlay.services["stub-toadie"]).not.toHaveProperty("container_name");
  });

  it("gives the compose app service a container healthcheck", () => {
    const compose = parse(composeSource);
    expect(compose.services.app.healthcheck).toBeTruthy();
    expect(compose.services.app.healthcheck.test).toBeTruthy();
  });

  it("keeps Dependabot covering every dependency-bearing directory", () => {
    const dependabot = parse(dependabotSource);
    const pairs = dependabot.updates.flatMap((update) =>
      (update.directories ?? [update.directory]).map((directory) => [directory, update["package-ecosystem"]]),
    );
    expect(pairs).toEqual(
      expect.arrayContaining([
        ["/web", "npm"],
        ["/e2e", "npm"],
        ["/", "gradle"],
        ["/", "github-actions"],
        ["/", "docker"],
        ["/k8s", "docker"],
        ["/", "docker-compose"],
        ["/e2e", "docker-compose"],
      ]),
    );
    expect(pairs).toHaveLength(8);
    // A PostgreSQL major is a data-directory upgrade, never a dependency PR, wherever the image is tracked.
    for (const ecosystem of ["docker", "docker-compose"]) {
      const update = dependabot.updates.find((entry) => entry["package-ecosystem"] === ecosystem);
      expect(update.ignore).toContainEqual({ "dependency-name": "postgres", "update-types": ["version-update:semver-major"] });
    }
  });

  it("the app Deployment recreates rather than rolls (single-instance posture)", () => {
    const app = parse(appDeploymentSource);
    expect(app.spec.replicas).toBe(1);
    expect(app.spec.strategy.type).toBe("Recreate");
    const postgres = parse(postgresDeploymentSource);
    expect(postgres.spec.replicas).toBe(1);
    expect(postgres.spec.strategy.type).toBe("Recreate");
  });

  it("limits who reaches the app and PostgreSQL with NetworkPolicies whose selectors match the pods and ports", () => {
    // The rules and how to adapt the ingress selector: .claude/docs/security.md "Network policies".
    const policies = Object.fromEntries(parseAllDocuments(networkPoliciesSource).map((d) => d.toJS()).map((p) => [p.metadata.name, p]));
    expect(Object.keys(policies).sort()).toEqual(["app-from-ingress", "default-deny-ingress", "postgres-from-app", "postgres-no-egress"]);
    for (const policy of Object.values(policies)) {
      expect(policy.apiVersion).toBe("networking.k8s.io/v1");
      expect(policy.kind).toBe("NetworkPolicy");
      expect(policy.metadata.namespace).toBe("hypatia");
    }
    const app = parse(appDeploymentSource).spec.template;
    const postgres = parse(postgresDeploymentSource).spec.template;
    const appPort = app.spec.containers[0].ports[0].containerPort;
    const postgresPort = postgres.spec.containers[0].ports[0].containerPort;
    // A Service's targetPort is what a policy sees: the ports must agree all the way down.
    expect(parse(appServiceSource).spec.ports[0].targetPort).toBe(appPort);
    expect(parse(postgresServiceSource).spec.ports[0].targetPort).toBe(postgresPort);

    // Everything is denied first: every pod, ingress only, no rule.
    const denyAll = policies["default-deny-ingress"].spec;
    expect(denyAll.podSelector).toEqual({});
    expect(denyAll.policyTypes).toEqual(["Ingress"]);
    expect(denyAll.ingress).toBeUndefined();

    // PostgreSQL: the app pods and its own port, nothing else.
    const toPostgres = policies["postgres-from-app"].spec;
    expect(toPostgres.podSelector.matchLabels).toEqual(postgres.metadata.labels);
    expect(toPostgres.policyTypes).toEqual(["Ingress"]);
    expect(toPostgres.ingress).toHaveLength(1);
    expect(toPostgres.ingress[0].from).toEqual([{ podSelector: { matchLabels: app.metadata.labels } }]);
    expect(toPostgres.ingress[0].ports).toEqual([{ protocol: "TCP", port: postgresPort }]);
    expect(app.spec.containers[0].env.find((e) => e.name === "POSTGRES_R2DBC_URL").value).toContain(`postgres:${postgresPort}/`);

    // The app: the ingress controller (namespace AND pod in one entry, or the rule would read "either") on the app's port.
    const toApp = policies["app-from-ingress"].spec;
    expect(toApp.podSelector.matchLabels).toEqual(app.metadata.labels);
    expect(toApp.policyTypes).toEqual(["Ingress"]);
    expect(toApp.ingress).toHaveLength(1);
    expect(toApp.ingress[0].from).toHaveLength(1);
    const [controller] = toApp.ingress[0].from;
    expect(Object.keys(controller).sort()).toEqual(["namespaceSelector", "podSelector"]);
    expect(Object.keys(controller.namespaceSelector.matchLabels)).toEqual(["kubernetes.io/metadata.name"]);
    expect(Object.keys(controller.podSelector.matchLabels).length).toBeGreaterThan(0);
    expect(toApp.ingress[0].ports).toEqual([{ protocol: "TCP", port: appPort }]);

    // PostgreSQL gets no egress; the app gets none denied: the schema sync connects to databases on any host and port.
    const noEgress = policies["postgres-no-egress"].spec;
    expect(noEgress.podSelector.matchLabels).toEqual(postgres.metadata.labels);
    expect(noEgress.policyTypes).toEqual(["Egress"]);
    expect(noEgress.egress).toBeUndefined();
    for (const policy of Object.values(policies)) {
      if (!(policy.spec.policyTypes ?? []).includes("Egress")) continue;
      expect(policy.spec.podSelector.matchLabels).toEqual(postgres.metadata.labels);
    }
  });

  it("keeps the k8s startupProbe budget above Ktor's startup timeout, which must cover Flyway's cold-start wait", () => {
    // The relationship is explained in .claude/docs/persistence.md "Cold start: Flyway waits for PostgreSQL".
    const probe = parse(appDeploymentSource).spec.template.spec.containers[0].startupProbe;
    const probeBudgetMillis = probe.periodSeconds * probe.failureThreshold * 1000;
    const startupTimeoutMillis = Number(parse(applicationYamlSource).ktor.application.startupTimeoutMillis);
    expect(Number.isInteger(startupTimeoutMillis)).toBe(true);
    // Ktor's 10 s default fails a boot whose Flyway is still waiting for PostgreSQL.
    expect(startupTimeoutMillis).toBeGreaterThan(10_000);
    expect(probeBudgetMillis).toBeGreaterThan(startupTimeoutMillis);
  });

  it("keeps the pod's termination grace above Ktor's shutdown timeout", () => {
    // The trade-off is in .claude/docs/persistence.md "Shutdown: in-flight requests on SIGTERM".
    const deployment = parse(applicationYamlSource).ktor.deployment ?? {};
    const shutdownTimeoutMillis = Number(deployment.shutdownTimeout ?? 5_000);
    const graceSeconds = parse(appDeploymentSource).spec.template.spec.terminationGracePeriodSeconds ?? 30;
    expect(graceSeconds * 1000).toBeGreaterThan(shutdownTimeoutMillis);
  });

  it("the app pod and container declare full security context (non-root, read-only root, no capabilities)", () => {
    const app = parse(appDeploymentSource);
    const podSecurityContext = app.spec.template.spec.securityContext;
    expect(podSecurityContext.runAsNonRoot).toBe(true);
    expect(podSecurityContext.runAsUser).toBe(10001);
    expect(podSecurityContext.runAsGroup).toBe(10001);
    expect(podSecurityContext.seccompProfile.type).toBe("RuntimeDefault");

    const appContainer = app.spec.template.spec.containers[0];
    const containerSecurityContext = appContainer.securityContext;
    expect(containerSecurityContext.allowPrivilegeEscalation).toBe(false);
    expect(containerSecurityContext.readOnlyRootFilesystem).toBe(true);
    expect(containerSecurityContext.capabilities.drop).toEqual(["ALL"]);

    const tmpVolume = app.spec.template.spec.volumes.find((v) => v.name === "tmp");
    expect(tmpVolume).toBeDefined();
    expect(tmpVolume.emptyDir).toBeDefined();

    const tmpVolumeMount = appContainer.volumeMounts.find((v) => v.name === "tmp");
    expect(tmpVolumeMount).toBeDefined();
    expect(tmpVolumeMount.mountPath).toBe("/tmp");
  });

  it("runs the bundled PostgreSQL as uid 70 with the PVC group-writable, a read-only root and bounded resources", () => {
    const pod = parse(postgresDeploymentSource).spec.template.spec;
    expect(pod.securityContext).toMatchObject({
      runAsNonRoot: true,
      runAsUser: 70,
      runAsGroup: 70,
      fsGroup: 70,
      seccompProfile: { type: "RuntimeDefault" },
    });
    const container = pod.containers[0];
    expect(container.securityContext.allowPrivilegeEscalation).toBe(false);
    expect(container.securityContext.readOnlyRootFilesystem).toBe(true);
    expect(container.securityContext.capabilities.drop).toEqual(["ALL"]);
    expect(container.resources.requests.memory).toBeDefined();
    expect(container.resources.requests.cpu).toBeDefined();
    expect(container.resources.limits.memory).toBeDefined();
    // Under a read-only root postgres needs its socket directory and /tmp writable; the data lives on the PVC.
    const mounts = Object.fromEntries(container.volumeMounts.map((mount) => [mount.mountPath, mount.name]));
    expect(mounts["/var/lib/postgresql"]).toBe("postgres-data");
    for (const path of ["/var/run/postgresql", "/tmp"]) {
      const volume = pod.volumes.find((candidate) => candidate.name === mounts[path]);
      expect(volume?.emptyDir, path).toBeDefined();
    }
  });
});

describe("Dependabot Gradle fix-up", () => {
  const workflow = parse(fixupWorkflowSource);
  const job = workflow.jobs.regenerate;
  const stepOf = (text) => job.steps.find((step) => (step.run ?? "").includes(text));
  const gradleHome = (step) => step.run.match(/GRADLE_USER_HOME="\$RUNNER_TEMP\/([^"]+)"/)?.[1];
  const buildTasks = parse(ciSource)
    .jobs.backend.steps.map((step) => step.run ?? "")
    .join("\n")
    .match(/\.\/gradlew (build :server:koverXmlReport :server:installDist)/)?.[1];

  it("runs unprivileged: two triggers, read-only token, no secrets, no write commands, no caches", () => {
    expect(Object.keys(workflow.on)).toEqual(["pull_request", "workflow_dispatch"]);
    expect(workflow.permissions).toEqual({ contents: "read" });
    expect(Object.values(workflow.jobs).filter((candidate) => candidate.permissions !== undefined)).toEqual([]);
    // Job-level and keyed on the PR number: a run the job guard skips (a fork's lookalike branch, a
    // maintainer's reopen) must not cancel the real one, and a branch name is attacker-chosen.
    expect(workflow.concurrency).toBeUndefined();
    expect(job.concurrency["cancel-in-progress"]).toBe(true);
    expect(job.concurrency.group).toContain("github.event.pull_request.number");
    expect(job.concurrency.group).not.toContain("head_ref");
    for (const step of job.steps) expect(step.run ?? "", "an expression inside run: would be script injection").not.toContain("${{");
    for (const forbidden of [
      /\bsecrets\b/,
      /contents:\s*write/,
      /actions:\s*write/,
      /pull-requests:\s*write/,
      /github\.token|GITHUB_TOKEN/,
      /git push|gh pr |gh workflow run|gh api/,
      /actions\/cache|gradle\/actions|download-artifact/,
      /pull_request_target|workflow_run/,
    ]) {
      expect(fixupWorkflowSource).not.toMatch(forbidden);
    }
    expect(job["timeout-minutes"]).toBeLessThanOrEqual(60);
  });

  it("only runs for Dependabot's own Gradle branches (or a manual dispatch)", () => {
    expect(job.if).toContain("github.event_name == 'workflow_dispatch'");
    expect(job.if).toContain("github.actor == 'dependabot[bot]'");
    expect(job.if).toContain("github.event.pull_request.head.repo.full_name == github.repository");
    expect(job.if).toContain("startsWith(github.head_ref, 'dependabot/gradle/')");
  });

  it("checks out the PR head, not the merge ref, with no stored credentials", () => {
    const checkout = job.steps.find((step) => step.uses?.startsWith("actions/checkout@"));
    expect(checkout.with.ref).toContain("github.event.pull_request.head.sha");
    expect(checkout.with.ref).toContain("github.sha"); // a dispatch is pinned to its SHA too, never a movable ref
    expect(checkout.with.ref).not.toContain("github.ref");
    expect(checkout.with["persist-credentials"]).toBe(false);
    const javaSetup = job.steps.find((step) => step.uses?.startsWith("actions/setup-java@"));
    expect(javaSetup.with.distribution).toBe("temurin");
    expect(temurinBuildOf(javaSetup.with["java-version"])).toEqual(temurinBuildOf(toolchainSource.match(/^java = "temurin-([^"]+)"$/m)?.[1])); // same build, Adoptium semver
    expect(javaSetup.with).not.toHaveProperty("cache");
  });

  it("generates from one empty Gradle home and proves from another, strictly and without write flags", () => {
    expect(buildTasks).toBeTruthy();
    const generate = stepOf("--write-locks");
    const prove = stepOf("--dependency-verification strict");
    expect(generate.run).toContain("--write-locks --write-verification-metadata sha256");
    expect(generate.run).toContain(`${buildTasks} --no-daemon`);
    expect(prove.run).not.toContain("--write-");
    expect(prove.run).toContain(`${buildTasks} --no-daemon`);
    expect(gradleHome(generate)).toBeTruthy();
    expect(gradleHome(prove)).toBeTruthy();
    expect(gradleHome(generate)).not.toBe(gradleHome(prove));
    // Generate, snapshot, prove, tripwire - in that order.
    const order = ["--write-locks", "tar -cf", "--dependency-verification strict", "cmp "].map((text) => job.steps.indexOf(stepOf(text)));
    expect(order).toEqual([...order].sort((a, b) => a - b));
    expect(new Set(order).size).toBe(4);
  });

  it("snapshots exactly the lockfiles and the verification metadata", () => {
    const files = tokens(job.env.FIXUP_FILES);
    files.delete("");
    expect([...files].sort()).toEqual([...lockfiles(repoRoot), "gradle/verification-metadata.xml"].sort());
  });

  it("uploads only the snapshot, for a week, named by the head SHA", () => {
    const upload = job.steps.find((step) => step.uses?.startsWith("actions/upload-artifact@"));
    expect(upload.with.name).toContain("env.HEAD_SHA");
    expect(upload.with["retention-days"]).toBeLessThanOrEqual(7);
    expect(upload.with["if-no-files-found"]).toBe("error");
    expect(upload.with.path).toMatch(/runner\.temp[^/]*\/fixup\/?$/);
    expect(job.env.HEAD_SHA).toContain("github.event.pull_request.head.sha");
  });

  it("stays out of the Quality gate and keeps Dependabot from rebasing over the fix-up", () => {
    expect(parse(ciSource).jobs["quality-gate"].needs).toEqual(GATE_JOBS);
    const gradle = parse(dependabotSource).updates.find((update) => update["package-ecosystem"] === "gradle");
    expect(gradle["rebase-strategy"]).toBe("disabled");
  });

  it("proposes the OpenTelemetry SDK and its Ktor instrumentation together, apart from the other updates", () => {
    const { groups } = parse(dependabotSource).updates.find((update) => update["package-ecosystem"] === "gradle");
    const pair = ["io.opentelemetry:*", "io.opentelemetry.instrumentation:*"];
    expect(groups.opentelemetry.patterns).toEqual(pair);
    expect(groups["minor-and-patch"]["exclude-patterns"]).toEqual(expect.arrayContaining(pair));
  });

  it("ships a maintainer CLI that parses and documents itself without touching the network", () => {
    execFileSync("bash", ["-n", fixupCliPath]);
    const help = execFileSync("bash", [fixupCliPath, "--help"], { encoding: "utf8" });
    expect(help).toContain("apply <pr>");
    expect(help).toContain("--accept-review");
    const cli = readFileSync(fixupCliPath, "utf8");
    expect(cli).toMatch(/set -euo pipefail/);
    const pushes = cli.split("\n").filter((line) => /\bpush\b/.test(line) && !/^\s*#/.test(line));
    expect(pushes.length).toBeGreaterThan(0);
    // A rejected push means a stale artifact, never a force: no -f/--force, no "+refspec" (also quoted), no deleting or mirroring.
    for (const line of pushes) expect(line).not.toMatch(/--force|--mirror|--delete|\s-f\b|[\s"']\+/);
    expect(cli).toContain("--print-allow-list"); // the file list is the validator's, not a third hard-coded copy
    expect(cli).toContain("core.hooksPath=/dev/null"); // no repository hook runs on the PR head's files
  });
});
