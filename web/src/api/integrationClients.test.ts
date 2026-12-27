import { afterEach, describe, expect, test, vi } from "vitest";
import {
  createIntegrationClient,
  listIntegrationClients,
  revokeIntegrationClient,
  setIntegrationClientAccess,
} from "./integrationClients";
import { jsonResponse } from "../test/http";

afterEach(() => vi.unstubAllGlobals());

describe("integration clients API", () => {
  test("lists a requested page", async () => {
    const body = { items: [], page: 2, pageSize: 40, total: 0 };
    const fetchMock = vi.fn().mockResolvedValue(jsonResponse(200, body));
    vi.stubGlobal("fetch", fetchMock);

    await expect(listIntegrationClients(2, 40)).resolves.toEqual(body);
    expect(fetchMock).toHaveBeenCalledWith(
      "/api/v1/integration-clients?page=2&pageSize=40",
      expect.any(Object),
    );
  });

  test("creates a client with its access and revokes it", async () => {
    const access = { scope: "write" as const, seesAll: false, seesDatabaseIds: [1, 2], changesAll: false, changesDatabaseIds: [2] };
    const created = {
      client: { id: 7, name: "warehouse", createdAt: 1, createdByName: "Admin", revoked: false, accessRevision: 0, ...access },
      apiKey: "hypatia_int_secret",
    };
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(jsonResponse(201, created))
      .mockResolvedValueOnce(new Response(null, { status: 204 }));
    vi.stubGlobal("fetch", fetchMock);

    await expect(createIntegrationClient("warehouse", access)).resolves.toEqual(created);
    await expect(revokeIntegrationClient(7)).resolves.toBeUndefined();
    expect(fetchMock).toHaveBeenNthCalledWith(
      1,
      "/api/v1/integration-clients",
      expect.objectContaining({ method: "POST", body: JSON.stringify({ name: "warehouse", ...access }) }),
    );
    expect(fetchMock).toHaveBeenNthCalledWith(
      2,
      "/api/v1/integration-clients/7/revoke",
      expect.objectContaining({ method: "POST" }),
    );
  });

  test("replaces the whole access of a key at the revision that was read", async () => {
    const access = { scope: "trusted" as const, seesAll: true, seesDatabaseIds: [], changesAll: false, changesDatabaseIds: [3] };
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 204 }));
    vi.stubGlobal("fetch", fetchMock);

    await expect(setIntegrationClientAccess(7, access, 4)).resolves.toBeUndefined();
    expect(fetchMock).toHaveBeenCalledWith(
      "/api/v1/integration-clients/7/access",
      expect.objectContaining({ method: "PUT", body: JSON.stringify({ ...access, revision: 4 }) }),
    );
  });
});
