import { describe, expect, test } from "vitest";
import { QueryClient } from "@tanstack/react-query";
import { ApiError } from "../api/http";
import { invalidateAfterAssetChange, invalidateAfterRefusal } from "./assetInvalidation";

describe("invalidateAfterAssetChange", () => {
  test("the assets, the graph and the overview are refreshed, and nothing else", async () => {
    const client = new QueryClient();
    const keys = [["assets", "list", 1], ["assets", 30], ["graph", "x"], ["overview"], ["databases"], ["suggestions", "count"], ["users"]];
    for (const key of keys) client.setQueryData(key, "data");
    await invalidateAfterAssetChange(client);
    const stale = keys.filter((key) => client.getQueryState(key)?.isInvalidated).map((key) => key[0]);
    expect(stale).toEqual(["assets", "assets", "graph", "overview"]);
  });
});

describe("invalidateAfterRefusal", () => {
  test.each([
    [400, true],
    [404, true],
    [409, true],
    [500, false],
    [429, false],
  ])("after a %s what is on screen is read again: %s", async (status, read) => {
    const client = new QueryClient();
    client.setQueryData(["graph", "lineage"], "data");
    await invalidateAfterRefusal(client, new ApiError(status, null));
    expect(client.getQueryState(["graph", "lineage"])?.isInvalidated).toBe(read);
  });

  test("a busy database says nothing of what is there, so nothing is read again", async () => {
    const client = new QueryClient();
    client.setQueryData(["graph", "lineage"], "data");
    await invalidateAfterRefusal(client, new ApiError(409, { type: "urn:hypatia:database-busy", databases: ["billing"] }));
    expect(client.getQueryState(["graph", "lineage"])?.isInvalidated).toBe(false);
  });

  test("a request that never got an answer reads nothing again", async () => {
    const client = new QueryClient();
    client.setQueryData(["graph", "lineage"], "data");
    await invalidateAfterRefusal(client, new TypeError("Failed to fetch"));
    expect(client.getQueryState(["graph", "lineage"])?.isInvalidated).toBe(false);
  });
});
