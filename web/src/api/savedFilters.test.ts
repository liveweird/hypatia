import { afterEach, describe, expect, test, vi } from "vitest";
import { jsonResponse, mockFetch } from "../test/http";
import { savedFilter } from "../test/savedFilterFixtures";
import { listSavedFilters } from "./savedFilters";

describe("listSavedFilters", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  // One saved between the two requests moves the last of the first page onto the second, and the picker takes no value twice.
  test("reads every page, and lists one that two pages hold once, in its place and as read last", async () => {
    const first = [savedFilter({ id: 1, name: "a" }), savedFilter({ id: 2, name: "b" })];
    const second = [savedFilter({ id: 2, name: "b renamed" }), savedFilter({ id: 3, name: "c" })];
    const fetchMock = mockFetch([
      {
        match: "/api/v1/saved-filters",
        respond: (url) => {
          const page = Number(new URL(url, "http://x").searchParams.get("page"));
          return jsonResponse(200, { items: page === 1 ? first : second, page, pageSize: 100, total: 4 });
        },
      },
    ]);
    vi.stubGlobal("fetch", fetchMock);
    const filters = await listSavedFilters("TABLES");
    expect(filters.map((filter) => [filter.id, filter.name])).toEqual([
      [1, "a"],
      [2, "b renamed"],
      [3, "c"],
    ]);
    expect(fetchMock.mock.calls.map(([url]) => new URL(url, "http://x").searchParams.get("page"))).toEqual(["1", "2"]);
  });

  test("stops at an empty page, whatever the total says", async () => {
    const fetchMock = mockFetch([{ match: "/api/v1/saved-filters", respond: () => jsonResponse(200, { items: [], page: 1, pageSize: 100, total: 9 }) }]);
    vi.stubGlobal("fetch", fetchMock);
    await expect(listSavedFilters("GRAPH")).resolves.toEqual([]);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });
});
