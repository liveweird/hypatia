import { afterEach, describe, expect, test, vi } from "vitest";
import { QueryClient } from "@tanstack/react-query";
import { type AccessDraft } from "./keyAccess";
import { dropDeletedDatabases } from "./keyAccessErrors";
import { database } from "../test/databaseFixtures";
import { jsonResponse } from "../test/http";

afterEach(() => vi.unstubAllGlobals());

const DRAFT: AccessDraft = { scope: "write", seesAll: false, sees: [1, 2], changesAll: false, changes: [2] };

/** The pages list only database 1; database 2 asked for by itself is answered with `status`. */
function serve(status: number) {
  const fetchMock = vi.fn((url: string) => {
    if (url.startsWith("/api/v1/databases?")) {
      return Promise.resolve(jsonResponse(200, { items: [database({ id: 1 })], page: 1, pageSize: 100, total: 1 }));
    }
    return Promise.resolve(jsonResponse(status, status === 200 ? database({ id: 2 }) : {}));
  });
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

const drop = (draft: AccessDraft) => dropDeletedDatabases(new QueryClient({ defaultOptions: { queries: { retry: false } } }), draft);

describe("a database taken for deleted", () => {
  test("is one the server says it does not have", async () => {
    const fetchMock = serve(404);
    await expect(drop(DRAFT)).resolves.toMatchObject({ sees: [1], changes: [] });
    expect(fetchMock).toHaveBeenCalledWith("/api/v1/databases/2", expect.anything());
  });

  test.each([200, 500])("not one that the pages miss and a read of it answers with %i", async (status) => {
    serve(status);
    await expect(drop(DRAFT)).resolves.toBe(DRAFT);
  });

  test("nothing is read where the request names no database", async () => {
    const fetchMock = serve(404);
    const all = { ...DRAFT, seesAll: true, changesAll: true };
    await expect(drop(all)).resolves.toBe(all);
    expect(fetchMock).not.toHaveBeenCalled();
  });
});
