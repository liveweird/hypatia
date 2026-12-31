import { execFileSync } from "node:child_process";
import { mkdirSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { BASE_URL } from "./playwright.config";
import {
  COMPOSE_FILE,
  containerOf,
  ensureSourceDatabase,
  leftOfProject,
  makePgTlsCertificates,
  PROJECT,
  projectAnswersAt,
  redisSourceRunning,
  REPO_ROOT,
  startPgTlsSource,
  startRedisSource,
} from "./stack";
import { turnOnAgentAccess } from "./tests/agentAccessSetup";
import { connectMail } from "./tests/mailSetup";
import { connectSso } from "./tests/ssoSetup";
import { connectToadie, TOADIE_LEFT_ALONE } from "./tests/toadieStub";

const here = dirname(fileURLToPath(import.meta.url));
/**
 * Set to this process when the suite starts the stack, for the teardown, which runs in the same process. Not a file: one that an
 * interrupted run left would make the next run take down a stack that it only found running. [VOLUMES_WERE_THERE] is set beside it
 * where the project had a database before, which then stays.
 */
export const STARTED_BY = "E2E_STACK_STARTED_BY";
export const VOLUMES_WERE_THERE = "E2E_VOLUMES_WERE_THERE";
/**
 * The services the suite adds to a stack it did not start, and takes away again: two Redis and the PostgreSQL with TLS. Each has a
 * marker file for each Compose project, so that the run after an interrupted one still does; it holds the id of the container the
 * suite made, and one of another id is somebody else's.
 */
export const ADDED_SERVICES = ["redis", "redis-open", "postgres-tls"] as const;
export const markerOf = (service: (typeof ADDED_SERVICES)[number]) => resolve(here, ".playwright", `${service}-started.${PROJECT}`);

function markAdded(service: (typeof ADDED_SERVICES)[number]): void {
  mkdirSync(dirname(markerOf(service)), { recursive: true });
  writeFileSync(markerOf(service), containerOf(service));
}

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
  // Known from this run alone; a process may run several (the test server of an editor).
  delete process.env[STARTED_BY];
  delete process.env[VOLUMES_WERE_THERE];
  let startedHere = false;
  // Reuse a stack that is already up (fast local iteration); never tear it down afterwards.
  if (await responds(BASE_URL)) {
    console.log(`[e2e] Reusing the app already running at ${BASE_URL} (Compose project ${PROJECT})`);
  } else if (leftOfProject().containers) {
    // Somebody's: just started and not listening yet, or a development stack without its app. It is never the suite's to take down.
    console.log(`[e2e] The Compose project ${PROJECT} is there already. Waiting for ${BASE_URL} …`);
    await waitForReady(BASE_URL, 120_000).catch(() => {
      throw new Error(
        `[e2e] The Compose project "${PROJECT}" has containers, but nothing is ready at ${BASE_URL}. The suite does not start or stop ` +
          "a stack that is not its own: start all of it, remove it, or name another project with E2E_COMPOSE_PROJECT.",
      );
    });
  } else {
    // Before the start, so that one that fails halfway is taken down too.
    if (leftOfProject().volumes) process.env[VOLUMES_WERE_THERE] = "1";
    process.env[STARTED_BY] = String(process.pid);
    console.log(`[e2e] Starting the stack: docker compose -p ${PROJECT} up -d --build …`);
    execFileSync("docker", ["compose", "-p", PROJECT, "-f", COMPOSE_FILE, "up", "-d", "--build"], {
      cwd: REPO_ROOT,
      stdio: "inherit",
    });
    console.log(`[e2e] Waiting for ${BASE_URL} …`);
    await waitForReady(BASE_URL, 240_000);
    startedHere = true;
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
      const wasRunning = redisSourceRunning(service);
      startRedisSource(service);
      if (!wasRunning) markAdded(service);
    } catch (error) {
      throw new Error(`[e2e] Cannot start the ${service} service of Compose project "${PROJECT}": ${(error as Error).message}`);
    }
  }
  // The PostgreSQL with TLS the journeys catalogue: a service of its own beside the others, with a certificate made for this run. It is
  // always started again with the new certificates, so it is always the suite's to take away.
  try {
    makePgTlsCertificates();
    startPgTlsSource();
    markAdded("postgres-tls");
  } catch (error) {
    throw new Error(`[e2e] Cannot start the PostgreSQL with TLS of Compose project "${PROJECT}": ${(error as Error).message}`);
  }
  // Agent access, mail, single sign-on and the connection to Toadie are set in the app, so they are set here, once for all workers:
  // agents allowed, the mail to Mailpit, single sign-on through the stub identity provider where the stack has it, the address links
  // into Toadie start at, and the reading of the stand-in where the stack has it. Also a run of one file or with `--no-deps` passes
  // here. They are settings of the whole stack, so only one that is the suite's to set gets them: started just now, or named by
  // whoever runs the suite: by its address, or by its project where that is what answers there. What merely answers at the default
  // address may be somebody's own installation.
  const named = process.env.E2E_BASE_URL || (process.env.E2E_COMPOSE_PROJECT && projectAnswersAt(BASE_URL));
  if (!startedHere && !named) {
    process.env[TOADIE_LEFT_ALONE] = "1";
    console.log(
      `[e2e] Nothing is saved about agent access, mail, single sign-on or Toadie at ${BASE_URL}: the suite did not start this stack and neither ` +
        "E2E_BASE_URL nor an E2E_COMPOSE_PROJECT that publishes this port names it. The journeys that need the connection to Toadie " +
        "skip, those of single sign-on skip where it is off, those of agents need agent access on, and those that read mail need the " +
        "stack's mail settings to send to Mailpit; set one of the two for a stack of the suite's own.",
    );
    return;
  }
  try {
    // A stack that was found running may answer before it is ready.
    await waitForReady(BASE_URL, 60_000);
    await turnOnAgentAccess();
  } catch (error) {
    throw new Error(`[e2e] Cannot turn agent access on at ${BASE_URL}: ${(error as Error).message}`);
  }
  try {
    await connectMail();
  } catch (error) {
    throw new Error(`[e2e] Cannot set the mail settings at ${BASE_URL}: ${(error as Error).message}`);
  }
  try {
    await connectSso();
  } catch (error) {
    throw new Error(`[e2e] Cannot set single sign-on at ${BASE_URL}: ${(error as Error).message}`);
  }
  try {
    await connectToadie();
  } catch (error) {
    throw new Error(`[e2e] Cannot set the connection to Toadie at ${BASE_URL}: ${(error as Error).message}`);
  }
}
