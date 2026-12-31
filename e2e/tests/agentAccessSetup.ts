import { bearer, withOwnApi } from "./catalog";
import { expect } from "./helpers";

// Agent access is a switch of the app, off until an administrator turns it on, and the journeys of agents need it on.

/** The global setup's, for a stack that is the suite's to set. A switch that is on already stays as it is. */
export async function turnOnAgentAccess(): Promise<void> {
  await withOwnApi(async (api, token) => {
    const response = await api.put("/api/v1/switches/AGENT_ACCESS", { headers: bearer(token), data: { enabled: true } });
    expect(response.status(), `turn agent access on: ${await response.text()}`).toBe(204);
  });
}
