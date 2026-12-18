import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

// The Docker side of the suite: which Compose project it owns and how it reaches the PostgreSQL
// server inside that project. Specs never talk to Docker themselves; they use these functions.

const here = dirname(fileURLToPath(import.meta.url));

export const REPO_ROOT = resolve(here, "..");
export const COMPOSE_FILE = resolve(REPO_ROOT, "docker-compose.yaml");
/** The one service the base file does not have: the Redis the journeys catalogue (e2e only; see its header). */
export const REDIS_OVERLAY = resolve(here, "compose.redis.yaml");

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

/** `docker compose -p <project> -f docker-compose.yaml -f e2e/compose.redis.yaml <args>` from the repository root. */
export function compose(args: string[], options: { input?: string; inherit?: boolean } = {}): string {
  return execFileSync("docker", ["compose", "-p", PROJECT, "-f", COMPOSE_FILE, "-f", REDIS_OVERLAY, ...args], {
    cwd: REPO_ROOT,
    input: options.input,
    encoding: "utf8",
    stdio: options.inherit ? ["ignore", "inherit", "inherit"] : ["pipe", "pipe", "pipe"],
  });
}

/** Runs SQL in a database of the stack's PostgreSQL, through `docker compose exec`. Throws on the first error. */
export function psql(database: string, sql: string, variables: Record<string, string> = {}): string {
  const args = ["exec", "-T", "postgres", "psql", "-X", "-q", "-A", "-t", "-U", "hypatia", "-d", database];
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

/** Whether the Redis service is up already: a stack of somebody's own may have it, and then the suite leaves it as it found it. */
export function redisSourceRunning(): boolean {
  return compose(["ps", "--status", "running", "-q", "redis"]).trim() !== "";
}

/** Starts the Redis service next to the stack and waits until it is healthy. */
export function startRedisSource(): void {
  compose(["up", "-d", "--wait", "redis"]);
}

/** One `redis-cli` call inside the service, in a logical database of its own, the way an administrator would type it. */
function redisCli(database: number, args: string[]): string {
  return compose(["exec", "-T", "redis", "redis-cli", "-a", REDIS_CONNECTION.password, "--no-auth-warning", "-n", String(database), ...args]).trim();
}

/** Runs a Lua script that makes keys in logical database [database]; throws when Redis refuses it. */
export function seedRedis(database: number, lua: string): void {
  const answer = redisCli(database, ["EVAL", lua, "0"]);
  if (/^(\(error\)|ERR\b|WRONGTYPE|NOAUTH)/.test(answer)) throw new Error(`Redis refused the seed script: ${answer.slice(0, 200)}`);
}

/** Removes every key of one logical database: a journey's own, never another's. */
export function flushRedisDatabase(database: number): void {
  redisCli(database, ["FLUSHDB"]);
}
