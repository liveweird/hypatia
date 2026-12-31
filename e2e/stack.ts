import { execFileSync } from "node:child_process";
import { chmodSync, mkdirSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

// The Docker side of the suite: which Compose project it owns and how it reaches the PostgreSQL
// server inside that project. Specs never talk to Docker themselves; they use these functions.

const here = dirname(fileURLToPath(import.meta.url));

export const REPO_ROOT = resolve(here, "..");
export const COMPOSE_FILE = resolve(REPO_ROOT, "docker-compose.yaml");
/** The one service the base file does not have: the Redis the journeys catalogue (e2e only; see its header). */
export const REDIS_OVERLAY = resolve(here, "compose.redis.yaml");
/** The other one: a PostgreSQL that serves TLS with a certificate made for the run (e2e only; see its header). */
export const PG_TLS_OVERLAY = resolve(here, "compose.pg-tls.yaml");

/**
 * The Compose project the suite starts, reuses and removes. `E2E_COMPOSE_PROJECT` names it. Without it, a stack that is
 * already running (its container names are fixed: `hypatia-postgres`) is used under whatever project owns it, so a
 * workflow that started `hypatia-ci` needs no setting; otherwise the suite owns `hypatia-e2e`, a project of its own whose
 * volume is disposable and which a development stack (project `hypatia`) never shares.
 */
function runningProject(): string | undefined {
  try {
    const label = execFileSync("docker", ["inspect", "--format", '{{index .Config.Labels "com.docker.compose.project"}}', "hypatia-postgres"], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "ignore"],
    }).trim();
    return label || undefined;
  } catch {
    return undefined;
  }
}

export const PROJECT = process.env.E2E_COMPOSE_PROJECT ?? runningProject() ?? "hypatia-e2e";

/** The database the catalogued sample schemas live in: next to the application's own, in the same server. */
export const SOURCE_DATABASE = "e2e_shop";

/**
 * How the APPLICATION reaches that database: the Compose-internal host name, not the published port
 * (the browser and the suite use 127.0.0.1:5442, the app container does not).
 */
export const SOURCE_CONNECTION = {
  host: "postgres",
  port: 5432,
  databaseName: SOURCE_DATABASE,
  username: "hypatia",
  password: "hypatia",
  tls: "DISABLED",
} as const;

const SHOP_SQL = readFileSync(resolve(here, "fixtures", "shop.sql"), "utf8");

/** `docker compose -p <project> -f docker-compose.yaml -f e2e/compose.redis.yaml -f e2e/compose.pg-tls.yaml <args>` from the repository root. */
export function compose(args: string[], options: { input?: string; inherit?: boolean } = {}): string {
  return execFileSync("docker", ["compose", "-p", PROJECT, "-f", COMPOSE_FILE, "-f", REDIS_OVERLAY, "-f", PG_TLS_OVERLAY, ...args], {
    cwd: REPO_ROOT,
    input: options.input,
    encoding: "utf8",
    stdio: options.inherit ? ["ignore", "inherit", "inherit"] : ["pipe", "pipe", "pipe"],
  });
}

/** The containers and volumes that Docker has of the project, also stopped ones and those of no service the suite knows. */
export function leftOfProject(): { containers: boolean; volumes: boolean } {
  const some = (args: string[]) =>
    execFileSync("docker", [...args, "-q", "--filter", `label=com.docker.compose.project=${PROJECT}`], { encoding: "utf8" }).trim() !== "";
  return { containers: some(["ps", "-a"]), volumes: some(["volume", "ls"]) };
}

/** Whether a container of that service of the project runs, also one that is still starting or restarting. */
export function projectRunsService(service: string): boolean {
  const filters = [`label=com.docker.compose.project=${PROJECT}`, `label=com.docker.compose.service=${service}`];
  const ids = execFileSync("docker", ["ps", "-q", ...filters.flatMap((filter) => ["--filter", filter])], {
    encoding: "utf8",
    timeout: 30_000,
  });
  return ids.trim() !== "";
}

/** The id of the container of a service of the project, running or not; empty for none. */
export function containerOf(service: string): string {
  return compose(["ps", "-a", "-q", service]).trim();
}

/** Runs SQL in a database of the stack's PostgreSQL, through `docker compose exec`. Throws on the first error. */
export function psql(database: string, sql: string, variables: Record<string, string> = {}, service = "postgres"): string {
  const args = ["exec", "-T", service, "psql", "-X", "-q", "-A", "-t", "-U", "hypatia", "-d", database];
  args.push("-v", "ON_ERROR_STOP=1");
  for (const [name, value] of Object.entries(variables)) args.push("-v", `${name}=${value}`);
  args.push("-f", "-");
  return compose(args, { input: sql });
}

/** Creates the sample source database when it is not there yet; safe to call again. */
export function ensureSourceDatabase(): void {
  const exists = psql("postgres", `SELECT 1 FROM pg_database WHERE datname = '${SOURCE_DATABASE}';`).trim() === "1";
  if (!exists) psql("postgres", `CREATE DATABASE ${SOURCE_DATABASE};`);
}

/** A schema name no other journey (or earlier run) uses. */
export function uniqueSchema(prefix: string): string {
  return `${prefix}_${Date.now().toString(36)}${Math.floor(Math.random() * 1e6).toString(36)}`.toLowerCase();
}

/** Creates the sample shop (fixtures/shop.sql) in a schema of its own. */
export function createShopSchema(schema: string): void {
  psql(SOURCE_DATABASE, SHOP_SQL, { schema });
}

/** Runs SQL against one schema of the source database, the way a developer migrating it would. */
export function changeSource(schema: string, sql: string): void {
  psql(SOURCE_DATABASE, `SET search_path TO ${schema};\n${sql}`);
}

export function dropSourceSchema(schema: string): void {
  psql(SOURCE_DATABASE, `DROP SCHEMA IF EXISTS ${schema} CASCADE;`);
}

/**
 * The Redis the journeys catalogue, inside the stack's own project: how the APPLICATION reaches it (the Compose-internal host name,
 * as for the PostgreSQL above), and the password of the throwaway server (`compose.redis.yaml`).
 */
export const REDIS_CONNECTION = { host: "redis", port: 6379, username: "default", password: "e2e-redis-not-a-secret" } as const;

/** The same, with no password at all (the service `redis-open` of `compose.redis.yaml`): a Redis on a private network, say. */
export const REDIS_OPEN_CONNECTION = { host: "redis-open", port: 6379, username: "default" } as const;

/** The two Redis services of `compose.redis.yaml`, each of which the suite tracks, and takes away, on its own. */
export type RedisService = "redis" | "redis-open";

/** Whether a Redis service is up already: a stack of somebody's own may have it, and then the suite leaves it as it found it. */
export function redisSourceRunning(service: RedisService): boolean {
  return compose(["ps", "--status", "running", "-q", service]).trim() !== "";
}

/** Starts a Redis service next to the stack and waits until it is healthy. */
export function startRedisSource(service: RedisService): void {
  compose(["up", "-d", "--wait", service]);
}

/** One `redis-cli` call inside the service, in a logical database of its own, the way an administrator would type it. */
function redisCli(database: number, args: string[]): string {
  return compose(["exec", "-T", "redis", "redis-cli", "-a", REDIS_CONNECTION.password, "--no-auth-warning", "-n", String(database), ...args]).trim();
}

/** The same in the Redis that has no password. */
function redisOpenCli(database: number, args: string[]): string {
  return compose(["exec", "-T", "redis-open", "redis-cli", "-n", String(database), ...args]).trim();
}

/** Runs a Lua script that makes keys in logical database [database]; throws when Redis refuses it. */
export function seedRedis(database: number, lua: string): void {
  const answer = redisCli(database, ["EVAL", lua, "0"]);
  if (/^(\(error\)|ERR\b|WRONGTYPE|NOAUTH)/.test(answer)) throw new Error(`Redis refused the seed script: ${answer.slice(0, 200)}`);
}

/** Runs a Lua script that makes keys in logical database [database] of the Redis that has no password. */
export function seedRedisOpen(database: number, lua: string): void {
  const answer = redisOpenCli(database, ["EVAL", lua, "0"]);
  if (/^(\(error\)|ERR\b|WRONGTYPE|NOAUTH)/.test(answer)) throw new Error(`Redis refused the seed script: ${answer.slice(0, 200)}`);
}

/** Removes every key of one logical database of the Redis that has no password. */
export function flushRedisOpenDatabase(database: number): void {
  redisOpenCli(database, ["FLUSHDB"]);
}

/** Removes every key of one logical database: a journey's own, never another's. */
export function flushRedisDatabase(database: number): void {
  redisCli(database, ["FLUSHDB"]);
}

/** Where the certificates of the run are made: git-ignored (`e2e/.gitignore`), and the directory the overlay mounts read-only. */
const PG_TLS_DIRECTORY = resolve(here, ".playwright", "pg-tls");

/**
 * The PostgreSQL with TLS, inside the stack's own project: how the APPLICATION reaches it (the Compose-internal service name, which is
 * also the one name its certificate carries) and the password of the throwaway server (`compose.pg-tls.yaml`). It holds the same
 * `e2e_shop` database as the stack's own PostgreSQL, and the journey puts a schema of its own in it.
 */
export const PG_TLS_CONNECTION = {
  host: "postgres-tls",
  port: 5432,
  databaseName: SOURCE_DATABASE,
  username: "hypatia",
  password: "e2e-pg-tls-not-a-secret",
} as const;

function openssl(args: string[]): void {
  execFileSync("openssl", args, { cwd: PG_TLS_DIRECTORY, stdio: ["ignore", "ignore", "pipe"] });
}

/** `YYMMDDHHMMSSZ`, the one date format that every OpenSSL and LibreSSL reads for `-startdate`. */
function opensslDate(date: Date): string {
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${pad(date.getUTCFullYear() % 100)}${pad(date.getUTCMonth() + 1)}${pad(date.getUTCDate())}${pad(date.getUTCHours())}${pad(date.getUTCMinutes())}${pad(date.getUTCSeconds())}Z`;
}

/**
 * Makes the certificates of this run: a CA that exists only to sign (its key is deleted at once) and a server certificate for the host
 * name the app uses, `postgres-tls`, issued by it. Both are valid from a day ago, so that the clock of a Docker VM that runs behind the host's
 * never makes them "not valid yet". Nothing is committed and nothing outlives `.playwright/`. The journey pastes `ca.pem`; the service
 * mounts `server.pem` and `server.key`. Needs `openssl`, which every runner and development machine has.
 */
export function makePgTlsCertificates(): void {
  rmSync(PG_TLS_DIRECTORY, { recursive: true, force: true });
  mkdirSync(PG_TLS_DIRECTORY, { recursive: true });
  const distinguished = (common: string) => ["[req]", "distinguished_name = dn", "prompt = no", "[dn]", "O = Hypatia end-to-end", `CN = ${common}`, ""].join("\n");
  writeFileSync(resolve(PG_TLS_DIRECTORY, "ca.cnf"), distinguished("Hypatia end-to-end PostgreSQL CA"));
  writeFileSync(resolve(PG_TLS_DIRECTORY, "server.cnf"), distinguished(PG_TLS_CONNECTION.host));
  // `openssl ca` is the portable way to choose the start of the validity (`req -x509` and `x509 -req` only know `-days` from now); the
  // extensions go through this file, not `-addext`, for the same reason.
  writeFileSync(
    resolve(PG_TLS_DIRECTORY, "sign.cnf"),
    [
      "[ca]",
      "default_ca = signer",
      "[signer]",
      "database = index.txt",
      "serial = serial",
      "new_certs_dir = .",
      "default_md = sha256",
      "policy = anything",
      "unique_subject = no",
      "[anything]",
      "organizationName = optional",
      "commonName = supplied",
      "[ca_ext]",
      "basicConstraints = critical, CA:TRUE, pathlen:0",
      "keyUsage = critical, keyCertSign, cRLSign",
      "subjectKeyIdentifier = hash",
      "[server_ext]",
      "basicConstraints = critical, CA:FALSE",
      "keyUsage = critical, digitalSignature",
      "extendedKeyUsage = serverAuth",
      `subjectAltName = DNS:${PG_TLS_CONNECTION.host}`,
      "",
    ].join("\n"),
  );
  writeFileSync(resolve(PG_TLS_DIRECTORY, "index.txt"), "");
  writeFileSync(resolve(PG_TLS_DIRECTORY, "serial"), "1000\n");
  const startdate = opensslDate(new Date(Date.now() - 24 * 3600 * 1000));
  // Keys are made readable to nobody else from the first byte, not narrowed afterwards.
  const previousMask = process.umask(0o077);
  try {
    openssl(["ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", "ca.key"]);
    openssl(["req", "-new", "-key", "ca.key", "-config", "ca.cnf", "-out", "ca.csr"]);
    openssl(["ca", "-batch", "-selfsign", "-config", "sign.cnf", "-keyfile", "ca.key", "-in", "ca.csr", "-extensions", "ca_ext"]
      .concat(["-startdate", startdate, "-days", "9", "-notext", "-out", "ca.pem"]));
    openssl(["ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", "server.key"]);
    openssl(["req", "-new", "-key", "server.key", "-config", "server.cnf", "-out", "server.csr"]);
    openssl(["ca", "-batch", "-config", "sign.cnf", "-cert", "ca.pem", "-keyfile", "ca.key", "-in", "server.csr", "-extensions", "server_ext"]
      .concat(["-startdate", startdate, "-days", "9", "-notext", "-out", "server.pem"]));
  } finally {
    process.umask(previousMask);
  }
  for (const leftover of readdirSync(PG_TLS_DIRECTORY)) {
    if (!["ca.pem", "server.pem", "server.key"].includes(leftover)) rmSync(resolve(PG_TLS_DIRECTORY, leftover), { force: true });
  }
  // Certificates are public; the service reads them as root, and the key stays 0600.
  chmodSync(resolve(PG_TLS_DIRECTORY, "ca.pem"), 0o644);
  chmodSync(resolve(PG_TLS_DIRECTORY, "server.pem"), 0o644);
}

/** The certificate of the authority the journey pastes as a trusted certificate of the connection (public: the key is gone). */
export function pgTlsCaCertificate(): string {
  return readFileSync(resolve(PG_TLS_DIRECTORY, "ca.pem"), "utf8");
}

/** The certificate the server presents (public: the key stays in the service), for the journey that compares what a test shows. */
export function pgTlsServerCertificate(): string {
  return readFileSync(resolve(PG_TLS_DIRECTORY, "server.pem"), "utf8");
}

/**
 * Starts the service with the certificates of this run, and waits until it is healthy. Always from scratch: a service that is up
 * already (an earlier run's, another project's files) holds certificates this run cannot name to the journey.
 */
export function startPgTlsSource(): void {
  compose(["up", "-d", "--wait", "--force-recreate", "postgres-tls"]);
}

/** Creates the sample shop (fixtures/shop.sql) in a schema of its own in the TLS PostgreSQL. */
export function createPgTlsShopSchema(schema: string): void {
  psql(SOURCE_DATABASE, SHOP_SQL, { schema }, "postgres-tls");
}

export function dropPgTlsSchema(schema: string): void {
  psql(SOURCE_DATABASE, `DROP SCHEMA IF EXISTS ${schema} CASCADE;`, {}, "postgres-tls");
}

/**
 * Whether a container of the project publishes the port of [url] on this machine. The name of a project says nothing about what
 * answers at an address: another installation may hold the default port while the project runs on others.
 */
export function projectAnswersAt(url: string): boolean {
  const { port, protocol } = new URL(url);
  const wanted = port || (protocol === "https:" ? "443" : "80");
  const published = execFileSync(
    "docker",
    ["ps", "--filter", `label=com.docker.compose.project=${PROJECT}`, "--format", "{{.Ports}}"],
    { encoding: "utf8", timeout: 30_000 },
  );
  return published.includes(`:${wanted}->`);
}
