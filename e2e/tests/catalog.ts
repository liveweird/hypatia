import type { APIRequestContext } from "@playwright/test";
import { expect, request as playwrightRequest } from "@playwright/test";
import {
  changeSource,
  createShopSchema,
  dropSourceSchema,
  SOURCE_CONNECTION,
  uniqueSchema,
} from "../stack";
import { BASE_URL } from "../playwright.config";
import { uniqueText } from "./helpers";

// API-level seeding for the journeys that start from an already catalogued database. The journeys that
// are ABOUT adding or importing one (databases.spec.ts) do it through the UI instead.

export type Asset = {
  id: number;
  kind: "DATABASE" | "SCHEMA" | "TABLE" | "COLUMN";
  name: string;
  path: string;
  state: "ACTIVE" | "REMOVED";
  revision: number;
  description: string | null;
  origin: string | null;
  classifications: { id: number; key: string; name: string }[];
  owner: { id: number; key: string; name: string } | null;
};
export type Classification = { id: number; key: string; name: string };

export async function apiLogin(request: APIRequestContext, email = "admin@hypatia.local", password = "changeme") {
  const response = await request.post("/api/v1/login", { data: { email, password } });
  expect(response.status(), "API sign-in").toBe(200);
  return ((await response.json()) as { token: string }).token;
}

export const bearer = (token: string) => ({ Authorization: `Bearer ${token}` });

/** Imports are throttled to two at a time server-wide; a busy answer (429) is the protocol's "ask again". */
async function whileBusy(call: () => ReturnType<APIRequestContext["post"]>) {
  const deadline = Date.now() + 60_000;
  for (;;) {
    const response = await call();
    if (response.status() !== 429 || Date.now() > deadline) return response;
    await new Promise((resolve) => setTimeout(resolve, 1000));
  }
}

type SyncRun = { id: number; status: "RUNNING" | "SUCCEEDED" | "FAILED"; problem: string | null };

/** Starts an import over the stored connection and waits for it to end. */
export async function importDatabase(request: APIRequestContext, token: string, databaseId: number): Promise<SyncRun> {
  const started = await whileBusy(() =>
    request.post(`/api/v1/databases/${databaseId}/sync-runs`, { headers: bearer(token), data: { preview: false } }),
  );
  expect(started.status(), "start the import").toBe(202);
  const run = (await started.json()) as SyncRun;
  await expect
    .poll(
      async () => {
        const detail = await request.get(`/api/v1/databases/${databaseId}/sync-runs/${run.id}`, { headers: bearer(token) });
        return ((await detail.json()) as { run: SyncRun }).run.status;
      },
      { timeout: 60_000 },
    )
    .not.toBe("RUNNING");
  const finished = await request.get(`/api/v1/databases/${databaseId}/sync-runs/${run.id}`, { headers: bearer(token) });
  const result = ((await finished.json()) as { run: SyncRun }).run;
  expect(result.status, `the import ended with ${result.problem}`).toBe("SUCCEEDED");
  return result;
}

export type Seeded = {
  /** Name of the catalogued database, unique to this seeding. */
  name: string;
  /** The schema it reads from the source PostgreSQL, unique too. */
  schema: string;
  databaseId: number;
  assetId: number;
  token: string;
  /** Removes the catalogued database and the source schema (also when the journey failed half way). */
  cleanup: () => Promise<void>;
};

/**
 * Creates the sample shop in a source schema of its own, catalogues it as a new PostgreSQL database named
 * `e2e-<prefix>-…` through the API and imports it. Parallel journeys each seed their own.
 */
export async function seedShop(request: APIRequestContext, prefix: string, extraSql = ""): Promise<Seeded> {
  const token = await apiLogin(request);
  const schema = uniqueSchema(prefix.replace(/[^a-z0-9]/g, ""));
  createShopSchema(schema);
  if (extraSql) changeSource(schema, extraSql);
  const name = uniqueText(`e2e-${prefix}`);
  const created = await request.post("/api/v1/databases", {
    headers: bearer(token),
    data: { name, engine: "POSTGRESQL", connection: { ...SOURCE_CONNECTION, schemas: [schema] } },
  });
  expect(created.status(), "create the database").toBe(201);
  const database = (await created.json()) as { id: number; assetId: number };
  const cleanup = async () => {
    // A context of its own: the test's `request` is already closed when the test timed out, and the cleanup must still run.
    const own = await playwrightRequest.newContext({ baseURL: BASE_URL });
    try {
      await own.delete(`/api/v1/databases/${database.id}`, { headers: bearer(token) });
    } finally {
      await own.dispose();
      dropSourceSchema(schema);
    }
  };
  try {
    await importDatabase(request, token, database.id);
  } catch (error) {
    await cleanup();
    throw error;
  }
  return { name, schema, databaseId: database.id, assetId: database.assetId, token, cleanup };
}

/** One table of a seeded database, by name. */
export async function tableOf(request: APIRequestContext, seeded: Pick<Seeded, "databaseId" | "token">, name: string): Promise<Asset> {
  return assetOf(request, seeded, "TABLE", name);
}

/** The schema of a seeded database, by the name of its source schema. */
export async function schemaOf(request: APIRequestContext, seeded: Pick<Seeded, "databaseId" | "token" | "schema">): Promise<Asset> {
  return assetOf(request, seeded, "SCHEMA", seeded.schema);
}

/** One column of a seeded database, by table and name. */
export async function columnOf(
  request: APIRequestContext,
  seeded: Pick<Seeded, "databaseId" | "token">,
  table: string,
  name: string,
): Promise<Asset> {
  const parent = await tableOf(request, seeded, table);
  const response = await request.get(`/api/v1/assets?kind=COLUMN&tableId=${parent.id}&pageSize=100`, { headers: bearer(seeded.token) });
  const found = ((await response.json()) as { items: Asset[] }).items.find((asset) => asset.name === name);
  if (!found) throw new Error(`no column ${table}.${name}`);
  return found;
}

async function assetOf(
  request: APIRequestContext,
  seeded: Pick<Seeded, "databaseId" | "token">,
  kind: "SCHEMA" | "TABLE" | "COLUMN",
  name: string,
): Promise<Asset> {
  const response = await request.get(
    `/api/v1/assets?kind=${kind}&databaseId=${seeded.databaseId}&q=${encodeURIComponent(name)}&pageSize=100`,
    { headers: bearer(seeded.token) },
  );
  const found = ((await response.json()) as { items: Asset[] }).items.find((asset) => asset.name === name);
  if (!found) throw new Error(`no ${kind.toLowerCase()} ${name}`);
  return found;
}

export async function classificationByKey(request: APIRequestContext, token: string, key: string): Promise<Classification> {
  const response = await request.get("/api/v1/classifications", { headers: bearer(token) });
  const found = ((await response.json()) as { items: Classification[] }).items.find((c) => c.key === key);
  if (!found) throw new Error(`no classification ${key}`);
  return found;
}

/** Sets an asset's description, classifications and owner the way the page's form does (reads the revision first). */
export async function annotate(
  request: APIRequestContext,
  token: string,
  asset: Pick<Asset, "id">,
  metadata: { description?: string | null; origin?: string | null; classificationIds?: number[]; ownerId?: number | null },
): Promise<void> {
  const current = await request.get(`/api/v1/assets/${asset.id}`, { headers: bearer(token) });
  const { asset: read } = (await current.json()) as { asset: Asset };
  const saved = await request.put(`/api/v1/assets/${asset.id}/metadata`, {
    headers: bearer(token),
    data: {
      description: metadata.description ?? read.description,
      origin: metadata.origin ?? read.origin,
      classificationIds: metadata.classificationIds ?? read.classifications.map((c) => c.id),
      revision: read.revision,
      ownerId: metadata.ownerId === undefined ? (read.owner?.id ?? null) : metadata.ownerId,
    },
  });
  expect(saved.status(), "save the metadata").toBe(204);
}

export type McpResult = { isError: boolean; data: any };

/** One MCP tool call over `POST /integration/mcp` with an integration key: the tool's structured result or its error. */
export async function mcpCall(request: APIRequestContext, apiKey: string, tool: string, args: object): Promise<McpResult> {
  const response = await request.post("/integration/mcp", {
    headers: { Authorization: `Bearer ${apiKey}`, Accept: "application/json, text/event-stream" },
    data: { jsonrpc: "2.0", id: 1, method: "tools/call", params: { name: tool, arguments: args } },
  });
  expect(response.status(), `MCP ${tool}`).toBe(200);
  const body = (await response.json()) as { result: { isError?: boolean; structuredContent?: unknown } };
  return { isError: body.result.isError === true, data: body.result.structuredContent };
}

/** Creates an integration client through the API; the returned key is shown once, so it is returned with it. */
export async function createClient(
  request: APIRequestContext,
  token: string,
  name: string,
  scope: "read" | "write" | "trusted",
): Promise<{ id: number; apiKey: string }> {
  const created = await request.post("/api/v1/integration-clients", { headers: bearer(token), data: { name, scope } });
  expect(created.status(), "create the integration client").toBe(201);
  const body = (await created.json()) as { client: { id: number }; apiKey: string };
  return { id: body.client.id, apiKey: body.apiKey };
}

export async function revokeClient(request: APIRequestContext, token: string, id: number): Promise<void> {
  const revoked = await request.post(`/api/v1/integration-clients/${id}/revoke`, { headers: bearer(token) });
  expect([204, 409]).toContain(revoked.status());
}

/** Creates a classification through the API (administrator token). */
export async function createClassification(
  request: APIRequestContext,
  token: string,
  { key, name, color = "teal" }: { key: string; name: string; color?: string },
): Promise<Classification> {
  const created = await request.post("/api/v1/classifications", {
    headers: bearer(token),
    data: { key, name, category: "OTHER", description: "Made by the end-to-end suite", color, position: 99 },
  });
  expect(created.status(), "create the classification").toBe(201);
  return (await created.json()) as Classification;
}

/** Creates an owner through the API (administrator token). */
export async function createOwner(
  request: APIRequestContext,
  token: string,
  { key, name }: { key: string; name: string },
): Promise<{ id: number }> {
  const data = { key, name, contact: "#e2e", description: "Made by the end-to-end suite" };
  const created = await request.post("/api/v1/owners", { headers: bearer(token), data });
  expect(created.status(), "create the owner").toBe(201);
  return (await created.json()) as { id: number };
}

/** Creates a person of a journey's own who is no administrator; `deleteUser` removes them. */
export async function createRegularUser(
  request: APIRequestContext,
  token: string,
  name: string,
): Promise<{ id: number; email: string; password: string }> {
  const email = `${name.toLowerCase().replace(/[^a-z0-9-]/g, "-")}@hypatia.local`;
  const password = "e2e-Regular-Passw0rd";
  const data = { name, email, password, roles: [], language: "en" };
  const created = await request.post("/api/v1/users", { headers: bearer(token), data });
  expect(created.status(), "create the user").toBe(201);
  return { id: ((await created.json()) as { id: number }).id, email, password };
}

/** Deletes a user by id as an administrator of its own; already gone is fine. */
export async function deleteUser(id: number): Promise<void> {
  await withOwnApi(async (api, token) => {
    await api.delete(`/api/v1/users/${id}`, { headers: bearer(token) });
  });
}

/** The address the stack gives for links into Toadie (`TOADIE_BROWSER_URL`, set by CI and by a stack the suite starts itself); null when it has none. */
export async function toadieAddress(request: APIRequestContext): Promise<string | null> {
  const response = await request.get("/api/v1/toadie", { headers: bearer(await apiLogin(request)) });
  return response.ok() ? ((await response.json()) as { browserUrl: string | null }).browserUrl : null;
}

/** Deletes an owner by id as an administrator of its own; already gone is fine. */
export async function deleteOwner(id: number): Promise<void> {
  await withOwnApi(async (api, token) => {
    await api.delete(`/api/v1/owners/${id}`, { headers: bearer(token) });
  });
}

/**
 * Runs `work` with an administrator API client of its own, for cleanup: the test's `request` is closed when the test timed
 * out, and the cleanup must still run.
 */
export async function withOwnApi(work: (api: APIRequestContext, token: string) => Promise<void>): Promise<void> {
  const api = await playwrightRequest.newContext({ baseURL: BASE_URL });
  try {
    await work(api, await apiLogin(api));
  } finally {
    await api.dispose();
  }
}

/** Removes a catalogued database by id; already gone is fine. */
export async function deleteDatabase(databaseId: number): Promise<void> {
  await withOwnApi(async (api, token) => {
    await api.delete(`/api/v1/databases/${databaseId}`, { headers: bearer(token) });
  });
}
