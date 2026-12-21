import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { QueryClient } from "@tanstack/react-query";
import { waitFor } from "@testing-library/react";
import { useDropGoneChoice } from "./useDatabaseSchemaOptions";
import { page, ref } from "../test/assetFixtures";
import { database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

function setup({ databases = [database()], schemas = [ref({ id: 5, kind: "SCHEMA", name: "public", path: "billing.public" })], total }: { databases?: ReturnType<typeof database>[]; schemas?: ReturnType<typeof ref>[]; total?: number } = {}) {
  vi.stubGlobal(
    "fetch",
    mockFetch([
      { match: /\/api\/v1\/assets\?.*kind=SCHEMA/, respond: () => jsonResponse(200, page(schemas)) },
      { match: "/api/v1/databases", respond: () => jsonResponse(200, { ...page(databases), total: total ?? databases.length }) },
    ]),
  );
  const onGone = vi.fn();
  const show = (databaseId: number | null, schemaId: number | null) => renderWithProviders(<Probe databaseId={databaseId} schemaId={schemaId} onGone={onGone} />);
  return { onGone, show };
}

/** The page's side of it: the drop is asked for by the page, whether or not the drawer with the pickers is open. */
function Probe({ databaseId, schemaId, onGone }: { databaseId: number | null; schemaId: number | null; onGone: Parameters<typeof useDropGoneChoice>[2] }) {
  useDropGoneChoice(databaseId, schemaId, onGone);
  return null;
}

describe("DatabaseSchemaSelects: a remembered choice that is no longer there", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("a database that is not in the loaded options is dropped", async () => {
    const { show, onGone } = setup();
    show(99, null);
    await waitFor(() => expect(onGone).toHaveBeenCalledWith({ databaseId: null, schemaId: null }));
    expect(onGone).toHaveBeenCalledTimes(1);
  });

  test("a database that is there stays, and nothing is dropped while the options are on their way", async () => {
    const { show, onGone } = setup();
    show(1, null);
    expect(onGone).not.toHaveBeenCalled();
    await waitFor(() => expect(vi.mocked(fetch)).toHaveBeenCalled());
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(onGone).not.toHaveBeenCalled();
  });

  test("a database beyond the options that were loaded is not taken for a gone one", async () => {
    const { show, onGone } = setup({ total: 250 });
    show(99, null);
    await waitFor(() => expect(vi.mocked(fetch)).toHaveBeenCalled());
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(onGone).not.toHaveBeenCalled();
  });

  test("a schema that its database no longer has is dropped, and one that it has stays", async () => {
    const { show, onGone } = setup();
    show(1, 77);
    await waitFor(() => expect(onGone).toHaveBeenCalledWith({ schemaId: null }));
    onGone.mockClear();
    show(1, 5);
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(onGone).not.toHaveBeenCalled();
  });

  describe("a list that is not up to date does not judge", () => {
    const seeded = () => {
      const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
      // What was cached a minute ago: one database, one schema. Another was imported since.
      const old = Date.now() - 60_000;
      queryClient.setQueryData(["databases", "options"], { ...page([database()]), total: 1 }, { updatedAt: old });
      queryClient.setQueryData(["assets", "schemaOptions", 1], page([ref({ id: 5, kind: "SCHEMA", name: "public", path: "billing.public" })]), { updatedAt: old });
      return queryClient;
    };
    const fresh = { databases: [database(), database({ id: 2, name: "shipping" })], schemas: [ref({ id: 5, kind: "SCHEMA", name: "public", path: "billing.public" }), ref({ id: 6, kind: "SCHEMA", name: "extra", path: "billing.extra" })] };

    test("a database imported since the list was cached is not dropped while the list is fetched again, nor after", async () => {
      const { onGone } = setup(fresh);
      renderWithProviders(<Probe databaseId={2} schemaId={null} onGone={onGone} />, { queryClient: seeded() });
      expect(onGone).not.toHaveBeenCalled();
      await waitFor(() => expect(vi.mocked(fetch)).toHaveBeenCalled());
      await new Promise((resolve) => setTimeout(resolve, 80));
      expect(onGone).not.toHaveBeenCalled();
    });

    test("nor is a schema", async () => {
      const { onGone } = setup(fresh);
      renderWithProviders(<Probe databaseId={1} schemaId={6} onGone={onGone} />, { queryClient: seeded() });
      await waitFor(() => expect(vi.mocked(fetch)).toHaveBeenCalled());
      await new Promise((resolve) => setTimeout(resolve, 80));
      expect(onGone).not.toHaveBeenCalled();
    });

    test("a database that the fresh list does not have is dropped, though the old list had it", async () => {
      const { onGone } = setup({ databases: [database({ id: 2, name: "shipping" })] });
      renderWithProviders(<Probe databaseId={1} schemaId={null} onGone={onGone} />, { queryClient: seeded() });
      await waitFor(() => expect(onGone).toHaveBeenCalledWith({ databaseId: null, schemaId: null }));
    });

    test("a list that could not be fetched again judges nothing", async () => {
      vi.stubGlobal(
        "fetch",
        mockFetch([
          { match: /\/api\/v1\/assets\?.*kind=SCHEMA/, respond: () => jsonResponse(500, { title: "Boom", status: 500 }) },
          { match: "/api/v1/databases", respond: () => jsonResponse(500, { title: "Boom", status: 500 }) },
        ]),
      );
      const onGone = vi.fn();
      renderWithProviders(<Probe databaseId={2} schemaId={9} onGone={onGone} />, { queryClient: seeded() });
      await waitFor(() => expect(vi.mocked(fetch)).toHaveBeenCalled());
      await new Promise((resolve) => setTimeout(resolve, 80));
      expect(onGone).not.toHaveBeenCalled();
    });
  });
});
