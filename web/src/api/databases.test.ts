import { afterEach, describe, expect, test, vi } from "vitest";
import { listAllDatabases } from "./databases";
import { database } from "../test/databaseFixtures";
import { jsonResponse } from "../test/http";

afterEach(() => vi.unstubAllGlobals());

const page = (number: number, ids: number[], total: number) =>
  jsonResponse(200, { items: ids.map((id) => database({ id, name: `db-${id}` })), page: number, pageSize: 100, total });
const ids = (from: number, to: number) => Array.from({ length: to - from + 1 }, (_, index) => from + index);

describe("every database", () => {
  test("is read page by page, by name, and one that moved between two pages is listed once", async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(page(1, ids(1, 100), 150))
      .mockResolvedValueOnce(page(2, ids(100, 149), 150));
    vi.stubGlobal("fetch", fetchMock);

    await expect(listAllDatabases()).resolves.toHaveLength(149);
    expect(fetchMock.mock.calls.map(([url]) => url)).toEqual([
      "/api/v1/databases?page=1&pageSize=100&sort=name",
      "/api/v1/databases?page=2&pageSize=100&sort=name",
    ]);
  });

  test("ends at an empty page, whatever the total says", async () => {
    const fetchMock = vi.fn().mockResolvedValueOnce(page(1, [], 300));
    vi.stubGlobal("fetch", fetchMock);

    await expect(listAllDatabases()).resolves.toEqual([]);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });
});
