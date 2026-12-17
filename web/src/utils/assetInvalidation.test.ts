import { describe, expect, test } from "vitest";
import { QueryClient } from "@tanstack/react-query";
import { invalidateAfterAssetChange } from "./assetInvalidation";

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
