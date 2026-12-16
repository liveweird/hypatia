import { describe, expect, test } from "vitest";
import { QueryClient } from "@tanstack/react-query";
import { refreshAfterDecision } from "./suggestionInvalidation";

describe("refreshAfterDecision", () => {
  test("the suggestions, the assets, the graph and the overview are refreshed, and nothing else", async () => {
    const client = new QueryClient();
    const keys = [["suggestions", "list"], ["suggestions", "count"], ["assets", "list", 1], ["assets", 30], ["graph", "x"], ["overview"], ["databases"], ["users"]];
    for (const key of keys) client.setQueryData(key, "data");
    await refreshAfterDecision(client);
    const stale = keys.filter((key) => client.getQueryState(key)?.isInvalidated).map((key) => key[0]);
    expect(stale).toEqual(["suggestions", "suggestions", "assets", "assets", "graph", "overview"]);
  });
});
