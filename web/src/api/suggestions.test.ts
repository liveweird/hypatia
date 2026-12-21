import { afterEach, describe, expect, test, vi } from "vitest";
import { FOUND_PAGE_SIZE, loadFoundSuggestions, RUN_LIMIT } from "./suggestions";
import { jsonResponse, mockFetch } from "../test/http";
import { suggestion } from "../test/suggestionFixtures";

/** A server with `total` waiting rows (ids 1..total); `onPage` may change what a page answers. */
function serve(total: number, onPage?: (page: number) => number[] | undefined, announce = total) {
  const fetchMock = mockFetch([
    {
      match: "/api/v1/suggestions",
      respond: (url) => {
        const query = new URL(url, "http://x").searchParams;
        const page = Number(query.get("page"));
        const pageSize = Number(query.get("pageSize"));
        const ids =
          onPage?.(page) ??
          Array.from({ length: Math.max(0, Math.min(pageSize, total - (page - 1) * pageSize)) }, (_, index) => (page - 1) * pageSize + index + 1);
        return jsonResponse(200, { items: ids.map((id) => suggestion({ id })), page, pageSize, total: announce });
      },
    },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}
const urls = (fetchMock: ReturnType<typeof serve>) => fetchMock.mock.calls.map(([url]) => new URL(url, "http://x"));
const never = () => false;

describe("loadFoundSuggestions", () => {
  afterEach(() => vi.unstubAllGlobals());

  test("reads page after page of 100 in the order of id, with the filters, and reports its progress", async () => {
    const fetchMock = serve(250);
    const progress: Array<[number, number]> = [];
    const found = await loadFoundSuggestions(
      { status: "PENDING", kind: "DESCRIPTION", clientId: 7 },
      { isCancelled: never, onProgress: (loaded, total) => progress.push([loaded, total]) },
    );
    expect(found?.rows.map((row) => row.id)).toEqual(Array.from({ length: 250 }, (_, index) => index + 1));
    expect(found).toMatchObject({ total: 250, more: 0 });
    expect(progress).toEqual([[100, 250], [200, 250], [250, 250]]);
    const queries = urls(fetchMock).map((url) => Object.fromEntries(url.searchParams));
    expect(queries).toEqual([1, 2, 3].map((page) => ({ status: "PENDING", kind: "DESCRIPTION", clientId: "7", page: String(page), pageSize: String(FOUND_PAGE_SIZE), sort: "id" })));
  });

  test("takes at most 2,000 and says how many are left for another run", async () => {
    const fetchMock = serve(2350);
    const found = await loadFoundSuggestions({ status: "PENDING" }, { isCancelled: never, onProgress: () => {} });
    expect(found?.rows).toHaveLength(RUN_LIMIT);
    expect(found?.rows.at(-1)?.id).toBe(RUN_LIMIT);
    expect(found).toMatchObject({ total: 2350, more: 350 });
    expect(fetchMock).toHaveBeenCalledTimes(RUN_LIMIT / FOUND_PAGE_SIZE);
  });

  test("exactly 2,000 found is a complete run: nothing is left", async () => {
    serve(RUN_LIMIT);
    const found = await loadFoundSuggestions({ status: "PENDING" }, { isCancelled: never, onProgress: () => {} });
    expect(found).toMatchObject({ total: RUN_LIMIT, more: 0 });
    expect(found?.rows).toHaveLength(RUN_LIMIT);
  });

  test("a row that shows twice because the list moved is one row, and a short page ends the reading", async () => {
    // Page 2 repeats id 100 and ends short: somebody decided rows in between.
    serve(230, (page) => (page === 2 ? [100, 101, 102] : page === 1 ? Array.from({ length: 100 }, (_, index) => index + 1) : undefined));
    const found = await loadFoundSuggestions({ status: "PENDING" }, { isCancelled: never, onProgress: () => {} });
    expect(found?.rows.map((row) => row.id)).toEqual([...Array.from({ length: 100 }, (_, index) => index + 1), 101, 102]);
    expect(found?.more).toBe(0);
  });

  test("pages beyond what the first answer announced are not read: rows that arrived later are for another run", async () => {
    // The first answer announces 150, but the server holds 400 by now: pages 3 and 4 are never asked for.
    const fetchMock = serve(400, undefined, 150);
    const found = await loadFoundSuggestions({ status: "PENDING" }, { isCancelled: never, onProgress: () => {} });
    // The last announced page may already hold newer rows: they are loaded, so they are counted and shown like the rest.
    expect(found?.rows).toHaveLength(200);
    expect(found?.total).toBe(150);
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  test("a cancelled loading returns nothing and asks for no further page", async () => {
    const fetchMock = serve(500);
    let cancelled = false;
    const found = await loadFoundSuggestions(
      { status: "PENDING" },
      {
        isCancelled: () => cancelled,
        onProgress: () => {
          cancelled = true;
        },
      },
    );
    expect(found).toBeNull();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  test("a failed page fails the loading", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/suggestions", respond: { status: 500, body: { title: "Boom", status: 500 } } }]));
    await expect(loadFoundSuggestions({ status: "PENDING" }, { isCancelled: never, onProgress: () => {} })).rejects.toThrow();
  });
});
