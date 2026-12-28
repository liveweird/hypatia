import type { APIRequestContext, APIResponse } from "@playwright/test";
import { bearer, withOwnApi } from "./catalog";
import { expect, test } from "./helpers";

// The control endpoints of the stand-in Toadie (stub-toadie/server.mjs, compose.toadie.yaml). A journey owns the entities it adds, whose
// identifiers start with a prefix of its own (`uniqueText("e2e-…")`), and removes them by that prefix at the end. The seeded entities are
// shared and cannot be changed. `failToadie`, `setToadieDown` and `lowerToadieRevision` act on every journey of the run (README, "The
// stand-in Toadie"). The second half of the file says what Hypatia has made of it, through its own API, and how the suite connects it.

export const TOADIE_STUB = process.env.E2E_TOADIE_STUB_URL ?? "http://localhost:18091";
/** The stand-in as the app reaches it: its service name, at the port that is also the published one (compose.toadie.yaml). */
export const TOADIE_STUB_ADDRESS = `http://stub-toadie:${new URL(TOADIE_STUB).port || "18091"}`;
/** The stand-in's one key: a throwaway test value (compose.toadie.yaml), not a credential. */
export const TOADIE_STUB_KEY = "e2e-only-not-a-secret";
/** The relations of Toadie that mean use, as a connection that was never changed names them. */
export const DEFAULT_USAGE_RELATIONS = ["uses", "produces_datasets", "consumes_datasets"];
/** Where links start. No such host: the journeys check links into Toadie and follow none. */
const TOADIE_LINKS_ADDRESS = "https://toadie.example.test";

export interface StubEntity {
  blueprint: "_team" | "resource" | "dataset" | "service";
  identifier: string;
  title: string;
  team?: string | string[] | null;
  relations?: Record<string, string | string[] | null>;
}

function stubAnswers(request: APIRequestContext): Promise<boolean> {
  return request.get(`${TOADIE_STUB}/healthz`).then(
    (response) => response.ok(),
    () => false,
  );
}

/**
 * Set by the global setup, for the workers, where it left the connection to Toadie as it found it: the stack is not the suite's to
 * set, so no journey of the stand-in runs against it.
 */
export const TOADIE_LEFT_ALONE = "E2E_TOADIE_LEFT_ALONE";

/** Skips a journey where the stack runs without the overlay or is not the suite's to set; under CI that is a failure. */
export async function needsToadieStub(request: APIRequestContext): Promise<void> {
  const leftAlone = process.env[TOADIE_LEFT_ALONE] !== undefined;
  const there = !leftAlone && (await stubAnswers(request));
  if (process.env.CI) {
    expect(there, "CI must run the stack with the Toadie overlay (e2e/compose.toadie.yaml) and name it with E2E_BASE_URL").toBe(true);
  }
  test.skip(
    !there,
    leftAlone
      ? "The suite was not told which stack to use (E2E_BASE_URL or E2E_COMPOSE_PROJECT), so it did not connect this one"
      : "The stand-in Toadie is not running (e2e/compose.toadie.yaml)",
  );
}

async function answered<T>(response: APIResponse, status = 200): Promise<T> {
  expect(response.status(), `the stand-in Toadie: ${await response.text()}`).toBe(status);
  return (await response.json()) as T;
}

/** The id stays when the entity is renamed. */
export async function addToadieEntity(request: APIRequestContext, entity: StubEntity): Promise<number> {
  const response = await request.post(`${TOADIE_STUB}/control/entities`, { data: entity });
  return (await answered<{ id: number }>(response, 201)).id;
}

export async function changeToadieEntity(
  request: APIRequestContext,
  id: number,
  change: Partial<Omit<StubEntity, "blueprint">>,
): Promise<void> {
  await answered(await request.patch(`${TOADIE_STUB}/control/entities/${id}`, { data: change }));
}

export async function deleteToadieEntity(request: APIRequestContext, id: number): Promise<void> {
  await answered(await request.delete(`${TOADIE_STUB}/control/entities/${id}`));
}

/** The cleanup of a journey: everything it added. */
export async function removeToadieEntities(request: APIRequestContext, prefix: string): Promise<void> {
  await answered(await request.delete(`${TOADIE_STUB}/control/entities`, { params: { prefix } }));
}

/** The next `requests` calls of Hypatia get `status` (200 = a GraphQL error); 0 requests ends it. */
export async function failToadie(request: APIRequestContext, requests: number, status = 503): Promise<void> {
  await answered(await request.post(`${TOADIE_STUB}/control/fail`, { data: { requests, status } }));
}

export async function setToadieDown(request: APIRequestContext, down: boolean): Promise<void> {
  await answered(await request.post(`${TOADIE_STUB}/control/down`, { data: { down } }));
}

/** Takes Toadie's revision back, as a restore from a backup would: Hypatia holds its reading back until an administrator accepts it. */
export async function lowerToadieRevision(request: APIRequestContext, lowerBy: number): Promise<void> {
  await answered(await request.post(`${TOADIE_STUB}/control/revision`, { data: { lowerBy } }));
}

/** `violations` holds what Hypatia asked for and never may: a journey that reads Toadie expects it empty. */
export async function toadieStubState(request: APIRequestContext) {
  return answered<{ revision: string; violations: string[]; requests: Record<string, number> }>(
    await request.get(`${TOADIE_STUB}/control/state`),
  );
}

// Hypatia's connection to it, which is set in the app (compose gives the app no setting for it).

/** `GET /api/v1/toadie/connection`: the key is never in it. */
export interface Connection {
  baseUrl: string | null;
  browserUrl: string | null;
  hasApiKey: boolean;
  apiKeyUnreadable: boolean;
  enabled: boolean;
  refreshSeconds: number;
  revision: number;
  usageRelations: string[];
}

export async function connectionOf(request: APIRequestContext, token: string): Promise<Connection> {
  const response = await request.get("/api/v1/toadie/connection", { headers: bearer(token) });
  expect(response.status(), "the connection to Toadie").toBe(200);
  return (await response.json()) as Connection;
}

/**
 * Saves [change] over the connection as it is now. Without `apiKey` the stored key stays. Once more after a `409`: a save that a
 * page made can land between the read and this one.
 */
export async function saveConnection(
  request: APIRequestContext,
  token: string,
  change: Partial<Pick<Connection, "baseUrl" | "browserUrl" | "enabled" | "refreshSeconds" | "usageRelations">> & { apiKey?: string },
): Promise<Connection> {
  const save = async () => {
    const { baseUrl, browserUrl, enabled, refreshSeconds, usageRelations, revision } = await connectionOf(request, token);
    return request.put("/api/v1/toadie/connection", {
      headers: bearer(token),
      data: { baseUrl, browserUrl, enabled, refreshSeconds, usageRelations, revision, ...change },
    });
  };
  let response = await save();
  if (response.status() === 409) response = await save();
  expect(response.status(), `save the connection to Toadie: ${await response.text()}`).toBe(200);
  return (await response.json()) as Connection;
}

/**
 * The global setup's, for a stack that is the suite's to set: gives it an address for links where it has none, and where the
 * stand-in runs connects the app to it and waits until it has been read and nothing is held back. A stack that is connected already
 * is saved the same way again. A connection to another server is never replaced: its key could not be put back.
 */
export async function connectToadie(): Promise<void> {
  await withOwnApi(async (api, token) => {
    const now = await connectionOf(api, token);
    const browserUrl = now.browserUrl ?? TOADIE_LINKS_ADDRESS;
    if (!(await stubAnswers(api))) {
      if (now.browserUrl === null) await saveConnection(api, token, { browserUrl });
      return;
    }
    if (now.baseUrl !== null && now.baseUrl !== TOADIE_STUB_ADDRESS) {
      throw new Error(
        "the stand-in Toadie answers, but this stack is connected to another server. Run the suite on a stack of its own, " +
          "or without the stand-in.",
      );
    }
    const before = (await readingOf(api, token)).lastSuccessAt;
    await saveConnection(api, token, {
      baseUrl: TOADIE_STUB_ADDRESS,
      apiKey: TOADIE_STUB_KEY,
      browserUrl,
      enabled: true,
      // The shortest a development stack allows.
      refreshSeconds: 1,
      // As a new installation has them, also after a run that was interrupted while it had changed them.
      usageRelations: DEFAULT_USAGE_RELATIONS,
    });
    // A hold that this connection meets (a stand-in that was started anew) is known only once Hypatia has read.
    await expect
      .poll(
        async () => {
          const { lastSuccessAt, problem, heldBack } = await readingOf(api, token);
          return lastSuccessAt !== before || problem !== null || heldBack !== null;
        },
        { message: "Hypatia reads the stand-in", timeout: 30_000 },
      )
      .toBe(true);
    // A hold that an interrupted run left would keep every journey that reads Toadie waiting.
    await settleReading(api, token);
  });
}

// What Hypatia has read of it.

export interface Reading {
  enabled: boolean;
  lastSuccessAt: number | null;
  running: boolean;
  problem: string | null;
  heldBack: string | null;
  connectionRevision: number;
}

export async function readingOf(request: APIRequestContext, token: string): Promise<Reading> {
  const response = await request.get("/api/v1/toadie", { headers: bearer(token) });
  expect(response.status(), "the state of the reading").toBe(200);
  return ((await response.json()) as { reading: Reading }).reading;
}

/**
 * Asks for a reading, accepting what [held] says is held back, with the connection it was read through. Too soon (429), running or
 * a connection saved meanwhile (409) is fine: the caller looks again.
 */
async function askForReading(request: APIRequestContext, token: string, held?: Reading): Promise<void> {
  const response = await request.post("/api/v1/toadie/refresh", {
    headers: bearer(token),
    data: held?.heldBack ? { accept: held.heldBack, connectionRevision: held.connectionRevision } : {},
  });
  expect([202, 409, 429], "ask for a reading").toContain(response.status());
}

/**
 * Waits until Hypatia's copy has the entity, with [title] where given. A change of the stand-in arrives with a later reading, never at
 * once. A reading that failed is asked for again, as an administrator would: journeys that run side by side change the stand-in, and
 * after a reading that saw it change twice Hypatia waits a quarter of an hour by its clock.
 */
export async function awaitInCopy(
  request: APIRequestContext,
  token: string,
  identifier: string,
  title?: string,
): Promise<void> {
  await expect
    .poll(
      async () => {
        const response = await request.get("/api/v1/toadie/entities", { headers: bearer(token), params: { q: identifier } });
        const { items } = (await response.json()) as { items: { identifier: string; title: string | null }[] };
        const there = items.some((item) => item.identifier === identifier && (title === undefined || item.title === title));
        if (!there) {
          const reading = await readingOf(request, token);
          if (reading.problem && !reading.running) await askForReading(request, token);
        }
        return there;
      },
      { message: `Hypatia reads ${identifier}`, timeout: 30_000 },
    )
    .toBe(true);
}

/** Waits until the references of an asset read as [states], in the order the API lists them sorted by name. */
export async function awaitReferenceStates(
  request: APIRequestContext,
  token: string,
  assetId: number,
  states: string[],
): Promise<void> {
  await expect
    .poll(
      async () => {
        const response = await request.get(`/api/v1/assets/${assetId}/toadie-references`, { headers: bearer(token) });
        const { items } = (await response.json()) as { items: { toadieState: string }[] };
        const found = items.map((item) => item.toadieState).sort();
        if (found.join() !== [...states].sort().join()) {
          const reading = await readingOf(request, token);
          if (reading.problem && !reading.running) await askForReading(request, token);
        }
        return found;
      },
      { message: "the states of the references", timeout: 30_000 },
    )
    .toEqual([...states].sort());
}

/** Waits until the reading is healthy: nothing failed and nothing held back, accepting what a journey left held. */
export async function settleReading(request: APIRequestContext, token: string): Promise<void> {
  await expect
    .poll(
      async () => {
        const reading = await readingOf(request, token);
        const { problem, heldBack } = reading;
        if (problem !== null || heldBack !== null) await askForReading(request, token, reading);
        return { problem, heldBack };
      },
      { message: "a healthy reading of Toadie", timeout: 45_000, intervals: [500, 1_000, 2_000] },
    )
    .toEqual({ problem: null, heldBack: null });
}
