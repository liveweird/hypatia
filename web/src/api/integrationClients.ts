// Integration clients API — admin key management for the MCP endpoint (`/integration/mcp`).
// A key's scope: read = the MCP read tools; write = additionally the MCP write tools, whose entries wait for a person's
// approval; trusted = the same tools, everything applies at once.
// Thin endpoint wrappers: transport and session-bound refresh live in ./http.

import { buildQuery, jsonRequest, voidRequest } from "./http";
import type { paths } from "./schema";

export type IntegrationClientPage =
  paths["/api/v1/integration-clients"]["get"]["responses"]["200"]["content"]["application/json"];
export type IntegrationClient = IntegrationClientPage["items"][number];
export type IntegrationClientCreated =
  paths["/api/v1/integration-clients"]["post"]["responses"]["201"]["content"]["application/json"];
type IntegrationClientCreateBody =
  paths["/api/v1/integration-clients"]["post"]["requestBody"]["content"]["application/json"];
export type IntegrationScope = NonNullable<IntegrationClientCreateBody["scope"]>;
type IntegrationClientAccessBody =
  paths["/api/v1/integration-clients/{id}/access"]["put"]["requestBody"]["content"]["application/json"];
/** What a key may do and reach: its scope, and the databases it sees and changes. */
export type IntegrationClientAccess = Omit<IntegrationClientAccessBody, "revision">;

export async function listIntegrationClients(page: number, pageSize: number): Promise<IntegrationClientPage> {
  const query = buildQuery({ page, pageSize });
  return jsonRequest<IntegrationClientPage>(`/api/v1/integration-clients?${query}`);
}

const COUNTING_PAGE = 100;

/** How many keys work while agent access is on, and how many of those write without approval. */
export interface ActiveKeys {
  active: number;
  trusted: number;
}

/**
 * How many keys are active (not revoked), and how many of them are `trusted`. The list keeps the revoked ones and has no filter, so
 * every page is read; a key that two pages list is counted once.
 */
export async function countActiveIntegrationClients(): Promise<ActiveKeys> {
  const active = new Map<number, IntegrationScope>();
  for (let page = 1; ; page += 1) {
    const result = await listIntegrationClients(page, COUNTING_PAGE);
    for (const client of result.items) if (!client.revoked) active.set(client.id, client.scope);
    if (result.items.length === 0 || page * COUNTING_PAGE >= result.total) {
      return { active: active.size, trusted: [...active.values()].filter((scope) => scope === "trusted").length };
    }
  }
}

/** One key by its id (ADMIN only: a person who is not one is refused, so ask only as an administrator). The key itself is never in it. */
export async function getIntegrationClient(id: number): Promise<IntegrationClient> {
  return jsonRequest<IntegrationClient>(`/api/v1/integration-clients/${id}`);
}

export async function createIntegrationClient(name: string, access: IntegrationClientAccess): Promise<IntegrationClientCreated> {
  const body: IntegrationClientCreateBody = { name, ...access };
  return jsonRequest<IntegrationClientCreated>("/api/v1/integration-clients", {
    method: "POST",
    body: JSON.stringify(body),
  });
}

/**
 * Replaces the whole access of a live key; the key itself stays. `revision` is the `accessRevision` that was read: a stale one is a
 * `409` of type `urn:hypatia:access-changed` and changes nothing.
 */
export async function setIntegrationClientAccess(id: number, access: IntegrationClientAccess, revision: number): Promise<void> {
  const body: IntegrationClientAccessBody = { ...access, revision };
  await voidRequest(`/api/v1/integration-clients/${id}/access`, { method: "PUT", body: JSON.stringify(body) });
}

export async function revokeIntegrationClient(id: number): Promise<void> {
  await voidRequest(`/api/v1/integration-clients/${id}/revoke`, { method: "POST" });
}
