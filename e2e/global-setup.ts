import { execFileSync } from "node:child_process";
import { mkdirSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { BASE_URL } from "./playwright.config";
import {
  COMPOSE_FILE,
  ensureSourceDatabase,
  makePgTlsCertificates,
  PROJECT,
  redisSourceRunning,
  REPO_ROOT,
  startPgTlsSource,
  startRedisSource,
} from "./stack";

const here = dirname(fileURLToPath(import.meta.url));
export const STARTED_MARKER = resolve(here, ".playwright", "stack-started");
/** The suite added a Redis service to a stack it did not start, so it takes only that service away again: one marker for each. */
export const REDIS_MARKERS = {
  redis: resolve(here, ".playwright", "redis-started"),
  "redis-open": resolve(here, ".playwright", "redis-open-started"),
} as const;
/** The suite added the PostgreSQL with TLS to a stack it did not start, so it takes only that service away again. */
export const PG_TLS_MARKER = resolve(here, ".playwright", "pg-tls-started");

async function responds(url: string): Promise<boolean> {
  try {
    const res = await fetch(url, { redirect: "manual" });
    // Any HTTP response (the SPA index or a redirect) means the server is accepting connections.
    return res.status > 0;
  } catch {
    return false;
  }
}

async function waitForReady(url: string, timeoutMs: number): Promise<void> {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      if ((await fetch(`${url}/readyz`)).ok) return;
    } catch {
      // not up yet
    }
    await new Promise((r) => setTimeout(r, 2000));
  }
  throw new Error(`Timed out waiting for the app at ${url}`);
}

export default async function globalSetup(): Promise<void> {
  // Reuse a stack that is already up (fast local iteration); never tear it down afterwards.
  if (await responds(BASE_URL)) {
    console.log(`[e2e] Reusing the app already running at ${BASE_URL} (Compose project ${PROJECT})`);
  } else {
    console.log(`[e2e] Starting the stack: docker compose -p ${PROJECT} up -d --build …`);
    execFileSync("docker", ["compose", "-p", PROJECT, "-f", COMPOSE_FILE, "up", "-d", "--build"], {
      cwd: REPO_ROOT,
      // Links into Toadie are checked and never followed, so a host that does not exist will do.
      env: { TOADIE_BROWSER_URL: "https://toadie.example.test", ...process.env },
      stdio: "inherit",
    });
    console.log(`[e2e] Waiting for ${BASE_URL} …`);
    await waitForReady(BASE_URL, 240_000);
    mkdirSync(dirname(STARTED_MARKER), { recursive: true });
    writeFileSync(STARTED_MARKER, "started-by-e2e");
    console.log("[e2e] Stack is up.");
  }
  // The sample databases the journeys catalogue live in the stack's own PostgreSQL.
  try {
    ensureSourceDatabase();
  } catch (error) {
    throw new Error(
      `[e2e] Cannot reach the PostgreSQL service of Compose project "${PROJECT}" (set E2E_COMPOSE_PROJECT to the ` +
        `project the running stack belongs to): ${(error as Error).message}`,
    );
  }
  // The Redis servers the journeys catalogue (one with a password, one without): services of their own beside the PostgreSQL, in the
  // same project and network, each started, and so each taken away, only where it was not running already.
  for (const service of ["redis", "redis-open"] as const) {
    try {
      if (!redisSourceRunning(service)) {
        // The marker comes first: a run that is interrupted between the start and the end of this call still takes the service away.
        mkdirSync(dirname(REDIS_MARKERS[service]), { recursive: true });
        writeFileSync(REDIS_MARKERS[service], "started-by-e2e");
      }
      startRedisSource(service);
    } catch (error) {
      throw new Error(`[e2e] Cannot start the ${service} service of Compose project "${PROJECT}": ${(error as Error).message}`);
    }
  }
  // The PostgreSQL with TLS the journeys catalogue: a service of its own beside the others, with a certificate made for this run. It is
  // always started again with the new certificates, so it is always the suite's to take away (the marker comes first, as for the Redis).
  try {
    mkdirSync(dirname(PG_TLS_MARKER), { recursive: true });
    writeFileSync(PG_TLS_MARKER, "started-by-e2e");
    makePgTlsCertificates();
    startPgTlsSource();
  } catch (error) {
    throw new Error(`[e2e] Cannot start the PostgreSQL with TLS of Compose project "${PROJECT}": ${(error as Error).message}`);
  }
}
