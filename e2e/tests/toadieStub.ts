import type { APIRequestContext, APIResponse } from "@playwright/test";
import { bearer } from "./catalog";
import { expect, test } from "./helpers";

// The control endpoints of the stand-in Toadie (stub-toadie/server.mjs, compose.toadie.yaml). A journey owns the entities it adds, whose
// identifiers start with a prefix of its own (`uniqueText("e2e-…")`), and removes them by that prefix at the end. The seeded entities are
// shared and cannot be changed. `failToadie`, `setToadieDown` and `lowerToadieRevision` act on every journey of the run (README, "The
// stand-in Toadie"). The second half of the file says what Hypatia has made of it, through its own API.

export const TOADIE_STUB = process.env.E2E_TOADIE_STUB_URL ?? "http://localhost:18091";

export interface StubEntity {
  blueprint: "_team" | "resource" | "dataset" | "service";
  identifier: string;
  title: string;
  team?: string | string[] | null;
  relations?: Record<string, string | string[] | null>;
}

/** Skips a journey where the stack runs without the overlay; under CI that is a failure. */
export async function needsToadieStub(request: APIRequestContext): Promise<void> {
  const there = await request.get(`${TOADIE_STUB}/healthz`).then(
    (response) => response.ok(),
    () => false,
  );
  if (process.env.CI) expect(there, "CI must run the stack with the Toadie overlay (e2e/compose.toadie.yaml)").toBe(true);
  test.skip(!there, "The stand-in Toadie is not running (e2e/compose.toadie.yaml)");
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

// What Hypatia has read of it.

export interface Reading {
  running: boolean;
  problem: string | null;
  heldBack: string | null;
}

export async function readingOf(request: APIRequestContext, token: string): Promise<Reading> {
  const response = await request.get("/api/v1/toadie", { headers: bearer(token) });
  expect(response.status(), "the state of the reading").toBe(200);
  return ((await response.json()) as { reading: Reading }).reading;
}

/** Asks for a reading, accepting [accept] where one is held back. Too soon (429) or running (409) is fine: the caller looks again. */
async function askForReading(request: APIRequestContext, token: string, accept: string | null = null): Promise<void> {
  const response = await request.post("/api/v1/toadie/refresh", {
    headers: bearer(token),
    data: accept === null ? {} : { accept },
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
        const { problem, heldBack } = await readingOf(request, token);
        if (problem !== null || heldBack !== null) await askForReading(request, token, heldBack);
        return { problem, heldBack };
      },
      { message: "a healthy reading of Toadie", timeout: 45_000, intervals: [500, 1_000, 2_000] },
    )
    .toEqual({ problem: null, heldBack: null });
}
